package me.rerere.rikkahub.data.db.migrations

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.DatabaseMigrationTracker
import me.rerere.rikkahub.data.model.conversationPreview
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import me.rerere.rikkahub.utils.splitSqliteMergedSurrogates

private const val TAG = "Migration_35_36"
private const val LOOKBACK_NODES = 8

/**
 * Kuan API 2.1.0 migration from Room 35 (Kuan 2.0.19 with usage_record cache_reported/background_key)
 * to Room 36 (upstream RikkaHub 3.5.1 ConversationEntity.preview + workspaces cloud sandbox columns).
 */
val Migration_35_36 = object : Migration(35, 36) {
    override fun migrate(db: SupportSQLiteDatabase) {
        Log.i(TAG, "migrate: start migrate from 35 to 36 (preview + cloud sandbox columns)")
        DatabaseMigrationTracker.onMigrationStart(35, 36)
        try {
            // 1. Upstream 34->35: ConversationEntity.preview + backfill
            db.execSQL("ALTER TABLE `ConversationEntity` ADD COLUMN `preview` TEXT NOT NULL DEFAULT ''")
            val ids = db.query("SELECT id FROM ConversationEntity").use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            var filled = 0
            ids.forEach { id ->
                val preview = runCatching { previewOf(db, id) }
                    .onFailure { Log.w(TAG, "migrate: skip conversation $id", it) }
                    .getOrNull()
                    .orEmpty()
                if (preview.isNotEmpty()) {
                    db.execSQL("UPDATE ConversationEntity SET preview = ? WHERE id = ?", arrayOf(preview, id))
                    filled++
                }
            }

            // 2. Upstream 35->36: workspaces cloud sandbox columns
            db.execSQL("ALTER TABLE `workspaces` ADD COLUMN `sandbox_config` TEXT")
            db.execSQL("ALTER TABLE `workspaces` ADD COLUMN `sandbox_id` TEXT")

            Log.i(TAG, "migrate: migrate from 35 to 36 success ($filled/${ids.size} previews)")
        } finally {
            DatabaseMigrationTracker.onMigrationEnd()
        }
    }

    private fun previewOf(db: SupportSQLiteDatabase, conversationId: String): String {
        val messages = db.query(
            "SELECT messages, select_index FROM message_node WHERE conversation_id = ? " +
                "ORDER BY node_index DESC LIMIT $LOOKBACK_NODES",
            arrayOf(conversationId),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    decodeMessages(cursor.getString(0))?.getOrNull(cursor.getInt(1))?.let(::add)
                }
            }
        }
        return conversationPreview(messages.asSequence()).replaceLoneSurrogates()
    }

    private fun decodeMessages(json: String): List<UIMessage>? =
        runCatching { JsonInstant.decodeFromString<List<UIMessage>>(json) }.getOrNull()
            ?: runCatching { JsonInstant.decodeFromString<List<UIMessage>>(json.splitSqliteMergedSurrogates()) }
                .getOrNull()
}
