package com.tianshangfei.mobileuse.phone

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

/** Separate from the two short live captions and the task's limited remote result. */
internal class Transcript {
    enum class Delivery { UNKNOWN, STARTED, SENT }
    data class Line(val assistant: Boolean, val text: String, val partial: Boolean,
                    val delivery: Delivery = Delivery.UNKNOWN) {
        fun label(): String = when {
            !assistant -> if (partial) "对方 · 片段" else "对方"
            delivery == Delivery.UNKNOWN -> "我方 AI · 未确认播出"
            delivery == Delivery.STARTED -> "我方 AI · 可能没说完"
            partial -> "我方 AI · 文字不全"
            else -> "我方 AI"
        }
    }
    private val responses = mutableMapOf<String, Int>()
    private val audio = mutableMapOf<String, Delivery>()
    private var greetingIndex = -1
    private var greetingId: String? = null
    private val lines = mutableListOf<Line>()
    private var incoming = -1
    private var outgoing = -1
    private var responseId = ""
    private val retired = mutableSetOf<String>()
    private var length = 0
    private var truncated = false

    private fun write(index: Int, assistant: Boolean, text: String, partial: Boolean): Int {
        if (index < 0 && (text.isEmpty() || lines.size >= 512)) {
            if (text.isNotEmpty()) truncated = true
            return -1
        }
        if (index >= 0) length -= lines[index].text.length
        val part = text.take(64000 - length)
        if (part.length < text.length) truncated = true
        length += part.length
        val line = Line(assistant, part, partial || part.length < text.length,
            lines.getOrNull(index)?.delivery ?: Delivery.UNKNOWN)
        if (index >= 0) lines[index] = line else lines.add(line)
        return if (index < 0) lines.lastIndex else index
    }

    @Synchronized fun greeting(text: String) {
        if (greetingIndex < 0) greetingIndex = write(-1, true, text, false)
    }

    // Text and PCM arrive independently, sometimes with the final text after audio.done.
    @Synchronized fun playback(id: String, first: Boolean, delivered: Boolean) {
        val state = if (delivered) Delivery.SENT else Delivery.STARTED
        if (first && greetingIndex >= 0) {
            greetingId = id.takeIf { it.isNotBlank() }
            lines[greetingIndex] = lines[greetingIndex].copy(delivery = state)
            return
        }
        if (id.isBlank() || id == greetingId || audio.size >= 512 && id !in audio) return
        audio[id] = state
        responses[id]?.let { lines[it] = lines[it].copy(delivery = state) }
    }

    @Synchronized fun report(): JSONArray = JSONArray().apply {
        lines.takeLast(12).forEach { line ->
            put(JSONObject().put("role", if (line.assistant) "assistant" else "caller")
                .put("text", line.text.take(320)).put("partial", line.partial || line.text.length > 320)
                .apply { if (line.assistant) put("delivery", line.delivery.name.lowercase()) })
        }
    }

    @Synchronized fun accept(frame: JSONObject) {
        val type = frame.getString("type")
        fun text() = listOf("transcript", "text", "delta", "content").firstNotNullOfOrNull {
            (frame.opt(it) as? String)?.takeIf(String::isNotEmpty)
        }
        when (type) {
            "conversation.item.input_audio_transcription.started" -> {
                incoming = -1
                if (outgoing >= 0 && responseId.isNotEmpty()) retire(responseId)
                outgoing = -1
            }
            "conversation.item.input_audio_transcription.delta",
            "conversation.item.input_audio_transcription.completed" -> {
                val done = type.endsWith(".completed")
                val value = text() ?: lines.getOrNull(incoming)?.text ?: return
                incoming = write(incoming, false, value, !done)
                if (done) incoming = -1
            }
            "response.output_audio_transcript.delta", "response.output_audio_transcript.done",
            "response.output_text.delta", "response.output_text.done" -> {
                val id = frame.optString("response_id")
                if (id in retired || id == greetingId) return
                if (id.isNotEmpty() && id != responseId) {
                    retire(responseId)
                    outgoing = -1
                    responseId = id
                }
                val done = type.endsWith(".done")
                val previous = lines.getOrNull(outgoing)?.text.orEmpty()
                val value = if (done) text() ?: previous else previous + (text() ?: return)
                outgoing = write(outgoing, true, value, !done)
                if (outgoing >= 0 && id.isNotEmpty()) {
                    responses[id] = outgoing
                    audio[id]?.let { lines[outgoing] = lines[outgoing].copy(delivery = it) }
                }
                if (done) {
                    retire(responseId)
                    outgoing = -1
                }
            }
            "response.done" -> {
                // Some responses carry the final caption only on a completed audio item.
                val response = frame.optJSONObject("response") ?: return
                val id = response.optString("id")
                if (id.isBlank() || id in retired || id == greetingId ||
                    response.optString("status") != "completed") return
                val items = response.optJSONArray("output") ?: return
                val caption = StringBuilder()
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    if (item.optString("role") != "assistant") continue
                    val content = item.optJSONArray("content") ?: continue
                    for (j in 0 until content.length()) {
                        val part = content.optJSONObject(j) ?: continue
                        if (part.optString("type") in setOf("audio", "output_audio")) {
                            (part.opt("transcript") as? String)?.let { caption.append(it) }
                        }
                    }
                }
                if (caption.isNotBlank()) accept(JSONObject().put("type", "response.output_text.done")
                    .put("response_id", id).put("text", caption.toString()))
            }
            "response.canceled" -> {
                val id = frame.optString("response_id")
                retire(id)
                if (id.isEmpty() || id == responseId) {
                    retire(responseId)
                    outgoing = -1
                }
            }
        }
    }

    private fun retire(id: String) {
        if (id.isNotEmpty()) retired.add(id)
        if (retired.size > 128) retired.remove(retired.first())
    }

    @Synchronized fun snapshot(): List<Line> = lines.toList() +
        if (truncated) listOf(Line(true, "（已达本机转写上限，记录不完整）", true)) else emptyList()
}

internal data class CallRecord(
    val time: Long, val tail: String, val keepText: Boolean, val seconds: Long,
    val outcome: String, val lines: List<Transcript.Line>, val id: String = UUID.randomUUID().toString(),
    val answeredTime: Long = 0L,
    val audio: String = "legacy",
    val soundHint: String? = null,
) {
    fun summary(): String = when (val result = outcome.substringBefore(" · ")) {
        "对方挂断", "本机挂断", "本人接手", "未接通", "线路忙", "通话被拒绝", "通话受限", "挂断方不明", "已取消" -> result
        else -> if (seconds > 0 || answeredTime > 0) "通话结束" else "接通情况不明"
    }

    fun preview(): String {
        val first = lines.lastOrNull { !it.assistant || it.delivery == Transcript.Delivery.SENT }
            ?: lines.firstOrNull() ?: return if (seconds > 0) "没有保存通话原文" else ""
        return first.label() + "  " + first.text
    }

    fun encode(): String = JSONObject().put("time", time).put("tail", tail.takeLast(4))
        .put("audio", audio).put("soundHint", soundHint)
        .put("answeredTime", answeredTime).put("keepText", keepText).put("seconds", seconds)
        .put("outcome", outcome).put("lines", JSONArray().apply {
            if (keepText) lines.forEach { put(JSONArray().put(it.assistant).put(it.text).put(it.partial).put(it.delivery.name)) }
        }).toString()

    companion object {
        fun decode(id: String, data: String): CallRecord {
            val obj = JSONObject(data)
            val lines = obj.getJSONArray("lines")
            return CallRecord(obj.getLong("time"), obj.getString("tail"),
                obj.optBoolean("keepText", obj.opt("goal") is String), obj.getLong("seconds"), obj.getString("outcome"),
                List(lines.length()) { i ->
                    val row = lines.getJSONArray(i)
                    Transcript.Line(row.getBoolean(0), row.getString(1), row.getBoolean(2),
                        Transcript.Delivery.values().firstOrNull { it.name == row.optString(3) }
                            ?: Transcript.Delivery.UNKNOWN)
                }, id, obj.optLong("answeredTime"), obj.optString("audio", "legacy"),
                obj.opt("soundHint") as? String)
        }

        fun result(state: String, answered: Boolean): String = when (state) {
            "ended" -> "通话结束"
            "ended_by_agent" -> if (answered) "助手请求挂断" else "取消拨号"
            "not_connected", "no_answer" -> "未接通"
            "user_takeover" -> "本人接手"
            "cancelled" -> "已取消"
            "multiple_calls", "call_interrupted" -> "通话被打断"
            "time_limit" -> "已达时限"
            "mute_failed" -> "静音失败"
            "helper_lost" -> "后台助手断开"
            "voice_stopped" -> "语音已停止"
            else -> "状态未确认，请检查系统电话"
        }
    }
}

/** Local only. No system call log or Relay access. All records share a single ordered I/O queue. */
internal object CallHistory {
    const val LIMIT = 100
    private val io = Executors.newSingleThreadExecutor()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private fun prefs(c: Context) = c.getSharedPreferences("phone_history", Context.MODE_PRIVATE)
    private fun settings(c: Context) = c.getSharedPreferences("agent_calls", Context.MODE_PRIVATE)
    // Already-authorized 0.20.0 installations need to opt in before saving text.
    fun keepText(c: Context) = settings(c).getBoolean("keep_text", !AgentAccess.enabled(c))
    fun setKeepText(c: Context, value: Boolean) = settings(c).edit().putBoolean("keep_text", value).apply()
    private val cipher = PhoneCipher("phone.history.v1")
    private var listener: (() -> Unit)? = null
    fun listen(onChange: (() -> Unit)?) { listener = onChange }

    fun keepAudio(c: Context) = settings(c).getBoolean("keep_audio", true)
    fun setKeepAudio(c: Context, value: Boolean) = settings(c).edit().putBoolean("keep_audio", value).apply()
    fun notice(c: Context) = (if (keepAudio(c)) "本机会加密保存双方录音。" else "本机不保存录音。") +
        if (keepText(c)) "本机会加密保存双方原文。" else "本机不保存原文。"

    private val recordingKey = PhoneCipher("phone.audio.v1")
    private fun store(c: Context) = CallAudioStore(java.io.File(c.noBackupFilesDir, "call-audio"), recordingKey::encryptionKey)

    fun playback(c: Context, id: String): CallAudioStore.Playback =
        CallAudioStore.Playback(store(c).open(id))

    fun add(context: Context, record: CallRecord, tape: CallTape) {
        val app = context.applicationContext
        val pcm = tape.finish()
        val key = record.time.toString() + "-" + record.id
        io.execute {
            val saved = runCatching {
                val files = store(app)
                val audio = when {
                    !tape.enabled || !keepAudio(app) -> "off"
                    pcm.size == 0 -> "empty"
                    runCatching { files.save(key, pcm) }.isSuccess -> "saved"
                    else -> "failed"
                }
                val entry = record.copy(audio = audio, soundHint = tape.signal().hint())
                val p = prefs(app)
                val edit = p.edit().putString(key, cipher.encrypt(entry.encode()))
                (p.all.keys + key).sortedDescending().drop(LIMIT).forEach { edit.remove(it) }
                edit.commit()
            }.getOrDefault(false)
            pcm.clear()
            val clean = runCatching {
                val files = store(app)
                if (!saved) files.remove(key)
                files.prune(prefs(app).all.keys)
            }.getOrDefault(false)
            settings(app).edit().putBoolean("write_failed", !saved || !clean).apply()
            main.post { listener?.invoke() }
        }
    }

    fun load(context: Context, limit: Int, callback: (List<CallRecord>, Boolean, Boolean) -> Unit) {
        val app = context.applicationContext
        io.execute {
            var error = settings(app).getBoolean("write_failed", false)
            val all = prefs(app).all.toSortedMap(reverseOrder())
            if (!runCatching { store(app).prune(all.keys) }.getOrDefault(false)) error = true
            val entries = all.entries.take(limit).mapNotNull { (id, value) ->
                runCatching { CallRecord.decode(id, cipher.decrypt(value as String)) }
                    .onFailure { error = true }.getOrNull()
            }
            main.post { callback(entries, all.size > limit, error) }
        }
    }

    fun delete(context: Context, id: String?, callback: (Boolean) -> Unit) {
        val app = context.applicationContext
        io.execute {
            val edit = prefs(app).edit()
            val ok = runCatching {
                val removed = (if (id == null) edit.clear() else edit.remove(id)).commit()
                removed && store(app).prune(prefs(app).all.keys)
            }.getOrDefault(false)
            if (id == null && ok) settings(app).edit().remove("write_failed").apply()
            main.post { callback(ok) }
        }
    }
}
