package com.example.data.engine

import com.example.data.local.AuthoritativeProgression
import com.example.data.model.LogCategory
import com.example.data.model.StrategyConfig
import com.example.service.AccessibilityController
import com.example.service.AutoTouchDriver
import com.example.service.GamePhase
import com.example.service.RectBounds
import com.example.service.ScanReason
import com.example.service.ScanScheduler
import com.example.service.StakeSyncResult
import kotlinx.coroutines.delay
import kotlin.math.abs

data class BetExecutionTimings(
    val signalDetectedAtMs: Long = 0L,
    val executionRequestedAtMs: Long = 0L,
    val ownershipAcquiredAtMs: Long = 0L,
    val stakeSyncCompletedAtMs: Long = 0L,
    val stakeVerifiedAtMs: Long = 0L,
    val betTapDispatchedAtMs: Long = 0L
) {
    val ownershipWaitMs: Long
        get() = if (ownershipAcquiredAtMs >= executionRequestedAtMs && executionRequestedAtMs >= 0L) {
            (ownershipAcquiredAtMs - executionRequestedAtMs).coerceAtLeast(0L)
        } else 0L

    val stakeSyncDurationMs: Long
        get() = if (stakeSyncCompletedAtMs > 0L && stakeSyncCompletedAtMs >= ownershipAcquiredAtMs && ownershipAcquiredAtMs >= 0L) {
            (stakeSyncCompletedAtMs - ownershipAcquiredAtMs).coerceAtLeast(0L)
        } else 0L

    val stakeVerifyDurationMs: Long
        get() = if (stakeVerifiedAtMs > 0L && stakeSyncCompletedAtMs >= 0L && stakeVerifiedAtMs >= stakeSyncCompletedAtMs) {
            (stakeVerifiedAtMs - stakeSyncCompletedAtMs).coerceAtLeast(0L)
        } else 0L

    val tapDispatchDelayMs: Long
        get() = if (betTapDispatchedAtMs > 0L && stakeVerifiedAtMs >= 0L && betTapDispatchedAtMs >= stakeVerifiedAtMs) {
            (betTapDispatchedAtMs - stakeVerifiedAtMs).coerceAtLeast(0L)
        } else 0L

    val signalToTapTotalMs: Long
        get() = if (betTapDispatchedAtMs > 0L && signalDetectedAtMs >= 0L && betTapDispatchedAtMs >= signalDetectedAtMs) {
            (betTapDispatchedAtMs - signalDetectedAtMs).coerceAtLeast(0L)
        } else 0L
}

data class BetAttemptResult(
    val placed: Boolean,
    val confirmed: Boolean,
    val stakeWanted: Double,
    val stakeReadBack: String = "",
    val reason: String,
    val usingHandIndex: Int = 1,
    val verifiedAutoCashOutState: com.example.service.SwitchState = com.example.service.SwitchState.UNREADABLE,
    val verifiedAutoCashOutTarget: Double? = null,
    val tapDispatched: Boolean = false,
    val timings: BetExecutionTimings = BetExecutionTimings(),
    val operationOrder: List<String> = emptyList()
)

/**
 * Single verified bet sequence (Section 5 & Section 6) with a 4-second pre-tap preparation budget.
 * Post-tap confirmation runs in its own separate polling window and never retries/duplicates the tap.
 * Focused purely on placing bets (no cash out logic).
 */
class BetSequence(
    private val driver: AutoTouchDriver,
    private val scheduler: ScanScheduler,
    private val timeProvider: () -> Long = { System.currentTimeMillis() },
    private val onLog: suspend (LogCategory, String, String) -> Unit = { _, _, _ -> },
    private val authoritativeProgressionProvider: (() -> AuthoritativeProgression)? = null
) {
    companion object {
        const val BUDGET_MS = 4000L
    }

    val lastOperationOrder = mutableListOf<String>()
    val operationOrder: List<String> get() = lastOperationOrder.toList()

    suspend fun execute(
        config: StrategyConfig,
        stake: Double,
        isRunning: Boolean,
        hasActiveBet: Boolean,
        handLockedForRound: Boolean,
        todayProfit: Double,
        decision: StrategyDecision,
        isManualTrigger: Boolean = false,
        preferredBetBounds: RectBounds? = null,
        signalDetectedAtMs: Long = -1L,
        executionRequestedAtMs: Long = -1L,
        ownershipAcquiredAtMs: Long = -1L,
        authoritativeProgressionProvider: (() -> AuthoritativeProgression)? = null,
        onTapDispatched: (() -> Unit)? = null
    ): BetAttemptResult {
        val detectedAtMs = if (signalDetectedAtMs >= 0L) signalDetectedAtMs else timeProvider()
        val requestedAtMs = if (executionRequestedAtMs >= 0L) executionRequestedAtMs else detectedAtMs
        val acquiredAtMs = if (ownershipAcquiredAtMs >= 0L) ownershipAcquiredAtMs else timeProvider()
        var stakeSyncCompletedAtMs = 0L
        var stakeVerifiedAtMs = 0L
        var betTapDispatchedAtMs = 0L

        fun currentTimings() = BetExecutionTimings(
            signalDetectedAtMs = detectedAtMs,
            executionRequestedAtMs = requestedAtMs,
            ownershipAcquiredAtMs = acquiredAtMs,
            stakeSyncCompletedAtMs = stakeSyncCompletedAtMs,
            stakeVerifiedAtMs = stakeVerifiedAtMs,
            betTapDispatchedAtMs = betTapDispatchedAtMs
        )

        fun budgetExpired(): Boolean = (timeProvider() - detectedAtMs) >= BUDGET_MS

        // 1. Pre-checks
        if (!isRunning && !isManualTrigger) {
            return abort(stake, "Engine is paused", LogCategory.SKIP, timings = currentTimings())
        }
        if (hasActiveBet || handLockedForRound) {
            return abort(stake, "Bet already active for this round", LogCategory.SKIP, timings = currentTimings())
        }
        if (stake <= 0.0) {
            return abort(stake, "Invalid stake amount", LogCategory.ERROR, timings = currentTimings())
        }
        if (config.dailyLossLimit > 0.0 && todayProfit <= -config.dailyLossLimit) {
            return abort(stake, "Stopped: daily loss limit reached", LogCategory.SKIP, timings = currentTimings())
        }
        if (config.dailyProfitTarget > 0.0 && todayProfit >= config.dailyProfitTarget) {
            return abort(stake, "Stopped: daily profit target reached", LogCategory.SKIP, timings = currentTimings())
        }

        // 2. Strategy decision
        if (!decision.shouldBet) {
            return abort(stake, decision.reason, LogCategory.SKIP, timings = currentTimings())
        }

        if (budgetExpired()) {
            return abort(stake, "Bet window budget expired waiting for execution", LogCategory.SKIP, timings = currentTimings())
        }

        // 3. Fresh scan (S2), targeting calibrated BET hand panel if specified (skip redundant ML Kit OCR when recent open scan already read balance/autoCashOut)
        val prevScan = scheduler.lastScreenMap
        val prevScanAgeMs = if (prevScan != null && prevScan.timestampMs > 0L) {
            (timeProvider() - prevScan.timestampMs).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }
        val canReuseOcrFromRecentScan = prevScan != null &&
            prevScan.gameWindowFound &&
            prevScan.phase == GamePhase.BETTING_OPEN &&
            prevScanAgeMs in 0L..750L &&
            (config.balanceFloor <= 0.0 || prevScan.balance != null) &&
            (!config.gameAutoCashOutEnabled ||
                (prevScan.autoCashOutState != com.example.service.SwitchState.UNREADABLE &&
                    prevScan.autoCashOutTarget != null))
        var scan = scheduler.runScan(
            reason = ScanReason.PRE_BET_S2,
            preferredBetPanelBounds = preferredBetBounds,
            skipOcr = canReuseOcrFromRecentScan
        )
        if (canReuseOcrFromRecentScan && prevScan != null) {
            scan = scan.copy(
                balance = scan.balance ?: prevScan.balance,
                currency = scan.currency.ifBlank { prevScan.currency },
                autoCashOutState = if (scan.autoCashOutState != com.example.service.SwitchState.UNREADABLE) {
                    scan.autoCashOutState
                } else {
                    prevScan.autoCashOutState
                },
                autoCashOutStateSource = if (scan.autoCashOutState != com.example.service.SwitchState.UNREADABLE) {
                    scan.autoCashOutStateSource
                } else {
                    prevScan.autoCashOutStateSource
                },
                autoCashOutTarget = scan.autoCashOutTarget ?: prevScan.autoCashOutTarget,
                autoCashOutTargetSource = if (scan.autoCashOutTarget != null) {
                    scan.autoCashOutTargetSource
                } else {
                    prevScan.autoCashOutTargetSource
                },
                ribbonMultipliers = scan.ribbonMultipliers.ifEmpty { prevScan.ribbonMultipliers }
            )
            if ((!scan.gameWindowFound ||
                    (scan.betButton == null && scan.cancelButton == null && preferredBetBounds == null)) &&
                !budgetExpired()
            ) {
                scan = scheduler.runScan(
                    reason = ScanReason.PRE_BET_S2,
                    preferredBetPanelBounds = preferredBetBounds,
                    skipOcr = false
                )
            }
        }
        driver.lastScreenContext = scan
        if (!scan.gameWindowFound) {
            return abort(stake, "Game window not found", LogCategory.SKIP, timings = currentTimings())
        }
        if (scan.panelCount > 1) {
            onLog(
                LogCategory.DETECTION,
                "using hand ${scan.usingHandIndex}",
                "Detected ${scan.panelCount} bet panels; targeting panel ${scan.usingHandIndex}"
            )
        }
        if (scan.conflictReason != null) {
            return abort(stake, scan.conflictReason, LogCategory.ERROR, timings = currentTimings())
        }
        if (scan.phase != GamePhase.BETTING_OPEN) {
            return abort(stake, "Phase is ${scan.phase.name}, betting not open", LogCategory.SKIP, timings = currentTimings())
        }
        fun buildCalibratedBetTarget(currentScan: com.example.service.ScreenMap): com.example.service.UiTarget? {
            if (preferredBetBounds == null || preferredBetBounds.isEmpty) return null
            if (!currentScan.gameWindowFound || currentScan.phase != GamePhase.BETTING_OPEN) return null
            if (currentScan.cancelButton != null || currentScan.cashOutButton != null || currentScan.stakeField == null) return null
            return com.example.service.UiTarget(
                nodeId = "",
                viewId = "calibrated_bet_target",
                text = "BET",
                contentDescription = "Calibrated BET coordinate",
                bounds = preferredBetBounds,
                isClickable = true,
                isEnabled = true,
                isVisible = true
            )
        }

        val initialBetButton = scan.betButton
            ?: buildCalibratedBetTarget(scan)
            ?: return abort(stake, "Bet button not found", LogCategory.SKIP, timings = currentTimings())
        if (!initialBetButton.isEnabled || !initialBetButton.isVisible) {
            return abort(stake, "Bet button disabled or hidden", LogCategory.SKIP, timings = currentTimings())
        }
        val initialStakeField = scan.stakeField
            ?: return abort(stake, "Stake box not found", LogCategory.ERROR, timings = currentTimings())

        // Balance checks (non-blocking if balance is temporarily unreadable unless balanceFloor > 0)
        if (config.balanceFloor > 0.0) {
            val bal = scan.balance
            if (bal == null) {
                return abort(stake, "Balance unreadable while balance floor is active", LogCategory.SKIP, timings = currentTimings())
            }
            if (bal < config.balanceFloor) {
                return abort(stake, "Stopped: balance ${StakeCalculator.formatStake(bal)} below floor", LogCategory.SKIP, timings = currentTimings())
            }
        }
        if (scan.balance != null && scan.balance < stake) {
            return abort(
                stake,
                "Insufficient balance (${StakeCalculator.formatStake(scan.balance)} < ${StakeCalculator.formatStake(stake)})",
                LogCategory.SKIP,
                timings = currentTimings()
            )
        }

        if (budgetExpired()) {
            return abort(stake, "Bet window budget expired", LogCategory.SKIP, timings = currentTimings())
        }

        // 3.5 Configure built-in Game Auto Cash Out if enabled (best-effort, never blocks bet placement)
        var verifiedAutoCashOutState = scan.autoCashOutState
        var verifiedAutoCashOutTarget = scan.autoCashOutTarget
        var latestScanForIme = scan

        if (config.gameAutoCashOutEnabled) {
            val currentAutoState = scan.autoCashOutState
            val autoSwitch = scan.autoCashOutSwitchTarget
            val toggledAutoSwitch = currentAutoState == com.example.service.SwitchState.OFF && autoSwitch != null
            if (toggledAutoSwitch) {
                onLog(LogCategory.STAKE, "Enabling game Auto Cash Out", "Toggling game auto cash out switch ON")
                driver.clickTarget(
                    target = autoSwitch!!,
                    allowDebounceSkip = false,
                    debounceGroup = "field",
                    sourceFunction = "BetSequence.execute.autoCashOutSwitch",
                    actionType = com.example.service.TouchActionType.AUTO_CASHOUT_CONTROL
                )
                delay(120L)
            }
            val postSwitchScan = if (toggledAutoSwitch && !budgetExpired()) {
                var s = scheduler.runScan(ScanReason.PRE_BET_S2, preferredBetBounds)
                if (s.autoCashOutState == com.example.service.SwitchState.UNREADABLE && !budgetExpired()) {
                    delay(120L)
                    s = scheduler.runScan(ScanReason.PRE_BET_S2, preferredBetBounds)
                }
                s
            } else {
                scan
            }
            latestScanForIme = postSwitchScan
            val postSwitchState = postSwitchScan.autoCashOutState
            if (postSwitchState != com.example.service.SwitchState.ON) {
                val why = if (postSwitchState == com.example.service.SwitchState.OFF) "is OFF" else "unreadable from game screen"
                onLog(
                    LogCategory.STAKE,
                    "Game Auto Cash Out switch $why — continuing bet",
                    "state=${postSwitchState.name}, source=${postSwitchScan.autoCashOutStateSource}"
                )
            }
            verifiedAutoCashOutState = postSwitchState

            val targetVal = config.gameAutoCashOutTarget.takeIf { it >= 1.01 } ?: 2.0
            val targetField = postSwitchScan.autoCashOutTargetField ?: scan.autoCashOutTargetField
            val currentAutoTarget = postSwitchScan.autoCashOutTarget
            var targetModified = false
            if (currentAutoTarget == null || abs(currentAutoTarget - targetVal) > 0.05) {
                if (targetField != null) {
                    onLog(LogCategory.STAKE, "Setting game Auto Cash Out target to $targetVal", "Target bounds ${targetField.bounds}")
                    val targetEntry = driver.setVerifiedAutoCashOutTarget(
                        fieldBounds = targetField.bounds,
                        initialTarget = targetField,
                        expectedValue = targetVal,
                        formattedText = StakeCalculator.formatStake(targetVal),
                        preferredBetPanelBounds = preferredBetBounds,
                        scanWithPanel = { bounds -> scheduler.runScan(ScanReason.PRE_BET_S2, bounds) }
                    )
                    targetModified = true
                    if (targetEntry.success) {
                        verifiedAutoCashOutTarget = targetEntry.readBackValue ?: targetVal
                    } else {
                        onLog(
                            LogCategory.STAKE,
                            "Game Auto Cash Out target unverified — continuing bet",
                            targetEntry.errorReason ?: "target readback unavailable"
                        )
                    }
                } else {
                    onLog(
                        LogCategory.STAKE,
                        "Game Auto Cash Out target field not found — continuing bet",
                        "Proceeding with stake entry"
                    )
                }
            } else {
                verifiedAutoCashOutTarget = currentAutoTarget
            }

            val alreadyVerifiedBoth = verifiedAutoCashOutState == com.example.service.SwitchState.ON &&
                verifiedAutoCashOutTarget != null &&
                abs(verifiedAutoCashOutTarget - targetVal) <= 0.05
            if (!alreadyVerifiedBoth && (toggledAutoSwitch || targetModified) && !budgetExpired()) {
                val finalVerifyScan = scheduler.runScan(ScanReason.PRE_BET_S2, preferredBetBounds)
                latestScanForIme = finalVerifyScan
                if (finalVerifyScan.autoCashOutState == com.example.service.SwitchState.ON) {
                    verifiedAutoCashOutState = com.example.service.SwitchState.ON
                }
                finalVerifyScan.autoCashOutTarget?.takeIf { abs(it - targetVal) <= 0.05 }?.let {
                    verifiedAutoCashOutTarget = it
                }
            }
        }

        // 4. Mandatory fresh stake synchronization sequence before Bet tap:
        val authProvider = authoritativeProgressionProvider ?: this.authoritativeProgressionProvider

        // STEP 1: AUTHORITATIVE STAKE READ
        lastOperationOrder.clear()
        lastOperationOrder.add("AUTHORITATIVE STAKE READ")
        driver.lastOperationOrder = lastOperationOrder.toList()
        onLog(LogCategory.STAKE, "AUTHORITATIVE STAKE READ", "Reading latest authoritative progression")

        val initialAuth = authProvider?.invoke()
        var currentAuthVersion = initialAuth?.version ?: -1L
        val inRecovery = if (initialAuth != null) {
            initialAuth.consecutiveLosses > 0 || initialAuth.recoveryDeficit > 0.01
        } else {
            decision.isContinuousRecovery || (stake > config.baseStake + config.stakeTolerance)
        }
        var targetStake = if (initialAuth != null) {
            val raw = if (inRecovery) initialAuth.currentStake else config.baseStake
            StakeCalculator.clampStake(raw, config.minStake, config.maxStake)
        } else {
            stake
        }
        var formattedStake = StakeCalculator.formatStake(targetStake)

        if (budgetExpired()) {
            return abort(
                targetStake,
                "Bet window budget expired before stake entry",
                LogCategory.SKIP,
                initialStakeField.primaryText(),
                timings = currentTimings()
            )
        }

        var freshStakeReadBack: String = ""
        val freshBetButton: com.example.service.UiTarget
        val usingHandIndex: Int
        val verifiedScreenForTap: com.example.service.ScreenMap
        var touchTapUsedForStake = false

        val preBetStakeField = latestScanForIme.stakeField ?: initialStakeField
        val preBetBetBtn = latestScanForIme.betButton ?: buildCalibratedBetTarget(latestScanForIme) ?: initialBetButton
        val preKeyboardBetBounds = if (!latestScanForIme.hasImeWindow && !driver.hasImeWindow()) {
            preBetBetBtn.bounds
        } else {
            null
        }

        var syncAttempts = 0
        var syncResult: StakeSyncResult
        while (true) {
            syncAttempts++
            // STEP 2: STAKE FIELD SYNCHRONIZATION
            lastOperationOrder.add("STAKE FIELD SYNCHRONIZATION")
            driver.lastOperationOrder = lastOperationOrder.toList()
            val preEditedValue = AccessibilityController.parseNumericValue(
                preBetStakeField.text.ifBlank { preBetStakeField.contentDescription }
            )
            val stakeNeedsLog = preEditedValue == null || abs(preEditedValue - targetStake) > config.stakeTolerance
            if (stakeNeedsLog) {
                onLog(LogCategory.STAKE, "Setting stake $formattedStake", "Target bounds ${preBetStakeField.bounds}")
            }
            syncResult = driver.synchronizeStakeField(
                sourceFunction = "BetSequence.execute.syncStake",
                fieldTarget = preBetStakeField,
                expectedValue = targetStake,
                formattedStake = formattedStake,
                tolerance = config.stakeTolerance,
                preferredBetPanelBounds = preferredBetBounds,
                fastOnly = false,
                allowAlreadySyncedWithImeOpen = true
            )
            stakeSyncCompletedAtMs = timeProvider()
            touchTapUsedForStake = syncResult.usedTouchTap
            if (!syncResult.success) {
                return abort(
                    targetStake,
                    syncResult.errorReason ?: "stake could not be set (field shows ${syncResult.readBackText})",
                    LogCategory.ERROR,
                    stakeReadBack = syncResult.readBackText,
                    dismissImeIfOpened = touchTapUsedForStake,
                    timings = currentTimings()
                )
            }

            // STEP 3: STAKE READ-BACK VERIFICATION
            lastOperationOrder.add("STAKE READ-BACK VERIFICATION")
            driver.lastOperationOrder = lastOperationOrder.toList()
            val readBackVal = syncResult.readBackValue ?: AccessibilityController.parseNumericValue(syncResult.readBackText)
            val readBackMatches = readBackVal != null && abs(readBackVal - targetStake) <= config.stakeTolerance
            if (!readBackMatches) {
                return abort(
                    targetStake,
                    "Stake read-back verification failed (field shows '${syncResult.readBackText}', wanted $formattedStake)",
                    LogCategory.ERROR,
                    stakeReadBack = syncResult.readBackText,
                    dismissImeIfOpened = touchTapUsedForStake,
                    timings = currentTimings()
                )
            }
            freshStakeReadBack = syncResult.readBackText

            // STEP 4: PROGRESSION VERSION VALIDATION
            lastOperationOrder.add("PROGRESSION VERSION VALIDATION")
            driver.lastOperationOrder = lastOperationOrder.toList()
            val latestAuth = authProvider?.invoke()
            if (latestAuth != null && syncAttempts < 3) {
                val latestInRecovery = latestAuth.consecutiveLosses > 0 || latestAuth.recoveryDeficit > 0.01
                val latestTargetStake = StakeCalculator.clampStake(
                    if (latestInRecovery) latestAuth.currentStake else config.baseStake,
                    config.minStake,
                    config.maxStake
                )
                if (latestAuth.version != currentAuthVersion || abs(latestTargetStake - targetStake) > config.stakeTolerance) {
                    onLog(
                        LogCategory.STAKE,
                        "PROGRESSION VERSION CHANGED: v$currentAuthVersion -> v${latestAuth.version}",
                        "Re-synchronizing stake ${StakeCalculator.formatStake(targetStake)} -> ${StakeCalculator.formatStake(latestTargetStake)}"
                    )
                    currentAuthVersion = latestAuth.version
                    targetStake = latestTargetStake
                    formattedStake = StakeCalculator.formatStake(targetStake)
                    driver.invalidateVerifiedStakeCache()
                    continue
                }
            }
            break
        }

        val imeClosedAfterSync = !driver.hasImeWindow()
        val fastPathNoLayoutSettle = (!syncResult.usedTouchTap || syncResult.alreadySynced) &&
            imeClosedAfterSync &&
            latestScanForIme.phase == GamePhase.BETTING_OPEN &&
            preBetBetBtn.isEnabled &&
            preBetBetBtn.isVisible

        if (fastPathNoLayoutSettle) {
            if (budgetExpired()) {
                return abort(targetStake, "Bet window budget expired before tap", LogCategory.SKIP, preBetStakeField.primaryText(), timings = currentTimings())
            }
            // Immediate pre-tap verification without unnecessary keyboard close / layout-settle re-scans
            val immediateVerify = driver.verifyStakeImmediatelyBeforeTap(
                fieldTarget = preBetStakeField,
                expectedValue = targetStake,
                tolerance = config.stakeTolerance,
                syncResult = syncResult,
                preferredBetPanelBounds = preferredBetBounds
            )
            stakeVerifiedAtMs = immediateVerify.verifiedAtMs
            if (!immediateVerify.verified) {
                return abort(
                    targetStake,
                    immediateVerify.reason ?: "Stake verification failed before tap (field shows ${immediateVerify.readBackText})",
                    LogCategory.ERROR,
                    immediateVerify.readBackText,
                    timings = currentTimings()
                )
            }
            if (syncResult.alreadySynced) {
                onLog(LogCategory.STAKE, "Stake already synced at $formattedStake", "Skipping re-edit for instant Bet tap")
            }
            freshStakeReadBack = immediateVerify.readBackText
            freshBetButton = preBetBetBtn
            usingHandIndex = latestScanForIme.usingHandIndex
            verifiedScreenForTap = latestScanForIme
        } else {
            val stakeReadText = syncResult.readBackText

            if (budgetExpired()) {
                return abort(
                    targetStake,
                    "Bet window budget expired before layout settle",
                    LogCategory.SKIP,
                    stakeReadText,
                    dismissImeIfOpened = touchTapUsedForStake,
                    timings = currentTimings()
                )
            }

            // 5. Close keyboard with ONE post-Back scan, verify enabled Bet button & immediate stake read-back
            val hasIme = driver.hasImeWindow()
            val remainingPreTapMs = (BUDGET_MS - (timeProvider() - detectedAtMs)).coerceAtLeast(120L)
            val settleResult = driver.closeKeyboardAndWaitLayoutSettleDetailed(
                settleIntervalMs = if (hasIme) 20L else 0L,
                timeoutMs = minOf(if (hasIme) 1200L else 500L, remainingPreTapMs),
                preferredBetPanelBounds = preferredBetBounds,
                preKeyboardBetBounds = preKeyboardBetBounds
            )
            val settledScan = settleResult.scan ?: return abort(
                targetStake,
                settleResult.failureReason ?: "Layout did not settle after keyboard close",
                LogCategory.ERROR,
                stakeReadText,
                dismissImeIfOpened = touchTapUsedForStake,
                timings = currentTimings()
            )
            driver.lastScreenContext = settledScan

            if (settledScan.phase != GamePhase.BETTING_OPEN) {
                return abort(
                    targetStake,
                    "Phase closed before Bet tap (${settledScan.phase.name})",
                    LogCategory.SKIP,
                    stakeReadText,
                    dismissImeIfOpened = touchTapUsedForStake,
                    timings = currentTimings()
                )
            }

            val settledBetBtn = settledScan.betButton
                ?: buildCalibratedBetTarget(settledScan)
                ?: return abort(
                    targetStake,
                    "Bet button vanished after settle",
                    LogCategory.ERROR,
                    stakeReadText,
                    dismissImeIfOpened = touchTapUsedForStake,
                    timings = currentTimings()
                )
            if (!settledBetBtn.isEnabled || !settledBetBtn.isVisible) {
                return abort(
                    targetStake,
                    "Bet button disabled after settle",
                    LogCategory.SKIP,
                    stakeReadText,
                    dismissImeIfOpened = touchTapUsedForStake,
                    timings = currentTimings()
                )
            }

            val settledField = settledScan.stakeField
            if (settledField != null && settledField.primaryText().isNotBlank()) {
                val scannedVal = AccessibilityController.parseNumericValue(settledField.primaryText())
                if (scannedVal == null || abs(scannedVal - targetStake) > config.stakeTolerance) {
                    return abort(
                        targetStake,
                        "stake could not be verified after settle (field shows ${settledField.primaryText()})",
                        LogCategory.ERROR,
                        settledField.primaryText(),
                        dismissImeIfOpened = touchTapUsedForStake,
                        timings = currentTimings()
                    )
                }
            }
            val immediateVerify = driver.verifyStakeImmediatelyBeforeTap(
                fieldTarget = settledField ?: preBetStakeField,
                expectedValue = targetStake,
                tolerance = config.stakeTolerance,
                syncResult = syncResult,
                preferredBetPanelBounds = preferredBetBounds
            )
            stakeVerifiedAtMs = immediateVerify.verifiedAtMs
            if (!immediateVerify.verified) {
                return abort(
                    targetStake,
                    immediateVerify.reason ?: "Stake verification failed before tap (field shows ${immediateVerify.readBackText})",
                    LogCategory.ERROR,
                    immediateVerify.readBackText,
                    dismissImeIfOpened = touchTapUsedForStake,
                    timings = currentTimings()
                )
            }

            freshStakeReadBack = immediateVerify.readBackText
            freshBetButton = settledBetBtn
            usingHandIndex = settledScan.usingHandIndex
            verifiedScreenForTap = settledScan
        }

        val finalReadBackVal = AccessibilityController.parseNumericValue(freshStakeReadBack)
        if (finalReadBackVal == null || abs(finalReadBackVal - targetStake) > config.stakeTolerance) {
            return abort(
                targetStake,
                "Stake mismatch before tap: wanted $formattedStake, field shows '$freshStakeReadBack'",
                LogCategory.ERROR,
                freshStakeReadBack,
                timings = currentTimings()
            )
        }
        if (budgetExpired()) {
            return abort(
                targetStake,
                "Bet window budget expired before tap",
                LogCategory.SKIP,
                freshStakeReadBack,
                dismissImeIfOpened = touchTapUsedForStake,
                timings = currentTimings()
            )
        }

        // STEP 5: BET BUTTON CLICK
        val freshBtnLower = freshBetButton.primaryText().trim().lowercase()
        if (freshBtnLower.contains("cancel") || freshBtnLower.contains("cash")) {
            return abort(
                targetStake,
                "Bet button already switched to '${freshBetButton.primaryText()}'",
                LogCategory.SKIP,
                freshStakeReadBack,
                timings = currentTimings()
            )
        }

        lastOperationOrder.add("BET BUTTON CLICK")
        driver.lastOperationOrder = lastOperationOrder.toList()
        onLog(LogCategory.BET, "BET BUTTON CLICK", "Clicking Bet button with verified stake $formattedStake")

        val tapResult = driver.clickTarget(
            target = freshBetButton,
            allowDebounceSkip = true,
            debounceMs = 150L,
            debounceGroup = "bet",
            sourceFunction = "BetSequence.execute.tapBet",
            actionType = com.example.service.TouchActionType.BET_TAP,
            knownScreen = verifiedScreenForTap
        )
        if (!tapResult.isProceedable) {
            return abort(
                targetStake,
                "Bet tap failed: ${tapResult.reason}",
                LogCategory.ERROR,
                freshStakeReadBack,
                timings = currentTimings()
            )
        }
        if (!tapResult.isDispatched) {
            driver.lastOperationOrder = lastOperationOrder.toList()
            return BetAttemptResult(
                placed = false,
                confirmed = false,
                stakeWanted = targetStake,
                stakeReadBack = freshStakeReadBack,
                reason = "Bet tap skipped by debounce (not dispatched)",
                usingHandIndex = usingHandIndex,
                verifiedAutoCashOutState = verifiedAutoCashOutState,
                verifiedAutoCashOutTarget = verifiedAutoCashOutTarget,
                tapDispatched = false,
                timings = currentTimings(),
                operationOrder = lastOperationOrder.toList()
            )
        }
        betTapDispatchedAtMs = timeProvider()
        val finalTimings = currentTimings()
        onTapDispatched?.invoke()

        onLog(
            LogCategory.BET,
            "Bet tapped $formattedStake",
            "Wanted $formattedStake, read back '$freshStakeReadBack', method=${tapResult.outcome} | " +
                "signalToTap=${finalTimings.signalToTapTotalMs}ms (lockWait=${finalTimings.ownershipWaitMs}ms, " +
                "sync=${finalTimings.stakeSyncDurationMs}ms, verify=${finalTimings.stakeVerifyDurationMs}ms, " +
                "tap=${finalTimings.tapDispatchDelayMs}ms)"
        )

        // 7. Confirm (S3): Require positive bet-acceptance evidence (Cancel, Cash Out, or stake balance deduction).
        // Never treat IN_FLIGHT alone as confirmed, because a delayed tap after betting closes ("stage out")
        // lands on IN_FLIGHT without an active bet.
        var confirmed = false
        var timedOutStageOut = false
        for (poll in 1..13) {
            delay(100L)
            val skipOcrThisPoll = poll < 7
            var confirmScan = scheduler.runScan(
                reason = ScanReason.CONFIRM_S3,
                preferredBetPanelBounds = preferredBetBounds,
                skipOcr = skipOcrThisPoll
            )
            var balanceDeducted = scan.balance != null && confirmScan.balance != null &&
                (scan.balance - confirmScan.balance) >= targetStake * 0.90
            if (confirmScan.cancelButton != null || confirmScan.cashOutButton != null || balanceDeducted) {
                confirmed = true
                break
            }
            var stageOutInFlight = confirmScan.phase == GamePhase.IN_FLIGHT
            if (stageOutInFlight && poll >= 2 && skipOcrThisPoll) {
                confirmScan = scheduler.runScan(
                    reason = ScanReason.CONFIRM_S3,
                    preferredBetPanelBounds = preferredBetBounds,
                    skipOcr = false
                )
                balanceDeducted = scan.balance != null && confirmScan.balance != null &&
                    (scan.balance - confirmScan.balance) >= targetStake * 0.90
                if (confirmScan.cancelButton != null || confirmScan.cashOutButton != null || balanceDeducted) {
                    confirmed = true
                    break
                }
                stageOutInFlight = confirmScan.phase == GamePhase.IN_FLIGHT
            }
            if (stageOutInFlight && poll >= 2) {
                timedOutStageOut = true
                break
            }
        }

        return if (confirmed) {
            onLog(
                LogCategory.BET,
                "Bet placed $formattedStake",
                "Bet confirmed successfully (signalToTap=${finalTimings.signalToTapTotalMs}ms)"
            )
            BetAttemptResult(
                placed = true,
                confirmed = true,
                stakeWanted = targetStake,
                stakeReadBack = freshStakeReadBack,
                reason = "Bet placed $formattedStake",
                usingHandIndex = usingHandIndex,
                verifiedAutoCashOutState = verifiedAutoCashOutState,
                verifiedAutoCashOutTarget = verifiedAutoCashOutTarget,
                tapDispatched = true,
                timings = finalTimings,
                operationOrder = lastOperationOrder.toList()
            )
        } else {
            val failReason = if (timedOutStageOut) {
                "Bet timed out (stage out before acceptance)"
            } else {
                "bet not confirmed"
            }
            onLog(
                LogCategory.SKIP,
                failReason,
                if (timedOutStageOut) {
                    "Round entered flight before bet was accepted; keeping recovery progression intact"
                } else {
                    "Cancel, Cash Out, or balance deduction not detected; waiting for next round"
                }
            )
            BetAttemptResult(
                placed = false,
                confirmed = false,
                stakeWanted = targetStake,
                stakeReadBack = freshStakeReadBack,
                reason = failReason,
                usingHandIndex = usingHandIndex,
                verifiedAutoCashOutState = verifiedAutoCashOutState,
                verifiedAutoCashOutTarget = verifiedAutoCashOutTarget,
                tapDispatched = true,
                timings = finalTimings,
                operationOrder = lastOperationOrder.toList()
            )
        }
    }

    private suspend fun abort(
        stake: Double,
        reason: String,
        category: LogCategory,
        stakeReadBack: String = "",
        dismissImeIfOpened: Boolean = false,
        timings: BetExecutionTimings = BetExecutionTimings()
    ): BetAttemptResult {
        if (dismissImeIfOpened && driver.hasImeWindow()) {
            driver.closeKeyboardAndWaitLayoutSettleDetailed(50L, 500L, null)
        }
        driver.clearDebounceGroup("bet")
        driver.lastOperationOrder = lastOperationOrder.toList()
        onLog(category, reason, "Wanted ${StakeCalculator.formatStake(stake)}")
        return BetAttemptResult(
            placed = false,
            confirmed = false,
            stakeWanted = stake,
            stakeReadBack = stakeReadBack,
            reason = reason,
            timings = timings,
            operationOrder = lastOperationOrder.toList()
        )
    }
}
