package com.lxseek.chat.util

import com.lxseek.chat.viewmodel.StreamingTtsSpeaker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemTtsQueueTest {
    @Test
    fun trailingPeriodWaitsForContextAcrossSnapshots() {
        val segments = mutableListOf<String>()
        val speaker = StreamingTtsSpeaker({ "system" }, { 1f }) { segment, _, _ ->
            segments.add(segment)
        }
        val sentence = "版本 1.2.3 耗时 3.14 秒。"
        speaker.onStreamText("reply", "版本 1.")
        speaker.onStreamText("reply", "版本 1.2.")
        speaker.onStreamText("reply", "版本 1.2.3 耗时 3.")
        assertTrue(segments.isEmpty())
        speaker.onStreamText("reply", sentence + "Done.")
        speaker.onStreamText("reply", sentence + "Done. Next.")
        assertEquals(listOf(sentence, "Done."), segments)
        speaker.onStreamEnd("reply", sentence + "Done. Next.")
        speaker.onStreamEnd("reply", sentence + "Done. Next.")
        assertEquals(listOf(sentence, "Done.", " Next."), segments)
    }

    @Test
    fun cumulativeSnapshotsKeepFenceIntactUntilItCloses() {
        val segments = mutableListOf<String>()
        val speaker = StreamingTtsSpeaker({ "system" }, { 1f }) { segment, _, _ ->
            segments.add(segment)
        }
        val opening = "说明。```kotlin\n"
        val inside = opening + "println(42)\n"
        val block = "```kotlin\nprintln(42)\n```"

        speaker.onStreamText("reply", opening)
        speaker.onStreamText("reply", inside)
        speaker.onStreamText("reply", inside)
        assertEquals(listOf("说明。"), segments)

        val complete = inside + "```\n接下来。最后"
        speaker.onStreamText("reply", complete)
        speaker.onStreamEnd("reply", complete)
        assertEquals(listOf("说明。", block + "\n", "接下来。", "最后"), segments)
        assertEquals("reply", speaker.spokeFor)
    }

    @Test
    fun aFenceSplitAcrossUpdatesDoesNotConsumeFollowingText() {
        val segments = mutableListOf<String>()
        val speaker = StreamingTtsSpeaker({ "system" }, { 1f }) { segment, _, _ ->
            segments.add(segment)
        }
        speaker.onStreamText("reply", "开头。``")
        speaker.onStreamText("reply", "开头。```\ncode")
        speaker.onStreamText("reply", "开头。```\ncode\n``")
        assertEquals(listOf("开头。"), segments)
        speaker.onStreamText("reply", "开头。```\ncode\n```\n结尾。")
        assertEquals(listOf("开头。", "```\ncode\n```\n", "结尾。"), segments)
    }

    @Test
    fun replacedAndDuplicateCallbacksDoNotClearCurrentPlayback() {
        val queue = SystemTtsQueue(maxPending = 4)
        queue.enqueue("old", append = false)
        queue.enqueue("old-tail", append = true)
        queue.enqueue("new", append = false)
        queue.enqueue("new-tail", append = true)

        assertFalse(queue.start("old", nowMs = 100L))
        assertFalse(queue.finish("old-tail"))
        assertTrue(queue.finish("new"))
        assertFalse(queue.finish("new"))
        assertTrue(queue.active)
        assertTrue(queue.finish("new-tail"))
        assertFalse(queue.active)
    }

    @Test
    fun clearCancelsBothKindsOfUninitializedPlayback() {
        val queue = SystemTtsQueue(maxPending = 2)
        queue.buffer(SystemTtsRequest("manual", "zh", 1f), append = false)
        queue.buffer(SystemTtsRequest("stream", "zh", 1f), append = true)
        queue.enqueue("playing", append = false)
        queue.clear()

        assertTrue(queue.drain().isEmpty())
        assertFalse(queue.start("playing", nowMs = 100L))
        assertFalse(queue.finish("playing"))
        assertFalse(queue.active)
    }

    @Test
    fun bufferedReplacementAndStreamingTailDrainInOrder() {
        val queue = SystemTtsQueue(maxPending = 2)
        val head = SystemTtsRequest("new message", "en", 0.8f)
        val first = SystemTtsRequest("first", "zh", 1f)
        val next = SystemTtsRequest("next", "system", 1.2f)
        queue.buffer(SystemTtsRequest("old", "system", 1f), append = true)
        queue.buffer(head, append = false)
        queue.buffer(SystemTtsRequest("overflow", "en", 1f), append = true)
        queue.buffer(first, append = true)
        queue.buffer(next, append = true)

        assertEquals(listOf(head to false, first to true, next to true), queue.drain())
        assertTrue(queue.drain().isEmpty())
    }

    @Test
    fun longUtteranceDeadlineIsNotExtendedByLateStartsOrEnqueue() {
        val queue = SystemTtsQueue(maxPending = 2)
        queue.enqueue("long", append = false, playbackTimeoutMs = 120_000L)
        assertEquals(30_000L, queue.nextTimeoutMs(nowMs = 0L, waitingGraceMs = 30_000L))
        assertTrue(queue.start("long", nowMs = 1_000L))
        queue.enqueue("queued", append = true, playbackTimeoutMs = 40_000L)
        assertTrue(queue.start("long", nowMs = 60_000L))
        assertEquals(61_000L, queue.nextTimeoutMs(nowMs = 60_000L, waitingGraceMs = 30_000L))
        assertTrue(queue.finish("long"))
        assertEquals(30_000L, queue.nextTimeoutMs(nowMs = 60_000L, waitingGraceMs = 30_000L))
    }

    @Test
    fun missingStartRecoveryHasABoundedPlaybackDeadline() {
        val queue = SystemTtsQueue(maxPending = 2)
        queue.enqueue("long", append = false, playbackTimeoutMs = 120_000L)
        queue.enqueue("queued", append = true, playbackTimeoutMs = 40_000L)
        assertTrue(queue.recoverMissingStart(nowMs = 30_000L))
        assertFalse(queue.recoverMissingStart(nowMs = 40_000L))
        assertEquals(110_000L, queue.nextTimeoutMs(nowMs = 40_000L, waitingGraceMs = 30_000L))
        assertTrue(queue.finish("long"))
        assertTrue(queue.start("queued", nowMs = 55_000L))
        assertEquals(20_000L, queue.nextTimeoutMs(nowMs = 75_000L, waitingGraceMs = 30_000L))
    }

    @Test
    fun splittingKeepsAllCharactersWithoutBreakingEmoji() {
        val text = "甲乙🙂丙丁 English words"
        val chunks = splitSystemTtsText(text, limit = 3)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.any { it.contains("🙂") })
        assertTrue(chunks.all { it.length <= 3 })
        assertEquals(listOf("abc ", "def"), splitSystemTtsText("abc def", limit = 5))
    }
}
