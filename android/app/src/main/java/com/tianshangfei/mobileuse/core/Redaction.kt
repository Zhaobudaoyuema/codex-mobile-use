package com.tianshangfei.mobileuse.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * 节点树脱敏管线。序列化前调用,抹掉敏感内容,保留结构/bounds/viewId 便于定位。
 * 纯 Kotlin,可 JVM 单测。规则与 protocol/protocol.py 的 redact_node_tree 一致:
 *  - isPassword / password 节点:text/contentDescription/hint 及其子树全部 [REDACTED]。
 *  - text/desc/hint 命中敏感关键词(密码/验证码/OTP 等)同样脱敏。
 */
object Redaction {

    const val REDACTED = "[REDACTED]"

    private val SENSITIVE = Regex(
        "(password|passwd|pwd|验证码|短信|校验码|动态码|otp|verification\\s*code|" +
            "one-?time\\s*pass|captcha|安全码|支付密码|登录密码|身份证|银行卡|卡号)",
        RegexOption.IGNORE_CASE,
    )

    fun redactTree(root: JSONObject): JSONObject {
        val copy = JSONObject(root.toString())
        redactNode(copy)
        return copy
    }

    /** 就地脱敏,返回该节点是否需要整棵子树脱敏。 */
    private fun redactNode(node: JSONObject): Boolean {
        val isPassword = node.optBoolean("isPassword", false) ||
            node.optBoolean("password", false)
        val text = node.optString("text", "")
        val desc = node.optString("contentDescription", "")
        val hint = node.optString("hint", "")
        val looksSensitive = SENSITIVE.containsMatchIn("$text $desc $hint")

        val forceSubtree = isPassword || looksSensitive
        if (forceSubtree) {
            listOf("text", "contentDescription", "hint").forEach { key ->
                if (node.has(key)) node.put(key, REDACTED)
            }
        }

        val children = node.optJSONArray("children") ?: return forceSubtree
        for (i in 0 until children.length()) {
            val child = children.optJSONObject(i) ?: continue
            if (forceSubtree) redactSubtree(child) else redactNode(child)
        }
        return forceSubtree
    }

    private fun redactSubtree(node: JSONObject) {
        listOf("text", "contentDescription", "hint").forEach { key ->
            if (node.has(key)) node.put(key, REDACTED)
        }
        val children = node.optJSONArray("children") ?: return
        for (i in 0 until children.length()) {
            children.optJSONObject(i)?.let { redactSubtree(it) }
        }
    }
}