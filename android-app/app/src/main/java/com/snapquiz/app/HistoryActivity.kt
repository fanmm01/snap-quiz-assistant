package com.snapquiz.app

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class HistoryActivity : AppCompatActivity() {

    private lateinit var store: QuizHistoryStore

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
    private var launchingDetail = false
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)

    private val detailLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        launchingDetail = false
        if (res.resultCode == HistoryDetailActivity.RESULT_LOADED_INTO_OVERLAY) {
            finish()
        } else {
            reload()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        store = QuizHistoryStore(this)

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
            records.getOrNull(position)?.let { openDetail(it) }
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
        launchingDetail = false
        if (intent?.getBooleanExtra(EXTRA_FROM_OVERLAY, false) == true) {
            FloatingQuizService.setOverlayTemporarilyHidden(true)
        }
        reload()
    }

    override fun onPause() {
        if (!launchingDetail && intent?.getBooleanExtra(EXTRA_FROM_OVERLAY, false) == true) {
            FloatingQuizService.setOverlayTemporarilyHidden(false)
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (!launchingDetail && intent?.getBooleanExtra(EXTRA_FROM_OVERLAY, false) == true) {
            FloatingQuizService.setOverlayTemporarilyHidden(false)
        }
        store.close()
        super.onDestroy()
    }

    private fun openDetail(rec: HistoryRecord) {
        launchingDetail = true
        val i = Intent(this, HistoryDetailActivity::class.java).apply {
            putExtra(HistoryDetailActivity.EXTRA_RECORD_ID, rec.id)
            putExtra(
                HistoryDetailActivity.EXTRA_FROM_OVERLAY,
                intent?.getBooleanExtra(EXTRA_FROM_OVERLAY, false) == true
            )
        }
        detailLauncher.launch(i)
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
            "匹配 ${records.size} / 共 $totalCount 条 · 点击条目查看分卡、撤回/退回/Fork 与追问"
        } else {
            "共 $totalCount 条记录 · 点击任意记录进入详情页追问、撤回、退回或 Fork"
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
                if (rec.forkedFromId > 0L) append(" · ⑂分支")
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
