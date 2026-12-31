package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// Independent of message retention. No prompts, filenames, URLs, credentials or user identifiers.
@Entity(tableName = "bot_usage_record", indices = [Index("created_at"), Index("task_id")])
data class UsageRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    val source: String,
    val channel: String,
    @ColumnInfo(name = "model_id") val modelId: String,
    @ColumnInfo(name = "model_name") val modelName: String,
    @ColumnInfo(name = "task_id") val taskId: String?,
    @ColumnInfo(name = "run_id") val runId: String?,
    @ColumnInfo(name = "prompt_tokens") val promptTokens: Int?,
    @ColumnInfo(name = "completion_tokens") val completionTokens: Int?,
    @ColumnInfo(name = "cached_tokens") val cachedTokens: Int?,
)
