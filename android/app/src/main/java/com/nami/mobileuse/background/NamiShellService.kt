/*
 * 虚拟屏与显示路由思路改编自 Mika (https://github.com/wangzan101/Mika)，Mika ebb0e44。
 * Copyright 2026 wangzan101
 * Licensed under the Apache License, Version 2.0.
 * 本文件由天上飞裁剪并修改，仅含小型显示接口，不含 Mika Agent、任意命令、解锁或剪贴板能力。
 */
package com.nami.mobileuse.background

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Build
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.Surface
import com.nami.mobileuse.core.BackgroundPolicy
import com.nami.mobileuse.core.LaunchRoutePolicy
import com.nami.mobileuse.core.TrustedVirtualDisplayFlags
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** 常驻于 ADB shell(uid 2000)进程的最小虚拟屏服务。 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class NamiShellService(private val allowedUid: Int) : INamiShell.Stub() {
    private val context: Context = ShellContext.create()
    private val displayManager: DisplayManager = DisplayManager::class.java
        .getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(context)
    private val displays = HashMap<Int, VirtualDisplay>()
    private val launchLock = Any()
    private val myUser = allowedUid / PER_USER_RANGE
    private val taskManager: Any by lazy {
        Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
    }

    override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        if (Build.VERSION.SDK_INT < 34 || width <= 0 || height <= 0 || dpi <= 0) return -1
        var display: VirtualDisplay? = null
        return try {
            val created = displayManager.createVirtualDisplay(
                "nami-background",
                width,
                height,
                dpi,
                surface,
                TrustedVirtualDisplayFlags.forAndroid14(),
            )
            display = created
            val id = created.display.displayId
            // 输入法必须留在目标屏；配置失败就销毁屏，不尝试主屏或非可信屏降级。
            setImePolicyLocal(id)
            synchronized(displays) { displays[id] = created }
            id
        } catch (_: Throwable) {
            display?.release()
            -1
        }
    }

    override fun releaseDisplay(displayId: Int) {
        synchronized(displays) { displays.remove(displayId) }?.release()
    }

    override fun launchApp(displayId: Int, packageName: String): Int = synchronized(launchLock) {
        if (!ownDisplay(displayId)) return START_DISPLAY_INVALID
        when (visibleOnMainScreen(packageName)) {
            BackgroundPolicy.MAIN_VISIBLE -> return START_IN_USE_ON_MAIN
            BackgroundPolicy.MAIN_UNKNOWN -> return START_MAIN_UNKNOWN
        }
        val before = try {
            taskRoutes(packageName)
        } catch (_: Throwable) {
            return START_ROUTE_UNVERIFIED
        }
        val intent = try {
            context.packageManager.getLaunchIntentForPackage(packageName)
        } catch (_: Throwable) {
            null
        } ?: return START_NOT_FOUND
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
            val component = intent.component?.flattenToShortString() ?: return START_NOT_FOUND
            runCatching {
                val process = ProcessBuilder("am", "start", "--display", displayId.toString(), "-n", component)
                    .redirectErrorStream(true).start()
                if (process.waitFor(START_COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.exitValue() == 0
                } else {
                    process.destroyForcibly()
                    false
                }
            }.getOrDefault(false)
        }
        if (!started) return START_ERROR

        // 启动是异步的：短暂等待任务出现，并核实没有新建或移动到其它屏的同包任务。
        repeat(ROUTE_VERIFY_ATTEMPTS) {
            val after = try {
                taskRoutes(packageName)
            } catch (_: Throwable) {
                return START_ROUTE_UNVERIFIED
            }
            if (LaunchRoutePolicy.verified(before, after, displayId)) return START_OK
            SystemClock.sleep(ROUTE_VERIFY_INTERVAL_MS)
        }
        START_ROUTE_UNVERIFIED
    }

    /** 0=主屏无可见同包任务，1=可见，-1=无法确认；调用方必须把 -1 当拒绝。 */
    override fun visibleOnMainScreen(packageName: String): Int = try {
        // 不用“第一个任务”猜测可见性，否则分屏可见 App 会被漏掉。
        val visibleField = TASK_INFO.getField("isVisible")
        val inUse = tasksOn(Display.DEFAULT_DISPLAY).any { task ->
            sameApp(task, packageName) && visibleField.getBoolean(task)
        }
        if (inUse) BackgroundPolicy.MAIN_VISIBLE else BackgroundPolicy.MAIN_CLEAR
    } catch (_: Throwable) {
        BackgroundPolicy.MAIN_UNKNOWN
    }

    override fun injectBack(displayId: Int): Boolean {
        if (!ownDisplay(displayId)) return false
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0).apply {
            source = InputDevice.SOURCE_KEYBOARD
        }
        val up = KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0).apply {
            source = InputDevice.SOURCE_KEYBOARD
        }
        if (!inject(down, displayId)) return false
        return inject(up, displayId)
    }

    override fun identity(): IntArray = intArrayOf(Process.myUid(), Process.myPid())

    override fun releaseAll() {
        synchronized(displays) { displays.values.toList().also { displays.clear() } }.forEach { it.release() }
    }

    override fun shutdown() {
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

    private fun inject(event: KeyEvent, displayId: Int): Boolean = try {
        event.javaClass.getMethod("setDisplayId", Int::class.java).invoke(event, displayId)
        val managerClass = Class.forName("android.hardware.input.InputManager")
        val manager = managerClass.getMethod("getInstance").invoke(null)!!
        managerClass.getMethod("injectInputEvent", android.view.InputEvent::class.java, Int::class.java)
            .invoke(manager, event, INJECT_MODE_WAIT_FOR_RESULT) as Boolean
    } catch (_: Throwable) {
        false
    }

    private fun setImePolicyLocal(displayId: Int) {
        val service = Class.forName("android.view.WindowManagerGlobal")
            .getMethod("getWindowManagerService").invoke(null)!!
        service.javaClass.getMethod("setDisplayImePolicy", Int::class.java, Int::class.java)
            .invoke(service, displayId, IME_POLICY_LOCAL)
    }

    companion object {
        const val START_OK = 0
        const val START_IN_USE_ON_MAIN = 1
        const val START_NOT_FOUND = 2
        const val START_ERROR = 3
        const val START_DISPLAY_INVALID = 4
        const val START_MAIN_UNKNOWN = 5
        const val START_ROUTE_UNVERIFIED = 6
        private const val USER_CURRENT = -2
        private const val PER_USER_RANGE = 100_000
        private const val MAX_TASKS = 100
        private const val START_COMMAND_TIMEOUT_SECONDS = 10L
        private const val ROUTE_VERIFY_ATTEMPTS = 20
        private const val ROUTE_VERIFY_INTERVAL_MS = 100L
        private const val INJECT_MODE_WAIT_FOR_RESULT = 2
        private const val IME_POLICY_LOCAL = 0
        private val TASK_INFO: Class<*> by lazy { Class.forName("android.app.TaskInfo") }
    }
}
