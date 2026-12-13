package com.lxseek.chat.util

internal data class SystemTtsRequest(val text: String, val language: String, val rate: Float)

/** Accessed under TtsManager's system playback lock. Android reports events by ID, not queue order. */
internal class SystemTtsQueue(private val maxPending: Int) {
    private val ids = mutableMapOf<String, Long>()
    private var startedId: String? = null
    private var startedDeadlineMs = 0L
    private val pending = ArrayDeque<SystemTtsRequest>()
    private var replacement: SystemTtsRequest? = null
    val active: Boolean get() = ids.isNotEmpty()

    fun buffer(request: SystemTtsRequest, append: Boolean) {
        if (!append) {
            pending.clear()
            replacement = request
        } else {
            if (pending.size == maxPending) pending.removeFirst()
            pending.addLast(request)
        }
    }

    fun drain(): List<Pair<SystemTtsRequest, Boolean>> = buildList {
        replacement?.let { add(it to false) }
        for (request in pending) add(request to true)
        replacement = null
        pending.clear()
    }

    fun enqueue(id: String, append: Boolean, playbackTimeoutMs: Long = 0L) {
        if (!append) {
            ids.clear()
            startedId = null
        }
        ids[id] = playbackTimeoutMs
    }

    fun start(id: String?, nowMs: Long): Boolean {
        if (id == null) return false
        val timeout = ids[id] ?: return false
        if (id != startedId) {
            startedId = id
            startedDeadlineMs = nowMs + timeout
        }
        return true
    }

    /** Some engines speak without reporting onStart; trust the first positive platform probe once. */
    fun recoverMissingStart(nowMs: Long): Boolean =
        startedId == null && start(ids.keys.firstOrNull(), nowMs)

    fun nextTimeoutMs(nowMs: Long, waitingGraceMs: Long): Long =
        if (startedId != null) (startedDeadlineMs - nowMs).coerceAtLeast(1) else waitingGraceMs

    fun finish(id: String?): Boolean {
        if (id == null || ids.remove(id) == null) return false
        if (id == startedId) startedId = null
        return true
    }

    fun clear() {
        replacement = null
        pending.clear()
        ids.clear()
        startedId = null
    }
}

/** Android limits each speak request in UTF-16 units, not Unicode code points. */
internal fun splitSystemTtsText(text: String, limit: Int): List<String> {
    require(limit >= 2)
    return buildList {
        var start = 0
        while (start < text.length) {
            var end = start + minOf(text.length - start, limit)
            if (end < text.length) {
                if (text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
                // Prefer a readable boundary near the limit, without deleting any input.
                val scanUntil = start + (end - start) / 2
                var boundary = end
                while (boundary > scanUntil && !text[boundary - 1].isWhitespace()) boundary--
                if (boundary > scanUntil) end = boundary
            }
            add(text.substring(start, end))
            start = end
        }
    }
}
