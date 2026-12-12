package io.yuanbao.memory.retrieval

import io.yuanbao.memory.api.FactKind
import io.yuanbao.memory.api.MemoryClock
import io.yuanbao.memory.api.MemoryConfig
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.RecallBundle
import io.yuanbao.memory.api.RecallHit
import io.yuanbao.memory.api.RecallSource
import io.yuanbao.memory.api.TokenEstimator
import io.yuanbao.memory.api.escapeLike
import io.yuanbao.memory.engine.DecayEngine
import io.yuanbao.memory.longterm.appsearch.AppSearchIndex
import io.yuanbao.memory.longterm.room.MemoryDatabase
import io.yuanbao.memory.longterm.room.toEntity
import io.yuanbao.memory.longterm.room.toModel
import io.yuanbao.memory.shortterm.SlidingWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max

/**
 * 查询 -> 小索引 -> 重排 -> 预算打包。
 * 绝不把完整历史塞进上下文：只有命中的 L2/L3 事实正文会进入 packedContext。
 */
internal class RecallPipeline(
    private val config: MemoryConfig,
    private val db: MemoryDatabase,
    private val index: AppSearchIndex,
    private val window: SlidingWindow,
    private val decay: DecayEngine,
    private val packer: ContextPacker,
    private val clock: MemoryClock
) {
    private data class Candidate(
        var score: Double,
        val source: RecallSource,
        val reasons: MutableList<String>
    )

    suspend fun recall(
        query: String,
        scope: MemoryScope,
        budgetOverride: Int?
    ): RecallBundle = withContext(Dispatchers.IO) {
        val now = clock.nowMillis()
        val ns = scope.namespace
        val budget = (budgetOverride ?: config.retrieval.contextTokenBudget).coerceAtLeast(1)
        val facts = db.factDao().all(ns).map { it.toModel() }
        // 索引被 forceOverride 重建过时，先用 Room 真源把索引灌回去，避免语义检索永久空转。
        if (index.requiresRebuild) {
            runCatching { index.rebuild(facts) }
        }
        val byId = facts.associateBy { it.id }
        val candidates = LinkedHashMap<String, Candidate>()

        fun add(id: String, rawScore: Double, source: RecallSource, reason: String) {
            val score = rawScore.coerceIn(0.0, 1.0)
            val existing = candidates[id]
            if (existing == null) {
                candidates[id] = Candidate(score, source, mutableListOf(reason))
            } else {
                existing.score = max(existing.score, score)
                existing.reasons += reason
            }
        }

        var semanticEnabled = false
        if (runCatching { index.semanticAvailable() }.getOrDefault(false)) {
            runCatching {
                index.semanticSearch(
                    scope = scope,
                    query = query,
                    topK = config.retrieval.topK * 2,
                    threshold = config.retrieval.semanticThreshold
                )
            }.onSuccess { hits ->
                semanticEnabled = true
                hits.forEach { add(it.factId, it.score, it.source, "semantic") }
            }
        }

        if (candidates.isEmpty() && config.retrieval.lexicalFallback) {
            runCatching {
                index.lexicalSearch(scope, query, config.retrieval.topK * 2)
            }.onSuccess { hits ->
                hits.forEach { add(it.factId, it.score, it.source, "lexical") }
            }
        }

        // 索引为空 / 设备降级时的 Room 兜底，严格收敛：
        // 只做带转义的 LIKE，且最多补 salientFallbackCount 条高价值事实，
        // 避免「以防万一」把无关偏好塞进上下文。
        if (candidates.isEmpty()) {
            val safeQuery = escapeLike(query)
            if (safeQuery.isNotBlank()) {
                runCatching {
                    db.factDao().searchText(ns, safeQuery, config.retrieval.topK * 2)
                }.onSuccess { rows ->
                    rows.forEach { add(it.id, 0.35, RecallSource.ARCHIVE, "room-like") }
                }
            }
            if (candidates.isEmpty() && config.retrieval.salientFallbackCount > 0) {
                db.factDao().topSalient(ns, config.retrieval.salientFallbackCount).forEach {
                    add(it.id, 0.18, RecallSource.SALIENT, "salient-fallback")
                }
            }
        }

        val scored = candidates.mapNotNull { (id, c) ->
            val original = byId[id] ?: return@mapNotNull null
            val live = decay.applyDecay(original, now)
            if (live.salience < config.decay.queryFloor) return@mapNotNull null
            val ageHours = max(0.0, (now - live.updatedAtMillis) / 3_600_000.0)
            val recency = 1.0 / (1.0 + ageHours / 24.0)
            val kindBoost = if (live.kind == FactKind.SKILL || live.kind == FactKind.SOP) {
                config.retrieval.skillBoost
            } else 0.0
            val score = c.score * config.retrieval.matchWeight +
                live.salience * config.retrieval.salienceWeight +
                recency * config.retrieval.recencyWeight + kindBoost
            RecallHit(live, score, c.source, c.reasons.joinToString("+"))
        }
            .sortedByDescending { it.score }
            .take(config.retrieval.topK)

        // 命中即强化：越用越记得。AppSearch 的静态 document score 不随每次召回重写，
        // 重排时已把 salience 计入，避免每次检索都重算 embedding。
        val reinforced = scored.map { it.copy(fact = decay.reinforce(it.fact, now)) }
        if (reinforced.isNotEmpty()) {
            db.factDao().upsertAll(reinforced.map { it.fact.toEntity() })
        }

        val cachedDigest = db.metaDao().get(ns)?.indexDigest?.takeIf { it.isNotBlank() }
        val digest = cachedDigest ?: packer.indexDigest(
            db.factDao().topSalient(ns, config.retrieval.indexFacts).map { it.toModel() },
            config.retrieval.indexDigestMaxChars
        )
        val alwaysOn = packer.alwaysOn(digest)

        // L4 摘要：查得到才注入，查不到不影响主链路。
        val episodes = runCatching {
            val safeQuery = escapeLike(query)
            if (safeQuery.isBlank()) {
                db.episodeDao().recent(ns, config.retrieval.archiveEpisodeCount)
            } else {
                db.episodeDao().searchText(ns, safeQuery, config.retrieval.archiveEpisodeCount)
            }
        }.getOrDefault(emptyList()).map { it.toModel() }

        val working = packer.packWorking(window.snapshot(scope), budget / 3)
        val archive = packer.packArchive(episodes, (budget / 4).coerceAtLeast(1))
        val remaining = (budget - TokenEstimator.estimate(working) - TokenEstimator.estimate(archive))
            .coerceAtLeast(budget / 2)
        val onDemand = packer.packOnDemand(reinforced, remaining)
        val packed = packer.combine(working, archive, onDemand, budget)

        RecallBundle(
            hits = reinforced,
            alwaysOnContext = alwaysOn,
            workingContext = working,
            onDemandContext = onDemand,
            packedContext = packed,
            budgetTokens = budget,
            usedTokens = TokenEstimator.estimate(packed),
            semanticEnabled = semanticEnabled,
            episodes = episodes
        )
    }
}
