package io.yuanbao.memory.learning

/** 「无执行，无记忆」验证门：只让被真实工具执行验证过的轨迹上浮。 */
interface ExperienceVerifier {
    fun verify(trajectory: Trajectory): Verification
}

internal class HeuristicExperienceVerifier(
    private val config: LearningConfig
) : ExperienceVerifier {

    override fun verify(trajectory: Trajectory): Verification {
        val toolSteps = trajectory.steps.filter { it.role == io.yuanbao.memory.api.Role.TOOL }
        val evidence = toolSteps.filter { it.hasExecutionEvidence }.map { it.interactionId }
        val failedToolSteps = toolSteps.count { it.succeeded == false }
        val negative = trajectory.outcome == Outcome.FAILURE ||
            trajectory.outcome == Outcome.USER_CORRECTION ||
            trajectory.outcome == Outcome.PARTIAL

        val escalation = if (!negative) null else {
            when {
                failedToolSteps >= config.humanEscalationAfterFailures ||
                    trajectory.outcome == Outcome.USER_CORRECTION -> Escalation.HUMAN_IN_LOOP
                failedToolSteps >= 2 -> Escalation.STRATEGY_SWITCH
                else -> Escalation.LOCAL_REPAIR
            }
        }

        val verified = when {
            trajectory.verified -> true
            !config.requireVerifiedExecution -> trajectory.outcome == Outcome.SUCCESS
            else -> trajectory.outcome == Outcome.SUCCESS && evidence.isNotEmpty()
        }

        val reason = when {
            trajectory.verified -> "host-verified"
            negative -> "negative-outcome:${trajectory.outcome}"
            evidence.isEmpty() -> "no-tool-execution-evidence"
            else -> "verified-by-${evidence.size}-tool-responses"
        }
        return Verification(verified, reason, evidence, escalation)
    }
}
