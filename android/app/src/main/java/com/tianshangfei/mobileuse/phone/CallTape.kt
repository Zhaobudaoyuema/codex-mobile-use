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
    private var lastNs = -1L
    private var tickStart = 0
    private var callerEnd = 0
    private var aiEnd = 0
    private var aiStarted = false
    private var phase = 0
    private var previous = 0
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
    @Synchronized fun frame(elapsedNs: Long, input: ByteArray?, accepted: ByteArray, reset: Boolean = false) {
        if (closed) return
        input?.let { caller.observe(it) }
        assistant.observe(accepted)
        if (!enabled) return
        // Both tracks share one sample clock. Each exchange represents 20 ms,
        // even when the worker wakes a fraction of a millisecond late. Only
        // reinsert elapsed time when at least one whole exchange was missed.
        val now = elapsedNs.coerceIn(0, DuplexProtocol.MAX_SECONDS * 1_000_000_000L)
        val delta = now - lastNs
        val gap = lastNs >= 0 && delta >= 2 * TICK_NS
        tickStart = when {
            lastNs < 0 -> samples(now)
            gap -> tickStart + samples(delta)
            else -> tickStart + TICK_SAMPLES
        }
        lastNs = now
        if (gap || reset) endSegment()
        if (input != null) {
            callerEnd = tickStart
            for (i in 0 until input.size / 2) put(callerEnd++, 0, sample(input, i))
        }
        if (accepted.isNotEmpty()) {
            if (!aiStarted) {
                // A first successful write can include earlier buffered ticks.
                val extra = (accepted.size - DuplexProtocol.OUTPUT_BYTES).coerceAtLeast(0)
                aiEnd = maxOf(aiEnd, tickStart - extra * TICK_SAMPLES / DuplexProtocol.OUTPUT_BYTES)
                aiStarted = true
            }
            // The phone may accept part of a buffer and return the rest on
            // the next write. Keep the 24 -> 16 kHz conversion across writes.
            for (i in 0 until accepted.size / 2) {
                val value = sample(accepted, i)
                when (phase) {
                    1 -> put(aiEnd++, 2, (2 * previous + value) / 3)
                    2 -> put(aiEnd++, 2, (previous + 2 * value) / 3)
                }
                previous = value
                phase = (phase + 1) % 3
            }
        }
    }

    private fun endSegment() {
        if (phase == 1) put(aiEnd++, 2, previous)
        previous = 0
        phase = 0
        aiStarted = false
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
        endSegment()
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
        private const val TICK_SAMPLES = DuplexProtocol.INPUT_BYTES / 2
        private const val TICK_NS = TICK_SAMPLES * 1_000_000_000L / RATE
        private fun samples(ns: Long) = (ns * RATE / 1_000_000_000L).toInt()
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
