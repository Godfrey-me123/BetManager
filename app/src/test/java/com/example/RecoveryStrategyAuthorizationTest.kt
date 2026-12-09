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
import com.example.data.model.CustomPatternStrategy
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
class RecoveryStrategyAuthorizationTest {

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
        scheduler: TestCoroutineScheduler
    ) {
        val dispatcher = StandardTestDispatcher(scheduler)
        val deadline = System.currentTimeMillis() + 3000L
        while ((kotlin.math.abs(engine.state.value.currentStake - expectedStake) > 0.01 ||
                !engine.state.value.isRunning ||
                !engine.state.value.monitorStatusLabel.startsWith("Baseline set")) &&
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
        betTarget: UiTarget
    ): ScreenMap = ScreenMap(
        timestampMs = timeMs,
        packageName = "com.android.chrome",
        phase = phase,
        ribbonMultipliers = ribbon,
        stakeField = stakeTarget,
        betButton = if (phase == GamePhase.BETTING_OPEN) betTarget else null,
        autoCashOutState = SwitchState.ON,
        autoCashOutTarget = 2.0
    )

    private fun buildPinkStrategy(): CustomPatternStrategy = CustomPatternStrategy(
        name = "Pink Strategy",
        isEnabled = true,
        strategyGroup = StrategyGroup.COLOR_SEQUENCE,
        strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
        colorMatchDirection = ColorMatchDirection.HORIZONTAL,
        colorSequenceCsv = "Pink",
        targetGameId = "ALL"
    )

    @Test
    fun `recovery active without qualifying signal places no bet and preserves progressed stake until fresh signal arrives`() = runTest {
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
                    baseStake = 100.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.USE_STRATEGY_RULES,
                    continuousRecoveryPinkAbove10x = true
                ).normalized()
            )
            repo.saveCustomStrategy(buildPinkStrategy())

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "20.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)

            var currentRibbon = listOf(1.50, 2.20)
            val platform = FakePlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                screenMapProvider = { snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget) }
            }

            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            suspend fun pushRibbon(ribbon: List<Double>, phase: GamePhase = GamePhase.BETTING_OPEN) {
                testScheduler.advanceTimeBy(4000L)
                currentRibbon = ribbon
                val liveStakeTarget = stakeTarget.copy(text = platform.currentStakeText ?: stakeTarget.text)
                engine.handleScreenEvent(snapshot(testScheduler.currentTime, ribbon, phase, liveStakeTarget, betTarget))
                testScheduler.advanceUntilIdle()
            }

            engine.start()
            runCurrent()
            awaitEngineReady(engine, 100.0, testScheduler)

            // 1. Pink signal 12.00x -> places base stake 100.00
            pushRibbon(listOf(12.00, 1.50, 2.20))
            assertEquals(listOf("100.00"), platform.setTextHistory)
            assertEquals(1, platform.gestureTaps.size)

            // 2. Confirmed LOSS at 1.30x -> activates continuous recovery, doubles stake to 200.00, and pre-edits box;
            // Non-qualifying crash -> MUST NOT force a bet!
            pushRibbon(listOf(1.30, 12.00, 1.50))
            assertTrue(engine.state.value.isContinuousRecoveryActive)
            assertEquals(200.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertFalse("No bet without qualifying signal during active recovery", engine.hasActiveBetLock())
            assertEquals(1, platform.gestureTaps.size)
            assertEquals("200.00", platform.currentStakeText)

            // 3. Subsequent non-qualifying rounds (1.40x, 3.10x) -> STILL no bet, stake preserved & pre-edited at 200.00!
            pushRibbon(listOf(1.40, 1.30, 12.00))
            pushRibbon(listOf(3.10, 1.40, 1.30))
            assertFalse(engine.hasActiveBetLock())
            assertEquals(200.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(1, platform.gestureTaps.size)

            // 4. Fresh Pink signal 14.50x arrives -> NOW authorizes instant bet using pre-edited 200.00 stake!
            pushRibbon(listOf(14.50, 3.10, 1.40))
            assertTrue(engine.hasActiveBetLock())
            assertEquals(2, platform.gestureTaps.size)
            assertEquals(listOf("100.00", "200.00"), platform.setTextHistory)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `BET_EVERY_ROUND mode explicitly bets on every new round while preserving progression`() = runTest {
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

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "10.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)

            var currentRibbon = listOf(1.80, 2.50)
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
            awaitEngineReady(engine, 50.0, testScheduler)

            // Round 1 -> places 50.00
            pushRibbon(listOf(1.80, 2.50), GamePhase.BETTING_OPEN)
            assertEquals(listOf("50.00"), platform.setTextHistory)

            // Round 1 crashes at 1.25x (loss) -> Round 2 opens -> bets 100.00 without waiting for pattern
            pushRibbon(listOf(1.25, 1.80, 2.50), GamePhase.BETTING_OPEN)
            assertEquals(listOf("50.00", "100.00"), platform.setTextHistory)
            assertEquals(100.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }
}
