package io.yuanbao.memory.longterm.room

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** L4 原始事件日志：INSERT OR IGNORE 只追加，压缩后置 compacted=1，超 TTL 清理。 */
@Entity(
    tableName = "interactions",
    indices = [
        Index(value = ["scope", "compacted"]),
        Index(value = ["scope", "timestampMillis"])
    ]
)
data class InteractionEntity(
    @PrimaryKey val id: String,
    val scope: String,
    val appName: String,
    val userId: String,
    val sessionId: String,
    val role: String,
    val text: String,
    val timestampMillis: Long,
    val tokenEstimate: Int,
    val metadataJson: String,
    val compacted: Boolean = false,
    val episodeId: String? = null
)

/** L2/L3 结构化事实。(scope, key) 唯一，保证同一偏好只有一行。 */
@Entity(
    tableName = "facts",
    indices = [
        Index(value = ["scope", "key"], unique = true),
        Index(value = ["scope", "salience"])
    ]
)
data class FactEntity(
    @PrimaryKey val id: String,
    val scope: String,
    val appName: String,
    val userId: String,
    val key: String,
    val statement: String,
    val kind: String,
    val confidence: Double,
    val salience: Double,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val lastAccessedAtMillis: Long,
    val accessCount: Int,
    val evidenceJson: String,
    val revision: Int,
    val supersededBy: String?,
    val embeddingSignature: String?
)

/** L4 归档摘要，保留对原始交互与事实的指针。 */
@Entity(
    tableName = "episodes",
    indices = [Index(value = ["scope", "createdAtMillis"])]
)
data class EpisodeEntity(
    @PrimaryKey val id: String,
    val scope: String,
    val appName: String,
    val userId: String,
    val sessionId: String,
    val summary: String,
    val createdAtMillis: Long,
    val interactionIdsJson: String,
    val factIdsJson: String
)

/** 每个租户的压缩水位与 L1 索引摘要缓存。 */
@Entity(tableName = "memory_meta")
data class MetaEntity(
    @PrimaryKey val scope: String,
    val lastCompactionMillis: Long,
    val indexDigest: String,
    val schemaVersion: Int
)

/**
 * 学习管线：L4 任务轨迹审计表。原文不进这里（原文在 interactions），
 * 只记目标、结果、是否验证、里程碑与步骤数，用于同目标 SOP 蒸馏。
 */
@Entity(
    tableName = "trajectories",
    indices = [Index(value = ["scope", "goal"]), Index(value = ["scope", "timestampMillis"])]
)
data class TrajectoryEntity(
    @PrimaryKey val id: String,
    val scope: String,
    val appName: String,
    val userId: String,
    val sessionId: String,
    val goal: String,
    val outcome: String,
    val verified: Boolean,
    val milestone: Boolean,
    val stepCount: Int,
    val timestampMillis: Long,
    val verificationReason: String
)

/** SOP / SKILL 的复用计数，Promotion 状态的唯一真源。 */
@Entity(tableName = "skill_usage", indices = [Index(value = ["scope"])])
data class SkillUsageEntity(
    @PrimaryKey val factId: String,
    val scope: String,
    val successCount: Int,
    val failureCount: Int,
    val sessionIdsCsv: String,
    val lastUsedAtMillis: Long,
    val stage: String
)

/** 反馈流水，仅用于统计与可解释性，不参与检索排序。 */
@Entity(tableName = "feedback", indices = [Index(value = ["scope", "kind"])])
data class FeedbackEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val scope: String,
    val factId: String,
    val kind: String,
    val timestampMillis: Long
)

/** 聚合查询 POJO：一次拿齐未压缩条数与 token，避免每次 record 跑两条 SQL。 */
data class PendingStats(
    val pendingCount: Int,
    val pendingTokens: Long
)

const val MEMORY_SCHEMA_VERSION = 2
