package io.yuanbao.memory.integration

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.yuanbao.memory.api.CompactionConfig
import io.yuanbao.memory.api.Embedder
import io.yuanbao.memory.api.HybridMemory
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.MemoryConfig
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.RetrievalConfig
import io.yuanbao.memory.api.Role
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

/**
 * 语义召回链路插桩：带一个确定性的 FakeEmbedder 把「索引写向量 → semanticSearch」这条分支真正跑一遍。
 *
 * 模拟器上 AppSearch 的 embedding feature 可能可用也可能不可用：
 * - 可用：断言索引写入确实调了 embedder，召回走 semantic（reason 含 semantic）；
 * - 不可用：断言 schema 明确降级到纯文本（semanticDegraded），且词法路径仍能召回——不静默假装在工作。
 */
@RunWith(AndroidJUnit4::class)
class SemanticRecallInstrumentedTest {

    /** 字符二元组哈希到 64 维再 L2 归一化：同文相似度高，且完全确定。 */
    private class HashEmbedder : Embedder {
        val embedCalls = AtomicInteger(0)
        override val signature: String = "fake-hash-v1"
        override val dimension: Int = 64

        override suspend fun embed(texts: List<String>): List<FloatArray> {
            embedCalls.incrementAndGet()
            return texts.map { text ->
                val v = FloatArray(dimension)
                val padded = " $text "
                for (i in 0 until padded.length - 1) {
                    val h = (padded[i].code * 31 + padded[i + 1].code) % dimension
                    v[if (h < 0) h + dimension else h] += 1f
                }
                var norm = 0f
                for (x in v) norm += x * x
                norm = sqrt(norm)
                if (norm > 0f) for (i in v.indices) v[i] /= norm
                v
            }
        }
    }

    private lateinit var context: Context
    private lateinit var memory: HybridMemory
    private val embedder = HashEmbedder()
    private val suffix = System.currentTimeMillis().toString()
    private val scope = MemoryScope("sem_app", "u1")
    private val dbName = "sem_$suffix.db"
    private val indexName = "sem_index_$suffix"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        memory = HybridMemory.create(context) {
            embedder = this@SemanticRecallInstrumentedTest.embedder
            config = MemoryConfig(
                shortTermCapacity = 8,
                databaseName = dbName,
                appSearchDatabaseName = indexName,
                compaction = CompactionConfig(minInteractions = 8, rawTokenThreshold = 100_000),
                // 哈希向量对「短 query vs 长文档」的余弦偏低，阈值降到 0.1 才测得到语义命中本身；
                // 阈值的业务标定只能在真实 on-device embedder 上做。
                retrieval = RetrievalConfig(
                    topK = 5,
                    salientFallbackCount = 0,
                    semanticThreshold = 0.1
                )
            )
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            runCatching { memory.forgetAll(scope) }
            runCatching { memory.close() }
        }
        context.deleteDatabase(dbName)
    }

    private fun turn(i: Int, text: String) = Interaction(
        id = "sem_${suffix}_$i",
        scope = scope,
        sessionId = "sess_$suffix",
        role = Role.USER,
        text = text,
        timestampMillis = System.currentTimeMillis() + i
    )

    @Test
    fun semanticBranchIsExercisedOrExplicitlyDegraded() {
        runBlocking {
            memory.record(turn(0, "请记住我喜欢深色模式，别再问我主题"))
            memory.record(turn(1, "请记住我喜欢深色模式，别再问我主题"))
            memory.compactNow(scope, force = true)

            val stats = memory.stats(scope)
            assertTrue("应有事实落库", stats.facts >= 1)

            if (stats.semanticIndexAvailable) {
                assertTrue("语义可用时写入索引必须调用 embedder", embedder.embedCalls.get() > 0)

                val bundle = memory.recall("请记住我喜欢深色模式，别再问我主题", scope)
                assertTrue("语义召回应开启", bundle.semanticEnabled)
                assertTrue("召回命中应存在", bundle.hits.isNotEmpty())
                assertTrue(
                    "命中理由应来自 semantic，实际：${bundle.hits.map { it.reason }}",
                    bundle.hits.any { it.reason.contains("semantic") }
                )
                assertFalse("语义可用时不应标记降级", stats.semanticDegraded)
            } else {
                assertTrue("不支持 embedding 时必须显式降级", stats.semanticDegraded)

                val bundle = memory.recall("深色模式", scope)
                assertFalse("降级后 semanticEnabled 应为 false", bundle.semanticEnabled)
                assertTrue("降级后词法/Room 兜底仍应召回", bundle.hits.isNotEmpty())
            }
        }
    }

    @Test
    fun droppingEmbedderChangesSchemaPathWithoutCrashing() {
        runBlocking {
            memory.record(turn(0, "请记住我喜欢深色模式，别再问我主题"))
            memory.compactNow(scope, force = true)
            val withEmbedder = memory.stats(scope)
            val callsBefore = embedder.embedCalls.get()

            val plain = HybridMemory.create(context) {
                config = MemoryConfig(
                    shortTermCapacity = 8,
                    databaseName = "sem_plain_$suffix.db",
                    appSearchDatabaseName = "sem_plain_index_$suffix",
                    compaction = CompactionConfig(minInteractions = 8, rawTokenThreshold = 100_000),
                    retrieval = RetrievalConfig(topK = 5, salientFallbackCount = 0)
                )
            }
            try {
                val plainScope = MemoryScope("sem_app", "u2")
                plain.record(
                    Interaction(
                        id = "sem_${suffix}_p0",
                        scope = plainScope,
                        sessionId = "psess_$suffix",
                        role = Role.USER,
                        text = "请记住我喜欢浅色模式",
                        timestampMillis = System.currentTimeMillis()
                    )
                )
                plain.compactNow(plainScope, force = true)
                val without = plain.stats(plainScope)
                assertTrue("无 embedder 时 facts 仍应落库", without.facts >= 1)
                assertFalse("无 embedder 时语义索引不可用", without.semanticIndexAvailable)
                assertEquals(
                    "不带 embedder 的实例不应触达这个 embedder",
                    callsBefore,
                    embedder.embedCalls.get()
                )
                assertTrue(
                    "无 embedder 的实例仍能召回",
                    plain.recall("浅色模式", plainScope).hits.isNotEmpty()
                )
                context.deleteDatabase("sem_plain_$suffix.db")
            } finally {
                runCatching { plain.close() }
            }
            assertTrue(withEmbedder.facts >= 1)
        }
    }
}