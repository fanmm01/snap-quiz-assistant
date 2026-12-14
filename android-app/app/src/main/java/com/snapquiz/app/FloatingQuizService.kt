package com.snapquiz.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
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
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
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
        val toolCallsUsed: Int,
        val createdAt: Long = System.currentTimeMillis()
    )

    private data class ScheduledTap(
        val target: TapTarget,
        val delayBeforeMs: Long,
        val showCountdown: Boolean,
        val isNextButton: Boolean,
        val targetPage: Int = 1
    )

    private data class SolveRequestContext(
        val requestId: Long,
        val isFollowup: Boolean,
        val parentSessionId: String?,
        val parentHistoryRecordId: Long,
        val parentBaseFollowupCount: Int,
        val parentQuestionText: String,
        val parentTurnsSnapshot: List<TurnRecord>,
        val followupKindLabel: String,
        val followupUserText: String,
        val firstImageJpeg: ByteArray?,
        val usedUnifiedModelId: String,
        val modelShortLabel: String,
        val isAutoMode: Boolean,
        val allowBgContinue: Boolean,
        val route: SolveRoute,
        val handle: RequestHandle = RequestHandle(),
        var job: Job? = null,
        var softTimeoutRunnable: Runnable? = null,
        var serverTaskId: String? = null,
        var hasSoftTimedOut: Boolean = false,
        var softTimeoutElapsedSec: Int = 150,
        var detachedToBackground: Boolean = false,
        var finished: Boolean = false,
        var persistedToHistory: Boolean = false
    )

    private enum class BubbleMode { IDLE, BUSY, ANSWER_GREEN }
    private enum class TextAttachMode { NONE, SINGLE, CROP, SCROLL }

    private lateinit var prefs: Prefs
    private lateinit var windowManager: WindowManager
    private lateinit var captureManager: ScreenCaptureManager
    private lateinit var historyStore: QuizHistoryStore
    private val apiClient = ApiClient()
    private val directClient = DirectApiClient()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var nextSolveRequestId = 0L
    private var foregroundCtx: SolveRequestContext? = null
    private val backgroundContexts = LinkedHashMap<Long, SolveRequestContext>()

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

    // Transient Full-Auto Pilot Bar & Tap Marker
    private var autoPilotBarView: View? = null
    private var autoPilotBarParams: WindowManager.LayoutParams? = null
    private var tvAutoPilotStatus: TextView? = null
    private var btnAutoPauseResume: TextView? = null
    private var tapMarkerView: View? = null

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
    private lateinit var btnJumpSection: TextView
    private lateinit var btnToggleExpandCard: TextView
    private lateinit var svResultBody: MaxHeightScrollView
    private lateinit var boxAnswer: View
    private lateinit var boxExplanation: View
    private lateinit var tvAnswer: TextView
    private lateinit var tvExplanation: TextView
    private lateinit var btnToggleQuestion: TextView
    private lateinit var tvQuestionText: TextView
    private lateinit var tvBridgeStatus: TextView

    private lateinit var paneTextFollowup: View
    private lateinit var etFollowupInput: EditText
    private lateinit var btnAttachNone: TextView
    private lateinit var btnAttachSingle: TextView
    private lateinit var btnAttachCrop: TextView
    private lateinit var btnAttachScroll: TextView
    private var textAttachMode: TextAttachMode = TextAttachMode.NONE

    private lateinit var svErrorMsg: MaxHeightScrollView
    private lateinit var tvErrorMsg: TextView
    private lateinit var btnErrorBack: Button
    private lateinit var btnErrorRetry: Button

    private var isCollapsed = false
    private var needsReauth = false
    private var isInputFocused = false
    private var isCardExpandedMode = false
    private var savedYBeforeInput: Int? = null
    private var savedBubbleYBeforeExpand: Int? = null
    private var userDraggedExpandedCard = false
    private var isClampingOverlay = false
    private var clampOverlayScheduled = false
    private val streamBuffer = StringBuilder()
    private var lastStreamFlushUptimeMs = 0L
    private var pendingStreamFlushRunnable: Runnable? = null
    private val clampOverlayRunnable = Runnable {
        clampOverlayScheduled = false
        clampOverlayWithinScreenNow()
    }

    // Active question multi-turn session & local history tracking
    private var currentSessionId: String? = null
    private var currentHistoryContext: String? = null
    private var loadedHistoryBaseFollowupCount: Int = 0
    private var currentHistoryRecordId: Long = -1L
    private var lastRequestFirstImage: ByteArray? = null
    private var lastCapturedImgWidth: Int = 0
    private var lastCapturedImgHeight: Int = 0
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
    private var lastFailedWasCrop: Boolean = false

    // Region / Partial Crop overlay state
    private var isRegionCropping = false
    private var regionCropRunId = 0
    private var regionCropOverlayView: OverlayRootLayout? = null
    private var regionCropBitmap: Bitmap? = null
    private var regionCropIsFollowup = false
    private var regionCropFollowupText: String? = null
    private var regionCropPreserveCollapsed = false

    // Scroll / Multi-page capture state
    private var isScrollCapturing = false
    private var scrollCaptureRunId = 0
    private val scrollPages = ArrayList<ByteArray>()
    private var scrollLastFingerprint: PageFingerprint? = null
    private var scrollIsFollowup = false
    private var scrollFollowupText: String? = null
    private var scrollPreserveCollapsed = false
    private var scrollAutoMode = false
    private var scrollStopRequested = false
    private var scrollMaxPagesCurrent = 4
    private var scrollBusyFrame = false

    // Full-Auto Pilot state
    private var isAutoPilotRunning = false
    private var isAutoPilotPaused = false
    private var autoPilotRunId = 0
    private var autoQuestionsCompleted = 0
    private var autoPrimaryUnifiedModelId: String = ""
    private var autoActiveUnifiedModelId: String = ""
    private var lastCompletedAutoFps: List<PageFingerprint> = emptyList()
    private var lastCompletedAutoQuestionNorm: String = ""
    private var currentAutoPages: List<CapturedFrame> = emptyList()
    private var currentAutoDisplayedPage: Int = 1
    private var currentAutoPageShiftPx: Float = 0f
    private var currentAutoQuestionNorm: String = ""
    private var currentAutoFrameDiff: FrameDiff? = null
    private var expectingAutoPageTurn = false
    private var autoConsecutiveErrors = 0
    private var pendingAutoResumeAction: (() -> Unit)? = null

    // v1.5.5: Immediately wake sleeping background pollers when user turns on / unlocks the screen
    private var screenWakeReceiverRegistered = false
    private val screenWakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_USER_PRESENT) {
                mainHandler.post { wakeAllPollingHandles() }
            }
        }
    }

    private fun wakeAllPollingHandles() {
        foregroundCtx?.handle?.wakePoll()
        for (bg in backgroundContexts.values) {
            bg.handle.wakePoll()
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        activeInstance = this
        prefs = Prefs(this)
        historyStore = QuizHistoryStore(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(this, screenWakeReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            screenWakeReceiverRegistered = true
        } catch (_: Throwable) {
            screenWakeReceiverRegistered = false
        }
        captureManager = ScreenCaptureManager(this) {
            needsReauth = true
            stopAutoPilot(reason = null, restoreOverlays = true)
            abortScrollCapture(restoreOverlays = true)
            abortRegionCrop(restoreOverlays = true)
            releaseForegroundForNewAction(forceCancelEvenIfTimedOut = false)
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
        applyQuickDockItems()
        refreshModelBadgeAndChips()
        showIdle()

        // Silently sync server model catalog (ensures Codex/Claude models are known for fallback) & warmup
        if (prefs.isSelfHostedConfigured()) {
            if (prefs.getModels().none { it.id.startsWith("codex:") }) {
                triggerBackgroundModelSync()
            }
            val initRoute = prefs.resolveRoute()
            if (initRoute is SolveRoute.SelfHosted) {
                triggerBackgroundWarmup(initRoute.serverModelId)
            }
        }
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

    private fun releaseForegroundForNewAction(forceCancelEvenIfTimedOut: Boolean = false) {
        val cur = foregroundCtx ?: return
        foregroundCtx = null
        if (!forceCancelEvenIfTimedOut && cur.allowBgContinue && cur.hasSoftTimedOut && !cur.finished) {
            // Detach timed-out task to finish quietly in background and write full history
            cur.detachedToBackground = true
            backgroundContexts[cur.requestId] = cur
            return
        }
        cur.softTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        cur.softTimeoutRunnable = null
        cur.finished = true
        cur.handle.cancel()
        cur.job?.cancel()
    }

    private fun cancelAllPendingSolves() {
        releaseForegroundForNewAction(forceCancelEvenIfTimedOut = true)
        val bgs = ArrayList(backgroundContexts.values)
        backgroundContexts.clear()
        for (bg in bgs) {
            bg.softTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            bg.softTimeoutRunnable = null
            bg.finished = true
            bg.handle.cancel()
            bg.job?.cancel()
        }
        apiClient.cancelCurrent()
        directClient.cancelCurrent()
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
        btnJumpSection = view.findViewById(R.id.btnJumpSection)
        btnToggleExpandCard = view.findViewById(R.id.btnToggleExpandCard)
        svResultBody = view.findViewById(R.id.svResultBody)
        boxAnswer = view.findViewById(R.id.boxAnswer)
        boxExplanation = view.findViewById(R.id.boxExplanation)
        tvAnswer = view.findViewById(R.id.tvAnswer)
        tvExplanation = view.findViewById(R.id.tvExplanation)
        btnToggleQuestion = view.findViewById(R.id.btnToggleQuestion)
        tvQuestionText = view.findViewById(R.id.tvQuestionText)
        tvBridgeStatus = view.findViewById(R.id.tvBridgeStatus)

        paneTextFollowup = view.findViewById(R.id.paneTextFollowup)
        etFollowupInput = view.findViewById(R.id.etFollowupInput)
        btnAttachNone = view.findViewById(R.id.btnAttachNone)
        btnAttachSingle = view.findViewById(R.id.btnAttachSingle)
        btnAttachCrop = view.findViewById(R.id.btnAttachCrop)
        btnAttachScroll = view.findViewById(R.id.btnAttachScroll)

        svErrorMsg = view.findViewById(R.id.svErrorMsg)
        tvErrorMsg = view.findViewById(R.id.tvErrorMsg)
        btnErrorBack = view.findViewById(R.id.btnErrorBack)
        btnErrorRetry = view.findViewById(R.id.btnErrorRetry)

        // Quick jump between 【答案】 and 【解析】 inside unified svResultBody
        btnJumpSection.setOnClickListener {
            val threshold = (boxExplanation.top - (24 * resources.displayMetrics.density).toInt()).coerceAtLeast(16)
            if (svResultBody.scrollY >= threshold) {
                svResultBody.smoothScrollTo(0, 0)
            } else {
                svResultBody.smoothScrollTo(0, boxExplanation.top)
            }
        }
        svResultBody.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            updateJumpSectionPill(scrollY)
        }

        // Toggle standard (~46% height) vs expanded reading (~68% height) mode
        btnToggleExpandCard.setOnClickListener {
            isCardExpandedMode = !isCardExpandedMode
            updateExpandCardToggleUi()
            applyAdaptiveLayoutBounds()
            svResultBody.post { updateJumpSectionPill(svResultBody.scrollY) }
            scheduleClampOverlayWithinScreen()
        }
        updateExpandCardToggleUi()

        // Model pill click toggles inline model picker bar
        tvFloatModel.setOnClickListener {
            val showing = paneModelPicker.visibility == View.VISIBLE
            if (showing) {
                paneModelPicker.visibility = View.GONE
            } else {
                refreshModelBadgeAndChips()
                paneModelPicker.visibility = View.VISIBLE
            }
            applyAdaptiveLayoutBounds()
            scheduleClampOverlayWithinScreen()
        }

        // Open History Viewer directly from overlay header
        view.findViewById<View>(R.id.btnOpenHistory).setOnClickListener {
            hideTextFollowupInput()
            try {
                val i = Intent(this, HistoryActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(HistoryActivity.EXTRA_FROM_OVERLAY, true)
                }
                startActivity(i)
            } catch (_: Throwable) {
                Toast.makeText(this, "无法打开历史记录页面", Toast.LENGTH_SHORT).show()
            }
        }

        // Toggle Quick-Action Floating Dock right from header
        btnToggleDock.setOnClickListener {
            val next = !prefs.showQuickDock
            prefs.showQuickDock = next
            applyQuickDockItems()
            Toast.makeText(
                this,
                if (next) "已开启快捷副浮条（可在主页自定义显示按钮）" else "已隐藏快捷副浮条",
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

        // Follow-up controls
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
        view.findViewById<View>(R.id.btnCropFollowup).setOnClickListener {
            hideTextFollowupInput()
            startRegionCropFlow(isFollowup = true, followupText = null, preserveCollapsed = false)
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
        btnAttachCrop.setOnClickListener { selectTextAttachMode(TextAttachMode.CROP) }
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
        view.findViewById<View>(R.id.btnStartCropSolve).setOnClickListener {
            startRegionCropFlow(isFollowup = false, followupText = null, preserveCollapsed = false)
        }
        view.findViewById<View>(R.id.btnStartScrollSolve).setOnClickListener {
            startScrollCaptureFlow(isFollowup = false, followupText = null, preserveCollapsed = false)
        }
        view.findViewById<View>(R.id.btnStartAutoMode).setOnClickListener {
            startAutoPilot()
        }
        view.findViewById<View>(R.id.btnResultAutoMode).setOnClickListener {
            startAutoPilot()
        }
        view.findViewById<View>(R.id.btnResultCropSolve).setOnClickListener {
            startRegionCropFlow(isFollowup = false, followupText = null, preserveCollapsed = false)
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
            } else if (lastFailedWasCrop) {
                startRegionCropFlow(
                    isFollowup = activeRequestIsFollowup && hasFollowupContext(),
                    followupText = lastFailedFollowupText,
                    preserveCollapsed = false
                )
            } else if (lastFailedWasScroll) {
                startScrollCaptureFlow(
                    isFollowup = activeRequestIsFollowup && hasFollowupContext(),
                    followupText = lastFailedFollowupText,
                    preserveCollapsed = false
                )
            } else if (activeRequestIsFollowup && hasFollowupContext()) {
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
                svResultBody.post {
                    svResultBody.smoothScrollTo(0, boxExplanation.top + btnToggleQuestion.top)
                }
            }
            svResultBody.post { updateJumpSectionPill(svResultBody.scrollY) }
            scheduleClampOverlayWithinScreen()
        }

        // Dragging for header bar and mini bubble
        attachDragHandler(headerBar, isExpandedCardHandle = true, onClick = null)
        attachDragHandler(bubbleContainer, isExpandedCardHandle = false, onClick = { setCollapsed(false) })

        cardContainer.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            val newH = bottom - top
            val oldH = oldBottom - oldTop
            if (!isCollapsed && newH > 0 && newH != oldH) {
                scheduleClampOverlayWithinScreen()
                if (paneResult.visibility == View.VISIBLE) {
                    svResultBody.post { updateJumpSectionPill(svResultBody.scrollY) }
                }
            }
        }

        val dm = resources.displayMetrics
        val cardWidthPx = OverlayLayoutBudget.computeCardWidthPx(dm.widthPixels, dm.density)
        cardContainer.layoutParams = cardContainer.layoutParams.apply {
            width = cardWidthPx
        }
        applyAdaptiveLayoutBounds()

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
        val btnDockCrop = dock.findViewById<View>(R.id.btnDockCrop)
        val btnDockSupp = dock.findViewById<View>(R.id.btnDockSupplement)
        val btnDockScroll = dock.findViewById<View>(R.id.btnDockScroll)
        val btnDockAuto = dock.findViewById<View>(R.id.btnDockAuto)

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
            target = btnDockCrop,
            onClick = {
                startRegionCropFlow(
                    isFollowup = false,
                    followupText = null,
                    preserveCollapsed = isCollapsed
                )
            },
            onLongPress = {
                startRegionCropFlow(
                    isFollowup = true,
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
        attachDockInteractiveTouch(
            target = btnDockScroll,
            onClick = {
                startScrollCaptureFlow(
                    isFollowup = false,
                    followupText = null,
                    preserveCollapsed = isCollapsed
                )
            },
            onLongPress = {
                startScrollCaptureFlow(
                    isFollowup = true,
                    followupText = null,
                    preserveCollapsed = isCollapsed
                )
            }
        )
        attachDockInteractiveTouch(
            target = btnDockAuto,
            onClick = { startAutoPilot() },
            onLongPress = {
                try {
                    val i = Intent(this, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    startActivity(i)
                } catch (_: Throwable) {
                }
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

    private fun applyQuickDockItems() {
        val showMaster = prefs.showQuickDock
        val hasAny = prefs.quickDockVisibleCount() > 0
        if (::btnToggleDock.isInitialized) {
            btnToggleDock.setBackgroundResource(
                if (showMaster && hasAny) R.drawable.bg_pill_model_active else R.drawable.bg_btn_secondary
            )
            btnToggleDock.alpha = if (showMaster && hasAny) 1.0f else 0.55f
        }
        val dock = quickDockView ?: return
        val items = listOf(
            dock.findViewById<View>(R.id.btnDockNext) to prefs.dockShowNext,
            dock.findViewById<View>(R.id.btnDockCrop) to prefs.dockShowCrop,
            dock.findViewById<View>(R.id.btnDockSupplement) to prefs.dockShowSupp,
            dock.findViewById<View>(R.id.btnDockScroll) to prefs.dockShowScroll,
            dock.findViewById<View>(R.id.btnDockAuto) to prefs.dockShowAuto
        )
        val gapPx = (6 * resources.displayMetrics.density).toInt()
        var firstVisible = true
        for ((v, enabled) in items) {
            v.visibility = if (enabled) View.VISIBLE else View.GONE
            if (enabled) {
                val lp = v.layoutParams as? ViewGroup.MarginLayoutParams
                if (lp != null) {
                    lp.topMargin = if (firstVisible) 0 else gapPx
                    v.layoutParams = lp
                }
                firstVisible = false
            }
        }
        if (!isScrollCapturing && !isAutoPilotRunning && !isRegionCropping) {
            dock.visibility = if (showMaster && hasAny) View.VISIBLE else View.GONE
        }
        quickDockParams?.let { p ->
            val dm = resources.displayMetrics
            val estHeight = ((prefs.quickDockVisibleCount() * 46) + 20) * dm.density
            val maxY = (dm.heightPixels - estHeight.toInt()).coerceAtLeast(0)
            if (p.y > maxY) {
                p.y = maxY
                try {
                    windowManager.updateViewLayout(dock, p)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun selectTextAttachMode(mode: TextAttachMode) {
        textAttachMode = mode
        val pairs = listOf(
            btnAttachNone to TextAttachMode.NONE,
            btnAttachSingle to TextAttachMode.SINGLE,
            btnAttachCrop to TextAttachMode.CROP,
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
        val payloadId = TextSelectPayloadHolder.put(
            answer = ans,
            explanation = exp,
            question = q,
            focusSection = focusSection
        )
        try {
            val intent = Intent(this, TextSelectActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(TextSelectActivity.EXTRA_PAYLOAD_ID, payloadId)
                putExtra(TextSelectActivity.EXTRA_FOCUS_SECTION, focusSection)
                putExtra(TextSelectActivity.EXTRA_ANSWER, TextSelectPayloadHolder.buildSafeIntentFallback(ans))
                putExtra(TextSelectActivity.EXTRA_EXPLANATION, TextSelectPayloadHolder.buildSafeIntentFallback(exp))
                putExtra(TextSelectActivity.EXTRA_QUESTION, TextSelectPayloadHolder.buildSafeIntentFallback(q))
            }
            startActivity(intent)
        } catch (e: Throwable) {
            copyToClipboard("SnapQuiz 解答", "【答案】\n$ans\n\n【解析】\n$exp")
            Toast.makeText(this, "已直接复制完整答案与解析到剪贴板", Toast.LENGTH_SHORT).show()
        }
    }

    private fun hasFollowupContext(): Boolean =
        !currentSessionId.isNullOrBlank() || !currentHistoryContext.isNullOrBlank()

    private fun showTextFollowupInput() {
        if (!hasFollowupContext()) {
            Toast.makeText(this, "请先完成当前题目的首次截屏答题，或从历史记录载入题目", Toast.LENGTH_SHORT).show()
            return
        }
        paneModelPicker.visibility = View.GONE
        paneTextFollowup.visibility = View.VISIBLE
        applyAdaptiveLayoutBounds()
        setOverlayFocusable(true)
        scheduleClampOverlayWithinScreen()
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
        if (::svResultBody.isInitialized) {
            applyAdaptiveLayoutBounds()
            scheduleClampOverlayWithinScreen()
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
            Toast.makeText(this, "请输入追问内容，或选择附带单屏/框选/滚屏截图", Toast.LENGTH_SHORT).show()
            return
        }
        etFollowupInput.setText("")
        selectTextAttachMode(TextAttachMode.NONE)
        hideTextFollowupInput()

        when (mode) {
            TextAttachMode.NONE -> startFollowupTextRequest(text)
            TextAttachMode.SINGLE -> triggerScreenshotFollowup(text.ifBlank { null }, preserveCollapsed = false)
            TextAttachMode.CROP -> startRegionCropFlow(
                isFollowup = true,
                followupText = text.ifBlank { null },
                preserveCollapsed = false
            )
            TextAttachMode.SCROLL -> startScrollCaptureFlow(
                isFollowup = true,
                followupText = text.ifBlank { null },
                preserveCollapsed = false
            )
        }
    }

    private fun refreshModelBadgeAndChips() {
        val currentId = prefs.getActiveModelId()
        val shortLabel = prefs.activeShortLabelFor(currentId)
        tvFloatModel.text = "$shortLabel ▾"

        val activeModels = prefs.getActiveModels()
        if (activeModels.isEmpty()) return
        val groups = activeModels.groupBy { it.family }
        val selected = groups.entries.firstOrNull { (_, options) -> options.any { it.id == currentId } }
        showModelGroup(groups, selected?.key ?: groups.keys.first())
    }

    private fun showModelGroup(groups: Map<String, List<ModelOption>>, family: String) {
        modelChipRow.removeAllViews()
        effortChipRow.removeAllViews()
        val currentId = prefs.getActiveModelId()
        for ((name, options) in groups) {
            addChip(modelChipRow, name, name == family) {
                if (options.size == 1 && (options.first().effort == null || options.first().isCustom)) {
                    selectModel(options.first())
                } else {
                    showModelGroup(groups, name)
                }
            }
        }
        val groupOpts = groups.getValue(family)
        val hasEfforts = groupOpts.size > 1 || (groupOpts.firstOrNull()?.let { it.effort != null && !it.isCustom } == true)
        (effortChipRow.parent as View).visibility = if (hasEfforts) View.VISIBLE else View.GONE
        if (hasEfforts) {
            for (opt in groupOpts) {
                addChip(effortChipRow, opt.effort ?: opt.shortLabel, opt.id == currentId) {
                    selectModel(opt)
                }
            }
            if (groupOpts.none { it.id == currentId }) {
                (effortChipRow.parent as View).scrollTo(0, 0)
            }
        }
    }

    private fun selectModel(opt: ModelOption) {
        if (prefs.selectedUnifiedModelId != opt.id) {
            prefs.selectedUnifiedModelId = opt.id
            if (isAutoPilotRunning) {
                autoPrimaryUnifiedModelId = opt.id
                autoActiveUnifiedModelId = opt.id
            }
            refreshModelBadgeAndChips()
            val route = prefs.resolveRoute(opt.id)
            if (route is SolveRoute.SelfHosted) {
                triggerBackgroundWarmup(route.serverModelId)
            }
            Toast.makeText(this, "已切换模型：${prefs.activeShortLabelFor(opt.id)}", Toast.LENGTH_SHORT).show()
        }
        paneModelPicker.visibility = View.GONE
        applyAdaptiveLayoutBounds()
        scheduleClampOverlayWithinScreen()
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

    private fun triggerBackgroundModelSync() {
        val url = prefs.serverUrl
        val token = prefs.apiToken
        serviceScope.launch {
            val res = apiClient.testConnection(url, token)
            if (res.ok && res.models.isNotEmpty()) {
                prefs.saveModels(res.models)
                mainHandler.post { refreshModelBadgeAndChips() }
            }
        }
    }

    private fun attachDragHandler(target: View, isExpandedCardHandle: Boolean, onClick: (() -> Unit)?) {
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
                        if (isExpandedCardHandle) {
                            userDraggedExpandedCard = true
                            savedBubbleYBeforeExpand = null
                        }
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

    private fun updateExpandCardToggleUi() {
        if (!::btnToggleExpandCard.isInitialized) return
        if (isCardExpandedMode) {
            btnToggleExpandCard.text = "⤡ 标准"
            btnToggleExpandCard.setBackgroundResource(R.drawable.bg_pill_model_active)
            btnToggleExpandCard.setTextColor(0xFFFFFFFF.toInt())
        } else {
            btnToggleExpandCard.text = "⤢ 放大"
            btnToggleExpandCard.setBackgroundResource(R.drawable.bg_pill_model_item)
            btnToggleExpandCard.setTextColor(0xFFCBD5E1.toInt())
        }
    }

    private fun applyAdaptiveLayoutBounds() {
        if (!::cardContainer.isInitialized || !::svResultBody.isInitialized) return
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val density = dm.density

        val targetCardWidth = OverlayLayoutBudget.computeCardWidthPx(screenW, density)
        val lp = cardContainer.layoutParams
        if (lp != null && lp.width != targetCardWidth) {
            lp.width = targetCardWidth
            cardContainer.layoutParams = lp
        }

        val modelPickerOpen = ::paneModelPicker.isInitialized && paneModelPicker.visibility == View.VISIBLE
        val followupOpen = ::paneTextFollowup.isInitialized && paneTextFollowup.visibility == View.VISIBLE

        svResultBody.maxHeightPx = OverlayLayoutBudget.computeResultBodyMaxHeightPx(
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            density = density,
            isExpandedMode = isCardExpandedMode,
            isModelPickerVisible = modelPickerOpen,
            isTextFollowupVisible = followupOpen
        )
        if (::svStreamPreview.isInitialized) {
            svStreamPreview.maxHeightPx = OverlayLayoutBudget.computeStreamPreviewMaxHeightPx(
                screenWidthPx = screenW,
                screenHeightPx = screenH,
                density = density,
                isModelPickerVisible = modelPickerOpen
            )
        }
        if (::svErrorMsg.isInitialized) {
            svErrorMsg.maxHeightPx = OverlayLayoutBudget.computeErrorMaxHeightPx(
                screenWidthPx = screenW,
                screenHeightPx = screenH,
                density = density,
                isModelPickerVisible = modelPickerOpen
            )
        }
    }

    private fun scheduleClampOverlayWithinScreen() {
        if (rootView == null || isCollapsed) return
        if (clampOverlayScheduled) return
        clampOverlayScheduled = true
        mainHandler.post(clampOverlayRunnable)
    }

    private fun clampOverlayWithinScreenNow() {
        val root = rootView ?: return
        val params = layoutParams ?: return
        if (isCollapsed || isClampingOverlay) return

        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val density = dm.density

        val viewW = root.width.takeIf { it > 0 } ?: cardContainer.layoutParams?.width ?: 0
        val viewH = root.height.takeIf { it > 0 } ?: return

        val topSafe = OverlayLayoutBudget.defaultTopSafeMarginPx(screenW, screenH, density)
        val baseBottomSafe = OverlayLayoutBudget.defaultBottomSafeMarginPx(screenW, screenH, density)
        val bottomSafe = if (isInputFocused) {
            baseBottomSafe + (screenH * (if (screenW > screenH) 0.44f else 0.36f)).toInt()
        } else {
            baseBottomSafe
        }

        val clamped = OverlayLayoutBudget.clampOverlayPosition(
            currentX = params.x,
            currentY = params.y,
            viewWidth = viewW,
            viewHeight = viewH,
            screenWidth = screenW,
            screenHeight = screenH,
            topSafePx = topSafe,
            bottomSafePx = bottomSafe
        )
        if (clamped.changed) {
            isClampingOverlay = true
            params.x = clamped.x
            params.y = clamped.y
            try {
                windowManager.updateViewLayout(root, params)
            } catch (_: Throwable) {
            } finally {
                isClampingOverlay = false
            }
        }
    }

    private fun updateJumpSectionPill(scrollY: Int) {
        if (!::btnJumpSection.isInitialized || !::svResultBody.isInitialized) return
        if (paneResult.visibility != View.VISIBLE) {
            btnJumpSection.visibility = View.GONE
            return
        }
        val density = resources.displayMetrics.density
        val contentH = svResultBody.getChildAt(0)?.height ?: 0
        val viewportH = svResultBody.height
        val canScroll = viewportH > 0 && contentH > viewportH + (12 * density).toInt()
        val longAns = OverlayLayoutBudget.isLongAnswer(tvAnswer.text?.toString().orEmpty())

        if (!canScroll && !longAns) {
            btnJumpSection.visibility = View.GONE
            return
        }
        btnJumpSection.visibility = View.VISIBLE
        val expThreshold = (boxExplanation.top - (24 * density).toInt()).coerceAtLeast(16)
        if (scrollY >= expThreshold) {
            btnJumpSection.text = "↑ 答案"
            btnJumpSection.setTextColor(0xFF86EFAC.toInt())
        } else {
            btnJumpSection.text = "↓ 解析"
            btnJumpSection.setTextColor(0xFF93C5FD.toInt())
        }
    }

    private fun cancelPendingStreamFlush() {
        pendingStreamFlushRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingStreamFlushRunnable = null
        lastStreamFlushUptimeMs = 0L
    }

    private fun flushStreamPreviewNow() {
        pendingStreamFlushRunnable = null
        if (!::paneAnalyzing.isInitialized || paneAnalyzing.visibility != View.VISIBLE) return
        val full = streamBuffer.toString()
        if (full.isEmpty()) return

        val density = resources.displayMetrics.density
        val contentH = svStreamPreview.getChildAt(0)?.height ?: 0
        val wasNearBottom = contentH == 0 ||
            (svStreamPreview.scrollY + svStreamPreview.height >= contentH - (48 * density).toInt())

        svStreamPreview.visibility = View.VISIBLE
        tvStreamPreview.text = OverlayLayoutBudget.formatStreamPreviewTail(full)
        lastStreamFlushUptimeMs = SystemClock.uptimeMillis()

        if (wasNearBottom) {
            svStreamPreview.post { svStreamPreview.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun scheduleStreamPreviewFlush() {
        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastStreamFlushUptimeMs
        if (elapsed >= STREAM_PREVIEW_FLUSH_INTERVAL_MS && pendingStreamFlushRunnable == null) {
            flushStreamPreviewNow()
            return
        }
        if (pendingStreamFlushRunnable != null) return
        val delay = (STREAM_PREVIEW_FLUSH_INTERVAL_MS - elapsed).coerceIn(16L, STREAM_PREVIEW_FLUSH_INTERVAL_MS)
        val r = Runnable { flushStreamPreviewNow() }
        pendingStreamFlushRunnable = r
        mainHandler.postDelayed(r, delay)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.post {
            applyAdaptiveLayoutBounds()
            scheduleClampOverlayWithinScreen()
            applyQuickDockItems()
            if (::paneResult.isInitialized && paneResult.visibility == View.VISIBLE) {
                svResultBody.post { updateJumpSectionPill(svResultBody.scrollY) }
            }
        }
    }

    private fun setCollapsed(collapsed: Boolean) {
        val wasCollapsed = isCollapsed
        isCollapsed = collapsed
        val root = rootView
        val params = layoutParams

        if (collapsed) {
            hideTextFollowupInput()
            paneModelPicker.visibility = View.GONE
        } else if (wasCollapsed && params != null) {
            savedBubbleYBeforeExpand = params.y
            userDraggedExpandedCard = false
        }

        bubbleContainer.visibility = if (collapsed) View.VISIBLE else View.GONE
        cardContainer.visibility = if (collapsed) View.GONE else View.VISIBLE

        if (root == null || params == null) return
        val dm = resources.displayMetrics
        if (!collapsed) {
            applyAdaptiveLayoutBounds()
            val estW = cardContainer.layoutParams.width
            params.x = params.x.coerceIn(0, (dm.widthPixels - estW).coerceAtLeast(0))
        } else {
            val savedY = savedBubbleYBeforeExpand
            if (!userDraggedExpandedCard && savedY != null) {
                val bubbleSize = (54 * dm.density).toInt()
                params.y = savedY.coerceIn(0, (dm.heightPixels - bubbleSize).coerceAtLeast(0))
            }
            savedBubbleYBeforeExpand = null
            userDraggedExpandedCard = false
        }
        try {
            windowManager.updateViewLayout(root, params)
        } catch (_: Throwable) {
        }
        if (!collapsed) {
            scheduleClampOverlayWithinScreen()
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
        if (isAutoPilotRunning) {
            stopAutoPilot(reason = null, restoreOverlays = true)
        }
        if (isScrollCapturing) {
            abortScrollCapture(restoreOverlays = true)
        }
        if (isRegionCropping) {
            abortRegionCrop(restoreOverlays = true)
        }

        hideTextFollowupInput()
        val prevSessionId = currentSessionId
        currentSessionId = null
        currentHistoryContext = null
        loadedHistoryBaseFollowupCount = 0
        currentHistoryRecordId = -1L
        currentQuestionText = ""
        lastValidBubbleAnswer = null
        sessionTurns.clear()

        activeRequestIsFollowup = false
        activeFollowupKindLabel = ""
        activeFollowupUserText = ""
        lastFailedFollowupText = null
        lastFailedFollowupHadImage = false
        lastFailedWasScroll = false
        lastFailedWasCrop = false

        captureSingleCleanFrame(preserveCollapsed = preserveCollapsed) { frame ->
            lastCapturedImgWidth = frame.jpegWidth
            lastCapturedImgHeight = frame.jpegHeight
            executeSolveRequest(
                jpegPages = listOf(frame.jpegBytes),
                sessionId = null,
                followupText = null,
                closeSessionId = prevSessionId,
                initialStatus = "正在上传截图 (${frame.jpegBytes.size / 1024} KB)…",
                preserveCollapsed = preserveCollapsed,
                autoClick = false
            )
        }
    }

    private fun triggerScreenshotFollowup(followupText: String?, preserveCollapsed: Boolean) {
        if (!captureManager.isActive) {
            needsReauth = true
            showError("录屏会话未就绪，请重新授权截屏权限", reauth = true, canReturnResult = false)
            return
        }
        if (isAutoPilotRunning) {
            stopAutoPilot(reason = null, restoreOverlays = true)
        }
        if (isScrollCapturing) {
            abortScrollCapture(restoreOverlays = true)
        }
        if (isRegionCropping) {
            abortRegionCrop(restoreOverlays = true)
        }
        if (!hasFollowupContext()) {
            triggerNewQuestionCapture(preserveCollapsed = preserveCollapsed)
            return
        }
        val sid = currentSessionId
        val histCtx = if (sid.isNullOrBlank()) currentHistoryContext else null

        activeRequestIsFollowup = true
        activeFollowupUserText = followupText.orEmpty()
        activeFollowupKindLabel = if (followupText.isNullOrBlank()) "截屏补充" else "截屏+文字追问"
        lastFailedFollowupText = followupText
        lastFailedFollowupHadImage = true
        lastFailedWasScroll = false
        lastFailedWasCrop = false

        captureSingleCleanFrame(preserveCollapsed = preserveCollapsed) { frame ->
            lastCapturedImgWidth = frame.jpegWidth
            lastCapturedImgHeight = frame.jpegHeight
            executeSolveRequest(
                jpegPages = listOf(frame.jpegBytes),
                sessionId = sid,
                followupText = followupText,
                historyContext = histCtx,
                closeSessionId = null,
                initialStatus = "正在上传补充截图 (${frame.jpegBytes.size / 1024} KB)…",
                preserveCollapsed = preserveCollapsed,
                autoClick = false
            )
        }
    }

    private fun startFollowupTextRequest(followupText: String) {
        if (!hasFollowupContext()) {
            Toast.makeText(this, "请先截屏完成首轮答题，或从历史记录载入题目", Toast.LENGTH_SHORT).show()
            return
        }
        val sid = currentSessionId
        val histCtx = if (sid.isNullOrBlank()) currentHistoryContext else null

        activeRequestIsFollowup = true
        activeFollowupUserText = followupText
        activeFollowupKindLabel = "文字追问"
        lastFailedFollowupText = followupText
        lastFailedFollowupHadImage = false
        lastFailedWasScroll = false
        lastFailedWasCrop = false

        executeSolveRequest(
            jpegPages = emptyList(),
            sessionId = sid,
            followupText = followupText,
            historyContext = histCtx,
            closeSessionId = null,
            initialStatus = "正在发送文字追问…",
            preserveCollapsed = false,
            autoClick = false
        )
    }

    private fun captureSingleCleanFrame(
        preserveCollapsed: Boolean,
        onCaptured: (CapturedFrame) -> Unit
    ) {
        releaseForegroundForNewAction(forceCancelEvenIfTimedOut = false)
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
                if (dock != null && prefs.showQuickDock && prefs.quickDockVisibleCount() > 0 &&
                    !isAutoPilotRunning && !isRegionCropping
                ) {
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

    // ==================== v1.4.0 Full-Auto Pilot Engine ====================

    private fun startAutoPilot() {
        if (!captureManager.isActive) {
            needsReauth = true
            showError("录屏会话未就绪，请重新授权截屏权限", reauth = true, canReturnResult = false)
            return
        }
        if (SnapQuizScrollService.instance == null) {
            Toast.makeText(
                this,
                "全自动模式需先在主界面开启「自动滚屏手势（无障碍）」权限",
                Toast.LENGTH_LONG
            ).show()
            try {
                val i = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(i)
            } catch (_: Throwable) {
            }
            return
        }

        if (isScrollCapturing) {
            abortScrollCapture(restoreOverlays = true)
        }
        if (isRegionCropping) {
            abortRegionCrop(restoreOverlays = true)
        }
        hideTextFollowupInput()
        releaseForegroundForNewAction(forceCancelEvenIfTimedOut = false)
        paneModelPicker.visibility = View.GONE

        isAutoPilotRunning = true
        isAutoPilotPaused = false
        autoPilotRunId += 1
        autoQuestionsCompleted = 0
        autoPrimaryUnifiedModelId = prefs.selectedUnifiedModelId
        autoActiveUnifiedModelId = prefs.selectedUnifiedModelId
        lastCompletedAutoFps = emptyList()
        lastCompletedAutoQuestionNorm = ""
        currentAutoPages = emptyList()
        currentAutoDisplayedPage = 1
        currentAutoPageShiftPx = 0f
        currentAutoQuestionNorm = ""
        currentAutoFrameDiff = null
        expectingAutoPageTurn = false
        autoConsecutiveErrors = 0
        pendingAutoResumeAction = null

        // Keep main overlay collapsed as mini answer bubble so options stay completely unobstructed
        setCollapsed(true)
        quickDockView?.visibility = View.GONE
        attachAutoPilotBar()

        val runId = autoPilotRunId
        updateAutoPilotBar("🤖 全自动启动 · 准备第 1 题…")
        mainHandler.postDelayed({
            runAutoPilotCycle(runId, dupRetriesLeft = 0)
        }, 350L)
    }

    private fun attachAutoPilotBar() {
        detachAutoPilotBar()
        val bar = LayoutInflater.from(this).inflate(R.layout.layout_auto_pilot_bar, null)
        autoPilotBarView = bar
        tvAutoPilotStatus = bar.findViewById(R.id.tvAutoPilotStatus)
        btnAutoPauseResume = bar.findViewById(R.id.btnAutoPauseResume)
        val btnStop = bar.findViewById<View>(R.id.btnAutoStop)

        btnAutoPauseResume?.setOnClickListener {
            if (!isAutoPilotRunning) return@setOnClickListener
            isAutoPilotPaused = !isAutoPilotPaused
            if (isAutoPilotPaused) {
                btnAutoPauseResume?.text = "▶ 继续"
                updateAutoPilotBar("⏸ 已暂停（第 ${autoQuestionsCompleted + 1} 题）")
            } else {
                btnAutoPauseResume?.text = "⏸ 暂停"
                val resume = pendingAutoResumeAction
                pendingAutoResumeAction = null
                resume?.invoke()
            }
        }
        btnStop.setOnClickListener {
            stopAutoPilot("已手动停止全自动模式", restoreOverlays = true)
        }

        val dm = resources.displayMetrics
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (32 * dm.density).toInt()
        }
        autoPilotBarParams = params
        windowManager.addView(bar, params)
    }

    private fun detachAutoPilotBar() {
        autoPilotBarView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Throwable) {
            }
        }
        autoPilotBarView = null
        autoPilotBarParams = null
        tvAutoPilotStatus = null
        btnAutoPauseResume = null
        removeTapMarker()
    }

    private fun updateAutoPilotBar(text: String) {
        tvAutoPilotStatus?.text = text
    }

    private fun runAutoPilotCycle(runId: Int, dupRetriesLeft: Int) {
        if (!isAutoPilotRunning || runId != autoPilotRunId) return
        if (isAutoPilotPaused) {
            pendingAutoResumeAction = { runAutoPilotCycle(runId, dupRetriesLeft) }
            return
        }
        if (autoQuestionsCompleted >= prefs.autoMaxQuestions) {
            stopAutoPilot("已达到单次上限（${prefs.autoMaxQuestions} 题），全自动完成", restoreOverlays = true)
            return
        }

        val qNum = autoQuestionsCompleted + 1
        updateBubble(BubbleMode.BUSY, "…")

        // Hide ALL overlays cleanly without mutating bar text 1ms before hide
        captureManager.beginCleanCaptureWindow()
        rootView?.visibility = View.INVISIBLE
        autoPilotBarView?.visibility = View.INVISIBLE

        mainHandler.postDelayed({
            if (!isAutoPilotRunning || runId != autoPilotRunId) return@postDelayed
            captureManager.finishCaptureFrame(maxEdgePx = 1600, jpegQuality = 85) { frame ->
                if (!isAutoPilotRunning || runId != autoPilotRunId) return@finishCaptureFrame
                rootView?.visibility = View.VISIBLE
                autoPilotBarView?.visibility = View.VISIBLE

                if (frame == null || frame.jpegBytes.isEmpty()) {
                    autoConsecutiveErrors += 1
                    if (autoConsecutiveErrors >= 2) {
                        stopAutoPilot("连续截屏失败，全自动已停止", restoreOverlays = true)
                    } else {
                        mainHandler.postDelayed({ runAutoPilotCycle(runId, dupRetriesLeft) }, 1000L)
                    }
                    return@finishCaptureFrame
                }

                // Anti-loop page-turn guard: check against ALL captured pages (top..bottom) of previous question
                if (expectingAutoPageTurn && prefs.autoStopOnSamePage && lastCompletedAutoFps.isNotEmpty()) {
                    var bestDiff: FrameDiff? = null
                    var matchedSame = false
                    for (prevFp in lastCompletedAutoFps) {
                        val d = PageChangeDetector.computeDiff(prevFp, frame.fingerprint)
                        if (bestDiff == null || d.meanAbsDiff < bestDiff.meanAbsDiff) {
                            bestDiff = d
                        }
                        if (PageChangeDetector.isSameQuizPage(d)) {
                            matchedSame = true
                            break
                        }
                    }
                    currentAutoFrameDiff = bestDiff
                    if (matchedSame) {
                        if (dupRetriesLeft > 0) {
                            val attemptNo = (AUTO_PAGE_TURN_RETRIES - dupRetriesLeft) + 1
                            val waitMs = if (dupRetriesLeft >= 2) 1000L else 1500L
                            updateAutoPilotBar("🤖 等待翻页 ($attemptNo/$AUTO_PAGE_TURN_RETRIES)…")
                            mainHandler.postDelayed(
                                { runAutoPilotCycle(runId, dupRetriesLeft = dupRetriesLeft - 1) },
                                waitMs
                            )
                        } else {
                            val pct = String.format(Locale.US, "%.1f%%", (bestDiff?.changedPixelRatio ?: 0.0) * 100.0)
                            stopAutoPilot("画面未翻页（变化 $pct，可能已到末题），全自动已停止", restoreOverlays = true)
                        }
                        return@finishCaptureFrame
                    }
                } else {
                    currentAutoFrameDiff = null
                }

                val prevSessionId = currentSessionId
                currentSessionId = null
                currentHistoryContext = null
                loadedHistoryBaseFollowupCount = 0
                currentHistoryRecordId = -1L
                currentQuestionText = ""
                sessionTurns.clear()
                activeRequestIsFollowup = false
                activeFollowupKindLabel = ""
                activeFollowupUserText = ""

                val maxPages = prefs.scrollMaxPages.coerceAtLeast(1)
                val canAutoScroll = prefs.autoScrollCapture &&
                    maxPages > 1 &&
                    SnapQuizScrollService.instance != null
                if (canAutoScroll) {
                    val collected = ArrayList<CapturedFrame>(maxPages.coerceAtMost(16)).apply { add(frame) }
                    collectAutoScrollPages(runId, qNum, prevSessionId, collected, maxPages)
                } else {
                    startAutoPilotSolveWithPages(runId, qNum, prevSessionId, listOf(frame))
                }
            }
        }, 180L)
    }

    private fun collectAutoScrollPages(
        runId: Int,
        qNum: Int,
        prevSessionId: String?,
        collected: MutableList<CapturedFrame>,
        maxPages: Int
    ) {
        if (!isAutoPilotRunning || runId != autoPilotRunId) return
        if (isAutoPilotPaused) {
            pendingAutoResumeAction = {
                collectAutoScrollPages(runId, qNum, prevSessionId, collected, maxPages)
            }
            return
        }
        if (collected.size >= maxPages) {
            startAutoPilotSolveWithPages(runId, qNum, prevSessionId, collected)
            return
        }
        val a11y = SnapQuizScrollService.instance
        if (a11y == null) {
            startAutoPilotSolveWithPages(runId, qNum, prevSessionId, collected)
            return
        }

        val nextNo = collected.size + 1
        updateAutoPilotBar("🤖 第 $qNum 题 · 滚屏探测第 $nextNo/$maxPages 页…")
        a11y.performScrollDown(fraction = 0.50f) { ok ->
            mainHandler.post {
                if (!isAutoPilotRunning || runId != autoPilotRunId) return@post
                if (!ok) {
                    startAutoPilotSolveWithPages(runId, qNum, prevSessionId, collected)
                    return@post
                }
                mainHandler.postDelayed({
                    if (!isAutoPilotRunning || runId != autoPilotRunId) return@postDelayed
                    captureManager.beginCleanCaptureWindow()
                    rootView?.visibility = View.INVISIBLE
                    autoPilotBarView?.visibility = View.INVISIBLE

                    mainHandler.postDelayed({
                        if (!isAutoPilotRunning || runId != autoPilotRunId) return@postDelayed
                        captureManager.finishCaptureFrame(maxEdgePx = 1600, jpegQuality = 85) { nextFrame ->
                            if (!isAutoPilotRunning || runId != autoPilotRunId) return@finishCaptureFrame
                            rootView?.visibility = View.VISIBLE
                            autoPilotBarView?.visibility = View.VISIBLE

                            if (nextFrame == null || nextFrame.jpegBytes.isEmpty()) {
                                startAutoPilotSolveWithPages(runId, qNum, prevSessionId, collected)
                                return@finishCaptureFrame
                            }
                            if (PageChangeDetector.isScrollAtBottom(collected.last().fingerprint, nextFrame.fingerprint)) {
                                // Reached bottom (or 1-screen short question) -> do not duplicate page
                                startAutoPilotSolveWithPages(runId, qNum, prevSessionId, collected)
                                return@finishCaptureFrame
                            }
                            collected.add(nextFrame)
                            collectAutoScrollPages(runId, qNum, prevSessionId, collected, maxPages)
                        }
                    }, 180L)
                }, 460L)
            }
        }
    }

    private fun startAutoPilotSolveWithPages(
        runId: Int,
        qNum: Int,
        prevSessionId: String?,
        pages: List<CapturedFrame>
    ) {
        if (!isAutoPilotRunning || runId != autoPilotRunId) return
        if (isAutoPilotPaused) {
            pendingAutoResumeAction = {
                startAutoPilotSolveWithPages(runId, qNum, prevSessionId, pages)
            }
            return
        }
        val safePages = pages.ifEmpty { return }
        currentAutoPages = safePages
        currentAutoDisplayedPage = safePages.size
        currentAutoPageShiftPx = 0f
        lastCapturedImgWidth = safePages.last().jpegWidth
        lastCapturedImgHeight = safePages.last().jpegHeight

        val startModelId = autoActiveUnifiedModelId.ifBlank { prefs.selectedUnifiedModelId }
        if (autoPrimaryUnifiedModelId.isBlank()) {
            autoPrimaryUnifiedModelId = startModelId
        }
        val fallbackQueue = if (prefs.autoFallbackProvider) {
            ArrayDeque(
                AutoFallbackPlanner.buildFallbackChain(
                    startUnifiedModelId = startModelId,
                    serverModels = prefs.getModels(),
                    serverConfigured = prefs.isSelfHostedConfigured(),
                    customProviders = prefs.getCustomProviders(),
                    lastFamilyModels = prefs.getLastFamilyModels()
                )
            )
        } else {
            ArrayDeque()
        }
        val startFamily = AutoFallbackPlanner.classifyFamily(startModelId)
        val triedTrail = arrayListOf("${startFamily.displayName}(${prefs.activeShortLabelFor(startModelId)})")
        val jpegPages = safePages.map { it.jpegBytes }

        runAutoPilotSolveAttempt(
            runId = runId,
            qNum = qNum,
            jpegPages = jpegPages,
            closeSessionId = prevSessionId,
            targetUnifiedModelId = startModelId,
            fallbackQueue = fallbackQueue,
            triedTrail = triedTrail,
            primaryFailedByRefusal = false
        )
    }

    private fun runAutoPilotSolveAttempt(
        runId: Int,
        qNum: Int,
        jpegPages: List<ByteArray>,
        closeSessionId: String?,
        targetUnifiedModelId: String,
        fallbackQueue: ArrayDeque<FallbackCandidate>,
        triedTrail: MutableList<String>,
        primaryFailedByRefusal: Boolean
    ) {
        if (!isAutoPilotRunning || runId != autoPilotRunId) return
        if (isAutoPilotPaused) {
            pendingAutoResumeAction = {
                runAutoPilotSolveAttempt(
                    runId,
                    qNum,
                    jpegPages,
                    closeSessionId,
                    targetUnifiedModelId,
                    fallbackQueue,
                    triedTrail,
                    primaryFailedByRefusal
                )
            }
            return
        }

        val modelShort = prefs.activeShortLabelFor(targetUnifiedModelId)
        val pageBadge = if (jpegPages.size > 1) "·${jpegPages.size}页" else ""
        updateAutoPilotBar("🤖 第 $qNum 题 [$modelShort$pageBadge] · AI 解题中…")
        executeSolveRequest(
            jpegPages = jpegPages,
            sessionId = null,
            followupText = null,
            closeSessionId = closeSessionId,
            initialStatus = "全自动第 $qNum 题 [$modelShort$pageBadge] 分析中…",
            preserveCollapsed = true,
            autoClick = true,
            overrideUnifiedModelId = targetUnifiedModelId,
            persistResultOnDone = false,
            onAutoDone = { result ->
                if (!isAutoPilotRunning || runId != autoPilotRunId) return@executeSolveRequest

                // Check semantic duplicate-question guard first when AI actually read a question
                if (expectingAutoPageTurn && prefs.autoStopOnSamePage &&
                    PageChangeDetector.isLikelySameQuestion(
                        lastCompletedAutoQuestionNorm,
                        result.question,
                        currentAutoFrameDiff
                    )
                ) {
                    handleSolveDone(result, isAutoMode = true, usedUnifiedModelId = targetUnifiedModelId)
                    stopAutoPilot("检测到仍停留在同一题（可能已到末题），全自动已停止", restoreOverlays = true)
                    return@executeSolveRequest
                }

                val assessment = AutoFallbackPlanner.detectRefusalOrUnanswerable(result)
                when (assessment.action) {
                    AutoResultAction.PROCEED -> {
                        autoConsecutiveErrors = 0
                        handleSolveDone(result, isAutoMode = true, usedUnifiedModelId = targetUnifiedModelId)

                        val didSwitchModel = autoPrimaryUnifiedModelId.isNotBlank() &&
                            targetUnifiedModelId != autoPrimaryUnifiedModelId
                        if (didSwitchModel && primaryFailedByRefusal && prefs.autoReturnAfterRefusal) {
                            // Refusal-only rescue: return to primary model on the next question
                            autoActiveUnifiedModelId = autoPrimaryUnifiedModelId
                            if (prefs.selectedUnifiedModelId != autoPrimaryUnifiedModelId) {
                                prefs.selectedUnifiedModelId = autoPrimaryUnifiedModelId
                            }
                            refreshModelBadgeAndChips()
                            val primaryShort = prefs.activeShortLabelFor(autoPrimaryUnifiedModelId)
                            Toast.makeText(
                                this,
                                "本题由 $modelShort 救场，下题自动回归 $primaryShort",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            // Sticky continuation: keep using the provider that succeeded
                            autoPrimaryUnifiedModelId = targetUnifiedModelId
                            autoActiveUnifiedModelId = targetUnifiedModelId
                            if (prefs.selectedUnifiedModelId != targetUnifiedModelId) {
                                prefs.selectedUnifiedModelId = targetUnifiedModelId
                            }
                            refreshModelBadgeAndChips()
                        }
                        handleAutoPilotResult(runId, qNum, result)
                    }
                    AutoResultAction.STOP_FINISHED -> {
                        handleSolveDone(result, isAutoMode = true, usedUnifiedModelId = targetUnifiedModelId)
                        stopAutoPilot("${assessment.reason}，全自动已结束", restoreOverlays = true)
                    }
                    AutoResultAction.FALLBACK_RETRY -> {
                        val nextPrimaryRefusal = if (triedTrail.size == 1) {
                            assessment.isRefusal
                        } else {
                            primaryFailedByRefusal
                        }
                        tryAutoFallbackOrStop(
                            runId = runId,
                            qNum = qNum,
                            jpegPages = jpegPages,
                            failedModelId = targetUnifiedModelId,
                            reason = assessment.reason,
                            fallbackQueue = fallbackQueue,
                            triedTrail = triedTrail,
                            lastResult = result,
                            primaryFailedByRefusal = nextPrimaryRefusal
                        )
                    }
                }
            },
            onAutoError = { errMsg ->
                if (!isAutoPilotRunning || runId != autoPilotRunId) return@executeSolveRequest
                if (prefs.autoFallbackProvider && fallbackQueue.isNotEmpty()) {
                    val nextPrimaryRefusal = if (triedTrail.size == 1) false else primaryFailedByRefusal
                    tryAutoFallbackOrStop(
                        runId = runId,
                        qNum = qNum,
                        jpegPages = jpegPages,
                        failedModelId = targetUnifiedModelId,
                        reason = errMsg.take(24),
                        fallbackQueue = fallbackQueue,
                        triedTrail = triedTrail,
                        lastResult = null,
                        primaryFailedByRefusal = nextPrimaryRefusal
                    )
                    return@executeSolveRequest
                }
                autoConsecutiveErrors += 1
                if (autoConsecutiveErrors >= 2 || triedTrail.size > 1) {
                    if (primaryFailedByRefusal && prefs.autoReturnAfterRefusal && autoPrimaryUnifiedModelId.isNotBlank()) {
                        autoActiveUnifiedModelId = autoPrimaryUnifiedModelId
                        prefs.selectedUnifiedModelId = autoPrimaryUnifiedModelId
                        refreshModelBadgeAndChips()
                    }
                    val trailInfo = if (triedTrail.size > 1) "（已尝试 ${triedTrail.joinToString(" → ")}）" else ""
                    stopAutoPilot("识别失败（$errMsg）$trailInfo，全自动已停止", restoreOverlays = true)
                } else {
                    // Retrying the same question after a transient network error is NOT a page-turn failure
                    expectingAutoPageTurn = false
                    updateAutoPilotBar("🤖 重试第 $qNum 题…")
                    mainHandler.postDelayed({ runAutoPilotCycle(runId, dupRetriesLeft = 0) }, 1500L)
                }
            },
            onAutoSoftTimeout = { elapsedSec ->
                if (!isAutoPilotRunning || runId != autoPilotRunId) return@executeSolveRequest
                if (prefs.autoFallbackProvider && fallbackQueue.isNotEmpty()) {
                    // Detach timed-out attempt to finish in background & write history, while switching provider now
                    releaseForegroundForNewAction(forceCancelEvenIfTimedOut = false)
                    val nextPrimaryRefusal = if (triedTrail.size == 1) false else primaryFailedByRefusal
                    tryAutoFallbackOrStop(
                        runId = runId,
                        qNum = qNum,
                        jpegPages = jpegPages,
                        failedModelId = targetUnifiedModelId,
                        reason = "答题超时(${elapsedSec}s)",
                        fallbackQueue = fallbackQueue,
                        triedTrail = triedTrail,
                        lastResult = null,
                        primaryFailedByRefusal = nextPrimaryRefusal
                    )
                } else {
                    updateAutoPilotBar("⏳ 第 $qNum 题 [$modelShort] 已超 ${elapsedSec}s，后台继续解答中…")
                }
            }
        )
    }

    private fun tryAutoFallbackOrStop(
        runId: Int,
        qNum: Int,
        jpegPages: List<ByteArray>,
        failedModelId: String,
        reason: String,
        fallbackQueue: ArrayDeque<FallbackCandidate>,
        triedTrail: MutableList<String>,
        lastResult: SolveResult?,
        primaryFailedByRefusal: Boolean
    ) {
        if (!isAutoPilotRunning || runId != autoPilotRunId) return
        if (prefs.autoFallbackProvider && fallbackQueue.isNotEmpty()) {
            val next = fallbackQueue.removeFirst()
            val failedFam = AutoFallbackPlanner.classifyFamily(failedModelId)
            triedTrail.add(next.displayTag)

            // Guide and update active provider immediately so badge reflects the live attempt
            autoActiveUnifiedModelId = next.unifiedModelId
            prefs.selectedUnifiedModelId = next.unifiedModelId
            refreshModelBadgeAndChips()

            val shortReason = if (reason.length <= 10) reason else reason.take(9) + "…"
            updateAutoPilotBar("🔄 ${failedFam.displayName} $shortReason → 切 ${next.displayTag}…")
            Toast.makeText(
                this,
                "${failedFam.displayName}（$reason），自动切换至 ${next.displayTag}",
                Toast.LENGTH_SHORT
            ).show()

            mainHandler.postDelayed({
                runAutoPilotSolveAttempt(
                    runId = runId,
                    qNum = qNum,
                    jpegPages = jpegPages,
                    closeSessionId = null,
                    targetUnifiedModelId = next.unifiedModelId,
                    fallbackQueue = fallbackQueue,
                    triedTrail = triedTrail,
                    primaryFailedByRefusal = primaryFailedByRefusal
                )
            }, 350L)
            return
        }

        if (lastResult != null) {
            handleSolveDone(lastResult, isAutoMode = true, usedUnifiedModelId = failedModelId)
        }
        if (primaryFailedByRefusal && prefs.autoReturnAfterRefusal && autoPrimaryUnifiedModelId.isNotBlank()) {
            autoActiveUnifiedModelId = autoPrimaryUnifiedModelId
            prefs.selectedUnifiedModelId = autoPrimaryUnifiedModelId
            refreshModelBadgeAndChips()
        }
        val hasCustom = prefs.getCustomProviders().any { it.enabled && it.apiKey.isNotBlank() }
        val customNote = if (prefs.autoFallbackProvider && !hasCustom) "（未配置自定义 API）" else ""
        val msg = if (triedTrail.size > 1) {
            "已尝试 ${triedTrail.joinToString(" → ")}$customNote，均$reason，全自动已停止"
        } else {
            "$reason$customNote，全自动已停止"
        }
        stopAutoPilot(msg, restoreOverlays = true)
    }

    private fun handleAutoPilotResult(runId: Int, qNum: Int, result: SolveResult) {
        currentAutoQuestionNorm = PageChangeDetector.normalizeQuestion(result.question)

        val plan = result.autoClick
        if (plan == null || !plan.canContinue || plan.options.isEmpty()) {
            val note = plan?.note?.takeIf { it.isNotBlank() } ?: "本题无有效可点击选项"
            stopAutoPilot("$note，全自动已停止", restoreOverlays = true)
            return
        }

        val totalPages = currentAutoPages.size.coerceAtLeast(1)
        val curPage = currentAutoDisplayedPage.coerceIn(1, totalPages)

        fun resolvePage(rawPage: Int?): Int {
            if (totalPages <= 1) return 1
            if (rawPage == null) return totalPages
            if (rawPage == 0) return 0
            return rawPage.coerceIn(1, totalPages)
        }

        // Minimize scrolling: tap options on current page (K) and sticky (0) first,
        // then sweep upward through earlier pages (K-1 .. 1) in descending page order.
        val orderedOptions = plan.options
            .mapIndexed { idx, opt -> Triple(idx, opt, resolvePage(opt.page)) }
            .sortedWith(
                compareBy<Triple<Int, TapTarget, Int>>(
                    { (_, _, p) -> if (p == curPage || p == 0) 0 else 1 },
                    { (_, _, p) -> -p },
                    { (idx, _, _) -> idx }
                )
            )

        val queue = ArrayList<ScheduledTap>()
        orderedOptions.forEachIndexed { idx, (_, opt, p) ->
            val delayMs = if (idx == 0) {
                250L
            } else {
                prefs.sampleDelayMs(prefs.autoOptionDelayMinMs, prefs.autoOptionDelayMaxMs)
            }
            queue.add(
                ScheduledTap(
                    target = opt,
                    delayBeforeMs = delayMs,
                    showCountdown = idx > 0,
                    isNextButton = false,
                    targetPage = p
                )
            )
        }
        plan.confirmButton?.let { confirm ->
            val d = prefs.sampleDelayMs(prefs.autoOptionDelayMinMs, prefs.autoOptionDelayMaxMs)
            queue.add(
                ScheduledTap(
                    target = confirm,
                    delayBeforeMs = d,
                    showCountdown = true,
                    isNextButton = false,
                    targetPage = resolvePage(confirm.page)
                )
            )
        }

        val hasNext = plan.nextButton != null && (autoQuestionsCompleted + 1) < prefs.autoMaxQuestions
        if (hasNext && plan.nextButton != null) {
            val nextDelayMs = prefs.sampleDelayMs(prefs.autoNextDelayMinMs, prefs.autoNextDelayMaxMs)
            queue.add(
                ScheduledTap(
                    target = plan.nextButton,
                    delayBeforeMs = nextDelayMs,
                    showCountdown = true,
                    isNextButton = true,
                    targetPage = resolvePage(plan.nextButton.page)
                )
            )
        }

        executeAutoTapQueue(
            runId = runId,
            qNum = qNum,
            coordSpace = plan.coordSpace,
            queue = queue,
            index = 0,
            continueLoopAfter = hasNext
        )
    }

    private fun executeAutoTapQueue(
        runId: Int,
        qNum: Int,
        coordSpace: String,
        queue: List<ScheduledTap>,
        index: Int,
        continueLoopAfter: Boolean
    ) {
        if (!isAutoPilotRunning || runId != autoPilotRunId) return
        if (isAutoPilotPaused) {
            pendingAutoResumeAction = {
                executeAutoTapQueue(runId, qNum, coordSpace, queue, index, continueLoopAfter)
            }
            return
        }
        if (index >= queue.size) {
            autoQuestionsCompleted += 1
            if (!continueLoopAfter) {
                stopAutoPilot("已完成第 $qNum 题（无下一题或达上限），全自动结束", restoreOverlays = true)
                return
            }
            val settleMs = prefs.sampleDelayMs(prefs.autoPostNextSettleMinMs, prefs.autoPostNextSettleMaxMs)
            lastCompletedAutoFps = currentAutoPages.map { it.fingerprint }
            lastCompletedAutoQuestionNorm = currentAutoQuestionNorm
            expectingAutoPageTurn = true
            updateAutoPilotBar(String.format(Locale.US, "🤖 第 %d 题完成 · %.1fs 后下一题", qNum, settleMs / 1000.0))
            mainHandler.postDelayed({
                runAutoPilotCycle(runId, dupRetriesLeft = AUTO_PAGE_TURN_RETRIES)
            }, settleMs)
            return
        }

        val step = queue[index]
        val lbl = step.target.label.ifBlank { if (step.isNextButton) "下一题" else "选项" }

        waitWithCountdown(
            runId = runId,
            totalMs = step.delayBeforeMs,
            statusPrefix = if (step.showCountdown) "🤖 第 $qNum 题 · %.1fs 后点「$lbl」" else null
        ) {
            if (!isAutoPilotRunning || runId != autoPilotRunId) return@waitWithCountdown
            val a11y = SnapQuizScrollService.instance
            if (a11y == null) {
                stopAutoPilot("无障碍手势服务已断开，全自动已停止", restoreOverlays = true)
                return@waitWithCountdown
            }

            val sw = captureManager.displayWidth
            val sh = captureManager.displayHeight
            val pageFrame = if (step.targetPage in 1..currentAutoPages.size) {
                currentAutoPages[step.targetPage - 1]
            } else {
                currentAutoPages.lastOrNull()
            }
            val imgW = pageFrame?.jpegWidth?.takeIf { it > 0 } ?: lastCapturedImgWidth
            val imgH = pageFrame?.jpegHeight?.takeIf { it > 0 } ?: lastCapturedImgHeight
            val (px, rawPy) = QuizResponseParser.toScreenPixels(
                target = step.target,
                coordSpace = coordSpace,
                screenW = sw,
                screenH = sh,
                uploadedImgW = imgW,
                uploadedImgH = imgH
            )

            val performTapAt = { shiftPx: Float ->
                if (isAutoPilotRunning && runId == autoPilotRunId) {
                    val liveA11y = SnapQuizScrollService.instance
                    if (liveA11y == null) {
                        stopAutoPilot("无障碍手势服务已断开，全自动已停止", restoreOverlays = true)
                    } else {
                        val effectiveShift = if (step.targetPage == 0) 0f else shiftPx
                        val py = (rawPy + effectiveShift).coerceIn(sh * 0.035f, sh * 0.975f)
                        if (!isTapInSafeZone(px, py, sw, sh)) {
                            updateAutoPilotBar("⚠ 跳过危险区坐标「$lbl」")
                            executeAutoTapQueue(runId, qNum, coordSpace, queue, index + 1, continueLoopAfter)
                        } else {
                            updateAutoPilotBar("🤖 第 $qNum 题 · 正在点击「$lbl」")
                            showTapMarker(px, py, lbl)
                            liveA11y.performTap(px, py) { _ ->
                                mainHandler.post {
                                    executeAutoTapQueue(runId, qNum, coordSpace, queue, index + 1, continueLoopAfter)
                                }
                            }
                        }
                    }
                }
            }

            val needsScroll = step.targetPage != 0 &&
                currentAutoPages.size > 1 &&
                step.targetPage != currentAutoDisplayedPage
            if (needsScroll) {
                navigateAutoScrollToPage(
                    runId = runId,
                    qNum = qNum,
                    targetPage = step.targetPage,
                    rawTargetY = rawPy,
                    screenH = sh
                ) { calibratedShiftPx ->
                    performTapAt(calibratedShiftPx)
                }
            } else {
                performTapAt(if (step.targetPage == 0) 0f else currentAutoPageShiftPx)
            }
        }
    }

    private fun navigateAutoScrollToPage(
        runId: Int,
        qNum: Int,
        targetPage: Int,
        rawTargetY: Float,
        screenH: Int,
        onReady: (Float) -> Unit
    ) {
        val totalPages = currentAutoPages.size
        val targetFp = currentAutoPages.getOrNull(targetPage - 1)?.fingerprint
        if (targetFp == null || totalPages <= 1) {
            currentAutoDisplayedPage = targetPage.coerceIn(1, totalPages.coerceAtLeast(1))
            currentAutoPageShiftPx = 0f
            onReady(0f)
            return
        }

        val initialScrollUp = targetPage < currentAutoDisplayedPage
        val expectedSteps = abs(targetPage - currentAutoDisplayedPage).coerceAtLeast(1)
        val maxSwipes = (expectedSteps + 2).coerceAtMost(totalPages + 2)
        var prevLiveFp: PageFingerprint? = null
        var bestShiftPx = 0f
        var bestScore = Double.MAX_VALUE

        fun finishWith(shiftPx: Float) {
            currentAutoDisplayedPage = targetPage
            currentAutoPageShiftPx = shiftPx
            onReady(shiftPx)
        }

        fun doSwipeStep(swipesDone: Int, scrollUp: Boolean, fraction: Float) {
            if (!isAutoPilotRunning || runId != autoPilotRunId) return
            if (isAutoPilotPaused) {
                pendingAutoResumeAction = { doSwipeStep(swipesDone, scrollUp, fraction) }
                return
            }
            val a11y = SnapQuizScrollService.instance
            if (a11y == null) {
                stopAutoPilot("无障碍手势服务已断开，全自动已停止", restoreOverlays = true)
                return
            }

            val arrow = if (scrollUp) "↑" else "↓"
            updateAutoPilotBar("🤖 第 $qNum 题 · ${arrow}回滚至第 $targetPage/$totalPages 页…")
            val swipeCb: (Boolean) -> Unit = { ok ->
                mainHandler.post {
                    if (!isAutoPilotRunning || runId != autoPilotRunId) return@post
                    if (!ok) {
                        finishWith(if (bestScore < 12.0) bestShiftPx else 0f)
                        return@post
                    }
                    mainHandler.postDelayed({
                        if (!isAutoPilotRunning || runId != autoPilotRunId) return@postDelayed
                        captureManager.beginCleanCaptureWindow()
                        rootView?.visibility = View.INVISIBLE
                        autoPilotBarView?.visibility = View.INVISIBLE

                        mainHandler.postDelayed({
                            if (!isAutoPilotRunning || runId != autoPilotRunId) return@postDelayed
                            captureManager.finishCaptureFingerprint { liveFp ->
                                if (!isAutoPilotRunning || runId != autoPilotRunId) return@finishCaptureFingerprint
                                rootView?.visibility = View.VISIBLE
                                autoPilotBarView?.visibility = View.VISIBLE

                                if (liveFp == null) {
                                    finishWith(if (bestScore < 12.0) bestShiftPx else 0f)
                                    return@finishCaptureFingerprint
                                }

                                val est = PageChangeDetector.estimateVerticalShift(targetFp, liveFp, screenH)
                                if (est.meanAbsDiff < bestScore) {
                                    bestScore = est.meanAbsDiff
                                    bestShiftPx = est.shiftPx
                                }

                                val hitEdge = prevLiveFp != null &&
                                    PageChangeDetector.isScrollAtBottom(prevLiveFp!!, liveFp)
                                prevLiveFp = liveFp

                                if (est.matched) {
                                    val adjY = rawTargetY + est.shiftPx
                                    val inComfortBand = adjY >= screenH * 0.06f && adjY <= screenH * 0.94f
                                    if (inComfortBand || hitEdge || swipesDone + 1 >= maxSwipes) {
                                        finishWith(est.shiftPx)
                                    } else {
                                        // Target is matched but sitting near edge -> 1 gentle micro-nudge toward center
                                        val nudgeUp = adjY < screenH * 0.06f
                                        doSwipeStep(swipesDone + 1, scrollUp = nudgeUp, fraction = 0.28f)
                                    }
                                    return@finishCaptureFingerprint
                                }

                                if (hitEdge || swipesDone + 1 >= maxSwipes) {
                                    finishWith(if (bestScore < 12.0) bestShiftPx else 0f)
                                } else {
                                    doSwipeStep(swipesDone + 1, scrollUp = scrollUp, fraction = 0.50f)
                                }
                            }
                        }, 180L)
                    }, 460L)
                }
            }

            if (scrollUp) {
                a11y.performScrollUp(fraction = fraction, onComplete = swipeCb)
            } else {
                a11y.performScrollDown(fraction = fraction, onComplete = swipeCb)
            }
        }

        doSwipeStep(swipesDone = 0, scrollUp = initialScrollUp, fraction = 0.50f)
    }

    private fun waitWithCountdown(
        runId: Int,
        totalMs: Long,
        statusPrefix: String?,
        onDone: () -> Unit
    ) {
        if (totalMs <= 200L) {
            mainHandler.postDelayed({
                if (isAutoPilotRunning && runId == autoPilotRunId) onDone()
            }, totalMs.coerceAtLeast(0L))
            return
        }
        val startMs = System.currentTimeMillis()
        var elapsedBeforePause = 0L

        fun tick(segmentStart: Long) {
            if (!isAutoPilotRunning || runId != autoPilotRunId) return
            if (isAutoPilotPaused) {
                elapsedBeforePause += (System.currentTimeMillis() - segmentStart).coerceAtLeast(0L)
                pendingAutoResumeAction = { tick(System.currentTimeMillis()) }
                return
            }
            val elapsed = elapsedBeforePause + (System.currentTimeMillis() - segmentStart)
            val remaining = totalMs - elapsed
            if (remaining <= 0L) {
                onDone()
                return
            }
            if (statusPrefix != null) {
                updateAutoPilotBar(String.format(Locale.US, statusPrefix, remaining / 1000.0))
            }
            mainHandler.postDelayed({ tick(segmentStart) }, remaining.coerceAtMost(200L))
        }
        tick(startMs)
    }

    private fun isTapInSafeZone(px: Float, py: Float, screenW: Int, screenH: Int): Boolean {
        if (screenW <= 0 || screenH <= 0) return false
        if (px < 4f || px > screenW - 4f) return false
        val minY = screenH * 0.035f
        val maxY = screenH * 0.975f
        if (py < minY || py > maxY) return false
        // Reject taps landing on SnapQuiz's own autoPilotBarView
        val bar = autoPilotBarView
        if (bar != null && bar.visibility == View.VISIBLE && bar.width > 0 && bar.height > 0) {
            val loc = IntArray(2)
            bar.getLocationOnScreen(loc)
            if (px >= loc[0] - 8 && px <= loc[0] + bar.width + 8 &&
                py >= loc[1] - 8 && py <= loc[1] + bar.height + 8
            ) {
                return false
            }
        }
        return true
    }

    private fun showTapMarker(px: Float, py: Float, label: String) {
        removeTapMarker()
        val marker = LayoutInflater.from(this).inflate(R.layout.layout_tap_marker, null)
        marker.findViewById<TextView>(R.id.tvTapMarkerLabel).text = label
        val density = resources.displayMetrics.density
        val halfRingPx = (15 * density).toInt()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (px.toInt() - halfRingPx).coerceAtLeast(0)
            y = (py.toInt() - halfRingPx).coerceAtLeast(0)
        }
        tapMarkerView = marker
        try {
            windowManager.addView(marker, params)
        } catch (_: Throwable) {
            tapMarkerView = null
            return
        }
        mainHandler.postDelayed({
            if (tapMarkerView === marker) {
                removeTapMarker()
            }
        }, 380L)
    }

    private fun removeTapMarker() {
        tapMarkerView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Throwable) {
            }
        }
        tapMarkerView = null
    }

    private fun stopAutoPilot(reason: String?, restoreOverlays: Boolean) {
        val wasRunning = isAutoPilotRunning
        isAutoPilotRunning = false
        isAutoPilotPaused = false
        autoPilotRunId += 1
        pendingAutoResumeAction = null
        autoPrimaryUnifiedModelId = ""
        lastCompletedAutoFps = emptyList()
        lastCompletedAutoQuestionNorm = ""
        currentAutoPages = emptyList()
        currentAutoDisplayedPage = 1
        currentAutoPageShiftPx = 0f
        currentAutoQuestionNorm = ""
        currentAutoFrameDiff = null
        expectingAutoPageTurn = false
        if (wasRunning) {
            releaseForegroundForNewAction(forceCancelEvenIfTimedOut = false)
        }
        detachAutoPilotBar()
        if (restoreOverlays) {
            rootView?.visibility = View.VISIBLE
            quickDockView?.visibility = if (prefs.showQuickDock && prefs.quickDockVisibleCount() > 0 && !isRegionCropping) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
        if (!reason.isNullOrBlank()) {
            Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        }
    }

    // ==================== v1.4.2 Partial / Region Screenshot Controller ====================

    private fun startRegionCropFlow(
        isFollowup: Boolean,
        followupText: String?,
        preserveCollapsed: Boolean
    ) {
        if (!captureManager.isActive) {
            needsReauth = true
            showError("录屏会话未就绪，请重新授权截屏权限", reauth = true, canReturnResult = false)
            return
        }
        if (isAutoPilotRunning) {
            stopAutoPilot(reason = null, restoreOverlays = true)
        }
        if (isScrollCapturing) {
            abortScrollCapture(restoreOverlays = true)
        }
        if (isRegionCropping) {
            abortRegionCrop(restoreOverlays = true)
        }
        hideTextFollowupInput()
        releaseForegroundForNewAction(forceCancelEvenIfTimedOut = false)
        paneModelPicker.visibility = View.GONE

        val effFollowup = isFollowup && hasFollowupContext()
        isRegionCropping = true
        regionCropRunId += 1
        val runId = regionCropRunId
        regionCropIsFollowup = effFollowup
        regionCropFollowupText = followupText
        regionCropPreserveCollapsed = preserveCollapsed

        // Hide all overlays cleanly and capture a frozen full-resolution frame
        captureManager.beginCleanCaptureWindow()
        rootView?.visibility = View.INVISIBLE
        quickDockView?.visibility = View.INVISIBLE

        mainHandler.postDelayed({
            if (!isRegionCropping || runId != regionCropRunId) return@postDelayed
            captureManager.finishCaptureBitmap { bmp ->
                if (!isRegionCropping || runId != regionCropRunId) {
                    if (bmp != null && !bmp.isRecycled) bmp.recycle()
                    return@finishCaptureBitmap
                }
                if (bmp == null || bmp.isRecycled) {
                    abortRegionCrop(restoreOverlays = true)
                    showError(
                        "框选截屏失败（未获取到画面帧），请重试",
                        reauth = false,
                        canReturnResult = effFollowup && sessionTurns.isNotEmpty()
                    )
                    return@finishCaptureBitmap
                }
                attachRegionCropOverlay(runId, bmp, effFollowup)
            }
        }, 180L)
    }

    private fun attachRegionCropOverlay(runId: Int, bmp: Bitmap, isFollowup: Boolean) {
        detachRegionCropOverlay(recycleBitmap = true)
        regionCropBitmap = bmp

        val overlay = LayoutInflater.from(this).inflate(R.layout.layout_region_crop, null) as OverlayRootLayout
        regionCropOverlayView = overlay
        overlay.onBackPressedWhileFocused = {
            abortRegionCrop(restoreOverlays = true)
            true
        }

        val cropView = overlay.findViewById<RegionCropView>(R.id.regionCropView)
        val tvHint = overlay.findViewById<TextView>(R.id.tvCropHint)
        val btnCancel = overlay.findViewById<View>(R.id.btnCropCancel)
        val btnReset = overlay.findViewById<View>(R.id.btnCropReset)
        val btnFull = overlay.findViewById<View>(R.id.btnCropFull)
        val btnConfirm = overlay.findViewById<TextView>(R.id.btnCropConfirm)

        tvHint.text = if (isFollowup) {
            "✂ 拖动框选补充区域 · 拖边角可微调"
        } else {
            "✂ 拖动框选题目区域 · 拖边角可微调"
        }
        btnConfirm.text = if (isFollowup) "✓ 发送补充" else "✓ 识别"

        fun syncConfirmEnabled(hasSel: Boolean) {
            btnConfirm.alpha = if (hasSel) 1.0f else 0.45f
        }
        cropView.onSelectionChanged = { hasSel -> syncConfirmEnabled(hasSel) }
        cropView.setPreviewBitmap(bmp)
        val savedRect = prefs.lastCropRect
        cropView.setNormalizedRect(savedRect)
        syncConfirmEnabled(savedRect != null)

        btnCancel.setOnClickListener {
            abortRegionCrop(restoreOverlays = true)
        }
        btnReset.setOnClickListener {
            cropView.clearSelection()
        }
        btnFull.setOnClickListener {
            cropView.selectFullScreen()
        }
        btnConfirm.setOnClickListener {
            val normRect = cropView.getNormalizedRect()
            if (normRect == null) {
                Toast.makeText(this, "请先在屏幕上拖动框选题目区域", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnConfirm.isEnabled = false
            btnConfirm.text = "处理中…"
            // Persist custom partial selections without letting full-screen fallback overwrite saved box
            val area = normRect.width() * normRect.height()
            if (area < 0.96f) {
                prefs.lastCropRect = normRect
            }
            val srcBmp = regionCropBitmap
            if (srcBmp == null || srcBmp.isRecycled) {
                abortRegionCrop(restoreOverlays = true)
                return@setOnClickListener
            }
            captureManager.cropAndEncodeBitmap(srcBmp, normRect, maxEdgePx = 1600, jpegQuality = 88) { encoded ->
                if (!isRegionCropping || runId != regionCropRunId) return@cropAndEncodeBitmap
                val fuFlag = regionCropIsFollowup
                val fuText = regionCropFollowupText
                val keepCollapsed = regionCropPreserveCollapsed
                abortRegionCrop(restoreOverlays = true)

                if (encoded == null || encoded.first.isEmpty()) {
                    showError(
                        "裁切编码失败，请重试",
                        reauth = false,
                        canReturnResult = fuFlag && sessionTurns.isNotEmpty()
                    )
                    return@cropAndEncodeBitmap
                }
                val (jpegBytes, jw, jh) = encoded
                lastCapturedImgWidth = jw
                lastCapturedImgHeight = jh
                dispatchCroppedSolve(
                    jpegBytes = jpegBytes,
                    isFollowup = fuFlag,
                    followupText = fuText,
                    preserveCollapsed = keepCollapsed
                )
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }
        try {
            windowManager.addView(overlay, params)
            overlay.isFocusableInTouchMode = true
            overlay.requestFocus()
        } catch (e: Throwable) {
            abortRegionCrop(restoreOverlays = true)
            Toast.makeText(this, "无法打开框选画布: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dispatchCroppedSolve(
        jpegBytes: ByteArray,
        isFollowup: Boolean,
        followupText: String?,
        preserveCollapsed: Boolean
    ) {
        val kb = (jpegBytes.size / 1024).coerceAtLeast(1)
        if (!isFollowup) {
            val prevSessionId = currentSessionId
            currentSessionId = null
            currentHistoryContext = null
            loadedHistoryBaseFollowupCount = 0
            currentHistoryRecordId = -1L
            currentQuestionText = ""
            lastValidBubbleAnswer = null
            sessionTurns.clear()

            activeRequestIsFollowup = false
            activeFollowupKindLabel = ""
            activeFollowupUserText = ""
            lastFailedFollowupText = null
            lastFailedFollowupHadImage = true
            lastFailedWasScroll = false
            lastFailedWasCrop = true

            executeSolveRequest(
                jpegPages = listOf(jpegBytes),
                sessionId = null,
                followupText = null,
                closeSessionId = prevSessionId,
                initialStatus = "正在上传框选截图 ($kb KB)…",
                preserveCollapsed = preserveCollapsed,
                autoClick = false
            )
        } else {
            if (!hasFollowupContext()) {
                dispatchCroppedSolve(jpegBytes, isFollowup = false, followupText = null, preserveCollapsed = preserveCollapsed)
                return
            }
            val sid = currentSessionId
            val histCtx = if (sid.isNullOrBlank()) currentHistoryContext else null
            activeRequestIsFollowup = true
            activeFollowupUserText = followupText.orEmpty()
            activeFollowupKindLabel = if (followupText.isNullOrBlank()) "框选截屏补充" else "文字+框选追问"
            lastFailedFollowupText = followupText
            lastFailedFollowupHadImage = true
            lastFailedWasScroll = false
            lastFailedWasCrop = true

            executeSolveRequest(
                jpegPages = listOf(jpegBytes),
                sessionId = sid,
                followupText = followupText,
                historyContext = histCtx,
                closeSessionId = null,
                initialStatus = "正在上传框选补充截图 ($kb KB)…",
                preserveCollapsed = preserveCollapsed,
                autoClick = false
            )
        }
    }

    private fun detachRegionCropOverlay(recycleBitmap: Boolean) {
        regionCropOverlayView?.let { v ->
            v.findViewById<RegionCropView>(R.id.regionCropView)?.setPreviewBitmap(null)
            try {
                windowManager.removeView(v)
            } catch (_: Throwable) {
            }
        }
        regionCropOverlayView = null
        if (recycleBitmap) {
            regionCropBitmap?.let { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            regionCropBitmap = null
        }
    }

    private fun abortRegionCrop(restoreOverlays: Boolean) {
        isRegionCropping = false
        regionCropRunId += 1
        detachRegionCropOverlay(recycleBitmap = true)
        if (restoreOverlays) {
            rootView?.visibility = View.VISIBLE
            quickDockView?.visibility = if (prefs.showQuickDock && prefs.quickDockVisibleCount() > 0 &&
                !isAutoPilotRunning && !isScrollCapturing
            ) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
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
        if (isAutoPilotRunning) {
            stopAutoPilot(reason = null, restoreOverlays = true)
        }
        if (isScrollCapturing) {
            abortScrollCapture(restoreOverlays = true)
        }
        if (isRegionCropping) {
            abortRegionCrop(restoreOverlays = true)
        }
        hideTextFollowupInput()
        releaseForegroundForNewAction(forceCancelEvenIfTimedOut = false)
        paneModelPicker.visibility = View.GONE

        val effFollowup = isFollowup && hasFollowupContext()
        isScrollCapturing = true
        scrollCaptureRunId += 1
        val runId = scrollCaptureRunId
        scrollPages.clear()
        scrollLastFingerprint = null
        scrollIsFollowup = effFollowup
        scrollFollowupText = followupText
        scrollPreserveCollapsed = preserveCollapsed
        scrollStopRequested = false
        scrollMaxPagesCurrent = prefs.scrollMaxPages.coerceAtLeast(1)
        scrollBusyFrame = false

        val a11y = SnapQuizScrollService.instance
        scrollAutoMode = (a11y != null)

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

                val prevFp = scrollLastFingerprint
                if (prevFp != null && PageChangeDetector.isScrollAtBottom(prevFp, frame.fingerprint)) {
                    Toast.makeText(
                        this,
                        "已到达页面底部，共截取 ${scrollPages.size} 页",
                        Toast.LENGTH_SHORT
                    ).show()
                    finishScrollCaptureAndSend()
                    return@finishCaptureFrame
                }

                scrollPages.add(frame.jpegBytes)
                scrollLastFingerprint = frame.fingerprint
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
                scrollLastFingerprint = frame.fingerprint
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
            currentHistoryContext = null
            loadedHistoryBaseFollowupCount = 0
            currentHistoryRecordId = -1L
            currentQuestionText = ""
            lastValidBubbleAnswer = null
            sessionTurns.clear()

            activeRequestIsFollowup = false
            activeFollowupKindLabel = ""
            activeFollowupUserText = ""
            lastFailedFollowupText = null
            lastFailedFollowupHadImage = true
            lastFailedWasScroll = true
            lastFailedWasCrop = false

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
                preserveCollapsed = preserveCollapsed,
                autoClick = false
            )
        } else {
            if (!hasFollowupContext()) {
                return
            }
            val sid = currentSessionId
            val histCtx = if (sid.isNullOrBlank()) currentHistoryContext else null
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
            lastFailedWasCrop = false

            executeSolveRequest(
                jpegPages = pages,
                sessionId = sid,
                followupText = fuText,
                historyContext = histCtx,
                closeSessionId = null,
                initialStatus = if (pages.size > 1) {
                    "正在上传 ${pages.size} 页滚屏补充截图 ($totalKb KB)…"
                } else {
                    "正在上传补充截图 ($totalKb KB)…"
                },
                preserveCollapsed = preserveCollapsed,
                autoClick = false
            )
        }
    }

    private fun abortScrollCapture(restoreOverlays: Boolean) {
        isScrollCapturing = false
        scrollCaptureRunId += 1
        scrollStopRequested = false
        scrollBusyFrame = false
        scrollPages.clear()
        scrollLastFingerprint = null
        detachScrollCaptureBar()
        if (restoreOverlays) {
            rootView?.visibility = View.VISIBLE
            quickDockView?.visibility = if (prefs.showQuickDock && prefs.quickDockVisibleCount() > 0 &&
                !isAutoPilotRunning && !isRegionCropping
            ) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
    }

    // ==================== Unified Solve Routing & History Persistence ====================

    private fun executeSolveRequest(
        jpegPages: List<ByteArray>,
        sessionId: String?,
        followupText: String?,
        closeSessionId: String?,
        initialStatus: String,
        preserveCollapsed: Boolean,
        autoClick: Boolean,
        historyContext: String? = null,
        overrideUnifiedModelId: String? = null,
        persistResultOnDone: Boolean = true,
        onAutoDone: ((SolveResult) -> Unit)? = null,
        onAutoError: ((String) -> Unit)? = null,
        onAutoSoftTimeout: ((Int) -> Unit)? = null
    ) {
        releaseForegroundForNewAction(forceCancelEvenIfTimedOut = false)
        paneModelPicker.visibility = View.GONE
        showAnalyzing(initialStatus, preserveCollapsed = preserveCollapsed)

        val isFu = !sessionId.isNullOrBlank() || !historyContext.isNullOrBlank()
        if (!isFu && jpegPages.isNotEmpty()) {
            lastRequestFirstImage = jpegPages.first()
        }

        val targetUnifiedId = overrideUnifiedModelId?.takeIf { it.isNotBlank() } ?: prefs.selectedUnifiedModelId
        val route = prefs.resolveRoute(targetUnifiedId)
        val modelShort = prefs.activeShortLabelFor(targetUnifiedId)
        val screenW = captureManager.displayWidth
        val screenH = captureManager.displayHeight
        val allowBg = prefs.allowBgContinueOnTimeout

        val reqId = ++nextSolveRequestId
        val ctx = SolveRequestContext(
            requestId = reqId,
            isFollowup = isFu,
            parentSessionId = sessionId,
            parentHistoryRecordId = if (isFu) currentHistoryRecordId else -1L,
            parentBaseFollowupCount = if (isFu) loadedHistoryBaseFollowupCount else 0,
            parentQuestionText = if (isFu) currentQuestionText else "",
            parentTurnsSnapshot = if (isFu) ArrayList(sessionTurns) else emptyList(),
            followupKindLabel = if (isFu) activeFollowupKindLabel else "",
            followupUserText = if (isFu) activeFollowupUserText else "",
            firstImageJpeg = if (!isFu) jpegPages.firstOrNull() else null,
            usedUnifiedModelId = targetUnifiedId,
            modelShortLabel = modelShort,
            isAutoMode = autoClick,
            allowBgContinue = allowBg,
            route = route
        )
        foregroundCtx = ctx

        fun isForegroundOwner(): Boolean =
            !ctx.detachedToBackground && foregroundCtx?.requestId == ctx.requestId

        fun finishContextCleanup() {
            ctx.finished = true
            ctx.softTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            ctx.softTimeoutRunnable = null
            backgroundContexts.remove(ctx.requestId)
            if (foregroundCtx?.requestId == ctx.requestId) {
                foregroundCtx = null
            }
        }

        fun triggerSoftTimeoutUi(taskId: String?, elapsedSec: Int, msg: String) {
            if (ctx.finished || ctx.hasSoftTimedOut) return
            ctx.hasSoftTimedOut = true
            ctx.softTimeoutElapsedSec = elapsedSec
            if (!taskId.isNullOrBlank()) ctx.serverTaskId = taskId
            ctx.softTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            ctx.softTimeoutRunnable = null

            if (!isForegroundOwner()) return
            if (onAutoSoftTimeout != null) {
                onAutoSoftTimeout.invoke(elapsedSec)
            } else {
                showSoftTimeoutError(elapsedSec, msg, canReturnResult = ctx.isFollowup && sessionTurns.isNotEmpty())
            }
        }

        // For Custom Direct APIs (no SnapQuiz server timer), schedule a matching 150s client-side soft timeout
        if (allowBg && route is SolveRoute.CustomApi) {
            val r = Runnable {
                triggerSoftTimeoutUi(
                    taskId = null,
                    elapsedSec = DIRECT_SOFT_TIMEOUT_SEC,
                    msg = "答题已超过 ${DIRECT_SOFT_TIMEOUT_SEC}s，仍在后台继续运行（完成后自动写入历史；未点击重试将自动显示）"
                )
            }
            ctx.softTimeoutRunnable = r
            mainHandler.postDelayed(r, DIRECT_SOFT_TIMEOUT_SEC * 1000L)
        }

        val listener = object : SolveStreamListener {
            override fun onTaskStarted(taskId: String, softTimeoutSec: Int) {
                mainHandler.post {
                    ctx.serverTaskId = taskId
                }
            }

            override fun onSoftTimeout(taskId: String?, elapsedSec: Int, message: String) {
                mainHandler.post {
                    triggerSoftTimeoutUi(taskId, elapsedSec, message)
                }
            }

            override fun onStatus(stage: String, message: String) {
                mainHandler.post {
                    if (!isForegroundOwner()) return@post
                    if (paneAnalyzing.visibility == View.VISIBLE) {
                        tvStageStatus.text = message
                    } else if (ctx.hasSoftTimedOut && paneError.visibility == View.VISIBLE) {
                        tvErrorMsg.text = buildSoftTimeoutBanner(ctx.softTimeoutElapsedSec, message)
                    }
                    if (isAutoPilotRunning && onAutoDone != null) {
                        updateAutoPilotBar("🤖 第 ${autoQuestionsCompleted + 1} 题 [$modelShort] · $message")
                    }
                }
            }

            override fun onDelta(deltaText: String) {
                mainHandler.post {
                    if (!isForegroundOwner()) return@post
                    streamBuffer.append(deltaText)
                    if (paneAnalyzing.visibility == View.VISIBLE) {
                        scheduleStreamPreviewFlush()
                    } else if (ctx.hasSoftTimedOut && paneError.visibility == View.VISIBLE) {
                        tvErrorMsg.text = buildSoftTimeoutBanner(
                            ctx.softTimeoutElapsedSec,
                            "正在输出解答（已接收 ${streamBuffer.length} 字）…"
                        )
                    }
                }
            }

            override fun onDone(result: SolveResult) {
                mainHandler.post {
                    val wasForeground = isForegroundOwner()
                    val wasSoftTimedOut = ctx.hasSoftTimedOut
                    finishContextCleanup()

                    if (wasForeground) {
                        if (persistResultOnDone) {
                            ctx.persistedToHistory = true
                            handleSolveDone(
                                res = result,
                                isAutoMode = autoClick,
                                usedUnifiedModelId = targetUnifiedId,
                                firstImageOverride = ctx.firstImageJpeg
                            )
                            if (wasSoftTimedOut) {
                                Toast.makeText(
                                    this@FloatingQuizService,
                                    "✓ 超时题目已完成并自动显示",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        onAutoDone?.invoke(result)
                    } else if (ctx.allowBgContinue && !ctx.persistedToHistory) {
                        // User already clicked Retry or moved to another question:
                        // silently write the full result to history without disturbing foreground UI!
                        ctx.persistedToHistory = true
                        persistDetachedBackgroundResult(ctx, result)
                        val ansTag = extractBubbleAnswer(result.answer) ?: "详见历史记录"
                        Toast.makeText(
                            this@FloatingQuizService,
                            "✓ 后台超时题目已完成并写入历史（$ansTag）",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }

            override fun onError(message: String) {
                mainHandler.post {
                    val wasForeground = isForegroundOwner()
                    finishContextCleanup()

                    if (!wasForeground) {
                        if (ctx.allowBgContinue && ctx.hasSoftTimedOut) {
                            Toast.makeText(
                                this@FloatingQuizService,
                                "⚠ 后台超时题目最终失败：${message.take(40)}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        return@post
                    }

                    if (onAutoError != null) {
                        onAutoError.invoke(message)
                    } else {
                        showError(
                            message,
                            reauth = false,
                            canReturnResult = ctx.isFollowup && sessionTurns.isNotEmpty()
                        )
                    }
                }
            }
        }

        val job = when (route) {
            is SolveRoute.CustomApi -> {
                serviceScope.launch {
                    directClient.solveBlocking(
                        profile = route.profile,
                        modelId = route.rawModelId,
                        jpegPages = jpegPages,
                        sessionId = sessionId,
                        followupText = followupText,
                        historyContext = historyContext,
                        closeSessionId = closeSessionId,
                        autoClick = autoClick,
                        screenWidth = screenW,
                        screenHeight = screenH,
                        continueOnTimeout = allowBg,
                        hardTimeoutMs = BG_HARD_TIMEOUT_MS,
                        handle = ctx.handle,
                        listener = listener
                    )
                }
            }
            is SolveRoute.SelfHosted -> {
                val url = prefs.serverUrl
                val token = prefs.apiToken
                val bridgeGroup = prefs.bridgeGroupId
                val bridgeMode = prefs.bridgeMode
                val allowTools = prefs.allowTools

                serviceScope.launch {
                    apiClient.solveBlocking(
                        serverUrl = url,
                        token = token,
                        model = route.serverModelId,
                        bridgeGroupId = bridgeGroup,
                        bridgeMode = bridgeMode,
                        jpegPages = jpegPages,
                        sessionId = sessionId,
                        followupText = followupText,
                        historyContext = historyContext,
                        closeSessionId = closeSessionId,
                        allowTools = allowTools,
                        autoClick = autoClick,
                        screenWidth = screenW,
                        screenHeight = screenH,
                        continueOnTimeout = allowBg,
                        handle = ctx.handle,
                        listener = listener
                    )
                }
            }
        }
        ctx.job = job
    }

    private fun cancelSolve() {
        releaseForegroundForNewAction(forceCancelEvenIfTimedOut = true)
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
        cancelPendingStreamFlush()
        if (!preserveCollapsed) {
            setCollapsed(false)
        }
        streamBuffer.setLength(0)
        updateBubble(BubbleMode.BUSY, "…")
        tvStageStatus.text = initialStatus
        tvStreamPreview.text = ""
        svStreamPreview.visibility = View.GONE
        applyAdaptiveLayoutBounds()
        paneIdle.visibility = View.GONE
        paneAnalyzing.visibility = View.VISIBLE
        paneResult.visibility = View.GONE
        paneError.visibility = View.GONE
        scheduleClampOverlayWithinScreen()
    }

    private fun handleSolveDone(
        res: SolveResult,
        isAutoMode: Boolean,
        usedUnifiedModelId: String = prefs.selectedUnifiedModelId,
        firstImageOverride: ByteArray? = null
    ) {
        if (res.sessionId.isNotBlank()) {
            currentSessionId = res.sessionId
            currentHistoryContext = null
        }
        val effectiveUnifiedId = if (usedUnifiedModelId.startsWith(ProviderProfile.CUSTOM_PREFIX)) {
            usedUnifiedModelId
        } else {
            res.model.ifBlank { usedUnifiedModelId }
        }
        val isFollowup = (res.isFollowup || activeRequestIsFollowup) && sessionTurns.isNotEmpty()
        if (!isFollowup) {
            sessionTurns.clear()
            loadedHistoryBaseFollowupCount = 0
            currentQuestionText = res.question
        } else if (res.question.isNotBlank()) {
            currentQuestionText = HistoryQueryHelper.mergeQuestionText(currentQuestionText, res.question)
        }

        val turnIdx = if (isFollowup) sessionTurns.size + 1 else 1
        sessionTurns.add(
            TurnRecord(
                turnIndex = turnIdx,
                kindLabel = if (isFollowup) activeFollowupKindLabel.ifBlank { "追问" } else "首轮",
                userText = if (isFollowup) activeFollowupUserText else "",
                model = effectiveUnifiedId,
                question = res.question,
                answer = res.answer,
                explanation = res.explanation,
                rawText = res.rawText,
                durationSeconds = res.durationSeconds,
                warmHit = res.warmHit,
                toolCallsUsed = res.toolCallsUsed
            )
        )

        val totalFollowups = loadedHistoryBaseFollowupCount + (sessionTurns.size - 1).coerceAtLeast(0)
        val combinedExp = buildCombinedExplanationText()
        persistToLocalHistory(
            isFollowup = isFollowup,
            res = res,
            effectiveUnifiedId = effectiveUnifiedId,
            combinedExp = combinedExp,
            questionText = currentQuestionText,
            followupCount = totalFollowups,
            isAutoMode = isAutoMode,
            firstImageOverride = firstImageOverride
        )

        renderResult(res.bridge, combinedExp = combinedExp, scrollToBottom = isFollowup)
    }

    private fun persistDetachedBackgroundResult(ctx: SolveRequestContext, res: SolveResult) {
        val effectiveUnifiedId = if (ctx.usedUnifiedModelId.startsWith(ProviderProfile.CUSTOM_PREFIX)) {
            ctx.usedUnifiedModelId
        } else {
            res.model.ifBlank { ctx.usedUnifiedModelId }
        }
        val providerName = prefs.getActiveProviderName(effectiveUnifiedId)
        val modelLabel = prefs.activeShortLabelFor(effectiveUnifiedId)
        val bridgeRef = res.bridge?.ref.orEmpty()
        val isFollowupWithParent = ctx.isFollowup && ctx.parentHistoryRecordId > 0L

        if (!isFollowupWithParent) {
            val exp = res.explanation.ifBlank { res.rawText }
            serviceScope.launch {
                try {
                    historyStore.insertRecord(
                        providerName = providerName,
                        modelId = effectiveUnifiedId,
                        modelLabel = modelLabel,
                        question = res.question,
                        answer = res.answer,
                        explanation = exp,
                        firstImageJpeg = ctx.firstImageJpeg,
                        bridgeRef = bridgeRef,
                        isAutoMode = ctx.isAutoMode
                    )
                } catch (_: Throwable) {
                }
            }
            return
        }

        val mergedTurns = ArrayList(ctx.parentTurnsSnapshot)
        mergedTurns.add(
            TurnRecord(
                turnIndex = mergedTurns.size + 1,
                kindLabel = ctx.followupKindLabel.ifBlank { "追问" },
                userText = ctx.followupUserText,
                model = effectiveUnifiedId,
                question = res.question,
                answer = res.answer,
                explanation = res.explanation,
                rawText = res.rawText,
                durationSeconds = res.durationSeconds,
                warmHit = res.warmHit,
                toolCallsUsed = res.toolCallsUsed
            )
        )
        val combinedExp = buildCombinedExplanationFrom(mergedTurns, baseFollowupCount = ctx.parentBaseFollowupCount)
        val updatedQ = HistoryQueryHelper.mergeQuestionText(ctx.parentQuestionText, res.question)
        val fuCount = ctx.parentBaseFollowupCount + (mergedTurns.size - 1).coerceAtLeast(1)
        val turnsJson = serializeSessionTurnsForHistory(mergedTurns, updatedQ, bridgeRef)
        serviceScope.launch {
            try {
                historyStore.updateFollowup(
                    recordId = ctx.parentHistoryRecordId,
                    latestAnswer = res.answer,
                    combinedExplanation = combinedExp,
                    updatedQuestion = updatedQ,
                    followupCount = fuCount,
                    bridgeRef = bridgeRef,
                    turnsJson = turnsJson
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun serializeSessionTurnsForHistory(
        turns: List<TurnRecord>,
        fullQuestion: String,
        bridgeRef: String
    ): String {
        if (turns.isEmpty()) return ""
        val baseQ = HistoryThreadCodec.extractBaseQuestion(fullQuestion)
        val mapped = turns.mapIndexed { idx, t ->
            HistoryTurn(
                turnIndex = idx,
                kindLabel = if (idx == 0) "首轮" else t.kindLabel.ifBlank { "追问" },
                modelId = t.model,
                modelLabel = prefs.activeShortLabelFor(t.model),
                userText = t.userText,
                addedQuestion = if (idx == 0) baseQ else t.question,
                answer = t.answer,
                explanation = t.explanation.ifBlank { t.rawText },
                createdAt = t.createdAt,
                durationSeconds = t.durationSeconds,
                bridgeRef = bridgeRef
            )
        }
        return HistoryThreadCodec.serializeTurns(mapped)
    }

    private fun persistToLocalHistory(
        isFollowup: Boolean,
        res: SolveResult,
        effectiveUnifiedId: String,
        combinedExp: String,
        questionText: String,
        followupCount: Int,
        isAutoMode: Boolean,
        firstImageOverride: ByteArray? = null
    ) {
        val providerName = prefs.getActiveProviderName(effectiveUnifiedId)
        val modelLabel = prefs.activeShortLabelFor(effectiveUnifiedId)
        val bridgeRef = res.bridge?.ref.orEmpty()
        val thumbSrc = if (!isFollowup) (firstImageOverride ?: lastRequestFirstImage) else null
        val turnsSnapshot = ArrayList(sessionTurns)
        val turnsJson = serializeSessionTurnsForHistory(turnsSnapshot, questionText, bridgeRef)

        serviceScope.launch {
            try {
                if (!isFollowup || currentHistoryRecordId <= 0L) {
                    val newId = historyStore.insertRecord(
                        providerName = providerName,
                        modelId = effectiveUnifiedId,
                        modelLabel = modelLabel,
                        question = questionText,
                        answer = res.answer,
                        explanation = combinedExp,
                        firstImageJpeg = thumbSrc,
                        bridgeRef = bridgeRef,
                        isAutoMode = isAutoMode,
                        turnsJson = turnsJson
                    )
                    currentHistoryRecordId = newId
                } else {
                    historyStore.updateFollowup(
                        recordId = currentHistoryRecordId,
                        latestAnswer = res.answer,
                        combinedExplanation = combinedExp,
                        updatedQuestion = questionText,
                        followupCount = followupCount,
                        bridgeRef = bridgeRef,
                        turnsJson = turnsJson
                    )
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun restoreResultPane() {
        if (sessionTurns.isEmpty()) {
            showIdle()
            return
        }
        cancelPendingStreamFlush()
        val bubble = lastValidBubbleAnswer
        if (bubble != null) {
            updateBubble(BubbleMode.ANSWER_GREEN, bubble)
        } else {
            updateBubble(BubbleMode.IDLE, "题")
        }
        applyAdaptiveLayoutBounds()
        paneIdle.visibility = View.GONE
        paneAnalyzing.visibility = View.GONE
        paneResult.visibility = View.VISIBLE
        paneError.visibility = View.GONE
        svResultBody.post { updateJumpSectionPill(svResultBody.scrollY) }
        scheduleClampOverlayWithinScreen()
    }

    private fun renderResult(bridge: BridgeInfo?, combinedExp: String, scrollToBottom: Boolean) {
        val latest = sessionTurns.lastOrNull() ?: return
        cancelPendingStreamFlush()
        tvFloatModel.text = "${prefs.activeShortLabelFor(latest.model)} ▾"

        val warmTag = if (latest.warmHit) "⚡" else ""
        val toolTag = if (latest.toolCallsUsed > 0) " · 🛠${latest.toolCallsUsed}" else ""
        tvDuration.text = String.format(Locale.US, "%s%.1fs%s", warmTag, latest.durationSeconds, toolTag)

        val totalFollowups = loadedHistoryBaseFollowupCount + (sessionTurns.size - 1).coerceAtLeast(0)
        if (totalFollowups > 0) {
            tvTurnBadge.text = "追问$totalFollowups"
            tvTurnBadge.visibility = View.VISIBLE
        } else {
            tvTurnBadge.visibility = View.GONE
        }

        val renderedAnswer = latest.answer.ifBlank { "（详见解析）" }
        tvAnswer.text = renderedAnswer
        tvExplanation.text = combinedExp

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

        val usedRoute = prefs.resolveRoute(latest.model)
        tvBridgeStatus.text = when {
            currentHistoryContext != null ->
                "📌 已载入历史记录 · 可直接文字/截屏/框选/滚屏继续追问"
            usedRoute is SolveRoute.CustomApi -> "✓ 直连 ${usedRoute.profile.name} · 已存本机历史记录"
            bridge == null -> "✓ 已存本机历史记录（未返回 Bridge 信息）"
            bridge.ok -> {
                val noPart = if (bridge.questionNo > 0) "第${bridge.questionNo}题" else ""
                val fuPart = if (totalFollowups > 0) " · 含${totalFollowups}次追问" else ""
                "✓ 已同步 logai Bridge: ${bridge.ref} ($noPart$fuPart) · 已存历史"
            }
            else -> "⚠ Bridge 归档失败（已存本机历史与服务端留档）: ${bridge.error}"
        }

        applyAdaptiveLayoutBounds()
        paneIdle.visibility = View.GONE
        paneAnalyzing.visibility = View.GONE
        paneResult.visibility = View.VISIBLE
        paneError.visibility = View.GONE

        val answerIsLong = OverlayLayoutBudget.isLongAnswer(renderedAnswer)
        svResultBody.post {
            if (scrollToBottom && !answerIsLong) {
                svResultBody.fullScroll(ScrollView.FOCUS_DOWN)
            } else {
                svResultBody.scrollTo(0, 0)
            }
            updateJumpSectionPill(svResultBody.scrollY)
            scheduleClampOverlayWithinScreen()
        }
    }

    private fun buildCombinedExplanationText(): String =
        buildCombinedExplanationFrom(sessionTurns, baseFollowupCount = loadedHistoryBaseFollowupCount)

    private fun buildCombinedExplanationFrom(
        turns: List<TurnRecord>,
        baseFollowupCount: Int = 0
    ): String {
        if (turns.isEmpty()) return ""
        val sb = StringBuilder()
        turns.forEachIndexed { idx, turn ->
            val body = turn.explanation.ifBlank { turn.rawText }
            if (idx == 0) {
                sb.append(body)
            } else {
                sb.append("\n\n──────────────\n")
                sb.append("▸ 追问 ${baseFollowupCount + idx}（${turn.kindLabel} · ${prefs.activeShortLabelFor(turn.model)}）\n")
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

    private fun loadHistoryRecordInternal(rec: HistoryRecord) {
        mainHandler.post {
            if (rootView == null) return@post
            if (isAutoPilotRunning) {
                stopAutoPilot(reason = null, restoreOverlays = true)
            }
            if (isScrollCapturing) {
                abortScrollCapture(restoreOverlays = true)
            }
            if (isRegionCropping) {
                abortRegionCrop(restoreOverlays = true)
            }
            releaseForegroundForNewAction(forceCancelEvenIfTimedOut = false)
            hideTextFollowupInput()

            val prevSid = currentSessionId
            if (!prevSid.isNullOrBlank()) {
                directClient.closeSession(prevSid)
                if (prefs.isSelfHostedConfigured()) {
                    val url = prefs.serverUrl
                    val token = prefs.apiToken
                    serviceScope.launch {
                        apiClient.closeSession(url, token, prevSid)
                    }
                }
            }

            val resolvedTurns = HistoryThreadCodec.resolveTurns(rec)
            currentSessionId = null
            currentHistoryRecordId = rec.id
            loadedHistoryBaseFollowupCount = 0
            currentQuestionText = rec.question
            currentHistoryContext = HistoryQueryHelper.buildHistoryContextFromTurns(
                question = rec.question,
                turns = resolvedTurns,
                fallbackAnswer = rec.answer
            )
            lastValidBubbleAnswer = extractBubbleAnswer(rec.answer)

            activeRequestIsFollowup = false
            activeFollowupKindLabel = ""
            activeFollowupUserText = ""
            lastFailedFollowupText = null
            lastFailedFollowupHadImage = false
            lastFailedWasScroll = false
            lastFailedWasCrop = false

            val defaultModel = rec.modelId.ifBlank { prefs.selectedUnifiedModelId }
            sessionTurns.clear()
            if (resolvedTurns.isNotEmpty()) {
                resolvedTurns.forEachIndexed { idx, ht ->
                    val turnAns = if (idx == resolvedTurns.lastIndex && ht.answer.isBlank()) {
                        rec.answer
                    } else {
                        ht.answer
                    }
                    sessionTurns.add(
                        TurnRecord(
                            turnIndex = idx + 1,
                            kindLabel = ht.kindLabel.ifBlank { if (idx == 0) "首轮" else "追问" },
                            userText = ht.userText,
                            model = ht.modelId.ifBlank { defaultModel },
                            question = if (idx == 0) HistoryThreadCodec.extractBaseQuestion(rec.question) else ht.addedQuestion,
                            answer = turnAns,
                            explanation = ht.explanation,
                            rawText = ht.explanation,
                            durationSeconds = ht.durationSeconds,
                            warmHit = false,
                            toolCallsUsed = 0,
                            createdAt = if (ht.createdAt > 0L) ht.createdAt else rec.createdAt
                        )
                    )
                }
            } else {
                sessionTurns.add(
                    TurnRecord(
                        turnIndex = 1,
                        kindLabel = "首轮",
                        userText = "",
                        model = defaultModel,
                        question = rec.question,
                        answer = rec.answer,
                        explanation = rec.explanation,
                        rawText = rec.explanation,
                        durationSeconds = 0.0,
                        warmHit = false,
                        toolCallsUsed = 0,
                        createdAt = rec.createdAt
                    )
                )
            }

            setCollapsed(false)
            val bridge = if (rec.bridgeRef.isNotBlank()) {
                BridgeInfo(
                    ok = true,
                    ref = rec.bridgeRef,
                    shortRef = "",
                    name = "",
                    contentUrl = "",
                    questionNo = 0,
                    error = ""
                )
            } else {
                null
            }
            val displayExp = buildCombinedExplanationText().ifBlank { rec.explanation }
            renderResult(bridge = bridge, combinedExp = displayExp, scrollToBottom = false)
            tvFloatModel.text = "${prefs.activeShortLabelFor(prefs.getActiveModelId())} ▾"
            tvDuration.text = if (rec.forkedFromId > 0L) "⑂ 分支记录" else "历史记录"
        }
    }

    private fun buildSoftTimeoutBanner(elapsedSec: Int, liveStatus: String? = null): String {
        val base = "⏱ 答题已超过 ${elapsedSec}s，仍在后台继续运行中…\n" +
            "完成后会自动写入完整历史；若未点击「重试」，出结果后将自动显示在此界面。"
        val status = liveStatus?.trim().orEmpty()
        return if (status.isNotEmpty()) "$base\n\n当前状态：$status" else base
    }

    private fun showSoftTimeoutError(elapsedSec: Int, message: String, canReturnResult: Boolean) {
        hideTextFollowupInput()
        cancelPendingStreamFlush()
        updateBubble(BubbleMode.BUSY, "⏳")
        tvErrorMsg.setTextColor(0xFFFDE68A.toInt())
        tvErrorMsg.text = if (message.contains("后台继续运行")) {
            buildSoftTimeoutBanner(elapsedSec)
        } else {
            "⏱ $message\n\n完成后会自动写入完整历史；若未点击「重试」，出结果后将自动显示在此界面。"
        }
        btnErrorBack.text = if (canReturnResult) "返回原题" else "返回"
        btnErrorRetry.text = if (canReturnResult) "重试追问" else "重试截屏答题"
        applyAdaptiveLayoutBounds()
        paneIdle.visibility = View.GONE
        paneAnalyzing.visibility = View.GONE
        paneResult.visibility = View.GONE
        paneError.visibility = View.VISIBLE
        svErrorMsg.post { svErrorMsg.scrollTo(0, 0) }
        scheduleClampOverlayWithinScreen()
    }

    private fun showError(msg: String, reauth: Boolean, canReturnResult: Boolean) {
        hideTextFollowupInput()
        cancelPendingStreamFlush()
        updateBubble(BubbleMode.IDLE, "!")
        tvErrorMsg.setTextColor(0xFFFCA5A5.toInt())
        tvErrorMsg.text = msg
        btnErrorBack.text = if (canReturnResult) "返回原题" else "返回"
        btnErrorRetry.text = when {
            reauth -> "重新授权截屏"
            canReturnResult -> "重试追问"
            else -> "重试截屏答题"
        }
        applyAdaptiveLayoutBounds()
        paneIdle.visibility = View.GONE
        paneAnalyzing.visibility = View.GONE
        paneResult.visibility = View.GONE
        paneError.visibility = View.VISIBLE
        svErrorMsg.post { svErrorMsg.scrollTo(0, 0) }
        scheduleClampOverlayWithinScreen()
    }

    private fun setTemporarilyHiddenInternal(hidden: Boolean) {
        mainHandler.post {
            if (isScrollCapturing || isAutoPilotRunning || isRegionCropping) return@post
            rootView?.visibility = if (hidden) View.GONE else View.VISIBLE
            if (!hidden && !isCollapsed) {
                applyAdaptiveLayoutBounds()
                scheduleClampOverlayWithinScreen()
            }
            quickDockView?.visibility = if (hidden || !prefs.showQuickDock || prefs.quickDockVisibleCount() <= 0) {
                View.GONE
            } else {
                View.VISIBLE
            }
        }
    }

    private fun refreshQuickDockConfigInternal() {
        mainHandler.post {
            applyQuickDockItems()
        }
    }

    private fun refreshModelListInternal() {
        mainHandler.post {
            refreshModelBadgeAndChips()
        }
    }

    override fun onDestroy() {
        isRunning = false
        if (activeInstance === this) {
            activeInstance = null
        }
        val sidToClose = currentSessionId
        if (!sidToClose.isNullOrBlank()) {
            directClient.closeSession(sidToClose)
            if (prefs.isSelfHostedConfigured()) {
                val url = prefs.serverUrl
                val token = prefs.apiToken
                Thread {
                    apiClient.closeSession(url, token, sidToClose)
                }.start()
            }
        }
        stopAutoPilot(reason = null, restoreOverlays = false)
        abortScrollCapture(restoreOverlays = false)
        abortRegionCrop(restoreOverlays = false)
        hideTextFollowupInput()
        cancelAllPendingSolves()
        serviceScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        captureManager.destroy()
        historyStore.close()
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
        if (screenWakeReceiverRegistered) {
            try {
                unregisterReceiver(screenWakeReceiver)
            } catch (_: Throwable) {
            }
            screenWakeReceiverRegistered = false
        }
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
        private const val AUTO_PAGE_TURN_RETRIES = 2
        private const val DIRECT_SOFT_TIMEOUT_SEC = 150
        private const val BG_HARD_TIMEOUT_MS = 900_000
        private const val STREAM_PREVIEW_FLUSH_INTERVAL_MS = 80L

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        private var activeInstance: FloatingQuizService? = null

        fun setOverlayTemporarilyHidden(hidden: Boolean) {
            activeInstance?.setTemporarilyHiddenInternal(hidden)
        }

        fun refreshQuickDockVisibility(@Suppress("UNUSED_PARAMETER") show: Boolean) {
            activeInstance?.refreshQuickDockConfigInternal()
        }

        fun refreshQuickDockConfig() {
            activeInstance?.refreshQuickDockConfigInternal()
        }

        fun refreshModelList() {
            activeInstance?.refreshModelListInternal()
        }

        fun loadHistoryRecord(record: HistoryRecord): Boolean {
            val inst = activeInstance ?: return false
            inst.loadHistoryRecordInternal(record)
            return true
        }

        private val PREFIX_STRIP_RE = Regex("^(?:答案|正确答案|最终答案|选|选择|选项)\\s*[:：为是]?\\s*")
        private val MULTI_CHOICE_RE = Regex("^([A-H])(?:\\s*[,，、/\\s]+([A-H])){1,5}(?:\\b|[.。、\\s]|$)")
        private val COMPACT_CHOICE_RE = Regex("^([A-H]{1,6})(?:\\s*$|\\s*[.。、:：)）\\s])")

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

            when {
                cleaned.startsWith("正确") || cleaned == "对" || cleaned == "√" ||
                    cleaned.equals("true", ignoreCase = true) || cleaned == "T" -> return "对"
                cleaned.startsWith("错误") || cleaned == "错" || cleaned == "×" ||
                    cleaned.equals("false", ignoreCase = true) || cleaned == "F" -> return "错"
            }

            MULTI_CHOICE_RE.find(cleaned)?.let { m ->
                val letters = m.value.filter { it in 'A'..'H' }
                if (letters.isNotEmpty()) return letters
            }

            COMPACT_CHOICE_RE.find(cleaned)?.let { m ->
                val letters = m.groupValues[1]
                if (letters.isNotEmpty()) return letters
            }

            val compact = cleaned.replace(" ", "")
            return if (compact.length <= 5) {
                compact
            } else {
                compact.take(4) + "…"
            }
        }
    }
}
