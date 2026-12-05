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
