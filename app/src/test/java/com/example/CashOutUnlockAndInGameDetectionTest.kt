package com.example

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.engine.AutomationEngine
import com.example.data.engine.FloatingHandState
import com.example.data.local.BetManagerDatabase
import com.example.data.local.BetManagerRepository
import com.example.data.model.AfterLossMode
import com.example.data.model.BettingMode
import com.example.data.model.GameRecoveryState
import com.example.data.model.StrategyConfig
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CashOutUnlockAndInGameDetectionTest {

    private class FakePlayPlatform(
        var clockMs: () -> Long
    ) : DriverPlatform {
        override val ownPackageName: String = "com.aistudio.betmanager.rtxpvw"
        override val preferRealTouchGesture: Boolean = false

        var currentScreen: ScreenMap? = null
        var focusedTarget: UiTarget? = null
        var currentStakeText: String? = null
        var betAcceptedInRound: Boolean = false
        var cashedOutInFlight: Boolean = false

        val setTextHistory = mutableListOf<String>()
        val clickedNodes = mutableListOf<String>()
        val tapCoordinates = mutableListOf<Pair<Float, Float>>()

        var onBetPlaced: ((Double) -> Unit)? = null
        var onCashOutTapped: (() -> Unit)? = null

        override fun currentTimeMs(): Long = clockMs()

        override fun scanScreen(): ScreenMap = scanScreenWithPanels(null, null)

        override fun scanScreenWithPanel(preferredBetPanelBounds: RectBounds?): ScreenMap =
            scanScreenWithPanels(preferredBetPanelBounds, null)

        override fun scanScreenWithPanels(
            preferredBetPanelBounds: RectBounds?,
            preferredCashOutPanelBounds: RectBounds?
        ): ScreenMap {
            val base = currentScreen?.copy(timestampMs = currentTimeMs())
                ?: ScreenMap(timestampMs = currentTimeMs(), packageName = "com.android.chrome", phase = GamePhase.BETTING_OPEN)
            val syncedStake = base.stakeField?.let { field ->
                currentStakeText?.let { field.copy(text = it) } ?: field
            }
            val betBtn = if (base.phase == GamePhase.BETTING_OPEN && !betAcceptedInRound) base.betButton else null
            val cancelBtn = if (base.phase == GamePhase.BETTING_OPEN && betAcceptedInRound) {
                base.cancelButton ?: UiTarget("cancel_btn", RectBounds(500, 980, 960, 1120), text = "Cancel", isClickable = true)
            } else {
                base.cancelButton
            }
            val cashOutBtn = if (base.phase == GamePhase.IN_FLIGHT && betAcceptedInRound && !cashedOutInFlight) {
                base.cashOutButton ?: UiTarget("cashout_btn", RectBounds(500, 980, 960, 1120), text = "Cash Out", isClickable = true)
            } else {
                null
            }
            return base.copy(
                stakeField = syncedStake,
                betButton = betBtn,
                cancelButton = cancelBtn,
                cashOutButton = cashOutBtn
            )
        }

        override fun findNode(query: String, editableOnly: Boolean): UiTarget? =
            currentScreen?.stakeField?.let { f -> currentStakeText?.let { f.copy(text = it) } ?: f }

        override fun findFocusedInput(): UiTarget? = focusedTarget
        override fun hasImeWindow(): Boolean = false

        override fun performNodeClick(nodeId: String): Boolean {
            clickedNodes += nodeId
            if (nodeId == "bet_btn") {
                betAcceptedInRound = true
                onBetPlaced?.invoke(currentStakeText?.toDoubleOrNull() ?: 10.0)
            } else if (nodeId == "cashout_btn") {
                cashedOutInFlight = true
                onCashOutTapped?.invoke()
            }
            return true
        }

        override fun performSetText(nodeId: String, text: String): Boolean {
            currentStakeText = text
            setTextHistory += text
            focusedTarget = focusedTarget?.copy(text = text)
            return true
        }

        override suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
            tapCoordinates += x to y
            return true
        }

        override fun performGlobalBack(): Boolean = true
    }

    private fun screenMap(
        ts: Long,
        phase: GamePhase,
        ribbon: List<Double> = listOf(2.40, 3.10),
        balance: Double? = 5000.0,
        liveMult: Double? = null,
        cashedOutMult: Double? = null,
        winBannerAmount: Double? = null,
        stakeText: String = "10.00",
        fullUrl: String? = "https://www.betpawa.co.tz/aviator",
        platformHost: String? = "betpawa.co.tz",
        siteUrl: String = "BetPawa",
        autoCashOutState: SwitchState = SwitchState.OFF,
        autoCashOutTarget: Double? = null
    ): ScreenMap {
        val stakeTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = stakeText, isEditable = true, isClickable = true)
        val betTarget = UiTarget("bet_btn", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true)
        return ScreenMap(
            timestampMs = ts,
            packageName = "com.android.chrome",
            gameName = "Aviator",
            siteUrl = siteUrl,
            balance = balance,
            currency = "TZS",
            phase = phase,
            liveMultiplier = liveMult,
            ribbonMultipliers = ribbon,
            stakeField = stakeTarget,
            betButton = if (phase == GamePhase.BETTING_OPEN) betTarget else null,
            winBannerAmount = winBannerAmount,
            cashedOutMultiplier = cashedOutMult,
            autoCashOutState = autoCashOutState,
            autoCashOutTarget = autoCashOutTarget,
            fullUrl = fullUrl,
            platformHost = platformHost,
            platformScreenType = PlatformScreenType.GAME_ACTIVE,
            detectedGameId = "aviator"
        )
    }

    private suspend fun awaitStarted(
        engine: AutomationEngine,
        scheduler: ScanScheduler,
        testScheduler: TestCoroutineScheduler
    ) {
        val deadline = System.currentTimeMillis() + 5000L
        while ((scheduler.totalScansExecuted < 1 || !engine.state.value.isRunning) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
            testScheduler.runCurrent()
        }
        assertTrue(engine.state.value.isRunning)
    }

    @Test
    fun `bet hand unlocks immediately after mid-flight cashout and places next bet`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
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

            var currentBalance = 5000.0
            val platform = FakePlayPlatform { testScheduler.currentTime }.apply {
                focusedTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
                currentStakeText = "10.00"
                onBetPlaced = { stake -> currentBalance -= stake }
            }
            platform.currentScreen = screenMap(testScheduler.currentTime, GamePhase.IN_FLIGHT, balance = currentBalance)

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, engineScope, elapsedRealtimeProvider = { testScheduler.currentTime })
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            awaitStarted(engine, scheduler, testScheduler)

            // Round 1 opens -> Bet #1 placed -> BET hand LOCKED
            testScheduler.advanceTimeBy(1000L)
            platform.currentScreen = screenMap(testScheduler.currentTime, GamePhase.BETTING_OPEN, balance = currentBalance)
            engine.processScreenMap(platform.scanScreen(), allowAutoBet = true)
            testScheduler.advanceUntilIdle()
            assertEquals(1, platform.clickedNodes.count { it == "bet_btn" })
            assertEquals(FloatingHandState.LOCKED, engine.state.value.handState)

            // Plane flies; user has active bet in flight -> still LOCKED
            testScheduler.advanceTimeBy(1000L)
            platform.currentScreen = screenMap(
                testScheduler.currentTime,
                GamePhase.IN_FLIGHT,
                balance = currentBalance,
                liveMult = 1.40
            )
            engine.processScreenMap(platform.scanScreen(), allowAutoBet = true)
            testScheduler.advanceUntilIdle()
            assertEquals(FloatingHandState.LOCKED, engine.state.value.handState)

            // Player cashes out mid-flight at 2.20x (+22.00 payout, Cash Out button vanishes while plane still flies)
            platform.cashedOutInFlight = true
            currentBalance += 22.0
            testScheduler.advanceTimeBy(800L)
            platform.currentScreen = screenMap(
                testScheduler.currentTime,
                GamePhase.IN_FLIGHT,
                balance = currentBalance,
                liveMult = 2.40,
                cashedOutMult = 2.20,
                winBannerAmount = 22.0
            )
            engine.processScreenMap(platform.scanScreen(), allowAutoBet = true)
            testScheduler.advanceUntilIdle()

            // BET hand must NO LONGER be LOCKED right after Cash Out!
            assertNotEquals(
                "BET hand must unlock immediately after cashout",
                FloatingHandState.LOCKED,
                engine.state.value.handState
            )
            assertEquals(12.0, repo.getTodayProfit(), 0.01)

            // Round 2 opens (even if crash chip wasn't caught separately) -> BET hand transitions & Bet #2 executes cleanly!
            platform.betAcceptedInRound = false
            platform.cashedOutInFlight = false
            testScheduler.advanceTimeBy(1500L)
            platform.currentScreen = screenMap(
                testScheduler.currentTime,
                GamePhase.BETTING_OPEN,
                ribbon = listOf(2.90, 2.40, 3.10),
                balance = currentBalance
            )
            engine.processScreenMap(platform.scanScreen(), allowAutoBet = true)
            testScheduler.advanceUntilIdle()
            assertEquals("Round 2 must place Bet #2 automatically after Round 1 cashout", 2, platform.clickedNodes.count { it == "bet_btn" })

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `bet hand unlocks after timed cashout when payout balance reflects on next round`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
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
                    timedAutoCashOutEnabled = true,
                    timedAutoCashOutSeconds = 3.0,
                    scanHeartbeatMs = 60_000L
                ).normalized()
            )

            var currentBalance = 5000.0
            val platform = FakePlayPlatform { testScheduler.currentTime }.apply {
                focusedTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
                currentStakeText = "10.00"
                onBetPlaced = { stake -> currentBalance -= stake }
            }
            platform.currentScreen = screenMap(testScheduler.currentTime, GamePhase.IN_FLIGHT, balance = currentBalance)

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, engineScope, elapsedRealtimeProvider = { testScheduler.currentTime })
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            awaitStarted(engine, scheduler, testScheduler)

            // Round 1 bet placed
            testScheduler.advanceTimeBy(1000L)
            platform.currentScreen = screenMap(testScheduler.currentTime, GamePhase.BETTING_OPEN, balance = currentBalance)
            engine.processScreenMap(platform.scanScreen(), allowAutoBet = true)
            testScheduler.advanceUntilIdle()
            assertEquals(1, platform.clickedNodes.count { it == "bet_btn" })

            // Arm timed cashout -> triggers after 3s (cashout_btn tapped), but balance has NOT updated yet!
            testScheduler.advanceTimeBy(400L)
            platform.currentScreen = screenMap(testScheduler.currentTime, GamePhase.IN_FLIGHT, balance = currentBalance, liveMult = 1.12)
            engine.processScreenMap(platform.scanScreen(), allowAutoBet = true)
            runCurrent()

            testScheduler.advanceTimeBy(3_100L)
            platform.currentScreen = screenMap(testScheduler.currentTime, GamePhase.IN_FLIGHT, balance = currentBalance, liveMult = 2.15)
            engine.processScreenMap(platform.scanScreen(), allowAutoBet = true)
            testScheduler.advanceUntilIdle()
            assertEquals(1, platform.clickedNodes.count { it == "cashout_btn" })

            // Game confirms cashout banner in-flight BEFORE balance reflects payout -> stays pending (0 premature profit),
            // AND BET hand unlocks from LOCKED!
            testScheduler.advanceTimeBy(200L)
            platform.currentScreen = screenMap(
                testScheduler.currentTime,
                GamePhase.IN_FLIGHT,
                balance = currentBalance, // still 4990.0 before payout reflection
                liveMult = 2.30,
                cashedOutMult = 2.15,
                winBannerAmount = 21.50
            )
            engine.processScreenMap(platform.scanScreen(), allowAutoBet = true)
            testScheduler.advanceUntilIdle()
            assertNotEquals(FloatingHandState.LOCKED, engine.state.value.handState)
            assertEquals(0.0, repo.getTodayProfit(), 0.01)

            // Next round opens & header balance now reflects payout (5011.50) -> settles WIN once and places Bet #2 immediately!
            platform.betAcceptedInRound = false
            platform.cashedOutInFlight = false
            currentBalance += 21.50
            testScheduler.advanceTimeBy(500L) // < 2000ms (must NOT be stalled by delayedCrashPending!)
            platform.currentScreen = screenMap(
                testScheduler.currentTime,
                GamePhase.BETTING_OPEN,
                ribbon = listOf(2.60, 2.40, 3.10),
                balance = currentBalance
            )
            engine.processScreenMap(platform.scanScreen(), allowAutoBet = true)
            testScheduler.advanceUntilIdle()

            assertEquals(11.50, repo.getTodayProfit(), 0.01)
            assertEquals(2, platform.clickedNodes.count { it == "bet_btn" })

            engine.stopForExit()
            runCurrent()
        } finally {
            db.close()
        }
    }

    @Test
    fun `in-game hidden url bar provider host and transient redraw never show Left game screen`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, BetManagerDatabase::class.java).allowMainThreadQueries().build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engineScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            app.getSharedPreferences("betmanager_state", Context.MODE_PRIVATE).edit().clear().commit()
            val repo = BetManagerRepository(app, db.betManagerDao())
            repo.ensureInitialized()
            repo.setGameExitAlarmEnabled(true)
            repo.saveConfig(
                StrategyConfig(
                    baseStake = 10.0,
                    bettingMode = BettingMode.BET_EVERY_ROUND,
                    scanHeartbeatMs = 60_000L
                ).normalized()
            )

            // 1) Verify AccessibilityController ignores embedded spribe iframe URL and avoids false GAME_LOBBY/PLATFORM_HOME on /aviator
            val activeGameWithHiddenBarAndProviderLink = listOf(
                ScannedNode("n1", UiTarget("n1", RectBounds(20, 40, 400, 100), text = "https://aviator-next.spribegaming.com/room")),
                ScannedNode("n2", UiTarget("n2", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true)),
                ScannedNode("n3", UiTarget("n3", RectBounds(500, 980, 960, 1120), text = "Bet", isClickable = true))
            )
            val parsedActive = AccessibilityController.scanNodes("com.android.chrome", activeGameWithHiddenBarAndProviderLink, nowMs = 1000L)
            assertNull("Provider iframe URL must not leak as fullUrl", parsedActive.fullUrl)
            assertNull("Provider iframe host must not become platformHost", parsedActive.platformHost)
            assertTrue(parsedActive.gameWindowFound)

            val transientHeaderOnlyOnAviatorUrl = listOf(
                ScannedNode("url", UiTarget("url", RectBounds(0, 0, 1080, 120), text = "https://sokabet.co.tz/aviator", viewId = "url_bar")),
                ScannedNode("h1", UiTarget("h1", RectBounds(20, 130, 180, 190), text = "Home")),
                ScannedNode("h2", UiTarget("h2", RectBounds(200, 130, 380, 190), text = "Casino")),
                ScannedNode("h3", UiTarget("h3", RectBounds(400, 130, 620, 190), text = "Deposit")),
                ScannedNode("h4", UiTarget("h4", RectBounds(640, 130, 880, 190), text = "Aviator"))
            )
            val transientScan = AccessibilityController.scanNodes("com.android.chrome", transientHeaderOnlyOnAviatorUrl, nowMs = 1500L)
            assertNotEquals(PlatformScreenType.GAME_LOBBY, transientScan.platformScreenType)
            assertNotEquals(PlatformScreenType.PLATFORM_HOME, transientScan.platformScreenType)

            // 2) Full engine test on a non-BetPawa brand (sokabet.co.tz):
            //    Chrome hides url_bar (so siteUrl defaults to "BetPawa" and host is null),
            //    or provider iframe host appears, or 1 transient empty/redraw frame occurs -> MUST remain SESSION_ACTIVE with ZERO alarm!
            val platform = FakePlayPlatform { testScheduler.currentTime }.apply {
                focusedTarget = UiTarget("stake", RectBounds(100, 1000, 340, 1080), text = "10.00", isEditable = true, isClickable = true)
                currentStakeText = "10.00"
            }
            platform.currentScreen = screenMap(
                ts = testScheduler.currentTime,
                phase = GamePhase.IN_FLIGHT,
                fullUrl = "https://sokabet.co.tz/aviator",
                platformHost = "sokabet.co.tz",
                siteUrl = "sokabet.co.tz"
            )

            val scheduler = ScanScheduler(platform, scanDispatcher = dispatcher, timeProvider = { testScheduler.currentTime })
            val engine = AutomationEngine(repo, engineScope)
            engine.attachExitAlarmContext(app)
            engine.attachAccessibility(AutoTouchDriver(platform), scheduler)
            engine.start()
            runCurrent()
            awaitStarted(engine, scheduler, testScheduler)

            // Establish active Sokabet session
            testScheduler.advanceTimeBy(1000L)
            engine.processScreenMap(
                screenMap(
                    ts = testScheduler.currentTime,
                    phase = GamePhase.IN_FLIGHT,
                    fullUrl = "https://sokabet.co.tz/aviator",
                    platformHost = "sokabet.co.tz",
                    siteUrl = "sokabet.co.tz"
                ),
                allowAutoBet = true
            )
            runCurrent()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)

            // Scan A: Chrome hid url_bar while game is active (siteUrl defaulted, platformHost = null)
            testScheduler.advanceTimeBy(800L)
            engine.processScreenMap(
                screenMap(
                    ts = testScheduler.currentTime,
                    phase = GamePhase.IN_FLIGHT,
                    fullUrl = null,
                    platformHost = "sokabet.co.tz",
                    siteUrl = "sokabet.co.tz",
                    liveMult = 1.65
                ),
                allowAutoBet = true
            )
            runCurrent()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)
            assertNull(AlarmAudioController.activeAlarmTitle.value)

            // Scan B: Provider iframe host leaked while in-game
            testScheduler.advanceTimeBy(800L)
            engine.processScreenMap(
                screenMap(
                    ts = testScheduler.currentTime,
                    phase = GamePhase.IN_FLIGHT,
                    fullUrl = "https://launch.spribegaming.com/aviator",
                    platformHost = "launch.spribegaming.com",
                    siteUrl = "launch.spribegaming.com",
                    liveMult = 1.95
                ),
                allowAutoBet = true
            )
            runCurrent()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)
            assertNull(AlarmAudioController.activeAlarmTitle.value)

            // Scan C: 1-frame transient canvas redraw where controls temporarily disappear on /aviator
            testScheduler.advanceTimeBy(200L)
            engine.processScreenMap(
                transientScan.copy(
                    timestampMs = testScheduler.currentTime,
                    fullUrl = "https://sokabet.co.tz/aviator",
                    platformHost = "sokabet.co.tz",
                    siteUrl = "sokabet.co.tz"
                ),
                allowAutoBet = true
            )
            runCurrent()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)
            assertNull(AlarmAudioController.activeAlarmTitle.value)
            assertFalse(engine.state.value.statusLine.contains("Left game screen"))

            // Round opens -> betting still proceeds without being blocked!
            testScheduler.advanceTimeBy(800L)
            platform.currentScreen = screenMap(
                ts = testScheduler.currentTime,
                phase = GamePhase.BETTING_OPEN,
                fullUrl = null,
                platformHost = null,
                siteUrl = "BetPawa"
            )
            engine.processScreenMap(platform.scanScreen(), allowAutoBet = true)
            testScheduler.advanceUntilIdle()
            assertEquals(GameRecoveryState.SESSION_ACTIVE, engine.state.value.recoveryState)
            assertEquals(1, platform.clickedNodes.count { it == "bet_btn" })

            engine.stopForExit()
            runCurrent()
        } finally {
            AlarmAudioController.stopAlarm(app)
            db.close()
        }
    }
}
