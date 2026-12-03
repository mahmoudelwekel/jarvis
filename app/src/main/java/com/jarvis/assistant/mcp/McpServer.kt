package com.jarvis.assistant.mcp

import com.jarvis.assistant.ai.Endpoints
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A remote MCP server (Streamable HTTP) whose tools Jarvis may use. */
data class McpServer(
    val id: String = UUID.randomUUID().toString(),
    /** Short label, e.g. "Saned" or "DevOps". */
    val name: String,
    /** Full MCP endpoint, e.g. https://host/mcp. Must pass [Endpoints.secure]. */
    val url: String,
    /** Optional bearer token. Bound to the URL's origin when stored. */
    val token: String = "",
    val enabled: Boolean = true,
    /** Tools the user picked. Empty means all of the server's tools. */
    val allowedTools: Set<String> = emptySet(),
    /** Ask by voice before running a tool that can change data. */
    val confirmWrites: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("url", url)
        .put("token", token).put("tokenOrigin", Endpoints.credentialOrigin(url) ?: "")
        .put("enabled", enabled)
        .put("allowedTools", JSONArray(allowedTools.sorted()))
        .put("confirmWrites", confirmWrites)

    /** The host part of the URL, for display. */
    val host: String get() = Endpoints.host(url) ?: url

    companion object {
        fun fromJson(o: JSONObject): McpServer {
            val url = o.optString("url")
            val origin = Endpoints.credentialOrigin(url)
            // A token only ever goes back to the origin it was saved for.
            val token = o.optString("token").takeIf { origin != null && o.optString("tokenOrigin") == origin }.orEmpty()
            val allowed = o.optJSONArray("allowedTools")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }.toSet() }
            return McpServer(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                name = o.optString("name"),
                url = url,
                token = token,
                enabled = o.optBoolean("enabled", true),
                allowedTools = allowed ?: emptySet(),
                confirmWrites = o.optBoolean("confirmWrites", true),
            )
        }
    }
}
