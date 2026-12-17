package com.tianshangfei.mobileuse.phone

import android.os.Binder
import com.tianshangfei.mobileuse.background.IFlyShell

internal class LocalCallRoute(private val helper: IFlyShell) : VoiceRoute {
    private val owner = Binder()
    override fun open(): String = helper.openVoiceCall(owner)
    private var written = ByteArray(0)
    override fun acceptedAudio() = written
    override fun exchange(output: ReplyAudio.Output): ByteArray? {
        val packet = helper.exchangeVoicePacket(owner, output.pcm, output.reset) ?: return null
        val split = DuplexProtocol.INPUT_BYTES
        if (packet.size !in split..split + 20 * DuplexProtocol.OUTPUT_BYTES || packet.size % 2 != 0) return null
        written = packet.copyOfRange(split, packet.size)
        // The voice provider receives the caller track only, never the injected reply.
        return packet.copyOf(split)
    }
    override fun pendingBytes() = runCatching { helper.pendingVoiceBytes(owner) }.getOrDefault(-1)
    override fun failure(): AudioIssue = runCatching {
        AudioIssue.valueOf(helper.voiceFrameFailure(owner))
    }.getOrDefault(AudioIssue.UNKNOWN)

    override fun close() = helper.closeVoiceCall(owner)
}
