package com.tianshangfei.mobileuse.core

/** 纯窗口归属判定，避免把底层窗口或输入法包名当成当前应用。 */
object WindowRouting {
    data class WindowFacts(
        val layer: Int,
        val isApplication: Boolean,
        val packageName: String?,
    )

    fun primaryPackage(windows: List<WindowFacts>): String? {
        val topFirst = windows.sortedByDescending { it.layer }
        return topFirst.firstOrNull { it.isApplication && !it.packageName.isNullOrBlank() }?.packageName
            ?: topFirst.firstOrNull { !it.packageName.isNullOrBlank() }?.packageName
    }
}
