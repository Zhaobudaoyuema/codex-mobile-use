/*
 * 极简悬浮画中画（PiP）视觉与交互设计改编自开源项目 Mika (https://github.com/wangzan101/Mika, Apache License 2.0)。
 * 特点：
 * - 收起态（96dp）：单屏时零文字零按钮遮挡；多屏并发时仅右上角极简数字角标（如 1/2）。
 * - 展开态（206dp）：轻点小窗平滑放大，支持单屏关闭、多屏切屏（1/2 ⇄）与切主屏接管。
 * - 低功耗预览：收起态 2 FPS / 240px 缩图，展开态 ~6.7 FPS / 540px 缩图，锁屏或静置 15 秒自动定格零刷帧。
 * - 始终带 FLAG_NOT_FOCUSABLE，绝不抢占用户主屏焦点与输入法。
 */
package com.tianshangfei.mobileuse

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.tianshangfei.mobileuse.background.BackgroundDisplayController
import com.tianshangfei.mobileuse.core.IdleDisplayPolicy
import kotlin.math.abs
import kotlin.math.roundToInt

class FloatingPreviewController(
    context: Context,
    private val onHandoffToMain: () -> Unit,
    private val onReturnToBackground: () -> Unit,
    private val onCloseCurrentDisplay: () -> Unit,
    private val onCycleDisplay: () -> Unit = {},
    private val onRequestFrameRefresh: () -> Unit = {},
) : BackgroundDisplayController.PreviewSink {
    private val app = context.applicationContext
    private val wm = app.getSystemService(WindowManager::class.java)
    private val pm = app.getSystemService(PowerManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private enum class Corner { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

    private var rootFrame: FrameLayout? = null
    private var innerCard: FrameLayout? = null
    private var previewImage: ImageView? = null
    private var collapsedMultiBadge: TextView? = null
    private var expandedOverlay: FrameLayout? = null
    private var labelView: TextView? = null
    private var switchScreenBtn: TextView? = null
    private var takeoverPill: LinearLayout? = null
    private var takeoverActionView: TextView? = null
    private var takeoverRequestAction: (() -> Unit)? = null
    private var currentBitmap: Bitmap? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var sizeAnimator: ValueAnimator? = null
    private var moveAnimator: ValueAnimator? = null

    @Volatile
    private var shown: Boolean = false

    @Volatile
    private var expanded: Boolean = false

    @Volatile
    private var takeoverMode: Boolean = false

    @Volatile
    private var hasRenderedFrame: Boolean = false

    @Volatile
    private var lastActivityUptimeMs: Long = SystemClock.uptimeMillis()

    @Volatile
    private var keepScreenOnRequested: Boolean = false

    private var corner: Corner = Corner.BOTTOM_RIGHT
    private var currentLabel: String = "后台运行"
    private var currentSlotIndex: Int = 1
    private var currentActiveCount: Int = 1
    private var screenAspect: Float = 2.0f

    /** 任务活跃期间给悬浮窗挂上 FLAG_KEEP_SCREEN_ON，空闲/释放/手动灭屏时立刻撤回。 */
    fun setKeepScreenOn(enabled: Boolean) {
        if (keepScreenOnRequested == enabled && rootFrame == null) return
        keepScreenOnRequested = enabled
        mainHandler.post {
            val root = rootFrame ?: return@post
            val params = layoutParams ?: return@post
            val hasFlag = (params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
            if (hasFlag == enabled) return@post
            params.flags = if (enabled) {
                params.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            } else {
                params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
            }
            runCatching { wm.updateViewLayout(root, params) }
        }
    }

    /** 有新动作执行、切屏或用户交互时唤醒预览刷帧，防止 15 秒静置定格挡住新画面。 */
    fun notifyActivity(resetRendered: Boolean = false) {
        lastActivityUptimeMs = SystemClock.uptimeMillis()
        if (resetRendered) hasRenderedFrame = false
    }

    override fun isPreviewActive(): Boolean {
        if (!shown || takeoverMode) return false
        if (pm != null && !pm.isInteractive) return false
        if (hasRenderedFrame && (SystemClock.uptimeMillis() - lastActivityUptimeMs) > IdleDisplayPolicy.PREVIEW_IDLE_FREEZE_MS) {
            return false
        }
        return true
    }

    override fun previewTargetWidthPx(): Int = if (expanded) EXPANDED_PREVIEW_WIDTH_PX else COLLAPSED_PREVIEW_WIDTH_PX

    override fun previewIntervalMs(): Long = if (expanded) EXPANDED_PREVIEW_INTERVAL_MS else COLLAPSED_PREVIEW_INTERVAL_MS

    override fun onPreviewFrame(bitmap: Bitmap) {
        mainHandler.post {
            if (!shown || takeoverMode || previewImage == null) {
                bitmap.recycle()
                return@post
            }
            val old = currentBitmap
            currentBitmap = bitmap
            hasRenderedFrame = true
            previewImage?.setImageBitmap(bitmap)
            old?.recycle()
        }
    }

    fun show(label: String, slotIndex: Int = 1, activeCount: Int = 1) {
        currentLabel = resolveDisplayLabel(label)
        currentSlotIndex = slotIndex.coerceAtLeast(1)
        currentActiveCount = activeCount.coerceAtLeast(1)
        notifyActivity(resetRendered = false)
        mainHandler.post {
            if (!Settings.canDrawOverlays(app)) return@post
            if (rootFrame == null) {
                attachWindow()
            } else if (takeoverMode) {
                exitTakeoverUiToPip()
            }
            refreshMultiSlotChromeLocked()
        }
    }

    /** 待用户同意接管态：不打断主屏，仅在右上角浮出紧凑提醒胶囊「⚡ 去验证 · App名」。 */
    fun showTakeoverRequestPill(label: String, onOpenTakeover: () -> Unit) {
        currentLabel = resolveDisplayLabel(label)
        takeoverRequestAction = onOpenTakeover
        mainHandler.post {
            if (!Settings.canDrawOverlays(app)) return@post
            if (rootFrame == null) {
                attachWindow()
            }
            enterTakeoverUi(isRequestPrompt = true)
        }
    }

    /** 主屏接管态：用户主动点击验证后显示「✓ 交还 AI | ×」。 */
    fun showTakeoverPill(label: String) {
        currentLabel = resolveDisplayLabel(label)
        takeoverRequestAction = null
        mainHandler.post {
            if (!Settings.canDrawOverlays(app)) return@post
            if (rootFrame == null) {
                attachWindow()
            }
            enterTakeoverUi(isRequestPrompt = false)
        }
    }

    fun updateStatus(label: String, slotIndex: Int = currentSlotIndex, activeCount: Int = currentActiveCount) {
        currentLabel = resolveDisplayLabel(label)
        currentSlotIndex = slotIndex.coerceAtLeast(1)
        currentActiveCount = activeCount.coerceAtLeast(1)
        mainHandler.post {
            refreshMultiSlotChromeLocked()
        }
    }

    fun hide() {
        mainHandler.post {
            shown = false
            expanded = false
            takeoverMode = false
            hasRenderedFrame = false
            sizeAnimator?.cancel()
            sizeAnimator = null
            moveAnimator?.cancel()
            moveAnimator = null
            rootFrame?.let { runCatching { wm.removeView(it) } }
            rootFrame = null
            innerCard = null
            previewImage = null
            collapsedMultiBadge = null
            expandedOverlay = null
            labelView = null
            switchScreenBtn = null
            takeoverPill = null
            takeoverActionView = null
            takeoverRequestAction = null
            layoutParams = null
            currentBitmap?.recycle()
            currentBitmap = null
        }
    }

    private fun refreshMultiSlotChromeLocked() {
        val multi = currentActiveCount > 1
        labelView?.text = if (multi) "$currentSlotIndex/$currentActiveCount $currentLabel ⇄" else currentLabel
        collapsedMultiBadge?.apply {
            text = "$currentSlotIndex/$currentActiveCount"
            visibility = if (multi && !expanded && !takeoverMode) View.VISIBLE else View.GONE
        }
        switchScreenBtn?.visibility = if (multi) View.VISIBLE else View.GONE
    }

    private fun resolveDisplayLabel(raw: String): String {
        val cleaned = raw.removePrefix("后台运行：").removePrefix("后台运行:").trim()
        if (cleaned.isBlank()) return "后台虚拟屏"
        if ('.' in cleaned) {
            runCatching {
                val info = app.packageManager.getApplicationInfo(cleaned, 0)
                val appName = app.packageManager.getApplicationLabel(info).toString().trim()
                if (appName.isNotBlank()) return appName
            }
        }
        return cleaned
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v,
        app.resources.displayMetrics,
    ).toInt()

    private fun dpf(v: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v,
        app.resources.displayMetrics,
    )

    private fun targetSize(isExpanded: Boolean): Pair<Int, Int> {
        val w = dp(if (isExpanded) EXPANDED_WIDTH_DP else COLLAPSED_WIDTH_DP)
        val h = (w * screenAspect).roundToInt().coerceIn(dp(160f), dp(460f))
        return w to h
    }

    private fun cornerPosition(targetCorner: Corner, w: Int, h: Int): Pair<Int, Int> {
        val screenW = app.resources.displayMetrics.widthPixels
        val screenH = app.resources.displayMetrics.heightPixels
        val marginX = dp(12f)
        val safeTop = dp(52f)
        val safeBottom = dp(88f)
        val leftX = marginX
        val rightX = (screenW - w - marginX).coerceAtLeast(marginX)
        val topY = safeTop
        val bottomY = (screenH - h - safeBottom).coerceAtLeast(safeTop)
        return when (targetCorner) {
            Corner.TOP_LEFT -> leftX to topY
            Corner.TOP_RIGHT -> rightX to topY
            Corner.BOTTOM_LEFT -> leftX to bottomY
            Corner.BOTTOM_RIGHT -> rightX to bottomY
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachWindow() {
        val metrics = app.resources.displayMetrics
        screenAspect = if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
            (metrics.heightPixels.toFloat() / metrics.widthPixels.toFloat()).coerceIn(1.6f, 2.35f)
        } else {
            2.05f
        }

        val (initW, initH) = targetSize(isExpanded = false)
        val borderInset = dp(3f)
        val outerRadius = dpf(16f)
        val innerRadius = dpf(13f)

        val root = FrameLayout(app).apply {
            layoutParams = FrameLayout.LayoutParams(initW, initH)
            setPadding(borderInset, borderInset, borderInset, borderInset)
            elevation = dpf(10f)
            background = GradientDrawable().apply {
                setColor(COLOR_FRAME_BG)
                cornerRadius = outerRadius
                setStroke(dp(1.8f).coerceAtLeast(2), COLOR_ACTIVE_BORDER)
            }
        }

        val inner = FrameLayout(app).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(COLOR_SCREEN_BG)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, innerRadius)
                }
            }
        }

        val image = ImageView(app).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        previewImage = image
        inner.addView(image)

        // 收起态极简多屏角标（仅多屏并行时显示 1/2，单屏时隐藏保持零遮挡）
        val multiBadge = TextView(app).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            background = GradientDrawable().apply {
                setColor(0xD9141413.toInt())
                cornerRadius = dpf(9f)
                setStroke(dp(1f).coerceAtLeast(1), COLOR_ACCENT_RED)
            }
            setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                setMargins(0, dp(5f), dp(5f), 0)
            }
            visibility = View.GONE
        }
        collapsedMultiBadge = multiBadge
        inner.addView(multiBadge)

        // 仅在展开态显示的极简叠层控件
        val overlay = FrameLayout(app).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
        }

        val topScrim = View(app).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(46f),
                Gravity.TOP,
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x7A000000, Color.TRANSPARENT),
            )
        }
        overlay.addView(topScrim)

        // 左上角：× 关闭当前这一块后台虚拟屏（多屏时自动切到剩余活跃屏）
        val closeBtn = RoundActionButton(app, RoundActionButton.Glyph.CLOSE, COLOR_CLOSE_BG).apply {
            layoutParams = FrameLayout.LayoutParams(dp(28f), dp(28f), Gravity.TOP or Gravity.START).apply {
                setMargins(dp(8f), dp(8f), 0, 0)
            }
            contentDescription = "关闭当前后台屏"
            setOnClickListener {
                onCloseCurrentDisplay()
            }
        }
        overlay.addView(closeBtn)

        // 右上角：应用名标签（单屏点击收起；多屏点击直接切换下一块屏）
        val topLabelChip = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_CHIP_BG)
                cornerRadius = dpf(13f)
            }
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                setMargins(0, dp(9f), dp(8f), 0)
            }
            setOnClickListener {
                if (currentActiveCount > 1) {
                    notifyActivity(resetRendered = true)
                    onCycleDisplay()
                } else {
                    setExpanded(false)
                }
            }
        }
        val dot = View(app).apply {
            layoutParams = LinearLayout.LayoutParams(dp(6f), dp(6f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_ACTIVE_BORDER)
            }
        }
        val label = TextView(app).apply {
            text = currentLabel
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(126f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(5f)
            }
        }
        labelView = label
        topLabelChip.addView(dot)
        topLabelChip.addView(label)
        overlay.addView(topLabelChip)

        // 底部柔和渐变 + 明确文字操作栏：「收起」|（「切屏」多屏时显示）|「切主屏」
        val bottomScrim = View(app).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(48f),
                Gravity.BOTTOM,
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0x99000000.toInt(), Color.TRANSPARENT),
            )
        }
        overlay.addView(bottomScrim)

        val bottomRow = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply {
                bottomMargin = dp(8f)
            }
        }
        val collapseBtn = TextView(app).apply {
            text = "收起"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            background = GradientDrawable().apply {
                setColor(COLOR_CHIP_BG)
                cornerRadius = dpf(13f)
            }
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            setOnClickListener { setExpanded(false) }
        }
        val switchBtn = TextView(app).apply {
            text = "切屏"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(0xD9E53935.toInt())
                cornerRadius = dpf(13f)
            }
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            contentDescription = "切换预览另一块后台虚拟屏"
            visibility = View.GONE
            setOnClickListener {
                notifyActivity(resetRendered = true)
                onCycleDisplay()
            }
        }
        switchScreenBtn = switchBtn
        val handoffBtn = TextView(app).apply {
            text = "切主屏"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(0xD910B981.toInt())
                cornerRadius = dpf(13f)
            }
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            contentDescription = "切到主屏接管"
            setOnClickListener { onHandoffToMain() }
        }
        bottomRow.addView(collapseBtn)
        bottomRow.addView(
            switchBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6f) },
        )
        bottomRow.addView(
            handoffBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6f) },
        )
        overlay.addView(bottomRow)

        inner.addView(overlay)
        root.addView(inner)

        // 主屏接管态浮标
        val pill = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(0xEB151822.toInt())
                cornerRadius = dpf(20f)
                setStroke(dp(1.2f).coerceAtLeast(2), COLOR_ACTIVE_BORDER)
            }
            setPadding(dp(12f), dp(7f), dp(8f), dp(7f))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
            visibility = View.GONE
        }
        val returnText = TextView(app).apply {
            text = "● 交还后台"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener {
                val req = takeoverRequestAction
                if (req != null) req() else onReturnToBackground()
            }
        }
        takeoverActionView = returnText
        val exitTakeoverBtn = RoundActionButton(app, RoundActionButton.Glyph.CLOSE, 0x44FFFFFF).apply {
            layoutParams = LinearLayout.LayoutParams(dp(22f), dp(22f)).apply {
                marginStart = dp(8f)
            }
            contentDescription = "退出接管"
            setOnClickListener { hide() }
        }
        pill.addView(returnText)
        pill.addView(exitTakeoverBtn)
        takeoverPill = pill
        root.addView(pill)

        val (startX, startY) = cornerPosition(corner, initW, initH)
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            (if (keepScreenOnRequested) WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON else 0)
        val params = WindowManager.LayoutParams(
            initW,
            initH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            baseFlags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = startX
            y = startY
        }

        val dragListener = createDragTouchListener(params, root)
        root.setOnTouchListener(dragListener)
        image.setOnTouchListener(dragListener)

        runCatching {
            wm.addView(root, params)
            rootFrame = root
            innerCard = inner
            expandedOverlay = overlay
            layoutParams = params
            shown = true
            expanded = false
            refreshMultiSlotChromeLocked()
        }
    }

    private fun enterTakeoverUi(isRequestPrompt: Boolean) {
        val params = layoutParams ?: return
        val root = rootFrame ?: return
        takeoverMode = true
        expanded = false
        hasRenderedFrame = false
        sizeAnimator?.cancel()
        moveAnimator?.cancel()
        innerCard?.visibility = View.GONE
        expandedOverlay?.visibility = View.GONE
        collapsedMultiBadge?.visibility = View.GONE
        previewImage?.setImageDrawable(null)
        currentBitmap?.recycle()
        currentBitmap = null
        root.setPadding(0, 0, 0, 0)
        root.background = null
        takeoverPill?.background = GradientDrawable().apply {
            setColor(0xEB151822.toInt())
            cornerRadius = dpf(20f)
            setStroke(dp(1.4f).coerceAtLeast(2), if (isRequestPrompt) 0xFFF59E0B.toInt() else COLOR_ACTIVE_BORDER)
        }
        takeoverActionView?.text = if (isRequestPrompt) {
            "⚡ 去验证 · ${currentLabel.take(6)}"
        } else {
            "✓ 交还 AI"
        }
        takeoverPill?.visibility = View.VISIBLE
        params.width = WindowManager.LayoutParams.WRAP_CONTENT
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        val screenW = app.resources.displayMetrics.widthPixels
        val screenH = app.resources.displayMetrics.heightPixels
        params.x = (screenW - dp(if (isRequestPrompt) 172f else 124f)).coerceAtLeast(dp(12f))
        params.y = (screenH * 0.18f).roundToInt().coerceAtLeast(dp(96f))
        runCatching { wm.updateViewLayout(root, params) }
    }

    private fun exitTakeoverUiToPip() {
        val params = layoutParams ?: return
        val root = rootFrame ?: return
        takeoverMode = false
        expanded = false
        notifyActivity(resetRendered = true)
        takeoverPill?.visibility = View.GONE
        val borderInset = dp(3f)
        root.setPadding(borderInset, borderInset, borderInset, borderInset)
        root.background = GradientDrawable().apply {
            setColor(COLOR_FRAME_BG)
            cornerRadius = dpf(16f)
            setStroke(dp(1.8f).coerceAtLeast(2), COLOR_ACTIVE_BORDER)
        }
        innerCard?.visibility = View.VISIBLE
        expandedOverlay?.visibility = View.GONE
        refreshMultiSlotChromeLocked()
        val (w, h) = targetSize(isExpanded = false)
        val (tx, ty) = cornerPosition(corner, w, h)
        params.width = w
        params.height = h
        params.x = tx
        params.y = ty
        runCatching { wm.updateViewLayout(root, params) }
        onRequestFrameRefresh()
    }

    private fun setExpanded(targetExpanded: Boolean) {
        if (takeoverMode || expanded == targetExpanded) return
        val params = layoutParams ?: return
        val root = rootFrame ?: return
        expanded = targetExpanded
        expandedOverlay?.visibility = if (targetExpanded) View.VISIBLE else View.GONE
        refreshMultiSlotChromeLocked()
        if (targetExpanded) {
            notifyActivity(resetRendered = false)
            onRequestFrameRefresh()
        }

        sizeAnimator?.cancel()
        moveAnimator?.cancel()

        val startW = params.width
        val startH = params.height
        val startX = params.x
        val startY = params.y
        val (endW, endH) = targetSize(targetExpanded)
        val (endX, endY) = cornerPosition(corner, endW, endH)

        sizeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260L
            interpolator = MIKA_EASE
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                params.width = (startW + (endW - startW) * t).roundToInt()
                params.height = (startH + (endH - startH) * t).roundToInt()
                params.x = (startX + (endX - startX) * t).roundToInt()
                params.y = (startY + (endY - startY) * t).roundToInt()
                runCatching { wm.updateViewLayout(root, params) }
            }
            start()
        }
    }

    private fun snapToNearestCorner(vx: Float, vy: Float) {
        val params = layoutParams ?: return
        val root = rootFrame ?: return
        val screenW = app.resources.displayMetrics.widthPixels
        val screenH = app.resources.displayMetrics.heightPixels

        val projectedCx = params.x + params.width / 2f + vx * 0.14f
        val projectedCy = params.y + params.height / 2f + vy * 0.14f
        val right = projectedCx >= screenW / 2f
        val bottom = projectedCy >= screenH / 2f
        corner = when {
            !right && !bottom -> Corner.TOP_LEFT
            right && !bottom -> Corner.TOP_RIGHT
            !right && bottom -> Corner.BOTTOM_LEFT
            else -> Corner.BOTTOM_RIGHT
        }

        val (endX, endY) = cornerPosition(corner, params.width, params.height)
        val startX = params.x
        val startY = params.y
        moveAnimator?.cancel()
        moveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240L
            interpolator = MIKA_EASE
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                params.x = (startX + (endX - startX) * t).roundToInt()
                params.y = (startY + (endY - startY) * t).roundToInt()
                runCatching { wm.updateViewLayout(root, params) }
            }
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createDragTouchListener(
        params: WindowManager.LayoutParams,
        container: View,
    ): View.OnTouchListener {
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        var velocity: VelocityTracker? = null
        val slop = dp(6f)
        return View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    moveAnimator?.cancel()
                    sizeAnimator?.cancel()
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    velocity?.recycle()
                    velocity = VelocityTracker.obtain().apply { addMovement(event) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    velocity?.addMovement(event)
                    val dx = (event.rawX - touchX).roundToInt()
                    val dy = (event.rawY - touchY).roundToInt()
                    if (abs(dx) > slop || abs(dy) > slop) moved = true
                    if (moved) {
                        params.x = initialX + dx
                        params.y = initialY + dy
                        runCatching { wm.updateViewLayout(container, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    velocity?.addMovement(event)
                    velocity?.computeCurrentVelocity(1000)
                    val vx = velocity?.xVelocity ?: 0f
                    val vy = velocity?.yVelocity ?: 0f
                    velocity?.recycle()
                    velocity = null
                    if (!moved) {
                        if (!takeoverMode) setExpanded(!expanded)
                    } else if (!takeoverMode) {
                        snapToNearestCorner(vx, vy)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    velocity?.recycle()
                    velocity = null
                    if (moved) snapToNearestCorner(0f, 0f)
                    true
                }
                else -> false
            }
        }
    }

    private class RoundActionButton(
        context: Context,
        private val glyph: Glyph,
        private val bgColor: Int,
    ) : View(context) {
        enum class Glyph { CLOSE, HANDOFF }

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColor
            style = Paint.Style.FILL
        }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            val cy = h / 2f
            canvas.drawCircle(cx, cy, minOf(w, h) / 2f, bgPaint)
            iconPaint.strokeWidth = 1.7f * resources.displayMetrics.density
            val r = minOf(w, h) * 0.21f
            when (glyph) {
                Glyph.CLOSE -> {
                    canvas.drawLine(cx - r, cy - r, cx + r, cy + r, iconPaint)
                    canvas.drawLine(cx + r, cy - r, cx - r, cy + r, iconPaint)
                }
                Glyph.HANDOFF -> {
                    val p = Path().apply {
                        moveTo(cx + r * 0.1f, cy - r)
                        lineTo(cx + r, cy - r)
                        lineTo(cx + r, cy - r * 0.1f)
                        moveTo(cx - r * 0.1f, cy + r)
                        lineTo(cx - r, cy + r)
                        lineTo(cx - r, cy + r * 0.1f)
                    }
                    canvas.drawPath(p, iconPaint)
                }
            }
        }
    }

    private companion object {
        const val COLLAPSED_WIDTH_DP = 96f
        const val EXPANDED_WIDTH_DP = 206f
        const val COLLAPSED_PREVIEW_WIDTH_PX = 240
        const val EXPANDED_PREVIEW_WIDTH_PX = 540
        const val COLLAPSED_PREVIEW_INTERVAL_MS = 500L // 收起态 2 FPS
        const val EXPANDED_PREVIEW_INTERVAL_MS = 150L  // 展开态 ~6.7 FPS
        const val COLOR_FRAME_BG = 0xFF0E121A.toInt()
        const val COLOR_SCREEN_BG = 0xFF0B0E14.toInt()
        const val COLOR_ACTIVE_BORDER = 0xFF34D399.toInt()
        const val COLOR_ACCENT_RED = 0xFFE53935.toInt()
        const val COLOR_CHIP_BG = 0xB312141C.toInt()
        const val COLOR_CLOSE_BG = 0xCCEF4444.toInt()

        val MIKA_EASE = PathInterpolator(0.2f, 0.8f, 0.2f, 1f)
    }
}
