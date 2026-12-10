package jp.cura.savetime.manager

import android.content.Context
import android.content.SharedPreferences
import jp.cura.savetime.model.AppLimitConfig
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * アプリごとの利用上限時間とブロック発動の判定・永続化を管理するマネージャー（スレッドセーフ）
 */
class AppLimitManager(
    private val prefs: SharedPreferences? = null,
    var cooldownMinutes: Long = DEFAULT_COOLDOWN_MINUTES
) {
    companion object {
        const val PREFS_NAME = "cura_app_limits_prefs"
        const val KEY_APP_LIMITS_JSON = "key_app_limits_json"
        const val KEY_BLOCKED_UNTIL_JSON = "key_blocked_until_json"
        const val DEFAULT_COOLDOWN_MINUTES = 5L // ロック発動後の再発動防止クールダウン（5分間）

        private val json = Json { ignoreUnknownKeys = true }

        fun fromContext(context: Context): AppLimitManager {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val manager = AppLimitManager(prefs)
            manager.loadFromPrefs()
            return manager
        }
    }

    private val lock = Any()
    private val limitsMap = mutableMapOf<String, AppLimitConfig>()
    private val lastTriggerMsMap = mutableMapOf<String, Long>()
    private val lastEmergencyUnlockMsMap = mutableMapOf<String, Long>()
    private val customUnlockGraceUntilMsMap = mutableMapOf<String, Long>()
    private val blockedUntilMsMap = mutableMapOf<String, Long>()

    fun loadFromPrefs() = synchronized(lock) {
        if (prefs == null) return
        val rawJson = prefs.getString(KEY_APP_LIMITS_JSON, null)
        if (rawJson != null) {
            try {
                val list = json.decodeFromString<List<AppLimitConfig>>(rawJson)
                limitsMap.clear()
                list.forEach { config ->
                    limitsMap[config.packageName] = config
                }
            } catch (_: Exception) {}
        }

        val rawBlockedJson = prefs.getString(KEY_BLOCKED_UNTIL_JSON, null)
        if (rawBlockedJson != null) {
            try {
                val blockedMap = json.decodeFromString<Map<String, Long>>(rawBlockedJson)
                blockedUntilMsMap.clear()
                blockedUntilMsMap.putAll(blockedMap)
            } catch (_: Exception) {}
        }
    }

    private fun saveToPrefsLocked() {
        if (prefs == null) return
        val list = limitsMap.values.toList()
        try {
            val serialized = json.encodeToString(list)
            prefs.edit().putString(KEY_APP_LIMITS_JSON, serialized).apply()
        } catch (_: Exception) {}
    }

    private fun saveBlockedUntilToPrefsLocked() {
        if (prefs == null) return
        try {
            val serialized = json.encodeToString(blockedUntilMsMap)
            prefs.edit().putString(KEY_BLOCKED_UNTIL_JSON, serialized).apply()
        } catch (_: Exception) {}
    }

    fun hasAnyActiveBlock(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        return blockedUntilMsMap.values.any { nowMs < it }
    }

    fun isAppBlocked(packageName: String, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val until = blockedUntilMsMap[packageName] ?: return false
        return nowMs < until
    }

    fun getBlockRemainingSeconds(packageName: String, nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        val until = blockedUntilMsMap[packageName] ?: return 0
        val remainingMs = until - nowMs
        return if (remainingMs > 0) ((remainingMs + 999L) / 1000L).toInt() else 0
    }

    fun startAppBlock(packageName: String, durationSeconds: Int, nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        val untilMs = nowMs + durationSeconds * 1000L
        blockedUntilMsMap[packageName] = untilMs
        lastTriggerMsMap[packageName] = nowMs
        saveBlockedUntilToPrefsLocked()
    }

    fun clearAppBlock(packageName: String) = synchronized(lock) {
        blockedUntilMsMap.remove(packageName)
        saveBlockedUntilToPrefsLocked()
    }

    fun getLimit(packageName: String): AppLimitConfig? = synchronized(lock) {
        return limitsMap[packageName]
    }

    fun getAllLimits(): List<AppLimitConfig> = synchronized(lock) {
        return limitsMap.values.sortedBy { it.appName }
    }

    fun setLimit(config: AppLimitConfig) = synchronized(lock) {
        limitsMap[config.packageName] = config
        saveToPrefsLocked()
    }

    fun removeLimit(packageName: String) = synchronized(lock) {
        limitsMap.remove(packageName)
        lastTriggerMsMap.remove(packageName)
        lastEmergencyUnlockMsMap.remove(packageName)
        customUnlockGraceUntilMsMap.remove(packageName)
        blockedUntilMsMap.remove(packageName)
        saveBlockedUntilToPrefsLocked()
        saveToPrefsLocked()
    }

    fun toggleLimit(packageName: String, isEnabled: Boolean) = synchronized(lock) {
        val current = limitsMap[packageName] ?: return
        limitsMap[packageName] = current.copy(isEnabled = isEnabled)
        saveToPrefsLocked()
    }

    /**
     * アプリ制限ブロックを発動すべきかを判定する
     */
    fun shouldTriggerAppLimitLock(
        packageName: String,
        continuousDurationMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        isInCall: Boolean = false,
        isAlarmActive: Boolean = false,
        todayAppDurationMs: Long = 0L
    ): AppLimitConfig? = synchronized(lock) {
        val config = limitsMap[packageName] ?: return null
        if (!config.isEnabled) return null
        if (isInCall || isAlarmActive) return null
        val blockedUntil = blockedUntilMsMap[packageName] ?: 0L
        if (nowMs < blockedUntil) return null

        val continuousReached = config.limitMinutes > 0L &&
            continuousDurationMs >= config.limitMinutes * 60_000L
        val dailyReached = config.dailyLimitMinutes > 0L &&
            todayAppDurationMs >= config.dailyLimitMinutes * 60_000L
        if (!continuousReached && !dailyReached) return null

        val cooldownMs = cooldownMinutes * 60_000L
        val lastTrigger = lastTriggerMsMap[packageName] ?: 0L
        if (nowMs - lastTrigger < cooldownMs) return null

        val customGraceUntil = customUnlockGraceUntilMsMap[packageName] ?: 0L
        if (customGraceUntil > 0L) {
            if (nowMs < customGraceUntil) return null
        } else {
            val lastUnlock = lastEmergencyUnlockMsMap[packageName] ?: 0L
            if (nowMs - lastUnlock < cooldownMs) return null
        }

        return config
    }

    fun recordAppLockTriggered(packageName: String, nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        lastTriggerMsMap[packageName] = nowMs
    }

    fun recordAppEmergencyUnlock(
        packageName: String,
        nowMs: Long = System.currentTimeMillis(),
        graceMinutesOverride: Int? = null
    ) = synchronized(lock) {
        lastEmergencyUnlockMsMap[packageName] = nowMs
        if (graceMinutesOverride != null && graceMinutesOverride > 0) {
            customUnlockGraceUntilMsMap[packageName] = nowMs + graceMinutesOverride * 60_000L
        } else {
            customUnlockGraceUntilMsMap.remove(packageName)
        }
        blockedUntilMsMap.remove(packageName)
        saveBlockedUntilToPrefsLocked()
    }

    fun resetAppSessionCooldown(packageName: String) = synchronized(lock) {
        lastTriggerMsMap.remove(packageName)
        lastEmergencyUnlockMsMap.remove(packageName)
        customUnlockGraceUntilMsMap.remove(packageName)
        blockedUntilMsMap.remove(packageName)
        saveBlockedUntilToPrefsLocked()
    }
}
