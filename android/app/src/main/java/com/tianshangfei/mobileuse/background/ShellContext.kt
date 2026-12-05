/*
 * 改编自 Mika (https://github.com/wangzan101/Mika)，Mika ebb0e44。
 * Copyright 2026 wangzan101
 *
 * 原始 ShellContext 亦注明改编自 scrcpy：
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2024 Romain Vimont
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.tianshangfei.mobileuse.background

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.os.Build

/** shell 进程中的系统上下文；系统服务据此看到 com.android.shell 而非普通 App。 */
internal class ShellContext private constructor(base: Context) : ContextWrapper(base) {
    override fun getPackageName(): String = SHELL_PACKAGE
    override fun getOpPackageName(): String = SHELL_PACKAGE
    override fun getAttributionSource(): AttributionSource =
        AttributionSource.Builder(SHELL_UID).setPackageName(SHELL_PACKAGE).build()
    override fun getApplicationContext(): Context = this

    companion object {
        const val SHELL_PACKAGE = "com.android.shell"
        const val SHELL_UID = 2000

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        fun create(): Context {
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("currentActivityThread").invoke(null)
                ?: runCatching { at.getMethod("systemMain").invoke(null) }.getOrNull()
                ?: newActivityThread(at)
            val system = at.getDeclaredMethod("getSystemContext").invoke(thread) as Context
            val shellBase = runCatching {
                system.createPackageContext(SHELL_PACKAGE, Context.CONTEXT_IGNORE_SECURITY)
            }.getOrElse {
                patchContextPackageName(system)
                system
            }
            val context = ShellContext(shellBase)
            if (at.getDeclaredField("mInitialApplication").apply { isAccessible = true }.get(thread) == null) {
                runCatching {
                    val app = Instrumentation.newApplication(Application::class.java, context)
                    at.getDeclaredField("mInitialApplication").apply { isAccessible = true }.set(thread, app)
                }
            }
            return context
        }

        private fun patchContextPackageName(target: Context) {
            var cls: Class<*>? = target.javaClass
            while (cls != null && cls != Any::class.java) {
                val current = cls
                for (fieldName in arrayOf("mBasePackageName", "mOpPackageName")) {
                    runCatching {
                        current.getDeclaredField(fieldName).apply { isAccessible = true }.set(target, SHELL_PACKAGE)
                    }
                }
                cls = current.superclass
            }
        }

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
        private fun newActivityThread(at: Class<*>): Any {
            val thread = at.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            at.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
            at.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching {
                val controllerClass = Class.forName("android.app.ConfigurationController")
                val internalClass = Class.forName("android.app.ActivityThreadInternal")
                val controller = controllerClass.getDeclaredConstructor(internalClass)
                    .apply { isAccessible = true }.newInstance(thread)
                at.getDeclaredField("mConfigurationController").apply { isAccessible = true }
                    .set(thread, controller)
            }
            runCatching {
                val dataClass = Class.forName("android.app.ActivityThread\$AppBindData")
                val data = dataClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                dataClass.getDeclaredField("appInfo").apply { isAccessible = true }
                    .set(data, ApplicationInfo().apply { packageName = SHELL_PACKAGE })
                at.getDeclaredField("mBoundApplication").apply { isAccessible = true }.set(thread, data)
            }
            return thread
        }
    }
}
