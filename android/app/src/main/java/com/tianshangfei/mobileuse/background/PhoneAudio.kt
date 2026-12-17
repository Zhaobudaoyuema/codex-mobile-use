/*
 * Android call routing adapted from Mika ShellCallAudio.kt (604fcd6), Apache-2.0.
 * Copyright 2026 wangzan101. Modified for short, foreground-only, owner-bound sessions.
 */
package com.tianshangfei.mobileuse.background

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import com.tianshangfei.mobileuse.phone.DuplexProtocol

/** Only the local, UID-checked Binder is allowed to lease a muted cellular call. */
internal class PhoneAudio(private val context: Context) {
    private val manager by lazy {
        context.getSystemService(AudioManager::class.java)
            ?: AudioManager::class.java.getConstructor(Context::class.java).newInstance(context)
    }
    private var current: Lease? = null

    private fun eligible() = manager.mode == AudioManager.MODE_IN_CALL && manager.isMicrophoneMute

    @Synchronized fun open(owner: IBinder): String {
        if (current != null) return "busy"
        if (manager.mode != AudioManager.MODE_IN_CALL) return "no_call"
        if (!manager.isMicrophoneMute) return "unmuted"
        val probe = CallAudioProbe.inspect(context)
        for (redirect in listOf(false, true)) {
            if (redirect && (Build.VERSION.SDK_INT < 33 || !probe.optBoolean("CALL_AUDIO_INTERCEPTION") ||
                    !probe.optBoolean("policy", true))) continue
            val lease = Lease(owner)
            try {
                lease.start(redirect)
                check(eligible())
                owner.linkToDeath(lease, 0)
                current = lease
                Thread {
                    while (true) {
                        SystemClock.sleep(500)
                        if (!checkLease(lease)) break
                    }
                }.start()
                return if (redirect) "redirect" else "direct"
            } catch (_: Exception) {
                lease.release()
                current = null
            }
        }
        return "route_failed"
    }

    @Synchronized private fun checkLease(lease: Lease): Boolean {
        if (current !== lease) return false
        if (!runCatching { lease.valid() }.getOrDefault(false)) stopAll()
        return current != null
    }

    @Synchronized fun exchange(owner: IBinder, playback: ByteArray, flush: Boolean): ByteArray? {
        val lease = current?.takeIf { it.owner === owner } ?: return null
        return try {
            check(lease.valid() && playback.size == DuplexProtocol.OUTPUT_BYTES)
            lease.frame(playback, flush)
        } catch (_: Exception) {
            stopAll()
            null
        }
    }

    @Synchronized fun close(owner: IBinder) {
        if (current?.owner === owner) stopAll()
    }

    @Synchronized fun stopAll() {
        val old = current
        current = null
        old?.release()
    }

    private inner class Lease(val owner: IBinder) : IBinder.DeathRecipient {
        private var recorder: AudioRecord? = null
        private var player: AudioTrack? = null
        private val start = SystemClock.elapsedRealtime()
        private var last = start
        private var redirect = false
        private var filled = 0
        private val input = ByteArray(DuplexProtocol.INPUT_BYTES)
        private var remaining = ByteArray(0)
        private var lastRead = start

        override fun binderDied() = close(owner)

        fun valid(): Boolean {
            val now = SystemClock.elapsedRealtime()
            return now - start < DuplexProtocol.MAX_SECONDS * 1000L && now - last < 1500 &&
                owner.isBinderAlive && eligible()
        }

        fun start(redirect: Boolean) {
            this.redirect = redirect
            val src = MediaRecorder.AudioSource.VOICE_DOWNLINK
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val rx = AudioFormat.CHANNEL_IN_MONO
            val tx = AudioFormat.CHANNEL_OUT_MONO
            val record = AudioRecord.Builder().apply {
                if (Build.VERSION.SDK_INT >= 31) setContext(context)
                setAudioFormat(AudioFormat.Builder().setSampleRate(16000).setChannelMask(rx).setEncoding(encoding).build())
                setBufferSizeInBytes(maxOf(3200, AudioRecord.getMinBufferSize(16000, rx, encoding)))
            }
            val play = AudioTrack.Builder().apply {
                if (Build.VERSION.SDK_INT >= 34) setContext(context)
                setAudioFormat(AudioFormat.Builder().setSampleRate(24000).setChannelMask(tx).setEncoding(encoding).build())
                setBufferSizeInBytes(maxOf(2880, AudioTrack.getMinBufferSize(24000, tx, encoding)))
            }
            val attrs = AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            if (redirect) {
                val int = Int::class.javaPrimitiveType!!
                val mode = AudioManager::class.java.getField("CALL_REDIRECT_PSTN").getInt(null)
                val usage = AudioAttributes::class.java.getField("USAGE_CALL_ASSISTANT").getInt(null)
                attrs.javaClass.getMethod("setSystemUsage", int).invoke(attrs, usage)
                val capture = AudioAttributes.Builder()
                capture.javaClass.getMethod("setInternalCapturePreset", int).invoke(capture, src)
                record.javaClass.getMethod("setAudioAttributes", AudioAttributes::class.java).invoke(record, capture.build())
                record.javaClass.getMethod("setCallRedirectionMode", int).invoke(record, mode)
                play.javaClass.getMethod("setCallRedirectionMode", int).invoke(play, mode)
            } else {
                attrs.setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                record.setAudioSource(src)
            }
            val down = record.build().also { recorder = it }
            check(down.audioSource == src && down.state == AudioRecord.STATE_INITIALIZED)
            val up = play.setAudioAttributes(attrs.build()).build().also { player = it }
            if (!redirect) {
                val target = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).first { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
                check(up.setPreferredDevice(target))
            }
            if (Build.VERSION.SDK_INT >= 31) up.setStartThresholdInFrames(minOf(480, up.bufferSizeInFrames))
            up.play()
            down.startRecording()
            check(down.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val silence = ByteArray(DuplexProtocol.OUTPUT_BYTES)
            repeat(15) {
                check(eligible())
                check(up.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING) >= 0)
                SystemClock.sleep(20)
                if (routed(down, up)) {
                    last = SystemClock.elapsedRealtime()
                    lastRead = last
                    return
                }
            }
            error("No phone route")
        }

        private fun routed(down: AudioRecord, up: AudioTrack): Boolean {
            val capture = down.routedDevice?.type
            val playback = up.routedDevice?.type
            return (capture == null || capture == AudioDeviceInfo.TYPE_TELEPHONY) &&
                (playback == AudioDeviceInfo.TYPE_TELEPHONY || (redirect && playback == null))
        }

        fun frame(bytes: ByteArray, flush: Boolean): ByteArray {
            val down = checkNotNull(recorder)
            val up = checkNotNull(player)
            last = SystemClock.elapsedRealtime()
            check(routed(down, up) && down.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            if (flush) {
                up.pause()
                up.flush()
                remaining = ByteArray(0)
                up.play()
            }
            val pending = if (remaining.isEmpty()) bytes else remaining + bytes
            check(pending.size <= 9600)
            val written = up.write(pending, 0, pending.size, AudioTrack.WRITE_NON_BLOCKING)
            check(written >= 0)
            remaining = pending.copyOfRange(written, pending.size)
            val read = down.read(input, filled, input.size - filled, AudioRecord.READ_NON_BLOCKING)
            check(read >= 0 && last - lastRead < 1200)
            filled += read
            if (filled < input.size) return ByteArray(input.size)
            lastRead = last
            filled = 0
            return input.copyOf()
        }

        fun release() {
            runCatching { owner.unlinkToDeath(this, 0) }
            runCatching { player?.pause() }
            runCatching { player?.flush() }
            runCatching { player?.release() }
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
        }
    }
}
