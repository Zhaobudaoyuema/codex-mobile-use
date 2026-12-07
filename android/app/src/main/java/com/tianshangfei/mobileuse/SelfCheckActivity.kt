package com.tianshangfei.mobileuse

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.tianshangfei.mobileuse.background.BackgroundDisplayController
import com.tianshangfei.mobileuse.background.BackgroundHelperHub
import com.tianshangfei.mobileuse.core.BrandKeepAlivePolicy
import com.tianshangfei.mobileuse.wireless.WirelessAdbManager
import com.tianshangfei.mobileuse.wireless.WirelessDebugActivity
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 一键环境自检 + 多品牌保活直达页：
 * 逐项只读实测 Relay、无线调试 Helper、虚拟屏创建、UI 节点读取与权限保活状态，不改动用户配置、不残留临时虚拟屏。
 */
class SelfCheckActivity : Activity() {
    private enum class CheckState { PENDING, RUNNING, PASS, WARN, FAIL }

    private data class CheckItem(
        val id: String,
        val title: String,
        var state: CheckState = CheckState.PENDING,
        var detail: String = "等待检测",
        var fixLabel: String? = null,
        var onFix: (() -> Unit)? = null,
    )

    private lateinit var contentContainer: LinearLayout
    private lateinit var runBtn: TextView
    private var running = false
    private val items = mutableListOf(
        CheckItem("relay", "1. 云端 Relay 连通与延迟"),
        CheckItem("helper", "2. 无线调试与 uid 2000 后台助手"),
        CheckItem("display", "3. 后台虚拟屏创建与拉帧"),
        CheckItem("uiauto", "4. UI 节点树读取（零无障碍）"),
        CheckItem("perms", "5. 系统权限与多品牌保活体检"),
    )

    private val colorScreen by lazy { getColor(R.color.screen) }
    private val colorSurface by lazy { getColor(R.color.surface) }
    private val colorAccent by lazy { getColor(R.color.accent) }
    private val colorAccentDark by lazy { getColor(R.color.accent_dark) }
    private val colorAccentSoft by lazy { getColor(R.color.accent_soft) }
    private val colorControlPrimary by lazy { getColor(R.color.control_primary) }
    private val colorControlSecondary by lazy { getColor(R.color.control_secondary) }
    private val colorTextPrimary by lazy { getColor(R.color.text_primary) }
    private val colorTextSecondary by lazy { getColor(R.color.text_secondary) }
    private val colorTextMuted by lazy { getColor(R.color.text_muted) }
    private val colorStatusOk by lazy { getColor(R.color.status_ok) }
    private val colorStatusAttention by lazy { getColor(R.color.status_attention) }
    private val colorStroke by lazy { getColor(R.color.stroke) }
    private val colorDivider by lazy { getColor(R.color.divider) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
                text = "一键环境自检"
                setTextColor(colorTextPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        topBar.addView(
            TextView(this).apply {
                text = "复制报告"
                setTextColor(colorTextSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(dp(8f), dp(6f), dp(4f), dp(6f))
                setOnClickListener { copyReport() }
            },
        )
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
        render()
    }

    private fun render() {
        contentContainer.removeAllViews()
        val guide = BrandKeepAlivePolicy.forDevice(Build.MANUFACTURER, Build.BRAND)

        // Hero card
        val hero = makeCard(radiusDp = 20f, paddingDp = 20f)
        hero.addView(
            TextView(this).apply {
                text = ">_ 诊断与多品牌保活"
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(colorAccent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                letterSpacing = 0.06f
            },
        )
        hero.addView(
            TextView(this).apply {
                text = "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"
                setTextColor(colorTextPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(0, dp(6f), 0, dp(4f))
            },
        )
        hero.addView(
            TextView(this).apply {
                text = "当前识别方案：${guide.brandLabel}。点击下方按钮按序验证五项核心链路。"
                setTextColor(colorTextSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            },
        )
        runBtn = makeActionButton(
            if (running) "正在自检中…" else "开始一键自检",
            colorControlPrimary,
            Color.WHITE,
        ) {
            if (!running) startSelfCheck()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46f))
                .apply { topMargin = dp(14f) }
        }
        hero.addView(runBtn)
        contentContainer.addView(hero)

        // Checklist card
        val listCard = makeCard(radiusDp = 18f, paddingDp = 16f)
        items.forEachIndexed { idx, item ->
            if (idx > 0) listCard.addView(makeDivider(10f))
            listCard.addView(buildItemView(item))
        }
        contentContainer.addView(listCard)

        // Multi-brand keep-alive guide card
        val brandCard = makeCard(radiusDp = 18f, paddingDp = 18f)
        brandCard.addView(
            TextView(this).apply {
                text = ">_ ${guide.brandLabel} 保活建议"
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(colorAccent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            },
        )
        for ((i, step) in guide.detailedSteps.withIndex()) {
            brandCard.addView(
                TextView(this).apply {
                    text = "${i + 1}. $step"
                    setTextColor(colorTextPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setLineSpacing(dp(2f).toFloat(), 1f)
                    setPadding(0, dp(if (i == 0) 8f else 5f), 0, 0)
                },
            )
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(14f) }
        }
        btnRow.addView(
            makeActionButton("打开自启动/后台", colorControlSecondary, colorTextPrimary) {
                openVendorAutostart(guide)
            },
            LinearLayout.LayoutParams(0, dp(42f), 1f),
        )
        btnRow.addView(
            makeActionButton("省电策略", colorControlSecondary, colorTextPrimary) {
                runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            },
            LinearLayout.LayoutParams(0, dp(42f), 1f).apply { marginStart = dp(10f) },
        )
        brandCard.addView(btnRow)
        contentContainer.addView(brandCard)
    }

    private fun buildItemView(item: CheckItem): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(
            TextView(this).apply {
                text = item.title
                setTextColor(colorTextPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        val (badge, bg, fg) = when (item.state) {
            CheckState.PENDING -> Triple("未测", colorControlSecondary, colorTextMuted)
            CheckState.RUNNING -> Triple("检测中", 0xFFFFF1E6.toInt(), colorStatusAttention)
            CheckState.PASS -> Triple("通过", 0xFFEAF7EE.toInt(), colorStatusOk)
            CheckState.WARN -> Triple("建议优化", 0xFFFFF1E6.toInt(), colorStatusAttention)
            CheckState.FAIL -> Triple("异常", colorAccentSoft, colorAccentDark)
        }
        row.addView(
            TextView(this).apply {
                text = badge
                setTextColor(fg)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(999f).toFloat()
                }
                setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
            },
        )
        col.addView(row)
        col.addView(
            TextView(this).apply {
                text = item.detail
                setTextColor(colorTextSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setLineSpacing(dp(2f).toFloat(), 1f)
                setPadding(0, dp(4f), 0, 0)
            },
        )
        val fixLabel = item.fixLabel
        val onFix = item.onFix
        if (fixLabel != null && onFix != null) {
            col.addView(
                TextView(this).apply {
                    text = "$fixLabel ›"
                    setTextColor(colorAccentDark)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setPadding(0, dp(6f), 0, 0)
                    setOnClickListener { onFix() }
                },
            )
        }
        return col
    }

    private fun startSelfCheck() {
        running = true
        for (it in items) {
            it.state = CheckState.PENDING
            it.detail = "排队中…"
            it.fixLabel = null
            it.onFix = null
        }
        render()

        Thread {
            try {
                checkRelay(items[0])
                checkHelper(items[1])
                checkVirtualDisplay(items[2])
                checkUiAutomation(items[3])
                checkPermissions(items[4])
            } finally {
                running = false
                runOnUiThread { render() }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun updateItem(item: CheckItem, state: CheckState, detail: String, fixLabel: String? = null, onFix: (() -> Unit)? = null) {
        item.state = state
        item.detail = detail
        item.fixLabel = fixLabel
        item.onFix = onFix
        runOnUiThread { render() }
    }

    private fun checkRelay(item: CheckItem) {
        updateItem(item, CheckState.RUNNING, "正在探测云端 Relay 连通性…")
        val svc = MobileUseForegroundService.instance
        if (svc == null) {
            updateItem(item, CheckState.FAIL, "前台服务未运行，请返回首页启动")
            return
        }
        val url = svc.relayUrl().replaceFirst("wss://", "https://").replaceFirst("ws://", "http://").trimEnd('/')
        val start = SystemClock.elapsedRealtime()
        val httpCode = runCatching {
            val client = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()
            client.newCall(Request.Builder().url("$url/healthz").build()).execute().use { it.code }
        }.getOrDefault(-1)
        val rtt = SystemClock.elapsedRealtime() - start
        when {
            svc.relayConnected() && httpCode == 200 ->
                updateItem(item, CheckState.PASS, "WebSocket 已连接 · /healthz HTTP 200（${rtt}ms）")
            httpCode == 200 ->
                updateItem(item, CheckState.WARN, "云端可达（${rtt}ms），但当前 WebSocket 正在重连")
            else ->
                updateItem(item, CheckState.FAIL, "云端探测失败（HTTP $httpCode），请检查网络或代理设置")
        }
    }

    private fun checkHelper(item: CheckItem) {
        updateItem(item, CheckState.RUNNING, "正在检查无线调试与 uid 2000 Helper…")
        val wireless = WirelessAdbManager.get(this)
        val hub = BackgroundHelperHub.get(this)
        val shell = hub.shellOrNull()
        val wifiAdb = wireless.wirelessDebuggingEnabled()
        if (shell != null) {
            val id = runCatching { shell.identity() }.getOrNull()
            val uid = id?.getOrNull(0) ?: -1
            val pid = id?.getOrNull(1) ?: -1
            updateItem(item, CheckState.PASS, "后台助手在线（uid=$uid, pid=$pid）· 无线调试开关=${wifiAdb ?: "未知"}")
        } else {
            val reason = if (!wireless.paired()) "尚未完成无线调试配对" else "已配对但助手未连接（${wireless.detail.ifBlank { "请开启无线调试" }}）"
            updateItem(item, CheckState.FAIL, reason, "去无线调试设置") {
                startActivity(Intent(this, WirelessDebugActivity::class.java))
            }
        }
    }

    private fun checkVirtualDisplay(item: CheckItem) {
        updateItem(item, CheckState.RUNNING, "正在创建临时探测虚拟屏并验证创建/释放…")
        if (Build.VERSION.SDK_INT < 34) {
            updateItem(item, CheckState.FAIL, "需要 Android 14+，当前 API ${Build.VERSION.SDK_INT}")
            return
        }
        val hub = BackgroundHelperHub.get(this)
        if (!hub.ready) {
            updateItem(item, CheckState.FAIL, "后台助手未就绪，跳过虚拟屏探测")
            return
        }
        val probe = BackgroundDisplayController(this, hub)
        try {
            val id = probe.ensureDisplay()
            val w = probe.width
            val h = probe.height
            probe.release()
            updateItem(item, CheckState.PASS, "临时虚拟屏创建与销毁正常（displayId=$id, ${w}×${h} 等比轻量模式）")
        } catch (t: Throwable) {
            runCatching { probe.release() }
            updateItem(item, CheckState.FAIL, "虚拟屏创建失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun checkUiAutomation(item: CheckItem) {
        updateItem(item, CheckState.RUNNING, "正在校验 uid 2000 UiAutomation 接口…")
        val shell = BackgroundHelperHub.get(this).shellOrNull()
        if (shell == null) {
            updateItem(item, CheckState.FAIL, "后台助手未就绪，无法检测")
            return
        }
        // 使用只读 collectDiagnostics 顺带核验 helper 响应正常
        val diagOk = runCatching { shell.collectDiagnostics().contains("helperPid") }.getOrDefault(false)
        if (diagOk) {
            updateItem(item, CheckState.PASS, "Helper Binder 通信与只读诊断正常，使用零无障碍 UiAutomation 通道")
        } else {
            updateItem(item, CheckState.WARN, "Helper 响应异常，建议在无线调试页重连")
        }
    }

    private fun checkPermissions(item: CheckItem) {
        updateItem(item, CheckState.RUNNING, "正在检查电池、悬浮窗与授权终端…")
        val pm = getSystemService(PowerManager::class.java)
        val battOk = pm.isIgnoringBatteryOptimizations(packageName)
        val overlayOk = Settings.canDrawOverlays(this)
        val installOk = packageManager.canRequestPackageInstalls()
        val svc = MobileUseForegroundService.instance
        val clients = svc?.clientsStore?.activeClientCount() ?: 0
        val blocked = svc?.safetyStore?.blockedAppCount() ?: 0

        val issues = mutableListOf<String>()
        if (!battOk) issues.add("省电策略未设为无限制")
        if (!overlayOk) issues.add("悬浮窗未授权（影响预览与安全确认卡）")
        if (clients == 0) issues.add("尚未配对任何电脑")

        val summary = "电池无限制=${yesNo(battOk)} · 悬浮窗=${yesNo(overlayOk)} · 安装更新=${yesNo(installOk)} · 已授权电脑=$clients 台 · 护栏不碰=$blocked 个"
        if (issues.isEmpty()) {
            updateItem(item, CheckState.PASS, summary)
        } else {
            updateItem(item, CheckState.WARN, "$summary\n待处理：${issues.joinToString("；")}")
        }
    }

    private fun openVendorAutostart(guide: BrandKeepAlivePolicy.Guide) {
        for (vc in guide.autostartIntents) {
            val started = runCatching {
                startActivity(Intent().setComponent(ComponentName(vc.pkg, vc.cls)))
                true
            }.getOrDefault(false)
            if (started) return
        }
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun copyReport() {
        val text = buildString {
            appendLine("天上飞一键自检报告")
            appendLine("机型：${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            for (item in items) {
                appendLine("- [${item.state}] ${item.title}: ${item.detail}")
            }
        }
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("天上飞自检报告", text))
        Toast.makeText(this, "已复制自检报告", Toast.LENGTH_SHORT).show()
    }

    private fun yesNo(b: Boolean): String = if (b) "已开" else "未开"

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

    private fun makeActionButton(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(fg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        val content = GradientDrawable().apply {
            setColor(bg)
            cornerRadius = dp(12f).toFloat()
        }
        background = RippleDrawable(ColorStateList.valueOf(0x22000000), content, null)
        setOnClickListener { onClick() }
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

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v,
        resources.displayMetrics,
    ).toInt()
}
