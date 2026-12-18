package io.yuanbao.memory.engine

import io.yuanbao.memory.api.CompactionReport
import io.yuanbao.memory.api.Episode
import io.yuanbao.memory.api.Fact
import io.yuanbao.memory.api.FactDraft
import io.yuanbao.memory.api.FactExtractor
import io.yuanbao.memory.api.FactKind
import io.yuanbao.memory.api.MemoryClock
import io.yuanbao.memory.api.MemoryConfig
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.Namespace
import io.yuanbao.memory.longterm.LongTermStore
import io.yuanbao.memory.longterm.room.MEMORY_SCHEMA_VERSION
import io.yuanbao.memory.longterm.room.MemoryDatabase
import io.yuanbao.memory.longterm.room.MetaEntity
import io.yuanbao.memory.longterm.room.toEntity
import io.yuanbao.memory.longterm.room.toModel
import io.yuanbao.memory.retrieval.ContextPacker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * 把冗余的原始交互压缩成结构化事实：
 * 1) 全量衰减一遍已有事实，清理低于 evictionFloor 的；
 * 2) 抽取草稿，按稳定 key / 近义相似度去重，合并证据；
 * 3) 生成 Episode 摘要并把原始交互标记为 compacted；
 * 4) 只把事实写入 AppSearch 小索引，刷新 L1 摘要，裁剪存储上限。
 *
 * 约束：L4 原文只追加不改写；L2/L3 只在验证通过后落地。
 */
internal class CompactionEngine(
    private val config: MemoryConfig,
    private val extractor: FactExtractor,
    private val clock: MemoryClock,
    private val db: MemoryDatabase,
    private val store: LongTermStore,
    private val decay: DecayEngine,
    private val packer: ContextPacker
) {
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun compact(scope: MemoryScope, force: Boolean): CompactionReport =
        withContext(Dispatchers.IO) {
            locks.getOrPut(scope.namespace) { Mutex() }.withLock {
                compactLocked(scope, force)
            }
        }

    private suspend fun compactLocked(scope: MemoryScope, force: Boolean): CompactionReport {
        val now = clock.nowMillis()
        val ns = scope.namespace
        val stats = db.interactionDao().pendingStats(ns)
        if (!force && stats.pendingCount < config.compaction.minInteractions &&
            stats.pendingTokens < config.compaction.rawTokenThreshold
        ) {
            return CompactionReport(0, 0, 0, 0, 0, null, "no-op: below thresholds")
        }

        val pending = db.interactionDao()
            .uncompacted(ns, config.compaction.maxRawInteractions)
            .map { it.toModel() }
        if (pending.isEmpty()) {
            return CompactionReport(0, 0, 0, 0, 0, null, "no-op: nothing pending")
        }

        val extraction = extractor.extract(pending, scope)

        // 1) 衰减 + 淘汰
        val existing = db.factDao().all(ns).map { it.toModel() }
        val decayed = existing.map { decay.applyDecay(it, now) }
        val byKey = decayed.associateBy { it.key }.toMutableMap()
        val retiredIds = LinkedHashSet<String>()
        decayed.filter { decay.shouldEvict(it, now) }.forEach {
            retiredIds += it.id
            byKey.remove(it.key)
        }

        // 1b) 衰减结果必须落盘，否则 salience 永远不变（只有召回命中才强化）。
        // 只写 Room，不重建 AppSearch 索引，避免每次压缩都重算 embedding。
        val survivors = decayed.filter { !retiredIds.contains(it.id) }
        if (survivors.isNotEmpty()) {
            db.factDao().upsertAll(survivors.map { it.toEntity() })
        }

        // 2) 草稿 -> 事实（动态去重 / 覆盖 / 纠正）
        val changed = ArrayList<Fact>()
        val episodeFactIds = LinkedHashSet<String>()

        for (draft in extraction.facts) {
            // 每次都从当前 byKey 查找：同批草稿之间也能互相去重。
            val similar = findSimilar(byKey.values.toList(), draft)
            val previous = byKey[draft.key] ?: similar
            val key = previous?.key ?: draft.key

            // 纠正型语句：先退休同类型的旧事实，再落新事实。
            draft.supersedesKey?.let { prefix ->
                val old = byKey.entries.firstOrNull { it.key.startsWith(prefix) }?.value
                if (old != null && old.id != previous?.id) {
                    retiredIds += old.id
                    byKey.remove(old.key)
                }
            }

            val fact = if (previous == null) {
                Fact(
                    id = Namespace.factId(scope, key),
                    scope = scope,
                    key = key,
                    statement = draft.statement,
                    kind = draft.kind,
                    confidence = draft.confidence,
                    salience = config.compaction.initialSalience,
                    createdAtMillis = now,
                    updatedAtMillis = now,
                    lastAccessedAtMillis = now,
                    accessCount = 0,
                    evidenceIds = draft.evidenceIds.takeLast(20)
                )
            } else {
                previous.copy(
                    statement = draft.statement,
                    confidence = max(previous.confidence, draft.confidence),
                    salience = min(1.0, decay.effective(previous, now) + config.compaction.reinforcement),
                    updatedAtMillis = now,
                    lastAccessedAtMillis = now,
                    accessCount = previous.accessCount + 1,
                    evidenceIds = (previous.evidenceIds + draft.evidenceIds).distinct().takeLast(20),
                    revision = previous.revision + 1,
                    supersededBy = null
                )
            }
            changed += fact
            byKey[key] = fact
            episodeFactIds += fact.id
        }

        // 退休的事实一次性删（Room + AppSearch 同步），避免逐条 IO。
        if (retiredIds.isNotEmpty()) store.deleteFacts(retiredIds.toList(), scope)
        if (changed.isNotEmpty()) store.upsertFacts(changed)

        // 3) Episode 摘要 + 标记原始交互已压缩
        val noiseCount = extraction.noiseIds.size
        val summary = buildString {
            append(extraction.episodeSummary ?: "已压缩 ${pending.size} 条交互；细节见 L4 原始事件日志。")
            if (noiseCount > 0) append(" 已过滤 ").append(noiseCount).append(" 条寒暄/噪声。")
        }
        val episode = Episode(
            id = Namespace.episodeId(scope, pending.first().sessionId, now),
            scope = scope,
            sessionId = pending.first().sessionId,
            summary = summary,
            createdAtMillis = now,
            interactionIds = pending.map { it.id },
            factIds = episodeFactIds.toList()
        )
        db.episodeDao().upsert(episode.toEntity())
        db.interactionDao().let { dao ->
            pending.map { it.id }.chunked(config.compaction.idChunkSize).forEach { chunk ->
                dao.markCompacted(ns, chunk, episode.id)
            }
        }

        // 4) 存储上限与归档 TTL
        enforceFactLimit(scope, changed.map { it.id })
        db.interactionDao().pruneArchive(ns, now - config.archiveTtlDays * 86_400_000L)

        val digest = packer.indexDigest(
            db.factDao().topSalient(ns, config.retrieval.indexFacts).map { it.toModel() },
            config.retrieval.indexDigestMaxChars
        )
        db.metaDao().upsert(MetaEntity(ns, now, digest, MEMORY_SCHEMA_VERSION))

        return CompactionReport(
            processedInteractions = pending.size,
            draftsSeen = extraction.facts.size,
            factsUpserted = changed.size,
            factsEvicted = retiredIds.size,
            noiseInteractions = noiseCount,
            episodeId = episode.id,
            reason = if (force) "forced" else "threshold"
        )
    }

    private suspend fun enforceFactLimit(scope: MemoryScope, justUpserted: List<String>) {
        val all = db.factDao().all(scope.namespace)
        if (all.size <= config.maxFactsPerUser) return
        val protectedIds = justUpserted.toHashSet()
        val victims = all
            .filter { it.id !in protectedIds && it.kind !in setOf(FactKind.CONSTRAINT.name, FactKind.SKILL.name) }
            .sortedBy { it.salience }
            .take(all.size - config.maxFactsPerUser)
            .map { it.id }
        if (victims.isNotEmpty()) store.deleteFacts(victims, scope)
    }

    private fun findSimilar(active: List<Fact>, draft: FactDraft): Fact? =
        active.firstOrNull {
            it.kind == draft.kind &&
                jaccard(it.statement, draft.statement) >= config.compaction.statementSimilarityThreshold
        }

    private fun bigrams(text: String): Set<String> {
        val clean = text.lowercase().replace(Regex("[\\p{P}\\p{S}\\s]"), "")
        if (clean.length < 2) return setOf(clean)
        return (0 until clean.length - 1).map { clean.substring(it, it + 2) }.toSet()
    }

    private fun jaccard(a: String, b: String): Double {
        val x = bigrams(a)
        val y = bigrams(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        val union = (x + y).toSet().size
        return x.intersect(y).size.toDouble() / union
    }
}
