package com.lxseek.chat.androidcontrol

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread

import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Accessibility bridge that lets a text-only LLM "see" and "touch" the currently focused app.
 *
 * The ToolProvider ([com.lxseek.chat.tool.AndroidAppControllerToolProvider]) reaches this
 * service through the [instance] singleton; no service reference is held directly, so the
 * tool keeps working across the service's own lifecycle (bind/unbind by the user).
 *
 * The node-reading layer follows the multi-window strategy used by Google's Artemis helper:
 * enumerate all windows (dialog / IME / split-screen included) by Z-order, fall back to the
 * active window root, then to focused-node backtracking; clip every node bounds to its window
 * and scrollable ancestors so what the model sees is exactly what is touchable; and on API 33+
 * prefetch descendants to cut Binder round trips.
 *
 * Safety notes:
 *  - Actions are limited to click / set-text / global back & home. Nothing here performs
 *    payments, opening links outside an explicit tool arg, or root.
 *  - The service is inert until the user explicitly enables it in system Accessibility settings.
 */
class AndroidUiControllerService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        // 服务被系统销毁时同样清空单例，避免 ToolProvider 持有已死服务的引用。
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    /** Lightweight view of one node, cheap to build and to serialize. */
    data class UiNodeSnapshot(
        val nodeClass: String,
        val text: String?,
        val contentDescription: String?,
        val resourceId: String?,
        val clickable: Boolean,
        val editable: Boolean,
        val enabled: Boolean,
        val checked: Boolean,
        val focused: Boolean,
        val scrollable: Boolean,
        val packageName: String?,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        // ---- 富语义属性（来自 Artemis）----
        /** 输入框 placeholder；当 [showingHintText] 时 [text] 会被置空，hint 单独存放。 */
        val hint: String? = null,
        /** 表单校验错误文案（AccessibilityNodeInfo.error），登录/注册场景判定失败原因。 */
        val errorText: String? = null,
        /** Compose 语义的 expanded/collapsed 等状态描述（API 30+）。 */
        val stateDescription: String? = null,
        /** 语义标题节点（API 28+），用于长列表结构理解。 */
        val isHeading: Boolean = false,
        /** 分组容器标题（API 28+），如列表的 section 名。 */
        val paneTitle: String? = null,
        /** 悬停提示（API 28+）。 */
        val tooltip: String? = null,
        /** 空输入框正显示 hint（把 hint 当 text 上报的框架行为，需与真文本区分）。 */
        val showingHintText: Boolean = false,
        val password: Boolean = false,
        val longClickable: Boolean = false,
        val selected: Boolean = false,
        /** 节点所属窗口 id（多窗口 dump 时用于区分弹窗/输入法）。 */
        val windowId: Int = 0,
        /** 窗口类型：application / input_method / system / accessibility_overlay 等。 */
        val windowType: String? = null,
    )

    /** 一次截图 + 同一时刻 UI 树的原子快照，坐标与位图像素严格对齐。 */
    data class AtomicSnapshot(
        val screenshotPath: String?,
        val nodes: List<UiNodeSnapshot>,
        val width: Int,
        val height: Int,
        val screenshotError: String? = null,
    )

    /** 一个窗口的 root 及其屏幕矩形（null 表示整个屏幕），dump 时按此裁剪。 */
    private class RawRoot(
        val node: AccessibilityNodeInfo,
        val bounds: Rect?,
        val windowId: Int,
        val windowType: String?,
    )

    /**
     * Read-only snapshot of all visible, interactive nodes across every active window
     * (dialog / IME / popup / split-screen included), not just the active window.
     * Nodes are clipped to the display ∩ window ∩ scrollable ancestors so a list row half
     * under the toolbar keeps a center point the user can actually touch.
     */
    fun dumpCurrentUi(maxNodes: Int = 160): List<UiNodeSnapshot> = synchronized(lock) {
        val out = ArrayList<UiNodeSnapshot>()
        val (screenW, screenH) = screenSize()
        val display = Rect(0, 0, screenW, screenH)
        val visited = intArrayOf(0)
        val seen = HashSet<String>()
        for (raw in activeRawRoots()) {
            if (out.size >= maxNodes || visited[0] >= maxNodes * 4) break
            val clip = Rect(display)
            raw.bounds?.let { clip.intersect(it) }
            collectNode(raw.node, clip, raw.windowId, raw.windowType, 0, out, maxNodes, visited, seen)
            safeRecycle(raw.node)
        }
        return out
    }

    /**
     * 合并截图与 UI 树为一次原子快照：先异步触发硬件截图，同步 dump 多窗口树，
     * 再等截图落盘。width/height 取位图自身维度，调用方拿到的坐标与该图严格一致，
     * 避免「树是上一帧、图是这一帧」的相位差。截图失败不影响树返回。
     */
    fun atomicSnapshot(cacheDir: File): AtomicSnapshot {
        val latch = CountDownLatch(1)
        val holder = AtomicReference<ScreenshotResult?>(null)
        val failed = AtomicReference<Int?>(null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            dispatchScreenshot(holder, failed, latch)
        } else {
            latch.countDown()
        }
        val nodes = dumpCurrentUi()
        val (defaultW, defaultH) = screenSize()

        if (!latch.await(SCREENSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            return AtomicSnapshot(null, nodes, defaultW, defaultH, "takeScreenshot timed out")
        }
        val result = holder.get()
            ?: return AtomicSnapshot(null, nodes, defaultW, defaultH, "screenshot failed (code=${failed.get()})")
        val buffer = result.hardwareBuffer
            ?: return AtomicSnapshot(null, nodes, defaultW, defaultH, "screenshot returned no buffer")
        try {
            val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                ?: return AtomicSnapshot(null, nodes, defaultW, defaultH, "could not wrap screenshot buffer")
            val software = bitmap.copy(Bitmap.Config.ARGB_8888, false)
            bitmap.recycle()
            if (software == null) {
                return AtomicSnapshot(null, nodes, defaultW, defaultH, "could not copy screenshot buffer")
            }
            try {
                val file = File(cacheDir, "atomic_${System.currentTimeMillis()}.png")
                file.outputStream().use { out ->
                    software.compress(Bitmap.CompressFormat.PNG, 90, out)
                }
                return AtomicSnapshot(file.absolutePath, nodes, software.width, software.height, null)
            } finally {
                software.recycle()
            }
        } finally {
            buffer.close()
        }
    }

    /** Click the first node whose text or content-description contains [label]. */
    fun clickByLabel(label: String): Boolean = synchronized(lock) {
        val needle = label.trim()
        // 先查活动窗口；弹窗/菜单在独立窗口时再遍历所有窗口兜底。
        val root = rootInActiveWindow
        if (root != null) {
            val found = findNode(root) { n -> matchesLabel(n, needle) }
            if (found != null) {
                val clicked = found.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                recycleNode(found)
                recycleNode(root)
                if (clicked) return true
            } else {
                recycleNode(root)
            }
        }
        for (raw in activeRawRoots()) {
            if (raw.node === root) { safeRecycle(raw.node); continue }
            val found = findNode(raw.node) { n -> matchesLabel(n, needle) }
            if (found != null) {
                val clicked = found.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                recycleNode(found)
                safeRecycle(raw.node)
                return clicked
            }
            safeRecycle(raw.node)
        }
        false
    }

    /** Focus the target (if a hint is given) or an editable node, then type [text]. */
    fun focusAndInput(text: String, targetHint: String?): Boolean = synchronized(lock) {
        val root = rootInActiveWindow ?: return false
        var edit: AccessibilityNodeInfo? = null
        if (!targetHint.isNullOrBlank()) {
            val target = findNode(root) { n -> matchesLabel(n, targetHint) }
            target?.let { t ->
                t.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                recycleNode(t)
            }
            edit = findNode(root) { n -> n.isEditable && n.isFocused }
        } else {
            edit = findNode(root) { n -> n.isEditable }
        }
        if (edit == null) {
            recycleNode(root)
            return false
        }
        edit.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val bundle = Bundle()
        bundle.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        val result = edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
        recycleNode(edit)
        recycleNode(root)
        result
    }

    /** Tap the visible point (x, y). Prefers clicking the containing clickable node so the app's
     *  onClick semantics fire; falls back to a synthetic tap gesture at that coordinate. */
    fun clickAt(x: Int, y: Int): Boolean = synchronized(lock) {
        val root = rootInActiveWindow ?: return false
        val node = clickableAt(root, x, y)
        val clicked = node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        recycleNode(node)
        recycleNode(root)
        if (clicked) return true
        return dispatchGestureBlocking(tapGesture(x, y, 1L))
    }

    /** Long-press the visible point (x, y): node long-click when possible, else a gesture. */
    fun longPressAt(x: Int, y: Int): Boolean = synchronized(lock) {
        val root = rootInActiveWindow ?: return false
        val node = clickableAt(root, x, y)
        val longClicked = node != null && node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        recycleNode(node)
        recycleNode(root)
        if (longClicked) return true
        return dispatchGestureBlocking(tapGesture(x, y, 600L))
    }

    /** Swipe between two screen points over [durationMs]; used for scrolling lists and paging. */
    fun swipe(fromX: Int, fromY: Int, toX: Int, toY: Int, durationMs: Long = 300L): Boolean = synchronized(lock) {
        val path = Path().apply { moveTo(fromX.toFloat(), fromY.toFloat()); lineTo(toX.toFloat(), toY.toFloat()) }
        val desc = GestureDescription.Builder()
            .addStroke(StrokeDescription(path, 0L, durationMs))
            .build()
        return dispatchGestureBlocking(desc)
    }

    /** Swipe a full directional gesture (up/down/left/right) across a third of the window. */
    fun swipeDirection(direction: String): Boolean = synchronized(lock) {
        val rect = windowRect() ?: return false
        val cx = rect.centerX(); val cy = rect.centerY()
        val dx = rect.width() / 3; val dy = rect.height() / 3
        val (x1, y1, x2, y2) = when (direction.lowercase()) {
            "up" -> Quad(cx, cy + dy, cx, cy - dy)
            "down" -> Quad(cx, cy - dy, cx, cy + dy)
            "left" -> Quad(cx + dx, cy, cx - dx, cy)
            "right" -> Quad(cx - dx, cy, cx + dx, cy)
            else -> return false
        }
        return swipe(x1, y1, x2, y2)
    }

    /**
     * Two-finger pinch zoom: two simultaneous horizontal strokes whose separation grows from
     * [startSpanPx] to [endSpanPx] around (cx, cy) over [durationMs]. endSpan > startSpan zooms
     * in, endSpan < startSpan zooms out. Both strokes run in ONE gesture dispatch so the system
     * sees a real two-pointer gesture.
     */
    fun pinch(cx: Int, cy: Int, startSpanPx: Int, endSpanPx: Int, durationMs: Long = 500L): Boolean = synchronized(lock) {
        if (startSpanPx <= 0 || endSpanPx <= 0) return false
        val finger1 = Path().apply {
            moveTo(cx - startSpanPx / 2f, cy.toFloat())
            lineTo(cx - endSpanPx / 2f, cy.toFloat())
        }
        val finger2 = Path().apply {
            moveTo(cx + startSpanPx / 2f, cy.toFloat())
            lineTo(cx + endSpanPx / 2f, cy.toFloat())
        }
        val desc = GestureDescription.Builder()
            .addStroke(StrokeDescription(finger1, 0L, durationMs))
            .addStroke(StrokeDescription(finger2, 0L, durationMs))
            .build()
        return dispatchGestureBlocking(desc)
    }

    /** Perform a global/system visible action by name: back / home / recents / notifications / quick_settings. */
    fun pressGlobalKey(key: String): Boolean = synchronized(lock) {
        when (key.lowercase()) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            else -> false
        }
    }

    /** Clear the focused (or first) editable field. Text models can't see the cursor, so a
     *  destructive backspace is unreliable — clearing the whole field is deterministic. */
    fun clearFocusedText(): Boolean = synchronized(lock) {
        val root = rootInActiveWindow ?: return false
        val edit = findNode(root) { n -> n.isEditable }
        if (edit == null) {
            recycleNode(root)
            return false
        }
        val bundle = Bundle()
        bundle.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
        val result = edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
        recycleNode(edit)
        recycleNode(root)
        result
    }


    fun goBack(): Boolean = synchronized(lock) {
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun goHome(): Boolean = synchronized(lock) {
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    fun activePackage(): String? = synchronized(lock) {
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString()
        recycleNode(root)
        pkg
    }

    fun isConnected(): Boolean = synchronized(lock) {
        val root = rootInActiveWindow ?: return false
        recycleNode(root)
        true
    }

    /**
     * Capture the current screen via [AccessibilityService.takeScreenshot] (front-window capture,
     * API 30+) and write a PNG into [cacheDir]. Best-effort: secure surfaces return a failure and
     * the screenshot is not guaranteed on all devices. Returns the saved path on success.
     */
    fun takeScreenshot(cacheDir: File): ScreenshotOutcome {
        if (Build.VERSION.SDK_INT < 30) return ScreenshotOutcome.NotSupported
        val latch = CountDownLatch(1)
        val holder = AtomicReference<ScreenshotResult?>(null)
        val failed = AtomicReference<Int?>(null)
        try {
            dispatchScreenshot(holder, failed, latch)
            // 超时兜底：系统回调彻底丢失时不再永久阻塞调用线程。
            if (!latch.await(SCREENSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return ScreenshotOutcome.Failure("takeScreenshot timed out")
            }
            val result = holder.get()
                ?: return ScreenshotOutcome.Failure("screenshot failed (code=${failed.get()})")
            // hardwareBuffer 必须显式 close；所有提前返回路径都经由 finally 兜底，杜绝泄漏。
            val buffer = result.hardwareBuffer
                ?: return ScreenshotOutcome.Failure("screenshot returned no buffer")
            try {
                val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                    ?: return ScreenshotOutcome.Failure("could not wrap screenshot buffer")
                val software = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                bitmap.recycle()
                if (software == null) {
                    return ScreenshotOutcome.Failure("could not copy screenshot buffer")
                }
                try {
                    val file = File(cacheDir, "screenshot_${System.currentTimeMillis()}.png")
                    file.outputStream().use { out ->
                        software.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    return ScreenshotOutcome.Success(file.absolutePath)
                } finally {
                    software.recycle()
                }
            } finally {
                buffer.close()
            }
        } catch (e: Exception) {
            return ScreenshotOutcome.Failure(e.message)
        }
    }

    sealed class ScreenshotOutcome {
        data class Success(val path: String) : ScreenshotOutcome()
        data class Failure(val reason: String?) : ScreenshotOutcome()
        object NotSupported : ScreenshotOutcome()
    }

    // ------------------------------------------------------------------ //
    // 多窗口层级遍历（Artemis 风格）
    // ------------------------------------------------------------------ //

    /**
     * 三层 root 发现策略：
     * 1) getWindows() 按 Z 层级降序枚举所有窗口（App/弹窗/输入法/分屏）；
     * 2) 无应用窗口时回退 rootInActiveWindow；
     * 3) 仍为空则 findFocus 沿父链回溯到顶层 root。
     */
    private fun activeRawRoots(): List<RawRoot> {
        val roots = ArrayList<RawRoot>()
        val seen = HashSet<Int>()
        var hasAppWindow = false

        // Tier 1: 多窗口枚举
        try {
            val windows = windows
            if (!windows.isNullOrEmpty()) {
                val sorted = windows.sortedByDescending { it.layer }
                for (w in sorted) {
                    val root = windowRoot(w) ?: continue
                    if (seen.add(root.hashCode())) {
                        if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) hasAppWindow = true
                        val bounds = Rect()
                        w.getBoundsInScreen(bounds)
                        roots.add(
                            RawRoot(
                                root,
                                if (bounds.isEmpty()) null else bounds,
                                w.id,
                                resolveWindowType(w.type),
                            )
                        )
                    } else {
                        safeRecycle(root)
                    }
                }
            }
        } catch (_: Throwable) {}

        // Tier 2: 活动窗口兜底
        if (!hasAppWindow || roots.isEmpty()) {
            try {
                rootInActiveWindow?.let { r ->
                    if (seen.add(r.hashCode())) {
                        roots.add(0, RawRoot(r, null, r.windowId, "application"))
                    } else {
                        safeRecycle(r)
                    }
                }
            } catch (_: Throwable) {}
        }

        // Tier 3: 焦点回溯（AccessibilityService 无 findFocus，从活动窗口 root 找）
        if (roots.isEmpty()) {
            try {
                val active = rootInActiveWindow
                val focused = active?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?: active?.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
                if (focused != null) {
                    var current = focused
                    var parent = current.parent
                    while (parent != null) {
                        if (current !== focused) safeRecycle(current)
                        current = parent
                        parent = current.parent
                    }
                    if (seen.add(current.hashCode())) {
                        roots.add(0, RawRoot(current, null, current.windowId, "application"))
                    } else {
                        safeRecycle(current)
                    }
                }
                safeRecycle(focused)
                safeRecycle(active)
            } catch (_: Throwable) {}
        }
        return roots
    }

    private fun resolveWindowType(type: Int): String = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "input_method"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "accessibility_overlay"
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "split_screen_divider"
        else -> "unknown"
    }

    /** API 33+ 用 PREFETCH_DESCENDANTS_HYBRID 一次拿整棵子树，省 Binder 往返；低版本走无参版。 */
    @Suppress("NewApi")
    private fun windowRoot(w: AccessibilityWindowInfo): AccessibilityNodeInfo? = try {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                w.getRoot(PREFETCH_DESCENDANTS_HYBRID)
            } catch (_: Throwable) {
                w.root
            }
        } else {
            w.root
        }
    } catch (_: Throwable) {
        null
    }

    @Suppress("NewApi")
    private fun childOf(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? = try {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                node.getChild(index, PREFETCH_DESCENDANTS_HYBRID)
            } catch (_: Throwable) {
                node.getChild(index)
            }
        } else {
            node.getChild(index)
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * 先序收集一个窗口 root 下所有「有文本 / 可交互」的节点。bounds 与 clip（屏幕∩窗口∩
     * scrollable 祖先）求交，完全不可见的部分直接跳过；scrollable 节点收窄其后代的 clip，
     * 使列表项只保留用户真正可点的那块。相同 (文本, bounds) 只保留一份。
     */
    private fun collectNode(
        node: AccessibilityNodeInfo,
        clip: Rect,
        windowId: Int,
        windowType: String?,
        depth: Int,
        out: ArrayList<UiNodeSnapshot>,
        maxNodes: Int,
        visited: IntArray,
        seen: HashSet<String>,
    ) {
        if (depth > MAX_DEPTH || out.size >= maxNodes || visited[0] >= maxNodes * 4) return
        visited[0]++

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.intersect(clip)) return
        if (bounds.isEmpty) return

        val snap = snap(node, bounds, windowId, windowType)
        val text = snap.text?.takeIf { it.isNotBlank() }
        val desc = snap.contentDescription?.takeIf { it.isNotBlank() }
        if (text != null || desc != null || snap.clickable || snap.editable) {
            val key = buildString {
                append(text?.lowercase() ?: "")
                append('|')
                append(desc?.lowercase() ?: "")
                append('|')
                append(bounds.left).append(',').append(bounds.top)
            }
            if (seen.add(key)) out.add(snap)
        }

        val childClip = if (snap.scrollable && !bounds.isEmpty) Rect(bounds) else clip
        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (out.size >= maxNodes || visited[0] >= maxNodes * 4) break
            val child = childOf(node, i) ?: continue
            collectNode(child, childClip, windowId, windowType, depth + 1, out, maxNodes, visited, seen)
            safeRecycle(child)
        }
    }

    private fun snap(node: AccessibilityNodeInfo, bounds: Rect, windowId: Int, windowType: String?): UiNodeSnapshot {
        var hint: String? = null
        var showingHint = false
        var errorText: String? = null
        var stateDescription: String? = null
        var isHeading = false
        var paneTitle: String? = null
        var tooltip: String? = null

        // 富语义属性逐个 try-catch：个别 ROM 的 getter 会抛异常，不能让单个节点毁掉整棵 dump。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                hint = node.hintText?.toString()
                if (node.isShowingHintText) {
                    showingHint = true
                }
            } catch (_: Throwable) {}
        }
        try { errorText = node.error?.toString() } catch (_: Throwable) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try { stateDescription = node.stateDescription?.toString() } catch (_: Throwable) {}
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try { isHeading = node.isHeading } catch (_: Throwable) {}
            try { paneTitle = node.paneTitle?.toString() } catch (_: Throwable) {}
            try { tooltip = node.tooltipText?.toString() } catch (_: Throwable) {}
        }

        // 空输入框的 hint 会被框架当成 text 上报；剥离它避免纯文本模型把 placeholder 当成已有内容。
        var text = node.text?.toString()
        if (showingHint) text = ""

        return UiNodeSnapshot(
            nodeClass = node.className?.toString() ?: "",
            text = text,
            contentDescription = node.contentDescription?.toString(),
            resourceId = node.viewIdResourceName,
            clickable = node.isClickable,
            editable = node.isEditable,
            enabled = node.isEnabled,
            checked = node.isChecked,
            focused = node.isFocused,
            scrollable = node.isScrollable,
            packageName = node.packageName?.toString(),
            x = bounds.left,
            y = bounds.top,
            width = bounds.width(),
            height = bounds.height(),
            hint = hint,
            errorText = errorText,
            stateDescription = stateDescription,
            isHeading = isHeading,
            paneTitle = paneTitle,
            tooltip = tooltip,
            showingHintText = showingHint,
            password = node.isPassword,
            longClickable = node.isLongClickable,
            selected = node.isSelected,
            windowId = windowId,
            windowType = windowType,
        )
    }

    private fun matchesLabel(n: AccessibilityNodeInfo, needle: String): Boolean {
        val t = n.text?.toString() ?: ""
        val d = n.contentDescription?.toString() ?: ""
        return n.isClickable && (t.contains(needle, ignoreCase = true) || d.contains(needle, ignoreCase = true))
    }

    private fun findNode(root: AccessibilityNodeInfo, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val stack = java.util.ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 512) {
            val node = stack.poll() ?: break
            visited++
            if (match(node)) {
                // 命中的节点交给调用方继续使用；栈内其余节点立即回收。
                drainAndRecycle(stack)
                return node
            }
            for (i in 0 until node.childCount) {
                childOf(node, i)?.let { stack.add(it) }
            }
            // 起点 root 由调用方负责回收，这里只回收遍历中获取的子节点。
            if (node !== root) recycleNode(node)
        }
        return null
    }

    /** Returns the smallest (innermost) clickable node whose bounds contain (x, y), if any. */
    private fun clickableAt(root: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        val stack = java.util.ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
        var best: AccessibilityNodeInfo? = null
        var bestArea = Int.MAX_VALUE
        while (stack.isNotEmpty() && visited < 512) {
            val node = stack.poll() ?: break
            visited++
            val rect = Rect()
            node.getBoundsInScreen(rect)
            var recycled = false
            if (rect.contains(x, y)) {
                if (node.isClickable) {
                    val area = rect.width() * rect.height()
                    if (area < bestArea) {
                        // 新命中：旧命中让位回收，node 移交给 best。
                        best?.let { recycleNode(it) }
                        bestArea = area
                        best = node
                        recycled = true
                    }
                }
                for (i in 0 until node.childCount) {
                    childOf(node, i)?.let { stack.add(it) }
                }
            }
            if (!recycled && node !== root) recycleNode(node)
        }
        drainAndRecycle(stack)
        return best
    }

    /** 回收由多窗口遍历（RawRoot）持有的节点；与 [recycleNode] 语义一致。 */
    private fun safeRecycle(node: AccessibilityNodeInfo?) = recycleNode(node)

    /**
     * API<33 时 [AccessibilityNodeInfo] 实例由调用方负责回收（官方在 API 33 起改为
     * 自动管理）。回收失败不影响主流程，仅记录日志。
     */
    private fun recycleNode(node: AccessibilityNodeInfo?) {
        if (node == null) return
        if (Build.VERSION.SDK_INT < 33) {
            try {
                node.recycle()
            } catch (_: Exception) {
                // 个别 ROM 上节点已被系统回收，忽略即可。
            }
        }
    }

    /** 清空节点栈并逐个回收，用于遍历提前退出的场景。 */
    private fun drainAndRecycle(stack: java.util.ArrayDeque<AccessibilityNodeInfo>) {
        while (stack.isNotEmpty()) {
            recycleNode(stack.poll())
        }
    }

    /** A single-stroke gesture at a point, [durationMs] long (1ms = tap, ~600ms = long press). */
    private fun tapGesture(x: Int, y: Int, durationMs: Long): GestureDescription {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return GestureDescription.Builder()
            .addStroke(StrokeDescription(path, 0L, durationMs))
            .build()
    }

    /**
     * Dispatches a gesture and blocks (bounded by [GESTURE_TIMEOUT_MS]) for the callback.
     *
     * 回调跑在专用的后台线程（见 [gestureHandler]）而非主线程：此前回调建在
     * mainLooper 上，一旦本方法在主线程被调用，latch.await() 与回调互相等待，
     * 造成主线程假死（H1 死锁）。回调不依赖主线程后，即使调用方在主线程，
     * latch 也能由后台回调正常 countDown；超时兜底保证回调彻底丢失时也不会无限阻塞。
     */
    private fun dispatchGestureBlocking(desc: GestureDescription): Boolean {
        val latch = CountDownLatch(1)
        val done = AtomicReference<Boolean?>(null)
        if (!dispatchGesture(desc, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { done.set(true); latch.countDown() }
            override fun onCancelled(gestureDescription: GestureDescription?) { done.set(false); latch.countDown() }
        }, gestureHandler)) return false
        // 8s 覆盖最长的 5s 手势 + 系统调度余量。
        if (!latch.await(GESTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return false
        return done.get() ?: false
    }

    /** Bounds of the active window's root node, used to derive gesture geometry. */
    private fun windowRect(): Rect? = synchronized(lock) {
        val root = rootInActiveWindow ?: return null
        val rect = Rect()
        root.getBoundsInScreen(rect)
        recycleNode(root)
        rect
    }

    private fun screenSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    /**
     * 触发一次截图：系统对 takeScreenshot 每 ~333ms 限一次（errorCode=3），回调失败时
     * 等 350ms 重试一次再放弃，比直接报错对连续观察友好得多。回调统一落 latch。
     */
    private fun dispatchScreenshot(
        holder: AtomicReference<ScreenshotResult?>,
        failed: AtomicReference<Int?>,
        latch: CountDownLatch,
    ) {
        requestScreenshotOnce(holder, failed, latch, allowRetry = true)
    }

    @Suppress("NewApi")
    private fun requestScreenshotOnce(
        holder: AtomicReference<ScreenshotResult?>,
        failed: AtomicReference<Int?>,
        latch: CountDownLatch,
        allowRetry: Boolean,
    ) {
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        holder.set(screenshot)
                        latch.countDown()
                    }

                    override fun onFailure(errorCode: Int) {
                        if (allowRetry && errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                            screenshotExecutor.execute {
                                try {
                                    Thread.sleep(SCREENSHOT_RETRY_DELAY_MS)
                                } catch (_: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                }
                                requestScreenshotOnce(holder, failed, latch, allowRetry = false)
                            }
                            return
                        }
                        failed.set(errorCode)
                        latch.countDown()
                    }
                },
            )
        } catch (_: Throwable) {
            latch.countDown()
        }
    }

    /** Tiny holder for a 4-int coordinate quadruple used by [swipeDirection]. */
    private data class Quad(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

    companion object {
        private const val MAX_DEPTH = 60
        private const val PREFETCH_DESCENDANTS_HYBRID = 1 shl 3

        private const val ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT = 3
        private const val SCREENSHOT_RETRY_DELAY_MS = 350L
        private const val SCREENSHOT_TIMEOUT_MS = 5_000L

        private val lock = Any()

        /** Set on [onServiceConnected], cleared on [onUnbind]. Never holds a strong view owner. */
        @Volatile
        var instance: AndroidUiControllerService? = null

        /** 手势回调专用后台线程：回调不依赖主线程，避免主线程 await 时的相互等待。 */
        private val gestureHandlerThread: HandlerThread =
            HandlerThread("ui-gesture-callback").apply { start() }

        private val gestureHandler = Handler(gestureHandlerThread.looper)

        /** 截图回调执行器：进程内复用，避免每次截图新建/销毁线程池。 */
        private val screenshotExecutor: ExecutorService =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "ui-screenshot").apply { isDaemon = true }
            }

        /** 手势最长 5s（pinch 上限）+ 调度余量。 */
        private const val GESTURE_TIMEOUT_MS = 8_000L
    }
}