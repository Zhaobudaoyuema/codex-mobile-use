package com.tianshangfei.mobileuse

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.tianshangfei.mobileuse.core.ClientAuthPolicy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 已授权电脑管理与审批页：
 * 与「天上飞」红翼终端图标一脉相承的精密航空工具风格（纯白卡片 + 暖石底 + 碳黑墨 + 信号红点缀）。
 */
class AuthorizedClientsActivity : Activity() {

    private lateinit var contentContainer: LinearLayout
    private lateinit var headerPill: TextView
    private var storeListener: (() -> Unit)? = null
    private val dateFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    private val handler = Handler(Looper.getMainLooper())
    private val periodicRefresh = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 15_000L)
        }
    }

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
    private val colorOkSoft = 0xFFEAF7EE.toInt()
    private val colorRippleDark = 0x1A000000
    private val colorRippleLight = 0x26FFFFFF

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colorScreen)
            fitsSystemWindows = true
        }

        // 顶栏：返回 + 标题 + 状态计数胶囊（与首页 / 无线调试页统一结构与边距）
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20f), dp(16f), dp(20f), dp(12f))
        }
        val backBtn = TextView(this).apply {
            text = "‹ 返回"
            setTextColor(colorTextSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(40f)
            setPadding(0, 0, dp(14f), 0)
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = "已授权电脑"
            setTextColor(colorTextPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerPill = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(11f), dp(5f), dp(11f), dp(5f))
        }
        topBar.addView(backBtn)
        topBar.addView(title)
        topBar.addView(headerPill)
        root.addView(topBar)

        val scroll = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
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
        val svc = MobileUseForegroundService.instance
        if (svc != null) {
            val l: () -> Unit = { runOnUiThread { render() } }
            storeListener = l
            svc.clientsStore.addListener(l)
        }
        handler.removeCallbacks(periodicRefresh)
        handler.post(periodicRefresh)
    }

    override fun onPause() {
        handler.removeCallbacks(periodicRefresh)
        storeListener?.let { MobileUseForegroundService.instance?.clientsStore?.removeListener(it) }
        storeListener = null
        super.onPause()
    }

    private fun render() {
        try {
            renderInternal()
        } catch (t: Throwable) {
            contentContainer.removeAllViews()
            val card = makeCard(radiusDp = 18f, paddingDp = 20f)
            card.addView(makeSubtitle("页面渲染异常：${t.javaClass.simpleName}: ${t.message}"))
            contentContainer.addView(card)
        }
    }

    private fun renderInternal() {
        contentContainer.removeAllViews()
        val svc = MobileUseForegroundService.instance
        if (svc == null) {
            styleHeaderPill("服务未运行", colorSurfaceSubtle, colorTextMuted, stroke = false)
            val card = makeCard(radiusDp = 20f, paddingDp = 22f)
            card.addView(makeEyebrow(">_ 服务状态"))
            card.addView(makeCardTitle("后台服务未运行", topMarginDp = 6f))
            card.addView(makeSubtitle("请返回首页确认服务已启动后再管理已授权电脑。", topMarginDp = 6f))
            contentContainer.addView(card)
            return
        }

        val store = svc.clientsStore
        val now = System.currentTimeMillis()
        val pendings = store.listPendingRequests()
        val clients = store.listClients()
        val activeCount = store.activeClientCount()

        if (pendings.isNotEmpty()) {
            styleHeaderPill("${pendings.size} 条待审批", colorAccentSoft, colorAccentDark, stroke = false)
        } else if (activeCount > 0) {
            styleHeaderPill("$activeCount 台活跃", colorOkSoft, colorStatusOk, stroke = false)
        } else {
            styleHeaderPill("0 台活跃", colorSurface, colorTextSecondary, stroke = true)
        }

        // 1. 焦点卡：新增终端配对
        contentContainer.addView(buildPairingCard(svc, store, now))

        // 2. 待审批请求卡（高亮信号红描边，仅在有新设备申请时出现）
        for (req in pendings) {
            contentContainer.addView(buildPendingCard(svc, req))
        }

        // 3. 已授权终端列表
        val listHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(10f), dp(4f), dp(10f))
        }
        listHeader.addView(
            TextView(this).apply {
                text = "已授权终端"
                setTextColor(colorTextSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        listHeader.addView(
            TextView(this).apply {
                text = "共 ${clients.size} 台"
                setTextColor(colorTextMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.MONOSPACE
            },
        )
        contentContainer.addView(listHeader)

        if (clients.isEmpty()) {
            contentContainer.addView(buildEmptyClientsCard())
        } else {
            for (c in clients) {
                contentContainer.addView(buildClientCard(svc, c, now))
            }
        }
    }

    private fun buildPairingCard(
        svc: MobileUseForegroundService,
        store: AuthorizedClientsStore,
        now: Long,
    ): LinearLayout {
        val card = makeCard(radiusDp = 20f, paddingDp = 22f)
        card.addView(makeEyebrow(">_ 新增终端配对"))
        card.addView(makeCardTitle("一次性配对码", topMarginDp = 6f))
        card.addView(makeSubtitle("1 小时有效 · 用完即废 · 私钥仅存于电脑本地", topMarginDp = 6f))

        val curCode = store.activePairingCode
        val expMs = store.activePairingExpiresAtMs
        if (curCode != null && expMs > now) {
            val remMin = ((expMs - now) / 60_000L).coerceAtLeast(1L)

            val ticket = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = makeRippleSurface(colorScreen, colorRippleDark, 14f, strokeColor = colorStroke)
                setPadding(dp(16f), dp(18f), dp(16f), dp(16f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(16f) }
                setOnClickListener {
                    copyText("天上飞配对码", curCode)
                    Toast.makeText(this@AuthorizedClientsActivity, "已复制配对码：$curCode", Toast.LENGTH_SHORT).show()
                }
            }
            ticket.addView(
                TextView(this).apply {
                    text = curCode
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                    letterSpacing = 0.08f
                    setTextColor(colorTextPrimary)
                    gravity = Gravity.CENTER
                },
            )
            ticket.addView(
                TextView(this).apply {
                    text = "剩余约 $remMin 分钟 · 点击复制"
                    setTextColor(colorAccentDark)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    background = makePillDrawable(colorAccentSoft)
                    setPadding(dp(10f), dp(3f), dp(10f), dp(3f))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(10f) }
                },
            )
            card.addView(ticket)

            card.addView(
                TextView(this).apply {
                    text = "把配对码发给电脑端 AI，或在终端执行 auth-login 即可发起接入申请"
                    setTextColor(colorTextMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    gravity = Gravity.CENTER
                    setLineSpacing(dp(2f).toFloat(), 1f)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(10f) }
                },
            )

            val btnRow = makeActionRow(topMarginDp = 16f)
            btnRow.addView(
                makeActionButton("复制配对码", colorControlPrimary, Color.WHITE, heightDp = 46f) {
                    copyText("天上飞配对码", curCode)
                    Toast.makeText(this, "已复制配对码：$curCode", Toast.LENGTH_SHORT).show()
                },
                equalWeightParams(),
            )
            btnRow.addView(
                makeActionButton("重新生成", colorControlSecondary, colorTextPrimary, heightDp = 46f) {
                    val next = svc.generateAndPushPairingCode()
                    if (next != null) {
                        copyText("天上飞配对码", next)
                        Toast.makeText(this, "已刷新并复制新配对码：$next", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "云端未连接，请稍后重试", Toast.LENGTH_SHORT).show()
                    }
                },
                equalWeightParams(marginStartDp = 10f),
            )
            card.addView(btnRow)
        } else {
            val primaryBtn = makeActionButton("生成 1 小时配对码", colorControlPrimary, Color.WHITE, heightDp = 48f) {
                val code = svc.generateAndPushPairingCode()
                if (code != null) {
                    copyText("天上飞配对码", code)
                    Toast.makeText(this, "配对码已生成并复制：$code", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "云端未连接，请先等待在线后再生成", Toast.LENGTH_SHORT).show()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(48f),
                ).apply { topMargin = dp(18f) }
            }
            card.addView(primaryBtn)
        }

        return card
    }

    private fun buildPendingCard(
        svc: MobileUseForegroundService,
        req: ClientAuthPolicy.PendingAuthRequest,
    ): LinearLayout {
        val card = makeCard(
            radiusDp = 20f,
            paddingDp = 20f,
            strokeColor = colorAccent,
            strokeWidthDp = 1.5f,
        )

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(
            TextView(this).apply {
                text = "● 待审批 · 新终端申请"
                setTextColor(colorAccentDark)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                background = makePillDrawable(colorAccentSoft)
                setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            },
        )
        topRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        topRow.addView(makeMonospaceChip(req.slot))
        card.addView(topRow)

        card.addView(makeCardTitle(req.name, sizeSp = 18f, topMarginDp = 12f))
        card.addView(makeDivider(verticalMarginDp = 12f))

        val env = listOf(req.hostname, req.os).filter { it.isNotBlank() }.joinToString(" · ")
        if (env.isNotBlank()) card.addView(makeSpecRow("设备环境", env, mono = false))
        if (req.username.isNotBlank()) card.addView(makeSpecRow("系统用户", req.username, mono = true))
        if (req.sourceIp.isNotBlank()) card.addView(makeSpecRow("来源 IP", req.sourceIp, mono = true))
        if (req.machineFingerprint.isNotBlank()) card.addView(makeSpecRow("机器指纹", req.machineFingerprint, mono = true))
        card.addView(makeSpecRow("公钥指纹", req.pubkeyHex.take(12), mono = true))

        val approvePrimary = makeActionButton(
            "批准接入（7天闲置 / 30天）",
            colorControlPrimary,
            Color.WHITE,
            heightDp = 46f,
        ) {
            svc.decideClientAuth(req.requestId, approved = true, trusted = false)
            Toast.makeText(this, "已批准 ${req.name}（7天闲置失效 / 最长30天）", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(46f),
            ).apply { topMargin = dp(16f) }
        }
        card.addView(approvePrimary)

        val secondaryRow = makeActionRow(topMarginDp = 10f)
        secondaryRow.addView(
            makeActionButton("批准并长期信任", colorControlSecondary, colorTextPrimary, heightDp = 42f) {
                svc.decideClientAuth(req.requestId, approved = true, trusted = true)
                Toast.makeText(this, "已批准 ${req.name} 为长期信任终端", Toast.LENGTH_SHORT).show()
            },
            equalWeightParams(),
        )
        secondaryRow.addView(
            makeActionButton("拒绝", colorAccentSoft, colorAccentDark, heightDp = 42f) {
                svc.decideClientAuth(req.requestId, approved = false, trusted = false)
                Toast.makeText(this, "已拒绝 ${req.name} 的接入申请", Toast.LENGTH_SHORT).show()
            },
            equalWeightParams(marginStartDp = 10f),
        )
        card.addView(secondaryRow)

        return card
    }

    private fun buildEmptyClientsCard(): LinearLayout {
        val card = makeCard(radiusDp = 18f, paddingDp = 24f)
        card.gravity = Gravity.CENTER_HORIZONTAL

        val iconBadge = TextView(this).apply {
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
        }
        card.addView(iconBadge)

        card.addView(
            TextView(this).apply {
                text = "暂无已授权电脑"
                setTextColor(colorTextPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(12f) }
            },
        )
        card.addView(
            TextView(this).apply {
                text = "点击上方生成一次性配对码，为 Mac、Codex 或云电脑分配独立密钥。"
                setTextColor(colorTextSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                setLineSpacing(dp(3f).toFloat(), 1f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6f) }
            },
        )
        return card
    }

    private fun buildClientCard(
        svc: MobileUseForegroundService,
        c: ClientAuthPolicy.ClientRecord,
        nowMs: Long,
    ): LinearLayout {
        val check = ClientAuthPolicy.checkAuthorization(c, nowMs)
        val isDenied = c.revoked || check is ClientAuthPolicy.CheckResult.Denied
        val statusText = when {
            c.revoked -> "已吊销"
            check is ClientAuthPolicy.CheckResult.Denied -> when (check.code) {
                ClientAuthPolicy.ERR_IDLE_EXPIRED -> "闲置失效"
                ClientAuthPolicy.ERR_EXPIRED -> "已满30天"
                else -> "已失效"
            }
            c.trusted -> "长期信任"
            else -> ClientAuthPolicy.formatRemaining(c, nowMs) ?: "有效"
        }
        val (pillBg, pillFg) = when {
            isDenied -> colorAccentSoft to colorAccentDark
            c.trusted -> colorControlPrimary to Color.WHITE
            else -> colorOkSoft to colorStatusOk
        }

        val card = makeCard(radiusDp = 18f, paddingDp = 18f)

        // 头部：电脑名称 + 槽位芯片 + 状态胶囊
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(10f) }
        }
        titleCol.addView(
            TextView(this).apply {
                text = c.name
                setTextColor(if (isDenied) colorTextSecondary else colorTextPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        val chipWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(5f) }
        }
        chipWrap.addView(makeMonospaceChip(c.slot))
        titleCol.addView(chipWrap)

        val statusPill = TextView(this).apply {
            text = statusText
            setTextColor(pillFg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = makePillDrawable(pillBg)
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
        }
        header.addView(titleCol)
        header.addView(statusPill)
        card.addView(header)

        card.addView(makeDivider(verticalMarginDp = 12f))

        // 结构化双列硬件/会话参数表
        val hostOs = listOf(c.hostname, c.os).filter { it.isNotBlank() }.joinToString(" · ")
        val envText = buildString {
            append(hostOs.ifBlank { "-" })
            if (c.username.isNotBlank()) append(" (${c.username})")
        }
        card.addView(makeSpecRow("设备环境", envText, mono = false))
        card.addView(makeSpecRow("授权时间", dateFmt.format(Date(c.createdAtMs)), mono = true))
        card.addView(makeSpecRow("最近活跃", dateFmt.format(Date(c.lastActiveAtMs)), mono = true))
        val ipInfo = c.lastIp.ifBlank { c.registeredIp }
        if (ipInfo.isNotBlank()) {
            card.addView(makeSpecRow("最近 IP", ipInfo, mono = true))
        }
        val fpSummary = buildString {
            if (c.machineFingerprint.isNotBlank()) append("${c.machineFingerprint} · ")
            append(c.pubkeyShort())
        }
        card.addView(makeSpecRow("标识指纹", fpSummary, mono = true))

        // 底部操作栏（查看操作记录 + 信任/吊销）
        val auditCount = svc.auditStore.totalCount(c.clientId)
        val auditBtn = makeActionButton(
            if (auditCount > 0) "查看操作记录（$auditCount 条）" else "查看操作记录",
            colorSurfaceSubtle,
            colorTextPrimary,
            heightDp = 38f,
        ) {
            startActivity(
                Intent(this, AuditLogActivity::class.java)
                    .putExtra(AuditLogActivity.EXTRA_CLIENT_ID, c.clientId)
                    .putExtra(AuditLogActivity.EXTRA_CLIENT_NAME, c.name),
            )
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(38f),
            ).apply { topMargin = dp(12f) }
        }
        card.addView(auditBtn)

        val row = makeActionRow(topMarginDp = 10f)
        if (!c.revoked) {
            row.addView(
                makeActionButton(
                    if (c.trusted) "取消长期信任" else "设为长期信任",
                    colorControlSecondary,
                    colorTextPrimary,
                    heightDp = 42f,
                ) {
                    svc.setClientTrusted(c.clientId, !c.trusted)
                },
                equalWeightParams(),
            )
            row.addView(
                makeActionButton("吊销授权", colorAccentSoft, colorAccentDark, heightDp = 42f) {
                    confirmRevoke(svc, c)
                },
                equalWeightParams(marginStartDp = 10f),
            )
        } else {
            row.addView(
                makeActionButton("移除此记录", colorControlSecondary, colorTextSecondary, heightDp = 42f) {
                    svc.clientsStore.deleteClient(c.clientId)
                },
                equalWeightParams(),
            )
        }
        card.addView(row)
        return card
    }

    private fun confirmRevoke(svc: MobileUseForegroundService, c: ClientAuthPolicy.ClientRecord) {
        AlertDialog.Builder(this)
            .setTitle("吊销「${c.name}」的授权？")
            .setMessage("吊销后该电脑的所有令牌与私钥将立即失效，无法再操作你的手机。之后如需恢复，需重新生成配对码授权。")
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton("立即吊销") { _, _ ->
                svc.revokeAuthorizedClient(c.clientId)
                Toast.makeText(this, "已吊销 ${c.name}，该电脑立即失去权限", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun styleHeaderPill(text: String, bgColor: Int, textColor: Int, stroke: Boolean) {
        headerPill.text = text
        headerPill.setTextColor(textColor)
        headerPill.background = makePillDrawable(
            bgColor,
            strokeColor = if (stroke) colorStroke else null,
        )
    }

    private fun copyText(label: String, text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun makeCard(
        radiusDp: Float = 18f,
        paddingDp: Float = 18f,
        strokeColor: Int = colorStroke,
        strokeWidthDp: Float = 1f,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(colorSurface)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(strokeWidthDp).coerceAtLeast(1), strokeColor)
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

    private fun makeCardTitle(text: String, sizeSp: Float = 20f, topMarginDp: Float = 0f): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(colorTextPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(topMarginDp) }
        }

    private fun makeSubtitle(text: String, topMarginDp: Float = 4f): TextView = TextView(this).apply {
        this.text = text
        setTextColor(colorTextSecondary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setLineSpacing(dp(3f).toFloat(), 1f)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(topMarginDp) }
    }

    private fun makeMonospaceChip(text: String): TextView = TextView(this).apply {
        this.text = text
        typeface = Typeface.MONOSPACE
        setTextColor(colorTextSecondary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        background = GradientDrawable().apply {
            setColor(colorSurfaceSubtle)
            cornerRadius = dp(6f).toFloat()
        }
        setPadding(dp(7f), dp(2f), dp(7f), dp(2f))
    }

    private fun makeSpecRow(label: String, value: String, mono: Boolean): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(3.5f), 0, dp(3.5f))
            addView(
                TextView(this@AuthorizedClientsActivity).apply {
                    text = label
                    setTextColor(colorTextMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    layoutParams = LinearLayout.LayoutParams(dp(68f), LinearLayout.LayoutParams.WRAP_CONTENT)
                },
            )
            addView(
                TextView(this@AuthorizedClientsActivity).apply {
                    text = value
                    setTextColor(colorTextPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, if (mono) 12f else 12.5f)
                    typeface = if (mono) Typeface.MONOSPACE else Typeface.DEFAULT
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
        }

    private fun makeDivider(verticalMarginDp: Float): View = View(this).apply {
        setBackgroundColor(colorDivider)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(1f).coerceAtLeast(1),
        ).apply {
            topMargin = dp(verticalMarginDp)
            bottomMargin = dp(verticalMarginDp)
        }
    }

    private fun makeActionRow(topMarginDp: Float = 14f): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(topMarginDp) }
    }

    private fun makeActionButton(
        label: String,
        bgColor: Int,
        textColor: Int,
        heightDp: Float = 44f,
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        minHeight = dp(heightDp)
        val rippleColor = if (bgColor == colorControlPrimary) colorRippleLight else colorRippleDark
        background = makeRippleSurface(bgColor, rippleColor, 12f)
        setPadding(dp(12f), 0, dp(12f), 0)
        setOnClickListener { onClick() }
    }

    private fun equalWeightParams(marginStartDp: Float = 0f): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(marginStartDp)
        }

    private fun makePillDrawable(bgColor: Int, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(999f).toFloat()
            if (strokeColor != null) {
                setStroke(dp(1f).coerceAtLeast(1), strokeColor)
            }
        }

    private fun makeRippleSurface(
        bgColor: Int,
        rippleColor: Int,
        radiusDp: Float,
        strokeColor: Int? = null,
    ): RippleDrawable {
        val content = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null) {
                setStroke(dp(1f).coerceAtLeast(1), strokeColor)
            }
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, null)
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v,
        resources.displayMetrics,
    ).toInt()
}
