package com.ira.brain

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Runs the real brain inside the app's Python on an Android device or emulator. */
@RunWith(AndroidJUnit4::class)
class BrainOnDeviceTest {
    private val admin = "on-device-admin-token-123456"
    private val port = 18765
    private val http = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()

    @Test fun brainRunsPairsAndServesDevices() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val python = BrainPython.module(context)
        val settings = JSONObject()
            .put("files_dir", context.cacheDir.resolve("brain-test-${System.nanoTime()}").absolutePath)
            .put("token", admin).put("gemini_key", "").put("host", "127.0.0.1").put("port", port).toString()

        val paired = JSONArray(python.callAttr("pair", settings, "Phone", "phone").toString())
        assertEquals("phone", paired.getString(0))
        val deviceToken = paired.getString(1)

        val errors = mutableListOf<Throwable>()
        val server = thread { try { python.callAttr("run", settings) } catch (e: Throwable) { errors += e } }
        try {
            val deadline = System.currentTimeMillis() + 60_000
            while (!python.callAttr("is_running").toBoolean() && System.currentTimeMillis() < deadline && errors.isEmpty()) Thread.sleep(200)
            assertTrue("brain did not start: $errors", python.callAttr("is_running").toBoolean())

            http.newCall(Request.Builder().url("http://127.0.0.1:$port/health").build()).execute().use {
                assertEquals(200, it.code)
                assertEquals("ok", JSONObject(it.body!!.string()).getString("status"))
            }

            // pydantic 1 request validation and device-token auth.
            val chat = JSONObject().put("text", "hello").put("device_id", "phone").put("capabilities", JSONArray(listOf("flashlight"))).toString()
            http.newCall(Request.Builder().url("http://127.0.0.1:$port/v1/chat").header("Authorization", "Bearer $deviceToken")
                .post(chat.toRequestBody("application/json".toMediaType())).build()).execute().use {
                assertEquals(200, it.code)
                assertTrue(JSONObject(it.body!!.string()).getString("reply").isNotBlank())
            }

            // WebSocket device session through uvicorn + wsproto.
            val frames = LinkedBlockingQueue<JSONObject>()
            val ws = http.newWebSocket(Request.Builder().url("ws://127.0.0.1:$port/v1/device").header("Authorization", "Bearer $admin").build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"hello","device_id":"laptop","name":"Laptop","platform":"windows","capabilities":["mute"]}""")
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) { frames.put(JSONObject(text)) }
                })
            assertEquals("welcome", frames.poll(20, TimeUnit.SECONDS)!!.getString("type"))
            ws.send("""{"type":"request","id":"r1","text":"hi"}""")
            val reply = frames.poll(30, TimeUnit.SECONDS)!!
            assertEquals("reply", reply.getString("type"))
            assertEquals("r1", reply.getString("id"))
            ws.close(1000, null)
        } finally {
            python.callAttr("stop")
            server.join(20_000)
        }
        assertTrue("brain did not stop", !server.isAlive)
        assertTrue(errors.toString(), errors.isEmpty())
    }
}
