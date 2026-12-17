package com.tianshangfei.mobileuse

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import com.tianshangfei.mobileuse.background.BackgroundDisplayController
import com.tianshangfei.mobileuse.background.BackgroundDisplayPool
import com.tianshangfei.mobileuse.background.BackgroundHelperHub
import com.tianshangfei.mobileuse.background.CaptureResult
import com.tianshangfei.mobileuse.background.FlyShellService
import com.tianshangfei.mobileuse.core.ActionType
import com.tianshangfei.mobileuse.core.ActionValidator
import com.tianshangfei.mobileuse.core.AuditLogPolicy
import com.tianshangfei.mobileuse.core.BackgroundPolicy
import com.tianshangfei.mobileuse.core.DisplayMode
import com.tianshangfei.mobileuse.core.DisplayOrientationPolicy
import com.tianshangfei.mobileuse.core.ErrorCode
import com.tianshangfei.mobileuse.core.ExecuteResult
import com.tianshangfei.mobileuse.core.ExecutionTarget
import com.tianshangfei.mobileuse.core.TaskOwner
import com.tianshangfei.mobileuse.core.LaunchRoutePolicy
import kotlin.concurrent.withLock
import com.tianshangfei.mobileuse.core.InputResult
import com.tianshangfei.mobileuse.core.IdempotencyStore
import com.tianshangfei.mobileuse.core.IdleDisplayPolicy
import com.tianshangfei.mobileuse.core.MutatingActionHandler
import com.tianshangfei.mobileuse.core.PackageAllowlist
import com.tianshangfei.mobileuse.core.SafetyGatePolicy
import com.tianshangfei.mobileuse.core.SnapshotStore
import com.tianshangfei.mobileuse.core.ClientAuthPolicy
import com.tianshangfei.mobileuse.core.WatchPolicy
import com.tianshangfei.mobileuse.core.SplashSkip
import com.tianshangfei.mobileuse.core.VerifiedBatch
import com.tianshangfei.mobileuse.core.ThermalDiagnostics
import com.tianshangfei.mobileuse.core.ThermalPolicy
import com.tianshangfei.mobileuse.core.HeatMode
import com.tianshangfei.mobileuse.wireless.WirelessAdbManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.Executors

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
        const val KEY_ALLOW_WHILE_LOCKED = "allow_while_locked"
        const val KEY_KEEP_SCREEN_ON_ACTIVE = "keep_screen_on_active"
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
        const val ACTION_ACCEPT_TAKEOVER = "com.tianshangfei.mobileuse.ACTION_ACCEPT_TAKEOVER"
        const val ACTION_RETURN_TAKEOVER = "com.tianshangfei.mobileuse.ACTION_RETURN_TAKEOVER"
        const val EXTRA_SLOT_KEY = "slot_key"

        private const val CHANNEL_ID = "tianshangfei_runtime"
        private const val NOTIFICATION_ID = 9001
        private const val TAKEOVER_CHANNEL_ID = "tianshangfei_takeover"
        private const val TAKEOVER_NOTIFICATION_ID = 9002
        private const val AUTH_NOTIFICATION_ID = 9003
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
    lateinit var clientsStore: AuthorizedClientsStore
        private set
    lateinit var safetyStore: SafetyGateStore
        private set
    lateinit var auditStore: AuditLogStore
        private set
    private lateinit var safetyConfirm: SafetyConfirmOverlay
    val diagnostics = ThermalDiagnostics()
    private val heat = ThermalPolicy()
    private val sampleLock = Any()
    private var lastHeatCheckMs = -5000L
    private var idleWatchTicks = 0L
    private lateinit var helperHub: BackgroundHelperHub
    private lateinit var backgroundDisplay: BackgroundDisplayPool
    private lateinit var previewController: FloatingPreviewController
    private lateinit var relay: RelayClient
    private val actionPool = Executors.newFixedThreadPool(4)
    private var activeTaskWakeLock: PowerManager.WakeLock? = null
    private var activeScreenWakeLock: PowerManager.WakeLock? = null
    private var screenOffReceiverRegistered = false
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                // 用户手动锁屏/灭屏时立刻撤回防息屏锁，绝不干扰手动锁屏或意外唤醒
                releaseActiveScreenWakeLock()
            }
        }
    }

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

    @Volatile
    private var lastTakeoverSlotKey: String = ExecutionTarget.DEFAULT_SLOT
    private val takeoverLock = Any()
    @Volatile private var takeoverSlot: BackgroundDisplayPool.Slot? = null

    @Volatile
    private var activeTakeoverId: String? = null

    @Volatile
    private var activeTakeoverPackage: String = ""

    @Volatile
    private var activeTakeoverReason: String = ""

    @Volatile
    private var lastReturnedTakeoverId: String? = null

    @Volatile
    private var lastReturnedTakeoverSlot: String? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        clientsStore = AuthorizedClientsStore(this)
        safetyStore = SafetyGateStore(this)
        auditStore = AuditLogStore(this)
        safetyConfirm = SafetyConfirmOverlay(this)
        ensureNotificationChannel()

        helperHub = BackgroundHelperHub.get(this)
        backgroundDisplay = BackgroundDisplayPool(this, helperHub, diagnostics = diagnostics)
        previewController = FloatingPreviewController(
            context = this,
            heatMode = { heat.mode },
            onHandoffToMain = {
                Thread { runCatching { handoffCurrentToMainFromUi() } }.start()
            },
            onReturnToBackground = {
                Thread { runCatching { returnFromTakeoverToBackgroundFromUi() } }.start()
            },
            onCloseCurrentDisplay = {
                Thread { runCatching { closeFocusedSlotFromUi() } }.start()
            },
            onCycleDisplay = {
                Thread { runCatching { cyclePreviewSlotFromUi() } }.start()
            },
            onRequestFrameRefresh = {
                runCatching { backgroundDisplay.requestFocusedPreviewRefresh() }
            },
        )
        backgroundDisplay.previewSink = previewController
        helperHub.lossListener = {
            diagnostics.recordEvent(System.currentTimeMillis(), "helper_lost")
            backgroundDisplay.onHelperLost()
            clearClosedTakeover()
            previewController.hide()
            snapshots.clear(BACKGROUND)
            updateNotification()
            WirelessAdbManager.get(this).onHelperLost()
        }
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
        registerScreenOffWatch()
        if (keepAliveEnabled()) {
            KeepAliveJobService.schedule(this)
        }
        mainHandler.postDelayed(idleWatchRunnable, IDLE_CHECK_INTERVAL_MS)
        diagnostics.recordEvent(System.currentTimeMillis(), "service_start")
        recordThermalSample()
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
        com.tianshangfei.mobileuse.phone.AgentCalls.cancel(this)
        mainHandler.removeCallbacks(idleWatchRunnable)
        cancelHeartbeatAlarm()
        unregisterScreenOffWatch()
        unregisterNetworkWatch()
        releaseActiveTaskWakeLock()
        runCatching { actionPool.shutdownNow() }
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
        // 重连后同步当前未过期的 1 小时配对码到 Relay
        val activeCode = clientsStore.activePairingCode
        val activeExp = clientsStore.activePairingExpiresAtMs
        if (activeCode != null && activeExp > System.currentTimeMillis()) {
            relay.send(
                JSONObject()
                    .put("type", "pairing_code_create")
                    .put("code", activeCode)
                    .put("expiresAtMs", activeExp),
            )
        }
        // 同步手机本地已授权电脑公钥目录到 Relay（手机是唯一真源：Relay 重启/迁移后电脑可用 Ed25519 自愈续期）
        syncClientDirectoryToRelay()
        updateNotification()
    }

    fun syncClientDirectoryToRelay() {
        if (!::relay.isInitialized || !relay.connected) return
        val arr = JSONArray()
        clientsStore.listClients().forEach { arr.put(it.toJson()) }
        relay.send(
            JSONObject()
                .put("type", "client_directory_sync")
                .put("clients", arr),
        )
    }

    fun generateAndPushPairingCode(): String? {
        if (!::relay.isInitialized || !relay.connected) return null
        val (code, expMs) = clientsStore.createPairingCode()
        relay.send(
            JSONObject()
                .put("type", "pairing_code_create")
                .put("code", code)
                .put("expiresAtMs", expMs),
        )
        return code
    }

    fun onClientAuthRequest(reqObj: JSONObject?) {
        if (reqObj == null) return
        val reqId = reqObj.optString("requestId", "").trim()
        val cid = reqObj.optString("clientId", "").trim()
        val pub = reqObj.optString("pubkeyHex", "").trim()
        if (reqId.isEmpty() || cid.isEmpty() || pub.length != 64) return
        val req = com.tianshangfei.mobileuse.core.ClientAuthPolicy.PendingAuthRequest(
            requestId = reqId,
            clientId = cid,
            name = reqObj.optString("name", cid),
            slot = reqObj.optString("slot", "default"),
            pubkeyHex = pub,
            hostname = reqObj.optString("hostname", ""),
            os = reqObj.optString("os", ""),
            username = reqObj.optString("username", ""),
            machineFingerprint = reqObj.optString("machineFingerprint", ""),
            sourceIp = reqObj.optString("sourceIp", ""),
            createdAtMs = reqObj.optLong("createdAtMs", System.currentTimeMillis()),
        )
        clientsStore.addPendingRequest(req)
        postClientAuthNotification(req)
    }

    fun decideClientAuth(requestId: String, approved: Boolean, trusted: Boolean) {
        if (approved) {
            clientsStore.approveRequest(requestId, trusted)
        } else {
            clientsStore.rejectRequest(requestId)
        }
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(AUTH_NOTIFICATION_ID)
        }
        if (::relay.isInitialized) {
            relay.send(
                JSONObject()
                    .put("type", "client_auth_decision")
                    .put("requestId", requestId)
                    .put("approved", approved)
                    .put("trusted", trusted),
            )
        }
    }

    fun revokeAuthorizedClient(clientId: String) {
        clientsStore.revokeClient(clientId)
        if (::relay.isInitialized) {
            relay.send(
                JSONObject()
                    .put("type", "client_revoke")
                    .put("clientId", clientId),
            )
            syncClientDirectoryToRelay()
        }
    }

    fun deleteAuthorizedClient(clientId: String) {
        clientsStore.deleteClient(clientId)
        syncClientDirectoryToRelay()
    }

    fun setClientTrusted(clientId: String, trusted: Boolean) {
        clientsStore.setTrusted(clientId, trusted)
        if (::relay.isInitialized) {
            relay.send(
                JSONObject()
                    .put("type", "client_trust_update")
                    .put("clientId", clientId)
                    .put("trusted", trusted),
            )
            syncClientDirectoryToRelay()
        }
    }

    private fun postClientAuthNotification(req: com.tianshangfei.mobileuse.core.ClientAuthPolicy.PendingAuthRequest) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            val openIntent = PendingIntent.getActivity(
                this,
                9204,
                Intent(this, AuthorizedClientsActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val detail = "${req.name} (${req.hostname.ifBlank { req.os }}) · IP ${req.sourceIp.ifBlank { "-" }} · 槽位 ${req.slot}"
            val n = Notification.Builder(this, TAKEOVER_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_fly)
                .setContentTitle("新电脑申请授权：${req.name}")
                .setContentText(detail)
                .setStyle(Notification.BigTextStyle().bigText("$detail\n点击进入「已授权电脑」核对并批准或拒绝"))
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                .build()
            nm.notify(AUTH_NOTIFICATION_ID, n)
        }
    }

    fun onConnectionStateChanged() {
        updateNotification()
    }

    fun onRegistered(deviceKey: String) {
        if (deviceKey.isNotBlank() && deviceKey != prefs.getString(KEY_DEVICE_KEY, "")) {
            prefs.edit().putString(KEY_DEVICE_KEY, deviceKey).apply()
        }
    }

    private val watches = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun cancelWatch(requestId: String) { watches.remove(requestId) }

    fun onAction(requestId: String, action: JSONObject?, socket: okhttp3.WebSocket) {
        if (action == null) return
        val watch = action.optString("type") == ActionType.UI_WATCH
        if (watch && (watches.size >= 2 || !watches.add(requestId))) {
            relay.send(errorResult(action, ErrorCode.CANCELLED, "watch busy").put("type", "result").put("request_id", requestId))
            return
        }
        actionPool.execute {
            val result = try {
                handleAction(action, requestId, socket)
            } catch (_: Throwable) {
                errorResult(action, ErrorCode.INTERNAL, "executor_failed")
            } finally {
                watches.remove(requestId)
            }
            result.put("type", "result").put("request_id", requestId)
            relay.send(result)
        }
    }

    private fun handleAction(rawAction: JSONObject, requestId: String, socket: okhttp3.WebSocket): JSONObject {
        val verified = envelopeVerifier.verifyMultiClient(
            targetId = deviceId(),
            rawAction = rawAction,
            legacyPubKeyHex = "",
            allowLegacySharedKey = false,
            clientLookup = { cid -> clientsStore.getClient(cid) },
        )
        if (!verified.ok || verified.payload == null) {
            return errorResult(
                rawAction,
                verified.errorCode ?: "unauthorized_operator",
                verified.errorMessage ?: "missing or invalid E2E operator signature",
            )
        }
        verified.clientId?.let { cid ->
            clientsStore.touchActivity(cid, rawAction.optString("_sourceIp", ""))
        }
        val action = verified.payload
        if (action.optString("type") != rawAction.optString("type")) {
            return errorResult(action, ErrorCode.INVALID_ACTION, "envelope type mismatch")
        }
        val actionId = action.optString("actionId", "")
        val owner = TaskOwner.from(verified.clientId.orEmpty(), action)
            ?: return errorResult(action, ErrorCode.INVALID_ACTION, "invalid taskKey or displaySlot")
        val cacheKey = "${owner.clientId}:${owner.taskKey}:$actionId"
        idempotency.get(cacheKey)?.let { return it }
        ActionValidator.validate(action)?.let { code ->
            return errorResult(action, code, "invalid action: $code")
        }
        val target = ExecutionTarget.from(action)
        val type = action.optString("type")
        if (type in ActionType.CALLS) {
            if (owner.clientId.isBlank() || !relay.isCurrent(socket)) {
                return errorResult(action, ErrorCode.NOT_ALLOWED, "paired client required")
            }
            val reply = com.tianshangfei.mobileuse.phone.AgentCalls.run(this, owner, action, verified.clientName.orEmpty()) {
                relay.isCurrent(socket) && !isPaused() && relayEnabled() && backgroundEnabled() &&
                    (allowWhileLockedEnabled() || !isKeyguardLocked()) && activeTakeoverId == null &&
                    com.tianshangfei.mobileuse.core.ClientAuthPolicy.checkAuthorization(
                        clientsStore.getClient(owner.clientId), System.currentTimeMillis()
                    ) == com.tianshangfei.mobileuse.core.ClientAuthPolicy.CheckResult.Allowed
            }
            val failure = reply.optString("failure")
            if (type != ActionType.CALL_STATUS) {
                recordAuditEntry(clientId = owner.clientId, clientName = verified.clientName.orEmpty(),
                    slot = "phone", type = type, pkg = "", detail = if (type == ActionType.CALL_DIAL)
                        "尾号 " + action.optString("number").takeLast(4) else "",
                    outcome = if (failure.isEmpty()) "ok" else "error", errorCode = failure, costMs = 0L)
            }
            return if (failure.isEmpty()) okResult().put("result", reply) else errorResult(action, failure, "check call-status; never redial")
        }
        val result = withTaskSlot(action, type, target.slot, owner) {
            dispatchAction(action, requestId, socket, target, type, owner)
        }
        idempotency.put(cacheKey, result)
        return result
    }

    private fun withTaskSlot(
        action: JSONObject, type: String, key: String, owner: TaskOwner, run: () -> JSONObject,
    ): JSONObject {
        if (type == ActionType.DEVICE_STATUS || type == ActionType.DEVICE_APPS ||
            type == ActionType.DEVICE_DIAGNOSTICS) return run()
        if (type == ActionType.DISPLAY_RELEASE && action.optBoolean("all", false)) {
            return errorResult(action, ErrorCode.INVALID_ACTION, "release one owned slot at a time")
        }
        val create = type == ActionType.APP_LAUNCH || type == ActionType.APP_OPEN_URL ||
            type == ActionType.APP_TAKE_FROM_MAIN || (type == ActionType.UI_BATCH && !action.has("verifiedBatch"))
        val mode = if (create) currentHeatMode() else heat.mode
        val slot = if (create) backgroundDisplay.getOrCreateSlot(key, owner, mode) else backgroundDisplay.getSlot(key)
        if (slot == null) {
            if (type == ActionType.DISPLAY_RELEASE) return releaseResult(key, false)
            if (create && mode.pauseNewTasks) {
                return errorResult(action, ErrorCode.THERMAL_PAUSED, "phone cooling down; no task was started")
            }
            if (create) return errorResult(action, ErrorCode.DISPLAY_POOL_FULL, "background displays are busy")
            return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "inactive slot")
        }
        if (slot.owner != owner) return errorResult(action, ErrorCode.SLOT_OWNED, "slot belongs to another task")
        // Watches recheck the immutable owner under the slot lock on every sample.
        if (type == ActionType.UI_WATCH) return run()
        return slot.lock.withLock {
            if (slot.routeUncertain) {
                return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "inspect the uncertain display on the phone")
            }
            if (backgroundDisplay.getSlot(key) !== slot || slot.handedOff) {
                return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "slot closed or handed to user")
            }
            val fresh = slot.display.displayId == null
            try {
                run()
            } finally {
                if (fresh && !slot.routeUncertain && slot.lastPackage == null && backgroundDisplay.getSlot(key) === slot) {
                    releaseOwnedSlot(slot)
                }
            }
        }
    }

    private fun dispatchAction(
        action: JSONObject, requestId: String, socket: okhttp3.WebSocket,
        target: ExecutionTarget, type: String, owner: TaskOwner,
    ): JSONObject {
        val clientId = owner.clientId
        val clientName = clientId.takeIf { it.isNotBlank() }?.let { clientsStore.getClient(it)?.name } ?: "未知终端"
        val startedMs = SystemClock.elapsedRealtime()
        val gateTargetPkg = resolveSafetyTargetPackage(action, type, target.slot)
        val gateDetail = buildAuditDetail(action, type)
        val gateResult = checkSafetyGate(
            action = action,
            type = type,
            slot = target.slot,
            clientId = clientId,
            clientName = clientName,
            targetPkg = gateTargetPkg,
            detailHint = gateDetail,
        )
        if (gateResult != null) {
            val errObj = gateResult.optJSONObject("error")
            val errCode = errObj?.optString("code", ErrorCode.SAFETY_BLOCKED).orEmpty()
            val outcome = if (errCode == ErrorCode.SAFETY_DENIED) "safety_denied" else "safety_blocked"
            recordAuditEntry(
                clientId = clientId,
                clientName = clientName,
                slot = target.slot,
                type = type,
                pkg = gateTargetPkg,
                detail = gateDetail + " | " + (errObj?.optString("message", "").orEmpty()),
                outcome = outcome,
                errorCode = errCode,
                costMs = SystemClock.elapsedRealtime() - startedMs,
            )
            return gateResult
        }
        val result = when (type) {
            ActionType.DEVICE_STATUS -> handleStatus(target.slot, owner)
            ActionType.DEVICE_APPS -> handleApps()
            ActionType.DEVICE_DIAGNOSTICS -> handleDeviceDiagnostics(action)
            ActionType.DISPLAY_RELEASE -> handleDisplayRelease(target.slot, owner)
            ActionType.APP_TAKE_FROM_MAIN -> handleTakeFromMain(action, target.slot)
            ActionType.APP_HANDOFF_TO_MAIN -> handleHandoffToMain(action, target.slot)
            else -> {
                if (target.mode == DisplayMode.FOREGROUND) {
                    errorResult(
                        action,
                        ErrorCode.BACKGROUND_ONLY,
                        "foreground mode is disabled in v0.9.0; all UI actions run on the background virtual display",
                    )
                } else {
                    when (type) {
                        ActionType.APP_LAUNCH -> handleBackgroundLaunch(action, action.optString("packageName", ""), target.slot, clientId, socket)
                        ActionType.APP_OPEN_URL -> handleBackgroundOpenUrl(
                            action,
                            action.optString("url", ""),
                            action.optString("packageName", ""),
                            target.slot,
                        )
                        ActionType.UI_WATCH -> handleWatch(action, target.slot, requestId, socket, owner)
                        ActionType.UI_OBSERVE -> handleBackgroundObserve(action, target.slot)
                        ActionType.UI_BATCH -> if (action.has("verifiedBatch")) {
                            handleVerifiedBatch(action, target.slot, clientId, socket)
                        } else handleBackgroundBatch(action, target.slot)
                        ActionType.UI_WAIT_FOR -> handleBackgroundWaitFor(action, target.slot)
                        ActionType.UI_SCROLL_TO -> handleBackgroundScrollTo(action, target.slot)
                        else -> handleBackgroundMutating(action, type, target.slot)
                    }
                }
            }
        }
        val costMs = SystemClock.elapsedRealtime() - startedMs
        if (type != ActionType.DEVICE_DIAGNOSTICS) {
            diagnostics.actionsExecuted.incrementAndGet()
            if (type == ActionType.UI_OBSERVE) diagnostics.observeCalls.incrementAndGet()
            if (costMs >= 1500L || type == ActionType.APP_LAUNCH || type == ActionType.DISPLAY_RELEASE) {
                diagnostics.recordEvent(System.currentTimeMillis(), "action", "$type (${costMs}ms)")
            }
        }
        if (type != ActionType.DEVICE_STATUS && type != ActionType.DEVICE_DIAGNOSTICS && type != ActionType.DEVICE_APPS) {
            val statusStr = result.optString("status", "ok")
            val errCode = result.optJSONObject("error")?.optString("code", "").orEmpty()
            val afterPkg = gateTargetPkg.ifBlank {
                result.optJSONObject("result")?.optString("package", "").orEmpty()
            }.ifBlank {
                backgroundDisplay.getSlot(target.slot)?.lastPackage.orEmpty()
            }
            recordAuditEntry(
                clientId = clientId,
                clientName = clientName,
                slot = target.slot,
                type = type,
                pkg = afterPkg,
                detail = gateDetail,
                outcome = if (statusStr == "ok") "ok" else "error",
                errorCode = errCode,
                costMs = costMs,
            )
        }
        return result
    }

    private fun resolveSafetyTargetPackage(action: JSONObject, type: String, slotKey: String): String {
        val explicit = action.optString("packageName", "").trim()
        if (explicit.isNotEmpty()) return explicit
        val slot = backgroundDisplay.getSlot(slotKey) ?: return ""
        val live = currentPackageOn(slot.display.displayId)
        return live?.takeIf { it.isNotBlank() } ?: slot.lastPackage.orEmpty()
    }

    private fun buildAuditDetail(action: JSONObject, type: String): String = when (type) {
        ActionType.APP_LAUNCH -> "package=${action.optString("packageName")}"
        ActionType.APP_OPEN_URL -> "url=${action.optString("url")}"
        ActionType.UI_TAP, ActionType.UI_DOUBLE_TAP, ActionType.UI_LONG_PRESS -> {
            val hint = action.optString("targetLabel", "").ifBlank { action.optString("label", "") }
            val coords = "(${action.optDouble("x", 0.0).toInt()}, ${action.optDouble("y", 0.0).toInt()})"
            if (hint.isNotBlank()) "$hint $coords" else coords
        }
        ActionType.UI_SWIPE -> "(${action.optDouble("startX", 0.0).toInt()},${action.optDouble("startY", 0.0).toInt()})→(${action.optDouble("endX", 0.0).toInt()},${action.optDouble("endY", 0.0).toInt()})"
        ActionType.UI_INPUT -> "输入：${action.optString("text", "")}"
        ActionType.UI_KEY -> "key=${action.optString("key", action.optInt("keyCode", 0).toString())}"
        ActionType.UI_WAIT_FOR, ActionType.UI_SCROLL_TO ->
            "match=${action.optString("matchText").ifBlank { action.optString("matchDesc") }}"
        ActionType.UI_BATCH -> {
            val steps = action.optJSONArray("steps")
            val count = steps?.length() ?: 0
            val summary = buildString {
                if (steps != null) {
                    for (i in 0 until minOf(count, 4)) {
                        val s = steps.optJSONObject(i) ?: continue
                        if (isNotEmpty()) append(" → ")
                        append(s.optString("type"))
                        val txt = s.optString("text", s.optString("targetLabel", ""))
                        if (txt.isNotBlank()) append("($txt)")
                    }
                }
            }
            "共 $count 步：$summary"
        }
        ActionType.APP_HANDOFF_TO_MAIN -> action.optString("reason", "请求主屏接管")
        else -> ""
    }

    private fun checkSafetyGate(
        action: JSONObject,
        type: String,
        slot: String,
        clientId: String,
        clientName: String,
        targetPkg: String,
        detailHint: String,
    ): JSONObject? {
        val rules = safetyStore.rulesSnapshot()
        val decision = SafetyGatePolicy.evaluate(
            packageName = targetPkg,
            actionType = type,
            targetHint = detailHint,
            customRules = rules,
            protectSelf = safetyStore.protectSelf(),
            protectSystem = safetyStore.protectSystem(),
            confirmSensitive = safetyStore.confirmSensitive(),
            sessionAllowed = safetyStore.isSessionAllowed(clientId, slot, "app:$targetPkg"),
        )
        return when (decision) {
            SafetyGatePolicy.Decision.Allow -> null
            is SafetyGatePolicy.Decision.Block -> errorResult(action, decision.code, decision.reason)
            is SafetyGatePolicy.Decision.RequireConfirm -> {
                if (safetyStore.isSessionAllowed(clientId, slot, decision.scopeKey)) {
                    return null
                }
                val res = safetyConfirm.requestConfirm(
                    clientName = clientName,
                    appLabel = resolveAppLabel(targetPkg),
                    actionLabel = type,
                    reason = decision.reason,
                    detail = detailHint,
                )
                when (res) {
                    SafetyConfirmOverlay.Result.ALLOW_ONCE -> null
                    SafetyConfirmOverlay.Result.ALLOW_SESSION -> {
                        safetyStore.grantSessionAllow(clientId, slot, decision.scopeKey)
                        null
                    }
                    SafetyConfirmOverlay.Result.DENY -> errorResult(
                        action,
                        ErrorCode.SAFETY_DENIED,
                        "用户已拒绝或 30 秒超时未确认：${decision.reason}",
                    )
                }
            }
        }
    }

    private fun recordAuditEntry(
        clientId: String,
        clientName: String,
        slot: String,
        type: String,
        pkg: String,
        detail: String,
        outcome: String,
        errorCode: String,
        costMs: Long,
    ) {
        if (!::auditStore.isInitialized) return
        auditStore.append(
            AuditLogPolicy.Entry(
                tsMs = System.currentTimeMillis(),
                clientId = clientId,
                clientName = clientName,
                slot = slot,
                action = type,
                packageName = pkg,
                detail = detail,
                outcome = outcome,
                errorCode = errorCode,
                costMs = costMs,
            ),
        )
    }

    private fun handleStatus(slotKey: String, owner: TaskOwner): JSONObject {
        clearClosedTakeover()
        val activeSlots = backgroundDisplay.activeSlots()
        val selectedSlot = backgroundDisplay.getSlot(slotKey) ?: activeSlots.firstOrNull()
        val selectedDisplayId = selectedSlot?.display?.displayId
        val bgPkg = currentPackageOn(selectedDisplayId)
        val backgroundState = when {
            isPaused() -> "paused"
            !backgroundEnabled() -> "disabled"
            isKeyguardLocked() -> "locked"
            !helperHub.ready -> "helper_unavailable"
            activeSlots.isNotEmpty() -> "background"
            else -> "ready"
        }
        val displaysJson = JSONArray()
        for (slot in activeSlots) {
            val id = slot.display.displayId ?: continue
            val slotTasks = JSONArray()
            runCatching { helperHub.shellOrNull()?.packagesOnDisplay(id).orEmpty() }
                .getOrDefault("")
                .split(",")
                .filter { it.isNotBlank() }
                .forEach { slotTasks.put(it) }
            displaysJson.put(
                JSONObject()
                    .put("slot", slot.key)
                    .put("ownedByTask", slot.owner == owner)
                    .put("routeUncertain", slot.routeUncertain)
                    .put("width", slot.display.width)
                    .put("height", slot.display.height)
                    .put("displayId", id)
                    .put("package", currentPackageOn(id) ?: slot.lastPackage ?: JSONObject.NULL)
                    .put("tasks", slotTasks),
            )
        }
        val selectedTasks = JSONArray()
        if (selectedDisplayId != null) {
            runCatching { helperHub.shellOrNull()?.packagesOnDisplay(selectedDisplayId).orEmpty() }
                .getOrDefault("")
                .split(",")
                .filter { it.isNotBlank() }
                .forEach { selectedTasks.put(it) }
        }
        val mode = currentHeatMode()
        val background = JSONObject()
            .put("heatMode", mode.wire)
            .put("newTasksPaused", mode.pauseNewTasks)
            .put("enabled", backgroundEnabled())
            .put("paused", isPaused())
            .put("helperReady", helperHub.ready)
            .put("displayId", selectedDisplayId ?: JSONObject.NULL)
            .put("displaySlot", selectedSlot?.key ?: slotKey)
            .put("activeDisplayCount", activeSlots.size)
            .put("maxDisplays", backgroundDisplay.maxDisplays)
            .put("maxInstancesPerApp", LaunchRoutePolicy.MAX_INSTANCES)
            .put("displays", displaysJson)
            .put("state", backgroundState)
            .put("package", bgPkg ?: JSONObject.NULL)
            .put("tasks", selectedTasks)
            .put("width", selectedSlot?.display?.width ?: 0)
            .put("height", selectedSlot?.display?.height ?: 0)
            .put("audioMuteEnabled", audioMuteEnabled())
            .put("floatingPreviewEnabled", floatingPreviewEnabled())
            .put("keepAliveEnabled", keepAliveEnabled())
            .put("allowWhileLocked", allowWhileLockedEnabled())
            .put("keepScreenOnWhileActive", keepScreenOnActiveEnabled())
            .put("idleTeardownMs", IdleDisplayPolicy.DEFAULT_IDLE_TIMEOUT_MS)
            .put("activeTakeoverId", activeTakeoverId ?: JSONObject.NULL)
            .put("lastReturnedTakeoverId", lastReturnedTakeoverId ?: JSONObject.NULL)
            .put("lastReturnedTakeoverSlot", lastReturnedTakeoverSlot ?: JSONObject.NULL)
        return okResult().put(
            "result",
            JSONObject()
                .put("headlessMode", true)
                .put("accessibilityRequired", false)
                .put("paused", isPaused())
                .put("connected", relay.connected)
                .put("relayEnabled", relayEnabled())
                .put(
                    "backgroundSnapshotId",
                    if (selectedDisplayId != null && selectedSlot.owner == owner && !selectedSlot.routeUncertain) {
                        snapshots.currentId(ExecutionTarget(DisplayMode.BACKGROUND, selectedSlot.key), selectedDisplayId)
                            ?: JSONObject.NULL
                    } else {
                        JSONObject.NULL
                    },
                )
                .put("background", background)
                .put("helperReady", helperHub.ready)
                .put("backgroundDisplayId", selectedDisplayId ?: JSONObject.NULL)
                .put("allowAll", allowlist.allowsAll())
                .put("allowlist", allowlist.allowedPackages().joinToString(",")),
        )
    }

    private fun releaseResult(key: String, changed: Boolean) = okResult().put(
        "result", JSONObject().put("changed", changed).put("released", true).put("displaySlot", key),
    )

    private fun releaseOwnedSlot(slot: BackgroundDisplayPool.Slot): Boolean {
        if (!backgroundDisplay.releaseSlot(slot)) return false
        clearClosedTakeover()
        snapshots.clear(slotTarget(slot.key))
        if (::safetyStore.isInitialized) safetyStore.clearSlotSessionAllows(slot.key)
        syncPreviewUi()
        syncActiveTaskWakeLock()
        updateNotification()
        return true
    }

    private fun handleDisplayRelease(key: String, owner: TaskOwner): JSONObject {
        val slot = lockedSlot(key)
        return releaseResult(key, slot != null && slot.owner == owner && releaseOwnedSlot(slot))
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

    // A user close or helper restart may replace the key during a consent prompt.
    // Only the exact reservation locked by withTaskSlot can be used by this request.
    private fun lockedSlot(key: String) =
        backgroundDisplay.getSlot(key)?.takeIf { it.lock.isHeldByCurrentThread }

    private fun slotTarget(slotKey: String) = ExecutionTarget(DisplayMode.BACKGROUND, slotKey)

    private fun slotExecutor(slot: BackgroundDisplayPool.Slot) = ActionExecutor(
        hub = helperHub,
        displayIdProvider = { slot.display.displayId ?: -1 },
    )

    private fun slotMutating(slot: BackgroundDisplayPool.Slot) = MutatingActionHandler(
        executor = slotExecutor(slot),
        allowlistProvider = { allowlist },
        currentPackageProvider = { currentPackageOn(slot.display.displayId) },
        currentSnapshotIdProvider = {
            snapshots.currentId(slotTarget(slot.key), slot.display.displayId ?: -1)
        },
    )

    private fun handleBackgroundLaunch(
        action: JSONObject,
        packageName: String,
        slotKey: String,
        clientId: String? = null,
        socket: okhttp3.WebSocket? = null,
    ): JSONObject {
        if (!allowlist.isAllowed(packageName)) {
            return errorResult(action, ErrorCode.NOT_ALLOWED, "package not allowlisted: $packageName")
        }
        backgroundRejection(action, ActionType.APP_LAUNCH, requireDisplay = false)?.let { return it }
        if (!action.has("taskKey")) backgroundDisplay.findConflictingSlot(packageName, slotKey) { id -> currentPackageOn(id) }?.let { conflict ->
            return errorResult(
                action,
                ErrorCode.APP_BUSY_ON_OTHER_DISPLAY,
                "package $packageName is already running on displaySlot=${conflict.key}",
            )
        }
        val slot = lockedSlot(slotKey)
            ?: return errorResult(
                action,
                ErrorCode.DISPLAY_POOL_FULL,
                "max ${backgroundDisplay.maxDisplays} concurrent background displays reached; release an idle slot first",
            )
        slot.lock.lock()
        try {
            val displayId = try {
                slot.display.ensureDisplay()
            } catch (_: Throwable) {
                return errorResult(action, ErrorCode.BACKGROUND_UNAVAILABLE, "trusted virtual display creation failed")
            }
            touchSlotActivity(slot)
            backgroundRejection(
                action,
                ActionType.APP_LAUNCH,
                requireDisplay = true,
                targetPackage = packageName,
                displayIdOverride = displayId,
            )?.let { return it }
            val shell = helperHub.shellOrNull()
                ?: return errorResult(action, ErrorCode.HELPER_UNAVAILABLE, "ADB shell helper disconnected")
            val code = try {
                shell.launchApp(displayId, packageName)
            } catch (_: Throwable) {
                FlyShellService.START_ERROR
            }
            return when (code) {
                FlyShellService.START_OK -> {
                    slot.lastPackage = packageName
                    snapshots.clear(slotTarget(slot.key))
                    touchSlotActivity(slot)
                    backgroundDisplay.focusSlot(slot.key)
                    showPreviewIfEnabled("后台运行：$packageName")
                    updateNotification()
                    val baseRes = JSONObject()
                        .put("changed", true)
                        .put("packageName", packageName)
                        .put("display", DisplayMode.BACKGROUND.wireValue)
                        .put("displaySlot", slot.key)
                        .put("displayId", displayId)
                    if (action.optBoolean("observeAfter", false)) {
                        val skip = if (action.opt("skipSplashAd") == true && clientId != null && socket != null)
                            SplashSkip(packageName, slot.display.width, slot.display.height) else null
                        val wait = action.optLong("waitForChangeMs", 1800L).coerceIn(0L, 5000L)
                        val until = SystemClock.elapsedRealtime() + minOf(wait, 2500L)
                        waitForBackgroundUiChange(displayId, null, wait) inspect@{ tree ->
                            val button = skip?.sample(tree) ?: return@inspect false
                            if (clientId == null || socket == null || !relay.isCurrent(socket) || heat.mode.pauseNewTasks ||
                                lockedSlot(slotKey) !== slot || slot.display.displayId != displayId ||
                                isKeyguardLocked() || isPaused() || activeTakeoverId != null ||
                                ClientAuthPolicy.checkAuthorization(clientsStore.getClient(clientId), System.currentTimeMillis()) !is ClientAuthPolicy.CheckResult.Allowed ||
                                !allowlist.isAllowed(packageName) ||
                                SafetyGatePolicy.effectiveAppRule(packageName, safetyStore.rulesSnapshot()) != SafetyGatePolicy.AppRule.NORMAL ||
                                backgroundRejection(action, ActionType.UI_TAP, true, packageName, displayId) != null ||
                                currentPackageOn(displayId) != packageName || SystemClock.elapsedRealtime() >= until) return@inspect false
                            val tapped = slotExecutor(slot).tap((button.left + button.right) / 2f, (button.top + button.bottom) / 2f)
                            baseRes.put("splashAdTap", if (tapped is ExecuteResult.Completed) "sent" else "unconfirmed")
                            true
                        }
                        mergeObserveAfterLocked(action, slot, baseRes)
                    }
                    okResult().put("result", baseRes)
                }
                FlyShellService.START_IN_USE_ON_MAIN -> errorResult(
                    action, ErrorCode.APP_IN_USE_ON_MAIN, "target app is visible on the main display",
                )
                FlyShellService.START_INSTANCE_LIMIT -> errorResult(action, ErrorCode.INSTANCE_LIMIT, "two displays already use this app")
                FlyShellService.START_INSTANCE_UNAVAILABLE -> errorResult(action, ErrorCode.INSTANCE_UNAVAILABLE, "wait for peer to release app")
                FlyShellService.START_NOT_FOUND -> errorResult(action, ErrorCode.EXEC_FAILED, "package is not launchable: $packageName")
                FlyShellService.START_MAIN_UNKNOWN -> errorResult(action, ErrorCode.BACKGROUND_UNAVAILABLE, "cannot verify main-display app occupancy")
                FlyShellService.START_DISPLAY_INVALID -> errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "helper rejected target display")
                FlyShellService.START_ROUTE_UNCERTAIN -> {
                    // A peer might still be here. Destroying this display would also destroy that task.
                    slot.routeUncertain = true
                    snapshots.clear(slotTarget(slot.key))
                    updateNotification("后台窗口位置不明，请检查并手动关闭异常屏")
                    errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "inspect the uncertain display on the phone")
                }
                FlyShellService.START_ROUTE_UNVERIFIED -> errorResult(
                    action,
                    ErrorCode.DISPLAY_UNAVAILABLE,
                    "target task was not verified on the requested background display",
                )
                else -> errorResult(action, ErrorCode.EXEC_FAILED, "helper failed to launch app on background display")
            }
        } finally {
            slot.lock.unlock()
        }
    }

    private fun handleBackgroundOpenUrl(
        action: JSONObject,
        url: String,
        packageName: String,
        slotKey: String = ExecutionTarget.DEFAULT_SLOT,
    ): JSONObject {
        val pkg = packageName.trim()
        if (pkg.isNotEmpty() && !allowlist.isAllowed(pkg)) {
            return errorResult(action, ErrorCode.NOT_ALLOWED, "package not allowlisted: $pkg")
        }
        backgroundRejection(action, ActionType.APP_OPEN_URL, requireDisplay = false)?.let { return it }
        if (pkg.isNotEmpty()) {
            backgroundDisplay.findConflictingSlot(pkg, slotKey) { id -> currentPackageOn(id) }?.let { conflict ->
                return errorResult(
                    action,
                    ErrorCode.APP_BUSY_ON_OTHER_DISPLAY,
                    "package $pkg is already running on displaySlot=${conflict.key}",
                )
            }
        }
        val slot = lockedSlot(slotKey)
            ?: return errorResult(action, ErrorCode.DISPLAY_POOL_FULL, "max ${backgroundDisplay.maxDisplays} concurrent displays reached")
        slot.lock.lock()
        try {
            val displayId = try {
                slot.display.ensureDisplay()
            } catch (_: Throwable) {
                return errorResult(action, ErrorCode.BACKGROUND_UNAVAILABLE, "trusted virtual display creation failed")
            }
            touchSlotActivity(slot)
            val shell = helperHub.shellOrNull()
                ?: return errorResult(action, ErrorCode.HELPER_UNAVAILABLE, "ADB shell helper disconnected")
            val code = runCatching { shell.openUrl(displayId, url, pkg.ifEmpty { null }) }
                .getOrDefault(FlyShellService.START_ERROR)
            return when (code) {
                FlyShellService.START_OK -> {
                    val livePkg = currentPackageOn(displayId) ?: pkg.ifEmpty { null }
                    slot.lastPackage = livePkg.orEmpty()
                    snapshots.clear(slotTarget(slot.key))
                    touchSlotActivity(slot)
                    backgroundDisplay.focusSlot(slot.key)
                    showPreviewIfEnabled("直达：${livePkg ?: url.substringBefore("://")}")
                    updateNotification()
                    val baseRes = JSONObject()
                        .put("changed", true)
                        .put("url", url)
                        .put("packageName", livePkg ?: JSONObject.NULL)
                        .put("display", DisplayMode.BACKGROUND.wireValue)
                        .put("displaySlot", slot.key)
                        .put("displayId", displayId)
                    if (action.optBoolean("observeAfter", false)) {
                        waitForBackgroundUiChange(displayId, null, action.optLong("waitForChangeMs", 1500L).coerceIn(0L, 5000L))
                        mergeObserveAfterLocked(action, slot, baseRes)
                    }
                    okResult().put("result", baseRes)
                }
                FlyShellService.START_IN_USE_ON_MAIN -> errorResult(
                    action, ErrorCode.APP_IN_USE_ON_MAIN, "target app is visible on the main display",
                )
                FlyShellService.START_INSTANCE_UNAVAILABLE -> errorResult(action, ErrorCode.APP_BUSY_ON_OTHER_DISPLAY, "use a named package without another instance")
                else -> errorResult(action, ErrorCode.EXEC_FAILED, "failed to open url on background display")
            }
        } finally {
            slot.lock.unlock()
        }
    }

    private fun handleTakeFromMain(action: JSONObject, slotKey: String = ExecutionTarget.DEFAULT_SLOT): JSONObject {
        backgroundRejection(action, ActionType.APP_TAKE_FROM_MAIN, requireDisplay = false)?.let { return it }
        val slot = lockedSlot(slotKey)
            ?: return errorResult(action, ErrorCode.DISPLAY_POOL_FULL, "max ${backgroundDisplay.maxDisplays} concurrent displays reached")
        slot.lock.lock()
        try {
            val displayId = try {
                slot.display.ensureDisplay()
            } catch (_: Throwable) {
                return errorResult(action, ErrorCode.BACKGROUND_UNAVAILABLE, "trusted virtual display creation failed")
            }
            val shell = helperHub.shellOrNull()
                ?: return errorResult(action, ErrorCode.HELPER_UNAVAILABLE, "ADB shell helper disconnected")
            val pkgOut = arrayOf("")
            val code = synchronized(takeoverLock) {
                if (takeoverSlot != null) {
                    return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "a user handoff is in progress")
                }
                runCatching { shell.takeFromMainScreen(displayId, pkgOut) }.getOrDefault(FlyShellService.START_ERROR)
            }
            return when (code) {
                FlyShellService.START_OK -> {
                    val pkg = pkgOut.firstOrNull().orEmpty()
                    slot.lastPackage = pkg
                    snapshots.clear(slotTarget(slot.key))
                    touchSlotActivity(slot)
                    backgroundDisplay.focusSlot(slot.key)
                    showPreviewIfEnabled("已接手：$pkg")
                    updateNotification()
                    okResult().put(
                        "result",
                        JSONObject()
                            .put("changed", true)
                            .put("packageName", pkg)
                            .put("display", DisplayMode.BACKGROUND.wireValue)
                            .put("displaySlot", slot.key)
                            .put("displayId", displayId),
                    )
                }
                FlyShellService.START_INSTANCE_LIMIT -> errorResult(action, ErrorCode.INSTANCE_LIMIT, "two displays already use this app")
                FlyShellService.START_NOT_FOUND -> errorResult(action, ErrorCode.EXEC_FAILED, "no user app visible on main display")
                FlyShellService.START_ROUTE_UNVERIFIED -> errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "task move to background display not verified")
                else -> errorResult(action, ErrorCode.EXEC_FAILED, "failed to move main-display app to background display")
            }
        } finally {
            slot.lock.unlock()
        }
    }

    /**
     * 征求同意型主屏接管（v0.12.2）：
     * - 绝不未经用户同意强行把后台 App 弹出抢占主屏；
     * - 先发高优提醒通知 + 侧边极简浮标「⚡ 去验证 · <App>」；
     * - 用户方便时点「去验证」才将 App 切到真实主屏（彻底杜绝 FLAG_SECURE 黑屏，原生用系统输入法/短信自动填充），
     *   验证完点「✓ 交还 AI」立即收回原槽位并唤醒等待中的 Agent 自动续跑。
     */
    private fun handleHandoffToMain(action: JSONObject, slotKey: String = ExecutionTarget.DEFAULT_SLOT): JSONObject {
        val slot = lockedSlot(slotKey)
            ?: return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "no active background display for slot=$slotKey")
        slot.lock.lock()
        try {
            val displayId = slot.display.displayId ?: -1
            backgroundRejection(action, ActionType.APP_HANDOFF_TO_MAIN, requireDisplay = true, displayIdOverride = displayId)
                ?.let { return it }
            if (helperHub.shellOrNull() == null) {
                return errorResult(action, ErrorCode.HELPER_UNAVAILABLE, "ADB shell helper disconnected")
            }
            val packageName = action.optString("packageName", "").ifBlank { currentPackageOn(displayId) ?: slot.lastPackage ?: "" }
            val takeoverId = "tk-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
            val reason = action.optString("reason", "").trim()
            clearClosedTakeover()
            synchronized(takeoverLock) {
                if (activeTakeoverId != null || takeoverSlot != null) {
                    return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "another handoff is pending")
                }
                lastTakeoverSlotKey = slot.key
                takeoverSlot = slot
                activeTakeoverId = takeoverId
                activeTakeoverPackage = packageName
                activeTakeoverReason = reason
            }
            snapshots.clear(slotTarget(slot.key))
            touchSlotActivity(slot)
            backgroundDisplay.focusSlot(slot.key)
            if (::previewController.isInitialized) {
                previewController.showTakeoverRequestPill(packageName.ifBlank { "后台应用" }) {
                    Thread { runCatching { acceptTakeoverToMain(slot.key) } }.start()
                }
            }
            postTakeoverRequestNotification(slot.key, packageName, reason)
            updateNotification("等待你确认接管：${resolveAppLabel(packageName)}")
            return okResult().put(
                "result",
                JSONObject()
                    .put("changed", true)
                    .put("mode", "awaiting_user_consent")
                    .put("packageName", packageName)
                    .put("displaySlot", slot.key)
                    .put("takeoverId", takeoverId),
            )
        } finally {
            slot.lock.unlock()
        }
    }

    private fun handleWatch(
        action: JSONObject, key: String, requestId: String, socket: okhttp3.WebSocket, owner: TaskOwner,
    ): JSONObject {
        val clientId = owner.clientId
        val pkg = action.getString("packageName")
        val slot = backgroundDisplay.getSlot(key)
            ?: return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "inactive slot")
        val id = slot.display.displayId ?: return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "no display")
        val deadline = SystemClock.elapsedRealtime() + action.getInt("timeout") * 1000L
        val video = action.getString("mode") == "video"
        val policy = WatchPolicy(video)
        var seq = 0
        fun active() = requestId in watches && relay.isCurrent(socket) &&
            slot.owner == owner && !slot.routeUncertain && backgroundDisplay.getSlot(key) === slot && slot.display.displayId == id &&
            !isPaused() && !isKeyguardLocked() && activeTakeoverId == null &&
            ClientAuthPolicy.checkAuthorization(clientsStore.getClient(clientId), System.currentTimeMillis()) is ClientAuthPolicy.CheckResult.Allowed &&
            allowlist.isAllowed(pkg) && currentPackageOn(id) == pkg &&
            SafetyGatePolicy.effectiveAppRule(pkg, safetyStore.rulesSnapshot()) == SafetyGatePolicy.AppRule.NORMAL
        fun stop() = errorResult(action, ErrorCode.CANCELLED, "watch stopped")
        while (SystemClock.elapsedRealtime() < deadline && requestId in watches) {
            // Release the display between samples. A watch never refreshes its idle timer.
            slot.lock.lockInterruptibly()
            try {
                if (!active()) return stop()
                backgroundRejection(action, ActionType.UI_WATCH, true, pkg, id)?.let { return it }
                val shell = helperHub.shellOrNull() ?: return stop()
                val raw = shell.observeDisplay(id) ?: return stop()
                val tree = JSONObject(raw)
                val nodes = tree.optJSONArray("nodes") ?: return stop()
                if (tree.optString("package") != pkg || tree.optBoolean("truncated") || WatchPolicy.blocked(nodes)) return stop()
                if (policy.emit(raw.hashCode()) && socket.queueSize() < 512_000) {
                    val msg = JSONObject().put("type", "watch").put("request_id", requestId)
                        .put("seq", ++seq).put("displayId", id).put("nodeCount", tree.optInt("nodeCount"))
                    if (video) {
                        val shot = slot.display.capture(shell.getDisplayRotation(id)) as? CaptureResult.Success ?: return stop()
                        try {
                            msg.put("jpeg", encodeScreenshot(shot.bitmap, null, 720, 60).getString("base64"))
                        } finally {
                            shot.bitmap.recycle()
                        }
                    }
                    if (!active()) return stop()
                    if (SystemClock.elapsedRealtime() >= deadline) break
                    if (!socket.send(msg.toString())) return stop()
                }
            } finally {
                slot.lock.unlock()
            }
            Thread.sleep(maxOf(policy.delayMs, heat.mode.minWatchMs))
        }
        return okResult().put("result", JSONObject().put("samples", seq))
    }

    private fun handleBackgroundObserve(
        action: JSONObject,
        slotKey: String = ExecutionTarget.DEFAULT_SLOT,
    ): JSONObject {
        val slot = lockedSlot(slotKey)
            ?: return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "no active background display for slot=$slotKey")
        slot.lock.lock()
        try {
            return handleBackgroundObserveLocked(action, slot)
        } finally {
            slot.lock.unlock()
        }
    }

    private fun handleBackgroundObserveLocked(action: JSONObject, slot: BackgroundDisplayPool.Slot): JSONObject {
        val displayId = slot.display.displayId ?: -1
        backgroundRejection(action, ActionType.UI_OBSERVE, requireDisplay = true, displayIdOverride = displayId)?.let { return it }
        val shell = helperHub.shellOrNull()
            ?: return errorResult(action, ErrorCode.HELPER_UNAVAILABLE, "ADB shell helper disconnected")
        val currentPkg = currentPackageOn(displayId) ?: ""
        if (currentPkg.isNotBlank()) {
            backgroundRejection(
                action,
                ActionType.UI_OBSERVE,
                requireDisplay = true,
                targetPackage = currentPkg,
                displayIdOverride = displayId,
            )?.let { return it }
            if (!allowlist.isAllowed(currentPkg)) {
                return errorResult(action, ErrorCode.NOT_ALLOWED, "package not allowlisted: $currentPkg")
            }
        }

        touchSlotActivity(slot)
        val rawTree = runCatching { shell.observeDisplay(displayId) }.getOrNull()
        val treeObj = rawTree?.let { runCatching { JSONObject(it) }.getOrNull() }
        val observedPkg = treeObj?.optString("package", "")?.ifBlank { currentPkg } ?: currentPkg
        if (observedPkg.isBlank() && treeObj == null) {
            return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "background window unavailable; retry or relaunch")
        }
        if (observedPkg.isNotBlank()) {
            slot.lastPackage = observedPkg
            backgroundRejection(
                action,
                ActionType.UI_OBSERVE,
                requireDisplay = true,
                targetPackage = observedPkg,
                displayIdOverride = displayId,
            )?.let { return it }
            if (!allowlist.isAllowed(observedPkg)) {
                return errorResult(action, ErrorCode.NOT_ALLOWED, "package not allowlisted: $observedPkg")
            }
        }
        if (slot.display.displayId != displayId) {
            return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "background display changed during observation; retry")
        }

        val rawNodes = treeObj?.optJSONArray("nodes") ?: JSONArray()
        val prunedMode = action.optBoolean("pruned", false)
        val prunedNodes = pruneUiNodes(rawNodes)
        val outNodes = if (prunedMode) prunedNodes else rawNodes
        val elements = extractInteractiveElements(rawNodes, slot.display.width, slot.display.height)
        val sparseTree = prunedNodes.length() < 4 && elements.length() < 2

        val rotation = runCatching { shell.getDisplayRotation(displayId) }.getOrDefault(DisplayOrientationPolicy.ROTATION_0)
        val snapshotId = "snap-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16)
        val result = JSONObject()
            .put("snapshotId", snapshotId)
            .put("watchAvailable", true)
            .put("verifiedBatchVersion", if (rawNodes.length() == 1 && treeObj?.optBoolean("truncated") == false) 1 else 0)
            .put("package", observedPkg)
            .put("display", DisplayMode.BACKGROUND.wireValue)
            .put("displaySlot", slot.key)
            .put("displayId", displayId)
            .put("displayWidth", slot.display.width)
            .put("displayHeight", slot.display.height)
            .put("rotation", rotation)
            .put("nodes", outNodes)
            .put("elements", elements)
            .put("pruned", prunedMode)
            .put("nodeCount", treeObj?.optInt("nodeCount", 0) ?: 0)
            .put("truncated", treeObj?.optBoolean("truncated", false) ?: false)
            .put("treeAvailable", treeObj != null)

        val includeScreenshot = action.optBoolean("includeScreenshot", true)
        val autoVisionFallback = !includeScreenshot && action.optBoolean("autoVisionFallback", true) && sparseTree
        if (includeScreenshot || autoVisionFallback) {
            val cropObj = action.optJSONObject("crop")
            val maxDim = action.optInt("maxDimension", if (cropObj != null) 0 else 1280)
            val quality = action.optInt("quality", if (cropObj != null) 85 else 72).coerceIn(30, 95)
            when (val shot = slot.display.capture(rotation)) {
                is CaptureResult.Success -> {
                    try {
                        result.put("screenshot", encodeScreenshot(shot.bitmap, cropObj, maxDim, quality))
                        if (autoVisionFallback) result.put("visionFallback", true)
                    } finally {
                        shot.bitmap.recycle()
                    }
                }
                CaptureResult.FlagSecure -> putScreenshotFailure(result, "flag_secure")
                CaptureResult.Unsupported -> putScreenshotFailure(result, "unsupported")
                CaptureResult.Failed -> putScreenshotFailure(result, "capture_failed")
            }
        }

        snapshots.put(slotTarget(slot.key), snapshotId, displayId)
        if (observedPkg.isNotBlank()) showPreviewIfEnabled("后台运行：$observedPkg")
        return okResult().put("result", result)
    }

    private fun handleVerifiedBatch(
        action: JSONObject, key: String, clientId: String, socket: okhttp3.WebSocket,
    ): JSONObject {
        val steps = VerifiedBatch.parse(action)
            ?: return errorResult(action, ErrorCode.INVALID_ACTION, "invalid verified route")
        val slot = lockedSlot(key)
            ?: return errorResult(action, ErrorCode.STALE_REF, "no active display")
        val pkg = action.getString("guardPackage")
        val id = action.getInt("guardDisplayId")
        val target = slotTarget(key)
        val started = SystemClock.elapsedRealtime()
        val deadline = started + minOf(30000L, action.getLong("timeout") * 1000L)
        slot.lock.lockInterruptibly()
        try {
            if (slot.display.displayId != id || snapshots.currentId(target, id) != action.getString("snapshotId")) {
                return errorResult(action, ErrorCode.STALE_REF, "stale route snapshot")
            }
            fun active() = relay.isCurrent(socket) && backgroundDisplay.getSlot(key) === slot &&
                slot.display.displayId == id && !isKeyguardLocked() && !isPaused() && activeTakeoverId == null &&
                ClientAuthPolicy.checkAuthorization(clientsStore.getClient(clientId), System.currentTimeMillis()) is ClientAuthPolicy.CheckResult.Allowed &&
                allowlist.isAllowed(pkg) && SafetyGatePolicy.effectiveAppRule(pkg, safetyStore.rulesSnapshot()) == SafetyGatePolicy.AppRule.NORMAL &&
                currentPackageOn(id) == pkg && SystemClock.elapsedRealtime() < deadline
            val executor = slotExecutor(slot)
            var before: String? = null
            val outcome = VerifiedBatch.execute(steps, { SystemClock.elapsedRealtime() }, { Thread.sleep(heat.mode.pollMs) },
                inspect = inspect@{ step, last ->
                    if (!active()) return@inspect VerifiedBatch.Match(stop = "route_interrupted")
                    diagnostics.treePolls.incrementAndGet()
                    val raw = helperHub.shellOrNull()?.observeDisplay(id)
                        ?: return@inspect VerifiedBatch.Match(stop = "visual_review_required")
                    val tree = JSONObject(raw)
                    before = "$pkg#${tree.optInt("nodeCount")}#${raw.length}"
                    VerifiedBatch.match(tree, pkg, slot.display.width, slot.display.height, step, action.getString("routeGoal"), last)
                },
                tap = tap@{ point ->
                    if (backgroundRejection(action, ActionType.UI_TAP, true, pkg, id) != null || !active()) return@tap false
                    snapshots.clear(target)
                    touchSlotActivity(slot)
                    executor.tap(point.x.toFloat(), point.y.toFloat()) is ExecuteResult.Completed
                },
            )
            val result = JSONObject().put("verifiedBatch", 1).put("displaySlot", key).put("displayId", id)
                .put("totalSteps", steps.size).put("completedSteps", outcome.completed)
            if (outcome.stop != null) {
                result.put("failedStepIndex", outcome.completed).put("batchStop", outcome.stop)
            } else {
                waitForBackgroundUiChange(id, before, 1000L)
                if (active()) {
                    val obs = handleBackgroundObserveLocked(JSONObject().put("includeScreenshot", false)
                        .put("autoVisionFallback", false).put("pruned", true), slot).optJSONObject("result")
                    if (obs != null && obs.optString("package") == pkg && obs.optInt("displayId") == id) {
                        for (k in obs.keys()) result.put(k, obs.get(k))
                    }
                }
                if (!result.has("snapshotId")) result.put("batchStop", "route_interrupted")
            }
            result.put("elapsedMs", SystemClock.elapsedRealtime() - started)
            return okResult().put("result", result)
        } finally {
            slot.lock.unlock()
        }
    }

    /**
     * 本地连续执行 1..8 步后台动作链，每步智能轮询等待界面就绪（替代盲目 sleep），
     * 并在结束后直接附带一次无截图 observe，把多轮大模型往返压成单次请求。
     */
    private fun handleBackgroundBatch(action: JSONObject, slotKey: String = ExecutionTarget.DEFAULT_SLOT): JSONObject {
        val steps = action.optJSONArray("steps")
            ?: return errorResult(action, ErrorCode.INVALID_ACTION, "ui.batch requires steps array")
        val slot = lockedSlot(slotKey)
            ?: return errorResult(action, ErrorCode.DISPLAY_POOL_FULL, "max ${backgroundDisplay.maxDisplays} concurrent displays reached")
        slot.lock.lock()
        try {
            val executor = slotExecutor(slot)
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

                val beforeSig = if (waitChangeMs > 0L) backgroundTreeSignature(slot.display.displayId) else null
                val stepOk = when (stepType) {
                    ActionType.APP_LAUNCH -> {
                        val pkg = step.optString("packageName", "")
                        val launchRes = handleBackgroundLaunch(action, pkg, slotKey)
                        if (slot.routeUncertain || (i == 0 && launchRes.optString("status") != "ok")) return launchRes
                        launchRes.optString("status") == "ok"
                    }
                    ActionType.APP_OPEN_URL -> {
                        val url = step.optString("url", "")
                        val pkg = step.optString("packageName", "")
                        val openRes = handleBackgroundOpenUrl(action, url, pkg, slotKey)
                        if (i == 0 && openRes.optString("status") != "ok") return openRes
                        openRes.optString("status") == "ok"
                    }
                    ActionType.UI_TAP -> {
                        if (step.has("x") && step.has("y")) {
                            val x = step.optDouble("x", -1.0).toFloat()
                            val y = step.optDouble("y", -1.0).toFloat()
                            executor.tap(x, y) is ExecuteResult.Completed
                        } else {
                            val waitNodeMs = step.optLong("waitForNodeMs", 1800L).coerceIn(0L, 5000L)
                            val pt = findNodeCenterWithWait(
                                displayId = slot.display.displayId,
                                matchText = step.optString("matchText", ""),
                                matchDesc = step.optString("matchDesc", ""),
                                matchViewId = step.optString("matchViewId", ""),
                                timeoutMs = waitNodeMs,
                            )
                            if (pt != null) {
                                executor.tap(pt.first, pt.second) is ExecuteResult.Completed
                            } else {
                                false
                            }
                        }
                    }
                    ActionType.UI_DOUBLE_TAP -> {
                        val x = step.optDouble("x", -1.0).toFloat()
                        val y = step.optDouble("y", -1.0).toFloat()
                        x >= 0f && y >= 0f && executor.doubleTap(x, y) is ExecuteResult.Completed
                    }
                    ActionType.UI_INPUT -> {
                        val clear = step.optBoolean("clear", false)
                        val text = step.optString("text", "")
                        val submit = step.optBoolean("submit", false)
                        val clearOk = !clear || executor.inputText("") != InputResult.Rejected
                        val inputOk = clearOk && ((clear && text.isEmpty()) || executor.inputText(text) != InputResult.Rejected)
                        if (inputOk && submit) executor.key(MutatingActionHandler.KEYCODE_ENTER) is ExecuteResult.Completed
                        else inputOk
                    }
                    ActionType.UI_KEY -> {
                        val code = MutatingActionHandler.resolveKeyCode(step)
                        code > 0 && executor.key(code) is ExecuteResult.Completed
                    }
                    ActionType.UI_WAIT_FOR -> {
                        val waitMs = step.optLong("timeoutMs", 4000L).coerceIn(200L, 15000L)
                        findNodeCenterWithWait(
                            displayId = slot.display.displayId,
                            matchText = step.optString("matchText", ""),
                            matchDesc = step.optString("matchDesc", ""),
                            matchViewId = step.optString("matchViewId", ""),
                            timeoutMs = waitMs,
                        ) != null
                    }
                    ActionType.UI_SCROLL_TO -> {
                        val foundPt = scrollToNodeLocked(
                            slot = slot,
                            executor = executor,
                            matchText = step.optString("matchText", ""),
                            matchDesc = step.optString("matchDesc", ""),
                            matchViewId = step.optString("matchViewId", ""),
                            direction = step.optString("direction", "down"),
                            maxSwipes = step.optInt("maxSwipes", 6).coerceIn(1, 12),
                        ).first
                        foundPt != null
                    }
                    ActionType.UI_SWIPE -> {
                        executor.swipe(
                            step.optDouble("startX", 0.0).toFloat(),
                            step.optDouble("startY", 0.0).toFloat(),
                            step.optDouble("endX", 0.0).toFloat(),
                            step.optDouble("endY", 0.0).toFloat(),
                            step.optLong("durationMs", 300L),
                        ) is ExecuteResult.Completed
                    }
                    ActionType.UI_BACK -> executor.back() is ExecuteResult.Completed
                    else -> false
                }

                if (!stepOk) {
                    if (optional && stepType != ActionType.APP_LAUNCH && stepType != ActionType.APP_OPEN_URL) continue
                    failedStepIndex = i
                    failedReason = "batch step $i ($stepType) failed"
                    break
                }
                completed++
                touchSlotActivity(slot)
                if (waitChangeMs > 0L) {
                    waitForBackgroundUiChange(slot.display.displayId, beforeSig, waitChangeMs)
                }
            }

            val observeAfter = action.optBoolean("observeAfter", true)
            val observeObj = if (observeAfter && slot.display.displayId != null) {
                val obsAction = JSONObject()
                    .put("type", ActionType.UI_OBSERVE)
                    .put("actionId", "${action.optString("actionId")}-obs")
                    .put("sessionId", action.optString("sessionId"))
                    .put("displaySlot", slot.key)
                    .put("timeout", 10)
                    .put("includeScreenshot", false)
                handleBackgroundObserveLocked(obsAction, slot)
            } else {
                null
            }

            val baseResult = observeObj?.optJSONObject("result") ?: JSONObject()
            baseResult.put("displaySlot", slot.key)
            baseResult.put("completedSteps", completed)
            baseResult.put("totalSteps", steps.length())
            baseResult.put("elapsedMs", System.currentTimeMillis() - startedAt)
            if (failedStepIndex >= 0) {
                baseResult.put("failedStepIndex", failedStepIndex)
                baseResult.put("failedReason", failedReason)
            }
            return okResult().put("result", baseResult)
        } finally {
            slot.lock.unlock()
        }
    }

    private fun backgroundTreeSignature(displayId: Int?, inspect: ((JSONObject?) -> Boolean)? = null): String? {
        if (displayId == null) return null
        diagnostics.treePolls.incrementAndGet()
        val raw = runCatching { helperHub.shellOrNull()?.observeDisplay(displayId) }.getOrNull()
        val obj = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (inspect?.invoke(obj) == true || obj == null || raw == null) return null // Ignore the pre-tap frame.
        val pkg = obj.optString("package", "")
        val count = obj.optInt("nodeCount", 0)
        return "$pkg#$count#${raw.length}"
    }

    private fun waitForBackgroundUiChange(
        displayId: Int?, beforeSig: String?, maxWaitMs: Long, inspect: ((JSONObject?) -> Boolean)? = null,
    ) {
        if (displayId == null || maxWaitMs <= 0) return
        val deadline = SystemClock.elapsedRealtime() + maxWaitMs
        var previous: String? = null
        var unchanged = 0
        Thread.sleep(minOf(140L, maxWaitMs))
        while (SystemClock.elapsedRealtime() < deadline) {
            val cur = backgroundTreeSignature(displayId, inspect)
            if (cur != null && cur != beforeSig && cur == previous &&
                (cur.split('#').getOrNull(1)?.toIntOrNull() ?: 0) >= 8) return
            unchanged = if (cur == previous) unchanged + 1 else 0
            previous = cur
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return
            Thread.sleep(minOf(remaining, heat.mode.pollDelay(unchanged)))
        }
    }

    private fun findNodeCenterWithWait(
        displayId: Int?,
        matchText: String,
        matchDesc: String,
        matchViewId: String,
        timeoutMs: Long,
    ): Pair<Float, Float>? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var misses = 0
        while (true) {
            val pt = findNodeCenterOnce(displayId, matchText, matchDesc, matchViewId)
            if (pt != null) return pt
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return null
            Thread.sleep(minOf(remaining, heat.mode.pollDelay(misses++)))
        }
    }

    private fun findNodeCenterOnce(
        displayId: Int?,
        matchText: String,
        matchDesc: String,
        matchViewId: String,
    ): Pair<Float, Float>? {
        if (displayId == null) return null
        val shell = helperHub.shellOrNull() ?: return null
        diagnostics.treePolls.incrementAndGet()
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

    private fun handleBackgroundWaitFor(
        action: JSONObject,
        slotKey: String = ExecutionTarget.DEFAULT_SLOT,
    ): JSONObject {
        val slot = lockedSlot(slotKey)
            ?: return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "no active background display for slot=$slotKey")
        slot.lock.lock()
        try {
            val displayId = slot.display.displayId ?: -1
            backgroundRejection(action, ActionType.UI_WAIT_FOR, requireDisplay = true, displayIdOverride = displayId)
                ?.let { return it }
            touchSlotActivity(slot)
            val startedAt = System.currentTimeMillis()
            val timeoutMs = action.optLong("timeoutMs", 5000L).coerceIn(200L, 15000L)
            val pt = findNodeCenterWithWait(
                displayId = displayId,
                matchText = action.optString("matchText", ""),
                matchDesc = action.optString("matchDesc", ""),
                matchViewId = action.optString("matchViewId", ""),
                timeoutMs = timeoutMs,
            )
            val res = JSONObject()
                .put("found", pt != null)
                .put("elapsedMs", System.currentTimeMillis() - startedAt)
                .put("displaySlot", slot.key)
            if (pt != null) {
                res.put("x", pt.first.toInt()).put("y", pt.second.toInt())
            }
            if (action.optBoolean("observeAfter", true)) {
                mergeObserveAfterLocked(action, slot, res)
            }
            return okResult().put("result", res)
        } finally {
            slot.lock.unlock()
        }
    }

    private fun handleBackgroundScrollTo(
        action: JSONObject,
        slotKey: String = ExecutionTarget.DEFAULT_SLOT,
    ): JSONObject {
        val slot = lockedSlot(slotKey)
            ?: return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "no active background display for slot=$slotKey")
        slot.lock.lock()
        try {
            val displayId = slot.display.displayId ?: -1
            backgroundRejection(action, ActionType.UI_SCROLL_TO, requireDisplay = true, displayIdOverride = displayId)
                ?.let { return it }
            touchSlotActivity(slot)
            val startedAt = System.currentTimeMillis()
            val maxSwipes = action.optInt("maxSwipes", 6).coerceIn(1, 12)
            val direction = action.optString("direction", "down").lowercase()
            val (pt, swipes, reachedEnd) = scrollToNodeLocked(
                slot = slot,
                executor = slotExecutor(slot),
                matchText = action.optString("matchText", ""),
                matchDesc = action.optString("matchDesc", ""),
                matchViewId = action.optString("matchViewId", ""),
                direction = direction,
                maxSwipes = maxSwipes,
            )
            val res = JSONObject()
                .put("found", pt != null)
                .put("swipes", swipes)
                .put("reachedEnd", reachedEnd)
                .put("elapsedMs", System.currentTimeMillis() - startedAt)
                .put("displaySlot", slot.key)
            if (pt != null) {
                res.put("x", pt.first.toInt()).put("y", pt.second.toInt())
            }
            if (action.optBoolean("observeAfter", true)) {
                mergeObserveAfterLocked(action, slot, res)
            }
            return okResult().put("result", res)
        } finally {
            slot.lock.unlock()
        }
    }

    private fun scrollToNodeLocked(
        slot: BackgroundDisplayPool.Slot,
        executor: ActionExecutor,
        matchText: String,
        matchDesc: String,
        matchViewId: String,
        direction: String,
        maxSwipes: Int,
    ): Triple<Pair<Float, Float>?, Int, Boolean> {
        val displayId = slot.display.displayId ?: return Triple(null, 0, false)
        findNodeCenterOnce(displayId, matchText, matchDesc, matchViewId)?.let {
            return Triple(it, 0, false)
        }
        val w = slot.display.width.takeIf { it > 0 } ?: 1080
        val h = slot.display.height.takeIf { it > 0 } ?: 2400
        val (sx, sy, ex, ey) = when (direction) {
            "up" -> listOf(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.78f)
            "left" -> listOf(w * 0.20f, h * 0.5f, w * 0.80f, h * 0.5f)
            "right" -> listOf(w * 0.80f, h * 0.5f, w * 0.20f, h * 0.5f)
            else -> listOf(w * 0.5f, h * 0.78f, w * 0.5f, h * 0.28f)
        }
        var swipes = 0
        var reachedEnd = false
        for (i in 0 until maxSwipes) {
            val beforeSig = backgroundTreeSignature(displayId)
            val ok = executor.swipe(sx, sy, ex, ey, 350L) is ExecuteResult.Completed
            if (!ok) break
            swipes += 1
            touchSlotActivity(slot)
            waitForBackgroundUiChange(displayId, beforeSig, 900L)
            findNodeCenterOnce(displayId, matchText, matchDesc, matchViewId)?.let {
                return Triple(it, swipes, false)
            }
            val afterSig = backgroundTreeSignature(displayId)
            if (beforeSig != null && afterSig == beforeSig) {
                reachedEnd = true
                break
            }
        }
        return Triple(null, swipes, reachedEnd)
    }

    private fun handleBackgroundMutating(
        action: JSONObject,
        type: String,
        slotKey: String = ExecutionTarget.DEFAULT_SLOT,
    ): JSONObject {
        val slot = lockedSlot(slotKey)
            ?: return errorResult(action, ErrorCode.DISPLAY_UNAVAILABLE, "no active background display for slot=$slotKey")
        slot.lock.lock()
        try {
            val displayId = slot.display.displayId ?: -1
            val pkg = currentPackageOn(displayId) ?: ""
            backgroundRejection(action, type, requireDisplay = true, targetPackage = pkg, displayIdOverride = displayId)
                ?.let { return it }
            if (action.has("guardPackage") && pkg != action.optString("guardPackage")) {
                return errorResult(action, ErrorCode.STALE_REF, "navigation app changed")
            }
            touchSlotActivity(slot)
            val observeAfter = action.optBoolean("observeAfter", false)
            val beforeSig = if (observeAfter) backgroundTreeSignature(displayId) else null
            val response = slotMutating(slot).handle(action, type)
            if (observeAfter && response.optString("status") == ErrorCode.OK) {
                val waitMs = action.optLong("waitForChangeMs", 1000L).coerceIn(0L, 5000L)
                if (waitMs > 0L) waitForBackgroundUiChange(displayId, beforeSig, waitMs)
                val baseRes = response.optJSONObject("result") ?: JSONObject().also { response.put("result", it) }
                mergeObserveAfterLocked(action, slot, baseRes)
            }
            return response
        } finally {
            slot.lock.unlock()
        }
    }

    private fun mergeObserveAfterLocked(
        action: JSONObject,
        slot: BackgroundDisplayPool.Slot,
        targetResult: JSONObject,
    ) {
        if (slot.display.displayId == null) return
        val obsAction = JSONObject()
            .put("type", ActionType.UI_OBSERVE)
            .put("actionId", "${action.optString("actionId")}-obs")
            .put("sessionId", action.optString("sessionId"))
            .put("displaySlot", slot.key)
            .put("timeout", 10)
            .put("includeScreenshot", false)
            .put("pruned", action.optBoolean("pruned", true))
        val obsObj = handleBackgroundObserveLocked(obsAction, slot)
        val obsRes = obsObj.optJSONObject("result") ?: return
        val keys = obsRes.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!targetResult.has(k)) {
                targetResult.put(k, obsRes.get(k))
            }
        }
    }

    private fun pruneUiNodes(nodes: JSONArray): JSONArray {
        val out = JSONArray()
        fun walk(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val node = arr.optJSONObject(i) ?: continue
                val text = node.optString("text", "")
                val desc = node.optString("contentDescription", "")
                val hint = node.optString("hint", "")
                val viewId = node.optString("viewId", "")
                val useful = text.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() || viewId.isNotEmpty() ||
                    node.optBoolean("clickable", false) ||
                    node.optBoolean("editable", false) ||
                    node.optBoolean("scrollable", false) ||
                    node.optBoolean("checkable", false)
                if (useful) {
                    val copy = JSONObject()
                    if (text.isNotEmpty()) copy.put("text", text)
                    if (desc.isNotEmpty()) copy.put("contentDescription", desc)
                    if (hint.isNotEmpty()) copy.put("hint", hint)
                    if (viewId.isNotEmpty()) copy.put("viewId", viewId)
                    val cls = node.optString("className", "")
                    if (cls.isNotEmpty()) copy.put("className", cls.substringAfterLast('.'))
                    node.optJSONObject("bounds")?.let { b ->
                        copy.put("bounds", b)
                        val x1 = b.optInt("x1", 0); val y1 = b.optInt("y1", 0)
                        val x2 = b.optInt("x2", 0); val y2 = b.optInt("y2", 0)
                        if (x2 > x1 && y2 > y1) {
                            copy.put("cx", (x1 + x2) / 2).put("cy", (y1 + y2) / 2)
                        }
                    }
                    if (node.optBoolean("clickable", false)) copy.put("clickable", true)
                    if (node.optBoolean("editable", false)) copy.put("editable", true)
                    if (node.optBoolean("isPassword")) copy.put("isPassword", true)
                    if (!node.optBoolean("enabled", true)) copy.put("enabled", false)
                    if (node.optBoolean("scrollable", false)) copy.put("scrollable", true)
                    if (node.optBoolean("checkable", false)) {
                        copy.put("checkable", true)
                        copy.put("checked", node.optBoolean("checked", false))
                    }
                    if (node.optBoolean("selected", false)) copy.put("selected", true)
                    if (node.optBoolean("focused", false)) copy.put("focused", true)
                    out.put(copy)
                }
                node.optJSONArray("children")?.let { walk(it) }
            }
        }
        walk(nodes)
        return out
    }

    private fun extractInteractiveElements(nodes: JSONArray, width: Int, height: Int): JSONArray {
        val out = JSONArray()
        val seen = HashSet<Long>()
        fun walk(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                if (out.length() >= 80) return
                val node = arr.optJSONObject(i) ?: continue
                val interactive = node.optBoolean("clickable", false) ||
                    node.optBoolean("editable", false) ||
                    node.optBoolean("checkable", false)
                if (interactive) {
                    val b = node.optJSONObject("bounds")
                    if (b != null) {
                        val x1 = b.optInt("x1", 0); val y1 = b.optInt("y1", 0)
                        val x2 = b.optInt("x2", 0); val y2 = b.optInt("y2", 0)
                        if (x2 > x1 + 8 && y2 > y1 + 8) {
                            val cx = (x1 + x2) / 2
                            val cy = (y1 + y2) / 2
                            val bucket = ((cx / 16).toLong() shl 32) or ((cy / 16).toLong() and 0xFFFFFFFFL)
                            if (cx in 0 until width && cy in 0 until height && seen.add(bucket)) {
                                val label = node.optString("text", "").ifBlank {
                                    node.optString("contentDescription", "").ifBlank {
                                        node.optString("hint", "").ifBlank {
                                            node.optString("viewId", "").substringAfterLast('/')
                                        }
                                    }
                                }.take(48)
                                val el = JSONObject()
                                    .put("id", out.length() + 1)
                                    .put("cx", cx)
                                    .put("cy", cy)
                                if (label.isNotEmpty()) el.put("label", label)
                                if (node.optBoolean("editable", false)) el.put("editable", true)
                                if (node.optBoolean("isPassword")) el.put("isPassword", true)
                                if (!node.optBoolean("enabled", true)) el.put("enabled", false)
                                if (node.optBoolean("checkable", false)) el.put("checked", node.optBoolean("checked", false))
                                if (node.optBoolean("selected", false)) el.put("selected", true)
                                out.put(el)
                            }
                        }
                    }
                }
                node.optJSONArray("children")?.let { walk(it) }
            }
        }
        walk(nodes)
        return out
    }

    private fun backgroundRejection(
        action: JSONObject,
        type: String,
        requireDisplay: Boolean,
        targetPackage: String? = null,
        displayIdOverride: Int? = null,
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
            displayId = displayIdOverride ?: backgroundDisplay.displayId,
            sdkInt = Build.VERSION.SDK_INT,
            keyguardLocked = !allowWhileLockedEnabled() && isKeyguardLocked(),
            paused = isPaused(),
            targetPackage = targetPackage,
            mainVisibility = mainVisibility,
            requireDisplay = requireDisplay,
        ) ?: return null
        return errorResult(action, rejection.code, rejection.message)
    }

    private fun handleDeviceDiagnostics(action: JSONObject): JSONObject {
        val sampleLimit = action.optInt("samples", 60).coerceIn(1, 120)
        val eventLimit = action.optInt("events", 60).coerceIn(1, 80)
        val includeSystem = action.optBoolean("includeSystem", true)

        val latest = readThermalSampleInput()
        val versionName = runCatching { packageManager.getPackageInfo(packageName, 0).versionName ?: "" }.getOrDefault("")
        val nowObj = JSONObject()
            .put("ts", latest.tsMs)
            .put("uptimeMs", latest.uptimeMs)
            .put("appPid", Process.myPid())
            .put("appCpuMs", latest.appCpuMs)
            .put("versionName", versionName)
            .put("heatMode", latest.heatMode)
            .put("activeDisplays", latest.activeDisplays)
            .put("displayPackages", latest.displayPackages)
            .put("wakeLockHeld", latest.wakeLockHeld)
            .put("relayConnected", latest.relayConnected)
            .put("helperReady", latest.helperReady)
        if (latest.batteryTempC != null) nowObj.put("batteryTempC", latest.batteryTempC)
        if (latest.batteryLevel != null) nowObj.put("batteryLevel", latest.batteryLevel)
        if (latest.batteryCharging != null) nowObj.put("batteryCharging", latest.batteryCharging)
        if (latest.thermalStatus != null) nowObj.put("thermalStatus", latest.thermalStatus)
        if (latest.screenOn != null) nowObj.put("screenOn", latest.screenOn)

        val payload = JSONObject()
            .put("now", nowObj)
            .put("totals", diagnostics.totalsJson())
            .put("appTopThreads", ThermalDiagnostics.collectSelfTopThreads(12))
            .put("timeline", diagnostics.exportSamples(sampleLimit))
            .put("events", diagnostics.exportEvents(eventLimit))

        if (includeSystem) {
            val sysRaw = runCatching { helperHub.shellOrNull()?.collectDiagnostics() }.getOrNull()
            if (!sysRaw.isNullOrBlank()) {
                runCatching { payload.put("system", JSONObject(sysRaw)) }
            }
        }
        return okResult().put("result", payload)
    }

    // Reuse the diagnostic sampler. Admission checks after a long idle need fresh data,
    // but simultaneous launches and status queries should share the same reading.
    private fun currentHeatMode(): HeatMode = synchronized(sampleLock) {
        if (SystemClock.elapsedRealtime() - lastHeatCheckMs >= 5000L) readThermalSampleInput()
        heat.mode
    }

    private fun readThermalSampleInput(): ThermalDiagnostics.SampleInput = synchronized(sampleLock) {
        val batt = runCatching { registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val tempTenths = batt?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val tempC = if (tempTenths != null && tempTenths != Int.MIN_VALUE) tempTenths / 10.0 else null
        val level = batt?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)?.takeIf { it >= 0 }
        val status = batt?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status?.let {
            it == BatteryManager.BATTERY_STATUS_CHARGING || it == BatteryManager.BATTERY_STATUS_FULL
        }
        val pm = getSystemService(PowerManager::class.java)
        val thermalStatus = runCatching { pm?.currentThermalStatus }.getOrNull()
        val previous = heat.mode
        val mode = heat.update(tempC, thermalStatus)
        lastHeatCheckMs = SystemClock.elapsedRealtime()
        if (mode != previous) diagnostics.recordEvent(System.currentTimeMillis(), "heat_mode", mode.wire)
        val screenOn = runCatching { pm?.isInteractive }.getOrNull()
        val activeSlots = if (::backgroundDisplay.isInitialized) backgroundDisplay.activeSlots() else emptyList()
        val pkgs = activeSlots.mapNotNull { it.lastPackage?.takeIf { p -> p.isNotBlank() } }.joinToString(",")
        ThermalDiagnostics.SampleInput(
            heatMode = mode.wire,
            tsMs = System.currentTimeMillis(),
            uptimeMs = SystemClock.elapsedRealtime(),
            appCpuMs = Process.getElapsedCpuTime(),
            batteryTempC = tempC,
            batteryLevel = level,
            batteryCharging = charging,
            thermalStatus = thermalStatus,
            screenOn = screenOn,
            activeDisplays = activeSlots.size,
            displayPackages = pkgs,
            wakeLockHeld = activeTaskWakeLock?.isHeld == true,
            relayConnected = ::relay.isInitialized && relay.connected,
            helperReady = ::helperHub.isInitialized && helperHub.ready,
        )
    }

    private fun recordThermalSample() {
        runCatching { diagnostics.recordSample(readThermalSampleInput()) }
    }

    private fun checkIdleDisplayTeardown() {
        val released = backgroundDisplay.releaseIdleSlots(
            SystemClock.elapsedRealtime(),
            IdleDisplayPolicy.DEFAULT_IDLE_TIMEOUT_MS,
        )
        if (released.isNotEmpty()) {
            clearClosedTakeover()
            diagnostics.recordEvent(System.currentTimeMillis(), "idle_teardown", released.joinToString(","))
            for (slotKey in released) {
                snapshots.clear(slotTarget(slotKey))
                if (::safetyStore.isInitialized) safetyStore.clearSlotSessionAllows(slotKey)
            }
            syncPreviewUi()
            updateNotification(if (backgroundDisplay.activeCount() == 0) "空闲超时已自动销毁后台屏" else null)
        }
        // 即使尚未达到 3 分钟销毁线，超过 60 秒无动作也会及时释放 WakeLock，避免空闲期持续耗电发热。
        syncActiveTaskWakeLock()
        idleWatchTicks += 1L
        if (idleWatchTicks % 2L == 0L) {
            recordThermalSample()
        }
    }

    private fun touchSlotActivity(slot: BackgroundDisplayPool.Slot) {
        val now = SystemClock.elapsedRealtime()
        slot.lastActivityMs = now
        lastDisplayActivityMs = now
        if (slot.key == backgroundDisplay.focusedSlotKey && ::previewController.isInitialized) {
            previewController.notifyActivity()
        }
        syncActiveTaskWakeLock()
    }

    @Suppress("DEPRECATION")
    @Synchronized
    private fun syncActiveTaskWakeLock() {
        val nowMs = SystemClock.elapsedRealtime()
        val hasActive = ::backgroundDisplay.isInitialized && backgroundDisplay.activeCount() > 0
        val shouldHold = IdleDisplayPolicy.shouldHoldWakeLock(
            hasActiveDisplay = hasActive,
            isPaused = isPaused(),
            lastActivityAtMs = lastDisplayActivityMs,
            nowMs = nowMs,
        )
        val pm = getSystemService(PowerManager::class.java)
        if (shouldHold) {
            val wl = activeTaskWakeLock ?: runCatching {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tianshangfei:active-task")
                    ?.apply { setReferenceCounted(false) }
            }.getOrNull()?.also { activeTaskWakeLock = it }
            runCatching { wl?.acquire(IdleDisplayPolicy.ACTIVE_WAKELOCK_WINDOW_MS) }
        } else {
            releaseActiveTaskWakeLock()
            return
        }

        val screenInteractive = runCatching { pm?.isInteractive == true }.getOrDefault(false)
        val shouldKeepScreen = IdleDisplayPolicy.shouldKeepScreenOn(
            enabled = keepScreenOnActiveEnabled(),
            hasActiveDisplay = hasActive,
            isPaused = isPaused(),
            screenInteractive = screenInteractive,
            lastActivityAtMs = lastDisplayActivityMs,
            nowMs = nowMs,
        )
        if (shouldKeepScreen) {
            // 不带 ACQUIRE_CAUSES_WAKEUP：绝不主动唤醒已黑屏手机，仅在任务活跃且亮屏期间防止自动息屏（允许屏幕变暗省电）。
            val swl = activeScreenWakeLock ?: runCatching {
                pm?.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "tianshangfei:active-screen")
                    ?.apply { setReferenceCounted(false) }
            }.getOrNull()?.also { activeScreenWakeLock = it }
            runCatching { swl?.acquire(IdleDisplayPolicy.ACTIVE_WAKELOCK_WINDOW_MS) }
            if (::previewController.isInitialized) {
                previewController.setKeepScreenOn(true)
            }
        } else {
            releaseActiveScreenWakeLock()
        }
    }

    @Synchronized
    private fun releaseActiveScreenWakeLock() {
        runCatching {
            if (activeScreenWakeLock?.isHeld == true) activeScreenWakeLock?.release()
        }
        activeScreenWakeLock = null
        if (::previewController.isInitialized) {
            previewController.setKeepScreenOn(false)
        }
    }

    @Synchronized
    private fun releaseActiveTaskWakeLock() {
        releaseActiveScreenWakeLock()
        runCatching {
            if (activeTaskWakeLock?.isHeld == true) activeTaskWakeLock?.release()
        }
        activeTaskWakeLock = null
    }

    private fun registerScreenOffWatch() {
        if (screenOffReceiverRegistered) return
        runCatching {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOffReceiver, filter)
            }
            screenOffReceiverRegistered = true
        }
    }

    private fun unregisterScreenOffWatch() {
        if (!screenOffReceiverRegistered) return
        runCatching { unregisterReceiver(screenOffReceiver) }
        screenOffReceiverRegistered = false
    }

    private fun currentPackageOn(displayId: Int?): String? {
        if (displayId == null || displayId <= 0) return null
        return runCatching { helperHub.shellOrNull()?.currentPackageOnDisplay(displayId) }.getOrNull()
    }

    private fun currentBackgroundPackage(): String? = currentPackageOn(backgroundDisplay.displayId)

    private fun showPreviewIfEnabled(fallbackLabel: String) {
        if (!floatingPreviewEnabled() || !::previewController.isInitialized) return
        val info = backgroundDisplay.focusedSlotInfo() ?: return
        val livePkg = currentPackageOn(info.displayId) ?: info.lastPackage
        val label = livePkg?.takeIf { it.isNotBlank() } ?: fallbackLabel
        previewController.show(label, info.index, info.activeCount)
    }

    private fun syncPreviewUi() {
        if (!::previewController.isInitialized) return
        val info = backgroundDisplay.focusedSlotInfo()
        if (info == null || !floatingPreviewEnabled()) {
            previewController.hide()
            return
        }
        val livePkg = currentPackageOn(info.displayId) ?: info.lastPackage ?: "后台虚拟屏"
        previewController.show(livePkg, info.index, info.activeCount)
        backgroundDisplay.requestFocusedPreviewRefresh()
    }

    private fun cyclePreviewSlotFromUi() {
        backgroundDisplay.cycleFocusedSlot() ?: return
        syncPreviewUi()
    }

    private fun closeFocusedSlotFromUi() {
        val info = backgroundDisplay.focusedSlotInfo()
        if (info == null || info.activeCount <= 1) {
            releaseVirtualDisplay("已手动停止后台屏")
            return
        }
        backgroundDisplay.getSlot(info.slotKey)?.let { if (it.display.displayId == info.displayId) backgroundDisplay.releaseSlot(it) }
        clearClosedTakeover()
        snapshots.clear(slotTarget(info.slotKey))
        if (::safetyStore.isInitialized) safetyStore.clearSlotSessionAllows(info.slotKey)
        syncPreviewUi()
        syncActiveTaskWakeLock()
        updateNotification()
    }

    private fun handoffCurrentToMainFromUi() {
        val slotKey = backgroundDisplay.focusedSlotKey ?: ExecutionTarget.DEFAULT_SLOT
        acceptTakeoverToMain(slotKey)
    }

    /** 仅在用户主动点击「⚡ 去验证」浮标/通知或画中画「⤢」后，才把目标 App 切到真实主屏。 */
    fun acceptTakeoverToMain(slotKeyArg: String? = null) {
        val slotKey = slotKeyArg?.takeIf { it.isNotBlank() } ?: lastTakeoverSlotKey.ifBlank { ExecutionTarget.DEFAULT_SLOT }
        val slot = backgroundDisplay.getSlot(slotKey) ?: return
        val pkg = slot.lock.withLock {
            synchronized(takeoverLock) {
                if (backgroundDisplay.getSlot(slotKey) !== slot || (takeoverSlot != null && takeoverSlot !== slot)) return
                val id = slot.display.displayId ?: return
                val app = currentPackageOn(id) ?: slot.lastPackage ?: activeTakeoverPackage
                if (runCatching { helperHub.shellOrNull()?.handoffToMainScreen(id, app) }.getOrNull() != FlyShellService.START_OK) return
                lastTakeoverSlotKey = slotKey
                takeoverSlot = slot
                slot.handedOff = true
                slot.display.release()
                snapshots.clear(slotTarget(slotKey))
                app
            }
        }
        syncActiveTaskWakeLock()
        postTakeoverActiveNotification(pkg)
        updateNotification("主屏验证中：${resolveAppLabel(pkg)}")
        if (::previewController.isInitialized) {
            previewController.showTakeoverPill(pkg.ifBlank { "后台应用" })
        }
    }

    fun returnTakeoverFromNotification() {
        returnFromTakeoverToBackgroundFromUi()
    }

    private fun resolveAppLabel(pkg: String): String {
        if (pkg.isBlank()) return "后台应用"
        if ('.' in pkg) {
            runCatching {
                val info = packageManager.getApplicationInfo(pkg, 0)
                val label = packageManager.getApplicationLabel(info).toString().trim()
                if (label.isNotBlank()) return label
            }
        }
        return pkg
    }

    private fun returnFromTakeoverToBackgroundFromUi() {
        val shell = helperHub.shellOrNull()
        if (shell == null) {
            if (::previewController.isInitialized) previewController.hide()
            return
        }
        val slot = takeoverSlot ?: return
        slot.lock.withLock {
            if (backgroundDisplay.getSlot(slot.key) !== slot || !slot.handedOff) return
            val displayId = runCatching { slot.display.ensureDisplay() }.getOrNull() ?: return
            returnToSlot(shell, slot, displayId)
        }
    }

    private fun returnToSlot(
        shell: com.tianshangfei.mobileuse.background.IFlyShell, slot: BackgroundDisplayPool.Slot, displayId: Int,
    ) {
        val pkgOut = arrayOfNulls<String>(1)
        val code = runCatching { shell.takeFromMainScreen(displayId, pkgOut) }.getOrDefault(FlyShellService.START_ERROR)
        if (code == FlyShellService.START_OK) {
            val pkg = pkgOut.firstOrNull().orEmpty()
            slot.lastPackage = pkg
            snapshots.clear(slotTarget(slot.key))
            touchSlotActivity(slot)
            backgroundDisplay.focusSlot(slot.key)
            slot.handedOff = false
            takeoverSlot = null
            val returnedId = activeTakeoverId
            if (returnedId != null) {
                lastReturnedTakeoverId = returnedId
                lastReturnedTakeoverSlot = slot.key
                activeTakeoverId = null
            }
            cancelTakeoverNotification()
            if (floatingPreviewEnabled()) {
                showPreviewIfEnabled(pkg.ifBlank { "后台虚拟屏" })
            } else if (::previewController.isInitialized) {
                previewController.hide()
            }
            updateNotification()
        } else {
            cancelTakeoverNotification()
            backgroundDisplay.releaseSlot(slot)
            clearClosedTakeover()
            if (backgroundDisplay.activeCount() == 0 && ::previewController.isInitialized) {
                previewController.hide()
            }
            updateNotification("已退出接管")
        }
    }

    private fun clearClosedTakeover() = synchronized(takeoverLock) {
        val slot = takeoverSlot ?: return@synchronized
        if (backgroundDisplay.getSlot(slot.key) !== slot) {
            takeoverSlot = null
            activeTakeoverId = null
            cancelTakeoverNotification()
        }
    }

    fun releaseVirtualDisplay(reason: String = "") {
        if (::backgroundDisplay.isInitialized) backgroundDisplay.release()
        clearClosedTakeover()
        if (::previewController.isInitialized) previewController.hide()
        if (::safetyStore.isInitialized) safetyStore.clearAllSessionAllows()
        snapshots.clear(BACKGROUND)
        releaseActiveTaskWakeLock()
        updateNotification(reason.ifBlank { null })
    }

    /** 一键暂停让开：彻底销毁虚拟屏、还原静音、关闭 helper 与 Relay，方便使用支付宝/银行等敏感 App。 */
    fun stepAside() {
        com.tianshangfei.mobileuse.phone.AgentCalls.cancel(this)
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

    private fun encodeScreenshot(
        bitmap: Bitmap,
        crop: JSONObject? = null,
        maxDimension: Int = 1280,
        quality: Int = 72,
    ): JSONObject {
        var working = bitmap
        var ownsWorking = false
        var cropBounds: JSONObject? = null
        try {
            if (crop != null) {
                val x1 = crop.optInt("x1", 0).coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
                val y1 = crop.optInt("y1", 0).coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
                val x2 = crop.optInt("x2", bitmap.width).coerceIn(x1 + 1, bitmap.width)
                val y2 = crop.optInt("y2", bitmap.height).coerceIn(y1 + 1, bitmap.height)
                if (x2 > x1 && y2 > y1) {
                    working = Bitmap.createBitmap(bitmap, x1, y1, x2 - x1, y2 - y1)
                    ownsWorking = true
                    cropBounds = JSONObject().put("x1", x1).put("y1", y1).put("x2", x2).put("y2", y2)
                }
            }
            if (maxDimension > 0) {
                val longest = maxOf(working.width, working.height)
                if (longest > maxDimension) {
                    val scale = maxDimension.toFloat() / longest.toFloat()
                    val nw = (working.width * scale).toInt().coerceAtLeast(1)
                    val nh = (working.height * scale).toInt().coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(working, nw, nh, true)
                    if (ownsWorking && working !== bitmap) working.recycle()
                    working = scaled
                    ownsWorking = true
                }
            }
            val out = ByteArrayOutputStream()
            working.compress(Bitmap.CompressFormat.JPEG, quality, out)
            val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            val obj = JSONObject()
                .put("mimeType", "image/jpeg")
                .put("base64", b64)
                .put("width", working.width)
                .put("height", working.height)
            if (cropBounds != null) {
                obj.put("cropped", true).put("cropBounds", cropBounds)
            }
            return obj
        } finally {
            if (ownsWorking && working !== bitmap) {
                working.recycle()
            }
        }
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
        val takeoverChannel = NotificationChannel(
            TAKEOVER_CHANNEL_ID,
            "天上飞人工接管提醒",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "当 AI 遇到滑块、验证码、登录或支付需要你接管时发出高优提醒"
            enableVibration(true)
            setShowBadge(true)
        }
        nm.createNotificationChannel(takeoverChannel)
    }

    private fun postTakeoverRequestNotification(slotKey: String, packageName: String, reason: String) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            val appName = resolveAppLabel(packageName)
            val title = "需要你验证：$appName"
            val text = if (reason.isNotBlank()) {
                "$reason（方便时点「去验证」切到主屏，绝不主动打断你）"
            } else {
                "方便时点「去验证」切到主屏完成操作，完成后点「✓ 交还 AI」自动续跑"
            }
            val acceptIntent = PendingIntent.getBroadcast(
                this,
                9202,
                Intent(this, KeepAliveReceiver::class.java)
                    .setAction(ACTION_ACCEPT_TAKEOVER)
                    .putExtra(EXTRA_SLOT_KEY, slotKey),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val n = Notification.Builder(this, TAKEOVER_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_fly)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(acceptIntent)
                .addAction(Notification.Action.Builder(null, "去验证", acceptIntent).build())
                .setAutoCancel(false)
                .setCategory(Notification.CATEGORY_REMINDER)
                .build()
            nm.notify(TAKEOVER_NOTIFICATION_ID, n)
        }
    }

    private fun postTakeoverActiveNotification(packageName: String) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            val appName = resolveAppLabel(packageName)
            val returnIntent = PendingIntent.getBroadcast(
                this,
                9203,
                Intent(this, KeepAliveReceiver::class.java).setAction(ACTION_RETURN_TAKEOVER),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val n = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_fly)
                .setContentTitle("正在验证：$appName")
                .setContentText("完成后点悬浮胶囊「✓ 交还 AI」或点此处交还，AI 将自动续跑")
                .setContentIntent(returnIntent)
                .addAction(Notification.Action.Builder(null, "交还 AI", returnIntent).build())
                .setOngoing(true)
                .build()
            nm.notify(TAKEOVER_NOTIFICATION_ID, n)
        }
    }

    private fun cancelTakeoverNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(TAKEOVER_NOTIFICATION_ID)
        }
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

        val activeCount = if (::backgroundDisplay.isInitialized) backgroundDisplay.activeCount() else 0
        val activeDisplayId = if (::backgroundDisplay.isInitialized) backgroundDisplay.displayId else null
        val helperReady = ::helperHub.isInitialized && helperHub.ready
        val relayConnected = ::relay.isInitialized && relay.connected

        val content = overrideText ?: when {
            activeCount > 1 -> "后台虚拟屏运行中（$activeCount 块屏并行），主屏不受干扰"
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
    fun allowWhileLockedEnabled(): Boolean = prefs.getBoolean(KEY_ALLOW_WHILE_LOCKED, true)
    fun keepScreenOnActiveEnabled(): Boolean = prefs.getBoolean(KEY_KEEP_SCREEN_ON_ACTIVE, true)

    fun setAllowWhileLockedEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ALLOW_WHILE_LOCKED, enabled).commit()
    }

    fun setKeepScreenOnActiveEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON_ACTIVE, enabled).commit()
        syncActiveTaskWakeLock()
    }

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
        diagnostics.heartbeatAlarms.incrementAndGet()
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
