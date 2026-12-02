---
name: _self-learn
description: 将已验证成功的多步操作经验沉淀或更新为可复用的 SKILL.md 并通过 Git 存档。在完成复杂多步任务（如操作某个安卓 App 或排障）且验证成功后触发。
---

## 执行步骤
1. **检查去重**：先列出 `~/.config/opencode/skills/` 下现有目录。若已有对应 App 或同类任务的 Skill，直接编辑更新它；否则新建小写短横线命名的目录（如 `jd-daily-checkin`）。
2. **编写精简 `SKILL.md`（严格 ≤ 60 行）**，必须包含 YAML frontmatter 与 3 个小节：
   ```markdown
   ---
   name: <skill-name>
   description: <一句话说明做什么，以及何时触发>
   ---
   ## 目标信息
   - 包名 / 工具 / 关键路径（不含敏感信息）

   ## 已验证步骤
   1. ...
   2. ...
   3. （若涉及 android_screen，最后一步固定为 `android_screen(action="sleep")`）

   ## 避坑记录
   - 记录实际踩过的坑、弹窗处理方式、视觉定位特征（不写死易失效的绝对像素坐标）
   ```
3. **脱敏自检**：确认文件中不含任何密码、API Key、验证码、Token 或个人隐私。
4. **Git 存档**：执行以下命令保存版本快照：
   ```bash
   git -C ~/.config/opencode/skills add -A && \
   git -C ~/.config/opencode/skills commit -m "learn: <skill-name>"
   ```
5. 在给用户的最终回复末尾加上：`📚 已沉淀技能：<skill-name>`。
