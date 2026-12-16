package com.ira.device

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class BrainException(val kind: Kind, message: String) : Exception(message) {
    enum class Kind { AUTH, TIMEOUT, UNREACHABLE, PROTOCOL }
}

class BrainClient(private val http: OkHttpClient = OkHttpClient.Builder().pingInterval(15, TimeUnit.SECONDS).build()) {
    private val mutex = Mutex()
    private var failures = 0
    private var lastFailureAt = 0L

    suspend fun request(url: String, token: String, text: String, deviceId: String, capabilities: List<String>,
                        location: Pair<Double, Double>? = null): BrainResponse = mutex.withLock {
        val waitMs = synchronized(this) {
            if (failures == 0) 0L else (minOf(30_000L, 1_000L shl (failures - 1)) - (System.currentTimeMillis() - lastFailureAt)).coerceAtLeast(0L)
        }
        if (waitMs > 0) kotlinx.coroutines.delay(waitMs)
        try {
            val response = withTimeout(30_000) {
                val req = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
                suspendCancellableCoroutine { continuation ->
                    var finished = false
                    lateinit var ws: WebSocket
                    fun finish(block: () -> Unit) {
                        if (!finished && continuation.isActive) { finished = true; block() }
                    }
                    ws = http.newWebSocket(req, object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            if (!webSocket.send(Protocol.request(text, deviceId, capabilities, location))) finish {
                                continuation.resumeWithException(BrainException(BrainException.Kind.UNREACHABLE, "Could not send request"))
                            }
                        }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            finish {
                                try { continuation.resume(Protocol.parse(text)) }
                                catch (_: Exception) { continuation.resumeWithException(BrainException(BrainException.Kind.PROTOCOL, "IRA returned an unreadable response")) }
                            }
                            webSocket.close(1000, "request complete")
                        }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            if (code == 1008) finish { continuation.resumeWithException(BrainException(BrainException.Kind.AUTH, "Token rejected; please re-pair")) }
                            else if (!finished) finish { continuation.resumeWithException(BrainException(BrainException.Kind.UNREACHABLE, "Connection closed before a reply")) }
                            webSocket.close(code, null)
                        }
                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            if (code == 1008) finish { continuation.resumeWithException(BrainException(BrainException.Kind.AUTH, "Token rejected; please re-pair")) }
                            else finish { continuation.resumeWithException(BrainException(BrainException.Kind.UNREACHABLE, "Connection closed before a reply")) }
                        }
                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            finish {
                                val kind = if (response?.code == 401 || response?.code == 403) BrainException.Kind.AUTH else BrainException.Kind.UNREACHABLE
                                continuation.resumeWithException(BrainException(kind, if (kind == BrainException.Kind.AUTH) "Token rejected; please re-pair" else "IRA is unreachable"))
                            }
                        }
                    })
                    continuation.invokeOnCancellation { ws.cancel() }
                }
            }
            synchronized(this) { failures = 0 }
            response
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            synchronized(this) { failures = (failures + 1).coerceAtMost(6); lastFailureAt = System.currentTimeMillis() }
            throw BrainException(BrainException.Kind.TIMEOUT, "IRA timed out")
        } catch (e: BrainException) {
            if (e.kind != BrainException.Kind.AUTH) synchronized(this) { failures = (failures + 1).coerceAtMost(6); lastFailureAt = System.currentTimeMillis() }
            throw e
        } catch (_: Exception) {
            synchronized(this) { failures = (failures + 1).coerceAtMost(6); lastFailureAt = System.currentTimeMillis() }
            throw BrainException(BrainException.Kind.UNREACHABLE, "IRA is unreachable")
        }
    }

    /** Answer a confirmation over HTTP, for replies that came over a one-off connection. */
    suspend fun confirm(url: String, token: String, id: String, approve: Boolean, deviceId: String): ServerFrame.ConfirmResult =
        withContext(Dispatchers.IO) {
            val endpoint = url.replaceFirst("wss://", "https://").replaceFirst("ws://", "http://").removeSuffix("/v1/device") + "/v1/confirm"
            val body = JSONObject().put("id", id).put("approve", approve).put("device_id", deviceId).toString()
                .toRequestBody("application/json".toMediaType())
            val request = Request.Builder().url(endpoint).header("Authorization", "Bearer $token").post(body).build()
            try {
                http.newCall(request).execute().use { response ->
                    if (response.code == 401) throw BrainException(BrainException.Kind.AUTH, "Token rejected; please re-pair")
                    val obj = JSONObject(response.body?.string() ?: "{}")
                    ServerFrame.ConfirmResult(id, obj.optString("status", "failed"), obj.optString("message"))
                }
            } catch (e: BrainException) { throw e } catch (_: Exception) {
                throw BrainException(BrainException.Kind.UNREACHABLE, "IRA is unreachable")
            }
        }
}
