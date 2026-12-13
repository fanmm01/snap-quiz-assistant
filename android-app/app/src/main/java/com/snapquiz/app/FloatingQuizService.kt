package com.snapquiz.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.hypot

class FloatingQuizService : Service() {

    private data class TurnRecord(
        val turnIndex: Int,
        val kindLabel: String,
        val userText: String,
        val model: String,
        val question: String,
        val answer: String,
        val explanation: String,
        val rawText: String,
        val durationSeconds: Double,
        val warmHit: Boolean,
        val toolCallsUsed: Int
    )

    private enum class BubbleMode { IDLE, BUSY, ANSWER_GREEN }
    private enum class TextAttachMode { NONE, SINGLE, SCROLL }

    private lateinit var prefs: Prefs
    private lateinit var windowManager: WindowManager
    private lateinit var captureManager: ScreenCaptureManager
    private val apiClient = ApiClient()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var solveJob: Job? = null

    // Primary overlay window
    private var rootView: OverlayRootLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    // Independent Quick-Action Floating Dock (1-tap Next / Supplement; long-press Scroll)
    private var quickDockView: View? = null
    private var quickDockParams: WindowManager.LayoutParams? = null

    // Transient Scroll Capture / Manual Multi-Capture Bar
    private var scrollBarView: View? = null
    private var scrollBarParams: WindowManager.LayoutParams? = null
    private var tvScrollBarStatus: TextView? = null
    private var btnScrollAddPage: TextView? = null
    private var btnScrollFinish: TextView? = null

    // Primary UI views
    private lateinit var bubbleContainer: View
    private lateinit var tvBubbleLabel: TextView
    private lateinit var cardContainer: View
    private lateinit var headerBar: View
    private lateinit var tvFloatModel: TextView
    private lateinit var btnToggleDock: TextView
    private lateinit var paneModelPicker: View
    private lateinit var modelChipRow: LinearLayout
    private lateinit var effortChipRow: LinearLayout

    private lateinit var paneIdle: View
    private lateinit var paneAnalyzing: View
    private lateinit var paneResult: View
    private lateinit var paneError: View

    private lateinit var tvStageStatus: TextView
    private lateinit var svStreamPreview: MaxHeightScrollView
    private lateinit var tvStreamPreview: TextView

    private lateinit var tvTurnBadge: TextView
    private lateinit var tvDuration: TextView
    private lateinit var tvAnswer: TextView
    private lateinit var svExplanation: MaxHeightScrollView
    private lateinit var tvExplanation: TextView
    private lateinit var btnToggleQuestion: TextView
    private lateinit var tvQuestionText: TextView
    private lateinit var tvBridgeStatus: TextView

    private lateinit var paneTextFollowup: View
    private lateinit var etFollowupInput: EditText
    private lateinit var btnAttachNone: TextView
    private lateinit var btnAttachSingle: TextView
    private lateinit var btnAttachScroll: TextView
    private var textAttachMode: TextAttachMode = TextAttachMode.NONE

    private lateinit var tvErrorMsg: TextView
    private lateinit var btnErrorBack: Button
    private lateinit var btnErrorRetry: Button

    private var isCollapsed = false
    private var needsReauth = false
    private var isInputFocused = false
    private var savedYBeforeInput: Int? = null
    private val streamBuffer = StringBuilder()

    // Active question multi-turn session state
    private var currentSessionId: String? = null
    private var currentQuestionText: String = ""
    private var lastValidBubbleAnswer: String? = null
    private val sessionTurns = ArrayList<TurnRecord>()

    // Track in-flight / last request kind for smart cancel & retry
    private var activeRequestIsFollowup = false
    private var activeFollowupKindLabel = ""
    private var activeFollowupUserText = ""
    private var lastFailedFollowupText: String? = null
    private var lastFailedFollowupHadImage: Boolean = false
    private var lastFailedWasScroll: Boolean = false

    // Scroll / Multi-page capture state
    private var isScrollCapturing = false
    private var scrollCaptureRunId = 0
    private val scrollPages = ArrayList<ByteArray>()
    private var scrollLastSignature: ByteArray? = null
    private var scrollIsFollowup = false
    private var scrollFollowupText: String? = null
    private var scrollPreserveCollapsed = false
    private var scrollAutoMode = false
    private var scrollStopRequested = false
    private var scrollMaxPagesCurrent = 4
    private var scrollBusyFrame = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        activeInstance = this
        prefs = Prefs(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        captureManager = ScreenCaptureManager(this) {
            needsReauth = true
            abortScrollCapture(restoreOverlays = true)
            apiClient.cancelCurrent()
            showError("录屏会话已结束，请重新授权截屏权限", reauth = true, canReturnResult = false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Android 14+ requires startForeground(MEDIA_PROJECTION) BEFORE getMediaProjection()
        startAsForeground()

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            Toast.makeText(this, "未获得截屏权限，悬浮窗未启动", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        val started = try {
            captureManager.start(resultCode, resultData)
        } catch (e: Throwable) {
            Toast.makeText(this, "初始化截屏失败: ${e.message}", Toast.LENGTH_LONG).show()
            false
        }

        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }

        needsReauth = false
        ensureOverlayAttached()
        ensureQuickDockAttached()
        updateQuickDockUi(prefs.showQuickDock)
        refreshModelBadgeAndChips()
        showIdle()

        // Silently pre-spawn worker for currently selected model
        triggerBackgroundWarmup(prefs.modelId)
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, FloatingQuizService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "关闭悬浮窗", stopPi)
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notification, fgsType)
    }

    private fun ensureOverlayAttached() {
        if (rootView != null) return

        val view = LayoutInflater.from(this).inflate(R.layout.layout_floating_quiz, null) as OverlayRootLayout
        rootView = view

        view.onBackPressedWhileFocused = {
            if (isInputFocused) {
                hideTextFollowupInput()
                true
            } else {
                false
            }
        }
        view.onOutsideTouch = {
            if (isInputFocused) {
                hideTextFollowupInput()
            }
        }

        bubbleContainer = view.findViewById(R.id.bubbleContainer)
        tvBubbleLabel = view.findViewById(R.id.tvBubbleLabel)
        cardContainer = view.findViewById(R.id.cardContainer)
        headerBar = view.findViewById(R.id.headerBar)
        tvFloatModel = view.findViewById(R.id.tvFloatModel)
        btnToggleDock = view.findViewById(R.id.btnToggleDock)
        paneModelPicker = view.findViewById(R.id.paneModelPicker)
        modelChipRow = view.findViewById(R.id.modelChipRow)
        effortChipRow = view.findViewById(R.id.effortChipRow)

        paneIdle = view.findViewById(R.id.paneIdle)
        paneAnalyzing = view.findViewById(R.id.paneAnalyzing)
        paneResult = view.findViewById(R.id.paneResult)
        paneError = view.findViewById(R.id.paneError)

        tvStageStatus = view.findViewById(R.id.tvStageStatus)
        svStreamPreview = view.findViewById(R.id.svStreamPreview)
        tvStreamPreview = view.findViewById(R.id.tvStreamPreview)

        tvTurnBadge = view.findViewById(R.id.tvTurnBadge)
        tvDuration = view.findViewById(R.id.tvDuration)
        tvAnswer = view.findViewById(R.id.tvAnswer)
        svExplanation = view.findViewById(R.id.svExplanation)
        tvExplanation = view.findViewById(R.id.tvExplanation)
        btnToggleQuestion = view.findViewById(R.id.btnToggleQuestion)
        tvQuestionText = view.findViewById(R.id.tvQuestionText)
        tvBridgeStatus = view.findViewById(R.id.tvBridgeStatus)

        paneTextFollowup = view.findViewById(R.id.paneTextFollowup)
        etFollowupInput = view.findViewById(R.id.etFollowupInput)
        btnAttachNone = view.findViewById(R.id.btnAttachNone)
        btnAttachSingle = view.findViewById(R.id.btnAttachSingle)
        btnAttachScroll = view.findViewById(R.id.btnAttachScroll)

        tvErrorMsg = view.findViewById(R.id.tvErrorMsg)
        btnErrorBack = view.findViewById(R.id.btnErrorBack)
        btnErrorRetry = view.findViewById(R.id.btnErrorRetry)

        // Model pill click toggles inline model picker bar
        tvFloatModel.setOnClickListener {
            val showing = paneModelPicker.visibility == View.VISIBLE
            if (showing) {
                paneModelPicker.visibility = View.GONE
            } else {
                refreshModelBadgeAndChips()
                paneModelPicker.visibility = View.VISIBLE
            }
        }

        // Toggle Quick-Action Floating Dock right from header
        btnToggleDock.setOnClickListener {
            val next = !prefs.showQuickDock
            prefs.showQuickDock = next
            updateQuickDockUi(next)
            Toast.makeText(
                this,
                if (next) "已开启快捷副浮条（点「下/补」直达，长按滚屏）" else "已隐藏快捷副浮条",
                Toast.LENGTH_SHORT
            ).show()
        }

        // Quick 1-tap whole-section copy + long-press native partial selection sheet
        view.findViewById<View>(R.id.btnCopyAnswer).setOnClickListener {
            copyToClipboard("SnapQuiz 答案", tvAnswer.text?.toString().orEmpty())
        }
        view.findViewById<View>(R.id.btnCopyExplanation).setOnClickListener {
            copyToClipboard("SnapQuiz 解析", tvExplanation.text?.toString().orEmpty())
        }
        tvAnswer.setOnLongClickListener {
            openTextSelectSheet("answer")
            true
        }
        tvExplanation.setOnLongClickListener {
            openTextSelectSheet("explanation")
            true
        }
        view.findViewById<View>(R.id.btnSelectCopy).setOnClickListener {
            openTextSelectSheet("explanation")
        }

        // Follow-up controls (single screenshot, scroll multi-page, text + optional single/scroll)
        val btnShotFu = view.findViewById<View>(R.id.btnScreenshotFollowup)
        btnShotFu.setOnClickListener {
            hideTextFollowupInput()
            triggerScreenshotFollowup(followupText = null, preserveCollapsed = false)
        }
        btnShotFu.setOnLongClickListener {
            hideTextFollowupInput()
            startScrollCaptureFlow(isFollowup = true, followupText = null, preserveCollapsed = false)
            true
        }
        view.findViewById<View>(R.id.btnScrollFollowup).setOnClickListener {
            hideTextFollowupInput()
            startScrollCaptureFlow(isFollowup = true, followupText = null, preserveCollapsed = false)
        }
        view.findViewById<View>(R.id.btnTextFollowup).setOnClickListener {
            if (paneTextFollowup.visibility == View.VISIBLE) {
                hideTextFollowupInput()
            } else {
                showTextFollowupInput()
            }
        }
        btnAttachNone.setOnClickListener { selectTextAttachMode(TextAttachMode.NONE) }
        btnAttachSingle.setOnClickListener { selectTextAttachMode(TextAttachMode.SINGLE) }
        btnAttachScroll.setOnClickListener { selectTextAttachMode(TextAttachMode.SCROLL) }
        selectTextAttachMode(TextAttachMode.NONE)

        view.findViewById<View>(R.id.btnCancelTextFollowup).setOnClickListener {
            hideTextFollowupInput()
        }
        view.findViewById<View>(R.id.btnSendTextFollowup).setOnClickListener {
            submitTextFollowup()
        }
        etFollowupInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitTextFollowup()
                true
            } else {
                false
            }
        }

        // Core buttons
        view.findViewById<View>(R.id.btnCollapse).setOnClickListener { setCollapsed(true) }
        view.findViewById<View>(R.id.btnResultCollapse).setOnClickListener { setCollapsed(true) }
        view.findViewById<View>(R.id.btnClose).setOnClickListener { stopSelf() }
        view.findViewById<View>(R.id.btnStartSolve).setOnClickListener {
            triggerNewQuestionCapture(preserveCollapsed = false)
        }
        view.findViewById<View>(R.id.btnStartScrollSolve).setOnClickListener {
            startScrollCaptureFlow(isFollowup = false, followupText = null, preserveCollapsed = false)
        }
        val btnNext = view.findViewById<View>(R.id.btnNextQuestion)
        btnNext.setOnClickListener {
            triggerNewQuestionCapture(preserveCollapsed = false)
        }
        btnNext.setOnLongClickListener {
            startScrollCaptureFlow(isFollowup = false, followupText = null, preserveCollapsed = false)
            true
        }
        view.findViewById<View>(R.id.btnCancelSolve).setOnClickListener { cancelSolve() }

        btnErrorBack.setOnClickListener {
            if (sessionTurns.isNotEmpty() && !needsReauth) {
                restoreResultPane()
            } else {
                showIdle()
            }
        }
        btnErrorRetry.setOnClickListener {
            if (needsReauth) {
                val i = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                startActivity(i)
                stopSelf()
            } else if (lastFailedWasScroll) {
                startScrollCaptureFlow(
                    isFollowup = activeRequestIsFollowup && !currentSessionId.isNullOrBlank(),
                    followupText = lastFailedFollowupText,
                    preserveCollapsed = false
                )
            } else if (activeRequestIsFollowup && !currentSessionId.isNullOrBlank()) {
                val retryText = lastFailedFollowupText
                if (lastFailedFollowupHadImage) {
                    triggerScreenshotFollowup(retryText, preserveCollapsed = false)
                } else if (!retryText.isNullOrBlank()) {
                    startFollowupTextRequest(retryText)
                } else {
                    triggerScreenshotFollowup(null, preserveCollapsed = false)
                }
            } else {
                triggerNewQuestionCapture(preserveCollapsed = false)
            }
        }
        btnToggleQuestion.setOnClickListener {
            if (tvQuestionText.visibility == View.VISIBLE) {
                tvQuestionText.visibility = View.GONE
                btnToggleQuestion.text = "▸ 查看已记录的题干"
            } else {
                tvQuestionText.visibility = View.VISIBLE
                btnToggleQuestion.text = "▾ 收起题干"
            }
        }

        // Dragging for header bar and mini bubble
        attachDragHandler(headerBar, onClick = null)
        attachDragHandler(bubbleContainer, onClick = { setCollapsed(false) })

        val dm = resources.displayMetrics
        val cardWidthPx = (326 * dm.density).toInt().coerceAtMost((dm.widthPixels * 0.92f).toInt())
        cardContainer.layoutParams = cardContainer.layoutParams.apply {
            width = cardWidthPx
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((dm.widthPixels - cardWidthPx) / 2).coerceAtLeast(12)
            y = (56 * dm.density).toInt()
        }
        layoutParams = params
        windowManager.addView(view, params)
    }

    private fun ensureQuickDockAttached() {
        if (quickDockView != null) return

        val dock = LayoutInflater.from(this).inflate(R.layout.layout_quick_dock, null)
        quickDockView = dock

        val btnDockNext = dock.findViewById<View>(R.id.btnDockNext)
        val btnDockSupp = dock.findViewById<View>(R.id.btnDockSupplement)

        attachDockInteractiveTouch(
            target = btnDockNext,
            onClick = { triggerNewQuestionCapture(preserveCollapsed = isCollapsed) },
            onLongPress = {
                startScrollCaptureFlow(
                    isFollowup = false,
                    followupText = null,
                    preserveCollapsed = isCollapsed
                )
            }
        )
        attachDockInteractiveTouch(
            target = btnDockSupp,
            onClick = { triggerScreenshotFollowup(followupText = null, preserveCollapsed = isCollapsed) },
            onLongPress = {
                startScrollCaptureFlow(
                    isFollowup = true,
                    followupText = null,
                    preserveCollapsed = isCollapsed
                )
            }
        )
        attachDockInteractiveTouch(target = dock, onClick = null, onLongPress = null)

        val dm = resources.displayMetrics
        val defaultX = (dm.widthPixels - (58 * dm.density).toInt()).coerceAtLeast(8)
        val defaultY = (dm.heightPixels * 0.45f).toInt()
        val initX = prefs.quickDockX.let { if (it >= 0) it.coerceIn(0, dm.widthPixels - 48) else defaultX }
        val initY = prefs.quickDockY.let { if (it >= 0) it.coerceIn(0, dm.heightPixels - 96) else defaultY }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initX
            y = initY
        }
        quickDockParams = params
        windowManager.addView(dock, params)
    }

    private fun attachDockInteractiveTouch(
        target: View,
        onClick: (() -> Unit)?,
        onLongPress: (() -> Unit)?
    ) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false
        var longPressed = false
        var lpRunnable: Runnable? = null

        target.setOnTouchListener { v, event ->
            val params = quickDockParams ?: return@setOnTouchListener false
            val dock = quickDockView ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    longPressed = false
                    lpRunnable?.let { mainHandler.removeCallbacks(it) }
                    if (onLongPress != null) {
                        val r = Runnable {
                            if (!moved) {
                                longPressed = true
                                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                onLongPress()
                            }
                        }
                        lpRunnable = r
                        mainHandler.postDelayed(r, 450L)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        moved = true
                        lpRunnable?.let { mainHandler.removeCallbacks(it) }
                    }
                    if (moved) {
                        val dm = resources.displayMetrics
                        val maxX = (dm.widthPixels - dock.width).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - dock.height).coerceAtLeast(0)
                        params.x = (startX + dx.toInt()).coerceIn(0, maxX)
                        params.y = (startY + dy.toInt()).coerceIn(0, maxY)
                        try {
                            windowManager.updateViewLayout(dock, params)
                        } catch (_: Throwable) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    lpRunnable?.let { mainHandler.removeCallbacks(it) }
                    if (moved) {
                        prefs.quickDockX = params.x
                        prefs.quickDockY = params.y
                    } else if (!longPressed && onClick != null) {
                        v.performClick()
                        onClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    lpRunnable?.let { mainHandler.removeCallbacks(it) }
                    true
                }
                else -> false
            }
        }
    }

    private fun updateQuickDockUi(show: Boolean) {
        if (::btnToggleDock.isInitialized) {
            btnToggleDock.setBackgroundResource(
                if (show) R.drawable.bg_pill_model_active else R.drawable.bg_btn_secondary
            )
            btnToggleDock.alpha = if (show) 1.0f else 0.55f
        }
        val dock = quickDockView ?: return
        if (!isScrollCapturing) {
            dock.visibility = if (show) View.VISIBLE else View.GONE
        }
    }

    private fun selectTextAttachMode(mode: TextAttachMode) {
        textAttachMode = mode
        val pairs = listOf(
            btnAttachNone to TextAttachMode.NONE,
            btnAttachSingle to TextAttachMode.SINGLE,
            btnAttachScroll to TextAttachMode.SCROLL
        )
        for ((btn, m) in pairs) {
            val active = (m == mode)
            btn.setBackgroundResource(if (active) R.drawable.bg_pill_model_active else R.drawable.bg_pill_model_item)
            btn.setTextColor(if (active) 0xFFFFFFFF.toInt() else 0xFFCBD5E1.toInt())
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        if (text.isBlank()) {
            Toast.makeText(this, "暂无可复制内容", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
    }

    private fun openTextSelectSheet(focusSection: String) {
        hideTextFollowupInput()
        val ans = tvAnswer.text?.toString().orEmpty()
        val exp = tvExplanation.text?.toString().orEmpty()
        val q = currentQuestionText
        if (ans.isBlank() && exp.isBlank()) {
            Toast.makeText(this, "当前暂无可选择的解答内容", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(this, TextSelectActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(TextSelectActivity.EXTRA_ANSWER, ans)
                putExtra(TextSelectActivity.EXTRA_EXPLANATION, exp)
                putExtra(TextSelectActivity.EXTRA_QUESTION, q)
                putExtra(TextSelectActivity.EXTRA_FOCUS_SECTION, focusSection)
            }
            startActivity(intent)
        } catch (e: Throwable) {
            copyToClipboard("SnapQuiz 解答", "【答案】\n$ans\n\n【解析】\n$exp")
            Toast.makeText(this, "已直接复制完整答案与解析到剪贴板", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showTextFollowupInput() {
        if (currentSessionId.isNullOrBlank()) {
            Toast.makeText(this, "请先完成当前题目的首次截屏答题", Toast.LENGTH_SHORT).show()
            return
        }
        paneModelPicker.visibility = View.GONE
        paneTextFollowup.visibility = View.VISIBLE
        setOverlayFocusable(true)
        etFollowupInput.post {
            etFollowupInput.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(etFollowupInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideTextFollowupInput() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (::etFollowupInput.isInitialized) {
            imm.hideSoftInputFromWindow(etFollowupInput.windowToken, 0)
            etFollowupInput.clearFocus()
        }
        if (::paneTextFollowup.isInitialized) {
            paneTextFollowup.visibility = View.GONE
        }
        if (isInputFocused) {
            setOverlayFocusable(false)
        }
    }

    private fun setOverlayFocusable(focusable: Boolean) {
        isInputFocused = focusable
        val root = rootView ?: return
        val params = layoutParams ?: return
        val density = resources.displayMetrics.density

        if (focusable) {
            params.flags = (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            val maxTopY = (56 * density).toInt()
            if (params.y > maxTopY) {
                savedYBeforeInput = params.y
                params.y = maxTopY
            }
        } else {
            params.flags = (params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) and
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH.inv()
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
            savedYBeforeInput?.let {
                params.y = it
                savedYBeforeInput = null
            }
        }
        try {
            windowManager.updateViewLayout(root, params)
        } catch (_: Throwable) {
        }
    }

    private fun submitTextFollowup() {
        val text = etFollowupInput.text?.toString()?.trim().orEmpty()
        val mode = textAttachMode
        if (text.isEmpty() && mode == TextAttachMode.NONE) {
            Toast.makeText(this, "请输入追问内容，或选择附带单屏/滚屏全图", Toast.LENGTH_SHORT).show()
            return
        }
        etFollowupInput.setText("")
        selectTextAttachMode(TextAttachMode.NONE)
        hideTextFollowupInput()

        when (mode) {
            TextAttachMode.NONE -> startFollowupTextRequest(text)
            TextAttachMode.SINGLE -> triggerScreenshotFollowup(text.ifBlank { null }, preserveCollapsed = false)
            TextAttachMode.SCROLL -> startScrollCaptureFlow(
                isFollowup = true,
                followupText = text.ifBlank { null },
                preserveCollapsed = false
            )
        }
    }

    private fun refreshModelBadgeAndChips() {
        val currentId = prefs.modelId
        val shortLabel = prefs.shortLabelFor(currentId)
        tvFloatModel.text = "$shortLabel ▾"

        val groups = prefs.getModels().groupBy { it.family }
        val selected = groups.entries.firstOrNull { (_, options) -> options.any { it.id == currentId } }
        showModelGroup(groups, selected?.key ?: groups.keys.first())
    }

    private fun showModelGroup(groups: Map<String, List<ModelOption>>, family: String) {
        modelChipRow.removeAllViews()
        effortChipRow.removeAllViews()
        for ((name, options) in groups) {
            addChip(modelChipRow, name, name == family) {
                if (options.size == 1 && options.first().effort == null) {
                    selectModel(options.first())
                } else {
                    showModelGroup(groups, name)
                }
            }
        }
        for (opt in groups.getValue(family)) {
            addChip(effortChipRow, opt.effort ?: opt.shortLabel, opt.id == prefs.modelId) {
                selectModel(opt)
            }
        }
        if (groups.getValue(family).none { it.id == prefs.modelId }) {
            (effortChipRow.parent as View).scrollTo(0, 0)
        }
    }

    private fun selectModel(opt: ModelOption) {
        if (prefs.modelId != opt.id) {
            prefs.modelId = opt.id
            refreshModelBadgeAndChips()
            triggerBackgroundWarmup(opt.id)
            Toast.makeText(this, "已切换模型：${opt.shortLabel}", Toast.LENGTH_SHORT).show()
        }
        paneModelPicker.visibility = View.GONE
    }

    private fun addChip(row: LinearLayout, title: String, selected: Boolean, action: () -> Unit) {
        val density = resources.displayMetrics.density
        val chip = TextView(this).apply {
            text = title
            setTextColor(if (selected) 0xFFFFFFFF.toInt() else 0xFFCBD5E1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            val h = (10 * density).toInt()
            val v = (6 * density).toInt()
            setPadding(h, v, h, v)
            setBackgroundResource(if (selected) R.drawable.bg_pill_model_active else R.drawable.bg_pill_model_item)
            setOnClickListener { action() }
        }
        row.addView(
            chip,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (6 * density).toInt() }
        )
        if (selected) chip.post {
            val scroll = row.parent as View
            scroll.scrollTo((chip.left + chip.right - scroll.width) / 2, 0)
        }
    }

    private fun triggerBackgroundWarmup(modelId: String) {
        val url = prefs.serverUrl
        val token = prefs.apiToken
        serviceScope.launch {
            apiClient.warmupModel(url, token, modelId)
        }
    }

    private fun attachDragHandler(target: View, onClick: (() -> Unit)?) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false

        target.setOnTouchListener { v, event ->
            val params = layoutParams ?: return@setOnTouchListener false
            val root = rootView ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        moved = true
                    }
                    if (moved) {
                        val dm = resources.displayMetrics
                        val maxX = (dm.widthPixels - root.width).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - root.height).coerceAtLeast(0)
                        params.x = (startX + dx.toInt()).coerceIn(0, maxX)
                        params.y = (startY + dy.toInt()).coerceIn(0, maxY)
                        try {
                            windowManager.updateViewLayout(root, params)
                        } catch (_: Throwable) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        v.performClick()
                        onClick?.invoke()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun setCollapsed(collapsed: Boolean) {
        isCollapsed = collapsed
        if (collapsed) {
            hideTextFollowupInput()
            paneModelPicker.visibility = View.GONE
        }
        bubbleContainer.visibility = if (collapsed) View.VISIBLE else View.GONE
        cardContainer.visibility = if (collapsed) View.GONE else View.VISIBLE

        val root = rootView ?: return
        val params = layoutParams ?: return
        val dm = resources.displayMetrics
        if (!collapsed) {
            val estW = cardContainer.layoutParams.width
            params.x = params.x.coerceIn(0, (dm.widthPixels - estW).coerceAtLeast(0))
        }
        try {
            windowManager.updateViewLayout(root, params)
        } catch (_: Throwable) {
        }
    }

    private fun updateBubble(mode: BubbleMode, text: String) {
        when (mode) {
            BubbleMode.IDLE -> {
                bubbleContainer.setBackgroundResource(R.drawable.bg_bubble)
                tvBubbleLabel.text = text
                tvBubbleLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            }
            BubbleMode.BUSY -> {
                bubbleContainer.setBackgroundResource(R.drawable.bg_bubble_busy)
                tvBubbleLabel.text = text
                tvBubbleLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            }
            BubbleMode.ANSWER_GREEN -> {
                bubbleContainer.setBackgroundResource(R.drawable.bg_bubble_done)
                tvBubbleLabel.text = text
                val len = text.length
                val sp = when {
                    len <= 1 -> 20f
                    len == 2 -> 16.5f
                    len == 3 -> 13.5f
                    else -> 11f
                }
                tvBubbleLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            }
        }
    }

    private fun triggerNewQuestionCapture(preserveCollapsed: Boolean) {
        if (!captureManager.isActive) {
            needsReauth = true
            showError("录屏会话未就绪，请重新授权截屏权限", reauth = true, canReturnResult = false)
            return
        }
        if (isScrollCapturing) {
            abortScrollCapture(restoreOverlays = true)
        }

        hideTextFollowupInput()
        val prevSessionId = currentSessionId
        currentSessionId = null
        currentQuestionText = ""
        lastValidBubbleAnswer = null
        sessionTurns.clear()

        activeRequestIsFollowup = false
        activeFollowupKindLabel = ""
        activeFollowupUserText = ""
        lastFailedFollowupText = null
        lastFailedFollowupHadImage = false
        lastFailedWasScroll = false

        captureSingleCleanFrame(preserveCollapsed = preserveCollapsed) { frame ->
            executeSolveRequest(
                jpegPages = listOf(frame.jpegBytes),
                sessionId = null,
                followupText = null,
                closeSessionId = prevSessionId,
                initialStatus = "正在上传截图 (${frame.jpegBytes.size / 1024} KB)…",
                preserveCollapsed = preserveCollapsed
            )
        }
    }

    private fun triggerScreenshotFollowup(followupText: String?, preserveCollapsed: Boolean) {
        if (!captureManager.isActive) {
            needsReauth = true
            showError("录屏会话未就绪，请重新授权截屏权限", reauth = true, canReturnResult = false)
            return
        }
        if (isScrollCapturing) {
            abortScrollCapture(restoreOverlays = true)
        }
        val sid = currentSessionId
        if (sid.isNullOrBlank()) {
            triggerNewQuestionCapture(preserveCollapsed = preserveCollapsed)
            return
        }

        activeRequestIsFollowup = true
        activeFollowupUserText = followupText.orEmpty()
        activeFollowupKindLabel = if (followupText.isNullOrBlank()) "截屏补充" else "截屏+文字追问"
        lastFailedFollowupText = followupText
        lastFailedFollowupHadImage = true
        lastFailedWasScroll = false

        captureSingleCleanFrame(preserveCollapsed = preserveCollapsed) { frame ->
            executeSolveRequest(
                jpegPages = listOf(frame.jpegBytes),
                sessionId = sid,
                followupText = followupText,
                closeSessionId = null,
                initialStatus = "正在上传补充截图 (${frame.jpegBytes.size / 1024} KB)…",
                preserveCollapsed = preserveCollapsed
            )
        }
    }

    private fun startFollowupTextRequest(followupText: String) {
        val sid = currentSessionId
        if (sid.isNullOrBlank()) {
            Toast.makeText(this, "请先截屏完成首轮答题", Toast.LENGTH_SHORT).show()
            return
        }

        activeRequestIsFollowup = true
        activeFollowupUserText = followupText
        activeFollowupKindLabel = "文字追问"
        lastFailedFollowupText = followupText
        lastFailedFollowupHadImage = false
        lastFailedWasScroll = false

        executeSolveRequest(
            jpegPages = emptyList(),
            sessionId = sid,
            followupText = followupText,
            closeSessionId = null,
            initialStatus = "正在发送文字追问…",
            preserveCollapsed = false
        )
    }

    /**
     * Captures a single clean frame while hiding BOTH main overlay AND Quick Dock.
     * Respects [preserveCollapsed] so Quick Dock taps in collapsed mode never pop open the big card.
     */
    private fun captureSingleCleanFrame(
        preserveCollapsed: Boolean,
        onCaptured: (CapturedFrame) -> Unit
    ) {
        solveJob?.cancel()
        apiClient.cancelCurrent()
        streamBuffer.setLength(0)
        paneModelPicker.visibility = View.GONE

        val root = rootView ?: return
        val dock = quickDockView
        if (!preserveCollapsed) {
            setCollapsed(false)
        }
        updateBubble(BubbleMode.BUSY, "…")

        captureManager.beginCleanCaptureWindow()
        root.visibility = View.INVISIBLE
        if (dock != null && dock.visibility == View.VISIBLE) {
            dock.visibility = View.INVISIBLE
        }

        mainHandler.postDelayed({
            captureManager.finishCaptureFrame { frame ->
                root.visibility = View.VISIBLE
                if (dock != null && prefs.showQuickDock) {
                    dock.visibility = View.VISIBLE
                }
                if (frame == null || frame.jpegBytes.isEmpty()) {
                    showError(
                        "截屏失败（未获取到画面帧），请重试",
                        reauth = false,
                        canReturnResult = activeRequestIsFollowup && sessionTurns.isNotEmpty()
                    )
                    return@finishCaptureFrame
                }
                onCaptured(frame)
            }
        }, 160L)
    }

    // ==================== Scrolling / Multi-Page Capture Controller ====================

    private fun startScrollCaptureFlow(
        isFollowup: Boolean,
        followupText: String?,
        preserveCollapsed: Boolean
    ) {
        if (!captureManager.isActive) {
            needsReauth = true
            showError("录屏会话未就绪，请重新授权截屏权限", reauth = true, canReturnResult = false)
            return
        }
        if (isScrollCapturing) {
            abortScrollCapture(restoreOverlays = true)
        }
        hideTextFollowupInput()
        solveJob?.cancel()
        apiClient.cancelCurrent()
        paneModelPicker.visibility = View.GONE

        val effFollowup = isFollowup && !currentSessionId.isNullOrBlank()
        isScrollCapturing = true
        scrollCaptureRunId += 1
        val runId = scrollCaptureRunId
        scrollPages.clear()
        scrollLastSignature = null
        scrollIsFollowup = effFollowup
        scrollFollowupText = followupText
        scrollPreserveCollapsed = preserveCollapsed
        scrollStopRequested = false
        scrollMaxPagesCurrent = prefs.scrollMaxPages
        scrollBusyFrame = false

        val a11y = SnapQuizScrollService.instance
        scrollAutoMode = (a11y != null)

        // Hide main card & Quick Dock cleanly for unobstructed scrolling & capture
        rootView?.visibility = View.INVISIBLE
        quickDockView?.visibility = View.INVISIBLE
        attachScrollCaptureBar(autoMode = scrollAutoMode)

        if (scrollAutoMode) {
            updateScrollBarText("准备自动滚屏 1/$scrollMaxPagesCurrent…")
            runAutoScrollStep(runId)
        } else {
            Toast.makeText(
                this,
                "手动连截：下滑题目页点「+截一屏」，截完点「✓ 发送」（开启无障碍可自动滚屏）",
                Toast.LENGTH_LONG
            ).show()
            captureManualScrollPage(runId)
        }
    }

    private fun attachScrollCaptureBar(autoMode: Boolean) {
        detachScrollCaptureBar()
        val bar = LayoutInflater.from(this).inflate(R.layout.layout_scroll_capture_bar, null)
        scrollBarView = bar
        tvScrollBarStatus = bar.findViewById(R.id.tvScrollBarStatus)
        btnScrollAddPage = bar.findViewById(R.id.btnScrollAddPage)
        btnScrollFinish = bar.findViewById(R.id.btnScrollFinish)
        val btnCancel = bar.findViewById<View>(R.id.btnScrollCancel)

        if (autoMode) {
            btnScrollAddPage?.visibility = View.GONE
            btnScrollFinish?.text = "⏹ 停止并发送"
        } else {
            btnScrollAddPage?.visibility = View.VISIBLE
            btnScrollFinish?.text = "✓ 发送"
        }

        val capturedRunId = scrollCaptureRunId
        btnScrollAddPage?.setOnClickListener {
            if (!scrollAutoMode && isScrollCapturing && !scrollBusyFrame) {
                captureManualScrollPage(capturedRunId)
            }
        }
        btnScrollFinish?.setOnClickListener {
            if (!isScrollCapturing) return@setOnClickListener
            if (scrollAutoMode) {
                scrollStopRequested = true
                updateScrollBarText("正在收尾发送…")
                if (!scrollBusyFrame && scrollPages.isNotEmpty()) {
                    finishScrollCaptureAndSend()
                }
            } else {
                if (scrollPages.isNotEmpty()) {
                    finishScrollCaptureAndSend()
                } else {
                    Toast.makeText(this, "请至少截取 1 页", Toast.LENGTH_SHORT).show()
                }
            }
        }
        btnCancel.setOnClickListener {
            abortScrollCapture(restoreOverlays = true)
        }

        val dm = resources.displayMetrics
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (72 * dm.density).toInt()
        }
        scrollBarParams = params
        windowManager.addView(bar, params)
    }

    private fun detachScrollCaptureBar() {
        scrollBarView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Throwable) {
            }
        }
        scrollBarView = null
        scrollBarParams = null
        tvScrollBarStatus = null
        btnScrollAddPage = null
        btnScrollFinish = null
    }

    private fun updateScrollBarText(text: String) {
        tvScrollBarStatus?.text = text
    }

    private fun runAutoScrollStep(runId: Int) {
        if (!isScrollCapturing || runId != scrollCaptureRunId) return
        if (scrollStopRequested) {
            finishScrollCaptureAndSend()
            return
        }

        scrollBusyFrame = true
        scrollBarView?.visibility = View.INVISIBLE
        captureManager.beginCleanCaptureWindow()

        mainHandler.postDelayed({
            if (!isScrollCapturing || runId != scrollCaptureRunId) return@postDelayed
            captureManager.finishCaptureFrame(maxEdgePx = 1600, jpegQuality = 82) { frame ->
                if (!isScrollCapturing || runId != scrollCaptureRunId) return@finishCaptureFrame
                scrollBusyFrame = false

                if (frame == null || frame.jpegBytes.isEmpty()) {
                    if (scrollPages.isNotEmpty()) {
                        finishScrollCaptureAndSend()
                    } else {
                        abortScrollCapture(restoreOverlays = true)
                        showError(
                            "滚屏截屏失败（未获取到画面帧），请重试",
                            reauth = false,
                            canReturnResult = scrollIsFollowup && sessionTurns.isNotEmpty()
                        )
                    }
                    return@finishCaptureFrame
                }

                // Bottom-of-page duplicate detection
                val prevSig = scrollLastSignature
                if (prevSig != null && ScreenCaptureManager.isDuplicateFrame(prevSig, frame.centerSignature)) {
                    Toast.makeText(
                        this,
                        "已到达页面底部，共截取 ${scrollPages.size} 页",
                        Toast.LENGTH_SHORT
                    ).show()
                    finishScrollCaptureAndSend()
                    return@finishCaptureFrame
                }

                scrollPages.add(frame.jpegBytes)
                scrollLastSignature = frame.centerSignature
                val count = scrollPages.size

                if (scrollStopRequested || count >= scrollMaxPagesCurrent) {
                    finishScrollCaptureAndSend()
                    return@finishCaptureFrame
                }

                scrollBarView?.visibility = View.VISIBLE
                updateScrollBarText("滚屏中 $count/$scrollMaxPagesCurrent 页")

                val a11y = SnapQuizScrollService.instance
                if (a11y == null) {
                    finishScrollCaptureAndSend()
                    return@finishCaptureFrame
                }

                a11y.performScrollDown { ok ->
                    mainHandler.post {
                        if (!isScrollCapturing || runId != scrollCaptureRunId) return@post
                        if (!ok || scrollStopRequested) {
                            finishScrollCaptureAndSend()
                        } else {
                            // Let page scrolling animation settle before capturing next frame
                            mainHandler.postDelayed({
                                runAutoScrollStep(runId)
                            }, 460L)
                        }
                    }
                }
            }
        }, 160L)
    }

    private fun captureManualScrollPage(runId: Int) {
        if (!isScrollCapturing || runId != scrollCaptureRunId) return
        scrollBusyFrame = true
        scrollBarView?.visibility = View.INVISIBLE
        captureManager.beginCleanCaptureWindow()

        mainHandler.postDelayed({
            if (!isScrollCapturing || runId != scrollCaptureRunId) return@postDelayed
            captureManager.finishCaptureFrame(maxEdgePx = 1600, jpegQuality = 82) { frame ->
                if (!isScrollCapturing || runId != scrollCaptureRunId) return@finishCaptureFrame
                scrollBusyFrame = false
                scrollBarView?.visibility = View.VISIBLE

                if (frame == null || frame.jpegBytes.isEmpty()) {
                    Toast.makeText(this, "抓帧失败，请再点一次「+截一屏」", Toast.LENGTH_SHORT).show()
                    return@finishCaptureFrame
                }

                scrollPages.add(frame.jpegBytes)
                scrollLastSignature = frame.centerSignature
                val count = scrollPages.size
                updateScrollBarText("已截 $count/$scrollMaxPagesCurrent 页")

                if (count >= scrollMaxPagesCurrent) {
                    Toast.makeText(this, "已截满 $count 页，开始发送", Toast.LENGTH_SHORT).show()
                    finishScrollCaptureAndSend()
                }
            }
        }, 160L)
    }

    private fun finishScrollCaptureAndSend() {
        val pages = ArrayList(scrollPages)
        val isFu = scrollIsFollowup
        val fuText = scrollFollowupText
        val preserveCollapsed = scrollPreserveCollapsed

        abortScrollCapture(restoreOverlays = true)

        if (pages.isEmpty()) {
            return
        }

        val totalKb = pages.sumOf { it.size } / 1024
        if (!isFu) {
            val prevSessionId = currentSessionId
            currentSessionId = null
            currentQuestionText = ""
            lastValidBubbleAnswer = null
            sessionTurns.clear()

            activeRequestIsFollowup = false
            activeFollowupKindLabel = ""
            activeFollowupUserText = ""
            lastFailedFollowupText = null
            lastFailedFollowupHadImage = true
            lastFailedWasScroll = true

            executeSolveRequest(
                jpegPages = pages,
                sessionId = null,
                followupText = null,
                closeSessionId = prevSessionId,
                initialStatus = if (pages.size > 1) {
                    "正在上传 ${pages.size} 页滚屏全图 ($totalKb KB)…"
                } else {
                    "正在上传截图 ($totalKb KB)…"
                },
                preserveCollapsed = preserveCollapsed
            )
        } else {
            val sid = currentSessionId
            if (sid.isNullOrBlank()) {
                return
            }
            activeRequestIsFollowup = true
            activeFollowupUserText = fuText.orEmpty()
            activeFollowupKindLabel = when {
                pages.size > 1 && !fuText.isNullOrBlank() -> "文字+滚屏追问(${pages.size}页)"
                pages.size > 1 -> "滚屏补充(${pages.size}页)"
                !fuText.isNullOrBlank() -> "截屏+文字追问"
                else -> "截屏补充"
            }
            lastFailedFollowupText = fuText
            lastFailedFollowupHadImage = true
            lastFailedWasScroll = true

            executeSolveRequest(
                jpegPages = pages,
                sessionId = sid,
                followupText = fuText,
                closeSessionId = null,
                initialStatus = if (pages.size > 1) {
                    "正在上传 ${pages.size} 页滚屏补充截图 ($totalKb KB)…"
                } else {
                    "正在上传补充截图 ($totalKb KB)…"
                },
                preserveCollapsed = preserveCollapsed
            )
        }
    }

    private fun abortScrollCapture(restoreOverlays: Boolean) {
        isScrollCapturing = false
        scrollCaptureRunId += 1
        scrollStopRequested = false
        scrollBusyFrame = false
        scrollPages.clear()
        scrollLastSignature = null
        detachScrollCaptureBar()
        if (restoreOverlays) {
            rootView?.visibility = View.VISIBLE
            quickDockView?.visibility = if (prefs.showQuickDock) View.VISIBLE else View.GONE
        }
    }

    // ==================== Solve Request & State Rendering ====================

    private fun executeSolveRequest(
        jpegPages: List<ByteArray>,
        sessionId: String?,
        followupText: String?,
        closeSessionId: String?,
        initialStatus: String,
        preserveCollapsed: Boolean
    ) {
        solveJob?.cancel()
        apiClient.cancelCurrent()
        paneModelPicker.visibility = View.GONE
        showAnalyzing(initialStatus, preserveCollapsed = preserveCollapsed)

        val url = prefs.serverUrl
        val token = prefs.apiToken
        val model = prefs.modelId
        val bridgeGroup = prefs.bridgeGroupId
        val bridgeMode = prefs.bridgeMode
        val allowTools = prefs.allowTools

        solveJob = serviceScope.launch {
            apiClient.solveBlocking(
                serverUrl = url,
                token = token,
                model = model,
                bridgeGroupId = bridgeGroup,
                bridgeMode = bridgeMode,
                jpegPages = jpegPages,
                sessionId = sessionId,
                followupText = followupText,
                closeSessionId = closeSessionId,
                allowTools = allowTools,
                listener = object : SolveStreamListener {
                    override fun onStatus(stage: String, message: String) {
                        mainHandler.post {
                            if (paneAnalyzing.visibility == View.VISIBLE) {
                                tvStageStatus.text = message
                            }
                        }
                    }

                    override fun onDelta(deltaText: String) {
                        mainHandler.post {
                            streamBuffer.append(deltaText)
                            svStreamPreview.visibility = View.VISIBLE
                            tvStreamPreview.text = streamBuffer.toString()
                            svStreamPreview.post { svStreamPreview.fullScroll(ScrollView.FOCUS_DOWN) }
                        }
                    }

                    override fun onDone(result: SolveResult) {
                        mainHandler.post {
                            handleSolveDone(result)
                        }
                    }

                    override fun onError(message: String) {
                        mainHandler.post {
                            showError(
                                message,
                                reauth = false,
                                canReturnResult = activeRequestIsFollowup && sessionTurns.isNotEmpty()
                            )
                        }
                    }
                }
            )
        }
    }

    private fun cancelSolve() {
        solveJob?.cancel()
        apiClient.cancelCurrent()
        if (activeRequestIsFollowup && sessionTurns.isNotEmpty()) {
            restoreResultPane()
        } else {
            showIdle()
        }
    }

    private fun showIdle() {
        hideTextFollowupInput()
        updateBubble(BubbleMode.IDLE, "题")
        paneIdle.visibility = View.VISIBLE
        paneAnalyzing.visibility = View.GONE
        paneResult.visibility = View.GONE
        paneError.visibility = View.GONE
    }

    private fun showAnalyzing(initialStatus: String, preserveCollapsed: Boolean) {
        hideTextFollowupInput()
        if (!preserveCollapsed) {
            setCollapsed(false)
        }
        streamBuffer.setLength(0)
        updateBubble(BubbleMode.BUSY, "…")
        tvStageStatus.text = initialStatus
        tvStreamPreview.text = ""
        svStreamPreview.visibility = View.GONE
        paneIdle.visibility = View.GONE
        paneAnalyzing.visibility = View.VISIBLE
        paneResult.visibility = View.GONE
        paneError.visibility = View.GONE
    }

    private fun handleSolveDone(res: SolveResult) {
        if (res.sessionId.isNotBlank()) {
            currentSessionId = res.sessionId
        }
        val isFollowup = res.isFollowup && sessionTurns.isNotEmpty()
        if (!isFollowup) {
            sessionTurns.clear()
            currentQuestionText = res.question
        } else if (res.question.isNotBlank()) {
            currentQuestionText = if (currentQuestionText.isBlank()) {
                res.question
            } else {
                "$currentQuestionText\n\n[补充题干]\n${res.question}"
            }
        }

        val turnIdx = if (isFollowup) sessionTurns.size + 1 else 1
        sessionTurns.add(
            TurnRecord(
                turnIndex = turnIdx,
                kindLabel = if (isFollowup) activeFollowupKindLabel.ifBlank { "追问" } else "首轮",
                userText = if (isFollowup) activeFollowupUserText else "",
                model = res.model,
                question = res.question,
                answer = res.answer,
                explanation = res.explanation,
                rawText = res.rawText,
                durationSeconds = res.durationSeconds,
                warmHit = res.warmHit,
                toolCallsUsed = res.toolCallsUsed
            )
        )

        renderResult(res.bridge, scrollToBottom = isFollowup)
    }

    private fun restoreResultPane() {
        if (sessionTurns.isEmpty()) {
            showIdle()
            return
        }
        val bubble = lastValidBubbleAnswer
        if (bubble != null) {
            updateBubble(BubbleMode.ANSWER_GREEN, bubble)
        } else {
            updateBubble(BubbleMode.IDLE, "题")
        }
        paneIdle.visibility = View.GONE
        paneAnalyzing.visibility = View.GONE
        paneResult.visibility = View.VISIBLE
        paneError.visibility = View.GONE
    }

    private fun renderResult(bridge: BridgeInfo?, scrollToBottom: Boolean) {
        val latest = sessionTurns.lastOrNull() ?: return
        tvFloatModel.text = "${prefs.shortLabelFor(latest.model)} ▾"

        val warmTag = if (latest.warmHit) "⚡" else ""
        val toolTag = if (latest.toolCallsUsed > 0) " · 🛠${latest.toolCallsUsed}" else ""
        tvDuration.text = String.format(Locale.US, "%s%.1fs%s", warmTag, latest.durationSeconds, toolTag)

        if (sessionTurns.size > 1) {
            tvTurnBadge.text = "追问${sessionTurns.size - 1}"
            tvTurnBadge.visibility = View.VISIBLE
        } else {
            tvTurnBadge.visibility = View.GONE
        }

        tvAnswer.text = latest.answer.ifBlank { "（详见解析）" }
        tvExplanation.text = buildCombinedExplanationText()

        // Update collapsed bubble to GREEN with the extracted answer option
        val bubbleAns = extractBubbleAnswer(latest.answer)
        if (bubbleAns != null) {
            lastValidBubbleAnswer = bubbleAns
            updateBubble(BubbleMode.ANSWER_GREEN, bubbleAns)
        } else if (lastValidBubbleAnswer != null) {
            updateBubble(BubbleMode.ANSWER_GREEN, lastValidBubbleAnswer!!)
        } else {
            updateBubble(BubbleMode.IDLE, "?")
        }

        if (currentQuestionText.isNotBlank()) {
            tvQuestionText.text = currentQuestionText
            tvQuestionText.visibility = View.GONE
            btnToggleQuestion.text = "▸ 查看已记录的题干"
            btnToggleQuestion.visibility = View.VISIBLE
        } else {
            tvQuestionText.visibility = View.GONE
            btnToggleQuestion.visibility = View.GONE
        }

        tvBridgeStatus.text = when {
            bridge == null -> "Bridge：未返回归档信息"
            bridge.ok -> {
                val noPart = if (bridge.questionNo > 0) "第${bridge.questionNo}题" else ""
                val fuPart = if (sessionTurns.size > 1) " · 含${sessionTurns.size - 1}次追问" else ""
                "✓ 已同步 logai Bridge: ${bridge.ref} ($noPart$fuPart)"
            }
            else -> "⚠ Bridge 归档失败（服务端已本地留档）: ${bridge.error}"
        }

        svExplanation.post {
            if (scrollToBottom) {
                svExplanation.fullScroll(ScrollView.FOCUS_DOWN)
            } else {
                svExplanation.scrollTo(0, 0)
            }
        }
        paneIdle.visibility = View.GONE
        paneAnalyzing.visibility = View.GONE
        paneResult.visibility = View.VISIBLE
        paneError.visibility = View.GONE
    }

    private fun buildCombinedExplanationText(): String {
        if (sessionTurns.isEmpty()) return ""
        val sb = StringBuilder()
        sessionTurns.forEachIndexed { idx, turn ->
            val body = turn.explanation.ifBlank { turn.rawText }
            if (idx == 0) {
                sb.append(body)
            } else {
                sb.append("\n\n──────────────\n")
                sb.append("▸ 追问 $idx（${turn.kindLabel} · ${prefs.shortLabelFor(turn.model)}）\n")
                if (turn.userText.isNotBlank()) {
                    sb.append("问：${turn.userText}\n")
                }
                if (turn.answer.isNotBlank()) {
                    sb.append("答：${turn.answer}\n")
                }
                sb.append(body)
            }
        }
        return sb.toString()
    }

    private fun showError(msg: String, reauth: Boolean, canReturnResult: Boolean) {
        hideTextFollowupInput()
        updateBubble(BubbleMode.IDLE, "!")
        tvErrorMsg.text = msg
        btnErrorBack.text = if (canReturnResult) "返回原题" else "返回"
        btnErrorRetry.text = when {
            reauth -> "重新授权截屏"
            canReturnResult -> "重试追问"
            else -> "重试截屏答题"
        }
        paneIdle.visibility = View.GONE
        paneAnalyzing.visibility = View.GONE
        paneResult.visibility = View.GONE
        paneError.visibility = View.VISIBLE
    }

    private fun setTemporarilyHiddenInternal(hidden: Boolean) {
        mainHandler.post {
            if (isScrollCapturing) return@post
            rootView?.visibility = if (hidden) View.GONE else View.VISIBLE
            quickDockView?.visibility = if (hidden || !prefs.showQuickDock) View.GONE else View.VISIBLE
        }
    }

    private fun refreshQuickDockInternal(show: Boolean) {
        mainHandler.post {
            updateQuickDockUi(show)
        }
    }

    override fun onDestroy() {
        isRunning = false
        if (activeInstance === this) {
            activeInstance = null
        }
        val sidToClose = currentSessionId
        if (!sidToClose.isNullOrBlank()) {
            val url = prefs.serverUrl
            val token = prefs.apiToken
            Thread {
                apiClient.closeSession(url, token, sidToClose)
            }.start()
        }
        abortScrollCapture(restoreOverlays = false)
        hideTextFollowupInput()
        solveJob?.cancel()
        apiClient.cancelCurrent()
        serviceScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        captureManager.destroy()
        quickDockView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Throwable) {
            }
        }
        quickDockView = null
        rootView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Throwable) {
            }
        }
        rootView = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.snapquiz.app.ACTION_START"
        const val ACTION_STOP = "com.snapquiz.app.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "snapquiz_overlay_channel"
        private const val NOTIF_ID = 1001

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        private var activeInstance: FloatingQuizService? = null

        fun setOverlayTemporarilyHidden(hidden: Boolean) {
            activeInstance?.setTemporarilyHiddenInternal(hidden)
        }

        fun refreshQuickDockVisibility(show: Boolean) {
            activeInstance?.refreshQuickDockInternal(show)
        }

        private val PREFIX_STRIP_RE = Regex("^(?:答案|正确答案|最终答案|选|选择|选项)\\s*[:：为是]?\\s*")
        private val MULTI_CHOICE_RE = Regex("^([A-H])(?:\\s*[,，、/\\s]+([A-H])){1,5}(?:\\b|[.。、\\s]|$)")
        private val COMPACT_CHOICE_RE = Regex("^([A-H]{1,6})(?:\\s*$|\\s*[.。、:：)）\\s])")

        /**
         * Extracts a concise answer option for the collapsed green floating bubble.
         * Returns null when no valid question was recognized.
         */
        fun extractBubbleAnswer(rawAnswer: String): String? {
            val trimmed = rawAnswer.trim()
            if (trimmed.isEmpty() || trimmed.contains("未识别到有效题目") || trimmed.contains("无法辨认")) {
                return null
            }
            val firstLine = trimmed.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                ?: return null

            val cleaned = PREFIX_STRIP_RE.replace(firstLine, "").trim()

            // True / False questions
            when {
                cleaned.startsWith("正确") || cleaned == "对" || cleaned == "√" ||
                    cleaned.equals("true", ignoreCase = true) || cleaned == "T" -> return "对"
                cleaned.startsWith("错误") || cleaned == "错" || cleaned == "×" ||
                    cleaned.equals("false", ignoreCase = true) || cleaned == "F" -> return "错"
            }

            // Multiple-choice separated by commas/spaces: e.g. "A、C、D" -> "ACD"
            MULTI_CHOICE_RE.find(cleaned)?.let { m ->
                val letters = m.value.filter { it in 'A'..'H' }
                if (letters.isNotEmpty()) return letters
            }

            // Single or compact choice: e.g. "C. -1" -> "C", "ACD" -> "ACD", "B" -> "B"
            COMPACT_CHOICE_RE.find(cleaned)?.let { m ->
                val letters = m.groupValues[1]
                if (letters.isNotEmpty()) return letters
            }

            // Short numeric/fill-in answer
            val compact = cleaned.replace(" ", "")
            return if (compact.length <= 5) {
                compact
            } else {
                compact.take(4) + "…"
            }
        }
    }
}
