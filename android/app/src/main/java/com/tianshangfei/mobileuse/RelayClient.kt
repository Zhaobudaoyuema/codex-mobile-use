package com.tianshangfei.mobileuse

import android.os.Handler
import android.os.Looper
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 主动连 Relay 的 WS/WSS 客户端。
 * 设备主动建立长连，适配 NAT/移动网络；断线延迟重连；重连后不自动重放动作（由设备端幂等缓存兜底）。
 */
class RelayClient(
    private val service: MobileUseForegroundService,
) {
    enum class ConnectionState {
        CONNECTING,
        CONNECTED,
        AUTHORIZATION_REQUIRED,
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val handler = Handler(Looper.getMainLooper())
    @Volatile
    private var ws: WebSocket? = null
    @Volatile
    private var connectStartedAtMs = 0L
    @Volatile
    private var lastPongAtMs = 0L
    private var reconnectAttempts = 0
    private var reconnectScheduled = false
    private var reauthorizationInFlight = false
    private val reconnectRunnable = Runnable {
        reconnectScheduled = false
        connect()
    }
    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            val socket = ws ?: return
            if (connectionState != ConnectionState.CONNECTED) return
            val now = System.currentTimeMillis()
            if (lastPongAtMs > 0L && now - lastPongAtMs > HEARTBEAT_TIMEOUT_MS) {
                // 半开僵尸连接：立刻掐断并快速重连
                ws = null
                connectionState = ConnectionState.CONNECTING
                service.onConnectionStateChanged()
                socket.cancel()
                scheduleReconnect(immediate = true)
                return
            }
            socket.send(JSONObject().put("type", "ping").put("ts", now).toString())
            handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    @Volatile
    var connectionState = ConnectionState.CONNECTING
        private set

    val connected: Boolean
        get() = connectionState == ConnectionState.CONNECTED

    fun connect() {
        if (!service.relayEnabled() || service.isPaused() || ws != null) return
        val url = service.relayUrl()
        if (url.isBlank()) return
        val deviceId = service.deviceId()
        val key = service.deviceKey()
        val wsUrl = "$url/ws/mobile/target?id=$deviceId" + (if (key.isNotBlank()) "&key=$key" else "")

        connectStartedAtMs = System.currentTimeMillis()
        connectionState = ConnectionState.CONNECTING
        val requestBuilder = Request.Builder().url(wsUrl)
        if (MobileUseForegroundService.DEVICE_SECRET.isNotBlank()) {
            requestBuilder.header("X-Device-Secret", MobileUseForegroundService.DEVICE_SECRET)
        }
        ws = client.newWebSocket(requestBuilder.build(), listener)
        service.diagnostics.relayReconnects.incrementAndGet()
        service.diagnostics.recordEvent(System.currentTimeMillis(), "relay_connect")
    }

    /** 网络切换或 Doze 唤醒时调用：清理死连接并立刻重建。 */
    fun onNetworkAvailable() {
        if (!service.relayEnabled() || service.isPaused()) return
        val now = System.currentTimeMillis()
        if (connectionState == ConnectionState.CONNECTED && ws != null && (now - lastPongAtMs < 40_000L)) {
            ws?.send(JSONObject().put("type", "ping").put("ts", now).toString())
            return
        }
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(heartbeatRunnable)
        reconnectScheduled = false
        val old = ws
        ws = null
        old?.cancel()
        client.connectionPool.evictAll()
        reconnectAttempts = 0
        connect()
    }

    /** 定时后台保活探活（由 AlarmManager 在息屏/后台可靠触发）。 */
    fun onHeartbeatAlarm() {
        if (!service.relayEnabled() || service.isPaused()) return
        val now = System.currentTimeMillis()
        val socket = ws
        if (connectionState == ConnectionState.CONNECTED && socket != null) {
            if (lastPongAtMs > 0L && now - lastPongAtMs > HEARTBEAT_TIMEOUT_MS) {
                ws = null
                connectionState = ConnectionState.CONNECTING
                service.onConnectionStateChanged()
                socket.cancel()
                client.connectionPool.evictAll()
                reconnectAttempts = 0
                connect()
            } else {
                socket.send(JSONObject().put("type", "ping").put("ts", now).toString())
            }
        } else {
            ensureConnected()
        }
    }

    /** 回到前台或网络切换时调用：如果未连上或卡在旧的“连接中”，立刻打断重连。 */
    fun ensureConnected() {
        if (!service.relayEnabled() || service.isPaused()) return
        if (connectionState == ConnectionState.CONNECTED && ws != null) {
            // 主动发一次 ping 探活
            ws?.send(JSONObject().put("type", "ping").put("ts", System.currentTimeMillis()).toString())
            return
        }
        handler.removeCallbacks(reconnectRunnable)
        reconnectScheduled = false
        val currentWs = ws
        val staleConnecting = currentWs != null &&
            (System.currentTimeMillis() - connectStartedAtMs > STALE_CONNECT_MS)
        if (staleConnecting) {
            ws = null
            currentWs?.cancel()
        }
        if (ws == null) {
            reconnectAttempts = 0
            connect()
        }
    }

    fun disconnect() {
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(heartbeatRunnable)
        reconnectScheduled = false
        reconnectAttempts = 0
        connectionState = ConnectionState.CONNECTING
        val socket = ws
        ws = null
        socket?.close(1000, "user disconnected")
    }

    fun reauthorize() {
        if (reauthorizationInFlight) return
        handler.removeCallbacks(reconnectRunnable)
        reconnectScheduled = false
        val socket = ws
        ws = null
        socket?.cancel()
        val previousKey = service.deviceKey()
        connectionState = ConnectionState.CONNECTING
        reauthorizationInFlight = true

        val body = JSONObject()
            .put("target_id", service.deviceId())
            .put("previous_device_key", previousKey)
            .toString()
            .toRequestBody(JSON_MEDIA_TYPE)
        val requestBuilder = Request.Builder()
            .url(registrationUrl(service.relayUrl()))
            .post(body)
        if (MobileUseForegroundService.DEVICE_SECRET.isNotBlank()) {
            requestBuilder.header("X-Device-Secret", MobileUseForegroundService.DEVICE_SECRET)
        }
        val request = requestBuilder.build()
        client.newCall(request).enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    finishReauthorization(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        val deviceKey = if (it.isSuccessful) {
                            runCatching { JSONObject(it.body?.string().orEmpty()).optString("device_key") }
                                .getOrDefault("")
                        } else {
                            ""
                        }
                        finishReauthorization(deviceKey.ifBlank { null })
                    }
                }
            },
        )
    }

    private fun finishReauthorization(deviceKey: String?) {
        handler.post {
            reauthorizationInFlight = false
            if (deviceKey == null) {
                connectionState = ConnectionState.AUTHORIZATION_REQUIRED
                return@post
            }
            service.onRegistered(deviceKey)
            connect()
        }
    }

    fun send(obj: JSONObject) {
        ws?.send(obj.toString())
    }

    fun isCurrent(socket: WebSocket): Boolean =
        socket === ws && connectionState == ConnectionState.CONNECTED

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== ws) return
            connectionState = ConnectionState.CONNECTED
            reconnectScheduled = false
            reconnectAttempts = 0
            lastPongAtMs = System.currentTimeMillis()
            handler.removeCallbacks(heartbeatRunnable)
            handler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
            service.onConnected()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== ws) return
            lastPongAtMs = System.currentTimeMillis()
            try {
                val obj = JSONObject(text)
                when (obj.optString("type")) {
                    "pong" -> return
                    "ping" -> {
                        send(JSONObject().put("type", "pong"))
                        return
                    }
                    "registered" -> service.onRegistered(obj.optString("device_key", ""))
                    "client_auth_request" -> service.onClientAuthRequest(obj.optJSONObject("request"))
                    "cancel_watch" -> service.cancelWatch(obj.optString("request_id"))
                    "action" -> {
                        val requestId = obj.optString("request_id", "")
                        try {
                            service.onAction(requestId, obj.optJSONObject("action"), webSocket)
                        } catch (_: Throwable) {
                            sendExecutorFailure(requestId)
                        }
                    }
                }
            } catch (_: Exception) {
                // 非法消息静默忽略，不入日志。
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== ws) return
            ws = null
            handler.removeCallbacks(heartbeatRunnable)
            if (requiresAuthorization(response?.code, null, service.deviceKey().isNotBlank())) {
                connectionState = ConnectionState.AUTHORIZATION_REQUIRED
                service.onConnectionStateChanged()
                return
            }
            connectionState = ConnectionState.CONNECTING
            service.onConnectionStateChanged()
            scheduleReconnect()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== ws) return
            ws = null
            handler.removeCallbacks(heartbeatRunnable)
            if (requiresAuthorization(null, reason, service.deviceKey().isNotBlank())) {
                connectionState = ConnectionState.AUTHORIZATION_REQUIRED
                service.onConnectionStateChanged()
                return
            }
            connectionState = ConnectionState.CONNECTING
            service.onConnectionStateChanged()
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect(immediate: Boolean = false) {
        if (!service.relayEnabled() || service.isPaused() || reconnectScheduled) return
        reconnectScheduled = true
        val delayMs = if (immediate) {
            300L
        } else {
            val step = reconnectAttempts.coerceAtMost(2)
            reconnectAttempts++
            when (step) {
                0 -> 1_000L
                1 -> 2_500L
                else -> RECONNECT_DELAY_MS
            }
        }
        handler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun sendExecutorFailure(requestId: String) {
        if (requestId.isBlank()) return
        send(
            JSONObject()
                .put("type", "result")
                .put("request_id", requestId)
                .put("status", "error")
                .put(
                    "error",
                    JSONObject()
                        .put("code", "internal")
                        .put("message", "executor_failed"),
                ),
        )
    }

    companion object {
        private const val RECONNECT_DELAY_MS = 5_000L
        private const val HEARTBEAT_INTERVAL_MS = 25_000L
        private const val HEARTBEAT_TIMEOUT_MS = 60_000L
        private const val STALE_CONNECT_MS = 3_500L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        internal fun registrationUrl(relayUrl: String): String {
            val httpBase = when {
                relayUrl.startsWith("wss://") -> "https://${relayUrl.removePrefix("wss://")}"
                relayUrl.startsWith("ws://") -> "http://${relayUrl.removePrefix("ws://")}"
                else -> relayUrl
            }
            return "${httpBase.trimEnd('/')}/api/mobile/devices/register"
        }

        internal fun requiresAuthorization(
            httpStatus: Int?,
            closeReason: String?,
            hasStoredKey: Boolean,
        ): Boolean {
            if (!hasStoredKey) return false
            return httpStatus == 403 ||
                closeReason == "target_expired" ||
                closeReason == "invalid_device_key"
        }
    }
}
