package com.snapquiz.app

import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RequestHandle {
    private val cancelled = AtomicBoolean(false)
    private val currentConn = AtomicReference<HttpURLConnection?>(null)
    private val wakeCallback = AtomicReference<(() -> Unit)?>(null)
    private val wakeLock = Object()

    val isCancelled: Boolean
        get() = cancelled.get()

    fun attach(conn: HttpURLConnection?) {
        currentConn.set(conn)
        if (cancelled.get() && conn != null) {
            try {
                conn.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    fun detach(conn: HttpURLConnection?) {
        currentConn.compareAndSet(conn, null)
    }

    fun setOnWakeProbe(cb: (() -> Unit)?) {
        wakeCallback.set(cb)
    }

    /**
     * Wakes any sleeping background poller immediately (e.g. on screen-on / Doze wakeup)
     * without cancelling the request, and optionally triggers an active task probe.
     */
    fun wakePoll() {
        synchronized(wakeLock) {
            wakeLock.notifyAll()
        }
        if (!cancelled.get()) {
            try {
                wakeCallback.get()?.invoke()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Sleeps up to [ms] milliseconds unless cancelled or woken early via [wakePoll].
     * Returns false if the request has been cancelled.
     */
    fun sleepOrWake(ms: Long): Boolean {
        if (cancelled.get()) return false
        if (ms <= 0L) return !cancelled.get()
        synchronized(wakeLock) {
            if (cancelled.get()) return false
            try {
                wakeLock.wait(ms)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return !cancelled.get()
    }

    fun cancel() {
        cancelled.set(true)
        wakeCallback.set(null)
        val conn = currentConn.getAndSet(null)
        try {
            conn?.disconnect()
        } catch (_: Throwable) {
        }
        synchronized(wakeLock) {
            wakeLock.notifyAll()
        }
    }
}

data class BridgeInfo(
    val ok: Boolean,
    val ref: String,
    val shortRef: String,
    val name: String,
    val contentUrl: String,
    val questionNo: Int,
    val error: String
)

data class SolveResult(
    val model: String,
    val question: String,
    val answer: String,
    val explanation: String,
    val rawText: String,
    val durationSeconds: Double,
    val warmHit: Boolean,
    val workerTurn: Int,
    val sessionId: String,
    val isFollowup: Boolean,
    val turnIndex: Int,
    val toolCallsUsed: Int,
    val autoClick: AutoClickPlan? = null,
    val bridge: BridgeInfo?
)

data class ModelsTestResult(
    val ok: Boolean,
    val message: String,
    val defaultModel: String? = null,
    val models: List<ModelOption> = emptyList()
)

interface SolveStreamListener {
    fun onTaskStarted(taskId: String, softTimeoutSec: Int) {}
    fun onSoftTimeout(taskId: String?, elapsedSec: Int, message: String) {}
    fun onStatus(stage: String, message: String)
    fun onDelta(deltaText: String)
    fun onDone(result: SolveResult)
    fun onError(message: String)
}

class ApiClient {
    private val legacyHandle = AtomicReference<RequestHandle?>(null)

    fun cancelCurrent() {
        legacyHandle.getAndSet(null)?.cancel()
    }

    fun testConnection(serverUrl: String, token: String): ModelsTestResult {
        val base = serverUrl.trim().trimEnd('/')
        if (base.isEmpty() || base.contains("YOUR_SERVER_IP")) {
            return ModelsTestResult(false, "请先填写有效的服务器地址")
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$base/api/models").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 10000
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code == 401) {
                ModelsTestResult(false, "鉴权失败 (401)：请检查 API Token")
            } else if (code !in 200..299) {
                ModelsTestResult(false, "连接失败 (HTTP $code): ${body.take(120)}")
            } else {
                val json = JSONObject(body)
                val defModel = json.optString("default_model", BuildConfig.DEFAULT_MODEL)
                val modelsArr = json.optJSONArray("models")
                val parsedModels = ArrayList<ModelOption>()
                if (modelsArr != null) {
                    for (i in 0 until modelsArr.length()) {
                        val m = modelsArr.getJSONObject(i)
                        val mid = m.optString("id", "").trim()
                        if (mid.isNotEmpty()) {
                            parsedModels.add(
                                ModelOption(
                                    id = mid,
                                    label = m.optString("label", mid),
                                    shortLabel = m.optString("short_label", Prefs.fallbackShortLabel(mid))
                                )
                            )
                        }
                    }
                }
                ModelsTestResult(
                    ok = true,
                    message = "连接成功 · 已同步 ${parsedModels.size} 个模型",
                    defaultModel = defModel,
                    models = parsedModels
                )
            }
        } catch (e: Throwable) {
            ModelsTestResult(false, "无法连接服务器: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Fire-and-forget warmup request so the server pre-spawns the selected worker
     * while the user switches to their quiz app.
     */
    fun warmupModel(serverUrl: String, token: String, model: String) {
        val base = serverUrl.trim().trimEnd('/')
        if (base.isEmpty() || base.contains("YOUR_SERVER_IP")) return
        var conn: HttpURLConnection? = null
        try {
            val payload = JSONObject().put("model", model).toString().toByteArray(StandardCharsets.UTF_8)
            conn = (URL("$base/api/warmup").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 15000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            conn.outputStream.use { it.write(payload) }
            conn.responseCode
        } catch (_: Throwable) {
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Fire-and-forget notification to release an active server-side quiz session.
     */
    fun closeSession(serverUrl: String, token: String, sessionId: String) {
        val base = serverUrl.trim().trimEnd('/')
        if (base.isEmpty() || base.contains("YOUR_SERVER_IP") || sessionId.isBlank()) return
        var conn: HttpURLConnection? = null
        try {
            val payload = JSONObject().put("session_id", sessionId).toString().toByteArray(StandardCharsets.UTF_8)
            conn = (URL("$base/api/session/close").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4000
                readTimeout = 5000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            conn.outputStream.use { it.write(payload) }
            conn.responseCode
        } catch (_: Throwable) {
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    fun solveBlocking(
        serverUrl: String,
        token: String,
        model: String,
        bridgeGroupId: String,
        bridgeMode: String,
        jpegBytes: ByteArray? = null,
        jpegPages: List<ByteArray> = emptyList(),
        sessionId: String? = null,
        followupText: String? = null,
        historyContext: String? = null,
        closeSessionId: String? = null,
        allowTools: Boolean = true,
        autoClick: Boolean = false,
        screenWidth: Int = 0,
        screenHeight: Int = 0,
        continueOnTimeout: Boolean = false,
        handle: RequestHandle? = null,
        listener: SolveStreamListener
    ) {
        val reqHandle = handle ?: RequestHandle().also {
            legacyHandle.getAndSet(it)?.cancel()
        }
        if (reqHandle.isCancelled) return

        val pages = when {
            jpegPages.isNotEmpty() -> jpegPages
            jpegBytes != null && jpegBytes.isNotEmpty() -> listOf(jpegBytes)
            else -> emptyList()
        }

        val base = serverUrl.trim().trimEnd('/')
        val boundary = "----SnapQuizApp" + UUID.randomUUID().toString().replace("-", "")
        val fields = LinkedHashMap<String, String>()
        fields["model"] = model
        fields["bridge_group_id"] = bridgeGroupId
        fields["bridge_mode"] = bridgeMode
        fields["stream"] = "1"
        fields["allow_tools"] = if (allowTools) "1" else "0"
        if (continueOnTimeout) {
            fields["continue_on_timeout"] = "1"
        }
        if (autoClick) {
            fields["auto_click"] = "1"
            if (screenWidth > 0) fields["screen_width"] = screenWidth.toString()
            if (screenHeight > 0) fields["screen_height"] = screenHeight.toString()
        }
        if (!sessionId.isNullOrBlank()) {
            fields["session_id"] = sessionId.trim()
        }
        if (!followupText.isNullOrBlank()) {
            fields["followup_text"] = followupText.trim()
        }
        if (!historyContext.isNullOrBlank()) {
            fields["history_context"] = historyContext.trim()
        }
        if (!closeSessionId.isNullOrBlank()) {
            fields["close_session_id"] = closeSessionId.trim()
        }

        val payload = buildMultipartBody(
            boundary = boundary,
            fields = fields,
            fileField = "image",
            mimeType = "image/jpeg",
            files = pages
        )

        val startedMs = System.currentTimeMillis()
        val serverTaskIdRef = AtomicReference<String?>(null)
        val softTimeoutSecRef = AtomicInteger(150)
        val softTimeoutNotified = AtomicBoolean(false)
        val terminalDelivered = AtomicBoolean(false)
        val forced150Done = AtomicBoolean(false)
        val forced300Done = AtomicBoolean(false)
        val wakeProbeInFlight = AtomicBoolean(false)

        fun deliverDone(res: SolveResult) {
            if (terminalDelivered.compareAndSet(false, true)) {
                listener.onDone(res)
                // Cleanly close any redundant SSE / milestone / poll threads now that result is delivered
                reqHandle.cancel()
            }
        }

        fun deliverError(msg: String) {
            if (terminalDelivered.compareAndSet(false, true)) {
                listener.onError(msg)
                reqHandle.cancel()
            }
        }

        fun deliverSoftTimeout(tid: String?, elapsed: Int, msg: String) {
            if (!terminalDelivered.get() && softTimeoutNotified.compareAndSet(false, true)) {
                listener.onSoftTimeout(tid, elapsed, msg)
            }
        }

        fun probeTaskOnce(taskId: String, attachToMainHandle: Boolean, milestoneTag: String? = null): PollOutcome {
            if (reqHandle.isCancelled || terminalDelivered.get()) return PollOutcome.DONE
            var pollConn: HttpURLConnection? = null
            return try {
                pollConn = (URL("$base/api/solve/task/$taskId").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 12000
                    useCaches = false
                    if (token.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer $token")
                    }
                }
                if (attachToMainHandle) {
                    reqHandle.attach(pollConn)
                }
                if (reqHandle.isCancelled || terminalDelivered.get()) return PollOutcome.DONE

                val code = pollConn.responseCode
                val body = (if (code in 200..299) pollConn.inputStream else pollConn.errorStream)
                    ?.bufferedReader(StandardCharsets.UTF_8)
                    ?.use { it.readText() }
                    .orEmpty()

                if (code == 404) {
                    deliverError("后台任务已过期或不存在")
                    return PollOutcome.ERROR
                }
                if (code == 401 || code == 403) {
                    deliverError("后台轮询鉴权失败 (HTTP $code)")
                    return PollOutcome.ERROR
                }
                if (code !in 200..299) {
                    return PollOutcome.TRANSIENT_FAILURE
                }

                val obj = JSONObject(body)
                when (obj.optString("status", "")) {
                    "done" -> {
                        val resObj = obj.optJSONObject("result")
                        if (resObj != null) {
                            deliverDone(parseSolveResultJson(resObj, model, sessionId))
                        } else {
                            deliverError("后台任务完成但缺少结果字段")
                        }
                        PollOutcome.DONE
                    }
                    "error" -> {
                        deliverError(obj.optString("error", "后台解题失败"))
                        PollOutcome.ERROR
                    }
                    "running" -> {
                        val elapsed = obj.optDouble(
                            "elapsed_seconds",
                            (System.currentTimeMillis() - startedMs) / 1000.0
                        ).toInt()
                        val softSec = softTimeoutSecRef.get()
                        if (elapsed >= softSec) {
                            deliverSoftTimeout(
                                taskId,
                                elapsed,
                                "答题已超过 ${softSec}s，仍在后台继续运行（完成后自动写入历史；未点击重试将自动显示）"
                            )
                        }
                        val stage = obj.optString("last_stage", "thinking")
                        val rawMsg = obj.optString("last_message", "后台继续解答中…")
                        val displayMsg = if (!milestoneTag.isNullOrBlank()) {
                            "[$milestoneTag 补查] $rawMsg"
                        } else {
                            rawMsg
                        }
                        if (!terminalDelivered.get()) {
                            listener.onStatus(stage, displayMsg)
                        }
                        PollOutcome.RUNNING
                    }
                    else -> PollOutcome.TRANSIENT_FAILURE
                }
            } catch (_: Throwable) {
                if (reqHandle.isCancelled || terminalDelivered.get()) PollOutcome.DONE else PollOutcome.TRANSIENT_FAILURE
            } finally {
                if (attachToMainHandle) {
                    reqHandle.detach(pollConn)
                }
                try {
                    pollConn?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }

        fun runForcedGraceCheck(
            taskId: String,
            milestoneTag: String,
            maxAttempts: Int,
            retryDelayMs: Long,
            attachToMainHandle: Boolean
        ): PollOutcome {
            var last = PollOutcome.TRANSIENT_FAILURE
            for (attempt in 0 until maxAttempts) {
                if (reqHandle.isCancelled || terminalDelivered.get()) return PollOutcome.DONE
                last = probeTaskOnce(taskId, attachToMainHandle = attachToMainHandle, milestoneTag = milestoneTag)
                when (last) {
                    PollOutcome.DONE, PollOutcome.ERROR, PollOutcome.RUNNING -> return last
                    PollOutcome.TRANSIENT_FAILURE -> {
                        if (attempt < maxAttempts - 1 && !reqHandle.sleepOrWake(retryDelayMs)) {
                            return PollOutcome.DONE
                        }
                    }
                }
            }
            return last
        }

        fun startMilestoneWatcherIfNeeded(tid: String) {
            if (!continueOnTimeout) return
            // Register immediate screen-on active probe (catches silently half-open SSE right on unlock)
            reqHandle.setOnWakeProbe {
                if (terminalDelivered.get() || reqHandle.isCancelled) return@setOnWakeProbe
                if (!wakeProbeInFlight.compareAndSet(false, true)) return@setOnWakeProbe
                Thread({
                    try {
                        probeTaskOnce(tid, attachToMainHandle = false, milestoneTag = "唤醒")
                    } finally {
                        wakeProbeInFlight.set(false)
                    }
                }, "SnapQuizWakeProbe-$tid").apply { isDaemon = true }.start()
            }

            // Dedicated 150s & 300s forced-check watcher (protects against half-open SSE & Doze stalls)
            Thread({
                val milestones = listOf(
                    Triple(150_000L, "150s", forced150Done),
                    Triple(300_000L, "300s", forced300Done)
                )
                for ((msOffset, tag, flag) in milestones) {
                    while (!reqHandle.isCancelled && !terminalDelivered.get()) {
                        val rem = (startedMs + msOffset) - System.currentTimeMillis()
                        if (rem <= 0L) break
                        if (!reqHandle.sleepOrWake(rem)) return@Thread
                    }
                    if (reqHandle.isCancelled || terminalDelivered.get()) return@Thread
                    if (flag.compareAndSet(false, true)) {
                        runForcedGraceCheck(
                            taskId = tid,
                            milestoneTag = tag,
                            maxAttempts = 3,
                            retryDelayMs = 2500L,
                            attachToMainHandle = false
                        )
                    }
                }
            }, "SnapQuizMilestone-$tid").apply { isDaemon = true }.start()
        }

        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$base/api/solve").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                doInput = true
                useCaches = false
                connectTimeout = 15000
                // Server emits SSE keepalive comments every 15s when continueOnTimeout=true
                readTimeout = if (continueOnTimeout) 50000 else 180000
                setFixedLengthStreamingMode(payload.size)
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                setRequestProperty("Accept", "text/event-stream")
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            reqHandle.attach(conn)
            if (reqHandle.isCancelled) return

            val totalKb = pages.sumOf { it.size } / 1024
            val uploadMsg = when {
                pages.size > 1 && !sessionId.isNullOrBlank() ->
                    "正在上传 ${pages.size} 页滚屏补充截图 (${totalKb} KB)…"
                pages.size > 1 ->
                    "正在上传 ${pages.size} 页滚屏全图 (${totalKb} KB)…"
                pages.size == 1 && !sessionId.isNullOrBlank() ->
                    "正在上传补充截图 (${totalKb} KB)…"
                pages.size == 1 ->
                    "正在上传截图 (${totalKb} KB)…"
                else ->
                    "正在发送文字追问…"
            }
            listener.onStatus("uploading", uploadMsg)
            conn.outputStream.use { os ->
                os.write(payload)
                os.flush()
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = conn.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
                val errMsg = try {
                    JSONObject(errBody).optString("error", errBody)
                } catch (_: Throwable) {
                    errBody
                }.ifBlank { "HTTP $code" }
                deliverError("服务端返回错误 ($code): $errMsg")
                return
            }

            var currentEvent = ""
            BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (!reqHandle.isCancelled && !terminalDelivered.get()) {
                    val line = reader.readLine() ?: break
                    when {
                        line.startsWith("event:") -> {
                            currentEvent = line.substring(6).trim()
                        }
                        line.startsWith("data:") -> {
                            val dataStr = line.substring(5).trim()
                            if (dataStr.isEmpty()) continue
                            val obj = JSONObject(dataStr)
                            when (currentEvent) {
                                "task" -> {
                                    val tid = obj.optString("task_id", "").trim()
                                    if (tid.isNotEmpty()) {
                                        val isFirst = serverTaskIdRef.compareAndSet(null, tid)
                                        val sec = obj.optDouble("soft_timeout_sec", 150.0).toInt().coerceAtLeast(1)
                                        softTimeoutSecRef.set(sec)
                                        listener.onTaskStarted(tid, sec)
                                        if (isFirst) {
                                            startMilestoneWatcherIfNeeded(tid)
                                        }
                                    }
                                }
                                "soft_timeout" -> {
                                    val tid = obj.optString("task_id", "").trim().ifEmpty { serverTaskIdRef.get().orEmpty() }
                                    if (tid.isNotEmpty() && serverTaskIdRef.compareAndSet(null, tid)) {
                                        startMilestoneWatcherIfNeeded(tid)
                                    }
                                    val softSec = softTimeoutSecRef.get()
                                    val elapsed = obj.optDouble("elapsed_seconds", softSec.toDouble()).toInt()
                                    val msg = obj.optString(
                                        "message",
                                        "答题已超过 ${softSec}s，仍在后台继续运行（完成后自动写入历史；未点击重试将自动显示）"
                                    )
                                    deliverSoftTimeout(serverTaskIdRef.get(), elapsed, msg)
                                }
                                "status" -> {
                                    if (!terminalDelivered.get()) {
                                        listener.onStatus(
                                            obj.optString("stage", ""),
                                            obj.optString("message", "分析中…")
                                        )
                                    }
                                }
                                "delta" -> {
                                    val delta = obj.optString("text", "")
                                    if (delta.isNotEmpty() && !terminalDelivered.get()) {
                                        listener.onDelta(delta)
                                    }
                                }
                                "done" -> {
                                    deliverDone(parseSolveResultJson(obj, model, sessionId))
                                    return
                                }
                                "error" -> {
                                    deliverError(obj.optString("error", "未知解题错误"))
                                    return
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            if (reqHandle.isCancelled || terminalDelivered.get()) {
                return
            }
            // If server already spawned a background-managed task, seamlessly recover via polling!
            if (!continueOnTimeout || serverTaskIdRef.get().isNullOrBlank()) {
                deliverError("网络请求异常: ${e.message ?: e.javaClass.simpleName}")
                return
            }
        } finally {
            reqHandle.detach(conn)
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }

        if (reqHandle.isCancelled || terminalDelivered.get()) {
            return
        }

        val tid = serverTaskIdRef.get()
        if (continueOnTimeout && !tid.isNullOrBlank()) {
            pollTaskUntilDone(
                taskId = tid,
                startedMs = startedMs,
                handle = reqHandle,
                terminalDelivered = terminalDelivered,
                forced150Done = forced150Done,
                forced300Done = forced300Done,
                probeOnce = { probeTaskOnce(tid, attachToMainHandle = true) },
                forcedCheck = { tag, attempts, delayMs ->
                    runForcedGraceCheck(tid, tag, attempts, delayMs, attachToMainHandle = true)
                },
                deliverError = ::deliverError
            )
            return
        }

        deliverError("连接提前中断，未收到完整解答")
    }

    private fun parseSolveResultJson(
        obj: JSONObject,
        fallbackModel: String,
        fallbackSessionId: String?
    ): SolveResult {
        val bObj = obj.optJSONObject("bridge")
        val bridgeInfo = bObj?.let {
            BridgeInfo(
                ok = it.optBoolean("ok", false),
                ref = it.optString("ref", ""),
                shortRef = it.optString("short_ref", ""),
                name = it.optString("name", ""),
                contentUrl = it.optString("content_url", ""),
                questionNo = it.optInt("question_no", 0),
                error = it.optString("error", "")
            )
        }
        val acObj = if (obj.isNull("auto_click")) null else obj.optJSONObject("auto_click")
        return SolveResult(
            model = obj.optString("model", fallbackModel),
            question = obj.optString("question", ""),
            answer = obj.optString("answer", ""),
            explanation = obj.optString("explanation", ""),
            rawText = obj.optString("raw_text", ""),
            durationSeconds = obj.optDouble("duration_seconds", 0.0),
            warmHit = obj.optBoolean("warm_hit", false),
            workerTurn = obj.optInt("worker_turn", 1),
            sessionId = obj.optString("session_id", fallbackSessionId.orEmpty()),
            isFollowup = obj.optBoolean("is_followup", !fallbackSessionId.isNullOrBlank()),
            turnIndex = obj.optInt("turn_index", 1),
            toolCallsUsed = obj.optInt("tool_calls_used", 0),
            autoClick = QuizResponseParser.parseAutoClickJson(acObj),
            bridge = bridgeInfo
        )
    }

    private enum class PollOutcome { DONE, ERROR, RUNNING, TRANSIENT_FAILURE }

    private fun pollTaskUntilDone(
        @Suppress("UNUSED_PARAMETER") taskId: String,
        startedMs: Long,
        handle: RequestHandle,
        terminalDelivered: AtomicBoolean,
        forced150Done: AtomicBoolean,
        forced300Done: AtomicBoolean,
        probeOnce: () -> PollOutcome,
        forcedCheck: (String, Int, Long) -> PollOutcome,
        deliverError: (String) -> Unit
    ) {
        var consecutiveTransientErrors = 0
        val hardDeadlineMs = startedMs + 960_000L

        // Main polling loop within the 16-minute window:
        // - Forces immediate multi-attempt grace check upon crossing 150s and 300s (Doze wakeup / backoff reset)
        // - Doze-safe backoff on transient failures, instantly woken on screen-on
        while (!handle.isCancelled && !terminalDelivered.get() && System.currentTimeMillis() < hardDeadlineMs) {
            val elapsedMs = System.currentTimeMillis() - startedMs
            val outcome = when {
                elapsedMs >= 150_000L && forced150Done.compareAndSet(false, true) -> {
                    consecutiveTransientErrors = 0
                    forcedCheck("150s", 3, 2500L)
                }
                elapsedMs >= 300_000L && forced300Done.compareAndSet(false, true) -> {
                    consecutiveTransientErrors = 0
                    forcedCheck("300s", 3, 2500L)
                }
                else -> probeOnce()
            }

            when (outcome) {
                PollOutcome.DONE, PollOutcome.ERROR -> return
                PollOutcome.RUNNING -> {
                    consecutiveTransientErrors = 0
                    if (!handle.sleepOrWake(3500L)) return
                }
                PollOutcome.TRANSIENT_FAILURE -> {
                    consecutiveTransientErrors += 1
                    val backoffMs = when {
                        consecutiveTransientErrors <= 2 -> 3500L
                        consecutiveTransientErrors <= 5 -> 6000L
                        else -> 12000L
                    }
                    if (!handle.sleepOrWake(backoffMs)) return
                }
            }
        }

        if (handle.isCancelled || terminalDelivered.get()) return

        // Post-deadline (16+ min) forced grace check (up to 4 attempts as Wi-Fi/5G reconnects after Doze)
        val lastOutcome = forcedCheck("16m", 4, 2500L)
        if (lastOutcome == PollOutcome.DONE || lastOutcome == PollOutcome.ERROR) {
            return
        }

        if (!handle.isCancelled && !terminalDelivered.get()) {
            if (lastOutcome == PollOutcome.RUNNING) {
                deliverError("后台续跑超过安全时限（16 分钟），已自动结束")
            } else {
                deliverError("休眠唤醒后暂无法连接服务器，请检查网络并在服务端留档或历史中查看结果")
            }
        }
    }

    private fun buildMultipartBody(
        boundary: String,
        fields: Map<String, String>,
        fileField: String,
        mimeType: String,
        files: List<ByteArray>
    ): ByteArray {
        val totalFileBytes = files.sumOf { it.size }
        val out = ByteArrayOutputStream(totalFileBytes + 1024 + files.size * 128)
        val crlf = "\r\n".toByteArray(StandardCharsets.UTF_8)

        for ((k, v) in fields) {
            out.write("--$boundary\r\n".toByteArray(StandardCharsets.UTF_8))
            out.write("Content-Disposition: form-data; name=\"$k\"\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
            out.write(v.toByteArray(StandardCharsets.UTF_8))
            out.write(crlf)
        }

        files.forEachIndexed { index, fileBytes ->
            if (fileBytes.isNotEmpty()) {
                val fileName = if (files.size == 1) "screenshot.jpg" else "page_${index + 1}.jpg"
                out.write("--$boundary\r\n".toByteArray(StandardCharsets.UTF_8))
                out.write(
                    "Content-Disposition: form-data; name=\"$fileField\"; filename=\"$fileName\"\r\n"
                        .toByteArray(StandardCharsets.UTF_8)
                )
                out.write("Content-Type: $mimeType\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
                out.write(fileBytes)
                out.write(crlf)
            }
        }
        out.write("--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8))
        return out.toByteArray()
    }
}
