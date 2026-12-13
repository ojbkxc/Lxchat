package com.lxseek.chat.share

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.CancellationSignal
import android.os.Process
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

internal object SharedRasterStager {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reading = AtomicBoolean(false)

    private fun readSharedUri(context: Context, intent: Intent, callerMayRead: ((Uri) -> Boolean)?): Uri? = runCatching {
        if (intent.action != Intent.ACTION_SEND || intent.type?.startsWith("image/") != true) return null
        // Do not borrow grants from an older, unrelated share or the app's general media permissions.
        if ((intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) return null
        val extra = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        if (intent.hasExtra(Intent.EXTRA_STREAM) && extra == null) return null
        val clip = intent.clipData
        if (clip != null && clip.itemCount != 1) return null
        val uri = SharedRasterPolicy.singleUri(extra, clip?.let { listOf(it.getItemAt(0).uri) }.orEmpty())
            ?: return null
        if (intent.data != null && intent.data != uri) return null
        val authority = uri.authority ?: return null
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || authority.isBlank() || '@' in authority) return null
        // Never let an external Intent read an app-private provider with this app's own privileges.
        if (authority.startsWith("${context.packageName}.") ||
            context.packageManager.resolveContentProvider(authority, 0)?.packageName == context.packageName
        ) return null
        if (context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED
        ) return null
        if (callerMayRead?.invoke(uri) == false) return null
        uri
    }.getOrNull()

    /** One provider read at once, with a real byte cap and a cancellation hook for pipe-backed URIs. */
    suspend fun stage(
        context: Context,
        intent: Intent,
        callerMayRead: ((Uri) -> Boolean)?,
    ): SharedRaster? = suspendCancellableCoroutine { continuation ->
        if (!reading.compareAndSet(false, true)) {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        val signal = CancellationSignal()
        val openStream = AtomicReference<InputStream?>(null)
        continuation.invokeOnCancellation {
            worker.launch { runCatching { signal.cancel() } }
            worker.launch { runCatching { openStream.getAndSet(null)?.close() } }
        }
        worker.launch {
            val result = try {
                val uri = if (continuation.isActive) readSharedUri(context, intent, callerMayRead) else null
                uri?.let {
                    stageBlocking(context, it, signal, openStream) {
                        if (!continuation.isActive) throw android.os.OperationCanceledException()
                    }
                }
            } catch (_: Exception) {
                null
            } finally {
                reading.set(false)
            }
            // Cancellation may win after copying but before the Activity resumes; reclaim that copy.
            continuation.resume(result) { _, lost, _ -> worker.launch { lost?.file?.let { runCatching { it.delete() } } } }
        }
    }

    private fun stageBlocking(
        context: Context,
        uri: Uri,
        signal: CancellationSignal,
        openStream: AtomicReference<InputStream?>,
        checkActive: () -> Unit,
    ): SharedRaster? {
        checkActive()
        // The existing orphan sweeper recognizes att_ files and keeps those a message or draft owns.
        val file = File.createTempFile("att_shared_", ".img", context.filesDir)
        var handedOff = false
        try {
            val copied = context.contentResolver.openAssetFileDescriptor(uri, "r", signal)?.use { descriptor ->
                if (descriptor.declaredLength > SharedRasterPolicy.MAX_BYTES) return null
                descriptor.createInputStream().use { input ->
                    openStream.set(input)
                    try {
                        file.outputStream().use { SharedRasterPolicy.copyBounded(input, it, checkActive) }
                    } finally {
                        openStream.compareAndSet(input, null)
                    }
                }
            } ?: false
            if (!copied) return null
            checkActive()
            val header = ByteArray(12)
            val headerSize = file.inputStream().use { input ->
                var count = 0
                while (count < header.size) {
                    val read = input.read(header, count, header.size - count)
                    if (read <= 0) break
                    count += read
                }
                count
            }
            val mime = SharedRasterPolicy.rasterMime(header, headerSize) ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (mime != bounds.outMimeType || !SharedRasterPolicy.sizeAllowed(bounds.outWidth, bounds.outHeight)) return null
            val sample = BitmapFactory.Options()
            var factor = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / factor > 1024) factor *= 2
            sample.inSampleSize = factor
            BitmapFactory.decodeFile(file.absolutePath, sample)?.recycle() ?: return null
            checkActive()
            handedOff = true
            return SharedRaster(file, mime)
        } finally {
            if (!handedOff) runCatching { file.delete() }
        }
    }
}
