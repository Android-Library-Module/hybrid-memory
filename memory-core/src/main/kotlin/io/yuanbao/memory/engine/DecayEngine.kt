package io.yuanbao.memory.engine

import io.yuanbao.memory.api.DecayConfig
import io.yuanbao.memory.api.Fact
import io.yuanbao.memory.api.FactKind
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 时间衰减 + 访问强化。
 * 稳定偏好 / 固化技能 / 硬约束拥有更长的半衰期，闲聊类事实很快淡出。
 */
internal class DecayEngine(private val config: DecayConfig) {

    private fun halfLife(fact: Fact): Double {
        val kindFactor = when (fact.kind) {
            FactKind.SKILL -> 12.0            // 已固化资产，几乎不衰减
            FactKind.PREFERENCE, FactKind.PROFILE -> 4.0
            FactKind.CONSTRAINT -> 8.0
            FactKind.SOP, FactKind.DECISION -> 2.5
            FactKind.FAILURE_CASE -> 1.2
            FactKind.ENTITY -> 1.5
            FactKind.OPEN_ITEM -> 0.5
        }
        val hitFactor = 1.0 + min(1.0, fact.accessCount / 10.0)
        return max(1.0, config.halfLifeHours * kindFactor * hitFactor)
    }

    fun effective(fact: Fact, nowMillis: Long): Double {
        val ageHours = max(0.0, (nowMillis - fact.updatedAtMillis) / 3_600_000.0)
        val decayed = fact.salience * 2.0.pow(-ageHours / halfLife(fact))
        val boost = min(config.maxAccessBoost, ln(1.0 + fact.accessCount) * config.recallBoost)
        val value = min(1.0, decayed + boost)
        // 安全边界与固化技能不因久未提及而消失。
        return when (fact.kind) {
            FactKind.CONSTRAINT -> max(config.hardFloor, value)
            FactKind.SKILL -> max(config.skillFloor, value)
            else -> value
        }
    }

    fun applyDecay(fact: Fact, nowMillis: Long): Fact =
        fact.copy(salience = effective(fact, nowMillis))

    /** 每次被召回都强化一次，形成「越用越记得」的正反馈。 */
    fun reinforce(fact: Fact, nowMillis: Long): Fact {
        val base = effective(fact, nowMillis)
        return fact.copy(
            salience = min(1.0, base + config.recallBoost),
            lastAccessedAtMillis = nowMillis,
            accessCount = fact.accessCount + 1
        )
    }

    /** 固化技能与硬约束免于自动淘汰，只能由 forget() 显式删除。 */
    fun shouldEvict(fact: Fact, nowMillis: Long): Boolean =
        fact.kind != FactKind.CONSTRAINT &&
            fact.kind != FactKind.SKILL &&
            effective(fact, nowMillis) < config.evictionFloor
}
