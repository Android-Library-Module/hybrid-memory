package io.yuanbao.memory.engine

import io.yuanbao.memory.api.DecayConfig
import io.yuanbao.memory.api.Fact
import io.yuanbao.memory.api.FactKind
import io.yuanbao.memory.api.MemoryScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 衰减曲线的行为契约：halfLife 按 kind 放大、访问强化有上限、
 * CONSTRAINT / SKILL 有保底且永不被自动淘汰。
 */
class DecayEngineTest {

    private val scope = MemoryScope("demo", "u1")
    private val now = 1_700_000_000_000L
    private val engine = DecayEngine(DecayConfig(halfLifeHours = 1.0))

    private fun fact(
        kind: FactKind = FactKind.PREFERENCE,
        salience: Double = 0.6,
        ageHours: Double = 0.0,
        accessCount: Int = 0
    ) = Fact(
        id = "f_test",
        scope = scope,
        key = "preference:test",
        statement = "测试事实",
        kind = kind,
        confidence = 0.9,
        salience = salience,
        createdAtMillis = now - (ageHours * 3_600_000).toLong(),
        updatedAtMillis = now - (ageHours * 3_600_000).toLong(),
        lastAccessedAtMillis = now - (ageHours * 3_600_000).toLong(),
        accessCount = accessCount,
        evidenceIds = emptyList()
    )

    @Test
    fun `刚写入的事实不衰减`() {
        assertEquals(0.6, engine.effective(fact(), now), 1e-9)
    }

    @Test
    fun `PREFERENCE 的半衰期是 4 倍基础值`() {
        // halfLifeHours=1，PREFERENCE kindFactor=4 -> 4h 正好掉一半
        assertEquals(0.3, engine.effective(fact(ageHours = 4.0), now), 1e-9)
        assertTrue(engine.effective(fact(ageHours = 8.0), now) < 0.2)
    }

    @Test
    fun `访问强化有上限 0_30`() {
        val boosted = engine.effective(fact(accessCount = 10), now)
        // ln(11)*0.08 ≈ 0.19，低于上限
        assertTrue("boost=$boosted", boosted in 0.75..0.85)
        val saturated = engine.effective(fact(salience = 0.95, accessCount = 1000), now)
        assertTrue("saturated=$saturated", saturated <= 1.0)
    }

    @Test
    fun `SKILL 有 0_70 保底`() {
        assertEquals(0.70, engine.effective(fact(kind = FactKind.SKILL, salience = 0.01, ageHours = 24 * 365.0), now), 1e-9)
    }

    @Test
    fun `CONSTRAINT 有 0_15 保底`() {
        assertEquals(0.15, engine.effective(fact(kind = FactKind.CONSTRAINT, salience = 0.0, ageHours = 24 * 365.0), now), 1e-9)
    }

    @Test
    fun `低强度普通事实会被淘汰_硬约束与技能不会`() {
        assertTrue(engine.shouldEvict(fact(salience = 0.001, ageHours = 100.0), now))
        assertFalse(engine.shouldEvict(fact(kind = FactKind.CONSTRAINT, salience = 0.0, ageHours = 100.0), now))
        assertFalse(engine.shouldEvict(fact(kind = FactKind.SKILL, salience = 0.0, ageHours = 100.0), now))
    }

    @Test
    fun `召回命中会强化并计数`() {
        val reinforced = engine.reinforce(fact(), now)
        assertEquals(1, reinforced.accessCount)
        assertEquals(now, reinforced.lastAccessedAtMillis)
        assertTrue("期望高于 0.6 实际 ${reinforced.salience}", reinforced.salience > 0.6)
        assertTrue(reinforced.salience <= 1.0)
    }
}