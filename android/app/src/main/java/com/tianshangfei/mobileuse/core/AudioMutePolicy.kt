package com.tianshangfei.mobileuse.core

import org.json.JSONObject

/**
 * 后台虚拟屏应用静音与账本恢复策略（纯 Kotlin，可 JVM 单测）。
 *
 * 规则：
 * - 不静音天上飞自身、系统界面/权限框等无桌面入口的系统包。
 * - 用户在主屏可见同包时不静音（或无法核实主屏状态时不静音），避免误静音用户手头正在用的 App。
 * - 还原时，原模式为 allow/ignore/deny/foreground 时照原样写回；原模式为 default/空时写回 allow
 *   （Android PLAY_AUDIO 只认 allow 恢复出声）。
 */
object AudioMutePolicy {
    private val NEVER_MUTE_PACKAGES = setOf(
        "com.tianshangfei.mobileuse",
        "android",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.miui.securitycenter",
        "com.miui.home",
        "com.android.launcher",
        "com.android.launcher3",
    )

    fun shouldMute(
        packageName: String,
        muteEnabled: Boolean,
        mainVisibility: Int,
        hasLauncherEntry: Boolean = true,
    ): Boolean {
        if (!muteEnabled) return false
        if (packageName.isBlank()) return false
        if (packageName in NEVER_MUTE_PACKAGES) return false
        if (!hasLauncherEntry) return false
        if (mainVisibility != BackgroundPolicy.MAIN_CLEAR) return false
        return true
    }

    /** 解析 `cmd appops get <pkg> PLAY_AUDIO` 输出中的原始模式。 */
    fun parseAppOpsMode(output: String): String {
        val lower = output.lowercase()
        val match = Regex("play_audio:\\s*([a-z]+)").find(lower)
            ?: return "default"
        return match.groupValues[1]
    }

    /** 写回系统时，default/未知统一映射为 allow，其余显式模式照原样还原。 */
    fun restoreModeFor(originalMode: String): String = when (originalMode.lowercase().trim()) {
        "allow", "ignore", "deny", "foreground" -> originalMode.lowercase().trim()
        else -> "allow"
    }

    fun parseLedger(raw: String): MutableMap<String, String> {
        val result = linkedMapOf<String, String>()
        if (raw.isBlank()) return result
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return result
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = obj.optString(key, "")
            if (key.isNotBlank() && value.isNotBlank()) {
                result[key] = value
            }
        }
        return result
    }

    fun serializeLedger(entries: Map<String, String>): String {
        val obj = JSONObject()
        for ((k, v) in entries) {
            obj.put(k, v)
        }
        return obj.toString()
    }
}
