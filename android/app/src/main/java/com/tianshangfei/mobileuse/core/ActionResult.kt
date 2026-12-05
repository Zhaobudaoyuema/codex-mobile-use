package com.tianshangfei.mobileuse.core

/**
 * 单步动作执行结果(设备端 ActionExecutor 与纯 Kotlin 分派共享)。
 */
sealed class ExecuteResult {
    data class Completed(val changed: Boolean) : ExecuteResult()
    object Cancelled : ExecuteResult()
    data class Failed(val code: String, val message: String) : ExecuteResult()
}

/**
 * ui.input 底层三态。无受控 IME 时 Unknown 明确失败(不伪报成功)。
 */
sealed class InputResult {
    object Verified : InputResult()
    object Rejected : InputResult()
    object Unknown : InputResult()
}

/**
 * 动作执行器底层接口。抽象掉 Android 手势/节点 API,让动作分支判定可 JVM 单测。
 * ActionExecutor 实现本接口;JVM 测试用 fake 实现底层动作、真实走分支判定。
 */
interface ActionOps {
    fun tap(x: Float, y: Float): ExecuteResult
    fun doubleTap(x: Float, y: Float): ExecuteResult = ExecuteResult.Failed(ErrorCode.EXEC_FAILED, "double_tap not supported")
    fun longPress(x: Float, y: Float, durationMs: Long): ExecuteResult
    fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): ExecuteResult
    fun inputText(text: String): InputResult
    fun clipboardSet(text: String): ExecuteResult
    fun clipboardClear(): ExecuteResult
    fun back(): ExecuteResult
    fun key(keyCode: Int): ExecuteResult = ExecuteResult.Failed(ErrorCode.EXEC_FAILED, "key not supported")
    fun home(): ExecuteResult
    fun recents(): ExecuteResult
    fun notifications(): ExecuteResult
    fun quickSettings(): ExecuteResult
}
