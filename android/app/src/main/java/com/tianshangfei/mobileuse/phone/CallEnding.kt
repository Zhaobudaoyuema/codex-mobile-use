package com.tianshangfei.mobileuse.phone

import android.telecom.Call
import android.telecom.DisconnectCause
import org.json.JSONObject

/** A disconnect request can race a remote hangup. Only Telecom identifies the ending side. */
internal class CallEnding(private val answered: Boolean, private val code: Int?, private val requestedBy: String?) {
    companion object {
        fun confirmedCode(state: Int, code: Int?) = code.takeIf { state == Call.STATE_DISCONNECTED }
    }

    private val side = when {
        !answered -> "unknown"
        code == DisconnectCause.REMOTE -> "remote"
        code == DisconnectCause.LOCAL -> "local"
        else -> "unknown"
    }

    private val cause = when (code) {
        DisconnectCause.REMOTE -> "remote"
        DisconnectCause.LOCAL -> "local"
        DisconnectCause.BUSY -> "busy"
        DisconnectCause.CANCELED -> "canceled"
        DisconnectCause.MISSED -> "missed"
        DisconnectCause.REJECTED -> "rejected"
        DisconnectCause.RESTRICTED -> "restricted"
        DisconnectCause.ERROR -> "error"
        DisconnectCause.OTHER -> "other"
        else -> "unknown"
    }

    fun report(result: JSONObject) = result.put("hangupBy", side).put("disconnectCause", cause)
        .put("disconnectCode", code).put("disconnectRequestedBy", requestedBy ?: "none")

    fun summary(state: String, reason: String): String {
        val primary = when {
            side == "remote" -> "对方挂断"
            side == "local" -> "本机挂断"
            code == DisconnectCause.BUSY -> "线路忙"
            code == DisconnectCause.REJECTED -> "通话被拒绝"
            code == DisconnectCause.RESTRICTED -> "通话受限"
            code == DisconnectCause.ERROR -> "系统通话错误"
            state == "user_takeover" || state.contains("check_system_dialer") || state == "dial_uncertain" -> CallRecord.result(state, answered)
            !answered -> "未接通"
            else -> "挂断方不明"
        }
        val request = when (requestedBy) {
            "agent" -> "Agent 请求挂断"
            "app" -> "天上飞请求挂断"
            else -> ""
        }
        val detail = if (state in listOf("ended", "not_connected", "ended_by_agent")) ""
            else CallRecord.result(state, answered)
        return listOf(primary, request, detail, reason).filter { it.isNotBlank() }.distinct().joinToString(" · ")
    }
}
