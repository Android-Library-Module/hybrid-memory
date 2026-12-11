package io.yuanbao.memory.learning

import io.yuanbao.memory.api.DecayConfig
import io.yuanbao.memory.api.Fact
import io.yuanbao.memory.api.FactKind
import io.yuanbao.memory.api.MemoryClock
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.Namespace
import io.yuanbao.memory.engine.DecayEngine
import io.yuanbao.memory.longterm.LongTermStore
import io.yuanbao.memory.longterm.room.MemoryDatabase
import io.yuanbao.memory.longterm.room.SkillUsageEntity
import io.yuanbao.memory.longterm.room.TrajectoryEntity
import io.yuanbao.memory.longterm.room.FeedbackEntity
import io.yuanbao.memory.longterm.room.toModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * GA 式「学习 / 自进化」管线：
 * L4 轨迹 → 验证门（无执行无记忆）→ 里程碑整合 → L3 SOP 蒸馏
 * → 复用计数 → Promotion 为 SKILL → 反馈强化/弱化 → 失败升级。
 *
 * 轨迹表只做审计，不把原文上浮；所有 L2/L3 写入都经 LongTermStore 双写，
 * 与压缩引擎共用同一份事实表、同一套衰减规则，避免两套记忆打架。
 */
internal class LearningEngine(
    private val config: LearningConfig,
    private val decayConfig: DecayConfig,
    private val verifier: ExperienceVerifier,
    private val learner: ExperienceLearner,
    private val db: MemoryDatabase,
    private val store: LongTermStore,
    private val decay: DecayEngine,
    private val clock: MemoryClock
) {
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun learn(trajectory: Trajectory): LearningResult =
        withContext(Dispatchers.IO) {
            locks.getOrPut(trajectory.scope.namespace) { Mutex() }.withLock {
                learnLocked(trajectory)
            }
        }

    private suspend fun learnLocked(t: Trajectory): LearningResult {
        val ns = t.scope.namespace
        val now = clock.nowMillis()
        val verification = verifier.verify(t)

        // 1) L4 轨迹落库（幂等，重复触发不产生重复 SOP）
        db.trajectoryDao().insertIgnoringExisting(
            TrajectoryEntity(
                id = t.id,
                scope = ns,
                appName = t.scope.appName,
                userId = t.scope.userId,
                sessionId = t.sessionId,
                goal = t.goal,
                outcome = t.outcome.name,
                verified = verification.verified,
                milestone = t.milestone,
                stepCount = t.steps.size,
                timestampMillis = t.timestampMillis,
                verificationReason = verification.reason
            )
        )

        // 2) 同目标历史轨迹；步骤从 L4 原文回放（轨迹表只存审计元数据）。
        val history = db.trajectoryDao()
            .byGoal(ns, t.goal, config.maxTrajectoriesPerUser)
            .filter { it.id != t.id }
            .map { entity ->
                val steps = db.interactionDao()
                    .bySession(ns, entity.sessionId, 64)
                    .map { row ->
                        TrajectoryStep(
                            interactionId = row.id,
                            role = runCatching { io.yuanbao.memory.api.Role.valueOf(row.role) }
                                .getOrDefault(io.yuanbao.memory.api.Role.AGENT),
                            text = row.text,
                            // 已验证轨迹视为携带执行证据；蒸馏器只按步骤文本投票。
                            succeeded = if (entity.verified) true else null
                        )
                    }
                Trajectory(
                    id = entity.id,
                    scope = t.scope,
                    sessionId = entity.sessionId,
                    goal = entity.goal,
                    outcome = runCatching { Outcome.valueOf(entity.outcome) }.getOrDefault(Outcome.PARTIAL),
                    steps = steps,
                    timestampMillis = entity.timestampMillis,
                    verified = entity.verified,
                    milestone = entity.milestone
                )
            }

        // 3) 蒸馏（只有验证通过的轨迹才可能产生 SOP）
        val distillation = learner.distill(t.scope, history, t, verification)

        // 4) 落地 L3 事实
        val facts = ArrayList<Fact>()
        for (sop in distillation.sops) {
            facts += buildFact(t, sop.key, sop.statement, FactKind.SOP, sop.confidence, sop.evidenceIds, now)
        }
        for (c in distillation.failureCases) {
            facts += buildFact(t, c.key, c.statement, FactKind.FAILURE_CASE, 0.75, c.evidenceIds, now)
        }
        if (facts.isNotEmpty()) store.upsertFacts(facts)

        // 5) 复用计数：成功轨迹让对应 SOP 计数 +1，失败让 failureCount +1
        for (f in facts.filter { it.kind == FactKind.SOP }) {
            observe(f.id, ns, t.sessionId, success = verification.verified, now = now)
        }

        // 6) 里程碑触发整合（也按固定条数兜底，避免 L4 无限膨胀）
        val verifiedCount = db.trajectoryDao().verifiedCount(ns)
        val milestone = t.milestone ||
            (verifiedCount > 0 && verifiedCount % config.milestoneEveryNTrajectories == 0)
        val promoted = if (milestone) consolidateLocked(t.scope) else emptyList()

        pruneTrajectories(ns)

        return LearningResult(
            trajectoryId = t.id,
            accepted = verification.verified || distillation.failureCases.isNotEmpty(),
            verified = verification.verified,
            factsUpserted = facts.map { it.id },
            promotedFactIds = promoted,
            escalation = verification.escalation,
            reason = distillation.reason
        )
    }

    private suspend fun buildFact(
        t: Trajectory,
        key: String,
        statement: String,
        kind: FactKind,
        confidence: Double,
        evidence: List<String>,
        now: Long
    ): Fact {
        val previous = runCatching {
            db.factDao().byKey(t.scope.namespace, key)
        }.getOrNull()?.toModel()
        val base = previous ?: Fact(
            id = Namespace.factId(t.scope, key),
            scope = t.scope,
            key = key,
            statement = statement,
            kind = kind,
            confidence = confidence,
            salience = 0.65,
            createdAtMillis = now,
            updatedAtMillis = now,
            lastAccessedAtMillis = now,
            accessCount = 0,
            evidenceIds = evidence.takeLast(24)
        )
        // SOP 被再次验证：强化 + 证据合并；SKILL 已固化则只更新证据，不降回 SOP。
        return if (previous == null) base else {
            val keepKind = if (previous.kind == FactKind.SKILL) FactKind.SKILL else kind
            previous.copy(
                statement = statement,
                kind = keepKind,
                confidence = max(previous.confidence, confidence),
                salience = min(1.0, decay.effective(previous, now) + config.adoptedBoost / 2),
                updatedAtMillis = now,
                lastAccessedAtMillis = now,
                accessCount = previous.accessCount + 1,
                evidenceIds = (previous.evidenceIds + evidence).distinct().takeLast(24),
                revision = previous.revision + 1
            )
        }
    }

    private suspend fun observe(factId: String, ns: String, sessionId: String, success: Boolean, now: Long) {
        val dao = db.skillUsageDao()
        val old = dao.byId(factId)
        val sessions = (old?.sessionIdsCsv?.split(",")?.filter { it.isNotBlank() }?.toSet() ?: emptySet()) + sessionId
        dao.upsert(
            SkillUsageEntity(
                factId = factId,
                scope = ns,
                successCount = (old?.successCount ?: 0) + if (success) 1 else 0,
                failureCount = (old?.failureCount ?: 0) + if (!success) 1 else 0,
                sessionIdsCsv = sessions.toList().takeLast(32).joinToString(","),
                lastUsedAtMillis = now,
                stage = old?.stage ?: SkillStage.CANDIDATE.name
            )
        )
    }

    suspend fun consolidateNow(scope: MemoryScope): ConsolidationReport =
        withContext(Dispatchers.IO) {
            locks.getOrPut(scope.namespace) { Mutex() }.withLock {
                val promoted = consolidateLocked(scope)
                ConsolidationReport(
                    inspected = db.skillUsageDao().count(scope.namespace),
                    promoted = promoted,
                    reason = if (promoted.isEmpty()) "no promotion" else "milestone"
                )
            }
        }

    /** Promotion：跨 session 成功复用达标 → SOP 固化为 SKILL（半衰期极长、免淘汰）。 */
    private suspend fun consolidateLocked(scope: MemoryScope): List<String> {
        val ns = scope.namespace
        val now = clock.nowMillis()
        val promoted = ArrayList<String>()
        for (usage in db.skillUsageDao().all(ns)) {
            if (usage.stage == SkillStage.SKILL.name) continue
            val sessions = usage.sessionIdsCsv.split(",").filter { it.isNotBlank() }.toSet()
            val eligible = usage.successCount >= config.promotionSuccessCount &&
                sessions.size >= config.minDistinctSessionsForSkill
            if (!eligible) continue
            val fact = db.factDao().byId(ns, usage.factId)?.toModel() ?: continue
            if (fact.kind == FactKind.SKILL) continue
            val upgraded = fact.copy(
                kind = FactKind.SKILL,
                salience = max(decayConfig.skillFloor, decay.effective(fact, now)),
                updatedAtMillis = now,
                lastAccessedAtMillis = now,
                revision = fact.revision + 1
            )
            store.upsertFacts(listOf(upgraded))
            db.skillUsageDao().upsert(usage.copy(stage = SkillStage.SKILL.name, lastUsedAtMillis = now))
            promoted += upgraded.id
        }
        return promoted
    }

    suspend fun feedback(scope: MemoryScope, factId: String, kind: FeedbackKind): FeedbackResult =
        withContext(Dispatchers.IO) {
            locks.getOrPut(scope.namespace) { Mutex() }.withLock {
                val now = clock.nowMillis()
                val entity = db.factDao().byId(scope.namespace, factId)
                    ?: return@withLock FeedbackResult(factId, 0.0, 0.0, false)
                val fact = entity.toModel()
                val before = decay.effective(fact, now)
                val after = when (kind) {
                    FeedbackKind.ADOPTED -> min(1.0, before + config.adoptedBoost)
                    FeedbackKind.IGNORED -> max(0.0, before * config.ignoredPenalty)
                    FeedbackKind.FAILED -> max(0.0, before * config.failedPenalty)
                    FeedbackKind.CORRECTED -> 0.0
                }
                val updated = fact.copy(
                    salience = after,
                    updatedAtMillis = now,
                    lastAccessedAtMillis = now,
                    accessCount = fact.accessCount + if (kind == FeedbackKind.ADOPTED) 1 else 0
                )
                store.upsertFacts(listOf(updated))
                db.feedbackDao().insert(
                    FeedbackEntity(
                        scope = scope.namespace,
                        factId = factId,
                        kind = kind.name,
                        timestampMillis = now
                    )
                )
                if (kind == FeedbackKind.FAILED || kind == FeedbackKind.CORRECTED) {
                    val usage = db.skillUsageDao().byId(factId)
                    if (usage != null) {
                        db.skillUsageDao().upsert(
                            usage.copy(
                                failureCount = usage.failureCount + 1,
                                // 连续失败会降级：SKILL -> VERIFIED，重新积累复用证据
                                stage = if (kind == FeedbackKind.CORRECTED) SkillStage.CANDIDATE.name else usage.stage,
                                lastUsedAtMillis = now
                            )
                        )
                    }
                }
                FeedbackResult(factId, before, after, true)
            }
        }

    suspend fun stats(scope: MemoryScope): LearningStats = withContext(Dispatchers.IO) {
        val ns = scope.namespace
        val facts = db.factDao().all(ns).map { it.toModel() }
        LearningStats(
            trajectories = db.trajectoryDao().count(ns),
            verifiedTrajectories = db.trajectoryDao().verifiedCount(ns),
            sopFacts = facts.count { it.kind == FactKind.SOP },
            skillFacts = facts.count { it.kind == FactKind.SKILL },
            failureCaseFacts = facts.count { it.kind == FactKind.FAILURE_CASE },
            adoptedFeedback = db.feedbackDao().countByKind(ns, FeedbackKind.ADOPTED.name),
            ignoredFeedback = db.feedbackDao().countByKind(ns, FeedbackKind.IGNORED.name)
        )
    }

    private suspend fun pruneTrajectories(ns: String) {
        val total = db.trajectoryDao().count(ns)
        if (total > config.maxTrajectoriesPerUser) {
            db.trajectoryDao().pruneOldest(ns, total - config.maxTrajectoriesPerUser)
        }
    }
}
