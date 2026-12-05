package com.tianshangfei.mobileuse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffPolicyTest {
    private fun facts(
        uid: Int = 2000,
        pid: Int = 123,
        reportedUid: Int = uid,
        reportedPid: Int = pid,
        apk: String? = "/data/app/tianshangfei/base.apk",
        enabled: Boolean = true,
        binder: Boolean = true,
    ) = HandoffPolicy.Facts(uid, pid, reportedUid, reportedPid, apk, "/data/app/tianshangfei/base.apk", binder, enabled)

    @Test
    fun ordinaryAppCannotObtainShellBinder() {
        assertEquals("caller_not_shell", HandoffPolicy.rejection(facts(uid = 10123, reportedUid = 10123)))
    }

    @Test
    fun identityApkNonceAndUserEnablementAreMandatory() {
        assertNull(HandoffPolicy.rejection(facts()))
        assertEquals("identity_mismatch", HandoffPolicy.rejection(facts(reportedPid = 999)))
        assertEquals("apk_mismatch", HandoffPolicy.rejection(facts(apk = "/data/app/other/base.apk")))
        assertEquals("background_disabled", HandoffPolicy.rejection(facts(enabled = false)))
        assertEquals("relay_disabled", HandoffPolicy.rejection(facts().copy(relayEnabled = false)))
        assertEquals("paused", HandoffPolicy.rejection(facts().copy(paused = true)))
        assertEquals("binder_missing", HandoffPolicy.rejection(facts(binder = false)))
    }

    @Test
    fun nonceIsSingleUseAndExpires() {
        var now = 1000L
        val gate = NonceGate(nowMs = { now }, lifetimeMs = 50)
        val nonce = gate.issue()
        assertNotEquals(nonce, gate.issue())
        // issue 替换旧口令，最新口令才有效。
        assertFalse(gate.consume(nonce))
        val current = gate.issue()
        assertTrue(gate.isValid(current))
        now += 51
        assertFalse(gate.consume(current))
        val consumed = gate.issue()
        assertTrue(gate.consume(consumed))
        assertFalse(gate.consume(consumed))
    }

    @Test
    fun invalidatedNonceCannotAttachEvenBeforeExpiry() {
        val gate = NonceGate(nowMs = { 1000L }, lifetimeMs = 50)
        val pending = gate.issue()
        gate.invalidate()
        assertFalse(gate.isValid(pending))
        assertFalse(gate.consume(pending))
        val next = gate.issue()
        assertNotEquals(pending, next)
        assertTrue(gate.consume(next))
    }
}
