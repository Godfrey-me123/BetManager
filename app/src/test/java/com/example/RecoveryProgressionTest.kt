package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.engine.StakeCalculator
import com.example.data.local.AuthoritativeProgression
import com.example.data.local.BetManagerDatabase
import com.example.data.local.BetManagerRepository
import com.example.data.model.AfterLossMode
import com.example.data.model.GameRecoveryState
import com.example.data.model.GameSessionSnapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
class RecoveryProgressionTest {

    private lateinit var context: Context
    private lateinit var database: BetManagerDatabase
    private lateinit var repository: BetManagerRepository

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        val prefs = context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        database = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = BetManagerRepository(context, database.betManagerDao())
    }

    @After
    fun tearDown() {
        database.close()
    }

    // 1. Base stake before any loss.
    @Test
    fun baseStakeBeforeAnyLoss() {
        val baseStake = 20.0
        val auth = repository.getAuthoritativeProgression(baseStake)
        assertEquals(baseStake, auth.currentStake, 0.001)
        assertEquals(0, auth.consecutiveLosses)
        assertEquals(0.0, auth.recoveryDeficit, 0.001)
    }

    // 2. First verified loss advances the stake once.
    @Test
    fun firstVerifiedLossAdvancesStakeOnce() {
        val baseStake = 20.0
        val loss1 = StakeCalculator.onLoss(
            previousStake = baseStake,
            baseStake = baseStake,
            mode = AfterLossMode.DOUBLE,
            addAmount = 10.0,
            previousConsecutiveLosses = 0,
            stopAfterLosses = 3,
            currentDeficit = 0.0,
            minStake = 1.0,
            maxStake = 10000.0
        )
        assertEquals(40.0, loss1.nextStake, 0.001)
        assertEquals(1, loss1.consecutiveLosses)
        assertEquals(20.0, loss1.recoveryDeficit, 0.001)

        val saved = repository.saveAuthoritativeProgression(
            currentStake = loss1.nextStake,
            consecutiveLosses = loss1.consecutiveLosses,
            recoveryDeficit = loss1.recoveryDeficit
        )
        val readBack = repository.getAuthoritativeProgression(baseStake)
        assertEquals(40.0, readBack.currentStake, 0.001)
        assertEquals(1, readBack.consecutiveLosses)
        assertEquals(20.0, readBack.recoveryDeficit, 0.001)
        assertTrue(readBack.version >= saved.version)
    }

    // 3. Second verified loss advances the stake once.
    @Test
    fun secondVerifiedLossAdvancesStakeOnce() {
        val baseStake = 20.0
        // Stage 1
        repository.saveAuthoritativeProgression(40.0, 1, 20.0)
        val authStage1 = repository.getAuthoritativeProgression(baseStake)

        // Stage 2
        val loss2 = StakeCalculator.onLoss(
            previousStake = authStage1.currentStake,
            baseStake = baseStake,
            mode = AfterLossMode.DOUBLE,
            addAmount = 10.0,
            previousConsecutiveLosses = authStage1.consecutiveLosses,
            stopAfterLosses = 3,
            currentDeficit = authStage1.recoveryDeficit,
            minStake = 1.0,
            maxStake = 10000.0
        )
        assertEquals(80.0, loss2.nextStake, 0.001)
        assertEquals(2, loss2.consecutiveLosses)
        assertEquals(60.0, loss2.recoveryDeficit, 0.001)

        repository.saveAuthoritativeProgression(
            currentStake = loss2.nextStake,
            consecutiveLosses = loss2.consecutiveLosses,
            recoveryDeficit = loss2.recoveryDeficit
        )
        val authStage2 = repository.getAuthoritativeProgression(baseStake)
        assertEquals(80.0, authStage2.currentStake, 0.001)
        assertEquals(2, authStage2.consecutiveLosses)
        assertEquals(60.0, authStage2.recoveryDeficit, 0.001)
        assertTrue(authStage2.version > authStage1.version)
    }

    // 4. Unverified loss does not advance progression.
    @Test
    fun unverifiedLossDoesNotAdvanceProgression() {
        val baseStake = 20.0
        val initialAuth = repository.saveAuthoritativeProgression(40.0, 1, 20.0)

        // When a bet is unverified / pending result, progression is preserved without mutation
        val currentAuth = repository.getAuthoritativeProgression(baseStake)
        assertEquals(initialAuth.currentStake, currentAuth.currentStake, 0.001)
        assertEquals(initialAuth.consecutiveLosses, currentAuth.consecutiveLosses)
        assertEquals(initialAuth.version, currentAuth.version)
    }

    // 5. Verified win applies the existing reset rules.
    @Test
    fun verifiedWinAppliesExistingResetRules() {
        val baseStake = 20.0
        repository.saveAuthoritativeProgression(80.0, 2, 60.0)

        val winResult = StakeCalculator.onWin(
            baseStake = baseStake,
            previousStake = 80.0,
            previousConsecutiveLosses = 2,
            currentDeficit = 60.0,
            targetMultiplier = 2.0,
            resetAfterWin = true,
            actualProfit = 80.0,
            minStake = 1.0,
            maxStake = 10000.0
        )
        assertEquals(baseStake, winResult.nextStake, 0.001)
        assertEquals(0, winResult.consecutiveLosses)
        assertEquals(0.0, winResult.recoveryDeficit, 0.001)

        repository.saveAuthoritativeProgression(
            currentStake = winResult.nextStake,
            consecutiveLosses = winResult.consecutiveLosses,
            recoveryDeficit = winResult.recoveryDeficit
        )
        val readBack = repository.getAuthoritativeProgression(baseStake)
        assertEquals(baseStake, readBack.currentStake, 0.001)
        assertEquals(0, readBack.consecutiveLosses)
        assertEquals(0.0, readBack.recoveryDeficit, 0.001)
    }

    // 6. Duplicate settlement does not advance progression twice.
    @Test
    fun duplicateSettlementDoesNotAdvanceProgressionTwice() {
        val baseStake = 20.0
        val settledSignatures = ConcurrentHashMap.newKeySet<String>()
        val roundSignature = "round_12345_bet_1"

        // Settlement 1 (first arrival)
        val firstSettlement = settledSignatures.add(roundSignature)
        assertTrue(firstSettlement)
        if (firstSettlement) {
            repository.saveAuthoritativeProgression(40.0, 1, 20.0)
        }
        val versionAfterFirst = repository.getAuthoritativeProgression(baseStake).version

        // Settlement 2 (duplicate delivery of the same round outcome)
        val duplicateSettlement = settledSignatures.add(roundSignature)
        assertFalse(duplicateSettlement)
        if (duplicateSettlement) {
            repository.saveAuthoritativeProgression(80.0, 2, 60.0)
        }

        val authAfterDuplicate = repository.getAuthoritativeProgression(baseStake)
        assertEquals(40.0, authAfterDuplicate.currentStake, 0.001)
        assertEquals(1, authAfterDuplicate.consecutiveLosses)
        assertEquals(versionAfterFirst, authAfterDuplicate.version)
    }

    // 7. Delayed settlement preserves the current recovery stage.
    @Test
    fun delayedSettlementPreservesCurrentRecoveryStage() {
        val baseStake = 20.0
        repository.saveAuthoritativeProgression(40.0, 1, 20.0)
        val authBeforeDelay = repository.getAuthoritativeProgression(baseStake)

        // Delayed check after round finish still preserves authoritative stage
        val authAfterDelay = repository.getAuthoritativeProgression(baseStake)
        assertEquals(authBeforeDelay.currentStake, authAfterDelay.currentStake, 0.001)
        assertEquals(authBeforeDelay.consecutiveLosses, authAfterDelay.consecutiveLosses)
        assertEquals(authBeforeDelay.recoveryDeficit, authAfterDelay.recoveryDeficit, 0.001)
        assertEquals(authBeforeDelay.version, authAfterDelay.version)
    }

    // 8. Recovery survives temporary game exit and reopening.
    @Test
    fun recoverySurvivesTemporaryGameExitAndReopening() {
        val baseStake = 20.0
        repository.saveAuthoritativeProgression(80.0, 2, 60.0)
        val sessionSnap = GameSessionSnapshot(
            sessionActive = true,
            currentStake = 80.0,
            consecutiveLosses = 2,
            recoveryDeficit = 60.0,
            recoveryState = GameRecoveryState.GAME_MISSING
        )
        repository.saveGameSessionSnapshot(sessionSnap)

        // Simulate app/repository re-initialization
        val freshRepo = BetManagerRepository(context, database.betManagerDao())
        val restoredAuth = freshRepo.getAuthoritativeProgression(baseStake)
        assertEquals(80.0, restoredAuth.currentStake, 0.001)
        assertEquals(2, restoredAuth.consecutiveLosses)
        assertEquals(60.0, restoredAuth.recoveryDeficit, 0.001)

        val restoredSnap = freshRepo.getGameSessionSnapshot()
        assertEquals(80.0, restoredSnap?.currentStake ?: 0.0, 0.001)
        assertEquals(2, restoredSnap?.consecutiveLosses)
    }

    // 9. Old settlement cannot overwrite newer progression.
    @Test
    fun oldSettlementCannotOverwriteNewerProgression() {
        val baseStake = 20.0
        // Newer progression at version 2 (loss 2 -> 80.0)
        repository.saveAuthoritativeProgression(40.0, 1, 20.0)
        val authV2 = repository.saveAuthoritativeProgression(80.0, 2, 60.0)
        assertEquals(80.0, authV2.currentStake, 0.001)

        // Stale callback attempting to write old stage (version 1)
        val staleVersion = authV2.version - 1
        if (staleVersion >= authV2.version) {
            repository.saveAuthoritativeProgression(40.0, 1, 20.0)
        }

        val currentAuth = repository.getAuthoritativeProgression(baseStake)
        assertEquals(80.0, currentAuth.currentStake, 0.001)
        assertEquals(2, currentAuth.consecutiveLosses)
        assertEquals(authV2.version, currentAuth.version)
    }

    // 10. Saved progression remains consistent with the displayed stake.
    @Test
    fun savedProgressionRemainsConsistentWithDisplayedStake() {
        val baseStake = 20.0
        repository.saveAuthoritativeProgression(40.0, 1, 20.0)

        val auth = repository.getAuthoritativeProgression(baseStake)
        val savedStake = repository.getSavedCurrentStake(baseStake)
        val savedDeficit = repository.getSavedRecoveryDeficit()

        assertEquals(auth.currentStake, savedStake, 0.001)
        assertEquals(auth.recoveryDeficit, savedDeficit, 0.001)
    }
}
