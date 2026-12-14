## 变更摘要 / Summary

<!-- 用 1~3 句话说明本次 PR 解决了什么问题或新增了什么能力 -->

- 关联 Issue / 提案（如有）：`#`

## 变更类型 / Type of Change

- [ ] Bug 修复 (`fix`)
- [ ] 新能力 / 改进 (`feat`)
- [ ] KubeJS 调用网关改进 (`compat`)
- [ ] 本地化 / 文档更新 (`docs` / `i18n`)
- [ ] 重构 / 工程门禁 (`refactor` / `chore`)

## 新增职责或扩展契约时填写 / Scope review

其余变更可删本节。已有讨论可直接链接。[判断依据](https://github.com/TIR-System/Epiphy-Components/blob/main/docs/engineering-lifecycle-proposal.md#产品边界与开发过程)

- 谁通过什么入口完成任务？为什么归 Epiphy？本次明确排除什么？
- 现有支撑缺什么？新增哪些依赖和维护责任？不安装该模块会怎样？
- 什么结果会推翻方案？说明原型结论、真实入口验证和未测风险。涉及资源上限时附压力与恢复结果。

## 提交前自检 / Checklist

- [ ] 若改变设计决定、验证结论或后续计划，已核对接手者仅凭仓库就能找到依据、限制和下一步。

- [ ] 已阅读 [`CONTRIBUTING.md`](https://github.com/TIR-System/Epiphy-Components/blob/main/CONTRIBUTING.md)，确认大改动已提前通过 Issue 对齐
- [ ] 本地已通过 `./gradlew check build`（含宪章守卫、双端字节码隔离与模块耦合门禁）
- [ ] 面向玩家的文案已同步更新对应模块的 `zh_cn.json` 与 `en_us.json`（如适用）
- [ ] 若调整或替换了既有公开行为，已在 [`docs/migration-ledger.md`](https://github.com/TIR-System/Epiphy-Components/blob/main/docs/migration-ledger.md) 登记（如适用）
- [ ] 本次提交的源代码与文档遵循仓库 [`LICENSE.md`](https://github.com/TIR-System/Epiphy-Components/blob/main/LICENSE.md) 与 [`LICENSE-ECO-MC.md`](https://github.com/TIR-System/Epiphy-Components/blob/main/LICENSE-ECO-MC.md)（`RAL-1.6 WITH RAL-ECO-MC-1.0`）协议

## 美术资源授权声明 / Art Asset Licensing (如本次 PR 包含贴图、图标、模型、音频等美术资源请勾选其一；合并后署名将单列于「美术贡献者」栏)

- [ ] 本次 PR 不包含美术资源 (`No art assets included`)
- [ ] **默认授权**：保留个人署名与著作权，在项目生命周期内不可撤销地授权本项目及合规 Fork 在 RAL-1.6 第 3.2 条两类受限边界内使用；超出受限边界的**另行书面授权须直接联系我本人**
- [ ] **可选宽授权**：我明示仅保留署名权（或更大程度放弃权利），超出受限边界情形的**另行书面授权管理权转交项目组统一处理**
