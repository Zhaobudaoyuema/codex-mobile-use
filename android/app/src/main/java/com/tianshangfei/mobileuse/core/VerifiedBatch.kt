package com.tianshangfei.mobileuse.core

import org.json.JSONArray
import org.json.JSONObject

/** A signed, navigation-only ui.batch. Never reuse old coordinates or substring matching. */
object VerifiedBatch {
    private val labels = """
        首页 我的 我的淘宝 我的美团 我的京东 我的携程 个人中心 个人主页 我 主页 我的订单 订单
        全部订单 订单详情 全部 待付款 待支付 待发货 待收货 待评价 已完成 已取消 物流 物流详情
        购物车 店铺 商品 详情 商品详情 配料表 商品参数 规格 参数 图文详情 图文介绍 价格
        搜索框 搜索栏 搜索结果 筛选 综合 销量 排序 分类 推荐 附近 收藏 足迹 历史记录
        外卖 美食 酒店 地图 路线 机票 火车票 出行 行程 日期 城市列表 查看更多
        Home Orders Cart Me Profile Details
    """.trim().split(Regex("\\s+")).toSet()
    private val badge = Regex("""(待付款|待支付|待发货|待收货|待评价|购物车|我的订单)\s*(?:[0-9]{1,2}\+?|\(\s*[0-9]{1,2}\+?\s*\)|（\s*[0-9]{1,2}\+?\s*）)""")
    private val challenge = Regex("登录|安全验证|滑块|完成验证|将满足描述的所有图片|验证身份|指纹|人脸|验证码|支付密码|确认支付|提交订单|确认下单")
    private val dialog = Regex("Dialog|PopupWindow|BottomSheet", RegexOption.IGNORE_CASE)

    data class Step(val label: String, val selected: Set<String>, val visible: Set<String>)
    data class Point(val x: Int, val y: Int)
    data class Match(val point: Point? = null, val stop: String? = null)
    data class Outcome(val completed: Int, val stop: String? = null)

    /** Only poll for the expected next control. A tap is never retried. */
    fun execute(
        steps: List<Step>, now: () -> Long, pause: () -> Unit,
        inspect: (Step, Boolean) -> Match, tap: (Point) -> Boolean,
    ): Outcome {
        for ((index, step) in steps.withIndex()) {
            val deadline = now() + 2600
            var previous: Point? = null
            while (true) {
                val match = inspect(step, index == steps.lastIndex)
                if (match.stop != null) return Outcome(index, match.stop)
                if (now() >= deadline) return Outcome(index, "plan_mismatch")
                val point = match.point
                // The first page was just checked by the CLI. Later pages must settle.
                if (point != null && (index == 0 || previous == point)) {
                    if (!tap(point)) return Outcome(index, "tap_unconfirmed")
                    break
                }
                if (index == 0) return Outcome(0, "plan_mismatch")
                previous = point
                pause()
            }
        }
        return Outcome(steps.size)
    }

    private fun names(values: JSONArray?): Set<String>? {
        if (values == null || values.length() > labels.size) return null
        val out = mutableSetOf<String>()
        for (i in 0 until values.length()) {
            val name = values.opt(i) as? String ?: return null
            if (name !in labels || !out.add(name)) return null
        }
        return out
    }

    fun parse(action: JSONObject): List<Step>? {
        val steps = action.optJSONArray("steps") ?: return null
        val goal = action.optString("routeGoal")
        if (action.opt("verifiedBatch") != 1 || action.opt("display") != "background" ||
            action.opt("guardDisplayId") !is Int || action.optInt("guardDisplayId") <= 0 ||
            !action.optString("snapshotId").startsWith("snap-") || action.optString("guardPackage").isBlank() ||
            goal !in labels || steps.length() !in 2..8) return null
        val route = mutableListOf<Step>()
        for (i in 0 until steps.length()) {
            val s = steps.optJSONObject(i) ?: return null
            val label = s.optString("targetLabel")
            val selected = names(s.optJSONArray("selected")) ?: return null
            val visible = names(s.optJSONArray("visible")) ?: return null
            if (s.length() != 4 || s.opt("type") != ActionType.UI_TAP || label !in visible ||
                !visible.containsAll(selected) || label in selected || route.any { it.label == label } ||
                (i < steps.length() - 1 && (goal in visible || selected.isEmpty() && visible.size < 3))) return null
            route.add(Step(label, selected, visible))
        }
        if (route.last().label != goal && !(action.optString("guardPackage") == "com.jingdong.app.mall" &&
                goal in setOf("我的订单", "全部订单", "订单") && route.last().label == "全部" &&
                "我的" in route.last().selected && goal !in route.last().visible)) return null
        return route
    }

    private fun normalize(value: String): String? {
        val text = value.trim()
        return if (text in labels) text else badge.matchEntire(text)?.groupValues?.get(1)
    }

    private val counter = Regex("[0-9]{1,2}\\+?")

    private fun unambiguous(button: JSONObject, name: String, child: Boolean = false): Boolean {
        if (!button.optBoolean("enabled", true) || button.optBoolean("editable") ||
            button.optBoolean("checkable") || button.optBoolean("selected") ||
            (child && button.optBoolean("clickable"))) return false
        for (key in listOf("text", "contentDescription", "hint")) {
            val caption = button.optString(key).trim()
            if (caption.isNotEmpty() && normalize(caption) != name && !counter.matches(caption)) return false
        }
        val children = button.optJSONArray("children") ?: return true
        return (0 until children.length()).all { unambiguous(children.getJSONObject(it), name, true) }
    }

    // No match means the next page may still be loading. A stop is terminal.
    fun match(tree: JSONObject, pkg: String, width: Int, height: Int, step: Step, goal: String, last: Boolean): Match {
        val roots = tree.optJSONArray("nodes") ?: return Match()
        if (tree.optString("package") != pkg) return Match(stop = "unexpected_app_or_slot")
        if (tree.optBoolean("truncated") || roots.length() != 1) return Match(stop = "visual_review_required")
        if (WatchPolicy.blocked(roots)) return Match(stop = "user_takeover_required")
        val visible = mutableSetOf<String>()
        val selected = mutableSetOf<String>()
        val targets = mutableMapOf<String, MutableMap<JSONObject, Point>>()
        var stop: String? = null
        fun visit(n: JSONObject, parent: JSONObject?) {
            val words = listOf(n.optString("text"), n.optString("contentDescription"))
            if (dialog.containsMatchIn(n.optString("className"))) stop = "visual_review_required"
            if ((words + n.optString("hint")).any { challenge.containsMatchIn(it) }) stop = "user_takeover_required"
            val button = if (n.optBoolean("clickable")) n else parent
            val names = words.mapNotNull(::normalize).toSet()
            val b = n.optJSONObject("bounds")
            if (b != null && !n.optBoolean("editable") && names.isNotEmpty()) {
                val x = (b.optInt("x1") + b.optInt("x2")) / 2
                val y = (b.optInt("y1") + b.optInt("y2")) / 2
                if (x in 0 until width && y in 0 until height &&
                    b.optInt("x1") < b.optInt("x2") && b.optInt("y1") < b.optInt("y2")) {
                    visible.addAll(names)
                    if (n.optBoolean("selected")) selected.addAll(names)
                    if (button != null && (step.label in names || "待付款" in names || "待收货" in names)) {
                        val rect = button.optJSONObject("bounds") ?: JSONObject()
                        val l = rect.optInt("x1"); val r = rect.optInt("x2")
                        val t = rect.optInt("y1"); val bot = rect.optInt("y2")
                        val name = names.singleOrNull()
                        if (name == null || !unambiguous(button, name) ||
                            l < 0 || r > width || t < 0 || bot > height || r-l <= 8 || bot-t <= 8 ||
                            bot-t > height / 4 || x !in l until r || y !in t until bot) {
                            if (step.label in names) stop = "ambiguous_goal"
                        } else {
                            targets.getOrPut(name) { mutableMapOf() }[button] = Point((l+r)/2, (t+bot)/2)
                        }
                    }
                }
            }
            val children = n.optJSONArray("children") ?: return
            for (i in 0 until children.length()) children.optJSONObject(i)?.let { visit(it, button) }
        }
        visit(roots.getJSONObject(0), null)
        stop?.let { return Match(stop = it) }
        if (goal in selected || (!last && goal in visible)) return Match(stop = "plan_mismatch")
        if (selected != step.selected || step.label in selected) return Match()
        if ((selected.isEmpty() || last && step.label != goal) && visible != step.visible) return Match()
        val choices = targets[step.label] ?: return Match()
        val point = choices.values.singleOrNull() ?: return Match(stop = "ambiguous_goal")
        if (last && step.label != goal) {
            val pay = targets["待付款"]?.values?.singleOrNull() ?: return Match()
            val receive = targets["待收货"]?.values?.singleOrNull() ?: return Match()
            val ys = listOf(pay.y, receive.y, point.y)
            if (pay.x >= receive.x || receive.x >= point.x || point.x <= width * .7 ||
                ys.max() - ys.min() >= height * .055) return Match(stop = "plan_mismatch")
        }
        return Match(point)
    }
}
