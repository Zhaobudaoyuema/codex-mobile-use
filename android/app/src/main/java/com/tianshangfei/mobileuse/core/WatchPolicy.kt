package com.tianshangfei.mobileuse.core

import org.json.JSONArray

/** A watch has no input privileges and must not mint or invalidate tap snapshots. */
class WatchPolicy(private val video: Boolean) {
    private var previous: Int? = null
    private var unchanged = 0
    val delayMs: Long get() = if (video) 400L else if (unchanged >= 3) 700L else 250L

    fun emit(signature: Int): Boolean {
        val changed = previous != signature
        previous = signature
        unchanged = if (changed) 0 else unchanged + 1
        return video || changed
    }

    companion object {
        private val sensitive = Regex("验证码|验证身份|滑块|一键登录|密码|人脸识别|指纹验证|确认支付|确认下单|提交订单|请输入.*卡号|sign in|password|verification code", RegexOption.IGNORE_CASE)
        fun blocked(nodes: JSONArray): Boolean {
            if (nodes.length() == 0) return true
            for (i in 0 until nodes.length()) {
                val node = nodes.optJSONObject(i) ?: return true
                if (node.optBoolean("isPassword") || node.optBoolean("password") ||
                    listOf("text", "contentDescription", "hint").any { node.optString(it) == Redaction.REDACTED } ||
                    sensitive.containsMatchIn(node.optString("text") + " " + node.optString("contentDescription") + " " + node.optString("hint"))
                ) return true
                node.optJSONArray("children")?.let { if (it.length() > 0 && blocked(it)) return true }
            }
            return false
        }
    }
}
