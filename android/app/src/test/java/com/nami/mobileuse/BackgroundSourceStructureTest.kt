package com.nami.mobileuse

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 平台连接处的静态防回归检查，不证明任何真机显示或焦点行为。 */
class BackgroundSourceStructureTest {
    @Test
    fun observerReadsRequestedDisplayAndKeepsBackgroundFallbackClosed() {
        val source = File("src/main/java/com/nami/mobileuse/Observer.kt").readText()
        assertTrue(source.contains("service.windowsOnAllDisplays.get(displayId)"))
        assertTrue(source.contains("sortedByDescending { it.layer }"))
        assertTrue(source.contains("roots.isNotEmpty() || displayId != Display.DEFAULT_DISPLAY"))
        assertFalse(source.contains("service.windows.orEmpty()"))
    }

    @Test
    fun shellServiceRequiresVisibleFieldAndVerifiesLaunchRoute() {
        val source = File("src/main/java/com/nami/mobileuse/background/NamiShellService.kt").readText()
        assertTrue(source.contains("TASK_INFO.getField(\"isVisible\")"))
        assertTrue(source.contains("raw.size >= MAX_TASKS"))
        assertTrue(source.contains("LaunchRoutePolicy.verified"))
        assertFalse(source.contains("visibleField?.getBoolean(task) ?: (index == 0)"))
    }

    @Test
    fun frameCacheKeepsStrideAndRateLimitsProcessing() {
        val source = File("src/main/java/com/nami/mobileuse/background/BackgroundDisplayController.kt").readText()
        assertTrue(source.contains("FRAME_INTERVAL_MS"))
        assertTrue(source.contains("target.width != strideWidth"))
        assertFalse(source.contains("frame = cropped"))
    }

    @Test
    fun helperReplacementInvalidatesLocalDisplayBeforeAcceptingNewBinder() {
        val source = File("src/main/java/com/nami/mobileuse/background/BackgroundHelperHub.kt").readText()
        assertTrue(source.contains("replaceLocked(candidate)"))
        assertTrue(source.contains("lossListener?.invoke()"))
    }
}
