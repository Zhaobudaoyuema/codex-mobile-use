package com.tianshangfei.mobileuse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WindowRoutingTest {
    @Test
    fun topApplicationWinsOverLowerApplication() {
        val windows = listOf(
            WindowRouting.WindowFacts(layer = 1, isApplication = true, packageName = "com.lower"),
            WindowRouting.WindowFacts(layer = 9, isApplication = true, packageName = "com.top"),
        )
        assertEquals("com.top", WindowRouting.primaryPackage(windows))
    }

    @Test
    fun inputMethodDoesNotReplaceApplicationPackage() {
        val windows = listOf(
            WindowRouting.WindowFacts(layer = 3, isApplication = true, packageName = "com.target"),
            WindowRouting.WindowFacts(layer = 20, isApplication = false, packageName = "com.ime"),
        )
        assertEquals("com.target", WindowRouting.primaryPackage(windows))
    }

    @Test
    fun emptyOrPackageLessWindowsHaveNoForegroundFallback() {
        assertNull(WindowRouting.primaryPackage(emptyList()))
        assertNull(WindowRouting.primaryPackage(listOf(WindowRouting.WindowFacts(1, true, null))))
    }
}
