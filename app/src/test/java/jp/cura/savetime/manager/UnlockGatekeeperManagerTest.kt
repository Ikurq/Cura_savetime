package jp.cura.savetime.manager

import jp.cura.savetime.model.DecisionSource
import jp.cura.savetime.model.UnlockEvaluationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class UnlockGatekeeperManagerTest {

    private lateinit var gatekeeper: UnlockGatekeeperManager
    private val tz = TimeZone.getTimeZone("Asia/Tokyo")

    private fun ts(year: Int, month: Int, day: Int, hour: Int, min: Int): Long {
        return Calendar.getInstance(tz).apply {
            set(year, month - 1, day, hour, min, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    @Before
    fun setUp() {
        gatekeeper = UnlockGatekeeperManager(prefs = null, maxDailyUnlocks = 2, timeZone = tz)
    }

    @Test
    fun testReasonValidation_rejectsShortAndRepetitiveText() {
        assertNotNull(gatekeeper.validateReasonText("", 15))
        assertNotNull(gatekeeper.validateReasonText("ちょっと見たい", 15))
        assertNotNull(gatekeeper.validateReasonText("ああああああああああああああああ", 15))
        assertNull(gatekeeper.validateReasonText("電車の乗り換え時刻を確認してすぐ閉じます", 15))
    }

    @Test
    fun testLocalFallback_requiresReasonPhraseAndWaitTime() {
        val now = ts(2026, 12, 10, 14, 0)
        val validReason = "客先への到着時刻を連絡するためマップとメッセージを開きたいです"

        // 待機秒数不足（5秒は絶対にNG！）
        val tooFast = gatekeeper.evaluateLocalFallback(
            reason = validReason,
            phraseInput = UnlockGatekeeperManager.LOCAL_REQUIRED_PHRASE,
            waitedSeconds = 5,
            nowMs = now
        )
        assertFalse(tooFast.approved)

        // フレーズ不一致
        val badPhrase = gatekeeper.evaluateLocalFallback(
            reason = validReason,
            phraseInput = "スキップ",
            waitedSeconds = 25,
            nowMs = now + 35_000L
        )
        assertFalse(badPhrase.approved)

        // 全条件達成
        val ok = gatekeeper.evaluateLocalFallback(
            reason = validReason,
            phraseInput = UnlockGatekeeperManager.LOCAL_REQUIRED_PHRASE,
            waitedSeconds = 20,
            nowMs = now + 70_000L
        )
        assertTrue(ok.approved)
        assertEquals(1, gatekeeper.getRemainingUnlocks(now + 70_000L))
    }

    @Test
    fun testDailyQuota_resetsAt4AmLogicalDay() {
        val day1Afternoon = ts(2026, 12, 10, 15, 0)
        val day2Before4Am = ts(2026, 12, 11, 3, 30)
        val day2After4Am = ts(2026, 12, 11, 4, 5)

        gatekeeper.applyAiEvaluation(
            UnlockEvaluationResult(true, 5, "承認", DecisionSource.GEMINI_AI),
            nowMs = day1Afternoon
        )
        gatekeeper.applyAiEvaluation(
            UnlockEvaluationResult(true, 5, "承認", DecisionSource.GEMINI_AI),
            nowMs = day1Afternoon + 60_000L
        )

        assertEquals(0, gatekeeper.getRemainingUnlocks(day1Afternoon + 120_000L))
        assertEquals(0, gatekeeper.getRemainingUnlocks(day2Before4Am))
        assertEquals(2, gatekeeper.getRemainingUnlocks(day2After4Am))
    }

    @Test
    fun testRejection_triggersCooldownWithoutConsumingQuota() {
        val now = ts(2026, 12, 10, 18, 0)
        val rejected = gatekeeper.applyAiEvaluation(
            UnlockEvaluationResult(false, 0, "衝動的な理由は不可", DecisionSource.GEMINI_AI),
            nowMs = now
        )
        assertFalse(rejected.approved)
        assertEquals(2, gatekeeper.getRemainingUnlocks(now))
        assertTrue(gatekeeper.isInRejectionCooldown(now + 10_000L))
        assertFalse(gatekeeper.isInRejectionCooldown(now + 35_000L))
        assertFalse(gatekeeper.isInRejectionCooldown(now - 5_000L))
    }
}
