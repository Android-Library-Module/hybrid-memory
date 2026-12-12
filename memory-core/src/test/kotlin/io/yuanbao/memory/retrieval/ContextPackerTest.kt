package io.yuanbao.memory.retrieval

import io.yuanbao.memory.api.Episode
import io.yuanbao.memory.api.Fact
import io.yuanbao.memory.api.FactKind
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.RecallHit
import io.yuanbao.memory.api.RecallSource
import io.yuanbao.memory.api.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 打包器的契约：预算绝不超、header 条数必须等于实际条数、
 * L1 只放 key 不放正文。
 */
class ContextPackerTest {

    private val packer = ContextPacker()
    private val scope = MemoryScope("demo", "u1")

    private fun fact(i: Int, kind: FactKind = FactKind.PREFERENCE) = Fact(
        id = "f$i",
        scope = scope,
        key = "preference:key_$i",
        statement = "第 $i 条事实的正文，这段正文不应该出现在 L1 索引里",
        kind = kind,
        confidence = 0.9,
        salience = 0.9 - i * 0.01,
        createdAtMillis = 0L,
        updatedAtMillis = 0L,
        lastAccessedAtMillis = 0L,
        accessCount = 0,
        evidenceIds = emptyList()
    )

    private fun hit(i: Int) = RecallHit(fact(i), 1.0 - i * 0.01, RecallSource.SEMANTIC, "semantic")

    private fun interaction(i: Int, text: String) = Interaction(
        id = "i$i",
        scope = scope,
        sessionId = "s1",
        role = Role.USER,
        text = text,
        timestampMillis = i.toLong()
    )

    @Test
    fun `L1 索引只列 key 且条数与 header 一致`() {
        val digest = packer.indexDigest((0 until 3).map { fact(it) }, maxChars = 600)
        val listed = digest.lines().count { it.startsWith("- ") }
        assertEquals(3, listed)
        assertTrue(digest.contains("3 on-demand entries"))
        assertTrue("L1 不应出现正文", !digest.contains("这段正文不应该出现"))
        assertTrue("SKILL 应带 * 标记", packer.indexDigest(listOf(fact(0, FactKind.SKILL)), 600).contains("*"))
    }

    @Test
    fun `L1 索引被截断时 header 条数同步收缩`() {
        val digest = packer.indexDigest((0 until 20).map { fact(it) }, maxChars = 60)
        val listed = digest.lines().count { it.startsWith("- ") }
        assertTrue("至少要列一条", listed >= 1)
        assertTrue("header 不能虚报条数: $digest", digest.contains("$listed on-demand entries"))
        assertTrue("截断后总长不应远超上限", digest.length <= 60 + 80)
    }

    @Test
    fun `工作记忆按预算保留最新几轮且顺序为旧到新`() {
        val items = (0 until 3).map { interaction(it, "第 $it 轮") }
        val packed = packer.packWorking(items, budgetTokens = 200)
        assertTrue(packed.contains("last 3 turns"))
        assertTrue(packed.indexOf("第 0 轮") < packed.indexOf("第 2 轮"))
    }

    @Test
    fun `预算为 0 时工作记忆为空`() {
        assertEquals("", packer.packWorking(listOf(interaction(0, "hi")), 0))
        assertEquals("", packer.packWorking(emptyList(), 100))
    }

    @Test
    fun `按需召回 header 条数等于实际条数`() {
        val packed = packer.packOnDemand((0 until 6).map { hit(it) }, budgetTokens = 2000)
        val listed = packed.lines().count { it.startsWith("- ") }
        assertEquals(6, listed)
        assertTrue(packed.contains("6 hits"))
    }

    @Test
    fun `预算紧张时按需召回也不会虚报条数且不超预算`() {
        val packed = packer.packOnDemand((0 until 6).map { hit(it) }, budgetTokens = 80)
        if (packed.isNotBlank()) {
            val listed = packed.lines().count { it.startsWith("- ") }
            assertTrue(packed.contains("$listed hits"))
            assertTrue("超预算: $packed", io.yuanbao.memory.api.TokenEstimator.estimate(packed) <= 80)
        }
    }

    @Test
    fun `超预算时优先保住按需召回而丢掉工作记忆`() {
        val working = "x".repeat(400)
        val onDemand = "[MEMORY]\n- 事实\n[/MEMORY]"
        assertEquals(onDemand, packer.combine(working, onDemand, budgetTokens = 50))
    }

    private fun episode(i: Int, summary: String = "第 $i 段会话的结论摘要") = Episode(
        id = "e$i",
        scope = scope,
        sessionId = "s$i",
        summary = summary,
        createdAtMillis = 0L,
        interactionIds = emptyList(),
        factIds = emptyList()
    )

    @Test
    fun `L4 摘要按预算注入且条数与 header 一致`() {
        val packed = packer.packArchive((0 until 3).map { episode(it) }, budgetTokens = 400)
        val listed = packed.lines().count { it.startsWith("- ") }
        assertEquals(3, listed)
        assertTrue(packed.contains("L4 summaries, 3"))
        assertTrue(packed.contains("s0"))
        assertEquals("", packer.packArchive(emptyList(), 400))
        assertEquals("", packer.packArchive(listOf(episode(0)), 0))
    }

    @Test
    fun `超长摘要被截断而不是整条丢弃`() {
        val packed = packer.packArchive(listOf(episode(0, "x".repeat(600))), budgetTokens = 300)
        assertTrue(packed.isNotBlank())
        assertTrue("单条摘要应裁到 200 字", packed.length < 300)
    }

    @Test
    fun `超预算时先丢工作记忆再丢 L4 摘要`() {
        val working = "w".repeat(400)
        val archive = "[ARCHIVE]\n- 摘要\n[/ARCHIVE]"
        val onDemand = "[MEMORY]\n- 事实\n[/MEMORY]"
        assertEquals(archive + "\n" + onDemand, packer.combine(working, archive, onDemand, budgetTokens = 120))
    }
}
