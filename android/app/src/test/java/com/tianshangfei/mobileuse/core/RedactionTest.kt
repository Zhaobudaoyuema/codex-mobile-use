package com.tianshangfei.mobileuse.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactionTest {

    @Test
    fun passwordNodeRedactsTextAndDesc() {
        val tree = JSONObject()
            .put("text", "root")
            .put("children", org.json.JSONArray())
        val child = JSONObject()
            .put("className", "EditText")
            .put("isPassword", true)
            .put("text", "hunter2")
            .put("hint", "enter password")
            .put("viewId", "com.x:id/pwd")
            .put("children", org.json.JSONArray().put(JSONObject().put("text", "SECRET_")))
        tree.getJSONArray("children").put(child)

        val out = Redaction.redactTree(tree)
        val outChild = out.getJSONArray("children").getJSONObject(0)
        assertEquals("[REDACTED]", outChild.getString("text"))
        assertEquals("[REDACTED]", outChild.getString("hint"))
        assertEquals("[REDACTED]", outChild.getJSONArray("children").getJSONObject(0).getString("text"))
        // 定位字段保留
        assertEquals("com.x:id/pwd", outChild.getString("viewId"))
    }

    @Test
    fun otpKeywordRedacts() {
        val tree = JSONObject()
            .put("text", "root")
            .put("children", org.json.JSONArray().put(
                JSONObject().put("text", "短信验证码:128888").put("children", org.json.JSONArray()),
            ))
        val out = Redaction.redactTree(tree)
        assertEquals(
            "[REDACTED]",
            out.getJSONArray("children").getJSONObject(0).getString("text"),
        )
    }

    @Test
    fun nonSensitiveUntouched() {
        val tree = JSONObject()
            .put("text", "root")
            .put("children", org.json.JSONArray().put(
                JSONObject().put("text", "首页").put("className", "TextView").put("children", org.json.JSONArray()),
            ))
        val out = Redaction.redactTree(tree)
        assertEquals("首页", out.getJSONArray("children").getJSONObject(0).getString("text"))
    }

    @Test
    fun originalNotMutated() {
        val child = JSONObject().put("text", "hunter2").put("isPassword", true).put("children", org.json.JSONArray())
        val tree = JSONObject().put("text", "root").put("children", org.json.JSONArray().put(child))
        Redaction.redactTree(tree)
        assertTrue("原始树不应被就地修改", tree.getJSONArray("children").getJSONObject(0).getString("text") == "hunter2")
    }
}