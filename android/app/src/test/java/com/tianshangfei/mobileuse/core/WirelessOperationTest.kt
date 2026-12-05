package com.tianshangfei.mobileuse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class WirelessOperationTest {
    @Test
    fun cancelledPairingCannotCommitLateResult() {
        val gate = OperationGate()
        val token = gate.current()
        val workerMayFinish = CountDownLatch(1)
        val workerStarted = CountDownLatch(1)
        var persisted = false
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Boolean> {
                workerStarted.countDown()
                check(workerMayFinish.await(2, TimeUnit.SECONDS))
                gate.commitIfCurrent(token) {
                    persisted = true
                    true
                } == true
            }
            assertTrue(workerStarted.await(1, TimeUnit.SECONDS))
            gate.cancel()
            workerMayFinish.countDown()
            assertFalse(result.get(1, TimeUnit.SECONDS))
            assertFalse(persisted)
        } finally {
            workerMayFinish.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun cancellationClosesRegisteredBlockingResourceAndRejectsLateRegistration() {
        val gate = OperationGate()
        val token = gate.current()
        val closed = CountDownLatch(1)
        val blocking = Closeable { closed.countDown() }
        assertTrue(gate.register(token, blocking))
        gate.cancel()
        assertTrue("cancel must close the active socket/resource", closed.await(1, TimeUnit.SECONDS))

        val lateClosed = AtomicBoolean(false)
        assertFalse(gate.register(token, Closeable { lateClosed.set(true) }))
        assertTrue(lateClosed.get())
    }

    @Test
    fun helperLossDoesNotResetSharedRetryBudget() {
        val budget = FiniteRetryBudget(maxAttempts = 3)
        assertEquals(1, budget.nextAttempt())
        // 模拟第一次 helper 交接后死亡：只安排恢复，不调用 reset。
        assertEquals(2, budget.nextAttempt())
        // 第二次死亡同理；第三轮后必须停止，而不是每次死亡重新开始三次。
        assertEquals(3, budget.nextAttempt())
        assertNull(budget.nextAttempt())
        assertEquals(0, budget.remaining())
        budget.reset() // 仅稳定运行或用户显式重试开启新一轮。
        assertEquals(1, budget.nextAttempt())
    }
}
