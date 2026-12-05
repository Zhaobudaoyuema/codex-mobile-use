package com.tianshangfei.mobileuse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundPolicyTest {
    private fun check(
        type: String = ActionType.UI_TAP,
        enabled: Boolean = true,
        helper: Boolean = true,
        displayId: Int? = 7,
        sdk: Int = 34,
        locked: Boolean = false,
        paused: Boolean = false,
        pkg: String? = "com.example",
        main: Int = BackgroundPolicy.MAIN_CLEAR,
        requireDisplay: Boolean = true,
    ) = BackgroundPolicy.check(type, enabled, helper, displayId, sdk, locked, paused, pkg, main, requireDisplay)

    @Test
    fun missingDisplayNeverFallsBackToMain() {
        assertEquals(ErrorCode.DISPLAY_UNAVAILABLE, check(displayId = null)?.code)
        assertEquals(ErrorCode.DISPLAY_UNAVAILABLE, check(displayId = 0)?.code)
    }

    @Test
    fun helperLossPausedAndLockedStopActions() {
        assertEquals(ErrorCode.HELPER_UNAVAILABLE, check(helper = false)?.code)
        assertEquals(ErrorCode.PAUSED, check(paused = true)?.code)
        assertEquals(ErrorCode.DEVICE_LOCKED, check(locked = true)?.code)
    }

    @Test
    fun sameAppOnMainOrUnknownOccupancyPausesActions() {
        assertEquals(ErrorCode.APP_IN_USE_ON_MAIN, check(main = BackgroundPolicy.MAIN_VISIBLE)?.code)
        assertEquals(ErrorCode.BACKGROUND_UNAVAILABLE, check(main = BackgroundPolicy.MAIN_UNKNOWN)?.code)
        assertEquals(ErrorCode.DISPLAY_UNAVAILABLE, check(pkg = "")?.code)
    }

    @Test
    fun globalAndClipboardActionsAreExplicitlyRejected() {
        for (type in listOf(
            ActionType.UI_HOME, ActionType.UI_RECENTS, ActionType.UI_NOTIFICATIONS,
            ActionType.UI_QUICK_SETTINGS, ActionType.UI_CLIPBOARD_SET, ActionType.UI_CLIPBOARD_CLEAR,
        )) {
            assertEquals(ErrorCode.UNSUPPORTED_BACKGROUND_ACTION, check(type = type)?.code)
        }
        assertNull(check(type = ActionType.UI_BACK))
        assertNull(check(type = ActionType.APP_TAKE_FROM_MAIN, displayId = null, pkg = null, requireDisplay = false))
        assertNull(check(type = ActionType.APP_HANDOFF_TO_MAIN, pkg = null, requireDisplay = true))
    }

    @Test
    fun launchMayCreateDisplayButRequiresUserAndTrustedApi() {
        assertNull(check(type = ActionType.APP_LAUNCH, displayId = null, pkg = null, requireDisplay = false))
        assertEquals(ErrorCode.BACKGROUND_DISABLED, check(enabled = false)?.code)
        assertEquals(ErrorCode.BACKGROUND_UNAVAILABLE, check(sdk = 33)?.code)
    }

    @Test
    fun trustedFlagsIncludeIndependentFocusAndNoSteal() {
        val flags = TrustedVirtualDisplayFlags.forAndroid14()
        for (required in listOf(
            TrustedVirtualDisplayFlags.TRUSTED,
            TrustedVirtualDisplayFlags.OWN_FOCUS,
            TrustedVirtualDisplayFlags.STEAL_TOP_FOCUS_DISABLED,
            TrustedVirtualDisplayFlags.OWN_DISPLAY_GROUP,
            TrustedVirtualDisplayFlags.DESTROY_CONTENT_ON_REMOVAL,
        )) {
            assertTrue(flags and required != 0)
        }
    }
}
