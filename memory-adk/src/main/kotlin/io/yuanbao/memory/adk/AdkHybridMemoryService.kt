package io.yuanbao.memory.adk

import com.google.adk.memory.BaseMemoryService
import com.google.adk.memory.SearchMemoryResponse
import com.google.adk.sessions.Session
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Single
import io.yuanbao.memory.api.Fact
import io.yuanbao.memory.api.FactKind
import io.yuanbao.memory.api.HybridMemory
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.Namespace
import io.yuanbao.memory.learning.LearningResult
import io.yuanbao.memory.learning.Outcome

/**
 * 即插即用的 ADK MemoryService：
 *
 *   val memory = HybridMemory.create(context) { embedder = myOnDeviceEmbedder }
 *   val runner = Runner.builder()
 *       .memoryService(memory.asAdkMemoryService())
 *       ...
 *
 * 写入走混合分层记忆库（滑动窗口 + L4 事件日志 + 衰减蒸馏 + 学习管线），
 * 查询走 AppSearch 小索引按需召回，全程不碰云端。
 *
 * 只依赖 BaseMemoryService 的两个抽象方法，不调用任何版本相关的默认方法
 * （add_events_to_memory / add_memory 在 Java 各版本里不保证存在）。
 */
class AdkHybridMemoryService(
    private val memory: HybridMemory,
    private val compactOnIngest: Boolean = true,
    /** 命中为空时把 L1 小索引作为兜底注入，避免 Agent 完全失忆。 */
    private val injectIndexOnEmpty: Boolean = true
) : BaseMemoryService {

    override fun addSessionToMemory(session: Session): Completable = rxCompletable {
        val scope = MemoryScope(session.appName(), session.userId())
        val interactions = session.toInteractions()
        if (interactions.isNotEmpty()) {
            memory.recordAll(interactions)
        }
        if (compactOnIngest) {
            memory.compactNow(scope, force = false)
        }
    }

    override fun searchMemory(
        appName: String,
        userId: String,
        query: String
    ): Single<SearchMemoryResponse> = rxSingle {
        val bundle = memory.recall(query, MemoryScope(appName, userId))
        val entries = bundle.hits.map { it.toMemoryEntry() }
        val result = if (entries.isEmpty() && injectIndexOnEmpty) {
            listOf(indexEntry(bundle.alwaysOnContext))
        } else {
            entries
        }
        SearchMemoryResponse.builder().memories(result).build()
    }

    /** 增量写入：等价于较新 ADK 版本的 add_events_to_memory，但不 override 接口方法。 */
    fun addEventsToMemory(
        appName: String,
        userId: String,
        interactions: List<Interaction>
    ): Completable = rxCompletable {
        check(interactions.all { it.scope == MemoryScope(appName, userId) }) {
            "interaction scope must match (appName, userId)"
        }
        memory.recordAll(interactions)
    }

    /** 显式注入结构化事实，等价 add_memory 的手工版本。 */
    fun addFact(
        appName: String,
        userId: String,
        key: String,
        statement: String,
        kind: FactKind = FactKind.PREFERENCE,
        confidence: Double = 0.9
    ): Completable = rxCompletable {
        val scope = MemoryScope(appName, userId)
        val now = System.currentTimeMillis()
        memory.putFact(
            Fact(
                id = Namespace.factId(scope, key),
                scope = scope,
                key = key,
                statement = statement,
                kind = kind,
                confidence = confidence,
                salience = 0.8,
                createdAtMillis = now,
                updatedAtMillis = now,
                lastAccessedAtMillis = now,
                accessCount = 0,
                evidenceIds = emptyList()
            )
        )
    }

    /**
     * 学习闭环：一次 Runner 跑完后提交轨迹。
     * 只把带工具执行证据的成功轨迹蒸馏为 L3 SOP；达到里程碑时自动 Promotion 为 SKILL。
     */
    fun learnFromSession(
        session: Session,
        goal: String,
        outcome: Outcome,
        verified: Boolean = false,
        milestone: Boolean = false,
        toolEvidenceIds: List<String> = emptyList()
    ): Single<LearningResult> = rxSingle {
        // 先把原文落进 L4，保证轨迹的步骤可在 interactions 表回放。
        // 直接走 suspend 写入，避免在协程里 blockingAwait 占住线程。
        memory.recordAll(session.toInteractions())
        memory.learn(
            session.toTrajectory(
                goal = goal,
                outcome = outcome,
                verified = verified,
                milestone = milestone,
                toolEvidenceIds = toolEvidenceIds
            )
        )
    }
}

/** 一行接入 ADK Runner。 */
fun HybridMemory.asAdkMemoryService(
    compactOnIngest: Boolean = true
): BaseMemoryService = AdkHybridMemoryService(this, compactOnIngest)
