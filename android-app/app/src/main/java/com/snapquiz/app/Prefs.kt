package com.snapquiz.app

import android.content.Context
import android.graphics.RectF
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

data class ModelOption(
    val id: String,
    val label: String,
    val shortLabel: String,
    val customProviderName: String? = null
) {
    val isCustom: Boolean
        get() = id.startsWith(ProviderProfile.CUSTOM_PREFIX)

    val effort: String?
        get() = when {
            isCustom -> shortLabel
            id.startsWith("codex:") -> id.substringAfterLast(':', "").let { effortLabels[it] }
            id.startsWith("gemini-") || id.startsWith("claude-") -> id.substringAfterLast('-').let { effortLabels[it] }
            else -> null
        }

    val family: String
        get() = when {
            isCustom -> "🔌 ${customProviderName?.takeIf { it.isNotBlank() } ?: "自定义"}"
            effort == null -> shortLabel
            id.startsWith("codex:") -> id.substringAfter(':').substringBefore(':').removePrefix("gpt-")
            else -> label.substringBefore(" (").removePrefix("Gemini 4 ").removePrefix("Claude ")
        }

    companion object {
        private val effortLabels = mapOf(
            "minimal" to "极低", "low" to "低", "medium" to "中", "high" to "高",
            "xhigh" to "极高", "max" to "最大", "ultra" to "超强", "persistent" to "持续"
        )
    }
}

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("snapquiz_prefs", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = sp.getString(KEY_SERVER_URL, BuildConfig.DEFAULT_SERVER_URL)?.trim().orEmpty()
            .ifEmpty { BuildConfig.DEFAULT_SERVER_URL }
        set(value) = sp.edit().putString(KEY_SERVER_URL, value.trim().trimEnd('/')).apply()

    var apiToken: String
        get() = sp.getString(KEY_API_TOKEN, BuildConfig.DEFAULT_API_TOKEN)?.trim().orEmpty()
        set(value) = sp.edit().putString(KEY_API_TOKEN, value.trim()).apply()

    var modelId: String
        get() = sp.getString(KEY_MODEL, BuildConfig.DEFAULT_MODEL)?.trim().orEmpty()
            .ifEmpty { BuildConfig.DEFAULT_MODEL }
        set(value) = sp.edit().putString(KEY_MODEL, value.trim()).apply()

    var bridgeGroupId: String
        get() = sp.getString(KEY_BRIDGE_GROUP, BuildConfig.DEFAULT_BRIDGE_GROUP)?.trim().orEmpty()
            .ifEmpty { BuildConfig.DEFAULT_BRIDGE_GROUP }
        set(value) = sp.edit().putString(KEY_BRIDGE_GROUP, value.trim()).apply()

    var bridgeMode: String
        get() = sp.getString(KEY_BRIDGE_MODE, BuildConfig.DEFAULT_BRIDGE_MODE)?.trim().orEmpty()
            .let { if (it == "new") "new" else "append" }
        set(value) = sp.edit().putString(KEY_BRIDGE_MODE, if (value == "new") "new" else "append").apply()

    var allowTools: Boolean
        get() = sp.getBoolean(KEY_ALLOW_TOOLS, true)
        set(value) = sp.edit().putBoolean(KEY_ALLOW_TOOLS, value).apply()

    // v1.5.4: Allow timed-out solve requests to continue running in background until completion
    var allowBgContinueOnTimeout: Boolean
        get() = sp.getBoolean(KEY_ALLOW_BG_CONTINUE_ON_TIMEOUT, true)
        set(value) = sp.edit().putBoolean(KEY_ALLOW_BG_CONTINUE_ON_TIMEOUT, value).apply()

    var showQuickDock: Boolean
        get() = sp.getBoolean(KEY_SHOW_QUICK_DOCK, true)
        set(value) = sp.edit().putBoolean(KEY_SHOW_QUICK_DOCK, value).apply()

    // v1.4.2: Configurable Quick-Action Floating Dock items (下 / 框 / 补 / 长 / 自)
    var dockShowNext: Boolean
        get() = sp.getBoolean(KEY_DOCK_SHOW_NEXT, true)
        set(value) = sp.edit().putBoolean(KEY_DOCK_SHOW_NEXT, value).apply()

    var dockShowCrop: Boolean
        get() = sp.getBoolean(KEY_DOCK_SHOW_CROP, true)
        set(value) = sp.edit().putBoolean(KEY_DOCK_SHOW_CROP, value).apply()

    var dockShowSupp: Boolean
        get() = sp.getBoolean(KEY_DOCK_SHOW_SUPP, true)
        set(value) = sp.edit().putBoolean(KEY_DOCK_SHOW_SUPP, value).apply()

    var dockShowScroll: Boolean
        get() = sp.getBoolean(KEY_DOCK_SHOW_SCROLL, false)
        set(value) = sp.edit().putBoolean(KEY_DOCK_SHOW_SCROLL, value).apply()

    var dockShowAuto: Boolean
        get() = sp.getBoolean(KEY_DOCK_SHOW_AUTO, false)
        set(value) = sp.edit().putBoolean(KEY_DOCK_SHOW_AUTO, value).apply()

    fun quickDockVisibleCount(): Int {
        var c = 0
        if (dockShowNext) c++
        if (dockShowCrop) c++
        if (dockShowSupp) c++
        if (dockShowScroll) c++
        if (dockShowAuto) c++
        return c
    }

    // v1.4.2: Last used normalized region crop rectangle (0f..1f)
    var lastCropRect: RectF?
        get() {
            val raw = sp.getString(KEY_LAST_CROP_RECT, null)?.trim().orEmpty()
            if (raw.isEmpty()) return null
            val parts = raw.split(',')
            if (parts.size != 4) return null
            val l = parts[0].toFloatOrNull() ?: return null
            val t = parts[1].toFloatOrNull() ?: return null
            val r = parts[2].toFloatOrNull() ?: return null
            val b = parts[3].toFloatOrNull() ?: return null
            if (l !in 0f..1f || t !in 0f..1f || r !in 0f..1f || b !in 0f..1f) return null
            if (r - l < 0.04f || b - t < 0.04f) return null
            return RectF(l, t, r, b)
        }
        set(value) {
            if (value == null) {
                sp.edit().remove(KEY_LAST_CROP_RECT).apply()
            } else {
                val enc = "${value.left},${value.top},${value.right},${value.bottom}"
                sp.edit().putString(KEY_LAST_CROP_RECT, enc).apply()
            }
        }

    var quickDockX: Int
        get() = sp.getInt(KEY_QUICK_DOCK_X, -1)
        set(value) = sp.edit().putInt(KEY_QUICK_DOCK_X, value).apply()

    var quickDockY: Int
        get() = sp.getInt(KEY_QUICK_DOCK_Y, -1)
        set(value) = sp.edit().putInt(KEY_QUICK_DOCK_Y, value).apply()

    var scrollMaxPages: Int
        get() = sp.getInt(KEY_SCROLL_MAX_PAGES, 4).coerceAtLeast(1)
        set(value) = sp.edit().putInt(KEY_SCROLL_MAX_PAGES, value.coerceAtLeast(1)).apply()

    // v1.5.0: Unified Multi-Provider Coexistence (Self-hosted Gemini/Codex/Claude + Custom APIs)
    var activeProviderId: String
        get() = sp.getString(KEY_ACTIVE_PROVIDER_ID, ProviderProfile.BUILTIN_SERVER_ID)?.trim().orEmpty()
            .ifEmpty { ProviderProfile.BUILTIN_SERVER_ID }
        set(value) = sp.edit().putString(KEY_ACTIVE_PROVIDER_ID, value.trim().ifEmpty { ProviderProfile.BUILTIN_SERVER_ID }).apply()

    fun isSelfHostedConfigured(): Boolean {
        val u = serverUrl.trim()
        return (u.startsWith("http://") || u.startsWith("https://")) && !u.contains("YOUR_SERVER_IP")
    }

    fun getCustomProviders(): List<ProviderProfile> {
        val raw = sp.getString(KEY_CUSTOM_PROVIDERS_JSON, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<ProviderProfile>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                ProviderProfile.fromJson(obj)?.let { out.add(it) }
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun saveCustomProviders(list: List<ProviderProfile>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(p.toJson())
        }
        sp.edit().putString(KEY_CUSTOM_PROVIDERS_JSON, arr.toString()).apply()
    }

    /**
     * Unified model catalog combining ALL self-hosted server models (Gemini / Codex / Claude)
     * together with ALL enabled Custom API providers' models in a single list.
     */
    fun getUnifiedModels(): List<ModelOption> {
        val out = ArrayList<ModelOption>()
        out.addAll(getModels())
        for (p in getCustomProviders()) {
            if (!p.enabled) continue
            for (m in p.models) {
                val uid = ProviderProfile.makeCustomUnifiedId(p.id, m.id)
                out.add(
                    ModelOption(
                        id = uid,
                        label = "[自定义·${p.name}] ${m.label}",
                        shortLabel = m.shortLabel,
                        customProviderName = p.name
                    )
                )
            }
        }
        return out
    }

    var selectedUnifiedModelId: String
        get() {
            val saved = sp.getString(KEY_UNIFIED_MODEL_ID, null)?.trim().orEmpty()
            if (saved.isNotEmpty()) {
                val parsed = ProviderProfile.parseCustomUnifiedId(saved)
                if (parsed == null) return saved
                val (pid, _) = parsed
                val prof = getCustomProviders().firstOrNull { it.id == pid && it.enabled }
                if (prof != null) return saved
                // Custom profile removed or disabled -> safely fall back to server model
                return modelId
            }
            // Seamless one-time migration from v1.4.x activeProviderId + modelId
            val legacyPid = activeProviderId
            if (legacyPid != ProviderProfile.BUILTIN_SERVER_ID) {
                val prof = getCustomProviders().firstOrNull { it.id == legacyPid && it.enabled }
                if (prof != null) {
                    return ProviderProfile.makeCustomUnifiedId(prof.id, prof.effectiveModelId())
                }
            }
            return modelId
        }
        set(value) {
            val v = value.trim()
            if (v.isEmpty()) return
            sp.edit().putString(KEY_UNIFIED_MODEL_ID, v).apply()
            val parsed = ProviderProfile.parseCustomUnifiedId(v)
            if (parsed != null) {
                val (pid, rawMid) = parsed
                activeProviderId = pid
                val updated = getCustomProviders().map { p ->
                    if (p.id == pid) p.copy(selectedModelId = rawMid) else p
                }
                saveCustomProviders(updated)
            } else {
                activeProviderId = ProviderProfile.BUILTIN_SERVER_ID
                modelId = v
                val fam = AutoFallbackPlanner.classifyFamily(v)
                rememberFamilyModel(fam, v)
            }
        }

    fun resolveRoute(unifiedId: String = selectedUnifiedModelId): SolveRoute {
        val parsed = ProviderProfile.parseCustomUnifiedId(unifiedId)
        if (parsed != null) {
            val (pid, rawMid) = parsed
            val prof = getCustomProviders().firstOrNull { it.id == pid }
            if (prof != null) {
                return SolveRoute.CustomApi(prof, rawMid.ifBlank { prof.effectiveModelId() })
            }
            return SolveRoute.SelfHosted(modelId)
        }
        return SolveRoute.SelfHosted(unifiedId.ifBlank { modelId })
    }

    fun getActiveCustomProvider(): ProviderProfile? {
        return (resolveRoute(selectedUnifiedModelId) as? SolveRoute.CustomApi)?.profile
    }

    fun getActiveProviderName(unifiedId: String = selectedUnifiedModelId): String {
        return when (val r = resolveRoute(unifiedId)) {
            is SolveRoute.CustomApi -> r.profile.name
            is SolveRoute.SelfHosted -> "SnapQuiz 服务器"
        }
    }

    fun getActiveModels(): List<ModelOption> = getUnifiedModels()

    fun getActiveModelId(): String = selectedUnifiedModelId

    fun setActiveModelId(newUnifiedId: String) {
        selectedUnifiedModelId = newUnifiedId
    }

    fun activeShortLabelFor(unifiedId: String): String {
        val parsed = ProviderProfile.parseCustomUnifiedId(unifiedId)
        if (parsed != null) {
            val (pid, rawMid) = parsed
            val prof = getCustomProviders().firstOrNull { it.id == pid }
            val modelShort = prof?.models?.firstOrNull { it.id == rawMid }?.shortLabel
                ?: ProviderProfile.compactModelLabel(rawMid)
            val provShort = prof?.name?.let { if (it.length <= 5) it else it.take(4) + "…" } ?: "自定义"
            return "$provShort·$modelShort"
        }
        return shortLabelFor(unifiedId)
    }

    fun rememberFamilyModel(family: ProviderFamily, serverModelId: String) {
        if (family == ProviderFamily.CUSTOM || serverModelId.isBlank()) return
        sp.edit().putString("last_family_model_${family.key}", serverModelId).apply()
    }

    fun getLastFamilyModels(): Map<ProviderFamily, String> {
        val out = HashMap<ProviderFamily, String>()
        for (f in listOf(ProviderFamily.GEMINI, ProviderFamily.CODEX, ProviderFamily.CLAUDE)) {
            val v = sp.getString("last_family_model_${f.key}", null)?.trim().orEmpty()
            if (v.isNotEmpty()) out[f] = v
        }
        return out
    }

    // v1.4.0+: Full-Auto Mode Randomized Delay Ranges & Guardrails
    var autoOptionDelayMinMs: Long
        get() = sp.getLong(KEY_AUTO_OPT_MIN_MS, 800L).coerceIn(200L, 8000L)
        set(value) {
            val v = value.coerceIn(200L, 8000L)
            val ed = sp.edit().putLong(KEY_AUTO_OPT_MIN_MS, v)
            if (autoOptionDelayMaxMs < v) ed.putLong(KEY_AUTO_OPT_MAX_MS, v)
            ed.apply()
        }

    var autoOptionDelayMaxMs: Long
        get() = sp.getLong(KEY_AUTO_OPT_MAX_MS, 1200L).coerceIn(autoOptionDelayMinMs, 8000L)
        set(value) {
            val v = value.coerceIn(200L, 8000L)
            val ed = sp.edit().putLong(KEY_AUTO_OPT_MAX_MS, v)
            if (autoOptionDelayMinMs > v) ed.putLong(KEY_AUTO_OPT_MIN_MS, v)
            ed.apply()
        }

    var autoNextDelayMinMs: Long
        get() = sp.getLong(KEY_AUTO_NEXT_MIN_MS, 2500L).coerceIn(500L, 15000L)
        set(value) {
            val v = value.coerceIn(500L, 15000L)
            val ed = sp.edit().putLong(KEY_AUTO_NEXT_MIN_MS, v)
            if (autoNextDelayMaxMs < v) ed.putLong(KEY_AUTO_NEXT_MAX_MS, v)
            ed.apply()
        }

    var autoNextDelayMaxMs: Long
        get() = sp.getLong(KEY_AUTO_NEXT_MAX_MS, 3500L).coerceIn(autoNextDelayMinMs, 15000L)
        set(value) {
            val v = value.coerceIn(500L, 15000L)
            val ed = sp.edit().putLong(KEY_AUTO_NEXT_MAX_MS, v)
            if (autoNextDelayMinMs > v) ed.putLong(KEY_AUTO_NEXT_MIN_MS, v)
            ed.apply()
        }

    var autoPostNextSettleMinMs: Long
        get() = sp.getLong(KEY_AUTO_SETTLE_MIN_MS, 1000L).coerceIn(500L, 8000L)
        set(value) {
            val v = value.coerceIn(500L, 8000L)
            val ed = sp.edit().putLong(KEY_AUTO_SETTLE_MIN_MS, v)
            if (autoPostNextSettleMaxMs < v) ed.putLong(KEY_AUTO_SETTLE_MAX_MS, v)
            ed.apply()
        }

    var autoPostNextSettleMaxMs: Long
        get() = sp.getLong(KEY_AUTO_SETTLE_MAX_MS, 1600L).coerceIn(autoPostNextSettleMinMs, 8000L)
        set(value) {
            val v = value.coerceIn(500L, 8000L)
            val ed = sp.edit().putLong(KEY_AUTO_SETTLE_MAX_MS, v)
            if (autoPostNextSettleMinMs > v) ed.putLong(KEY_AUTO_SETTLE_MIN_MS, v)
            ed.apply()
        }

    var autoMaxQuestions: Int
        get() = sp.getInt(KEY_AUTO_MAX_QUESTIONS, 30).coerceIn(5, 200)
        set(value) = sp.edit().putInt(KEY_AUTO_MAX_QUESTIONS, value.coerceIn(5, 200)).apply()

    var autoStopOnSamePage: Boolean
        get() = sp.getBoolean(KEY_AUTO_STOP_ON_SAME_PAGE, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_STOP_ON_SAME_PAGE, value).apply()

    var autoFallbackProvider: Boolean
        get() = sp.getBoolean(KEY_AUTO_FALLBACK_PROVIDER, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_FALLBACK_PROVIDER, value).apply()

    var autoReturnAfterRefusal: Boolean
        get() = sp.getBoolean(KEY_AUTO_RETURN_AFTER_REFUSAL, false)
        set(value) = sp.edit().putBoolean(KEY_AUTO_RETURN_AFTER_REFUSAL, value).apply()

    var autoScrollCapture: Boolean
        get() = sp.getBoolean(KEY_AUTO_SCROLL_CAPTURE, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_SCROLL_CAPTURE, value).apply()

    fun sampleDelayMs(minMs: Long, maxMs: Long): Long {
        if (maxMs <= minMs) return minMs
        return Random.nextLong(minMs, maxMs + 1L)
    }

    fun getModels(): List<ModelOption> {
        val raw = sp.getString(KEY_MODELS_CACHE, null)
        if (!raw.isNullOrBlank()) {
            try {
                val arr = JSONArray(raw)
                val out = ArrayList<ModelOption>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.optString("id", "").trim()
                    if (id.isNotEmpty()) {
                        out.add(
                            ModelOption(
                                id = id,
                                label = o.optString("label", id),
                                shortLabel = o.optString("short_label", fallbackShortLabel(id))
                            )
                        )
                    }
                }
                if (out.isNotEmpty()) return out
            } catch (_: Throwable) {
            }
        }
        return DEFAULT_MODELS
    }

    fun saveModels(models: List<ModelOption>) {
        if (models.isEmpty()) return
        val arr = JSONArray()
        for (m in models) {
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("label", m.label)
                    put("short_label", m.shortLabel)
                }
            )
        }
        sp.edit().putString(KEY_MODELS_CACHE, arr.toString()).apply()
    }

    fun shortLabelFor(id: String): String {
        return getModels().firstOrNull { it.id == id }?.shortLabel ?: fallbackShortLabel(id)
    }

    companion object {
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_API_TOKEN = "api_token"
        private const val KEY_MODEL = "model_id"
        private const val KEY_UNIFIED_MODEL_ID = "unified_model_id"
        private const val KEY_BRIDGE_GROUP = "bridge_group_id"
        private const val KEY_BRIDGE_MODE = "bridge_mode"
        private const val KEY_ALLOW_TOOLS = "allow_tools"
        private const val KEY_ALLOW_BG_CONTINUE_ON_TIMEOUT = "allow_bg_continue_on_timeout"
        private const val KEY_SHOW_QUICK_DOCK = "show_quick_dock"
        private const val KEY_DOCK_SHOW_NEXT = "dock_show_next"
        private const val KEY_DOCK_SHOW_CROP = "dock_show_crop"
        private const val KEY_DOCK_SHOW_SUPP = "dock_show_supp"
        private const val KEY_DOCK_SHOW_SCROLL = "dock_show_scroll"
        private const val KEY_DOCK_SHOW_AUTO = "dock_show_auto"
        private const val KEY_LAST_CROP_RECT = "last_crop_rect"
        private const val KEY_QUICK_DOCK_X = "quick_dock_x"
        private const val KEY_QUICK_DOCK_Y = "quick_dock_y"
        private const val KEY_SCROLL_MAX_PAGES = "scroll_max_pages"
        private const val KEY_ACTIVE_PROVIDER_ID = "active_provider_id"
        private const val KEY_CUSTOM_PROVIDERS_JSON = "custom_providers_json"
        private const val KEY_AUTO_OPT_MIN_MS = "auto_opt_min_ms"
        private const val KEY_AUTO_OPT_MAX_MS = "auto_opt_max_ms"
        private const val KEY_AUTO_NEXT_MIN_MS = "auto_next_min_ms"
        private const val KEY_AUTO_NEXT_MAX_MS = "auto_next_max_ms"
        private const val KEY_AUTO_SETTLE_MIN_MS = "auto_settle_min_ms"
        private const val KEY_AUTO_SETTLE_MAX_MS = "auto_settle_max_ms"
        private const val KEY_AUTO_MAX_QUESTIONS = "auto_max_questions"
        private const val KEY_AUTO_STOP_ON_SAME_PAGE = "auto_stop_on_same_page"
        private const val KEY_AUTO_FALLBACK_PROVIDER = "auto_fallback_provider"
        private const val KEY_AUTO_RETURN_AFTER_REFUSAL = "auto_return_after_refusal"
        private const val KEY_AUTO_SCROLL_CAPTURE = "auto_scroll_capture"
        private const val KEY_MODELS_CACHE = "models_cache_json"

        val DEFAULT_MODELS = listOf(
            ModelOption("gemini-4-neon-low", "Gemini 4 Neon (Low / 极速)", "Neon低"),
            ModelOption("gemini-4-neon-medium", "Gemini 4 Neon (Medium / 推荐默认)", "Neon中"),
            ModelOption("gemini-4-neon-high", "Gemini 4 Neon (High / 深度)", "Neon高"),
            ModelOption("gemini-4-neon-xhigh", "Gemini 4 Neon (XHigh / 难题)", "Neon极高"),
            ModelOption("gemini-4-hydrogen-medium", "Gemini 4 Hydrogen (Medium)", "H2中"),
            ModelOption("gemini-4-hydrogen-high", "Gemini 4 Hydrogen (High)", "H2高"),
            ModelOption("gemini-4-carbon-medium", "Gemini 4 Carbon (Medium)", "Carbon中"),
            ModelOption("claude-sonnet-5-5-medium", "Claude Sonnet 5.5 (Medium)", "Sonnet中"),
            ModelOption("claude-opus-5-5-medium", "Claude Opus 5.5 (Medium)", "Opus中"),
        )

        fun fallbackShortLabel(model: String): String {
            return when {
                model.startsWith("codex:") -> "Codex"
                model.contains("neon-xhigh", true) -> "Neon极高"
                model.contains("neon-high", true) -> "Neon高"
                model.contains("neon-medium", true) -> "Neon中"
                model.contains("neon-low", true) -> "Neon低"
                model.contains("hydrogen-high", true) -> "H2高"
                model.contains("hydrogen-medium", true) -> "H2中"
                model.contains("hydrogen-low", true) -> "H2低"
                model.contains("carbon-high", true) -> "Carbon高"
                model.contains("carbon-medium", true) -> "Carbon中"
                model.contains("sonnet", true) -> "Sonnet"
                model.contains("opus", true) -> "Opus"
                else -> model.take(10)
            }
        }
    }
}
