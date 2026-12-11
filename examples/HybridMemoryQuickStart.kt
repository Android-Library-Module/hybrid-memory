// 示例代码：不参与 Gradle 构建，复制进你的 app module 即可。
// 展示「直接 API」「ADK Runner」「学习闭环」三种接法。
package com.example.agent

import android.content.Context
import io.yuanbao.memory.adk.toTrajectory
import io.yuanbao.memory.api.Embedder
import io.yuanbao.memory.api.FeedbackKind
import io.yuanbao.memory.api.HybridMemory
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.MemoryConfig
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.Namespace
import io.yuanbao.memory.api.Role
import io.yuanbao.memory.adk.asAdkMemoryService
import io.yuanbao.memory.learning.Outcome

/** 替换成 Gemini Nano / ML Kit GenAI Embeddings / 本地 MiniLM 均可。 */
class OnDeviceEmbedder : Embedder {
    override val signature = "on-device-minilm-v1"
    override val dimension = 384
    override suspend fun embed(texts: List<String>): List<FloatArray> =
        texts.map { text -> FloatArray(dimension) { i -> hashFeature(text, i) } }
    private fun hashFeature(text: String, i: Int): Float =
        ((Namespace.sha256(text + i).substring(0, 8).toLong(16) % 1000) / 1000f) - 0.5f
}

object MemoryWiring {
    fun build(context: Context): HybridMemory = HybridMemory.create(context) {
        config = MemoryConfig(
            shortTermCapacity = 20,
            shortTermTokenBudget = 1000,
            maxFactsPerUser = 800
        )
        embedder = OnDeviceEmbedder()
        // extractor 不传则用离线规则版 HeuristicFactExtractor
        // config.learning 可覆盖 Promotion 阈值与「无执行无记忆」开关
    }

    /** 直接 API：常驻放 system prompt，按需内容只在 recall 后拼进去。 */
    suspend fun buildPrompt(memory: HybridMemory, scope: MemoryScope, userQuery: String): String {
        val alwaysOn = memory.alwaysOnContext(scope)          // L0 + L1，体量恒定
        val bundle = memory.recall(userQuery, scope)          // 命中才取 L2/L3
        return "$alwaysOn\n\n${bundle.packedContext}\n\n[USER]\n$userQuery"
    }

    suspend fun recordTurn(memory: HybridMemory, scope: MemoryScope, text: String) {
        memory.record(
            Interaction(
                id = Namespace.interactionId("demo", text),
                scope = scope,
                sessionId = "session-1",
                role = Role.USER,
                text = text,
                timestampMillis = System.currentTimeMillis()
            )
        )
    }

    /** 反馈：模型用上了某条记忆就强化，没用上就弱化。 */
    suspend fun feedback(memory: HybridMemory, scope: MemoryScope, factId: String, used: Boolean) {
        memory.feedback(scope, factId, if (used) FeedbackKind.ADOPTED else FeedbackKind.IGNORED)
    }

    /** 学习闭环：任务成功后提交轨迹，带工具执行证据才可蒸馏 SOP。 */
    suspend fun learn(
        memory: HybridMemory,
        scope: MemoryScope,
        goal: String,
        steps: List<Interaction>,
        toolEvidenceIds: List<String>
    ) {
        val trajectory = io.yuanbao.memory.learning.Trajectory(
            id = Namespace.trajectoryId(scope, "session-1", goal, System.currentTimeMillis()),
            scope = scope,
            sessionId = "session-1",
            goal = goal,
            outcome = Outcome.SUCCESS,
            steps = steps.map {
                io.yuanbao.memory.learning.TrajectoryStep(
                    interactionId = it.id,
                    role = it.role,
                    text = it.text,
                    succeeded = if (it.id in toolEvidenceIds) true else null
                )
            },
            timestampMillis = System.currentTimeMillis(),
            milestone = true
        )
        memory.learn(trajectory)
        memory.consolidateNow(scope)   // 或由 learn 的里程碑自动触发
    }

    /** ADK Runner：把实现注册为 memoryService，LoadMemoryTool / PreloadMemoryTool 直接可用。 */
    fun adkMemoryService(memory: HybridMemory) = memory.asAdkMemoryService()

    // ADK 侧也可一行从 Session 构造轨迹：
    // val t = session.toTrajectory("订机票", Outcome.SUCCESS,
    //         toolEvidenceIds = listOf("adk_event_1"), milestone = true)
    // adkService.learnFromSession(session, "订机票", Outcome.SUCCESS, ...)
}
