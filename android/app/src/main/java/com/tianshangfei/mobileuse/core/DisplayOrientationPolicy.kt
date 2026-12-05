package com.tianshangfei.mobileuse.core

/**
 * 虚拟屏独立横竖屏策略（纯 Kotlin，可 JVM 单测）。
 * 只锁定虚拟屏自身方向，绝不修改主屏方向。
 */
object DisplayOrientationPolicy {
    // Surface.ROTATION_* 常量，避免 core 包依赖 android.view.Surface
    const val ROTATION_0 = 0
    const val ROTATION_90 = 1
    const val ROTATION_180 = 2
    const val ROTATION_270 = 3

    // ActivityInfo.SCREEN_ORIENTATION_* 常用常量
    const val SCREEN_ORIENTATION_LANDSCAPE = 0
    const val SCREEN_ORIENTATION_PORTRAIT = 1
    const val SCREEN_ORIENTATION_SENSOR_LANDSCAPE = 6
    const val SCREEN_ORIENTATION_SENSOR_PORTRAIT = 7
    const val SCREEN_ORIENTATION_REVERSE_LANDSCAPE = 8
    const val SCREEN_ORIENTATION_REVERSE_PORTRAIT = 9
    const val SCREEN_ORIENTATION_USER_LANDSCAPE = 11
    const val SCREEN_ORIENTATION_USER_PORTRAIT = 12

    /**
     * 根据顶层任务的 letterbox 尺寸或 requestedOrientation 计算虚拟屏目标旋转角。
     * 返回 null 表示保持当前方向不变。
     */
    fun desiredRotation(
        currentRotation: Int,
        requestedOrientation: Int,
        appBoundsWidth: Int = 0,
        appBoundsHeight: Int = 0,
    ): Int? {
        val target = when {
            appBoundsWidth > 0 && appBoundsHeight > 0 && appBoundsWidth != appBoundsHeight -> {
                if (appBoundsWidth > appBoundsHeight) ROTATION_90 else ROTATION_0
            }
            requestedOrientation in setOf(
                SCREEN_ORIENTATION_LANDSCAPE,
                SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
                SCREEN_ORIENTATION_USER_LANDSCAPE,
            ) -> ROTATION_90
            requestedOrientation == SCREEN_ORIENTATION_REVERSE_LANDSCAPE -> ROTATION_270
            requestedOrientation in setOf(
                SCREEN_ORIENTATION_PORTRAIT,
                SCREEN_ORIENTATION_SENSOR_PORTRAIT,
                SCREEN_ORIENTATION_USER_PORTRAIT,
            ) -> ROTATION_0
            requestedOrientation == SCREEN_ORIENTATION_REVERSE_PORTRAIT -> ROTATION_180
            else -> return null
        }
        return if (target == currentRotation) null else target
    }

    /** 把 Surface.ROTATION_* 转换为截帧转正所需的顺时针旋转角度。 */
    fun frameRotationDegrees(surfaceRotation: Int): Int = when (surfaceRotation) {
        ROTATION_90 -> 270
        ROTATION_180 -> 180
        ROTATION_270 -> 90
        else -> 0
    }
}
