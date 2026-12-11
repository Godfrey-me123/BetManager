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
import com.example.data.model.CrashColorCategory
import com.example.data.model.CustomPatternStrategy
import com.example.data.model.GameRecoveryState
import com.example.data.model.StrategyConfig
import com.example.data.model.StrategyGroup
import com.example.data.model.StrategyMode
import com.example.service.AccessibilityController
import com.example.service.AutoTouchDriver
import com.example.service.DriverPlatform
import com.example.service.GamePhase
import com.example.service.PlatformScreenType
import com.example.service.RectBounds
import com.example.service.ScanScheduler
import com.example.service.ScannedNode
import com.example.service.ScreenMap
import com.example.service.SwitchState
import com.example.service.UiTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GameSessionRecoveryTest {

    private class FakeRecoveryPlatform(
        var clockMs: () -> Long
    ) : DriverPlatform {
        override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
        override val preferRealTouchGesture: Boolean = false

        var currentScreen: ScreenMap? = null
        var screenMapProvider: (() -> ScreenMap)? = null
        var focusedTarget: UiTarget? = null
        var currentStakeText: String? = null
        var confirmOnPoll: Boolean = true
        var urlLaunchEnabled: Boolean = true
        var visibleTargetsOverride: List<UiTarget>? = null

        val setTextHistory = mutableListOf<String>()
        val openedUrls = mutableListOf<Pair<String, String>>()
        val clickedNodes = mutableListOf<String>()
        val gestureTaps = mutableListOf<Pair<Float, Float>>()

        var onOpenUrlHook: ((String, String) -> Unit)? = null
        var onNodeClickHook: ((String) -> Unit)? = null

        override fun currentTimeMs(): Long = clockMs()

        private fun resolveCurrentScreen(): ScreenMap =
            screenMapProvider?.invoke()
                ?: currentScreen?.copy(timestampMs = currentTimeMs())
                ?: ScreenMap(
                    timestampMs = currentTimeMs(),
                    packageName = "com.android.chrome",
                    phase = GamePhase.BETTING_OPEN
                )

        override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)

        override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
            val base = resolveCurrentScreen()
            val syncedStakeField = base.stakeField?.let { field ->
                currentStakeText?.let { field.copy(text = it) } ?: field
            }
            return base.copy(
                stakeField = syncedStakeField,
                cancelButton = if (confirmOnPoll && base.gameWindowFound && base.cancelButton == null) {
                    UiTarget("cancel", RectBounds(520, 1100, 980, 1240), text = "Cancel", isEnabled = true, isClickable = true)
                } else {
                    base.cancelButton
                }
            )
        }

        override fun findNode(query: String, editableOnly: Boolean): UiTarget? =
            resolveCurrentScreen().stakeField?.let { field ->
                currentStakeText?.let { field.copy(text = it) } ?: field
            }

        override fun findFocusedInput(): UiTarget? = focusedTarget

        override fun hasImeWindow(): Boolean = false

        override fun performNodeClick(nodeId: String): Boolean {
            clickedNodes += nodeId
            onNodeClickHook?.invoke(nodeId)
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

        override fun openUrlInPackage(url: String, packageName: String): Boolean {
            if (!urlLaunchEnabled) return false
            openedUrls += url to packageName
            onOpenUrlHook?.invoke(url, packageName)
            return true
        }

        override fun findVisibleClickableTargets(): List<UiTarget> =
            visibleTargetsOverride ?: resolveCurrentScreen().clickableTargets
    }

    private fun gameSnapshot(
        nowMs: Long,
        ribbon: List<Double> = listOf(2.40, 3.10),
        phase: GamePhase = GamePhase.BETTING_OPEN,
        hasCancel: Boolean = false,
        balance: Double? = 5000.0,
        winBanner: Double? = null,
        cashedOutMult: Double? = null,
        fullUrl: String = "https://www.betpawa.co.tz/aviator",
        gameName: String = "Aviator",
        gameId: String = "aviator",
        stakeText: String = "1.00"
    ): ScreenMap {
        val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = stakeText, isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet $stakeText TZS", isClickable = true)
        return ScreenMap(
            timestampMs = nowMs,
            packageName = "com.android.chrome",
            gameName = gameName,
            siteUrl = "BetPawa",
            balance = balance,
            currency = "TZS",
            phase = phase,
            ribbonMultipliers = ribbon,
            stakeField = stakeTarget,
            betButton = if (hasCancel || phase != GamePhase.BETTING_OPEN) null else betTarget,
            cancelButton = if (hasCancel) UiTarget("cancel", RectBounds(520, 1100, 980, 1240), text = "Cancel", isClickable = true) else null,
            autoCashOutState = SwitchState.ON,
            autoCashOutTarget = 2.0,
            winBannerAmount = winBanner,
            cashedOutMultiplier = cashedOutMult,
            fullUrl = fullUrl,
            platformHost = "betpawa.co.tz",
            platformScreenType = PlatformScreenType.GAME_ACTIVE,
            detectedGameId = gameId
        )
    }

    private suspend fun emitScreen(
        engine: AutomationEngine,
        platform: FakeRecoveryPlatform,
        map: ScreenMap
    ) {
        val stamped = map.copy(timestampMs = platform.clockMs())
        platform.currentScreen = stamped
        engine.processScreenMap(stamped, allowAutoBet = true)
    }

    private suspend fun waitUntilEngineStarted(
        engine: AutomationEngine,
        scheduler: ScanScheduler,
        expectedStake: Double,
        runCurrentBlock: () -> Unit
    ) {
        val deadline = System.currentTimeMillis() + 5000L
        while ((scheduler.totalScansExecuted < 1 ||
                engine.state.value.recoveryState != GameRecoveryState.SESSION_ACTIVE ||
                kotlin.math.abs(engine.state.value.currentStake - expectedStake) > 0.01) &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10L)
            runCurrentBlock()
        }
        assertTrue("Engine START_S1 did not complete in time", scheduler.totalScansExecuted >= 1)
    }

    // ------------------------------------------------------------------
    // Test 1 — Accidental game exit (pauses passively, never opens URLs/cards, resumes on manual return)
    // ------------------------------------------------------------------
    @Test
    fun `test 1 accidental game exit to platform homepage pauses passively and resumes when user returns`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(StrategyConfig(baseStake = 5.0, bettingMode = BettingMode.USE_STRATEGY_RULES, scanHeartbeatMs = 60_000L).normalized())

            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.currentScreen = gameSnapshot(testScheduler.currentTime)

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 5.0) { runCurrent() }

            // Active game observed and saved
            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime))
            runCurrent()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)
            assertEquals("https://www.betpawa.co.tz/aviator", engine.currentSessionSnapshot()?.fullGameUrl)

            // User exits game back to BetPawa homepage -> GAME_MISSING passively, ZERO URL launches or clicks
            val homepage = ScreenMap(
                timestampMs = testScheduler.currentTime + 1000L,
                packageName = "com.android.chrome",
                gameName = "Aviator",
                siteUrl = "BetPawa",
                phase = GamePhase.UNKNOWN,
                fullUrl = "https://www.betpawa.co.tz/",
                platformHost = "betpawa.co.tz",
                platformScreenType = PlatformScreenType.PLATFORM_HOME,
                visibleTexts = listOf("BetPawa", "Home", "Sports", "Casino", "Aviator"),
                clickableTargets = listOf(
                    UiTarget("tile_aviator_2", RectBounds(300, 400, 500, 550), text = "Aviator 2", isClickable = true),
                    UiTarget("tile_aviator", RectBounds(40, 400, 260, 550), text = "Aviator", isClickable = true)
                )
            )
            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, homepage)
            runCurrent()
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)
            assertEquals("Left game screen - Aviator", engine.state.value.statusLine)
            assertTrue(platform.openedUrls.isEmpty())
            assertTrue(platform.clickedNodes.isEmpty())

            // Even after time passes on homepage, never launches URLs or taps game cards
            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, homepage)
            runCurrent()
            assertTrue(platform.openedUrls.isEmpty())
            assertTrue(platform.clickedNodes.isEmpty())
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)
            assertEquals("https://www.betpawa.co.tz/aviator", repo.getGameSessionSnapshot()?.fullGameUrl)

            // User returns manually to Aviator -> SESSION_ACTIVE and auto-bet unblocks
            testScheduler.advanceTimeBy(2000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime))
            runCurrent()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)
            assertEquals("Session resumed", engine.state.value.statusLine)
            assertTrue(platform.openedUrls.isEmpty())
            assertTrue(platform.clickedNodes.isEmpty())

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // Test 2 — Navigation within platform (pauses passively on GAME_MISSING, zero clicks)
    // ------------------------------------------------------------------
    @Test
    fun `test 2 navigation within platform pauses passively on GAME_MISSING without clicking navigation tabs`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(StrategyConfig(scanHeartbeatMs = 60_000L).normalized())
            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.urlLaunchEnabled = false
            platform.currentScreen = gameSnapshot(testScheduler.currentTime, fullUrl = "https://www.betpawa.co.tz/aviator")

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 20.0) { runCurrent() }

            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime))
            runCurrent()

            // Brief loading animation returns cleanly to game -> must NOT click anything
            testScheduler.advanceTimeBy(1000L)
            emitScreen(
                engine,
                platform,
                ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    siteUrl = "BetPawa",
                    fullUrl = "https://www.betpawa.co.tz/aviator",
                    platformHost = "betpawa.co.tz",
                    platformScreenType = PlatformScreenType.LOADING_OR_ERROR,
                    visibleTexts = listOf("Loading...")
                )
            )
            runCurrent()
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)
            assertTrue(platform.clickedNodes.isEmpty())

            // Returns to game within grace period -> cleanly back to SESSION_ACTIVE
            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime))
            runCurrent()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)
            assertTrue(platform.clickedNodes.isEmpty())

            // Navigate to Promotions section within BetPawa -> remains passively in GAME_MISSING with zero clicks/URL launches
            val promoPage = ScreenMap(
                timestampMs = testScheduler.currentTime + 1000L,
                packageName = "com.android.chrome",
                siteUrl = "BetPawa",
                fullUrl = "https://www.betpawa.co.tz/promotions",
                platformHost = "betpawa.co.tz",
                platformScreenType = PlatformScreenType.OTHER_PLATFORM_PAGE,
                visibleTexts = listOf("BetPawa", "Promotions", "Casino"),
                clickableTargets = listOf(
                    UiTarget("tab_casino", RectBounds(40, 1600, 260, 1720), text = "Casino", isClickable = true)
                )
            )
            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, promoPage)
            runCurrent()
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)
            assertTrue(platform.clickedNodes.isEmpty())

            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, promoPage)
            runCurrent()
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)
            assertTrue("Must never click tab_casino or open URLs", platform.clickedNodes.isEmpty() && platform.openedUrls.isEmpty())

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // Test 3 — Accidental logout (waits for user auth, preserves saved game session)
    // ------------------------------------------------------------------
    @Test
    fun `test 3 accidental logout waits for user login preserves session and resumes after login`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(StrategyConfig(baseStake = 5.0, afterLoss = AfterLossMode.DOUBLE, cashOutTarget = 2.0).normalized())

            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.currentScreen = gameSnapshot(testScheduler.currentTime)

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 5.0) { runCurrent() }

            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime))
            runCurrent()

            // Return to login screen
            val loginScreen = ScreenMap(
                timestampMs = testScheduler.currentTime + 1000L,
                packageName = "com.android.chrome",
                siteUrl = "BetPawa",
                fullUrl = "https://www.betpawa.co.tz/login",
                platformHost = "betpawa.co.tz",
                platformScreenType = PlatformScreenType.LOGIN_SCREEN,
                visibleTexts = listOf("BetPawa", "Log in", "Phone number", "Password"),
                clickableTargets = listOf(
                    UiTarget("btn_login", RectBounds(100, 900, 980, 1020), text = "Log in", isClickable = true)
                )
            )
            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, loginScreen)
            runCurrent()

            // Multiple scans across 30s on login screen -> must wait for user login and never click/open URL
            repeat(5) {
                testScheduler.advanceTimeBy(6000L)
                emitScreen(engine, platform, loginScreen)
                runCurrent()
            }
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)
            assertEquals("Waiting for login", engine.state.value.statusLine)
            assertTrue("Must never click login or navigate while waiting for auth", platform.clickedNodes.isEmpty())
            assertTrue("Must never launch URLs during login", platform.openedUrls.isEmpty())

            // Original game session remains persisted in repository
            val savedSnap = repo.getGameSessionSnapshot()
            assertNotNull(savedSnap)
            assertEquals("Aviator", savedSnap?.gameTitle)
            assertEquals("https://www.betpawa.co.tz/aviator", savedSnap?.fullGameUrl)
            assertEquals(0, savedSnap?.recoveryAttemptCount)

            // User finishes logging in -> lands on platform homepage -> waits passively with ZERO auto-launches until user opens game
            testScheduler.advanceTimeBy(2000L)
            emitScreen(
                engine,
                platform,
                ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    siteUrl = "BetPawa",
                    fullUrl = "https://www.betpawa.co.tz/",
                    platformHost = "betpawa.co.tz",
                    platformScreenType = PlatformScreenType.PLATFORM_HOME,
                    visibleTexts = listOf("BetPawa", "Home", "Aviator"),
                    clickableTargets = listOf(UiTarget("tile_aviator", RectBounds(40, 400, 260, 550), text = "Aviator", isClickable = true))
                )
            )
            runCurrent()
            assertTrue(platform.openedUrls.isEmpty())
            assertTrue(platform.clickedNodes.isEmpty())
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)

            // User manually returns to Aviator -> SESSION_ACTIVE resumes cleanly
            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime))
            runCurrent()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // Test 4 — Martingale preservation (TZS 5 -> 2 losses -> TZS 20 -> exit -> recover -> next bet TZS 20)
    // ------------------------------------------------------------------
    @Test
    fun `test 4 martingale stage TZS 5 to 20 is preserved across game exit and recovery`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 5.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )
            repo.saveCustomStrategy(
                CustomPatternStrategy(
                    name = "Single Blue",
                    isEnabled = true,
                    strategyGroup = StrategyGroup.COLOR_SEQUENCE,
                    strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
                    colorMatchDirection = ColorMatchDirection.HORIZONTAL,
                    colorSequenceCsv = CrashColorCategory.Blue.name
                )
            )

            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.focusedTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "1.00", isEditable = true, isClickable = true)
            platform.currentStakeText = "1.00"
            platform.currentScreen = gameSnapshot(testScheduler.currentTime, stakeText = "1.00")

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 5.0) { runCurrent() }

            // Baseline high crashes
            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(3.40, 4.10), stakeText = "1.00"))
            runCurrent()

            // Signal 1: 1.40x -> Bet TZS 5.00
            testScheduler.advanceTimeBy(3000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.40, 3.40, 4.10), stakeText = "1.00"))
            runCurrent()
            assertEquals(listOf("5.00"), platform.setTextHistory)

            // Loss #1: 1.20x -> next stake TZS 10.00 (and Blue triggers Bet 2 at 10.00)
            testScheduler.advanceTimeBy(3000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.20, 1.40, 3.40), stakeText = "5.00"))
            runCurrent()
            assertEquals(listOf("5.00", "10.00"), platform.setTextHistory)
            assertEquals(1, engine.state.value.consecutiveLosses)

            // Loss #2 settles while phase is CRASHED (no betButton on screen -> next stake becomes 20.00 and pre-edited before exit, zero extra bet taps)
            testScheduler.advanceTimeBy(3000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.35, 1.20, 1.40), phase = GamePhase.CRASHED, stakeText = "10.00"))
            runCurrent()
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(2, engine.state.value.consecutiveLosses)
            assertEquals(2, platform.clickedNodes.count { it == "bet_btn" })
            assertEquals("20.00", platform.currentStakeText)

            // User accidentally exits to homepage BEFORE next round opens
            val homepage = ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                siteUrl = "BetPawa",
                fullUrl = "https://www.betpawa.co.tz/",
                platformHost = "betpawa.co.tz",
                platformScreenType = PlatformScreenType.PLATFORM_HOME,
                visibleTexts = listOf("BetPawa", "Home", "Aviator")
            )
            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, homepage)
            runCurrent()
            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, homepage)
            runCurrent()
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)
            assertTrue(platform.openedUrls.isEmpty())
            // Progression MUST remain untouched while left off game
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(2, engine.state.value.consecutiveLosses)

            // User returns manually on high crash 3.50x -> SESSION_ACTIVE and auto-bet unblocked (high crash 3.50x does not match Blue)
            testScheduler.advanceTimeBy(2000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(3.50, 1.35, 1.20), phase = GamePhase.BETTING_OPEN, stakeText = "20.00"))
            runCurrent()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)
            assertEquals("Session resumed", engine.state.value.statusLine)
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(2, engine.state.value.consecutiveLosses)
            assertEquals(2, platform.clickedNodes.count { it == "bet_btn" })

            // Next valid Blue signal 1.15x arrives -> MUST bet TZS 20.00 (never reset to TZS 5.00!)
            testScheduler.advanceTimeBy(3000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.15, 3.50, 1.35), phase = GamePhase.BETTING_OPEN, stakeText = "10.00"))
            runCurrent()
            assertEquals(3, platform.clickedNodes.count { it == "bet_btn" })
            assertEquals("20.00", platform.currentStakeText)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // Test 5 — No false losses (exit between rounds -> loss counter unchanged)
    // ------------------------------------------------------------------
    @Test
    fun `test 5 exit between rounds and reopen never increments consecutive losses`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(StrategyConfig(baseStake = 5.0, afterLoss = AfterLossMode.DOUBLE, bettingMode = BettingMode.USE_STRATEGY_RULES).normalized())

            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.currentScreen = gameSnapshot(testScheduler.currentTime)
            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 5.0) { runCurrent() }

            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(2.50, 1.80)))
            runCurrent()
            assertEquals(0, engine.state.value.consecutiveLosses)

            // Exit between rounds (no active bet)
            val lobby = ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                siteUrl = "BetPawa",
                fullUrl = "https://www.betpawa.co.tz/casino",
                platformHost = "betpawa.co.tz",
                platformScreenType = PlatformScreenType.GAME_LOBBY,
                visibleTexts = listOf("Casino", "Aviator", "JetX")
            )
            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, lobby)
            runCurrent()
            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, lobby)
            runCurrent()

            // Reopen after several low crashes happened passively while away
            testScheduler.advanceTimeBy(2000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.10, 1.25, 2.50, 1.80)))
            runCurrent()

            assertEquals(0, engine.state.value.consecutiveLosses)
            assertEquals(5.0, engine.state.value.currentStake, 0.01)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // Test 6 — No duplicate betting when interrupted while a bet is pending
    // ------------------------------------------------------------------
    @Test
    fun `test 6 interrupt while bet is pending reconciles existing bet without placing duplicate bet`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 10.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )

            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.focusedTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "1.00", isEditable = true, isClickable = true)
            platform.currentStakeText = "1.00"
            platform.currentScreen = gameSnapshot(testScheduler.currentTime, stakeText = "1.00")

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 10.0) { runCurrent() }

            // Place ONE bet in round
            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(2.20, 3.00), stakeText = "1.00"))
            runCurrent()
            assertEquals(listOf("10.00"), platform.setTextHistory)
            assertTrue(engine.hasActiveBetLock())

            // Interrupt off-screen for > 13s while bet is still pending (must NOT drop or settle blindly!)
            val home = ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                siteUrl = "BetPawa",
                fullUrl = "https://www.betpawa.co.tz/",
                platformHost = "betpawa.co.tz",
                platformScreenType = PlatformScreenType.PLATFORM_HOME,
                visibleTexts = listOf("BetPawa", "Home", "Aviator")
            )
            testScheduler.advanceTimeBy(5000L)
            emitScreen(engine, platform, home)
            runCurrent()
            testScheduler.advanceTimeBy(9000L)
            emitScreen(engine, platform, home)
            runCurrent()
            assertTrue("Active pending bet lock must survive off-screen recovery", engine.hasActiveBetLock())
            assertEquals(1, platform.setTextHistory.size)

            // Reopen while round is STILL active (Cancel visible) -> reconciles existing pending bet, NO 2nd bet!
            testScheduler.advanceTimeBy(2000L)
            emitScreen(
                engine,
                platform,
                gameSnapshot(
                    testScheduler.currentTime,
                    ribbon = listOf(2.20, 3.00),
                    phase = GamePhase.IN_FLIGHT,
                    hasCancel = true,
                    stakeText = "10.00"
                )
            )
            runCurrent()
            assertTrue(engine.hasActiveBetLock())
            assertEquals(1, platform.setTextHistory.size)

            // Same round settles with a win (2.80x) on CRASHED -> settles ONCE, no duplicate settlement or bet
            testScheduler.advanceTimeBy(3000L)
            emitScreen(
                engine,
                platform,
                gameSnapshot(
                    testScheduler.currentTime,
                    ribbon = listOf(2.80, 2.20, 3.00),
                    phase = GamePhase.CRASHED,
                    hasCancel = false,
                    winBanner = 20.0,
                    cashedOutMult = 2.0,
                    stakeText = "10.00"
                )
            )
            runCurrent()
            assertEquals(10.0, repo.getTodayProfit(), 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)
            val settledRounds = repo.getRecentRounds().filter { it.won != null }
            assertEquals(1, settledRounds.size)
            assertEquals(1, platform.setTextHistory.size)

            // Also verify Case B: round finishes WHILE off-screen, then user reopens into BETTING_OPEN with win banner -> settles ONCE and never bets on recovery scan
            platform.currentStakeText = null
            testScheduler.advanceTimeBy(3000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(2.80, 2.20, 3.00), phase = GamePhase.BETTING_OPEN, stakeText = "1.00"))
            runCurrent()
            assertEquals(listOf("10.00", "10.00"), platform.setTextHistory)
            assertTrue(engine.hasActiveBetLock())

            testScheduler.advanceTimeBy(2000L)
            emitScreen(engine, platform, home)
            runCurrent()
            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, home)
            runCurrent()
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)
            assertTrue(platform.openedUrls.isEmpty())

            // Re-enter into CRASHED win-banner scan -> settles Case B ONCE without any duplicate settlement
            testScheduler.advanceTimeBy(2000L)
            emitScreen(
                engine,
                platform,
                gameSnapshot(
                    testScheduler.currentTime,
                    ribbon = listOf(3.40, 2.80, 2.20),
                    phase = GamePhase.CRASHED,
                    hasCancel = false,
                    winBanner = 20.0,
                    cashedOutMult = 2.0,
                    stakeText = "10.00"
                )
            )
            runCurrent()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)
            assertEquals(20.0, repo.getTodayProfit(), 0.01)
            assertEquals(2, repo.getRecentRounds().count { it.won != null })
            assertEquals(2, platform.setTextHistory.size)

            // Returning into BETTING_OPEN after resume allows subsequent rounds normally
            testScheduler.advanceTimeBy(2000L)
            emitScreen(
                engine,
                platform,
                gameSnapshot(
                    testScheduler.currentTime,
                    ribbon = listOf(3.40, 2.80, 2.20),
                    phase = GamePhase.BETTING_OPEN,
                    hasCancel = false,
                    stakeText = "10.00"
                )
            )
            runCurrent()
            assertTrue("Returning to BETTING_OPEN must allow next bet cleanly", engine.hasActiveBetLock())
            assertEquals(3, platform.clickedNodes.count { it == "bet_btn" })

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // Test 7 — Other applications & leaving platform (must NOT activate recovery)
    // ------------------------------------------------------------------
    @Test
    fun `test 7 switching to another app or leaving betting platform never activates recovery`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.currentScreen = gameSnapshot(testScheduler.currentTime)

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 20.0) { runCurrent() }

            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime))
            runCurrent()

            // Switch to WhatsApp
            val whatsapp = ScreenMap(
                timestampMs = testScheduler.currentTime + 2000L,
                packageName = "com.whatsapp",
                siteUrl = "",
                phase = GamePhase.UNKNOWN,
                platformScreenType = PlatformScreenType.UNKNOWN,
                visibleTexts = listOf("Chats", "WhatsApp")
            )
            repeat(3) {
                testScheduler.advanceTimeBy(3000L)
                emitScreen(engine, platform, whatsapp)
                runCurrent()
            }
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)
            assertTrue(platform.openedUrls.isEmpty())
            assertTrue(platform.clickedNodes.isEmpty())

            // Navigate Chrome to a completely different website (google.com) -> left platform entirely
            val googlePage = ScreenMap(
                timestampMs = testScheduler.currentTime + 3000L,
                packageName = "com.android.chrome",
                siteUrl = "google.com",
                fullUrl = "https://www.google.com/search?q=weather",
                platformHost = "google.com",
                platformScreenType = PlatformScreenType.UNKNOWN,
                visibleTexts = listOf("Google Search", "Weather")
            )
            repeat(3) {
                testScheduler.advanceTimeBy(3000L)
                emitScreen(engine, platform, googlePage)
                runCurrent()
            }
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)
            assertTrue(platform.openedUrls.isEmpty())
            assertTrue(platform.clickedNodes.isEmpty())

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // Test 8 — Normal operation & intentional stop protection
    // ------------------------------------------------------------------
    @Test
    fun `test 8 normal game operation and intentional stop never trigger unwanted recovery`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.currentScreen = gameSnapshot(testScheduler.currentTime)

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 20.0) { runCurrent() }

            // Multiple normal game rounds (BETTING_OPEN -> IN_FLIGHT -> BETTING_OPEN)
            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.80, 2.40), phase = GamePhase.BETTING_OPEN))
            runCurrent()
            testScheduler.advanceTimeBy(2000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.80, 2.40), phase = GamePhase.IN_FLIGHT))
            runCurrent()
            testScheduler.advanceTimeBy(2000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(3.10, 1.80, 2.40), phase = GamePhase.BETTING_OPEN))
            runCurrent()

            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)
            assertTrue(platform.openedUrls.isEmpty())
            assertTrue(platform.clickedNodes.isEmpty())

            // Intentional stop by user -> homepage afterwards must NOT trigger recovery
            engine.stop("paused by user")
            runCurrent()
            testScheduler.advanceTimeBy(5000L)
            emitScreen(
                engine,
                platform,
                ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    siteUrl = "BetPawa",
                    fullUrl = "https://www.betpawa.co.tz/",
                    platformHost = "betpawa.co.tz",
                    platformScreenType = PlatformScreenType.PLATFORM_HOME,
                    visibleTexts = listOf("BetPawa", "Home", "Aviator")
                )
            )
            runCurrent()
            assertEquals(GameRecoveryState.IDLE, engine.state.value.recoveryState)
            assertTrue(platform.openedUrls.isEmpty())
            assertTrue(platform.clickedNodes.isEmpty())
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // Test 9 — Existing signal-based & continuous recovery systems preserved
    // ------------------------------------------------------------------
    @Test
    fun `test 9 existing signal-based recovery is neither reset nor replaced after game recovery`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 10.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )
            // Signal-based strategy: 2 consecutive Blues (< 2.00x) required before next bet
            repo.saveCustomStrategy(
                CustomPatternStrategy(
                    name = "Two Blues Signal",
                    isEnabled = true,
                    strategyGroup = StrategyGroup.COLOR_SEQUENCE,
                    strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
                    colorMatchDirection = ColorMatchDirection.HORIZONTAL,
                    colorSequenceCsv = "${CrashColorCategory.Blue.name},${CrashColorCategory.Blue.name}"
                )
            )

            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.focusedTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "1.00", isEditable = true, isClickable = true)
            platform.currentStakeText = "1.00"
            platform.currentScreen = gameSnapshot(testScheduler.currentTime, stakeText = "1.00")

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 10.0) { runCurrent() }

            // Baseline high crash -> 1st Blue -> 2nd Blue triggers Bet #1 at 10.00
            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(4.20, 3.10), stakeText = "1.00"))
            runCurrent()
            testScheduler.advanceTimeBy(2000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.50, 4.20, 3.10), stakeText = platform.currentStakeText ?: "1.00"))
            runCurrent()
            testScheduler.advanceTimeBy(2000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.60, 1.50, 4.20), stakeText = platform.currentStakeText ?: "1.00"))
            runCurrent()
            assertEquals(1, platform.clickedNodes.count { it == "bet_btn" })
            assertEquals(listOf("10.00"), platform.setTextHistory)

            // Loss #1 settles on CRASHED (sets next stake = 20.00, losses = 1, pre-edits stake to 20.00)
            testScheduler.advanceTimeBy(2000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.40, 1.60, 1.50), phase = GamePhase.CRASHED, stakeText = "10.00"))
            runCurrent()
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals("20.00", platform.currentStakeText)

            // High crash 3.50x resets pattern match count (requires a brand new 2-Blue signal!)
            testScheduler.advanceTimeBy(2000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(3.50, 1.40, 1.60), phase = GamePhase.BETTING_OPEN, stakeText = platform.currentStakeText ?: "20.00"))
            runCurrent()
            assertEquals(1, platform.clickedNodes.count { it == "bet_btn" })

            // Exit game -> recover game -> reopen on single Blue (1.30x): signal NOT met yet -> MUST wait for 2nd Blue!
            val home = ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                siteUrl = "BetPawa",
                fullUrl = "https://www.betpawa.co.tz/",
                platformHost = "betpawa.co.tz",
                platformScreenType = PlatformScreenType.PLATFORM_HOME,
                visibleTexts = listOf("BetPawa", "Home", "Aviator")
            )
            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, home)
            runCurrent()
            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, home)
            runCurrent()

            // Return back into game with high crash -> resumes SESSION_ACTIVE passively (no new Blue signal on 2.90x)
            testScheduler.advanceTimeBy(2000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(2.90, 3.50, 1.40), phase = GamePhase.BETTING_OPEN, stakeText = platform.currentStakeText ?: "20.00"))
            runCurrent()
            assertEquals("Session resumed", engine.state.value.statusLine)
            assertEquals(1, platform.clickedNodes.count { it == "bet_btn" })

            // 1st Blue (1.30x) -> still waiting for 2nd Blue
            testScheduler.advanceTimeBy(3000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.30, 2.90, 3.50), phase = GamePhase.BETTING_OPEN, stakeText = platform.currentStakeText ?: "20.00"))
            runCurrent()
            assertEquals(1, platform.clickedNodes.count { it == "bet_btn" })

            // 2nd Blue (1.45x) -> signal-based recovery triggers Bet #2 immediately at preserved & pre-edited stake 20.00!
            testScheduler.advanceTimeBy(3000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.45, 1.30, 2.90), phase = GamePhase.BETTING_OPEN, stakeText = platform.currentStakeText ?: "20.00"))
            runCurrent()
            assertEquals(2, platform.clickedNodes.count { it == "bet_btn" })
            assertEquals(listOf("10.00", "20.00"), platform.setTextHistory)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // Edge Cases: Wrong game rejection, passive GAME_MISSING without retries, and AccessibilityController URL/screen classification
    // ------------------------------------------------------------------
    @Test
    fun `edge cases wrong game rejected stays GAME_MISSING without retries and AccessibilityController extracts url and screen types`() = runTest {
        // 1) Verify AccessibilityController URL, host, and screen type classification
        val loginNodes = listOf(
            ScannedNode("n0", UiTarget("n0", RectBounds(0, 0, 1080, 120), text = "https://www.betpawa.co.tz/login", viewId = "url_bar")),
            ScannedNode("n1", UiTarget("n1", RectBounds(60, 300, 1020, 420), hintText = "Password", viewId = "password_input", isEditable = true)),
            ScannedNode("n2", UiTarget("n2", RectBounds(60, 460, 1020, 560), text = "Log in", isClickable = true))
        )
        val loginScan = AccessibilityController.scanNodes("com.android.chrome", loginNodes, nowMs = 1000L)
        assertEquals("https://www.betpawa.co.tz/login", loginScan.fullUrl)
        assertEquals("betpawa.co.tz", loginScan.platformHost)
        assertEquals(PlatformScreenType.LOGIN_SCREEN, loginScan.platformScreenType)
        assertFalse(loginScan.gameWindowFound)

        val externalNodes = listOf(
            ScannedNode("n0", UiTarget("n0", RectBounds(0, 0, 1080, 120), text = "https://www.google.com/search?q=news", viewId = "url_bar")),
            ScannedNode("n1", UiTarget("n1", RectBounds(60, 300, 1020, 420), text = "Google Search"))
        )
        val externalScan = AccessibilityController.scanNodes("com.android.chrome", externalNodes, nowMs = 2000L)
        assertEquals("google.com", externalScan.platformHost)

        // 2) Verify wrong-game rejection and passive GAME_MISSING (no retries or RECOVERY_FAILED escalation)
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.urlLaunchEnabled = false
            platform.currentScreen = gameSnapshot(testScheduler.currentTime)

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 20.0) { runCurrent() }

            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime))
            runCurrent()

            val editCountBeforeWrongGame = platform.setTextHistory.size
            // Wrong game (JetX) opened inside same platform -> MUST NOT pre-edit JetX, place bet, or tap nav
            val wrongGame = gameSnapshot(
                nowMs = testScheduler.currentTime,
                fullUrl = "https://www.betpawa.co.tz/jetx",
                gameName = "JetX",
                gameId = "jetx"
            )
            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, wrongGame)
            runCurrent()
            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, wrongGame)
            runCurrent()
            assertEquals(editCountBeforeWrongGame, platform.setTextHistory.size)
            assertTrue(platform.clickedNodes.none { it == "bet_btn" })
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)

            // Multiple scans on an unavailable page stay GAME_MISSING without escalating to RECOVERY_FAILED
            val unavailable = ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                siteUrl = "BetPawa",
                fullUrl = "https://www.betpawa.co.tz/unavailable",
                platformHost = "betpawa.co.tz",
                platformScreenType = PlatformScreenType.LOADING_OR_ERROR,
                visibleTexts = listOf("BetPawa", "Game unavailable", "503")
            )
            repeat(5) {
                testScheduler.advanceTimeBy(3000L)
                emitScreen(engine, platform, unavailable)
                runCurrent()
            }
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)
            assertEquals(0, engine.currentSessionSnapshot()?.recoveryAttemptCount)
            assertTrue(platform.openedUrls.isEmpty() && platform.clickedNodes.isEmpty())

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // Test 10 — Lobby classification pauses cleanly on GAME_MISSING with zero auto-reopen
    // ------------------------------------------------------------------
    @Test
    fun `test 10 lobby with soft loading classifies GAME_LOBBY and pauses passively without opening URLs or clicking tiles`() = runTest {
        val lobbyNodes = listOf(
            ScannedNode("url", UiTarget("url", RectBounds(0, 0, 1080, 120), text = "https://www.betpawa.co.tz/casino", viewId = "url_bar")),
            ScannedNode("spinner", UiTarget("spinner", RectBounds(400, 140, 680, 200), text = "Loading...", isVisible = true)),
            ScannedNode("tile_aviator", UiTarget("tile_aviator", RectBounds(60, 320, 420, 520), text = "Aviator", isClickable = true, isVisible = true))
        )
        val scannedLobby = AccessibilityController.scanNodes("com.android.chrome", lobbyNodes, nowMs = 1000L)
        assertEquals(PlatformScreenType.GAME_LOBBY, scannedLobby.platformScreenType)
        assertFalse(scannedLobby.gameWindowFound)

        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(StrategyConfig(baseStake = 10.0, scanHeartbeatMs = 60_000L).normalized())

            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.currentScreen = gameSnapshot(testScheduler.currentTime)
            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 10.0) { runCurrent() }

            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime))
            runCurrent()

            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, scannedLobby.copy(timestampMs = testScheduler.currentTime))
            runCurrent()
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)

            testScheduler.advanceTimeBy(1800L)
            emitScreen(engine, platform, scannedLobby.copy(timestampMs = testScheduler.currentTime))
            runCurrent()
            assertTrue(platform.openedUrls.isEmpty())
            assertTrue(platform.clickedNodes.isEmpty())
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // Test 11 — Temporary accessibility interruption resumes safely & waits for fresh signal
    // ------------------------------------------------------------------
    @Test
    fun `test 11 temporary accessibility interruption preserves stake recovery and waits for fresh signal on reconnect`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 10.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.BET_EVERY_ROUND,
                    scanHeartbeatMs = 60_000L
                ).normalized()
            )
            // Seed active recovery progression: 1 loss -> next stake 20.0
            repo.saveSessionProgression(20.0, 1, 10.0)

            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.focusedTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "1.00", isEditable = true, isClickable = true)
            platform.currentStakeText = "1.00"
            platform.currentScreen = gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.50, 2.20), phase = GamePhase.IN_FLIGHT, stakeText = "1.00")

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 20.0) { runCurrent() }

            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.50, 2.20), phase = GamePhase.IN_FLIGHT, stakeText = "1.00"))
            runCurrent()
            assertTrue(engine.state.value.isRunning)
            assertEquals(20.0, engine.state.value.currentStake, 0.01)

            // Accessibility service temporarily interrupted (onInterrupt) -> pauses without wiping progression
            engine.pauseForAccessibilityInterruption("accessibility interrupted", detached = false)
            runCurrent()
            assertFalse(engine.state.value.isRunning)
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(GameRecoveryState.RECOVERY_PENDING, engine.state.value.recoveryState)

            // Reconnects on BETTING_OPEN -> auto-resumes, syncs first without immediate bet even in BET_EVERY_ROUND!
            platform.currentScreen = gameSnapshot(testScheduler.currentTime, ribbon = listOf(1.50, 2.20), phase = GamePhase.BETTING_OPEN, stakeText = "1.00")
            val newScheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            engine.attachAccessibility(AutoTouchDriver(platform), newScheduler)
            runCurrent()
            waitUntilEngineStarted(engine, newScheduler, 20.0) { runCurrent() }

            assertTrue(platform.setTextHistory.isEmpty())
            assertTrue(engine.state.value.isRunning)
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            // Subsequent fresh round after reconnect sync now places bet at preserved stake 20.00!
            testScheduler.advanceTimeBy(3000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(2.40, 1.50, 2.20), phase = GamePhase.BETTING_OPEN, stakeText = "1.00"))
            runCurrent()
            assertEquals(listOf("20.00"), platform.setTextHistory)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // Test 12 — Game-specific pending bets remain isolated when another game appears
    // ------------------------------------------------------------------
    @Test
    fun `test 12 pending bet in Aviator is not falsely settled or corrupted by JetX screen events`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 10.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.BET_EVERY_ROUND,
                    scanHeartbeatMs = 60_000L
                ).normalized()
            )

            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.focusedTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "1.00", isEditable = true, isClickable = true)
            platform.currentStakeText = "1.00"
            platform.currentScreen = gameSnapshot(testScheduler.currentTime, stakeText = "1.00")

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 10.0) { runCurrent() }

            // Place a confirmed Aviator bet (10.00)
            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime, ribbon = listOf(2.10, 3.00), stakeText = "1.00"))
            runCurrent()
            assertEquals(listOf("10.00"), platform.setTextHistory)
            assertTrue(engine.hasActiveBetLock())

            // Wrong game (JetX) crashes low (1.10x) -> must NOT settle Aviator's active/pending bet!
            val jetxCrash = gameSnapshot(
                nowMs = testScheduler.currentTime + 2000L,
                ribbon = listOf(1.10, 2.50),
                phase = GamePhase.CRASHED,
                fullUrl = "https://www.betpawa.co.tz/jetx",
                gameName = "JetX",
                gameId = "jetx",
                stakeText = "10.00"
            )
            testScheduler.advanceTimeBy(2000L)
            emitScreen(engine, platform, jetxCrash)
            runCurrent()
            assertEquals(10.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)
            assertTrue(engine.hasActiveBetLock())

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    // ------------------------------------------------------------------
    // Test 13 — Never exit active game URL via Home click; protect & ring on launcher exit
    // ------------------------------------------------------------------
    @Test
    fun `test 13 exit protection never clicks home on active game url and launcher exit recovers with alarm`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(StrategyConfig(baseStake = 10.0, scanHeartbeatMs = 60_000L).normalized())
            repo.setGameExitAlarmEnabled(true)

            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime })
            platform.currentScreen = gameSnapshot(testScheduler.currentTime)
            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
            engine.attachExitAlarmContext(app)
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            waitUntilEngineStarted(engine, scheduler, 10.0) { runCurrent() }

            // Establish active session on Aviator URL
            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime))
            runCurrent()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)

            // 1) Transient popup on the SAME active game URL exposes "Home" and "Casino" links with URL-launch disabled:
            // Must wait cleanly and NEVER click "Home" / "Casino" or exit the active game URL!
            platform.urlLaunchEnabled = false
            val popupOnActiveUrl = ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                siteUrl = "BetPawa",
                fullUrl = "https://www.betpawa.co.tz/aviator",
                platformHost = "betpawa.co.tz",
                phase = GamePhase.UNKNOWN,
                platformScreenType = PlatformScreenType.GAME_ACTIVE,
                visibleTexts = listOf("Aviator", "Home", "Casino"),
                clickableTargets = listOf(
                    UiTarget("nav_home", RectBounds(20, 120, 180, 200), text = "Home", isClickable = true),
                    UiTarget("nav_casino", RectBounds(200, 120, 380, 200), text = "Casino", isClickable = true)
                )
            )
            repeat(3) {
                testScheduler.advanceTimeBy(2000L)
                emitScreen(engine, platform, popupOnActiveUrl)
                runCurrent()
            }
            assertTrue("Must NEVER click Home on active game URL: ${platform.clickedNodes}", platform.clickedNodes.none { it == "nav_home" || it == "nav_casino" })
            assertTrue(platform.openedUrls.isEmpty())

            // Return to game clears transient missing state
            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime))
            runCurrent()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)

            // 2) Accidental user exit to Android Launcher -> triggers exit alarm once without relaunching URL or clicking shortcuts
            platform.urlLaunchEnabled = true
            val launcherScreen = ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.google.android.apps.nexuslauncher",
                phase = GamePhase.UNKNOWN,
                platformScreenType = PlatformScreenType.UNKNOWN,
                visibleTexts = listOf("Phone", "Messages", "Chrome"),
                clickableTargets = listOf(
                    UiTarget("home_shortcut", RectBounds(100, 1200, 300, 1380), text = "Home", isClickable = true)
                )
            )
            testScheduler.advanceTimeBy(1000L)
            emitScreen(engine, platform, launcherScreen)
            runCurrent()
            assertTrue(
                "Accidental exit to Android launcher must trigger exit alarm",
                com.example.service.AlarmAudioController.activeAlarmTitle.value?.contains("Left game screen") == true
            )

            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, launcherScreen)
            runCurrent()
            assertTrue("Must NEVER open URLs or tap shortcuts to force user back", platform.openedUrls.isEmpty())
            assertTrue(platform.clickedNodes.none { it == "home_shortcut" })

            // Restoring back to game stops the exit alarm cleanly
            testScheduler.advanceTimeBy(1500L)
            emitScreen(engine, platform, gameSnapshot(testScheduler.currentTime))
            runCurrent()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)
            assertEquals(null, com.example.service.AlarmAudioController.activeAlarmTitle.value)

            engine.stopForExit()
            runCurrent()
        } finally {
            com.example.service.AlarmAudioController.stopAlarm(app)
            db.close()
        }
    }
}
