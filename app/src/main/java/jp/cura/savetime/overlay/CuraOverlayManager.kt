package jp.cura.savetime.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import jp.cura.savetime.R
import jp.cura.savetime.limiter.FlexibleUsageLimitManager
import jp.cura.savetime.manager.DailyGoalManager
import jp.cura.savetime.manager.ScreenLockManager
import jp.cura.savetime.manager.UnlockGatekeeperManager
import jp.cura.savetime.model.UnlockEvaluationResult
import jp.cura.savetime.tracker.TimelineGraphCalculator
import jp.cura.savetime.util.CuraMessageCatalog
import java.util.Locale
import kotlin.math.abs

/**
 * 解除申請UIの現在状態スナップショット
 */
data class UnlockGatekeeperUiState(
    val isStrictMode: Boolean = false,
    val remainingUnlocks: Int = UnlockGatekeeperManager.DEFAULT_MAX_DAILY_UNLOCKS,
    val isAiConfigured: Boolean = false,
    val rejectionCooldownSec: Int = 0
)

/**
 * ブロック画面からの解除申請ペイロード
 */
data class UnlockSubmission(
    val isAppBlock: Boolean,
    val targetPackage: String?,
    val targetAppName: String,
    val blockReason: String,
    val reasonText: String,
    val phraseText: String,
    val waitedSeconds: Int
)

/**
 * 画面端からCuraが覗き込む常駐オーバーレイマネージャー
 * - 2段階開閉（アコーディオン）形式の吹き出しUI
 * - ゲーム・指定アプリでの「半透明＋当たり判定なし（FLAG_NOT_TOUCHABLE）」モード切り替え
 * - フルスクリーン画面ブロック / アプリ個別ブロック（AI理由審査・高摩擦ゲートキーパー搭載）
 */
class CuraOverlayManager(private val context: Context) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val limitManager = FlexibleUsageLimitManager()
    private var messageCatalog: CuraMessageCatalog = CuraMessageCatalog.load(context)

    private var overlayView: View? = null
    private var params: WindowManager.LayoutParams? = null

    private var layoutBalloon: LinearLayout? = null
    private var layoutBalloonSummaryRow: LinearLayout? = null
    private var layoutBalloonDetails: LinearLayout? = null
    private var tvBalloonAppName: TextView? = null
    private var tvBalloonContinuousDuration: TextView? = null
    private var tvBalloonDetailToggle: TextView? = null
    private var tvBalloonAppDayTotal: TextView? = null
    private var tvBalloonPhoneDayTotal: TextView? = null
    private var tvBalloonDialogue: TextView? = null
    private var tvBalloonRuleTag: TextView? = null
    private var tvBalloonAlertWarning: TextView? = null
    private var btnBalloonBlock30s: Button? = null
    private var btnBalloonSleep1h: Button? = null
    private var layoutSideHandle: FrameLayout? = null
    private var ivCuraPeeking: ImageView? = null

    // フルスクリーンブロック用オーバーレイ
    @Volatile
    private var blockerView: View? = null
    private var blockerRemainingSec: Int = 0
    private var blockerEndTimeMs: Long = 0L
    private var tvBlockerCountdown: TextView? = null
    private var tvBlockerBreathe: TextView? = null
    private var activeScreenBlockReason: String = "画面休憩ロック"

    // アプリ個別ブロック用オーバーレイ
    @Volatile
    private var appBlockerView: View? = null
    @Volatile
    var currentBlockedPackage: String? = null
        private set
    private var currentBlockedAppName: String = ""
    private var currentAppBlockReason: String = "アプリ利用制限"
    private var tvAppBlockerCountdown: TextView? = null
    private var tvAppBlockerMessage: TextView? = null

    // 解除ゲートキーパー待機タイマー（画面ロック・アプリブロック独立管理）
    private var screenUnlockWaitRunnable: Runnable? = null
    private var appUnlockWaitRunnable: Runnable? = null

    var onEmergencyUnlockListener: ((Int) -> Unit)? = null
    var onBlockDismissedListener: (() -> Unit)? = null
    var onAppEmergencyUnlockListener: ((String, Int) -> Unit)? = null
    var unlockGatekeeperStateProvider: (() -> UnlockGatekeeperUiState)? = null
    var onUnlockSubmissionListener: ((UnlockSubmission, (UnlockEvaluationResult) -> Unit) -> Unit)? = null

    private val blockerTickRunnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val remSec = ((blockerEndTimeMs - now) / 1000L).coerceAtLeast(0L).toInt()
            blockerRemainingSec = remSec
            if (remSec <= 0) {
                stopScreenBlock()
            } else {
                updateBlockerCountdownText(remSec)
                updateBlockerBreatheText(now)
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    private fun updateBlockerCountdownText(remSec: Int) {
        val minutes = remSec / 60
        val seconds = remSec % 60
        tvBlockerCountdown?.text = String.format(Locale.getDefault(), "残り %02d:%02d", minutes, seconds)
    }

    private fun updateBlockerBreatheText(nowMs: Long) {
        val cycleSec = ((nowMs / 1000L) % 16L).toInt()
        val breatheText = when {
            cycleSec < 4 -> "ゆっくり息を吸って…"
            cycleSec < 8 -> "息を止めて…"
            cycleSec < 14 -> "細く長く息を吐いて…"
            else -> "肩の力を抜いてリラックス…"
        }
        tvBlockerBreathe?.text = breatheText
    }

    private var isBalloonVisible = false
    private var isDetailsExpanded = false
    private var currentGhostMode = false
    private val autoHideRunnable = Runnable { hideBalloon() }

    private var lastAppName: String = "待機中"
    private var lastAppMinutes: Long = 0L
    private var lastScreenMinutes: Long = 0L
    private var lastTodayAppSeconds: Long = 0L
    private var lastContinuousScreenSeconds: Long = 0L
    private var lastTodayTotalPhoneSeconds: Long = 0L
    private var lastTodayGoalSeconds: Long = 0L

    fun canDrawOverlay(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }

    fun reloadMessageCatalog() {
        messageCatalog = CuraMessageCatalog.load(context)
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showOverlay() {
        if (overlayView != null || !canDrawOverlay()) return

        val inflater = LayoutInflater.from(context)
        val view = inflater.inflate(R.layout.layout_cura_overlay, null)
        overlayView = view

        layoutBalloon = view.findViewById(R.id.layoutBalloon)
        layoutBalloonSummaryRow = view.findViewById(R.id.layoutBalloonSummaryRow)
        layoutBalloonDetails = view.findViewById(R.id.layoutBalloonDetails)
        tvBalloonAppName = view.findViewById(R.id.tvBalloonAppName)
        tvBalloonContinuousDuration = view.findViewById(R.id.tvBalloonContinuousDuration)
        tvBalloonDetailToggle = view.findViewById(R.id.tvBalloonDetailToggle)
        tvBalloonAppDayTotal = view.findViewById(R.id.tvBalloonAppDayTotal)
        tvBalloonPhoneDayTotal = view.findViewById(R.id.tvBalloonPhoneDayTotal)
        tvBalloonDialogue = view.findViewById(R.id.tvBalloonDialogue)
        tvBalloonRuleTag = view.findViewById(R.id.tvBalloonRuleTag)
        tvBalloonAlertWarning = view.findViewById(R.id.tvBalloonAlertWarning)
        btnBalloonBlock30s = view.findViewById(R.id.btnBalloonBlock30s)
        btnBalloonSleep1h = view.findViewById(R.id.btnBalloonSleep1h)
        layoutSideHandle = view.findViewById(R.id.layoutSideHandle)
        ivCuraPeeking = view.findViewById(R.id.ivCuraPeeking)

        val detailsToggleListener = View.OnClickListener {
            if (!currentGhostMode) {
                toggleBalloonDetails()
            }
        }
        layoutBalloon?.setOnClickListener(detailsToggleListener)
        layoutBalloonSummaryRow?.setOnClickListener(detailsToggleListener)
        tvBalloonDetailToggle?.setOnClickListener(detailsToggleListener)
        tvBalloonDialogue?.setOnClickListener(detailsToggleListener)

        btnBalloonBlock30s?.setOnClickListener {
            startThirtySecondBlock(30)
        }

        btnBalloonSleep1h?.setOnClickListener {
            startOneHourSleepBlock(3600)
        }

        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 0
            y = 350
        }
        params = layoutParams

        setupTouchHandling(view, layoutParams)
        try {
            windowManager.addView(view, layoutParams)
        } catch (_: Exception) {
            overlayView = null
        }
    }

    private fun toggleBalloonDetails() {
        setDetailsExpanded(expanded = !isDetailsExpanded, animate = true)
        updateDialogueForDetailsState()
        showBalloon(autoHideSec = if (isDetailsExpanded) 12 else 8)
    }

    private fun setDetailsExpanded(expanded: Boolean, animate: Boolean) {
        isDetailsExpanded = expanded
        if (animate) {
            layoutBalloon?.let { container ->
                val transition = AutoTransition().apply {
                    duration = 180L
                }
                TransitionManager.beginDelayedTransition(container, transition)
            }
        }
        layoutBalloonDetails?.visibility = if (expanded) View.VISIBLE else View.GONE
        tvBalloonDetailToggle?.text = if (expanded) "[▲詳細]" else "[▼詳細]"
    }

    private fun updateDialogueForDetailsState() {
        tvBalloonDialogue?.text = messageCatalog.formatBalloonTapMessage(
            isDetailsExpanded = isDetailsExpanded,
            appName = lastAppName,
            appMinutes = lastTodayAppSeconds / 60L,
            screenMinutes = lastScreenMinutes,
            remainingBudgetMinutes = ((lastTodayGoalSeconds - lastTodayTotalPhoneSeconds).coerceAtLeast(0L)) / 60L,
            todayAppSeconds = lastTodayAppSeconds,
            continuousScreenSeconds = lastContinuousScreenSeconds,
            todayTotalPhoneSeconds = lastTodayTotalPhoneSeconds
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchHandling(rootView: View, layoutParams: WindowManager.LayoutParams) {
        val density = context.resources.displayMetrics.density
        val holdDragThresholdPx = 26f * density
        val quickDragThresholdPx = 44f * density
        val dragGraceTimeMs = 250L

        var downTimeMs = 0L
        var initialTouchY = 0f
        var dragOriginTouchY = 0f
        var dragOriginWindowY = 0
        var isDragging = false

        layoutSideHandle?.setOnTouchListener { _, event ->
            if (currentGhostMode) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downTimeMs = event.downTime
                    initialTouchY = event.rawY
                    dragOriginTouchY = event.rawY
                    dragOriginWindowY = layoutParams.y
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val totalDeltaY = event.rawY - initialTouchY
                    val heldMs = event.eventTime - downTimeMs

                    if (!isDragging) {
                        val passedGraceHold = heldMs >= dragGraceTimeMs && abs(totalDeltaY) >= holdDragThresholdPx
                        val passedLargeSlide = abs(totalDeltaY) >= quickDragThresholdPx
                        if (passedGraceHold || passedLargeSlide) {
                            isDragging = true
                            dragOriginTouchY = event.rawY
                            dragOriginWindowY = layoutParams.y
                        }
                    } else {
                        val moveDeltaY = (event.rawY - dragOriginTouchY).toInt()
                        layoutParams.y = dragOriginWindowY + moveDeltaY
                        try {
                            windowManager.updateViewLayout(rootView, layoutParams)
                        } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        toggleBalloon()
                    }
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun toggleBalloon() {
        if (isBalloonVisible) {
            hideBalloon()
        } else {
            setDetailsExpanded(expanded = false, animate = false)
            updateDialogueForDetailsState()
            showBalloon(autoHideSec = 8)
        }
    }

    fun startThirtySecondBlock(durationSeconds: Int = 30) {
        val action = jp.cura.savetime.util.RelaxActionCatalog.getRandomAction(context)
        startScreenBlock(
            durationSeconds = durationSeconds,
            tagText = ":: CURA // SCREEN_RELAX_LOCK",
            messageText = "マスター、${action}っ！\n\n画面を伏せて少しだけ体を休めましょうね。"
        )
    }

    fun startMorningWakeupBlock(durationSeconds: Int = 60) {
        startScreenBlock(
            durationSeconds = durationSeconds,
            tagText = ":: CURA // MORNING_WAKEUP_LOCK",
            messageText = "おはようございます、マスター！\n朝イチの強制起床ロックですっ。\nスマホを置いて目を覚ましましょう！"
        )
    }

    fun startOneHourSleepBlock(durationSeconds: Int = 3600) {
        startScreenBlock(
            durationSeconds = durationSeconds,
            tagText = ":: CURA // SLEEP_DEFENSE_LOCK",
            messageText = "マスター、今日もお疲れ様でした！\n「今日は眠る」モードを発動しましたっ。\n\n画面を伏せて、ぐっすりおやすみしてくださいね。"
        )
    }

    fun startIntervalBreakBlock(durationSeconds: Int = 120) {
        val action = jp.cura.savetime.util.RelaxActionCatalog.getRandomAction(context)
        startScreenBlock(
            durationSeconds = durationSeconds,
            tagText = ":: CURA // INTERVAL_BREAK_LOCK",
            messageText = "マスター、長時間お疲れ様です！\n連続利用制限に達したため、休憩ロックを発動しました。\n${action}して、目を休めましょう。"
        )
    }

    fun startAppLimitBlock(
        appName: String,
        limitMinutes: Long,
        durationSeconds: Int = 180
    ) {
        val action = jp.cura.savetime.util.RelaxActionCatalog.getRandomAction(context)
        val tag = context.getString(R.string.app_limit_lock_tag)
        val baseMsg = context.getString(R.string.app_limit_lock_message, appName, limitMinutes)
        val fullMsg = "$baseMsg\n$action"
        startScreenBlock(
            durationSeconds = durationSeconds,
            tagText = tag,
            messageText = fullMsg
        )
    }

    fun startNightDefenseBlock(durationSeconds: Int = 180) {
        startScreenBlock(
            durationSeconds = durationSeconds,
            tagText = ":: CURA // NIGHT_DEFENSE_LOCK",
            messageText = "マスター、夜更かしは禁物ですっ！\n深夜帯の就寝自動ロックを発動しました。\n画面を伏せて、しっかり目を休めましょうね。"
        )
    }

    /**
     * 理由審査または厳格ロックを備えたフルスクリーン画面ブロック
     */
    @SuppressLint("ClickableViewAccessibility")
    fun startScreenBlock(
        durationSeconds: Int,
        tagText: String,
        messageText: String
    ) {
        if (!canDrawOverlay()) return
        hideBalloon()
        if (appBlockerView != null) {
            hideAppExclusiveBlock()
        }
        activeScreenBlockReason = "$tagText: $messageText"

        if (blockerView != null) {
            blockerEndTimeMs = System.currentTimeMillis() + durationSeconds * 1000L
            blockerRemainingSec = durationSeconds
            ScreenLockManager.saveActiveLockEndTime(context, blockerEndTimeMs)
            updateBlockerCountdownText(durationSeconds)
            return
        }

        blockerEndTimeMs = System.currentTimeMillis() + durationSeconds * 1000L
        blockerRemainingSec = durationSeconds
        ScreenLockManager.saveActiveLockEndTime(context, blockerEndTimeMs)
        val density = context.resources.displayMetrics.density

        val scrollWrapper = object : ScrollView(context) {
            override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
                if (event?.keyCode == KeyEvent.KEYCODE_BACK) {
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            isFillViewport = true
            setBackgroundColor(Color.parseColor("#F5080C10"))
            isFocusable = true
            isFocusableInTouchMode = true
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((28 * density).toInt(), (32 * density).toInt(), (28 * density).toInt(), (32 * density).toInt())
            isClickable = true
        }

        val tagTv = TextView(context).apply {
            text = tagText
            setTextColor(ContextCompat.getColor(context, R.color.accent_cyan))
            textSize = 12f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
        }

        val countdownTv = TextView(context).apply {
            val minutes = durationSeconds / 60
            val seconds = durationSeconds % 60
            text = String.format(Locale.getDefault(), "残り %02d:%02d", minutes, seconds)
            setTextColor(ContextCompat.getColor(context, R.color.accent_cyan))
            textSize = 32f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (16 * density).toInt()
                bottomMargin = (8 * density).toInt()
            }
        }
        tvBlockerCountdown = countdownTv

        val charImage = ImageView(context).apply {
            setImageResource(R.drawable.cura_peeking_chibi)
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(
                (132 * density).toInt(),
                (132 * density).toInt()
            ).apply {
                topMargin = (8 * density).toInt()
                bottomMargin = (12 * density).toInt()
            }
        }

        val messageTv = TextView(context).apply {
            text = messageText
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            textSize = 15f
            gravity = Gravity.CENTER
            setLineSpacing(5f * density, 1f)
        }

        val breatheTv = TextView(context).apply {
            text = "ゆっくり息を吸って…"
            setTextColor(ContextCompat.getColor(context, R.color.accent_cyan))
            textSize = 13f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (18 * density).toInt()
                bottomMargin = (6 * density).toInt()
            }
        }
        tvBlockerBreathe = breatheTv

        val noteTv = TextView(context).apply {
            text = "[ 時間が来たら自動で解除されます。ゆっくりお過ごしください ]"
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (12 * density).toInt()
                bottomMargin = (18 * density).toInt()
            }
        }

        val gatekeeperSection = buildUnlockGatekeeperSection(
            density = density,
            isAppBlock = false,
            targetPackage = null,
            targetAppName = "スマホ全体",
            blockReason = activeScreenBlockReason,
            onApproved = { graceMinutes ->
                ScreenLockManager.fromContext(context).recordEmergencyUnlock(System.currentTimeMillis(), context)
                onEmergencyUnlockListener?.invoke(graceMinutes)
                stopScreenBlock()
            }
        )

        container.addView(tagTv)
        container.addView(countdownTv)
        container.addView(charImage)
        container.addView(messageTv)
        container.addView(breatheTv)
        container.addView(noteTv)
        container.addView(gatekeeperSection)
        scrollWrapper.addView(container)

        val blockerParams = createBlockerLayoutParams()
        blockerView = scrollWrapper

        try {
            windowManager.addView(scrollWrapper, blockerParams)
            scrollWrapper.requestFocus()
            mainHandler.removeCallbacks(blockerTickRunnable)
            mainHandler.postDelayed(blockerTickRunnable, 1000L)
        } catch (_: Exception) {
            blockerView = null
            ScreenLockManager.clearActiveLockEndTime(context)
        }
    }

    val isBlockerShowing: Boolean
        get() = blockerView != null

    fun stopScreenBlock() {
        mainHandler.removeCallbacks(blockerTickRunnable)
        cancelUnlockWaitTicker(isAppBlock = false)
        ScreenLockManager.clearActiveLockEndTime(context)
        blockerView?.let {
            hideKeyboard(it)
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {}
        }
        blockerView = null
        tvBlockerCountdown = null
        tvBlockerBreathe = null
        blockerRemainingSec = 0
        onBlockDismissedListener?.invoke()
    }

    val isAppExclusiveBlockShowing: Boolean
        get() = appBlockerView != null

    /**
     * アプリ個別ブロック画面（ホームに戻る＋AI理由審査）
     */
    @SuppressLint("ClickableViewAccessibility")
    fun showAppExclusiveBlock(
        packageName: String,
        appName: String,
        remainingSeconds: Int,
        blockReasonText: String? = null,
        onHomeClicked: () -> Unit
    ) {
        if (!canDrawOverlay()) return
        hideBalloon()

        if (appBlockerView != null && currentBlockedPackage != packageName) {
            hideAppExclusiveBlock()
        }

        currentBlockedPackage = packageName
        currentBlockedAppName = appName
        val effectiveMessage = blockReasonText?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.app_limit_exclusive_block_message, appName)
        currentAppBlockReason = effectiveMessage

        if (appBlockerView != null) {
            updateAppBlockerCountdown(remainingSeconds)
            tvAppBlockerMessage?.text = effectiveMessage
            return
        }

        val density = context.resources.displayMetrics.density

        val scrollWrapper = object : ScrollView(context) {
            override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
                if (event?.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    onHomeClicked()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            isFillViewport = true
            setBackgroundColor(Color.parseColor("#FA080C10"))
            isFocusable = true
            isFocusableInTouchMode = true
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((28 * density).toInt(), (32 * density).toInt(), (28 * density).toInt(), (32 * density).toInt())
            isClickable = true
        }

        val tagTv = TextView(context).apply {
            text = context.getString(R.string.app_limit_exclusive_block_tag)
            setTextColor(ContextCompat.getColor(context, R.color.accent_crimson))
            textSize = 12f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
        }

        val countdownTv = TextView(context).apply {
            val minutes = remainingSeconds / 60
            val seconds = remainingSeconds % 60
            text = String.format(Locale.getDefault(), "残り %02d:%02d", minutes, seconds)
            setTextColor(ContextCompat.getColor(context, R.color.accent_crimson))
            textSize = 34f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (16 * density).toInt()
                bottomMargin = (8 * density).toInt()
            }
        }
        tvAppBlockerCountdown = countdownTv

        val charImage = ImageView(context).apply {
            setImageResource(R.drawable.cura_peeking_chibi)
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(
                (120 * density).toInt(),
                (120 * density).toInt()
            ).apply {
                topMargin = (8 * density).toInt()
                bottomMargin = (12 * density).toInt()
            }
        }

        val titleTv = TextView(context).apply {
            text = context.getString(R.string.app_limit_exclusive_block_title, appName)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }

        val messageTv = TextView(context).apply {
            text = effectiveMessage
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            textSize = 13.5f
            gravity = Gravity.CENTER
            setLineSpacing(4f * density, 1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
                bottomMargin = (20 * density).toInt()
            }
        }
        tvAppBlockerMessage = messageTv

        val btnHome = Button(context).apply {
            text = context.getString(R.string.app_limit_btn_go_home)
            setTextColor(ContextCompat.getColor(context, R.color.bg_void))
            setBackgroundColor(ContextCompat.getColor(context, R.color.accent_cyan))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding((24 * density).toInt(), (12 * density).toInt(), (24 * density).toInt(), (12 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (12 * density).toInt()
            }
            setOnClickListener {
                onHomeClicked()
            }
        }

        val gatekeeperSection = buildUnlockGatekeeperSection(
            density = density,
            isAppBlock = true,
            targetPackage = packageName,
            targetAppName = appName,
            blockReason = effectiveMessage,
            onApproved = { graceMinutes ->
                val pkg = currentBlockedPackage
                hideAppExclusiveBlock()
                if (pkg != null) {
                    onAppEmergencyUnlockListener?.invoke(pkg, graceMinutes)
                }
            }
        )

        container.addView(tagTv)
        container.addView(countdownTv)
        container.addView(charImage)
        container.addView(titleTv)
        container.addView(messageTv)
        container.addView(btnHome)
        container.addView(gatekeeperSection)
        scrollWrapper.addView(container)

        val blockerParams = createBlockerLayoutParams()
        appBlockerView = scrollWrapper

        try {
            windowManager.addView(scrollWrapper, blockerParams)
            scrollWrapper.requestFocus()
        } catch (_: Exception) {
            appBlockerView = null
            currentBlockedPackage = null
        }
    }

    private fun createBlockerLayoutParams(): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            @Suppress("DEPRECATION")
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
    }

    /**
     * 共通の解除申請ゲートキーパーUIビルダー
     */
    private fun buildUnlockGatekeeperSection(
        density: Float,
        isAppBlock: Boolean,
        targetPackage: String?,
        targetAppName: String,
        blockReason: String,
        onApproved: (Int) -> Unit
    ): LinearLayout {
        val state = unlockGatekeeperStateProvider?.invoke() ?: UnlockGatekeeperUiState()
        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
            }
        }

        if (state.isStrictMode) {
            val strictTv = TextView(context).apply {
                text = context.getString(R.string.unlock_strict_locked_notice)
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                textSize = 11f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
            }
            wrapper.addView(strictTv)
            return wrapper
        }

        if (state.remainingUnlocks <= 0) {
            val exhaustedTv = TextView(context).apply {
                text = context.getString(R.string.unlock_quota_exhausted_notice)
                setTextColor(ContextCompat.getColor(context, R.color.accent_amber))
                textSize = 11f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
            }
            wrapper.addView(exhaustedTv)
            return wrapper
        }

        val btnOpenRequest = Button(context).apply {
            text = context.getString(R.string.unlock_request_button, state.remainingUnlocks)
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            setBackgroundColor(Color.parseColor("#22FFFFFF"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding((16 * density).toInt(), (10 * density).toInt(), (16 * density).toInt(), (10 * density).toInt())
        }

        val formPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#182230"))
            setPadding((14 * density).toInt(), (14 * density).toInt(), (14 * density).toInt(), (14 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (10 * density).toInt()
            }
        }

        val guideTv = TextView(context).apply {
            text = if (state.isAiConfigured) {
                "AI審査: 本当に必要な具体的理由（${UnlockGatekeeperManager.MIN_REASON_LENGTH_AI}文字以上）を入力してください。衝動的な理由は却下されます。"
            } else {
                "ローカル厳格審査: ${UnlockGatekeeperManager.MIN_REASON_LENGTH_LOCAL}文字以上の理由と確認フレーズ入力、${UnlockGatekeeperManager.LOCAL_WAIT_SECONDS}秒待機が必要です。"
            }
            setTextColor(ContextCompat.getColor(context, R.color.accent_cyan))
            textSize = 11f
            setLineSpacing(3f * density, 1f)
        }

        val etReason = EditText(context).apply {
            hint = "例: 取引先へ到着時刻を連絡するためマップを確認したい"
            setHintTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setBackgroundColor(Color.parseColor("#0D1117"))
            textSize = 12.5f
            minLines = 2
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding((10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
            }
        }

        val tvPhraseLabel = TextView(context).apply {
            text = "確認フレーズ「${UnlockGatekeeperManager.LOCAL_REQUIRED_PHRASE}」を入力:"
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            textSize = 10.5f
            visibility = if (state.isAiConfigured) View.GONE else View.VISIBLE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
            }
        }

        val etPhrase = EditText(context).apply {
            hint = UnlockGatekeeperManager.LOCAL_REQUIRED_PHRASE
            setHintTextColor(Color.parseColor("#558B949E"))
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setBackgroundColor(Color.parseColor("#0D1117"))
            textSize = 12f
            isSingleLine = true
            visibility = if (state.isAiConfigured) View.GONE else View.VISIBLE
            setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (4 * density).toInt()
            }
        }

        val tvWaitProgress = TextView(context).apply {
            text = "衝動防止待機: 0 / ${UnlockGatekeeperManager.LOCAL_WAIT_SECONDS}秒"
            setTextColor(ContextCompat.getColor(context, R.color.accent_amber))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            visibility = if (state.isAiConfigured) View.GONE else View.VISIBLE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
            }
        }

        val tvStatus = TextView(context).apply {
            setTextColor(ContextCompat.getColor(context, R.color.accent_crimson))
            textSize = 11f
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
            }
        }

        var formOpenedAtMs = 0L

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (10 * density).toInt()
            }
        }

        val btnCancel = Button(context).apply {
            text = "閉じる"
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            setBackgroundColor(Color.parseColor("#21262D"))
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (6 * density).toInt()
            }
            setOnClickListener {
                cancelUnlockWaitTicker(isAppBlock)
                hideKeyboard(etReason)
                formPanel.visibility = View.GONE
                btnOpenRequest.visibility = View.VISIBLE
            }
        }

        val btnSubmit = Button(context).apply {
            text = if (state.isAiConfigured) "AI審査へ送信" else "解除申請を送信"
            setTextColor(ContextCompat.getColor(context, R.color.bg_void))
            setBackgroundColor(ContextCompat.getColor(context, R.color.accent_amber))
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.5f)
        }

        btnSubmit.setOnClickListener {
            val waitedSec = if (formOpenedAtMs > 0L) ((System.currentTimeMillis() - formOpenedAtMs) / 1000L).toInt() else 0
            val submission = UnlockSubmission(
                isAppBlock = isAppBlock,
                targetPackage = targetPackage,
                targetAppName = targetAppName,
                blockReason = blockReason,
                reasonText = etReason.text?.toString().orEmpty(),
                phraseText = etPhrase.text?.toString().orEmpty(),
                waitedSeconds = waitedSec
            )

            btnSubmit.isEnabled = false
            btnSubmit.text = "審査中..."
            tvStatus.visibility = View.VISIBLE
            tvStatus.setTextColor(ContextCompat.getColor(context, R.color.accent_cyan))
            tvStatus.text = "申請内容を確認しています..."

            val listener = onUnlockSubmissionListener
            if (listener == null) {
                btnSubmit.isEnabled = true
                btnSubmit.text = if (state.isAiConfigured) "AI審査へ送信" else "解除申請を送信"
                tvStatus.setTextColor(ContextCompat.getColor(context, R.color.accent_crimson))
                tvStatus.text = "現在審査サービスに接続できません"
                return@setOnClickListener
            }

            listener.invoke(submission) { result ->
                mainHandler.post {
                    val stillValid = if (isAppBlock) {
                        isAppExclusiveBlockShowing && currentBlockedPackage == targetPackage
                    } else {
                        isBlockerShowing
                    }
                    if (!stillValid) return@post

                    btnSubmit.isEnabled = true
                    btnSubmit.text = if (state.isAiConfigured) "AI審査へ送信" else "解除申請を送信"
                    if (result.approved) {
                        cancelUnlockWaitTicker(isAppBlock)
                        hideKeyboard(etReason)
                        onApproved(result.graceMinutes.coerceAtLeast(1))
                    } else {
                        tvStatus.visibility = View.VISIBLE
                        tvStatus.setTextColor(ContextCompat.getColor(context, R.color.accent_crimson))
                        tvStatus.text = result.message
                    }
                }
            }
        }

        btnOpenRequest.setOnClickListener {
            val latestState = unlockGatekeeperStateProvider?.invoke() ?: state
            if (latestState.rejectionCooldownSec > 0) {
                btnOpenRequest.text = "再申請まで ${latestState.rejectionCooldownSec}秒待機"
                return@setOnClickListener
            }
            formOpenedAtMs = System.currentTimeMillis()
            btnOpenRequest.visibility = View.GONE
            formPanel.visibility = View.VISIBLE
            tvStatus.visibility = View.GONE
            etReason.requestFocus()
            showKeyboard(etReason)

            if (!latestState.isAiConfigured) {
                startUnlockWaitTicker(isAppBlock, formOpenedAtMs, tvWaitProgress)
            }
        }

        btnRow.addView(btnCancel)
        btnRow.addView(btnSubmit)

        formPanel.addView(guideTv)
        formPanel.addView(etReason)
        formPanel.addView(tvPhraseLabel)
        formPanel.addView(etPhrase)
        formPanel.addView(tvWaitProgress)
        formPanel.addView(tvStatus)
        formPanel.addView(btnRow)

        wrapper.addView(btnOpenRequest)
        wrapper.addView(formPanel)
        return wrapper
    }

    private fun startUnlockWaitTicker(isAppBlock: Boolean, openedAtMs: Long, tvWait: TextView) {
        cancelUnlockWaitTicker(isAppBlock)
        val runnable = object : Runnable {
            override fun run() {
                val elapsed = ((System.currentTimeMillis() - openedAtMs) / 1000L).toInt()
                val target = UnlockGatekeeperManager.LOCAL_WAIT_SECONDS
                if (elapsed >= target) {
                    tvWait.text = "衝動防止待機: 完了 (送信可能)"
                    tvWait.setTextColor(ContextCompat.getColor(context, R.color.accent_lime))
                } else {
                    tvWait.text = "衝動防止待機: $elapsed / ${target}秒"
                    tvWait.setTextColor(ContextCompat.getColor(context, R.color.accent_amber))
                    mainHandler.postDelayed(this, 1000L)
                }
            }
        }
        if (isAppBlock) {
            appUnlockWaitRunnable = runnable
        } else {
            screenUnlockWaitRunnable = runnable
        }
        mainHandler.post(runnable)
    }

    private fun cancelUnlockWaitTicker(isAppBlock: Boolean) {
        if (isAppBlock) {
            appUnlockWaitRunnable?.let { mainHandler.removeCallbacks(it) }
            appUnlockWaitRunnable = null
        } else {
            screenUnlockWaitRunnable?.let { mainHandler.removeCallbacks(it) }
            screenUnlockWaitRunnable = null
        }
    }

    private fun showKeyboard(view: View) {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        } catch (_: Exception) {}
    }

    private fun hideKeyboard(view: View) {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Exception) {}
    }

    fun updateAppBlockerCountdown(remainingSeconds: Int) {
        val minutes = remainingSeconds / 60
        val seconds = remainingSeconds % 60
        tvAppBlockerCountdown?.text = String.format(Locale.getDefault(), "残り %02d:%02d", minutes, seconds)
    }

    fun hideAppExclusiveBlock() {
        cancelUnlockWaitTicker(isAppBlock = true)
        appBlockerView?.let {
            hideKeyboard(it)
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {}
        }
        appBlockerView = null
        currentBlockedPackage = null
        tvAppBlockerCountdown = null
        tvAppBlockerMessage = null
    }

    fun stopThirtySecondBlock() {
        stopScreenBlock()
    }

    private fun applyGhostModeState(isGhost: Boolean) {
        val view = overlayView ?: return
        val lp = params ?: return

        if (currentGhostMode != isGhost) {
            currentGhostMode = isGhost
            lp.flags = if (isGhost) {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            }
            try {
                windowManager.updateViewLayout(view, lp)
            } catch (_: Exception) {}
        }

        btnBalloonBlock30s?.visibility = if (isGhost) View.GONE else View.VISIBLE
        val isSleepAvailable = !isGhost && DailyGoalManager.isSleepBlockAvailable()
        btnBalloonSleep1h?.visibility = if (isSleepAvailable) View.VISIBLE else View.GONE
        tvBalloonDetailToggle?.visibility = if (isGhost) View.GONE else View.VISIBLE
        ivCuraPeeking?.alpha = if (isGhost) 0.35f else 1.0f
        layoutBalloon?.alpha = if (isGhost) 0.72f else 0.96f
    }

    private fun showBalloon(autoHideSec: Int = 0) {
        mainHandler.removeCallbacks(autoHideRunnable)
        val action = jp.cura.savetime.util.RelaxActionCatalog.getRandomAction(context)
        btnBalloonBlock30s?.text = "$action (30秒)"
        val isSleepAvailable = !currentGhostMode && DailyGoalManager.isSleepBlockAvailable()
        btnBalloonSleep1h?.visibility = if (isSleepAvailable) View.VISIBLE else View.GONE
        layoutBalloon?.visibility = View.VISIBLE
        isBalloonVisible = true

        if (autoHideSec > 0) {
            mainHandler.postDelayed(autoHideRunnable, autoHideSec * 1000L)
        }
    }

    /**
     * スマート停止ポリシーやGemini AIからの警告吹き出しを表示する
     */
    fun showSmartAlertBalloon(headerTag: String, message: String, autoHideSec: Int = 10) {
        mainHandler.post {
            if (overlayView == null || isBlockerShowing || isAppExclusiveBlockShowing) return@post
            tvBalloonRuleTag?.text = "[$headerTag]"
            tvBalloonDialogue?.text = message
            setDetailsExpanded(expanded = false, animate = false)
            showBalloon(autoHideSec = if (currentGhostMode) 6 else autoHideSec)
        }
    }

    private fun hideBalloon() {
        mainHandler.removeCallbacks(autoHideRunnable)
        setDetailsExpanded(expanded = false, animate = false)
        layoutBalloon?.visibility = View.GONE
        isBalloonVisible = false
    }

    fun updateState(
        packageName: String? = null,
        appName: String,
        continuousDurationMs: Long,
        totalScreenDurationMs: Long,
        todayAppDurationSec: Long = continuousDurationMs / 1000L,
        todayTotalPhoneDurationSec: Long = maxOf(todayAppDurationSec, totalScreenDurationMs / 1000L),
        isBuffer: Boolean,
        isGhostMode: Boolean = false,
        remainingBudgetMinutes: Long? = null,
        savingsMinutes: Long = 0L,
        templateName: String? = null,
        todayGoalSeconds: Long = 0L
    ) {
        mainHandler.post {
            if (overlayView == null) return@post

            applyGhostModeState(isGhostMode)

            val appMinutes = continuousDurationMs / (60 * 1000L)
            val screenSecondsTotal = totalScreenDurationMs / 1000L
            val screenMinutes = totalScreenDurationMs / (60 * 1000L)

            val activeRule = limitManager.getActiveRule()
            val effectiveMinutes = maxOf(appMinutes, screenMinutes)
            val isExceeded = limitManager.isContinuousLimitExceeded(effectiveMinutes)

            lastAppName = appName
            lastAppMinutes = appMinutes
            lastScreenMinutes = screenMinutes
            lastTodayAppSeconds = todayAppDurationSec
            lastContinuousScreenSeconds = screenSecondsTotal
            lastTodayTotalPhoneSeconds = todayTotalPhoneDurationSec
            lastTodayGoalSeconds = todayGoalSeconds

            val modeSuffix = if (isGhostMode) " [透過]" else ""
            val appDayStr = TimelineGraphCalculator.formatDurationClean(todayAppDurationSec)
            val screenContStr = TimelineGraphCalculator.formatDurationClean(screenSecondsTotal)
            val phoneDayStr = TimelineGraphCalculator.formatDurationClean(todayTotalPhoneDurationSec)

            tvBalloonAppName?.text = "$appName$modeSuffix"
            tvBalloonRuleTag?.text = "[${activeRule.name}]"
            tvBalloonContinuousDuration?.text = "画面連続: $screenContStr"

            tvBalloonAppDayTotal?.text = "1日のアプリ累計: $appDayStr"
            if (todayGoalSeconds > 0L) {
                val goalStr = TimelineGraphCalculator.formatDurationClean(todayGoalSeconds)
                val pct = ((todayTotalPhoneDurationSec * 100L) / todayGoalSeconds).toInt()
                tvBalloonPhoneDayTotal?.text = "1日のスマホ累計: $phoneDayStr / 目標$goalStr ($pct%)"
            } else {
                tvBalloonPhoneDayTotal?.text = "1日のスマホ累計: $phoneDayStr"
            }

            if (isExceeded || (todayGoalSeconds > 0L && todayTotalPhoneDurationSec >= todayGoalSeconds)) {
                tvBalloonAlertWarning?.visibility = View.VISIBLE
                tvBalloonAlertWarning?.text = if (todayGoalSeconds > 0L && todayTotalPhoneDurationSec >= todayGoalSeconds) {
                    "本日の使用目標を超過しています"
                } else {
                    "連続上限（${activeRule.maxContinuousMinutes}分）超過"
                }
                tvBalloonContinuousDuration?.setTextColor(ContextCompat.getColor(context, R.color.accent_crimson))
            } else {
                tvBalloonAlertWarning?.visibility = View.GONE
                tvBalloonContinuousDuration?.setTextColor(ContextCompat.getColor(context, R.color.accent_lime))
            }

            val appTriggered = if (!isBuffer && !packageName.isNullOrBlank()) {
                limitManager.shouldTriggerAppFiveMinuteReminder(packageName, appMinutes)
            } else {
                false
            }

            val screenTriggered = limitManager.shouldTriggerScreenFiveMinuteReminder(screenMinutes)

            if (appTriggered || screenTriggered) {
                val remainMin = if (todayGoalSeconds > 0L) {
                    ((todayGoalSeconds - todayTotalPhoneDurationSec).coerceAtLeast(0L)) / 60L
                } else {
                    remainingBudgetMinutes ?: 0L
                }
                val messages = mutableListOf<String>()
                if (appTriggered) {
                    messages.add(
                        messageCatalog.formatAppIntervalMessage(
                            appName = appName,
                            appMinutes = appMinutes,
                            screenMinutes = screenMinutes,
                            remainingBudgetMinutes = remainMin,
                            todayAppSeconds = todayAppDurationSec,
                            continuousScreenSeconds = screenSecondsTotal,
                            todayTotalPhoneSeconds = todayTotalPhoneDurationSec
                        )
                    )
                }
                if (screenTriggered) {
                    messages.add(
                        messageCatalog.formatScreenIntervalMessage(
                            appName = appName,
                            appMinutes = appMinutes,
                            screenMinutes = screenMinutes,
                            remainingBudgetMinutes = remainMin,
                            todayAppSeconds = todayAppDurationSec,
                            continuousScreenSeconds = screenSecondsTotal,
                            todayTotalPhoneSeconds = todayTotalPhoneDurationSec
                        )
                    )
                }
                if (!isBalloonVisible) {
                    setDetailsExpanded(expanded = false, animate = false)
                }
                if (!isDetailsExpanded) {
                    tvBalloonDialogue?.text = messages.joinToString("\n")
                }
                showBalloon(autoHideSec = if (isGhostMode) 6 else 10)
            }
        }
    }

    fun removeOverlay() {
        mainHandler.removeCallbacksAndMessages(null)
        stopThirtySecondBlock()
        hideAppExclusiveBlock()
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {}
        }
        overlayView = null
    }
}
