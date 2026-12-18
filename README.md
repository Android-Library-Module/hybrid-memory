# hybrid-memory · 端侧 Agent 混合分层记忆库

[![Android CI](https://github.com/Android-Library-Module/hybrid-memory/actions/workflows/android-ci.yml/badge.svg)](https://github.com/Android-Library-Module/hybrid-memory/actions/workflows/android-ci.yml)

一个纯端侧、离线、即插即用的 Android 库模块。它解决那个张力：**设备存储有限，但用户期望 Agent 记住长期偏好和历史交互**——既不退化成 FIFO 短期记忆，也不把记忆托管给云端。

设计上借鉴 GenericAgent（GA）的分层按需记忆：**Keep a small index, recall relevant facts and procedures on demand**。默认只有 L0 元规则 + L1 小索引常驻上下文；L2 事实、L3 SOP/SKILL、L4 归档都按需召回，绝不把完整历史塞进 prompt。

> 本次「全面学习完善」新增了 **GA 式学习 / 自进化管线**（验证门 → SOP 蒸馏 → 复用计数 → SKILL 固化 → 反馈强化/弱化）、
> 修掉了资料核对中发现的若干真问题，并附上了可复跑的暴力检查脚本与报告。详见 `docs/`。

---

## 1. 分层与落地组件

- **L0 元规则**：`ContextPacker.alwaysOn()`，常量字符串，说明「记忆存在、按需取用」。
- **L1 小索引**：`memory_meta.indexDigest`，只列 fact key + 类型 + 强度（SKILL 带 `*` 标记），默认 ≤ 600 字符 / 16 条，**只记存在性、不记内容**。
- **短期工作记忆**：`SlidingWindow`，条数 + token 双预算滑动窗口；`hydrate()` 支持进程重启后从 L4 恢复，避免「重开 App 就失忆」。
- **L4 事件日志 / 归档**：Room `interactions`（原文，`INSERT OR IGNORE` 只追加）+ `episodes`（摘要与指针）+ `trajectories`（任务轨迹审计），按 TTL 裁剪原文。
- **L2 事实 / L3 SOP·SKILL·失败案例**：Room `facts`（结构化真源）+ AppSearch `HybridMemoryFact`（小索引，只放事实正文）。
- **衰减引擎**：`DecayEngine`，指数衰减 + 访问强化 + 硬约束/技能保底。
- **摘要压缩引擎**：`DecayEngine` + `FactExtractor` + `CompactionEngine`，把冗余交互压缩为稳定事实。
- **学习引擎**：`learning/` 包，轨迹 → 验证门 → SOP → SKILL 的完整闭环。
- **召回管线**：`RecallPipeline` + `ContextPacker`，查询 → 语义/词法检索 → 重排 → token 预算打包。
- **ADK 适配**：`AdkHybridMemoryService` 实现 `BaseMemoryService`，可选模块，核心库零 ADK 依赖。

数据流：

```
record() ──> SlidingWindow（活跃窗口，重启可 hydrate）
        └──> Room interactions（L4 日志，INSERT OR IGNORE 幂等）
                  │ 达到条数/token 阈值
                  ▼
        FactExtractor 抽取草稿 → DecayEngine 衰减落盘 → 去重/合并/纠正
                  │
        ┌─────────┴─────────┐
        ▼                   ▼
  Room facts (L2/L3)   AppSearch 小索引（事实 + embedding，可重建）
        │
        ▼
  Room episodes 摘要 + 原始交互标记 compacted + L1 digest 刷新

recall(query) ──> AppSearch semanticSearch / 词法降级 / Room LIKE 兜底
              ──> 按 match·salience·recency·kind 重排 → 命中即强化
              ──> 只把命中的事实正文按 token 预算打包进 packedContext
              ──> 宿主回传 feedback(ADOPTED / IGNORED / FAILED / CORRECTED)

learn(trajectory) ──> 验证门（无执行无记忆）
              ──> 里程碑整合 → 同目标多次成功轨迹蒸馏 L3 SOP
              ──> 复用计数 → 跨 session 达标 Promotion 为 SKILL
              ──> 失败轨迹只沉淀恢复策略 + 三级升级状态机
```

---

## 2. 衰减与压缩规则

**指数衰减 + 访问强化**（`DecayEngine`）：

```
salience(t) = min(1, base · 2^(-ageHours / halfLife) + min(0.30, ln(1+hits)·0.08))
halfLife    = 72h × kindFactor × (1 + min(1, hits/10))
kindFactor  : SKILL 12 / CONSTRAINT 8 / PREFERENCE·PROFILE 4 / SOP·DECISION 2.5 /
              ENTITY 1.5 / FAILURE_CASE 1.2 / OPEN_ITEM 0.5
```

- `CONSTRAINT`（「不要…」）有 0.15 保底，`SKILL` 有 0.70 保底，且两者**免于自动淘汰**。
- 每次被召回 `accessCount++` 并小幅强化，形成「越用越记得」。
- **衰减结果在压缩时写回 Room**（只写 Room，不重建索引），否则 salience 不会随时间变化。
- 低于 `evictionFloor` 的事实被清理；`maxFactsPerUser` 是硬上限，超出按 salience 淘汰（CONSTRAINT / SKILL 豁免）。

**压缩触发**：未压缩交互 ≥ `minInteractions`（默认 12）或累计 token ≥ `rawTokenThreshold`（默认 6000），也可由宿主在空闲/充电/会话结束时主动 `compactNow(scope, force = true)`。

**默认蒸馏器**（`HeuristicFactExtractor`，完全离线无模型）：
- 识别偏好 / 硬约束 / 决策 / 用户画像 / SOP 五类语句，生成稳定 key（类型 + 主干 slug + hash）。
- 寒暄、工具回显只进 Episode 摘要，并统计 `noiseInteractions`。
- 贯彻 GA「无执行，无记忆」：显式指令（「记住 / 以后默认」）或重复提及 ≥2 次或置信度 ≥0.8 才升级为 L2/L3 事实。
- 近义重复用 bigram Jaccard ≥ `statementSimilarityThreshold` 复用旧 key；纠正型语句（「不再是 / 改成」）退休旧事实再落新事实。
- 想用端侧 LLM 做更细抽取：实现 `FactExtractor` 传入 Builder，其余链路不动。

---

## 3. 学习 / 自进化管线（本次重点补齐）

对应 GA 的「Experience → SOP → Skill」「无执行，无记忆」「里程碑触发整合」「只保留经过验证的内容」。

| 阶段 | 组件 | 规则 |
|---|---|---|
| 轨迹采集 L4 | `Trajectory` / `trajectories` 表 | 原文不进轨迹表，只记 goal / outcome / verified / milestone / stepCount；步骤从 `interactions` 按 sessionId 回放 |
| 验证门 | `HeuristicExperienceVerifier` | 必须有 `TOOL` 步骤且带执行证据（`succeeded=true` / `exec_ok=1`），且 outcome=SUCCESS；宿主也可 `verified=true` 直接放行 |
| 里程碑整合 | `LearningEngine` | `milestone=true` 或每累计 `milestoneEveryNTrajectories` 条已验证轨迹触发一次；**不在每轮对话末尾跑** |
| SOP 蒸馏 | `HeuristicExperienceLearner` | 同目标 ≥ `minSuccessfulTrajectoriesForSop` 次成功轨迹，按步骤文本投票取稳定序列，生成 L3 SOP |
| 失败案例 | 同上 | 未验证 / 失败轨迹只沉淀「失败案例 + 恢复策略」，绝不生成 SOP |
| 复用计数 | `skill_usage` 表 | 每次 SOP 被验证复用 `successCount++`，记录 distinct sessionIds |
| Promotion | `consolidateNow()` | `successCount ≥ 3` 且跨 ≥2 个 session → `FactKind.SKILL`：半衰期 ×12、保底 0.70、免淘汰、L1 带 `*` |
| 反馈 | `feedback()` | ADOPTED 强化 +0.12；IGNORED ×0.75；FAILED ×0.60；CORRECTED 归零并降级 SKILL |
| 失败升级 | 状态机 | 1 次失败 → `LOCAL_REPAIR`；2 次 → `STRATEGY_SWITCH`；3 次 / 用户纠正 → `HUMAN_IN_LOOP` |

`SkillStage` 保留 `CANDIDATE / VERIFIED / SKILL` 三态，坏版本可降级回 SOP 解释执行；每条事实带 `evidenceIds`，可回答「这条记忆从哪次执行来」。

ADK 侧一行闭环：

```kotlin
val result = adkService.learnFromSession(
    session = session,
    goal = "订机票",
    outcome = Outcome.SUCCESS,
    toolEvidenceIds = listOf("adk_event_17"),  // 承载 functionResponse 的 event id
    milestone = true
).blockingGet()
```

---

## 4. 模块结构

```
hybrid-memory/
├── settings.gradle.kts / build.gradle.kts / gradle.properties
├── gradle/libs.versions.toml
├── memory-core/                 # 零云端、零 ADK 依赖的核心库
│   └── io/yuanbao/memory/
│       ├── api/                 # 数据模型、配置、门面、可插拔接口、SQL 转义
│       ├── core/                # HybridMemoryImpl 装配
│       ├── shortterm/           # SlidingWindow（含 hydrate）/ EventLogStore
│       ├── engine/              # DecayEngine / HeuristicFactExtractor / CompactionEngine
│       ├── learning/            # 验证门 / SOP 蒸馏 / 技能固化 / 学习编排
│       ├── longterm/room/       # 7 张表、DAO、Database、Mappers
│       ├── longterm/appsearch/  # AppSearch 小索引 + 语义检索 + 能力降级
│       ├── longterm/            # LongTermStore 双写
│       └── retrieval/           # RecallPipeline / ContextPacker
├── memory-adk/                  # 可选 ADK 适配层（compileOnly，宿主自带 ADK）
├── examples/                    # 接入示例（不参与构建）
├── docs/
│   ├── API_CONTRACT.md          # 一手资料逐条核对 + javap 清单
│   ├── CHECK_REPORT.md          # 暴力静态检查报告
│   └── LOGIC_CHECK.md           # 38 条数值/状态断言报告
└── scripts/
    ├── static_check.py          # 结构/契约/禁用模式扫描
    ├── logic_check.py           # 核心公式边界断言
    └── verify-adk-contract.sh   # 本地 jar 契约核验
```

Room v2 共 7 张表：`interactions / facts / episodes / memory_meta / trajectories / skill_usage / feedback`。

---

## 5. 接入

**依赖**

```kotlin
implementation(project(":memory-core"))
implementation(project(":memory-adk"))   // 不接 ADK 时可不依赖
```

**初始化**

```kotlin
val memory = HybridMemory.create(context) {
    config = MemoryConfig(shortTermCapacity = 20, maxFactsPerUser = 800)
    embedder = myOnDeviceEmbedder          // 可选；不传则自动降级为词法检索
    // extractor = myLlmFactExtractor      // 可选；默认离线规则版
    // config = config.copy(learning = LearningConfig(promotionSuccessCount = 4))
}
```

**直接 API（推荐把 L0+L1 放 system prompt）**

```kotlin
val scope = MemoryScope("travel_assistant", "user-42")
val system = memory.alwaysOnContext(scope)     // 常驻，体量恒定
val bundle = memory.recall("上次航班座位偏好？", scope)
val prompt = "$system\n\n${bundle.packedContext}\n\n[USER]\n..."

// 模型用上了某条记忆就回传，形成反馈闭环
bundle.hits.firstOrNull()?.let { memory.feedback(scope, it.fact.id, FeedbackKind.ADOPTED) }
```

**ADK Runner（即插即用）**

```kotlin
val runner = Runner.builder()
    .appName("travel_assistant")
    .sessionService(sessionService)
    .memoryService(memory.asAdkMemoryService())   // BaseMemoryService
    .agent(agent)
    .build()
```

`LoadMemoryTool` / `PreloadMemoryTool` 直接可用：`searchMemory` 返回的是命中事实的紧凑渲染，不是完整会话。重复调用 `addSessionToMemory` 是幂等的（以 `event.id()` 为键 `INSERT OR IGNORE`）。

**其他能力**

- `addFact(...)` / `putFact(...)`：手工注入结构化事实（等价 `add_memory`）。
- `addEventsToMemory(...)`：增量写入（不依赖 Java 版本可能缺失的接口默认方法）。
- `loadFact(id)` / `loadEpisode(id)`：L2/L3 精确取正文、L4 长程回查。
- `learn(...)` / `consolidateNow(...)` / `learningStats(...)`：学习闭环。
- `hydrate(scope)`：进程重启后恢复短期窗口。
- `forget(factId)` / `forgetAll(scope)`：合规删除，7 张表 + AppSearch 一起清。
- `stats(scope)`：条数、上次压缩时间、索引摘要长度、语义能力是否可用。
- `compactNow(scope, force)`：建议空闲/充电时调一次。

---

## 6. Embedder 可插拔

核心库不绑定任何模型，只要求：

```kotlin
interface Embedder {
    val signature: String          // 模型签名，换模型需重建索引
    val dimension: Int
    suspend fun embed(texts: List<String>): List<FloatArray>
    fun isAvailable(): Boolean
}
```

可接 Gemini Nano、ML Kit GenAI Embeddings、本地 MiniLM / ONNX，甚至哈希特征。`signature` 写入 `EmbeddingVector(float[], modelSignature)`，避免不同向量空间混检。

---

## 7. 端侧降级策略（重要）

1. 三个必需 feature（`SCHEMA_EMBEDDING_PROPERTY_CONFIG` / `LIST_FILTER_QUERY_LANGUAGE` / `SEARCH_SPEC_ADVANCED_RANKING_EXPRESSION`）任一不支持、没传 `Embedder`、或 schema 设置失败 → 关语义，重建**不含 embedding 属性**的纯文本 schema。
2. `semanticSearch(getEmbeddingParameter(0), threshold)` 被运行时拒绝 → 转 AppSearch 词法检索。
3. 索引整体为空 → Room `LIKE ... ESCAPE '\'`（输入经 `escapeLike()` 转义 `%`/`_`/`\`）+ 最多 2 条高 salience 保底，绝不高塞噪声。
4. `alwaysOnContext` 永远只返回 L0+L1；任何降级都不会把完整历史塞进上下文。
5. AppSearch 索引写失败不回滚 Room：下次压缩会重放该事实（Room 是唯一真源，索引可重建）。
6. **绝不 `setForceOverride(true)`**：它会删除与新 schema 不兼容的既有文档；换 embedding 模型只换 `signature`，Room 里的事实仍在。

---

## 8. 存储与隐私

- 所有表 / namespace 都带 `scope.namespace = sha256(appName + userId)`，多用户强隔离。
- `archiveTtlDays` 后清理 L4 原文，只保留 Episode 摘要与 factIds；轨迹表按 `maxTrajectoriesPerUser` 硬上限裁剪。
- 全程本地：`LocalStorage`（AppSearch 本地后端）+ Room，无任何网络调用。
- 需要落盘加密时，在 `MemoryDatabase.create` 换 SQLite 加密方案或叠加 SQLCipher 即可，接口不变。

---

## 9. 暴力检查结果

```bash
python3 scripts/static_check.py .     # 结构/契约扫描
python3 scripts/logic_check.py .      # 数值/状态断言
./scripts/verify-adk-contract.sh 1.6.0  # 本地 jar 契约核验
```

| 检查 | 结果 |
|---|---|
| 静态检查 | 27 个 .kt / 3236 行 / 530 个自建符号，**ERROR 0 / WARN 0** |
| 逻辑断言 | **38/38 PASS**（衰减半衰期、保底、窗口驱逐、预算打包、Jaccard、Promotion 阈值、失败升级三级、时间归一化） |
| 检查覆盖 | package/路径、词法括号配对、import 解析、data class 构造参数、Room `@Query` 参数绑定、禁用模式、实体/DAO 一致性、Gradle alias、门面 17 个方法闭环、学习管线闭环、跨包顶层函数 import 完整性 |

静态检查会拦截的高风险写法：`setForceOverride(true)`、`nextPageAsync()`（正确是 `getNextPageAsync()`）、`as List<Event>`、`runBlocking`、`blockingAwait`、`InteractionDao` 里出现 `@Upsert`。

**按要求未做 Gradle / kotlinc 编译验证**，编译由你本地完成。

---

## 10. 本次资料核对后修正的真问题

| # | 问题 | 修法 |
|---|---|---|
| 1 | `SearchResults` 翻页写成 `nextPageAsync()` | 一手文档确认是 `getNextPageAsync()`，改之（否则编译失败） |
| 2 | L4 用 `@Upsert` | 重复 `addSessionToMemory` 会把 `compacted` 覆盖回 false → 改 `@Insert(IGNORE)` |
| 3 | 实验性 AppSearch API 无 opt-in | `kotlinOptions` 加 `-opt-in=androidx.appsearch.app.ExperimentalAppSearchApi`，源码零 import |
| 4 | 未做 feature 能力探测 | 三个必需 feature 全检，缺一降级纯文本 schema |
| 5 | `Session.events()` 强转 `List<Event>` | 改 `List<*>` + `filterIsInstance<Event>()` |
| 6 | `Event.timestamp()` 单位未归一 | `AdkTime.toEpochMillis()` 量级判定 + 0 值兜底 |
| 7 | `MemoryEntry.timestamp(Instant)` 依赖 convenience 方法 | 改用 abstract 的 `timestamp(String)` ISO-8601 |
| 8 | Rx 桥接 `runBlocking` 占线程 | 改 `Single.create + CoroutineScope(IO)`，支持 dispose 取消 |
| 9 | LIKE 通配符未转义 | `escapeLike()` + `ESCAPE '\'`，先截断再转义避免悬空转义符 |
| 10 | `IN (:ids)` 一次性全量 | 统一按 `idChunkSize=500` 分块 |
| 11 | 衰减结果只留内存 | 压缩时把 survivors 写回 Room（不动索引） |
| 12 | 检索全空时无条件塞高 salience 事实 | 收敛为最多 `salientFallbackCount=2` 条 |
| 13 | 同批压缩草稿互不去重 | 改为动态查 `byKey` |
| 14 | 压缩聚合跑两条 SQL | 合并为 `PendingStats` POJO 一次查询 |
| 15 | 进程重启短期窗口空 | `hydrate()` 从 L4 恢复 |
| 16 | ADK 版本契约过时 | 默认 `1.6.0`，附 `javap` 核验脚本，保持两方法兼容写法 |

---

## 11. 编译前请核对的适配点

完整逐条对照见 **`docs/API_CONTRACT.md`**。要点：

- `gradle.properties` 里 `HYBRID_MEMORY_ADK_VERSION`（默认 `1.4.0`；Maven Central 上 `com.google.adk:google-adk` 目前最新就是 1.4.0，`1.6.0` 不存在）/ `HYBRID_MEMORY_GENAI_VERSION` 改成你项目的版本。契约按「两方法 `BaseMemoryService`」写，兼容 0.1.x 与 1.x；**若你的 1.x 新增了 abstract 方法，在 `AdkHybridMemoryService` 补实现即可**。编译前跑 `scripts/verify-adk-contract.sh`。
- `LocalStorage.SearchContext.Builder(Context, String)` 已由一手文档确认是唯一构造器。
- `EmbeddingVector(float[], String)` 已确认；若你版本改成 `List<Float>`，只改 `AppSearchIndex.upsertFacts / semanticSearch` 两处。
- `setPropertyEmbedding` / `EmbeddingPropertyConfig` 的实验性 opt-in 已用 Gradle 参数放行；若注解全名不同，只改 `memory-core/build.gradle.kts` 一行。
- AppSearch 建议 1.1.0+，`compileSdk 35 / minSdk 26 / JDK 17 / Kotlin 2.1.x / KSP`，版本都在 `gradle/libs.versions.toml`。
- Room 用 KSP（`room-compiler`）；v2 开发期用 `fallbackToDestructiveMigration()`，正式发布请 `exportSchema = true` + Migration。
- `semanticSearch(...)` 与 ranking 字符串表达式来自官方语义搜索示例，运行时由 `Features` 判定，失败自动降级；建议在真机加一条 `rankingSignal > 0` 的 instrumented test。
- 官方内置实现还有 `FirestoreMemoryService`（云端），做版本对比时别漏；**仍无任何端侧离线实现**，本库落在空白区。

---

## 12. 刻意没做的事（留给宿主 / 后续）

- 单元测试与 benchmark（建议补：衰减曲线、压缩幂等性、召回命中率、存储上限、语义检索真机断言）。
- WorkManager 空闲/充电自动压缩（避免引入额外依赖，暴露 `compactNow` / `consolidateNow` 由宿主调度）。
- 端侧 LLM 摘要器 / 蒸馏器默认实现（默认规则版，LLM 版作为可插拔扩展）。
- 跨设备同步、多模态记忆、加密数据库、ADK 新版本 `add_events_to_memory` / `add_memory` 的接口默认方法适配。

---

## 13. 构建与 CI 验证

```bash
# 本地（需 JDK 17 + Android SDK 36：appsearch 1.1.0 的 minCompileSdk 就是 36）
./gradlew :memory-core:assembleDebug :memory-adk:assembleDebug
./gradlew :memory-core:testDebugUnitTest
./gradlew :memory-core:lintDebug :memory-adk:lintDebug
```

> **依赖方注意**：`androidx.appsearch:appsearch:1.1.0` 的 AAR 元数据要求 `minCompileSdk=36`、
> `minAndroidGradlePluginVersion=8.9.1`。所以本项目用 AGP 8.9.1 / compileSdk 36；任何 App 接入本库也必须同档，
> 否则 `checkDebugAarMetadata` 会直接失败（这是插桩通道第一轮帮我们发现的，库自己编译是发现不了的）。

仓库自带 `.github/workflows/android-ci.yml`：GitHub Actions 上 `ubuntu-latest` + Temurin JDK 17 + Android SDK
`platforms;android-36` / `build-tools;36.0.0` + Gradle 8.11.1，执行

1. `assembleDebug` / `assembleRelease`（两个模块共 4 个 AAR）
2. `lintDebug`（两个模块）
3. 上传 AAR 与失败时的构建报告

2026-12-11 全绿（最近一次 [run 48828292010](https://github.com/Android-Library-Module/hybrid-memory/actions/runs/48828292010)），
工作流同时跑在每次 `push` / `pull_request` 到 `main` 上。

**Room schema**：`exportSchema = true`，构建产出 `memory-core/schemas/…/2.json`（7 个实体）并随 CI 产物上传，
仓库内保留一份作为迁移基线；运行时仍是开发期策略（版本不匹配即重建），发布前必须补 Migration。

**SOP 门槛**：含「步骤 / 第一步 / 流程」这类强结构词的短指令 8 字即可升级；只有「先…再」这种弱连接词才要求 16 字。

**插桩（模拟器）**：`.github/workflows/instrumented.yml`，手动 `workflow_dispatch` 触发，API 34 x86_64 模拟器上跑
`connectedDebugAndroidTest`（`memory-core` 12 例 + `memory-adk` 5 例），覆盖：压缩落库后可召回、L4 摘要进召回、`forgetAll` 清空事实/索引/摘要、
关库重开后事实仍在（Room 为真源）、学习管线（SOP→SKILL 跨 session 晋升）、失败轨迹只落失败案例、反馈强化/纠正、stats 漂移、多 scope 隔离、
ADK 适配层（`addSessionToMemory`/`searchMemory`/`addFact`/`learnFromSession`）、
语义召回分支（FakeEmbedder：索引写向量 → semanticSearch，或显式降级）。最近一次 [run 48921775711](https://github.com/Android-Library-Module/hybrid-memory/actions/runs/48921775711) 4/4 通过。

**单测**：`memory-core/src/test` 下 4 个测试类（衰减曲线、打包预算/条数/丢弃顺序、蒸馏验证门、LIKE 转义与
namespace 隔离），CI 里跑 `:memory-core:testDebugUnitTest`。

**可观测性**：`stats()` 除了原有计数，还给出 `pendingTokens`（决定何时 force compact）、
`indexDocumentCount`（与 `facts` 比对可发现 AppSearch 漏写/漏删的漂移，查询失败返回 null 而不是 0）、
`semanticDegraded`（schema 已降级纯文本）、`factLimitExceeded`（受保护事实导致硬上限压不住）。

**召回三段式**：`packedContext = 工作记忆 + L4 摘要 + 按需事实`，预算不足时按此顺序丢弃；
索引若因 schema 演进被 `forceOverride` 重建，下一次 recall 会用 Room 事实全量回灌。二轮审计的 3 个真问题与 7 条疑点见
[`docs/AUDIT_2.md`](docs/AUDIT_2.md)。

> 编译期踩过的三个真问题已修：`forgetAll` 因 `synchronized` 返回 `ArrayDeque` 而不是 `Unit`、
> `SlidingWindow.hydrate` 在表达式体里用非局部 `return`、`Set.takeLast` 不存在（需 `toList()`）；
> ADK 适配层另有一处 `Single.create` 的 `T : Any` 上界。

---

MIT License。欢迎按你设备档位调 `MemoryConfig`，把 `Embedder` 换成真正的端侧模型后就完整了。
