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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StakeEditingAndBetClickOrderTest {

    private class FakeDriverPlatform : DriverPlatform {
        override val ownPackageName: String = "com.example.betmanager"
        override val preferRealTouchGesture: Boolean = false

        var currentFieldText: String = "10.00"
        var fieldEditable: Boolean = true
        var betButtonClickedCount: Int = 0
        var setTextSucceeds: Boolean = true
        var clickSucceeds: Boolean = true
        var phase: GamePhase = GamePhase.BETTING_OPEN
        var simulateReadBackMismatch: Boolean = false

        val recordedOperations = mutableListOf<String>()

        override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)

        override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
            val displayedText = if (simulateReadBackMismatch) "999.00" else currentFieldText
            val stakeField = UiTarget(
                nodeId = "stake_field_1",
                bounds = RectBounds(100, 100, 300, 150),
                text = displayedText,
                isEditable = fieldEditable,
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
            return clickSucceeds
        }

        override fun performSetText(nodeId: String, text: String): Boolean {
            recordedOperations.add("SET_TEXT:$text")
            if (setTextSucceeds) {
                currentFieldText = text
                return true
            }
            return false
        }

        override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
            betButtonClickedCount++
            recordedOperations.add("TAP_GESTURE:($x,$y)")
            return clickSucceeds
        }

        override fun performGlobalBack(): Boolean = true
    }

    private lateinit var platform: FakeDriverPlatform
    private lateinit var driver: AutoTouchDriver
    private lateinit var scheduler: ScanScheduler
    private lateinit var betSequence: BetSequence

    private val EXPECTED_5_STEPS = listOf(
        "AUTHORITATIVE STAKE READ",
        "STAKE FIELD SYNCHRONIZATION",
        "STAKE READ-BACK VERIFICATION",
        "PROGRESSION VERSION VALIDATION",
        "BET BUTTON CLICK"
    )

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

    // 1. Base stake is synchronized before Bet click.
    @Test
    fun baseStakeSynchronizedBeforeBetClick() = runBlocking {
        platform.currentFieldText = "5.00"
        val baseStake = 20.0
        val auth = AuthoritativeProgression(
            currentStake = baseStake,
            consecutiveLosses = 0,
            recoveryDeficit = 0.0,
            version = 1L
        )

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = baseStake),
            stake = baseStake,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { auth }
        )

        assertTrue(result.placed)
        assertEquals(1, platform.betButtonClickedCount)
        assertEquals("20.00", platform.currentFieldText)
        assertEquals(EXPECTED_5_STEPS, result.operationOrder)
    }

    // 2. First recovery stake is synchronized before Bet click.
    @Test
    fun firstRecoveryStakeSynchronizedBeforeBetClick() = runBlocking {
        platform.currentFieldText = "20.00"
        val recoveryStake = 40.0
        val auth = AuthoritativeProgression(
            currentStake = recoveryStake,
            consecutiveLosses = 1,
            recoveryDeficit = 20.0,
            version = 2L
        )

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = 20.0),
            stake = recoveryStake,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { auth }
        )

        assertTrue(result.placed)
        assertEquals(1, platform.betButtonClickedCount)
        assertEquals("40.00", platform.currentFieldText)
        assertEquals(EXPECTED_5_STEPS, result.operationOrder)
    }

    // 3. Second recovery stake is synchronized before Bet click.
    @Test
    fun secondRecoveryStakeSynchronizedBeforeBetClick() = runBlocking {
        platform.currentFieldText = "40.00"
        val recoveryStake = 80.0
        val auth = AuthoritativeProgression(
            currentStake = recoveryStake,
            consecutiveLosses = 2,
            recoveryDeficit = 60.0,
            version = 3L
        )

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = 20.0),
            stake = recoveryStake,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { auth }
        )

        assertTrue(result.placed)
        assertEquals(1, platform.betButtonClickedCount)
        assertEquals("80.00", platform.currentFieldText)
        assertEquals(EXPECTED_5_STEPS, result.operationOrder)
    }

    // 4. Stale field value is replaced before Bet click.
    @Test
    fun staleFieldValueIsReplacedBeforeBetClick() = runBlocking {
        // Field has a stale value 150.00 left over from a previous session
        platform.currentFieldText = "150.00"
        val targetStake = 20.0
        val auth = AuthoritativeProgression(
            currentStake = targetStake,
            consecutiveLosses = 0,
            recoveryDeficit = 0.0,
            version = 1L
        )

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = targetStake),
            stake = targetStake,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { auth }
        )

        assertTrue(result.placed)
        assertEquals("20.00", platform.currentFieldText)
        assertEquals(1, platform.betButtonClickedCount)
        assertEquals(EXPECTED_5_STEPS, result.operationOrder)
    }

    // 5. Old pre-edit confirmation is not trusted.
    @Test
    fun oldPreEditConfirmationIsNotTrusted() = runBlocking {
        // Cached verification says 10.00 was verified in the past
        driver.invalidateVerifiedStakeCache()
        platform.currentFieldText = "10.00"
        val requiredRecoveryStake = 40.0
        val auth = AuthoritativeProgression(
            currentStake = requiredRecoveryStake,
            consecutiveLosses = 1,
            recoveryDeficit = 20.0,
            version = 2L
        )

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = 20.0),
            stake = requiredRecoveryStake,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { auth }
        )

        assertTrue(result.placed)
        assertEquals("40.00", platform.currentFieldText)
        assertEquals(1, platform.betButtonClickedCount)
        assertEquals(EXPECTED_5_STEPS, result.operationOrder)
    }

    // 6. Progression version changes during synchronization: latest stake is applied.
    @Test
    fun progressionVersionChangesDuringSync_latestStakeApplied() = runBlocking {
        var callCount = 0
        val provider: () -> AuthoritativeProgression = {
            callCount++
            if (callCount <= 1) {
                // First read: base stake 20.0, v1
                AuthoritativeProgression(20.0, 0, 0.0, version = 1L)
            } else {
                // Mid-sequence update: verified loss occurred, progression updated to 40.0, v2
                AuthoritativeProgression(40.0, 1, 20.0, version = 2L)
            }
        }

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = 20.0),
            stake = 20.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = provider
        )

        assertTrue(result.placed)
        // Latest stake 40.00 must be applied to the field
        assertEquals("40.00", platform.currentFieldText)
        assertEquals(40.0, result.stakeWanted, 0.001)
        assertEquals(1, platform.betButtonClickedCount)
        assertEquals(
            listOf(
                "AUTHORITATIVE STAKE READ",
                "STAKE FIELD SYNCHRONIZATION",
                "STAKE READ-BACK VERIFICATION",
                "PROGRESSION VERSION VALIDATION",
                "STAKE FIELD SYNCHRONIZATION",
                "STAKE READ-BACK VERIFICATION",
                "PROGRESSION VERSION VALIDATION",
                "BET BUTTON CLICK"
            ),
            result.operationOrder
        )
    }

    // 7. Stake read-back mismatch: no Bet click.
    @Test
    fun stakeReadBackMismatch_noBetClick() = runBlocking {
        platform.simulateReadBackMismatch = true
        val targetStake = 20.0
        val auth = AuthoritativeProgression(targetStake, 0, 0.0, version = 1L)

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = targetStake),
            stake = targetStake,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { auth }
        )

        assertFalse(result.placed)
        assertEquals(0, platform.betButtonClickedCount)
        assertFalse(result.operationOrder.contains("BET BUTTON CLICK"))
    }

    // 8. Stake editing fails: no Bet click.
    @Test
    fun stakeEditingFails_noBetClick() = runBlocking {
        platform.currentFieldText = "5.00"
        platform.setTextSucceeds = false
        platform.fieldEditable = false
        val targetStake = 20.0
        val auth = AuthoritativeProgression(targetStake, 0, 0.0, version = 1L)

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = targetStake),
            stake = targetStake,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { auth }
        )

        assertFalse(result.placed)
        assertEquals(0, platform.betButtonClickedCount)
        assertFalse(result.operationOrder.contains("BET BUTTON CLICK"))
    }

    // 9. Bet click happens only after successful stake verification.
    @Test
    fun betClickHappensOnlyAfterSuccessfulStakeVerification() = runBlocking {
        val targetStake = 20.0
        val auth = AuthoritativeProgression(targetStake, 0, 0.0, version = 1L)

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = targetStake),
            stake = targetStake,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { auth }
        )

        assertTrue(result.placed)
        val verifyIndex = result.operationOrder.indexOf("STAKE READ-BACK VERIFICATION")
        val versionIndex = result.operationOrder.indexOf("PROGRESSION VERSION VALIDATION")
        val clickIndex = result.operationOrder.indexOf("BET BUTTON CLICK")

        assertTrue(verifyIndex in 0 until versionIndex)
        assertTrue(versionIndex in 0 until clickIndex)
    }

    // 10. Exactly one Bet click per round.
    @Test
    fun exactlyOneBetClickPerRound() = runBlocking {
        val targetStake = 20.0
        val auth = AuthoritativeProgression(targetStake, 0, 0.0, version = 1L)

        val result = betSequence.execute(
            config = StrategyConfig(baseStake = targetStake),
            stake = targetStake,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(shouldBet = true, triggeredRuleName = "TestStrategy", reason = "Signal matched"),
            authoritativeProgressionProvider = { auth }
        )

        assertTrue(result.placed)
        assertEquals(1, platform.betButtonClickedCount)
        assertEquals(
            1,
            result.operationOrder.count { it == "BET BUTTON CLICK" }
        )
    }
}
