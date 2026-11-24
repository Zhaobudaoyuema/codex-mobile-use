package com.nami.mobileuse

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.nami.mobileuse.core.ActionOps
import com.nami.mobileuse.core.ExecuteResult
import com.nami.mobileuse.core.InputResult
import com.nami.mobileuse.core.shouldClearTemporaryClipboard
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 单步动作执行器；手势和输入节点都绑定同一个 displayId。 */
class ActionExecutor(
    private val service: AccessibilityService,
    private val observer: Observer,
    private val displayIdProvider: () -> Int = { Display.DEFAULT_DISPLAY },
    private val backgroundBack: (() -> ExecuteResult)? = null,
) : ActionOps {
    private var temporaryClipLabel: String? = null

    override fun tap(x: Float, y: Float): ExecuteResult {
        val path = Path().apply { moveTo(x, y) }
        return dispatchStroke(GestureDescription.StrokeDescription(path, 0, 60))
    }

    override fun longPress(x: Float, y: Float, durationMs: Long): ExecuteResult {
        val path = Path().apply { moveTo(x, y) }
        return dispatchStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
    }

    override fun clipboardSet(text: String): ExecuteResult {
        if (displayIdProvider() != Display.DEFAULT_DISPLAY) return unsupportedGlobal("clipboard")
        return try {
            val manager = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val label = "nami-temporary-${java.util.UUID.randomUUID()}"
            val clip = ClipData.newPlainText(label, text)
            if (Build.VERSION.SDK_INT >= 33) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            manager.setPrimaryClip(clip)
            temporaryClipLabel = label
            ExecuteResult.Completed(changed = true)
        } catch (_: Exception) {
            ExecuteResult.Failed("exec_failed", "clipboard write failed")
        }
    }

    override fun clipboardClear(): ExecuteResult {
        if (displayIdProvider() != Display.DEFAULT_DISPLAY) return unsupportedGlobal("clipboard")
        return try {
            val manager = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val label = temporaryClipLabel
            val owned = shouldClearTemporaryClipboard(label, manager.primaryClipDescription?.label?.toString())
            if (owned) manager.clearPrimaryClip()
            temporaryClipLabel = null
            ExecuteResult.Completed(changed = owned)
        } catch (_: Exception) {
            ExecuteResult.Failed("exec_failed", "clipboard clear failed")
        }
    }

    override fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): ExecuteResult {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        return dispatchStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
    }

    override fun back(): ExecuteResult {
        backgroundBack?.let { return it() }
        if (displayIdProvider() != Display.DEFAULT_DISPLAY) return unsupportedGlobal("BACK")
        return performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK, "BACK")
    }

    override fun home(): ExecuteResult = performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME, "HOME")
    override fun recents(): ExecuteResult = performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS, "RECENTS")
    override fun notifications(): ExecuteResult =
        performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "NOTIFICATIONS")
    override fun quickSettings(): ExecuteResult =
        performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS, "QUICK_SETTINGS")

    private fun performGlobalAction(action: Int, name: String): ExecuteResult {
        if (displayIdProvider() != Display.DEFAULT_DISPLAY) return unsupportedGlobal(name)
        return if (service.performGlobalAction(action)) {
            ExecuteResult.Completed(changed = true)
        } else {
            ExecuteResult.Failed("exec_failed", "performGlobalAction($name) returned false")
        }
    }

    override fun inputText(text: String): InputResult {
        val roots = observer.windowRoots(displayIdProvider())
        if (roots.isEmpty()) return InputResult.Unknown
        for (root in roots) {
            val node = findFocusedEditable(root) ?: continue
            return if (setText(node, text)) InputResult.Verified else InputResult.Rejected
        }
        return InputResult.Unknown
    }

    private fun dispatchStroke(stroke: GestureDescription.StrokeDescription): ExecuteResult {
        val displayId = displayIdProvider()
        if (displayId < 0) return ExecuteResult.Failed("display_unavailable", "target display unavailable")
        val builder = GestureDescription.Builder().addStroke(stroke)
        if (Build.VERSION.SDK_INT >= 34) {
            builder.setDisplayId(displayId)
        } else if (displayId != Display.DEFAULT_DISPLAY) {
            return ExecuteResult.Failed("display_unavailable", "display gestures require Android 14+")
        }
        return dispatchBlocking(builder.build())
    }

    private fun unsupportedGlobal(name: String): ExecuteResult = ExecuteResult.Failed(
        "unsupported_background_action",
        "$name is unavailable on a background display",
    )

    private fun dispatchBlocking(gesture: GestureDescription): ExecuteResult {
        val latch = CountDownLatch(1)
        val result = AtomicReference<ExecuteResult>()
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                result.set(ExecuteResult.Completed(changed = true))
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                result.set(ExecuteResult.Cancelled)
                latch.countDown()
            }
        }
        val accepted = service.dispatchGesture(gesture, callback, Handler(Looper.getMainLooper()))
        if (!accepted) return ExecuteResult.Failed("exec_failed", "dispatchGesture rejected")
        latch.await(5, TimeUnit.SECONDS)
        return result.get() ?: ExecuteResult.Cancelled
    }

    private fun findFocusedEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isFocused && node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findFocusedEditable(child)?.let { return it }
        }
        return null
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val bundle = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
    }
}
