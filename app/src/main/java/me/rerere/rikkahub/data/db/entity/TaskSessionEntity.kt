package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Persistent metadata linking a `ConversationEntity` to its Bot session role
 * (MAIN_BOT, isolated TASK, or SCRATCHPAD), its `agent_runs` ledger entry,
 * granted capability packs, model tier, live progress counters, and any active
 * clarification/capability-escalation payload.
 */
@Entity(
    tableName = "task_sessions",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [
        Index(value = ["session_kind", "updated_at_ms"]),
        Index(value = ["status", "updated_at_ms"]),
        Index(value = ["parent_conversation_id"]),
        Index(value = ["agent_run_id"]),
    ],
)
data class TaskSessionEntity(
    @PrimaryKey
    @ColumnInfo("conversation_id")
    val conversationId: String,
    @ColumnInfo("parent_conversation_id")
    val parentConversationId: String? = null,
    @ColumnInfo("agent_run_id")
    val agentRunId: String? = null,
    @ColumnInfo("session_kind", defaultValue = "'task'")
    val sessionKind: String = "task",
    @ColumnInfo("trigger_source", defaultValue = "'user_dispatch'")
    val triggerSource: String = "user_dispatch",
    @ColumnInfo("title", defaultValue = "''")
    val title: String = "",
    @ColumnInfo("model_tier", defaultValue = "'balanced'")
    val modelTier: String = "balanced",
    @ColumnInfo("resolved_model_id")
    val resolvedModelId: String? = null,
    @ColumnInfo("granted_packs_json", defaultValue = "'[]'")
    val grantedPacksJson: String = "[]",
    /** Explicit one-time per-task capability exceptions, persisted across resume/restart. */
    @ColumnInfo("one_time_packs_json", defaultValue = "'[]'")
    val oneTimePacksJson: String = "[]",
    @ColumnInfo("presentation_mode", defaultValue = "'internal_report'")
    val presentationMode: String = "internal_report",
    @ColumnInfo("status", defaultValue = "'queued'")
    val status: String = "queued",
    @ColumnInfo("pending_request_json")
    val pendingRequestJson: String? = null,
    @ColumnInfo("summary")
    val summary: String? = null,
    @ColumnInfo("workspace_cwd")
    val workspaceCwd: String? = null,
    @ColumnInfo("trip_count", defaultValue = "0")
    val tripCount: Int = 0,
    @ColumnInfo("max_trips", defaultValue = "15")
    val maxTrips: Int = 15,
    @ColumnInfo("tokens_in", defaultValue = "0")
    val tokensIn: Long = 0L,
    @ColumnInfo("tokens_out", defaultValue = "0")
    val tokensOut: Long = 0L,
    @ColumnInfo("created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo("updated_at_ms")
    val updatedAtMs: Long,
    @ColumnInfo("finished_at_ms")
    val finishedAtMs: Long? = null,
)
