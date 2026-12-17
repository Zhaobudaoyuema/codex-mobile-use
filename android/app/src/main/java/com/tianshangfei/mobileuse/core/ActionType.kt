package com.tianshangfei.mobileuse.core

/**
 * 动作协议类型与错误码（与仓库根 protocol/protocol.py 语义一致，作为设备端真源）。
 * 纯 Kotlin，无 Android 依赖，可 JVM 单测。
 */
object ActionType {
    const val CALL_DIAL = "call.dial"
    const val CALL_VOICE = "call.voice"
    const val CALL_STATUS = "call.status"
    const val CALL_END = "call.end"
    val CALLS = setOf(CALL_DIAL, CALL_STATUS, CALL_END, CALL_VOICE)
    const val DEVICE_STATUS = "device.status"
    const val DEVICE_APPS = "device.apps"
    const val DEVICE_DIAGNOSTICS = "device.diagnostics"
    const val APP_LAUNCH = "app.launch"
    const val APP_OPEN_URL = "app.open_url"
    const val APP_TAKE_FROM_MAIN = "app.take_from_main"
    const val APP_HANDOFF_TO_MAIN = "app.handoff_to_main"
    const val DISPLAY_RELEASE = "display.release"
    const val UI_OBSERVE = "ui.observe"
    const val UI_WATCH = "ui.watch"
    const val UI_TAP = "ui.tap"
    const val UI_DOUBLE_TAP = "ui.double_tap"
    const val UI_SWIPE = "ui.swipe"
    const val UI_INPUT = "ui.input"
    const val UI_CLIPBOARD_SET = "ui.clipboard_set"
    const val UI_CLIPBOARD_CLEAR = "ui.clipboard_clear"
    const val UI_LONG_PRESS = "ui.long_press"
    const val UI_BACK = "ui.back"
    const val UI_HOME = "ui.home"
    const val UI_RECENTS = "ui.recents"
    const val UI_NOTIFICATIONS = "ui.notifications"
    const val UI_QUICK_SETTINGS = "ui.quick_settings"
    const val UI_BATCH = "ui.batch"
    const val UI_KEY = "ui.key"
    const val UI_WAIT_FOR = "ui.wait_for"
    const val UI_SCROLL_TO = "ui.scroll_to"

    val ALL = setOf(
        CALL_DIAL, CALL_STATUS, CALL_END, CALL_VOICE, DEVICE_STATUS, DEVICE_APPS, DEVICE_DIAGNOSTICS, APP_LAUNCH, APP_OPEN_URL, APP_TAKE_FROM_MAIN, APP_HANDOFF_TO_MAIN,
        DISPLAY_RELEASE, UI_OBSERVE, UI_WATCH, UI_TAP, UI_DOUBLE_TAP, UI_SWIPE, UI_INPUT,
        UI_CLIPBOARD_SET, UI_CLIPBOARD_CLEAR, UI_LONG_PRESS,
        UI_BACK, UI_HOME, UI_RECENTS, UI_NOTIFICATIONS, UI_QUICK_SETTINGS,
        UI_BATCH, UI_KEY, UI_WAIT_FOR, UI_SCROLL_TO,
    )
    val REQUIRES_SNAPSHOT = setOf(UI_TAP, UI_DOUBLE_TAP, UI_SWIPE, UI_INPUT, UI_LONG_PRESS, UI_BACK)

    fun requiresSnapshot(type: String): Boolean = type in REQUIRES_SNAPSHOT
}

object ErrorCode {
    const val OK = "ok"
    const val TIMEOUT = "timeout"
    const val STALE_REF = "stale_ref"
    const val FLAG_SECURE = "flag_secure"
    const val ACCESSIBILITY_DISABLED = "accessibility_disabled"
    const val NOT_ALLOWED = "not_allowed"
    const val MISSING_SNAPSHOT = "missing_snapshot"
    const val INVALID_ACTION = "invalid_action"
    const val UNKNOWN_ACTION = "unknown_action"
    const val EXEC_FAILED = "exec_failed"
    const val CANCELLED = "cancelled"
    const val INTERNAL = "internal"
    const val BACKGROUND_DISABLED = "background_disabled"
    const val BACKGROUND_UNAVAILABLE = "background_unavailable"
    const val BACKGROUND_ONLY = "background_only"
    const val HELPER_UNAVAILABLE = "helper_unavailable"
    const val DISPLAY_UNAVAILABLE = "display_unavailable"
    const val APP_IN_USE_ON_MAIN = "app_in_use_on_main"
    const val APP_BUSY_ON_OTHER_DISPLAY = "app_busy_on_other_display"
    const val SLOT_OWNED = "slot_owned_by_other_task"
    const val INSTANCE_LIMIT = "app_instance_limit"
    const val INSTANCE_UNAVAILABLE = "app_instance_unavailable"
    const val THERMAL_PAUSED = "thermal_paused"
    const val DISPLAY_POOL_FULL = "display_pool_full"
    const val UNSUPPORTED_BACKGROUND_ACTION = "unsupported_background_action"
    const val DEVICE_LOCKED = "device_locked"
    const val PAUSED = "paused"
    const val SAFETY_BLOCKED = "safety_blocked"
    const val SAFETY_DENIED = "safety_denied"
}
