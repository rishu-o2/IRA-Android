package com.ira.device

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class BrainLinkTest {
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun tearDown() { scope.cancel(); server.shutdown() }

    private val specs = listOf(
        CapabilitySpec("set_volume", mapOf("level" to ArgSpec("int", 0, 100))),
        CapabilitySpec("flashlight", mapOf("on" to ArgSpec("bool"))),
    )

    private fun url() = server.url("/v1/device").toString().replaceFirst("http://", "ws://")

    /** A scripted IRA-OS: records every frame the phone sends and answers with [respond]. */
    private fun brain(received: LinkedBlockingQueue<JSONObject>, respond: (WebSocket, JSONObject) -> Unit) =
        MockResponse().withWebSocketUpgrade(object : ClosingListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = JSONObject(text)
                received.put(frame)
                if (frame.optString("type") == "hello")
                    webSocket.send("""{"type":"welcome","device_id":"phone","devices":[{"id":"laptop"},{"id":"phone"}]}""")
                else respond(webSocket, frame)
            }
        })

    private fun link(onAction: suspend (RemoteAction) -> Pair<Boolean, String> = { true to "ok" }) =
        BrainLink(scope, onAction, maxBackoffMs = 200, authBackoffMs = 200)

    private fun config() = BrainLink.Config(url(), "secret-token", "android-1234", "Rishu's phone") { specs }

    @Test fun helloCarriesSchemasAndRequestsRoundTrip() = runBlocking {
        val received = LinkedBlockingQueue<JSONObject>()
        server.enqueue(brain(received) { ws, frame ->
            ws.send("""{"type":"reply","id":"${frame.getString("id")}","reply":"Done","actions":[],"remembered":[],
                "dispatched":[{"device":"laptop","capability":"mute","status":"done","message":"Muted."}],
                "confirmations":[{"id":"c1","device":"laptop","capability":"shutdown","args":{}}]}""")
        })
        val link = link()
        link.start(config())
        withTimeout(5_000) { link.state.first { it == BrainLink.State.CONNECTED } }
        assertEquals("Bearer secret-token", server.takeRequest().getHeader("Authorization"))
        val hello = received.poll(5, TimeUnit.SECONDS)!!
        assertEquals("hello", hello.getString("type"))
        assertEquals("android-1234", hello.getString("device_id"))
        assertEquals("android", hello.getString("platform"))
        val volume = hello.getJSONArray("capabilities").getJSONObject(0)
        assertEquals("set_volume", volume.getString("name"))
        assertEquals(100, volume.getJSONObject("args").getJSONObject("level").getInt("max"))
        assertEquals(listOf("laptop"), link.otherDevices)

        val response = link.request("mute my laptop")
        assertEquals("Done", response.reply)
        assertEquals(Dispatched("laptop", "mute", "done", "Muted."), response.dispatched.single())
        assertEquals("Do you want me to shutdown on laptop?", response.confirmations.single().question)
        val request = received.poll(5, TimeUnit.SECONDS)!!
        assertEquals("request", request.getString("type"))
        assertEquals("mute my laptop", request.getString("text"))
        link.stop()
    }

    @Test fun actionsFromOtherDevicesRunAndReportResults() = runBlocking {
        val received = LinkedBlockingQueue<JSONObject>()
        var socket: WebSocket? = null
        server.enqueue(MockResponse().withWebSocketUpgrade(object : ClosingListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = JSONObject(text)
                if (frame.optString("type") == "hello") {
                    socket = webSocket
                    webSocket.send("""{"type":"welcome","device_id":"phone","devices":[]}""")
                    webSocket.send("""{"type":"action","id":"a1","capability":"flashlight","args":{"on":true},
                        "requires_confirmation":false,"confirmed":false,"from_device":"laptop"}""")
                } else received.put(frame)
            }
        }))
        val ran = mutableListOf<RemoteAction>()
        val link = link { remote -> ran.add(remote); true to "Flashlight on" }
        link.start(config())
        val result = received.poll(5, TimeUnit.SECONDS)!!
        assertEquals("action_result", result.getString("type"))
        assertEquals("a1", result.getString("id"))
        assertTrue(result.getBoolean("ok"))
        assertEquals("Flashlight on", result.getString("message"))
        val remote = ran.single()
        assertEquals("flashlight", remote.action.capability)
        assertTrue(remote.action.args.getBoolean("on"))
        assertEquals("android-1234", remote.action.device)
        assertEquals("laptop", remote.fromDevice)
        link.stop()
        assertNotNull(socket)
    }

    @Test fun confirmationsAreAnsweredOverTheLink() = runBlocking {
        val received = LinkedBlockingQueue<JSONObject>()
        server.enqueue(brain(received) { ws, frame ->
            ws.send("""{"type":"confirm_result","id":"${frame.getString("id")}","status":"cancelled","message":"Cancelled."}""")
        })
        val link = link()
        link.start(config())
        withTimeout(5_000) { link.state.first { it == BrainLink.State.CONNECTED } }
        val result = link.confirm("c1", false)
        assertEquals("cancelled", result.status)
        received.poll(5, TimeUnit.SECONDS) // hello
        val confirm = received.poll(5, TimeUnit.SECONDS)!!
        assertEquals("confirm", confirm.getString("type"))
        assertFalse(confirm.getBoolean("approve"))
        link.stop()
    }

    @Test fun reconnectsAfterTheBrainDropsTheConnection() = runBlocking {
        val received = LinkedBlockingQueue<JSONObject>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : ClosingListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) { webSocket.close(1001, "restarting") }
        }))
        server.enqueue(brain(received) { _, _ -> })
        val link = link()
        link.start(config())
        withTimeout(10_000) { link.state.first { it == BrainLink.State.CONNECTED } }
        assertEquals(2, server.requestCount)
        link.stop()
    }

    @Test fun rejectedTokenIsReported() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        val link = link()
        link.start(config())
        withTimeout(5_000) { link.state.first { it == BrainLink.State.AUTH_FAILED } }
        link.stop()
    }

    @Test fun requestsFailFastWhenNotConnected() = runBlocking {
        val link = link()
        try {
            link.request("hi")
            fail("expected BrainException")
        } catch (e: BrainException) { assertEquals(BrainException.Kind.UNREACHABLE, e.kind) }
    }

    @Test fun serverFramesParse() {
        val action = Protocol.parseServer("""{"type":"action","id":"a","capability":"set_volume","args":{"level":3},"requires_confirmation":true,"confirmed":false,"from_device":"pc"}""", "me")
        assertTrue(action is ServerFrame.Action)
        val remote = (action as ServerFrame.Action).remote
        assertEquals("me", remote.action.device)
        assertTrue(remote.action.requiresConfirmation)
        assertEquals(ServerFrame.Unknown, Protocol.parseServer("not json", "me"))
        assertEquals(ServerFrame.Unknown, Protocol.parseServer("""{"type":"action","capability":"x"}""", "me"))
        val reply = Protocol.parseServer("""{"type":"reply","id":"r","reply":"hi","actions":[{"device":"me","capability":"get_battery","args":{}}]}""", "me")
        assertEquals("get_battery", (reply as ServerFrame.Reply).response.actions.single().capability)
    }

    @Test fun capabilitySpecsListAllowedApps() {
        val specs = CapabilityPolicy.specs(listOf("open_app", "get_battery"), setOf("com.spotify.music"))
        assertEquals(listOf("open_app", "get_battery"), specs.map { it.name })
        assertTrue(specs[0].description.contains("com.spotify.music"))
        val json = Protocol.capabilityJson(specs[0])
        assertEquals("string", json.getJSONObject("args").getJSONObject("package_name").getString("type"))
    }
}

/** A fake brain socket that answers the client's close frame, so MockWebServer can shut down. */
open class ClosingListener : WebSocketListener() {
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
}
