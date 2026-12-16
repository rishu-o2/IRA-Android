package com.ira.device

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * A connection to IRA-OS that stays open (device protocol version 2).
 *
 * While connected, this phone is in the brain's device list, so commands spoken
 * on other devices ("turn on the phone's flashlight" said to the laptop) reach
 * it through [onAction]. Reconnects with backoff; a rejected token stops fast
 * retries and reports [State.AUTH_FAILED].
 */
class BrainLink(
    private val scope: CoroutineScope,
    private val onAction: suspend (RemoteAction) -> Pair<Boolean, String>,
    private val http: OkHttpClient = OkHttpClient.Builder().pingInterval(25, TimeUnit.SECONDS).build(),
    private val requestTimeoutMs: Long = 30_000,
    private val maxBackoffMs: Long = 30_000,
    private val authBackoffMs: Long = 60_000,
    private val mainCheckMs: Long = 300_000,
) {
    enum class State { OFFLINE, CONNECTING, CONNECTED, AUTH_FAILED }

    /** [urls] lists the main brain first, then standby brains used while it is unreachable. */
    data class Config(val urls: List<String>, val token: String, val deviceId: String, val name: String,
                      val capabilities: () -> List<CapabilitySpec>) {
        constructor(url: String, token: String, deviceId: String, name: String, capabilities: () -> List<CapabilitySpec>) :
            this(listOf(url), token, deviceId, name, capabilities)
        init { require(urls.isNotEmpty()) { "At least one brain URL is needed" } }
    }

    private val _state = MutableStateFlow(State.OFFLINE)
    val state: StateFlow<State> = _state
    @Volatile var otherDevices: List<String> = emptyList(); private set
    /** The brain this phone is connected to right now, or null. */
    @Volatile var activeUrl: String? = null; private set

    @Volatile private var socket: WebSocket? = null
    @Volatile private var config: Config? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<ServerFrame>>()
    private var loop: Job? = null

    val connected: Boolean get() = _state.value == State.CONNECTED && socket != null

    fun start(config: Config) {
        stop()
        this.config = config
        loop = scope.launch { run(config) }
    }

    fun stop() {
        loop?.cancel()
        loop = null
        socket?.close(1000, "stopping")
        socket = null
        failPending("Stopped")
        _state.value = State.OFFLINE
    }

    /** Send what the owner said; throws [BrainException] when not connected so callers can fall back. */
    suspend fun request(text: String, location: Pair<Double, Double>? = null): BrainResponse {
        val frame = call(UUID.randomUUID().toString()) { id -> Protocol.requestFrame(id, text, location) }
        return when (frame) {
            is ServerFrame.Reply -> frame.response
            is ServerFrame.Error -> BrainResponse(null, emptyList(), emptyList(), frame.message)
            else -> throw BrainException(BrainException.Kind.PROTOCOL, "IRA returned an unexpected response")
        }
    }

    suspend fun confirm(id: String, approve: Boolean): ServerFrame.ConfirmResult {
        return when (val frame = call(id) { Protocol.confirm(it, approve) }) {
            is ServerFrame.ConfirmResult -> frame
            is ServerFrame.Error -> ServerFrame.ConfirmResult(id, "failed", frame.message)
            else -> throw BrainException(BrainException.Kind.PROTOCOL, "IRA returned an unexpected response")
        }
    }

    private suspend fun call(id: String, frame: (String) -> String): ServerFrame {
        val ws = socket
        if (ws == null || _state.value != State.CONNECTED) throw BrainException(BrainException.Kind.UNREACHABLE, "Not connected to IRA")
        val deferred = CompletableDeferred<ServerFrame>()
        pending[id] = deferred
        try {
            if (!ws.send(frame(id))) throw BrainException(BrainException.Kind.UNREACHABLE, "Could not send request")
            return withTimeout(requestTimeoutMs) { deferred.await() }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            throw BrainException(BrainException.Kind.TIMEOUT, "IRA timed out")
        } finally {
            pending.remove(id)
        }
    }

    private fun failPending(message: String) {
        pending.values.forEach { it.completeExceptionally(BrainException(BrainException.Kind.UNREACHABLE, message)) }
        pending.clear()
    }

    private suspend fun run(config: Config) {
        var backoff = 1_000L
        var index = 0
        while (scope.isActive) {
            _state.value = State.CONNECTING
            val closed = CompletableDeferred<Int?>()
            var welcomed = false
            val url = config.urls[index]
            val onStandby = index > 0
            var mainCheck: Job? = null
            var backToMain = false
            val request = Request.Builder().url(url).header("Authorization", "Bearer ${config.token}").build()
            val ws = http.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(Protocol.hello(config.deviceId, config.name, config.capabilities()))
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (val frame = Protocol.parseServer(text, config.deviceId)) {
                        is ServerFrame.Welcome -> {
                            welcomed = true
                            otherDevices = frame.devices.filter { it != frame.deviceId }
                            socket = webSocket
                            activeUrl = url
                            _state.value = State.CONNECTED
                            if (onStandby) mainCheck = scope.launch {
                                // While on a standby, look for the main brain and move back when it answers.
                                while (true) {
                                    delay(mainCheckMs)
                                    if (pending.isEmpty() && mainIsUp(config.urls[0])) {
                                        backToMain = true
                                        webSocket.close(1000, "main brain is back")
                                        break
                                    }
                                }
                            }
                        }
                        is ServerFrame.Reply -> pending[frame.id]?.complete(frame)
                        is ServerFrame.ConfirmResult -> pending[frame.id]?.complete(frame)
                        is ServerFrame.Error -> frame.id?.let { pending[it]?.complete(frame) }
                        is ServerFrame.Action -> scope.launch { runAction(webSocket, frame.remote) }
                        else -> Unit
                    }
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                    closed.complete(code)
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.complete(code) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed.complete(response?.code) }
            })
            val code = try { closed.await() } finally {
                withContext(NonCancellable) {
                    mainCheck?.cancel()
                    ws.cancel()
                    socket = null
                    activeUrl = null
                    failPending("Connection to IRA was lost")
                }
            }
            if (backToMain) { index = 0; continue }
            if (code != 1008 && code != 401 && code != 403) {
                // Try the next brain straight away; wait only after every address failed.
                index = (index + 1) % config.urls.size
                if (index != 0) continue
            }
            if (code == 1008 || code == 401 || code == 403) {
                _state.value = State.AUTH_FAILED
                backoff = authBackoffMs
            } else {
                _state.value = State.OFFLINE
                if (welcomed) backoff = 1_000L
            }
            delay(backoff)
            if (_state.value != State.AUTH_FAILED) backoff = minOf(backoff * 2, maxBackoffMs)
        }
    }

    private suspend fun mainIsUp(url: String): Boolean = withContext(kotlinx.coroutines.Dispatchers.IO) {
        val health = url.replaceFirst("wss://", "https://").replaceFirst("ws://", "http://").removeSuffix("/v1/device") + "/health"
        runCatching {
            http.newBuilder().callTimeout(3, TimeUnit.SECONDS).build()
                .newCall(Request.Builder().url(health).build()).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    private suspend fun runAction(ws: WebSocket, remote: RemoteAction) {
        val (ok, message) = try { onAction(remote) } catch (e: Exception) { false to "Action failed on the phone" }
        ws.send(Protocol.actionResult(remote.id, ok, message))
    }
}
