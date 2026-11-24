# 已发现应用包名

以下清单来自设备 `24117RK2CC` 在 2026-08-28 的一次 `device.apps` 实时探测。安装和卸载会使清单变化；需要权威现状时重新运行 `apps <device_id> --timeout 30`。

## 可直接启动的用户应用

| 应用 | package |
|---|---|
| Authenticator | `com.azure.authenticator` |
| BOSS直聘 | `com.hpbr.bosszhipin` |
| ChatGPT | `com.openai.chatgpt` |
| Chrome | `com.android.chrome` |
| Kimi | `com.moonshot.kimichat` |
| Nami Mobile Use | `com.nami.mobileuse` |
| NekoBox | `moe.nb4a` |
| QQ | `com.tencent.mobileqq` |
| QQ邮箱 | `com.tencent.androidqqmail` |
| QQ音乐 | `com.tencent.qqmusic` |
| X | `com.twitter.android` |
| 万能遥控 | `com.duokan.phone.remotecontroller` |
| 下厨房 | `com.xiachufang` |
| 下载管理 | `com.android.providers.downloads.ui` |
| 个人所得税 | `cn.gov.tax.its` |
| 中国移动 | `com.greenpoint.android.mc10086.activity` |
| 主题商店 | `com.miui.themestore` |
| 云闪付 | `com.unionpay` |
| 交管12123 | `com.tmri.app.main` |
| 京东 | `com.jingdong.app.mall` |
| 公安一网通办 | `cn.sinobest.zf` |
| 力扣 LeetCode | `com.lingkou.leetcode` |
| 去哪儿旅行 | `com.Qunar` |
| 叮咚买菜 | `com.yaya.zone` |
| 同花顺 | `com.hexin.plat.android` |
| 哔哩哔哩 | `tv.danmaku.bili` |
| 国家医保服务平台 | `cn.hsa.app` |
| 国家网络身份认证 | `cn.cyberIdentity.certification` |
| 大众点评 | `com.dianping.v1` |
| 天气 | `com.miui.weather2` |
| 夸克 | `com.quark.browser` |
| 密码 | `com.miui.password` |
| 小米换机 | `com.miui.huanji` |
| 小米画报 | `com.mfashiongallery.emag` |
| 小米运动健康 | `com.mi.health` |
| 小红书 | `com.xingin.xhs` |
| 录音机 | `com.android.soundrecorder` |
| 微信 | `com.tencent.mm` |
| 微信读书 | `com.tencent.weread` |
| 手机管家 | `com.miui.securitymanager` |
| 抖音 | `com.ss.android.ugc.aweme` |
| 招商银行 | `cmb.pb` |
| 拼多多 | `com.xunmeng.pinduoduo` |
| 指南针 | `com.miui.compass` |
| 掌上生活 | `com.cmbchina.ccd.pluto.cmbActivity` |
| 推推 | `net.qihoo.corp.app.iqha` |
| 支付宝 | `com.eg.android.AlipayGphone` |
| 日历 | `com.android.calendar` |
| 神州租车 | `com.szzc` |
| 时钟 | `com.android.deskclock` |
| 查找设备 | `com.miui.findmy` |
| 淘宝 | `com.taobao.taobao` |
| 滴滴出行 | `com.sdu.didi.psnger` |
| 爱奇艺 | `com.qiyi.video` |
| 电子邮件 | `com.android.email` |
| 番茄免费小说 | `com.dragon.read` |
| 相册 | `com.miui.gallery` |
| 笔记 | `com.miui.notes` |
| 米家 | `com.xiaomi.smarthome` |
| 美团 | `com.sankuai.meituan` |
| 脉脉 | `com.taou.maimai` |
| 菜鸟 | `com.cainiao.wireless` |
| 计算器 | `com.miui.calculator` |
| 豆包 | `com.larus.nova` |
| 超级小爱 | `com.miui.voiceassistProxy` |
| 钱包 | `com.mipay.wallet` |
| 铁路12306 | `com.MobileTicket` |
| 闲鱼 | `com.taobao.idlefish` |
| 飞书 | `com.ss.android.lark` |
| 高德地图 | `com.autonavi.minimap` |

## 用户应用但不可直接启动

这些包可能是组件、输入法、编辑器或需要由其他页面唤起，不能直接用 `app.launch`：

| 应用 | package |
|---|---|
| 内容中心 | `com.miui.newhome` |
| 垃圾清理 | `com.miui.cleanmaster` |
| 小米云盘 | `com.miui.newmidrive` |
| 小米文档查看器（WPS定制） | `cn.wps.moffice_eng.xiaomi.lite` |
| 小米相册-编辑 | `com.miui.mediaeditor` |
| 屏幕录制 | `com.miui.screenrecorder` |
| 百度输入法小米版 | `com.baidu.input_mi` |
| 系统语音引擎 | `com.xiaomi.mibrain.speech` |
| 讯飞输入法小米版 | `com.iflytek.inputmethod.miui` |

系统包没有收录在这里。需要设置、相机、短信、文件管理等系统入口时，优先实时运行 `apps` 查询其 `packageName` 和 `launchable`。
