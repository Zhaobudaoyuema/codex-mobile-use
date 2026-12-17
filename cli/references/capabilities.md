# 执行器能力（v0.20.0）

## 外拨边界

`call-dial` 经签名调用系统电话，可能在主屏显示正常通话界面。使用已授权的默认 SIM 和手机本地豆包语音密钥。可能产生运营商话费、模型费。一个任务只拨一次。系统未返回匹配通话时不接管也不挂断未知电话。请用户核实，禁止重试。通话过程中手机取消静音表示人工接手。

0.20.8 起，手机通过 `directSpeech=true` 声明支持直接说来意。`--say` 是要说的单行口语，最多 120 个 UTF-16 代码单元，原样合成，别把任务提示、括号注释或内部信息写进去。`--goal` 只写任务与后续处理要求，手机不会把它当成首句。不得退回旧版拨号或换任务名重复拨号。

- 用户说“告诉他快递收到了”，就用 `--say "快递收到了。" --goal "仅转达这条消息，不重复播报，不主动追问。"`。按用户原话或要点传达，不根据音色、`recordAudio` 或 `keepText` 自动加词。对方问及身份或通话处理方式时如实回答，不冒充机主。
- 手机不会根据话术判定是通知还是问答。播出首句后继续听对方回应。由发起任务的 Agent 根据用户要求和对话进展主动决定是否挂断。比如只转达收件消息时，留意是否还有追问。需要确认收悉时，必须等到明确答复才能报成功。
- `firstSentenceSent=true` 表示首句音频已写入电话通道并经过收尾缓冲，不能证明对方听到。等待期间首句送出或对方完成新一轮答复会提前返回。若通话仍在进行，继续跟进，直到主动发出 `call-end`、对方挂断或机主接手。
- `call-status` 返回的 `recordAudio` 是手机录音设置。0.20.7 起录音与原文分别控制，录音仅保存在手机，删除记录时一起删除，`audioSignal` 只表示检测到声音的情况。

0.20.6 起，`call-status` 中的 `dialogue` 按时间排列最近 12 段，每段最多 320 字。`role=assistant` 是我方 AI，`caller` 是对方，`partial=true` 表示文字不全。`delivery=sent` 表示这段音频已交给本机电话通道，`started` 表示可能没播完，`unknown` 表示无法确认播出。先看双方原话，再说结果，不能凭任务目标、生成的文字、接通时长猜测是否传达。缺少对方转写不表示对方没说话。旧版本只有短字幕时如实说明局限。

`keepText` 是手机本地原文保存设置。关闭时不持久保存原文，仍可在发起任务中查看短时结果。手机「AI 电话 → 通话记录」可在本机播放加密录音。0.20.6 及更早的历史记录可在后台助手连接时播放匹配的小米系统录音。系统录音独立保管，不通过 Agent 读取或上传，不自动补转写旧通话。

0.20.5 起，Agent 外拨结束时 `call-status` 返回 `outcome`、接通时长 `connectedSeconds` 和系统结束原因 `disconnectCause`（有原始码时附 `disconnectCode`）。以 `answered=true` 且 `hangupBy=remote` 判断对方挂断。仅凭系统 remote 码也可能是未接听。`hangupBy=local` 表示本机侧，不能断定本人手动操作。`disconnectRequestedBy` 的 agent、app、none 分别表示助手、天上飞保护机制发出请求、没有记录到请求。即使发过请求，最终仍可能是对方先挂断。无明确证据报无法确定。本人接手不等于挂断。旧版没有这些字段，不能追溯。

音频异常时 `audioIssue` 区分电话模式或路由变化、取消静音、下行读取失败/超时、上行写入失败/积压、后台助手断开等。`reason` 是补充说明。勿从无转写、失败码、通话时长推断对方是否听见或谁先挂断。

0.20.10 起，`call-voice` 只更新明确指定的默认项，`call-dial` 的同名参数仅覆盖本通。例如“以后说慢点，调到 1.2 倍”用 `call-voice <id> --speed 1.2 --user-directed`，核对 `voiceSettings.speedPct=120`。音量参数 `--volume 1.0` 表示正常合成音量，不改手机系统音量。两者支持 0.50–2.00 倍，百分之一为步长。状态顶层的 `speedPct`、`volumePct` 是这通电话的请求值，嵌套在 `voiceSettings` 中的才是长期默认值。不能据此断言对方听到的实际语速或响度。原速对比用 `--speed 1.0`，禁止为了对比自行拨号。

电话音色在手机上保存，所有已配对的 Agent 共用。先查 `call-status` 的 `voiceSettings.defaultVoice` 和 `ownerConfigured`，字段缺失请升级，禁止试拨。只有机主要求绑定自己已复刻的声音时，才把本人音色 ID 从私密来源经标准输入传入 `call-voice <id> --voice owner --bind-owner-stdin --user-directed`，签名后经 Relay 转发并在手机加密保存。不得把 ID、密钥或录音写入技能、日志和经验。切回 vivi 保留绑定。单通电话传 `--voice` 不修改默认值。音色不可用时告知机主，不换声重拨。

`call-status` 和 `call-end` 使用同一个客户端和任务名，参数为设备 ID。`--wait` 只轮询状态，超时不挂断。接通最多 5 分钟，未接听约 45 秒后结束。识别出的对方文字 `remoteSpeech` 和实时片段 `latestSpeech` 经 Relay 回到当前任务，可能识别有误。结束后手机仅在内存中保留结果 10 分钟。不得将通话数据写入共享记忆。

## 启动与经验复用

- `launch --observe` 和 `navigate --launch` 复用启动等待期间的节点树，连续两次确认右上角唯一的小型广告跳过按钮才尝试点击一次。无长期监听，不依赖 OCR。登录、授权、弹窗、多个窗口、过热时放弃。用 `--no-skip-ad` 关闭。`splashAdTap=sent` 只表示已发出点击，`unconfirmed` 时先观察。
- `navigate` 优先用当前页的唯一入口。历史路线仅在本机保存 30 天，按设备、应用和目标隔离。中间页的选中项和可见导航词唯一匹配时可以从中途续跑。按钮位置按当前页面重新定位。
- `release-display --outcome done|partial|failed|unknown` 由当前 Agent 给出任务结论。未指定时，已确认部分步骤的中断批次记为部分进展，其余记为未知。只有办成且无中断时才生成新共享路线和宏草稿。失败时仍能保存经过核实的避坑提示。
- `--verified-goal` 只确认刚才的导航终点。成功任务的最后一步与最新快照中唯一选中的目标一致时可自动确认。页面未变、接管或批次中断均不保存路线。旧版只传 `--verified-goal` 仍允许记录已核实的本地路线。
- 确定回放落到错误页面用 `--missed-goal`。回放中有明确的路线不匹配也会自动记一次。最近三次有效结果中两次失效时返回 `routeFeedback=disabled`，停止复用。断网、验证码、点击未确认不扣分。核实新入口后用 `--via` 指明路径并重新确认，可替换失效路线。

## 同一 App 并行

```bash
python3 mobile_operator.py --task-id orders-7f32 launch <id> 淘宝 --observe --compact
python3 mobile_operator.py --task-id items-0d87 launch <id> 淘宝 --observe --compact
```

- 先用各自的任务名查 `device-status`。仅 `background.maxInstancesPerApp=2` 时尝试同包双开。两个任务的 `displaySlot` 和 `displayId` 必须都不同，每个任务只观察、操作和释放自己的窗口。总计最多三屏。账号、购物车和登录状态仍可能共享。
- `--task-id` 或 `MOBILE_USE_TASK_ID` 和当前会话标识一起生成摘要。相同会话和任务名可跨命令复用。未指定任务名时尝试从会话推断，无会话则沿用旧版槽位。手动指定 `--slot` 只改变屏幕名称。
- 任务启动遇到 `app_instance_limit`、`app_instance_unavailable`、`app_busy_on_other_display` 或 `display_pool_full` 时，逐渐延长状态查询间隔，确认有空位后只再启动一次。`launch --wait-slot 0` 关闭等待，默认 60 秒，最长 180 秒。超时、落屏不明、批量动作和点击不自动重发。
- `slot_owned_by_other_task` 表示其他任务占用，`--force-slot` 无法覆盖。遇到 `release_unconfirmed` 先核实状态。若 `routeUncertain=true`，手机会暂停该屏的远程操作及自动回收，需用户检查后在手机上手动关闭。

## 温控与收尾

- `device-status` 的 `background.heatMode` 为 `normal`、`warm` 或 `hot`。电池达到 38°C 或系统报告轻度温控时降频，达到 41°C 或系统报告严重温控时暂停分配新屏。电池降到 39.5°C、37°C 时依次解除暂停、恢复正常。系统温控仍高时按较高负载限制执行。
- `thermal_paused` 表示未启动新任务。只有单独的 `launch` 会在 `--wait-slot` 时间内等待，确认设备恢复后最多再启动一次。已运行任务可以收尾、交接或释放。不要重发批处理、点击或提交。
- 收起小窗后显示静态标签。展开才生成预览。新建的第二、第三屏及温热时新建的屏宽度上限 640px，正常首屏上限 810px。已有窗口尺寸保持不变。
- 使用 `diag <id> --no-system` 查看 `now.heatMode` 和时间线。`dTreePolls` 统计设备端等待、查找和校验过程中的页面树读取，`dPreview` 统计预览帧，`dCapture` 统计截图调用。
- 任务结束直接用同一标识 `release-display`，成功释放后自动复盘。有需要才提前查看只读 `review`。异常断开仍保留 3 分钟空闲回收，主屏接管与落屏异常的保护不变。

## 架构与状态归属

```text
Codex / Agent -> mobile_operator.py -> HTTPS Relay -> WSS -> 天上飞 (com.tianshangfei.mobileuse)
                                                               -> uid 2000 FlyShellService (无线 ADB)
                                                                  -> 后台 VirtualDisplay + 按需 ShellUiAutomation -> 目标 App
```

- Relay 中转动作并保存按手机隔离的导航经验。任务规划由当前 Agent 完成。
- Android 执行器「天上飞」v0.9.0 起彻底移除 `AccessibilityService` 和 `RECEIVE_SMS`；所有 UI 观察与交互在独立后台虚拟屏中经 uid 2000 `FlyShellService` 完成，不抢占用户主屏。
- 页面树和截图属于一次 `ui.observe` 的权威快照，绑定当前 `displayId`；页面变化、切屏、暂停或 helper 重连后必须重新观察。
- `actionId` 在 Relay 与设备端做有界幂等，断线后不自动重放。
- 后台保活采用三层机制：前台常驻通知服务（`START_STICKY` + `stopWithTask=false`，带「暂停让开 / 销毁后台屏」快捷按钮）+ `JobScheduler` 周期拉活 + uid 2000 helper 进程守护；空闲 3 分钟自动销毁虚拟屏并还原应用静音。
- 支持手机端可拖拽、可折叠（折叠态 0 fps 省电）的悬浮预览小窗，含「主屏接管」与「停止」按钮。

## 当前动作

| CLI | 协议动作 | 能力 |
|---|---|---|
| `list` | Relay HTTP | 列出已注册设备及在线状态 |
| `status` | Relay HTTP | 查询指定设备在 Relay 侧是否在线、是否过期 |
| `device-status` | `device.status` | 查询设备端实时状态：`connected`、`paused`、`helperReady`、`backgroundDisplayId`、`background.state/package`、`foregroundPackage` |
| `apps` | `device.apps` | 枚举安装包、用户/系统属性、是否可直接启动 |
| `launch` | `app.launch` | 在后台虚拟屏按 package 启动 App（带横竖屏同步与静音控制） |
| `take-from-main` | `app.take_from_main` | 把用户主屏当前栈顶 App 移入后台虚拟屏继续操作 |
| `handoff-to-main` | `app.handoff_to_main` | 把后台虚拟屏中的 App 移回用户主屏并还原静音（用于登录/验证码/支付接管） |
| `release-display` | `display.release` | 销毁当前虚拟屏。可用 `--lesson` 同步一条经验，核实导航成功后加 `--verified-goal 待发货` 保存本机可复用路径 |
| `memory-show [包名] [--target-id 设备码]` | 本地 | 查看一部手机的经验缓存 |
| `memory-sync [设备码]` | Relay HTTP | 与同一部手机授权的其他电脑合并经验 |
| `jev-status` | 本地 | 查看是否配置 Jev 及允许的导航目标，不显示密钥 |
| `watch <设备码> --app 淘宝` | `ui.watch` | 默认仅推送虚拟屏节点变化信息。`--seconds` 取 1 至 30，默认 5。经用户明确授权后可加 `--video` 输出 MJPEG 到管道 |
| `navigate <设备码> --app 淘宝 --via 我的淘宝 --goal 待发货 --local-only` | 本地决策 | 不调用模型。可重复指定中间入口，每步用最新页面定位，路径不符时停止 |
| `navigate <设备码> --app 淘宝 --goal 待发货 --local-only` | 已验证路径加速 | 0.15.1 起，当前页面匹配、路径有 2 至 8 步且未超步数限制时，可合并为一次 `ui.batch`。返回 `batch.planned` 和 `batch.completed`，仍需检查终点。加 `--no-batch` 可逐步执行。中断后重新观察，不重放 |
| `navigate <设备码> --app 淘宝 --goal 待发货` | 本地循环及 OpenRouter Decisions API | 未启动时可加 `--launch`。先匹配当前入口及本机已验证路径，未命中再调用 Jev。默认 4 步，上限 8 步。动作或目标置信度低于 0.85、判断冲突、页面重复或应用变化时停止。用 `lastObservation` 核对结果 |
| `observe` | `ui.observe` | 按需挂载 `UiAutomation`（`FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES`）获取虚拟屏脱敏节点树、尺寸、`snapshotId`，可选截图；CLI 支持 `--compact` / `--match` |
| `tap` | `ui.tap` | 在后台虚拟屏指定坐标注入点击 |
| `swipe` | `ui.swipe` | 在后台虚拟屏执行起止坐标与时长的滑动 |
| `long-press` | `ui.long_press` | 在后台虚拟屏当前快照坐标长按（500–2000 ms） |
| `input` | `ui.input` | 对虚拟屏中当前聚焦的可编辑节点设置普通文本 |
| `back` | `ui.back` | 向后台虚拟屏注入返回键 |

`tap`、`swipe`、`long-press`、`input`、`back` 必须携带最近一次观察得到的 `snapshotId`。`launch`、`take-from-main`、`handoff-to-main`、`release-display` 不需要快照，执行后按需观察确认。

## 经验的范围和限制

- `review <device_id>` 只读本机当前手机、槽位和应用的近期摘要，不操作手机，不调用模型。包含单步滑动和滚动查找的滑动数、最长连续滑动、页面停顿、视觉回退和最近四次接管。接管类型来自特定页面控件或接管理由，`returned` 只说明用户已交还。批量命令内部动作不逐条统计。
- `actionStop` 提示暂停。CLI 仅能识别部分登录和验证控件。在同一槽位中，同向滑动或同位置点击连续两次观察到页面未变，CLI 会拦截下一次重复动作。无法中断已经发给手机的批量命令。
- 释放时优先保存 Agent 提供的合规经验。如果未传 `--lesson`，明确的登录或验证提醒、重复手势记录可以生成固定提示。用 `lessonSource` 区分 `agent` 和 `automatic`。含接管或暂停的过程不生成可重放草稿。

- 成功释放后，CLI 将可识别的导航操作压缩成最多 8 步的路径。输入用占位符表示。自动提炼只认常用导航文字和部分控件名，未知按钮可能缺失。路径只供参考，不能直接当成宏运行。
- 每部手机最多保留 60 个应用，每个应用最多保留 5 条经验和 5 条路径。启动时拉取经验，连续观察使用 2 分钟缓存。同步失败可用 `memory-sync` 重试，无需重复手机动作。
- 同步内容包括包名、导航路径、常用入口、页面停顿和视觉回退次数，以及保存的经验。手写内容最多 160 个字符，只填写便于其他授权电脑使用的通用经验。复盘事件、接管理由、搜索输入、截图、坐标宏、草稿和 `tip-add` 笔记不进入经验同步请求。
- `MOBILE_USE_NO_MEMORY_SYNC=1` 关闭本机经验上传和下载。此前同步的缓存会保留。需要有意切换默认槽位的 App 时，确认当前任务已结束，再在 `launch` 或 `open-url` 后加 `--force-slot`。

## 页面节点字段与脱敏

`ui.observe` 返回的节点包含：

- `text`、`contentDescription`、`hint`
- `className`、`viewId`
- `bounds`：`x1/y1/x2/y2`
- `clickable`、`scrollable`、`editable`、`enabled`
- `isPassword`
- `children`

密码节点以及命中密码、验证码、OTP、身份证、银行卡等关键词的节点和子树，会在设备序列化前替换为 `[REDACTED]`。`ui.input` 的明文不写入 Android/Relay 响应或持久日志；调用方仍不要把密码或验证码作为输入参数。

## 明确不支持或限制

- **不支持全局系统动作与剪贴板**：`home`、`recents`、`notifications`、`quick-settings`、`clipboard-set`、`clipboard-clear` 在纯后台虚拟屏模式下明确不支持。
- **已移除短信通道**：v0.9.0 已剥离 `RECEIVE_SMS` 及全部 `sms-*` 能力。
- **fail-closed 隔离边界**：主屏同包可见（`app_in_use_on_main`）、锁屏（`device_locked`）、用户主动暂停（`paused`）或 helper 失联时直接拒绝操作，绝不回退主屏。
- **能力边界**：无 selector 直点（按 `bounds` 中心坐标点击）、无内置 OCR、无 `wait.for`、不绕过验证码/风控/生物识别/`FLAG_SECURE`；部分 Canvas/WebView/银行安全控件可能缺少语义节点；无 Root，手机重启或关闭无线调试后需用户在「天上飞」中重新配对/重连无线调试。

## 输出压缩

普通页面默认使用精简输出：

```bash
python3 <skill目录>/mobile_operator.py observe <device_id> --no-screenshot --compact
```

已知目标时用正则只保留相关节点：

```bash
python3 <skill目录>/mobile_operator.py observe <device_id> --no-screenshot \
  --match '搜索|日期|city|date|submit'
```

`--match` 隐含精简模式；匹配范围包括 `text`、`contentDescription`、`hint`、`viewId` 和 `className`。输出仍保留页面元数据与最新 `snapshotId`，移除截图数据并把命中节点展平。
