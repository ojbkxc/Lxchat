package com.lxseek.chat.membership

import android.content.Context
import com.lxseek.chat.BuildConfig
import com.lxseek.chat.api.HttpClient
import com.lxseek.chat.util.DebugLog
import com.lxseek.chat.util.UpdateGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

/**
 * 远程实现（调 activate.lxseek.com，源站 140.245.103.211:443，经 Cloudflare 代理）。
 *
 * - [activate] → POST /api/activate_by_code（激活码激活）
 * - [verify] → POST /api/verify（联网验证凭证）
 * - [deactivate] → 本地清除凭证（远程不需要）
 * - [createPaymentOrder] → POST /api/create_payment（服务端生成订单 + 支付 URL）
 *
 * 特有方法（不在 [CloudApi] 接口里）：
 * - [trial]：首次免费三天试用
 * - [activateByOrder]：订单激活（DeepLink 回调后服务器查订单确认已支付）
 * - [renew]：续费（服务器在剩余时长上累加）
 * - [deviceStatus]：查询设备激活状态（卸载重装恢复用）
 *
 * 网络层用 [HttpClient.activationClient]（带证书锁定 + 10 秒超时，禁用代理）。
 * 凭证保存到 SharedPreferences；v2 凭证用内置 Ed25519 公钥离线验证
 * （[SignedCredential.verify]），v1 HMAC 仅作存量兼容（见 [LxchatV2Config]）。
 *
 * 错误语义（修复 M8）：网络故障 / 超时 / HTTP 5xx / JSON 解析失败一律映射为
 * NetworkError 类结果（可重试），绝不与"凭据无效"混淆；仅服务器明确返回
 * 业务失败码时才判定 Invalid。
 *
 * 重试（修复 M9）：瞬时故障（IOException / HTTP 5xx）自动重试一次（间隔 500ms），
 * 避免弱网下单次抖动导致激活/验证失败。
 *
 * @param baseUrl 远程激活服务地址，默认 `https://activate.lxseek.com`
 */
class RemoteCloudApi(
    private val context: Context,
    private val baseUrl: String = DEFAULT_BASE_URL,
) : CloudApi {

    /** 激活码激活 → POST /api/activate_by_code。 */
    override suspend fun activate(code: String, deviceId: String): ActivationResult {
        val body = JSONObject().apply {
            put(KEY_DEVICE_ID, deviceId)
            put(KEY_CODE, code)
        }
        return postActivation(PATH_ACTIVATE_BY_CODE, body)
    }

    /** 联网验证 → POST /api/verify。 */
    override suspend fun verify(deviceId: String): VerifyResult {
        val credential = readCredential() ?: return VerifyResult.NotFound
        val body = JSONObject().apply {
            put(KEY_DEVICE_ID, deviceId)
            // v2 客户端发送 credential_v2；v1 仅存量兼容（服务端 #4 两者都接受）。
            if (credential.v == LxchatV2.VERSION) {
                put(KEY_CREDENTIAL_V2, JSONObject(credential.toV2Json()))
            } else {
                // v1 请求保持原有五字段（不附加 v/issuedAt），与服务端契约一致。
                put(KEY_CREDENTIAL, JSONObject(credential.toV1Json()))
            }
        }
        return withContext(Dispatchers.IO) {
            try {
                val resp = doPost(PATH_VERIFY, body, retryTransient = true)
                    ?: return@withContext VerifyResult.NetworkError
                val code = resp.optInt(KEY_CODE, -1)
                // 服务端 verify 的 code 恒为 0（valid 表达业务结果）；非 0 说明是
                // 服务端/网关异常，按可重试网络错误处理，绝不据此判凭据无效。
                if (code != 0) return@withContext VerifyResult.NetworkError
                val valid = resp.optBoolean(KEY_VALID, false)
                if (!valid) return@withContext VerifyResult.Invalid

                // §12.3：新客户端只信 v2；没有 credential_v2 说明服务端未升级
                // （或响应被降级），按可重试错误处理，不采用 v1。
                if (resp.optJSONObject(KEY_CREDENTIAL_V2) == null) {
                    DebugLog.w(TAG, "verify response has no credential_v2; server not upgraded?")
                    return@withContext VerifyResult.NetworkError
                }
                // v2 验签/设备/来源/过期/新鲜度/防重放任一失败 → 判无效，不回退 HMAC。
                val refreshed = acceptV2Credential(resp, deviceId)
                    ?: return@withContext VerifyResult.Invalid
                // §12.8 T4：verify 返回的新凭证必须持久化。
                saveCredential(refreshed)
                VerifyResult.Valid(refreshed)
            } catch (_: IOException) {
                VerifyResult.NetworkError
            } catch (e: Exception) {
                // M8：解析等非预期异常按网络错误处理（可重试），不误判凭据无效。
                DebugLog.e(TAG, "verify failed", e)
                VerifyResult.NetworkError
            }
        }
    }

    /** 解绑：本地清除凭证（远程不需要）。 */
    override suspend fun deactivate(deviceId: String): Boolean {
        val credential = readCredential() ?: return false
        if (credential.deviceId != deviceId) return false
        clearCredential()
        return true
    }

    /**
     * 创建支付订单 → POST /api/create_payment。
     *
     * 服务端生成订单 + 支付 URL，返回 `{"code":0,"payment_url":"...","out_trade_no":"..."}`。
     * [planId] 非空时传给服务端，服务端按套餐定价；为空时回退旧逻辑（仅传 amount）。
     * 二元制下无档位参数，请求仍携带 `tier="Premium"` 以兼容既有服务器协议。
     *
     * B3/M8：失败时读取服务端 `msg` 并映射为明确 reason（already_lifetime /
     * invalid_plan / rate_limited / server_error / network），供 UI 显示准确提示。
     * 下单是非幂等的（每次调用生成新订单号），因此**不做自动重试**。
     */
    override suspend fun createPaymentOrder(
        deviceId: String,
        amount: String,
        planId: String,
    ): PaymentOrderOutcome = withContext(Dispatchers.IO) {
        try {
            val body = JSONObject().apply {
                put(KEY_DEVICE_ID, deviceId)
                if (planId.isNotEmpty()) put(KEY_PLAN_ID, planId)
                put(KEY_TIER, MembershipTier.Premium.name)
                put(KEY_AMOUNT, amount)
            }
            val resp = doPost(PATH_CREATE_PAYMENT, body, retryTransient = false)
                ?: return@withContext PaymentOrderOutcome.Failure(PaymentOrderOutcome.REASON_NETWORK)
            val code = resp.optInt(KEY_CODE, -1)
            if (code != 0) {
                val msg = resp.optString(KEY_MSG, "")
                DebugLog.w(TAG, "createPaymentOrder rejected: code=$code msg=$msg")
                return@withContext PaymentOrderOutcome.Failure(mapPaymentFailureReason(msg))
            }
            val paymentUrl = resp.optString(KEY_PAYMENT_URL, "")
            val outTradeNo = resp.optString(KEY_OUT_TRADE_NO, "")
            if (paymentUrl.isEmpty() || outTradeNo.isEmpty()) {
                DebugLog.e(TAG, "createPaymentOrder missing payment_url/out_trade_no: $resp")
                return@withContext PaymentOrderOutcome.Failure(PaymentOrderOutcome.REASON_SERVER_ERROR)
            }
            PaymentOrderOutcome.Success(outTradeNo = outTradeNo, paymentUrl = paymentUrl)
        } catch (e: IOException) {
            DebugLog.e(TAG, "createPaymentOrder network failure", e)
            PaymentOrderOutcome.Failure(PaymentOrderOutcome.REASON_NETWORK)
        } catch (e: Exception) {
            DebugLog.e(TAG, "createPaymentOrder failed", e)
            PaymentOrderOutcome.Failure(PaymentOrderOutcome.REASON_NETWORK)
        }
    }

    // ── RemoteCloudApi 特有方法 ─────────────────────────────────

    /** 首次免费三天试用 → POST /api/trial。 */
    suspend fun trial(deviceId: String): ActivationResult {
        val body = JSONObject().apply { put(KEY_DEVICE_ID, deviceId) }
        return postActivation(PATH_TRIAL, body)
    }

    /** 订单激活 → POST /api/activate_by_order。服务器查订单确认已支付后激活。 */
    suspend fun activateByOrder(deviceId: String, outTradeNo: String): ActivationResult {
        val body = JSONObject().apply {
            put(KEY_DEVICE_ID, deviceId)
            put(KEY_OUT_TRADE_NO, outTradeNo)
        }
        return postActivation(PATH_ACTIVATE_BY_ORDER, body)
    }

    /** 续费 → POST /api/renew。同 [activateByOrder]，服务器在剩余时长上累加。 */
    suspend fun renew(deviceId: String, outTradeNo: String): ActivationResult {
        val body = JSONObject().apply {
            put(KEY_DEVICE_ID, deviceId)
            put(KEY_OUT_TRADE_NO, outTradeNo)
        }
        return postActivation(PATH_RENEW, body)
    }

    /**
     * 查询设备激活状态（用于卸载重装恢复）。
     *
     * → POST /api/device_status
     * 响应：`{"code":0,"active":true,"tier":"Premium","expire_at":123,"credential":{...}}`
     * 或：`{"code":0,"active":false}`
     *
     * App 启动时若本地无凭证，调本方法查服务端：有有效激活则返回重签凭证，
     * 调用方保存到本地完成恢复。
     *
     * M8：网络故障返回 [DeviceStatusResult.NetworkError]（下次启动再试），
     * 不当作 Inactive。
     */
    suspend fun deviceStatus(deviceId: String): DeviceStatusResult {
        val body = JSONObject().apply { put(KEY_DEVICE_ID, deviceId) }
        return withContext(Dispatchers.IO) {
            try {
                val resp = doPost(PATH_DEVICE_STATUS, body, retryTransient = true)
                    ?: return@withContext DeviceStatusResult.NetworkError
                val code = resp.optInt(KEY_CODE, -1)
                // 服务端 device_status 的 code 恒为 0；非 0 视为服务端异常（可重试），
                // 不能当作 Inactive 清掉本地激活。
                if (code != 0) return@withContext DeviceStatusResult.NetworkError
                val active = resp.optBoolean(KEY_ACTIVE, false)
                if (!active) return@withContext DeviceStatusResult.Inactive
                // §12.3：只采用服务端签发的 v2 凭证；没有/验签失败都按网络错误
                // 处理（保留本地状态，等待服务端升级或重试），绝不采用 v1。
                val credential = acceptV2Credential(resp, deviceId)
                    ?: return@withContext DeviceStatusResult.NetworkError
                val tier = resp.optString(KEY_TIER, MembershipTier.Premium.name)
                val expireAt = resp.optLong(KEY_EXPIRE_AT, 0)
                DeviceStatusResult.Active(credential, tier, expireAt)
            } catch (_: IOException) {
                DeviceStatusResult.NetworkError
            } catch (e: Exception) {
                DebugLog.e(TAG, "deviceStatus failed", e)
                DeviceStatusResult.NetworkError
            }
        }
    }

    // ── 内部 helpers ─────────────────────────────────────────────

    /**
     * 从响应中解析并校验 `credential_v2`（§12.2/§12.3/§12.8 T4）。
     *
     * 校验：v==2、设备匹配、source 白名单、未过期、`issuedAt` ±5 分钟新鲜度、
     * Ed25519 验签、响应签名未被重复使用（防重放）。任一失败返回 null；
     * 调用方**不得回退到 v1**。
     */
    private fun acceptV2Credential(resp: JSONObject, expectedDeviceId: String): SignedCredential? {
        val obj = resp.optJSONObject(KEY_CREDENTIAL_V2) ?: return null
        val credential = LxchatV2.parseWire(obj) ?: run {
            DebugLog.e(TAG, "credential_v2 malformed")
            return null
        }
        val now = MembershipClock.now()
        if (!LxchatV2.acceptNetworkCredential(credential, expectedDeviceId, now)) {
            DebugLog.e(
                TAG,
                "credential_v2 rejected (device/source/expiry/freshness/signature/replay)",
            )
            return null
        }
        return credential
    }

    /**
     * 通用 POST 激活端点（trial / activate_by_code / activate_by_order / renew）。
     * 响应格式：`{"code":0,"credential":{...},"expire_at":123}`
     *
     * B4：这些端点全部**非幂等**（服务端在旧实现里会对同一订单/同设备重复加时长），
     * 因此不做任何自动重试；网络失败直接返回 NetworkError，由 UI/用户决定。
     */
    private suspend fun postActivation(path: String, body: JSONObject): ActivationResult =
        withContext(Dispatchers.IO) {
            try {
                val resp = doPost(path, body, retryTransient = false)
                    ?: return@withContext ActivationResult.NetworkError
                val code = resp.optInt(KEY_CODE, -1)
                if (code == 0) {
                    // §12.3：新客户端只采用服务端 Ed25519 v2 凭证。
                    // 缺失/验签失败 → ServerError（不回退 HMAC v1）。
                    val requestDeviceId = body.optString(KEY_DEVICE_ID, "")
                    val credential = acceptV2Credential(resp, requestDeviceId)
                        ?: return@withContext ActivationResult.ServerError("v2_credential_required")
                    saveCredential(credential)
                    ActivationResult.Success(credential)
                } else {
                    val msg = resp.optString(KEY_MSG, "")
                    DebugLog.w(TAG, "activation failed: path=$path code=$code msg=$msg")
                    mapActivationFailure(code, msg, resp)
                }
            } catch (_: IOException) {
                ActivationResult.NetworkError
            } catch (e: Exception) {
                DebugLog.e(TAG, "postActivation failed: path=$path", e)
                ActivationResult.NetworkError
            }
        }

    /**
     * 发 POST 请求，返回解析后的 JSONObject，null 表示网络错误/非 2xx 非 JSON。
     *
     * §12.11：所有请求体统一附带 `client_version`（服务端版本闸门依据；旧服务端
     * 忽略未知字段）。收到 **HTTP 426**（`msg=client_version_unsupported`）时，
     * 解析响应并写入 [UpdateGate]，供 UI 弹出不可跳过的强制更新对话框；响应体
     * 仍返回给调用方，由错误映射给出明确提示。任意成功响应会清除 [UpdateGate]
     * （服务端可能已调低 min）。
     *
     * B4：仅 [retryTransient] = true 的**幂等**请求（verify / device_status）允许
     * 对 IOException / HTTP 5xx 自动重试一次；激活、下单等非幂等端点必须传 false。
     *
     * 每个响应都会用 `Date` 头更新 [MembershipClock]，用于校正设备时钟超前。
     * HTTP 429 也按 JSON 解析（body 为 `{"code":1,"msg":"rate_limited"}`），
     * 以便上层给出"请求过于频繁"而不是笼统的网络错误。
     */
    private suspend fun doPost(
        path: String,
        body: JSONObject,
        retryTransient: Boolean,
    ): JSONObject? {
        val url = baseUrl.trimEnd('/') + path
        // §12.11：版本闸门依据（每个请求都带；服务端 require_version_after 之后
        // 缺失版本会被视为过旧）。
        body.put(KEY_CLIENT_VERSION, BuildConfig.VERSION_NAME)
        val request = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val maxAttempts = if (retryTransient) MAX_ATTEMPTS else 1
        var lastError: IOException? = null
        for (attempt in 0 until maxAttempts) {
            if (attempt > 0) delay(RETRY_DELAY_MILLIS)
            try {
                HttpClient.activationClient.newCall(request).execute().use { response ->
                    // 服务端/nginx 的 Date 头：用于本地过期判断的时钟校正（M3）。
                    MembershipClock.updateFromHttpDate(response.header("Date"))
                    if (response.isSuccessful) {
                        val raw = response.body.string()
                        val parsed = try {
                            JSONObject(raw)
                        } catch (e: Exception) {
                            DebugLog.e(TAG, "invalid JSON response: $raw", e)
                            null
                        }
                        // 成功响应说明服务端不再拒绝当前版本（min 可能已调低）。
                        if (parsed != null) UpdateGate.clear()
                        return parsed
                    }
                    if (response.code == 426) {
                        // §12.11.2 版本闸门：426 + client_version_unsupported。
                        val raw = response.body.string()
                        val parsed = try {
                            JSONObject(raw)
                        } catch (_: Exception) {
                            JSONObject().put(KEY_CODE, 1).put(KEY_MSG, MSG_VERSION_UNSUPPORTED)
                        }
                        UpdateGate.requireFromJson(parsed)
                        DebugLog.w(TAG, "HTTP 426 client_version_unsupported for $path")
                        return parsed
                    }
                    if (response.code == 429) {
                        val raw = response.body.string()
                        return try {
                            JSONObject(raw)
                        } catch (_: Exception) {
                            JSONObject().put(KEY_CODE, 1).put(KEY_MSG, "rate_limited")
                        }
                    }
                    // 5xx 视为瞬时故障可重试（仅幂等请求）；4xx 为确定性失败直接放弃。
                    if (retryTransient && response.code >= 500 && attempt < maxAttempts - 1) {
                        DebugLog.w(TAG, "HTTP ${response.code} (attempt ${attempt + 1}), retrying")
                    } else {
                        DebugLog.e(TAG, "HTTP ${response.code} for $path")
                        return null
                    }
                }
            } catch (e: IOException) {
                lastError = e
                if (retryTransient && attempt < maxAttempts - 1) {
                    DebugLog.w(TAG, "IO error (attempt ${attempt + 1}), retrying")
                }
            }
        }
        lastError?.let { DebugLog.e(TAG, "POST failed after retries: $path", it) }
        return null
    }

    // ── 持久化 helpers（与 LocalCloudApi 共用同一 prefs）─────────

    private fun prefs() = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun saveCredential(credential: SignedCredential) {
        prefs().edit().putString(KEY_CREDENTIAL_PREF, credential.toJson()).apply()
    }

    private fun readCredential(): SignedCredential? {
        val json = prefs().getString(KEY_CREDENTIAL_PREF, null) ?: return null
        return SignedCredential.fromJson(json)
    }

    private fun clearCredential() {
        prefs().edit().remove(KEY_CREDENTIAL_PREF).apply()
    }

    companion object {
        private const val TAG = "RemoteCloudApi"

        /** 远程激活服务默认地址（Cloudflare 代理，源站 140.245.103.211:443）。 */
        const val DEFAULT_BASE_URL = "https://activate.lxseek.com"

        // API 路径
        private const val PATH_TRIAL = "/api/trial"
        private const val PATH_ACTIVATE_BY_CODE = "/api/activate_by_code"
        private const val PATH_ACTIVATE_BY_ORDER = "/api/activate_by_order"
        private const val PATH_VERIFY = "/api/verify"
        private const val PATH_RENEW = "/api/renew"
        private const val PATH_CREATE_PAYMENT = "/api/create_payment"
        private const val PATH_DEVICE_STATUS = "/api/device_status"

        // 请求/响应字段名（与服务器端 Go 实现一致）
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_CODE = "code"
        private const val KEY_OUT_TRADE_NO = "out_trade_no"
        private const val KEY_CREDENTIAL = "credential"
        private const val KEY_PLAN_ID = "plan_id"
        private const val KEY_TIER = "tier"
        private const val KEY_AMOUNT = "amount"
        private const val KEY_PAYMENT_URL = "payment_url"
        private const val KEY_ACTIVE = "active"

        private const val KEY_VALID = "valid"
        private const val KEY_EXPIRE_AT = "expire_at"
        private const val KEY_MSG = "msg"
        private const val KEY_CREDENTIAL_V2 = "credential_v2"
        /** §12.11：所有请求携带的客户端版本号（服务端版本闸门依据）。 */
        private const val KEY_CLIENT_VERSION = "client_version"
        /** §12.11.2：服务端闸门拒绝时的 msg。 */
        private const val MSG_VERSION_UNSUPPORTED = "client_version_unsupported"

        // M9：仅幂等请求的重试策略（1 次重试 = 共 2 次尝试）。
        private const val MAX_ATTEMPTS = 2
        private const val RETRY_DELAY_MILLIS = 500L

        // 与 LocalCloudApi 共用同一 SharedPreferences，离线时本地验证仍可用
        private const val PREF_NAME = "lxchat_activation"
        private const val KEY_CREDENTIAL_PREF = "credential"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}