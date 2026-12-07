package com.lxseek.chat.membership

import com.lxseek.chat.util.UpdateConfig
import org.json.JSONObject

/**
 * 服务端错误 → 客户端激活结果的唯一映射（修复 B3）。
 *
 * lxchat-activate 当前契约：业务失败一律 HTTP 200 + `{"code":1,"msg":"<snake_case>"}`
 * （限流为 429，body 相同）。服务端后续修复可能引入 `already_lifetime` /
 * `invalid_plan` 等 msg，但仍保持 code 0/1；本映射同时兼容历史/未来的数字业务码
 * （2=已用、3=过期、5=试用已用、6=限流），避免旧客户端把一切失败都当成
 * "激活码无效"。
 *
 * §12.11：HTTP 426 的 `client_version_unsupported` 映射为
 * [ActivationResult.UpdateRequired]，UI 引导强制更新（同时 [com.lxseek.chat.util.UpdateGate]
 * 已置位，弹不可跳过的更新对话框）。
 *
 * 设计原则：**未知 msg 一律归为可重试的 [ActivationResult.NetworkError]**，
 * 绝不误判为 [ActivationResult.InvalidCode]（后者会误导用户以为码错了）。
 */
fun mapActivationFailure(
    code: Int,
    msg: String?,
    resp: JSONObject? = null,
): ActivationResult {
    when (msg?.trim().orEmpty()) {
        "invalid_code" -> return ActivationResult.InvalidCode
        "already_used" -> return ActivationResult.AlreadyUsed
        "expired" -> return ActivationResult.Expired
        "trial_already_used" -> return ActivationResult.TrialAlreadyUsed
        "order_not_paid" -> return ActivationResult.OrderNotPaid
        "yipay_query_failed", "internal_error" -> return ActivationResult.ServerError(msg.orEmpty().trim())
        "invalid_plan", "invalid_plan_id" -> return ActivationResult.InvalidPlan
        "already_lifetime" -> return ActivationResult.AlreadyLifetime
        "rate_limited" -> return ActivationResult.RateLimited
        "client_version_unsupported" -> {
            val min = resp?.optString("min_version", "").orEmpty().trim().removePrefix("v")
            val latest = resp?.optString("latest_version", "").orEmpty().trim().removePrefix("v")
            val rawUrl = resp?.optString("update_url", "").orEmpty().trim()
            val url = if (UpdateConfig.isTrustedUrl(rawUrl)) rawUrl else UpdateConfig.DEFAULT_UPDATE_PAGE
            return ActivationResult.UpdateRequired(
                minVersion = min,
                latestVersion = latest,
                updateUrl = url,
            )
        }
    }
    // 旧/未来数字业务码兜底（当前服务端不会返回 2/3/5/6）。
    return when (code) {
        2 -> ActivationResult.AlreadyUsed
        3 -> ActivationResult.Expired
        5 -> ActivationResult.TrialAlreadyUsed
        6 -> ActivationResult.RateLimited
        else -> ActivationResult.NetworkError
    }
}

/**
 * 下单失败原因归一化：把服务端 `msg` 映射为 [PaymentOrderOutcome] 的 reason 常量。
 */
fun mapPaymentFailureReason(msg: String?): String = when (msg?.trim().orEmpty()) {
    "already_lifetime" -> PaymentOrderOutcome.REASON_ALREADY_LIFETIME
    "invalid_plan", "invalid_plan_id" -> PaymentOrderOutcome.REASON_INVALID_PLAN
    "rate_limited" -> PaymentOrderOutcome.REASON_RATE_LIMITED
    // §12.11：版本闸门拒绝下单 → 引导强制更新。
    "client_version_unsupported" -> PaymentOrderOutcome.REASON_UPDATE_REQUIRED
    "yipay_query_failed", "internal_error" -> PaymentOrderOutcome.REASON_SERVER_ERROR
    else -> PaymentOrderOutcome.REASON_SERVER_ERROR
}
