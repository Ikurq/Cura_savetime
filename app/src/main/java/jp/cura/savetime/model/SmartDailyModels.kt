package jp.cura.savetime.model

import kotlinx.serialization.Serializable

/**
 * アプリごとの1日累計利用状況
 */
@Serializable
data class AppDailyUsage(
    val packageName: String,
    val appName: String,
    val totalSeconds: Long,
    val launchCount: Int = 1
)

/**
 * 論理日（朝4:00〜翌朝4:00）単位のスマホ利用サマリー
 */
@Serializable
data class DailyUsageSummary(
    val logicalDayStartMs: Long,
    val dateLabel: String,
    val totalSeconds: Long,
    val nightSeconds: Long = 0L,
    val peakHour: Int = -1,
    val appUsages: List<AppDailyUsage> = emptyList()
)

/**
 * 本日の日次使用ペース判定レベル
 */
enum class PaceLevel {
    NORMAL,   // 70%未満
    CAUTION,  // 70%〜89%
    WARNING,  // 90%〜99%
    EXCEEDED  // 100%以上
}

/**
 * 本日の日次予算・過去平均比較ステータス
 */
data class DailyBudgetStatus(
    val todayTotalSeconds: Long,
    val dailyGoalSeconds: Long,
    val usageRatio: Double,
    val remainingSeconds: Long,
    val sevenDayAvgSeconds: Long,
    val yesterdaySeconds: Long,
    val paceLevel: PaceLevel
)

/**
 * スマート停止エンジンの介入アクション種別
 */
enum class SmartStopAction {
    NONE,
    WARN,
    BLOCK_APP,
    LOCK_SCREEN
}

/**
 * 判断ソース種別
 */
enum class DecisionSource {
    LOCAL_POLICY,
    GEMINI_AI,
    LOCAL_GATEKEEPER
}

/**
 * スマート停止エンジンの判断結果
 */
data class SmartStopDecision(
    val action: SmartStopAction,
    val durationSeconds: Int = 0,
    val reason: String = "",
    val curaMessage: String = "",
    val source: DecisionSource = DecisionSource.LOCAL_POLICY
)

/**
 * ブロック解除申請の審査結果
 */
data class UnlockEvaluationResult(
    val approved: Boolean,
    val graceMinutes: Int = 0,
    val message: String,
    val source: DecisionSource
)

/**
 * AIによるアプリ個別上限の推奨提案
 */
@Serializable
data class SuggestedAppCap(
    val packageName: String = "",
    val appName: String,
    val recommendedDailyMinutes: Long,
    val recommendedSessionMinutes: Long = 10L,
    val reason: String = ""
)

/**
 * AIによる日次使用目標とアプリ上限の最適化プラン
 */
@Serializable
data class DailyCalibrationPlan(
    val recommendedDailyGoalMinutes: Long,
    val summaryComment: String,
    val suggestedAppCaps: List<SuggestedAppCap> = emptyList()
)
