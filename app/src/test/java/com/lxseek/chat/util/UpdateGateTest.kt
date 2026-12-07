package com.lxseek.chat.util

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** 服务端版本闸门（HTTP 426 client_version_unsupported）解析单测（§12.11.2）。 */
class UpdateGateTest {

    @Before
    fun setUp() {
        UpdateGate.reset()
    }

    @After
    fun tearDown() {
        UpdateGate.reset()
    }

    @Test
    fun requireFromJson_setsForcedUpdateRequirement() {
        val resp = JSONObject()
            .put("code", 1)
            .put("msg", "client_version_unsupported")
            .put("min_version", "1.1.0")
            .put("latest_version", "1.1.2")
            .put("update_url", "https://activate.lxseek.com/lxchat/download")
        val req = UpdateGate.requireFromJson(resp)
        assertNotNull(req)
        assertEquals("1.1.0", req!!.minVersion)
        assertEquals("1.1.2", req.latestVersion)
        assertEquals("https://activate.lxseek.com/lxchat/download", req.updateUrl)
        assertEquals(req, UpdateGate.required.value)
    }

    @Test
    fun requireFromJson_untrustedUrlFallsBackToOfficialPage() {
        val resp = JSONObject()
            .put("code", 1)
            .put("msg", "client_version_unsupported")
            .put("min_version", "1.1.0")
            .put("latest_version", "1.1.2")
            .put("update_url", "https://evil.example.com/lxchat.apk")
        val req = UpdateGate.requireFromJson(resp)
        assertEquals(UpdateConfig.DEFAULT_UPDATE_PAGE, req!!.updateUrl)
    }

    @Test
    fun requireFromJson_ignoresNonGateResponses() {
        assertNull(UpdateGate.requireFromJson(null))
        assertNull(UpdateGate.requireFromJson(JSONObject().put("code", 1).put("msg", "rate_limited")))
        assertNull(UpdateGate.required.value)
    }

    @Test
    fun clear_releasesGate() {
        UpdateGate.requireFromJson(
            JSONObject().put("msg", "client_version_unsupported").put("min_version", "1.1.0")
        )
        assertNotNull(UpdateGate.required.value)
        UpdateGate.clear()
        assertNull(UpdateGate.required.value)
    }
}
