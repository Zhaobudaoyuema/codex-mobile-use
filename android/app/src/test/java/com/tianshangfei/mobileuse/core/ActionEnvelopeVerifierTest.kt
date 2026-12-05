package com.tianshangfei.mobileuse.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionEnvelopeVerifierTest {
    private val testPubKeyHex = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
    private val validEnvelopeJson = """
        {
          "type": "ui.tap",
          "actionId": "act-123",
          "x": 999,
          "y": 999,
          "_e2e": {
            "v": 1,
            "ts": 1796450000,
            "nonce": "0123456789abcdef01234567",
            "payload": "{\"actionId\":\"act-123\",\"type\":\"ui.tap\",\"x\":500,\"y\":300}",
            "sig": "6afbe1e120920b9de4ec76a273cf644a652fa7004373b07ad4434b4104d770c9b2dbac70b31291fe53a63fb1abf138c03cfd554b6f595382c8ddea7878f62c00"
          }
        }
    """.trimIndent()

    @Test
    fun verifiesRfc8032Vector1() {
        val pub = ActionEnvelopeVerifier.decodeHex(testPubKeyHex)!!
        val sig = ActionEnvelopeVerifier.decodeHex(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
        )!!
        assertTrue(ActionEnvelopeVerifier.verifyEd25519(pub, ByteArray(0), sig))
        assertFalse(ActionEnvelopeVerifier.verifyEd25519(pub, byteArrayOf(0x01), sig))
    }

    @Test
    fun verifiesPythonSignedEnvelopeAndIgnoresTamperedOuterFields() {
        val verifier = ActionEnvelopeVerifier()
        val unwrapped = verifier.verifyAndUnwrap(
            targetId = "dev-testdevice0001",
            rawAction = JSONObject(validEnvelopeJson),
            expectedPubKeyHex = testPubKeyHex,
            nowSec = 1796450010L,
        )
        assertNotNull(unwrapped)
        // Outer x=999, y=999 was tampered by a hostile relay; phone must execute signed x=500, y=300!
        assertEquals("ui.tap", unwrapped!!.getString("type"))
        assertEquals(500, unwrapped.getInt("x"))
        assertEquals(300, unwrapped.getInt("y"))
    }

    @Test
    fun rejectsReplayWrongTargetExpiredAndMissingSignature() {
        val verifier = ActionEnvelopeVerifier()
        assertNotNull(
            verifier.verifyAndUnwrap("dev-testdevice0001", JSONObject(validEnvelopeJson), testPubKeyHex, 1796450010L),
        )
        // Replay with same nonce must fail
        assertNull(
            verifier.verifyAndUnwrap("dev-testdevice0001", JSONObject(validEnvelopeJson), testPubKeyHex, 1796450015L),
        )
        // Wrong targetId must fail
        val fresh = ActionEnvelopeVerifier()
        assertNull(
            fresh.verifyAndUnwrap("dev-otherdevice999", JSONObject(validEnvelopeJson), testPubKeyHex, 1796450010L),
        )
        // Expired timestamp (>90s skew) must fail
        assertNull(
            fresh.verifyAndUnwrap("dev-testdevice0001", JSONObject(validEnvelopeJson), testPubKeyHex, 1796450200L),
        )
        // Unsigned action when pubkey is configured must fail
        val unsigned = JSONObject().put("type", "ui.tap").put("x", 10).put("y", 20)
        assertNull(fresh.verifyAndUnwrap("dev-testdevice0001", unsigned, testPubKeyHex, 1796450010L))
    }
}
