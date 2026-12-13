package com.lxseek.chat.share

import java.io.InputStream
import java.io.OutputStream

internal object SharedRasterPolicy {
    const val MAX_BYTES = 20L * 1024 * 1024
    private const val MAX_PIXELS = 32L * 1024 * 1024
    private const val MAX_EDGE = 32768

    fun <T> singleUri(extra: T?, clips: List<T?>): T? {
        if (clips.size > 1 || (clips.size == 1 && clips[0] == null)) return null
        val clip = clips.singleOrNull()
        if (extra != null && clip != null && extra != clip) return null
        return extra ?: clip
    }

    fun sizeAllowed(width: Int, height: Int): Boolean =
        width in 1..MAX_EDGE && height in 1..MAX_EDGE && width.toLong() * height <= MAX_PIXELS

    /** Reject an over-cap stream before writing the chunk that would exceed the cap. */
    fun copyBounded(input: InputStream, output: OutputStream, checkActive: () -> Unit): Boolean {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            checkActive()
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), MAX_BYTES - total + 1).toInt())
            if (count < 0) return total > 0
            total += count
            if (total > MAX_BYTES) return false
            output.write(buffer, 0, count)
        }
    }

    fun rasterMime(header: ByteArray, count: Int): String? {
        fun byteAt(index: Int): Int = header[index].toInt() and 0xff
        fun matches(offset: Int, bytes: IntArray): Boolean =
            count >= offset + bytes.size && bytes.indices.all { byteAt(offset + it) == bytes[it] }
        return when {
            matches(0, intArrayOf(137, 80, 78, 71, 13, 10, 26, 10)) -> "image/png"
            matches(0, intArrayOf(255, 216, 255)) -> "image/jpeg"
            matches(0, intArrayOf(82, 73, 70, 70)) && matches(8, intArrayOf(87, 69, 66, 80)) -> "image/webp"
            else -> null
        }
    }
}

/** A stale collector must neither consume the receipt nor add it to an unbound draft. */
internal fun canAttachSharedImage(
    draftId: String?,
    selectedId: String?,
    draftStillOwned: Boolean,
    pendingNavigation: Boolean,
    switching: Boolean,
    pendingSend: Boolean,
): Boolean = draftId == selectedId && draftStillOwned && !pendingNavigation && !switching && !pendingSend
