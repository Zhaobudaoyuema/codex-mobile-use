package com.tianshangfei.mobileuse.background

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.graphics.Rect
import android.os.Bundle
import android.os.HandlerThread
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.tianshangfei.mobileuse.core.Redaction
import com.tianshangfei.mobileuse.core.WindowRouting
import org.json.JSONArray
import org.json.JSONObject

/**
 * 在 uid 2000 shell 进程内按需连接系统 UiAutomation，读完/输完立即断开。
 *
 * 严格使用 FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES，不压制手机上已有的其他无障碍服务；
 * 拿不到带 flags 的连接方法时直接报错，绝不退回 flags=0 的破坏性连接。
 * 绝不回退读取 Display.DEFAULT_DISPLAY。
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
internal object ShellUiAutomation {
    const val INPUT_VERIFIED = 0
    const val INPUT_REJECTED = 1
    const val INPUT_UNKNOWN = 2

    private const val MAX_DEPTH = 60
    private const val MAX_NODES = 2000
    private const val FLAG_DONT_SUPPRESS = UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES

    private val lock = Any()

    fun observeDisplay(displayId: Int): JSONObject? = synchronized(lock) {
        withAutomation { automation ->
            val windows = automation.windowsOnAllDisplays.get(displayId).orEmpty()
                .sortedByDescending { it.layer }
            val rooted = windows.mapNotNull { w -> w.root?.let { w to it } }
            if (rooted.isEmpty()) return@withAutomation null

            val facts = rooted.map { (window, root) ->
                WindowRouting.WindowFacts(
                    layer = window.layer,
                    isApplication = window.type == AccessibilityWindowInfo.TYPE_APPLICATION,
                    packageName = root.packageName?.toString(),
                )
            }
            val primaryPackage = WindowRouting.primaryPackage(facts) ?: ""
            var visited = 0
            fun buildNode(info: AccessibilityNodeInfo, depth: Int): JSONObject {
                val node = JSONObject()
                node.put("text", info.text?.toString() ?: "")
                node.put("contentDescription", info.contentDescription?.toString() ?: "")
                node.put("hint", info.hintText?.toString() ?: "")
                node.put("className", info.className?.toString() ?: "")
                node.put("viewId", info.viewIdResourceName ?: "")
                node.put("isPassword", info.isPassword)
                node.put("enabled", info.isEnabled)
                node.put("clickable", info.isClickable)
                node.put("scrollable", info.isScrollable)
                node.put("editable", info.isEditable)
                node.put("checkable", info.isCheckable)
                node.put("checked", info.isChecked)
                node.put("selected", info.isSelected)
                node.put("focused", info.isFocused)

                val rect = Rect()
                info.getBoundsInScreen(rect)
                node.put(
                    "bounds",
                    JSONObject()
                        .put("x1", rect.left).put("y1", rect.top)
                        .put("x2", rect.right).put("y2", rect.bottom),
                )

                val children = JSONArray()
                visited += 1
                if (depth < MAX_DEPTH && visited < MAX_NODES) {
                    for (i in 0 until info.childCount) {
                        if (visited >= MAX_NODES) break
                        val child = info.getChild(i) ?: continue
                        children.put(buildNode(child, depth + 1))
                    }
                }
                node.put("children", children)
                return node
            }

            val nodes = JSONArray()
            for ((_, root) in rooted) {
                if (visited >= MAX_NODES) break
                nodes.put(Redaction.redactTree(buildNode(root, 0)))
            }
            JSONObject()
                .put("package", primaryPackage)
                .put("nodes", nodes)
                .put("nodeCount", visited)
                .put("truncated", visited >= MAX_NODES)
        }
    }

    fun inputText(displayId: Int, text: String): Int = synchronized(lock) {
        withAutomation { automation ->
            val windows = automation.windowsOnAllDisplays.get(displayId).orEmpty()
                .sortedByDescending { it.layer }
            for (window in windows) {
                val root = window.root ?: continue
                val focused = findFocusedEditable(root) ?: continue
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                return@withAutomation if (ok) INPUT_VERIFIED else INPUT_REJECTED
            }
            INPUT_UNKNOWN
        } ?: INPUT_UNKNOWN
    }

    private fun findFocusedEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isFocused && node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findFocusedEditable(child)?.let { return it }
        }
        return null
    }

    private fun <T> withAutomation(block: (UiAutomation) -> T): T? {
        val thread = HandlerThread("tianshangfei-shell-uiautomation").apply { start() }
        var automation: UiAutomation? = null
        return try {
            automation = createAutomation(thread.looper) ?: return null
            if (!connectNonSuppressing(automation)) return null
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
            runCatching { automation.waitForIdle(200L, 1200L) }
            block(automation)
        } catch (_: Throwable) {
            null
        } finally {
            automation?.let { disconnectQuietly(it) }
            thread.quitSafely()
        }
    }

    private fun createAutomation(looper: Looper): UiAutomation? = runCatching {
        val connClass = Class.forName("android.app.UiAutomationConnection")
        val conn = connClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val iConnClass = Class.forName("android.app.IUiAutomationConnection")
        val ctor = UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, iConnClass)
        ctor.isAccessible = true
        ctor.newInstance(looper, conn)
    }.getOrNull()

    private fun connectNonSuppressing(automation: UiAutomation): Boolean = runCatching {
        val connectMethod = UiAutomation::class.java.getDeclaredMethod("connect", Int::class.javaPrimitiveType)
        connectMethod.isAccessible = true
        connectMethod.invoke(automation, FLAG_DONT_SUPPRESS)
        true
    }.getOrDefault(false)

    private fun disconnectQuietly(automation: UiAutomation) {
        runCatching {
            val disconnectMethod = UiAutomation::class.java.getDeclaredMethod("disconnect")
            disconnectMethod.isAccessible = true
            disconnectMethod.invoke(automation)
        }
    }
}
