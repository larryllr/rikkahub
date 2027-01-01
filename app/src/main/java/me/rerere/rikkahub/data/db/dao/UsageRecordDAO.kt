package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import me.rerere.rikkahub.data.db.entity.UsageRecordEntity

private const val USAGE_COLUMNS =
    "COALESCE(SUM(prompt_tokens), 0) AS promptTokens, " +
        "COALESCE(SUM(completion_tokens), 0) AS completionTokens, " +
        "COALESCE(SUM(cached_tokens), 0) AS cachedTokens, " +
        "COALESCE(SUM(CASE WHEN cache_reported = 1 THEN prompt_tokens ELSE 0 END), 0) AS measuredInput, " +
        "COALESCE(SUM(CASE WHEN cache_reported = 1 THEN cached_tokens ELSE 0 END), 0) AS measuredCached "

@Dao
interface UsageRecordDAO {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(record: UsageRecordEntity)

    @Query("SELECT " + USAGE_COLUMNS + "FROM usage_record WHERE created_at >= :since")
    suspend fun getTotals(since: Long = 0): UsageTotals

    /** 按本地时间分桶汇总，[format] 是 strftime 格式，比如按天用 `%Y-%m-%d`、按月用 `%Y-%m` */
    @Query(
        "SELECT strftime(:format, created_at / 1000, 'unixepoch', 'localtime') AS bucket, " +
            USAGE_COLUMNS +
            "FROM usage_record WHERE created_at >= :since GROUP BY bucket ORDER BY bucket"
    )
    suspend fun getTotalsByBucket(format: String, since: Long): List<UsageBucket>

    /** 每天（本地日期 `yyyy-MM-dd`）某类请求的次数 */
    @Query(
        "SELECT strftime('%Y-%m-%d', created_at / 1000, 'unixepoch', 'localtime') AS day, COUNT(*) AS count " +
            "FROM usage_record WHERE source = :source AND created_at >= :since GROUP BY day"
    )
    suspend fun getRequestCountPerDay(source: String, since: Long): List<DayCount>

    // 回填的旧记录可能只有 model_id 没有 model_name，按 model_id 归并，名称取任意一条非空的
    @Query(
        "SELECT model_id AS modelId, MAX(model_name) AS modelName, " +
            USAGE_COLUMNS +
            "FROM usage_record WHERE created_at >= :since " +
            "GROUP BY COALESCE(model_id, model_name) " +
            "ORDER BY SUM(prompt_tokens + completion_tokens) DESC"
    )
    suspend fun getTotalsByModel(since: Long): List<ModelUsage>

    @Query(
        "SELECT source, SUM(prompt_tokens) AS promptTokens, SUM(completion_tokens) AS completionTokens, " +
            "SUM(cached_tokens) AS cachedTokens " +
            "FROM usage_record WHERE created_at >= :since " +
            "GROUP BY source ORDER BY SUM(prompt_tokens + completion_tokens) DESC"
    )
    suspend fun getTotalsBySource(since: Long): List<SourceUsage>
}

data class UsageTotals(
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
    val measuredInput: Long = 0,
    val measuredCached: Long = 0,
)

fun UsageTotals.measuredHitRate(): Double? =
    if (measuredInput > 0 && measuredCached in 0..measuredInput) measuredCached * 100.0 / measuredInput else null

data class DayCount(
    val day: String,
    val count: Int,
)

data class UsageBucket(
    val bucket: String,
    @Embedded val totals: UsageTotals,
)

data class ModelUsage(
    val modelId: String?,
    val modelName: String?,
    @Embedded val totals: UsageTotals,
)

data class SourceUsage(
    val source: String,
    val promptTokens: Long,
    val completionTokens: Long,
    val cachedTokens: Long,
)
