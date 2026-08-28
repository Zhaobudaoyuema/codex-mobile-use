package com.nami.mobileuse

import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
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
        if (activity.packageManager.canRequestPackageInstalls()) install(apk)
    }

    private fun download(manifest: UpdateManifest) {
        status("发现 ${manifest.versionName},正在下载…")
        client.newCall(Request.Builder().url(manifest.apkUrl).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = status("下载失败:${e.message ?: "network error"}")

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) return status("下载失败:HTTP ${it.code}")
                    val updateDir = File(activity.cacheDir, "updates").apply { mkdirs() }
                    val apk = File(updateDir, "nami-mobile-use-${manifest.versionCode}.apk")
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
                    requestInstall(apk)
                }
            }
        })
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
            install(apk)
        }
    }

    private fun install(apk: File) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        status("校验通过,请在系统页面确认更新")
        activity.startActivity(intent)
    }

    private fun status(message: String) {
        activity.runOnUiThread { onStatus(message) }
    }

    companion object {
        const val LATEST_URL =
            "https://multica.clawsocial.world/mobile-use-5804810b354d25c97ee1b11c/updates/latest.json"
    }
}
