package com.tianshangfei.mobileuse.phone

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.tianshangfei.mobileuse.CallAudioCheck
import com.tianshangfei.mobileuse.R
import com.tianshangfei.mobileuse.background.BackgroundHelperHub

/** Local screen only: never accept tasks, numbers, keys or consent from an Intent. */
class PhoneActivity : Activity() {
    private val key by lazy { VoiceKey(this) }
    private var session: VoiceSession? = null
    private var voiceTest: VoiceSession? = null
    private lateinit var testButton: TextView
    private lateinit var testResult: TextView
    private lateinit var status: TextView
    private lateinit var action: TextView
    private lateinit var content: LinearLayout
    private lateinit var goal: EditText
    private lateinit var live: LinearLayout
    private lateinit var heard: TextView
    private lateinit var spoken: TextView
    private lateinit var scroll: ScrollView
    private lateinit var access: TextView
    private lateinit var keyButton: TextView
    private lateinit var settings: LinearLayout
    private lateinit var manual: LinearLayout
    private lateinit var mode: TextView
    private lateinit var helperState: TextView
    private lateinit var simState: TextView
    private lateinit var history: LinearLayout
    private lateinit var clear: TextView
    private var limit = 10
    private var loadGeneration = 0
    private var detail: AlertDialog? = null
    private var playback: RecordingPlayer? = null
    private var foreground = false
    private var confirmation: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val root = column().apply {
            fitsSystemWindows = true
            setBackgroundColor(getColor(R.color.screen))
            setPadding(dp(18), dp(8), dp(18), dp(14))
        }
        root.addView(row().apply {
            addView(label("‹ 返回", 15, R.color.text_secondary).tap { finish() })
            addView(label("AI 电话", 19, bold = true).apply { gravity = Gravity.CENTER }, weight())
            mode = label("管理", 14, R.color.text_secondary).tap { showManual(manual.visibility != View.VISIBLE) }
            addView(mode)
        })
        content = column()
        live = column().apply {
            visibility = View.GONE
            addView(label("本次实时字幕", 20, bold = true))
            addView(label("对方", 14, R.color.text_secondary))
            heard = label("等待对方说话…", 18)
            addView(heard)
            addView(label("AI 助手", 14, R.color.accent_dark))
            spoken = label("正在连接…", 18, bold = true)
            addView(spoken)
            addView(label("字幕仅供参考。切换通话前请先停止 AI，回到系统电话取消静音。", 13, R.color.text_secondary))
        }
        scroll = ScrollView(this).apply {
            addView(column().apply { addView(content); addView(live) })
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        settings = column()
        manual = column().apply { visibility = View.GONE }
        content.addView(settings)
        content.addView(manual)
        card("自动外拨", settings).apply {
            access = button(AgentAccess.label(this@PhoneActivity)) {
                AgentAccess.configure(this@PhoneActivity, access, status)
            }.apply {
                background = rounded(R.color.control_primary, 13)
                setTextColor(getColor(R.color.surface))
            }
            addView(access)
        }
        card("服务与隐私", manual).apply {
            keyButton = setting("豆包 · Seeduplex 3.0") { editKey() }
            helperState = setting("无线调试助手") {
                startActivity(Intent(this@PhoneActivity, com.tianshangfei.mobileuse.wireless.WirelessDebugActivity::class.java))
            }
            simState = setting("默认通话卡") {
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
                    .onFailure { status.text = "请在系统设置中指定默认通话卡" }
            }
            addView(retentionSwitch("保存双方通话录音", CallHistory.keepAudio(this@PhoneActivity)) {
                CallHistory.setKeepAudio(this@PhoneActivity, it)
                status.text = if (it) "新通话将在本机加密保存录音" else "不再保存新录音，已有录音不变"
            })
            addView(retentionSwitch("保存双方通话原文", CallHistory.keepText(this@PhoneActivity)) {
                CallHistory.setKeepText(this@PhoneActivity, it)
                status.text = if (it) "新通话将加密保存原文" else "不再保存新原文，已有记录不变"
            })
            addView(row().apply {
                testButton = label("测试语音连接", 14, R.color.accent_dark).tap { toggleVoiceTest() }
                addView(testButton, weight())
                addView(label("检测通话能力", 14, R.color.text_secondary).tap {
                    CallAudioCheck.show(this@PhoneActivity, it)
                }, weight())
            })
            testResult = label("", 14).apply {
                visibility = View.GONE
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                background = rounded(R.color.surface_subtle, 12)
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            addView(testResult)
        }
        settings.addView(row().apply {
            addView(label("通话记录", 17, bold = true), weight())
            clear = label("清空", 14, R.color.accent_dark).tap { confirmDelete(null) }
            clear.visibility = View.GONE
            addView(clear)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        history = column().apply {
            background = rounded(R.color.surface, 18)
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        settings.addView(history)
        settings.addView(label("最近 ${CallHistory.LIMIT} 通在本机加密保存。AI 通话默认录音，可在管理中关闭。录音文件不上传。通话由豆包处理，双方文字会返回发起外拨的助手。", 12, R.color.text_secondary))
        val instructions = label("仅用于已接通的电话。请先征得对方同意，并在系统电话中静音。", 14, R.color.text_secondary)
        card("手动接管当前通话").apply {
            goal = input("例如，问清快递放在哪里，请对方稍后再联系。",
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, 500)
            goal.minLines = 2
            goal.maxLines = 4
            addView(goal)
            addView(instructions)
        }
        status = label("", 13, R.color.text_secondary).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    visibility = if (s.isNullOrBlank()) View.GONE else View.VISIBLE
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
        }
        root.addView(status)
        action = label("让 AI 接管当前通话", 16, R.color.surface, true).tap {
            if (session != null) stop() else confirm()
        }
        action.background = rounded(R.color.control_primary, 16)
        action.visibility = View.GONE
        root.addView(action, LinearLayout.LayoutParams(-1, dp(52)))
        setContentView(root)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != AgentAccess.REQUEST) return
        if (grantResults.size == 2 && grantResults.all { it == android.content.pm.PackageManager.PERMISSION_GRANTED })
            AgentAccess.apply(this, access, status, true)
        else status.text = "未授权电话权限，无法启用外拨"
    }

    private fun retentionSwitch(title: String, initial: Boolean, changed: (Boolean) -> Unit) =
        android.widget.Switch(this).apply {
            text = title
            setTextColor(getColor(R.color.text_primary))
            textSize = 15f
            minimumHeight = dp(48)
            setPadding(dp(4), 0, dp(4), 0)
            isChecked = initial
            filterTouchesWhenObscured = true
            setOnCheckedChangeListener { _, checked ->
                if (display?.displayId == android.view.Display.DEFAULT_DISPLAY) changed(checked)
            }
        }

    private fun LinearLayout.setting(name: String, onClick: () -> Unit): TextView {
        val value = label("", 14, R.color.text_secondary).apply { maxWidth = dp(145) }
        addView(row().apply {
            minimumHeight = dp(48)
            addView(label(name, 15), weight())
            addView(value)
            filterTouchesWhenObscured = true
            setBackgroundResource(android.R.drawable.list_selector_background)
            setOnClickListener { onClick() }
        })
        addView(View(this@PhoneActivity).apply { setBackgroundColor(getColor(R.color.divider)) },
            LinearLayout.LayoutParams(-1, dp(1)))
        return value
    }

    internal fun refreshSettings() {
        keyButton.text = keyLabel()
        access.text = AgentAccess.label(this)
        val ready = BackgroundHelperHub.get(this).ready
        helperState.text = if (ready) "已连接  ›" else "去连接  ›"
        helperState.setTextColor(getColor(if (ready) R.color.status_ok else R.color.status_attention))
        simState.text = if (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) "授权后检测  ›" else runCatching {
            val sim = getSystemService(android.telecom.TelecomManager::class.java)?.getDefaultOutgoingPhoneAccount("tel")
            val radio = sim?.let { getSystemService(android.telephony.TelephonyManager::class.java)?.createForPhoneAccountHandle(it) }
            when {
                radio == null -> "设置 → 移动网络  ›"
                radio.isNetworkRoaming -> "漫游中  ›"
                else -> radio.simOperatorName.orEmpty().take(10).ifBlank { "已设置" } + "  ›"
            }
        }.getOrDefault("查看设置  ›")
    }

    private fun showManual(show: Boolean) {
        if (session != null || voiceTest != null) return
        manual.visibility = if (show) View.VISIBLE else View.GONE
        settings.visibility = if (show) View.GONE else View.VISIBLE
        mode.text = if (show) "记录" else "管理"
        action.visibility = manual.visibility
        status.text = ""
        scroll.scrollTo(0, 0)
        if (!show) {
            getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(action.windowToken, 0)
            refreshSettings()
        }
    }

    private fun CallRecord.heading() = if (tail.isEmpty()) "手动接管" else "尾号 $tail"
    private fun CallRecord.info() = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
        .format(java.util.Date(time)) + "   ·   ${seconds / 60} 分 ${seconds % 60} 秒"

    private fun loadHistory() {
        val generation = ++loadGeneration
        CallHistory.load(this, limit) { records, more, error ->
            if (!foreground || isDestroyed || generation != loadGeneration) return@load
            history.removeAllViews()
            clear.visibility = if (records.isEmpty() && !error) View.GONE else View.VISIBLE
            if (!CallHistory.keepText(this)) {
                history.addView(button("未保存双方原文 · 去管理中开启") { showManual(true) })
            }
            if (error) history.addView(label("有记录保存或读取失败，请检查手机存储和锁屏密钥。", 13, R.color.status_attention))
            if (records.isEmpty() && !error) history.addView(label("暂无通话记录\nAI 通话结束后，可在这里查看详情。", 14, R.color.text_secondary)
                .apply { gravity = Gravity.CENTER; setPadding(0, dp(22), 0, dp(22)) })
            records.forEachIndexed { i, record ->
                if (i > 0) history.addView(View(this).apply { setBackgroundColor(getColor(R.color.divider)) },
                    LinearLayout.LayoutParams(-1, dp(1)))
                history.addView(column().apply {
                    addView(row().apply {
                        addView(label(record.heading(), 15, bold = true), weight())
                        addView(label(record.summary() + "  ›", 13, R.color.text_secondary))
                    })
                    record.preview().takeIf { it.isNotBlank() }?.let { addView(label(it, 14).apply {
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(dp(4), 0, dp(4), 0)
                    }) }
                    addView(label(record.info(), 12, R.color.text_secondary))
                    filterTouchesWhenObscured = true
                    setOnClickListener { showDetail(record) }
                })
            }
            if (more) history.addView(button("查看更多记录") { limit += 10; loadHistory() })
        }
    }

    private fun showDetail(record: CallRecord) {
        if (!foreground || detail != null) return
        val player = RecordingPlayer(record)
        playback = player
        val body = column().apply {
            setPadding(dp(20), dp(8), dp(20), dp(12))
            addView(label(record.info() + "   ·   " + record.summary(), 13, R.color.text_secondary))
            when {
                record.audio == "saved" -> addView(player.control)
                record.audio == "failed" -> addView(label("录音保存失败，请检查手机剩余空间", 14, R.color.status_attention))
                record.audio == "legacy" && record.tail.isNotEmpty() && record.seconds > 0 -> addView(player.control)
                record.audio == "empty" && record.answeredTime > 0 -> addView(label("本次未收到通话音频", 14, R.color.text_secondary))
                record.audio == "off" -> addView(label("本次未保存录音", 14, R.color.text_secondary))
            }
            record.soundHint?.let { addView(label(it, 13, R.color.status_attention)) }
            addView(label("通话原文", 17, bold = true))
            if (record.lines.isEmpty()) {
                addView(label(if (!record.keepText) "本次未开启原文保存" else "本次没有收到转写文字", 14, R.color.text_secondary))
            } else {
                record.lines.forEach { line ->
                    addView(label(line.label(), 13,
                        if (line.assistant) R.color.accent_dark else R.color.text_secondary, true))
                    addView(label(line.text, 16).apply { setPadding(dp(4), 0, dp(4), dp(6)) })
                }
                if (record.lines.none { !it.assistant }) addView(label("没有收到对方的转写", 14, R.color.text_secondary))
                if (record.lines.none { it.assistant }) addView(label("没有收到我方的转写", 14, R.color.text_secondary))
                addView(label("转写可能有误，实际声音请以录音为准。", 12, R.color.text_secondary))
            }
        }
        detail = AlertDialog.Builder(this).setTitle(record.heading())
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("删除记录") { _, _ -> confirmDelete(record.id) }
            .setPositiveButton("关闭", null).create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                setOnDismissListener { player.release(); if (playback === player) { playback = null; detail = null } }
                show()
            }
    }

    private inner class RecordingPlayer(private val record: CallRecord) {
        private var closed = false
        private var media: MediaPlayer? = null
        private val local = record.audio == "saved"
        private var source: CallAudioStore.Playback? = null
        val control = button(if (local) "播放双方录音" else "播放小米通话录音") { toggle() }

        fun release() {
            closed = true
            media?.release()
            media = null
            runCatching { source?.close() }
            source = null
        }

        private fun resetPlayer(message: String) {
            media?.release()
            media = null
            runCatching { source?.close() }
            source = null
            control.text = message
            control.isEnabled = true
        }

        private fun present() = foreground && !closed && detail?.isShowing == true &&
            window.decorView.display?.displayId == android.view.Display.DEFAULT_DISPLAY

        private fun toggle() {
            if (!present()) return
            media?.let {
                runCatching {
                    if (it.isPlaying) {
                        it.pause()
                        control.text = "继续播放"
                    } else {
                        it.start()
                        control.text = "暂停播放"
                    }
                }.onFailure { resetPlayer("录音无法播放") }
                return
            }
            val helper = if (local) null else BackgroundHelperHub.get(this@PhoneActivity).shellOrNull()
                ?: return resetPlayer("请先重连无线调试助手，再点此播放")
            control.isEnabled = false
            control.text = "正在打开录音…"
            kotlin.concurrent.thread(name = "call-recording") {
                val data = if (local) runCatching { CallHistory.playback(applicationContext, record.id) }.getOrNull() else null
                val file = runCatching {
                    helper?.openCallRecording(record.time, record.answeredTime, record.tail)
                }.getOrNull()
                runOnUiThread {
                    file.use {
                        if (!present()) {
                            data?.close()
                            return@runOnUiThread
                        }
                        if (data == null && it == null) return@runOnUiThread resetPlayer(
                            if (local) "录音无法读取" else "未匹配到录音，请在系统电话中查看")
                        source = data
                        runCatching {
                            val audio = MediaPlayer()
                            media = audio
                            audio.setOnErrorListener { _, _, _ ->
                                if (media === audio) resetPlayer("录音无法播放")
                                true
                            }
                            audio.setOnCompletionListener { if (media === audio) resetPlayer("重新播放") }
                            audio.setOnPreparedListener {
                                if (present() && media === audio) {
                                    control.isEnabled = true
                                    toggle()
                                }
                            }
                            if (data != null) audio.setDataSource(data)
                            else audio.setDataSource(checkNotNull(it).fileDescriptor)
                            audio.prepareAsync()
                        }.onFailure { resetPlayer("录音无法播放") }
                    }
                }
            }
        }
    }

    private fun confirmDelete(id: String?) {
        AlertDialog.Builder(this).setTitle(if (id == null) "清空全部 AI 电话记录？" else "删除这条记录？")
            .setMessage("将删除本机对应的通话记录、原文和天上飞录音，无法恢复。系统电话里的记录和录音会保留。")
            .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ ->
                CallHistory.delete(this, id) { success ->
                    if (!isDestroyed && foreground) {
                        status.text = if (success) "已删除" else "删除失败，请重试"
                        loadHistory()
                    }
                }
            }.show()
    }

    private fun keyLabel() = if (key.configured) "管理密钥  ›" else "配置密钥  ›"

    private fun editKey() {
        if (voiceTest != null) return
        val box = column().apply { setPadding(dp(24), dp(4), dp(24), 0) }
        val field = input("粘贴豆包语音 API Key", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, 1024)
        box.addView(label(if (key.configured) "已在本机加密保存。填入新密钥可替换。" else "仅在本机加密保存，直连火山引擎。", 14))
        box.addView(field)
        box.addView(label("前往火山引擎复制密钥 ↗", 14, R.color.accent_dark).tap {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://console.volcengine.com/speech/new/setting/apikeys"))) }
                .onFailure { field.error = "未找到浏览器" }
        })
        val dialog = AlertDialog.Builder(this).setTitle("豆包语音").setView(box)
            .setNegativeButton("取消", null).setPositiveButton("保存", null)
        if (key.configured) dialog.setNeutralButton("移除") { _, _ ->
            testResult.visibility = View.GONE
            status.text = runCatching { key.clear(); "已移除本机密钥" }.getOrDefault("移除失败，请重试")
            keyButton.text = keyLabel()
        }
        val view = dialog.create()
        view.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        view.setOnDismissListener { field.text.clear() }
        view.show()
        view.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = field.text.toString().trim()
            if (!DuplexProtocol.validKey(value)) field.error = "请检查密钥格式"
            else runCatching { key.save(value) }.onSuccess {
                view.dismiss()
                keyButton.text = keyLabel()
                testResult.visibility = View.GONE
                status.text = "密钥已保存"
            }.onFailure { field.error = "密钥保存失败，请重试" }
        }
    }

    private fun confirm() {
        if (!key.configured) return editKey()
        if (goal.text.isBlank()) {
            goal.error = "请先写下本次交代"
            return
        }
        val retentionNotice = CallHistory.notice(this)
        confirmation = AlertDialog.Builder(this).setTitle("只接管当前这通电话？")
            .setMessage("请核对系统通话对象，确认只有一通已接通的非紧急电话，并已征得对方同意。\n\n本次交代和对方声音会实时发送给火山引擎，按量计费。${retentionNotice}离开此页、取消静音或满 5 分钟即停止，电话不会挂断。")
            .setNegativeButton("取消", null).setPositiveButton("对方已同意，启动") { _, _ -> beginManualCall() }.show()
    }

    private fun toggleVoiceTest() {
        voiceTest?.let {
            testButton.isEnabled = false
            it.stop(VoiceSession.TEST_CANCELLED)
            return
        }
        if (!key.configured) return editKey()
        confirmation = AlertDialog.Builder(this).setTitle("测试豆包语音？")
            .setMessage("只发送测试句和静音，不拨号、不播放声音、不写入通话记录。免费额度用完后可能产生费用。")
            .setNegativeButton("取消", null)
            .setPositiveButton("开始测试") { _, _ -> startVoiceTest() }.show()
    }

    private fun showTestResult(message: String, color: Int) {
        testResult.setTextColor(getColor(color))
        testResult.text = message
        testResult.visibility = View.VISIBLE
    }

    // A connectivity probe stays in settings. No call controls, helper or history.
    private fun startVoiceTest() {
        if (!foreground || session != null || voiceTest != null) return
        status.text = ""
        val credential = runCatching { key.read() }.getOrNull()?.takeIf(DuplexProtocol::validKey)
            ?: return showTestResult("无法读取密钥，请重新保存后再试", R.color.status_attention)
        val started = android.os.SystemClock.elapsedRealtime()
        val voiceId = runCatching { key.resolve(key.defaultVoice) }.getOrNull()
            ?: return showTestResult("请让 Agent 重新设置音色", R.color.status_attention)
        val probe = VoiceSession(null, "仅做语音连接测试。", {}, { reason ->
            val elapsed = android.os.SystemClock.elapsedRealtime() - started
            runOnUiThread {
                voiceTest = null
                if (isDestroyed || isFinishing) return@runOnUiThread
                testButton.isEnabled = true
                testButton.text = "重新测试"
                mode.isEnabled = true
                mode.alpha = 1f
                action.isEnabled = true
                val color = when (reason) {
                    VoiceSession.TEST_PASSED -> R.color.status_ok
                    VoiceSession.TEST_CANCELLED -> R.color.text_secondary
                    else -> R.color.status_attention
                }
                showTestResult(VoiceSession.testMessage(reason, elapsed), color)
            }
        }, voice = voiceId, speech = key.speech)
        voiceTest = probe
        mode.isEnabled = false
        mode.alpha = 0.45f
        action.isEnabled = false
        testButton.text = "停止测试"
        showTestResult("正在连接豆包，等待语音返回…", R.color.text_secondary)
        probe.start(credential)
    }

    private fun beginManualCall() {
        if (!foreground || session != null || voiceTest != null) return
        if (!key.configured) return editKey()
        val credential = runCatching { key.read() }.getOrNull()?.takeIf(DuplexProtocol::validKey)
            ?: return run { status.text = "请重新保存密钥" }
        val helper = BackgroundHelperHub.get(this).shellOrNull()
            ?: return run { status.text = "请先重连无线调试后台助手" }
        val voiceId = runCatching { key.resolve(key.defaultVoice) }.getOrNull()
            ?: return run { status.text = "请让 Agent 重新设置音色" }
        val route = LocalCallRoute(helper)
        val task = goal.text.toString().trim()
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(action.windowToken, 0)
        val transcript = if (CallHistory.keepText(this)) Transcript() else null
        val tape = CallTape(CallHistory.keepAudio(this))
        val started = System.currentTimeMillis()
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val run = VoiceSession(route, task, { message ->
            runOnUiThread { if (session != null && !isDestroyed) status.text = message }
        }, { reason ->
            val text = transcript?.takeIf { CallHistory.keepText(this) }
            CallHistory.add(this, CallRecord(started, "", text != null,
                (android.os.SystemClock.elapsedRealtime() - elapsed) / 1000, "通话结束", text?.snapshot().orEmpty()), tape)
            runOnUiThread {
                session = null
                live.visibility = View.GONE
                heard.text = ""
                spoken.text = ""
                if (!isDestroyed) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    content.visibility = View.VISIBLE
                    mode.visibility = View.VISIBLE
                    action.visibility = manual.visibility
                    action.text = "让 AI 接管当前通话"
                    action.background = rounded(R.color.control_primary, 16)
                    status.text = reason + "。如需自己说话，请回系统电话取消静音。"
                }
            }
        }, voice = voiceId, speech = key.speech, tape = tape, transcript = transcript, captions = { caller, answer ->
            runOnUiThread {
                if (session != null && foreground && !isDestroyed) {
                    heard.text = caller.ifBlank { "等待对方说话…" }
                    spoken.text = answer.ifBlank { DuplexProtocol.GREETING }
                }
            }
        })
        session = run
        action.visibility = View.VISIBLE
        mode.visibility = View.INVISIBLE
        scroll.scrollTo(0, 0)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        content.visibility = View.GONE
        live.visibility = View.VISIBLE
        heard.text = "等待对方说话…"
        spoken.text = "正在连接…"
        status.text = "正在检查电话通道…"
        action.text = "停止 AI，自己接管"
        action.background = rounded(R.color.accent_dark, 16)
        run.start(credential)
    }

    private fun stop() {
        voiceTest?.stop(VoiceSession.TEST_CANCELLED)
        session?.stop()
    }

    override fun onResume() {
        super.onResume()
        if (display?.displayId != android.view.Display.DEFAULT_DISPLAY) {
            finish()
            return
        }
        foreground = true
        refreshSettings()
        CallHistory.listen { loadHistory() }
        loadHistory()
    }
    override fun onPause() {
        foreground = false
        CallHistory.listen(null)
        detail?.setOnDismissListener(null)
        playback?.release()
        playback = null
        detail?.dismiss()
        detail = null
        history.removeAllViews()
        heard.text = ""
        spoken.text = ""
        confirmation?.dismiss()
        stop()
        super.onPause()
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun weight() = LinearLayout.LayoutParams(0, -2, 1f)
    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(getColor(color))
        cornerRadius = dp(radius).toFloat()
    }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun card(title: String, parent: LinearLayout = manual) = column().apply {
        setPadding(dp(16), dp(6), dp(16), dp(14))
        background = rounded(R.color.surface, 18)
        addView(label(title, 16, bold = true))
        parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
    }

    private fun label(value: String, size: Int, color: Int = R.color.text_primary, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(getColor(color))
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(4), dp(10), dp(4), dp(10))
            setLineSpacing(dp(3).toFloat(), 1f)
        }

    private fun TextView.tap(onTap: (View) -> Unit) = apply {
        gravity = Gravity.CENTER
        minHeight = dp(46)
        filterTouchesWhenObscured = true
        setOnClickListener(onTap)
    }
    private fun button(value: String, onTap: (View) -> Unit) = label(value, 14, bold = true).tap(onTap).apply {
        background = rounded(R.color.surface_subtle, 12)
    }
    private fun input(hintText: String, flags: Int, limit: Int) = EditText(this).apply {
        inputType = flags or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        hint = hintText
        textSize = 15f
        setTextColor(getColor(R.color.text_primary))
        setHintTextColor(getColor(R.color.text_muted))
        filters = arrayOf(InputFilter.LengthFilter(limit))
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    }
}
