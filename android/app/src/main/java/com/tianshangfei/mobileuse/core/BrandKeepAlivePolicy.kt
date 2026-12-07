package com.tianshangfei.mobileuse.core

/**
 * 多品牌 Android 后台保活引导策略（纯 Kotlin，可 JVM 单测）：
 * 自动识别小米/红米、OPPO/一加/真我、vivo/iQOO、华为/荣耀、三星与原生 Android，
 * 输出准确的系统菜单文案与优先跳转的厂商设置组件列表（不可用时自动降级到系统应用详情页）。
 */
object BrandKeepAlivePolicy {
    data class VendorComponent(val pkg: String, val cls: String)

    data class Guide(
        val brandKey: String,
        val brandLabel: String,
        val batteryTitle: String,
        val autostartTitle: String,
        val autostartCaption: String,
        val detailedSteps: List<String>,
        val autostartIntents: List<VendorComponent>,
    )

    fun forDevice(manufacturer: String, brand: String = ""): Guide {
        val m = "${manufacturer.lowercase()} ${brand.lowercase()}"
        return when {
            "xiaomi" in m || "redmi" in m || "poco" in m -> Guide(
                brandKey = "xiaomi",
                brandLabel = "小米 / 红米 (HyperOS)",
                batteryTitle = "省电策略（小米/红米必配）",
                autostartTitle = "自启动与后台保活（HyperOS）",
                autostartCaption = "开启自启动、省电选「无限制」，并在多任务卡片向下锁住天上飞",
                detailedSteps = listOf(
                    "应用详情 → 省电策略 → 设为「无限制」",
                    "应用详情 → 开启「自启动」与「后台弹出界面」",
                    "打开最近任务，长按天上飞卡片点「锁定」防清后台",
                ),
                autostartIntents = listOf(
                    VendorComponent("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                    VendorComponent("com.miui.securitycenter", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"),
                ),
            )
            "oppo" in m || "oneplus" in m || "realme" in m -> Guide(
                brandKey = "oppo",
                brandLabel = "OPPO / 一加 / 真我 (ColorOS)",
                batteryTitle = "耗电管理（ColorOS 必配）",
                autostartTitle = "自启动与后台行为（ColorOS）",
                autostartCaption = "允许自启动 + 允许完全后台行为，并在多任务卡片加锁",
                detailedSteps = listOf(
                    "应用详情 → 耗电管理 → 开启「允许完全后台行为」与「允许应用自启动」",
                    "多任务界面点右上角 ⋮ → 锁定天上飞",
                ),
                autostartIntents = listOf(
                    VendorComponent("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                    VendorComponent("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
                ),
            )
            "vivo" in m || "iqoo" in m -> Guide(
                brandKey = "vivo",
                brandLabel = "vivo / iQOO (OriginOS)",
                batteryTitle = "后台高耗电（OriginOS 必配）",
                autostartTitle = "自启动与关联启动（OriginOS）",
                autostartCaption = "允许后台高耗电 + 开启自启动，并在多任务卡片下拉加锁",
                detailedSteps = listOf(
                    "应用详情 → 耗电 → 开启「允许后台高耗电」",
                    "i管家 → 权限管理 → 自启动 → 允许天上飞",
                    "多任务界面下滑卡片锁定",
                ),
                autostartIntents = listOf(
                    VendorComponent("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
                    VendorComponent("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                ),
            )
            "huawei" in m || "honor" in m -> Guide(
                brandKey = "huawei",
                brandLabel = "华为 / 荣耀",
                batteryTitle = "应用启动管理（华为/荣耀必配）",
                autostartTitle = "手动管理自启动与后台活动",
                autostartCaption = "关闭自动管理，改为手动并全部开启「自启动 / 关联启动 / 后台活动」",
                detailedSteps = listOf(
                    "设置 → 应用 → 应用启动管理 → 找到天上飞关闭「自动管理」",
                    "手动勾选「允许自启动」「允许关联启动」「允许后台活动」",
                    "电池优化中设为「不允许」优化",
                ),
                autostartIntents = listOf(
                    VendorComponent("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                    VendorComponent("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                ),
            )
            "samsung" in m -> Guide(
                brandKey = "samsung",
                brandLabel = "三星 (OneUI)",
                batteryTitle = "电池设为不受限制（OneUI）",
                autostartTitle = "后台使用限制与永不休眠",
                autostartCaption = "电池选「不受限制」，并将天上飞加入「永不休眠应用」列表",
                detailedSteps = listOf(
                    "应用信息 → 电池 → 选择「不受限制」",
                    "设备维护 → 电池 → 后台使用限制 → 永不休眠的应用 → 添加天上飞",
                ),
                autostartIntents = emptyList(),
            )
            else -> Guide(
                brandKey = "generic",
                brandLabel = "Android 通用保活",
                batteryTitle = "电池优化设为不受限制",
                autostartTitle = "应用详情与后台权限",
                autostartCaption = "在系统应用详情中设为「不受限制」并允许后台运行",
                detailedSteps = listOf(
                    "电池设置 → 将天上飞设为「不受限制 / 不优化」",
                    "允许天上飞发送通知以维持前台保活服务",
                ),
                autostartIntents = emptyList(),
            )
        }
    }
}
