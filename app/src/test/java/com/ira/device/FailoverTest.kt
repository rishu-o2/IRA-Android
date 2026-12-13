package com.ira.device

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.ServerSocket

class FailoverTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val servers = mutableListOf<MockWebServer>()

    @After fun tearDown() { scope.cancel(); servers.forEach { runCatching { it.shutdown() } } }

    /** A fake brain that answers /health and replies to requests with its own name. */
    private fun brain(name: String, port: Int = 0): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/health") MockResponse().setBody("""{"status":"ok"}""")
                else MockResponse().withWebSocketUpgrade(object : ClosingListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val frame = JSONObject(text)
                        when (frame.optString("type")) {
                            "hello" -> webSocket.send("""{"type":"welcome","device_id":"phone","devices":[]}""")
                            "request" -> webSocket.send("""{"type":"reply","id":"${frame.getString("id")}","reply":"from $name","actions":[]}""")
                        }
                    }
                })
        }
        server.start(port)
        servers += server
        return server
    }

    private fun MockWebServer.ws() = url("/v1/device").toString().replaceFirst("http://", "ws://")

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private suspend fun BrainLink.waitFor(url: String) = withTimeout(10_000) {
        while (!(connected && activeUrl == url)) delay(50)
    }

    @Test fun usesTheStandbyWhileMainIsDownThenReturnsToMain() = runBlocking {
        val mainPort = freePort()
        val mainUrl = "ws://127.0.0.1:$mainPort/v1/device"
        val standby = brain("standby")
        val link = BrainLink(scope, { true to "ok" }, maxBackoffMs = 200, mainCheckMs = 300)
        link.start(BrainLink.Config(listOf(mainUrl, standby.ws()), "token", "android-1", "Phone") { emptyList() })

        link.waitFor(standby.ws())
        assertEquals("from standby", link.request("hi").reply)

        brain("main", mainPort)
        link.waitFor(mainUrl)
        assertEquals("from main", link.request("hi").reply)
        link.stop()
    }

    @Test fun movesToTheStandbyWhenMainDrops() = runBlocking {
        val main = brain("main")
        val standby = brain("standby")
        val link = BrainLink(scope, { true to "ok" }, maxBackoffMs = 200, mainCheckMs = 60_000)
        link.start(BrainLink.Config(listOf(main.ws(), standby.ws()), "token", "android-1", "Phone") { emptyList() })
        link.waitFor(main.ws())
        main.shutdown()
        link.waitFor(standby.ws())
        assertEquals("from standby", link.request("hi").reply)
        link.stop()
    }
}
