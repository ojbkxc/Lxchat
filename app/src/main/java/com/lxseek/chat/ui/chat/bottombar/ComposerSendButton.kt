package com.lxseek.chat.ui.chat.bottombar


import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Stop
import com.lxseek.chat.ui.motion.MotionAwareCircularProgressIndicator as CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.lxseek.chat.R
import com.lxseek.chat.model.SelectedAttachment
import com.lxseek.chat.ui.common.LocalLxChatHaptics
import com.lxseek.chat.ui.chat.message.COMPOSER_ICON_CROSSFADE_DURATION_MS
import com.lxseek.chat.viewmodel.SendAcceptance
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** The primary button stays in one place; voice starts from + and stops here. */
@Composable
internal fun ComposerSendButton(
    textFieldState: TextFieldState,
    composer: ChatComposerState,
    isLoading: Boolean,
    isCompacting: Boolean = false,
    isSwitching: Boolean,
    isStopping: Boolean = false,
    isModelValid: Boolean,
    voiceConversationActive: Boolean = false,
    singleAsrRecording: Boolean = false,
    onSendMessage: suspend (
        String,
        List<SelectedAttachment>,
        String?,
        suspend () -> Unit,
    ) -> SendAcceptance?,
    onStopGeneration: () -> Unit,
    onCollapse: () -> Unit,
    onVoiceConversationToggle: () -> Unit = {},
    onStopSingleAsr: () -> Unit = {},
    // Surfaces transient user-facing messages (e.g. "select a model first") via the parent's
    // ViewModel snackbar channel instead of a raw Toast, so the message respects the app's
    // unified snackbar styling and lifecycle.
    onToast: (String) -> Unit = {},
) {
    val haptics = LocalLxChatHaptics.current
    val context = LocalContext.current
    val submitScope = rememberCoroutineScope()
    var isSubmitting by remember { mutableStateOf(false) }
    // Snapshot captured at the moment the send button is tapped. pendingSend is shared across
    // conversations (the composer outlives conversation switches), so submitting whatever the
    // shared field holds later could send the *new* conversation's draft (C1).
    var pendingSendText by remember { mutableStateOf("") }
    var pendingSendAttachments by remember { mutableStateOf<List<SelectedAttachment>>(emptyList()) }
    val anyProcessing = composer.processingStates.isNotEmpty()

    suspend fun submit(
        submittedText: String,
        submittedAttachments: List<SelectedAttachment>,
    ) {
        // Capture the reply snapshot at submit time; the shared composer may hold different
        // state by the time a deferred (pendingSend) submit actually fires.
        val submittedReplyToJson = composer.replyTo?.let { reply ->
            runCatching { Json.encodeToString(reply) }.getOrNull()
        }
        val submittedAttachmentIds = submittedAttachments.map { it.localId }
        isSubmitting = true
        try {
            onSendMessage(
                submittedText,
                submittedAttachments,
                submittedReplyToJson,
            ) {
                if (composer.selectedAttachments.map { it.localId } == submittedAttachmentIds) {
                    composer.clearAttachments()
                }
                if (textFieldState.text.toString() == submittedText) {
                    textFieldState.edit { replace(0, length, "") }
                }
                composer.clearReply()
                composer.pendingSend = false
                isSubmitting = false
                onCollapse()
            }
        } finally {
            isSubmitting = false
        }
    }

    LaunchedEffect(composer.pendingSend, anyProcessing) {
        if (composer.pendingSend && !anyProcessing) {
            // Submit the click-time snapshot; clear the flag BEFORE the call so an exception
            // inside onSendMessage cannot leave the FAB spinning in PENDING forever (C4).
            val text = pendingSendText
            val attachments = pendingSendAttachments
            composer.pendingSend = false
            try {
                submit(text, attachments)
            } catch (e: Exception) {
                // finally in submit() already reset isSubmitting; the UI must never hang.
            }
        }
    }
    val hasInput = textFieldState.text.isNotBlank() || composer.selectedAttachments.isNotEmpty()
    val canSend = hasInput && isModelValid && !isSwitching && !isStopping && !isCompacting && !isSubmitting
            && composer.selectedAttachments.none { it.localPath == null && (it.type == "image" || it.type == "file") }
    val fabIcon = composerActionIcon(
        hasInput = hasInput,
        generating = isLoading,
        busy = isStopping || isCompacting || isSubmitting,
        pending = composer.pendingSend,
        voiceActive = voiceConversationActive,
        dictationActive = singleAsrRecording,
    )
    val isActionable = when (fabIcon) {
        ComposerActionIcon.STOP_VOICE, ComposerActionIcon.STOP_DICTATION -> true
        ComposerActionIcon.STOP -> !isSwitching
        // An invalid model still gets the existing "select a model" feedback.
        ComposerActionIcon.SEND -> !isSwitching && (canSend || !isModelValid)
        ComposerActionIcon.BUSY, ComposerActionIcon.PENDING, ComposerActionIcon.IDLE -> false
    }
    val actionDescription = stringResource(
        when (fabIcon) {
            ComposerActionIcon.STOP_VOICE -> R.string.voice_conversation_exit
            ComposerActionIcon.STOP_DICTATION -> R.string.composer_stop_dictation
            ComposerActionIcon.STOP -> R.string.composer_stop_reply
            ComposerActionIcon.BUSY -> R.string.sending_ellipsis
            ComposerActionIcon.PENDING -> R.string.composer_waiting_attachments
            ComposerActionIcon.SEND, ComposerActionIcon.IDLE -> R.string.send
        },
    )

    val containerColor by animateColorAsState(
        targetValue = when (fabIcon) {
            ComposerActionIcon.BUSY, ComposerActionIcon.PENDING, ComposerActionIcon.IDLE -> MaterialTheme.colorScheme.surfaceVariant
            ComposerActionIcon.SEND -> if (canSend) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
            else -> MaterialTheme.colorScheme.primary
        },
        animationSpec = tween(durationMillis = 400),
        label = "fabContainer",
    )
    val contentColor by animateColorAsState(
        targetValue = when (fabIcon) {
            ComposerActionIcon.BUSY, ComposerActionIcon.PENDING, ComposerActionIcon.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
            ComposerActionIcon.SEND -> if (canSend) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
            else -> MaterialTheme.colorScheme.onPrimary
        },
        animationSpec = tween(durationMillis = 400),
        label = "fabContent",
    )
    FloatingActionButton(
        onClick = {
            if (!isActionable) return@FloatingActionButton
            when (fabIcon) {
                ComposerActionIcon.BUSY, ComposerActionIcon.PENDING, ComposerActionIcon.IDLE -> Unit
                ComposerActionIcon.STOP_VOICE -> {
                    haptics.selection()
                    onVoiceConversationToggle()
                }
                ComposerActionIcon.STOP_DICTATION -> onStopSingleAsr()
                ComposerActionIcon.STOP -> onStopGeneration()
                ComposerActionIcon.SEND -> {
                    // The send arrow is shown whenever there is input (even with no valid
                    // model selected). Prompt the user to pick a model instead of silently
                    // doing nothing. isSwitching is already handled by the early return above.
                    if (!isModelValid) {
                        onToast(context.getString(R.string.toast_select_model_first))
                        return@FloatingActionButton
                    }
                    if (canSend) {
                        if (anyProcessing) {
                            composer.pendingSend = true
                            // Capture now; the shared composer may hold different content by the
                            // time processing finishes (C1).
                            pendingSendText = textFieldState.text.toString()
                            pendingSendAttachments = composer.selectedAttachments.toList()
                        } else {
                            val submittedText = textFieldState.text.toString()
                            val submittedAttachments = composer.selectedAttachments.toList()
                            submitScope.launch {
                                submit(submittedText, submittedAttachments)
                            }
                        }
                    }
                }
            }
        },
        containerColor = containerColor,
        contentColor = contentColor,
        modifier = Modifier
            .size(48.dp)
            .semantics {
                contentDescription = actionDescription
                if (!isActionable) disabled()
            }
            .then(
                if (fabIcon == ComposerActionIcon.IDLE || (fabIcon == ComposerActionIcon.SEND && !canSend)) {
                    Modifier.alpha(0.38f)
                } else Modifier,
            ),
        shape = CircleShape,
        elevation = FloatingActionButtonDefaults.elevation(
            defaultElevation = if (canSend) 2.dp else 0.dp,
            pressedElevation = 2.dp,
            focusedElevation = 2.dp,
            hoveredElevation = 2.dp,
        ),
    ) {
        Crossfade(
            targetState = fabIcon,
            animationSpec = tween(
                durationMillis = COMPOSER_ICON_CROSSFADE_DURATION_MS,
                easing = LinearEasing,
            ),
            label = "composerActionIcon",
        ) { icon ->
            when (icon) {
                ComposerActionIcon.BUSY, ComposerActionIcon.PENDING -> CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ComposerActionIcon.STOP, ComposerActionIcon.STOP_VOICE, ComposerActionIcon.STOP_DICTATION -> Icon(
                    Icons.Default.Stop,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
                ComposerActionIcon.SEND, ComposerActionIcon.IDLE -> Icon(
                    Icons.Default.ArrowUpward,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}
