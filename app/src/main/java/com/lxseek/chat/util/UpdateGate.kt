package com.lxseek.chat.util

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * 服务端版本闸门（§12.11.2）在客户端的落点。
 *
 * 服务端对低于 `min_supported_version` 的 lxchat 客户端返回
 * **HTTP 426** + `{"code":1,"msg":"client_version_unsupported",
 * "min_version":"<min>","latest_version":"<latest>","update_url":"..."}`。
 *
 * [RemoteCloudApi] 在收到 426 时调用 [requireFromJson]：即使调用方把该响应当作
 * 普通网络错误处理，UI 也能通过 [required] 观察到"必须更新"，弹出不可跳过的
 * 更新对话框。任意一次成功响应（code=0）会调用 [clear] 解除（服务端可能调低 min）。
 */
object UpdateGate {

    data class Requirement(
        /** 服务端要求的最低支持版本（低于它强制更新）。 */
        val minVersion: String,
        /** 服务端最新版本号（用于展示）。 */
        val latestVersion: String,
        /** 更新入口（已校验为可信域，否则回退 [UpdateConfig.DEFAULT_UPDATE_PAGE]）。 */
        val updateUrl: String,
    )

    private val _required = MutableStateFlow<Requirement?>(null)
    val required: StateFlow<Requirement?> = _required.asStateFlow()

    /**
     * 从 426 响应体提取强制更新要求；不是版本闸门响应时返回 null（不改变状态）。
     * 一旦识别成功即置为强制更新，直到任意请求成功或进程重启。
     */
    fun requireFromJson(resp: JSONObject?): Requirement? {
        if (resp == null) return null
        val msg = resp.optString(KEY_MSG, "").trim()
        if (!msg.equals(MSG_VERSION_UNSUPPORTED, ignoreCase = true)) return null
        val min = resp.optString(KEY_MIN_VERSION, "").trim().removePrefix("v")
        val latest = resp.optString(KEY_LATEST_VERSION, "").trim().removePrefix("v")
        val rawUrl = resp.optString(KEY_UPDATE_URL, "").trim()
        val url = if (UpdateConfig.isTrustedUrl(rawUrl)) rawUrl else UpdateConfig.DEFAULT_UPDATE_PAGE
        val requirement = Requirement(
            minVersion = min,
            latestVersion = latest,
            updateUrl = url,
        )
        _required.value = requirement
        return requirement
    }

    /** 服务端已不再拒绝当前版本（收到成功响应）时解除。 */
    fun clear() {
        _required.value = null
    }

    /** 测试用：重置状态。 */
    fun reset() {
        _required.value = null
    }

    private const val KEY_MSG = "msg"
    private const val KEY_MIN_VERSION = "min_version"
    private const val KEY_LATEST_VERSION = "latest_version"
    private const val KEY_UPDATE_URL = "update_url"
    private const val MSG_VERSION_UNSUPPORTED = "client_version_unsupported"
}
