# 已探索 App 手册

这些经验来自 2026-08-28 在小米设备上的真实操作，只用于减少重复探路。App 升级、登录状态或页面改版后，以新快照为准；不要保存或复用旧坐标、旧 `snapshotId`、价格和库存。

## 通用提速策略

- 已知设备和包名时，`status` 一次后直接 `launch`；健康会话中不重复 `list/apps/status`。
- 首次进入页面用 `observe --no-screenshot --compact` 建立页面指纹；后续用 `--match` 只取当前目标字段和验证信号。
- 优先复用 `viewId`、文字和 `contentDescription`。坐标只取自当前快照的 `bounds` 中心。
- 普通导航可在一次 shell 调用中顺序执行“动作 && observe”，减少 Agent 工具往返；不得在一个调用里串联多个会改变页面的动作。
- 同一页面最多允许两次无实质变化的观察。之后必须采取有依据的动作，或说明缺少什么并请求接管。
- 对查询矩阵维护即时台账：每次记录已确认的条件、结果签名和采集时间；返回条件页后只改一个维度。结果签名可用“日期/城市/门店 + 列表数量 + 首尾项目”。
- 用户说已经手动选好或打开页面时，先观察并读取当前值，不要重新 launch、返回或重设条件。

## 去哪儿旅行 `com.Qunar`

### 已验证入口

- 首页机票：`atom_alexhome_youth_mod_flight`
- 首页火车票：`atom_alexhome_youth_mod_train`
- 火车出发/到达：`atom_train_tv_dep_city`、`atom_train_tv_arr_city`
- 火车日期：`atom_train_ll_choose_date_s2s`、`atom_train_tv_date_s2s`
- 火车搜索：`atom_train_fl_search_s2s`
- 机票出发/到达：`atom_flight_tv_dep_city`、`atom_flight_tv_arr_city`
- 机票日期：`atom_flight_tv_dep_date`
- 机票搜索：`atom_flight_tv_search_text`

日期页的 `contentDescription` 可直接包含 `#YYYY-MM-DD`，优先匹配完整日期再取当次 `bounds`，不需要按日历几何估算。

### 已知坑和止损

- `app.launch` 会恢复已有任务栈，可能落在促销 WebView 或升级弹窗，而不是首页。连续一次返回仍退出 App 时，不要反复 launch/back；让用户手动停在首页后继续。
- MIUI 可能弹出“Nami Mobile Use 想要打开某 App”。按用户授权选择“本次允许”或交给用户，不擅自扩大为永久权限。
- 乘机人页可能把姓名等个人信息暴露在无障碍树中。不要完整打印页面；只用 `--match` 获取城市、日期、搜索等任务字段。
- 远期火车票可能显示“可预约”而非正式余票。记录页面原始口径，不把预约信息当作实时可售。

### 批量查询

先把出发地、到达地和日期确认完整，再点击一次搜索。结果页逐屏读取并按航班号/车次去重；回到条件页后只改日期或方向中的一个字段。票价、时间和库存属于实时数据，不写回本手册。

## 神州租车 `com.szzc`

### 首页和条件页

- 取车城市/门店：`take_car_city_value`、`take_car_address_value`
- 还车城市/门店：`return_car_city_value`、`return_car_address_value`
- 取还日期：`take_month_day`、`return_month_day`
- 取还时间：`take_week_hour_minute`、`return_week_hour_minute`
- 异地还车：`different_store_switch`、`different_store_title`
- 城市搜索：`edit_search_city`；必须先点击聚焦，重新观察确认输入框仍在，再执行 `input`
- 提交选车：`submit_tv`

城市搜索已验证能返回“榆林市、榆林站”等结果。进入结果前，从首页节点重新读出城市、门店、日期和总天数，作为该批价格的权威条件。

### 日期日历

日历主体 `dpv_calendar` 是自绘控件，日期格通常没有语义节点。处理顺序：

1. 尝试一次无截图观察，确认是否只有月份标题而没有日期节点。
2. 必要时只尝试一次截图。
3. 截图失败，或目标月份卡片部分被裁切时，立即请用户手动选择；不要根据不可见月份或旧坐标连续试点。
4. 用户选好后只读 `take_month_day`、`return_month_day`、时间和 `total_day` 验证，不重开日历。

连续窗口对比时，优先让用户依次选好窗口，Agent只负责读取车单。真实任务中盲点日期曾误落到 10 月 22 日；部分可见月份不能用于推算网格。

### 车单与费用

- 车型：`model_name`
- 车型描述/能源：`model_desc`
- 日均价：`average_day_normal_tv`
- 价格字段：`rmb_price_normal_tv`、`original_price_normal_tv`
- 门店：`dept_name_tv`、`tvDeptRecommend`、`tv_address`
- 筛选：`car_model_price_filter_tv`、`car_model_brand_filter_tv`、`car_model_more_filter_tv`
- 费用明细/提交页：`fee_tv`、`fee_details_title`、`submit_tv`

车型列表是长列表。每屏提取“车型 + 能源描述 + 日均价”，滑动后用车型名去重，直到连续一屏没有新车型或到达列表末尾。不要为了拿总价点击最终下单；只有用户明确要求查看费用明细且不会提交时，才进入预订单页读取租车费、保障费、异地费、优惠和预付合计，然后返回。

批量价格矩阵要逐窗即时落表。神州价格和库存会变化，本手册只保存字段映射与操作路径，不保存历史价格作为未来答案。

## 高德地图 `com.autonavi.minimap`

- 首页搜索入口：`maphome_searchbar_bg`
- 路线起终点：`route_edit_start`、`route_edit_end`，文本节点常见 `route_edit_start_text`、`route_edit_end_text`
- 路线输入：`route_page_input_edit_view`
- 路线页返回：`route_edit_back`

起点和终点均可编辑。先聚焦一个字段、观察确认焦点、输入并选择候选，再处理另一个字段。结果页记录距离、预计时间、高速费和路线名称；未来拥堵只能标为估算。多个路线只改起点或终点之一，并用“起点—终点”作为去重键。

## 小红书 `com.xingin.xhs`

该版本大量节点使用混淆 `viewId`（如 `0_resource_name_obfuscated`），不要依赖 ID；以可见文字、`contentDescription`、可编辑状态和页面层级判断。

搜索流程：从已登录首页进入搜索，点击输入框后重新观察，再输入关键词并触发搜索。搜索结果先读取标题/摘要；打开笔记后只提取与问题相关的路线、时间、避坑和作者/标题作为证据。返回结果页继续下一篇，避免每篇都重新发起搜索。

站内 AI 汇总只能当线索，不直接作为结论。至少用两篇实际笔记交叉验证关键路线；涉及营业时间、开放状态、票价或安全限制时再查官方来源。只浏览时不要触发点赞、收藏、关注或评论。

## 铁路 12306 `com.MobileTicket`

App 会恢复上次子页；若进入酒店等页面，先返回一层，不要重复 launch。车票首页已验证有稳定的出发站、到达站、日期和查询按钮节点。远期日期显示“暂未开售”时只能记录预售状态，不能声称无票。

## 微信 `com.tencent.mm`

该设备可能被 MIUI 应用锁拦截并要求指纹。遇到指纹、密码或扫码页立即交给用户；不尝试绕过。若独立 App 已能完成任务，不要为了交叉验证强行进入小程序。

聊天输入框可能不暴露可编辑节点，`ui.input` 会明确失败。此时按 SKILL.md 的剪贴板流程：点击激活输入位、写入临时剪贴板、基于新快照长按、观察“粘贴”、点击、观察核对完整中文和标点、清理剪贴板。粘贴与发送严格分离；测试只留草稿，不点发送。
