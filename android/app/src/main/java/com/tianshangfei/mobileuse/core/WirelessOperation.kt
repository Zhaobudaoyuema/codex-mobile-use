package com.tianshangfei.mobileuse.core

import java.io.Closeable

/**
 * 一次配对/连接操作的 generation、资源与提交门禁。
 * 取消和资源关闭、迟到提交都在同一监视器内串行，避免 check-then-commit 竞态。
 */
class OperationGate {
    private var generation = 0L
    private val resources = mutableMapOf<Closeable, Long>()

    @Synchronized
    fun current(): Long = generation

    @Synchronized
    fun isCurrent(token: Long): Boolean = token == generation

    /** 使旧 generation 失效，并立即关闭它已经登记的全部资源。 */
    @Synchronized
    fun cancel(): Long {
        generation += 1
        closeResourcesLocked(null)
        return generation
    }

    /** 迟到登记不会被接受，资源立即关闭。 */
    @Synchronized
    fun register(token: Long, resource: Closeable): Boolean {
        if (token != generation) {
            runCatching { resource.close() }
            return false
        }
        resources[resource] = token
        return true
    }

    @Synchronized
    fun release(token: Long, resource: Closeable) {
        if (resources[resource] == token) resources.remove(resource)
    }

    /** 正常/异常结束时清理本 attempt 的资源，但不改变 generation。 */
    @Synchronized
    fun closeResources(token: Long) {
        closeResourcesLocked(token)
    }

    /** 只有仍属当前 generation 才执行提交；取消无法与此临界区交错。 */
    @Synchronized
    fun <T> commitIfCurrent(token: Long, block: () -> T): T? =
        if (token == generation) block() else null

    private fun closeResourcesLocked(token: Long?) {
        val iterator = resources.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (token == null || entry.value == token) {
                iterator.remove()
                runCatching { entry.key.close() }
            }
        }
    }
}

/** 一轮自动恢复的共享预算；helper 死亡事件本身不会重置。 */
class FiniteRetryBudget(
    private val maxAttempts: Int = WirelessAdbPolicy.MAX_CONNECT_ATTEMPTS,
) {
    private var used = 0

    @Synchronized
    fun reset() {
        used = 0
    }

    /** 返回本次是第几次尝试；预算耗尽返回 null。 */
    @Synchronized
    fun nextAttempt(): Int? {
        if (used >= maxAttempts) return null
        used += 1
        return used
    }

    @Synchronized
    fun remaining(): Int = maxAttempts - used
}
