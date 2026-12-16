package com.tianshangfei.mobileuse.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VerifiedBatchTest {
    private val pkg = "com.taobao.taobao"
    private val goal = "待发货"
    private val step = VerifiedBatch.Step(goal, setOf("我的淘宝"), setOf("我的淘宝", goal))

    private fun button(text: String, x: Int = 400, selected: Boolean = false, y: Int = 140) =
        JSONObject().put("text", text).put("selected", selected).put("clickable", true)
            .put("bounds", JSONObject().put("x1", x-50).put("x2", x+50).put("y1", y-35).put("y2", y+35))

    private fun tree(vararg buttons: JSONObject) = JSONObject().put("package", pkg).put("nodes",
        JSONArray().put(JSONObject().put("children", JSONArray(listOf(button("我的淘宝", 90, true)) + buttons))))

    private fun match(tree: JSONObject) = VerifiedBatch.match(tree, pkg, 810, 1600, step, goal, true)

    @Test fun badgeAndMovingTarget() {
        assertEquals(VerifiedBatch.Point(340, 140), match(tree(button("待发货（9）", 340))).point)
        assertEquals(VerifiedBatch.Point(220, 140), match(tree(button("待发货 99+", 220))).point)
        assertNull(match(tree(button("待发货123"))).point)
        assertNull(match(tree(button("待发货 修改地址"))).point)
    }

    @Test fun rejectAmbiguityAndChallenges() {
        val good = button(goal)
        assertEquals("ambiguous_goal", match(tree(good, button("待发货2", 620))).stop)
        for (el in listOf(button(goal).put("enabled", false), button(goal).put("editable", true),
            button(goal).put("checkable", true), button(goal).put("selected", true), button(goal, 950))) {
            assertNull(match(tree(el)).point)
        }
        for (el in listOf(button("安全验证"), button("[REDACTED]"), button("请输入验证码"),
            button("登录"), button("x").put("isPassword", true))) {
            assertEquals("user_takeover_required", match(tree(good, el)).stop)
        }
        assertNull(match(tree(good).put("package", "other")).point)
        assertNull(match(tree(good).put("truncated", true)).point)
        assertNull(match(tree(good, button("x").put("className", "android.app.Dialog"))).point)
        val overlay = tree(good)
        overlay.getJSONArray("nodes").put(JSONObject())
        assertNull(match(overlay).point)
        assertNull(match(tree(good, button("首页", 620, true))).point)
    }

    @Test fun nestedLabelMustHaveOnlyOneMeaning() {
        val children = JSONArray().put(button("待发货").put("clickable", false))
        val parent = button("").put("children", children)
        assertNotNull(match(tree(parent)).point)
        children.put(button("提交").put("clickable", false))
        assertNull(match(tree(parent)).point)
    }

    @Test fun orderAliasOnlyInRow() {
        val order = VerifiedBatch.Step("全部", setOf("我的"), setOf("全部","我的","待收货","待付款"))
        fun row(y: Int): VerifiedBatch.Point? {
            val data = tree(button("待付款", 150), button("待收货", 350), button("全部", 700, y=y))
            data.getJSONArray("nodes").getJSONObject(0).getJSONArray("children").getJSONObject(0).put("text", "我的")
            return VerifiedBatch.match(data, pkg, 810, 1600, order, "我的订单", true).point
        }
        assertNotNull(row(140))
        assertNull(row(400))
    }

    @Test fun validateEntireRouteBeforeFirstTap() {
        fun s(name: String, selected: String) = JSONObject().put("type","ui.tap").put("targetLabel", name)
            .put("selected", JSONArray().put(selected)).put("visible", JSONArray().put(selected).put(name))
        val first = s("我的淘宝","首页")
        val last = s(goal,"我的淘宝")
        val action = JSONObject().put("verifiedBatch",1).put("display","background").put("guardPackage",pkg)
            .put("guardDisplayId",7).put("snapshotId","snap-42").put("routeGoal",goal)
            .put("steps",JSONArray().put(first).put(last))
        assertEquals(2, VerifiedBatch.parse(action)?.size)
        last.put("type","ui.input")
        assertNull(VerifiedBatch.parse(action))
        last.put("type","ui.tap").put("x",10)
        assertNull(VerifiedBatch.parse(action))
        last.remove("x")
        first.put("visible", JSONArray().put("我的淘宝").put("首页").put("私人字段"))
        assertNull(VerifiedBatch.parse(action))
    }

    @Test fun waitForSameFreshPointTwiceAndNeverRetryTap() {
        var now = 0L
        val taps = mutableListOf<Int>()
        fun run(vararg points: Int, fail: Boolean = false): VerifiedBatch.Outcome {
            var i = 0
            taps.clear()
            return VerifiedBatch.execute(listOf(step, step), {now}, { now += 120 },
                { _, _ -> when (val x = points.getOrNull(i++)) {
                    null -> VerifiedBatch.Match()
                    -1 -> VerifiedBatch.Match(stop = "user_takeover_required")
                    else -> VerifiedBatch.Match(VerifiedBatch.Point(x, 10))
                } }, { taps.add(it.x); !fail })
        }
        assertNull(run(10, 20, 25, 25).stop)
        assertEquals(listOf(10,25), taps)
        assertEquals("plan_mismatch", run(10,20).stop)
        assertEquals(listOf(10), taps)
        assertEquals("user_takeover_required", run(10,20,-1).stop)
        assertEquals(listOf(10), taps)
        assertEquals(0, run(10,20,20, fail=true).completed)
        assertEquals(listOf(10), taps)
    }
}
