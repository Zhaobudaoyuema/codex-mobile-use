package com.tianshangfei.mobileuse.core

import org.json.JSONObject

/**
 * 本地操作审计记录模型与滚动裁剪策略（纯 Kotlin，可 JVM 单测）：
 * 仅保存在手机 App 私有目录，绝不上云；按用户偏好保留完整详细内容（不脱敏），方便本人逐条追溯。
 */
object AuditLogPolicy {
    const val MAX_ENTRIES = 500
    const val MAX_AGE_MS = 7L * 24L * 3600L * 1000L // 7 天

    data class Entry(
        val tsMs: Long,
        val clientId: String,
        val clientName: String,
        val slot: String,
        val action: String,
        val packageName: String,
        val detail: String,
        val outcome: String, // ok / safety_blocked / safety_denied / error
        val errorCode: String = "",
        val costMs: Long = 0L,
    ) {
        fun toJsonLine(): String = JSONObject()
            .put("ts", tsMs)
            .put("cid", clientId)
            .put("cname", clientName)
            .put("slot", slot)
            .put("act", action)
            .put("pkg", packageName)
            .put("detail", detail.take(500))
            .put("out", outcome)
            .put("err", errorCode)
            .put("ms", costMs)
            .toString()

        companion object {
            fun fromJsonLine(line: String): Entry? = runCatching {
                val obj = JSONObject(line)
                Entry(
                    tsMs = obj.optLong("ts", 0L),
                    clientId = obj.optString("cid", ""),
                    clientName = obj.optString("cname", ""),
                    slot = obj.optString("slot", "default"),
                    action = obj.optString("act", ""),
                    packageName = obj.optString("pkg", ""),
                    detail = obj.optString("detail", ""),
                    outcome = obj.optString("out", "ok"),
                    errorCode = obj.optString("err", ""),
                    costMs = obj.optLong("ms", 0L),
                )
            }.getOrNull()
        }
    }

    fun prune(
        entries: List<Entry>,
        nowMs: Long,
        maxEntries: Int = MAX_ENTRIES,
        maxAgeMs: Long = MAX_AGE_MS,
    ): List<Entry> {
        val cutoff = nowMs - maxAgeMs
        val fresh = entries.filter { it.tsMs >= cutoff }
        return if (fresh.size <= maxEntries) fresh else fresh.subList(fresh.size - maxEntries, fresh.size)
    }
}
