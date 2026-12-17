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
        repeat(4) { audio.accept(delta("a", ByteArray(48000))) }
        assertThrows(IllegalArgumentException::class.java) { audio.accept(delta("a", ByteArray(2))) }
    }

    private class FakeRoute(val result: String = "direct") : VoiceRoute {
        var closed = 0
        var frames = 0
        @Volatile var lost = false
        override fun open() = result
        override fun exchange(output: ReplyAudio.Output): ByteArray? {
            frames++
            return if (lost) null else ByteArray(640) { 7 }
        }
        override fun close() { closed++ }
    }

    private inner class Run(val route: FakeRoute?, remote: Boolean = false, transcript: Transcript? = null) : WebSocket.Factory, WebSocket {
        val events = CopyOnWriteArrayList<JSONObject>()
        val done = CountDownLatch(1)
        val sent = CountDownLatch(1)
        val voice = VoiceSession(route, "模拟测试", {}, { result = it; done.countDown() }, this, remote = remote, transcript = transcript)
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
            if (event.getString("type") == "input_audio_buffer.append") sent.countDown()
            return true
        }
        override fun send(bytes: ByteString) = false
        override fun cancel() { cancelled = true }
        override fun close(code: Int, reason: String?) = true
        override fun queueSize() = 0L
        override fun request() = error("unused")
        fun begin() = voice.start("offline-test")
        fun await() = assertTrue(done.await(3, TimeUnit.SECONDS))
        fun waitForFrame() = assertTrue(sent.await(3, TimeUnit.SECONDS))
    }

    @Test fun connectionTestOnlySendsSilenceAndWaitsForAudio() {
        val run = Run(null)
        run.begin()
        run.waitForFrame()
        assertEquals(1, run.done.count.toInt())
        run.voice.onMessage(run, delta("test", byteArrayOf(1, 2)).toString())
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

    @Test fun remoteCallSendsSilenceUntilGreetingPlayed() {
        val run = Run(FakeRoute(), remote = true)
        run.begin()
        run.waitForFrame()
        assertTrue(run.events[1].getString("text").contains("AI"))
        assertArrayEquals(ByteArray(640), Base64.getDecoder().decode(run.events[2].getString("audio")))
        run.voice.onMessage(run, delta("greeting", ByteArray(960) { 1 }).toString())
        run.voice.onMessage(run, """{"type":"response.output_audio.done"}""")
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < until && run.events.none { it.optString("audio") == Base64.getEncoder().encodeToString(ByteArray(640) { 7 }) }) {
            Thread.sleep(20)
        }
        run.voice.stop()
        run.await()
        assertArrayEquals(ByteArray(640) { 7 }, Base64.getDecoder().decode(run.events.last().getString("audio")))
    }

    @Test fun transcriptReceivesFullTextEvenBetweenCaptionRefreshes() {
        for (remote in listOf(true, false)) {
            val transcript = Transcript()
            val run = Run(FakeRoute(), remote, transcript)
            run.begin()
            run.waitForFrame()
            assertTrue(run.events[1].getString("text").contains("保存"))
            val original = "对方原文".repeat(100)
            run.voice.onMessage(run, JSONObject().put("type", "conversation.item.input_audio_transcription.completed")
                .put("transcript", original).toString())
            run.voice.onMessage(run, """{"type":"response.output_text.delta","delta":"收到"}""")
            run.voice.onMessage(run, """{"type":"response.output_text.done"}""")
            run.voice.stop()
            run.await()
            assertEquals(listOf(original, "收到"), transcript.snapshot().map { it.text })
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
        assertTrue(ui.contains("Intent.ACTION_DIAL"))
        assertFalse(ui.contains("Intent.ACTION_CALL"))
        assertTrue(ui.substringAfter("override fun onPause()").substringBefore("super.onPause()").contains("stop()"))
        assertTrue(ui.contains("FLAG_SECURE"))
        assertFalse(File(root, "ActionExecutor.kt").readText().contains("openVoiceCall"))
    }
}
