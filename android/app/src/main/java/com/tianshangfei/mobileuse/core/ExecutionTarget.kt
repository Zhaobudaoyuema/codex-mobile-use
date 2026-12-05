package com.tianshangfei.mobileuse.core

import org.json.JSONObject

/** 请求要操作的显示。v0.9.0 起缺省为后台虚拟屏，不抢占用户主屏。 */
enum class DisplayMode(val wireValue: String) {
    FOREGROUND("foreground"),
    BACKGROUND("background"),
}

data class ExecutionTarget(
    val mode: DisplayMode,
    val slot: String = DEFAULT_SLOT,
) {
    val snapshotKey: String get() = "${mode.wireValue}:$slot"

    companion object {
        const val DEFAULT_SLOT = "default"
        private val SLOT_RE = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$")

        fun normalizeSlot(raw: String?): String {
            val clean = raw?.trim().orEmpty()
            return if (clean.isNotEmpty() && SLOT_RE.matches(clean)) clean else DEFAULT_SLOT
        }

        fun from(action: JSONObject): ExecutionTarget = ExecutionTarget(
            mode = if (action.optString("display", DisplayMode.BACKGROUND.wireValue) == DisplayMode.FOREGROUND.wireValue) {
                DisplayMode.FOREGROUND
            } else {
                DisplayMode.BACKGROUND
            },
            slot = normalizeSlot(action.optString("displaySlot", DEFAULT_SLOT)),
        )
    }
}

/** 快照只允许用于产生它的显示模式；虚拟屏重建后旧快照也失效。 */
class SnapshotStore {
    private data class Binding(val snapshotId: String, val displayId: Int)
    private val bindings = mutableMapOf<String, Binding>()

    @Synchronized
    fun put(target: ExecutionTarget, snapshotId: String, displayId: Int) {
        bindings[target.snapshotKey] = Binding(snapshotId, displayId)
    }

    @Synchronized
    fun currentId(target: ExecutionTarget, displayId: Int): String? =
        bindings[target.snapshotKey]?.takeIf { it.displayId == displayId }?.snapshotId

    @Synchronized
    fun clear(target: ExecutionTarget) {
        bindings.remove(target.snapshotKey)
    }
}
