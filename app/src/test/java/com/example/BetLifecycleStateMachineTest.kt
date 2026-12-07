package com.example

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.engine.AutomationEngine
import com.example.data.engine.BetLifecycleState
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BetLifecycleStateMachineTest {

    private class LifecyclePlatform(
        var clockMs: () -> Long
    ) : DriverPlatform {
        override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
        override val preferRealTouchGesture: Boolean = true

        var screenMapProvider: (() -> ScreenMap)? = null
        var focusedTarget: UiTarget? = null
        var currentStakeText: String? = null
        var betAccepted: Boolean = false
        var confirmOnTap: Boolean = true
        var failTapDispatch: Boolean = false
        var stageOutInFlightOnConfirmPoll: Boolean = false

        val setTextHistory = mutableListOf<String>()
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
            return base.copy(stakeField = syncedStakeField)
        }

        override fun findNode(query: String, editableOnly: Boolean): UiTarget? = scanScreen().stakeField
        override fun findFocusedInput(): UiTarget? = focusedTarget
        override fun hasImeWindow(): Boolean = false

        override fun performNodeClick(nodeId: String): Boolean {
            if (failTapDispatch) return false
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
            if (failTapDispatch) return false
            gestureTaps += x to y
            if (x >= 450f && confirmOnTap) {
                betAccepted = true
            } else if (x >= 450f && stageOutInFlightOnConfirmPoll) {
                val base = screenMapProvider?.invoke()
                if (base != null) {
                    val prevProvider = screenMapProvider
                    screenMapProvider = {
                        prevProvider!!.invoke().copy(phase = GamePhase.IN_FLIGHT, betButton = null)
                    }
                }
            }
            return true
        }

        override fun performGlobalBack(): Boolean = true
    }

    private fun setupEnv(
        context: Context,
        scheduler: TestCoroutineScheduler,
        platform: LifecyclePlatform
    ): Triple<BetManagerDatabase, BetManagerRepository, AutomationEngine> {
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        val repo = BetManagerRepository(context, db.betManagerDao())
        val dispatcher = StandardTestDispatcher(scheduler)
        val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
        engine.attachAccessibility(
            AutoTouchDriver(platform),
            ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { scheduler.currentTime })
        )
        return Triple(db, repo, engine)
    }

    @Test
    fun `monotonic lifecycle transitions through confirmed placement loss recovery and verified win`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "1.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(2.40, 3.00)
        var currentBalance = 5000.0
        var currentWinBanner: Double? = null
        var currentCashOutMult: Double? = null
        val platform = LifecyclePlatform { testScheduler.currentTime }.apply {
            focusedTarget = stakeTarget
            currentStakeText = "1.00"
            screenMapProvider = {
                ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    phase = currentPhase,
                    balance = currentBalance,
                    ribbonMultipliers = currentRibbon,
                    autoCashOutState = SwitchState.ON,
                    autoCashOutTarget = 2.0,
                    winBannerAmount = currentWinBanner,
                    cashedOutMultiplier = currentCashOutMult,
                    stakeField = stakeTarget,
                    betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                    cancelButton = if (betAccepted) cancelTarget else null
                )
            }
        }

        val (db, repo, engine) = setupEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 25.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()
            assertEquals(BetLifecycleState.WAITING_FOR_SIGNAL, engine.state.value.betLifecycleState)

            // Open round -> confirms bet and reaches WAITING_FOR_RESULT
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(BetLifecycleState.WAITING_FOR_RESULT, engine.state.value.betLifecycleState)
            assertEquals(
                listOf(
                    BetLifecycleState.SIGNAL_CONFIRMED,
                    BetLifecycleState.BET_REQUESTED,
                    BetLifecycleState.BET_DISPATCHED,
                    BetLifecycleState.BET_CONFIRMED,
                    BetLifecycleState.WAITING_FOR_RESULT
                ),
                engine.state.value.betLifecycleHistory
            )

            // Duplicate scan in same BETTING_OPEN round -> blocked (no duplicate tap, no state regression)
            testScheduler.advanceTimeBy(300L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(1, platform.setTextHistory.size)
            assertEquals(BetLifecycleState.WAITING_FOR_RESULT, engine.state.value.betLifecycleState)

            // Confirmed loss (1.30x) -> SETTLED -> WAITING_FOR_SIGNAL and stake doubled to 50.00
            platform.betAccepted = false
            currentBalance -= 25.0
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.30, 2.40, 3.00)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(BetLifecycleState.WAITING_FOR_SIGNAL, engine.state.value.betLifecycleState)
            assertEquals(50.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertTrue(engine.state.value.betLifecycleHistory.contains(BetLifecycleState.SETTLED))

            // Next round -> bets 50.00 and gets verified win (2.60x + win banner + payout) -> resets to 25.00
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("25.00", "50.00"), platform.setTextHistory)
            assertEquals(BetLifecycleState.WAITING_FOR_RESULT, engine.state.value.betLifecycleState)

            platform.betAccepted = false
            currentBalance += 50.0
            currentWinBanner = 100.0
            currentCashOutMult = 2.0
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(2.60, 1.30, 2.40)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals(BetLifecycleState.WAITING_FOR_SIGNAL, engine.state.value.betLifecycleState)
            assertEquals(25.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `disabled bet failure tap dispatch failure and stage-out timeout never enter BET_CONFIRMED`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "1.00", isEditable = true, isClickable = true)
        val disabledBetTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isEnabled = false, isClickable = true)
        val enabledBetTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isEnabled = true, isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentBetTarget = disabledBetTarget
        var currentRibbon = listOf(2.40, 3.00)
        val platform = LifecyclePlatform { testScheduler.currentTime }.apply {
            focusedTarget = stakeTarget
            currentStakeText = "1.00"
            confirmOnTap = false
            screenMapProvider = {
                ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    phase = currentPhase,
                    balance = 5000.0,
                    ribbonMultipliers = currentRibbon,
                    autoCashOutState = SwitchState.ON,
                    autoCashOutTarget = 2.0,
                    stakeField = stakeTarget,
                    betButton = if (currentPhase == GamePhase.BETTING_OPEN) currentBetTarget else null
                )
            }
        }

        val (db, repo, engine) = setupEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 20.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()

            // Case 1: Disabled Bet button -> never dispatches tap, never enters BET_DISPATCHED/BET_CONFIRMED, stays WAITING_FOR_SIGNAL
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(BetLifecycleState.WAITING_FOR_SIGNAL, engine.state.value.betLifecycleState)
            assertFalse(engine.state.value.betLifecycleHistory.contains(BetLifecycleState.BET_DISPATCHED))
            assertFalse(engine.state.value.betLifecycleHistory.contains(BetLifecycleState.BET_CONFIRMED))

            // Case 2: Failed tap dispatch -> aborts cleanly before BET_DISPATCHED, returns to WAITING_FOR_SIGNAL
            currentBetTarget = enabledBetTarget
            platform.failTapDispatch = true
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.90, 2.40, 3.00)
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(BetLifecycleState.WAITING_FOR_SIGNAL, engine.state.value.betLifecycleState)
            assertFalse(engine.state.value.betLifecycleHistory.contains(BetLifecycleState.BET_DISPATCHED))
            assertFalse(engine.state.value.betLifecycleHistory.contains(BetLifecycleState.BET_CONFIRMED))

            // Case 3: Stage-out timeout -> enters BET_DISPATCHED only, never BET_CONFIRMED, resolves to NO BET (WAITING_FOR_SIGNAL)
            platform.failTapDispatch = false
            platform.stageOutInFlightOnConfirmPoll = true
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(2.10, 1.90, 2.40)
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(BetLifecycleState.BET_DISPATCHED, engine.state.value.betLifecycleState)
            assertFalse(engine.state.value.betLifecycleHistory.contains(BetLifecycleState.BET_CONFIRMED))

            // Disproved on CRASHED with unchanged balance -> resolves NO BET -> returns cleanly to WAITING_FOR_SIGNAL
            platform.screenMapProvider = {
                ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    phase = GamePhase.CRASHED,
                    balance = 5000.0,
                    ribbonMultipliers = listOf(1.40, 2.10, 1.90),
                    autoCashOutState = SwitchState.ON,
                    autoCashOutTarget = 2.0,
                    stakeField = stakeTarget
                )
            }
            testScheduler.advanceTimeBy(2000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(BetLifecycleState.WAITING_FOR_SIGNAL, engine.state.value.betLifecycleState)
            assertFalse(engine.state.value.betLifecycleHistory.contains(BetLifecycleState.BET_CONFIRMED))
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)
            assertTrue(repo.getRecentRounds().any { it.strategyName == "NO BET" && it.won == null })

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }
}
