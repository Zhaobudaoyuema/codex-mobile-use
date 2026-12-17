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
    data class Line(val assistant: Boolean, val text: String, val partial: Boolean)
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
        val line = Line(assistant, part, partial)
        if (index >= 0) lines[index] = line else lines.add(line)
        return if (index < 0) lines.lastIndex else index
    }

    @Synchronized fun greeting(text: String) {
        if (lines.isEmpty()) write(-1, true, text, false)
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
            "response.output_text.delta", "response.output_text.done" -> {
                val id = frame.optString("response_id")
                if (id in retired) return
                if (id.isNotEmpty() && id != responseId) {
                    retire(responseId)
                    outgoing = -1
                    responseId = id
                }
                val done = type.endsWith(".done")
                val previous = lines.getOrNull(outgoing)?.text.orEmpty()
                val value = if (done) text() ?: previous else previous + (text() ?: return)
                outgoing = write(outgoing, true, value, !done)
                if (done) {
                    retire(responseId)
                    outgoing = -1
                }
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
    val time: Long, val tail: String, val source: String, val goal: String?, val seconds: Long,
    val outcome: String, val lines: List<Transcript.Line>, val id: String = UUID.randomUUID().toString(),
) {
    fun encode(): String = JSONObject().put("time", time).put("tail", tail.takeLast(4))
        .put("source", source.take(80)).put("goal", goal).put("seconds", seconds)
        .put("outcome", outcome).put("lines", JSONArray().apply {
            if (goal != null) lines.forEach { put(JSONArray().put(it.assistant).put(it.text).put(it.partial)) }
        }).toString()

    companion object {
        fun decode(id: String, data: String): CallRecord {
            val obj = JSONObject(data)
            val lines = obj.getJSONArray("lines")
            return CallRecord(obj.getLong("time"), obj.getString("tail"), obj.getString("source"),
                obj.opt("goal") as? String, obj.getLong("seconds"), obj.getString("outcome"),
                List(lines.length()) { i ->
                    val row = lines.getJSONArray(i)
                    Transcript.Line(row.getBoolean(0), row.getString(1), row.getBoolean(2))
                }, id)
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

/** No system call log, no audio, no Relay access. All records share a single ordered I/O queue. */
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

    fun add(context: Context, record: CallRecord) {
        val app = context.applicationContext
        io.execute {
            val saved = runCatching {
                val key = record.time.toString() + "-" + record.id
                val p = prefs(app)
                val edit = p.edit().putString(key, cipher.encrypt(record.encode()))
                (p.all.keys + key).sortedDescending().drop(LIMIT).forEach { edit.remove(it) }
                edit.commit()
            }.getOrDefault(false)
            settings(app).edit().putBoolean("write_failed", !saved).apply()
            main.post { listener?.invoke() }
        }
    }

    fun load(context: Context, limit: Int, callback: (List<CallRecord>, Boolean, Boolean) -> Unit) {
        val app = context.applicationContext
        io.execute {
            var error = settings(app).getBoolean("write_failed", false)
            val all = prefs(app).all.toSortedMap(reverseOrder())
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
            val ok = (if (id == null) edit.clear() else edit.remove(id)).commit()
            if (id == null && ok) settings(app).edit().remove("write_failed").apply()
            main.post { callback(ok) }
        }
    }
}
