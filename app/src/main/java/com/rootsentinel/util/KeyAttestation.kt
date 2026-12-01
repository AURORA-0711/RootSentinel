package com.rootsentinel.util

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate

/**
 * Android Key Attestation 解析（M10）
 *
 * 这是唯一能「密码学证明」启动链状态的本地手段。
 *
 * 原理：
 *   向 AndroidKeyStore 申请一个带 attestationChallenge 的密钥 →
 *   TEE / StrongBox 会在证书里嵌入一段由硬件签名的 KeyDescription →
 *   里面包含 verifiedBootState / deviceLocked / verifiedBootHash 等字段。
 *
 *   这段数据由硬件密钥签名，用户态伪造不了（除非把 TEE 也攻破）。
 *   所以它能识别「resetprop 改 ro.boot.verifiedbootstate」这类伪装。
 *
 * 结构（ASN.1，OID 1.3.6.1.4.1.11129.2.1.17）：
 *
 *   KeyDescription ::= SEQUENCE {
 *     attestationVersion       INTEGER,
 *     attestationSecurityLevel ENUMERATED,   ← Software(0) / TEE(1) / StrongBox(2)
 *     keymasterVersion         INTEGER,
 *     keymasterSecurityLevel   ENUMERATED,
 *     attestationChallenge     OCTET STRING,
 *     uniqueId                 OCTET STRING,
 *     softwareEnforced         AuthorizationList,
 *     teeEnforced              AuthorizationList,
 *   }
 *
 *   AuthorizationList 里用 context-specific 标签（高标签号形式），
 *   且全部是 EXPLICIT 编码（外层内容是内层类型的完整 DER）：
 *     [702] origin                 INTEGER
 *     [704] rootOfTrust            RootOfTrust（SEQUENCE 包装，见下）
 *     [705] osVersion              INTEGER
 *     [706] osPatchLevel           INTEGER
 *     [709] attestationApplicationId OCTET STRING
 *     [710] attestationIdBrand     OCTET STRING
 *     [718] vendorPatchLevel       INTEGER
 *     [719] bootPatchLevel         INTEGER
 *
 *   RootOfTrust ::= SEQUENCE {
 *     verifiedBootKey   [0] EXPLICIT OCTET STRING,
 *     deviceLocked      [1] EXPLICIT BOOLEAN,
 *     verifiedBootState [2] EXPLICIT ENUMERATED,  ← Verified(0)/SelfSigned(1)/Unverified(2)/Failed(3)
 *     verifiedBootHash  [3] EXPLICIT OCTET STRING,
 *   }
 *
 *   v2.22.44 按官方结构重写（第四份审查 P1-01）：v2.22.43 及之前
 *   把 [704] 直接当 deviceLocked、[709]/[710] 当启动状态/哈希，
 *   且从不剥 EXPLICIT 内层 TLV —— deviceLocked 因此恒为 true
 *   （[704] 内容首字节恒是 SEQUENCE 标签 0x30），真解锁设备会被
 *   下游以 VERIFIED 置信度报成「已锁定」。旧映射见 git 历史。
 *
 * 注意：没有第三方 ASN.1 库，下面是手写的极简 DER 读取器，
 * 只处理这个结构会用到的类型。
 */
object KeyAttestation {

    private const val ATTESTATION_OID = "1.3.6.1.4.1.11129.2.1.17"

    /**
     * 受信任的硬件证明根证书 SHA-256 指纹（证书 DER 本身，小写 hex）。
     *
     * v2.22.42：钉扎正式启用。以下指纹由构建方在本机从 Google 官方
     * 端点 https://android.googleapis.com/attestation/root 下载的证书
     * DER 直接计算（2026-11-14），不是凭记忆填写：
     *   ① RSA 根（serial f92009e853b6b045，2022-03 → 2042-03）
     *   ② EC 根「Key Attestation CA1」（2025 年启用的新一代证明根，
     *      2025-07 → 2035-07）
     * 链根指纹不在此集合内 → 未锚定 → cryptoTrusted 不成立。
     * 空集**不再**放行（v2.22.41 及之前空集 = 只看 Subject 的弱锚定，
     * 自签伪造链能通过，属 P1 缺陷）。使用 OEM 自有证明根的设备其链根
     * 不在集合内，证明只记 HIGH 不给 VERIFIED —— 已知取舍，后续以
     * 可维护的 OEM 根集合扩展，不要把空集放行加回来。
     */
    private val TRUSTED_ROOT_CERT_SHA256: Set<String> = setOf(
        "cedb1cb6dc896ae5ec797348bce9286753c2b38ee71ce0fbe34a9a1248800dfc",
        "6d9db4ce6c5c0b293166d08986e05774a8776ceb525d9e4329520de12ba4bcc0",
    )

    // 标签常量：context-specific [x] 的高标签号编码（官方编号）
    // [702] = 0xBF 0x85 0x3E，余类推
    private const val TAG_ORIGIN            = 0xBF853E  // [702]
    private const val TAG_ROOT_OF_TRUST     = 0xBF8540  // [704]
    private const val TAG_OS_VERSION        = 0xBF8541  // [705]
    private const val TAG_OS_PATCH          = 0xBF8542  // [706]
    private const val TAG_VENDOR_PATCH      = 0xBF854E  // [718]
    private const val TAG_BOOT_PATCH        = 0xBF854F  // [719]

    // RootOfTrust 子字段标签（context-specific，单字节）
    private const val ROT_TAG_BOOT_KEY      = 0xA0  // [0]
    private const val ROT_TAG_DEVICE_LOCKED = 0xA1  // [1]
    private const val ROT_TAG_BOOT_STATE    = 0xA2  // [2]
    private const val ROT_TAG_BOOT_HASH     = 0xA3  // [3]

    data class Result(
        val supported: Boolean = false,
        val chainLength: Int = 0,
        /** 证书里携带的 attestationChallenge 原文 */
        val challenge: ByteArray? = null,
        /** 0 = Software, 1 = TEE, 2 = StrongBox（attestationSecurityLevel） */
        val securityLevel: Int = -1,
        /** keymasterSecurityLevel，与 securityLevel 交叉核对（v2.22.42） */
        val keymasterSecurityLevel: Int = -1,
        /** 0 = Verified, 1 = SelfSigned, 2 = Unverified, 3 = Failed */
        val verifiedBootState: Int = -1,
        val deviceLocked: Boolean? = null,
        val verifiedBootHash: ByteArray? = null,
        val osVersion: Int = -1,
        val patchLevel: Int = -1,
        /**
         * challenge 是否与本次请求一致。
         *
         * null = 没有解析到（老设备/结构异常），false = 明确不一致 → 证书是重放的。
         * 这一项不做校验，任何伪造者都可以把上次抓到的合法证书直接回放，
         * 里面照样是 Verified + locked。
         */
        val challengeMatch: Boolean? = null,
        /**
         * 证书链验签结果。
         * null = 未验证（缺根证书），true = 逐级签名校验通过，false = 验签失败。
         */
        val chainVerified: Boolean? = null,
        /** 链根是否是已知的 Google 硬件证明根 */
        val rootIsGoogle: Boolean = false,
        /** 密码学可信度：只有「链验签通过 + challenge 一致 + TEE/StrongBox」才为 true */
        val cryptoTrusted: Boolean = false,
        /** 启动状态字段（deviceLocked / bootState / bootHash）是否来自 teeEnforced */
        val bootFieldsFromTee: Boolean = false,
        /** 链根证书的 SHA-256 指纹（小写 hex），根锚钉扎与排查用 */
        val rootCertSha256: String? = null,
        /**
         * v2.23.1：吊销状态是否成功核对（拿到新鲜的 Google 状态表
         * 才为 true）。false = 未核对（离线/拉取失败），不改变结论，
         * 只如实记录。
         */
        val revocationChecked: Boolean = false,
        /**
         * v2.23.1：链上被吊销证书的序列号（归一化 hex）。
         * 非 null 时 cryptoTrusted 不成立，下游按 UNKNOWN 处理。
         */
        val revokedSerial: String? = null,
        val error: String? = null,
    ) {
        fun securityLevelName(): String = when (securityLevel) {
            0 -> "Software"
            1 -> "TEE"
            2 -> "StrongBox"
            else -> "Unknown($securityLevel)"
        }

        fun bootStateName(): String = when (verifiedBootState) {
            0 -> "Verified"
            1 -> "SelfSigned"
            2 -> "Unverified"
            3 -> "Failed"
            else -> "Unknown($verifiedBootState)"
        }

        /**
         * 与 [verifiedBootState] 一一对应的 Android 系统属性值。
         *
         * 这两套枚举**不是同一套字符串**，之前直接拿 "green" 和 "verified" 比较，
         * 导致凡是 ROM 提供了 verifiedBootState 的设备 100% 误报（见 v2.4.0 修复）。
         *
         *   Verified(0)   → green
         *   SelfSigned(1) → yellow
         *   Unverified(2) → orange
         *   Failed(3)     → red
         */
        fun bootStatePropName(): String = when (verifiedBootState) {
            0 -> "green"
            1 -> "yellow"
            2 -> "orange"
            3 -> "red"
            else -> ""
        }
    }

    fun probe(context: Context): Result {
        val alias = "rs_attest_" + System.currentTimeMillis()
        var ks: KeyStore? = null

        return try {
            // ---------- 1. 生成带 challenge 的密钥 ----------
            val kpg = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")

            val challenge = ByteArray(32)
            SecureRandom().nextBytes(challenge)

            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setAttestationChallenge(challenge)
                .build()

            kpg.initialize(spec)
            kpg.generateKeyPair()

            // ---------- 2. 取证书链 ----------
            ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val chain = ks.getCertificateChain(alias)
            if (chain.isNullOrEmpty()) {
                return Result(error = "证书链为空（设备可能不支持 attestation）")
            }

            val leaf = chain[0] as? X509Certificate
                ?: return Result(chainLength = chain.size, error = "leaf 不是 X509")

            // ---------- 3. 取 attestation extension ----------
            val extRaw = leaf.getExtensionValue(ATTESTATION_OID)
                ?: return Result(
                    supported = false,
                    chainLength = chain.size,
                    error = "证书里没有 attestation 扩展",
                )

            // ---------- 4. 解析 ----------
            val parsed = parseKeyDescription(extRaw)
                ?: return Result(
                    supported = true,
                    chainLength = chain.size,
                    error = "attestation 扩展解析失败",
                )

            // ---------- 5. challenge 一致性 ----------
            // 证书里的 attestationChallenge 必须等于本次随机生成的值。
            // 不比对的话，攻击者可以把上次抓到的合法证书整段回放 ——
            // 里面同样写着 Verified + deviceLocked=true。
            val challengeMatch = parsed.challenge?.let { got ->
                got.size == challenge.size && got.contentEquals(challenge)
            }

            // ---------- 6. 证书链验签 ----------
            val chainVerified = verifyChain(chain)

            // ---------- 6b. 吊销状态（v2.23.1） ----------
            // 按 Google 官方状态表逐张核对链上证书序列号。拿不到
            // 状态表（离线 / 拉取失败 / 缓存过期）→ checked=false，
            // 不改变结论、只如实记录；明确命中 REVOKED →
            // cryptoTrusted 不成立，下游 G.ATTEST_CHAIN 按既有口径
            // 落 UNKNOWN（吊销否定的是证明可信，不是 root 的正面
            // 证据，不新增 HIT）。检查本身异常已在
            // AttestationRevocation.check 内收敛，不会抛进 probe。
            val revocation = AttestationRevocation.check(context, chain)

            // ---------- 7. 链根是否 Google ----------
            val rootIsGoogle = chain.isNotEmpty() && runCatching {
                (chain.last() as? X509Certificate)
                    ?.subjectDN?.name?.contains("Google", ignoreCase = true) == true
            }.getOrDefault(false)

            // ---------- 8. 强制要求硬件级证明 ----------
            // securityLevel: 0 = Software, 1 = TEE, 2 = StrongBox
            // 软件级证明（Software）由用户态实现，任何 root 框架都能伪造，
            // 不能作为启动链可信的依据。
            // v2.22.42：keymaster 交叉核对。attestationSecurityLevel
            // 声称 TEE/StrongBox，但 keymasterSecurityLevel = Software(0)
            // 时两字段矛盾 —— 至少有一侧被伪造，硬件级不成立。
            // v2.22.58（第九轮审计 P2-05）：收紧缺失处理。此前 keymaster
            // 解析不到（-1，老式/异常编码）时不单独否决、由链校验兜底；
            // 现在安全关键字段缺失不再按硬件级处理 —— 两个字段都必须
            // 明确为 TEE(1) 或 StrongBox(2)，缺失（-1）、Software(0）
            // 或其他异常值一律不成立。
            val hardwareBacked = parsed.securityLevel in 1..2 &&
                parsed.keymasterSecurityLevel in 1..2

            // v2.22.41：链根锚定也进公式。
            // 之前 rootIsGoogle 只算不用 —— verifyChain 只证明「链自洽」
            // （含根证书自签自验），一份 Subject 里写着 Google 的自造链
            // 照样能让 cryptoTrusted = true。
            // v2.22.42：锚定 = 链根指纹命中钉扎集合（见
            // TRUSTED_ROOT_CERT_SHA256）。空集不再放行；rootIsGoogle
            // 降为信息字段（展示与排查），不参与信任判定。
            val rootCertSha256 = (chain.lastOrNull() as? X509Certificate)?.let { root ->
                runCatching {
                    hex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(root.encoded))
                }.getOrNull()
            }
            val rootAnchored = rootCertSha256 != null &&
                rootCertSha256 in TRUSTED_ROOT_CERT_SHA256

            val cryptoTrusted = hardwareBacked &&
                challengeMatch == true &&
                chainVerified == true &&
                rootAnchored &&
                revocation.revokedSerial == null

            parsed.copy(
                supported = true,
                chainLength = chain.size,
                challengeMatch = challengeMatch,
                chainVerified = chainVerified,
                rootIsGoogle = rootIsGoogle,
                cryptoTrusted = cryptoTrusted,
                rootCertSha256 = rootCertSha256,
                revocationChecked = revocation.checked,
                revokedSerial = revocation.revokedSerial,
            )
        } catch (t: Throwable) {
            Result(error = "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { ks?.deleteEntry(alias) }
        }
    }

    // ================================================================ DER 读取
    // v2.22.45（审查 B P2-08）：改 internal —— 此前全仓没有任何自动
    // 化测试，这个安全关键解析器只能靠人肉回归；现在 DER 测试向量
    // 在 app/src/test 里，同模块可见即可构造。
    internal class Der(private val d: ByteArray, private var p: Int = 0) {

        fun eof() = p >= d.size

        /** 返回 tag 的完整数值（多字节标签会合并成 24 位整数） */
        fun readTag(): Int {
            if (p >= d.size) return -1
            val b0 = d[p].toInt() and 0xFF
            p++
            if ((b0 and 0x1F) != 0x1F) return b0

            var tag = b0
            var count = 0
            while (p < d.size && count < 3) {
                val c = d[p].toInt() and 0xFF
                p++
                tag = (tag shl 8) or c
                count++
                if ((c and 0x80) == 0) break
            }
            return tag
        }

        fun readLength(): Int {
            if (p >= d.size) return -1
            val b = d[p].toInt() and 0xFF
            p++
            if ((b and 0x80) == 0) return b
            val n = b and 0x7F
            if (n <= 0 || n > 4) return -1
            var v = 0
            repeat(n) {
                if (p >= d.size) return -1
                v = (v shl 8) or (d[p].toInt() and 0xFF)
                p++
            }
            return v
        }

        fun readIntValue(len: Int): Int {
            var v = 0
            repeat(len) {
                if (p >= d.size) return v
                v = (v shl 8) or (d[p].toInt() and 0xFF)
                p++
            }
            return v
        }

        // v2.22.45（审查 B P2-06）：旧实现用 minOf 把超长声明静默
        // 截断，截断/伪造的 DER 也能解出「看起来有效」的字段。
        // 现在声明长度超过剩余数据直接失败（返回 null）。
        fun readRaw(len: Int): ByteArray? {
            if (len < 0 || len > d.size - p) return null
            val out = d.copyOfRange(p, p + len)
            p += len
            return out
        }

        /** 读一个 TLV，返回 (tag, valueBytes) */
        fun readTlv(): Pair<Int, ByteArray>? {
            if (eof()) return null
            val tag = readTag()
            val len = readLength()
            if (len < 0) return null
            val v = readRaw(len) ?: return null
            return tag to v
        }

        fun peek(): Int = if (eof()) -1 else (d[p].toInt() and 0xFF)
    }

    /** 去掉两层 OCTET STRING，拿到里面的 SEQUENCE 内容 */
    private fun unwrapOctetStrings(raw: ByteArray): ByteArray {
        var cur = raw
        repeat(2) {
            val der = Der(cur)
            val tlv = der.readTlv() ?: return cur
            if ((tlv.first and 0xFF) == 0x04) {   // OCTET STRING
                cur = tlv.second
            }
        }
        return cur
    }

    private fun parseKeyDescription(extRaw: ByteArray): Result? {
        val body = unwrapOctetStrings(extRaw)
        val der = Der(body)

        // 外层 SEQUENCE
        val outer = der.readTlv() ?: return null
        if ((outer.first and 0xFF) != 0x30) return null     // SEQUENCE
        // v2.22.45（审查 B P2-06）：外层 SEQUENCE 之后不应再有尾随
        // 字节；有则说明输入不是一份完整的 KeyDescription。
        if (!der.eof()) return null

        val seq = Der(outer.second)
        var securityLevel = -1
        var keymasterSecurityLevel = -1
        var osVersion = -1
        var patchLevel = -1
        var deviceLocked: Boolean? = null
        var bootHash: ByteArray? = null
        var bootState = -1

        var challengeBytes: ByteArray? = null

        // v2.22.41：softwareEnforced(6) 与 teeEnforced(7) 分开解析。
        // 之前两者合并进同一组字段，启动状态字段的来源被抹掉 ——
        // 软件层自报的 deviceLocked 会被当成 TEE 事实采信。
        var softParsed = AuthParsed()
        var teeParsed = AuthParsed()

        var index = 0
        while (!seq.eof()) {
            // v2.22.45（审查 B P2-06）：SEQUENCE 内部截断即整体失败，
            // 不再用已解出的前半段字段下结论。
            val tlv = seq.readTlv() ?: return null
            val tag = tlv.first and 0xFF
            val value = tlv.second

            when (index) {
                // 4: attestationChallenge OCTET STRING
                4 -> {
                    if (tag == 0x04) challengeBytes = value
                }
                // 1: attestationVersion  INTEGER
                // 2: attestationSecurityLevel ENUMERATED  ← 取这个
                1 -> {
                    if (tag == 0x0A) {   // ENUMERATED
                        securityLevel = Der(value).readIntValue(value.size)
                    }
                }
                // 3: keymasterVersion  INTEGER
                // 4: keymasterSecurityLevel ENUMERATED ← v2.22.42 新增：
                // 与 attestationSecurityLevel 交叉核对（见 probe 的
                // hardwareBacked）。attestation 自称 TEE 而 keymaster
                // 却在 Software 层 = 两字段互相矛盾，证明不可信。
                3 -> {
                    if (tag == 0x0A) {   // ENUMERATED
                        keymasterSecurityLevel = Der(value).readIntValue(value.size)
                    }
                }
                // 6: softwareEnforced AuthorizationList
                6 -> {
                    if (tag == 0x30) softParsed = parseAuthList(value)
                }
                // 7: teeEnforced AuthorizationList
                7 -> {
                    if (tag == 0x30) teeParsed = parseAuthList(value)
                }
            }
            index++
        }

        // osVersion / patchLevel 是信息字段，两个列表合并取有值的一侧即可
        if (softParsed.osVersion > 0) osVersion = softParsed.osVersion
        if (teeParsed.osVersion > 0) osVersion = teeParsed.osVersion
        if (softParsed.patchLevel > 0) patchLevel = softParsed.patchLevel
        if (teeParsed.patchLevel > 0) patchLevel = teeParsed.patchLevel

        // 启动状态三件套（deviceLocked / verifiedBootState / verifiedBootHash）
        // 是信任关键字段，必须按来源采信：
        //   securityLevel >= 1（TEE / StrongBox）时只认 teeEnforced 里的值；
        //   只出现在 softwareEnforced 里 = 软件层自说自话，一律丢弃，
        //   让下游按「字段缺失」走 UNKNOWN，而不是把软件声明当 TEE 事实。
        val teeHasBoot = teeParsed.deviceLocked != null ||
            teeParsed.bootState >= 0 || teeParsed.bootHash != null
        if (securityLevel >= 1) {
            deviceLocked = teeParsed.deviceLocked
            bootState = teeParsed.bootState
            bootHash = teeParsed.bootHash
        } else {
            deviceLocked = softParsed.deviceLocked ?: teeParsed.deviceLocked
            bootState = if (softParsed.bootState >= 0) softParsed.bootState
            else teeParsed.bootState
            bootHash = softParsed.bootHash ?: teeParsed.bootHash
        }

        return Result(
            challenge = challengeBytes,
            securityLevel = securityLevel,
            keymasterSecurityLevel = keymasterSecurityLevel,
            verifiedBootState = bootState,
            deviceLocked = deviceLocked,
            verifiedBootHash = bootHash,
            osVersion = osVersion,
            patchLevel = patchLevel,
            bootFieldsFromTee = teeHasBoot,
        )
    }

    private class AuthParsed(
        var osVersion: Int = -1,
        var patchLevel: Int = -1,
        var deviceLocked: Boolean? = null,
        var bootHash: ByteArray? = null,
        var bootState: Int = -1,
    )

    /** EXPLICIT 字段的内容是内层类型的完整 TLV，先剥一层再取内容字节 */
    private fun unwrapExplicit(value: ByteArray): ByteArray? {
        if (value.isEmpty()) return null
        return Der(value).readTlv()?.second
    }

    /** EXPLICIT INTEGER / ENUMERATED → Int；结构异常返回 -1 */
    private fun unwrapExplicitInt(value: ByteArray): Int {
        val inner = unwrapExplicit(value) ?: return -1
        if (inner.isEmpty()) return -1
        return Der(inner).readIntValue(inner.size)
    }

    private fun parseAuthList(body: ByteArray): AuthParsed {
        val out = AuthParsed()
        val der = Der(body)

        while (!der.eof()) {
            // v2.22.45（审查 B P2-06）：列表中途截断时已解出的字段
            // 同样不可信，整表作废（返回空结果），不用半份数据。
            val tlv = der.readTlv() ?: return AuthParsed()
            val tag = tlv.first
            val value = tlv.second

            when (tag) {
                TAG_OS_VERSION -> {
                    out.osVersion = unwrapExplicitInt(value)
                }
                TAG_OS_PATCH, TAG_VENDOR_PATCH, TAG_BOOT_PATCH -> {
                    val v = unwrapExplicitInt(value)
                    if (v > out.patchLevel) out.patchLevel = v
                }
                TAG_ROOT_OF_TRUST -> {
                    parseRootOfTrust(value, out)
                }
                // [702] origin、[709] attestationApplicationId、
                // [710] attestationIdBrand 等：本解析器不用，跳过。
                // 注意 [709]/[710] 不是启动状态/哈希（旧版误读点）。
            }
        }
        return out
    }

    /**
     * RootOfTrust 在 [704] 里是 EXPLICIT 包装：内容 = SEQUENCE 的完整 TLV，
     * 子字段 [0..3] 各自又是 EXPLICIT，要剥两层。
     */
    private fun parseRootOfTrust(value: ByteArray, out: AuthParsed) {
        val seqTlv = Der(value).readTlv() ?: return
        if ((seqTlv.first and 0xFF) != 0x30) return  // 不是 SEQUENCE，结构异常
        val der = Der(seqTlv.second)
        while (!der.eof()) {
            val tlv = der.readTlv() ?: break
            val inner = unwrapExplicit(tlv.second) ?: continue
            when (tlv.first and 0xFF) {
                ROT_TAG_DEVICE_LOCKED -> {
                    if (inner.isNotEmpty()) {
                        out.deviceLocked = (inner[0].toInt() != 0)
                    }
                }
                ROT_TAG_BOOT_STATE -> {
                    if (inner.isNotEmpty()) {
                        out.bootState = Der(inner).readIntValue(inner.size)
                    }
                }
                ROT_TAG_BOOT_HASH -> {
                    if (inner.size == 32) out.bootHash = inner
                }
                // [0] verifiedBootKey：只用于与 vbmeta 摘要比对，本解析不用
            }
        }
    }

    /**
     * 逐级验证证书链签名。
     *
     * 之前完全没验签 —— 只看「链长」和「subjectDN 里有没有 Google 字样」。
     * 这两项都是纯文本，改一个字就能骗过。
     *
     * 现在的做法：
     *   · chain[i] 用 chain[i+1] 的公钥验签
     *   · 链尾（自签根）用自己的公钥验自己的签名
     * 只要任一级失败就返回 false。
     *
     * 注意：吊销检查不在本函数里。自 v2.23.1 起吊销单独走
     * AttestationRevocation（Google 官方状态表，见 probe 第 6b
     * 步），不并入逐级验签：状态表要联网拉取，失败时按「未核对」
     * 处理，不能让网络状态污染纯密码学结论。本函数只管链本身：
     * 逐级验签 + 有效期 + CA/KeyUsage 路径校验（v2.22.42 起）。
     *
     * @return true = 全部验签通过；false = 任一级失败；null = 无法验证（链为空）
     */
    private fun verifyChain(chain: Array<out java.security.cert.Certificate>): Boolean? {
        if (chain.isEmpty()) return null
        return try {
            // v2.22.42：路径校验补齐 —— 之前只做逐级验签，
            // 过期证书、非 CA 证书充当签发者一样能过。
            // 现在每张证书必须在有效期内；除叶子外每张签发者
            // 必须是 CA（BasicConstraints >= 0），且 KeyUsage
            // 若存在必须含 keyCertSign。
            for (c in chain) {
                (c as? X509Certificate)?.checkValidity() ?: return false
            }
            for (i in 0 until chain.size - 1) {
                val cur = chain[i] as? X509Certificate ?: return false
                val issuer = chain[i + 1] as? X509Certificate ?: return false
                if (issuer.basicConstraints < 0) return false
                val ku = issuer.keyUsage
                if (ku != null && (ku.size <= 5 || !ku[5])) return false
                cur.verify(issuer.publicKey)
            }
            // 自签根：自己验自己，且根自身也必须是 CA
            val root = chain.last() as? X509Certificate ?: return false
            if (root.basicConstraints < 0) return false
            root.verify(root.publicKey)
            true
        } catch (t: Throwable) {
            // SignatureException / InvalidKeyException / CertificateExpiredException 等
            false
        }
    }

    /** 把 verifiedBootHash 转成十六进制，用于展示 / 对比 */
    fun hex(bytes: ByteArray?): String {
        if (bytes == null) return "null"
        return bytes.joinToString("") { String.format("%02x", it) }
    }

    /** 供 UI 展示：把 Result 压成几行文本 */
    fun describe(r: Result): String = buildString {
        if (r.error != null) append("error=").append(r.error).append('\n')
        append("supported=").append(r.supported).append('\n')
        append("chain=").append(r.chainLength).append('\n')
        append("securityLevel=").append(r.securityLevelName()).append('\n')
        append("bootState=").append(r.bootStateName()).append('\n')
        append("deviceLocked=").append(r.deviceLocked).append('\n')
        append("osVersion=").append(r.osVersion).append('\n')
        append("patchLevel=").append(r.patchLevel).append('\n')
        append("challengeMatch=").append(r.challengeMatch).append('\n')
        append("chainVerified=").append(r.chainVerified).append('\n')
        append("rootIsGoogle=").append(r.rootIsGoogle).append('\n')
        append("cryptoTrusted=").append(r.cryptoTrusted).append('\n')
        append("revocationChecked=").append(r.revocationChecked).append('\n')
        if (r.revokedSerial != null) {
            append("revokedSerial=").append(r.revokedSerial).append('\n')
        }
        if (r.verifiedBootHash != null) {
            append("bootHash=").append(hex(r.verifiedBootHash).take(16)).append("…")
        }
        if (Build.VERSION.SDK_INT < 24) append("\n(API < 24 不支持 attestation)")
    }
}