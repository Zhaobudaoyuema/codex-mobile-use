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

    fun capture(service: AccessibilityService, displayId: Int = Display.DEFAULT_DISPLAY): CaptureResult {
        if (Build.VERSION.SDK_INT < 30) return CaptureResult.Unsupported

        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<CaptureResult>()

        try {
            service.takeScreenshot(
                displayId,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        try {
                            val bitmap = resultToBitmap(result)
                            resultRef.set(
                                if (bitmap != null) CaptureResult.Success(bitmap)
                                else CaptureResult.Failed,
                            )
                        } catch (_: Throwable) {
                            resultRef.set(CaptureResult.Failed)
                        } finally {
                            latch.countDown()
                        }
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
        } catch (_: SecurityException) {
            return CaptureResult.Failed
        } catch (_: IllegalStateException) {
            return CaptureResult.Failed
        }

        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        return resultRef.get() ?: CaptureResult.Failed
    }

    private fun resultToBitmap(result: AccessibilityService.ScreenshotResult): Bitmap? {
        // 统一走 HardwareBuffer → Bitmap(API 31+);API 30 反射兜底。
        val buffer = if (Build.VERSION.SDK_INT >= 31) result.hardwareBuffer else reflectiveHardwareBuffer(result)
        if (buffer == null) return null
        var wrapped: Bitmap? = null
        return try {
            wrapped = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
            wrapped?.copy(Bitmap.Config.ARGB_8888, false)
        } finally {
            wrapped?.recycle()
            buffer.close()
        }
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
