package com.lxseek.chat.membership

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1 HMAC 凭证格式回归：载荷必须逐字节为
 * `deviceId|tier|expiryTimestamp|source`（UTF-8，十进制毫秒），签名小写 hex。
 *
 * 固定向量由外部工具计算（openssl HMAC-SHA256，key="test-secret"），
 * 防止客户端重构时无意改变与服务端一致的签名格式。
 */
class SignedCredentialTest {

    private val secret = "test-secret"
    private val vectorSignature =
        "af9460340c94d13d6fa15fcd33679d0a71c33f82ad7a5e50c42829c57917ca06"

    private fun credential() = SignedCredential(
        deviceId = "dev123",
        tier = "Premium",
        expiryTimestamp = 1_700_000_000_000L,
        source = "trial",
        signature = "",
    )

    @Test
    fun signMatchesCrossLanguageVector() {
        assertEquals(vectorSignature, SignedCredential.sign(credential(), secret))
    }

    @Test
    fun verifyAcceptsOnlyUntamperedCredential() {
        val signed = credential().copy(signature = SignedCredential.sign(credential(), secret))
        assertTrue(SignedCredential.verify(signed, secret))

        // 篡改任意字段 → 验签失败
        assertFalse(SignedCredential.verify(signed.copy(deviceId = "other"), secret))
        assertFalse(SignedCredential.verify(signed.copy(tier = "Free"), secret))
        assertFalse(
            SignedCredential.verify(signed.copy(expiryTimestamp = signed.expiryTimestamp + 1), secret),
        )
        assertFalse(SignedCredential.verify(signed.copy(source = "yipay"), secret))
        assertFalse(SignedCredential.verify(signed, "wrong-secret"))
    }

    @Test
    fun jsonRoundTripKeepsAllFields() {
        val signed = credential().copy(signature = SignedCredential.sign(credential(), secret))
        val parsed = SignedCredential.fromJson(signed.toJson())
        assertEquals(signed, parsed)
    }

    @Test
    fun malformedJsonReturnsNull() {
        assertNull(SignedCredential.fromJson("{}"))
        assertNull(SignedCredential.fromJson("not-json"))
    }

    @Test
    fun localSigningRejectsV2Credentials() {
        val v2 = credential().copy(v = 2, issuedAt = 1_700_000_000_000L)
        try {
            SignedCredential.sign(v2, secret)
            org.junit.Assert.fail("v2 credentials must never be signed locally")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun v1RequestJsonKeepsLegacyShape() {
        val v1 = credential().copy(signature = "deadbeef")
        val parsed = SignedCredential.fromJson(v1.toV1Json())
        assertEquals(1, parsed?.v)
        assertEquals(0L, parsed?.issuedAt)
    }
}
