/*
 * 虚拟屏与显示路由思路改编自 Mika (https://github.com/wangzan101/Mika)。
 * Copyright 2026 wangzan101
 * Licensed under the Apache License, Version 2.0.
 * 本文件由天上飞裁剪并扩展为纯后台虚拟屏执行底座（不依赖无障碍服务、不暴露任意命令）。
 */
package com.tianshangfei.mobileuse.background

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Build
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.tianshangfei.mobileuse.core.BackgroundPolicy
import com.tianshangfei.mobileuse.core.DisplayOrientationPolicy
import com.tianshangfei.mobileuse.core.LaunchRoutePolicy
import com.tianshangfei.mobileuse.core.ThermalDiagnostics
import com.tianshangfei.mobileuse.core.TrustedVirtualDisplayFlags
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.system.exitProcess

/** 常驻于 ADB shell (uid 2000) 进程的纯后台虚拟屏服务。 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class FlyShellService(
    private val allowedUid: Int,
    private val context: Context = ShellContext.create(),
) : IFlyShell.Stub() {
    private val displayManager: DisplayManager = context.getSystemService(DisplayManager::class.java)
        ?: DisplayManager::class.java
            .getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(context)
    private val displays = HashMap<Int, VirtualDisplay>()
    private val launchLock = Any()
    private val myUser = allowedUid / PER_USER_RANGE
    private val audioMute = AudioMuteController(context, myUser).apply { runCatching { restoreStaleOnStartup() } }
    private val taskManager: Any by lazy {
        Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
    }

    init {
        Thread { exemptAppFromFreezer() }.start()
    }

    /** 利用 uid 2000 shell 权限将天上飞加入系统 Doze/后台冻结白名单，避免 HyperOS 后台 60 秒冻结导致 WebSocket 长连断开。 */
    private fun exemptAppFromFreezer() {
        val pkg = "com.tianshangfei.mobileuse"
        runCatching { runCommandSuccess("cmd", "deviceidle", "whitelist", "+$pkg") }
        runCatching { runCommandSuccess("cmd", "appops", "set", pkg, "RUN_IN_BACKGROUND", "allow") }
        runCatching { runCommandSuccess("cmd", "appops", "set", pkg, "RUN_ANY_IN_BACKGROUND", "allow") }
        runCatching { runCommandSuccess("cmd", "appops", "set", pkg, "WAKE_LOCK", "allow") }
        runCatching { runCommandSuccess("am", "set-standby-bucket", pkg, "active") }
    }

    @Volatile
    var explicitShutdown: Boolean = false
        private set

    override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        if (Build.VERSION.SDK_INT < 34 || width <= 0 || height <= 0 || dpi <= 0) return -1
        var display: VirtualDisplay? = null
        return try {
            val created = displayManager.createVirtualDisplay(
                "tianshangfei-background",
                width,
                height,
                dpi,
                surface,
                TrustedVirtualDisplayFlags.forAndroid14(),
            )
            display = created
            val id = created.display.displayId
            // 输入法留在目标屏；强制全屏窗口模式避免部分 ROM 默认给新屏 freeform 小窗。
            setImePolicyLocal(id)
            setFullscreenWindowingMode(id)
            synchronized(displays) { displays[id] = created }
            id
        } catch (_: Throwable) {
            display?.release()
            -1
        }
    }

    override fun releaseDisplay(displayId: Int) = synchronized(launchLock) {
        if (!ownDisplay(displayId)) return@synchronized
        // 先清理挂在虚拟屏上的残留任务，避免销毁虚拟屏后在系统多任务留下无法点开的空白僵尸卡片。
        removeTasksOnDisplay(displayId)
        synchronized(displays) { displays.remove(displayId) }?.release()
        if (synchronized(displays) { displays.isEmpty() }) {
            audioMute.restoreAll()
        }
    }

    private fun removeTasksOnDisplay(displayId: Int) {
        val tasks = runCatching { tasksOn(displayId) }.getOrNull().orEmpty()
        val taskIdField = runCatching { TASK_INFO.getField("taskId") }.getOrNull() ?: return
        val removeMethod = runCatching {
            taskManager.javaClass.getMethod("removeTask", Int::class.javaPrimitiveType)
        }.getOrNull()
        for (task in tasks) {
            val taskId = runCatching { taskIdField.getInt(task) }.getOrDefault(-1)
            if (taskId < 0) continue
            val removed = runCatching {
                (removeMethod?.invoke(taskManager, taskId) as? Boolean) == true
            }.getOrDefault(false)
            if (!removed) {
                runCatching { runCommandSuccess("am", "task", "remove", taskId.toString()) }
            }
        }
    }

    override fun launchApp(displayId: Int, packageName: String): Int = synchronized(launchLock) {
        if (!ownDisplay(displayId)) return START_DISPLAY_INVALID
        val mainVis = visibleOnMainScreen(packageName)
        when (mainVis) {
            BackgroundPolicy.MAIN_VISIBLE -> return START_IN_USE_ON_MAIN
            BackgroundPolicy.MAIN_UNKNOWN -> return START_MAIN_UNKNOWN
        }
        // 优先热切复用：若目标 App 已在当前虚拟屏任务栈中（顶层或被其他 App 压在下层），
        // 直接把原 taskId 提到最前，绝不再发 ACTION_MAIN 重置回首页（像人切换后台多任务一样保留原页）。
        val existingOnDisplay = runCatching {
            val list = tasksOn(displayId)
            val idx = list.indexOfFirst { sameApp(it, packageName) }
            if (idx >= 0) idx to TASK_INFO.getField("taskId").getInt(list[idx]) else null
        }.getOrNull()
        if (existingOnDisplay != null && existingOnDisplay.second >= 0) {
            audioMute.muteIfEligible(packageName, mainVis)
            if (existingOnDisplay.first > 0) {
                focusTaskOnMainDisplay(existingOnDisplay.second)
                SystemClock.sleep(150L)
            }
            syncDisplayOrientation(displayId)
            return START_OK
        }

        val before = try {
            taskRoutes(packageName)
        } catch (_: Throwable) {
            return START_ROUTE_UNVERIFIED
        }
        val peers = LaunchRoutePolicy.peers(before, displayId, ::ownDisplay)
        if (LaunchRoutePolicy.atLimit(peers)) return START_INSTANCE_LIMIT
        val parallel = peers.isNotEmpty()
        val intent = try {
            context.packageManager.getLaunchIntentForPackage(packageName)
        } catch (_: Throwable) {
            null
        } ?: return START_NOT_FOUND

        if (parallel) {
            val mode = runCatching { intent.resolveActivityInfo(context.packageManager, 0)?.launchMode }.getOrNull()
            if (mode != ActivityInfo.LAUNCH_MULTIPLE && mode != ActivityInfo.LAUNCH_SINGLE_TOP &&
                mode != ActivityInfo.LAUNCH_SINGLE_INSTANCE_PER_TASK) return START_INSTANCE_UNAVAILABLE
            intent.addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        }

        // 启动前即静音，避免开屏广告或视频声打扰主屏用户；启动失败时还原。
        audioMute.muteIfEligible(packageName, mainVis)

        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
        val started = try {
            val method = taskManager.javaClass.methods.first {
                it.name == "startActivityAsUser" && it.parameterTypes.size == 12
            }
            val result = method.invoke(
                taskManager,
                null,
                ShellContext.SHELL_PACKAGE,
                null,
                intent,
                null,
                null,
                null,
                0,
                0,
                null,
                options,
                USER_CURRENT,
            ) as Int
            result >= 0
        } catch (_: Throwable) {
            // Never retry a possibly delivered second launch with a plain am start.
            if (parallel) return START_ROUTE_UNCERTAIN
            val component = intent.component?.flattenToShortString() ?: run {
                audioMute.unmutePackage(packageName)
                return START_NOT_FOUND
            }
            runCommandSuccess("am", "start", "--display", displayId.toString(), "-n", component)
        }
        if (!started) {
            if (parallel) return START_INSTANCE_UNAVAILABLE
            audioMute.unmutePackage(packageName)
            return START_ERROR
        }

        var stableTask: Int? = null
        var samples = 0
        repeat(ROUTE_VERIFY_ATTEMPTS) {
            val after = try {
                taskRoutes(packageName)
            } catch (_: Throwable) {
                if (parallel) return START_ROUTE_UNCERTAIN
                audioMute.unmutePackage(packageName)
                return START_ROUTE_UNVERIFIED
            }
            val displaced = peers.filter { peer ->
                after.any { it.taskId == peer.taskId && it.displayId == displayId }
            }
            if (displaced.isNotEmpty()) {
                // Only restore a known peer moved onto our own new display. Never move a main-screen task.
                for (peer in displaced) {
                    if (ownDisplay(peer.displayId)) runCatching { moveTaskToDisplay(peer.taskId, peer.displayId) }
                }
                repeat(10) {
                    SystemClock.sleep(ROUTE_VERIFY_INTERVAL_MS)
                    val routes = runCatching { taskRoutes(packageName) }.getOrNull() ?: return START_ROUTE_UNCERTAIN
                    if (LaunchRoutePolicy.peersRestored(peers, routes)) return START_ROUTE_UNVERIFIED
                }
                return START_ROUTE_UNCERTAIN
            }
            if (LaunchRoutePolicy.verified(before, after, displayId, peers)) {
                val id = after.firstOrNull { it.displayId == displayId && it.isVisible }?.taskId
                samples = if (id == stableTask) samples + 1 else 1
                stableTask = id
                if (!parallel || samples >= 4) {
                    syncDisplayOrientation(displayId)
                    return START_OK
                }
            } else samples = 0
            SystemClock.sleep(ROUTE_VERIFY_INTERVAL_MS)
        }
        if (!parallel) audioMute.unmutePackage(packageName)
        START_ROUTE_UNVERIFIED
    }

    override fun openUrl(displayId: Int, url: String, packageName: String?): Int = synchronized(launchLock) {
        if (!ownDisplay(displayId)) return START_DISPLAY_INVALID
        if (url.isBlank() || url.length > 2048) return START_ERROR
        val pkg = packageName?.trim().orEmpty()
        // VIEW intents may be redirected to a running task. No implicit routing across slots.
        if (pkg.isEmpty() && synchronized(displays) { displays.keys.any { it != displayId } }) {
            return START_INSTANCE_UNAVAILABLE
        }
        if (pkg.isNotEmpty()) {
            val routes = runCatching { taskRoutes(pkg) }.getOrNull() ?: return START_ROUTE_UNVERIFIED
            if (LaunchRoutePolicy.peers(routes, displayId, ::ownDisplay).isNotEmpty()) {
                return START_INSTANCE_UNAVAILABLE
            }
            when (visibleOnMainScreen(pkg)) {
                BackgroundPolicy.MAIN_VISIBLE -> return START_IN_USE_ON_MAIN
                BackgroundPolicy.MAIN_UNKNOWN -> return START_MAIN_UNKNOWN
            }
            audioMute.muteIfEligible(pkg, BackgroundPolicy.MAIN_CLEAR)
        }
        val cmd = mutableListOf(
            "am", "start",
            "--display", displayId.toString(),
            "-a", Intent.ACTION_VIEW,
            "-d", url,
        )
        if (pkg.isNotEmpty()) {
            cmd.add("-p")
            cmd.add(pkg)
        }
        val ok = runCommandSuccess(*cmd.toTypedArray())
        if (!ok) {
            if (pkg.isNotEmpty()) audioMute.unmutePackage(pkg)
            return START_ERROR
        }
        SystemClock.sleep(300L)
        syncDisplayOrientation(displayId)
        START_OK
    }

    /** 0=主屏无可见同包任务，1=可见，-1=无法确认；调用方必须把 -1 当拒绝。 */
    override fun visibleOnMainScreen(packageName: String): Int = try {
        val visibleField = TASK_INFO.getField("isVisible")
        val inUse = tasksOn(Display.DEFAULT_DISPLAY).any { task ->
            sameApp(task, packageName) && visibleField.getBoolean(task)
        }
        if (inUse) BackgroundPolicy.MAIN_VISIBLE else BackgroundPolicy.MAIN_CLEAR
    } catch (_: Throwable) {
        BackgroundPolicy.MAIN_UNKNOWN
    }

    override fun injectBack(displayId: Int): Boolean = injectKey(displayId, KeyEvent.KEYCODE_BACK)

    override fun injectKey(displayId: Int, keyCode: Int): Boolean {
        if (!ownDisplay(displayId) || keyCode <= 0) return false
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0).apply {
            source = InputDevice.SOURCE_KEYBOARD
        }
        val up = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0).apply {
            source = InputDevice.SOURCE_KEYBOARD
        }
        val ok = injectEvent(down, displayId) && injectEvent(up, displayId)
        return ok || runCommandSuccess("input", "-d", displayId.toString(), "keyevent", keyCode.toString())
    }

    override fun injectTap(displayId: Int, x: Float, y: Float): Boolean {
        if (!ownDisplay(displayId)) return false
        val downTime = SystemClock.uptimeMillis()
        val down = obtainTouchEvent(downTime, downTime, MotionEvent.ACTION_DOWN, x, y)
        val okDown = injectEvent(down, displayId)
        down.recycle()
        val ok = if (!okDown) {
            false
        } else {
            SystemClock.sleep(TAP_DURATION_MS)
            val up = obtainTouchEvent(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y)
            val okUp = injectEvent(up, displayId)
            up.recycle()
            okUp
        }
        return ok || runCommandSuccess("input", "-d", displayId.toString(), "tap", x.toInt().toString(), y.toInt().toString())
    }

    override fun injectDoubleTap(displayId: Int, x: Float, y: Float): Boolean {
        if (!ownDisplay(displayId)) return false
        val first = injectTap(displayId, x, y)
        if (!first) return false
        SystemClock.sleep(60L)
        return injectTap(displayId, x, y)
    }

    override fun injectTouchEvent(displayId: Int, action: Int, x: Float, y: Float, downTime: Long): Boolean {
        if (!ownDisplay(displayId)) return false
        val now = SystemClock.uptimeMillis()
        val safeDown = if (action == MotionEvent.ACTION_DOWN || downTime <= 0L) now else downTime
        val ev = obtainTouchEvent(safeDown, now, action, x, y)
        return try {
            val mode = if (action == MotionEvent.ACTION_MOVE) INJECT_MODE_ASYNC else INJECT_MODE_WAIT_FOR_RESULT
            injectEvent(ev, displayId, mode)
        } finally {
            ev.recycle()
        }
    }

    override fun injectLongPress(displayId: Int, x: Float, y: Float, durationMs: Long): Boolean {
        if (!ownDisplay(displayId)) return false
        val clamped = durationMs.coerceIn(500L, 2000L)
        val downTime = SystemClock.uptimeMillis()
        val down = obtainTouchEvent(downTime, downTime, MotionEvent.ACTION_DOWN, x, y)
        val okDown = injectEvent(down, displayId)
        down.recycle()
        val ok = if (!okDown) {
            false
        } else {
            SystemClock.sleep(clamped)
            val up = obtainTouchEvent(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y)
            val okUp = injectEvent(up, displayId)
            up.recycle()
            okUp
        }
        return ok || runCommandSuccess(
            "input", "-d", displayId.toString(), "swipe",
            x.toInt().toString(), y.toInt().toString(),
            x.toInt().toString(), y.toInt().toString(),
            clamped.toString(),
        )
    }

    override fun injectSwipe(
        displayId: Int,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
    ): Boolean {
        if (!ownDisplay(displayId)) return false
        val clamped = durationMs.coerceIn(50L, 5000L)
        val steps = max(2, (clamped / SWIPE_STEP_MS).toInt())
        val downTime = SystemClock.uptimeMillis()
        val down = obtainTouchEvent(downTime, downTime, MotionEvent.ACTION_DOWN, startX, startY)
        val okDown = injectEvent(down, displayId)
        down.recycle()
        var ok = okDown
        if (ok) {
            for (i in 1..steps) {
                val targetTime = downTime + (clamped * i) / steps
                val wait = targetTime - SystemClock.uptimeMillis()
                if (wait > 0) SystemClock.sleep(wait)
                val fraction = i.toFloat() / steps.toFloat()
                val curX = startX + (endX - startX) * fraction
                val curY = startY + (endY - startY) * fraction
                val move = obtainTouchEvent(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, curX, curY)
                val okMove = injectEvent(move, displayId)
                move.recycle()
                if (!okMove) {
                    ok = false
                    break
                }
            }
        }
        if (ok) {
            val up = obtainTouchEvent(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, endX, endY)
            ok = injectEvent(up, displayId)
            up.recycle()
        }
        return ok || runCommandSuccess(
            "input", "-d", displayId.toString(), "swipe",
            startX.toInt().toString(), startY.toInt().toString(),
            endX.toInt().toString(), endY.toInt().toString(),
            clamped.toString(),
        )
    }

    override fun observeDisplay(displayId: Int): String? {
        if (!ownDisplay(displayId)) return null
        // 若已静音的应用被用户切回主屏，立即还回声音；虚拟屏新出现的应用及时静音。
        audioMute.releaseAnyVisibleOnMain { pkg -> visibleOnMainScreen(pkg) == BackgroundPolicy.MAIN_VISIBLE }
        syncDisplayOrientation(displayId)
        val observed = ShellUiAutomation.observeDisplay(displayId) ?: return null
        val pkg = observed.optString("package", "")
        if (pkg.isNotBlank()) {
            audioMute.muteIfEligible(pkg, visibleOnMainScreen(pkg))
        }
        return observed.toString()
    }

    override fun inputText(displayId: Int, text: String): Int {
        if (!ownDisplay(displayId)) return ShellUiAutomation.INPUT_UNKNOWN
        val direct = ShellUiAutomation.inputText(displayId, text)
        if (direct == ShellUiAutomation.INPUT_VERIFIED) return direct
        // 兜底：若目标输入框不支持 ACTION_SET_TEXT 且文本为可映射键盘字符，按 displayId 注入按键（绝不碰主屏输入法/剪贴板）。
        if (text.isNotEmpty() && injectAsciiTextOnDisplay(displayId, text)) {
            return ShellUiAutomation.INPUT_VERIFIED
        }
        return direct
    }

    override fun currentPackageOnDisplay(displayId: Int): String? {
        if (!ownDisplay(displayId)) return null
        return runCatching {
            val top = tasksOn(displayId).firstOrNull() ?: return@runCatching null
            taskPackageName(top)
        }.getOrNull()
    }

    override fun packagesOnDisplay(displayId: Int): String {
        if (!ownDisplay(displayId)) return ""
        return runCatching {
            tasksOn(displayId)
                .mapNotNull { taskPackageName(it) }
                .distinct()
                .joinToString(",")
        }.getOrDefault("")
    }

    override fun getDisplayRotation(displayId: Int): Int {
        if (!ownDisplay(displayId)) return Surface.ROTATION_0
        return runCatching {
            displayManager.getDisplay(displayId)?.rotation ?: Surface.ROTATION_0
        }.getOrDefault(Surface.ROTATION_0)
    }

    override fun syncDisplayOrientation(displayId: Int): Int {
        if (!ownDisplay(displayId)) return Surface.ROTATION_0
        val current = getDisplayRotation(displayId)
        val desired = runCatching {
            val top = tasksOn(displayId).firstOrNull() ?: return@runCatching null
            val requestedOrientation = readTaskRequestedOrientation(top)
            val bounds = readLetterboxBounds(top)
            DisplayOrientationPolicy.desiredRotation(
                currentRotation = current,
                requestedOrientation = requestedOrientation,
                appBoundsWidth = bounds?.width() ?: 0,
                appBoundsHeight = bounds?.height() ?: 0,
            )
        }.getOrNull() ?: return current

        if (freezeVirtualDisplayRotation(displayId, desired)) return desired
        return current
    }

    override fun takeFromMainScreen(targetDisplayId: Int, outPackage: Array<String>?): Int = synchronized(launchLock) {
        if (!ownDisplay(targetDisplayId)) return START_DISPLAY_INVALID
        val visibleField = runCatching { TASK_INFO.getField("isVisible") }.getOrNull()
            ?: return START_MAIN_UNKNOWN
        val candidate = runCatching {
            tasksOn(Display.DEFAULT_DISPLAY).firstOrNull { task ->
                val vis = runCatching { visibleField.getBoolean(task) }.getOrDefault(false)
                val pkg = taskPackageName(task)
                vis && !pkg.isNullOrBlank() && pkg !in MAIN_SKIP_PACKAGES
            }
        }.getOrNull() ?: return START_NOT_FOUND

        val taskId = runCatching { TASK_INFO.getField("taskId").getInt(candidate) }.getOrDefault(-1)
        val pkg = taskPackageName(candidate) ?: return START_NOT_FOUND
        if (taskId < 0) return START_ERROR

        val routes = runCatching { taskRoutes(pkg) }.getOrNull() ?: return START_ROUTE_UNVERIFIED
        if (LaunchRoutePolicy.atLimit(LaunchRoutePolicy.peers(routes, targetDisplayId, ::ownDisplay))) {
            return START_INSTANCE_LIMIT
        }
        val moved = moveTaskToDisplay(taskId, targetDisplayId)
        if (!moved) return START_ERROR

        repeat(ROUTE_VERIFY_ATTEMPTS) {
            val arrived = runCatching {
                tasksOn(targetDisplayId).any { TASK_INFO.getField("taskId").getInt(it) == taskId }
            }.getOrDefault(false)
            if (arrived) {
                audioMute.muteIfEligible(pkg, visibleOnMainScreen(pkg))
                syncDisplayOrientation(targetDisplayId)
                if (outPackage != null && outPackage.isNotEmpty()) outPackage[0] = pkg
                return START_OK
            }
            SystemClock.sleep(ROUTE_VERIFY_INTERVAL_MS)
        }
        START_ROUTE_UNVERIFIED
    }

    override fun handoffToMainScreen(sourceDisplayId: Int, packageName: String?): Int = synchronized(launchLock) {
        if (!ownDisplay(sourceDisplayId)) return START_DISPLAY_INVALID
        val targetTask = runCatching {
            val tasks = tasksOn(sourceDisplayId)
            if (!packageName.isNullOrBlank()) {
                tasks.firstOrNull { sameApp(it, packageName) }
            } else {
                tasks.firstOrNull()
            }
        }.getOrNull() ?: return START_NOT_FOUND

        val taskId = runCatching { TASK_INFO.getField("taskId").getInt(targetTask) }.getOrDefault(-1)
        val pkg = taskPackageName(targetTask)
        if (taskId < 0) return START_ERROR

        // 移回主屏前先还原声音，确保用户拿到 App 时声音正常。
        if (!pkg.isNullOrBlank()) audioMute.unmutePackage(pkg)
        val moved = moveTaskToDisplay(taskId, Display.DEFAULT_DISPLAY)
        if (moved) {
            // 仅把原 taskId 置顶并重绑主屏焦点/手势栏，绝不再发 ACTION_MAIN 启动入口，避免 singleTask 应用（如中国电信）重置回首页。
            focusTaskOnMainDisplay(taskId)
            return START_OK
        }
        if (!pkg.isNullOrBlank()) {
            val routes = runCatching { taskRoutes(pkg) }.getOrNull() ?: return START_ROUTE_UNVERIFIED
            if (LaunchRoutePolicy.peers(routes, sourceDisplayId, ::ownDisplay).isNotEmpty()) return START_INSTANCE_UNAVAILABLE
            bringPackageToMainFront(pkg)
            return START_OK
        }
        return START_ERROR
    }

    private fun focusTaskOnMainDisplay(taskId: Int) {
        runCatching {
            val setFocus = taskManager.javaClass.methods.firstOrNull {
                it.name == "setFocusedRootTask" && it.parameterTypes.size == 1
            }
            setFocus?.invoke(taskManager, taskId)
        }
        val movedToFront = runCatching {
            val m = taskManager.javaClass.methods.firstOrNull {
                it.name == "moveTaskToFront" && it.parameterTypes.size == 5
            } ?: return@runCatching false
            m.invoke(taskManager, null, "com.android.shell", taskId, 0, null)
            true
        }.getOrDefault(false)
        if (!movedToFront) {
            runCatching {
                val am = context.getSystemService(android.app.ActivityManager::class.java)
                am?.moveTaskToFront(taskId, 0)
            }
        }
    }

    private fun bringPackageToMainFront(packageName: String) {
        runCatching {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            val options = ActivityOptions.makeBasic().apply { launchDisplayId = Display.DEFAULT_DISPLAY }
            context.startActivity(intent, options.toBundle())
        }
    }

    override fun setAudioMuteEnabled(enabled: Boolean) {
        audioMute.enabled = enabled
        if (!enabled) audioMute.restoreAll()
    }

    override fun restoreAllMutedAudio() {
        audioMute.restoreAll()
    }

    override fun identity(): IntArray = intArrayOf(Process.myUid(), Process.myPid())

    // A local opt-in from PhoneActivity only. No caller-supplied package, UID or shell command.
    @Synchronized override fun setPhoneCompanion(enabled: Boolean): Boolean {
        if (myUser != 0 || Build.VERSION.SDK_INT < 31) return false
        val pkg = "com.tianshangfei.mobileuse"
        val op = "MANAGE_ONGOING_CALLS"
        fun companion(value: String) = runCommandSuccess("cmd", "telecom", "add-or-remove-call-companion-app", pkg, value)
        fun mode(value: String) = runCommandSuccess("cmd", "appops", "set", "--user", "0", pkg, op, value)
        val current = runCommandOutput(3, "cmd", "appops", "get", "--user", "0", pkg, op)
        val previous = Regex("MANAGE_ONGOING_CALLS: ([a-z]+)").find(current)?.groupValues?.get(1)
            ?: if (current.contains("No operations")) "default" else return false
        if (!enabled) {
            val removed = companion("0")
            return (previous != "allow" || mode("default")) && removed
        }
        if (previous !in setOf("default", "allow")) return false
        if (previous == "default" && !mode("allow")) return false
        if (companion("1")) return true
        if (previous == "default") mode("default")
        return false
    }

    private val voice = PhoneAudio(context)

    override fun openCallRecording(dialTime: Long, answeredTime: Long, tail: String) =
        CallRecording.open(myUser, dialTime, answeredTime, tail)
    override fun pendingVoiceBytes(owner: android.os.IBinder) = voice.pendingBytes(owner)
    override fun openVoiceCall(owner: android.os.IBinder) = voice.open(owner)
    override fun exchangeVoiceFrame(owner: android.os.IBinder, playback: ByteArray, flush: Boolean) =
        voice.exchange(owner, playback, flush)
    override fun exchangeVoicePacket(owner: android.os.IBinder, playback: ByteArray, flush: Boolean) =
        voice.exchange(owner, playback, flush, includeWritten = true)
    override fun voiceFrameFailure(owner: android.os.IBinder) = voice.failure(owner)
    override fun closeVoiceCall(owner: android.os.IBinder) = voice.close(owner)

    override fun releaseAll() {
        voice.stopAll()
        synchronized(displays) { displays.values.toList().also { displays.clear() } }.forEach { it.release() }
        audioMute.restoreAll()
    }

    override fun shutdown() {
        explicitShutdown = true
        releaseAll()
        exitProcess(0)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code in FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION && Binder.getCallingUid() != allowedUid) {
            throw SecurityException("caller UID is not allowed")
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun ownDisplay(displayId: Int): Boolean = synchronized(displays) { displayId in displays }

    private fun sameApp(task: Any, packageName: String): Boolean {
        val taskUser = TASK_INFO.getField("userId").getInt(task)
        if (taskUser != myUser) return false
        return listOf("baseActivity", "topActivity").any { field ->
            (TASK_INFO.getField(field).get(task) as? ComponentName)?.packageName == packageName
        }
    }

    private fun taskPackageName(task: Any): String? =
        (TASK_INFO.getField("topActivity").get(task) as? ComponentName)?.packageName
            ?: (TASK_INFO.getField("baseActivity").get(task) as? ComponentName)?.packageName

    private fun taskRoutes(packageName: String): List<LaunchRoutePolicy.TaskRoute> {
        val idField = TASK_INFO.getField("taskId")
        val displayField = TASK_INFO.getField("displayId")
        val visibleField = TASK_INFO.getField("isVisible")
        return queryTasks(displayId = null).filter { sameApp(it, packageName) }.map {
            LaunchRoutePolicy.TaskRoute(idField.getInt(it), displayField.getInt(it), visibleField.getBoolean(it))
        }
    }

    private fun tasksOn(displayId: Int): List<Any> = queryTasks(displayId)

    /** displayId=null 查询全部显示；达到上限时无法排除截断，必须抛错而不是放行。 */
    private fun queryTasks(displayId: Int?): List<Any> {
        val methods = taskManager.javaClass.methods.filter { it.name == "getTasks" }
        val withDisplay = methods.firstOrNull { it.parameterTypes.size == 4 }
        val raw = if (withDisplay != null) {
            withDisplay.invoke(taskManager, MAX_TASKS, false, false, displayId ?: Display.INVALID_DISPLAY)
        } else {
            methods.first { it.parameterTypes.size == 3 }.invoke(taskManager, MAX_TASKS, false, false)
        } as List<*>
        if (raw.size >= MAX_TASKS) throw IllegalStateException("task enumeration may be truncated")
        val tasks = raw.filterNotNull()
        if (displayId == null) return tasks
        val displayField = TASK_INFO.getField("displayId")
        return tasks.filter { displayField.getInt(it) == displayId }
    }

    private fun moveTaskToDisplay(taskId: Int, targetDisplayId: Int): Boolean {
        val movedViaAtm = runCatching {
            val method = taskManager.javaClass.methods.firstOrNull {
                it.name == "moveRootTaskToDisplay" && it.parameterTypes.size == 2
            } ?: return@runCatching false
            method.invoke(taskManager, taskId, targetDisplayId)
            true
        }.getOrDefault(false)
        if (movedViaAtm) return true
        return runCommandSuccess("am", "display", "move-stack", taskId.toString(), targetDisplayId.toString())
    }

    private val inputService: Any? by lazy {
        runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "input") as? android.os.IBinder
                ?: return@runCatching null
            Class.forName("android.hardware.input.IInputManager\$Stub")
                .getMethod("asInterface", android.os.IBinder::class.java)
                .invoke(null, binder)
        }.getOrNull()
    }

    private fun obtainTouchEvent(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float): MotionEvent {
        val props = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            },
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
                size = 1f
            },
        )
        return MotionEvent.obtain(
            downTime, eventTime, action, 1, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
    }

    private fun injectEvent(
        event: InputEvent,
        displayId: Int,
        mode: Int = INJECT_MODE_WAIT_FOR_RESULT,
    ): Boolean {
        return try {
            InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, displayId)
            val service = inputService
            if (service != null) {
                service.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
                    .invoke(service, event, mode) as Boolean
            } else {
                val managerClass = runCatching {
                    Class.forName("android.hardware.input.InputManagerGlobal")
                }.getOrElse {
                    Class.forName("android.hardware.input.InputManager")
                }
                val manager = managerClass.getMethod("getInstance").invoke(null) ?: return false
                managerClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
                    .invoke(manager, event, mode) as Boolean
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun injectAsciiTextOnDisplay(displayId: Int, text: String): Boolean {
        if (text.any { it.code < 0x20 || it.code > 0x7E }) return false
        val kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        val events = kcm.getEvents(text.toCharArray()) ?: return false
        for (ev in events) {
            if (!injectEvent(ev, displayId)) return false
        }
        return true
    }

    private fun setImePolicyLocal(displayId: Int) {
        val service = Class.forName("android.view.WindowManagerGlobal")
            .getMethod("getWindowManagerService").invoke(null)!!
        service.javaClass.getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(service, displayId, IME_POLICY_LOCAL)
    }

    private fun setFullscreenWindowingMode(displayId: Int) {
        val ok = runCatching {
            val service = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService").invoke(null)!!
            val method = service.javaClass.methods.firstOrNull {
                it.name == "setWindowingMode" && it.parameterTypes.size == 2
            } ?: return@runCatching false
            method.invoke(service, displayId, WINDOWING_MODE_FULLSCREEN)
            true
        }.getOrDefault(false)
        if (!ok) {
            runCommandSuccess("wm", "set-display-windowing-mode", displayId.toString(), "fullscreen")
        }
    }

    private fun freezeVirtualDisplayRotation(displayId: Int, rotation: Int): Boolean {
        if (displayId == Display.DEFAULT_DISPLAY) return false
        val ok = runCatching {
            val service = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService").invoke(null)!!
            val method = service.javaClass.methods.firstOrNull {
                it.name == "freezeDisplayRotation" && it.parameterTypes.size == 2
            } ?: return@runCatching false
            method.invoke(service, displayId, rotation)
            true
        }.getOrDefault(false)
        if (ok) return true
        return runCommandSuccess("wm", "user-rotation", "-d", displayId.toString(), "lock", rotation.toString())
    }

    private fun readTaskRequestedOrientation(task: Any): Int = runCatching {
        val topActivityInfo = TASK_INFO.getField("topActivityInfo").get(task) ?: return@runCatching -1
        topActivityInfo.javaClass.getField("screenOrientation").getInt(topActivityInfo)
    }.getOrDefault(-1)

    private fun readLetterboxBounds(task: Any): Rect? = runCatching {
        val field = TASK_INFO.fields.firstOrNull { it.name == "appCompatTaskInfo" } ?: return@runCatching null
        val compat = field.get(task) ?: return@runCatching null
        val rectMethod = compat.javaClass.methods.firstOrNull { it.name == "getTopActivityLetterboxBounds" }
        rectMethod?.invoke(compat) as? Rect
    }.getOrNull()

    override fun installApkFromFd(apkFd: ParcelFileDescriptor?, apkSize: Long): String {
        if (apkFd == null || apkSize <= 0L || apkSize > 100L * 1024L * 1024L) {
            runCatching { apkFd?.close() }
            return "err:invalid_apk_fd"
        }
        return try {
            val process = ProcessBuilder("pm", "install", "-r", "-S", apkSize.toString())
                .redirectErrorStream(true)
                .start()
            val outBuf = StringBuilder()
            val outReader = Thread {
                runCatching {
                    process.inputStream.bufferedReader().use { br ->
                        val chunk = CharArray(1024)
                        while (outBuf.length < 4096) {
                            val n = br.read(chunk)
                            if (n <= 0) break
                            outBuf.append(chunk, 0, n)
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            ParcelFileDescriptor.AutoCloseInputStream(apkFd).use { input ->
                process.outputStream.use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                    }
                    output.flush()
                }
            }
            val finished = process.waitFor(45L, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return "err:install_timeout"
            }
            outReader.join(1000L)
            val text = outBuf.toString().trim()
            if (process.exitValue() == 0 && text.contains("Success", ignoreCase = true)) {
                // 安装成功后 App 进程会被系统重启；由存活于 uid 2000 的 Helper 自动拉起新版服务与首页。
                Thread {
                    SystemClock.sleep(900L)
                    runCommandSuccess(
                        "am", "start-foreground-service",
                        "-n", "com.tianshangfei.mobileuse/.MobileUseForegroundService",
                    )
                    runCommandSuccess(
                        "am", "start",
                        "-n", "com.tianshangfei.mobileuse/.MainActivity",
                    )
                }.apply { isDaemon = true; start() }
                "ok"
            } else {
                "err:${text.ifBlank { "exit=${process.exitValue()}" }}"
            }
        } catch (t: Throwable) {
            runCatching { apkFd.close() }
            "err:${t.javaClass.simpleName}:${t.message.orEmpty()}"
        }
    }

    // A separate local-only call. No phone data is added to Relay diagnostics.
    override fun callAudioPreflight(): String = CallAudioProbe.inspect(context).toString()

    override fun collectDiagnostics(): String {
        val root = JSONObject()
        root.put("helperPid", Process.myPid())
        root.put("helperCpuMs", Process.getElapsedCpuTime())
        root.put("helperTopThreads", ThermalDiagnostics.collectSelfTopThreads(10))

        val dispArr = JSONArray()
        val ids = synchronized(displays) { displays.keys.toList() }
        for (id in ids) {
            val d = JSONObject().put("displayId", id)
            runCatching {
                val pkgs = tasksOn(id).mapNotNull { taskPackageName(it) }.distinct()
                d.put("packages", JSONArray(pkgs))
            }
            dispArr.put(d)
        }
        root.put("virtualDisplays", dispArr)

        // 1. 整机 CPU 占用前 15 进程（固定只读命令，3 秒超时，严格截断）
        val topOut = runCommandOutput(3L, "top", "-b", "-n", "1", "-m", "15")
            .ifBlank { runCommandOutput(3L, "top", "-b", "-n", "1") }
        val topLines = topOut.lines()
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
            .take(26)
        root.put("top", JSONArray(topLines))

        // 2. 活跃 WakeLocks 摘要（只提取 Wake Locks 段，最多 25 行）
        val powerOut = runCommandOutput(3L, "dumpsys", "power")
        val wakeLocks = extractSectionLines(powerOut, "Wake Locks:", maxLines = 25)
        root.put("wakeLocks", JSONArray(wakeLocks))

        // 3. 系统温控与热点传感器摘要（优先 dumpsys thermalservice，辅助读取 /sys/class/thermal）
        val thermalOut = runCommandOutput(3L, "dumpsys", "thermalservice")
        val thermalLines = thermalOut.lines()
            .map { it.trim() }
            .filter {
                it.contains("Temperature{") ||
                    it.startsWith("CurrentStatus:") ||
                    it.startsWith("Thermal Status:") ||
                    it.contains("mType=3") || // SKIN
                    it.contains("mType=2") || // BATTERY
                    it.contains("mType=0") || // CPU
                    it.contains("mType=1")    // GPU
            }
            .take(24)
        root.put("thermalService", JSONArray(thermalLines))

        val sysThermal = JSONArray()
        runCatching {
            val dir = File("/sys/class/thermal")
            dir.listFiles()?.filter { it.name.startsWith("thermal_zone") }?.sortedBy { it.name }?.forEach { zone ->
                if (sysThermal.length() >= 16) return@forEach
                val type = runCatching { File(zone, "type").readText().trim() }.getOrDefault("")
                val rawTemp = runCatching { File(zone, "temp").readText().trim().toLongOrNull() }.getOrNull() ?: return@forEach
                val tempC = if (rawTemp > 1000L) rawTemp / 1000.0 else rawTemp.toDouble()
                if (tempC in 10.0..120.0 && (type.contains("cpu", true) || type.contains("gpu", true) ||
                        type.contains("skin", true) || type.contains("batt", true) ||
                        type.contains("soc", true) || type.contains("quiet", true))
                ) {
                    sysThermal.put(JSONObject().put("zone", type).put("tempC", (tempC * 10).toInt() / 10.0))
                }
            }
        }
        if (sysThermal.length() > 0) root.put("thermalZones", sysThermal)

        return root.toString()
    }

    private fun extractSectionLines(raw: String, headerPrefix: String, maxLines: Int): List<String> {
        val result = mutableListOf<String>()
        var inSection = false
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (!inSection) {
                if (trimmed.startsWith(headerPrefix)) {
                    inSection = true
                    result.add(trimmed)
                }
            } else {
                if (trimmed.isEmpty() || (!line.startsWith(" ") && !line.startsWith("\t"))) {
                    break
                }
                result.add(trimmed)
                if (result.size >= maxLines) break
            }
        }
        return result
    }

    private fun runCommandOutput(timeoutSec: Long, vararg args: String): String = runCatching {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        val buf = StringBuilder()
        val readerThread = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { br ->
                    val chunk = CharArray(2048)
                    while (buf.length < 24_000) {
                        val n = br.read(chunk)
                        if (n <= 0) break
                        buf.append(chunk, 0, n)
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        readerThread.join(500L)
        buf.toString()
    }.getOrDefault("")

    private fun runCommandSuccess(vararg args: String): Boolean = runCatching {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        if (process.waitFor(START_COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.exitValue() == 0
        } else {
            process.destroyForcibly()
            false
        }
    }.getOrDefault(false)

    companion object {
        const val START_OK = 0
        const val START_IN_USE_ON_MAIN = 1
        const val START_NOT_FOUND = 2
        const val START_ERROR = 3
        const val START_DISPLAY_INVALID = 4
        const val START_MAIN_UNKNOWN = 5
        const val START_ROUTE_UNVERIFIED = 6
        const val START_INSTANCE_LIMIT = 7
        const val START_INSTANCE_UNAVAILABLE = 8
        const val START_ROUTE_UNCERTAIN = 9
        private const val USER_CURRENT = -2
        private const val PER_USER_RANGE = 100_000
        private const val MAX_TASKS = 100
        private const val START_COMMAND_TIMEOUT_SECONDS = 10L
        private const val ROUTE_VERIFY_ATTEMPTS = 45
        private const val ROUTE_VERIFY_INTERVAL_MS = 100L
        private const val TAP_DURATION_MS = 45L
        private const val SWIPE_STEP_MS = 14L
        private const val INJECT_MODE_ASYNC = 0
        private const val INJECT_MODE_WAIT_FOR_RESULT = 2
        private const val IME_POLICY_LOCAL = 0
        private const val WINDOWING_MODE_FULLSCREEN = 1
        private val TASK_INFO: Class<*> by lazy { Class.forName("android.app.TaskInfo") }
        private val MAIN_SKIP_PACKAGES = setOf(
            "com.tianshangfei.mobileuse",
            "com.android.systemui",
            "com.miui.home",
            "com.android.launcher",
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
        )
    }
}
