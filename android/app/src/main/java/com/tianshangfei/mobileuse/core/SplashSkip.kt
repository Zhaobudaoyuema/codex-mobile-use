package com.tianshangfei.mobileuse.core

import org.json.JSONObject

/** Exists for one signed background launch only. Never persist coordinates or run a watcher. */
class SplashSkip(private val pkg: String, private val width: Int, private val height: Int) {
    data class Button(val left: Int, val top: Int, val right: Int, val bottom: Int, val id: String)
    private var previous: Button? = null
    private var attempted = false

    fun sample(tree: JSONObject?): Button? {
        if (attempted) return null
        val current = tree?.let { candidate(it) }
        val stable = current != null && current == previous
        previous = current
        if (!stable) return null
        attempted = true
        return current
    }

    private fun candidate(tree: JSONObject): Button? {
        val roots = tree.optJSONArray("nodes") ?: return null
        if (tree.optString("package") != pkg || tree.opt("truncated") != false ||
            roots.length() != 1 || WatchPolicy.blocked(roots)) return null
        var found: Button? = null
        fun visit(node: JSONObject): Boolean {
            val words = listOf("text", "contentDescription", "hint").map { node.optString(it).trim() }
                .filter { it.isNotEmpty() }
            if (node.optBoolean("editable") || dialog.containsMatchIn(node.optString("className")) ||
                words.any { sensitive.containsMatchIn(it) }) return false
            val children = node.optJSONArray("children")
            if (words.any { ad.matches(it) }) {
                if (found != null || !words.all { ad.matches(it) || it == "跳过" } ||
                    !node.optBoolean("enabled") || !node.optBoolean("clickable") ||
                    node.optBoolean("checkable") || (children?.length() ?: 0) > 0) return false
                val b = node.optJSONObject("bounds") ?: return false
                val l = b.optInt("x1", -1)
                val t = b.optInt("y1", -1)
                val r = b.optInt("x2", -1)
                val d = b.optInt("y2", -1)
                if (l < width * 0.65 || r > width || t < 0 || d > height * 0.20 ||
                    r - l !in 16..width / 3 || d - t !in 12..height / 10) return false
                found = Button(l, t, r, d, node.optString("viewId"))
            }
            for (i in 0 until (children?.length() ?: 0)) {
                if (!visit(children?.optJSONObject(i) ?: return false)) return false
            }
            return true
        }
        return if (visit(roots.optJSONObject(0) ?: return null)) found else null
    }

    private companion object {
        val ad = Regex("""跳过广告|关闭广告|skip\s+ad|跳过\s*[2-9]\s*(?:s|秒)?|[2-9]\s*(?:s|秒)\s*跳过""", RegexOption.IGNORE_CASE)
        val sensitive = Regex("登录|验证|授权|隐私|同意|权限|支付|下单|注册|引导|教程|login|consent|permission", RegexOption.IGNORE_CASE)
        val dialog = Regex("Dialog|PopupWindow|BottomSheet", RegexOption.IGNORE_CASE)
    }
}
