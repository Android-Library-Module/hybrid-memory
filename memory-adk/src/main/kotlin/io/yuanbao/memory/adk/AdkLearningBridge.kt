package io.yuanbao.memory.adk

import com.google.adk.events.Event
import com.google.adk.sessions.Session
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.Namespace
import io.yuanbao.memory.api.Role
import io.yuanbao.memory.learning.Outcome
import io.yuanbao.memory.learning.Trajectory
import io.yuanbao.memory.learning.TrajectoryStep

/**
 * 把一次 ADK 运行轨迹交给学习管线。
 *
 * 「无执行，无记忆」要求真实工具执行证据：把承载 functionResponse / 成功工具回执的
 * event id 通过 toolEvidenceIds 传进来（或由宿主直接给 Trajectory.verified = true）。
 * 没有证据的成功轨迹只留在 L4，不会蒸馏成 L3 SOP。
 */
@Suppress("UNCHECKED_CAST")
fun Session.toTrajectory(
    goal: String,
    outcome: Outcome,
    verified: Boolean = false,
    milestone: Boolean = false,
    toolEvidenceIds: List<String> = emptyList(),
    nowMillis: Long = System.currentTimeMillis()
): Trajectory {
    val scope = MemoryScope(appName(), userId())
    val evidence = toolEvidenceIds.toHashSet()
    val events = events() as List<*>
    val steps = events.filterIsInstance<Event>().mapNotNull { e ->
        val text = e.flattenText()
        if (text.isBlank()) return@mapNotNull null
        val interactionId = "adk_" + e.id()
        val author = e.author()?.lowercase().orEmpty()
        // 宿主显式给的证据 id 优先；否则以「事件本身携带 functionResponse」作为执行证据。
        val toolEvent = e.carriesToolExecution()
        val isEvidence = interactionId in evidence || toolEvent
        TrajectoryStep(
            interactionId = interactionId,
            role = when {
                isEvidence -> Role.TOOL
                author == "user" -> Role.USER
                author == "system" -> Role.SYSTEM
                else -> Role.AGENT
            },
            text = text,
            toolName = if (isEvidence) author.ifBlank { "tool" } else null,
            succeeded = if (isEvidence) true else null,
            metadata = mapOf("adk_event_id" to e.id(), "author" to author)
        )
    }
    return Trajectory(
        id = Namespace.trajectoryId(scope, id(), goal, nowMillis),
        scope = scope,
        sessionId = id(),
        goal = goal,
        outcome = outcome,
        steps = steps,
        timestampMillis = AdkTime.toEpochMillis(
            events.filterIsInstance<Event>().lastOrNull()?.timestamp() ?: nowMillis,
            nowMillis
        ),
        verified = verified,
        milestone = milestone
    )
}
