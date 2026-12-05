package com.tianshangfei.mobileuse

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import com.tianshangfei.mobileuse.background.BackgroundDisplayController
import com.tianshangfei.mobileuse.background.BackgroundHelperHub
import com.tianshangfei.mobileuse.background.CaptureResult
import com.tianshangfei.mobileuse.background.FlyShellService
import com.tianshangfei.mobileuse.core.ActionType
import com.tianshangfei.mobileuse.core.ActionValidator
import com.tianshangfei.mobileuse.core.BackgroundPolicy
import com.tianshangfei.mobileuse.core.DisplayMode
import com.tianshangfei.mobileuse.core.DisplayOrientationPolicy
import com.tianshangfei.mobileuse.core.ErrorCode
import com.tianshangfei.mobileuse.core.ExecuteResult
import com.tianshangfei.mobileuse.core.ExecutionTarget
import com.tianshangfei.mobileuse.core.InputResult
import com.tianshangfei.mobileuse.core.IdempotencyStore
import com.tianshangfei.mobileuse.core.IdleDisplayPolicy
import com.tianshangfei.mobileuse.core.MutatingActionHandler
import com.tianshangfei.mobileuse.core.PackageAllowlist
import com.tianshangfei.mobileuse.core.SnapshotStore
import com.tianshangfei.mobileuse.wireless.WirelessAdbManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * 纯后台虚拟屏执行内核（v0.9.0）：
 * - 不声明、不依赖 AccessibilityService，不申请短信权限。
 * - 由独立 ForegroundService (START_STICKY) 承载 Relay 长连、空闲自动毁屏、悬浮预览小窗与一键暂停让开。
 * - 所有页面观察、点击、滑动、输入、静音、横竖屏同步均经 uid 2000 helper 定向执行于后台虚拟屏。
 */
class MobileUseForegroundService : Service() {
    companion object {
        @Volatile
        var instance: MobileUseForegroundService? = null
            private set

        const val PREFS_NAME = "tianshangfei"
        const val KEY_RELAY_URL = "relay_url"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_DEVICE_KEY = "device_key"
        const val KEY_ALLOWLIST = "allowlist"
        const val KEY_RELAY_ENABLED = "relay_enabled"
        const val KEY_BACKGROUND_ENABLED = "background_enabled"
        const val KEY_PAUSED = "step_aside_paused"
        const val KEY_FLOATING_PREVIEW = "floating_preview_enabled"
        const val KEY_AUDIO_MUTE = "background_audio_mute"
        const val KEY_KEEP_ALIVE = "keep_alive_enabled"
        private const val KEY_BUILTIN_RELAY_URL = "builtin_relay_url"
        val DEFAULT_RELAY_URL: String = BuildConfig.DEFAULT_RELAY_URL
        val DEVICE_SECRET: String = BuildConfig.DEVICE_SECRET
        val OPERATOR_PUBKEY: String = BuildConfig.OPERATOR_PUBKEY

        const val ACTION_START = "com.tianshangfei.mobileuse.ACTION_START"
        const val ACTION_REVIVE = "com.tianshangfei.mobileuse.ACTION_REVIVE"
        const val ACTION_STEP_ASIDE = "com.tianshangfei.mobileuse.ACTION_STEP_ASIDE"
        const val ACTION_RESUME = "com.tianshangfei.mobileuse.ACTION_RESUME"
        const val ACTION_RELEASE_DISPLAY = "com.tianshangfei.mobileuse.ACTION_RELEASE_DISPLAY"
        const val ACTION_HEARTBEAT = "com.tianshangfei.mobileuse.ACTION_HEARTBEAT"

        private const val CHANNEL_ID = "tianshangfei_runtime"
        private const val NOTIFICATION_ID = 9001
        private const val IDLE_CHECK_INTERVAL_MS = 15_000L
        private const val HEARTBEAT_ALARM_MS = 45_000L
        private val BACKGROUND = ExecutionTarget(DisplayMode.BACKGROUND)

        @Synchronized
        fun getOrCreateDeviceId(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            var id = prefs.getString(KEY_DEVICE_ID, "") ?: ""
            if (id.isBlank()) {
                id = "dev-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16)
                prefs.edit().putString(KEY_DEVICE_ID, id).apply()
            }
            return id
        }

        fun startService(context: Context, action: String = ACTION_START) {
            val intent = Intent(context, MobileUseForegroundService::class.java).setAction(action)
            runCatching {
                context.startForegroundService(intent)
            }
        }
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var helperHub: BackgroundHelperHub
    private lateinit var backgroundDisplay: BackgroundDisplayController
    private lateinit var previewController: FloatingPreviewController
    private lateinit var backgroundExecutor: ActionExecutor
    private lateinit var backgroundMutating: MutatingActionHandler
    private lateinit var relay: RelayClient

    private val snapshots = SnapshotStore()
    private val envelopeVerifier = com.tianshangfei.mobileuse.core.ActionEnvelopeVerifier()
    private var networkCallbackRegistered = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.post {
                if (::relay.isInitialized && !isPaused() && relayEnabled()) {
                    relay.onNetworkAvailable()
                }
            }
        }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val idleWatchRunnable = object : Runnable {
        override fun run() {
            checkIdleDisplayTeardown()
            mainHandler.postDelayed(this, IDLE_CHECK_INTERVAL_MS)
        }
    }

    @Volatile
    private var allowlist: PackageAllowlist = PackageAllowlist()

    @Volatile
    private var idempotency = IdempotencyStore()

    @Volatile
    private var lastDisplayActivityMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        ensureNotificationChannel()

        helperHub = BackgroundHelperHub.get(this)
        backgroundDisplay = BackgroundDisplayController(this, helperHub)
        previewController = FloatingPreviewController(
            context = this,
            onHandoffToMain = {
                Thread { runCatching { handoffCurrentToMainFromUi() } }.start()
            },
            onReturnToBackground = {
                Thread { runCatching { returnFromTakeoverToBackgroundFromUi() } }.start()
            },
            onStopBackground = {
                Thread { runCatching { releaseVirtualDisplay("已手动停止后台屏") } }.start()
            },
        )
        backgroundDisplay.previewSink = previewController
        helperHub.lossListener = {
            backgroundDisplay.onHelperLost()
            previewController.hide()
            snapshots.clear(BACKGROUND)
            updateNotification()
            WirelessAdbManager.get(this).onHelperLost()
        }
        backgroundExecutor = ActionExecutor(
            hub = helperHub,
            displayIdProvider = { backgroundDisplay.displayId ?: -1 },
        )
        backgroundMutating = MutatingActionHandler(
            executor = backgroundExecutor,
            allowlistProvider = { allowlist },
            currentPackageProvider = { currentBackgroundPackage() },
            currentSnapshotIdProvider = {
                snapshots.currentId(BACKGROUND, backgroundDisplay.displayId ?: -1)
            },
        )
        allowlist = PackageAllowlist.parse(prefs.getString(KEY_ALLOWLIST, ""))
        relay = RelayClient(this)
        instance = this
        startAsForeground()

        if (!isPaused() && relayEnabled()) {
            relay.connect()
            WirelessAdbManager.get(this).onSettingsChanged()
            scheduleHeartbeatAlarm()
        }
        registerNetworkWatch()
        if (keepAliveEnabled()) {
            KeepAliveJobService.schedule(this)
        }
        mainHandler.postDelayed(idleWatchRunnable, IDLE_CHECK_INTERVAL_MS)
        updateNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STEP_ASIDE -> {
                stepAside()
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                resumeFromStepAside()
            }
            ACTION_RELEASE_DISPLAY -> {
                releaseVirtualDisplay("用户已停止后台屏")
            }
            ACTION_REVIVE -> {
                if (isPaused() || !keepAliveEnabled() || !relayEnabled()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                relay.connect()
                WirelessAdbManager.get(this).onSettingsChanged()
            }
            else -> {
                if (!isPaused() && relayEnabled()) {
                    relay.connect()
                    WirelessAdbManager.get(this).onSettingsChanged()
                }
            }
        }
        updateNotification()
        return if (isPaused() || !relayEnabled()) START_NOT_STICKY else START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        mainHandler.removeCallbacks(idleWatchRunnable)
        cancelHeartbeatAlarm()
        unregisterNetworkWatch()
        WirelessAdbManager.get(this).cancelConnect()
        if (::previewController.isInitialized) previewController.hide()
        if (::backgroundDisplay.isInitialized) backgroundDisplay.release()
        snapshots.clear(BACKGROUND)
        if (::relay.isInitialized) relay.disconnect()
        if (isPaused() || !keepAliveEnabled()) {
            if (::helperHub.isInitialized) helperHub.shutdown()
        }
        instance = null
        super.onDestroy()
    }

    fun onConnected() {
        relay.send(
            JSONObject()
                .put("type", "hello")
                .put("target_id", deviceId())
                .put("device_name", Build.MODEL)
                .put("platform", "android")
                .put(
                    "capabilities",
                    JSONObject()
                        .put("backgroundDisplay", true)
                        .put("backgroundOnly", true)
                        .put("headlessUiAutomation", true)
                        .put("displayTargetProtocol", 2),
                ),
        )
        updateNotification()
    }

    fun onConnectionStateChanged() {
        updateNotification()
    }

    fun onRegistered(deviceKey: String) {
        if (deviceKey.isNotBlank() && deviceKey != prefs.getString(KEY_DEVICE_KEY, "")) {
            prefs.edit().putString(KEY_DEVICE_KEY, deviceKey).apply()
        }
    }

    fun onAction(requestId: String, action: JSONObject?) {
        if (action == null) return
        val result = handleAction(action)
        result.put("type", "result").put("request_id", requestId)
        relay.send(result)
    }

    fun handleAction(rawAction: JSONObject): JSONObject {
        val action = envelopeVerifier.verifyAndUnwrap(deviceId(), rawAction, OPERATOR_PUBKEY)
            ?: return errorResult(rawAction, "unauthorized_operator", "missing or invalid E2E operator signature")
        val actionId = action.optString("actionId", "")
        idempotency.get(actionId)?.let { return it }
        ActionValidator.validate(action)?.let { code ->
            return errorResult(action, code, "invalid action: $code")
        }
        val target = ExecutionTarget.from(action)
        val type = action.optString("type")
        val result = when (type) {
            ActionType.DEVICE_STATUS -> handleStatus()
            ActionType.DEVICE_APPS -> handleApps()
            ActionType.DISPLAY_RELEASE -> handleDisplayRelease()
            ActionType.APP_TAKE_FROM_MAIN -> handleTakeFromMain(action)
            ActionType.APP_HANDOFF_TO_MAIN -> handleHandoffToMain(action)
            else -> {
                if (target.mode == DisplayMode.FOREGROUND) {
                    errorResult(
                        action,
                        ErrorCode.BACKGROUND_ONLY,
                        "foreground mode is disabled in v0.9.0; all UI actions run on the background virtual display",
                    )
                } else {
                    when (type) {
                        ActionType.APP_LAUNCH -> handleBackgroundLaunch(action, action.optString("packageName", ""))
                        ActionType.UI_OBSERVE -> handleBackgroundObserve(action)
                        ActionType.UI_BATCH -> handleBackgroundBatch(action)
                        else -> handleBackgroundMutating(action, type)
                    }
                }
            }
        }
        idempotency.put(actionId, result)
        return result
    }

    private fun handleStatus(): JSONObject {
        val bgPkg = currentBackgroundPackage()
        val backgroundState = when {
            isPaused() -> "paused"
            !backgroundEnabled() -> "disabled"
            isKeyguardLocked() -> "locked"
            !helperHub.ready -> "helper_unavailable"
            backgroundDisplay.displayId != null -> "background"
            else -> "ready"
        }
        val background = JSONObject()
            .put("enabled", backgroundEnabled())
            .put("paused", isPaused())
            .put("helperReady", helperHub.ready)
            .put("displayId", backgroundDisplay.displayId ?: JSONObject.NULL)
            .put("state", backgroundState)
            .put("package", bgPkg ?: JSONObject.NULL)
            .put("width", backgroundDisplay.width)
            .put("height", backgroundDisplay.height)
            .put("audioMuteEnabled", audioMuteEnabled())
            .put("floatingPreviewEnabled", floatingPreviewEnabled())
            .put("keepAliveEnabled", keepAliveEnabled())
            .put("idleTeardownMs", IdleDisplayPolicy.DEFAULT_IDLE_TIMEOUT_MS)
        return okResult().put(
            "result",
            JSONObject()
                .put("headlessMode", true)
                .put("accessibilityRequired", false)
                .put("paused", isPaused())
                .put("connected", relay.connected)
                .put("relayEnabled", relayEnabled())
                .put("backgroundSnapshotId", snapshots.currentId(BACKGROUND, backgroundDisplay.displayId ?: -1) ?: JSONObject.NULL)
                .put("background", background)
                .put("helperReady", helperHub.ready)
                .put("backgroundDisplayId", backgroundDisplay.displayId ?: JSONObject.NULL)
                .put("allowAll", allowlist.allowsAll())
                .put("allowlist", allowlist.allowedPackages().joinToString(",")),
        )
    }

    private fun handleDisplayRelease(): JSONObject {
        val hadDisplay = backgroundDisplay.displayId != null
        releaseVirtualDisplay("动作已释放后台屏")
        return okResult().put("result", JSONObject().put("changed", hadDisplay).put("released", true))
    }

    @Suppress("DEPRECATION")
    private fun handleApps(): JSONObject {
        val apps = packageManager.getInstalledApplications(0)
        val rows = JSONArray()
        var userAppCount = 0
        var launchableCount = 0
        for (info in apps.sortedBy { packageManager.getApplicationLabel(it).toString().lowercase() }) {
            val isSystem = (info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
            val launchable = packageManager.getLaunchIntentForPackage(info.packageName) != null
            if (!isSystem) userAppCount += 1
            if (launchable) launchableCount += 1
            rows.put(
                JSONObject()
                    .put("label", packageManager.getApplicationLabel(info).toString())
                    .put("packageName", info.packageName)
                    .put("system", isSystem)
                    .put("launchable", launchable),
            )
        }
        return okResult().put(
            "result",
            JSONObject()
                .put("installedCount", apps.size)
                .put("userAppCount", userAppCount)
                .put("launchableCount", launchableCount)
                .put("apps", rows),
        )
    }

    private fun handleBackgroundLaunch(action: JSONObject, packageName: String): JSONObject {
        if (!allowlist.isAllowed(packageName)) {
            return errorResult(action, ErrorCode.NOT_ALLOWED, "package not allowlisted: $packageName")
        }
        backgroundRejection(action, ActionType.APP_LAUNCH, requireDisplay = false)?.let { return it }
        val displayId = try {
            backgroundDisplay.ensureDisplay()
        } catch (_: Throwable) {
            return errorResult(action, ErrorCode.BACKGROUND_UNAVAILABLE, "trusted virtual display creation failed")
        }
        touchDisplayActivity()
        backgroundRejection(action, ActionType.APP_LAUNCH, requireDisplay = true, targetPackage = packageName)
            ?.let { return it }
        val shell = helperHub.shellOrNull()
            ?: return errorResult(action, ErrorCode.HELPER_UNAVAILABLE, "ADB shell helper disconnected")
        val code = try {
            shell.launchApp(displayId, packageName)
        } catch (_: Throwable) {
            FlyShellService.START_ERROR
        }
        return when (code) {
            FlyShellService.START_OK -> {
                snapshots.clear(BACKGROUND)
                touchDisplayActivity()
                showPreviewIfEnabled("后台运行：$packageName")
                updateNotification()
                okResult().put(
                    "result",
                    JSONObject()
                        .put("changed", true)
                        .put("packageName", packageName)
                        .put("display", DisplayMode.BACKGROUND.wireValue)
                        .put("displayId", displayId),
                )
            }
            FlyShellService.START_IN_USE_ON_MAIN -> errorResult(
                action, ErrorCode.APP_IN_USE_ON_MAIN, "target app is visible on the main display",
            )
            FlyShellService.START_NOT_FOUND -> errorResult(action, ErrorCode.EXEC_FAILED, "package is not launchable: $packageName")
            FlyShellService.START_MAIN_UNKNOWN -> errorResult(action, ErrorCode.BACKGROUND_UNAVAILABLE, "cannot verify main-display app occupancy")
            FlyShellService.START_DISPLAY_INVALID -> errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "helper rejected target display")
            FlyShellService.START_ROUTE_UNVERIFIED -> errorResult(
                action,
                ErrorCode.DISPLAY_UNAVAILABLE,
                "target task was not verified on the requested background display",
            )
            else -> errorResult(action, ErrorCode.EXEC_FAILED, "helper failed to launch app on background display")
        }
    }

    private fun handleTakeFromMain(action: JSONObject): JSONObject {
        backgroundRejection(action, ActionType.APP_TAKE_FROM_MAIN, requireDisplay = false)?.let { return it }
        val displayId = try {
            backgroundDisplay.ensureDisplay()
        } catch (_: Throwable) {
            return errorResult(action, ErrorCode.BACKGROUND_UNAVAILABLE, "trusted virtual display creation failed")
        }
        val shell = helperHub.shellOrNull()
            ?: return errorResult(action, ErrorCode.HELPER_UNAVAILABLE, "ADB shell helper disconnected")
        val pkgOut = arrayOf("")
        val code = runCatching { shell.takeFromMainScreen(displayId, pkgOut) }.getOrDefault(FlyShellService.START_ERROR)
        return when (code) {
            FlyShellService.START_OK -> {
                val pkg = pkgOut.firstOrNull().orEmpty()
                snapshots.clear(BACKGROUND)
                touchDisplayActivity()
                showPreviewIfEnabled("已接手：$pkg")
                updateNotification()
                okResult().put(
                    "result",
                    JSONObject()
                        .put("changed", true)
                        .put("packageName", pkg)
                        .put("display", DisplayMode.BACKGROUND.wireValue)
                        .put("displayId", displayId),
                )
            }
            FlyShellService.START_NOT_FOUND -> errorResult(action, ErrorCode.EXEC_FAILED, "no user app visible on main display")
            FlyShellService.START_ROUTE_UNVERIFIED -> errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "task move to background display not verified")
            else -> errorResult(action, ErrorCode.EXEC_FAILED, "failed to move main-display app to background display")
        }
    }

    private fun handleHandoffToMain(action: JSONObject): JSONObject {
        backgroundRejection(action, ActionType.APP_HANDOFF_TO_MAIN, requireDisplay = true)?.let { return it }
        val displayId = backgroundDisplay.displayId ?: -1
        val shell = helperHub.shellOrNull()
            ?: return errorResult(action, ErrorCode.HELPER_UNAVAILABLE, "ADB shell helper disconnected")
        val packageName = action.optString("packageName", "").ifBlank { currentBackgroundPackage() ?: "" }
        val code = runCatching { shell.handoffToMainScreen(displayId, packageName) }.getOrDefault(FlyShellService.START_ERROR)
        return if (code == FlyShellService.START_OK) {
            snapshots.clear(BACKGROUND)
            touchDisplayActivity()
            updateNotification()
            okResult().put("result", JSONObject().put("changed", true).put("packageName", packageName))
        } else {
            errorResult(action, ErrorCode.EXEC_FAILED, "failed to move background app to main display")
        }
    }

    private fun handleBackgroundObserve(action: JSONObject): JSONObject {
        backgroundRejection(action, ActionType.UI_OBSERVE, requireDisplay = true)?.let { return it }
        val displayId = backgroundDisplay.displayId ?: -1
        val shell = helperHub.shellOrNull()
            ?: return errorResult(action, ErrorCode.HELPER_UNAVAILABLE, "ADB shell helper disconnected")
        val currentPkg = currentBackgroundPackage() ?: ""
        if (currentPkg.isNotBlank()) {
            backgroundRejection(action, ActionType.UI_OBSERVE, requireDisplay = true, targetPackage = currentPkg)
                ?.let { return it }
            if (!allowlist.isAllowed(currentPkg)) {
                return errorResult(action, ErrorCode.NOT_ALLOWED, "package not allowlisted: $currentPkg")
            }
        }

        touchDisplayActivity()
        val rawTree = runCatching { shell.observeDisplay(displayId) }.getOrNull()
        val treeObj = rawTree?.let { runCatching { JSONObject(it) }.getOrNull() }
        val observedPkg = treeObj?.optString("package", "")?.ifBlank { currentPkg } ?: currentPkg
        if (observedPkg.isBlank() && treeObj == null) {
            return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "background window unavailable; retry or relaunch")
        }
        if (observedPkg.isNotBlank()) {
            backgroundRejection(action, ActionType.UI_OBSERVE, requireDisplay = true, targetPackage = observedPkg)
                ?.let { return it }
            if (!allowlist.isAllowed(observedPkg)) {
                return errorResult(action, ErrorCode.NOT_ALLOWED, "package not allowlisted: $observedPkg")
            }
        }
        if (backgroundDisplay.displayId != displayId) {
            return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "background display changed during observation; retry")
        }

        val rotation = runCatching { shell.getDisplayRotation(displayId) }.getOrDefault(DisplayOrientationPolicy.ROTATION_0)
        val snapshotId = "snap-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16)
        val result = JSONObject()
            .put("snapshotId", snapshotId)
            .put("package", observedPkg)
            .put("display", DisplayMode.BACKGROUND.wireValue)
            .put("displayId", displayId)
            .put("displayWidth", backgroundDisplay.width)
            .put("displayHeight", backgroundDisplay.height)
            .put("rotation", rotation)
            .put("nodes", treeObj?.optJSONArray("nodes") ?: JSONArray())
            .put("nodeCount", treeObj?.optInt("nodeCount", 0) ?: 0)
            .put("truncated", treeObj?.optBoolean("truncated", false) ?: false)
            .put("treeAvailable", treeObj != null)

        val includeScreenshot = action.optBoolean("includeScreenshot", true)
        if (includeScreenshot) {
            when (val shot = backgroundDisplay.capture(rotation)) {
                is CaptureResult.Success -> {
                    try {
                        result.put("screenshot", encodeScreenshot(shot.bitmap))
                    } finally {
                        shot.bitmap.recycle()
                    }
                }
                CaptureResult.FlagSecure -> putScreenshotFailure(result, "flag_secure")
                CaptureResult.Unsupported -> putScreenshotFailure(result, "unsupported")
                CaptureResult.Failed -> putScreenshotFailure(result, "capture_failed")
            }
        }

        snapshots.put(BACKGROUND, snapshotId, displayId)
        if (observedPkg.isNotBlank()) showPreviewIfEnabled("后台运行：$observedPkg")
        return okResult().put("result", result)
    }

    /**
     * 本地连续执行 1..8 步后台动作链，每步智能轮询等待界面就绪（替代盲目 sleep），
     * 并在结束后直接附带一次无截图 observe，把多轮大模型往返压成单次请求。
     */
    private fun handleBackgroundBatch(action: JSONObject): JSONObject {
        val steps = action.optJSONArray("steps")
            ?: return errorResult(action, ErrorCode.INVALID_ACTION, "ui.batch requires steps array")
        val startedAt = System.currentTimeMillis()
        var completed = 0
        var failedStepIndex = -1
        var failedReason: String? = null

        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i) ?: continue
            val stepType = step.optString("type", "")
            val optional = step.optBoolean("optional", false)
            val waitChangeMs = step.optLong("waitForChangeMs", if (stepType == ActionType.APP_LAUNCH) 2200L else 1000L)
                .coerceIn(0L, 5000L)

            val beforeSig = if (waitChangeMs > 0L) backgroundTreeSignature() else null
            val stepOk = when (stepType) {
                ActionType.APP_LAUNCH -> {
                    val pkg = step.optString("packageName", "")
                    val launchRes = handleBackgroundLaunch(action, pkg)
                    launchRes.optString("status") == "ok"
                }
                ActionType.UI_TAP -> {
                    if (step.has("x") && step.has("y")) {
                        val x = step.optDouble("x", -1.0).toFloat()
                        val y = step.optDouble("y", -1.0).toFloat()
                        backgroundExecutor.tap(x, y) is ExecuteResult.Completed
                    } else {
                        val waitNodeMs = step.optLong("waitForNodeMs", 1800L).coerceIn(0L, 5000L)
                        val pt = findNodeCenterWithWait(
                            matchText = step.optString("matchText", ""),
                            matchDesc = step.optString("matchDesc", ""),
                            matchViewId = step.optString("matchViewId", ""),
                            timeoutMs = waitNodeMs,
                        )
                        if (pt != null) {
                            backgroundExecutor.tap(pt.first, pt.second) is ExecuteResult.Completed
                        } else {
                            false
                        }
                    }
                }
                ActionType.UI_INPUT -> {
                    val text = step.optString("text", "")
                    backgroundExecutor.inputText(text) != InputResult.Rejected
                }
                ActionType.UI_SWIPE -> {
                    backgroundExecutor.swipe(
                        step.optDouble("startX", 0.0).toFloat(),
                        step.optDouble("startY", 0.0).toFloat(),
                        step.optDouble("endX", 0.0).toFloat(),
                        step.optDouble("endY", 0.0).toFloat(),
                        step.optLong("durationMs", 300L),
                    ) is ExecuteResult.Completed
                }
                ActionType.UI_BACK -> backgroundExecutor.back() is ExecuteResult.Completed
                else -> false
            }

            if (!stepOk) {
                if (optional) continue
                failedStepIndex = i
                failedReason = "batch step $i ($stepType) failed"
                break
            }
            completed++
            touchDisplayActivity()
            if (waitChangeMs > 0L) {
                waitForBackgroundUiChange(beforeSig, waitChangeMs)
            }
        }

        val observeAfter = action.optBoolean("observeAfter", true)
        val observeObj = if (observeAfter && backgroundDisplay.displayId != null) {
            val obsAction = JSONObject()
                .put("type", ActionType.UI_OBSERVE)
                .put("actionId", "${action.optString("actionId")}-obs")
                .put("sessionId", action.optString("sessionId"))
                .put("timeout", 10)
                .put("includeScreenshot", false)
            handleBackgroundObserve(obsAction)
        } else {
            null
        }

        val baseResult = observeObj?.optJSONObject("result") ?: JSONObject()
        baseResult.put("completedSteps", completed)
        baseResult.put("totalSteps", steps.length())
        baseResult.put("elapsedMs", System.currentTimeMillis() - startedAt)
        if (failedStepIndex >= 0) {
            baseResult.put("failedStepIndex", failedStepIndex)
            baseResult.put("failedReason", failedReason)
        }
        return okResult().put("result", baseResult)
    }

    private fun backgroundTreeSignature(): String? {
        val displayId = backgroundDisplay.displayId ?: return null
        val shell = helperHub.shellOrNull() ?: return null
        val raw = runCatching { shell.observeDisplay(displayId) }.getOrNull() ?: return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val pkg = obj.optString("package", "")
        val count = obj.optInt("nodeCount", 0)
        return "$pkg#$count#${raw.length}"
    }

    private fun waitForBackgroundUiChange(beforeSig: String?, maxWaitMs: Long) {
        val deadline = System.currentTimeMillis() + maxWaitMs
        // 最少给系统 140ms 处理输入事件
        runCatching { Thread.sleep(140L) }
        while (System.currentTimeMillis() < deadline) {
            val cur = backgroundTreeSignature()
            if (cur != null && cur != beforeSig && !cur.endsWith("#0#0")) {
                // 检测到界面变化后再短暂等 120ms 让渲染稳定
                runCatching { Thread.sleep(120L) }
                return
            }
            runCatching { Thread.sleep(120L) }
        }
    }

    private fun findNodeCenterWithWait(
        matchText: String,
        matchDesc: String,
        matchViewId: String,
        timeoutMs: Long,
    ): Pair<Float, Float>? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val pt = findNodeCenterOnce(matchText, matchDesc, matchViewId)
            if (pt != null) return pt
            if (System.currentTimeMillis() >= deadline) return null
            runCatching { Thread.sleep(120L) }
        }
    }

    private fun findNodeCenterOnce(
        matchText: String,
        matchDesc: String,
        matchViewId: String,
    ): Pair<Float, Float>? {
        val displayId = backgroundDisplay.displayId ?: return null
        val shell = helperHub.shellOrNull() ?: return null
        val raw = runCatching { shell.observeDisplay(displayId) }.getOrNull() ?: return null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val nodes = root.optJSONArray("nodes") ?: return null
        return findNodeInArray(nodes, matchText, matchDesc, matchViewId)
    }

    private fun findNodeInArray(
        nodes: JSONArray,
        matchText: String,
        matchDesc: String,
        matchViewId: String,
    ): Pair<Float, Float>? {
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            val text = node.optString("text", "")
            val desc = node.optString("contentDescription", "")
            val viewId = node.optString("viewId", "")
            val textOk = matchText.isEmpty() || text.contains(matchText, ignoreCase = true)
            val descOk = matchDesc.isEmpty() || desc.contains(matchDesc, ignoreCase = true)
            val idOk = matchViewId.isEmpty() || viewId.contains(matchViewId, ignoreCase = true)
            val hasFilter = matchText.isNotEmpty() || matchDesc.isNotEmpty() || matchViewId.isNotEmpty()
            if (hasFilter && textOk && descOk && idOk) {
                val b = node.optJSONObject("bounds")
                if (b != null) {
                    val x1 = b.optInt("x1", 0)
                    val y1 = b.optInt("y1", 0)
                    val x2 = b.optInt("x2", 0)
                    val y2 = b.optInt("y2", 0)
                    if (x2 > x1 && y2 > y1) {
                        return ((x1 + x2) / 2f) to ((y1 + y2) / 2f)
                    }
                }
            }
            val children = node.optJSONArray("children")
            if (children != null) {
                findNodeInArray(children, matchText, matchDesc, matchViewId)?.let { return it }
            }
        }
        return null
    }

    private fun handleBackgroundMutating(action: JSONObject, type: String): JSONObject {
        val pkg = currentBackgroundPackage() ?: ""
        backgroundRejection(action, type, requireDisplay = true, targetPackage = pkg)?.let { return it }
        touchDisplayActivity()
        return backgroundMutating.handle(action, type)
    }

    private fun backgroundRejection(
        action: JSONObject,
        type: String,
        requireDisplay: Boolean,
        targetPackage: String? = null,
    ): JSONObject? {
        val mainVisibility = if (targetPackage.isNullOrBlank()) {
            BackgroundPolicy.MAIN_UNKNOWN
        } else {
            try {
                helperHub.shellOrNull()?.visibleOnMainScreen(targetPackage) ?: BackgroundPolicy.MAIN_UNKNOWN
            } catch (_: Throwable) {
                BackgroundPolicy.MAIN_UNKNOWN
            }
        }
        val rejection = BackgroundPolicy.check(
            actionType = type,
            enabled = backgroundEnabled(),
            helperReady = helperHub.ready,
            displayId = backgroundDisplay.displayId,
            sdkInt = Build.VERSION.SDK_INT,
            keyguardLocked = isKeyguardLocked(),
            paused = isPaused(),
            targetPackage = targetPackage,
            mainVisibility = mainVisibility,
            requireDisplay = requireDisplay,
        ) ?: return null
        return errorResult(action, rejection.code, rejection.message)
    }

    private fun checkIdleDisplayTeardown() {
        val hasDisplay = backgroundDisplay.displayId != null
        if (IdleDisplayPolicy.shouldTeardown(hasDisplay, lastDisplayActivityMs, SystemClock.uptimeMillis())) {
            releaseVirtualDisplay("空闲超时已自动销毁后台屏")
        }
    }

    private fun touchDisplayActivity() {
        lastDisplayActivityMs = SystemClock.uptimeMillis()
    }

    private fun currentBackgroundPackage(): String? {
        val id = backgroundDisplay.displayId ?: return null
        return runCatching { helperHub.shellOrNull()?.currentPackageOnDisplay(id) }.getOrNull()
    }

    private fun showPreviewIfEnabled(label: String) {
        if (floatingPreviewEnabled() && backgroundDisplay.displayId != null) {
            previewController.show(label)
        }
    }

    private fun handoffCurrentToMainFromUi() {
        val id = backgroundDisplay.displayId ?: return
        val pkg = currentBackgroundPackage()
        runCatching { helperHub.shellOrNull()?.handoffToMainScreen(id, pkg) }
        // 销毁旧虚拟屏但保留「交还后台 | ×」浮标，让用户完成操作后随时把 App 交回后台或退出接管。
        if (::backgroundDisplay.isInitialized) backgroundDisplay.release()
        snapshots.clear(BACKGROUND)
        updateNotification("已移交主屏接管")
        if (::previewController.isInitialized) {
            previewController.showTakeoverPill(pkg ?: "后台应用")
        }
    }

    private fun returnFromTakeoverToBackgroundFromUi() {
        val shell = helperHub.shellOrNull()
        if (shell == null) {
            if (::previewController.isInitialized) previewController.hide()
            return
        }
        val displayId = runCatching { backgroundDisplay.ensureDisplay() }.getOrNull()
        if (displayId == null) {
            if (::previewController.isInitialized) previewController.hide()
            return
        }
        val pkgOut = arrayOfNulls<String>(1)
        val code = runCatching { shell.takeFromMainScreen(displayId, pkgOut) }.getOrDefault(FlyShellService.START_ERROR)
        if (code == FlyShellService.START_OK) {
            val pkg = pkgOut.firstOrNull().orEmpty()
            snapshots.clear(BACKGROUND)
            touchDisplayActivity()
            showPreviewIfEnabled(pkg.ifBlank { "后台虚拟屏" })
            updateNotification()
        } else {
            // 主屏当前没有可移回的用户 App（例如已在桌面），直接释放虚拟屏并退出接管浮标。
            releaseVirtualDisplay("已退出接管")
        }
    }

    fun releaseVirtualDisplay(reason: String = "") {
        if (::backgroundDisplay.isInitialized) backgroundDisplay.release()
        if (::previewController.isInitialized) previewController.hide()
        snapshots.clear(BACKGROUND)
        updateNotification(reason.ifBlank { null })
    }

    /** 一键暂停让开：彻底销毁虚拟屏、还原静音、关闭 helper 与 Relay，方便使用支付宝/银行等敏感 App。 */
    fun stepAside() {
        prefs.edit().putBoolean(KEY_PAUSED, true).commit()
        WirelessAdbManager.get(this).cancelConnect()
        if (::previewController.isInitialized) previewController.hide()
        if (::backgroundDisplay.isInitialized) backgroundDisplay.release()
        snapshots.clear(BACKGROUND)
        if (::helperHub.isInitialized) helperHub.shutdown()
        if (::relay.isInitialized) relay.disconnect()
        KeepAliveJobService.cancel(this)
        postPausedNotification()
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    fun resumeFromStepAside() {
        prefs.edit().putBoolean(KEY_PAUSED, false).commit()
        startAsForeground()
        if (relayEnabled()) {
            relay.connect()
            WirelessAdbManager.get(this).onSettingsChanged()
        }
        if (keepAliveEnabled()) KeepAliveJobService.schedule(this)
        updateNotification()
    }

    private fun isKeyguardLocked(): Boolean = try {
        getSystemService(KeyguardManager::class.java).isKeyguardLocked
    } catch (_: Throwable) {
        true
    }

    private fun encodeScreenshot(bitmap: Bitmap): JSONObject {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out)
        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        return JSONObject()
            .put("mimeType", "image/jpeg")
            .put("base64", b64)
            .put("width", bitmap.width)
            .put("height", bitmap.height)
    }

    private fun putScreenshotFailure(result: JSONObject, reason: String) {
        result.put("screenshot", JSONObject.NULL)
        result.put("screenshotError", reason)
    }

    private fun okResult(): JSONObject = JSONObject().put("status", ErrorCode.OK).put("result", JSONObject())

    private fun errorResult(action: JSONObject, code: String, message: String): JSONObject =
        JSONObject()
            .put("status", "error")
            .put("error", JSONObject().put("code", code).put("message", message))
            .put("actionId", action.optString("actionId"))

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "天上飞后台运行",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "保持后台虚拟屏服务在线，并提供一键暂停让开入口"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun startAsForeground() {
        val notification = buildRuntimeNotification(null)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(overrideText: String? = null) {
        if (isPaused()) return
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildRuntimeNotification(overrideText))
        }
    }

    private fun buildRuntimeNotification(overrideText: String?): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pauseIntent = PendingIntent.getBroadcast(
            this,
            2,
            Intent(this, KeepAliveReceiver::class.java).setAction(ACTION_STEP_ASIDE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val releaseIntent = PendingIntent.getBroadcast(
            this,
            3,
            Intent(this, KeepAliveReceiver::class.java).setAction(ACTION_RELEASE_DISPLAY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val activeDisplayId = if (::backgroundDisplay.isInitialized) backgroundDisplay.displayId else null
        val helperReady = ::helperHub.isInitialized && helperHub.ready
        val relayConnected = ::relay.isInitialized && relay.connected

        val content = overrideText ?: when {
            activeDisplayId != null -> "后台虚拟屏运行中（displayId=$activeDisplayId），主屏不受干扰"
            helperReady && relayConnected -> "已连接 · 后台虚拟屏就绪（空闲零虚拟屏）"
            relayConnected -> "已连接云端 · 等待无线调试就绪"
            else -> "正在连接云端…"
        }

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_fly)
            .setContentTitle("天上飞 · 后台模式")
            .setContentText(content)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "暂停让开", pauseIntent).build())

        if (activeDisplayId != null) {
            builder.addAction(Notification.Action.Builder(null, "销毁后台屏", releaseIntent).build())
        }
        return builder.build()
    }

    private fun postPausedNotification() {
        val resumeIntent = PendingIntent.getBroadcast(
            this,
            4,
            Intent(this, KeepAliveReceiver::class.java).setAction(ACTION_RESUME),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = PendingIntent.getActivity(
            this,
            5,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_fly)
            .setContentTitle("天上飞已暂停让开")
            .setContentText("已关闭后台虚拟屏，可安心使用支付/银行 App；点此恢复")
            .setContentIntent(openIntent)
            .setAutoCancel(false)
            .addAction(Notification.Action.Builder(null, "一键恢复", resumeIntent).build())
            .build()
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
        }
    }

    fun relayUrl(): String {
        val saved = prefs.getString(KEY_RELAY_URL, null)
        val lastBuiltin = prefs.getString(KEY_BUILTIN_RELAY_URL, null)
        if (DEFAULT_RELAY_URL.isNotBlank() && lastBuiltin != DEFAULT_RELAY_URL) {
            if (saved.isNullOrBlank() || lastBuiltin == null || saved == lastBuiltin) {
                prefs.edit()
                    .putString(KEY_RELAY_URL, DEFAULT_RELAY_URL)
                    .putString(KEY_BUILTIN_RELAY_URL, DEFAULT_RELAY_URL)
                    .apply()
                return DEFAULT_RELAY_URL
            }
            prefs.edit().putString(KEY_BUILTIN_RELAY_URL, DEFAULT_RELAY_URL).apply()
        }
        return saved?.takeIf { it.isNotBlank() } ?: DEFAULT_RELAY_URL
    }
    fun deviceId(): String = getOrCreateDeviceId(this)
    fun deviceKey(): String = prefs.getString(KEY_DEVICE_KEY, "") ?: ""
    fun relayEnabled(): Boolean = prefs.getBoolean(KEY_RELAY_ENABLED, true)
    fun backgroundEnabled(): Boolean = prefs.getBoolean(KEY_BACKGROUND_ENABLED, true)
    fun isPaused(): Boolean = prefs.getBoolean(KEY_PAUSED, false)
    fun floatingPreviewEnabled(): Boolean = prefs.getBoolean(KEY_FLOATING_PREVIEW, true)
    fun audioMuteEnabled(): Boolean = prefs.getBoolean(KEY_AUDIO_MUTE, true)
    fun keepAliveEnabled(): Boolean = prefs.getBoolean(KEY_KEEP_ALIVE, true)

    fun setRelayEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RELAY_ENABLED, enabled).commit()
        if (enabled && !isPaused()) {
            relay.connect()
            WirelessAdbManager.get(this).onSettingsChanged()
        } else {
            WirelessAdbManager.get(this).cancelConnect()
            relay.disconnect()
            releaseVirtualDisplay()
            helperHub.shutdown()
        }
        updateNotification()
    }

    fun setBackgroundEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BACKGROUND_ENABLED, enabled).commit()
        if (enabled && !isPaused()) {
            WirelessAdbManager.get(this).onSettingsChanged()
        } else {
            WirelessAdbManager.get(this).cancelConnect()
            releaseVirtualDisplay()
            helperHub.shutdown()
        }
        updateNotification()
    }

    fun setFloatingPreviewEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FLOATING_PREVIEW, enabled).commit()
        if (!enabled) {
            previewController.hide()
        } else if (backgroundDisplay.displayId != null) {
            showPreviewIfEnabled("后台运行：${currentBackgroundPackage() ?: "虚拟屏"}")
        }
    }

    fun setAudioMuteEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUDIO_MUTE, enabled).commit()
        runCatching { helperHub.shellOrNull()?.setAudioMuteEnabled(enabled) }
    }

    fun setKeepAliveEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_ALIVE, enabled).commit()
        if (enabled && !isPaused()) KeepAliveJobService.schedule(this)
        else KeepAliveJobService.cancel(this)
    }

    fun backgroundStatusForUi(): JSONObject = JSONObject()
        .put("enabled", backgroundEnabled())
        .put("paused", isPaused())
        .put("helperReady", helperHub.ready)
        .put("displayId", backgroundDisplay.displayId ?: JSONObject.NULL)
        .put("package", currentBackgroundPackage() ?: JSONObject.NULL)
        .put(
            "state",
            when {
                isPaused() -> "paused"
                !backgroundEnabled() -> "disabled"
                isKeyguardLocked() -> "locked"
                !helperHub.ready -> "helper_unavailable"
                backgroundDisplay.displayId != null -> "background"
                else -> "ready"
            },
        )

    fun relayConnected(): Boolean = relay.connected
    fun relayAuthorizationRequired(): Boolean =
        relay.connectionState == RelayClient.ConnectionState.AUTHORIZATION_REQUIRED
    fun reauthorizeRelay() = relay.reauthorize()
    fun ensureRelayConnected() {
        if (::relay.isInitialized) relay.ensureConnected()
    }

    fun onHeartbeatAlarm() {
        if (isPaused() || !relayEnabled()) {
            cancelHeartbeatAlarm()
            return
        }
        val wl = runCatching {
            getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tianshangfei:heartbeat")
                ?.apply { acquire(3_000L) }
        }.getOrNull()
        try {
            if (::relay.isInitialized) relay.onHeartbeatAlarm()
        } finally {
            runCatching { if (wl?.isHeld == true) wl.release() }
            scheduleHeartbeatAlarm()
        }
    }

    private fun heartbeatPendingIntent(): PendingIntent = PendingIntent.getBroadcast(
        this,
        9201,
        Intent(this, KeepAliveReceiver::class.java).setAction(ACTION_HEARTBEAT),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun scheduleHeartbeatAlarm() {
        if (isPaused() || !relayEnabled()) return
        runCatching {
            val am = getSystemService(AlarmManager::class.java) ?: return
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + HEARTBEAT_ALARM_MS,
                heartbeatPendingIntent(),
            )
        }
    }

    private fun cancelHeartbeatAlarm() {
        runCatching {
            getSystemService(AlarmManager::class.java)?.cancel(heartbeatPendingIntent())
        }
    }

    private fun registerNetworkWatch() {
        if (networkCallbackRegistered) return
        runCatching {
            getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun unregisterNetworkWatch() {
        if (!networkCallbackRegistered) return
        runCatching {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkCallback)
        }
        networkCallbackRegistered = false
    }
}
