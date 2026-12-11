# API 契约核对表（编译前必读）

本表是「全面学习」阶段的产物：把库里每一处外部依赖的签名逐条对照一手文档，
分「已确认」「防御性兼容」「待你本地 javap 核验」三类。**不要凭印象改适配层**。

核验命令统一见 `scripts/verify-adk-contract.sh`。

---

## A. 已由一手文档确认（AndroidX AppSearch 1.1.0+）

| 调用点 | 确认到的签名 | 来源 |
|---|---|---|
| `LocalStorage.SearchContext.Builder` | `Builder(Context context, String databaseName)`，唯一构造器；`build()` / `setWorkerExecutor(Executor)` | developer.android.com `LocalStorage.SearchContext.Builder` |
| `LocalStorage.createSearchSessionAsync` | `ListenableFuture<AppSearchSession>` | developer.android.com `LocalStorage` |
| `EmbeddingVector` | `EmbeddingVector(float[] values, String modelSignature)`，modelSignature `@NonNull` 必填；`getValues(): float[]` | developer.android.com `EmbeddingVector` |
| `AppSearchSchema.EmbeddingPropertyConfig` | `setIndexingType(INDEXING_TYPE_SIMILARITY)`；常量 `@RequiresFeature(name = Features.SCHEMA_EMBEDDING_PROPERTY_CONFIG)` | developer.android.com `AppSearchSchema.EmbeddingPropertyConfig` |
| `Features` | `SCHEMA_EMBEDDING_PROPERTY_CONFIG`、`LIST_FILTER_QUERY_LANGUAGE`、`SEARCH_SPEC_ADVANCED_RANKING_EXPRESSION`、`SEARCH_EMBEDDING_MATCH_INFO` 均存在 | developer.android.com `Features` |
| `ExperimentalAppSearchApi` | `androidx.appsearch.app.ExperimentalAppSearchApi`，`@RequiresOptIn(level = ERROR)`，Added in 1.1.0-rc01 | developer.android.com 注解页 |
| `AppSearchSession` | `setSchemaAsync(SetSchemaRequest): ListenableFuture<SetSchemaResponse>`；`putAsync/removeAsync: ListenableFuture<AppSearchBatchResult<String,Void>>`；`search(String, SearchSpec): SearchResults`；`getFeatures(): Features` | developer.android.com `AppSearchSession` |
| `SearchResults` | `interface SearchResults extends Closeable`；**`getNextPageAsync(): ListenableFuture<List<SearchResult>>`**；`close()` | developer.android.com `SearchResults` |
| `SearchResult` | `getRankingSignal(): double`；`getGenericDocument(): GenericDocument` | developer.android.com `SearchResult` |
| `GenericDocument.Builder` | `Builder<GenericDocument.Builder<*>>(namespace, id, schemaType)`；`setPropertyString` / `setPropertyLong` / `setPropertyEmbedding` / `setScore` / `setTtlMillis` | developer.android.com `GenericDocument.Builder` |
| `SearchSpec.Builder` | `addEmbeddingParameters(EmbeddingVector...)`、`addFilterNamespaces`、`addFilterSchemas`、`setRankingStrategy(String)`、`setListFilterQueryLanguageEnabled(boolean)`、`setResultCountPerPage` | developer.android.com `SearchSpec.Builder` |
| 语义查询表达式 | `semanticSearch(getEmbeddingParameter(0), $threshold)` + `setRankingStrategy("sum(this.matchedSemanticScores(getEmbeddingParameter(0)))")`，默认余弦 | Google ML Kit GenAI Embeddings 官方示例 |

**修正记录**：初版把翻页写成 `results.nextPageAsync()`，实际是 `getNextPageAsync()`（Java getter，
Kotlin 里要么 `getNextPageAsync()` 要么属性 `nextPageAsync`，**不能带括号调用属性**）；
初版也不引用实验性注解，现通过 `kotlinOptions.freeCompilerArgs += -opt-in=...` 统一放行，
源码零 import，兼容 1.1.0 / 1.2.x。

**降级策略**：三个必需 feature 任一不支持 → 关语义 → 关 embedding 的纯文本 schema →
AppSearch 词法 → Room `LIKE ... ESCAPE '\'` → 最多 2 条高 salience 保底。
**绝不 `setForceOverride(true)`**（会删掉与新 schema 不兼容的既有文档）；
Room 是唯一真源，AppSearch 随时可重建。

---

## B. 已由一手文档确认（ADK Java Memory）

| 调用点 | 确认到的签名 | 来源 |
|---|---|---|
| `BaseMemoryService` | `interface`，仅两个方法：`Completable addSessionToMemory(Session)`、`Single<SearchMemoryResponse> searchMemory(String,String,String)` | adk.wiki / google.github.io adk-docs Java API |
| 官方实现 | `InMemoryMemoryService`、`FirestoreMemoryService` 均 `implements BaseMemoryService`，只实现上述两方法 | adk.wiki Java API |
| `SearchMemoryResponse.Builder` | `memories(List<MemoryEntry>)` / `memories(ImmutableList<MemoryEntry>)` | google.github.io adk-docs |
| `MemoryEntry.Builder` | `content(Content)`、`author(@Nullable String)`、`timestamp(@Nullable String)`（abstract）、`timestamp(Instant)`（convenience）、`build()` | google.github.io adk-docs |
| `Session` | `appName()/userId()/id(): String`、`events(): List`（泛型在不同版本不一致） | google.github.io adk-docs |
| `Event` | `id(): String`、`author(): String`、`timestamp(): long`、`content(): Optional<Content>` | google.github.io adk-docs / adk.wiki |
| `Content` | `text(): @Nullable String`、`fromParts(Part...)`、`Part.fromText(String)` | googleapis.github.io java-genai javadoc |

**适配决策**：
- 只依赖两个抽象方法，**不调用** `addEventsToMemory` / `addMemory`（Python/TS 版有，Java 各版本不保证）；
  需要增量写入用 `AdkHybridMemoryService.addEventsToMemory(...)` 便捷方法，需要显式事实用 `addFact(...)`。
- `MemoryEntry.timestamp` 用 abstract 的 `String`（ISO-8601），不用 `Instant` convenience，跨版本更稳。
- `Session.events()` 按 `List<*>` + `filterIsInstance<Event>()` 防御解析。
- Rx 桥接用 `Single.create + CoroutineScope(IO)`，**不用 `runBlocking`**，避免占住订阅线程。

---

## C. 时间单位（防御性兼容）

- ADK **Kotlin/Java** 的 `Event.timestamp` 默认 `Clock.System.now().toEpochMilliseconds()` → **epoch millis**。
- ADK **Python** 侧序列化常用 **epoch seconds**（adk-js 文档里 `event.timestamp / 1000` 写 RAG 时可见）。
- 因此 `AdkTime.toEpochMillis(raw)` 做量级判定：`raw < 1e12` 视为秒并 ×1000，`<= 0` 用当前时间兜底。
- **若你从 Python 侧导入 session，务必确认单位**；建议加一条断言测试：
  `assert AdkTime.toEpochMillis(1_700_000_000L) == 1_700_000_000_000L`。
- Room 里所有时间字段一律 epoch millis，只在 ADK 边界转换。

---

## D. Room 行为（机制确认 + 实测建议）

| 项 | 结论 |
|---|---|
| `@Upsert` | 生成 `ON CONFLICT DO UPDATE SET 所有列=excluded`，**会把已压缩行的 `compacted` 覆盖回 false**。初版踩了这个坑，现 L4 日志改 `@Insert(onConflict = IGNORE)` |
| `@Insert(IGNORE)` | `INSERT OR IGNORE`，冲突时整行不动，保留 compacted / episodeId |
| `LIKE '%' \|\| :q \|\| '%'` | 参数绑定合法；`%` / `_` 仍是通配符，现统一 `escapeLike()` + `ESCAPE '\'` |
| 聚合 POJO | `PendingStats(pendingCount: Int, pendingTokens: Long)`，`COALESCE(SUM(...),0)` 保证非空 |
| `IN (:ids)` | 按 `CompactionConfig.idChunkSize = 500` 分块，避免 too many SQL variables |
| schema 版本 | v2（新增 trajectories / skill_usage / feedback）。开发期用 `fallbackToDestructiveMigration()`；正式发布请 `exportSchema = true` + Migration |

---

## E. 生态空白核对

ADK 内置：`InMemoryMemoryService`（进程内、重启即失、关键词匹配）、
`FirestoreMemoryService`（云端 Firestore）、`VertexAiRagMemoryService`（云端 RAG）、
`VertexAiMemoryBankService`（云端 Memory Bank）。
**没有任何端侧离线 + Room + AppSearch + 衰减/摘要/学习管线的实现**，本库落在空白区。
注意 Firestore 是较新版本新增的实现，做版本升级对比时别漏掉。

---

## F. 仍需你在本地确认（不阻塞编译，但建议锁死）

1. 你项目实际 ADK / genai 版本的 `javap -p` 输出（脚本见 `scripts/verify-adk-contract.sh`）。
   包里默认 `HYBRID_MEMORY_ADK_VERSION=1.6.0`，契约按两方法接口写，兼容 0.1.x / 1.x，
   但 1.x 若新增了 **abstract** 默认方法，需要补实现。
2. `AppSearchSchema.EmbeddingPropertyConfig` 在你锁定版本里的 `@RequiresOptIn` 标记名
   （已用 Gradle `-opt-in` 全局放行，若名字不同只改 `memory-core/build.gradle.kts` 一行）。
3. 真机 `semanticSearch(getEmbeddingParameter(0), threshold)` 是否被设备接受；
   建议 instrumented test 断言 `rankingSignal > 0`，并同时覆盖「不支持 embedding 的设备」降级路径。
4. `Event.timestamp()` 的真实单位（见 C），用一条真实 Event 打印验证。
5. `EmbeddingVector` 若你版本改成 `List<Float>`，只改 `AppSearchIndex.upsertFacts / semanticSearch` 两处。
