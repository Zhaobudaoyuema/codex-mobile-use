package com.tianshangfei.mobileuse.phone

import android.telecom.Call
import android.telecom.DisconnectCause
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CallEndingTest {
    @Test fun onlyFinalStateCanConfirmWhoHungUp() {
        for (state in listOf(Call.STATE_ACTIVE, Call.STATE_DISCONNECTING, Call.STATE_DIALING)) {
            assertNull(CallEnding.confirmedCode(state, DisconnectCause.REMOTE))
        }
        assertEquals(DisconnectCause.REMOTE, CallEnding.confirmedCode(Call.STATE_DISCONNECTED, DisconnectCause.REMOTE))
        assertNull(CallEnding.confirmedCode(Call.STATE_DISCONNECTED, null))
    }

    @Test fun remoteMeansHungUpOnlyAfterAnswer() {
        val remote = CallEnding(true, DisconnectCause.REMOTE, null)
        assertEquals("remote", remote.report(JSONObject()).getString("hangupBy"))
        assertEquals("对方挂断", remote.summary("ended", ""))
        val missed = CallEnding(false, DisconnectCause.REMOTE, null)
        assertEquals("unknown", missed.report(JSONObject()).getString("hangupBy"))
        assertEquals("未接通", missed.summary("not_connected", ""))
    }

    @Test fun hangupRaceKeepsBothPiecesOfEvidence() {
        for (request in listOf("app", "agent")) {
            val ending = CallEnding(true, DisconnectCause.REMOTE, request)
            val result = ending.report(JSONObject())
            assertEquals("remote", result.getString("hangupBy"))
            assertEquals(request, result.getString("disconnectRequestedBy"))
            assertEquals(DisconnectCause.REMOTE, result.getInt("disconnectCode"))
            val saved = ending.summary("voice_stopped", AudioIssue.READ_TIMEOUT.label)
            assertTrue(saved.startsWith("对方挂断"))
            assertTrue(saved.contains(AudioIssue.READ_TIMEOUT.label))
            val history = CallRecord(1L,"1234","agent",null,5,saved,emptyList())
            assertEquals(saved, CallRecord.decode(history.id, history.encode()).outcome)
        }
    }

    @Test fun localDoesNotImplyOwnerPressedEnd() {
        for (request in listOf("agent", "app", null)) {
            val local = CallEnding(true, DisconnectCause.LOCAL, request)
            val report = local.report(JSONObject())
            assertEquals("local", report.getString("hangupBy"))
            assertEquals(request ?: "none", report.getString("disconnectRequestedBy"))
            assertTrue(local.summary("ended", "").startsWith("本机挂断"))
            assertFalse(local.summary("ended", "").contains("本人"))
        }
    }

    @Test fun missingDisconnectCodeAndErrorsDoNotEstablishSide() {
        for (code in listOf(null, DisconnectCause.UNKNOWN, DisconnectCause.BUSY,
            DisconnectCause.ERROR, DisconnectCause.REJECTED, 900)) {
            val end = CallEnding(true, code, "app")
            assertEquals("unknown", end.report(JSONObject()).getString("hangupBy"))
            assertFalse(end.summary("voice_stopped", "").contains("对方挂断"))
        }
        val unknown = CallEnding(true, null, null)
        assertEquals("本人接手", unknown.summary("user_takeover", ""))
        assertTrue(unknown.summary("disconnect_unconfirmed_check_system_dialer", "").contains("未确认"))
    }

    @Test fun partialReadsRecoverButCannotTrickleForever() {
        val audio = AudioWindow(0)
        assertNull(audio.read(1000, 5, false))
        assertNull(audio.read(1350, 635, true))
        assertNull(audio.read(2300, 0, false))
        assertEquals(AudioIssue.READ_TIMEOUT, audio.read(2550, 0, false))
        assertEquals(AudioIssue.READ_ERROR, AudioWindow(0).read(10, -1, false))
        val stalled = AudioWindow(0)
        assertNull(stalled.read(1000, 2, false))
        assertEquals(AudioIssue.READ_TIMEOUT, stalled.read(2000, 2, false))
    }

    @Test fun delayedWritesKeepOrderAndBoundMemory() {
        val audio = AudioWindow(0)
        fun frame(n: Int) = ByteArray(DuplexProtocol.OUTPUT_BYTES) { n.toByte() }
        repeat(12) { n -> assertNull(audio.play(frame(n)) { 0 }) }
        assertNull(audio.play(frame(12)) { bytes ->
            assertArrayEquals((0..12).map { frame(it) }.reduce { a,b -> a+b }, bytes)
            bytes.size - 2
        })
        assertNull(audio.play(frame(13)) { bytes ->
            assertArrayEquals(byteArrayOf(12,12) + frame(13), bytes)
            bytes.size
        })
        repeat(20) { assertNull(audio.play(frame(1)) { 0 }) }
        assertEquals(AudioIssue.WRITE_BACKLOG, audio.play(frame(2)) { error("must not write") })
        audio.resetPlayback()
        assertEquals(AudioIssue.WRITE_ERROR, audio.play(frame(3)) { assertArrayEquals(frame(3), it); -1 })
    }
}
