package com.lxseek.chat.ui.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.lxseek.chat.api.util.ContextWindowUsage
import com.lxseek.chat.data.local.LoopEntity
import com.lxseek.chat.data.ShellDeviceConfig
import com.lxseek.chat.model.MessageReplyRef
import com.lxseek.chat.model.OpenAiServiceTiers

import com.lxseek.chat.ui.chat.bottombar.ChatBottomBar
import com.lxseek.chat.ui.chat.bottombar.ChatComposerState
import com.lxseek.chat.ui.chat.bottombar.ConversationMention
import com.lxseek.chat.ui.chat.bottombar.LoopStatusBackdrop
import com.lxseek.chat.ui.common.LxChatHaptics
import com.lxseek.chat.util.Constants
import com.lxseek.chat.viewmodel.ChatViewModel
import com.lxseek.chat.viewmodel.QueuedSend

@Composable
internal fun ChatAppBottomBarSection(
    viewModel: ChatViewModel,
    haptics: LxChatHaptics,
    dialogState: ChatAppDialogState,
    scrollCoordinator: ChatScrollCoordinator,
    textFieldState: TextFieldState,
    composer: ChatComposerState,
    replyTo: MessageReplyRef? = null,
    onDismissReply: () -> Unit = {},
    inputFocusRequester: FocusRequester,
    modifier: Modifier = Modifier,
    isExpanded: Boolean = false,
    onExpandedChange: (Boolean) -> Unit = {},
    isExpandAnimating: Boolean = false,
    outerSpacerHeightPx: Float = 0f,
    onBottomBarHeightChanged: (Float) -> Unit = {},
    isLoading: Boolean = false,
    isCompacting: Boolean = false,
    isSwitching: Boolean = false,
    isStopping: Boolean = false,
    currentConversationId: String? = null,
    currentLoop: LoopEntity? = null,
    runningLoopIds: Set<String> = emptySet(),
    enabledModels: Set<String> = emptySet(),
    selectedModel: String = "",
    modelAliases: Map<String, String> = emptyMap(),
    codeExecutionEnabled: Boolean = false,
    googleSearchEnabled: Boolean = false,
    thinkingEnabled: Boolean = false,
    thinkingLevel: String = "",
    thinkingBudgetEnabled: Boolean = false,
    thinkingBudgetTokens: Int = 0,
    openAiServiceTierAvailable: Boolean = false,
    openAiServiceTierEnabled: Boolean = false,
    openAiServiceTier: String = "",
    webSearchEnabled: Boolean = false,
    shellEnabled: Boolean = false,
    globalWebSearch: Boolean = false,
    globalShell: Boolean = false,
    shellDevices: List<ShellDeviceConfig> = emptyList(),
    contextUsage: ContextWindowUsage = ContextWindowUsage(0, 0, 0, false),
    compactModel: String? = null,
    compactPrompt: String = "",
    compactRetainCount: Int = 0,
    queuedSends: List<QueuedSend> = emptyList(),
    onMediaClick: (List<String>, Int) -> Unit = { _, _ -> },
    onPdfPagesClick: ((List<String>, Int) -> Unit)? = null,
    onPdfPreviewSelect: ((List<String>, Int) -> Unit)? = null,
    pdfViewerSelection: Set<Int> = emptySet(),
    onTogglePdfSelection: ((Int) -> Unit)? = null,
    onInitPdfSelection: ((Set<Int>) -> Unit)? = null,
    fullScreenViewerUrls: List<String>? = null,
    voiceConversationState: com.lxseek.chat.viewmodel.VoiceConversationController.State = com.lxseek.chat.viewmodel.VoiceConversationController.State.IDLE,
    voiceConversationAmplitude: Float = 0f,
    voiceConversationEnabled: Boolean = false,
    voiceConversationActive: Boolean = false,
    singleAsrRecording: Boolean = false,
    onVoiceConversationToggle: () -> Unit = {},
    onSingleAsrToggle: () -> Unit = {},
    onStopSingleAsr: () -> Unit = {},
) {
    val density = LocalDensity.current
    val conversations by viewModel.conversations.collectAsState()
    val localChatModels by viewModel.settings.localChatModels.collectAsState()
    val transcriptionEnabled by viewModel.settings.imageTranscriptionEnabled.collectAsState()
    val transcriptionModels by viewModel.settings.imageTranscriptionEnabledModels.collectAsState()
    val transcriptionModel by viewModel.settings.imageTranscriptionModel.collectAsState()
    val localImageProjectors = remember(localChatModels) {
        localChatModels.associate { "${Constants.PROVIDER_LOCAL}:${it.modelId}" to it.mmprojPath.isNotBlank() }
    }
    val imageTranscriptionConfigured = transcriptionEnabled && !transcriptionModel.isNullOrBlank() &&
        selectedModel in transcriptionModels
    val gradientTopPaddingPx = with(density) { 20.dp.toPx() }
    val gradientWidthPx = with(density) { 40.dp.toPx() }
    val bgColor = MaterialTheme.colorScheme.background
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(if (isExpanded) Modifier.fillMaxHeight().statusBarsPadding() else Modifier)
            .drawBehind {
                val totalH = size.height
                if (totalH > 0f) {
                    val (transparentEnd, fadeEnd) = if (isExpanded) {
                        val h = gradientTopPaddingPx.coerceAtMost(totalH * 0.12f)
                        val w = gradientWidthPx.coerceAtMost(totalH * 0.24f)
                        (h / totalH) to ((h + w) / totalH)
                    } else {
                        val te = (gradientTopPaddingPx / totalH).coerceIn(0f, 1f)
                        val fe = ((gradientTopPaddingPx + gradientWidthPx) / totalH).coerceIn(0f, 1f)
                        te to fe
                    }
                    drawRect(
                        brush = Brush.verticalGradient(
                            colorStops = arrayOf(
                                0.0f to Color.Transparent,
                                transparentEnd to Color.Transparent,
                                fadeEnd to bgColor,
                            ),
                            startY = 0f,
                            endY = totalH
                        )
                    )
                }
            },
        color = Color.Transparent
    ) {
        Column {
            if (outerSpacerHeightPx > 0f) {
                Spacer(modifier = Modifier.height(with(density) { outerSpacerHeightPx.toDp() }))
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (isExpanded) Modifier.fillMaxHeight() else Modifier)
                    .onSizeChanged {
                        if (!isExpanded) onBottomBarHeightChanged(it.height.toFloat())
                    }
                    .navigationBarsPadding()
                    .imePadding()
                    // 增大外边距，让底栏卡片与屏幕边缘有更多呼吸空间，更现代
                    .padding(12.dp),
            ) {
                LoopStatusBackdrop(
                    loop = currentLoop,
                    isRunning = currentConversationId in runningLoopIds,
                    onStop = { viewModel.stopCurrentLoop() },
                )

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (isExpanded) Modifier.weight(1f) else Modifier),
                    // 输入框卡片化：用 surfaceVariant 背景增强卡片感，与消息列表形成微妙层次
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    // ChatGPT 风格：柔和阴影托起输入框卡片，与消息列表拉开层次
                    tonalElevation = 1.dp,
                    shadowElevation = 3.dp,
                    // 圆角 24dp，更圆润现代，符合当代 Material 设计趋势
                    shape = RoundedCornerShape(24.dp),
                ) {
                    Box(
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        ChatBottomBar(
                            onSendMessage = { text, attachments, replyToJson, onAccepted ->
                                if (com.lxseek.chat.command.SlashCommands.execute(text, viewModel)) {
                                    onAccepted()
                                    if (replyToJson != null) onDismissReply()
                                    null
                                } else {
                                    viewModel.sendMessage(
                                        text = text,
                                        attachments = attachments,
                                        replyToJson = replyToJson,
                                        onAccepted = {
                                            onAccepted()
                                            if (replyToJson != null) onDismissReply()
                                        },
                                    )
                                }
                            },
                            onStopGeneration = {
                                haptics.interrupt()
                                viewModel.stopGeneration()
                            },
                            isLoading = isLoading,
                            isCompacting = isCompacting,
                            isSwitching = isSwitching,
                            enabledModels = enabledModels,
                            selectedModel = selectedModel,
                            modelAliases = modelAliases,
                            localImageProjectors = localImageProjectors,
                            imageTranscriptionConfigured = imageTranscriptionConfigured,
                            codeExecutionEnabled = codeExecutionEnabled,
                            googleSearchEnabled = googleSearchEnabled,
                            thinkingEnabled = thinkingEnabled,
                            thinkingLevel = thinkingLevel,
                            thinkingBudgetEnabled = thinkingBudgetEnabled,
                            thinkingBudgetTokens = thinkingBudgetTokens,
                            openAiServiceTierAvailable = openAiServiceTierAvailable,
                            openAiServiceTierEnabled = openAiServiceTierEnabled,
                            openAiServiceTier = openAiServiceTier,
                            onCodeExecutionToggle = { enabled -> haptics.toggle(enabled); viewModel.updateConversationSetting(currentConversationId) { it.copy(codeExecutionEnabled = enabled) } },
                            onGoogleSearchToggle = { enabled -> haptics.toggle(enabled); viewModel.updateConversationSetting(currentConversationId) { it.copy(googleSearchEnabled = enabled) } },
                            onThinkingToggle = { enabled -> haptics.toggle(enabled); viewModel.updateConversationSetting(currentConversationId) { it.copy(thinkingEnabled = enabled) } },
                            onThinkingLevelChange = { level -> viewModel.updateConversationSetting(currentConversationId) { it.copy(thinkingLevel = level) } },
                            onThinkingBudgetEnabledChange = { enabled -> haptics.toggle(enabled); viewModel.updateConversationSetting(currentConversationId) { it.copy(thinkingBudgetEnabled = enabled) } },
                            onThinkingBudgetTokensChange = { tokens -> viewModel.updateConversationSetting(currentConversationId) { it.copy(thinkingBudgetTokens = tokens) } },
                            onOpenAiServiceTierToggle = { enabled ->
                                haptics.toggle(enabled)
                                viewModel.updateConversationSetting(currentConversationId) {
                                    it.copy(openAiServiceTierEnabled = enabled)
                                }
                            },
                            onOpenAiServiceTierChange = { tier ->
                                haptics.selection()
                                viewModel.updateConversationSetting(currentConversationId) {
                                    it.copy(openAiServiceTier = OpenAiServiceTiers.normalize(tier))
                                }
                            },
                            webSearchEnabled = webSearchEnabled,
                            onWebSearchToggle = { enabled -> haptics.toggle(enabled); viewModel.updateConversationSetting(currentConversationId) { it.copy(webSearchEnabled = enabled) } },
                            shellEnabled = shellEnabled,
                            onShellToggle = { enabled -> haptics.toggle(enabled); viewModel.updateConversationSetting(currentConversationId) { it.copy(shellEnabled = enabled) } },
                            onModelSelect = { viewModel.setActiveModel(it) },
                            onImageClick = { url -> onMediaClick(listOf(url), 0) },
                            onAllMediaClick = { urls, idx -> onMediaClick(urls, idx) },
                            onFileContentClick = { name, content -> viewModel.showFilePreview(name, content) },
                            modifier = Modifier,
                            textFieldState = textFieldState,
                            composerState = composer,
                            replyTo = replyTo,
                            onDismissReply = onDismissReply,
                            conversations = conversations.map { ConversationMention(it.id, it.title) },
                            onSwitchConversation = { id -> viewModel.selectConversation(id) },
                            focusRequester = inputFocusRequester,
                            onInputFocusChanged = { focused ->
                                scrollCoordinator.setComposerInputFocused(focused)
                            },
                            isExpanded = isExpanded,
                            isExpandAnimating = isExpandAnimating,
                            onCollapse = { onExpandedChange(false) },
                            onExpand = { onExpandedChange(true) },
                            showWebSearch = globalWebSearch,
                            showShell = shellDevices.isNotEmpty() && globalShell,
                            onPdfPagesClick = { pages, idx -> onPdfPagesClick?.invoke(pages, idx) },
                            onPdfPreviewSelect = { pages, idx -> onPdfPreviewSelect?.invoke(pages, idx) },
                            pdfViewerSelection = pdfViewerSelection,
                            onTogglePdfSelection = onTogglePdfSelection,
                            onInitPdfSelection = onInitPdfSelection,
                            fullScreenViewerUrls = fullScreenViewerUrls,
                            compactDefaultModel = compactModel,
                            compactDefaultPrompt = compactPrompt,
                            compactDefaultRetainCount = compactRetainCount,
                            contextEstimatedTokens = contextUsage.estimatedTokenCount,
                            contextLogicalMessageCount = contextUsage.logicalMessageCount,
                            contextTokenBudget = contextUsage.tokenBudget,
                            hasCompactBoundary = contextUsage.hasCompactBoundary,
                            canCompact = currentConversationId != null && !isLoading && !isSwitching && !isStopping,
                            onCompactClick = {
                                dialogState.showManualCompact()
                            },
                            onAdvancedClick = dialogState::showAdvanced,
                            queuedSends = queuedSends,
                            onRemoveQueuedSend = viewModel::removeQueuedSend,
                            onClearQueuedSends = viewModel::clearQueuedSends,
                            isStopping = isStopping,
                            voiceConversationState = voiceConversationState,
                            voiceConversationAmplitude = voiceConversationAmplitude,
                            voiceConversationEnabled = voiceConversationEnabled,
                            voiceConversationActive = voiceConversationActive,
                            singleAsrRecording = singleAsrRecording,
                            onVoiceConversationToggle = onVoiceConversationToggle,
                            onSingleAsrToggle = onSingleAsrToggle,
                            onStopSingleAsr = onStopSingleAsr,
                            onToast = viewModel::emitSnackbar,
                        )
                    }
                }
            }
        }
    }
}
