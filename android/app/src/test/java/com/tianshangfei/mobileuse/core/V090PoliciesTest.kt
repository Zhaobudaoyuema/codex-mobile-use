package com.tianshangfei.mobileuse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V090PoliciesTest {
    @Test
    fun audioMuteSkipsSystemAndMainVisiblePackagesAndRestoresSafely() {
        assertTrue(AudioMutePolicy.shouldMute("com.example.video", muteEnabled = true, mainVisibility = BackgroundPolicy.MAIN_CLEAR))
        assertFalse(AudioMutePolicy.shouldMute("com.example.video", muteEnabled = false, mainVisibility = BackgroundPolicy.MAIN_CLEAR))
        assertFalse(AudioMutePolicy.shouldMute("com.example.video", muteEnabled = true, mainVisibility = BackgroundPolicy.MAIN_VISIBLE))
        assertFalse(AudioMutePolicy.shouldMute("com.example.video", muteEnabled = true, mainVisibility = BackgroundPolicy.MAIN_UNKNOWN))
        assertFalse(AudioMutePolicy.shouldMute("com.tianshangfei.mobileuse", muteEnabled = true, mainVisibility = BackgroundPolicy.MAIN_CLEAR))
        assertFalse(AudioMutePolicy.shouldMute("com.android.systemui", muteEnabled = true, mainVisibility = BackgroundPolicy.MAIN_CLEAR))
        assertFalse(AudioMutePolicy.shouldMute("com.example.helper", muteEnabled = true, mainVisibility = BackgroundPolicy.MAIN_CLEAR, hasLauncherEntry = false))

        assertEquals("allow", AudioMutePolicy.parseAppOpsMode("Uid mode: PLAY_AUDIO: allow"))
        assertEquals("ignore", AudioMutePolicy.parseAppOpsMode("PLAY_AUDIO: ignore; time=+1m"))
        assertEquals("default", AudioMutePolicy.parseAppOpsMode("No operations."))

        assertEquals("allow", AudioMutePolicy.restoreModeFor("default"))
        assertEquals("allow", AudioMutePolicy.restoreModeFor("allow"))
        assertEquals("ignore", AudioMutePolicy.restoreModeFor("ignore"))
        assertEquals("deny", AudioMutePolicy.restoreModeFor("deny"))

        val raw = AudioMutePolicy.serializeLedger(mapOf("com.a" to "default", "com.b" to "allow"))
        assertEquals(mapOf("com.a" to "default", "com.b" to "allow"), AudioMutePolicy.parseLedger(raw))
    }

    @Test
    fun displayOrientationComputesDesiredRotationAndFrameDegrees() {
        assertEquals(
            DisplayOrientationPolicy.ROTATION_90,
            DisplayOrientationPolicy.desiredRotation(
                currentRotation = DisplayOrientationPolicy.ROTATION_0,
                requestedOrientation = DisplayOrientationPolicy.SCREEN_ORIENTATION_LANDSCAPE,
            ),
        )
        assertNull(
            DisplayOrientationPolicy.desiredRotation(
                currentRotation = DisplayOrientationPolicy.ROTATION_90,
                requestedOrientation = DisplayOrientationPolicy.SCREEN_ORIENTATION_LANDSCAPE,
            ),
        )
        assertEquals(
            DisplayOrientationPolicy.ROTATION_90,
            DisplayOrientationPolicy.desiredRotation(
                currentRotation = DisplayOrientationPolicy.ROTATION_0,
                requestedOrientation = -1,
                appBoundsWidth = 1920,
                appBoundsHeight = 1080,
            ),
        )
        assertEquals(0, DisplayOrientationPolicy.frameRotationDegrees(DisplayOrientationPolicy.ROTATION_0))
        assertEquals(270, DisplayOrientationPolicy.frameRotationDegrees(DisplayOrientationPolicy.ROTATION_90))
        assertEquals(180, DisplayOrientationPolicy.frameRotationDegrees(DisplayOrientationPolicy.ROTATION_180))
        assertEquals(90, DisplayOrientationPolicy.frameRotationDegrees(DisplayOrientationPolicy.ROTATION_270))
    }

    @Test
    fun idleTeardownAndReviveRespectExplicitShutdownAndTimeout() {
        assertEquals(180_000L, IdleDisplayPolicy.DEFAULT_IDLE_TIMEOUT_MS)
        assertFalse(IdleDisplayPolicy.shouldTeardown(false, 0L, 500_000L))
        assertFalse(IdleDisplayPolicy.shouldTeardown(true, 100_000L, 200_000L))
        assertTrue(IdleDisplayPolicy.shouldTeardown(true, 100_000L, 280_000L))

        assertTrue(IdleDisplayPolicy.shouldHoldWakeLock(true, isPaused = false, lastActivityAtMs = 10_000L, nowMs = 50_000L))
        assertFalse(IdleDisplayPolicy.shouldHoldWakeLock(true, isPaused = false, lastActivityAtMs = 10_000L, nowMs = 70_000L))
        assertFalse(IdleDisplayPolicy.shouldHoldWakeLock(true, isPaused = true, lastActivityAtMs = 10_000L, nowMs = 20_000L))
        assertFalse(IdleDisplayPolicy.shouldHoldWakeLock(false, isPaused = false, lastActivityAtMs = 10_000L, nowMs = 20_000L))

        val k90 = VirtualDisplaySizing.compute(1156, 2510, 480)
        assertTrue(k90.width <= VirtualDisplaySizing.MAX_VIRTUAL_WIDTH)
        assertEquals(0, k90.width % 2)
        assertEquals(0, k90.height % 2)
        assertTrue(k90.dpi in 280..360)

        val small = VirtualDisplaySizing.compute(720, 1600, 320)
        assertEquals(720, small.width)
        assertEquals(1600, small.height)
        assertEquals(320, small.dpi)

        assertTrue(IdleDisplayPolicy.shouldReviveApp(explicitShutdown = false, keepAliveEnabled = true, attemptsUsed = 0))
        assertFalse(IdleDisplayPolicy.shouldReviveApp(explicitShutdown = true, keepAliveEnabled = true, attemptsUsed = 0))
        assertFalse(IdleDisplayPolicy.shouldReviveApp(explicitShutdown = false, keepAliveEnabled = false, attemptsUsed = 0))
        assertFalse(IdleDisplayPolicy.shouldReviveApp(explicitShutdown = false, keepAliveEnabled = true, attemptsUsed = 3))
    }

    @Test
    fun thermalDiagnosticsComputesDeltasAndParsesProcStat() {
        val diag = ThermalDiagnostics(maxSamples = 2, maxEvents = 2)
        diag.frameCallbacks.addAndGet(10)
        diag.frameCopies.addAndGet(2)
        val first = diag.recordSample(
            ThermalDiagnostics.SampleInput(
                tsMs = 1000L, uptimeMs = 10_000L, appCpuMs = 500L,
                batteryTempC = 34.5, batteryLevel = 80, batteryCharging = false,
                thermalStatus = 0, screenOn = true, activeDisplays = 1,
                displayPackages = "com.sankuai.meituan", wakeLockHeld = true,
                relayConnected = true, helperReady = true,
            ),
        )
        assertEquals(0L, first.getLong("wallDeltaMs"))
        assertEquals(34.5, first.getDouble("tempC"), 0.01)

        diag.frameCallbacks.addAndGet(45)
        diag.frameCopies.addAndGet(3)
        val second = diag.recordSample(
            ThermalDiagnostics.SampleInput(
                tsMs = 31_000L, uptimeMs = 40_000L, appCpuMs = 2000L,
                batteryTempC = 36.2, batteryLevel = 79, batteryCharging = false,
                thermalStatus = 1, screenOn = true, activeDisplays = 1,
                displayPackages = "com.sankuai.meituan", wakeLockHeld = true,
                relayConnected = true, helperReady = true,
            ),
        )
        assertEquals(30_000L, second.getLong("wallDeltaMs"))
        assertEquals(1500L, second.getLong("appCpuDeltaMs"))
        assertEquals(5.0, second.getDouble("appCpuPct"), 0.01)
        assertEquals(45L, second.getLong("dFrameCb"))
        assertEquals(3L, second.getLong("dFrameCopy"))

        // Ring buffer caps at maxSamples=2
        diag.recordSample(
            ThermalDiagnostics.SampleInput(
                tsMs = 61_000L, uptimeMs = 70_000L, appCpuMs = 2300L,
                batteryTempC = 36.0, batteryLevel = 79, batteryCharging = false,
                thermalStatus = 1, screenOn = true, activeDisplays = 0,
                displayPackages = "", wakeLockHeld = false,
                relayConnected = true, helperReady = true,
            ),
        )
        assertEquals(2, diag.exportSamples(10).length())

        diag.recordEvent(1L, "e1")
        diag.recordEvent(2L, "e2")
        diag.recordEvent(3L, "e3")
        assertEquals(2, diag.exportEvents(10).length())
        assertEquals("e2", diag.exportEvents(10).getJSONObject(0).getString("kind"))

        val parsed = ThermalDiagnostics.parseProcStatTicks(
            "1234 (Binder:999 (1)) S 1 1 1 0 -1 4194304 100 0 0 0 120 35 0 0 20 0 1 0 100",
        )
        assertEquals("Binder:999 (1)", parsed?.first)
        assertEquals(155L, parsed?.second)
    }
}
