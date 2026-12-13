package com.example

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.engine.AutomationEngine
import com.example.data.engine.BetSequence
import com.example.data.engine.StrategyDecision
import com.example.data.local.BetManagerDatabase
import com.example.data.local.BetManagerRepository
import com.example.data.model.AfterLossMode
import com.example.data.model.BettingMode
import com.example.data.model.ColorMatchDirection
import com.example.data.model.CrashColorCategory
import com.example.data.model.CustomPatternStrategy
import com.example.data.model.GameRecoveryState
import com.example.data.model.NotificationSettings
import com.example.data.model.StrategyConfig
import com.example.data.model.StrategyGroup
import com.example.data.model.StrategyMode
import com.example.service.AccessibilityController
import com.example.service.AlarmAudioController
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
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BetManagerFixesVerificationTest {

    @After
    fun tearDown() {
        AlarmAudioController.stopAlarm()
        AlarmAudioController.clearSnooze()
    }

    private class ScriptedPlatform(
        private val clockMs: () -> Long,
        private val screenQueueProvider: () -> ScreenMap
    ) : DriverPlatform {
        override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
        override val preferRealTouchGesture: Boolean = true

        var focusedTarget: UiTarget? = null
        var currentStakeText: String? = null
        var openUrlCalls = mutableListOf<Pair<String, String>>()
        val tapCoordinates = mutableListOf<Pair<Float, Float>>()
        val setTextHistory = mutableListOf<String>()
        var onTapDispatched: ((Float, Float) -> Unit)? = null

        override fun currentTimeMs(): Long = clockMs()

        override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)

        override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
            val base = screenQueueProvider()
            val syncedStake = base.stakeField?.let { f ->
                currentStakeText?.let { f.copy(text = it) } ?: f
            }
            return base.copy(stakeField = syncedStake)
        }

        override fun findNode(query: String, editableOnly: Boolean): UiTarget? =
            screenQueueProvider().stakeField?.let { f ->
                currentStakeText?.let { f.copy(text = it) } ?: f
            }

        override fun findFocusedInput(): UiTarget? = focusedTarget
        override fun hasImeWindow(): Boolean = false

        override fun performNodeClick(nodeId: String): Boolean {
            onTapDispatched?.invoke(0f, 0f)
            return true
        }

        override fun performSetText(nodeId: String, text: String): Boolean {
            setTextHistory += text
            currentStakeText = text
            focusedTarget = focusedTarget?.copy(text = text)
            return true
        }

        override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
            tapCoordinates += x to y
            onTapDispatched?.invoke(x, y)
            return true
        }

        override fun performGlobalBack(): Boolean = true

        override fun openUrlInPackage(url: String, packageName: String): Boolean {
            openUrlCalls += url to packageName
            return true
        }
    }

    private fun createEnv(
        context: Application,
        scheduler: TestCoroutineScheduler,
        platform: DriverPlatform
    ): Triple<BetManagerDatabase, BetManagerRepository, AutomationEngine> {
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        val repo = BetManagerRepository(context, db.betManagerDao())
        val dispatcher = StandardTestDispatcher(scheduler)
        val engine = AutomationEngine(
            repo,
            CoroutineScope(SupervisorJob() + dispatcher),
            elapsedRealtimeProvider = { scheduler.currentTime }
        )
        engine.attachExitAlarmContext(context)
        engine.attachAccessibility(
            AutoTouchDriver(platform),
            ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { scheduler.currentTime })
        )
        return Triple(db, repo, engine)
    }

    private suspend fun awaitRunningAndBaseline(engine: AutomationEngine, scheduler: TestCoroutineScheduler) {
        val deadline = System.currentTimeMillis() + 3000L
        while (!engine.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
            scheduler.advanceUntilIdle()
        }
        scheduler.advanceUntilIdle()
    }

    @Test
    fun `stage out into IN_FLIGHT without cancel cashout or deduction is not confirmed and preserves recovery`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "100.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)

        var pollMap = ScreenMap(
            timestampMs = testScheduler.currentTime,
            packageName = "com.android.chrome",
            phase = GamePhase.BETTING_OPEN,
            balance = 5000.0,
            ribbonMultipliers = listOf(1.40, 2.20),
            stakeField = stakeTarget,
            betButton = betTarget
        )
        var scanMode: () -> ScreenMap = { pollMap }
        val platform = ScriptedPlatform(clockMs = { testScheduler.currentTime }) { scanMode() }.apply {
            focusedTarget = stakeTarget
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 100.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )
            // Seed active recovery progression (1 loss -> stake 200)
            repo.saveSessionProgression(200.0, 1, 100.0)

            engine.start()
            runCurrent()
            awaitRunningAndBaseline(engine, testScheduler)
            assertEquals(200.0, engine.state.value.currentStake, 0.01)

            // Confirm polls see IN_FLIGHT ("stage out"), NO cancel button, NO cashout button, NO balance drop
            var betPhaseConfirmPolls = 0
            val confirmInFlightNoBet = ScreenMap(
                timestampMs = 5000L,
                packageName = "com.android.chrome",
                phase = GamePhase.IN_FLIGHT,
                balance = 5000.0,
                liveMultiplier = 1.05,
                ribbonMultipliers = listOf(1.20, 1.40, 2.20),
                stakeField = stakeTarget,
                betButton = null,
                cancelButton = null,
                cashOutButton = null
            )
            scanMode = {
                if (betPhaseConfirmPolls++ == 0) {
                    pollMap.copy(
                        timestampMs = testScheduler.currentTime,
                        ribbonMultipliers = listOf(1.20, 1.40, 2.20)
                    )
                } else {
                    confirmInFlightNoBet.copy(timestampMs = testScheduler.currentTime)
                }
            }

            testScheduler.advanceTimeBy(4000L)
            engine.handleScreenEvent(
                pollMap.copy(
                    timestampMs = testScheduler.currentTime,
                    ribbonMultipliers = listOf(1.20, 1.40, 2.20)
                )
            )
            testScheduler.advanceUntilIdle()

            // Stage out preserves unconfirmed attempt as pending settlement
            assertTrue(engine.hasActiveBetLock())
            assertEquals(200.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertTrue(engine.state.value.statusLine.contains("stage out", ignoreCase = true) ||
                engine.state.value.statusLine.contains("timed out", ignoreCase = true) ||
                engine.state.value.statusLine.contains("not confirmed", ignoreCase = true))

            // When that flight later crashes above 2.00x (e.g. 3.50x), NO bet existed -> must NEVER count as win or reset recovery!
            scanMode = {
                pollMap.copy(
                    timestampMs = testScheduler.currentTime,
                    ribbonMultipliers = listOf(3.50, 1.20, 1.40)
                )
            }
            testScheduler.advanceTimeBy(4000L)
            engine.handleScreenEvent(
                confirmInFlightNoBet.copy(
                    timestampMs = testScheduler.currentTime,
                    phase = GamePhase.BETTING_OPEN,
                    betButton = betTarget,
                    ribbonMultipliers = listOf(3.50, 1.20, 1.40)
                )
            )
            testScheduler.advanceUntilIdle()

            assertEquals(200.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `confirmed bet with autoCashOut OFF and no cashout does not falsely win on high crash and keeps recovery`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "100.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(1.40, 1.50)
        var confirmedPoll = false
        val platform = ScriptedPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = if (confirmedPoll) 4900.0 else 5000.0,
                ribbonMultipliers = currentRibbon,
                stakeField = stakeTarget,
                betButton = if (confirmedPoll || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (confirmedPoll) cancelTarget else null,
                autoCashOutState = SwitchState.OFF
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { _, _ -> confirmedPoll = true }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 100.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.BET_EVERY_ROUND,
                    gameAutoCashOutEnabled = true,
                    gameAutoCashOutTarget = 2.0
                ).normalized()
            )

            engine.start()
            runCurrent()
            awaitRunningAndBaseline(engine, testScheduler)

            // Open betting window after baseline -> places 100 and confirms via cancelButton with SwitchState.OFF
            currentPhase = GamePhase.BETTING_OPEN
            currentRibbon = listOf(1.30, 1.40, 1.50)
            testScheduler.advanceTimeBy(4000L)
            engine.handleScreenEvent(
                ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    phase = GamePhase.BETTING_OPEN,
                    balance = 5000.0,
                    ribbonMultipliers = currentRibbon,
                    stakeField = stakeTarget,
                    betButton = betTarget,
                    autoCashOutState = SwitchState.OFF
                )
            )
            testScheduler.advanceUntilIdle()
            assertTrue(engine.hasActiveBetLock())

            // Round finishes at 3.20x with NO cashout banner/multiplier and autoCashOutState=OFF -> MUST settle as LOSS & double to 200!
            confirmedPoll = false
            currentRibbon = listOf(3.20, 1.30, 1.40)
            testScheduler.advanceTimeBy(4000L)
            engine.handleScreenEvent(
                ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    phase = GamePhase.BETTING_OPEN,
                    balance = 4900.0,
                    ribbonMultipliers = currentRibbon,
                    stakeField = stakeTarget,
                    betButton = betTarget,
                    autoCashOutState = SwitchState.OFF
                )
            )
            testScheduler.advanceUntilIdle()

            assertEquals(200.0, engine.state.value.currentStake, 0.01)
            assertEquals(1, engine.state.value.consecutiveLosses)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `daily profit target and daily loss limit stop automation immediately`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "100.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(1.50, 2.00)
        var betAccepted = false
        var currentLastCrash: Double? = null
        var currentWinBanner: Double? = null
        var currentCashedOutMult: Double? = null
        var currentAutoState = SwitchState.ON
        var currentAutoTarget: Double? = 2.0
        val platform = ScriptedPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                lastCrashMultiplier = currentLastCrash,
                winBannerAmount = currentWinBanner,
                cashedOutMultiplier = currentCashedOutMult,
                ribbonMultipliers = currentRibbon,
                autoCashOutState = currentAutoState,
                autoCashOutTarget = currentAutoTarget,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { _, _ -> betAccepted = true }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 100.0,
                    cashOutTarget = 2.0,
                    dailyProfitTarget = 100.0,
                    dailyLossLimit = 500.0,
                    bettingMode = BettingMode.BET_EVERY_ROUND,
                    gameAutoCashOutEnabled = true,
                    gameAutoCashOutTarget = 2.0
                ).normalized()
            )

            engine.start()
            runCurrent()
            awaitRunningAndBaseline(engine, testScheduler)

            // Trigger 1 bet
            currentPhase = GamePhase.BETTING_OPEN
            currentRibbon = listOf(1.30, 1.50, 2.00)
            testScheduler.advanceTimeBy(4000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertTrue(engine.hasActiveBetLock())

            // Win at 2.50x (+100 profit) -> reaches dailyProfitTarget=100 -> must STOP automation immediately!
            betAccepted = false
            currentPhase = GamePhase.CRASHED
            currentLastCrash = 2.50
            currentWinBanner = 200.0
            currentCashedOutMult = 2.0
            currentRibbon = listOf(2.50, 1.30, 1.50)
            testScheduler.advanceTimeBy(4000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertFalse("Automation must stop immediately when daily profit target is reached", engine.state.value.isRunning)
            assertTrue(engine.state.value.statusLine.contains("daily profit target", ignoreCase = true))

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `hand separation disables cashout scan bounds by default and avoids bet panel fallback`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val platform = ScriptedPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(timestampMs = testScheduler.currentTime, packageName = "com.android.chrome")
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            assertFalse("Timed Auto Cashout must default OFF", StrategyConfig().timedAutoCashOutEnabled)
            assertNull(engine.activeCashOutScanBounds())

            // Verify AccessibilityController keeps BET panel focus and CASHOUT panel focus completely independent
            val nodes = listOf(
                ScannedNode("b1", UiTarget("b1", RectBounds(100, 820, 400, 920), text = "Bet", isClickable = true, isEnabled = true, isVisible = true), parentId = null, treeOrder = 0),
                ScannedNode("c1", UiTarget("c1", RectBounds(550, 820, 950, 920), text = "Cash Out 200", isClickable = true, isEnabled = true, isVisible = true), parentId = null, treeOrder = 1),
                ScannedNode("s1", UiTarget("s1", RectBounds(100, 760, 400, 810), text = "100.00", isEditable = true, isVisible = true), parentId = null, treeOrder = 2),
                ScannedNode("b2", UiTarget("b2", RectBounds(100, 1020, 400, 1120), text = "Bet", isClickable = true, isEnabled = true, isVisible = true), parentId = null, treeOrder = 3),
                ScannedNode("c2", UiTarget("c2", RectBounds(550, 1020, 950, 1120), text = "Cash Out 200", isClickable = true, isEnabled = true, isVisible = true), parentId = null, treeOrder = 4),
                ScannedNode("m1", UiTarget("m1", RectBounds(300, 400, 700, 500), text = "1.85x", isVisible = true), parentId = null, treeOrder = 5)
            )
            val mapped = AccessibilityController.scanNodes(
                packageName = "com.android.chrome",
                nodes = nodes,
                preferredBetPanelBounds = RectBounds(100, 1020, 400, 1120),
                preferredCashOutPanelBounds = RectBounds(550, 820, 950, 920)
            )
            assertEquals("b2", mapped.betButton?.nodeId)
            assertEquals("c1", mapped.cashOutButton?.nodeId)
        } finally {
            db.close()
        }
    }

    @Test
    fun `accidental game exit rings alarm even when other alarms and notifications are OFF and leaves recovery active`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "100.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)

        var currentMap = ScreenMap(
            timestampMs = 1000L,
            packageName = "com.android.chrome",
            platformHost = "betpawa.co.tz",
            siteUrl = "betpawa.co.tz",
            fullUrl = "https://www.betpawa.co.tz/casino/aviator",
            gameName = "Aviator",
            detectedGameId = "aviator",
            phase = GamePhase.BETTING_OPEN,
            ribbonMultipliers = listOf(1.50, 2.00),
            stakeField = stakeTarget,
            betButton = betTarget
        )
        val platform = ScriptedPlatform(clockMs = { testScheduler.currentTime }) {
            currentMap.copy(timestampMs = testScheduler.currentTime)
        }.apply {
            focusedTarget = stakeTarget
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            // Disable all regular notifications, alarms, sound, vibration + enable snooze
            repo.saveNotificationSettings(
                NotificationSettings(
                    highPriorityAlarmEnabled = false,
                    approachingEnabled = false,
                    reachedEnabled = false,
                    soundEnabled = false,
                    vibrationEnabled = false,
                    alarmVibrationPattern = "NONE"
                )
            )
            AlarmAudioController.snoozeAlarm(60, System.currentTimeMillis())
            repo.setGameExitAlarmEnabled(true)

            engine.start()
            runCurrent()
            awaitRunningAndBaseline(engine, testScheduler)
            assertFalse(AlarmAudioController.isAlarmRinging.value)

            // Suddenly exit Aviator to the BetPawa platform lobby while still in platform
            currentMap = ScreenMap(
                timestampMs = 5000L,
                packageName = "com.android.chrome",
                platformHost = "betpawa.co.tz",
                siteUrl = "betpawa.co.tz",
                fullUrl = "https://www.betpawa.co.tz/casino",
                gameName = "Aviator",
                platformScreenType = PlatformScreenType.GAME_LOBBY,
                visibleTexts = listOf("Casino", "Lobby", "Games"),
                phase = GamePhase.UNKNOWN
            )
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(currentMap.copy(timestampMs = testScheduler.currentTime))
            testScheduler.advanceUntilIdle()

            // Separate Game Exit Alarm MUST ring even though highPriorityAlarmEnabled=false & snoozed!
            assertTrue("Exit alarm must ring when out of game in platform", AlarmAudioController.isAlarmRinging.value)
            assertTrue(engine.state.value.isAlarmActive)
            assertTrue(engine.state.value.activeAlarmTitle.orEmpty().contains("Left game screen"))

            // And GameSessionRecoveryManager passively stays GAME_MISSING without opening URLs or forcing return
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(currentMap.copy(timestampMs = testScheduler.currentTime))
            testScheduler.advanceUntilIdle()
            assertEquals(GameRecoveryState.GAME_MISSING, engine.state.value.recoveryState)
            assertTrue("Engine must never relaunch URLs automatically", platform.openUrlCalls.isEmpty())

            // Returning back to Aviator cleanly silences the exit alarm automatically
            currentMap = ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                platformHost = "betpawa.co.tz",
                siteUrl = "betpawa.co.tz",
                fullUrl = "https://www.betpawa.co.tz/casino/aviator",
                gameName = "Aviator",
                detectedGameId = "aviator",
                phase = GamePhase.BETTING_OPEN,
                ribbonMultipliers = listOf(1.60, 1.50, 2.00),
                stakeField = stakeTarget,
                betButton = betTarget
            )
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(currentMap.copy(timestampMs = testScheduler.currentTime))
            testScheduler.advanceUntilIdle()
            assertFalse("Returning to active game should clear the exit alarm", AlarmAudioController.isAlarmRinging.value)

            // When toggle is OFF, exiting game does NOT ring alarm
            repo.setGameExitAlarmEnabled(false)
            engine.notifyGameExitAlarmToggled(false)
            currentMap = ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                platformHost = "betpawa.co.tz",
                siteUrl = "betpawa.co.tz",
                fullUrl = "https://www.betpawa.co.tz/casino",
                gameName = "Aviator",
                platformScreenType = PlatformScreenType.GAME_LOBBY,
                phase = GamePhase.UNKNOWN
            )
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(currentMap.copy(timestampMs = testScheduler.currentTime))
            testScheduler.advanceUntilIdle()
            assertFalse("Toggle OFF must prevent game exit alarm", AlarmAudioController.isAlarmRinging.value)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `reused bet_button id showing Cancel or compound Cancel text is detected as cancelButton and never betButton`() {
        // 1) Same viewId="bet_button" with label switched to "Cancel 100.00 TZS"
        val reusedIdNodes = listOf(
            ScannedNode(
                id = "s1",
                target = UiTarget("s1", RectBounds(100, 1000, 340, 1080), text = "100.00", isEditable = true, isVisible = true),
                treeOrder = 0
            ),
            ScannedNode(
                id = "bet_button",
                target = UiTarget(
                    nodeId = "bet_button",
                    viewId = "bet_button",
                    bounds = RectBounds(500, 980, 960, 1120),
                    text = "Cancel 100.00 TZS",
                    className = "android.widget.Button",
                    isClickable = true,
                    isEnabled = true,
                    isVisible = true
                ),
                treeOrder = 1
            )
        )
        val mapped1 = AccessibilityController.scanNodes("com.android.chrome", reusedIdNodes)
        assertNull("Cancel button reusing bet_button viewId must NEVER be classified as betButton", mapped1.betButton)
        assertEquals("bet_button", mapped1.cancelButton?.nodeId)

        // 2) Compound <button viewId="bet_button" text=""> with child labels "Cancel" + "100.00 TZS"
        val compoundCancelNodes = listOf(
            ScannedNode(
                id = "s1",
                target = UiTarget("s1", RectBounds(100, 1000, 340, 1080), text = "100.00", isEditable = true, isVisible = true),
                treeOrder = 0
            ),
            ScannedNode(
                id = "btn_parent",
                target = UiTarget(
                    nodeId = "btn_parent",
                    viewId = "bet_button",
                    bounds = RectBounds(500, 980, 960, 1120),
                    text = "",
                    className = "android.widget.Button",
                    isClickable = true,
                    isEnabled = true,
                    isVisible = true
                ),
                treeOrder = 1
            ),
            ScannedNode(
                id = "child_lbl",
                target = UiTarget("child_lbl", RectBounds(620, 1000, 840, 1040), text = "Cancel", isVisible = true),
                parentId = "btn_parent",
                treeOrder = 2
            ),
            ScannedNode(
                id = "child_amt",
                target = UiTarget("child_amt", RectBounds(620, 1045, 840, 1090), text = "100.00 TZS", isVisible = true),
                parentId = "btn_parent",
                treeOrder = 3
            )
        )
        val mapped2 = AccessibilityController.scanNodes("com.android.chrome", compoundCancelNodes)
        assertNull("Compound Cancel button reusing bet_button viewId must NEVER be classified as betButton", mapped2.betButton)
        assertEquals("btn_parent", mapped2.cancelButton?.nodeId)
    }

    @Test
    fun `bet tap in BETTING_OPEN never re-taps Cancel or re-bets on stale or delayed scans in same round`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "100.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(1.40, 1.50)
        val platform = ScriptedPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                ribbonMultipliers = currentRibbon,
                stakeField = stakeTarget,
                betButton = if (currentPhase == GamePhase.BETTING_OPEN) betTarget else null,
                cancelButton = null
            )
        }.apply {
            focusedTarget = stakeTarget
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 100.0,
                    cashOutTarget = 2.0,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )

            engine.start()
            runCurrent()
            awaitRunningAndBaseline(engine, testScheduler)

            // Open betting window; confirm polls fail to expose Cancel within window, simulating slow DOM update
            currentPhase = GamePhase.BETTING_OPEN
            currentRibbon = listOf(1.30, 1.40, 1.50)
            testScheduler.advanceTimeBy(4000L)
            val preTapTimestamp = testScheduler.currentTime
            engine.handleScreenEvent(
                ScreenMap(
                    timestampMs = preTapTimestamp,
                    packageName = "com.android.chrome",
                    phase = GamePhase.BETTING_OPEN,
                    ribbonMultipliers = currentRibbon,
                    stakeField = stakeTarget,
                    betButton = betTarget
                )
            )
            testScheduler.advanceUntilIdle()
            assertEquals("Initial bet should dispatch exactly ONE tap", 1, platform.tapCoordinates.size)

            // Stale pre-tap scan OR follow-up scan in the exact same BETTING_OPEN round must NEVER tap again (no unbet/re-bet!)
            engine.handleScreenEvent(
                ScreenMap(
                    timestampMs = preTapTimestamp,
                    packageName = "com.android.chrome",
                    phase = GamePhase.BETTING_OPEN,
                    ribbonMultipliers = currentRibbon,
                    stakeField = stakeTarget,
                    betButton = betTarget
                )
            )
            testScheduler.advanceTimeBy(500L)
            engine.handleScreenEvent(
                ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    phase = GamePhase.BETTING_OPEN,
                    ribbonMultipliers = currentRibbon,
                    stakeField = stakeTarget,
                    betButton = betTarget
                )
            )
            testScheduler.advanceUntilIdle()
            assertEquals("Same BETTING_OPEN round must not double-tap/unbet", 1, platform.tapCoordinates.size)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `pending unverified bet allows new bet in distinct new round, preserves pending record, and blocks same-round duplicate`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "20.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(1.50, 2.00)
        var betAcceptedInRound = false
        var autoConfirmTap = false // First bet simulates slow DOM -> TAP_UNCERTAIN; later bet confirms cleanly
        var currentWinBanner: Double? = null
        var currentCashOutMult: Double? = null
        val platform = ScriptedPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                ribbonMultipliers = currentRibbon,
                winBannerAmount = currentWinBanner,
                cashedOutMultiplier = currentCashOutMult,
                stakeField = stakeTarget,
                betButton = if (betAcceptedInRound || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAcceptedInRound) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { _, _ ->
                if (autoConfirmTap) {
                    betAcceptedInRound = true
                }
            }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 20.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )

            engine.start()
            runCurrent()
            awaitRunningAndBaseline(engine, testScheduler)

            // Round 1 opens; tap succeeds but confirmation times out -> TAP_UNCERTAIN (pending settlement)
            currentPhase = GamePhase.BETTING_OPEN
            currentRibbon = listOf(1.30, 1.50, 2.00)
            testScheduler.advanceTimeBy(4000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals("Round 1 should tap exactly once", 1, platform.tapCoordinates.size)
            assertTrue(engine.hasActiveBetLock())

            // Same Round 1 repeated BETTING_OPEN scan and manual BET HAND tap must BOTH stay blocked
            testScheduler.advanceTimeBy(500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            var sameRoundManualResult: Boolean? = null
            engine.triggerManualHandBet { ok, _ -> sameRoundManualResult = ok }
            testScheduler.advanceUntilIdle()
            assertFalse("Manual BET HAND must remain blocked in same unverified round", sameRoundManualResult ?: true)
            assertEquals("Same round must never tap twice", 1, platform.tapCoordinates.size)

            // Round 1 ends (IN_FLIGHT -> BETTING_OPEN) WITHOUT crash multiplier readout -> distinct Round 2 opens
            currentPhase = GamePhase.IN_FLIGHT
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            autoConfirmTap = true
            betAcceptedInRound = false
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(2000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            // Round 2 MUST place a bet despite Round 1 still pending settlement
            assertEquals("New distinct round must place Bet #2 while Round 1 is pending", 2, platform.tapCoordinates.size)
            assertEquals(20.0, engine.state.value.currentStake, 0.01)
            assertEquals(0, engine.state.value.consecutiveLosses)

            // Delayed Round 1 win banner arrives while Round 2 has not flown yet -> settles Round 1 (+30.0) without discarding or disturbing Round 2
            currentWinBanner = 50.0
            currentCashOutMult = 2.50
            testScheduler.advanceTimeBy(500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(30.0, repo.getTodayProfit(), 0.01)
            assertTrue("Round 2 active bet must still remain locked", engine.hasActiveBetLock())

            // Round 3 with manual BET HAND while another pending bet exists must also succeed after round ends
            betAcceptedInRound = false
            currentWinBanner = null
            currentCashOutMult = null
            currentPhase = GamePhase.IN_FLIGHT
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            // Round 2 becomes unverified pending too; pause auto-bet or test manual BET HAND on Round 3
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 20.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    bettingMode = BettingMode.USE_STRATEGY_RULES
                ).normalized()
            )
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(2000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertTrue("Pending bet lock from Round 2 should still exist", engine.hasActiveBetLock())

            var manualNewRoundOk = false
            engine.triggerManualHandBet { ok, _ -> manualNewRoundOk = ok }
            testScheduler.advanceUntilIdle()
            assertTrue("Manual BET HAND must succeed in valid new Round 3 even with pending settlement", manualNewRoundOk)
            assertEquals(3, platform.tapCoordinates.size)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `BetSequence enforces 4000ms pre-tap preparation budget while keeping confirmation window separate`() = runTest {
        assertEquals(4000L, BetSequence.BUDGET_MS)

        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var confirmAfterPolls = 4
        var scanCounter = 0
        var artificialScanCostMs = 0L
        var tappedCount = 0

        val platform = object : DriverPlatform {
            override val ownPackageName = "com.aistudio.betmanager.rtxpvw"
            override val preferRealTouchGesture = true
            override fun currentTimeMs(): Long = testScheduler.currentTime
            override fun scanScreen(): ScreenMap = scanScreenWithPanel(null)
            override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap {
                if (artificialScanCostMs > 0L) {
                    testScheduler.advanceTimeBy(artificialScanCostMs)
                }
                scanCounter++
                val confirmed = tappedCount > 0 && confirmAfterPolls-- <= 0
                return ScreenMap(
                    timestampMs = testScheduler.currentTime,
                    packageName = "com.android.chrome",
                    phase = GamePhase.BETTING_OPEN,
                    stakeField = stakeTarget.copy(text = "20.00"),
                    betButton = if (confirmed) null else betTarget,
                    cancelButton = if (confirmed) cancelTarget else null
                )
            }
            override fun findNode(query: String, editableOnly: Boolean): UiTarget? = stakeTarget
            override fun findFocusedInput(): UiTarget? = stakeTarget
            override fun hasImeWindow(): Boolean = false
            override fun performNodeClick(nodeId: String): Boolean = true
            override fun performSetText(nodeId: String, text: String): Boolean = true
            override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
                tappedCount++
                return true
            }
            override fun performGlobalBack(): Boolean = true
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
        val seq = BetSequence(AutoTouchDriver(platform), scheduler, timeProvider = { testScheduler.currentTime })

        // Case 1: Pre-tap preparation exceeds 4000ms (simulated slow initial scan) -> MUST abort before tapping
        artificialScanCostMs = 4050L
        val abortedRes = seq.execute(
            config = StrategyConfig(baseStake = 20.0),
            stake = 20.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(true, "Test", "ok")
        )
        assertFalse("Pre-tap prep >= 4000ms must abort before tap", abortedRes.tapDispatched)
        assertTrue(abortedRes.reason.contains("budget", ignoreCase = true))
        assertEquals(0, tappedCount)

        // Case 2: Pre-tap preparation finishes within 4000ms (3600ms) -> tap dispatches, and separate confirmation window still runs past 4000ms total
        artificialScanCostMs = 3600L
        confirmAfterPolls = 3 // confirmation polls take additional virtual ms beyond the 4000ms mark
        val successRes = seq.execute(
            config = StrategyConfig(baseStake = 20.0),
            stake = 20.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(true, "Test", "ok")
        )
        assertTrue("Tap within 4000ms prep budget should dispatch", successRes.tapDispatched)
        assertTrue("Separate post-tap confirmation window must complete past 4000ms total elapsed", successRes.confirmed)
        assertEquals("Must tap Bet at most ONCE without duplicate retries", 1, tappedCount)
    }

    @Test
    fun `v3 strategy cycle with UNREADABLE switch monitors signals doubles strictly on signals and resets on win`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(3.10, 4.20)
        var currentWinBanner: Double? = null
        var currentCashOutMult: Double? = null
        var currentBalance = 5000.0
        var betAccepted = false
        val platform = ScriptedPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = currentBalance,
                ribbonMultipliers = currentRibbon,
                winBannerAmount = currentWinBanner,
                cashedOutMultiplier = currentCashOutMult,
                autoCashOutState = SwitchState.UNREADABLE,
                autoCashOutTarget = null,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { x, _ ->
                if (x >= 450f && currentPhase == GamePhase.BETTING_OPEN) {
                    betAccepted = true
                    currentBalance -= (currentStakeText?.toDoubleOrNull() ?: 100.0)
                }
            }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 100.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.USE_STRATEGY_RULES,
                    continuousRecoveryPinkAbove10x = false
                ).normalized()
            )
            repo.saveCustomStrategy(
                CustomPatternStrategy(
                    name = "Single Blue < 2x",
                    isEnabled = true,
                    strategyGroup = StrategyGroup.COLOR_SEQUENCE,
                    strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
                    colorMatchDirection = ColorMatchDirection.HORIZONTAL,
                    colorSequenceCsv = CrashColorCategory.Blue.name
                )
            )

            engine.start()
            runCurrent()
            awaitRunningAndBaseline(engine, testScheduler)

            suspend fun openRound(
                ribbon: List<Double>,
                winBanner: Double? = null,
                cashMult: Double? = null
            ) {
                betAccepted = false
                if (winBanner != null) {
                    currentBalance += winBanner
                }
                currentPhase = GamePhase.BETTING_OPEN
                currentRibbon = ribbon
                currentWinBanner = winBanner
                currentCashOutMult = cashMult
                testScheduler.advanceTimeBy(4000L)
                engine.handleScreenEvent(platform.scanScreen())
                testScheduler.advanceUntilIdle()
            }

            fun betTapCount(): Int = platform.tapCoordinates.count { it.first >= 450f }

            // 1. Baseline & non-signal passive round -> MUST monitor without betting (pre-edits stake to 100.00 early)
            openRound(listOf(3.10, 4.20))
            openRound(listOf(5.40, 3.10, 4.20))
            assertEquals(0, betTapCount())
            assertEquals(listOf("100.00"), platform.setTextHistory)
            assertEquals(100.0, engine.state.value.currentStake, 0.01)

            // 2. Qualifying Signal #1 (1.35x Blue) -> bets 100.00 once (already pre-edited)
            openRound(listOf(1.35, 5.40, 3.10))
            assertEquals(listOf("100.00"), platform.setTextHistory)
            assertEquals(1, betTapCount())

            // 3. Wins at 2.80x (> 2.00x) with UNREADABLE switch + verified cashout banner -> settles WIN, keeps 100.00, does NOT bet on passive Purple
            openRound(listOf(2.80, 1.35, 5.40), winBanner = 200.0, cashMult = 2.00)
            assertEquals(0, engine.state.value.consecutiveLosses)
            assertEquals(100.0, engine.state.value.currentStake, 0.01)
            assertEquals(listOf("100.00"), platform.setTextHistory)

            // 4. Qualifying Signal #2 (1.40x Blue) -> bets 100.00 once (stake field already 100.00 so no re-type, taps Bet once)
            openRound(listOf(1.40, 2.80, 1.35))
            assertEquals(2, betTapCount())
            assertEquals(listOf("100.00"), platform.setTextHistory)

            // 5. Loses at 1.22x (which also triggers Signal #3 immediately) -> doubles to 200.00 and bets 200.00 once
            openRound(listOf(1.22, 1.40, 2.80))
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(200.0, engine.state.value.currentStake, 0.01)
            assertEquals(3, betTapCount())
            assertEquals(listOf("100.00", "200.00"), platform.setTextHistory)

            // 6. Crashes at 2.60x (> 2.00x) with verified cashout banner -> settles WIN, resets to 100.00 (pre-edited), resumes monitoring without betting
            openRound(listOf(2.60, 1.22, 1.40), winBanner = 400.0, cashMult = 2.00)
            assertEquals(0, engine.state.value.consecutiveLosses)
            assertEquals(100.0, engine.state.value.currentStake, 0.01)
            assertEquals(3, betTapCount())

            // Passive round 3.90x -> still monitoring only, no bet placed (already pre-edited to 100.00)
            openRound(listOf(3.90, 2.60, 1.22))
            assertEquals(3, betTapCount())
            assertEquals(listOf("100.00", "200.00", "100.00"), platform.setTextHistory)

            // 7. Next Signal #3 (1.15x Blue) -> bets base stake 100.00 cleanly without re-editing
            openRound(listOf(1.15, 3.90, 2.60))
            assertEquals(4, betTapCount())
            assertEquals(listOf("100.00", "200.00", "100.00"), platform.setTextHistory)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `v3 strategy cycle with timed auto cashout settles early crash loss doubles stake and resets on timed cashout win`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)
        val cashTarget = UiTarget("cash_btn", RectBounds(500, 980, 960, 1120), text = "Cash Out", isClickable = true)

        var currentPhase = GamePhase.IN_FLIGHT
        var currentRibbon = listOf(3.00, 4.00)
        var currentLiveMult: Double? = null
        var currentCashOutMult: Double? = null
        var currentWinBanner: Double? = null
        var currentBalance = 5000.0
        var betAccepted = false
        val platform = ScriptedPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = currentBalance,
                liveMultiplier = currentLiveMult,
                ribbonMultipliers = currentRibbon,
                cashedOutMultiplier = currentCashOutMult,
                winBannerAmount = currentWinBanner,
                autoCashOutState = SwitchState.UNREADABLE,
                stakeField = stakeTarget,
                betButton = if (betAccepted || currentPhase != GamePhase.BETTING_OPEN) null else betTarget,
                cancelButton = if (betAccepted && currentPhase == GamePhase.BETTING_OPEN) cancelTarget else null,
                cashOutButton = if (currentPhase == GamePhase.IN_FLIGHT && betAccepted) cashTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { x, _ ->
                if (x >= 450f && currentPhase == GamePhase.BETTING_OPEN) {
                    betAccepted = true
                    currentBalance -= (currentStakeText?.toDoubleOrNull() ?: 50.0)
                }
            }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 50.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 4,
                    bettingMode = BettingMode.USE_STRATEGY_RULES,
                    timedAutoCashOutEnabled = true,
                    timedAutoCashOutSeconds = 5.0,
                    continuousRecoveryPinkAbove10x = false
                ).normalized()
            )
            repo.saveCustomStrategy(
                CustomPatternStrategy(
                    name = "Single Blue < 2x",
                    isEnabled = true,
                    strategyGroup = StrategyGroup.COLOR_SEQUENCE,
                    strategyMode = StrategyMode.STRATEGY_C_COLOR_PATTERNS,
                    colorMatchDirection = ColorMatchDirection.HORIZONTAL,
                    colorSequenceCsv = CrashColorCategory.Blue.name
                )
            )

            engine.start()
            runCurrent()
            awaitRunningAndBaseline(engine, testScheduler)

            // Baseline then Blue signal -> bets 50.00
            betAccepted = false
            currentPhase = GamePhase.BETTING_OPEN
            currentRibbon = listOf(3.00, 4.00)
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            currentRibbon = listOf(1.40, 3.00, 4.00)
            testScheduler.advanceTimeBy(4000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("50.00"), platform.setTextHistory)

            // Enters flight, crashes early at 1.45x before 5s timed cashout -> LOSS, doubles to 100.00
            currentPhase = GamePhase.IN_FLIGHT
            currentLiveMult = 1.10
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            runCurrent()

            betAccepted = false
            currentPhase = GamePhase.CRASHED
            currentLiveMult = null
            currentRibbon = listOf(1.45, 1.40, 3.00)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            runCurrent()
            assertEquals(1, engine.state.value.consecutiveLosses)
            assertEquals(100.0, engine.state.value.currentStake, 0.01)

            // 1.45x was Blue so next open round signals Bet #2 at 100.00
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("50.00", "100.00"), platform.setTextHistory)

            // Flight moves -> timed cashout fires after 5s -> win banner confirms 2.20x cashout -> resets to 50.00
            currentPhase = GamePhase.IN_FLIGHT
            currentLiveMult = 1.08
            testScheduler.advanceTimeBy(1000L)
            engine.handleScreenEvent(platform.scanScreen())
            runCurrent()

            testScheduler.advanceTimeBy(5200L)
            currentLiveMult = 2.20
            engine.handleScreenEvent(platform.scanScreen())
            runCurrent()

            betAccepted = false
            currentPhase = GamePhase.CRASHED
            currentLiveMult = null
            currentCashOutMult = 2.20
            currentWinBanner = 220.0
            currentBalance += 220.0
            currentRibbon = listOf(2.95, 1.45, 1.40)
            testScheduler.advanceTimeBy(1500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals(0, engine.state.value.consecutiveLosses)
            assertEquals(50.0, engine.state.value.currentStake, 0.01)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `stage out followed directly by BETTING_OPEN without ribbon change advances epoch and allows next bet`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "100.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        val cancelTarget = UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)

        var currentPhase = GamePhase.BETTING_OPEN
        var betAccepted = false
        var stageOutOnTap = true
        val staticRibbon = listOf(1.50, 2.20)
        val platform = ScriptedPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = 5000.0,
                ribbonMultipliers = staticRibbon,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (currentPhase == GamePhase.BETTING_OPEN && !betAccepted) betTarget else null,
                cancelButton = if (betAccepted) cancelTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { _, _ ->
                if (stageOutOnTap) {
                    currentPhase = GamePhase.IN_FLIGHT
                } else {
                    betAccepted = true
                }
            }
        }
        val (db, repo, engine) = createEnv(context, testScheduler, platform)
        try {
            repo.ensureInitialized()
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 100.0,
                    cashOutTarget = 2.0,
                    afterLoss = AfterLossMode.DOUBLE,
                    stopAfterLosses = 5,
                    bettingMode = BettingMode.BET_EVERY_ROUND
                ).normalized()
            )
            repo.saveSessionProgression(200.0, 1, 100.0)

            engine.start()
            runCurrent()
            awaitRunningAndBaseline(engine, testScheduler)

            assertEquals("First round should attempt 1 Bet tap before stage-out", 1, platform.tapCoordinates.size)

            // Transition directly back to BETTING_OPEN WITHOUT any ribbon change or intermediate CRASHED scan
            stageOutOnTap = false
            currentPhase = GamePhase.BETTING_OPEN
            testScheduler.advanceTimeBy(500L)
            engine.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals(
                "New BETTING_OPEN after stage-out must advance round epoch and place next recovery bet without ribbon change",
                2,
                platform.tapCoordinates.size
            )
            assertEquals(200.0, engine.state.value.currentStake, 0.01)

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `TAP_UNCERTAIN preserves isTapUncertain across sudden exit restart and never falsely wins`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
        val db = Room.inMemoryDatabaseBuilder(context, BetManagerDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
        val repo = BetManagerRepository(context, db.betManagerDao())
        repo.ensureInitialized()
        repo.saveConfig(
            StrategyConfig(
                baseStake = 100.0,
                cashOutTarget = 2.0,
                afterLoss = AfterLossMode.DOUBLE,
                stopAfterLosses = 5,
                bettingMode = BettingMode.BET_EVERY_ROUND
            ).normalized()
        )
        repo.saveSessionProgression(200.0, 1, 100.0)

        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "200.00", isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        var currentPhase = GamePhase.BETTING_OPEN
        var currentRibbon = listOf(1.50, 2.20)
        val platform = ScriptedPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = currentPhase,
                balance = 5000.0,
                ribbonMultipliers = currentRibbon,
                autoCashOutState = SwitchState.ON,
                autoCashOutTarget = 2.0,
                stakeField = stakeTarget,
                betButton = if (currentPhase == GamePhase.BETTING_OPEN) betTarget else null
            )
        }.apply {
            focusedTarget = stakeTarget
            onTapDispatched = { _, _ -> currentPhase = GamePhase.IN_FLIGHT }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine1 = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher), elapsedRealtimeProvider = { testScheduler.currentTime })
        engine1.attachExitAlarmContext(context)
        engine1.attachAccessibility(AutoTouchDriver(platform), ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime }))

        try {
            engine1.start()
            runCurrent()
            awaitRunningAndBaseline(engine1, testScheduler)

            val savedBeforeCrash = repo.getGameSessionSnapshot()
            assertTrue(
                "Persisted pending bet must retain isTapUncertain = true",
                savedBeforeCrash?.pendingSettlementBet?.isTapUncertain == true
            )

            // Simulate sudden process restart with new AutomationEngine reading the same DB/Prefs
            val engine2 = AutomationEngine(repo, CoroutineScope(SupervisorJob() + dispatcher), elapsedRealtimeProvider = { testScheduler.currentTime })
            engine2.attachExitAlarmContext(context)
            engine2.attachAccessibility(AutoTouchDriver(platform), ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime }))
            engine2.start()
            runCurrent()
            awaitRunningAndBaseline(engine2, testScheduler)

            // Crash arrives at 4.50x (> 2.00x target) without balance gain or cashout banner -> MUST NOT falsely settle as WIN!
            currentPhase = GamePhase.CRASHED
            currentRibbon = listOf(4.50, 1.50, 2.20)
            testScheduler.advanceTimeBy(1500L)
            engine2.handleScreenEvent(platform.scanScreen())
            testScheduler.advanceUntilIdle()

            assertEquals("Recovery stake must NOT reset on unverified TAP_UNCERTAIN after restart", 200.0, engine2.state.value.currentStake, 0.01)
            assertEquals("Loss streak must remain 1", 1, engine2.state.value.consecutiveLosses)
            assertFalse("No round should falsely be marked won=true", repo.getRecentRounds().any { it.won == true })

            engine2.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `BetSequence calibrated bet target refuses when cashOutButton is present`() = runTest {
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "20.00", isEditable = true, isClickable = true)
        val cashOutTarget = UiTarget("cash_btn", RectBounds(500, 980, 960, 1120), text = "Cash Out", isClickable = true)
        val platform = ScriptedPlatform(clockMs = { testScheduler.currentTime }) {
            ScreenMap(
                timestampMs = testScheduler.currentTime,
                packageName = "com.android.chrome",
                phase = GamePhase.BETTING_OPEN,
                balance = 5000.0,
                stakeField = stakeTarget,
                betButton = null,
                cashOutButton = cashOutTarget
            )
        }.apply {
            focusedTarget = stakeTarget
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val seq = BetSequence(
            driver = AutoTouchDriver(platform),
            scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime }),
            timeProvider = { testScheduler.currentTime }
        )
        val res = seq.execute(
            config = StrategyConfig(baseStake = 20.0).normalized(),
            stake = 20.0,
            isRunning = true,
            hasActiveBet = false,
            handLockedForRound = false,
            todayProfit = 0.0,
            decision = StrategyDecision(true, "Test", "ok"),
            preferredBetBounds = RectBounds(500, 980, 960, 1120)
        )
        assertFalse(res.tapDispatched)
        assertFalse(res.confirmed)
        assertEquals(0, platform.tapCoordinates.size)
    }
}
