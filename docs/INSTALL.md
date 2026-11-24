# 安装 / 授权 / 连接 / 调试

本文面向日后真机侧载 + 无障碍授权 + 连 Relay 的实际操作(用户自装,非本轮自动化验收项)。

## 1. 构建 APK

```bash
cd android && ./build-apk.sh
# 产物:app/build/outputs/apk/debug/app-debug.apk
```

要求本机 JDK17 + Android SDK(platforms-34、build-tools 34.0.0、platform-tools)+ Gradle 8.7。
工具链默认读取 `~/.cache/nami-toolchain` 与 `~/Library/Android/sdk`,可用 `JAVA_HOME` / `ANDROID_HOME` / `GRADLE` 覆盖。

签名(debug 包自带 debug 签名):

```bash
apksigner verify --print-certs app/build/outputs/apk/debug/app-debug.apk
aapt dump badging app/build/outputs/apk/debug/app-debug.apk
```

## 2. 部署 Relay

```bash
cd server && pip install -r requirements.txt
uvicorn server.main:app --host 0.0.0.0 --port 8788
# 生产可加操作者鉴权:
NAMI_MOBILE_OPERATOR_TOKEN=<secret> uvicorn server.main:app --host 0.0.0.0 --port 8788
```

验证:

```bash
curl http://<relay-host>:8788/healthz   # {"status":"ok"}
curl http://<relay-host>:8788/api/mobile/targets   # {"targets":[...]}
```

## 3. 侧载 APK 到手机

- 开启「未知来源应用安装」。
- `adb install app-debug.apk`,或把 APK 传到手机点安装。
- 打开 App,点「开启无障碍服务」,在系统无障碍设置里开启「Nami Mobile Use」。

## 4. 连接 Relay(手机主动连)

当前交付 APK 默认连接已部署的公网 WSS Relay。Relay 地址仍可通过 `nami_mobile_use` SharedPreferences 的 `relay_url` 覆盖；后续应在 App UI 中提供该配置项。

```bash
adb shell am start -n com.nami.mobileuse/.MainActivity
# 连接信息:
adb shell run-as com.nami.mobileuse   # debug 包可查看 shared_prefs/nami_mobile_use.xml
```

连接成功后,App 首页显示「Relay:已连接」;Relay 端 `GET /api/mobile/targets/<device_id>` 返回 `"online": true`。

## 5. 配置 allowlist

allowlist 存 `shared_prefs/nami_mobile_use.xml` 的 `allowlist` 键,逗号分隔包名:

```text
com.android.settings,com.tencent.mm
```

未配置或留空时允许所有非空 package。如果配置了包名,则只允许精确匹配的 App。

## 6. CLI 操作闭环

```bash
# 枚举/启动应用
python cli/mobile_operator.py apps <device_id>
python cli/mobile_operator.py launch <device_id> com.tencent.mm

# observe → 拿 snapshotId
python cli/mobile_operator.py --base-url http://<relay-host>:8788 observe <device_id>
python cli/mobile_operator.py observe <device_id> --no-screenshot

# 用节点 bounds 中心坐标 tap(必须带最近 snapshotId)
python cli/mobile_operator.py --base-url http://<relay-host>:8788 tap <device_id> <x> <y> --snapshot-id <snap>

# 滑动 / 返回 / 输入
python cli/mobile_operator.py swipe <device_id> <sx> <sy> <ex> <ey> --snapshot-id <snap>
python cli/mobile_operator.py back <device_id> --snapshot-id <snap>
python cli/mobile_operator.py input <device_id> "文本" --snapshot-id <snap>
```

## 7. 调试与日志

- Relay 运行日志不含输入明文与节点明文(脱敏后)。
- Android 端 `adb logcat` 不打印 `ui.input` 的 text。
- 遇到 `stale_ref`:重新 `observe` 再动作。
- 遇到 `flag_secure`:该页面(如支付/登录安全键盘)禁止截屏,属预期,不支持自动化。
- 遇到 `accessibility_disabled`:手机端无障碍未开启。

## 8. App 内覆盖升级

v0.3.0 起首页提供「检查更新」:

1. 从 ClawSocial Relay 读取 `updates/latest.json`;
2. 仅接受更高的 `versionCode` 和 HTTPS APK URL;
3. 下载到 App 缓存,校验 SHA-256、`com.nami.mobileuse` 包名和当前签名证书;
4. 首次需在系统页面允许 Nami Mobile Use 安装未知应用;
5. 在系统安装器点击「更新」,保留 App 数据和 deviceId。

非 Root 普通 App 无法绕过系统安装确认。后续发布必须继续使用相同签名证书,并递增 `versionCode`。

## 9. 主动连接与断开 Relay

v0.4.0 起可在 App 首页点击「断开 Relay」主动离线。该选择会持久化，重开 App 或无障碍服务后也不会自行连接；点击「连接 Relay」后立即恢复连接，并重新启用普通断线自动重连。

## 10. 可选后台虚拟屏与手机内无线调试（0.8.0）

后台模式不是普通侧载后自动获得的能力：除无障碍外，还需要用户在首页显式允许后台，并在「无线调试设置 / 连接」中主动开始配对。正常流程不需要电脑或电脑 ADB。

1. 在系统开发者选项中手动开启「USB 调试」和「无线调试」。USB 调试是授权开关，不要求插线。
2. 在天上飞首页允许后台，进入「无线调试设置 / 连接」。Android 13+ 开始配对时允许通知。
3. 点「开始配对 / 重试」，返回系统无线调试并打开「使用配对码配对」窗口；不要切走或关闭该窗口。
4. 在天上飞高优先级通知的输入框填写六位码。也可分屏后手填配对窗口显示的**配对端口**和六位码。配对码只用于本次内存交换，不保存、不写日志。
5. 配对成功后，App 自动发现本机 `_adb-tls-connect._tcp` 连接端口并启动 helper。若发现失败，在无线调试首页查看「IP 地址和端口」，只把其中的端口填到「连接端口」，不要误填旧配对端口。
6. 保持「允许后台时自动连接」，退出设置页后 helper 仍独立运行。使用 `device-status` 确认 `helperReady=true` 后再下发 `--background` 命令。

App 只连接 `127.0.0.1`，mDNS 结果必须属于本机网卡；不会向局域网其它手机尝试配对码。配对身份由 Android Keystore 包裹保存，连接失败不会自动换钥匙。通知有「停止配对」；解除配对会删除本 App 身份和端口缓存并关闭 helper，系统「已配对的设备」记录需在系统设置另行撤销。

手机重启或关闭无线调试后，需用户手动重新开启无线调试，再由 App 自动连接。暂停 Relay、停用后台或解除配对会取消重试、撤销待交接 nonce 并关闭 helper。关闭自动连接只撤销待启动任务和交接，默认保留已经运行的 helper；旧 generation 不能接入新 helper。原电脑脚本 `python3 cli/start_background_helper.py --serial <adb_serial>` 仅作诊断兜底，使用它时仍需保持终端并在 Ctrl+C 后关闭 helper。

完整命令、权限对照、风险及真机验收项见 [BACKGROUND.md](BACKGROUND.md)。代码构建和 JVM 测试不等于红米/HyperOS 配对、ADB 断流独立存活或后台无抢占已经验证。

## 11. 首页授权引导与设备码

首页会显示可复制的 `deviceId`，并通过一个「开始授权」入口完成必要设置；其他设置默认收起：

- 无障碍服务：核心操作能力，必须开启。
- 后台运行/电池优化：建议设为不限制，避免切换 App 后 Relay 离线。
- 安装未知应用：只在 App 内覆盖升级时需要，日常操作无需开启。

v0.5.6 的授权流程如下：

1. 点击「开始授权」，阅读提示后点击「继续」。
2. App 会优先直达 Nami Mobile Use 的无障碍详情；不支持直达的系统会退回无障碍服务列表。
3. 打开「使用服务」并确认系统警告，然后返回 App。

系统要求这些操作由用户亲自确认，普通 App 无法静默开启无障碍。如果系统拒绝，不要开启短信等与 Nami 无关的权限。版本号和「检查更新」常驻首页底部。
