package com.nami.mobileuse

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.nami.mobileuse.wireless.WirelessAdbManager
import com.nami.mobileuse.wireless.WirelessDebugActivity

/**
 * 天上飞 v0.9.0 入口 UI：
 * 纯后台虚拟屏模式，无须无障碍权限、无短信权限。
 * 提供一键「暂停让开 / 恢复」、无线调试配对、悬浮预览小窗、后台静音与防误划保活开关。
 */
class MainActivity : Activity() {
    private lateinit var updateManager: UpdateManager
    private lateinit var deviceCode: String
    private val handler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val prefs = getSharedPreferences(MobileUseForegroundService.PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false)) {
            MobileUseForegroundService.startService(this)
        }

        deviceCode = MobileUseForegroundService.getOrCreateDeviceId(this)
        findViewById<TextView>(R.id.device_code).text = deviceCode

        findViewById<Button>(R.id.open_wireless_debug_settings).setOnClickListener {
            startActivity(Intent(this, WirelessDebugActivity::class.java))
        }
        findViewById<Button>(R.id.step_aside_toggle).setOnClickListener {
            val service = MobileUseForegroundService.instance
            val paused = service?.isPaused() ?: prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false)
            if (!paused) {
                if (service != null) {
                    service.stepAside()
                } else {
                    prefs.edit().putBoolean(MobileUseForegroundService.KEY_PAUSED, true).commit()
                    KeepAliveJobService.cancel(this)
                }
                Toast.makeText(this, "已暂停让开，虚拟屏与助手已关闭", Toast.LENGTH_SHORT).show()
            } else {
                prefs.edit().putBoolean(MobileUseForegroundService.KEY_PAUSED, false).commit()
                MobileUseForegroundService.startService(this, MobileUseForegroundService.ACTION_RESUME)
                Toast.makeText(this, "已恢复后台运行", Toast.LENGTH_SHORT).show()
            }
            refresh()
        }
        findViewById<Button>(R.id.release_display_now).setOnClickListener {
            MobileUseForegroundService.instance?.releaseVirtualDisplay("已手动销毁后台屏")
            Toast.makeText(this, "已销毁后台虚拟屏", Toast.LENGTH_SHORT).show()
            refresh()
        }
        findViewById<Button>(R.id.copy_device_code).setOnClickListener {
            val clipboard = getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("${getString(R.string.app_name)} device code", deviceCode))
            Toast.makeText(this, R.string.device_code_copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.open_battery_settings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        findViewById<Button>(R.id.open_app_details).setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
            )
        }
        findViewById<Button>(R.id.open_install_settings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        }
        findViewById<Button>(R.id.permission_details_toggle).setOnClickListener { button ->
            toggleSection(
                button as Button,
                findViewById(R.id.permission_details),
                R.string.why_permissions,
                R.string.hide_permissions,
            )
        }
        findViewById<Button>(R.id.more_settings_toggle).setOnClickListener { button ->
            toggleSection(
                button as Button,
                findViewById(R.id.optional_settings),
                R.string.more_settings,
                R.string.hide_more_settings,
            )
        }
        findViewById<Button>(R.id.relay_toggle).setOnClickListener {
            val service = MobileUseForegroundService.instance
            val enabled = service?.relayEnabled() ?: prefs.getBoolean(MobileUseForegroundService.KEY_RELAY_ENABLED, true)
            if (service != null) {
                service.setRelayEnabled(!enabled)
            } else {
                prefs.edit().putBoolean(MobileUseForegroundService.KEY_RELAY_ENABLED, !enabled).commit()
            }
            WirelessAdbManager.get(this).onSettingsChanged()
            refresh()
        }
        findViewById<Button>(R.id.reauthorize_relay).setOnClickListener {
            MobileUseForegroundService.instance?.reauthorizeRelay()
            refresh()
        }

        val previewSwitch = findViewById<Switch>(R.id.switch_floating_preview)
        val muteSwitch = findViewById<Switch>(R.id.switch_audio_mute)
        val keepAliveSwitch = findViewById<Switch>(R.id.switch_keep_alive)

        previewSwitch.isChecked = prefs.getBoolean(MobileUseForegroundService.KEY_FLOATING_PREVIEW, true)
        muteSwitch.isChecked = prefs.getBoolean(MobileUseForegroundService.KEY_AUDIO_MUTE, true)
        keepAliveSwitch.isChecked = prefs.getBoolean(MobileUseForegroundService.KEY_KEEP_ALIVE, true)

        previewSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && !Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请授予悬浮窗权限以显示后台预览小窗", Toast.LENGTH_LONG).show()
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                )
            }
            val svc = MobileUseForegroundService.instance
            if (svc != null) svc.setFloatingPreviewEnabled(checked)
            else prefs.edit().putBoolean(MobileUseForegroundService.KEY_FLOATING_PREVIEW, checked).commit()
        }
        muteSwitch.setOnCheckedChangeListener { _, checked ->
            val svc = MobileUseForegroundService.instance
            if (svc != null) svc.setAudioMuteEnabled(checked)
            else prefs.edit().putBoolean(MobileUseForegroundService.KEY_AUDIO_MUTE, checked).commit()
        }
        keepAliveSwitch.setOnCheckedChangeListener { _, checked ->
            val svc = MobileUseForegroundService.instance
            if (svc != null) svc.setKeepAliveEnabled(checked)
            else prefs.edit().putBoolean(MobileUseForegroundService.KEY_KEEP_ALIVE, checked).commit()
        }

        val updateStatus = findViewById<TextView>(R.id.update_status)
        updateStatus.text = getString(
            R.string.current_version,
            packageManager.getPackageInfo(packageName, 0).versionName,
        )
        updateManager = UpdateManager(this) { message -> updateStatus.text = message }
        findViewById<Button>(R.id.check_update).setOnClickListener {
            updateManager.checkAndInstall()
        }
        updateManager.handleInstallStatus(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::updateManager.isInitialized) updateManager.handleInstallStatus(intent)
    }

    override fun onResume() {
        super.onResume()
        val prefs = getSharedPreferences(MobileUseForegroundService.PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false) && MobileUseForegroundService.instance == null) {
            MobileUseForegroundService.startService(this)
        }
        handler.removeCallbacks(refreshRunnable)
        handler.post(refreshRunnable)
        WirelessAdbManager.get(this).onSettingsChanged()
        if (::updateManager.isInitialized) updateManager.resumePendingInstall()
    }

    override fun onPause() {
        handler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    private fun refresh() {
        val prefs = getSharedPreferences(MobileUseForegroundService.PREFS_NAME, MODE_PRIVATE)
        val service = MobileUseForegroundService.instance
        val paused = service?.isPaused() ?: prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false)
        val relayEnabled = service?.relayEnabled() ?: prefs.getBoolean(MobileUseForegroundService.KEY_RELAY_ENABLED, true)

        val setupTitle = findViewById<TextView>(R.id.setup_title)
        val serviceStatus = findViewById<TextView>(R.id.service_status)
        val relayStatus = findViewById<TextView>(R.id.relay_status)
        val reauthorizeRelay = findViewById<Button>(R.id.reauthorize_relay)
        val stepAsideToggle = findViewById<Button>(R.id.step_aside_toggle)
        val releaseDisplayNow = findViewById<Button>(R.id.release_display_now)
        val backgroundStatus = findViewById<TextView>(R.id.background_status)
        val overlayStatus = findViewById<TextView>(R.id.overlay_permission_status)
        val batteryPermission = findViewById<TextView>(R.id.battery_permission_status)
        val installPermission = findViewById<TextView>(R.id.install_permission_status)
        val relayToggle = findViewById<Button>(R.id.relay_toggle)

        stepAsideToggle.setText(if (paused) R.string.resume_from_step_aside else R.string.step_aside)
        relayToggle.setText(if (relayEnabled) R.string.pause_connection else R.string.resume_connection)

        val overlayGranted = Settings.canDrawOverlays(this)
        overlayStatus.text = if (overlayGranted) "悬浮窗权限：已开启（仅后台屏运行时显示）" else "悬浮窗权限：未开启（开启小窗时引导）"

        val powerManager = getSystemService(PowerManager::class.java)
        val batteryAllowed = powerManager.isIgnoringBatteryOptimizations(packageName)
        batteryPermission.setText(if (batteryAllowed) R.string.battery_unrestricted else R.string.battery_recommended)
        batteryPermission.setTextColor(getColor(if (batteryAllowed) R.color.status_ok else R.color.status_attention))

        val installAllowed = packageManager.canRequestPackageInstalls()
        installPermission.setText(if (installAllowed) R.string.permission_on else R.string.install_when_needed)
        installPermission.setTextColor(getColor(if (installAllowed) R.color.status_ok else R.color.text_muted))

        if (paused) {
            reauthorizeRelay.visibility = View.GONE
            releaseDisplayNow.visibility = View.GONE
            setupTitle.setText(R.string.setup_title_paused)
            serviceStatus.setText(R.string.status_paused)
            serviceStatus.setTextColor(getColor(R.color.text_muted))
            relayStatus.setText(R.string.relay_step_aside)
            backgroundStatus.setText(R.string.background_paused)
            return
        }

        if (service == null) {
            reauthorizeRelay.visibility = View.GONE
            releaseDisplayNow.visibility = View.GONE
            setupTitle.setText(R.string.setup_title_pending)
            serviceStatus.setText(R.string.status_waiting)
            serviceStatus.setTextColor(getColor(R.color.status_attention))
            relayStatus.setText(if (relayEnabled) R.string.relay_connecting else R.string.relay_paused)
            backgroundStatus.setText(R.string.background_helper_needed)
            return
        }

        val bg = service.backgroundStatusForUi()
        val bgState = bg.optString("state")
        val hasDisplay = !bg.isNull("displayId")
        releaseDisplayNow.visibility = if (hasDisplay) View.VISIBLE else View.GONE
        backgroundStatus.text = when (bgState) {
            "helper_unavailable" -> getString(R.string.background_helper_needed)
            "ready" -> getString(R.string.background_helper_ready)
            "background" -> {
                val pkg = if (bg.isNull("package")) "—" else bg.optString("package", "—")
                getString(R.string.background_active, bg.optInt("displayId"), pkg)
            }
            "locked" -> getString(R.string.background_locked)
            else -> getString(R.string.background_disabled)
        }

        val authRequired = service.relayAuthorizationRequired()
        reauthorizeRelay.visibility = if (authRequired) View.VISIBLE else View.GONE
        val ready = !authRequired && service.relayConnected() && bg.optBoolean("helperReady", false)
        setupTitle.setText(
            when {
                authRequired -> R.string.setup_title_authorization_expired
                ready -> R.string.setup_title_ready
                else -> R.string.setup_title_pending
            },
        )
        serviceStatus.setText(if (ready) R.string.status_ready else R.string.status_attention)
        serviceStatus.setTextColor(getColor(if (ready) R.color.status_ok else R.color.status_attention))
        relayStatus.setText(
            when {
                !relayEnabled -> R.string.relay_paused
                authRequired -> R.string.relay_authorization_expired
                service.relayConnected() -> R.string.relay_online
                else -> R.string.relay_connecting
            },
        )
        relayStatus.setTextColor(getColor(if (authRequired) R.color.status_attention else R.color.text_secondary))
    }

    private fun toggleSection(
        button: Button,
        section: View,
        collapsedText: Int,
        expandedText: Int,
    ) {
        val expanding = section.visibility != View.VISIBLE
        section.visibility = if (expanding) View.VISIBLE else View.GONE
        button.setText(if (expanding) expandedText else collapsedText)
    }
}
