<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/hero-dark.svg">
    <img src="docs/assets/hero-light.svg" alt="天上飞（codex-mobile-use）：纯后台虚拟屏 Android AI 执行器" width="100%">
  </picture>
</p>

<p align="center">
  <b>让 Codex / AI Agent 在独立后台虚拟屏替你操作 Android 手机</b><br>
  主屏照常刷视频、回微信，AI 在后台静默干活 —— <b>不抢主屏 · 免 Root · 零无障碍 · 零信任签名</b>
</p>

<p align="center">
  <img alt="v0.14.2" src="https://img.shields.io/badge/Release-v0.14.2-E53935?style=flat-square&labelColor=18181B">
  <img alt="Android 14+" src="https://img.shields.io/badge/Android-14%2B-15803D?style=flat-square&logo=android&logoColor=white&labelColor=18181B">
  <img alt="Zero Accessibility" src="https://img.shields.io/badge/Accessibility-Zero-18181B?style=flat-square&labelColor=52524E">
  <img alt="Ed25519" src="https://img.shields.io/badge/Auth-Ed25519%20E2E-E53935?style=flat-square&labelColor=18181B">
</p>

---

## 为什么是「天上飞」？

| | 传统无障碍 / 主屏 Agent | 天上飞（`codex-mobile-use`） |
| --- | --- | --- |
| **主屏** | 强占主屏，干活时没法用手机 | **纯后台虚拟屏**（最多 3 屏并发），后台 App 自动静音 |
| **权限** | 常驻无障碍 / 读短信，易触发风控 | **零无障碍、免 Root**，仅用手机本机无线调试自连 |
| **多端安全** | 多台电脑共用静态密钥，泄露即失控 | **一机一钥 Ed25519** + 1h 一次性配对码 + 秒级吊销 |
| **高危防线** | 纯靠提示词约束，易被注入绕过 | **手机端原生 `SafetyGate`**：19 款金融 App 默认锁死、高危弹窗确认 |
| **轻量功耗** | 体积动辄数百 MB | **原生 APK ~680 KB**，待机 CPU 接近 `0.0%` |

---

## 核心特性

- **多屏并发 & 低功耗**：最多 3 块虚拟屏，支持多窗口的 App 可并行 2 个任务（各用独立的 `--task-id`），共享账号数据。收起小窗停止预览，多屏降低分辨率，过热时暂停新任务。
- **一机一钥零信任**：Skill 包零密钥分发，每台电脑本地生成 Ed25519 私钥，手机端核对设备指纹批准，默认 7 天闲置自动失效，随时一键吊销。
- **原生安全护栏 & 本地审计**：默认封禁 19 款金融应用与系统敏感页，支付/下单/卸载触发 30 秒手机原生确认卡；全量操作写入手机私有 `actions.jsonl`（绝不上云）。
- **AI 操控闭环**：`--observe` 单次往返、稀疏页视觉回退、死循环检测、`handoff-to-main` 人工接管验证码、启动时跳过明确的开屏广告。任务结束按实际结果复盘，已核实的路径可从中途续跑，最近三次有两次失效就停用。
- **开箱运维**：签名校验及用户确认安装 OTA 更新、5 项一键环境自检（多品牌保活直达）、`diag` 真机温度/CPU/WakeLock 实时探针、多电脑 Skill 自动热同步。

---

## 架构一览

```text
电脑 / 云主机 (cli/mobile_operator.py · 本地 Ed25519 私钥 · 零第三方依赖)
        │  HTTPS + Ed25519 端到端签名
        ▼
自托管 Relay (server/ · FastAPI 纯内存中转 · 不存截图与业务数据)
        │  WSS 长连（网络切换自愈）
        ▼
Android 执行器「天上飞」(Android 14+ · SafetyGate · AuditLog · 虚拟屏池)
        └── 本机无线调试 ──▶ uid 2000 FlyShellService（虚拟屏 / 节点树 / 注入 / 静默 OTA）
```

详细机制见 [docs/BACKGROUND.md](docs/BACKGROUND.md)。

---

## 快速开始

> **环境要求**：手机 Android 14+（开启无线调试）；服务端 Python 3.10+；电脑端 Python 3.9+（**零第三方依赖**）。

### 1. 启动 Relay

```bash
pip install -r server/requirements.txt
export MOBILE_USE_DEVICE_SECRET="<your-device-secret>"
export MOBILE_USE_CLIENTS_FILE="/var/lib/mobile-use-relay/clients_auth.json"
# 确保运行用户可写此目录。默认同目录保存 app_memory.json，可用 MOBILE_USE_MEMORY_FILE 指定位置。
uvicorn server.main:app --host 0.0.0.0 --port 8788 --ws-ping-interval 30 --ws-ping-timeout 60
```

### 2. 安装 App 并完成无线调试配对

```bash
cd android && ./gradlew assembleRelease
# 安装 android/app/build/outputs/apk/release/app-release.apk
```

打开手机 **「天上飞」**：点 **「无线调试配对 → 一键开始配对」**，在系统页点「使用配对码配对」，下拉通知栏填入 6 位配对码即完成（无需插线）。随后进 **「一键环境自检」** 核对链路与保活设置。

### 3. 电脑端零密钥配对

在手机 **「已授权电脑」** 生成 1 小时配对码（如 `FLY-8K2M-4P9X`），在电脑执行并回手机点 **「批准接入」**：

```bash
python3 cli/mobile_operator.py --base-url https://<your-relay-host> auth-login --code FLY-8K2M-4P9X --name "My Mac"

# 立即体验：后台打开 App 并一步返回剪枝节点树
python3 cli/mobile_operator.py launch <device_id> 美团 --observe --compact
python3 cli/mobile_operator.py release-display <device_id>
```

将 `cli/` 挂载为 Codex / Agent 的 Skill（见 [cli/SKILL.md](cli/SKILL.md)），即可用自然语言直接指挥手机。

---

<details>
<summary><b>常用 CLI 命令速查</b></summary>

```bash
python3 cli/mobile_operator.py list                                                      # 在线设备
python3 cli/mobile_operator.py launch <id> 美团 --observe --compact                      # 启动/热切并观察
python3 cli/mobile_operator.py tap-id <id> 12 --observe --compact                        # 按编号点击
python3 cli/mobile_operator.py input <id> "拿铁" --clear --submit --observe              # 清空输入并提交
python3 cli/mobile_operator.py scroll-to <id> --match-text "立即结算" --compact          # 滚动查找
python3 cli/mobile_operator.py handoff-to-main <id> --wait --reason "请完成验证"         # 交主屏人工接管
python3 cli/mobile_operator.py --task-id orders-7f32 launch <id> 淘宝 --observe --compact        # 同一任务沿用同一标识
python3 cli/mobile_operator.py --task-id orders-7f32 release-display <id> --outcome done --lesson "从我的淘宝进入待发货"
python3 cli/mobile_operator.py memory-show 淘宝 --target-id <id>                         # 查看本机缓存
python3 cli/mobile_operator.py shortcut-drafts / shortcut-list / shortcut-reset <name>   # 宏草稿与熔断管理
python3 cli/mobile_operator.py diag <id>                                                 # 真机温度/CPU/WakeLock 诊断
python3 cli/mobile_operator.py release-display <id>                                      # 释放虚拟屏
```

</details>

<details>
<summary><b>常见问题（FAQ）</b></summary>

- **哪些经验会共享？** 同一部手机授权的电脑共享常用导航路径、页面提示和主动填写的 `--lesson`。避免写入个人信息。设置 `MOBILE_USE_NO_MEMORY_SYNC=1` 可关闭同步。
- **为什么不需要无障碍和 Root？** Android 14+ 原生允许 `uid 2000` 创建可信虚拟屏、定向注入输入并以非压制模式读取节点树，通过本机无线调试配对即可自连。
- **Skill 发给多台云主机泄露了怎么办？** Skill 不含任何密钥。每台机器本地生成 Ed25519 私钥，需手机端配对批准；手机点「吊销授权」即秒级失效，闲置 7 天也会自动过期。
- **长期挂后台会发烫或被杀吗？** 无任务时待机 CPU 接近 `0.0%`、零 WakeLock；国产 ROM 请在 App「一键环境自检」内按品牌指引开启省电无限制与自启动。
- **和 DSH Go 有什么区别？** 定位互补：DSH Go 侧重在手机本地运行完整 Agent 与聊天界面；天上飞专注做极简（~680 KB）、低功耗、安全隔离的后台执行底座，把手机无缝接入你电脑/云端的 Codex。

</details>

<details>
<summary><b>仓库目录与开发测试</b></summary>

| 路径 | 说明 |
| --- | --- |
| `android/` | Kotlin 原生执行器（虚拟屏池、无线 ADB、SafetyGate、AuditLog、自检、特权 OTA、热诊断） |
| `cli/` | 零依赖 Python CLI、Ed25519 签名与 Agent Skill（[SKILL.md](cli/SKILL.md)） |
| `server/` | FastAPI Relay（WSS 中转、一机一钥令牌签发与续期、Skill 热分发） |
| `protocol/` | 三端共享协议与错误码真源 |
| `docs/` | [后台架构说明](docs/BACKGROUND.md) · [安装文档](docs/INSTALL.md) · 视觉资源 |

```bash
# Python 全量单测
MOBILE_USE_ALLOW_INSECURE_DEV=1 PYTHONPATH=. pytest protocol server cli -q
# Android 单元测试 + Release 构建
cd android && ./gradlew testDebugUnitTest assembleRelease
```

</details>

---

> **风险提示**：AI 操控手机会产生真实副作用。尽管手机端内置 `SafetyGate` 与本地操作审计，仍请勿在放宽限制后无人值守执行转账、支付或删号等不可逆操作，并仅连接自己信任的 Relay。

**致谢**：后台虚拟屏路由与极简画中画交互参考自 [Mika](https://github.com/wangzan101/Mika)（Apache-2.0）；安全护栏分级、操作审计、宏熔断与多品牌保活等产品思路受启发于 [DSH Go](https://github.com/ccch1mneyyy/dsh-go)（全部功能均基于本项目原生架构独立实现）。
