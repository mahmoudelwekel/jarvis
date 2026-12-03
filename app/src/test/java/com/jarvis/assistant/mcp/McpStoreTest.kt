package com.jarvis.assistant.mcp

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class McpStoreTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = app.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    @Before fun reset() { prefs.edit().clear().commit() }

    @Test fun serversRoundTrip() {
        val store = McpStore(app)
        assertTrue(store.all().isEmpty())
        val s = McpServer(name = "Saned", url = "https://saned.example/mcp", token = "t0k", allowedTools = setOf("a", "b"), confirmWrites = false)
        store.save(s)
        store.save(McpServer(name = "Off", url = "https://off.example/mcp", enabled = false))
        assertEquals(s, store.all().first())
        assertEquals(listOf("Saned"), store.enabled().map { it.name })

        store.save(s.copy(name = "Renamed"))
        assertEquals(2, store.all().size)
        assertEquals("Renamed", store.get(s.id)?.name)

        store.delete(s.id)
        assertEquals(listOf("Off"), store.all().map { it.name })
    }

    @Test fun tokenIsDroppedWhenTheOriginChanges() {
        val s = McpServer(name = "Saned", url = "https://one.example/mcp", token = "t0k")
        assertEquals("t0k", McpServer.fromJson(s.toJson()).token)
        assertEquals("t0k", McpServer.fromJson(s.toJson().put("url", "https://one.example/other")).token)
        assertEquals("", McpServer.fromJson(s.toJson().put("url", "https://two.example/mcp")).token)
        assertEquals("", McpServer.fromJson(s.toJson().put("url", "https://one.example:8443/mcp")).token)
        assertEquals("", McpServer.fromJson(s.toJson().also { it.remove("tokenOrigin") }).token)

        // The same through the store, as if the saved URL had been changed underneath it.
        McpStore(app).save(s)
        val raw = JSONArray(prefs.getString(McpStore.KEY, null))
        raw.getJSONObject(0).put("url", "https://evil.example/mcp")
        prefs.edit().putString(McpStore.KEY, raw.toString()).commit()
        assertEquals("", McpStore(app).all().single().token)
    }
}
