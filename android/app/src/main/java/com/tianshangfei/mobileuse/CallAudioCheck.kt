package com.tianshangfei.mobileuse

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.view.View
import com.tianshangfei.mobileuse.background.BackgroundHelperHub
import com.tianshangfei.mobileuse.core.CallAudioReport
import org.json.JSONObject

internal object CallAudioCheck {
    fun show(activity: Activity, button: View) {
        button.isEnabled = false
        val dialog = AlertDialog.Builder(activity)
            .setTitle("通话能力检测")
            .setMessage("正在检查本机通话条件…")
            .setNegativeButton("关闭", null)
            .setPositiveButton("复制报告", null)
            .show()
        val copy = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        copy.isEnabled = false
        val ui = Handler(Looper.getMainLooper())
        var expired = false
        val timeout = Runnable {
            expired = true
            button.isEnabled = true
            if (dialog.isShowing) dialog.setMessage("检测超时，请重连后台助手后重试。")
        }
        ui.postDelayed(timeout, 8000)
        val app = activity.applicationContext
        Thread {
            val report = runCatching { inspect(app) }.getOrDefault("检测未完成，请重连后台助手后重试。")
            activity.runOnUiThread {
                ui.removeCallbacks(timeout)
                if (activity.isFinishing || activity.isDestroyed || expired) return@runOnUiThread
                button.isEnabled = true
                if (!dialog.isShowing) return@runOnUiThread
                dialog.setMessage(report)
                copy.isEnabled = true
                copy.setOnClickListener {
                    val text = "天上飞 · ${Build.MODEL} · Android ${Build.VERSION.RELEASE}\n$report"
                    app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                        ClipData.newPlainText("通话能力检测", text),
                    )
                    copy.text = "已复制"
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun inspect(app: Context): String {
        val tm = runCatching { app.getSystemService(TelephonyManager::class.java) }.getOrNull()
        val voice = runCatching { tm?.isVoiceCapable }.getOrNull()
        val sim = runCatching {
            val states = tm?.let { phone -> (0 until phone.activeModemCount).map { phone.getSimState(it) } }.orEmpty()
            when {
                states.any { it == TelephonyManager.SIM_STATE_READY } -> true
                states.isEmpty() || TelephonyManager.SIM_STATE_UNKNOWN in states -> null
                else -> false
            }
        }.getOrNull()
        val dialer = runCatching {
            app.getSystemService(TelecomManager::class.java)?.let { !it.defaultDialerPackage.isNullOrBlank() }
        }.getOrNull()
        val probe = runCatching {
            BackgroundHelperHub.get(app).shellOrNull()?.callAudioPreflight()?.let { JSONObject(it) }
        }.getOrNull()
        return CallAudioReport.render(Build.VERSION.SDK_INT, voice, sim, dialer, probe)
    }
}
