package com.tianshangfei.mobileuse.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class WirelessAdbPolicyTest {
    @Test
    fun pairingAndConnectionPortsAreSeparate() {
        assertEquals(listOf(40001), WirelessAdbPolicy.pairingCandidates(40001, listOf(40002)))
        assertEquals(listOf(40002, 40003), WirelessAdbPolicy.pairingCandidates(null, listOf(40002, 40002, 40003)))
        assertEquals(listOf(41001), WirelessAdbPolicy.connectCandidates(manualPort = 41001, cachedPort = 42001))
        assertEquals(
            listOf(42001, 42002, 42003),
            WirelessAdbPolicy.connectCandidates(cachedPort = 42001, systemPort = 42002, discovered = listOf(42002, 42003)),
        )
        assertNull(WirelessAdbPolicy.port("0"))
        assertNull(WirelessAdbPolicy.port("65536"))
        assertEquals(40001, WirelessAdbPolicy.port(" 40001 "))
    }

    @Test
    fun pairingCodeIsSixDigitsAndNeverPartOfPortState() {
        assertEquals("012345", WirelessAdbPolicy.pairingCode(" 012345\n"))
        assertNull(WirelessAdbPolicy.pairingCode("12345"))
        assertNull(WirelessAdbPolicy.pairingCode("1234567"))
        assertNull(WirelessAdbPolicy.pairingCode("abcdef"))

        assertEquals(null to "123456", WirelessAdbPolicy.parsePairingReply("123456"))
        assertEquals(39876 to "123456", WirelessAdbPolicy.parsePairingReply("39876 123456"))
        assertEquals(39876 to "123456", WirelessAdbPolicy.parsePairingReply("39876:123456"))
        assertEquals(39876 to "123456", WirelessAdbPolicy.parsePairingReply("123456 39876"))
        assertNull(WirelessAdbPolicy.parsePairingReply("39876"))
        assertNull(WirelessAdbPolicy.parsePairingReply("99999 123456"))
    }

    @Test
    fun mdnsAcceptsOnlyLoopbackOrAnOwnInterfaceAddress() {
        val own = InetAddress.getByName("192.0.2.10")
        val other = InetAddress.getByName("192.0.2.11")
        val loopback = InetAddress.getByName("127.0.0.1")
        assertTrue(WirelessAdbPolicy.isLocalAddress(own, setOf(own)))
        assertTrue(WirelessAdbPolicy.isLocalAddress(loopback, emptySet()))
        assertFalse(WirelessAdbPolicy.isLocalAddress(other, setOf(own)))
        assertFalse(WirelessAdbPolicy.isLocalAddress(null, setOf(own)))
    }

    @Test
    fun disabledOrCancelledStateCannotReconnect() {
        val allowed = WirelessAdbPolicy.Gates(true, true, true, true, true, false)
        assertTrue(allowed.allowed)
        assertFalse(allowed.copy(backgroundEnabled = false).allowed)
        assertFalse(allowed.copy(autoConnectEnabled = false).allowed)
        assertFalse(allowed.copy(paired = false).allowed)
        assertFalse(allowed.copy(relayEnabled = false).allowed)
        assertFalse(allowed.copy(serviceReady = false).allowed)
        assertFalse(allowed.copy(paused = true).allowed)
    }

    @Test
    fun reconnectBackoffIsFinite() {
        assertEquals(2_000L, WirelessAdbPolicy.retryDelayMs(1))
        assertEquals(5_000L, WirelessAdbPolicy.retryDelayMs(2))
        assertNull(WirelessAdbPolicy.retryDelayMs(WirelessAdbPolicy.MAX_CONNECT_ATTEMPTS))
        assertNull(WirelessAdbPolicy.retryDelayMs(100))
    }
}

class HelperLaunchTest {
    private val nonce = "one_time_nonce_0123456789_abcdefghijklmnop"
    private val info = HelperLaunch.Info(
        apkPath = "/data/app/com.tianshangfei.mobileuse/base.apk",
        packageName = "com.tianshangfei.mobileuse",
        appUid = 10123,
        certPin = "a".repeat(64),
        helperClass = "com.tianshangfei.mobileuse.background.FlyHelperMain",
    )

    @Test
    fun helperStartsInIndependentSessionAndNonceUsesOnlyStdin() {
        val command = HelperLaunch.command(info)
        assertTrue(command.contains("setsid app_process"))
        assertTrue(command.contains("read n;"))
        assertTrue(command.endsWith("read _"))
        assertFalse(command.contains(nonce))
        assertFalse(command.contains("shell"))
        assertArrayEquals("$nonce\n".toByteArray(), HelperLaunch.stdinLine(nonce))
    }

    @Test
    fun launchInfoIsStrictlyValidated() {
        assertThrows(IllegalArgumentException::class.java) { info.copy(packageName = "other") }
        assertThrows(IllegalArgumentException::class.java) { info.copy(helperClass = "other.Main") }
        assertThrows(IllegalArgumentException::class.java) { info.copy(certPin = "bad") }
        assertThrows(IllegalArgumentException::class.java) { info.copy(apkPath = "relative.apk") }
        assertThrows(IllegalArgumentException::class.java) { HelperLaunch.stdinLine("not a valid nonce") }
    }
}
