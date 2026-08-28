package com.nami.mobileuse

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.view.accessibility.AccessibilityEvent
import com.nami.mobileuse.core.ActionType
import com.nami.mobileuse.core.ActionValidator
import com.nami.mobileuse.core.ErrorCode
import com.nami.mobileuse.core.IdempotencyStore
import com.nami.mobileuse.core.MutatingActionHandler
import com.nami.mobileuse.core.PackageAllowlist
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 设备端执行内核:观察 + 单步动作 + 主动连 Relay。
 * 只观察当前状态并执行受控单步动作;不内置任何 App 业务逻辑、不跑 LLM、不保存任务计划。
 */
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
        const val DEFAULT_RELAY_URL = "wss://multica.clawsocial.world/mobile-use-5804810b354d25c97ee1b11c"
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var observer: Observer
    private lateinit var executor: ActionExecutor
    private lateinit var relay: RelayClient
    private lateinit var mutating: MutatingActionHandler

    @Volatile
    private var allowlist: PackageAllowlist = PackageAllowlist()

    @Volatile
    private var idempotency = IdempotencyStore()

    @Volatile
    private var currentSnapshotId: String? = null

    @Volatile
    private var foregroundPackage: String = ""

    override fun onServiceConnected() {
        instance = this
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        observer = Observer(this)
        executor = ActionExecutor(this)
        mutating = MutatingActionHandler(
            executor = executor,
            allowlistProvider = { allowlist },
            currentPackageProvider = { currentForegroundPackage() },
            currentSnapshotIdProvider = { currentSnapshotId },
        )
        allowlist = PackageAllowlist.parse(prefs.getString(KEY_ALLOWLIST, ""))
        relay = RelayClient(this)
        relay.connect()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        event.packageName?.toString()?.let { foregroundPackage = it }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        relay.disconnect()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        relay.disconnect()
        instance = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Relay 回调(主线程)
    // ------------------------------------------------------------------

    fun onConnected() {
        // 发 hello 元数据。
        relay.send(
            JSONObject()
                .put("type", "hello")
                .put("target_id", deviceId())
                .put("device_name", android.os.Build.MODEL)
                .put("platform", "android"),
        )
    }

    fun onRegistered(deviceKey: String) {
        if (deviceKey.isNotBlank() && deviceKey != prefs.getString(KEY_DEVICE_KEY, "")) {
            prefs.edit().putString(KEY_DEVICE_KEY, deviceKey).apply()
        }
    }

    fun onAction(requestId: String, action: JSONObject?) {
        if (action == null) return
        val result = handleAction(action)
        // 把 requestId 回填,Relay 借此关联 pending future;失败用 error 字段,成功用 status/result。
        result.put("type", "result").put("request_id", requestId)
        relay.send(result)
    }

    // ------------------------------------------------------------------
    // 动作执行(可由 Relay 触发,也在 JVM 单测外的集成路径覆盖)
    // ------------------------------------------------------------------

    fun handleAction(action: JSONObject): JSONObject {
        val actionId = action.optString("actionId", "")

        // 幂等:同一 actionId 重放返回缓存结果,不再执行。
        idempotency.get(actionId)?.let { return it }

        // 协议校验。
        ActionValidator.validate(action)?.let { code ->
            return errorResult(action, code, "invalid action: $code")
        }

        val type = action.optString("type")
        val result = when (type) {
            ActionType.DEVICE_STATUS -> handleStatus()
            ActionType.DEVICE_APPS -> handleApps()
            ActionType.APP_LAUNCH -> handleLaunch(action)
            ActionType.UI_OBSERVE -> handleObserve(action)
            else -> handleMutating(action, type)
        }

        idempotency.put(actionId, result)
        return result
    }

    private fun handleStatus(): JSONObject {
        val ok = okResult()
        ok.put(
            "result",
            JSONObject()
                .put("accessibilityEnabled", true)
                .put("connected", relay.connected)
                .put("currentPackage", foregroundPackage)
                .put("snapshotId", currentSnapshotId ?: JSONObject.NULL)
                .put("allowAll", allowlist.allowsAll())
                .put("allowlist", allowlist.allowedPackages().joinToString(",")),
        )
        return ok
    }

    private fun handleObserve(action: JSONObject): JSONObject {
        val pkg = currentForegroundPackage() ?: ""
        if (!allowlist.isAllowed(pkg)) {
            return errorResultRaw(ErrorCode.NOT_ALLOWED, "package not allowlisted: $pkg", null)
        }
        val obs = observer.observe(includeScreenshot = action.optBoolean("includeScreenshot", true))
        currentSnapshotId = obs.optString("snapshotId")
        val ok = okResult()
        ok.put("result", obs)
        return ok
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

    private fun handleLaunch(action: JSONObject): JSONObject {
        val packageName = action.optString("packageName", "")
        if (!allowlist.isAllowed(packageName)) {
            return errorResult(action, ErrorCode.NOT_ALLOWED, "package not allowlisted: $packageName")
        }
        val intent = packageManager.getLaunchIntentForPackage(packageName)
            ?: return errorResult(action, ErrorCode.EXEC_FAILED, "package is not launchable: $packageName")
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            okResult().put(
                "result",
                JSONObject().put("changed", true).put("packageName", packageName),
            )
        } catch (_: Throwable) {
            errorResult(action, ErrorCode.EXEC_FAILED, "failed to launch package: $packageName")
        }
    }

    private fun handleMutating(action: JSONObject, type: String): JSONObject {
        return mutating.handle(action, type)
    }

    private fun okResult(): JSONObject {
        return JSONObject().put("status", ErrorCode.OK).put("result", JSONObject())
    }

    private fun errorResult(action: JSONObject, code: String, message: String): JSONObject {
        return errorResultRaw(
            code,
            message,
            action.optString("actionId"),
        )
    }

    private fun errorResultRaw(code: String, message: String, actionId: String?): JSONObject {
        val obj = JSONObject()
        obj.put("status", "error")
        obj.put("error", JSONObject().put("code", code).put("message", message))
        if (actionId != null) obj.put("actionId", actionId)
        return obj
    }

    private fun currentForegroundPackage(): String? {
        return observer.currentPackageOrNull() ?: foregroundPackage.ifBlank { null }
    }

    // ------------------------------------------------------------------
    // 配置访问
    // ------------------------------------------------------------------

    fun relayUrl(): String = prefs.getString(KEY_RELAY_URL, DEFAULT_RELAY_URL) ?: DEFAULT_RELAY_URL

    fun deviceId(): String {
        var id = prefs.getString(KEY_DEVICE_ID, "") ?: ""
        if (id.isBlank()) {
            id = "dev-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16)
            prefs.edit().putString(KEY_DEVICE_ID, id).apply()
        }
        return id
    }

    fun deviceKey(): String = prefs.getString(KEY_DEVICE_KEY, "") ?: ""

    fun allowlistSnap(): PackageAllowlist = allowlist

    /** 供 UI 读取:Relay 是否在线。 */
    fun relayConnected(): Boolean = relay.connected

    /** 供 UI 读取:当前前台 package(空时返回占位符)。 */
    fun currentForegroundPackageForUi(): String = currentForegroundPackage() ?: "—"
}
