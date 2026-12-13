package com.lxseek.chat.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

class SharedRasterPolicyTest {
    @Test
    fun acceptsOneUriAndAllowsOnlyAnIdenticalClipMirror() {
        assertEquals("a", SharedRasterPolicy.singleUri("a", emptyList()))
        assertEquals("a", SharedRasterPolicy.singleUri(null, listOf("a")))
        assertEquals("a", SharedRasterPolicy.singleUri("a", listOf("a")))
        assertNull(SharedRasterPolicy.singleUri("a", listOf("b")))
        assertNull(SharedRasterPolicy.singleUri("a", listOf("a", "a")))
        assertNull(SharedRasterPolicy.singleUri("a", listOf<String?>(null)))
        assertNull(SharedRasterPolicy.singleUri<String>(null, emptyList()))
    }

    @Test
    fun detectsRasterSignaturesAndRejectsTruncatedOrDifferentBytes() {
        val png = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        assertEquals("image/png", SharedRasterPolicy.rasterMime(png, 8))
        assertNull(SharedRasterPolicy.rasterMime(png, 7))
        val jpeg = byteArrayOf(255.toByte(), 216.toByte(), 255.toByte())
        assertEquals("image/jpeg", SharedRasterPolicy.rasterMime(jpeg, 3))
        assertEquals("image/webp", SharedRasterPolicy.rasterMime("RIFF1234WEBP".toByteArray(), 12))
        assertNull(SharedRasterPolicy.rasterMime("RIFF1234WAVE".toByteArray(), 12))
        assertNull(SharedRasterPolicy.rasterMime("GIF89a".toByteArray(), 6))
    }

    @Test
    fun boundsBothAxesAndPixelCountWithoutIntOverflow() {
        assertTrue(SharedRasterPolicy.sizeAllowed(1080, 1920))
        assertTrue(SharedRasterPolicy.sizeAllowed(1080, 14000))
        assertFalse(SharedRasterPolicy.sizeAllowed(0, 1))
        assertFalse(SharedRasterPolicy.sizeAllowed(32769, 1))
        assertFalse(SharedRasterPolicy.sizeAllowed(8192, 8192))
        assertFalse(SharedRasterPolicy.sizeAllowed(Int.MAX_VALUE, Int.MAX_VALUE))
    }

    @Test
    fun copiesValidInputUnchangedAndRejectsEmptyInput() {
        val dest = ByteArrayOutputStream()
        assertTrue(SharedRasterPolicy.copyBounded(ByteArrayInputStream(byteArrayOf(1, 2, 3)), dest) {})
        assertEquals(listOf<Byte>(1, 2, 3), dest.toByteArray().toList())
        assertFalse(SharedRasterPolicy.copyBounded(ByteArrayInputStream(byteArrayOf()), dest) {})
    }

    @Test
    fun capsStreamingWriteEvenWhenProviderHasNoDeclaredSize() {
        val max = SharedRasterPolicy.MAX_BYTES
        val input = InfiniteInput()
        val dest = CountingOutput()
        assertFalse(SharedRasterPolicy.copyBounded(input, dest) {})
        assertEquals(max, dest.written)
        assertEquals(max + 1, input.read)
    }

    @Test
    fun attachmentWaitsForNavigationAndTheCurrentDraftOwner() {
        assertTrue(canAttachSharedImage("a", "a", true, false, false, false))
        assertTrue(canAttachSharedImage(null, null, true, false, false, false))
        assertFalse(canAttachSharedImage("a", "a", true, true, false, false))
        // The notification token can already be consumed while a switch remains active.
        assertFalse(canAttachSharedImage("a", "a", true, false, true, false))
        assertFalse(canAttachSharedImage("a", "b", true, false, false, false))
        assertFalse(canAttachSharedImage("b", "b", false, false, false, false))
    }

    @Test
    fun anAlreadyQueuedSendCannotAcquireTheSharedImage() {
        assertFalse(canAttachSharedImage("a", "a", true, false, false, pendingSend = true))
        assertTrue(canAttachSharedImage("a", "a", true, false, false, pendingSend = false))
    }

    private class InfiniteInput : InputStream() {
        var read = 0L
        override fun read(): Int = 0.also { read++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = len.also { read += len }
    }

    private class CountingOutput : OutputStream() {
        var written = 0L
        override fun write(b: Int) { written++ }
        override fun write(b: ByteArray, off: Int, len: Int) { written += len }
    }
}
