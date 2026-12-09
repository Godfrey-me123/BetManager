package com.example

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.engine.AutomationEngine
import com.example.data.engine.GameSessionRecoveryManager
import com.example.data.local.BetManagerDatabase
import com.example.data.local.BetManagerRepository
import com.example.data.model.AfterLossMode
import com.example.data.model.BettingMode
import com.example.data.model.GameRecoveryState
import com.example.data.model.GameSessionSnapshot
import com.example.data.model.StrategyConfig
import com.example.data.model.StrategyRule
import com.example.data.model.StrategyRuleType
import com.example.service.AccessibilityController
import com.example.service.AutoTouchDriver
import com.example.service.DriverPlatform
import com.example.service.GamePhase
import com.example.service.PlatformScreenType
import com.example.service.RectBounds
import com.example.service.ScanScheduler
import com.example.service.ScannedNode
import com.example.service.ScreenEarnerAccessibilityService
import com.example.service.ScreenMap
import com.example.service.SwitchState
import com.example.service.TouchActionType
import com.example.service.TouchAuditDecision
import com.example.service.TouchAuditEvent
import com.example.service.UiTarget
import com.example.service.ocr.OcrFrame
import com.example.service.ocr.OcrLine
import com.example.service.ocr.OcrMapEnricher
import com.example.service.ocr.OcrPlatformProfile
import com.example.service.ocr.OcrScreenInterpreter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BetManagerReliabilityFixesTest {

    private class FakePlatform(
        var clockMs: () -> Long = { 1_000_000L }
    ) : DriverPlatform {
        override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
        override val preferRealTouchGesture: Boolean = true

        var screen: ScreenMap = ScreenMap(
            timestampMs = 1_000_000L,
            packageName = "com.android.chrome",
            phase = GamePhase.BETTING_OPEN
        )
        var screenProvider: (() -> ScreenMap)? = null
        var focusedTarget: UiTarget? = null
        var imeOpen: Boolean = false
        var currentStakeText: String? = null
        var confirmBetOnTap: Boolean = true
        var betTapShouldShowCancel: Boolean = true
        var urlLaunchEnabled: Boolean = true

        val gestureTaps = mutableListOf<Pair<Float, Float>>()
        val clickedNodes = mutableListOf<String>()
        val setTextHistory = mutableListOf<String>()
        val openedUrls = mutableListOf<Pair<String, String>>()
        var globalBackCalls: Int = 0
        var launchAppCalls: Int = 0

        override fun currentTimeMs(): Long = clockMs()

        override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)

        override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
            val base = screenProvider?.invoke() ?: screen.copy(timestampMs = currentTimeMs())
            val syncedStake = base.stakeField?.let { f ->
                currentStakeText?.let { f.copy(text = it) } ?: f
            }
            return base.copy(stakeField = syncedStake)
        }

        override fun findNode(query: String, editableOnly: Boolean): UiTarget? {
            val s = scanScreen()
            if (editableOnly) return s.stakeField
            return listOfNotNull(s.betButton, s.cancelButton, s.cashOutButton, s.stakeField)
                .firstOrNull { it.primaryText().contains(query, ignoreCase = true) }
        }

        override fun findFocusedInput(): UiTarget? = focusedTarget

        override fun hasImeWindow(): Boolean = imeOpen

        override fun performNodeClick(nodeId: String): Boolean {
            clickedNodes += nodeId
            return true
        }

        override fun performSetText(nodeId: String, text: String): Boolean {
            currentStakeText = text
            setTextHistory += text
            focusedTarget = focusedTarget?.copy(text = text)
            return true
        }

        override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
            gestureTaps += x to y
            if (betTapShouldShowCancel && confirmBetOnTap && x >= 450f && y in 1200f..1450f) {
                screen = screen.copy(
                    cancelButton = UiTarget("cancel", RectBounds(520, 1200, 980, 1380), text = "Cancel", isEnabled = true, isClickable = true)
                )
            }
            return true
        }

        override fun performGlobalBack(): Boolean {
            globalBackCalls++
            return true
        }

        override fun openUrlInPackage(url: String, packageName: String): Boolean {
            if (!urlLaunchEnabled) return false
            openedUrls += url to packageName
            return true
        }

        override fun findVisibleClickableTargets(): List<UiTarget> =
            screen.clickableTargets
    }

    private fun betpawaAviatorMap(
        nowMs: Long,
        phase: GamePhase = GamePhase.BETTING_OPEN,
        ribbon: List<Double> = listOf(2.40, 1.50),
        liveMultiplier: Double? = null,
        lastCrashMultiplier: Double? = ribbon.firstOrNull(),
        balance: Double? = 1000.0,
        stakeText: String = "10.00",
        cancelVisible: Boolean = false,
        cashOutVisible: Boolean = false,
        betEnabled: Boolean = true,
        exitControls: List<UiTarget> = listOf(
            UiTarget(
                nodeId = "exit_x",
                bounds = RectBounds(18, 2110, 114, 2210),
                text = "X",
                contentDescription = "Close game",
                viewId = "btn-close-game",
                isClickable = true,
                isVisible = true,
                isEnabled = true
            )
        ),
        url: String = "https://www.betpawa.co.tz/aviator",
        gameId: String = "aviator",
        gameName: String = "Aviator"
    ): ScreenMap {
        val betBtn = if (!cancelVisible && phase != GamePhase.IN_FLIGHT) {
            UiTarget(
                nodeId = "bet_btn",
                bounds = RectBounds(500, 1200, 980, 1380),
                text = "BET $stakeText TZS",
                isClickable = true,
                isVisible = true,
                isEnabled = betEnabled
            )
        } else {
            null
        }
        val cancelBtn = if (cancelVisible) {
            UiTarget(
                nodeId = "cancel_btn",
                bounds = RectBounds(500, 1200, 980, 1380),
                text = "Cancel",
                isClickable = true,
                isVisible = true,
                isEnabled = true
            )
        } else {
            null
        }
        val cashOutBtn = if (cashOutVisible) {
            UiTarget(
                nodeId = "cashout_btn",
                bounds = RectBounds(500, 1200, 980, 1380),
                text = "Cash Out 45.00 TZS",
                isClickable = true,
                isVisible = true,
                isEnabled = true
            )
        } else {
            null
        }
        return ScreenMap(
            timestampMs = nowMs,
            packageName = "com.android.chrome",
            fullUrl = url,
            platformHost = "betpawa",
            platformScreenType = PlatformScreenType.GAME_ACTIVE,
            detectedGameId = gameId,
            gameName = gameName,
            siteUrl = "BetPawa",
            phase = phase,
            balance = balance,
            liveMultiplier = liveMultiplier,
            lastCrashMultiplier = lastCrashMultiplier,
            ribbonMultipliers = ribbon,
            stakeField = UiTarget(
                nodeId = "stake_field",
                bounds = RectBounds(140, 1210, 420, 1340),
                text = stakeText,
                isEditable = true,
                isClickable = true,
                isVisible = true,
                isEnabled = true
            ),
            betButton = betBtn,
            cancelButton = cancelBtn,
            cashOutButton = cashOutBtn,
            autoCashOutSwitchTarget = UiTarget(
                nodeId = "auto_sw",
                bounds = RectBounds(500, 1080, 620, 1140),
                text = "Auto Cash Out",
                isClickable = true,
                isVisible = true,
                isEnabled = true
            ),
            autoCashOutState = SwitchState.OFF,
            exitControlTargets = exitControls,
            viewportBounds = RectBounds(0, 80, 1080, 2240)
        )
    }

    private fun lobbyScreenMap(
        nowMs: Long,
        clickableTargets: List<UiTarget> = emptyList(),
        exitControls: List<UiTarget> = emptyList()
    ): ScreenMap = ScreenMap(
        timestampMs = nowMs,
        packageName = "com.android.chrome",
        fullUrl = "https://www.betpawa.co.tz/casino",
        platformHost = "betpawa",
        platformScreenType = PlatformScreenType.GAME_LOBBY,
        siteUrl = "BetPawa",
        clickableTargets = clickableTargets,
        exitControlTargets = exitControls,
        viewportBounds = RectBounds(0, 80, 1080, 2240)
    )

    private fun newInMemoryRepo(context: Context): Pair<BetManagerDatabase, BetManagerRepository> {
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        return db to BetManagerRepository(context, db.betManagerDao())
    }

    private suspend fun waitUntilEngineStarted(
        engine: AutomationEngine,
        scheduler: ScanScheduler,
        expectedStake: Double? = null,
        pump: () -> Unit
    ) {
        var guard = 0
        while (guard++ < 40) {
            pump()
            val stakeOk = expectedStake == null || kotlin.math.abs(engine.state.value.currentStake - expectedStake) <= 0.01
            if (engine.state.value.isRunning && scheduler.lastScreenMap != null && stakeOk) break
        }
    }

    private fun scannedNode(
        id: String,
        text: String = "",
        desc: String = "",
        className: String = "android.widget.TextView",
        bounds: RectBounds,
        isEditable: Boolean = false,
        isClickable: Boolean = false,
        viewId: String = "",
        parentId: String? = null,
        treeOrder: Int = 0
    ): ScannedNode = ScannedNode(
        id = id,
        target = UiTarget(
            nodeId = id,
            bounds = bounds,
            text = text,
            contentDescription = desc,
            viewId = viewId,
            className = className,
            isEditable = isEditable,
            isClickable = isClickable,
            isVisible = true,
            isEnabled = true
        ),
        parentId = parentId,
        treeOrder = treeOrder
    )

    // ------------------------------------------------------------------
    // 1. BetPawa bottom-left X is identified and automatically rejected
    // ------------------------------------------------------------------
    @Test
    fun `test 1 betpawa bottom left X is identified and automatically rejected`() = runTest {
        val nodes = listOf(
            scannedNode("root", className = "android.widget.FrameLayout", bounds = RectBounds(0, 80, 1080, 2240), treeOrder = 0),
            scannedNode("url", text = "https://www.betpawa.co.tz/aviator", className = "android.widget.EditText", bounds = RectBounds(100, 90, 900, 150), isClickable = true, parentId = "root", treeOrder = 1),
            scannedNode("rib1", text = "2.15x", bounds = RectBounds(60, 220, 180, 270), parentId = "root", treeOrder = 2),
            scannedNode("bal", text = "1,000.00 TZS", bounds = RectBounds(750, 210, 1040, 260), parentId = "root", treeOrder = 3),
            scannedNode("stake_input", text = "10.00", className = "android.widget.EditText", bounds = RectBounds(150, 1210, 420, 1340), isEditable = true, isClickable = true, parentId = "root", treeOrder = 4),
            scannedNode("bet_btn", text = "BET 10.00 TZS", className = "android.widget.Button", bounds = RectBounds(500, 1200, 980, 1380), isClickable = true, parentId = "root", treeOrder = 5),
            scannedNode("exit_wrapper", desc = "Close game", className = "android.view.ViewGroup", bounds = RectBounds(16, 2110, 118, 2216), isClickable = true, viewId = "aviator-exit-btn", parentId = "root", treeOrder = 6),
            scannedNode("exit_glyph", text = "X", bounds = RectBounds(36, 2130, 98, 2196), parentId = "exit_wrapper", treeOrder = 7)
        )
        val scanned = AccessibilityController.scanNodes(
            nodes = nodes,
            packageName = "com.android.chrome",
            nowMs = 1_000L
        )
        assertTrue("Bottom-left X control must be detected", scanned.exitControlTargets.isNotEmpty())
        assertTrue(scanned.exitControlTargets.any { it.bounds.overlaps(RectBounds(20, 2120, 110, 2210)) })

        // OCR also detects bottom-left X when accessibility exposes no text
        val ocrFrame = OcrFrame(
            lines = listOf(OcrLine("X", RectBounds(28, 2135, 86, 2195))),
            width = 1080,
            height = 2240,
            capturedAtMs = 1_000L
        )
        val ocrReading = OcrScreenInterpreter.interpret(ocrFrame, OcrPlatformProfile.BETPAWA)
        assertTrue("OCR must identify bottom-left X exit control", ocrReading.exitControls.isNotEmpty())
        val enriched = OcrMapEnricher().enrich(
            scanned.copy(exitControlTargets = emptyList()),
            ocrFrame
        )
        assertTrue(enriched.exitControlTargets.isNotEmpty())

        // Central safety guard rejects clickTarget, tapCoordinates, and BACK without IME
        val platform = FakePlatform()
        platform.imeOpen = false
        platform.screen = scanned
        val audits = mutableListOf<TouchAuditEvent>()
        val driver = AutoTouchDriver(platform).apply {
            screenContextProvider = { platform.screen }
            onTouchAudit = { audits += it }
        }

        val exitTarget = scanned.exitControlTargets.first()
        val clickRes = driver.clickTarget(
            target = exitTarget,
            debounceGroup = "exit_test",
            sourceFunction = "test1",
            actionType = TouchActionType.BET_TAP
        )
        assertFalse(clickRes.isProceedable)
        assertEquals(0, platform.clickedNodes.size)
        assertEquals(0, platform.gestureTaps.size)

        val tapRes = driver.tapCoordinates(
            x = exitTarget.bounds.centerX,
            y = exitTarget.bounds.centerY,
            debounceGroup = "exit_coord",
            sourceFunction = "test1",
            targetHint = exitTarget
        )
        assertFalse(tapRes.isProceedable)
        assertEquals(0, platform.gestureTaps.size)

        val backRes = driver.performGlobalBack("test1_no_ime")
        assertFalse("GLOBAL_ACTION_BACK must fail when no IME window is active", backRes.isProceedable)
        assertEquals(0, platform.globalBackCalls)
        assertTrue(audits.count { it.decision == TouchAuditDecision.REJECTED_EXIT_GUARD } >= 3)
    }

    // ------------------------------------------------------------------
    // 2. A recovery navigation attempt cannot click X
    // ------------------------------------------------------------------
    @Test
    fun `test 2 recovery navigation attempt cannot click X`() = runTest {
        val manager = GameSessionRecoveryManager()
        val saved = GameSessionSnapshot(
            sessionActive = true,
            intentionallyStopped = false,
            wasAutomationRunning = true,
            platformPackage = "com.android.chrome",
            platformHost = "betpawa",
            isBrowserPlatform = true,
            gameId = "aviator",
            gameTitle = "Aviator",
            fullGameUrl = "https://www.betpawa.co.tz/aviator",
            currentStake = 40.0,
            consecutiveLosses = 2,
            recoveryDeficit = 30.0,
            recoveryState = GameRecoveryState.GAME_MISSING,
            gameMissingSinceMs = 1_000L
        )
        val dangerousX = UiTarget("x_node", RectBounds(20, 2110, 120, 2210), text = "X", contentDescription = "Leave Game Aviator", isClickable = true, isVisible = true, isEnabled = true)
        val closeAviator = UiTarget("close_node", RectBounds(150, 300, 340, 380), text = "Close Aviator", isClickable = true, isVisible = true, isEnabled = true)
        val quitBtn = UiTarget("quit_node", RectBounds(360, 300, 520, 380), text = "Quit", isClickable = true, isVisible = true, isEnabled = true)
        val backBtn = UiTarget("back_node", RectBounds(540, 300, 680, 380), text = "Back", isClickable = true, isVisible = true, isEnabled = true)
        val safeCard = UiTarget("safe_aviator_card", RectBounds(400, 900, 680, 1080), text = "Aviator Play", isClickable = true, isVisible = true, isEnabled = true)

        val lobbyWithExitsOnly = lobbyScreenMap(
            nowMs = 5_000L,
            clickableTargets = listOf(dangerousX, closeAviator, quitBtn, backBtn),
            exitControls = listOf(dangerousX)
        )
        val platform = FakePlatform(clockMs = { 5_000L }).apply {
            urlLaunchEnabled = false
            screen = lobbyWithExitsOnly
        }
        val driver = AutoTouchDriver(platform).apply {
            screenContextProvider = { platform.screen }
        }
        val firstAttempt = manager.evaluate(saved, lobbyWithExitsOnly, isRunning = true, driver = driver, eventTimeMs = 5_000L)
        assertTrue(
            firstAttempt.recoveryState == GameRecoveryState.GAME_MISSING ||
                firstAttempt.recoveryState == GameRecoveryState.RECOVERY_PENDING ||
                firstAttempt.recoveryState == GameRecoveryState.RECOVERY_FAILED
        )
        assertTrue("Recovery must NEVER click X/Close/Quit/Back", platform.clickedNodes.isEmpty())
        assertTrue("Recovery must NEVER tap exit coordinates", platform.gestureTaps.isEmpty())

        // Now valid Aviator card is present alongside exits -> only safe card can be clicked
        val lobbyWithSafeCard = lobbyWithExitsOnly.copy(
            timestampMs = 9_500L,
            clickableTargets = listOf(dangerousX, closeAviator, quitBtn, backBtn, safeCard)
        )
        platform.screen = lobbyWithSafeCard
        platform.clockMs = { 9_500L }
        val secondAttempt = manager.evaluate(
            firstAttempt.updatedSnapshot ?: saved,
            lobbyWithSafeCard,
            isRunning = true,
            driver = driver,
            eventTimeMs = 9_500L
        )
        assertTrue(
            secondAttempt.recoveryState == GameRecoveryState.REOPENING_GAME ||
                secondAttempt.recoveryState == GameRecoveryState.VERIFYING_GAME
        )
        assertTrue("Recovery must tap/click safe_aviator_card only", platform.gestureTaps.any {
            safeCard.bounds.containsPoint(it.first, it.second)
        } || platform.clickedNodes == listOf("safe_aviator_card"))
        assertTrue("Recovery must NEVER touch dangerousX", platform.gestureTaps.none {
            dangerousX.bounds.containsPoint(it.first, it.second)
        })
    }

    // ------------------------------------------------------------------
    // 3. A stale coordinate overlapping X is rejected
    // ------------------------------------------------------------------
    @Test
    fun `test 3 stale coordinate overlapping X is rejected`() = runTest {
        val platform = FakePlatform()
        val map = betpawaAviatorMap(nowMs = 10_000L)
        platform.screen = map
        val audits = mutableListOf<TouchAuditEvent>()
        val driver = AutoTouchDriver(platform).apply {
            screenContextProvider = { map }
            onTouchAudit = { audits += it }
        }

        val staleOverlappingX = RectBounds(30, 2120, 140, 2210)
        val betTapResult = driver.tapCoordinates(
            x = staleOverlappingX.centerX,
            y = staleOverlappingX.centerY,
            debounceGroup = "bet",
            sourceFunction = "test3_bet_coord",
            actionType = TouchActionType.BET_TAP,
            targetHint = UiTarget(
                nodeId = "stale_bet_coord",
                bounds = staleOverlappingX,
                text = "BET",
                isClickable = true,
                isVisible = true,
                isEnabled = true
            )
        )
        assertFalse(betTapResult.isProceedable)

        val cashOutResult = driver.clickCalibratedCashOut(
            target = null,
            fallbackBounds = staleOverlappingX,
            sourceFunction = "test3_cashout_coord"
        )
        assertFalse(cashOutResult.isProceedable)
        assertEquals(0, platform.gestureTaps.size)
        assertTrue(audits.count { it.decision == TouchAuditDecision.REJECTED_EXIT_GUARD } >= 2)
    }

    // ------------------------------------------------------------------
    // 4. Normal BET and CASHOUT targets remain usable
    // ------------------------------------------------------------------
    @Test
    fun `test 4 normal BET and CASHOUT targets remain usable`() = runTest {
        val platform = FakePlatform()
        val betMap = betpawaAviatorMap(nowMs = 12_000L, phase = GamePhase.BETTING_OPEN)
        platform.screen = betMap
        val driver = AutoTouchDriver(platform).apply {
            screenContextProvider = { platform.screen }
        }

        val betClick = driver.clickTarget(
            target = betMap.betButton!!,
            debounceGroup = "bet_normal",
            sourceFunction = "test4_bet",
            actionType = TouchActionType.BET_TAP
        )
        assertTrue("Normal BET button must work", betClick.isProceedable)
        assertEquals(1, platform.gestureTaps.size)

        val flightMap = betpawaAviatorMap(nowMs = 14_000L, phase = GamePhase.IN_FLIGHT, liveMultiplier = 1.85, cashOutVisible = true)
        platform.screen = flightMap
        val cashOutClick = driver.clickCalibratedCashOut(flightMap.cashOutButton, null, "test4_cashout")
        assertTrue("Normal CASHOUT button must work", cashOutClick.isProceedable)
        assertEquals(2, platform.gestureTaps.size)

        // GLOBAL_ACTION_BACK works ONLY when IME window is open
        assertFalse(driver.performGlobalBack("test4_no_ime").isProceedable)
        platform.imeOpen = true
        assertTrue(driver.performGlobalBack("test4_with_ime").isProceedable)
        assertEquals(1, platform.globalBackCalls)
    }

    // ------------------------------------------------------------------
    // 5. Temporary game exit preserves the session and recovery stake
    // ------------------------------------------------------------------
    @Test
    fun `test 5 temporary game exit preserves the session and recovery stake`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val (db, repo) = newInMemoryRepo(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 10.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.BET_EVERY_ROUND,
                    scanHeartbeatMs = 60_000L
                ).normalized()
            )
            val platform = FakePlatform(clockMs = { testScheduler.currentTime })
            platform.focusedTarget = UiTarget("stake_field", RectBounds(140, 1210, 420, 1340), text = "10.00", isEditable = true, isClickable = true)
            platform.currentStakeText = "10.00"
            platform.screen = betpawaAviatorMap(testScheduler.currentTime, ribbon = listOf(2.10, 3.00), balance = 1000.0)

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 10.0) { runCurrent() }

            // Place 10.00 bet, then lose at 1.20x -> stake becomes 20.00
            testScheduler.advanceTimeBy(1_000L)
            val openMap = betpawaAviatorMap(testScheduler.currentTime, ribbon = listOf(3.10, 2.10), balance = 1000.0)
            platform.screen = openMap
            engine.handleScreenEvent(openMap)
            runCurrent()
            assertTrue(engine.hasActiveBetLock())

            testScheduler.advanceTimeBy(2_000L)
            val crashLoss = betpawaAviatorMap(
                nowMs = testScheduler.currentTime,
                phase = GamePhase.CRASHED,
                ribbon = listOf(1.20, 3.10, 2.10),
                lastCrashMultiplier = 1.20,
                balance = 990.0
            )
            platform.screen = crashLoss
            engine.handleScreenEvent(crashLoss)
            runCurrent()
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            // User taps X inside BetPawa Aviator -> screen shifts to BetPawa lobby (game missing)
            testScheduler.advanceTimeBy(2_000L)
            val lobbyScreen = lobbyScreenMap(testScheduler.currentTime)
            platform.screen = lobbyScreen
            engine.handleScreenEvent(lobbyScreen)
            runCurrent()

            testScheduler.advanceTimeBy(4_000L)
            engine.handleScreenEvent(lobbyScreen.copy(timestampMs = testScheduler.currentTime))
            runCurrent()

            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertTrue(engine.state.value.recoveryState.isInRecoveryFlow)
            val auth = repo.getAuthoritativeProgression(10.0)
            assertEquals(20.0, auth.currentStake, 0.01)
            assertEquals(1, auth.consecutiveLosses)
            assertEquals(10.0, auth.recoveryDeficit, 0.01)
            assertTrue(engine.currentSessionSnapshot()?.sessionActive == true)
            assertFalse(engine.currentSessionSnapshot()?.intentionallyStopped == true)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // 6. Reopening the game restores the correct game and pending bet
    // ------------------------------------------------------------------
    @Test
    fun `test 6 reopening the game restores the correct game and pending bet`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val (db, repo) = newInMemoryRepo(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 20.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.BET_EVERY_ROUND,
                    scanHeartbeatMs = 60_000L
                ).normalized()
            )
            val platform = FakePlatform(clockMs = { testScheduler.currentTime })
            platform.focusedTarget = UiTarget("stake_field", RectBounds(140, 1210, 420, 1340), text = "20.00", isEditable = true, isClickable = true)
            platform.currentStakeText = "20.00"
            platform.screen = betpawaAviatorMap(testScheduler.currentTime, ribbon = listOf(2.40, 1.80), balance = 1000.0, stakeText = "20.00")

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 20.0) { runCurrent() }

            // Bet 20.00 and enter IN_FLIGHT
            testScheduler.advanceTimeBy(1_000L)
            val openMap = betpawaAviatorMap(testScheduler.currentTime, ribbon = listOf(3.00, 2.40), balance = 1000.0, stakeText = "20.00")
            platform.screen = openMap
            engine.handleScreenEvent(openMap)
            runCurrent()

            testScheduler.advanceTimeBy(1_000L)
            val inFlight = betpawaAviatorMap(testScheduler.currentTime, phase = GamePhase.IN_FLIGHT, ribbon = listOf(3.00, 2.40), liveMultiplier = 1.40, balance = 980.0, stakeText = "20.00", cancelVisible = false)
            platform.screen = inFlight
            engine.handleScreenEvent(inFlight)
            runCurrent()

            // Temporary exit from Aviator -> recovery attempts reopen URL, wrong game JetX rejected, Aviator pending bet NOT settled while away
            testScheduler.advanceTimeBy(2_500L)
            val lobby = lobbyScreenMap(testScheduler.currentTime)
            platform.screen = lobby
            engine.handleScreenEvent(lobby)
            runCurrent()
            testScheduler.advanceTimeBy(2_500L)
            engine.handleScreenEvent(lobby.copy(timestampMs = testScheduler.currentTime))
            runCurrent()
            assertTrue("Reopen should launch saved Aviator URL", platform.openedUrls.any { it.first.contains("aviator") })
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertTrue(engine.hasActiveBetLock())

            // Wrong game (JetX) crashes -> Aviator pending bet still intact!
            testScheduler.advanceTimeBy(2_000L)
            val jetx = betpawaAviatorMap(
                nowMs = testScheduler.currentTime,
                phase = GamePhase.CRASHED,
                ribbon = listOf(1.10, 2.50),
                lastCrashMultiplier = 1.10,
                balance = 980.0,
                url = "https://www.betpawa.co.tz/jetx",
                gameId = "jetx",
                gameName = "JetX"
            )
            platform.screen = jetx
            engine.handleScreenEvent(jetx)
            runCurrent()
            assertTrue("Wrong game JetX must keep engine in recovery flow", engine.state.value.recoveryState.isInRecoveryFlow)
            assertTrue(engine.hasActiveBetLock())

            // Correct Aviator reopens and shows settled crash 1.15x with balance 980.0 -> settles pending bet cleanly once!
            testScheduler.advanceTimeBy(2_000L)
            val aviatorReopened = betpawaAviatorMap(
                nowMs = testScheduler.currentTime,
                phase = GamePhase.BETTING_OPEN,
                ribbon = listOf(1.15, 3.00, 2.40),
                lastCrashMultiplier = 1.15,
                balance = 980.0,
                stakeText = "20.00"
            )
            platform.screen = aviatorReopened
            engine.handleScreenEvent(aviatorReopened)
            runCurrent()

            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)
            assertEquals("Aviator", engine.currentSessionSnapshot()?.gameTitle)
            assertEquals(40.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // 7. App activity recreation does not erase an active session
    // ------------------------------------------------------------------
    @Test
    fun `test 7 app activity recreation and non-exit destruction do not erase active session`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val singletonDb = BetManagerDatabase.getInstance(app)
        val repo = BetManagerRepository(app, singletonDb.betManagerDao())
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 10.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    scanHeartbeatMs = 60_000L
                ).normalized()
            )
            repo.saveAuthoritativeProgression(currentStake = 40.0, consecutiveLosses = 2, recoveryDeficit = 30.0)
            repo.saveGameSessionSnapshot(
                GameSessionSnapshot(
                    sessionActive = true,
                    intentionallyStopped = false,
                    wasAutomationRunning = true,
                    platformPackage = "com.android.chrome",
                    platformHost = "betpawa",
                    isBrowserPlatform = true,
                    gameId = "aviator",
                    gameTitle = "Aviator",
                    fullGameUrl = "https://www.betpawa.co.tz/aviator",
                    currentStake = 40.0,
                    consecutiveLosses = 2,
                    recoveryDeficit = 30.0,
                    recoveryState = GameRecoveryState.SESSION_ACTIVE
                )
            )

            // Build MainActivity, recreate (config change), then finish/destroy WITHOUT ACTION_EXIT_APP
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            controller.recreate()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            controller.get().finish()
            controller.pause().stop().destroy()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            assertFalse("Ordinary MainActivity destruction must NOT mark exited=true", ScreenEarnerAccessibilityService.exited)
            val afterDestroyAuth = repo.getAuthoritativeProgression(10.0)
            assertEquals(40.0, afterDestroyAuth.currentStake, 0.01)
            assertEquals(2, afterDestroyAuth.consecutiveLosses)
            assertTrue(repo.getGameSessionSnapshot()?.sessionActive == true)

            // Recreated engine restores active session & recovery progression cleanly once Room init finishes
            val restoredEngine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            var waitGuard = 0
            while (waitGuard++ < 40) {
                runCurrent()
                if (kotlin.math.abs(restoredEngine.state.value.currentStake - 40.0) <= 0.01 &&
                    restoredEngine.currentSessionSnapshot()?.gameTitle == "Aviator"
                ) {
                    break
                }
                Thread.sleep(10)
            }
            assertEquals(40.0, restoredEngine.state.value.currentStake, 0.01)
            assertEquals(2, restoredEngine.state.value.consecutiveLosses)
            assertEquals("Aviator", restoredEngine.currentSessionSnapshot()?.gameTitle)
            restoredEngine.stopForExit()
            runCurrent()
        } finally {
            ScreenEarnerAccessibilityService.onAppLaunched()
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    // ------------------------------------------------------------------
    // 8. Explicit user Stop/Exit remains distinguishable from accidental game exit
    // ------------------------------------------------------------------
    @Test
    fun `test 8 explicit user Stop and Exit remain distinguishable from accidental game exit`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val (db, repo) = newInMemoryRepo(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            repo.ensureInitialized()
            repo.saveConfig(StrategyConfig(baseStake = 10.0, afterLoss = AfterLossMode.DOUBLE, scanHeartbeatMs = 60_000L).normalized())
            val platform = FakePlatform(clockMs = { testScheduler.currentTime })
            platform.screen = betpawaAviatorMap(testScheduler.currentTime)
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), ScanScheduler(platform, scanDispatcher = dispatcher))
            engine.start()
            runCurrent()
            engine.handleScreenEvent(platform.screen)
            runCurrent()

            // Explicit Stop marks intentionallyStopped = true, sessionActive = false -> reconnect must NOT auto-resume
            engine.stop("user pressed Stop")
            runCurrent()
            val afterStopSnap = repo.getGameSessionSnapshot()
            assertNotNull(afterStopSnap)
            assertTrue(afterStopSnap!!.intentionallyStopped)
            assertFalse(afterStopSnap.sessionActive)

            val newEngine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            newEngine.attachAccessibility(AutoTouchDriver(platform), ScanScheduler(platform, scanDispatcher = dispatcher))
            runCurrent()
            assertFalse("Explicit Stop must stay stopped on reconnect", newEngine.state.value.isRunning)

            // Explicit ACTION_EXIT_APP intent on MainActivity sets explicitExitRequested & marks exited = true
            val exitIntent = Intent(app, MainActivity::class.java).apply { action = MainActivity.ACTION_EXIT_APP }
            val exitController = Robolectric.buildActivity(MainActivity::class.java, exitIntent).create().start().resume().pause().stop().destroy()
            assertNotNull(exitController)
            assertTrue("ACTION_EXIT_APP must trigger explicit full exit", ScreenEarnerAccessibilityService.exited)
        } finally {
            ScreenEarnerAccessibilityService.onAppLaunched()
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // 9. Recovery waits for a fresh qualifying signal after reopening
    // ------------------------------------------------------------------
    @Test
    fun `test 9 recovery waits for a fresh qualifying signal after reopening`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val (db, repo) = newInMemoryRepo(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 10.0,
                    cashOutTarget = 2.0,
                    lowThreshold = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.USE_STRATEGY_RULES,
                    scanHeartbeatMs = 60_000L
                ).normalized()
            )
            repo.insertRule(
                StrategyRule(
                    name = "2 Lows",
                    description = "Bet after 2 consecutive low multipliers",
                    type = StrategyRuleType.CONSECUTIVE_LOW_MULTIPLIERS,
                    thresholdMultiplier = 2.0,
                    consecutiveCount = 2,
                    enabled = true
                )
            )
            repo.saveAuthoritativeProgression(20.0, 1, 10.0)
            repo.saveGameSessionSnapshot(
                GameSessionSnapshot(
                    sessionActive = true,
                    intentionallyStopped = false,
                    wasAutomationRunning = true,
                    platformPackage = "com.android.chrome",
                    platformHost = "betpawa",
                    isBrowserPlatform = true,
                    gameId = "aviator",
                    gameTitle = "Aviator",
                    fullGameUrl = "https://www.betpawa.co.tz/aviator",
                    currentStake = 20.0,
                    consecutiveLosses = 1,
                    recoveryDeficit = 10.0,
                    recoveryState = GameRecoveryState.GAME_MISSING
                )
            )

            val platform = FakePlatform(clockMs = { testScheduler.currentTime })
            platform.focusedTarget = UiTarget("stake_field", RectBounds(140, 1210, 420, 1340), text = "10.00", isEditable = true, isClickable = true)
            platform.currentStakeText = "10.00"
            // Reopened Aviator has historical ribbon [1.20, 1.30] -> must sync baseline without betting immediately!
            platform.screen = betpawaAviatorMap(testScheduler.currentTime, ribbon = listOf(1.20, 1.30), stakeText = "10.00")

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 20.0) { runCurrent() }

            // Even after one extra BETTING_OPEN heartbeat with NO fresh low crashes, still NO bet placed (pre-edits stake to 20.00 once)
            testScheduler.advanceTimeBy(1_500L)
            engine.handleScreenEvent(
                betpawaAviatorMap(
                    testScheduler.currentTime,
                    ribbon = listOf(1.20, 1.30),
                    stakeText = platform.currentStakeText ?: "10.00"
                )
            )
            runCurrent()
            assertTrue("Must wait for a fresh qualifying signal after reopening", platform.gestureTaps.isEmpty())

            // Now 2 genuine live low crashes occur (<2.0x)
            testScheduler.advanceTimeBy(2_000L)
            val live1 = betpawaAviatorMap(
                testScheduler.currentTime,
                ribbon = listOf(1.40, 1.20, 1.30),
                lastCrashMultiplier = 1.40,
                stakeText = platform.currentStakeText ?: "20.00"
            )
            platform.screen = live1
            engine.handleScreenEvent(live1)
            runCurrent()
            assertTrue(platform.gestureTaps.isEmpty())

            testScheduler.advanceTimeBy(2_000L)
            val live2 = betpawaAviatorMap(
                testScheduler.currentTime,
                ribbon = listOf(1.60, 1.40, 1.20),
                lastCrashMultiplier = 1.60,
                stakeText = platform.currentStakeText ?: "20.00"
            )
            platform.screen = live2
            engine.handleScreenEvent(live2)
            runCurrent()
            assertEquals("Must place preserved 20.00 bet once fresh signal arrives", 1, platform.gestureTaps.size)
            assertEquals(listOf("20.00"), platform.setTextHistory)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // 10. Concurrent configuration updates and settlement cannot overwrite a newer stake
    // ------------------------------------------------------------------
    @Test
    fun `test 10 concurrent configuration updates and settlement cannot overwrite newer stake`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val (db, repo) = newInMemoryRepo(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 10.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 0,
                    bettingMode = BettingMode.BET_EVERY_ROUND,
                    scanHeartbeatMs = 60_000L
                ).normalized()
            )
            // Seed newer AuthoritativeProgression vs older stale GameSessionSnapshot
            repo.saveAuthoritativeProgression(currentStake = 40.0, consecutiveLosses = 2, recoveryDeficit = 30.0)
            repo.saveGameSessionSnapshot(
                GameSessionSnapshot(
                    sessionActive = true,
                    intentionallyStopped = false,
                    wasAutomationRunning = false,
                    platformPackage = "com.android.chrome",
                    platformHost = "betpawa",
                    isBrowserPlatform = true,
                    gameId = "aviator",
                    gameTitle = "Aviator",
                    currentStake = 10.0,
                    consecutiveLosses = 0,
                    recoveryDeficit = 0.0,
                    recoveryState = GameRecoveryState.SESSION_ACTIVE
                )
            )
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            val platform = FakePlatform(clockMs = { testScheduler.currentTime })
            platform.focusedTarget = UiTarget("stake_field", RectBounds(140, 1210, 420, 1340), text = "10.00", isEditable = true, isClickable = true)
            platform.currentStakeText = "10.00"
            platform.screen = betpawaAviatorMap(
                testScheduler.currentTime,
                phase = GamePhase.CRASHED,
                ribbon = listOf(2.50, 3.00),
                lastCrashMultiplier = 2.50,
                stakeText = "10.00"
            )
            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            runCurrent()

            // Stale snapshot (10.00) must NEVER overwrite AuthoritativeProgression (40.00)
            assertEquals(40.0, engine.state.value.currentStake, 0.01)
            assertEquals(2, engine.state.value.consecutiveLosses)

            // Process idle screen map & concurrent syncStakeWithConfig while preserved recovery exists -> keeps 40.00!
            engine.handleScreenEvent(platform.screen)
            val cfg2 = repo.getConfig().copy(baseStake = 10.0, cashOutTarget = 2.5, stopAfterLosses = 0)
            repo.saveConfig(cfg2)
            engine.syncStakeWithConfig(resetProgression = false)
            runCurrent()
            assertEquals(40.0, engine.state.value.currentStake, 0.01)

            // Start, place 40.00 bet, fire concurrent syncStakeWithConfig during crash settlement -> stake becomes 80.00 and stays 80.00!
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 40.0) { runCurrent() }
            testScheduler.advanceTimeBy(1_000L)
            val openMap = betpawaAviatorMap(testScheduler.currentTime, ribbon = listOf(2.80, 2.50), balance = 1000.0, stakeText = platform.currentStakeText ?: "10.00")
            platform.screen = openMap
            engine.handleScreenEvent(openMap)
            runCurrent()
            assertTrue(engine.hasActiveBetLock())

            testScheduler.advanceTimeBy(2_000L)
            val crashLoss = betpawaAviatorMap(
                nowMs = testScheduler.currentTime,
                phase = GamePhase.CRASHED,
                ribbon = listOf(1.10, 2.80, 2.50),
                lastCrashMultiplier = 1.10,
                balance = 960.0,
                stakeText = "40.00"
            )
            platform.screen = crashLoss
            val jobA = launch(dispatcher) { engine.handleScreenEvent(crashLoss) }
            val jobB = launch(dispatcher) { engine.syncStakeWithConfig(resetProgression = false) }
            runCurrent()
            jobA.join()
            jobB.join()
            assertEquals(80.0, engine.state.value.currentStake, 0.01)
            assertEquals(3, engine.state.value.consecutiveLosses)
            assertEquals(80.0, repo.getAuthoritativeProgression(10.0).currentStake, 0.01)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // 11. A confirmed loss advances stake once, and an unverified outcome does not change it
    // ------------------------------------------------------------------
    @Test
    fun `test 11 confirmed loss advances stake once and unverified outcome leaves stake unchanged`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val (db, repo) = newInMemoryRepo(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 10.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.BET_EVERY_ROUND,
                    scanHeartbeatMs = 60_000L
                ).normalized()
            )
            val platform = FakePlatform(clockMs = { testScheduler.currentTime })
            platform.focusedTarget = UiTarget("stake_field", RectBounds(140, 1210, 420, 1340), text = "10.00", isEditable = true, isClickable = true)
            platform.currentStakeText = "10.00"
            platform.screen = betpawaAviatorMap(testScheduler.currentTime, ribbon = listOf(2.20, 2.50), balance = null, stakeText = "10.00")

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 10.0) { runCurrent() }

            // Place uncertain bet (no Cancel confirmation on poll and no balance read) -> pending bet is unverified
            platform.betTapShouldShowCancel = false
            testScheduler.advanceTimeBy(1_000L)
            val openMap = betpawaAviatorMap(testScheduler.currentTime, ribbon = listOf(2.60, 2.20), balance = null, stakeText = "10.00")
            platform.screen = openMap
            engine.handleScreenEvent(openMap)
            runCurrent()

            // Crash without balance evidence -> MUST stay unverified and keep stake at 10.00!
            testScheduler.advanceTimeBy(1_500L)
            val unverifiedCrash = betpawaAviatorMap(
                nowMs = testScheduler.currentTime,
                phase = GamePhase.CRASHED,
                ribbon = listOf(1.25, 2.60, 2.20),
                lastCrashMultiplier = 1.25,
                balance = null,
                stakeText = "10.00"
            )
            platform.screen = unverifiedCrash
            engine.handleScreenEvent(unverifiedCrash)
            runCurrent()
            assertEquals("Unverified outcome must leave stake unchanged", 10.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)

            // Now balance evidence confirms the 10.00 deduction + loss ONCE
            engine.stopForExit()
            runCurrent()
            repo.saveAuthoritativeProgression(10.0, 0, 0.0)
            platform.betTapShouldShowCancel = true
            platform.screen = betpawaAviatorMap(testScheduler.currentTime, ribbon = listOf(2.40, 1.25), balance = 500.0, stakeText = "10.00")
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 10.0) { runCurrent() }

            testScheduler.advanceTimeBy(1_000L)
            val open2 = betpawaAviatorMap(testScheduler.currentTime, ribbon = listOf(3.00, 2.40), balance = 500.0, stakeText = "10.00")
            platform.screen = open2
            engine.handleScreenEvent(open2)
            runCurrent()

            testScheduler.advanceTimeBy(2_000L)
            val confirmedCrashLoss = betpawaAviatorMap(
                nowMs = testScheduler.currentTime,
                phase = GamePhase.CRASHED,
                ribbon = listOf(1.15, 3.00, 2.40),
                lastCrashMultiplier = 1.15,
                balance = 490.0,
                stakeText = "10.00"
            )
            platform.screen = confirmedCrashLoss
            engine.handleScreenEvent(confirmedCrashLoss)
            // Repeat same screen event again immediately -> must advance ONCE only!
            engine.handleScreenEvent(confirmedCrashLoss.copy(timestampMs = testScheduler.currentTime + 200L))
            runCurrent()

            assertEquals("Confirmed loss must advance stake once from 10 to 20", 20.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // 12. Repeated recovery events do not create duplicate monitoring loops
    // ------------------------------------------------------------------
    @Test
    fun `test 12 repeated recovery events do not create duplicate monitoring loops`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val (db, repo) = newInMemoryRepo(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 10.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    scanHeartbeatMs = 60_000L
                ).normalized()
            )
            val platform = FakePlatform(clockMs = { testScheduler.currentTime })
            platform.screen = betpawaAviatorMap(testScheduler.currentTime, ribbon = listOf(2.20, 2.80))
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            val scheduler1 = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })

            // Repeated pause + attachAccessibility reconnect events before coroutines drain must cancel older resume jobs cleanly
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler1)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler1, 10.0) { runCurrent() }
            val initialTaps = platform.gestureTaps.size

            engine.pauseForAccessibilityInterruption("interrupt_1")
            val scheduler2 = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val scheduler3 = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler2)
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler3)
            runCurrent()
            waitUntilEngineStarted(engine, scheduler3, 10.0) { runCurrent() }

            // No duplicate bet fires on reconnect and only bounded recovery actions occur
            assertEquals(initialTaps, platform.gestureTaps.size)
            assertTrue(engine.state.value.isRunning)

            // Repeated recovery calls respect bounded exponential backoff instead of exhausting all attempts in 4s
            val recovery = GameSessionRecoveryManager()
            val saved = GameSessionSnapshot(
                sessionActive = true,
                intentionallyStopped = false,
                wasAutomationRunning = true,
                platformPackage = "com.android.chrome",
                platformHost = "betpawa",
                isBrowserPlatform = true,
                gameId = "aviator",
                gameTitle = "Aviator",
                fullGameUrl = "https://www.betpawa.co.tz/aviator",
                recoveryState = GameRecoveryState.GAME_MISSING,
                gameMissingSinceMs = 1_000L
            )
            platform.openedUrls.clear()
            var currentSnap = saved
            var t = 4_000L
            for (i in 1..6) {
                t += 1_500L
                platform.clockMs = { t }
                val lobby = lobbyScreenMap(t)
                val eval = recovery.evaluate(currentSnap, lobby, true, AutoTouchDriver(platform), t)
                currentSnap = eval.updatedSnapshot ?: currentSnap
            }
            assertTrue("Backoff prevents exhausting all 8 attempts inside 9 seconds", currentSnap.recoveryAttemptCount < 8)
            assertFalse("Should not fail recovery during short transient backoff", currentSnap.recoveryState == GameRecoveryState.RECOVERY_FAILED)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // 13. Calibrated & WebView BET taps are never blocked by false exit-zone overlap
    // ------------------------------------------------------------------
    @Test
    fun `test 13 calibrated and webview bet buttons are never blocked by false exit zone overlaps`() = runTest {
        // 1) WebView bet panel situated low on screen (y >= 78%) with unnamed wrapper, stake clear '×',
        //    '-'/'+' steppers, and a real bottom-left X button elsewhere on screen.
        val nodes = listOf(
            scannedNode("root", className = "android.widget.FrameLayout", bounds = RectBounds(0, 80, 1080, 2240), treeOrder = 0),
            scannedNode("url", text = "https://www.betpawa.co.tz/aviator", className = "android.widget.EditText", bounds = RectBounds(100, 90, 900, 150), isClickable = true, parentId = "root", treeOrder = 1),
            scannedNode("rib1", text = "1.45x", bounds = RectBounds(60, 220, 180, 270), parentId = "root", treeOrder = 2),
            scannedNode("bet_panel_row", className = "android.view.ViewGroup", bounds = RectBounds(24, 1780, 1050, 2060), isClickable = true, parentId = "root", treeOrder = 3),
            scannedNode("minus_wrapper", className = "android.widget.Button", bounds = RectBounds(36, 1810, 120, 1900), isClickable = true, parentId = "bet_panel_row", treeOrder = 4),
            scannedNode("minus_txt", text = "-", bounds = RectBounds(60, 1835, 96, 1875), parentId = "minus_wrapper", treeOrder = 5),
            scannedNode("stake_input", text = "20.00", className = "android.widget.EditText", bounds = RectBounds(130, 1810, 390, 1900), isEditable = true, isClickable = true, parentId = "bet_panel_row", treeOrder = 6),
            scannedNode("stake_clear", text = "×", className = "android.widget.Button", bounds = RectBounds(340, 1825, 385, 1885), isClickable = true, parentId = "bet_panel_row", treeOrder = 7),
            scannedNode("plus_btn", text = "+", className = "android.widget.Button", bounds = RectBounds(400, 1810, 480, 1900), isClickable = true, parentId = "bet_panel_row", treeOrder = 8),
            scannedNode("bet_btn", text = "BET\n20.00 TZS", className = "android.widget.Button", bounds = RectBounds(500, 1800, 1020, 2030), isClickable = true, parentId = "bet_panel_row", treeOrder = 9),
            scannedNode("real_exit_wrapper", desc = "Close game", className = "android.view.ViewGroup", bounds = RectBounds(16, 2110, 118, 2216), isClickable = true, viewId = "aviator-exit-btn", parentId = "root", treeOrder = 10),
            scannedNode("real_exit_glyph", text = "X", bounds = RectBounds(36, 2130, 98, 2196), parentId = "real_exit_wrapper", treeOrder = 11)
        )
        val scanned = AccessibilityController.scanNodes(nodes = nodes, packageName = "com.android.chrome", nowMs = 2_000L)
        assertNotNull("BET button must be detected", scanned.betButton)
        assertTrue(
            "exitControlTargets must contain ONLY the real bottom-left X and never wrap/overlap the bet panel",
            scanned.exitControlTargets.all { !it.bounds.overlaps(scanned.betButton!!.bounds) && !it.bounds.overlaps(scanned.stakeField!!.bounds) }
        )
        assertTrue("Real bottom-left X must still be detected", scanned.exitControlTargets.any { it.bounds.overlaps(RectBounds(16, 2110, 118, 2216)) })

        // OCR line near the bet panel ("1x", "-", "TZS") must NOT create a false exit control either
        val ocrFrame = OcrFrame(
            lines = listOf(
                OcrLine("1x", RectBounds(160, 1920, 220, 1960)),
                OcrLine("20", RectBounds(40, 1920, 110, 1960)),
                OcrLine("X", RectBounds(30, 2135, 92, 2195))
            ),
            width = 1080,
            height = 2240,
            capturedAtMs = 2_000L
        )
        val enriched = OcrMapEnricher().enrich(scanned, ocrFrame)
        assertTrue(
            "Enriched exit controls must not overlap stake or bet panel",
            enriched.exitControlTargets.none { it.bounds.overlaps(RectBounds(130, 1800, 1020, 2030)) }
        )

        // 2) Calibrated BET hand overlapping an oversized/noisy container in exitControlTargets
        //    must still succeed as long as the BET tap center is not inside a compact real X button.
        val platform = FakePlatform()
        val noisyExitOverlappingBetEdge = UiTarget(
            nodeId = "noisy_panel_wrapper",
            bounds = RectBounds(120, 1100, 560, 1420),
            text = "",
            viewId = "panel_wrapper",
            isClickable = true,
            isVisible = true,
            isEnabled = true
        )
        val screenWithNoisyExit = betpawaAviatorMap(
            nowMs = 3_000L,
            exitControls = listOf(
                noisyExitOverlappingBetEdge,
                UiTarget("exit_x", RectBounds(18, 2110, 114, 2210), text = "X", viewId = "btn-close-game", isClickable = true, isVisible = true, isEnabled = true)
            )
        )
        platform.screen = screenWithNoisyExit
        val driver = AutoTouchDriver(platform).apply {
            screenContextProvider = { platform.screen }
        }
        val calibratedBetTarget = UiTarget(
            nodeId = "",
            viewId = "calibrated_bet_target",
            bounds = RectBounds(500, 1200, 980, 1380),
            text = "BET",
            isClickable = true,
            isEnabled = true,
            isVisible = true
        )
        val calibratedClick = driver.clickTarget(
            target = calibratedBetTarget,
            debounceGroup = "bet_cal_test",
            sourceFunction = "test13_calibrated_bet",
            actionType = TouchActionType.BET_TAP
        )
        assertTrue("Calibrated BET tap must NEVER be blocked by noisy overlap: ${calibratedClick.reason}", calibratedClick.isProceedable)
        assertEquals(1, platform.gestureTaps.size)
    }
}
