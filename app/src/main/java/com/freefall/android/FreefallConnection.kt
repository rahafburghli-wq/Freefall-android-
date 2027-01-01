package com.freefall.android

import android.os.SystemClock
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit

class FreefallConnection(
    private val listener: Listener,
    private val mode: String,
    private val screenWidth: Int,
    private val screenHeight: Int,
    private val accessibilityEnabled: Boolean,
    private val token: String
) {
    interface Listener {
        fun onStatus(message: String)
        fun onSessionCreated(provider: String?, decider: String?, missingKey: String?)
        fun onTaskUpdated(title: String, state: String)
        fun onConfirmation(confirmId: String, summary: String, countdownSeconds: Double)
        fun onDriveRequest(requestId: String, summary: String, countdownSeconds: Double)
        fun onBrainMessage(message: String)
        fun onDisconnected(message: String)
    }

    private val startedAtNanos = SystemClock.elapsedRealtimeNanos()
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var sessionId: String? = null
    @Volatile private var closedByUser = false
    @Volatile private var reportedFrameHold: String? = null

    fun connect(rawUrl: String) {
        val url = normalizeUrl(rawUrl)
        val requestBuilder = Request.Builder().url(url)
        if (token.isNotBlank()) requestBuilder.header("Authorization", "Bearer $token")
        listener.onStatus("Connecting to Freefall brain…")
        socket = client.newWebSocket(requestBuilder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sendSessionCreate()
                listener.onStatus("Connected. Waiting for the brain…")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    handleMessage(JSONObject(text))
                } catch (e: Exception) {
                    Log.w(TAG, "Could not parse a brain event", e)
                    listener.onStatus("Received an unreadable brain event")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val message = when (response?.code) {
                    401 -> "Brain rejected the bearer token (HTTP 401). Check that the app token exactly matches FREEFALL_MCP_TOKEN."
                    403 -> "Brain refused the connection (HTTP 403). Check the remote-listener settings and access policy."
                    null -> t.message ?: "Connection failed. Check the computer IP, port, Wi-Fi/LAN, and firewall."
                    else -> "WebSocket handshake failed (HTTP ${response.code} ${response.message}). Check the URL and desktop brain."
                }
                listener.onDisconnected(message)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!closedByUser) {
                    val hint = when {
                        reason.contains("serves only the app", ignoreCase = true) -> " Start a separate remote freefall serve process; the desktop GUI's owner-only brain cannot accept this remote client."
                        reason.contains("invalid session.create", ignoreCase = true) -> " Check that the desktop brain is Freefall 0.6.0 and that the session mode is allowed."
                        reason.contains("drive", ignoreCase = true) -> " Drive may need to be enabled in the desktop Freefall settings."
                        else -> ""
                    }
                    listener.onDisconnected("Brain disconnected ($code): $reason$hint")
                }
            }
        })
    }

    fun reportStatus(message: String) {
        listener.onStatus(message)
    }

    fun sendTask(text: String, spoken: Boolean = false): Boolean {
        if (sessionId == null || !FreefallRuntime.captureActive || text.isBlank()) return false
        val data = JSONObject().put("text", text.trim())
        if (spoken) data.put("spoken", true)
        return sendEvent("input.text.append", data)
    }

    /** Tell the brain when frames are intentionally withheld for privacy. */
    fun reportFramesHeld(reason: String?) {
        if (sessionId == null || reason == reportedFrameHold) return
        reportedFrameHold = reason
        val state = JSONObject()
            .put("held", JSONArray())
            .put("pointer", JSONObject().put("x", 0).put("y", 0))
            .put("drive_consent", FreefallRuntime.driveConsent)
        if (!reason.isNullOrBlank()) {
            state.put("frames_held", reason.take(200))
            state.put("frames_held_since", sessionSeconds())
        }
        sendEvent("client.state", state)
    }

    fun sendFrame(jpeg: ByteArray, width: Int, height: Int, sequence: Int, capturedSeconds: Double): Boolean {
        if (sessionId == null || jpeg.isEmpty()) return false
        // Freefall v1 requires the JPEG packet before its media.frame.meta event.
        // The server pairs late metadata with the already-buffered frame by sequence.
        val packet = ByteBuffer.allocate(13 + jpeg.size).order(ByteOrder.BIG_ENDIAN)
            .put(1.toByte())
            .putDouble(capturedSeconds)
            .putInt(sequence)
            .put(jpeg)
            .array()
        if (socket?.send(ByteString.of(*packet)) != true) return false

        val meta = JSONObject()
            .put("seq", sequence)
            .put("width", width)
            .put("height", height)
            .put("display", 1)
            .put("scale", 1.0)
            .put("changed_rect", JSONArray())
            .put("captured", capturedSeconds)
        return sendEvent("media.frame.meta", meta)
    }

    fun sendConfirmation(confirmId: String, approved: Boolean) {
        sendEvent("confirm.reply", JSONObject().put("confirm_id", confirmId).put("approved", approved))
    }

    fun sendDriveReply(requestId: String, approved: Boolean) {
        sendEvent("drive.reply", JSONObject().put("request_id", requestId).put("approved", approved))
    }

    fun disconnect() {
        closedByUser = true
        socket?.close(1000, "user stopped sharing")
        socket = null
        sessionId = null
    }

    private fun sendSessionCreate() {
        val capabilities = JSONArray()
        if (accessibilityEnabled) {
            capabilities.put("ax.query")
            capabilities.put("ax.elements")
        }
        val modes = JSONArray().put("dry-run").put("guide").put("drive")
        val display = JSONObject()
            .put("id", 1)
            .put("width_pt", screenWidth.toDouble())
            .put("height_pt", screenHeight.toDouble())
            .put("scale", 1.0)
            .put("origin", JSONArray().put(0).put(0))
        val data = JSONObject()
            .put("client", "freefall-android/0.1.0")
            .put("displays", JSONArray().put(display))
            .put("modes", modes)
            .put("mode", mode)
            .put("input_backend", "android-accessibility")
            // The v0.6.0 wire contract accepts only macos/windows/linux. Android uses
            // Linux-style Ctrl shortcuts for external keyboards until the upstream
            // schema and planner add an explicit Android platform.
            .put("platform", "linux")
            .put("capture", "screen")
            .put("confirmations", true)
            .put("app_notes", false)
            .put("drive_consent", FreefallRuntime.driveConsent)
            .put("capabilities", capabilities)
        sendEvent("session.create", data)
    }

    private fun handleMessage(envelope: JSONObject) {
        val type = envelope.optString("type")
        val data = envelope.optJSONObject("data") ?: JSONObject()
        when (type) {
            "session.created" -> {
                sessionId = data.optString("session").takeIf { it.isNotBlank() }
                reportedFrameHold = null
                listener.onSessionCreated(
                    data.optString("provider").takeIf { it.isNotBlank() && it != "null" },
                    data.optString("decider").takeIf { it.isNotBlank() && it != "null" },
                    data.optString("missing_key_env").takeIf { it.isNotBlank() }
                )
                sendEvent(
                    "client.state",
                    JSONObject()
                        .put("held", JSONArray())
                        .put("pointer", JSONObject().put("x", 0).put("y", 0))
                        .put("drive_consent", FreefallRuntime.driveConsent)
                )
            }
            "computer.commands" -> executeCommands(data.optJSONArray("cmds") ?: JSONArray())
            "ax.query" -> {
                val queryId = data.optString("query_id")
                val service = FreefallAccessibilityService.instance
                if (service == null) {
                    val tableId = "android_" + UUID.randomUUID().toString().replace("-", "").take(24)
                    val empty = JSONArray()
                    val width = FreefallRuntime.frameWidth.coerceAtLeast(1)
                    val height = FreefallRuntime.frameHeight.coerceAtLeast(1)
                    sendAxElements(tableId, FreefallRuntime.frameSequence, width, height, empty, false)
                    sendAxResult(queryId, empty, width, height, JSONArray(), tableId, false)
                } else {
                    service.queryElements(queryId, this)
                }
            }
            "confirm.request" -> listener.onConfirmation(
                data.optString("confirm_id"),
                data.optString("summary"),
                data.optDouble("countdown_s", 30.0)
            )
            "drive.request" -> listener.onDriveRequest(
                data.optString("request_id"),
                data.optString("summary"),
                data.optDouble("countdown_s", 30.0)
            )
            "task.updated" -> listener.onTaskUpdated(data.optString("title"), data.optString("state"))
            "say", "say.partial" -> listener.onBrainMessage(data.optString("text"))
            "error" -> listener.onStatus("${data.optString("code")}: ${data.optString("message")}")
            "live.state" -> listener.onStatus(if (data.optBoolean("on")) "Live mode is not enabled in this Android preview" else "Live mode off")
            else -> Log.d(TAG, "Ignoring event $type")
        }
    }

    private fun executeCommands(commands: JSONArray) {
        val work = (0 until commands.length()).mapNotNull { index -> commands.optJSONObject(index) }
        if (work.isEmpty()) return
        val results = JSONArray()
        var index = 0

        fun next() {
            if (index >= work.size) {
                sendEvent("computer.command.results", JSONObject().put("results", results))
                return
            }
            val item = work[index++]
            val cmdId = item.optString("cmd_id")
            val line = item.optString("line")
            val commandMode = item.optString("mode", mode).ifBlank { mode }

            fun finish(ok: Boolean, via: String, error: String? = null) {
                val observed = JSONObject().put("via", via)
                val result = JSONObject()
                    .put("cmd_id", cmdId)
                    .put("ok", ok)
                    .put("at", sessionSeconds())
                    .put("observed", observed)
                if (!error.isNullOrBlank()) result.put("error", error)
                results.put(result)
                next()
            }

            if (commandMode == "dry-run") {
                finish(true, "dry-run")
            } else if (commandMode == "guide") {
                val guideLine = line.trim().lowercase()
                if (guideLine.startsWith("point ") || guideLine.startsWith("circle ") || guideLine.startsWith("arrow ") || guideLine.startsWith("highlight ") || guideLine == "clear") {
                    finish(false, "guide", "Android guide annotations are not implemented yet; no action was performed")
                } else {
                    finish(false, "guide", "Guide mode never performs input")
                }
            } else if (commandMode != "drive") {
                finish(false, "android", "Unsupported session mode")
            } else if (!FreefallRuntime.captureActive) {
                finish(false, "android", "Screen sharing is stopped; no phone actions will run")
            } else if (!FreefallRuntime.driveConsent) {
                finish(false, "android", "Drive has not been enabled by the user")
            } else {
                val service = FreefallAccessibilityService.instance
                if (service == null) {
                    finish(false, "android", "Enable Freefall Accessibility before using Drive")
                } else {
                    service.executeCommand(line, FreefallRuntime.frameWidth, FreefallRuntime.frameHeight) { ok, why ->
                        finish(ok, "android-accessibility", why)
                    }
                }
            }
        }
        next()
    }

    fun sendAxElements(tableId: String, frameSequence: Int, width: Int, height: Int, elements: JSONArray, truncated: Boolean) {
        val data = JSONObject()
            .put("table", tableId)
            .put("frame_seq", frameSequence)
            .put("frame", JSONArray().put(width).put(height))
            .put("app", "Android screen")
            .put("elements", elements)
            .put("truncated", truncated)
            .put("read_t", currentSessionSeconds())
        sendEvent("ax.elements", data)
    }

    fun sendAxResult(queryId: String, elements: JSONArray, width: Int, height: Int, windows: JSONArray, tableId: String, truncated: Boolean) {
        val data = JSONObject()
            .put("query_id", queryId)
            .put("app", "Android screen")
            .put("elements", elements)
            .put("frame", JSONArray().put(width).put(height))
            .put("windows", windows)
            .put("table", tableId)
            .put("truncated", truncated)
        sendEvent("ax.result", data)
    }

    private fun sendEvent(type: String, data: JSONObject): Boolean {
        val envelope = JSONObject()
            .put("type", type)
            .put("id", UUID.randomUUID().toString())
            .put("session", sessionId ?: JSONObject.NULL)
            .put("ts", sessionSeconds())
            .put("data", data)
        return socket?.send(envelope.toString()) ?: false
    }

    fun currentSessionSeconds(): Double = sessionSeconds()

    private fun sessionSeconds(): Double = (SystemClock.elapsedRealtimeNanos() - startedAtNanos) / 1_000_000_000.0

    private fun normalizeUrl(raw: String): String {
        var value = raw.trim()
        if (value.startsWith("https://")) value = "wss://" + value.removePrefix("https://")
        if (value.startsWith("http://")) value = "ws://" + value.removePrefix("http://")
        if (!value.startsWith("ws://") && !value.startsWith("wss://")) value = "ws://$value"
        val path = value.substringAfter("://", "").substringAfter('/', "")
        if (path.isBlank()) value = value.trimEnd('/') + "/v1/session"
        return value
    }

    companion object {
        private const val TAG = "FreefallConnection"
    }
}
