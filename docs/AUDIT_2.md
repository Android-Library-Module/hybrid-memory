# 二轮审计：CI 编译 + JVM 单测 + 代码阅读

> 审计日期：2026-12-11。全部验证在 GitHub Actions 上执行（`ubuntu-latest` + JDK 17 + SDK 35 + Gradle 8.11.1），
> 本地不做编译（无 Android SDK，且工作区约定「有 Token 一律走 Actions」）。

## 1. 验证矩阵

| 项 | 命令 | 结果 |
|---|---|---|
| Debug/Release 编译 | `:memory-core:assembleDebug/Release`、`:memory-adk:assembleDebug/Release` | 4 个 AAR |
| JVM 单测 | `:memory-core:testDebugUnitTest` | **26 用例全绿** |
| Lint | `:memory-core:lintDebug`、`:memory-adk:lintDebug` | 通过 |

单测覆盖：衰减曲线（半衰期/访问强化/保底/淘汰）、打包器（预算/条数/降级）、蒸馏器（噪声/自证/验证门）、
纯函数（LIKE 转义、namespace 隔离、token 估算）。

## 2. 真问题（已修，并有测试兜住）

### 2.1 L1 索引与按需召回「虚报条数」

`ContextPacker.indexDigest` 用 `facts.size` 写 header，但循环命中 `maxChars` 就 break；
`packOnDemand` 同理会说「8 hits」却只给 3 条。Agent 读到的是错误的条目数。
→ 改为先收集行、再用**实际条数**拼 header；`ContextPackerTest` 用截断场景锁死。

### 2.2 ADK 适配层丢弃工具事件（影响最大）

`Session.toInteractions` / `toTrajectory` 只取 `Part.text()`。ADK 的 `functionCall` / `functionResponse`
事件没有 text，被 `mapNotNull` 整条丢掉，后果三连：

1. L4 事件日志里看不到工具步骤，「可回放」不成立；
2. `TrajectoryStep` 永远没有 `Role.TOOL`，验证门的 `hasExecutionEvidence` 恒假；
3. 于是「无执行，无记忆」变成「**永远无记忆**」——除非宿主手工传 `verified = true`。

→ 新增 `Event.flattenText()`（把 tool_call/tool_result 合成可回放文本）与 `Event.carriesToolExecution()`，
两个 mapper 都改用它；带 functionResponse 的事件直接标 `Role.TOOL` + `succeeded = true`，
宿主传的 `toolEvidenceIds` 仍然优先。

### 2.3 验证门的魔法数字与默认置信度相同

`confidence >= 0.8` 与 PREFERENCE/CONSTRAINT/DECISION 的默认置信度 0.80 相等，
`requireValidation` 对这三类恒为真——配置注释说的「显式 cue 或重复 ≥2 次」只对 SOP/PROFILE 生效。
→ 不改行为（单次主动陈述的偏好应当被记住），把常量显式命名 `SELF_VALIDATING_CONFIDENCE`、
注释写清真实语义，并用测试固定：偏好一次即落库、SOP 单次不落、SOP 两次落。

## 3. 疑点（未改，需真机/产品决策）

| # | 位置 | 问题 | 影响 |
|---|---|---|---|
| 1 | `RecallPipeline.recall` | 命中强化只写 Room，不更新 AppSearch 文档 score 与 L1 digest 缓存 | 索引分数与常驻摘要会偏旧（压缩时才刷新）；换来「每次召回不重算 embedding」 |
| 2 | `CompactionEngine.enforceFactLimit` | CONSTRAINT/SKILL 受保护，超额时无法压到 `maxFactsPerUser` | 硬上限是尽力而为，极端场景会超 |
| 3 | `AppSearchIndex.ensureSchema` | schema 演进（首次启用 embedding 属性）时两次 `setSchemaAsync` 都可能抛错且被 `runCatching` 吞掉 | 语义检索会静默永久降级到词法；需要 `setForceOverride` 或版本化重建索引 |
| 4 | `RecallPipeline` | 从不召回 `episodes` 摘要（DB 与 `loadEpisode` 都有） | L4 摘要只能手工取，长会话的「结论」进不了上下文 |
| 5 | `CompactionEngine.findSimilar` | Jaccard ≥0.82 即复用旧 key，不看主语 | 「我讨厌深色模式」可能并进「我喜欢深色模式」这一行，靠 revision 记录 |
| 6 | `HeuristicFactExtractor` | SOP 门槛 `text.length > 16` | 16 字以内的短流程句永远不会成为 SOP（本次单测第一版就踩到了） |
| 7 | `Room` 迁移 | `fallbackToDestructiveMigration` + `exportSchema = false` | 升级即清库，README 已注明发布前必须提供 Migration |

## 4. 结论

编译、单测、lint 三关在 Actions 上全绿；本轮修掉 3 个真实缺陷（其中 ADK 工具事件丢失会让学习管线整体失效），
其余 7 条按「需要真机验证 / 属于产品取舍」列在疑点里，没有为了好看去动。