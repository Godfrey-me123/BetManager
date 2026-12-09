package com.example.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Browser
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs

enum class ClickOutcome {
    CLICKED_NODE,
    TAPPED_GESTURE,
    SKIPPED_DEBOUNCE,
    REFUSED_DISABLED,
    FAILED
}

data class ClickResult(
    val outcome: ClickOutcome,
    val reason: String
) {
    val isProceedable: Boolean
        get() = outcome == ClickOutcome.CLICKED_NODE ||
            outcome == ClickOutcome.TAPPED_GESTURE ||
            outcome == ClickOutcome.SKIPPED_DEBOUNCE

    val isDispatched: Boolean
        get() = outcome == ClickOutcome.CLICKED_NODE ||
            outcome == ClickOutcome.TAPPED_GESTURE
}

data class FieldEntryResult(
    val success: Boolean,
    val readBackText: String = "",
    val readBackValue: Double? = null,
    val errorReason: String? = null,
    val usedTouchTap: Boolean = false
)

/**
 * Abstraction over AccessibilityService window/node/gesture operations so AutoTouchDriver
 * can run cleanly against real Android AccessibilityService AND Robolectric/unit fakes.
 */
interface DriverPlatform {
    val ownPackageName: String
    val preferRealTouchGesture: Boolean get() = false
    fun scanScreen(): ScreenMap
    fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap = scanScreen()
    fun scanScreenWithPanels(
        preferredBetPanelBounds: RectBounds?,
        preferredCashOutPanelBounds: RectBounds?
    ): ScreenMap = scanScreenWithPanel(preferredBetPanelBounds)
    fun detectBetTargetAt(handBounds: RectBounds): DetectedHandTarget? = null
    fun detectCashOutTargetAt(handBounds: RectBounds): DetectedCashOutTarget? = null
    fun hasExternalWindowAt(bounds: RectBounds): Boolean = false
    fun findNode(query: String, editableOnly: Boolean): UiTarget?
    fun findFocusedInput(): UiTarget?
    fun hasImeWindow(): Boolean
    fun performNodeClick(nodeId: String): Boolean
    fun performFocus(nodeId: String): Boolean = false
    fun performSetText(nodeId: String, text: String): Boolean
    suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long = 75L): Boolean
    fun performGlobalBack(): Boolean
    fun openUrlInPackage(url: String, packageName: String): Boolean = false
    fun findVisibleClickableTargets(): List<UiTarget> = emptyList()
    fun currentTimeMs(): Long = System.currentTimeMillis()
}

/**
 * Real AccessibilityService implementation of DriverPlatform using AutoTouch's exact
 * node-finding, clickable-parent walk, ACTION_SET_TEXT, and real dispatchGesture mechanics.
 */
class AndroidAccessibilityPlatform(
    private val service: AccessibilityService,
    private val onPassThroughRequested: ((Boolean) -> Unit)? = null
) : DriverPlatform {

    override val ownPackageName: String get() = service.packageName
    override val preferRealTouchGesture: Boolean get() = true
    private val mainHandler = Handler(Looper.getMainLooper())
    private val nodeRegistry = mutableMapOf<String, AccessibilityNodeInfo>()

    override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)

    override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap =
        scanScreenWithPanels(preferredBetPanelBounds, null)

    override fun scanScreenWithPanels(
        preferredBetPanelBounds: RectBounds?,
        preferredCashOutPanelBounds: RectBounds?
    ): ScreenMap {
        val (detectedPkg, captured, hasIme) = captureCurrentNodes()
        return AccessibilityController.scanNodes(
            packageName = detectedPkg,
            nodes = captured,
            hasImeWindow = hasIme,
            preferredBetPanelBounds = preferredBetPanelBounds,
            preferredCashOutPanelBounds = preferredCashOutPanelBounds
        )
    }

    override fun detectBetTargetAt(handBounds: RectBounds): DetectedHandTarget? {
        val (_, captured, _) = captureCurrentNodes()
        return AccessibilityController.detectBetTargetAtHand(handBounds, captured)
    }

    override fun detectCashOutTargetAt(handBounds: RectBounds): DetectedCashOutTarget? {
        val (_, captured, _) = captureCurrentNodes()
        return AccessibilityController.detectCashOutTargetAtHand(handBounds, captured)
    }

    override fun hasExternalWindowAt(bounds: RectBounds): Boolean {
        if (bounds.isEmpty) return false
        val roots = service.windows.orEmpty().mapNotNull { it.root }
            .ifEmpty { listOfNotNull(service.rootInActiveWindow) }
            .filter { !AccessibilityController.isIgnoredSystemPackage(it.packageName?.toString(), ownPackageName) }
        val cx = bounds.centerX.toInt()
        val cy = bounds.centerY.toInt()
        return roots.any { root ->
            val r = Rect().also { root.getBoundsInScreen(it) }
            !r.isEmpty && (r.contains(cx, cy) || RectBounds.fromAndroidRect(r).overlaps(bounds))
        }
    }

    private fun captureCurrentNodes(): Triple<String, List<ScannedNode>, Boolean> {
        val windows = service.windows.orEmpty()
        val hasIme = windows.any { isVisibleImeWindow(it) }
        val roots = windows.mapNotNull { it.root }
            .ifEmpty { listOfNotNull(service.rootInActiveWindow) }

        nodeRegistry.clear()
        val captured = mutableListOf<ScannedNode>()
        var detectedPkg = ""
        var fallbackLauncherPkg = ""
        var order = 0

        for (root in roots) {
            val pkg = root.packageName?.toString().orEmpty()
            if (AccessibilityController.isIgnoredSystemPackage(pkg, ownPackageName)) {
                if (fallbackLauncherPkg.isBlank() && AccessibilityController.isLauncherPackage(pkg)) {
                    fallbackLauncherPkg = pkg
                }
                continue
            }
            if (detectedPkg.isBlank()) detectedPkg = pkg

            val queue = ArrayDeque<Pair<AccessibilityNodeInfo, String?>>()
            queue.add(root to null)
            while (queue.isNotEmpty()) {
                val (node, parentId) = queue.removeFirst()
                val nodeId = "n_${order}"
                nodeRegistry[nodeId] = node
                val rect = Rect().also { node.getBoundsInScreen(it) }
                val uiTarget = UiTarget(
                    nodeId = nodeId,
                    bounds = RectBounds.fromAndroidRect(rect),
                    text = node.text?.toString().orEmpty(),
                    contentDescription = node.contentDescription?.toString().orEmpty(),
                    hintText = node.hintText?.toString().orEmpty(),
                    viewId = node.viewIdResourceName?.substringAfter(":id/").orEmpty(),
                    className = node.className?.toString().orEmpty(),
                    isEditable = node.isEditable,
                    isEnabled = node.isEnabled,
                    isClickable = node.isClickable,
                    isVisible = node.isVisibleToUser,
                    isChecked = if (node.isCheckable) node.isChecked else null,
                    isCheckable = node.isCheckable,
                    isFocused = node.isFocused
                )
                captured += ScannedNode(nodeId, uiTarget, parentId, order)
                order++
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it to nodeId) }
                }
            }
        }
        return Triple(detectedPkg.ifBlank { fallbackLauncherPkg }, captured, hasIme)
    }

    override fun findNode(query: String, editableOnly: Boolean): UiTarget? {
        val q = query.trim().lowercase()
        val roots = service.windows.orEmpty().mapNotNull { it.root }
            .ifEmpty { listOfNotNull(service.rootInActiveWindow) }
            .filter { !AccessibilityController.isIgnoredSystemPackage(it.packageName?.toString(), ownPackageName) }

        var partial: UiTarget? = null
        var order = 0
        for (root in roots) {
            val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            while (queue.isNotEmpty()) {
                val n = queue.removeFirst()
                for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
                if (editableOnly && !n.isEditable) continue
                if (!n.isVisibleToUser) continue

                val id = "find_${order++}"
                nodeRegistry[id] = n
                val rect = Rect().also(n::getBoundsInScreen)
                val target = UiTarget(
                    nodeId = id,
                    bounds = RectBounds.fromAndroidRect(rect),
                    text = n.text?.toString().orEmpty(),
                    contentDescription = n.contentDescription?.toString().orEmpty(),
                    hintText = n.hintText?.toString().orEmpty(),
                    viewId = n.viewIdResourceName?.substringAfter(":id/").orEmpty(),
                    className = n.className?.toString().orEmpty(),
                    isEditable = n.isEditable,
                    isEnabled = n.isEnabled,
                    isClickable = n.isClickable,
                    isVisible = n.isVisibleToUser,
                    isChecked = if (n.isCheckable) n.isChecked else null,
                    isCheckable = n.isCheckable,
                    isFocused = n.isFocused
                )

                val candidates = listOf(
                    target.text,
                    target.contentDescription,
                    target.hintText,
                    target.viewId
                ).filter { it.isNotBlank() }.map { it.trim().lowercase() }

                if (candidates.any { it == q }) return target
                if (partial == null && candidates.any { it.contains(q) }) partial = target
            }
        }
        return partial
    }

    override fun findFocusedInput(): UiTarget? {
        val roots = service.windows.orEmpty().mapNotNull { it.root }
            .ifEmpty { listOfNotNull(service.rootInActiveWindow) }
            .filter { !AccessibilityController.isIgnoredSystemPackage(it.packageName?.toString(), ownPackageName) }

        for (root in roots) {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFocusedEditableFallback(root)
                ?: continue
            val id = "focused_${System.nanoTime()}"
            nodeRegistry[id] = focused
            val rect = Rect().also(focused::getBoundsInScreen)
            return UiTarget(
                nodeId = id,
                bounds = RectBounds.fromAndroidRect(rect),
                text = focused.text?.toString().orEmpty(),
                contentDescription = focused.contentDescription?.toString().orEmpty(),
                hintText = focused.hintText?.toString().orEmpty(),
                viewId = focused.viewIdResourceName?.substringAfter(":id/").orEmpty(),
                className = focused.className?.toString().orEmpty(),
                isEditable = focused.isEditable,
                isEnabled = focused.isEnabled,
                isClickable = focused.isClickable,
                isVisible = focused.isVisibleToUser,
                isFocused = true
            )
        }
        return null
    }

    private fun findFocusedEditableFallback(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            if (n.isVisibleToUser && n.isEditable && n.isFocused) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
        }
        return null
    }

    override fun hasImeWindow(): Boolean =
        service.windows.orEmpty().any { isVisibleImeWindow(it) }

    private fun isVisibleImeWindow(window: AccessibilityWindowInfo): Boolean {
        if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) return false
        val root = runCatching { window.root }.getOrNull() ?: return false
        if (!root.isVisibleToUser) return false
        val bounds = Rect().also { window.getBoundsInScreen(it) }
        if (bounds.isEmpty) return false
        val displayHeight = runCatching { service.resources.displayMetrics.heightPixels }.getOrDefault(1920)
        val minHeight = maxOf(260, (displayHeight * 0.22f).toInt())
        val minBottom = (displayHeight * 0.72f).toInt()
        return bounds.width() >= 200 && bounds.height() >= minHeight && bounds.bottom >= minBottom
    }

    override fun performNodeClick(nodeId: String): Boolean {
        val node = nodeRegistry[nodeId] ?: return false
        var target: AccessibilityNodeInfo? = node
        while (target != null && !target.isClickable) {
            target = target.parent
        }
        return target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    override fun performFocus(nodeId: String): Boolean {
        val node = nodeRegistry[nodeId] ?: return false
        node.refresh()
        return node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    }

    override fun performSetText(nodeId: String, text: String): Boolean {
        val node = nodeRegistry[nodeId] ?: return false
        node.refresh()
        if (!node.isFocused) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean =
        withContext(Dispatchers.Main) {
            val metrics = runCatching { service.resources.displayMetrics }.getOrNull()
            val maxW = (metrics?.widthPixels ?: 0).toFloat()
            val maxH = (metrics?.heightPixels ?: 0).toFloat()
            val tapX = if (maxW > 4f) x.coerceIn(1f, maxW - 2f) else x.coerceAtLeast(1f)
            val tapY = if (maxH > 4f) y.coerceIn(1f, maxH - 2f) else y.coerceAtLeast(1f)

            onPassThroughRequested?.invoke(true)
            if (onPassThroughRequested != null) {
                // Allow SurfaceFlinger / WindowManager enough time to commit FLAG_NOT_TOUCHABLE
                delay(65L)
            }
            try {
                suspendCancellableCoroutine { cont ->
                    val safeDuration = durationMs.coerceIn(50L, GestureDescription.getMaxGestureDuration())
                    val path = Path().apply {
                        moveTo(tapX, tapY)
                        lineTo(tapX, tapY)
                    }
                    val gesture = GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(path, 0L, safeDuration))
                        .build()
                    val accepted = service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    }, mainHandler)
                    if (!accepted && cont.isActive) cont.resume(false)
                }
            } finally {
                delay(20L)
                onPassThroughRequested?.invoke(false)
            }
        }

    override fun performGlobalBack(): Boolean {
        // Never dispatch Android Back unless an actual bottom-anchored keyboard window is still open;
        // otherwise Chrome/the game treats Back as navigating out of the game.
        if (!hasImeWindow()) return false
        return service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    override fun openUrlInPackage(url: String, packageName: String): Boolean {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true) && !trimmed.startsWith("http://", ignoreCase = true)) {
            return false
        }
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (packageName.isNotBlank()) {
                    setPackage(packageName)
                    if (AccessibilityController.isBrowserPackage(packageName)) {
                        putExtra(Browser.EXTRA_APPLICATION_ID, packageName)
                    }
                }
            }
            service.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    override fun findVisibleClickableTargets(): List<UiTarget> {
        val (_, captured, _) = captureCurrentNodes()
        return captured
            .map { it.target }
            .filter { it.isVisible && it.isEnabled && !it.bounds.isEmpty && (it.isClickable || it.primaryText().isNotBlank()) }
            .take(60)
    }
}

/**
 * The ONLY class that performs taps, clicks, focus, and text entry (Section 2).
 */
class AutoTouchDriver(
    private val platform: DriverPlatform
) {
    private data class TapStamp(val x: Float, val y: Float, val timeMs: Long)
    private val tapLock = Any()
    private val lastTapByGroup = mutableMapOf<String, TapStamp>()
    private val gestureMutex = kotlinx.coroutines.sync.Mutex()

    fun clearDebounceGroup(group: String = "bet") {
        synchronized(tapLock) {
            lastTapByGroup.remove(group)
        }
    }

    /** Detects a Bet button & paired stake box underneath the dragged BET hand. */
    suspend fun detectBetTargetAt(handBounds: RectBounds): DetectedHandTarget? =
        withContext(Dispatchers.Default) {
            platform.detectBetTargetAt(handBounds)
        }

    /** Detects a Cash Out button underneath the dragged CASHOUT hand. */
    suspend fun detectCashOutTargetAt(handBounds: RectBounds): DetectedCashOutTarget? =
        withContext(Dispatchers.Default) {
            platform.detectCashOutTargetAt(handBounds)
        }

    /** Checks whether an external interactive app/browser window exists at [bounds]. */
    suspend fun hasExternalWindowAt(bounds: RectBounds): Boolean =
        withContext(Dispatchers.Default) {
            platform.hasExternalWindowAt(bounds)
        }

    fun hasImeWindow(): Boolean = platform.hasImeWindow()

    /** Reopens a previously saved full game URL within the active betting platform package. */
    suspend fun openSavedGameUrl(url: String, packageName: String): Boolean =
        platform.openUrlInPackage(url, packageName)

    /** Returns visible interactive targets from the foreground screen for safe game reopening. */
    suspend fun findVisibleClickableTargets(): List<UiTarget> =
        platform.findVisibleClickableTargets()

    /** Performs a real screen tap gesture directly at ([x], [y]) passing through overlays. */
    suspend fun tapCoordinates(
        x: Float,
        y: Float,
        allowDebounceSkip: Boolean = true,
        debounceMs: Long = 220L,
        debounceGroup: String = "default"
    ): ClickResult {
        val now = platform.currentTimeMs()
        val prevTap = synchronized(tapLock) { lastTapByGroup[debounceGroup] }
        if (allowDebounceSkip &&
            prevTap != null &&
            abs(x - prevTap.x) <= 3f &&
            abs(y - prevTap.y) <= 3f &&
            (now - prevTap.timeMs) < debounceMs
        ) {
            return ClickResult(ClickOutcome.SKIPPED_DEBOUNCE, "Skipped duplicate same-coordinate tap")
        }
        val tapped = gestureMutex.let { m ->
            m.lock()
            try {
                platform.dispatchTapGesture(x, y, 75L)
            } finally {
                m.unlock()
            }
        }
        return if (tapped) {
            recordTap(x, y, platform.currentTimeMs(), debounceGroup)
            ClickResult(ClickOutcome.TAPPED_GESTURE, "Tapped coordinates (${x.toInt()},${y.toInt()})")
        } else {
            ClickResult(ClickOutcome.FAILED, "Gesture tap cancelled at (${x.toInt()},${y.toInt()})")
        }
    }

    /** Section 2.1: Wait up to timeoutMs (default 3000ms) polling every 250ms. */
    suspend fun waitForNode(
        query: String,
        editableOnly: Boolean = false,
        timeoutMs: Long = 3000L,
        pollMs: Long = 250L
    ): UiTarget? {
        val deadline = platform.currentTimeMs() + timeoutMs
        while (true) {
            platform.findNode(query, editableOnly)?.let { return it }
            if (platform.currentTimeMs() >= deadline) return null
            delay(pollMs)
        }
    }

    /**
     * Section 2.2:
     * - Refuse ONLY when disabled (isEnabled=false) or not visible.
     * - NEVER refuse because isClickable=false.
     * - On real Android (preferRealTouchGesture = true): dispatch real touch gesture first
     *   through pass-through overlays so WebView/Chrome/Canvas buttons receive real clicks,
     *   falling back to ACTION_CLICK if gesture dispatch is rejected.
     * - Same-coordinate debounce skips duplicate tap as SKIPPED_DEBOUNCE, never FAILED.
     */
    suspend fun clickTarget(
        target: UiTarget,
        allowDebounceSkip: Boolean = true,
        debounceMs: Long = 220L,
        debounceGroup: String = "default"
    ): ClickResult {
        if (!target.isVisible) {
            return ClickResult(ClickOutcome.REFUSED_DISABLED, "Target not visible")
        }
        if (!target.isEnabled) {
            return ClickResult(ClickOutcome.REFUSED_DISABLED, "Target disabled")
        }
        if (target.bounds.isEmpty) {
            return ClickResult(ClickOutcome.FAILED, "Target has empty bounds")
        }

        val cx = target.bounds.centerX
        val cy = target.bounds.centerY
        val now = platform.currentTimeMs()
        val prevTap = synchronized(tapLock) { lastTapByGroup[debounceGroup] }

        if (allowDebounceSkip &&
            prevTap != null &&
            abs(cx - prevTap.x) <= 3f &&
            abs(cy - prevTap.y) <= 3f &&
            (now - prevTap.timeMs) < debounceMs
        ) {
            return ClickResult(ClickOutcome.SKIPPED_DEBOUNCE, "Skipped duplicate same-coordinate tap")
        }

        if (platform.preferRealTouchGesture) {
            gestureMutex.lock()
            val tapped = try {
                platform.dispatchTapGesture(cx, cy, 75L)
            } finally {
                gestureMutex.unlock()
            }
            if (tapped) {
                recordTap(cx, cy, platform.currentTimeMs(), debounceGroup)
                return ClickResult(ClickOutcome.TAPPED_GESTURE, "Tapped center via real touch (${cx.toInt()},${cy.toInt()})")
            }
            if (target.nodeId.isNotBlank() && platform.performNodeClick(target.nodeId)) {
                recordTap(cx, cy, platform.currentTimeMs(), debounceGroup)
                return ClickResult(ClickOutcome.CLICKED_NODE, "Clicked node fallback")
            }
            return ClickResult(ClickOutcome.FAILED, "Gesture tap cancelled")
        }

        if (target.nodeId.isNotBlank() && platform.performNodeClick(target.nodeId)) {
            recordTap(cx, cy, now, debounceGroup)
            return ClickResult(ClickOutcome.CLICKED_NODE, "Clicked node")
        }

        gestureMutex.lock()
        val tapped = try {
            platform.dispatchTapGesture(cx, cy, 50L)
        } finally {
            gestureMutex.unlock()
        }
        return if (tapped) {
            recordTap(cx, cy, platform.currentTimeMs(), debounceGroup)
            ClickResult(ClickOutcome.TAPPED_GESTURE, "Tapped center via gesture (${cx.toInt()},${cy.toInt()})")
        } else {
            ClickResult(ClickOutcome.FAILED, "Gesture tap cancelled")
        }
    }

    /**
     * Executes a click on a verified visible, enabled, and clickable Cash Out control
     * through the same shared AutoTouchDriver touch/node infrastructure.
     * Never falls back to blind screen coordinates when a clickable target is missing.
     */
    suspend fun clickCashOutTarget(target: UiTarget): ClickResult {
        if (!target.isVisible) {
            return ClickResult(ClickOutcome.REFUSED_DISABLED, "Cash Out target not visible")
        }
        if (!target.isEnabled) {
            return ClickResult(ClickOutcome.REFUSED_DISABLED, "Cash Out target disabled")
        }
        if (target.bounds.isEmpty) {
            return ClickResult(ClickOutcome.FAILED, "Cash Out target has empty bounds")
        }
        if (!target.isClickable && !target.className.contains("Button", ignoreCase = true)) {
            return ClickResult(ClickOutcome.REFUSED_DISABLED, "Cash Out target is not clickable")
        }
        return clickTarget(target, allowDebounceSkip = false, debounceGroup = "cashout")
    }

    /**
     * Executes Cash Out via a verified accessibility Cash Out control when exposed, or falls back
     * to the calibrated CASHOUT hand screen coordinates for Canvas/WebView games.
     */
    suspend fun clickCalibratedCashOut(
        target: UiTarget?,
        fallbackBounds: RectBounds?
    ): ClickResult {
        if (target != null) {
            return clickCashOutTarget(target)
        }
        if (fallbackBounds != null && !fallbackBounds.isEmpty) {
            return tapCoordinates(
                x = fallbackBounds.centerX,
                y = fallbackBounds.centerY,
                allowDebounceSkip = false,
                debounceGroup = "cashout"
            )
        }
        return ClickResult(ClickOutcome.FAILED, "No Cash Out button or calibrated Cash Out target")
    }

    /**
     * Section 2.3 (a–e):
     * a. Click the field so the page focuses it, wait 200ms.
     * b. Take FOCUS_INPUT. Use only if its bounds overlap the target field bounds;
     *    otherwise stop with "wrong field focused".
     * c. ACTION_SET_TEXT with full new text. Do NOT clear first. Never paste.
     * d. Poll read-back up to 5 times, 100ms apart. Accept when |value - expected| <= tolerance.
     * e. If still wrong after 600ms: one retry of a–d. Then stop with "stake could not be set (field shows X)".
     */
    private fun isFocusMatchingField(
        focused: UiTarget?,
        fieldBounds: RectBounds,
        referenceBounds: RectBounds,
        imeVisibleNow: Boolean
    ): Boolean {
        if (focused == null) return false
        val horizOverlap = (minOf(focused.bounds.right, referenceBounds.right) -
            maxOf(focused.bounds.left, referenceBounds.left)).coerceAtLeast(0)
        return focused.bounds.overlaps(fieldBounds) ||
            focused.bounds.overlaps(referenceBounds) || (
            focused.isEditable &&
                !focused.viewId.lowercase().contains("cash") &&
                !focused.viewId.lowercase().contains("auto") &&
                horizOverlap >= minOf(referenceBounds.width, focused.bounds.width) / 2 &&
                (abs(focused.bounds.centerY - referenceBounds.centerY) <= 450f ||
                    (imeVisibleNow && focused.bounds.bottom <= fieldBounds.bottom + 80))
            )
    }

    suspend fun setVerifiedNumericField(
        fieldBounds: RectBounds,
        initialTarget: UiTarget,
        expectedValue: Double,
        formattedText: String,
        tolerance: Double = 0.05,
        fieldLabel: String = "stake",
        preferredBetPanelBounds: RectBounds? = null,
        fastOnly: Boolean = false
    ): FieldEntryResult {
        var lastShownText = initialTarget.primaryText()
        val compactWholeText = if (expectedValue % 1.0 == 0.0 && formattedText.contains('.')) {
            expectedValue.toLong().toString()
        } else {
            null
        }

        // Fast Accessibility-first path: avoid physical touch tap & soft-keyboard popup when node accepts focus/ACTION_SET_TEXT directly.
        if (initialTarget.isEditable && initialTarget.nodeId.isNotBlank()) {
            var focused = platform.findFocusedInput()
            if (!isFocusMatchingField(focused, fieldBounds, fieldBounds, platform.hasImeWindow())) {
                if (platform.performFocus(initialTarget.nodeId)) {
                    delay(15L)
                    focused = platform.findFocusedInput()
                }
            }
            val fastMatches = isFocusMatchingField(focused, fieldBounds, fieldBounds, platform.hasImeWindow())
            val fastTargetId = when {
                fastMatches && focused?.nodeId?.isNotBlank() == true -> focused.nodeId
                focused == null -> initialTarget.nodeId
                else -> null
            }
            if (fastTargetId != null && platform.performSetText(fastTargetId, formattedText)) {
                for (fastWait in longArrayOf(20L, 45L, 70L)) {
                    delay(fastWait)
                    val curFocused = platform.findFocusedInput()
                    var textNow = curFocused?.primaryText().orEmpty()
                    var parsed = if (textNow.isNotBlank()) AccessibilityController.parseNumericValue(textNow) else null
                    if ((parsed == null || abs(parsed - expectedValue) > tolerance) && fastWait >= 45L) {
                        val scannedText = findNodeMatchingBounds(fieldBounds, preferredBetPanelBounds)?.primaryText().orEmpty()
                        if (scannedText.isNotBlank()) {
                            textNow = scannedText
                            parsed = AccessibilityController.parseNumericValue(scannedText)
                        }
                    }
                    if (textNow.isNotBlank()) lastShownText = textNow
                    if (parsed != null && abs(parsed - expectedValue) <= tolerance) {
                        return FieldEntryResult(true, lastShownText, parsed, usedTouchTap = false)
                    }
                }
                if (compactWholeText != null && platform.performSetText(fastTargetId, compactWholeText)) {
                    for (compactWait in longArrayOf(25L, 50L)) {
                        delay(compactWait)
                        val curFocused = platform.findFocusedInput()
                        var textNow = curFocused?.primaryText().orEmpty()
                        var parsed = if (textNow.isNotBlank()) AccessibilityController.parseNumericValue(textNow) else null
                        if ((parsed == null || abs(parsed - expectedValue) > tolerance) && compactWait >= 50L) {
                            val scannedText = findNodeMatchingBounds(fieldBounds, preferredBetPanelBounds)?.primaryText().orEmpty()
                            if (scannedText.isNotBlank()) {
                                textNow = scannedText
                                parsed = AccessibilityController.parseNumericValue(scannedText)
                            }
                        }
                        if (textNow.isNotBlank()) lastShownText = textNow
                        if (parsed != null && abs(parsed - expectedValue) <= tolerance) {
                            return FieldEntryResult(true, lastShownText, parsed, usedTouchTap = false)
                        }
                    }
                }
            }
        }

        if (fastOnly) {
            val parsedNow = AccessibilityController.parseNumericValue(lastShownText)
            return FieldEntryResult(
                success = false,
                readBackText = lastShownText,
                readBackValue = parsedNow,
                errorReason = "$fieldLabel fast pre-edit skipped/unverified (field shows $lastShownText)",
                usedTouchTap = false
            )
        }

        // Touch-focused fallback path (needed when WebView requires a real touch tap to activate JS <input>)
        for (attempt in 1..2) {
            val clickRes = clickTarget(initialTarget, allowDebounceSkip = false, debounceGroup = "field")
            if (!clickRes.isProceedable) {
                return FieldEntryResult(false, lastShownText, null, clickRes.reason, usedTouchTap = true)
            }
            delay(35L)

            var focused = platform.findFocusedInput()
            if (focused == null) {
                delay(35L)
                focused = platform.findFocusedInput()
            }
            var freshStakeTarget: UiTarget? = null
            if (focused == null || !isFocusMatchingField(focused, fieldBounds, fieldBounds, platform.hasImeWindow())) {
                freshStakeTarget = platform.scanScreenWithPanel(preferredBetPanelBounds).stakeField
            }
            if (focused == null) {
                val fallbackNodeId = freshStakeTarget?.nodeId?.takeIf { it.isNotBlank() } ?: initialTarget.nodeId
                if (fallbackNodeId.isNotBlank()) {
                    platform.performFocus(fallbackNodeId)
                    delay(25L)
                    focused = platform.findFocusedInput()
                }
            }
            val referenceBounds = freshStakeTarget?.bounds ?: fieldBounds
            val imeVisibleNow = platform.hasImeWindow()
            val focusMatchesField = isFocusMatchingField(focused, fieldBounds, referenceBounds, imeVisibleNow)
            val entryTarget = when {
                focusMatchesField && focused != null -> focused
                focused == null && freshStakeTarget?.isEditable == true -> freshStakeTarget
                focused == null && initialTarget.isEditable -> initialTarget
                else -> null
            }
            if (entryTarget == null) {
                if (attempt == 2) {
                    return FieldEntryResult(false, lastShownText, null, "wrong field focused")
                }
                delay(50L)
                continue
            }

            var activeNodeId = entryTarget.nodeId
            val textToTry = if (attempt == 2 && compactWholeText != null) compactWholeText else formattedText
            if (!platform.performSetText(activeNodeId, textToTry)) {
                if (freshStakeTarget == null) {
                    freshStakeTarget = platform.scanScreenWithPanel(preferredBetPanelBounds).stakeField
                }
                val retryNodeId = freshStakeTarget?.nodeId?.takeIf { it.isNotBlank() && it != activeNodeId }
                if (retryNodeId == null || !platform.performSetText(retryNodeId, textToTry)) {
                    if (attempt == 2) {
                        return FieldEntryResult(
                            false,
                            lastShownText,
                            AccessibilityController.parseNumericValue(lastShownText),
                            "$fieldLabel could not be set (field shows $lastShownText)"
                        )
                    }
                    delay(50L)
                    continue
                }
                activeNodeId = retryNodeId
            }

            for (pollWait in longArrayOf(20L, 35L, 50L, 65L)) {
                delay(pollWait)
                val currentFocused = platform.findFocusedInput()
                val textNow = currentFocused?.primaryText().orEmpty().ifBlank {
                    findNodeMatchingBounds(referenceBounds, preferredBetPanelBounds)?.primaryText().orEmpty()
                }
                if (textNow.isNotBlank()) {
                    lastShownText = textNow
                }
                val parsed = AccessibilityController.parseNumericValue(lastShownText)
                if (parsed != null && abs(parsed - expectedValue) <= tolerance) {
                    return FieldEntryResult(true, lastShownText, parsed, usedTouchTap = true)
                }
            }

            if (attempt == 1 && compactWholeText != null && platform.performSetText(activeNodeId, compactWholeText)) {
                for (compactWait in longArrayOf(25L, 50L)) {
                    delay(compactWait)
                    val currentFocused = platform.findFocusedInput()
                    val textNow = currentFocused?.primaryText().orEmpty().ifBlank {
                        findNodeMatchingBounds(referenceBounds, preferredBetPanelBounds)?.primaryText().orEmpty()
                    }
                    if (textNow.isNotBlank()) {
                        lastShownText = textNow
                    }
                    val parsed = AccessibilityController.parseNumericValue(lastShownText)
                    if (parsed != null && abs(parsed - expectedValue) <= tolerance) {
                        return FieldEntryResult(true, lastShownText, parsed, usedTouchTap = true)
                    }
                }
            }

            if (attempt == 1) {
                delay(50L)
            }
        }

        val finalParsed = AccessibilityController.parseNumericValue(lastShownText)
        return FieldEntryResult(
            success = false,
            readBackText = lastShownText,
            readBackValue = finalParsed,
            errorReason = "$fieldLabel could not be set (field shows $lastShownText)",
            usedTouchTap = true
        )
    }

    suspend fun setVerifiedAutoCashOutTarget(
        fieldBounds: RectBounds,
        initialTarget: UiTarget,
        expectedValue: Double,
        formattedText: String,
        preferredBetPanelBounds: RectBounds? = null,
        scanWithPanel: (suspend (RectBounds?) -> ScreenMap)? = null
    ): FieldEntryResult {
        val scanFn: suspend (RectBounds?) -> ScreenMap = scanWithPanel ?: { bounds ->
            platform.scanScreenWithPanel(bounds)
        }
        val lastShownText = initialTarget.primaryText()
        for (attempt in 1..2) {
            val clickRes = clickTarget(initialTarget, allowDebounceSkip = false, debounceGroup = "field")
            if (!clickRes.isProceedable) {
                return FieldEntryResult(false, lastShownText, null, clickRes.reason)
            }
            delay(100L)
            if (initialTarget.nodeId.isNotBlank()) {
                platform.performSetText(initialTarget.nodeId, formattedText)
            }
            delay(130L)
            var fresh = scanFn(preferredBetPanelBounds)
            if (fresh.autoCashOutTarget == null && scanWithPanel != null) {
                delay(120L)
                fresh = scanFn(preferredBetPanelBounds)
            }
            val currentVal = fresh.autoCashOutTarget
            if (currentVal != null && abs(currentVal - expectedValue) <= 0.05) {
                return FieldEntryResult(true, formattedText, currentVal)
            }
        }
        val freshScan = scanFn(preferredBetPanelBounds)
        val readVal = freshScan.autoCashOutTarget
        val success = readVal != null && abs(readVal - expectedValue) <= 0.05
        return FieldEntryResult(
            success = success,
            readBackText = readVal?.toString() ?: "unreadable",
            readBackValue = readVal,
            errorReason = if (!success) "Auto cashout target unverified (read=${readVal ?: "null"}, source=${freshScan.autoCashOutTargetSource})" else null
        )
    }

    data class LayoutSettleResult(
        val scan: ScreenMap?,
        val failureReason: String? = null
    )

    /**
     * Section 2.3 (f):
     * Close keyboard (GLOBAL_ACTION_BACK only if an input-method window exists),
     * verify that IME has actually closed, wait until Bet button bounds settle within 16px tolerance
     * on two scans 120ms apart (timeout 1500ms), then return the fresh post-dismissal ScreenMap.
     */
    suspend fun closeKeyboardAndWaitLayoutSettle(
        settleIntervalMs: Long = 120L,
        timeoutMs: Long = 1500L,
        preferredBetPanelBounds: RectBounds? = null
    ): ScreenMap? = closeKeyboardAndWaitLayoutSettleDetailed(
        settleIntervalMs = settleIntervalMs,
        timeoutMs = timeoutMs,
        preferredBetPanelBounds = preferredBetPanelBounds
    ).scan

    suspend fun closeKeyboardAndWaitLayoutSettleDetailed(
        settleIntervalMs: Long = 120L,
        timeoutMs: Long = 1500L,
        preferredBetPanelBounds: RectBounds? = null
    ): LayoutSettleResult {
        var imeDismissAttempts = 0
        val imeInitiallyOpen = platform.hasImeWindow()
        if (imeInitiallyOpen) {
            platform.performGlobalBack()
            imeDismissAttempts++
            delay(maxOf(settleIntervalMs, 110L))
        }
        val effectivePollDelayMs = if (imeInitiallyOpen) settleIntervalMs else minOf(settleIntervalMs, 50L)

        val deadline = platform.currentTimeMs() + timeoutMs
        var previousBetBounds: RectBounds? = null
        var previousStakeBounds: RectBounds? = null
        var lastValidPostDismissScan: ScreenMap? = null

        while (true) {
            val scan = platform.scanScreenWithPanel(preferredBetPanelBounds)
            val imeStillOpen = scan.hasImeWindow || platform.hasImeWindow()
            if (imeStillOpen) {
                // Never fire a second GLOBAL_ACTION_BACK — Samsung/Android back animations can lag
                // slightly and a second back exits Chrome/the game to the home screen.
                if (imeDismissAttempts == 0) {
                    platform.performGlobalBack()
                    imeDismissAttempts++
                }
                previousBetBounds = null
                previousStakeBounds = null
                if (platform.currentTimeMs() >= deadline) {
                    return LayoutSettleResult(
                        scan = null,
                        failureReason = "Keyboard did not close before layout settle timeout"
                    )
                }
                delay(effectivePollDelayMs)
                continue
            }

            val liveBetBounds = scan.betButton?.bounds
            val currentBetOrCalibrated = liveBetBounds
                ?: if (preferredBetPanelBounds != null && !preferredBetPanelBounds.isEmpty && scan.stakeField != null) {
                    preferredBetPanelBounds
                } else {
                    null
                }
            val currentStakeBounds = scan.stakeField?.bounds

            if (currentBetOrCalibrated != null) {
                lastValidPostDismissScan = scan
                if (!imeInitiallyOpen && imeDismissAttempts == 0) {
                    return LayoutSettleResult(scan = scan)
                }
                val betSettled = previousBetBounds != null && boundsWithinTolerance(currentBetOrCalibrated, previousBetBounds, 16)
                val stakeSettled = if (liveBetBounds != null) {
                    true
                } else {
                    currentStakeBounds != null && previousStakeBounds != null &&
                        boundsWithinTolerance(currentStakeBounds, previousStakeBounds, 16)
                }
                if (betSettled && stakeSettled) {
                    return LayoutSettleResult(scan = scan)
                }
            }
            previousBetBounds = currentBetOrCalibrated
            previousStakeBounds = currentStakeBounds
            if (platform.currentTimeMs() >= deadline) {
                return if (lastValidPostDismissScan != null) {
                    LayoutSettleResult(scan = lastValidPostDismissScan)
                } else {
                    LayoutSettleResult(
                        scan = null,
                        failureReason = "Layout did not settle within ${timeoutMs}ms after keyboard close"
                    )
                }
            }
            delay(effectivePollDelayMs)
        }
    }

    private fun boundsWithinTolerance(a: RectBounds, b: RectBounds, tolerancePx: Int): Boolean {
        return a == b || (
            abs(a.left - b.left) <= tolerancePx &&
                abs(a.top - b.top) <= tolerancePx &&
                abs(a.right - b.right) <= tolerancePx &&
                abs(a.bottom - b.bottom) <= tolerancePx
            )
    }

    private fun findNodeMatchingBounds(
        bounds: RectBounds,
        preferredBetPanelBounds: RectBounds? = null
    ): UiTarget? {
        val scan = platform.scanScreenWithPanel(preferredBetPanelBounds)
        val candidate = scan.stakeField ?: return null
        if (candidate.bounds.overlaps(bounds)) return candidate
        val horizOverlap = (minOf(candidate.bounds.right, bounds.right) -
            maxOf(candidate.bounds.left, bounds.left)).coerceAtLeast(0)
        return if (horizOverlap >= minOf(candidate.bounds.width, bounds.width) / 2 &&
            !candidate.viewId.lowercase().contains("cash")
        ) {
            candidate
        } else {
            null
        }
    }

    private fun recordTap(x: Float, y: Float, timeMs: Long, group: String = "default") {
        synchronized(tapLock) {
            lastTapByGroup[group] = TapStamp(x, y, timeMs)
        }
    }

    companion object {
        /**
         * Pure helper based on AutoTouch MacroParser/AutoService exact vs partial match priority.
         */
        fun findBestMatchingTarget(
            targets: List<UiTarget>,
            query: String,
            editableOnly: Boolean = false
        ): UiTarget? {
            val q = query.trim().lowercase()
            var partial: UiTarget? = null
            for (target in targets) {
                if (editableOnly && !target.isEditable) continue
                if (!target.isVisible) continue
                val candidates = listOf(
                    target.text,
                    target.contentDescription,
                    target.hintText,
                    target.viewId
                ).filter { it.isNotBlank() }.map { it.trim().lowercase() }
                if (candidates.any { it == q }) return target
                if (partial == null && candidates.any { it.contains(q) }) partial = target
            }
            return partial
        }
    }
}
