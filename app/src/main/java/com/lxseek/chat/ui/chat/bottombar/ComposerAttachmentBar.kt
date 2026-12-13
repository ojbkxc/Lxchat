package com.lxseek.chat.ui.chat.bottombar

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lxseek.chat.R
import com.lxseek.chat.ui.theme.LxDesign

internal class ComposerAttachmentActions(
    val launchCamera: () -> Unit,
    val launchPhotos: () -> Unit,
    val launchVideos: () -> Unit,
    val launchFiles: () -> Unit,
    val openStockScreenshot: () -> Unit,
    val startDictation: (() -> Unit)?,
    val startVoiceConversation: (() -> Unit)?,
)

/** The add button anchors both the attachment actions and the nested tools pages. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComposerAttachmentMenu(
    expanded: Boolean,
    onToggle: () -> Unit,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { },
        modifier = modifier,
    ) {
        IconButton(
            onClick = onToggle,
            modifier = Modifier
                .size(48.dp)
                .menuAnchor(
                    type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                    enabled = true,
                ),
        ) {
            Icon(
                Icons.Default.Add,
                stringResource(R.string.composer_add_tools),
                modifier = Modifier.size(24.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        ExposedDropdownMenu(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            expanded = expanded,
            onDismissRequest = onDismiss,
            matchTextFieldWidth = false,
            shape = LxDesign.shapeS,
            content = { content() },
        )
    }
}

@Composable
internal fun ComposerAddActions(
    actions: ComposerAttachmentActions,
    onClose: () -> Unit,
    onOpenTools: () -> Unit,
) {
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.PhotoCamera,
                    null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(stringResource(R.string.camera))
            }
        },
        onClick = {
            onClose()
            actions.launchCamera()
        },
    )
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.Image,
                    null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(stringResource(R.string.photos))
            }
        },
        onClick = {
            onClose()
            actions.launchPhotos()
        },
    )
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.Videocam,
                    null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(stringResource(R.string.videos))
            }
        },
        onClick = {
            onClose()
            actions.launchVideos()
        },
    )
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.AttachFile,
                    null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(stringResource(R.string.files))
            }
        },
        onClick = {
            onClose()
            actions.launchFiles()
        },
    )
    DropdownMenuItem(
        text = { Text(stringResource(R.string.stock_watchlist_assistant)) },
        leadingIcon = { Icon(Icons.Default.Image, contentDescription = null) },
        onClick = {
            onClose()
            actions.openStockScreenshot()
        },
    )
    if (actions.startDictation != null || actions.startVoiceConversation != null) HorizontalDivider()
    actions.startDictation?.let { start ->
        DropdownMenuItem(
            text = { Text(stringResource(R.string.composer_dictation)) },
            leadingIcon = { Icon(Icons.Default.Mic, contentDescription = null) },
            onClick = { onClose(); start() },
        )
    }
    actions.startVoiceConversation?.let { start ->
        DropdownMenuItem(
            text = { Text(stringResource(R.string.voice_conversation_title)) },
            leadingIcon = { Icon(Icons.Default.GraphicEq, contentDescription = null) },
            onClick = { onClose(); start() },
        )
    }
    HorizontalDivider()
    DropdownMenuItem(
        text = { Text(stringResource(R.string.tools)) },
        leadingIcon = { Icon(Icons.Default.Tune, contentDescription = null) },
        onClick = onOpenTools,
    )
}
