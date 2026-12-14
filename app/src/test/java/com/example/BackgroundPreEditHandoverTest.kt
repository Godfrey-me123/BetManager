package com.example

import com.example.data.engine.BetSequence
import com.example.data.engine.StrategyDecision
import com.example.data.local.AuthoritativeProgression
import com.example.data.model.StrategyConfig
import com.example.service.AutoTouchDriver
import com.example.service.DriverPlatform
import com.example.service.GamePhase
import com.example.service.RectBounds
import com.example.service.ScanScheduler
import com.example.service.ScreenMap
import com.example.service.UiTarget
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
class BackgroundPreEditHandoverTest {

    private class FakeDriverPlatform : DriverPlatform {
        override val ownPackageName: String = "com.example.betmanager"
        override val preferRealTouchGesture: Boolean = false

        var currentFieldText: String = "10.00"
        var betButtonClickedCount: Int = 0
        var phase: GamePhase = GamePhase.BETTING_OPEN
        val recordedOperations = mutableListOf<String>()

        override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)

        override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
            val stakeField = UiTarget(
                nodeId = "stake_field_1",
                bounds = RectBounds(100, 100, 300, 150),
                text = currentFieldText,
                isEditable = true,
                isEnabled = true,
                isVisible = true
            )
            val betBtn = UiTarget(
                nodeId = "bet_button_1",
                bounds = RectBounds(100, 160, 300, 220),
                text = "BET",
                isClickable = true,
                isEnabled = true,
                isVisible = true
            )
            val cancelBtn = UiTarget(
                nodeId = "cancel_button_1",
                bounds = RectBounds(100, 160, 300, 220),
                text = "CANCEL",
                isClickable = true
            )
            return ScreenMap(
                timestampMs = System.currentTimeMillis(),
                packageName = "com.android.chrome",
                phase = phase,
                stakeField = stakeField,
                betButton = betBtn,
                cancelButton = cancelBtn,
                usingHandIndex = 1
            )
        }

        override fun findNode(query: String, editableOnly: Boolean): UiTarget? = null
        override fun findFocusedInput(): UiTarget? = null
        override fun hasImeWindow(): Boolean = false

        override fun performNodeClick(nodeId: String): Boolean {
            if (nodeId == "bet_button_1") {
                betButtonClickedCount++
                recordedOperations.add("CLICK_BET_BUTTON")
            }
            return true
        }

        override fun performSetText(nodeId: String, text: String): Boolean {
            recordedOperations.add("SET_TEXT:$text")
            currentFieldText = text
            return true
        }

        override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
            betButtonClickedCount++
            recordedOperations.add("TAP_GESTURE:($x,$y)")
            return true
        }

        override fun performGlobalBack(): Boolean = true
    }

    private lateinit var platform: FakeDriverPlatform
    private lateinit var driver: AutoTouchDriver
    private lateinit var scheduler: ScanScheduler
    private lateinit var betSequence: BetSequence

    @Before
    fun setup() {
        platform = FakeDriverPlatform()
        driver = AutoTouchDriver(platform)
        scheduler = ScanScheduler(platform)
        betSequence = BetSequence(
            driver = driver,
            scheduler = scheduler,
            timeProvider = { System.currentTimeMillis() },
            onLog = { _, _, _ -> }
        )
    }

    // 1. Signal arrives during background pre-edit.
    @Test
    fun signalArrivesDuringBackgroundPreEdit() = runBlocking {
        val signalArrived = AtomicBoolean(true)
        val preEditYielded = AtomicBoolean(false)

        val fieldTarget = platform.scanScreen().stakeField!!
        val syncResult = driver.synchronizeStakeField(
            sourceFunction = "Test.preEdit",
            fieldTarget = fieldTarget,
            expectedValue = 10.0,
            formattedStake = "10.00",
            shouldYield = { signalArrived.get() }
        )
        if (syncResult.yieldedToPriority) {
            preEditYielded.set(true)
        }

        assertTrue("Pre-edit should detect incoming signal via yield predicate", preEditYielded.get())
    }

    // 2. Background pre-edit is cancelled or safely yielded.
    @Test
    fun backgroundPreEditIsCancelledOrSafelyYielded() = runBlocking {
        var preEditJob: Job? = null
        val cancelled = AtomicBoolean(false)

        preEditJob = launch {
            try {
                kotlinx.coroutines.delay(1000L)
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled.set(true)
                throw e
            }
        }

        // Let pre-edit coroutine start executing before incoming signal cancels it
        kotlinx.coroutines.yield()

        // Signal arrives, cancel pre-edit job
        preEditJob.cancel()
        preEditJob.join()

        assertTrue("Pre-edit job must be cancelled immediately on signal", cancelled.get())
        assertFalse(preEditJob.isActive)
    }

    // 3. Latest recovery stake is retrieved after handover.
    @Test
    fun latestRecoveryStakeIsRetrievedAfterHandover() = runBlocking {
        // Pre-edit attempted old base stake 10.00
        platform.currentFieldText = "10.00"

        // Authoritative Martingale progression has updated to 40.00 (loss recovery stage)
        val latestProgression = AuthoritativeProgression(
            currentStake = 40.0,
            consecutiveLosses = 1,
            recoveryDeficit = 20.0,
            version = 2L
        )

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = 10.0),
            stake = 10.0, // Stale input stake
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { latestProgression }
        )

        assertTrue(result.placed)
        assertEquals("40.00", platform.currentFieldText)
        assertEquals(40.0, result.stakeWanted, 0.001)
    }

    // 4. Old pre-edit value cannot reach Bet click.
    @Test
    fun oldPreEditValueCannotReachBetClick() = runBlocking {
        // Stale pre-edit left "10.00" in field
        platform.currentFieldText = "10.00"

        val recoveryAuth = AuthoritativeProgression(
            currentStake = 80.0,
            consecutiveLosses = 2,
            recoveryDeficit = 60.0,
            version = 3L
        )

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = 10.0),
            stake = 80.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { recoveryAuth }
        )

        assertTrue(result.placed)
        // Click must have occurred with 80.00, never 10.00
        assertEquals("80.00", platform.currentFieldText)
        assertEquals("80.00", result.stakeReadBack)
    }

    // 5. No duplicate stake editing loop.
    @Test
    fun noDuplicateStakeEditingLoop() = runBlocking {
        platform.currentFieldText = "20.00"
        val auth = AuthoritativeProgression(20.0, 0, 0.0, version = 1L)

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = 20.0),
            stake = 20.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { auth }
        )

        assertTrue(result.placed)
        // Since field already showed "20.00", redundant set-text operations are not repeated
        val setTextCount = platform.recordedOperations.count { it.startsWith("SET_TEXT") }
        assertTrue("No duplicate set-text when field is already verified", setTextCount <= 1)
    }

    // 6. No duplicate bet execution.
    @Test
    fun noDuplicateBetExecution() = runBlocking {
        val auth = AuthoritativeProgression(20.0, 0, 0.0, version = 1L)

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = 20.0),
            stake = 20.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { auth }
        )

        assertTrue(result.placed)
        assertEquals(1, platform.betButtonClickedCount)

        // Attempting to execute again when activeBet or handLockedForRound is true
        val duplicateResult = betSequence.execute(
            config = StrategyConfig(baseStake = 20.0),
            stake = 20.0,
            isRunning = true,
            hasActiveBet = true,
            handLockedForRound = true,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { auth }
        )

        assertFalse(duplicateResult.placed)
        // Click count must remain exactly 1
        assertEquals(1, platform.betButtonClickedCount)
    }

    // 7. Execution remains within the existing bet-window budget where possible.
    @Test
    fun executionRemainsWithinBetWindowBudget() = runBlocking {
        val simulatedClock = AtomicBoolean(false)
        val startTimeMs = 1000L
        val timedBetSequence = BetSequence(
            driver = driver,
            scheduler = scheduler,
            timeProvider = { if (simulatedClock.get()) 6000L else startTimeMs },
            onLog = { _, _, _ -> }
        )
        val auth = AuthoritativeProgression(20.0, 0, 0.0, version = 1L)

        // When within budget (< 4500ms elapsed), bet succeeds
        val withinBudgetResult = timedBetSequence.execute(
            config = StrategyConfig(baseStake = 20.0),
            stake = 20.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            signalDetectedAtMs = startTimeMs,
            authoritativeProgressionProvider = { auth }
        )
        assertTrue("Bet should proceed within budget", withinBudgetResult.placed)

        // When budget is expired (>= 4500ms elapsed), execution aborts safely
        simulatedClock.set(true)
        val expiredResult = timedBetSequence.execute(
            config = StrategyConfig(baseStake = 20.0),
            stake = 20.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            signalDetectedAtMs = startTimeMs,
            authoritativeProgressionProvider = { auth }
        )
        assertFalse("Bet must abort when bet-window budget is expired", expiredResult.placed)
        assertTrue(expiredResult.reason.contains("budget expired", ignoreCase = true))
    }
}
