package com.snapquiz.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
 * Uses a separate taskAffinity + excludeFromRecents so dismissing it returns
 * straight to the underlying quiz app without surfacing MainActivity.
 */
class TextSelectActivity : AppCompatActivity() {

    private var answerText: String = ""
    private var explanationText: String = ""
    private var questionText: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_text_select)

        answerText = intent?.getStringExtra(EXTRA_ANSWER).orEmpty()
        explanationText = intent?.getStringExtra(EXTRA_EXPLANATION).orEmpty()
        questionText = intent?.getStringExtra(EXTRA_QUESTION).orEmpty()
        val focusSection = intent?.getStringExtra(EXTRA_FOCUS_SECTION).orEmpty()

        // Cap card height cleanly to ~78% of display height so ScrollView scrolls smoothly
        val selectCard = findViewById<LinearLayout>(R.id.selectCard)
        val dm = resources.displayMetrics
        selectCard.layoutParams = selectCard.layoutParams.apply {
            height = (dm.heightPixels * 0.78f).toInt()
        }

        val tvAnswer = findViewById<TextView>(R.id.tvSelectAnswer)
        val tvExplanation = findViewById<TextView>(R.id.tvSelectExplanation)
        val boxQuestion = findViewById<View>(R.id.boxSelectQuestion)
        val tvQuestion = findViewById<TextView>(R.id.tvSelectQuestion)
        val svBody = findViewById<ScrollView>(R.id.svSelectBody)
        val boxExplanation = findViewById<View>(R.id.boxSelectExplanation)

        tvAnswer.text = answerText.ifBlank { "（无）" }
        tvExplanation.text = explanationText.ifBlank { "（无）" }

        if (questionText.isNotBlank()) {
            boxQuestion.visibility = View.VISIBLE
            tvQuestion.text = questionText
        } else {
            boxQuestion.visibility = View.GONE
        }

        findViewById<View>(R.id.selectScrim).setOnClickListener { finishQuietly() }
        findViewById<View>(R.id.btnSelectCloseX).setOnClickListener { finishQuietly() }
        findViewById<Button>(R.id.btnSheetDone).setOnClickListener { finishQuietly() }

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

        if (focusSection == "explanation") {
            svBody.post { svBody.smoothScrollTo(0, boxExplanation.top) }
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
        const val EXTRA_ANSWER = "extra_answer"
        const val EXTRA_EXPLANATION = "extra_explanation"
        const val EXTRA_QUESTION = "extra_question"
        const val EXTRA_FOCUS_SECTION = "extra_focus_section"
    }
}
