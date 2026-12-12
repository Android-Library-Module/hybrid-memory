package io.yuanbao.memory.longterm.room

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        InteractionEntity::class,
        FactEntity::class,
        EpisodeEntity::class,
        MetaEntity::class,
        TrajectoryEntity::class,
        SkillUsageEntity::class,
        FeedbackEntity::class
    ],
    version = MEMORY_SCHEMA_VERSION,
    exportSchema = true
)
abstract class MemoryDatabase : RoomDatabase() {
    abstract fun interactionDao(): InteractionDao
    abstract fun factDao(): FactDao
    abstract fun episodeDao(): EpisodeDao
    abstract fun metaDao(): MetaDao
    abstract fun trajectoryDao(): TrajectoryDao
    abstract fun skillUsageDao(): SkillUsageDao
    abstract fun feedbackDao(): FeedbackDao

    companion object {
        fun create(context: Context, name: String): MemoryDatabase =
            Room.databaseBuilder(context.applicationContext, MemoryDatabase::class.java, name)
                // schema 已导出（memory-core/schemas），CI 会把生成的 1.json 作为产物上传；
                // 仍然是开发期策略：降级/升级不匹配时重建。正式发布前必须补 Migration 并去掉这行。
                .fallbackToDestructiveMigration()
                .build()
    }
}
