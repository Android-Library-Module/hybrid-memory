package io.yuanbao.memory.engine

import io.yuanbao.memory.api.CompactionConfig
import io.yuanbao.memory.api.FactKind
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.Role
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 蒸馏器的行为契约：
 * - 寒暄/过短内容只进 noiseIds；
 * - 偏好/决策/硬约束是「自证」语句，一次即落事实；
 * - SOP / PROFILE 置信度低于自证线，必须显式 cue 或重复 >= 2 次。
 */
class HeuristicFactExtractorTest {

    private val scope = MemoryScope("demo", "u1")
    private val extractor = HeuristicFactExtractor(CompactionConfig())

    private fun turn(i: Int, text: String, role: Role = Role.USER) = Interaction(
        id = "i$i",
        scope = scope,
        sessionId = "s1",
        role = role,
        text = text,
        timestampMillis = i.toLong()
    )

    @Test
    fun `寒暄与过短内容只算噪声`() = runBlocking {
        val result = extractor.extract(listOf(turn(0, "你好"), turn(1, "谢谢"), turn(2, "嗯")), scope)
        assertEquals(0, result.facts.size)
        assertEquals(3, result.noiseIds.size)
    }

    @Test
    fun `偏好语句一次即落 L2 事实`() = runBlocking {
        val result = extractor.extract(listOf(turn(0, "我喜欢深色模式")), scope)
        assertEquals(1, result.facts.size)
        assertEquals(FactKind.PREFERENCE, result.facts[0].kind)
        assertTrue(result.episodeSummary!!.contains("会话"))
    }

    @Test
    fun `硬约束走 CONSTRAINT 且不被噪声吞掉`() = runBlocking {
        val result = extractor.extract(listOf(turn(0, "不要用红色作为主色")), scope)
        assertEquals(1, result.facts.size)
        assertEquals(FactKind.CONSTRAINT, result.facts[0].kind)
    }

    @Test
    fun `显式记忆 cue 提高置信度`() = runBlocking {
        val result = extractor.extract(listOf(turn(0, "请记住我喜欢深色模式")), scope)
        assertEquals(1, result.facts.size)
        assertTrue("explicit 应标记", result.facts[0].explicit)
        assertEquals(0.92, result.facts[0].confidence, 1e-9)
    }

    @Test
    fun `SOP 单次提及不落事实_重复两次才升级`() = runBlocking {
        // 蒸馏器对 SOP 有 text.length > 16 的门槛，这里用一条真实长度的流程句
        val sopText = "第一步打开设置页面，然后再点右上角的保存按钮"
        val once = extractor.extract(listOf(turn(0, sopText)), scope)
        assertEquals("单次 SOP 不应落事实", 0, once.facts.size)

        val twice = extractor.extract(listOf(turn(0, sopText), turn(1, sopText)), scope)
        assertEquals("两次草稿都应通过验证", 2, twice.facts.size)
        assertEquals("同文重复应落到同一个 key（压缩期合并）", 1, twice.facts.map { it.key }.distinct().size)
        assertEquals(FactKind.SOP, twice.facts[0].kind)
    }

    @Test
    fun `普通问答不产生事实`() = runBlocking {
        val result = extractor.extract(listOf(turn(0, "今天天气怎么样，适合出门吗")), scope)
        assertEquals(0, result.facts.size)
        assertEquals(0, result.noiseIds.size)
        assertTrue(result.episodeSummary!!.isNotBlank())
    }

    @Test
    fun `强结构词让短流程句在重复后成为 SOP`() = runBlocking {
        // 9 字，旧门槛（>16）连分类都不会进；新门槛（强结构词 8 字）能分类，
        // 但仍受验证门约束：单次不落库，重复两次才升级。
        val once = extractor.extract(listOf(turn(0, "第一步打开设置页面")), scope)
        assertEquals("单次仍应在验证门被拦住", 0, once.facts.size)

        val twice = extractor.extract(
            listOf(turn(0, "第一步打开设置页面"), turn(1, "第一步打开设置页面")), scope
        )
        assertEquals("同文重复落同一 key", 1, twice.facts.map { it.key }.distinct().size)
        assertEquals(FactKind.SOP, twice.facts.first().kind)

        // 弱连接词「先…再」没有强结构词，8 字仍不够 16 字门槛，重复也不成 SOP
        val weak = extractor.extract(
            listOf(turn(0, "先点保存再退出"), turn(1, "先点保存再退出")), scope
        )
        assertEquals(0, weak.facts.size)
    }
}
