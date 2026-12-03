package com.jarvis.assistant.mcp

import android.content.Context
import android.util.Log
import org.json.JSONArray

/** Saved MCP servers, kept as a JSON array in the private "jarvis" preferences. */
class McpStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    fun all(): List<McpServer> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return runCatching {
            val a = JSONArray(raw)
            (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { runCatching { McpServer.fromJson(it) }.getOrNull() } }
        }.getOrElse {
            Log.w(TAG, "could not read saved MCP servers", it)
            emptyList()
        }
    }

    fun enabled(): List<McpServer> = all().filter { it.enabled }

    fun get(id: String): McpServer? = all().firstOrNull { it.id == id }

    @Synchronized
    fun save(server: McpServer) {
        val list = all().toMutableList()
        val i = list.indexOfFirst { it.id == server.id }
        if (i >= 0) list[i] = server else list += server
        write(list)
    }

    @Synchronized
    fun delete(id: String) = write(all().filterNot { it.id == id })

    /** Changes whenever the saved list changes, so caches know to refresh. */
    fun version(): Int = (prefs.getString(KEY, null) ?: "").hashCode()

    private fun write(list: List<McpServer>) {
        prefs.edit().putString(KEY, JSONArray(list.map { it.toJson() }).toString()).apply()
    }

    companion object {
        const val KEY = "mcp_servers"
        private const val TAG = "McpStore"
    }
}
