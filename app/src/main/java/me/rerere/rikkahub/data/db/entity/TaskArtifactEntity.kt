package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Structured deliverables emitted by Task Sessions via `task_report(artifacts=[...])`.
 * Main Bot references them inline via `<artifact id="..." />` without re-writing raw HTML/media.
 */
@Entity(
    tableName = "task_artifacts",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["task_conversation_id"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [
        Index(value = ["task_conversation_id", "created_at_ms"]),
        Index(value = ["created_at_ms"]),
    ],
)
data class TaskArtifactEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("task_conversation_id")
    val taskConversationId: String,
    @ColumnInfo("type")
    val type: String,
    @ColumnInfo("title")
    val title: String,
    @ColumnInfo("description")
    val description: String,
    @ColumnInfo("uri_or_path")
    val uriOrPath: String? = null,
    @ColumnInfo("content")
    val content: String? = null,
    @ColumnInfo("mime_type")
    val mimeType: String? = null,
    @ColumnInfo("created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo("expose_to_parent", defaultValue = "0")
    val exposeToParent: Boolean = false,
)
