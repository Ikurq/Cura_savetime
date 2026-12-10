package jp.cura.savetime.limiter

import jp.cura.savetime.model.DailyBudgetStatus
import jp.cura.savetime.model.DecisionSource
import jp.cura.savetime.model.PaceLevel
import jp.cura.savetime.model.SmartStopAction
import jp.cura.savetime.model.SmartStopDecision

/**
 * 毎日の使用量・7日平均・時間帯・現在アプリから段階的に介入を判定するローカル適応ポリシー
 */
class SmartStopPolicy(
    private val interventionCooldownMs: Long = DEFAULT_INTERVENTION_COOLDOWN_MS
) {
    companion object {
        const val DEFAULT_INTERVENTION_COOLDOWN_MS = 5 * 60_000L
        private const val EXCEEDED_GRACE_MS = 180_000L // 日次超過後でも必要確認のための3分猶予

        private val ESSENTIAL_EXACT_PACKAGES = setOf(
            "com.android.dialer",
            "com.google.android.dialer",
            "com.samsung.android.dialer",
            "com.android.contacts",
            "com.google.android.contacts",
            "com.android.settings",
            "com.android.deskclock",
            "com.google.android.deskclock",
            "com.google.android.apps.maps",
            "com.google.android.calendar",
            "com.android.camera",
            "com.android.camera2",
            "com.google.android.GoogleCamera",
            "com.android.calculator2",
            "com.google.android.calculator",
            "jp.ne.paypay.android.app",
            "jp.cura.savetime",
            "com.example.voicevox"
        )

        private val ESSENTIAL_KEYWORDS = listOf(
            "dialer", "telecom", "incallui", "contacts",
            "settings", "deskclock", "calendar", "camera",
            "calculator", "launcher", "inputmethod", "keyboard",
            "systemui", "wallet", "paypay", "suica", "pasmo",
            "maps", "transit", "navigation"
        )
    }

    /**
     * 生活必需・システム実用アプリかどうかを判定（自動制限による誤ブロック防止）
     */
    fun isEssentialApp(packageName: String): Boolean {
        if (packageName.isBlank()) return true
        if (ESSENTIAL_EXACT_PACKAGES.contains(packageName)) return true
        if (packageName.startsWith("jp.cura.")) return true
        val lower = packageName.lowercase()
        return ESSENTIAL_KEYWORDS.any { lower.contains(it) }
    }

    fun evaluate(
        budgetStatus: DailyBudgetStatus,
        packageName: String,
        appName: String,
        isGameCategory: Boolean,
        appTodaySeconds: Long,
        appSevenDayAvgSeconds: Long,
        appLaunchCountToday: Int,
        appContinuousMs: Long,
        screenContinuousMs: Long,
        hourOfDay: Int,
        nowMs: Long,
        isInCall: Boolean = false,
        isAlarmActive: Boolean = false,
        lastInterventionAtMs: Long = 0L
    ): SmartStopDecision {
        if (isInCall || isAlarmActive || isEssentialApp(packageName)) {
            return SmartStopDecision(SmartStopAction.NONE)
        }
        if (lastInterventionAtMs > 0L && (nowMs - lastInterventionAtMs) < interventionCooldownMs) {
            return SmartStopDecision(SmartStopAction.NONE)
        }

        val pct = (budgetStatus.usageRatio * 100.0).toInt()
        val isLateNight = hourOfDay >= 23 || hourOfDay < 5

        // 深夜帯かつ日次予算85%以上の連続使用は優先して画面休憩ロック
        if (isLateNight && budgetStatus.usageRatio >= 0.85 && appContinuousMs >= 15 * 60_000L) {
            return SmartStopDecision(
                action = SmartStopAction.LOCK_SCREEN,
                durationSeconds = 180,
                reason = "深夜帯かつ本日の使用量が目標の${pct}%に達しています（連続15分経過）",
                curaMessage = "マスター、今日はもう目標の${pct}%使っていますよっ！深夜の連続操作はここまでにして目を休めましょう。",
                source = DecisionSource.LOCAL_POLICY
            )
        }

        return when (budgetStatus.paceLevel) {
            PaceLevel.EXCEEDED -> {
                val isHeavyApp = appTodaySeconds >= 600L ||
                    isGameCategory ||
                    (appSevenDayAvgSeconds > 0L && appTodaySeconds >= appSevenDayAvgSeconds)

                if (isHeavyApp && appContinuousMs >= EXCEEDED_GRACE_MS) {
                    SmartStopDecision(
                        action = SmartStopAction.BLOCK_APP,
                        durationSeconds = 600,
                        reason = "本日の合計使用時間が目標を超過（${pct}%）しており、${appName}の使用を停止します",
                        curaMessage = "本日の使用目標を超過中です（${pct}%）。${appName}はここで10分間お休みしましょうっ！",
                        source = DecisionSource.LOCAL_POLICY
                    )
                } else if (screenContinuousMs >= 15 * 60_000L) {
                    SmartStopDecision(
                        action = SmartStopAction.LOCK_SCREEN,
                        durationSeconds = 180,
                        reason = "日次目標超過中（${pct}%）での連続15分操作のため休憩ロックを発動します",
                        curaMessage = "今日の目標をすでに超えていますっ。いったんスマホを置いて3分間休憩しましょう！",
                        source = DecisionSource.LOCAL_POLICY
                    )
                } else {
                    SmartStopDecision(SmartStopAction.NONE)
                }
            }

            PaceLevel.WARNING -> {
                val overAppAverage = appSevenDayAvgSeconds >= 600L &&
                    appTodaySeconds >= (appSevenDayAvgSeconds * 3L) / 2L
                if (overAppAverage && appContinuousMs >= 10 * 60_000L) {
                    SmartStopDecision(
                        action = SmartStopAction.BLOCK_APP,
                        durationSeconds = 300,
                        reason = "本日の総使用量が${pct}%に迫り、${appName}が7日平均の1.5倍を超えているため5分間制限します",
                        curaMessage = "${appName}が今週平均の1.5倍ペースですよっ！ここで5分だけストップしましょう。",
                        source = DecisionSource.LOCAL_POLICY
                    )
                } else if (screenContinuousMs >= 20 * 60_000L) {
                    SmartStopDecision(
                        action = SmartStopAction.LOCK_SCREEN,
                        durationSeconds = 120,
                        reason = "日次使用量が目標の${pct}%（警戒ゾーン）で連続20分に達したため2分間休止します",
                        curaMessage = "今日の予算が残りわずかです（${pct}%消化）！2分間だけ画面から目を離しましょうっ。",
                        source = DecisionSource.LOCAL_POLICY
                    )
                } else {
                    SmartStopDecision(SmartStopAction.NONE)
                }
            }

            PaceLevel.CAUTION -> {
                if (appLaunchCountToday >= 12 && appContinuousMs >= 10 * 60_000L) {
                    SmartStopDecision(
                        action = SmartStopAction.WARN,
                        durationSeconds = 0,
                        reason = "本日${appName}を${appLaunchCountToday}回起動し、日次目標の${pct}%を消化しています",
                        curaMessage = "マスター、今日${appName}を開くのが${appLaunchCountToday}回目ですよ！予算は${pct}%消化中ですっ。",
                        source = DecisionSource.LOCAL_POLICY
                    )
                } else {
                    SmartStopDecision(SmartStopAction.NONE)
                }
            }

            PaceLevel.NORMAL -> SmartStopDecision(SmartStopAction.NONE)
        }
    }
}
