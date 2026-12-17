package com.tianshangfei.mobileuse.background

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import com.tianshangfei.mobileuse.MobileUseForegroundService
import com.tianshangfei.mobileuse.core.HandoffPolicy
import com.tianshangfei.mobileuse.core.NonceGate
import com.tianshangfei.mobileuse.phone.AgentAccess
import java.security.MessageDigest

/** App 进程中的 helper 落点。普通 App 被 Provider 权限和 UID 双重拒绝。 */
class BackgroundHelperHub private constructor(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(MobileUseForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
    private val nonces = NonceGate()
    private val appToken = Binder()

    @Volatile
    private var shell: IFlyShell? = null

    @Volatile
    var lossListener: (() -> Unit)? = null

    val ready: Boolean get() = shell?.asBinder()?.isBinderAlive == true

    fun shellOrNull(): IFlyShell? = shell?.takeIf { it.asBinder().isBinderAlive }

    @Synchronized
    fun launchInfo(): Bundle {
        if (prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false) ||
            !prefs.getBoolean(MobileUseForegroundService.KEY_BACKGROUND_ENABLED, true) ||
            !prefs.getBoolean(MobileUseForegroundService.KEY_RELAY_ENABLED, true)
        ) {
            throw SecurityException("background handoff is disabled")
        }
        val info = app.packageManager.getPackageInfo(
            app.packageName,
            android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES,
        )
        val signers = info.signingInfo?.apkContentsSigners ?: throw SecurityException("signing identity unavailable")
        require(signers.size == 1) { "multiple signers are not supported" }
        return Bundle().apply {
            putString(KEY_PACKAGE, app.packageName)
            putInt(KEY_APP_UID, app.applicationInfo.uid)
            putString(KEY_APK, app.applicationInfo.sourceDir)
            putString(KEY_HELPER, FlyHelperMain::class.java.name)
            putString(KEY_CERT, certificatePin(signers.single().toByteArray()))
            putString(KEY_NONCE, nonces.issue())
        }
    }

    @Synchronized
    fun offer(extras: Bundle?, callingUid: Int, callingPid: Int): Bundle {
        val binder = extras?.getBinder(KEY_BINDER)
        val facts = HandoffPolicy.Facts(
            callingUid = callingUid,
            callingPid = callingPid,
            reportedUid = extras?.getInt(KEY_REPORTED_UID, -1) ?: -1,
            reportedPid = extras?.getInt(KEY_REPORTED_PID, -1) ?: -1,
            helperApk = extras?.getString(KEY_APK),
            appApk = app.applicationInfo.sourceDir,
            hasBinder = binder != null,
            backgroundEnabled = prefs.getBoolean(MobileUseForegroundService.KEY_BACKGROUND_ENABLED, true),
            relayEnabled = prefs.getBoolean(MobileUseForegroundService.KEY_RELAY_ENABLED, true),
            paused = prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false),
        )
        HandoffPolicy.rejection(facts)?.let { return reject(it) }
        val nonce = extras?.getString(KEY_NONCE)
        if (!nonces.isValid(nonce)) return reject("bad_nonce")
        val candidate = IFlyShell.Stub.asInterface(binder)
        val identity = runCatching { candidate.identity() }.getOrNull()
        if (identity == null || identity.size != 2 || identity[0] != callingUid || identity[1] != callingPid) {
            return reject("binder_elsewhere")
        }
        if (!nonces.consume(nonce)) return reject("bad_nonce")
        try {
            binder!!.linkToDeath({
                if (shell?.asBinder() === binder) {
                    shell = null
                    lossListener?.invoke()
                }
            }, 0)
        } catch (_: Throwable) {
            return reject("binder_dead")
        }
        replaceLocked(candidate)
        Thread { runCatching { AgentAccess.restoreIfNeeded(app) } }.start()
        runCatching {
            candidate.setAudioMuteEnabled(prefs.getBoolean(MobileUseForegroundService.KEY_AUDIO_MUTE, true))
        }
        return Bundle().apply {
            putBoolean(KEY_ACCEPTED, true)
            putBinder(KEY_APP_TOKEN, appToken)
            putBoolean(KEY_KEEP_ALIVE, prefs.getBoolean(MobileUseForegroundService.KEY_KEEP_ALIVE, true))
        }
    }

    /** 新 helper 接手前先作废旧显示和快照；同 Binder 重连也释放其全部旧屏。 */
    private fun replaceLocked(candidate: IFlyShell) {
        val previous = shell
        shell = null
        lossListener?.invoke()
        if (previous != null) {
            if (previous.asBinder() === candidate.asBinder()) {
                runCatching { previous.releaseAll() }
            } else {
                runCatching { previous.shutdown() }
            }
        }
        shell = candidate
    }

    @Synchronized
    fun invalidateLaunchNonce() {
        nonces.invalidate()
    }

    @Synchronized
    fun shutdown() {
        nonces.invalidate()
        val current = shell
        shell = null
        if (current != null) {
            runCatching { current.shutdown() }
        }
        lossListener?.invoke()
    }

    private fun reject(reason: String): Bundle = Bundle().apply {
        putBoolean(KEY_ACCEPTED, false)
        putString(KEY_REASON, reason)
    }

    companion object {
        const val AUTHORITY = "com.tianshangfei.mobileuse.helper"
        const val METHOD_LAUNCH_INFO = "launch_info"
        const val METHOD_ATTACH = "attach"
        const val METHOD_SHUTDOWN = "shutdown"
        const val METHOD_HEARTBEAT = "heartbeat"
        const val KEY_PACKAGE = "package"
        const val KEY_APP_UID = "uid"
        const val KEY_APK = "apk"
        const val KEY_HELPER = "helper"
        const val KEY_CERT = "cert"
        const val KEY_NONCE = "nonce"
        const val KEY_BINDER = "binder"
        const val KEY_REPORTED_UID = "reportedUid"
        const val KEY_REPORTED_PID = "reportedPid"
        const val KEY_ACCEPTED = "accepted"
        const val KEY_APP_TOKEN = "appToken"
        const val KEY_KEEP_ALIVE = "keepAlive"
        const val KEY_REASON = "reason"

        @Volatile
        private var instance: BackgroundHelperHub? = null

        fun get(context: Context): BackgroundHelperHub = instance ?: synchronized(this) {
            instance ?: BackgroundHelperHub(context).also { instance = it }
        }

        fun certificatePin(certificate: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(certificate).joinToString("") { "%02x".format(it) }
    }
}

/** 只向系统 shell 开放；exported 不意味着普通 App 能取得 Binder。 */
class BackgroundHandoffProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (Binder.getCallingUid() != HandoffPolicy.SHELL_UID) return null
        val context = context ?: return null
        val hub = BackgroundHelperHub.get(context)
        return when (method) {
            BackgroundHelperHub.METHOD_LAUNCH_INFO -> {
                val prefs = context.getSharedPreferences(
                    MobileUseForegroundService.PREFS_NAME,
                    Context.MODE_PRIVATE,
                )
                val allowed = !prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false) &&
                    prefs.getBoolean(MobileUseForegroundService.KEY_BACKGROUND_ENABLED, true)
                if (allowed) runCatching { hub.launchInfo() }.getOrNull() else null
            }
            BackgroundHelperHub.METHOD_ATTACH -> hub.offer(extras, Binder.getCallingUid(), Binder.getCallingPid())
            BackgroundHelperHub.METHOD_SHUTDOWN -> {
                hub.shutdown()
                Bundle().apply { putBoolean(BackgroundHelperHub.KEY_ACCEPTED, true) }
            }
            BackgroundHelperHub.METHOD_HEARTBEAT -> {
                val svc = MobileUseForegroundService.instance
                if (svc != null) {
                    svc.onHeartbeatAlarm()
                } else {
                    val prefs = context.getSharedPreferences(
                        MobileUseForegroundService.PREFS_NAME,
                        Context.MODE_PRIVATE,
                    )
                    if (!prefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false) &&
                        prefs.getBoolean(MobileUseForegroundService.KEY_RELAY_ENABLED, true)
                    ) {
                        MobileUseForegroundService.startService(context, MobileUseForegroundService.ACTION_REVIVE)
                    }
                }
                Bundle().apply { putBoolean(BackgroundHelperHub.KEY_ACCEPTED, true) }
            }
            else -> null
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
