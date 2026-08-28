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
