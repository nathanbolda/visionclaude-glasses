package com.visionclaude.glasses

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Base64
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/**
 * Talks to the VisionClaude channel server on your Mac (ClaudeVision/channel/server.ts):
 *  - WebSocket at ws://host:port/ws, token in the Authorization header
 *  - sends {"id","text","source","image"(base64 JPEG)}
 *  - receives {"type":"reply","id","text","audio_url"?} and {"type":"status"}
 *
 * Keeps reconnecting (with backoff, never giving up) until [disconnect], and reconnects
 * at once when the phone changes networks (Wi-Fi <-> mobile data).
 */
class ChannelClient(context: Context, private val scope: CoroutineScope) {

    sealed interface State {
        data object Off : State
        data class Connecting(val note: String = "") : State
        /** [route] is "home" or "away". */
        data class Connected(val route: String) : State
        data class Problem(val message: String) : State
    }

    data class Reply(val id: String, val text: String, val audioPath: String?)

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS) // notices a dead Mac within ~20 s
        .build()
    private val probeHttp = http.newBuilder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .build()

    private val _state = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _replies = MutableSharedFlow<Reply>(extraBufferCapacity = 16)
    val replies: SharedFlow<Reply> = _replies.asSharedFlow()

    private var settings = AppSettings()
    private var loopJob: Job? = null
    @Volatile private var socket: WebSocket? = null
    /** Base URL ("http://host:port") of the host currently in use. */
    @Volatile private var activeBase: String? = null
    private var seq = 0

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        private var first = true
        override fun onAvailable(network: Network) {
            // The callback fires once right away for the current network; skip that one.
            if (first) { first = false; return }
            if (loopJob != null) scope.launch { Log.i(TAG, "network changed, reconnecting"); connect(settings) }
        }
    }

    init {
        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback) }
    }

    fun connect(newSettings: AppSettings) {
        settings = newSettings
        loopJob?.cancel()
        socket?.cancel()
        socket = null
        if (!settings.hasUsableHost) {
            _state.value = State.Problem("Enter your Mac's IP address in Settings (it's on the dashboard).")
            return
        }
        if (settings.trimmedToken.isEmpty()) {
            _state.value = State.Problem("Paste the channel token from the dashboard into Settings.")
            return
        }
        loopJob = scope.launch { runLoop() }
    }

    fun disconnect() {
        loopJob?.cancel()
        loopJob = null
        socket?.close(1000, "bye")
        socket = null
        activeBase = null
        _state.value = State.Off
    }

    private suspend fun runLoop() {
        var backoffMs = 1000L
        while (scope.isActive) {
            _state.value = State.Connecting()
            val picked = pickHost()
            if (picked == null) {
                _state.value = State.Connecting("Mac not reachable, retrying…")
            } else {
                val (host, route) = picked
                val result = openSocket(host, route)
                if (result == CloseReason.UNAUTHORIZED) {
                    _state.value = State.Problem("The Mac refused the token. Copy it again from the dashboard.")
                    backoffMs = 30_000L
                } else if (result == CloseReason.WAS_CONNECTED) {
                    backoffMs = 1000L
                }
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
        }
    }

    /** Checks both addresses at once; home wins if it answers. */
    private suspend fun pickHost(): Pair<String, String>? = coroutineScope {
        val home = settings.cleanHost.takeIf { AppSettings.isUsable(it) }
        val away = settings.cleanAwayHost.takeIf { AppSettings.isUsable(it) }
        val homeOk = home?.let { h -> async(Dispatchers.IO) { probe(h) } }
        val awayOk = away?.let { h -> async(Dispatchers.IO) { probe(h) } }
        when {
            home != null && homeOk?.await() == true -> home to "home"
            away != null && awayOk?.await() == true -> away to "away"
            else -> null
        }
    }

    private fun probe(host: String): Boolean = runCatching {
        probeHttp.newCall(Request.Builder().url("${base(host)}/health").build()).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    private fun base(host: String): String {
        val h = if (host.contains(':')) "[$host]" else host // IPv6 literal
        return "http://$h:${settings.safePort}"
    }

    private enum class CloseReason { UNAUTHORIZED, WAS_CONNECTED, FAILED }

    private suspend fun openSocket(host: String, route: String): CloseReason {
        val done = CompletableDeferred<CloseReason>()
        var opened = false
        val request = Request.Builder()
            .url("${base(host).replaceFirst("http", "ws")}/ws")
            .header("Authorization", "Bearer ${settings.trimmedToken}")
            .build()
        val ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened = true
                activeBase = base(host)
                _state.value = State.Connected(route)
                Log.i(TAG, "connected ($route)")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val m = JSONObject(text)
                    if (m.optString("type") == "reply") {
                        _replies.tryEmit(
                            Reply(
                                id = m.optString("id"),
                                text = m.optString("text"),
                                audioPath = m.optString("audio_url").takeIf { it.isNotBlank() },
                            ),
                        )
                    }
                }.onFailure { Log.w(TAG, "bad message: ${it.message}") }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                done.complete(if (opened) CloseReason.WAS_CONNECTED else CloseReason.FAILED)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // Never log the request URL or headers: the token is in the headers.
                Log.w(TAG, "socket failed: ${t.javaClass.simpleName}")
                done.complete(
                    when {
                        response?.code == 401 -> CloseReason.UNAUTHORIZED
                        opened -> CloseReason.WAS_CONNECTED
                        else -> CloseReason.FAILED
                    },
                )
            }
        })
        socket = ws
        return try {
            done.await()
        } finally {
            ws.cancel()
            if (socket === ws) socket = null
            activeBase = null
        }
    }

    val isConnected: Boolean get() = _state.value is State.Connected && socket != null

    /** Sends a request to Claude. Returns false when there's no connection to the Mac. */
    fun send(text: String, jpeg: ByteArray?, source: String): String? {
        val ws = socket ?: return null
        if (_state.value !is State.Connected) return null
        val id = "android-${System.currentTimeMillis()}-${++seq}"
        val json = JSONObject()
            .put("id", id)
            .put("text", text)
            .put("source", source)
        if (jpeg != null) json.put("image", Base64.encodeToString(jpeg, Base64.NO_WRAP))
        return if (ws.send(json.toString())) id else null
    }

    /** Downloads reply audio (ElevenLabs on the Mac) to a cache file, or null. */
    suspend fun downloadAudio(path: String, cacheDir: File): File? = withContext(Dispatchers.IO) {
        val b = activeBase ?: return@withContext null
        val safePath = if (path.startsWith("/")) path else "/$path"
        runCatching {
            http.newCall(
                Request.Builder().url(b + safePath)
                    .header("Authorization", "Bearer ${settings.trimmedToken}")
                    .build(),
            ).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val out = File(cacheDir, "reply.mp3")
                resp.body?.byteStream()?.use { input -> out.outputStream().use { input.copyTo(it) } }
                out
            }
        }.getOrNull()
    }

    private companion object { const val TAG = "Channel" }
}
