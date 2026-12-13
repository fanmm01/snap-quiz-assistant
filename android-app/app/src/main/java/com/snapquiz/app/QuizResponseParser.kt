package com.snapquiz.app

import org.json.JSONObject

data class TapTarget(
    val label: String,
    val x: Float,
    val y: Float,
    val page: Int? = null
)

data class AutoClickPlan(
    val coordSpace: String,
    val options: List<TapTarget>,
    val confirmButton: TapTarget?,
    val nextButton: TapTarget?,
    val canContinue: Boolean,
    val note: String
)

data class ParsedQuizResponse(
    val question: String,
    val answer: String,
    val explanation: String,
    val cleanRaw: String,
    val autoClick: AutoClickPlan?
)

object QuizResponseParser {

    private val SECTION_RE = Regex(
        """(?:^|\n)\s*(?:#{1,3}\s*)?(?:\*{1,2})?【\s*(题目|答案|解析)\s*】(?:\*{1,2})?\s*[:：]?\s*"""
    )
    private val AUTO_CLICK_RE = Regex(
        """(?:^|\n)\s*(?:#{1,3}\s*)?(?:\*{1,2})?【\s*自动点击\s*】(?:\*{1,2})?\s*[:：]?\s*"""
    )

    fun parseTarget(obj: JSONObject?): TapTarget? {
        if (obj == null) return null
        if (!obj.has("x") || !obj.has("y")) return null
        val x = obj.optDouble("x", Double.NaN).toFloat()
        val y = obj.optDouble("y", Double.NaN).toFloat()
        if (x.isNaN() || y.isNaN() || x < 0f || y < 0f) return null
        val page = if (obj.has("page") && !obj.isNull("page")) {
            val rawP = obj.optInt("page", -1)
            if (rawP in 0..12) rawP else null
        } else {
            null
        }
        return TapTarget(
            label = obj.optString("label", "").trim().take(32),
            x = x,
            y = y,
            page = page
        )
    }

    fun parseAutoClickJson(obj: JSONObject?): AutoClickPlan? {
        if (obj == null) return null
        val coordSpace = obj.optString("coord_space", "norm_1000").trim().lowercase()
            .let { if (it == "pixel") "pixel" else "norm_1000" }
        val opts = ArrayList<TapTarget>()
        val arr = obj.optJSONArray("options")
        if (arr != null) {
            val maxN = arr.length().coerceAtMost(12)
            for (i in 0 until maxN) {
                parseTarget(arr.optJSONObject(i))?.let { opts.add(it) }
            }
        }
        val confirm = if (obj.isNull("confirm_button")) null else parseTarget(obj.optJSONObject("confirm_button"))
        val next = if (obj.isNull("next_button")) null else parseTarget(obj.optJSONObject("next_button"))
        val canContinue = obj.optBoolean("can_continue", opts.isNotEmpty())
        val note = obj.optString("note", "").trim().take(200)
        return AutoClickPlan(
            coordSpace = coordSpace,
            options = opts,
            confirmButton = confirm,
            nextButton = next,
            canContinue = canContinue,
            note = note
        )
    }

    private fun extractJsonObject(fragment: String): JSONObject? {
        var s = fragment.trim()
        if (s.isEmpty()) return null
        s = s.replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("\\s*```$"), "")
        val start = s.indexOf('{')
        val end = s.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            JSONObject(s.substring(start, end + 1))
        } catch (_: Throwable) {
            null
        }
    }

    fun stripAndParseAutoClick(rawText: String): Pair<String, AutoClickPlan?> {
        val text = rawText.trim()
        if (text.isEmpty()) return "" to null

        val m = AUTO_CLICK_RE.find(text)
        if (m != null) {
            val before = text.substring(0, m.range.first).trimEnd()
            val after = text.substring(m.range.last + 1).trim()
            val obj = extractJsonObject(after)
            return before to parseAutoClickJson(obj)
        }

        val tailIdx = text.lastIndexOf('{')
        if (tailIdx >= 0 && text.substring(tailIdx).contains("\"coord_space\"")) {
            val obj = extractJsonObject(text.substring(tailIdx))
            if (obj != null && (obj.has("options") || obj.has("next_button"))) {
                val cleaned = text.substring(0, tailIdx).trimEnd()
                    .replace(Regex("```(?:json)?\\s*$", RegexOption.IGNORE_CASE), "")
                    .trimEnd()
                return cleaned to parseAutoClickJson(obj)
            }
        }
        return text to null
    }

    fun parseFullResponse(rawText: String): ParsedQuizResponse {
        val (cleanRaw, autoClick) = stripAndParseAutoClick(rawText)
        val text = cleanRaw.trim()
        if (text.isEmpty()) {
            return ParsedQuizResponse("", "", "", "", autoClick)
        }

        val matches = SECTION_RE.findAll(text).toList()
        if (matches.isEmpty()) {
            val firstLine = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: text.take(120)
            return ParsedQuizResponse("", firstLine, text, cleanRaw, autoClick)
        }

        val buckets = HashMap<String, String>()
        for (i in matches.indices) {
            val key = matches[i].groupValues[1]
            val start = matches[i].range.last + 1
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else text.length
            val value = text.substring(start, end).trim()
            val prev = buckets[key]
            buckets[key] = if (prev.isNullOrEmpty()) value else "$prev\n$value"
        }

        val question = buckets["题目"].orEmpty().trim()
        var answer = buckets["答案"].orEmpty().trim()
        val explanation = buckets["解析"].orEmpty().trim()

        if (answer.isEmpty() && explanation.isEmpty()) {
            return ParsedQuizResponse(question, text.take(120), text, cleanRaw, autoClick)
        }
        if (answer.isEmpty()) {
            answer = explanation.lineSequence().firstOrNull()?.trim()?.take(160).orEmpty()
        }
        return ParsedQuizResponse(question, answer, explanation, cleanRaw, autoClick)
    }

    /**
     * Converts a TapTarget from norm_1000 (0..1000) or pixel space into physical screen pixels.
     */
    fun toScreenPixels(
        target: TapTarget,
        coordSpace: String,
        screenW: Int,
        screenH: Int,
        uploadedImgW: Int = 0,
        uploadedImgH: Int = 0
    ): Pair<Float, Float> {
        val sw = screenW.coerceAtLeast(1).toFloat()
        val sh = screenH.coerceAtLeast(1).toFloat()
        val usePixel = coordSpace == "pixel" || target.x > 1000f || target.y > 1000f
        return if (usePixel) {
            val refW = if (uploadedImgW > 0) uploadedImgW.toFloat() else sw
            val refH = if (uploadedImgH > 0) uploadedImgH.toFloat() else sh
            val px = (target.x / refW) * sw
            val py = (target.y / refH) * sh
            px.coerceIn(0f, sw - 1f) to py.coerceIn(0f, sh - 1f)
        } else {
            val px = (target.x / 1000f) * sw
            val py = (target.y / 1000f) * sh
            px.coerceIn(0f, sw - 1f) to py.coerceIn(0f, sh - 1f)
        }
    }

    fun buildDirectAnswerPrompt(
        imageCount: Int,
        autoClick: Boolean,
        screenW: Int,
        screenH: Int
    ): String {
        val multiNote = if (imageCount > 1) {
            "\n本次共附带 $imageCount 张按从上到下顺序连续滚动截取的页面图片（相邻页可能有少量首尾重叠），请合并还原为同一道完整题目后再作答。\n"
        } else {
            ""
        }
        val autoNote = if (autoClick) {
            if (imageCount > 1) {
                "\n【全自动模式附加输出要求】\n" +
                    "请务必在【解析】结束之后，再追加第四段【自动点击】（参考分辨率 ${screenW}×${screenH}），仅输出一个合法 JSON 对象：\n" +
                    "【自动点击】\n" +
                    """{"coord_space":"norm_1000","options":[{"label":"B","x":500,"y":381,"page":$imageCount}],"confirm_button":null,"next_button":{"label":"下一题","x":743,"y":894,"page":0},"can_continue":true,"note":""}""" + "\n" +
                    "- coord_space 固定填 \"norm_1000\"：x、y 为目标中心相对对应那张截屏的千分比(0~1000)，精准定位选项与按钮正中心。\n" +
                    "- page（多页滚屏必填，0~$imageCount）：图片按从上到下编号 1~$imageCount，当前屏幕停留在第 $imageCount 张；若选项在相邻重叠页均完整可见，务必优先填页码最大（最靠近第 $imageCount 张）的页面与坐标；若按钮为固定顶部/底部栏请填 0。\n" +
                    "- options：按点击次序给出所有正确选项坐标；非点选题或未识别到题目请填空数组 [] 且 can_continue=false。\n" +
                    "- confirm_button：若页面有独立的确认/提交按钮请给出坐标，否则 null。\n" +
                    "- next_button：页面上「下一题 / Next」按钮中心坐标，若无则 null。\n"
            } else {
                "\n【全自动模式附加输出要求】\n" +
                    "请务必在【解析】结束之后，再追加第四段【自动点击】（参考分辨率 ${screenW}×${screenH}），仅输出一个合法 JSON 对象：\n" +
                    "【自动点击】\n" +
                    """{"coord_space":"norm_1000","options":[{"label":"B","x":500,"y":381}],"confirm_button":null,"next_button":{"label":"下一题","x":743,"y":894},"can_continue":true,"note":""}""" + "\n" +
                    "- coord_space 固定填 \"norm_1000\"：x 为相对图片左边缘千分比(0~1000)，y 为相对顶边缘千分比(0~1000)，精准定位选项与按钮正中心。\n" +
                    "- options：按点击次序给出所有正确选项坐标；非点选题或未识别到题目请填空数组 [] 且 can_continue=false。\n" +
                    "- confirm_button：若页面有独立的确认/提交按钮请给出坐标，否则 null。\n" +
                    "- next_button：页面上「下一题 / Next」按钮中心坐标，若无则 null。\n"
            }
        } else {
            ""
        }

        return (
            "你是一位严谨高效的手机悬浮窗解题助手。请忽略手机顶部状态栏、底部导航栏与无关按钮。$multiNote\n" +
                "请严格按以下三段固定格式直接输出（不要多余开场白或结束语）：\n" +
                "【题目】\n完整还原题干与全部选项（如有 A/B/C/D 逐行写出）。\n\n" +
                "【答案】\n直接给出明确最终答案（选项字母、数值或结论，简明醒目）。\n\n" +
                "【解析】\n给出简明严谨的推导过程，数学符号优先使用手机易读 Unicode（如 x²、√2、π、≤、≥、≠、→），避免复杂 LaTeX。\n\n" +
                "如果截图中没有题目、画面全黑或无法辨认，请在【答案】中写“未识别到有效题目”。" +
                autoNote
            )
    }

    fun buildDirectFollowupPrompt(imageCount: Int, followupText: String): String {
        val cleanText = followupText.trim()
        val head = when {
            imageCount > 1 && cleanText.isNotEmpty() ->
                "用户针对当前题目补充了 $imageCount 张连续滚动截图，并追问：\n$cleanText\n请结合前文题目与全部补充截图直接解答。"
            imageCount > 1 ->
                "用户针对当前题目补充了 $imageCount 张连续滚动截图，请合并补全题干与条件并重新核对给出最新解答。"
            imageCount == 1 && cleanText.isNotEmpty() ->
                "用户针对当前题目补充了 1 张新截图，并追问：\n$cleanText\n请结合前文与新截图直接解答。"
            imageCount == 1 ->
                "用户针对当前题目补充了 1 张新截图，请结合前文题目与这张补充截图核对并更新解答。"
            else ->
                "用户针对当前题目继续追问：\n$cleanText\n请结合原题与前文解析直接清晰地作答。"
        }
        return "$head\n\n请按以下格式输出：\n【答案】\n简明结论或更新后的最终答案。\n\n【解析】\n清晰推导与详细解释。"
    }
}
