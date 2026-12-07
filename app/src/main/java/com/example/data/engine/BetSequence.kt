package com.example.data.engine

import com.example.data.model.LogCategory
import com.example.data.model.StrategyConfig
import com.example.service.AccessibilityController
import com.example.service.AutoTouchDriver
import com.example.service.GamePhase
import com.example.service.RectBounds
import com.example.service.ScanReason
import com.example.service.ScanScheduler
import kotlinx.coroutines.delay
import kotlin.math.abs

data class BetAttemptResult(
    val placed: Boolean,
    val confirmed: Boolean,
    val stakeWanted: Double,
    val stakeReadBack: String = "",
    val reason: String,
    val usingHandIndex: Int = 1,
    val verifiedAutoCashOutState: com.example.service.SwitchState = com.example.service.SwitchState.UNREADABLE,
    val verifiedAutoCashOutTarget: Double? = null,
    val tapDispatched: Boolean = false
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
    private val onLog: suspend (LogCategory, String, String) -> Unit = { _, _, _ -> }
) {
    companion object {
        const val BUDGET_MS = 4000L
    }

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
        onTapDispatched: (() -> Unit)? = null
    ): BetAttemptResult {
        val startMs = timeProvider()
        fun budgetExpired(): Boolean = (timeProvider() - startMs) >= BUDGET_MS

        // 1. Pre-checks
        if (!isRunning && !isManualTrigger) {
            return abort(stake, "Engine is paused", LogCategory.SKIP)
        }
        if (hasActiveBet || handLockedForRound) {
            return abort(stake, "Bet already active for this round", LogCategory.SKIP)
        }
        if (stake <= 0.0) {
            return abort(stake, "Invalid stake amount", LogCategory.ERROR)
        }
        if (config.dailyLossLimit > 0.0 && todayProfit <= -config.dailyLossLimit) {
            return abort(stake, "Stopped: daily loss limit reached", LogCategory.SKIP)
        }
        if (config.dailyProfitTarget > 0.0 && todayProfit >= config.dailyProfitTarget) {
            return abort(stake, "Stopped: daily profit target reached", LogCategory.SKIP)
        }

        // 2. Strategy decision
        if (!decision.shouldBet) {
            return abort(stake, decision.reason, LogCategory.SKIP)
        }

        // 3. Fresh scan (S2), targeting calibrated BET hand panel if specified
        val scan = scheduler.runScan(ScanReason.PRE_BET_S2, preferredBetBounds)
        if (!scan.gameWindowFound) {
            return abort(stake, "Game window not found", LogCategory.SKIP)
        }
        if (scan.panelCount > 1) {
            onLog(
                LogCategory.DETECTION,
                "using hand ${scan.usingHandIndex}",
                "Detected ${scan.panelCount} bet panels; targeting panel ${scan.usingHandIndex}"
            )
        }
        if (scan.conflictReason != null) {
            return abort(stake, scan.conflictReason, LogCategory.ERROR)
        }
        if (scan.phase != GamePhase.BETTING_OPEN) {
            return abort(stake, "Phase is ${scan.phase.name}, betting not open", LogCategory.SKIP)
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
            ?: return abort(stake, "Bet button not found", LogCategory.SKIP)
        if (!initialBetButton.isEnabled || !initialBetButton.isVisible) {
            return abort(stake, "Bet button disabled or hidden", LogCategory.SKIP)
        }
        val initialStakeField = scan.stakeField
            ?: return abort(stake, "Stake box not found", LogCategory.ERROR)

        // Balance checks (non-blocking if balance is temporarily unreadable unless balanceFloor > 0)
        if (config.balanceFloor > 0.0) {
            val bal = scan.balance
            if (bal == null) {
                return abort(stake, "Balance unreadable while balance floor is active", LogCategory.SKIP)
            }
            if (bal < config.balanceFloor) {
                return abort(stake, "Stopped: balance ${StakeCalculator.formatStake(bal)} below floor", LogCategory.SKIP)
            }
        }
        if (scan.balance != null && scan.balance < stake) {
            return abort(
                stake,
                "Insufficient balance (${StakeCalculator.formatStake(scan.balance)} < ${StakeCalculator.formatStake(stake)})",
                LogCategory.SKIP
            )
        }

        if (budgetExpired()) {
            return abort(stake, "Bet window budget expired", LogCategory.SKIP)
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
                driver.clickTarget(autoSwitch!!, allowDebounceSkip = false, debounceGroup = "field")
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
            if (!alreadyVerifiedBoth && (verifiedAutoCashOutState == com.example.service.SwitchState.ON || verifiedAutoCashOutTarget != null)) {
                var finalVerifyScan = scheduler.runScan(ScanReason.PRE_BET_S2, preferredBetBounds)
                if ((finalVerifyScan.autoCashOutState == com.example.service.SwitchState.UNREADABLE ||
                        finalVerifyScan.autoCashOutTarget == null) && !budgetExpired()
                ) {
                    delay(120L)
                    finalVerifyScan = scheduler.runScan(ScanReason.PRE_BET_S2, preferredBetBounds)
                }
                latestScanForIme = finalVerifyScan
                if (finalVerifyScan.autoCashOutState == com.example.service.SwitchState.ON) {
                    verifiedAutoCashOutState = com.example.service.SwitchState.ON
                }
                finalVerifyScan.autoCashOutTarget?.takeIf { abs(it - targetVal) <= 0.05 }?.let {
                    verifiedAutoCashOutTarget = it
                }
            }
        }

        // 4. Set stake with AutoTouchDriver (skip typing if game field already shows target stake within tolerance)
        val formattedStake = StakeCalculator.formatStake(stake)
        val existingStakeVal = AccessibilityController.parseNumericValue(initialStakeField.primaryText())
        val stakeAlreadyMatches = existingStakeVal != null && abs(existingStakeVal - stake) <= config.stakeTolerance

        if (budgetExpired()) {
            return abort(stake, "Bet window budget expired before stake entry", LogCategory.SKIP, initialStakeField.primaryText())
        }

        val freshStakeReadBack: String
        val freshBetButton: com.example.service.UiTarget
        val usingHandIndex: Int

        val latestFastField = latestScanForIme.stakeField
        val latestFastVal = latestFastField?.let { AccessibilityController.parseNumericValue(it.primaryText()) }
        val latestStakeStillMatches = latestFastVal != null && abs(latestFastVal - stake) <= config.stakeTolerance

        if (stakeAlreadyMatches && latestStakeStillMatches && !latestScanForIme.hasImeWindow && !driver.hasImeWindow()) {
            if (latestScanForIme.phase != GamePhase.BETTING_OPEN) {
                return abort(stake, "Phase closed before Bet tap (${latestScanForIme.phase.name})", LogCategory.SKIP, latestFastField?.primaryText().orEmpty())
            }
            val fastBtn = latestScanForIme.betButton
                ?: buildCalibratedBetTarget(latestScanForIme)
                ?: initialBetButton
            if (!fastBtn.isEnabled || !fastBtn.isVisible) {
                return abort(stake, "Bet button disabled or hidden before tap", LogCategory.SKIP, latestFastField?.primaryText().orEmpty())
            }
            onLog(
                LogCategory.STAKE,
                "Stake already $formattedStake",
                "Field shows '${latestFastField?.primaryText()}' — skipping stake edit"
            )
            freshStakeReadBack = latestFastField?.primaryText().orEmpty()
            freshBetButton = fastBtn
            usingHandIndex = latestScanForIme.usingHandIndex
        } else {
            val stakeReadText: String
            if (stakeAlreadyMatches) {
                onLog(
                    LogCategory.STAKE,
                    "Stake already $formattedStake (closing IME)",
                    "Field shows '${initialStakeField.primaryText()}' — dismissing keyboard before tap"
                )
                stakeReadText = initialStakeField.primaryText()
            } else {
                onLog(LogCategory.STAKE, "Setting stake $formattedStake", "Target bounds ${initialStakeField.bounds}")

                val stakeEntry = driver.setVerifiedNumericField(
                    fieldBounds = initialStakeField.bounds,
                    initialTarget = initialStakeField,
                    expectedValue = stake,
                    formattedText = formattedStake,
                    tolerance = config.stakeTolerance,
                    fieldLabel = "stake",
                    preferredBetPanelBounds = preferredBetBounds
                )
                if (!stakeEntry.success) {
                    return abort(
                        stake,
                        stakeEntry.errorReason ?: "stake could not be set (field shows ${stakeEntry.readBackText})",
                        LogCategory.ERROR,
                        stakeReadBack = stakeEntry.readBackText
                    )
                }
                stakeReadText = stakeEntry.readBackText
            }

            if (budgetExpired()) {
                return abort(stake, "Bet window budget expired before layout settle", LogCategory.SKIP, stakeReadText)
            }

            // 5. Close keyboard if present, verify IME closed, settle layout, re-find Bet & verify stake
            val hasIme = driver.hasImeWindow()
            val remainingPreTapMs = (BUDGET_MS - (timeProvider() - startMs)).coerceAtLeast(120L)
            val settleResult = driver.closeKeyboardAndWaitLayoutSettleDetailed(
                settleIntervalMs = if (hasIme) 100L else 55L,
                timeoutMs = minOf(if (hasIme) 1500L else 800L, remainingPreTapMs),
                preferredBetPanelBounds = preferredBetBounds
            )
            val settledScan = settleResult.scan ?: return abort(
                stake,
                settleResult.failureReason ?: "Layout did not settle after keyboard close",
                LogCategory.ERROR,
                stakeReadText
            )

            if (settledScan.phase != GamePhase.BETTING_OPEN) {
                return abort(
                    stake,
                    "Phase closed before Bet tap (${settledScan.phase.name})",
                    LogCategory.SKIP,
                    stakeReadText
                )
            }

            val freshStakeField = settledScan.stakeField
                ?: return abort(stake, "Stake box vanished after layout settle", LogCategory.ERROR, stakeReadText)
            val reVerifiedValue = AccessibilityController.parseNumericValue(freshStakeField.primaryText())
            if (reVerifiedValue == null || abs(reVerifiedValue - stake) > config.stakeTolerance) {
                return abort(
                    stake,
                    "stake could not be verified after settle (field shows ${freshStakeField.primaryText()})",
                    LogCategory.ERROR,
                    freshStakeField.primaryText()
                )
            }

            val settledBetBtn = settledScan.betButton
                ?: buildCalibratedBetTarget(settledScan)
                ?: return abort(stake, "Bet button vanished after settle", LogCategory.ERROR, freshStakeField.primaryText())
            if (!settledBetBtn.isEnabled || !settledBetBtn.isVisible) {
                return abort(stake, "Bet button disabled after settle", LogCategory.SKIP, freshStakeField.primaryText())
            }

            if (budgetExpired()) {
                return abort(stake, "Bet window budget expired before tap", LogCategory.SKIP, freshStakeField.primaryText())
            }

            freshStakeReadBack = freshStakeField.primaryText()
            freshBetButton = settledBetBtn
            usingHandIndex = settledScan.usingHandIndex
        }

        val finalReadBackVal = AccessibilityController.parseNumericValue(freshStakeReadBack)
        if (finalReadBackVal == null || abs(finalReadBackVal - stake) > config.stakeTolerance) {
            return abort(
                stake,
                "Stake mismatch before tap: wanted $formattedStake, field shows '$freshStakeReadBack'",
                LogCategory.ERROR,
                freshStakeReadBack
            )
        }

        // 6. Tap the Bet button (never tap a Cancel/CashOut label; enable same-coordinate Bet debounce)
        val freshBtnLower = freshBetButton.primaryText().trim().lowercase()
        if (freshBtnLower.contains("cancel") || freshBtnLower.contains("cash")) {
            return abort(stake, "Bet button already switched to '${freshBetButton.primaryText()}'", LogCategory.SKIP, freshStakeReadBack)
        }
        val tapResult = driver.clickTarget(
            freshBetButton,
            allowDebounceSkip = true,
            debounceMs = 400L,
            debounceGroup = "bet"
        )
        if (!tapResult.isProceedable) {
            return abort(stake, "Bet tap failed: ${tapResult.reason}", LogCategory.ERROR, freshStakeReadBack)
        }
        if (!tapResult.isDispatched) {
            return BetAttemptResult(
                placed = false,
                confirmed = false,
                stakeWanted = stake,
                stakeReadBack = freshStakeReadBack,
                reason = "Bet tap skipped by debounce (not dispatched)",
                usingHandIndex = usingHandIndex,
                verifiedAutoCashOutState = verifiedAutoCashOutState,
                verifiedAutoCashOutTarget = verifiedAutoCashOutTarget,
                tapDispatched = false
            )
        }
        onTapDispatched?.invoke()

        onLog(
            LogCategory.BET,
            "Bet tapped $formattedStake",
            "Wanted $formattedStake, read back '$freshStakeReadBack', method=${tapResult.outcome}"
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
                (scan.balance - confirmScan.balance) >= stake * 0.90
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
                    (scan.balance - confirmScan.balance) >= stake * 0.90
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
                "Bet confirmed successfully"
            )
            BetAttemptResult(
                placed = true,
                confirmed = true,
                stakeWanted = stake,
                stakeReadBack = freshStakeReadBack,
                reason = "Bet placed $formattedStake",
                usingHandIndex = usingHandIndex,
                verifiedAutoCashOutState = verifiedAutoCashOutState,
                verifiedAutoCashOutTarget = verifiedAutoCashOutTarget,
                tapDispatched = true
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
                stakeWanted = stake,
                stakeReadBack = freshStakeReadBack,
                reason = failReason,
                usingHandIndex = usingHandIndex,
                verifiedAutoCashOutState = verifiedAutoCashOutState,
                verifiedAutoCashOutTarget = verifiedAutoCashOutTarget,
                tapDispatched = true
            )
        }
    }

    private suspend fun abort(
        stake: Double,
        reason: String,
        category: LogCategory,
        stakeReadBack: String = ""
    ): BetAttemptResult {
        onLog(category, reason, "Wanted ${StakeCalculator.formatStake(stake)}")
        return BetAttemptResult(
            placed = false,
            confirmed = false,
            stakeWanted = stake,
            stakeReadBack = stakeReadBack,
            reason = reason
        )
    }
}
