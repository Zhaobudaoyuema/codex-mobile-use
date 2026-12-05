package com.tianshangfei.mobileuse.wireless

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.tianshangfei.mobileuse.R
import com.tianshangfei.mobileuse.core.WirelessAdbPolicy

/** 极简 3 步向导式无线调试配对页；手动填端口与高级选项默认折叠。 */
class WirelessDebugActivity : Activity() {
    private lateinit var manager: WirelessAdbManager
    private var pendingNotificationStart = false
    private var pendingPairingPort: Int? = null
    private var primaryMode: PrimaryMode = PrimaryMode.START_PAIRING

    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 500L)
        }
    }

    private enum class PrimaryMode {
        START_PAIRING,
        REOPEN_WIRELESS_SETTINGS,
        CONNECT_NOW,
        DONE_RETURN,
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_wireless_debug)
        manager = WirelessAdbManager.get(this)

        findViewById<Button>(R.id.back_button).setOnClickListener { finish() }
        findViewById<Button>(R.id.open_developer_options).setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        }
        findViewById<Button>(R.id.open_wireless_debugging).setOnClickListener { openWirelessDebugging() }

        findViewById<Button>(R.id.start_pairing).setOnClickListener {
            when (primaryMode) {
                PrimaryMode.START_PAIRING -> startPairingFlow()
                PrimaryMode.REOPEN_WIRELESS_SETTINGS -> openWirelessDebugging()
                PrimaryMode.CONNECT_NOW -> {
                    manager.requestConnect(null)
                    toast("正在连接后台虚拟屏…")
                }
                PrimaryMode.DONE_RETURN -> finish()
            }
        }
        findViewById<Button>(R.id.re_pair_button).setOnClickListener { startPairingFlow() }
        findViewById<Button>(R.id.stop_pairing).setOnClickListener { manager.cancelPairing() }

        findViewById<Button>(R.id.advanced_toggle).setOnClickListener { view ->
            val section = findViewById<View>(R.id.advanced_section)
            val expanding = section.visibility != View.VISIBLE
            section.visibility = if (expanding) View.VISIBLE else View.GONE
            (view as Button).text = if (expanding) "收起高级选项  －" else "高级选项与手动填端口  ＋"
        }

        findViewById<Button>(R.id.submit_pairing).setOnClickListener {
            val rawPort = findViewById<EditText>(R.id.pairing_port).text.toString()
            val port = WirelessAdbPolicy.port(rawPort)
            if (port == null) {
                toast("手填配对时必须输入有效配对端口")
            } else if (ensurePairingPrerequisites()) {
                manager.submitPairingCode(findViewById<EditText>(R.id.pairing_code).text.toString(), port)
                findViewById<EditText>(R.id.pairing_code).text.clear()
            }
        }
        findViewById<Button>(R.id.connect_now).setOnClickListener {
            val raw = findViewById<EditText>(R.id.connection_port).text.toString()
            val port = if (raw.isBlank()) null else WirelessAdbPolicy.port(raw)
            if (raw.isNotBlank() && port == null) toast("连接端口必须是 1–65535")
            else manager.requestConnect(port)
        }
        findViewById<Switch>(R.id.auto_connect).setOnCheckedChangeListener { _, checked ->
            manager.setAutoConnect(checked)
        }
        findViewById<Button>(R.id.forget_pairing).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("解除无线调试配对？")
                .setMessage("将删除本 App 的配对身份、关闭后台虚拟屏并取消重试。系统配对记录不会自动删除。")
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton("解除配对") { _, _ -> manager.forget() }
                .show()
        }
    }

    private fun startPairingFlow() {
        val raw = findViewById<EditText>(R.id.pairing_port).text.toString()
        val port = if (raw.isBlank()) null else WirelessAdbPolicy.port(raw)
        if (raw.isNotBlank() && port == null) {
            toast("配对端口必须是 1–65535")
        } else if (ensurePairingPrerequisites()) {
            beginPairingWithNotifications(port)
        }
    }

    override fun onResume() {
        super.onResume()
        val auto = findViewById<Switch>(R.id.auto_connect)
        auto.setOnCheckedChangeListener(null)
        auto.isChecked = manager.autoConnectEnabled()
        auto.setOnCheckedChangeListener { _, checked -> manager.setAutoConnect(checked) }
        manager.onSettingsChanged()
        handler.removeCallbacks(refresh)
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    private fun render() {
        val pill = findViewById<TextView>(R.id.wireless_pill)
        val statusText = findViewById<TextView>(R.id.wireless_status)
        val detailText = findViewById<TextView>(R.id.wireless_detail)
        val primaryButton = findViewById<Button>(R.id.start_pairing)
        val rePairButton = findViewById<Button>(R.id.re_pair_button)
        val stopButton = findViewById<Button>(R.id.stop_pairing)
        val guideCard = findViewById<View>(R.id.guide_card)
        val step1Caption = findViewById<TextView>(R.id.step1_caption)
        val wirelessOn = manager.wirelessDebuggingEnabled()

        step1Caption.text = when (wirelessOn) {
            true -> "已检测到「无线调试」已开启 ✓"
            false -> "尚未开启，请先点右侧「去开启」打开无线调试开关"
            null -> "在开发者选项中打开「USB 调试」和「无线调试」（不用插线）"
        }
        step1Caption.setTextColor(getColor(if (wirelessOn == true) R.color.status_ok else R.color.text_secondary))

        val isPairingActive = manager.state == WirelessAdbManager.STATE_DISCOVERING ||
            manager.state == WirelessAdbManager.STATE_PAIR_INPUT ||
            manager.state == WirelessAdbManager.STATE_PAIRING

        when {
            manager.helperReady() -> {
                setPill(pill, "已连接", R.drawable.bg_pill_ok, R.color.status_ok)
                statusText.text = "后台虚拟屏已连接 ✓"
                detailText.text = "可以返回首页了，现在天上飞能在后台虚拟屏稳定运行。"
                primaryMode = PrimaryMode.DONE_RETURN
                primaryButton.text = "完成，返回首页"
                rePairButton.visibility = View.GONE
                stopButton.visibility = View.GONE
                guideCard.visibility = View.GONE
            }
            isPairingActive -> {
                setPill(pill, "监听配对中", R.drawable.bg_pill_attention, R.color.status_attention)
                statusText.text = "正在等待你填入 6 位配对码"
                detailText.text = manager.detail.ifBlank {
                    "请打开系统「无线调试」→ 点「使用配对码配对」，然后直接下拉通知栏填码。"
                }
                primaryMode = PrimaryMode.REOPEN_WIRELESS_SETTINGS
                primaryButton.text = "打开系统「无线调试」"
                rePairButton.visibility = View.GONE
                stopButton.visibility = View.VISIBLE
                guideCard.visibility = View.VISIBLE
            }
            manager.state == WirelessAdbManager.STATE_CONNECTING -> {
                setPill(pill, "连接中", R.drawable.bg_pill_attention, R.color.status_attention)
                statusText.text = "正在连接后台虚拟屏…"
                detailText.text = manager.detail.ifBlank { "正在自动发现无线调试连接端口，请稍候。" }
                primaryMode = PrimaryMode.CONNECT_NOW
                primaryButton.text = "重试连接"
                rePairButton.visibility = View.VISIBLE
                stopButton.visibility = View.GONE
                guideCard.visibility = View.VISIBLE
            }
            manager.paired() -> {
                setPill(pill, "已配对", R.drawable.bg_pill_attention, R.color.status_attention)
                statusText.text = "已配对，点下方一键连接"
                detailText.text = manager.detail.ifBlank {
                    if (wirelessOn == false) "请先在系统设置里打开「无线调试」开关，再点下方连接。"
                    else "无需重新配对，直接点击下方按钮连接后台虚拟屏。"
                }
                primaryMode = PrimaryMode.CONNECT_NOW
                primaryButton.text = "一键连接后台虚拟屏"
                rePairButton.visibility = View.VISIBLE
                stopButton.visibility = View.GONE
                guideCard.visibility = View.VISIBLE
            }
            else -> {
                setPill(pill, "未配对", R.drawable.bg_pill_attention, R.color.status_attention)
                statusText.text = "按下面 3 步完成配对"
                detailText.text = manager.detail.ifBlank { "全程不用插数据线，也不用手动抄端口号。" }
                primaryMode = PrimaryMode.START_PAIRING
                primaryButton.text = "一键开始配对（自动打开无线调试）"
                rePairButton.visibility = View.GONE
                stopButton.visibility = View.GONE
                guideCard.visibility = View.VISIBLE
            }
        }
    }

    private fun setPill(view: TextView, text: String, bgRes: Int, colorRes: Int) {
        view.text = text
        view.setBackgroundResource(bgRes)
        view.setTextColor(getColor(colorRes))
    }

    private fun beginPairingWithNotifications(port: Int?) {
        if (WirelessPairingNotifier.canPost(this)) {
            pendingNotificationStart = false
            pendingPairingPort = null
            manager.startPairing(port)
            toast("已开始后台监听，点“使用配对码配对”后直接下拉通知栏填码")
            openWirelessDebugging()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            if (pendingNotificationStart) return
            pendingNotificationStart = true
            pendingPairingPort = port
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            toast("允许通知后会继续本次配对")
        } else {
            showNotificationBlocked()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_NOTIFICATIONS || !pendingNotificationStart) return
        val port = pendingPairingPort
        pendingNotificationStart = false
        pendingPairingPort = null
        if (grantResults.singleOrNull() == PackageManager.PERMISSION_GRANTED &&
            WirelessPairingNotifier.canPost(this)
        ) {
            manager.startPairing(port)
            openWirelessDebugging()
        } else {
            showNotificationBlocked()
        }
    }

    private fun showNotificationBlocked() {
        AlertDialog.Builder(this)
            .setTitle("需要开启通知权限")
            .setMessage("免切后台配对需要通过通知栏输入 6 位码。请允许天上飞通知，或展开下方“高级选项”手填端口。")
            .setPositiveButton("打开通知设置") { _, _ ->
                startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
                )
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun ensurePairingPrerequisites(): Boolean {
        val problem = manager.pairingPrerequisiteProblem() ?: return true
        AlertDialog.Builder(this)
            .setTitle("先完成前置设置")
            .setMessage(problem)
            .setPositiveButton(R.string.continue_action, null)
            .show()
        return false
    }

    private fun openWirelessDebugging() {
        try {
            startActivity(Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS"))
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (_: SecurityException) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private companion object {
        const val REQUEST_NOTIFICATIONS = 81
    }
}
