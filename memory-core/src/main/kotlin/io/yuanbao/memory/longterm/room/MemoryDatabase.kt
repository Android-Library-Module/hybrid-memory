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
    exportSchema = false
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
                // v1 -> v2 新增学习管线表。开发期允许重建；
                // 正式发布请改为 exportSchema = true 并提供 Migration。
                .fallbackToDestructiveMigration()
                .build()
    }
}
