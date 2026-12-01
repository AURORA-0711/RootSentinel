package com.rootsentinel.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 吊销状态表解析与序列号匹配测试（v2.23.1）。
 *
 * 核心口径：
 *   · 状态表结构异常 → parseStatusList 返回 null（调用方按
 *     「未核对」处理，绝不把解析失败当成「无吊销」或「有吊销」）
 *   · 序列号两侧归一化后再比：证书侧 BigInteger.toString(16)
 *     可能带前导 0、大小写不一；状态表侧是无前导 0 的小写 hex，
 *     且存在奇数长度的键，不能按字节对齐假设处理
 *   · 只有状态恰为 REVOKED 才算吊销，其余状态不误伤
 */
class AttestationRevocationTest {

    private val sampleJson = """
        {
          "entries": {
            "1100cacd4407fb6302d6c96c1c14c004": {
              "status": "REVOKED",
              "reason": "KEY_COMPROMISE"
            },
            "abc123": {
              "status": "REVOKED",
              "reason": "SOFTWARE_FLAW",
              "someFutureField": 42
            }
          },
          "unknownTopLevelField": true
        }
    """.trimIndent()

    @Test
    fun parsesValidStatusList() {
        val list = AttestationRevocation.parseStatusList(sampleJson)
        assertTrue(list != null)
        assertEquals(2, list!!.size)
        assertEquals("REVOKED", list["1100cacd4407fb6302d6c96c1c14c004"])
        assertEquals("REVOKED", list["abc123"])
    }

    @Test
    fun revokedMatchIgnoresCaseAndLeadingZeros() {
        val list = AttestationRevocation.parseStatusList(sampleJson)!!
        // 证书侧：大写 + 前导 0（BigInteger 十六进制的典型形态）
        assertTrue(AttestationRevocation.isRevoked("00ABC123", list))
        assertTrue(
            AttestationRevocation.isRevoked(
                "1100CACD4407FB6302D6C96C1C14C004", list))
    }

    @Test
    fun unknownSerialDoesNotMatch() {
        val list = AttestationRevocation.parseStatusList(sampleJson)!!
        assertFalse(AttestationRevocation.isRevoked("deadbeef", list))
        assertFalse(AttestationRevocation.isRevoked("", list))
    }

    @Test
    fun nonRevokedStatusDoesNotMatch() {
        val json = """{"entries": {"aa10": {"status": "SUSPENDED"}}}"""
        val list = AttestationRevocation.parseStatusList(json)!!
        assertFalse(AttestationRevocation.isRevoked("aa10", list))
    }

    @Test
    fun malformedJsonReturnsNull() {
        assertNull(AttestationRevocation.parseStatusList("{not json"))
        assertNull(AttestationRevocation.parseStatusList(""))
        assertNull(AttestationRevocation.parseStatusList("{}"))
        assertNull(AttestationRevocation.parseStatusList("""{"entries": 5}"""))
        assertNull(AttestationRevocation.parseStatusList("""{"entries": []}"""))
    }

    @Test
    fun entriesWithoutStatusAreSkipped() {
        val json = """
            {"entries": {
              "aa10": {"reason": "KEY_COMPROMISE"},
              "bb20": {"status": "REVOKED"}
            }}
        """.trimIndent()
        val list = AttestationRevocation.parseStatusList(json)!!
        assertEquals(1, list.size)
        assertTrue(AttestationRevocation.isRevoked("bb20", list))
        assertFalse(AttestationRevocation.isRevoked("aa10", list))
    }

    @Test
    fun normalizeSerialCases() {
        assertEquals("abc123", AttestationRevocation.normalizeSerial("00ABC123"))
        assertEquals("abc123", AttestationRevocation.normalizeSerial("0xabc123"))
        assertEquals("0", AttestationRevocation.normalizeSerial("0000"))
        assertEquals("0", AttestationRevocation.normalizeSerial(""))
        assertEquals("f92009e853b6b045",
            AttestationRevocation.normalizeSerial("f92009e853b6b045"))
    }
}
