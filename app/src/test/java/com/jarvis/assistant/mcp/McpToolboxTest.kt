package com.jarvis.assistant.mcp

import com.jarvis.assistant.agent.AgentHost
import com.jarvis.assistant.agent.ToolCall
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class McpToolboxTest {
    private lateinit var web: MockWebServer

    @Before fun start() { web = MockWebServer().apply { start() }; McpToolbox.status.clear() }
    @After fun stop() { web.shutdown() }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun enqueueHandshake() {
        web.enqueue(json("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{}}}"""))
        web.enqueue(MockResponse().setResponseCode(202))
    }

    private fun server(name: String = "Saned", allowed: Set<String> = emptySet(), confirm: Boolean = true) =
        McpServer(id = name, name = name, url = web.url("/mcp").toString(), allowedTools = allowed, confirmWrites = confirm)

    private fun toolbox(servers: List<McpServer> = emptyList()) =
        McpToolbox({ servers }, { McpClient(it.url, it.token, "test", requireSecure = false) })

    private fun tool(name: String, annotations: JSONObject? = null) =
        McpTool(name, "Does $name", JSONObject().put("type", "object"), annotations)

    private class Host(private val answer: String?) : AgentHost {
        var asked: String? = null
        override fun status(text: String) {}
        override fun ask(question: String): String? { asked = question; return answer }
        override val isCancelled = false
    }

    @Test fun namesAreSanitizedAndFitTheProviderLimit() {
        assertEquals("mcp__saned__isaned_safety_list_incidents", McpToolbox.toolName("Saned", "isaned_safety_list_incidents"))
        assertEquals("mcp__my_devops___get_item", McpToolbox.toolName("My DevOps!", "get.item"))
        val long = McpToolbox.toolName("A very long server name indeed", "a_really_long_tool_name_that_keeps_going_and_going_forever")
        assertTrue(long.length <= 64)
        assertTrue(McpToolbox.isValidName(long))
        val other = McpToolbox.toolName("A very long server name indeed", "a_really_long_tool_name_that_keeps_going_and_going_forever_2")
        assertNotEquals(long, other)
        assertEquals("x_2", McpToolbox.unique("x", setOf("x")))
    }

    @Test fun refsAreInlinedAndDefsDropped() {
        val schema = JSONObject("""
            {"${'$'}schema":"https://json-schema.org/draft/2020-12/schema","type":"object",
             "properties":{"filter":{"${'$'}ref":"#/${'$'}defs/Filter","description":"How to filter"},
                           "tags":{"type":"array","items":{"${'$'}ref":"#/definitions/Tag"}},
                           "loop":{"${'$'}ref":"#/${'$'}defs/Node"}},
             "required":["filter"],
             "${'$'}defs":{"Filter":{"type":"object","properties":{"status":{"${'$'}ref":"#/${'$'}defs/Status"}}},
                       "Status":{"type":"string","enum":["open","closed"]},
                       "Node":{"type":"object","properties":{"child":{"${'$'}ref":"#/${'$'}defs/Node"}}}},
             "definitions":{"Tag":{"type":"string"}}}
        """)
        val out = McpToolbox.normalizeSchema(schema)
        val text = out.toString()
        assertFalse(text.contains("\$ref"))
        assertFalse(text.contains("\$defs"))
        assertFalse(text.contains("definitions"))
        assertFalse(text.contains("\$schema"))
        val filter = out.getJSONObject("properties").getJSONObject("filter")
        assertEquals("object", filter.getString("type"))
        assertEquals("How to filter", filter.getString("description"))
        assertEquals("open", filter.getJSONObject("properties").getJSONObject("status").getJSONArray("enum").getString(0))
        assertEquals("string", out.getJSONObject("properties").getJSONObject("tags").getJSONObject("items").getString("type"))
        assertEquals("filter", out.getJSONArray("required").getString(0))
    }

    @Test fun schemaTopLevelIsAlwaysAnObject() {
        val out = McpToolbox.normalizeSchema(JSONObject("""{"required":[1,2]}"""))
        assertEquals("object", out.getString("type"))
        assertEquals(0, out.getJSONObject("properties").length())
        assertFalse(out.has("required"))
    }

    @Test fun allowlistAndCapLimitTheTools() {
        val box = toolbox()
        box.build(listOf(server(allowed = setOf("get_a")) to listOf(tool("get_a"), tool("get_b"))))
        assertEquals(listOf("mcp__saned__get_a"), box.specs().map { it.name })
        assertTrue(box.specs()[0].description.startsWith("[Saned] "))

        box.build(listOf(server() to (1..60).map { tool("get_$it") }))
        assertEquals(McpToolbox.MAX_TOOLS, box.specs().size)
        assertTrue(box.specs().all { McpToolbox.isValidName(it.name) })
    }

    @Test fun readsAndWritesAreTold() {
        assertTrue(McpToolbox.isReadOnly(tool("isaned_safety_list_incidents")))
        assertTrue(McpToolbox.isReadOnly(tool("getWorkItem")))
        assertTrue(McpToolbox.isReadOnly(tool("wit_my_work_items_search")))
        assertFalse(McpToolbox.isReadOnly(tool("isaned_account_switch_company")))
        assertFalse(McpToolbox.isReadOnly(tool("create_work_item")))
        assertFalse(McpToolbox.isReadOnly(tool("list_and_delete")))
        assertFalse(McpToolbox.isReadOnly(tool("frobnicate")))
        assertTrue(McpToolbox.isReadOnly(tool("delete_cache", JSONObject().put("readOnlyHint", true))))
        assertFalse(McpToolbox.isReadOnly(tool("get_and_purge", JSONObject().put("destructiveHint", true))))
    }

    @Test fun declinedWriteNeverReachesTheServer() {
        val box = toolbox()
        box.build(listOf(server() to listOf(tool("update_item"))))
        val host = Host("no")
        val out = box.call(ToolCall("c1", "mcp__saned__update_item", JSONObject().put("id", 7)), host)
        assertTrue(out.isError)
        assertEquals(McpToolbox.DECLINED, out.text)
        assertTrue(host.asked!!.startsWith("Should I update item on Saned?"))
        assertEquals(0, web.requestCount)
    }

    @Test fun confirmedWriteRunsAndLongOutputIsTruncated() {
        enqueueHandshake()
        val big = "x".repeat(20_000)
        web.enqueue(json("""{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"$big"}]}}"""))
        val box = toolbox()
        box.build(listOf(server() to listOf(tool("update_item"))))
        val out = box.call(ToolCall("c1", "mcp__saned__update_item", JSONObject()), Host("yes"))
        assertFalse(out.isError)
        assertEquals(McpToolbox.MAX_OUTPUT + "…(truncated)".length, out.text.length)
        assertTrue(out.text.endsWith("…(truncated)"))
    }

    @Test fun readsSkipConfirmationAndUnknownNamesFail() {
        enqueueHandshake()
        web.enqueue(json("""{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"4"}]}}"""))
        val box = toolbox()
        box.build(listOf(server() to listOf(tool("count_incidents"))))
        val host = Host(null)
        assertEquals("4", box.call(ToolCall("c1", "mcp__saned__count_incidents", JSONObject()), host).text)
        assertNull(host.asked)
        assertTrue(box.call(ToolCall("c2", "mcp__saned__nope", JSONObject()), host).isError)
    }

    @Test fun failingServerIsSkippedAndItsErrorKept() {
        enqueueHandshake()
        web.enqueue(json("""{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"get_a","inputSchema":{"type":"object"}}]}}"""))
        val good = server("Good")
        val bad = McpServer(id = "Bad", name = "Bad", url = "https://bad.invalid/mcp")
        val box = McpToolbox({ listOf(bad, good) }, { s ->
            if (s.id == "Bad") error("boom") else McpClient(s.url, s.token, "test", requireSecure = false)
        })
        val specs = box.prepare(5000)
        assertEquals(listOf("mcp__good__get_a"), specs.map { it.name })
        assertEquals("boom", McpToolbox.status["Bad"]?.error)
        assertEquals(1, McpToolbox.status["Good"]?.toolCount)
        // A second prepare within the cache window doesn't ask the server again.
        val before = web.requestCount
        box.prepare(5000)
        assertEquals(before, web.requestCount)
    }
}
