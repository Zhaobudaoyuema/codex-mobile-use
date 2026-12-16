package com.tianshangfei.mobileuse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalPolicyTest {
    @Test fun batteryUsesSeparateEntryAndExitThresholds() {
        val policy = ThermalPolicy()
        val temperatures = listOf(37.9, 38.0, 37.6, 41.0, 40.2, 39.5, 37.1, 37.0)
        assertEquals(listOf("normal", "warm", "warm", "hot", "hot", "warm", "warm", "normal"),
            temperatures.map { policy.update(it, 0).wire })
    }

    @Test fun hottestInputWinsAndMissingReadingDoesNotClearIt() {
        val policy = ThermalPolicy()
        assertFalse(policy.update(null, null).pauseNewTasks)
        assertEquals(HeatMode.WARM, policy.update(30.0, 1))
        assertTrue(policy.update(30.0, 3).pauseNewTasks)
        assertTrue(policy.update(30.0, null).pauseNewTasks)
        assertTrue(policy.update(30.0, 2).pauseNewTasks)
        assertTrue(policy.update(41.2, 0).pauseNewTasks)
        assertTrue(policy.update(Double.NaN, 0).pauseNewTasks)
        assertEquals(HeatMode.NORMAL, policy.update(35.0, 0))
    }

    @Test fun previewRequiresExpandedWindowAndNoTakeover() {
        fun allowed(expanded: Boolean = true, takeover: Boolean = false, interactive: Boolean = true,
                    idle: Long = 0L, hasFrame: Boolean = true) =
            IdleDisplayPolicy.shouldPreview(true, expanded, takeover, interactive, hasFrame, idle)
        assertFalse(allowed(expanded = false, hasFrame = false))
        assertFalse(allowed(expanded = false))
        assertTrue(allowed())
        assertFalse(allowed(takeover = true))
        assertFalse(allowed(interactive = false))
        assertFalse(allowed(idle = 15001))
        assertTrue(allowed(idle = 15001, hasFrame = false))
    }

    @Test fun extraOrWarmDisplayUsesReducedResolutionAndScaledDensity() {
        fun spec(mode: HeatMode, occupied: Boolean) =
            VirtualDisplaySizing.compute(1440, 3200, 560, mode.compactDisplay(occupied))
        val primary = spec(HeatMode.NORMAL, false)
        val second = spec(HeatMode.NORMAL, true)
        assertEquals(810, primary.width)
        assertEquals(640, second.width)
        assertEquals(0, second.height % 2)
        assertEquals(249, second.dpi)
        assertEquals(second, spec(HeatMode.WARM, false))
        assertEquals(540, VirtualDisplaySizing.compute(540, 1200, 240, true).width)
    }

    @Test fun unchangedPagesBackOffAndProgressRestoresFastChecks() {
        for (mode in HeatMode.values()) {
            assertTrue(mode.pollDelay(3) > mode.pollDelay(0))
            assertTrue(mode.pollDelay(80) in mode.pollDelay(3)..800L)
            assertEquals(mode.pollMs, mode.pollDelay(0))
        }
        assertEquals(120L, HeatMode.NORMAL.pollDelay(0))
        assertTrue(HeatMode.WARM.previewMs > HeatMode.NORMAL.previewMs)
        assertTrue(HeatMode.HOT.previewWidth < HeatMode.WARM.previewWidth)
        assertTrue(HeatMode.HOT.minWatchMs > HeatMode.WARM.minWatchMs)
    }

    @Test fun diagnosticsReportPollDeltasAndMode() {
        val diagnostics = ThermalDiagnostics()
        val sample = ThermalDiagnostics.SampleInput(1, 1, 0, 32.0, 80, false, 0, true, 1, "", true, true, true)
        diagnostics.recordSample(sample)
        diagnostics.treePolls.addAndGet(12)
        val delta = diagnostics.recordSample(sample.copy(uptimeMs = 30001, heatMode = "warm"))
        assertEquals("warm", delta.getString("heatMode"))
        assertEquals(12L, delta.getLong("dTreePolls"))
        assertEquals(0L, diagnostics.recordSample(sample.copy(uptimeMs = 60001)).getLong("dTreePolls"))
        assertEquals(12L, diagnostics.totalsJson().getLong("treePolls"))
    }
}
