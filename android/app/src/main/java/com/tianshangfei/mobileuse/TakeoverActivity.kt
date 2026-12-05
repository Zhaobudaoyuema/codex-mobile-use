package com.tianshangfei.mobileuse

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.tianshangfei.mobileuse.background.BackgroundDisplayController
import com.tianshangfei.mobileuse.core.ExecutionTarget
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 原地虚拟屏交互接管页（v0.12.1）：
 * - 用户点击提醒通知或悬浮胶囊后才打开，绝不未经同意打断主屏；
 * - App 始终留在原后台虚拟屏（displayId 不变），0 次跨屏搬移，100% 不重新加载、不丢账单/验证页栈；
 * - 真实手指触摸/滑块拖动毫秒级直透传给后台虚拟屏；底部提供快捷输入框用于验证码/文本填入；
 * - 完成后点「完成，交还 AI」立即关闭并通知等待中的 Agent 无缝续跑。
 */
class TakeoverActivity : Activity(), BackgroundDisplayController.PreviewSink {

    companion object {
        const val EXTRA_SLOT_KEY = "slot_key"
    }

    private val touchPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tianshangfei-takeover-touch").apply { isDaemon = true }
    }
    private val active = AtomicBoolean(false)

    private var slotKey: String = ExecutionTarget.DEFAULT_SLOT
    private var screenImage: ImageView? = null
    private var currentBitmap: Bitmap? = null
    private var titleView: TextView? = null
    private var subtitleView: TextView? = null
    private var inputField: EditText? = null
    private var completedExplicitly = false
    private var activeDownTime: Long = 0L

    override fun isPreviewActive(): Boolean = active.get() && !isFinishing && !isDestroyed

    override fun onPreviewFrame(bitmap: Bitmap) {
        runOnUiThread {
            if (!isPreviewActive() || screenImage == null) {
                bitmap.recycle()
                return@runOnUiThread
            }
            val old = currentBitmap
            currentBitmap = bitmap
            screenImage?.setImageBitmap(bitmap)
            old?.recycle()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = 0xFF0E1118.toInt()
        window.navigationBarColor = 0xFF0E1118.toInt()

        val svc = MobileUseForegroundService.instance
        if (svc == null) {
            finish()
            return
        }
        slotKey = intent.getStringExtra(EXTRA_SLOT_KEY)
            ?.takeIf { it.isNotBlank() }
            ?: svc.activeTakeoverSlotKey()

        val info = svc.getTakeoverInfo(slotKey)
        if (info == null) {
            Toast.makeText(this, "当前后台虚拟屏已关闭", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0B0E14.toInt())
            fitsSystemWindows = true
        }

        // 顶部控制栏
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF141824.toInt())
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvTitle = TextView(this).apply {
            text = "原地接管 · ${info.appLabel}"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val tvSub = TextView(this).apply {
            text = info.reason.ifBlank { "直接在下方操作，完成后点右侧交还 AI（不重载页面）" }
            setTextColor(0xFFA7B0C0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        titleView = tvTitle
        subtitleView = tvSub
        titleCol.addView(tvTitle)
        titleCol.addView(tvSub)
        topBar.addView(titleCol)

        val btnBack = makeChipButton("返回", 0xFF23293A.toInt(), Color.WHITE) {
            touchPool.execute { MobileUseForegroundService.instance?.forwardTakeoverBack(slotKey) }
        }
        val btnMainFallback = makeChipButton("移至主屏", 0xFF23293A.toInt(), 0xFFD1D5DB.toInt()) {
            completedExplicitly = true
            touchPool.execute {
                MobileUseForegroundService.instance?.escalateTakeoverToMainScreen(slotKey)
                runOnUiThread { finish() }
            }
        }
        val btnDone = makeChipButton("✓ 完成交还", 0xFF10B981.toInt(), Color.WHITE, bold = true) {
            completedExplicitly = true
            touchPool.execute {
                MobileUseForegroundService.instance?.completeInPlaceTakeover(slotKey)
                runOnUiThread { finish() }
            }
        }
        topBar.addView(btnBack, marginStartParams(6))
        topBar.addView(btnMainFallback, marginStartParams(6))
        topBar.addView(btnDone, marginStartParams(6))
        root.addView(topBar)

        // 中间实时交互画面
        val screenContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            setBackgroundColor(0xFF07090E.toInt())
        }
        val image = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        image.setOnTouchListener { v, event ->
            val mapped = mapTouchToDisplay(v as ImageView, event.x, event.y) ?: return@setOnTouchListener false
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN) {
                activeDownTime = SystemClock.uptimeMillis()
            }
            val downTs = activeDownTime
            val (vx, vy) = mapped
            if (action == MotionEvent.ACTION_DOWN ||
                action == MotionEvent.ACTION_MOVE ||
                action == MotionEvent.ACTION_UP ||
                action == MotionEvent.ACTION_CANCEL
            ) {
                touchPool.execute {
                    MobileUseForegroundService.instance?.forwardTakeoverTouch(slotKey, action, vx, vy, downTs)
                }
            }
            true
        }
        screenImage = image
        screenContainer.addView(image)
        root.addView(screenContainer)

        // 底部快捷验证码/文本输入栏
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF141824.toInt())
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        }
        val et = EditText(this).apply {
            hint = "先点上方输入框，再在此填入验证码/文本"
            setHintTextColor(0xFF6B7280.toInt())
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = GradientDrawable().apply {
                setColor(0xFF1E2433.toInt())
                cornerRadius = dp(8f).toFloat()
            }
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        inputField = et
        val sendInput: (Boolean) -> Unit = { submit ->
            val txt = et.text?.toString() ?: ""
            if (txt.isNotEmpty() || submit) {
                et.setText("")
                touchPool.execute {
                    val ok = MobileUseForegroundService.instance?.forwardTakeoverInput(slotKey, txt, submit) == true
                    if (!ok) {
                        runOnUiThread {
                            Toast.makeText(this, "请先轻点上方 App 里的输入框聚焦", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        et.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendInput(true)
                true
            } else {
                false
            }
        }
        val btnFill = makeChipButton("填入", 0xFF3B82F6.toInt(), Color.WHITE, bold = true) { sendInput(false) }
        val btnEnter = makeChipButton("回车", 0xFF23293A.toInt(), Color.WHITE) { sendInput(true) }
        bottomBar.addView(et)
        bottomBar.addView(btnFill, marginStartParams(6))
        bottomBar.addView(btnEnter, marginStartParams(6))
        root.addView(bottomBar)

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        active.set(true)
        MobileUseForegroundService.instance?.attachTakeoverSink(slotKey, this)
    }

    override fun onPause() {
        active.set(false)
        MobileUseForegroundService.instance?.attachTakeoverSink(slotKey, null)
        super.onPause()
    }

    override fun onDestroy() {
        active.set(false)
        MobileUseForegroundService.instance?.attachTakeoverSink(slotKey, null)
        if (!completedExplicitly) {
            MobileUseForegroundService.instance?.onTakeoverActivityDismissed(slotKey)
        }
        touchPool.shutdownNow()
        currentBitmap?.recycle()
        currentBitmap = null
        super.onDestroy()
    }

    private fun mapTouchToDisplay(view: ImageView, touchX: Float, touchY: Float): Pair<Float, Float>? {
        val svc = MobileUseForegroundService.instance ?: return null
        val info = svc.getTakeoverInfo(slotKey) ?: return null
        val dispW = info.width.takeIf { it > 0 } ?: return null
        val dispH = info.height.takeIf { it > 0 } ?: return null
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw <= 0f || vh <= 0f) return null

        val scale = minOf(vw / dispW.toFloat(), vh / dispH.toFloat())
        val contentW = dispW * scale
        val contentH = dispH * scale
        val offsetX = (vw - contentW) / 2f
        val offsetY = (vh - contentH) / 2f

        val relX = ((touchX - offsetX) / scale).coerceIn(0f, dispW - 1f)
        val relY = ((touchY - offsetY) / scale).coerceIn(0f, dispH - 1f)
        return relX to relY
    }

    private fun makeChipButton(
        label: String,
        bgColor: Int,
        textColor: Int,
        bold: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(8f).toFloat()
        }
        setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
        setOnClickListener { onClick() }
    }

    private fun marginStartParams(dpVal: Int): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { marginStart = dp(dpVal.toFloat()) }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v,
        resources.displayMetrics,
    ).toInt()
}
