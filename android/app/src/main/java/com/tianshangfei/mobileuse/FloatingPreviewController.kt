package com.tianshangfei.mobileuse

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.tianshangfei.mobileuse.background.BackgroundDisplayController
import kotlin.math.abs

/**
 * 后台虚拟屏悬浮预览小窗（参考 DSH Go 与 Agent-VScreen）。
 *
 * 特点：
 * - 始终带 FLAG_NOT_FOCUSABLE，绝不抢占用户主屏焦点与输入法。
 * - 仅在后台虚拟屏活跃且用户开启预览并授予悬浮窗权限时显示；销毁虚拟屏时自动隐藏。
 * - 支持拖到屏幕左/右侧停靠、一键收成贴边小球（收起后停止拉取预览帧省电）、一键移交主屏接管、一键停止。
 */
class FloatingPreviewController(
    context: Context,
    private val onHandoffToMain: () -> Unit,
    private val onStopBackground: () -> Unit,
) : BackgroundDisplayController.PreviewSink {
    private val app = context.applicationContext
    private val wm = app.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: View? = null
    private var expandedPanel: LinearLayout? = null
    private var collapsedBubble: View? = null
    private var previewImage: ImageView? = null
    private var statusText: TextView? = null
    private var currentBitmap: Bitmap? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    @Volatile
    private var shown: Boolean = false

    @Volatile
    private var collapsed: Boolean = false

    @Volatile
    private var currentLabel: String = "后台屏运行中"

    override fun isPreviewActive(): Boolean = shown && !collapsed

    override fun onPreviewFrame(bitmap: Bitmap) {
        mainHandler.post {
            if (!shown || collapsed || previewImage == null) {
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
        currentLabel = label
        mainHandler.post {
            if (!Settings.canDrawOverlays(app)) return@post
            if (rootView == null) {
                attachWindow()
            }
            statusText?.text = currentLabel
        }
    }

    fun updateStatus(label: String) {
        currentLabel = label
        mainHandler.post {
            statusText?.text = label
        }
    }

    fun hide() {
        mainHandler.post {
            shown = false
            collapsed = false
            rootView?.let { runCatching { wm.removeView(it) } }
            rootView = null
            expandedPanel = null
            collapsedBubble = null
            previewImage = null
            statusText = null
            layoutParams = null
            currentBitmap?.recycle()
            currentBitmap = null
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachWindow() {
        val density = app.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val container = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 1. 展开态：半透明深色小窗（标题 + 实时画面 + 收起/接管/停止）
        val panel = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6161B22"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#4438BDF8"))
            }
        }

        val header = TextView(app).apply {
            text = currentLabel
            textSize = 11f
            setTextColor(Color.parseColor("#E6EDF3"))
            maxLines = 1
            setPadding(dp(2), 0, dp(2), dp(6))
        }
        statusText = header
        panel.addView(header)

        val image = ImageView(app).apply {
            layoutParams = LinearLayout.LayoutParams(dp(136), dp(240))
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF0B0E14"))
                cornerRadius = dp(8).toFloat()
            }
            clipToOutline = true
        }
        previewImage = image
        panel.addView(image)

        val actions = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        actions.addView(actionChip("收起", "#26FFFFFF", "#E6EDF3") { setCollapsed(true) })
        actions.addView(spacer(dp(4)))
        actions.addView(actionChip("主屏接管", "#3338BDF8", "#7DD3FC") { onHandoffToMain() })
        actions.addView(spacer(dp(4)))
        actions.addView(actionChip("停止", "#33F85149", "#FF7B72") { onStopBackground() })
        panel.addView(actions)

        // 2. 折叠态：贴边小圆球（停止抽帧省电；点击展开）
        val bubble = TextView(app).apply {
            text = "云"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E61F6FEB"))
                setStroke(dp(2), Color.parseColor("#AAFFFFFF"))
            }
            visibility = View.GONE
        }

        container.addView(panel)
        container.addView(bubble)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(140)
        }

        val dragListener = createDragTouchListener(params, container) {
            if (collapsed) setCollapsed(false)
        }
        header.setOnTouchListener(dragListener)
        image.setOnTouchListener(dragListener)
        bubble.setOnTouchListener(dragListener)

        runCatching {
            wm.addView(container, params)
            rootView = container
            expandedPanel = panel
            collapsedBubble = bubble
            layoutParams = params
            shown = true
            collapsed = false
        }
    }

    private fun setCollapsed(value: Boolean) {
        collapsed = value
        expandedPanel?.visibility = if (value) View.GONE else View.VISIBLE
        collapsedBubble?.visibility = if (value) View.VISIBLE else View.GONE
        if (value) {
            previewImage?.setImageDrawable(null)
            currentBitmap?.recycle()
            currentBitmap = null
        }
    }

    private fun actionChip(label: String, bgHex: String, textHex: String, onClick: () -> Unit): TextView {
        val density = app.resources.displayMetrics.density
        return TextView(app).apply {
            text = label
            textSize = 10.5f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(textHex))
            setPadding((6 * density).toInt(), (4 * density).toInt(), (6 * density).toInt(), (4 * density).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 8 * density
            }
            setOnClickListener { onClick() }
        }
    }

    private fun spacer(widthPx: Int): View = View(app).apply {
        layoutParams = LinearLayout.LayoutParams(widthPx, 1)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createDragTouchListener(
        params: WindowManager.LayoutParams,
        container: View,
        onTap: () -> Unit,
    ): View.OnTouchListener {
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        val slop = (8 * app.resources.displayMetrics.density).toInt()
        return View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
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
                        params.x = (initialX + dx).coerceAtLeast(0)
                        params.y = (initialY + dy).coerceAtLeast(0)
                        runCatching { wm.updateViewLayout(container, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        onTap()
                    } else {
                        // 松手吸附屏幕左右边缘
                        val screenW = app.resources.displayMetrics.widthPixels
                        val viewW = container.width.coerceAtLeast(1)
                        val margin = (8 * app.resources.displayMetrics.density).toInt()
                        params.x = if (params.x + viewW / 2 < screenW / 2) margin else (screenW - viewW - margin).coerceAtLeast(0)
                        runCatching { wm.updateViewLayout(container, params) }
                    }
                    true
                }
                else -> false
            }
        }
    }
}
