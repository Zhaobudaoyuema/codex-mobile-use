package com.nami.mobileuse

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 单步动作执行器。
 * 关键:手势必须等待 GestureResultCallback,不能只把 dispatchGesture=true 当作执行完成。
 */
sealed class ExecuteResult {
    data class Completed(val changed: Boolean) : ExecuteResult()
    object Cancelled : ExecuteResult()
    data class Failed(val code: String, val message: String) : ExecuteResult()
}

sealed class InputResult {
    object Verified : InputResult()
    object Rejected : InputResult()
    object Unknown : InputResult()
}

class ActionExecutor(private val service: AccessibilityService) {

    fun tap(x: Float, y: Float): ExecuteResult {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 60)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchBlocking(gesture)
    }

    fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): ExecuteResult {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchBlocking(gesture)
    }

    fun back(): ExecuteResult {
        return if (service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) {
            ExecuteResult.Completed(changed = true)
        } else {
            ExecuteResult.Failed("exec_failed", "performGlobalAction(BACK) returned false")
        }
    }

    /** ACTION_SET_TEXT 优先;无焦点可编辑节点返回 Unknown(P1 用受控 IME 兜底)。 */
    fun inputText(text: String): InputResult {
        val root = service.rootInActiveWindow ?: return InputResult.Unknown
        val node = findFocusedEditable(root) ?: return InputResult.Unknown
        val ok = setText(node, text)
        return if (ok) InputResult.Verified else InputResult.Rejected
    }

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
        val handler = Handler(Looper.getMainLooper())

        val accepted = service.dispatchGesture(gesture, callback, handler)
        if (!accepted) {
            return ExecuteResult.Failed("exec_failed", "dispatchGesture rejected")
        }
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
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text,
            )
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
    }
}