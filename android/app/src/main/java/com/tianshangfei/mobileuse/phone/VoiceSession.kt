package com.tianshangfei.mobileuse.phone

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One confirmed conversation. No retries, reattachment, or automatic redial. */
internal interface VoiceRoute {
    fun open(): String
    fun exchange(output: ReplyAudio.Output): ByteArray?
    fun acceptedAudio(): ByteArray = ByteArray(0)
    fun pendingBytes(): Int = -1
    fun failure(): AudioIssue = AudioIssue.UNKNOWN
    fun close()
}

internal class VoiceSession(
    private val route: VoiceRoute?, // null runs an isolated test with synthetic silence
    private val goal: String,
    private val update: (String) -> Unit,
    private val finished: (String) -> Unit,
    private val factory: WebSocket.Factory = client,
    private val remote: Boolean = false,
    private val firstSentence: String? = null,
    private val recognized: (String) -> Unit = {},
    private val transcript: Transcript? = null,
    private val voice: String = DuplexProtocol.VIVI,
    private val speech: SpeechSettings = SpeechSettings(),
    private val retain: Boolean = transcript != null,
    private val tape: CallTape? = null,
    private val captions: (String, String) -> Unit = { _, _ -> },
) : WebSocketListener() {
    private val worker = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val stopped = AtomicBoolean()
    private val ready = AtomicBoolean()
    private val received = AtomicBoolean()
    private val audio = ReplyAudio()
    @Volatile private var socket: WebSocket? = null
    @Volatile var audioIssue: AudioIssue? = null
        private set
    private fun audioFailure(issue: AudioIssue) {
        audioIssue = issue
        stop(issue.label)
    }
    private val firstTurn = FirstTurn()
    @Volatile private var firstLine: String? = null
    @Volatile private var listening = !remote
    private var listenAfter = Long.MAX_VALUE
    private var started = 0L
    private var lastSecond = -1L
    private var lastActivity = 0L
    private var playing = false
    private var firstAudio = true
    private var firstWritten = false
    @Volatile var firstSentenceSent = false
        private set
    private var playingId: String? = null
    private var trailingSilence = 0
    private var hasSignal = false

    // Count only frames accepted by the phone route. Trailing silence goes through
    // the same non-blocking writer, so its backlog can include padding alone.
    private fun track(output: ReplyAudio.Output) {
        val text = transcript ?: return
        if (output.reset || playingId != null && output.id != playingId) {
            firstAudio = false
            playingId = null
            hasSignal = false
        }
        if (output.audible) {
            playingId = output.id
            trailingSilence = 0
            if (!hasSignal && output.pcm.any { it != 0.toByte() }) {
                hasSignal = true
                text.playback(output.id, firstAudio, false)
            }
        } else if (playingId != null) {
            trailingSilence += output.pcm.size
            if (output.drained && route != null && route.pendingBytes() in 0..trailingSilence) {
                if (hasSignal) {
                    text.playback(output.id, firstAudio, true)
                    if (firstAudio) firstWritten = true
                }
                playingId = null
                firstAudio = false
                hasSignal = false
            }
        }
    }
    private var mode = ""
    private val subtitles = CallCaptions()

    fun start(key: String) {
        require(!remote || !firstSentence.isNullOrBlank())
        require(DuplexProtocol.validKey(key))
        require(goal.isNotBlank() && goal.length <= 500)
        worker.execute {
            if (stopped.get()) return@execute
            try {
                if (route != null) {
                    val result = route.open()
                    mode = when (result) {
                        "direct" -> "直连"
                        "redirect" -> "系统重定向"
                        "no_call" -> return@execute stop("请先接通普通手机电话")
                        "unmuted" -> return@execute stop("请先在系统通话页点静音")
                        "busy" -> return@execute stop("上次通话还在释放，请稍后重试")
                        else -> return@execute stop("电话通道不可用，请关闭通话录音或小爱通话后重试")
                    }
                }
                if (stopped.get()) return@execute
                started = System.nanoTime()
                val request = Request.Builder().url(DuplexProtocol.URL).header("X-Api-Key", key).build()
                val ws = factory.newWebSocket(request, this)
                socket = ws
                if (stopped.get()) ws.cancel() else tick(ws)
            } catch (_: Exception) {
                stop(if (route == null) "无法连接豆包，请检查网络" else "初始化失败，请检查网络并重连后台助手")
            }
        }
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (stopped.get() || !webSocket.send(DuplexProtocol.create(goal, remote, voice, firstSentence, speech))) stop("连接已结束")
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (stopped.get()) return
        try {
            require(text.length <= 73728)
            val frame = JSONObject(text)
            if (route != null && ready.get() && listening) {
                subtitles.accept(frame)
                transcript?.accept(frame)
            }
            when (frame.getString("type")) {
                "session.created" -> {
                    check(!ready.get())
                    ready.set(true)
                }
                "conversation.item.input_audio_transcription.completed" -> if (remote && listening) {
                    subtitles.lastCaller()?.let(recognized)
                }
                "error", "session.closed", "conversation.item.input_audio_transcription.failed" ->
                    stop("语音服务中断，请检查模型权限、额度和网络")
                "response.output_audio.started", "response.output_audio.delta", "response.output_audio.done",
                "conversation.item.input_audio_transcription.started", "response.canceled" -> {
                    check(ready.get())
                    if (firstLine != null) audio.accept(frame)
                }
            }
        } catch (_: ReplyAudio.BacklogExceeded) {
            stop("待播放语音超过 16 秒，已停止")
        } catch (_: Exception) {
            stop("语音数据异常，已停止")
        }
    }

    private fun tick(ws: WebSocket) {
        if (stopped.get()) return
        val now = System.nanoTime()
        val seconds = (now - started) / 1_000_000_000
        try {
            if (seconds >= DuplexProtocol.MAX_SECONDS) return stop("已达到 5 分钟上限")
            if (!received.get() && seconds >= 12) return stop("未收到豆包语音，请检查网络和额度")
            val output = audio.next()
            if (output.audible) received.set(true)
            // A probe must exercise the full response, including any bursts after the first packet.
            if (route == null && received.get() && output.drained) return stop(TEST_PASSED)
            if (route == null && seconds >= 15) return stop("语音响应不完整，请检查网络")
            val input = if (route == null) ByteArray(DuplexProtocol.INPUT_BYTES) else
                try {
                    route.exchange(output) ?: return audioFailure(route.failure())
                } catch (_: Exception) {
                    return audioFailure(AudioIssue.HELPER_LOST)
                }
            if (stopped.get()) return
            if (route != null) track(output)
            val cue = if (remote && firstLine == null)
                firstTurn.observe(input, (now - started) / 1_000_000) else FirstTurn.Cue.INITIATE
            if (ready.get()) {
                if (firstLine == null && cue != FirstTurn.Cue.WAIT) {
                    val line = when {
                        route == null -> "你好，这是语音连接测试。"
                        remote -> checkNotNull(firstSentence)
                        else -> DuplexProtocol.manualGreeting(retain, tape?.enabled == true)
                    }
                    if (route != null) transcript?.greeting(line)
                    firstLine = line
                    if (!ws.send(DuplexProtocol.speak(line))) return stop("语音连接中断")
                }
                // Wait for both the provider's end marker and local playout. Never
                // forward or replay the caller's initial salutation during this phase.
                if (!listening) {
                    if (output.reset) return stop("语音提示被打断，已停止")
                    if (received.get() && output.drained) {
                        if (listenAfter == Long.MAX_VALUE) listenAfter = now + 300_000_000L
                        if (now >= listenAfter) listening = true
                    } else {
                        listenAfter = Long.MAX_VALUE
                    }
                    if (!listening && seconds >= 32) return stop("首句未确认播完，已停止")
                    lastActivity = seconds
                }
                // A progress signal for the dialing agent, never a reason to end a call.
                if (remote && firstWritten && listening) firstSentenceSent = true
                val caller = input.takeIf { listening }
                if (route != null) tape?.frame(now - started, caller, route.acceptedAudio(), output.reset)
                val frame = caller ?: ByteArray(input.size)
                if (ws.queueSize() > 32000 || !ws.send(DuplexProtocol.audio(frame))) return stop("网络拥堵，已停止")
                if (route != null) {
                    subtitles.consume()?.let { (caller, answer) -> captions(caller, answer) }
                    if (input.any { it.toInt() != 0 }) lastActivity = seconds
                    if (seconds - lastActivity >= 15) return stop("连续 15 秒未收到电话声音，请检查通话录音是否占用")
                    if (lastSecond != seconds || output.audible != playing) {
                        lastSecond = seconds
                        playing = output.audible
                        val phase = when {
                            playing -> "AI 正在说话"
                            !listening -> "等待接话"
                            else -> "正在听"
                        }
                        update("$mode · $phase · ${seconds} 秒")
                    }
                }
            }
            // Rebase on each frame so delayed IO never causes bursts of packets.
            val delay = (20_000_000L - (System.nanoTime() - now)).coerceAtLeast(0)
            if (!stopped.get()) worker.schedule({ tick(ws) }, delay, TimeUnit.NANOSECONDS)
        } catch (_: Exception) {
            stop(if (route == null) "语音连接中断，请检查网络" else "通话连接中断，请重连后台助手")
        }
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        stop(when (response?.code) {
            401, 403 -> "鉴权失败，请检查豆包语音 Key 和开通状态"
            429 -> "语音服务已限流"
            else -> "与豆包的连接中断"
        })
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = stop("语音会话结束")

    fun stop(reason: String = "已停止") {
        if (!stopped.compareAndSet(false, true)) return
        socket?.cancel()
        worker.execute {
            try {
                runCatching { route?.close() }
                finished(reason)
            } finally {
                worker.shutdownNow()
            }
        }
    }

    companion object {
        const val TEST_PASSED = "测试成功 · 已收到豆包返回的语音"
        const val TEST_CANCELLED = "测试已停止"
        fun testMessage(reason: String, elapsedMs: Long) = when (reason) {
            TEST_PASSED -> "连接成功 · ${elapsedMs} 毫秒\n已收到豆包语音。本次测试不播放声音。"
            TEST_CANCELLED -> reason
            else -> "连接失败 · $reason"
        }

        private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).pingInterval(5, TimeUnit.SECONDS).build()
    }
}
