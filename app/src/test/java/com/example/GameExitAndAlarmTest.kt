package com.example

import com.example.data.engine.GameSessionRecoveryManager
import com.example.data.model.GameRecoveryState
import com.example.data.model.GameSessionSnapshot
import com.example.service.AccessibilityController
import com.example.service.GamePhase
import com.example.service.PlatformScreenType
import com.example.service.RectBounds
import com.example.service.ScreenMap
import com.example.service.UiTarget
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GameExitAndAlarmTest {

    private lateinit var recoveryManager: GameSessionRecoveryManager

    private fun sampleActiveSession(
        platformPackage: String = "com.android.chrome",
        platformHost: String = "sportybet.com",
        gameTitle: String = "Aviator",
        fullGameUrl: String = "https://www.sportybet.com/ke/games/aviator"
    ): GameSessionSnapshot = GameSessionSnapshot(
        sessionActive = true,
        intentionallyStopped = false,
        wasAutomationRunning = true,
        platformPackage = platformPackage,
        platformHost = platformHost,
        siteName = "SportyBet",
        isBrowserPlatform = true,
        gameId = "aviator",
        gameTitle = gameTitle,
        fullGameUrl = fullGameUrl,
        recoveryState = GameRecoveryState.SESSION_ACTIVE
    )

    private fun sampleMap(
        packageName: String = "com.android.chrome",
        platformHost: String? = "sportybet.com",
        gameWindowFound: Boolean = true,
        fullUrl: String? = "https://www.sportybet.com/ke/games/aviator",
        platformScreenType: PlatformScreenType = PlatformScreenType.GAME_ACTIVE,
        hasImeWindow: Boolean = false,
        timestampMs: Long = 1000L
    ): ScreenMap {
        val betBtn = if (gameWindowFound) {
            UiTarget(
                nodeId = "bet_button_1",
                bounds = RectBounds(100, 100, 200, 200),
                text = "BET"
            )
        } else null
        return ScreenMap(
            timestampMs = timestampMs,
            packageName = packageName,
            betButton = betBtn,
            phase = if (gameWindowFound) GamePhase.BETTING_OPEN else GamePhase.UNKNOWN,
            platformHost = platformHost,
            fullUrl = fullUrl,
            platformScreenType = platformScreenType,
            hasImeWindow = hasImeWindow
        )
    }

    /**
     * Helper mirroring AutomationEngine's exit-alarm activation rule:
     * Returns true if an exit alarm condition is met.
     */
    private fun isAlarmTriggered(
        savedSnap: GameSessionSnapshot,
        eval: com.example.data.engine.RecoveryEvaluation,
        map: ScreenMap,
        ownAppPackage: String = "com.example.betmanager",
        nowMs: Long = map.timestampMs
    ): Boolean {
        val samePlatformValidGame = map.gameWindowFound &&
            recoveryManager.isSameBettingPlatform(savedSnap, map) &&
            !recoveryManager.isWrongGameActive(savedSnap, map) &&
            eval.recoveryState == GameRecoveryState.SESSION_ACTIVE
        if (samePlatformValidGame) return false

        val isOwnApp = map.packageName == ownAppPackage ||
            map.packageName.contains("betmanager", ignoreCase = true)
        val isLauncherExit = AccessibilityController.isLauncherPackage(map.packageName)
        val isIgnoredPkg = AccessibilityController.isIgnoredSystemPackage(map.packageName, ownAppPackage) &&
            !isLauncherExit
        val missingElapsedMs = if (savedSnap.gameMissingSinceMs > 0L) {
            (nowMs - savedSnap.gameMissingSinceMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val isTransientLoading = (map.platformScreenType == PlatformScreenType.LOADING_OR_ERROR ||
            map.packageName.isBlank() ||
            (!map.gameWindowFound && map.packageName.equals(savedSnap.platformPackage, ignoreCase = true) &&
                map.platformScreenType != PlatformScreenType.GAME_LOBBY &&
                map.platformScreenType != PlatformScreenType.PLATFORM_HOME)) &&
            missingElapsedMs < GameSessionRecoveryManager.LOADING_GRACE_MS
        val isSamePlatformExit = recoveryManager.isSameBettingPlatform(savedSnap, map) &&
            eval.recoveryState == GameRecoveryState.GAME_MISSING &&
            !isTransientLoading
        val isExternalExit = !map.gameWindowFound &&
            eval.recoveryState == GameRecoveryState.GAME_MISSING &&
            map.packageName.isNotBlank() &&
            !isOwnApp &&
            !isIgnoredPkg &&
            !map.hasImeWindow &&
            !isTransientLoading &&
            savedSnap.missingScanCount >= 2 &&
            missingElapsedMs >= 1_000L &&
            !recoveryManager.isSameBettingPlatform(savedSnap, map)

        return isSamePlatformExit || isExternalExit
    }

    @Before
    fun setup() {
        recoveryManager = GameSessionRecoveryManager()
    }

    // 1. Correct game remains active: no alarm.
    @Test
    fun correctGameRemainsActive_noAlarm() = runBlocking {
        val session = sampleActiveSession()
        val map = sampleMap(
            packageName = "com.android.chrome",
            platformHost = "sportybet.com",
            gameWindowFound = true,
            fullUrl = "https://www.sportybet.com/ke/games/aviator"
        )
        val eval = recoveryManager.evaluate(session, map, isRunning = true, driver = null, eventTimeMs = 1000L)
        assertEquals(GameRecoveryState.SESSION_ACTIVE, eval.recoveryState)
        assertFalse(isAlarmTriggered(session, eval, map))
    }

    // 2. One temporary empty scan: no alarm.
    @Test
    fun oneTemporaryEmptyScan_noAlarm() = runBlocking {
        val session = sampleActiveSession()
        // Single empty scan where gameWindowFound is false and no URL
        val map = sampleMap(
            packageName = "com.android.chrome",
            platformHost = null,
            gameWindowFound = false,
            fullUrl = null,
            timestampMs = 1000L
        )
        val eval = recoveryManager.evaluate(session, map, isRunning = true, driver = null, eventTimeMs = 1000L)
        // With scans < 2 and elapsed < MAX_CONFIRM_MISSING_MS, remains SESSION_ACTIVE (pending confirmation)
        assertEquals(GameRecoveryState.SESSION_ACTIVE, eval.recoveryState)
        val updatedSnap = eval.updatedSnapshot ?: session
        assertFalse(isAlarmTriggered(updatedSnap, eval, map, nowMs = 1000L))
    }

    // 3. Missing URL with correct browser package: no false alarm.
    @Test
    fun missingUrlWithCorrectBrowserPackage_noFalseAlarm() = runBlocking {
        val session = sampleActiveSession()
        val map = sampleMap(
            packageName = "com.android.chrome",
            platformHost = null,
            gameWindowFound = true,
            fullUrl = null
        )
        assertTrue(recoveryManager.isSameBettingPlatform(session, map))
        val eval = recoveryManager.evaluate(session, map, isRunning = true, driver = null, eventTimeMs = 1000L)
        assertEquals(GameRecoveryState.SESSION_ACTIVE, eval.recoveryState)
        assertFalse(isAlarmTriggered(session, eval, map))
    }

    // 4. Provider iframe host: no false alarm.
    @Test
    fun providerIframeHost_noFalseAlarm() = runBlocking {
        val session = sampleActiveSession()
        // Provider hosts like spribe.co / launch.spribe.io embedded inside the game
        assertTrue(GameSessionRecoveryManager.isProviderHost("spribe.co"))
        assertTrue(GameSessionRecoveryManager.isProviderHost("launch.spribe.io"))
        assertTrue(GameSessionRecoveryManager.isProviderHost("pragmaticplay.net"))

        val map = sampleMap(
            packageName = "com.android.chrome",
            platformHost = "spribe.co",
            gameWindowFound = true,
            fullUrl = "https://launch.spribe.io/game/aviator"
        )
        assertTrue(recoveryManager.isSameBettingPlatform(session, map))
        val eval = recoveryManager.evaluate(session, map, isRunning = true, driver = null, eventTimeMs = 1000L)
        assertEquals(GameRecoveryState.SESSION_ACTIVE, eval.recoveryState)
        assertFalse(isAlarmTriggered(session, eval, map))
    }

    // 5. Temporary loading or redraw: no false alarm.
    @Test
    fun temporaryLoadingOrRedraw_noFalseAlarm() = runBlocking {
        val session = sampleActiveSession()
        val map = sampleMap(
            packageName = "com.android.chrome",
            platformHost = "sportybet.com",
            gameWindowFound = false,
            platformScreenType = PlatformScreenType.LOADING_OR_ERROR,
            timestampMs = 1500L
        )
        val eval = recoveryManager.evaluate(session, map, isRunning = true, driver = null, eventTimeMs = 1500L)
        val updatedSnap = eval.updatedSnapshot ?: session
        assertFalse(isAlarmTriggered(updatedSnap, eval, map, nowMs = 1500L))
    }

    // 6. Actual exit to platform lobby: alarm activates.
    @Test
    fun actualExitToPlatformLobby_alarmActivates() = runBlocking {
        val session = sampleActiveSession()
        // User exited the game canvas into the casino lobby
        val map = sampleMap(
            packageName = "com.android.chrome",
            platformHost = "sportybet.com",
            gameWindowFound = false,
            platformScreenType = PlatformScreenType.GAME_LOBBY,
            timestampMs = 2000L
        )
        val eval = recoveryManager.evaluate(session, map, isRunning = true, driver = null, eventTimeMs = 2000L)
        assertEquals(GameRecoveryState.GAME_MISSING, eval.recoveryState)
        val updatedSnap = eval.updatedSnapshot ?: session
        assertTrue(isAlarmTriggered(updatedSnap, eval, map, nowMs = 2000L))
    }

    // 7. Actual exit to another application: alarm activates after confirmation.
    @Test
    fun actualExitToAnotherApplication_alarmActivatesAfterConfirmation() = runBlocking {
        val session = sampleActiveSession()
        val youtubeMap = sampleMap(
            packageName = "com.google.android.youtube",
            platformHost = "youtube.com",
            gameWindowFound = false,
            timestampMs = 1000L
        )
        // Scan 1: not confirmed yet (scans < 2)
        val eval1 = recoveryManager.evaluate(session, youtubeMap, isRunning = true, driver = null, eventTimeMs = 1000L)
        val snap1 = eval1.updatedSnapshot ?: session
        assertFalse("Single scan exit should not alarm immediately", isAlarmTriggered(snap1, eval1, youtubeMap, nowMs = 1000L))

        // Scan 2 at +1500ms: confirmed exit to external application
        val eval2 = recoveryManager.evaluate(snap1, youtubeMap.copy(timestampMs = 2500L), isRunning = true, driver = null, eventTimeMs = 2500L)
        assertEquals(GameRecoveryState.GAME_MISSING, eval2.recoveryState)
        val snap2 = eval2.updatedSnapshot ?: snap1
        assertTrue("Exit to another app should alarm after confirmation", isAlarmTriggered(snap2, eval2, youtubeMap, nowMs = 2500L))
    }

    // 8. BetManager foreground: no false alarm.
    @Test
    fun betManagerForeground_noFalseAlarm() = runBlocking {
        val session = sampleActiveSession()
        val betManagerMap = sampleMap(
            packageName = "com.example.betmanager",
            platformHost = null,
            gameWindowFound = false,
            timestampMs = 2500L
        )
        // Simulate missing scan count >= 2 to verify isOwnApp guard holds
        val missingSnap = session.copy(missingScanCount = 3, gameMissingSinceMs = 1000L)
        val eval = recoveryManager.evaluate(missingSnap, betManagerMap, isRunning = true, driver = null, eventTimeMs = 2500L)
        assertFalse("BetManager app in foreground must never trigger exit alarm", isAlarmTriggered(missingSnap, eval, betManagerMap, nowMs = 2500L))
    }

    // 9. System dialog or keyboard: no false alarm.
    @Test
    fun systemDialogOrKeyboard_noFalseAlarm() = runBlocking {
        val session = sampleActiveSession()
        val missingSnap = session.copy(missingScanCount = 3, gameMissingSinceMs = 1000L)

        // Android permission dialog
        assertTrue(AccessibilityController.isIgnoredSystemPackage("com.google.android.permissioncontroller", "com.example.betmanager"))
        assertTrue(AccessibilityController.isIgnoredSystemPackage("com.android.packageinstaller", "com.example.betmanager"))

        val permDialogMap = sampleMap(
            packageName = "com.google.android.permissioncontroller",
            platformHost = null,
            gameWindowFound = false,
            timestampMs = 2500L
        )
        val evalPerm = recoveryManager.evaluate(missingSnap, permDialogMap, isRunning = true, driver = null, eventTimeMs = 2500L)
        assertFalse("System permission dialog must not trigger exit alarm", isAlarmTriggered(missingSnap, evalPerm, permDialogMap, nowMs = 2500L))

        // Keyboard IME window open
        val imeMap = sampleMap(
            packageName = "com.android.chrome",
            gameWindowFound = false,
            hasImeWindow = true,
            timestampMs = 2500L
        )
        val evalIme = recoveryManager.evaluate(missingSnap, imeMap, isRunning = true, driver = null, eventTimeMs = 2500L)
        assertFalse("Open keyboard must not trigger exit alarm", isAlarmTriggered(missingSnap, evalIme, imeMap, nowMs = 2500L))
    }

    // 10. Returning to the selected game: alarm stops.
    @Test
    fun returningToSelectedGame_alarmStops() = runBlocking {
        // Start in GAME_MISSING with alarm active
        val awaySession = sampleActiveSession().copy(
            recoveryState = GameRecoveryState.GAME_MISSING,
            missingScanCount = 5,
            gameMissingSinceMs = 1000L
        )
        val returnedMap = sampleMap(
            packageName = "com.android.chrome",
            platformHost = "sportybet.com",
            gameWindowFound = true,
            fullUrl = "https://www.sportybet.com/ke/games/aviator",
            timestampMs = 5000L
        )
        val eval = recoveryManager.evaluate(awaySession, returnedMap, isRunning = true, driver = null, eventTimeMs = 5000L)
        assertEquals(GameRecoveryState.SESSION_ACTIVE, eval.recoveryState)
        assertEquals(0, eval.updatedSnapshot?.missingScanCount)
        assertEquals(0L, eval.updatedSnapshot?.gameMissingSinceMs)
        // Alarm must stop immediately
        assertFalse(isAlarmTriggered(eval.updatedSnapshot ?: awaySession, eval, returnedMap, nowMs = 5000L))
    }
}
