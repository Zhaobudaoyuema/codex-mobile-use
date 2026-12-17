package com.tianshangfei.mobileuse.background

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Process
import org.json.JSONObject

/** Inspect the helper's own permissions and audio devices. Never open or redirect a stream. */
internal object CallAudioProbe {
    fun inspect(context: Context): JSONObject {
        val uid = Process.myUid()
        check(uid == ShellContext.SHELL_UID)
        val result = JSONObject().put("uid", uid)
        // Explicit PID/UID: this method is entered through a Binder call from the app.
        for (name in listOf("RECORD_AUDIO", "CAPTURE_AUDIO_OUTPUT", "MODIFY_PHONE_STATE",
                "MODIFY_AUDIO_SETTINGS", "CALL_AUDIO_INTERCEPTION")) {
            runCatching {
                context.checkPermission("android.permission.$name", Process.myPid(), uid) ==
                    PackageManager.PERMISSION_GRANTED
            }.onSuccess { result.put(name, it) }
        }
        val manager = runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull()
            ?: runCatching {
                // app_process has no standard Application on some vendor builds.
                AudioManager::class.java.getConstructor(Context::class.java).newInstance(context)
            }.getOrNull() ?: return result
        fun route(key: String, direction: Int) {
            runCatching {
                manager.getDevices(direction).any { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
            }.onSuccess { result.put(key, it) }
        }
        route("rx", AudioManager.GET_DEVICES_INPUTS)
        route("tx", AudioManager.GET_DEVICES_OUTPUTS)
        if (Build.VERSION.SDK_INT >= 33 && result.optBoolean("CALL_AUDIO_INTERCEPTION")) {
            // Some ROMs hide the policy query. An unavailable query is not a denial.
            runCatching {
                AudioManager::class.java.getMethod("isPstnCallAudioInterceptable").invoke(manager) as Boolean
            }.onSuccess { result.put("policy", it) }
        }
        return result
    }
}
