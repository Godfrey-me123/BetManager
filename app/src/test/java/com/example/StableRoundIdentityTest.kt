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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StableRoundIdentityTest {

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
        hasCancel: Boolean = false,
        lastCrashMultiplier: Double? = null,
        liveMultiplier: Double? = null,
        autoCashOutState: SwitchState = SwitchState.ON,
        autoCashOutTarget: Double = 2.0
    ): ScreenMap = ScreenMap(
        timestampMs = timeMs,
        packageName = "com.android.chrome",
        phase = phase,
        ribbonMultipliers = ribbon,
        stakeField = stakeTarget,
        betButton = if (hasCancel || phase != GamePhase.BETTING_OPEN) null else betTarget,
        cancelButton = if (hasCancel) UiTarget("cancel", RectBounds(520, 1100, 980, 1240), text = "Cancel", isClickable = true) else null,
        lastCrashMultiplier = lastCrashMultiplier,
        liveMultiplier = liveMultiplier,
        autoCashOutState = autoCashOutState,
        autoCashOutTarget = autoCashOutTarget
    )

    @Test
    fun `repeated accessibility scans and changing multipliers within one round keep stable round identity and block duplicate bets`() = runTest {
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
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 25.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "20.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)

            var currentRibbon = listOf(1.80, 2.10)
            val platform = FakePlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                screenMapProvider = { snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget) }
            }

            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            suspend fun pushRibbon(
                ribbon: List<Double>,
                phase: GamePhase = GamePhase.BETTING_OPEN,
                lastCrash: Double? = null,
                liveMult: Double? = null
            ) {
                testScheduler.advanceTimeBy(4000L)
                currentRibbon = ribbon
                engine.handleScreenEvent(
                    snapshot(
                        timeMs = testScheduler.currentTime,
                        ribbon = ribbon,
                        phase = phase,
                        stakeTarget = stakeTarget,
                        betTarget = betTarget,
                        lastCrashMultiplier = lastCrash,
                        liveMultiplier = liveMult
                    )
                )
                testScheduler.advanceUntilIdle()
            }

            engine.start()
            runCurrent()
            awaitEngineReady(engine, 25.0, testScheduler)

            // Scan 1: Round 1 opens -> BET_EVERY_ROUND places Bet #1 at 25.00
            pushRibbon(listOf(1.80, 2.10), GamePhase.BETTING_OPEN)
            assertEquals(listOf("25.00"), platform.setTextHistory)
            val tapsAfterBet1 = platform.gestureTaps.size
            assertTrue(tapsAfterBet1 >= 1)

            // Scan 2: Repeated scan of the SAME round, ribbon unchanged -> MUST NOT place duplicate bet!
            testScheduler.advanceTimeBy(200L)
            engine.handleScreenEvent(snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget))
            testScheduler.advanceUntilIdle()
            assertEquals("Taps must not increase on repeated scan of same round", tapsAfterBet1, platform.gestureTaps.size)

            // Scan 3: Multiplier value changes on screen (e.g. OCR update / countdown) -> MUST NOT make round appear new!
            testScheduler.advanceTimeBy(300L)
            engine.handleScreenEvent(
                snapshot(
                    timeMs = testScheduler.currentTime,
                    ribbon = listOf(1.85, 2.10),
                    phase = GamePhase.BETTING_OPEN,
                    stakeTarget = stakeTarget,
                    betTarget = betTarget,
                    lastCrashMultiplier = 1.85
                )
            )
            testScheduler.advanceUntilIdle()
            assertEquals("Changing multiplier must not trigger duplicate bet in same round", tapsAfterBet1, platform.gestureTaps.size)

            // Scan 4: Flight begins -> liveMultiplier changes every scan -> round identity remains stable!
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(
                snapshot(
                    timeMs = testScheduler.currentTime,
                    ribbon = listOf(1.85, 2.10),
                    phase = GamePhase.IN_FLIGHT,
                    stakeTarget = stakeTarget,
                    betTarget = betTarget,
                    liveMultiplier = 1.05
                )
            )
            testScheduler.advanceUntilIdle()

            testScheduler.advanceTimeBy(500L)
            engine.handleScreenEvent(
                snapshot(
                    timeMs = testScheduler.currentTime,
                    ribbon = listOf(1.85, 2.10),
                    phase = GamePhase.IN_FLIGHT,
                    stakeTarget = stakeTarget,
                    betTarget = betTarget,
                    liveMultiplier = 1.45
                )
            )
            testScheduler.advanceUntilIdle()
            assertEquals(tapsAfterBet1, platform.gestureTaps.size)

            // Scan 5: Round crashes at 1.50x -> settles the bet for Round 1 as LOSS
            pushRibbon(listOf(1.50, 1.85, 2.10), GamePhase.CRASHED)
            assertEquals(50.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            // Scan 6: Genuinely new round (Round 2) opens -> MUST trigger new decision and Bet #2!
            pushRibbon(listOf(1.50, 1.85, 2.10), GamePhase.BETTING_OPEN)
            assertEquals(listOf("25.00", "50.00"), platform.setTextHistory)
            assertTrue(platform.gestureTaps.size > tapsAfterBet1)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `pending bet is matched strictly to its own round and never settled by subsequent round crash`() = runTest {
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
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "20.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)

            var currentRibbon = listOf(2.00, 3.00)
            val platform = FakePlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                screenMapProvider = { snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget) }
            }

            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            suspend fun pushRibbon(
                ribbon: List<Double>,
                phase: GamePhase = GamePhase.BETTING_OPEN,
                autoCashOutState: SwitchState = SwitchState.ON
            ) {
                testScheduler.advanceTimeBy(4000L)
                currentRibbon = ribbon
                engine.handleScreenEvent(
                    snapshot(
                        timeMs = testScheduler.currentTime,
                        ribbon = ribbon,
                        phase = phase,
                        stakeTarget = stakeTarget,
                        betTarget = betTarget,
                        autoCashOutState = autoCashOutState
                    )
                )
                testScheduler.advanceUntilIdle()
            }

            engine.start()
            runCurrent()
            awaitEngineReady(engine, 50.0, testScheduler)

            // Round 1: Places Bet #1 at 50.00
            pushRibbon(listOf(2.00, 3.00), GamePhase.BETTING_OPEN)
            assertEquals(listOf("50.00"), platform.setTextHistory)
            val tapsAfterRound1 = platform.gestureTaps.size
            assertTrue(tapsAfterRound1 >= 1)

            // Round 1 enters flight
            pushRibbon(listOf(2.00, 3.00), GamePhase.IN_FLIGHT)

            // Round 1 crashes at 3.50x (> 2.0x target) but balance is unreadable and no win banner -> stays PENDING/UNVERIFIED in Round 1
            pushRibbon(listOf(3.50, 2.00, 3.00), GamePhase.CRASHED, autoCashOutState = SwitchState.UNREADABLE)

            // Round 1 bet is pending settlement (never falsely marked lost or won)
            assertEquals(50.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)

            // Round 2 opens -> Decoupled from pending settlement: places Bet #2!
            pushRibbon(listOf(3.50, 2.00, 3.00), GamePhase.BETTING_OPEN)
            assertTrue("Round 2 bet must be placed without redundant stake edit", platform.gestureTaps.size > tapsAfterRound1)
            assertTrue("Round 2 must have an active bet", engine.hasActiveBetLock())

            // Round 2 flies and crashes at 1.15x (loss)
            pushRibbon(listOf(3.50, 2.00, 3.00), GamePhase.IN_FLIGHT)
            pushRibbon(listOf(1.15, 3.50, 2.00), GamePhase.CRASHED)

            // Round 2's crash at 1.15x MUST settle Round 2's bet (advancing stake to 100.00, losses = 1)
            // It MUST NOT settle or corrupt Round 1's earlier pending bet with 1.15x!
            assertEquals(100.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            // Verify Round 2 was recorded with its own crash (1.15x) and Round 1 was recorded with its own crash (3.50x)
            val rounds = repo.getRecentRounds()
            val r1Record = rounds.firstOrNull { it.crashMultiplier == 3.50 }
            val r2Record = rounds.firstOrNull { it.crashMultiplier == 1.15 }
            assertNotNull("Round 1 record with 3.50x must exist", r1Record)
            assertNotNull("Round 2 record with 1.15x must exist", r2Record)
            assertEquals("Round 2 must be settled as loss", false, r2Record!!.won)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }
}
