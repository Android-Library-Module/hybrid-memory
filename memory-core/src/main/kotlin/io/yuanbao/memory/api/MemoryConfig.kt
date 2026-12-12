package io.yuanbao.memory.api

import io.yuanbao.memory.learning.LearningConfig

/**
 * 全部参数都有端侧友好的默认值。存储上限、压缩阈值、衰减半衰期均可按设备档位覆盖。
 */
data class MemoryConfig(
    /** 短期滑动窗口：条数上限 */
    val shortTermCapacity: Int = 24,
    /** 短期滑动窗口：token 预算，超出即驱逐最旧（但仍进 L4 事件日志） */
    val shortTermTokenBudget: Int = 1200,
    val databaseName: String = "hybrid_memory.db",
    val appSearchDatabaseName: String = "hybrid_memory_index",
    /** 每用户事实硬上限，防止低端机无限增长 */
    val maxFactsPerUser: Int = 1500,
    /** L4 原始交互保留天数，超期只留 Episode 摘要 */
    val archiveTtlDays: Long = 180,
    val decay: DecayConfig = DecayConfig(),
    val compaction: CompactionConfig = CompactionConfig(),
    val retrieval: RetrievalConfig = RetrievalConfig(),
    val learning: LearningConfig = LearningConfig()
) {
    init {
        require(shortTermCapacity > 0)
        require(shortTermTokenBudget > 0)
        require(maxFactsPerUser > 0)
        require(archiveTtlDays > 0)
    }
}

/**
 * 指数衰减：salience(t) = base · 2^(-ageHours / halfLife) + 访问强化。
 * 硬约束（"不要..."）与固化技能有保底强度，不会因为久不提就忘掉安全边界。
 */
data class DecayConfig(
    val halfLifeHours: Double = 72.0,
    /** 每次召回的强化上限 */
    val maxAccessBoost: Double = 0.30,
    /** ln(1 + accessCount) 的系数 */
    val recallBoost: Double = 0.08,
    /** CONSTRAINT 的强度下限 */
    val hardFloor: Double = 0.15,
    /** SKILL 的强度下限 */
    val skillFloor: Double = 0.70,
    /** 低于此值的事实会被清理 */
    val evictionFloor: Double = 0.02,
    /** 召回时低于此值的事实不进入上下文 */
    val queryFloor: Double = 0.05
)

/** 冗余原始交互 -> 结构化事实的压缩阈值。 */
data class CompactionConfig(
    /** 未压缩交互达到多少条触发 */
    val minInteractions: Int = 12,
    /** 未压缩交互累计 token 达到多少触发 */
    val rawTokenThreshold: Int = 6000,
    /** 单次最多处理的原始交互 */
    val maxRawInteractions: Int = 256,
    /** 事实置信度下限，低于它的草稿只进 Episode 摘要 */
    val factConfidenceFloor: Double = 0.55,
    /** 新事实初始强度 */
    val initialSalience: Double = 0.60,
    /** 重复提及 / 更新时的强度增量 */
    val reinforcement: Double = 0.18,
    /**
     * 验证门：显式 cue（"记住/默认"）或重复 >=2 次才允许低置信度草稿（SOP/PROFILE）升级为 L2/L3。
     * PREFERENCE / CONSTRAINT / DECISION 属于用户主动陈述，置信度 0.80 = 自证线，一次即落库。
     */
    val requireValidation: Boolean = true,
    /** 同类型事实的 Jaccard 相似度阈值，超过则复用旧 key，避免近义重复 */
    val statementSimilarityThreshold: Double = 0.82,
    /** SQLite IN 子句参数上限的安全分块（Room 展开为绑定参数） */
    val idChunkSize: Int = 500
) {
    init { require(idChunkSize in 1..900) }
}

/** 按需召回：默认只注入 L0+L1，命中才取 L2/L3。 */
data class RetrievalConfig(
    val topK: Int = 8,
    /** AppSearch semanticSearch 的余弦相似度阈值 */
    val semanticThreshold: Double = 0.55,
    val lexicalFallback: Boolean = true,
    /** 检索全空时最多保底注入几条高 salience 事实，防止「以防万一」式噪声 */
    val salientFallbackCount: Int = 2,
    val contextTokenBudget: Int = 1200,
    /** L1 小索引最多展示多少条 key */
    val indexFacts: Int = 16,
    val indexDigestMaxChars: Int = 600,
    /** L4 Episode 摘要按需注入的条数上限（0 = 关闭） */
    val archiveEpisodeCount: Int = 2,
    val matchWeight: Double = 0.40,
    val salienceWeight: Double = 0.35,
    val recencyWeight: Double = 0.25,
    /** 固化 SKILL / L3 的额外加分 */
    val skillBoost: Double = 0.08
) {
    init {
        require(topK > 0)
        require(contextTokenBudget > 0)
        require(semanticThreshold in 0.0..1.0)
        require(salientFallbackCount >= 0)
        require(archiveEpisodeCount >= 0)
    }
}
