package me.rerere.rikkahub.data.db.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration_34_35_Test {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        RequerySQLiteOpenHelperFactory(),
    )

    @Test
    fun keepsOldReadingsWithoutInventingCacheCoverage() {
        val name = "migration-34-35-test"
        helper.createDatabase(name, 34).use { db ->
            db.execSQL(
                "INSERT INTO usage_record (created_at, source, prompt_tokens, completion_tokens, cached_tokens) " +
                    "VALUES (1000, 'CHAT', 1500, 10, 0), (2000, 'CHAT', 1700, 9, 1100)"
            )
        }
        helper.runMigrationsAndValidate(name, 35, true, Migration_34_35).use { db ->
            db.query("SELECT prompt_tokens, completion_tokens, cached_tokens, cache_reported FROM usage_record ORDER BY id")
                .use { rows ->
                    assertEquals(2, rows.count)
                    for (expected in listOf(listOf(1500, 10, 0), listOf(1700, 9, 1100))) {
                        assertTrue(rows.moveToNext())
                        assertEquals(expected, (0..2).map { rows.getInt(it) })
                        assertTrue(rows.isNull(3))
                    }
                }
        }
    }
}
