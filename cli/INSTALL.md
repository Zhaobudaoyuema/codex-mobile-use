# 安装 Nami Mobile Use Skill

1. 将整个 `nami-mobile-use` 文件夹放入 Agent 的 skills 目录：
   - Codex：`~/.codex/skills/nami-mobile-use`
   - Claude Code：`~/.claude/skills/nami-mobile-use`
2. 复制 `operator.env.example` 到 `~/.config/nami-mobile-use/operator.env`。
3. 向服务管理员获取 Operator Token，替换文件中的占位符。
4. 运行以下命令确认能看到手机：

```bash
python ~/.codex/skills/nami-mobile-use/mobile_operator.py list
```

手机端首页显示的设备码就是 Skill 命令使用的 `device_id`。
