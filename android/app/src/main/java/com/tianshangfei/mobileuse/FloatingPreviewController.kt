/*
 * 悬浮虚拟屏窗口视觉与交互设计移植自开源项目 Agent-VScreen (https://github.com/kilolonion/agent-vscreen, MIT License)。
 * 包括：全出血圆角画面 + 旋转彩虹呼吸边框、顶部渐变遮罩、半透明状态胶囊、右上角圆形图标按钮、底部红色停止胶囊，
 * 以及贴边半胶囊迷你手机 DockTab 折叠态。
 */
package com.tianshangfei.mobileuse

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.tianshangfei.mobileuse.background.BackgroundDisplayController
import kotlin.math.abs

class FloatingPreviewController(
    context: Context,
    private val onHandoffToMain: () -> Unit,
    private val onStopBackground: () -> Unit,
) : BackgroundDisplayController.PreviewSink {
    private val app = context.applicationContext
    private val wm = app.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: FrameLayout? = null
    private var expandedFrame: GlowingCardFrame? = null
    private var dockTabView: DockTabView? = null
    private var previewImage: ImageView? = null
    private var titleText: TextView? = null
    private var currentBitmap: Bitmap? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var sweepAnimator: ValueAnimator? = null
    private var moveAnimator: ValueAnimator? = null

    @Volatile
    private var shown: Boolean = false

    @Volatile
    private var docked: Boolean = false

    private var dockedRight: Boolean = true
    private var currentLabel: String = "后台运行"

    override fun isPreviewActive(): Boolean = shown && !docked

    override fun onPreviewFrame(bitmap: Bitmap) {
        mainHandler.post {
            if (!shown || docked || previewImage == null) {
                bitmap.recycle()
                return@post
            }
            val old = currentBitmap
            currentBitmap = bitmap
            previewImage?.setImageBitmap(bitmap)
            old?.recycle()
        }
    }

    fun show(label: String) {
        currentLabel = resolveDisplayLabel(label)
        mainHandler.post {
            if (!Settings.canDrawOverlays(app)) return@post
            if (rootView == null) {
                attachWindow()
            }
            titleText?.text = currentLabel
        }
    }

    fun updateStatus(label: String) {
        currentLabel = resolveDisplayLabel(label)
        mainHandler.post {
            titleText?.text = currentLabel
        }
    }

    fun hide() {
        mainHandler.post {
            shown = false
            docked = false
            sweepAnimator?.cancel()
            sweepAnimator = null
            moveAnimator?.cancel()
            moveAnimator = null
            rootView?.let { runCatching { wm.removeView(it) } }
            rootView = null
            expandedFrame = null
            dockTabView = null
            previewImage = null
            titleText = null
            layoutParams = null
            currentBitmap?.recycle()
            currentBitmap = null
        }
    }

    private fun resolveDisplayLabel(raw: String): String {
        val cleaned = raw.removePrefix("后台运行：").removePrefix("后台运行:").trim()
        if (cleaned.isBlank()) return "后台虚拟屏"
        if ('.' in cleaned) {
            runCatching {
                val info = app.packageManager.getApplicationInfo(cleaned, 0)
                val appName = app.packageManager.getApplicationLabel(info)?.toString()?.trim()
                if (!appName.isNullOrBlank()) return appName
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

    @SuppressLint("ClickableViewAccessibility")
    private fun attachWindow() {
        val screenW = app.resources.displayMetrics.widthPixels
        val screenH = app.resources.displayMetrics.heightPixels
        val aspect = (screenW.toFloat() / screenH.toFloat()).coerceIn(0.42f, 0.65f)
        val cardW = dp(156f)
        val cardH = (cardW / aspect).toInt().coerceIn(dp(250f), dp(330f))
        val pad = dp(7f)
        val cornerPx = dpf(19f)

        val root = FrameLayout(app)

        // 1. 展开态：Agent-VScreen 风格全出血圆角卡片 + 旋转彩虹呼吸边框
        val glowCard = GlowingCardFrame(app, cornerPx, pad.toFloat()).apply {
            layoutParams = FrameLayout.LayoutParams(cardW + pad * 2, cardH + pad * 2)
            setPadding(pad, pad, pad, pad)
        }

        val inner = FrameLayout(app).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(COLOR_INK)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
                }
            }
        }

        // 全出血虚拟屏实时画面
        val image = ImageView(app).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        previewImage = image
        inner.addView(image)

        // 顶部柔和渐变遮罩（保证白底页面上顶部胶囊和按钮清晰可读）
        val topScrim = View(app).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(44f),
                Gravity.TOP,
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x88000000.toInt(), Color.TRANSPARENT),
            )
        }
        inner.addView(topScrim)

        // 左上角半透明状态胶囊（彩虹呼吸点 + 应用中文名）
        val titlePill = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillDrawable(COLOR_CHIP_BG, dpf(12f))
            setPadding(dp(7f), 0, dp(8f), 0)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(24f),
                Gravity.TOP or Gravity.START,
            ).apply {
                setMargins(dp(7f), dp(7f), dp(66f), 0)
            }
        }
        val statusDot = View(app).apply {
            layoutParams = LinearLayout.LayoutParams(dp(7f), dp(7f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_ACTIVE_DOT)
            }
        }
        val title = TextView(app).apply {
            text = currentLabel
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(76f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(5f)
            }
        }
        titleText = title
        titlePill.addView(statusDot)
        titlePill.addView(title)
        inner.addView(titlePill)

        // 右上角两个 24dp 圆形半透明图标按钮（⤢ 主屏接管 + × 收起到侧边）
        val topRightActions = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(24f),
                Gravity.TOP or Gravity.END,
            ).apply {
                setMargins(0, dp(7f), dp(7f), 0)
            }
        }
        val expandBtn = RoundGlyphButton(app, RoundGlyphButton.Glyph.EXPAND).apply {
            layoutParams = LinearLayout.LayoutParams(dp(24f), dp(24f))
            contentDescription = "主屏接管"
            setOnClickListener { onHandoffToMain() }
        }
        val closeBtn = RoundGlyphButton(app, RoundGlyphButton.Glyph.CLOSE).apply {
            layoutParams = LinearLayout.LayoutParams(dp(24f), dp(24f)).apply {
                marginStart = dp(5f)
            }
            contentDescription = "收起到侧边"
            setOnClickListener { setDocked(true, dockedRight) }
        }
        topRightActions.addView(expandBtn)
        topRightActions.addView(closeBtn)
        inner.addView(topRightActions)

        // 底部居中红色停止胶囊（与 Agent-VScreen 同一位置、同一圆角胶囊比例）
        val stopPill = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillDrawable(COLOR_STOP_PILL, dpf(14f))
            setPadding(dp(11f), dp(4f), dp(11f), dp(4f))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply {
                bottomMargin = dp(9f)
            }
            setOnClickListener { onStopBackground() }
        }
        val stopSquare = View(app).apply {
            layoutParams = LinearLayout.LayoutParams(dp(7f), dp(7f))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dpf(1.5f)
            }
        }
        val stopLabel = TextView(app).apply {
            text = "停止"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(5f)
            }
        }
        stopPill.addView(stopSquare)
        stopPill.addView(stopLabel)
        inner.addView(stopPill)

        glowCard.addView(inner)

        // 2. 折叠态：Agent-VScreen 风格半胶囊侧边 DockTab（内置呼吸发光小手机轮廓）
        val dockTab = DockTabView(app).apply {
            layoutParams = FrameLayout.LayoutParams(dp(24f), dp(64f))
            visibility = View.GONE
        }

        root.addView(glowCard)
        root.addView(dockTab)

        // 默认停靠在屏幕右侧，不遮挡主界面左侧文字
        val initialX = (screenW - (cardW + pad * 2) - dp(8f)).coerceAtLeast(0)
        val initialY = dp(130f)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = initialY
        }

        val dragListener = createDragTouchListener(params, root)
        image.setOnTouchListener(dragListener)
        titlePill.setOnTouchListener(dragListener)
        dockTab.setOnTouchListener(dragListener)

        runCatching {
            wm.addView(root, params)
            rootView = root
            expandedFrame = glowCard
            dockTabView = dockTab
            layoutParams = params
            shown = true
            docked = false
            dockedRight = true
            startGlowAnimation()
        }
    }

    private fun startGlowAnimation() {
        sweepAnimator?.cancel()
        sweepAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 3200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val deg = anim.animatedValue as Float
                expandedFrame?.setSweepAngle(deg)
                dockTabView?.setSweepAngle(deg)
            }
            start()
        }
    }

    private fun setDocked(value: Boolean, right: Boolean) {
        val params = layoutParams ?: return
        val root = rootView ?: return
        docked = value
        dockedRight = right
        expandedFrame?.visibility = if (value) View.GONE else View.VISIBLE
        dockTabView?.apply {
            sideRight = right
            visibility = if (value) View.VISIBLE else View.GONE
            invalidate()
        }
        val screenW = app.resources.displayMetrics.widthPixels
        val screenH = app.resources.displayMetrics.heightPixels
        if (value) {
            previewImage?.setImageDrawable(null)
            currentBitmap?.recycle()
            currentBitmap = null
            params.x = if (right) (screenW - dp(24f)).coerceAtLeast(0) else 0
            params.y = params.y.coerceIn(dp(64f), (screenH - dp(120f)).coerceAtLeast(dp(64f)))
        } else {
            val w = expandedFrame?.layoutParams?.width ?: dp(170f)
            val margin = dp(8f)
            params.x = if (right) (screenW - w - margin).coerceAtLeast(0) else margin
            params.y = params.y.coerceIn(dp(48f), (screenH - dp(320f)).coerceAtLeast(dp(48f)))
        }
        runCatching { wm.updateViewLayout(root, params) }
    }

    private fun animateWindowTo(targetX: Int, targetY: Int) {
        val params = layoutParams ?: return
        val root = rootView ?: return
        moveAnimator?.cancel()
        val startX = params.x
        val startY = params.y
        moveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200L
            interpolator = DecelerateInterpolator(1.5f)
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                params.x = (startX + (targetX - startX) * t).toInt()
                params.y = (startY + (targetY - startY) * t).toInt()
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
        val slop = dp(6f)
        return View.OnTouchListener { _, event ->
            val screenW = app.resources.displayMetrics.widthPixels
            val screenH = app.resources.displayMetrics.heightPixels
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    moveAnimator?.cancel()
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > slop || abs(dy) > slop) moved = true
                    if (moved) {
                        if (docked) {
                            params.y = (initialY + dy).coerceIn(dp(48f), (screenH - dp(96f)).coerceAtLeast(dp(48f)))
                        } else {
                            params.x = initialX + dx
                            params.y = (initialY + dy).coerceIn(dp(24f), (screenH - dp(120f)).coerceAtLeast(dp(24f)))
                        }
                        runCatching { wm.updateViewLayout(container, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        if (docked) setDocked(false, dockedRight)
                    } else if (!docked) {
                        val viewW = container.width.coerceAtLeast(dp(160f))
                        // 拖出左右边缘超过 35% 自动收成贴边半胶囊 DockTab（同 Agent-VScreen 手势）
                        when {
                            params.x < -viewW * 0.35f -> setDocked(true, right = false)
                            params.x + viewW > screenW + viewW * 0.35f -> setDocked(true, right = true)
                            else -> {
                                val margin = dp(8f)
                                val snapRight = params.x + viewW / 2 >= screenW / 2
                                dockedRight = snapRight
                                val targetX = if (snapRight) (screenW - viewW - margin).coerceAtLeast(0) else margin
                                val targetY = params.y.coerceIn(dp(36f), (screenH - container.height - dp(24f)).coerceAtLeast(dp(36f)))
                                animateWindowTo(targetX, targetY)
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun pillDrawable(color: Int, radiusPx: Float): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusPx
    }

    /** 外发光旋转彩虹边框容器（移植自 Agent-VScreen `glowBorder` + `TurningSweep`）。 */
    private class GlowingCardFrame(
        context: Context,
        private val cornerRadius: Float,
        private val padPx: Float,
    ) : FrameLayout(context) {
        private var sweepDeg = 0f
        private val matrix = Matrix()
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val rect = RectF()

        init {
            setWillNotDraw(false)
        }

        fun setSweepAngle(deg: Float) {
            sweepDeg = deg
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            val cy = h / 2f
            val shader = SweepGradient(cx, cy, RAINBOW_COLORS, null)
            matrix.setRotate(sweepDeg, cx, cy)
            shader.setLocalMatrix(matrix)

            val density = resources.displayMetrics.density
            // 柔和外层光晕
            glowPaint.shader = shader
            glowPaint.strokeWidth = 6f * density
            glowPaint.alpha = 72
            rect.set(padPx - 1f * density, padPx - 1f * density, w - padPx + 1f * density, h - padPx + 1f * density)
            canvas.drawRoundRect(rect, cornerRadius + 1f * density, cornerRadius + 1f * density, glowPaint)

            // 锐利旋转彩虹边框
            borderPaint.shader = shader
            borderPaint.strokeWidth = 2.2f * density
            borderPaint.alpha = 245
            rect.set(padPx, padPx, w - padPx, h - padPx)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, borderPaint)
        }
    }

    /** 24dp 圆形半透明图标按钮（⤢ 全屏接管 / × 收起）。 */
    private class RoundGlyphButton(
        context: Context,
        private val glyph: Glyph,
    ) : View(context) {
        enum class Glyph { EXPAND, CLOSE }

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_CHIP_BG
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
            iconPaint.strokeWidth = 1.6f * resources.displayMetrics.density
            val r = minOf(w, h) * 0.22f
            when (glyph) {
                Glyph.CLOSE -> {
                    canvas.drawLine(cx - r, cy - r, cx + r, cy + r, iconPaint)
                    canvas.drawLine(cx + r, cy - r, cx - r, cy + r, iconPaint)
                }
                Glyph.EXPAND -> {
                    // 左下角 + 右上角标准全屏展开角标
                    val p = Path().apply {
                        moveTo(cx + r * 0.15f, cy - r)
                        lineTo(cx + r, cy - r)
                        lineTo(cx + r, cy - r * 0.15f)
                        moveTo(cx - r * 0.15f, cy + r)
                        lineTo(cx - r, cy + r)
                        lineTo(cx - r, cy + r * 0.15f)
                    }
                    canvas.drawPath(p, iconPaint)
                }
            }
        }
    }

    /** 贴边半胶囊折叠态（移植自 Agent-VScreen `DockTab`：深色玻璃半胶囊 + 彩虹发光迷你手机轮廓）。 */
    private class DockTabView(context: Context) : View(context) {
        var sideRight: Boolean = true
        private var sweepDeg = 0f
        private val matrix = Matrix()
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0x33FFFFFF
        }
        private val phoneBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0B0D14.toInt()
        }
        private val phoneBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val homeBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt()
        }
        private val path = Path()
        private val rect = RectF()
        private val phoneRect = RectF()

        fun setSweepAngle(deg: Float) {
            sweepDeg = deg
            if (visibility == VISIBLE) invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val d = resources.displayMetrics.density
            val rad = 18f * d
            val radii = if (sideRight) {
                floatArrayOf(rad, rad, 0f, 0f, 0f, 0f, rad, rad)
            } else {
                floatArrayOf(0f, 0f, rad, rad, rad, rad, 0f, 0f)
            }
            path.reset()
            rect.set(0f, 0f, w, h)
            path.addRoundRect(rect, radii, Path.Direction.CW)

            val colors = if (sideRight) intArrayOf(0xF0262A38.toInt(), 0xF014161F.toInt())
            else intArrayOf(0xF014161F.toInt(), 0xF0262A38.toInt())
            bgPaint.shader = LinearGradient(0f, 0f, w, 0f, colors, null, Shader.TileMode.CLAMP)
            canvas.drawPath(path, bgPaint)

            strokePaint.strokeWidth = 1f * d
            canvas.drawPath(path, strokePaint)

            // 中间发光迷你手机轮廓
            val pw = 11f * d
            val ph = 21f * d
            val offsetX = if (sideRight) 2f * d else -2f * d
            val px = (w - pw) / 2f + offsetX
            val py = (h - ph) / 2f
            phoneRect.set(px, py, px + pw, py + ph)
            canvas.drawRoundRect(phoneRect, 3.2f * d, 3.2f * d, phoneBgPaint)

            val shader = SweepGradient(phoneRect.centerX(), phoneRect.centerY(), RAINBOW_COLORS, null)
            matrix.setRotate(sweepDeg, phoneRect.centerX(), phoneRect.centerY())
            shader.setLocalMatrix(matrix)
            phoneBorderPaint.shader = shader
            phoneBorderPaint.strokeWidth = 1.5f * d
            canvas.drawRoundRect(phoneRect, 3.2f * d, 3.2f * d, phoneBorderPaint)

            // 迷你手机底部导航条
            val barW = 5f * d
            val barH = 1.2f * d
            val bx = phoneRect.centerX() - barW / 2f
            val by = phoneRect.bottom - 3f * d
            canvas.drawRoundRect(bx, by, bx + barW, by + barH, barH, barH, homeBarPaint)
        }
    }

    private companion object {
        const val COLOR_INK = 0xFF0E1220.toInt()
        const val COLOR_CHIP_BG = 0xA612141C.toInt()
        const val COLOR_ACTIVE_DOT = 0xFF22D3EE.toInt()
        const val COLOR_STOP_PILL = 0xE6FF5A5F.toInt()

        val RAINBOW_COLORS = intArrayOf(
            0xFFFF5F6D.toInt(),
            0xFFFFB347.toInt(),
            0xFFFFE66D.toInt(),
            0xFF4ADE80.toInt(),
            0xFF22D3EE.toInt(),
            0xFF6C7BFF.toInt(),
            0xFFC06CFF.toInt(),
            0xFFFF5F6D.toInt(),
        )
    }
}
