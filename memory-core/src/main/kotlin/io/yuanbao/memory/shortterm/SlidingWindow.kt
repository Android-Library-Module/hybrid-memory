package io.yuanbao.memory.shortterm

import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.MemoryConfig
import io.yuanbao.memory.api.MemoryScope

/**
 * 进程内滑动窗口：按条数 + token 双预算驱逐。
 * 被驱逐的交互并没有丢——它们已经写进 L4 事件日志，只是不再常驻上下文。
 * hydrate() 让进程重启后能从 L4 恢复最近若干轮，避免「重开 App 就失忆」。
 */
internal class SlidingWindow(private val config: MemoryConfig) {
    private val lock = Any()
    private val buffers = HashMap<String, ArrayDeque<Interaction>>()
    private val hydrated = HashSet<String>()

    fun append(interaction: Interaction): List<Interaction> = synchronized(lock) {
        val key = interaction.scope.namespace
        hydrated.add(key)
        val deque = buffers.getOrPut(key) { ArrayDeque() }
        deque.addLast(interaction)
        evictOverBudget(deque)
    }

    /** Room 返回的是「最新在前」，这里反转后再按时间顺序灌入窗口。 */
    fun hydrate(scope: MemoryScope, recentNewestFirst: List<Interaction>) {
        synchronized(lock) {
            val key = scope.namespace
            if (hydrated.contains(key)) return@synchronized
            hydrated.add(key)
            val deque = buffers.getOrPut(key) { ArrayDeque() }
            recentNewestFirst.asReversed().forEach { deque.addLast(it) }
            evictOverBudget(deque)
        }
    }

    private fun evictOverBudget(deque: ArrayDeque<Interaction>): List<Interaction> {
        val evicted = ArrayList<Interaction>()
        var tokens = deque.sumOf { it.tokenEstimate }
        while (deque.size > config.shortTermCapacity || tokens > config.shortTermTokenBudget) {
            if (deque.size <= 1) break // 至少保留当前这一轮
            val old = deque.removeFirst()
            evicted += old
            tokens -= old.tokenEstimate
        }
        return evicted
    }

    fun snapshot(scope: MemoryScope): List<Interaction> = synchronized(lock) {
        buffers[scope.namespace]?.toList() ?: emptyList()
    }

    fun size(scope: MemoryScope): Int = synchronized(lock) { buffers[scope.namespace]?.size ?: 0 }

    fun isHydrated(scope: MemoryScope): Boolean = synchronized(lock) { hydrated.contains(scope.namespace) }

    fun clear(scope: MemoryScope) {
        synchronized(lock) {
            buffers.remove(scope.namespace)
            hydrated.remove(scope.namespace)
        }
    }
}
