package io.yuanbao.memory.core

import android.content.Context
import io.yuanbao.memory.api.Embedder
import io.yuanbao.memory.api.Fact
import io.yuanbao.memory.api.FactExtractor
import io.yuanbao.memory.api.HybridMemory
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.MemoryClock
import io.yuanbao.memory.api.MemoryConfig
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.MemoryStats
import io.yuanbao.memory.api.RecallBundle
import io.yuanbao.memory.api.RecordReceipt
import io.yuanbao.memory.engine.CompactionEngine
import io.yuanbao.memory.engine.DecayEngine
import io.yuanbao.memory.learning.ConsolidationReport
import io.yuanbao.memory.learning.FeedbackKind
import io.yuanbao.memory.learning.FeedbackResult
import io.yuanbao.memory.learning.HeuristicExperienceLearner
import io.yuanbao.memory.learning.HeuristicExperienceVerifier
import io.yuanbao.memory.learning.LearningEngine
import io.yuanbao.memory.learning.LearningResult
import io.yuanbao.memory.learning.LearningStats
import io.yuanbao.memory.learning.Trajectory
import io.yuanbao.memory.longterm.LongTermStore
import io.yuanbao.memory.longterm.appsearch.AppSearchIndex
import io.yuanbao.memory.longterm.room.MEMORY_SCHEMA_VERSION
import io.yuanbao.memory.longterm.room.MemoryDatabase
import io.yuanbao.memory.longterm.room.MetaEntity
import io.yuanbao.memory.longterm.room.toModel
import io.yuanbao.memory.retrieval.ContextPacker
import io.yuanbao.memory.retrieval.RecallPipeline
import io.yuanbao.memory.shortterm.EventLogStore
import io.yuanbao.memory.shortterm.SlidingWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class HybridMemoryImpl(
    private val context: Context,
    private val config: MemoryConfig,
    embedder: Embedder?,
    private val extractor: FactExtractor,
    private val clock: MemoryClock
) : HybridMemory {

    private val db by lazy { MemoryDatabase.create(context.applicationContext, config.databaseName) }
    private val index by lazy { AppSearchIndex(context.applicationContext, config, embedder) }
    private val window = SlidingWindow(config)
    private val eventLog by lazy { EventLogStore(db, config.compaction) }
    private val store by lazy { LongTermStore(db, index, config.compaction) }
    private val decay by lazy { DecayEngine(config.decay) }
    private val packer = ContextPacker()
    private val compaction by lazy {
        CompactionEngine(config, extractor, clock, db, store, decay, packer)
    }
    private val learning by lazy {
        LearningEngine(
            config = config.learning,
            decayConfig = config.decay,
            verifier = HeuristicExperienceVerifier(config.learning),
            learner = HeuristicExperienceLearner(config.learning),
            db = db,
            store = store,
            decay = decay,
            clock = clock
        )
    }
    private val recallPipeline by lazy {
        RecallPipeline(config, db, index, window, decay, packer, clock)
    }

    override suspend fun record(interaction: Interaction): RecordReceipt =
        withContext(Dispatchers.IO) {
            ensureHydrated(interaction.scope)
            window.append(interaction)
            eventLog.append(interaction)
            RecordReceipt(interaction.id, maybeCompact(interaction.scope))
        }

    override suspend fun recordAll(interactions: List<Interaction>): List<RecordReceipt> =
        withContext(Dispatchers.IO) {
            if (interactions.isEmpty()) return@withContext emptyList()
            interactions.map { it.scope }.distinctBy { it.namespace }.forEach { ensureHydrated(it) }
            interactions.forEach { window.append(it) }
            eventLog.appendAll(interactions)
            val compactedScopes = interactions
                .map { it.scope }
                .distinctBy { it.namespace }
                .map { it to maybeCompact(it) }
                .toMap()
            interactions.map { RecordReceipt(it.id, compactedScopes[it.scope] ?: false) }
        }

    private suspend fun ensureHydrated(scope: MemoryScope) {
        if (window.isHydrated(scope)) return
        window.hydrate(scope, eventLog.recent(scope.namespace, config.shortTermCapacity))
    }

    override suspend fun hydrate(scope: MemoryScope) = withContext(Dispatchers.IO) {
        ensureHydrated(scope)
    }

    private suspend fun maybeCompact(scope: MemoryScope): Boolean {
        val stats = eventLog.pendingStats(scope.namespace)
        val should = stats.pendingCount >= config.compaction.minInteractions ||
            stats.pendingTokens >= config.compaction.rawTokenThreshold ||
            stats.pendingCount >= config.compaction.maxRawInteractions
        if (!should) return false
        return !compaction.compact(scope, force = false).noOp
    }

    override suspend fun putFact(fact: Fact) = putFacts(listOf(fact))

    override suspend fun putFacts(facts: List<Fact>) = withContext(Dispatchers.IO) {
        if (facts.isEmpty()) return@withContext
        store.upsertFacts(facts)
        facts.map { it.scope }.distinctBy { it.namespace }.forEach { refreshDigest(it) }
    }

    private suspend fun refreshDigest(scope: MemoryScope) {
        val ns = scope.namespace
        val digest = packer.indexDigest(
            db.factDao().topSalient(ns, config.retrieval.indexFacts).map { it.toModel() },
            config.retrieval.indexDigestMaxChars
        )
        val previous = db.metaDao().get(ns)
        db.metaDao().upsert(
            MetaEntity(
                scope = ns,
                lastCompactionMillis = previous?.lastCompactionMillis ?: clock.nowMillis(),
                indexDigest = digest,
                schemaVersion = MEMORY_SCHEMA_VERSION
            )
        )
    }

    override suspend fun alwaysOnContext(scope: MemoryScope): String =
        withContext(Dispatchers.IO) {
            val cached = db.metaDao().get(scope.namespace)?.indexDigest?.takeIf { it.isNotBlank() }
            val digest = cached ?: packer.indexDigest(
                db.factDao().topSalient(scope.namespace, config.retrieval.indexFacts).map { it.toModel() },
                config.retrieval.indexDigestMaxChars
            )
            packer.alwaysOn(digest)
        }

    override suspend fun recall(
        query: String,
        scope: MemoryScope,
        budgetTokens: Int?
    ): RecallBundle = withContext(Dispatchers.IO) {
        ensureHydrated(scope)
        recallPipeline.recall(query, scope, budgetTokens)
    }

    override suspend fun loadFact(scope: MemoryScope, factId: String): Fact? =
        withContext(Dispatchers.IO) {
            db.factDao().byId(scope.namespace, factId)?.toModel()
        }

    override suspend fun loadEpisode(scope: MemoryScope, episodeId: String) =
        withContext(Dispatchers.IO) {
            db.episodeDao().byId(scope.namespace, episodeId)?.toModel()
        }

    override suspend fun feedback(
        scope: MemoryScope,
        factId: String,
        kind: FeedbackKind
    ): FeedbackResult = withContext(Dispatchers.IO) {
        val result = learning.feedback(scope, factId, kind)
        if (result.changed) refreshDigest(scope)
        result
    }

    override suspend fun learn(trajectory: Trajectory): LearningResult =
        withContext(Dispatchers.IO) {
            val result = learning.learn(trajectory)
            if (result.factsUpserted.isNotEmpty() || result.promotedFactIds.isNotEmpty()) {
                refreshDigest(trajectory.scope)
            }
            result
        }

    override suspend fun consolidateNow(scope: MemoryScope): ConsolidationReport =
        withContext(Dispatchers.IO) {
            val report = learning.consolidateNow(scope)
            if (report.promoted.isNotEmpty()) refreshDigest(scope)
            report
        }

    override suspend fun learningStats(scope: MemoryScope): LearningStats =
        withContext(Dispatchers.IO) { learning.stats(scope) }

    override suspend fun forget(scope: MemoryScope, factId: String) =
        withContext(Dispatchers.IO) {
            store.deleteFacts(listOf(factId), scope)
            refreshDigest(scope)
        }

    override suspend fun forgetAll(scope: MemoryScope) = withContext(Dispatchers.IO) {
        val ns = scope.namespace
        store.deleteAllFacts(scope)
        db.interactionDao().deleteScope(ns)
        db.episodeDao().deleteScope(ns)
        db.metaDao().deleteScope(ns)
        db.trajectoryDao().deleteScope(ns)
        db.skillUsageDao().deleteScope(ns)
        db.feedbackDao().deleteScope(ns)
        window.clear(scope)
    }

    override suspend fun compactNow(scope: MemoryScope, force: Boolean) =
        withContext(Dispatchers.IO) {
            val report = compaction.compact(scope, force)
            // 即使 no-op 也刷新一次：进程重启 / 手工注入后 L1 可能是旧的。
            refreshDigest(scope)
            report
        }

    override suspend fun stats(scope: MemoryScope): MemoryStats =
        withContext(Dispatchers.IO) {
            val ns = scope.namespace
            val meta = db.metaDao().get(ns)
            val pending = db.interactionDao().pendingStats(ns)
            val factCount = db.factDao().count(ns)
            MemoryStats(
                rawInteractions = db.interactionDao().count(ns),
                uncompactedInteractions = pending.pendingCount,
                facts = factCount,
                episodes = db.episodeDao().count(ns),
                lastCompactionMillis = meta?.lastCompactionMillis,
                indexDigestChars = meta?.indexDigest?.length ?: 0,
                semanticIndexAvailable = runCatching { index.semanticAvailable() }.getOrDefault(false),
                pendingTokens = pending.pendingTokens.toInt(),
                // 查不到就返回 null，不要把「索引挂了」伪装成 0。
                indexDocumentCount = runCatching { index.documentCount(ns) }.getOrNull(),
                semanticDegraded = index.semanticDegraded,
                factLimitExceeded = factCount > config.maxFactsPerUser
            )
        }

    override fun close() {
        runCatching { db.close() }
        index.close()
    }
}
