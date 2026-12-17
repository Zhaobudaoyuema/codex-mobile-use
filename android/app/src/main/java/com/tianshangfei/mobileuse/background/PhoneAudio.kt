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
import com.tianshangfei.mobileuse.phone.AudioIssue
import com.tianshangfei.mobileuse.phone.AudioWindow

/** Only the local, UID-checked Binder is allowed to lease a muted cellular call. */
internal class PhoneAudio(private val context: Context) {
    private val manager by lazy {
        context.getSystemService(AudioManager::class.java)
            ?: AudioManager::class.java.getConstructor(Context::class.java).newInstance(context)
    }
    private var current: Lease? = null
    private var failedOwner: IBinder? = null
    private var lastIssue = AudioIssue.UNKNOWN

    @Synchronized fun failure(owner: IBinder): String =
        if (failedOwner === owner) lastIssue.name else AudioIssue.OWNER_LOST.name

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
        runCatching { lease.invalid() }.getOrDefault(AudioIssue.UNKNOWN)?.let { stopAll(it) }
        return current != null
    }

    @Synchronized fun exchange(owner: IBinder, playback: ByteArray, flush: Boolean, includeWritten: Boolean = false): ByteArray? {
        val lease = current?.takeIf { it.owner === owner } ?: return null
        return try {
            val issue = lease.invalid() ?: if (playback.size != DuplexProtocol.OUTPUT_BYTES) AudioIssue.FRAME_SIZE else null
            if (issue != null) {
                stopAll(issue)
                return null
            }
            lease.frame(playback, flush, includeWritten)
        } catch (_: Exception) {
            stopAll(lease.failure)
            null
        }
    }

    @Synchronized fun pendingBytes(owner: IBinder) =
        current?.takeIf { it.owner === owner }?.pendingBytes ?: -1

    @Synchronized fun close(owner: IBinder) {
        if (current?.owner === owner) stopAll()
        if (failedOwner === owner) failedOwner = null
    }

    @Synchronized fun stopAll(issue: AudioIssue = AudioIssue.HELPER_RELEASED) {
        val old = current ?: return
        failedOwner = old.owner
        lastIssue = issue
        current = null
        old.release()
    }

    private inner class Lease(val owner: IBinder) : IBinder.DeathRecipient {
        private var recorder: AudioRecord? = null
        private var player: AudioTrack? = null
        private val start = SystemClock.elapsedRealtime()
        private var last = start
        private var redirect = false
        private var filled = 0
        private val input = ByteArray(DuplexProtocol.INPUT_BYTES)
        private lateinit var window: AudioWindow
        var failure = AudioIssue.UNKNOWN
            private set

        override fun binderDied() = close(owner)

        fun invalid(): AudioIssue? {
            val now = SystemClock.elapsedRealtime()
            return when {
                now - start >= DuplexProtocol.MAX_SECONDS * 1000L -> AudioIssue.SESSION_LIMIT
                !owner.isBinderAlive -> AudioIssue.OWNER_LOST
                manager.mode != AudioManager.MODE_IN_CALL -> AudioIssue.CALL_MODE_LOST
                !manager.isMicrophoneMute -> AudioIssue.UNMUTED
                now - last >= 1500 -> AudioIssue.FRAME_TIMEOUT
                else -> null
            }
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
                    window = AudioWindow(last)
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

        val pendingBytes get() = window.pendingBytes

        fun frame(bytes: ByteArray, flush: Boolean, includeWritten: Boolean): ByteArray {
            val down = checkNotNull(recorder)
            val up = checkNotNull(player)
            last = SystemClock.elapsedRealtime()
            failure = AudioIssue.ROUTE_CHANGED
            check(routed(down, up))
            failure = AudioIssue.RECORDER_STOPPED
            check(down.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            failure = AudioIssue.WRITE_ERROR
            if (flush) {
                up.pause()
                up.flush()
                window.resetPlayback()
                up.play()
            }
            // Include only the accepted prefix, including any recovered short write.
            var written = ByteArray(0)
            window.play(bytes) { data ->
                up.write(data, 0, data.size, AudioTrack.WRITE_NON_BLOCKING).also { n ->
                    if (includeWritten && n > 0) written = data.copyOf(n)
                }
            }?.let {
                failure = it
                error(it.name)
            }
            failure = AudioIssue.READ_ERROR
            val read = down.read(input, filled, input.size - filled, AudioRecord.READ_NON_BLOCKING)
            window.read(last, read, filled + read == input.size)?.let {
                failure = it
                error(it.name)
            }
            filled += read
            val packet = ByteArray(input.size + written.size)
            if (filled == input.size) {
                input.copyInto(packet)
                filled = 0
            }
            written.copyInto(packet, input.size)
            return packet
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
