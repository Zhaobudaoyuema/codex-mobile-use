/*
 * Companion registration based on Mika CallTelecomAccess, 604fcd6, Apache-2.0.
 * Copyright 2026 wangzan101. Restricted to this package and explicit local setup.
 */
package com.tianshangfei.mobileuse.phone

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.telecom.TelecomManager
import android.widget.TextView
import com.tianshangfei.mobileuse.background.BackgroundHelperHub

internal object AgentAccess {
    const val REQUEST = 719
    private val required = arrayOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE)
    private fun prefs(c: Context) = c.getSharedPreferences("agent_calls", Context.MODE_PRIVATE)
    private fun boot(c: Context) = Settings.Global.getInt(c.contentResolver, Settings.Global.BOOT_COUNT, -1)
    private fun granted(c: Context) = required.all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    private fun managed(c: Context) = Build.VERSION.SDK_INT >= 31 &&
        c.getSystemService(TelecomManager::class.java)?.hasManageOngoingCallsPermission() == true

    fun enabled(c: Context) = prefs(c).getBoolean("enabled", false)
    fun ready(c: Context) = enabled(c) && granted(c) && boot(c) >= 0 &&
        prefs(c).getInt("registered", -1) == boot(c) && managed(c)
    fun label(c: Context) = when {
        ready(c) -> "已允许 Agent 外拨 · 关闭"
        prefs(c).getBoolean("cleanup", false) -> "完成移除电话伴侣"
        enabled(c) -> "重新连接电话伴侣"
        else -> "授权 Agent 自动外拨"
    }

    fun configure(activity: Activity, button: TextView, status: TextView) {
        if (activity.display?.displayId != android.view.Display.DEFAULT_DISPLAY) return
        if (prefs(activity).getBoolean("cleanup", false)) return apply(activity, button, status, false)
        if (ready(activity)) return apply(activity, button, status, false)
        if (!enabled(activity) && !VoiceKey(activity).configured) {
            status.text = "请先在右上角「管理」中保存豆包语音密钥"
            return
        }
        val retain = CallHistory.keepText(activity)
        val notice = if (retain) "本机加密保存任务和通话原文。" else "本机只保存通话概况。"
        val prompt = AlertDialog.Builder(activity).setTitle("允许已配对的 Agent 直接打电话？")
            .setMessage("所有已配对电脑可设置外拨音色，并用默认 SIM 卡拨出普通国内电话，无需逐通确认，可能产生话费和模型费。请只配对可信电脑。\n\n允许电话权限，并通过无线调试助手注册本应用为通话伴侣，保留系统拨号器。接通后自动静音并向对方说明 AI 身份，对话由豆包处理，文字经中转返回发起任务。${notice}不会自动接听来电。可在此关闭。")
            .setNegativeButton("取消", null)
            .setPositiveButton("允许外拨") { _, _ ->
                if (!granted(activity)) activity.requestPermissions(required, REQUEST)
                else apply(activity, button, status, true)
            }
        if (enabled(activity)) prompt.setNeutralButton("关闭外拨") { _, _ -> apply(activity, button, status, false) }
        prompt.show().getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
    }

    // Telecom's companion list can be lost on reboot. Never restore a revoked permission.
    @Synchronized fun restoreIfNeeded(c: Context) {
        if (!enabled(c) || !granted(c) || !managed(c) || boot(c) < 0 ||
            prefs(c).getInt("registered", -1) == boot(c)) return
        register(c, true)
    }

    @Synchronized private fun register(c: Context, on: Boolean): Boolean {
        val prefs = prefs(c)
        if (!prefs.contains("keep_text")) CallHistory.setKeepText(c, CallHistory.keepText(c))
        if (!on) {
            prefs.edit().putBoolean("enabled", false).remove("registered").putBoolean("cleanup", true).commit()
            AgentCalls.cancel()
        }
        val shell = BackgroundHelperHub.get(c).shellOrNull() ?: return false
        if (on && (!granted(c) || Build.VERSION.SDK_INT < 31 || boot(c) < 0)) return false
        if (!shell.setPhoneCompanion(on)) return false
        if (on && !managed(c)) {
            shell.setPhoneCompanion(false)
            return false
        }
        return prefs.edit().putBoolean("enabled", on).putBoolean("cleanup", false)
            .putInt("registered", if (on) boot(c) else -1).commit()
    }

    fun apply(activity: Activity, button: TextView, status: TextView, on: Boolean) {
        if (on && activity.display?.displayId != android.view.Display.DEFAULT_DISPLAY) return
        val c = activity.applicationContext
        button.isEnabled = false
        status.text = "正在更新电话伴侣…"
        Thread {
            val ok = runCatching { register(c, on) }.getOrDefault(false)
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                button.isEnabled = true
                button.text = label(c)
                (activity as? PhoneActivity)?.refreshSettings()
                status.text = when {
                    !ok && !on -> "已停用外拨。请重连后台助手后完成移除"
                    !ok -> "注册失败，请检查电话权限与无线调试。部分系统不支持电话伴侣"
                    on -> "已启用 · Agent 可直接使用默认 SIM 卡"
                    else -> "已关闭 Agent 外拨"
                }
            }
        }.start()
    }
}
