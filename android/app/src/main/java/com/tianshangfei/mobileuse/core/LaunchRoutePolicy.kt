package com.tianshangfei.mobileuse.core

/** 启动后的任务落屏复核；只看启动返回码不算成功。 */
object LaunchRoutePolicy {
    data class TaskRoute(val taskId: Int, val displayId: Int, val isVisible: Boolean = false)

    fun verified(before: List<TaskRoute>, after: List<TaskRoute>, targetDisplayId: Int): Boolean {
        if (after.none { it.displayId == targetDisplayId }) return false
        val previous = before.associateBy { it.taskId }
        // 新建、移动或在其它屏变为可见的同包任务都说明路由偏离；不报成功也不补救性移动。
        return after.none {
            it.displayId != targetDisplayId && (
                previous[it.taskId]?.displayId != it.displayId ||
                    (it.isVisible && previous[it.taskId]?.isVisible != true)
                )
        }
    }
}
