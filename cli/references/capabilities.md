# 执行器能力

## 架构与状态归属

```text
Codex / Agent -> mobile_operator.py -> HTTPS Relay -> WSS -> Android Executor -> AccessibilityService -> 前台 App
```

- Relay 只中转在线状态和单步动作，不负责理解任务。
- Android App 只观察页面和执行动作，不保存任务计划。
- 页面树和截图属于一次 `ui.observe` 的权威快照；页面变化后生成新 `snapshotId`。
- `actionId` 在 Relay 与设备端做有界幂等，断线后不自动重放。

## 当前动作

| CLI | 协议动作 | 能力 |
|---|---|---|
| `list` | Relay HTTP | 列出已注册设备及在线状态 |
| `status` | Relay HTTP | 查询指定设备是否在线、是否过期 |
| `apps` | `device.apps` | 枚举安装包、用户/系统属性、是否可直接启动 |
| `launch` | `app.launch` | 按 package 启动 App |
| `observe` | `ui.observe` | 返回页面尺寸、脱敏节点树、节点数、`snapshotId`，可选截图；CLI 支持 `--compact` / `--match` 压缩输出 |
| `tap` | `ui.tap` | 按屏幕坐标点击 |
| `swipe` | `ui.swipe` | 执行指定起止坐标与时长的滑动 |
| `input` | `ui.input` | 对当前聚焦的可编辑节点设置普通文本 |
| `clipboard-set` / `clipboard-clear` | `ui.clipboard_set` / `ui.clipboard_clear` | 写入临时整段文本；显式清理本次临时剪贴板。Android 不允许后台读取剪贴板描述时，清理可能覆盖用户后来复制的内容，应在粘贴后立即执行并检查 `changed=true` |
| `long-press` | `ui.long_press` | 当前快照坐标长按，等待手势完成回调；须观察菜单确认效果 |
| `back` | `ui.back` | Android 返回 |
| `home` | `ui.home` | 回到桌面 |
| `recents` | `ui.recents` | 打开最近任务 |
| `notifications` | `ui.notifications` | 展开通知栏 |
| `quick-settings` | `ui.quick_settings` | 展开快捷设置 |

`tap`、`swipe`、`long-press`、`input`、`back` 必须携带最近一次观察得到的 `snapshotId`。`clipboard-set`、`clipboard-clear` 不需要快照，但仍受当前前台 App allowlist 限制。`launch` 和系统导航不需要快照，但执行后仍需观察验证。

## 页面节点字段

`ui.observe` 返回的节点包含：

- `text`、`contentDescription`、`hint`
- `className`、`viewId`
- `bounds`：`x1/y1/x2/y2`
- `clickable`、`scrollable`、`editable`、`enabled`
- `isPassword`
- `children`

密码节点以及命中密码、验证码、OTP、身份证、银行卡等关键词的节点和子树，会在设备序列化前替换为 `[REDACTED]`。`ui.input` 的明文不写入 Android/Relay 响应或持久日志；调用方仍不要把密码或验证码作为输入参数。

## 已验证场景（2026-08-28）

设备 `24117RK2CC` / `dev-a5752b7016a34cbb` 上已验证：

- 枚举 445 个安装包、78 个用户应用、81 个可启动项。
- 按包名启动推推 `net.qihoo.corp.app.iqha`。
- 读取推推聊天页原生无障碍节点，包括联系人名、历史消息、输入框和发送按钮。
- 聚焦输入框并输入普通中文文本。
- 点击一次发送按钮，并通过新快照确认消息进入聊天记录、输入框清空。
- 返回、Home、坐标点击及 App 启动动作可用。
- v0.4.0 起，用户可在执行器首页主动断开或连接 Relay；选择会持久化，手动断开后不自动重连。

该验证只证明对应版本与页面当时可用。其他 App、WebView、小程序和自绘页面必须逐页观察验证。

## 当前不具备或未验证

- 没有基于 selector/viewId 的直接点击命令；当前由 Agent 从节点 `bounds` 计算中心坐标。
- 没有独立 OCR/视觉识别服务。截图是视觉兜底输入，但当前小米设备实测可能超时。
- 没有 `wait.for` 页面条件命令；通过重复的短 `observe` 判断页面变化，避免依赖长固定 sleep。
- 没有可靠的 activity 字段；前台 package 在 MIUI 多窗口环境也可能误报桌面。
- 不绕过验证码、风控、安全键盘、指纹、人脸、扫码或 `FLAG_SECURE`。
- 不保证所有 Canvas/WebGL/游戏/银行安全控件均能暴露无障碍节点。
- 无 Root，不能获得系统签名权限，也不能突破 Android 沙箱。

## 后台虚拟屏（0.7.0，待真机验收）

- `launch/observe/tap/swipe/long-press/input/back` 支持显式 `--background`；缺省仍是主屏。后台剪贴板与全局 HOME/最近任务/通知栏/快捷设置明确不支持。
- `device-status <device_id>` 通过 `device.status` 返回 `helperReady`、`backgroundDisplayId`、`background.state/package` 和 `foregroundPackage`；旧 `status` 仍只查询 Relay。
- 需要 Android 14+、无障碍、用户在 App 中显式允许，以及电脑 ADB 启动的 shell helper。首版无手机自配对、自动恢复、锁屏解锁和任意 shell 命令。
- 后台快照绑定 displayId；helper 替换、锁屏、Relay 暂停或后台停用后不能复用。主屏同包可见时拒绝，无法确认主屏状态时也拒绝。
- 启动后复核目标任务落屏不等于跨 App 外部 Intent 的绝对隔离。红米/HyperOS、分屏、跳板 Activity、旋转、音频和长期无抢占必须按 `docs/BACKGROUND.md` 单独验收。

## 输出压缩

普通页面默认使用精简输出：

```bash
python <skill目录>/mobile_operator.py observe <device_id> --no-screenshot --compact
```

已知目标时用正则只保留相关节点：

```bash
python <skill目录>/mobile_operator.py observe <device_id> --no-screenshot \
  --match '搜索|日期|city|date|submit'
```

`--match` 隐含精简模式；匹配范围包括 `text`、`contentDescription`、`hint`、`viewId` 和 `className`。输出仍保留页面元数据与最新 `snapshotId`，但移除截图数据并把命中节点展平。
