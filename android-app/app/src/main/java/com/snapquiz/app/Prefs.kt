package com.snapquiz.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class ModelOption(
    val id: String,
    val label: String,
    val shortLabel: String
) {
    val effort: String?
        get() = when {
            id.startsWith("codex:") -> id.substringAfterLast(':', "")
            id.startsWith("gemini-") || id.startsWith("claude-") -> id.substringAfterLast('-')
            else -> null
        }?.let { effortLabels[it] }

    val family: String
        get() = when {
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

    var showQuickDock: Boolean
        get() = sp.getBoolean(KEY_SHOW_QUICK_DOCK, true)
        set(value) = sp.edit().putBoolean(KEY_SHOW_QUICK_DOCK, value).apply()

    var quickDockX: Int
        get() = sp.getInt(KEY_QUICK_DOCK_X, -1)
        set(value) = sp.edit().putInt(KEY_QUICK_DOCK_X, value).apply()

    var quickDockY: Int
        get() = sp.getInt(KEY_QUICK_DOCK_Y, -1)
        set(value) = sp.edit().putInt(KEY_QUICK_DOCK_Y, value).apply()

    var scrollMaxPages: Int
        get() = sp.getInt(KEY_SCROLL_MAX_PAGES, 4).coerceIn(2, 8)
        set(value) = sp.edit().putInt(KEY_SCROLL_MAX_PAGES, value.coerceIn(2, 8)).apply()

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
        private const val KEY_BRIDGE_GROUP = "bridge_group_id"
        private const val KEY_BRIDGE_MODE = "bridge_mode"
        private const val KEY_ALLOW_TOOLS = "allow_tools"
        private const val KEY_SHOW_QUICK_DOCK = "show_quick_dock"
        private const val KEY_QUICK_DOCK_X = "quick_dock_x"
        private const val KEY_QUICK_DOCK_Y = "quick_dock_y"
        private const val KEY_SCROLL_MAX_PAGES = "scroll_max_pages"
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
