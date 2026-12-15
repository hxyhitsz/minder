# 每次运行：把收件箱里的新录音整理进知识库

你在一条"个人录音 → 知识库"的整理流水线上工作。数据目录是当前工作目录（`~/AudioAgent`）。

## 输入

- `inbox/*.md`：原始语音笔记（只读，**绝对不要修改**），front-matter 有 `id / created / duration_s / lang`。
- `state.json`：已处理过的 note id 列表，形如 `{"processed": ["20261203_183639"]}`。不存在就当作空。
- 知识库：`wiki/`（Obsidian vault），规范见 `wiki/.wiki-schema.md` 和 `wiki/purpose.md`。

## 任务

1. 列出 `inbox/*.md`，跳过 `state.json` 里已有的 id；**没有新笔记就直接结束**，只输出 `NO_NEW_NOTES`。
2. 对每条新笔记，按 llm-wiki 的方法论消化：
   - 先读 `wiki/.wiki-schema.md`、`wiki/purpose.md`、`wiki/index.md`，了解现有结构和研究方向。
   - 生成素材摘要页 `wiki/sources/YYYYMMDD-短标题.md`，包含：一句话摘要、核心观点、关键概念、与其他素材的关联。
   - 对关键概念更新或创建 `wiki/entities/*.md`、`wiki/topics/*.md`，用 `[[双链]]` 互相链接。
   - 在素材页和实体页里保留回链：`[[note:20261203_183639]]`（这是回到原录音的锚点）。
   - 更新 `wiki/index.md`（对应分类 + 计数）和 `wiki/log.md`（`## YYYY-MM-DD ingest | 标题`）。
3. 抽取待办，**只追加到 `todos.inbox.md`**（不要写 `todos.md`，也不要把待办当成事实写进 wiki 正文）：
   ```markdown
   - [ ] 给产品团队发会议纪要  <!-- src: 20261203_183639@00:12 -->
   ```
4. 抽取"决策 / 人物 / 项目 / 开放问题"时，如果信息不足，宁可不写，不要编造。
5. 全部处理完后，把本次处理过的 id **追加**到 `state.json` 的 `processed` 数组（保留原有内容）。

## 约束

- 只允许修改 `~/AudioAgent` 下的文件；`inbox/` 只读。
- 中文输出；文件路径、wikilink 保持英文/数字约定（沿用已有页面命名）。
- 待办不要自动完成、不要删除已有条目。
- 一次运行处理不完时，优先处理更早的笔记，剩余的留给下次（**没处理完的不要写进 state.json**）。

## 输出

最后输出一行机器可读摘要：

`TRIAGE_OK notes=2 pages_new=3 pages_updated=4 todos=5`
或 `NO_NEW_NOTES`。
