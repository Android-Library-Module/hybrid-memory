package io.yuanbao.memory.integration

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.yuanbao.memory.api.HybridMemory
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.MemoryConfig
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.Role
import io.yuanbao.memory.api.CompactionConfig
import io.yuanbao.memory.api.RetrievalConfig
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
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
        retrieval = RetrievalConfig(topK = 5, salientFallbackCount = 0)
    )

    private fun newMemory(): HybridMemory = HybridMemory.create(context) { config = config() }

    private fun turn(i: Int, text: String) = Interaction(
        id = "it_${suffix}_$i",
        scope = scope,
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
}