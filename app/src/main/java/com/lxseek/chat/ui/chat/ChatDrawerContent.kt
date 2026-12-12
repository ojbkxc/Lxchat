package com.lxseek.chat.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import com.lxseek.chat.ui.motion.MotionAwareCircularProgressIndicator as CircularProgressIndicator
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.lxseek.chat.R
import com.lxseek.chat.data.local.GlobalSearchResult
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.flow.flowOf
import com.lxseek.chat.ui.chat.search.DrawerSearchBar
import com.lxseek.chat.ui.chat.search.DrawerSearchPhase
import com.lxseek.chat.ui.chat.search.SearchResultItem
import com.lxseek.chat.ui.chat.search.rememberDrawerSearchState
import com.lxseek.chat.ui.components.clearFocusOnTap
import com.lxseek.chat.ui.common.LocalLxChatHaptics
import com.lxseek.chat.ui.motion.LocalLxChatMotionPolicy
import com.lxseek.chat.ui.motion.closeWithMotionPolicy
import com.lxseek.chat.ui.theme.ChatType
import com.lxseek.chat.ui.theme.LxDesign
import com.lxseek.chat.util.verticalEdgeFade
import com.lxseek.chat.viewmodel.ChatViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.unit.Density
import com.lxseek.chat.ui.motion.LxChatMotionPolicy

internal enum class DrawerConversationIndicator {
    NONE,
    GENERATING,
    UNREAD,
}

internal fun resolveDrawerConversationIndicator(
    isGenerating: Boolean,
    isSelected: Boolean,
    hasUnreadGeneration: Boolean,
): DrawerConversationIndicator = when {
    isGenerating -> DrawerConversationIndicator.GENERATING
    hasUnreadGeneration && !isSelected -> DrawerConversationIndicator.UNREAD
    else -> DrawerConversationIndicator.NONE
}

/**
 * Swipe-to-reveal delete for a drawer conversation row. Left drag displaces the row to
 * expose a red delete affordance; releasing past 90% of the reveal width requests deletion
 * (routed through the same confirmation dialog as the long-press menu). Anything less
 * springs back, so drawer scrolling never triggers it accidentally.
 */
@Composable
internal fun DrawerSwipeToDelete(
    enabled: Boolean,
    onRequestDelete: () -> Unit,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val revealWidthPx = with(density) { 72.dp.toPx() }
    val dragThresholdPx = revealWidthPx * 0.9f
    val scope = rememberCoroutineScope()
    val offset = remember { Animatable(0f) }
    val haptics = LocalLxChatHaptics.current

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (enabled) {
                    Modifier.pointerInput(enabled) {
                        detectHorizontalDragGestures(
                            onDragCancel = {
                                scope.launch { offset.animateTo(0f, tween(180)) }
                            },
                            onDragEnd = {
                                val current = offset.value
                                scope.launch {
                                    if (current < -dragThresholdPx) {
                                        haptics.destructiveConfirmed()
                                        onRequestDelete()
                                    }
                                    offset.animateTo(0f, tween(180))
                                }
                            },
                            onHorizontalDrag = { change, delta ->
                                change.consume()
                                scope.launch {
                                    offset.snapTo(
                                        (offset.value + delta).coerceIn(-revealWidthPx, 0f),
                                    )
                                }
                            },
                        )
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        val currentOffset = offset.value
        if (currentOffset < -1f) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(MaterialTheme.colorScheme.error, LxDesign.shapeS),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = stringResource(R.string.delete),
                    tint = MaterialTheme.colorScheme.onError,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }
        }
        Box(modifier = Modifier.graphicsLayer { translationX = offset.value }) {
            content()
        }
    }
}

/**
 * The conversation navigation drawer: search box, new-chat button, conversation list with
 * per-item context menu, and the settings button. Reads its own flows from [viewModel];
 * shared host state (drawer slide progress, settings-button position, dialog requests) is
 * written back through callbacks so [ChatApp] keeps owning it.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun ChatDrawerContent(
    viewModel: ChatViewModel,
    drawerWidth: Dp,
    drawerState: DrawerState,
    scope: CoroutineScope,
    inputFocusRequester: FocusRequester,
    onDrawerProgress: (Float) -> Unit,
    onSettingsButtonTop: (Float) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenTasks: () -> Unit,
    onRequestRename: (String, String) -> Unit,
    onRequestDelete: (String) -> Unit,
) {
    val haptics = LocalLxChatHaptics.current
    val motionPolicy = LocalLxChatMotionPolicy.current
    val focusManager = LocalFocusManager.current
    val density = LocalDensity.current
    val windowHeightPx = LocalWindowInfo.current.containerSize.height.toFloat()
    val drawerWidthPx = with(density) { drawerWidth.toPx() }

    val conversations by viewModel.conversations.collectAsState()
    val currentConversationId by viewModel.currentConversationId.collectAsState()
    val isSwitching by viewModel.isSwitching.collectAsState()
    val generatingConversationIds by viewModel.generatingConversationIds.collectAsState()


    ModalDrawerSheet(
        drawerShape = LxDesign.shapeDrawer,
        drawerContainerColor = MaterialTheme.colorScheme.surface,
        drawerTonalElevation = 0.dp,
        modifier = Modifier
            .width(drawerWidth)
            .onGloballyPositioned { coords ->
                val x = coords.positionInWindow().x
                if (!x.isNaN() && drawerWidthPx > 0f) {
                    onDrawerProgress((1f + x / drawerWidthPx).coerceIn(0f, 1f))
                }
            }
            .graphicsLayer {
                clip = true
            }
    ) {
        val drawerListState = rememberLazyListState()
        LaunchedEffect(viewModel, drawerListState) {
            viewModel.firstMessageCommitted.collect { conversationId ->
                if (viewModel.currentConversationId.value == conversationId) {
                    drawerListState.scrollToItem(0)
                }
            }
        }
        val atTop by remember {
            derivedStateOf {
                drawerListState.firstVisibleItemIndex == 0 &&
                    drawerListState.firstVisibleItemScrollOffset == 0
            }
        }
        val atBottom by remember {
            derivedStateOf {
                val layoutInfo = drawerListState.layoutInfo
                val totalItems = layoutInfo.totalItemsCount
                if (totalItems == 0) {
                    true
                } else {
                    val lastVisibleItem = layoutInfo.visibleItemsInfo.maxByOrNull { it.index }
                    lastVisibleItem != null &&
                        lastVisibleItem.index == totalItems - 1 &&
                        lastVisibleItem.offset + lastVisibleItem.size <= layoutInfo.viewportEndOffset
                }
            }
        }
        val stw by animateFloatAsState(if (atTop) 0f else 1f, tween(200))
        val sbw by animateFloatAsState(if (atBottom) 0f else 1f, tween(200))
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 20.dp)
                .clearFocusOnTap()
        ) {

            val (search, searchSnapshot) = rememberDrawerSearchState(viewModel)
            val searchQuery = search.query
            val searchGroups = remember(searchSnapshot.results) {
                searchSnapshot.results.groupBy { it.first.conversationId }
            }
            val searchGroupEntries = remember(searchGroups) { searchGroups.entries.toList() }
            val searchTitles = remember(conversations, searchGroups) {
                if (searchGroups.isEmpty()) emptyMap() else buildMap {
                    conversations.forEach { conversation ->
                        if (conversation.id in searchGroups) put(conversation.id, conversation.title)
                    }
                }
            }

            DrawerSearchBar(query = searchQuery, onQueryChange = { search.query = it })
            Spacer(modifier = Modifier.height(12.dp))

            if (!searchSnapshot.isActive) {

                Spacer(modifier = Modifier.height(12.dp))

                Button(
                    onClick = {
                        focusManager.clearFocus()
                        onOpenTasks()
                        scope.launch { drawerState.closeWithMotionPolicy(motionPolicy) }
                    },
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = LxDesign.shapeS
                ) {
                    Icon(Icons.Default.Repeat, null, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.tasks), style = ChatType.drawerButton)
                }

                Spacer(modifier = Modifier.height(16.dp))
            }

            if (searchSnapshot.isActive && searchSnapshot.results.isEmpty()) {
                val statusText = when (searchSnapshot.phase) {
                    DrawerSearchPhase.Loading -> R.string.drawer_search_loading
                    DrawerSearchPhase.Failed -> R.string.drawer_search_failed
                    else -> R.string.search_no_results
                }
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(statusText), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
            }

            LazyColumn(state = drawerListState, modifier = Modifier.weight(1f).verticalEdgeFade(edgeFadeDp = 40f, topWeight = stw, bottomWeight = sbw)) {
                if (searchSnapshot.isActive) {
                    items(searchGroupEntries, key = { it.key }) { (convId, entries) ->
                        val bestScore = entries.maxOfOrNull { it.second } ?: 0f
                        SearchResultItem(
                            title = searchTitles[convId] ?: stringResource(R.string.unknown),
                            messages = entries.map { it.first },
                            score = bestScore,
                            query = searchQuery,
                            onClick = {
                                viewModel.selectConversation(convId)
                                scope.launch { drawerState.closeWithMotionPolicy(motionPolicy) }
                            }
                        )
                    }
                } else {
                    items(conversations, key = { it.id }) { conversation ->
                        val isSelected = conversation.id == currentConversationId
                        val isGenerating = conversation.id in generatingConversationIds
                        val indicator = resolveDrawerConversationIndicator(
                            isGenerating = isGenerating,
                            isSelected = isSelected,
                            hasUnreadGeneration = conversation.hasUnreadGeneration,
                        )
                        val menuEnabled = !isSwitching && !isGenerating
                        val unreadDescription =
                            stringResource(R.string.conversation_unread_generation)
                        var showMenu by remember { mutableStateOf(false) }
                        var pressOffset by remember { mutableStateOf(DpOffset.Zero) }
                        var lastPosition by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
                        val density = LocalDensity.current

                        Box {
                        DrawerSwipeToDelete(
                            enabled = menuEnabled,
                            onRequestDelete = { onRequestDelete(conversation.id) },
                        ) {
                        Box {
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(52.dp)
                                    .padding(vertical = 3.dp)
                                    .clip(LxDesign.shapeS)
                                    .pointerInput(showMenu) {
                                        if (!showMenu) {
                                            awaitPointerEventScope {
                                                while (true) {
                                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                                    lastPosition = event.changes.first().position
                                                }
                                            }
                                        }
                                    }
                                    .combinedClickable(
                                        enabled = !isSwitching,
                                        hapticFeedbackEnabled = false,
                                        onClick = {
                                            viewModel.selectConversation(conversation.id)
                                            scope.launch {
                                                drawerState.closeWithMotionPolicy(motionPolicy)
                                            }
                                        },
                                        onLongClick = {
                                            haptics.longPress()
                                            pressOffset = with(density) {
                                                val x = lastPosition.x.toDp().coerceIn(16.dp, 200.dp)
                                                DpOffset(x, lastPosition.y.toDp() - 28.dp)
                                            }
                                            showMenu = true
                                        }
                                    ),
                                color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                shape = LxDesign.shapeS
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(start = 12.dp, end = 16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (isSelected) {
                                        Box(
                                            modifier = Modifier
                                                .width(LxDesign.accentBarThickness)
                                                .height(18.dp)
                                                .clip(RoundedCornerShape(LxDesign.cornerXS))
                                                .background(MaterialTheme.colorScheme.primary)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                    }

                                    if (conversation.pinned) {
                                        Icon(
                                            imageVector = Icons.Default.PushPin,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp),
                                            tint = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                                   else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                    }

                                    Text(
                                        text = conversation.title,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Box(
                                        modifier = Modifier.size(18.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        androidx.compose.animation.AnimatedVisibility(
                                            visible =
                                                indicator ==
                                                    DrawerConversationIndicator.GENERATING,
                                            enter = fadeIn(tween(200)),
                                            exit = fadeOut(tween(200)),
                                        ) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(18.dp),
                                                strokeWidth = 2.dp,
                                                color = if (isSelected) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.primary
                                                },
                                            )
                                        }
                                        androidx.compose.animation.AnimatedVisibility(
                                            visible =
                                                indicator ==
                                                    DrawerConversationIndicator.UNREAD,
                                            enter = fadeIn(tween(200)),
                                            exit = fadeOut(tween(200)),
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(8.dp)
                                                    .background(
                                                        MaterialTheme.colorScheme.primary,
                                                        CircleShape,
                                                    )
                                                    .semantics {
                                                        contentDescription = unreadDescription
                                                    },
                                            )
                                        }
                                    }
                                }
                            }

                            DropdownMenu(
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                                tonalElevation = 6.dp,
                                expanded = showMenu,
                                onDismissRequest = { showMenu = false },
                                offset = pressOffset,
                                shape = LxDesign.shapeS
                            ) {
                                DropdownMenuItem(
                                    text = { Text(if (conversation.pinned) stringResource(R.string.unpin_conversation) else stringResource(R.string.pin_conversation)) },
                                    leadingIcon = { Icon(Icons.Default.PushPin, contentDescription = null) },
                                    enabled = menuEnabled,
                                    onClick = {
                                        showMenu = false
                                        viewModel.toggleConversationPin(conversation.id, !conversation.pinned)
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.generate_title)) },
                                    leadingIcon = { Icon(Icons.Default.Refresh, contentDescription = null) },
                                    enabled = menuEnabled,
                                    onClick = {
                                        showMenu = false
                                        viewModel.generateTitle(conversation.id)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.rename)) },
                                leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                                enabled = menuEnabled,
                                onClick = {
                                    showMenu = false
                                    onRequestRename(conversation.id, conversation.title)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.delete), color = if (menuEnabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.error.copy(alpha = 0.5f)) },
                                leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = if (menuEnabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.error.copy(alpha = 0.5f)) },
                                enabled = menuEnabled,
                                onClick = {
                                    showMenu = false
                                    onRequestDelete(conversation.id)
                                }
                            )
                        }
                        }
                        }
                    }
                }
            }
            }

            Spacer(modifier = Modifier.height(12.dp))

            FilledTonalButton(
                onClick = {
                    focusManager.clearFocus()
                    onOpenSettings()
                    scope.launch { drawerState.closeWithMotionPolicy(motionPolicy) }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .onGloballyPositioned { coords ->
                        val buttonTopPx = coords.positionInWindow().y
                        onSettingsButtonTop((windowHeightPx - buttonTopPx) / density.density)
                    },
                shape = LxDesign.shapeS
            ) {
                Icon(Icons.Default.Settings, null, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.settings), style = ChatType.drawerButton)
            }
        }
    }

}



// ── Merged from ChatDrawerState.kt (P3 preventive split) ─────────────────────

/**
 * Drawer state management — extracted from [ChatApp] to keep the main
 * scaffold composition focused on layout while the navigation-drawer
 * lifecycle (open/close gating, focus clearing, availability effects)
 * lives here.
 *
 * The drawer refuses to open when [drawerEnabled] is false (e.g. in
 * selection mode or when the composer is expanded). Opening also clears
 * the soft-keyboard focus so the drawer does not fight the IME for
 * gesture area.
 *
 * [DrawerAvailabilityEffect] is wired in so that reduced-motion users
 * get an instant snap instead of the default drawer slide animation.
 */

/**
 * Creates and remembers a [DrawerState] whose open/close transitions
 * respect [drawerEnabled] and clear focus on open.
 *
 * Extracted from [ChatApp] so the scaffold body no longer carries the
 * drawer-state boilerplate and the `confirmStateChange` policy reads
 * next to the availability effect that depends on it.
 */
@Composable
internal fun rememberChatDrawerState(
    drawerEnabled: Boolean,
    motionPolicy: LxChatMotionPolicy,
    focusManager: FocusManager,
): DrawerState {
    val latestDrawerEnabled by rememberUpdatedState(drawerEnabled)
    val drawerState = rememberDrawerState(
        initialValue = DrawerValue.Closed,
        confirmStateChange = { newValue ->
            val allowed = newValue == DrawerValue.Closed || latestDrawerEnabled
            if (allowed && newValue != DrawerValue.Closed) {
                focusManager.clearFocus()
            }
            allowed
        },
    )
    DrawerAvailabilityEffect(drawerEnabled, motionPolicy, drawerState)
    return drawerState
}

/**
 * Computes the drawer width (80% of the window) in both [Dp] and raw
 * pixels. The pixel value is needed by the scrim/drag gesture layer
 * while the [Dp] value drives the drawer content layout.
 */
internal fun computeDrawerDimensions(
    density: Density,
    windowWidthPx: Int,
): DrawerDimensions {
    val drawerWidth = with(density) { windowWidthPx.toDp() } * 0.8f
    val drawerWidthPx = with(density) { drawerWidth.toPx() }
    return DrawerDimensions(width = drawerWidth, widthPx = drawerWidthPx)
}

/** Packed drawer geometry so callers receive a single stable value. */
internal data class DrawerDimensions(
    val width: Dp,
    val widthPx: Float,
)
