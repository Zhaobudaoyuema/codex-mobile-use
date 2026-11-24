package com.nami.mobileuse

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.nami.mobileuse.wireless.WirelessAdbManager
import com.nami.mobileuse.wireless.WirelessDebugActivity

/**
 * 入口 UI:显示无障碍授权状态、Relay 连接状态、当前前台 package,并提供开启无障碍的入口。
 * 无障碍开启由系统强制要求用户手动操作,App 无法自动完成。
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
        SmsDiagnostics.initialize(this)
        setContentView(R.layout.activity_main)
        findViewById<Button>(R.id.open_sms_settings).setOnClickListener { startActivity(Intent(this, SmsSettingsActivity::class.java)) }
        findViewById<Button>(R.id.open_wireless_debug_settings).setOnClickListener {
            startActivity(Intent(this, WirelessDebugActivity::class.java))
        }
        deviceCode = MobileAccessibilityService.getOrCreateDeviceId(this)
        findViewById<TextView>(R.id.device_code).text = deviceCode

        findViewById<Button>(R.id.open_accessibility).setOnClickListener { startAccessibilitySetup() }
        findViewById<Button>(R.id.copy_device_code).setOnClickListener {
            val clipboard = getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("${getString(R.string.app_name)} device code", deviceCode))
            Toast.makeText(this, R.string.device_code_copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.open_battery_settings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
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
            val service = MobileAccessibilityService.instance
            val enabled = service?.relayEnabled() ?: relayEnabledPreference()
            if (service != null) {
                service.setRelayEnabled(!enabled)
            } else {
                getSharedPreferences(MobileAccessibilityService.PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putBoolean(MobileAccessibilityService.KEY_RELAY_ENABLED, !enabled)
                    .apply()
            }
            WirelessAdbManager.get(this).onSettingsChanged()
            refresh()
        }
        findViewById<Button>(R.id.reauthorize_relay).setOnClickListener {
            MobileAccessibilityService.instance?.reauthorizeRelay()
            refresh()
        }
        findViewById<Button>(R.id.background_toggle).setOnClickListener {
            val service = MobileAccessibilityService.instance
            if (service != null) {
                service.setBackgroundEnabled(!service.backgroundEnabled())
            } else {
                val prefs = getSharedPreferences(MobileAccessibilityService.PREFS_NAME, MODE_PRIVATE)
                val enable = !prefs.getBoolean(MobileAccessibilityService.KEY_BACKGROUND_ENABLED, false)
                prefs.edit().putBoolean(MobileAccessibilityService.KEY_BACKGROUND_ENABLED, enable).commit()
                if (!enable) com.nami.mobileuse.background.BackgroundHelperHub.get(this).shutdown()
            }
            refresh()
            WirelessAdbManager.get(this).onSettingsChanged()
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
        val setupTitle = findViewById<TextView>(R.id.setup_title)
        val serviceStatus = findViewById<TextView>(R.id.service_status)
        val relayStatus = findViewById<TextView>(R.id.relay_status)
        val foreground = findViewById<TextView>(R.id.foreground_package)
        val relayToggle = findViewById<Button>(R.id.relay_toggle)
        val reauthorizeRelay = findViewById<Button>(R.id.reauthorize_relay)
        val accessibilityPermission = findViewById<TextView>(R.id.accessibility_permission_status)
        val batteryPermission = findViewById<TextView>(R.id.battery_permission_status)
        val installPermission = findViewById<TextView>(R.id.install_permission_status)
        val service = MobileAccessibilityService.instance
        val backgroundStatus = findViewById<TextView>(R.id.background_status)
        val backgroundToggle = findViewById<Button>(R.id.background_toggle)
        val backgroundEnabled = service?.backgroundEnabled() ?: getSharedPreferences(
            MobileAccessibilityService.PREFS_NAME,
            MODE_PRIVATE,
        ).getBoolean(MobileAccessibilityService.KEY_BACKGROUND_ENABLED, false)
        backgroundToggle.setText(if (backgroundEnabled) R.string.disable_background else R.string.enable_background)
        val backgroundState = when {
            !backgroundEnabled -> getString(R.string.background_disabled)
            service == null -> getString(R.string.background_needs_accessibility)
            else -> {
                val status = service.backgroundStatusForUi()
                when (status.optString("state")) {
                    "helper_unavailable" -> getString(R.string.background_helper_needed)
                    "ready" -> getString(R.string.background_helper_ready)
                    "background" -> getString(R.string.background_active, status.optInt("displayId"))
                    "locked" -> getString(R.string.background_locked)
                    else -> getString(R.string.background_disabled)
                }
            }
        }
        backgroundStatus.text = backgroundState

        val relayEnabled = service?.relayEnabled() ?: relayEnabledPreference()
        relayToggle.setText(if (relayEnabled) R.string.pause_connection else R.string.resume_connection)
        findViewById<Button>(R.id.open_accessibility).setText(
            if (service == null) R.string.open_accessibility else R.string.view_accessibility,
        )
        accessibilityPermission.setText(if (service == null) R.string.permission_required_off else R.string.permission_on)
        accessibilityPermission.setTextColor(getColor(if (service == null) R.color.status_attention else R.color.status_ok))
        setupTitle.setText(if (service == null) R.string.setup_title_pending else R.string.setup_title_ready)
        serviceStatus.setTextColor(getColor(if (service == null) R.color.status_attention else R.color.status_ok))
        val powerManager = getSystemService(PowerManager::class.java)
        val batteryAllowed = powerManager.isIgnoringBatteryOptimizations(packageName)
        batteryPermission.setText(if (batteryAllowed) R.string.battery_unrestricted else R.string.battery_recommended)
        batteryPermission.setTextColor(getColor(if (batteryAllowed) R.color.status_ok else R.color.status_attention))
        val installAllowed = packageManager.canRequestPackageInstalls()
        installPermission.setText(if (installAllowed) R.string.permission_on else R.string.install_when_needed)
        installPermission.setTextColor(getColor(if (installAllowed) R.color.status_ok else R.color.text_muted))
        if (service == null) {
            reauthorizeRelay.visibility = View.GONE
            serviceStatus.setText(R.string.status_waiting)
            relayStatus.setText(if (relayEnabled) R.string.relay_after_permission else R.string.relay_paused)
            foreground.setText(R.string.foreground_empty)
            return
        }
        val authorizationRequired = service.relayAuthorizationRequired()
        reauthorizeRelay.visibility = if (authorizationRequired) View.VISIBLE else View.GONE
        setupTitle.setText(if (authorizationRequired) R.string.setup_title_authorization_expired else R.string.setup_title_ready)
        serviceStatus.setText(if (authorizationRequired) R.string.status_attention else R.string.status_ready)
        serviceStatus.setTextColor(getColor(if (authorizationRequired) R.color.status_attention else R.color.status_ok))
        relayStatus.setText(
            when {
                !relayEnabled -> R.string.relay_paused
                authorizationRequired -> R.string.relay_authorization_expired
                service.relayConnected() -> R.string.relay_online
                else -> R.string.relay_connecting
            },
        )
        relayStatus.setTextColor(getColor(if (authorizationRequired) R.color.status_attention else R.color.text_secondary))
        foreground.text = getString(R.string.foreground_value, service.currentForegroundPackageForUi())
    }

    private fun relayEnabledPreference(): Boolean =
        getSharedPreferences(MobileAccessibilityService.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(MobileAccessibilityService.KEY_RELAY_ENABLED, true)

    private fun startAccessibilitySetup() {
        if (MobileAccessibilityService.instance != null) {
            openAccessibilitySettings()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.accessibility_step_title)
            .setMessage(R.string.accessibility_step_message)
            .setNegativeButton(R.string.later, null)
            .setPositiveButton(R.string.continue_action) { _, _ -> openAccessibilitySettings() }
            .show()
    }

    private fun openAccessibilitySettings() {
        val serviceComponent = ComponentName(this, MobileAccessibilityService::class.java)
        val detailIntent = Intent(ACTION_ACCESSIBILITY_DETAILS_SETTINGS)
            .putExtra(Intent.EXTRA_COMPONENT_NAME, serviceComponent.flattenToString())
        try {
            startActivity(detailIntent)
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: SecurityException) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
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

    companion object {
        private const val ACTION_ACCESSIBILITY_DETAILS_SETTINGS =
            "android.settings.ACCESSIBILITY_DETAILS_SETTINGS"
    }
}
