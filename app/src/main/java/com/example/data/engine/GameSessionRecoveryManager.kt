package com.example.data.engine

import com.example.data.model.GameRecoveryState
import com.example.data.model.GameSessionSnapshot
import com.example.data.model.LogCategory
import com.example.service.AccessibilityController
import com.example.service.AutoTouchDriver
import com.example.service.GamePhase
import com.example.service.PlatformScreenType
import com.example.service.ScreenMap
import com.example.service.UiTarget
import java.util.Locale

data class RecoveryEvaluation(
    val updatedSnapshot: GameSessionSnapshot?,
    val recoveryState: GameRecoveryState,
    val statusMessage: String? = null,
    val blockAutoBet: Boolean = false,
    val pauseCrashTracking: Boolean = false,
    val suppressStaleBetClear: Boolean = false,
    val justRecoveredGame: Boolean = false,
    val logMessage: String? = null,
    val logCategory: LogCategory = LogCategory.DETECTION
)

/**
 * Coordinates automatic recovery of the previously selected game when an active betting
 * session loses the game screen while remaining inside the same betting platform.
 *
 * Reuses AutoTouchDriver / AccessibilityController / GameAdapterRegistry and never
 * duplicates betting execution, Martingale progression, or strategy evaluation.
 */
class GameSessionRecoveryManager {

    companion object {
        const val CONFIRM_MISSING_MS = 650L
        const val MAX_CONFIRM_MISSING_MS = 1_200L
        const val LOADING_GRACE_MS = 2_000L
        const val RETRY_COOLDOWN_MS = 1_000L
        const val MAX_RECOVERY_ATTEMPTS = 4
        const val MAX_TRANSIENT_RECOVERY_ATTEMPTS = 8

        fun cooldownMsForAttempt(attemptCount: Int, isHardError: Boolean): Long {
            if (attemptCount <= 0) return 0L
            return if (isHardError) {
                when (attemptCount) {
                    1 -> 1_000L
                    2 -> 2_000L
                    else -> 2_500L
                }
            } else {
                when (attemptCount) {
                    1 -> 1_000L
                    2 -> 2_500L
                    3 -> 5_000L
                    4 -> 10_000L
                    5 -> 15_000L
                    6 -> 20_000L
                    else -> 30_000L
                }
            }
        }

        private val KNOWN_BRANDS = listOf(
            "betpawa",
            "sportybet",
            "betway",
            "1xbet",
            "22bet",
            "melbet",
            "paripesa",
            "premierbet",
            "mozzartbet",
            "sokabet",
            "wasafibet",
            "pmbet",
            "meridianbet",
            "bangbet",
            "odibets",
            "betika",
            "gsb"
        )

        private val CONFLICTING_GAME_NAMES = listOf(
            "aviator",
            "jetx",
            "spaceman",
            "plinko",
            "mines",
            "penalty",
            "balloon",
            "rocket",
            "zeppelin"
        )

        private val EXTERNAL_PAGE_HINTS = listOf(
            "google search",
            "search or type web address",
            "new tab",
            "youtube",
            "wikipedia",
            "discover",
            "bookmarks"
        )

        private val LOADING_ONLY_HINTS = listOf(
            "loading",
            "please wait",
            "connecting",
            "reconnecting"
        )

        private val HARD_ERROR_HINTS = listOf(
            "no internet",
            "offline",
            "connection lost",
            "network error",
            "timed out",
            "maintenance",
            "unavailable",
            "something went wrong",
            "502",
            "503",
            "504",
            "err_internet",
            "err_name_not_resolved",
            "not found",
            "404"
        )
    }

    suspend fun evaluate(
        saved: GameSessionSnapshot?,
        map: ScreenMap,
        isRunning: Boolean,
        driver: AutoTouchDriver?,
        eventTimeMs: Long
    ): RecoveryEvaluation {
        if (saved == null || !saved.sessionActive || saved.intentionallyStopped || !isRunning) {
            return RecoveryEvaluation(
                updatedSnapshot = saved,
                recoveryState = GameRecoveryState.IDLE
            )
        }

        if (!saved.hasIdentifiedGameAndPlatform) {
            return RecoveryEvaluation(
                updatedSnapshot = saved,
                recoveryState = GameRecoveryState.IDLE
            )
        }

        if (map.packageName.isBlank()) {
            return RecoveryEvaluation(
                updatedSnapshot = saved,
                recoveryState = saved.recoveryState,
                blockAutoBet = true,
                pauseCrashTracking = true,
                suppressStaleBetClear = true
            )
        }

        val exitedToLauncher = AccessibilityController.isLauncherPackage(map.packageName)
        if (!isSameBettingPlatform(saved, map) && !exitedToLauncher) {
            // Switched to another app or left the betting platform entirely -> NEVER trigger recovery
            val resetState = if (saved.recoveryState == GameRecoveryState.RECOVERY_FAILED) {
                GameRecoveryState.RECOVERY_FAILED
            } else {
                GameRecoveryState.SESSION_ACTIVE
            }
            val preserved = saved.copy(
                recoveryState = resetState,
                gameMissingSinceMs = 0L,
                missingScanCount = 0,
                updatedAtMs = eventTimeMs
            )
            return RecoveryEvaluation(
                updatedSnapshot = preserved,
                recoveryState = resetState,
                statusMessage = if (resetState == GameRecoveryState.RECOVERY_FAILED) {
                    "Recovery unsuccessful — user action required"
                } else {
                    "Paused outside ${saved.siteName.ifBlank { saved.gameTitle }}"
                },
                blockAutoBet = true,
                pauseCrashTracking = true,
                suppressStaleBetClear = true
            )
        }

        val wrongGameActive = isWrongGameActive(saved, map)
        val gameActiveAndMatches = map.gameWindowFound && !wrongGameActive

        if (gameActiveAndMatches) {
            val sufficientlyLoaded = map.betButton != null ||
                map.cancelButton != null ||
                map.stakeField != null ||
                (map.phase != GamePhase.UNKNOWN && (map.liveMultiplier != null || map.ribbonMultipliers.isNotEmpty()))

            if (saved.recoveryState.isInRecoveryFlow && !sufficientlyLoaded) {
                val verifying = saved.copy(
                    recoveryState = GameRecoveryState.VERIFYING_GAME,
                    recoveryStatusMessage = "Verifying game",
                    updatedAtMs = eventTimeMs
                )
                return RecoveryEvaluation(
                    updatedSnapshot = verifying,
                    recoveryState = GameRecoveryState.VERIFYING_GAME,
                    statusMessage = "Verifying game",
                    blockAutoBet = true,
                    pauseCrashTracking = true,
                    suppressStaleBetClear = true
                )
            }

            val wasRecovering = saved.recoveryState.isInRecoveryFlow
            val verifiedUrl = map.fullUrl?.takeIf { isValidGameUrlForSession(it, saved) } ?: saved.fullGameUrl
            val restored = saved.copy(
                platformHost = map.platformHost ?: saved.platformHost,
                fullGameUrl = verifiedUrl,
                recoveryState = GameRecoveryState.SESSION_ACTIVE,
                recoveryStatusMessage = if (wasRecovering) "Game recovered" else "",
                recoveryAttemptCount = 0,
                urlFailureCount = 0,
                gameMissingSinceMs = 0L,
                missingScanCount = 0,
                lastActiveGameSeenAtMs = eventTimeMs,
                updatedAtMs = eventTimeMs
            )
            return RecoveryEvaluation(
                updatedSnapshot = restored,
                recoveryState = GameRecoveryState.SESSION_ACTIVE,
                statusMessage = if (wasRecovering) "Game recovered" else null,
                blockAutoBet = wasRecovering,
                pauseCrashTracking = false,
                suppressStaleBetClear = false,
                justRecoveredGame = wasRecovering,
                logMessage = if (wasRecovering) "Game recovered: ${saved.gameTitle} on ${saved.siteName}" else null,
                logCategory = LogCategory.DETECTION
            )
        }

        // Central trigger satisfied: active session + same platform in foreground + selected game missing
        val screenType = classifyEffectiveScreen(map, wrongGameActive)
        val isHardError = isHardErrorScreen(map)
        val isLoadingOnly = screenType == PlatformScreenType.LOADING_OR_ERROR && !isHardError

        // 1) Initial confirmation debounce so transient animations / loading never falsely trigger recovery
        if (saved.recoveryState == GameRecoveryState.SESSION_ACTIVE || saved.recoveryState == GameRecoveryState.IDLE) {
            val enteringMissing = saved.copy(
                recoveryState = GameRecoveryState.GAME_MISSING,
                recoveryStatusMessage = "Game screen lost",
                gameMissingSinceMs = eventTimeMs,
                missingScanCount = 1,
                updatedAtMs = eventTimeMs
            )
            return RecoveryEvaluation(
                updatedSnapshot = enteringMissing,
                recoveryState = GameRecoveryState.GAME_MISSING,
                statusMessage = "Game screen lost",
                blockAutoBet = true,
                pauseCrashTracking = true,
                suppressStaleBetClear = true,
                logMessage = "Game screen lost (${screenType.name}) on ${saved.siteName}"
            )
        }

        if (saved.recoveryState == GameRecoveryState.GAME_MISSING) {
            val missingSince = if (saved.gameMissingSinceMs > 0L) saved.gameMissingSinceMs else eventTimeMs
            val elapsedMissing = (eventTimeMs - missingSince).coerceAtLeast(0L)
            val scans = saved.missingScanCount + 1

            val confirmed = when {
                screenType == PlatformScreenType.LOGIN_SCREEN -> scans >= 2 || elapsedMissing >= 800L
                isLoadingOnly -> elapsedMissing >= LOADING_GRACE_MS
                else -> (scans >= 2 && elapsedMissing >= CONFIRM_MISSING_MS) || elapsedMissing >= MAX_CONFIRM_MISSING_MS
            }

            if (!confirmed) {
                val waitingConfirm = saved.copy(
                    missingScanCount = scans,
                    gameMissingSinceMs = missingSince,
                    recoveryStatusMessage = if (isLoadingOnly) "Game screen lost" else "Game screen lost",
                    updatedAtMs = eventTimeMs
                )
                return RecoveryEvaluation(
                    updatedSnapshot = waitingConfirm,
                    recoveryState = GameRecoveryState.GAME_MISSING,
                    statusMessage = "Game screen lost",
                    blockAutoBet = true,
                    pauseCrashTracking = true,
                    suppressStaleBetClear = true
                )
            }

            val pendingStatus = if (screenType == PlatformScreenType.LOGIN_SCREEN) {
                "Waiting for login"
            } else {
                "Recovering previous game"
            }
            val confirmedMissing = saved.copy(
                recoveryState = GameRecoveryState.RECOVERY_PENDING,
                recoveryStatusMessage = pendingStatus,
                gameMissingSinceMs = missingSince,
                missingScanCount = scans,
                updatedAtMs = eventTimeMs
            )
            val validRecoveryUrl = saved.fullGameUrl?.takeIf { isValidGameUrlForSession(it, saved) }
            val hasDirectReopenPath = (saved.isBrowserPlatform && validRecoveryUrl != null) ||
                findMatchingGameTarget(saved, map.clickableTargets, map) != null

            // Fall through into recovery execution unless login or early loading without reopen path requires waiting
            if (screenType == PlatformScreenType.LOGIN_SCREEN || (isLoadingOnly && !hasDirectReopenPath)) {
                return RecoveryEvaluation(
                    updatedSnapshot = confirmedMissing,
                    recoveryState = GameRecoveryState.RECOVERY_PENDING,
                    statusMessage = pendingStatus,
                    blockAutoBet = true,
                    pauseCrashTracking = true,
                    suppressStaleBetClear = true,
                    logMessage = if (screenType == PlatformScreenType.LOGIN_SCREEN) {
                        "Waiting for login on ${saved.siteName}"
                    } else {
                        "Waiting for platform loading to settle"
                    }
                )
            }
            return attemptReopenStep(confirmedMissing, map, screenType, wrongGameActive, driver, eventTimeMs)
        }

        // 2) Already in RECOVERY_PENDING / REOPENING_GAME / VERIFYING_GAME / RECOVERY_FAILED
        if (screenType == PlatformScreenType.LOGIN_SCREEN) {
            // Never bypass authentication or press login controls automatically; reset attempt counters so post-login resumes immediately
            val waitingLogin = saved.copy(
                recoveryState = GameRecoveryState.RECOVERY_PENDING,
                recoveryStatusMessage = "Waiting for login",
                recoveryAttemptCount = 0,
                urlFailureCount = 0,
                lastRecoveryAttemptMs = 0L,
                updatedAtMs = eventTimeMs
            )
            return RecoveryEvaluation(
                updatedSnapshot = waitingLogin,
                recoveryState = GameRecoveryState.RECOVERY_PENDING,
                statusMessage = "Waiting for login",
                blockAutoBet = true,
                pauseCrashTracking = true,
                suppressStaleBetClear = true,
                logMessage = if (saved.recoveryStatusMessage != "Waiting for login") "Waiting for user login on ${saved.siteName}" else null
            )
        }

        if (isLoadingOnly) {
            val missingElapsed = if (saved.gameMissingSinceMs > 0L) (eventTimeMs - saved.gameMissingSinceMs).coerceAtLeast(0L) else 0L
            val validRecoveryUrl = saved.fullGameUrl?.takeIf { isValidGameUrlForSession(it, saved) }
            val hasDirectReopenPath = (saved.isBrowserPlatform && validRecoveryUrl != null) ||
                findMatchingGameTarget(saved, map.clickableTargets, map) != null
            if (saved.recoveryState != GameRecoveryState.RECOVERY_FAILED &&
                hasDirectReopenPath &&
                missingElapsed >= LOADING_GRACE_MS
            ) {
                return attemptReopenStep(saved, map, screenType, wrongGameActive, driver, eventTimeMs)
            }
            val waitingLoad = saved.copy(
                recoveryState = if (saved.recoveryState == GameRecoveryState.RECOVERY_FAILED) {
                    GameRecoveryState.RECOVERY_FAILED
                } else {
                    GameRecoveryState.RECOVERY_PENDING
                },
                recoveryStatusMessage = if (saved.recoveryState == GameRecoveryState.RECOVERY_FAILED) {
                    "Recovery unsuccessful — user action required"
                } else {
                    "Recovering previous game"
                },
                updatedAtMs = eventTimeMs
            )
            return RecoveryEvaluation(
                updatedSnapshot = waitingLoad,
                recoveryState = waitingLoad.recoveryState,
                statusMessage = waitingLoad.recoveryStatusMessage,
                blockAutoBet = true,
                pauseCrashTracking = true,
                suppressStaleBetClear = true
            )
        }

        if (saved.recoveryState == GameRecoveryState.RECOVERY_FAILED) {
            // If platform became healthy again after a prior error/unavailable page or offers a valid game card, allow resuming recovery
            val wasFromError = saved.recoveryStatusMessage.contains("error", ignoreCase = true) ||
                HARD_ERROR_HINTS.any { saved.recoveryStatusMessage.lowercase(Locale.US).contains(it) }
            val hasHealthyGameTarget = !isHardError &&
                findMatchingGameTarget(saved, map.clickableTargets, map) != null
            val recoveredToHealthyPlatform = !isHardError &&
                (screenType == PlatformScreenType.PLATFORM_HOME || screenType == PlatformScreenType.GAME_LOBBY)
            if ((wasFromError && recoveredToHealthyPlatform) || hasHealthyGameTarget) {
                val resumed = saved.copy(
                    recoveryState = GameRecoveryState.RECOVERY_PENDING,
                    recoveryStatusMessage = "Recovering previous game",
                    recoveryAttemptCount = 0,
                    urlFailureCount = 0,
                    lastRecoveryAttemptMs = 0L,
                    updatedAtMs = eventTimeMs
                )
                return attemptReopenStep(resumed, map, screenType, wrongGameActive, driver, eventTimeMs)
            }
            return RecoveryEvaluation(
                updatedSnapshot = saved,
                recoveryState = GameRecoveryState.RECOVERY_FAILED,
                statusMessage = "Recovery unsuccessful — user action required",
                blockAutoBet = true,
                pauseCrashTracking = true,
                suppressStaleBetClear = true
            )
        }

        return attemptReopenStep(saved, map, screenType, wrongGameActive, driver, eventTimeMs)
    }

    private suspend fun attemptReopenStep(
        saved: GameSessionSnapshot,
        map: ScreenMap,
        screenType: PlatformScreenType,
        wrongGameActive: Boolean,
        driver: AutoTouchDriver?,
        eventTimeMs: Long
    ): RecoveryEvaluation {
        val hardErrorNow = isHardErrorScreen(map)
        val requiredCooldownMs = cooldownMsForAttempt(saved.recoveryAttemptCount, hardErrorNow)
        if (saved.lastRecoveryAttemptMs > 0L && (eventTimeMs - saved.lastRecoveryAttemptMs) < requiredCooldownMs) {
            val waitStatus = if (saved.recoveryState == GameRecoveryState.VERIFYING_GAME) {
                "Verifying game"
            } else {
                "Recovering previous game"
            }
            return RecoveryEvaluation(
                updatedSnapshot = saved.copy(updatedAtMs = eventTimeMs),
                recoveryState = saved.recoveryState,
                statusMessage = waitStatus,
                blockAutoBet = true,
                pauseCrashTracking = true,
                suppressStaleBetClear = true
            )
        }

        val maxAllowedAttempts = if (hardErrorNow) MAX_RECOVERY_ATTEMPTS else MAX_TRANSIENT_RECOVERY_ATTEMPTS
        if (saved.recoveryAttemptCount >= maxAllowedAttempts) {
            val failed = saved.copy(
                recoveryState = GameRecoveryState.RECOVERY_FAILED,
                recoveryStatusMessage = "Recovery unsuccessful — user action required",
                updatedAtMs = eventTimeMs
            )
            return RecoveryEvaluation(
                updatedSnapshot = failed,
                recoveryState = GameRecoveryState.RECOVERY_FAILED,
                statusMessage = "Recovery unsuccessful — user action required",
                blockAutoBet = true,
                pauseCrashTracking = true,
                suppressStaleBetClear = true,
                logMessage = "Game session recovery failed after $maxAllowedAttempts attempts",
                logCategory = LogCategory.ERROR
            )
        }

        val urlFailures = if (saved.recoveryState == GameRecoveryState.VERIFYING_GAME && !saved.fullGameUrl.isNullOrBlank()) {
            saved.urlFailureCount + 1
        } else {
            saved.urlFailureCount
        }

        val currentUrlLower = map.fullUrl?.trim()?.lowercase(Locale.US).orEmpty()
        val savedGameToken = saved.gameId.takeIf { it.isNotBlank() && it != "unknown" }
            ?: saved.gameTitle.trim().lowercase(Locale.US)
        val onLauncher = AccessibilityController.isLauncherPackage(map.packageName)
        val alreadyOnSavedGameUrl = !onLauncher &&
            !wrongGameActive &&
            currentUrlLower.isNotBlank() &&
            savedGameToken.isNotBlank() &&
            currentUrlLower.contains(savedGameToken) &&
            screenType != PlatformScreenType.PLATFORM_HOME &&
            screenType != PlatformScreenType.GAME_LOBBY &&
            screenType != PlatformScreenType.LOGIN_SCREEN

        if (alreadyOnSavedGameUrl) {
            return RecoveryEvaluation(
                updatedSnapshot = saved.copy(
                    recoveryState = GameRecoveryState.RECOVERY_PENDING,
                    recoveryStatusMessage = "Waiting for game controls",
                    updatedAtMs = eventTimeMs
                ),
                recoveryState = GameRecoveryState.RECOVERY_PENDING,
                statusMessage = "Waiting for game controls",
                blockAutoBet = true,
                pauseCrashTracking = true,
                suppressStaleBetClear = true
            )
        }

        // Priority 1: Saved full game URL inside browser platform (never invent URLs)
        val savedUrl = saved.fullGameUrl?.takeIf { isValidGameUrlForSession(it, saved) }
        if (driver != null && saved.isBrowserPlatform && savedUrl != null && urlFailures < 1 && !wrongGameActive) {
            val launched = driver.openSavedGameUrl(savedUrl, saved.platformPackage)
            if (launched) {
                val reopening = saved.copy(
                    recoveryState = GameRecoveryState.VERIFYING_GAME,
                    recoveryStatusMessage = "Reopening selected game",
                    recoveryAttemptCount = saved.recoveryAttemptCount + 1,
                    urlFailureCount = urlFailures,
                    lastRecoveryAttemptMs = eventTimeMs,
                    updatedAtMs = eventTimeMs
                )
                return RecoveryEvaluation(
                    updatedSnapshot = reopening,
                    recoveryState = GameRecoveryState.VERIFYING_GAME,
                    statusMessage = "Reopening selected game",
                    blockAutoBet = true,
                    pauseCrashTracking = true,
                    suppressStaleBetClear = true,
                    logMessage = "Reopening ${saved.gameTitle} via saved URL (attempt ${reopening.recoveryAttemptCount})"
                )
            }
        }

        // Priority 2: Click exact matching game card/link from scanned accessibility / OCR targets
        val targets = if (onLauncher) {
            emptyList()
        } else {
            map.clickableTargets.ifEmpty {
                driver?.findVisibleClickableTargets().orEmpty()
            }
        }
        val exactGameTarget = findMatchingGameTarget(saved, targets, map)
        if (driver != null && exactGameTarget != null) {
            val clickRes = driver.clickTarget(
                target = exactGameTarget,
                allowDebounceSkip = false,
                sourceFunction = "GameSessionRecoveryManager.attemptReopenStep.gameCard",
                actionType = com.example.service.TouchActionType.RECOVERY_NAV_TAP
            )
            if (clickRes.isProceedable) {
                val reopening = saved.copy(
                    recoveryState = GameRecoveryState.VERIFYING_GAME,
                    recoveryStatusMessage = "Reopening selected game",
                    recoveryAttemptCount = saved.recoveryAttemptCount + 1,
                    urlFailureCount = urlFailures,
                    lastRecoveryAttemptMs = eventTimeMs,
                    updatedAtMs = eventTimeMs
                )
                return RecoveryEvaluation(
                    updatedSnapshot = reopening,
                    recoveryState = GameRecoveryState.VERIFYING_GAME,
                    statusMessage = "Reopening selected game",
                    blockAutoBet = true,
                    pauseCrashTracking = true,
                    suppressStaleBetClear = true,
                    logMessage = "Reopening ${saved.gameTitle} via target '${exactGameTarget.primaryText()}' (attempt ${reopening.recoveryAttemptCount})"
                )
            }
        }

        // Priority 3: Safe section navigation when on an unrelated platform sub-page or wrong game
        if (driver != null && !onLauncher && (screenType == PlatformScreenType.OTHER_PLATFORM_PAGE || screenType == PlatformScreenType.PLATFORM_HOME || wrongGameActive)) {
            val navTarget = findLobbyNavigationTarget(targets, map)
            if (navTarget != null) {
                val clickRes = driver.clickTarget(
                    target = navTarget,
                    allowDebounceSkip = false,
                    sourceFunction = "GameSessionRecoveryManager.attemptReopenStep.lobbyNav",
                    actionType = com.example.service.TouchActionType.RECOVERY_NAV_TAP
                )
                if (clickRes.isProceedable) {
                    val navigating = saved.copy(
                        recoveryState = GameRecoveryState.RECOVERY_PENDING,
                        recoveryStatusMessage = "Recovering previous game",
                        recoveryAttemptCount = saved.recoveryAttemptCount + 1,
                        urlFailureCount = urlFailures,
                        lastRecoveryAttemptMs = eventTimeMs,
                        updatedAtMs = eventTimeMs
                    )
                    return RecoveryEvaluation(
                        updatedSnapshot = navigating,
                        recoveryState = GameRecoveryState.RECOVERY_PENDING,
                        statusMessage = "Recovering previous game",
                        blockAutoBet = true,
                        pauseCrashTracking = true,
                        suppressStaleBetClear = true,
                        logMessage = "Navigating via '${navTarget.primaryText()}' to recover ${saved.gameTitle}"
                    )
                }
            }
        }

        // No safe navigation action succeeded on this scan — record failed attempt and enforce bounded retry cap
        val nextAttempts = saved.recoveryAttemptCount + 1
        val exhausted = nextAttempts >= maxAllowedAttempts
        val nextState = if (exhausted) GameRecoveryState.RECOVERY_FAILED else GameRecoveryState.RECOVERY_PENDING
        val nextMsg = if (exhausted) {
            "Recovery unsuccessful — user action required"
        } else if (hardErrorNow) {
            "Recovering previous game (platform error)"
        } else {
            "Recovering previous game"
        }
        return RecoveryEvaluation(
            updatedSnapshot = saved.copy(
                recoveryState = nextState,
                recoveryStatusMessage = nextMsg,
                recoveryAttemptCount = nextAttempts,
                urlFailureCount = urlFailures,
                lastRecoveryAttemptMs = eventTimeMs,
                updatedAtMs = eventTimeMs
            ),
            recoveryState = nextState,
            statusMessage = nextMsg,
            blockAutoBet = true,
            pauseCrashTracking = true,
            suppressStaleBetClear = true,
            logMessage = if (exhausted) "Game session recovery exhausted retries: user action required" else null,
            logCategory = if (exhausted) LogCategory.ERROR else LogCategory.SKIP
        )
    }

    fun isSameBettingPlatform(saved: GameSessionSnapshot, map: ScreenMap): Boolean {
        if (!saved.platformPackage.equals(map.packageName, ignoreCase = true)) {
            return false
        }
        if (!saved.isBrowserPlatform) {
            val currentHost = map.platformHost?.lowercase(Locale.US)
            val savedBrand = extractBrand(saved.platformHost, saved.siteName)
            if (currentHost != null && savedBrand != null) {
                val currentBrand = extractBrand(currentHost, map.siteUrl)
                if (currentBrand != null && currentBrand != savedBrand) return false
            }
            return true
        }

        val savedBrand = extractBrand(saved.platformHost, saved.siteName)
        val savedHost = saved.platformHost?.lowercase(Locale.US)?.removePrefix("www.")
        val currentHost = map.platformHost?.lowercase(Locale.US)?.removePrefix("www.")

        if (currentHost != null) {
            if (savedHost != null && hostsMatch(savedHost, currentHost)) return true
            val currentBrand = extractBrand(currentHost, map.siteUrl)
            if (savedBrand != null && currentBrand != null) {
                return savedBrand == currentBrand
            }
            // Different explicit website host (e.g. google.com, youtube.com, sportybet.com) -> left platform
            return false
        }

        // No explicit URL/host extracted from scan: verify against visible screen signals without blindly assuming
        val combinedTexts = map.visibleTexts.joinToString(" ").lowercase(Locale.US)
        if (combinedTexts.isNotBlank()) {
            if (EXTERNAL_PAGE_HINTS.any { combinedTexts.contains(it) } &&
                (savedBrand == null || !combinedTexts.contains(savedBrand))
            ) {
                return false
            }
            if (savedBrand != null && combinedTexts.contains(savedBrand)) {
                return true
            }
            val otherBrand = KNOWN_BRANDS.firstOrNull { it != savedBrand && combinedTexts.contains(it) }
            if (otherBrand != null) {
                return false
            }
        }

        if (map.gameWindowFound && (saved.siteName.isBlank() || map.siteUrl.equals(saved.siteName, ignoreCase = true))) {
            return true
        }

        return map.platformScreenType != PlatformScreenType.UNKNOWN &&
            (saved.siteName.isBlank() || map.siteUrl.equals(saved.siteName, ignoreCase = true))
    }

    fun isWrongGameActive(saved: GameSessionSnapshot, map: ScreenMap): Boolean {
        if (!map.gameWindowFound) return false
        val savedId = saved.gameId.trim().lowercase(Locale.US)
        val savedTitle = saved.gameTitle.trim().lowercase(Locale.US)
        val detectedId = map.detectedGameId?.trim()?.lowercase(Locale.US)
        val detectedTitle = map.gameName.trim().lowercase(Locale.US)
        val urlLower = map.fullUrl?.lowercase(Locale.US).orEmpty()

        if (savedId.isNotBlank() && savedId != "unknown") {
            if (!detectedId.isNullOrBlank() && detectedId != "unknown" && detectedId != savedId) {
                return true
            }
            for (known in CONFLICTING_GAME_NAMES) {
                if (known != savedId && !savedTitle.contains(known) && urlLower.contains(known)) {
                    return true
                }
            }
        }

        if (savedTitle.isNotBlank() &&
            savedTitle != "crash game" &&
            detectedTitle.isNotBlank() &&
            detectedTitle != "crash game" &&
            !detectedTitle.equals(savedTitle, ignoreCase = true)
        ) {
            return true
        }
        return false
    }

    private fun isSafeRecoveryTarget(target: UiTarget, map: ScreenMap?): Boolean {
        if (!target.isVisible || !target.isEnabled || target.bounds.isEmpty || target.isEditable) return false
        val viewLower = target.viewId.lowercase(Locale.US)
        if (viewLower.contains("url_bar") || viewLower.contains("omnibox") || viewLower.contains("address")) {
            return false
        }
        if (AccessibilityController.isExitControlCandidate(target, map?.viewportBounds)) {
            return false
        }
        if (map != null) {
            if (map.exitControlTargets.any { it.bounds.overlaps(target.bounds) }) {
                return false
            }
        }
        return true
    }

    fun findMatchingGameTarget(
        saved: GameSessionSnapshot,
        targets: List<UiTarget>,
        map: ScreenMap? = null
    ): UiTarget? {
        if (targets.isEmpty()) return null
        val targetTitle = saved.gameTitle.trim().lowercase(Locale.US)
        val targetId = saved.gameId.trim().lowercase(Locale.US)
        if (targetTitle.isBlank()) return null

        val wordRegex = Regex("\\b${Regex.escape(targetTitle)}\\b", RegexOption.IGNORE_CASE)
        val disqualifiedSuffixRegex = Regex("\\b${Regex.escape(targetTitle)}\\s*(?:2|3|ii|iii|pro|vip|deluxe|plus)\\b", RegexOption.IGNORE_CASE)
        val excludedPeers = CONFLICTING_GAME_NAMES.filter { it != targetId && !targetTitle.contains(it) }

        val eligible = targets.filter { t ->
            if (!isSafeRecoveryTarget(t, map)) return@filter false
            val label = t.primaryText().trim()
            val lower = label.lowercase(Locale.US)
            if (lower.isBlank()) return@filter false
            if (excludedPeers.any { lower.contains(it) }) return@filter false
            if (disqualifiedSuffixRegex.containsMatchIn(lower)) return@filter false
            true
        }

        // Priority 1: Exact label or exact line match (e.g. "Aviator" or "Aviator\nSpribe")
        val exactMatch = eligible.firstOrNull { t ->
            val lines = t.primaryText().split('\n').map { it.trim().lowercase(Locale.US) }
            t.primaryText().trim().equals(targetTitle, ignoreCase = true) ||
                lines.any { it == targetTitle }
        }
        if (exactMatch != null) return exactMatch

        // Priority 2: Exact word-boundary match (e.g. "Play Aviator" / viewId "game_aviator")
        return eligible.firstOrNull { t ->
            val combined = "${t.text} ${t.contentDescription} ${t.viewId}"
            wordRegex.containsMatchIn(combined)
        }
    }

    private fun findLobbyNavigationTarget(targets: List<UiTarget>, map: ScreenMap? = null): UiTarget? {
        val navKeywords = listOf("casino", "crash games", "crash", "games", "home", "lobby")
        val eligible = targets.filter { t -> isSafeRecoveryTarget(t, map) }
        for (keyword in navKeywords) {
            val exact = eligible.firstOrNull { it.primaryText().trim().equals(keyword, ignoreCase = true) }
            if (exact != null) return exact
        }
        return eligible.firstOrNull { t ->
            val txt = t.primaryText().trim().lowercase(Locale.US)
            txt.length <= 24 && navKeywords.any { kw -> txt.contains(kw) }
        }
    }

    private fun classifyEffectiveScreen(map: ScreenMap, wrongGameActive: Boolean): PlatformScreenType {
        if (wrongGameActive) return PlatformScreenType.OTHER_PLATFORM_PAGE
        if (map.platformScreenType != PlatformScreenType.UNKNOWN) return map.platformScreenType
        val joined = map.visibleTexts.joinToString(" ").lowercase(Locale.US)
        return when {
            joined.contains("login") || joined.contains("log in") || joined.contains("sign in") || joined.contains("password") ->
                PlatformScreenType.LOGIN_SCREEN
            isHardErrorScreen(map) || LOADING_ONLY_HINTS.any { joined.contains(it) } ->
                PlatformScreenType.LOADING_OR_ERROR
            joined.contains("casino") || joined.contains("crash") || joined.contains("games") ->
                PlatformScreenType.GAME_LOBBY
            joined.contains("home") || joined.contains("sports") || joined.contains("deposit") ->
                PlatformScreenType.PLATFORM_HOME
            else -> PlatformScreenType.OTHER_PLATFORM_PAGE
        }
    }

    private fun isHardErrorScreen(map: ScreenMap): Boolean {
        val joined = map.visibleTexts.joinToString(" ").lowercase(Locale.US)
        return HARD_ERROR_HINTS.any { joined.contains(it) }
    }

    private fun isValidGameUrlForSession(url: String, saved: GameSessionSnapshot): Boolean {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
            return false
        }
        val lower = trimmed.lowercase(Locale.US)
        if (lower.contains("/login") || lower.contains("/signin") || lower.contains("/auth")) return false
        val host = lower.substringAfter("://").substringBefore('/').removePrefix("www.")
        val savedHost = saved.platformHost?.lowercase(Locale.US)?.removePrefix("www.")
        if (savedHost != null && !hostsMatch(savedHost, host)) return false
        val gameToken = saved.gameId.takeIf { it.isNotBlank() && it != "unknown" }
            ?: saved.gameTitle.trim().lowercase(Locale.US)
        return gameToken.isBlank() || lower.contains(gameToken) || lower.contains("casino") || lower.contains("crash")
    }

    private fun hostsMatch(a: String, b: String): Boolean {
        val cleanA = a.lowercase(Locale.US).removePrefix("www.")
        val cleanB = b.lowercase(Locale.US).removePrefix("www.")
        if (cleanA == cleanB) return true
        val rootA = cleanA.split('.').takeLast(2).joinToString(".")
        val rootB = cleanB.split('.').takeLast(2).joinToString(".")
        if (rootA.isNotBlank() && rootA == rootB) return true
        val brandA = KNOWN_BRANDS.firstOrNull { cleanA.contains(it) }
        val brandB = KNOWN_BRANDS.firstOrNull { cleanB.contains(it) }
        return brandA != null && brandA == brandB
    }

    private fun extractBrand(host: String?, siteName: String?): String? {
        val h = host?.lowercase(Locale.US).orEmpty()
        val s = siteName?.lowercase(Locale.US).orEmpty()
        return KNOWN_BRANDS.firstOrNull { h.contains(it) || s.contains(it) }
    }
}
