package io.yuanbao.memory.api

import java.security.MessageDigest
import kotlin.math.max

/** 交互角色。 */
enum class Role { USER, AGENT, TOOL, SYSTEM }

/** 与 GenericAgent / GA 的 L0-L4 术语对齐，便于和论文/其他实现对照。 */
enum class MemoryLayer { L0_META, L1_INDEX, L2_FACT, L3_SOP, L4_ARCHIVE }

/**
 * 结构化事实类型。SOP / SKILL / FAILURE_CASE 走 L3，其余走 L2。
 * SKILL 是 SOP 经复用验证后固化出的「可执行资产」，衰减极慢、免淘汰。
 */
enum class FactKind {
    PREFERENCE, PROFILE, DECISION, SOP, SKILL, FAILURE_CASE, CONSTRAINT, ENTITY, OPEN_ITEM
}

/** 一次命中的来源，便于排查「为什么召回不到」。 */
enum class RecallSource { SHORT_TERM, SEMANTIC, LEXICAL, SALIENT, ARCHIVE, LEARNED }

/**
 * 租户隔离键。所有 Room 行、AppSearch namespace 都带 scope.namespace，
 * 不同 app / user 之间不会串记忆。
 */
data class MemoryScope(val appName: String, val userId: String) {
    init {
        require(appName.isNotBlank()) { "appName must not be blank" }
        require(userId.isNotBlank()) { "userId must not be blank" }
    }
    val namespace: String get() = Namespace.of(appName, userId)
}

object Namespace {
    fun of(appName: String, userId: String): String =
        "hm_" + sha256("$appName\u0000$userId").take(16)

    /** 稳定 key -> 稳定 fact id，保证重复蒸馏是 upsert 而不是插入重复行。 */
    fun factId(scope: MemoryScope, key: String): String =
        "f_" + sha256(scope.namespace + "\u0000" + key).take(24)

    fun episodeId(scope: MemoryScope, sessionId: String, saltMillis: Long): String =
        "e_" + sha256(scope.namespace + "\u0000" + sessionId + "\u0000" + saltMillis).take(24)

    fun interactionId(prefix: String, rawId: String): String =
        "i_" + sha256("$prefix\u0000$rawId").take(24)

    fun trajectoryId(scope: MemoryScope, sessionId: String, goal: String, saltMillis: Long): String =
        "t_" + sha256(scope.namespace + "\u0000" + sessionId + "\u0000" + goal + "\u0000" + saltMillis).take(24)

    fun sha256(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** 把一句话压成稳定、可读的短 key 片段。 */
    fun slug(text: String, limit: Int = 8): String {
        val cleaned = text.lowercase()
            .replace(Regex("[\\p{P}\\p{S}\\s]+"), " ")
            .trim()
        val parts = cleaned.split(" ").filter { it.length > 1 }.take(limit)
        return (parts.joinToString("_").ifBlank { "general" }).take(48)
    }
}

/** L4 原始事件 / 短期窗口中的一条交互。 */
data class Interaction(
    val id: String,
    val scope: MemoryScope,
    val sessionId: String,
    val role: Role,
    val text: String,
    val timestampMillis: Long,
    val metadata: Map<String, String> = emptyMap(),
    val tokenEstimate: Int = TokenEstimator.estimate(text)
) {
    init { require(text.isNotBlank()) { "interaction text must not be blank" } }
}

/**
 * L2/L3 结构化事实。salience 是衰减后的强度，accessCount 会在每次召回时强化。
 * revision 用于「用户改主意了」的覆盖更新，避免同一 key 产生多行。
 */
data class Fact(
    val id: String,
    val scope: MemoryScope,
    val key: String,
    val statement: String,
    val kind: FactKind,
    val confidence: Double,
    val salience: Double,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val lastAccessedAtMillis: Long,
    val accessCount: Int,
    val evidenceIds: List<String>,
    val revision: Int = 0,
    val supersededBy: String? = null,
    val embeddingSignature: String? = null
) {
    val layer: MemoryLayer
        get() = when (kind) {
            FactKind.SOP, FactKind.SKILL, FactKind.FAILURE_CASE -> MemoryLayer.L3_SOP
            else -> MemoryLayer.L2_FACT
        }
}

/** L4 归档摘要：只保留指针与摘要，原始交互可按需回查 / 按 TTL 清理。 */
data class Episode(
    val id: String,
    val scope: MemoryScope,
    val sessionId: String,
    val summary: String,
    val createdAtMillis: Long,
    val interactionIds: List<String>,
    val factIds: List<String>
)

data class RecallHit(
    val fact: Fact,
    val score: Double,
    val source: RecallSource,
    val reason: String
) {
    /** 注入上下文时用的紧凑渲染，绝不把完整历史塞进去。 */
    fun render(): String =
        "[${fact.kind.name}|${fact.key}] ${fact.statement} (σ=${"%.2f".format(fact.salience)}, rev=${fact.revision})"
}

/**
 * 召回结果。alwaysOnContext 是常驻的 L0+L1；packedContext 才是本轮按需注入的内容。
 */
data class RecallBundle(
    val hits: List<RecallHit>,
    val alwaysOnContext: String,
    val workingContext: String,
    val onDemandContext: String,
    val packedContext: String,
    val budgetTokens: Int,
    val usedTokens: Int,
    val semanticEnabled: Boolean,
    /** L4 Episode 摘要：只在命中/预算允许时注入，正文仍留在 Room。 */
    val episodes: List<Episode> = emptyList()
)

data class RecordReceipt(val interactionId: String, val triggeredCompaction: Boolean)

data class CompactionReport(
    val processedInteractions: Int,
    val draftsSeen: Int,
    val factsUpserted: Int,
    val factsEvicted: Int,
    val noiseInteractions: Int,
    val episodeId: String?,
    val reason: String
) {
    val noOp: Boolean get() = processedInteractions == 0
}

data class MemoryStats(
    val rawInteractions: Int,
    val uncompactedInteractions: Int,
    val facts: Int,
    val episodes: Int,
    val lastCompactionMillis: Long?,
    val indexDigestChars: Int,
    val semanticIndexAvailable: Boolean,
    /** 未压缩交互的 token 估算：宿主可据此决定何时 force compact，而不是盲目按条数 */
    val pendingTokens: Int = 0,
    /** AppSearch 该 scope 的文档数；null = 查询失败。与 facts 比较可发现「Room 有、索引没有」的漂移 */
    val indexDocumentCount: Int? = null,
    /** schema 已降级为纯文本（语义能力不可用），语义召回会退化为词法 */
    val semanticDegraded: Boolean = false,
    /** 事实数超过 maxFactsPerUser：受保护的 CONSTRAINT/SKILL 不参与淘汰，硬上限只能尽力而为 */
    val factLimitExceeded: Boolean = false
)

/** 粗略 token 估算：中文约 1 字 1 token，英文约 4 字符 1 token，取保守值。 */
object TokenEstimator {
    fun estimate(text: String): Int {
        if (text.isEmpty()) return 0
        val cjk = text.count { it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF }
        val rest = text.length - cjk
        return max(1, cjk + (rest + 3) / 4)
    }
}
