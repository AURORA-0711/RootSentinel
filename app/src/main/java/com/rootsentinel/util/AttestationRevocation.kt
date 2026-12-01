package com.rootsentinel.util

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import kotlin.concurrent.thread

/**
 * Android Key Attestation 吊销状态检查（v2.23.1）
 *
 * Google 官方维护一份证明证书吊销状态表：
 *   https://android.googleapis.com/attestation/status
 * 结构：{ "entries": { "<证书序列号 hex>": {"status": "REVOKED",
 * "reason": "KEY_COMPROMISE"}, ... } }，序列号为小写 hex、无前导 0
 * （奇数长度也存在，不能按字节对齐假设解析）。
 *
 * 语义（与 KeyAttestation.probe 的衔接）：
 *   · 链上任一证书被明确标为 REVOKED → 吊销成立，cryptoTrusted
 *     不成立，下游 G.ATTEST_CHAIN 按既有口径落 UNKNOWN。
 *     吊销**不**单独产生 HIT —— 它否定的是「这份证明可信」，
 *     不是「设备已 root」的正面证据。
 *   · 状态表拿不到（离线、拉取失败、缓存过期且拉取失败）→
 *     checked=false，只如实记录，不改变任何结论。
 *
 * 状态表缓存在 filesDir，TTL 7 天；过期才联网拉取。拉取在独立
 * 线程执行并有总时长上限，任何异常都收敛到「未核对」，绝不让
 * 本检查抛进扫描流程。
 */
object AttestationRevocation {

    const val STATUS_URL = "https://android.googleapis.com/attestation/status"

    private const val CACHE_FILE = "attestation_status.json"
    private const val CACHE_TTL_MS = 7L * 24 * 3600 * 1000
    private const val FETCH_JOIN_TIMEOUT_MS = 6_000L
    private const val MAX_STATUS_BYTES = 4 * 1024 * 1024

    data class Outcome(
        /** 是否拿到了一份可用的状态表（新鲜缓存或本次拉取成功） */
        val checked: Boolean = false,
        /** 链上被吊销证书的序列号（归一化 hex）；无吊销时为 null */
        val revokedSerial: String? = null,
    )

    /**
     * 序列号归一化：小写、去 0x 前缀、去前导 0（全 0 时保留一个 0）。
     * 证书侧 serialNumber.toString(16) 可能带前导 0 与奇偶长度差，
     * 状态表侧是无前导 0 的小写 hex，两侧都过一遍本函数再比。
     */
    fun normalizeSerial(hex: String): String {
        val s = hex.trim().lowercase().removePrefix("0x").trimStart('0')
        return if (s.isEmpty()) "0" else s
    }

    /**
     * 解析状态表 → （归一化序列号 → 状态）映射。
     * 结构异常（非法 JSON、无 entries 对象）返回 null，调用方按
     * 「未核对」处理；条目内未知字段与表外未知字段一律忽略。
     */
    fun parseStatusList(json: String): Map<String, String>? {
        return try {
            val entries = JSONObject(json).optJSONObject("entries") ?: return null
            val out = HashMap<String, String>()
            val keys = entries.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val st = entries.optJSONObject(k)?.optString("status")
                    ?.takeIf { it.isNotEmpty() } ?: continue
                out[normalizeSerial(k)] = st
            }
            out
        } catch (t: Throwable) {
            null
        }
    }

    /** 序列号是否在状态表里被明确标为 REVOKED。 */
    fun isRevoked(serialHex: String, list: Map<String, String>): Boolean =
        list[normalizeSerial(serialHex)]?.equals("REVOKED", ignoreCase = true) == true

    /** 逐张核对链上证书。任何异常 → Outcome(checked=false)。 */
    fun check(context: Context, chain: Array<out Certificate>): Outcome {
        return try {
            val list = loadStatusList(context) ?: return Outcome(checked = false)
            for (c in chain) {
                val cert = c as? X509Certificate ?: continue
                val serial = cert.serialNumber?.toString(16) ?: continue
                if (isRevoked(serial, list)) {
                    return Outcome(checked = true, revokedSerial = normalizeSerial(serial))
                }
            }
            Outcome(checked = true)
        } catch (t: Throwable) {
            Outcome(checked = false)
        }
    }

    /**
     * 取状态表：新鲜缓存优先；缓存缺失/过期/损坏才联网拉取，
     * 拉取成功且能解析才回写缓存。全部失败返回 null。
     */
    private fun loadStatusList(context: Context): Map<String, String>? {
        val cache = File(context.filesDir, CACHE_FILE)
        val now = System.currentTimeMillis()
        if (cache.isFile && now - cache.lastModified() in 0..CACHE_TTL_MS) {
            val text = runCatching { cache.readText() }.getOrNull()
            if (text != null) parseStatusList(text)?.let { return it }
            // 缓存损坏：落到网络拉取
        }
        val text = fetchBounded() ?: return null
        val parsed = parseStatusList(text) ?: return null
        runCatching { cache.writeText(text) }
        return parsed
    }

    /**
     * 在独立线程里拉取状态表并等一个总上限。超时/失败返回 null，
     * 不抛异常（网络不在调用线程执行，扫描线程也不会被无限期拖住）。
     */
    private fun fetchBounded(): String? {
        val result = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val t = thread(start = true, isDaemon = true, name = "rs-attest-status") {
            result.set(runCatching {
                val conn = URL(STATUS_URL).openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 3_000
                    conn.readTimeout = 3_000
                    if (conn.responseCode !in 200..299) {
                        null
                    } else {
                        conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                            val sb = StringBuilder()
                            val buf = CharArray(8192)
                            var total = 0
                            var text: String? = null
                            while (true) {
                                val n = reader.read(buf)
                                if (n < 0) {
                                    text = sb.toString()
                                    break
                                }
                                total += n
                                if (total > MAX_STATUS_BYTES) break
                                sb.append(buf, 0, n)
                            }
                            text
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull())
        }
        t.join(FETCH_JOIN_TIMEOUT_MS)
        return if (t.isAlive) null else result.get()
    }
}
