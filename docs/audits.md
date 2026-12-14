# Epiphy 审计与复核归档索引

<a id="audit-archive-index"></a>

仓库的共享审计与阶段复核报告按实际发生日期独立建档为 `docs/audit-YYYY-MM-DD.md`，不把某一次历史审计文件名固定为永久追加槽位。日常每次修改工作树或暂存提交后的操作留档保存在 Git 私有目录 `epiphy-audit/`（由 [`tools/EpiphyCommitGate.java`](../tools/EpiphyCommitGate.java) 生成与校验）。

## 共享审计文档固定头部格式

每份 `docs/audit-YYYY-MM-DD.md` 标题下方须写明五项溯源头：

```text
YYYY-MM-DD · <branch> · <base-commit> · <mod_version> · <工具宿主 / 模型或执行者身份>
```

保持历史观察作为基线，后续跨日复核与修复验收在对应日期的记录或索引中关联原编号，不涂改当时的原始观察结论。

## 归档目录

| 日期 | 文档 | 基线与执行者 | 范围与编号 |
| :--- | :--- | :--- | :--- |
| `2026-12-13` | [audit-2026-12-13.md](audit-2026-12-13.md) | `main` · `a49c593` / `5523f5d` / `b72b43e` · `OpenAI Codex（GPT-6）` | 初始用户体验与防御性安全静态审计（`P1-01..06`、`F01..05`、`U01..04`、`S01..04`、`D01..09`、`E01..03`）及生命周期/验证优先初始复核（`LC01..11`、`R01..05`） |
| `2026-12-14` | [audit-2026-12-14.md](audit-2026-12-14.md) | `main` · `b72b43e` (+ worktree) · `Google Antigravity / Antigravity Agent` | 门禁去字面化、只追加多角色留档、`WORKTREE`/`STAGED` 隔离、`stdio` 锁步防并发篡改、全作用域与默认 `.git/hooks` 保护及归档索引可达性核验；`R01..R03`/`R06..R12`（含动画与物理时钟域隔离、EOM `bindCombinators` 线性/零查找绑定与突变判别）审查及修复 |
| `2026-12-15` | [audit-2026-12-15.md](audit-2026-12-15.md) | `main` · `b72b43e` (+ worktree) · `OpenAI Codex / GPT-6` | R13–R20 草稿版本、时钟来源、分配测量与快照复用 |
