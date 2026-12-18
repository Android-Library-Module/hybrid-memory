package io.yuanbao.memory.adk

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.adk.events.Event
import com.google.adk.memory.MemoryEntry
import com.google.adk.sessions.Session
import com.google.genai.types.Content
import com.google.genai.types.FunctionCall
import com.google.genai.types.Part
import io.yuanbao.memory.api.CompactionConfig
import io.yuanbao.memory.api.FactKind
import io.yuanbao.memory.api.HybridMemory
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.MemoryConfig
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.RetrievalConfig
import io.yuanbao.memory.api.Role
import io.yuanbao.memory.learning.LearningConfig
import io.yuanbao.memory.learning.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicLong

/**
 * ADK 适配层插桩：宿主真正调用的是 addSessionToMemory / searchMemory / addFact / learnFromSession。
 * 这里验证它们在真实 Android 上（ADK + genai + RxJava 都在运行时 classpath）能走通，
 * 而不是只在 JVM 编译期过。
 */
@RunWith(AndroidJUnit4::class)
class AdkHybridMemoryServiceInstrumentedTest {

    private lateinit var context: Context
    private lateinit var memory: HybridMemory
    private val suffix = System.currentTimeMillis().toString()
    private val app = "adk_test_app"
    private val user = "u1"
    private val scope = MemoryScope(app, user)
    private val dbName = "adk_test_$suffix.db"
    private val indexName = "adk_test_index_$suffix"
    private val clock = AtomicLong(System.currentTimeMillis())

    private fun config() = MemoryConfig(
        shortTermCapacity = 8,
        databaseName = dbName,
        appSearchDatabaseName = indexName,
        compaction = CompactionConfig(minInteractions = 2, rawTokenThreshold = 100_000),
        retrieval = RetrievalConfig(topK = 5, salientFallbackCount = 0),
        // 默认要 2 次成功轨迹才蒸馏 SOP；这个用例只跑 1 次，显式降到 1（否则断言会看到
        // "need 2 successful trajectories, have 1"——本轮 CI 就是这么打回的）。
        learning = LearningConfig(minSuccessfulTrajectoriesForSop = 1)
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        memory = HybridMemory.create(context) { config = config() }
    }

    @After
    fun tearDown() {
        runBlocking {
            runCatching { memory.forgetAll(scope) }
            runCatching { memory.close() }
        }
        context.deleteDatabase(dbName)
    }

    private fun textEvent(id: String, author: String, text: String): Event = Event.builder()
        .id(id)
        .author(author)
        .timestamp(clock.addAndGet(10))
        .content(
            Content.builder()
                .role(if (author == "user") "user" else "model")
                .parts(listOf(Part.builder().text(text).build()))
                .build()
        )
        .build()

    /** 只带 functionCall、没有任何 text 的事件：旧实现会被 mapNotNull 整条丢掉。 */
    private fun toolCallEvent(id: String): Event = Event.builder()
        .id(id)
        .author("model")
        .timestamp(clock.addAndGet(10))
        .content(
            Content.builder()
                .role("model")
                .parts(
                    listOf(
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder()
                                    .name("set_theme")
                                    .args(mapOf("mode" to "dark"))
                                    .build()
                            )
                            .build()
                    )
                )
                .build()
        )
        .build()

    private fun session(id: String, events: List<Event>, userId: String = user): Session =
        Session.builder(id)
            .appName(app)
            .userId(userId)
            .events(events)
            .build()

    private fun MemoryEntry.flat(): String =
        content().parts().orElse(emptyList())
            .mapNotNull { it.text().orElse(null) }
            .joinToString("\n")

    @Test
    fun addSessionToMemoryStoresToolEventsAndSearchHits() {
        val service = AdkHybridMemoryService(memory)
        val s = session(
            "sess_$suffix",
            listOf(
                textEvent("e1_$suffix", "user", "请记住我喜欢深色模式，别再问我主题"),
                toolCallEvent("e2_$suffix"),
                textEvent("e3_$suffix", "model", "已设置深色模式")
            )
        )
        service.addSessionToMemory(s).blockingAwait()

        val stats = runBlocking { memory.stats(scope) }
        assertEquals("3 个事件都应落 L4（含只带 functionCall 的工具事件）", 3, stats.rawInteractions)
        assertEquals("待压缩数达到 minInteractions 应已自动压缩", 0, stats.uncompactedInteractions)

        val response = service.searchMemory(app, user, "深色模式").blockingGet()
        assertTrue("searchMemory 应有命中", response.memories().isNotEmpty())
        val all = response.memories().joinToString("\n") { it.flat() }
        assertTrue("命中内容应包含事实正文，实际：$all", all.contains("深色模式"))
    }

    @Test
    fun searchMemoryFallsBackToAlwaysOnIndexWhenNoHits() {
        val response = AdkHybridMemoryService(memory)
            .searchMemory(app, "u_empty", "完全不存在的话题zzz")
            .blockingGet()

        assertEquals("无命中时应兜底一条 L1 索引", 1, response.memories().size)
        assertTrue(
            "兜底内容应为 alwaysOnContext（含 L1 INDEX）",
            response.memories()[0].flat().contains("L1 INDEX")
        )
    }

    @Test
    fun addFactIsImmediatelySearchable() {
        val service = AdkHybridMemoryService(memory)
        service.addFact(app, user, "preference:lang", "用户偏好英文界面", FactKind.PREFERENCE)
            .blockingAwait()

        val response = service.searchMemory(app, user, "英文界面").blockingGet()
        val all = response.memories().joinToString("\n") { it.flat() }
        assertTrue("addFact 后应可被 searchMemory 召回，实际：$all", all.contains("英文界面"))
    }

    @Test
    fun addEventsToMemoryRejectsForeignScope() {
        val service = AdkHybridMemoryService(memory)
        val foreign = Interaction(
            id = "i_foreign_$suffix",
            scope = MemoryScope(app, "other_user"),
            sessionId = "s_$suffix",
            role = Role.USER,
            text = "请记住我喜欢深色模式",
            timestampMillis = System.currentTimeMillis()
        )

        var threw = false
        try {
            service.addEventsToMemory(app, user, listOf(foreign)).blockingAwait()
        } catch (e: Throwable) {
            threw = true
        }
        assertTrue("scope 不匹配必须拒绝写入", threw)
        assertEquals("拒绝后不应写入任何行", 0, runBlocking { memory.stats(scope).rawInteractions })
    }

    @Test
    fun learnFromSessionDistillsSopFromToolEvidence() {
        val service = AdkHybridMemoryService(memory)
        val s = session(
            "learn_sess_$suffix",
            listOf(
                textEvent("l1_$suffix", "user", "帮我把周报导出成 CSV"),
                textEvent("l2_$suffix", "model", "打开设置页面"),
                textEvent("l3_$suffix", "model", "选择导出格式 CSV"),
                toolCallEvent("l4_$suffix")
            )
        )

        val result = service.learnFromSession(
            session = s,
            goal = "导出周报",
            outcome = Outcome.SUCCESS,
            verified = true
        ).blockingGet()

        assertTrue("应蒸馏出 SOP，实际：${result.reason}", result.factsUpserted.isNotEmpty())
        val fact = runBlocking { memory.loadFact(scope, result.factsUpserted.first()) }
        assertNotNull("SOP 应能从 Room 读回", fact)
        assertEquals(FactKind.SOP, fact!!.kind)
        assertTrue("SOP 正文应含步骤，实际：${fact.statement}", fact.statement.contains("打开设置页面"))
    }
}