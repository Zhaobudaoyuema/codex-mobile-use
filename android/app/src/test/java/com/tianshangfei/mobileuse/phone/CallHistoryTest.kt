package com.tianshangfei.mobileuse.phone

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.AEADBadTagException

class CallHistoryTest {
    private fun Transcript.event(type: String, delta: String = "", id: String = "") {
        accept(JSONObject().put("type", type).put("delta", delta).put("response_id", id))
    }

    @Test fun longRevisedTurnsAreNotClippedToCaptionWindow() {
        val t = Transcript()
        val text = "确认下一次营业时间。".repeat(42)
        val input = "conversation.item.input_audio_transcription."
        t.event(input + "started")
        t.event(input + "delta", "确认")
        t.event(input + "delta", text)
        t.event("response.output_text.delta", "明", "r1")
        t.accept(JSONObject().put("type", input + "completed").put("transcript", text + "谢谢"))
        t.event("response.output_text.delta", "天", "r1")
        t.event("response.output_text.done", "", "r1")
        t.event(input + "started")
        t.event(input + "completed", "好的")
        t.event("response.output_text.done", "再见", "r2")
        assertEquals(listOf(Transcript.Line(false, text + "谢谢", false), Transcript.Line(true, "明天", false),
            Transcript.Line(false, "好的", false), Transcript.Line(true, "再见", false)), t.snapshot())
    }

    @Test fun interruptedOutputKeepsFragmentAndIgnoresLateCompletion() {
        val t = Transcript()
        t.greeting("开场")
        t.event("response.output_text.delta", "上午", "first")
        t.event("response.canceled", id = "first")
        t.event("response.output_text.done", "上午八点", "first")
        t.event("conversation.item.input_audio_transcription.delta", "稍等")
        assertEquals(listOf(Transcript.Line(true, "开场", false), Transcript.Line(true, "上午", true),
            Transcript.Line(false, "稍等", true)), t.snapshot())
    }

    @Test fun historyRoundTripAndOptOutDiscardSensitiveFields() {
        val r = CallRecord(100L, "1234", true, 12L, "通话结束",
            listOf(Transcript.Line(false, "明天\n八点", false)))
        assertEquals(r, CallRecord.decode(r.id, r.encode()))
        val disabled = r.copy(keepText = false, tail = "13800001234").encode()
        for (value in listOf("明天", "询问时间", "1380000")) assertFalse(disabled.contains(value))
        assertEquals("1234", CallRecord.decode(r.id, disabled).tail)
        assertTrue(CallRecord.decode(r.id, disabled).lines.isEmpty())
        assertFalse(CallRecord.decode(r.id, disabled).keepText)
    }

    @Test fun encryptedHistoryRejectsWrongKeyAndModifiedCiphertext() {
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }
        val key = aes.generateKey()
        val cipher = PhoneCipher("test")
        val text = "第一句话\n第二句话，勿泄露"
        val encoded = cipher.encrypt(text, key)
        assertFalse(encoded.contains(text))
        assertNotEquals(encoded, cipher.encrypt(text, key))
        assertEquals(text, cipher.decrypt(encoded, key))
        assertThrows(AEADBadTagException::class.java) { cipher.decrypt(encoded, aes.generateKey()) }
        val bytes = Base64.getDecoder().decode(encoded)
        bytes[15] = (bytes[15].toInt() xor 1).toByte()
        assertThrows(AEADBadTagException::class.java) { cipher.decrypt(Base64.getEncoder().encodeToString(bytes), key) }
    }

    @Test fun retainedTextIsDisclosedAndUnknownCallsStayUnknown() {
        val saved = DuplexProtocol.firstLine(remote = true, retain = true, replying = true)
        assertTrue(saved.contains("保存") && saved.contains("转成文字给机主"))
        assertFalse(DuplexProtocol.firstLine(remote = true, retain = false, replying = false).contains("保存"))
        assertEquals("未接通", CallRecord.result("no_answer", false))
        assertEquals("本人接手", CallRecord.result("user_takeover", true))
        assertTrue(CallRecord.result("disconnect_unconfirmed_check_system_dialer", true).contains("未确认"))
    }

    @Test fun audioBeforeOrAfterTextNeverPromotesAnotherReply() {
        val t = Transcript()
        t.greeting("您好")
        t.playback("a", true, false)
        assertEquals("started", t.report().getJSONObject(0).getString("delivery"))
        t.playback("a", true, true)
        t.event("response.output_text.done", "重复开场", "a")
        t.event("conversation.item.input_audio_transcription.completed", "什么事")
        t.playback("b", false, true)
        t.event("response.output_audio_transcript.done", "问一下营业时间", "b")
        t.event("response.output_text.done", "未说完", "c")
        t.playback("c", false, false)
        t.event("response.canceled", id = "c")
        t.event("response.output_text.done", "还没播", "d")
        val report = t.report()
        assertEquals(5, report.length())
        assertEquals("sent", report.getJSONObject(0).getString("delivery"))
        assertEquals("caller", report.getJSONObject(1).getString("role"))
        assertEquals("sent", report.getJSONObject(2).getString("delivery"))
        assertEquals("started", report.getJSONObject(3).getString("delivery"))
        assertEquals("unknown", report.getJSONObject(4).getString("delivery"))
    }

    @Test fun oldRecordsHideGoalAndTechnicalDetailsWithoutInventingSpeech() {
        val old = JSONObject().put("time", 10L).put("tail", "1234").put("seconds", 15L)
            .put("source", "电脑名字").put("outcome", "对方挂断 · 其他诊断信息").put("goal", "仅仅是计划")
            .put("lines", org.json.JSONArray("[[true, \"有文字\", false]]"))
        val record = CallRecord.decode("key", old.toString())
        assertEquals("对方挂断", record.summary())
        assertEquals(0L, record.answeredTime)
        assertTrue(record.keepText)
        assertFalse(record.encode().contains("仅仅是计划"))
        assertFalse(record.encode().contains("电脑名字"))
        assertTrue(record.preview().contains("未确认播出"))
        assertFalse(record.preview().contains("计划"))
        val recent = record.copy(answeredTime = 2000L,
            lines = listOf(Transcript.Line(true, "新内容", false, Transcript.Delivery.SENT)))
        assertEquals(recent, CallRecord.decode("key", recent.encode()))
    }

    @Test fun remoteResultBoundedSeparatelyFromLocalCopy() {
        val t = Transcript()
        repeat(14) { t.event("conversation.item.input_audio_transcription.completed", "字".repeat(450)) }
        assertEquals(12, t.report().length())
        assertTrue(t.report().getJSONObject(0).getBoolean("partial"))
        assertEquals(320, t.report().getJSONObject(0).getString("text").length)
        assertEquals(450, t.snapshot().first().text.length)
    }

    @Test fun completedAudioItemProvidesMissingCaptionExactlyOnce() {
        val t = Transcript()
        val frame = JSONObject("""{"type":"response.done","response":{"id":"answer","status":"completed",
            "output":[{"role":"assistant","content":[{"type":"audio","transcript":"几点开门？"}]}]}}""")
        t.accept(frame)
        t.accept(frame)
        assertEquals("几点开门？", t.snapshot().single().text)
        assertEquals(Transcript.Delivery.UNKNOWN, t.snapshot().single().delivery)
        t.playback("answer", false, true)
        assertEquals(Transcript.Delivery.SENT, t.snapshot().single().delivery)
    }
}
