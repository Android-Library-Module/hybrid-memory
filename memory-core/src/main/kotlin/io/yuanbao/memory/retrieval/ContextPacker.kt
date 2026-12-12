package io.yuanbao.memory.retrieval

import io.yuanbao.memory.api.Episode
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

    /** L1：只列 key 与强度，不列正文。header 的条数必须与实际列出的条数一致。 */
    fun indexDigest(facts: List<Fact>, maxChars: Int): String {
        if (facts.isEmpty()) return "L1 INDEX · (empty)"
        val lines = ArrayList<String>()
        var used = 0
        for (f in facts) {
            val mark = if (f.kind == FactKind.SKILL) "*" else ""
            val line = "- " + f.key + mark + " [" + f.kind.name + "] σ=" + "%.2f".format(f.salience)
            if (used + line.length + 1 > maxChars) break
            lines += line
            used += line.length + 1
        }
        if (lines.isEmpty()) return "L1 INDEX · (empty)"
        return buildString {
            appendLine("L1 INDEX · " + lines.size + " on-demand entries (never full history):")
            lines.forEach { appendLine(it) }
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
        val footer = "[/MEMORY]"
        // header 先按占位算一份，最终用实际收集到的条数重建，避免「说 8 条只给 3 条」。
        val headerReserve = TokenEstimator.estimate("\n[MEMORY · L2/L3 on-demand, 8 hits]\n" + footer)
        var used = headerReserve
        val lines = ArrayList<String>()
        for (h in hits) {
            val line = "- " + h.render() + " «" + h.source.name + "»"
            val cost = TokenEstimator.estimate(line) + 1
            if (used + cost > budgetTokens) break
            used += cost
            lines += line
        }
        if (lines.isEmpty()) return ""
        val header = "[MEMORY · L2/L3 on-demand, " + lines.size + " hits]\n"
        return buildString {
            append(header)
            lines.forEach { appendLine(it) }
            append(footer)
        }
    }

    /** L4 摘要：只在有预算时注入 1-2 条长会话结论，原文仍留在 Room。 */
    fun packArchive(episodes: List<Episode>, budgetTokens: Int): String {
        if (episodes.isEmpty() || budgetTokens <= 0) return ""
        val footer = "[/ARCHIVE]"
        val lines = ArrayList<String>()
        var used = TokenEstimator.estimate("\n[ARCHIVE · L4 summaries]\n" + footer)
        for (e in episodes) {
            val body = e.summary.replace(Regex("\\s+"), " ").trim()
            val line = "- " + body.take(200) + " («" + e.sessionId + "»)"
            val cost = TokenEstimator.estimate(line) + 1
            if (used + cost > budgetTokens) break
            used += cost
            lines += line
        }
        if (lines.isEmpty()) return ""
        return buildString {
            append("[ARCHIVE · L4 summaries, " + lines.size + "]\n")
            lines.forEach { appendLine(it) }
            append(footer)
        }
    }

    fun combine(working: String, archive: String, onDemand: String, budgetTokens: Int): String =
        combine(listOf(working, archive, onDemand), budgetTokens)

    /** 预算不足时的丢弃顺序：工作记忆 -> L4 摘要 -> 按需事实（最后保命）。 */
    fun combine(blocks: List<String>, budgetTokens: Int): String {
        var text = blocks.filter { it.isNotBlank() }.joinToString("\n")
        if (TokenEstimator.estimate(text) <= budgetTokens) return text
        for (i in blocks.indices) {
            if (blocks[i].isBlank() || i == blocks.lastIndex) continue
            text = blocks.filterIndexed { idx, b -> idx != i && b.isNotBlank() }.joinToString("\n")
            if (TokenEstimator.estimate(text) <= budgetTokens) return text
        }
        return text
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
