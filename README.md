<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/hero-dark.svg">
    <img src="docs/assets/hero-light.svg" alt="天上飞（codex-mobile-use）：纯后台虚拟屏 Android AI 执行器" width="100%">
  </picture>
</p>

<p align="center">
  <b>让 Codex / AI Agent 在独立后台虚拟屏替你操作 Android 手机</b><br>
  你在主屏照常刷视频、回微信，AI 在后台静默帮你查账单、点外卖、比价、改设置——<b>不抢主屏、免 Root、零无障碍权限、端到端零信任签名。</b>
</p>

<p align="center">
  <img alt="Version v0.14.0" src="https://img.shields.io/badge/Version-v0.14.0-E53935?style=flat-square&labelColor=18181B">
  <img alt="Android 14+" src="https://img.shields.io/badge/Android-14%2B-15803D?style=flat-square&logo=android&logoColor=white&labelColor=18181B">
  <img alt="Zero Accessibility" src="https://img.shields.io/badge/Accessibility-Zero-18181B?style=flat-square&labelColor=52524E">
  <img alt="E2E Ed25519" src="https://img.shields.io/badge/Auth-Ed25519%20Zero--Trust-E53935?style=flat-square&labelColor=18181B">
  <img alt="Kotlin & Python" src="https://img.shields.io/badge/Stack-Kotlin%20%2B%20FastAPI%20%2B%20CLI-52524E?style=flat-square&labelColor=18181B">
</p>

---

## 为什么做「天上飞」？

传统的 Android GUI Agent（无障碍模拟点击或电脑插线 ADB）通常有三个痛点：**一干活就抢占主屏没法用手机**、**常驻无障碍/短信权限容易触发金融风控与系统拦截**、**多台电脑/云主机共用一套静态密钥极易泄露失控**。

「天上飞」换了一条更干净、更轻量的工程路线：

| 维度 | 传统无障碍 / 主屏 GUI Agent | 天上飞（`codex-mobile-use`） |
| --- | --- | --- |
| **主屏体验** | 强占主屏，AI 干活时人只能干看着 | **纯后台虚拟屏**（最多 3 块并发），主屏照常刷视频/聊天，后台 App 自动静音 |
| **敏感权限** | 依赖 `AccessibilityService` 甚至读短信 | **彻底零无障碍、零短信、免 Root**，仅在手机本机无线调试 uid 2000 通道运行 |
| **多电脑安全** | 共享同一把静态 Token / 私钥，泄露即失控 | **一机一钥 Ed25519** + 1 小时一次性配对码 + 7 天闲置过期 + 手机一键秒级吊销 |
| **高危防线** | 靠提示词约束，模型被注入即可绕过 | **手机端原生 `SafetyGate`**：19 款金融应用默认「不碰」、支付/下单/卸载原生弹窗确认 |
| **多轮任务** | 每次任务重启 App 回到首页 | **热切复用任务栈**：探索 → 切走 → 回来继续操作，原页面丝毫不丢 |
| **客户端体积** | 内嵌重型运行时，动辄数百 MB | **原生轻量 APK（~680 KB）**，待机 CPU 占用接近 `0.0%` |

---

## 核心特性

### 1. 纯后台多屏并发 & 极致低功耗
- **最多 3 块独立虚拟屏并发**：通过 `--slot <name>` 隔离不同 AI（如本机 Codex、云主机、Muse），各自独立任务栈、独立锁与独立快照，互不打架；同一 App 自动防争抢。
- **不抢主屏 + 自动静音**：建屏强制全屏模式与本地输入法，启动前自动静音并在任务结束或主屏打开同 App 时自动还原。
- **低发热深度优化**：虚拟屏 `0.7x` 等比轻量缩放（保持逻辑 dp 布局不变形，GPU 渲染像素减半）、`ImageReader` 按需零拷贝帧缓存、悬浮画中画分级降频缩图（收起 2 FPS / 展开 ~6.7 FPS，静置 15 秒自动定格 0 刷帧）、WakeLock 60 秒短窗口、空闲 3 分钟自动销毁虚拟屏。
- **多屏画中画切换**：单屏时零文字遮挡；多屏并发时支持角标提示（`1/2`）、一键切屏预览、单屏独立关闭与「切主屏接管」。

### 2. 一机一钥零信任安全体系
- **Skill 零密钥分发**：发给多台电脑/云主机的 Skill 包不含任何私钥与 Token。每台电脑在本地独立生成 Ed25519 密钥对，私钥永不出本机。
- **1 小时一次性配对码 + 手机端审计批准**：手机「已授权电脑」生成 `FLY-XXXX-XXXX`（1 小时有效、用完即废）；新电脑发起接入时自动上报主机名、系统、用户名、来源 IP、机器指纹与公钥指纹，用户在手机核对批准后，公钥写入手机本地真源。
- **自动过期 + 一键吊销**：默认 **7 天闲置自动失效 / 30 天绝对上限**（访问令牌 24 小时由 CLI 凭 Ed25519 签名静默续期；主力 Mac 可设「长期信任」），手机端实时倒计时并可随时秒级吊销单台电脑。

### 3. 手机端原生 `SafetyGate` 与本地操作审计
- **三档应用分级名单**：默认锁死支付宝、云闪付、小米钱包、各大银行、券商等 **19 款金融应用为「不碰」**；支持在手机「安全护栏」页按 App 调整为 `不碰 / 每步确认 / 照常`。
- **硬性保护与三档确认卡**：默认禁止 AI 操作「天上飞」自身与系统设置/权限页/安装器；触发支付、转账、提交订单、注销、卸载等高危操作时，手机端直接弹出原生确认卡（`拒绝 / 本轮允许 / 允许一次`，30 秒未确认自动拒绝）。
- **本机私有操作审计**：所有指令按时间线异步写入手机私有目录 `filesDir/audit/actions.jsonl`（滚动保留近 500 条 / 7 天，绝不上云），首页与每台已授权终端卡片均可直接回溯完整操作明细。

### 4. 为 AI Agent 深度优化的操控闭环
- **单次往返提速**：所有操作均支持 `--observe` 合并「执行 + 等待变化 + 剪枝节点树」；设备端原生支持 `ui.batch`、`wait-for`、`scroll-to`、`tap-id`、`double-tap`、`input --clear --submit` 与中文 App 别名。
- **智能容错与接管**：节点树稀疏页面（小程序/Flutter/自绘页）自动回退截视觉图（`visionFallback`）；`uiHash` 自动检测死循环并发出停顿警告；遇到登录密码/验证码/滑块时通过 `handoff-to-main --wait` 征求同意切主屏（零 `FLAG_SECURE` 黑屏），用户点「✓ 交还 AI」后自动续跑。
- **Shortcut 自动起草 & 3/5 失败熔断**：干净完成 ≥3 步并在 `release-display` 收尾时，CLI 自动将输入参数化为 `{{input_1}}` 并提炼为待确认宏草稿；已启用宏在近 5 次可评价执行中失败 ≥3 次会自动熔断停用，避免旧路径误导 AI。
- **多电脑 Skill 在线热同步**：CLI 自动从云端 Relay 静默检查并热更新 `SKILL.md`、`mobile_operator.py` 与手册（不动本机密钥配置）。

### 5. 自更新、自检与真机热诊断
- **特权静默 OTA 自更新**：校验 SHA-256、包名与签名证书完全一致后，优先经 uid 2000 Helper 静默覆盖安装并自动拉起新版服务（Helper 未就绪时自动回退标准系统安装器）。
- **一键环境自检 & 多品牌保活**：5 项无损实测（Relay 延迟、无线调试 Helper、临时虚拟屏、UI 节点通道、系统权限），自动识别小米/红米、OPPO/一加/真我、vivo/iQOO、华为/荣耀、三星并直达对应保活设置。
- **实时热/CPU 诊断探针（`diag`）**：内存 60 分钟 30 秒级温度/CPU/帧计数时间线 + 按需拉取整机 `top`、线程 CPU 排行与活跃 `WakeLocks`。

---

## 系统架构

```text
┌─────────────────────────────────────────────────────────────────────────┐
│ 多台电脑 / 云主机（Mac · Codex · 云电脑，各自本地独立 Ed25519 私钥）         │
│   cli/mobile_operator.py  ── 自动续期 Token · 端到端 v2 签名 · 自动热更新  │
└──────────────────────────────────┬──────────────────────────────────────┘
                                   │ HTTPS (Bearer mba_... + Ed25519 信封)
┌──────────────────────────────────▼──────────────────────────────────────┐
│ 自托管 Relay（server/ · FastAPI · 纯内存中转 · clients_auth.json 持久化）  │
│   • 只转发密文/签名指令，不存截图与业务数据，无法伪造或注入手机授权公钥     │
└──────────────────────────────────┬──────────────────────────────────────┘
                                   │ WSS（手机主动长连 + 网络切换/心跳自愈）
┌──────────────────────────────────▼──────────────────────────────────────┐
│ Android 执行器「天上飞」（com.tianshangfei.mobileuse · Android 14+）     │
│   ├─ Ed25519 验签（手机本地公钥真源） → SafetyGate 安全护栏 → AuditLog   │
│   ├─ BackgroundDisplayPool（最多 3 块并发虚拟屏 · 0.7x 缩放 · 零拷贝待机）│
│   └─ 本机无线调试 ADB ──▶ uid 2000 FlyShellService（setsid app_process） │
│                             • 可信后台虚拟屏 · 非压制 UiAutomation       │
│                             • 定向触摸/按键注入 · 自动静音 · 特权 OTA     │
└─────────────────────────────────────────────────────────────────────────┘
```

更详细的后台虚拟屏机制与边界说明见 [docs/BACKGROUND.md](docs/BACKGROUND.md)。

---

## 快速开始

### 环境要求
- **手机端**：Android 14（API 34）及以上，开启「开发者选项 → 无线调试」（**不需要 Root，不需要无障碍权限，不需要电脑数据线**）。
- **服务端**：任意可公网或内网访问的 Linux/macOS 主机，Python 3.10+。
- **电脑端（CLI / Skill）**：Python 3.9+，**零第三方 Python 依赖**（纯标准库 + 内置纯 Python RFC 8032 Ed25519 实现）。

### 第一步：启动 Relay 服务

```bash
cd server
pip install -r requirements.txt

# 推荐配置设备接入密钥与授权表持久化路径
export MOBILE_USE_DEVICE_SECRET="<your-device-secret>"
export MOBILE_USE_ALLOWED_TARGET_IDS=""  # 留空允许任意持 DEVICE_SECRET 的手机，或填逗号分隔设备码白名单
export MOBILE_USE_CLIENTS_FILE="/var/lib/mobile-use-relay/clients_auth.json"

uvicorn server.main:app --host 0.0.0.0 --port 8788 --ws-ping-interval 30 --ws-ping-timeout 60
```

> 若使用 systemd 部署并开启了 `ProtectSystem=strict`，请务必配置 `StateDirectory=mobile-use-relay` 并将 `MOBILE_USE_CLIENTS_FILE` 指向 `/var/lib/...`，避免重启丢失已授权令牌表。

### 第二步：编译安装 Android APK 并完成无线调试配对

```bash
# 在 android/local.private.properties 中配置你的 Relay 与 OTA 地址、DEVICE_SECRET
cd android
./gradlew testDebugUnitTest assembleRelease
# 产物：android/app/build/outputs/apk/release/app-release.apk
```

安装 APK 到 Android 14+ 手机后：
1. 打开 **「天上飞」**，点击主按钮进入 **「无线调试配对」**；
2. 点击 **「一键开始配对」**，在系统无线调试页点 **「使用配对码配对」**；
3. 直接下拉通知栏填入 6 位配对码即可自动连接后台虚拟屏（全程无需插线，无需手抄端口）。
4. 建议进入 **「更多设置与保活 → 一键环境自检」** 核对 5 项链路并按当前品牌指引开启后台保活。

### 第三步：电脑端零密钥配对与常用命令

1. 在手机打开 **「天上飞 → 已授权电脑 → 生成 1 小时配对码」**，复制一次性配对码（如 `FLY-8K2M-4P9X`）。
2. 在需要操作手机的电脑 / 云主机执行：

```bash
python3 cli/mobile_operator.py \
  --base-url https://<your-relay-host> \
  --slot default \
  auth-login --code FLY-8K2M-4P9X --name "我的 MacBook"
```

3. 在手机端核对主机名、系统与 IP 后点击 **「批准接入」**（主力本机可选「批准并长期信任」），配对码立即作废，电脑本地自动保存专属 Ed25519 私钥与 Token 到 `~/.config/mobile-use/operator.env`。

#### 常用操作命令

```bash
# 查看在线设备与后台虚拟屏状态
python3 cli/mobile_operator.py list
python3 cli/mobile_operator.py device-status <device_id>

# 启动 App（支持包名或中文别名，且优先热切复用已有页面）并一步带回剪枝节点树
python3 cli/mobile_operator.py launch <device_id> 美团 --observe --compact

# 观察 / 按编号点击 / 清空输入并回车提交 / 滚动查找 / 等待加载
python3 cli/mobile_operator.py observe <device_id> --no-screenshot --compact
python3 cli/mobile_operator.py tap-id <device_id> 12 --observe --compact
python3 cli/mobile_operator.py input <device_id> "拿铁" --clear --submit --observe --snapshot-id <snap>
python3 cli/mobile_operator.py scroll-to <device_id> --match-text "立即结算" --compact
python3 cli/mobile_operator.py wait-for <device_id> --match-text "订单详情" --wait-ms 6000 --compact

# 多 AI 并行隔离虚拟屏（例如第二台电脑用 --slot cloud）
python3 cli/mobile_operator.py --slot cloud launch <device_id> 微信 --observe --compact

# 遇登录/验证码/支付：征求同意切主屏，等用户点「交还 AI」后自动续跑
python3 cli/mobile_operator.py handoff-to-main <device_id> --wait --reason "请完成滑块验证" --compact

# 任务结束后立即释放虚拟屏（若 >=3 步干净完成，会自动沉淀 Shortcut 草稿）
python3 cli/mobile_operator.py release-display <device_id>

# Shortcut 宏管理 / 草稿审批 / 熔断恢复 / 经验记录
python3 cli/mobile_operator.py shortcut-drafts
python3 cli/mobile_operator.py shortcut-accept <draft_id> --name order-coffee
python3 cli/mobile_operator.py shortcut-list
python3 cli/mobile_operator.py shortcut-reset <name>
python3 cli/mobile_operator.py tip-add com.sankuai.meituan "先关首页弹窗再点搜索"

# 实时热/CPU/WakeLock 诊断与 Skill 在线同步
python3 cli/mobile_operator.py diag <device_id>
python3 cli/mobile_operator.py self-update
```

将 `cli/` 目录挂载为 Codex / AI Agent 的 Skill（见 [cli/SKILL.md](cli/SKILL.md)），即可用自然语言直接指挥 AI 操控手机。

---

## 常见问题

<details>
<summary><b>为什么不需要无障碍服务（AccessibilityService）和 Root？</b></summary>
<br>

Android 14+ 原生支持由 `uid 2000`（ADB Shell 权限）创建可信后台虚拟屏并按 `displayId` 注入输入，以及通过非压制 `UiAutomation`（`FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES`）按需读取虚拟屏节点树。「天上飞」利用手机内置无线调试一次性配对自连本机，完全不需要电脑插线、不需要 Root，也避免了常驻无障碍服务带来的系统拦截与金融风控。

</details>

<details>
<summary><b>为什么要求 Android 14 及以上？</b></summary>
<br>

跨虚拟屏独立输入注入、可信虚拟屏标志以及隔离式后台多任务能力在 Android 14（API 34）才完整就绪。低于 Android 14 的系统无法稳定实现「不抢主屏」的纯后台虚拟屏执行。

</details>

<details>
<summary><b>我有多台电脑和云主机，发出去的 Skill 泄露了怎么办？</b></summary>
<br>

发出去的 Skill 包不含任何密钥。每台机器在本地独立生成 Ed25519 私钥，必须凭手机生成的 1 小时一次性配对码并在手机端核对设备信息后才会放行；即使某台云主机被回收或泄露，你在手机「已授权电脑」点一下 **「吊销授权」**，该机器所有令牌与公钥会瞬间作废，其余电脑不受影响。未设为长期信任的机器闲置 7 天也会自动失效。

</details>

<details>
<summary><b>切到后台会不会被国产 ROM 杀掉或断连？</b></summary>
<br>

「天上飞」内置前台服务保活、网络切换自动重连与 uid 2000 误划自动拉起机制（用户主动点「暂停让开」时则彻底退出绝不自启）。在小米/红米、OPPO、vivo、华为/荣耀机型上，请打开 App 内 **「更多设置与保活 → 一键环境自检」**，按当前机型的专属指引开启「省电无限制 + 自启动 + 多任务加锁」。

</details>

<details>
<summary><b>长时间挂着会不会导致手机发烫或费电？</b></summary>
<br>

不会。无活跃任务时，App 进程待机 CPU 占比接近 `0.0%`、零虚拟屏、零 WakeLock；运行任务时虚拟屏自动采用 `0.7x` 等比缩放与按需零拷贝帧缓存，预览小窗静置 15 秒自动定格 0 刷帧，WakeLock 仅在动作后短持有 60 秒，空闲 3 分钟自动销毁虚拟屏。随时可通过 `diag` 命令拉取真实温度、CPU 与 WakeLock 数据核查。

</details>

<details>
<summary><b>和 DSH Go 等「手机本机跑引擎」项目有什么区别？</b></summary>
<br>

定位互补：`dsh-go` 等项目侧重在手机本地打包运行完整 Agent 引擎与聊天界面；「天上飞」专注做**极致轻量、零侵入、安全隔离的后台执行底座**，让你电脑或云端更强的 Codex / AI Agent 通过统一 CLI 无缝操控手机，并保持 APK 极简（~680 KB）与极低待机功耗。

</details>

---

## 仓库目录

| 路径 | 说明 |
| --- | --- |
| `android/` | Android Kotlin 原生执行器「天上飞」（虚拟屏池、无线 ADB、SafetyGate、AuditLog、自检、特权 OTA、热诊断） |
| `cli/` | 零依赖 Python CLI（`mobile_operator.py`）、Ed25519 端到端签名（`e2e_signer.py`）与 Agent Skill（`SKILL.md`） |
| `server/` | 自托管 FastAPI Relay（WebSocket 中转、一机一钥令牌签发与续期、Skill 在线分发） |
| `protocol/` | 三端共享动作协议、错误码与校验规则真源 |
| `deploy/` | OTA 接收与部署脚本 |
| `docs/` | 后台架构设计（[BACKGROUND.md](docs/BACKGROUND.md)）、安装指引（[INSTALL.md](docs/INSTALL.md)）、验证清单与视觉资源 |

---

## 开发与测试

```bash
# 1. Python 协议 + Relay + 一机一钥授权 + CLI 全量单测
MOBILE_USE_ALLOW_INSECURE_DEV=1 PYTHONPATH=. pytest protocol server cli -q

# 2. Android JVM 单元测试 + Release 混淆构建
cd android && ./gradlew testDebugUnitTest assembleRelease
```

---

## 风险提示

- **AI 操作会产生真实副作用**：虽然「天上飞」在手机本地内置了 `SafetyGate`（默认锁死金融类 App、系统设置与高危支付确认）与完整操作审计，但任何自动化护栏都无法保证 100% 零风险。请勿在放宽核心限制的情况下无人值守执行资金、转账、删除账号等不可逆操作。
- **仅连接自己信任的 Relay 与电脑**：建议自行部署 Relay 并启用 `MOBILE_USE_DEVICE_SECRET`，定期在手机「已授权电脑」与「操作记录」核查授权终端与调用历史。

## 致谢

- 后台可信虚拟屏路由与极简悬浮画中画（PiP）交互思路参考改编自开源项目 [Mika](https://github.com/wangzan101/Mika)（Apache License 2.0）。
- 安全护栏分级、操作审计、快捷宏失败熔断、特权自更新与多品牌保活等产品设计灵感借鉴自社区优秀开源项目 [DSH Go](https://github.com/ccch1mneyyy/dsh-go)（全部功能均基于本项目原生架构独立设计与实现）。
