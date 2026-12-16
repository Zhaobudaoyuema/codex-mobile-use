# 安装 天上飞 Skill

1. 将整个 `mobile-use` 文件夹放入 Agent 的 skills 目录：
   - Codex：`~/.codex/skills/mobile-use`
   - Claude Code：`~/.claude/skills/mobile-use`
2. 复制 `operator.env.example` 到 `~/.config/mobile-use/operator.env`。
3. 向服务管理员获取 Operator Token，替换文件中的占位符。
4. 运行以下命令确认能看到手机：

```bash
python ~/.codex/skills/mobile-use/mobile_operator.py list
```

手机端首页显示的设备码就是 Skill 命令使用的 `device_id`。

手动安装时请保留同目录的 `mobile_stream.py`，只依赖 Python 标准库。页面变化通知和可选视频流需要新版 Relay、已配对客户端和天上飞 0.15.0 及以上。旧版手机仍可使用普通导航。

## 可选的 Jev 导航

使用 [OpenRouter Decisions API](https://openrouter.ai/docs/guides/features/decisions)。推荐为天上飞创建有总额度限制的专用密钥。每台使用它的电脑单独配置，保存在仓库外的 `~/.config/mobile-use/openrouter.key`（仅密钥一行，macOS/Linux 权限 `0600`），也可由密钥管理器提供 `MOBILE_USE_OPENROUTER_API_KEY`。不要把密钥写进命令参数、Skill 目录、聊天或 Relay。设置 `MOBILE_USE_NO_JEV=1` 可关闭。

运行 `python3 mobile_operator.py jev-status` 检查本地配置和可选目标。此命令不验证余额，也不调用模型。只有明确调用 `navigate` 时才可能付费。未配置的电脑可使用 `navigate --local-only`。
