package com.lxseek.chat.share

import android.os.SystemClock
import com.lxseek.chat.model.SelectedAttachment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

internal data class SharedRaster(val file: File, val mimeType: String)

internal object InboundImageBridge {
    // A wake-up, not authorization: only this private in-process receipt can add an image.
    const val WAKE_ACTION = "com.lxseek.chat.action.WAKE_IMAGE_SHARE"
    const val WAKE_RECEIPT = "com.lxseek.chat.extra.IMAGE_SHARE_RECEIPT"
    private const val MAX_PENDING_MS = 5 * 60 * 1000L
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    data class Receipt(val id: String, val raster: SharedRaster, val expiresAt: Long, val owner: String? = null)

    private val pending = MutableStateFlow<Receipt?>(null)
    val receipts = pending.asStateFlow()

    /** At most one unused copy is kept. A second share cannot silently discard the first. */
    fun offer(raster: SharedRaster): String? {
        val id = UUID.randomUUID().toString()
        val receipt = Receipt(id, raster, SystemClock.elapsedRealtime() + MAX_PENDING_MS)
        if (!pending.compareAndSet(null, receipt)) {
            releaseCopy(raster)
            return null
        }
        cleanup.launch {
            delay(MAX_PENDING_MS)
            discard(id)
        }
        return id
    }

    fun discard(id: String) {
        while (true) {
            val current = pending.value?.takeIf { it.id == id } ?: return
            if (pending.compareAndSet(current, null)) {
                releaseCopy(current.raster)
                return
            }
        }
    }

    /** Bind the offered image to the chat Activity that actually receives this one-shot wake. */
    fun route(id: String, owner: String) {
        val current = pending.value?.takeIf { it.id == id && it.owner == null } ?: return
        pending.compareAndSet(current, current.copy(owner = owner))
    }

    fun claim(id: String, owner: String): SelectedAttachment? {
        val current = pending.value?.takeIf { it.id == id && it.owner == owner } ?: return null
        if (!pending.compareAndSet(current, null)) return null
        if (SystemClock.elapsedRealtime() >= current.expiresAt) {
            releaseCopy(current.raster)
            return null
        }
        val path = current.raster.file.absolutePath
        return SelectedAttachment(
            localId = id,
            uri = android.net.Uri.fromFile(current.raster.file).toString(),
            type = "image",
            mimeType = current.raster.mimeType,
            localPath = path,
        )
    }

    fun releaseCopy(raster: SharedRaster) {
        cleanup.launch { runCatching { raster.file.delete() } }
    }
}
