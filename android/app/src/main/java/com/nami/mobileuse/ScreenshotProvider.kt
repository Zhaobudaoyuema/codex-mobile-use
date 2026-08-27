package com.nami.mobileuse

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * API 30+ 内存截图,不落盘。FLAG_SECURE 明确失败。
 *
 * - API 34+:ScreenshotResult.getBitmap()。
 * - API 31-33:getHardwareBuffer() → Bitmap.wrapHardwareBuffer → copy。
 * - API 30:无像素访问 API,反射尝试;失败即返回 Unsupported,不伪报成功。
 */
sealed class CaptureResult {
    data class Success(val bitmap: Bitmap) : CaptureResult()
    object FlagSecure : CaptureResult()
    object Unsupported : CaptureResult()
    object Failed : CaptureResult()
}

object ScreenshotProvider {

    fun capture(service: AccessibilityService): CaptureResult {
        if (Build.VERSION.SDK_INT < 30) return CaptureResult.Unsupported

        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<CaptureResult>()

        service.takeScreenshot(
            Display.DEFAULT_DISPLAY,
            service.mainExecutor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val bitmap = resultToBitmap(result)
                    resultRef.set(
                        if (bitmap != null) CaptureResult.Success(bitmap)
                        else CaptureResult.FlagSecure,
                    )
                    latch.countDown()
                }

                override fun onFailure(errorCode: Int) {
                    // 安全窗口 / 无权访问 => FLAG_SECURE 明确失败;其余失败不伪报。
                    resultRef.set(
                        if (errorCode == 6 /* ERROR_TAKE_SCREENSHOT_SECURE_WINDOW */ ||
                            errorCode == 4 /* ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS */
                        ) CaptureResult.FlagSecure else CaptureResult.Failed,
                    )
                    latch.countDown()
                }
            },
        )

        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        return resultRef.get() ?: CaptureResult.Failed
    }

    private fun resultToBitmap(result: AccessibilityService.ScreenshotResult): Bitmap? {
        if (Build.VERSION.SDK_INT >= 34) {
            return result.bitmap
        }
        // API 31-33:HardwareBuffer → Bitmap。
        if (Build.VERSION.SDK_INT >= 31) {
            val buffer = result.hardwareBuffer ?: return null
            val wrapped = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return null
            return wrapped.copy(Bitmap.Config.ARGB_8888, false)
        }
        // API 30:反射 getHardwareBuffer(可能不存在)。
        val buffer = reflectiveHardwareBuffer(result) ?: return null
        val wrapped = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return null
        return wrapped.copy(Bitmap.Config.ARGB_8888, false)
    }

    private fun reflectiveHardwareBuffer(result: AccessibilityService.ScreenshotResult): android.hardware.HardwareBuffer? {
        return try {
            val m: Method = AccessibilityService.ScreenshotResult::class.java
                .getMethod("getHardwareBuffer")
            m.invoke(result) as? android.hardware.HardwareBuffer
        } catch (_: Throwable) {
            null
        }
    }
}