package me.rerere.rikkahub.data.db.dao

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.UsageRecordEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class UsageRecordDAOTest {
    private lateinit var database: AppDatabase
    private lateinit var dao: UsageRecordDAO

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
        ).openHelperFactory(RequerySQLiteOpenHelperFactory()).build()
        dao = database.usageRecordDao()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun requestsAreCountedPerLocalDayForTheSourceSinceTheStart() = runBlocking {
        insert("2026-08-11T23:00:00", "CHAT")
        insert("2026-08-12T00:30:00", "CHAT")
        insert("2026-08-12T23:59:00", "CHAT")
        insert("2026-08-12T12:00:00", "TITLE")
        insert("2026-08-13T08:00:00", "CHAT")

        val counts = dao.getRequestCountPerDay("CHAT", epochMillis("2026-08-12T00:00:00"))

        assertEquals(mapOf("2026-08-12" to 2, "2026-08-13" to 1), counts.associate { it.day to it.count })
    }

    @Test
    fun denominatorExcludesUnknownAndLegacyButCountsExplicitMisses() = runBlocking {
        val date = "2026-08-13T08:00:00"
        insert(date, "CHAT", 4, null)
        insert(date, "CHAT", 0, false)
        assertEquals(null, dao.getTotals().measuredHitRate())
        insert(date, "CHAT", 8, true)
        insert(date, "CHAT", 0, true)
        val totals = dao.getTotals()
        assertEquals(40L, totals.promptTokens)
        assertEquals(12L, totals.cachedTokens)
        assertEquals(20L, totals.measuredInput)
        assertEquals(8L, totals.measuredCached)
        assertEquals(40.0, totals.measuredHitRate()!!, 0.00001)
        assertEquals(totals, dao.getTotalsByBucket("%Y-%m-%d", 0).single().totals)
        assertEquals(totals, dao.getTotalsByModel(0).single().totals)
    }

    @Test
    fun backgroundReplayOnlyCountsOnceAndModelsKeepIndependentDenominators() = runBlocking {
        val date = "2026-08-13T08:00:00"
        repeat(2) { insert(date, "CHAT", 8, true, "work", "same-reply") }
        repeat(2) { insert(date, "CHAT", 0, true, "work") }
        insert(date, "CHAT", 0, false, "instant", "another-reply")
        val stats = dao.getTotalsByModel(0).associate { it.modelId to it.totals }
        assertEquals(40L, dao.getTotals().promptTokens)
        assertEquals(30L, stats.getValue("work").measuredInput)
        assertEquals(8L, stats.getValue("work").measuredCached)
        assertEquals(null, stats.getValue("instant").measuredHitRate())
    }

    private suspend fun insert(
        localDateTime: String,
        source: String,
        cached: Int = 0,
        reported: Boolean? = null,
        model: String? = null,
        background: String? = null,
    ) {
        dao.insert(
            UsageRecordEntity(
                createdAt = epochMillis(localDateTime),
                source = source,
                providerId = null,
                modelId = model,
                backgroundKey = background,
                modelName = null,
                assistantId = null,
                conversationId = null,
                promptTokens = 10,
                completionTokens = 1,
                cachedTokens = cached,
                cacheReported = reported,
            )
        )
    }

    private fun epochMillis(localDateTime: String): Long =
        LocalDateTime.parse(localDateTime).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
}
