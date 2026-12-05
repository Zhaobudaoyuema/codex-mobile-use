package com.tianshangfei.mobileuse.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchRoutePolicyTest {
    @Test
    fun taskMustActuallyExistOnTargetDisplay() {
        assertFalse(LaunchRoutePolicy.verified(emptyList(), emptyList(), 7))
        assertFalse(LaunchRoutePolicy.verified(emptyList(), listOf(task(1, 0)), 7))
        assertTrue(LaunchRoutePolicy.verified(emptyList(), listOf(task(1, 7)), 7))
    }

    @Test
    fun newOrMovedTaskOnAnotherDisplayRejectsFalseSuccess() {
        val before = listOf(task(1, 7))
        assertFalse(LaunchRoutePolicy.verified(before, listOf(task(1, 7), task(2, 0)), 7))
        assertFalse(LaunchRoutePolicy.verified(before, listOf(task(1, 0)), 7))
    }

    @Test
    fun unchangedInvisibleTaskElsewhereDoesNotInvalidateTargetTask() {
        val before = listOf(task(1, 0))
        val after = listOf(task(1, 0), task(2, 7))
        assertTrue(LaunchRoutePolicy.verified(before, after, 7))
    }

    @Test
    fun existingTaskBecomingVisibleElsewhereRejectsFalseSuccess() {
        val before = listOf(LaunchRoutePolicy.TaskRoute(1, 0, isVisible = false))
        val after = listOf(
            LaunchRoutePolicy.TaskRoute(1, 0, isVisible = true),
            LaunchRoutePolicy.TaskRoute(2, 7, isVisible = true),
        )
        assertFalse(LaunchRoutePolicy.verified(before, after, 7))
    }

    private fun task(id: Int, display: Int) = LaunchRoutePolicy.TaskRoute(id, display)
}
