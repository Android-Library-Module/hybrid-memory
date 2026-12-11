package io.yuanbao.memory.learning

import io.yuanbao.memory.api.Namespace
import io.yuanbao.memory.api.Role

/** 把 L4 轨迹蒸馏为 L3 SOP / 失败案例。可替换为端侧 LLM 实现。 */
interface ExperienceLearner {
    suspend fun distill(
        scope: io.yuanbao.memory.api.MemoryScope,
        history: List<Trajectory>,
        incoming: Trajectory,
        verification: Verification
    ): Distillation
}

internal class HeuristicExperienceLearner(
    private val config: LearningConfig
) : ExperienceLearner {

    companion object {
        private const val MAX_STEPS = 6
        private const val MAX_STEP_CHARS = 70
        private const val MAX_STATEMENT = 360
    }

    override suspend fun distill(
        scope: io.yuanbao.memory.api.MemoryScope,
        history: List<Trajectory>,
        incoming: Trajectory,
        verification: Verification
    ): Distillation {
        val goalKey = goalKey(incoming.goal)

        if (!verification.verified) {
            // 未验证轨迹只沉淀失败案例与恢复策略，绝不生成 SOP。
            val cases = if (incoming.outcome == Outcome.FAILURE ||
                incoming.outcome == Outcome.USER_CORRECTION ||
                incoming.outcome == Outcome.PARTIAL
            ) {
                listOf(
                    FailureCaseDraft(
                        key = "failure:$goalKey",
                        statement = "失败案例「${short(incoming.goal)}」：${verification.reason}；" +
                            "恢复策略=${verification.escalation ?: Escalation.LOCAL_REPAIR}；" +
                            "末步=${lastStep(incoming)}",
                        escalation = verification.escalation ?: Escalation.LOCAL_REPAIR,
                        evidenceIds = verification.toolEvidenceIds + incoming.steps.map { it.interactionId }
                    )
                )
            } else emptyList()
            return Distillation(emptyList(), cases, "unverified: ${verification.reason}")
        }

        val successful = (history + incoming)
            .filter { it.outcome == Outcome.SUCCESS || it.verified }
            .filter { goalKey(it.goal) == goalKey }
            .distinctBy { it.id }

        if (successful.size < config.minSuccessfulTrajectoriesForSop) {
            return Distillation(
                emptyList(), emptyList(),
                "need ${config.minSuccessfulTrajectoriesForSop} successful trajectories, have ${successful.size}"
            )
        }

        // 取多次成功轨迹里稳定重复出现的步骤（按文本归一后投票），组成 SOP。
        val votes = LinkedHashMap<String, Int>()
        for (t in successful) {
            t.steps
                .filter { it.role == Role.TOOL || it.role == Role.AGENT }
                .map { normalizeStep(it.text) }
                .filter { it.isNotBlank() }
                .distinct()
                .take(MAX_STEPS)
                .forEach { votes[it] = (votes[it] ?: 0) + 1 }
        }
        val stable = votes.filter { it.value >= 2 || successful.size < 3 }
            .keys
            .take(MAX_STEPS)

        if (stable.isEmpty()) {
            return Distillation(emptyList(), emptyList(), "no stable step sequence")
        }
        val statement = buildString {
            append("SOP「").append(short(incoming.goal)).append("」")
            append("（来自 ").append(successful.size).append(" 次成功执行）：")
            stable.forEachIndexed { i, s -> append(" [${i + 1}] ").append(s) }
        }.take(MAX_STATEMENT)

        val sop = SopDraft(
            key = "sop:$goalKey",
            statement = statement,
            confidence = 0.60 + 0.05 * successful.size.coerceAtMost(6),
            evidenceIds = successful.flatMap { it.steps.map { s -> s.interactionId } }.distinct().takeLast(24)
        )
        return Distillation(listOf(sop), emptyList(), "distilled from ${successful.size} verified trajectories")
    }

    private fun goalKey(goal: String): String =
        "goal_" + Namespace.sha256(
            goal.lowercase().replace(Regex("[\\p{P}\\p{S}\\s]+"), " ").trim()
        ).take(12)

    private fun normalizeStep(text: String): String = text
        .replace(Regex("\\s+"), " ")
        .replace(Regex("^[\\[(【]?\\d+[\\])】]?[.、]?\\s*"), "")
        .trim()
        .take(MAX_STEP_CHARS)

    private fun short(text: String, limit: Int = 60): String =
        text.replace(Regex("\\s+"), " ").take(limit)

    private fun lastStep(t: Trajectory): String =
        t.steps.lastOrNull()?.let { short(it.text, 60) } ?: "(无步骤)"
}
