package com.lxseek.chat.membership

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * lxchat 凭证 v2（Ed25519）跨语言固定向量回归（design.md §12.2）。
 *
 * 向量文件 `lxchat_v2_vector.json` 与服务端 #4 的
 * `testdata/lxchat_v2_vector.json` 必须保持一致；任何字段名/顺序/单位/
 * 大小写漂移都应导致本测试失败。
 */
class LxchatV2Test {

    private lateinit var vector: JSONObject
    private lateinit var publicKeyB64: String

    @Before
    fun setUp() {
        LxchatV2.resetReplayCache()
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream("lxchat_v2_vector.json")) {
            "lxchat_v2_vector.json missing from test resources"
        }
        vector = JSONObject(stream.bufferedReader().use { it.readText() })
        publicKeyB64 = vector.getString("publicKeyB64")
    }

    private fun credential(): SignedCredential {
        val parsed = LxchatV2.parseWire(vector.getJSONObject("credentialJson"))
        assertNotNull(parsed)
        return parsed!!
    }

    @Test
    fun payloadMatchesCrossLanguageVector() {
        assertEquals(
            vector.getString("payload"),
            String(LxchatV2.payload(credential()), Charsets.UTF_8),
        )
    }

    @Test
    fun signatureVerifiesWithVectorKey() {
        assertTrue(LxchatV2.verifySignature(credential(), publicKeyB64))
    }

    @Test
    fun tamperingAnyFieldBreaksSignature() {
        val original = credential()
        assertFalse(LxchatV2.verifySignature(original.copy(deviceId = "other"), publicKeyB64))
        assertFalse(LxchatV2.verifySignature(original.copy(tier = "Free"), publicKeyB64))
        assertFalse(
            LxchatV2.verifySignature(original.copy(expiryTimestamp = original.expiryTimestamp + 1), publicKeyB64),
        )
        assertFalse(LxchatV2.verifySignature(original.copy(source = "yipay"), publicKeyB64))
        assertFalse(LxchatV2.verifySignature(original.copy(issuedAt = original.issuedAt + 1), publicKeyB64))
        assertFalse(LxchatV2.verifySignature(original, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="))
    }

    @Test
    fun malformedWireReturnsNull() {
        assertNull(LxchatV2.parseWire(null))
        assertNull(LxchatV2.parseWire(JSONObject().put("v", 1)))
        assertNull(
            LxchatV2.parseWire(
                JSONObject(vector.getJSONObject("credentialJson").toString()).put("v", 3),
            ),
        )
    }

    @Test
    fun freshnessWindowIsFiveMinutes() {
        val issuedAt = credential().issuedAt
        assertTrue(LxchatV2.isFresh(issuedAt + 60_000L, issuedAt))
        assertTrue(LxchatV2.isFresh(issuedAt - 60_000L, issuedAt))
        assertFalse(LxchatV2.isFresh(issuedAt + 10L * 60_000L, issuedAt))
        assertFalse(LxchatV2.isFresh(issuedAt - 10L * 60_000L, issuedAt))
    }

    @Test
    fun acceptNetworkCredentialEnforcesAllChecks() {
        val credential = credential()
        // 向量 issuedAt=1799999000000（2027-01-15）；now 取 issuedAt+1 分钟。
        val now = credential.issuedAt + 60_000L
        assertTrue(
            LxchatV2.acceptNetworkCredential(
                credential,
                expectedDeviceId = credential.deviceId,
                nowMs = now,
                publicKeyB64 = publicKeyB64,
            ),
        )
        // 同一响应签名第二次出现 → 视为重放
        assertFalse(
            LxchatV2.acceptNetworkCredential(
                credential,
                expectedDeviceId = credential.deviceId,
                nowMs = now,
                publicKeyB64 = publicKeyB64,
            ),
        )
    }

    @Test
    fun acceptNetworkCredentialRejectsWrongDeviceExpiredAndStale() {
        val credential = credential()
        assertFalse(
            LxchatV2.acceptNetworkCredential(
                credential,
                expectedDeviceId = "other-device",
                nowMs = credential.issuedAt,
                publicKeyB64 = publicKeyB64,
                consumeReplay = false,
            ),
        )
        assertFalse(
            LxchatV2.acceptNetworkCredential(
                credential,
                expectedDeviceId = credential.deviceId,
                nowMs = credential.expiryTimestamp + 1,
                publicKeyB64 = publicKeyB64,
                consumeReplay = false,
            ),
        )
        assertFalse(
            LxchatV2.acceptNetworkCredential(
                credential,
                expectedDeviceId = credential.deviceId,
                nowMs = credential.issuedAt + 10L * 60_000L,
                publicKeyB64 = publicKeyB64,
                consumeReplay = false,
            ),
        )
    }

    @Test
    fun v2JsonRoundTripsThroughStorageAndWire() {
        val credential = credential()
        assertEquals(credential, SignedCredential.fromJson(credential.toJson()))
        val wire = JSONObject(credential.toV2Json())
        assertEquals(2, wire.getInt("v"))
        assertEquals(credential.expiryTimestamp, wire.getLong("expiry"))
        assertEquals(credential.issuedAt, wire.getLong("issuedAt"))
        assertEquals(credential.signature, wire.getString("sig"))
    }
}
