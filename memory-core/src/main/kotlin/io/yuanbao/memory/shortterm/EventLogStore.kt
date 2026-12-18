package io.yuanbao.memory.shortterm

import io.yuanbao.memory.api.CompactionConfig
import io.yuanbao.memory.api.Interaction
import io.yuanbao.memory.api.escapeLike
import io.yuanbao.memory.longterm.room.MemoryDatabase
import io.yuanbao.memory.longterm.room.PendingStats
import io.yuanbao.memory.longterm.room.toEntity
import io.yuanbao.memory.longterm.room.toModel

/** L4 追加日志：Room 是唯一真源，窗口只是它的活跃投影。 */
internal class EventLogStore(
    private val db: MemoryDatabase,
    private val compaction: CompactionConfig
) {

    /** INSERT OR IGNORE：重复 addSessionToMemory 不会把 compacted 重置回 false。 */
    suspend fun append(interaction: Interaction) {
        db.interactionDao().insertIgnoringExisting(listOf(interaction.toEntity()))
    }

    suspend fun appendAll(interactions: List<Interaction>) {
        if (interactions.isEmpty()) return
        interactions.chunked(compaction.idChunkSize).forEach { chunk ->
            db.interactionDao().insertIgnoringExisting(chunk.map { it.toEntity() })
        }
    }

    suspend fun pendingStats(scopeNamespace: String): PendingStats =
        db.interactionDao().pendingStats(scopeNamespace)

    suspend fun pendingCount(scopeNamespace: String): Int =
        db.interactionDao().uncompactedCount(scopeNamespace)

    suspend fun pendingTokens(scopeNamespace: String): Int =
        db.interactionDao().uncompactedTokens(scopeNamespace)

    suspend fun pending(scopeNamespace: String, limit: Int): List<Interaction> =
        db.interactionDao().uncompacted(scopeNamespace, limit).map { it.toModel() }

    suspend fun recent(scopeNamespace: String, limit: Int): List<Interaction> =
        db.interactionDao().recent(scopeNamespace, limit).map { it.toModel() }

    suspend fun markCompacted(scopeNamespace: String, ids: List<String>, episodeId: String) {
        ids.chunked(compaction.idChunkSize).forEach { chunk ->
            db.interactionDao().markCompacted(scopeNamespace, chunk, episodeId)
        }
    }

    suspend fun archiveText(scopeNamespace: String, query: String, limit: Int): List<Interaction> =
        db.interactionDao().searchText(scopeNamespace, escapeLike(query), limit).map { it.toModel() }
}
