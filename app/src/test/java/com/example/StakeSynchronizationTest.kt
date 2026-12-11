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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StakeSynchronizationTest {

    private class ScriptedStakePlatform(
        var clockMs: () -> Long
    ) : DriverPlatform {
        override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
        override val preferRealTouchGesture: Boolean = true

        var screenMapProvider: (() -> ScreenMap)? = null
        var focusedTarget: UiTarget? = null
        var currentStakeText: String? = null
        var overrideStakeOnSet: String? = null
        var rejectSetText: Boolean = false
        var confirmOnTap: Boolean = true
        var betAccepted: Boolean = false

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

        override fun findNode(query: String, editableOnly: Boolean): UiTarget? =
            scanScreen().stakeField

        override fun findFocusedInput(): UiTarget? = focusedTarget
        override fun hasImeWindow(): Boolean = false

        override fun performNodeClick(nodeId: String): Boolean {
            gestureTaps += 500f to 500f
            return true
        }

        override fun performSetText(nodeId: String, text: String): Boolean {
            if (rejectSetText) return false
            val written = overrideStakeOnSet ?: text
            currentStakeText = written
            setTextHistory += written
            focusedTarget = focusedTarget?.copy(text = written)
            return true
        }

        override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
            gestureTaps += x to y
            if (confirmOnTap && x >= 450f) {
                betAccepted = true
            }
            return true
        }

        override fun performGlobalBack(): Boolean = true
    }

    private fun setupEnv(
        context: Context,
        scheduler: TestCoroutineScheduler,
        platform: ScriptedStakePlatform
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
    fun `base stake sync first doubling consecutive losses and min max clamping synchronize accurately`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "1.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(2.50, 3.10)
        var currentBalance = 5000.0
        val platform = ScriptedStakePlatform { testScheduler.currentTime }.apply {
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
                    baseStake = 20.0,
                    minStake = 15.0,
                    maxStake = 70.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()
            assertEquals(20.0, engine.state.value.currentStake, 0.01)

            // Round 1: enters exact base stake 20.00 and records ActiveBetRecord.stake = 20.0
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("20.00"), platform.setTextHistory)
            assertEquals(20.0, repo.getGameSessionSnapshot()?.activeBet?.stake ?: -1.0, 0.01)

            // Loss 1 -> doubles to 40.00
            platform.betAccepted = false
            currentBalance -= 20.0
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.20, 2.50, 3.10)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(40.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            // Async syncStakeWithConfig while in recovery must NOT reset or overwrite 40.00 back to baseStake!
            engine.syncStakeWithConfig(resetProgression = false)
            testScheduler.advanceUntilIdle()
            assertEquals(40.0, engine.state.value.currentStake, 0.01)

            // Round 2: enters updated 40.00 before next signal/bet
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("20.00", "40.00"), platform.setTextHistory)
            assertEquals(40.0, repo.getGameSessionSnapshot()?.activeBet?.stake ?: -1.0, 0.01)

            // Loss 2 -> 40 * 2 = 80, clamped to configured maxStake 70.00
            platform.betAccepted = false
            currentBalance -= 40.0
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.30, 1.20, 2.50)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(70.0, engine.state.value.currentStake, 0.01)
            assertEquals(2, engine.state.value.consecutiveLosses)

            // Round 3: enters clamped 70.00
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("20.00", "40.00", "70.00"), platform.setTextHistory)
            assertEquals(70.0, repo.getGameSessionSnapshot()?.activeBet?.stake ?: -1.0, 0.01)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `actual entered stake mismatch aborts safely without submitting bet or advancing progression`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "1.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        val platform = ScriptedStakePlatform { testScheduler.currentTime }.apply {
            focusedTarget = stakeTarget
            currentStakeText = "1.00"
            // Game field ignores "50.00" and leaves "99.00" -> readback verification must FAIL and abort!
            overrideStakeOnSet = "99.00"
            screenMapProvider = {
                ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    phase = currentPhase,
                    balance = 5000.0,
                    ribbonMultipliers = listOf(2.40, 3.00),
                    autoCashOutState = SwitchState.ON,
                    autoCashOutTarget = 2.0,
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
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()

            val tapsBefore = platform.gestureTaps.count { it.first >= 450f }
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            val betButtonTaps = platform.gestureTaps.count { it.first >= 450f } - tapsBefore
            assertEquals("Must abort without tapping Bet when entered stake mismatches", 0, betButtonTaps)
            assertFalse("Aborted mismatch must not lock bet", engine.hasActiveBetLock())
            assertEquals(50.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)
            assertTrue(repo.getRecentRounds().any { it.strategyName == "NO BET" && it.won == null })

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `manual BET hand and automatic betting share duplicate lock without corrupting stake`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "1.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(2.40, 3.00)
        var currentBalance = 5000.0
        val platform = ScriptedStakePlatform { testScheduler.currentTime }.apply {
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
                    baseStake = 30.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )
            // Seed existing 1-loss recovery stake = 60.0
            repo.saveSessionProgression(60.0, 1, 30.0)
            engine.start()
            runCurrent()
            testScheduler.advanceUntilIdle()
            assertEquals(60.0, engine.state.value.currentStake, 0.01)

            // Manual BET HAND places a bet in round -> uses 60.00 and blocks duplicate manual or auto bet in same round
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            var firstManualOk: Boolean? = null
            engine.triggerManualHandBet { ok, _ -> firstManualOk = ok }
            testScheduler.advanceUntilIdle()
            assertEquals(true, firstManualOk)
            assertEquals(listOf("60.00"), platform.setTextHistory)

            var secondManualOk: Boolean? = null
            engine.triggerManualHandBet { ok, _ -> secondManualOk = ok }
            testScheduler.advanceUntilIdle()
            assertEquals(false, secondManualOk)
            assertEquals(1, platform.setTextHistory.size)

            // Loss in round -> advances 60.0 -> 120.0 cleanly once
            platform.betAccepted = false
            currentBalance -= 60.0
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(1.15, 2.40, 3.00)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(120.0, engine.state.value.currentStake, 0.01)
            assertEquals(2, engine.state.value.consecutiveLosses)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `fast set-text edit reaches BET tap under 250ms virtual time and keyboard close uses one post-Back scan under 500ms`() = runTest {
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        // 1) Fast ACTION_SET_TEXT path
        var fastScans = 0
        var fastBetAccepted = false
        val fastPlatform = object : DriverPlatform {
            override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
            override val preferRealTouchGesture: Boolean = true
            var currentStakeText: String? = "10.00"
            var focusedTarget: UiTarget? = stakeTarget
            val tapTimes = mutableListOf<Long>()
            override fun currentTimeMs(): Long = testScheduler.currentTime
            override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)
            override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
                fastScans++
                testScheduler.advanceTimeBy(10L)
                return ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    phase = GamePhase.BETTING_OPEN,
                    balance = 5000.0,
                    stakeField = stakeTarget.copy(text = currentStakeText ?: "10.00"),
                    betButton = if (fastBetAccepted) null else betTarget,
                    cancelButton = if (fastBetAccepted) cancelTarget else null
                )
            }
            override fun findNode(query: String, editableOnly: Boolean): UiTarget? = scanScreen().stakeField
            override fun findFocusedInput(): UiTarget? = focusedTarget
            override fun hasImeWindow(): Boolean = false
            override fun performNodeClick(nodeId: String): Boolean = true
            override fun performSetText(nodeId: String, text: String): Boolean {
                currentStakeText = text
                focusedTarget = stakeTarget.copy(text = text, isFocused = true)
                return true
            }
            override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
                kotlinx.coroutines.delay(20L)
                tapTimes += testScheduler.currentTime
                if (x >= 450f) fastBetAccepted = true
                return true
            }
            override fun performGlobalBack(): Boolean = true
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fastSeq = com.example.data.engine.BetSequence(
            AutoTouchDriver(fastPlatform),
            ScanScheduler(fastPlatform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime }),
            timeProvider = { testScheduler.currentTime }
        )
        val fastRes = fastSeq.execute(
            config = StrategyConfig(baseStake = 50.0),
            stake = 50.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = com.example.data.engine.StrategyDecision(true, "Signal", "ok"),
            signalDetectedAtMs = testScheduler.currentTime,
            executionRequestedAtMs = testScheduler.currentTime,
            ownershipAcquiredAtMs = testScheduler.currentTime
        )
        assertTrue(fastRes.placed)
        assertTrue(fastRes.confirmed)
        assertEquals("Fast path should run only PRE_BET_S2 + CONFIRM_S3 scans", 2, fastScans)
        assertTrue("Fast path signalToTapTotalMs (${fastRes.timings.signalToTapTotalMs}ms) must be < 250ms", fastRes.timings.signalToTapTotalMs < 250L)

        // 2) Keyboard-open fallback path: touch opens IME, Back dismisses IME, ONE post-Back scan + verifyStakeImmediatelyBeforeTap -> tap
        var kbScans = 0
        var kbBetAccepted = false
        var kbIme = false
        var setTextCalls = 0
        var backCalls = 0
        val kbPlatform = object : DriverPlatform {
            override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
            override val preferRealTouchGesture: Boolean = true
            var currentStakeText: String? = "10.00"
            var focusedTarget: UiTarget? = stakeTarget
            override fun currentTimeMs(): Long = testScheduler.currentTime
            override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)
            override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
                kbScans++
                testScheduler.advanceTimeBy(15L)
                return ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    phase = GamePhase.BETTING_OPEN,
                    balance = 5000.0,
                    hasImeWindow = kbIme,
                    stakeField = stakeTarget.copy(text = currentStakeText ?: "10.00"),
                    betButton = if (kbBetAccepted) null else betTarget,
                    cancelButton = if (kbBetAccepted) cancelTarget else null
                )
            }
            override fun findNode(query: String, editableOnly: Boolean): UiTarget? = scanScreen().stakeField
            override fun findFocusedInput(): UiTarget? = focusedTarget
            override fun hasImeWindow(): Boolean = kbIme
            override fun performNodeClick(nodeId: String): Boolean = true
            override fun performSetText(nodeId: String, text: String): Boolean {
                setTextCalls++
                if (setTextCalls == 1) return false // Force touch fallback -> opens keyboard
                currentStakeText = text
                focusedTarget = stakeTarget.copy(text = text, isFocused = true)
                return true
            }
            override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
                kotlinx.coroutines.delay(20L)
                if (x < 450f) {
                    kbIme = true
                } else {
                    kbBetAccepted = true
                }
                return true
            }
            override fun performGlobalBack(): Boolean {
                backCalls++
                kbIme = false
                return true
            }
        }
        val kbSeq = com.example.data.engine.BetSequence(
            AutoTouchDriver(kbPlatform),
            ScanScheduler(kbPlatform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime }),
            timeProvider = { testScheduler.currentTime }
        )
        val kbRes = kbSeq.execute(
            config = StrategyConfig(baseStake = 50.0),
            stake = 50.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = com.example.data.engine.StrategyDecision(true, "Signal", "ok"),
            signalDetectedAtMs = testScheduler.currentTime,
            executionRequestedAtMs = testScheduler.currentTime,
            ownershipAcquiredAtMs = testScheduler.currentTime
        )
        assertTrue(kbRes.placed)
        assertTrue(kbRes.confirmed)
        assertEquals("Should fire Back once to close IME", 1, backCalls)
        assertEquals("Keyboard-close path should use PRE_BET_S2 + 1 post-Back scan + CONFIRM_S3 = 3 scans", 3, kbScans)
        val postSyncToTapMs = kbRes.timings.betTapDispatchedAtMs - kbRes.timings.stakeSyncCompletedAtMs
        assertTrue("Post-keyboard-close to BET tap (${postSyncToTapMs}ms) must be < 500ms", postSyncToTapMs < 500L)
        assertTrue("Full keyboard-fallback signalToTapTotalMs (${kbRes.timings.signalToTapTotalMs}ms) must be < 500ms", kbRes.timings.signalToTapTotalMs < 500L)

        // 3) Verify 150ms Bet debounce guard still blocks duplicate taps inside the debounce window
        val debounceDriver = AutoTouchDriver(fastPlatform)
        val firstTap = debounceDriver.clickTarget(
            target = betTarget,
            debounceMs = 150L,
            debounceGroup = "bet",
            sourceFunction = "BetSequence.execute.tapBet",
            actionType = com.example.service.TouchActionType.BET_TAP
        )
        testScheduler.advanceTimeBy(50L)
        val duplicateWithinWindow = debounceDriver.clickTarget(
            target = betTarget,
            debounceMs = 150L,
            debounceGroup = "bet",
            sourceFunction = "BetSequence.execute.tapBet",
            actionType = com.example.service.TouchActionType.BET_TAP
        )
        assertTrue("First Bet tap should succeed", firstTap.isDispatched)
        assertEquals(
            "Duplicate Bet tap within 150ms debounce window must be blocked",
            com.example.service.ClickOutcome.SKIPPED_DEBOUNCE,
            duplicateWithinWindow.outcome
        )
        assertFalse("Duplicate Bet tap must not dispatch", duplicateWithinWindow.isDispatched)
        testScheduler.advanceTimeBy(120L)
        val afterDebounceWindow = debounceDriver.clickTarget(
            target = betTarget,
            debounceMs = 150L,
            debounceGroup = "bet",
            sourceFunction = "BetSequence.execute.tapBet",
            actionType = com.example.service.TouchActionType.BET_TAP
        )
        assertTrue("Bet tap after 150ms debounce window should succeed", afterDebounceWindow.isDispatched)
    }
}
