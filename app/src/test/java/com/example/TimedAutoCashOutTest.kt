package com.example

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.engine.AutomationEngine
import com.example.data.engine.BetHandAction
import com.example.data.engine.CashOutHandStage
import com.example.data.engine.FloatingHandState
import com.example.data.local.BetManagerDatabase
import com.example.data.local.BetManagerRepository
import com.example.data.model.AfterLossMode
import com.example.data.model.BettingMode
import com.example.data.model.GameRecoveryState
import com.example.data.model.StrategyConfig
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
import com.example.ui.BetManagerViewModel
import com.example.ui.screens.SimpleSettingsScreen
import com.example.ui.theme.BetManagerTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class TimedAutoCashOutTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class FakeTimedPlatform(
        var clockMs: () -> Long
    ) : DriverPlatform {
        override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
        override val preferRealTouchGesture: Boolean = false

        var currentScreen: ScreenMap? = null
        var screenMapProvider: (() -> ScreenMap)? = null
        var currentStakeText: String? = null
        var focusedTarget: UiTarget? = null
        var confirmOnBetPoll: Boolean = true

        val clickedNodes = mutableListOf<String>()
        val clickLog = mutableListOf<String>()
        val gestureTaps = mutableListOf<Pair<Float, Float>>()

        override fun currentTimeMs(): Long = clockMs()

        private fun resolveScreen(): ScreenMap =
            screenMapProvider?.invoke()
                ?: currentScreen?.copy(timestampMs = currentTimeMs())
                ?: ScreenMap(
                    timestampMs = currentTimeMs(),
                    packageName = "com.android.chrome",
                    phase = GamePhase.BETTING_OPEN
                )

        override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)

        override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
            val base = resolveScreen()
            val syncedStakeField = base.stakeField?.let { field ->
                currentStakeText?.let { field.copy(text = it) } ?: field
            }
            val shouldPromoteCancel = confirmOnBetPoll &&
                base.gameWindowFound &&
                base.phase == GamePhase.BETTING_OPEN &&
                base.cancelButton == null &&
                clickedNodes.any { it == "bet_btn" }
            return base.copy(
                stakeField = syncedStakeField,
                cancelButton = if (shouldPromoteCancel) {
                    UiTarget("cancel_btn", RectBounds(520, 1100, 980, 1240), text = "Cancel", isEnabled = true, isClickable = true)
                } else {
                    base.cancelButton
                }
            )
        }

        override fun findNode(query: String, editableOnly: Boolean): UiTarget? =
            resolveScreen().stakeField?.let { field ->
                currentStakeText?.let { field.copy(text = it) } ?: field
            }

        override fun findFocusedInput(): UiTarget? = focusedTarget

        override fun hasImeWindow(): Boolean = false

        override fun performNodeClick(nodeId: String): Boolean {
            clickedNodes += nodeId
            clickLog += "$nodeId@${clockMs()}"
            return true
        }

        override fun performSetText(nodeId: String, text: String): Boolean {
            currentStakeText = text
            focusedTarget = focusedTarget?.copy(text = text)
            return true
        }

        var externalWindowAtReturn: Boolean = true
        var detectedCashOutTargetOverride: com.example.service.DetectedCashOutTarget? = null

        override fun hasExternalWindowAt(bounds: RectBounds): Boolean = externalWindowAtReturn

        override fun detectCashOutTargetAt(handBounds: RectBounds): com.example.service.DetectedCashOutTarget? =
            detectedCashOutTargetOverride

        override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
            gestureTaps += x to y
            return true
        }

        override fun performGlobalBack(): Boolean = true
    }

    private fun bettingMap(
        ts: Long,
        ribbon: List<Double> = listOf(2.40, 3.10),
        balance: Double = 5000.0,
        stakeText: String = "10.00",
        autoState: SwitchState = SwitchState.OFF,
        autoTarget: Double? = null
    ): ScreenMap {
        val stakeTarget = UiTarget("stake_input", RectBounds(140, 1120, 380, 1200), text = stakeText, isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet $stakeText TZS", isEnabled = true, isClickable = true)
        return ScreenMap(
            timestampMs = ts,
            packageName = "com.android.chrome",
            gameName = "Aviator",
            siteUrl = "BetPawa",
            balance = balance,
            currency = "TZS",
            phase = GamePhase.BETTING_OPEN,
            ribbonMultipliers = ribbon,
            stakeField = stakeTarget,
            betButton = betTarget,
            autoCashOutState = autoState,
            autoCashOutTarget = autoTarget,
            fullUrl = "https://www.betpawa.co.tz/aviator",
            platformHost = "betpawa.co.tz",
            platformScreenType = PlatformScreenType.GAME_ACTIVE,
            detectedGameId = "aviator"
        )
    }

    private fun flightMap(
        ts: Long,
        liveMult: Double?,
        ribbon: List<Double> = listOf(2.40, 3.10),
        hasCashOutButton: Boolean = true,
        cashedOutMult: Double? = null,
        winBannerAmount: Double? = null,
        balance: Double = 4990.0,
        autoState: SwitchState = SwitchState.OFF,
        autoTarget: Double? = null,
        packageName: String = "com.android.chrome",
        gameName: String = "Aviator",
        gameId: String = "aviator"
    ): ScreenMap {
        val cashOutTarget = if (hasCashOutButton) {
            UiTarget(
                nodeId = "cashout_btn",
                bounds = RectBounds(520, 1100, 980, 1240),
                text = "Cash Out ${liveMult ?: 1.0}x",
                className = "android.widget.Button",
                isEnabled = true,
                isClickable = true,
                isVisible = true
            )
        } else {
            null
        }
        return ScreenMap(
            timestampMs = ts,
            packageName = packageName,
            gameName = gameName,
            siteUrl = "BetPawa",
            balance = balance,
            currency = "TZS",
            phase = GamePhase.IN_FLIGHT,
            liveMultiplier = liveMult,
            ribbonMultipliers = ribbon,
            cashOutButton = cashOutTarget,
            cashedOutMultiplier = cashedOutMult,
            winBannerAmount = winBannerAmount,
            autoCashOutState = autoState,
            autoCashOutTarget = autoTarget,
            fullUrl = "https://www.betpawa.co.tz/$gameId",
            platformHost = "betpawa.co.tz",
            platformScreenType = PlatformScreenType.GAME_ACTIVE,
            detectedGameId = gameId
        )
    }

    private fun crashedMap(
        ts: Long,
        crashMult: Double,
        priorRibbon: List<Double> = listOf(2.40, 3.10),
        balance: Double = 4990.0,
        cashedOutMult: Double? = null,
        winBannerAmount: Double? = null
    ): ScreenMap = ScreenMap(
        timestampMs = ts,
        packageName = "com.android.chrome",
        gameName = "Aviator",
        siteUrl = "BetPawa",
        balance = balance,
        currency = "TZS",
        phase = GamePhase.CRASHED,
        liveMultiplier = null,
        lastCrashMultiplier = crashMult,
        ribbonMultipliers = listOf(crashMult) + priorRibbon,
        cashedOutMultiplier = cashedOutMult,
        winBannerAmount = winBannerAmount,
        autoCashOutState = SwitchState.OFF,
        fullUrl = "https://www.betpawa.co.tz/aviator",
        platformHost = "betpawa.co.tz",
        platformScreenType = PlatformScreenType.GAME_ACTIVE,
        detectedGameId = "aviator"
    )

    private fun newDb(app: Application): BetManagerDatabase =
        Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()

    private suspend fun cleanupTest(engineScope: CoroutineScope, db: BetManagerDatabase? = null) {
        engineScope.coroutineContext[Job]?.cancelAndJoin()
        db?.close()
    }

    private fun pumpUntil(
        scheduler: TestCoroutineScheduler,
        advanceMsPerIteration: Long = 0L,
        timeoutMs: Long = 5000L,
        condition: () -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
            if (advanceMsPerIteration > 0L) {
                scheduler.advanceTimeBy(advanceMsPerIteration)
            }
            scheduler.runCurrent()
        }
        assertTrue("Condition was not satisfied within ${timeoutMs}ms", condition())
    }

    private suspend fun startEngineAndConfirmBet(
        app: Application,
        db: BetManagerDatabase,
        config: StrategyConfig,
        scheduler: TestCoroutineScheduler,
        engineScope: CoroutineScope,
        platform: FakeTimedPlatform
    ): Pair<BetManagerRepository, AutomationEngine> {
        app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val repo = BetManagerRepository(app, db.betManagerDao())
        repo.ensureInitialized()
        repo.saveConfig(config.normalized())

        val dispatcher = StandardTestDispatcher(scheduler)
        platform.currentScreen = bettingMap(scheduler.currentTime, ribbon = listOf(2.40, 3.10))

        val scanScheduler = ScanScheduler(
            platform = platform,
            scanDispatcher = dispatcher,
            timeProvider = { scheduler.currentTime }
        )
        val engine = AutomationEngine(
            repository = repo,
            scope = engineScope,
            elapsedRealtimeProvider = { scheduler.currentTime }
        )
        engine.attachAccessibility(AutoTouchDriver(platform), scanScheduler)
        engine.start()

        pumpUntil(scheduler, advanceMsPerIteration = 50L) {
            engine.state.value.statusLine.startsWith("Bet placed") &&
                engine.state.value.handState == FloatingHandState.LOCKED &&
                platform.clickedNodes.any { it == "bet_btn" }
        }
        scheduler.advanceUntilIdle()
        return repo to engine
    }

    // ------------------------------------------------------------------
    // Scenarios 1 & 2: Default 6s display/persistence, Room MIGRATION_6_7,
    // custom Compose Settings -> ViewModel -> Repository -> live Engine
    // ------------------------------------------------------------------

    @Test
    fun `test 1 default timed cashout displays as 6 seconds and migration 6 to 7 preserves rows safely`() {
        val cfg = StrategyConfig()
        assertFalse(cfg.timedAutoCashOutEnabled)
        assertEquals(6.0, cfg.timedAutoCashOutSeconds, 0.001)

        var lastSaved: StrategyConfig? = null
        composeRule.setContent {
            BetManagerTheme {
                SimpleSettingsScreen(
                    config = cfg,
                    onSaveConfig = { lastSaved = it }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("timed_cashout_toggle"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("timed_cashout_toggle").assertIsOff()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("timed_cashout_seconds_input"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("timed_cashout_seconds_input")
            .assertTextContains("Cashout Time (seconds)", substring = true)
            .assertTextContains("6")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("save_settings_button"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("save_settings_button").performClick()
        composeRule.waitForIdle()
        val saved = requireNotNull(lastSaved)
        assertFalse(saved.timedAutoCashOutEnabled)
        assertEquals(6.0, saved.timedAutoCashOutSeconds, 0.001)

        // Verify SQLite Room MIGRATION_6_7 on an authentic v6 table
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dbName = "migration_test_6_7.db"
        app.deleteDatabase(dbName)
        runBlocking {
            val seedDb = Room.databaseBuilder(app, BetManagerDatabase::class.java, dbName)
                .allowMainThreadQueries()
                .setQueryExecutor(Runnable::run)
                .setTransactionExecutor(Runnable::run)
                .build()
            seedDb.betManagerDao().upsertConfig(
                StrategyConfig(
                    id = 1,
                    baseStake = 50.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    cashOutTarget = 2.5,
                    targetMultiplier = 2.5,
                    isAutoCashOutEnabled = true,
                    gameAutoCashOutEnabled = true,
                    gameAutoCashOutTarget = 2.5,
                    continuousRecoveryPinkAbove10x = true,
                    timedAutoCashOutEnabled = true,
                    timedAutoCashOutSeconds = 12.0
                )
            )
            seedDb.close()
        }

        val rawDb = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(app)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(7) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                    override fun onDowngrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        ).writableDatabase
        rawDb.execSQL("ALTER TABLE strategy_configs DROP COLUMN timedAutoCashOutEnabled")
        rawDb.execSQL("ALTER TABLE strategy_configs DROP COLUMN timedAutoCashOutSeconds")
        rawDb.execSQL("PRAGMA user_version = 6")
        rawDb.close()

        val migratedRoom = Room.databaseBuilder(app, BetManagerDatabase::class.java, dbName)
            .addMigrations(BetManagerDatabase.MIGRATION_6_7, BetManagerDatabase.MIGRATION_7_8)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        val migratedConfig = runBlocking { requireNotNull(migratedRoom.betManagerDao().getConfig()) }
        assertEquals(50.0, migratedConfig.baseStake, 0.001)
        assertEquals(2.5, migratedConfig.gameAutoCashOutTarget, 0.001)
        assertTrue(migratedConfig.continuousRecoveryPinkAbove10x)
        assertFalse("Existing users must NOT get timed cashout silently enabled", migratedConfig.timedAutoCashOutEnabled)
        assertEquals(6.0, migratedConfig.timedAutoCashOutSeconds, 0.001)
        migratedRoom.close()
        app.deleteDatabase(dbName)
    }

    @Test
    fun `test 2 custom setting in UI persists through repository restart and updates live engine`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val vm = BetManagerViewModel(app)
        val baseline = runBlocking {
            vm.repository.ensureInitialized()
            val cfg = vm.repository.getConfig().copy(
                timedAutoCashOutEnabled = false,
                timedAutoCashOutSeconds = 6.0
            )
            vm.saveStrategyConfig(cfg)
            cfg
        }

        var uiSaved: StrategyConfig? = null
        composeRule.setContent {
            BetManagerTheme {
                SimpleSettingsScreen(
                    config = baseline,
                    onToggleTimedAutoCashOut = { vm.toggleTimedAutoCashOut(it) },
                    onTimedAutoCashOutSecondsChange = { vm.updateTimedAutoCashOutSeconds(it) },
                    onSaveConfig = { updated ->
                        uiSaved = updated
                        vm.saveStrategyConfig(updated)
                    }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("timed_cashout_toggle"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("timed_cashout_toggle").assertIsOff().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("timed_cashout_toggle").assertIsOn()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("timed_cashout_seconds_input"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("timed_cashout_seconds_input").performTextReplacement("9.5")
        composeRule.waitForIdle()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("save_settings_button"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("save_settings_button").performClick()
        composeRule.waitForIdle()

        val capturedUi = requireNotNull(uiSaved)
        assertTrue("capturedUi=$capturedUi", capturedUi.timedAutoCashOutEnabled)
        assertEquals(9.5, capturedUi.timedAutoCashOutSeconds, 0.001)

        // Wait until ViewModel persists to Room
        runBlocking {
            val deadline = System.currentTimeMillis() + 3000L
            while (System.currentTimeMillis() < deadline) {
                val cur = vm.repository.getConfig()
                if (cur.timedAutoCashOutEnabled && kotlin.math.abs(cur.timedAutoCashOutSeconds - 9.5) < 0.01) break
                Thread.sleep(15L)
            }
        }
        val persisted = runBlocking { vm.repository.getConfig() }
        assertTrue(persisted.timedAutoCashOutEnabled)
        assertEquals(9.5, persisted.timedAutoCashOutSeconds, 0.001)

        // Verify fresh repository + AutomationEngine instance (simulating app restart) restores custom config
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val restartedRepo = BetManagerRepository(app, BetManagerDatabase.getInstance(app).betManagerDao())
            val liveEngine = AutomationEngine(
                repository = restartedRepo,
                scope = engineScope,
                elapsedRealtimeProvider = { scheduler.currentTime }
            )
            pumpUntil(scheduler) {
                liveEngine.state.value.timedAutoCashOutEnabled &&
                    kotlin.math.abs(liveEngine.state.value.timedAutoCashOutSeconds - 9.5) < 0.01
            }

            // Updating live settings pushes directly to the running engine
            runBlocking {
                restartedRepo.saveConfig(persisted.copy(timedAutoCashOutSeconds = 4.0).normalized())
            }
            liveEngine.syncStakeWithConfig(resetProgression = false)
            pumpUntil(scheduler) {
                kotlin.math.abs(liveEngine.state.value.timedAutoCashOutSeconds - 4.0) < 0.01
            }
            assertEquals(4.0, liveEngine.state.value.timedAutoCashOutSeconds, 0.001)
        } finally {
            runBlocking {
                engineScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    // ------------------------------------------------------------------
    // Scenario 3: Disabled setting -> zero timed cashout requests
    // ------------------------------------------------------------------

    @Test
    fun `test 3 disabled timed cashout never clicks Cash Out even after long upward flight`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = false,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val (_, engine) = startEngineAndConfirmBet(app, db, config, testScheduler, engineScope, platform)
            assertTrue("Bet should be placed first", "bet_btn" in platform.clickedNodes)

            // Plane enters flight & climbs for 12s
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.00)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            advanceTimeBy(1_000L)
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.15)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            advanceTimeBy(10_000L)
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 3.80)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            assertFalse("cashout_btn must NEVER be clicked when disabled", "cashout_btn" in platform.clickedNodes)
            assertEquals(BetHandAction.BET, engine.state.value.handAction)
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    // ------------------------------------------------------------------
    // Scenarios 4 & 5: Exact timer start on first confirmed upward movement + 6s accuracy
    // ------------------------------------------------------------------

    @Test
    fun `test 4 timer waits for first upward movement and ignores betting countdown, 1_00x, and stale multiplier`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = true,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val (_, engine) = startEngineAndConfirmBet(app, db, config, testScheduler, engineScope, platform)
            assertEquals(1, platform.clickedNodes.count { it == "bet_btn" })

            // Advance 10 seconds during BETTING_OPEN countdown + stale previous display (2.40x)
            advanceTimeBy(10_000L)
            platform.currentScreen = bettingMap(testScheduler.currentTime).copy(
                cancelButton = UiTarget("cancel_btn", RectBounds(520, 1100, 980, 1240), text = "Cancel", isClickable = true),
                betButton = null,
                liveMultiplier = 2.40
            )
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()
            assertEquals(0, platform.clickedNodes.count { it == "cashout_btn" })

            // Plane enters IN_FLIGHT but still shows stale 2.40x from previous round -> must NOT start timer
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 2.40, ribbon = listOf(2.40, 3.10))
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()
            advanceTimeBy(7_000L)
            runCurrent()
            assertEquals("Stale 2.40x lingering on IN_FLIGHT must not start timer", 0, platform.clickedNodes.count { it == "cashout_btn" })

            // Plane at 1.00x (no upward movement yet) -> must NOT start timer
            val dbStatic = newDb(app)
            val scopeStatic = CoroutineScope(SupervisorJob() + dispatcher)
            try {
                val pStatic = FakeTimedPlatform { testScheduler.currentTime }
                val (_, eStatic) = startEngineAndConfirmBet(app, dbStatic, config, testScheduler, scopeStatic, pStatic)
                pStatic.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.00)
                eStatic.processScreenMap(pStatic.currentScreen!!, allowAutoBet = true)
                runCurrent()
                advanceTimeBy(8_000L)
                runCurrent()
                assertEquals("Static 1.00x must not start timer", 0, pStatic.clickedNodes.count { it == "cashout_btn" })
            } finally {
                cleanupTest(scopeStatic, dbStatic)
            }
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    @Test
    fun `test 5 exact upward start after static takeoff fires Cash Out at exactly 6s elapsed`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = true,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val (_, engine) = startEngineAndConfirmBet(app, db, config, testScheduler, engineScope, platform)

            // First IN_FLIGHT frame at 1.00x (timer NOT started)
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.00)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()
            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(0, platform.clickedNodes.count { it == "cashout_btn" })

            // First confirmed upward movement (1.03x) at T = T0
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.03)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            // At +5900ms: NOT yet 6s
            advanceTimeBy(5_900L)
            runCurrent()
            assertEquals("Must not fire before 6000ms", 0, platform.clickedNodes.count { it == "cashout_btn" })

            // At +6000ms: timer fires via existing BET HAND -> clickCashOutTarget
            platform.currentScreen = flightMap(testScheduler.currentTime + 100L, liveMult = 2.15)
            pumpUntil(testScheduler, advanceMsPerIteration = 100L) {
                platform.clickedNodes.any { it == "cashout_btn" }
            }
            assertEquals("Expected single TIMED_CASHOUT click at 6s", 1, platform.clickedNodes.count { it == "cashout_btn" })
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    // ------------------------------------------------------------------
    // Scenario 6: Early crash before 6s cancels timer & settles loss normally
    // ------------------------------------------------------------------

    @Test
    fun `test 6 early crash before 6s invalidates timer and settles Martingale loss without cashout`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                afterLoss = AfterLossMode.DOUBLE,
                cashOutTarget = 2.0,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = true,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val (_, engine) = startEngineAndConfirmBet(app, db, config, testScheduler, engineScope, platform)

            // Upward flight starts
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.04)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            // Crashes at 3s (1.45x < 2.0x)
            advanceTimeBy(3_000L)
            platform.currentScreen = crashedMap(testScheduler.currentTime, crashMult = 1.45)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            pumpUntil(testScheduler) { engine.state.value.consecutiveLosses == 1 }

            // Advance past original 6s mark
            advanceTimeBy(5_000L)
            runCurrent()

            assertEquals("Crashed bet must never trigger Cash Out", 0, platform.clickedNodes.count { it == "cashout_btn" })
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(20.0, engine.state.value.currentStake, 0.001)
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    // ------------------------------------------------------------------
    // Scenario 7: Manual cashout first invalidates timer
    // ------------------------------------------------------------------

    @Test
    fun `test 7 manual cashout before expiry invalidates timer`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = true,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val (_, engine) = startEngineAndConfirmBet(app, db, config, testScheduler, engineScope, platform)

            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.05, hasCashOutButton = true)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            // User manually cashes out at 2.5s (win banner / cashedOutMultiplier & cashOutButton disappears)
            advanceTimeBy(2_500L)
            platform.currentScreen = flightMap(
                ts = testScheduler.currentTime,
                liveMult = 1.65,
                hasCashOutButton = false,
                cashedOutMult = 1.65,
                winBannerAmount = 16.50,
                balance = 5006.50
            )
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            advanceTimeBy(5_000L)
            runCurrent()

            assertEquals("Manual cashout must cancel timed cashout", 0, platform.clickedNodes.count { it == "cashout_btn" })
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    // ------------------------------------------------------------------
    // Scenario 8: Old round timer cannot cash out a new round
    // ------------------------------------------------------------------

    @Test
    fun `test 8 timer armed in round 1 never cashes out round 2`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = true,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val (_, engine) = startEngineAndConfirmBet(app, db, config, testScheduler, engineScope, platform)

            // Round 1 enters flight & arms 6s timer
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.05)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            // Advance 3s -> game crashes -> settles Round 1
            advanceTimeBy(3_000L)
            platform.currentScreen = crashedMap(testScheduler.currentTime, crashMult = 1.30)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            pumpUntil(testScheduler) { !engine.hasActiveBetLock() }

            // Round 2 starts without any bet placed yet, in flight
            advanceTimeBy(1_000L)
            platform.currentScreen = flightMap(
                ts = testScheduler.currentTime,
                liveMult = 1.80,
                ribbon = listOf(1.30, 2.40, 3.10)
            )
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            // Pass old round 1's 6s mark
            advanceTimeBy(4_000L)
            runCurrent()

            assertEquals("Round 1 timer must not tap Cash Out in Round 2", 0, platform.clickedNodes.count { it == "cashout_btn" })
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    // ------------------------------------------------------------------
    // Scenario 9 & 10: Game disappears & Game Recovery
    // ------------------------------------------------------------------

    @Test
    fun `test 9 game disappearing cancels timer and does not click external app`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = true,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val (_, engine) = startEngineAndConfirmBet(app, db, config, testScheduler, engineScope, platform)

            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.12)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            // User navigates away / game disappears
            advanceTimeBy(2_000L)
            platform.currentScreen = ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                gameName = "Homepage",
                siteUrl = "BetPawa",
                phase = GamePhase.UNKNOWN,
                fullUrl = "https://www.betpawa.co.tz/",
                platformHost = "betpawa.co.tz",
                platformScreenType = PlatformScreenType.GAME_LOBBY
            )
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            advanceTimeBy(6_000L)
            runCurrent()

            assertEquals(0, platform.clickedNodes.count { it == "cashout_btn" })
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    @Test
    fun `test 10 entering game recovery invalidates timer and recovery return does not execute stale request`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = true,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val (_, engine) = startEngineAndConfirmBet(app, db, config, testScheduler, engineScope, platform)

            // Enter flight & arm timer
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.08)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            // Two missing scans move GameSessionRecoveryManager into missing / recovery state
            val missingLobby = ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                gameName = "Aviator",
                siteUrl = "BetPawa",
                phase = GamePhase.UNKNOWN,
                fullUrl = "https://www.betpawa.co.tz/lobby",
                platformHost = "betpawa.co.tz",
                platformScreenType = PlatformScreenType.GAME_LOBBY
            )
            advanceTimeBy(1_000L)
            platform.currentScreen = missingLobby.copy(timestampMs = testScheduler.currentTime)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            advanceTimeBy(3_500L)
            platform.currentScreen = missingLobby.copy(timestampMs = testScheduler.currentTime)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            assertTrue(engine.state.value.recoveryState != GameRecoveryState.SESSION_ACTIVE)

            // Return to game past 6s mark: must reconcile, NOT fire expired/stale timer
            advanceTimeBy(4_000L)
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 2.50)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            advanceTimeBy(2_000L)
            runCurrent()

            assertEquals("Stale timer from before recovery must never fire", 0, platform.clickedNodes.count { it == "cashout_btn" })
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    // ------------------------------------------------------------------
    // Scenario 11: Duplicate click prevention on same active bet
    // ------------------------------------------------------------------

    @Test
    fun `test 11 same active bet executes timed cashout at most once across repeated scans`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = true,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val (_, engine) = startEngineAndConfirmBet(app, db, config, testScheduler, engineScope, platform)

            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.05)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            advanceTimeBy(6_000L)
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 2.10)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            pumpUntil(testScheduler) { platform.clickedNodes.any { it == "cashout_btn" } }

            // Simulate additional IN_FLIGHT frames after 6s while button is still visible on screen
            advanceTimeBy(500L)
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 2.30)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            advanceTimeBy(1_000L)
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 2.75)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            assertEquals("Timed cashout must execute at most once per bet", 1, platform.clickedNodes.count { it == "cashout_btn" })
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    // ------------------------------------------------------------------
    // Scenario 12: AccessibilityController separation + Single BET Hand
    // ------------------------------------------------------------------

    @Test
    fun `test 12 accessibility controller separates Bet from Cash Out and rejects Auto Cash Out or Win banners`() {
        val nodes = listOf(
            ScannedNode(
                id = "root",
                target = UiTarget("root", RectBounds(0, 0, 1080, 2400), isVisible = true),
                parentId = null,
                treeOrder = 0
            ),
            ScannedNode(
                id = "auto_label",
                target = UiTarget("auto_label", RectBounds(100, 950, 320, 1010), text = "Auto Cash Out", isClickable = true, isVisible = true),
                parentId = "root",
                treeOrder = 1
            ),
            ScannedNode(
                id = "cashed_banner",
                target = UiTarget("cashed_banner", RectBounds(250, 400, 830, 500), text = "You cashed out 2.50x", isClickable = true, isVisible = true),
                parentId = "root",
                treeOrder = 2
            ),
            ScannedNode(
                id = "cash_parent",
                target = UiTarget("cash_parent", RectBounds(520, 1100, 980, 1240), text = "", className = "android.widget.Button", isClickable = true, isVisible = true),
                parentId = "root",
                treeOrder = 3
            ),
            ScannedNode(
                id = "cash_child_label",
                target = UiTarget("cash_child_label", RectBounds(540, 1120, 960, 1170), text = "CASH OUT", isClickable = false, isVisible = true),
                parentId = "cash_parent",
                treeOrder = 4
            ),
            ScannedNode(
                id = "cash_child_amt",
                target = UiTarget("cash_child_amt", RectBounds(540, 1175, 960, 1220), text = "240.00 TZS", isClickable = false, isVisible = true),
                parentId = "cash_parent",
                treeOrder = 5
            )
        )

        val map = AccessibilityController.scanNodes(
            packageName = "com.android.chrome",
            nodes = nodes,
            hasImeWindow = false,
            preferredBetPanelBounds = RectBounds(520, 1100, 980, 1240)
        )

        assertNull("Cash Out must NEVER be classified as Bet button", map.betButton)
        assertNotNull("Compound Cash Out button must be identified", map.cashOutButton)
        assertEquals("cash_parent", map.cashOutButton?.nodeId)
        assertTrue(map.gameWindowFound)
    }

    // ------------------------------------------------------------------
    // Scenario 13: Existing Auto Cash Out untouched and conflict-free
    // ------------------------------------------------------------------

    @Test
    fun `test 13 existing multiplier Auto Cash Out remains separate and prevents conflicting click once hit`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                cashOutTarget = 1.80,
                targetMultiplier = 1.80,
                isAutoCashOutEnabled = true,
                gameAutoCashOutEnabled = true,
                gameAutoCashOutTarget = 1.80,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = true,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val (repo, engine) = startEngineAndConfirmBet(app, db, config, testScheduler, engineScope, platform)

            val stored = repo.getConfig()
            assertEquals(1.80, stored.gameAutoCashOutTarget, 0.001)
            assertTrue(stored.gameAutoCashOutEnabled)
            assertTrue(stored.isAutoCashOutEnabled)

            platform.currentScreen = flightMap(
                ts = testScheduler.currentTime,
                liveMult = 1.05,
                autoState = SwitchState.ON,
                autoTarget = 1.80
            )
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            // Game's built-in Auto Cash Out target (1.80x) is already reached before 6s
            advanceTimeBy(5_500L)
            platform.currentScreen = flightMap(
                ts = testScheduler.currentTime,
                liveMult = 1.95,
                autoState = SwitchState.ON,
                autoTarget = 1.80
            )
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            advanceTimeBy(1_500L)
            runCurrent()

            assertEquals("Must not conflict with built-in Auto Cash Out once hit", 0, platform.clickedNodes.count { it == "cashout_btn" })
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    // ------------------------------------------------------------------
    // Scenario 14: Martingale / Stake progression preserved cleanly on timed cashout win & loss
    // ------------------------------------------------------------------

    @Test
    fun `test 14 timed cashout preserves Martingale progression across loss then timed cashout win`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                afterLoss = AfterLossMode.DOUBLE,
                cashOutTarget = 2.0,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = true,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val (_, engine) = startEngineAndConfirmBet(app, db, config, testScheduler, engineScope, platform)

            // Round 1: Bet 10.00 -> crashes early at 1.40x -> Loss -> stake doubles to 20.00
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.05)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            advanceTimeBy(2_000L)
            platform.currentScreen = crashedMap(testScheduler.currentTime, crashMult = 1.40, balance = 4990.0)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            pumpUntil(testScheduler) { engine.state.value.consecutiveLosses == 1 }

            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(20.0, engine.state.value.currentStake, 0.001)

            // Round 2: Next qualifying round bets 20.00 -> timed cashout executes at 6s -> verified 2.30x cashout win -> resets to 10.00
            platform.clickedNodes.clear()
            platform.currentScreen = bettingMap(testScheduler.currentTime, ribbon = listOf(1.40, 2.40, 3.10), stakeText = "20.00", balance = 4990.0)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            pumpUntil(testScheduler, advanceMsPerIteration = 50L) {
                engine.state.value.statusLine.startsWith("Bet placed") &&
                    engine.state.value.handState == FloatingHandState.LOCKED &&
                    platform.clickedNodes.any { it == "bet_btn" }
            }
            testScheduler.advanceUntilIdle()
            assertEquals(1, platform.clickedNodes.count { it == "bet_btn" })

            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.06, ribbon = listOf(1.40, 2.40, 3.10), balance = 4970.0)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            advanceTimeBy(6_000L)
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 2.30, ribbon = listOf(1.40, 2.40, 3.10), balance = 4970.0)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            pumpUntil(testScheduler) { platform.clickedNodes.any { it == "cashout_btn" } }
            assertEquals(1, platform.clickedNodes.count { it == "cashout_btn" })

            // Game confirms cashout + settles crash
            advanceTimeBy(1_500L)
            platform.currentScreen = crashedMap(
                ts = testScheduler.currentTime,
                crashMult = 2.85,
                priorRibbon = listOf(1.40, 2.40, 3.10),
                balance = 5016.0,
                cashedOutMult = 2.30,
                winBannerAmount = 46.0
            )
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            pumpUntil(testScheduler) { engine.state.value.consecutiveLosses == 0 }

            assertEquals(0, engine.state.value.consecutiveLosses)
            assertEquals(10.0, engine.state.value.currentStake, 0.001)
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    // ------------------------------------------------------------------
    // Scenarios 15-17: Separate CASHOUT HAND calibration, Canvas timed cashout & manual tap
    // ------------------------------------------------------------------

    @Test
    fun `test 15 separate CASHOUT hand calibrates pre-flight without tapping Bet and runs Canvas timed cashout independently`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = true,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val (repo, engine) = startEngineAndConfirmBet(app, db, config, testScheduler, engineScope, platform)
            assertEquals(1, platform.clickedNodes.count { it == "bet_btn" })

            // Drop CASHOUT hand over the game window before Cash Out button node appears (Canvas/pre-flight):
            // Must calibrate coordinates ONLY and NEVER tap Bet or disturb BET hand action!
            val canvasCashOutDrop = RectBounds(680, 1120, 820, 1220)
            var dragResult: Pair<Boolean, String>? = null
            engine.onCashOutHandDraggedAndDropped(canvasCashOutDrop) { ok, msg ->
                dragResult = ok to msg
            }
            pumpUntil(testScheduler) { dragResult != null }
            assertTrue("Drag over game surface must succeed calibration", dragResult!!.first)
            assertTrue(engine.state.value.cashOutTargetDetected)
            assertNotNull(repo.getCalibratedCashOutBounds())
            assertTrue(platform.gestureTaps.isEmpty())
            assertEquals(BetHandAction.BET, engine.state.value.handAction)

            // Plane flies on Canvas/WebView with NO accessible cashOutButton node -> calibrated CASHOUT hand taps coordinate at 6s!
            platform.currentScreen = flightMap(
                ts = testScheduler.currentTime,
                liveMult = 1.00,
                hasCashOutButton = false
            )
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            platform.currentScreen = flightMap(
                ts = testScheduler.currentTime,
                liveMult = 1.04,
                hasCashOutButton = false
            )
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()

            advanceTimeBy(6_000L)
            platform.currentScreen = flightMap(
                ts = testScheduler.currentTime,
                liveMult = 2.20,
                hasCashOutButton = false
            )
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            pumpUntil(testScheduler) { platform.gestureTaps.isNotEmpty() }

            assertEquals(1, platform.gestureTaps.size)
            assertEquals(canvasCashOutDrop.centerX, platform.gestureTaps.first().first, 1f)
            assertEquals(canvasCashOutDrop.centerY, platform.gestureTaps.first().second, 1f)
            assertEquals(BetHandAction.BET, engine.state.value.handAction)
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    @Test
    fun `test 16 manual CASHOUT hand tap cashes out during flight and invalidates timed cashout timer`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = true,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val (_, engine) = startEngineAndConfirmBet(app, db, config, testScheduler, engineScope, platform)

            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.05, hasCashOutButton = true)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()
            assertEquals(FloatingHandState.READY, engine.state.value.cashOutHandState)

            // User taps CASHOUT hand manually at 2s -> fires once and invalidates 6s timer
            advanceTimeBy(2_000L)
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.55, hasCashOutButton = true)
            var manualRes: Pair<Boolean, String>? = null
            engine.triggerManualHandCashOut { ok, msg -> manualRes = ok to msg }
            pumpUntil(testScheduler) { manualRes != null }
            assertTrue(manualRes!!.first)
            assertEquals(1, platform.clickedNodes.count { it == "cashout_btn" })

            // Advance past 6s -> timed cashout must NOT fire a duplicate click
            advanceTimeBy(5_000L)
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 2.80, hasCashOutButton = true)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()
            assertEquals(1, platform.clickedNodes.count { it == "cashout_btn" })
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    @Test
    fun `test 17 AccessibilityController detectCashOutTargetAt picks Cash Out button and rejects Auto Cash Out and Bet`() {
        val nodes = listOf(
            ScannedNode(
                id = "root",
                target = UiTarget("root", RectBounds(0, 0, 1080, 2400), isVisible = true),
                parentId = null,
                treeOrder = 0
            ),
            ScannedNode(
                id = "auto_switch",
                target = UiTarget("auto_switch", RectBounds(520, 960, 740, 1030), text = "Auto Cash Out", isClickable = true, isVisible = true),
                parentId = "root",
                treeOrder = 1
            ),
            ScannedNode(
                id = "bet_btn",
                target = UiTarget("bet_btn", RectBounds(60, 1100, 480, 1240), text = "Bet 10.00 TZS", className = "android.widget.Button", isClickable = true, isVisible = true),
                parentId = "root",
                treeOrder = 2
            ),
            ScannedNode(
                id = "cash_parent",
                target = UiTarget("cash_parent", RectBounds(540, 1100, 980, 1240), text = "", className = "android.widget.Button", isClickable = true, isVisible = true),
                parentId = "root",
                treeOrder = 3
            ),
            ScannedNode(
                id = "cash_label",
                target = UiTarget("cash_label", RectBounds(560, 1120, 960, 1220), text = "Cash Out 240.00", isClickable = false, isVisible = true),
                parentId = "cash_parent",
                treeOrder = 4
            )
        )

        val rejectedAuto = AccessibilityController.detectCashOutTargetAtHand(
            handBounds = RectBounds(530, 965, 730, 1025),
            nodes = nodes
        )
        assertNull("Auto Cash Out label must be rejected", rejectedAuto)

        val rejectedBet = AccessibilityController.detectCashOutTargetAtHand(
            handBounds = RectBounds(80, 1110, 460, 1230),
            nodes = nodes
        )
        assertNull("Bet button must be rejected", rejectedBet)

        val matchedCash = AccessibilityController.detectCashOutTargetAtHand(
            handBounds = RectBounds(560, 1120, 940, 1220),
            nodes = nodes
        )
        assertNotNull("Compound Cash Out button must be matched", matchedCash)
        assertEquals("cash_parent", matchedCash?.cashOutButton?.nodeId)
    }

    @Test
    fun `test 18 CASHOUT hand state machine transitions all 6 stages and resets cleanly on new round`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val config = StrategyConfig(
                baseStake = 10.0,
                bettingMode = BettingMode.BET_EVERY_ROUND,
                timedAutoCashOutEnabled = true,
                timedAutoCashOutSeconds = 6.0,
                scanHeartbeatMs = 60_000L
            )
            val repo = BetManagerRepository(app, db.betManagerDao())
            runBlocking {
                repo.ensureInitialized()
                repo.saveConfig(config.normalized())
            }
            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, engineScope, elapsedRealtimeProvider = { testScheduler.currentTime })
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            pumpUntil(testScheduler) { engine.state.value.isRunning }

            // 1. Before confirmed bet -> WAITING_FOR_CONFIRMED_BET
            assertEquals(CashOutHandStage.WAITING_FOR_CONFIRMED_BET, engine.state.value.cashOutHandStage)

            // Confirm bet via BET HAND (never triggers cashout)
            platform.currentScreen = bettingMap(testScheduler.currentTime)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            pumpUntil(testScheduler) {
                platform.clickedNodes.any { it == "bet_btn" } && engine.hasActiveBetLock()
            }
            assertEquals(0, platform.clickedNodes.count { it == "cashout_btn" })

            // 2. Bet confirmed while BETTING_OPEN -> WAITING_FOR_ACTIVE_FLIGHT
            assertEquals(CashOutHandStage.WAITING_FOR_ACTIVE_FLIGHT, engine.state.value.cashOutHandStage)

            // 3. Flight started at static 1.00x -> WAITING_FOR_MOVING_MULTIPLIER
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.00)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()
            assertEquals(CashOutHandStage.WAITING_FOR_MOVING_MULTIPLIER, engine.state.value.cashOutHandStage)

            // 4. Multiplier begins moving upward -> COUNTDOWN_RUNNING
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 1.05)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()
            assertEquals(CashOutHandStage.COUNTDOWN_RUNNING, engine.state.value.cashOutHandStage)

            // 5. Countdown completes -> CASHOUT_EXECUTED (only 1 click)
            advanceTimeBy(6_000L)
            platform.currentScreen = flightMap(testScheduler.currentTime, liveMult = 2.10)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            pumpUntil(testScheduler) { engine.state.value.cashOutHandStage == CashOutHandStage.CASHOUT_EXECUTED }
            assertEquals(1, platform.clickedNodes.count { it == "cashout_btn" })

            // Round ends -> New round BETTING_OPEN with no bet yet resets stage to WAITING_FOR_CONFIRMED_BET
            advanceTimeBy(1_500L)
            platform.currentScreen = crashedMap(testScheduler.currentTime, crashMult = 2.60, cashedOutMult = 2.10, winBannerAmount = 21.0)
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            pumpUntil(testScheduler) { !engine.hasActiveBetLock() }

            platform.currentScreen = bettingMap(testScheduler.currentTime + 1_000L, ribbon = listOf(2.60, 2.40, 3.10))
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = false)
            runCurrent()
            assertEquals(CashOutHandStage.WAITING_FOR_CONFIRMED_BET, engine.state.value.cashOutHandStage)

            // Also verify Round 2 early crash before cashout sets ROUND_ENDED_OR_CANCELLED then resets on next BETTING_OPEN
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            pumpUntil(testScheduler) { platform.clickedNodes.count { it == "bet_btn" } == 2 && engine.hasActiveBetLock() }
            platform.currentScreen = flightMap(testScheduler.currentTime + 2_000L, liveMult = 1.05, ribbon = listOf(2.60, 2.40, 3.10))
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            runCurrent()
            assertEquals(CashOutHandStage.COUNTDOWN_RUNNING, engine.state.value.cashOutHandStage)

            advanceTimeBy(2_000L)
            platform.currentScreen = crashedMap(testScheduler.currentTime, crashMult = 1.25, priorRibbon = listOf(2.60, 2.40, 3.10))
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = true)
            pumpUntil(testScheduler) { !engine.hasActiveBetLock() }
            assertEquals(CashOutHandStage.ROUND_ENDED_OR_CANCELLED, engine.state.value.cashOutHandStage)

            // Verify manual CASHOUT hand tap outside flight never places a bet
            platform.currentScreen = bettingMap(testScheduler.currentTime + 1_000L, ribbon = listOf(1.25, 2.60, 2.40))
            engine.processScreenMap(platform.currentScreen!!, allowAutoBet = false)
            runCurrent()
            assertEquals(CashOutHandStage.WAITING_FOR_CONFIRMED_BET, engine.state.value.cashOutHandStage)
            var tapOutsideFlight: Pair<Boolean, String>? = null
            engine.triggerManualHandCashOut { ok, msg -> tapOutsideFlight = ok to msg }
            pumpUntil(testScheduler) { tapOutsideFlight != null }
            assertFalse(tapOutsideFlight!!.first)
            assertEquals(2, platform.clickedNodes.count { it == "bet_btn" })
        } finally {
            cleanupTest(engineScope, db)
        }
    }

    @Test
    fun `test 19 manual CASHOUT hand clicks during Canvas flight and 2-panel Aviator without phase blocker`() = runTest {
        // 1) AccessibilityController classifies IN_FLIGHT when Cash Out button is visible without live multiplier node
        val twoPanelNodes = listOf(
            ScannedNode("root", UiTarget("root", RectBounds(0, 0, 1080, 2400), isVisible = true)),
            ScannedNode(
                "cash1",
                UiTarget("cash1", RectBounds(520, 1080, 980, 1210), text = "Cash Out 185.00", className = "android.widget.Button", isClickable = true, isVisible = true),
                parentId = "root",
                treeOrder = 1
            ),
            ScannedNode(
                "bet2",
                UiTarget("bet2", RectBounds(520, 1420, 980, 1550), text = "Bet 10.00", className = "android.widget.Button", isClickable = true, isVisible = true),
                parentId = "root",
                treeOrder = 2
            )
        )
        val twoPanelMap = AccessibilityController.scanNodes(
            packageName = "com.android.chrome",
            nodes = twoPanelNodes,
            preferredBetPanelBounds = RectBounds(520, 1420, 980, 1550),
            preferredCashOutPanelBounds = RectBounds(520, 1080, 980, 1210)
        )
        assertEquals(GamePhase.IN_FLIGHT, twoPanelMap.phase)
        assertEquals("cash1", twoPanelMap.cashOutButton?.nodeId)

        // 2) Manual CASHOUT hand tap succeeds even if Canvas/WebView screen reports phase = UNKNOWN or Panel 2 betButton visible
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = newDb(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val platform = FakeTimedPlatform { testScheduler.currentTime }
            val repo = BetManagerRepository(app, db.betManagerDao())
            runBlocking { repo.ensureInitialized() }
            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, engineScope, elapsedRealtimeProvider = { testScheduler.currentTime })
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)

            // Calibrate Panel 1 Cash Out coordinates while Panel 2 has a visible Bet button
            val panel1CashSpot = RectBounds(680, 1080, 820, 1200)
            var dragRes: Pair<Boolean, String>? = null
            engine.onCashOutHandDraggedAndDropped(panel1CashSpot) { ok, msg -> dragRes = ok to msg }
            pumpUntil(testScheduler) { dragRes != null }
            assertTrue(dragRes!!.first)

            platform.currentScreen = ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                gameName = "Aviator",
                siteUrl = "Betway",
                phase = GamePhase.UNKNOWN,
                liveMultiplier = null,
                betButton = UiTarget("bet2", RectBounds(520, 1420, 980, 1550), text = "Bet 10.00", isClickable = true),
                cashOutButton = null,
                ribbonMultipliers = listOf(1.90, 2.30)
            )

            var tapRes: Pair<Boolean, String>? = null
            engine.triggerManualHandCashOut { ok, msg -> tapRes = ok to msg }
            pumpUntil(testScheduler) { tapRes != null }
            assertTrue("Manual CASHOUT hand tap must succeed without IN_FLIGHT blocker: ${tapRes!!.second}", tapRes!!.first)
            assertEquals(1, platform.gestureTaps.size)
            assertEquals(panel1CashSpot.centerX, platform.gestureTaps.first().first, 1f)
            assertEquals(panel1CashSpot.centerY, platform.gestureTaps.first().second, 1f)
        } finally {
            cleanupTest(engineScope, db)
        }
    }
}
