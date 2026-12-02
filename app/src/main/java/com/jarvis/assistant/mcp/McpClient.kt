package com.jarvis.assistant.mcp

import com.jarvis.assistant.ai.Endpoints
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A tool as the server describes it. */
data class McpTool(
    val name: String,
    val description: String,
    val inputSchema: JSONObject,
    val annotations: JSONObject? = null,
)

/** The text of a tool call's result, ready to hand to the model. */
data class McpResult(val text: String, val isError: Boolean = false)

/** A failure talking to the server, with a message fit to show the user. */
class McpException(message: String, val httpStatus: Int = 0) : IOException(message)

/**
 * A small, blocking MCP client for the Streamable HTTP transport (spec 2025-06-18, also accepting 2025-03-26).
 * One instance per server. Safe to share between threads: requests run one at a time.
 *
 * Only tools are supported. Legacy HTTP+SSE, stdio, OAuth, prompts, resources, sampling and elicitation are not.
 */
class McpClient(
    val url: String,
    private val token: String = "",
    private val clientVersion: String = "0.1.0",
    private val http: OkHttpClient = DEFAULT_HTTP,
    requireSecure: Boolean = true,
) {
    init {
        require(!requireSecure || Endpoints.secure(url)) { "MCP servers need an https:// address" }
    }

    private val lock = Any()
    private var nextId = 1L
    private var sessionId: String? = null
    private var protocolVersion: String? = null
    private var initialized = false
    @Volatile private var inFlight: Call? = null

    /** The protocol version the server agreed to, once connected. */
    val negotiatedVersion: String? get() = protocolVersion

    /** Connects if needed. Throws [McpException] with a readable message on failure. */
    fun connect() = synchronized(lock) { ensureInitialized() }

    fun listTools(): List<McpTool> = synchronized(lock) {
        val tools = mutableListOf<McpTool>()
        var cursor: String? = null
        for (page in 0 until MAX_PAGES) {
            val params = JSONObject().apply { if (cursor != null) put("cursor", cursor) }
            val response = request("tools/list", params)
            response.optJSONObject("error")?.let { throw McpException(errorMessage(it)) }
            val result = response.optJSONObject("result") ?: JSONObject()
            val list = result.optJSONArray("tools") ?: JSONArray()
            for (i in 0 until list.length()) {
                val t = list.optJSONObject(i) ?: continue
                val name = t.optString("name")
                if (name.isBlank()) continue
                tools += McpTool(
                    name = name,
                    description = t.optString("description").ifBlank { t.optString("title") },
                    inputSchema = t.optJSONObject("inputSchema") ?: JSONObject().put("type", "object"),
                    annotations = t.optJSONObject("annotations"),
                )
            }
            cursor = result.optString("nextCursor").takeIf { result.has("nextCursor") && !result.isNull("nextCursor") && it.isNotBlank() }
            if (cursor == null) break
        }
        tools
    }

    fun callTool(name: String, args: JSONObject): McpResult = synchronized(lock) {
        val response = request("tools/call", JSONObject().put("name", name).put("arguments", args))
        response.optJSONObject("error")?.let { return McpResult(errorMessage(it), isError = true) }
        val result = response.optJSONObject("result") ?: return McpResult("The tool returned nothing.", isError = true)
        McpResult(resultText(result), isError = result.optBoolean("isError", false))
    }

    /** Stops the request that is running now, if any. Callable from any thread. */
    fun cancel() {
        inFlight?.cancel()
    }

    /** Ends the session on the server (best effort) and forgets it. */
    fun close() {
        cancel()
        synchronized(lock) {
            val id = sessionId
            if (id != null) {
                runCatching {
                    val req = Request.Builder().url(url).delete().mcpHeaders().header(SESSION_HEADER, id).build()
                    http.newCall(req).execute().close()
                }
            }
            sessionId = null
            protocolVersion = null
            initialized = false
        }
    }

    // ---- Protocol ----

    private fun ensureInitialized() {
        if (initialized) return
        val params = JSONObject()
            .put("protocolVersion", LATEST_VERSION)
            .put("capabilities", JSONObject())
            .put("clientInfo", JSONObject().put("name", "jarvis").put("version", clientVersion))
        val response = try {
            send("initialize", params, initializing = true)
        } catch (e: McpException) {
            if (e.httpStatus == 400 || e.httpStatus == 405) throw McpException(LEGACY_ONLY, e.httpStatus)
            throw e
        }
        response.optJSONObject("error")?.let { throw McpException("The server refused to connect: ${errorMessage(it)}") }
        val result = response.optJSONObject("result") ?: throw McpException("The server sent an empty reply to initialize.")
        val version = result.optString("protocolVersion")
        if (version !in SUPPORTED_VERSIONS) throw McpException("The server uses MCP version \"$version\", which Jarvis doesn't support.")
        protocolVersion = version
        initialized = true
        notify("notifications/initialized")
    }

    /** Sends a request, re-initializing once if the server says the session expired. */
    private fun request(method: String, params: JSONObject): JSONObject {
        ensureInitialized()
        return try {
            send(method, params)
        } catch (e: SessionExpired) {
            sessionId = null
            initialized = false
            ensureInitialized()
            send(method, params)
        }
    }

    private fun send(method: String, params: JSONObject, initializing: Boolean = false): JSONObject {
        val id = nextId++
        val body = JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params)
        val call = http.newCall(post(body))
        inFlight = call
        try {
            call.execute().use { response ->
                checkStatus(response, initializing)
                if (initializing) response.header(SESSION_HEADER)?.takeIf { it.isNotBlank() }?.let { sessionId = it }
                val type = response.body?.contentType()
                return if (type?.subtype?.contains("event-stream") == true) readStream(response, id)
                else {
                    val text = readCapped(response)
                    findResponse(parse(text), id) ?: throw McpException("The server's reply didn't answer the request.")
                }
            }
        } catch (e: IOException) {
            if (e is McpException || e is SessionExpired) throw e
            if (call.isCanceled()) throw McpException("Cancelled.")
            throw McpException("Couldn't reach the MCP server: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            if (inFlight === call) inFlight = null
        }
    }

    private fun notify(method: String) {
        val body = JSONObject().put("jsonrpc", "2.0").put("method", method)
        runCatching { http.newCall(post(body)).execute().close() }
    }

    private fun checkStatus(response: Response, initializing: Boolean) {
        val code = response.code
        if (code in 200..299) return
        if (code == 404 && sessionId != null && !initializing) throw SessionExpired()
        if (code == 401 || code == 403) throw McpException("The MCP server rejected the token (HTTP $code).", code)
        if (initializing && (code == 400 || code == 405)) throw McpException(LEGACY_ONLY, code)
        throw McpException("The MCP server answered with HTTP $code.", code)
    }

    /** Reads server-sent events until the JSON-RPC response with [id] arrives. */
    private fun readStream(response: Response, id: Long): JSONObject {
        val source = response.body!!.source()
        val data = StringBuilder()
        var hasData = false
        var total = 0L
        while (true) {
            val line = source.readUtf8Line()
            if (line == null || line.isEmpty()) {
                if (hasData) {
                    val event = data.toString()
                    data.setLength(0)
                    hasData = false
                    val message = runCatching { parse(event) }.getOrNull()
                    if (message != null) findResponse(message, id)?.let { return it }
                }
                if (line == null) throw McpException("The server closed the stream before answering.")
                continue
            }
            total += line.length + 1
            if (total > MAX_BODY_BYTES) throw McpException("The server's reply was too large.")
            if (line.startsWith(":")) continue
            val field = line.substringBefore(':')
            var value = if (':' in line) line.substringAfter(':') else ""
            if (value.startsWith(" ")) value = value.substring(1)
            if (field == "data") {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
            // "event", "id" and "retry" fields don't matter here.
        }
    }

    /** Returns the response for [id] in [message] (an object or a batch). Answers any request the server makes along the way. */
    private fun findResponse(message: Any, id: Long): JSONObject? {
        val items = when (message) {
            is JSONArray -> (0 until message.length()).mapNotNull { message.optJSONObject(it) }
            is JSONObject -> listOf(message)
            else -> emptyList()
        }
        var found: JSONObject? = null
        for (m in items) {
            val hasMethod = m.has("method")
            val hasId = m.has("id") && !m.isNull("id")
            when {
                hasMethod && hasId -> answerServerRequest(m)
                hasMethod -> Unit // a notification (progress, logging, list changed): ignored
                hasId && idMatches(m.opt("id"), id) -> found = found ?: m
            }
        }
        return found
    }

    private fun answerServerRequest(m: JSONObject) {
        val reply = JSONObject().put("jsonrpc", "2.0").put("id", m.opt("id"))
        if (m.optString("method") == "ping") reply.put("result", JSONObject())
        else reply.put("error", JSONObject().put("code", -32601).put("message", "Method not found"))
        runCatching { http.newCall(post(reply)).execute().close() }
    }

    private fun post(body: JSONObject): Request = Request.Builder()
        .url(url)
        .post(body.toString().toRequestBody(JSON))
        .mcpHeaders()
        .header("Content-Type", "application/json")
        .header("Accept", "application/json, text/event-stream")
        .build()

    private fun Request.Builder.mcpHeaders(): Request.Builder = apply {
        if (token.isNotBlank()) header("Authorization", "Bearer $token")
        sessionId?.let { header(SESSION_HEADER, it) }
        protocolVersion?.let { header("MCP-Protocol-Version", it) }
    }

    private class SessionExpired : IOException("session expired")

    companion object {
        const val LATEST_VERSION = "2025-06-18"
        val SUPPORTED_VERSIONS = setOf("2025-06-18", "2025-03-26")
        const val SESSION_HEADER = "Mcp-Session-Id"
        const val LEGACY_ONLY = "This server doesn't support Streamable HTTP (older SSE-only servers aren't supported)."
        const val MAX_BODY_BYTES = 2L * 1024 * 1024
        private const val MAX_PAGES = 20
        private val JSON = "application/json".toMediaType()

        private val DEFAULT_HTTP: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }

        private fun idMatches(value: Any?, id: Long): Boolean = when (value) {
            is Number -> value.toLong() == id
            is String -> value == id.toString()
            else -> false
        }

        private fun parse(text: String): Any {
            val t = text.trim()
            return try {
                if (t.startsWith("[")) JSONArray(t) else JSONObject(t)
            } catch (e: org.json.JSONException) {
                throw McpException("The MCP server sent a reply Jarvis couldn't read.")
            }
        }

        private fun readCapped(response: Response): String {
            val source = response.body?.source() ?: return ""
            val buffer = Buffer()
            while (source.read(buffer, 8192) != -1L) {
                if (buffer.size > MAX_BODY_BYTES) throw McpException("The server's reply was too large.")
            }
            return buffer.readUtf8()
        }

        private fun errorMessage(error: JSONObject): String =
            error.optString("message").ifBlank { "Error ${error.optInt("code")}" }

        /** Turns a tools/call result into plain text. */
        fun resultText(result: JSONObject): String {
            val content = result.optJSONArray("content")
            val parts = mutableListOf<String>()
            if (content != null) {
                for (i in 0 until content.length()) {
                    val c = content.optJSONObject(i) ?: continue
                    when (c.optString("type")) {
                        "text" -> parts += c.optString("text")
                        "image" -> parts += "[image]"
                        "audio" -> parts += "[audio]"
                        "resource" -> c.optJSONObject("resource")?.let { r ->
                            parts += if (r.has("text")) r.optString("text") else r.optString("uri")
                        }
                        "resource_link" -> parts += c.optString("uri")
                    }
                }
            }
            if (parts.isEmpty()) {
                result.optJSONObject("structuredContent")?.let { return it.toString() }
            }
            return parts.joinToString("\n")
        }
    }
}
