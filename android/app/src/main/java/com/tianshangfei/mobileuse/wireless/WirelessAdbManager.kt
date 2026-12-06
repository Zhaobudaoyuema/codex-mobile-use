package com.tianshangfei.mobileuse.wireless

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.tianshangfei.mobileuse.MobileUseForegroundService
import com.tianshangfei.mobileuse.adb.AdbConnection
import com.tianshangfei.mobileuse.adb.AdbConnectionException
import com.tianshangfei.mobileuse.adb.AdbKeyUnreadableException
import com.tianshangfei.mobileuse.adb.AdbPairing
import com.tianshangfei.mobileuse.adb.AdbPairingException
import com.tianshangfei.mobileuse.adb.AdbServiceTypes
import com.tianshangfei.mobileuse.adb.AdbTls
import com.tianshangfei.mobileuse.adb.AndroidAdb
import com.tianshangfei.mobileuse.adb.NsdLocalAdbFinder
import com.tianshangfei.mobileuse.background.BackgroundHelperHub
import com.tianshangfei.mobileuse.core.FiniteRetryBudget
import com.tianshangfei.mobileuse.core.HelperLaunch
import com.tianshangfei.mobileuse.core.OperationGate
import com.tianshangfei.mobileuse.core.WirelessAdbPolicy
import java.io.IOException
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/** 用户显式配对后，在已授权后台模式内自动连接并启动既有 helper。 */
class WirelessAdbManager private constructor(context: Context) {
    private val app = context.applicationContext
    private val hub = BackgroundHelperHub.get(app)
    private val finder = NsdLocalAdbFinder(app)
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val mainPrefs = app.getSharedPreferences(MobileUseForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
    private val connectExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tianshangfei-wireless-connect").apply { isDaemon = true }
    }
    private val pairExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tianshangfei-wireless-pair").apply { isDaemon = true }
    }
    private val pairGate = OperationGate()
    private val connectGate = OperationGate()
    private val retryBudget = FiniteRetryBudget()
    private val recoveryCheckQueued = AtomicBoolean()
    private val handler = Handler(Looper.getMainLooper())
    private val stableReset = object : Runnable {
        var token = 0L
        override fun run() {
            if (connectGate.isCurrent(token) && hub.ready && gates().allowed) retryBudget.reset()
        }
    }

    @Volatile private var connectFuture: Future<*>? = null
    @Volatile private var pairFuture: Future<*>? = null

    @Volatile var state: String = if (paired()) STATE_PAIRED else STATE_UNPAIRED
        private set
    @Volatile var detail: String = ""
        private set
    @Volatile var pairingPort: Int? = null
        private set

    fun paired(): Boolean = prefs.getBoolean(KEY_PAIRED, false)
    fun autoConnectEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_CONNECT, true)
    fun helperReady(): Boolean = hub.ready

    fun pairingGeneration(): Long = pairGate.current()

    /** A reply queued by a cancelled notification must not create another pairing attempt. */
    fun submitNotificationPairingCode(rawReply: String, port: Int?, generation: Long) {
        pairGate.commitIfCurrent(generation) {
            if (state == STATE_DISCOVERING || state == STATE_PAIR_INPUT) {
                val parsed = WirelessAdbPolicy.parsePairingReply(rawReply)
                if (parsed == null) {
                    detail = "请输入 6 位配对码（或“端口 6位码”，例如 39876 123456）"
                    WirelessPairingNotifier.input(app, port ?: pairingPort, detail)
                } else {
                    val (inlinePort, code) = parsed
                    submitPairingCode(code, inlinePort ?: port)
                }
            }
        }
    }

    fun wirelessDebuggingEnabled(): Boolean? = runCatching {
        Settings.Global.getInt(app.contentResolver, "adb_wifi_enabled", 0) == 1
    }.getOrNull()

    fun pairingPrerequisiteProblem(): String? = when {
        mainPrefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false) ->
            "当前处于「暂停让开」状态，请先返回首页恢复运行后再配对"
        !mainPrefs.getBoolean(MobileUseForegroundService.KEY_BACKGROUND_ENABLED, true) ->
            "请先返回首页允许后台虚拟屏，再开始无线调试配对"
        else -> null
    }

    fun setAutoConnect(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_CONNECT, enabled).commit()
        onSettingsChanged()
    }

    /** App、无障碍和 Relay 的状态变化都经同一门禁；没有配对不会创建身份或循环连接。 */
    fun onSettingsChanged() {
        if (gates().allowed) {
            if (hub.ready) {
                retryBudget.reset()
                state = STATE_READY
                detail = "后台虚拟屏已连接"
            } else {
                scheduleConnect(reset = false)
            }
        } else {
            // 保留已经运行的 helper，但旧 generation 不得再交接新的 helper。
            cancelConnect()
            if (!paired()) {
                state = STATE_UNPAIRED
            } else if (state == STATE_READY || state == STATE_CONNECTING) {
                state = STATE_PAIRED
            }
            if (!autoConnectEnabled()) {
                detail = if (hub.ready) {
                    "自动连接已关闭；当前后台虚拟屏保持运行，待启动交接已撤销"
                } else {
                    "自动连接已关闭；待启动任务和交接已撤销"
                }
            }
        }
    }

    /** 恢复检查排在当前连接之后，刚交接就死亡也不会因 future 尚未 done 而丢失。 */
    fun onHelperLost() {
        if (!gates().allowed || !recoveryCheckQueued.compareAndSet(false, true)) return
        connectExecutor.execute {
            try {
                if (gates().allowed && !hub.ready) scheduleConnect(reset = false)
            } finally {
                recoveryCheckQueued.set(false)
            }
        }
    }

    fun requestConnect(manualPort: Int? = null) {
        require(manualPort == null || manualPort in 1..65535) { "invalid connection port" }
        if (!paired()) {
            state = STATE_UNPAIRED
            detail = "请先完成无线调试配对"
            return
        }
        if (!gates().copy(autoConnectEnabled = true).allowed) {
            detail = "请先恢复运行并确保后台虚拟屏和云端连接已开启"
            return
        }
        scheduleConnect(reset = true, manualPort = manualPort, ignoreAutoSwitch = true)
    }

    fun startPairing(manualPort: Int? = null) {
        require(manualPort == null || manualPort in 1..65535) { "invalid pairing port" }
        pairingPrerequisiteProblem()?.let {
            state = STATE_PAIR_INPUT
            detail = it
            return
        }
        if (!WirelessPairingNotifier.canPost(app)) {
            state = STATE_PAIR_INPUT
            detail = "通知未开启，未开始自动配对；请开启通知及配对频道，或使用分屏手填配对端口和码"
            return
        }
        cancelConnect()
        cancelPairing(notify = false)
        val token = pairGate.current()
        pairingPort = manualPort
        state = STATE_DISCOVERING
        detail = if (manualPort == null) "已开启持续监听（3 分钟内有效）；请前往无线调试点“使用配对码配对”" else "等待输入六位配对码"
        if (manualPort != null) {
            WirelessPairingNotifier.input(app, manualPort)
        } else {
            WirelessPairingNotifier.searching(app)
        }
        pairFuture = pairExecutor.submit {
            try {
                if (manualPort == null) {
                    finder.watchPorts(
                        AdbServiceTypes.PAIRING,
                        PAIRING_WATCH_TIMEOUT_MS,
                        onPortFound = { foundPort ->
                            pairGate.commitIfCurrent(token) {
                                pairingPort = foundPort
                                state = STATE_PAIR_INPUT
                                detail = "已自动发现配对端口 $foundPort，请直接在通知栏填写 6 位配对码"
                                WirelessPairingNotifier.input(app, foundPort)
                            }
                        },
                        onPortLost = {
                            pairGate.commitIfCurrent(token) {
                                if (state == STATE_PAIR_INPUT || state == STATE_DISCOVERING) {
                                    pairingPort = null
                                    state = STATE_DISCOVERING
                                    detail = "系统配对窗口已关闭，重新点「使用配对码配对」即可自动捕获新端口"
                                    WirelessPairingNotifier.searching(app, detail)
                                }
                            }
                        },
                    )
                    pairGate.commitIfCurrent(token) {
                        if (pairingPort == null && state == STATE_DISCOVERING) {
                            state = STATE_PAIR_INPUT
                            detail = "3 分钟内未自动发现配对服务；可在通知栏输入“端口 6位码”或点重试"
                            WirelessPairingNotifier.input(app, null, detail)
                        }
                    }
                }
            } catch (_: Throwable) {
                pairGate.commitIfCurrent(token) { pairFailed("配对服务监听失败，可在通知栏输入“端口 6位码”或重试") }
            } finally {
                pairGate.closeResources(token)
            }
        }
    }

    fun submitPairingCode(rawCode: String, manualPort: Int? = null) {
        pairingPrerequisiteProblem()?.let {
            state = STATE_PAIR_INPUT
            detail = it
            return
        }
        val code = WirelessAdbPolicy.pairingCode(rawCode)
        if (code == null) {
            detail = "配对码必须是六位数字"
            WirelessPairingNotifier.input(app, manualPort ?: pairingPort, detail)
            return
        }
        val port = manualPort ?: pairingPort
        cancelPairing(notify = false, keepState = true)
        val token = pairGate.current()
        pairingPort = port
        state = STATE_PAIRING
        detail = "正在配对"
        WirelessPairingNotifier.working(app)
        pairFuture = pairExecutor.submit {
            try {
                val ports = if (port != null) listOf(port) else {
                    finder.findPorts(AdbServiceTypes.PAIRING, DISCOVERY_TIMEOUT_MS)
                }
                if (ports.isEmpty()) throw AdbPairingException(
                    AdbPairingException.Reason.CONNECT_FAILED,
                    "pairing service not found",
                )
                var last: AdbPairingException? = null
                var success = false
                for (candidate in WirelessAdbPolicy.pairingCandidates(null, ports)) {
                    if (!currentPair(token) || pairingPrerequisiteProblem() != null) return@submit
                    var socket: Socket? = null
                    try {
                        AdbPairing(AndroidAdb.tls(AndroidAdb.pairingIdentity(app))).pair(
                            WirelessAdbPolicy.LOOPBACK,
                            candidate,
                            code,
                            PAIR_TIMEOUT_MS,
                            onSocket = { resource ->
                                socket = resource
                                pairGate.register(token, resource)
                            },
                        )
                        success = true
                        break
                    } catch (error: AdbPairingException) {
                        if (!currentPair(token)) return@submit
                        last = error
                        if (error.reason == AdbPairingException.Reason.WRONG_CODE) break
                    } finally {
                        socket?.let { pairGate.release(token, it) }
                    }
                }
                if (!success) throw last ?: AdbPairingException(
                    AdbPairingException.Reason.CONNECT_FAILED,
                    "pairing failed",
                )
                // commitIfCurrent 与 cancel/forget 串行；取消后不得晚到写回 paired。
                val committed = pairGate.commitIfCurrent(token) {
                    if (pairingPrerequisiteProblem() != null) {
                        false
                    } else {
                        prefs.edit().putBoolean(KEY_PAIRED, true).commit()
                        state = STATE_PAIRED
                        detail = "配对成功；身份已安全保存"
                        WirelessPairingNotifier.done(app)
                        true
                    }
                } == true
                if (committed) {
                    onSettingsChanged()
                } else if (currentPair(token)) {
                    pairFailed("配对前提已关闭，未保存配对结果；请先恢复运行并开启后台虚拟屏")
                }
            } catch (error: AdbPairingException) {
                pairGate.commitIfCurrent(token) {
                    val message = when (error.reason) {
                        AdbPairingException.Reason.WRONG_CODE -> "配对码错误或已过期，请重新打开配对窗口后重试"
                        AdbPairingException.Reason.CONNECT_FAILED -> "连不上本机配对端口，请确认窗口未关闭或检查端口"
                        else -> "配对未成功，请重新打开配对窗口后重试"
                    }
                    pairFailed(message)
                }
            } catch (error: Throwable) {
                pairGate.commitIfCurrent(token) { pairFailed("配对失败：${error.javaClass.simpleName}；请重试") }
            } finally {
                pairGate.closeResources(token)
            }
        }
    }

    fun cancelPairing(notify: Boolean = true, keepState: Boolean = false) {
        pairGate.cancel() // 先使提交失效，并立即关闭半开 TLS/socket。
        pairFuture?.cancel(true)
        pairFuture = null
        finder.cancelAll()
        if (notify) WirelessPairingNotifier.cancel(app)
        if (!keepState) {
            pairingPort = null
            if (state == STATE_DISCOVERING || state == STATE_PAIR_INPUT || state == STATE_PAIRING) {
                state = if (paired()) STATE_PAIRED else STATE_UNPAIRED
                detail = "已停止本次配对"
            }
        }
    }

    /** 只删除 App 身份与缓存；系统“已配对的设备”记录需用户在系统设置另行撤销。 */
    fun forget() {
        cancelPairing()
        cancelConnect()
        prefs.edit().putBoolean(KEY_PAIRED, false).remove(KEY_CONNECT_PORT).commit()
        AndroidAdb.forget(app)
        hub.shutdown()
        pairingPort = null
        state = STATE_UNPAIRED
        detail = "已解除本 App 配对并关闭后台虚拟屏"
    }

    fun cancelConnect() {
        connectGate.cancel()
        hub.invalidateLaunchNonce() // 已写入 stdin 但尚未 attach 的旧 helper 也不能交接。
        handler.removeCallbacks(stableReset)
        connectFuture?.cancel(true)
        connectFuture = null
        finder.cancelAll()
    }

    private fun scheduleConnect(reset: Boolean, manualPort: Int? = null, ignoreAutoSwitch: Boolean = false) {
        if (reset) {
            cancelConnect()
            retryBudget.reset()
        } else if (connectFuture?.isDone == false) {
            return
        }
        if (!connectAllowed(ignoreAutoSwitch)) return
        cancelConnect()
        val token = connectGate.current()
        state = STATE_CONNECTING
        detail = "正在连接本机无线调试"
        connectFuture = connectExecutor.submit { connectLoop(token, manualPort, ignoreAutoSwitch) }
    }

    private fun connectLoop(token: Long, manualPort: Int?, ignoreAutoSwitch: Boolean) {
        try {
            while (currentConnect(token) && connectAllowed(ignoreAutoSwitch)) {
                if (hub.ready) {
                    markReady(token)
                    return
                }
                val attempt = retryBudget.nextAttempt() ?: break
                MobileUseForegroundService.instance?.diagnostics?.let { diag ->
                    diag.adbConnectAttempts.incrementAndGet()
                    diag.recordEvent(System.currentTimeMillis(), "adb_connect_attempt", "attempt=$attempt")
                }
                try {
                    connectAndLaunch(
                        token,
                        ignoreAutoSwitch,
                        if (attempt == 1) manualPort else null,
                    )
                    ensureConnect(token, ignoreAutoSwitch)
                    if (!hub.ready) throw IOException("helper was lost during handoff")
                    markReady(token)
                    return
                } catch (error: AdbKeyUnreadableException) {
                    if (currentConnect(token)) failConnect("已保存的身份损坏，请重新配对；原钥匙未被覆盖")
                    return
                } catch (error: AdbConnectionException) {
                    if (!currentConnect(token)) return
                    if (error.reason == AdbConnectionException.Reason.UNAUTHORIZED) {
                        failConnect("系统未接受已保存身份；请重新配对，原身份未自动删除")
                        return
                    }
                    detail = connectError(error)
                } catch (error: Throwable) {
                    if (!currentConnect(token)) return
                    detail = "连接失败：${error.message ?: error.javaClass.simpleName}"
                }
                val delay = WirelessAdbPolicy.retryDelayMs(attempt) ?: break
                ensureConnect(token, ignoreAutoSwitch)
                state = STATE_CONNECTING
                detail = "$detail；${delay / 1000} 秒后重试（$attempt/${WirelessAdbPolicy.MAX_CONNECT_ATTEMPTS}）"
                Thread.sleep(delay)
            }
            if (currentConnect(token) && !hub.ready && connectAllowed(ignoreAutoSwitch)) {
                failConnect("本轮自动连接已停止；请检查无线调试、手填连接端口或重新配对")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: IOException) {
            // generation 或门禁失效：取消路径已经清理资源，不晚到修改状态。
        } finally {
            connectGate.closeResources(token)
        }
    }

    private data class ConnectionAttempt(val connection: AdbConnection, val socket: Socket?)

    private fun connectAndLaunch(token: Long, ignoreAutoSwitch: Boolean, manualPort: Int?) {
        ensureConnect(token, ignoreAutoSwitch)
        if (!AndroidAdb.hasStoredIdentity(app)) {
            throw AdbKeyUnreadableException("paired identity file is missing")
        }
        val tls = AndroidAdb.tls(AndroidAdb.identity(app))
        val cached = prefs.getInt(KEY_CONNECT_PORT, 0).takeIf { it > 0 }
        val initial = WirelessAdbPolicy.connectCandidates(manualPort, cached, systemTlsPort())
        val attempt = openCandidates(initial, tls, token, ignoreAutoSwitch) ?: run {
            if (manualPort != null) throw AdbConnectionException(
                AdbConnectionException.Reason.CONNECT_FAILED,
                "cannot connect to manual connection port",
            )
            ensureConnect(token, ignoreAutoSwitch)
            val discovered = finder.findPorts(AdbServiceTypes.CONNECT, DISCOVERY_TIMEOUT_MS)
            ensureConnect(token, ignoreAutoSwitch)
            val more = WirelessAdbPolicy.connectCandidates(discovered = discovered).filter { it !in initial }
            openCandidates(more, tls, token, ignoreAutoSwitch) ?: throw AdbConnectionException(
                AdbConnectionException.Reason.CONNECT_FAILED,
                "no local wireless debugging connection port found",
            )
        }
        val connection = attempt.connection
        var stream: AdbConnection.AdbStream? = null
        try {
            // launchInfo 与 cancelConnect 共用 OperationGate 监视器；取消后不能新签发 nonce。
            val launch = connectGate.commitIfCurrent(token) {
                if (connectAllowed(ignoreAutoSwitch)) hub.launchInfo() else null
            } ?: throw IOException("connection cancelled")
            val info = HelperLaunch.Info(
                apkPath = launch.getString(BackgroundHelperHub.KEY_APK)
                    ?: throw IOException("missing APK path"),
                packageName = launch.getString(BackgroundHelperHub.KEY_PACKAGE)
                    ?: throw IOException("missing package"),
                appUid = launch.getInt(BackgroundHelperHub.KEY_APP_UID, -1),
                certPin = launch.getString(BackgroundHelperHub.KEY_CERT)
                    ?: throw IOException("missing certificate"),
                helperClass = launch.getString(BackgroundHelperHub.KEY_HELPER)
                    ?: throw IOException("missing helper class"),
            )
            require(info.packageName == app.packageName && info.apkPath == app.applicationInfo.sourceDir) {
                "helper identity does not match installed APK"
            }
            val nonce = launch.getString(BackgroundHelperHub.KEY_NONCE) ?: throw IOException("missing nonce")
            ensureConnect(token, ignoreAutoSwitch)
            stream = connection.exec(HelperLaunch.command(info)).also {
                if (!connectGate.register(token, it)) throw IOException("connection cancelled")
            }
            ensureConnect(token, ignoreAutoSwitch)
            stream.write(HelperLaunch.stdinLine(nonce))
            val deadline = System.currentTimeMillis() + HANDOFF_TIMEOUT_MS
            while (!hub.ready && System.currentTimeMillis() < deadline) {
                ensureConnect(token, ignoreAutoSwitch)
                Thread.sleep(100L)
            }
            ensureConnect(token, ignoreAutoSwitch)
            if (!hub.ready) {
                val diag = runCatching {
                    connection.exec("tail -c 260 ${HelperLaunch.HELPER_LOG_PATH} 2>/dev/null").use { diagStream ->
                        diagStream.inputStream.readBytes().toString(Charsets.UTF_8).trim()
                            .replace(Regex("\\s+"), " ").take(220)
                    }
                }.getOrNull().orEmpty()
                throw IOException(if (diag.isNotBlank()) "helper handoff timed out ($diag)" else "helper handoff timed out")
            }
            connectGate.commitIfCurrent(token) {
                if (connectAllowed(ignoreAutoSwitch)) {
                    prefs.edit().putInt(KEY_CONNECT_PORT, connection.remotePort).apply()
                }
            } ?: throw IOException("connection cancelled")
        } finally {
            runCatching { stream?.close() }
            runCatching { connection.close() }
            stream?.let { connectGate.release(token, it) }
            connectGate.release(token, connection)
            attempt.socket?.let { connectGate.release(token, it) }
        }
    }

    private fun openCandidates(
        ports: List<Int>,
        tls: AdbTls,
        token: Long,
        ignoreAutoSwitch: Boolean,
    ): ConnectionAttempt? {
        var last: AdbConnectionException? = null
        for (port in ports) {
            ensureConnect(token, ignoreAutoSwitch)
            var socket: Socket? = null
            var succeeded = false
            try {
                val connection = AdbConnection.open(
                    WirelessAdbPolicy.LOOPBACK,
                    port,
                    tls,
                    CONNECT_TIMEOUT_MS,
                    onSocket = { resource ->
                        socket = resource
                        connectGate.register(token, resource)
                    },
                )
                ensureConnect(token, ignoreAutoSwitch)
                if (!connectGate.register(token, connection)) throw IOException("connection cancelled")
                succeeded = true
                return ConnectionAttempt(connection, socket)
            } catch (error: AdbConnectionException) {
                ensureConnect(token, ignoreAutoSwitch)
                last = error
            } finally {
                if (!succeeded) socket?.let { connectGate.release(token, it) }
            }
        }
        ensureConnect(token, ignoreAutoSwitch)
        if (ports.size == 1 && last?.reason == AdbConnectionException.Reason.UNAUTHORIZED) {
            throw last ?: IOException("missing ADB connection error")
        }
        return null
    }

    private fun markReady(token: Long) {
        if (!connectGate.isCurrent(token)) return
        state = STATE_READY
        detail = "后台虚拟屏已独立运行，可关闭本设置页"
        stableReset.token = token
        handler.removeCallbacks(stableReset)
        // 稳定存活后才开启新一轮预算；连续死亡不能每次重置三次机会。
        handler.postDelayed(stableReset, STABLE_READY_MS)
    }

    private fun ensureConnect(token: Long, ignoreAutoSwitch: Boolean) {
        if (!currentConnect(token) || !connectAllowed(ignoreAutoSwitch)) throw IOException("connection cancelled")
    }

    @SuppressLint("PrivateApi")
    private fun systemTlsPort(): Int? = runCatching {
        val value = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, "service.adb.tls.port") as String
        WirelessAdbPolicy.port(value)
    }.getOrNull()

    private fun connectError(error: AdbConnectionException): String = when (error.reason) {
        AdbConnectionException.Reason.CONNECT_FAILED -> "未连上本机连接端口（不是配对端口）"
        else -> "无线调试连接失败：${error.reason.name}"
    }

    private fun pairFailed(message: String) {
        state = STATE_PAIR_INPUT
        detail = message
        WirelessPairingNotifier.input(app, pairingPort, message)
    }

    private fun failConnect(message: String) {
        state = STATE_FAILED
        detail = message
    }

    private fun gates() = WirelessAdbPolicy.Gates(
        backgroundEnabled = mainPrefs.getBoolean(MobileUseForegroundService.KEY_BACKGROUND_ENABLED, true),
        autoConnectEnabled = autoConnectEnabled(),
        paired = paired(),
        relayEnabled = mainPrefs.getBoolean(MobileUseForegroundService.KEY_RELAY_ENABLED, true),
        serviceReady = MobileUseForegroundService.instance != null,
        paused = mainPrefs.getBoolean(MobileUseForegroundService.KEY_PAUSED, false),
    )

    private fun connectAllowed(ignoreAutoSwitch: Boolean): Boolean =
        if (ignoreAutoSwitch) gates().copy(autoConnectEnabled = true).allowed else gates().allowed

    private fun currentPair(token: Long): Boolean = pairGate.isCurrent(token)
    private fun currentConnect(token: Long): Boolean = connectGate.isCurrent(token)

    companion object {
        const val STATE_UNPAIRED = "unpaired"
        const val STATE_DISCOVERING = "discovering"
        const val STATE_PAIR_INPUT = "pair_input"
        const val STATE_PAIRING = "pairing"
        const val STATE_PAIRED = "paired"
        const val STATE_CONNECTING = "connecting"
        const val STATE_READY = "ready"
        const val STATE_FAILED = "failed"
        private const val PREFS = "wireless_adb"
        private const val KEY_PAIRED = "paired"
        private const val KEY_AUTO_CONNECT = "auto_connect"
        private const val KEY_CONNECT_PORT = "connect_port"
        private const val DISCOVERY_TIMEOUT_MS = 7_000L
        private const val PAIRING_WATCH_TIMEOUT_MS = 180_000L
        private const val PAIR_TIMEOUT_MS = 15_000
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val HANDOFF_TIMEOUT_MS = 15_000L
        private const val STABLE_READY_MS = 5_000L

        @Volatile private var instance: WirelessAdbManager? = null
        fun get(context: Context): WirelessAdbManager = instance ?: synchronized(this) {
            instance ?: WirelessAdbManager(context).also { instance = it }
        }
    }
}
