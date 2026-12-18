package io.yuanbao.memory.longterm.room

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert

@Dao
interface InteractionDao {
    /**
     * 事件日志只追加：ADK 允许同一 session 被多次 addSessionToMemory，
     * 用 IGNORE 保证幂等，绝不能用 @Upsert（会把已压缩行的 compacted 覆盖回 false）。
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnoringExisting(rows: List<InteractionEntity>): List<Long>

    @Query(
        "SELECT COUNT(*) AS pendingCount, COALESCE(SUM(tokenEstimate), 0) AS pendingTokens " +
            "FROM interactions WHERE scope = :scope AND compacted = 0"
    )
    suspend fun pendingStats(scope: String): PendingStats

    @Query("SELECT * FROM interactions WHERE scope = :scope AND compacted = 0 ORDER BY timestampMillis ASC LIMIT :limit")
    suspend fun uncompacted(scope: String, limit: Int): List<InteractionEntity>

    @Query("SELECT COUNT(*) FROM interactions WHERE scope = :scope AND compacted = 0")
    suspend fun uncompactedCount(scope: String): Int

    @Query("SELECT COALESCE(SUM(tokenEstimate), 0) FROM interactions WHERE scope = :scope AND compacted = 0")
    suspend fun uncompactedTokens(scope: String): Int

    @Query("UPDATE interactions SET compacted = 1, episodeId = :episodeId WHERE scope = :scope AND id IN (:ids)")
    suspend fun markCompacted(scope: String, ids: List<String>, episodeId: String)

    @Query("SELECT * FROM interactions WHERE scope = :scope ORDER BY timestampMillis DESC LIMIT :limit")
    suspend fun recent(scope: String, limit: Int): List<InteractionEntity>

    @Query(
        "SELECT * FROM interactions WHERE scope = :scope AND sessionId = :sessionId " +
            "ORDER BY timestampMillis ASC LIMIT :limit"
    )
    suspend fun bySession(scope: String, sessionId: String, limit: Int): List<InteractionEntity>

    @Query(
        "SELECT * FROM interactions WHERE scope = :scope " +
            "AND text LIKE '%' || :q || '%' ESCAPE '\\' " +
            "ORDER BY timestampMillis DESC LIMIT :limit"
    )
    suspend fun searchText(scope: String, q: String, limit: Int): List<InteractionEntity>

    @Query("DELETE FROM interactions WHERE scope = :scope AND compacted = 1 AND timestampMillis < :before")
    suspend fun pruneArchive(scope: String, before: Long)

    @Query("SELECT COUNT(*) FROM interactions WHERE scope = :scope")
    suspend fun count(scope: String): Int

    @Query("DELETE FROM interactions WHERE scope = :scope")
    suspend fun deleteScope(scope: String)
}

@Dao
interface FactDao {
    @Upsert suspend fun upsertAll(rows: List<FactEntity>)

    @Query("SELECT * FROM facts WHERE scope = :scope")
    suspend fun all(scope: String): List<FactEntity>

    @Query("SELECT * FROM facts WHERE scope = :scope AND id = :id LIMIT 1")
    suspend fun byId(scope: String, id: String): FactEntity?

    @Query("SELECT * FROM facts WHERE scope = :scope AND key = :key LIMIT 1")
    suspend fun byKey(scope: String, key: String): FactEntity?

    @Query("SELECT * FROM facts WHERE scope = :scope ORDER BY salience DESC, updatedAtMillis DESC LIMIT :limit")
    suspend fun topSalient(scope: String, limit: Int): List<FactEntity>

    /** 带 scope 条件：宿主传入其它 scope 的 factId 时必须是 no-op，而不是误删别人的数据。 */
    @Query("DELETE FROM facts WHERE scope = :scope AND id IN (:ids)")
    suspend fun deleteByIds(scope: String, ids: List<String>)

    @Query("DELETE FROM facts WHERE scope = :scope")
    suspend fun deleteScope(scope: String)

    @Query("SELECT COUNT(*) FROM facts WHERE scope = :scope")
    suspend fun count(scope: String): Int

    @Query(
        "SELECT * FROM facts WHERE scope = :scope " +
            "AND (statement LIKE '%' || :q || '%' ESCAPE '\\' OR key LIKE '%' || :q || '%' ESCAPE '\\') " +
            "ORDER BY salience DESC LIMIT :limit"
    )
    suspend fun searchText(scope: String, q: String, limit: Int): List<FactEntity>
}

@Dao
interface EpisodeDao {
    @Upsert suspend fun upsert(row: EpisodeEntity)

    @Upsert suspend fun upsertAll(rows: List<EpisodeEntity>)

    @Query("SELECT * FROM episodes WHERE scope = :scope AND id = :id LIMIT 1")
    suspend fun byId(scope: String, id: String): EpisodeEntity?

    @Query("SELECT * FROM episodes WHERE scope = :scope ORDER BY createdAtMillis DESC LIMIT :limit")
    suspend fun recent(scope: String, limit: Int): List<EpisodeEntity>

    @Query(
        "SELECT * FROM episodes WHERE scope = :scope " +
            "AND summary LIKE '%' || :q || '%' ESCAPE '\\' " +
            "ORDER BY createdAtMillis DESC LIMIT :limit"
    )
    suspend fun searchText(scope: String, q: String, limit: Int): List<EpisodeEntity>

    @Query("SELECT COUNT(*) FROM episodes WHERE scope = :scope")
    suspend fun count(scope: String): Int

    @Query("DELETE FROM episodes WHERE scope = :scope")
    suspend fun deleteScope(scope: String)
}

@Dao
interface MetaDao {
    @Upsert suspend fun upsert(row: MetaEntity)

    @Query("SELECT * FROM memory_meta WHERE scope = :scope LIMIT 1")
    suspend fun get(scope: String): MetaEntity?

    @Query("DELETE FROM memory_meta WHERE scope = :scope")
    suspend fun deleteScope(scope: String)
}

@Dao
interface TrajectoryDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnoringExisting(row: TrajectoryEntity): Long

    @Query(
        "SELECT * FROM trajectories WHERE scope = :scope AND goal = :goal " +
            "ORDER BY timestampMillis DESC LIMIT :limit"
    )
    suspend fun byGoal(scope: String, goal: String, limit: Int): List<TrajectoryEntity>

    @Query("SELECT COUNT(*) FROM trajectories WHERE scope = :scope")
    suspend fun count(scope: String): Int

    @Query("SELECT COUNT(*) FROM trajectories WHERE scope = :scope AND verified = 1")
    suspend fun verifiedCount(scope: String): Int

    @Query(
        "DELETE FROM trajectories WHERE id IN " +
            "(SELECT id FROM trajectories WHERE scope = :scope ORDER BY timestampMillis ASC LIMIT :n)"
    )
    suspend fun pruneOldest(scope: String, n: Int)

    @Query("DELETE FROM trajectories WHERE scope = :scope")
    suspend fun deleteScope(scope: String)
}

@Dao
interface SkillUsageDao {
    @Upsert suspend fun upsert(row: SkillUsageEntity)

    @Query("SELECT * FROM skill_usage WHERE factId = :factId LIMIT 1")
    suspend fun byId(factId: String): SkillUsageEntity?

    @Query("SELECT * FROM skill_usage WHERE scope = :scope")
    suspend fun all(scope: String): List<SkillUsageEntity>

    @Query("SELECT COUNT(*) FROM skill_usage WHERE scope = :scope")
    suspend fun count(scope: String): Int

    @Query("DELETE FROM skill_usage WHERE scope = :scope")
    suspend fun deleteScope(scope: String)
}

@Dao
interface FeedbackDao {
    @Insert suspend fun insert(row: FeedbackEntity): Long

    @Query("SELECT COUNT(*) FROM feedback WHERE scope = :scope AND kind = :kind")
    suspend fun countByKind(scope: String, kind: String): Int

    @Query("DELETE FROM feedback WHERE scope = :scope")
    suspend fun deleteScope(scope: String)
}
