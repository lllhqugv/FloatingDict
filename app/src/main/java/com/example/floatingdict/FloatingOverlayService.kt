package com.example.floatingdict

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.PointF
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.compose.runtime.Composable
import com.example.floatingdict.ui.theme.MyApplicationTheme
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 前台悬浮窗服务。
 *
 * 职责：
 * 1. 维持低优先级前台通知，避免服务被系统过早回收；
 * 2. 用 WindowManager 显示可拖动悬浮球；
 * 3. ACTION_UP 时记录松手坐标、把球吸附到最近边缘，并显示独立的 Compose 词卡窗口。
 */
class FloatingOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private var ballView: View? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var cardView: OverlayComposeView? = null
    private var scrimView: View? = null
    private var cardWindowParams: WindowManager.LayoutParams? = null

    // 手指松开时的屏幕绝对坐标，供后续真实取词/定位逻辑使用。
    private val lastReleasePoint = PointF()

    // TTS 由服务统一持有，词卡窗口关闭时不释放，避免反复初始化语音引擎。
    private lateinit var ttsManager: TtsManager
    private val savedWordRepository by lazy { SavedWordRepository.create(this) }

    override fun onCreate() {
        super.onCreate()
        // 让网络层能读取 SharedPreferences 中保存的 deepseek_api_key。
        DeepSeekApiClient.initialize(applicationContext)
        windowManager = getSystemService(WindowManager::class.java)
        createNotificationChannel()
        ttsManager = TtsManager(this) { message ->
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "悬浮窗权限未开启，无法显示悬浮球", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        startAsForeground()
        if (ballView == null) {
            addFloatingBall()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        // 服务销毁必须释放 TTS，底层仍持有 binder 连接，不释放会泄漏。
        if (::ttsManager.isInitialized) {
            ttsManager.release()
        }
        hideWordCard()
        ballView?.let { view ->
            if (view.isAttachedToWindow) {
                windowManager.removeView(view)
            }
        }
        ballView = null
        ballParams = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startAsForeground() {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            fgsType
        )
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "悬浮助手",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持悬浮球与词卡助手在后台运行"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_floating_assistant)
            .setContentTitle("悬浮词卡助手运行中")
            .setContentText("拖动悬浮球并松手，即可查看评论词卡")
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun addFloatingBall() {
        val size = dpToPx(BALL_SIZE_DP)
        val screen = screenSize()
        val edgeMargin = dpToPx(EDGE_MARGIN_DP)

        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screen.x - size - edgeMargin).coerceAtLeast(0)
            y = ((screen.y - size) / 2).coerceAtLeast(0)
        }

        val view = FloatingBallView(this)
        var dragStartX = params.x
        var dragStartY = params.y
        var touchDownRawX = 0f
        var touchDownRawY = 0f
        var touchDownTime = 0L

        view.setOnTouchListener { touchedView, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 记录拖动起点，用 rawX/rawY 差值更新窗口坐标，避免窗口坐标与手指坐标基准不一致。
                    dragStartX = params.x
                    dragStartY = params.y
                    touchDownRawX = event.rawX
                    touchDownRawY = event.rawY
                    touchDownTime = event.eventTime
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val currentScreen = screenSize()
                    val maxX = (currentScreen.x - size).coerceAtLeast(0)
                    val maxY = (currentScreen.y - size).coerceAtLeast(0)
                    params.x = (dragStartX + (event.rawX - touchDownRawX))
                        .roundToInt()
                        .coerceIn(0, maxX)
                    params.y = (dragStartY + (event.rawY - touchDownRawY))
                        .roundToInt()
                        .coerceIn(0, maxY)
                    windowManager.updateViewLayout(touchedView, params)
                    true
                }

                MotionEvent.ACTION_UP -> {
                    // 松手瞬间记录屏幕绝对坐标，再按松手位置吸附到左/右最近边缘。
                    lastReleasePoint.set(event.rawX, event.rawY)
                    snapBallToNearestEdge(event.rawX)
                    // 轻点（位移小且按下到松开短）走输入框纠错，其余保持原有拖拽取词逻辑。
                    val movedDistance = hypot(event.rawX - touchDownRawX, event.rawY - touchDownRawY)
                    val pressedDuration = event.eventTime - touchDownTime
                    val isTap = movedDistance < dpToPx(TAP_MAX_DISTANCE_DP) &&
                        pressedDuration in 0 until TAP_MAX_DURATION_MS
                    if (isTap) {
                        handleInputCheck()
                    } else {
                        handleCommentCapture(event.rawX, event.rawY)
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    snapBallToNearestEdge(event.rawX)
                    true
                }

                else -> false
            }
        }

        try {
            windowManager.addView(view, params)
            ballView = view
            ballParams = params
        } catch (error: RuntimeException) {
            Log.e(TAG, "添加悬浮球失败", error)
            Toast.makeText(this, "悬浮球添加失败，请检查悬浮窗权限", Toast.LENGTH_SHORT).show()
        }
    }

    private fun snapBallToNearestEdge(rawX: Float) {
        val view = ballView ?: return
        val params = ballParams ?: return
        val screen = screenSize()
        val edgeMargin = dpToPx(EDGE_MARGIN_DP)
        val maxX = (screen.x - params.width - edgeMargin).coerceAtLeast(edgeMargin)
        val maxY = (screen.y - params.height).coerceAtLeast(0)

        params.x = if (rawX < screen.x / 2f) edgeMargin else maxX
        params.y = params.y.coerceIn(0, maxY)
        windowManager.updateViewLayout(view, params)
    }

    // 三态判断：开关未开引导去开启；开关已开但服务还没连上只提示“正在连接”，不要求用户重开。
    private fun ensureAccessibilityReady(): Boolean {
        return when (CommentAccessibilityService.getServiceState(this)) {
            AccessibilityServiceState.CONNECTED -> true
            AccessibilityServiceState.CONNECTING -> {
                Toast.makeText(this, "无障碍正在连接，请稍候再试", Toast.LENGTH_SHORT).show()
                false
            }
            AccessibilityServiceState.DISABLED -> {
                Toast.makeText(
                    this,
                    "请先回 App 开启无障碍抓词权限",
                    Toast.LENGTH_SHORT
                ).show()
                false
            }
        }
    }

    private fun handleCommentCapture(rawX: Float, rawY: Float) {
        if (!ensureAccessibilityReady()) {
            return
        }

        // 无障碍服务被系统中途关闭或节点失效时可能抛出异常，统一降级为“未抓到”提示而不是崩溃。
        val commentText = try {
            CommentAccessibilityService.findCommentAtCoordinate(rawX, rawY)
        } catch (error: Exception) {
            Log.e(TAG, "无障碍取词失败", error)
            null
        }
        if (commentText.isNullOrBlank()) {
            Toast.makeText(
                this,
                "未抓到英文评论，请将悬浮球拖到评论文字上方松手",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        // 轻量触觉反馈只作为“抓取成功”的提示，不依赖震动权限。
        ballView?.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        showWordCard(commentText)
    }

    // 轻点悬浮球：读取当前聚焦输入框文本，校验通过后弹出输入纠错卡片。
    private fun handleInputCheck() {
        if (!ensureAccessibilityReady()) {
            return
        }

        // 无障碍节点可能中途失效，统一降级为“未读取到”提示而不是崩溃。
        val inputText = try {
            CommentAccessibilityService.getFocusedInputText()
        } catch (error: Exception) {
            Log.e(TAG, "读取聚焦输入框失败", error)
            null
        }
        // 未聚焦输入框、输入框为空、或没有英文字母时只提示，不发网络请求。
        if (inputText.isNullOrBlank() || !containsEnglishLetter(inputText)) {
            Toast.makeText(this, "先点进输入框写句英文", Toast.LENGTH_SHORT).show()
            return
        }

        ballView?.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        showInputCorrectionCard(inputText)
    }

    private fun containsEnglishLetter(text: String): Boolean {
        return text.any { it in 'a'..'z' || it in 'A'..'Z' }
    }

    private fun showInputCorrectionCard(originalText: String) {
        showOverlayCard {
            InputCorrectionCard(
                originalText = originalText,
                onClose = { hideWordCard() },
                onWriteText = { newText ->
                    try {
                        CommentAccessibilityService.setFocusedInputText(newText)
                    } catch (error: Exception) {
                        Log.e(TAG, "写回输入框失败", error)
                        false
                    }
                }
            )
        }
    }

    private fun showWordCard(commentText: String) {
        showOverlayCard {
            WordCardContent(
                commentText = commentText,
                onClose = { hideWordCard() },
                onOpenMainApp = {
                    // 缺 Key 时词卡只能给出配置指引，真正的修改入口在主界面。
                    hideWordCard()
                    val intent = Intent(
                        this@FloatingOverlayService,
                        MainActivity::class.java
                    ).apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                        )
                    }
                    startActivity(intent)
                },
                onSpeak = { text -> ttsManager.speak(text) },
                onSaveWord = { detail, originalSentence ->
                    savedWordRepository.saveOrUpdate(detail, originalSentence)
                },
                onPracticePageActive = { active -> setCardFocusable(active) }
            )
        }
    }

    // 词卡与输入纠错卡片共用的遮罩 + 底部卡片窗口；卡片始终 FLAG_NOT_FOCUSABLE，不抢输入焦点、不收起键盘。
    private fun showOverlayCard(content: @Composable () -> Unit) {
        if (!Settings.canDrawOverlays(this)) return
        hideWordCard()

        val screen = screenSize()
        val sideMargin = dpToPx(CARD_SIDE_MARGIN_DP)
        val bottomMargin = dpToPx(CARD_BOTTOM_MARGIN_DP)

        // 先铺一层透明遮罩，既制造“下半部分卡片”的视觉焦点，也负责处理卡片外部点击关闭。
        val scrim = View(this).apply {
            setBackgroundColor(Color.argb(90, 0, 0, 0))
            isClickable = true
            setOnClickListener { hideWordCard() }
        }
        val scrimParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )

        try {
            windowManager.addView(scrim, scrimParams)
            scrimView = scrim
        } catch (error: RuntimeException) {
            Log.e(TAG, "添加词卡遮罩失败", error)
            return
        }

        val cardWidth = (screen.x - sideMargin * 2).coerceAtLeast(dpToPx(280))
        val cardHeight = (screen.y * CARD_HEIGHT_RATIO).roundToInt()
        val cardParams = WindowManager.LayoutParams(
            cardWidth,
            cardHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = bottomMargin
        }

        // ComposeView 必须由 Activity 或自定义 LifecycleOwner 支撑，OverlayComposeView 负责这一点。
        val composeView = OverlayComposeView(this) {
            MyApplicationTheme(dynamicColor = false) {
                content()
            }
        }

        try {
            windowManager.addView(composeView, cardParams)
            cardView = composeView
            cardWindowParams = cardParams
        } catch (error: RuntimeException) {
            Log.e(TAG, "添加词卡窗口失败", error)
            hideWordCard()
            Toast.makeText(this, "词卡窗口添加失败", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 第 1 页保持 FLAG_NOT_FOCUSABLE，不抢输入焦点；
     * 第 2 页需要输入英文，动态移除该标志并加 SOFT_INPUT_ADJUST_PAN，让输入法弹出且不遮挡输入框。
     * 同时显式补上 FLAG_NOT_TOUCH_MODAL：聚焦后卡片外的触摸仍然交给全屏遮罩处理关闭。
     */
    private fun setCardFocusable(focusable: Boolean) {
        val view = cardView ?: return
        val params = cardWindowParams ?: return
        if (focusable) {
            params.flags = (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        } else {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
        }
        if (view.isAttachedToWindow) {
            try {
                windowManager.updateViewLayout(view, params)
            } catch (error: RuntimeException) {
                Log.w(TAG, "更新词卡窗口焦点失败", error)
            }
        }
    }

    private fun hideWordCard() {
        // 移除窗口前先恢复非焦点标志，避免输入法或窗口焦点残留。
        setCardFocusable(false)
        cardView?.let { view ->
            if (view.isAttachedToWindow) {
                windowManager.removeView(view)
            }
            cardView = null
        }
        cardWindowParams = null
        scrimView?.let { view ->
            if (view.isAttachedToWindow) {
                windowManager.removeView(view)
            }
            scrimView = null
        }
    }

    private fun screenSize(): Point {
        // 服务上下文使用 displayMetrics 获取当前显示尺寸，兼容横竖屏切换。
        val metrics = resources.displayMetrics
        return Point(metrics.widthPixels, metrics.heightPixels)
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).roundToInt()
    }

    private class FloatingBallView(context: Context) : View(context) {

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(205, 30, 64, 175)
        }

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.WHITE
            strokeWidth = 1.8f * context.resources.displayMetrics.density
        }

        private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }

        init {
            contentDescription = "悬浮球，拖动后松手查看词卡"
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val density = resources.displayMetrics.density
            val centerX = width / 2f
            val centerY = height / 2f
            val radius = min(width, height) / 2f - 3f * density
            if (radius <= 0f) return

            canvas.drawCircle(centerX, centerY, radius, fillPaint)
            canvas.drawCircle(centerX, centerY, radius - 1f, ringPaint)

            // 准星图形：四向刻线 + 中心圆点。
            val tickLength = radius * 0.26f
            val gap = radius * 0.18f
            canvas.drawLine(centerX, centerY - radius, centerX, centerY - radius + tickLength, ringPaint)
            canvas.drawLine(centerX, centerY + radius, centerX, centerY + radius - tickLength, ringPaint)
            canvas.drawLine(centerX - radius, centerY, centerX - radius + tickLength, centerY, ringPaint)
            canvas.drawLine(centerX + radius, centerY, centerX + radius - tickLength, centerY, ringPaint)
            canvas.drawCircle(centerX, centerY, gap * 0.45f, centerPaint)
        }
    }

    companion object {
        private const val TAG = "FloatingOverlayService"
        private const val CHANNEL_ID = "floating_word_card_channel"
        private const val NOTIFICATION_ID = 1001
        private const val BALL_SIZE_DP = 56
        private const val EDGE_MARGIN_DP = 8
        private const val CARD_SIDE_MARGIN_DP = 12
        private const val CARD_BOTTOM_MARGIN_DP = 18
        private const val CARD_HEIGHT_RATIO = 0.58f
        private const val TAP_MAX_DISTANCE_DP = 12
        private const val TAP_MAX_DURATION_MS = 400L
    }
}
