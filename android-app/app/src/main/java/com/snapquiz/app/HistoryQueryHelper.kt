package com.snapquiz.app

/**
 * Pure, unit-testable query tokenization, time-range filtering, and history
 * context serialization helpers shared by HistoryActivity, QuizHistoryStore,
 * and FloatingQuizService (v1.6.0).
 */
object HistoryQueryHelper {

    enum class Category {
        ALL,
        STARRED,
        WITH_FOLLOWUP,
        AUTO_MODE
    }

    enum class TimeRange(val label: String) {
        ALL("不限时间"),
        TODAY("今天"),
        LAST_7_DAYS("近7天"),
        LAST_30_DAYS("近30天")
    }

    const val MAX_HISTORY_CONTEXT_CHARS = 12_000
    const val MAX_SEARCH_TOKENS = 6

    fun tokenizeKeywords(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        return trimmed
            .split(Regex("\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_SEARCH_TOKENS)
    }

    fun computeSinceTimestampMs(
        range: TimeRange,
        nowMs: Long,
        startOfTodayMs: Long
    ): Long {
        val dayMs = 86_400_000L
        return when (range) {
            TimeRange.ALL -> 0L
            TimeRange.TODAY -> startOfTodayMs.coerceAtLeast(0L)
            TimeRange.LAST_7_DAYS -> (nowMs - 7L * dayMs).coerceAtLeast(0L)
            TimeRange.LAST_30_DAYS -> (nowMs - 30L * dayMs).coerceAtLeast(0L)
        }
    }

    fun buildHistoryContext(
        question: String,
        answer: String,
        explanation: String,
        maxChars: Int = MAX_HISTORY_CONTEXT_CHARS
    ): String {
        val cap = maxChars.coerceAtLeast(600)
        val q = question.trim()
        val a = answer.trim()
        val e = explanation.trim()

        val sb = StringBuilder()
        if (q.isNotEmpty()) {
            sb.append("【原题】\n").append(truncateWithMiddleEllipsis(q, (cap * 0.34).toInt().coerceAtLeast(300))).append("\n\n")
        }
        if (a.isNotEmpty()) {
            sb.append("【先前答案】\n").append(truncateWithMiddleEllipsis(a, (cap * 0.24).toInt().coerceAtLeast(240))).append("\n\n")
        }
        if (e.isNotEmpty()) {
            val remaining = (cap - sb.length - 32).coerceAtLeast(240)
            sb.append("【先前解析与追问记录】\n").append(truncateHeadAndTail(e, remaining))
        }
        val out = sb.toString().trim()
        return if (out.length <= cap) out else out.substring(0, cap)
    }

    fun buildHistoryContextFromTurns(
        question: String,
        turns: List<HistoryTurn>,
        fallbackAnswer: String = "",
        maxChars: Int = MAX_HISTORY_CONTEXT_CHARS
    ): String {
        val mat = HistoryThreadCodec.materialize(
            turns = turns,
            baseQuestion = question,
            fallbackInitialAnswer = fallbackAnswer
        )
        return buildHistoryContext(
            question = mat.mergedQuestion,
            answer = mat.latestAnswer,
            explanation = mat.combinedExplanation,
            maxChars = maxChars
        )
    }

    fun appendHistoryFollowup(
        existingExplanation: String,
        followupNo: Int,
        kindLabel: String,
        modelShortLabel: String,
        userText: String,
        newAnswer: String,
        newExplanation: String,
        rawText: String = ""
    ): String {
        val body = newExplanation.trim().ifBlank { rawText.trim() }
        val sb = StringBuilder()
        val prev = existingExplanation.trimEnd()
        if (prev.isNotEmpty()) {
            sb.append(prev).append("\n\n")
        }
        sb.append("──────────────\n")
        sb.append("▸ 追问 ${followupNo.coerceAtLeast(1)}（${kindLabel.ifBlank { "历史追问" }} · $modelShortLabel）\n")
        val cleanUser = userText.trim()
        if (cleanUser.isNotEmpty()) {
            sb.append("问：").append(cleanUser).append("\n")
        }
        val cleanAns = newAnswer.trim()
        if (cleanAns.isNotEmpty()) {
            sb.append("答：").append(cleanAns).append("\n")
        }
        sb.append(body)
        return sb.toString().trimEnd()
    }

    fun mergeQuestionText(existingQuestion: String, addedQuestion: String): String {
        val oldQ = existingQuestion.trim()
        val newQ = addedQuestion.trim()
        return when {
            newQ.isEmpty() -> oldQ
            oldQ.isEmpty() -> newQ
            oldQ.contains(newQ) -> oldQ
            else -> "$oldQ\n\n[补充题干]\n$newQ"
        }
    }

    private fun truncateWithMiddleEllipsis(text: String, maxLen: Int): String {
        if (text.length <= maxLen) return text
        val safe = maxLen.coerceAtLeast(64)
        val head = (safe * 0.72).toInt().coerceAtLeast(32)
        val tail = (safe - head - 18).coerceAtLeast(16)
        return text.substring(0, head) + "\n…（中段已省略）…\n" + text.substring(text.length - tail)
    }

    private fun truncateHeadAndTail(text: String, maxLen: Int): String {
        if (text.length <= maxLen) return text
        val safe = maxLen.coerceAtLeast(64)
        // Keep initial explanation plus the most recent follow-up turns at the tail
        val head = (safe * 0.45).toInt().coerceAtLeast(32)
        val tail = (safe - head - 20).coerceAtLeast(24)
        return text.substring(0, head) + "\n…（中间过长已省略）…\n" + text.substring(text.length - tail)
    }
}
