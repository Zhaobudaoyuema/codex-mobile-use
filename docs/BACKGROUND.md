# 后台虚拟屏与手机内无线调试（0.8.0）

本文描述「天上飞」的手机内无线调试配对、helper 启动及独立后台执行链路。**代码与本地测试不等于红米 / HyperOS 真机验收完成。**

## 架构与安全边界

```text
电脑 Codex → mobile_operator.py → Relay → WSS → 天上飞 AccessibilityService
                                                   ├─ 缺省：主屏 displayId=0
                                                   └─ --background：helper 拥有的虚拟屏

用户显式开始配对 → 本机 NSD → 127.0.0.1 ADB TLS 配对 / 连接
                                      └─ exec + setsid → app_process helper（uid 2000）
                                                             └─ 小型 INamiShell Binder
```

- 配对发现使用 `_adb-tls-pairing._tcp`，连接发现使用 `_adb-tls-connect._tcp`，端口缓存严格分开。NSD 结果只接受回环或本机网卡地址，最终 socket 始终连接 `127.0.0.1`；不向局域网其它手机尝试配对码。
- RSA-2048 身份由 Android Keystore 中的 AES-256-GCM 密钥包裹，密文放在 `noBackupFilesDir/adb/adbkey.bin`，不参与备份。配对与连接复用同一进程身份源；连接时钥匙缺失或损坏会报错，不静默换新钥匙。只有用户重新配对或解除配对才允许重置。
- ADB TLS 使用独立 `SSLContext` 和 `android.net.ssl.SSLSockets.exportKeyingMaterial`，不替换全局 TrustManager，不改变 Relay 的 WSS/TLS。
- 配对码只从通知 RemoteInput 或设置页读取并留在本次内存流程，不写日志、首选项或远程协议。错误、过期、窗口关闭和连接失败均有限时并有明确提示。
- helper 启动信息继续由 `BackgroundHelperHub.launchInfo()` 提供，校验包名、UID、当前 APK、签名及 helper 类。一次性 nonce 只写入 ADB exec stdin，不出现在命令参数。
- 启动命令使用 `setsid app_process` 另起会话；Binder 交接成功后关闭流和 ADB 连接，helper 不依赖电脑、电脑 ADB 进程或终端。
- Provider 仍由 `INTERACT_ACROSS_USERS_FULL` 保护，并检查调用 UID=2000、PID、APK、签名和 nonce；shell Binder 的每个事务再检查天上飞 UID。普通 App 不能经交接入口取得 shell 能力。
- Relay 没有任意 shell 执行 API。Binder 只暴露建屏、释放、按屏启动、主屏可见性、按屏 BACK、身份、全部释放与关闭。

## 用户操作流程

1. 安装同签名 0.8.0 APK，按原流程开启无障碍、连接 Relay，并在首页显式「允许后台虚拟屏」。升级本身不会自动配对或打开 ADB。
2. 进入首页「无线调试设置 / 连接」，按页面入口打开开发者选项，手动开启「USB 调试」和「无线调试」。USB 调试只是授权开关，不要求插线。
3. 先开启无障碍并在首页允许后台。Android 13+ 点击开始配对后，如尚无通知权限，App 会等待权限结果；允许后仅恢复这一次开始动作。若拒绝通知、App 通知或配对频道被关闭，不会静默开始，可从提示进入通知设置，或选择分屏手填。
4. 允许通知后点「开始配对 / 重试」，返回系统无线调试，打开「使用配对码配对」窗口。在天上飞通知的 RemoteInput 中输入六位码，无需切回 App 导致系统配对窗口消失。通知提供「停止配对」，取消会立即关闭半开握手 socket。可分屏手填**配对端口**和码作为兜底。
5. 配对成功后自动发现并连接本机 adbd。若连接端口发现失败，在系统无线调试首页查看「IP 地址和端口」，将其中的**连接端口**填入专用输入框后重试；不要使用旧配对端口。
6. 设置页退出后 helper 继续。App 打开或无障碍连接时，若后台许可、自动连接、Relay、配对均有效，会复用已连接 helper 或发起有限重试。
7. 手机重启或手动关闭无线调试后，需要用户重新开启无线调试。本版不自动修改系统开关，不承诺永久无条件恢复。

## 自动连接、暂停与退出

- helper 死亡后的恢复检查会排在当前操作结束后复核，刚交接就死亡也不会丢失；一轮最多三次尝试，重试间隔 2 秒、5 秒，稳定运行后才重置预算，死亡事件本身不重置。发现、解析、配对、连接及交接均有超时。身份未授权或损坏不会无限重试，也不会自动删除已存身份。
- helper 死亡后，只有 App 进程仍在且所有门禁有效时才按同样上限退避重连。
- 关闭「允许后台时自动连接」会取消待执行和进行中的重连，停止 NSD，关闭已持有的 ADB 流/socket，并撤销尚未交接的 nonce；**已经运行的 helper 默认保留**，不会由旧 generation 再接入新的 helper。需要同时停止当前助手时使用「停用后台」或「解除配对」。
- `BackgroundHelperHub` 在签发 launchInfo 和接受 attach 时都复查后台许可与 Relay 开关；`shutdown`、停用后台、暂停 Relay、关闭自动连接和解除配对都会使待交接 nonce 失效。配对成功持久化与取消/解除配对按 generation 串行，迟到结果不能写回已配对状态。
- 暂停 Relay 会取消连接、释放虚拟屏并关闭 helper；停用后台会同时撤销后台许可。解除配对会额外删除身份和连接端口缓存。
- 设置页退出不会关闭 helper。无障碍退出会停止后台执行；App 进程死亡仍按 0.7 策略通过 appToken 死亡回调退出 helper，下次打开 App 再自动连接。
- 系统「已配对的设备」记录不由 App 解除，需用户在系统设置另行撤销。

## 权限对照

| 权限 / 能力 | 0.8.0 处理 | 原因与边界 |
|---|---|---|
| `INTERNET`、`ACCESS_NETWORK_STATE` | 原样保留 | Relay、短信上传、OTA 与本机 ADB socket；不新增其它网络权限 |
| `POST_NOTIFICATIONS` | **新增，Android 13+ 用户开始配对时运行时请求** | 高优先级 RemoteInput 通知让系统配对窗口保持可见，并提供停止按钮 |
| `FOREGROUND_SERVICE*` | **不新增** | 不增加常驻 App 前台服务；helper 由用户已授权的 shell 进程承载 |
| `RECEIVE_SMS`、`RECEIVE_BOOT_COMPLETED` | 原样保留 | 既有短信通道，与 ADB 配对无关 |
| `QUERY_ALL_PACKAGES` | 原样保留 | `device.apps` 枚举和启动 |
| `REQUEST_INSTALL_PACKAGES` | 原样保留 | OTA 仍需系统安装确认 |
| AccessibilityService | 用户手动开启 | 读取目标屏节点、输入和显示手势 |
| ADB shell（UID 2000） | 用户显式完成本机无线调试配对 | 创建可信屏、读全任务和按屏启动；权限很大，不向普通 App 或 Relay 暴露 |
| `INTERACT_ACROSS_USERS_FULL` | 仅作为 Provider 调用方门禁 | 天上飞没有也不申请该签名级权限；shell 持有 |
| `WRITE_SECURE_SETTINGS` / 自动改系统开关 | **不申请、不实现** | 重启或关闭后由用户手动重开无线调试 |
| 远程唤醒、解锁、锁屏凭据 | **不实现** | 锁屏即暂停 |
| 位置、相机、照片、麦克风、精确闹钟 | **不新增** | 与本流程无关 |
| Root / 刷机 | 不需要 | 使用用户授权的 ADB shell，不突破 Android 沙箱 |

Mika 的模型、Agent、MCP、浏览器、沙箱、剪贴板和任意命令能力均未移植。Conscrypt 只作为 JVM 假 TLS 设备的 `testImplementation`，不进入正式 APK。

## 后台显示 fail-closed 约束（保留 0.7）

- Android 14+ 才允许后台模式。创建标志包含 `TRUSTED`、`OWN_FOCUS`、`STEAL_TOP_FOCUS_DISABLED`、`OWN_DISPLAY_GROUP` 和 `DESTROY_CONTENT_ON_REMOVAL`；不去掉可信标志降级。
- 观察使用 `windowsOnAllDisplays.get(displayId)`；后台没有窗口直接失败，不回退主屏。手势使用 `GestureDescription.Builder.setDisplayId`，文本输入只查找目标屏的聚焦节点。
- `snapshotId` 同时绑定主屏/后台模式和 `displayId`。helper 死亡、替换、显示释放后，旧显示编号和旧快照全部失效。
- 主屏存在同包可见任务时拒绝启动并暂停后续后台动作。`isVisible` 缺失、任务列表可能截断、主屏状态不可确认时均拒绝，不能用“第一个任务”猜测分屏可见性。
- 启动后复核任务路由；落屏无法核实时失败，不把任务挪回主屏作为补救。
- 后台 `home`、`recents`、`notifications`、`quick-settings`、`clipboard-set`、`clipboard-clear` 明确拒绝。BACK 只注入目标屏。

## CLI 使用

```bash
python3 cli/mobile_operator.py device-status <device_id>
python3 cli/mobile_operator.py launch <device_id> <package_name> --background
python3 cli/mobile_operator.py observe <device_id> --background --no-screenshot --compact
python3 cli/mobile_operator.py observe <device_id> --background
python3 cli/mobile_operator.py tap <device_id> <x> <y> --snapshot-id <snap> --background
python3 cli/mobile_operator.py swipe <device_id> <sx> <sy> <ex> <ey> --snapshot-id <snap> --background
python3 cli/mobile_operator.py input <device_id> "文本" --snapshot-id <snap> --background
python3 cli/mobile_operator.py back <device_id> --snapshot-id <snap> --background
```

不带 `--background` 的命令仍操作主屏，后台失败不能通过去掉该参数绕过。`device-status` 的主要字段为 `result.helperReady`、`result.backgroundDisplayId`、`result.background.state`、`result.background.package` 和 `foregroundPackage`。

## 可选电脑 ADB 诊断兜底

正常流程不要运行电脑脚本。只有诊断手机内配对链路时才使用：

```bash
python3 cli/start_background_helper.py --serial <adb_serial>
```

该脚本沿用 0.7 行为，**必须保持终端运行**；Ctrl+C 请求关闭 helper 并销毁虚拟屏。它不是 0.8 正常用户流程的依赖。

## 真机验收清单（本次尚未执行）

1. 红米 Android 16 / HyperOS 上，用户仅在手机完成六位码通知配对；错码、过期、取消和停止通知均正确结束。
2. 配对后自动发现连接端口，helper 交接成功；关闭设置页、关闭 ADB 流且没有电脑终端时仍存活并可操作。
3. 杀 helper 后只进行有限退避；暂停 Relay、关闭自动连接、停用后台和解除配对后不再拉起，NSD/socket 均结束。
4. 手机重启或关闭无线调试后不会自动改开关；用户手动重开后自动连接。端口变化后缓存不会导致无限重试。
5. 普通 App 访问 Provider 应被系统拒绝；错误 nonce、错误 APK、错误 UID/PID 和重放 nonce 均不得交接。
6. 后台 `displayId>0`，主屏窗口和触摸焦点不被启动、输入、BACK 改变；观察只含目标屏节点，快照不能跨屏复用。
7. 主屏全屏和分屏打开同一目标 App 均拒绝；启动跳板、外部 Intent、分享及第三方 Activity 落屏未核实时失败，并记录是否短暂弹出。
8. helper 失联、替换、锁屏、无障碍关闭后旧显示/快照不可用，无动作回退主屏；后台系统导航和剪贴板明确拒绝。
9. 旋转、分辨率变化、长时间运行、音频及目标 App `FLAG_SECURE` 兼容性另行验收。

## 不能承诺的边界

- 启动后的任务复核不能绝对阻止 App 随后通过外部 Intent、系统组件或厂商行为把另一个 App 弹到主屏；主屏检查和动作之间也存在系统竞态。
- 不承诺锁屏运行、后台自启动、永久无线调试恢复、所有 App 的无障碍兼容性、跨用户/分身或后台剪贴板。
- 上游 ADB 的进程内假 TLS 测试与新增纯逻辑测试不能证明真实红米配对成功。构建、JVM/Python 测试与真机结果必须以实际执行记录为准。
