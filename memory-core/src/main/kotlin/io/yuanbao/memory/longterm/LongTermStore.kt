package io.yuanbao.memory.longterm

import io.yuanbao.memory.api.CompactionConfig
import io.yuanbao.memory.api.Fact
import io.yuanbao.memory.api.MemoryScope
import io.yuanbao.memory.longterm.appsearch.AppSearchIndex
import io.yuanbao.memory.longterm.room.MemoryDatabase
import io.yuanbao.memory.longterm.room.toEntity

/**
 * Room 是结构化事实的真源，AppSearch 只是可重建的小索引。
 * 索引写入失败不回滚 Room：下次压缩会重放该事实。
 */
internal class LongTermStore(
    private val db: MemoryDatabase,
    private val index: AppSearchIndex,
    private val compaction: CompactionConfig
) {
    suspend fun upsertFacts(facts: List<Fact>) {
        if (facts.isEmpty()) return
        db.factDao().upsertAll(facts.map { it.toEntity() })
        runCatching { index.upsertFacts(facts) }
    }

    suspend fun deleteFacts(ids: List<String>, scope: MemoryScope) {
        if (ids.isEmpty()) return
        ids.chunked(compaction.idChunkSize).forEach { chunk ->
            db.factDao().deleteByIds(scope.namespace, chunk)
            runCatching { index.removeFacts(chunk, scope) }
        }
    }

    suspend fun deleteAllFacts(scope: MemoryScope) {
        val ids = db.factDao().all(scope.namespace).map { it.id }
        deleteFacts(ids, scope)
    }
}
