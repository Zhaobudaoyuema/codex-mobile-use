package com.tianshangfei.mobileuse.phone

import okhttp3.*
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VoiceSessionTest {
    private fun delta(id: String, bytes: ByteArray) = JSONObject().put("response_id", id)
        .put("type", "response.output_audio.delta").put("delta", Base64.getEncoder().encodeToString(bytes))

    @Test fun captionsReplaceRevisedSpeechAndAppendModelText() {
        val lines = CallCaptions()
        fun delta(name: String, part: String) = lines.accept(JSONObject().put("type", name).put("delta", part))
        delta("conversation.item.input_audio_transcription.delta", "十")
        delta("conversation.item.input_audio_transcription.delta", "十二点")
        delta("response.output_text.delta", "好")
        delta("response.output_text.delta", "的")
        assertEquals("十二点" to "好的", lines.consume())
        assertNull(lines.consume())
        delta("response.output_text.done", "")
        delta("response.output_text.delta", "明天")
        assertEquals("十二点" to "明天", lines.consume())
    }

    @Test fun protocolPinsModelAndExposesNoTools() {
        val session = JSONObject(DuplexProtocol.create("约时间")).getJSONObject("session")
        assertEquals("1.2.6.1", session.getString("model"))
        assertFalse(session.has("tools"))
        val audio = session.getJSONObject("audio")
        assertEquals(16000, audio.getJSONObject("input").getJSONObject("format").getInt("rate"))
        assertEquals("pcm_s16le", audio.getJSONObject("output").getJSONObject("format").getString("type"))
        assertEquals(24000, audio.getJSONObject("output").getJSONObject("format").getInt("rate"))
        assertFalse(DuplexProtocol.validKey("abcdefgh\r\n"))
        assertThrows(IllegalArgumentException::class.java) { DuplexProtocol.audio(ByteArray(641)) }
        assertThrows(IllegalArgumentException::class.java) { DuplexProtocol.create("x".repeat(501)) }
    }

    @Test fun speechDefaultsAndOverridesAreIndependentOfVoiceAndPcmRate() {
        fun output(settings: SpeechSettings) = JSONObject(DuplexProtocol.create("test", true, "S_example", "你好", settings))
            .getJSONObject("session").getJSONObject("audio").getJSONObject("output")
        val defaults = SpeechSettings()
        assertEquals(50, output(defaults).getInt("speed"))
        assertEquals(0, output(defaults).getInt("loudness"))
        val stored = defaults.overrideWith(JSONObject().put("volumePct", 80))
        val call = stored.overrideWith(JSONObject().put("speedPct", 125))
        assertEquals(150, stored.report(JSONObject()).getInt("speedPct"))
        assertEquals(80, call.report(JSONObject()).getInt("volumePct"))
        assertEquals(25, output(call).getInt("speed"))
        assertEquals(-20, output(call).getInt("loudness"))
        assertEquals("S_example", output(call).getString("voice"))
        assertEquals(24000, output(call).getJSONObject("format").getInt("rate"))
        assertThrows(IllegalArgumentException::class.java) { SpeechSettings(49, 100) }
        assertThrows(IllegalArgumentException::class.java) { SpeechSettings(100, 201) }
    }

    @Test fun pcmSplitAndInterruptionDiscardStaleAudio() {
        val audio = ReplyAudio()
        audio.accept(delta("first", ByteArray(1440) { 1 }))
        assertArrayEquals(ByteArray(960) { 1 }, audio.next().pcm)
        audio.accept(JSONObject().put("type", "conversation.item.input_audio_transcription.started"))
        audio.accept(delta("first", ByteArray(800) { 2 }))
        assertTrue(audio.next().let { it.reset && !it.audible })
        audio.accept(JSONObject().put("type", "response.output_audio.started").put("response_id", "second"))
        audio.accept(delta("second", ByteArray(200) { 3 }))
        audio.accept(delta("first", ByteArray(760) { 1 }))
        audio.accept(JSONObject().put("type", "response.canceled").put("response_id", "first"))
        assertArrayEquals(ByteArray(200) { 3 } + ByteArray(760), audio.next().pcm)
    }

    @Test fun malformedAndExcessAudioRejected() {
        val audio = ReplyAudio()
        assertThrows(IllegalArgumentException::class.java) { audio.accept(delta("a", byteArrayOf(1))) }
        repeat(16) { audio.accept(delta("a", ByteArray(48000))) }
        assertThrows(ReplyAudio.BacklogExceeded::class.java) { audio.accept(delta("a", ByteArray(2))) }
    }

    @Test fun nineSecondBurstDrainsEveryByteBeforeCompletion() {
        // Byte counts only, from the original 1.5-second server burst. No recorded speech.
        val packets = listOf(
            16384, 20480, 18432, 20480, 18432, 18432, 20480, 18432,
            20480, 18432, 18432, 20480, 18432, 20480, 18432, 18432,
            20480, 18432, 20480, 18432, 20480, 18432, 10240, 1538,
        )
        val audio = ReplyAudio()
        assertFalse(audio.next().drained)
        val expected = java.io.ByteArrayOutputStream()
        packets.forEachIndexed { i, n ->
            val bytes = ByteArray(n) { (i+1).toByte() }
            expected.write(bytes)
            audio.accept(delta("burst", bytes))
        }
        audio.accept(JSONObject().put("type","response.output_audio.done").put("response_id","burst"))
        val output = java.io.ByteArrayOutputStream()
        repeat((expected.size()+959)/960) {
            val frame = audio.next()
            assertFalse(frame.drained)
            output.write(frame.pcm)
        }
        assertTrue(audio.next().drained)
        assertEquals(433666, expected.size())
        assertArrayEquals(expected.toByteArray(), output.toByteArray().copyOf(expected.size()))
    }

    @Test fun localTurnDetectorWaitsForPauseButDoesNotStallOnNoise() {
        val voice = ByteArray(640) { if (it % 4 == 1) 12 else 0 }
        val quiet = ByteArray(640) { 7 } // DC offset only
        val gate = FirstTurn()
        for (t in 0L..200L step 20L) assertEquals(FirstTurn.Cue.WAIT, gate.observe(voice,t))
        assertEquals(FirstTurn.Cue.WAIT, gate.observe(quiet,320))
        assertEquals(FirstTurn.Cue.REPLY, gate.observe(quiet,340))
        val click = FirstTurn()
        click.observe(voice,0)
        assertEquals(FirstTurn.Cue.WAIT, click.observe(quiet,240))
        assertEquals(FirstTurn.Cue.INITIATE, click.observe(quiet,260))
        val noise = FirstTurn()
        for(t in 0L..1480L step 20L) assertEquals(FirstTurn.Cue.WAIT, noise.observe(voice,t))
        assertEquals(FirstTurn.Cue.REPLY, noise.observe(voice,1500))
    }

    private class FakeRoute(val result: String = "direct", val hello: Boolean = false) : VoiceRoute {
        var closed = 0
        var frames = 0
        var failureCode = AudioIssue.UNKNOWN
        var backlog = 0
        private var accepted = ByteArray(0)
        override fun acceptedAudio() = accepted
        override fun pendingBytes() = backlog
        override fun failure() = failureCode
        @Volatile var lost = false
        override fun open() = result
        override fun exchange(output: ReplyAudio.Output): ByteArray? {
            frames++
            accepted = output.pcm.copyOf(output.pcm.size - backlog.coerceIn(0, output.pcm.size))
            if (lost) return null
            if (hello && frames <= 6) return ByteArray(640) { if (it % 4 == 1) 12 else 0 }
            return ByteArray(640) { 7 }
        }
        override fun close() { closed++ }
    }

    private inner class Run(val route: FakeRoute?, remote: Boolean = false, transcript: Transcript? = null, tape: CallTape? = null) : WebSocket.Factory, WebSocket {
        val events = CopyOnWriteArrayList<JSONObject>()
        val done = CountDownLatch(1)
        val sent = CountDownLatch(1)
        val speech = CountDownLatch(1)
        val heard = CountDownLatch(1)
        val voice = VoiceSession(route, "模拟测试", {}, { result = it; done.countDown() }, this, remote = remote,
            firstSentence = if (remote) "快递收到了，谢谢啦。" else null,
            transcript = transcript, tape = tape)
        var result = ""
        var cancelled = false
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("OK").build()
            listener.onOpen(this, response)
            listener.onMessage(this, """{"type":"session.created"}""")
            return this
        }
        override fun send(text: String): Boolean {
            val event = JSONObject(text)
            events.add(event)
            if (event.getString("type") == "speech_text_buffer.commit") speech.countDown()
            if (event.getString("type") == "input_audio_buffer.append") {
                sent.countDown()
                if (Base64.getDecoder().decode(event.getString("audio")).any { it != 0.toByte() }) heard.countDown()
            }
            return true
        }
        override fun send(bytes: ByteString) = false
        override fun cancel() { cancelled = true }
        override fun close(code: Int, reason: String?) = true
        override fun queueSize() = 0L
        override fun request() = error("unused")
        fun begin() = voice.start("offline-test")
        fun line(): String {
            assertTrue(speech.await(3, TimeUnit.SECONDS))
            return events.single { it.getString("type") == "speech_text_buffer.commit" }.getString("text")
        }
        fun playLine() {
            voice.onMessage(this, delta("first", ByteArray(960) { 1 }).toString())
            voice.onMessage(this, """{"type":"response.output_audio.done"}""")
            assertTrue(heard.await(2, TimeUnit.SECONDS))
        }
        fun await() = assertTrue(done.await(3, TimeUnit.SECONDS))
        fun waitForFrame() = assertTrue(sent.await(3, TimeUnit.SECONDS))
    }

    @Test fun connectionTestOnlySendsSilenceAndWaitsForAudio() {
        val run = Run(null)
        run.begin()
        run.waitForFrame()
        assertEquals(1, run.done.count.toInt())
        run.voice.onMessage(run, delta("test", byteArrayOf(1, 2)).toString())
        assertFalse(run.done.await(100, TimeUnit.MILLISECONDS))
        run.voice.onMessage(run, """{"type":"response.output_audio.done"}""")
        run.await()
        assertTrue(run.cancelled && run.result.contains("测试成功"))
        val message = VoiceSession.testMessage(run.result, 459)
        assertTrue(message.contains("连接成功") && message.contains("459 毫秒") && message.contains("不播放"))
        assertArrayEquals(ByteArray(640), Base64.getDecoder().decode(run.events[2].getString("audio")))
    }

    @Test fun testCancellationIgnoresLateAudioAndNetworkFailure() {
        val run = Run(null)
        run.begin()
        run.waitForFrame()
        run.voice.stop(VoiceSession.TEST_CANCELLED)
        run.voice.onMessage(run, delta("late", byteArrayOf(1, 2)).toString())
        run.voice.onFailure(run, Exception("private details"), null)
        run.await()
        assertTrue(run.cancelled)
        assertEquals("测试已停止", VoiceSession.testMessage(run.result, 15))
    }

    @Test fun testFailureExplainsAuthenticationRateLimitAndNetworkProblems() {
        for ((code, hint) in listOf(401 to "鉴权", 403 to "鉴权", 429 to "限流", 502 to "连接中断")) {
            val run = Run(null)
            run.begin()
            run.waitForFrame()
            val response = Response.Builder().request(Request.Builder().url(DuplexProtocol.URL).build())
                .protocol(Protocol.HTTP_1_1).code(code).message("hidden").build()
            run.voice.onFailure(run, Exception("hidden"), response)
            run.await()
            val message = VoiceSession.testMessage(run.result, 100)
            assertTrue(message.startsWith("连接失败") && message.contains(hint))
            assertFalse(message.contains("hidden"))
        }
    }

    @Test fun personalVoiceOnlyChangesSessionOutput() {
        fun session(voice: String) = JSONObject(DuplexProtocol.create("test", true, voice, "几点到？")).getJSONObject("session")
        val personal = session("S_example")
        val standard = session(DuplexProtocol.VIVI)
        assertEquals("S_example", personal.getJSONObject("audio").getJSONObject("output").getString("voice"))
        assertEquals("zh_female_vv_jupiter_bigtts", standard.getJSONObject("audio").getJSONObject("output").getString("voice"))
        assertEquals(standard.getString("instructions"), personal.getString("instructions"))
        assertTrue(personal.getString("instructions").contains("不冒充机主"))
    }

    @Test fun connectivityTestStaysInSettingsAndNeverTouchesCallState() {
        val ui = File("src/main/java/com/tianshangfei/mobileuse/phone/PhoneActivity.kt").readText()
        val probe = ui.substringAfter("private fun toggleVoiceTest()").substringBefore("private fun beginManualCall()")
        assertTrue(probe.contains("VoiceSession(null,"))
        assertTrue(probe.contains("showTestResult(VoiceSession.testMessage"))
        assertTrue(probe.contains("testResult.visibility = View.VISIBLE"))
        for (unwanted in listOf("live.visibility", "content.visibility", "CallHistory", "LocalCallRoute",
            "startActivity(", "finish()", "scrollTo(", "View.GONE")) {
            assertFalse(unwanted, probe.contains(unwanted))
        }
        assertTrue(ui.substringAfter("private fun stop()").contains("voiceTest?.stop("))
    }

    @Test fun remoteCallsAdaptToWhoSpeaksFirstAndNeverReplayTheFirstHello() {
        for (hello in listOf(true, false)) {
            val run = Run(FakeRoute(hello = hello), remote = true)
            run.begin()
            run.waitForFrame()
            assertEquals("input_audio_buffer.append", run.events[1].getString("type"))
            val line = run.line()
            assertEquals("快递收到了，谢谢啦。", line)
            val prompt = run.events.first().getJSONObject("session").getString("instructions")
            assertFalse(prompt.contains("同意后"))
            assertTrue(prompt.contains(line))
            assertFalse(line.contains("模拟测试"))
            assertEquals(1L, run.heard.count)
            run.playLine()
            run.voice.stop()
            run.await()
            val chunks = run.events.filter { it.has("audio") }.map { Base64.getDecoder().decode(it.getString("audio")) }
            assertTrue(chunks.first().all { it.toInt() == 0 })
            assertTrue(chunks.all { bytes -> bytes.all { it.toInt() == 0 } || bytes.all { it.toInt() == 7 } })
            assertEquals(1, run.events.count { it.getString("type") == "speech_text_buffer.commit" })
        }
    }

    @Test fun interruptedFirstLineNeverOpensUplink() {
        val run = Run(FakeRoute(hello = true), remote = true)
        run.begin()
        run.line()
        run.voice.onMessage(run, delta("first", ByteArray(960) { 1 }).toString())
        run.voice.onMessage(run, """{"type":"response.canceled","response_id":"first"}""")
        run.await()
        assertTrue(run.result.contains("打断"))
        assertEquals(1L, run.heard.count)
    }

    @Test fun transcriptReceivesFullTextEvenBetweenCaptionRefreshes() {
        for (remote in listOf(true, false)) {
            val transcript = Transcript()
            val run = Run(FakeRoute(), remote, transcript)
            run.begin()
            run.waitForFrame()
            val line = run.line()
            if (remote) assertEquals("快递收到了，谢谢啦。", line) else assertTrue(line.contains("保存"))
            if (remote) run.playLine()
            val original = "对方原文".repeat(100)
            run.voice.onMessage(run, JSONObject().put("type", "conversation.item.input_audio_transcription.completed")
                .put("transcript", original).toString())
            run.voice.onMessage(run, """{"type":"response.output_text.delta","delta":"收到"}""")
            run.voice.onMessage(run, """{"type":"response.output_text.done"}""")
            run.voice.stop()
            run.await()
            assertEquals(listOf(line, original, "收到"), transcript.snapshot().map { it.text })
            assertEquals(if (remote) Transcript.Delivery.SENT else Transcript.Delivery.UNKNOWN,
                transcript.snapshot().first().delivery)
            assertEquals(Transcript.Delivery.UNKNOWN, transcript.snapshot().last().delivery)
        }
    }

    @Test fun rejectedCallNeverContactsCloud() {
        for (reason in listOf("unmuted","busy","no_call","route_failed")) {
            val run = Run(FakeRoute(reason))
            run.begin()
            run.await()
            assertTrue(run.events.isEmpty())
            assertEquals(1, run.route!!.closed)
        }
    }

    @Test fun helperFailuresPreserveExactCodeAndStopOnlyOnce() {
        for (issue in listOf(AudioIssue.READ_TIMEOUT, AudioIssue.ROUTE_CHANGED, AudioIssue.UNMUTED,
                AudioIssue.WRITE_BACKLOG, AudioIssue.UNKNOWN)) {
            val route = FakeRoute().apply { failureCode = issue; lost = true }
            val run = Run(route, remote = true)
            run.begin()
            run.await()
            assertEquals(issue, run.voice.audioIssue)
            assertEquals(issue.label, run.result)
            assertEquals(1, route.closed)
            assertTrue(run.events.none { it.getString("type") == "input_audio_buffer.append" })
        }
    }

    @Test fun stopNetworkErrorAndRouteLossAllReleaseOnce() {
        for (reason in listOf("local","network","route")) {
            val route = FakeRoute()
            val run = Run(route)
            run.begin()
            run.waitForFrame()
            when (reason) {
                "local" -> run.voice.stop()
                "network" -> run.voice.onFailure(run, Exception("private details"), null)
                else -> route.lost = true
            }
            run.await()
            run.voice.stop()
            assertFalse(run.result.contains("private details"))
            assertTrue(run.cancelled)
            assertEquals(1, route.closed)
            assertArrayEquals(ByteArray(640) { 7 }, Base64.getDecoder().decode(run.events[2].getString("audio")))
        }
    }

    @Test fun onlyUserCanStartAndLeavingScreenStopsAudio() {
        val root = File("src/main/java/com/tianshangfei/mobileuse")
        val ui = File(root,"phone/PhoneActivity.kt").readText()
        assertFalse(ui.contains("Intent.ACTION_DIAL"))
        assertFalse(ui.contains("拨打号码"))
        assertTrue(ui.contains("key.resolve(key.defaultVoice)"))
        assertFalse(ui.contains("Intent.ACTION_CALL"))
        assertTrue(ui.substringAfter("override fun onPause()").substringBefore("super.onPause()").contains("stop()"))
        assertTrue(ui.contains("FLAG_SECURE"))
        assertFalse(File(root, "ActionExecutor.kt").readText().contains("openVoiceCall"))
    }

    @Test fun unconfirmedWritesCannotTurnTheOpeningIntoDeliveredSpeech() {
        val transcript = Transcript()
        val run = Run(FakeRoute().apply { backlog = -1 }, true, transcript)
        run.begin()
        run.line()
        run.playLine()
        run.voice.stop()
        run.await()
        assertEquals(Transcript.Delivery.STARTED, transcript.snapshot().single().delivery)
    }

    @Test fun outboundRecordingIncludesGreetingButOmitsPreNoticeCallerAudio() {
        val tape = CallTape(true)
        val run = Run(FakeRoute(hello = true), true, tape = tape)
        run.begin()
        assertEquals("快递收到了，谢谢啦。", run.line())
        run.playLine()
        run.voice.stop()
        run.await()
        val recording = tape.finish()
        val bytes = recording.pages.reduce { a, b -> a + b }.copyOf(recording.size)
        val left = bytes.indices.filter { it % 4 < 2 && bytes[it] != 0.toByte() }
        val right = bytes.indices.filter { it % 4 >= 2 && bytes[it] != 0.toByte() }
        assertTrue(right.isNotEmpty())
        assertTrue(left.first() > right.last())
        assertTrue(left.all { bytes[it] == 7.toByte() })
    }

    @Test fun evenAShortNoticeKeepsListeningUntilTheAgentEndsIt() {
        val transcript = Transcript()
        val run = Run(FakeRoute(), true, transcript)
        run.begin()
        assertEquals("快递收到了，谢谢啦。", run.line())
        assertFalse(run.voice.firstSentenceSent)
        run.playLine()
        assertTrue(run.voice.firstSentenceSent)
        assertFalse(run.done.await(1450, TimeUnit.MILLISECONDS))
        run.voice.onMessage(run, """{"type":"conversation.item.input_audio_transcription.completed","text":"哪件快递？"}""")
        assertEquals("哪件快递？", transcript.snapshot().last().text)
        assertEquals(Transcript.Delivery.SENT, transcript.snapshot().first().delivery)
        run.voice.stop()
        run.await()
        assertEquals(1, run.route!!.closed)
    }

    @Test fun silentOrUnconfirmedSpeechDoesNotClaimSuccessOrHangUp() {
        for (silent in listOf(true, false)) {
            val run = Run(FakeRoute().apply { backlog = if (silent) 0 else -1 }, true, Transcript())
            run.begin()
            run.line()
            run.voice.onMessage(run, delta("first", ByteArray(960) { if (silent) 0 else 3 }).toString())
            run.voice.onMessage(run, """{"type":"response.output_audio.done"}""")
            assertTrue(run.heard.await(2, TimeUnit.SECONDS))
            assertFalse(run.voice.firstSentenceSent)
            assertFalse(run.cancelled)
            run.voice.stop()
            run.await()
        }
    }
}
