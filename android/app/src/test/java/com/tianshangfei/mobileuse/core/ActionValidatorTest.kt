package com.tianshangfei.mobileuse.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActionValidatorTest {

    private fun action(type: String, vararg extra: Pair<String, Any>): JSONObject {
        val obj = JSONObject()
            .put("type", type)
            .put("actionId", "act-1")
            .put("sessionId", "sess-1")
            .put("timeout", 10.0)
        for ((k, v) in extra) obj.put(k, v)
        return obj
    }

    @Test
    fun observeIsValid() {
        assertNull(ActionValidator.validate(action(ActionType.UI_OBSERVE)))
        assertNull(ActionValidator.validate(action(ActionType.UI_OBSERVE, "includeScreenshot" to false)))
    }

    @Test
    fun appsLaunchAndSystemActionsAreValid() {
        assertNull(ActionValidator.validate(action(ActionType.DEVICE_APPS)))
        assertNull(ActionValidator.validate(action(ActionType.APP_LAUNCH, "packageName" to "com.tencent.mm")))
        assertEquals(ErrorCode.INVALID_ACTION, ActionValidator.validate(action(ActionType.APP_LAUNCH)))
        assertNull(ActionValidator.validate(action(ActionType.UI_HOME)))
        assertNull(ActionValidator.validate(action(ActionType.UI_RECENTS)))
        assertNull(ActionValidator.validate(action(ActionType.UI_NOTIFICATIONS)))
        assertNull(ActionValidator.validate(action(ActionType.UI_QUICK_SETTINGS)))
    }

    @Test
    fun tapRequiresSnapshot() {
        assertEquals(
            ErrorCode.MISSING_SNAPSHOT,
            ActionValidator.validate(action(ActionType.UI_TAP, "x" to 10, "y" to 20)),
        )
        assertNull(
            ActionValidator.validate(action(ActionType.UI_TAP, "x" to 10, "y" to 20, "snapshotId" to "s")),
        )
    }

    @Test
    fun tapRequiresCoords() {
        assertEquals(
            ErrorCode.INVALID_ACTION,
            ActionValidator.validate(action(ActionType.UI_TAP, "snapshotId" to "s")),
        )
    }

    @Test
    fun displayTargetIsOptionalAndStrict() {
        assertNull(ActionValidator.validate(action(ActionType.UI_OBSERVE)))
        assertNull(ActionValidator.validate(action(ActionType.UI_OBSERVE, "display" to "background")))
        assertEquals(
            ErrorCode.INVALID_ACTION,
            ActionValidator.validate(action(ActionType.UI_OBSERVE, "display" to "main")),
        )
        for (value in listOf(JSONObject.NULL, false, 0)) {
            assertEquals(
                ErrorCode.INVALID_ACTION,
                ActionValidator.validate(action(ActionType.UI_OBSERVE, "display" to value)),
            )
        }
    }

    @Test
    fun unknownActionRejected() {
        assertEquals(
            ErrorCode.UNKNOWN_ACTION,
            ActionValidator.validate(action("ui.launch")),
        )
    }

    @Test
    fun timeoutOutOfRangeRejected() {
        assertEquals(
            ErrorCode.INVALID_ACTION,
            ActionValidator.validate(action(ActionType.DEVICE_STATUS, "timeout" to 0.5)),
        )
    }

    @Test
    fun inputTooLongRejected() {
        assertEquals(
            ErrorCode.INVALID_ACTION,
            ActionValidator.validate(
                action(ActionType.UI_INPUT, "text" to "x".repeat(10001), "snapshotId" to "s"),
            ),
        )
    }

    @Test
    fun clipboardAndLongPressValidation() {
        assertNull(ActionValidator.validate(action(ActionType.UI_CLIPBOARD_SET, "text" to "中文，标点。")))
        assertNull(ActionValidator.validate(action(ActionType.UI_CLIPBOARD_CLEAR)))
        assertEquals(ErrorCode.INVALID_ACTION, ActionValidator.validate(action(ActionType.UI_CLIPBOARD_SET)))
        assertEquals(ErrorCode.INVALID_ACTION, ActionValidator.validate(action(ActionType.UI_CLIPBOARD_SET, "text" to "x".repeat(10001))))
        assertEquals(ErrorCode.MISSING_SNAPSHOT, ActionValidator.validate(action(ActionType.UI_LONG_PRESS, "x" to 1, "y" to 2)))
        assertNull(ActionValidator.validate(action(ActionType.UI_LONG_PRESS, "x" to 1, "y" to 2, "snapshotId" to "s")))
        assertEquals(ErrorCode.INVALID_ACTION, ActionValidator.validate(action(ActionType.UI_LONG_PRESS, "x" to 1, "y" to 2, "durationMs" to 2001, "snapshotId" to "s")))
    }

    @Test
    fun missingActionIdRejected() {
        val obj = JSONObject().put("type", ActionType.DEVICE_STATUS).put("sessionId", "s").put("timeout", 10.0)
        assertEquals(ErrorCode.INVALID_ACTION, ActionValidator.validate(obj))
    }
}
