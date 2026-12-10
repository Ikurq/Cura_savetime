package jp.cura.savetime.manager

import jp.cura.savetime.model.AppDailyUsage
import jp.cura.savetime.model.DailyUsageSummary
import jp.cura.savetime.model.PaceLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class DailyUsageHistoryManagerTest {

    private lateinit var historyManager: DailyUsageHistoryManager
    private val tz = TimeZone.getTimeZone("Asia/Tokyo")

    private fun logicalDayMs(year: Int, month: Int, day: Int): Long {
        val cal = Calendar.getInstance(tz).apply {
            set(year, month - 1, day, 4, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }

    @Before
    fun setUp() {
        historyManager = DailyUsageHistoryManager(prefs = null)
    }

    @Test
    fun testSevenDayAverage_excludesCurrentDayAndZeroDays() {
        val today = logicalDayMs(2026, 12, 10)
        val dayMinus1 = logicalDayMs(2026, 12, 9)
        val dayMinus2 = logicalDayMs(2026, 12, 8)
        val dayMinus3 = logicalDayMs(2026, 12, 7)

        historyManager.recordDaySummary(DailyUsageSummary(today, "2026-12-10", totalSeconds = 9999L))
        historyManager.recordDaySummary(DailyUsageSummary(dayMinus1, "2026-12-09", totalSeconds = 3600L))
        historyManager.recordDaySummary(DailyUsageSummary(dayMinus2, "2026-12-08", totalSeconds = 7200L))
        historyManager.recordDaySummary(DailyUsageSummary(dayMinus3, "2026-12-07", totalSeconds = 0L))

        // 過去日のうち >0 の日 (3600, 7200) の平均 = 5400秒
        assertEquals(5400L, historyManager.getSevenDayAverageSeconds(today))
        assertEquals(3600L, historyManager.getYesterdaySeconds(today))
    }

    @Test
    fun testAppSevenDayAverage_computesPerAppAverage() {
        val today = logicalDayMs(2026, 12, 10)
        val d1 = logicalDayMs(2026, 12, 9)
        val d2 = logicalDayMs(2026, 12, 8)

        historyManager.recordDaySummary(
            DailyUsageSummary(
                d1, "2026-12-09", 5000L,
                appUsages = listOf(AppDailyUsage("com.google.android.youtube", "YouTube", 2000L, 5))
            )
        )
        historyManager.recordDaySummary(
            DailyUsageSummary(
                d2, "2026-12-08", 4000L,
                appUsages = listOf(AppDailyUsage("com.google.android.youtube", "YouTube", 1000L, 3))
            )
        )

        assertEquals(1500L, historyManager.getAppSevenDayAverageSeconds("com.google.android.youtube", today))
        assertEquals(0L, historyManager.getAppSevenDayAverageSeconds("com.twitter.android", today))
    }

    @Test
    fun testComputeBudgetStatus_assignsCorrectPaceLevels() {
        val today = logicalDayMs(2026, 12, 10)
        val goal = 10_000L

        val normal = historyManager.computeBudgetStatus(5_000L, goal, today)
        assertEquals(PaceLevel.NORMAL, normal.paceLevel)
        assertEquals(5_000L, normal.remainingSeconds)

        val caution = historyManager.computeBudgetStatus(7_500L, goal, today)
        assertEquals(PaceLevel.CAUTION, caution.paceLevel)

        val warning = historyManager.computeBudgetStatus(9_200L, goal, today)
        assertEquals(PaceLevel.WARNING, warning.paceLevel)

        val exceeded = historyManager.computeBudgetStatus(11_000L, goal, today)
        assertEquals(PaceLevel.EXCEEDED, exceeded.paceLevel)
        assertEquals(0L, exceeded.remainingSeconds)
        assertTrue(exceeded.usageRatio >= 1.1)
    }

    @Test
    fun testRetentionCap_keepsMaximum14DaysSortedDescending() {
        for (i in 1..20) {
            val day = logicalDayMs(2026, 12, 1) + i * 86_400_000L
            historyManager.recordDaySummary(DailyUsageSummary(day, "day-$i", totalSeconds = i * 100L))
        }
        val all = historyManager.getAllSummaries()
        assertEquals(14, all.size)
        assertTrue(all.first().logicalDayStartMs > all.last().logicalDayStartMs)
    }
}
