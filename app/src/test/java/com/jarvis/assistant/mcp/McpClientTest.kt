package com.jarvis.assistant.mcp

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
class McpClientTest {
    private lateinit var server: MockWebServer

    @Before fun start() { server = MockWebServer().apply { start() } }
    @After fun stop() { server.shutdown() }

    private fun client(token: String = "") = McpClient(server.url("/mcp").toString(), token, "test", requireSecure = false)

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun sse(body: String) = MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
    private fun accepted() = MockResponse().setResponseCode(202)
    private fun init(session: String? = "s1", version: String = "2025-06-18") = json(
        """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"$version","capabilities":{"tools":{}},"serverInfo":{"name":"t","version":"1"}}}"""
    ).apply { if (session != null) setHeader("Mcp-Session-Id", session) }

    private fun RecordedRequest.json() = JSONObject(body.readUtf8())

    @Test fun handshakeThenSessionAndVersionOnLaterRequests() {
        server.enqueue(init())
        server.enqueue(accepted())
        server.enqueue(json("""{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"list_items","description":"Lists","inputSchema":{"type":"object"}}]}}"""))

        val tools = client().listTools()
        assertEquals(listOf("list_items"), tools.map { it.name })

        val first = server.takeRequest()
        val initBody = first.json()
        assertEquals("POST", first.method)
        assertEquals("initialize", initBody.getString("method"))
        assertEquals("2025-06-18", initBody.getJSONObject("params").getString("protocolVersion"))
        assertEquals("jarvis", initBody.getJSONObject("params").getJSONObject("clientInfo").getString("name"))
        assertTrue(first.getHeader("Accept")!!.contains("text/event-stream"))
        assertTrue(first.getHeader("Accept")!!.contains("application/json"))
        assertTrue(first.getHeader("Content-Type")!!.startsWith("application/json"))
        assertNull(first.getHeader("Mcp-Session-Id"))

        val notified = server.takeRequest()
        val note = notified.json()
        assertEquals("notifications/initialized", note.getString("method"))
        assertFalse(note.has("id"))
        assertEquals("s1", notified.getHeader("Mcp-Session-Id"))

        val list = server.takeRequest()
        assertEquals("tools/list", list.json().getString("method"))
        assertEquals("s1", list.getHeader("Mcp-Session-Id"))
        assertEquals("2025-06-18", list.getHeader("MCP-Protocol-Version"))
    }

    @Test fun olderProtocolVersionIsAccepted() {
        server.enqueue(init(session = null, version = "2025-03-26"))
        server.enqueue(accepted())
        server.enqueue(json("""{"jsonrpc":"2.0","id":2,"result":{"tools":[]}}"""))
        val c = client()
        assertTrue(c.listTools().isEmpty())
        assertEquals("2025-03-26", c.negotiatedVersion)
        server.takeRequest(); server.takeRequest()
        val list = server.takeRequest()
        assertNull(list.getHeader("Mcp-Session-Id"))
        assertEquals("2025-03-26", list.getHeader("MCP-Protocol-Version"))
    }

    @Test fun eventStreamSkipsNotificationsAndJoinsMultiLineData() {
        server.enqueue(init())
        server.enqueue(accepted())
        server.enqueue(sse(
            ": keep-alive\n\n" +
                "event: message\nid: 7\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progress\":1}}\n\n" +
                "data: {\"jsonrpc\":\"2.0\",\"id\":99,\"result\":{}}\n\n" +
                "data: {\"jsonrpc\":\"2.0\",\n" +
                "data:  \"id\":2,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"3 open incidents\"}]}}\n\n"
        ))

        val result = client().callTool("count_incidents", JSONObject().put("status", "open"))
        assertEquals("3 open incidents", result.text)
        assertFalse(result.isError)
        server.takeRequest(); server.takeRequest()
        val call = server.takeRequest().json()
        assertEquals("tools/call", call.getString("method"))
        assertEquals("count_incidents", call.getJSONObject("params").getString("name"))
        assertEquals("open", call.getJSONObject("params").getJSONObject("arguments").getString("status"))
    }

    @Test fun serverPingOnTheStreamIsAnswered() {
        server.enqueue(init())
        server.enqueue(accepted())
        server.enqueue(sse(
            "data: {\"jsonrpc\":\"2.0\",\"id\":\"p1\",\"method\":\"ping\"}\n\n" +
                "data: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}}\n\n"
        ))
        server.enqueue(accepted())

        assertEquals("ok", client().callTool("get_x", JSONObject()).text)
        server.takeRequest(); server.takeRequest(); server.takeRequest()
        val pong = server.takeRequest().json()
        assertEquals("p1", pong.getString("id"))
        assertTrue(pong.has("result"))
        assertFalse(pong.has("method"))
    }

    @Test fun toolsListFollowsCursor() {
        server.enqueue(init())
        server.enqueue(accepted())
        server.enqueue(json("""{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"a","inputSchema":{}}],"nextCursor":"page2"}}"""))
        server.enqueue(json("""{"jsonrpc":"2.0","id":3,"result":{"tools":[{"name":"b","inputSchema":{}}]}}"""))

        assertEquals(listOf("a", "b"), client().listTools().map { it.name })
        server.takeRequest(); server.takeRequest()
        assertFalse(server.takeRequest().json().getJSONObject("params").has("cursor"))
        assertEquals("page2", server.takeRequest().json().getJSONObject("params").getString("cursor"))
    }

    @Test fun callResultJoinsContentAndKeepsIsError() {
        server.enqueue(init())
        server.enqueue(accepted())
        server.enqueue(json("""{"jsonrpc":"2.0","id":2,"result":{"isError":true,"content":[{"type":"text","text":"first"},{"type":"image","data":"x","mimeType":"image/png"},{"type":"resource","resource":{"uri":"file:///r","text":"inside"}},{"type":"text","text":"last"}]}}"""))
        server.enqueue(json("""{"jsonrpc":"2.0","id":3,"error":{"code":-32602,"message":"Unknown tool"}}"""))
        server.enqueue(json("""{"jsonrpc":"2.0","id":4,"result":{"content":[],"structuredContent":{"count":5}}}"""))

        val c = client()
        val bad = c.callTool("x", JSONObject())
        assertEquals("first\n[image]\ninside\nlast", bad.text)
        assertTrue(bad.isError)
        val rpcError = c.callTool("y", JSONObject())
        assertTrue(rpcError.isError)
        assertEquals("Unknown tool", rpcError.text)
        val structured = c.callTool("z", JSONObject())
        assertFalse(structured.isError)
        assertEquals("""{"count":5}""", structured.text)
    }

    @Test fun expiredSessionReinitializesOnceAndRetries() {
        server.enqueue(init("s1"))
        server.enqueue(accepted())
        server.enqueue(json("""{"jsonrpc":"2.0","id":2,"result":{"tools":[]}}"""))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(init("s2").setBody("""{"jsonrpc":"2.0","id":4,"result":{"protocolVersion":"2025-06-18","capabilities":{}}}"""))
        server.enqueue(accepted())
        server.enqueue(json("""{"jsonrpc":"2.0","id":5,"result":{"tools":[{"name":"after","inputSchema":{}}]}}"""))

        val c = client()
        assertTrue(c.listTools().isEmpty())
        assertEquals(listOf("after"), c.listTools().map { it.name })
        repeat(3) { server.takeRequest() }
        assertEquals("s1", server.takeRequest().getHeader("Mcp-Session-Id"))
        val reinit = server.takeRequest()
        assertEquals("initialize", reinit.json().getString("method"))
        assertNull(reinit.getHeader("Mcp-Session-Id"))
        server.takeRequest()
        assertEquals("s2", server.takeRequest().getHeader("Mcp-Session-Id"))
    }

    @Test fun rejectedTokenGivesAClearMessage() {
        server.enqueue(MockResponse().setResponseCode(401))
        val e = assertThrows(McpException::class.java) { client("wrong").listTools() }
        assertTrue(e.message!!.contains("rejected the token"))
    }

    @Test fun sseOnlyServerIsReported() {
        server.enqueue(MockResponse().setResponseCode(405))
        val e = assertThrows(McpException::class.java) { client().connect() }
        assertEquals(McpClient.LEGACY_ONLY, e.message)
    }

    @Test fun authorizationOnlyWhenATokenIsSet() {
        server.enqueue(init())
        server.enqueue(accepted())
        client("secret-token").connect()
        assertEquals("Bearer secret-token", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer secret-token", server.takeRequest().getHeader("Authorization"))

        server.enqueue(init())
        server.enqueue(accepted())
        client().connect()
        assertNull(server.takeRequest().getHeader("Authorization"))
        assertNull(server.takeRequest().getHeader("Authorization"))
    }

    @Test fun plainHttpIsRefusedOutsideTests() {
        assertThrows(IllegalArgumentException::class.java) { McpClient("http://example.com/mcp") }
        McpClient("https://example.com/mcp") // accepted
    }
}
