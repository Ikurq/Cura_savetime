package jp.cura.savetime.manager

import android.content.Context
import android.content.SharedPreferences
import jp.cura.savetime.model.DecisionSource
import jp.cura.savetime.model.UnlockEvaluationResult
import java.util.TimeZone

/**
 * 1日回数制限＋理由審査＋高摩擦待機を強制する解除ゲートキーパー（スレッドセーフ）
 */
class UnlockGatekeeperManager(
    private val prefs: SharedPreferences? = null,
    val maxDailyUnlocks: Int = DEFAULT_MAX_DAILY_UNLOCKS,
    private val timeZone: TimeZone = TimeZone.getDefault()
) {
    companion object {
        const val PREFS_NAME = "cura_unlock_gatekeeper_prefs"
        private const val KEY_STRICT_LOCK = "key_strict_lock_enabled"
        private const val KEY_USED_UNLOCKS_TODAY = "key_used_unlocks_today"
        private const val KEY_LAST_RESET_LOGICAL_DAY = "key_last_reset_logical_day"
        private const val KEY_LAST_DENIED_AT_MS = "key_last_denied_at_ms"

        const val DEFAULT_MAX_DAILY_UNLOCKS = 2
        const val MIN_REASON_LENGTH_AI = 15
        const val MIN_REASON_LENGTH_LOCAL = 20
        const val LOCAL_REQUIRED_PHRASE = "今は必要なため解除する"
        const val LOCAL_WAIT_SECONDS = 20
        const val REJECTION_COOLDOWN_MS = 30_000L

        fun fromContext(context: Context): UnlockGatekeeperManager {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return UnlockGatekeeperManager(prefs).apply { loadFromPrefs() }
        }
    }

    private val lock = Any()
    private var strictLockBacking: Boolean = false
    private var usedUnlocksToday: Int = 0
    private var lastResetLogicalDayMs: Long = 0L
    private var lastDeniedAtMs: Long = 0L

    var isStrictLockEnabled: Boolean
        get() = synchronized(lock) { strictLockBacking }
        set(value) {
            synchronized(lock) {
                strictLockBacking = value
                prefs?.edit()?.putBoolean(KEY_STRICT_LOCK, value)?.apply()
            }
        }

    fun loadFromPrefs() = synchronized(lock) {
        val p = prefs ?: return
        strictLockBacking = p.getBoolean(KEY_STRICT_LOCK, false)
        usedUnlocksToday = p.getInt(KEY_USED_UNLOCKS_TODAY, 0)
        lastResetLogicalDayMs = p.getLong(KEY_LAST_RESET_LOGICAL_DAY, 0L)
        lastDeniedAtMs = p.getLong(KEY_LAST_DENIED_AT_MS, 0L)
    }

    private fun saveStateLocked() {
        prefs?.edit()
            ?.putInt(KEY_USED_UNLOCKS_TODAY, usedUnlocksToday)
            ?.putLong(KEY_LAST_RESET_LOGICAL_DAY, lastResetLogicalDayMs)
            ?.putLong(KEY_LAST_DENIED_AT_MS, lastDeniedAtMs)
            ?.apply()
    }

    private fun ensureLogicalDayCurrentLocked(nowMs: Long) {
        val currentLogicalDay = DailyGoalManager.getLogicalDayStartMs(nowMs, timeZone = timeZone)
        if (lastResetLogicalDayMs < currentLogicalDay) {
            lastResetLogicalDayMs = currentLogicalDay
            usedUnlocksToday = 0
            saveStateLocked()
        }
    }

    fun getRemainingUnlocks(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        if (strictLockBacking) return 0
        ensureLogicalDayCurrentLocked(nowMs)
        return (maxDailyUnlocks - usedUnlocksToday).coerceAtLeast(0)
    }

    fun isInRejectionCooldown(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val elapsed = nowMs - lastDeniedAtMs
        return lastDeniedAtMs > 0L && elapsed in 0 until REJECTION_COOLDOWN_MS
    }

    fun getRejectionCooldownRemainingSec(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        val elapsed = nowMs - lastDeniedAtMs
        if (lastDeniedAtMs <= 0L || elapsed !in 0 until REJECTION_COOLDOWN_MS) return 0
        val remMs = REJECTION_COOLDOWN_MS - elapsed
        return ((remMs + 999L) / 1000L).toInt().coerceAtLeast(1)
    }

    /**
     * 入力理由の最低品質チェック（短文・空白水増し・同文字連打を拒否）
     */
    fun validateReasonText(reason: String, minLength: Int): String? {
        val trimmed = reason.trim()
        if (trimmed.length < minLength) {
            return "理由を${minLength}文字以上で具体的に入力してください"
        }
        val compact = trimmed.filter { !it.isWhitespace() }
        if (compact.length < minLength) {
            return "空白を除き${minLength}文字以上で入力してください"
        }
        val uniqueChars = compact.toSet().size
        if (uniqueChars < 5) {
            return "同じ文字の繰り返しや単調な入力は認められません"
        }
        return null
    }

    /**
     * AI審査結果（Gemini API）を適用し、承認時は回数消費・却下時はクールダウンを付与
     */
    fun applyAiEvaluation(
        result: UnlockEvaluationResult,
        nowMs: Long = System.currentTimeMillis()
    ): UnlockEvaluationResult = synchronized(lock) {
        ensureLogicalDayCurrentLocked(nowMs)
        if (strictLockBacking || usedUnlocksToday >= maxDailyUnlocks) {
            return UnlockEvaluationResult(
                approved = false,
                graceMinutes = 0,
                message = "厳格モードまたは本日の解除上限に達しているため解除できません",
                source = result.source
            )
        }

        if (result.approved) {
            usedUnlocksToday += 1
            saveStateLocked()
            return result.copy(graceMinutes = result.graceMinutes.coerceIn(1, 10))
        } else {
            lastDeniedAtMs = nowMs
            saveStateLocked()
            return result
        }
    }

    /**
     * Gemini API 未設定またはオフライン時の高摩擦ローカル審査
     * （20文字以上の理由 + 確認フレーズ完全一致 + 20秒待機が必須）
     */
    fun evaluateLocalFallback(
        reason: String,
        phraseInput: String,
        waitedSeconds: Int,
        nowMs: Long = System.currentTimeMillis()
    ): UnlockEvaluationResult = synchronized(lock) {
        ensureLogicalDayCurrentLocked(nowMs)
        if (strictLockBacking) {
            return UnlockEvaluationResult(false, 0, "厳格ロック中のため解除できません", DecisionSource.LOCAL_GATEKEEPER)
        }
        if (usedUnlocksToday >= maxDailyUnlocks) {
            return UnlockEvaluationResult(false, 0, "本日の解除上限（${maxDailyUnlocks}回）に達しています", DecisionSource.LOCAL_GATEKEEPER)
        }
        val elapsed = nowMs - lastDeniedAtMs
        if (lastDeniedAtMs > 0L && elapsed in 0 until REJECTION_COOLDOWN_MS) {
            val rem = (((REJECTION_COOLDOWN_MS - elapsed) + 999L) / 1000L).toInt().coerceAtLeast(1)
            return UnlockEvaluationResult(false, 0, "再申請まであと${rem}秒お待ちください", DecisionSource.LOCAL_GATEKEEPER)
        }
        val reasonError = validateReasonText(reason, MIN_REASON_LENGTH_LOCAL)
        if (reasonError != null) {
            lastDeniedAtMs = nowMs
            saveStateLocked()
            return UnlockEvaluationResult(false, 0, reasonError, DecisionSource.LOCAL_GATEKEEPER)
        }
        if (waitedSeconds < LOCAL_WAIT_SECONDS) {
            val rem = LOCAL_WAIT_SECONDS - waitedSeconds
            return UnlockEvaluationResult(
                false,
                0,
                "衝動防止のためあと${rem}秒待ってから送信してください",
                DecisionSource.LOCAL_GATEKEEPER
            )
        }
        if (phraseInput.trim() != LOCAL_REQUIRED_PHRASE) {
            lastDeniedAtMs = nowMs
            saveStateLocked()
            return UnlockEvaluationResult(
                false,
                0,
                "確認フレーズ「${LOCAL_REQUIRED_PHRASE}」を正確に入力してください",
                DecisionSource.LOCAL_GATEKEEPER
            )
        }

        usedUnlocksToday += 1
        saveStateLocked()
        val remaining = (maxDailyUnlocks - usedUnlocksToday).coerceAtLeast(0)
        return UnlockEvaluationResult(
            approved = true,
            graceMinutes = 5,
            message = "確認完了。5分間の一時猶予を許可します（本日残り${remaining}回）",
            source = DecisionSource.LOCAL_GATEKEEPER
        )
    }
}
