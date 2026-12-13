package com.lxseek.chat.ui.chat.bottombar

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lxseek.chat.R

internal data class ComposerControlsStatus(
    val thinking: Boolean,
    val webSearch: Boolean,
    val contextWarningPercent: Int?,
)

internal fun composerControlsStatus(
    hasModel: Boolean,
    thinkingEnabled: Boolean,
    webSearchActive: Boolean,
    estimatedTokens: Int,
    tokenBudget: Int,
): ComposerControlsStatus {
    val contextPercent = if (hasModel && tokenBudget > 0 && estimatedTokens > 0) {
        (estimatedTokens.toLong() * 100 / tokenBudget).coerceAtMost(100).toInt()
    } else 0
    return ComposerControlsStatus(
        thinking = hasModel && thinkingEnabled,
        webSearch = hasModel && webSearchActive,
        contextWarningPercent = contextPercent.takeIf { it >= 80 },
    )
}

@Composable
internal fun ComposerControlsStatusLine(status: ComposerControlsStatus) {
    val labels = listOfNotNull(
        if (status.thinking) stringResource(R.string.thinking) else null,
        if (status.webSearch) stringResource(R.string.web_search) else null,
        status.contextWarningPercent?.let { stringResource(R.string.composer_context_warning, it) },
    )
    if (labels.isNotEmpty()) {
        Text(
            text = labels.joinToString(" · "),
            style = MaterialTheme.typography.labelMedium,
            color = if (status.contextWarningPercent == 100) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal enum class ComposerActionIcon { BUSY, PENDING, STOP, STOP_VOICE, STOP_DICTATION, SEND, IDLE }

internal fun composerActionIcon(
    hasInput: Boolean,
    generating: Boolean,
    busy: Boolean,
    pending: Boolean,
    voiceActive: Boolean,
    dictationActive: Boolean,
): ComposerActionIcon = when {
    voiceActive -> ComposerActionIcon.STOP_VOICE
    dictationActive -> ComposerActionIcon.STOP_DICTATION
    busy -> ComposerActionIcon.BUSY
    pending -> ComposerActionIcon.PENDING
    // Drafts can still be queued while a reply is generating.
    generating && !hasInput -> ComposerActionIcon.STOP
    hasInput -> ComposerActionIcon.SEND
    else -> ComposerActionIcon.IDLE
}
