package com.snapquiz.app

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Direct client for user-configured custom API providers:
 * - OpenAI-Compatible (/chat/completions + /models)
 * - Google Gemini Native (v1beta/models/{model}:streamGenerateContent?alt=sse)
 * - Anthropic Claude Native (/v1/messages)
 *
 * Supports SSE streaming, multi-image scroll captures, client-side multi-turn follow-ups,
 * and v1.4.0 Full-Auto click coordinate parsing — with zero third-party HTTP dependencies.
 */
class DirectApiClient {

    private data class DirectTurn(
        val role: String, // "user" | "assistant"
        val text: String,
        val imagesBase64: List<String> = emptyList()
    )

    private val legacyHandle = AtomicReference<RequestHandle?>(null)
    private val sessions = ConcurrentHashMap<String, MutableList<DirectTurn>>()

    fun cancelCurrent() {
        legacyHandle.getAndSet(null)?.cancel()
    }

    fun closeSession(sessionId: String?) {
        if (!sessionId.isNullOrBlank()) {
            sessions.remove(sessionId)
        }
    }

    fun testAndFetchModels(profile: ProviderProfile): ModelsTestResult {
        val base = profile.baseUrl.trim().trimEnd('/')
        if (base.isEmpty() || !base.startsWith("http")) {
            return ModelsTestResult(false, "请填写有效的 Base URL（http:// 或 https://）")
        }
        if (profile.apiKey.isBlank()) {
            return ModelsTestResult(false, "请填写 API Key")
        }

        return when (profile.type) {
            ProviderType.OPENAI_COMPAT -> fetchOpenAiModels(base, profile.apiKey, profile.models)
            ProviderType.GEMINI_NATIVE -> fetchGeminiModels(base, profile.apiKey, profile.models)
            ProviderType.ANTHROPIC_NATIVE -> fetchAnthropicModels(base, profile.apiKey, profile.models)
            ProviderType.SNAPQUIZ_SERVER -> ModelsTestResult(false, "自建服务器请使用主界面测试连接")
        }
    }

    private fun fetchOpenAiModels(
        base: String,
        apiKey: String,
        fallback: List<ModelOption>
    ): ModelsTestResult {
        val root = base.removeSuffix("/chat/completions").trimEnd('/')
        val url = "$root/models"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 15000
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code == 401 || code == 403) {
                return ModelsTestResult(false, "鉴权失败 (HTTP $code)：请检查 API Key")
            }
            if (code !in 200..299) {
                return if (fallback.isNotEmpty()) {
                    ModelsTestResult(true, "服务已连通（/models 返回 $code，保留手动填写的 ${fallback.size} 个模型）", fallback.first().id, fallback)
                } else {
                    ModelsTestResult(false, "拉取模型失败 (HTTP $code): ${body.take(120)}")
                }
            }
            val arr = JSONObject(body).optJSONArray("data")
            val parsed = ArrayList<ModelOption>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val mid = arr.optJSONObject(i)?.optString("id", "")?.trim().orEmpty()
                    if (mid.isNotEmpty()) {
                        parsed.add(ModelOption(mid, mid, ProviderProfile.compactModelLabel(mid)))
                    }
                }
            }
            val merged = (fallback + parsed).distinctBy { it.id }.take(120)
            ModelsTestResult(
                ok = true,
                message = "连接成功 · 获取到 ${parsed.size} 个模型",
                defaultModel = merged.firstOrNull()?.id,
                models = merged
            )
        } catch (e: Throwable) {
            ModelsTestResult(false, "连接失败: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun fetchGeminiModels(
        base: String,
        apiKey: String,
        fallback: List<ModelOption>
    ): ModelsTestResult {
        val url = "$base/models?pageSize=100"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 15000
                setRequestProperty("x-goog-api-key", apiKey)
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code == 400 || code == 401 || code == 403) {
                return ModelsTestResult(false, "Gemini 鉴权失败 (HTTP $code): ${body.take(120)}")
            }
            if (code !in 200..299) {
                return ModelsTestResult(false, "连接失败 (HTTP $code): ${body.take(120)}")
            }
            val arr = JSONObject(body).optJSONArray("models")
            val parsed = ArrayList<ModelOption>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val methods = m.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
                    if (methods.isNotEmpty() && !methods.contains("generateContent")) continue
                    val rawName = m.optString("name", "").removePrefix("models/").trim()
                    if (rawName.isNotEmpty()) {
                        val disp = m.optString("displayName", rawName).ifBlank { rawName }
                        parsed.add(ModelOption(rawName, "$disp ($rawName)", ProviderProfile.compactModelLabel(rawName)))
                    }
                }
            }
            val merged = (fallback + parsed).distinctBy { it.id }.take(100)
            ModelsTestResult(
                ok = true,
                message = "Gemini 连接成功 · 同步 ${parsed.size} 个可用模型",
                defaultModel = merged.firstOrNull()?.id,
                models = merged
            )
        } catch (e: Throwable) {
            ModelsTestResult(false, "无法连接 Gemini API: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun fetchAnthropicModels(
        base: String,
        apiKey: String,
        fallback: List<ModelOption>
    ): ModelsTestResult {
        val root = base.removeSuffix("/messages").trimEnd('/')
        val url = "$root/models"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 15000
                setRequestProperty("x-api-key", apiKey)
                setRequestProperty("anthropic-version", "2023-06-01")
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code == 401 || code == 403) {
                return ModelsTestResult(false, "Claude 鉴权失败 (HTTP $code)：请检查 API Key")
            }
            if (code !in 200..299) {
                return if (fallback.isNotEmpty()) {
                    ModelsTestResult(true, "已保存 ${fallback.size} 个模型（该接口不支持 /models 枚举）", fallback.first().id, fallback)
                } else {
                    ModelsTestResult(false, "拉取模型失败 (HTTP $code): ${body.take(120)}")
                }
            }
            val arr = JSONObject(body).optJSONArray("data")
            val parsed = ArrayList<ModelOption>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val id = m.optString("id", "").trim()
                    if (id.isNotEmpty()) {
                        val disp = m.optString("display_name", id).ifBlank { id }
                        parsed.add(ModelOption(id, disp, ProviderProfile.compactModelLabel(id)))
                    }
                }
            }
            val merged = (fallback + parsed).distinctBy { it.id }.take(80)
            ModelsTestResult(
                ok = true,
                message = "Claude 连接成功 · 同步 ${parsed.size} 个模型",
                defaultModel = merged.firstOrNull()?.id,
                models = merged
            )
        } catch (e: Throwable) {
            ModelsTestResult(false, "无法连接 Claude API: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    fun solveBlocking(
        profile: ProviderProfile,
        modelId: String,
        jpegPages: List<ByteArray>,
        sessionId: String?,
        followupText: String?,
        historyContext: String? = null,
        closeSessionId: String?,
        autoClick: Boolean,
        screenWidth: Int,
        screenHeight: Int,
        continueOnTimeout: Boolean = false,
        hardTimeoutMs: Int = 900_000,
        handle: RequestHandle? = null,
        listener: SolveStreamListener
    ) {
        val reqHandle = handle ?: RequestHandle().also {
            legacyHandle.getAndSet(it)?.cancel()
        }
        if (reqHandle.isCancelled) return
        val readTimeoutMs = if (continueOnTimeout) hardTimeoutMs.coerceAtLeast(180_000) else 180_000

        if (!closeSessionId.isNullOrBlank() && closeSessionId != sessionId) {
            sessions.remove(closeSessionId)
        }

        val cleanHistoryCtx = historyContext?.trim().orEmpty()
        val isFollowup = !sessionId.isNullOrBlank() || cleanHistoryCtx.isNotEmpty()
        val effSid = if (!sessionId.isNullOrBlank()) sessionId else "direct_" + UUID.randomUUID().toString().replace("-", "").take(12)
        val existingTurns = if (!sessionId.isNullOrBlank()) sessions[effSid]?.toList().orEmpty() else emptyList()
        val priorTurns = if (existingTurns.isNotEmpty()) {
            existingTurns
        } else if (cleanHistoryCtx.isNotEmpty()) {
            listOf(
                DirectTurn("user", "[历史搜题记录上下文（用户正在对既往历史题目继续追问）]\n$cleanHistoryCtx"),
                DirectTurn("assistant", "已完整了解该历史题目与先前解答，请提出你的追问。")
            )
        } else {
            emptyList()
        }

        val b64Images = jpegPages.map { Base64.encodeToString(it, Base64.NO_WRAP) }
        val promptText = if (isFollowup) {
            QuizResponseParser.buildDirectFollowupPrompt(b64Images.size, followupText.orEmpty())
        } else {
            QuizResponseParser.buildDirectAnswerPrompt(b64Images.size, autoClick, screenWidth, screenHeight)
        }

        val currentUserTurn = DirectTurn("user", promptText, b64Images)
        val conversation = priorTurns + currentUserTurn

        val started = System.nanoTime()
        listener.onStatus(
            "connecting",
            "正在直连 ${profile.name}（${ProviderProfile.compactModelLabel(modelId)}）…"
        )

        try {
            val rawText = when (profile.type) {
                ProviderType.OPENAI_COMPAT -> callOpenAiCompatible(profile, modelId, conversation, readTimeoutMs, reqHandle, listener)
                ProviderType.GEMINI_NATIVE -> callGeminiNative(profile, modelId, conversation, readTimeoutMs, reqHandle, listener)
                ProviderType.ANTHROPIC_NATIVE -> callAnthropicNative(profile, modelId, conversation, readTimeoutMs, reqHandle, listener)
                ProviderType.SNAPQUIZ_SERVER -> throw IllegalStateException("Use ApiClient for SnapQuiz server")
            }
            if (reqHandle.isCancelled) return

            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) {
                listener.onError("模型返回了空响应，请确认所选模型支持图像输入")
                return
            }

            val parsed = QuizResponseParser.parseFullResponse(trimmed)

            // Save conversation in memory (cap 6 sessions, strip older base64 images beyond 2 turns to save RAM)
            if (sessions.size >= 6 && !sessions.containsKey(effSid)) {
                sessions.keys.firstOrNull()?.let { sessions.remove(it) }
            }
            val updatedList = ArrayList<DirectTurn>(priorTurns.size + 2)
            for ((idx, t) in priorTurns.withIndex()) {
                // Keep images on latest turns; drop very old turn images if history grows long
                val keepImgs = priorTurns.size - idx <= 2
                updatedList.add(if (keepImgs) t else t.copy(imagesBase64 = emptyList()))
            }
            updatedList.add(currentUserTurn)
            updatedList.add(DirectTurn("assistant", parsed.cleanRaw))
            sessions[effSid] = updatedList

            val durSec = (System.nanoTime() - started) / 1_000_000_000.0
            val turnIndex = (updatedList.size / 2).coerceAtLeast(1)

            listener.onDone(
                SolveResult(
                    model = modelId,
                    question = parsed.question,
                    answer = parsed.answer,
                    explanation = parsed.explanation,
                    rawText = parsed.cleanRaw,
                    durationSeconds = durSec,
                    warmHit = true,
                    workerTurn = turnIndex,
                    sessionId = effSid,
                    isFollowup = isFollowup,
                    turnIndex = turnIndex,
                    toolCallsUsed = 0,
                    autoClick = parsed.autoClick,
                    bridge = null
                )
            )
        } catch (e: Throwable) {
            if (reqHandle.isCancelled) {
                return
            }
            listener.onError("自定义 API 请求失败: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun callOpenAiCompatible(
        profile: ProviderProfile,
        modelId: String,
        turns: List<DirectTurn>,
        readTimeoutMs: Int,
        handle: RequestHandle,
        listener: SolveStreamListener
    ): String {
        val base = profile.baseUrl.trim().trimEnd('/')
        val endpoint = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"

        val messages = JSONArray()
        for (turn in turns) {
            val msgObj = JSONObject().put("role", turn.role)
            if (turn.imagesBase64.isEmpty()) {
                msgObj.put("content", turn.text)
            } else {
                val contentArr = JSONArray()
                contentArr.put(JSONObject().put("type", "text").put("text", turn.text))
                for (b64 in turn.imagesBase64) {
                    contentArr.put(
                        JSONObject()
                            .put("type", "image_url")
                            .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64"))
                    )
                }
                msgObj.put("content", contentArr)
            }
            messages.put(msgObj)
        }

        val reqBody = JSONObject()
            .put("model", modelId)
            .put("messages", messages)
            .put("stream", true)
            .put("temperature", 0.2)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                doInput = true
                useCaches = false
                connectTimeout = 15000
                readTimeout = readTimeoutMs
                setFixedLengthStreamingMode(reqBody.size)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream, application/json")
                setRequestProperty("Authorization", "Bearer ${profile.apiKey}")
            }
            handle.attach(conn)
            if (handle.isCancelled) return ""
            conn.outputStream.use { it.write(reqBody); it.flush() }

            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
                throw RuntimeException("HTTP $code: ${extractApiError(err)}")
            }

            listener.onStatus("thinking", "${profile.name} 正在分析解答…")
            val ctype = conn.contentType.orEmpty().lowercase()
            val sb = StringBuilder()

            if (ctype.contains("application/json")) {
                val full = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                val content = JSONObject(full)
                    .optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content", "").orEmpty()
                if (content.isNotEmpty()) {
                    sb.append(content)
                    listener.onDelta(content)
                }
                return sb.toString()
            }

            BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("data:")) continue
                    val payload = trimmed.substring(5).trim()
                    if (payload.isEmpty() || payload == "[DONE]") break
                    try {
                        val obj = JSONObject(payload)
                        val delta = obj.optJSONArray("choices")?.optJSONObject(0)
                            ?.optJSONObject("delta")?.optString("content", "").orEmpty()
                        if (delta.isNotEmpty()) {
                            sb.append(delta)
                            listener.onDelta(delta)
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            return sb.toString()
        } finally {
            handle.detach(conn)
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun callGeminiNative(
        profile: ProviderProfile,
        modelId: String,
        turns: List<DirectTurn>,
        readTimeoutMs: Int,
        handle: RequestHandle,
        listener: SolveStreamListener
    ): String {
        val base = profile.baseUrl.trim().trimEnd('/')
        val cleanModel = modelId.removePrefix("models/")
        val endpoint = "$base/models/$cleanModel:streamGenerateContent?alt=sse"

        val contents = JSONArray()
        for (turn in turns) {
            val role = if (turn.role == "assistant") "model" else "user"
            val parts = JSONArray()
            parts.put(JSONObject().put("text", turn.text))
            for (b64 in turn.imagesBase64) {
                parts.put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject().put("mime_type", "image/jpeg").put("data", b64)
                    )
                )
            }
            contents.put(JSONObject().put("role", role).put("parts", parts))
        }

        val reqBody = JSONObject()
            .put("contents", contents)
            .put("generationConfig", JSONObject().put("temperature", 0.2))
            .toString()
            .toByteArray(StandardCharsets.UTF_8)

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                doInput = true
                useCaches = false
                connectTimeout = 15000
                readTimeout = readTimeoutMs
                setFixedLengthStreamingMode(reqBody.size)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("x-goog-api-key", profile.apiKey)
            }
            handle.attach(conn)
            if (handle.isCancelled) return ""
            conn.outputStream.use { it.write(reqBody); it.flush() }

            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
                throw RuntimeException("HTTP $code: ${extractApiError(err)}")
            }

            listener.onStatus("thinking", "Gemini 正在分析解答…")
            val sb = StringBuilder()
            BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("data:")) continue
                    val payload = trimmed.substring(5).trim()
                    if (payload.isEmpty()) continue
                    try {
                        val obj = JSONObject(payload)
                        val parts = obj.optJSONArray("candidates")?.optJSONObject(0)
                            ?.optJSONObject("content")?.optJSONArray("parts") ?: continue
                        for (i in 0 until parts.length()) {
                            val p = parts.optJSONObject(i) ?: continue
                            if (p.optBoolean("thought", false)) continue
                            val txt = p.optString("text", "")
                            if (txt.isNotEmpty()) {
                                sb.append(txt)
                                listener.onDelta(txt)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            return sb.toString()
        } finally {
            handle.detach(conn)
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun callAnthropicNative(
        profile: ProviderProfile,
        modelId: String,
        turns: List<DirectTurn>,
        readTimeoutMs: Int,
        handle: RequestHandle,
        listener: SolveStreamListener
    ): String {
        val base = profile.baseUrl.trim().trimEnd('/')
        val endpoint = if (base.endsWith("/messages")) base else "$base/messages"

        val messages = JSONArray()
        for (turn in turns) {
            val contentArr = JSONArray()
            for (b64 in turn.imagesBase64) {
                contentArr.put(
                    JSONObject()
                        .put("type", "image")
                        .put(
                            "source",
                            JSONObject()
                                .put("type", "base64")
                                .put("media_type", "image/jpeg")
                                .put("data", b64)
                        )
                )
            }
            contentArr.put(JSONObject().put("type", "text").put("text", turn.text))
            messages.put(JSONObject().put("role", turn.role).put("content", contentArr))
        }

        val reqBody = JSONObject()
            .put("model", modelId)
            .put("max_tokens", 4096)
            .put("stream", true)
            .put("messages", messages)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                doInput = true
                useCaches = false
                connectTimeout = 15000
                readTimeout = readTimeoutMs
                setFixedLengthStreamingMode(reqBody.size)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("x-api-key", profile.apiKey)
                setRequestProperty("anthropic-version", "2023-06-01")
            }
            handle.attach(conn)
            if (handle.isCancelled) return ""
            conn.outputStream.use { it.write(reqBody); it.flush() }

            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
                throw RuntimeException("HTTP $code: ${extractApiError(err)}")
            }

            listener.onStatus("thinking", "Claude 正在分析解答…")
            val sb = StringBuilder()
            BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("data:")) continue
                    val payload = trimmed.substring(5).trim()
                    if (payload.isEmpty()) continue
                    try {
                        val obj = JSONObject(payload)
                        if (obj.optString("type") == "content_block_delta") {
                            val delta = obj.optJSONObject("delta")
                            if (delta?.optString("type") == "text_delta") {
                                val txt = delta.optString("text", "")
                                if (txt.isNotEmpty()) {
                                    sb.append(txt)
                                    listener.onDelta(txt)
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            return sb.toString()
        } finally {
            handle.detach(conn)
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun extractApiError(body: String): String {
        return try {
            val j = JSONObject(body)
            val errObj = j.optJSONObject("error")
            errObj?.optString("message", "")?.ifBlank { body.take(160) }
                ?: j.optString("message", body.take(160))
        } catch (_: Throwable) {
            body.take(160)
        }
    }
}
