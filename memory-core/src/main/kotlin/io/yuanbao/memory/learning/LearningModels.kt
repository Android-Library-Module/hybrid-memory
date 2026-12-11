package io.yuanbao.memory.learning

import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.Role

/** 一次任务轨迹的结果。USER_CORRECTION 一律不固化，必须走反馈弱化。 */
enum class Outcome { SUCCESS, PARTIAL, FAILURE, USER_CORRECTION }

/** GA 的 Experience → SOP → Skill 三阶段。 */
enum class SkillStage { CANDIDATE, VERIFIED, SKILL }

/** 召回命中后宿主回传的采纳信号，用于强化 / 弱化。 */
enum class FeedbackKind { ADOPTED, IGNORED, FAILED, CORRECTED }

/** 失败升级状态机：局部修复 → 策略切换 → 人工介入。 */
enum class Escalation { LOCAL_REPAIR, STRATEGY_SWITCH, HUMAN_IN_LOOP }

/** 学习管线参数。全部端侧默认值，可按设备档位覆盖。 */
data class LearningConfig(
    /** 「无执行，无记忆」：必须有真实工具执行证据才允许生成 L3 */
    val requireVerifiedExecution: Boolean = true,
    /** 同目标至少多少次成功轨迹才蒸馏 SOP */
    val minSuccessfulTrajectoriesForSop: Int = 2,
    /** 固化为 SKILL 至少跨几个不同 session */
    val minDistinctSessionsForSkill: Int = 2,
    /** 固化为 SKILL 至少需要多少次成功复用 */
    val promotionSuccessCount: Int = 3,
    /** 每积累多少条已验证轨迹自动触发一次里程碑整合 */
    val milestoneEveryNTrajectories: Int = 5,
    val adoptedBoost: Double = 0.12,
    val ignoredPenalty: Double = 0.75,
    val failedPenalty: Double = 0.60,
    /** 连续失败达到该次数升级为人工介入 */
    val humanEscalationAfterFailures: Int = 3,
    val maxTrajectoriesPerUser: Int = 2000
) {
    init {
        require(minSuccessfulTrajectoriesForSop > 0)
        require(promotionSuccessCount > 0)
        require(milestoneEveryNTrajectories > 0)
        require(maxTrajectoriesPerUser > 0)
    }
}

/** 轨迹中的一个步骤。succeeded / exec_ok 是「执行证据」，由宿主或 ADK 工具回执提供。 */
data class TrajectoryStep(
    val interactionId: String,
    val role: Role,
    val text: String,
    val toolName: String? = null,
    val succeeded: Boolean? = null,
    val metadata: Map<String, String> = emptyMap()
) {
    val hasExecutionEvidence: Boolean
        get() = succeeded == true || metadata["exec_ok"] == "1" || metadata["tool_response"] == "1"
}

/**
 * L4 轨迹。原始轨迹禁止直接上浮到 L2/L3（GA 约束），
 * 只有 verified + milestone 才触发整合蒸馏。
 */
data class Trajectory(
    val id: String,
    val scope: MemoryScope,
    val sessionId: String,
    val goal: String,
    val outcome: Outcome,
    val steps: List<TrajectoryStep>,
    val timestampMillis: Long,
    /** 宿主已自行验证时可显式放行 */
    val verified: Boolean = false,
    /** 子目标完成 / 从失败中恢复 / 用户确认 时置 true */
    val milestone: Boolean = false
) {
    init { require(goal.isNotBlank()) }
}

data class Verification(
    val verified: Boolean,
    val reason: String,
    val toolEvidenceIds: List<String>,
    val escalation: Escalation? = null
)

data class SopDraft(
    val key: String,
    val statement: String,
    val confidence: Double,
    val evidenceIds: List<String>
)

data class FailureCaseDraft(
    val key: String,
    val statement: String,
    val escalation: Escalation,
    val evidenceIds: List<String>
)

data class Distillation(
    val sops: List<SopDraft>,
    val failureCases: List<FailureCaseDraft>,
    val reason: String
)

data class LearningResult(
    val trajectoryId: String,
    val accepted: Boolean,
    val verified: Boolean,
    val factsUpserted: List<String>,
    val promotedFactIds: List<String>,
    val escalation: Escalation?,
    val reason: String
)

data class FeedbackResult(
    val factId: String,
    val salienceBefore: Double,
    val salienceAfter: Double,
    val changed: Boolean
)

data class ConsolidationReport(
    val inspected: Int,
    val promoted: List<String>,
    val reason: String
)

data class LearningStats(
    val trajectories: Int,
    val verifiedTrajectories: Int,
    val sopFacts: Int,
    val skillFacts: Int,
    val failureCaseFacts: Int,
    val adoptedFeedback: Int,
    val ignoredFeedback: Int
)
