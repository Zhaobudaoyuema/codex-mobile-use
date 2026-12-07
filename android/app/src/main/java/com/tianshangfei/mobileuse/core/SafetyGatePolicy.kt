package com.tianshangfei.mobileuse.core

/**
 * 手机端原生 SafetyGate 安全护栏策略（纯 Kotlin，可 JVM 单测）：
 * 作为手机端最终防线，AI 改提示词也无法绕过：
 * - 应用三档规则：不碰（BLOCK）/ 每步确认（CONFIRM_EVERY）/ 照常（NORMAL）
 * - 默认锁死支付宝、银行、券商、钱包类应用（用户可在手机「安全护栏」页显式调整）
 * - 默认拦截系统设置、应用安装器、权限页与天上飞自身，防止 AI 篡改授权或自批
 * - 高危敏感动作（支付/下单/转账/删除/注销/卸载）触发手机原生确认卡
 */
object SafetyGatePolicy {
    enum class AppRule(val wire: String, val label: String) {
        BLOCK("block", "不碰"),
        CONFIRM_EVERY("confirm", "每步确认"),
        NORMAL("normal", "照常");

        companion object {
            fun fromWire(raw: String?): AppRule? = values().firstOrNull { it.wire == raw }
        }
    }

    sealed class Decision {
        object Allow : Decision()
        data class Block(val code: String, val reason: String) : Decision()
        data class RequireConfirm(val reason: String, val scopeKey: String) : Decision()
    }

    const val SELF_PACKAGE = "com.tianshangfei.mobileuse"
    const val CONFIRM_TIMEOUT_MS = 30_000L
    const val SESSION_ALLOW_TTL_MS = 10L * 60L * 1000L // 本轮允许最长 10 分钟或该虚拟屏释放即失效

    val DEFAULT_BLOCKED_PACKAGES: LinkedHashMap<String, String> = linkedMapOf(
        "com.eg.android.AlipayGphone" to "支付宝",
        "com.unionpay" to "云闪付",
        "com.mipay.wallet" to "小米钱包",
        "cmb.pb" to "招商银行",
        "com.cmbchina.ccd.pluto.cmbActivity" to "掌上生活",
        "com.icbc" to "中国工商银行",
        "com.chinamworld.main" to "中国建设银行",
        "com.chinamworld.bocmbci" to "中国银行",
        "com.android.bankabc" to "中国农业银行",
        "com.bankcomm.Bankcomm" to "交通银行",
        "com.pingan.paces.ccms" to "平安口袋银行",
        "com.cib.cibmb" to "兴业银行",
        "com.spdbccc.app" to "浦大喜奔",
        "com.ecitic.bank.mobile" to "中信银行",
        "com.cebbank.mobile.cemb" to "中国光大银行",
        "com.hexin.plat.android" to "同花顺",
        "com.eastmoney.android.berlin" to "东方财富",
        "com.lphtsccft" to "涨乐财富通",
        "com.futunn.tradercn" to "富途牛牛",
    )

    val SYSTEM_PROTECTED_PACKAGES: Set<String> = setOf(
        "com.android.settings",
        "com.miui.securitycenter",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
    )

    val SENSITIVE_KEYWORDS: List<String> = listOf(
        "立即支付", "确认支付", "去支付", "付款", "确认付款", "立即付款",
        "转账", "确认转账", "免密支付", "开通免密",
        "提交订单", "确认下单", "立即下单", "立即购买", "确认购买",
        "删除账号", "注销账号", "确认注销", "卸载", "确认删除", "清空全部",
        "支付密码", "授权登录",
    )

    private val READ_ONLY_ACTIONS = setOf(
        ActionType.DEVICE_STATUS,
        ActionType.DEVICE_APPS,
        ActionType.DEVICE_DIAGNOSTICS,
        ActionType.DISPLAY_RELEASE,
        ActionType.UI_OBSERVE,
        ActionType.UI_WAIT_FOR,
        ActionType.APP_HANDOFF_TO_MAIN,
    )

    private val MUTATING_ACTIONS = setOf(
        ActionType.UI_TAP,
        ActionType.UI_DOUBLE_TAP,
        ActionType.UI_LONG_PRESS,
        ActionType.UI_INPUT,
        ActionType.UI_KEY,
        ActionType.UI_BATCH,
        ActionType.APP_LAUNCH,
        ActionType.APP_OPEN_URL,
    )

    fun effectiveAppRule(
        packageName: String,
        customRules: Map<String, AppRule>,
    ): AppRule {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return AppRule.NORMAL
        customRules[pkg]?.let { return it }
        if (pkg in DEFAULT_BLOCKED_PACKAGES) return AppRule.BLOCK
        return AppRule.NORMAL
    }

    fun matchedSensitiveKeyword(text: String?): String? {
        if (text.isNullOrBlank()) return null
        for (kw in SENSITIVE_KEYWORDS) {
            if (text.contains(kw)) return kw
        }
        return null
    }

    fun evaluate(
        packageName: String,
        actionType: String,
        targetHint: String = "",
        customRules: Map<String, AppRule> = emptyMap(),
        protectSelf: Boolean = true,
        protectSystem: Boolean = true,
        confirmSensitive: Boolean = true,
        sessionAllowed: Boolean = false,
    ): Decision {
        if (actionType in READ_ONLY_ACTIONS) return Decision.Allow
        val pkg = packageName.trim()

        // 1. 防止 AI 操作天上飞自身（避免自批权限或改动安全设置）
        if (protectSelf && pkg == SELF_PACKAGE) {
            return Decision.Block(
                ErrorCode.SAFETY_BLOCKED,
                "安全护栏已阻止操作「天上飞」自身，防止篡改授权或安全配置",
            )
        }

        // 2. 防止 AI 修改系统设置、权限页与安装器
        if (protectSystem && pkg in SYSTEM_PROTECTED_PACKAGES) {
            return Decision.Block(
                ErrorCode.SAFETY_BLOCKED,
                "安全护栏已阻止操作系统设置/权限页（$pkg）；如需临时放开请在「天上飞 → 安全护栏」调整",
            )
        }

        // 3. 应用三档分级规则
        when (effectiveAppRule(pkg, customRules)) {
            AppRule.BLOCK -> {
                val appLabel = DEFAULT_BLOCKED_PACKAGES[pkg] ?: pkg
                return Decision.Block(
                    ErrorCode.SAFETY_BLOCKED,
                    "应用「$appLabel」在安全护栏「不碰」名单中，已拦截操作",
                )
            }
            AppRule.CONFIRM_EVERY -> {
                if (!sessionAllowed && actionType in MUTATING_ACTIONS) {
                    return Decision.RequireConfirm(
                        reason = "「$pkg」已设为每步确认",
                        scopeKey = "app:$pkg",
                    )
                }
            }
            AppRule.NORMAL -> Unit
        }

        // 4. 高危敏感动作关键词（支付/下单/转账/注销/删除等），即便普通应用也强制弹出手机原生确认
        if (confirmSensitive && actionType in MUTATING_ACTIONS) {
            val hit = matchedSensitiveKeyword(targetHint)
            if (hit != null) {
                return Decision.RequireConfirm(
                    reason = "检测到高危敏感操作「$hit」",
                    scopeKey = "sensitive:$pkg:$hit",
                )
            }
        }

        return Decision.Allow
    }
}
