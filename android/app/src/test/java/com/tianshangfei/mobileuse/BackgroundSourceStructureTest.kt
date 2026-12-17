package com.tianshangfei.mobileuse

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 平台连接处的静态防回归检查，确保 v0.9.0 零无障碍、零短信、防抢焦点与保活边界不被破坏。 */
class BackgroundSourceStructureTest {
    @Test
    fun simChecksUseTheSelectedSubscriptionWithoutPrivilegedAccountAccess() {
        val calls = File("src/main/java/com/tianshangfei/mobileuse/phone/AgentCalls.kt").readText()
        assertTrue(calls.contains("createForPhoneAccountHandle(sim)"))
        assertTrue(calls.contains("tel.isInCall"))
        assertFalse(calls.contains("isOutgoingCallPermitted("))
        assertFalse(calls.contains("getPhoneAccount("))
        assertFalse(File("src/main/AndroidManifest.xml").readText().contains("READ_PHONE_NUMBERS"))
    }

    @Test
    fun callPreflightHasNoAudioCaptureOrTelephonyActions() {
        val root = File("src/main/java/com/tianshangfei/mobileuse")
        val check = listOf("CallAudioCheck.kt", "background/CallAudioProbe.kt", "core/CallAudioReport.kt")
            .joinToString { File(root, it).readText() }
        for (api in listOf("AudioRecord", "AudioTrack", "MediaRecorder", "placeCall(", "acceptRingingCall(",
                "ACTION_CALL", "requestPermissions(", "setMicrophoneMute(", "OkHttpClient")) {
            assertFalse(api, check.contains(api))
        }
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.permission.BIND_INCALL_SERVICE"))
        assertTrue(manifest.contains("android.telecom.IN_CALL_SERVICE_UI"))
        for (permission in listOf("RECORD_AUDIO", "READ_CALL_LOG", "ANSWER_PHONE_CALLS")) {
            assertFalse(permission, manifest.contains("android.permission.$permission"))
        }
    }

    @Test
    fun manifestHasNoAccessibilityServiceAndNoSmsPermission() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse(manifest.contains("BIND_ACCESSIBILITY_SERVICE"))
        assertFalse(manifest.contains("AccessibilityService"))
        assertFalse(manifest.contains("RECEIVE_SMS"))
        assertFalse(manifest.contains("BROADCAST_SMS"))
        assertTrue(manifest.contains("MobileUseForegroundService"))
        assertTrue(manifest.contains("stopWithTask=\"false\""))
    }

    @Test
    fun shellUiAutomationNeverSuppressesOtherAccessibilityServices() {
        val source = File("src/main/java/com/tianshangfei/mobileuse/background/ShellUiAutomation.kt").readText()
        assertTrue(source.contains("FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES"))
        assertTrue(source.contains("windowsOnAllDisplays.get(displayId)"))
        assertTrue(source.contains("Redaction.redactTree"))
        assertFalse(source.contains("rootInActiveWindow"))
        assertFalse(source.contains("windowsOnAllDisplays.get(Display.DEFAULT_DISPLAY)"))
    }

    @Test
    fun shellServiceRequiresVisibleFieldVerifiesLaunchRouteAndSupportsMuteAndFullscreen() {
        val source = File("src/main/java/com/tianshangfei/mobileuse/background/FlyShellService.kt").readText()
        assertTrue(source.contains("TASK_INFO.getField(\"isVisible\")"))
        assertTrue(source.contains("raw.size >= MAX_TASKS"))
        assertTrue(source.contains("LaunchRoutePolicy.verified"))
        assertTrue(source.contains("setFullscreenWindowingMode"))
        assertTrue(source.contains("audioMute.muteIfEligible"))
        assertFalse(source.contains("visibleField?.getBoolean(task) ?: (index == 0)"))
    }

    @Test
    fun floatingPreviewNeverStealsMainScreenFocus() {
        val source = File("src/main/java/com/tianshangfei/mobileuse/FloatingPreviewController.kt").readText()
        assertTrue(source.contains("FLAG_NOT_FOCUSABLE"))
        assertTrue(source.contains("isPreviewActive"))
    }

    @Test
    fun helperRespectsExplicitShutdownBeforeReviving() {
        val source = File("src/main/java/com/tianshangfei/mobileuse/background/FlyHelperMain.kt").readText()
        assertTrue(source.contains("service.releaseAll()"))
        assertTrue(source.contains("IdleDisplayPolicy.shouldReviveApp(service.explicitShutdown"))
    }

    @Test
    fun frameCacheKeepsStrideAndRateLimitsProcessing() {
        val source = File("src/main/java/com/tianshangfei/mobileuse/background/BackgroundDisplayController.kt").readText()
        assertTrue(source.contains("FRAME_INTERVAL_MS"))
        assertTrue(source.contains("target.width != strideWidth"))
        assertFalse(source.contains("frame = cropped"))
    }

    @Test
    fun foregroundServiceInitializesLateinitFieldsBeforeStartAsForeground() {
        val source = File("src/main/java/com/tianshangfei/mobileuse/MobileUseForegroundService.kt").readText()
        val onCreateStart = source.indexOf("override fun onCreate()")
        val onCreateEnd = source.indexOf("override fun onStartCommand")
        val onCreateBody = source.substring(onCreateStart, onCreateEnd)
        val startFgIdx = onCreateBody.indexOf("startAsForeground()")
        assertTrue(startFgIdx > onCreateBody.indexOf("helperHub ="))
        assertTrue(startFgIdx > onCreateBody.indexOf("backgroundDisplay ="))
        assertTrue(startFgIdx > onCreateBody.indexOf("relay ="))
        assertTrue(source.contains("::backgroundDisplay.isInitialized"))
        assertTrue(source.contains("R.drawable.ic_stat_fly"))
        assertFalse(File("src/main/res/drawable/cloud_avatar.xml").exists())
        assertFalse(File("src/main/res/drawable/ic_stat_cloud.xml").exists())
        assertFalse(source.contains("wss://"))
        assertTrue(File("src/main/java/com/tianshangfei/mobileuse/UpdateManager.kt").readText().contains("BuildConfig.DEFAULT_UPDATE_URL"))
    }

    @Test
    fun helperReplacementInvalidatesLocalDisplayBeforeAcceptingNewBinder() {
        val source = File("src/main/java/com/tianshangfei/mobileuse/background/BackgroundHelperHub.kt").readText()
        assertTrue(source.contains("replaceLocked(candidate)"))
        assertTrue(source.contains("lossListener?.invoke()"))
    }
}
