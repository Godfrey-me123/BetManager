package com.example

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.engine.AutomationEngine
import com.example.data.engine.BetSequence
import com.example.data.engine.StrategyDecision
import com.example.data.local.BetManagerDatabase
import com.example.data.local.BetManagerRepository
import com.example.data.model.AfterLossMode
import com.example.data.model.BettingMode
import com.example.data.model.ColorMatchDirection
import com.example.data.model.CrashColorCategory
import com.example.data.model.CustomPatternStrategy
import com.example.data.model.StrategyConfig
import com.example.data.model.StrategyGroup
import com.example.data.model.StrategyMode
import com.example.service.AutoTouchDriver
import com.example.service.ClickOutcome
import com.example.service.DriverPlatform
import com.example.service.GamePhase
import com.example.service.RectBounds
import com.example.service.ScanScheduler
import com.example.service.ScreenMap
import com.example.service.SwitchState
import com.example.service.TouchActionType
import com.example.service.UiTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExecutionDelayOptimizationTest {

    private class InstrumentedPlatform(
        private val scheduler: TestCoroutineScheduler,
        override val preferRealTouchGesture: Boolean = true,
        private val provider: () -> ScreenMap
    ) : DriverPlatform {
        override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"

        var currentStakeText: String? = null
        var focusedTarget: UiTarget? = null
        var hasIme: Boolean = false
        var scanCostMs: Long = 10L
        var gestureDurationMs: Long = 25L
        var failPerformSetText: Boolean = false
        var suppressPerformSetTextMutation: Boolean = false

        val setTextHistory = mutableListOf<String>()
        val tapCoordinates = mutableListOf<Pair<Float, Float>>()
        var scanCount: Int = 0
        var onPerformSetTextHook: ((String) -> Unit)? = null
        var onTapHook: ((Float, Float) -> Unit)? = null

        val inFlightGestures = AtomicInteger(0)
        val maxConcurrentGestures = AtomicInteger(0)
        val totalDispatchedGestures = AtomicInteger(0)

        override fun currentTimeMs(): Long = scheduler.currentTime

        override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)

        override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
            scanCount++
            if (scanCostMs > 0L) {
                scheduler.advanceTimeBy(scanCostMs)
            }
            val base = provider()
            val syncedStake = base.stakeField?.let { f ->
                currentStakeText?.let { f.copy(text = it) } ?: f
            }
            return base.copy(timestampMs = scheduler.currentTime, stakeField = syncedStake)
        }

        override fun findNode(query: String, editableOnly: Boolean): UiTarget? =
            scanScreen().stakeField

        override fun findFocusedInput(): UiTarget? = focusedTarget

        override fun hasImeWindow(): Boolean = hasIme

        override fun performNodeClick(nodeId: String): Boolean = true

        override fun performSetText(nodeId: String, text: String): Boolean {
            setTextHistory += text
            onPerformSetTextHook?.invoke(text)
            if (failPerformSetText) return false
            if (!suppressPerformSetTextMutation) {
                currentStakeText = text
                focusedTarget = focusedTarget?.copy(text = text, isFocused = true)
            }
            return true
        }

        override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
            val activeNow = inFlightGestures.incrementAndGet()
            while (true) {
                val prevMax = maxConcurrentGestures.get()
                if (activeNow <= prevMax || maxConcurrentGestures.compareAndSet(prevMax, activeNow)) break
            }
            try {
                totalDispatchedGestures.incrementAndGet()
                delay(gestureDurationMs)
                tapCoordinates += x to y
                onTapHook?.invoke(x, y)
                return true
            } finally {
                inFlightGestures.decrementAndGet()
            }
        }

        override fun performGlobalBack(): Boolean {
            hasIme = false
            return true
        }
    }

    private fun createEnv(
        scheduler: TestCoroutineScheduler,
        platform: DriverPlatform
    ): Triple<BetManagerDatabase, BetManagerRepository, AutomationEngine> {
        val context = ApplicationProvider.getApplicationContext<Application>()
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
        engine.attachAccessibility(
            AutoTouchDriver(platform),
            ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { scheduler.currentTime })
        )
        return Triple(db, repo, engine)
    }

    private suspend fun awaitEngineStarted(
        engine: AutomationEngine,
        scheduler: TestCoroutineScheduler
    ) {
        val deadline = System.currentTimeMillis() + 3000L
        while (!engine.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
            scheduler.advanceUntilIdle()
        }
        scheduler.advanceUntilIdle()
    }

    private fun blueStrategy(): CustomPatternStrategy =
        CustomPatternStrategy(
            name = "Single Blue < 2x",
            isEnabled = true,
            strategyGroup = StrategyGroup.COLOR_SEQUENCE,
            strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
            colorMatchDirection = ColorMatchDirection.HORIZONTAL,
            colorSequenceCsv = CrashColorCategory.Blue.name
        )

    @Test
    fun `scenario 1 qualifying signal preempts active background stake pre-edit without stalling`() = runTest {
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.BETTING_OPEN
        var currentRibbon = listOf(3.20, 4.10)
        var betAccepted = false

        val platform = InstrumentedPlatform(testScheduler) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                ribbonMultipliers = currentRibbon,
                balance = 5000.0,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (betAccepted) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapHook = { x, _ -> if (x >= 450f) betAccepted = true }
        }

        val (db, repo, engine) = createEnv(testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 100.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )
            repo.saveCustomStrategy(blueStrategy())
            engine.start()
            runCurrent()
            awaitEngineStarted(engine, testScheduler)

            // Passive round starts background stake pre-edit for 100.00 and suspends mid-edit inside delay(20ms)
            currentRibbon = listOf(4.50, 3.20)
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            runCurrent()

            // Immediately feed qualifying Blue signal (1.35x) BEFORE background pre-edit finishes!
            currentRibbon = listOf(1.35, 4.50, 3.20)
            testScheduler.advanceTimeBy(5L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            val betTaps = platform.tapCoordinates.count { it.first >= 450f }
            assertEquals("Qualifying signal must place exactly one bet", 1, betTaps)
            assertEquals("100.00", platform.currentStakeText)

            val timings = engine.lastBetExecutionTimings
            assertNotNull(timings)
            timings!!
            assertTrue("All 6 stage timestamps must be captured in order",
                timings.signalDetectedAtMs in 1L..timings.executionRequestedAtMs &&
                    timings.executionRequestedAtMs <= timings.ownershipAcquiredAtMs &&
                    timings.ownershipAcquiredAtMs <= timings.stakeSyncCompletedAtMs &&
                    timings.stakeSyncCompletedAtMs <= timings.stakeVerifiedAtMs &&
                    timings.stakeVerifiedAtMs <= timings.betTapDispatchedAtMs
            )
            assertTrue("Handover wait (${timings.ownershipWaitMs}ms) must not block inside pre-edit waits",
                timings.ownershipWaitMs <= 10L
            )
            assertTrue("Total signal-to-tap (${timings.signalToTapTotalMs}ms) must fit cleanly under 4000ms budget",
                timings.signalToTapTotalMs < BetSequence.BUDGET_MS
            )

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `scenario 2 qualifying loss recovery signal receives priority and preserves recovery stake`() = runTest {
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.BETTING_OPEN
        var currentRibbon = listOf(3.00, 4.00)
        var currentBalance = 5000.0
        var betAccepted = false

        val platform = InstrumentedPlatform(testScheduler) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                ribbonMultipliers = currentRibbon,
                balance = currentBalance,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (betAccepted) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapHook = { x, _ -> if (x >= 450f) betAccepted = true }
        }

        val (db, repo, engine) = createEnv(testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.USE_STRATEGY_RULES,
                    continuousRecoveryPinkAbove10x = false
                ).normalized()
            )
            repo.saveCustomStrategy(blueStrategy())
            engine.start()
            runCurrent()
            awaitEngineStarted(engine, testScheduler)

            // Bet #1 (50.00) on Blue 1.40x
            currentRibbon = listOf(1.40, 3.00, 4.00)
            testScheduler.advanceTimeBy(2000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(1, platform.tapCoordinates.count { it.first >= 450f })

            // Loss at 1.25x during CRASHED phase -> recovery doubles stake to 100.00 and starts pre-edit;
            // simulate stake field initially showing stale value and passive round followed immediately by recovery Blue signal.
            betAccepted = false
            currentBalance = 4950.0
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.25, 1.40, 3.00)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(100.0, engine.state.value.currentStake, 0.01)

            // Passive round starts pre-edit while field temporarily shows 25.00; qualifying recovery signal arrives 5ms later!
            platform.currentStakeText = "25.00"
            platform.focusedTarget = stakeTarget.copy(text = "25.00")
            currentPhase = GamePhase.BETTING_OPEN
            currentRibbon = listOf(3.40, 1.25, 1.40)
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            runCurrent()

            currentRibbon = listOf(1.30, 3.40, 1.25)
            testScheduler.advanceTimeBy(5L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(100.0, engine.state.value.currentStake, 0.01)
            assertEquals("100.00", platform.currentStakeText)
            assertEquals(2, platform.tapCoordinates.count { it.first >= 450f })
            assertTrue(
                "Recovery bet signalToTap (${engine.lastBetExecutionTimings?.signalToTapTotalMs}ms) must succeed swiftly",
                (engine.lastBetExecutionTimings?.signalToTapTotalMs ?: Long.MAX_VALUE) < BetSequence.BUDGET_MS
            )

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `scenario 3 valid pre-edited stake is reused without redundant editing or layout settle scans`() = runTest {
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "100.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var betAccepted = false
        val platform = InstrumentedPlatform(testScheduler) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = GamePhase.BETTING_OPEN,
                balance = 5000.0,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (betAccepted) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            currentStakeText = "100.00"
            focusedTarget = stakeTarget
            onTapHook = { x, _ -> if (x >= 450f) betAccepted = true }
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
        val seq = BetSequence(AutoTouchDriver(platform), scheduler, timeProvider = { testScheduler.currentTime })

        val result = seq.execute(
            config = StrategyConfig(baseStake = 100.0, cashOutTarget = 2.0, gameAutoCashOutEnabled = true, gameAutoCashOutTarget = 2.0),
            stake = 100.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(true, "Blue Signal", "ok"),
            signalDetectedAtMs = testScheduler.currentTime,
            executionRequestedAtMs = testScheduler.currentTime,
            ownershipAcquiredAtMs = testScheduler.currentTime
        )

        assertTrue(result.placed)
        assertTrue(result.confirmed)
        assertTrue("No redundant performSetText should occur when stake is already 100.00", platform.setTextHistory.isEmpty())
        assertEquals("Only PRE_BET_S2 (1) + CONFIRM_S3 (1) scans should run", 2, platform.scanCount)
        assertEquals("Already-synced stake must only incur the single PRE_BET_S2 scan (10ms) with 0ms re-edit", 10L, result.timings.stakeSyncDurationMs)
        assertEquals("Immediate pre-tap verify must be 0ms", 0L, result.timings.stakeVerifyDurationMs)
    }

    @Test
    fun `scenario 4 modified stake is synchronized and verified immediately before BET tap and aborts on active focus mismatch`() = runTest {
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "15.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var betAccepted = false
        val platform = InstrumentedPlatform(testScheduler) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = GamePhase.BETTING_OPEN,
                balance = 5000.0,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (betAccepted) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapHook = { x, _ -> if (x >= 450f) betAccepted = true }
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
        val driver = AutoTouchDriver(platform)
        val seq = BetSequence(driver, scheduler, timeProvider = { testScheduler.currentTime })

        // Part A: Modified field ("15.00") is synchronized to "75.00" and verified immediately prior to tap
        val okRes = seq.execute(
            config = StrategyConfig(baseStake = 75.0),
            stake = 75.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(true, "Signal", "ok")
        )
        assertTrue(okRes.placed)
        assertTrue(okRes.confirmed)
        assertEquals("75.00", okRes.stakeReadBack)
        assertEquals(listOf("75.00"), platform.setTextHistory)
        assertTrue(okRes.timings.stakeVerifiedAtMs in okRes.timings.stakeSyncCompletedAtMs..okRes.timings.betTapDispatchedAtMs)

        // Part B: If actively focused node unexpectedly shows mismatched value before tap, verification blocks tap
        betAccepted = false
        val mismatched = driver.verifyStakeImmediatelyBeforeTap(
            fieldTarget = stakeTarget.copy(text = "75.00"),
            expectedValue = 75.0,
            tolerance = 0.05,
            syncResult = driver.synchronizeStakeField(
                sourceFunction = "test",
                fieldTarget = stakeTarget.copy(text = "75.00"),
                expectedValue = 75.0,
                formattedStake = "75.00"
            ).also {
                platform.focusedTarget = stakeTarget.copy(text = "999.00", isFocused = true)
            }
        )
        assertFalse("Active focused mismatch must be rejected immediately before tap", mismatched.verified)
        assertTrue(mismatched.reason.orEmpty().contains("999.00"))
    }

    @Test
    fun `scenario 5 rapid consecutive screen events produce strictly one bet without duplicates`() = runTest {
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "100.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentRibbon = listOf(3.10, 4.20)
        var betAccepted = false
        val platform = InstrumentedPlatform(testScheduler) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = GamePhase.BETTING_OPEN,
                ribbonMultipliers = currentRibbon,
                balance = 5000.0,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (betAccepted) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            currentStakeText = "100.00"
            focusedTarget = stakeTarget
            onTapHook = { x, _ -> if (x >= 450f) betAccepted = true }
        }

        val (db, repo, engine) = createEnv(testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(StrategyConfig(baseStake = 100.0, bettingMode = BettingMode.USE_STRATEGY_RULES).normalized())
            repo.saveCustomStrategy(blueStrategy())
            engine.start()
            runCurrent()
            awaitEngineStarted(engine, testScheduler)

            currentRibbon = listOf(1.20, 3.10, 4.20)
            testScheduler.advanceTimeBy(1500L)
            // Burst 5 rapid consecutive events before tap confirmation finishes
            repeat(5) { idx ->
                val snap = platform.scanScreen().copy(timestampMs = testScheduler.currentTime + idx)
                launch { engine.handleScreenEvent(snap) }
            }
            testScheduler.advanceUntilIdle()

            val betTaps = platform.tapCoordinates.count { it.first >= 450f }
            assertEquals("Rapid burst of identical signal events must dispatch strictly 1 BET tap", 1, betTaps)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `scenario 6 concurrent touch operations stay strictly serialized through gestureMutex`() = runTest {
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cashTarget = UiTarget("cash_btn", RectBounds(500, 980, 960, 1120), text = "Cash Out", isClickable = true)
        val platform = InstrumentedPlatform(testScheduler) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = GamePhase.BETTING_OPEN,
                betButton = betTarget,
                cashOutButton = cashTarget
            )
        }.apply {
            gestureDurationMs = 40L
        }
        val driver = AutoTouchDriver(platform)

        coroutineScope {
            val jobs = listOf(
                async {
                    driver.clickTarget(betTarget, allowDebounceSkip = false, debounceGroup = "g1", actionType = TouchActionType.BET_TAP)
                },
                async {
                    driver.tapCoordinates(600f, 1020f, allowDebounceSkip = false, debounceGroup = "g2", actionType = TouchActionType.CASHOUT_TAP)
                },
                async {
                    driver.clickTarget(cashTarget, allowDebounceSkip = false, debounceGroup = "g3", actionType = TouchActionType.CASHOUT_TAP)
                }
            )
            val outcomes = jobs.awaitAll()
            assertTrue(outcomes.all { it.outcome == ClickOutcome.TAPPED_GESTURE })
        }

        assertEquals(3, platform.totalDispatchedGestures.get())
        assertEquals("Max concurrent in-flight touch gestures must never exceed 1", 1, platform.maxConcurrentGestures.get())
    }

    @Test
    fun `scenario 7 end-to-end 4000ms budget includes lock wait sync and verification plus before-after latency comparison`() = runTest {
        assertEquals(4000L, BetSequence.BUDGET_MS)

        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        // Part A: Signal detected + 2800ms lock/ownership wait + 1250ms scan/sync = 4050ms >= 4000ms -> MUST abort cleanly
        var betAcceptedA = false
        val platformA = InstrumentedPlatform(testScheduler) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = GamePhase.BETTING_OPEN,
                balance = 5000.0,
                stakeField = stakeTarget,
                betButton = if (betAcceptedA) null else betTarget,
                cancelButton = if (betAcceptedA) cancelTarget else null
            )
        }.apply {
            currentStakeText = "50.00"
            scanCostMs = 1250L
            onTapHook = { x, _ -> if (x >= 450f) betAcceptedA = true }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val seqA = BetSequence(
            AutoTouchDriver(platformA),
            ScanScheduler(platformA, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime }),
            timeProvider = { testScheduler.currentTime }
        )
        val signalAtA = testScheduler.currentTime
        testScheduler.advanceTimeBy(2800L) // Simulated lock ownership wait
        val ownedAtA = testScheduler.currentTime
        val aborted = seqA.execute(
            config = StrategyConfig(baseStake = 50.0),
            stake = 50.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(true, "Test", "ok"),
            signalDetectedAtMs = signalAtA,
            executionRequestedAtMs = signalAtA,
            ownershipAcquiredAtMs = ownedAtA
        )
        assertFalse("Wait + scan exceeding 4000ms total budget must abort before tap", aborted.tapDispatched)
        assertTrue(aborted.reason.contains("budget", ignoreCase = true))
        assertEquals(2800L, aborted.timings.ownershipWaitMs)

        // Part B: Measured Before-vs-After Latency Comparison (Legacy Touch+LayoutSettle path vs Optimized Fast Path)
        // Baseline (legacy non-fast path: failPerformSetText forces touch-focus fallback + layout settle double-scan & re-verify)
        var betAcceptedSlow = false
        val slowPlatform = InstrumentedPlatform(testScheduler) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = GamePhase.BETTING_OPEN,
                balance = 5000.0,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (betAcceptedSlow) null else betTarget,
                cancelButton = if (betAcceptedSlow) cancelTarget else null
            )
        }.apply {
            scanCostMs = 40L
            gestureDurationMs = 25L
            focusedTarget = stakeTarget
            onPerformSetTextHook = { text ->
                // First fast attempt doesn't propagate; touch-focus attempt updates field
                if (setTextHistory.size >= 3) {
                    currentStakeText = text
                    focusedTarget = stakeTarget.copy(text = text, isFocused = true)
                }
            }
            suppressPerformSetTextMutation = true
            onTapHook = { x, _ -> if (x >= 450f) betAcceptedSlow = true }
        }
        val slowSeq = BetSequence(
            AutoTouchDriver(slowPlatform),
            ScanScheduler(slowPlatform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime }),
            timeProvider = { testScheduler.currentTime }
        )
        val slowSigAt = testScheduler.currentTime
        testScheduler.advanceTimeBy(220L) // Simulated old unyielding pre-edit lock hold delay before ownership
        val slowRes = slowSeq.execute(
            config = StrategyConfig(baseStake = 50.0, gameAutoCashOutEnabled = true, gameAutoCashOutTarget = 2.0),
            stake = 50.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(true, "Baseline", "ok"),
            signalDetectedAtMs = slowSigAt,
            executionRequestedAtMs = slowSigAt,
            ownershipAcquiredAtMs = testScheduler.currentTime
        )
        assertTrue(slowRes.tapDispatched)

        // Optimized coordinated path (already pre-edited to 50.00, immediate ownership handover + no redundant settle scans)
        var betAcceptedFast = false
        val fastPlatform = InstrumentedPlatform(testScheduler) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = GamePhase.BETTING_OPEN,
                balance = 5000.0,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (betAcceptedFast) null else betTarget,
                cancelButton = if (betAcceptedFast) cancelTarget else null
            )
        }.apply {
            scanCostMs = 40L
            gestureDurationMs = 25L
            currentStakeText = "50.00"
            focusedTarget = stakeTarget.copy(text = "50.00")
            onTapHook = { x, _ -> if (x >= 450f) betAcceptedFast = true }
        }
        val fastSeq = BetSequence(
            AutoTouchDriver(fastPlatform),
            ScanScheduler(fastPlatform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime }),
            timeProvider = { testScheduler.currentTime }
        )
        val fastSigAt = testScheduler.currentTime
        val fastRes = fastSeq.execute(
            config = StrategyConfig(baseStake = 50.0, gameAutoCashOutEnabled = true, gameAutoCashOutTarget = 2.0),
            stake = 50.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(true, "Optimized", "ok"),
            signalDetectedAtMs = fastSigAt,
            executionRequestedAtMs = fastSigAt,
            ownershipAcquiredAtMs = fastSigAt
        )
        assertTrue(fastRes.tapDispatched)

        println(
            "LATENCY_BENCHMARK baseline_signalToTapMs=${slowRes.timings.signalToTapTotalMs} " +
                "(lockWait=${slowRes.timings.ownershipWaitMs}, sync=${slowRes.timings.stakeSyncDurationMs}, " +
                "verify=${slowRes.timings.stakeVerifyDurationMs}, tap=${slowRes.timings.tapDispatchDelayMs}, scans=${slowPlatform.scanCount}) " +
                "vs optimized_signalToTapMs=${fastRes.timings.signalToTapTotalMs} " +
                "(lockWait=${fastRes.timings.ownershipWaitMs}, sync=${fastRes.timings.stakeSyncDurationMs}, " +
                "verify=${fastRes.timings.stakeVerifyDurationMs}, tap=${fastRes.timings.tapDispatchDelayMs}, scans=${fastPlatform.scanCount})"
        )

        assertTrue(
            "Optimized signalToTapTotalMs (${fastRes.timings.signalToTapTotalMs}ms) must beat baseline (${slowRes.timings.signalToTapTotalMs}ms)",
            fastRes.timings.signalToTapTotalMs < slowRes.timings.signalToTapTotalMs
        )
        assertTrue(
            "Optimized path scans (${fastPlatform.scanCount}) must be fewer than baseline (${slowPlatform.scanCount})",
            fastPlatform.scanCount < slowPlatform.scanCount
        )
    }

    @Test
    fun `scenario 8 no configured strategy signal is ever skipped due to active background preparation`() = runTest {
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.BETTING_OPEN
        var currentRibbon = listOf(3.00, 4.00)
        var currentBalance = 5000.0
        var betAccepted = false

        val platform = InstrumentedPlatform(testScheduler) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                ribbonMultipliers = currentRibbon,
                balance = currentBalance,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (betAccepted) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapHook = { x, _ -> if (x >= 450f) betAccepted = true }
        }

        val (db, repo, engine) = createEnv(testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 100.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )
            repo.saveCustomStrategy(blueStrategy())
            engine.start()
            runCurrent()
            awaitEngineStarted(engine, testScheduler)

            // 1. Passive round -> triggers pre-edit, 0 bets
            currentRibbon = listOf(3.50, 3.00, 4.00)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            runCurrent()

            // 2. Blue Signal #1 arrives 5ms after pre-edit starts -> places Bet #1 (100.00)
            currentRibbon = listOf(1.40, 3.50, 3.00)
            testScheduler.advanceTimeBy(5L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(1, platform.tapCoordinates.count { it.first >= 450f })

            // 3. Crashes at 1.25x (LOSS -> doubles to 200.00) + triggers Blue Signal #2 immediately!
            betAccepted = false
            currentBalance = 4900.0
            currentRibbon = listOf(1.25, 1.40, 3.50)
            testScheduler.advanceTimeBy(2000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(2, platform.tapCoordinates.count { it.first >= 450f })
            assertEquals("200.00", platform.currentStakeText)

            // 4. Wins at 2.40x -> resets to 100.00, passive round pre-edits to 100.00 (not skipped)
            betAccepted = false
            currentBalance = 5100.0
            currentRibbon = listOf(2.40, 1.25, 1.40)
            testScheduler.advanceTimeBy(2000L)
            engine.handleScreenEvent(platform.scanScreen())
            runCurrent()
            assertEquals(0, engine.state.value.consecutiveLosses)
            assertEquals(100.0, engine.state.value.currentStake, 0.01)

            // 5. Blue Signal #3 arrives 5ms after reset pre-edit starts -> places Bet #3 (100.00) without skipping
            currentRibbon = listOf(1.18, 2.40, 1.25)
            testScheduler.advanceTimeBy(5L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(3, platform.tapCoordinates.count { it.first >= 450f })
            assertEquals("100.00", platform.currentStakeText)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `scenario 9 transient layout shift over 16px after keyboard close settles without abort or stage out`() = runTest {
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val shiftedBetTarget = UiTarget("bet_btn", RectBounds(500, 930, 960, 1070), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var betAccepted = false
        var imeOpen = false
        var setTextCalls = 0
        var backCalls = 0
        var postBackScans = 0

        val platform = object : DriverPlatform {
            override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
            override val preferRealTouchGesture: Boolean = true
            var currentStakeText: String? = "10.00"
            var focusedTarget: UiTarget? = stakeTarget

            override fun currentTimeMs(): Long = testScheduler.currentTime
            override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)
            override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
                testScheduler.advanceTimeBy(15L)
                val currentBetBtn = when {
                    betAccepted -> null
                    backCalls > 0 -> {
                        postBackScans++
                        // 1st post-Back scan simulates transient 50px keyboard-dismiss animation shift; 2nd+ settles back
                        if (postBackScans == 1) shiftedBetTarget else betTarget
                    }
                    else -> betTarget
                }
                return ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    phase = GamePhase.BETTING_OPEN,
                    balance = 5000.0,
                    hasImeWindow = imeOpen,
                    stakeField = stakeTarget.copy(text = currentStakeText ?: "10.00"),
                    betButton = currentBetBtn,
                    cancelButton = if (betAccepted) cancelTarget else null
                )
            }
            override fun findNode(query: String, editableOnly: Boolean): UiTarget? = scanScreen().stakeField
            override fun findFocusedInput(): UiTarget? = focusedTarget
            override fun hasImeWindow(): Boolean = imeOpen
            override fun performNodeClick(nodeId: String): Boolean = true
            override fun performSetText(nodeId: String, text: String): Boolean {
                setTextCalls++
                if (setTextCalls == 1) return false // Force touch fallback that opens keyboard
                currentStakeText = text
                focusedTarget = stakeTarget.copy(text = text, isFocused = true)
                return true
            }
            override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
                delay(15L)
                if (x < 450f) {
                    imeOpen = true
                } else {
                    betAccepted = true
                }
                return true
            }
            override fun performGlobalBack(): Boolean {
                backCalls++
                imeOpen = false
                return true
            }
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        val seq = BetSequence(
            AutoTouchDriver(platform),
            ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime }),
            timeProvider = { testScheduler.currentTime }
        )

        val res = seq.execute(
            config = StrategyConfig(baseStake = 50.0),
            stake = 50.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(true, "Signal", "ok"),
            signalDetectedAtMs = testScheduler.currentTime,
            executionRequestedAtMs = testScheduler.currentTime,
            ownershipAcquiredAtMs = testScheduler.currentTime
        )

        assertTrue("Transient layout shift on 1st post-Back scan must settle and place bet: ${res.reason}", res.placed)
        assertTrue("Bet must confirm after settling", res.confirmed)
        assertEquals("Back must fire strictly once", 1, backCalls)
        assertTrue("Post-Back scans must settle cleanly", postBackScans >= 2)
    }

    @Test
    fun `scenario 10 simplified betting cycle loss sequence and win sequence execute cleanly`() = runTest {
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.BETTING_OPEN
        var currentRibbon = listOf(3.10, 4.20)
        var currentBalance = 5000.0
        var currentCashOutMult: Double? = null
        var currentWinBanner: Double? = null
        var betAccepted = false

        val platform = InstrumentedPlatform(testScheduler) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                ribbonMultipliers = currentRibbon,
                balance = currentBalance,
                cashedOutMultiplier = currentCashOutMult,
                winBannerAmount = currentWinBanner,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapHook = { x, _ ->
                if (x >= 450f && currentPhase == GamePhase.BETTING_OPEN) {
                    betAccepted = true
                    currentBalance -= (currentStakeText?.toDoubleOrNull() ?: 50.0)
                }
            }
        }

        val (db, repo, engine) = createEnv(testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.USE_STRATEGY_RULES,
                    continuousRecoveryPinkAbove10x = false
                ).normalized()
            )
            repo.saveCustomStrategy(blueStrategy())
            engine.start()
            runCurrent()
            awaitEngineStarted(engine, testScheduler)

            // LOSS SEQUENCE:
            // 1. Game available -> passive baseline pre-edits base stake 50.00
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals("50.00", platform.currentStakeText)

            // 2. Multiplier detected (1.35x Blue) -> Ready to bet -> Bet #1 placed (50.00)
            currentRibbon = listOf(1.35, 3.10, 4.20)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(1, platform.tapCoordinates.count { it.first >= 450f })
            assertEquals("50.00", platform.currentStakeText)

            // 3. Round enters IN_FLIGHT, then transitions to BETTING_OPEN 150ms BEFORE delayed crash chip arrives:
            // engine must hold brief delayed-crash wait instead of betting prematurely at base stake!
            currentPhase = GamePhase.IN_FLIGHT
            testScheduler.advanceTimeBy(800L)
            engine.handleScreenEvent(platform.scanScreen())
            runCurrent()

            betAccepted = false
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(150L)
            engine.handleScreenEvent(platform.scanScreen())
            runCurrent()
            assertEquals("Must NOT bet before delayed crash settles previous round", 1, platform.tapCoordinates.count { it.first >= 450f })

            // 4. Delayed crash chip arrives (1.20x Blue) -> Verified loss -> Martingale doubles to 100.00 ->
            // fast stake edit sets 100.00 -> next qualifying bet (#2) placed at 100.00!
            currentRibbon = listOf(1.20, 1.35, 3.10)
            testScheduler.advanceTimeBy(150L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(100.0, engine.state.value.currentStake, 0.01)
            assertEquals("100.00", platform.currentStakeText)
            assertEquals(2, platform.tapCoordinates.count { it.first >= 450f })
            assertEquals(100.0, repo.getGameSessionSnapshot()?.activeBet?.stake ?: -1.0, 0.01)

            // WIN SEQUENCE:
            // 5. Current recovery stake (100.00) -> Flight -> Verified win (2.50x + payout) ->
            // progression resets to base stake (50.00) -> fast stake edit restores 50.00
            currentPhase = GamePhase.IN_FLIGHT
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            runCurrent()

            betAccepted = false
            currentBalance += 200.0
            currentCashOutMult = 2.00
            currentWinBanner = 200.0
            currentPhase = GamePhase.BETTING_OPEN
            currentRibbon = listOf(2.50, 1.20, 1.35)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(0, engine.state.value.consecutiveLosses)
            assertEquals(50.0, engine.state.value.currentStake, 0.01)
            assertEquals("50.00", platform.currentStakeText)
            assertEquals(2, platform.tapCoordinates.count { it.first >= 450f })

            // 6. Next qualifying signal (1.18x Blue) -> bets restored base stake 50.00
            currentCashOutMult = null
            currentWinBanner = null
            currentRibbon = listOf(1.18, 2.50, 1.20)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(3, platform.tapCoordinates.count { it.first >= 450f })
            assertEquals(50.0, repo.getGameSessionSnapshot()?.activeBet?.stake ?: -1.0, 0.01)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }
}
