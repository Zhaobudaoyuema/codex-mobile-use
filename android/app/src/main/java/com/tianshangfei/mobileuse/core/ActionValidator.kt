package com.tianshangfei.mobileuse.core

import org.json.JSONObject

/**
 * 动作校验（设备端第一道防线）。返回错误码或 null（合法）。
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

        if (action.has("display") && action.opt("display") !is String) return ErrorCode.INVALID_ACTION
        val display = action.optString("display", DisplayMode.BACKGROUND.wireValue)
        if (display != "foreground" && display != "background") return ErrorCode.INVALID_ACTION

        if (ActionType.requiresSnapshot(type)) {
            if (action.optString("snapshotId", "").isEmpty()) return ErrorCode.MISSING_SNAPSHOT
        }

        if (type in ActionType.CALLS) {
            if (action.opt("taskKey") !is String || !Regex("[0-9a-f]{32}").matches(action.getString("taskKey"))) {
                return ErrorCode.INVALID_ACTION
            }
            if (type != ActionType.CALL_DIAL && action.has("firstSentence"))
                return ErrorCode.INVALID_ACTION
            if (!CallPolicy.validVoice(action)) return ErrorCode.INVALID_ACTION
            if (type == ActionType.CALL_DIAL && !CallPolicy.valid(action)) return ErrorCode.INVALID_ACTION
        }
        return when (type) {
            ActionType.APP_LAUNCH -> {
                val packageName = action.optString("packageName", "")
                if (packageName.isBlank() || packageName.length > 255) ErrorCode.INVALID_ACTION else null
            }
            ActionType.APP_OPEN_URL -> {
                val url = action.optString("url", "")
                if (url.isBlank() || url.length > 2048 || !url.contains("://")) ErrorCode.INVALID_ACTION else null
            }
            ActionType.APP_HANDOFF_TO_MAIN -> {
                if (action.has("packageName") && action.opt("packageName") !is String) {
                    ErrorCode.INVALID_ACTION
                } else null
            }
            ActionType.UI_WATCH -> {
                if (action.opt("display") != "background" || action.opt("timeout") !is Int || timeout > 30 ||
                    action.optString("mode") !in setOf("changes", "video") ||
                    !Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+").matches(action.optString("packageName")) ||
                    !Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,31}").matches(action.optString("displaySlot"))
                ) ErrorCode.INVALID_ACTION else null
            }
            ActionType.UI_OBSERVE -> {
                if (action.has("includeScreenshot") && action.opt("includeScreenshot") !is Boolean) {
                    ErrorCode.INVALID_ACTION
                } else null
            }
            ActionType.UI_TAP, ActionType.UI_DOUBLE_TAP -> {
                if (action.opt("x") !is Number || action.opt("y") !is Number) ErrorCode.INVALID_ACTION else null
            }
            ActionType.UI_LONG_PRESS -> {
                val duration = action.opt("durationMs") ?: 800
                if (action.opt("x") !is Number || action.opt("y") !is Number ||
                    duration !is Int && duration !is Long || (duration as Number).toLong() !in 500..2000
                ) ErrorCode.INVALID_ACTION else null
            }
            ActionType.UI_SWIPE -> {
                for (k in listOf("startX", "startY", "endX", "endY")) {
                    if (action.opt(k) !is Number) return ErrorCode.INVALID_ACTION
                }
                null
            }
            ActionType.UI_INPUT, ActionType.UI_CLIPBOARD_SET -> {
                if (action.opt("text") !is String) return ErrorCode.INVALID_ACTION
                if (action.optString("text", "").length > 10000) ErrorCode.INVALID_ACTION else null
            }
            ActionType.UI_BATCH -> {
                val steps = action.optJSONArray("steps")
                if (steps == null || steps.length() !in 1..8) ErrorCode.INVALID_ACTION else null
            }
            ActionType.UI_KEY -> {
                val keyCode = action.optInt("keyCode", -1)
                val key = action.optString("key", "")
                if (keyCode <= 0 && key.isBlank()) ErrorCode.INVALID_ACTION else null
            }
            ActionType.UI_WAIT_FOR, ActionType.UI_SCROLL_TO -> {
                val hasMatcher = action.optString("matchText", "").isNotBlank() ||
                    action.optString("matchDesc", "").isNotBlank() ||
                    action.optString("matchViewId", "").isNotBlank()
                if (!hasMatcher) ErrorCode.INVALID_ACTION else null
            }
            else -> null
        }
    }
}
