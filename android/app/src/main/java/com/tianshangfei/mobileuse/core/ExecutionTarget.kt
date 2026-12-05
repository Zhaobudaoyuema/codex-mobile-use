package com.tianshangfei.mobileuse.core

import org.json.JSONObject

/** 请求要操作的显示。v0.9.0 起缺省为后台虚拟屏，不抢占用户主屏。 */
enum class DisplayMode(val wireValue: String) {
    FOREGROUND("foreground"),
    BACKGROUND("background"),
}

data class ExecutionTarget(val mode: DisplayMode) {
    val snapshotKey: String get() = mode.wireValue

    companion object {
        fun from(action: JSONObject): ExecutionTarget = ExecutionTarget(
            if (action.optString("display", DisplayMode.BACKGROUND.wireValue) == DisplayMode.FOREGROUND.wireValue) {
                DisplayMode.FOREGROUND
            } else {
                DisplayMode.BACKGROUND
            },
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
