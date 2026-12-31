package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.UsageRecordEntity

data class UsageBucket(
    val day: String,
    val modelId: String,
    val modelName: String,
    val source: String,
    val channel: String,
    val requests: Long,
    val reported: Long,
    val input: Long,
    val output: Long,
    val cached: Long,
)

@Dao
interface UsageRecordDao {
    @Insert
    suspend fun insert(record: UsageRecordEntity)

    @Query(
        "SELECT strftime('%Y-%m-%d', created_at/1000, 'unixepoch','localtime') AS day, " +
            "model_id AS modelId, model_name AS modelName, source, channel, " +
            "COUNT(*) AS requests, COUNT(prompt_tokens) AS reported, " +
            "COALESCE(SUM(prompt_tokens),0) AS input, COALESCE(SUM(completion_tokens),0) AS output, " +
            "COALESCE(SUM(cached_tokens),0) AS cached FROM bot_usage_record WHERE created_at >= :since " +
            "GROUP BY day, model_id, model_name, source, channel ORDER BY day"
    )
    fun observeUsage(since: Long): Flow<List<UsageBucket>>

    @Query("SELECT SUM(prompt_tokens + completion_tokens) FROM bot_usage_record WHERE task_id = :taskId")
    fun observeTaskTokens(taskId: String): Flow<Long?>

    @Query("DELETE FROM bot_usage_record")
    suspend fun clear()
}
