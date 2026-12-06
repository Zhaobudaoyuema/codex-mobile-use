package com.tianshangfei.mobileuse.background

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.WindowManager
import com.tianshangfei.mobileuse.core.DisplayOrientationPolicy
import com.tianshangfei.mobileuse.core.ThermalDiagnostics
import com.tianshangfei.mobileuse.core.VirtualDisplaySizing
import kotlin.math.roundToInt

sealed class CaptureResult {
    data class Success(val bitmap: Bitmap) : CaptureResult()
    object FlagSecure : CaptureResult()
    object Unsupported : CaptureResult()
    object Failed : CaptureResult()
}

/**
 * App 侧单个后台虚拟屏与按需帧缓存：
 * - 虚拟屏按 VirtualDisplaySizing 等比缩放（~0.7x），保持逻辑 dp 布局不变的同时减半 GPU 负载。
 * - 非预览 / 空闲期间零 CPU 像素拷贝：只保留最新一帧原始 Image 引用（maxImages=3 防阻塞），仅在 capture() 或预览节拍到来时按需拷贝。
 * - 预览帧按小窗收起/展开态动态降频与缩图（240px@2fps / 540px@6.7fps），大幅降低内存分配与发热。
 */
class BackgroundDisplayController(
    context: Context,
    private val hub: BackgroundHelperHub,
    private val diagnostics: ThermalDiagnostics? = null,
) {
    private val app = context.applicationContext
    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var reader: ImageReader? = null
    // 保留最新一帧尚未拷贝到 CPU Bitmap 的原始 Image；仅在真正需要 capture 或推送预览帧时才解包。
    private var pendingImage: Image? = null
    // 始终保留 rowStride 对应的完整缓存，只有 capture/preview 时才裁剪实际显示宽度。
    private var frame: Bitmap? = null
    private var hasFrame = false
    private var processScheduled = false
    private var lastProcessedAt = 0L
    private var lastPreviewAt = 0L
    private val processRunnable = Runnable {
        processScheduled = false
        lastProcessedAt = SystemClock.uptimeMillis()
        processLatest(forcePreview = false)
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

    /** 仅在悬浮预览小窗激活且未静置冻结时拉取缩略帧；否则零像素拷贝开销。 */
    @Volatile
    var previewSink: PreviewSink? = null

    interface PreviewSink {
        fun isPreviewActive(): Boolean
        fun previewTargetWidthPx(): Int = 240
        fun previewIntervalMs(): Long = PREVIEW_COLLAPSED_INTERVAL_MS
        fun onPreviewFrame(bitmap: Bitmap)
    }

    fun ensureDisplay(): Int = synchronized(lock) {
        displayId?.let { return@synchronized it }
        if (Build.VERSION.SDK_INT < 34) throw IllegalStateException("Android 14+ required")
        val shell = hub.shellOrNull() ?: throw IllegalStateException("helper unavailable")
        val metrics = app.resources.displayMetrics
        val bounds = runCatching { app.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds }.getOrNull()
        val rawW = bounds?.width()?.takeIf { it > 0 } ?: metrics.widthPixels
        val rawH = bounds?.height()?.takeIf { it > 0 } ?: metrics.heightPixels
        val rawDpi = metrics.densityDpi
        val spec = VirtualDisplaySizing.compute(rawW, rawH, rawDpi)

        val newThread = HandlerThread("tianshangfei-background-display").apply { start() }
        val newHandler = Handler(newThread.looper)
        // maxImages=3：允许安全持有 1 帧 pendingImage 的同时给 SurfaceFlinger 留足 2 个空闲缓冲，不阻塞渲染且零拷贝。
        val newReader = ImageReader.newInstance(spec.width, spec.height, PixelFormat.RGBA_8888, 3)
        val id = try {
            shell.createDisplay(newReader.surface, spec.width, spec.height, spec.dpi)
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
        width = spec.width
        height = spec.height
        displayId = id
        lastProcessedAt = 0L
        lastPreviewAt = 0L
        processScheduled = false
        newReader.setOnImageAvailableListener({
            diagnostics?.frameCallbacks?.incrementAndGet()
            scheduleFrame()
        }, newHandler)
        id
    }

    /** 切换悬浮窗焦点屏或展开小窗时，立即推送一帧最新画面。 */
    fun requestPreviewRefresh() {
        val currentHandler = synchronized(lock) { handler } ?: return
        currentHandler.post { processLatest(forcePreview = true) }
    }

    fun capture(surfaceRotation: Int = DisplayOrientationPolicy.ROTATION_0): CaptureResult = synchronized(lock) {
        if (displayId == null) return CaptureResult.Failed
        diagnostics?.captureCalls?.incrementAndGet()
        // 按需冲刷最新一帧并拷贝到 frame，平时未截图时零 CPU 拷贝。
        drainLatestImageLocked()
        materializePendingImageLocked()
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
        runCatching { pendingImage?.close() }
        pendingImage = null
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
        val sink = previewSink
        val interval = if (sink != null && sink.isPreviewActive()) {
            sink.previewIntervalMs().coerceAtLeast(FRAME_INTERVAL_MS)
        } else {
            IDLE_DRAIN_INTERVAL_MS
        }
        val wait = lastProcessedAt + interval - SystemClock.uptimeMillis()
        if (wait > 0) currentHandler.postDelayed(processRunnable, wait) else currentHandler.post(processRunnable)
    }

    private fun processLatest(forcePreview: Boolean) {
        var previewCopy: Bitmap? = null
        val sink = previewSink
        val previewActive = sink != null && sink.isPreviewActive()
        synchronized(lock) {
            if (displayId == null || reader == null) return
            diagnostics?.frameDrains?.incrementAndGet()
            drainLatestImageLocked()
            if (previewActive && sink != null) {
                val now = SystemClock.uptimeMillis()
                val interval = sink.previewIntervalMs().coerceAtLeast(FRAME_INTERVAL_MS)
                if (forcePreview || now - lastPreviewAt >= interval) {
                    val hadNew = materializePendingImageLocked()
                    val source = frame
                    if (source != null && hasFrame && (hadNew || forcePreview)) {
                        lastPreviewAt = now
                        previewCopy = createPreviewThumbnailLocked(source, sink.previewTargetWidthPx())
                    }
                }
            }
        }
        previewCopy?.let { bmp ->
            diagnostics?.previewFrames?.incrementAndGet()
            runCatching { sink?.onPreviewFrame(bmp) }.onFailure { bmp.recycle() }
        }
    }

    private fun drainLatestImageLocked() {
        val currentReader = reader ?: return
        val latest = try {
            currentReader.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return
        runCatching { pendingImage?.close() }
        pendingImage = latest
    }

    private fun materializePendingImageLocked(): Boolean {
        val image = pendingImage ?: return false
        pendingImage = null
        return try {
            val plane = image.planes.single()
            if (plane.pixelStride != 4 || plane.rowStride % plane.pixelStride != 0) return false
            val strideWidth = plane.rowStride / plane.pixelStride
            if (strideWidth < width) return false
            var target = frame
            if (target == null || target.width != strideWidth || target.height != height) {
                target?.recycle()
                target = Bitmap.createBitmap(strideWidth, height, Bitmap.Config.ARGB_8888)
                frame = target
            }
            plane.buffer.rewind()
            target.copyPixelsFromBuffer(plane.buffer)
            diagnostics?.frameCopies?.incrementAndGet()
            hasFrame = true
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { image.close() }
        }
    }

    private fun createPreviewThumbnailLocked(source: Bitmap, targetWidthPx: Int): Bitmap? {
        if (width <= 0 || height <= 0) return null
        return runCatching {
            val dstW = targetWidthPx.coerceIn(180, width)
            val dstH = (height.toFloat() * (dstW.toFloat() / width.toFloat())).roundToInt().coerceAtLeast(180)
            val cropped = if (source.width == width) {
                source
            } else {
                Bitmap.createBitmap(source, 0, 0, width, height)
            }
            try {
                if (dstW >= width) {
                    if (cropped === source) source.copy(Bitmap.Config.ARGB_8888, false) else cropped
                } else {
                    Bitmap.createScaledBitmap(cropped, dstW, dstH, true)
                }
            } finally {
                if (cropped !== source && dstW < width) {
                    cropped.recycle()
                }
            }
        }.getOrNull()
    }

    companion object {
        private const val FRAME_INTERVAL_MS = 140L
        private const val IDLE_DRAIN_INTERVAL_MS = 280L
        private const val PREVIEW_COLLAPSED_INTERVAL_MS = 500L
    }
}
