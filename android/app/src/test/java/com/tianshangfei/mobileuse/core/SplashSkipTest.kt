package com.tianshangfei.mobileuse.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SplashSkipTest {
    private val skip = SplashSkip("test.shop", 1080, 2200)
    private fun button(label: String) = JSONObject().put("text", label).put("clickable", true).put("enabled", true)
        .put("bounds", JSONObject("""{"x1":860,"x2":1040,"y1":120,"y2":198}"""))
    private fun page(vararg nodes: JSONObject) = JSONObject().put("package", "test.shop").put("truncated", false)
        .put("nodes", JSONArray().put(JSONObject().put("children", JSONArray(nodes.toList()))))

    @Test fun stableCountdownOnlyOnce() {
        assertNull(skip.sample(page(button("跳过 4s"))))
        assertNull(skip.sample(page(button("跳过 4s").put("viewId", "other"))))
        assertNull(skip.sample(page(button("跳过 3s"))))
        assertEquals(860, skip.sample(page(button("2秒跳过")))!!.left)
        repeat(3) { assertNull(skip.sample(page(button("跳过广告")))) }
    }

    @Test fun rejectsAmbiguitySensitiveScreensAndDrift() {
        val ad = button("Skip Ad")
        for (bad in listOf(
            page(ad, ad), page(ad).put("package", "other"), page(ad).put("truncated", true),
            page(ad).put("nodes", JSONArray().put(ad).put(ad)),
            page(ad, button("同意授权")), page(ad, button("登录")), page(ad, button(Redaction.REDACTED)),
            page(ad, button("x").put("editable", true)), page(ad, button("x").put("className", "Dialog")),
            page(button("关闭广告").put("enabled", false)), page(button("跳过广告").put("contentDescription", "下载")),
            page(button("跳过广告").put("bounds", JSONObject("""{"x1":0,"x2":1070,"y1":0,"y2":1950}"""))),
            page(button("跳过")), page(button("跳过 1s")), page(button("跳过新手教程"))
        )) {
            repeat(2) { assertNull(skip.sample(bad)) }
            assertNull(skip.sample(page(ad)))
        }
        assertNotNull(skip.sample(page(ad)))
    }
}
