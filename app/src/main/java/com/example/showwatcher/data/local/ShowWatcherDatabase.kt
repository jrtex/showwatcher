package com.example.showwatcher.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** v2: adds the manual "canceled" flag on shows. */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE shows ADD COLUMN canceled INTEGER NOT NULL DEFAULT 0")
    }
}

/** v3: adds the manual "renewed" flag, premiere dates, and the archived-show check timestamp. */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE shows ADD COLUMN renewed INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE shows ADD COLUMN manualPremiereDate TEXT")
        db.execSQL("ALTER TABLE shows ADD COLUMN seasonAirDate TEXT")
        db.execSQL("ALTER TABLE shows ADD COLUMN tmdbCheckedAt INTEGER")
    }
}

@Database(
    entities = [ShowEntity::class, EpisodeEntity::class, SeasonCacheMetaEntity::class],
    version = 3,
    exportSchema = false,
)
abstract class ShowWatcherDatabase : RoomDatabase() {
    abstract fun showDao(): ShowDao
    abstract fun episodeDao(): EpisodeDao
    abstract fun seasonCacheDao(): SeasonCacheDao
}
