package com.lxseek.chat.util

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.URI

/**
 * Opens attachment sources without assuming that every source is a ContentResolver URI.
 *
 * Composer-owned attachments are copied to app-private storage and represented as bare absolute
 * paths. Those paths must be opened directly; ContentResolver only owns URI-backed sources.
 */
object AttachmentSourceReader {

    fun open(context: Context, source: String): InputStream? =
        open(source) { uriSource ->
            context.contentResolver.openInputStream(Uri.parse(uriSource))
        }

    fun readText(context: Context, source: String, maxChars: Int): String? =
        readText(source, maxChars) { uriSource ->
            context.contentResolver.openInputStream(Uri.parse(uriSource))
        }

    internal fun open(
        source: String,
        uriOpener: (String) -> InputStream?,
    ): InputStream? = try {
        when {
            source.startsWith("file:", ignoreCase = true) ->
                FileInputStream(File(URI(source)))
            File(source).isAbsolute ->
                FileInputStream(source)
            else ->
                uriOpener(source)
        }
    } catch (_: Exception) {
        null
    }

    internal fun readText(
        source: String,
        maxChars: Int,
        uriOpener: (String) -> InputStream?,
    ): String? {
        require(maxChars >= 0)
        return try {
            open(source, uriOpener)?.use { input ->
                if (maxChars == 0) return@use ""
                val bytes = PushbackInputStream(input.buffered(), 3)
                val charset = readBom(bytes)
                val reader = bytes.bufferedReader(charset)
                val result = StringBuilder(minOf(maxChars, 8_192))
                val buffer = CharArray(minOf(maxChars.coerceAtLeast(1), 8_192))
                while (result.length < maxChars) {
                    val read = reader.read(
                        buffer,
                        0,
                        minOf(buffer.size, maxChars - result.length),
                    )
                    if (read <= 0) break
                    result.append(buffer, 0, read)
                }
                // The budget is measured in UTF-16 units. A boundary within an emoji
                // or another supplementary code point must not yield an unpaired surrogate.
                if (result.length == maxChars && result.lastOrNull()?.isHighSurrogate() == true) {
                    result.setLength(result.length - 1)
                }
                result.toString()
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Only a leading BOM selects a Unicode encoding. Plain attachments default to UTF-8. */
    private fun readBom(stream: PushbackInputStream): java.nio.charset.Charset {
        val prefix = ByteArray(3)
        var size = 0
        while (size < prefix.size) {
            val next = stream.read()
            if (next == -1) break
            prefix[size++] = next.toByte()
        }
        fun byte(index: Int): Int = prefix[index].toInt() and 0xff
        val (charset, consumed) = when {
            size == 3 && byte(0) == 0xef && byte(1) == 0xbb && byte(2) == 0xbf -> Charsets.UTF_8 to 3
            size >= 2 && byte(0) == 0xff && byte(1) == 0xfe -> Charsets.UTF_16LE to 2
            size >= 2 && byte(0) == 0xfe && byte(1) == 0xff -> Charsets.UTF_16BE to 2
            else -> Charsets.UTF_8 to 0
        }
        if (size > consumed) stream.unread(prefix, consumed, size - consumed)
        return charset
    }
}
