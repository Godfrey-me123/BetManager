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
import com.example.data.model.StrategyConfig
import com.example.service.AlarmAudioController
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
import org.junit.After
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
class BetSettlementAndProgressionTest {

    @After
    fun tearDown() {
        AlarmAudioController.stopAlarm()
        AlarmAudioController.clearSnooze()
    }

    private class ScriptedSettlementPlatform(
        private val clockMs: () -> Long,
        private val screenProvider: () -> ScreenMap
    ) : DriverPlatform {
        override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
        override val preferRealTouchGesture: Boolean = true

        var focusedTarget: UiTarget? = null
        var currentStakeText: String? = null
        var failTapDispatch: Boolean = false
        val tapCoordinates = mutableListOf<Pair<Float, Float>>()
        val setTextHistory = mutableListOf<String>()
        var onTapDispatched: ((Float, Float) -> Unit)? = null

        override fun currentTimeMs(): Long = clockMs()

        override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)

        override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
            val base = screenProvider()
            val syncedStake = base.stakeField?.let { f ->
                currentStakeText?.let { f.copy(text = it) } ?: f
            }
            return base.copy(stakeField = syncedStake)
        }

        override fun findNode(query: String, editableOnly: Boolean): UiTarget? =
            screenProvider().stakeField?.let { f ->
                currentStakeText?.let { f.copy(text = it) } ?: f
            }

        override fun findFocusedInput(): UiTarget? = focusedTarget
        override fun hasImeWindow(): Boolean = false

        override fun performNodeClick(nodeId: String): Boolean {
            if (failTapDispatch) return false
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
            if (failTapDispatch) return false
            tapCoordinates += x to y
            onTapDispatched?.invoke(x, y)
            return true
        }

        override fun performGlobalBack(): Boolean = true
    }

    private suspend fun createEnv(
        context: Context,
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
        engine.attachExitAlarmContext(context)
        engine.attachAccessibility(
            AutoTouchDriver(platform),
            ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { scheduler.currentTime })
        )
        return Triple(db, repo, engine)
    }

    @Test
    fun `confirmed loss records LOSS and advances recovery stake once`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "20.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(2.50, 3.00)
        var currentBalance = 5000.0
        var betAccepted = false
        val platform = ScriptedSettlementPlatform({ testScheduler.currentTime }) {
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
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { x, _ ->
                if (x >= 450f && currentPhase == GamePhase.BETTING_OPEN) {
                    betAccepted = true
                }
            }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()

            // Open round -> places confirmed bet 50.00
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertTrue(engine.hasActiveBetLock())

            // Flight deducts 50.00, crashes at 1.40x (< 2.00x target)
            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 4950.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            betAccepted = false
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.40, 2.50, 3.00)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals(100.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            val lossRounds = repo.getRecentRounds().filter { it.won == false }
            assertEquals(1, lossRounds.size)
            assertEquals(50.0, lossRounds.first().stakePlaced ?: 0.0, 0.01)
            assertEquals(-50.0, lossRounds.first().profitDelta, 0.01)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `verified win requires game evidence, crash above target alone never resets, and payout evidence settles WIN`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "20.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(1.80, 2.50)
        var currentWinBanner: Double? = null
        var currentCashOutMult: Double? = null
        var betAccepted = false
        val platform = ScriptedSettlementPlatform({ testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = null,
                ribbonMultipliers = currentRibbon,
                winBannerAmount = currentWinBanner,
                cashedOutMultiplier = currentCashOutMult,
                autoCashOutState = SwitchState.UNREADABLE,
                autoCashOutTarget = null,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { x, _ ->
                if (x >= 450f && currentPhase == GamePhase.BETTING_OPEN) {
                    betAccepted = true
                }
            }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )
            // Seed active loss streak: currentStake = 100.0, losses = 1
            repo.saveSessionProgression(100.0, 1, 50.0)
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()

            // Round opens -> confirms 100.00 bet
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertTrue(engine.hasActiveBetLock())

            // Crash 3.50x (> 2.00x target) with UNREADABLE switch, null balance, NO cashout/win banner
            // Crash > target alone MUST NOT falsely settle as WIN or reset stake!
            betAccepted = false
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(3.50, 1.80, 2.50)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals("Crash > target without game win evidence must NOT reset stake", 100.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(0, repo.getRecentRounds().count { it.won == true })

            // Now reliable game cashout/win banner evidence arrives -> reconciles WIN and resets stake to 50.0
            currentWinBanner = 200.0
            currentCashOutMult = 2.00
            testScheduler.advanceTimeBy(600L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals(50.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)
            assertEquals(0.0, engine.state.value.recoveryDeficit, 0.01)
            val wins = repo.getRecentRounds().filter { it.won == true }
            assertEquals(1, wins.size)
            assertEquals(100.0, wins.first().profitDelta, 0.01)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `missed bet due to disabled button or failed tap records NO BET and leaves progression intact`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "100.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(1.50, 2.20)
        val platform = ScriptedSettlementPlatform({ testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = 5000.0,
                ribbonMultipliers = currentRibbon,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (currentPhase == GamePhase.BETTING_OPEN) betTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            failTapDispatch = true // Simulates missed/rejected tap dispatch
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )
            repo.saveSessionProgression(100.0, 1, 50.0)
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()

            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals(100.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            val noBetRows = repo.getRecentRounds().filter { it.strategyName == "NO BET" }
            assertTrue("Missed bet must record NO BET", noBetRows.isNotEmpty())
            assertTrue("NO BET must have won == null", noBetRows.all { it.won == null && it.stakePlaced == null })

            // Subsequent crash must never treat missed bet as win or loss
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(3.10, 1.50, 2.20)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals(100.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(0, repo.getRecentRounds().count { it.won != null })

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `skipped click records NO BET and never resets or advances progression`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "100.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var scanCountInOpen = 0
        val platform = ScriptedSettlementPlatform({ testScheduler.currentTime }) {
            // Closes phase to IN_FLIGHT on BetSequence's PRE_BET_S2 scan -> skipped before tap!
            val phaseForScan = if (currentPhase == GamePhase.BETTING_OPEN && scanCountInOpen++ >= 0) {
                GamePhase.IN_FLIGHT
            } else {
                currentPhase
            }
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = phaseForScan,
                balance = 5000.0,
                ribbonMultipliers = listOf(1.40, 2.20),
                stakeField = stakeTarget,
                betButton = if (phaseForScan == GamePhase.BETTING_OPEN) betTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )
            repo.saveSessionProgression(100.0, 1, 50.0)
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()

            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(ScreenMap(timestampMs = testScheduler.currentTime, packageName = "com.android.chrome", phase = GamePhase.BETTING_OPEN, ribbonMultipliers = listOf(1.40, 2.20), stakeField = stakeTarget, betButton = betTarget))
            testScheduler.advanceUntilIdle()

            assertEquals(0, platform.tapCoordinates.size)
            assertEquals(100.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            val noBetRows = repo.getRecentRounds().filter { it.strategyName == "NO BET" }
            assertTrue("Skipped execution must record NO BET", noBetRows.isNotEmpty())
            assertEquals(0, repo.getRecentRounds().count { it.won != null })

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `unreadable balance stays pending and never assumes loss or advances progression`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "20.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(2.40, 3.00)
        var betAccepted = false
        val platform = ScriptedSettlementPlatform({ testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = null, // Balance completely unreadable
                ribbonMultipliers = currentRibbon,
                autoCashOutState = SwitchState.UNREADABLE,
                autoCashOutTarget = null,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { x, _ ->
                if (x >= 450f && currentPhase == GamePhase.BETTING_OPEN) {
                    betAccepted = true
                }
            }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()

            // Round 1: confirmed bet, crashes at 1.35x (< 2.00x) with unreadable balance -> MUST stay PENDING (won = null), stake MUST NOT advance (remain 50.0)
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            betAccepted = false
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.35, 2.40, 3.00)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals(50.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)
            assertEquals(0, repo.getRecentRounds().count { it.won == false })

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `unverified outcome stays PENDING without touching progression, reconciles when evidence arrives, or times out unconfirmed tap to NO BET`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "20.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(1.60, 2.30)
        var currentBalance: Double? = 5000.0
        var betAccepted = false
        var confirmOnTap = false
        val platform = ScriptedSettlementPlatform({ testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = currentBalance,
                ribbonMultipliers = currentRibbon,
                autoCashOutState = SwitchState.UNREADABLE,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { x, _ ->
                if (confirmOnTap && x >= 450f && currentPhase == GamePhase.BETTING_OPEN) {
                    betAccepted = true
                }
            }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )
            // Seed existing recovery state: 1 loss -> 100.0
            repo.saveSessionProgression(100.0, 1, 50.0)
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()

            // Manual tap dispatches WITHOUT confirmation and unreadable balance -> stays pending, never resets/advances
            currentPhase = GamePhase.BETTING_OPEN
            currentBalance = null
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            var manualOk: Boolean? = null
            engine.triggerManualHandBet { ok, _ -> manualOk = ok }
            testScheduler.advanceUntilIdle()
            assertEquals(false, manualOk)
            assertTrue(engine.hasActiveBetLock())
            assertEquals(100.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            // Wait > 12s timeout without placement evidence -> resolves to NO BET, clears lock, leaves recovery intact
            testScheduler.advanceTimeBy(13_000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertFalse("Timed-out unconfirmed attempt must release pending lock as NO BET", engine.hasActiveBetLock())
            assertEquals(100.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertTrue(repo.getRecentRounds().any { it.strategyName == "NO BET" && it.won == null })

            // New round opens and confirms a real bet -> crash above target with unrefunded deduction stays pending until payout arrives
            confirmOnTap = true
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.75, 1.60, 2.30)
            testScheduler.advanceTimeBy(500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            currentPhase = GamePhase.BETTING_OPEN
            currentBalance = 5000.0
            testScheduler.advanceTimeBy(500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            engine.triggerManualHandBet { ok, _ -> manualOk = ok }
            testScheduler.advanceUntilIdle()
            assertEquals(true, manualOk)

            currentPhase = GamePhase.IN_FLIGHT
            currentBalance = 4900.0
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            betAccepted = false
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(2.40, 1.75, 1.60)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            // Balance still 4900.0 -> still PENDING/UNVERIFIED!
            assertEquals(100.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            // Delayed balance payout arrives -> 4900 + 200 = 5100 -> settles WIN once!
            currentBalance = 5100.0
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals(50.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `duplicate crash or repeated scans never double-settle or advance progression twice`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "20.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(3.00, 4.00)
        var betAccepted = false
        val platform = ScriptedSettlementPlatform({ testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = if (currentPhase == GamePhase.IN_FLIGHT || currentPhase == GamePhase.CRASHED) 4950.0 else 5000.0,
                ribbonMultipliers = currentRibbon,
                autoCashOutState = SwitchState.OFF,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { x, _ ->
                if (x >= 450f && currentPhase == GamePhase.BETTING_OPEN) {
                    betAccepted = true
                }
            }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()

            currentPhase = GamePhase.BETTING_OPEN
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            var manualOk: Boolean? = null
            engine.triggerManualHandBet { ok, _ -> manualOk = ok }
            testScheduler.advanceUntilIdle()
            assertEquals(true, manualOk)

            // Emit the exact same loss crash multiple times across CRASHED + BETTING_OPEN scans
            betAccepted = false
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.20, 3.00, 4.00)
            testScheduler.advanceTimeBy(1500L)
            val crashSnap = platform.scanScreen()
            engine.handleScreenEvent(crashSnap)
            engine.handleScreenEvent(crashSnap.copy(timestampMs = testScheduler.currentTime + 200L))
            engine.handleScreenEvent(crashSnap.copy(phase = GamePhase.BETTING_OPEN, timestampMs = testScheduler.currentTime + 500L))
            testScheduler.advanceUntilIdle()

            assertEquals("Loss must advance stake 50 -> 100 exactly once", 100.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(1, repo.getRecentRounds().count { it.won != null })

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `bet settles using original saved settings even when live settings are changed before settlement`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "20.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(3.00, 4.00)
        var currentAutoState = SwitchState.OFF
        var currentAutoTarget: Double? = 2.0
        var betAccepted = false
        val platform = ScriptedSettlementPlatform({ testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = if (currentPhase == GamePhase.IN_FLIGHT || currentPhase == GamePhase.CRASHED) 4950.0 else 5000.0,
                ribbonMultipliers = currentRibbon,
                autoCashOutState = currentAutoState,
                autoCashOutTarget = currentAutoTarget,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { x, _ ->
                if (x >= 450f && currentPhase == GamePhase.BETTING_OPEN) {
                    betAccepted = true
                }
            }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            // Original config when bet is placed: baseStake=50, target=2.0, afterLoss=DOUBLE, stopAfterLosses=4
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    addAmount = 10.0,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()

            currentPhase = GamePhase.BETTING_OPEN
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            var manualOk: Boolean? = null
            engine.triggerManualHandBet { ok, _ -> manualOk = ok }
            testScheduler.advanceUntilIdle()
            assertEquals(true, manualOk)

            // User edits settings MID-FLIGHT: baseStake=10, cashOutTarget=5.0, afterLoss=ADD (+5), stopAfterLosses=1
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 10.0,
                    cashOutTarget = 5.0,
                    afterLoss = AfterLossMode.ADD,
                    addAmount = 5.0,
                    stopAfterLosses = 1,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )

            // Crash arrives at 1.40x -> MUST use bet's original DOUBLE (50 -> 100) and stopAfterLosses=4 (still running!), NOT new ADD or stopAfterLosses=1!
            betAccepted = false
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.40, 3.00, 4.00)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertTrue("Original stopAfterLosses=4 must keep engine running", engine.state.value.isRunning)
            assertEquals("Original DOUBLE must advance 50 -> 100", 100.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            val lossRecord = repo.getRecentRounds().first { it.won == false }
            assertEquals("Recorded round target must keep bet's original 2.0x target", 2.0, lossRecord.targetMultiplier ?: 0.0, 0.01)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `auto cash out off without confirmed balance deduction stays pending and does not advance stake`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "20.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(2.50, 3.00)
        var currentBalance: Double? = 5000.0 // Balance unchanged (no deduction)
        var betAccepted = false
        val platform = ScriptedSettlementPlatform({ testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = currentBalance,
                ribbonMultipliers = currentRibbon,
                autoCashOutState = SwitchState.OFF,
                autoCashOutTarget = null,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { x, _ ->
                if (x >= 450f && currentPhase == GamePhase.BETTING_OPEN) {
                    betAccepted = true
                }
            }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()

            // Open round -> places confirmed bet 50.00
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertTrue(engine.hasActiveBetLock())

            // Flight at 2.50x, crashes at 1.40x, but balance remains 5000.0 (no confirmed balance deduction)
            currentPhase = GamePhase.IN_FLIGHT
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            betAccepted = false
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.40, 2.50, 3.00)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            // Without confirmed balance deduction, settlement must remain PENDING (won = null), stake MUST NOT advance (remain 50.0)
            assertEquals(50.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)
            val recentRounds = repo.getRecentRounds()
            assertTrue("Unconfirmed loss without balance deduction must not be recorded as a loss", recentRounds.all { it.won != false })

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }
}
