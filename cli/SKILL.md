---
name: mobile-use
description: 仅在用户明确要求使用手机或本技能时，通过独立 Relay 与 Android 14+ 纯后台虚拟屏执行器（「天上飞」v0.9.4）在不抢占用户主屏的情况下观察并操作手机 App；不得因网页登录、浏览器失败或其他任务需要而自动调用。
---

# 天上飞（v0.9.4 纯后台虚拟屏）

## 显式调用限制

只有用户在当前任务中明确要求使用手机或本技能时，才可使用本技能。允许自然语言授权，例如“用我的手机操作微信”“帮我在手机上查一下……”，不要求必须输入 `$mobile-use`。

未获上述明确授权时，不执行本目录 CLI 的任何命令，包括设备列表与状态查询；不要因为网页需要登录、浏览器失败或其他任务受阻就自动启用手机。已授权任务范围内的后续步骤无需反复确认。

运行本目录的 `mobile_operator.py`，通过 Relay 向 Android 执行器「天上飞」（包名 `com.tianshangfei.mobileuse`）下发单步动作。不要手写 Relay 请求，也不要把手机端当成任务规划器；计划和执行进度只保留在当前 Agent 会话中。

**v0.9.0+ 架构变更**：已彻底移除无障碍服务（`AccessibilityService`）与短信同步（`RECEIVE_SMS`），不再依赖高危系统权限。**所有 UI 操作默认都在独立后台虚拟屏（uid 2000 shell helper）中执行，不抢占用户主屏**；空闲 3 分钟自动销毁虚拟屏并还原静音。

## 开始前

1. 不知道设备时运行一次 `list`；已知设备先运行一次 `device-status <device_id>`，确认 `connected=true`、`paused=false`、`helperReady=true`。健康操作期间不要重复查状态，仅在连接错误后再查。
2. 若 `paused=true`，提醒用户在手机通知栏或「天上飞」首页点 **「一键恢复后台运行」**。
3. 若 `helperReady=false`，提醒用户在手机「天上飞」的 **「无线调试设置 / 连接」** 中点一键配对/重连（v0.9.2 支持 180 秒持续监听并自动拉起系统无线调试页，通知栏快捷回复支持直接填 `6位配对码` 或 `端口 配对码`，无需切屏）。`cli/start_background_helper.py` 仅作电脑 ADB 诊断兜底。
4. 若用户指定 App，先查 [已发现应用包名](references/known-apps.md)。包表可能过期；包名未知、启动失败或用户要求最新列表时才运行 `apps <device_id>`。
5. 操作去哪儿、神州租车、高德、小红书、12306 或微信前，先读取 [已探索 App 手册](references/app-playbooks.md) 对应小节，复用已验证入口、稳定节点和止损条件。

默认从 `~/.config/mobile-use/operator.env` 读取 `MOBILE_USE_BASE_URL` 和 `MOBILE_USE_OPERATOR_TOKEN`，也可用同名环境变量覆盖。**严禁输出 token**。

### 默认设备

- 优先读取 `~/.config/mobile-use/operator.env` 中的 `MOBILE_USE_DEFAULT_DEVICE_ID`；未配置时先运行 `list` 获取当前在线设备 ID。用户另行指定设备时以本次指定为准。

## 操作循环

对页面相关任务持续使用这一循环：

1. 多 AI 并行时传入 `--slot <name>`（或在 `operator.env` 设置 `MOBILE_USE_SLOT`，最多 3 块并发虚拟屏互不干扰）。
2. 用 `launch <device_id> <package_name>` 或 `open-url <device_id> <url>`（DeepLink 直达）在后台虚拟屏启动目标页；对于固定多步流程优先用 `batch <device_id> --steps '[...]' --compact` 一次下发连续执行，减少往返。
3. `observe <device_id> --no-screenshot --compact` 获取脱敏节点（含 `checked/selected/focused` 控件状态）、`snapshotId` 与结构指纹 `uiHash`；已知目标时加 `--match '<关键词|viewId片段>'`。节点不足或需视觉定位时用 `observe <device_id> --som /tmp/som.jpg` 生成 Set-of-Marks 编号框截图。
4. **状态核验与死循环熔断**：每次 `observe` / `batch` / `shortcut-run` 自动返回 `uiHash`、`screenChanged`、`unchangedStreak`。一旦出现 `stagnantWarning`（同一槽位连续 ≥2 次页面无变化），禁止原样重试，必须切换策略（`back`、改用 `observe --som`、换入口或 `handoff-to-main`）。
5. **Shortcut 宏与 Tips 记忆**：高频固定路径用 `shortcut-save` 沉淀成带 `{{var}}` 占位符的宏，后续用 `shortcut-run` 一键跑完；踩过的 App 坑用 `tip-add <pkg> "<经验>"` 记录，之后操作该 App 时返回结果会自动附带 `appTips`。
6. 优先依据节点的 `text`、`contentDescription`、`viewId`、状态和 `bounds` 定位目标；点击 `bounds` 中心。
7. 只执行一个不可逆动作；普通导航可用 `batch` 合并执行。
8. 遇到登录密码、短信验证码、图形验证、人脸/指纹、扫码或支付时，执行 `handoff-to-main <device_id>` 把 App 移回主屏请用户接管。
9. 任务完成后调用 `release-display <device_id>` 及时销毁当前槽位后台虚拟屏并还原静音（同时重置该槽位的死循环计数；即使未显式调用，空闲 3 分钟也会自动销毁）。

页面变化后不得复用旧坐标或旧 `snapshotId`。收到 `stale_ref` 时重新观察，不要原样重试。同一页面连续两次观察无实质变化时不要空观察，应基于已有依据走下一步，或说明缺失节点请用户接管。默认使用 `--no-screenshot`，仅在节点不足时带截图观察一次。

批量查询时先确认页面状态与字段映射再进入采集循环；每组结果立即记录“查询条件、页面确认值、结果摘要和来源时间”，返回条件页后每次只改一个维度，不要最后凭记忆重建数据。

## 命令

```text
python3 <skill目录>/mobile_operator.py list
python3 <skill目录>/mobile_operator.py status <device_id>
python3 <skill目录>/mobile_operator.py device-status <device_id>
python3 <skill目录>/mobile_operator.py apps <device_id> --timeout 30
python3 <skill目录>/mobile_operator.py launch <device_id> <package_name>
python3 <skill目录>/mobile_operator.py open-url <device_id> "<scheme://...>"
python3 <skill目录>/mobile_operator.py take-from-main <device_id>
python3 <skill目录>/mobile_operator.py observe <device_id> --no-screenshot --compact
python3 <skill目录>/mobile_operator.py observe <device_id> --no-screenshot --match '搜索|日期|city|date'
python3 <skill目录>/mobile_operator.py observe <device_id> --som /tmp/som.jpg
python3 <skill目录>/mobile_operator.py batch <device_id> --steps '[...]' --compact
python3 <skill目录>/mobile_operator.py shortcut-save <name> --steps '[...]' --package-name <pkg> --description "<说明>"
python3 <skill目录>/mobile_operator.py shortcut-run <device_id> <name> --var key=value --compact
python3 <skill目录>/mobile_operator.py shortcut-list [--package-name <pkg>]
python3 <skill目录>/mobile_operator.py tip-add <package_name> "<避坑经验>"
python3 <skill目录>/mobile_operator.py tip-list [package_name]
python3 <skill目录>/mobile_operator.py tap <device_id> <x> <y> --snapshot-id <snap>
python3 <skill目录>/mobile_operator.py swipe <device_id> <sx> <sy> <ex> <ey> --snapshot-id <snap>
python3 <skill目录>/mobile_operator.py long-press <device_id> <x> <y> --duration-ms 800 --snapshot-id <snap>
python3 <skill目录>/mobile_operator.py input <device_id> "文本" --snapshot-id <snap>
python3 <skill目录>/mobile_operator.py back <device_id> --snapshot-id <snap>
python3 <skill目录>/mobile_operator.py handoff-to-main <device_id>
python3 <skill目录>/mobile_operator.py release-display <device_id>
```

完整能力、返回字段与限制见 [能力说明](references/capabilities.md)；后台架构和验收说明见仓库 `docs/BACKGROUND.md`。

## 安全与边界

- **后台模式 fail-closed**：主屏同包可见（`app_in_use_on_main`）、锁屏（`device_locked`）、用户已暂停（`paused`）、helper 失联或虚拟屏不可用时立即停止，绝不切到主屏绕过。
- **不支持的后台操作**：明确不支持 `home` / `recents` / `notifications` / `quick-settings` / `clipboard-set` / `clipboard-clear` 以及短信通道（v0.9.0 已移除）。
- **输入与不可逆动作**：`input` 仅用于已聚焦可编辑节点，先点输入框确认再输入，输入后重新 `observe` 核对。发送消息、发布内容、提交/取消订单、支付、删除、修改账号或权限等外部副作用必须经用户当前明确授权；提交按钮只点一次，结果不明确时先观察页面与业务记录，禁止盲目重试。
- **敏感信息**：密码、验证码、银行卡、身份证等节点在设备端脱敏为 `[REDACTED]`；不将敏感信息写入日志或参数。

## 错误处理

| 错误 | 处理 |
|---|---|
| `stale_ref` / `missing_snapshot` | 重新 `observe`，使用新 `snapshotId` |
| `paused` | 提醒用户在手机通知栏或首页点「一键恢复后台运行」 |
| `helper_unavailable` / `background_unavailable` | 提醒用户在「天上飞 → 无线调试设置 / 连接」重新连接无线调试 |
| `app_in_use_on_main` | 用户正在主屏使用该 App；等待或询问是否用 `take-from-main` 接管 |
| `device_locked` | 停止并请用户解锁手机 |
| `target_offline` | 停止动作，让用户确认「天上飞」后台保活/电量策略（无限制）并恢复连接 |
| `target_expired` | 让用户在 App 内重新授权连接 |
| `not_allowed` | 检查执行器 allowlist；不要假定目标已执行 |
| `flag_secure` | 明确说明安全窗口不支持自动化，必要时 `handoff-to-main` 交由用户处理 |
| `timeout` / `exec_failed` | 先观察实际页面；对不可逆动作禁止直接重试 |

## 完成判定

用新的页面节点或可见业务记录证明任务结果（例如消息已进入聊天记录且输入框清空）。仅收到 HTTP 200、`status=ok` 或 `changed=true` 不足以证明业务动作成功。
