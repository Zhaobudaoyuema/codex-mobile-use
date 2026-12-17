# 第三方来源与许可

以下实现使用了第三方开源代码。

- **Mika**，`https://github.com/wangzan101/Mika`，版本 `604fcd6`，Copyright 2026 wangzan101，Apache License 2.0。
  - `AgentAccess.kt`、`FlyShellService.kt` 和 `AgentCalls.kt` 参考 Mika 通话伴侣注册及外拨匹配逻辑，仅授权指定应用，保留系统拨号界面。
  - `PhoneAudio.kt` 参考并改编了 ShellCallAudio 的电话上下行路由，改为单次前台授权、按帧交换，依赖用户手动静音。

- **Mika**，`https://github.com/wangzan101/Mika`，参考版本 `ebb0e44`（0.1.33），Copyright 2026 wangzan101，Apache License 2.0。
  - `ShellContext.kt`：保留 Mika 文件中注明的 scrcpy 来源与版权。
  - `FlyShellService.kt`：只保留可信虚拟屏、按屏启动、任务可见性与显示路由所需思路，并由天上飞修改。
  - `FlyHelperMain.kt`：只保留 shell 助手交接方式，由天上飞裁剪为无自动恢复、无任意命令的版本。
  - `adb/`：迁入并接线 ADB 数据帧、TLS、RSA 身份、SPAKE2/Ed25519 配对实现及 JVM 测试；包名改为天上飞。`AndroidAdb.kt` 使用 Android Keystore AES-GCM 包装身份，平台 `SSLSockets` 导出 TLS keying material。
  - `NsdLocalAdbFinder.kt`、配对通知和 `HelperLaunch.command`：参考 Mika 的本机 NSD 过滤、RemoteInput 与 setsid 交接思路，由天上飞改为 Java executor 和现有小型 Binder 接口。
- **scrcpy**，`https://github.com/Genymobile/scrcpy`，Copyright (C) 2018 Genymobile，Copyright (C) 2018-2024 Romain Vimont，Apache License 2.0；其来源经 Mika 的 `ShellContext.kt` 注释保留。

完整 Apache License 2.0 文本见 [`licenses/Mika-Apache-2.0.txt`](licenses/Mika-Apache-2.0.txt)。未复制 Mika 的 Agent、模型、MCP、浏览器、沙箱、远程解锁、剪贴板或任意 shell 命令实现。

JVM 假 TLS 测试另使用 `org.conscrypt:conscrypt-openjdk-uber:2.7.0`（Conscrypt，Apache License 2.0），仅为 `testImplementation`，不进入正式 APK。

## Agent-VScreen

- Source: https://github.com/kilolonion/agent-vscreen
- License: MIT License
- Usage: Floating virtual-display overlay visual design (edge-to-edge rounded card, turning rainbow glowing border, translucent top pills/round icon buttons, bottom stop pill, and half-capsule edge DockTab).
