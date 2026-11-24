package com.nami.mobileuse

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class SmsSettingsActivity : Activity() {
    private lateinit var diagnostic: TextView
    private lateinit var toggle: Button
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            val d = SmsDiagnostics.snapshot(this@SmsSettingsActivity)
            diagnostic.text = SmsBridge.diagnostic(this@SmsSettingsActivity) +
                "\n系统接收操作：${d.optString("receive_sms_appop")}\n广播/解析/入队：${d.optInt("broadcast_count")}/${d.optInt("parsed_count")}/${d.optInt("queued_count")}\n最近阶段：${d.optString("last_stage")}\n错误类型：${d.optString("last_error_class")}"
            toggle.text = if (SmsBridge.enabled(this@SmsSettingsActivity)) "关闭短信同步并清除待传消息" else "开启短信同步"
            handler.postDelayed(this, 1500)
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 48, 32, 48) }
        fun text(value: String, size: Float = 16f) = TextView(this).apply { text = value; textSize = size; setPadding(0, 16, 0, 16); column.addView(this) }
        fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; setOnClickListener { action() }; column.addView(this) }
        text("全局短信同步 · 测试版", 24f)
        text("将开启后收到的短信同步给你授权的 Codex。支持所有发件人和 SIM 卡，不读取历史短信。当前版本不发送短信、不替换系统短信应用。")
        text("Android 16 可能限制部分验证码的投递。权限已授予、测试事件成功，都不代表真实验证码一定可即时收到。")
        diagnostic = text("")
        toggle = button("开启短信同步") {
            if (SmsBridge.enabled(this)) SmsBridge.setEnabled(this, false)
            else AlertDialog.Builder(this).setTitle("开启全局短信同步？")
                .setMessage("新收到的短信正文、发件人和验证码会通过 HTTPS 上传到当前 Relay，由配置访问令牌的 Codex 读取。消息有效期 10 分钟；过期后不再上传或返回，手机加密队列在下次运行时清理；进入 Codex 的内容受会话留存规则影响。可随时关闭。")
                .setNegativeButton("取消", null).setPositiveButton("开启并申请权限") { _, _ ->
                    SmsBridge.setEnabled(this, true)
                    if (!SmsBridge.permission(this)) requestPermissions(arrayOf(Manifest.permission.RECEIVE_SMS), 6100)
                }.show()
        }
        button("申请短信接收权限") {
            if (!SmsBridge.permission(this)) requestPermissions(arrayOf(Manifest.permission.RECEIVE_SMS), 6100)
        }
        button("打开应用权限与后台设置") { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        button("发送测试事件（不发送真实短信）") {
            if (!SmsBridge.enabled(this)) AlertDialog.Builder(this).setMessage("请先开启短信同步。测试事件不需要真实短信权限。").setPositiveButton("知道了", null).show()
            else Thread { SmsBridge.receive(applicationContext, "NAMI_TEST", "【链路测试】验证码 123456，仅为模拟事件", System.currentTimeMillis(), -1, true) }.start()
        }
        button("立即重试并更新诊断") { SmsBridge.kick(this) }
        text("若权限无法授予，请查看系统的“允许受限制的设置”或权限管理。HyperOS 建议允许自启动并将省电策略设为无限制。断网重试可能受系统后台调度影响。")
        button("返回") { finish() }
        setContentView(ScrollView(this).apply { addView(column) })
    }
    override fun onResume() { super.onResume(); handler.post(refresh); SmsBridge.kick(this) }
    override fun onPause() { handler.removeCallbacks(refresh); super.onPause() }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        SmsBridge.kick(this)
    }
}
