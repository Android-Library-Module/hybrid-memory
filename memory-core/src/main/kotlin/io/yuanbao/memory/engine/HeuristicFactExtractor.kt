package io.yuanbao.memory.engine

import io.yuanbao.memory.api.CompactionConfig
import io.yuanbao.memory.api.ExtractionResult
import io.yuanbao.memory.api.FactDraft
import io.yuanbao.memory.api.FactExtractor
import io.yuanbao.memory.api.FactKind
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.Namespace
import io.yuanbao.memory.api.Role

/**
 * 默认蒸馏器：完全离线、零模型依赖的规则版。
 *
 * 它只把「偏好 / 硬约束 / 决策 / 用户画像 / SOP」升级为 L2/L3 事实；
 * 寒暄、工具回显、普通问答只进入 L4 Episode 摘要。想用端侧 LLM 做更细的抽取，
 * 实现 FactExtractor 替换即可，压缩/衰减/索引链路不变。
 */
internal class HeuristicFactExtractor(
    private val config: CompactionConfig
) : FactExtractor {

    companion object {
        private val EXPLICIT = Regex(
            "记住|记一下|以后|默认|每次都|请务必|remember|from now on|by default|always",
            RegexOption.IGNORE_CASE
        )
        private val NEGATE = Regex(
            "不要|别再|不用|不喜欢|禁止|never|don't|do not|avoid|stop",
            RegexOption.IGNORE_CASE
        )
        private val PREFERENCE = Regex(
            "我喜欢|我偏好|我习惯|我更|我通常|我一般|我倾向|I prefer|I like|I usually|I tend to|my favorite",
            RegexOption.IGNORE_CASE
        )
        private val DECISION = Regex(
            "决定|就用|选定|改成|改为|换成|we decided|let's use|we'll use|switch to",
            RegexOption.IGNORE_CASE
        )
        private val CORRECTION = Regex(
            "不再是|不再|改成|改为|别再|no longer|instead of|changed to",
            RegexOption.IGNORE_CASE
        )
        /** 强结构词：出现即视为流程指令，短句也算 SOP。 */
        private val SOP_STRONG = Regex(
            "步骤|流程|第一步|workflow|procedure|SOP",
            RegexOption.IGNORE_CASE
        )
        private val SOP = Regex(
            "先.+再|步骤|流程|第一步|首先.+然后|first.+then|workflow|procedure|SOP",
            RegexOption.IGNORE_CASE
        )
        private val PROFILE = Regex(
            "我是|我叫|我的.+是|我在.+工作|I am|I'm|my name is|I work at",
            RegexOption.IGNORE_CASE
        )
        private val GREETING = Regex(
            "^(你好|您好|hi|hello|hey|在吗|谢谢|thanks|ok|好的|嗯|收到)[\\s!！。,.，~?？]*$",
            RegexOption.IGNORE_CASE
        )
        /**
         * 自证置信度线：PREFERENCE / CONSTRAINT / DECISION 的默认置信度就是 0.80，
         * 这类「用户主动陈述」的偏好一次即有效；SOP(0.78) 与 PROFILE(0.75) 低于此线，
         * 必须带显式 cue（记住/默认/always…）或同 key 重复 >= 2 次才升级。
         * 注意：写 `>= 0.8` 会让 requireValidation 对所有 kind 失效，改动此处务必同步测试。
         */
        private const val SELF_VALIDATING_CONFIDENCE = 0.80
        private const val MAX_STATEMENT = 160
        private const val MAX_SUMMARY = 420
    }

    override suspend fun extract(
        interactions: List<Interaction>,
        scope: MemoryScope
    ): ExtractionResult {
        val drafts = ArrayList<FactDraft>()
        val noiseIds = ArrayList<String>()

        for (i in interactions) {
            val text = i.text.trim()
            if (text.length < 4 || GREETING.matches(text)) {
                noiseIds += i.id
                continue
            }
            val kind = classify(text) ?: continue
            val explicit = EXPLICIT.containsMatchIn(text)
            val confidence = when {
                explicit -> 0.92
                kind == FactKind.SOP -> 0.78
                kind == FactKind.PROFILE -> 0.75
                else -> 0.80
            }
            val key = stableKey(kind, text)
            drafts += FactDraft(
                key = key,
                statement = shorten(text, MAX_STATEMENT),
                kind = kind,
                confidence = confidence,
                evidenceIds = listOf(i.id),
                explicit = explicit,
                supersedesKey = if (CORRECTION.containsMatchIn(text)) guessOldKey(kind, text) else null
            )
        }

        val counts = drafts.groupingBy { it.key }.eachCount()
        val validated = drafts.filter { d ->
            d.confidence >= config.factConfidenceFloor &&
                (!config.requireValidation || d.explicit || d.confidence >= SELF_VALIDATING_CONFIDENCE ||
                    (counts[d.key] ?: 0) >= 2)
        }

        return ExtractionResult(
            facts = validated,
            episodeSummary = buildEpisodeSummary(interactions, validated),
            noiseIds = noiseIds
        )
    }

    private fun classify(text: String): FactKind? = when {
        // 强结构词（「步骤 / 第一步 / 流程」）8 字即可；只有弱连接词（「先…再」）才要求 16 字，
        // 否则「第一步打开设置」这种真实短指令永远进不了 L3。
        SOP.containsMatchIn(text) &&
            text.length > if (SOP_STRONG.containsMatchIn(text)) 8 else 16 -> FactKind.SOP
        NEGATE.containsMatchIn(text) -> FactKind.CONSTRAINT
        PREFERENCE.containsMatchIn(text) -> FactKind.PREFERENCE
        DECISION.containsMatchIn(text) -> FactKind.DECISION
        PROFILE.containsMatchIn(text) -> FactKind.PROFILE
        else -> null
    }

    /** 去掉提示词后取主干，生成跨会话稳定的 key。 */
    private fun stableKey(kind: FactKind, text: String): String {
        val normalized = text.lowercase()
            .replace(EXPLICIT, " ")
            .replace(Regex("[\\p{P}\\p{S}\\s]+"), " ")
            .trim()
        val slug = Namespace.slug(normalized, limit = 8)
        val hash = Namespace.sha256(normalized).take(8)
        return "${kind.name.lowercase()}:${slug}_$hash"
    }

    /** 纠正型语句尝试定位同类型的旧 key；找不到时压缩引擎会按语义相似度兜底去重。 */
    private fun guessOldKey(kind: FactKind, text: String): String? {
        val normalized = text.lowercase()
            .replace(CORRECTION, " ")
            .replace(Regex("[\\p{P}\\p{S}\\s]+"), " ")
            .trim()
        if (normalized.isBlank()) return null
        return "${kind.name.lowercase()}:${Namespace.slug(normalized, limit = 8)}"
    }

    private fun buildEpisodeSummary(
        interactions: List<Interaction>,
        facts: List<FactDraft>
    ): String {
        val sessions = interactions.map { it.sessionId }.distinct().take(3)
        val userTurns = interactions.filter { it.role == Role.USER }
            .take(3).map { shorten(it.text, 70) }
        val agentTail = interactions.lastOrNull { it.role == Role.AGENT }
            ?.let { shorten(it.text, 90) }
        return buildString {
            append("会话 ").append(sessions.joinToString(","))
            append(" 共 ").append(interactions.size).append(" 条交互。")
            if (userTurns.isNotEmpty()) append("用户要点：").append(userTurns.joinToString(" / ")).append("。")
            if (!agentTail.isNullOrBlank()) append("末轮结论：").append(agentTail).append("。")
            if (facts.isNotEmpty()) {
                append("蒸馏事实 ").append(facts.size).append(" 条：")
                append(facts.take(6).joinToString(",") { it.key })
            }
        }.take(MAX_SUMMARY)
    }

    private fun shorten(text: String, limit: Int): String =
        text.replace(Regex("\\s+"), " ").trim().let {
            if (it.length <= limit) it else it.take(limit - 1) + "…"
        }
}
