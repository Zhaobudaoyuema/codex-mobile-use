package com.nami.mobileuse

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Explicit opt-in, new incoming SMS only. No inbox scan, SMS sending or plaintext disk logs. */
object SmsBridge {
    private const val JOB_ID = 6100
    private const val ALIAS = "nami_sms_queue_v1"
    private const val TTL_MS = 600_000L
    private val queueLock = Any()
    private val worker = Executors.newSingleThreadExecutor()
    private val client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    private val media = "application/json; charset=utf-8".toMediaType()
    private fun prefs(c: Context) = c.getSharedPreferences("nami_sms", Context.MODE_PRIVATE)
    private fun relayPrefs(c: Context) = c.getSharedPreferences(MobileAccessibilityService.PREFS_NAME, Context.MODE_PRIVATE)
    fun enabled(c: Context) = prefs(c).getBoolean("enabled", false)
    fun permission(c: Context) = c.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
    private fun relayEnabled(c: Context) = relayPrefs(c).getBoolean(MobileAccessibilityService.KEY_RELAY_ENABLED, true)

    fun setEnabled(c: Context, enabled: Boolean) {
        synchronized(queueLock) {
            prefs(c).edit().putBoolean("enabled", enabled).commit()
            if (!enabled) prefs(c).edit().remove("queue").commit()
        }
        if (!enabled) c.getSystemService(JobScheduler::class.java).cancel(JOB_ID)
        kick(c)
    }

    private fun secret(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    // Called under queueLock. The OS keystore key is non-exportable; backup is disabled.
    private fun readQueue(c: Context): List<JSONObject> {
        val encoded = prefs(c).getString("queue", null) ?: return emptyList()
        return try {
            val blob = JSONObject(encoded)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, Base64.decode(blob.getString("iv"), Base64.NO_WRAP)))
            val array = JSONArray(String(cipher.doFinal(Base64.decode(blob.getString("data"), Base64.NO_WRAP)), Charsets.UTF_8))
            (0 until array.length()).map { array.getJSONObject(it) }
                .filter { it.optDouble("received_at") * 1000 > System.currentTimeMillis() - TTL_MS }
        } catch (_: Exception) {
            prefs(c).edit().remove("queue").putString("result", "本地加密队列无法读取，已清除").commit()
            emptyList()
        }
    }

    private fun saveQueue(c: Context, events: List<JSONObject>) {
        if (events.isEmpty()) { prefs(c).edit().remove("queue").commit(); return }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret())
        val encrypted = cipher.doFinal(JSONArray(events).toString().toByteArray(Charsets.UTF_8))
        val blob = JSONObject().put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(encrypted, Base64.NO_WRAP))
        check(prefs(c).edit().putString("queue", blob.toString()).commit())
    }

    fun receive(c: Context, sender: String, body: String, sentAt: Long, subscription: Int, test: Boolean = false) {
        synchronized(queueLock) {
            if (!enabled(c) || (!test && !permission(c))) return
            val now = System.currentTimeMillis()
            val event = JSONObject().put("event_id", if (test) UUID.randomUUID().toString() else
                UUID.nameUUIDFromBytes("$sender\u0000$sentAt\u0000$subscription\u0000$body".toByteArray(Charsets.UTF_8)).toString())
                .put("sender", sender.take(128)).put("body", body.take(8192))
                .put("received_at", now / 1000.0).put("sent_at", sentAt.coerceAtLeast(1) / 1000.0)
                .put("subscription_id", subscription).put("test", test)
            val current = readQueue(c)
            saveQueue(c, (current + event).takeLast(100))
            if (!test) {
                prefs(c).edit().putLong("last_received", now).commit()
                SmsDiagnostics.stage(c, "queued")
            }
            if (current.size >= 100) prefs(c).edit().putString("result", "队列已满，最早待传消息已移除").commit()
        }
        // A scheduler error must not suppress the immediate upload attempt.
        try { schedule(c) } catch (error: Exception) { SmsDiagnostics.stage(c, "schedule_failed", error) }
        kick(c)
    }

    fun kick(c: Context) {
        val app = c.applicationContext
        worker.execute { if (flush(app)) schedule(app) }
    }

    fun retry(c: Context, complete: (Boolean) -> Unit) {
        val app = c.applicationContext
        worker.execute { complete(flush(app)) }
    }

    fun reportLocalFailure(c: Context) {
        prefs(c).edit().putString("result", "接收保存失败，请打开应用重试并检查存储空间").apply()
    }

    private fun schedule(c: Context) {
        // Retry survives process death/reboot. Android may defer the job in Doze.
        val job = JobInfo.Builder(JOB_ID, ComponentName(c, SmsRetryJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setMinimumLatency(30_000)
            .setPersisted(true).setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build()
        c.getSystemService(JobScheduler::class.java).schedule(job)
    }

    private fun post(c: Context, suffix: String, payload: JSONObject): Int {
        val rp = relayPrefs(c)
        val url = (rp.getString(MobileAccessibilityService.KEY_RELAY_URL, MobileAccessibilityService.DEFAULT_RELAY_URL) ?: "")
            .replaceFirst("wss://", "https://").trimEnd('/')
        // Real SMS never leaves via cleartext or a redirect.
        if (!url.startsWith("https://")) return -2
        val key = rp.getString(MobileAccessibilityService.KEY_DEVICE_KEY, "").orEmpty()
        if (key.isBlank()) return 401
        val id = MobileAccessibilityService.getOrCreateDeviceId(c)
        val request = Request.Builder().url("$url/api/mobile/targets/$id/sms/$suffix")
            .header("X-Device-Key", key).post(payload.toString().toRequestBody(media)).build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) response.code
            else {
                val ack = JSONObject(response.body?.string().orEmpty())
                if (ack.optBoolean("accepted") && (suffix != "events" || ack.optString("event_id") == payload.optString("event_id"))) 200 else -3
            }
        }
    }

    private fun flush(c: Context): Boolean {
        try {
            if (!relayEnabled(c)) return enabled(c) && synchronized(queueLock) { readQueue(c).isNotEmpty() }
            val events = synchronized(queueLock) { readQueue(c).also { saveQueue(c, it) } }
            for (event in events) {
                if (!enabled(c) || !relayEnabled(c)) break
                if (!event.optBoolean("test") && !permission(c)) {
                    synchronized(queueLock) { saveQueue(c, readQueue(c).filter { it.optBoolean("test") }) }
                    break
                }
                val result = post(c, "events", event)
                SmsDiagnostics.upload(c, event.optBoolean("test"), result)
                if (result == 200 || result == 422) {
                    synchronized(queueLock) {
                        saveQueue(c, readQueue(c).filter { it.optString("event_id") != event.optString("event_id") })
                        prefs(c).edit().putString("result", if (result == 200) "Relay 已确认接收" else "消息过期或手机时间异常，未上传")
                            .putLong("last_uploaded", if (result == 200) System.currentTimeMillis() else prefs(c).getLong("last_uploaded", 0)).commit()
                    }
                } else {
                    prefs(c).edit().putString("result", "等待重试（状态 $result）；401/410 时请重新授权连接").apply()
                    break
                }
            }
            if (relayEnabled(c)) {
                val result = post(c, "status", status(c))
                if (result != 200) prefs(c).edit().putString("result", "诊断上报未完成（状态 $result）").apply()
            }
        } catch (error: Exception) {
            SmsDiagnostics.stage(c, "flush_failed", error)
            prefs(c).edit().putString("result", "网络或队列暂不可用，等待重试").apply()
        }
        return enabled(c) && synchronized(queueLock) { readQueue(c).isNotEmpty() }
    }

    fun status(c: Context): JSONObject = JSONObject()
        .put("enabled", enabled(c)).put("permission", permission(c)).put("relay_enabled", relayEnabled(c))
        .put("default_sms", Telephony.Sms.getDefaultSmsPackage(c) == c.packageName)
        .put("android_version", android.os.Build.VERSION.RELEASE)
        .put("app_version", c.packageManager.getPackageInfo(c.packageName, 0).versionName)
        .put("last_received_at", prefs(c).getLong("last_received", 0) / 1000.0)
        .put("pending", synchronized(queueLock) { readQueue(c).size })

    fun diagnostic(c: Context): String {
        val p = prefs(c)
        fun time(key: String): String = p.getLong(key, 0).let {
            if (it == 0L) "尚无" else java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it))
        }
        val pending = synchronized(queueLock) { readQueue(c).size }
        return "短信同步：${if (enabled(c)) "已开启" else "已关闭"}\n" +
            "接收权限：${if (permission(c)) "已授予" else "未授予，请申请权限"}\n" +
            "连接开关：${if (relayEnabled(c)) "开启" else "暂停"}\n" +
            "默认短信应用：${Telephony.Sms.getDefaultSmsPackage(c) ?: "未知"}\n" +
            "最近真实短信：${time("last_received")}\n最近上传确认：${time("last_uploaded")}\n待传消息：$pending\n" +
            p.getString("result", "请先发送测试事件，再用真实短信验证")
    }
}
