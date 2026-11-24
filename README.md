# nami-mobile-use

独立 Android Mobile Computer Use 最小闭环。让 Agent 像人一样观察并操作手机上的普通 App,与 namiwork 三仓、nami-agent、ClawSocial 现网完全解耦。

```text
Agent(本地 Claude Code)
  ↓ 通用 Python CLI
Relay Server(FastAPI,内存中转)
  ↓ WSS,手机主动连接
Android Executor APK(AccessibilityService + API30 截图 + 手势，可选 ADB shell 虚拟屏)
  ↓
任意前台 App / Android 14+ 独立后台虚拟屏 App
```

## 三产物

| 产物 | 位置 | 说明 |
|---|---|---|
| Relay 中转站 | `server/` | 独立 FastAPI 服务,复用 ClawSocial remote-command 内存 relay 语义、负载换成动作协议,剥离社交与 DB |
| Android 执行器 | `android/` | 无障碍 + 应用枚举/启动 + API30 内存截图 + 手势 + 系统导航 + 主动连 Relay |
| 操作者 CLI/Skill | `cli/` | Python CLI + SKILL.md,下发 apps/launch/observe/tap/swipe/input/back/home 等单步动作 |

## 通用动作协议(`protocol/`)

动作集合:`device.status`、`device.apps`、`app.launch`、`ui.observe`、`ui.tap`、`ui.swipe`、`ui.input`、`ui.back`、`ui.home`、`ui.recents`、`ui.notifications`、`ui.quick_settings`。每个动作携带 `actionId`/`sessionId`/`timeout`;依赖当前页面的动作还携带 `snapshotId`。

## 安全门

- **App 范围**:空 allowlist 表示允许所有 App;配置后则只允许精确匹配的 package。
- **脱敏**:`isPassword`/`password` 节点与命中密码/验证码/OTP 关键词的节点,序列化前 text/contentDescription/hint 及其子树强制 `[REDACTED]`;保留 bounds/viewId 供定位。
- **输入不入日志**:`ui.input` 明文本不进 Android 日志、Relay 日志、响应或持久缓存。
- **幂等**:`actionId` 在设备端与 Relay 端双层有界 LRU,重复 actionId 不重放、断线不盲目重放。
- **FLAG_SECURE**:安全窗口/锁屏/无障碍不可见时截图明确失败,不伪报成功。
- **stale_ref**:动作绑定的 `snapshotId` 必须等于最近一次 `ui.observe`,节点过期强制重新观察。

## 快速开始

App 内置自托管 OTA:从 Relay 获取 `updates/latest.json`,下载 APK 后校验 SHA-256、包名与签名证书,最后调起 Android 系统安装器覆盖升级。无 Root 模式下仍需用户点击确认安装。

v0.4.0 起首页提供「连接 Relay / 断开 Relay」按钮。用户手动断开后会持久保持关闭且不再自动重连；再次连接后恢复原有断线自动重连。

v0.5.1 起首页以两步向导完成必要授权并显示可复制的设备码；权限说明和维护设置默认收起，需要时可展开并跳转到对应系统页面。

v0.5.3 起，未开启无障碍时点击「开启」会先进入本 App 的系统详情页；用户解除侧载应用的受限设置并返回后，App 自动继续进入无障碍设置。

v0.5.4 将授权入口收敛为一个「开始授权」按钮：进入每个系统页面前先说明要点击的位置，从应用信息返回后再进入本 App 的无障碍详情。版本号和「检查更新」常驻首页底部，不再藏在更多设置中。

v0.5.5 根据小米/HyperOS 真机页面修正受限设置路径：进入「应用信息」后先点「权限管理」，再在下一页右上角菜单选择「允许应用获取权限」。

v0.5.6 撤销不适用于当前 HyperOS 的菜单路径，授权入口直接打开 Nami Mobile Use 的无障碍开关；分发包改为非 debuggable 的 Release 构建，同时沿用原签名以支持覆盖升级。

v0.5.7 增加临时剪贴板写入/清理和带快照校验的长按动作，作为微信无障碍文本输入失败时的手动粘贴兜底；粘贴后必须另行观察验证，不会自动发送。无需安装或切换输入法。

v0.5.8 修正 Android 限制后台服务读取剪贴板描述时，临时剪贴板清理错误返回 `changed=false` 的问题；清理命令在已执行本次写入且描述不可读时会直接清空主剪贴板。

### 1. Relay

```bash
cd server && pip install -r requirements.txt
uvicorn server.main:app --host 0.0.0.0 --port 8788
# 需要鉴权时:NAMI_MOBILE_OPERATOR_TOKEN=<token> uvicorn ...
```

### 2. Android APK

```bash
cd android && ./build-apk.sh
# 产出 app/build/outputs/apk/debug/app-debug.apk,侧载到 Android 11+ 手机
```

### 3. CLI

```bash
python cli/mobile_operator.py --base-url http://<relay-host>:8788 list
python cli/mobile_operator.py status <device_id>
python cli/mobile_operator.py apps <device_id>
python cli/mobile_operator.py launch <device_id> com.tencent.mm
python cli/mobile_operator.py observe <device_id>
python cli/mobile_operator.py observe <device_id> --no-screenshot
python cli/mobile_operator.py tap <device_id> <x> <y> --snapshot-id <snap>
python cli/mobile_operator.py back <device_id> --snapshot-id <snap>
python cli/mobile_operator.py home <device_id>
```

真机安装、无障碍授权、allowlist 配置、Relay 连接见 `docs/INSTALL.md`。

## 目录

```text
protocol/   动作协议 + 错误模型(Python 真源)+ 单测
server/     FastAPI Relay(内存中转)+ pytest
android/    APK(AccessibilityService + 截图 + 手势 + WSS 客户端)+ JVM 单测
cli/        Python 操作者 CLI + SKILL.md
docs/       安装/授权/连接/调试文档
```

## 测试

```bash
# 协议 + Relay + CLI + 端到端(server↔mock 设备↔CLI)
PYTHONPATH=. .venv/bin/pytest protocol server cli -q

# Android JVM 单测(安全门)
cd android && ./build-apk.sh
```


## 0.8.0 手机内无线调试与可选后台虚拟屏

Android 14+ 支持小型 shell helper 创建带独立焦点且禁止抢主屏焦点标志的可信虚拟屏。0.8.0 起可在手机「无线调试设置 / 连接」中完成本机配对、自动连接和 helper 独立运行，**正常流程不需要电脑、电脑 ADB 进程或保持终端**。用户仍须手动开启开发者选项、USB 调试开关和无线调试；开启 USB 调试不表示必须插线。

1. 开启无障碍、连接 Relay，并在首页显式允许后台虚拟屏。
2. 进入「无线调试设置 / 连接」，允许通知后点「开始配对」，再回到系统无线调试的「使用配对码配对」窗口。
3. 在天上飞通知的 RemoteInput 中填写六位配对码；也可分屏手填**配对端口**和码。配对端口与后续**连接端口**不同。
4. 配对后自动发现 `_adb-tls-connect._tcp` 并启动 helper；发现失败时可手填无线调试首页的连接端口。退出设置页不会停止 helper。

配对码不持久化、不写日志；NSD 只接受本机网卡地址，实际 socket 固定连接 `127.0.0.1`。RSA 身份由 Android Keystore AES 包裹后存入 `noBackupFilesDir`，损坏时要求重新配对，不会在连接失败时静默换钥匙。helper 通过 `setsid` 脱离 ADB 会话，nonce 只走 stdin，Provider/Binder 继续校验 UID、APK、签名和一次性 nonce。

手机重启或手动关闭无线调试后，需要用户重新开启无线调试，App 才会自动连接；本版不自动修改系统开关、不承诺无条件永久恢复。暂停 Relay、停用后台或解除配对会取消重试、撤销待交接 nonce 并关闭 helper。关闭自动连接会撤销待启动交接，但默认保留已运行 helper。原 `cli/start_background_helper.py` 仅保留为电脑 ADB 诊断兜底，该兜底仍需保持终端。

```bash
python3 cli/mobile_operator.py device-status <device_id>
python3 cli/mobile_operator.py launch <device_id> <package_name> --background
python3 cli/mobile_operator.py observe <device_id> --background --no-screenshot --compact
python3 cli/mobile_operator.py tap <device_id> <x> <y> --snapshot-id <snap> --background
```

后台快照与主屏隔离，后台失败不会回退主屏。后台暂不支持剪贴板、HOME、最近任务、通知栏和快捷设置。主屏同包 App 可见、锁屏、helper 失联或落屏无法核实时停止。红米/HyperOS 配对和独立存活仍须真机验收，不能由 JVM 测试推断已通过。详见 [docs/BACKGROUND.md](docs/BACKGROUND.md)。

## 0.6.0 全局短信测试版

新增独立、默认关闭的全局短信通道：用户开启并授予 RECEIVE_SMS 后，将新 SMS 通过 HTTPS 同步到现有 Relay。支持本地加密短期重试、服务端去重和长轮询，CLI 新增 `sms-status`、`sms-list`、`sms-wait`。真实 Redmi 权限与验证码投递需升级后验收；本版不更换默认短信应用。使用方式、数据生命周期和限制见 [SMS.md](docs/SMS.md)。
