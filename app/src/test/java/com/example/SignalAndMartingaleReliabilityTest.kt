package com.example

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.engine.AutomationEngine
import com.example.data.engine.CrashMonitorTracker
import com.example.data.engine.PatternDetectionEngine
import com.example.data.local.BetManagerDatabase
import com.example.data.local.BetManagerRepository
import com.example.data.model.AfterLossMode
import com.example.data.model.BettingMode
import com.example.data.model.ColorMatchDirection
import com.example.data.model.CrashColorCategory
import com.example.data.model.CustomPatternStrategy
import com.example.data.model.MultiplierRuleSubtype
import com.example.data.model.PatternComparator
import com.example.data.model.PatternCondition
import com.example.data.model.StrategyConfig
import com.example.data.model.StrategyGroup
import com.example.data.model.StrategyMode
import com.example.data.model.StrategyNotificationType
import com.example.service.AutoTouchDriver
import com.example.service.DriverPlatform
import com.example.service.GamePhase
import com.example.service.RectBounds
import com.example.service.ScanScheduler
import com.example.service.ScreenMap
import com.example.service.SwitchState
import com.example.service.UiTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SignalAndMartingaleReliabilityTest {

    private class ScriptedReliabilityPlatform(
        private val clockMs: () -> Long,
        private val screenProvider: () -> ScreenMap
    ) : DriverPlatform {
        override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
        override val preferRealTouchGesture: Boolean = true

        var focusedTarget: UiTarget? = null
        var currentStakeText: String? = null
        val setTextHistory = mutableListOf<String>()
        val tapCoordinates = mutableListOf<Pair<Float, Float>>()
        var onTapDispatched: ((Float, Float) -> Unit)? = null
        var failNextGestureTap: Boolean = false

        override fun currentTimeMs(): Long = clockMs()

        override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)

        override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
            val base = screenProvider()
            val syncedStake = base.stakeField?.let { field ->
                currentStakeText?.let { field.copy(text = it) } ?: field
            }
            return base.copy(stakeField = syncedStake)
        }

        override fun findNode(query: String, editableOnly: Boolean): UiTarget? =
            screenProvider().stakeField?.let { field ->
                currentStakeText?.let { field.copy(text = it) } ?: field
            }

        override fun findFocusedInput(): UiTarget? = focusedTarget
        override fun hasImeWindow(): Boolean = false

        override fun performNodeClick(nodeId: String): Boolean {
            if (failNextGestureTap) {
                failNextGestureTap = false
                return false
            }
            onTapDispatched?.invoke(0f, 0f)
            return true
        }

        override fun performSetText(nodeId: String, text: String): Boolean {
            setTextHistory += text
            currentStakeText = text
            focusedTarget = focusedTarget?.copy(text = text)
            return true
        }

        override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
            if (failNextGestureTap) {
                failNextGestureTap = false
                return false
            }
            tapCoordinates += x to y
            onTapDispatched?.invoke(x, y)
            return true
        }

        override fun performGlobalBack(): Boolean = true
    }

    private fun createEnv(
        context: Application,
        scheduler: TestCoroutineScheduler,
        platform: DriverPlatform
    ): Triple<BetManagerDatabase, BetManagerRepository, AutomationEngine> {
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        val repo = BetManagerRepository(context, db.betManagerDao())
        val dispatcher = StandardTestDispatcher(scheduler)
        val engine = AutomationEngine(
            repository = repo,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
            elapsedRealtimeProvider = { scheduler.currentTime }
        )
        val driver = AutoTouchDriver(platform)
        val scanScheduler = ScanScheduler(
            platform = platform,
            scanDispatcher = dispatcher,
            timeProvider = { scheduler.currentTime }
        )
        engine.attachAccessibility(driver, scanScheduler)
        return Triple(db, repo, engine)
    }

    private suspend fun awaitEngineBaseline(engine: AutomationEngine, scheduler: TestCoroutineScheduler) {
        val deadline = System.currentTimeMillis() + 3_000L
        while (!engine.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
            scheduler.advanceUntilIdle()
        }
        scheduler.advanceUntilIdle()
    }

    @Test
    fun `fast consecutive identical crashes are never dropped and trigger qualifying signals reliably`() = runTest {
        val tracker = CrashMonitorTracker()
        tracker.onScreenSnapshot(
            ScreenMap(
                timestampMs = 1_000L,
                packageName = "com.android.chrome",
                phase = GamePhase.BETTING_OPEN,
                ribbonMultipliers = listOf(1.40, 2.50, 3.10)
            ),
            nowMs = 1_000L
        )
        // Fast second and third identical 1.40x crashes within <4s via NewHead must both record
        val u1 = tracker.onScreenSnapshot(
            ScreenMap(
                timestampMs = 2_200L,
                packageName = "com.android.chrome",
                phase = GamePhase.BETTING_OPEN,
                ribbonMultipliers = listOf(1.40, 1.40, 2.50, 3.10)
            ),
            nowMs = 2_200L
        )
        val u2 = tracker.onScreenSnapshot(
            ScreenMap(
                timestampMs = 3_400L,
                packageName = "com.android.chrome",
                phase = GamePhase.BETTING_OPEN,
                ribbonMultipliers = listOf(1.40, 1.40, 1.40, 2.50, 3.10)
            ),
            nowMs = 3_400L
        )
        assertEquals(listOf(1.40), u1.newCrashMultipliers)
        assertEquals(listOf(1.40), u2.newCrashMultipliers)

        // Two fast consecutive identical 1.00x banner crashes separated by IN_FLIGHT <4s apart must both record
        tracker.resetSession()
        tracker.onScreenSnapshot(
            ScreenMap(
                timestampMs = 10_000L,
                packageName = "com.android.chrome",
                phase = GamePhase.IN_FLIGHT,
                ribbonMultipliers = listOf(2.20, 3.10)
            ),
            nowMs = 10_000L
        )
        val b1 = tracker.onScreenSnapshot(
            ScreenMap(
                timestampMs = 11_000L,
                packageName = "com.android.chrome",
                phase = GamePhase.CRASHED,
                lastCrashMultiplier = 1.00,
                ribbonMultipliers = listOf(2.20, 3.10)
            ),
            nowMs = 11_000L
        )
        tracker.onScreenSnapshot(
            ScreenMap(
                timestampMs = 12_000L,
                packageName = "com.android.chrome",
                phase = GamePhase.IN_FLIGHT,
                ribbonMultipliers = listOf(1.00, 2.20, 3.10)
            ),
            nowMs = 12_000L
        )
        val b2 = tracker.onScreenSnapshot(
            ScreenMap(
                timestampMs = 12_500L,
                packageName = "com.android.chrome",
                phase = GamePhase.CRASHED,
                lastCrashMultiplier = 1.00,
                ribbonMultipliers = listOf(1.00, 2.20, 3.10)
            ),
            nowMs = 12_500L
        )
        assertEquals(listOf(1.00), b1.newCrashMultipliers)
        assertEquals(listOf(1.00), b2.newCrashMultipliers)

        // End-to-end AutomationEngine: two consecutive identical 1.40x crashes satisfy "2 consecutive < 2.00x"
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "20.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.BETTING_OPEN
        var currentRibbon = listOf(2.50, 3.10)
        var betAccepted = false
        val platform = ScriptedReliabilityPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = 5000.0,
                ribbonMultipliers = currentRibbon,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { _, _ -> betAccepted = true }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 20.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )
            repo.saveCustomStrategy(
                CustomPatternStrategy(
                    name = "2 Lows < 2x",
                    isEnabled = true,
                    strategyGroup = StrategyGroup.MULTIPLIER_INTERVAL,
                    strategyMode = StrategyMode.STRATEGY_A_CONSECUTIVE_LOWS,
                    multiplierRuleSubtype = MultiplierRuleSubtype.STANDARD_THRESHOLD,
                    conditionsJson = CustomPatternStrategy.serializeConditions(
                        listOf(
                            PatternCondition(
                                comparator = PatternComparator.LESS_THAN,
                                threshold = 2.00,
                                consecutiveRounds = 2
                            )
                        )
                    )
                )
            )
            engine.start()
            runCurrent()
            awaitEngineBaseline(engine, testScheduler)

            // First 1.40x crash (< 2.00x, 1/2): no bet yet
            testScheduler.advanceTimeBy(1_500L)
            currentRibbon = listOf(1.40, 2.50, 3.10)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(0, platform.tapCoordinates.size)

            // Second identical 1.40x crash only 1.5s later (< 4s window): both records persisted & 2/2 signal fires ONCE
            testScheduler.advanceTimeBy(1_500L)
            currentRibbon = listOf(1.40, 1.40, 2.50, 3.10)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals("Expected exactly 1 bet for qualifying 2-low signal", 1, platform.tapCoordinates.size)
            assertEquals(2, repo.getCrashRecords().size)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `cashout tap immediately before next round bet does not debounce-block qualifying bet and waitingPeriod re-evaluates`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
        // Same screen bounds for Bet and Cash Out (standard Aviator panel)
        val sharedBtnBounds = RectBounds(500, 980, 960, 1120)
        val betTarget = UiTarget("bet_btn", sharedBtnBounds, text = "Bet", isClickable = true)
        val cashOutTarget = UiTarget("cash_btn", sharedBtnBounds, text = "Cash Out", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", sharedBtnBounds, text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.BETTING_OPEN
        var currentRibbon = listOf(1.50, 2.20)
        var betAccepted = false
        var currentBalance = 5000.0
        val platform = ScriptedReliabilityPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = currentBalance,
                ribbonMultipliers = currentRibbon,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted && currentPhase == GamePhase.BETTING_OPEN) cancelTarget else null,
                cashOutButton = if (betAccepted && currentPhase == GamePhase.IN_FLIGHT) cashOutTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { x, _ ->
                if (currentPhase == GamePhase.BETTING_OPEN && x >= 450f) betAccepted = true
            }
        }
        val driver = AutoTouchDriver(platform)
        // Simulate Cash Out tap at sharedBtnBounds at t=1000ms
        val cashRes = driver.clickCashOutTarget(cashOutTarget)
        assertTrue(cashRes.isDispatched)
        // Immediately (200ms later, < 1500ms) a qualifying round Bet tap occurs on the same coordinates via BetSequence's "bet" group
        testScheduler.advanceTimeBy(200L)
        val betRes = driver.clickTarget(betTarget, allowDebounceSkip = true, debounceMs = 400L, debounceGroup = "bet")
        assertTrue("Cash Out click must NEVER debounce-block a qualifying Bet click", betRes.isDispatched)
        // Duplicate same-group bet tap within 150ms MUST still debounce-skip
        testScheduler.advanceTimeBy(150L)
        val dupBetRes = driver.clickTarget(betTarget, allowDebounceSkip = true, debounceMs = 400L, debounceGroup = "bet")
        assertFalse("Rapid duplicate Bet tap in same group must still debounce-skip", dupBetRes.isDispatched)

        // Verify waitingPeriodSeconds re-evaluates cleanly without needing a new crash record
        val patternEngine = PatternDetectionEngine()
        val t0 = 1_700_000_000_000L
        val stratWait = CustomPatternStrategy(
            id = 77L,
            name = "Custom Wait 3s",
            isEnabled = true,
            strategyGroup = StrategyGroup.MULTIPLIER_INTERVAL,
            strategyMode = StrategyMode.CUSTOM_CONDITION,
            waitingPeriodSeconds = 3
        ).withConditions(
            listOf(
                PatternCondition(
                    comparator = PatternComparator.LESS_THAN,
                    threshold = 2.00,
                    consecutiveRounds = 1
                )
            )
        )
        val rec = com.example.data.model.CrashRecord(
            id = 1L,
            gameId = "aviator",
            gameName = "Aviator",
            multiplier = 1.45,
            detectedColorHex = CrashColorCategory.Blue.defaultHex,
            colorCategory = CrashColorCategory.Blue,
            crashTimestamp = t0,
            hourStartTimestamp = t0,
            dedupKey = "aviator_wait_1"
        )
        val early = patternEngine.evaluateStrategiesOnCrashRecords(listOf(stratWait), listOf(rec), nowMs = t0 + 1_000L)
        assertTrue("Must not trigger before 3s waiting period elapses", early.events.none { it.notificationType == StrategyNotificationType.STRATEGY_REACHED })

        val ready = patternEngine.evaluateStrategiesOnCrashRecords(early.updatedStrategies, listOf(rec), nowMs = t0 + 3_200L)
        assertTrue(
            "Must trigger once 3s waiting period elapses even without new crash record",
            ready.events.any { it.notificationType == StrategyNotificationType.STRATEGY_REACHED }
        )

        // Full engine test verifying engine handles signal -> loss -> fast turnaround without losing next signal
        betAccepted = false
        platform.tapCoordinates.clear()
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 20.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )
            repo.saveCustomStrategy(
                CustomPatternStrategy(
                    name = "Single Blue < 2x",
                    isEnabled = true,
                    strategyGroup = StrategyGroup.COLOR_SEQUENCE,
                    strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
                    colorMatchDirection = ColorMatchDirection.HORIZONTAL,
                    colorSequenceCsv = CrashColorCategory.Blue.name
                )
            )
            engine.start()
            runCurrent()
            awaitEngineBaseline(engine, testScheduler)

            // Qualifying Blue crash -> bets 20.00
            testScheduler.advanceTimeBy(1_000L)
            currentRibbon = listOf(1.30, 1.50, 2.20)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals("Expected 1 Bet button tap after first signal", 1, platform.tapCoordinates.count { it.first >= 450f })

            // Confirm stake deduction -> loss at 1.40x (doubles to 40.00 AND triggers fresh Blue signal)
            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 4980.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            betAccepted = false
            testScheduler.advanceTimeBy(200L) // Very fast round turnaround < 1500ms
            currentPhase = GamePhase.BETTING_OPEN
            currentRibbon = listOf(1.40, 1.30, 1.50)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals("Fast turnaround qualifying signal must dispatch second bet", 2, platform.tapCoordinates.count { it.first >= 450f })
            assertEquals(listOf("20.00", "40.00"), platform.setTextHistory)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `martingale advances across consecutive losses and preserves recovery through timeouts missed taps and pause resume until verified balance win`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "20.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(2.40, 3.10)
        var currentBalance = 5000.0
        var betAccepted = false
        var acceptOnTap = true
        var betBtnEnabled = true

        val platform = ScriptedReliabilityPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = currentBalance,
                ribbonMultipliers = currentRibbon,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget.copy(isEnabled = betBtnEnabled),
                cancelButton = if (betAccepted && currentPhase == GamePhase.BETTING_OPEN) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { x, _ ->
                if (acceptOnTap && x >= 450f) {
                    betAccepted = true
                }
            }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 20.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 6,
                    bettingMode = BettingMode.BET_EVERY_ROUND,
                    gameAutoCashOutEnabled = true,
                    gameAutoCashOutTarget = 2.0
                ).normalized()
            )

            engine.start()
            runCurrent()
            awaitEngineBaseline(engine, testScheduler)

            // Loss #1: 20.00 -> settles loss -> 40.00
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(4_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertTrue(engine.hasActiveBetLock())

            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 4980.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            betAccepted = false
            testScheduler.advanceTimeBy(3_000L)
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.20, 2.40, 3.10)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(40.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(20.0, engine.state.value.recoveryDeficit, 0.01)

            // Loss #2: 40.00 -> settles loss -> 80.00
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(2_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertTrue(engine.hasActiveBetLock())

            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 4940.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            betAccepted = false
            testScheduler.advanceTimeBy(3_000L)
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.35, 1.20, 2.40)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(80.0, engine.state.value.currentStake, 0.01)
            assertEquals(2, engine.state.value.consecutiveLosses)
            assertEquals(60.0, engine.state.value.recoveryDeficit, 0.01)

            // Missed tap (Bet button temporarily disabled before tap) -> MUST NOT reset or advance recovery!
            betBtnEnabled = false
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(2_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertFalse(engine.hasActiveBetLock())
            assertEquals(80.0, engine.state.value.currentStake, 0.01)
            assertEquals(2, engine.state.value.consecutiveLosses)

            // Re-enable in same round -> signal was not consumed on missed tap -> dispatches bet 80.00,
            // but tap fails / stage-out before acceptance ("bet timeout" -> IN_FLIGHT without cancel/balance deduction)
            betBtnEnabled = true
            acceptOnTap = false
            platform.failNextGestureTap = true
            testScheduler.advanceTimeBy(1_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(80.0, engine.state.value.currentStake, 0.01)
            assertEquals(2, engine.state.value.consecutiveLosses)

            // Bet timeout (stage out: tap dispatches, then phase goes IN_FLIGHT without acceptance -> TAP_UNCERTAIN)
            currentPhase = GamePhase.BETTING_OPEN
            currentRibbon = listOf(1.60, 1.35, 1.20)
            testScheduler.advanceTimeBy(3_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            // Engine holds stake 80.00 and deficit 60.00, does NOT reset
            assertEquals(80.0, engine.state.value.currentStake, 0.01)
            assertEquals(2, engine.state.value.consecutiveLosses)
            assertEquals(60.0, engine.state.value.recoveryDeficit, 0.01)

            // Round crashes without balance deduction -> TAP_UNCERTAIN remains unverified (no assumed loss or win)
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.45, 1.60, 1.35)
            testScheduler.advanceTimeBy(3_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(80.0, engine.state.value.currentStake, 0.01)
            assertEquals(2, engine.state.value.consecutiveLosses)

            // Pause & resume via syncStakeWithConfig / stop / start -> recovery stake MUST survive
            engine.stop("user paused")
            runCurrent()
            engine.syncStakeWithConfig(resetProgression = false)
            runCurrent()
            engine.start()
            runCurrent()
            awaitEngineBaseline(engine, testScheduler)
            assertEquals(80.0, engine.state.value.currentStake, 0.01)
            assertEquals(2, engine.state.value.consecutiveLosses)
            assertEquals(60.0, engine.state.value.recoveryDeficit, 0.01)

            // New round confirms real 80.00 bet (balance deducts 4940 -> 4860)
            acceptOnTap = true
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(2_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertTrue(engine.hasActiveBetLock())

            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 4860.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            // REQ 3 CHECK: Round crashes at 3.50x (> 2.00x target!), BUT balance STILL shows 4860.0 (stake deducted, NO payout reflected yet).
            // Must NOT assume a win or reset Martingale recovery!
            betAccepted = false
            testScheduler.advanceTimeBy(3_000L)
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(3.50, 1.45, 1.60)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals("Recovery stake MUST NOT reset before balance payout is reflected", 80.0, engine.state.value.currentStake, 0.01)
            assertEquals("Loss count MUST NOT reset before payout verification", 2, engine.state.value.consecutiveLosses)
            assertEquals("Profit must not reflect unverified win", -60.0, repo.getTodayProfit(), 0.01)

            // Next scan reflects the genuine payout (+160 on 80 stake -> balance 4860 + 160 = 5020, net +80 recovers 60 deficit -> +20 profit)
            testScheduler.advanceTimeBy(600L)
            currentPhase = GamePhase.BETTING_OPEN
            currentBalance = 5020.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals("Verified payout must reset Martingale to base stake", 20.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)
            assertEquals(0.0, engine.state.value.recoveryDeficit, 0.01)
            assertEquals("Today profit must reflect exact -20 -40 +80 = +20", 20.0, repo.getTodayProfit(), 0.01)

            val history = repo.getRecentRounds()
            assertEquals(3, history.count { it.won != null })
            assertEquals(2, history.count { it.won == false })
            assertEquals(1, history.count { it.won == true })

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `live strategy is not blocked by non-live strategy and TAP_UNCERTAIN plus UNREADABLE balance gating prevent false bets or wins`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(12.00, 3.10)
        var currentBalance = 5000.0
        var betAccepted = false
        var confirmOnTap = false // First tap produces TAP_UNCERTAIN

        val platform = ScriptedReliabilityPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = currentBalance,
                ribbonMultipliers = currentRibbon,
                autoCashOutState = SwitchState.UNREADABLE,
                autoCashOutTarget = null,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted && currentPhase == GamePhase.BETTING_OPEN) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { x, _ ->
                if (confirmOnTap && x >= 450f) betAccepted = true
            }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.ADD,
                    addAmount = 25.0,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.USE_STRATEGY_RULES,
                    continuousRecoveryPinkAbove10x = false
                ).normalized()
            )
            // Pre-existing historical Pink crash before engine start (could produce non-live event if evaluated)
            val preTs = System.currentTimeMillis() - 60_000L
            repo.insertConfirmedCrashIfAbsent(
                crashRecord = com.example.data.model.CrashRecord(
                    gameId = "aviator",
                    gameName = "Aviator",
                    multiplier = 12.00,
                    detectedColorHex = CrashColorCategory.Pink.defaultHex,
                    colorCategory = CrashColorCategory.Pink,
                    crashTimestamp = preTs,
                    hourStartTimestamp = com.example.data.model.CalendarHourUtils.hourStartFor(preTs),
                    dedupKey = "pre_pink_1"
                ),
                multiplierRecord = com.example.data.model.MultiplierRecord(
                    gameId = "aviator",
                    multiplier = 12.00,
                    crashTimestamp = preTs,
                    observationTimestampMs = preTs,
                    platform = "Aviator",
                    dedupKey = "pre_pink_1"
                )
            )
            // Strategy 1 (historical 12.00x already present, low sortOrder) + Strategy 2 (Blue < 2x triggered live)
            repo.saveCustomStrategy(
                CustomPatternStrategy(
                    name = "Historical Pink",
                    isEnabled = true,
                    sortOrder = 0,
                    strategyGroup = StrategyGroup.COLOR_SEQUENCE,
                    strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
                    colorMatchDirection = ColorMatchDirection.HORIZONTAL,
                    colorSequenceCsv = CrashColorCategory.Pink.name
                )
            )
            repo.saveCustomStrategy(
                CustomPatternStrategy(
                    name = "Live Blue",
                    isEnabled = true,
                    sortOrder = 1,
                    strategyGroup = StrategyGroup.COLOR_SEQUENCE,
                    strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
                    colorMatchDirection = ColorMatchDirection.HORIZONTAL,
                    colorSequenceCsv = CrashColorCategory.Blue.name
                )
            )

            engine.start()
            runCurrent()
            awaitEngineBaseline(engine, testScheduler)

            // Live Blue crash 1.40x arrives: Historical Pink must NOT block Live Blue!
            // Tap dispatches -> TAP_UNCERTAIN (confirmOnTap = false)
            currentPhase = GamePhase.BETTING_OPEN
            currentRibbon = listOf(1.40, 12.00, 3.10)
            testScheduler.advanceTimeBy(2_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals("Live Blue signal must dispatch 1 bet", 1, platform.tapCoordinates.count { it.first >= 450f })

            // Round transitions without new crash -> consumed TAP_UNCERTAIN signal must NOT fire a 2nd bet for the same Blue crash
            currentPhase = GamePhase.IN_FLIGHT
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(2_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals("Same signal must never re-fire after TAP_UNCERTAIN", 1, platform.tapCoordinates.count { it.first >= 450f })

            // Now confirm a real bet on a fresh Blue signal (1.30x) and lose -> ADD advances 50 -> 75
            confirmOnTap = true
            currentRibbon = listOf(1.30, 1.40, 12.00)
            testScheduler.advanceTimeBy(2_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(2, platform.tapCoordinates.count { it.first >= 450f })

            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 4950.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            betAccepted = false
            testScheduler.advanceTimeBy(3_000L)
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.25, 1.30, 1.40) // Blue crash -> loss, advances 50 + 25 = 75, AND triggers Blue again!
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(75.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            // Next Blue round bets 75.00; deducts 4950 -> 4875
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(2_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertTrue(engine.hasActiveBetLock())

            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 4875.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            // Crash at 3.20x (> 2.00x) with SwitchState.UNREADABLE and balance STILL 4875.0 (stake missing, no payout reflected)
            // MUST NOT assume a win or reset recovery!
            betAccepted = false
            testScheduler.advanceTimeBy(3_000L)
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(3.20, 1.25, 1.30)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals("UNREADABLE state with unrefunded stake must NOT reset stake", 75.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            // Once balance payout arrives (4875 + 150 = 5025, net +75 recovers 50 deficit -> +25 total profit), win settles & resets to 50.0
            testScheduler.advanceTimeBy(600L)
            currentPhase = GamePhase.BETTING_OPEN
            currentBalance = 5025.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(50.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)
            assertEquals(25.0, repo.getTodayProfit(), 0.01)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `after consecutive wins, subsequent losses still double reliably despite delayed crash read, missing autoCashOutTarget, or prior pending bet`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "20.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(2.40, 3.10)
        var currentBalance = 5000.0
        var currentAutoState = SwitchState.ON
        var currentAutoTarget: Double? = 2.0
        var betAccepted = false
        var confirmOnTap = true

        val platform = ScriptedReliabilityPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = currentBalance,
                ribbonMultipliers = currentRibbon,
                autoCashOutState = currentAutoState,
                autoCashOutTarget = currentAutoTarget,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted && currentPhase == GamePhase.BETTING_OPEN) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { x, _ ->
                if (confirmOnTap && x >= 450f) betAccepted = true
            }
        }

        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 20.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.BET_EVERY_ROUND,
                    gameAutoCashOutEnabled = true,
                    gameAutoCashOutTarget = 2.0
                ).normalized()
            )
            engine.start()
            runCurrent()
            awaitEngineBaseline(engine, testScheduler)

            // 1. Initial loss -> doubles 20 -> 40 -> wins 40 -> resets to 20
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(2_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 4980.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            betAccepted = false
            testScheduler.advanceTimeBy(2_500L)
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.25, 2.40, 3.10)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(40.0, engine.state.value.currentStake, 0.01)

            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1_500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 4940.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            betAccepted = false
            testScheduler.advanceTimeBy(3_000L)
            currentPhase = GamePhase.CRASHED
            currentBalance = 5020.0
            currentRibbon = listOf(2.80, 1.25, 2.40)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)

            // 2. Consecutive wins (Win #1 at 20.00, Win #2 with lagged payout at CRASHED then credited at BETTING_OPEN)
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1_500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 5000.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            betAccepted = false
            testScheduler.advanceTimeBy(3_000L)
            currentPhase = GamePhase.CRASHED
            currentBalance = 5040.0
            currentRibbon = listOf(2.50, 2.80, 1.25)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(20.0, engine.state.value.currentStake, 0.01)

            // Win #2: CRASHED sees balance 5020 (lagged), then BETTING_OPEN reflects 5060
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1_500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 5020.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            betAccepted = false
            testScheduler.advanceTimeBy(3_000L)
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(3.10, 2.50, 2.80)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            currentPhase = GamePhase.BETTING_OPEN
            currentBalance = 5060.0
            testScheduler.advanceTimeBy(400L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)

            // Bet from that BETTING_OPEN scan is now active (20.00): enters flight, balance deducts to 5040
            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 5040.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            // 3. LOSS with DELAYED CRASH READ: game jumps to BETTING_OPEN BEFORE ribbon updates with 1.30x!
            // Engine MUST NOT place an undoubled 20.00 bet on Frame 1; once 1.30x arrives 400ms later,
            // it MUST settle the loss and place the next bet at DOUBLED 40.00!
            val betTapsBeforeDelayedCrash = platform.tapCoordinates.count { it.first >= 450f }
            betAccepted = false
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(2_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(
                "Must hold next auto-bet briefly while awaiting delayed crash read",
                betTapsBeforeDelayedCrash,
                platform.tapCoordinates.count { it.first >= 450f }
            )

            testScheduler.advanceTimeBy(400L)
            currentRibbon = listOf(1.30, 3.10, 2.50)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(40.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(
                "Expected doubled 40.00 bet after delayed crash settled",
                betTapsBeforeDelayedCrash + 1,
                platform.tapCoordinates.count { it.first >= 450f }
            )
            assertEquals("40.00", platform.setTextHistory.last())

            // Win that 40.00 recovery -> resets to 20.00
            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 5000.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            betAccepted = false
            testScheduler.advanceTimeBy(3_000L)
            currentPhase = GamePhase.CRASHED
            currentBalance = 5080.0
            currentRibbon = listOf(2.30, 1.30, 3.10)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)

            // 4. Introduce an unrelated older TAP_UNCERTAIN pending bet + SwitchState.ON with autoCashOutTarget=null (OCR missed target)
            confirmOnTap = false
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(2_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            currentPhase = GamePhase.IN_FLIGHT
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.90, 2.30, 1.30)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            // Confirm next bet (20.00) while previous unverified pending bet is still open AND autoCashOutTarget == null
            confirmOnTap = true
            currentAutoState = SwitchState.ON
            currentAutoTarget = null
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(2_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            // Lose at 1.45x with balance deducted 5080 -> 5060 and autoCashOutTarget=null -> MUST verify loss & double to 40.00!
            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 5060.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            betAccepted = false
            testScheduler.advanceTimeBy(2_000L)
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.45, 1.90, 2.30)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals("Loss with ON switch + null target + pending queue must double to 40.00", 40.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            // Open round -> bets 40.00, wins at 2.40x -> resets to 20.00
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(2_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals("40.00", platform.setTextHistory.last())
            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 5020.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            betAccepted = false
            testScheduler.advanceTimeBy(3_000L)
            currentPhase = GamePhase.CRASHED
            currentBalance = 5100.0
            currentRibbon = listOf(2.40, 1.45, 1.90)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)

            // 5. Lose AGAIN with autoCashOutTarget=null -> MUST double to 40.00 again!
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(2_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 5080.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            betAccepted = false
            testScheduler.advanceTimeBy(2_000L)
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.18, 2.40, 1.45)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals("Repeated loss after winning must ALSO double to 40.00", 40.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `BetSequence runs non-skipped OCR check before concluding stageOutInFlight at poll 2`() = runTest {
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "20.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cashOutTarget = UiTarget("cash_btn", RectBounds(500, 980, 960, 1120), text = "Cash Out", isClickable = true)

        var currentPhase = GamePhase.BETTING_OPEN
        var currentBalance = 5000.0
        var ocrSawCashOut = false
        var ocrEnricherCallsWithOcr = 0

        val platform = ScriptedReliabilityPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = if (ocrSawCashOut) null else currentBalance,
                stakeField = stakeTarget,
                betButton = if (currentPhase == GamePhase.BETTING_OPEN) betTarget else null,
                // Accessibility cannot see Cash Out button on canvas; only OCR provides Cash Out & new balance
                cashOutButton = null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { _, _ ->
                // Game immediately enters IN_FLIGHT right after tap
                currentPhase = GamePhase.IN_FLIGHT
                ocrSawCashOut = true
                currentBalance = 4980.0
            }
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        val driver = AutoTouchDriver(platform)
        val scheduler = ScanScheduler(
            platform = platform,
            scanDispatcher = dispatcher,
            timeProvider = { testScheduler.currentTime },
            ocrEnricher = { base ->
                ocrEnricherCallsWithOcr++
                if (ocrSawCashOut) {
                    base.copy(cashOutButton = cashOutTarget, balance = currentBalance)
                } else {
                    base
                }
            }
        )
        val seq = com.example.data.engine.BetSequence(driver, scheduler, timeProvider = { testScheduler.currentTime })
        val res = seq.execute(
            config = StrategyConfig(baseStake = 20.0).normalized(),
            stake = 20.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = com.example.data.engine.StrategyDecision(true, "Test", "ok")
        )

        assertTrue("OCR re-check must confirm accepted bet instead of false stageOutInFlight: ${res.reason}", res.confirmed)
        assertTrue(res.placed)
        assertTrue(ocrEnricherCallsWithOcr >= 1)
    }
}
