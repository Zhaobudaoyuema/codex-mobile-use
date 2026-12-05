package com.tianshangfei.mobileuse

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

class UpdateManifestTest {
    @Test
    fun parseValidManifest() {
        val manifest = UpdateManifest.parse(
            JSONObject()
                .put("versionCode", 3)
                .put("versionName", "0.3.0")
                .put("apkUrl", "https://example.test/app.apk")
                .put("sha256", "a".repeat(64)),
        )
        assertEquals(3, manifest.versionCode)
        assertEquals("0.3.0", manifest.versionName)
    }

    @Test
    fun rejectInsecureUrlAndBadHash() {
        assertThrows(IllegalArgumentException::class.java) {
            UpdateManifest.parse(
                JSONObject()
                    .put("versionCode", 3)
                    .put("versionName", "0.3.0")
                    .put("apkUrl", "http://example.test/app.apk")
                    .put("sha256", "bad"),
            )
        }
    }

    @Test
    fun sha256MatchesKnownValue() {
        val file = File.createTempFile("tianshangfei-update", ".apk")
        try {
            file.writeText("abc")
            assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                UpdateIntegrity.sha256(file),
            )
        } finally {
            file.delete()
        }
    }
}
