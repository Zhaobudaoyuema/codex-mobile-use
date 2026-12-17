package com.tianshangfei.mobileuse.phone

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
    private lateinit var status: TextView
    private lateinit var action: TextView
    private lateinit var content: LinearLayout
    private lateinit var goal: EditText
    private lateinit var number: EditText
    private lateinit var live: LinearLayout
    private lateinit var heard: TextView
    private lateinit var spoken: TextView
    private lateinit var scroll: ScrollView
    private lateinit var access: TextView
    private lateinit var keyButton: TextView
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
            addView(label("检测", 15, R.color.text_secondary).tap { if (session == null) CallAudioCheck.show(this@PhoneActivity, it) })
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
        card("Agent 自动外拨").apply {
            access = button(AgentAccess.label(this@PhoneActivity)) {
                AgentAccess.configure(this@PhoneActivity, access, status)
            }
            addView(access)
            addView(label("一次授权后，已配对电脑可直接拨打你指定的普通号码。请先设置默认通话 SIM 卡。", 13, R.color.text_secondary))
        }
        content.addView(label("手动接管", 16, bold = true))
        val incoming = label("接听", 15, bold = true)
        val dial = label("拨打", 15, bold = true)
        content.addView(row().apply {
            background = rounded(R.color.surface_subtle, 14)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(incoming, weight())
            addView(dial, weight())
        })
        val instructions = label("", 14, R.color.text_secondary)
        val dialCard = card("拨打号码")
        number = input("输入手机或固定电话号码", InputType.TYPE_CLASS_PHONE, 24)
        dialCard.addView(number)
        dialCard.addView(button("在系统电话中确认拨打") { openDialer() })
        fun select(out: Boolean) {
            incoming.background = if (!out) rounded(R.color.surface, 11) else null
            dial.background = if (out) rounded(R.color.surface, 11) else null
            dialCard.visibility = if (out) View.VISIBLE else View.GONE
            instructions.text = if (out) "在系统电话中拨出，接通后先告知对方并征得同意。点静音，再回到这里启动。"
                else "自己接听电话，先告知对方并征得同意。点系统通话页的静音，再回到这里启动。"
        }
        incoming.tap { select(false) }
        dial.tap { select(true) }
        select(false)
        card("本次交代").apply {
            goal = input("例如，问清快递放在哪里，请对方稍后再联系。",
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, 500)
            goal.minLines = 2
            goal.maxLines = 4
            addView(goal)
            addView(instructions)
        }
        card("豆包 · Seeduplex 3.0").apply {
            addView(row().apply {
                keyButton = button(keyLabel()) { editKey() }
                val test = button("测试连接") { begin(true) }
                addView(keyButton, weight())
                addView(View(this@PhoneActivity), LinearLayout.LayoutParams(dp(8), 1))
                addView(test, weight())
            })
            addView(label("测试只发送固定测试句和静音。使用按量计费，免费额度耗尽后可能扣费。", 13, R.color.text_secondary))
        }
        content.addView(label("仅支持当前单路手机通话。AI 会先说明身份。天上飞不保存录音或通话文字。", 13, R.color.text_secondary))
        status = label(if (key.configured) "准备就绪 · 可先测试连接" else "请先配置豆包语音 API Key", 14)
        status.gravity = Gravity.CENTER
        root.addView(status)
        action = label("让 AI 接管当前通话", 16, R.color.surface, true).tap {
            if (session != null) stop() else confirm()
        }
        action.background = rounded(R.color.control_primary, 16)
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

    private fun keyLabel() = if (key.configured) "管理密钥" else "配置密钥"

    private fun editKey() {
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
                status.text = "已保存 · 请测试连接"
            }.onFailure { field.error = "密钥保存失败，请重试" }
        }
    }

    private fun openDialer() {
        val target = number.text.toString().replace(Regex("[ ()-]"), "")
        if (!Regex("""\+?[0-9]{5,18}""").matches(target)) {
            number.error = "请检查电话号码"
            return
        }
        runCatching { startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", target, null))) }
            .onFailure { status.text = "请使用系统电话手动拨号" }
    }

    private fun confirm() {
        if (!key.configured) return editKey()
        if (goal.text.isBlank()) {
            goal.error = "请先写下本次交代"
            return
        }
        confirmation = AlertDialog.Builder(this).setTitle("只接管当前这通电话？")
            .setMessage("请核对系统通话对象，确认只有一通已接通的非紧急电话，并已征得对方同意。\n\n本次交代和对方声音会实时发送给火山引擎，按量计费。离开此页、取消静音或满 5 分钟即停止，电话不会挂断。")
            .setNegativeButton("取消", null).setPositiveButton("对方已同意，启动") { _, _ -> begin(false) }.show()
    }

    private fun begin(testOnly: Boolean) {
        if (!foreground || session != null) return
        if (!key.configured) return editKey()
        val credential = runCatching { key.read() }.getOrNull()?.takeIf(DuplexProtocol::validKey)
            ?: return run { status.text = "请重新保存密钥" }
        val route = if (testOnly) null else {
            val helper = BackgroundHelperHub.get(this).shellOrNull()
                ?: return run { status.text = "请先重连无线调试后台助手" }
            LocalCallRoute(helper)
        }
        val task = if (testOnly) "仅做语音连接测试。" else goal.text.toString().trim()
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(action.windowToken, 0)
        val run = VoiceSession(route, task, { message ->
            runOnUiThread { if (session != null && !isDestroyed) status.text = message }
        }, { reason ->
            runOnUiThread {
                session = null
                live.visibility = View.GONE
                heard.text = ""
                spoken.text = ""
                if (!isDestroyed) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    content.visibility = View.VISIBLE
                    action.text = "让 AI 接管当前通话"
                    action.background = rounded(R.color.control_primary, 16)
                    status.text = reason + if (testOnly) "" else "。如需自己说话，请回系统电话取消静音。"
                }
            }
        }, captions = { caller, answer ->
            runOnUiThread {
                if (session != null && foreground && !isDestroyed) {
                    heard.text = caller.ifBlank { "等待对方说话…" }
                    spoken.text = answer.ifBlank { DuplexProtocol.GREETING }
                }
            }
        })
        session = run
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!testOnly) {
            content.visibility = View.GONE
            live.visibility = View.VISIBLE
            heard.text = "等待对方说话…"
            spoken.text = "正在连接…"
            scroll.scrollTo(0, 0)
        } else {
            content.visibility = View.GONE
            live.visibility = View.VISIBLE
            heard.text = "仅发送静音，不采集声音"
            spoken.text = "你好，这是语音连接测试。"
        }
        status.text = if (testOnly) "正在测试语音收发…" else "正在检查电话通道…"
        action.text = if (testOnly) "停止测试" else "停止 AI，自己接管"
        action.background = rounded(R.color.accent_dark, 16)
        run.start(credential)
    }

    private fun stop() {
        session?.stop()
    }

    override fun onResume() {
        super.onResume()
        if (display?.displayId != android.view.Display.DEFAULT_DISPLAY) {
            finish()
            return
        }
        foreground = true
        access.text = AgentAccess.label(this)
    }
    override fun onPause() {
        foreground = false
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
    private fun card(title: String) = column().apply {
        setPadding(dp(16), dp(6), dp(16), dp(14))
        background = rounded(R.color.surface, 18)
        addView(label(title, 16, bold = true))
        content.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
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
