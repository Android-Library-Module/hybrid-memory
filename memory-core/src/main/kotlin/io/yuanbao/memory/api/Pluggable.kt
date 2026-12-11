package io.yuanbao.memory.api

/** 可注入时钟，便于测试与确定性回放。 */
interface MemoryClock {
    fun nowMillis(): Long
}

object SystemMemoryClock : MemoryClock {
    override fun nowMillis(): Long = System.currentTimeMillis()
}

/**
 * 端侧向量化器。核心库不绑定任何模型：
 * 可接 Gemini Nano / ML Kit GenAI Embeddings / 本地 MiniLM / 甚至纯哈希特征。
 * signature 用于隔离不同模型的向量空间；换模型时应强制重建索引。
 */
interface Embedder {
    val signature: String
    val dimension: Int
    suspend fun embed(texts: List<String>): List<FloatArray>
    fun isAvailable(): Boolean = true
}

/**
 * 事实抽取 / 摘要器。默认实现是完全离线的规则版 HeuristicFactExtractor；
 * 想用端侧 LLM 时替换此处即可，压缩与衰减引擎不用改。
 */
interface FactExtractor {
    suspend fun extract(interactions: List<Interaction>, scope: MemoryScope): ExtractionResult
}

/** 一条待落地的事实草稿。key 是稳定键，用于去重与覆盖。 */
data class FactDraft(
    val key: String,
    val statement: String,
    val kind: FactKind,
    val confidence: Double,
    val evidenceIds: List<String>,
    /** 显式记忆指令（"记住/以后默认"），可跳过重复验证 */
    val explicit: Boolean = false,
    /** 纠正型语句：把旧 key 的事实标记为被替代 */
    val supersedesKey: String? = null
)

data class ExtractionResult(
    val facts: List<FactDraft>,
    val episodeSummary: String?,
    /** 被判定为寒暄/噪声、不进入长期记忆的交互 id */
    val noiseIds: List<String> = emptyList()
)
