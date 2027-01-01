package me.rerere.rikkahub.ui.pages.stats

import android.graphics.Bitmap
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import java.io.File
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.UsageRecordEntity
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext

@RunWith(AndroidJUnit4::class)
class CacheStatsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun coldReadsAreDistinctFromUnavailableTelemetry() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(RequerySQLiteOpenHelperFactory()).build()
        try {
            runBlocking {
                for ((name, value) in listOf("Work" to 900, "Cold" to 0, "Instant" to null)) {
                    db.usageRecordDao().insert(UsageRecordEntity(
                        createdAt = System.currentTimeMillis(), source = "CHAT",
                        providerId = null, modelId = null, modelName = name, assistantId = null,
                        conversationId = null, promptTokens = 1000, completionTokens = 15,
                        cachedTokens = value ?: 0, cacheReported = value != null,
                    ))
                }
            }
            val vm = StatsVM(db.conversationDao(), db.messageNodeDao(), db.usageRecordDao(), GlobalContext.get().get())
            compose.setContent {
                MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                    CompositionLocalProvider(LocalSettings provides Settings(), LocalNavController provides Navigator(mutableListOf())) {
                        StatsPage(vm)
                    }
                }
            }
            compose.waitUntil(10_000) { !vm.stats.value.isLoading && vm.usage.value != null }
            val list = compose.onNode(hasScrollToIndexAction())
            fun read(text: String) {
                list.performScrollToNode(hasText(text, substring = true))
                compose.onNodeWithText(text, substring = true).assertIsDisplayed()
            }
            fun capture(name: String, index: Int) {
                if (InstrumentationRegistry.getArguments().getString("cacheStatsCapture") != "true") return
                list.performScrollToIndex(index)
                val image = compose.onRoot().captureToImage().asAndroidBitmap()
                File(context.cacheDir, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            read("%.1f%%".format(45.0))
            capture("cache-totals", 3)
            val rate = context.getString(R.string.stats_page_cache_hit_rate)
            read("$rate " + "%.1f%%".format(90.0))
            read("$rate " + "%.1f%%".format(0.0))
            read("$rate " + context.getString(R.string.kuan_usage_unreported))
            capture("cache-models", 5)
        } finally {
            db.close()
        }
    }
}
