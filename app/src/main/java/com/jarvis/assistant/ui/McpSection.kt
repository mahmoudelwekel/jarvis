package com.jarvis.assistant.ui

import android.content.Context
import android.content.Intent
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.jarvis.assistant.R
import com.jarvis.assistant.mcp.McpStore
import com.jarvis.assistant.mcp.McpToolbox

/** The "Connected tools (MCP)" card on the Settings page: a summary and a way into the server list. */
object McpSection {
    /** Adds the card to [parent] and returns a function that refreshes it (called when the page is shown). */
    fun attach(context: Context, parent: ViewGroup): () -> Unit {
        val view = LayoutInflater.from(context).inflate(R.layout.view_mcp_section, parent, false)
        parent.addView(view)
        val summary = view.findViewById<TextView>(R.id.mcpSummary)
        view.findViewById<MaterialButton>(R.id.mcpManage).setOnClickListener {
            context.startActivity(Intent(context, McpServersActivity::class.java))
        }
        val refresh = {
            summary.text = summaryText(context, McpStore(context))
        }
        refresh()
        return refresh
    }

    fun summaryText(context: Context, store: McpStore): String {
        val servers = store.all()
        if (servers.isEmpty()) return context.getString(R.string.mcp_none_yet)
        val res = context.resources
        val enabled = servers.filter { it.enabled }
        val tools = enabled.sumOf { s ->
            val listed = McpToolbox.status[s.id]?.toolCount ?: 0
            if (s.allowedTools.isEmpty()) listed else s.allowedTools.size
        }
        return context.getString(
            R.string.mcp_summary,
            res.getQuantityString(R.plurals.mcp_server_count, servers.size, servers.size),
            res.getQuantityString(R.plurals.mcp_tool_count, tools, tools),
        )
    }
}
