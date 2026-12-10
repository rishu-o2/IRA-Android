package com.ira.device

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking

class ProtocolTest {
    @Test fun authHeaderAndExactCapabilitiesAreSent() = runBlocking {
        val server = MockWebServer()
        var body = ""
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                body = text
                webSocket.send("""{"reply":"ok","actions":[],"remembered":[]}""")
            }
        }))
        val response = BrainClient().request(server.url("/v1/device").toString().replaceFirst("http://", "ws://"), "secret-token", "hi", "android-unit", listOf("set_volume", "get_battery"))
        assertEquals("ok", response.reply)
        val recorded = server.takeRequest()
        assertEquals("Bearer secret-token", recorded.getHeader("Authorization"))
        val request = JSONObject(body)
        assertEquals("android-unit", request.getString("device_id"))
        assertEquals("[\"set_volume\",\"get_battery\"]", request.getJSONArray("capabilities").toString())
        server.shutdown()
    }

    @Test fun policyCloseMapsToAuthFailure() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: okhttp3.WebSocket, bytes: ByteString) {}
            override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) { webSocket.close(1008, "policy") }
        }))
        try {
            BrainClient().request(server.url("/").toString().replaceFirst("http://", "ws://"), "bad", "hi", "android-unit", emptyList())
            fail("expected auth exception")
        } catch (e: BrainException) { assertEquals(BrainException.Kind.AUTH, e.kind) }
        server.shutdown()
    }

    @Test fun successAndErrorFramesNeedNoTypeField() {
        val success = Protocol.parse("""{"reply":"done","actions":[],"remembered":[]}""")
        assertEquals("done", success.reply)
        assertNull(success.error)
        val error = Protocol.parse("""{"error":"denied"}""")
        assertEquals("denied", error.error)
    }

    @Test fun foreignDeviceActionsAreIgnored() {
        val response = Protocol.parse("""{"reply":"ok","actions":[{"device":"android-other","capability":"set_volume","args":{"level":30}},{"device":"android-this","capability":"set_volume","args":{"level":30}}]}""")
        assertEquals(1, Protocol.actionsForDevice(response.actions, "android-this").size)
        assertEquals("android-this", Protocol.actionsForDevice(response.actions, "android-this").single().device)
    }

    @Test fun invalidArgsUnknownCapabilitiesAndConfirmationFailClosed() {
        assertThrows(IllegalArgumentException::class.java) { CapabilityPolicy.validate("set_volume", JSONObject("""{"level":101}""")) }
        assertThrows(IllegalArgumentException::class.java) { CapabilityPolicy.validate("flashlight", JSONObject("""{"on":"yes"}""")) }
        assertThrows(IllegalStateException::class.java) { CapabilityPolicy.validate("invented", JSONObject()) }
        assertFalse(CapabilityPolicy.requiresConfirmation(DeviceAction("android-this", "open_app", JSONObject(), false)))
        assertTrue(CapabilityPolicy.requiresConfirmation(DeviceAction("android-this", "delete_file", JSONObject(), false)))
        assertTrue(CapabilityPolicy.requiresConfirmation(DeviceAction("android-this", "open_app", JSONObject(), true)))
    }
}
