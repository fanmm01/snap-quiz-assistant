package com.snapquiz.app

/**
 * Pure Kotlin (zero Android runtime dependency) structured multi-turn thread model,
 * JSON codec, legacy flat-text parser, and Withdraw / Rewind / Fork operations for
 * SnapQuiz v1.6.1+.
 */
data class HistoryTurn(
    val turnIndex: Int, // 0 = initial solve, 1..K = follow-ups
    val kindLabel: String, // "首轮" | "历史追问" | "文字追问" | "截屏补充" | ...
    val modelId: String,
    val modelLabel: String,
    val userText: String = "",
    val addedQuestion: String = "",
    val answer: String = "",
    val explanation: String = "",
    val createdAt: Long = 0L,
    val durationSeconds: Double = 0.0,
    val bridgeRef: String = ""
)

data class MaterializedThread(
    val latestAnswer: String,
    val combinedExplanation: String,
    val mergedQuestion: String,
    val followupCount: Int,
    val turnsJson: String
)

object HistoryThreadCodec {

    private val LEGACY_TURN_SPLIT_RE = Regex(
        """(?:^|\r?\n\r?\n?)──────────────\r?\n▸\s*追问\s*(\d+)（([^）\r\n]+)）\r?\n?"""
    )

    fun extractBaseQuestion(fullQuestion: String): String {
        val trimmed = fullQuestion.trim()
        if (trimmed.isEmpty()) return ""
        val idx = trimmed.indexOf("\n\n[补充题干]\n")
        return if (idx >= 0) trimmed.substring(0, idx).trim() else trimmed
    }

    fun resolveTurns(
        recordId: Long,
        createdAt: Long,
        modelId: String,
        modelLabel: String,
        question: String,
        answer: String,
        initialAnswer: String,
        explanation: String,
        turnsJson: String,
        bridgeRef: String
    ): List<HistoryTurn> {
        if (turnsJson.isNotBlank()) {
            val parsed = deserializeTurns(turnsJson)
            if (parsed.isNotEmpty()) {
                return reindex(parsed)
            }
        }
        return parseLegacyRecord(
            createdAt = createdAt,
            modelId = modelId,
            modelLabel = modelLabel,
            question = question,
            answer = answer,
            initialAnswer = initialAnswer,
            explanation = explanation,
            bridgeRef = bridgeRef
        )
    }

    fun resolveTurns(rec: HistoryRecord): List<HistoryTurn> = resolveTurns(
        recordId = rec.id,
        createdAt = rec.createdAt,
        modelId = rec.modelId,
        modelLabel = rec.modelLabel,
        question = rec.question,
        answer = rec.answer,
        initialAnswer = rec.initialAnswer,
        explanation = rec.explanation,
        turnsJson = rec.turnsJson,
        bridgeRef = rec.bridgeRef
    )

    fun parseLegacyRecord(
        createdAt: Long,
        modelId: String,
        modelLabel: String,
        question: String,
        answer: String,
        initialAnswer: String,
        explanation: String,
        bridgeRef: String
    ): List<HistoryTurn> {
        val exp = explanation.trim()
        val matches = LEGACY_TURN_SPLIT_RE.findAll(exp).toList()
        val baseQ = extractBaseQuestion(question)

        if (matches.isEmpty()) {
            val initAns = initialAnswer.trim().ifBlank { answer.trim() }
            return listOf(
                HistoryTurn(
                    turnIndex = 0,
                    kindLabel = "首轮",
                    modelId = modelId,
                    modelLabel = modelLabel,
                    userText = "",
                    addedQuestion = baseQ,
                    answer = initAns,
                    explanation = exp,
                    createdAt = createdAt,
                    bridgeRef = bridgeRef
                )
            )
        }

        val out = ArrayList<HistoryTurn>(matches.size + 1)
        val firstExp = exp.substring(0, matches.first().range.first).trim()
        out.add(
            HistoryTurn(
                turnIndex = 0,
                kindLabel = "首轮",
                modelId = modelId,
                modelLabel = modelLabel,
                userText = "",
                addedQuestion = baseQ,
                answer = initialAnswer.trim(),
                explanation = firstExp,
                createdAt = createdAt,
                bridgeRef = bridgeRef
            )
        )

        for (i in matches.indices) {
            val m = matches[i]
            val meta = m.groupValues[2].trim()
            val dotIdx = meta.indexOf("·")
            val kind = if (dotIdx >= 0) meta.substring(0, dotIdx).trim().ifBlank { "追问" } else meta.ifBlank { "追问" }
            val mLabel = if (dotIdx >= 0) meta.substring(dotIdx + 1).trim().ifBlank { modelLabel } else modelLabel

            val bodyStart = m.range.last + 1
            val bodyEnd = if (i + 1 < matches.size) matches[i + 1].range.first else exp.length
            val chunk = exp.substring(bodyStart, bodyEnd).trim()

            var rest = chunk
            var uText = ""
            var tAns = ""

            if (rest.startsWith("问：")) {
                val afterAsk = rest.substring(2)
                val ansMarkerIdx = afterAsk.indexOf("\n答：")
                if (ansMarkerIdx >= 0) {
                    uText = afterAsk.substring(0, ansMarkerIdx).trim()
                    rest = afterAsk.substring(ansMarkerIdx + 1)
                } else {
                    val nl = afterAsk.indexOf('\n')
                    if (nl >= 0) {
                        uText = afterAsk.substring(0, nl).trim()
                        rest = afterAsk.substring(nl + 1).trimStart()
                    } else {
                        uText = afterAsk.trim()
                        rest = ""
                    }
                }
            }

            if (rest.startsWith("答：")) {
                val afterAns = rest.substring(2)
                val nl = afterAns.indexOf('\n')
                if (nl >= 0) {
                    tAns = afterAns.substring(0, nl).trim()
                    rest = afterAns.substring(nl + 1).trim()
                } else {
                    tAns = afterAns.trim()
                    rest = ""
                }
            }

            out.add(
                HistoryTurn(
                    turnIndex = i + 1,
                    kindLabel = kind,
                    modelId = "",
                    modelLabel = mLabel,
                    userText = uText,
                    addedQuestion = "",
                    answer = tAns,
                    explanation = rest.trim(),
                    createdAt = createdAt
                )
            )
        }

        // Preserve latest known answer on the final parsed follow-up if blank
        if (out.size > 1 && out.last().answer.isBlank() && answer.isNotBlank()) {
            val last = out.last()
            out[out.lastIndex] = last.copy(answer = answer.trim())
        }
        return reindex(out)
    }

    fun reindex(turns: List<HistoryTurn>): List<HistoryTurn> {
        return turns.mapIndexed { idx, t ->
            if (t.turnIndex == idx) t else t.copy(turnIndex = idx)
        }
    }

    /**
     * Withdraws a single follow-up turn (turnIndex >= 1). Turn 0 (initial solve) cannot be withdrawn.
     */
    fun withdrawTurn(turns: List<HistoryTurn>, turnIndex: Int): List<HistoryTurn> {
        if (turnIndex <= 0 || turnIndex >= turns.size) return reindex(turns)
        val next = ArrayList<HistoryTurn>(turns.size - 1)
        for (i in turns.indices) {
            if (i != turnIndex) {
                next.add(turns[i])
            }
        }
        return reindex(next)
    }

    /**
     * Rewinds the thread back to [inclusiveTurnIndex], dropping all subsequent follow-ups.
     * Passing 0 keeps only the initial solve turn.
     */
    fun rewindToTurn(turns: List<HistoryTurn>, inclusiveTurnIndex: Int): List<HistoryTurn> {
        if (turns.isEmpty()) return emptyList()
        val end = inclusiveTurnIndex.coerceIn(0, turns.lastIndex)
        return reindex(turns.subList(0, end + 1).map { it.copy() })
    }

    /**
     * Creates an independent deep copy of turns [0..inclusiveTurnIndex] for Forking.
     */
    fun forkAtTurn(turns: List<HistoryTurn>, inclusiveTurnIndex: Int): List<HistoryTurn> {
        return rewindToTurn(turns, inclusiveTurnIndex)
    }

    fun buildCombinedExplanation(turns: List<HistoryTurn>): String {
        if (turns.isEmpty()) return ""
        val sb = StringBuilder()
        turns.forEachIndexed { idx, t ->
            if (idx == 0) {
                sb.append(t.explanation.trim())
            } else {
                if (sb.isNotEmpty()) sb.append("\n\n")
                sb.append("──────────────\n")
                val kind = t.kindLabel.ifBlank { "追问" }
                val mdl = t.modelLabel.ifBlank { "AI" }
                sb.append("▸ 追问 $idx（$kind · $mdl）\n")
                if (t.userText.isNotBlank()) {
                    sb.append("问：").append(t.userText.trim()).append("\n")
                }
                if (t.answer.isNotBlank()) {
                    sb.append("答：").append(t.answer.trim()).append("\n")
                }
                sb.append(t.explanation.trim())
            }
        }
        return sb.toString().trim()
    }

    fun materialize(
        turns: List<HistoryTurn>,
        baseQuestion: String,
        fallbackInitialAnswer: String = ""
    ): MaterializedThread {
        val clean = reindex(turns)
        val latestAns = clean.lastOrNull { it.answer.isNotBlank() }?.answer?.trim()
            ?: fallbackInitialAnswer.trim()

        var mergedQ = extractBaseQuestion(baseQuestion)
        for (i in clean.indices) {
            val aq = clean[i].addedQuestion.trim()
            if (aq.isEmpty()) continue
            if (i == 0) {
                if (mergedQ.isEmpty()) mergedQ = aq
            } else {
                mergedQ = HistoryQueryHelper.mergeQuestionText(mergedQ, aq)
            }
        }

        val combinedExp = buildCombinedExplanation(clean)
        val fuCount = (clean.size - 1).coerceAtLeast(0)
        val json = serializeTurns(clean)
        return MaterializedThread(
            latestAnswer = latestAns,
            combinedExplanation = combinedExp,
            mergedQuestion = mergedQ,
            followupCount = fuCount,
            turnsJson = json
        )
    }

    // ==================== Zero-Dependency RFC 8259 JSON Codec ====================

    fun serializeTurns(turns: List<HistoryTurn>): String {
        val sb = StringBuilder(turns.size * 256 + 16)
        sb.append('[')
        turns.forEachIndexed { idx, t ->
            if (idx > 0) sb.append(',')
            sb.append('{')
            sb.append("\"turnIndex\":").append(idx)
            sb.append(",\"kindLabel\":"); appendJsonString(sb, t.kindLabel)
            sb.append(",\"modelId\":"); appendJsonString(sb, t.modelId)
            sb.append(",\"modelLabel\":"); appendJsonString(sb, t.modelLabel)
            sb.append(",\"userText\":"); appendJsonString(sb, t.userText)
            sb.append(",\"addedQuestion\":"); appendJsonString(sb, t.addedQuestion)
            sb.append(",\"answer\":"); appendJsonString(sb, t.answer)
            sb.append(",\"explanation\":"); appendJsonString(sb, t.explanation)
            sb.append(",\"createdAt\":").append(t.createdAt)
            sb.append(",\"durationSeconds\":").append(if (t.durationSeconds.isFinite()) t.durationSeconds else 0.0)
            sb.append(",\"bridgeRef\":"); appendJsonString(sb, t.bridgeRef)
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    fun deserializeTurns(json: String): List<HistoryTurn> {
        val trimmed = json.trim()
        if (trimmed.isEmpty() || trimmed[0] != '[') return emptyList()
        return try {
            val parser = MiniJsonParser(trimmed)
            val arr = parser.parseArray()
            val out = ArrayList<HistoryTurn>(arr.size)
            for ((idx, item) in arr.withIndex()) {
                @Suppress("UNCHECKED_CAST")
                val obj = item as? Map<String, Any?> ?: continue
                out.add(
                    HistoryTurn(
                        turnIndex = (obj["turnIndex"] as? Number)?.toInt() ?: idx,
                        kindLabel = (obj["kindLabel"] as? String).orEmpty(),
                        modelId = (obj["modelId"] as? String).orEmpty(),
                        modelLabel = (obj["modelLabel"] as? String).orEmpty(),
                        userText = (obj["userText"] as? String).orEmpty(),
                        addedQuestion = (obj["addedQuestion"] as? String).orEmpty(),
                        answer = (obj["answer"] as? String).orEmpty(),
                        explanation = (obj["explanation"] as? String).orEmpty(),
                        createdAt = (obj["createdAt"] as? Number)?.toLong() ?: 0L,
                        durationSeconds = (obj["durationSeconds"] as? Number)?.toDouble() ?: 0.0,
                        bridgeRef = (obj["bridgeRef"] as? String).orEmpty()
                    )
                )
            }
            reindex(out)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun appendJsonString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format("\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private class MiniJsonParser(private val s: String) {
        private var pos = 0

        fun parseArray(): List<Any?> {
            skipWs()
            expect('[')
            val list = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                skipWs()
                list.add(parseValue())
                skipWs()
                val ch = peek()
                if (ch == ',') {
                    pos++
                } else if (ch == ']') {
                    pos++
                    return list
                } else {
                    throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseObject(): Map<String, Any?> {
            skipWs()
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                val key = parseString()
                skipWs()
                expect(':')
                skipWs()
                map[key] = parseValue()
                skipWs()
                val ch = peek()
                if (ch == ',') {
                    pos++
                } else if (ch == '}') {
                    pos++
                    return map
                } else {
                    throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseValue(): Any? {
            skipWs()
            return when (val ch = peek()) {
                '"' -> parseString()
                '{' -> parseObject()
                '[' -> parseArray()
                't' -> { expectWord("true"); true }
                'f' -> { expectWord("false"); false }
                'n' -> { expectWord("null"); null }
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '$ch' at $pos")
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < s.length) {
                val ch = s[pos++]
                if (ch == '"') return sb.toString()
                if (ch == '\\') {
                    if (pos >= s.length) throw IllegalArgumentException("Unterminated escape")
                    when (val esc = s[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > s.length) throw IllegalArgumentException("Bad unicode escape")
                            val code = s.substring(pos, pos + 4).toInt(16)
                            pos += 4
                            sb.append(code.toChar())
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek() == '-') pos++
            while (pos < s.length && s[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < s.length && s[pos] == '.') {
                isFloat = true
                pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            val raw = s.substring(start, pos)
            return if (isFloat) raw.toDouble() else raw.toLong()
        }

        private fun expectWord(word: String) {
            if (!s.startsWith(word, pos)) throw IllegalArgumentException("Expected $word at $pos")
            pos += word.length
        }

        private fun expect(ch: Char) {
            if (pos >= s.length || s[pos] != ch) throw IllegalArgumentException("Expected '$ch' at $pos")
            pos++
        }

        private fun peek(): Char = if (pos < s.length) s[pos] else '\u0000'

        private fun skipWs() {
            while (pos < s.length && s[pos] <= ' ') pos++
        }
    }
}
