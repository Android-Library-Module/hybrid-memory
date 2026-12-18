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
| 3 | ~~`AppSearchIndex.ensureSchema`~~ | ~~schema 演进时两次 `setSchemaAsync` 都失败且被吞掉~~ → **已修**：三级兜底（目标 schema → 纯文本 → `setForceOverride`），并置 `requiresRebuild` 由上层回灌 | 语义检索不再静默永久降级 |
| 4 | ~~`RecallPipeline`~~ | ~~从不召回 `episodes` 摘要~~ → **已修**：`RecallBundle.episodes` + `packArchive`，预算 1/4、最多 2 条，按 query LIKE 或最近摘要 | 长会话结论可以进上下文 |
| 5 | `CompactionEngine.findSimilar` | Jaccard ≥0.82 即复用旧 key，不看主语 | 「我讨厌深色模式」可能并进「我喜欢深色模式」这一行，靠 revision 记录 |
| 6 | `HeuristicFactExtractor` | SOP 门槛 `text.length > 16` | 16 字以内的短流程句永远不会成为 SOP（本次单测第一版就踩到了） |
| 7 | `Room` 迁移 | `fallbackToDestructiveMigration` + `exportSchema = false` | 升级即清库，README 已注明发布前必须提供 Migration |

## 4. 结论

编译、单测、lint 三关在 Actions 上全绿；本轮修掉 3 个真实缺陷（其中 ADK 工具事件丢失会让学习管线整体失效），
其余 7 条按「需要真机验证 / 属于产品取舍」列在疑点里，没有为了好看去动。
## 5. 追加修复（同轮）

### 5.1 索引 schema 演进不再静默死亡

`ensureSchema` 改为三段式：目标 schema（带 embedding）→ 纯文本 schema → `setForceOverride(true)`。
最后一步会清掉与旧 schema 不兼容的文档，所以置 `requiresRebuild`；`RecallPipeline` 在下一次 recall 时
用 Room 全量事实回灌索引并清标记（Room 始终是真源）。这样「升版本导致语义检索永久降级」的最坏情况
变成「一次 recall 的额外写入」。

### 5.2 L4 摘要进入召回

`RecallBundle` 新增 `episodes`；`ContextPacker.packArchive` 负责按预算渲染（单条裁到 200 字），
`combine(working, archive, onDemand, budget)` 的丢弃顺序是 **工作记忆 → 摘要 → 按需事实**，
保证极端预算下先丢背景、绝不丢命中的事实。`RetrievalConfig.archiveEpisodeCount`（默认 2，0 = 关闭）可调。

新增 3 个单测覆盖：摘要条数与 header 一致、超长摘要截断、超预算丢弃顺序。

## 6. 插桩验证（模拟器，API 34）

`.github/workflows/instrumented.yml`（仅 `workflow_dispatch`）跑 `:memory-core:connectedDebugAndroidTest`，
4 个用例在真实 Android 运行时上验证：压缩写入事实并可召回、L4 摘要进入 recall、`forgetAll` 连索引与摘要一起清、
`close()` 后重开仍能召回（Room 是真源）。结果 4/4 通过。

这条通道的价值在「库自己编译发现不了」的三件事上，全部是它先报出来的：

1. **`appsearch 1.1.0` 的 AAR 元数据要求 `minCompileSdk=36` / AGP ≥ 8.9.1**。作为 library 编译不受检查，
   但任何宿主 App（androidTest 就是一个 App）一依赖就 `checkDebugAarMetadata` 失败。已升 AGP 8.9.1 + compileSdk 36。
2. **Maven Central 429**：全新 runner IP 拉 classpath 依赖被限流 → 在 `settings.gradle.kts` 前置 Google 托管的
   Central 镜像（保留官方源回落），CI 才稳定。
3. **`@After fun tearDown() = runBlocking { ... }`** 把 `deleteDatabase` 的 `Boolean` 当成了返回类型，
   JUnit4 判 `Invalid test class`，报错却是「Failed to instantiate test runner class」——错误信息完全不指向真因。
4. 测试自身的坑：`minInteractions=1` 时 `record()` 一进来就自动压缩，显式 `compactNow(force=true)` 时 pending 已空，
   `factsUpserted` 恒 0。改阈值到 8 后断言才有意义。

## 7. 当前状态

| 通道 | 触发 | 内容 | 结果 |
|---|---|---|---|
| Android CI | push / PR | 4 个 AAR + 29 个 JVM 单测 + lint | 绿 |
| Instrumented | 手动 | 4 个插桩用例（API 34 模拟器） | 4/4 绿 |

## 8. 第三轮：补完学习管线、迁移基线与短 SOP

| 项 | 改动 | 验证 |
|---|---|---|
| 学习管线 | 插桩 3 例：成功轨迹蒸馏 SOP → 跨 session 复用 2 次晋升 SKILL；失败轨迹只落 FAILURE_CASE；反馈 ADOPTED 强化 / CORRECTED 归零 | 模拟器 7/7 |
| 迁移基线 | `exportSchema = true` + ksp `room.schemaLocation`，提交 `schemas/…/2.json`（7 实体） | CI 产物 + 仓库 |
| 短 SOP | 强结构词（步骤/第一步/流程/workflow）8 字即可分类；弱连接词（先…再）仍需 16 字 | JVM 单测 3 条断言 |

两个真发现：

1. **SOP 短句分类 ≠ 落库**。把门槛从 16 降到 8 后，「第一步打开设置页面」能分类了，但验证门仍要求显式 cue 或重复 ≥2 次，
   单次依旧 0 条事实。我第一版单测按「一次就落库」写，CI 直接打回——这正是验证门在起作用，不是 bug。
2. **schema 版本是 2 不是 1**（`MEMORY_SCHEMA_VERSION` 早已是 2），导出的 `2.json` 才是当前真实结构。

> 迁移仍是「版本不匹配即重建」。真正的 Migration 需要知道上一版结构；仓库此前没有任何历史 schema，
> 只能从这一版开始积累基线，下一版才有 `1→2` 可比对。

## 9. 第四轮：可观测性（宿主能判断「记忆是否真的在工作」）

`MemoryStats` 新增 4 个字段，默认值保证旧调用方不受影响：

| 字段 | 含义 | 为什么需要 |
|---|---|---|
| `pendingTokens` | 未压缩交互的 token 估算 | 只按条数 trigger 会在长文本场景误判；宿主要能按 token 决定 force compact |
| `indexDocumentCount` | AppSearch 该 scope 的文档数，**查询失败返回 null** | 与 `facts` 比对即可发现「Room 有、索引没有」的漂移；返回 0 会把故障伪装成正常 |
| `semanticDegraded` | schema 已降级为纯文本 | 宿主可据此判断语义召回是否还在，而不是默默以为在跑 |
| `factLimitExceeded` | 事实数 > `maxFactsPerUser` | CONSTRAINT/SKILL 免淘汰，硬上限只是尽力而为，必须能被观测到 |

插桩新增 `statsExposePendingTokensAndIndexDrift`：record 一条未压缩 → `uncompactedInteractions=1`、`pendingTokens>0`；
compact 后 → pending 归零、`indexDocumentCount == facts`（本轮实测 8/8 通过，说明 put/remove 链路没漂移）。

`documentCount` 用空 query 翻页统计，最多 5000 条；放在 `stats()` 里而不是热路径，宿主按需调用即可。

## 10. 第五轮：多 scope 隔离（跨用户 / 跨 app）

先审计了所有查询点，结论是**读路径干净**（`AppSearchIndex` 每条 search/remove 都有 `addFilterNamespaces`，
Room 每个 `@Query` 都带 `scope = :scope`，`SlidingWindow` 按 namespace 分桶），但发现 3 处写路径没带 scope：

| 位置 | 旧 SQL | 后果 |
|---|---|---|
| `FactDao.deleteByIds(ids)` | `DELETE FROM facts WHERE id IN (:ids)` | `forget(scopeA, factB)` 会删掉 B 的 Room 行，但索引只在 A 的 namespace 里删 → B 变成「索引有、Room 无」的幽灵文档，且数据已丢 |
| `InteractionDao.markCompacted(ids, episodeId)` | `UPDATE … WHERE id IN (:ids)` | 同上类风险（id 是哈希，实际难撞，但语义上无权跨 scope） |
| `InteractionDao.byIds(ids)` | 无 scope 且**无人调用** | 死代码 + 无 scope 过滤，直接删掉 |

修法：三条 SQL 全部加 `scope = :scope` 条件，调用点传 `scope.namespace`（`LongTermStore` / `CompactionEngine` / `EventLogStore`）。

插桩新增 2 例（合计 10/10）：

1. `scopesAreIsolatedAcrossUsersAndApps`：u1 的事实对 u2、以及「换 app 同 userId」都不可见；A 压缩不消耗 B 的 pending；
   B 的 `indexDocumentCount == facts`；`forgetAll(A)` 后 B 仍可召回。
2. `forgetWithForeignScopeIsNoop`：用 A 的 scope 去 `forget` B 的 factId → B 的 Room 行与索引文档都还在；之后用正确 scope 删才生效。

> 说明：`deleteByIds` 的跨 scope 删除是**读 SQL 推断**出来的，旧代码没有在模拟器上跑过这个用例直接证明它失败；
> 修复后的行为由用例锁住。

## 11. 第六轮：ADK 适配层端到端插桩（memory-adk）

`AdkHybridMemoryService` 是宿主接入时唯一直接碰的类，此前只有编译与 JVM mapper 覆盖。新增
`memory-adk` 的 5 个插桩用例（API 34 模拟器）：

1. `addSessionToMemoryStoresToolEventsAndSearchHits`：session 3 个事件（含只带 `functionCall`、没有 text 的工具事件）
   全部落 L4（`rawInteractions == 3`），达到 `minInteractions` 自动压缩，随后 `searchMemory("深色模式")` 有命中。
2. `searchMemoryFallsBackToAlwaysOnIndexWhenNoHits`：空 scope 查询 → 兜底 1 条 `L1 INDEX`。
3. `addFactIsImmediatelySearchable`：`addFact` 后 `searchMemory` 立刻能召回。
4. `addEventsToMemoryRejectsForeignScope`：scope 不匹配抛异常且不落行。
5. `learnFromSessionDistillsSopFromToolEvidence`：带工具事件 + `verified=true` 的 session → 蒸馏出 `SOP`。

构建侧踩的坑（非代码 bug）：

- **ADK 1.4.0 的传递依赖是整套云栈**（google-cloud-speech/aiplatform/bigquery、arrow、docker-java、mcp、okhttp 双 artifact…）。
  直接加进 `androidTestImplementation` 会 `Duplicate class`（okhttp-jvm vs okhttp-android、commons-logging vs jcl-over-slf4j、
  javax vs jakarta annotation）。改为**非传递**拿 `google-adk` / `google-genai` 本体 + 显式 Jackson(databind/annotations/jdk8/jsr310)、
  AutoValue annotations、jspecify、Guava、RxJava。`Session` 继承 `JsonBaseModel` 静态初始化 ObjectMapper，所以 Jackson 必须显式给。
- 该用例默认配置要求 2 次成功轨迹才蒸馏 SOP，只跑 1 次 → 显式 `LearningConfig(minSuccessfulTrajectoriesForSop = 1)`。

结果：`memory-core` 10/10 + `memory-adk` 5/5 同一模拟器通道通过；instrumented 工作流改为两个模块一起跑并上传双方报告。

## 12. 第七轮：语义召回分支（FakeEmbedder）

此前所有用例都在「无 embedder」的词法路径上跑，`semanticSearch` 分支从未执行。新增
`SemanticRecallInstrumentedTest`（memory-core，2 例），用确定性字符二元组哈希向量（64 维、L2 归一化）把分支跑通：

1. `semanticBranchIsExercisedOrExplicitlyDegraded`：带 embedder 写入 → 断言 `embedder` 被调用 →
   `recall` 命中理由含 `semantic`；若设备不支持 embedding feature，则断言 `semanticDegraded == true`、
   `semanticEnabled == false`，但词法/Room 兜底仍能召回（不允许静默假装在工作）。
2. `droppingEmbedderChangesSchemaPathWithoutCrashing`：同一 DB 名换无 embedder 实例 → 不触达该 embedder、语义不可用、仍可召回。

实测结果：**API 34 模拟器的 AppSearch local-storage 支持 embedding feature**（`semanticIndexAvailable == true`、
embedder 被调用、`semanticEnabled == true`），向量写入与 `semanticSearch` 整条链路在真机环境跑通。

两个真发现：

- **`semanticEnabled=true` 只代表「语义检索调用成功」，不代表有命中**。第一版用例断言「理由含 semantic」时
  拿到的是 `[lexical]`：short query（4 字）对长文档的哈希向量余弦低于默认阈值 0.6，语义 0 命中后回落到词法。
  这不是 bug，但说明：调优阈值必须用宿主真实 on-device embedder，测试里把阈值降到 0.1 并用完整陈述做 query 才测得到语义命中。
- **schema 与 embedder 的实例生命周期绑定**：同一个索引库，带/不带 embedder 会走不同 schema 路径（embedding 属性有/无），
  所以换 embedder 配置时索引要么重建要么 forceOverride + Room 回灌；两者的行为已由用例锁住。
