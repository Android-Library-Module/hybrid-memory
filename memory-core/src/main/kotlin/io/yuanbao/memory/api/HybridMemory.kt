package io.yuanbao.memory.api

import android.content.Context
import io.yuanbao.memory.core.HybridMemoryImpl
import io.yuanbao.memory.engine.HeuristicFactExtractor
import io.yuanbao.memory.learning.ConsolidationReport
import io.yuanbao.memory.learning.FeedbackKind
import io.yuanbao.memory.learning.FeedbackResult
import io.yuanbao.memory.learning.LearningResult
import io.yuanbao.memory.learning.LearningStats
import io.yuanbao.memory.learning.Trajectory

/**
 * 混合分层记忆库门面。
 *
 * 设计原则（借鉴 GenericAgent / GA 的 "Keep a small index, recall relevant
 * facts and procedures on demand"）：
 * - alwaysOnContext() 只返回 L0 元规则 + L1 小索引，体量恒定；
 * - recall() 才按查询去 AppSearch 取 L2/L3 命中事实，并按 token 预算打包；
 * - record() 写滑动窗口 + L4 事件日志，达到阈值自动衰减/蒸馏/压缩；
 * - learn() 走「验证门 → 里程碑整合 → SOP → SKILL」的学习管线；
 * - 不依赖云端、不依赖 ADK；ADK 适配在 :memory-adk 模块。
 */
interface HybridMemory {

    suspend fun record(interaction: Interaction): RecordReceipt

    suspend fun recordAll(interactions: List<Interaction>): List<RecordReceipt>

    /** 显式写入一条结构化事实（等价 ADK add_memory 的手工注入口）。 */
    suspend fun putFact(fact: Fact)

    suspend fun putFacts(facts: List<Fact>)

    /** L0 + L1 常驻内容，可直接拼进 system prompt。 */
    suspend fun alwaysOnContext(scope: MemoryScope): String

    /** 按需召回：返回紧凑上下文而非完整历史。 */
    suspend fun recall(
        query: String,
        scope: MemoryScope,
        budgetTokens: Int? = null
    ): RecallBundle

    /** L2/L3 精确读取：知道 factId 才加载正文。 */
    suspend fun loadFact(scope: MemoryScope, factId: String): Fact?

    /** L4 长程回查：拿到 Episode 摘要后可再按 interactionIds 回查原文。 */
    suspend fun loadEpisode(scope: MemoryScope, episodeId: String): Episode?

    /** 召回命中后回传采纳信号：强化 / 弱化 / 标记纠正。 */
    suspend fun feedback(scope: MemoryScope, factId: String, kind: FeedbackKind): FeedbackResult

    /**
     * 学习入口：提交一条任务轨迹。只有带执行证据且成功的轨迹才可能蒸馏出 L3 SOP；
     * 失败轨迹只沉淀恢复策略。milestone=true 会立即触发整合与 Promotion。
     */
    suspend fun learn(trajectory: Trajectory): LearningResult

    /** 手动触发整合（建议空闲 / 充电时调，或由 learn 的里程碑自动触发）。 */
    suspend fun consolidateNow(scope: MemoryScope): ConsolidationReport

    suspend fun learningStats(scope: MemoryScope): LearningStats

    /** 进程重启后从 L4 恢复短期窗口；内部幂等，可安全重复调用。 */
    suspend fun hydrate(scope: MemoryScope)

    suspend fun forget(scope: MemoryScope, factId: String)

    /** 合规删除：清掉该 app/user 的全部 Room 行与 AppSearch 文档。 */
    suspend fun forgetAll(scope: MemoryScope)

    /** 建议在空闲 / 充电 / 会话结束时由宿主主动调用一次。 */
    suspend fun compactNow(scope: MemoryScope, force: Boolean = false): CompactionReport

    suspend fun stats(scope: MemoryScope): MemoryStats

    fun close()

    companion object {
        fun create(context: Context, block: HybridMemoryBuilder.() -> Unit = {}): HybridMemory =
            HybridMemoryBuilder()
                .apply { this.context = context.applicationContext }
                .apply(block)
                .build()
    }
}

class HybridMemoryBuilder {
    var context: Context? = null
    var config: MemoryConfig = MemoryConfig()
    var embedder: Embedder? = null
    var extractor: FactExtractor? = null
    var clock: MemoryClock = SystemMemoryClock

    fun build(): HybridMemory {
        val ctx = requireNotNull(context) { "context is required" }
        return HybridMemoryImpl(
            context = ctx,
            config = config,
            embedder = embedder,
            extractor = extractor ?: HeuristicFactExtractor(config.compaction),
            clock = clock
        )
    }
}
