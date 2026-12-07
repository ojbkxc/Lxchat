package com.lxseek.chat.membership

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/**
 * M3 回归：用服务端 HTTP `Date` 头校正设备时钟，避免"设备时钟超前 →
 * 已付费被误判过期 → DataStore 付费态被清空"。
 */
class MembershipClockTest {

    private val format = SimpleDateFormat(
        "EEE, dd MMM yyyy HH:mm:ss zzz",
        Locale.US,
    ).apply { timeZone = TimeZone.getTimeZone("GMT") }

    @After
    fun tearDown() {
        MembershipClock.reset()
    }

    @Test
    fun learnsOffsetFromServerDate() {
        MembershipClock.reset()
        val serverNow = System.currentTimeMillis() + 90_000L
        MembershipClock.updateFromHttpDate(format.format(Date(serverNow)))
        assertTrue(MembershipClock.hasServerOffset)
        val delta = MembershipClock.now() - serverNow
        assertTrue("delta=$delta", abs(delta) < 5_000L)
    }

    @Test
    fun ignoresGarbageDate() {
        MembershipClock.reset()
        MembershipClock.updateFromHttpDate(null)
        MembershipClock.updateFromHttpDate("")
        MembershipClock.updateFromHttpDate("not a date")
        assertFalse(MembershipClock.hasServerOffset)
    }

    @Test
    fun ignoresAbsurdOffset() {
        MembershipClock.reset()
        val tenYearsAhead = System.currentTimeMillis() + 10L * 365L * 24L * 60L * 60L * 1000L
        MembershipClock.updateFromHttpDate(format.format(Date(tenYearsAhead)))
        assertFalse(MembershipClock.hasServerOffset)
    }
}
