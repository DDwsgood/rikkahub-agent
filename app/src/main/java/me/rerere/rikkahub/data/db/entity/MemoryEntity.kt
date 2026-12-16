package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(indices = [Index(value = ["assistant_id"])])
data class MemoryEntity(
    @PrimaryKey(true)
    val id: Int = 0,
    @ColumnInfo("assistant_id")
    val assistantId: String,
    @ColumnInfo("content")
    val content: String = "",
    @ColumnInfo("category", defaultValue = "'preferences'")
    val category: String = "preferences",
    @ColumnInfo("pinned", defaultValue = "0")
    val pinned: Boolean = false,
    @ColumnInfo("updated_at_ms", defaultValue = "0")
    val updatedAtMs: Long = 0L,
    @ColumnInfo("source_task_id")
    val sourceTaskId: String? = null,
)
