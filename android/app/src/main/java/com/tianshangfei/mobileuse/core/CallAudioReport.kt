package com.tianshangfei.mobileuse.core

import org.json.JSONObject

/** A route advertised at idle is only a candidate. Missing observations stay unknown. */
internal object CallAudioReport {
    private fun status(value: Boolean?) = when (value) {
        true -> "是"
        false -> "否"
        null -> "未知"
    }

    fun render(sdk: Int, voice: Boolean?, sim: Boolean?, dialer: Boolean?, probe: JSONObject?): String {
        val helper = probe?.takeIf { it.opt("uid") == 2000 }
        fun observed(key: String) = helper?.opt(key) as? Boolean
        val direct = listOf("RECORD_AUDIO", "CAPTURE_AUDIO_OUTPUT", "MODIFY_PHONE_STATE", "MODIFY_AUDIO_SETTINGS")
        val missing = direct.filter { observed(it) == false }
        val directState = when {
            missing.isNotEmpty() -> "缺少助手权限"
            observed("rx") == false || observed("tx") == false -> "未发现完整通道"
            direct.all { observed(it) == true } && observed("rx") == true && observed("tx") == true -> "具备初步条件"
            else -> "待确认"
        }
        val redirectState = when {
            sdk < 33 -> "需 Android 13 及以上"
            observed("MODIFY_AUDIO_SETTINGS") == false || observed("CALL_AUDIO_INTERCEPTION") == false -> "缺少助手权限"
            observed("policy") == false -> "系统策略不支持"
            observed("policy") == true && observed("MODIFY_AUDIO_SETTINGS") == true &&
                observed("CALL_AUDIO_INTERCEPTION") == true -> "具备初步条件"
            else -> "待确认"
        }
        return buildString {
            appendLine("语音通话能力  ${status(voice)}    SIM 就绪  ${status(sim)}")
            appendLine("默认拨号应用  ${status(dialer)}")
            appendLine()
            if (helper == null) {
                appendLine("未取得后台助手的检测结果。请在无线调试设置中重连后再测。")
            } else {
                appendLine("直连 · $directState")
                appendLine("电话下行  ${status(observed("rx"))}    电话上行  ${status(observed("tx"))}")
                if (missing.isNotEmpty()) appendLine("缺少 " + missing.joinToString("、"))
                if (direct.any { observed(it) == null }) appendLine("部分权限无法查询")
                appendLine()
                appendLine("系统重定向 · $redirectState")
                if (sdk >= 33) {
                    appendLine("转接权限  ${status(observed("CALL_AUDIO_INTERCEPTION"))}    策略允许  ${status(observed("policy"))}")
                }
            }
            appendLine()
            append("未拨号、未录音。部分机型接通后才显示电话通道，双向声音仍需通话实测。")
        }
    }
}
