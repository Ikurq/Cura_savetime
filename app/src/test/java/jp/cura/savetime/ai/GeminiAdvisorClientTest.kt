package jp.cura.savetime.ai

import jp.cura.savetime.model.AppDailyUsage
import jp.cura.savetime.model.DailyBudgetStatus
import jp.cura.savetime.model.DailyUsageSummary
import jp.cura.savetime.model.DecisionSource
import jp.cura.savetime.model.PaceLevel
import jp.cura.savetime.model.SmartStopAction
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiAdvisorClientTest {

    private class FakeTransport(
        private val responseCode: Int,
        private val responseBody: String
    ) : GeminiHttpTransport {
        var lastUrl: String = ""
        var lastBody: String = ""
        override suspend fun postJson(url: String, bodyJson: String, headers: Map<String, String>): HttpResult {
            lastUrl = url
            lastBody = bodyJson
            return HttpResult(responseCode, responseBody)
        }
    }

    private fun wrapGeminiText(innerText: String): String {
        val escaped = innerText.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        return """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      { "text": "$escaped" }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()
    }

    @Test
    fun testEvaluateStopDecision_parsesMarkdownFencedJsonAndClampsDuration() = runBlocking {
        val aiPayload = """
            ```json
            {
              "action": "BLOCK_APP",
              "durationSeconds": 99999,
              "reason": "本日は目標を超過しておりYouTubeが平均の2倍です",
              "curaMessage": "マスター、今日はYouTubeを見すぎですよっ！"
            }
            ```
        """.trimIndent()
        val transport = FakeTransport(200, wrapGeminiText(aiPayload))
        val client = GeminiAdvisorClient(
            apiKeyProvider = { "test-api-key" },
            modelProvider = { "gemini-2.5-flash" },
            transport = transport
        )

        val ctx = StopEvaluationContext(
            currentHour = 21,
            budgetStatus = DailyBudgetStatus(12000L, 10800L, 1.11, 0L, 9000L, 10000L, PaceLevel.EXCEEDED),
            currentPackageName = "com.google.android.youtube",
            currentAppName = "YouTube",
            currentAppTodaySeconds = 4000L,
            currentAppSevenDayAvgSeconds = 2000L,
            currentAppContinuousSeconds = 300L,
            screenContinuousSeconds = 900L,
            recentDays = listOf(DailyUsageSummary(1000L, "2026-12-09", 10000L)),
            todayTopApps = listOf(AppDailyUsage("com.google.android.youtube", "YouTube", 4000L, 6))
        )

        val decision = client.evaluateStopDecision(ctx)
        assertNotNull(decision)
        assertEquals(SmartStopAction.BLOCK_APP, decision?.action)
        assertEquals(1800, decision?.durationSeconds) // 安全上限30分(1800秒)にクランプ
        assertEquals(DecisionSource.GEMINI_AI, decision?.source)
        assertTrue(transport.lastUrl.contains("gemini-2.5-flash:generateContent"))
        assertTrue(transport.lastBody.contains("YouTube"))
    }

    @Test
    fun testEvaluateUnlockRequest_handlesApprovedAndRejected() = runBlocking {
        val rejectTransport = FakeTransport(
            200,
            wrapGeminiText("""{"approved": false, "graceMinutes": 0, "message": "暇つぶしでの解除は許可できません。"}""")
        )
        val client = GeminiAdvisorClient(
            apiKeyProvider = { "test-key" },
            transport = rejectTransport
        )
        val res = client.evaluateUnlockRequest(
            UnlockEvaluationContext(
                appName = "X",
                userReason = "なんとなくタイムラインの続きを見たいだけです",
                todayTotalMinutes = 200L,
                dailyGoalMinutes = 180L,
                appTodayMinutes = 60L,
                blockReason = "日次上限超過"
            )
        )
        assertNotNull(res)
        assertFalse(res!!.approved)
        assertEquals(DecisionSource.GEMINI_AI, res.source)
    }

    @Test
    fun testCalibrateDailyPlan_returnsStructuredPlan() = runBlocking {
        val planJson = """
            {
              "recommendedDailyGoalMinutes": 150,
              "summaryComment": "直近7日のYouTube比率が高いため150分目標を提案します。",
              "suggestedAppCaps": [
                {
                  "packageName": "com.google.android.youtube",
                  "appName": "YouTube",
                  "recommendedDailyMinutes": 45,
                  "recommendedSessionMinutes": 10,
                  "reason": "週平均が60分超のため"
                }
              ]
            }
        """.trimIndent()
        val client = GeminiAdvisorClient(
            apiKeyProvider = { "test-key" },
            transport = FakeTransport(200, wrapGeminiText(planJson))
        )
        val plan = client.calibrateDailyPlan(
            history = listOf(DailyUsageSummary(1000L, "2026-12-09", 11000L)),
            currentGoalMinutes = 180L,
            todaySummary = null
        )
        assertNotNull(plan)
        assertEquals(150L, plan?.recommendedDailyGoalMinutes)
        assertEquals(1, plan?.suggestedAppCaps?.size)
        assertEquals("YouTube", plan?.suggestedAppCaps?.first()?.appName)
    }

    @Test
    fun testMissingApiKey_returnsNullGracefully() = runBlocking {
        val client = GeminiAdvisorClient(
            apiKeyProvider = { "" },
            transport = FakeTransport(200, "{}")
        )
        assertNull(
            client.calibrateDailyPlan(emptyList(), 180L, null)
        )
    }

    @Test
    fun testEvaluateUnlockRequest_extractsJsonWhenSurroundedByProse() = runBlocking {
        val proseWrapped = """
            審査結果は以下の通りです：
            ```json
            {"approved": true, "graceMinutes": 3, "message": "業務連絡のため3分間のみ許可します"}
            ```
            以上です。
        """.trimIndent()
        val client = GeminiAdvisorClient(
            apiKeyProvider = { "test-key" },
            transport = FakeTransport(200, wrapGeminiText(proseWrapped))
        )
        val res = client.evaluateUnlockRequest(
            UnlockEvaluationContext("LINE", "客先への緊急連絡", 120L, 180L, 15L, "日次超過")
        )
        assertNotNull(res)
        assertTrue(res!!.approved)
        assertEquals(3, res.graceMinutes)
    }
}
