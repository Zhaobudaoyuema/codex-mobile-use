package com.nami.mobileuse.wireless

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
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.nami.mobileuse.R
import com.nami.mobileuse.core.WirelessAdbPolicy

/** 手机内无线调试配对、连接与解除配对；不需要电脑终端。 */
class WirelessDebugActivity : Activity() {
    private lateinit var manager: WirelessAdbManager
    private var pendingNotificationStart = false
    private var pendingPairingPort: Int? = null
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_wireless_debug)
        manager = WirelessAdbManager.get(this)
        findViewById<Button>(R.id.open_developer_options).setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        }
        findViewById<Button>(R.id.open_wireless_debugging).setOnClickListener { openWirelessDebugging() }
        findViewById<Button>(R.id.start_pairing).setOnClickListener {
            val raw = findViewById<EditText>(R.id.pairing_port).text.toString()
            val port = if (raw.isBlank()) null else WirelessAdbPolicy.port(raw)
            if (raw.isNotBlank() && port == null) {
                toast("配对端口必须是 1–65535")
            } else if (ensurePairingPrerequisites()) {
                beginPairingWithNotifications(port)
            }
        }
        findViewById<Button>(R.id.stop_pairing).setOnClickListener { manager.cancelPairing() }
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
                .setMessage("将删除本 App 的配对身份、关闭后台助手并取消重试。系统配对记录不会自动删除。")
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton("解除配对") { _, _ -> manager.forget() }
                .show()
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
        // 不停止 helper；只有用户停用后台、暂停 Relay 或解除配对才撤销执行面。
    }

    private fun render() {
        val wireless = when (manager.wirelessDebuggingEnabled()) {
            true -> "无线调试：已开启"
            false -> "无线调试：未开启（请手动打开）"
            null -> "无线调试：状态不可读"
        }
        val pairing = if (manager.paired()) "已保存配对身份" else "未配对"
        val helper = if (manager.helperReady()) "后台助手已连接" else "后台助手未连接"
        findViewById<TextView>(R.id.wireless_status).text = "$wireless · $pairing · $helper"
        findViewById<TextView>(R.id.wireless_detail).text = manager.detail.ifBlank {
            when (manager.state) {
                WirelessAdbManager.STATE_READY -> "后台助手已独立运行"
                WirelessAdbManager.STATE_PAIRED -> "已配对，可自动或手动连接"
                else -> "配对由你显式开始，不会自动开启 ADB"
            }
        }
    }

    private fun beginPairingWithNotifications(port: Int?) {
        if (WirelessPairingNotifier.canPost(this)) {
            pendingNotificationStart = false
            pendingPairingPort = null
            manager.startPairing(port)
            toast("已开始后台监听，即将打开系统无线调试；点“使用配对码配对”后直接在通知栏填码")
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
            toast("允许通知后会继续本次配对；不会提前静默开始")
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
            // 只恢复这一次待处理点击，不由 onResume 再重复启动。
            manager.startPairing(port)
            openWirelessDebugging()
        } else {
            showNotificationBlocked()
        }
    }

    private fun showNotificationBlocked() {
        AlertDialog.Builder(this)
            .setTitle("未开始通知配对")
            .setMessage("请允许天上飞通知，并确认“无线调试配对”频道未被关闭。也可使用分屏，在本页手填配对端口和六位码后直接配对。")
            .setPositiveButton("打开通知设置") { _, _ ->
                startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
                )
            }
            .setNegativeButton("使用分屏手填", null)
            .show()
    }

    private fun ensurePairingPrerequisites(): Boolean {
        val problem = manager.pairingPrerequisiteProblem() ?: return true
        AlertDialog.Builder(this)
            .setTitle("先完成手机控制设置")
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
