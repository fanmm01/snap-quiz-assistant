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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryActivity : AppCompatActivity() {

    private lateinit var store: QuizHistoryStore
    private lateinit var tvTitle: TextView
    private lateinit var etSearch: EditText
    private lateinit var btnFilterAll: TextView
    private lateinit var btnFilterStar: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var listView: ListView

    private var starredOnly = false
    private var records: List<HistoryRecord> = emptyList()
    private lateinit var adapter: HistoryAdapter
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
    private val fullTimeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        store = QuizHistoryStore(this)

        tvTitle = findViewById(R.id.tvHistTitle)
        etSearch = findViewById(R.id.etHistSearch)
        btnFilterAll = findViewById(R.id.btnFilterAll)
        btnFilterStar = findViewById(R.id.btnFilterStar)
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

        btnFilterAll.setOnClickListener {
            starredOnly = false
            updateFilterButtons()
            reload()
        }
        btnFilterStar.setOnClickListener {
            starredOnly = true
            updateFilterButtons()
            reload()
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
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
        store.close()
        super.onDestroy()
    }

    private fun updateFilterButtons() {
        btnFilterAll.setBackgroundResource(if (!starredOnly) R.drawable.bg_pill_model_active else R.drawable.bg_pill_model_item)
        btnFilterAll.setTextColor(if (!starredOnly) 0xFFFFFFFF.toInt() else 0xFFCBD5E1.toInt())
        btnFilterStar.setBackgroundResource(if (starredOnly) R.drawable.bg_pill_model_active else R.drawable.bg_pill_model_item)
        btnFilterStar.setTextColor(if (starredOnly) 0xFFFFFFFF.toInt() else 0xFFCBD5E1.toInt())
    }

    private fun reload() {
        val kw = etSearch.text?.toString().orEmpty()
        records = store.query(keyword = kw, starredOnly = starredOnly)
        tvTitle.text = "历史搜题记录 (${records.size})"
        tvEmpty.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun showDetailDialog(rec: HistoryRecord) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_history_detail, null)
        val metaParts = ArrayList<String>()
        metaParts.add(fullTimeFmt.format(Date(rec.createdAt)))
        metaParts.add("${rec.providerName} · ${rec.modelLabel}")
        if (rec.isAutoMode) metaParts.add("全自动")
        if (rec.followupCount > 0) metaParts.add("含 ${rec.followupCount} 次追问")
        if (rec.bridgeRef.isNotBlank()) metaParts.add("Bridge ${rec.bridgeRef}")
        view.findViewById<TextView>(R.id.tvDetailMeta).text = metaParts.joinToString(" | ")

        val ivThumb = view.findViewById<ImageView>(R.id.ivDetailThumb)
        if (rec.thumbnailPath.isNotBlank() && File(rec.thumbnailPath).isFile) {
            val bmp = BitmapFactory.decodeFile(rec.thumbnailPath)
            if (bmp != null) {
                ivThumb.setImageBitmap(bmp)
                ivThumb.visibility = View.VISIBLE
            }
        }

        view.findViewById<TextView>(R.id.tvDetailAnswer).text = rec.answer.ifBlank { "（无）" }
        view.findViewById<TextView>(R.id.tvDetailExplanation).text = rec.explanation.ifBlank { "（无）" }
        val boxQ = view.findViewById<View>(R.id.boxDetailQuestion)
        val tvQ = view.findViewById<TextView>(R.id.tvDetailQuestion)
        if (rec.question.isNotBlank()) {
            boxQ.visibility = View.VISIBLE
            tvQ.text = rec.question
        } else {
            boxQ.visibility = View.GONE
        }

        val dlg = AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("关闭", null)
            .create()

        view.findViewById<View>(R.id.btnDetailCopyAns).setOnClickListener {
            copyText("SnapQuiz 答案", rec.answer)
        }
        view.findViewById<View>(R.id.btnDetailCopyAll).setOnClickListener {
            val all = buildString {
                if (rec.question.isNotBlank()) append("【题目】\n").append(rec.question).append("\n\n")
                append("【答案】\n").append(rec.answer).append("\n\n")
                append("【解析】\n").append(rec.explanation)
            }
            copyText("SnapQuiz 完整解答", all)
        }
        view.findViewById<View>(R.id.btnDetailDelete).setOnClickListener {
            store.deleteById(rec.id)
            dlg.dismiss()
            reload()
            Toast.makeText(this, "已删除该条记录", Toast.LENGTH_SHORT).show()
        }

        dlg.show()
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

            view.findViewById<TextView>(R.id.tvItemAnswer).text = rec.answer.ifBlank { "（详见解析）" }

            val badges = buildString {
                append(rec.modelLabel)
                if (rec.isAutoMode) append(" · 自动")
                if (rec.followupCount > 0) append(" · 追问${rec.followupCount}")
            }
            view.findViewById<TextView>(R.id.tvItemBadges).text = badges
            view.findViewById<TextView>(R.id.tvItemQuestion).text =
                rec.question.ifBlank { rec.explanation.take(80) }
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
