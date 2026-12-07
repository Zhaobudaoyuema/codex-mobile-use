package com.tianshangfei.mobileuse

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.tianshangfei.mobileuse.core.SafetyGatePolicy

/**
 * 手机端原生「安全护栏」配置页：
 * - 硬性保护开关（天上飞自身、系统设置/安装器、高危操作弹窗确认）
 * - 应用三档分级名单（不碰 / 每步确认 / 照常），默认锁死支付宝/银行/券商
 */
class SafetySettingsActivity : Activity() {
    private lateinit var store: SafetyGateStore
    private lateinit var contentContainer: LinearLayout
    private lateinit var headerPill: TextView

    private val colorScreen by lazy { getColor(R.color.screen) }
    private val colorSurface by lazy { getColor(R.color.surface) }
    private val colorSurfaceSubtle by lazy { getColor(R.color.surface_subtle) }
    private val colorAccent by lazy { getColor(R.color.accent) }
    private val colorAccentDark by lazy { getColor(R.color.accent_dark) }
    private val colorAccentSoft by lazy { getColor(R.color.accent_soft) }
    private val colorControlPrimary by lazy { getColor(R.color.control_primary) }
    private val colorControlSecondary by lazy { getColor(R.color.control_secondary) }
    private val colorTextPrimary by lazy { getColor(R.color.text_primary) }
    private val colorTextSecondary by lazy { getColor(R.color.text_secondary) }
    private val colorTextMuted by lazy { getColor(R.color.text_muted) }
    private val colorStatusOk by lazy { getColor(R.color.status_ok) }
    private val colorStroke by lazy { getColor(R.color.stroke) }
    private val colorDivider by lazy { getColor(R.color.divider) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = MobileUseForegroundService.instance?.safetyStore ?: SafetyGateStore(this)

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
                text = "安全护栏"
                setTextColor(colorTextPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        headerPill = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(11f), dp(5f), dp(11f), dp(5f))
        }
        topBar.addView(headerPill)
        root.addView(topBar)

        val scroll = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(4f), dp(20f), dp(32f))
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
        val blocked = store.blockedAppCount()
        headerPill.text = "$blocked 个不碰"
        headerPill.setTextColor(colorStatusOk)
        headerPill.background = makePill(0xFFEAF7EE.toInt())

        // Card 1: 硬性保护开关
        val guardCard = makeCard(radiusDp = 20f, paddingDp = 20f)
        guardCard.addView(makeEyebrow(">_ 手机本地最终防线"))
        guardCard.addView(makeTitle("核心安全保护", topMarginDp = 6f))
        guardCard.addView(makeSub("规则保存在手机本地执行，云端 AI 无法通过修改提示词绕过。", topMarginDp = 4f))
        guardCard.addView(makeDivider(12f))

        guardCard.addView(
            makeGuardSwitch(
                title = "保护「天上飞」自身",
                caption = "禁止 AI 点按或修改天上飞的授权、安全配置",
                checked = store.protectSelf(),
            ) { next ->
                if (!next) {
                    confirmDisable("关闭「保护天上飞自身」？", "关闭后 AI 将能操作天上飞界面，存在篡改授权风险。") {
                        store.setProtectSelf(false)
                        render()
                    }
                } else {
                    store.setProtectSelf(true)
                    render()
                }
            },
        )
        guardCard.addView(makeDivider(8f))
        guardCard.addView(
            makeGuardSwitch(
                title = "保护系统设置与安装器",
                caption = "禁止 AI 修改系统设置、权限页与安装卸载弹窗",
                checked = store.protectSystem(),
            ) { next ->
                if (!next) {
                    confirmDisable("关闭「保护系统设置」？", "关闭后 AI 可以点击系统设置和权限页，建议用完立即恢复。") {
                        store.setProtectSystem(false)
                        render()
                    }
                } else {
                    store.setProtectSystem(true)
                    render()
                }
            },
        )
        guardCard.addView(makeDivider(8f))
        guardCard.addView(
            makeGuardSwitch(
                title = "高危操作手机原生确认",
                caption = "触发支付、下单、转账、注销、卸载等关键词时弹窗二次确认（30s 超时自动拒绝）",
                checked = store.confirmSensitive(),
            ) { next ->
                store.setConfirmSensitive(next)
                render()
            },
        )
        contentContainer.addView(guardCard)

        // Card 2: 应用分级名单
        val listHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(8f), dp(4f), dp(10f))
        }
        listHeader.addView(
            TextView(this).apply {
                text = "应用分级名单"
                setTextColor(colorTextSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        listHeader.addView(
            TextView(this).apply {
                text = "+ 添加应用"
                setTextColor(colorAccentDark)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(dp(8f), dp(4f), dp(4f), dp(4f))
                setOnClickListener { showAddAppDialog() }
            },
        )
        contentContainer.addView(listHeader)

        val customRules = store.rulesSnapshot()
        val displayPackages = LinkedHashSet<String>().apply {
            addAll(customRules.keys)
            // 默认列出手机上实际已安装的默认受保护金融 App，若没安装也展示常用几款方便管理
            for (pkg in SafetyGatePolicy.DEFAULT_BLOCKED_PACKAGES.keys) {
                if (isPackageInstalled(pkg) || pkg in setOf("com.eg.android.AlipayGphone", "com.unionpay", "cmb.pb")) {
                    add(pkg)
                }
            }
        }

        val appsCard = makeCard(radiusDp = 18f, paddingDp = 16f)
        var first = true
        for (pkg in displayPackages) {
            if (!first) appsCard.addView(makeDivider(10f))
            first = false
            val rule = store.effectiveRule(pkg)
            appsCard.addView(buildAppRuleRow(pkg, rule))
        }
        contentContainer.addView(appsCard)
    }

    private fun buildAppRuleRow(pkg: String, current: SafetyGatePolicy.AppRule): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val label = resolveAppName(pkg)
        row.addView(
            TextView(this).apply {
                text = label
                setTextColor(colorTextPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
        )
        row.addView(
            TextView(this).apply {
                text = pkg
                typeface = Typeface.MONOSPACE
                setTextColor(colorTextMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )

        val segRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8f) }
        }
        for ((idx, option) in SafetyGatePolicy.AppRule.values().withIndex()) {
            val active = option == current
            val (bg, fg) = when {
                active && option == SafetyGatePolicy.AppRule.BLOCK -> colorAccentSoft to colorAccentDark
                active && option == SafetyGatePolicy.AppRule.CONFIRM_EVERY -> colorControlPrimary to Color.WHITE
                active -> 0xFFEAF7EE.toInt() to colorStatusOk
                else -> colorSurfaceSubtle to colorTextSecondary
            }
            val btn = TextView(this).apply {
                text = option.label
                setTextColor(fg)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL)
                gravity = Gravity.CENTER
                minHeight = dp(34f)
                val drawable = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(9f).toFloat()
                }
                background = RippleDrawable(ColorStateList.valueOf(0x1A000000), drawable, null)
                setOnClickListener {
                    if (option == current) return@setOnClickListener
                    if (current == SafetyGatePolicy.AppRule.BLOCK && pkg in SafetyGatePolicy.DEFAULT_BLOCKED_PACKAGES) {
                        confirmDisable(
                            "放宽「$label」限制？",
                            "该应用属于支付/金融类默认保护应用，设为「${option.label}」后 AI 将可操作该应用，确认继续？",
                        ) {
                            store.setAppRule(pkg, option)
                            render()
                        }
                    } else {
                        store.setAppRule(pkg, option)
                        render()
                    }
                }
            }
            segRow.addView(
                btn,
                LinearLayout.LayoutParams(0, dp(34f), 1f).apply {
                    if (idx > 0) marginStart = dp(8f)
                },
            )
        }
        row.addView(segRow)
        return row
    }

    private fun showAddAppDialog() {
        val installed = runCatching {
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            packageManager.queryIntentActivities(launcher, 0)
                .map { it.activityInfo.packageName }
                .distinct()
                .filter { it != packageName }
                .map { pkg -> resolveAppName(pkg) to pkg }
                .sortedBy { it.first.lowercase() }
        }.getOrDefault(emptyList())

        val labels = (installed.map { "${it.first} (${it.second})" } + "手动输入包名…").toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择要配置规则的应用")
            .setItems(labels) { _, which ->
                if (which < installed.size) {
                    val pkg = installed[which].second
                    showRulePickerDialog(pkg)
                } else {
                    showManualPackageDialog()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showManualPackageDialog() {
        val input = EditText(this).apply {
            hint = "例如 com.tencent.mm"
            setPadding(dp(18f), dp(14f), dp(18f), dp(14f))
        }
        AlertDialog.Builder(this)
            .setTitle("输入应用包名")
            .setView(input)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton("下一步") { _, _ ->
                val pkg = input.text.toString().trim()
                if (pkg.isBlank() || '.' !in pkg) {
                    Toast.makeText(this, "请输入有效包名", Toast.LENGTH_SHORT).show()
                } else {
                    showRulePickerDialog(pkg)
                }
            }
            .show()
    }

    private fun showRulePickerDialog(pkg: String) {
        val options = arrayOf("不碰（彻底拦截 AI 操作）", "每步确认（每次操作弹出确认）", "照常（仅拦截高危关键词）")
        AlertDialog.Builder(this)
            .setTitle("设置「${resolveAppName(pkg)}」规则")
            .setItems(options) { _, which ->
                val rule = SafetyGatePolicy.AppRule.values()[which]
                store.setAppRule(pkg, rule)
                render()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmDisable(title: String, msg: String, onConfirm: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setNegativeButton(R.string.cancel) { _, _ -> render() }
            .setPositiveButton("确认修改") { _, _ -> onConfirm() }
            .show()
    }

    private fun makeGuardSwitch(
        title: String,
        caption: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit,
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4f), 0, dp(4f))
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(12f) }
        }
        textCol.addView(
            TextView(this).apply {
                text = title
                setTextColor(colorTextPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
        )
        textCol.addView(
            TextView(this).apply {
                text = caption
                setTextColor(colorTextSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setLineSpacing(dp(2f).toFloat(), 1f)
                setPadding(0, dp(3f), 0, 0)
            },
        )
        val sw = Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
        }
        row.addView(textCol)
        row.addView(sw)
        return row
    }

    private fun isPackageInstalled(pkg: String): Boolean = runCatching {
        packageManager.getApplicationInfo(pkg, 0)
        true
    }.getOrDefault(false)

    private fun resolveAppName(pkg: String): String {
        SafetyGatePolicy.DEFAULT_BLOCKED_PACKAGES[pkg]?.let { return it }
        return runCatching {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString().trim().ifBlank { pkg }
        }.getOrDefault(pkg)
    }

    private fun makeCard(radiusDp: Float, paddingDp: Float): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(colorSurface)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1f).coerceAtLeast(1), colorStroke)
        }
        val p = dp(paddingDp)
        setPadding(p, p, p, p)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12f) }
    }

    private fun makeEyebrow(text: String): TextView = TextView(this).apply {
        this.text = text
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(colorAccent)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        letterSpacing = 0.06f
    }

    private fun makeTitle(text: String, topMarginDp: Float = 0f): TextView = TextView(this).apply {
        this.text = text
        setTextColor(colorTextPrimary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(topMarginDp) }
    }

    private fun makeSub(text: String, topMarginDp: Float = 0f): TextView = TextView(this).apply {
        this.text = text
        setTextColor(colorTextSecondary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setLineSpacing(dp(2.5f).toFloat(), 1f)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(topMarginDp) }
    }

    private fun makeDivider(marginDp: Float): View = View(this).apply {
        setBackgroundColor(colorDivider)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(1f).coerceAtLeast(1),
        ).apply {
            topMargin = dp(marginDp)
            bottomMargin = dp(marginDp)
        }
    }

    private fun makePill(bgColor: Int): GradientDrawable = GradientDrawable().apply {
        setColor(bgColor)
        cornerRadius = dp(999f).toFloat()
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v,
        resources.displayMetrics,
    ).toInt()
}
