package com.snapquiz.app

enum class ProviderFamily(val key: String, val displayName: String) {
    GEMINI("gemini", "Gemini"),
    CODEX("codex", "Codex"),
    CLAUDE("claude", "Claude(AGY)"),
    CUSTOM("custom", "自定义 API")
}

data class FallbackCandidate(
    val unifiedModelId: String,
    val family: ProviderFamily,
    val displayTag: String
)

enum class AutoResultAction {
    PROCEED,
    FALLBACK_RETRY,
    STOP_FINISHED
}

data class FailureAssessment(
    val action: AutoResultAction,
    val reason: String,
    val isRefusal: Boolean = false
)

/**
 * Pure decision planner for Full-Auto mode refusal detection and multi-provider fallback:
 * - Gemini failure -> Codex -> Claude -> Custom APIs
 * - Codex failure  -> Gemini (priority) -> Claude -> Custom APIs
 * - Claude failure -> Gemini -> Codex -> Custom APIs
 * - Custom failure -> other enabled Custom APIs -> Gemini -> Codex -> Claude
 */
object AutoFallbackPlanner {

    private val REFUSAL_PATTERNS = listOf(
        "无法提供",
        "不能提供",
        "无法回答",
        "无法解答",
        "无法作答",
        "无法协助",
        "不能协助",
        "无法帮忙",
        "不能帮",
        "拒绝回答",
        "无法完成该题",
        "无法给出答案",
        "无法给出该题",
        "无法直接给出",
        "无法为你提供",
        "抱歉，我无法",
        "抱歉,我无法",
        "对不起，我无法",
        "学术诚信",
        "考试作弊",
        "内容政策",
        "违反安全",
        "cannot provide",
        "can't provide",
        "unable to provide",
        "cannot answer",
        "can't answer",
        "unable to answer",
        "cannot assist",
        "can't assist",
        "cannot help with",
        "can't help with",
        "i'm sorry, i cannot",
        "i apologize, but i cannot",
        "academic integrity"
    )

    private val UNRECOGNIZED_PATTERNS = listOf(
        "未识别到有效题目",
        "无法辨认",
        "无法识别"
    )

    private val FINISHED_SCREEN_PATTERNS = listOf(
        "考试已结束",
        "考试已完成",
        "答题已完成",
        "交卷成功",
        "已交卷",
        "最终得分",
        "本次得分",
        "考试成绩",
        "已到达末题",
        "已到末题",
        "无更多题目",
        "全部题目已完成"
    )

    fun classifyFamily(unifiedModelId: String): ProviderFamily {
        val id = unifiedModelId.trim()
        return when {
            id.startsWith(ProviderProfile.CUSTOM_PREFIX) -> ProviderFamily.CUSTOM
            id.startsWith("codex:", ignoreCase = true) -> ProviderFamily.CODEX
            id.contains("claude", ignoreCase = true) -> ProviderFamily.CLAUDE
            else -> ProviderFamily.GEMINI
        }
    }

    fun detectRefusalOrUnanswerable(result: SolveResult): FailureAssessment {
        val plan = result.autoClick
        val answerLower = result.answer.lowercase()
        val combinedLower = listOf(
            result.answer,
            result.explanation,
            plan?.note.orEmpty(),
            result.rawText
        ).joinToString("\n").lowercase()

        val hasRefusalInAnswer = REFUSAL_PATTERNS.any { answerLower.contains(it) }
        val hasRefusalAnywhere = hasRefusalInAnswer || REFUSAL_PATTERNS.any { combinedLower.contains(it) }
        val hasUnrecognized = UNRECOGNIZED_PATTERNS.any { combinedLower.contains(it) }
        val hasFinished = FINISHED_SCREEN_PATTERNS.any { combinedLower.contains(it) }

        val hasValidOptions = plan != null && plan.canContinue && plan.options.isNotEmpty()
        if (hasValidOptions) {
            if (hasRefusalInAnswer) {
                return FailureAssessment(AutoResultAction.FALLBACK_RETRY, "无法提供该题答案", isRefusal = true)
            }
            return FailureAssessment(AutoResultAction.PROCEED, "", isRefusal = false)
        }

        if (hasRefusalAnywhere) {
            val note = plan?.note?.trim().orEmpty()
            val reason = if (note.isNotEmpty() && note.length <= 24) note else "无法提供该题答案"
            return FailureAssessment(AutoResultAction.FALLBACK_RETRY, reason, isRefusal = true)
        }

        if (hasFinished && !hasUnrecognized) {
            val note = plan?.note?.takeIf { it.isNotBlank() } ?: "已到达考试结算/完成页"
            return FailureAssessment(AutoResultAction.STOP_FINISHED, note, isRefusal = false)
        }

        val fallbackReason = plan?.note?.takeIf { it.isNotBlank() }
            ?: if (hasUnrecognized) "未识别到有效题目" else "本题无有效可点击选项"
        return FailureAssessment(AutoResultAction.FALLBACK_RETRY, fallbackReason, isRefusal = false)
    }

    fun buildFallbackChain(
        startUnifiedModelId: String,
        serverModels: List<ModelOption>,
        serverConfigured: Boolean,
        customProviders: List<ProviderProfile>,
        lastFamilyModels: Map<ProviderFamily, String> = emptyMap()
    ): List<FallbackCandidate> {
        val startFamily = classifyFamily(startUnifiedModelId)
        val startCustomProfileId = ProviderProfile.parseCustomUnifiedId(startUnifiedModelId)?.first

        val familyOrder = when (startFamily) {
            ProviderFamily.GEMINI -> listOf(ProviderFamily.CODEX, ProviderFamily.CLAUDE, ProviderFamily.CUSTOM)
            ProviderFamily.CODEX -> listOf(ProviderFamily.GEMINI, ProviderFamily.CLAUDE, ProviderFamily.CUSTOM)
            ProviderFamily.CLAUDE -> listOf(ProviderFamily.GEMINI, ProviderFamily.CODEX, ProviderFamily.CUSTOM)
            ProviderFamily.CUSTOM -> listOf(ProviderFamily.CUSTOM, ProviderFamily.GEMINI, ProviderFamily.CODEX, ProviderFamily.CLAUDE)
        }

        val out = ArrayList<FallbackCandidate>()
        val seenIds = HashSet<String>()
        seenIds.add(startUnifiedModelId)

        for (fam in familyOrder) {
            if (fam == ProviderFamily.CUSTOM) {
                for (p in customProviders) {
                    if (!p.enabled) continue
                    if (p.id == startCustomProfileId) continue
                    if (!p.baseUrl.startsWith("http") || p.apiKey.isBlank()) continue
                    val rawMid = p.effectiveModelId()
                    if (rawMid.isBlank()) continue
                    val uid = ProviderProfile.makeCustomUnifiedId(p.id, rawMid)
                    if (seenIds.add(uid)) {
                        out.add(FallbackCandidate(uid, ProviderFamily.CUSTOM, "自定义·${p.name}"))
                    }
                }
            } else if (serverConfigured) {
                val picked = pickServerModelForFamily(fam, serverModels, lastFamilyModels[fam])
                if (picked != null && seenIds.add(picked.id)) {
                    out.add(
                        FallbackCandidate(
                            unifiedModelId = picked.id,
                            family = fam,
                            displayTag = "${fam.displayName}(${picked.shortLabel})"
                        )
                    )
                }
            }
        }
        return out
    }

    private fun pickServerModelForFamily(
        family: ProviderFamily,
        serverModels: List<ModelOption>,
        preferredId: String?
    ): ModelOption? {
        val candidates = serverModels.filter { !it.isCustom && classifyFamily(it.id) == family }
        if (candidates.isEmpty()) return null

        if (!preferredId.isNullOrBlank()) {
            candidates.firstOrNull { it.id == preferredId }?.let { return it }
        }

        return when (family) {
            ProviderFamily.GEMINI -> {
                candidates.firstOrNull { it.id == "gemini-4-neon-medium" }
                    ?: candidates.firstOrNull { it.id.startsWith("gemini-4-neon-") }
                    ?: candidates.firstOrNull { it.id.endsWith("-medium") }
                    ?: candidates.first()
            }
            ProviderFamily.CODEX -> {
                val preferredCodex = listOf(
                    "codex:gpt-6-sol:medium",
                    "codex:gpt-6.1-sol:medium",
                    "codex:gpt-6.2-sol:medium",
                    "codex:gpt-6-astra:medium",
                    "codex:gpt-6-sol:low"
                )
                preferredCodex.firstNotNullOfOrNull { target -> candidates.firstOrNull { it.id == target } }
                    ?: candidates.firstOrNull { it.id.endsWith(":medium") }
                    ?: candidates.firstOrNull { it.id.endsWith(":low") }
                    ?: candidates.first()
            }
            ProviderFamily.CLAUDE -> {
                candidates.firstOrNull { it.id == "claude-sonnet-5-5-medium" }
                    ?: candidates.firstOrNull { it.id.contains("sonnet", ignoreCase = true) }
                    ?: candidates.firstOrNull { it.id == "claude-opus-5-5-medium" }
                    ?: candidates.first()
            }
            ProviderFamily.CUSTOM -> null
        }
    }
}
