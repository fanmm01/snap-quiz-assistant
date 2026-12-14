package com.snapquiz.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * Lightweight translucent Activity providing 100% crash-free native Android
 * partial text selection handles & system Copy action bar across Android 10-16.
 * Uses an in-process TextSelectPayloadHolder handoff so ultra-long answers never
 * hit Android's Binder TransactionTooLargeException limit.
 */
class TextSelectActivity : AppCompatActivity() {

    private var answerText: String = ""
    private var explanationText: String = ""
    private var questionText: String = ""

    private lateinit var tvAnswer: TextView
    private lateinit var tvExplanation: TextView
    private lateinit var boxQuestion: View
    private lateinit var tvQuestion: TextView
    private lateinit var svBody: ScrollView
    private lateinit var boxExplanation: View
    private lateinit var btnJumpQuestion: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_text_select)

        // Cap card height cleanly to ~84% of display height so ScrollView scrolls smoothly
        val selectCard = findViewById<LinearLayout>(R.id.selectCard)
        val dm = resources.displayMetrics
        selectCard.layoutParams = selectCard.layoutParams.apply {
            height = (dm.heightPixels * 0.84f).toInt()
        }

        tvAnswer = findViewById(R.id.tvSelectAnswer)
        tvExplanation = findViewById(R.id.tvSelectExplanation)
        boxQuestion = findViewById(R.id.boxSelectQuestion)
        tvQuestion = findViewById(R.id.tvSelectQuestion)
        svBody = findViewById(R.id.svSelectBody)
        boxExplanation = findViewById(R.id.boxSelectExplanation)
        btnJumpQuestion = findViewById(R.id.btnSelectJumpQuestion)

        findViewById<View>(R.id.selectScrim).setOnClickListener { finishQuietly() }
        findViewById<View>(R.id.btnSelectCloseX).setOnClickListener { finishQuietly() }
        findViewById<Button>(R.id.btnSheetDone).setOnClickListener { finishQuietly() }

        findViewById<View>(R.id.btnSelectJumpAnswer).setOnClickListener {
            svBody.smoothScrollTo(0, 0)
        }
        findViewById<View>(R.id.btnSelectJumpExplanation).setOnClickListener {
            svBody.smoothScrollTo(0, boxExplanation.top)
        }
        btnJumpQuestion.setOnClickListener {
            if (boxQuestion.visibility == View.VISIBLE) {
                svBody.smoothScrollTo(0, boxQuestion.top)
            }
        }

        findViewById<View>(R.id.btnSheetCopyAnswer).setOnClickListener {
            copyToClipboard("SnapQuiz 答案", answerText)
        }
        findViewById<View>(R.id.btnSheetCopyExplanation).setOnClickListener {
            copyToClipboard("SnapQuiz 解析", explanationText)
        }
        findViewById<View>(R.id.btnSheetCopyQuestion).setOnClickListener {
            copyToClipboard("SnapQuiz 题干", questionText)
        }
        findViewById<Button>(R.id.btnSheetCopyAll).setOnClickListener {
            val all = buildString {
                if (questionText.isNotBlank()) {
                    append("【题目】\n").append(questionText).append("\n\n")
                }
                append("【答案】\n").append(answerText).append("\n\n")
                append("【解析】\n").append(explanationText)
            }
            copyToClipboard("SnapQuiz 完整解答", all)
        }

        bindFromIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        bindFromIntent(intent)
    }

    private fun bindFromIntent(srcIntent: Intent?) {
        val payloadId = srcIntent?.getLongExtra(EXTRA_PAYLOAD_ID, -1L) ?: -1L
        val holderPayload = TextSelectPayloadHolder.peek(payloadId)

        answerText = holderPayload?.answer ?: srcIntent?.getStringExtra(EXTRA_ANSWER).orEmpty()
        explanationText = holderPayload?.explanation ?: srcIntent?.getStringExtra(EXTRA_EXPLANATION).orEmpty()
        questionText = holderPayload?.question ?: srcIntent?.getStringExtra(EXTRA_QUESTION).orEmpty()
        val focusSection = holderPayload?.focusSection ?: srcIntent?.getStringExtra(EXTRA_FOCUS_SECTION).orEmpty()

        tvAnswer.text = answerText.ifBlank { "（无）" }
        tvExplanation.text = explanationText.ifBlank { "（无）" }

        if (questionText.isNotBlank()) {
            boxQuestion.visibility = View.VISIBLE
            btnJumpQuestion.visibility = View.VISIBLE
            tvQuestion.text = questionText
        } else {
            boxQuestion.visibility = View.GONE
            btnJumpQuestion.visibility = View.GONE
        }

        svBody.post {
            if (focusSection == "explanation") {
                svBody.smoothScrollTo(0, boxExplanation.top)
            } else {
                svBody.scrollTo(0, 0)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        FloatingQuizService.setOverlayTemporarilyHidden(true)
    }

    override fun onPause() {
        FloatingQuizService.setOverlayTemporarilyHidden(false)
        super.onPause()
    }

    override fun onDestroy() {
        FloatingQuizService.setOverlayTemporarilyHidden(false)
        super.onDestroy()
    }

    private fun copyToClipboard(label: String, text: String) {
        if (text.isBlank()) {
            Toast.makeText(this, "暂无可复制的内容", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
    }

    private fun finishQuietly() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        const val EXTRA_PAYLOAD_ID = "extra_payload_id"
        const val EXTRA_ANSWER = "extra_answer"
        const val EXTRA_EXPLANATION = "extra_explanation"
        const val EXTRA_QUESTION = "extra_question"
        const val EXTRA_FOCUS_SECTION = "extra_focus_section"
    }
}
