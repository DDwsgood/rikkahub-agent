package me.rerere.rikkahub.data.agentrun

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM unit tests for the boot-recovery sweep logic. [AgentRunBootRecovery] takes an injectable
 * `notifyStranded` sink so the production Android notification is not needed here.
 *
 * Both ledgers (agent_runs and task_sessions) use the same process boot epoch cutoff: any row
 * that went in-flight before this process booted is stranded, while rows updated at/after the
 * boot epoch belong to this process and must be preserved.
 */
class AgentRunBootRecoveryTest {

    private val bootEpoch = 10_000_000L
    private val stale = bootEpoch - 1L
    private val fresh = bootEpoch

    private var notifiedWith: List<AgentRun>? = null
    private var notifyCount = 0

    private fun recovery(repo: AgentRunRepository): AgentRunBootRecovery =
        AgentRunBootRecovery(repo) { stranded ->
            notifyCount++
            notifiedWith = stranded
        }

    @Test
    fun `pre-boot running rows are flipped to process_lost`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repo = AgentRunRepository(dao)
        dao.insert(runRow(id = "stranded-1", status = AgentRunStatus.running, updatedAtMs = stale))
        dao.insert(runRow(id = "stranded-2", status = AgentRunStatus.awaiting_approval, updatedAtMs = stale))

        val flipped = recovery(repo).runRecovery(bootEpoch)

        assertEquals(2, flipped)
        assertEquals(AgentRunStatus.process_lost.name, repo.getById("stranded-1")!!.status)
        assertEquals(AgentRunStatus.process_lost.name, repo.getById("stranded-2")!!.status)
        assertEquals("exactly one aggregate notification", 1, notifyCount)
        assertEquals(2, notifiedWith!!.size)
    }

    @Test
    fun `rows updated at or after boot epoch are NOT swept`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repo = AgentRunRepository(dao)
        // A row touched/created after this process booted is owned by this process.
        dao.insert(runRow(id = "live-1", status = AgentRunStatus.running, updatedAtMs = fresh))

        val flipped = recovery(repo).runRecovery(bootEpoch)

        assertEquals(0, flipped)
        assertEquals(AgentRunStatus.running.name, repo.getById("live-1")!!.status)
        assertEquals("no notification when nothing was flipped", 0, notifyCount)
    }

    @Test
    fun `recent heartbeat keeps a pre-boot row alive`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repo = AgentRunRepository(dao)
        dao.insert(
            runRow(
                id = "heartbeat-1",
                status = AgentRunStatus.running,
                updatedAtMs = stale,
                heartbeatAtMs = fresh,
            )
        )

        val flipped = recovery(repo).runRecovery(bootEpoch)

        assertEquals(0, flipped)
        assertEquals(AgentRunStatus.running.name, repo.getById("heartbeat-1")!!.status)
    }

    @Test
    fun `terminal rows are never touched`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repo = AgentRunRepository(dao)
        dao.insert(runRow(id = "done-1", status = AgentRunStatus.succeeded, updatedAtMs = stale))
        dao.insert(runRow(id = "done-2", status = AgentRunStatus.failed, updatedAtMs = stale))

        val flipped = recovery(repo).runRecovery(bootEpoch)

        assertEquals(0, flipped)
        assertEquals(AgentRunStatus.succeeded.name, repo.getById("done-1")!!.status)
        assertEquals(AgentRunStatus.failed.name, repo.getById("done-2")!!.status)
    }

    @Test
    fun `recovery on an empty ledger flips nothing`() = runBlocking {
        val flipped = recovery(AgentRunRepository(FakeAgentRunDao())).runRecovery(bootEpoch)
        assertEquals(0, flipped)
    }

    @Test
    fun `mixed ledger - only the pre-boot in-flight rows flip`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repo = AgentRunRepository(dao)
        dao.insert(runRow(id = "stranded", status = AgentRunStatus.running, updatedAtMs = stale))
        dao.insert(runRow(id = "live", status = AgentRunStatus.running, updatedAtMs = fresh))
        dao.insert(runRow(id = "done", status = AgentRunStatus.succeeded, updatedAtMs = stale))
        dao.insert(runRow(id = "queued-stale", status = AgentRunStatus.queued, updatedAtMs = stale))

        val flipped = recovery(repo).runRecovery(bootEpoch)

        assertEquals(2, flipped)
        assertEquals(AgentRunStatus.process_lost.name, repo.getById("stranded")!!.status)
        assertEquals(AgentRunStatus.process_lost.name, repo.getById("queued-stale")!!.status)
        assertEquals(AgentRunStatus.running.name, repo.getById("live")!!.status)
        assertEquals(AgentRunStatus.succeeded.name, repo.getById("done")!!.status)
    }

    @Test
    fun `unknown stored status parses to terminal failed instead of running`() {
        assertEquals(AgentRunStatus.failed, AgentRunStatus.fromName("corrupt-status"))
        assertEquals(AgentRunStatus.failed, AgentRunStatus.fromName(null))
        assertEquals(true, AgentRunStatus.fromName("corrupt-status").isTerminal)
    }

    private fun runRow(
        id: String,
        status: AgentRunStatus,
        updatedAtMs: Long,
        heartbeatAtMs: Long? = null,
    ): AgentRun =
        AgentRun(
            id = id,
            kind = AgentRunKind.Cron.wire,
            domainId = "domain-$id",
            parentRunId = null,
            status = status.name,
            createdAtMs = updatedAtMs,
            updatedAtMs = updatedAtMs,
            startedAtMs = if (status == AgentRunStatus.queued) null else updatedAtMs,
            finishedAtMs = if (status.isTerminal) updatedAtMs else null,
            lastError = null,
            metadataJson = null,
            heartbeatAtMs = heartbeatAtMs,
        )
}
