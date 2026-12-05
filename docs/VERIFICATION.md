# WORK-945 Stage 1 验收证据

> 注:本文记录 Stage 1 历史候选。后续版本已按用户要求把空 allowlist 语义改为允许所有 App。

候选身份与 A1–A6 验收的可观察证据(无真机 UI,无 nmcore 构建)。

## 候选身份

| 项 | 值 |
|---|---|
| 新仓 | `/Users/wangtengyun/本地-desktop/mobile-use/`(本地 git,不推 remote) |
| server 源码 HEAD | 见 `git log --oneline`(checkpoint commit) |
| APK 绝对路径 | `android/app/build/outputs/apk/debug/app-debug.apk` |
| APK SHA-256 | `69aa8203ceecd6c876035d7aa992e41ac42159aa4cd5d9840d81c59ef17d9fe2` |
| signer | Android Debug cert(SHA-1 `249ff9a33abc541ae43fb382daeb54da63464a25`) |

## 工具链(本机自装,user 已授权)

| 项 | 版本 / 路径 |
|---|---|
| JDK | Temurin 17.0.20.1,`~/.cache/tianshangfei-toolchain/jdk/Contents/Home` |
| Gradle | 8.7,`~/.cache/tianshangfei-toolchain/gradle/gradle-8.7`;wrapper `android/gradlew` |
| Android SDK | `~/Library/Android/sdk`(platforms-34、build-tools 34.0.0、platform-tools) |
| Python | 3.14.6(venv `mobile-use/.venv`) |

## A1 APK 可编译 — PASS

`./android/build-apk.sh` → `BUILD SUCCESSFUL`,产出 debug `.apk`(3.4MB)。SHA-256 见上。

## A2 APK 结构合法 — PASS

- `apksigner verify --print-certs`:exit 0,Signer #1 = `C=US, O=Android, CN=Android Debug`。
- `aapt dump badging`:package `com.tianshangfei.mobileuse` versionName 0.1.0;`sdkVersion:30`(minSdk)、`targetSdkVersion:34`、`compileSdkVersion:34`;launchable-activity `com.tianshangfei.mobileuse.MainActivity`。

## A3 (强化)emulator 安装 — PASS

emulator(`system-images;android-34;google_apis;arm64-v8a` + AVD `tianshangfei_test`)验证:

- `adb install -r app-debug.apk` → `Success`。
- `am start -n com.tianshangfei.mobileuse/.MainActivity` → 前台 `ACTIVITY com.tianshangfei.mobileuse/.MainActivity pid=2919`。
- `pm list packages` 含 `com.tianshangfei.mobileuse`;`dumpsys package` 确认无障碍服务 `com.tianshangfei.mobileuse/.MobileAccessibilityService` 已注册(BIND_ACCESSIBILITY_SERVICE + AccessibilityService action)。

(A3 只验安装+启动到无障碍授权入口,不判 UI 行为,符合契约口径。)

## A4 Relay 可部署 — PASS

- `/healthz` → `{"status":"ok"}`(pytest `test_health`)。
- `POST /api/mobile/devices/register` 返回 `device_key`;`GET /api/mobile/targets` 列出设备。
- 匿名设备 `GET /ws/mobile/target?id=dev-ws-1` → `{"type":"registered","device_key":...}`(pytest `test_anonymous_ws_registers`)。
- 在线设备 `POST /api/mobile/dispatch` 动作往返 `{"status":"ok","result":...}`(pytest `test_dispatch_roundtrip_via_http`)。

## A5 CLI 通 — PASS

端到端(真实 uvicorn Relay + mock 设备 WSS + CLI 子进程)验证 status/observe/tap/back/input 往返,`pytest server/tests/test_e2e.py`。`ui.input` 明文 `super-secret-123` 不出现在 CLI 输出。

## A6 安全门 — PASS

- **allowlist 默认拒绝**:`PackageAllowlist()` 空集合 `isAllowed` 恒 false;解析逗号分隔白名单(pytest `PackageAllowlistTest`/JVM 同).
- **脱敏**:`Redaction.redactTree` 对 `isPassword` 节点及命中"密码/验证码/OTP"关键词节点的 text/contentDescription/hint 及其子树置 `[REDACTED]`,保留 bounds/viewId(pytest `RedactionTest`/JVM 同).
- **幂等**:`IdempotencyStore`(LRU)/Relay `_idempotency` 双层 actionId 缓存,重放返回原结果不重执行(pytest `IdempotencyStoreTest`、`test_dispatch_idempotent`).
- **FLAG_SECURE**:`ScreenshotProvider` 内存截图,`ScreenshotResult` 无像素/安全窗口错误码 → `FlagSecure` 明确失败,不落盘。
- **输入不入日志**:`ui.input` 明文本不进入 Relay/CLI/Android 日志(走查 + e2e 断言)。

## 修复记录

| 轮 | 问题 | 修复 |
|---|---|---|
| 1 | `companion object` 重复 + `ScreenshotResult.getBitmap()` 不存在(实为 `getHardwareBuffer`) + nullable 处理 | 合并 companion;统一 HardwareBuffer 截图;`?: ""` |
| 2 | `ActionValidator` `optString(key,null)` 类型 warning(潜在 NPE) | 改 `optString(key,"")` + `has()` 判空 |
