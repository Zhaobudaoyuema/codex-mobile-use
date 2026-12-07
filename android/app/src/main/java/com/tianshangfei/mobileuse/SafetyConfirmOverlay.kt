package com.tianshangfei.mobileuse

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.tianshangfei.mobileuse.core.SafetyGatePolicy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 手机原生 SafetyGate 悬浮确认卡：
 * - 三档决策：允许一次 / 本轮允许 / 拒绝
 * - 30 秒倒计时未操作自动按「拒绝」处理
 * - 无悬浮窗权限时 fail-closed 直接拒绝（绝不悄悄放行）
 */
class SafetyConfirmOverlay(context: Context) {
    enum class Result {
        ALLOW_ONCE,
        ALLOW_SESSION,
        DENY,
    }

    private val app = context.applicationContext
    private val wm = app.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serialLock = Any()

    fun requestConfirm(
        clientName: String,
        appLabel: String,
        actionLabel: String,
        reason: String,
        detail: String,
        timeoutMs: Long = SafetyGatePolicy.CONFIRM_TIMEOUT_MS,
    ): Result = synchronized(serialLock) {
        if (!Settings.canDrawOverlays(app)) {
            return@synchronized Result.DENY
        }
        val latch = CountDownLatch(1)
        val decision = AtomicReference(Result.DENY)
        var attachedView: View? = null
        var tickRunnable: Runnable? = null

        fun dismiss(res: Result) {
            if (latch.count == 0L) return
            decision.set(res)
            tickRunnable?.let { mainHandler.removeCallbacks(it) }
            attachedView?.let { v -> runCatching { wm.removeView(v) } }
            attachedView = null
            latch.countDown()
        }

        mainHandler.post {
            val card = LinearLayout(app).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(20f).toFloat()
                    setStroke(dp(1.5f).coerceAtLeast(2), 0xFFE53935.toInt())
                }
                elevation = dp(16f).toFloat()
                val p = dp(18f)
                setPadding(p, p, p, p)
            }

            val topRow = LinearLayout(app).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(
                TextView(app).apply {
                    text = ">_ 安全护栏确认"
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextColor(0xFFE53935.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
            val countdownView = TextView(app).apply {
                text = "${timeoutMs / 1000L}s 后拒绝"
                typeface = Typeface.MONOSPACE
                setTextColor(0xFFC62828.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                background = GradientDrawable().apply {
                    setColor(0xFFFDECEC.toInt())
                    cornerRadius = dp(999f).toFloat()
                }
                setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
            }
            topRow.addView(countdownView)
            card.addView(topRow)

            card.addView(
                TextView(app).apply {
                    text = reason
                    setTextColor(0xFF141413.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(8f) }
                },
            )

            val meta = buildString {
                append("来源终端：$clientName\n")
                append("目标应用：$appLabel · $actionLabel")
                if (detail.isNotBlank()) append("\n操作内容：${detail.take(120)}")
            }
            card.addView(
                TextView(app).apply {
                    text = meta
                    setTextColor(0xFF5C5C58.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setLineSpacing(dp(2.5f).toFloat(), 1f)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(8f) }
                },
            )

            val btnRow = LinearLayout(app).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(14f) }
            }
            btnRow.addView(
                makeBtn("拒绝", 0xFFFDECEC.toInt(), 0xFFC62828.toInt()) { dismiss(Result.DENY) },
                LinearLayout.LayoutParams(0, dp(42f), 1f),
            )
            btnRow.addView(
                makeBtn("本轮允许", 0xFFEFEFED.toInt(), 0xFF141413.toInt()) { dismiss(Result.ALLOW_SESSION) },
                LinearLayout.LayoutParams(0, dp(42f), 1.15f).apply { marginStart = dp(8f) },
            )
            btnRow.addView(
                makeBtn("允许一次", 0xFF18181B.toInt(), Color.WHITE) { dismiss(Result.ALLOW_ONCE) },
                LinearLayout.LayoutParams(0, dp(42f), 1.15f).apply { marginStart = dp(8f) },
            )
            card.addView(btnRow)

            val screenW = app.resources.displayMetrics.widthPixels
            val cardW = (screenW - dp(32f)).coerceAtMost(dp(390f))
            val params = WindowManager.LayoutParams(
                cardW,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(48f)
            }

            val added = runCatching {
                wm.addView(card, params)
                attachedView = card
                true
            }.getOrDefault(false)
            if (!added) {
                dismiss(Result.DENY)
                return@post
            }

            val startMs = System.currentTimeMillis()
            val ticker = object : Runnable {
                override fun run() {
                    if (latch.count == 0L) return
                    val leftSec = ((timeoutMs - (System.currentTimeMillis() - startMs)) / 1000L).coerceAtLeast(0L)
                    if (leftSec <= 0L) {
                        dismiss(Result.DENY)
                    } else {
                        countdownView.text = "${leftSec}s 后拒绝"
                        mainHandler.postDelayed(this, 1000L)
                    }
                }
            }
            tickRunnable = ticker
            mainHandler.postDelayed(ticker, 1000L)
        }

        latch.await(timeoutMs + 1500L, TimeUnit.MILLISECONDS)
        mainHandler.post {
            tickRunnable?.let { mainHandler.removeCallbacks(it) }
            attachedView?.let { v -> runCatching { wm.removeView(v) } }
            attachedView = null
        }
        decision.get()
    }

    private fun makeBtn(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView = TextView(app).apply {
        text = label
        setTextColor(fg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        val content = GradientDrawable().apply {
            setColor(bg)
            cornerRadius = dp(11f).toFloat()
        }
        background = RippleDrawable(ColorStateList.valueOf(0x22000000), content, null)
        setOnClickListener { onClick() }
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v,
        app.resources.displayMetrics,
    ).toInt()
}
