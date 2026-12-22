package me.rerere.rikkahub.data.repository

import androidx.room.RoomDatabase
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.bot.isSystemProtectedScheduledJob
import me.rerere.rikkahub.data.db.dao.ScheduledJobDao
import me.rerere.rikkahub.data.db.dao.ScheduledJobRunDao
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity

class ScheduledJobRepository(
    private val dao: ScheduledJobDao,
    private val runDao: ScheduledJobRunDao? = null,
    private val database: RoomDatabase? = null,
) {
    suspend fun getAll(): List<ScheduledJobEntity> = dao.getAll()
    fun observeAll(): Flow<List<ScheduledJobEntity>> = dao.observeAll()
    suspend fun getById(id: String): ScheduledJobEntity? = dao.getById(id)
    suspend fun getEnabled(): List<ScheduledJobEntity> = dao.getEnabled()
    /** Inserts a new job or updates an existing row without touching its run history. */
    suspend fun upsert(job: ScheduledJobEntity) = dao.upsertKeepingRunCount(job)
    suspend fun update(job: ScheduledJobEntity) = dao.updateKeepingRunCount(job)
    suspend fun deleteById(id: String) {
        if (isSystemProtectedScheduledJob(id)) return
        val block: suspend () -> Unit = {
            // Explicit run cleanup (FK CASCADE is the v34 backstop) so deletion is atomic.
            runDao?.deleteAllForJob(id)
            dao.deleteById(id)
        }
        if (database != null) database.withTransaction { block() } else block()
    }
    suspend fun listFiltered(tag: String?, mode: String?, enabled: Boolean?): List<ScheduledJobEntity> =
        dao.listFiltered(tag, mode, enabled)
}
