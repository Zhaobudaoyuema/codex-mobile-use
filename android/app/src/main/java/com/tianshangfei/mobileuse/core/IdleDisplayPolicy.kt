package com.tianshangfei.mobileuse.core

import kotlin.math.roundToInt

/**
 * 虚拟屏空闲自动销毁、短窗口唤醒锁、分辨率缩放与后台保活恢复策略（纯 Kotlin，可 JVM 单测）。
 * - 空闲 3 分钟自动销毁虚拟屏，兼顾多轮对话续跑与省电/支付安全。
 * - WakeLock 仅在动作后 60 秒窗口内持有，空闲待命期允许 CPU 正常休眠。
 * - 新建屏按宽度上限 810px 或 640px 等比缩放 DPI，不调整运行中的屏。
 */
object IdleDisplayPolicy {
    const val DEFAULT_IDLE_TIMEOUT_MS = 180_000L // 3 分钟无动作自动销毁虚拟屏
    const val ACTIVE_WAKELOCK_WINDOW_MS = 60_000L // 动作后 60 秒窗口内持锁，其余时间放 CPU 休眠
    const val PREVIEW_IDLE_FREEZE_MS = 15_000L // 15 秒无动作冻结悬浮窗刷帧，零额外 CPU/GPU 开销

    fun shouldPreview(
        shown: Boolean, expanded: Boolean, takeover: Boolean, interactive: Boolean,
        hasFrame: Boolean, idleMs: Long,
    ) = shown && expanded && !takeover && interactive && (!hasFrame || idleMs <= PREVIEW_IDLE_FREEZE_MS)

    fun shouldTeardown(
        hasActiveDisplay: Boolean,
        lastActivityAtMs: Long,
        nowMs: Long,
        idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    ): Boolean {
        if (!hasActiveDisplay || idleTimeoutMs <= 0L) return false
        return nowMs - lastActivityAtMs >= idleTimeoutMs
    }

    fun shouldHoldWakeLock(
        hasActiveDisplay: Boolean,
        isPaused: Boolean,
        lastActivityAtMs: Long,
        nowMs: Long,
        wakeWindowMs: Long = ACTIVE_WAKELOCK_WINDOW_MS,
    ): Boolean {
        if (!hasActiveDisplay || isPaused || wakeWindowMs <= 0L) return false
        val elapsed = nowMs - lastActivityAtMs
        return elapsed in 0L until wakeWindowMs
    }

    /**
     * AI 干活期间防止自动息屏（不唤醒已黑屏设备，不拦截用户手动按电源键锁屏）：
     * 仅在开关开启、当前屏幕处于亮屏态、且 60 秒窗口内有活跃任务时保持不息屏；
     * 释放虚拟屏或空闲满 60 秒后立刻放开，恢复系统正常息屏。
     */
    fun shouldKeepScreenOn(
        enabled: Boolean,
        hasActiveDisplay: Boolean,
        isPaused: Boolean,
        screenInteractive: Boolean,
        lastActivityAtMs: Long,
        nowMs: Long,
        wakeWindowMs: Long = ACTIVE_WAKELOCK_WINDOW_MS,
    ): Boolean {
        if (!enabled || !screenInteractive) return false
        return shouldHoldWakeLock(
            hasActiveDisplay = hasActiveDisplay,
            isPaused = isPaused,
            lastActivityAtMs = lastActivityAtMs,
            nowMs = nowMs,
            wakeWindowMs = wakeWindowMs,
        )
    }

    /** 只有非主动关闭、且开启保活时，uid 2000 helper 才在 App 进程意外退出后尝试拉起前台服务。 */
    fun shouldReviveApp(
        explicitShutdown: Boolean,
        keepAliveEnabled: Boolean,
        attemptsUsed: Int,
        maxAttempts: Int = 3,
    ): Boolean {
        if (explicitShutdown || !keepAliveEnabled) return false
        return attemptsUsed < maxAttempts
    }

    fun reviveDelayMs(attempt: Int): Long = when (attempt) {
        0 -> 1_500L
        1 -> 4_000L
        else -> 8_000L
    }
}

/** 虚拟屏轻量等比缩放计算（保持原屏宽高比与逻辑 dp 不变，显着降低多屏 GPU 与内存开销）。 */
object VirtualDisplaySizing {
    const val MAX_VIRTUAL_WIDTH = 810
    const val COMPACT_WIDTH = 640
    private const val MIN_DPI = 160

    data class Spec(val width: Int, val height: Int, val dpi: Int)

    fun compute(rawWidth: Int, rawHeight: Int, rawDpi: Int, compact: Boolean = false): Spec {
        require(rawWidth > 0 && rawHeight > 0 && rawDpi > 0) { "invalid display metrics" }
        val limit = if (compact) COMPACT_WIDTH else MAX_VIRTUAL_WIDTH
        val scale = minOf(1.0f, limit.toFloat() / rawWidth)
        val scaledW = makeEven((rawWidth * scale).roundToInt()).coerceAtLeast(320)
        val scaledH = makeEven((rawHeight * scale).roundToInt()).coerceAtLeast(480)
        val scaledDpi = (rawDpi * (scaledW.toFloat() / rawWidth.toFloat())).roundToInt().coerceAtLeast(MIN_DPI)
        return Spec(scaledW, scaledH, scaledDpi)
    }

    private fun makeEven(v: Int): Int = if (v % 2 == 0) v else v - 1
}
