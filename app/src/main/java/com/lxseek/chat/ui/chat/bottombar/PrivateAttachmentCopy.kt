package com.lxseek.chat.ui.chat.bottombar

import com.lxseek.chat.model.SelectedAttachment

private fun SelectedAttachment.usesPrivateCopy(): Boolean = type == "image" || type == "file"

/** Private copies are per pick; video extraction still tracks progress by source URI. */
internal fun attachmentProcessingKey(attachment: SelectedAttachment): String =
    if (attachment.usesPrivateCopy()) "copy:${attachment.localId}" else attachment.uri

/** A null result means the pick no longer owns a row; its private copy must be reclaimed. */
internal fun completePendingAttachmentCopy(
    attachments: List<SelectedAttachment>,
    pick: SelectedAttachment,
    localPath: String?,
    photoMimeType: String? = null,
): List<SelectedAttachment>? {
    if (!pick.usesPrivateCopy()) return null
    val row = attachments.indexOfFirst { it.localId == pick.localId && it.type == pick.type }
    if (row < 0) return null
    return attachments.toMutableList().apply {
        if (localPath == null) {
            removeAt(row)
        } else {
            val current = this[row]
            this[row] = current.copy(
                localPath = localPath,
                mimeType = if (current.type == "image") photoMimeType else current.mimeType,
            )
        }
    }
}
