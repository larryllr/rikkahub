package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.db.DatabaseMigrationTracker

// Keep the original table in place. Old readings lack cache coverage and a background identity.
val Migration_34_35 = object : Migration(34, 35) {
    override fun migrate(db: SupportSQLiteDatabase) {
        DatabaseMigrationTracker.onMigrationStart(34, 35)
        try {
            db.execSQL("ALTER TABLE usage_record ADD COLUMN cache_reported INTEGER")
            db.execSQL("ALTER TABLE usage_record ADD COLUMN background_key TEXT")
            db.execSQL("CREATE UNIQUE INDEX index_usage_record_background_key ON usage_record (background_key)")
        } finally {
            DatabaseMigrationTracker.onMigrationEnd()
        }
    }
}
