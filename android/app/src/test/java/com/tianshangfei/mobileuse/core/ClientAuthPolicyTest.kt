package com.tianshangfei.mobileuse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientAuthPolicyTest {

    private fun sampleRecord(
        createdAtMs: Long = 1_000_000_000L,
        lastActiveAtMs: Long = createdAtMs,
        trusted: Boolean = false,
        revoked: Boolean = false,
    ) = ClientAuthPolicy.ClientRecord(
        clientId = "cli-test01",
        name = "Muse云电脑",
        slot = "muse",
        pubkeyHex = "a".repeat(64),
        hostname = "muse-vm",
        os = "Linux 6.8",
        username = "ubuntu",
        machineFingerprint = "1234567890ab",
        registeredIp = "1.2.3.4",
        lastIp = "1.2.3.4",
        createdAtMs = createdAtMs,
        lastActiveAtMs = lastActiveAtMs,
        trusted = trusted,
        revoked = revoked,
    )

    @Test
    fun pairingCodeFormatAndTtl() {
        val code = ClientAuthPolicy.generatePairingCode()
        assertTrue(code.matches(Regex("^FLY-[A-Z2-9]{4}-[A-Z2-9]{4}$")))
        assertEquals(3_600_000L, ClientAuthPolicy.PAIRING_CODE_TTL_MS)
    }

    @Test
    fun enforcesSevenDayIdleAndThirtyDayMax() {
        val t0 = 10_000_000_000L
        val day = 86_400_000L
        val rec = sampleRecord(createdAtMs = t0, lastActiveAtMs = t0)

        assertTrue(ClientAuthPolicy.checkAuthorization(rec, t0 + 6 * day) is ClientAuthPolicy.CheckResult.Allowed)

        val idleDenied = ClientAuthPolicy.checkAuthorization(rec, t0 + 7 * day + 1)
        assertTrue(idleDenied is ClientAuthPolicy.CheckResult.Denied)
        assertEquals(ClientAuthPolicy.ERR_IDLE_EXPIRED, (idleDenied as ClientAuthPolicy.CheckResult.Denied).code)

        // Continuously active every day still expires after 30 days
        val activeRec = sampleRecord(createdAtMs = t0, lastActiveAtMs = t0 + 30 * day)
        val maxDenied = ClientAuthPolicy.checkAuthorization(activeRec, t0 + 30 * day + 1)
        assertTrue(maxDenied is ClientAuthPolicy.CheckResult.Denied)
        assertEquals(ClientAuthPolicy.ERR_EXPIRED, (maxDenied as ClientAuthPolicy.CheckResult.Denied).code)
    }

    @Test
    fun trustedDeviceSkipsTtlButRespectsRevocation() {
        val t0 = 10_000_000_000L
        val day = 86_400_000L
        val trusted = sampleRecord(createdAtMs = t0, lastActiveAtMs = t0, trusted = true)
        assertTrue(ClientAuthPolicy.checkAuthorization(trusted, t0 + 100 * day) is ClientAuthPolicy.CheckResult.Allowed)
        assertNull(ClientAuthPolicy.remainingDays(trusted, t0 + 100 * day))

        val revoked = trusted.copy(revoked = true)
        val denied = ClientAuthPolicy.checkAuthorization(revoked, t0 + day)
        assertTrue(denied is ClientAuthPolicy.CheckResult.Denied)
        assertEquals(ClientAuthPolicy.ERR_REVOKED, (denied as ClientAuthPolicy.CheckResult.Denied).code)
    }
}
