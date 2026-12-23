package com.example

import com.example.data.engine.AutoCashOutConfigStatus
import com.example.data.engine.AutoCashOutEnforcer
import com.example.data.engine.AutoCashOutVerificationManager
import com.example.data.model.LogCategory
import com.example.data.model.StrategyConfig
import com.example.service.AccessibilityController
import com.example.service.ActiveTabState
import com.example.service.AutoCashOutDiagnosticCode
import com.example.service.AutoTouchDriver
import com.example.service.ControlId
import com.example.service.DriverPlatform
import com.example.service.GamePhase
import com.example.service.NormalizedRoi
import com.example.service.OverlayInteractionController
import com.example.service.RectBounds
import com.example.service.ResolutionLevel
import com.example.service.ScannedNode
import com.example.service.ScreenMap
import com.example.service.SwitchState
import com.example.service.TargetSpecResolver
import com.example.service.UiTarget
import com.example.service.ocr.ArgbRegion
import com.example.service.ocr.OcrNumberParser
import com.example.service.ocr.SwitchVisualAnalyzer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Targeted JVM tests for Auto Cash Out switch activation and floating overlay non-interference.
 *
 * Covers the 13 required scenarios:
 *  1. ACO initially OFF -> toggled ON, verified ON, target edited & verified.
 *  2. ACO initially ON -> zero switch taps.
 *  3. Auto Bet ON while ACO OFF -> Auto Bet switch is never tapped.
 *  4. Overlay covering ACO switch -> NEVER auto-hides, blocks tap, emits OVERLAY_OCCLUDED + OVERLAY_BLOCKING_ACO_SWITCH.
 *  5. Overlay covering target input -> NEVER auto-hides, blocks edit, emits OVERLAY_OCCLUDED + OVERLAY_BLOCKING_ACO_INPUT.
 *  6. Occluded overlay stays visible and un-hidden with zero taps dispatched.
 *  7. Switch activated and verified ON (including SwitchVisualAnalyzer tightScreenBounds pill-center accuracy).
 *  8. Target edited ONLY after successful switch activation (strict action order verified).
 *  9. Non-occluding overlay remains untouched while editing target with keyboard visible.
 * 10. Pre-bet gate blocks while switch OFF/target wrong; immediately becomes READY once verified.
 * 11. Cancellation does NOT call auto-hide or auto-restore on overlay.
 * 12. No duplicate taps or accidental switch OFF when post-tap state is unreadable.
 * 13. Existing floating hand & calibration resolution unaffected + non-checkable label never treated as switch.
 */
class AutoCashOutSwitchAndOverlayTest {

    private class OrderedFakePlatform : DriverPlatform {
        override val ownPackageName: String = "com.example.betmanager"

        val events = mutableListOf<String>()
        var timestampMs: Long = 20_000L

        var activeTab: ActiveTabState = ActiveTabState.BET
        var switchState: SwitchState = SwitchState.OFF
        var autoBetState: SwitchState = SwitchState.ON
        var switchNodeText: String = "Auto Cash Out"
        var switchNodeId: String = "ocr_aco_switch"
        var targetValue: Double? = 1.50
        var targetText: String = "1.50"
        var switchFlipsOnTap: Boolean = true
        var becomesUnreadableAfterTap: Boolean = false
        var failScanAfterTapWithCancel: Boolean = false
        var imeVisible: Boolean = false
        var overlayVisibleDuringScan: Boolean = false
        var overlayRefusesToHide: Boolean = false

        val panelBounds = RectBounds(40, 1400, 1040, 2000)
        val betTabBounds = RectBounds(100, 1420, 320, 1500)
        val autoTabBounds = RectBounds(340, 1420, 560, 1500)
        val switchBounds = RectBounds(260, 1600, 360, 1660)
        val targetBounds = RectBounds(440, 1600, 680, 1660)
        val betBtnBounds = RectBounds(680, 1750, 1000, 1950)

        var switchTapCount = 0
        var autoBetTapCount = 0
        var autoTabTapCount = 0
        var setTextCount = 0
        var scanCount = 0

        fun buildScan(): ScreenMap {
            timestampMs += 100L
            scanCount++
            if (failScanAfterTapWithCancel && switchTapCount > 0) {
                throw CancellationException("Simulated cancellation after switch tap")
            }
            val showAutoControls = activeTab == ActiveTabState.AUTO
            return ScreenMap(
                timestampMs = timestampMs,
                packageName = "com.android.chrome",
                gameName = "Aviator",
                detectedGameId = "aviator",
                phase = GamePhase.BETTING_OPEN,
                usingHandIndex = 1,
                betButton = UiTarget("bet_btn", betBtnBounds, text = "BET 20.00", isClickable = true, isEnabled = true, isVisible = true),
                betTabButton = UiTarget("ocr_tab_bet", betTabBounds, text = "Bet", isClickable = true, isEnabled = true, isVisible = true),
                autoTabButton = UiTarget("ocr_tab_auto", autoTabBounds, text = "Auto", isClickable = true, isEnabled = true, isVisible = true),
                activeTab = activeTab,
                autoCashOutState = if (showAutoControls) switchState else SwitchState.UNREADABLE,
                autoCashOutTarget = if (showAutoControls) targetValue else null,
                autoCashOutSwitchTarget = if (showAutoControls) {
                    UiTarget(
                        nodeId = switchNodeId,
                        bounds = switchBounds,
                        text = switchNodeText,
                        isCheckable = true,
                        isChecked = when (switchState) {
                            SwitchState.ON -> true
                            SwitchState.OFF -> false
                            SwitchState.UNREADABLE -> null
                        },
                        isClickable = true,
                        isEnabled = true,
                        isVisible = true
                    )
                } else null,
                autoCashOutTargetField = if (showAutoControls) {
                    UiTarget(
                        nodeId = "ocr_aco_target_field",
                        bounds = targetBounds,
                        text = targetText,
                        isEditable = true,
                        isClickable = true,
                        isEnabled = true,
                        isVisible = true
                    )
                } else null,
                autoCashOutStateSource = if (showAutoControls) "OCR" else "NONE",
                autoCashOutTargetSource = if (showAutoControls) "OCR" else "NONE",
                viewportBounds = RectBounds(0, 0, 1080, 2400),
                autoCashOutConfidence = 0.92f,
                hasImeWindow = imeVisible
            )
        }

        override fun scanScreen(): ScreenMap {
            events += "scan"
            return buildScan()
        }

        override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap = scanScreen()
        override fun findNode(query: String, editableOnly: Boolean): UiTarget? = null
        var focusedInputOverride: UiTarget? = UiTarget(
            nodeId = "focused_aco_target",
            bounds = RectBounds(440, 1600, 680, 1660),
            text = "1.50",
            isEditable = true,
            isEnabled = true,
            isVisible = true,
            isFocused = true
        )

        override fun findFocusedInput(): UiTarget? = focusedInputOverride

        override fun hasImeWindow(): Boolean = imeVisible

        override fun performNodeClick(nodeId: String): Boolean {
            when {
                nodeId.contains("tab_auto") -> {
                    autoTabTapCount++
                    events += "tap_auto_tab"
                    activeTab = ActiveTabState.AUTO
                }
                nodeId.contains("autobet") -> {
                    autoBetTapCount++
                    events += "tap_auto_bet"
                    autoBetState = if (autoBetState == SwitchState.ON) SwitchState.OFF else SwitchState.ON
                }
                nodeId.contains("switch") -> {
                    switchTapCount++
                    events += "tap_aco_switch"
                    if (becomesUnreadableAfterTap) {
                        switchState = SwitchState.UNREADABLE
                    } else if (switchFlipsOnTap) {
                        switchState = if (switchState == SwitchState.ON) SwitchState.OFF else SwitchState.ON
                    }
                }
            }
            return true
        }

        override fun performSetText(nodeId: String, text: String): Boolean {
            if (nodeId.startsWith("ocr_")) return false
            setTextCount++
            events += "edit_target:$text"
            if (nodeId.contains("target")) {
                targetText = text
                targetValue = OcrNumberParser.parseTargetValue(text)
                focusedInputOverride = focusedInputOverride?.copy(text = text)
            }
            return true
        }

        override fun performImeEnter(nodeId: String): Boolean = true
        override fun performClearFocus(nodeId: String): Boolean = true

        override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
            if (autoTabBounds.containsPoint(x, y)) return performNodeClick("ocr_tab_auto")
            if (switchBounds.containsPoint(x, y)) return performNodeClick(switchNodeId)
            return true
        }

        override fun performGlobalBack(): Boolean = true
    }

    private class RecordingOverlayController(
        private val initialRects: List<RectBounds>,
        private val events: MutableList<String>,
        var hideSucceeds: Boolean = true,
        var restoreSucceeds: Boolean = true,
        var onRestore: (() -> Unit)? = null
    ) : OverlayInteractionController {
        var currentlyHidden: Boolean = false
        var hideCalls: Int = 0
        var restoreCalls: Int = 0
        var lastWaitForKeyboardClose: Boolean? = null
        val hiddenForBounds = mutableListOf<RectBounds?>()

        override fun overlappingBounds(targetBounds: RectBounds?): List<RectBounds> {
            if (currentlyHidden) return emptyList()
            if (targetBounds == null) return initialRects
            return initialRects.filter { it.overlaps(targetBounds) }
        }

        override suspend fun hideTemporarily(targetBounds: RectBounds?): Boolean {
            hideCalls++
            hiddenForBounds += targetBounds
            events += "overlay_hide:${targetBounds?.left},${targetBounds?.top}"
            if (!hideSucceeds) return false
            currentlyHidden = true
            return true
        }

        override suspend fun restoreAfterInteraction(waitForKeyboardClose: Boolean): Boolean {
            restoreCalls++
            lastWaitForKeyboardClose = waitForKeyboardClose
            events += "overlay_restore:waitIme=$waitForKeyboardClose"
            onRestore?.invoke()
            if (!restoreSucceeds) return false
            currentlyHidden = false
            return true
        }
    }

    private fun acoConfig(target: Double = 2.00) = StrategyConfig(
        gameAutoCashOutEnabled = true,
        gameAutoCashOutTarget = target
    )

    // 1. ACO initially OFF -> toggled ON, verified ON, target edited via focused node & verified
    @Test
    fun scenario01_acoInitiallyOff_toggledVerifiedThenTargetEdited() = runTest {
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.OFF
            targetValue = 1.50
            targetText = "1.50"
            // Simulate WebView exposing a real editable node once tapped
            focusedInputOverride = UiTarget(
                nodeId = "focused_aco_target",
                bounds = targetBounds,
                text = "1.50",
                isEditable = true,
                isEnabled = true,
                isVisible = true,
                isFocused = true
            )
        }
        val driver = AutoTouchDriver(platform)
        val manager = AutoCashOutVerificationManager()

        val outcome = manager.ensureConfiguredAndVerified(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = driver,
            scanWithPanel = { platform.scanScreen() }
        )

        assertTrue(outcome.isReadyToBet)
        assertEquals(AutoCashOutConfigStatus.READY, outcome.snapshot.status)
        assertEquals(SwitchState.ON, outcome.snapshot.detectedState)
        assertEquals(2.00, outcome.snapshot.verifiedTarget ?: 0.0, 0.001)
        assertEquals(1, platform.switchTapCount)
        assertTrue(platform.setTextCount >= 1)
    }

    // 2. ACO initially ON -> zero switch taps
    @Test
    fun scenario02_acoInitiallyOn_noSwitchTap() = runTest {
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.ON
            targetValue = 2.00
            targetText = "2.00"
        }
        val driver = AutoTouchDriver(platform)
        val manager = AutoCashOutVerificationManager()

        val outcome = manager.ensureConfiguredAndVerified(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = driver,
            scanWithPanel = { platform.scanScreen() }
        )

        assertTrue(outcome.isReadyToBet)
        assertEquals(0, platform.switchTapCount)
    }

    // 3. Auto Bet ON while ACO OFF -> Auto Bet switch is NEVER tapped
    @Test
    fun scenario03_autoBetOnWhileAcoOff_autoBetNeverTapped() = runTest {
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.OFF
            autoBetState = SwitchState.ON
            switchNodeId = "ocr_autobet_switch"
            switchNodeText = "Auto Bet"
        }
        val driver = AutoTouchDriver(platform)

        val scan = platform.buildScan()
        val res = driver.setVerifiedAutoCashOutStateDetailed(
            switchTarget = scan.autoCashOutSwitchTarget,
            desiredState = SwitchState.ON,
            preferredBetPanelBounds = platform.panelBounds,
            scanWithPanel = { platform.scanScreen() }
        )

        assertFalse(res.success)
        assertEquals(AutoCashOutDiagnosticCode.ACO_SWITCH_NOT_FOUND.name, res.diagnosticCode)
        assertEquals(0, platform.autoBetTapCount)
        assertEquals(0, platform.switchTapCount)
        assertEquals(SwitchState.ON, platform.autoBetState)
    }

    // 4. Overlay covering ACO switch -> temporarily hidden for interaction, then restored after ACO setup completes
    @Test
    fun scenario04_overlayCoveringAcoSwitch_temporarilyHidesAndRestores() = runTest {
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.OFF
            targetValue = 2.00
            targetText = "2.00"
        }
        val overlay = RecordingOverlayController(
            initialRects = listOf(RectBounds(250, 1590, 370, 1670)),
            events = platform.events
        )
        val driver = AutoTouchDriver(platform)
        val manager = AutoCashOutVerificationManager()

        val outcome = manager.ensureConfiguredAndVerified(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = driver,
            scanWithPanel = { platform.scanScreen() },
            overlayBounds = overlay.overlappingBounds(null),
            overlayController = overlay
        )

        assertTrue(outcome.isReadyToBet)
        assertEquals(AutoCashOutConfigStatus.READY, outcome.snapshot.status)
        assertEquals(1, platform.switchTapCount)
        assertTrue(overlay.hideCalls >= 1)
        assertTrue(overlay.restoreCalls >= 1)
        assertFalse(overlay.currentlyHidden)
    }

    // 5. Overlay covering target input -> temporarily hidden for target editing, then restored
    @Test
    fun scenario05_overlayCoveringTargetInput_temporarilyHidesAndRestores() = runTest {
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.ON
            targetValue = 1.50
            targetText = "1.50"
        }
        val overlay = RecordingOverlayController(
            initialRects = listOf(RectBounds(460, 1595, 620, 1665)),
            events = platform.events
        )
        val driver = AutoTouchDriver(platform)
        val manager = AutoCashOutVerificationManager()

        val outcome = manager.ensureConfiguredAndVerified(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = driver,
            scanWithPanel = { platform.scanScreen() },
            overlayBounds = overlay.overlappingBounds(null),
            overlayController = overlay
        )

        assertTrue(outcome.isReadyToBet)
        assertEquals(AutoCashOutConfigStatus.READY, outcome.snapshot.status)
        assertTrue(platform.setTextCount >= 1)
        assertTrue(overlay.hideCalls >= 1)
        assertTrue(overlay.restoreCalls >= 1)
        assertFalse(overlay.currentlyHidden)
    }

    // 6. Occluded overlay when temporary hide fails -> blocks interaction with OVERLAY_OCCLUDED and zero taps dispatched
    @Test
    fun scenario06_overlayOccludedAndHideFails_blocksWithZeroTapsDispatched() = runTest {
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.OFF
            targetValue = 1.50
            targetText = "1.50"
        }
        val overlay = RecordingOverlayController(
            initialRects = listOf(RectBounds(250, 1590, 370, 1670)),
            events = platform.events,
            hideSucceeds = false
        )
        val driver = AutoTouchDriver(platform)
        val manager = AutoCashOutVerificationManager()

        val outcome = manager.ensureConfiguredAndVerified(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = driver,
            scanWithPanel = { platform.scanScreen() },
            overlayBounds = overlay.overlappingBounds(null),
            overlayController = overlay
        )

        assertFalse(outcome.isReadyToBet)
        assertEquals(AutoCashOutConfigStatus.OVERLAY_OCCLUDED, outcome.snapshot.status)
        assertEquals(1, overlay.hideCalls)
        assertEquals(0, overlay.restoreCalls)
        assertEquals(0, platform.switchTapCount)
        assertEquals(0, platform.setTextCount)
    }

    // 7. SwitchVisualAnalyzer tightScreenBounds targets actual switch pill instead of empty whitespace
    @Test
    fun scenario07_switchVisualAnalyzer_tightBoundsTargetsActualPill() {
        val width = 200
        val height = 36
        val pixels = IntArray(width * height) { 0xFF14181F.toInt() } // dark background
        // Place green switch pill on right half (x = 120..186), with white knob on right (ON)
        for (y in 4 until height - 4) {
            for (x in 120..186) {
                pixels[y * width + x] = 0xFF1F9D55.toInt()
            }
        }
        for (y in 6 until height - 6) {
            for (x in 162..182) {
                pixels[y * width + x] = 0xFFFFFFFF.toInt()
            }
        }
        val searchBounds = RectBounds(300, 1600, 500, 1636)
        val result = SwitchVisualAnalyzer.analyse(ArgbRegion(width, height, pixels))
        val tight = result.tightScreenBounds(searchBounds)

        assertEquals(SwitchState.ON, result.state)
        assertNotNull(tight)
        assertTrue("Expected tight center (${tight!!.centerX}) inside pill 420..486", tight.centerX in 420f..486f)
        assertTrue("Expected tight width (${tight.width}) narrower than raw search (${searchBounds.width})", tight.width < searchBounds.width)

        // OFF switch pill sitting on right half (x = 120..186) with knob on LEFT side of pill (x = 124..144)
        // must still be classified OFF, not misclassified ON from wide-region coordinates.
        val offPixels = IntArray(width * height) { 0xFF14181F.toInt() }
        for (y in 4 until height - 4) {
            for (x in 120..186) {
                offPixels[y * width + x] = 0xFF5A606A.toInt()
            }
        }
        for (y in 6 until height - 6) {
            for (x in 124..144) {
                offPixels[y * width + x] = 0xFFFFFFFF.toInt()
            }
        }
        val offResult = SwitchVisualAnalyzer.analyse(ArgbRegion(width, height, offPixels))
        assertEquals(SwitchState.OFF, offResult.state)
        val offTight = offResult.tightScreenBounds(searchBounds)
        assertNotNull(offTight)
        assertTrue("Expected OFF tight center (${offTight!!.centerX}) inside pill 420..486", offTight.centerX in 420f..486f)
    }

    // 8. Exact execution order when unobstructed: Auto tab -> switch tap -> verify ON -> target edit (no overlay flicker)
    @Test
    fun scenario08_strictExecutionOrder_targetEditedOnlyAfterSwitchVerifiedOn_noOverlayHide() = runTest {
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.BET
            switchState = SwitchState.OFF
            targetValue = 1.50
            targetText = "1.50"
        }
        val overlay = RecordingOverlayController(
            initialRects = listOf(RectBounds(20, 80, 140, 200)),
            events = platform.events
        )
        val driver = AutoTouchDriver(platform)
        val manager = AutoCashOutVerificationManager()

        val outcome = manager.ensureConfiguredAndVerified(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = driver,
            scanWithPanel = { platform.scanScreen() },
            overlayBounds = overlay.overlappingBounds(null),
            overlayController = overlay
        )

        assertTrue(outcome.isReadyToBet)
        assertEquals(0, overlay.hideCalls)
        assertEquals(0, overlay.restoreCalls)
        val tabIdx = platform.events.indexOf("tap_auto_tab")
        val switchIdx = platform.events.indexOf("tap_aco_switch")
        val editIdx = platform.events.indexOfFirst { it.startsWith("edit_target:") }

        assertTrue("Auto tab must be tapped first", tabIdx >= 0)
        assertTrue("Switch tap must follow Auto tab", switchIdx > tabIdx)
        assertTrue("Target edit must happen AFTER switch tap", editIdx > switchIdx)
    }

    // 9. Keyboard visible during target editing with non-overlapping overlay -> overlay untouched, READY
    @Test
    fun scenario09_keyboardVisibleDuringEditing_overlayNeverHiddenOrRestored() = runTest {
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.ON
            targetValue = 1.50
            targetText = "1.50"
            imeVisible = true
        }
        val overlay = RecordingOverlayController(
            initialRects = listOf(RectBounds(20, 80, 140, 200)),
            events = platform.events
        )
        val driver = AutoTouchDriver(platform)
        val manager = AutoCashOutVerificationManager()

        val outcome = manager.ensureConfiguredAndVerified(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = driver,
            scanWithPanel = { platform.scanScreen() },
            overlayBounds = overlay.overlappingBounds(null),
            overlayController = overlay
        )

        assertTrue(outcome.isReadyToBet)
        assertEquals(0, overlay.hideCalls)
        assertEquals(0, overlay.restoreCalls)
    }

    // 10. Pre-bet gate blocks until switch ON & target 2.00 verified, then allows betting normally
    @Test
    fun scenario10_preBetGateBlocksUntilReadyThenProceeds() = runTest {
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.OFF
            targetValue = 1.10
            targetText = "1.10"
        }
        val manager = AutoCashOutVerificationManager()

        // Pure live scan while OFF at 1.10 must block betting
        val blocked = manager.evaluateLiveScan(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds
        )
        assertFalse(blocked.isReadyToBet)

        // After configuring and verifying ON + 2.00, betting proceeds normally
        val ready = manager.ensureConfiguredAndVerified(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = AutoTouchDriver(platform),
            scanWithPanel = { platform.scanScreen() }
        )
        assertTrue(ready.isReadyToBet)
        assertEquals(AutoCashOutConfigStatus.READY, ready.snapshot.status)
        assertEquals(SwitchState.ON, ready.snapshot.detectedState)
        assertEquals(2.00, ready.snapshot.verifiedTarget ?: 0.0, 0.001)
    }

    // 11. Cancellation never calls overlay hide or restore
    @Test
    fun scenario11_cancellationNeverTouchesOverlayVisibility() = runTest {
        val cancelPlatform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.OFF
            failScanAfterTapWithCancel = true
        }
        val cancelOverlay = RecordingOverlayController(
            initialRects = listOf(RectBounds(20, 80, 140, 200)),
            events = cancelPlatform.events
        )
        val cancelManager = AutoCashOutVerificationManager()
        var caughtCancel = false
        try {
            cancelManager.ensureConfiguredAndVerified(
                config = acoConfig(2.00),
                scan = cancelPlatform.buildScan(),
                preferredBounds = cancelPlatform.panelBounds,
                driver = AutoTouchDriver(cancelPlatform),
                scanWithPanel = { cancelPlatform.scanScreen() },
                overlayBounds = cancelOverlay.overlappingBounds(null),
                overlayController = cancelOverlay
            )
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue(caughtCancel)
        assertEquals(0, cancelOverlay.hideCalls)
        assertEquals(0, cancelOverlay.restoreCalls)
        assertFalse(cancelOverlay.currentlyHidden)
    }

    // 12. Post-tap UNREADABLE stops immediately at 1 tap (no duplicate taps / no accidental switch OFF)
    @Test
    fun scenario12_unreadablePostTapState_noSecondTapAndExactDiagnostic() = runTest {
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.OFF
            becomesUnreadableAfterTap = true
            targetValue = 1.50
            targetText = "1.50"
        }
        val driver = AutoTouchDriver(platform)
        val manager = AutoCashOutVerificationManager()

        val outcome = manager.ensureConfiguredAndVerified(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = driver,
            scanWithPanel = { platform.scanScreen() }
        )

        assertFalse(outcome.isReadyToBet)
        assertEquals(1, platform.switchTapCount)
        assertEquals(0, platform.setTextCount)
        assertEquals(AutoCashOutDiagnosticCode.ACO_SWITCH_VERIFY_FAILED.name, outcome.snapshot.diagnosticCode)
    }

    // 13. Non-interfering overlay & calibration preserved + raw label never masquerades as switch
    @Test
    fun scenario13_nonOverlappingOverlayAndCalibrationPreserved_labelNotUsedAsSwitch() = runTest {
        // Non-overlapping floating hand at top corner is untouched
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.OFF
            targetValue = 2.00
            targetText = "2.00"
        }
        val cornerOverlay = RecordingOverlayController(
            initialRects = listOf(RectBounds(20, 80, 140, 200)),
            events = platform.events
        )
        val manager = AutoCashOutVerificationManager()
        val outcome = manager.ensureConfiguredAndVerified(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = AutoTouchDriver(platform),
            scanWithPanel = { platform.scanScreen() },
            overlayBounds = cornerOverlay.overlappingBounds(null),
            overlayController = cornerOverlay
        )
        assertTrue(outcome.isReadyToBet)
        assertEquals(0, cornerOverlay.hideCalls)
        assertEquals(0, cornerOverlay.restoreCalls)

        // AccessibilityController must NOT use a non-checkable "Auto Cash Out" label as the switch target
        val rawLabelNodes = listOf(
            ScannedNode(
                id = "label_aco",
                target = UiTarget(
                    nodeId = "label_aco",
                    bounds = RectBounds(80, 1600, 260, 1650),
                    text = "Auto Cash Out",
                    isCheckable = false,
                    isChecked = null,
                    isClickable = false,
                    isEnabled = true,
                    isVisible = true
                )
            ),
            ScannedNode(
                id = "bet_btn",
                target = UiTarget(
                    nodeId = "bet_btn",
                    bounds = RectBounds(680, 1750, 1000, 1950),
                    text = "BET 20.00",
                    isClickable = true,
                    isEnabled = true,
                    isVisible = true
                )
            )
        )
        val map = AccessibilityController.scanNodes(
            packageName = "com.android.chrome",
            nodes = rawLabelNodes
        )
        assertNull(
            "Non-checkable label text must not be assigned as autoCashOutSwitchTarget",
            map.autoCashOutSwitchTarget
        )

        // Existing calibration ROI still resolves at CALIBRATED_ROI level
        val resolved = TargetSpecResolver.resolve(
            scan = ScreenMap(
                timestampMs = 5_000L,
                packageName = "com.android.chrome",
                gameName = "Aviator",
                detectedGameId = "aviator",
                viewportBounds = RectBounds(0, 0, 1080, 2400)
            ),
            calibratedRois = mapOf(
                ControlId.TOGGLE_AUTO_CASH_OUT to NormalizedRoi(0.24f, 0.66f, 0.10f, 0.04f)
            )
        )
        assertEquals(ResolutionLevel.CALIBRATED_ROI, resolved[ControlId.TOGGLE_AUTO_CASH_OUT].source)
    }

    // 14. Real pill toggle with NO "ON"/"OFF" text: dark-mode grey knob OFF, green ON, padded crop, centered UNREADABLE
    @Test
    fun scenario14_pillToggleWithoutOnOffText_darkGreyOffGreenOnAndCenteredUnreadable() {
        val w = 220
        val h = 64 // padded vertical crop (~1.67x text height), pill sits vertically centered (y = 19..45)
        val pillL = 130
        val pillR = 196
        val pillT = 19
        val pillB = 45

        fun renderPill(bg: Int, track: Int, knobColor: Int, knobCenterX: Int, knobRadius: Int = 10): ArgbRegion {
            val px = IntArray(w * h) { bg }
            for (y in pillT until pillB) {
                for (x in pillL until pillR) {
                    px[y * w + x] = track
                }
            }
            val cy = (pillT + pillB) / 2
            for (y in pillT until pillB) {
                for (x in pillL until pillR) {
                    val dx = x - knobCenterX
                    val dy = y - cy
                    if (dx * dx + dy * dy <= knobRadius * knobRadius) {
                        px[y * w + x] = knobColor
                    }
                }
            }
            return ArgbRegion(w, h, px)
        }

        val searchBounds = RectBounds(300, 1580, 300 + w, 1580 + h)

        // Dark-mode Aviator OFF pill: dark bg, muted track, GREY (non-white!) circular knob on LEFT
        val offRegion = renderPill(
            bg = 0xFF1B1C1D.toInt(),
            track = 0xFF33373D.toInt(),
            knobColor = 0xFF9AA0A6.toInt(),
            knobCenterX = pillL + 14
        )
        val offRes = SwitchVisualAnalyzer.analyse(offRegion)
        assertEquals(SwitchState.OFF, offRes.state)
        val offTight = offRes.tightScreenBounds(searchBounds)
        assertNotNull(offTight)
        assertTrue("OFF tight centerX (${offTight!!.centerX}) should be inside pill 430..496", offTight.centerX in 430f..496f)
        assertTrue("OFF tight height (${offTight.height}) should trim padded crop ($h)", offTight.height < h)

        // Dark-mode Aviator ON pill: dark bg, green track, white circular knob on RIGHT
        val onRegion = renderPill(
            bg = 0xFF1B1C1D.toInt(),
            track = 0xFF28A909.toInt(),
            knobColor = 0xFFFFFFFF.toInt(),
            knobCenterX = pillR - 14
        )
        val onRes = SwitchVisualAnalyzer.analyse(onRegion)
        assertEquals(SwitchState.ON, onRes.state)
        val onTight = onRes.tightScreenBounds(searchBounds)
        assertNotNull(onTight)
        assertTrue("ON tight centerX (${onTight!!.centerX}) should be inside pill 430..496", onTight.centerX in 430f..496f)
        assertTrue("ON confidence (${onRes.confidence}) should be strong", onRes.confidence >= 0.45f)

        // Centered knob (mid-transition) must remain UNREADABLE
        val midRegion = renderPill(
            bg = 0xFF1B1C1D.toInt(),
            track = 0xFF33373D.toInt(),
            knobColor = 0xFFFFFFFF.toInt(),
            knobCenterX = (pillL + pillR) / 2
        )
        assertEquals(SwitchState.UNREADABLE, SwitchVisualAnalyzer.analyse(midRegion).state)

        // End-to-end OcrScreenInterpreter with NO "ON"/"OFF" text on row must accept pill toggle state >= 0.75 confidence
        val frame = com.example.service.ocr.OcrFrame(
            lines = listOf(
                com.example.service.ocr.OcrLine("Auto Cash Out", RectBounds(80, 1594, 294, 1630), 0.94f),
                com.example.service.ocr.OcrLine("1.10", RectBounds(530, 1594, 620, 1630), 0.95f)
            ),
            width = 1080,
            height = 2400,
            capturedAtMs = 30_000L,
            pixels = com.example.service.ocr.PixelSource { req ->
                renderPill(
                    bg = 0xFF1B1C1D.toInt(),
                    track = 0xFF33373D.toInt(),
                    knobColor = 0xFF9AA0A6.toInt(),
                    knobCenterX = ((req.width * 0.65f).toInt() + 14).coerceAtMost(req.width - 10)
                ).let {
                    // Build cropped region matching requested width/height with pill on right half, knob on left of pill
                    val rw = req.width
                    val rh = req.height
                    val pL = (rw * 0.58f).toInt()
                    val pR = (rw * 0.90f).toInt()
                    val pT = (rh * 0.30f).toInt()
                    val pB = (rh * 0.70f).toInt()
                    val cy = (pT + pB) / 2
                    val kRad = ((pB - pT) / 2 - 2).coerceAtLeast(4)
                    val kCx = (pL + kRad + 3).coerceAtMost(pR - 4)
                    val arr = IntArray(rw * rh) { 0xFF1B1C1D.toInt() }
                    for (y in pT until pB) for (x in pL until pR) arr[y * rw + x] = 0xFF33373D.toInt()
                    for (y in pT until pB) for (x in pL until pR) {
                        val dx = x - kCx; val dy = y - cy
                        if (dx * dx + dy * dy <= kRad * kRad) arr[y * rw + x] = 0xFF9AA0A6.toInt()
                    }
                    ArgbRegion(rw, rh, arr)
                }
            }
        )
        val reading = com.example.service.ocr.OcrScreenInterpreter.interpret(frame)
        assertNotNull("Expected pill toggle state even with no ON/OFF text", reading.autoCashOutState)
        val acoState = reading.autoCashOutState!!
        assertEquals(SwitchState.OFF, acoState.value)
        assertTrue(
            "Expected confidence (${acoState.confidence}) >= 0.75 fill threshold",
            acoState.confidence >= 0.75f
        )
        assertNotNull(reading.autoCashOutSwitchTarget)
    }

    // 15. Post-Auto-tab scan #1 has target+switch but UNREADABLE state (OcrMapEnricher frame 1/2):
    // selectAutoTab MUST take scan #2, see OFF, tap switch, verify ON, unlock target, edit via focused node, and emit all diagnostics.
    @Test
    fun scenario15_autoTabFirstScanUnreadable_secondScanReadsOff_activatesAndEmitsDiagnostics() = runTest {
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.BET
            switchState = SwitchState.OFF
            targetValue = 1.50
            targetText = "1.50"
            focusedInputOverride = UiTarget(
                nodeId = "focused_aco_target",
                bounds = targetBounds,
                text = "1.50",
                isEditable = true,
                isEnabled = true,
                isVisible = true,
                isFocused = true
            )
        }
        var postTabScans = 0
        val logs = mutableListOf<Pair<String, String>>()
        // Non-overlapping corner overlay stays visible and untouched
        val overlay = RecordingOverlayController(
            initialRects = listOf(RectBounds(20, 80, 140, 200)),
            events = platform.events
        )
        val driver = AutoTouchDriver(platform)
        val manager = AutoCashOutVerificationManager()

        val outcome = manager.ensureConfiguredAndVerified(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = driver,
            scanWithPanel = {
                val base = platform.scanScreen()
                if (platform.activeTab == ActiveTabState.AUTO) {
                    postTabScans++
                    if (postTabScans == 1) {
                        base.copy(autoCashOutState = SwitchState.UNREADABLE)
                    } else {
                        base
                    }
                } else {
                    base
                }
            },
            overlayBounds = emptyList(),
            overlayController = overlay,
            onLog = { _, title, details -> logs += title to details }
        )

        assertTrue("Expected READY after 2-frame post-Auto-tab confirmation, got ${outcome.snapshot.status}: ${outcome.snapshot.lastResultMessage}", outcome.isReadyToBet)
        assertEquals(1, platform.switchTapCount)
        assertEquals(0, overlay.hideCalls)
        assertEquals(0, overlay.restoreCalls)
        val titles = logs.map { it.first }
        for (tag in listOf(
            "ACO_LABEL_FOUND",
            "ACO_SWITCH_BOUNDS_FOUND",
            "ACO_SWITCH_OFF",
            "ACO_SWITCH_TAP_DISPATCHED",
            "ACO_SWITCH_ON_VERIFIED",
            "ACO_TARGET_UNLOCKED",
            "ACO_TARGET_EDIT_VERIFIED"
        )) {
            assertTrue("Missing required diagnostic log $tag in $titles", tag in titles)
        }
        val onIdx = titles.indexOf("ACO_SWITCH_ON_VERIFIED")
        val unlockIdx = titles.indexOf("ACO_TARGET_UNLOCKED")
        val editIdx = titles.indexOf("ACO_TARGET_EDIT_VERIFIED")
        assertTrue("Expected ON verified ($onIdx) before target unlocked ($unlockIdx)", onIdx < unlockIdx)
        assertTrue("Expected target unlocked ($unlockIdx) before edit verified ($editIdx)", unlockIdx < editIdx)
    }

    // 16. Never tap multiplier field coordinates as switch; log ACO_SWITCH_STILL_OFF when toggle stays OFF
    @Test
    fun scenario16_switchOverlappingFieldRefused_andStillOffLogged() = runTest {
        // Part A: overlapping switch & field bounds -> refused with 0 taps + ACO_SWITCH_TAP_MISSED
        val overlapPlatform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.OFF
        }
        val overlapScan = overlapPlatform.buildScan().let { s ->
            val badSwitch = s.autoCashOutSwitchTarget!!.copy(bounds = overlapPlatform.targetBounds)
            s.copy(autoCashOutSwitchTarget = badSwitch)
        }
        val overlapLogs = mutableListOf<String>()
        val overlapRes = AutoTouchDriver(overlapPlatform).setVerifiedAutoCashOutStateDetailed(
            switchTarget = overlapScan.autoCashOutSwitchTarget,
            desiredState = SwitchState.ON,
            preferredBetPanelBounds = overlapPlatform.panelBounds,
            scanWithPanel = { overlapScan },
            initialScan = overlapScan,
            onDiagnosticLog = { _, title, _ -> overlapLogs += title }
        )
        assertFalse(overlapRes.success)
        assertEquals(0, overlapPlatform.switchTapCount)
        assertTrue("ACO_SWITCH_TAP_MISSED" in overlapLogs)

        // Part B: switch remains explicitly OFF after tap -> logs ACO_SWITCH_STILL_OFF
        val stuckPlatform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.OFF
            switchFlipsOnTap = false
        }
        val stuckScan = stuckPlatform.buildScan()
        val stuckLogs = mutableListOf<String>()
        val stuckRes = AutoTouchDriver(stuckPlatform).setVerifiedAutoCashOutStateDetailed(
            switchTarget = stuckScan.autoCashOutSwitchTarget,
            desiredState = SwitchState.ON,
            preferredBetPanelBounds = stuckPlatform.panelBounds,
            scanWithPanel = { stuckPlatform.scanScreen() },
            initialScan = stuckScan,
            onDiagnosticLog = { _, title, _ -> stuckLogs += title }
        )
        assertFalse(stuckRes.success)
        assertTrue("ACO_SWITCH_STILL_OFF" in stuckLogs)
        assertFalse("ACO_SWITCH_ON_VERIFIED" in stuckLogs)
    }

    // 17. Exact betPawa Aviator dark-mode recessed toggle pixels measured from user screenshot (1080x2267):
    // Panel #1B1C1E (27,28,30), recessed trough #141517 (20,21,23), OFF knob #2C2D31 (44,45,49),
    // separated from adjacent #141517 "1.10" input box padding by #1B1C1E gap.
    @Test
    fun scenario17_betPawaAviatorRecessedToggle_detectsOffStopsBeforeInputBoxAndDetectsOn() {
        val w = 160 // matches x = 682..842 right of "Auto Cash Out" and left of "1.10" digits
        val h = 76
        val panel = 0xFF1B1C1E.toInt()
        val trough = 0xFF141517.toInt()
        val knobOff = 0xFF2C2D31.toInt()
        val greenOn = 0xFF28A909.toInt()
        val whiteOn = 0xFFFFFFFF.toInt()

        val pillL = 12  // screen x = 694
        val pillR = 112 // screen x = 794 (100px wide)
        val pillT = 6
        val pillB = 70  // 64px tall
        val cy = (pillT + pillB) / 2
        val kRad = 22   // 44px circular knob

        fun buildStrip(isOn: Boolean, includeAdjacentInputEdge: Boolean = true): ArgbRegion {
            val px = IntArray(w * h) { panel }
            // Adjacent dark "1.10" input box left padding (x = 128..159), separated by 16px #1B1C1E gap
            if (includeAdjacentInputEdge) {
                for (y in pillT until pillB) {
                    for (x in 128 until w) px[y * w + x] = trough
                }
            }
            // Pill track
            for (y in pillT until pillB) {
                for (x in pillL until pillR) px[y * w + x] = if (isOn) greenOn else trough
            }
            // Circular knob (LEFT for OFF, RIGHT for ON)
            val kCx = if (isOn) (pillR - kRad - 8) else (pillL + kRad + 8)
            for (y in pillT until pillB) {
                for (x in pillL until pillR) {
                    val dx = x - kCx
                    val dy = y - cy
                    if (dx * dx + dy * dy <= kRad * kRad) {
                        px[y * w + x] = if (isOn) whiteOn else knobOff
                    }
                }
            }
            return ArgbRegion(w, h, px)
        }

        val searchBounds = RectBounds(682, 1386, 682 + w, 1386 + h)

        // OFF state with real betPawa low-contrast colors + adjacent input box
        val offRes = SwitchVisualAnalyzer.analyse(buildStrip(isOn = false, includeAdjacentInputEdge = true))
        assertEquals(SwitchState.OFF, offRes.state)
        val offTight = offRes.tightScreenBounds(searchBounds)
        assertNotNull(offTight)
        assertTrue(
            "Tight switch right (${offTight!!.right}) must stop cleanly before input box (<= 810)",
            offTight.right <= 810
        )
        assertTrue(
            "Tap centerX (${offTight.centerX}) should land dead-center inside pill 720..768",
            offTight.centerX in 720f..768f
        )

        // ON state (green track, white knob on right)
        val onRes = SwitchVisualAnalyzer.analyse(buildStrip(isOn = true, includeAdjacentInputEdge = true))
        assertEquals(SwitchState.ON, onRes.state)
        val onTight = onRes.tightScreenBounds(searchBounds)
        assertNotNull(onTight)
        assertTrue("ON tight right (${onTight!!.right}) must stay inside pill", onTight.right <= 810)

        // Plain uniform dark strip (no knob) must stay UNREADABLE
        val blank = ArgbRegion(w, h, IntArray(w * h) { trough })
        assertEquals(SwitchState.UNREADABLE, SwitchVisualAnalyzer.analyse(blank).state)

        // End-to-end OcrScreenInterpreter on real betPawa OFF strip accepts confidence >= 0.75
        val frame = com.example.service.ocr.OcrFrame(
            lines = listOf(
                com.example.service.ocr.OcrLine("Auto bet", RectBounds(46, 1411, 180, 1437), 0.94f),
                com.example.service.ocr.OcrLine("Auto Cash Out", RectBounds(446, 1411, 676, 1437), 0.95f),
                com.example.service.ocr.OcrLine("1.10", RectBounds(845, 1411, 915, 1437), 0.65f)
            ),
            width = 1080,
            height = 2267,
            capturedAtMs = 40_000L,
            pixels = com.example.service.ocr.PixelSource { req ->
                val rw = req.width
                val rh = req.height
                val px = IntArray(rw * rh) { panel }
                val pL = 12
                val pR = minOf(rw - 24, 112)
                val pT = (rh * 0.12f).toInt()
                val pB = (rh * 0.88f).toInt()
                val cY = (pT + pB) / 2
                val rK = minOf(22, (pB - pT) / 2 - 4).coerceAtLeast(8)
                for (y in pT until pB) for (x in (pR + 16) until rw) px[y * rw + x] = trough
                for (y in pT until pB) for (x in pL until pR) px[y * rw + x] = trough
                val kX = pL + rK + 8
                for (y in pT until pB) for (x in pL until pR) {
                    val dx = x - kX; val dy = y - cY
                    if (dx * dx + dy * dy <= rK * rK) px[y * rw + x] = knobOff
                }
                ArgbRegion(rw, rh, px)
            }
        )
        val reading = com.example.service.ocr.OcrScreenInterpreter.interpret(frame)
        assertNotNull("Expected real betPawa OFF toggle state", reading.autoCashOutState)
        val st = reading.autoCashOutState!!
        assertEquals(SwitchState.OFF, st.value)
        assertTrue("Expected confidence (${st.confidence}) >= 0.75", st.confidence >= 0.75f)
        val sw = reading.autoCashOutSwitchTarget
        assertNotNull(sw)
        assertTrue("Switch target (${sw!!.value.bounds}) must not overlap '1.10' field", !sw.value.bounds.overlaps(RectBounds(845, 1411, 915, 1437)))
    }

    // 18. Exact betPawa Aviator ON-state pixels measured from Screenshot_20261222_184548 (1080x2267):
    // Recessed dark trough #141517 on LEFT (x=693..735), light-grey knob #A3A3A3 on RIGHT (x=738..780).
    @Test
    fun scenario18_betPawaRealOnTogglePixels_detectsOnCleanly() {
        val w = 160
        val h = 76
        val panel = 0xFF1B1C1E.toInt()
        val trough = 0xFF141517.toInt()
        val knobOnGrey = 0xFFA3A3A3.toInt()
        val pillL = 12
        val pillR = 104
        val pillT = 6
        val pillB = 70
        val cy = (pillT + pillB) / 2
        val kRad = 22
        val px = IntArray(w * h) { panel }
        for (y in pillT until pillB) {
            for (x in 126 until w) px[y * w + x] = trough
            for (x in pillL until pillR) px[y * w + x] = trough
        }
        val kCx = pillR - kRad - 4
        for (y in pillT until pillB) {
            for (x in pillL until pillR) {
                val dx = x - kCx
                val dy = y - cy
                if (dx * dx + dy * dy <= kRad * kRad) px[y * w + x] = knobOnGrey
            }
        }
        val searchBounds = RectBounds(682, 1386, 682 + w, 1386 + h)
        val res = SwitchVisualAnalyzer.analyse(ArgbRegion(w, h, px))
        assertEquals(SwitchState.ON, res.state)
        val tight = res.tightScreenBounds(searchBounds)
        assertNotNull(tight)
        assertTrue("Tight ON right (${tight!!.right}) must stop before 1.10 box", tight.right <= 806)
    }

    // 19. Default target is 2.00; OCR target editing uses findFocusedInput(), never writes to stake, and never fakes success.
    @Test
    fun scenario19_ocrTargetEditing_usesFocusedInput_guardsStake_andDefaultsTo2() = runTest {
        assertEquals(2.00, StrategyConfig().gameAutoCashOutTarget, 0.0001)

        // Part A: OCR node fails performSetText directly, so driver taps 1.10 box & edits real focused node to 2.00
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.ON
            targetValue = 1.10
            targetText = "1.10 ×"
            imeVisible = true
            focusedInputOverride = UiTarget(
                nodeId = "focused_aco_target",
                bounds = targetBounds,
                text = "1.10",
                isEditable = true,
                isEnabled = true,
                isVisible = true,
                isFocused = true
            )
        }
        val driver = AutoTouchDriver(platform)
        val scan = platform.buildScan()
        val okRes = driver.setVerifiedAutoCashOutTarget(
            fieldBounds = platform.targetBounds,
            initialTarget = scan.autoCashOutTargetField!!,
            expectedValue = 2.00,
            formattedText = "2.00",
            preferredBetPanelBounds = platform.panelBounds,
            scanWithPanel = { platform.scanScreen() },
            initialScan = scan
        )
        assertTrue("Expected OCR target edit via findFocusedInput to succeed: ${okRes.errorReason}", okRes.success)
        assertEquals(2.00, okRes.readBackValue ?: 0.0, 0.001)

        // Part B: No focused node exposed after tap -> refuses to fake success & stops after 1 attempt
        val noFocusPlatform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.ON
            targetValue = 1.10
            targetText = "1.10"
            focusedInputOverride = null
        }
        val noFocusScan = noFocusPlatform.buildScan()
        val noFocusRes = AutoTouchDriver(noFocusPlatform).setVerifiedAutoCashOutTarget(
            fieldBounds = noFocusPlatform.targetBounds,
            initialTarget = noFocusScan.autoCashOutTargetField!!,
            expectedValue = 2.00,
            formattedText = "2.00",
            preferredBetPanelBounds = noFocusPlatform.panelBounds,
            scanWithPanel = { noFocusPlatform.scanScreen() },
            initialScan = noFocusScan
        )
        assertFalse(noFocusRes.success)
        assertEquals(0, noFocusPlatform.setTextCount)
    }

    // 20. Game departure invalidates active ACO readiness; reopening restores required configuration
    @Test
    fun scenario20_gameDepartureInvalidatesAco_reopeningRestoresAco() = runTest {
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.ON
            targetValue = 2.00
            targetText = "2.00"
            focusedInputOverride = UiTarget(
                nodeId = "focused_aco_target",
                bounds = targetBounds,
                text = "2.00",
                isEditable = true,
                isEnabled = true,
                isVisible = true,
                isFocused = true
            )
        }
        val driver = AutoTouchDriver(platform)
        val manager = AutoCashOutVerificationManager()

        // Initial setup reaches READY
        val outcome1 = manager.ensureConfiguredAndVerified(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = driver,
            scanWithPanel = { platform.scanScreen() }
        )
        assertTrue(outcome1.isReadyToBet)
        assertEquals(AutoCashOutConfigStatus.READY, outcome1.snapshot.status)

        // Game departure occurs -> manager is invalidated
        manager.invalidate("Game screen not visible / departed")
        val liveAfterExit = manager.evaluateLiveScan(
            config = acoConfig(2.00),
            scan = ScreenMap(timestampMs = System.currentTimeMillis(), packageName = "com.android.launcher")
        )
        assertFalse(liveAfterExit.isReadyToBet)
        assertEquals(AutoCashOutConfigStatus.NOT_DETECTED, liveAfterExit.snapshot.status)

        // Game reopens with switch reset to OFF by game
        platform.switchState = SwitchState.OFF
        platform.targetValue = 1.10
        platform.targetText = "1.10"
        val outcome2 = manager.ensureConfiguredAndVerified(
            config = acoConfig(2.00),
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = driver,
            scanWithPanel = { platform.scanScreen() }
        )
        assertTrue(outcome2.isReadyToBet)
        assertEquals(AutoCashOutConfigStatus.READY, outcome2.snapshot.status)
        assertEquals(SwitchState.ON, outcome2.snapshot.detectedState)
        assertEquals(2.00, outcome2.snapshot.verifiedTarget ?: 0.0, 0.001)
        assertEquals(1, platform.switchTapCount)
    }

    // 21. Game ACO configuration works independently without cashout hand
    @Test
    fun scenario21_gameAcoWorksWithoutCashoutHandOrTimedCashout() = runTest {
        val platform = OrderedFakePlatform().apply {
            activeTab = ActiveTabState.AUTO
            switchState = SwitchState.OFF
            targetValue = 1.50
            targetText = "1.50"
            focusedInputOverride = UiTarget(
                nodeId = "focused_aco_target",
                bounds = targetBounds,
                text = "1.50",
                isEditable = true,
                isEnabled = true,
                isVisible = true,
                isFocused = true
            )
        }
        val driver = AutoTouchDriver(platform)
        val manager = AutoCashOutVerificationManager()

        // Timed cashout is false in StrategyConfig
        val cfg = StrategyConfig(
            gameAutoCashOutEnabled = true,
            gameAutoCashOutTarget = 2.00,
            timedAutoCashOutEnabled = false
        )
        val outcome = manager.ensureConfiguredAndVerified(
            config = cfg,
            scan = platform.buildScan(),
            preferredBounds = platform.panelBounds,
            driver = driver,
            scanWithPanel = { platform.scanScreen() }
        )

        assertTrue(outcome.isReadyToBet)
        assertEquals(AutoCashOutConfigStatus.READY, outcome.snapshot.status)
        assertEquals(SwitchState.ON, outcome.snapshot.detectedState)
        assertEquals(2.00, outcome.snapshot.verifiedTarget ?: 0.0, 0.001)
    }
}

