package com.nami.mobileuse.core

import org.json.JSONObject

/**
 * 动作校验(设备端第一道防线)。返回错误码或 null(合法)。
 * 与 protocol/protocol.py 的 validate_action 语义一致。
 */
object ActionValidator {

    fun validate(action: JSONObject): String? {
        val type = action.optString("type", "")
        if (type.isEmpty()) return ErrorCode.INVALID_ACTION
        if (type !in ActionType.ALL) return ErrorCode.UNKNOWN_ACTION

        val actionId = action.optString("actionId", "")
        if (actionId.isEmpty() || actionId.length > 128) return ErrorCode.INVALID_ACTION

        val sessionId = action.optString("sessionId", "")
        if (sessionId.isEmpty() || sessionId.length > 128) return ErrorCode.INVALID_ACTION

        val timeout = action.optDouble("timeout", -1.0)
        if (timeout < 1.0 || timeout > 600.0) return ErrorCode.INVALID_ACTION

        if (ActionType.requiresSnapshot(type)) {
            if (action.optString("snapshotId", "").isEmpty()) return ErrorCode.MISSING_SNAPSHOT
        }

        return when (type) {
            ActionType.APP_LAUNCH -> {
                val packageName = action.optString("packageName", "")
                if (packageName.isBlank() || packageName.length > 255) ErrorCode.INVALID_ACTION else null
            }
            ActionType.UI_OBSERVE -> {
                if (action.has("includeScreenshot") && action.opt("includeScreenshot") !is Boolean) {
                    ErrorCode.INVALID_ACTION
                } else null
            }
            ActionType.UI_TAP -> {
                if (!action.has("x") || !action.has("y")) ErrorCode.INVALID_ACTION else null
            }
            ActionType.UI_SWIPE -> {
                for (k in listOf("startX", "startY", "endX", "endY")) {
                    if (!action.has(k)) return ErrorCode.INVALID_ACTION
                }
                null
            }
            ActionType.UI_INPUT -> {
                if (!action.has("text")) return ErrorCode.INVALID_ACTION
                if (action.optString("text", "").length > 10000) ErrorCode.INVALID_ACTION else null
            }
            else -> null
        }
    }
}
