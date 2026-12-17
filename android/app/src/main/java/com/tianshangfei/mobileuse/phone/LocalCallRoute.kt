package com.tianshangfei.mobileuse.phone

import android.os.Binder
import com.tianshangfei.mobileuse.background.IFlyShell

internal class LocalCallRoute(private val helper: IFlyShell) : VoiceRoute {
    private val owner = Binder()
    override fun open(): String = helper.openVoiceCall(owner)
    override fun exchange(output: ReplyAudio.Output): ByteArray? =
        helper.exchangeVoiceFrame(owner, output.pcm, output.reset)
    override fun pendingBytes() = runCatching { helper.pendingVoiceBytes(owner) }.getOrDefault(-1)
    override fun failure(): AudioIssue = runCatching {
        AudioIssue.valueOf(helper.voiceFrameFailure(owner))
    }.getOrDefault(AudioIssue.UNKNOWN)

    override fun close() = helper.closeVoiceCall(owner)
}
