package com.tianshangfei.mobileuse

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.Settings
import com.tianshangfei.mobileuse.background.BackgroundHelperHub
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

data class UpdateManifest(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
) {
    companion object {
        fun parse(json: JSONObject): UpdateManifest {
            val versionCode = json.optLong("versionCode", -1)
            val versionName = json.optString("versionName", "")
            val apkUrl = json.optString("apkUrl", "")
            val sha256 = json.optString("sha256", "").lowercase()
            require(versionCode > 0) { "invalid versionCode" }
            require(versionName.isNotBlank()) { "invalid versionName" }
            require(apkUrl.startsWith("https://")) { "apkUrl must use https" }
            require(sha256.matches(Regex("[0-9a-f]{64}"))) { "invalid sha256" }
            return UpdateManifest(versionCode, versionName, apkUrl, sha256)
        }
    }
}

object UpdateIntegrity {
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

class UpdateManager(
    private val activity: MainActivity,
    private val onStatus: (String) -> Unit,
) {
    private val client = OkHttpClient()
    private var pendingApk: File? = null

    fun checkAndInstall() {
        if (LATEST_URL.isBlank()) {
            status("未配置更新源地址")
            return
        }
        status("正在检查更新…")
        client.newCall(Request.Builder().url(LATEST_URL).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = status("检查更新失败:${e.message ?: "network error"}")

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) return status("检查更新失败:HTTP ${it.code}")
                    val manifest = try {
                        UpdateManifest.parse(JSONObject(it.body?.string().orEmpty()))
                    } catch (e: Exception) {
                        return status("更新信息无效:${e.message}")
                    }
                    val current = activity.packageManager.getPackageInfo(activity.packageName, 0)
                    if (manifest.versionCode <= current.longVersionCode) {
                        return status("已是最新版 ${current.versionName}")
                    }
                    download(manifest)
                }
            }
        })
    }

    fun resumePendingInstall() {
        val apk = pendingApk ?: return
        if (activity.packageManager.canRequestPackageInstalls()) {
            pendingApk = null
            install(apk)
        }
    }

    fun handleInstallStatus(intent: Intent?) {
        if (intent?.action != ACTION_INSTALL_STATUS) return
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmation = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmation == null) {
                    status("无法打开系统安装确认页")
                } else {
                    activity.startActivity(confirmation)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> status("更新安装完成")
            PackageInstaller.STATUS_FAILURE_ABORTED -> status("已取消更新")
            else -> status("更新失败:${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown error"}")
        }
    }

    private fun download(manifest: UpdateManifest) {
        status("发现 ${manifest.versionName},正在下载…")
        client.newCall(Request.Builder().url(manifest.apkUrl).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = status("下载失败:${e.message ?: "network error"}")

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) return status("下载失败:HTTP ${it.code}")
                    val updateDir = File(activity.cacheDir, "updates").apply { mkdirs() }
                    val apk = File(updateDir, "tianshangfei-${manifest.versionCode}.apk")
                    try {
                        it.body?.byteStream()?.use { input -> apk.outputStream().use { output -> input.copyTo(output) } }
                            ?: throw IOException("empty response")
                        if (UpdateIntegrity.sha256(apk) != manifest.sha256) throw IOException("SHA-256 mismatch")
                        verifyPackage(apk, manifest)
                    } catch (e: Exception) {
                        apk.delete()
                        return status("更新校验失败:${e.message}")
                    }
                    pendingApk = apk
                    tryPrivilegedInstallOrFallback(apk, manifest.versionName)
                }
            }
        })
    }

    /**
     * 优先走已就绪的 uid 2000 ADB Helper 执行特权静默覆盖安装（此前已完成 SHA-256 + 同包名 + 同签名严格校验）；
     * 若 Helper 未连接或系统策略拒绝（如未开 USB 安装），自动无缝回退标准系统安装确认页。
     */
    private fun tryPrivilegedInstallOrFallback(apk: File, versionName: String) {
        val shell = BackgroundHelperHub.get(activity).shellOrNull()
        if (shell == null) {
            requestInstall(apk)
            return
        }
        status("正在特权静默安装 $versionName…")
        Thread {
            val result = runCatching {
                val pfd = ParcelFileDescriptor.open(apk, ParcelFileDescriptor.MODE_READ_ONLY)
                try {
                    shell.installApkFromFd(pfd, apk.length())
                } finally {
                    runCatching { pfd.close() }
                }
            }.getOrElse { "err:${it.javaClass.simpleName}" }
            if (result == "ok") {
                pendingApk = null
                status("静默安装完成，正在重启至 $versionName…")
            } else {
                // 特权安装不可用时自动降级到系统标准安装确认页
                status("正在调起系统安装确认…")
                requestInstall(apk)
            }
        }.apply { isDaemon = true; start() }
    }

    @Suppress("DEPRECATION")
    private fun verifyPackage(apk: File, manifest: UpdateManifest) {
        val archive = activity.packageManager.getPackageArchiveInfo(
            apk.absolutePath,
            PackageManager.GET_SIGNING_CERTIFICATES,
        )
            ?: error("invalid APK")
        require(archive.packageName == activity.packageName) { "package name mismatch" }
        require(archive.longVersionCode == manifest.versionCode) { "versionCode mismatch" }
        val current = activity.packageManager.getPackageInfo(
            activity.packageName,
            PackageManager.GET_SIGNING_CERTIFICATES,
        )
        require(signerDigests(archive) == signerDigests(current)) { "signing certificate mismatch" }
    }

    private fun signerDigests(info: PackageInfo): Set<String> =
        info.signingInfo?.apkContentsSigners.orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()

    private fun requestInstall(apk: File) {
        activity.runOnUiThread {
            if (!activity.packageManager.canRequestPackageInstalls()) {
                status("请先允许本 App 安装未知应用,返回后将继续更新")
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")),
                )
                return@runOnUiThread
            }
            pendingApk = null
            install(apk)
        }
    }

    private fun install(apk: File) {
        try {
            val installer = activity.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(activity.packageName)
                if (Build.VERSION.SDK_INT >= 31) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                }
            }
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                apk.inputStream().buffered().use { input ->
                    session.openWrite("base.apk", 0, apk.length()).use { output ->
                        input.copyTo(output)
                        session.fsync(output)
                    }
                }
                val callback = Intent(activity, MainActivity::class.java).apply {
                    action = ACTION_INSTALL_STATUS
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val statusReceiver = PendingIntent.getActivity(
                    activity,
                    sessionId,
                    callback,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(statusReceiver.intentSender)
            }
            status("安装包已提交,请在系统页面确认更新")
        } catch (e: Exception) {
            status("提交更新失败:${e.message ?: "unknown error"}")
        }
    }

    private fun status(message: String) {
        activity.runOnUiThread { onStatus(message) }
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "com.tianshangfei.mobileuse.INSTALL_STATUS"
        val LATEST_URL: String = BuildConfig.DEFAULT_UPDATE_URL
    }
}
