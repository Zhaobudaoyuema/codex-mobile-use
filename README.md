# nami-mobile-use

独立 Android Mobile Computer Use 最小闭环。让 Agent 像人一样观察并操作手机上的普通 App,与 namiwork 三仓、nami-agent、ClawSocial 现网完全解耦。

```text
Agent(本地 Claude Code)
  ↓ 通用 Python CLI
Relay Server(FastAPI,内存中转)
  ↓ WSS,手机主动连接
Android Executor APK(AccessibilityService + API30 截图 + 手势)
  ↓
任意前台 App / 微信 / 微信小程序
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
