/*
 * 助手交接方式改编自 Mika (https://github.com/wangzan101/Mika)。
 * Copyright 2026 wangzan101
 * Licensed under the Apache License, Version 2.0.
 * v0.9.0：用户主动关闭/暂停时立刻退出；若是误划后台或系统回收导致 App 意外死亡，
 * 先销毁虚拟屏并还原静音，再尝试拉起前台服务一次，由 App 走全新 nonce 流程重连。
 */
package com.tianshangfei.mobileuse.background

import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Process
import com.tianshangfei.mobileuse.core.IdleDisplayPolicy
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** 由手机内无线 ADB 或可选电脑 adb shell 使用 app_process 启动，口令只从 stdin 读取。 */
object FlyHelperMain {
    private const val FOREGROUND_SERVICE_COMPONENT = "com.tianshangfei.mobileuse/.MobileUseForegroundService"
    private const val ACTION_REVIVE = "com.tianshangfei.mobileuse.ACTION_REVIVE"

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size != 3) {
            System.err.println("HELPER_ERR:bad_args:${args.size}")
            exitProcess(2)
        }
        val packageName = args[0]
        val appUid = args[1].toIntOrNull() ?: run {
            System.err.println("HELPER_ERR:bad_uid")
            exitProcess(2)
        }
        val expectedCert = args[2]
        val nonce = runCatching { System.`in`.bufferedReader().readLine()?.trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: run {
            System.err.println("HELPER_ERR:empty_nonce")
            exitProcess(2)
        }
        runCatching { System.`in`.close() }

        try {
            Looper.prepareMainLooper()
            val context = ShellContext.create()
            val installed = runCatching {
                context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            }.getOrElse { t ->
                System.err.println("HELPER_ERR:pkg:${t.javaClass.simpleName}:${t.message}")
                exitProcess(3)
            }
            val signers = installed.signingInfo?.apkContentsSigners
            val actualCert = signers?.singleOrNull()?.toByteArray()?.let { BackgroundHelperHub.certificatePin(it) }
            if (installed.applicationInfo?.uid != appUid || actualCert != expectedCert) {
                System.err.println("HELPER_ERR:identity_mismatch:uid=${installed.applicationInfo?.uid}:expected=$appUid")
                exitProcess(3)
            }

            val service = FlyShellService(allowedUid = appUid, context = context)
            val extras = Bundle().apply {
                putString(BackgroundHelperHub.KEY_NONCE, nonce)
                putBinder(BackgroundHelperHub.KEY_BINDER, service)
                putInt(BackgroundHelperHub.KEY_REPORTED_UID, Process.myUid())
                putInt(BackgroundHelperHub.KEY_REPORTED_PID, Process.myPid())
                putString(BackgroundHelperHub.KEY_APK, System.getProperty("java.class.path"))
            }
            val response = try {
                context.contentResolver.call(
                    Uri.parse("content://${BackgroundHelperHub.AUTHORITY}"),
                    BackgroundHelperHub.METHOD_ATTACH,
                    null,
                    extras,
                )
            } catch (t: Throwable) {
                System.err.println("HELPER_ERR:provider_call:${t.javaClass.simpleName}:${t.message}")
                service.releaseAll()
                exitProcess(4)
            }
            if (response?.getBoolean(BackgroundHelperHub.KEY_ACCEPTED) != true) {
                val reason = response?.getString(BackgroundHelperHub.KEY_REASON) ?: "null_response"
                System.err.println("HELPER_ERR:rejected:$reason")
                service.releaseAll()
                exitProcess(4)
            }
            val appToken = response.getBinder(BackgroundHelperHub.KEY_APP_TOKEN) ?: run {
                System.err.println("HELPER_ERR:missing_app_token")
                service.releaseAll()
                exitProcess(4)
            }
            val keepAlive = response.getBoolean(BackgroundHelperHub.KEY_KEEP_ALIVE, true)
            try {
                appToken.linkToDeath({
                    // 无论是否保活，先释放虚拟屏并还原静音，避免挂着孤立虚拟屏。
                    service.releaseAll()
                    if (IdleDisplayPolicy.shouldReviveApp(service.explicitShutdown, keepAlive, attemptsUsed = 0)) {
                        reviveAppForegroundService()
                    }
                    exitProcess(0)
                }, 0)
            } catch (t: Throwable) {
                System.err.println("HELPER_ERR:link_death:${t.javaClass.simpleName}:${t.message}")
                service.releaseAll()
                exitProcess(4)
            }
            Looper.loop()
        } catch (t: Throwable) {
            System.err.println("HELPER_ERR:startup:${t.javaClass.simpleName}:${t.message}")
            exitProcess(5)
        }
    }

    private fun reviveAppForegroundService() {
        for (attempt in 0 until 2) {
            runCatching { Thread.sleep(IdleDisplayPolicy.reviveDelayMs(attempt)) }
            val started = runCatching {
                val proc = ProcessBuilder(
                    "am", "start-foreground-service",
                    "-n", FOREGROUND_SERVICE_COMPONENT,
                    "-a", ACTION_REVIVE,
                ).redirectErrorStream(true).start()
                if (proc.waitFor(5, TimeUnit.SECONDS)) proc.exitValue() == 0 else {
                    proc.destroyForcibly()
                    false
                }
            }.getOrDefault(false)
            if (started) return
        }
    }
}
