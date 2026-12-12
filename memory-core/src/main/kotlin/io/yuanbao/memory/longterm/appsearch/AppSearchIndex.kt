package io.yuanbao.memory.longterm.appsearch

import android.content.Context
import androidx.appsearch.app.AppSearchSchema
import androidx.appsearch.app.AppSearchSession
import androidx.appsearch.app.EmbeddingVector
import androidx.appsearch.app.GenericDocument
import androidx.appsearch.app.PutDocumentsRequest
import androidx.appsearch.app.RemoveByDocumentIdRequest
import androidx.appsearch.app.SearchResults
import androidx.appsearch.app.SearchSpec
import androidx.appsearch.app.SetSchemaRequest
import androidx.appsearch.localstorage.LocalStorage
import io.yuanbao.memory.api.Embedder
import io.yuanbao.memory.api.Fact
import io.yuanbao.memory.api.MemoryConfig
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.RecallSource
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToInt

internal data class IndexedHit(
    val factId: String,
    val score: Double,
    val source: RecallSource
)

/**
 * 只索引 L2 事实 + L3 SOP/SKILL 的「小索引」，不索引原始交互全文。
 * Room 是唯一真源，AppSearch 随时可重建；任何能力缺失都降级，绝不阻塞 Agent。
 *
 * 已核对（AndroidX AppSearch 1.1.0+）：
 * - EmbeddingVector(float[] values, String modelSignature)，modelSignature 必填；
 * - AppSearchSession.setSchemaAsync/putAsync/removeAsync 返回 ListenableFuture；
 * - SearchResults extends Closeable，翻页方法是 getNextPageAsync()（不是 nextPageAsync()）；
 * - SearchResult.getRankingSignal() : double / getGenericDocument() : GenericDocument。
 */
internal class AppSearchIndex(
    private val context: Context,
    private val config: MemoryConfig,
    private val embedder: Embedder?
) {
    companion object {
        private const val SCHEMA_FACT = "HybridMemoryFact"
        private const val PROP_STATEMENT = "statement"
        private const val PROP_KEY = "key"
        private const val PROP_KIND = "kind"
        private const val PROP_UPDATED = "updatedAtMillis"
        private const val PROP_EMBEDDING = "embedding"

        // 用字符串而非直接引用 Features 常量：部分版本把这些常量标为实验性，
        // 字符串形式在 1.1.0 / 1.2.x 上都能编译，且语义一致。
        private val REQUIRED_FEATURES = listOf(
            "SCHEMA_EMBEDDING_PROPERTY_CONFIG",
            "LIST_FILTER_QUERY_LANGUAGE",
            "SEARCH_SPEC_ADVANCED_RANKING_EXPRESSION"
        )
    }

    /** 固定 GenericDocument.Builder 的自引用泛型参数，避免 Kotlin 的星投影边界问题。 */
    private class FactDocBuilder(namespace: String, id: String) :
        GenericDocument.Builder<FactDocBuilder>(namespace, id, SCHEMA_FACT)

    private val openLock = Mutex()
    private var session: AppSearchSession? = null

    @Volatile
    private var semanticDisabled: Boolean = false

    /** schema 被 forceOverride 重建过：调用方先把 Room 事实回灌索引，再清标记。 */
    @Volatile
    var requiresRebuild: Boolean = false
        private set

    private suspend fun open(): AppSearchSession = openLock.withLock {
        session?.let { return@withLock it }
        // 已核对：Builder(Context, String databaseName) 是唯一构造器。
        val searchContext = LocalStorage.SearchContext.Builder(
            context.applicationContext,
            config.appSearchDatabaseName
        ).build()
        val s = LocalStorage.createSearchSessionAsync(searchContext).await()
        ensureSchema(s)
        session = s
        s
    }

    private fun buildSchema(withEmbedding: Boolean): AppSearchSchema {
        val builder = AppSearchSchema.Builder(SCHEMA_FACT)
            .addProperty(
                AppSearchSchema.StringPropertyConfig.Builder(PROP_STATEMENT)
                    .setIndexingType(AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_PREFIXES)
                    .setTokenizerType(AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_PLAIN)
                    .build()
            )
            .addProperty(
                AppSearchSchema.StringPropertyConfig.Builder(PROP_KEY)
                    .setIndexingType(AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_PREFIXES)
                    .setTokenizerType(AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_PLAIN)
                    .build()
            )
            .addProperty(AppSearchSchema.StringPropertyConfig.Builder(PROP_KIND).build())
            .addProperty(AppSearchSchema.LongPropertyConfig.Builder(PROP_UPDATED).build())
        if (withEmbedding) {
            builder.addProperty(
                AppSearchSchema.EmbeddingPropertyConfig.Builder(PROP_EMBEDDING)
                    .setIndexingType(AppSearchSchema.EmbeddingPropertyConfig.INDEXING_TYPE_SIMILARITY)
                    .build()
            )
        }
        return builder.build()
    }

    private suspend fun ensureSchema(s: AppSearchSession) {
        val wantEmbedding = supportsSemantic(s)
        if (trySetSchema(s, buildSchema(wantEmbedding))) return
        // 语义 schema 不被接受（老版本 / 缺 feature）：降级纯文本，词法检索仍可用。
        semanticDisabled = true
        if (trySetSchema(s, buildSchema(false))) return
        // 到这里说明旧索引与目标 schema 不兼容（例如首次启用 embedding 属性）。
        // forceOverride 会清掉旧文档，但 Room 是真源，标记后由上层全量回灌。
        if (trySetSchema(s, buildSchema(false), force = true)) {
            requiresRebuild = true
        }
    }

    private suspend fun trySetSchema(
        s: AppSearchSession,
        schema: AppSearchSchema,
        force: Boolean = false
    ): Boolean = runCatching {
        s.setSchemaAsync(
            SetSchemaRequest.Builder()
                .addSchemas(schema)
                .setForceOverride(force)
                .build()
        ).await()
        true
    }.getOrDefault(false)

    /** schema 是否已降级为纯文本（语义能力不可用）。 */
    val semanticDegraded: Boolean get() = semanticDisabled

    /**
     * 索引里该 namespace 的文档数。用于发现 Room 与索引的漂移：
     * 两者长期不等，说明 put/remove 链路有问题（例如 schema 被重建但没回灌）。
     */
    suspend fun documentCount(namespace: String, pageSize: Int = 200, cap: Int = 5000): Int {
        val s = open()
        val spec = SearchSpec.Builder()
            .addFilterSchemas(SCHEMA_FACT)
            .addFilterNamespaces(namespace)
            .setResultCountPerPage(pageSize)
            .build()
        val results: SearchResults = s.search("", spec)
        return try {
            var total = 0
            while (total < cap) {
                val page = results.getNextPageAsync().await()
                if (page.isEmpty()) break
                total += page.size
                if (page.size < pageSize) break
            }
            total
        } finally {
            runCatching { results.close() }
        }
    }

    /** 索引被 forceOverride 清空后，按 Room 事实表全量回灌一次。 */
    suspend fun rebuild(facts: List<Fact>) {
        if (!requiresRebuild) return
        if (facts.isNotEmpty()) upsertFacts(facts)
        requiresRebuild = false
    }

    /** 三个 feature 缺一就降级，避免 search() 阶段才抛 INVALID_ARGUMENT。 */
    private fun supportsSemantic(s: AppSearchSession): Boolean {
        if (embedder == null || !embedder.isAvailable() || semanticDisabled) return false
        return runCatching {
            val features = s.features
            REQUIRED_FEATURES.all { features.isFeatureSupported(it) }
        }.getOrDefault(false)
    }

    suspend fun semanticAvailable(): Boolean = supportsSemantic(open())

    private fun indexText(fact: Fact): String = "${fact.key} ${fact.statement}"

    suspend fun upsertFacts(facts: List<Fact>) {
        if (facts.isEmpty()) return
        val s = open()
        val model = embedder
        val semantic = supportsSemantic(s) && model != null
        val docs = facts.map { f ->
            // GenericDocument.Builder 的自引用泛型 <BuilderType extends Builder>
            // 在 Kotlin 里直接写 Builder<Builder<*>> 会踩边界检查，这里用子类把 BuilderType 固定下来。
            val builder = FactDocBuilder(f.scope.namespace, f.id)
                .setPropertyString(PROP_STATEMENT, f.statement)
                .setPropertyString(PROP_KEY, f.key)
                .setPropertyString(PROP_KIND, f.kind.name)
                .setPropertyLong(PROP_UPDATED, f.updatedAtMillis)
                .setScore((f.salience * 100).roundToInt().coerceAtLeast(0))

            if (semantic && model != null) {
                val vector = runCatching { model.embed(listOf(indexText(f))).firstOrNull() }.getOrNull()
                if (vector != null) {
                    // EmbeddingVector(float[], String)：Kotlin FloatArray 直接对应 float[]。
                    builder.setPropertyEmbedding(
                        PROP_EMBEDDING,
                        EmbeddingVector(vector, model.signature)
                    )
                }
            }
            builder.build()
        }
        s.putAsync(PutDocumentsRequest.Builder().addGenericDocuments(docs).build()).await()
    }

    suspend fun removeFacts(ids: List<String>, scope: MemoryScope) {
        if (ids.isEmpty()) return
        val request = RemoveByDocumentIdRequest.Builder(scope.namespace)
            .addIds(*ids.toTypedArray())
            .build()
        open().removeAsync(request).await()
    }

    suspend fun semanticSearch(
        scope: MemoryScope,
        query: String,
        topK: Int,
        threshold: Double
    ): List<IndexedHit> {
        val s = open()
        val model = embedder ?: return emptyList()
        if (!supportsSemantic(s)) return emptyList()
        val vector = runCatching { model.embed(listOf(query)).firstOrNull() }.getOrNull()
            ?: return emptyList()
        val spec = SearchSpec.Builder()
            .addFilterSchemas(SCHEMA_FACT)
            .addFilterNamespaces(scope.namespace)
            .addEmbeddingParameters(EmbeddingVector(vector, model.signature))
            .setListFilterQueryLanguageEnabled(true)
            .setRankingStrategy("sum(this.matchedSemanticScores(getEmbeddingParameter(0)))")
            .setResultCountPerPage(topK)
            .build()
        val expression = "semanticSearch(getEmbeddingParameter(0), $threshold)"
        return runQuery(s, expression, spec, RecallSource.SEMANTIC)
    }

    suspend fun lexicalSearch(scope: MemoryScope, query: String, topK: Int): List<IndexedHit> {
        val spec = SearchSpec.Builder()
            .addFilterSchemas(SCHEMA_FACT)
            .addFilterNamespaces(scope.namespace)
            .setResultCountPerPage(topK)
            .build()
        return runQuery(open(), query.ifBlank { "" }, spec, RecallSource.LEXICAL)
    }

    private suspend fun runQuery(
        s: AppSearchSession,
        expression: String,
        spec: SearchSpec,
        source: RecallSource
    ): List<IndexedHit> {
        val results: SearchResults = s.search(expression, spec)
        return try {
            // 注意：Java 方法名是 getNextPageAsync()，Kotlin 里不要写成 nextPageAsync()。
            results.getNextPageAsync().await().mapNotNull { r ->
                IndexedHit(
                    factId = r.genericDocument.id,
                    score = r.rankingSignal,
                    source = source
                )
            }
        } finally {
            runCatching { results.close() }
        }
    }

    fun close() {
        runCatching { session?.close() }
        session = null
    }
}
