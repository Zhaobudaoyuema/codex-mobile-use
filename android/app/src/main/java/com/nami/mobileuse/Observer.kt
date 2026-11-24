package com.nami.mobileuse

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.nami.mobileuse.core.DisplayMode
import com.nami.mobileuse.core.ExecutionTarget
import com.nami.mobileuse.core.Redaction
import com.nami.mobileuse.core.WindowRouting
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

class ObservationTargetUnavailable(displayId: Int) :
    IllegalStateException("no accessibility window on display $displayId")

/** 多窗口观察器。指定虚拟屏时只读该屏，绝不回退到活动主窗口。 */
class Observer(
    private val service: AccessibilityService,
    private val backgroundCapture: () -> CaptureResult = { CaptureResult.Failed },
) {
    fun observe(
        includeScreenshot: Boolean = true,
        target: ExecutionTarget = ExecutionTarget(DisplayMode.FOREGROUND),
        displayId: Int = Display.DEFAULT_DISPLAY,
        targetWidth: Int? = null,
        targetHeight: Int? = null,
    ): JSONObject {
        nodesVisited = 0
        val display = displaySnapshot(displayId)
        val roots = display.roots
        if (target.mode == DisplayMode.BACKGROUND && roots.isEmpty()) {
            throw ObservationTargetUnavailable(displayId)
        }
        val result = JSONObject()
        result.put("snapshotId", "snap-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16))
        result.put("package", display.primaryPackage ?: "")
        result.put("display", target.mode.wireValue)
        result.put("displayId", displayId)

        val dm = service.resources.displayMetrics
        result.put("displayWidth", targetWidth ?: dm.widthPixels)
        result.put("displayHeight", targetHeight ?: dm.heightPixels)
        result.put("rotation", currentRotation(displayId))

        val nodes = JSONArray()
        for (root in roots) {
            if (nodesVisited >= MAX_NODES) break
            nodes.put(Redaction.redactTree(buildNode(root, 0)))
        }
        result.put("nodes", nodes)
        result.put("nodeCount", nodesVisited)
        result.put("truncated", nodesVisited >= MAX_NODES)

        if (includeScreenshot) {
            val shot = if (target.mode == DisplayMode.BACKGROUND) {
                backgroundCapture()
            } else {
                ScreenshotProvider.capture(service, displayId)
            }
            when (shot) {
                is CaptureResult.Success -> {
                    try {
                        result.put("screenshot", encodeScreenshot(shot.bitmap))
                    } finally {
                        shot.bitmap.recycle()
                    }
                }
                CaptureResult.FlagSecure -> putScreenshotFailure(result, "flag_secure")
                CaptureResult.Unsupported -> putScreenshotFailure(result, "unsupported")
                CaptureResult.Failed -> putScreenshotFailure(result, "capture_failed")
            }
        }
        return result
    }

    fun currentPackageOrNull(displayId: Int = Display.DEFAULT_DISPLAY): String? =
        displaySnapshot(displayId).primaryPackage

    internal fun windowRoots(displayId: Int): List<AccessibilityNodeInfo> = displaySnapshot(displayId).roots

    private data class DisplaySnapshot(
        val roots: List<AccessibilityNodeInfo>,
        val primaryPackage: String?,
    )

    private fun displaySnapshot(displayId: Int): DisplaySnapshot {
        // getWindows() 只覆盖默认屏；必须直接读取指定 displayId 的全显示窗口列表。
        val windows = service.windowsOnAllDisplays.get(displayId).orEmpty()
            .sortedByDescending { it.layer }
        val rooted = windows.mapNotNull { window -> window.root?.let { window to it } }
        val facts = rooted.map { (window, root) ->
            WindowRouting.WindowFacts(
                layer = window.layer,
                isApplication = window.type == AccessibilityWindowInfo.TYPE_APPLICATION,
                packageName = root.packageName?.toString(),
            )
        }
        val roots = rooted.map { it.second }
        if (roots.isNotEmpty() || displayId != Display.DEFAULT_DISPLAY) {
            return DisplaySnapshot(roots, WindowRouting.primaryPackage(facts))
        }
        // 仅旧主屏模式保留活动窗口兼容路径；后台为空时绝不进入此分支。
        val active = service.rootInActiveWindow
        return DisplaySnapshot(listOfNotNull(active), active?.packageName?.toString())
    }

    private fun currentRotation(displayId: Int): Int = try {
        val manager = service.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        manager.getDisplay(displayId)?.rotation ?: -1
    } catch (_: Throwable) {
        -1
    }

    private fun buildNode(info: AccessibilityNodeInfo, depth: Int): JSONObject {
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

        val rect = Rect()
        info.getBoundsInScreen(rect)
        node.put(
            "bounds",
            JSONObject()
                .put("x1", rect.left).put("y1", rect.top)
                .put("x2", rect.right).put("y2", rect.bottom),
        )

        val children = JSONArray()
        nodesVisited += 1
        if (depth < MAX_DEPTH && nodesVisited < MAX_NODES) {
            for (i in 0 until info.childCount) {
                if (nodesVisited >= MAX_NODES) break
                val child = info.getChild(i) ?: continue
                children.put(buildNode(child, depth + 1))
            }
        }
        node.put("children", children)
        return node
    }

    private fun encodeScreenshot(bitmap: Bitmap): JSONObject {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out)
        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        return JSONObject()
            .put("mimeType", "image/jpeg")
            .put("base64", b64)
            .put("width", bitmap.width)
            .put("height", bitmap.height)
    }

    private fun putScreenshotFailure(result: JSONObject, reason: String) {
        result.put("screenshot", JSONObject.NULL)
        result.put("screenshotError", reason)
    }

    companion object {
        private const val MAX_DEPTH = 60
        private const val MAX_NODES = 2000
    }

    private var nodesVisited = 0
}
