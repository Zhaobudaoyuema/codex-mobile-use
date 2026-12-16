package com.tianshangfei.mobileuse.core

/** 启动后的任务落屏复核；只看启动返回码不算成功。 */
object LaunchRoutePolicy {
    data class TaskRoute(val taskId: Int, val displayId: Int, val isVisible: Boolean = false)

    const val MAX_INSTANCES = 2

    fun peers(routes: List<TaskRoute>, target: Int, owned: (Int) -> Boolean) =
        routes.filter { it.displayId != target && owned(it.displayId) }

    fun atLimit(peers: List<TaskRoute>) = peers.distinctBy { it.displayId }.size >= MAX_INSTANCES

    fun peersRestored(peers: List<TaskRoute>, after: List<TaskRoute>): Boolean =
        peers.all { peer ->
            after.any { it.taskId == peer.taskId && it.displayId == peer.displayId && (!peer.isVisible || it.isVisible) } &&
                after.none { it.taskId == peer.taskId && it.displayId != peer.displayId }
        }

    fun verified(
        before: List<TaskRoute>, after: List<TaskRoute>, targetDisplayId: Int,
        peers: List<TaskRoute> = emptyList(),
    ): Boolean {
        if (peers.isNotEmpty()) {
            if (atLimit(peers) || after.none { candidate ->
                    candidate.displayId == targetDisplayId && candidate.isVisible && candidate.taskId >= 0 &&
                        before.none { it.taskId == candidate.taskId }
                }) return false
            if (!peersRestored(peers, after)) return false
            if (after.any { candidate -> candidate.displayId == targetDisplayId &&
                    before.any { it.taskId == candidate.taskId && it.displayId != targetDisplayId }
                }) return false
        }
        if (after.none { it.displayId == targetDisplayId }) return false
        val previous = before.associateBy { it.taskId }
        // 新建、移动或在其它屏变为可见的同包任务都说明路由偏离；不报成功。
        return after.none {
            it.displayId != targetDisplayId && (
                previous[it.taskId]?.displayId != it.displayId ||
                    (it.isVisible && previous[it.taskId]?.isVisible != true)
                )
        }
    }
}
