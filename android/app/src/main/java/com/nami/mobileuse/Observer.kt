package com.nami.mobileuse

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Base64
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import com.nami.mobileuse.core.Redaction
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * 屏幕观察器:多窗口节点树 + 屏幕元数据 + (可选)API30 内存截图。
 * 节点树在序列化前经 Redaction 脱敏;截图不落盘。
 */
class Observer(private val service: AccessibilityService) {

    fun observe(includeScreenshot: Boolean = true): JSONObject {
        nodesVisited = 0
        val result = JSONObject()
        result.put("snapshotId", "snap-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16))
        result.put("package", currentPackage() ?: "")

        val dm = service.resources.displayMetrics
        result.put("displayWidth", dm.widthPixels)
        result.put("displayHeight", dm.heightPixels)
        result.put("rotation", currentRotation())

        val nodes = JSONArray()
        for (root in windowRoots()) {
            if (nodesVisited >= MAX_NODES) break
            nodes.put(Redaction.redactTree(buildNode(root, 0)))
        }
        result.put("nodes", nodes)
        result.put("nodeCount", nodesVisited)
        result.put("truncated", nodesVisited >= MAX_NODES)

        if (includeScreenshot) {
            val shot = ScreenshotProvider.capture(service)
            when (shot) {
                is CaptureResult.Success -> result.put("screenshot", encodeScreenshot(shot.bitmap))
                else -> result.put("screenshot", JSONObject.NULL)
            }
        }
        return result
    }

    fun currentPackageOrNull(): String? = currentPackage()

    private fun windowRoots(): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        val windows = service.windows
        if (windows != null) {
            for (w in windows) {
                w.root?.let { roots.add(it) }
            }
        }
        if (roots.isEmpty()) {
            service.rootInActiveWindow?.let { roots.add(it) }
        }
        return roots
    }

    private fun currentPackage(): String? {
        service.windows?.firstOrNull()?.root?.packageName?.let { return it.toString() }
        return service.rootInActiveWindow?.packageName?.toString()
    }

    private fun currentRotation(): Int {
        return try {
            val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.defaultDisplay.rotation
        } catch (_: Throwable) {
            0
        }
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
        val obj = JSONObject()
        obj.put("mimeType", "image/jpeg")
        obj.put("base64", b64)
        obj.put("width", bitmap.width)
        obj.put("height", bitmap.height)
        return obj
    }

    companion object {
        private const val MAX_DEPTH = 60
        private const val MAX_NODES = 2000
    }

    private var nodesVisited = 0
}
