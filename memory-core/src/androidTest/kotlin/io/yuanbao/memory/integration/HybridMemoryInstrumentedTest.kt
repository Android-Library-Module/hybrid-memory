package io.yuanbao.memory.integration

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.yuanbao.memory.api.HybridMemory
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.MemoryConfig
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.Fact
import io.yuanbao.memory.api.FactKind
import io.yuanbao.memory.api.Role
import io.yuanbao.memory.learning.FeedbackKind
import io.yuanbao.memory.learning.LearningConfig
import io.yuanbao.memory.learning.Outcome
import io.yuanbao.memory.learning.Trajectory
import io.yuanbao.memory.learning.TrajectoryStep
import io.yuanbao.memory.api.CompactionConfig
import io.yuanbao.memory.api.RetrievalConfig
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 插桩测试：只验证「真实 Android 上跑得通」的三件事——
 * 1) 压缩确实把交互落成事实并能被召回；
 * 2) forgetAll 之后事实、索引、摘要一起干净；
 * 3) 关库重开后事实仍在（Room 是真源）。
 *
 * 不假设 AppSearch 语义能力一定可用（模拟器可能缺 embedding feature）：
 * 语义不可用时会降级到词法 / Room LIKE，测试对两种路径都成立。
 */
@RunWith(AndroidJUnit4::class)
class HybridMemoryInstrumentedTest {

    private lateinit var context: Context
    private lateinit var memory: HybridMemory
    private val suffix = System.currentTimeMillis().toString()
    private val scope = MemoryScope("hm_test_app", "u1")
    private val dbName = "hm_test_$suffix.db"
    private val indexName = "hm_test_index_$suffix"

    private fun config() = MemoryConfig(
        shortTermCapacity = 8,
        databaseName = dbName,
        appSearchDatabaseName = indexName,
        // 阈值调高：否则 record 一进来就自动压缩，显式 compactNow 时 pending 已空，
        // CompactionReport.factsUpserted 会是 0（本轮插桩第二次失败就是这个）。
        compaction = CompactionConfig(minInteractions = 8, rawTokenThreshold = 100_000),
        retrieval = RetrievalConfig(topK = 5, salientFallbackCount = 0),
        learning = LearningConfig(
            minSuccessfulTrajectoriesForSop = 1,
            promotionSuccessCount = 2,
            minDistinctSessionsForSkill = 2,
            milestoneEveryNTrajectories = 100
        )
    )

    private fun newMemory(): HybridMemory = HybridMemory.create(context) { config = config() }

    private fun turn(i: Int, text: String, inScope: MemoryScope = scope) = Interaction(
        id = "it_${suffix}_${inScope.namespace.takeLast(6)}_$i",
        scope = inScope,
        sessionId = "sess_$suffix",
        role = Role.USER,
        text = text,
        timestampMillis = System.currentTimeMillis() + i
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        memory = newMemory()
    }

    @After
    fun tearDown() {
        // 必须是 void：写成 `= runBlocking { ... }` 会把 deleteDatabase 的 Boolean 当返回类型，
        // JUnit4 直接判 Invalid test class（本轮插桩第一次失败就是这个）。
        runBlocking {
            runCatching { memory.forgetAll(scope) }
            runCatching { memory.close() }
        }
        context.deleteDatabase(dbName)
    }

    @Test
    fun preferenceIsCompressedAndRecalled() {
        runBlocking {
            val text = "请记住我喜欢深色模式，别再问我主题"
            repeat(2) { memory.record(turn(it, text)) }

            val report = memory.compactNow(scope, force = true)
            assertTrue("压缩应写入事实，实际 ${report.factsUpserted}", report.factsUpserted > 0)

            val bundle = memory.recall("深色模式", scope)
            assertTrue("召回应有命中", bundle.hits.isNotEmpty())
            assertTrue("打包上下文应包含命中事实：${bundle.packedContext}", bundle.packedContext.contains("深色模式"))
            assertTrue("常驻层应有 L1 索引", bundle.alwaysOnContext.contains("L1 INDEX"))
            assertTrue("token 不得超预算", bundle.usedTokens <= bundle.budgetTokens)
        }
    }

    @Test
    fun episodeSummaryReachesRecall() {
        runBlocking {
            memory.record(turn(0, "请记住我喜欢深色模式"))
            memory.record(turn(1, "以后默认用中文回答，别再问语言"))
            memory.compactNow(scope, force = true)

            val bundle = memory.recall("", scope)
            assertTrue("L4 摘要应进入召回结果", bundle.episodes.isNotEmpty())
            assertTrue("摘要不应为空", bundle.episodes.first().summary.isNotBlank())
        }
    }

    @Test
    fun forgetAllClearsFactsIndexAndEpisodes() {
        runBlocking {
            memory.record(turn(0, "请记住我喜欢深色模式"))
            memory.compactNow(scope, force = true)
            assertTrue(memory.recall("深色模式", scope).hits.isNotEmpty())

            memory.forgetAll(scope)

            val after = memory.recall("深色模式", scope)
            assertTrue("forgetAll 后不应再有命中", after.hits.isEmpty())
            assertFalse("打包上下文不应残留事实", after.packedContext.contains("深色模式"))
            assertTrue("forgetAll 后不应再有摘要", after.episodes.isEmpty())
        }
    }

    @Test
    fun factsSurviveReopen() {
        runBlocking {
            memory.record(turn(0, "请记住我喜欢深色模式"))
            memory.compactNow(scope, force = true)
            memory.close()

            val reopened = newMemory()
            try {
                val bundle = reopened.recall("深色模式", scope)
                assertTrue("重开后事实仍应可召回", bundle.hits.isNotEmpty())
                assertTrue(bundle.packedContext.contains("深色模式"))
            } finally {
                runCatching { reopened.close() }
            }
        }
    }

    @Test
    fun learnPromotesSopToSkillAcrossSessions() {
        runBlocking {
            val goal = "导出周报"
            val steps = listOf("打开设置页面", "选择导出格式 CSV", "点击导出并确认")
            val sopIds = mutableListOf<String>()

            for (round in 1..2) {
                val sid = "learn_s${round}_$suffix"
                steps.forEachIndexed { i, text ->
                    memory.record(
                        Interaction(
                            id = "it_${suffix}_l${round}_$i",
                            scope = scope,
                            sessionId = sid,
                            role = Role.AGENT,
                            text = text,
                            timestampMillis = System.currentTimeMillis() + i
                        )
                    )
                }
                val result = memory.learn(
                    Trajectory(
                        id = "tr_${suffix}_$round",
                        scope = scope,
                        sessionId = sid,
                        goal = goal,
                        outcome = Outcome.SUCCESS,
                        steps = steps.mapIndexed { i, text ->
                            TrajectoryStep("it_${suffix}_l${round}_$i", Role.AGENT, text, succeeded = true)
                        },
                        timestampMillis = System.currentTimeMillis(),
                        verified = true,
                        milestone = round == 2
                    )
                )
                assertTrue("第 $round 次应蒸馏出 SOP：${result.reason}", result.factsUpserted.isNotEmpty())
                sopIds += result.factsUpserted
                if (round == 2) {
                    assertTrue("里程碑应晋升 SKILL，实际 ${result.promotedFactIds}", result.promotedFactIds.isNotEmpty())
                }
            }

            val sopId = sopIds.first()
            val sop = memory.loadFact(scope, sopId)
            assertTrue("SOP 应存在", sop != null)
            assertTrue("SOP 正文应包含步骤，实际 ${sop!!.statement}", sop.statement.contains("打开设置页面"))
            assertEquals("跨两个 session 复用后应固化 SKILL", FactKind.SKILL, sop.kind)
        }
    }

    @Test
    fun failedTrajectoryOnlyLeavesFailureCase() {
        runBlocking {
            val goal = "上传附件到工单"
            memory.record(
                Interaction(
                    id = "it_${suffix}_f0",
                    scope = scope,
                    sessionId = "fail_$suffix",
                    role = Role.TOOL,
                    text = "upload_file: 413 payload too large",
                    timestampMillis = System.currentTimeMillis()
                )
            )
            val result = memory.learn(
                Trajectory(
                    id = "tr_${suffix}_fail",
                    scope = scope,
                    sessionId = "fail_$suffix",
                    goal = goal,
                    outcome = Outcome.FAILURE,
                    steps = listOf(
                        TrajectoryStep("it_${suffix}_f0", Role.TOOL, "upload_file: 413 payload too large", succeeded = false)
                    ),
                    timestampMillis = System.currentTimeMillis()
                )
            )
            assertTrue("失败轨迹应被接受为失败案例", result.accepted)
            assertFalse("失败轨迹不得生成 SOP", result.verified)
            val fact = memory.loadFact(scope, result.factsUpserted.first())
            assertEquals(FactKind.FAILURE_CASE, fact?.kind)
            assertTrue("失败案例应写明恢复策略：${fact?.statement}", fact!!.statement.contains("恢复策略"))
        }
    }

    @Test
    fun feedbackMovesSalience() {
        runBlocking {
            val fact = Fact(
                id = "f_${suffix}_fb",
                scope = scope,
                key = "preference:theme",
                statement = "用户偏好深色模式",
                kind = FactKind.PREFERENCE,
                confidence = 0.9,
                salience = 0.5,
                createdAtMillis = System.currentTimeMillis(),
                updatedAtMillis = System.currentTimeMillis(),
                lastAccessedAtMillis = System.currentTimeMillis(),
                accessCount = 0,
                evidenceIds = emptyList()
            )
            memory.putFact(fact)

            val adopted = memory.feedback(scope, fact.id, FeedbackKind.ADOPTED)
            assertTrue("采纳应强化，实际 ${adopted.salienceBefore} -> ${adopted.salienceAfter}",
                adopted.salienceAfter > adopted.salienceBefore)

            val corrected = memory.feedback(scope, fact.id, FeedbackKind.CORRECTED)
            assertTrue("纠正应归零", corrected.salienceAfter == 0.0)
        }
    }

    @Test
    fun statsExposePendingTokensAndIndexDrift() {
        runBlocking {
            memory.record(turn(0, "普通问答：今天天气怎么样，适合出门吗"))
            val before = memory.stats(scope)
            assertEquals("未压缩交互应被计入", 1, before.uncompactedInteractions)
            assertTrue("pendingTokens 应为正，实际 ${before.pendingTokens}", before.pendingTokens > 0)
            assertFalse("未超硬上限", before.factLimitExceeded)
            assertFalse("正常路径不应降级 schema", before.semanticDegraded)

            memory.record(turn(1, "请记住我喜欢深色模式"))
            memory.compactNow(scope, force = true)

            val after = memory.stats(scope)
            assertEquals("压缩后 pending 应为 0", 0, after.uncompactedInteractions)
            assertTrue("应至少落一条事实", after.facts >= 1)
            val docs = after.indexDocumentCount
            assertTrue("索引文档数应可查询（null 说明查询失败）", docs != null)
            assertEquals("索引文档数应与事实数一致（漂移=漏写/漏删）", after.facts, docs)
        }
    }

    @Test
    fun scopesAreIsolatedAcrossUsersAndApps() {
        runBlocking {
            val otherUser = MemoryScope("hm_test_app", "u2")
            val otherApp = MemoryScope("hm_test_app2", "u1")

            memory.record(turn(0, "请记住我喜欢深色模式，别再问我主题"))
            memory.compactNow(scope, force = true)

            assertTrue("u2 不应看到 u1 的事实", memory.recall("深色模式", otherUser).hits.isEmpty())
            assertFalse(memory.recall("深色模式", otherUser).packedContext.contains("深色模式"))
            assertTrue("换 app 同 userId 也不应串",
                memory.recall("深色模式", otherApp).hits.isEmpty())
            assertEquals(0, memory.stats(otherUser).facts)

            // A 的压缩不得消耗 B 的待压缩队列
            memory.record(turn(0, "请记住我偏好英文界面", inScope = otherUser))
            memory.compactNow(scope, force = true)
            assertEquals("A 压缩不应动 B 的 pending", 1,
                memory.stats(otherUser).uncompactedInteractions)

            memory.compactNow(otherUser, force = true)
            assertTrue(memory.recall("英文界面", otherUser).hits.isNotEmpty())
            assertEquals("B 索引文档数应与 B 事实数一致",
                memory.stats(otherUser).facts, memory.stats(otherUser).indexDocumentCount)
            assertTrue("A 不应看到 B 的事实", memory.recall("英文界面", scope).hits.isEmpty())

            // forgetAll 只清自己
            assertTrue(memory.stats(scope).facts >= 1)
            memory.forgetAll(scope)
            assertEquals(0, memory.stats(scope).facts)
            assertTrue("清 A 不应动 B", memory.stats(otherUser).facts >= 1)
            assertTrue(memory.recall("英文界面", otherUser).hits.isNotEmpty())
        }
    }

    @Test
    fun forgetWithForeignScopeIsNoop() {
        runBlocking {
            val otherUser = MemoryScope("hm_test_app", "u2")
            val now = System.currentTimeMillis()
            val factB = Fact(
                id = "f_${suffix}_b",
                scope = otherUser,
                key = "preference:theme",
                statement = "用户偏好浅色模式",
                kind = FactKind.PREFERENCE,
                confidence = 0.9,
                salience = 0.6,
                createdAtMillis = now,
                updatedAtMillis = now,
                lastAccessedAtMillis = now,
                accessCount = 0,
                evidenceIds = emptyList()
            )
            memory.putFacts(listOf(factB))
            assertEquals(1, memory.stats(otherUser).indexDocumentCount)

            // 用 A 的 scope 去删 B 的 factId：必须是 no-op（旧实现会把 B 的 Room 行删掉、索引留着）
            memory.forget(scope, factB.id)
            assertTrue("跨 scope forget 不得删除 B 的事实", memory.loadFact(otherUser, factB.id) != null)
            assertEquals("B 的索引文档不应受影响", 1, memory.stats(otherUser).indexDocumentCount)

            memory.forget(otherUser, factB.id)
            assertNull(memory.loadFact(otherUser, factB.id))
            assertEquals(0, memory.stats(otherUser).indexDocumentCount)
        }
    }
}
