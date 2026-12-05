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
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    private val handler = Handler(Looper.getMainLooper())
    private var ws: WebSocket? = null
    private var reconnectScheduled = false
    private var reauthorizationInFlight = false
    private val reconnectRunnable = Runnable {
        reconnectScheduled = false
        connect()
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

        val requestBuilder = Request.Builder().url(wsUrl)
        if (MobileUseForegroundService.DEVICE_SECRET.isNotBlank()) {
            requestBuilder.header("X-Device-Secret", MobileUseForegroundService.DEVICE_SECRET)
        }
        ws = client.newWebSocket(requestBuilder.build(), listener)
    }

    fun disconnect() {
        handler.removeCallbacks(reconnectRunnable)
        reconnectScheduled = false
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

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== ws) return
            connectionState = ConnectionState.CONNECTED
            reconnectScheduled = false
            service.onConnected()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== ws) return
            try {
                val obj = JSONObject(text)
                when (obj.optString("type")) {
                    "registered" -> service.onRegistered(obj.optString("device_key", ""))
                    "action" -> {
                        val requestId = obj.optString("request_id", "")
                        try {
                            service.onAction(requestId, obj.optJSONObject("action"))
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

    private fun scheduleReconnect() {
        if (!service.relayEnabled() || service.isPaused() || reconnectScheduled) return
        reconnectScheduled = true
        handler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS)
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
        private const val RECONNECT_DELAY_MS = 5000L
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
