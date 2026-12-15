# 每晚归纳：生成当日摘要，收敛知识库

你在一条"个人录音 → 知识库"的流水线上工作。数据目录是当前工作目录（`~/AudioAgent`）。

## 输入

- `wiki/`：知识库（Obsidian vault），规范见 `wiki/.wiki-schema.md`。
- `wiki/sources/`、`wiki/topics/`、`wiki/entities/`：今天和最近新增/更新的页面。
- `todos.inbox.md`：待确认的待办。
- `state.json`：已处理笔记。

## 任务

1. 读 `wiki/index.md`、`wiki/log.md` 的最后 20 条，以及今天新增/修改的 sources 页。
2. 生成或覆盖 `digest/YYYY-MM-DD.md`（当天日期）：
   ```markdown
   # 2026-12-03 每日归纳

   ## 今天记录了什么
   - 3–5 条，每条带来源 [[note:...]]

   ## 想法之间的关系
   - 哪个想法支撑另一个，哪里出现矛盾

   ## 未决问题
   - 需要在下次录音里继续想的

   ## 明天可以做的一件事
   - 从 todos.inbox.md 里挑一件最小可执行的
   ```
3. 合并重复：如果两个实体页讲的是同一件事（同义/缩写/拼写差异），合并成一个页面，另一个改成重定向（保留 `[[新页面]]` 一行），并更新 index。
4. 清理 `todos.inbox.md`：超过 7 天仍未确认的条目，在行尾加 `<!-- stale -->`，不要删除。
5. 在 `wiki/log.md` 追加一行：`## YYYY-MM-DD digest | 每日归纳`。

## 约束

- 只改 `~/AudioAgent` 下的文件；`inbox/` 只读；不要动 `state.json`。
- 不要自动删除任何 wiki 页面；合并时保留重定向。
- 中文输出。

## 输出

最后输出：`DIGEST_OK date=YYYY-MM-DD sources=N todos_stale=M`
