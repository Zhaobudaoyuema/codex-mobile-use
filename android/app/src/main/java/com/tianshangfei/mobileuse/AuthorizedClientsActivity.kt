package com.tianshangfei.mobileuse

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsetsController
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.tianshangfei.mobileuse.core.ClientAuthPolicy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 已授权电脑管理与审批页（v0.13.0）：
 * - 生成 1 小时一次性配对码（用完即废）
 * - 查看待审批电脑的基础信息（主机名/系统/用户名/真实IP/机器指纹/公钥指纹）并批准或拒绝
 * - 查看每台已授权电脑的活跃时间、剩余天数，支持设置「长期信任」或一键秒级吊销
 * - 兼容过渡开关：3 台电脑都完成独立注册后，一键关闭旧版共享私钥
 */
class AuthorizedClientsActivity : Activity() {

    private lateinit var contentContainer: LinearLayout
    private var storeListener: (() -> Unit)? = null
    private val dateFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFFF5F6F8.toInt()
        window.insetsController?.setSystemBarsAppearance(
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFF5F6F8.toInt())
            fitsSystemWindows = true
        }

        // 顶栏
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16f), dp(14f), dp(16f), dp(12f))
        }
        val backBtn = TextView(this).apply {
            text = "‹ 返回"
            setTextColor(0xFF1F2937.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4f), dp(14f), dp(4f))
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = "已授权电脑"
            setTextColor(0xFF111827.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        }
        topBar.addView(backBtn)
        topBar.addView(title)
        root.addView(topBar)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(4f), dp(16f), dp(28f))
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
        render()
    }

    override fun onPause() {
        storeListener?.let { MobileUseForegroundService.instance?.clientsStore?.removeListener(it) }
        storeListener = null
        super.onPause()
    }

    private fun render() {
        contentContainer.removeAllViews()
        val svc = MobileUseForegroundService.instance
        if (svc == null) {
            contentContainer.addView(makeHintText("后台服务未运行，请返回首页启动服务。"))
            return
        }
        val store = svc.clientsStore
        val now = System.currentTimeMillis()

        // 1. 配对新电脑卡片
        val pairCard = makeCard()
        pairCard.addView(makeSectionTitle("添加新电脑（1 小时一次性配对码）"))
        pairCard.addView(
            makeHintText("每台电脑在本地独立生成私钥，发出去的 Skill 不含任何密钥。配对码 1 小时内有效且用完即废。"),
        )
        val curCode = store.activePairingCode
        val expMs = store.activePairingExpiresAtMs
        if (curCode != null && expMs > now) {
            val remMin = ((expMs - now) / 60_000L).coerceAtLeast(1L)
            val codeBox = TextView(this).apply {
                text = curCode
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setTextColor(0xFF111827.toInt())
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(0xFFF3F4F6.toInt())
                    cornerRadius = dp(10f).toFloat()
                }
                setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(10f) }
            }
            pairCard.addView(codeBox)
            pairCard.addView(makeHintText("剩余约 $remMin 分钟有效 · 在新电脑运行 auth-login --code $curCode"))
            val btnRow = makeActionRow()
            btnRow.addView(
                makeButton("复制配对码", 0xFF111827.toInt(), Color.WHITE) {
                    copyText("天上飞配对码", curCode)
                    Toast.makeText(this, "已复制配对码：$curCode", Toast.LENGTH_SHORT).show()
                },
            )
            btnRow.addView(
                makeButton("重新生成", 0xFFE5E7EB.toInt(), 0xFF111827.toInt()) {
                    svc.generateAndPushPairingCode()
                },
                marginStart(8),
            )
            pairCard.addView(btnRow)
        } else {
            val btnRow = makeActionRow()
            btnRow.addView(
                makeButton("+ 生成 1 小时配对码", 0xFF111827.toInt(), Color.WHITE) {
                    val code = svc.generateAndPushPairingCode()
                    if (code != null) {
                        copyText("天上飞配对码", code)
                        Toast.makeText(this, "配对码已生成并复制：$code", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "云端未连接，请先等待在线后再生成", Toast.LENGTH_SHORT).show()
                    }
                },
            )
            pairCard.addView(btnRow)
        }
        contentContainer.addView(pairCard)

        // 2. 待审批请求卡片
        val pendings = store.listPendingRequests()
        for (req in pendings) {
            val card = makeCard(strokeColor = 0xFFF59E0B.toInt())
            card.addView(makeSectionTitle("⚡ 新电脑申请授权：${req.name}"))
            val meta = buildString {
                append("槽位：${req.slot}\n")
                if (req.hostname.isNotBlank() || req.os.isNotBlank()) {
                    append("主机：${req.hostname.ifBlank { "-" }} · ${req.os.ifBlank { "-" }}\n")
                }
                if (req.username.isNotBlank()) append("用户：${req.username}\n")
                if (req.sourceIp.isNotBlank()) append("来源 IP：${req.sourceIp}\n")
                if (req.machineFingerprint.isNotBlank()) append("机器指纹：${req.machineFingerprint}\n")
                append("公钥指纹：${req.pubkeyHex.take(12)}")
            }
            card.addView(makeBodyText(meta))
            val row = makeActionRow()
            row.addView(
                makeButton("拒绝", 0xFFFEE2E2.toInt(), 0xFFB91C1C.toInt()) {
                    svc.decideClientAuth(req.requestId, approved = false, trusted = false)
                },
            )
            row.addView(
                makeButton("批准 (7天/30天)", 0xFF10B981.toInt(), Color.WHITE) {
                    svc.decideClientAuth(req.requestId, approved = true, trusted = false)
                    Toast.makeText(this, "已批准 ${req.name}（7天闲置失效 / 最长30天）", Toast.LENGTH_SHORT).show()
                },
                marginStart(8),
            )
            row.addView(
                makeButton("长期信任", 0xFF2563EB.toInt(), Color.WHITE) {
                    svc.decideClientAuth(req.requestId, approved = true, trusted = true)
                    Toast.makeText(this, "已批准 ${req.name} 为长期信任设备", Toast.LENGTH_SHORT).show()
                },
                marginStart(8),
            )
            card.addView(row)
            contentContainer.addView(card)
        }

        // 3. 已授权电脑列表
        val listHeader = TextView(this).apply {
            text = "已登记电脑（${store.listClients().size} 台）"
            setTextColor(0xFF4B5563.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4f), dp(14f), dp(4f), dp(6f))
        }
        contentContainer.addView(listHeader)

        val clients = store.listClients()
        if (clients.isEmpty()) {
            val emptyCard = makeCard()
            emptyCard.addView(makeHintText("暂无通过配对码注册的独立电脑。点击上方「生成 1 小时配对码」即可为 Mac / Codex / Muse 分配独立密钥。"))
            contentContainer.addView(emptyCard)
        } else {
            for (c in clients) {
                contentContainer.addView(buildClientCard(svc, c, now))
            }
        }

        // 4. 兼容旧共享密钥开关
        val legacyCard = makeCard()
        val switchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val legacyLabelCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        legacyLabelCol.addView(makeSectionTitle("兼容旧版共享私钥"))
        legacyLabelCol.addView(
            makeHintText("将 Mac / Codex / Muse 全部用配对码单独注册完后，关闭此开关即可让旧版共享密钥全部失效。"),
        )
        val sw = Switch(this).apply {
            isChecked = store.allowLegacySharedKey()
            setOnCheckedChangeListener { _, checked ->
                store.setAllowLegacySharedKey(checked)
                Toast.makeText(
                    this@AuthorizedClientsActivity,
                    if (checked) "已开启旧版共享密钥兼容" else "已停用旧版共享密钥，仅允许已批准电脑",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        switchRow.addView(legacyLabelCol)
        switchRow.addView(sw)
        legacyCard.addView(switchRow)
        contentContainer.addView(legacyCard)
    }

    private fun buildClientCard(
        svc: MobileUseForegroundService,
        c: ClientAuthPolicy.ClientRecord,
        nowMs: Long,
    ): LinearLayout {
        val check = ClientAuthPolicy.checkAuthorization(c, nowMs)
        val statusText = when {
            c.revoked -> "已吊销"
            check is ClientAuthPolicy.CheckResult.Denied -> when (check.code) {
                ClientAuthPolicy.ERR_IDLE_EXPIRED -> "闲置超7天失效"
                ClientAuthPolicy.ERR_EXPIRED -> "已满30天过期"
                else -> "已失效"
            }
            c.trusted -> "长期信任"
            else -> "有效 · 剩 ${ClientAuthPolicy.remainingDays(c, nowMs) ?: 0} 天"
        }
        val statusColor = when {
            c.revoked || check is ClientAuthPolicy.CheckResult.Denied -> 0xFFDC2626.toInt()
            c.trusted -> 0xFF2563EB.toInt()
            else -> 0xFF059669.toInt()
        }

        val card = makeCard()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "${c.name}  (${c.slot})"
            setTextColor(0xFF111827.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val badge = TextView(this).apply {
            text = statusText
            setTextColor(statusColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
        }
        header.addView(title)
        header.addView(badge)
        card.addView(header)

        val details = buildString {
            if (c.hostname.isNotBlank() || c.os.isNotBlank()) {
                append("设备：${c.hostname.ifBlank { "-" }} · ${c.os.ifBlank { "-" }}")
                if (c.username.isNotBlank()) append(" (${c.username})")
                append("\n")
            }
            append("授权于：${dateFmt.format(Date(c.createdAtMs))}  ·  最近活跃：${dateFmt.format(Date(c.lastActiveAtMs))}\n")
            val ipInfo = c.lastIp.ifBlank { c.registeredIp }
            if (ipInfo.isNotBlank()) append("最近 IP：$ipInfo  ·  ")
            if (c.machineFingerprint.isNotBlank()) append("指纹：${c.machineFingerprint}  ·  ")
            append("公钥：${c.pubkeyShort()}")
        }
        card.addView(makeBodyText(details))

        val row = makeActionRow()
        if (!c.revoked) {
            row.addView(
                makeButton(
                    if (c.trusted) "取消长期信任" else "设为长期信任",
                    0xFFE5E7EB.toInt(),
                    0xFF111827.toInt(),
                ) {
                    svc.setClientTrusted(c.clientId, !c.trusted)
                },
            )
            row.addView(
                makeButton("一键吊销", 0xFFFEE2E2.toInt(), 0xFFB91C1C.toInt()) {
                    svc.revokeAuthorizedClient(c.clientId)
                    Toast.makeText(this, "已吊销 ${c.name}，该电脑立即失去操作权限", Toast.LENGTH_SHORT).show()
                },
                marginStart(8),
            )
        } else {
            row.addView(
                makeButton("移除记录", 0xFFE5E7EB.toInt(), 0xFF4B5563.toInt()) {
                    svc.clientsStore.deleteClient(c.clientId)
                },
            )
        }
        card.addView(row)
        return card
    }

    private fun copyText(label: String, text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun makeCard(strokeColor: Int = 0xFFE5E7EB.toInt()): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(14f).toFloat()
            setStroke(dp(1f).coerceAtLeast(1), strokeColor)
        }
        setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12f) }
    }

    private fun makeSectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(0xFF111827.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun makeHintText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(0xFF6B7280.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setPadding(0, dp(4f), 0, 0)
    }

    private fun makeBodyText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(0xFF374151.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setLineSpacing(dp(2f).toFloat(), 1f)
        setPadding(0, dp(6f), 0, 0)
    }

    private fun makeActionRow(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.START
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10f) }
    }

    private fun makeButton(label: String, bgColor: Int, textColor: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(9f).toFloat()
            }
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            setOnClickListener { onClick() }
        }

    private fun marginStart(dpVal: Int): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { marginStart = dp(dpVal.toFloat()) }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v,
        resources.displayMetrics,
    ).toInt()
}
