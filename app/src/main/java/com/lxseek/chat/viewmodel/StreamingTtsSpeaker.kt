package com.lxseek.chat.viewmodel

import com.lxseek.chat.util.TtsManager

/**
 * Feeds the streaming assistant reply into [TtsManager.speakQueued] sentence-by-sentence, so
 * read-aloud starts while generation is still running instead of waiting for the full text
 * to commit. Tracks how much of the message was already queued; on stream end only the
 * not-yet-spoken tail is appended.
 *
 * onStreamText/onStreamEnd 可能从不同协程交错调用，由同一把锁保护已朗读游标。
 * Markdown（跨段切断）：``` 围栏代码块内的换行不算句读，代码块整体保持完整，
 * 在块闭合或流结束时一次性入队，避免代码被 \n 逐行切碎朗读。
 */
internal class StreamingTtsSpeaker(
    private val language: () -> String,
    private val rate: () -> Float,
    private val speakSegment: (String, String, Float) -> Boolean = { segment, lang, speed ->
        val plain = TtsManager.stripMarkdown(segment)
        plain.isNotBlank() && TtsManager.speakQueued(plain, lang, speed)
    },
) {
    private var messageId: String? = null
    private var spokenUpTo = 0

    /** Id of the last message for which at least one chunk was actually queued. */
    @Volatile var spokeFor: String? = null
        private set

    @Synchronized
    fun onStreamText(id: String, rawText: String) {
        if (messageId != id) {
            messageId = id
            spokenUpTo = 0
        }
        if (rawText.length < spokenUpTo) {
            spokenUpTo = rawText.length
        }
        // 每次收到的是全文快照；未朗读区从围栏外重新扫描，不能沿用上次扫描结束时的状态。
        var inFencedCode = false
        var i = spokenUpTo
        while (i < rawText.length) {
            // 围栏边界：进入代码块前先把块外的正文按句切出去；块内一律不切分。
            if (rawText.startsWith(CODE_FENCE, i)) {
                if (!inFencedCode && i > spokenUpTo) {
                    enqueue(rawText.substring(spokenUpTo, i))
                    spokenUpTo = i
                }
                inFencedCode = !inFencedCode
                i += CODE_FENCE.length
                continue
            }
            if (inFencedCode) {
                i++
                continue
            }
            val c = rawText[i]
            // 快照末尾的点可能属于小数、版本号或域名，等到下一字符或流结束再断句。
            val isEnder = c in SENTENCE_ENDERS ||
                (c == '.' && rawText.getOrNull(i + 1)?.isWhitespace() == true)
            val isPause = c in PAUSE_MARKS
            if (isEnder || (isPause && i - spokenUpTo >= MIN_PAUSE_SEGMENT)) {
                enqueue(rawText.substring(spokenUpTo, i + 1))
                spokenUpTo = i + 1
            }
            i++
        }
    }

    /** After the stream commits, speak only the tail that was never queued mid-stream. */
    @Synchronized
    fun onStreamEnd(id: String, rawText: String) {
        if (messageId != id) {
            messageId = id
            spokenUpTo = 0
        }
        if (rawText.length < spokenUpTo) {
            spokenUpTo = rawText.length
        }
        if (spokenUpTo < rawText.length) {
            enqueue(rawText.substring(spokenUpTo))
            spokenUpTo = rawText.length
        }
    }

    private fun enqueue(segment: String) {
        if (speakSegment(segment, language(), rate())) {
            spokeFor = messageId
        }
    }

    companion object {
        private const val MIN_PAUSE_SEGMENT = 24
        private const val SENTENCE_ENDERS = "。！？!?；;\n"
        private const val PAUSE_MARKS = "，,、：:"
        private const val CODE_FENCE = "```"
    }
}
