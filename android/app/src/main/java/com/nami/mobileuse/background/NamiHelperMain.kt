/*
 * 助手交接方式改编自 Mika (https://github.com/wangzan101/Mika)，Mika ebb0e44。
 * Copyright 2026 wangzan101
 * Licensed under the Apache License, Version 2.0.
 * 本版不自动恢复 App、不改系统设置；App 退出即释放显示并结束 helper。
 */
package com.nami.mobileuse.background

import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Process
import kotlin.system.exitProcess

/** 由手机内无线 ADB 或可选电脑 adb shell 使用 app_process 启动，口令只从 stdin 读取。 */
object NamiHelperMain {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size != 3) exitProcess(2)
        val packageName = args[0]
        val appUid = args[1].toIntOrNull() ?: exitProcess(2)
        val expectedCert = args[2]
        val nonce = runCatching { System.`in`.bufferedReader().readLine()?.trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: exitProcess(2)
        runCatching { System.`in`.close() }

        Looper.prepareMainLooper()
        val context = ShellContext.create()
        val installed = runCatching {
            context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }.getOrNull() ?: exitProcess(3)
        val signers = installed.signingInfo?.apkContentsSigners
        val actualCert = signers?.singleOrNull()?.toByteArray()?.let { BackgroundHelperHub.certificatePin(it) }
        if (installed.applicationInfo?.uid != appUid || actualCert != expectedCert) exitProcess(3)

        val service = NamiShellService(allowedUid = appUid)
        val extras = Bundle().apply {
            putString(BackgroundHelperHub.KEY_NONCE, nonce)
            putBinder(BackgroundHelperHub.KEY_BINDER, service)
            putInt(BackgroundHelperHub.KEY_REPORTED_UID, Process.myUid())
            putInt(BackgroundHelperHub.KEY_REPORTED_PID, Process.myPid())
            putString(BackgroundHelperHub.KEY_APK, System.getProperty("java.class.path"))
        }
        val response = runCatching {
            context.contentResolver.call(
                Uri.parse("content://${BackgroundHelperHub.AUTHORITY}"),
                BackgroundHelperHub.METHOD_ATTACH,
                null,
                extras,
            )
        }.getOrNull()
        if (response?.getBoolean(BackgroundHelperHub.KEY_ACCEPTED) != true) {
            service.releaseAll()
            exitProcess(4)
        }
        val appToken = response.getBinder(BackgroundHelperHub.KEY_APP_TOKEN) ?: exitProcess(4)
        try {
            appToken.linkToDeath({
                service.releaseAll()
                exitProcess(0)
            }, 0)
        } catch (_: Throwable) {
            service.releaseAll()
            exitProcess(4)
        }
        Looper.loop()
    }
}
