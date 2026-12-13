package com.lxseek.chat

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.lifecycle.lifecycleScope
import com.lxseek.chat.share.InboundImageBridge
import com.lxseek.chat.share.SharedRaster
import com.lxseek.chat.share.SharedRasterStager
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Sharesheet-only ingress. The sender's Intent never becomes a navigation Intent. */
class ShareImageActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val incoming = intent
        val callerMayRead = if (Build.VERSION.SDK_INT >= 35) initialCallerReadAccess() else null
        setContentView(FrameLayout(this).apply {
            addView(ProgressBar(this@ShareImageActivity).apply {
                contentDescription = getString(R.string.shared_image_importing)
            }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        })
        lifecycleScope.launch {
            // Timeout can win after a copy completes but before the timeout block returns.
            var unoffered: SharedRaster? = null
            val receipt = try {
                val ready = withTimeoutOrNull(15_000L) {
                    unoffered = SharedRasterStager.stage(applicationContext, incoming, callerMayRead)
                    true
                } == true
                if (ready) unoffered?.let(InboundImageBridge::offer).also { unoffered = null } else null
            } finally {
                unoffered?.let(InboundImageBridge::releaseCopy)
            }
            if (receipt == null) {
                refuse()
                return@launch
            }
            val opened = runCatching {
                startActivity(Intent(this@ShareImageActivity, MainActivity::class.java).apply {
                    action = InboundImageBridge.WAKE_ACTION
                    putExtra(InboundImageBridge.WAKE_RECEIPT, receipt)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                })
            }.isSuccess
            if (!opened) {
                InboundImageBridge.discard(receipt)
                refuse()
            } else {
                finish()
            }
        }
    }

    @RequiresApi(35)
    private fun initialCallerReadAccess(): (Uri) -> Boolean {
        val caller = initialCaller
        return { uri ->
            caller.checkContentUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun refuse() {
        Toast.makeText(this, R.string.shared_image_import_failed, Toast.LENGTH_SHORT).show()
        finish()
    }
}
