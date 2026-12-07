package com.lxseek.chat.membership

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * 会员域的可信时钟（修复 M3：设备时钟超前导致本地判过期并清空付费态）。
 *
 * 激活服务器的每个 HTTP 响应都带 `Date` 头（nginx 生成）。客户端据此计算
 * `serverTime - deviceTime` 偏移，后续本地凭证过期判断使用校正后的时间，
 * 避免用户手动调快设备时钟后"已付费却被判过期"。
 *
 * 纯 JVM 实现（无 Android 依赖），便于单元测试。
 */
object MembershipClock {

    /** 超过一年的偏移视为不可信（防止异常/恶意 Date 头把时间推到极端值）。 */
    private const val MAX_TRUSTED_OFFSET_MILLIS = 365L * 24L * 60L * 60L * 1000L

    @Volatile
    private var offsetMillis: Long = 0L

    @Volatile
    private var offsetKnown: Boolean = false

    private val httpDateFormat = SimpleDateFormat(
        "EEE, dd MMM yyyy HH:mm:ss zzz",
        Locale.US,
    ).apply {
        timeZone = TimeZone.getTimeZone("GMT")
    }

    /** 当前可信时间（epoch millis）：设备时钟 + 最近一次服务端 Date 偏移。 */
    fun now(): Long = System.currentTimeMillis() + offsetMillis

    /** 是否已经从服务端响应获得过可信偏移。 */
    val hasServerOffset: Boolean
        get() = offsetKnown

    /**
     * 用 HTTP `Date` 响应头更新偏移。解析失败、为空或偏移超出可信范围时忽略。
     * `SimpleDateFormat` 非线程安全，故方法加锁。
     */
    @Synchronized
    fun updateFromHttpDate(dateHeader: String?) {
        val raw = dateHeader?.trim().orEmpty()
        if (raw.isEmpty()) return
        val serverMillis = try {
            httpDateFormat.parse(raw)?.time
        } catch (_: Exception) {
            null
        } ?: return
        val candidate = serverMillis - System.currentTimeMillis()
        if (candidate > MAX_TRUSTED_OFFSET_MILLIS || candidate < -MAX_TRUSTED_OFFSET_MILLIS) {
            return
        }
        offsetMillis = candidate
        offsetKnown = true
    }

    /** 测试/诊断用：清除已学习的偏移。 */
    @Synchronized
    fun reset() {
        offsetMillis = 0L
        offsetKnown = false
    }
}
