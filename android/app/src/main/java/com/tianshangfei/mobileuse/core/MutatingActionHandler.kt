package com.tianshangfei.mobileuse.core

import org.json.JSONObject

/**
 * 变更类动作(ui.tap/ui.swipe/ui.input/ui.back)的执行内核。
 * 把 MobileAccessibilityService.handleMutating 的完整判定链抽成纯 Kotlin:
 * allowlist → stale_ref → 动作分支分派 → 结果映射,无 Android 依赖,JVM 单测真实走全路径。
 */
class MutatingActionHandler(
    private val executor: ActionOps,
    private val allowlistProvider: () -> PackageAllowlist,
    private val currentPackageProvider: () -> String?,
    private val currentSnapshotIdProvider: () -> String?,
) {

    fun handle(action: JSONObject, type: String): JSONObject {
        // 空 allowlist 表示全开放;非空时仅允许精确匹配的前台 App。
        val pkg = currentPackageProvider() ?: ""
        if (!allowlistProvider().isAllowed(pkg)) {
            return errorResult(action, ErrorCode.NOT_ALLOWED, "package not allowlisted: $pkg")
        }

        // stale_ref:动作绑定的 snapshotId 必须等于最近一次 observe。
        if (ActionType.requiresSnapshot(type)) {
            val snap = action.optString("snapshotId", "")
            val currentSnap = currentSnapshotIdProvider()
            if (currentSnap == null || snap != currentSnap) {
                return errorResult(action, ErrorCode.STALE_REF, "node reference stale; re-observe")
            }
        }

        val exec = dispatch(type, action)
            ?: return errorResult(action, ErrorCode.UNKNOWN_ACTION, "unknown action: $type")

        return when (exec) {
            is ExecuteResult.Completed -> {
                val ok = JSONObject().put("status", ErrorCode.OK).put("result", JSONObject())
                ok.put(
                    "result",
                    JSONObject().put("changed", exec.changed).put("foregroundPackage", currentPackageProvider()),
                )
                ok
            }
            is ExecuteResult.Cancelled -> errorResult(action, ErrorCode.CANCELLED, "gesture cancelled")
            is ExecuteResult.Failed -> errorResult(action, ErrorCode.EXEC_FAILED, exec.message)
        }
    }

    /** 动作类型 → 执行器调用的分派判定;null 表示未知动作(上层据此返回 unknown_action)。 */
    private fun dispatch(type: String, action: JSONObject): ExecuteResult? {
        return when (type) {
            ActionType.UI_TAP -> executor.tap(
                action.optDouble("x").toFloat(),
                action.optDouble("y").toFloat(),
            )
            ActionType.UI_DOUBLE_TAP -> executor.doubleTap(
                action.optDouble("x").toFloat(),
                action.optDouble("y").toFloat(),
            )
            ActionType.UI_LONG_PRESS -> executor.longPress(
                action.optDouble("x").toFloat(),
                action.optDouble("y").toFloat(),
                action.optLong("durationMs", 800),
            )
            ActionType.UI_SWIPE -> executor.swipe(
                action.optDouble("startX").toFloat(),
                action.optDouble("startY").toFloat(),
                action.optDouble("endX").toFloat(),
                action.optDouble("endY").toFloat(),
                action.optLong("durationMs", 300),
            )
            ActionType.UI_INPUT -> {
                val clear = action.optBoolean("clear", false)
                val text = action.optString("text", "")
                val submit = action.optBoolean("submit", false)
                if (clear) {
                    val clearRes = mapInput(executor.inputText(""))
                    if (clearRes !is ExecuteResult.Completed) return clearRes
                }
                val inputRes = if (clear && text.isEmpty()) {
                    ExecuteResult.Completed(changed = true)
                } else {
                    mapInput(executor.inputText(text))
                }
                if (inputRes is ExecuteResult.Completed && submit) {
                    executor.key(KEYCODE_ENTER)
                } else {
                    inputRes
                }
            }
            ActionType.UI_KEY -> {
                val code = resolveKeyCode(action)
                if (code <= 0) ExecuteResult.Failed(ErrorCode.INVALID_ACTION, "unsupported key")
                else executor.key(code)
            }
            ActionType.UI_CLIPBOARD_SET -> executor.clipboardSet(action.optString("text", ""))
            ActionType.UI_CLIPBOARD_CLEAR -> executor.clipboardClear()
            ActionType.UI_BACK -> executor.back()
            ActionType.UI_HOME -> executor.home()
            ActionType.UI_RECENTS -> executor.recents()
            ActionType.UI_NOTIFICATIONS -> executor.notifications()
            ActionType.UI_QUICK_SETTINGS -> executor.quickSettings()
            else -> null
        }
    }

    /** ui.input 三态映射:Verified → 成功;Rejected/Unknown → exec_failed,不伪报成功。 */
    private fun mapInput(result: InputResult): ExecuteResult {
        return when (result) {
            InputResult.Verified -> ExecuteResult.Completed(changed = true)
            InputResult.Rejected -> ExecuteResult.Failed(
                ErrorCode.EXEC_FAILED,
                "ACTION_SET_TEXT rejected by focused node",
            )
            InputResult.Unknown -> ExecuteResult.Failed(
                ErrorCode.EXEC_FAILED,
                "no focused editable node; use clipboard paste fallback",
            )
        }
    }

    private fun errorResult(action: JSONObject, code: String, message: String): JSONObject {
        val obj = JSONObject()
        obj.put("status", "error")
        obj.put("error", JSONObject().put("code", code).put("message", message))
        obj.put("actionId", action.optString("actionId"))
        return obj
    }

    companion object {
        const val KEYCODE_ENTER = 66
        const val KEYCODE_DEL = 67
        const val KEYCODE_TAB = 61
        const val KEYCODE_ESCAPE = 111
        const val KEYCODE_SEARCH = 84
        const val KEYCODE_BACK = 4

        fun resolveKeyCode(action: JSONObject): Int {
            val explicit = action.optInt("keyCode", -1)
            if (explicit > 0) return explicit
            return when (action.optString("key", "").trim().lowercase()) {
                "enter", "return" -> KEYCODE_ENTER
                "delete", "backspace", "del" -> KEYCODE_DEL
                "tab" -> KEYCODE_TAB
                "escape", "esc" -> KEYCODE_ESCAPE
                "search" -> KEYCODE_SEARCH
                "back" -> KEYCODE_BACK
                else -> -1
            }
        }
    }
}
