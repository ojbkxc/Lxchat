package com.lxseek.chat.membership

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B3 回归：服务端 `msg` → 客户端结果的映射。
 *
 * 关键不变量：未知/空的 msg 必须是**可重试**的 NetworkError，绝不能是
 * InvalidCode（否则会把服务端故障显示成"激活码无效"）。
 */
class ActivationErrorMapperTest {

    @Test
    fun knownServerMessagesMapToPreciseResults() {
        assertEquals(ActivationResult.InvalidCode, mapActivationFailure(1, "invalid_code"))
        assertEquals(ActivationResult.AlreadyUsed, mapActivationFailure(1, "already_used"))
        assertEquals(ActivationResult.Expired, mapActivationFailure(1, "expired"))
        assertEquals(ActivationResult.TrialAlreadyUsed, mapActivationFailure(1, "trial_already_used"))
        assertEquals(ActivationResult.OrderNotPaid, mapActivationFailure(1, "order_not_paid"))
        assertEquals(ActivationResult.InvalidPlan, mapActivationFailure(1, "invalid_plan"))
        assertEquals(ActivationResult.InvalidPlan, mapActivationFailure(1, "invalid_plan_id"))
        assertEquals(ActivationResult.AlreadyLifetime, mapActivationFailure(1, "already_lifetime"))
        assertEquals(ActivationResult.RateLimited, mapActivationFailure(1, "rate_limited"))
    }

    @Test
    fun legacyNumericCodesStillMap() {
        assertEquals(ActivationResult.AlreadyUsed, mapActivationFailure(2, ""))
        assertEquals(ActivationResult.Expired, mapActivationFailure(3, ""))
        assertEquals(ActivationResult.TrialAlreadyUsed, mapActivationFailure(5, ""))
        assertEquals(ActivationResult.RateLimited, mapActivationFailure(6, ""))
    }

    @Test
    fun unknownOrBlankMessageIsRetryableNotInvalidCode() {
        assertEquals(ActivationResult.NetworkError, mapActivationFailure(1, "something_new"))
        assertEquals(ActivationResult.NetworkError, mapActivationFailure(1, ""))
        assertEquals(ActivationResult.NetworkError, mapActivationFailure(1, null))
        assertEquals(ActivationResult.NetworkError, mapActivationFailure(99, "unknown"))
    }

    @Test
    fun serverErrorsKeepTheMessageForDiagnostics() {
        val upstream = mapActivationFailure(1, "yipay_query_failed")
        assertTrue(upstream is ActivationResult.ServerError)
        assertEquals("yipay_query_failed", (upstream as ActivationResult.ServerError).message)

        val internal = mapActivationFailure(1, "internal_error")
        assertTrue(internal is ActivationResult.ServerError)
    }

    @Test
    fun paymentFailureReasonsAreNormalized() {
        assertEquals(
            PaymentOrderOutcome.REASON_ALREADY_LIFETIME,
            mapPaymentFailureReason("already_lifetime"),
        )
        assertEquals(
            PaymentOrderOutcome.REASON_INVALID_PLAN,
            mapPaymentFailureReason("invalid_plan"),
        )
        assertEquals(
            PaymentOrderOutcome.REASON_INVALID_PLAN,
            mapPaymentFailureReason("invalid_plan_id"),
        )
        assertEquals(
            PaymentOrderOutcome.REASON_RATE_LIMITED,
            mapPaymentFailureReason("rate_limited"),
        )
        assertEquals(
            PaymentOrderOutcome.REASON_UPDATE_REQUIRED,
            mapPaymentFailureReason("client_version_unsupported"),
        )
        assertEquals(
            PaymentOrderOutcome.REASON_SERVER_ERROR,
            mapPaymentFailureReason("internal_error"),
        )
        assertEquals(
            PaymentOrderOutcome.REASON_SERVER_ERROR,
            mapPaymentFailureReason("unexpected"),
        )
        assertFalse(mapPaymentFailureReason("already_lifetime") == PaymentOrderOutcome.REASON_NETWORK)
    }

    @Test
    fun versionGateMapsToUpdateRequiredWithTrustedUrl() {
        val resp = org.json.JSONObject()
            .put("code", 1)
            .put("msg", "client_version_unsupported")
            .put("min_version", "1.1.0")
            .put("latest_version", "1.1.2")
            .put("update_url", "https://activate.lxseek.com/lxchat/download")
        val result = mapActivationFailure(1, "client_version_unsupported", resp)
        assertTrue(result is ActivationResult.UpdateRequired)
        result as ActivationResult.UpdateRequired
        assertEquals("1.1.0", result.minVersion)
        assertEquals("1.1.2", result.latestVersion)
        assertEquals("https://activate.lxseek.com/lxchat/download", result.updateUrl)
    }

    @Test
    fun versionGateUntrustedUrlFallsBackToOfficialPage() {
        val resp = org.json.JSONObject()
            .put("msg", "client_version_unsupported")
            .put("min_version", "1.1.0")
            .put("update_url", "https://evil.example.com/lxchat.apk")
        val result = mapActivationFailure(1, "client_version_unsupported", resp)
        assertTrue(result is ActivationResult.UpdateRequired)
        assertEquals(
            com.lxseek.chat.util.UpdateConfig.DEFAULT_UPDATE_PAGE,
            (result as ActivationResult.UpdateRequired).updateUrl,
        )
    }
}
