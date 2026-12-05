package com.tianshangfei.mobileuse.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MutatingActionHandler 集成测试:真实经过 handleMutating 的完整判定链
 * (allowlist → stale_ref → 动作分支分派 → 结果映射),非 mock 往返。
 * 重点覆盖 ui.input 的 InputResult 三态映射,捕获「缺 UI_INPUT 分支导致 unknown_action」类断线。
 */
class MutatingActionHandlerTest {

    private fun action(
        type: String,
        vararg extra: Pair<String, Any>,
        snapshotId: String? = "snap-1",
    ): JSONObject {
        val obj = JSONObject()
            .put("type", type)
            .put("actionId", "act-1")
            .put("sessionId", "sess-1")
            .put("timeout", 10.0)
        if (snapshotId != null) obj.put("snapshotId", snapshotId)
        for ((k, v) in extra) obj.put(k, v)
        return obj
    }

    private fun handler(
        executor: ActionOps,
        allowed: Set<String> = setOf("com.foo"),
        currentPkg: String? = "com.foo",
        currentSnap: String? = "snap-1",
    ) = MutatingActionHandler(
        executor = executor,
        allowlistProvider = { PackageAllowlist(allowed) },
        currentPackageProvider = { currentPkg },
        currentSnapshotIdProvider = { currentSnap },
    )

    private fun errorCode(result: JSONObject): String =
        result.getJSONObject("error").getString("code")

    private class FakeOps : ActionOps {
        var inputResult: InputResult = InputResult.Verified
        var lastText: String? = null
        var lastLongPress: Long? = null
        var clipboardSetCount = 0
        var clipboardClearCount = 0
        override fun tap(x: Float, y: Float) = ExecuteResult.Completed(true)
        override fun longPress(x: Float, y: Float, durationMs: Long): ExecuteResult {
            lastLongPress = durationMs
            return ExecuteResult.Completed(true)
        }
        override fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long) =
            ExecuteResult.Completed(true)
        override fun clipboardSet(text: String): ExecuteResult {
            clipboardSetCount++
            lastText = text
            return ExecuteResult.Completed(true)
        }
        override fun clipboardClear(): ExecuteResult {
            clipboardClearCount++
            return ExecuteResult.Completed(true)
        }
        override fun inputText(text: String): InputResult {
            lastText = text
            return inputResult
        }
        override fun back() = ExecuteResult.Completed(true)
        override fun home() = ExecuteResult.Completed(true)
        override fun recents() = ExecuteResult.Completed(true)
        override fun notifications() = ExecuteResult.Completed(true)
        override fun quickSettings() = ExecuteResult.Completed(true)
    }

    // --- ui.input 三态映射(缺陷核心) ---

    @Test
    fun inputVerifiedMapsToSuccess() {
        val ops = FakeOps().apply { inputResult = InputResult.Verified }
        val result = handler(ops).handle(action(ActionType.UI_INPUT, "text" to "hello"), ActionType.UI_INPUT)

        assertEquals(ErrorCode.OK, result.getString("status"))
        assertTrue(result.getJSONObject("result").getBoolean("changed"))
        assertEquals("hello", ops.lastText)
    }

    @Test
    fun inputRejectedMapsToExecFailed() {
        val ops = FakeOps().apply { inputResult = InputResult.Rejected }
        val result = handler(ops).handle(action(ActionType.UI_INPUT, "text" to "hello"), ActionType.UI_INPUT)

        assertEquals("error", result.getString("status"))
        assertEquals(ErrorCode.EXEC_FAILED, errorCode(result))
    }

    @Test
    fun inputUnknownMapsToExecFailedNotFakeSuccess() {
        val ops = FakeOps().apply { inputResult = InputResult.Unknown }
        val result = handler(ops).handle(action(ActionType.UI_INPUT, "text" to "hello"), ActionType.UI_INPUT)

        assertEquals("error", result.getString("status"))
        assertEquals(ErrorCode.EXEC_FAILED, errorCode(result))
        // 不得伪报成功
        assertTrue(result.getString("status") != ErrorCode.OK)
        // 可诊断 reason
        assertTrue(result.getJSONObject("error").getString("message").isNotBlank())
    }

    // --- 其余分支不受重构影响 ---

    @Test
    fun tapDispatches() {
        val result = handler(FakeOps()).handle(
            action(ActionType.UI_TAP, "x" to 10.0, "y" to 20.0),
            ActionType.UI_TAP,
        )
        assertEquals(ErrorCode.OK, result.getString("status"))
    }

    @Test
    fun systemNavigationDispatchesWithoutSnapshot() {
        for (type in listOf(
            ActionType.UI_HOME,
            ActionType.UI_RECENTS,
            ActionType.UI_NOTIFICATIONS,
            ActionType.UI_QUICK_SETTINGS,
        )) {
            val result = handler(FakeOps()).handle(action(type, snapshotId = null), type)
            assertEquals(ErrorCode.OK, result.getString("status"))
        }
    }

    @Test
    fun unknownActionStillRejected() {
        val result = handler(FakeOps()).handle(action("ui.launch"), "ui.launch")
        assertEquals(ErrorCode.UNKNOWN_ACTION, errorCode(result))
    }

    @Test
    fun notAllowedRejectedBeforeDispatch() {
        val result = handler(FakeOps(), allowed = setOf("com.other"))
            .handle(action(ActionType.UI_TAP, "x" to 10.0, "y" to 20.0), ActionType.UI_TAP)
        assertEquals(ErrorCode.NOT_ALLOWED, errorCode(result))
    }

    @Test
    fun staleRefRejectedBeforeDispatch() {
        val result = handler(FakeOps(), currentSnap = "snap-2")
            .handle(action(ActionType.UI_INPUT, "text" to "hello"), ActionType.UI_INPUT)
        assertEquals(ErrorCode.STALE_REF, errorCode(result))
    }

    @Test
    fun longPressDispatchesAndRejectsStaleSnapshot() {
        val ops = FakeOps()
        val request = action(ActionType.UI_LONG_PRESS, "x" to 50, "y" to 80, "durationMs" to 850)
        assertEquals(ErrorCode.STALE_REF, errorCode(handler(ops, currentSnap = "snap-2").handle(request, ActionType.UI_LONG_PRESS)))
        assertEquals(null, ops.lastLongPress)
        assertEquals(ErrorCode.OK, handler(ops).handle(request, ActionType.UI_LONG_PRESS).getString("status"))
        assertEquals(850L, ops.lastLongPress)
    }

    @Test
    fun clipboardActionsRespectAllowlistAndNeverEchoText() {
        val ops = FakeOps()
        val secret = "敏感中文，标点！123"
        val request = action(ActionType.UI_CLIPBOARD_SET, "text" to secret, snapshotId = null)
        val denied = handler(ops, allowed = setOf("com.other")).handle(request, ActionType.UI_CLIPBOARD_SET)
        assertEquals(ErrorCode.NOT_ALLOWED, errorCode(denied))
        assertEquals(0, ops.clipboardSetCount)
        val accepted = handler(ops).handle(request, ActionType.UI_CLIPBOARD_SET)
        assertEquals(ErrorCode.OK, accepted.getString("status"))
        assertEquals(secret, ops.lastText)
        assertTrue(!accepted.toString().contains(secret))
        val cleared = handler(ops).handle(action(ActionType.UI_CLIPBOARD_CLEAR, snapshotId = null), ActionType.UI_CLIPBOARD_CLEAR)
        assertEquals(ErrorCode.OK, cleared.getString("status"))
        assertEquals(1, ops.clipboardClearCount)
    }
}
