package jp.cura.savetime.manager

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.SharedPreferences
import jp.cura.savetime.model.AppDailyUsage
import jp.cura.savetime.model.DailyBudgetStatus
import jp.cura.savetime.model.DailyUsageSummary
import jp.cura.savetime.model.PaceLevel
import jp.cura.savetime.util.AppNameResolver
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 過去7〜14日間の論理日（朝4:00〜翌朝4:00）別スマホ使用量履歴、
 * 7日平均比較、および本日の予算消化ペース・設定を管理するクラス（スレッドセーフ）
 */
class DailyUsageHistoryManager(
    private val prefs: SharedPreferences? = null
) {
    companion object {
        const val PREFS_NAME = "cura_smart_limiter_prefs"
        private const val KEY_HISTORY_JSON = "key_daily_history_json"
        private const val KEY_SMART_STOP_ENABLED = "key_smart_stop_enabled"
        private const val KEY_AI_AUTO_STOP_ENABLED = "key_ai_auto_stop_enabled"
        private const val KEY_CUSTOM_GOAL_ENABLED = "key_custom_goal_enabled"
        private const val KEY_CUSTOM_GOAL_MINUTES = "key_custom_goal_minutes"
        private const val KEY_LAST_CALIBRATION_COMMENT = "key_last_calibration_comment"
        const val MAX_RETENTION_DAYS = 14
        const val DEFAULT_CUSTOM_GOAL_MINUTES = 180L

        private val json = Json { ignoreUnknownKeys = true }

        fun fromContext(context: Context): DailyUsageHistoryManager {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return DailyUsageHistoryManager(prefs).apply { loadFromPrefs() }
        }
    }

    private val lock = Any()
    private val summariesMap = mutableMapOf<Long, DailyUsageSummary>()

    private var smartStopBacking: Boolean = true
    private var aiAutoStopBacking: Boolean = true
    private var customGoalBacking: Boolean = false
    private var customGoalMinutesBacking: Long = DEFAULT_CUSTOM_GOAL_MINUTES
    private var lastCalibrationCommentBacking: String = ""

    var isSmartStopEnabled: Boolean
        get() = synchronized(lock) { smartStopBacking }
        set(value) {
            synchronized(lock) {
                smartStopBacking = value
                prefs?.edit()?.putBoolean(KEY_SMART_STOP_ENABLED, value)?.apply()
            }
        }

    var isAiAutoStopEnabled: Boolean
        get() = synchronized(lock) { aiAutoStopBacking }
        set(value) {
            synchronized(lock) {
                aiAutoStopBacking = value
                prefs?.edit()?.putBoolean(KEY_AI_AUTO_STOP_ENABLED, value)?.apply()
            }
        }

    var isCustomGoalEnabled: Boolean
        get() = synchronized(lock) { customGoalBacking }
        set(value) {
            synchronized(lock) {
                customGoalBacking = value
                prefs?.edit()?.putBoolean(KEY_CUSTOM_GOAL_ENABLED, value)?.apply()
            }
        }

    var customGoalMinutes: Long
        get() = synchronized(lock) { customGoalMinutesBacking }
        set(value) {
            val clamped = value.coerceIn(30L, 720L)
            synchronized(lock) {
                customGoalMinutesBacking = clamped
                prefs?.edit()?.putLong(KEY_CUSTOM_GOAL_MINUTES, clamped)?.apply()
            }
        }

    var lastCalibrationComment: String
        get() = synchronized(lock) { lastCalibrationCommentBacking }
        set(value) {
            synchronized(lock) {
                lastCalibrationCommentBacking = value
                prefs?.edit()?.putString(KEY_LAST_CALIBRATION_COMMENT, value)?.apply()
            }
        }

    fun loadFromPrefs() = synchronized(lock) {
        val p = prefs ?: return
        smartStopBacking = p.getBoolean(KEY_SMART_STOP_ENABLED, true)
        aiAutoStopBacking = p.getBoolean(KEY_AI_AUTO_STOP_ENABLED, true)
        customGoalBacking = p.getBoolean(KEY_CUSTOM_GOAL_ENABLED, false)
        customGoalMinutesBacking = p.getLong(KEY_CUSTOM_GOAL_MINUTES, DEFAULT_CUSTOM_GOAL_MINUTES).coerceIn(30L, 720L)
        lastCalibrationCommentBacking = p.getString(KEY_LAST_CALIBRATION_COMMENT, "") ?: ""

        val raw = p.getString(KEY_HISTORY_JSON, null) ?: return
        try {
            val list = json.decodeFromString<List<DailyUsageSummary>>(raw)
            summariesMap.clear()
            list.forEach { summariesMap[it.logicalDayStartMs] = it }
        } catch (_: Exception) {}
    }

    private fun saveToPrefsLocked() {
        val p = prefs ?: return
        try {
            val sorted = summariesMap.values.sortedByDescending { it.logicalDayStartMs }
            p.edit().putString(KEY_HISTORY_JSON, json.encodeToString(sorted)).apply()
        } catch (_: Exception) {}
    }

    fun recordDaySummary(summary: DailyUsageSummary) = synchronized(lock) {
        summariesMap[summary.logicalDayStartMs] = summary
        trimToRetentionLimitLocked()
        saveToPrefsLocked()
    }

    private fun trimToRetentionLimitLocked() {
        if (summariesMap.size <= MAX_RETENTION_DAYS) return
        val keysToKeep = summariesMap.keys.sortedDescending().take(MAX_RETENTION_DAYS).toHashSet()
        summariesMap.keys.retainAll(keysToKeep)
    }

    fun getAllSummaries(): List<DailyUsageSummary> = synchronized(lock) {
        return summariesMap.values.sortedByDescending { it.logicalDayStartMs }
    }

    fun getSummaryForDay(logicalDayStartMs: Long): DailyUsageSummary? = synchronized(lock) {
        return summariesMap[logicalDayStartMs]
    }

    fun getPastDaysSummaries(currentLogicalDayStartMs: Long, maxDays: Int = 7): List<DailyUsageSummary> = synchronized(lock) {
        return summariesMap.values
            .filter { it.logicalDayStartMs < currentLogicalDayStartMs }
            .sortedByDescending { it.logicalDayStartMs }
            .take(maxDays)
    }

    fun getSevenDayAverageSeconds(currentLogicalDayStartMs: Long): Long = synchronized(lock) {
        val pastNonZero = summariesMap.values
            .filter { it.logicalDayStartMs < currentLogicalDayStartMs && it.totalSeconds > 0L }
            .sortedByDescending { it.logicalDayStartMs }
            .take(7)
        if (pastNonZero.isEmpty()) return 0L
        return pastNonZero.sumOf { it.totalSeconds } / pastNonZero.size
    }

    fun getYesterdaySeconds(currentLogicalDayStartMs: Long): Long = synchronized(lock) {
        val targetStart = currentLogicalDayStartMs - 86_400_000L
        val match = summariesMap.values.minByOrNull { kotlin.math.abs(it.logicalDayStartMs - targetStart) }
        return if (match != null && kotlin.math.abs(match.logicalDayStartMs - targetStart) <= 7_200_000L) {
            match.totalSeconds
        } else {
            0L
        }
    }

    fun getAppSevenDayAverageSeconds(packageName: String, currentLogicalDayStartMs: Long): Long = synchronized(lock) {
        val pastDays = summariesMap.values
            .filter { it.logicalDayStartMs < currentLogicalDayStartMs }
            .sortedByDescending { it.logicalDayStartMs }
            .take(7)
        val usages = pastDays.mapNotNull { day ->
            day.appUsages.firstOrNull { it.packageName == packageName }?.totalSeconds?.takeIf { it > 0L }
        }
        if (usages.isEmpty()) return 0L
        return usages.sum() / usages.size
    }

    fun getEffectiveDailyGoalSeconds(context: Context): Long = synchronized(lock) {
        return if (customGoalBacking && customGoalMinutesBacking > 0L) {
            customGoalMinutesBacking * 60L
        } else {
            DailyGoalManager.getTodayGoalSeconds(context)
        }
    }

    fun computeBudgetStatus(
        todayTotalSeconds: Long,
        dailyGoalSeconds: Long,
        currentLogicalDayStartMs: Long
    ): DailyBudgetStatus {
        val safeGoal = dailyGoalSeconds.coerceAtLeast(1L)
        val ratio = todayTotalSeconds.toDouble() / safeGoal.toDouble()
        val pace = when {
            ratio >= 1.00 -> PaceLevel.EXCEEDED
            ratio >= 0.90 -> PaceLevel.WARNING
            ratio >= 0.70 -> PaceLevel.CAUTION
            else -> PaceLevel.NORMAL
        }
        return DailyBudgetStatus(
            todayTotalSeconds = todayTotalSeconds,
            dailyGoalSeconds = safeGoal,
            usageRatio = ratio,
            remainingSeconds = (safeGoal - todayTotalSeconds).coerceAtLeast(0L),
            sevenDayAvgSeconds = getSevenDayAverageSeconds(currentLogicalDayStartMs),
            yesterdaySeconds = getYesterdaySeconds(currentLogicalDayStartMs),
            paceLevel = pace
        )
    }

    /**
     * UsageStatsManager から過去7日間の欠損日・本日サマリーを集計して更新する
     */
    @Suppress("DEPRECATION")
    fun refreshFromUsageStats(
        context: Context,
        usageStatsManager: UsageStatsManager?,
        nowMs: Long = System.currentTimeMillis(),
        ignoredPackages: Set<String> = emptySet(),
        liveTodayTotalSec: Long = 0L,
        liveAppUsages: List<AppDailyUsage> = emptyList()
    ) {
        val currentLogicalDayStart = DailyGoalManager.getLogicalDayStartMs(nowMs)
        val dateFormat = SimpleDateFormat("MM/dd (E)", Locale.JAPAN).apply {
            timeZone = TimeZone.getDefault()
        }

        val missingDays = mutableListOf<Long>()
        synchronized(lock) {
            for (daysAgo in 1..7) {
                val dayStart = currentLogicalDayStart - daysAgo * 86_400_000L
                val existing = summariesMap[dayStart]
                if (existing == null || existing.totalSeconds == 0L) {
                    missingDays.add(dayStart)
                }
            }
        }

        val aggregatedPast = mutableListOf<DailyUsageSummary>()
        if (usageStatsManager != null) {
            for (dayStart in missingDays) {
                val dayEnd = dayStart + 86_400_000L
                val summary = aggregateDayFromEvents(
                    context = context,
                    usageStatsManager = usageStatsManager,
                    dayStartMs = dayStart,
                    dayEndMs = dayEnd,
                    dateLabel = dateFormat.format(Date(dayStart)),
                    ignoredPackages = ignoredPackages
                )
                if (summary != null && summary.totalSeconds > 0L) {
                    aggregatedPast.add(summary)
                }
            }
        }

        val todayFromStats = if (usageStatsManager != null) {
            aggregateDayFromEvents(
                context = context,
                usageStatsManager = usageStatsManager,
                dayStartMs = currentLogicalDayStart,
                dayEndMs = nowMs,
                dateLabel = "今日",
                ignoredPackages = ignoredPackages
            )
        } else {
            null
        } ?: DailyUsageSummary(currentLogicalDayStart, "今日", liveTodayTotalSec, appUsages = liveAppUsages)

        val mergedApps = mergeAppUsages(todayFromStats.appUsages, liveAppUsages)
        val mergedTotal = maxOf(todayFromStats.totalSeconds, liveTodayTotalSec)
        val finalToday = todayFromStats.copy(
            totalSeconds = mergedTotal,
            appUsages = mergedApps
        )

        synchronized(lock) {
            aggregatedPast.forEach { summariesMap[it.logicalDayStartMs] = it }
            summariesMap[currentLogicalDayStart] = finalToday
            trimToRetentionLimitLocked()
            saveToPrefsLocked()
        }
    }

    private fun mergeAppUsages(
        statsApps: List<AppDailyUsage>,
        liveApps: List<AppDailyUsage>
    ): List<AppDailyUsage> {
        val map = linkedMapOf<String, AppDailyUsage>()
        for (a in statsApps) {
            map[a.packageName] = a
        }
        for (l in liveApps) {
            val prev = map[l.packageName]
            if (prev == null) {
                map[l.packageName] = l
            } else {
                map[l.packageName] = prev.copy(
                    totalSeconds = maxOf(prev.totalSeconds, l.totalSeconds),
                    launchCount = maxOf(prev.launchCount, l.launchCount)
                )
            }
        }
        return map.values.sortedByDescending { it.totalSeconds }.take(15)
    }

    @Suppress("DEPRECATION")
    private fun aggregateDayFromEvents(
        context: Context,
        usageStatsManager: UsageStatsManager,
        dayStartMs: Long,
        dayEndMs: Long,
        dateLabel: String,
        ignoredPackages: Set<String>
    ): DailyUsageSummary? {
        if (dayStartMs >= dayEndMs) return null
        val events = try {
            usageStatsManager.queryEvents(dayStartMs, dayEndMs)
        } catch (_: Exception) {
            null
        } ?: return null

        val event = UsageEvents.Event()
        val appSecondsMap = mutableMapOf<String, Long>()
        val appLaunchesMap = mutableMapOf<String, Int>()
        val hourSeconds = LongArray(24)
        var totalSeconds = 0L
        var nightSeconds = 0L
        var activePkg: String? = null
        var activeStartMs = 0L
        val cal = Calendar.getInstance()

        fun closeSegment(endMs: Long) {
            val pkg = activePkg
            if (pkg != null && activeStartMs > 0L && !ignoredPackages.contains(pkg)) {
                val durSec = ((endMs - activeStartMs) / 1000L).coerceIn(0L, 7200L)
                if (durSec > 0L) {
                    totalSeconds += durSec
                    appSecondsMap[pkg] = (appSecondsMap[pkg] ?: 0L) + durSec
                    cal.timeInMillis = activeStartMs
                    val hour = cal.get(Calendar.HOUR_OF_DAY)
                    hourSeconds[hour] += durSec
                    if (hour >= 23 || hour < 4) {
                        nightSeconds += durSec
                    }
                }
            }
            activePkg = null
            activeStartMs = 0L
        }

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val pkg = event.packageName ?: continue
            val time = event.timeStamp
            if (pkg == context.packageName ||
                pkg.contains("systemui", ignoreCase = true) ||
                pkg.contains("inputmethod", ignoreCase = true) ||
                pkg.contains("keyboard", ignoreCase = true)
            ) {
                continue
            }

            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED,
                UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                    closeSegment(time)
                    if (!ignoredPackages.contains(pkg)) {
                        activePkg = pkg
                        activeStartMs = time
                        appLaunchesMap[pkg] = (appLaunchesMap[pkg] ?: 0) + 1
                    }
                }
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.MOVE_TO_BACKGROUND -> {
                    if (pkg == activePkg) {
                        closeSegment(time)
                    }
                }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                    closeSegment(time)
                }
            }
        }
        closeSegment(dayEndMs)

        val peakHour = hourSeconds.indices.maxByOrNull { hourSeconds[it] }
            ?.takeIf { hourSeconds[it] > 0L } ?: -1

        val topApps = appSecondsMap.entries
            .sortedByDescending { it.value }
            .take(15)
            .map { (pkg, sec) ->
                AppDailyUsage(
                    packageName = pkg,
                    appName = AppNameResolver.resolveAppName(context, pkg),
                    totalSeconds = sec,
                    launchCount = appLaunchesMap[pkg] ?: 1
                )
            }

        return DailyUsageSummary(
            logicalDayStartMs = dayStartMs,
            dateLabel = dateLabel,
            totalSeconds = totalSeconds,
            nightSeconds = nightSeconds,
            peakHour = peakHour,
            appUsages = topApps
        )
    }
}
