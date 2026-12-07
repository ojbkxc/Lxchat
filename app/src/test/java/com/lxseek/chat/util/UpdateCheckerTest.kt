package com.lxseek.chat.util

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 强制更新清单校验（§12.11）单测。
 *
 * 与服务端共用跨语言固定向量 `lxchat_update_vector.json`（TEST-ONLY 密钥）：
 * 载荷 `update|{product}|{version}|{min_supported_version}|{url}|{sha256}`，
 * 签名由服务端 `SignManifest` 同构生成。任何一端字段名/顺序/大小写漂移都应失败。
 *
 * 覆盖：验签、篡改拒绝、伪造更新源回退、降级/回滚拒绝、强制更新判定、
 * product 校验、公钥缺失 fail-closed。
 */
class UpdateCheckerTest {

    private lateinit var vector: JSONObject
    private lateinit var manifestJson: String
    private lateinit var sigB64: String
    private lateinit var publicKeyB64: String

    private fun resource(name: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) { "missing test resource $name" }
            .bufferedReader().use { it.readText() }

    @Before
    fun setUp() {
        UpdateChecker.resetHighestSeenVersion()
        vector = JSONObject(resource("lxchat_update_vector.json"))
        manifestJson = vector.getJSONObject("manifest").toString()
        sigB64 = vector.getString("sigB64")
        publicKeyB64 = vector.getString("publicKeyB64")
    }

    @After
    fun tearDown() {
        UpdateChecker.resetHighestSeenVersion()
    }

    /** 在固定向量清单上附加 sig，模拟服务端 `/lxchat/update.json` 响应。 */
    private fun signedManifest(): String =
        JSONObject(manifestJson).put("sig", sigB64).toString()

    @Test
    fun payloadMatchesCrossLanguageVector() {
        val m = vector.getJSONObject("manifest")
        assertEquals(
            vector.getString("payload"),
            UpdateChecker.manifestPayload(
                product = m.getString("product"),
                version = m.getString("version"),
                minSupportedVersion = m.getString("min_supported_version"),
                url = m.getString("url"),
                sha256 = m.getString("sha256"),
            ),
        )
    }

    @Test
    fun compareVersions_ordersNumerically() {
        assertTrue(UpdateChecker.compareVersions("1.0.10", "1.0.9") > 0)
        assertTrue(UpdateChecker.compareVersions("1.0.9", "1.0.10") < 0)
        assertEquals(0, UpdateChecker.compareVersions("1.1.0", "1.1"))
        assertEquals(0, UpdateChecker.compareVersions("v1.1.0", "1.1.0"))
        assertTrue(UpdateChecker.compareVersions("2.0.0", "1.99.99") > 0)
    }

    @Test
    fun validManifest_optionalUpdate() {
        val info = UpdateChecker.evaluateManifest(signedManifest(), "1.1.1", publicKeyB64)
        assertNotNull(info)
        info!!
        assertEquals("1.1.2", info.version)
        assertEquals("1.1.0", info.minSupportedVersion)
        assertFalse(info.isForced)
        assertEquals(
            "https://activate.lxseek.com/lxchat/update/files/lxchat-1.1.2-arm64.apk",
            info.url,
        )
        assertEquals(
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            info.sha256,
        )
    }

    @Test
    fun validManifest_forcedWhenBelowMin() {
        val info = UpdateChecker.evaluateManifest(signedManifest(), "1.0.0", publicKeyB64)
        assertNotNull(info)
        assertTrue(info!!.isForced)
    }

    @Test
    fun equalVersion_notForced_returnsNull() {
        assertNull(UpdateChecker.evaluateManifest(signedManifest(), "1.1.2", publicKeyB64))
    }

    @Test
    fun tamperedVersion_rejected() {
        val tampered = JSONObject(manifestJson).put("sig", sigB64).put("version", "9.9.9").toString()
        assertNull(UpdateChecker.evaluateManifest(tampered, "1.1.1", publicKeyB64))
    }

    @Test
    fun tamperedUrl_rejected() {
        val tampered = JSONObject(manifestJson).put("sig", sigB64)
            .put("url", "https://evil.example.com/lxchat.apk").toString()
        assertNull(UpdateChecker.evaluateManifest(tampered, "1.1.1", publicKeyB64))
    }

    @Test
    fun wrongPublicKey_rejected() {
        assertNull(
            UpdateChecker.evaluateManifest(
                signedManifest(),
                "1.1.1",
                "RIm14vQQUkM+N5ucFAdZCxJuY2X2r48Kdtr8i49qLoA=",
            ),
        )
    }

    @Test
    fun blankPublicKey_failsClosed() {
        assertNull(UpdateChecker.evaluateManifest(signedManifest(), "1.0.0", ""))
    }

    @Test
    fun missingSignature_rejected() {
        assertNull(UpdateChecker.evaluateManifest(manifestJson, "1.1.1", publicKeyB64))
    }

    @Test
    fun wrongProduct_rejected() {
        val tampered = JSONObject(manifestJson).put("sig", sigB64).put("product", "hint").toString()
        assertNull(UpdateChecker.evaluateManifest(tampered, "1.1.1", publicKeyB64))
    }

    @Test
    fun untrustedPlatformUrl_fallsBackToOfficialUpdatePage() {
        // 合法签名的清单也可能声明不可信 URL（服务端配置错误）：仍接受清单，
        // 但安装入口回退到官方更新页，避免把用户导向任意域。
        val evilUrl = "https://evil.example.com/lxchat-1.1.3.apk"
        val payload = UpdateChecker.manifestPayload(
            "lxchat", "1.1.3", "1.1.0", evilUrl,
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        )
        // 用向量密钥签出合法签名（测试内联，避免依赖外部签名工具）。
        val sig = signWithTestKey(payload)
        val manifest = JSONObject()
            .put("product", "lxchat")
            .put("version", "1.1.3")
            .put("min_supported_version", "1.1.0")
            .put("url", evilUrl)
            .put("sha256", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
            .put("sig", sig)
            .toString()
        val info = UpdateChecker.evaluateManifest(manifest, "1.1.2", publicKeyB64)
        assertNotNull(info)
        assertEquals(UpdateConfig.DEFAULT_UPDATE_PAGE, info!!.url)
        assertTrue(UpdateConfig.isTrustedUrl(UpdateConfig.DEFAULT_UPDATE_PAGE))
    }

    @Test
    fun downgradeBelowCurrent_rejected() {
        val payload = UpdateChecker.manifestPayload(
            "lxchat", "1.0.5", "1.0.0",
            "https://activate.lxseek.com/lxchat/update/files/lxchat-1.0.5-arm64.apk",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        )
        val manifest = JSONObject()
            .put("product", "lxchat")
            .put("version", "1.0.5")
            .put("min_supported_version", "1.0.0")
            .put("url", "https://activate.lxseek.com/lxchat/update/files/lxchat-1.0.5-arm64.apk")
            .put("sha256", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
            .put("sig", signWithTestKey(payload))
            .toString()
        assertNull(UpdateChecker.evaluateManifest(manifest, "1.1.2", publicKeyB64))
    }

    @Test
    fun trustedUrl_rules() {
        assertTrue(UpdateConfig.isTrustedUrl("https://activate.lxseek.com/lxchat/update.json"))
        assertFalse(UpdateConfig.isTrustedUrl("http://activate.lxseek.com/lxchat/update.json"))
        assertFalse(UpdateConfig.isTrustedUrl("https://evil.example.com/lxchat.apk"))
        assertFalse(UpdateConfig.isTrustedUrl("https://activate.lxseek.com.evil.example.com/x"))
        assertFalse(UpdateConfig.isTrustedUrl(""))
    }

    /**
     * 用向量 TEST-ONLY 种子在测试内签名。签名使用 BouncyCastle 的 lightweight
     * Ed25519（与主代码 [Ed25519Verifier] 同一实现库），验证签名/验签闭环。
     */
    private fun signWithTestKey(payload: String): String {
        val seedHex = vector.getString("seedHex")
        val seed = ByteArray(32) { i ->
            seedHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        val signer = org.bouncycastle.crypto.signers.Ed25519Signer()
        signer.init(true, org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters(seed, 0))
        val msg = payload.toByteArray(Charsets.UTF_8)
        signer.update(msg, 0, msg.size)
        return org.bouncycastle.util.encoders.Base64.toBase64String(signer.generateSignature())
    }
}
