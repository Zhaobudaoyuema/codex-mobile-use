package com.nami.mobileuse

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.nami.mobileuse.background.BackgroundDisplayController
import com.nami.mobileuse.background.BackgroundHelperHub
import com.nami.mobileuse.background.NamiShellService
import com.nami.mobileuse.core.ActionType
import com.nami.mobileuse.core.ActionValidator
import com.nami.mobileuse.core.BackgroundPolicy
import com.nami.mobileuse.core.DisplayMode
import com.nami.mobileuse.core.ErrorCode
import com.nami.mobileuse.core.ExecuteResult
import com.nami.mobileuse.core.ExecutionTarget
import com.nami.mobileuse.core.IdempotencyStore
import com.nami.mobileuse.core.MutatingActionHandler
import com.nami.mobileuse.core.PackageAllowlist
import com.nami.mobileuse.core.SnapshotStore
import com.nami.mobileuse.wireless.WirelessAdbManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 设备端执行内核：观察、单步动作与主动 Relay；不在手机运行模型。 */
class MobileAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile
        var instance: MobileAccessibilityService? = null
            private set

        const val PREFS_NAME = "nami_mobile_use"
        const val KEY_RELAY_URL = "relay_url"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_DEVICE_KEY = "device_key"
        const val KEY_ALLOWLIST = "allowlist"
        const val KEY_RELAY_ENABLED = "relay_enabled"
        const val KEY_BACKGROUND_ENABLED = "background_enabled"
        const val DEFAULT_RELAY_URL = "wss://multica.clawsocial.world/mobile-use-5804810b354d25c97ee1b11c"
        private val FOREGROUND = ExecutionTarget(DisplayMode.FOREGROUND)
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
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var observer: Observer
    private lateinit var executor: ActionExecutor
    private lateinit var backgroundExecutor: ActionExecutor
    private lateinit var relay: RelayClient
    private lateinit var mutating: MutatingActionHandler
    private lateinit var backgroundMutating: MutatingActionHandler
    private lateinit var helperHub: BackgroundHelperHub
    private lateinit var backgroundDisplay: BackgroundDisplayController
    private val snapshots = SnapshotStore()

    @Volatile
    private var allowlist: PackageAllowlist = PackageAllowlist()

    @Volatile
    private var idempotency = IdempotencyStore()

    @Volatile
    private var foregroundPackage: String = ""

    override fun onServiceConnected() {
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        helperHub = BackgroundHelperHub.get(this)
        backgroundDisplay = BackgroundDisplayController(this, helperHub)
        helperHub.lossListener = {
            backgroundDisplay.onHelperLost()
            snapshots.clear(BACKGROUND)
            WirelessAdbManager.get(this).onHelperLost()
        }
        observer = Observer(this) { backgroundDisplay.capture() }
        executor = ActionExecutor(this, observer)
        backgroundExecutor = ActionExecutor(
            service = this,
            observer = observer,
            displayIdProvider = { backgroundDisplay.displayId ?: -1 },
            backgroundBack = { injectBackgroundBack() },
        )
        mutating = MutatingActionHandler(
            executor = executor,
            allowlistProvider = { allowlist },
            currentPackageProvider = { currentForegroundPackage() },
            currentSnapshotIdProvider = { snapshots.currentId(FOREGROUND, Display.DEFAULT_DISPLAY) },
        )
        backgroundMutating = MutatingActionHandler(
            executor = backgroundExecutor,
            allowlistProvider = { allowlist },
            currentPackageProvider = {
                backgroundDisplay.displayId?.let(observer::currentPackageOrNull)
            },
            currentSnapshotIdProvider = {
                snapshots.currentId(BACKGROUND, backgroundDisplay.displayId ?: -1)
            },
        )
        allowlist = PackageAllowlist.parse(prefs.getString(KEY_ALLOWLIST, ""))
        relay = RelayClient(this)
        if (relayEnabled()) relay.connect()
        instance = this
        WirelessAdbManager.get(this).onSettingsChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (Build.VERSION.SDK_INT >= 34 && event.displayId != Display.DEFAULT_DISPLAY) return
        event.packageName?.toString()?.let { foregroundPackage = it }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        WirelessAdbManager.get(this).cancelConnect()
        stopBackgroundMode(updatePreference = false)
        relay.disconnect()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        WirelessAdbManager.get(this).cancelConnect()
        stopBackgroundMode(updatePreference = false)
        relay.disconnect()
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
                    JSONObject().put("backgroundDisplay", true).put("displayTargetProtocol", 1),
                ),
        )
    }

    fun onRegistered(deviceKey: String) {
        if (deviceKey.isNotBlank() && deviceKey != prefs.getString(KEY_DEVICE_KEY, "")) {
            prefs.edit().putString(KEY_DEVICE_KEY, deviceKey).apply()
        }
        SmsBridge.kick(this)
    }

    fun onAction(requestId: String, action: JSONObject?) {
        if (action == null) return
        val result = handleAction(action)
        result.put("type", "result").put("request_id", requestId)
        relay.send(result)
    }

    fun handleAction(action: JSONObject): JSONObject {
        val actionId = action.optString("actionId", "")
        idempotency.get(actionId)?.let { return it }
        ActionValidator.validate(action)?.let { code ->
            return errorResult(action, code, "invalid action: $code")
        }
        val target = ExecutionTarget.from(action)
        val result = when (action.optString("type")) {
            ActionType.DEVICE_STATUS -> handleStatus()
            ActionType.DEVICE_APPS -> handleApps()
            ActionType.APP_LAUNCH -> handleLaunch(action, target)
            ActionType.UI_OBSERVE -> handleObserve(action, target)
            else -> handleMutating(action, action.optString("type"), target)
        }
        idempotency.put(actionId, result)
        return result
    }

    private fun handleStatus(): JSONObject {
        val backgroundPackage = backgroundDisplay.displayId?.let(observer::currentPackageOrNull)
        val backgroundState = when {
            !backgroundEnabled() -> "disabled"
            isKeyguardLocked() -> "locked"
            !helperHub.ready -> "helper_unavailable"
            backgroundDisplay.displayId != null -> "background"
            else -> "ready"
        }
        val background = JSONObject()
            .put("enabled", backgroundEnabled())
            .put("helperReady", helperHub.ready)
            .put("displayId", backgroundDisplay.displayId ?: JSONObject.NULL)
            .put("state", backgroundState)
            .put("package", backgroundPackage ?: JSONObject.NULL)
            .put("width", backgroundDisplay.width)
            .put("height", backgroundDisplay.height)
        return okResult().put(
            "result",
            JSONObject()
                .put("smsDiagnostics", SmsDiagnostics.snapshot(this))
                .put("accessibilityEnabled", true)
                .put("connected", relay.connected)
                .put("relayEnabled", relayEnabled())
                .put("currentPackage", foregroundPackage)
                .put("foregroundPackage", observer.currentPackageOrNull() ?: JSONObject.NULL)
                .put("snapshotId", snapshots.currentId(FOREGROUND, Display.DEFAULT_DISPLAY) ?: JSONObject.NULL)
                .put("backgroundSnapshotId", snapshots.currentId(BACKGROUND, backgroundDisplay.displayId ?: -1) ?: JSONObject.NULL)
                .put("background", background)
                .put("helperReady", helperHub.ready)
                .put("backgroundDisplayId", backgroundDisplay.displayId ?: JSONObject.NULL)
                .put("allowAll", allowlist.allowsAll())
                .put("allowlist", allowlist.allowedPackages().joinToString(",")),
        )
    }

    private fun handleObserve(action: JSONObject, target: ExecutionTarget): JSONObject {
        if (target.mode == DisplayMode.BACKGROUND) return handleBackgroundObserve(action)
        val pkg = currentForegroundPackage() ?: ""
        if (!allowlist.isAllowed(pkg)) {
            return errorResultRaw(ErrorCode.NOT_ALLOWED, "package not allowlisted: $pkg", null)
        }
        val obs = observer.observe(includeScreenshot = action.optBoolean("includeScreenshot", true))
        snapshots.put(FOREGROUND, obs.optString("snapshotId"), Display.DEFAULT_DISPLAY)
        return okResult().put("result", obs)
    }

    private fun handleBackgroundObserve(action: JSONObject): JSONObject {
        backgroundRejection(action, ActionType.UI_OBSERVE, requireDisplay = true)?.let { return it }
        val displayId = backgroundDisplay.displayId ?: -1
        val pkg = observer.currentPackageOrNull(displayId) ?: ""
        backgroundRejection(action, ActionType.UI_OBSERVE, requireDisplay = true, targetPackage = pkg)
            ?.let { return it }
        if (!allowlist.isAllowed(pkg)) return errorResult(action, ErrorCode.NOT_ALLOWED, "package not allowlisted: $pkg")
        return try {
            val obs = observer.observe(
                includeScreenshot = action.optBoolean("includeScreenshot", true),
                target = BACKGROUND,
                displayId = displayId,
                targetWidth = backgroundDisplay.width,
                targetHeight = backgroundDisplay.height,
            )
            val observedPackage = obs.optString("package")
            if (observedPackage != pkg || backgroundDisplay.displayId != displayId) {
                return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "background window changed during observation; retry")
            }
            backgroundRejection(action, ActionType.UI_OBSERVE, requireDisplay = true, targetPackage = observedPackage)
                ?.let { return it }
            snapshots.put(BACKGROUND, obs.optString("snapshotId"), displayId)
            okResult().put("result", obs)
        } catch (_: ObservationTargetUnavailable) {
            errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "background accessibility window unavailable")
        }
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

    private fun handleLaunch(action: JSONObject, target: ExecutionTarget): JSONObject {
        val packageName = action.optString("packageName", "")
        if (!allowlist.isAllowed(packageName)) {
            return errorResult(action, ErrorCode.NOT_ALLOWED, "package not allowlisted: $packageName")
        }
        if (target.mode == DisplayMode.BACKGROUND) return handleBackgroundLaunch(action, packageName)
        val intent = packageManager.getLaunchIntentForPackage(packageName)
            ?: return errorResult(action, ErrorCode.EXEC_FAILED, "package is not launchable: $packageName")
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            okResult().put("result", JSONObject().put("changed", true).put("packageName", packageName))
        } catch (_: Throwable) {
            errorResult(action, ErrorCode.EXEC_FAILED, "failed to launch package: $packageName")
        }
    }

    private fun handleBackgroundLaunch(action: JSONObject, packageName: String): JSONObject {
        backgroundRejection(action, ActionType.APP_LAUNCH, requireDisplay = false)?.let { return it }
        val displayId = try {
            backgroundDisplay.ensureDisplay()
        } catch (_: Throwable) {
            return errorResult(action, ErrorCode.BACKGROUND_UNAVAILABLE, "trusted virtual display creation failed")
        }
        backgroundRejection(action, ActionType.APP_LAUNCH, requireDisplay = true, targetPackage = packageName)
            ?.let { return it }
        val shell = helperHub.shellOrNull()
            ?: return errorResult(action, ErrorCode.HELPER_UNAVAILABLE, "ADB shell helper disconnected")
        val code = try {
            shell.launchApp(displayId, packageName)
        } catch (_: Throwable) {
            NamiShellService.START_ERROR
        }
        return when (code) {
            NamiShellService.START_OK -> {
                snapshots.clear(BACKGROUND)
                okResult().put(
                    "result",
                    JSONObject()
                        .put("changed", true)
                        .put("packageName", packageName)
                        .put("display", DisplayMode.BACKGROUND.wireValue)
                        .put("displayId", displayId),
                )
            }
            NamiShellService.START_IN_USE_ON_MAIN -> errorResult(
                action, ErrorCode.APP_IN_USE_ON_MAIN, "target app is visible on the main display",
            )
            NamiShellService.START_NOT_FOUND -> errorResult(action, ErrorCode.EXEC_FAILED, "package is not launchable: $packageName")
            NamiShellService.START_MAIN_UNKNOWN -> errorResult(action, ErrorCode.BACKGROUND_UNAVAILABLE, "cannot verify main-display app occupancy")
            NamiShellService.START_DISPLAY_INVALID -> errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "helper rejected target display")
            NamiShellService.START_ROUTE_UNVERIFIED -> errorResult(
                action,
                ErrorCode.DISPLAY_UNAVAILABLE,
                "target task was not verified on the requested background display",
            )
            else -> errorResult(action, ErrorCode.EXEC_FAILED, "helper failed to launch app on background display")
        }
    }

    private fun handleMutating(action: JSONObject, type: String, target: ExecutionTarget): JSONObject {
        if (target.mode == DisplayMode.FOREGROUND) return mutating.handle(action, type)
        val pkg = backgroundDisplay.displayId?.let(observer::currentPackageOrNull) ?: ""
        backgroundRejection(action, type, requireDisplay = true, targetPackage = pkg)?.let { return it }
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
            targetPackage = targetPackage,
            mainVisibility = mainVisibility,
            requireDisplay = requireDisplay,
        ) ?: return null
        return errorResult(action, rejection.code, rejection.message)
    }

    private fun injectBackgroundBack(): ExecuteResult {
        val id = backgroundDisplay.displayId ?: return ExecuteResult.Failed(ErrorCode.DISPLAY_UNAVAILABLE, "display unavailable")
        val injected = try {
            helperHub.shellOrNull()?.injectBack(id) == true
        } catch (_: Throwable) {
            false
        }
        return if (injected) ExecuteResult.Completed(true) else {
            ExecuteResult.Failed(ErrorCode.EXEC_FAILED, "display-scoped BACK injection failed")
        }
    }

    private fun isKeyguardLocked(): Boolean = try {
        getSystemService(KeyguardManager::class.java).isKeyguardLocked
    } catch (_: Throwable) {
        true
    }

    private fun okResult(): JSONObject = JSONObject().put("status", ErrorCode.OK).put("result", JSONObject())

    private fun errorResult(action: JSONObject, code: String, message: String): JSONObject =
        errorResultRaw(code, message, action.optString("actionId"))

    private fun errorResultRaw(code: String, message: String, actionId: String?): JSONObject {
        val obj = JSONObject()
        obj.put("status", "error")
        obj.put("error", JSONObject().put("code", code).put("message", message))
        if (actionId != null) obj.put("actionId", actionId)
        return obj
    }

    private fun currentForegroundPackage(): String? =
        observer.currentPackageOrNull() ?: foregroundPackage.ifBlank { null }

    fun relayUrl(): String = prefs.getString(KEY_RELAY_URL, DEFAULT_RELAY_URL) ?: DEFAULT_RELAY_URL
    fun deviceId(): String = getOrCreateDeviceId(this)
    fun deviceKey(): String = prefs.getString(KEY_DEVICE_KEY, "") ?: ""
    fun clearDeviceKey() = prefs.edit().remove(KEY_DEVICE_KEY).apply()
    fun allowlistSnap(): PackageAllowlist = allowlist
    fun relayEnabled(): Boolean = prefs.getBoolean(KEY_RELAY_ENABLED, true)

    fun setRelayEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RELAY_ENABLED, enabled).apply()
        if (enabled) {
            relay.connect()
            SmsBridge.kick(this)
            WirelessAdbManager.get(this).onSettingsChanged()
        } else {
            WirelessAdbManager.get(this).cancelConnect()
            relay.disconnect()
            // 暂停 Relay 同时撤销当前后台执行面，但保留用户对后台模式的许可。
            // 已经拿到 CPU 的单个请求无法强行回滚，可能在断开前完成。
            if (::backgroundDisplay.isInitialized) backgroundDisplay.release()
            snapshots.clear(BACKGROUND)
            if (::helperHub.isInitialized) helperHub.shutdown()
        }
    }

    fun backgroundEnabled(): Boolean = prefs.getBoolean(KEY_BACKGROUND_ENABLED, false)

    fun setBackgroundEnabled(enabled: Boolean) {
        if (enabled) {
            prefs.edit().putBoolean(KEY_BACKGROUND_ENABLED, true).commit()
            helperHub.lossListener = {
                backgroundDisplay.onHelperLost()
                snapshots.clear(BACKGROUND)
                WirelessAdbManager.get(this).onHelperLost()
            }
            WirelessAdbManager.get(this).onSettingsChanged()
        } else {
            stopBackgroundMode(updatePreference = true)
        }
    }

    /** 用户停用或无障碍退出时销毁虚拟屏；不把任务移回主屏。 */
    fun stopBackgroundMode(updatePreference: Boolean) {
        WirelessAdbManager.get(this).cancelConnect()
        if (::prefs.isInitialized && updatePreference) {
            prefs.edit().putBoolean(KEY_BACKGROUND_ENABLED, false).commit()
        }
        if (::backgroundDisplay.isInitialized) backgroundDisplay.release()
        snapshots.clear(BACKGROUND)
        if (::helperHub.isInitialized) {
            helperHub.lossListener = null
            helperHub.shutdown()
        }
    }

    fun backgroundStatusForUi(): JSONObject = JSONObject()
        .put("enabled", backgroundEnabled())
        .put("helperReady", helperHub.ready)
        .put("displayId", backgroundDisplay.displayId ?: JSONObject.NULL)
        .put("state", when {
            !backgroundEnabled() -> "disabled"
            isKeyguardLocked() -> "locked"
            !helperHub.ready -> "helper_unavailable"
            backgroundDisplay.displayId != null -> "background"
            else -> "ready"
        })

    fun relayConnected(): Boolean = relay.connected
    fun relayAuthorizationRequired(): Boolean =
        relay.connectionState == RelayClient.ConnectionState.AUTHORIZATION_REQUIRED
    fun reauthorizeRelay() = relay.reauthorize()
    fun currentForegroundPackageForUi(): String = currentForegroundPackage() ?: "—"
}
