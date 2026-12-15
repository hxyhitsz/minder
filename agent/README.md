# 整理流水线（可选：Mac / 常开节点方案）

手机录音 → 转录 → `~/AudioAgent/inbox/*.md` → 定时整理 → `~/AudioAgent/wiki/`

| 路径 | 作用 |
|---|---|
| `prompts/triage.md` | 消化 inbox 里未处理的笔记 |
| `prompts/consolidate.md` | 每晚归纳：digest、合并重复、标记过期待办 |
| `run_triage.sh` / `run_consolidate.sh` | 手动或 launchd 运行（带锁 + 日志） |

触发方式：
- **DSH 定时任务**（推荐，用 web 会话凭据，无需 API key）
- **launchd + `dsh --profile headless`**（适合常开节点，需要 `DEEPSEEK_API_KEY`）

数据目录：`~/AudioAgent/`（inbox / wiki / todos.inbox.md / digest / state.json / logs）。
