# 纯后台虚拟屏与三层保活架构（v0.9.0）

本文描述「天上飞 v0.9.0」的纯后台虚拟屏执行方案。**目标：不抢占用户主屏、移除无障碍服务与短信权限以减少红米/支付宝风控拦截、支持误划后台保活与悬浮实时预览。**

## 1. 架构变化（v0.9.0 vs v0.8.0）

```text
电脑 Agent / CLI → Relay (FastAPI) ← WSS ← 天上飞 MobileUseForegroundService (START_STICKY)
                                                ├─ 悬浮预览小窗 (FLAG_NOT_FOCUSABLE，收起停抽帧)
                                                ├─ 空闲 3 分钟自动销毁虚拟屏（平时零活跃虚拟屏）
                                                ├─ 一键「暂停让开 / 恢复」（供支付宝/银行场景）
                                                └─ 本机 127.0.0.1 无线 ADB → setsid app_process (uid 2000)
                                                                                 ├─ createVirtualDisplay (独立焦点 + 全屏 + 本地 IME)
                                                                                 ├─ UiAutomation (按需连/断，FLAG_DONT_SUPPRESS)
                                                                                 ├─ InputManager (按 displayId 注入 tap/swipe/long_press/back)
                                                                                 ├─ AudioMuteController (PLAY_AUDIO 静音 + 账本还原)
                                                                                 ├─ 独立横竖屏同步 (不碰主屏方向)
                                                                                 └─ moveTask (主屏 ↔ 虚拟屏任务交接)
```

### 相比 v0.8.0 移除的敏感权限
- **彻底移除 `AccessibilityService`（无障碍服务）**：不再声明 `BIND_ACCESSIBILITY_SERVICE`、`canTakeScreenshot`、`canPerformGestures`，避免小米/HyperOS「滥用无障碍/受限设置」拦截及支付 App 对常驻抓屏无障碍服务的风控。
- **彻底移除 `RECEIVE_SMS`（全局短信同步）**：精简权限面，聚焦纯后台虚拟屏执行器。

## 2. 不抢用户屏幕的核心机制

1. **默认全部走后台虚拟屏**：CLI 和协议默认 `display="background"`，显式传 `--foreground` 会直接返回 `background_only`，绝不悄悄操作主屏。
2. **可信独立焦点虚拟屏 + 全屏窗口模式**：建屏使用 `TRUSTED | OWN_FOCUS | STEAL_TOP_FOCUS_DISABLED | OWN_DISPLAY_GROUP | DESTROY_CONTENT_ON_REMOVAL`，同步设置 `IME_POLICY_LOCAL` 和 `WINDOWING_MODE_FULLSCREEN`。
3. **后台自动静音与账本还原**：启动前先对目标 App 设置 `PLAY_AUDIO ignore`（不静音系统包、不静音主屏已打开的同包），原模式持久化至 `/data/local/tmp/nami_mobile_use_audio_ledger.json`；释放虚拟屏、移交主屏、崩溃重启或用户自己在主屏打开该 App 时自动还原。
4. **独立横竖屏同步**：仅按后台屏任务需求锁定虚拟屏方向，并按 `rotation` 将截帧转正，绝不修改主屏方向。
5. **空闲 3 分钟自动销毁虚拟屏 + 一键「暂停让开」**：空闲无操作自动 `releaseDisplay()` 并还原静音，让系统里平时保持**零活跃虚拟屏**；使用支付宝/银行前也可从首页或通知栏一键点「暂停让开」，用完一键恢复且保留配对钥匙。
6. **主屏 ↔ 虚拟屏任务交接**：
   - `take-from-main`：把用户当前主屏正在看的 App 挪入后台虚拟屏继续处理，腾出主屏；
   - `handoff-to-main`（或悬浮小窗点「主屏接管」）：将后台 App 还原声音并挪回主屏给用户接管。

## 3. 悬浮预览小窗

- 首页开启「后台运行悬浮预览小窗」并授予悬浮窗权限后，仅在后台虚拟屏活跃期间出现，销毁虚拟屏时自动隐藏。
- 始终设置 `FLAG_NOT_FOCUSABLE`，绝不抢占主屏焦点与输入法。
- 支持拖拽贴边、点击「收起」变为贴边圆球（收起后 0 fps 停止抽帧省电）、一键「主屏接管」和一键「停止」。

## 4. 三层后台保活与边界

1. **独立前台服务**：`MobileUseForegroundService` 使用 `START_STICKY` + `stopWithTask="false"` + 低干扰常驻通知（带「暂停让开」按钮）。
2. **`uid 2000` 防误划自动拉起**：非主动关闭时，若 App 被误划或系统回收，`NamiHelperMain` 先释放虚拟屏并还原静音，再尝试 `am start-foreground-service` 拉起前台服务，由 App 走全新 nonce 重新接管。用户主动点「暂停让开 / 断开 Relay / 解除配对」时 `explicitShutdown=true`，helper 立刻退出绝不自启。
3. **周期兜底 + 红米配置建议**：15 分钟周期 `KeepAliveJobService` 兜底；红米/HyperOS 建议在首页「更多设置与保活」中完成：省电策略无限制、开启自启动、多任务卡片加锁。
4. **系统边界**：手动「强行停止」或手机重启后，需手动重新开启无线调试并打开天上飞一次即可恢复（无需重新配对）。

## 5. CLI 常用命令

```bash
python3 cli/mobile_operator.py device-status <device_id>
python3 cli/mobile_operator.py launch <device_id> <package_name>
python3 cli/mobile_operator.py take-from-main <device_id>
python3 cli/mobile_operator.py observe <device_id> --no-screenshot --compact
python3 cli/mobile_operator.py tap <device_id> <x> <y> --snapshot-id <snap>
python3 cli/mobile_operator.py swipe <device_id> <sx> <sy> <ex> <ey> --snapshot-id <snap>
python3 cli/mobile_operator.py input <device_id> "文本" --snapshot-id <snap>
python3 cli/mobile_operator.py back <device_id> --snapshot-id <snap>
python3 cli/mobile_operator.py handoff-to-main <device_id>
python3 cli/mobile_operator.py release-display <device_id>
```
