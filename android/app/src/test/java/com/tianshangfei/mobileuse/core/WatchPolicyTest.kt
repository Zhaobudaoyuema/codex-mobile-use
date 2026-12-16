package com.tianshangfei.mobileuse.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WatchPolicyTest {
    @Test fun watchIsBoundedAndBackgroundOnly() {
        val a = JSONObject().put("type", "ui.watch").put("actionId", "a").put("sessionId","s")
            .put("display","background").put("displaySlot","shop").put("packageName","com.shop")
            .put("mode","changes").put("timeout", 5)
        assertNull(ActionValidator.validate(a))
        assertNull(ActionValidator.validate(a.put("mode","video")))
        for ((k,v) in listOf("mode" to "other", "display" to "foreground", "timeout" to 31,
            "displaySlot" to "../x", "packageName" to "")) {
            assertEquals(ErrorCode.INVALID_ACTION, ActionValidator.validate(JSONObject(a.toString()).put(k,v)))
        }
    }

    @Test fun doNotPushStaticTreesOrPrivateControls() {
        val policy = WatchPolicy(false)
        assertTrue(policy.emit(1))
        repeat(4) { assertFalse(policy.emit(1)) }
        assertTrue(policy.delayMs > 250L)
        assertTrue(policy.emit(2))
        val video = WatchPolicy(true)
        repeat(2) { assertTrue(video.emit(1)) }
        assertTrue(WatchPolicy.blocked(JSONArray()))
        val child = JSONObject().put("text","首页")
        val tree = JSONArray().put(JSONObject().put("children", JSONArray().put(child)))
        assertFalse(WatchPolicy.blocked(tree))
        child.put("text", "输入验证码")
        assertTrue(WatchPolicy.blocked(tree))
        assertTrue(WatchPolicy.blocked(JSONArray().put(Redaction.redactTree(child))))
        child.put("text","").put("isPassword",true)
        assertTrue(WatchPolicy.blocked(tree))
    }
}
