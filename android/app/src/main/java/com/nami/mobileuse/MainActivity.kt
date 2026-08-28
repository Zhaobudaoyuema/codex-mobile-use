package com.nami.mobileuse

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.app.Activity

/**
 * 入口 UI:显示无障碍授权状态、Relay 连接状态、当前前台 package,并提供开启无障碍的入口。
 * 无障碍开启由系统强制要求用户手动操作,App 无法自动完成。
 */
class MainActivity : Activity() {
    private lateinit var updateManager: UpdateManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        findViewById<Button>(R.id.open_accessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        val updateStatus = findViewById<TextView>(R.id.update_status)
        updateStatus.text = "当前版本:${packageManager.getPackageInfo(packageName, 0).versionName}"
        updateManager = UpdateManager(this) { message -> updateStatus.text = message }
        findViewById<Button>(R.id.check_update).setOnClickListener {
            updateManager.checkAndInstall()
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        if (::updateManager.isInitialized) updateManager.resumePendingInstall()
    }

    private fun refresh() {
        val serviceStatus = findViewById<TextView>(R.id.service_status)
        val relayStatus = findViewById<TextView>(R.id.relay_status)
        val foreground = findViewById<TextView>(R.id.foreground_package)

        val service = MobileAccessibilityService.instance
        if (service == null) {
            serviceStatus.text = "无障碍服务:未开启(请在系统设置中开启)"
            relayStatus.text = "Relay:未连接"
            foreground.text = "当前前台:—"
            return
        }
        serviceStatus.text = "无障碍服务:已开启"
        relayStatus.text = if (service.relayConnected()) "Relay:已连接" else "Relay:连接中/断开"
        foreground.text = "当前前台:${service.currentForegroundPackageForUi()}"
    }
}
