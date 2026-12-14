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
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

/**
 * Full-screen, IME-insets-safe History Detail & Multi-Turn Follow-up workspace (v1.6.1):
 * - Eliminates AlertDialog soft-keyboard squashing on Android 10-16 via WindowInsetsCompat
 *   and a layout_weight=1 ScrollView above an uncompressed wrap_content composer dock.
 * - Renders Turn 0 and every follow-up turn as separated cards with per-turn Copy,
 *   Withdraw (with optional re-edit), Rewind-to-here, and non-destructive Fork.
 */
class HistoryDetailActivity : AppCompatActivity() {

    private lateinit var store: QuizHistoryStore
    private lateinit var prefs: Prefs
    private val apiClient = ApiClient()
    private val directClient = DirectApiClient()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fullTimeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
    private val shortTimeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)

    private lateinit var detailRoot: View
    private lateinit var tvHeaderTitle: TextView
    private lateinit var btnStar: TextView
    private lateinit var btnLoadOverlay: TextView
    private lateinit var svDetail: ScrollView
    private lateinit var tvMeta: TextView
    private lateinit var tvForkBanner: TextView
    private lateinit var btnToggleThumb: TextView
    private lateinit var ivThumb: ImageView
    private lateinit var btnJumpTurns: TextView
    private lateinit var tvAns: TextView
    private lateinit var boxQuestion: View
    private lateinit var btnToggleQuestion: TextView
    private lateinit var tvQuestion: TextView
    private lateinit var headerTurnsSection: View
    private lateinit var tvTurnsCountHint: TextView
    private lateinit var turnsContainer: LinearLayout

    private lateinit var composerCollapsedBar: View
    private lateinit var tvCollapsedModelPill: TextView
    private lateinit var composerExpandedBox: View
    private lateinit var tvComposerContextHint: TextView
    private lateinit var tvDetailModelPill: TextView
    private lateinit var paneLive: View
    private lateinit var tvLiveStatus: TextView
    private lateinit var svLivePreview: MaxHeightScrollView
    private lateinit var tvLivePreview: TextView
    private lateinit var composerInputRow: View
    private lateinit var etFollowup: EditText
    private lateinit var btnSend: TextView

    private var recordId: Long = -1L
    private lateinit var currentRec: HistoryRecord
    private var currentTurns: List<HistoryTurn> = emptyList()
    private var detailSessionId: String? = null
    private var detailModelId: String = ""
    private var activeHandle: RequestHandle? = null
    private var activeJob: Job? = null
    private var isSending = false
    private val streamBuf = StringBuilder()
    private var lastPreviewFlushMs = 0L
    private var pendingPreviewFlush: Runnable? = null

    private var hasThumbnail = false
    private var userExpandedThumb = true
    private var lastImeVisible = false
    private var questionExpanded = true
    private var loadedIntoOverlay = false
    private var fromOverlay = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_history_detail)

        store = QuizHistoryStore(this)
        prefs = Prefs(this)
        detailModelId = prefs.getActiveModelId()
        fromOverlay = intent?.getBooleanExtra(EXTRA_FROM_OVERLAY, false) == true
        recordId = intent?.getLongExtra(EXTRA_RECORD_ID, -1L) ?: -1L

        val loaded = store.getById(recordId)
        if (loaded == null) {
            Toast.makeText(this, "未找到该历史记录", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        currentRec = loaded
        currentTurns = HistoryThreadCodec.resolveTurns(currentRec)

        bindViews()
        setupInsets()
        setupListeners()
        updateModelPills()
        renderAll(scrollToBottom = false)
    }

    override fun onResume() {
        super.onResume()
        if (fromOverlay) {
            FloatingQuizService.setOverlayTemporarilyHidden(true)
        }
        btnLoadOverlay.visibility = if (FloatingQuizService.isRunning) View.VISIBLE else View.GONE
    }

    override fun onPause() {
        if (fromOverlay && (!isFinishing || loadedIntoOverlay)) {
            FloatingQuizService.setOverlayTemporarilyHidden(false)
        }
        super.onPause()
    }

    override fun onDestroy() {
        cancelActiveFollowup()
        closeRemoteSessionQuietly()
        apiClient.cancelCurrent()
        directClient.cancelCurrent()
        activityScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        store.close()
        super.onDestroy()
    }

    private fun bindViews() {
        detailRoot = findViewById(R.id.detailRoot)
        tvHeaderTitle = findViewById(R.id.tvDetailHeaderTitle)
        btnStar = findViewById(R.id.btnDetailStar)
        btnLoadOverlay = findViewById(R.id.btnDetailLoadOverlay)
        svDetail = findViewById(R.id.svHistoryDetailBody)
        tvMeta = findViewById(R.id.tvDetailMeta)
        tvForkBanner = findViewById(R.id.tvDetailForkBanner)
        btnToggleThumb = findViewById(R.id.btnDetailToggleThumb)
        ivThumb = findViewById(R.id.ivDetailThumb)
        btnJumpTurns = findViewById(R.id.btnDetailJumpTurns)
        tvAns = findViewById(R.id.tvDetailAnswer)
        boxQuestion = findViewById(R.id.boxDetailQuestion)
        btnToggleQuestion = findViewById(R.id.btnDetailToggleQuestion)
        tvQuestion = findViewById(R.id.tvDetailQuestion)
        headerTurnsSection = findViewById(R.id.headerTurnsSection)
        tvTurnsCountHint = findViewById(R.id.tvTurnsCountHint)
        turnsContainer = findViewById(R.id.turnsContainer)

        composerCollapsedBar = findViewById(R.id.composerCollapsedBar)
        tvCollapsedModelPill = findViewById(R.id.tvCollapsedModelPill)
        composerExpandedBox = findViewById(R.id.composerExpandedBox)
        tvComposerContextHint = findViewById(R.id.tvComposerContextHint)
        tvDetailModelPill = findViewById(R.id.tvDetailModelPill)
        paneLive = findViewById(R.id.paneDetailFollowupLive)
        tvLiveStatus = findViewById(R.id.tvDetailFollowupStatus)
        svLivePreview = findViewById(R.id.svDetailFollowupPreview)
        tvLivePreview = findViewById(R.id.tvDetailFollowupPreview)
        composerInputRow = findViewById(R.id.composerInputRow)
        etFollowup = findViewById(R.id.etDetailFollowupInput)
        btnSend = findViewById(R.id.btnDetailFollowupSend)

        svLivePreview.maxHeightPx = (110 * resources.displayMetrics.density).toInt()
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(detailRoot) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())

            v.setPadding(sys.left, sys.top, sys.right, max(sys.bottom, ime.bottom))

            if (imeVisible != lastImeVisible) {
                lastImeVisible = imeVisible
                updateThumbnailVisibility()
                if (imeVisible) {
                    svDetail.post { svDetail.fullScroll(ScrollView.FOCUS_DOWN) }
                }
            }
            insets
        }
        ViewCompat.requestApplyInsets(detailRoot)
    }

    private fun setupListeners() {
        findViewById<View>(R.id.btnDetailBack).setOnClickListener { finish() }

        btnStar.setOnClickListener {
            store.toggleStar(currentRec.id)
            currentRec = store.getById(currentRec.id) ?: currentRec.copy(isStarred = !currentRec.isStarred)
            setResult(RESULT_CHANGED)
            renderHeaderAndMeta()
        }

        btnLoadOverlay.setOnClickListener {
            cancelActiveFollowup()
            val ok = FloatingQuizService.loadHistoryRecord(currentRec)
            if (ok) {
                loadedIntoOverlay = true
                setResult(RESULT_LOADED_INTO_OVERLAY)
                Toast.makeText(this, "已载入悬浮窗，可直接文字/截屏追问", Toast.LENGTH_SHORT).show()
                finish()
            } else {
                Toast.makeText(this, "悬浮窗未运行，请先开启悬浮窗", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<View>(R.id.btnDetailMore).setOnClickListener { showMoreActionsMenu() }

        btnToggleThumb.setOnClickListener {
            userExpandedThumb = !userExpandedThumb
            updateThumbnailVisibility()
        }

        btnJumpTurns.setOnClickListener {
            svDetail.smoothScrollTo(0, headerTurnsSection.top)
        }

        findViewById<View>(R.id.btnDetailQuickCopyAns).setOnClickListener {
            copyText("SnapQuiz 答案", currentRec.answer)
        }

        btnToggleQuestion.setOnClickListener {
            questionExpanded = !questionExpanded
            tvQuestion.visibility = if (questionExpanded) View.VISIBLE else View.GONE
            btnToggleQuestion.text = if (questionExpanded) "▾ 【题干】" else "▸ 【题干】（点击展开）"
        }

        findViewById<View>(R.id.btnDetailCopyQuestion).setOnClickListener {
            copyText("SnapQuiz 题干", currentRec.question)
        }

        findViewById<View>(R.id.btnOpenFollowupComposer).setOnClickListener {
            openComposer(prefillText = null, requestKeyboard = true)
        }

        tvCollapsedModelPill.setOnClickListener { showModelPicker() }
        tvDetailModelPill.setOnClickListener { showModelPicker() }

        findViewById<View>(R.id.btnCollapseComposer).setOnClickListener {
            if (isSending) {
                Toast.makeText(this, "追问进行中，请先点击「停止」或等待完成", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            closeComposer()
        }

        findViewById<View>(R.id.btnDetailFollowupStop).setOnClickListener {
            cancelActiveFollowup()
            Toast.makeText(this, "已停止本次追问", Toast.LENGTH_SHORT).show()
        }

        btnSend.setOnClickListener { submitFollowup() }
        etFollowup.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitFollowup()
                true
            } else {
                false
            }
        }
    }

    private fun openComposer(prefillText: String?, requestKeyboard: Boolean) {
        composerCollapsedBar.visibility = View.GONE
        composerExpandedBox.visibility = View.VISIBLE
        updateComposerContextHint()
        if (prefillText != null) {
            etFollowup.setText(prefillText)
            etFollowup.setSelection(etFollowup.text?.length ?: 0)
        }
        if (requestKeyboard) {
            etFollowup.post {
                etFollowup.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(etFollowup, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun closeComposer() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(etFollowup.windowToken, 0)
        etFollowup.clearFocus()
        composerExpandedBox.visibility = View.GONE
        composerCollapsedBar.visibility = View.VISIBLE
    }

    private fun showModelPicker() {
        if (isSending) return
        val models = prefs.getActiveModels()
        if (models.isEmpty()) {
            Toast.makeText(this, "暂无可选模型，请先在主界面同步或配置模型", Toast.LENGTH_SHORT).show()
            return
        }
        val names = models.map { it.label.ifBlank { it.shortLabel } }.toTypedArray()
        val curIdx = models.indexOfFirst { it.id == detailModelId }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("选择追问模型")
            .setSingleChoiceItems(names, curIdx) { d, which ->
                models.getOrNull(which)?.let { chosen ->
                    detailModelId = chosen.id
                    updateModelPills()
                }
                d.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun updateModelPills() {
        val label = "${prefs.activeShortLabelFor(detailModelId)} ▾"
        tvCollapsedModelPill.text = label
        tvDetailModelPill.text = label
    }

    private fun updateComposerContextHint() {
        val fuN = (currentTurns.size - 1).coerceAtLeast(0)
        tvComposerContextHint.text = if (fuN > 0) {
            "继续追问（基于首轮 + $fuN 条追问上下文）"
        } else {
            "继续追问（基于首轮解答上下文）"
        }
    }

    private fun updateThumbnailVisibility() {
        if (!hasThumbnail) {
            ivThumb.visibility = View.GONE
            btnToggleThumb.visibility = View.GONE
            return
        }
        // Automatically tuck thumbnail away while IME is open to maximize visible text & composer room
        val showImage = userExpandedThumb && !lastImeVisible
        ivThumb.visibility = if (showImage) View.VISIBLE else View.GONE
        btnToggleThumb.visibility = View.VISIBLE
        btnToggleThumb.text = if (showImage) "🖼 收起题目原图" else "🖼 展开题目原图"
    }

    private fun renderHeaderAndMeta() {
        tvHeaderTitle.text = if (currentRec.forkedFromId > 0L) "⑂ 分支详情 #${currentRec.id}" else "历史详情 #${currentRec.id}"
        btnStar.text = if (currentRec.isStarred) "★" else "☆"
        btnStar.setTextColor(if (currentRec.isStarred) 0xFFFACC15.toInt() else 0xFF94A3B8.toInt())

        val metaParts = ArrayList<String>()
        metaParts.add(fullTimeFmt.format(Date(currentRec.createdAt)))
        metaParts.add("${currentRec.providerName} · ${currentRec.modelLabel}")
        if (currentRec.isAutoMode) metaParts.add("全自动")
        if (currentRec.followupCount > 0) metaParts.add("含 ${currentRec.followupCount} 次追问")
        if (currentRec.bridgeRef.isNotBlank()) metaParts.add("Bridge ${currentRec.bridgeRef}")
        tvMeta.text = metaParts.joinToString(" | ")

        if (currentRec.forkLabel.isNotBlank()) {
            tvForkBanner.text = "⑂ ${currentRec.forkLabel}"
            tvForkBanner.visibility = View.VISIBLE
        } else {
            tvForkBanner.visibility = View.GONE
        }
    }

    private fun renderAll(scrollToBottom: Boolean) {
        currentTurns = HistoryThreadCodec.resolveTurns(currentRec)
        renderHeaderAndMeta()

        // Thumbnail
        if (currentRec.thumbnailPath.isNotBlank() && File(currentRec.thumbnailPath).isFile) {
            val bmp = BitmapFactory.decodeFile(currentRec.thumbnailPath)
            if (bmp != null) {
                ivThumb.setImageBitmap(bmp)
                hasThumbnail = true
            } else {
                hasThumbnail = false
            }
        } else {
            hasThumbnail = false
        }
        updateThumbnailVisibility()

        // Latest answer & question
        tvAns.text = currentRec.answer.ifBlank { "（无）" }
        btnJumpTurns.visibility = if (OverlayLayoutBudget.isLongAnswer(currentRec.answer) || currentTurns.size > 1) {
            View.VISIBLE
        } else {
            View.GONE
        }

        if (currentRec.question.isNotBlank()) {
            boxQuestion.visibility = View.VISIBLE
            tvQuestion.text = currentRec.question
            // Default collapse very long OCR question if multiple turns exist so answers stay prominent
            questionExpanded = currentRec.question.length <= 280 || currentTurns.size <= 1
            tvQuestion.visibility = if (questionExpanded) View.VISIBLE else View.GONE
            btnToggleQuestion.text = if (questionExpanded) "▾ 【题干】" else "▸ 【题干】（点击展开）"
        } else {
            boxQuestion.visibility = View.GONE
        }

        renderTurnCards()
        updateComposerContextHint()

        if (scrollToBottom) {
            svDetail.post { svDetail.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun renderTurnCards() {
        turnsContainer.removeAllViews()
        val fuCount = (currentTurns.size - 1).coerceAtLeast(0)
        tvTurnsCountHint.text = if (fuCount > 0) {
            "首轮 + $fuCount 条追问 · 可单条撤回 / 退回 / Fork"
        } else {
            "共 1 轮 · 可随时追问或 Fork 新分支"
        }

        val inflater = LayoutInflater.from(this)
        for ((idx, turn) in currentTurns.withIndex()) {
            val card = inflater.inflate(R.layout.item_history_turn, turnsContainer, false)
            val root = card.findViewById<View>(R.id.turnCardRoot)
            val tvBadge = card.findViewById<TextView>(R.id.tvTurnCardBadge)
            val tvTurnMeta = card.findViewById<TextView>(R.id.tvTurnCardMeta)
            val tvPrompt = card.findViewById<TextView>(R.id.tvTurnUserPrompt)
            val tvTurnAns = card.findViewById<TextView>(R.id.tvTurnAnswer)
            val tvTurnExp = card.findViewById<TextView>(R.id.tvTurnExplanation)
            val btnCopy = card.findViewById<TextView>(R.id.btnTurnCopy)
            val btnWithdraw = card.findViewById<TextView>(R.id.btnTurnWithdraw)
            val btnRewind = card.findViewById<TextView>(R.id.btnTurnRewind)
            val btnFork = card.findViewById<TextView>(R.id.btnTurnFork)

            val isInitial = (idx == 0)
            if (isInitial) {
                root.setBackgroundResource(R.drawable.bg_section)
                tvBadge.text = "● 首轮解答"
                tvBadge.setBackgroundResource(R.drawable.bg_pill_model_item)
                tvBadge.setTextColor(0xFF4ADE80.toInt())
                val metaText = buildString {
                    append(turn.modelLabel.ifBlank { currentRec.modelLabel })
                    if (turn.createdAt > 0L) append(" · ").append(shortTimeFmt.format(Date(turn.createdAt)))
                }
                tvTurnMeta.text = metaText
            } else {
                root.setBackgroundResource(R.drawable.bg_followup_turn_card)
                tvBadge.text = "▸ 追问 #$idx"
                tvBadge.setBackgroundResource(R.drawable.bg_pill_model_active)
                tvBadge.setTextColor(0xFFFFFFFF.toInt())
                val metaText = buildString {
                    append(turn.kindLabel.ifBlank { "追问" })
                    if (turn.modelLabel.isNotBlank()) append(" · ").append(turn.modelLabel)
                    if (turn.durationSeconds > 0.0) {
                        append(String.format(Locale.US, " · %.1fs", turn.durationSeconds))
                    }
                    if (turn.createdAt > 0L) append(" · ").append(shortTimeFmt.format(Date(turn.createdAt)))
                }
                tvTurnMeta.text = metaText
            }

            if (turn.userText.isNotBlank()) {
                tvPrompt.text = "问：${turn.userText}"
                tvPrompt.visibility = View.VISIBLE
            } else {
                tvPrompt.visibility = View.GONE
            }

            // Show turn-specific answer box on follow-ups, or on Turn 0 whenever follow-ups exist
            val showTurnAns = turn.answer.isNotBlank() && (!isInitial || currentTurns.size > 1)
            if (showTurnAns) {
                val prefix = if (isInitial) "首轮答案：" else "答："
                tvTurnAns.text = "$prefix${turn.answer}"
                tvTurnAns.visibility = View.VISIBLE
            } else {
                tvTurnAns.visibility = View.GONE
            }

            tvTurnExp.text = turn.explanation.ifBlank { "（无详细解析）" }

            // Copy this single turn
            btnCopy.setOnClickListener {
                val content = buildString {
                    if (turn.userText.isNotBlank()) append("问：").append(turn.userText).append("\n")
                    if (turn.answer.isNotBlank()) append("答：").append(turn.answer).append("\n")
                    if (turn.explanation.isNotBlank()) append(turn.explanation)
                }.trim()
                copyText(if (isInitial) "SnapQuiz 首轮解析" else "SnapQuiz 追问 #$idx", content)
            }

            // Withdraw single follow-up (available on turns 1..K)
            if (!isInitial) {
                btnWithdraw.visibility = View.VISIBLE
                btnWithdraw.setOnClickListener { confirmWithdrawTurn(idx, turn) }
            } else {
                btnWithdraw.visibility = View.GONE
            }

            // Rewind to here (available whenever subsequent follow-ups exist after this turn)
            val hasLaterTurns = idx < currentTurns.lastIndex
            if (hasLaterTurns) {
                btnRewind.visibility = View.VISIBLE
                btnRewind.setOnClickListener { confirmRewindToTurn(idx) }
            } else {
                btnRewind.visibility = View.GONE
            }

            // Fork from this turn (always available on Turn 0 and every follow-up)
            btnFork.setOnClickListener { performForkAtTurn(idx) }

            turnsContainer.addView(card)
        }
    }

    private fun confirmWithdrawTurn(turnIndex: Int, turn: HistoryTurn) {
        if (isSending) {
            Toast.makeText(this, "当前有追问正在生成，请先停止后再操作", Toast.LENGTH_SHORT).show()
            return
        }
        val title = "撤回「追问 #$turnIndex」？"
        val preview = turn.userText.trim().take(50).let { if (it.isNotEmpty()) "\n提问：$it" else "" }
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("撤回后该条追问将从本记录移除，后续追问编号会自动重排，且 AI 下次追问不再参考被撤回内容。$preview")
            .setNegativeButton("取消", null)

        if (turn.userText.isNotBlank()) {
            builder.setPositiveButton("撤回并重编") { _, _ ->
                executeWithdrawTurn(turnIndex, reEditText = turn.userText)
            }
            builder.setNeutralButton("仅撤回") { _, _ ->
                executeWithdrawTurn(turnIndex, reEditText = null)
            }
        } else {
            builder.setPositiveButton("确定撤回") { _, _ ->
                executeWithdrawTurn(turnIndex, reEditText = null)
            }
        }
        builder.show()
    }

    private fun executeWithdrawTurn(turnIndex: Int, reEditText: String?) {
        val nextTurns = HistoryThreadCodec.withdrawTurn(currentTurns, turnIndex)
        val updated = store.replaceTurns(
            recordId = currentRec.id,
            turns = nextTurns,
            baseQuestion = HistoryThreadCodec.extractBaseQuestion(currentRec.question),
            fallbackInitialAnswer = currentRec.initialAnswer.ifBlank { currentTurns.firstOrNull()?.answer.orEmpty() }
        )
        if (updated == null) {
            Toast.makeText(this, "撤回失败，请重试", Toast.LENGTH_SHORT).show()
            return
        }
        // Invalidate live server/direct session so LLM strictly uses remaining turns next time
        closeRemoteSessionQuietly()
        currentRec = updated
        setResult(RESULT_CHANGED)
        renderAll(scrollToBottom = false)

        if (!reEditText.isNullOrBlank()) {
            openComposer(prefillText = reEditText, requestKeyboard = true)
            Toast.makeText(this, "已撤回追问 #$turnIndex，原问题已填回输入框", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "已撤回追问 #$turnIndex", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmRewindToTurn(inclusiveTurnIndex: Int) {
        if (isSending) {
            Toast.makeText(this, "当前有追问正在生成，请先停止后再操作", Toast.LENGTH_SHORT).show()
            return
        }
        val dropCount = (currentTurns.size - 1 - inclusiveTurnIndex).coerceAtLeast(0)
        if (dropCount <= 0) return
        val label = if (inclusiveTurnIndex == 0) "首轮解答" else "追问 #$inclusiveTurnIndex"
        AlertDialog.Builder(this)
            .setTitle("退回到「$label」？")
            .setMessage("将保留截至「$label」的内容并删除其后的 $dropCount 条追问；当前答案与后续追问上下文也将同步回退到此处（如需保留后续追问可改用「⑂ Fork」）。")
            .setPositiveButton("确定退回") { _, _ ->
                val nextTurns = HistoryThreadCodec.rewindToTurn(currentTurns, inclusiveTurnIndex)
                val fallbackAns = currentRec.initialAnswer.ifBlank {
                    currentTurns.firstOrNull()?.answer.orEmpty()
                }.ifBlank { "（首轮原题，详见下方解析）" }
                val updated = store.replaceTurns(
                    recordId = currentRec.id,
                    turns = nextTurns,
                    baseQuestion = HistoryThreadCodec.extractBaseQuestion(currentRec.question),
                    fallbackInitialAnswer = fallbackAns
                )
                if (updated != null) {
                    closeRemoteSessionQuietly()
                    currentRec = updated
                    setResult(RESULT_CHANGED)
                    renderAll(scrollToBottom = false)
                    Toast.makeText(this, "已退回至「$label」（移除 $dropCount 条追问）", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "退回失败，请重试", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun performForkAtTurn(inclusiveTurnIndex: Int) {
        if (isSending) {
            Toast.makeText(this, "当前有追问正在生成，请先停止后再 Fork", Toast.LENGTH_SHORT).show()
            return
        }
        val forked = store.forkRecord(currentRec, inclusiveTurnIndex)
        if (forked == null) {
            Toast.makeText(this, "Fork 分支失败，请重试", Toast.LENGTH_SHORT).show()
            return
        }
        closeRemoteSessionQuietly()
        currentRec = forked
        recordId = forked.id
        setResult(RESULT_CHANGED)
        val pointLabel = if (inclusiveTurnIndex == 0) "首轮解答" else "追问 #$inclusiveTurnIndex"
        renderAll(scrollToBottom = true)
        Toast.makeText(this, "已 Fork 为新历史分支 #${forked.id}（保留至$pointLabel），原记录完好保留", Toast.LENGTH_LONG).show()
    }

    private fun showMoreActionsMenu() {
        val options = arrayOf("复制当前答案", "复制完整问答与解析", "删除此条历史记录")
        AlertDialog.Builder(this)
            .setTitle("更多操作")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> copyText("SnapQuiz 答案", currentRec.answer)
                    1 -> {
                        val all = buildString {
                            if (currentRec.question.isNotBlank()) append("【题目】\n").append(currentRec.question).append("\n\n")
                            append("【答案】\n").append(currentRec.answer).append("\n\n")
                            append("【解析与追问】\n").append(currentRec.explanation)
                        }
                        copyText("SnapQuiz 完整解答", all)
                    }
                    2 -> confirmDeleteRecord()
                }
            }
            .show()
    }

    private fun confirmDeleteRecord() {
        AlertDialog.Builder(this)
            .setTitle("删除该条历史记录？")
            .setMessage("删除后本机将不再保留此条记录（若曾 Fork 过其他分支，分支记录不受影响）。")
            .setPositiveButton("确定删除") { _, _ ->
                cancelActiveFollowup()
                closeRemoteSessionQuietly()
                store.deleteById(currentRec.id)
                setResult(RESULT_CHANGED)
                Toast.makeText(this, "已删除该条记录", Toast.LENGTH_SHORT).show()
                finish()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun clearPendingPreviewFlush() {
        pendingPreviewFlush?.let { mainHandler.removeCallbacks(it) }
        pendingPreviewFlush = null
        lastPreviewFlushMs = 0L
    }

    private fun setSendingState(sending: Boolean, statusText: String = "") {
        isSending = sending
        paneLive.visibility = if (sending) View.VISIBLE else View.GONE
        composerInputRow.visibility = if (sending) View.GONE else View.VISIBLE
        if (sending) {
            tvLiveStatus.text = statusText.ifBlank { "正在分析追问…" }
        } else {
            clearPendingPreviewFlush()
            svLivePreview.visibility = View.GONE
            tvLivePreview.text = ""
        }
    }

    private fun cancelActiveFollowup() {
        activeHandle?.cancel()
        activeHandle = null
        activeJob?.cancel()
        activeJob = null
        setSendingState(false)
    }

    private fun closeRemoteSessionQuietly() {
        val sid = detailSessionId
        detailSessionId = null
        if (!sid.isNullOrBlank()) {
            directClient.closeSession(sid)
            if (prefs.isSelfHostedConfigured()) {
                val url = prefs.serverUrl
                val token = prefs.apiToken
                Thread {
                    try {
                        apiClient.closeSession(url, token, sid)
                    } catch (_: Throwable) {
                    }
                }.start()
            }
        }
    }

    private fun submitFollowup() {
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
        setSendingState(true, "正在向 $modelShort 发送追问…")

        val sidToUse = detailSessionId
        val histCtx = if (sidToUse.isNullOrBlank()) {
            HistoryQueryHelper.buildHistoryContextFromTurns(
                question = currentRec.question,
                turns = currentTurns,
                fallbackAnswer = currentRec.answer
            )
        } else {
            null
        }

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
                    val effModelId = if (detailModelId.startsWith(ProviderProfile.CUSTOM_PREFIX)) {
                        detailModelId
                    } else {
                        result.model.ifBlank { detailModelId }
                    }
                    val effLabel = prefs.activeShortLabelFor(effModelId)
                    val bridgeRef = result.bridge?.ref?.ifBlank { currentRec.bridgeRef } ?: currentRec.bridgeRef

                    val newTurn = HistoryTurn(
                        turnIndex = currentTurns.size,
                        kindLabel = "历史追问",
                        modelId = effModelId,
                        modelLabel = effLabel,
                        userText = questionInput,
                        addedQuestion = result.question.trim(),
                        answer = result.answer.trim(),
                        explanation = result.explanation.ifBlank { result.rawText }.trim(),
                        createdAt = System.currentTimeMillis(),
                        durationSeconds = result.durationSeconds,
                        bridgeRef = bridgeRef
                    )
                    val nextTurns = currentTurns + newTurn
                    val updated = store.replaceTurns(
                        recordId = currentRec.id,
                        turns = nextTurns,
                        baseQuestion = HistoryThreadCodec.extractBaseQuestion(currentRec.question),
                        fallbackInitialAnswer = currentRec.initialAnswer.ifBlank { currentRec.answer },
                        bridgeRef = bridgeRef
                    )
                    if (updated != null) {
                        currentRec = updated
                    }
                    etFollowup.setText("")
                    setResult(RESULT_CHANGED)
                    renderAll(scrollToBottom = true)
                    Toast.makeText(
                        this@HistoryDetailActivity,
                        "已完成第 ${currentRec.followupCount} 次追问并保存",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            override fun onError(message: String) {
                mainHandler.post {
                    if (activeHandle !== handle) return@post
                    activeHandle = null
                    activeJob = null
                    setSendingState(false)
                    Toast.makeText(this@HistoryDetailActivity, "追问失败：$message", Toast.LENGTH_LONG).show()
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

    private fun copyText(label: String, text: String) {
        if (text.isBlank()) {
            Toast.makeText(this, "暂无可复制的内容", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_RECORD_ID = "extra_record_id"
        const val EXTRA_FROM_OVERLAY = "extra_from_overlay"
        const val RESULT_CHANGED = 101
        const val RESULT_LOADED_INTO_OVERLAY = 102
    }
}
