package com.jarvis.assistant.mcp

import android.content.Context
import android.util.Log
import com.jarvis.assistant.agent.AgentHost
import com.jarvis.assistant.agent.SensitiveActions
import com.jarvis.assistant.agent.ToolCall
import com.jarvis.assistant.agent.ToolOutput
import com.jarvis.assistant.agent.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The MCP tools Jarvis can offer a model: connects to the enabled servers, lists and caches their tools, turns them
 * into provider-neutral [ToolSpec]s and runs the calls, asking first before a tool that may change data.
 *
 * One instance per service, shared by the chat path and the phone agent. A server that fails is skipped, never the task.
 */
class McpToolbox(
    private val servers: () -> List<McpServer>,
    private val clientFactory: (McpServer) -> McpClient,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(
        servers = { McpStore(context).enabled() },
        clientFactory = { McpClient(it.url, it.token, appVersion(context)) },
    )

    /** What a final tool name points to. */
    data class Binding(val server: McpServer, val tool: McpTool, val isWrite: Boolean)

    private class Cached(val tools: List<McpTool>, val at: Long)

    private val clients = ConcurrentHashMap<String, McpClient>()
    private val cache = ConcurrentHashMap<String, Cached>()
    @Volatile private var bindings: Map<String, Binding> = emptyMap()
    @Volatile private var specList: List<ToolSpec> = emptyList()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "jarvis-mcp").apply { isDaemon = true } }

    /** The tools to offer the model, from the last [prepare]. */
    fun specs(): List<ToolSpec> = specList

    fun binding(name: String): Binding? = bindings[name]

    /** Forgets cached tool lists, e.g. after the settings changed. */
    fun invalidate() = cache.clear()

    /**
     * Connects to the enabled servers and lists their tools, reusing lists younger than [CACHE_MS]. Waits at most
     * [timeoutMs] in total; servers that don't answer in time are left out this time. Runs on a worker thread.
     */
    @Synchronized
    fun prepare(timeoutMs: Long = 8000): List<ToolSpec> {
        val enabled = runCatching { servers() }.getOrElse { emptyList() }
        val keys = enabled.associateWith { cacheKey(it) }
        // Close clients for servers that were removed, disabled or changed.
        (clients.keys - keys.values.toSet()).forEach { k -> clients.remove(k)?.let { c -> pool.execute { runCatching { c.close() } } } }
        cache.keys.retainAll(keys.values.toSet())

        val t = now()
        val jobs = mutableMapOf<McpServer, Future<List<McpTool>>>()
        for (server in enabled) {
            val key = keys.getValue(server)
            val hit = cache[key]
            if (hit != null && t - hit.at < CACHE_MS) continue
            val client = try {
                clients.getOrPut(key) { clientFactory(server) }
            } catch (e: Exception) {
                fail(server, e.message ?: "Couldn't set up this server")
                continue
            }
            jobs[server] = pool.submit<List<McpTool>> { client.listTools() }
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        for ((server, job) in jobs) {
            val key = keys.getValue(server)
            try {
                val tools = job.get(maxOf(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
                cache[key] = Cached(tools, now())
                status[server.id] = Status(tools.size, null)
            } catch (e: TimeoutException) {
                clients[key]?.cancel()
                job.cancel(true)
                fail(server, "Didn't answer in time")
            } catch (e: ExecutionException) {
                fail(server, e.cause?.message ?: "Couldn't connect")
            } catch (e: Exception) {
                fail(server, e.message ?: "Couldn't connect")
            }
        }
        build(enabled.mapNotNull { s -> cache[keys.getValue(s)]?.let { s to it.tools } })
        return specList
    }

    private fun fail(server: McpServer, message: String) {
        Log.w(TAG, "MCP server ${server.name} skipped: $message")
        status[server.id] = Status(status[server.id]?.toolCount ?: 0, message)
    }

    /** Turns tool lists into specs: allowlist, naming, the overall cap, schema clean-up. */
    internal fun build(lists: List<Pair<McpServer, List<McpTool>>>) {
        val names = mutableMapOf<String, Binding>()
        val specs = mutableListOf<ToolSpec>()
        var dropped = 0
        for ((server, tools) in lists) {
            val picked = if (server.allowedTools.isEmpty()) tools else tools.filter { it.name in server.allowedTools }
            for (tool in picked) {
                if (specs.size >= MAX_TOOLS) { dropped++; continue }
                val name = unique(toolName(server.name, tool.name), names.keys)
                val description = "[${server.name}] ${tool.description}".trim().take(MAX_DESCRIPTION)
                names[name] = Binding(server, tool, isWrite = !isReadOnly(tool))
                specs += ToolSpec(name, description, normalizeSchema(tool.inputSchema))
            }
        }
        if (dropped > 0) Log.w(TAG, "Only the first $MAX_TOOLS MCP tools are offered; $dropped left out. Pick fewer tools in Settings.")
        bindings = names
        specList = specs
    }

    /**
     * Runs a model's call to an MCP tool. A tool that may change data is confirmed by voice first when the server asks
     * for that. Results are untrusted data and are only ever handed back to the model.
     */
    fun call(call: ToolCall, host: AgentHost?): ToolOutput {
        val b = bindings[call.name] ?: return ToolOutput(call.id, "Unknown tool ${call.name}.", isError = true)
        if (b.isWrite && b.server.confirmWrites) {
            val question = "Should I ${readable(b.tool.name)} on ${b.server.name}?" + argsSummary(call.arguments).let { if (it.isEmpty()) "" else " $it" }
            val answer = host?.ask(question)
            if (!SensitiveActions.isYes(answer)) return ToolOutput(call.id, DECLINED, isError = true)
        }
        val client = clients[cacheKey(b.server)] ?: try {
            clientFactory(b.server).also { clients[cacheKey(b.server)] = it }
        } catch (e: Exception) {
            return ToolOutput(call.id, e.message ?: "Couldn't reach ${b.server.name}.", isError = true)
        }
        return try {
            val result = client.callTool(b.tool.name, call.arguments)
            ToolOutput(call.id, truncate(result.text.ifBlank { if (result.isError) "The tool failed." else "Done (no output)." }), result.isError)
        } catch (e: Exception) {
            ToolOutput(call.id, "${b.server.name} failed: ${e.message ?: e.javaClass.simpleName}", isError = true)
        }
    }

    /** Stops whatever MCP request is running now. */
    fun cancel() = clients.values.forEach { it.cancel() }

    fun close() {
        val all = clients.values.toList()
        clients.clear()
        cache.clear()
        pool.execute { all.forEach { runCatching { it.close() } } }
        pool.shutdown()
    }

    private fun cacheKey(s: McpServer) = "${s.id}|${s.url}|${sha(s.token).take(16)}"

    data class Status(val toolCount: Int, val error: String?)

    companion object {
        private const val TAG = "McpToolbox"
        const val CACHE_MS = 10 * 60 * 1000L
        const val MAX_TOOLS = 40
        const val MAX_NAME = 64
        const val MAX_DESCRIPTION = 1000
        const val MAX_OUTPUT = 12_000
        const val PREFIX = "mcp__"
        const val DECLINED = "The user declined; nothing was changed."

        /** The last thing each server did, by server id, for the settings screen. Shared within the app process. */
        val status = ConcurrentHashMap<String, Status>()

        private val READ_WORDS = setOf("get", "list", "search", "read", "query", "count", "find", "show", "describe", "fetch", "view", "lookup")
        private val WRITE_WORDS = setOf(
            "create", "update", "delete", "remove", "add", "set", "run", "send", "post", "put", "patch", "write", "link", "unlink",
            "vote", "reply", "assign", "switch", "upload", "approve", "cancel", "merge", "push", "trigger", "start", "stop",
        )
        private val VALID = Regex("^[a-zA-Z0-9_-]{1,64}$")

        fun appVersion(context: Context): String = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "0.1.0"

        fun slug(serverName: String): String =
            serverName.lowercase().replace(Regex("[^a-z0-9]"), "_").ifBlank { "server" }

        /** `mcp__<server>__<tool>`, limited to the characters and length every provider accepts. */
        fun toolName(serverName: String, tool: String): String {
            val raw = "$PREFIX${slug(serverName)}__$tool".replace(Regex("[^a-zA-Z0-9_-]"), "_")
            if (raw.length <= MAX_NAME) return raw
            val hash = sha(raw).take(8)
            return raw.take(MAX_NAME - hash.length - 1) + "_" + hash
        }

        internal fun unique(name: String, taken: Set<String>): String {
            if (name !in taken) return name
            var n = 2
            while (true) {
                val suffix = "_$n"
                val candidate = name.take(MAX_NAME - suffix.length) + suffix
                if (candidate !in taken) return candidate
                n++
            }
        }

        fun isValidName(name: String) = VALID.matches(name)

        /** Words in a tool name: split on `_`, `-`, `.`, spaces and camelCase. */
        fun words(name: String): List<String> = name
            .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
            .split(Regex("[_\\-.\\s]+"))
            .filter { it.isNotBlank() }
            .map { it.lowercase() }

        /** True when the tool only reads. Anything not clearly a read counts as a change. */
        fun isReadOnly(tool: McpTool): Boolean {
            val a = tool.annotations
            if (a != null && a.optBoolean("readOnlyHint", false)) return true
            if (a != null && a.optBoolean("destructiveHint", false)) return false
            val w = words(tool.name)
            return w.any { it in READ_WORDS } && w.none { it in WRITE_WORDS }
        }

        fun readable(toolName: String) = words(toolName).joinToString(" ")

        private fun argsSummary(args: JSONObject): String {
            val parts = mutableListOf<String>()
            for (k in args.keys()) {
                if (parts.size == 3) break
                val v = args.opt(k)?.toString().orEmpty().replace(Regex("\\s+"), " ")
                parts += "${readable(k)}: ${if (v.length > 40) v.take(40) + "…" else v}"
            }
            return parts.joinToString(", ").take(160)
        }

        fun truncate(text: String) = if (text.length <= MAX_OUTPUT) text else text.take(MAX_OUTPUT) + "…(truncated)"

        // ---- JSON schema clean-up ----

        /**
         * Inlines local `$ref`s (`#/$defs/...`, `#/definitions/...`) up to 8 levels deep and drops `$defs`, `definitions`
         * and `$schema`, so providers that keep only `properties` and `required` still get the whole shape. The top level
         * is always an object with `properties`; `required` is kept only if it is a list of strings.
         */
        fun normalizeSchema(schema: JSONObject?): JSONObject {
            val root = schema ?: JSONObject()
            val out = (resolve(root, root, 0) as? JSONObject) ?: JSONObject()
            out.put("type", "object")
            if (out.optJSONObject("properties") == null) out.put("properties", JSONObject())
            val req = out.optJSONArray("required")
            if (req != null) {
                val ok = (0 until req.length()).all { req.opt(it) is String }
                if (!ok) out.remove("required")
            } else out.remove("required")
            return out
        }

        private fun resolve(node: Any?, root: JSONObject, depth: Int): Any? = when (node) {
            is JSONObject -> {
                val ref = node.opt("\$ref") as? String
                if (ref != null) {
                    val target = if (depth < 8) lookup(root, ref) else null
                    val base = if (target != null) (resolve(target, root, depth + 1) as? JSONObject ?: JSONObject()) else JSONObject()
                    // Keywords next to $ref (like a description) refine the referenced schema.
                    for (k in node.keys()) {
                        if (k == "\$ref" || k in DROPPED) continue
                        base.put(k, resolve(node.opt(k), root, depth))
                    }
                    base
                } else {
                    val copy = JSONObject()
                    for (k in node.keys()) {
                        if (k in DROPPED) continue
                        copy.put(k, resolve(node.opt(k), root, depth))
                    }
                    copy
                }
            }
            is JSONArray -> JSONArray().also { a -> for (i in 0 until node.length()) a.put(resolve(node.opt(i), root, depth)) }
            else -> node
        }

        private val DROPPED = setOf("\$defs", "definitions", "\$schema")

        private fun lookup(root: JSONObject, ref: String): JSONObject? {
            if (!ref.startsWith("#/\$defs/") && !ref.startsWith("#/definitions/")) return null
            var cur: Any? = root
            for (part in ref.removePrefix("#/").split('/')) {
                val key = part.replace("~1", "/").replace("~0", "~")
                cur = (cur as? JSONObject)?.opt(key) ?: return null
            }
            return cur as? JSONObject
        }

        private fun sha(s: String): String =
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
