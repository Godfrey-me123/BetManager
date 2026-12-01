package com.example.data.engine

import com.example.data.local.BetManagerRepository
import com.example.data.model.AfterLossMode
import com.example.data.model.BettingMode
import com.example.data.model.CalendarHourUtils
import com.example.data.model.CollectionSource
import com.example.data.model.ColorClassifier
import com.example.data.model.CrashRecord
import com.example.data.model.GameRecoveryState
import com.example.data.model.GameSessionSnapshot
import com.example.data.model.LogCategory
import com.example.data.model.MultiplierRecord
import com.example.data.model.PersistedBetSnapshot
import com.example.data.model.RoundRecord
import com.example.data.model.StrategyConfig
import com.example.data.model.StrategyNotificationType
import com.example.service.AccessibilityController
import com.example.service.AlarmAudioController
import com.example.service.AutoTouchDriver
import com.example.service.GamePhase
import com.example.service.RectBounds
import com.example.service.ScanReason
import com.example.service.ScanScheduler
import com.example.service.ScreenMap
import com.example.service.StrategyNotificationManager
import com.example.service.SwitchState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class FloatingHandState {
    WAITING,
    READY,
    LOCKED
}

enum class BetHandAction {
    BET,
    TIMED_CASHOUT
}

data class ActiveBetRecord(
    val roundSignature: String,
    val stake: Double,
    val targetMultiplier: Double = 2.0,
    val strategyName: String?,
    val placedAtMs: Long = System.currentTimeMillis(),
    val balanceBeforeBet: Double? = null,
    val balanceAfterConfirm: Double? = null,
    val autoCashOutStateAtBet: SwitchState = SwitchState.UNREADABLE,
    val autoCashOutTargetAtBet: Double? = null,
    val observedCashOutMultiplier: Double? = null,
    val observedWinAmount: Double? = null,
    val latestObservedBalance: Double? = null
)

data class EngineUiState(
    val isRunning: Boolean = false,
    val serviceConnected: Boolean = false,
    val statusLine: String = "Stopped: press Start to watch the game",
    val gameName: String = "Aviator",
    val siteUrl: String = "BetPawa",
    val balance: Double? = null,
    val currency: String = "TZS",
    val currentStake: Double = 20.0,
    val consecutiveLosses: Int = 0,
    val phase: GamePhase = GamePhase.UNKNOWN,
    val liveMultiplier: Double? = null,
    val latestCrashMultiplier: Double? = null,
    val monitoredCrashCount: Int = 0,
    val monitorStatusLabel: String = "Idle",
    val betTargetDetected: Boolean = false,
    val betTargetSummary: String = "Drag BET hand onto game Bet button",
    val handAutoBetEnabled: Boolean = false,
    val handState: FloatingHandState = FloatingHandState.WAITING,
    val handStatusText: String = "Waiting",
    val handAction: BetHandAction = BetHandAction.BET,
    val lastRoundId: String? = null,
    val recordedMultipliers: List<Double> = emptyList(),
    val patternProgress: PatternProgress = PatternProgress(),
    val patternSignalStage: PatternSignalStage = PatternSignalStage.NONE,
    val isPatternMatched: Boolean = false,
    val activeStrategyName: String? = null,
    val isAlarmActive: Boolean = false,
    val activeAlarmTitle: String? = null,
    val afterLossMode: AfterLossMode = AfterLossMode.DOUBLE,
    val targetMultiplier: Double = 2.0,
    val recoveryDeficit: Double = 0.0,
    val recoveryState: GameRecoveryState = GameRecoveryState.IDLE,
    val recoveryStatusMessage: String? = null,
    val timedAutoCashOutEnabled: Boolean = false,
    val timedAutoCashOutSeconds: Double = 6.0,
    val continuousRecoveryEnabled: Boolean = false,
    val isContinuousRecoveryActive: Boolean = false,
    val continuousRecoveryStrategyId: com.example.data.model.ContinuousRecoveryStrategyId? = null,
    val continuousRecoveryStrategyName: String? = null
)

/**
 * Coordinates live crash multiplier monitoring, strategy evaluation, BetSequence execution,
 * round settlement, and draggable floating BET hand detection/locking/auto-betting.
 * Never wipes saved history/rules/configuration on stop or restart.
 */
class AutomationEngine(
    private val repository: BetManagerRepository,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val elapsedRealtimeProvider: () -> Long = { android.os.SystemClock.elapsedRealtime() }
) {
    private val _state = MutableStateFlow(EngineUiState())
    val state: StateFlow<EngineUiState> = _state.asStateFlow()

    var patternAlertManager: com.example.service.PatternAlertManager? = null
    var strategyNotificationManager: StrategyNotificationManager? = null
    private val liveRecordedMultipliers = mutableListOf<Double>()
    private val consumedPatternSignatures = mutableSetOf<String>()
    private val settledBetSignatures = mutableSetOf<String>()

    private val sequenceMutex = Mutex()
    private val scanMutex = Mutex()
    private val crashTracker = CrashMonitorTracker()
    private val patternDetectionEngine = PatternDetectionEngine()

    private var scheduler: ScanScheduler? = null
    private var driver: AutoTouchDriver? = null
    private var betSequence: BetSequence? = null

    private var activeBet: ActiveBetRecord? = null
    private var pendingSettlementBet: ActiveBetRecord? = null
    private var pendingCreatedAtMs: Long = 0L
    private val progressionLock = Mutex()
    private var isBetActionPending: Boolean = false
    private var engineStartedAtMs: Long = 0L
    private var alarmObserverJob: kotlinx.coroutines.Job? = null
    private var timerTickJob: kotlinx.coroutines.Job? = null
    private var initJob: kotlinx.coroutines.Job? = null
    private var startJob: kotlinx.coroutines.Job? = null
    private var lockedRoundKey: String? = null
    private var lockedAtMs: Long = 0L
    private var sawCancelOrFlightAfterBet: Boolean = false
    private var previousPhase: GamePhase = GamePhase.UNKNOWN
    private var roundCounter: Long = 0L
    private var calibratedBetBounds: RectBounds? = repository.getCalibratedBetBounds()
    private var calibratedHandBounds: RectBounds? = repository.getCalibratedHandBounds()
    private val recoveryManager = GameSessionRecoveryManager()
    private var activeSessionSnapshot: GameSessionSnapshot? = null
    private var sessionIntentionallyStopped: Boolean = false
    private var lastLoggedRecoveryKey: String? = null

    private data class TimedCashOutSession(
        val betId: String,
        val roundSignature: String,
        val roundKey: String,
        val platformPackage: String,
        val gameId: String?,
        val gameName: String,
        val configuredDelayMs: Long,
        var previousValidMultiplier: Double? = null,
        var flightUpwardConfirmed: Boolean = false,
        var startedElapsedMs: Long? = null,
        var sawCashOutButtonVisible: Boolean = false,
        var dispatchAttempted: Boolean = false,
        var cashOutRequested: Boolean = false,
        var invalidated: Boolean = false,
        var invalidatedReason: String? = null,
        var timerJob: kotlinx.coroutines.Job? = null
    )

    private val timedStateLock = Any()
    private var timedCashOutSession: TimedCashOutSession? = null
    private val timedCashOutInvalidatedSignatures = mutableSetOf<String>()
    private var lastNonFlightLiveMultiplier: Double? = null

    fun activeTargetBounds(): RectBounds? = calibratedBetBounds ?: calibratedHandBounds

    fun hasActiveBetLock(): Boolean = activeBet != null || lockedRoundKey != null || pendingSettlementBet != null || isBetActionPending

    fun hasActiveRecoveryFlow(): Boolean =
        activeSessionSnapshot?.let { it.sessionActive && !it.intentionallyStopped && it.recoveryState.isInRecoveryFlow } == true

    fun currentSessionSnapshot(): GameSessionSnapshot? = activeSessionSnapshot

    fun markSignatureConsumed(signature: String) {
        if (signature.isNotBlank()) {
            consumedPatternSignatures.add(signature)
        }
    }

    suspend fun setCustomStrategyEnabledWithBaseline(
        strategy: com.example.data.model.CustomPatternStrategy,
        enabled: Boolean
    ) {
        if (enabled) {
            val crashes = repository.getCrashRecords()
            val latestCrashKey = crashes.lastOrNull()?.dedupKey
            val baselineKey = if (latestCrashKey != null) "baseline_${strategy.id}_$latestCrashKey" else null
            val enabledStrat = strategy.copy(
                isEnabled = true,
                currentlyReached = false,
                currentlyApproaching = false,
                lastEvaluatedRecordKey = latestCrashKey,
                lastTriggeredOccurrenceKey = baselineKey ?: strategy.lastTriggeredOccurrenceKey
            )
            repository.updateCustomStrategy(enabledStrat)
            if (crashes.isNotEmpty()) {
                val cfg = repository.getConfig()
                val batch = patternDetectionEngine.evaluateStrategiesOnCrashRecords(
                    strategies = listOf(enabledStrat.copy(lastEvaluatedRecordKey = null)),
                    crashRecords = crashes,
                    lowThreshold = cfg.lowThreshold,
                    bigThreshold = cfg.bigThreshold
                )
                batch.events.forEach { ev ->
                    repository.saveConsumedTriggerSignature(ev.occurrenceKey)
                    markSignatureConsumed(ev.occurrenceKey)
                }
            }
            baselineKey?.let { markSignatureConsumed(it) }
        } else {
            repository.updateCustomStrategy(
                strategy.copy(
                    isEnabled = false,
                    currentlyReached = false,
                    currentlyApproaching = false
                )
            )
        }
        repository.log(
            LogCategory.STRATEGY,
            "${strategy.name} ${if (enabled) "enabled" else "disabled"}"
        )
    }

    suspend fun consumeBaselineForRule(rule: com.example.data.model.StrategyRule) {
        val recentRounds = repository.getRecentRounds()
        val nowMs = System.currentTimeMillis()
        val progFromRounds = StrategyEvaluator.computeRuleProgress(rule, recentRounds, consumedPatternSignatures, nowMs)
        if (progFromRounds.isMatched && progFromRounds.triggerSignature.isNotBlank()) {
            consumedPatternSignatures.add(progFromRounds.triggerSignature)
            repository.saveConsumedTriggerSignature(progFromRounds.triggerSignature)
        }
        if (liveRecordedMultipliers.isNotEmpty()) {
            val total = liveRecordedMultipliers.size
            val synthetic = liveRecordedMultipliers.mapIndexed { idx, m ->
                RoundRecord(
                    roundId = "M-${total - 1 - idx}",
                    timestampMs = nowMs - idx * 5000L,
                    crashMultiplier = m
                )
            }
            val progFromLive = StrategyEvaluator.computeRuleProgress(rule, synthetic, consumedPatternSignatures, nowMs)
            if (progFromLive.isMatched && progFromLive.triggerSignature.isNotBlank()) {
                consumedPatternSignatures.add(progFromLive.triggerSignature)
                repository.saveConsumedTriggerSignature(progFromLive.triggerSignature)
            }
        }
    }

    init {
        initJob = scope.launch {
            repository.ensureInitialized()
            progressionLock.withLock {
                val config = repository.getConfig()
                val rawLosses = repository.getConsecutiveLosses()
                val rawDeficit = repository.getSavedRecoveryDeficit()
                val rawStake = repository.getSavedCurrentStake(config.baseStake)
                val validRecovery = (rawLosses > 0 || rawDeficit > 0.01) &&
                    config.afterLoss != AfterLossMode.KEEP
                val savedStake = if (validRecovery) {
                    rawStake.coerceAtLeast(config.baseStake)
                } else {
                    config.baseStake
                }
                val savedLosses = if (validRecovery) rawLosses else 0
                val savedDeficit = if (validRecovery) rawDeficit else 0.0
                if (!validRecovery && (rawLosses != 0 || rawDeficit > 0.01 || kotlin.math.abs(rawStake - config.baseStake) > 0.01)) {
                    repository.saveSessionProgression(config.baseStake, 0, 0.0)
                }
                val handAutoBet = repository.isHandAutoBetEnabled()
                val hasTarget = (calibratedBetBounds ?: calibratedHandBounds) != null
                consumedPatternSignatures.addAll(repository.getConsumedTriggerSignatures())
                val restoredSession = repository.getGameSessionSnapshot()
                val validSessionToRestore = restoredSession?.takeIf { it.sessionActive && !it.intentionallyStopped }
                if (validSessionToRestore != null) {
                    if (activeBet == null) {
                        activeBet = validSessionToRestore.activeBet?.toActiveBetRecord()
                    }
                    if (pendingSettlementBet == null) {
                        pendingSettlementBet = validSessionToRestore.pendingSettlementBet?.toActiveBetRecord()
                        pendingCreatedAtMs = validSessionToRestore.pendingCreatedAtMs
                    }
                    val normalizedRecovery = when (validSessionToRestore.recoveryState) {
                        GameRecoveryState.REOPENING_GAME,
                        GameRecoveryState.VERIFYING_GAME,
                        GameRecoveryState.RESTORING_SESSION,
                        GameRecoveryState.READY_TO_RESUME -> GameRecoveryState.RECOVERY_PENDING
                        else -> validSessionToRestore.recoveryState
                    }
                    activeSessionSnapshot = validSessionToRestore.copy(recoveryState = normalizedRecovery)
                    sessionIntentionallyStopped = false
                } else {
                    activeSessionSnapshot = restoredSession
                    sessionIntentionallyStopped = restoredSession?.intentionallyStopped ?: false
                }
                val restoredRecoveryState = activeSessionSnapshot
                    ?.takeIf { it.sessionActive && !it.intentionallyStopped }
                    ?.recoveryState
                    ?: GameRecoveryState.IDLE
                val restoredRecoveryMsg = activeSessionSnapshot
                    ?.takeIf { it.sessionActive && !it.intentionallyStopped && it.recoveryState.isInRecoveryFlow }
                    ?.recoveryStatusMessage
                    ?.ifBlank { null }
                _state.update {
                    it.copy(
                        currentStake = savedStake,
                        consecutiveLosses = savedLosses,
                        recoveryDeficit = savedDeficit,
                        handAutoBetEnabled = handAutoBet,
                        afterLossMode = config.afterLoss,
                        targetMultiplier = config.cashOutTarget.coerceAtLeast(1.01),
                        gameName = validSessionToRestore?.gameTitle?.ifBlank { it.gameName } ?: it.gameName,
                        siteUrl = validSessionToRestore?.siteName?.ifBlank { it.siteUrl } ?: it.siteUrl,
                        recoveryState = restoredRecoveryState,
                        recoveryStatusMessage = restoredRecoveryMsg,
                        betTargetDetected = hasTarget,
                        betTargetSummary = if (hasTarget) {
                            "Bet target calibrated"
                        } else {
                            "Drag BET hand onto game Bet button"
                        },
                        timedAutoCashOutEnabled = config.timedAutoCashOutEnabled,
                        timedAutoCashOutSeconds = config.timedAutoCashOutSeconds
                    )
                }
            }
        }
        startAlarmStateObserver()
        startPeriodicTimerTick()
    }

    private fun isTestCoroutineScope(): Boolean {
        val interceptorName = scope.coroutineContext[kotlin.coroutines.ContinuationInterceptor]?.javaClass?.name.orEmpty()
        return interceptorName.contains("TestDispatcher") || interceptorName.contains("TestCoroutine")
    }

    private fun startPeriodicTimerTick() {
        if (isTestCoroutineScope()) return
        timerTickJob?.cancel()
        timerTickJob = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(5_000L)
                runCatching { tickTimeSchedules(System.currentTimeMillis()) }
            }
        }
    }

    suspend fun tickTimeSchedules(nowMs: Long = System.currentTimeMillis()) {
        val config = repository.getConfig()
        val customStrategies = repository.getCustomStrategies()
        if (customStrategies.isEmpty()) return
        val crashes = repository.getCrashRecords()
        val timeBatch = patternDetectionEngine.evaluateTimeSchedulesTick(
            strategies = customStrategies,
            crashRecords = crashes,
            bigThreshold = config.bigThreshold,
            nowMs = nowMs
        )
        val byId = customStrategies.associateBy { it.id }
        timeBatch.updatedStrategies.forEach { upd ->
            if (byId[upd.id] != upd) {
                repository.updateCustomStrategy(upd)
            }
        }
        if (timeBatch.newOccurrences.isNotEmpty()) {
            repository.recordPatternOccurrences(timeBatch.newOccurrences)
        }
        if (timeBatch.events.isNotEmpty()) {
            val settings = repository.getNotificationSettings()
            timeBatch.events.forEach { ev ->
                strategyNotificationManager?.dispatchPatternAlert(ev, settings, nowMs)
            }
        }
    }

    fun attachStrategyNotificationManager(manager: StrategyNotificationManager) {
        this.strategyNotificationManager = manager
    }

    fun attachPatternAlertManager(manager: com.example.service.PatternAlertManager) {
        this.patternAlertManager = manager
        startAlarmStateObserver()
    }

    private fun startAlarmStateObserver() {
        alarmObserverJob?.cancel()
        val mgr = patternAlertManager
        alarmObserverJob = scope.launch {
            if (mgr != null) {
                kotlinx.coroutines.flow.combine(
                    mgr.isAlarmActiveFlow,
                    mgr.activeAlarmTitleFlow,
                    AlarmAudioController.isAlarmRinging,
                    AlarmAudioController.activeAlarmTitle
                ) { mgrActive, mgrTitle, audioActive, audioTitle ->
                    val anyActive = mgrActive || audioActive
                    val title = mgrTitle ?: audioTitle
                    anyActive to title
                }.collect { (active, title) ->
                    _state.update { it.copy(isAlarmActive = active, activeAlarmTitle = title) }
                }
            } else {
                kotlinx.coroutines.flow.combine(
                    AlarmAudioController.isAlarmRinging,
                    AlarmAudioController.activeAlarmTitle
                ) { audioActive, audioTitle ->
                    audioActive to audioTitle
                }.collect { (active, title) ->
                    _state.update { it.copy(isAlarmActive = active, activeAlarmTitle = title) }
                }
            }
        }
    }

    fun cancelActiveAlarm() {
        patternAlertManager?.cancelAlarm()
        AlarmAudioController.stopAlarm()
        _state.update { it.copy(isAlarmActive = false, activeAlarmTitle = null) }
        scope.launch {
            repository.log(LogCategory.STRATEGY, "Alarm silenced by user")
        }
    }

    fun syncStakeWithConfig(resetProgression: Boolean = false) {
        scope.launch {
            initJob?.join()
            progressionLock.withLock {
                val config = repository.getConfig()
                val safeTarget = config.cashOutTarget.coerceAtLeast(1.01)
                val curState = _state.value
                val inRecovery = curState.consecutiveLosses > 0 || curState.recoveryDeficit > 0.01
                val betLive = activeBet != null || pendingSettlementBet != null
                val allowReset = resetProgression
                val idleReset = !curState.isRunning && !inRecovery && !betLive
                val updatedStake = if (allowReset || idleReset) config.baseStake else curState.currentStake
                val updatedLosses = if (allowReset) 0 else curState.consecutiveLosses
                val updatedDeficit = if (allowReset) 0.0 else curState.recoveryDeficit
                if (allowReset || (idleReset && kotlin.math.abs(updatedStake - curState.currentStake) > 0.001)) {
                    repository.saveSessionProgression(updatedStake, updatedLosses, updatedDeficit)
                }
                if (!config.timedAutoCashOutEnabled) {
                    invalidateTimedCashOut("Timed Auto Cashout disabled in settings", markSignatureInvalid = false)
                }
                _state.update {
                    it.copy(
                        currentStake = updatedStake,
                        consecutiveLosses = updatedLosses,
                        recoveryDeficit = updatedDeficit,
                        afterLossMode = config.afterLoss,
                        targetMultiplier = safeTarget,
                        timedAutoCashOutEnabled = config.timedAutoCashOutEnabled,
                        timedAutoCashOutSeconds = config.timedAutoCashOutSeconds
                    )
                }
            }
        }
    }

    suspend fun resetProgressionToBase(): Double {
        initJob?.join()
        return progressionLock.withLock {
            val config = repository.getConfig()
            val base = config.baseStake
            if (activeBet == null && pendingSettlementBet == null) {
                repository.saveSessionProgression(base, 0, 0.0)
                _state.update {
                    it.copy(
                        currentStake = base,
                        consecutiveLosses = 0,
                        recoveryDeficit = 0.0,
                        afterLossMode = config.afterLoss,
                        targetMultiplier = config.cashOutTarget.coerceAtLeast(1.01),
                        timedAutoCashOutEnabled = config.timedAutoCashOutEnabled,
                        timedAutoCashOutSeconds = config.timedAutoCashOutSeconds
                    )
                }
                base
            } else {
                _state.value.currentStake
            }
        }
    }

    fun attachAccessibility(driver: AutoTouchDriver, scheduler: ScanScheduler) {
        this.driver = driver
        this.scheduler = scheduler
        this.betSequence = BetSequence(
            driver = driver,
            scheduler = scheduler,
            timeProvider = { elapsedRealtimeProvider() },
            onLog = { cat, msg, details -> repository.log(cat, msg, details) }
        )
        _state.update { it.copy(serviceConnected = true) }
    }

    fun detachAccessibility() {
        stop("accessibility detached")
        this.scheduler = null
        this.driver = null
        this.betSequence = null
        _state.update {
            it.copy(
                serviceConnected = false,
                handState = FloatingHandState.WAITING,
                handStatusText = "Disconnected"
            )
        }
    }

    fun start() {
        val currentScheduler = scheduler
        val currentBetSeq = betSequence
        if (currentScheduler == null || currentBetSeq == null) {
            _state.update { it.copy(statusLine = "Error: Accessibility service not connected") }
            return
        }
        if (_state.value.isRunning) return
        engineStartedAtMs = System.currentTimeMillis()
        sessionIntentionallyStopped = false

        _state.update {
            it.copy(
                isRunning = true,
                monitoredCrashCount = 0,
                monitorStatusLabel = "Capturing baseline",
                statusLine = "Looking at the game...",
                handState = FloatingHandState.WAITING,
                handStatusText = "Scanning"
            )
        }

        startJob?.cancel()
        startJob = scope.launch {
            initJob?.join()
            var startConfig = StrategyConfig()
            var savedStake = startConfig.baseStake
            var savedLosses = 0
            var savedDeficit = 0.0
            progressionLock.withLock {
                startConfig = repository.getConfig()
                val rawLosses = repository.getConsecutiveLosses()
                val rawDeficit = repository.getSavedRecoveryDeficit()
                val validRecovery = (rawLosses > 0 || rawDeficit > 0.01) &&
                    startConfig.afterLoss != AfterLossMode.KEEP
                savedLosses = if (validRecovery) rawLosses else 0
                savedDeficit = if (validRecovery) rawDeficit else 0.0
                savedStake = if (validRecovery) {
                    repository.getSavedCurrentStake(startConfig.baseStake).coerceAtLeast(startConfig.baseStake)
                } else {
                    startConfig.baseStake
                }
            }
            val config = startConfig
            crashTracker.resetSession()
            if (activeBet == null) {
                lockedRoundKey = null
                lockedAtMs = 0L
                sawCancelOrFlightAfterBet = false
            }

            val prevSession = activeSessionSnapshot ?: repository.getGameSessionSnapshot()
            val carryForwardSession = if (prevSession != null && prevSession.sessionActive && !prevSession.intentionallyStopped && prevSession.hasIdentifiedGameAndPlatform) {
                prevSession.copy(
                    wasAutomationRunning = true,
                    intentionallyStopped = false,
                    currentStake = savedStake,
                    consecutiveLosses = savedLosses,
                    recoveryDeficit = savedDeficit,
                    baseStake = config.baseStake,
                    afterLossMode = config.afterLoss,
                    addAmount = config.addAmount,
                    stopAfterLosses = config.stopAfterLosses,
                    targetMultiplier = config.cashOutTarget.coerceAtLeast(1.01),
                    autoCashOutEnabled = config.gameAutoCashOutEnabled,
                    autoCashOutTarget = config.gameAutoCashOutTarget,
                    updatedAtMs = engineStartedAtMs
                )
            } else {
                GameSessionSnapshot(
                    sessionActive = true,
                    intentionallyStopped = false,
                    wasAutomationRunning = true,
                    handAutoBetEnabled = _state.value.handAutoBetEnabled,
                    bettingMode = config.bettingMode,
                    baseStake = config.baseStake,
                    currentStake = savedStake,
                    consecutiveLosses = savedLosses,
                    recoveryDeficit = savedDeficit,
                    afterLossMode = config.afterLoss,
                    addAmount = config.addAmount,
                    stopAfterLosses = config.stopAfterLosses,
                    targetMultiplier = config.cashOutTarget.coerceAtLeast(1.01),
                    autoCashOutEnabled = config.gameAutoCashOutEnabled,
                    autoCashOutTarget = config.gameAutoCashOutTarget,
                    recoveryState = GameRecoveryState.IDLE,
                    updatedAtMs = engineStartedAtMs
                )
            }
            activeSessionSnapshot = carryForwardSession
            repository.saveGameSessionSnapshot(carryForwardSession)

            _state.update {
                it.copy(
                    isRunning = true,
                    currentStake = savedStake,
                    consecutiveLosses = savedLosses,
                    recoveryDeficit = savedDeficit,
                    monitoredCrashCount = 0,
                    monitorStatusLabel = "Capturing baseline",
                    statusLine = "Looking at the game...",
                    handState = FloatingHandState.WAITING,
                    handStatusText = "Scanning",
                    handAction = BetHandAction.BET,
                    recoveryState = carryForwardSession.recoveryState,
                    timedAutoCashOutEnabled = config.timedAutoCashOutEnabled,
                    timedAutoCashOutSeconds = config.timedAutoCashOutSeconds
                )
            }
            repository.log(
                LogCategory.DETECTION,
                "BetManager monitoring started",
                "Base stake ${StakeCalculator.formatStake(config.baseStake)}"
            )

            // S1 full scan on start (captures initial ribbon baseline without importing old crashes)
            val targetPanel = calibratedBetBounds ?: calibratedHandBounds
            val firstMap = currentScheduler.runScan(ScanReason.START_S1, targetPanel)
            processScreenMap(firstMap, allowAutoBet = true)

            if (_state.value.isRunning && !isTestCoroutineScope()) {
                currentScheduler.startHeartbeat(
                    scope = scope,
                    intervalMs = config.scanHeartbeatMs,
                    preferredBetPanelBoundsProvider = { calibratedBetBounds ?: calibratedHandBounds },
                    onHeartbeatScan = { map ->
                        processScreenMap(map, allowAutoBet = true)
                    }
                )
            }
        }
    }

    fun setHandAutoBetEnabled(enabled: Boolean) {
        repository.setHandAutoBetEnabled(enabled)
        _state.update { it.copy(handAutoBetEnabled = enabled) }
        scope.launch {
            repository.log(
                LogCategory.STRATEGY,
                "BET hand Auto Bet ${if (enabled) "enabled" else "disabled"}"
            )
        }
        if (enabled && _state.value.serviceConnected && !_state.value.isRunning) {
            start()
        }
    }

    fun stop(reason: String = "paused by user") {
        startJob?.cancel()
        startJob = null
        scheduler?.stopHeartbeat()
        invalidateTimedCashOut("Stopped: $reason", markSignatureInvalid = true)
        sessionIntentionallyStopped = true
        lastLoggedRecoveryKey = null
        activeSessionSnapshot = activeSessionSnapshot?.copy(
            sessionActive = false,
            intentionallyStopped = true,
            wasAutomationRunning = false,
            recoveryState = GameRecoveryState.IDLE,
            recoveryStatusMessage = "",
            gameMissingSinceMs = 0L,
            missingScanCount = 0,
            updatedAtMs = System.currentTimeMillis()
        )?.also { repository.saveGameSessionSnapshot(it) }
        _state.update {
            it.copy(
                isRunning = false,
                monitorStatusLabel = "Paused",
                statusLine = "Stopped: $reason",
                handState = if (activeBet != null) FloatingHandState.LOCKED else FloatingHandState.WAITING,
                handStatusText = "Paused",
                handAction = BetHandAction.BET,
                recoveryState = GameRecoveryState.IDLE,
                recoveryStatusMessage = null
            )
        }
        scope.launch {
            repository.log(LogCategory.STRATEGY, "Stopped: $reason")
        }
    }

    fun stopForExit() {
        startJob?.cancel()
        startJob = null
        scheduler?.stopHeartbeat()
        timerTickJob?.cancel()
        timerTickJob = null
        invalidateTimedCashOut("Exited session", markSignatureInvalid = true)
        sessionIntentionallyStopped = true
        lastLoggedRecoveryKey = null
        activeSessionSnapshot = activeSessionSnapshot?.copy(
            sessionActive = false,
            intentionallyStopped = true,
            wasAutomationRunning = false,
            recoveryState = GameRecoveryState.IDLE,
            recoveryStatusMessage = "",
            activeBet = null,
            pendingSettlementBet = null,
            pendingCreatedAtMs = 0L,
            updatedAtMs = System.currentTimeMillis()
        )?.also { repository.saveGameSessionSnapshot(it) }
        releaseBetLock()
        pendingSettlementBet = null
        pendingCreatedAtMs = 0L
        crashTracker.resetSession()
        patternAlertManager?.clearNotifications()
        liveRecordedMultipliers.clear()
        _state.update {
            it.copy(
                isRunning = false,
                monitorStatusLabel = "Exited",
                statusLine = "Exited",
                handState = FloatingHandState.WAITING,
                handStatusText = "Exited",
                handAction = BetHandAction.BET,
                isAlarmActive = false,
                activeAlarmTitle = null,
                recoveryState = GameRecoveryState.IDLE,
                recoveryStatusMessage = null
            )
        }
    }

    /** Restarts the background time-schedule tick (stopped on exit) when the app is launched again. */
    fun resumeAfterLaunch() {
        startPeriodicTimerTick()
    }

    /**
     * Full stop + wipe of the play session (called on EXIT and when the app is closed):
     * cancels monitoring, heartbeat, timers, alarms and notifications, clears session history and progression,
     * and resets UI state to a clean launch state while keeping user settings and strategies.
     */
    suspend fun resetForNewSession() {
        stopForExit()
        scanMutex.withLock {
            progressionLock.withLock {
                activeBet = null
                pendingSettlementBet = null
                pendingCreatedAtMs = 0L
                lockedRoundKey = null
                lockedAtMs = 0L
                sawCancelOrFlightAfterBet = false
                isBetActionPending = false
                previousPhase = GamePhase.UNKNOWN
                lastNonFlightLiveMultiplier = null
                roundCounter = 0L
                activeSessionSnapshot = null
                sessionIntentionallyStopped = false
                lastLoggedRecoveryKey = null
                synchronized(timedStateLock) {
                    timedCashOutSession?.timerJob?.cancel()
                    timedCashOutSession = null
                    timedCashOutInvalidatedSignatures.clear()
                }
                liveRecordedMultipliers.clear()
                consumedPatternSignatures.clear()
                settledBetSignatures.clear()
                crashTracker.resetSession()
                calibratedBetBounds = null
                calibratedHandBounds = null
                runCatching { patternAlertManager?.clearNotifications() }
                runCatching { AlarmAudioController.stopAlarm() }
                repository.clearSessionData()
                val cfg = repository.getConfig()
                val connected = _state.value.serviceConnected
                _state.value = EngineUiState(
                    serviceConnected = connected,
                    statusLine = "Stopped: press Start to watch the game",
                    currentStake = cfg.baseStake,
                    afterLossMode = cfg.afterLoss,
                    targetMultiplier = cfg.cashOutTarget.coerceAtLeast(1.01),
                    timedAutoCashOutEnabled = cfg.timedAutoCashOutEnabled,
                    timedAutoCashOutSeconds = cfg.timedAutoCashOutSeconds,
                    betTargetSummary = "Drag BET hand onto game Bet button"
                )
            }
        }
    }

    private fun releaseBetLock() {
        invalidateTimedCashOut("Bet lock released", markSignatureInvalid = true)
        activeBet = null
        lockedRoundKey = null
        lockedAtMs = 0L
        sawCancelOrFlightAfterBet = false
    }

    /**
     * Releases leftover activeBet / lockedRoundKey when the live game UI or phase transition
     * confirms no bet is currently active (e.g., Cancel is gone & Bet is enabled in BETTING_OPEN,
     * plane flew & returned to BETTING_OPEN without a readable crash text, or fallback timeout).
     * Preserves any just-finished activeBet in [pendingSettlementBet] so if the game ribbon
     * updates 1 scan later, the loss/win still settles cleanly for Double / Add / Keep progression.
     */
    private fun clearStaleBetLockIfNeeded(
        map: ScreenMap,
        nowMs: Long = System.currentTimeMillis(),
        forceRecoveredCheck: Boolean = false
    ): Boolean {
        if (activeBet == null && lockedRoundKey == null) return false
        // Never release or expire a live bet lock while off the game screen or recovering
        if (!map.gameWindowFound) return false

        if (map.cancelButton != null || map.phase == GamePhase.IN_FLIGHT || map.phase == GamePhase.CRASHED) {
            sawCancelOrFlightAfterBet = true
        }
        // If Cancel button is actively visible for the panel, the bet is genuinely still active.
        if (map.cancelButton != null) return false

        val refTs = activeBet?.placedAtMs ?: lockedAtMs
        val elapsedMs = if (refTs > 0L) nowMs - refTs else Long.MAX_VALUE
        val transitionedToNewBetting = map.phase == GamePhase.BETTING_OPEN &&
            (previousPhase == GamePhase.IN_FLIGHT || previousPhase == GamePhase.CRASHED)
        val openBetButtonProvesIdle = map.phase == GamePhase.BETTING_OPEN &&
            map.betButton?.isEnabled == true &&
            (sawCancelOrFlightAfterBet || forceRecoveredCheck || elapsedMs >= 2_500L)
        val canvasFallbackCleared = map.betButton == null &&
            map.phase != GamePhase.IN_FLIGHT &&
            ((sawCancelOrFlightAfterBet && map.phase == GamePhase.BETTING_OPEN) || elapsedMs >= 12_000L)

        if (transitionedToNewBetting || openBetButtonProvesIdle || canvasFallbackCleared) {
            val currentActive = activeBet
            if (currentActive != null && (sawCancelOrFlightAfterBet || transitionedToNewBetting || forceRecoveredCheck || elapsedMs >= 1_500L)) {
                pendingSettlementBet = currentActive
                pendingCreatedAtMs = nowMs
            }
            releaseBetLock()
            return true
        }
        return false
    }

    suspend fun handleScreenEvent(map: ScreenMap) {
        initJob?.join()
        startJob?.join()
        processScreenMap(map, allowAutoBet = _state.value.isRunning)
    }

    /**
     * Called when user drags the floating BET hand over the game screen and drops it.
     * Scans accessibility nodes under [handBounds] to detect the game's Bet button,
     * saves calibration (or falls back to hand coordinates over active game windows),
     * and executes the verified Edit Stake & Bet real touch click.
     */
    fun onBetHandDraggedAndDropped(
        handBounds: RectBounds,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        val currentDriver = driver
        val currentScheduler = scheduler
        if (!_state.value.serviceConnected || currentDriver == null || currentScheduler == null) {
            onResult?.invoke(false, "Enable BetManager Accessibility Service first")
            return
        }

        scope.launch {
            initJob?.join()
            startJob?.join()
            val detected = currentDriver.detectBetTargetAt(handBounds)
            if (detected == null) {
                val hasExternalSurface = currentDriver.hasExternalWindowAt(handBounds)
                if (!hasExternalSurface) {
                    repository.log(
                        LogCategory.SKIP,
                        "No Bet button under BET hand",
                        "Dropped at ${handBounds.centerX.toInt()},${handBounds.centerY.toInt()}"
                    )
                    _state.update {
                        it.copy(
                            betTargetDetected = (calibratedBetBounds ?: calibratedHandBounds) != null,
                            betTargetSummary = "No Bet button under hand — drag over Bet button"
                        )
                    }
                    onResult?.invoke(false, "Drag BET hand directly over the game Bet button")
                    return@launch
                }

                // Canvas / WebView surface without exposed button node: calibrate exact drop coordinates
                calibratedHandBounds = handBounds
                calibratedBetBounds = handBounds
                repository.saveCalibratedHandBounds(handBounds.left, handBounds.top, handBounds.right, handBounds.bottom)
                repository.saveCalibratedBetBounds(handBounds.left, handBounds.top, handBounds.right, handBounds.bottom)
                repository.log(
                    LogCategory.DETECTION,
                    "BET hand coordinate target calibrated",
                    "Center=${handBounds.centerX.toInt()},${handBounds.centerY.toInt()}"
                )

                val freshMap = currentScheduler.runScan(ScanReason.PRE_BET_S2, handBounds)
                processScreenMap(freshMap, allowAutoBet = false)
                _state.update {
                    it.copy(
                        betTargetDetected = true,
                        betTargetSummary = "Hand target calibrated (${handBounds.centerX.toInt()}, ${handBounds.centerY.toInt()})"
                    )
                }

                if (activeBet != null || freshMap.cancelButton != null) {
                    onResult?.invoke(false, "Hand calibrated — round bet already active")
                    return@launch
                }
                if (freshMap.phase == GamePhase.IN_FLIGHT) {
                    onResult?.invoke(true, "Hand calibrated — waiting for next round")
                    return@launch
                }

                executeDirectCoordinateOrButtonClick(
                    betButton = null,
                    fallbackBounds = handBounds,
                    map = freshMap,
                    strategyName = "BET Hand Drag",
                    onResult = onResult
                )
                return@launch
            }

            calibratedBetBounds = detected.betButton.bounds
            calibratedHandBounds = handBounds
            repository.saveCalibratedBetBounds(
                detected.betButton.bounds.left,
                detected.betButton.bounds.top,
                detected.betButton.bounds.right,
                detected.betButton.bounds.bottom
            )
            repository.saveCalibratedHandBounds(handBounds.left, handBounds.top, handBounds.right, handBounds.bottom)
            repository.log(
                LogCategory.DETECTION,
                detected.matchReason,
                "Panel ${detected.panelIndex} bounds=${detected.betButton.bounds}"
            )

            val freshMap = currentScheduler.runScan(ScanReason.PRE_BET_S2, detected.betButton.bounds)
            processScreenMap(freshMap, allowAutoBet = false)

            _state.update {
                it.copy(
                    betTargetDetected = true,
                    betTargetSummary = detected.matchReason
                )
            }

            if (activeBet != null || freshMap.cancelButton != null) {
                onResult?.invoke(false, "Bet button detected — round bet already active")
                return@launch
            }

            if (freshMap.phase == GamePhase.IN_FLIGHT || freshMap.betButton?.isEnabled == false) {
                onResult?.invoke(true, "Bet button detected — waiting for betting window")
                return@launch
            }

            if (freshMap.stakeField != null && freshMap.phase == GamePhase.BETTING_OPEN) {
                executeBetForMap(
                    map = freshMap,
                    manualOverrideDecision = StrategyDecision(true, "BET Hand Drag", detected.matchReason),
                    isManualTrigger = true,
                    preferredBetBounds = detected.betButton.bounds,
                    onResult = onResult
                )
            } else {
                executeDirectCoordinateOrButtonClick(
                    betButton = freshMap.betButton ?: detected.betButton,
                    fallbackBounds = handBounds,
                    map = freshMap,
                    strategyName = "BET Hand Drag",
                    onResult = onResult
                )
            }
        }
    }

    /**
     * Triggered when user manually taps the floating BET hand.
     * Enforces the verified BetSequence when Bet + Stake box are exposed, or real coordinate tap
     * on the calibrated hand target when the game renders on Canvas without an editable node.
     */
    fun triggerManualHandBet(onResult: ((Boolean, String) -> Unit)? = null) {
        if (!_state.value.serviceConnected) {
            onResult?.invoke(false, "Accessibility service not connected")
            return
        }
        scope.launch {
            initJob?.join()
            startJob?.join()
            val targetBounds = calibratedBetBounds ?: calibratedHandBounds
            val map = scheduler?.runScan(ScanReason.PRE_BET_S2, targetBounds)
                ?: return@launch

            processScreenMap(map, allowAutoBet = false)

            if (activeBet != null || map.cancelButton != null) {
                repository.log(LogCategory.SKIP, "Floating BET hand locked for current round")
                onResult?.invoke(false, "Bet already active for current round")
                return@launch
            }

            if (map.phase == GamePhase.IN_FLIGHT) {
                onResult?.invoke(false, "Plane in flight — wait for next betting window")
                return@launch
            }

            if (map.betButton != null && map.stakeField != null && map.phase == GamePhase.BETTING_OPEN) {
                executeBetForMap(
                    map = map,
                    manualOverrideDecision = StrategyDecision(true, "Manual BET Hand", "Floating BET hand tapped"),
                    isManualTrigger = true,
                    preferredBetBounds = targetBounds,
                    onResult = onResult
                )
            } else if (map.betButton != null && map.betButton.isEnabled) {
                executeDirectCoordinateOrButtonClick(
                    betButton = map.betButton,
                    fallbackBounds = targetBounds ?: map.betButton.bounds,
                    map = map,
                    strategyName = "Manual BET Hand",
                    onResult = onResult
                )
            } else if (targetBounds != null) {
                executeDirectCoordinateOrButtonClick(
                    betButton = null,
                    fallbackBounds = targetBounds,
                    map = map,
                    strategyName = "Manual BET Hand",
                    onResult = onResult
                )
            } else {
                executeBetForMap(
                    map = map,
                    manualOverrideDecision = StrategyDecision(true, "Manual BET Hand", "Floating BET hand tapped"),
                    isManualTrigger = true,
                    preferredBetBounds = targetBounds,
                    onResult = onResult
                )
            }
        }
    }

    suspend fun processScreenMap(map: ScreenMap, allowAutoBet: Boolean) = scanMutex.withLock {
        val nowMs = System.currentTimeMillis()
        val eventTimeMs = map.timestampMs.takeIf { it > 0L } ?: nowMs
        val config = repository.getConfig()
        val rules = repository.getRules()

        // Capture identified platform/game into persistent session snapshot as soon as the active game is seen
        val currentlyRunning = _state.value.isRunning
        if (currentlyRunning && !sessionIntentionallyStopped) {
            val currentSnap = activeSessionSnapshot
            if ((currentSnap == null || !currentSnap.hasIdentifiedGameAndPlatform) && map.gameWindowFound) {
                val identified = buildUpdatedSessionSnapshot(
                    base = currentSnap,
                    map = map,
                    config = config,
                    eventTimeMs = eventTimeMs,
                    recoveryState = GameRecoveryState.SESSION_ACTIVE
                )
                activeSessionSnapshot = identified
                repository.saveGameSessionSnapshot(identified)
            }
        }

        val recoveryEval = if (currentlyRunning && !sessionIntentionallyStopped &&
            activeSessionSnapshot?.let { it.sessionActive && !it.intentionallyStopped && it.hasIdentifiedGameAndPlatform } == true
        ) {
            recoveryManager.evaluate(
                saved = activeSessionSnapshot,
                map = map,
                isRunning = currentlyRunning,
                driver = driver,
                eventTimeMs = eventTimeMs
            ).also { eval ->
                eval.updatedSnapshot?.let { updated ->
                    val synced = syncSessionFields(updated, config, map, eventTimeMs)
                    if (synced != activeSessionSnapshot) {
                        activeSessionSnapshot = synced
                        repository.saveGameSessionSnapshot(synced)
                    }
                }
                if (!eval.logMessage.isNullOrBlank()) {
                    val key = "${eval.recoveryState.name}:${eval.logMessage}"
                    if (key != lastLoggedRecoveryKey) {
                        lastLoggedRecoveryKey = key
                        repository.log(eval.logCategory, eval.logMessage)
                    }
                }
            }
        } else {
            null
        }

        val effectiveGameValid = !(recoveryEval?.pauseCrashTracking ?: false)
        if (effectiveGameValid) {
            activeBet = enrichBetWithScreenEvidence(activeBet, map)
            pendingSettlementBet = enrichBetWithScreenEvidence(pendingSettlementBet, map)
        }

        val pending = pendingSettlementBet
        if (pending != null &&
            map.gameWindowFound &&
            effectiveGameValid &&
            pendingCreatedAtMs > 0L &&
            nowMs - pendingCreatedAtMs > 12_000L
        ) {
            pendingSettlementBet = null
            pendingCreatedAtMs = 0L
            settleWithoutCrashRead(pending, config, map)
            persistSnapshotAfterChange(config, map, eventTimeMs)
        }

        // Track crashed multipliers whenever running OR whenever an active/pending bet awaits settlement (paused during recovery/external app)
        val crashUpdate = if (effectiveGameValid && (_state.value.isRunning || activeBet != null || pendingSettlementBet != null)) {
            crashTracker.onScreenSnapshot(map, nowMs)
        } else {
            CrashMonitorUpdate(
                newCrashMultipliers = emptyList(),
                status = crashTracker.status,
                monitoredCrashCount = crashTracker.monitoredCrashCount,
                latestCrashMultiplier = crashTracker.latestCrashMultiplier,
                summary = recoveryEval?.statusMessage ?: "Paused"
            )
        }

        // Only append newly confirmed live crashes (no bulk-importing pre-existing ribbon history)
        val wasRunningBeforeCrash = _state.value.isRunning
        val lastNewIdx = crashUpdate.newCrashMultipliers.lastIndex
        crashUpdate.newCrashMultipliers.forEachIndexed { idx, crashMult ->
            liveRecordedMultipliers.add(0, crashMult)
            while (liveRecordedMultipliers.size > 50) {
                liveRecordedMultipliers.removeAt(liveRecordedMultipliers.size - 1)
            }
            val adapter = GameAdapterRegistry.resolveForScreenMap(map)
            val sampledHex = map.ribbonChipColors.getOrNull(idx)
            val (colorHex, colorCat, isPixelVerified) = adapter.detectMultiplierColor(
                pixelSampleHex = sampledHex,
                multiplier = crashMult,
                lowThreshold = config.lowThreshold,
                bigThreshold = config.bigThreshold
            )
            val ts = nowMs + idx
            val dedupKey = CrashRecord.buildDedupKey(
                gameId = adapter.gameId,
                roundIdentifier = null,
                crashTimestamp = ts,
                multiplier = crashMult,
                sequenceIndex = idx
            )
            repository.insertConfirmedCrashIfAbsent(
                crashRecord = CrashRecord(
                    gameId = adapter.gameId,
                    gameName = adapter.displayedGameName,
                    multiplier = crashMult,
                    detectedColorHex = colorHex,
                    colorCategory = colorCat,
                    isPixelColorVerified = isPixelVerified,
                    crashTimestamp = ts,
                    hourStartTimestamp = CalendarHourUtils.hourStartFor(ts),
                    sourcePackage = map.packageName,
                    dedupKey = dedupKey
                ),
                multiplierRecord = MultiplierRecord(
                    gameId = adapter.gameId,
                    multiplier = crashMult,
                    crashTimestamp = ts,
                    observationTimestampMs = ts,
                    platform = map.siteUrl.ifBlank { adapter.displayedGameName },
                    dedupKey = dedupKey,
                    sequenceIndex = idx
                )
            )
            recordCurrentCrashAndSettle(
                crashMult = crashMult,
                siteUrl = map.siteUrl,
                config = config,
                latestMap = map,
                recordTimestampMs = ts,
                settleBet = idx == lastNewIdx
            )
        }

        // Evaluate user-configured CustomPatternStrategy rules + time schedules against CrashRecords
        val customStrategies = repository.getCustomStrategies()
        val allCrashRecords = if (customStrategies.isNotEmpty()) repository.getCrashRecords() else emptyList()
        var updatedCustomStrategies = customStrategies
        var customMatchedProgress: PatternProgress? = null
        var customTriggeredDecision: StrategyDecision? = null
        if (customStrategies.isNotEmpty()) {
            val stratById = customStrategies.associateBy { it.id }
            val crashBatch = if (allCrashRecords.isNotEmpty()) {
                patternDetectionEngine.evaluateStrategiesOnCrashRecords(
                    strategies = customStrategies,
                    crashRecords = allCrashRecords,
                    lowThreshold = config.lowThreshold,
                    bigThreshold = config.bigThreshold,
                    nowMs = nowMs
                )
            } else {
                CrashPatternEvaluationBatch(customStrategies, emptyList(), emptyList())
            }
            val timeBatch = patternDetectionEngine.evaluateTimeSchedulesTick(
                strategies = crashBatch.updatedStrategies,
                crashRecords = allCrashRecords,
                bigThreshold = config.bigThreshold,
                nowMs = nowMs
            )

            updatedCustomStrategies = timeBatch.updatedStrategies
            timeBatch.updatedStrategies.forEach { upd ->
                val orig = stratById[upd.id]
                if (orig == null || orig != upd) {
                    repository.updateCustomStrategy(upd)
                }
            }
            val allOccs = crashBatch.newOccurrences + timeBatch.newOccurrences
            if (allOccs.isNotEmpty()) {
                repository.recordPatternOccurrences(allOccs)
            }
            val allEvents = crashBatch.events + timeBatch.events
            if (allEvents.isNotEmpty()) {
                val notifSettings = repository.getNotificationSettings()
                allEvents.forEach { ev ->
                    strategyNotificationManager?.dispatchPatternAlert(ev, notifSettings, nowMs)
                    if (ev.notificationType == StrategyNotificationType.STRATEGY_REACHED &&
                        ev.occurrenceKey !in consumedPatternSignatures &&
                        customTriggeredDecision == null
                    ) {
                        val isLiveEvent = crashUpdate.newCrashMultipliers.isNotEmpty() ||
                            (engineStartedAtMs > 0 && ev.timestampMs >= engineStartedAtMs)
                        customTriggeredDecision = StrategyDecision(
                            shouldBet = isLiveEvent && config.bettingMode == BettingMode.USE_STRATEGY_RULES,
                            triggeredRuleName = ev.strategy.name,
                            reason = ev.message
                        )
                        customMatchedProgress = PatternProgress(
                            ruleName = ev.strategy.name,
                            matchedCount = 1,
                            requiredCount = 1,
                            isMatched = true,
                            signalStage = PatternSignalStage.HIGH_SIGNAL,
                            statusText = "PATTERN MET: ${ev.strategy.name}",
                            triggerSignature = ev.occurrenceKey
                        )
                    }
                }
            }
            if (customMatchedProgress == null) {
                val activeReached = timeBatch.updatedStrategies.firstOrNull {
                    it.isEnabled && it.currentlyReached &&
                        !it.lastTriggeredOccurrenceKey.isNullOrBlank() &&
                        it.lastTriggeredOccurrenceKey !in consumedPatternSignatures
                }
                if (activeReached != null) {
                    val sig = activeReached.lastTriggeredOccurrenceKey!!
                    val isLiveEvent = crashUpdate.newCrashMultipliers.isNotEmpty() ||
                        (engineStartedAtMs > 0 && activeReached.lastNotifiedAtMs >= engineStartedAtMs)
                    customTriggeredDecision = StrategyDecision(
                        shouldBet = isLiveEvent && config.bettingMode == BettingMode.USE_STRATEGY_RULES,
                        triggeredRuleName = activeReached.name,
                        reason = "Custom strategy active: ${activeReached.summaryDescription()}"
                    )
                    customMatchedProgress = PatternProgress(
                        ruleName = activeReached.name,
                        matchedCount = 1,
                        requiredCount = 1,
                        isMatched = true,
                        signalStage = PatternSignalStage.HIGH_SIGNAL,
                        statusText = "PATTERN MET: ${activeReached.name}",
                        triggerSignature = sig
                    )
                }
            }
        }

        // Release stale bet/round locks whenever live UI or phase confirms no bet is active
        if (!(recoveryEval?.suppressStaleBetClear ?: false)) {
            val movedToPending = clearStaleBetLockIfNeeded(
                map = map,
                nowMs = nowMs,
                forceRecoveredCheck = recoveryEval?.justRecoveredGame == true
            )
            if (movedToPending) {
                persistSnapshotAfterChange(config, map, eventTimeMs)
            }
            if (recoveryEval?.justRecoveredGame == true && pendingSettlementBet != null) {
                val recoveredPending = pendingSettlementBet!!
                val preCheckOutcome = resolveVerifiedOutcome(recoveredPending, 0.0, map, crashKnown = false)
                if (preCheckOutcome.won != null) {
                    pendingSettlementBet = null
                    pendingCreatedAtMs = 0L
                    settleWithoutCrashRead(recoveredPending, config, map)
                    persistSnapshotAfterChange(config, map, eventTimeMs)
                }
            }
        }
        reconcileTimedCashOutForMap(
            map = map,
            config = config,
            recoveryEval = recoveryEval,
            crashUpdate = crashUpdate
        )

        if (effectiveGameValid) {
            previousPhase = map.phase
            if (map.phase != GamePhase.IN_FLIGHT) {
                lastNonFlightLiveMultiplier = map.liveMultiplier
            }
        }

        val recentRounds = repository.getRecentRounds()
        val legacyEvalResult = if (liveRecordedMultipliers.isNotEmpty()) {
            StrategyEvaluator.evaluateFromMultipliers(
                config = config,
                rules = rules,
                multipliersNewestFirst = liveRecordedMultipliers,
                consumedSignatures = consumedPatternSignatures,
                nowMs = nowMs
            )
        } else {
            StrategyEvaluator.evaluateWithProgress(
                config = config,
                rules = rules,
                recentRoundsNewestFirst = recentRounds,
                consumedSignatures = consumedPatternSignatures,
                nowMs = nowMs
            )
        }
        val hasAnyCustomStrategy = updatedCustomStrategies.isNotEmpty()
        val hasActiveCustomStrategy = updatedCustomStrategies.any { it.isEnabled }
        val effectiveDecision = when {
            config.bettingMode == BettingMode.BET_EVERY_ROUND -> legacyEvalResult.decision
            hasActiveCustomStrategy -> customTriggeredDecision ?: StrategyDecision(
                shouldBet = false,
                triggeredRuleName = null,
                reason = "Waiting for qualifying live pattern"
            )
            hasAnyCustomStrategy -> StrategyDecision(
                shouldBet = false,
                triggeredRuleName = null,
                reason = "All configured strategies are OFF"
            )
            rules.any { it.enabled } -> legacyEvalResult.decision
            else -> StrategyDecision(
                shouldBet = false,
                triggeredRuleName = null,
                reason = "No active strategies enabled"
            )
        }
        val effectiveProgress = when {
            config.bettingMode == BettingMode.BET_EVERY_ROUND -> legacyEvalResult.primaryProgress
            customMatchedProgress != null -> customMatchedProgress
            hasAnyCustomStrategy -> patternDetectionEngine.computeCustomStrategiesProgress(
                strategies = updatedCustomStrategies,
                crashRecords = allCrashRecords,
                nowMs = nowMs
            )
            rules.any { it.enabled } -> legacyEvalResult.primaryProgress
            else -> PatternProgress(
                ruleName = "No Strategies",
                matchedCount = 0,
                requiredCount = 1,
                isMatched = false,
                signalStage = PatternSignalStage.NONE,
                statusText = "No strategy configured — add one in Strategy tab"
            )
        }
        val evalResult = legacyEvalResult.copy(
            decision = effectiveDecision,
            primaryProgress = effectiveProgress
        )
        val decision = evalResult.decision

        // Dispatch pattern alerts: High Signal (time to bet alarm) or Pre-Signal (approaching warning)
        patternAlertManager?.processPatternProgress(
            progress = evalResult.primaryProgress,
            gameSite = map.siteUrl.ifBlank { map.gameName }
        )

        val calibratedTarget = calibratedBetBounds ?: calibratedHandBounds
        val betButtonReady = map.phase == GamePhase.BETTING_OPEN &&
            map.cancelButton == null &&
            (map.betButton?.isEnabled == true || (calibratedTarget != null && map.stakeField != null))
        val handState = when {
            activeBet != null || map.cancelButton != null -> FloatingHandState.LOCKED
            betButtonReady && (decision.shouldBet || !_state.value.isRunning) -> FloatingHandState.READY
            else -> FloatingHandState.WAITING
        }
        val handStatusText = when (handState) {
            FloatingHandState.LOCKED -> "Locked"
            FloatingHandState.READY -> if (evalResult.primaryProgress.isMatched) "Pattern Ready" else if (calibratedTarget != null) "Target Ready" else "Ready to Bet"
            FloatingHandState.WAITING -> "Waiting"
        }

        val monitorLabel = when (crashUpdate.status) {
            CrashMonitorStatus.IDLE -> if (_state.value.isRunning) "Scanning" else "Idle"
            CrashMonitorStatus.BASELINE_CAPTURED -> "Baseline set (${crashUpdate.monitoredCrashCount} new)"
            CrashMonitorStatus.TRACKING_LIVE -> "Live (${crashUpdate.monitoredCrashCount} crashes)"
        }

        _state.update {
            val syncedStake = if (!it.isRunning && it.consecutiveLosses == 0 && it.recoveryDeficit <= 0.01 && config.resetAfterWin && activeBet == null && pendingSettlementBet == null) {
                config.baseStake
            } else {
                it.currentStake
            }
            val displayGameName = if (!map.gameWindowFound && activeSessionSnapshot?.gameTitle?.isNotBlank() == true) {
                activeSessionSnapshot!!.gameTitle
            } else {
                map.gameName
            }
            val displaySiteUrl = if (!map.gameWindowFound && activeSessionSnapshot?.siteName?.isNotBlank() == true) {
                activeSessionSnapshot!!.siteName
            } else {
                map.siteUrl
            }
            val nextRecoveryState = recoveryEval?.recoveryState ?: it.recoveryState
            val nextRecoveryMsg = recoveryEval?.statusMessage
            val nextStatusLine = when {
                wasRunningBeforeCrash && !it.isRunning && it.statusLine.startsWith("Stopped:") -> it.statusLine
                !nextRecoveryMsg.isNullOrBlank() -> nextRecoveryMsg
                else -> buildStatusLine(map, decision, crashUpdate)
            }
            it.copy(
                gameName = displayGameName,
                siteUrl = displaySiteUrl,
                balance = map.balance ?: it.balance,
                currency = map.currency,
                currentStake = syncedStake,
                afterLossMode = config.afterLoss,
                targetMultiplier = config.cashOutTarget.coerceAtLeast(1.01),
                phase = map.phase,
                liveMultiplier = map.liveMultiplier,
                latestCrashMultiplier = crashUpdate.latestCrashMultiplier ?: it.latestCrashMultiplier,
                monitoredCrashCount = crashUpdate.monitoredCrashCount,
                monitorStatusLabel = monitorLabel,
                handState = handState,
                handStatusText = if (it.handAction == BetHandAction.TIMED_CASHOUT && isBetActionPending) "Cash Out" else handStatusText,
                lastRoundId = if (crashUpdate.newCrashMultipliers.isNotEmpty()) {
                    "R-$roundCounter"
                } else {
                    it.lastRoundId
                },
                recordedMultipliers = liveRecordedMultipliers.toList(),
                patternProgress = evalResult.primaryProgress,
                patternSignalStage = evalResult.primaryProgress.signalStage,
                isPatternMatched = evalResult.primaryProgress.isMatched && !evalResult.primaryProgress.isConsumed,
                activeStrategyName = evalResult.primaryProgress.ruleName,
                recoveryState = nextRecoveryState,
                recoveryStatusMessage = nextRecoveryMsg,
                timedAutoCashOutEnabled = config.timedAutoCashOutEnabled,
                timedAutoCashOutSeconds = config.timedAutoCashOutSeconds,
                statusLine = nextStatusLine
            )
        }

        if (currentlyRunning && !sessionIntentionallyStopped && map.gameWindowFound && effectiveGameValid) {
            persistSnapshotAfterChange(config, map, eventTimeMs)
        }

        val roundKey = computeRoundKey(map)
        val allowByRecovery = !(recoveryEval?.blockAutoBet ?: false) && !(recoveryEval?.justRecoveredGame ?: false)
        // Auto-bet strictly gated on running state, recovery readiness, betting open, no active/pending bet, round unattempted, and pattern matched
        val canAutoBet = allowAutoBet &&
            allowByRecovery &&
            _state.value.isRunning &&
            map.phase == GamePhase.BETTING_OPEN &&
            map.cancelButton == null &&
            activeBet == null &&
            pendingSettlementBet == null &&
            !isBetActionPending &&
            lockedRoundKey != roundKey &&
            decision.shouldBet

        if (canAutoBet) {
            if (map.stakeField != null && (map.betButton != null || calibratedTarget != null)) {
                executeBetForMap(
                    map = map,
                    manualOverrideDecision = null,
                    isManualTrigger = false,
                    preferredBetBounds = calibratedTarget ?: map.betButton?.bounds,
                    customDecisionOverride = customTriggeredDecision,
                    customProgressOverride = customMatchedProgress
                )
            }
        }
    }

    private suspend fun executeBetForMap(
        map: ScreenMap,
        manualOverrideDecision: StrategyDecision?,
        isManualTrigger: Boolean = false,
        preferredBetBounds: RectBounds? = null,
        customDecisionOverride: StrategyDecision? = null,
        customProgressOverride: PatternProgress? = null,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        val seq = betSequence ?: return
        val config = repository.getConfig()
        val rules = repository.getRules()
        val recentRounds = repository.getRecentRounds()

        sequenceMutex.withLock {
            val nowMs = System.currentTimeMillis()
            clearStaleBetLockIfNeeded(map, nowMs)
            if (activeBet != null || map.cancelButton != null || isBetActionPending) {
                onResult?.invoke(false, "Bet already active for this round")
                return
            }

            val evalResult = if (liveRecordedMultipliers.isNotEmpty()) {
                StrategyEvaluator.evaluateFromMultipliers(
                    config = config,
                    rules = rules,
                    multipliersNewestFirst = liveRecordedMultipliers,
                    consumedSignatures = consumedPatternSignatures,
                    nowMs = nowMs
                )
            } else {
                StrategyEvaluator.evaluateWithProgress(
                    config = config,
                    rules = rules,
                    recentRoundsNewestFirst = recentRounds,
                    consumedSignatures = consumedPatternSignatures,
                    nowMs = nowMs
                )
            }
            val customStrategiesList = repository.getCustomStrategies()
            val gatedLegacyOrCustom = if (manualOverrideDecision == null &&
                customDecisionOverride == null &&
                config.bettingMode != BettingMode.BET_EVERY_ROUND &&
                customStrategiesList.isNotEmpty()
            ) {
                StrategyDecision(false, null, "Waiting for qualifying live pattern")
            } else {
                evalResult.decision
            }
            val decision = manualOverrideDecision ?: customDecisionOverride ?: gatedLegacyOrCustom
            val effectiveProgress = customProgressOverride ?: evalResult.primaryProgress

            val roundKey = computeRoundKey(map)
            if (lockedRoundKey == roundKey) {
                onResult?.invoke(false, "Bet already attempted for this round")
                return
            }

            val stake = progressionLock.withLock { _state.value.currentStake }
            val todayProfit = repository.getTodayProfit()
            val balanceBefore = map.balance

            isBetActionPending = true
            try {
                val result = seq.execute(
                    config = config,
                    stake = stake,
                    isRunning = _state.value.isRunning,
                    hasActiveBet = activeBet != null,
                    handLockedForRound = lockedRoundKey == roundKey,
                    todayProfit = todayProfit,
                    decision = decision,
                    isManualTrigger = isManualTrigger,
                    preferredBetBounds = preferredBetBounds
                )

                if (result.confirmed) {
                    val placedAt = System.currentTimeMillis()
                    invalidateTimedCashOut("New bet confirmed for round", markSignatureInvalid = false)
                    if (effectiveProgress.triggerSignature.isNotBlank()) {
                        consumedPatternSignatures.add(effectiveProgress.triggerSignature)
                        repository.saveConsumedTriggerSignature(effectiveProgress.triggerSignature)
                    }
                    activeBet = ActiveBetRecord(
                        roundSignature = roundKey,
                        stake = stake,
                        targetMultiplier = config.cashOutTarget.coerceAtLeast(1.01),
                        strategyName = decision.triggeredRuleName,
                        placedAtMs = placedAt,
                        balanceBeforeBet = balanceBefore,
                        autoCashOutStateAtBet = result.verifiedAutoCashOutState,
                        autoCashOutTargetAtBet = result.verifiedAutoCashOutTarget
                    )
                    pendingSettlementBet = null
                    lockedRoundKey = roundKey
                    lockedAtMs = placedAt
                    sawCancelOrFlightAfterBet = false
                    markRuleTriggeredIfNeeded(rules, decision.triggeredRuleName, placedAt)
                    persistSnapshotAfterChange(config, map, placedAt)
                    _state.update {
                        it.copy(
                            handState = FloatingHandState.LOCKED,
                            handStatusText = "Locked",
                            handAction = BetHandAction.BET,
                            statusLine = "Bet placed ${StakeCalculator.formatStake(stake)}"
                        )
                    }
                    onResult?.invoke(true, result.reason)
                } else {
                    val stoppedByLimit = result.reason.startsWith("Stopped:")
                    if (stoppedByLimit) {
                        stop(result.reason.removePrefix("Stopped:").trim())
                    } else {
                        _state.update { it.copy(statusLine = result.reason) }
                    }
                    onResult?.invoke(false, result.reason)
                }
            } finally {
                isBetActionPending = false
            }
        }
    }

    private suspend fun executeDirectCoordinateOrButtonClick(
        betButton: com.example.service.UiTarget?,
        fallbackBounds: RectBounds,
        map: ScreenMap,
        strategyName: String,
        isManualTrigger: Boolean = true,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        if (map.phase != GamePhase.BETTING_OPEN) {
            val reason = "Phase is ${map.phase.name}, betting not open"
            _state.update { it.copy(statusLine = reason) }
            onResult?.invoke(false, reason)
            return
        }
        if (map.stakeField == null) {
            val err = "Stake field not found — calibrated coordinate cannot bypass stake verification"
            _state.update { it.copy(statusLine = err) }
            repository.log(LogCategory.ERROR, err, "Coordinate tap blocked: missing stake input")
            onResult?.invoke(false, err)
            return
        }

        executeBetForMap(
            map = map,
            manualOverrideDecision = StrategyDecision(true, strategyName, "Calibrated target tap"),
            isManualTrigger = isManualTrigger,
            preferredBetBounds = betButton?.bounds ?: fallbackBounds,
            onResult = onResult
        )
    }

    private suspend fun markRuleTriggeredIfNeeded(
        rules: List<com.example.data.model.StrategyRule>,
        triggeredRuleName: String?,
        nowMs: Long
    ) {
        if (triggeredRuleName.isNullOrBlank()) return
        val matched = rules.firstOrNull {
            it.enabled && it.cooldownSeconds > 0 && it.name == triggeredRuleName
        } ?: return
        repository.updateRule(matched.copy(lastTriggeredAtMs = nowMs))
    }

    private fun enrichBetWithScreenEvidence(bet: ActiveBetRecord?, map: ScreenMap): ActiveBetRecord? {
        if (bet == null) return null
        val updatedCashMult = map.cashedOutMultiplier ?: bet.observedCashOutMultiplier
        val updatedWinAmt = map.winBannerAmount ?: bet.observedWinAmount
        val updatedBal = map.balance ?: bet.latestObservedBalance
        val updatedAfterConfirm = bet.balanceAfterConfirm ?: if (map.cancelButton != null && map.balance != null) map.balance else null
        return bet.copy(
            observedCashOutMultiplier = updatedCashMult,
            observedWinAmount = updatedWinAmt,
            latestObservedBalance = updatedBal,
            balanceAfterConfirm = updatedAfterConfirm
        )
    }

    private data class VerifiedSettlementOutcome(
        val won: Boolean?,
        val profitDelta: Double,
        val effectiveTarget: Double,
        val reason: String
    )

    private fun resolveVerifiedOutcome(
        bet: ActiveBetRecord,
        crashMult: Double,
        latestMap: ScreenMap,
        crashKnown: Boolean = true
    ): VerifiedSettlementOutcome {
        val enriched = enrichBetWithScreenEvidence(bet, latestMap)!!
        val obsCashMult = enriched.observedCashOutMultiplier
        val obsWinAmt = enriched.observedWinAmount
        val autoState = enriched.autoCashOutStateAtBet
        val autoTarget = enriched.autoCashOutTargetAtBet
        val balBefore = enriched.balanceBeforeBet
        val balAfterConfirm = enriched.balanceAfterConfirm
        val balNow = enriched.latestObservedBalance

        fun plausible(x: Double) = !crashKnown || crashMult + 0.02 >= x

        if (obsCashMult != null && plausible(obsCashMult)) {
            val profit = obsWinAmt?.let { it - bet.stake } ?: (bet.stake * (obsCashMult - 1.0))
            return VerifiedSettlementOutcome(
                won = true,
                profitDelta = profit,
                effectiveTarget = obsCashMult,
                reason = "Verified cashout ${StakeCalculator.formatStake(obsCashMult)}x"
            )
        }
        if (obsWinAmt != null && obsWinAmt > bet.stake && plausible((obsWinAmt / bet.stake).coerceAtLeast(1.01))) {
            val profit = obsWinAmt - bet.stake
            val effTarget = (obsWinAmt / bet.stake).coerceAtLeast(1.01)
            return VerifiedSettlementOutcome(
                won = true,
                profitDelta = profit,
                effectiveTarget = effTarget,
                reason = "Verified win banner +${StakeCalculator.formatStake(profit)}"
            )
        }
        if (autoState == SwitchState.ON && autoTarget != null && autoTarget >= 1.01) {
            val won = crashMult >= autoTarget
            val profit = if (won) bet.stake * (autoTarget - 1.0) else -bet.stake
            return VerifiedSettlementOutcome(
                won = won,
                profitDelta = profit,
                effectiveTarget = autoTarget,
                reason = "Verified via built-in Auto Cash Out ${StakeCalculator.formatStake(autoTarget)}x"
            )
        }
        if (balAfterConfirm != null && balNow != null && (balNow - balAfterConfirm) >= bet.stake * 1.01 &&
            plausible(((balNow - balAfterConfirm) / bet.stake).coerceAtLeast(1.01))
        ) {
            val payout = balNow - balAfterConfirm
            val profit = payout - bet.stake
            val effTarget = (payout / bet.stake).coerceAtLeast(1.01)
            return VerifiedSettlementOutcome(
                won = true,
                profitDelta = profit,
                effectiveTarget = effTarget,
                reason = "Verified balance payout +${StakeCalculator.formatStake(profit)}"
            )
        }
        if (balBefore != null && balNow != null && (balNow - balBefore) > 0.05 &&
            plausible(((bet.stake + (balNow - balBefore)) / bet.stake).coerceAtLeast(1.01))
        ) {
            val profit = balNow - balBefore
            val effTarget = ((bet.stake + profit) / bet.stake).coerceAtLeast(1.01)
            return VerifiedSettlementOutcome(
                won = true,
                profitDelta = profit,
                effectiveTarget = effTarget,
                reason = "Verified balance gain +${StakeCalculator.formatStake(profit)}"
            )
        }
        if (balBefore != null && balNow != null &&
            kotlin.math.abs((balBefore - bet.stake) - balNow) <= 0.05 &&
            autoState == SwitchState.OFF
        ) {
            return VerifiedSettlementOutcome(
                won = false,
                profitDelta = -bet.stake,
                effectiveTarget = bet.targetMultiplier,
                reason = "Verified stake loss via balance"
            )
        }
        if (crashKnown && crashMult <= 1.00) {
            return VerifiedSettlementOutcome(
                won = false,
                profitDelta = -bet.stake,
                effectiveTarget = bet.targetMultiplier,
                reason = "Instant crash 1.00x"
            )
        }
        return VerifiedSettlementOutcome(
            won = null,
            profitDelta = 0.0,
            effectiveTarget = bet.targetMultiplier,
            reason = "Outcome unverified (Auto Cash Out ${autoState.name}, no cashout proof)"
        )
    }

    private suspend fun recordCurrentCrashAndSettle(
        crashMult: Double,
        siteUrl: String,
        config: StrategyConfig,
        latestMap: ScreenMap,
        recordTimestampMs: Long = System.currentTimeMillis(),
        settleBet: Boolean = true
    ) {
        roundCounter++
        val roundId = "R-$roundCounter"
        val targetMult = config.cashOutTarget.coerceAtLeast(1.01)
        val won = crashMult > targetMult

        val bet = if (settleBet) (activeBet ?: pendingSettlementBet) else null
        val hasConfirmedBet = bet != null
        val roundSig = bet?.roundSignature ?: "OBS-$roundCounter"

        if (hasConfirmedBet) {
            invalidateTimedCashOut("Round crash/settlement arrived", markSignatureInvalid = true)
            if (roundSig in settledBetSignatures) {
                releaseBetLock()
                pendingSettlementBet = null
                pendingCreatedAtMs = 0L
                persistSnapshotAfterChange(config, latestMap, recordTimestampMs)
                return
            }
            settledBetSignatures.add(roundSig)
        }

        val stakePlaced: Double? = bet?.stake
        val outcome = if (bet != null) {
            resolveVerifiedOutcome(bet, crashMult, latestMap)
        } else {
            null
        }
        val actualWon = outcome?.won ?: won
        val profitDelta = if (bet != null) {
            if (actualWon) {
                val baseProfit = bet.stake * (targetMult - 1.0)
                if (outcome?.profitDelta != null && outcome.profitDelta > 0.0) outcome.profitDelta else baseProfit
            } else {
                -bet.stake
            }
        } else {
            0.0
        }

        repository.recordRound(
            RoundRecord(
                roundId = roundId,
                timestampMs = recordTimestampMs,
                crashMultiplier = crashMult,
                stakePlaced = stakePlaced,
                targetMultiplier = targetMult,
                won = if (bet != null) actualWon else null,
                profitDelta = profitDelta,
                strategyName = bet?.strategyName ?: "Live Observation",
                siteName = siteUrl
            )
        )

        if (bet != null) {
            val progression = applyOutcome(
                bet = bet,
                won = actualWon,
                actualProfit = if (outcome?.profitDelta != null && outcome.profitDelta > 0) outcome.profitDelta else null,
                targetMult = targetMult
            )

            val resultLine = if (actualWon) {
                "Won (${StakeCalculator.formatStake(crashMult)}x > ${StakeCalculator.formatStake(targetMult)}x) -> Reset stake"
            } else {
                "Lost (${StakeCalculator.formatStake(crashMult)}x <= ${StakeCalculator.formatStake(targetMult)}x) -> Next stake ${StakeCalculator.formatStake(progression.nextStake)}"
            }

            repository.log(LogCategory.RESULT, resultLine, "Crash ${StakeCalculator.formatStake(crashMult)}x")

            releaseBetLock()
            pendingSettlementBet = null
            pendingCreatedAtMs = 0L
            persistSnapshotAfterChange(config, latestMap, recordTimestampMs)

            _state.update {
                it.copy(
                    currentStake = progression.nextStake,
                    consecutiveLosses = progression.consecutiveLosses,
                    recoveryDeficit = progression.recoveryDeficit,
                    latestCrashMultiplier = crashMult,
                    monitoredCrashCount = crashTracker.monitoredCrashCount,
                    recordedMultipliers = liveRecordedMultipliers.toList(),
                    statusLine = resultLine,
                    handState = FloatingHandState.WAITING,
                    handStatusText = "Waiting"
                )
            }

            if (progression.shouldStop) {
                stop(progression.stopReason ?: "loss streak limit reached")
            }
        } else {
            _state.update {
                it.copy(
                    latestCrashMultiplier = crashMult,
                    monitoredCrashCount = crashTracker.monitoredCrashCount,
                    recordedMultipliers = liveRecordedMultipliers.toList()
                )
            }
        }
    }

    /**
     * SINGLE WRITER for stake progression. Reads config and progression state under [progressionLock],
     * applies [StakeCalculator], persists, and publishes to [_state] atomically.
     */
    private suspend fun applyOutcome(
        bet: ActiveBetRecord,
        won: Boolean,
        actualProfit: Double?,
        targetMult: Double
    ): StakeProgressionResult = progressionLock.withLock {
        val cfg = repository.getConfig()
        val cur = _state.value
        val result = if (won) {
            StakeCalculator.onWin(
                baseStake = cfg.baseStake,
                previousStake = bet.stake,
                previousConsecutiveLosses = cur.consecutiveLosses,
                currentDeficit = cur.recoveryDeficit,
                targetMultiplier = targetMult,
                resetAfterWin = cfg.resetAfterWin,
                actualProfit = actualProfit
            )
        } else {
            StakeCalculator.onLoss(
                previousStake = bet.stake,
                baseStake = cfg.baseStake,
                mode = cfg.afterLoss,
                addAmount = cfg.addAmount,
                previousConsecutiveLosses = cur.consecutiveLosses,
                stopAfterLosses = cfg.stopAfterLosses,
                currentDeficit = cur.recoveryDeficit
            )
        }
        repository.saveSessionProgression(result.nextStake, result.consecutiveLosses, result.recoveryDeficit)
        _state.update {
            it.copy(
                currentStake = result.nextStake,
                consecutiveLosses = result.consecutiveLosses,
                recoveryDeficit = result.recoveryDeficit,
                afterLossMode = cfg.afterLoss
            )
        }
        repository.log(
            LogCategory.STAKE,
            "PROGRESSION ${if (won) "WIN" else "LOSS"} mode=${cfg.afterLoss.name}",
            "placed=${StakeCalculator.formatStake(bet.stake)} next=${StakeCalculator.formatStake(result.nextStake)} " +
                "losses=${result.consecutiveLosses} deficit=${StakeCalculator.formatStake(result.recoveryDeficit)} " +
                "add=${StakeCalculator.formatStake(cfg.addAmount)} stopAfter=${cfg.stopAfterLosses}"
        )
        activeSessionSnapshot?.let { snap ->
            val updated = snap.copy(
                currentStake = result.nextStake,
                consecutiveLosses = result.consecutiveLosses,
                recoveryDeficit = result.recoveryDeficit,
                baseStake = cfg.baseStake,
                afterLossMode = cfg.afterLoss,
                addAmount = cfg.addAmount,
                stopAfterLosses = cfg.stopAfterLosses,
                targetMultiplier = targetMult,
                autoCashOutEnabled = cfg.gameAutoCashOutEnabled,
                autoCashOutTarget = cfg.gameAutoCashOutTarget,
                updatedAtMs = System.currentTimeMillis()
            )
            activeSessionSnapshot = updated
            repository.saveGameSessionSnapshot(updated)
        }
        result
    }

    private suspend fun settleWithoutCrashRead(bet: ActiveBetRecord, config: StrategyConfig, latestMap: ScreenMap) {
        if (bet.roundSignature in settledBetSignatures) return
        val outcome = resolveVerifiedOutcome(bet, 0.0, latestMap, crashKnown = false)
        val won = outcome.won
        if (won == null) {
            repository.log(LogCategory.RESULT, "Bet outcome unproven, stake unchanged", outcome.reason)
            return
        }
        settledBetSignatures.add(bet.roundSignature)
        val targetMult = config.cashOutTarget.coerceAtLeast(1.01)
        val profit = if (won) {
            if (outcome.profitDelta > 0.0) outcome.profitDelta else bet.stake * (targetMult - 1.0)
        } else {
            -bet.stake
        }
        roundCounter++
        val crashForRecord = _state.value.latestCrashMultiplier ?: 1.0
        repository.recordRound(
            RoundRecord(
                roundId = "R-$roundCounter",
                timestampMs = System.currentTimeMillis(),
                crashMultiplier = crashForRecord,
                stakePlaced = bet.stake,
                targetMultiplier = targetMult,
                won = won,
                profitDelta = profit,
                strategyName = (bet.strategyName ?: "Bet") + " (crash not read)",
                siteName = latestMap.siteUrl
            )
        )
        val progression = applyOutcome(
            bet = bet,
            won = won,
            actualProfit = if (outcome.profitDelta > 0.0) outcome.profitDelta else null,
            targetMult = targetMult
        )
        val line = if (won) "Won (${outcome.reason})" else "Lost (${outcome.reason}) -> Next stake ${StakeCalculator.formatStake(progression.nextStake)}"
        repository.log(LogCategory.RESULT, line, "Crash number was not read; settled from screen evidence")
        _state.update {
            it.copy(
                currentStake = progression.nextStake,
                consecutiveLosses = progression.consecutiveLosses,
                recoveryDeficit = progression.recoveryDeficit,
                statusLine = line
            )
        }
        if (progression.shouldStop) {
            stop(progression.stopReason ?: "loss streak limit reached")
        }
    }

    private fun buildStatusLine(
        map: ScreenMap,
        decision: StrategyDecision,
        crashUpdate: CrashMonitorUpdate
    ): String {
        val active = activeBet
        return when {
            !map.gameWindowFound -> "Looking at the game..."
            active != null && map.phase == GamePhase.IN_FLIGHT ->
                "Round running (${map.liveMultiplier?.let { "${it}x" } ?: "in flight"})"
            active != null ->
                "Bet placed ${StakeCalculator.formatStake(active.stake)}"
            map.phase == GamePhase.IN_FLIGHT ->
                "Round running (${map.liveMultiplier?.let { "${it}x" } ?: "in flight"})"
            crashUpdate.newCrashMultipliers.isNotEmpty() ->
                "Crashed at ${StakeCalculator.formatStake(crashUpdate.newCrashMultipliers.last())}x"
            !decision.shouldBet -> decision.reason
            else -> "Ready to bet ${StakeCalculator.formatStake(_state.value.currentStake)}"
        }
    }

    private fun computeRoundKey(map: ScreenMap): String =
        "${map.packageName}_${roundCounter}_${crashTracker.latestCrashMultiplier ?: map.lastCrashMultiplier ?: 0.0}_${map.ribbonMultipliers.firstOrNull() ?: 0.0}"

    private fun buildUpdatedSessionSnapshot(
        base: GameSessionSnapshot?,
        map: ScreenMap,
        config: StrategyConfig,
        eventTimeMs: Long,
        recoveryState: GameRecoveryState
    ): GameSessionSnapshot {
        val adapter = GameAdapterRegistry.resolveForScreenMap(map)
        val gameId = map.detectedGameId?.takeIf { it.isNotBlank() } ?: adapter.gameId
        val gameTitle = when {
            adapter.displayedGameName.isNotBlank() && adapter.displayedGameName != "Unknown" -> adapter.displayedGameName
            map.gameName.isNotBlank() -> map.gameName
            else -> base?.gameTitle ?: "Aviator"
        }
        val isBrowser = AccessibilityController.isBrowserPackage(map.packageName)
        val inferredBrandHost = when {
            !map.platformHost.isNullOrBlank() -> map.platformHost
            !base?.platformHost.isNullOrBlank() -> base.platformHost
            map.siteUrl.contains("betpawa", ignoreCase = true) -> "betpawa"
            map.siteUrl.contains("sportybet", ignoreCase = true) -> "sportybet"
            else -> null
        }
        val safeGameUrl = map.fullUrl?.takeIf { url ->
            val lower = url.lowercase()
            !lower.contains("/login") && !lower.contains("/signin") &&
                (gameId.isBlank() || gameId == "unknown" || lower.contains(gameId) || lower.contains(gameTitle.lowercase()))
        } ?: base?.fullGameUrl
        val curUi = _state.value
        return (base ?: GameSessionSnapshot()).copy(
            sessionActive = true,
            intentionallyStopped = sessionIntentionallyStopped,
            wasAutomationRunning = curUi.isRunning,
            handAutoBetEnabled = curUi.handAutoBetEnabled,
            platformPackage = map.packageName.ifBlank { base?.platformPackage.orEmpty() },
            platformHost = inferredBrandHost,
            siteName = map.siteUrl.ifBlank { base?.siteName.orEmpty() },
            isBrowserPlatform = isBrowser,
            gameId = gameId,
            gameTitle = gameTitle,
            fullGameUrl = safeGameUrl,
            navigationLabel = gameTitle,
            lastCrashMultiplier = crashTracker.latestCrashMultiplier ?: map.lastCrashMultiplier ?: base?.lastCrashMultiplier,
            lastRoundId = curUi.lastRoundId ?: base?.lastRoundId,
            bettingMode = config.bettingMode,
            activeStrategyName = curUi.activeStrategyName ?: base?.activeStrategyName,
            baseStake = config.baseStake,
            currentStake = curUi.currentStake,
            consecutiveLosses = curUi.consecutiveLosses,
            recoveryDeficit = curUi.recoveryDeficit,
            afterLossMode = config.afterLoss,
            addAmount = config.addAmount,
            stopAfterLosses = config.stopAfterLosses,
            targetMultiplier = config.cashOutTarget.coerceAtLeast(1.01),
            autoCashOutEnabled = config.gameAutoCashOutEnabled,
            autoCashOutTarget = config.gameAutoCashOutTarget,
            activeBet = activeBet?.toSnapshot(),
            pendingSettlementBet = pendingSettlementBet?.toSnapshot(),
            pendingCreatedAtMs = pendingCreatedAtMs,
            recoveryState = recoveryState,
            lastActiveGameSeenAtMs = if (map.gameWindowFound) eventTimeMs else (base?.lastActiveGameSeenAtMs ?: 0L),
            updatedAtMs = eventTimeMs
        )
    }

    private fun syncSessionFields(
        snap: GameSessionSnapshot,
        config: StrategyConfig,
        map: ScreenMap,
        eventTimeMs: Long
    ): GameSessionSnapshot {
        val curUi = _state.value
        return snap.copy(
            wasAutomationRunning = curUi.isRunning,
            handAutoBetEnabled = curUi.handAutoBetEnabled,
            lastCrashMultiplier = crashTracker.latestCrashMultiplier ?: map.lastCrashMultiplier ?: snap.lastCrashMultiplier,
            lastRoundId = curUi.lastRoundId ?: snap.lastRoundId,
            bettingMode = config.bettingMode,
            activeStrategyName = curUi.activeStrategyName ?: snap.activeStrategyName,
            baseStake = config.baseStake,
            currentStake = curUi.currentStake,
            consecutiveLosses = curUi.consecutiveLosses,
            recoveryDeficit = curUi.recoveryDeficit,
            afterLossMode = config.afterLoss,
            addAmount = config.addAmount,
            stopAfterLosses = config.stopAfterLosses,
            targetMultiplier = config.cashOutTarget.coerceAtLeast(1.01),
            autoCashOutEnabled = config.gameAutoCashOutEnabled,
            autoCashOutTarget = config.gameAutoCashOutTarget,
            activeBet = activeBet?.toSnapshot(),
            pendingSettlementBet = pendingSettlementBet?.toSnapshot(),
            pendingCreatedAtMs = pendingCreatedAtMs,
            updatedAtMs = eventTimeMs
        )
    }

    private fun persistSnapshotAfterChange(config: StrategyConfig, map: ScreenMap, eventTimeMs: Long) {
        val current = activeSessionSnapshot ?: return
        if (!current.sessionActive || current.intentionallyStopped) return
        val updated = if (!current.hasIdentifiedGameAndPlatform && map.gameWindowFound) {
            buildUpdatedSessionSnapshot(current, map, config, eventTimeMs, current.recoveryState)
        } else {
            syncSessionFields(current, config, map, eventTimeMs)
        }
        activeSessionSnapshot = updated
        repository.saveGameSessionSnapshot(updated)
    }

    private fun ActiveBetRecord.toSnapshot(): PersistedBetSnapshot = PersistedBetSnapshot(
        roundSignature = roundSignature,
        stake = stake,
        targetMultiplier = targetMultiplier,
        strategyName = strategyName,
        placedAtMs = placedAtMs,
        balanceBeforeBet = balanceBeforeBet,
        balanceAfterConfirm = balanceAfterConfirm,
        autoCashOutStateAtBet = autoCashOutStateAtBet,
        autoCashOutTargetAtBet = autoCashOutTargetAtBet,
        observedCashOutMultiplier = observedCashOutMultiplier,
        observedWinAmount = observedWinAmount,
        latestObservedBalance = latestObservedBalance
    )

    private fun reconcileTimedCashOutForMap(
        map: ScreenMap,
        config: StrategyConfig,
        recoveryEval: RecoveryEvaluation?,
        crashUpdate: CrashMonitorUpdate
    ) {
        val currentBet = activeBet
        if (currentBet == null) {
            invalidateTimedCashOut("No active bet", markSignatureInvalid = false)
            return
        }
        val sig = currentBet.roundSignature
        if (sig in settledBetSignatures || sig in timedCashOutInvalidatedSignatures) {
            invalidateTimedCashOut("Bet already settled or invalidated", markSignatureInvalid = false)
            return
        }
        if (!config.timedAutoCashOutEnabled) {
            invalidateTimedCashOut("Timed Auto Cashout disabled", markSignatureInvalid = false)
            return
        }
        if (!_state.value.isRunning || sessionIntentionallyStopped || activeSessionSnapshot?.sessionActive == false) {
            invalidateTimedCashOut("Automation session inactive", markSignatureInvalid = true)
            return
        }
        if (!map.gameWindowFound ||
            recoveryEval?.pauseCrashTracking == true ||
            recoveryEval?.recoveryState?.isInRecoveryFlow == true ||
            recoveryEval?.justRecoveredGame == true
        ) {
            invalidateTimedCashOut("Game missing or in recovery flow", markSignatureInvalid = true)
            return
        }
        val snap = activeSessionSnapshot
        if (snap != null && snap.hasIdentifiedGameAndPlatform &&
            (!recoveryManager.isSameBettingPlatform(snap, map) || recoveryManager.isWrongGameActive(snap, map))
        ) {
            invalidateTimedCashOut("Platform or game changed", markSignatureInvalid = true)
            return
        }
        if (map.phase == GamePhase.CRASHED ||
            crashUpdate.newCrashMultipliers.isNotEmpty() ||
            map.phase == GamePhase.BETTING_OPEN
        ) {
            invalidateTimedCashOut("Round ended or crashed", markSignatureInvalid = true)
            return
        }
        if (map.cashedOutMultiplier != null ||
            map.winBannerAmount != null ||
            currentBet.observedCashOutMultiplier != null ||
            currentBet.observedWinAmount != null
        ) {
            invalidateTimedCashOut("Bet already cashed out", markSignatureInvalid = true)
            return
        }
        if (map.phase != GamePhase.IN_FLIGHT) {
            if (timedCashOutSession?.flightUpwardConfirmed == true) {
                invalidateTimedCashOut("Round no longer in flight", markSignatureInvalid = true)
            }
            return
        }

        // Prevent conflicting click if game's built-in Auto Cash Out target has already been reached
        if (map.autoCashOutState == SwitchState.ON) {
            val builtInTarget = map.autoCashOutTarget
                ?: config.gameAutoCashOutTarget.takeIf { config.gameAutoCashOutEnabled }
            val live = map.liveMultiplier
            if (builtInTarget != null && live != null && live >= builtInTarget - 0.02) {
                invalidateTimedCashOut("Built-in Auto Cash Out target reached", markSignatureInvalid = true)
                return
            }
        }

        val currentRoundKey = computeRoundKey(map)
        if (currentRoundKey != sig) {
            invalidateTimedCashOut("Round identifier changed", markSignatureInvalid = true)
            return
        }

        val configuredDelayMs = (config.timedAutoCashOutSeconds.coerceIn(0.5, 300.0) * 1000.0).toLong()
        val liveMult = map.liveMultiplier?.takeIf { it.isFinite() }

        var shouldLaunchNow: String? = null
        var armedMessage: String? = null

        synchronized(timedStateLock) {
            val existing = timedCashOutSession
            if (existing != null && existing.roundSignature != sig) {
                existing.invalidated = true
                existing.invalidatedReason = "New bet / round replaced previous timer"
                existing.timerJob?.cancel()
                timedCashOutSession = null
            } else if (existing != null &&
                (!map.packageName.equals(existing.platformPackage, ignoreCase = true) ||
                    isTimedSessionGameChanged(existing, map))
            ) {
                existing.invalidated = true
                existing.invalidatedReason = "Platform or game changed mid-round"
                existing.timerJob?.cancel()
                timedCashOutInvalidatedSignatures.add(sig)
                timedCashOutSession = null
                return
            }

            val currentSession = timedCashOutSession
            if (currentSession != null) {
                if (currentSession.invalidated || currentSession.cashOutRequested) return
                if (currentSession.sawCashOutButtonVisible && map.cashOutButton == null) {
                    currentSession.invalidated = true
                    currentSession.invalidatedReason = "Cash Out control disappeared mid-flight"
                    currentSession.timerJob?.cancel()
                    timedCashOutInvalidatedSignatures.add(sig)
                    timedCashOutSession = null
                    return
                }
            }

            val session = timedCashOutSession ?: TimedCashOutSession(
                betId = "${sig}_${currentBet.placedAtMs}",
                roundSignature = sig,
                roundKey = currentRoundKey,
                platformPackage = map.packageName,
                gameId = map.detectedGameId?.takeIf { it.isNotBlank() },
                gameName = map.gameName,
                configuredDelayMs = configuredDelayMs
            ).also { timedCashOutSession = it }

            if (map.cashOutButton != null) {
                session.sawCashOutButtonVisible = true
            }

            if (liveMult == null) return

            if (!session.flightUpwardConfirmed) {
                if (liveMult == null) return
                val prev = session.previousValidMultiplier
                val nonFlightPrev = lastNonFlightLiveMultiplier
                val matchesStaleNonFlight = nonFlightPrev != null &&
                    kotlin.math.abs(liveMult - nonFlightPrev) < 0.005
                val matchesLastCrash = map.lastCrashMultiplier != null &&
                    kotlin.math.abs(liveMult - map.lastCrashMultiplier) < 0.005

                if (prev == null) {
                    session.previousValidMultiplier = liveMult
                } else if (liveMult > prev + 0.0005 && liveMult > 1.001 && !matchesStaleNonFlight && !matchesLastCrash) {
                    session.flightUpwardConfirmed = true
                } else {
                    session.previousValidMultiplier = liveMult
                }

                if (session.flightUpwardConfirmed) {
                    val startElapsed = elapsedRealtimeProvider()
                    session.startedElapsedMs = startElapsed
                    lastNonFlightLiveMultiplier = null
                    session.timerJob = launchTimedCashOutCountdown(session)
                    armedMessage = "Timed Auto Cashout armed (${formatTimedSeconds(config.timedAutoCashOutSeconds)}s at ${StakeCalculator.formatStake(liveMult)}x)"
                }
            } else {
                val startElapsed = session.startedElapsedMs ?: return
                if (!session.dispatchAttempted &&
                    elapsedRealtimeProvider() >= startElapsed + session.configuredDelayMs
                ) {
                    shouldLaunchNow = session.betId
                }
            }
        }

        val armedMsg = armedMessage
        if (armedMsg != null) {
            scope.launch {
                repository.log(LogCategory.DETECTION, armedMsg)
            }
        }
        val immediateBetId = shouldLaunchNow
        if (immediateBetId != null) {
            scope.launch {
                executeTimedCashOutIfValid(immediateBetId)
            }
        }
    }

    private fun launchTimedCashOutCountdown(session: TimedCashOutSession): kotlinx.coroutines.Job {
        val betId = session.betId
        val startElapsed = session.startedElapsedMs ?: elapsedRealtimeProvider()
        val targetElapsed = startElapsed + session.configuredDelayMs
        return scope.launch {
            while (true) {
                val cancelledOrDone = synchronized(timedStateLock) {
                    val cur = timedCashOutSession
                    cur == null || cur.betId != betId || cur.invalidated || cur.cashOutRequested || cur.dispatchAttempted
                }
                if (cancelledOrDone) return@launch
                val beforeClock = elapsedRealtimeProvider()
                val remaining = targetElapsed - beforeClock
                if (remaining <= 0L) break
                kotlinx.coroutines.delay(remaining)
                if (elapsedRealtimeProvider() == beforeClock) {
                    break
                }
            }
            executeTimedCashOutIfValid(betId)
        }
    }

    private suspend fun executeTimedCashOutIfValid(expectedBetId: String) {
        val claimedSession = synchronized(timedStateLock) {
            val s = timedCashOutSession ?: return@synchronized null
            if (s.betId != expectedBetId || s.invalidated || !s.flightUpwardConfirmed || s.cashOutRequested || s.dispatchAttempted) {
                return@synchronized null
            }
            val startedAt = s.startedElapsedMs ?: return@synchronized null
            if (elapsedRealtimeProvider() < startedAt + s.configuredDelayMs) {
                return@synchronized null
            }
            s.dispatchAttempted = true
            s
        } ?: return

        val config = repository.getConfig()
        if (!config.timedAutoCashOutEnabled) {
            invalidateTimedCashOut("Timed Auto Cashout disabled before execution", markSignatureInvalid = false)
            return
        }
        if (!_state.value.isRunning || sessionIntentionallyStopped ||
            activeSessionSnapshot?.sessionActive == false || hasActiveRecoveryFlow()
        ) {
            invalidateTimedCashOut("Session inactive or recovering before timed cashout", markSignatureInvalid = true)
            return
        }

        val currentScheduler = scheduler
        val currentDriver = driver
        if (currentScheduler == null || currentDriver == null) {
            invalidateTimedCashOut("Accessibility service disconnected", markSignatureInvalid = true)
            return
        }

        // Reconcile latest screen state before acquiring the shared BET HAND execution lock
        val targetPanel = calibratedBetBounds ?: calibratedHandBounds
        val freshMap = currentScheduler.runScan(ScanReason.CONTEXT_CHANGE_S5, targetPanel)
        processScreenMap(freshMap, allowAutoBet = false)

        if (!sequenceMutex.tryLock()) {
            invalidateTimedCashOut("BET hand busy; competing timed cashout rejected", markSignatureInvalid = true)
            repository.log(LogCategory.SKIP, "Timed Cash Out skipped: BET hand busy with another action")
            return
        }

        try {
            val latestConfig = repository.getConfig()
            val currentBet = activeBet
            val stillValid = synchronized(timedStateLock) {
                val cur = timedCashOutSession
                cur != null &&
                    cur.betId == expectedBetId &&
                    !cur.invalidated &&
                    !cur.cashOutRequested
            }
            val snap = activeSessionSnapshot
            val platformOk = freshMap.gameWindowFound &&
                freshMap.packageName.equals(claimedSession.platformPackage, ignoreCase = true) &&
                !isTimedSessionGameChanged(claimedSession, freshMap) &&
                (snap == null || !snap.hasIdentifiedGameAndPlatform ||
                    (recoveryManager.isSameBettingPlatform(snap, freshMap) && !recoveryManager.isWrongGameActive(snap, freshMap)))
            val sameRoundInFlight = freshMap.phase == GamePhase.IN_FLIGHT &&
                computeRoundKey(freshMap) == claimedSession.roundKey
            val betMatches = currentBet != null &&
                currentBet.roundSignature == claimedSession.roundSignature &&
                currentBet.roundSignature !in settledBetSignatures &&
                currentBet.roundSignature !in timedCashOutInvalidatedSignatures
            val notAlreadyCashedOut = freshMap.cashedOutMultiplier == null &&
                freshMap.winBannerAmount == null &&
                currentBet?.observedCashOutMultiplier == null &&
                currentBet?.observedWinAmount == null
            val autoCashOutAlreadyHit = freshMap.autoCashOutState == SwitchState.ON && run {
                val autoTarget = freshMap.autoCashOutTarget
                    ?: latestConfig.gameAutoCashOutTarget.takeIf { latestConfig.gameAutoCashOutEnabled }
                val live = freshMap.liveMultiplier
                autoTarget != null && live != null && live >= autoTarget - 0.02
            }
            val cashOutBtn = freshMap.cashOutButton?.takeIf {
                it.isVisible && it.isEnabled && !it.bounds.isEmpty &&
                    (it.isClickable || it.className.contains("Button", ignoreCase = true))
            }

            if (!stillValid ||
                !latestConfig.timedAutoCashOutEnabled ||
                !_state.value.isRunning ||
                sessionIntentionallyStopped ||
                activeSessionSnapshot?.sessionActive == false ||
                hasActiveRecoveryFlow() ||
                !platformOk ||
                !sameRoundInFlight ||
                !betMatches ||
                !notAlreadyCashedOut ||
                autoCashOutAlreadyHit ||
                isBetActionPending ||
                cashOutBtn == null
            ) {
                invalidateTimedCashOut("Timed Cash Out validation failed at expiry", markSignatureInvalid = true)
                return
            }

            val claimedForClick = synchronized(timedStateLock) {
                val cur = timedCashOutSession
                if (cur != null && cur.betId == expectedBetId && !cur.invalidated && !cur.cashOutRequested) {
                    cur.cashOutRequested = true
                    true
                } else {
                    false
                }
            }
            if (!claimedForClick) return

            isBetActionPending = true
            try {
                _state.update {
                    it.copy(
                        handAction = BetHandAction.TIMED_CASHOUT,
                        handStatusText = "Cash Out"
                    )
                }
                val clickResult = currentDriver.clickCashOutTarget(cashOutBtn)
                val secLabel = formatTimedSeconds(latestConfig.timedAutoCashOutSeconds)
                val multLabel = freshMap.liveMultiplier?.let { "${StakeCalculator.formatStake(it)}x" } ?: "in-flight"
                if (clickResult.isProceedable) {
                    repository.log(
                        LogCategory.BET,
                        "Timed Cash Out requested via BET hand (${secLabel}s)",
                        "Multiplier=$multLabel · method=${clickResult.outcome}"
                    )
                    _state.update {
                        it.copy(statusLine = "Timed Cash Out requested (${secLabel}s)")
                    }
                } else {
                    repository.log(
                        LogCategory.SKIP,
                        "Timed Cash Out tap rejected: ${clickResult.reason}",
                        "Multiplier=$multLabel"
                    )
                    _state.update {
                        it.copy(statusLine = "Timed Cash Out skipped: ${clickResult.reason}")
                    }
                }
            } finally {
                isBetActionPending = false
                _state.update {
                    it.copy(
                        handAction = BetHandAction.BET,
                        handStatusText = if (activeBet != null) "Locked" else "Waiting"
                    )
                }
            }
        } finally {
            sequenceMutex.unlock()
        }
    }

    private fun invalidateTimedCashOut(reason: String, markSignatureInvalid: Boolean = true) {
        synchronized(timedStateLock) {
            val cur = timedCashOutSession
            if (cur != null) {
                cur.invalidated = true
                cur.invalidatedReason = reason
                cur.timerJob?.cancel()
                if (markSignatureInvalid) {
                    timedCashOutInvalidatedSignatures.add(cur.roundSignature)
                }
                timedCashOutSession = null
            } else if (markSignatureInvalid) {
                activeBet?.roundSignature?.let { timedCashOutInvalidatedSignatures.add(it) }
            }
        }
    }

    private fun isTimedSessionGameChanged(session: TimedCashOutSession, map: ScreenMap): Boolean {
        val sId = session.gameId?.trim()?.lowercase()
        val mId = map.detectedGameId?.trim()?.lowercase()
        if (!sId.isNullOrBlank() && sId != "unknown" && !mId.isNullOrBlank() && mId != "unknown" && sId != mId) {
            return true
        }
        val sName = session.gameName.trim()
        val mName = map.gameName.trim()
        return sName.isNotBlank() && mName.isNotBlank() &&
            !sName.equals("Crash Game", ignoreCase = true) &&
            !mName.equals("Crash Game", ignoreCase = true) &&
            !sName.equals(mName, ignoreCase = true)
    }

    private fun formatTimedSeconds(seconds: Double): String =
        if (seconds % 1.0 == 0.0) seconds.toInt().toString() else seconds.toString()

    private fun PersistedBetSnapshot.toActiveBetRecord(): ActiveBetRecord = ActiveBetRecord(
        roundSignature = roundSignature,
        stake = stake,
        targetMultiplier = targetMultiplier,
        strategyName = strategyName,
        placedAtMs = placedAtMs,
        balanceBeforeBet = balanceBeforeBet,
        balanceAfterConfirm = balanceAfterConfirm,
        autoCashOutStateAtBet = autoCashOutStateAtBet,
        autoCashOutTargetAtBet = autoCashOutTargetAtBet,
        observedCashOutMultiplier = observedCashOutMultiplier,
        observedWinAmount = observedWinAmount,
        latestObservedBalance = latestObservedBalance
    )
}
