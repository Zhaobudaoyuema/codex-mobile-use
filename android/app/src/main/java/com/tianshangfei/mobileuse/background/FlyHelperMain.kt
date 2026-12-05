/*
 * 助手交接方式改编自 Mika (https://github.com/wangzan101/Mika)。
 * Copyright 2026 wangzan101
 * Licensed under the Apache License, Version 2.0.
 * v0.9.0：用户主动关闭/暂停时立刻退出；若是误划后台或系统回收导致 App 意外死亡，
 * 先销毁虚拟屏并还原静音，再尝试拉起前台服务一次，由 App 走全新 nonce 流程重连。
 */
package com.tianshangfei.mobileuse.background

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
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
                callProviderAsShell(
                    authority = BackgroundHelperHub.AUTHORITY,
                    method = BackgroundHelperHub.METHOD_ATTACH,
                    extras = extras,
                    userId = appUid / 100_000,
                )
            } catch (t: Throwable) {
                val root = t.cause ?: t
                System.err.println("HELPER_ERR:provider_call:${root.javaClass.simpleName}:${root.message}")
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
            // uid 2000 shell 进程不在 HyperOS Millet 墓碑冻结范围内：每 20 秒发一次同步 Binder 心跳，
            // 既能在内核层即时解冻被后台挂起的 App，又能保证单条 WebSocket 长连接 24 小时不断连。
            val targetUserId = appUid / 100_000
            Thread({
                while (!service.explicitShutdown && appToken.isBinderAlive) {
                    runCatching { Thread.sleep(20_000L) }
                    if (service.explicitShutdown || !appToken.isBinderAlive) break
                    runCatching {
                        callProviderAsShell(
                            authority = BackgroundHelperHub.AUTHORITY,
                            method = BackgroundHelperHub.METHOD_HEARTBEAT,
                            extras = Bundle(),
                            userId = targetUserId,
                        )
                    }
                }
            }, "tianshangfei-shell-keepalive").apply {
                isDaemon = true
                start()
            }
            Looper.loop()
        } catch (t: Throwable) {
            System.err.println("HELPER_ERR:startup:${t.javaClass.simpleName}:${t.message}")
            exitProcess(5)
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun callProviderAsShell(
        authority: String,
        method: String,
        extras: Bundle,
        userId: Int,
    ): Bundle? {
        val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
        val token: IBinder = Binder()
        val getExternal = am.javaClass.getMethod(
            "getContentProviderExternal",
            String::class.java,
            Int::class.javaPrimitiveType,
            IBinder::class.java,
            String::class.java,
        )
        val holder = getExternal.invoke(am, authority, userId, token, "*tianshangfei*")
            ?: throw IllegalStateException("provider holder is null for $authority")
        try {
            val provider = holder.javaClass.getField("provider").get(holder)
                ?: throw IllegalStateException("provider binder is null for $authority")
            val attr = AttributionSource.Builder(Process.myUid())
                .setPackageName(ShellContext.SHELL_PACKAGE)
                .build()
            val callMethod = provider.javaClass.methods.firstOrNull { m ->
                m.name == "call" &&
                    m.parameterTypes.size == 5 &&
                    m.parameterTypes[0] == AttributionSource::class.java
            } ?: throw NoSuchMethodException("IContentProvider.call(AttributionSource,...) not found")
            return callMethod.invoke(provider, attr, authority, method, null, extras) as? Bundle
        } finally {
            runCatching {
                am.javaClass.getMethod(
                    "removeContentProviderExternalAsUser",
                    String::class.java,
                    IBinder::class.java,
                    Int::class.javaPrimitiveType,
                ).invoke(am, authority, token, userId)
            }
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
