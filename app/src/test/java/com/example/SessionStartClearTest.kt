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
import com.example.data.model.ColorMatchDirection
import com.example.data.model.CrashColorCategory
import com.example.data.model.CrashRecord
import com.example.data.model.CustomPatternStrategy
import com.example.data.model.GameRecoveryState
import com.example.data.model.GameSessionSnapshot
import com.example.data.model.LogCategory
import com.example.data.model.MultiplierRecord
import com.example.data.model.NotificationDeliveryStatus
import com.example.data.model.NotificationHistoryRecord
import com.example.data.model.NotificationSettings
import com.example.data.model.PatternOccurrenceRecord
import com.example.data.model.PersistedBetSnapshot
import com.example.data.model.RoundRecord
import com.example.data.model.StrategyConfig
import com.example.data.model.StrategyGroup
import com.example.data.model.StrategyMode
import com.example.data.model.StrategyNotificationType
import com.example.data.model.StrategyRule
import com.example.data.model.StrategyRuleType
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
import kotlinx.coroutines.flow.first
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SessionStartClearTest {

    private class StartClearPlatform(
        var clockMs: () -> Long,
        var screenProvider: () -> ScreenMap
    ) : DriverPlatform {
        override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
        override val preferRealTouchGesture: Boolean = true
        var currentStakeText: String? = "1.00"
        var focusedTarget: UiTarget? = null
        val setTextHistory = mutableListOf<String>()
        val gestureTaps = mutableListOf<Pair<Float, Float>>()
        var betAccepted = false

        override fun currentTimeMs(): Long = clockMs()
        override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)
        override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
            val base = screenProvider()
            val syncedStake = base.stakeField?.let { f -> currentStakeText?.let { f.copy(text = it) } ?: f }
            return base.copy(timestampMs = clockMs(), stakeField = syncedStake)
        }
        override fun findNode(query: String, editableOnly: Boolean): UiTarget? = scanScreen().stakeField
        override fun findFocusedInput(): UiTarget? = focusedTarget
        override fun hasImeWindow(): Boolean = false
        override fun performNodeClick(nodeId: String): Boolean = true
        override fun performSetText(nodeId: String, text: String): Boolean {
            currentStakeText = text
            setTextHistory += text
            focusedTarget = focusedTarget?.copy(text = text)
            return true
        }
        override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
            gestureTaps += x to y
            if (x >= 450f) betAccepted = true
            return true
        }
        override fun performGlobalBack(): Boolean = true
    }

    private fun gameMap(
        nowMs: Long,
        ribbon: List<Double> = listOf(3.20, 4.10),
        phase: GamePhase = GamePhase.IN_FLIGHT,
        hasCancel: Boolean = false
    ): ScreenMap {
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "1.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        return ScreenMap(
            timestampMs = nowMs,
            packageName = "com.android.chrome",
            gameName = "Aviator",
            siteUrl = "BetPawa",
            fullUrl = "https://www.betpawa.co.tz/aviator",
            platformHost = "betpawa.co.tz",
            detectedGameId = "aviator",
            balance = 5000.0,
            phase = phase,
            ribbonMultipliers = ribbon,
            autoCashOutState = SwitchState.ON,
            autoCashOutTarget = 2.0,
            stakeField = stakeTarget,
            betButton = if (hasCancel || phase != GamePhase.BETTING_OPEN) null else betTarget,
            cancelButton = if (hasCancel) UiTarget("cancel", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true) else null
        )
    }

    private suspend fun awaitStarted(engine: AutomationEngine, scheduler: TestCoroutineScheduler) {
        val deadline = System.currentTimeMillis() + 3000L
        while (!engine.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
            scheduler.advanceUntilIdle()
        }
        scheduler.advanceUntilIdle()
    }

    private suspend fun seedRecordedSessionData(db: BetManagerDatabase, repo: BetManagerRepository) {
        repo.recordRound(
            RoundRecord(
                roundId = "r_1000",
                timestampMs = 1000L,
                crashMultiplier = 1.45,
                stakePlaced = 20.0,
                won = false,
                profitDelta = -20.0,
                strategyName = "PrevStrat"
            )
        )
        db.betManagerDao().insertCrashRecord(
            CrashRecord(
                gameId = "aviator",
                gameName = "Aviator",
                multiplier = 1.45,
                detectedColorHex = "#34B4FF",
                colorCategory = CrashColorCategory.Blue,
                crashTimestamp = 1000L,
                hourStartTimestamp = 0L,
                dedupKey = "1000_1.45"
            )
        )
        db.betManagerDao().insertMultiplierRecord(
            MultiplierRecord(
                gameId = "aviator",
                multiplier = 1.45,
                crashTimestamp = 1000L,
                dedupKey = "mult_1000_1.45"
            )
        )
        db.betManagerDao().insertPatternOccurrence(
            PatternOccurrenceRecord(
                occurrenceKey = "occ_1000",
                strategyId = 1L,
                strategyName = "PrevStrat",
                gameId = "aviator",
                gameName = "Aviator",
                patternType = "COLOR_SEQUENCE",
                triggerTimestampMs = 1000L,
                hourStartTimestamp = 0L,
                detailsSummary = "Blue",
                firstMatchedTimestampMs = 1000L
            )
        )
    }

    @Test
    fun `normal start wipes previous recorded game tables and in-memory buffers while keeping settings strategies progression and new snapshot`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        try {
            val dao = db.betManagerDao()
            val repo = BetManagerRepository(app, dao)
            repo.ensureInitialized()

            // Seed settings, strategies, rules, notification prefs/history, logs, bounds, and recovery stake progression
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 25.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.USE_STRATEGY_RULES,
                    scanHeartbeatMs = 60_000L
                ).normalized()
            )
            val stratId = repo.saveCustomStrategy(
                CustomPatternStrategy(
                    name = "Kept Blue Strategy",
                    isEnabled = true,
                    strategyGroup = StrategyGroup.COLOR_SEQUENCE,
                    strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
                    colorMatchDirection = ColorMatchDirection.HORIZONTAL,
                    colorSequenceCsv = CrashColorCategory.Blue.name
                )
            )
            dao.insertRule(
                StrategyRule(
                    name = "Kept Rule",
                    description = "Keep me",
                    type = StrategyRuleType.CONSECUTIVE_LOW_MULTIPLIERS,
                    thresholdMultiplier = 2.0,
                    consecutiveCount = 2
                )
            )
            repo.saveNotificationSettings(NotificationSettings(soundEnabled = false, reachedEnabled = true))
            repo.addNotificationHistory(
                NotificationHistoryRecord(
                    strategyId = stratId,
                    strategyName = "Kept Blue Strategy",
                    notificationType = StrategyNotificationType.STRATEGY_REACHED,
                    title = "Alert",
                    message = "Older alert",
                    timestampMs = 500L,
                    deliveryStatus = NotificationDeliveryStatus.DELIVERED
                )
            )
            repo.log(LogCategory.DETECTION, "Prior log entry")
            repo.saveCalibratedBetBounds(500, 980, 960, 1120)
            repo.saveAuthoritativeProgression(currentStake = 50.0, consecutiveLosses = 1, recoveryDeficit = 25.0)
            seedRecordedSessionData(db, repo)

            var currentRibbon = listOf(3.20, 4.10)
            var currentPhase = GamePhase.IN_FLIGHT
            val platform = StartClearPlatform(clockMs = { testScheduler.currentTime }) {
                gameMap(testScheduler.currentTime, ribbon = currentRibbon, phase = currentPhase)
            }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(
                AutoTouchDriver(platform),
                ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            )
            engine.markSignatureConsumed("occ_1000")

            // Act: normal Start
            engine.start(fromReconnect = false)
            runCurrent()
            awaitStarted(engine, testScheduler)

            // (a) Previous recorded game tables & in-memory buffers wiped cleanly
            assertTrue("rounds must be wiped on normal Start", repo.getRecentRounds().isEmpty())
            assertTrue("crash_records must be wiped on normal Start", repo.getCrashRecords().isEmpty())
            assertTrue("multiplier_records must be wiped on normal Start", repo.getMultiplierRecords().isEmpty())
            assertTrue("pattern_occurrences must be wiped on normal Start", dao.getPatternOccurrences().isEmpty())
            assertTrue("recordedMultipliers must start fresh", engine.state.value.recordedMultipliers.isEmpty())
            assertEquals(0, engine.state.value.monitoredCrashCount)

            // Observe active screen to populate/persist snapshot, then emit ONE fresh crash from a clean baseline
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            runCurrent()

            currentRibbon = listOf(1.45, 3.20, 4.10)
            currentPhase = GamePhase.CRASHED
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            runCurrent()
            assertEquals("Only new crash since Start should be monitored (not inherited)", 1, engine.state.value.monitoredCrashCount)

            // (c) Settings, strategies, rules, alarm/notif prefs, notification history, logs, bounds, progression survive
            assertEquals(25.0, repo.getConfig().baseStake, 0.01)
            assertTrue(repo.getCustomStrategies().any { it.name == "Kept Blue Strategy" })
            assertTrue(dao.getRules().any { it.name == "Kept Rule" })
            assertFalse(repo.getNotificationSettings().soundEnabled)
            assertTrue(dao.observeNotificationHistory().first().any { it.message == "Older alert" })
            assertTrue(dao.observeLogs().first().any { it.message == "Prior log entry" })
            assertNotNull(repo.getCalibratedBetBounds())
            assertEquals(50.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(25.0, repo.getAuthoritativeProgression(25.0).recoveryDeficit, 0.01)

            // (d) Current session snapshot saved after Start still persists
            val snap = repo.getGameSessionSnapshot()
            assertNotNull(snap)
            assertEquals("Aviator", snap?.gameTitle)
            assertEquals(50.0, snap?.currentStake ?: 0.0, 0.01)
            assertTrue(snap?.sessionActive == true)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `fromReconnect accidental-exit resume and active-bet start keep all recorded game data`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        try {
            val dao = db.betManagerDao()
            val repo = BetManagerRepository(app, dao)
            repo.ensureInitialized()
            repo.saveConfig(StrategyConfig(baseStake = 10.0, bettingMode = BettingMode.BET_EVERY_ROUND, scanHeartbeatMs = 60_000L).normalized())

            val platform = StartClearPlatform(clockMs = { testScheduler.currentTime }) {
                gameMap(testScheduler.currentTime, ribbon = listOf(3.20, 4.10), phase = GamePhase.IN_FLIGHT)
            }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(
                AutoTouchDriver(platform),
                ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            )

            // Case 1: fromReconnect = true must wipe NOTHING
            seedRecordedSessionData(db, repo)
            engine.start(fromReconnect = true)
            runCurrent()
            awaitStarted(engine, testScheduler)
            assertEquals(1, repo.getRecentRounds().size)
            assertEquals(1, repo.getCrashRecords().size)
            assertEquals(1, repo.getMultiplierRecords().size)
            assertEquals(1, dao.getPatternOccurrences().size)
            engine.stop("paused")
            runCurrent()

            // Case 2: resume after accidental exit (GAME_MISSING snapshot) must wipe NOTHING
            repo.saveGameSessionSnapshot(
                GameSessionSnapshot(
                    sessionActive = true,
                    intentionallyStopped = false,
                    wasAutomationRunning = true,
                    platformPackage = "com.android.chrome",
                    platformHost = "betpawa.co.tz",
                    gameId = "aviator",
                    gameTitle = "Aviator",
                    recoveryState = GameRecoveryState.GAME_MISSING
                )
            )
            val engineAfterAccidentalExit = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engineAfterAccidentalExit.attachAccessibility(
                AutoTouchDriver(platform),
                ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            )
            engineAfterAccidentalExit.start(fromReconnect = false)
            runCurrent()
            awaitStarted(engineAfterAccidentalExit, testScheduler)
            assertEquals(1, repo.getRecentRounds().size)
            assertEquals(1, repo.getCrashRecords().size)
            assertEquals(1, repo.getMultiplierRecords().size)
            assertEquals(1, dao.getPatternOccurrences().size)
            engineAfterAccidentalExit.stopForExit()
            runCurrent()

            // Case 3: Start while an active bet is already present (restored from PersistedBetSnapshot) must wipe NOTHING
            repo.saveGameSessionSnapshot(
                GameSessionSnapshot(
                    sessionActive = true,
                    intentionallyStopped = false,
                    wasAutomationRunning = false,
                    platformPackage = "com.android.chrome",
                    platformHost = "betpawa.co.tz",
                    gameId = "aviator",
                    gameTitle = "Aviator",
                    activeBet = PersistedBetSnapshot(
                        roundSignature = "active_round_99",
                        stake = 20.0,
                        targetMultiplier = 2.0,
                        placedAtMs = 1000L,
                        roundEpochId = 5L,
                        gameId = "aviator"
                    ),
                    recoveryState = GameRecoveryState.SESSION_ACTIVE
                )
            )
            val engineWithActiveBet = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engineWithActiveBet.attachAccessibility(
                AutoTouchDriver(platform),
                ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            )
            engineWithActiveBet.start(fromReconnect = false)
            runCurrent()
            awaitStarted(engineWithActiveBet, testScheduler)
            assertEquals(1, repo.getRecentRounds().size)
            assertEquals(1, repo.getCrashRecords().size)
            assertEquals(1, repo.getMultiplierRecords().size)
            assertEquals(1, dao.getPatternOccurrences().size)

            engineWithActiveBet.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }
}
