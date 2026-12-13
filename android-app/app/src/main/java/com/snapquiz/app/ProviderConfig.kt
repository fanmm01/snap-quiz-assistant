package com.snapquiz.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class ProviderType(val wire: String, val displayName: String) {
    SNAPQUIZ_SERVER("snapquiz_server", "SnapQuiz 自建服务器"),
    OPENAI_COMPAT("openai_compat", "OpenAI 兼容 API"),
    GEMINI_NATIVE("gemini_native", "Google Gemini 原生"),
    ANTHROPIC_NATIVE("anthropic_native", "Anthropic Claude 原生");

    companion object {
        fun fromWire(w: String?): ProviderType {
            return entries.firstOrNull { it.wire == w } ?: OPENAI_COMPAT
        }
    }
}

sealed class SolveRoute {
    data class SelfHosted(val serverModelId: String) : SolveRoute()
    data class CustomApi(val profile: ProviderProfile, val rawModelId: String) : SolveRoute()
}

data class ProviderPreset(
    val title: String,
    val shortChip: String,
    val type: ProviderType,
    val baseUrl: String,
    val defaultModelsCsv: String
)

data class ProviderProfile(
    val id: String,
    val name: String,
    val type: ProviderType,
    val baseUrl: String,
    val apiKey: String,
    val models: List<ModelOption>,
    val selectedModelId: String,
    val enabled: Boolean = true
) {
    fun effectiveModelId(): String {
        if (selectedModelId.isNotBlank() && models.any { it.id == selectedModelId }) {
            return selectedModelId
        }
        return models.firstOrNull()?.id ?: selectedModelId
    }

    fun toJson(): JSONObject {
        val mArr = JSONArray()
        for (m in models) {
            mArr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("label", m.label)
                    put("short_label", m.shortLabel)
                }
            )
        }
        return JSONObject().apply {
            put("id", id)
            put("name", name)
            put("type", type.wire)
            put("base_url", baseUrl)
            put("api_key", apiKey)
            put("selected_model_id", selectedModelId)
            put("enabled", enabled)
            put("models", mArr)
        }
    }

    companion object {
        const val BUILTIN_SERVER_ID = "builtin_snapquiz_server"
        const val CUSTOM_PREFIX = "custom::"

        fun makeCustomUnifiedId(profileId: String, rawModelId: String): String {
            return "$CUSTOM_PREFIX$profileId::$rawModelId"
        }

        fun parseCustomUnifiedId(unifiedId: String): Pair<String, String>? {
            if (!unifiedId.startsWith(CUSTOM_PREFIX)) return null
            val rest = unifiedId.removePrefix(CUSTOM_PREFIX)
            val sep = rest.indexOf("::")
            if (sep <= 0 || sep + 2 >= rest.length) return null
            return rest.substring(0, sep) to rest.substring(sep + 2)
        }

        val PRESETS = listOf(
            ProviderPreset(
                title = "OpenAI 官方",
                shortChip = "OpenAI",
                type = ProviderType.OPENAI_COMPAT,
                baseUrl = "https://api.openai.com/v1",
                defaultModelsCsv = "gpt-4o,gpt-4o-mini,o4-mini"
            ),
            ProviderPreset(
                title = "OpenRouter 聚合",
                shortChip = "OpenRouter",
                type = ProviderType.OPENAI_COMPAT,
                baseUrl = "https://openrouter.ai/api/v1",
                defaultModelsCsv = "google/gemini-2.5-pro,google/gemini-2.5-flash,openai/gpt-4o,anthropic/claude-sonnet-4"
            ),
            ProviderPreset(
                title = "Google Gemini 官方",
                shortChip = "Gemini 官方",
                type = ProviderType.GEMINI_NATIVE,
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                defaultModelsCsv = "gemini-2.5-flash,gemini-2.5-pro"
            ),
            ProviderPreset(
                title = "Anthropic Claude 官方",
                shortChip = "Claude 官方",
                type = ProviderType.ANTHROPIC_NATIVE,
                baseUrl = "https://api.anthropic.com/v1",
                defaultModelsCsv = "claude-sonnet-4-20250514,claude-3-7-sonnet-latest"
            ),
            ProviderPreset(
                title = "通义千问 DashScope",
                shortChip = "通义千问",
                type = ProviderType.OPENAI_COMPAT,
                baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                defaultModelsCsv = "qwen-vl-max,qwen-vl-plus,qwen2.5-vl-72b-instruct"
            ),
            ProviderPreset(
                title = "智谱 GLM 视觉",
                shortChip = "智谱 GLM",
                type = ProviderType.OPENAI_COMPAT,
                baseUrl = "https://open.bigmodel.cn/api/paas/v4",
                defaultModelsCsv = "glm-4v-plus,glm-4v-flash"
            ),
            ProviderPreset(
                title = "硅基流动 SiliconFlow",
                shortChip = "硅基流动",
                type = ProviderType.OPENAI_COMPAT,
                baseUrl = "https://api.siliconflow.cn/v1",
                defaultModelsCsv = "Qwen/Qwen2.5-VL-72B-Instruct,Pro/Qwen/Qwen2.5-VL-7B-Instruct"
            ),
            ProviderPreset(
                title = "自定义 OpenAI 兼容 / OneAPI",
                shortChip = "自定义中转",
                type = ProviderType.OPENAI_COMPAT,
                baseUrl = "https://your-api-host/v1",
                defaultModelsCsv = "gpt-4o"
            )
        )

        fun parseModelsCsv(csv: String): List<ModelOption> {
            return csv.split(",", "\n", "，", ";")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .map { id ->
                    ModelOption(
                        id = id,
                        label = id,
                        shortLabel = compactModelLabel(id)
                    )
                }
        }

        fun compactModelLabel(modelId: String): String {
            val tail = modelId.substringAfterLast('/')
            return if (tail.length <= 12) tail else tail.take(11) + "…"
        }

        fun newCustom(
            name: String,
            type: ProviderType,
            baseUrl: String,
            apiKey: String,
            models: List<ModelOption>,
            selectedModelId: String = "",
            enabled: Boolean = true
        ): ProviderProfile {
            val safeModels = models.ifEmpty { parseModelsCsv("gpt-4o") }
            return ProviderProfile(
                id = "custom_" + UUID.randomUUID().toString().replace("-", "").take(10),
                name = name.trim().ifBlank { type.displayName },
                type = type,
                baseUrl = baseUrl.trim().trimEnd('/'),
                apiKey = apiKey.trim(),
                models = safeModels,
                selectedModelId = selectedModelId.ifBlank { safeModels.first().id },
                enabled = enabled
            )
        }

        fun fromJson(obj: JSONObject): ProviderProfile? {
            val id = obj.optString("id", "").trim()
            if (id.isEmpty()) return null
            val type = ProviderType.fromWire(obj.optString("type", "openai_compat"))
            val mArr = obj.optJSONArray("models")
            val models = ArrayList<ModelOption>()
            if (mArr != null) {
                for (i in 0 until mArr.length()) {
                    val mo = mArr.optJSONObject(i) ?: continue
                    val mid = mo.optString("id", "").trim()
                    if (mid.isNotEmpty()) {
                        models.add(
                            ModelOption(
                                id = mid,
                                label = mo.optString("label", mid),
                                shortLabel = mo.optString("short_label", compactModelLabel(mid))
                            )
                        )
                    }
                }
            }
            val sel = obj.optString("selected_model_id", "").trim()
            return ProviderProfile(
                id = id,
                name = obj.optString("name", type.displayName),
                type = type,
                baseUrl = obj.optString("base_url", "").trim().trimEnd('/'),
                apiKey = obj.optString("api_key", "").trim(),
                models = models.ifEmpty { parseModelsCsv("gpt-4o") },
                selectedModelId = sel.ifBlank { models.firstOrNull()?.id.orEmpty() },
                enabled = obj.optBoolean("enabled", true)
            )
        }
    }
}
