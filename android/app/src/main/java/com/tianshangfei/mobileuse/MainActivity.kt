package com.tianshangfei.mobileuse

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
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
import com.tianshangfei.mobileuse.core.BrandKeepAlivePolicy
import com.tianshangfei.mobileuse.wireless.WirelessAdbManager
import com.tianshangfei.mobileuse.wireless.WirelessDebugActivity

/**
 * 天上飞 v0.9.3 极简引导首页：
 * 顶栏状态胶囊 + 单一焦点状态卡（只给当前唯一主动作）+ 两行健康清单 + 折叠开关与设置。
 */
class MainActivity : Activity() {
    private lateinit var updateManager: UpdateManager
    private lateinit var deviceCode: String
    private var primaryActionMode: PrimaryActionMode = PrimaryActionMode.OPEN_PAIRING
    private var secondaryActionMode: SecondaryActionMode = SecondaryActionMode.NONE

    private val handler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 2000L)
        }
    }

    private var returningFromSystemWireless = false
    private var justUpdated = false
    private var autoReconnectAttemptedForUpdate = false

    private enum class PrimaryActionMode {
        OPEN_PAIRING,
        RECONNECT_HELPER,
        OPEN_SYSTEM_WIRELESS_DEBUG,
        REAUTHORIZE_RELAY,
        RESUME_FROM_PAUSE,
        NONE,
    }

    private enum class SecondaryActionMode {
        OPEN_WIRELESS_SETTINGS,
        OPEN_SYSTEM_WIRELESS_DEBUG,
        RETRY_RECONNECT,
        RELEASE_DISPLAY,
        NONE,
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val prefs = getSharedPreferences(MobileUseForegroundService.PREFS_NAME, MODE_PRIVATE)
        val currentVersionCode = runCatching {
            packageManager.getPackageInfo(packageName, 0).longVersionCode
        }.getOrDefault(0L)
        val lastVersionCode = prefs.getLong("last_seen_version_code", 0L)
        if (lastVersionCode in 1 until currentVersionCode) {
            justUpdated = true
        }
        if (currentVersionCode > 0L && currentVersionCode != lastVersionCode) {
            prefs.edit().putLong("last_seen_version_code", currentVersionCode).apply()
        }
        if (!prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false)) {
            MobileUseForegroundService.startService(this)
        }

        deviceCode = MobileUseForegroundService.getOrCreateDeviceId(this)
        findViewById<TextView>(R.id.device_code).text = deviceCode

        findViewById<Button>(R.id.primary_action).setOnClickListener {
            when (primaryActionMode) {
                PrimaryActionMode.OPEN_PAIRING -> openWirelessDebug()
                PrimaryActionMode.RECONNECT_HELPER -> {
                    WirelessAdbManager.get(this).requestConnect(null)
                    Toast.makeText(this, "正在重连后台虚拟屏…", Toast.LENGTH_SHORT).show()
                    refresh()
                }
                PrimaryActionMode.OPEN_SYSTEM_WIRELESS_DEBUG -> openSystemWirelessDebugging()
                PrimaryActionMode.REAUTHORIZE_RELAY -> {
                    MobileUseForegroundService.instance?.reauthorizeRelay()
                    refresh()
                }
                PrimaryActionMode.RESUME_FROM_PAUSE -> {
                    prefs.edit().putBoolean(MobileUseForegroundService.KEY_PAUSED, false).commit()
                    MobileUseForegroundService.startService(this, MobileUseForegroundService.ACTION_RESUME)
                    Toast.makeText(this, "已恢复后台运行", Toast.LENGTH_SHORT).show()
                    refresh()
                }
                PrimaryActionMode.NONE -> Unit
            }
        }

        findViewById<Button>(R.id.step_aside_toggle).setOnClickListener {
            val service = MobileUseForegroundService.instance
            if (service != null) {
                service.stepAside()
            } else {
                prefs.edit().putBoolean(MobileUseForegroundService.KEY_PAUSED, true).commit()
                KeepAliveJobService.cancel(this)
            }
            Toast.makeText(this, "已暂停让开，后台虚拟屏已关闭", Toast.LENGTH_SHORT).show()
            refresh()
        }

        findViewById<Button>(R.id.secondary_text_action).setOnClickListener {
            when (secondaryActionMode) {
                SecondaryActionMode.OPEN_WIRELESS_SETTINGS -> openWirelessDebug()
                SecondaryActionMode.OPEN_SYSTEM_WIRELESS_DEBUG -> openSystemWirelessDebugging()
                SecondaryActionMode.RETRY_RECONNECT -> {
                    WirelessAdbManager.get(this).requestConnect(null)
                    Toast.makeText(this, "正在重试连接后台虚拟屏…", Toast.LENGTH_SHORT).show()
                    refresh()
                }
                SecondaryActionMode.RELEASE_DISPLAY -> {
                    MobileUseForegroundService.instance?.releaseVirtualDisplay("已手动销毁后台屏")
                    Toast.makeText(this, "已关闭后台虚拟屏", Toast.LENGTH_SHORT).show()
                    refresh()
                }
                SecondaryActionMode.NONE -> Unit
            }
        }

        findViewById<View>(R.id.row_helper_state).setOnClickListener { openWirelessDebug() }
        findViewById<View>(R.id.row_authorized_clients).setOnClickListener {
            startActivity(Intent(this, AuthorizedClientsActivity::class.java))
        }
        findViewById<View>(R.id.row_safety_gate).setOnClickListener {
            startActivity(Intent(this, SafetySettingsActivity::class.java))
        }
        findViewById<View>(R.id.row_phone).setOnClickListener {
            startActivity(Intent(this, com.tianshangfei.mobileuse.phone.PhoneActivity::class.java))
        }
        findViewById<View>(R.id.row_audit_log).setOnClickListener {
            startActivity(Intent(this, AuditLogActivity::class.java))
        }
        findViewById<Button>(R.id.check_call_audio).setOnClickListener { button ->
            CallAudioCheck.show(this, button)
        }
        findViewById<Button>(R.id.open_self_check).setOnClickListener {
            startActivity(Intent(this, SelfCheckActivity::class.java))
        }
        findViewById<Button>(R.id.open_wireless_debug_settings).setOnClickListener { openWirelessDebug() }

        val brandGuide = BrandKeepAlivePolicy.forDevice(Build.MANUFACTURER, Build.BRAND)
        findViewById<TextView>(R.id.battery_title_text).text = brandGuide.batteryTitle
        findViewById<TextView>(R.id.autostart_title_text).text = brandGuide.autostartTitle
        findViewById<TextView>(R.id.autostart_caption_text).text = brandGuide.autostartCaption

        findViewById<Button>(R.id.copy_device_code).setOnClickListener {
            val clipboard = getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("${getString(R.string.app_name)} device code", deviceCode))
            Toast.makeText(this, R.string.device_code_copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.open_battery_settings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        findViewById<Button>(R.id.open_app_details).setOnClickListener {
            var opened = false
            for (vc in brandGuide.autostartIntents) {
                opened = runCatching {
                    startActivity(Intent().setComponent(ComponentName(vc.pkg, vc.cls)))
                    true
                }.getOrDefault(false)
                if (opened) break
            }
            if (!opened) {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
                )
            }
        }
        findViewById<Button>(R.id.open_install_settings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        }
        findViewById<Button>(R.id.preferences_toggle).setOnClickListener { button ->
            toggleSection(
                button as Button,
                findViewById(R.id.preferences_section),
                R.string.preferences_toggle,
                R.string.hide_preferences,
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

        val previewSwitch = findViewById<Switch>(R.id.switch_floating_preview)
        val muteSwitch = findViewById<Switch>(R.id.switch_audio_mute)
        val keepAliveSwitch = findViewById<Switch>(R.id.switch_keep_alive)
        val allowLockedSwitch = findViewById<Switch>(R.id.switch_allow_while_locked)
        val keepScreenSwitch = findViewById<Switch>(R.id.switch_keep_screen_on_active)

        previewSwitch.isChecked = prefs.getBoolean(MobileUseForegroundService.KEY_FLOATING_PREVIEW, true)
        muteSwitch.isChecked = prefs.getBoolean(MobileUseForegroundService.KEY_AUDIO_MUTE, true)
        keepAliveSwitch.isChecked = prefs.getBoolean(MobileUseForegroundService.KEY_KEEP_ALIVE, true)
        allowLockedSwitch.isChecked = prefs.getBoolean(MobileUseForegroundService.KEY_ALLOW_WHILE_LOCKED, true)
        keepScreenSwitch.isChecked = prefs.getBoolean(MobileUseForegroundService.KEY_KEEP_SCREEN_ON_ACTIVE, true)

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
        allowLockedSwitch.setOnCheckedChangeListener { _, checked ->
            val svc = MobileUseForegroundService.instance
            if (svc != null) svc.setAllowWhileLockedEnabled(checked)
            else prefs.edit().putBoolean(MobileUseForegroundService.KEY_ALLOW_WHILE_LOCKED, checked).commit()
        }
        keepScreenSwitch.setOnCheckedChangeListener { _, checked ->
            val svc = MobileUseForegroundService.instance
            if (svc != null) svc.setKeepScreenOnActiveEnabled(checked)
            else prefs.edit().putBoolean(MobileUseForegroundService.KEY_KEEP_SCREEN_ON_ACTIVE, checked).commit()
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
        if (!prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false)) {
            val svc = MobileUseForegroundService.instance
            if (svc == null) MobileUseForegroundService.startService(this)
            else svc.ensureRelayConnected()
        }
        handler.removeCallbacks(refreshRunnable)
        handler.post(refreshRunnable)
        val wireless = WirelessAdbManager.get(this)
        wireless.onSettingsChanged()
        if (returningFromSystemWireless) {
            returningFromSystemWireless = false
            if (wireless.paired() && wireless.state != WirelessAdbManager.STATE_READY) {
                wireless.requestConnect(null)
                Toast.makeText(this, "已返回，正在自动重连后台虚拟屏…", Toast.LENGTH_SHORT).show()
            }
        } else if (justUpdated && !autoReconnectAttemptedForUpdate && wireless.paired()) {
            autoReconnectAttemptedForUpdate = true
            if (wireless.state != WirelessAdbManager.STATE_READY) {
                wireless.requestConnect(null)
            }
        }
        if (::updateManager.isInitialized) updateManager.resumePendingInstall()
    }

    override fun onPause() {
        handler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    private fun openWirelessDebug() {
        startActivity(Intent(this, WirelessDebugActivity::class.java))
    }

    private fun openSystemWirelessDebugging() {
        returningFromSystemWireless = true
        try {
            startActivity(Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS"))
        } catch (_: ActivityNotFoundException) {
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
        } catch (_: SecurityException) {
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
        }
    }

    private fun refresh() {
        val prefs = getSharedPreferences(MobileUseForegroundService.PREFS_NAME, MODE_PRIVATE)
        val service = MobileUseForegroundService.instance
        val wireless = WirelessAdbManager.get(this)
        val paused = service?.isPaused() ?: prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false)
        val relayEnabled = service?.relayEnabled() ?: prefs.getBoolean(MobileUseForegroundService.KEY_RELAY_ENABLED, true)
        val relayConnected = service?.relayConnected() == true
        val authRequired = service?.relayAuthorizationRequired() == true
        val paired = wireless.paired()

        val statusPill = findViewById<TextView>(R.id.service_status)
        val setupTitle = findViewById<TextView>(R.id.setup_title)
        val heroDesc = findViewById<TextView>(R.id.hero_description)
        val primaryButton = findViewById<Button>(R.id.primary_action)
        val stepAsideToggle = findViewById<Button>(R.id.step_aside_toggle)
        val secondaryTextAction = findViewById<Button>(R.id.secondary_text_action)
        val checkRelayState = findViewById<TextView>(R.id.check_relay_state)
        val checkHelperState = findViewById<TextView>(R.id.check_helper_state)
        val checkClientsState = findViewById<TextView>(R.id.check_clients_state)
        val checkSafetyState = findViewById<TextView>(R.id.check_safety_state)
        val checkAuditState = findViewById<TextView>(R.id.check_audit_state)

        val blockedCount = service?.safetyStore?.blockedAppCount() ?: 0
        val confirmCount = service?.safetyStore?.confirmAppCount() ?: 0
        checkSafetyState.text = when {
            confirmCount > 0 -> "$blockedCount 不碰 · $confirmCount 确认 ›"
            blockedCount > 0 -> "$blockedCount 个不碰 ›"
            else -> "配置 ›"
        }
        checkSafetyState.setTextColor(getColor(if (blockedCount > 0) R.color.status_ok else R.color.text_secondary))

        val auditCount = service?.auditStore?.totalCount() ?: 0
        checkAuditState.text = if (auditCount > 0) "$auditCount 条记录 ›" else "暂无记录 ›"
        checkAuditState.setTextColor(getColor(R.color.text_secondary))

        val clientsStore = service?.clientsStore
        val pendingAuthCount = clientsStore?.listPendingRequests()?.size ?: 0
        val activeClientsCount = clientsStore?.activeClientCount() ?: 0
        when {
            pendingAuthCount > 0 -> {
                checkClientsState.text = "● $pendingAuthCount 条待审批 ›"
                checkClientsState.setTextColor(getColor(R.color.accent))
            }
            activeClientsCount > 0 -> {
                checkClientsState.text = "$activeClientsCount 台已授权 ›"
                checkClientsState.setTextColor(getColor(R.color.status_ok))
            }
            else -> {
                checkClientsState.text = "添加电脑 ›"
                checkClientsState.setTextColor(getColor(R.color.text_secondary))
            }
        }

        val overlayStatus = findViewById<TextView>(R.id.overlay_permission_status)
        val batteryPermission = findViewById<TextView>(R.id.battery_permission_status)
        val installPermission = findViewById<TextView>(R.id.install_permission_status)
        val relayToggle = findViewById<Button>(R.id.relay_toggle)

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

        // 更新两行状态清单 - 1. 云端连接
        when {
            paused -> {
                checkRelayState.text = "已暂停"
                checkRelayState.setTextColor(getColor(R.color.text_muted))
            }
            !relayEnabled -> {
                checkRelayState.text = "已手动断开"
                checkRelayState.setTextColor(getColor(R.color.text_muted))
            }
            authRequired -> {
                checkRelayState.text = "授权已过期"
                checkRelayState.setTextColor(getColor(R.color.status_attention))
            }
            relayConnected -> {
                checkRelayState.text = "● 已连接"
                checkRelayState.setTextColor(getColor(R.color.status_ok))
            }
            else -> {
                checkRelayState.text = "连接中…"
                checkRelayState.setTextColor(getColor(R.color.text_secondary))
            }
        }

        val bg = service?.backgroundStatusForUi()
        val bgState = bg?.optString("state").orEmpty()
        val helperReady = bg?.optBoolean("helperReady", false) == true
        val hasDisplay = bg != null && !bg.isNull("displayId")

        // 更新两行状态清单 - 2. 后台助手
        when {
            paused -> {
                checkHelperState.text = "已暂停"
                checkHelperState.setTextColor(getColor(R.color.text_muted))
            }
            helperReady -> {
                checkHelperState.text = "● 已连接 ›"
                checkHelperState.setTextColor(getColor(R.color.status_ok))
            }
            paired -> {
                checkHelperState.text = "未连接，去重连 ›"
                checkHelperState.setTextColor(getColor(R.color.status_attention))
            }
            else -> {
                checkHelperState.text = "未配对，去配对 ›"
                checkHelperState.setTextColor(getColor(R.color.accent_dark))
            }
        }

        // 更新顶部胶囊与焦点卡片（保证同一时刻只有一个清晰主动作）
        when {
            paused -> {
                setPill(statusPill, R.string.status_paused, R.drawable.bg_pill_muted, R.color.text_muted)
                setupTitle.setText(R.string.setup_title_paused)
                heroDesc.setText(R.string.hero_desc_paused)
                primaryActionMode = PrimaryActionMode.RESUME_FROM_PAUSE
                primaryButton.setText(R.string.resume_from_step_aside)
                primaryButton.visibility = View.VISIBLE
                stepAsideToggle.visibility = View.GONE
                secondaryActionMode = SecondaryActionMode.NONE
                secondaryTextAction.visibility = View.GONE
            }
            authRequired -> {
                setPill(statusPill, R.string.status_attention, R.drawable.bg_pill_attention, R.color.status_attention)
                setupTitle.setText(R.string.setup_title_authorization_expired)
                heroDesc.setText(R.string.hero_desc_auth_expired)
                primaryActionMode = PrimaryActionMode.REAUTHORIZE_RELAY
                primaryButton.setText(R.string.reauthorize)
                primaryButton.visibility = View.VISIBLE
                stepAsideToggle.visibility = View.GONE
                secondaryActionMode = SecondaryActionMode.NONE
                secondaryTextAction.visibility = View.GONE
            }
            helperReady -> {
                val activeRunning = bgState == "background" && hasDisplay
                if (activeRunning) {
                    val pkg = bg?.optString("package", "").orEmpty().ifBlank { "应用" }
                    setPill(statusPill, R.string.status_running, R.drawable.bg_pill_ok, R.color.status_ok)
                    setupTitle.setText(R.string.setup_title_running)
                    heroDesc.text = getString(R.string.hero_desc_running, pkg)
                } else if (bgState == "locked") {
                    setPill(statusPill, R.string.status_ready, R.drawable.bg_pill_ok, R.color.status_ok)
                    setupTitle.setText(R.string.setup_title_ready)
                    heroDesc.setText(R.string.hero_desc_locked)
                } else {
                    setPill(statusPill, R.string.status_ready, R.drawable.bg_pill_ok, R.color.status_ok)
                    setupTitle.setText(R.string.setup_title_ready)
                    heroDesc.setText(R.string.hero_desc_ready)
                }
                primaryActionMode = PrimaryActionMode.NONE
                primaryButton.visibility = View.GONE
                stepAsideToggle.visibility = View.VISIBLE
                if (hasDisplay) {
                    secondaryActionMode = SecondaryActionMode.RELEASE_DISPLAY
                    secondaryTextAction.setText(R.string.release_display_now)
                    secondaryTextAction.visibility = View.VISIBLE
                } else {
                    secondaryActionMode = SecondaryActionMode.NONE
                    secondaryTextAction.visibility = View.GONE
                }
            }
            paired -> {
                val connecting = wireless.state == WirelessAdbManager.STATE_CONNECTING
                val failed = wireless.state == WirelessAdbManager.STATE_FAILED
                setPill(
                    statusPill,
                    if (connecting) R.string.checking else R.string.status_reconnect,
                    R.drawable.bg_pill_attention,
                    R.color.status_attention,
                )
                stepAsideToggle.visibility = View.GONE
                primaryButton.visibility = View.VISIBLE
                secondaryTextAction.visibility = View.VISIBLE
                when {
                    failed -> {
                        setupTitle.text = if (justUpdated) "刚完成更新，请开启系统无线调试" else "需要开启系统无线调试"
                        heroDesc.text = "更新或切换网络后系统常会自动关闭无线调试。点下方直达系统设置打开开关，返回即自动重连，无需重新配对。"
                        primaryActionMode = PrimaryActionMode.OPEN_SYSTEM_WIRELESS_DEBUG
                        primaryButton.text = "去开启系统无线调试"
                        secondaryActionMode = SecondaryActionMode.RETRY_RECONNECT
                        secondaryTextAction.text = "已开启，点此重试重连"
                    }
                    connecting -> {
                        setupTitle.text = "正在连接后台虚拟屏…"
                        heroDesc.text = wireless.detail.ifBlank { "若系统无线调试开关已关闭，可直接点下方跳转开启，返回即自动连上。" }
                        primaryActionMode = PrimaryActionMode.OPEN_SYSTEM_WIRELESS_DEBUG
                        primaryButton.text = "去开启系统无线调试"
                        secondaryActionMode = SecondaryActionMode.OPEN_WIRELESS_SETTINGS
                        secondaryTextAction.text = "无线调试详情 / 重新配对"
                    }
                    else -> {
                        setupTitle.text = if (justUpdated) "刚完成更新，需重连后台虚拟屏" else getString(R.string.setup_title_reconnect)
                        heroDesc.text = wireless.detail.ifBlank { getString(R.string.hero_desc_reconnect) }
                        primaryActionMode = PrimaryActionMode.RECONNECT_HELPER
                        primaryButton.setText(R.string.action_reconnect_now)
                        secondaryActionMode = SecondaryActionMode.OPEN_SYSTEM_WIRELESS_DEBUG
                        secondaryTextAction.text = "去开启系统无线调试"
                    }
                }
            }
            else -> {
                setPill(statusPill, R.string.status_waiting, R.drawable.bg_pill_attention, R.color.status_attention)
                setupTitle.setText(R.string.setup_title_pending)
                heroDesc.setText(R.string.hero_desc_pending)
                primaryActionMode = PrimaryActionMode.OPEN_PAIRING
                primaryButton.setText(R.string.action_go_pair)
                primaryButton.visibility = View.VISIBLE
                stepAsideToggle.visibility = View.GONE
                secondaryActionMode = SecondaryActionMode.NONE
                secondaryTextAction.visibility = View.GONE
            }
        }
    }

    private fun setPill(view: TextView, textRes: Int, bgRes: Int, colorRes: Int) {
        view.setText(textRes)
        view.setBackgroundResource(bgRes)
        view.setTextColor(getColor(colorRes))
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
