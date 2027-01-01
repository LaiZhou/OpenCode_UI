package ai.opencode.ide.jetbrains.api

import ai.opencode.ide.jetbrains.api.models.*
import ai.opencode.ide.jetbrains.util.PathUtil
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.intellij.openapi.diagnostic.Logger
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * HTTP client for OpenCode Server API.
 *
 * Supports both OpenCode V1 (flat routes such as `/session`, `/event`) and OpenCode V2
 * (`/api/session`, `/api/event`, wrapped `{ data: ... }` responses). The protocol is detected
 * from the server's actual responses, never from assumptions about the port or CLI version.
 */
open class OpenCodeApiClient(
    private val hostname: String,
    private val port: Int,
    private val username: String? = null,
    private val password: String? = null
) {

    private val logger = Logger.getInstance(OpenCodeApiClient::class.java)
    private val baseUrl = "http://$hostname:$port"

    protected val client = OkHttpClient.Builder()
        .proxy(java.net.Proxy.NO_PROXY)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .apply {
            if (username != null && password != null) {
                addInterceptor { chain ->
                    val request = chain.request().newBuilder()
                        .header("Authorization", Credentials.basic(username, password))
                        .build()
                    chain.proceed(request)
                }
            }
        }
        .build()

    private val gson: Gson = GsonBuilder()
        .registerTypeAdapter(OpenCodeEvent::class.java, OpenCodeEventDeserializer())
        .registerTypeAdapter(FileDiff::class.java, FileDiffDeserializer())
        .create()

    @Volatile
    private var detectedProtocol: ApiProtocol? = null

    /** Protocol already observed for this client, or null before the first successful probe. */
    fun cachedProtocolOrNull(): ApiProtocol? = detectedProtocol

    fun seedProtocol(protocol: ApiProtocol) {
        detectedProtocol = protocol
    }

    /**
     * Probes both protocol families and returns the detected one. A V1 server answers
     * `/global/health` with a JSON health payload while its SPA fallback serves HTML for
     * unknown paths; a V2 server answers `/api/info` with JSON and falls back to HTML for
     * `/global/health`. Content inspection is therefore required.
     */
    fun detectProtocolBlocking(): ApiProtocol? {
        val info = httpGet("$baseUrl/api/info")
        if (info != null && info.code == 200) {
            val parsed = parseJson(info.body)
            if (isV2Info(parsed)) {
                detectedProtocol = ApiProtocol.V2
                return ApiProtocol.V2
            }
        }
        val health = httpGet("$baseUrl/global/health")
        if (health != null && health.code == 200) {
            val parsed = parseJson(health.body)
            if (isV1Health(parsed) || health.body.trim() == "OK") {
                detectedProtocol = ApiProtocol.V1
                return ApiProtocol.V1
            }
        }
        return null
    }

    private fun resolveProtocol(serverPath: String): ApiProtocol {
        // serverPath is kept in the signature so callers do not need protocol-specific code;
        // detection itself is server-wide and cached per client.
        detectedProtocol?.let { return it }
        return detectProtocolBlocking() ?: ApiProtocol.V1
    }

    fun getSessions(directory: String): List<Session> {
        val serverPath = PathUtil.toOpenCodeServerPath(directory)
        return when (resolveProtocol(serverPath)) {
            ApiProtocol.V2 -> getSessionsV2(serverPath)
            ApiProtocol.V1 -> getSessionsV1(serverPath)
        }
    }

    private fun getSessionsV1(serverPath: String): List<Session> {
        val url = "$baseUrl/session?directory=${encode(serverPath)}"
        val type = object : TypeToken<List<Session>>() {}.type
        return get(url, type) ?: emptyList()
    }

    private fun getSessionsV2(serverPath: String): List<Session> {
        val sessions = mutableListOf<Session>()
        var cursor: String? = null
        var pages = 0
        do {
            val url = buildString {
                append(baseUrl).append("/api/session?directory=").append(encode(serverPath))
                append("&limit=100")
                if (cursor != null) append("&cursor=").append(encode(cursor!!))
            }
            val root = getJsonObject(url) ?: break
            root.getAsJsonArray("data")?.forEach { element ->
                if (element.isJsonObject) {
                    parseV2Session(element.asJsonObject, serverPath)?.let { sessions.add(it) }
                }
            }
            val next = root.getAsJsonObject("cursor")?.get("next")
            cursor = if (next != null && next.isJsonPrimitive) next.asString else null
            pages++
        } while (cursor != null && pages < 100)
        return sessions
    }

    fun getSessionStatuses(directory: String): List<SessionStatus> {
        val serverPath = PathUtil.toOpenCodeServerPath(directory)
        return when (resolveProtocol(serverPath)) {
            ApiProtocol.V2 -> getSessionStatusesV2()
            ApiProtocol.V1 -> getSessionStatusesV1(serverPath)
        }
    }

    private fun getSessionStatusesV1(serverPath: String): List<SessionStatus> {
        val url = "$baseUrl/session/status?directory=${encode(serverPath)}"
        val mapType = object : TypeToken<Map<String, SessionStatusType>>() {}.type
        val map = get<Map<String, SessionStatusType>>(url, mapType) ?: return emptyList()
        return map.map { (id, statusType) -> SessionStatus(id, statusType) }
    }

    private fun getSessionStatusesV2(): List<SessionStatus> {
        val root = getJsonObject("$baseUrl/api/session/active") ?: return emptyList()
        val data = root.getAsJsonObject("data") ?: return emptyList()
        val out = mutableListOf<SessionStatus>()
        for ((id, value) in data.entrySet()) {
            val obj = value.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val type = obj.get("type")?.asString
            // V2 lists only running sessions as { type: "running" }; everything else is idle.
            if (type == "running") {
                out.add(SessionStatus(id, SessionStatusType("busy")))
            }
        }
        return out
    }

    fun findBusySession(directory: String): SessionStatus? {
        return getSessionStatuses(directory).find { it.status.isBusy() }
    }

    data class SessionTailState(
        val messageId: String,
        val completed: Boolean,
        val runningTools: Int,
        val errorName: String? = null,
        val finishReason: String? = null,
        val completedAt: Long? = null
    ) {
        val aborted: Boolean get() = errorName?.contains("Abort", ignoreCase = true) == true
    }

    /**
     * State of the newest assistant message of a session: a turn is still running while that
     * message has no completion time or still contains a pending/running tool part.
     */
    open fun getSessionTailState(sessionId: String, directory: String): SessionTailState? {
        val serverPath = PathUtil.toOpenCodeServerPath(directory)
        return when (resolveProtocol(serverPath)) {
            ApiProtocol.V2 -> getSessionTailStateV2(sessionId)
            ApiProtocol.V1 -> getSessionTailStateV1(sessionId, serverPath)
        }
    }

    private fun getSessionTailStateV1(sessionId: String, serverPath: String): SessionTailState? {
        val url = "$baseUrl/session/$sessionId/message?directory=${encode(serverPath)}"
        val body = getString(url) ?: return null
        return try {
            val array = JsonParser.parseString(body).asJsonArray
            for (index in array.size() - 1 downTo 0) {
                val message = array[index].asJsonObject
                val info = message.getAsJsonObject("info") ?: continue
                if (info.get("role")?.asString != "assistant") continue
                val messageId = info.get("id")?.asString ?: continue
                val completedElement = info.getAsJsonObject("time")?.get("completed")
                    ?.takeIf { it.isJsonPrimitive }
                val completed = completedElement != null
                val completedAt = completedElement?.let { runCatching { it.asLong }.getOrNull() }
                val errorName = info.getAsJsonObject("error")?.get("name")?.asString
                var runningTools = 0
                var finishReason: String? = null
                message.getAsJsonArray("parts")?.forEach { part ->
                    val partObject = part.asJsonObject
                    when (partObject.get("type")?.asString) {
                        "tool" -> {
                            val status = partObject.getAsJsonObject("state")?.get("status")?.asString
                            if (status == "pending" || status == "running") runningTools++
                        }
                        "step-finish" -> finishReason = partObject.get("reason")?.asString
                    }
                }
                return SessionTailState(messageId, completed, runningTools, errorName, finishReason, completedAt)
            }
            null
        } catch (e: Exception) {
            logger.warn("[OpenCode] Failed to parse message tail: ${e.message}")
            null
        }
    }

    private fun getSessionTailStateV2(sessionId: String): SessionTailState? {
        val url = "$baseUrl/api/session/$sessionId/message?type=assistant&order=desc&limit=5"
        val root = getJsonObject(url) ?: return null
        val data = root.getAsJsonArray("data") ?: return null
        var newest: SessionTailState? = null
        var newestCreated = Long.MIN_VALUE
        for (element in data) {
            val message = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (message.get("type")?.asString != "assistant") continue
            val messageId = message.get("id")?.asString ?: continue
            val created = message.getAsJsonObject("time")?.get("created")?.takeIf { it.isJsonPrimitive }?.asLong
                ?: Long.MIN_VALUE
            if (newest != null && created < newestCreated) continue
            val time = message.getAsJsonObject("time")
            val completedElement = time?.get("completed")?.takeIf { it.isJsonPrimitive }
            val completed = completedElement != null
            val completedAt = completedElement?.let { runCatching { it.asLong }.getOrNull() }
            val error = message.getAsJsonObject("error")
            val errorName = error?.get("type")?.asString ?: error?.get("name")?.asString
            val finishReason = message.get("finish")?.takeIf { it.isJsonPrimitive }?.asString
            var runningTools = 0
            message.getAsJsonArray("content")?.forEach { part ->
                val partObject = part.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                if (partObject.get("type")?.asString != "tool") return@forEach
                val state = partObject.getAsJsonObject("state")
                val status = state?.get("status")?.asString ?: partObject.get("status")?.asString
                if (status == "streaming" || status == "running") runningTools++
            }
            newest = SessionTailState(messageId, completed, runningTools, errorName, finishReason, completedAt)
            newestCreated = created
        }
        return newest
    }

    open fun getSessionDiff(sessionId: String, directory: String, messageId: String? = null): List<FileDiff> {
        val serverPath = PathUtil.toOpenCodeServerPath(directory)
        return when (resolveProtocol(serverPath)) {
            ApiProtocol.V2 -> getSessionDiffV2(sessionId)
            ApiProtocol.V1 -> getSessionDiffV1(sessionId, serverPath, messageId)
        }
    }

    private fun getSessionDiffV1(sessionId: String, serverPath: String, messageId: String?): List<FileDiff> {
        var url = "$baseUrl/session/$sessionId/diff?directory=${encode(serverPath)}"
        if (messageId != null) url += "&messageID=$messageId"
        val type = object : TypeToken<List<FileDiff>>() {}.type
        val diffs = get<List<FileDiff>>(url, type) ?: emptyList()
        logDiffs(sessionId, diffs)
        return diffs
    }

    private fun getSessionDiffV2(sessionId: String): List<FileDiff> {
        // V2 `from` must be a user message ID. The plugin tracks assistant message IDs, so omit
        // `from` and let the server default to the turn of the newest user message. Passing an
        // assistant ID would be rejected with HTTP 400. Omitting `context` requests full-file
        // patches, which are reconstructed into before/after contents below.
        val root = getJsonObject("$baseUrl/api/session/$sessionId/diff") ?: return emptyList()
        val data = root.getAsJsonArray("data") ?: return emptyList()
        val diffs = mutableListOf<FileDiff>()
        for (element in data) {
            val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val file = obj.get("file")?.asString ?: continue
            val status = obj.get("status")?.asString
            val patch = obj.get("patch")?.asString ?: ""
            val additions = obj.get("additions")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            val deletions = obj.get("deletions")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            val reconstructed = UnifiedPatchParser.reconstruct(patch)
            var before: String
            var after: String
            if (reconstructed != null) {
                before = if (status == "added") "" else reconstructed.before
                after = if (status == "deleted") "" else reconstructed.after
            } else if (additions == 0 && deletions == 0 && (patch.isBlank() || status == "added" || status == "deleted")) {
                // Empty new/deleted files have no hunk to reconstruct.
                before = ""
                after = ""
            } else {
                logger.warn("[API] V2 diff reconstruction failed for $file (status=$status, patchChars=${patch.length})")
                continue
            }
            diffs.add(FileDiff(file, before, after, additions, deletions))
        }
        logDiffs(sessionId, diffs)
        return diffs
    }

    private fun logDiffs(sessionId: String, diffs: List<FileDiff>) {
        if (diffs.isNotEmpty()) {
            logger.info("[API] Received ${diffs.size} diffs for session $sessionId")
            diffs.forEach { d ->
                val b = if (d.before.length > 20) d.before.take(20) + "..." else d.before.replace("\n", "\\n")
                val a = if (d.after.length > 20) d.after.take(20) + "..." else d.after.replace("\n", "\\n")
                logger.debug("  Diff: ${d.file} | Before[${d.before.length}]: '$b' | After[${d.after.length}]: '$a'")
            }
        }
    }

    /**
     * Get a specific session by ID.
     */
    open fun getSession(sessionId: String, directory: String): Session? {
        val serverPath = PathUtil.toOpenCodeServerPath(directory)
        return when (resolveProtocol(serverPath)) {
            ApiProtocol.V2 -> {
                val root = getJsonObject("$baseUrl/api/session/$sessionId") ?: return null
                root.getAsJsonObject("data")?.let { parseV2Session(it, serverPath) }
            }
            ApiProtocol.V1 -> {
                val url = "$baseUrl/session/$sessionId?directory=${encode(serverPath)}"
                get(url, Session::class.java)
            }
        }
    }

    private fun parseV2Session(obj: JsonObject, fallbackDirectory: String): Session? {
        val id = obj.get("id")?.asString ?: return null
        val projectID = obj.get("projectID")?.asString ?: ""
        val directory = obj.getAsJsonObject("location")?.get("directory")?.asString ?: fallbackDirectory
        val title = obj.get("title")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
        val parentID = obj.get("parentID")?.takeIf { it.isJsonPrimitive }?.asString
        val updated = obj.getAsJsonObject("time")?.get("updated")?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0
        return Session(
            id = id,
            projectID = projectID,
            directory = directory,
            title = title,
            parentID = parentID,
            summary = null,
            time = SessionTime(updated)
        )
    }

    fun checkHealth(directory: String): Boolean {
        return detectProtocolBlocking() != null
    }

    fun createEventListener(
        directory: String,
        onEvent: (OpenCodeEvent) -> Unit,
        onError: (Throwable) -> Unit,
        onConnected: () -> Unit = {},
        onDisconnected: () -> Unit = {}
    ): SseEventListener {
        val serverPath = PathUtil.toOpenCodeServerPath(directory)
        val protocol = resolveProtocol(serverPath)
        return SseEventListener(
            baseUrl, serverPath, onEvent, onError, onConnected, onDisconnected,
            username, password, protocol
        )
    }

    fun tuiAppendPrompt(text: String): Boolean {
        if (detectedProtocol == ApiProtocol.V2) {
            // V2 has no public /tui/append-prompt HTTP endpoint. Local terminal insertion is
            // handled directly by the IDE terminal; Web/remote calls must not pretend success.
            logger.info("[OpenCode] V2 has no TUI append-prompt API; use the IDE terminal insertion path")
            return false
        }
        val url = "$baseUrl/tui/append-prompt"
        val body = TuiAppendPromptRequest(text)
        return post(url, body) != null
    }

    private fun encode(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

    private fun parseJson(body: String): JsonElement? = try {
        JsonParser.parseString(body)
    } catch (_: Exception) {
        null
    }

    private fun isV2Info(json: JsonElement?): Boolean {
        val obj = json?.takeIf { it.isJsonObject }?.asJsonObject ?: return false
        // V1 SPA fallback answers 200 text/html to /api/info; only real JSON with V2
        // server fields is accepted.
        return obj.has("version") && (obj.has("paths") || obj.has("capabilities") || obj.has("urls"))
    }

    private fun isV1Health(json: JsonElement?): Boolean {
        val obj = json?.takeIf { it.isJsonObject }?.asJsonObject ?: return false
        return obj.has("healthy") || obj.has("version")
    }

    private data class HttpResult(val code: Int, val body: String, val contentType: String)

    private fun httpGet(url: String): HttpResult? {
        val request = Request.Builder().url(url).get().build()
        return try {
            client.newCall(request).execute().use { response ->
                HttpResult(response.code, response.body?.string() ?: "", response.header("Content-Type") ?: "")
            }
        } catch (e: Exception) {
            logger.debug("[API] GET error: $url -> ${e.message}")
            null
        }
    }

    private fun getString(url: String): String? {
        val result = httpGet(url) ?: return null
        if (result.code in 200..299) return result.body
        logger.warn("[OpenCode] GET failed: $url (HTTP ${result.code})")
        return null
    }

    private fun getJsonObject(url: String): JsonObject? {
        val result = httpGet(url) ?: return null
        if (result.code !in 200..299) {
            logger.warn("[API] Failed: GET $url (HTTP ${result.code}). Response: ${result.body.take(1024)}")
            return null
        }
        val parsed = parseJson(result.body) ?: run {
            logger.warn("[API] Non-JSON response: GET $url (${result.contentType})")
            return null
        }
        return parsed.takeIf { it.isJsonObject }?.asJsonObject
    }

    private fun <T> get(url: String, clazz: Class<T>): T? {
        val result = httpGet(url) ?: return null
        if (result.code !in 200..299) {
            logger.warn("[API] Failed: GET $url (HTTP ${result.code}). Response: ${result.body.take(1024)}")
            return null
        }
        return try {
            gson.fromJson(result.body, clazz)
        } catch (e: Exception) {
            logger.warn("[API] JSON parse error: GET $url -> ${e.message}")
            null
        }
    }

    private fun <T> get(url: String, type: java.lang.reflect.Type): T? {
        val result = httpGet(url) ?: return null
        if (result.code !in 200..299) {
            logger.warn("[API] Failed: GET $url (HTTP ${result.code}). Response: ${result.body.take(1024)}")
            return null
        }
        return try {
            gson.fromJson(result.body, type)
        } catch (e: Exception) {
            logger.warn("[API] JSON parse error: GET $url -> ${e.message}")
            null
        }
    }

    private fun post(url: String, body: Any): String? {
        val json = gson.toJson(body)
        val requestBody = json.toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url(url).post(requestBody).build()
        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    response.body?.string() ?: ""
                } else {
                    logger.warn("[OpenCode] POST failed: $url (HTTP ${response.code})")
                    null
                }
            }
        } catch (e: Exception) {
            logger.error("[OpenCode] POST error: $url", e)
            null
        }
    }
}
