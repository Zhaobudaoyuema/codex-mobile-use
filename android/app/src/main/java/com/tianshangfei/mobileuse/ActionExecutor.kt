package com.tianshangfei.mobileuse

import com.tianshangfei.mobileuse.background.BackgroundHelperHub
import com.tianshangfei.mobileuse.background.ShellUiAutomation
import com.tianshangfei.mobileuse.core.ActionOps
import com.tianshangfei.mobileuse.core.ErrorCode
import com.tianshangfei.mobileuse.core.ExecuteResult
import com.tianshangfei.mobileuse.core.InputResult

/**
 * 纯后台虚拟屏动作执行器（v0.9.0）：
 * 所有点击、长按、滑动、返回和文本输入全部定向投递给指定虚拟屏 displayId，
 * 不依赖 AccessibilityService，绝不触碰主屏焦点、剪贴板或系统导航。
 */
class ActionExecutor(
    private val hub: BackgroundHelperHub,
    private val displayIdProvider: () -> Int,
) : ActionOps {

    override fun tap(x: Float, y: Float): ExecuteResult = runOnShell { shell, displayId ->
        if (shell.injectTap(displayId, x, y)) ExecuteResult.Completed(changed = true)
        else ExecuteResult.Failed(ErrorCode.EXEC_FAILED, "display-scoped tap injection failed")
    }

    override fun doubleTap(x: Float, y: Float): ExecuteResult = runOnShell { shell, displayId ->
        if (shell.injectDoubleTap(displayId, x, y)) ExecuteResult.Completed(changed = true)
        else ExecuteResult.Failed(ErrorCode.EXEC_FAILED, "display-scoped double_tap injection failed")
    }

    override fun longPress(x: Float, y: Float, durationMs: Long): ExecuteResult = runOnShell { shell, displayId ->
        if (shell.injectLongPress(displayId, x, y, durationMs)) ExecuteResult.Completed(changed = true)
        else ExecuteResult.Failed(ErrorCode.EXEC_FAILED, "display-scoped long press injection failed")
    }

    override fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): ExecuteResult =
        runOnShell { shell, displayId ->
            if (shell.injectSwipe(displayId, startX, startY, endX, endY, durationMs)) {
                ExecuteResult.Completed(changed = true)
            } else {
                ExecuteResult.Failed(ErrorCode.EXEC_FAILED, "display-scoped swipe injection failed")
            }
        }

    override fun inputText(text: String): InputResult {
        val displayId = displayIdProvider()
        if (displayId <= 0) return InputResult.Unknown
        val shell = hub.shellOrNull() ?: return InputResult.Unknown
        val code = runCatching { shell.inputText(displayId, text) }.getOrDefault(ShellUiAutomation.INPUT_UNKNOWN)
        return when (code) {
            ShellUiAutomation.INPUT_VERIFIED -> InputResult.Verified
            ShellUiAutomation.INPUT_REJECTED -> InputResult.Rejected
            else -> InputResult.Unknown
        }
    }

    override fun back(): ExecuteResult = runOnShell { shell, displayId ->
        if (shell.injectBack(displayId)) ExecuteResult.Completed(changed = true)
        else ExecuteResult.Failed(ErrorCode.EXEC_FAILED, "display-scoped BACK injection failed")
    }

    override fun key(keyCode: Int): ExecuteResult = runOnShell { shell, displayId ->
        if (shell.injectKey(displayId, keyCode)) ExecuteResult.Completed(changed = true)
        else ExecuteResult.Failed(ErrorCode.EXEC_FAILED, "display-scoped key injection failed: $keyCode")
    }

    override fun clipboardSet(text: String): ExecuteResult = unsupportedGlobal("clipboard")
    override fun clipboardClear(): ExecuteResult = unsupportedGlobal("clipboard")
    override fun home(): ExecuteResult = unsupportedGlobal("HOME")
    override fun recents(): ExecuteResult = unsupportedGlobal("RECENTS")
    override fun notifications(): ExecuteResult = unsupportedGlobal("NOTIFICATIONS")
    override fun quickSettings(): ExecuteResult = unsupportedGlobal("QUICK_SETTINGS")

    private fun runOnShell(block: (com.tianshangfei.mobileuse.background.IFlyShell, Int) -> ExecuteResult): ExecuteResult {
        val displayId = displayIdProvider()
        if (displayId <= 0) return ExecuteResult.Failed(ErrorCode.DISPLAY_UNAVAILABLE, "target display unavailable")
        val shell = hub.shellOrNull()
            ?: return ExecuteResult.Failed(ErrorCode.HELPER_UNAVAILABLE, "ADB shell helper disconnected")
        return try {
            block(shell, displayId)
        } catch (_: Throwable) {
            ExecuteResult.Failed(ErrorCode.EXEC_FAILED, "shell action failed")
        }
    }

    private fun unsupportedGlobal(name: String): ExecuteResult = ExecuteResult.Failed(
        ErrorCode.UNSUPPORTED_BACKGROUND_ACTION,
        "$name is unavailable on a background display",
    )
}
