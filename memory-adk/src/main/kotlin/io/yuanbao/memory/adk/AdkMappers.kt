package io.yuanbao.memory.adk

import com.google.adk.events.Event
import com.google.adk.memory.MemoryEntry
import com.google.adk.sessions.Session
import com.google.genai.types.Content
import com.google.genai.types.Part
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Single
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.api.RecallHit
import io.yuanbao.memory.api.Role
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * ADK Java 是 RxJava3 契约；核心库是 suspend 契约。
 * 用 Single.create + 协程异步发射，不用 runBlocking 占住订阅线程，
 * 也不假设 Runner 一定在 IO 线程订阅。
 */
internal fun <T : Any> rxSingle(block: suspend () -> T): Single<T> = Single.create<T> { emitter ->
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val job = scope.launch {
        try {
            if (!emitter.isDisposed) emitter.onSuccess(block())
        } catch (e: Throwable) {
            if (!emitter.isDisposed) emitter.onError(e)
        }
    }
    emitter.setCancellable {
        job.cancel()
        scope.cancel()
    }
}

internal fun rxCompletable(block: suspend () -> Unit): Completable =
    rxSingle { block(); Unit }.ignoreElement()

/**
 * 把 ADK 的 Content 拍平成可入库文本。
 *
 * 只取 Part.text() 会让 functionCall / functionResponse 事件整条被丢掉：
 * L4 里看不到工具步骤，学习管线的验证门也就永远拿不到「执行证据」。
 * 这里给工具调用/结果合成一行可回放的文本，调用方据此把角色标成 TOOL。
 */
internal fun Event.flattenText(maxChars: Int = 400): String {
    val content = content().orElse(null) ?: return ""
    val pieces = content.parts().orElse(emptyList()).mapNotNull { part ->
        val raw = part.text().orElse(null)?.trim()
        if (!raw.isNullOrBlank()) {
            raw
        } else {
            val call = part.functionCall().orElse(null)
            val response = part.functionResponse().orElse(null)
            when {
                call != null -> "tool_call:" + call.name().orElse("?") +
                    " args=" + call.args().orElse(emptyMap()).toString().take(maxChars)
                response != null -> "tool_result:" + response.name().orElse("?") +
                    " -> " + response.response().orElse(emptyMap()).toString().take(maxChars)
                else -> null
            }
        }
    }
    return pieces.joinToString("\n").trim()
}

/** 该事件是否携带工具执行（functionCall / functionResponse）。 */
internal fun Event.carriesToolExecution(): Boolean {
    val content = content().orElse(null) ?: return false
    return content.parts().orElse(emptyList()).any {
        it.functionCall().isPresent || it.functionResponse().isPresent
    }
}

/**
 * ADK 事件时间单位归一化网关。
 * Java / Kotlin ADK 的 Event.timestamp 默认取自 epoch millis；Python 侧序列化常用秒。
 * 量级判定避免把秒当毫秒（会让衰减与 TTL 偏移 1000 倍）。
 */
object AdkTime {
    private const val MILLIS_FLOOR = 1_000_000_000_000L // ~2001-09，低于它按秒处理

    fun toEpochMillis(raw: Long, fallbackMillis: Long = System.currentTimeMillis()): Long =
        when {
            raw <= 0L -> fallbackMillis
            raw < MILLIS_FLOOR -> raw * 1000L
            else -> raw
        }

    fun iso(millis: Long): String = Instant.ofEpochMilli(millis).toString()
}

/**
 * Session -> Interaction。用 event.id() 作为幂等键：
 * 同一 session 被多次 addSessionToMemory 也只会 INSERT OR IGNORE，不会重复累积、
 * 更不会把已压缩的 L4 行重置回未压缩。
 */
@Suppress("UNCHECKED_CAST")
internal fun Session.toInteractions(): List<Interaction> {
    // events() 在不同版本可能是 List<Event> 或原始 List，统一按 List<*> 防御解析。
    val events = events() as List<*>
    val scope = MemoryScope(appName(), userId())
    val now = System.currentTimeMillis()
    return events.filterIsInstance<Event>().mapNotNull { e ->
        val text = e.flattenText()
        if (text.isBlank()) return@mapNotNull null
        val author = e.author()?.lowercase().orEmpty()
        val toolEvent = e.carriesToolExecution()
        Interaction(
            id = "adk_" + e.id(),
            scope = scope,
            sessionId = id(),
            role = when {
                toolEvent -> Role.TOOL
                author == "user" -> Role.USER
                author == "system" -> Role.SYSTEM
                else -> Role.AGENT
            },
            text = text,
            timestampMillis = AdkTime.toEpochMillis(e.timestamp(), now),
            metadata = mapOf("adk_event_id" to e.id(), "author" to author)
        )
    }
}

/** RecallHit -> MemoryEntry：只带命中事实的紧凑渲染，不带完整历史。 */
internal fun RecallHit.toMemoryEntry(): MemoryEntry =
    MemoryEntry.builder()
        .content(Content.fromParts(Part.fromText(render())))
        .author("memory")
        // 用 abstract 的 timestamp(String) 而非 convenience 的 timestamp(Instant)，
        // 兼容 0.1.x 与 1.x 的 Builder 差异。
        .timestamp(AdkTime.iso(fact.updatedAtMillis))
        .build()

internal fun indexEntry(text: String): MemoryEntry =
    MemoryEntry.builder()
        .content(Content.fromParts(Part.fromText(text)))
        .author("memory")
        .build()
