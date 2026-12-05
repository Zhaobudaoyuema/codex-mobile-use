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
}
