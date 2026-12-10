package jp.cura.savetime.limiter

import jp.cura.savetime.model.DailyBudgetStatus
import jp.cura.savetime.model.DecisionSource
import jp.cura.savetime.model.PaceLevel
import jp.cura.savetime.model.SmartStopAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SmartStopPolicyTest {

    private lateinit var policy: SmartStopPolicy

    @Before
    fun setUp() {
        policy = SmartStopPolicy()
    }

    private fun budget(todaySec: Long, goalSec: Long, pace: PaceLevel): DailyBudgetStatus {
        return DailyBudgetStatus(
            todayTotalSeconds = todaySec,
            dailyGoalSeconds = goalSec,
            usageRatio = if (goalSec > 0) todaySec.toDouble() / goalSec.toDouble() else 0.0,
            remainingSeconds = (goalSec - todaySec).coerceAtLeast(0L),
            sevenDayAvgSeconds = goalSec,
            yesterdaySeconds = goalSec,
            paceLevel = pace
        )
    }

    @Test
    fun testEssentialApps_areProtectedEvenWhenDailyBudgetExceeded() {
        assertTrue(policy.isEssentialApp("com.android.dialer"))
        assertTrue(policy.isEssentialApp("com.google.android.apps.maps"))
        assertTrue(policy.isEssentialApp("jp.ne.paypay.android.app"))
        assertTrue(policy.isEssentialApp("com.android.settings"))
        assertFalse(policy.isEssentialApp("com.google.android.youtube"))
        assertFalse(policy.isEssentialApp("com.twitter.android"))

        val decision = policy.evaluate(
            budgetStatus = budget(15_000L, 10_000L, PaceLevel.EXCEEDED),
            packageName = "com.google.android.apps.maps",
            appName = "Google マップ",
            isGameCategory = false,
            appTodaySeconds = 3_600L,
            appSevenDayAvgSeconds = 600L,
            appLaunchCountToday = 5,
            appContinuousMs = 600_000L,
            screenContinuousMs = 1_800_000L,
            hourOfDay = 15,
            nowMs = 1_000_000_000L
        )
        assertEquals(SmartStopAction.NONE, decision.action)
    }

    @Test
    fun testExceededBudget_blocksHighUsageEntertainmentAppAfterGrace() {
        val decision = policy.evaluate(
            budgetStatus = budget(11_500L, 10_800L, PaceLevel.EXCEEDED),
            packageName = "com.google.android.youtube",
            appName = "YouTube",
            isGameCategory = false,
            appTodaySeconds = 2_400L, // 今日40分
            appSevenDayAvgSeconds = 1_500L,
            appLaunchCountToday = 8,
            appContinuousMs = 190_000L, // 3分10秒連続
            screenContinuousMs = 300_000L,
            hourOfDay = 20,
            nowMs = 1_000_000_000L
        )
        assertEquals(SmartStopAction.BLOCK_APP, decision.action)
        assertEquals(DecisionSource.LOCAL_POLICY, decision.source)
        assertTrue(decision.durationSeconds >= 300)
        assertTrue(decision.reason.isNotBlank())
    }

    @Test
    fun testExceededBudget_allowsBriefUtilityCheckUnderGracePeriod() {
        val decision = policy.evaluate(
            budgetStatus = budget(11_500L, 10_800L, PaceLevel.EXCEEDED),
            packageName = "com.twitter.android",
            appName = "X",
            isGameCategory = false,
            appTodaySeconds = 1_200L,
            appSevenDayAvgSeconds = 900L,
            appLaunchCountToday = 4,
            appContinuousMs = 45_000L, // 45秒（3分猶予未満）
            screenContinuousMs = 60_000L,
            hourOfDay = 18,
            nowMs = 1_000_000_000L
        )
        assertEquals(SmartStopAction.NONE, decision.action)
    }

    @Test
    fun testWarningBudget_blocksWhenAppExceeds150PercentOfSevenDayAverage() {
        val decision = policy.evaluate(
            budgetStatus = budget(9_500L, 10_000L, PaceLevel.WARNING),
            packageName = "com.twitter.android",
            appName = "X",
            isGameCategory = false,
            appTodaySeconds = 3_200L,
            appSevenDayAvgSeconds = 1_800L, // 1.77x 平均
            appLaunchCountToday = 10,
            appContinuousMs = 620_000L, // 10分超過
            screenContinuousMs = 700_000L,
            hourOfDay = 21,
            nowMs = 1_000_000_000L
        )
        assertEquals(SmartStopAction.BLOCK_APP, decision.action)
    }

    @Test
    fun testLateNightWithHighUsage_triggersScreenLock() {
        val decision = policy.evaluate(
            budgetStatus = budget(9_000L, 10_000L, PaceLevel.WARNING),
            packageName = "com.twitter.android",
            appName = "X",
            isGameCategory = false,
            appTodaySeconds = 900L,
            appSevenDayAvgSeconds = 1_000L,
            appLaunchCountToday = 3,
            appContinuousMs = 950_000L, // 15分50秒
            screenContinuousMs = 950_000L,
            hourOfDay = 23,
            nowMs = 1_000_000_000L
        )
        assertEquals(SmartStopAction.LOCK_SCREEN, decision.action)
    }

    @Test
    fun testCallOrAlarm_suppressesAllInterventions() {
        val callDecision = policy.evaluate(
            budgetStatus = budget(15_000L, 10_000L, PaceLevel.EXCEEDED),
            packageName = "com.twitter.android",
            appName = "X",
            isGameCategory = false,
            appTodaySeconds = 5_000L,
            appSevenDayAvgSeconds = 1_000L,
            appLaunchCountToday = 15,
            appContinuousMs = 600_000L,
            screenContinuousMs = 1_200_000L,
            hourOfDay = 23,
            nowMs = 1_000_000_000L,
            isInCall = true
        )
        assertEquals(SmartStopAction.NONE, callDecision.action)
    }
}
