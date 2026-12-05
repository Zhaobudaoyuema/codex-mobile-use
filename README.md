# nami-mobile-use（天上飞 v0.9.0）

独立 Android Mobile Computer Use 后台虚拟屏执行器。让 Agent 在**独立后台虚拟屏**上观察并操作普通 App，**不抢占用户主屏、不依赖无障碍服务、不含短信读取权限**。

```text
Agent (本地 Codex / Claude Code)
  ↓ 通用 Python CLI（默认 background 虚拟屏）
Relay Server (FastAPI, 纯内存中转)
  ↓ WSS, 手机主动长连
Android 执行器 APK「天上飞 v0.9.0」(ForegroundService + 悬浮预览 + 本机无线 ADB uid 2000 助手)
  ↓
Android 14+ 独立可信虚拟屏（按需建屏 · 自动静音 · 独立横竖屏 · 空闲自动毁屏）
```

## v0.9.0 核心升级（防抢屏 · 零无障碍 · 零短信 · 三层保活）

- **彻底移除 `AccessibilityService` 与 `RECEIVE_SMS`**：不再声明无障碍服务（`canTakeScreenshot` / `canPerformGestures`）和读短信权限，显著减少红米/HyperOS 安装与授权拦截以及支付宝/银行对常驻抓屏无障碍的风控。
- **纯 `uid 2000` 后台虚拟屏执行**：经手机内无线调试拉起 `setsid app_process` 助手，按需连接非压制 `UiAutomation`（`FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES`）读控件树与输入、按 `displayId` 注入点击/滑动/长按/返回、`ImageReader` 内存截帧。
- **真正不打扰主屏**：
  - 建屏强制全屏窗口模式 + 本地 IME + 独立横竖屏同步；
  - 后台 App 自动静音 + 账本持久化自动还原（任务结束、移回主屏或用户在主屏打开同包即还原声音）；
  - **空闲 3 分钟自动销毁虚拟屏**，通知栏与首页提供**一键「暂停让开 / 恢复」**（用支付宝/银行前点一下彻底隐身，保留配对钥匙）；
  - 新增 `take-from-main` / `handoff-to-main` / `release-display`，支持主屏 ↔ 虚拟屏无缝交接。
- **悬浮预览小窗**：可选开启，仅后台虚拟屏活跃时出现（`FLAG_NOT_FOCUSABLE` 不抢焦点），支持拖拽贴边、收成圆球（收起停抽帧省电）、一键主屏接管和一键停止。
- **三层后台保活**：独立 `START_STICKY` 前台服务 + `uid 2000` 非主动关闭误划自动拉起 + 15 分钟周期兜底（用户主动「暂停让开」时彻底退出绝不自启）。

详见 [docs/BACKGROUND.md](docs/BACKGROUND.md)。

## 快速开始

### 1. Relay

```bash
cd server && pip install -r requirements.txt
uvicorn server.main:app --host 0.0.0.0 --port 8788
# 需要鉴权时：NAMI_MOBILE_OPERATOR_TOKEN=<token> uvicorn ...
```

### 2. Android APK

```bash
cd android && ./build-apk.sh
# 产出 app/build/outputs/apk/debug/app-debug.apk，侧载到 Android 14+ 手机
```

### 3. CLI（默认走后台虚拟屏）

```bash
python3 cli/mobile_operator.py list
python3 cli/mobile_operator.py device-status <device_id>
python3 cli/mobile_operator.py apps <device_id>
python3 cli/mobile_operator.py launch <device_id> com.tencent.mm
python3 cli/mobile_operator.py take-from-main <device_id>
python3 cli/mobile_operator.py observe <device_id> --no-screenshot --compact
python3 cli/mobile_operator.py tap <device_id> <x> <y> --snapshot-id <snap>
python3 cli/mobile_operator.py input <device_id> "文本" --snapshot-id <snap>
python3 cli/mobile_operator.py back <device_id> --snapshot-id <snap>
python3 cli/mobile_operator.py handoff-to-main <device_id>
python3 cli/mobile_operator.py release-display <device_id>
```

## 测试

```bash
# 协议 + Relay + CLI + 端到端
PYTHONPATH=. pytest protocol server cli -q

# Android JVM 单测 + Debug APK
cd android && ./build-apk.sh
```
