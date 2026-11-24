package com.nami.mobileuse

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AccessibilityConfigTest {
    @Test
    fun screenshotCapabilityIsDeclared() {
        val config = File("src/main/res/xml/accessibility_service_config.xml").readText()
        assertTrue(config.contains("android:canTakeScreenshot=\"true\""))
    }
}
