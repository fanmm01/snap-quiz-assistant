package com.snapquiz.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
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
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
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

    private lateinit var prefs: Prefs
    private lateinit var windowManager: WindowManager
    private lateinit var captureManager: ScreenCaptureManager
    private val apiClient = ApiClient()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var solveJob: Job? = null

    private var rootView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    // UI views
    private lateinit var bubbleContainer: View
    private lateinit var tvBubbleLabel: TextView
    private lateinit var cardContainer: View
    private lateinit var headerBar: View
    private lateinit var tvFloatModel: TextView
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

    private lateinit var tvDuration: TextView
    private lateinit var tvAnswer: TextView
    private lateinit var svExplanation: MaxHeightScrollView
    private lateinit var tvExplanation: TextView
    private lateinit var btnToggleQuestion: TextView
    private lateinit var tvQuestionText: TextView
    private lateinit var tvBridgeStatus: TextView

    private lateinit var tvErrorMsg: TextView
    private lateinit var btnErrorRetry: Button

    private var isCollapsed = false
    private var needsReauth = false
    private val streamBuffer = StringBuilder()

    private enum class BubbleMode { IDLE, BUSY, ANSWER_GREEN }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs = Prefs(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        captureManager = ScreenCaptureManager(this) {
            needsReauth = true
            apiClient.cancelCurrent()
            showError("录屏会话已结束，请重新授权截屏权限", reauth = true)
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

        val view = LayoutInflater.from(this).inflate(R.layout.layout_floating_quiz, null)
        rootView = view

        bubbleContainer = view.findViewById(R.id.bubbleContainer)
        tvBubbleLabel = view.findViewById(R.id.tvBubbleLabel)
        cardContainer = view.findViewById(R.id.cardContainer)
        headerBar = view.findViewById(R.id.headerBar)
        tvFloatModel = view.findViewById(R.id.tvFloatModel)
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

        tvDuration = view.findViewById(R.id.tvDuration)
        tvAnswer = view.findViewById(R.id.tvAnswer)
        svExplanation = view.findViewById(R.id.svExplanation)
        tvExplanation = view.findViewById(R.id.tvExplanation)
        btnToggleQuestion = view.findViewById(R.id.btnToggleQuestion)
        tvQuestionText = view.findViewById(R.id.tvQuestionText)
        tvBridgeStatus = view.findViewById(R.id.tvBridgeStatus)

        tvErrorMsg = view.findViewById(R.id.tvErrorMsg)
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

        // Button handlers
        view.findViewById<View>(R.id.btnCollapse).setOnClickListener { setCollapsed(true) }
        view.findViewById<View>(R.id.btnResultCollapse).setOnClickListener { setCollapsed(true) }
        view.findViewById<View>(R.id.btnClose).setOnClickListener { stopSelf() }
        view.findViewById<View>(R.id.btnStartSolve).setOnClickListener { triggerCaptureAndSolve() }
        view.findViewById<View>(R.id.btnNextQuestion).setOnClickListener { triggerCaptureAndSolve() }
        view.findViewById<View>(R.id.btnCancelSolve).setOnClickListener { cancelSolveAndReturnIdle() }
        view.findViewById<View>(R.id.btnErrorBack).setOnClickListener { showIdle() }
        btnErrorRetry.setOnClickListener {
            if (needsReauth) {
                val i = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                startActivity(i)
                stopSelf()
            } else {
                triggerCaptureAndSolve()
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
        row.addView(chip, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = (6 * density).toInt() })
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

    private fun triggerCaptureAndSolve() {
        if (!captureManager.isActive) {
            needsReauth = true
            showError("录屏会话未就绪，请重新授权截屏权限", reauth = true)
            return
        }

        solveJob?.cancel()
        apiClient.cancelCurrent()
        streamBuffer.setLength(0)
        paneModelPicker.visibility = View.GONE

        val root = rootView ?: return
        setCollapsed(false)
        updateBubble(BubbleMode.BUSY, "…")

        // Step 1: Begin clean frame window & hide overlay
        captureManager.beginCleanCaptureWindow()
        root.visibility = View.INVISIBLE

        // Step 2: Wait ~160ms for compositor to paint clean frame without overlay
        mainHandler.postDelayed({
            captureManager.finishCaptureAsJpeg { jpegBytes ->
                // Step 3: Immediately restore overlay
                root.visibility = View.VISIBLE
                if (jpegBytes == null || jpegBytes.isEmpty()) {
                    showError("截屏失败（未获取到画面帧），请重试", reauth = false)
                    return@finishCaptureAsJpeg
                }
                startSolveRequest(jpegBytes)
            }
        }, 160L)
    }

    private fun startSolveRequest(jpegBytes: ByteArray) {
        showAnalyzing("正在上传截图 (${jpegBytes.size / 1024} KB)…")
        val url = prefs.serverUrl
        val token = prefs.apiToken
        val model = prefs.modelId
        val bridgeGroup = prefs.bridgeGroupId
        val bridgeMode = prefs.bridgeMode

        solveJob = serviceScope.launch {
            apiClient.solveScreenshotBlocking(
                serverUrl = url,
                token = token,
                model = model,
                bridgeGroupId = bridgeGroup,
                bridgeMode = bridgeMode,
                jpegBytes = jpegBytes,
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
                            showResult(result)
                        }
                    }

                    override fun onError(message: String) {
                        mainHandler.post {
                            showError(message, reauth = false)
                        }
                    }
                }
            )
        }
    }

    private fun cancelSolveAndReturnIdle() {
        solveJob?.cancel()
        apiClient.cancelCurrent()
        showIdle()
    }

    private fun showIdle() {
        updateBubble(BubbleMode.IDLE, "题")
        paneIdle.visibility = View.VISIBLE
        paneAnalyzing.visibility = View.GONE
        paneResult.visibility = View.GONE
        paneError.visibility = View.GONE
    }

    private fun showAnalyzing(initialStatus: String) {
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

    private fun showResult(res: SolveResult) {
        tvFloatModel.text = "${prefs.shortLabelFor(res.model)} ▾"
        val warmTag = if (res.warmHit) "⚡" else ""
        tvDuration.text = String.format(Locale.US, "%s%.1fs", warmTag, res.durationSeconds)
        tvAnswer.text = res.answer.ifBlank { "（详见解析）" }
        tvExplanation.text = res.explanation.ifBlank { res.rawText }

        // Update collapsed bubble to GREEN with the extracted answer option itself!
        val bubbleAns = extractBubbleAnswer(res.answer)
        if (bubbleAns == null) {
            updateBubble(BubbleMode.IDLE, "?")
        } else {
            updateBubble(BubbleMode.ANSWER_GREEN, bubbleAns)
        }

        if (res.question.isNotBlank()) {
            tvQuestionText.text = res.question
            tvQuestionText.visibility = View.GONE
            btnToggleQuestion.text = "▸ 查看已记录的题干"
            btnToggleQuestion.visibility = View.VISIBLE
        } else {
            tvQuestionText.visibility = View.GONE
            btnToggleQuestion.visibility = View.GONE
        }

        val b = res.bridge
        tvBridgeStatus.text = when {
            b == null -> "Bridge：未返回归档信息"
            b.ok -> {
                val noPart = if (b.questionNo > 0) "第${b.questionNo}题 · " else ""
                "✓ 已存 logai Bridge: ${b.ref} ($noPart${b.name})"
            }
            else -> "⚠ Bridge 归档失败（服务端已本地留档）: ${b.error}"
        }

        svExplanation.post { svExplanation.scrollTo(0, 0) }
        paneIdle.visibility = View.GONE
        paneAnalyzing.visibility = View.GONE
        paneResult.visibility = View.VISIBLE
        paneError.visibility = View.GONE
    }

    private fun showError(msg: String, reauth: Boolean) {
        updateBubble(BubbleMode.IDLE, "!")
        tvErrorMsg.text = msg
        btnErrorRetry.text = if (reauth) "重新授权截屏" else "重试截屏答题"
        paneIdle.visibility = View.GONE
        paneAnalyzing.visibility = View.GONE
        paneResult.visibility = View.GONE
        paneError.visibility = View.VISIBLE
    }

    override fun onDestroy() {
        isRunning = false
        solveJob?.cancel()
        apiClient.cancelCurrent()
        serviceScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        captureManager.destroy()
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
