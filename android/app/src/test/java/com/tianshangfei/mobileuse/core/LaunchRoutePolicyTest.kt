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

    @Test
    fun parallelRequiresDistinctVisibleTaskAndIntactPeer() {
        val peer = LaunchRoutePolicy.TaskRoute(1, 7, true)
        val target = LaunchRoutePolicy.TaskRoute(2, 8, true)
        val before = listOf(peer, task(3, 0))
        val peers = LaunchRoutePolicy.peers(before, 8) { it in 7..9 }
        fun check(vararg after: LaunchRoutePolicy.TaskRoute) =
            LaunchRoutePolicy.verified(before, after.toList(), 8, peers)
        assertTrue(check(peer, target))
        assertFalse(check(peer, target.copy(isVisible = false)))
        assertFalse(check(peer.copy(isVisible = false), target))
        assertFalse(check(target))
        assertFalse(check(peer.copy(displayId = 8)))
        assertFalse(check(peer, target.copy(taskId = 3)))
        assertFalse(check(peer, target, task(3, 8)))
        assertFalse(check(peer, target, task(4, 0)))
    }

    @Test
    fun countDistinctOwnedDisplaysIncludingHiddenAppsButExcludeTargetAndMain() {
        val routes = listOf(task(1, 7), task(2, 7), task(3, 0), task(4, 8))
        fun full(target: Int) = LaunchRoutePolicy.atLimit(LaunchRoutePolicy.peers(routes, target) { it in 7..9 })
        assertFalse(full(8))
        assertTrue(full(9))
    }

    @Test
    fun restoringMovedPeerMustBeConfirmedBeforeTeardown() {
        val peer = LaunchRoutePolicy.TaskRoute(1, 7, true)
        val original = listOf(peer)
        assertFalse(LaunchRoutePolicy.peersRestored(original, emptyList()))
        assertFalse(LaunchRoutePolicy.peersRestored(original, listOf(peer.copy(displayId = 8))))
        assertFalse(LaunchRoutePolicy.peersRestored(original, listOf(peer.copy(isVisible = false))))
        assertFalse(LaunchRoutePolicy.peersRestored(original, listOf(peer, peer.copy(displayId = 8))))
        assertTrue(LaunchRoutePolicy.peersRestored(original, listOf(peer, task(2, 8))))
    }

    private fun task(id: Int, display: Int) = LaunchRoutePolicy.TaskRoute(id, display)
}
