package jp.cura.savetime.ai

import android.content.Context
import jp.cura.savetime.model.AppDailyUsage
import jp.cura.savetime.model.DailyBudgetStatus
import jp.cura.savetime.model.DailyCalibrationPlan
import jp.cura.savetime.model.DailyUsageSummary
import jp.cura.savetime.model.DecisionSource
import jp.cura.savetime.model.SmartStopAction
import jp.cura.savetime.model.SmartStopDecision
import jp.cura.savetime.model.UnlockEvaluationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URL

data class HttpResult(
    val statusCode: Int,
    val body: String
)

interface GeminiHttpTransport {
    suspend fun postJson(url: String, bodyJson: String, headers: Map<String, String>): HttpResult
}

class UrlConnectionHttpTransport : GeminiHttpTransport {
    override suspend fun postJson(
        url: String,
        bodyJson: String,
        headers: Map<String, String>
    ): HttpResult = withContext(Dispatchers.IO) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 20_000
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            conn.outputStream.use { os ->
                os.write(bodyJson.toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            HttpResult(code, body)
        } finally {
            conn.disconnect()
        }
    }
}

data class StopEvaluationContext(
    val currentHour: Int,
    val budgetStatus: DailyBudgetStatus,
    val currentPackageName: String,
    val currentAppName: String,
    val currentAppTodaySeconds: Long,
    val currentAppSevenDayAvgSeconds: Long,
    val currentAppContinuousSeconds: Long,
    val screenContinuousSeconds: Long,
    val recentDays: List<DailyUsageSummary>,
    val todayTopApps: List<AppDailyUsage>
)

data class UnlockEvaluationContext(
    val appName: String,
    val userReason: String,
    val todayTotalMinutes: Long,
    val dailyGoalMinutes: Long,
    val appTodayMinutes: Long,
    val blockReason: String
)

@Serializable
private data class GeminiGenerateRequest(
    val contents: List<GeminiContent>,
    val generationConfig: GeminiGenerationConfig
)

@Serializable
private data class GeminiContent(
    val parts: List<GeminiPart>
)

@Serializable
private data class GeminiPart(
    val text: String
)

@Serializable
private data class GeminiGenerationConfig(
    val temperature: Double = 0.2,
    val responseMimeType: String = "application/json"
)

@Serializable
private data class RawStopDecisionDto(
    val action: String = "NONE",
    val durationSeconds: Int = 0,
    val reason: String = "",
    val curaMessage: String = ""
)

@Serializable
private data class RawUnlockDecisionDto(
    val approved: Boolean = false,
    val graceMinutes: Int = 0,
    val message: String = ""
)

/**
 * Gemini API (REST generateContent) を用いて毎日の使用量評価・解除審査・日次最適化を行うクライアント
 */
class GeminiAdvisorClient(
    private val apiKeyProvider: () -> String,
    private val modelProvider: () -> String = { DEFAULT_MODEL },
    private val transport: GeminiHttpTransport = UrlConnectionHttpTransport()
) {
    companion object {
        const val PREFS_NAME = "cura_gemini_prefs"
        private const val KEY_API_KEY = "key_gemini_api_key"
        private const val KEY_MODEL = "key_gemini_model"
        const val DEFAULT_MODEL = "gemini-2.5-flash"
        val AVAILABLE_MODELS = listOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash")

        private val json = Json { ignoreUnknownKeys = true }

        fun fromContext(context: Context): GeminiAdvisorClient {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return GeminiAdvisorClient(
                apiKeyProvider = { prefs.getString(KEY_API_KEY, "") ?: "" },
                modelProvider = { prefs.getString(KEY_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL }
            )
        }

        fun saveConfig(context: Context, apiKey: String, model: String) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_API_KEY, apiKey.trim())
                .putString(KEY_MODEL, model.trim().ifBlank { DEFAULT_MODEL })
                .apply()
        }

        fun loadApiKey(context: Context): String {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_API_KEY, "") ?: ""
        }

        fun loadModel(context: Context): String {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL
        }
    }

    fun isConfigured(): Boolean = apiKeyProvider().isNotBlank()

    suspend fun evaluateStopDecision(ctx: StopEvaluationContext): SmartStopDecision? {
        val recentSummary = ctx.recentDays.take(7).joinToString(", ") {
            "${it.dateLabel}:${it.totalSeconds / 60}m"
        }
        val topAppsSummary = ctx.todayTopApps.take(5).joinToString(", ") {
            "${it.appName}:${it.totalSeconds / 60}m(${it.launchCount}回)"
        }

        val prompt = """
            あなたはスマホ使いすぎ防止アプリ「Cura」の自律制御AIです。
            ユーザーの毎日の使用量と現在の利用文脈を見て、「いい感じに止めるべきか」を厳格かつ親切に判断してください。
            地図・電話・設定・カレンダー等の実務利用や、今日まだ使用量が少なく短時間確認だけなら無理に止めず NONE を選んでください。
            一方、日次目標を超過・接近中、深夜、または特定アプリを平均以上に長時間見続けている場合は BLOCK_APP または LOCK_SCREEN で適切に止めてください。

            【現在コンテキスト】
            - 現在時刻(時): ${ctx.currentHour}時
            - 本日のスマホ合計: ${ctx.budgetStatus.todayTotalSeconds / 60}分 / 日次目標: ${ctx.budgetStatus.dailyGoalSeconds / 60}分 (${(ctx.budgetStatus.usageRatio * 100).toInt()}%)
            - 過去7日平均: ${ctx.budgetStatus.sevenDayAvgSeconds / 60}分 / 昨日: ${ctx.budgetStatus.yesterdaySeconds / 60}分
            - 直近7日の日別推移: [$recentSummary]
            - 本日の上位アプリ: [$topAppsSummary]
            - 現在のアプリ: ${ctx.currentAppName} (${ctx.currentPackageName})
            - このアプリの本日累計: ${ctx.currentAppTodaySeconds / 60}分 (7日平均: ${ctx.currentAppSevenDayAvgSeconds / 60}分)
            - このアプリの今回連続時間: ${ctx.currentAppContinuousSeconds / 60}分 / 画面連続時間: ${ctx.screenContinuousSeconds / 60}分

            【出力JSONスキーマ（JSONのみ出力）】
            {
              "action": "NONE" | "WARN" | "BLOCK_APP" | "LOCK_SCREEN",
              "durationSeconds": 60〜1800の整数（NONEやWARN時は0）,
              "reason": "使用量データを引用した簡潔な判断理由（日本語60文字以内）",
              "curaMessage": "ユーザーへの寄り添いつつもはっきり止める一言（日本語70文字以内）"
            }
        """.trimIndent()

        val text = callGemini(prompt) ?: return null
        return try {
            val dto = json.decodeFromString<RawStopDecisionDto>(extractJsonObject(text))
            val action = when (dto.action.uppercase()) {
                "WARN" -> SmartStopAction.WARN
                "BLOCK_APP" -> SmartStopAction.BLOCK_APP
                "LOCK_SCREEN" -> SmartStopAction.LOCK_SCREEN
                else -> SmartStopAction.NONE
            }
            val clampedSec = if (action == SmartStopAction.BLOCK_APP || action == SmartStopAction.LOCK_SCREEN) {
                dto.durationSeconds.coerceIn(60, 1800)
            } else {
                0
            }
            SmartStopDecision(
                action = action,
                durationSeconds = clampedSec,
                reason = dto.reason.trim(),
                curaMessage = dto.curaMessage.trim(),
                source = DecisionSource.GEMINI_AI
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun evaluateUnlockRequest(ctx: UnlockEvaluationContext): UnlockEvaluationResult? {
        val prompt = """
            あなたはスマホ使いすぎ防止アプリ「Cura」の厳格な解除審査官です。
            ユーザーはブロック中の解除を申請しています。安易な衝動解除は必ず却下し、本当に緊急または実務・生活上必要な場合のみ短い猶予（1〜5分）を許可してください。

            【申請内容】
            - ブロック対象: ${ctx.appName}
            - ブロック理由: ${ctx.blockReason}
            - 本日のスマホ使用量: ${ctx.todayTotalMinutes}分 / 目標 ${ctx.dailyGoalMinutes}分
            - 当該アプリの本日の使用量: ${ctx.appTodayMinutes}分
            - ユーザーが入力した理由: 「${ctx.userReason}」

            【審査基準】
            - 承認(approved=true): 仕事の連絡・業務確認・乗り換え検索・家族への緊急連絡・決済・病院/予約確認など明確で実務的な目的。
            - 却下(approved=false): 「暇」「なんとなく」「あと少し」「続きが見たい」「休憩したくない」等の娯楽・衝動・曖昧な理由。

            【出力JSONスキーマ（JSONのみ出力）】
            {
              "approved": true または false,
              "graceMinutes": 承認時は1〜5の整数、却下時は0,
              "message": "審査結果の簡潔な説明（日本語60文字以内）"
            }
        """.trimIndent()

        val text = callGemini(prompt) ?: return null
        return try {
            val dto = json.decodeFromString<RawUnlockDecisionDto>(extractJsonObject(text))
            UnlockEvaluationResult(
                approved = dto.approved,
                graceMinutes = if (dto.approved) dto.graceMinutes.coerceIn(1, 5) else 0,
                message = dto.message.trim().ifBlank {
                    if (dto.approved) "実務・緊急用途として一時解除を許可しました" else "現在の使用量から解除を却下しました"
                },
                source = DecisionSource.GEMINI_AI
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun calibrateDailyPlan(
        history: List<DailyUsageSummary>,
        currentGoalMinutes: Long,
        todaySummary: DailyUsageSummary?
    ): DailyCalibrationPlan? {
        val historyText = history.take(7).joinToString("\n") { day ->
            val top = day.appUsages.take(4).joinToString(", ") { "${it.appName}:${it.totalSeconds / 60}m" }
            "- ${day.dateLabel}: 計${day.totalSeconds / 60}分 (深夜${day.nightSeconds / 60}分) [$top]"
        }.ifBlank { "過去履歴なし" }

        val todayTop = todaySummary?.appUsages?.take(5)?.joinToString(", ") {
            "${it.appName}(${it.packageName}):${it.totalSeconds / 60}m"
        } ?: "なし"

        val prompt = """
            ユーザーの直近7日間のスマホ利用実績を分析し、無理なく実行できる「今日の目標総使用時間（分）」と「特に制限すべきアプリ（最大3件）」を提案してください。

            【現在の目標】 ${currentGoalMinutes}分/日
            【過去7日間の実績】
            $historyText
            【本日の上位アプリ】 $todayTop

            【出力JSONスキーマ（JSONのみ出力）】
            {
              "recommendedDailyGoalMinutes": 60〜480の整数,
              "summaryComment": "傾向とアドバイスの要約（日本語80文字以内）",
              "suggestedAppCaps": [
                {
                  "packageName": "判明していればパッケージ名、不明なら空文字",
                  "appName": "アプリ名",
                  "recommendedDailyMinutes": 15〜180の整数,
                  "recommendedSessionMinutes": 5〜30の整数,
                  "reason": "提案理由（40文字以内）"
                }
              ]
            }
        """.trimIndent()

        val text = callGemini(prompt) ?: return null
        return try {
            val parsed = json.decodeFromString<DailyCalibrationPlan>(extractJsonObject(text))
            parsed.copy(
                recommendedDailyGoalMinutes = parsed.recommendedDailyGoalMinutes.coerceIn(30L, 720L),
                suggestedAppCaps = parsed.suggestedAppCaps.take(3).map {
                    it.copy(
                        recommendedDailyMinutes = it.recommendedDailyMinutes.coerceIn(5L, 360L),
                        recommendedSessionMinutes = it.recommendedSessionMinutes.coerceIn(1L, 60L)
                    )
                }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun testConnection(): Pair<Boolean, String> {
        if (!isConfigured()) {
            return false to "APIキーが未入力です"
        }
        val text = callGemini("""{"ping":"ok"} に対して {"status":"ok"} のみJSONで返してください。""")
        return if (text != null) {
            true to "接続成功 (${modelProvider()})"
        } else {
            false to "接続失敗: APIキー・モデル名・通信状態を確認してください"
        }
    }

    private suspend fun callGemini(promptText: String): String? {
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isBlank()) return null
        val model = modelProvider().trim().ifBlank { DEFAULT_MODEL }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

        val requestPayload = GeminiGenerateRequest(
            contents = listOf(GeminiContent(parts = listOf(GeminiPart(text = promptText)))),
            generationConfig = GeminiGenerationConfig(
                temperature = 0.2,
                responseMimeType = "application/json"
            )
        )

        return try {
            val bodyJson = json.encodeToString(requestPayload)
            val result = transport.postJson(
                url = url,
                bodyJson = bodyJson,
                headers = mapOf("x-goog-api-key" to apiKey)
            )
            if (result.statusCode !in 200..299) return null
            extractCandidateText(result.body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun extractCandidateText(responseBody: String): String? {
        val root: JsonObject = json.parseToJsonElement(responseBody).jsonObject
        val candidates = root["candidates"]?.jsonArray ?: return null
        val first = candidates.firstOrNull()?.jsonObject ?: return null
        val content = first["content"]?.jsonObject ?: return null
        val parts = content["parts"]?.jsonArray ?: return null
        return parts.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content
    }

    private fun extractJsonObject(raw: String): String {
        val trimmed = raw.trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return trimmed.substring(start, end + 1)
        }
        return trimmed
    }
}
