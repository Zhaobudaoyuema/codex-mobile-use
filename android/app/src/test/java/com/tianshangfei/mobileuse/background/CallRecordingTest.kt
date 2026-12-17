package com.tianshangfei.mobileuse.background

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class CallRecordingTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val time = ZonedDateTime.of(2026, 1, 2, 11, 11, 12, 0, zone).toInstant().toEpochMilli()
    private val name = "测试(10000001234)_20260102111112.mp3"
    private fun match(vararg files: String, answered: Long = time) =
        CallRecording.match(files.asSequence(), time - 8300, answered, "1234", zone)

    @Test fun localTimeAndSuffixMustBothMatchEvenForLegacyHistory() {
        val other = "测试(10000004321)_20260102111112.mp3"
        assertEquals(name, match(other, name))
        assertEquals(name, match(name, answered = 0))
        assertNull(match(other, answered = 0))
        assertNull(match(name, answered = time + 4000))
        assertNull(match(name.replace("111112", "111212"), answered = 0))
        assertNull(match(name.replace("0102", "0231")))
    }

    @Test fun rejectAmbiguousOrUnrelatedFiles() {
        assertNull(match(name, name.replace("111112", "111113")))
        assertNull(match(name.replace(".mp3", ".txt")))
        assertNull(match(name.replace("10000001234", "1234")))
        assertNull(match("1234(10000007890)_20260102111112.mp3"))
        assertNull(CallRecording.match(sequenceOf(name), time, time, "", zone))
    }
}
