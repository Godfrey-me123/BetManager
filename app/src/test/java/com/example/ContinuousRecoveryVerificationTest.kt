package com.example

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.engine.AutomationEngine
import com.example.data.local.BetManagerDatabase
import com.example.data.local.BetManagerRepository
import com.example.data.model.AfterLossMode
import com.example.data.model.BettingMode
import com.example.data.model.ColorMatchDirection
import com.example.data.model.ContinuousRecoveryStrategyId
import com.example.data.model.ContinuousRecoveryTargets
import com.example.data.model.CrashColorCategory
import com.example.data.model.CustomPatternStrategy
import com.example.data.model.MultiplierRuleSubtype
import com.example.data.model.PatternComparator
import com.example.data.model.PatternCondition
import com.example.data.model.StrategyConfig
import com.example.data.model.StrategyGroup
import com.example.data.model.StrategyMode
import com.example.data.model.StrategyRule
import com.example.data.model.StrategyRuleType
import com.example.service.AutoTouchDriver
import com.example.service.DriverPlatform
import com.example.service.GamePhase
import com.example.service.RectBounds
import com.example.service.ScanScheduler
import com.example.service.ScreenMap
import com.example.service.SwitchState
import com.example.service.UiTarget
import com.example.ui.BetManagerViewModel
import com.example.ui.screens.SimpleSettingsScreen
import com.example.ui.theme.BetManagerTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ContinuousRecoveryVerificationTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private class FakeRecoveryPlatform(
        var clockMs: () -> Long
    ) : DriverPlatform {
        override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
        override val preferRealTouchGesture: Boolean = true

        var screenMapProvider: (() -> ScreenMap)? = null
        var focusedTarget: UiTarget? = null
        var currentStakeText: String? = null
        val setTextHistory = mutableListOf<String>()
        var confirmOnPoll: Boolean = true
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
            return base.copy(
                stakeField = syncedStakeField,
                cancelButton = if (confirmOnPoll && base.cancelButton == null) {
                    UiTarget("cancel", RectBounds(520, 1100, 980, 1240), text = "Cancel", isEnabled = true, isClickable = true)
                } else {
                    base.cancelButton
                }
            )
        }

        override fun findNode(query: String, editableOnly: Boolean): UiTarget? =
            screenMapProvider?.invoke()?.stakeField?.let { field ->
                currentStakeText?.let { field.copy(text = it) } ?: field
            }

        override fun findFocusedInput(): UiTarget? = focusedTarget
        override fun hasImeWindow(): Boolean = false

        override fun performNodeClick(nodeId: String): Boolean {
            gestureTaps += 500f to 500f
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
    }

    private fun buildPinkStrategy(name: String = "Pink Strategy"): CustomPatternStrategy =
        CustomPatternStrategy(
            name = name,
            isEnabled = true,
            strategyGroup = StrategyGroup.COLOR_SEQUENCE,
            strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
            colorMatchDirection = ColorMatchDirection.HORIZONTAL,
            colorSequenceCsv = CrashColorCategory.Pink.name
        )

    private fun buildAbove10xStrategy(name: String = "Bet After Above 10x"): CustomPatternStrategy =
        CustomPatternStrategy(
            name = name,
            isEnabled = true,
            strategyGroup = StrategyGroup.MULTIPLIER_INTERVAL,
            strategyMode = StrategyMode.STRATEGY_A_CONSECUTIVE_LOWS,
            multiplierRuleSubtype = MultiplierRuleSubtype.STANDARD_THRESHOLD,
            conditionsJson = CustomPatternStrategy.serializeConditions(
                listOf(
                    PatternCondition(
                        comparator = PatternComparator.GREATER_OR_EQUAL,
                        threshold = 10.0,
                        consecutiveRounds = 1
                    )
                )
            )
        )

    private fun buildBlueStrategy(name: String = "Blue < 2x"): CustomPatternStrategy =
        CustomPatternStrategy(
            name = name,
            isEnabled = true,
            strategyGroup = StrategyGroup.COLOR_SEQUENCE,
            strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
            colorMatchDirection = ColorMatchDirection.HORIZONTAL,
            colorSequenceCsv = CrashColorCategory.Blue.name
        )

    private suspend fun awaitEngineReady(
        engine: AutomationEngine,
        expectedStake: Double,
        scheduler: TestCoroutineScheduler,
        expectBaseline: Boolean = true
    ) {
        val dispatcher = StandardTestDispatcher(scheduler)
        val deadline = System.currentTimeMillis() + 3000L
        while ((kotlin.math.abs(engine.state.value.currentStake - expectedStake) > 0.01 ||
                !engine.state.value.isRunning ||
                (expectBaseline && !engine.state.value.monitorStatusLabel.startsWith("Baseline set"))) &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(15L)
            scheduler.advanceUntilIdle()
        }
        scheduler.advanceUntilIdle()
        dispatcher.scheduler.advanceUntilIdle()
    }

    private fun createEngineWithPlatform(
        repo: BetManagerRepository,
        scheduler: TestCoroutineScheduler,
        platform: FakeRecoveryPlatform
    ): AutomationEngine {
        val dispatcher = StandardTestDispatcher(scheduler)
        val engine = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher))
        engine.attachAccessibility(
            AutoTouchDriver(platform),
            ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { scheduler.currentTime })
        )
        return engine
    }

    private fun snapshot(
        timeMs: Long,
        ribbon: List<Double>,
        phase: GamePhase = GamePhase.BETTING_OPEN,
        stakeTarget: UiTarget,
        betTarget: UiTarget,
        hasCancel: Boolean = false,
        autoCashOutState: SwitchState = SwitchState.ON,
        autoCashOutTarget: Double = 2.0
    ): ScreenMap = ScreenMap(
        timestampMs = timeMs,
        packageName = "com.android.chrome",
        phase = phase,
        ribbonMultipliers = ribbon,
        stakeField = stakeTarget,
        betButton = if (hasCancel || phase != GamePhase.BETTING_OPEN) null else betTarget,
        cancelButton = if (hasCancel) UiTarget("cancel", RectBounds(520, 1100, 980, 1240), text = "Cancel", isClickable = true) else null,
        autoCashOutState = autoCashOutState,
        autoCashOutTarget = autoCashOutTarget
    )

    @Test
    fun `canonical target resolver strictly scopes to Pink Strategy and Bet After Above 10x only`() {
        assertEquals(
            ContinuousRecoveryStrategyId.PINK_STRATEGY,
            ContinuousRecoveryTargets.resolve(buildPinkStrategy())
        )
        assertEquals(
            ContinuousRecoveryStrategyId.PINK_STRATEGY,
            ContinuousRecoveryTargets.resolve(
                buildPinkStrategy("Custom Named Pink").copy(
                    colorSequenceCsv = "",
                    customColorHexFilterCsv = "#EC4899"
                )
            )
        )
        assertEquals(
            ContinuousRecoveryStrategyId.BET_AFTER_ABOVE_10X,
            ContinuousRecoveryTargets.resolve(buildAbove10xStrategy())
        )
        assertEquals(
            ContinuousRecoveryStrategyId.BET_AFTER_ABOVE_10X,
            ContinuousRecoveryTargets.resolve(
                CustomPatternStrategy(
                    name = "High Spike Follow",
                    isEnabled = true,
                    strategyGroup = StrategyGroup.MULTIPLIER_INTERVAL,
                    multiplierRuleSubtype = MultiplierRuleSubtype.ABOVE_THEN_BELOW,
                    aboveThresholdX = 10.0,
                    belowThresholdY = 2.0
                )
            )
        )
        assertEquals(
            ContinuousRecoveryStrategyId.BET_AFTER_ABOVE_10X,
            ContinuousRecoveryTargets.resolve(
                CustomPatternStrategy(
                    name = "Post 10x Interval",
                    isEnabled = true,
                    strategyGroup = StrategyGroup.TIME_INTERVAL,
                    strategyMode = StrategyMode.STRATEGY_B_BIG_INTERVALS,
                    bigMultiplierThreshold = 10.0,
                    postBigWaitMinutes = 2
                )
            )
        )

        // Legacy StrategyRule matching
        assertEquals(
            ContinuousRecoveryStrategyId.PINK_STRATEGY,
            StrategyRule(
                name = "Pink Tier",
                description = "",
                type = StrategyRuleType.COLOR_TIER_STREAK,
                colorTier = "PINK",
                consecutiveCount = 1,
                enabled = true
            ).continuousRecoveryTarget()
        )
        assertEquals(
            ContinuousRecoveryStrategyId.BET_AFTER_ABOVE_10X,
            StrategyRule(
                name = "High >=10x",
                description = "",
                type = StrategyRuleType.CONSECUTIVE_HIGH_MULTIPLIERS,
                thresholdMultiplier = 10.0,
                consecutiveCount = 1,
                enabled = true
            ).continuousRecoveryTarget()
        )

        // Non-target strategies must resolve to null
        assertNull(ContinuousRecoveryTargets.resolve(buildBlueStrategy()))
        assertNull(
            ContinuousRecoveryTargets.resolve(
                buildBlueStrategy("Purple Pattern").copy(colorSequenceCsv = CrashColorCategory.Purple.name)
            )
        )
        assertNull(
            ContinuousRecoveryTargets.resolve(
                buildAbove10xStrategy("Above 3x").copy(
                    conditionsJson = CustomPatternStrategy.serializeConditions(
                        listOf(
                            PatternCondition(
                                comparator = PatternComparator.GREATER_OR_EQUAL,
                                threshold = 3.0,
                                consecutiveRounds = 1
                            )
                        )
                    )
                )
            )
        )
        assertNull(
            StrategyRule(
                name = "Low < 2x",
                description = "",
                type = StrategyRuleType.CONSECUTIVE_LOW_MULTIPLIERS,
                thresholdMultiplier = 2.0,
                consecutiveCount = 3,
                enabled = true
            ).continuousRecoveryTarget()
        )
    }

    @Test
    fun `migration 5 to 6 defaults toggle false and ViewModel toggle preserves progression settings`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val dbName = "migration_5_6_test.db"
        context.deleteDatabase(dbName)

        // Seed a valid v6 database, then downgrade strategy_configs + user_version to v5
        val seedDb = Room.databaseBuilder(context, BetManagerDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        seedDb.betManagerDao().upsertConfig(
            StrategyConfig(
                baseStake = 1500.0,
                afterLoss = AfterLossMode.ADD,
                addAmount = 500.0,
                stopAfterLosses = 6,
                bettingMode = BettingMode.USE_STRATEGY_RULES
            ).normalized()
        )
        seedDb.close()

        val v5Cols = "id, baseStake, afterLoss, addAmount, stopAfterLosses, cashOutTarget, resetAfterWin, bettingMode, " +
            "dailyLossLimit, dailyProfitTarget, balanceFloor, scanHeartbeatMs, stakeTolerance, showFloatingHand, " +
            "isStrategy1Enabled, isStrategy2Enabled, isHighMultiplierLossRuleEnabled, strategy1LowThreshold, " +
            "strategy1RequiredLowRounds, strategy2HighThreshold, strategy2WaitRounds, multiplierProgression, " +
            "stopAfterConsecutiveWins, targetMultiplier, isAutoBetEnabled, isAutoCashOutEnabled, sessionTimeoutMinutes, " +
            "currencyPreference, keepScreenAwake, diagnosticToastsEnabled, diagnosticNotificationsEnabled, " +
            "scheduleEnabled, scheduleStartHour, scheduleStartMinute, scheduleEndHour, scheduleEndMinute, " +
            "lowThreshold, boundaryValue, bigThreshold, gridRows, gridColumns, monitoringEnabled, " +
            "pixelColorCaptureEnabled, ruleConfigsJson, maxStrategyBetAttempts, isMartingaleEnabled, " +
            "lossProgressionEnabled, lossProgressionMode, lossProgressionAddAmount, minDetectionConfidence, " +
            "historyCollectionEnabled, autoGameRecognitionEnabled, preferredGameId, automationMasterEnabled, " +
            "minFlightTimeBeforeCashOutMs, maxBetRetries, retryDelayMs, bettingWindowExpiryMs, " +
            "dismissKeyboardBeforeBet, verifyStakeReadBack, verifyButtonStateBeforeAction, gameAutoCashOutEnabled, " +
            "gameAutoCashOutTarget, gameAutoCashOutMode, stakeEditTimeoutMs, autoCashOutTimeoutMs, " +
            "betWindowTotalTimeoutMs, minRemainingBetWindowMs, minStake, maxStake, cashOutUntrackedBets, queueBetDuringFlight"

        val v5CreateSql = "CREATE TABLE `strategy_configs` (" +
            "`id` INTEGER NOT NULL, `baseStake` REAL NOT NULL, `afterLoss` TEXT NOT NULL, `addAmount` REAL NOT NULL, " +
            "`stopAfterLosses` INTEGER NOT NULL, `cashOutTarget` REAL NOT NULL, `resetAfterWin` INTEGER NOT NULL, " +
            "`bettingMode` TEXT NOT NULL, `dailyLossLimit` REAL NOT NULL, `dailyProfitTarget` REAL NOT NULL, " +
            "`balanceFloor` REAL NOT NULL, `scanHeartbeatMs` INTEGER NOT NULL, `stakeTolerance` REAL NOT NULL, " +
            "`showFloatingHand` INTEGER NOT NULL, `isStrategy1Enabled` INTEGER NOT NULL, `isStrategy2Enabled` INTEGER NOT NULL, " +
            "`isHighMultiplierLossRuleEnabled` INTEGER NOT NULL, `strategy1LowThreshold` REAL NOT NULL, " +
            "`strategy1RequiredLowRounds` INTEGER NOT NULL, `strategy2HighThreshold` REAL NOT NULL, `strategy2WaitRounds` INTEGER NOT NULL, " +
            "`multiplierProgression` REAL NOT NULL, `stopAfterConsecutiveWins` INTEGER NOT NULL, `targetMultiplier` REAL NOT NULL, " +
            "`isAutoBetEnabled` INTEGER NOT NULL, `isAutoCashOutEnabled` INTEGER NOT NULL, `sessionTimeoutMinutes` INTEGER NOT NULL, " +
            "`currencyPreference` TEXT NOT NULL, `keepScreenAwake` INTEGER NOT NULL, `diagnosticToastsEnabled` INTEGER NOT NULL, " +
            "`diagnosticNotificationsEnabled` INTEGER NOT NULL, `scheduleEnabled` INTEGER NOT NULL, `scheduleStartHour` INTEGER NOT NULL, " +
            "`scheduleStartMinute` INTEGER NOT NULL, `scheduleEndHour` INTEGER NOT NULL, `scheduleEndMinute` INTEGER NOT NULL, " +
            "`lowThreshold` REAL NOT NULL, `boundaryValue` REAL NOT NULL, `bigThreshold` REAL NOT NULL, `gridRows` INTEGER NOT NULL, " +
            "`gridColumns` INTEGER NOT NULL, `monitoringEnabled` INTEGER NOT NULL, `pixelColorCaptureEnabled` INTEGER NOT NULL, " +
            "`ruleConfigsJson` TEXT NOT NULL, `maxStrategyBetAttempts` INTEGER NOT NULL, `isMartingaleEnabled` INTEGER NOT NULL, " +
            "`lossProgressionEnabled` INTEGER NOT NULL, `lossProgressionMode` TEXT NOT NULL, `lossProgressionAddAmount` REAL NOT NULL, " +
            "`minDetectionConfidence` REAL NOT NULL, `historyCollectionEnabled` INTEGER NOT NULL, `autoGameRecognitionEnabled` INTEGER NOT NULL, " +
            "`preferredGameId` TEXT NOT NULL, `automationMasterEnabled` INTEGER NOT NULL, `minFlightTimeBeforeCashOutMs` INTEGER NOT NULL, " +
            "`maxBetRetries` INTEGER NOT NULL, `retryDelayMs` INTEGER NOT NULL, `bettingWindowExpiryMs` INTEGER NOT NULL, " +
            "`dismissKeyboardBeforeBet` INTEGER NOT NULL, `verifyStakeReadBack` INTEGER NOT NULL, `verifyButtonStateBeforeAction` INTEGER NOT NULL, " +
            "`gameAutoCashOutEnabled` INTEGER NOT NULL, `gameAutoCashOutTarget` REAL NOT NULL, `gameAutoCashOutMode` TEXT NOT NULL, " +
            "`stakeEditTimeoutMs` INTEGER NOT NULL, `autoCashOutTimeoutMs` INTEGER NOT NULL, `betWindowTotalTimeoutMs` INTEGER NOT NULL, " +
            "`minRemainingBetWindowMs` INTEGER NOT NULL, `minStake` REAL NOT NULL, `maxStake` REAL NOT NULL, " +
            "`cashOutUntrackedBets` INTEGER NOT NULL, `queueBetDuringFlight` INTEGER NOT NULL, PRIMARY KEY(`id`))"

        val sqliteHelper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(6) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                    override fun onDowngrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        sqliteHelper.writableDatabase.apply {
            execSQL("ALTER TABLE strategy_configs RENAME TO strategy_configs_v6")
            execSQL(v5CreateSql)
            execSQL("INSERT INTO strategy_configs ($v5Cols) SELECT $v5Cols FROM strategy_configs_v6")
            execSQL("DROP TABLE strategy_configs_v6")
            execSQL("PRAGMA user_version = 5")
            close()
        }

        val migratedDb = Room.databaseBuilder(context, BetManagerDatabase::class.java, dbName)
            .addMigrations(
                BetManagerDatabase.MIGRATION_2_3,
                BetManagerDatabase.MIGRATION_3_4,
                BetManagerDatabase.MIGRATION_5_6,
                BetManagerDatabase.MIGRATION_6_7,
                BetManagerDatabase.MIGRATION_7_8
            )
            .allowMainThreadQueries()
            .build()
        try {
            val loaded = migratedDb.betManagerDao().getConfig()!!
            assertFalse("Toggle must default to false after migration", loaded.continuousRecoveryPinkAbove10x)
            assertEquals(1500.0, loaded.baseStake, 0.01)
            assertEquals(AfterLossMode.ADD, loaded.afterLoss)
            assertEquals(500.0, loaded.addAmount, 0.01)
            assertEquals(6, loaded.stopAfterLosses)

            // Verify ViewModel toggle persists true/false without overwriting progression settings
            context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val vm = BetManagerViewModel(context)
            vm.repository.saveConfig(loaded)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            vm.toggleContinuousRecoveryPinkAbove10x(true)
            val enableDeadline = System.currentTimeMillis() + 3000L
            while (!vm.repository.getConfig().continuousRecoveryPinkAbove10x &&
                System.currentTimeMillis() < enableDeadline
            ) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(15L)
            }
            val afterEnable = vm.repository.getConfig()
            assertTrue(afterEnable.continuousRecoveryPinkAbove10x)
            assertEquals(1500.0, afterEnable.baseStake, 0.01)
            assertEquals(AfterLossMode.ADD, afterEnable.afterLoss)
            assertEquals(500.0, afterEnable.addAmount, 0.01)
            assertEquals(6, afterEnable.stopAfterLosses)

            vm.toggleContinuousRecoveryPinkAbove10x(false)
            val disableDeadline = System.currentTimeMillis() + 3000L
            while (vm.repository.getConfig().continuousRecoveryPinkAbove10x &&
                System.currentTimeMillis() < disableDeadline
            ) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(15L)
            }
            val afterDisable = vm.repository.getConfig()
            assertFalse(afterDisable.continuousRecoveryPinkAbove10x)
            assertEquals(1500.0, afterDisable.baseStake, 0.01)
            assertEquals(AfterLossMode.ADD, afterDisable.afterLoss)
            assertEquals(6, afterDisable.stopAfterLosses)
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun `toggle OFF keeps Pink Strategy strictly signal-based even after confirmed loss`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        try {
            val repo = BetManagerRepository(context, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 1000.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.USE_STRATEGY_RULES,
                    continuousRecoveryPinkAbove10x = false
                ).normalized()
            )
            repo.saveCustomStrategy(buildPinkStrategy())

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "20.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)
            var currentRibbon = listOf(1.50, 1.80)
            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                screenMapProvider = { snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget) }
            }
            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            suspend fun pushRibbon(ribbon: List<Double>) {
                testScheduler.advanceTimeBy(4000L)
                currentRibbon = ribbon
                val liveStakeTarget = stakeTarget.copy(text = platform.currentStakeText ?: stakeTarget.text)
                engine.handleScreenEvent(snapshot(testScheduler.currentTime, ribbon, GamePhase.BETTING_OPEN, liveStakeTarget, betTarget))
                testScheduler.advanceUntilIdle()
            }
            engine.start()
            runCurrent()
            awaitEngineReady(engine, 1000.0, testScheduler)

            // Baseline already captured by START_S1 -> no bet placed on baseline
            assertTrue(platform.gestureTaps.isEmpty())

            // Initial Pink signal 12.50x -> places 1000
            pushRibbon(listOf(12.50, 1.50, 1.80))
            assertEquals(1, platform.gestureTaps.size)
            assertEquals(listOf("1000.00"), platform.setTextHistory)

            // Loss at 1.20x (Blue) -> stake advances and pre-edits to 2000, NO continuous takeover, NO bet on Blue round
            pushRibbon(listOf(1.20, 12.50, 1.50))
            assertEquals(2000.0, engine.state.value.currentStake, 0.01)
            assertFalse(engine.state.value.isContinuousRecoveryActive)
            assertNull(engine.state.value.continuousRecoveryStrategyId)
            assertEquals(1, platform.gestureTaps.size)
            assertEquals("2000.00", platform.currentStakeText)

            // Another Blue crash 1.40x -> STILL waits for Pink signal without tapping Bet
            pushRibbon(listOf(1.40, 1.20, 12.50))
            assertEquals(1, platform.gestureTaps.size)

            // Fresh Pink signal 11.00x -> places pre-edited 2000 immediately
            pushRibbon(listOf(11.00, 1.40, 1.20))
            assertEquals(2, platform.gestureTaps.size)
            assertEquals(listOf("1000.00", "2000.00"), platform.setTextHistory)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `toggle ON Pink Strategy takes over continuously after loss and returns to signal mode after win`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        try {
            val repo = BetManagerRepository(context, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 1000.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.USE_STRATEGY_RULES,
                    continuousRecoveryPinkAbove10x = true
                ).normalized()
            )
            repo.saveCustomStrategy(buildPinkStrategy())

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "20.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)
            var currentRibbon = listOf(1.50, 1.80)
            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                screenMapProvider = { snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget) }
            }

            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            suspend fun pushRibbon(ribbon: List<Double>) {
                testScheduler.advanceTimeBy(4000L)
                currentRibbon = ribbon
                val liveStakeTarget = stakeTarget.copy(text = platform.currentStakeText ?: stakeTarget.text)
                engine.handleScreenEvent(snapshot(testScheduler.currentTime, ribbon, GamePhase.BETTING_OPEN, liveStakeTarget, betTarget))
                testScheduler.advanceUntilIdle()
            }
            engine.start()
            runCurrent()
            awaitEngineReady(engine, 1000.0, testScheduler)

            // 1. Non-Pink crash -> MUST wait for initial Pink signal (only proactive pre-edit runs, zero Bet taps)
            pushRibbon(listOf(1.70, 1.50, 1.80))
            assertTrue("Initial bet must wait for Pink signal", platform.gestureTaps.isEmpty())
            assertEquals("1000.00", platform.currentStakeText)
            assertFalse(engine.state.value.isContinuousRecoveryActive)

            // 2. Initial Pink signal 12.50x -> places pre-edited 1000
            pushRibbon(listOf(12.50, 1.70, 1.50))
            assertEquals(1, platform.gestureTaps.size)
            assertEquals(listOf("1000.00"), platform.setTextHistory)
            assertFalse("Before loss settlement, continuous recovery is not active yet", engine.state.value.isContinuousRecoveryActive)

            // 3. Confirmed LOSS at 1.20x (Blue) -> activates Pink continuous recovery & pre-edits stake to 2000,
            // MUST wait for qualifying Pink signal before placing next bet (no forced bet on Blue).
            pushRibbon(listOf(1.20, 12.50, 1.70))
            assertTrue(engine.state.value.isContinuousRecoveryActive)
            assertEquals(ContinuousRecoveryStrategyId.PINK_STRATEGY, engine.state.value.continuousRecoveryStrategyId)
            assertEquals(2000.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals("Must not force a bet without a qualifying Pink signal", 1, platform.gestureTaps.size)
            assertEquals("2000.00", platform.currentStakeText)

            // 4. Fresh Pink signal 13.40x arrives -> places pre-edited 2000 recovery bet
            pushRibbon(listOf(13.40, 1.20, 12.50))
            assertTrue(engine.state.value.isContinuousRecoveryActive)
            assertEquals(2, platform.gestureTaps.size)
            assertEquals(listOf("1000.00", "2000.00"), platform.setTextHistory)

            // 5. Confirmed LOSS at 1.60x (Blue) -> doubles & pre-edits to 4000 and holds without betting on Blue
            pushRibbon(listOf(1.60, 13.40, 1.20))
            assertTrue(engine.state.value.isContinuousRecoveryActive)
            assertEquals(4000.0, engine.state.value.currentStake, 0.01)
            assertEquals(2, engine.state.value.consecutiveLosses)
            assertEquals(2, platform.gestureTaps.size)
            assertEquals("4000.00", platform.currentStakeText)

            // 6. Fresh Pink signal 11.50x arrives -> places pre-edited 4000 recovery bet
            pushRibbon(listOf(11.50, 1.60, 13.40))
            assertEquals(3, platform.gestureTaps.size)
            assertEquals(listOf("1000.00", "2000.00", "4000.00"), platform.setTextHistory)

            // 7. Confirmed WIN at 2.50x (Purple) -> resets to 1000, clears continuous recovery, does NOT bet on Purple!
            pushRibbon(listOf(2.50, 11.50, 1.60))
            assertFalse("WIN must end continuous recovery", engine.state.value.isContinuousRecoveryActive)
            assertNull(engine.state.value.continuousRecoveryStrategyId)
            assertEquals(1000.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)
            assertEquals(3, platform.gestureTaps.size)
            assertEquals("1000.00", platform.currentStakeText)

            // 8. Subsequent Blue crash 1.30x -> signal-based again, so no bet until next Pink signal
            pushRibbon(listOf(1.30, 2.50, 11.50))
            assertEquals(3, platform.gestureTaps.size)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `toggle ON Bet After Above 10x supports ADD progression and exits cleanly on WIN`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        try {
            val repo = BetManagerRepository(context, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 1000.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.ADD,
                    addAmount = 500.0,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.USE_STRATEGY_RULES,
                    continuousRecoveryPinkAbove10x = true
                ).normalized()
            )
            repo.saveCustomStrategy(buildAbove10xStrategy())

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "20.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)
            var currentRibbon = listOf(1.50, 2.10)
            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                screenMapProvider = { snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget) }
            }

            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            suspend fun pushRibbon(ribbon: List<Double>) {
                testScheduler.advanceTimeBy(4000L)
                currentRibbon = ribbon
                val liveStakeTarget = stakeTarget.copy(text = platform.currentStakeText ?: stakeTarget.text)
                engine.handleScreenEvent(snapshot(testScheduler.currentTime, ribbon, GamePhase.BETTING_OPEN, liveStakeTarget, betTarget))
                testScheduler.advanceUntilIdle()
            }
            engine.start()
            runCurrent()
            awaitEngineReady(engine, 1000.0, testScheduler)

            // Above 10x signal (11.20x) -> places 1000
            pushRibbon(listOf(11.20, 1.50, 2.10))
            assertEquals(1, platform.gestureTaps.size)
            assertEquals(listOf("1000.00"), platform.setTextHistory)

            // Loss at 1.15x -> ADD progression -> pre-edits 1500 under bet_after_above_10x continuous recovery, waiting for fresh signal
            pushRibbon(listOf(1.15, 11.20, 1.50))
            assertTrue(engine.state.value.isContinuousRecoveryActive)
            assertEquals(ContinuousRecoveryStrategyId.BET_AFTER_ABOVE_10X, engine.state.value.continuousRecoveryStrategyId)
            assertEquals(1500.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, platform.gestureTaps.size)
            assertEquals("1500.00", platform.currentStakeText)

            // Fresh Above 10x signal (12.60x) -> places pre-edited 1500 recovery bet
            pushRibbon(listOf(12.60, 1.15, 11.20))
            assertEquals(2, platform.gestureTaps.size)
            assertEquals(listOf("1000.00", "1500.00"), platform.setTextHistory)

            // Win at 2.40x -> resets to 1000 and clears continuous recovery
            pushRibbon(listOf(2.40, 12.60, 1.15))
            assertFalse(engine.state.value.isContinuousRecoveryActive)
            assertNull(engine.state.value.continuousRecoveryStrategyId)
            assertEquals(1000.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `non-target strategy loss never activates continuous recovery and unrelated signal cannot steal active ownership`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        try {
            val repo = BetManagerRepository(context, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 1000.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.USE_STRATEGY_RULES,
                    continuousRecoveryPinkAbove10x = true
                ).normalized()
            )
            // Only non-target Blue strategy first
            repo.saveCustomStrategy(buildBlueStrategy())

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "20.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)
            var currentRibbon = listOf(4.10, 5.20)
            var currentAutoTarget = 3.0
            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                screenMapProvider = { snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget, autoCashOutTarget = currentAutoTarget) }
            }

            // Use cashOutTarget=3.0 so 2.20x (Purple) is a LOSS on non-target Blue strategy
            repo.saveConfig(repo.getConfig().copy(cashOutTarget = 3.0).normalized())
            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            suspend fun pushRibbon(ribbon: List<Double>) {
                testScheduler.advanceTimeBy(4000L)
                currentRibbon = ribbon
                engine.handleScreenEvent(snapshot(testScheduler.currentTime, ribbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget, autoCashOutTarget = currentAutoTarget))
                testScheduler.advanceUntilIdle()
            }
            engine.start()
            runCurrent()
            awaitEngineReady(engine, 1000.0, testScheduler)

            // Blue signal 1.35x -> bets 1000
            pushRibbon(listOf(1.35, 4.10, 5.20))
            assertEquals(listOf("1000.00"), platform.setTextHistory)

            // Loss at Purple 2.20x (< 3.0x target!) -> Blue does NOT match 2.20x AND MUST NOT activate continuous recovery!
            pushRibbon(listOf(2.20, 1.35, 4.10))
            assertFalse("Non-target Blue loss must NOT activate continuous recovery", engine.state.value.isContinuousRecoveryActive)
            assertNull(engine.state.value.continuousRecoveryStrategyId)
            assertEquals(2000.0, engine.state.value.currentStake, 0.01)

            // Reset cleanly, add Pink Strategy alongside Blue Strategy, and verify Pink keeps ownership when Blue also matches during recovery
            engine.resetForNewSession()
            runCurrent()
            repo.saveConfig(repo.getConfig().copy(cashOutTarget = 2.0).normalized())
            currentAutoTarget = 2.0
            repo.saveCustomStrategy(buildPinkStrategy())
            engine.syncStakeWithConfig(resetProgression = true)
            runCurrent()
            platform.setTextHistory.clear()
            platform.currentStakeText = "20.00"
            currentRibbon = listOf(4.50, 5.50)
            engine.start()
            runCurrent()
            awaitEngineReady(engine, 1000.0, testScheduler)

            // Pink triggers (12.00x) -> bets 1000
            pushRibbon(listOf(12.00, 4.50, 5.50))
            assertEquals(listOf("1000.00"), platform.setTextHistory)

            // Loss at 1.30x (which ALSO matches Blue strategy!) -> Pink MUST retain ownership and double to 2000
            pushRibbon(listOf(1.30, 12.00, 4.50))
            assertTrue(engine.state.value.isContinuousRecoveryActive)
            assertEquals(ContinuousRecoveryStrategyId.PINK_STRATEGY, engine.state.value.continuousRecoveryStrategyId)
            assertEquals(2000.0, engine.state.value.currentStake, 0.01)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `unconfirmed bet never activates continuous recovery and stopAfterLosses or toggle OFF clears ownership cleanly`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        try {
            val repo = BetManagerRepository(context, db.betManagerDao())
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 1000.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 2,
                    bettingMode = BettingMode.USE_STRATEGY_RULES,
                    continuousRecoveryPinkAbove10x = true
                ).normalized()
            )
            repo.saveCustomStrategy(buildPinkStrategy())

            val stakeTarget = UiTarget("stake", RectBounds(140, 1120, 380, 1200), text = "20.00", isEditable = true, isClickable = true)
            val betTarget = UiTarget("bet_btn", RectBounds(520, 1100, 980, 1240), text = "Bet", isClickable = true)
            var currentRibbon = listOf(1.50, 2.50)
            val platform = FakeRecoveryPlatform(clockMs = { testScheduler.currentTime }).apply {
                focusedTarget = stakeTarget
                confirmOnPoll = false // First attempt unconfirmed!
                screenMapProvider = { snapshot(testScheduler.currentTime, currentRibbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget) }
            }

            val engine = createEngineWithPlatform(repo, testScheduler, platform)
            suspend fun pushRibbon(ribbon: List<Double>) {
                testScheduler.advanceTimeBy(4000L)
                currentRibbon = ribbon
                engine.handleScreenEvent(snapshot(testScheduler.currentTime, ribbon, GamePhase.BETTING_OPEN, stakeTarget, betTarget))
                testScheduler.advanceUntilIdle()
            }
            engine.start()
            runCurrent()
            awaitEngineReady(engine, 1000.0, testScheduler)

            // Pink signal 12.00x with confirmOnPoll=false -> TAP_UNCERTAIN holds same-round lock without confirming bet
            pushRibbon(listOf(12.00, 1.50, 2.50))
            assertTrue(engine.hasActiveBetLock())
            assertFalse(engine.state.value.isContinuousRecoveryActive)

            // Crash 1.20x after unconfirmed bet -> MUST NOT activate continuous recovery or double!
            pushRibbon(listOf(1.20, 12.00, 1.50))
            assertFalse(engine.state.value.isContinuousRecoveryActive)
            assertEquals(1000.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)

            // Now enable confirmation, trigger Pink 13.00x, lose twice -> hits stopAfterLosses=2 -> stops and clears owner
            platform.confirmOnPoll = true
            pushRibbon(listOf(13.00, 1.20, 12.00))
            assertTrue(engine.hasActiveBetLock())

            // Loss #1 (1.10x) -> activates continuous recovery & holds 2000 waiting for fresh Pink signal
            pushRibbon(listOf(1.10, 13.00, 1.20))
            assertTrue(engine.state.value.isContinuousRecoveryActive)
            assertEquals(2000.0, engine.state.value.currentStake, 0.01)

            // Fresh Pink signal (14.20x) -> places 2000 recovery bet
            pushRibbon(listOf(14.20, 1.10, 13.00))
            assertTrue(engine.hasActiveBetLock())

            // Loss #2 (1.30x) -> reaches stopAfterLosses=2 -> stops engine and clears continuous recovery
            pushRibbon(listOf(1.30, 14.20, 1.10))
            assertFalse(engine.state.value.isRunning)
            assertFalse(engine.state.value.isContinuousRecoveryActive)
            assertNull(engine.state.value.continuousRecoveryStrategyId)
            assertEquals(1000.0, engine.state.value.currentStake, 0.01)

            // Restart, activate Pink continuous recovery, then toggle OFF via config sync -> clears ownership without wiping progression settings
            engine.start()
            runCurrent()
            awaitEngineReady(engine, 1000.0, testScheduler)
            pushRibbon(listOf(14.00, 1.30, 14.20))
            pushRibbon(listOf(1.15, 14.00, 1.30))
            assertTrue(engine.state.value.isContinuousRecoveryActive)

            repo.saveConfig(repo.getConfig().copy(continuousRecoveryPinkAbove10x = false))
            engine.syncStakeWithConfig(resetProgression = false)
            runCurrent()
            assertFalse(engine.state.value.continuousRecoveryEnabled)
            assertFalse(engine.state.value.isContinuousRecoveryActive)
            assertNull(engine.state.value.continuousRecoveryStrategyId)
            assertEquals(1000.0, repo.getConfig().baseStake, 0.01)
            assertEquals(2, repo.getConfig().stopAfterLosses)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `SimpleSettingsScreen renders and toggles Continuous Recovery switch`() {
        var latestToggle: Boolean? = null
        composeTestRule.setContent {
            BetManagerTheme {
                SimpleSettingsScreen(
                    config = StrategyConfig(continuousRecoveryPinkAbove10x = false),
                    onToggleContinuousRecovery = { latestToggle = it }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNode(hasScrollAction())
            .performScrollToNode(hasTestTag("continuous_recovery_toggle"))
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Continuous Recovery — Pink & Above 10x")
            .assertIsDisplayed()
        composeTestRule.onNodeWithTag("continuous_recovery_toggle")
            .assertIsOff()
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("continuous_recovery_toggle").assertIsOn()
        assertEquals(true, latestToggle)
    }
}
