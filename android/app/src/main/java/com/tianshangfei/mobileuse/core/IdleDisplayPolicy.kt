package com.tianshangfei.mobileuse.core

/**
 * 虚拟屏空闲自动销毁与后台保活恢复策略（纯 Kotlin，可 JVM 单测）。
 * 空闲超时后自动销毁虚拟屏，避免日常使用支付/银行 App 时被检测到挂着活跃虚拟屏。
 */
object IdleDisplayPolicy {
    const val DEFAULT_IDLE_TIMEOUT_MS = 600_000L // 10 分钟无动作自动销毁虚拟屏（支持多轮对话与中间切回）

    fun shouldTeardown(
        hasActiveDisplay: Boolean,
        lastActivityAtMs: Long,
        nowMs: Long,
        idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    ): Boolean {
        if (!hasActiveDisplay || idleTimeoutMs <= 0L) return false
        return nowMs - lastActivityAtMs >= idleTimeoutMs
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
