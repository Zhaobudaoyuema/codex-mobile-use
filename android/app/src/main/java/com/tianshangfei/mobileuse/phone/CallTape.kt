package com.tianshangfei.mobileuse.phone

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Two independent tracks, as in Mika's CallRecorder (d0edcb4c, Apache-2.0).
 * This implementation keeps bounded one-second PCM pages in memory. No plaintext
 * staging files and no disk or keystore work on the 20 ms phone thread.
 */
internal class CallTape(val enabled: Boolean) {
    private val pages = ArrayList<ByteArray>()
    private var callerEnd = 0
    private var aiEnd = 0
    private var closed = false
    private val caller = Level()
    private val assistant = Level()

    // Ignore DC offsets and single clicks. Energy indicates a signal, not who heard it.
    private class Level {
        var samples = 0
        var active = 0
        fun observe(data: ByteArray) {
            val count = data.size / 2
            if (count == 0) return
            var sum = 0L
            var squares = 0L
            for (i in 0 until count) {
                val value = sample(data, i)
                sum += value
                squares += value.toLong() * value
            }
            samples += count
            if (squares - sum * sum / count >= count * 80L * 80L) active += count
        }
        fun state(rate: Int) = when {
            active >= rate / 25 -> "signal"
            samples < rate * 2 -> "unknown"
            else -> "quiet"
        }
    }

    @Synchronized fun signal() = Signal(caller.state(RATE), assistant.state(24000))

    // Null input means the disclosure has not finished. Never save pre-notice caller audio.
    @Synchronized fun frame(elapsedNs: Long, input: ByteArray?, accepted: ByteArray) {
        if (closed) return
        input?.let { caller.observe(it) }
        assistant.observe(accepted)
        if (!enabled) return
        val at = (elapsedNs.coerceIn(0, DuplexProtocol.MAX_SECONDS * 1_000_000_000L) * RATE / 1_000_000_000L).toInt()
        if (input != null) {
            callerEnd = maxOf(at, callerEnd)
            for (i in 0 until input.size / 2) put(callerEnd++, 0, sample(input, i))
        }
        if (accepted.isNotEmpty()) {
            aiEnd = maxOf(at, aiEnd)
            // 24 kHz mono to 16 kHz. Average over each interval of 1.5 source samples.
            val count = accepted.size / 2
            var i = 0
            while (i < count) {
                val a = sample(accepted, i)
                val b = if (i + 1 < count) sample(accepted, i + 1) else a
                put(aiEnd++, 2, (2 * a + b) / 3)
                if (i + 2 < count) put(aiEnd++, 2, (b + 2 * sample(accepted, i + 2)) / 3)
                i += 3
            }
        }
    }

    private fun put(frame: Int, channel: Int, value: Int) {
        if (frame >= MAX_FRAMES) return
        while (pages.size <= frame / RATE) pages.add(ByteArray(PAGE))
        val page = pages[frame / RATE]
        val offset = (frame % RATE) * 4 + channel
        page[offset] = value.toByte()
        page[offset + 1] = (value shr 8).toByte()
    }

    @Synchronized fun finish(): Pcm {
        closed = true
        val result = Pcm(pages.toList(), minOf(MAX_FRAMES, maxOf(aiEnd, callerEnd)) * 4)
        callerEnd = 0
        aiEnd = 0
        pages.clear()
        return result
    }

    data class Signal(val caller: String, val assistant: String) {
        fun hint(): String? = when {
            caller == "quiet" && assistant == "quiet" -> "双方声音都很轻或没有声音"
            caller == "quiet" -> "没检测到明显的对方声音，可能是对方没说话或系统录音占用"
            assistant == "quiet" -> "没检测到明显的我方 AI 声音"
            else -> null
        }
    }

    class Pcm(val pages: List<ByteArray>, val size: Int) {
        fun clear() = pages.forEach { it.fill(0) }
    }

    companion object {
        const val RATE = 16000
        const val PAGE = RATE * 4
        const val MAX_FRAMES = RATE * DuplexProtocol.MAX_SECONDS
        private fun sample(data: ByteArray, i: Int) =
            (data[i * 2].toInt() and 255) or (data[i * 2 + 1].toInt() shl 8)

        fun header(size: Int): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(size + 36); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(2); putInt(RATE); putInt(PAGE)
            putShort(4); putShort(16); put("data".toByteArray()); putInt(size)
        }.array()
    }
}
