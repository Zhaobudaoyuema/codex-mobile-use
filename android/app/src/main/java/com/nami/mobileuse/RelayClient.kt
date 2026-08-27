package com.nami.mobileuse

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 主动连 Relay 的 WS/WSS 客户端。
 * 设备主动建立长连,适配 NAT/移动网络;断线延迟重连;重连后不自动重放动作(由设备端幂等缓存兜底)。
 */
class RelayClient(
    private val service: MobileAccessibilityService,
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    private val handler = Handler(Looper.getMainLooper())
    private var ws: WebSocket? = null
    private var reconnectScheduled = false

    @Volatile
    var connected = false
        private set

    fun connect() {
        val url = service.relayUrl()
        if (url.isBlank()) return
        val deviceId = service.deviceId()
        val key = service.deviceKey()
        val wsUrl = "$url/ws/mobile/target?id=$deviceId" + (if (key.isNotBlank()) "&key=$key" else "")

        val request = Request.Builder().url(wsUrl).build()
        ws = client.newWebSocket(request, listener)
    }

    fun disconnect() {
        ws?.close(1000, "bye")
        ws = null
    }

    fun send(obj: JSONObject) {
        ws?.send(obj.toString())
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            connected = true
            reconnectScheduled = false
            service.onConnected()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            try {
                val obj = JSONObject(text)
                when (obj.optString("type")) {
                    "registered" -> service.onRegistered(obj.optString("device_key", ""))
                    "action" -> service.onAction(obj.optString("request_id", ""), obj.optJSONObject("action"))
                }
            } catch (_: Exception) {
                // 非法消息静默忽略,不入日志。
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            connected = false
            scheduleReconnect()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            connected = false
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        if (reconnectScheduled) return
        reconnectScheduled = true
        handler.postDelayed({ run { reconnectScheduled = false; connect() } }, RECONNECT_DELAY_MS)
    }

    companion object {
        private const val RECONNECT_DELAY_MS = 5000L
    }
}