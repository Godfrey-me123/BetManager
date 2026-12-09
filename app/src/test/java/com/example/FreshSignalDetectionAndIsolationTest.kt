package com.example

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.engine.AutomationEngine
import com.example.data.local.BetManagerDatabase
import com.example.data.local.BetManagerRepository
import com.example.data.model.AfterLossMode
import com.example.data.model.BettingMode
import com.example.data.model.ColorClassifier
import com.example.data.model.ColorMatchDirection
import com.example.data.model.CrashRecord
import com.example.data.model.CustomPatternStrategy
import com.example.data.model.MultiplierRecord
import com.example.data.model.StrategyConfig
import com.example.data.model.StrategyGroup
import com.example.data.model.StrategyMode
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
class FreshSignalDetectionAndIsolationTest {

    private class FakePlatform(
        var clockMs: () -> Long
    ) : DriverPlatform {
        override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
        override val preferRealTouchGesture: Boolean = true

        var screenMapProvider: (() -> ScreenMap)? = null
        var focusedTarget: UiTarget? = null
        var currentStakeText: String? = null
        val setTextHistory = mutableListOf<String>()
        var confirmOnPoll: Boolean = true
        val gestureTaps = mutableListOf<Pair<Float, Float>>()

        override fun currentTimeMs(): Long = clockMs()

        override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)

        override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
            val base = screenMapProvider?.invoke() ?: ScreenMap(
                timestampMs = currentTimeMs(),
                packageName = "com.android.chrome",
                phase = GamePhase.BETTING_OPEN
            )
            val syncedStakeField = base.stakeField?.let { field ->
                currentStakeText?.let { field.copy(text = it) } ?: field
            }
            return base.copy(
                stakeField = syncedStakeField,
                cancelButton = if (confirmOnPoll && base.cancelButton == null) {
                    UiTarget("cancel", RectBounds(520, 1100, 980, 1240), text = "Cancel", isEnabled = true, isClickable = true)
                } else {
                    base.cancelButton
                }
            )
        }

        override fun findNode(query: String, editableOnly: Boolean): UiTarget? =
            screenMapProvider?.invoke()?.stakeField?.let { field ->
                currentStakeText?.let { field.copy(text = it) } ?: field
            }

        override fun findFocusedInput(): UiTarget? = focusedTarget
        override fun hasImeWindow(): Boolean = false

        override fun performNodeClick(nodeId: String): Boolean {
            gestureTaps += 500f to 500f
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
            return true
        }

        override fun performGlobalBack(): Boolean = true
    }

    private suspend fun awaitEngineReady(
        engine: AutomationEngine,
        expectedStake: Double,
        scheduler: TestCoroutineScheduler,
        expectBaseline: Boolean = true
    ) {
        val dispatcher = StandardTestDispatcher(scheduler)
        val deadline = System.currentTimeMillis() + 3000L
        while ((kotlin.math.abs(engine.state.value.currentStake - expectedStake) > 0.01 ||
                !engine.state.value.isRunning ||
                (expectBaseline && !engine.state.value.monitorStatusLabel.startsWith("Baseline set"))) &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(15L)
            scheduler.advanceUntilIdle()
        }
        scheduler.advanceUntilIdle()
        dispatcher.scheduler.advanceUntilIdle()
    }

    private fun createEngineWithPlatform(
        repo: BetManagerRepository,
        scheduler: TestCoroutineScheduler,
        platform: FakePlatform
    ): AutomationEngine {
        val dispatcher = StandardTestDispatcher(scheduler)
        val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
        engine.attachAccessibility(
            AutoTouchDriver(platform),
            ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { scheduler.currentTime })
        )
        return engine
    }

    private fun snapshot(
        timeMs: Long,
        ribbon: List<Double>,
        phase: GamePhase = GamePhase.BETTING_OPEN,
        stakeTarget: UiTarget,
        betTarget: UiTarget,
        gameName: String = "Aviator",
        detectedGameId: String? = "aviator",
        siteUrl: String = "BetPawa",
        hasCancel: Boolean = false,
        autoCashOutState: SwitchState = SwitchState.ON,
        autoCashOutTarget: Double = 2.0
    ): ScreenMap = ScreenMap(
        timestampMs = timeMs,
        packageName = "com.android.chrome",
        gameName = gameName,
        detectedGameId = detectedGameId,
        siteUrl = siteUrl,
        phase = phase,
        ribbonMultipliers = ribbon,
        stakeField = stakeTarget,
        betButton = if (hasCancel || phase != GamePhase.BETTING_OPEN) null else betTarget,
        cancelButton = if (hasCancel) UiTarget("cancel", RectBounds(520, 1100, 980, 1240), text = "Cancel", isClickable = true) else null,
        autoCashOutState = autoCashOutState,
        autoCashOutTarget = autoCashOutTarget
    )

    private suspend fun seedHistoricalCrash(
        repo: BetManagerRepository,
        gameId: String,
        gameName: String,
        multiplier: Double,
        timestampMs: Long
    ) {
        val colorCat = ColorClassifier.fallbackCategoryForMultiplier(multiplier, 2.0, 10.0)
        val colorHex = colorCat.defaultHex
        repo.insertConfirmedCrashIfAbsent(
            CrashRecord(
                gameId = gameId,
                gameName = gameName,
                multiplier = multiplier,
                detectedColorHex = colorHex,
                colorCategory = colorCat,
                crashTimestamp = timestampMs,
                hourStartTimestamp = timestampMs,
                sourcePackage = "com.android.chrome",
                dedupKey = "hist_${gameId}_${timestampMs}_$multiplier"
            ),
            MultiplierRecord(
                gameId = gameId,
                multiplier = multiplier,
                gameTimestampMs = timestampMs,
                observationTimestampMs = timestampMs,
                platform = "Test"
            )
        )
    }

    @Test
    fun `old big multiplier in stored history does not trigger bet on monitoring start`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()

        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()

        try {
            val repo = BetManagerRepository(context, db.betManagerDao())
            repo.ensureInitialized()

            val postBigStrategy = CustomPatternStrategy(
                name = "Wait 2m after 10x",
                isEnabled = true,
                strategyGroup = StrategyGroup.TIME_INTERVAL,
                strategyMode = StrategyMode.STRATEGY_B_BIG_INTERVALS,
                bigMultiplierThreshold = 10.0,
                postBigWaitMinutes = 2,
                targetGameId = "aviator"
            )
            repo.saveCustomStrategy(postBigStrategy)

            val config = StrategyConfig(
                baseStake = 20.0,
                cashOutTarget = 2.0,
                bettingMode = BettingMode.USE_STRATEGY_RULES
            ).normalized()
            repo.saveConfig(config)

            // Seed an OLD big multiplier from 30 minutes ago in database history!
            testScheduler.advanceTimeBy(100_000_000L)
            val oldTimeMs = testScheduler.currentTime - 30 * 60_000L
            seedHistoricalCrash(repo, "aviator", "Aviator", 18.50, oldTimeMs)

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "20.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)

            var currentRibbon = listOf(1.50, 1.80)
            val platform = FakePlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                screenMapProvider = { snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget) }
            }

            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            engine.start()
            runCurrent()
            awaitEngineReady(engine, 20.0, testScheduler)

            // Live scan on start
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget))
            testScheduler.advanceUntilIdle()

            // MUST NOT BET on the old historical 18.50x crash! (pre-edit of stake box may run, zero Bet taps allowed)
            assertTrue("Old historical multiplier must not trigger a bet on start", platform.gestureTaps.isEmpty())
            assertFalse(engine.hasActiveBetLock())

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `newly observed qualifying big multiplier triggers once and repeated scans do not replay`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()

        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()

        try {
            val repo = BetManagerRepository(context, db.betManagerDao())
            repo.ensureInitialized()

            val postBigStrategy = CustomPatternStrategy(
                name = "Wait 2m after 10x",
                isEnabled = true,
                strategyGroup = StrategyGroup.TIME_INTERVAL,
                strategyMode = StrategyMode.STRATEGY_B_BIG_INTERVALS,
                bigMultiplierThreshold = 10.0,
                postBigWaitMinutes = 2,
                targetGameId = "aviator"
            )
            repo.saveCustomStrategy(postBigStrategy)

            val config = StrategyConfig(
                baseStake = 20.0,
                cashOutTarget = 2.0,
                bettingMode = BettingMode.USE_STRATEGY_RULES
            ).normalized()
            repo.saveConfig(config)

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "10.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)

            var currentRibbon = listOf(1.40, 1.80)
            val platform = FakePlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                screenMapProvider = { snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget) }
            }

            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            suspend fun pushRibbon(ribbon: List<Double>, phase: GamePhase = GamePhase.BETTING_OPEN) {
                testScheduler.advanceTimeBy(4000L)
                currentRibbon = ribbon
                val liveStake = stakeTarget.copy(text = platform.currentStakeText ?: stakeTarget.text)
                engine.handleScreenEvent(snapshot(testScheduler.currentTime, ribbon, phase, liveStake, betTarget))
                testScheduler.advanceUntilIdle()
            }

            engine.start()
            runCurrent()
            awaitEngineReady(engine, 20.0, testScheduler)
            assertTrue(platform.gestureTaps.isEmpty())

            // Live monitoring observes a NEW live big multiplier (15.00x)
            pushRibbon(listOf(15.00, 1.40, 1.80), phase = GamePhase.CRASHED)

            // 1 minute later: wait period (2 min) has not finished yet -> NO bet tap (stake already pre-edited)
            testScheduler.advanceTimeBy(60_000L)
            val liveStakeWait = stakeTarget.copy(text = platform.currentStakeText ?: stakeTarget.text)
            engine.handleScreenEvent(snapshot(testScheduler.currentTime, listOf(15.00, 1.40, 1.80), GamePhase.BETTING_OPEN, liveStakeWait, betTarget))
            testScheduler.advanceUntilIdle()
            assertTrue("Still waiting for 2 min wait to elapse", platform.gestureTaps.isEmpty())
            assertEquals("20.00", platform.currentStakeText)

            // 2 minutes later: wait period completes -> TRIGGERS EXACTLY ONCE!
            testScheduler.advanceTimeBy(65_000L)
            val liveStakeTrigger = stakeTarget.copy(text = platform.currentStakeText ?: stakeTarget.text)
            engine.handleScreenEvent(snapshot(testScheduler.currentTime, listOf(15.00, 1.40, 1.80), GamePhase.BETTING_OPEN, liveStakeTrigger, betTarget))
            testScheduler.advanceUntilIdle()

            assertEquals(1, platform.gestureTaps.size)
            assertEquals(listOf("20.00"), platform.setTextHistory)

            // Repeated scan of the same matured event -> MUST NOT trigger again!
            testScheduler.advanceTimeBy(5000L)
            engine.handleScreenEvent(snapshot(testScheduler.currentTime, listOf(15.00, 1.40, 1.80), GamePhase.BETTING_OPEN, liveStakeTrigger, betTarget))
            testScheduler.advanceUntilIdle()

            assertEquals(1, platform.gestureTaps.size)
            assertEquals(1, platform.setTextHistory.size)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `two games maintain separate signals and histories and do not contaminate each other`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()

        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()

        try {
            val repo = BetManagerRepository(context, db.betManagerDao())
            repo.ensureInitialized()

            val jetxStrategy = CustomPatternStrategy(
                name = "JetX Pink Only",
                isEnabled = true,
                strategyGroup = StrategyGroup.COLOR_SEQUENCE,
                strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
                colorMatchDirection = ColorMatchDirection.HORIZONTAL,
                colorSequenceCsv = "Pink",
                targetGameId = "jetx"
            )
            repo.saveCustomStrategy(jetxStrategy)

            val config = StrategyConfig(
                baseStake = 20.0,
                cashOutTarget = 2.0,
                bettingMode = BettingMode.USE_STRATEGY_RULES
            ).normalized()
            repo.saveConfig(config)

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "10.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)

            var currentRibbon = listOf(1.50, 2.00)
            var currentGameName = "Aviator"
            var currentDetectedId = "aviator"

            val platform = FakePlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                screenMapProvider = {
                    snapshot(
                        timeMs = testScheduler.currentTime,
                        ribbon = currentRibbon,
                        phase = GamePhase.BETTING_OPEN,
                        stakeTarget = stakeTarget,
                        betTarget = betTarget,
                        gameName = currentGameName,
                        detectedGameId = currentDetectedId
                    )
                }
            }

            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            engine.start()
            runCurrent()
            awaitEngineReady(engine, 20.0, testScheduler)

            // Aviator observes a Pink crash (12.00x)
            testScheduler.advanceTimeBy(3000L)
            currentRibbon = listOf(12.00, 1.50, 2.00)
            engine.handleScreenEvent(
                snapshot(
                    timeMs = testScheduler.currentTime,
                    ribbon = currentRibbon,
                    phase = GamePhase.BETTING_OPEN,
                    stakeTarget = stakeTarget,
                    betTarget = betTarget,
                    gameName = "Aviator",
                    detectedGameId = "aviator"
                )
            )
            testScheduler.advanceUntilIdle()

            // JetX strategy MUST NOT trigger a bet on Aviator game!
            assertTrue("JetX strategy must not place a bet on Aviator", platform.gestureTaps.isEmpty())
            assertFalse(engine.hasActiveBetLock())
            engine.stopForExit()
            runCurrent()

            // Start JetX engine session
            currentGameName = "JetX"
            currentDetectedId = "jetx"
            currentRibbon = listOf(1.40, 1.60)
            platform.currentStakeText = "10.00"
            platform.setTextHistory.clear()

            val jetxEngine = createEngineWithPlatform(repo, testScheduler, platform)
            jetxEngine.start()
            runCurrent()
            awaitEngineReady(jetxEngine, 20.0, testScheduler)

            // JetX observes Pink crash (14.50x) -> JetX strategy qualifies for JetX and bets!
            testScheduler.advanceTimeBy(3000L)
            currentRibbon = listOf(14.50, 1.40, 1.60)
            jetxEngine.handleScreenEvent(
                snapshot(
                    timeMs = testScheduler.currentTime,
                    ribbon = currentRibbon,
                    phase = GamePhase.BETTING_OPEN,
                    stakeTarget = stakeTarget,
                    betTarget = betTarget,
                    gameName = "JetX",
                    detectedGameId = "jetx"
                )
            )
            testScheduler.advanceUntilIdle()

            assertEquals("JetX strategy must bet when JetX qualifies", 1, platform.gestureTaps.size)
            assertEquals("JetX strategy must set stake to 20.00", listOf("20.00"), platform.setTextHistory)

            jetxEngine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `monitoring restart does not replay previously processed events`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()

        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()

        try {
            val repo = BetManagerRepository(context, db.betManagerDao())
            repo.ensureInitialized()

            val postBigStrategy = CustomPatternStrategy(
                name = "Wait 1m after 10x",
                isEnabled = true,
                strategyGroup = StrategyGroup.TIME_INTERVAL,
                strategyMode = StrategyMode.STRATEGY_B_BIG_INTERVALS,
                bigMultiplierThreshold = 10.0,
                postBigWaitMinutes = 1,
                targetGameId = "aviator"
            )
            repo.saveCustomStrategy(postBigStrategy)

            val config = StrategyConfig(
                baseStake = 20.0,
                cashOutTarget = 2.0,
                bettingMode = BettingMode.USE_STRATEGY_RULES
            ).normalized()
            repo.saveConfig(config)

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "10.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)

            var currentRibbon = listOf(1.40, 1.80)
            val platform = FakePlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                screenMapProvider = { snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget) }
            }

            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            suspend fun pushRibbon(ribbon: List<Double>, phase: GamePhase = GamePhase.BETTING_OPEN) {
                testScheduler.advanceTimeBy(4000L)
                currentRibbon = ribbon
                engine.handleScreenEvent(snapshot(testScheduler.currentTime, ribbon, phase, stakeTarget, betTarget))
                testScheduler.advanceUntilIdle()
            }

            engine.start()
            runCurrent()
            awaitEngineReady(engine, 20.0, testScheduler)

            // Observe live big multiplier 12.00x
            pushRibbon(listOf(12.00, 1.40, 1.80), phase = GamePhase.CRASHED)

            // Wait 1m -> triggers bet 20.00
            testScheduler.advanceTimeBy(65_000L)
            engine.handleScreenEvent(snapshot(testScheduler.currentTime, listOf(12.00, 1.40, 1.80), GamePhase.BETTING_OPEN, stakeTarget, betTarget))
            testScheduler.advanceUntilIdle()

            assertEquals(listOf("20.00"), platform.setTextHistory)

            // Stop engine
            engine.stop("user paused")
            runCurrent()

            // User restarts engine
            engine.start()
            runCurrent()
            awaitEngineReady(engine, 20.0, testScheduler)

            // Immediate scan after restart -> MUST NOT replay the old 12.00x event!
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(snapshot(testScheduler.currentTime, listOf(12.00, 1.40, 1.80), GamePhase.BETTING_OPEN, stakeTarget, betTarget))
            testScheduler.advanceUntilIdle()

            assertEquals("Restart must not replay previously processed event", 1, platform.setTextHistory.size)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `valid specificAlertTimesCsv time-based strategy triggers once without replay on repeated scans or restart`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()

        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()

        try {
            val repo = BetManagerRepository(context, db.betManagerDao())
            repo.ensureInitialized()

            // Advance scheduler clock to an exact wall-clock minute boundary
            val baseTimeMs = 1_760_000_040_000L
            testScheduler.advanceTimeBy(baseTimeMs)
            val cal = java.util.Calendar.getInstance().apply { timeInMillis = testScheduler.currentTime }
            val hm = String.format(
                java.util.Locale.US,
                "%02d:%02d",
                cal.get(java.util.Calendar.HOUR_OF_DAY),
                cal.get(java.util.Calendar.MINUTE)
            )

            val scheduledStrategy = CustomPatternStrategy(
                name = "Minute Alert",
                isEnabled = true,
                strategyGroup = StrategyGroup.TIME_INTERVAL,
                strategyMode = StrategyMode.STRATEGY_B_BIG_INTERVALS,
                specificAlertTimesCsv = hm,
                targetGameId = "aviator"
            )
            repo.saveCustomStrategy(scheduledStrategy)
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 25.0,
                    cashOutTarget = 2.0,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "10.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)
            val currentRibbon = listOf(1.50, 2.20)
            val platform = FakePlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                confirmOnPoll = true
                screenMapProvider = { snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget) }
            }

            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            engine.start()
            runCurrent()
            awaitEngineReady(engine, 25.0, testScheduler)

            // Same minute scan triggers once
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget))
            testScheduler.advanceUntilIdle()
            assertEquals(1, platform.gestureTaps.size)
            assertEquals(listOf("25.00"), platform.setTextHistory)

            // Repeated scan in same minute (after round finishes) must NOT replay Bet tap
            testScheduler.advanceTimeBy(2000L)
            val liveAfterBet = stakeTarget.copy(text = platform.currentStakeText ?: stakeTarget.text)
            engine.handleScreenEvent(snapshot(testScheduler.currentTime, listOf(2.40, 1.50, 2.20), GamePhase.CRASHED, liveAfterBet, betTarget))
            testScheduler.advanceUntilIdle()

            platform.currentStakeText = "10.00"
            testScheduler.advanceTimeBy(2000L)
            engine.handleScreenEvent(snapshot(testScheduler.currentTime, listOf(2.40, 1.50, 2.20), GamePhase.BETTING_OPEN, stakeTarget, betTarget))
            testScheduler.advanceUntilIdle()
            assertEquals(1, platform.gestureTaps.size)

            // Restart within same minute must NOT replay Bet tap
            engine.stop("user paused")
            runCurrent()
            engine.start()
            runCurrent()
            awaitEngineReady(engine, 25.0, testScheduler)
            testScheduler.advanceTimeBy(1000L)
            val liveAfterRestart = stakeTarget.copy(text = platform.currentStakeText ?: stakeTarget.text)
            engine.handleScreenEvent(snapshot(testScheduler.currentTime, listOf(2.40, 1.50, 2.20), GamePhase.BETTING_OPEN, liveAfterRestart, betTarget))
            testScheduler.advanceUntilIdle()
            assertEquals(1, platform.gestureTaps.size)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `ALL mode and game switch isolate signals and crash histories between Aviator and JetX`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()

        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()

        try {
            val repo = BetManagerRepository(context, db.betManagerDao())
            repo.ensureInitialized()

            // Strategy applies to ALL games individually: 2 consecutive Blues (< 2.00x)
            val allGamesTwoBlues = CustomPatternStrategy(
                name = "Two Blues Per Game",
                isEnabled = true,
                strategyGroup = StrategyGroup.COLOR_SEQUENCE,
                strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
                colorMatchDirection = ColorMatchDirection.HORIZONTAL,
                colorSequenceCsv = "Blue,Blue",
                targetGameId = "ALL"
            )
            repo.saveCustomStrategy(allGamesTwoBlues)
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 30.0,
                    cashOutTarget = 2.0,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "10.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)
            var currentRibbon = listOf(3.20, 2.40)
            var currentGameName = "Aviator"
            var currentDetectedId = "aviator"

            val platform = FakePlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                screenMapProvider = {
                    snapshot(
                        timeMs = testScheduler.currentTime,
                        ribbon = currentRibbon,
                        phase = GamePhase.BETTING_OPEN,
                        stakeTarget = stakeTarget,
                        betTarget = betTarget,
                        gameName = currentGameName,
                        detectedGameId = currentDetectedId
                    )
                }
            }

            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            engine.start()
            runCurrent()
            awaitEngineReady(engine, 30.0, testScheduler)

            // Aviator gets ONE Blue (1.40x) -> 1/2, should NOT bet yet (stake pre-edited to 30.00)
            testScheduler.advanceTimeBy(2000L)
            currentRibbon = listOf(1.40, 3.20, 2.40)
            val aviatorLiveStake = stakeTarget.copy(text = platform.currentStakeText ?: stakeTarget.text)
            engine.handleScreenEvent(
                snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, aviatorLiveStake, betTarget, "Aviator", "aviator")
            )
            testScheduler.advanceUntilIdle()
            assertTrue(platform.gestureTaps.isEmpty())
            assertEquals("30.00", platform.currentStakeText)

            // End Aviator session cleanly and start a JetX session on the SAME repository with ALL-mode strategy.
            // JetX observes ONE Blue (1.50x) -> must NOT combine Aviator's 1.40x + JetX's 1.50x into a 2-Blue signal!
            engine.stopForExit()
            runCurrent()

            currentGameName = "JetX"
            currentDetectedId = "jetx"
            currentRibbon = listOf(3.00, 2.50)
            val jetxEngine = createEngineWithPlatform(repo, testScheduler, platform)
            jetxEngine.start()
            runCurrent()
            awaitEngineReady(jetxEngine, 30.0, testScheduler)

            currentRibbon = listOf(1.50, 3.00, 2.50)
            testScheduler.advanceTimeBy(2000L)
            val jetxLiveStake = stakeTarget.copy(text = platform.currentStakeText ?: stakeTarget.text)
            jetxEngine.handleScreenEvent(
                snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, jetxLiveStake, betTarget, "JetX", "jetx")
            )
            testScheduler.advanceUntilIdle()
            assertTrue("Must not combine 1 Blue from Aviator with 1 Blue from JetX", platform.gestureTaps.isEmpty())

            // JetX gets a 2nd Blue (1.60x) -> now JetX legitimately completes 2 Blues and bets once!
            currentRibbon = listOf(1.60, 1.50, 3.00)
            testScheduler.advanceTimeBy(2000L)
            val jetxBetStake = stakeTarget.copy(text = platform.currentStakeText ?: stakeTarget.text)
            jetxEngine.handleScreenEvent(
                snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, jetxBetStake, betTarget, "JetX", "jetx")
            )
            testScheduler.advanceUntilIdle()
            assertEquals(1, platform.gestureTaps.size)
            assertEquals("30.00", platform.currentStakeText)

            jetxEngine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }
}
