package com.tianshangfei.mobileuse.phone

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.UUID
import javax.crypto.KeyGenerator

class CallTapeTest {
    private fun wave(bytes: Int, amplitude: Int) = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
        repeat(bytes / 2) { putShort((if (it % 8 < 4) amplitude else -amplitude).toShort()) }
    }.array()
    private val caller = wave(640, 500)
    private val ai = wave(960, 2000)
    private fun pcm() = CallTape(true).apply {
        repeat(60) { frame(it * 20_000_000L, caller, ai) }
    }.finish()

    private fun CallTape.bytes(): ByteArray {
        val pcm = finish()
        return ByteArray(pcm.size).also { data ->
            pcm.pages.forEachIndexed { i, page ->
                val offset = i * CallTape.PAGE
                page.copyInto(data, offset, 0, minOf(page.size, data.size - offset))
            }
        }
    }

    @Test fun schedulingJitterDoesNotCutHolesInEitherChannel() {
        fun record(extraNs: Long): ByteArray {
            val tape = CallTape(true)
            var now = 100_000_000L
            repeat(500) { i ->
                tape.frame(now, if (i < 75) null else caller, ai)
                now += 20_000_000L + extraNs * (i % 5 + 1)
            }
            return tape.bytes()
        }
        assertArrayEquals(record(0), record(100_000))
    }

    @Test fun realGapSurvivesJitterWithoutSplittingSpeech() {
        val tape = CallTape(true)
        tape.frame(0, caller, ai)
        tape.frame(20_500_000L, caller, ai)
        tape.frame(100_500_000L, caller, ai)
        val expected = CallTape(true).apply {
            repeat(6) { i ->
                val silent = i in 2..4
                frame(i * 20_000_000L, if (silent) ByteArray(640) else caller,
                    if (silent) ByteArray(960) else ai)
            }
        }
        assertArrayEquals(expected.bytes(), tape.bytes())
    }

    @Test fun unevenPhoneWritesKeepTheSameWaveformWhenCaughtUp() {
        val expected = CallTape(true).apply { repeat(4) { frame(it * 20_000_000L, caller, ai) } }
        val actual = CallTape(true)
        val all = ai + ai + ai + ai
        actual.frame(0, caller, all.copyOfRange(0, 482))
        actual.frame(20_000_000L, caller, ByteArray(0))
        actual.frame(40_000_000L, caller, all.copyOfRange(482, 2404))
        actual.frame(60_000_000L, caller, all.copyOfRange(2404, all.size))
        assertArrayEquals(expected.bytes(), actual.bytes())
    }

    @Test fun delayedFirstWriteDoesNotShiftTheAssistantTrack() {
        val expected = CallTape(true).apply { repeat(2) { frame(it * 20_000_000L, caller, ai) } }
        val actual = CallTape(true)
        actual.frame(0, caller, ByteArray(0))
        actual.frame(20_000_000L, caller, ai + ai)
        assertArrayEquals(expected.bytes(), actual.bytes())
    }

    @Test fun interruptedPlaybackDoesNotJoinNewAudioToDiscardedBacklog() {
        val tape = CallTape(true)
        tape.frame(0, caller, ai.copyOf(482))
        tape.frame(20_300_000L, caller, wave(960, 3000), reset = true)
        val pcm = ByteBuffer.wrap(tape.bytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2560, pcm.capacity())
        assertEquals(2000, pcm.getShort(160 * 4 + 2).toInt())
        assertEquals(0, pcm.getShort(161 * 4 + 2).toInt())
        assertEquals(3000, pcm.getShort(320 * 4 + 2).toInt())
    }

    @Test fun timeAlignedChannelsIncludeGapsAndOnlyAcceptedAudio() {
        val tape = CallTape(true)
        tape.frame(0, null, ai)
        tape.frame(40_000_000L, caller, ByteArray(0))
        tape.frame(60_000_000L, caller, ai.copyOf(480))
        val data = tape.finish()
        assertEquals(5120, data.size)
        val page = ByteBuffer.wrap(data.pages.single()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, page.getShort(0).toInt())
        assertEquals(2000, page.getShort(2).toInt())
        assertTrue(data.pages.single().sliceArray(1280 until 2560).all { it.toInt() == 0 })
        assertEquals(500, page.getShort(2560).toInt())
        assertEquals(0, page.getShort(2562).toInt())
        assertEquals(2000, page.getShort(3842).toInt())
        assertEquals(0, page.getShort(4482).toInt())
        tape.frame(80_000_000L, caller, ai)
        assertTrue(tape.finish().pages.isEmpty())
    }

    @Test fun offDoesNotRetainAudioAndDetectionDistinguishesDirections() {
        val tape = CallTape(false)
        assertNull(tape.signal().hint())
        repeat(110) { tape.frame(it * 20_000_000L, ByteArray(640) { 3 }, ai) }
        assertEquals(CallTape.Signal("quiet", "signal"), tape.signal())
        assertTrue(tape.signal().hint()!!.contains("对方"))
        assertEquals(0, tape.finish().size)
        val other = CallTape(false)
        repeat(100) { other.frame(it * 20_000_000L, caller, ByteArray(960)) }
        assertEquals(CallTape.Signal("signal", "quiet"), other.signal())
        assertTrue(other.signal().hint()!!.contains("我方"))
    }

    @Test fun recordingAndTranscriptionAreIndependent() {
        val disabled = CallRecord(123, "1234", false, 5, "通话结束",
            listOf(Transcript.Line(false, "不保存", false)), audio = "saved", soundHint = "对方声音很轻")
        val result = CallRecord.decode("test", disabled.encode())
        assertTrue(result.lines.isEmpty())
        assertEquals("saved", result.audio)
        assertEquals("对方声音很轻", result.soundHint)
        assertTrue(DuplexProtocol.manualGreeting(false, true).contains("录音"))
        assertFalse(DuplexProtocol.manualGreeting(true, false).contains("录音"))
    }

    private val id = "123-" + UUID.randomUUID()
    private val second = "456-" + UUID.randomUUID()
    private fun withStore(test: (CallAudioStore, File) -> Unit) {
        val dir = Files.createTempDirectory("audio-test").toFile()
        val secret = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        try { test(CallAudioStore(dir) { secret }, dir) } finally { dir.deleteRecursively() }
    }

    @Test fun decryptsSeekableStereoWavWithNoPlainAudioFiles() = withStore { store, dir ->
        val pcm = pcm()
        val expected = CallTape.header(pcm.size) + pcm.pages.first() +
            pcm.pages.last().copyOf(pcm.size - CallTape.PAGE)
        store.save(id, pcm)
        pcm.clear()
        assertTrue(pcm.pages.all { page -> page.all { it.toInt() == 0 } })
        val file = dir.listFiles()!!.single()
        assertEquals("rec", file.extension)
        assertFalse(file.readBytes().copyOfRange(44, 2048).contentEquals(expected.copyOfRange(44, 2048)))
        store.open(id).use { audio ->
            val wav = ByteArray(audio.length.toInt())
            assertEquals(wav.size, audio.read(0L, wav, 0, wav.size))
            assertArrayEquals(expected, wav)
            val fields = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(2, fields.getShort(22).toInt())
            assertEquals(16000, fields.getInt(24))
            assertEquals(1200, fields.getInt(40) / 64)
            val dst = ByteArray(50)
            assertEquals(32, audio.read(64030, dst, 4, 32))
            assertArrayEquals(wav.copyOfRange(64030, 64062), dst.copyOfRange(4, 36))
            assertEquals(-1, audio.read(audio.length, dst, 0, 5))
        }
    }

    @Test fun tamperedSwappedAndTruncatedRecordingsFailClosed() = withStore { store, dir ->
        store.save(id, pcm())
        val file = dir.listFiles()!!.single()
        file.copyTo(File(dir, "$second.rec"))
        assertThrows(java.security.GeneralSecurityException::class.java) { store.open(second) }
        val bytes = file.readBytes()
        bytes[200] = (bytes[200].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertThrows(java.security.GeneralSecurityException::class.java) { store.open(id) }
        file.writeBytes(bytes.copyOf(bytes.size - 1))
        assertThrows(IllegalArgumentException::class.java) { store.open(id) }
        assertThrows(IllegalArgumentException::class.java) { store.open("../bad") }
    }

    @Test fun cleanupPrunesOnlyRetiredRecordingsAndInterruptedWrites() = withStore { store, dir ->
        store.save(id, pcm())
        store.save(second, pcm())
        File(dir, "unfinished.tmp").writeBytes(ByteArray(4))
        assertTrue(store.prune(setOf(second)))
        assertEquals("$second.rec", dir.list()!!.single())
        assertTrue(store.prune(emptySet()))
        assertTrue(dir.list()!!.isEmpty())
    }
}
