package com.jarvis.assistant.ui

import android.content.DialogInterface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.jarvis.assistant.R
import com.jarvis.assistant.ai.Endpoints
import com.jarvis.assistant.databinding.ActivityMcpServersBinding
import com.jarvis.assistant.mcp.McpClient
import com.jarvis.assistant.mcp.McpServer
import com.jarvis.assistant.mcp.McpStore
import com.jarvis.assistant.mcp.McpTool
import com.jarvis.assistant.mcp.McpToolbox

/** Lists the user's MCP servers and lets them add, edit, test, pick tools for and remove each one. */
class McpServersActivity : AppCompatActivity() {
    private lateinit var ui: ActivityMcpServersBinding
    private val store by lazy { McpStore(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityMcpServersBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ui.root.padForSystemBars()
        ui.toolbar.setNavigationOnClickListener { finish() }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        ui.content.removeAllViews()
        val servers = store.all()
        if (servers.isEmpty()) {
            ui.content.addView(TextView(this).apply {
                setText(R.string.mcp_empty_list)
                setPadding(0, 0, 0, dp(12))
            })
        }
        for (server in servers) {
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(this).apply {
                text = server.name
                setTextColor(getColor(R.color.text))
                textSize = 16f
            })
            texts.addView(TextView(this).apply {
                text = "${server.host}\n${statusLine(server)}"
                setTextColor(getColor(R.color.text_dim))
                textSize = 12f
            })
            texts.setOnClickListener { edit(server) }
            texts.isClickable = true
            texts.isFocusable = true
            texts.contentDescription = getString(R.string.mcp_edit_server) + " " + server.name
            row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(MaterialSwitch(this).apply {
                isChecked = server.enabled
                contentDescription = getString(R.string.mcp_enable_named, server.name)
                setOnCheckedChangeListener { _, on -> store.save(server.copy(enabled = on)) }
            })
            row.setPadding(0, dp(8), 0, dp(8))
            ui.content.addView(row)
        }
        ui.content.addView(MaterialButton(this).apply {
            setText(R.string.mcp_add_server)
            setOnClickListener { edit(null) }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(16)
        })
    }

    private fun statusLine(server: McpServer): String {
        val s = McpToolbox.status[server.id]
        return when {
            s?.error != null -> getString(R.string.mcp_error, s.error)
            server.allowedTools.isNotEmpty() -> resources.getQuantityString(R.plurals.mcp_tool_count, server.allowedTools.size, server.allowedTools.size)
            s != null -> resources.getQuantityString(R.plurals.mcp_tool_count, s.toolCount, s.toolCount)
            else -> getString(R.string.mcp_not_checked)
        }
    }

    /** The add / edit dialog. [existing] is null when adding. */
    private fun edit(existing: McpServer?) {
        var allowed: Set<String> = existing?.allowedTools ?: emptySet()
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val name = field(form, R.string.mcp_name, existing?.name.orEmpty(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        val url = field(form, R.string.mcp_url, existing?.url.orEmpty(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val token = field(form, R.string.mcp_token, existing?.token.orEmpty(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, password = true)
        // A token belongs to the server it was given for: a different origin starts with an empty token.
        var previousUrl = url.text.toString()
        url.doAfterTextChanged {
            val next = it.toString()
            if (!Endpoints.sameOrigin(previousUrl, next)) token.text?.clear()
            previousUrl = next
        }
        val enabled = switch(form, R.string.mcp_enabled, existing?.enabled ?: true)
        val confirm = switch(form, R.string.mcp_confirm_writes, existing?.confirmWrites ?: true)
        val picked = TextView(this).apply {
            setTextColor(getColor(R.color.text_dim))
            textSize = 12f
            setPadding(0, dp(8), 0, 0)
        }
        fun showPicked(total: Int?) {
            picked.text = if (allowed.isEmpty()) getString(R.string.mcp_all_tools)
            else if (total != null) getString(R.string.mcp_some_tools, allowed.size, total)
            else resources.getQuantityString(R.plurals.mcp_tool_count, allowed.size, allowed.size)
        }
        showPicked(null)
        form.addView(picked)

        fun current(): McpServer? {
            val n = name.text.toString().trim()
            val u = url.text.toString().trim()
            if (n.isEmpty()) { name.error = getString(R.string.mcp_need_name); return null }
            if (!Endpoints.secure(u)) { url.error = getString(R.string.mcp_need_https); return null }
            return McpServer(
                id = existing?.id ?: java.util.UUID.randomUUID().toString(),
                name = n, url = u, token = token.text.toString().trim(),
                enabled = enabled.isChecked, allowedTools = allowed, confirmWrites = confirm.isChecked,
            )
        }

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(if (existing == null) R.string.mcp_add_server else R.string.mcp_edit_server)
            .setView(android.widget.ScrollView(this).apply { addView(form) })
            .setPositiveButton(R.string.save, null)
            .setNeutralButton(R.string.mcp_test_pick, null)
        if (existing != null) builder.setNegativeButton(R.string.delete, null)
        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val server = current() ?: return@setOnClickListener
                store.save(server)
                dialog.dismiss()
                render()
            }
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
                val server = current() ?: return@setOnClickListener
                testAndPick(dialog, server) { chosen, total ->
                    allowed = chosen
                    showPicked(total)
                }
            }
            existing?.let { old ->
                dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener {
                    MaterialAlertDialogBuilder(this)
                        .setMessage(getString(R.string.mcp_delete_confirm, old.name))
                        .setPositiveButton(R.string.delete) { _, _ ->
                            store.delete(old.id)
                            McpToolbox.status.remove(old.id)
                            dialog.dismiss()
                            render()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            }
        }
        dialog.show()
    }

    /** Connects on a background thread, lists the tools and lets the user pick which ones Jarvis may use. */
    private fun testAndPick(dialog: AlertDialog, server: McpServer, onPicked: (Set<String>, Int) -> Unit) {
        val button = dialog.getButton(DialogInterface.BUTTON_NEUTRAL)
        button.isEnabled = false
        button.setText(R.string.mcp_testing)
        val version = McpToolbox.appVersion(this)
        Thread({
            val result = runCatching {
                val client = McpClient(server.url, server.token, version)
                try { client.listTools() } finally { runCatching { client.close() } }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                button.isEnabled = true
                button.setText(R.string.mcp_test_pick)
                result.onSuccess { tools ->
                    McpToolbox.status[server.id] = McpToolbox.Status(tools.size, null)
                    pickTools(server, tools, onPicked)
                }.onFailure { e ->
                    val message = e.message ?: e.javaClass.simpleName
                    McpToolbox.status[server.id] = McpToolbox.Status(0, message)
                    MaterialAlertDialogBuilder(this)
                        .setMessage(getString(R.string.mcp_test_failed, message))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }, "jarvis-mcp-test").apply { isDaemon = true }.start()
    }

    private fun pickTools(server: McpServer, tools: List<McpTool>, onPicked: (Set<String>, Int) -> Unit) {
        if (tools.isEmpty()) {
            onPicked(emptySet(), 0)
            return
        }
        val labels = tools.map { t ->
            getString(if (McpToolbox.isReadOnly(t)) R.string.mcp_tool_read else R.string.mcp_tool_write, t.name)
        }.toTypedArray()
        val checked = BooleanArray(tools.size) { server.allowedTools.isEmpty() || tools[it].name in server.allowedTools }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.mcp_pick_tools)
            .setMultiChoiceItems(labels, checked) { _, which, on -> checked[which] = on }
            .setPositiveButton(R.string.save) { _, _ ->
                val chosen = tools.filterIndexed { i, _ -> checked[i] }.map { it.name }.toSet()
                // Everything picked means "all tools", which also covers tools the server adds later.
                onPicked(if (chosen.size == tools.size) emptySet() else chosen, tools.size)
                if (chosen.size > McpToolbox.MAX_TOOLS) {
                    Toast.makeText(this, getString(R.string.mcp_too_many, McpToolbox.MAX_TOOLS), Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun field(parent: LinearLayout, hint: Int, value: String, type: Int, password: Boolean = false): TextInputEditText {
        val layout = TextInputLayout(this).apply {
            this.hint = getString(hint)
            if (password) endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        }
        val edit = TextInputEditText(layout.context).apply {
            inputType = type
            setSingleLine()
            setText(value)
        }
        layout.addView(edit)
        parent.addView(layout, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        return edit
    }

    private fun switch(parent: LinearLayout, label: Int, value: Boolean): MaterialSwitch {
        val s = MaterialSwitch(this).apply {
            setText(label)
            isChecked = value
        }
        parent.addView(s, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        return s
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
}
