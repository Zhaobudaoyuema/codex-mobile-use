package com.tianshangfei.mobileuse.background

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.WindowManager
import com.tianshangfei.mobileuse.core.DisplayOrientationPolicy

sealed class CaptureResult {
    data class Success(val bitmap: Bitmap) : CaptureResult()
    object FlagSecure : CaptureResult()
    object Unsupported : CaptureResult()
    object Failed : CaptureResult()
}

/** App 侧的单个后台虚拟屏及 ImageReader 帧缓存；截图只保存在内存，并向悬浮小窗提供限频预览帧。 */
class BackgroundDisplayController(
    context: Context,
    private val hub: BackgroundHelperHub,
) {
    private val app = context.applicationContext
    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var reader: ImageReader? = null
    // 始终保留 rowStride 对应的完整缓存，只有 capture/preview 时才裁剪实际显示宽度。
    private var frame: Bitmap? = null
    private var hasFrame = false
    private var processScheduled = false
    private var lastProcessedAt = 0L
    private var lastPreviewAt = 0L
    private var lastTakeoverAt = 0L
    private val processRunnable = Runnable {
        processScheduled = false
        lastProcessedAt = SystemClock.uptimeMillis()
        processLatest()
    }

    @Volatile
    var displayId: Int? = null
        private set

    @Volatile
    var width: Int = 0
        private set

    @Volatile
    var height: Int = 0
        private set

    /** 仅在悬浮预览小窗展开时拉取缩略帧；收成小球时返回 false，零额外开销。 */
    @Volatile
    var previewSink: PreviewSink? = null

    /** 原地交互接管全屏窗活跃时拉取 30fps 高清帧。 */
    @Volatile
    var takeoverSink: PreviewSink? = null

    interface PreviewSink {
        fun isPreviewActive(): Boolean
        fun onPreviewFrame(bitmap: Bitmap)
    }

    fun latestFrameCopy(): Bitmap? = synchronized(lock) {
        val src = frame ?: return@synchronized null
        if (!hasFrame) return@synchronized null
        createPreviewThumbnailLocked(src)
    }

    fun ensureDisplay(): Int = synchronized(lock) {
        displayId?.let { return@synchronized it }
        if (Build.VERSION.SDK_INT < 34) throw IllegalStateException("Android 14+ required")
        val shell = hub.shellOrNull() ?: throw IllegalStateException("helper unavailable")
        val metrics = app.resources.displayMetrics
        val bounds = runCatching { app.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds }.getOrNull()
        val w = bounds?.width()?.takeIf { it > 0 } ?: metrics.widthPixels
        val h = bounds?.height()?.takeIf { it > 0 } ?: metrics.heightPixels
        val dpi = metrics.densityDpi
        require(w > 0 && h > 0 && dpi > 0) { "invalid display metrics" }

        val newThread = HandlerThread("tianshangfei-background-display").apply { start() }
        val newHandler = Handler(newThread.looper)
        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val id = try {
            shell.createDisplay(newReader.surface, w, h, dpi)
        } catch (t: Throwable) {
            newReader.close()
            newThread.quitSafely()
            throw t
        }
        if (id <= 0) {
            newReader.close()
            newThread.quitSafely()
            throw IllegalStateException("trusted virtual display creation failed")
        }
        thread = newThread
        handler = newHandler
        reader = newReader
        width = w
        height = h
        displayId = id
        lastProcessedAt = 0L
        lastPreviewAt = 0L
        lastTakeoverAt = 0L
        processScheduled = false
        newReader.setOnImageAvailableListener({ scheduleFrame() }, newHandler)
        id
    }

    fun capture(surfaceRotation: Int = DisplayOrientationPolicy.ROTATION_0): CaptureResult = synchronized(lock) {
        if (displayId == null) return CaptureResult.Failed
        val source = frame
        if (!hasFrame || source == null) return CaptureResult.Failed
        return try {
            val cropped = if (source.width == width) {
                source.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                Bitmap.createBitmap(source, 0, 0, width, height)
            }
            val degrees = DisplayOrientationPolicy.frameRotationDegrees(surfaceRotation)
            if (degrees == 0) {
                CaptureResult.Success(cropped)
            } else {
                val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
                val rotated = Bitmap.createBitmap(cropped, 0, 0, cropped.width, cropped.height, matrix, true)
                if (rotated !== cropped) cropped.recycle()
                CaptureResult.Success(rotated)
            }
        } catch (_: Throwable) {
            CaptureResult.Failed
        }
    }

    fun release() = synchronized(lock) {
        val id = displayId
        displayId = null
        hasFrame = false
        if (id != null) runCatching { hub.shellOrNull()?.releaseDisplay(id) }
        closeLocalLocked()
    }

    /** Binder 死亡或替换时不再沿用旧 displayId，只清本地状态。 */
    fun onHelperLost() = synchronized(lock) {
        displayId = null
        hasFrame = false
        closeLocalLocked()
    }

    private fun closeLocalLocked() {
        handler?.removeCallbacksAndMessages(null)
        reader?.close()
        reader = null
        handler = null
        thread?.quitSafely()
        thread = null
        frame?.recycle()
        frame = null
        processScheduled = false
        lastProcessedAt = 0L
        lastPreviewAt = 0L
        width = 0
        height = 0
    }

    private fun scheduleFrame() {
        val currentHandler = handler ?: return
        if (processScheduled || displayId == null) return
        processScheduled = true
        val wait = lastProcessedAt + FRAME_INTERVAL_MS - SystemClock.uptimeMillis()
        if (wait > 0) currentHandler.postDelayed(processRunnable, wait) else currentHandler.post(processRunnable)
    }

    private fun processLatest() {
        val currentReader = reader ?: return
        val image = try {
            currentReader.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return
        var previewCopy: Bitmap? = null
        var takeoverCopy: Bitmap? = null
        val sink = previewSink
        val tSink = takeoverSink
        try {
            val plane = image.planes.single()
            if (plane.pixelStride != 4 || plane.rowStride % plane.pixelStride != 0) return
            val strideWidth = plane.rowStride / plane.pixelStride
            if (strideWidth < width) return
            synchronized(lock) {
                if (displayId == null || reader !== currentReader) return
                var target = frame
                if (target == null || target.width != strideWidth || target.height != height) {
                    target?.recycle()
                    target = Bitmap.createBitmap(strideWidth, height, Bitmap.Config.ARGB_8888)
                    frame = target
                }
                plane.buffer.rewind()
                target.copyPixelsFromBuffer(plane.buffer)
                hasFrame = true

                val now = SystemClock.uptimeMillis()
                if (sink != null && sink.isPreviewActive() && now - lastPreviewAt >= PREVIEW_INTERVAL_MS) {
                    lastPreviewAt = now
                    previewCopy = createPreviewThumbnailLocked(target)
                }
                if (tSink != null && tSink.isPreviewActive() && now - lastTakeoverAt >= TAKEOVER_INTERVAL_MS) {
                    lastTakeoverAt = now
                    takeoverCopy = createPreviewThumbnailLocked(target)
                }
            }
        } catch (_: Throwable) {
            // 单帧损坏不扩散；观察会明确报告 capture_failed。
        } finally {
            image.close()
        }
        previewCopy?.let { bmp ->
            runCatching { sink?.onPreviewFrame(bmp) }.onFailure { bmp.recycle() }
        }
        takeoverCopy?.let { bmp ->
            runCatching { tSink?.onPreviewFrame(bmp) }.onFailure { bmp.recycle() }
        }
    }

    private fun createPreviewThumbnailLocked(source: Bitmap): Bitmap? {
        if (width <= 0 || height <= 0) return null
        return runCatching {
            // 方案 A：原生全分辨率帧 + 硬件 Mipmap，不做 CPU 缩小，避免中文小字发糊/锯齿。
            val full = if (source.width == width) {
                source.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                Bitmap.createBitmap(source, 0, 0, width, height)
            }
            full.setHasMipMap(true)
            full
        }.getOrNull()
    }

    companion object {
        private const val FRAME_INTERVAL_MS = 33L
        private const val PREVIEW_INTERVAL_MS = 66L
        private const val TAKEOVER_INTERVAL_MS = 33L
    }
}
