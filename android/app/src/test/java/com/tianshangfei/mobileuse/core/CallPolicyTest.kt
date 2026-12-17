package com.tianshangfei.mobileuse.core

import com.tianshangfei.mobileuse.core.CallPolicy.Decision
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CallPolicyTest {
    private val number = "13800000000"
    private fun dial() = JSONObject().put("type", "call.dial").put("actionId", "test").put("sessionId", "s")
        .put("timeout", 10).put("taskKey", "a".repeat(32)).put("number", number)
        .put("userDirected", true).put("goal", "询问时间").put("firstSentence", "周六几点见？")

    @Test fun voiceChangesCannotDialAndRawIdsCannotOverrideCalls() {
        val set = dial().apply { put("type", "call.voice"); remove("number"); remove("goal"); remove("firstSentence"); put("voice", "owner") }
        assertNull(ActionValidator.validate(set))
        assertNull(ActionValidator.validate(set.put("ownerVoice", "S_example")))
        for (field in listOf("number", "goal")) {
            assertNotNull(ActionValidator.validate(JSONObject(set.toString()).put(field, "123")))
        }
        assertNotNull(ActionValidator.validate(set.put("userDirected", false)))
        assertNotNull(ActionValidator.validate(set.put("userDirected", true).put("voice", "vivi")))
        assertNull(ActionValidator.validate(dial().put("voice", "vivi")))
        assertNull(ActionValidator.validate(dial().put("voice", "owner")))
        assertNotNull(ActionValidator.validate(dial().put("ownerVoice", "S_example")))
        assertNotNull(ActionValidator.validate(dial().put("voice", "S_example")))
    }

    @Test fun speechTuningRequiresDirectedSettingsOrDialAndIntegerPercentages() {
        val set = dial().apply {
            put("type", "call.voice")
            remove("number")
            remove("goal")
            remove("firstSentence")
        }
        assertNotNull(ActionValidator.validate(set))
        for (field in listOf("speedPct", "volumePct")) {
            for (value in listOf(50, 100, 150, 200)) {
                assertNull(ActionValidator.validate(JSONObject(set.toString()).put(field, value)))
                assertNull(ActionValidator.validate(dial().put(field, value)))
            }
            for (bad in listOf(49, 201, 1.5, 100.0, "100", JSONObject.NULL, true, 4294967396L))
                assertNotNull(ActionValidator.validate(dial().put(field, bad)))
            assertNotNull(ActionValidator.validate(JSONObject(set.toString()).put(field, 100).put("userDirected", false)))
            for (type in listOf("call.status", "call.end"))
                assertNotNull(ActionValidator.validate(JSONObject(set.toString()).put("type", type).put(field, 100)))
        }
    }

    @Test fun onlyExplicitOrdinaryNumbers() {
        for (n in listOf("110", "120", "10086", "4001234567", "16812345678", "17951123456",
                "01016812345", "+14155550101", "*21*13800000000#", "13800000000;1", "13800000000\n")) {
            assertEquals(n, ErrorCode.INVALID_ACTION, ActionValidator.validate(dial().put("number", n)))
        }
        assertNull(ActionValidator.validate(dial()))
        assertNull(ActionValidator.validate(dial().put("number", "01088880000")))
        for (field in listOf("taskKey", "userDirected", "goal", "number", "firstSentence")) {
            assertNotNull(ActionValidator.validate(dial().apply { remove(field) }))
        }
        assertNotNull(ActionValidator.validate(dial().put("userDirected", "true")))
    }

    @Test fun firstSentenceIsSeparateFromInstructionsAndDialOnly() {
        for (bad in listOf("", "  ", "话".repeat(121), "x\ny", 7))
            assertNotNull(ActionValidator.validate(dial().put("firstSentence", bad)))
        assertNotNull(ActionValidator.validate(dial().put("type", "call.status")))
    }

    @Test fun neverAdoptAnotherCall() {
        fun match(token: String? = "expected", sim: Boolean = true, outgoing: Boolean = true,
                  gateway: Boolean = false, actual: String = "+86 138-0000-0000") =
            CallPolicy.correlated("expected", token, sim, number, actual, outgoing, gateway)
        assertTrue(match())
        assertFalse(match(null))
        assertFalse(match("stale"))
        assertFalse(match(sim = false))
        assertFalse(match(outgoing = false))
        assertFalse(match(gateway = true))
        assertFalse(match(actual = "13900000000"))
    }

    @Test fun muteOnceThenReleaseWhenHumanTakesOver() {
        fun step(muted: Boolean, speaking: Boolean = false, requested: Boolean = false, ms: Long = 0) =
            CallPolicy.decide(true, true, true, true, muted, speaking, requested, ms)
        assertEquals(Decision.MUTE, step(false))
        assertEquals(Decision.WAIT, step(false, requested = true))
        assertEquals(Decision.END, step(false, requested = true, ms = 2600))
        assertEquals(Decision.CONNECT, step(true))
        assertEquals(Decision.RUN, step(true, true))
        assertEquals(Decision.RELEASE, step(false, true))
    }

    @Test fun noVoiceBeforeAnswerOrOnHoldRevocationOrSecondCall() {
        assertEquals(Decision.WAIT, CallPolicy.decide(true, true, false, false, true, false, false, 0))
        assertEquals(Decision.END, CallPolicy.decide(true, true, false, true, true, true, true, 0))
        assertEquals(Decision.END, CallPolicy.decide(false, true, true, true, true, true, true, 0))
        assertEquals(Decision.END, CallPolicy.decide(true, false, true, true, true, true, true, 0))
    }
}
