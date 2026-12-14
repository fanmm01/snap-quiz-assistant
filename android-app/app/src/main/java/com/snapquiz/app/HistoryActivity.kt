package com.snapquiz.app

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class HistoryActivity : AppCompatActivity() {

    private lateinit var store: QuizHistoryStore
    private lateinit var prefs: Prefs
    private val apiClient = ApiClient()
    private val directClient = DirectApiClient()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var tvTitle: TextView
    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: TextView
    private lateinit var btnFilterAll: TextView
    private lateinit var btnFilterStar: TextView
    private lateinit var btnFilterFollowup: TextView
    private lateinit var btnFilterAuto: TextView
    private lateinit var btnTimeAll: TextView
    private lateinit var btnTimeToday: TextView
    private lateinit var btnTime7d: TextView
    private lateinit var btnTime30d: TextView
    private lateinit var btnFilterModel: TextView
    private lateinit var tvSummary: TextView
    private lateinit var btnResetFilter: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var listView: ListView

    private var selectedCategory = HistoryQueryHelper.Category.ALL
    private var selectedTimeRange = HistoryQueryHelper.TimeRange.ALL
    private var selectedModelFilter: String = ""
    private var records: List<HistoryRecord> = emptyList()
    private lateinit var adapter: HistoryAdapter
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
    private val fullTimeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        store = QuizHistoryStore(this)
        prefs = Prefs(this)

        tvTitle = findViewById(R.id.tvHistTitle)
        etSearch = findViewById(R.id.etHistSearch)
        btnClearSearch = findViewById(R.id.btnClearHistSearch)
        btnFilterAll = findViewById(R.id.btnFilterAll)
        btnFilterStar = findViewById(R.id.btnFilterStar)
        btnFilterFollowup = findViewById(R.id.btnFilterFollowup)
        btnFilterAuto = findViewById(R.id.btnFilterAuto)
        btnTimeAll = findViewById(R.id.btnTimeAll)
        btnTimeToday = findViewById(R.id.btnTimeToday)
        btnTime7d = findViewById(R.id.btnTime7d)
        btnTime30d = findViewById(R.id.btnTime30d)
        btnFilterModel = findViewById(R.id.btnFilterModel)
        tvSummary = findViewById(R.id.tvHistSummary)
        btnResetFilter = findViewById(R.id.btnResetHistFilter)
        tvEmpty = findViewById(R.id.tvHistEmpty)
        listView = findViewById(R.id.lvHistory)

        adapter = HistoryAdapter()
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, position, _ ->
            records.getOrNull(position)?.let { showDetailDialog(it) }
        }

        findViewById<View>(R.id.btnHistBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnHistExport).setOnClickListener { exportCurrentRecords() }
        findViewById<View>(R.id.btnHistClear).setOnClickListener { confirmClearAll() }

        btnClearSearch.setOnClickListener {
            etSearch.setText("")
        }
        btnResetFilter.setOnClickListener {
            etSearch.setText("")
            selectedCategory = HistoryQueryHelper.Category.ALL
            selectedTimeRange = HistoryQueryHelper.TimeRange.ALL
            selectedModelFilter = ""
            updateFilterButtons()
            reload()
        }

        btnFilterAll.setOnClickListener { selectCategory(HistoryQueryHelper.Category.ALL) }
        btnFilterStar.setOnClickListener { selectCategory(HistoryQueryHelper.Category.STARRED) }
        btnFilterFollowup.setOnClickListener { selectCategory(HistoryQueryHelper.Category.WITH_FOLLOWUP) }
        btnFilterAuto.setOnClickListener { selectCategory(HistoryQueryHelper.Category.AUTO_MODE) }

        btnTimeAll.setOnClickListener { selectTimeRange(HistoryQueryHelper.TimeRange.ALL) }
        btnTimeToday.setOnClickListener { selectTimeRange(HistoryQueryHelper.TimeRange.TODAY) }
        btnTime7d.setOnClickListener { selectTimeRange(HistoryQueryHelper.TimeRange.LAST_7_DAYS) }
        btnTime30d.setOnClickListener { selectTimeRange(HistoryQueryHelper.TimeRange.LAST_30_DAYS) }

        btnFilterModel.setOnClickListener { showModelFilterPicker() }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                btnClearSearch.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                reload()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        updateFilterButtons()
        reload()
    }

    override fun onResume() {
        super.onResume()
        if (intent?.getBooleanExtra(EXTRA_FROM_OVERLAY, false) == true) {
            FloatingQuizService.setOverlayTemporarilyHidden(true)
        }
        reload()
    }

    override fun onPause() {
        if (intent?.getBooleanExtra(EXTRA_FROM_OVERLAY, false) == true) {
            FloatingQuizService.setOverlayTemporarilyHidden(false)
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (intent?.getBooleanExtra(EXTRA_FROM_OVERLAY, false) == true) {
            FloatingQuizService.setOverlayTemporarilyHidden(false)
        }
        apiClient.cancelCurrent()
        directClient.cancelCurrent()
        activityScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        store.close()
        super.onDestroy()
    }

    private fun selectCategory(cat: HistoryQueryHelper.Category) {
        selectedCategory = cat
        updateFilterButtons()
        reload()
    }

    private fun selectTimeRange(range: HistoryQueryHelper.TimeRange) {
        selectedTimeRange = range
        updateFilterButtons()
        reload()
    }

    private fun showModelFilterPicker() {
        val models = store.distinctModelLabels()
        if (models.isEmpty()) {
            Toast.makeText(this, "暂无可筛选的模型记录", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = ArrayList<String>(models.size + 1).apply {
            add("全部模型")
            addAll(models)
        }
        val checkedIdx = if (selectedModelFilter.isBlank()) {
            0
        } else {
            labels.indexOf(selectedModelFilter).coerceAtLeast(0)
        }
        AlertDialog.Builder(this)
            .setTitle("按答题模型筛选")
            .setSingleChoiceItems(labels.toTypedArray(), checkedIdx) { dialog, which ->
                selectedModelFilter = if (which <= 0) "" else labels[which]
                updateFilterButtons()
                reload()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun styleChip(tv: TextView, active: Boolean) {
        tv.setBackgroundResource(if (active) R.drawable.bg_pill_model_active else R.drawable.bg_pill_model_item)
        tv.setTextColor(if (active) 0xFFFFFFFF.toInt() else 0xFFCBD5E1.toInt())
    }

    private fun updateFilterButtons() {
        styleChip(btnFilterAll, selectedCategory == HistoryQueryHelper.Category.ALL)
        styleChip(btnFilterStar, selectedCategory == HistoryQueryHelper.Category.STARRED)
        styleChip(btnFilterFollowup, selectedCategory == HistoryQueryHelper.Category.WITH_FOLLOWUP)
        styleChip(btnFilterAuto, selectedCategory == HistoryQueryHelper.Category.AUTO_MODE)

        styleChip(btnTimeAll, selectedTimeRange == HistoryQueryHelper.TimeRange.ALL)
        styleChip(btnTimeToday, selectedTimeRange == HistoryQueryHelper.TimeRange.TODAY)
        styleChip(btnTime7d, selectedTimeRange == HistoryQueryHelper.TimeRange.LAST_7_DAYS)
        styleChip(btnTime30d, selectedTimeRange == HistoryQueryHelper.TimeRange.LAST_30_DAYS)

        if (selectedModelFilter.isBlank()) {
            btnFilterModel.text = "模型: 全部 ▾"
            btnFilterModel.setBackgroundResource(R.drawable.bg_pill_model_item)
            btnFilterModel.setTextColor(0xFF93C5FD.toInt())
        } else {
            btnFilterModel.text = "模型: $selectedModelFilter ▾"
            btnFilterModel.setBackgroundResource(R.drawable.bg_pill_model_active)
            btnFilterModel.setTextColor(0xFFFFFFFF.toInt())
        }
    }

    private fun hasActiveFilter(): Boolean {
        return etSearch.text?.toString()?.trim().orEmpty().isNotEmpty() ||
            selectedCategory != HistoryQueryHelper.Category.ALL ||
            selectedTimeRange != HistoryQueryHelper.TimeRange.ALL ||
            selectedModelFilter.isNotBlank()
    }

    private fun startOfTodayMillis(): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun reload() {
        val kw = etSearch.text?.toString().orEmpty()
        val nowMs = System.currentTimeMillis()
        val sinceMs = HistoryQueryHelper.computeSinceTimestampMs(
            range = selectedTimeRange,
            nowMs = nowMs,
            startOfTodayMs = startOfTodayMillis()
        )
        val totalCount = store.count()
        records = store.query(
            keyword = kw,
            starredOnly = selectedCategory == HistoryQueryHelper.Category.STARRED,
            hasFollowupOnly = selectedCategory == HistoryQueryHelper.Category.WITH_FOLLOWUP,
            autoModeOnly = selectedCategory == HistoryQueryHelper.Category.AUTO_MODE,
            sinceTimestampMs = sinceMs,
            modelFilter = selectedModelFilter
        )
        val filtered = hasActiveFilter()
        tvTitle.text = if (filtered) {
            "历史记录 (${records.size}/$totalCount)"
        } else {
            "历史搜题记录 ($totalCount)"
        }
        tvSummary.text = if (filtered) {
            "匹配 ${records.size} / 共 $totalCount 条 · 点击条目可查看详情并直接追问"
        } else {
            "共 $totalCount 条记录 · 点击任意记录可查看全文、追问或载入悬浮窗"
        }
        btnResetFilter.visibility = if (filtered) View.VISIBLE else View.GONE

        if (records.isEmpty()) {
            tvEmpty.text = if (filtered && totalCount > 0) {
                "未找到匹配的历史记录\n可尝试减少关键词或点击上方「重置筛选」"
            } else {
                "暂无历史搜题记录\n开始截屏答题后将自动保存在本地"
            }
            tvEmpty.visibility = View.VISIBLE
        } else {
            tvEmpty.visibility = View.GONE
        }
        adapter.notifyDataSetChanged()
    }

    private fun showDetailDialog(initialRec: HistoryRecord) {
        var currentRec = store.getById(initialRec.id) ?: initialRec
        var detailSessionId: String? = null
        var detailModelId: String = prefs.getActiveModelId()
        var activeHandle: RequestHandle? = null
        var activeJob: Job? = null
        var isSending = false
        val streamBuf = StringBuilder()
        var lastPreviewFlushMs = 0L
        var pendingPreviewFlush: Runnable? = null

        val view = LayoutInflater.from(this).inflate(R.layout.dialog_history_detail, null)
        val dm = resources.displayMetrics

        val tvMeta = view.findViewById<TextView>(R.id.tvDetailMeta)
        val btnStar = view.findViewById<TextView>(R.id.btnDetailStar)
        val btnJumpExp = view.findViewById<TextView>(R.id.btnDetailJumpExp)
        val svDetail = view.findViewById<MaxHeightScrollView>(R.id.svHistoryDetailBody)
        val ivThumb = view.findViewById<ImageView>(R.id.ivDetailThumb)
        val boxExp = view.findViewById<View>(R.id.boxDetailExplanation)
        val tvAns = view.findViewById<TextView>(R.id.tvDetailAnswer)
        val tvExp = view.findViewById<TextView>(R.id.tvDetailExplanation)
        val boxQ = view.findViewById<View>(R.id.boxDetailQuestion)
        val tvQ = view.findViewById<TextView>(R.id.tvDetailQuestion)

        val paneFollowup = view.findViewById<View>(R.id.paneDetailFollowup)
        val tvModelPill = view.findViewById<TextView>(R.id.tvDetailModelPill)
        val paneLive = view.findViewById<View>(R.id.paneDetailFollowupLive)
        val tvLiveStatus = view.findViewById<TextView>(R.id.tvDetailFollowupStatus)
        val svLivePreview = view.findViewById<MaxHeightScrollView>(R.id.svDetailFollowupPreview)
        val tvLivePreview = view.findViewById<TextView>(R.id.tvDetailFollowupPreview)
        val etFollowup = view.findViewById<EditText>(R.id.etDetailFollowupInput)
        val btnFollowupCancel = view.findViewById<TextView>(R.id.btnDetailFollowupCancel)
        val btnFollowupSend = view.findViewById<TextView>(R.id.btnDetailFollowupSend)

        val btnFollowupToggle = view.findViewById<TextView>(R.id.btnDetailFollowupToggle)
        val btnLoadOverlay = view.findViewById<TextView>(R.id.btnDetailLoadOverlay)
        val btnCopyAns = view.findViewById<View>(R.id.btnDetailCopyAns)
        val btnCopyAll = view.findViewById<View>(R.id.btnDetailCopyAll)
        val btnDelete = view.findViewById<View>(R.id.btnDetailDelete)

        svLivePreview.maxHeightPx = (110 * dm.density).toInt()

        if (currentRec.thumbnailPath.isNotBlank() && File(currentRec.thumbnailPath).isFile) {
            val bmp = BitmapFactory.decodeFile(currentRec.thumbnailPath)
            if (bmp != null) {
                ivThumb.setImageBitmap(bmp)
                ivThumb.visibility = View.VISIBLE
            }
        }

        fun updateDetailScrollHeight() {
            val followupOpen = paneFollowup.visibility == View.VISIBLE
            svDetail.maxHeightPx = if (followupOpen) {
                (dm.heightPixels * 0.30f).toInt().coerceAtLeast((130 * dm.density).toInt())
            } else {
                OverlayLayoutBudget.computeHistoryDetailMaxHeightPx(dm.heightPixels, dm.density)
            }
        }

        fun updateJumpLabel(scrollY: Int) {
            val threshold = (boxExp.top - (24 * dm.density).toInt()).coerceAtLeast(16)
            if (scrollY >= threshold) {
                btnJumpExp.text = "↑ 答案"
                btnJumpExp.setTextColor(0xFF86EFAC.toInt())
            } else {
                btnJumpExp.text = "↓ 解析"
                btnJumpExp.setTextColor(0xFF93C5FD.toInt())
            }
        }

        fun renderRecord(scrollToBottom: Boolean) {
            val metaParts = ArrayList<String>()
            metaParts.add(fullTimeFmt.format(Date(currentRec.createdAt)))
            metaParts.add("${currentRec.providerName} · ${currentRec.modelLabel}")
            if (currentRec.isAutoMode) metaParts.add("全自动")
            if (currentRec.followupCount > 0) metaParts.add("含 ${currentRec.followupCount} 次追问")
            if (currentRec.bridgeRef.isNotBlank()) metaParts.add("Bridge ${currentRec.bridgeRef}")
            tvMeta.text = metaParts.joinToString(" | ")

            btnStar.text = if (currentRec.isStarred) "★" else "☆"
            btnStar.setTextColor(if (currentRec.isStarred) 0xFFFACC15.toInt() else 0xFF94A3B8.toInt())

            tvAns.text = currentRec.answer.ifBlank { "（无）" }
            tvExp.text = currentRec.explanation.ifBlank { "（无）" }
            if (currentRec.question.isNotBlank()) {
                boxQ.visibility = View.VISIBLE
                tvQ.text = currentRec.question
            } else {
                boxQ.visibility = View.GONE
            }

            val showJump = OverlayLayoutBudget.isLongAnswer(currentRec.answer) ||
                ivThumb.visibility == View.VISIBLE ||
                currentRec.followupCount > 0
            btnJumpExp.visibility = if (showJump) View.VISIBLE else View.GONE
            updateDetailScrollHeight()
            svDetail.post {
                if (scrollToBottom) {
                    svDetail.fullScroll(ScrollView.FOCUS_DOWN)
                }
                if (showJump) {
                    updateJumpLabel(svDetail.scrollY)
                }
            }
        }

        fun updateModelPill() {
            tvModelPill.text = "${prefs.activeShortLabelFor(detailModelId)} ▾"
        }

        fun clearPendingPreviewFlush() {
            pendingPreviewFlush?.let { mainHandler.removeCallbacks(it) }
            pendingPreviewFlush = null
            lastPreviewFlushMs = 0L
        }

        fun setSendingState(sending: Boolean, statusText: String = "") {
            isSending = sending
            paneLive.visibility = if (sending) View.VISIBLE else View.GONE
            if (sending) {
                tvLiveStatus.text = statusText.ifBlank { "正在分析追问…" }
                etFollowup.isEnabled = false
                btnFollowupSend.isEnabled = false
                btnFollowupSend.alpha = 0.5f
                btnFollowupCancel.text = "停止"
            } else {
                clearPendingPreviewFlush()
                svLivePreview.visibility = View.GONE
                tvLivePreview.text = ""
                etFollowup.isEnabled = true
                btnFollowupSend.isEnabled = true
                btnFollowupSend.alpha = 1.0f
                btnFollowupCancel.text = "收起"
            }
        }

        fun cancelActiveFollowup() {
            activeHandle?.cancel()
            activeHandle = null
            activeJob?.cancel()
            activeJob = null
            setSendingState(false)
        }

        btnJumpExp.setOnClickListener {
            val threshold = (boxExp.top - (24 * dm.density).toInt()).coerceAtLeast(16)
            if (svDetail.scrollY >= threshold) {
                svDetail.smoothScrollTo(0, 0)
            } else {
                svDetail.smoothScrollTo(0, boxExp.top)
            }
        }
        svDetail.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            if (btnJumpExp.visibility == View.VISIBLE) {
                updateJumpLabel(scrollY)
            }
        }

        btnStar.setOnClickListener {
            store.toggleStar(currentRec.id)
            currentRec = store.getById(currentRec.id) ?: currentRec.copy(isStarred = !currentRec.isStarred)
            renderRecord(scrollToBottom = false)
            reload()
        }

        tvModelPill.setOnClickListener {
            if (isSending) return@setOnClickListener
            val models = prefs.getActiveModels()
            if (models.isEmpty()) {
                Toast.makeText(this, "暂无可选模型，请先在主界面同步或配置模型", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val names = models.map { it.label.ifBlank { it.shortLabel } }.toTypedArray()
            val curIdx = models.indexOfFirst { it.id == detailModelId }.coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("选择追问模型")
                .setSingleChoiceItems(names, curIdx) { d, which ->
                    models.getOrNull(which)?.let { chosen ->
                        detailModelId = chosen.id
                        updateModelPill()
                    }
                    d.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        fun submitDetailFollowup() {
            if (isSending) return
            val questionInput = etFollowup.text?.toString()?.trim().orEmpty()
            if (questionInput.isEmpty()) {
                Toast.makeText(this, "请输入追问内容", Toast.LENGTH_SHORT).show()
                return
            }

            val route = prefs.resolveRoute(detailModelId)
            if (route is SolveRoute.SelfHosted && !prefs.isSelfHostedConfigured()) {
                Toast.makeText(this, "请先在主界面配置并测试服务器地址，或切换自定义 API 模型", Toast.LENGTH_LONG).show()
                return
            }
            if (route is SolveRoute.CustomApi && route.profile.apiKey.isBlank()) {
                Toast.makeText(this, "当前自定义接口未填写 API Key", Toast.LENGTH_LONG).show()
                return
            }

            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(etFollowup.windowToken, 0)

            streamBuf.setLength(0)
            val modelShort = prefs.activeShortLabelFor(detailModelId)
            setSendingState(true, "正在向 $modelShort 发送历史追问…")

            val sidToUse = detailSessionId
            val histCtx = if (sidToUse.isNullOrBlank()) {
                HistoryQueryHelper.buildHistoryContext(
                    question = currentRec.question,
                    answer = currentRec.answer,
                    explanation = currentRec.explanation
                )
            } else {
                null
            }
            // If this record had no OCR question text, attach saved thumbnail on first history follow-up
            val fallbackPages: List<ByteArray> = if (
                sidToUse.isNullOrBlank() &&
                currentRec.question.isBlank() &&
                currentRec.thumbnailPath.isNotBlank() &&
                File(currentRec.thumbnailPath).isFile
            ) {
                try {
                    listOf(File(currentRec.thumbnailPath).readBytes())
                } catch (_: Throwable) {
                    emptyList()
                }
            } else {
                emptyList()
            }

            val handle = RequestHandle()
            activeHandle = handle

            fun flushPreviewNow() {
                pendingPreviewFlush = null
                if (!isSending) return
                val full = streamBuf.toString()
                if (full.isEmpty()) return
                svLivePreview.visibility = View.VISIBLE
                tvLivePreview.text = OverlayLayoutBudget.formatStreamPreviewTail(full, 2400)
                lastPreviewFlushMs = SystemClock.uptimeMillis()
                svLivePreview.post { svLivePreview.fullScroll(ScrollView.FOCUS_DOWN) }
            }

            val listener = object : SolveStreamListener {
                override fun onStatus(stage: String, message: String) {
                    mainHandler.post {
                        if (activeHandle !== handle || !isSending) return@post
                        tvLiveStatus.text = message
                    }
                }

                override fun onSoftTimeout(taskId: String?, elapsedSec: Int, message: String) {
                    mainHandler.post {
                        if (activeHandle !== handle || !isSending) return@post
                        tvLiveStatus.text = "⏱ 已超过 ${elapsedSec}s，仍在后台继续等待结果…"
                    }
                }

                override fun onDelta(deltaText: String) {
                    mainHandler.post {
                        if (activeHandle !== handle || !isSending) return@post
                        streamBuf.append(deltaText)
                        val now = SystemClock.uptimeMillis()
                        val elapsed = now - lastPreviewFlushMs
                        if (elapsed >= 80L && pendingPreviewFlush == null) {
                            flushPreviewNow()
                        } else if (pendingPreviewFlush == null) {
                            val r = Runnable { flushPreviewNow() }
                            pendingPreviewFlush = r
                            mainHandler.postDelayed(r, (80L - elapsed).coerceIn(16L, 80L))
                        }
                    }
                }

                override fun onDone(result: SolveResult) {
                    mainHandler.post {
                        if (activeHandle !== handle) return@post
                        activeHandle = null
                        activeJob = null
                        setSendingState(false)

                        if (result.sessionId.isNotBlank()) {
                            detailSessionId = result.sessionId
                        }
                        val nextFuCount = currentRec.followupCount + 1
                        val effModelId = if (detailModelId.startsWith(ProviderProfile.CUSTOM_PREFIX)) {
                            detailModelId
                        } else {
                            result.model.ifBlank { detailModelId }
                        }
                        val effLabel = prefs.activeShortLabelFor(effModelId)
                        val combinedExp = HistoryQueryHelper.appendHistoryFollowup(
                            existingExplanation = currentRec.explanation,
                            followupNo = nextFuCount,
                            kindLabel = "历史追问",
                            modelShortLabel = effLabel,
                            userText = questionInput,
                            newAnswer = result.answer,
                            newExplanation = result.explanation,
                            rawText = result.rawText
                        )
                        val mergedQ = HistoryQueryHelper.mergeQuestionText(currentRec.question, result.question)
                        val latestAns = result.answer.ifBlank { currentRec.answer }
                        val bridgeRef = result.bridge?.ref?.ifBlank { currentRec.bridgeRef } ?: currentRec.bridgeRef

                        store.updateFollowup(
                            recordId = currentRec.id,
                            latestAnswer = latestAns,
                            combinedExplanation = combinedExp,
                            updatedQuestion = mergedQ,
                            followupCount = nextFuCount,
                            bridgeRef = bridgeRef
                        )
                        currentRec = store.getById(currentRec.id) ?: currentRec.copy(
                            updatedAt = System.currentTimeMillis(),
                            question = mergedQ,
                            answer = latestAns,
                            explanation = combinedExp,
                            followupCount = nextFuCount,
                            bridgeRef = bridgeRef
                        )
                        etFollowup.setText("")
                        renderRecord(scrollToBottom = true)
                        reload()
                        Toast.makeText(this@HistoryActivity, "已完成第 $nextFuCount 次追问并写入历史", Toast.LENGTH_SHORT).show()
                    }
                }

                override fun onError(message: String) {
                    mainHandler.post {
                        if (activeHandle !== handle) return@post
                        activeHandle = null
                        activeJob = null
                        setSendingState(false)
                        Toast.makeText(this@HistoryActivity, "追问失败：$message", Toast.LENGTH_LONG).show()
                    }
                }
            }

            val allowBg = prefs.allowBgContinueOnTimeout
            activeJob = when (route) {
                is SolveRoute.CustomApi -> activityScope.launch {
                    directClient.solveBlocking(
                        profile = route.profile,
                        modelId = route.rawModelId,
                        jpegPages = fallbackPages,
                        sessionId = sidToUse,
                        followupText = questionInput,
                        historyContext = histCtx,
                        closeSessionId = null,
                        autoClick = false,
                        screenWidth = 0,
                        screenHeight = 0,
                        continueOnTimeout = allowBg,
                        handle = handle,
                        listener = listener
                    )
                }
                is SolveRoute.SelfHosted -> {
                    val url = prefs.serverUrl
                    val token = prefs.apiToken
                    val bridgeGroup = prefs.bridgeGroupId
                    val bridgeMode = prefs.bridgeMode
                    val allowTools = prefs.allowTools
                    activityScope.launch {
                        apiClient.solveBlocking(
                            serverUrl = url,
                            token = token,
                            model = route.serverModelId,
                            bridgeGroupId = bridgeGroup,
                            bridgeMode = bridgeMode,
                            jpegPages = fallbackPages,
                            sessionId = sidToUse,
                            followupText = questionInput,
                            historyContext = histCtx,
                            closeSessionId = null,
                            allowTools = allowTools,
                            autoClick = false,
                            continueOnTimeout = allowBg,
                            handle = handle,
                            listener = listener
                        )
                    }
                }
            }
        }

        btnFollowupSend.setOnClickListener { submitDetailFollowup() }
        etFollowup.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitDetailFollowup()
                true
            } else {
                false
            }
        }
        btnFollowupCancel.setOnClickListener {
            if (isSending) {
                cancelActiveFollowup()
                Toast.makeText(this, "已停止本次追问", Toast.LENGTH_SHORT).show()
            } else {
                paneFollowup.visibility = View.GONE
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(etFollowup.windowToken, 0)
                updateDetailScrollHeight()
            }
        }

        btnFollowupToggle.setOnClickListener {
            if (paneFollowup.visibility == View.VISIBLE) {
                if (isSending) return@setOnClickListener
                paneFollowup.visibility = View.GONE
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(etFollowup.windowToken, 0)
                updateDetailScrollHeight()
            } else {
                updateModelPill()
                paneFollowup.visibility = View.VISIBLE
                updateDetailScrollHeight()
                etFollowup.post {
                    etFollowup.requestFocus()
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(etFollowup, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }

        val dlg = AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("关闭", null)
            .create()

        if (FloatingQuizService.isRunning) {
            btnLoadOverlay.visibility = View.VISIBLE
            btnLoadOverlay.setOnClickListener {
                cancelActiveFollowup()
                val loaded = FloatingQuizService.loadHistoryRecord(currentRec)
                if (loaded) {
                    dlg.dismiss()
                    Toast.makeText(this, "已载入悬浮窗，可直接文字/截屏追问", Toast.LENGTH_SHORT).show()
                    finish()
                } else {
                    Toast.makeText(this, "悬浮窗未运行，请先开启悬浮窗", Toast.LENGTH_SHORT).show()
                }
            }
        } else {
            btnLoadOverlay.visibility = View.GONE
        }

        btnCopyAns.setOnClickListener {
            copyText("SnapQuiz 答案", currentRec.answer)
        }
        btnCopyAll.setOnClickListener {
            val all = buildString {
                if (currentRec.question.isNotBlank()) append("【题目】\n").append(currentRec.question).append("\n\n")
                append("【答案】\n").append(currentRec.answer).append("\n\n")
                append("【解析】\n").append(currentRec.explanation)
            }
            copyText("SnapQuiz 完整解答", all)
        }
        btnDelete.setOnClickListener {
            cancelActiveFollowup()
            store.deleteById(currentRec.id)
            dlg.dismiss()
            reload()
            Toast.makeText(this, "已删除该条记录", Toast.LENGTH_SHORT).show()
        }

        dlg.setOnDismissListener {
            cancelActiveFollowup()
            val sid = detailSessionId
            detailSessionId = null
            if (!sid.isNullOrBlank()) {
                directClient.closeSession(sid)
                if (prefs.isSelfHostedConfigured()) {
                    val url = prefs.serverUrl
                    val token = prefs.apiToken
                    activityScope.launch {
                        apiClient.closeSession(url, token, sid)
                    }
                }
            }
        }

        updateModelPill()
        renderRecord(scrollToBottom = false)
        dlg.show()
        // Allow AlertDialog's initially-GONE EditText to receive soft keyboard focus once shown
        dlg.window?.let { win ->
            win.clearFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            )
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    private fun exportCurrentRecords() {
        if (records.isEmpty()) {
            Toast.makeText(this, "当前没有可导出的记录", Toast.LENGTH_SHORT).show()
            return
        }
        val md = store.exportMarkdown(records)
        try {
            val dir = File(cacheDir, "updates").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(dir, "SnapQuiz_History_$stamp.md")
            outFile.writeText(md, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/markdown"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "SnapQuiz 历史搜题记录 (${records.size} 题)")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "导出历史搜题记录"))
        } catch (_: Throwable) {
            copyText("SnapQuiz 历史搜题记录", md)
            Toast.makeText(this, "已复制全部 Markdown 记录到剪贴板", Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmClearAll() {
        if (store.count() == 0) {
            Toast.makeText(this, "历史记录已为空", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("清空全部历史搜题记录？")
            .setMessage("此操作将删除本机保存的所有题干、解析、收藏与缩略图（不影响服务端 logai Bridge 归档）。")
            .setPositiveButton("确定清空") { _, _ ->
                store.clearAll()
                reload()
                Toast.makeText(this, "已清空历史记录", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun copyText(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
    }

    private inner class HistoryAdapter : BaseAdapter() {
        override fun getCount(): Int = records.size
        override fun getItem(position: Int): HistoryRecord = records[position]
        override fun getItemId(position: Int): Long = records[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(this@HistoryActivity)
                .inflate(R.layout.item_history_record, parent, false)
            val rec = records[position]

            val ivThumb = view.findViewById<ImageView>(R.id.ivHistThumb)
            if (rec.thumbnailPath.isNotBlank() && File(rec.thumbnailPath).isFile) {
                val bmp = BitmapFactory.decodeFile(rec.thumbnailPath)
                if (bmp != null) {
                    ivThumb.setImageBitmap(bmp)
                    ivThumb.visibility = View.VISIBLE
                } else {
                    ivThumb.visibility = View.GONE
                }
            } else {
                ivThumb.visibility = View.GONE
            }

            val ansPreview = rec.answer.trim().replace(Regex("\\s+"), " ").take(80)
            view.findViewById<TextView>(R.id.tvItemAnswer).text = ansPreview.ifBlank { "（详见解析）" }

            val badges = buildString {
                append(rec.modelLabel)
                if (rec.isAutoMode) append(" · 自动")
                if (rec.followupCount > 0) append(" · 追问${rec.followupCount}")
            }
            view.findViewById<TextView>(R.id.tvItemBadges).text = badges
            val qPreview = rec.question.ifBlank { rec.explanation }.trim().replace(Regex("\\s+"), " ").take(160)
            view.findViewById<TextView>(R.id.tvItemQuestion).text = qPreview
            view.findViewById<TextView>(R.id.tvItemTime).text =
                "${timeFmt.format(Date(rec.updatedAt))} · ${rec.providerName}"

            val btnStar = view.findViewById<TextView>(R.id.btnItemStar)
            btnStar.text = if (rec.isStarred) "★" else "☆"
            btnStar.setTextColor(if (rec.isStarred) 0xFFFACC15.toInt() else 0xFF94A3B8.toInt())
            btnStar.setOnClickListener {
                store.toggleStar(rec.id)
                reload()
            }
            return view
        }
    }

    companion object {
        const val EXTRA_FROM_OVERLAY = "extra_from_overlay"
    }
}
