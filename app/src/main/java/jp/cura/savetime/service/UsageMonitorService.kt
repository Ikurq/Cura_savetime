package jp.cura.savetime.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import jp.cura.savetime.MainActivity
import jp.cura.savetime.R
import jp.cura.savetime.ai.GeminiAdvisorClient
import jp.cura.savetime.ai.StopEvaluationContext
import jp.cura.savetime.ai.UnlockEvaluationContext
import jp.cura.savetime.limiter.SmartStopPolicy
import jp.cura.savetime.manager.DailyGoalManager
import jp.cura.savetime.manager.DailyUsageHistoryManager
import jp.cura.savetime.manager.ScreenLockManager
import jp.cura.savetime.manager.UnlockGatekeeperManager
import jp.cura.savetime.model.AppDailyUsage
import jp.cura.savetime.model.DailyBudgetStatus
import jp.cura.savetime.model.DailyUsageSummary
import jp.cura.savetime.model.DecisionSource
import jp.cura.savetime.model.SmartStopAction
import jp.cura.savetime.model.SmartStopDecision
import jp.cura.savetime.model.ThresholdAlert
import jp.cura.savetime.model.UnlockEvaluationResult
import jp.cura.savetime.overlay.CuraOverlayManager
import jp.cura.savetime.overlay.UnlockGatekeeperUiState
import jp.cura.savetime.overlay.UnlockSubmission
import jp.cura.savetime.tracker.TimelineGraphCalculator
import jp.cura.savetime.tracker.UsageSessionTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap

/**
 * フォアグラウンドアプリの連続使用時間と日次使用量を常駐監視し、
 * ユーザー補助 + UsageStatsManager ハイブリッド構成で自律停止を行うサービス
 */
class UsageMonitorService : Service() {

    companion object {
        const val CHANNEL_MONITOR = "savetime_monitor_channel"
        const val CHANNEL_ALERT = "savetime_alert_channel"
        const val NOTIFICATION_ID_MONITOR = 1001
        const val NOTIFICATION_ID_DAILY_BUDGET = 1003
        const val ACTION_STATE_CHANGED = "jp.cura.savetime.ACTION_STATE_CHANGED"
        const val ACTION_STOP_SERVICE = "jp.cura.savetime.ACTION_STOP_SERVICE"

        val dynamicIgnoredPackages: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply {
            addAll(
                listOf(
                    "com.android.launcher",
                    "com.android.launcher3",
                    "com.google.android.apps.nexuslauncher",
                    "com.sec.android.app.launcher",
                    "com.miui.home",
                    "com.oppo.launcher",
                    "com.sonymobile.home",
                    "com.sonyericsson.home",
                    "com.android.systemui",
                    "jp.cura.savetime"
                )
            )
        }

        val tracker = UsageSessionTracker(
            bufferDurationMs = 60_000L,
            thresholdMinutes = listOf(30L, 45L, 60L),
            ignoredPackages = dynamicIgnoredPackages.toSet()
        )

        @Volatile
        var isRunning = false
        @Volatile
        var activeInstance: UsageMonitorService? = null
            internal set

        @Volatile
        private var lastAccessibilityEventTime: Long = 0L

        fun notifyAppForeground(packageName: String, appName: String, timestampMs: Long, isLauncher: Boolean) {
            lastAccessibilityEventTime = timestampMs
            if (isLauncher) {
                dynamicIgnoredPackages.add(packageName)
                tracker.ignoredPackages = dynamicIgnoredPackages.toSet()
            }
            tracker.onAppForeground(packageName, appName, timestampMs)
            activeInstance?.onAppSwitchedImmediate(packageName, appName, timestampMs)
        }

        fun refreshIgnoredPackages(context: Context) {
            val store = jp.cura.savetime.util.ExcludedAppsStore(context)
            dynamicIgnoredPackages.clear()
            dynamicIgnoredPackages.addAll(store.getExcludedPackages())
            tracker.ignoredPackages = dynamicIgnoredPackages.toSet()
        }

        @Volatile
        var shouldReloadMessageCatalog = false

        @Volatile
        var shouldTriggerThirtySecondBlock = false

        @Volatile
        var shouldTriggerOneHourSleepBlock = false

        @Volatile
        var shouldReloadAppLimitSettings = false

        @Volatile
        var shouldReloadScreenLockSettings = false

        @Volatile
        var shouldReloadSmartLimiterSettings = false

        @Volatile
        var shouldReloadGeminiSettings = false

        @Volatile
        var shouldReloadGatekeeperSettings = false

        @Volatile
        var latestBudgetStatus: DailyBudgetStatus? = null

        @Volatile
        var latestSevenDaySummaries: List<DailyUsageSummary> = emptyList()

        @Volatile
        var latestSmartInterventionReason: String = ""
    }

    private val serviceJob = Job()
    private val serviceScope = CoroutineScope(Dispatchers.Default + serviceJob)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var monitorLoopJob: Job? = null
    private var usageStatsManager: UsageStatsManager? = null
    private lateinit var notificationManager: NotificationManager
    private lateinit var packageManagerHelper: PackageManager
    private lateinit var overlayManager: CuraOverlayManager
    private lateinit var ghostAppsStore: jp.cura.savetime.util.GhostAppsStore

    @Volatile
    private lateinit var screenLockManager: ScreenLockManager
    @Volatile
    private lateinit var appLimitManager: jp.cura.savetime.manager.AppLimitManager
    @Volatile
    private lateinit var dailyHistoryManager: DailyUsageHistoryManager
    private lateinit var smartStopPolicy: SmartStopPolicy
    @Volatile
    private lateinit var geminiClient: GeminiAdvisorClient
    @Volatile
    private lateinit var unlockGatekeeper: UnlockGatekeeperManager

    private val smartGraceUntilMsMap = ConcurrentHashMap<String, Long>()
    private val activeSmartBlockReasonMap = ConcurrentHashMap<String, String>()
    private var lastHistoryRefreshMs: Long = 0L
    private var lastLocalSmartInterventionMs: Long = 0L
    private var lastAiEvaluationMs: Long = 0L
    private var lastBudgetAlertLogicalDayMs: Long = 0L
    private var lastBudgetAlertTier: Int = 0

    @Volatile
    private var isAiEvalInFlight = false

    @Volatile
    private var isUnlockInFlight = false

    @Volatile
    private var isAlarmActive = false

    @Volatile
    private var isMorningWakeupLockPending = false

    @Volatile
    private var isScreenInteractive = true

    @Volatile
    private var lastProcessedEventTimestamp = 0L

    private fun checkIsScreenInteractive(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm?.isInteractive ?: isScreenInteractive
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val now = System.currentTimeMillis()
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenInteractive = false
                    tracker.onScreenOff(now)
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenInteractive = true
                    tracker.onScreenOn(now)
                    resumeScreenBlockIfNeeded(now)
                }
                Intent.ACTION_USER_PRESENT -> {
                    resumeScreenBlockIfNeeded(now)
                    val currentPkg = tracker.getCurrentSession()?.packageName ?: tracker.getMostRecentOrActiveApp()?.first
                    val shouldDefer = DailyGoalManager.shouldDeferMorningWakeupLock(isAlarmActive, currentPkg)
                    if (shouldDefer) {
                        if (DailyGoalManager.shouldTriggerMorningWakeupLock(this@UsageMonitorService, now)) {
                            isMorningWakeupLockPending = true
                        }
                    } else {
                        checkAndTriggerMorningWakeupLock(now)
                    }
                }
                DailyGoalManager.ACTION_CURA_ALARM_STARTED -> {
                    isAlarmActive = true
                    if (overlayManager.isBlockerShowing) {
                        mainHandler.post {
                            overlayManager.stopScreenBlock()
                        }
                    }
                    if (DailyGoalManager.shouldTriggerMorningWakeupLock(this@UsageMonitorService, now)) {
                        isMorningWakeupLockPending = true
                    }
                }
                DailyGoalManager.ACTION_CURA_ALARM_DISMISSED -> {
                    isAlarmActive = false
                    triggerPendingMorningWakeupLockIfAllowed(now)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        usageStatsManager = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        packageManagerHelper = packageManager

        refreshIgnoredPackages(this)
        detectAndRegisterDefaultLauncher()
        createNotificationChannels()
        ghostAppsStore = jp.cura.savetime.util.GhostAppsStore(this)
        overlayManager = CuraOverlayManager(this)
        screenLockManager = ScreenLockManager.fromContext(this)
        appLimitManager = jp.cura.savetime.manager.AppLimitManager.fromContext(this)
        dailyHistoryManager = DailyUsageHistoryManager.fromContext(this)
        smartStopPolicy = SmartStopPolicy()
        geminiClient = GeminiAdvisorClient.fromContext(this)
        unlockGatekeeper = UnlockGatekeeperManager.fromContext(this)
        activeInstance = this

        overlayManager.unlockGatekeeperStateProvider = {
            val now = System.currentTimeMillis()
            UnlockGatekeeperUiState(
                isStrictMode = unlockGatekeeper.isStrictLockEnabled,
                remainingUnlocks = unlockGatekeeper.getRemainingUnlocks(now),
                isAiConfigured = geminiClient.isConfigured(),
                rejectionCooldownSec = unlockGatekeeper.getRejectionCooldownRemainingSec(now)
            )
        }

        overlayManager.onUnlockSubmissionListener = { submission, callback ->
            handleUnlockSubmission(submission, callback)
        }

        overlayManager.onEmergencyUnlockListener = { graceMinutes ->
            val nowMs = System.currentTimeMillis()
            val safeGrace = graceMinutes.coerceIn(1, 10)
            screenLockManager.recordEmergencyUnlock(nowMs, this)
            tracker.getCurrentSession()?.let { session ->
                appLimitManager.recordAppEmergencyUnlock(session.packageName, nowMs, safeGrace)
                tracker.resetAppContinuousSession(session.packageName, nowMs)
                smartGraceUntilMsMap[session.packageName] = nowMs + safeGrace * 60_000L
            }
            mainHandler.post {
                android.widget.Toast.makeText(
                    this,
                    "審査承認により一時解除しました（${safeGrace}分間猶予）",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }

        overlayManager.onBlockDismissedListener = {
            val nowMs = System.currentTimeMillis()
            tracker.getCurrentSession()?.let { session ->
                tracker.resetAppContinuousSession(session.packageName, nowMs)
            }
        }

        overlayManager.onAppEmergencyUnlockListener = { pkg, graceMinutes ->
            val nowMs = System.currentTimeMillis()
            val safeGrace = graceMinutes.coerceIn(1, 10)
            appLimitManager.recordAppEmergencyUnlock(pkg, nowMs, safeGrace)
            activeSmartBlockReasonMap.remove(pkg)
            smartGraceUntilMsMap[pkg] = nowMs + safeGrace * 60_000L
            tracker.resetAppContinuousSession(pkg, nowMs)
            val appName = appLimitManager.getLimit(pkg)?.appName ?: getAppName(pkg)
            mainHandler.post {
                android.widget.Toast.makeText(
                    this,
                    "${appName}を一時解除しました（${safeGrace}分間猶予）",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(DailyGoalManager.ACTION_CURA_ALARM_STARTED)
            addAction(DailyGoalManager.ACTION_CURA_ALARM_DISMISSED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(screenReceiver, filter)
        }
    }

    private fun handleUnlockSubmission(
        submission: UnlockSubmission,
        callback: (UnlockEvaluationResult) -> Unit
    ) {
        if (isUnlockInFlight) {
            callback(
                UnlockEvaluationResult(
                    approved = false,
                    graceMinutes = 0,
                    message = "現在別の審査を実行中です。完了までお待ちください",
                    source = DecisionSource.LOCAL_GATEKEEPER
                )
            )
            return
        }
        isUnlockInFlight = true

        serviceScope.launch {
            try {
                val nowMs = System.currentTimeMillis()
                if (unlockGatekeeper.isStrictLockEnabled) {
                    callback(
                        UnlockEvaluationResult(
                            approved = false,
                            graceMinutes = 0,
                            message = "厳格ロックモード中のため解除できません",
                            source = DecisionSource.LOCAL_GATEKEEPER
                        )
                    )
                    return@launch
                }
                if (unlockGatekeeper.getRemainingUnlocks(nowMs) <= 0) {
                    callback(
                        UnlockEvaluationResult(
                            approved = false,
                            graceMinutes = 0,
                            message = "本日の解除申請上限（${unlockGatekeeper.maxDailyUnlocks}回）に達しています",
                            source = DecisionSource.LOCAL_GATEKEEPER
                        )
                    )
                    return@launch
                }
                if (unlockGatekeeper.isInRejectionCooldown(nowMs)) {
                    val rem = unlockGatekeeper.getRejectionCooldownRemainingSec(nowMs)
                    callback(
                        UnlockEvaluationResult(
                            approved = false,
                            graceMinutes = 0,
                            message = "再申請まであと${rem}秒お待ちください",
                            source = DecisionSource.LOCAL_GATEKEEPER
                        )
                    )
                    return@launch
                }

                if (geminiClient.isConfigured()) {
                    val reasonError = unlockGatekeeper.validateReasonText(
                        submission.reasonText,
                        UnlockGatekeeperManager.MIN_REASON_LENGTH_AI
                    )
                    if (reasonError != null) {
                        callback(
                            UnlockEvaluationResult(
                                approved = false,
                                graceMinutes = 0,
                                message = reasonError,
                                source = DecisionSource.LOCAL_GATEKEEPER
                            )
                        )
                        return@launch
                    }

                    val todaySec = tracker.getTodayTotalPhoneUsageSeconds(nowMs)
                    val goalSec = dailyHistoryManager.getEffectiveDailyGoalSeconds(this@UsageMonitorService)
                    val appSec = submission.targetPackage?.let { tracker.getTodayAppUsageSeconds(it, nowMs) } ?: 0L

                    val aiRaw = geminiClient.evaluateUnlockRequest(
                        UnlockEvaluationContext(
                            appName = submission.targetAppName,
                            userReason = submission.reasonText.trim(),
                            todayTotalMinutes = todaySec / 60L,
                            dailyGoalMinutes = goalSec / 60L,
                            appTodayMinutes = appSec / 60L,
                            blockReason = submission.blockReason
                        )
                    )

                    if (aiRaw == null) {
                        callback(
                            UnlockEvaluationResult(
                                approved = false,
                                graceMinutes = 0,
                                message = "AI審査への接続に失敗しました。通信環境とAPIキーを確認してください",
                                source = DecisionSource.GEMINI_AI
                            )
                        )
                        return@launch
                    }

                    val finalResult = unlockGatekeeper.applyAiEvaluation(aiRaw, nowMs)
                    if (finalResult.approved && submission.targetPackage != null) {
                        smartGraceUntilMsMap[submission.targetPackage] = nowMs + finalResult.graceMinutes * 60_000L
                    }
                    callback(finalResult)
                } else {
                    val localResult = unlockGatekeeper.evaluateLocalFallback(
                        reason = submission.reasonText,
                        phraseInput = submission.phraseText,
                        waitedSeconds = submission.waitedSeconds,
                        nowMs = nowMs
                    )
                    if (localResult.approved && submission.targetPackage != null) {
                        smartGraceUntilMsMap[submission.targetPackage] = nowMs + localResult.graceMinutes * 60_000L
                    }
                    callback(localResult)
                }
            } finally {
                isUnlockInFlight = false
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SERVICE) {
            if (activeInstance == this) {
                activeInstance = null
            }
            stopServiceInternal()
            return START_NOT_STICKY
        }

        isRunning = true
        broadcastState()
        startForeground(NOTIFICATION_ID_MONITOR, buildMonitorNotification("監視待機中..."))

        if (overlayManager.canDrawOverlay()) {
            overlayManager.showOverlay()
        }

        if (monitorLoopJob?.isActive == true) {
            return START_STICKY
        }

        monitorLoopJob = serviceScope.launch {
            val initNow = System.currentTimeMillis()
            lastProcessedEventTimestamp = initNow
            DailyGoalManager.updateDailyGoalIfNeeded(
                context = this@UsageMonitorService,
                usageStatsManager = usageStatsManager,
                nowMs = initNow,
                ignoredPackages = dynamicIgnoredPackages.toSet()
            )

            backfillDayTimelineFromUsageStats(initNow)
            refreshDailyUsageSnapshot(initNow)

            var lastUiTickTime = 0L
            var lastAppBlockCountdownUpdateSec = -1

            while (isActive) {
                val now = System.currentTimeMillis()
                val screenOn = checkIsScreenInteractive()

                if (!screenOn) {
                    delay(2000L)
                    continue
                }

                val hasAccessibility = AppDetectorAccessibilityService.isServiceConnected
                val hasActiveBlock = appLimitManager.hasAnyActiveBlock(now)

                if (!hasAccessibility || tracker.getCurrentSession() == null) {
                    val lookbackStart = (now - 3000L).coerceAtLeast(lastProcessedEventTimestamp.coerceAtLeast(now - 60_000L))
                    pollUsageEvents(lookbackStart, now)
                }

                if (now - lastUiTickTime >= 1000L) {
                    lastUiTickTime = now
                    onOneSecondTick(now)
                }

                lastAppBlockCountdownUpdateSec = checkForegroundAppBlock(now, lastAppBlockCountdownUpdateSec)

                val loopDelay = if (hasAccessibility) {
                    1000L
                } else if (hasActiveBlock) {
                    150L
                } else {
                    250L
                }
                delay(loopDelay)
            }
        }

        return START_STICKY
    }

    private fun onOneSecondTick(now: Long) {
        DailyGoalManager.updateDailyGoalIfNeeded(
            context = this,
            usageStatsManager = usageStatsManager,
            nowMs = now,
            ignoredPackages = dynamicIgnoredPackages.toSet()
        )

        val alert = tracker.onTick(now)
        if (alert != null) {
            showThresholdAlertNotification(alert)
        }

        if (now - lastHistoryRefreshMs >= 60_000L) {
            refreshDailyUsageSnapshot(now)
        } else {
            updateLiveBudgetSnapshot(now)
        }

        updateMonitorNotification()
        broadcastState()

        val session = tracker.getCurrentSession()
        if ((overlayManager.isBlockerShowing || overlayManager.isAppExclusiveBlockShowing) && session != null) {
            tracker.resetAppContinuousSession(session.packageName, now)
        }
        val recentOrActive = tracker.getMostRecentOrActiveApp()
        val targetPkg = session?.packageName ?: recentOrActive?.first
        val targetAppName = session?.appName ?: recentOrActive?.second ?: "待機中"
        val totalScreenMs = tracker.getTotalContinuousScreenDurationMs(now)
        val todayAppSec = tracker.getTodayAppUsageSeconds(targetPkg, now)
        val todayTotalPhoneSec = tracker.getTodayTotalPhoneUsageSeconds(now)
        val todayGoalSec = dailyHistoryManager.getEffectiveDailyGoalSeconds(this)

        processPendingReloadFlags()

        val screenContinuousMins = totalScreenMs / 60_000L
        val inCall = isInCall()

        if (!overlayManager.isBlockerShowing && !isAlarmActive && !inCall) {
            if (screenLockManager.shouldTriggerNightLock(screenContinuousMins, nowMs = now, isInCall = inCall, isAlarmActive = isAlarmActive)) {
                screenLockManager.recordLockTriggered(now, this)
                mainHandler.post {
                    overlayManager.startNightDefenseBlock(screenLockManager.nightDurationSeconds)
                }
            } else if (screenLockManager.shouldTriggerIntervalLock(screenContinuousMins, nowMs = now, isInCall = inCall, isAlarmActive = isAlarmActive)) {
                screenLockManager.recordLockTriggered(now, this)
                mainHandler.post {
                    overlayManager.startIntervalBreakBlock(screenLockManager.intervalDurationSeconds)
                }
            }
        }

        if (isMorningWakeupLockPending && !isAlarmActive && targetPkg != DailyGoalManager.CURA_ALARM_PACKAGE) {
            triggerPendingMorningWakeupLockIfAllowed(now)
        }

        val isGhost = if (session != null && !session.isBufferActive) {
            ghostAppsStore.isGhostModeApp(session.packageName)
        } else {
            false
        }

        overlayManager.updateState(
            packageName = session?.packageName,
            appName = targetAppName,
            continuousDurationMs = session?.continuousDurationMs ?: 0L,
            totalScreenDurationMs = totalScreenMs,
            todayAppDurationSec = todayAppSec,
            todayTotalPhoneDurationSec = todayTotalPhoneSec,
            isBuffer = session?.isBufferActive ?: false,
            isGhostMode = isGhost,
            todayGoalSeconds = todayGoalSec
        )

        evaluateSmartDailyIntervention(now, totalScreenMs, inCall)
    }

    private fun processPendingReloadFlags() {
        if (shouldReloadMessageCatalog) {
            shouldReloadMessageCatalog = false
            overlayManager.reloadMessageCatalog()
        }
        if (shouldReloadScreenLockSettings) {
            shouldReloadScreenLockSettings = false
            screenLockManager = ScreenLockManager.fromContext(this)
        }
        if (shouldReloadAppLimitSettings) {
            shouldReloadAppLimitSettings = false
            appLimitManager = jp.cura.savetime.manager.AppLimitManager.fromContext(this)
        }
        if (shouldReloadSmartLimiterSettings) {
            shouldReloadSmartLimiterSettings = false
            dailyHistoryManager.loadFromPrefs()
        }
        if (shouldReloadGeminiSettings) {
            shouldReloadGeminiSettings = false
            geminiClient = GeminiAdvisorClient.fromContext(this)
        }
        if (shouldReloadGatekeeperSettings) {
            shouldReloadGatekeeperSettings = false
            unlockGatekeeper.loadFromPrefs()
        }
        if (shouldTriggerThirtySecondBlock) {
            shouldTriggerThirtySecondBlock = false
            mainHandlerPostBlock()
        }
        if (shouldTriggerOneHourSleepBlock) {
            shouldTriggerOneHourSleepBlock = false
            mainHandlerPostSleepBlock()
        }
    }

    private fun checkForegroundAppBlock(now: Long, prevCountdownSec: Int): Int {
        var nextCountdownSec = prevCountdownSec
        val fgSession = tracker.getCurrentForegroundSession()
        val currentPkg = fgSession?.packageName
        val inCall = isInCall()
        if (!overlayManager.isBlockerShowing && !isAlarmActive && !inCall && fgSession != null && currentPkg != null) {
            if (appLimitManager.isAppBlocked(currentPkg, now)) {
                tracker.resetAppContinuousSession(currentPkg, now)
                val remainingSec = appLimitManager.getBlockRemainingSeconds(currentPkg, now)
                val appName = fgSession.appName
                val reasonText = activeSmartBlockReasonMap[currentPkg]
                val isShowingForThisApp = overlayManager.isAppExclusiveBlockShowing && overlayManager.currentBlockedPackage == currentPkg
                if (!isShowingForThisApp) {
                    nextCountdownSec = remainingSec
                    mainHandler.post {
                        overlayManager.showAppExclusiveBlock(
                            packageName = currentPkg,
                            appName = appName,
                            remainingSeconds = remainingSec,
                            blockReasonText = reasonText,
                            onHomeClicked = { goToHomeScreen() }
                        )
                    }
                } else if (remainingSec != prevCountdownSec) {
                    nextCountdownSec = remainingSec
                    mainHandler.post {
                        overlayManager.updateAppBlockerCountdown(remainingSec)
                    }
                }
            } else {
                activeSmartBlockReasonMap.remove(currentPkg)
                if (overlayManager.isAppExclusiveBlockShowing && overlayManager.currentBlockedPackage != currentPkg) {
                    nextCountdownSec = -1
                    mainHandler.post {
                        overlayManager.hideAppExclusiveBlock()
                    }
                }

                val todayAppDurationMs = tracker.getTodayAppUsageSeconds(currentPkg, now) * 1000L
                val appLimit = appLimitManager.shouldTriggerAppLimitLock(
                    packageName = currentPkg,
                    continuousDurationMs = fgSession.continuousDurationMs,
                    nowMs = now,
                    isInCall = inCall,
                    isAlarmActive = isAlarmActive,
                    todayAppDurationMs = todayAppDurationMs
                )
                if (appLimit != null) {
                    appLimitManager.startAppBlock(appLimit.packageName, appLimit.blockDurationSeconds, now)
                    tracker.resetAppContinuousSession(appLimit.packageName, now)
                    val appName = appLimit.appName
                    val blockSeconds = appLimit.blockDurationSeconds
                    val limitDesc = if (appLimit.dailyLimitMinutes > 0L && todayAppDurationMs >= appLimit.dailyLimitMinutes * 60_000L) {
                        "${appName}の1日累計上限（${appLimit.dailyLimitMinutes}分）に達したためブロックします。"
                    } else {
                        getString(R.string.app_limit_exclusive_block_message, appName)
                    }
                    activeSmartBlockReasonMap[appLimit.packageName] = limitDesc
                    nextCountdownSec = blockSeconds
                    mainHandler.post {
                        overlayManager.showAppExclusiveBlock(
                            packageName = appLimit.packageName,
                            appName = appName,
                            remainingSeconds = blockSeconds,
                            blockReasonText = limitDesc,
                            onHomeClicked = { goToHomeScreen() }
                        )
                    }
                }
            }
        } else if (overlayManager.isAppExclusiveBlockShowing) {
            val currentBlocked = overlayManager.currentBlockedPackage
            if (currentBlocked != null && (currentPkg == null || currentPkg != currentBlocked)) {
                nextCountdownSec = -1
                mainHandler.post {
                    overlayManager.hideAppExclusiveBlock()
                }
            }
        }
        return nextCountdownSec
    }

    private fun refreshDailyUsageSnapshot(nowMs: Long) {
        lastHistoryRefreshMs = nowMs
        val liveTotalSec = tracker.getTodayTotalPhoneUsageSeconds(nowMs)
        val liveAppUsages = buildLiveAppUsages(nowMs)
        dailyHistoryManager.refreshFromUsageStats(
            context = this,
            usageStatsManager = usageStatsManager,
            nowMs = nowMs,
            ignoredPackages = dynamicIgnoredPackages.toSet(),
            liveTodayTotalSec = liveTotalSec,
            liveAppUsages = liveAppUsages
        )
        latestSevenDaySummaries = dailyHistoryManager.getAllSummaries()
        updateLiveBudgetSnapshot(nowMs)
    }

    private fun updateLiveBudgetSnapshot(nowMs: Long) {
        val logicalDayStart = DailyGoalManager.getLogicalDayStartMs(nowMs)
        val todayTotalSec = tracker.getTodayTotalPhoneUsageSeconds(nowMs)
        val goalSec = dailyHistoryManager.getEffectiveDailyGoalSeconds(this)
        val status = dailyHistoryManager.computeBudgetStatus(todayTotalSec, goalSec, logicalDayStart)
        latestBudgetStatus = status
        checkBudgetMilestoneNotification(status, logicalDayStart)
    }

    private fun checkBudgetMilestoneNotification(status: DailyBudgetStatus, logicalDayStart: Long) {
        if (lastBudgetAlertLogicalDayMs != logicalDayStart) {
            lastBudgetAlertLogicalDayMs = logicalDayStart
            lastBudgetAlertTier = 0
        }
        val tier = when {
            status.usageRatio >= 1.0 -> 2
            status.usageRatio >= 0.8 -> 1
            else -> 0
        }
        if (tier > lastBudgetAlertTier) {
            lastBudgetAlertTier = tier
            val title = if (tier == 2) {
                ":: DAILY_BUDGET EXCEEDED (100%)"
            } else {
                ":: DAILY_BUDGET WARNING (80%)"
            }
            val msg = if (tier == 2) {
                "本日のスマホ使用目標に達しました。ここから娯楽アプリへの自動停止を強化します。"
            } else {
                "本日の使用予算の80%を消化しました（残り ${TimelineGraphCalculator.formatDurationClean(status.remainingSeconds)}）。"
            }
            showDailyBudgetNotification(title, msg)
        }
    }

    private fun buildLiveAppUsages(nowMs: Long): List<AppDailyUsage> {
        val startOfDayMs = TimelineGraphCalculator.getStartOfDayMs(nowMs)
        val dayBars = TimelineGraphCalculator.buildDayBars(tracker.getTimeline(), startOfDayMs)
        val grouped = dayBars.groupBy { it.packageName }
        return grouped.map { (pkg, bars) ->
            val sumSec = bars.sumOf { it.durationSeconds.toLong() }
            val name = bars.firstOrNull()?.appName ?: getAppName(pkg)
            AppDailyUsage(packageName = pkg, appName = name, totalSeconds = sumSec, launchCount = bars.size)
        }.sortedByDescending { it.totalSeconds }.take(15)
    }

    private fun evaluateSmartDailyIntervention(nowMs: Long, totalScreenMs: Long, inCall: Boolean) {
        if (!dailyHistoryManager.isSmartStopEnabled) return
        if (overlayManager.isBlockerShowing || overlayManager.isAppExclusiveBlockShowing || isAlarmActive || inCall) return

        val fgSession = tracker.getCurrentForegroundSession() ?: return
        val pkg = fgSession.packageName
        if (appLimitManager.isAppBlocked(pkg, nowMs)) return

        val graceUntil = smartGraceUntilMsMap[pkg] ?: 0L
        if (nowMs < graceUntil) return

        val budgetStatus = latestBudgetStatus ?: return
        val logicalDayStart = DailyGoalManager.getLogicalDayStartMs(nowMs)
        val appTodaySec = tracker.getTodayAppUsageSeconds(pkg, nowMs)
        val appAvg7dSec = dailyHistoryManager.getAppSevenDayAverageSeconds(pkg, logicalDayStart)
        val todaySummary = dailyHistoryManager.getSummaryForDay(logicalDayStart)
        val appLaunchCount = todaySummary?.appUsages?.firstOrNull { it.packageName == pkg }?.launchCount
            ?: tracker.getTimeline().count { it.packageName == pkg && it.timestampMs >= logicalDayStart }
        val isGame = ghostAppsStore.isGhostModeApp(pkg)
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val hour = cal.get(Calendar.HOUR_OF_DAY)

        // 1. Gemini AI スマート評価（APIキー設定時・10分クールダウン）
        if (dailyHistoryManager.isAiAutoStopEnabled &&
            geminiClient.isConfigured() &&
            !isAiEvalInFlight &&
            !smartStopPolicy.isEssentialApp(pkg) &&
            (nowMs - lastAiEvaluationMs >= 10 * 60_000L) &&
            (budgetStatus.usageRatio >= 0.50 || fgSession.continuousDurationMs >= 10 * 60_000L)
        ) {
            isAiEvalInFlight = true
            lastAiEvaluationMs = nowMs
            val ctx = StopEvaluationContext(
                currentHour = hour,
                budgetStatus = budgetStatus,
                currentPackageName = pkg,
                currentAppName = fgSession.appName,
                currentAppTodaySeconds = appTodaySec,
                currentAppSevenDayAvgSeconds = appAvg7dSec,
                currentAppContinuousSeconds = fgSession.continuousDurationMs / 1000L,
                screenContinuousSeconds = totalScreenMs / 1000L,
                recentDays = dailyHistoryManager.getPastDaysSummaries(logicalDayStart, 7),
                todayTopApps = todaySummary?.appUsages ?: buildLiveAppUsages(nowMs)
            )
            serviceScope.launch {
                try {
                    val aiDecision = geminiClient.evaluateStopDecision(ctx)
                    val evalNow = System.currentTimeMillis()
                    if (aiDecision != null && aiDecision.action != SmartStopAction.NONE) {
                        val stillSafeContext = !isInCall() && !isAlarmActive && !overlayManager.isBlockerShowing
                        val currentFgPkg = tracker.getCurrentForegroundSession()?.packageName
                        if (stillSafeContext && (aiDecision.action != SmartStopAction.BLOCK_APP || currentFgPkg == pkg)) {
                            applySmartDecision(pkg, fgSession.appName, aiDecision, evalNow)
                        }
                    }
                } finally {
                    isAiEvalInFlight = false
                }
            }
        }

        // 2. ローカル適応ポリシー（即時・オフライン対応）
        val localDecision = smartStopPolicy.evaluate(
            budgetStatus = budgetStatus,
            packageName = pkg,
            appName = fgSession.appName,
            isGameCategory = isGame,
            appTodaySeconds = appTodaySec,
            appSevenDayAvgSeconds = appAvg7dSec,
            appLaunchCountToday = appLaunchCount,
            appContinuousMs = fgSession.continuousDurationMs,
            screenContinuousMs = totalScreenMs,
            hourOfDay = hour,
            nowMs = nowMs,
            isInCall = inCall,
            isAlarmActive = isAlarmActive,
            lastInterventionAtMs = lastLocalSmartInterventionMs
        )

        if (localDecision.action != SmartStopAction.NONE) {
            lastLocalSmartInterventionMs = nowMs
            applySmartDecision(pkg, fgSession.appName, localDecision, nowMs)
        }
    }

    private fun applySmartDecision(
        packageName: String,
        appName: String,
        decision: SmartStopDecision,
        nowMs: Long
    ) {
        if (decision.reason.isNotBlank()) {
            latestSmartInterventionReason = decision.reason
        }
        val header = if (decision.source == DecisionSource.GEMINI_AI) "GEMINI_AI" else "DAILY_PACE"
        val displayMsg = decision.curaMessage.ifBlank { decision.reason }

        when (decision.action) {
            SmartStopAction.NONE -> Unit
            SmartStopAction.WARN -> {
                overlayManager.showSmartAlertBalloon(header, displayMsg, autoHideSec = 10)
            }
            SmartStopAction.BLOCK_APP -> {
                val blockSec = decision.durationSeconds.coerceIn(60, 1800)
                activeSmartBlockReasonMap[packageName] = "$displayMsg\n(${decision.reason})"
                appLimitManager.startAppBlock(packageName, blockSec, nowMs)
                tracker.resetAppContinuousSession(packageName, nowMs)
                mainHandler.post {
                    if (!overlayManager.isBlockerShowing && !isInCall() && !isAlarmActive) {
                        overlayManager.showAppExclusiveBlock(
                            packageName = packageName,
                            appName = appName,
                            remainingSeconds = blockSec,
                            blockReasonText = activeSmartBlockReasonMap[packageName],
                            onHomeClicked = { goToHomeScreen() }
                        )
                    }
                }
            }
            SmartStopAction.LOCK_SCREEN -> {
                val lockSec = decision.durationSeconds.coerceIn(60, 1800)
                screenLockManager.recordLockTriggered(nowMs, this)
                mainHandler.post {
                    if (!overlayManager.isBlockerShowing && !isInCall() && !isAlarmActive) {
                        overlayManager.startScreenBlock(
                            durationSeconds = lockSec,
                            tagText = ":: CURA // $header",
                            messageText = "$displayMsg\n\n[${decision.reason}]"
                        )
                    }
                }
            }
        }
    }

    private fun goToHomeScreen() {
        val currentBlocked = overlayManager.currentBlockedPackage
        if (currentBlocked != null) {
            tracker.onAppPaused(currentBlocked, System.currentTimeMillis())
        }
        mainHandler.post {
            try {
                val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                startActivity(homeIntent)
            } catch (_: Exception) {}
            overlayManager.hideAppExclusiveBlock()
        }
    }

    private fun onAppSwitchedImmediate(packageName: String, appName: String, timestampMs: Long) {
        if (!::appLimitManager.isInitialized || !::overlayManager.isInitialized) return
        if (dynamicIgnoredPackages.contains(packageName) || packageName == this.packageName) {
            if (overlayManager.isAppExclusiveBlockShowing) {
                mainHandler.post {
                    overlayManager.hideAppExclusiveBlock()
                }
            }
            return
        }
        if (appLimitManager.isAppBlocked(packageName, timestampMs)) {
            val remainingSec = appLimitManager.getBlockRemainingSeconds(packageName, timestampMs)
            val reasonText = activeSmartBlockReasonMap[packageName]
            mainHandler.post {
                overlayManager.showAppExclusiveBlock(
                    packageName = packageName,
                    appName = appName,
                    remainingSeconds = remainingSec,
                    blockReasonText = reasonText,
                    onHomeClicked = { goToHomeScreen() }
                )
            }
        } else if (overlayManager.isAppExclusiveBlockShowing && overlayManager.currentBlockedPackage != packageName) {
            mainHandler.post {
                overlayManager.hideAppExclusiveBlock()
            }
        }
    }

    private fun checkAndTriggerMorningWakeupLock(nowMs: Long) {
        if (DailyGoalManager.shouldTriggerMorningWakeupLock(this, nowMs)) {
            DailyGoalManager.recordMorningWakeupLockTriggered(this, nowMs)
            mainHandler.post {
                overlayManager.startMorningWakeupBlock(60)
            }
        }
    }

    private fun triggerPendingMorningWakeupLockIfAllowed(nowMs: Long) {
        if (isMorningWakeupLockPending || DailyGoalManager.shouldTriggerMorningWakeupLock(this, nowMs)) {
            isMorningWakeupLockPending = false
            DailyGoalManager.recordMorningWakeupLockTriggered(this, nowMs)
            mainHandler.postDelayed({
                overlayManager.startMorningWakeupBlock(60)
            }, 800L)
        }
    }

    private fun mainHandlerPostBlock() {
        mainHandler.post {
            overlayManager.startThirtySecondBlock(30)
        }
    }

    private fun mainHandlerPostSleepBlock() {
        mainHandler.post {
            overlayManager.startOneHourSleepBlock(3600)
        }
    }

    private fun isInCall(): Boolean {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return false
        return audioManager.mode == android.media.AudioManager.MODE_IN_CALL ||
            audioManager.mode == android.media.AudioManager.MODE_IN_COMMUNICATION
    }

    private fun resumeScreenBlockIfNeeded(nowMs: Long) {
        val activeEndTime = ScreenLockManager.getActiveLockEndTime(this)
        if (activeEndTime > nowMs && !overlayManager.isBlockerShowing && !isAlarmActive && !isInCall()) {
            val remainingSec = ((activeEndTime - nowMs) / 1000L).coerceAtLeast(0L).toInt()
            if (remainingSec > 0) {
                mainHandler.post {
                    overlayManager.startScreenBlock(
                        durationSeconds = remainingSec,
                        tagText = ":: CURA // RESUMED_LOCK",
                        messageText = "画面ロックの残り時間があります。\n画面を伏せて少しだけ体を休めましょうね。"
                    )
                }
            }
        }
    }

    private fun detectAndRegisterDefaultLauncher() {
        try {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
            }
            val resolveInfo = packageManagerHelper.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            val launcherPkg = resolveInfo?.activityInfo?.packageName
            if (!launcherPkg.isNullOrBlank()) {
                dynamicIgnoredPackages.add(launcherPkg)
            }
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun backfillDayTimelineFromUsageStats(nowMs: Long) {
        val manager = usageStatsManager ?: return
        val startOfDayMs = TimelineGraphCalculator.getStartOfDayMs(nowMs)
        val events = try {
            manager.queryEvents(startOfDayMs, nowMs)
        } catch (_: Exception) {
            null
        } ?: return
        val event = UsageEvents.Event()

        val historical = mutableListOf<jp.cura.savetime.model.TimelineEntry>()
        var activePkg: String? = null
        var activeAppName: String = ""
        var activeStartMs: Long = 0L
        val ignoredSnapshot = dynamicIgnoredPackages.toSet()

        fun closeCurrentSegment(endMs: Long) {
            val pkg = activePkg ?: return
            if (!ignoredSnapshot.contains(pkg)) {
                val durSec = ((endMs - activeStartMs) / 1000L).coerceIn(1L, 7200L)
                historical.add(
                    jp.cura.savetime.model.TimelineEntry(
                        packageName = pkg,
                        appName = activeAppName,
                        timestampMs = activeStartMs,
                        durationSeconds = durSec
                    )
                )
            }
            activePkg = null
        }

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val pkg = event.packageName ?: continue
            val time = event.timeStamp

            if (pkg == packageName ||
                pkg.contains("systemui", ignoreCase = true) ||
                pkg.contains("inputmethod", ignoreCase = true) ||
                pkg.contains("keyboard", ignoreCase = true)
            ) {
                continue
            }

            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED,
                UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                    if (ignoredSnapshot.contains(pkg)) {
                        closeCurrentSegment(time)
                    } else if (activePkg != pkg) {
                        closeCurrentSegment(time)
                        activePkg = pkg
                        activeAppName = getAppName(pkg)
                        activeStartMs = time
                    }
                }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                    closeCurrentSegment(time)
                }
            }
        }
        if (activePkg != null) {
            closeCurrentSegment(nowMs)
        }
        if (historical.isNotEmpty()) {
            tracker.seedHistoricalTimeline(historical)
        }
    }

    @Suppress("DEPRECATION")
    private fun pollUsageEvents(startTime: Long, endTime: Long) {
        val manager = usageStatsManager ?: return
        val events = try {
            manager.queryEvents(startTime, endTime)
        } catch (_: Exception) {
            null
        } ?: return
        val event = UsageEvents.Event()

        var latestEventTime = lastProcessedEventTimestamp

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val pkg = event.packageName ?: continue
            val time = event.timeStamp

            if (time <= lastProcessedEventTimestamp) {
                continue
            }

            if (pkg == packageName ||
                pkg.contains("systemui", ignoreCase = true) ||
                pkg.contains("inputmethod", ignoreCase = true) ||
                pkg.contains("keyboard", ignoreCase = true)
            ) {
                continue
            }

            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED,
                UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                    if (time > latestEventTime) {
                        latestEventTime = time
                    }
                    val appName = getAppName(pkg)
                    val alert = tracker.onAppForeground(pkg, appName, time)
                    if (alert != null) {
                        showThresholdAlertNotification(alert)
                    }
                    onAppSwitchedImmediate(pkg, appName, time)
                }
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED -> {
                    if (time > latestEventTime) {
                        latestEventTime = time
                    }
                    tracker.onAppPaused(pkg, time)
                    if (overlayManager.isAppExclusiveBlockShowing && overlayManager.currentBlockedPackage == pkg) {
                        mainHandler.post {
                            overlayManager.hideAppExclusiveBlock()
                        }
                    }
                }
            }
        }

        if (latestEventTime > lastProcessedEventTimestamp) {
            lastProcessedEventTimestamp = latestEventTime
        }
    }

    private fun getAppName(packageName: String): String {
        return jp.cura.savetime.util.AppNameResolver.resolveAppName(this, packageName)
    }

    private fun updateMonitorNotification() {
        val session = tracker.getCurrentSession()
        val totalScreenMs = tracker.getTotalContinuousScreenDurationMs()
        val screenMinutes = totalScreenMs / (60 * 1000L)
        val status = latestBudgetStatus
        val budgetSuffix = if (status != null) {
            " | 本日 ${(status.usageRatio * 100).toInt()}%"
        } else {
            ""
        }

        val text = if (session != null && !session.isBufferActive) {
            val minutes = session.continuousDurationMs / (60 * 1000L)
            val seconds = (session.continuousDurationMs / 1000L) % 60
            "[${session.appName}] ${minutes}m${seconds}s (画面連続: ${screenMinutes}分$budgetSuffix)"
        } else if (screenMinutes > 0) {
            "待機中 (画面連続操作: ${screenMinutes}分$budgetSuffix)"
        } else {
            "監視中: アプリ待機中$budgetSuffix"
        }

        val notification = buildMonitorNotification(text)
        notificationManager.notify(NOTIFICATION_ID_MONITOR, notification)
    }

    private fun buildMonitorNotification(content: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_MONITOR)
            .setContentTitle("CURA SAVETIME // 常駐監視中")
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun showThresholdAlertNotification(alert: ThresholdAlert) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            alert.thresholdMinutes.toInt(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setContentTitle(":: SAVETIME WARNING (${alert.thresholdMinutes}分連続)")
            .setContentText(alert.message)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(alert.thresholdMinutes.toInt(), notification)
    }

    private fun showDailyBudgetNotification(title: String, message: String) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID_DAILY_BUDGET,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setContentTitle(title)
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(NOTIFICATION_ID_DAILY_BUDGET, notification)
    }

    private fun broadcastState() {
        val intent = Intent(ACTION_STATE_CHANGED)
        sendBroadcast(intent)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val monitorChannel = NotificationChannel(
                CHANNEL_MONITOR,
                "連続使用監視ステータス",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "フォアグラウンドアプリの連続使用時間を常時表示します"
            }

            val alertChannel = NotificationChannel(
                CHANNEL_ALERT,
                "連続使いすぎ警告通知",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "設定した連続時間や日次予算を超えた際に警告を発行します"
            }

            notificationManager.createNotificationChannel(monitorChannel)
            notificationManager.createNotificationChannel(alertChannel)
        }
    }

    private fun stopServiceInternal() {
        isRunning = false
        latestBudgetStatus = null
        latestSmartInterventionReason = ""
        mainHandler.removeCallbacksAndMessages(null)
        monitorLoopJob?.cancel()
        serviceJob.cancel()
        if (::overlayManager.isInitialized) {
            overlayManager.removeOverlay()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        if (::notificationManager.isInitialized) {
            notificationManager.cancel(NOTIFICATION_ID_MONITOR)
            notificationManager.cancel(1002)
        }
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {}
        broadcastState()
        stopSelf()
    }

    override fun onDestroy() {
        if (activeInstance == this) {
            activeInstance = null
        }
        stopServiceInternal()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
