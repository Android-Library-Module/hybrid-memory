package io.yuanbao.memory.retrieval

import io.yuanbao.memory.api.Fact
import io.yuanbao.memory.api.FactKind
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.RecallHit
import io.yuanbao.memory.api.TokenEstimator

/**
 * "Keep a small index, recall relevant facts and procedures on demand" 的落地处：
 * 常驻层永远只有 L0 元规则 + 一小串 L1 key；正文只在 recall 命中后按预算拼装。
 * L1 只记「某类知识存在」与强度，不记内容，条目数由 RetrievalConfig.indexFacts 硬限制。
 */
internal class ContextPacker {

    fun alwaysOn(digest: String): String = buildString {
        appendLine("L0 META · Offline hybrid memory. Only L0+L1 are always-on.")
        appendLine("Call recall(query) for L2 facts / L3 SOPs; loadFact(id) for full text.")
        append(digest.ifBlank { "L1 INDEX · (empty)" })
    }

    /** L1：只列 key 与强度，不列正文。 */
    fun indexDigest(facts: List<Fact>, maxChars: Int): String {
        if (facts.isEmpty()) return "L1 INDEX · (empty)"
        val header = "L1 INDEX · ${facts.size} on-demand entries (never full history):\n"
        return buildString {
            append(header)
            for (f in facts) {
                val mark = if (f.kind == FactKind.SKILL) "*" else ""
                val line = "- ${f.key}$mark [${f.kind.name}] σ=${"%.2f".format(f.salience)}"
                if (length + line.length + 1 > maxChars) break
                appendLine(line)
            }
        }
    }

    /** 工作记忆锚点：最近几轮，按 token 预算从旧到新截断。 */
    fun packWorking(items: List<Interaction>, budgetTokens: Int): String {
        if (items.isEmpty() || budgetTokens <= 0) return ""
        val reversed = items.asReversed()
        val kept = ArrayList<String>()
        var used = 0
        for (i in reversed) {
            val line = "[${i.role.name}] ${i.text.replace(Regex("\\s+"), " ")}"
            val cost = TokenEstimator.estimate(line) + 1
            if (used + cost > budgetTokens) break
            kept += line
            used += cost
        }
        if (kept.isEmpty()) return ""
        kept.reverse()
        return buildString {
            appendLine("[WORKING MEMORY · last ${kept.size} turns]")
            kept.forEach { appendLine(it) }
            append("[/WORKING MEMORY]")
        }
    }

    fun packOnDemand(hits: List<RecallHit>, budgetTokens: Int): String {
        if (hits.isEmpty() || budgetTokens <= 0) return ""
        val header = "[MEMORY · L2/L3 on-demand, ${hits.size} hits]\n"
        val footer = "[/MEMORY]"
        var used = TokenEstimator.estimate(header + footer)
        val lines = ArrayList<String>()
        for (h in hits) {
            val line = "- ${h.render()} «${h.source.name}»"
            val cost = TokenEstimator.estimate(line) + 1
            if (used + cost > budgetTokens) break
            used += cost
            lines += line
        }
        if (lines.isEmpty()) return ""
        return buildString {
            append(header)
            lines.forEach { appendLine(it) }
            append(footer)
        }
    }

    fun combine(working: String, onDemand: String, budgetTokens: Int): String {
        var text = listOf(working, onDemand).filter { it.isNotBlank() }.joinToString("\n")
        // 极端预算下宁可丢工作记忆，也要保住按需召回的事实。
        if (TokenEstimator.estimate(text) > budgetTokens && onDemand.isNotBlank()) {
            text = onDemand
        }
        return text
    }
}
