package com.nami.mobileuse

import android.Manifest
import android.app.ActivityManager
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.UserManager
import org.json.JSONObject

/** Stage evidence only: never records sender, message body, PDU bytes, OTP or exception messages. */
object SmsDiagnostics {
    private fun prefs(c: Context) = c.getSharedPreferences("nami_sms_diagnostics", Context.MODE_PRIVATE)

    @Synchronized
    fun initialize(c: Context) {
        val p = prefs(c)
        if (!p.contains("started_at")) p.edit().putLong("started_at", System.currentTimeMillis()).commit()
    }

    @Synchronized
    fun stage(c: Context, name: String, failure: Exception? = null) {
        initialize(c)
        val p = prefs(c)
        val edit = p.edit().putString("last_stage", name).putLong("last_stage_at", System.currentTimeMillis())
        if (name == "broadcast_entered") edit.putInt("broadcast_count", p.getInt("broadcast_count", 0) + 1)
            .putLong("last_broadcast_at", System.currentTimeMillis())
        if (name == "parsed") edit.putInt("parsed_count", p.getInt("parsed_count", 0) + 1)
        if (name == "queued") edit.putInt("queued_count", p.getInt("queued_count", 0) + 1)
        if (failure != null) edit.putString("last_error_stage", name)
            .putString("last_error_class", failure.javaClass.simpleName.take(80))
            .putLong("last_error_at", System.currentTimeMillis())
        edit.commit()
    }

    @Synchronized
    fun upload(c: Context, test: Boolean, http: Int) {
        prefs(c).edit().putInt("last_upload_http", http).putBoolean("last_upload_test", test)
            .putLong("last_upload_attempt_at", System.currentTimeMillis()).commit()
    }

    fun snapshot(c: Context): JSONObject {
        initialize(c)
        val p = prefs(c)
        val result = JSONObject().put("captured_at", System.currentTimeMillis() / 1000.0)
            .put("started_at", p.getLong("started_at", 0) / 1000.0)
            .put("sdk", Build.VERSION.SDK_INT).put("security_patch", Build.VERSION.SECURITY_PATCH)
            .put("build_id", Build.DISPLAY)
            .put("sms", SmsBridge.status(c))
            .put("receiver_component_state", c.packageManager.getComponentEnabledSetting(ComponentName(c, SmsReceiver::class.java)))
            .put("background_restricted", c.getSystemService(ActivityManager::class.java).isBackgroundRestricted)
            .put("battery_exempt", c.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName))
            .put("user_unlocked", c.getSystemService(UserManager::class.java).isUserUnlocked)
            .put("sensitive_sms_permission", c.checkSelfPermission("android.permission.RECEIVE_SENSITIVE_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED)
        val mode = runCatching { c.getSystemService(AppOpsManager::class.java)
            .unsafeCheckOpNoThrow(AppOpsManager.OPSTR_RECEIVE_SMS, Process.myUid(), c.packageName) }.getOrNull()
        result.put("receive_sms_appop", when (mode) {
            AppOpsManager.MODE_ALLOWED -> "allowed"
            AppOpsManager.MODE_IGNORED -> "ignored"
            AppOpsManager.MODE_ERRORED -> "errored"
            AppOpsManager.MODE_DEFAULT -> "default"
            AppOpsManager.MODE_FOREGROUND -> "foreground_only"
            else -> "unknown"
        })
        for (key in listOf("broadcast_count", "parsed_count", "queued_count")) result.put(key, p.getInt(key, 0))
        for (key in listOf("last_broadcast_at", "last_stage_at", "last_error_at", "last_upload_attempt_at")) result.put(key, p.getLong(key, 0) / 1000.0)
        for (key in listOf("last_stage", "last_error_stage", "last_error_class")) result.put(key, p.getString(key, ""))
        result.put("last_upload_http", if (p.contains("last_upload_http")) p.getInt("last_upload_http", 0) else JSONObject.NULL)
            .put("last_upload_test", if (p.contains("last_upload_test")) p.getBoolean("last_upload_test", false) else JSONObject.NULL)
        return result
    }
}
