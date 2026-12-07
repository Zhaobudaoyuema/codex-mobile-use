package com.tianshangfei.mobileuse

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.tianshangfei.mobileuse.core.AuditLogPolicy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 手机本地操作审计记录页（仅本地存储、不脱敏、支持按电脑筛选与一键清空）。
 */
class AuditLogActivity : Activity() {
    companion object {
        const val EXTRA_CLIENT_ID = "client_id"
        const val EXTRA_CLIENT_NAME = "client_name"
    }

    private lateinit var store: AuditLogStore
    private lateinit var contentContainer: LinearLayout
    private lateinit var countView: TextView
    private var filterClientId: String = ""
    private var filterClientName: String = ""
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())

    private val colorScreen by lazy { getColor(R.color.screen) }
    private val colorSurface by lazy { getColor(R.color.surface) }
    private val colorSurfaceSubtle by lazy { getColor(R.color.surface_subtle) }
    private val colorAccent by lazy { getColor(R.color.accent) }
    private val colorAccentDark by lazy { getColor(R.color.accent_dark) }
    private val colorAccentSoft by lazy { getColor(R.color.accent_soft) }
    private val colorTextPrimary by lazy { getColor(R.color.text_primary) }
    private val colorTextSecondary by lazy { getColor(R.color.text_secondary) }
    private val colorTextMuted by lazy { getColor(R.color.text_muted) }
    private val colorStatusOk by lazy { getColor(R.color.status_ok) }
    private val colorStroke by lazy { getColor(R.color.stroke) }
    private val colorDivider by lazy { getColor(R.color.divider) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = MobileUseForegroundService.instance?.auditStore ?: AuditLogStore(this)
        filterClientId = intent.getStringExtra(EXTRA_CLIENT_ID).orEmpty().trim()
        filterClientName = intent.getStringExtra(EXTRA_CLIENT_NAME).orEmpty().trim()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colorScreen)
            fitsSystemWindows = true
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20f), dp(16f), dp(20f), dp(12f))
        }
        topBar.addView(
            TextView(this).apply {
                text = "‹ 返回"
                setTextColor(colorTextSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(40f)
                setPadding(0, 0, dp(14f), 0)
                setOnClickListener { finish() }
            },
        )
        topBar.addView(
            TextView(this).apply {
                text = if (filterClientName.isNotBlank()) "$filterClientName · 记录" else "操作记录"
                setTextColor(colorTextPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        if (filterClientId.isEmpty()) {
            topBar.addView(
                TextView(this).apply {
                    text = "清空"
                    setTextColor(colorAccentDark)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setPadding(dp(10f), dp(6f), dp(4f), dp(6f))
                    setOnClickListener { confirmClear() }
                },
            )
        }
        root.addView(topBar)

        countView = TextView(this).apply {
            setTextColor(colorTextMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(24f), 0, dp(24f), dp(10f))
        }
        root.addView(countView)

        val scroll = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), 0, dp(20f), dp(32f))
        }
        scroll.addView(contentContainer)
        root.addView(scroll)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        contentContainer.removeAllViews()
        val entries = store.listEntries(filterClientId.ifBlank { null }, limit = 200)
        countView.text = "仅存于本机私有目录 · 滚动保留近 500 条 / 7 天 · 当前显示 ${entries.size} 条"
        if (entries.isEmpty()) {
            val card = makeCard(paddingDp = 24f)
            card.gravity = Gravity.CENTER_HORIZONTAL
            card.addView(
                TextView(this).apply {
                    text = ">_"
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTextColor(colorAccent)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        setColor(colorAccentSoft)
                        cornerRadius = dp(10f).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(40f), dp(40f))
                },
            )
            card.addView(
                TextView(this).apply {
                    text = "暂无操作记录"
                    setTextColor(colorTextPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(0, dp(12f), 0, dp(4f))
                },
            )
            card.addView(
                TextView(this).apply {
                    text = "后续电脑端发来的启动应用、点击、输入、拦截记录都会按时间线记在这里。"
                    setTextColor(colorTextSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    gravity = Gravity.CENTER
                },
            )
            contentContainer.addView(card)
            return
        }

        for (e in entries) {
            contentContainer.addView(buildEntryCard(e))
        }
    }

    private fun buildEntryCard(e: AuditLogPolicy.Entry): LinearLayout {
        val card = makeCard(paddingDp = 15f)
        val (badgeText, badgeBg, badgeFg) = when (e.outcome) {
            "ok" -> Triple("成功", 0xFFEAF7EE.toInt(), colorStatusOk)
            "safety_blocked" -> Triple("护栏拦截", colorAccentSoft, colorAccentDark)
            "safety_denied" -> Triple("已拒绝", colorAccentSoft, colorAccentDark)
            else -> Triple(e.errorCode.ifBlank { "失败" }, 0xFFFFF1E6.toInt(), 0xFFC2410C.toInt())
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(this).apply {
                text = timeFmt.format(Date(e.tsMs))
                typeface = Typeface.MONOSPACE
                setTextColor(colorTextMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        header.addView(
            TextView(this).apply {
                text = "${e.costMs}ms"
                typeface = Typeface.MONOSPACE
                setTextColor(colorTextMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, 0, dp(8f), 0)
            },
        )
        header.addView(
            TextView(this).apply {
                text = badgeText
                setTextColor(badgeFg)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                background = GradientDrawable().apply {
                    setColor(badgeBg)
                    cornerRadius = dp(999f).toFloat()
                }
                setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
            },
        )
        card.addView(header)

        val appLabel = resolveAppName(e.packageName)
        card.addView(
            TextView(this).apply {
                text = buildString {
                    append(actionChinese(e.action))
                    if (appLabel.isNotBlank()) append(" · $appLabel")
                }
                setTextColor(colorTextPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(0, dp(6f), 0, 0)
            },
        )

        if (e.detail.isNotBlank()) {
            card.addView(
                TextView(this).apply {
                    text = e.detail
                    setTextColor(colorTextSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setLineSpacing(dp(2f).toFloat(), 1f)
                    setTextIsSelectable(true)
                    setPadding(0, dp(4f), 0, 0)
                },
            )
        }

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8f), 0, 0)
        }
        footer.addView(
            TextView(this).apply {
                text = "${e.clientName.ifBlank { e.clientId.ifBlank { "本机" } }}  ·  ${e.slot}"
                typeface = Typeface.MONOSPACE
                setTextColor(colorTextMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                background = GradientDrawable().apply {
                    setColor(colorSurfaceSubtle)
                    cornerRadius = dp(6f).toFloat()
                }
                setPadding(dp(7f), dp(2f), dp(7f), dp(2f))
            },
        )
        card.addView(footer)
        return card
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("清空全部本地操作记录？")
            .setMessage("清空后不可恢复。")
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton("清空") { _, _ ->
                store.clear()
                Toast.makeText(this, "已清空操作记录", Toast.LENGTH_SHORT).show()
                render()
            }
            .show()
    }

    private fun actionChinese(type: String): String = when (type) {
        "app.launch" -> "打开应用"
        "app.open_url" -> "直达链接"
        "app.take_from_main" -> "接手主屏应用"
        "app.handoff_to_main" -> "切回主屏接管"
        "display.release" -> "释放后台虚拟屏"
        "ui.observe" -> "观察页面"
        "ui.tap" -> "点击"
        "ui.double_tap" -> "双击"
        "ui.long_press" -> "长按"
        "ui.swipe" -> "滑动"
        "ui.input" -> "输入文字"
        "ui.key" -> "按键"
        "ui.back" -> "返回"
        "ui.batch" -> "批量动作"
        "ui.wait_for" -> "等待元素"
        "ui.scroll_to" -> "滚动查找"
        else -> type
    }

    private fun resolveAppName(pkg: String): String {
        if (pkg.isBlank()) return ""
        return runCatching {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString().trim().ifBlank { pkg }
        }.getOrDefault(pkg)
    }

    private fun makeCard(paddingDp: Float): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(colorSurface)
            cornerRadius = dp(16f).toFloat()
            setStroke(dp(1f).coerceAtLeast(1), colorStroke)
        }
        val p = dp(paddingDp)
        setPadding(p, p, p, p)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10f) }
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v,
        resources.displayMetrics,
    ).toInt()
}
