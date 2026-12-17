package com.tianshangfei.mobileuse.core

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioReportTest {
    private fun complete() = JSONObject().put("uid", 2000)
        .put("RECORD_AUDIO", true).put("CAPTURE_AUDIO_OUTPUT", true)
        .put("MODIFY_PHONE_STATE", true).put("MODIFY_AUDIO_SETTINGS", true)
        .put("CALL_AUDIO_INTERCEPTION", true).put("policy", true)
        .put("rx", true).put("tx", true)

    private fun report(probe: JSONObject?, sdk: Int = 34) =
        CallAudioReport.render(sdk, true, true, true, probe)

    @Test fun idleCheckNeverCertifiesAudio() {
        val text = report(complete())
        assertTrue(text.contains("直连 · 具备初步条件"))
        assertTrue(text.contains("系统重定向 · 具备初步条件"))
        assertTrue(text.contains("仍需通话实测"))
        assertFalse(text.contains("已通过"))
    }

    @Test fun systemPolicyAndDirectPathsAreIndependent() {
        val text = report(complete().put("CAPTURE_AUDIO_OUTPUT", false))
        assertTrue(text.contains("缺少 CAPTURE_AUDIO_OUTPUT"))
        assertTrue(text.contains("系统重定向 · 具备初步条件"))
        val blocked = report(complete().put("policy", false))
        assertTrue(blocked.contains("直连 · 具备初步条件"))
        assertTrue(blocked.contains("系统策略不支持"))
        assertTrue(report(complete(), 32).contains("需 Android 13"))
        assertFalse(report(complete().put("MODIFY_AUDIO_SETTINGS", false)).contains("具备初步条件"))
    }

    @Test fun oneWayAndHiddenAreNotProofOfFailure() {
        for (key in listOf("rx", "tx")) {
            val text = report(complete().put(key, false))
            assertTrue(text.contains("未发现完整通道"))
        }
        val hidden = complete().apply { remove("rx"); remove("policy") }
        assertFalse(report(hidden).contains("具备初步条件"))
        assertTrue(report(hidden).contains("策略允许  未知"))
    }

    @Test fun unavailableOrWrongHelperIsNotTrusted() {
        for (probe in listOf(null, complete().put("uid", 0), complete().put("uid", 10125))) {
            val text = CallAudioReport.render(34, null, null, false, probe)
            assertTrue(text.contains("重连"))
            assertTrue(text.contains("SIM 就绪  未知"))
            assertFalse(text.contains("具备初步条件"))
        }
    }
}
