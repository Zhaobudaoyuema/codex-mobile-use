package com.nami.mobileuse.core

/** 后台显示的纯判定逻辑。任何不确定状态都拒绝，不回退主屏。 */
object BackgroundPolicy {
    const val MAIN_UNKNOWN = -1
    const val MAIN_CLEAR = 0
    const val MAIN_VISIBLE = 1

    private val unsupported = setOf(
        ActionType.UI_HOME,
        ActionType.UI_RECENTS,
        ActionType.UI_NOTIFICATIONS,
        ActionType.UI_QUICK_SETTINGS,
        ActionType.UI_CLIPBOARD_SET,
        ActionType.UI_CLIPBOARD_CLEAR,
    )

    data class Rejection(val code: String, val message: String)

    @Suppress("LongParameterList")
    fun check(
        actionType: String,
        enabled: Boolean,
        helperReady: Boolean,
        displayId: Int?,
        sdkInt: Int,
        keyguardLocked: Boolean,
        accessibilityReady: Boolean = true,
        targetPackage: String? = null,
        mainVisibility: Int = MAIN_UNKNOWN,
        requireDisplay: Boolean = true,
    ): Rejection? {
        if (!enabled) return Rejection(ErrorCode.BACKGROUND_DISABLED, "background mode is disabled by user")
        if (sdkInt < 34) return Rejection(ErrorCode.BACKGROUND_UNAVAILABLE, "background display requires Android 14+")
        if (!accessibilityReady) return Rejection(ErrorCode.ACCESSIBILITY_DISABLED, "accessibility service unavailable")
        if (keyguardLocked) return Rejection(ErrorCode.DEVICE_LOCKED, "background actions are paused while device is locked")
        if (!helperReady) return Rejection(ErrorCode.HELPER_UNAVAILABLE, "ADB shell helper is not connected")
        if (actionType in unsupported) {
            return Rejection(ErrorCode.UNSUPPORTED_BACKGROUND_ACTION, "$actionType is not supported on a background display")
        }
        if (requireDisplay && (displayId == null || displayId <= 0)) {
            return Rejection(ErrorCode.DISPLAY_UNAVAILABLE, "background virtual display is not active; launch an app first")
        }
        if (targetPackage != null) {
            if (targetPackage.isBlank()) {
                return Rejection(ErrorCode.DISPLAY_UNAVAILABLE, "no accessibility window on the requested background display")
            }
            if (mainVisibility != MAIN_CLEAR) {
                val code = if (mainVisibility == MAIN_VISIBLE) ErrorCode.APP_IN_USE_ON_MAIN else ErrorCode.BACKGROUND_UNAVAILABLE
                val message = if (mainVisibility == MAIN_VISIBLE) {
                    "target app is visible on the main display; background actions paused"
                } else {
                    "cannot verify main-display app occupancy"
                }
                return Rejection(code, message)
            }
        }
        return null
    }
}

/** Android 14 可信虚拟屏标志；不提供去掉可信标志的降级路径。 */
object TrustedVirtualDisplayFlags {
    const val PUBLIC = 1 shl 0
    const val OWN_CONTENT_ONLY = 1 shl 3
    const val SUPPORTS_TOUCH = 1 shl 6
    const val ROTATES_WITH_CONTENT = 1 shl 7
    const val DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
    const val TRUSTED = 1 shl 10
    const val OWN_DISPLAY_GROUP = 1 shl 11
    const val ALWAYS_UNLOCKED = 1 shl 12
    const val TOUCH_FEEDBACK_DISABLED = 1 shl 13
    const val OWN_FOCUS = 1 shl 14
    const val STEAL_TOP_FOCUS_DISABLED = 1 shl 16

    fun forAndroid14(): Int = PUBLIC or OWN_CONTENT_ONLY or SUPPORTS_TOUCH or
        ROTATES_WITH_CONTENT or DESTROY_CONTENT_ON_REMOVAL or TRUSTED or
        OWN_DISPLAY_GROUP or ALWAYS_UNLOCKED or TOUCH_FEEDBACK_DISABLED or
        OWN_FOCUS or STEAL_TOP_FOCUS_DISABLED
}
