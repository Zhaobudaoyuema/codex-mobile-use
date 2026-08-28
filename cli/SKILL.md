---
name: nami-mobile-use
description: 作为操作者，运行本 skill 自带的 mobile_operator.py，通过 nami-mobile-use Relay 向 Android 执行器下发 status/observe/tap/swipe/input/back 单步动作。用于让 Agent 观察并操作手机上的普通 App。
---

# 手机执行器操作者

这个 skill 的核心逻辑在同目录的 `mobile_operator.py` 里。你不需要手写 `curl`。

通过 Relay 中转站向 Android 执行器 APK 下发**单步动作**，观察手机当前状态并执行操作：

- 查看全部设备 / 单个设备在线状态
- 观察当前页面（脱敏节点树 + 截图 + snapshotId）
- 单步 tap / swipe / input / back
- 枚举已安装 App，按 package 启动 App
- Home / 最近任务 / 通知栏 / 快捷设置

## 默认配置

操作者配置默认从以下本机文件读取：

```text
~/.config/nami-mobile-use/operator.env
```

文件内含 `NAMI_MOBILE_BASE_URL` 和 `NAMI_MOBILE_OPERATOR_TOKEN`，权限必须是 `0600`。也可用同名环境变量覆盖。不得在输出中显示 token。

## 基本用法

```text
python <skill目录>/mobile_operator.py list
python <skill目录>/mobile_operator.py status <device_id>
python <skill目录>/mobile_operator.py apps <device_id>
python <skill目录>/mobile_operator.py launch <device_id> <package_name>
python <skill目录>/mobile_operator.py observe <device_id>
python <skill目录>/mobile_operator.py observe <device_id> --no-screenshot
python <skill目录>/mobile_operator.py tap <device_id> <x> <y> --snapshot-id <snap>
python <skill目录>/mobile_operator.py swipe <device_id> <sx> <sy> <ex> <ey> --snapshot-id <snap>
python <skill目录>/mobile_operator.py input <device_id> "要输入的内容" --snapshot-id <snap>
python <skill目录>/mobile_operator.py back <device_id> --snapshot-id <snap>
python <skill目录>/mobile_operator.py home <device_id>
python <skill目录>/mobile_operator.py recents <device_id>
python <skill目录>/mobile_operator.py notifications <device_id>
python <skill目录>/mobile_operator.py quick-settings <device_id>
```

## 典型工作流（observe → act → verify）

1. `observe` 拿到当前页面节点树与 `snapshotId`。
2. 从节点树里找到目标节点的 `bounds` 中心坐标，用 `tap <device_id> <x> <y> --snapshot-id <snap>` 触发。
3. `swipe` 滑动、`back` 返回、`input` 输入（失败时再试）。
4. 每次动作后再 `observe` 一次，确认页面变化（`result.changed` / 新 `snapshotId`）。

## 约束

- **动作前必须重新 observe**：`tap`/`swipe`/`input`/`back` 需要携带最近一次 `observe` 得到的 `snapshotId`。节点过期后设备端会返回 `stale_ref`，此时必须重新 observe，不能复用旧坐标。
- **先看状态再动作**：`status` 返回 `online=false` 或 `expired=true` 时不要下发动作，先让用户在手机上确认 APK 已连 Relay。
- **input 的文本绝不打印**：`input` 的明文本内容不会出现在任何日志或响应里，只有长度指纹。不要试图从日志回读输入内容。
- **App 范围**：空 allowlist 代表全开放；`FLAG_SECURE`/锁屏/无障碍被关闭时仍明确报错，不会伪报成功。

## 报错速查

| 错误码 | 含义 | 处理 |
|---|---|---|
| `stale_ref` | 旧节点引用失效 | 重新 `observe` |
| `target_offline` | 设备不在线 | 确认手机 APK 在线 |
| `flag_secure` | 安全窗口无法截图 | 该页面不支持自动化 |
| `accessibility_disabled` | 无障碍未开 | 用户在手机开无障碍 |
| `not_allowed` | 已配置限制列表且 App 不匹配 | 清空 allowlist 全开放，或加入对应 package |
| `missing_snapshot` | 缺少 snapshotId | 先 `observe` |
| `timeout` | 动作超时 | 增加 `--timeout` 重试 |
