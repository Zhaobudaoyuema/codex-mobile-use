---
name: nami-mobile-use
description: 通过独立 nami-mobile-use Relay 与 Android 14+ 纯后台虚拟屏执行器（「天上飞」v0.9.0）在不抢占用户主屏的情况下观察并操作手机 App。支持列出/启动 App、主屏↔虚拟屏任务交接、读取页面、点击、滑动、输入与返回。
---

# Nami Mobile Use（v0.9.0 纯后台虚拟屏）

运行本目录的 `mobile_operator.py`，通过 Relay 向 Android 执行器「天上飞」下发单步动作。v0.9.0 起彻底移除无障碍服务与短信同步，**所有 UI 操作默认都在独立后台虚拟屏执行，不抢占用户主屏**。

## 开始前

1. 不知道设备时运行 `list`；已知设备先运行 `device-status <device_id>`，确认 `connected=true`、`paused=false`、`helperReady=true`。
2. 若 `paused=true`，提醒用户在手机通知栏或首页点「一键恢复后台运行」。
3. 若 `helperReady=false`，提醒用户在手机「无线调试设置 / 连接」中检查无线调试并重连。
4. 若用户指定 App，先查 [已发现应用包名](references/known-apps.md)；包名未知再运行 `apps <device_id>`。

默认从 `~/.config/nami-mobile-use/operator.env` 读取 `NAMI_MOBILE_BASE_URL` 和 `NAMI_MOBILE_OPERATOR_TOKEN`，不得输出 token。

## 操作循环

1. 用 `launch <device_id> <package_name>` 在后台虚拟屏启动目标 App，或用 `take-from-main <device_id>` 把用户当前主屏正在看的 App 移进后台虚拟屏。
2. `observe <device_id> --no-screenshot --compact` 获取脱敏节点和 `snapshotId`（已知目标加 `--match '<关键词|viewId>'`）；节点不足时再带截图观察。
3. 单步执行 `tap` / `swipe` / `long-press` / `input` / `back`（均须携带最新 `snapshotId`）。
4. 立即重新 `observe` 确认效果。
5. 遇登录、密码、图形验证或支付时，执行 `handoff-to-main <device_id>` 移回主屏请用户接管；任务完成后调用 `release-display <device_id>` 及时销毁后台屏（即使未调用，空闲 3 分钟也会自动销毁并还原静音）。

## 命令

```text
python3 <skill目录>/mobile_operator.py list
python3 <skill目录>/mobile_operator.py status <device_id>
python3 <skill目录>/mobile_operator.py device-status <device_id>
python3 <skill目录>/mobile_operator.py apps <device_id> --timeout 30
python3 <skill目录>/mobile_operator.py launch <device_id> <package_name>
python3 <skill目录>/mobile_operator.py take-from-main <device_id>
python3 <skill目录>/mobile_operator.py observe <device_id> --no-screenshot --compact
python3 <skill目录>/mobile_operator.py observe <device_id> --no-screenshot --match '搜索|日期'
python3 <skill目录>/mobile_operator.py tap <device_id> <x> <y> --snapshot-id <snap>
python3 <skill目录>/mobile_operator.py swipe <device_id> <sx> <sy> <ex> <ey> --snapshot-id <snap>
python3 <skill目录>/mobile_operator.py long-press <device_id> <x> <y> --duration-ms 800 --snapshot-id <snap>
python3 <skill目录>/mobile_operator.py input <device_id> "文本" --snapshot-id <snap>
python3 <skill目录>/mobile_operator.py back <device_id> --snapshot-id <snap>
python3 <skill目录>/mobile_operator.py handoff-to-main <device_id>
python3 <skill目录>/mobile_operator.py release-display <device_id>
```

## 安全与边界

- 后台模式 fail-closed：主屏同包可见（`app_in_use_on_main`）、锁屏（`device_locked`）、用户已暂停（`paused`）或虚拟屏不可用时立即停止，绝不切到主屏绕过。
- 后台明确不支持 `home` / `recents` / `notifications` / `quick-settings` / `clipboard-set` / `clipboard-clear`。
- 发送消息、发布、下单、支付、删除等外部副作用必须经用户当前明确授权；提交按钮只点击一次。
