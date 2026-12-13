package com.lxseek.chat.ui.chat.bottombar

import com.lxseek.chat.model.SelectedAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PrivateAttachmentCopyTest {
    @Test
    fun `copies of the same source complete independently and keep their own progress`() {
        val earlier = photo("first")
        val later = photo("second")
        assertNotEquals(attachmentProcessingKey(earlier), attachmentProcessingKey(later))

        val secondDone = requireNotNull(completePendingAttachmentCopy(
            listOf(earlier, later), later, "/second.jpg", "image/jpeg",
        ))
        assertEquals(earlier, secondDone[0])
        assertEquals("/second.jpg", secondDone[1].localPath)
        val bothDone = requireNotNull(completePendingAttachmentCopy(
            secondDone, earlier, "/first.jpg", "image/jpeg",
        ))
        assertEquals(listOf("/first.jpg", "/second.jpg"), bothDone.map { it.localPath })
    }

    @Test
    fun `one failed copy removes only its own row`() {
        val unaffected = photo("kept").copy(localPath = "/kept.jpg")
        val failed = photo("failed")
        assertEquals(listOf(unaffected), completePendingAttachmentCopy(
            listOf(unaffected, failed), failed, null, null,
        ))
    }

    @Test
    fun `late result does not modify a replacement with the same URI`() {
        val removed = photo("removed")
        val replacement = photo("replacement")
        assertNull(completePendingAttachmentCopy(
            listOf(replacement), removed, "/orphan.jpg", "image/jpeg",
        ))
        assertNull(completePendingAttachmentCopy(
            listOf(replacement), removed, null, null,
        ))
    }

    @Test
    fun `file completion preserves metadata and leaves a same-source photo alone`() {
        val image = photo("photo")
        val document = file("doc")

        val copy = requireNotNull(completePendingAttachmentCopy(
            listOf(image, document), document, "/report.txt",
        ))
        assertEquals(image, copy[0])
        assertEquals(document.copy(localPath = "/report.txt"), copy[1])
        assertNotEquals(attachmentProcessingKey(image), attachmentProcessingKey(document))
    }

    @Test
    fun `file failure or stale completion cannot mutate other picks of that URI`() {
        val image = photo("photo")
        val earlier = file("older")
        val pending = file("later")
        assertNotEquals(attachmentProcessingKey(earlier), attachmentProcessingKey(pending))
        assertEquals(listOf(image, earlier), completePendingAttachmentCopy(
            listOf(image, earlier, pending), pending, null,
        ))
        assertNull(completePendingAttachmentCopy(listOf(image, earlier), pending, "/orphan.txt"))
    }

    private fun file(id: String) = photo(id).copy(
        type = "file", fileName = "report.txt", mimeType = "text/plain",
    )

    private fun photo(id: String) = SelectedAttachment(
        localId = id, uri = "content://local-test/photo", type = "image",
    )
}
