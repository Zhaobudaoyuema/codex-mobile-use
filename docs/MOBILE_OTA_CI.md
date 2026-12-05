# 天上飞：GitHub Actions 正式 OTA
现有 Build APK 不改，master 的日常构建不更新中转。两条新增流程均为 workflow_dispatch，Agent 可用 GitHub CLI/API 触发，不需要用户点按钮。release 分支只记录已验收的上线提交，候选 APK 不放进 Git 分支，也不会重新编译。

## 一次性配置（没有配置不会发布）
- GitHub 环境 `mobile-ota-build`、`mobile-ota-production` 都限制为 master，仅给受信的仓库维护者使用。不能让外部 PR 运行这些流程。
- 构建使用单独的环境 Secret `MOBILE_OTA_SIGNING_KEYSTORE_B64`，提供与现有生产 APK 相同的签名密钥，脚本核对证书。不复用或覆盖日常 Build APK 的密钥配置。为 build 环境配置 `MOBILE_OTA_UPDATE_URL`（当前线上 HTTPS 清单）、`MOBILE_OTA_RELAY_URL`（在用的 WSS 地址）、`MOBILE_OTA_DEVICE_SECRET`（中转设备接入凭证）和需要兼容旧客户端时的 `MOBILE_OTA_LEGACY_OPERATOR_PUBKEY`。这些值不提交到仓库。设备凭证不可用于公开测试 APK；正式包沿用现有中转下载入口，GitHub 产物只有密文。
- 在中转服务器安装 age 与 Android build-tools（aapt、apksigner 和所需 Java）。配置一对专用于此用途的 age 密钥，私钥只留在服务器，公钥存 build 环境变量 `MOBILE_OTA_AGE_RECIPIENT`。
- 服务器用专用无 sudo 用户，SSH 公钥启用 `restrict,command="...receive.py ..."` 强制命令，不授予通用 shell、服务器管理密码或 root 凭证。脚本和解释器路径由 root 管理；账号只需对 OTA 文件目录有写权限。配置 production 环境的 `MOBILE_OTA_SSH_HOST`、`MOBILE_OTA_SSH_USER`、`MOBILE_OTA_SSH_KEY` 和从已信任服务器核对的 `MOBILE_OTA_SSH_KNOWN_HOSTS`，不要用未经验证的主机公钥。
- Receiver 参数：`--updates` 指现有 updates 目录，`--public-base` 指现有 HTTPS updates 路径（不含 latest.json），`--identity` 指服务器专用 age 私钥，`--tools` 指 Android build-tools 目录。可先用独立 staging 目录/入口验证，不改生产清单。

## Agent 发版流程
1. 根据用户说的功能找到已验证提交，确认已在 master，且包含的变更都可发布；不把“最新版”当成默认选择。
2. `gh workflow run mobile-ota-build.yml --ref master -f source_sha=<完整提交 SHA>`。记录本次 run ID、版本号和 SHA-256，等待测试、签名检查和加密产物上传全部通过。
3. 用户明确允许上线后，`gh workflow run mobile-ota-publish.yml --ref master -f source_sha=<同一提交 SHA> -f candidate_run_id=<上一步成功的 run ID> -f mode=publish`。不要用别的 run 或重新编译。加密产物 14 日后过期，过期后需重新准备、验收。
4. 演练使用 `mode=verify`，接收端解密并验证签名，不修改清单、文件或分支，默认即为演练。正式发布时，Receiver 独立解密、检查包名和签名证书、比对提交与哈希，拒绝降级或同版不同包；先验证公开下载的 APK 哈希，再原子替换清单。确认公网清单成功后更新 release 分支，Agent 报告具体版本。
5. 手机仍在 App 内检查并由 Android 确认安装。此次没有改成后台静默安装。

公开校验或 Git 引用更新失败时，先重新核对线上清单是否已切换，不能盲发其他包。同一候选包可安全重试。发布回退优先修复并重新发一个更高 versionCode，绝不把降级包直接推给手机。
