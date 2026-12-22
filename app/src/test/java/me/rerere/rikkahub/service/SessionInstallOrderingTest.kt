package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

/**
 * Round 4 P2 (R3): a new ConversationSession must be visible in the map before the version
 * notifier fires, otherwise conversationGenerationJobFlow can permanently miss the session.
 */
class SessionInstallOrderingTest {

    @Test
    fun `session install notification fires only after map visibility and repeats do not notify`() {
        val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
        val version = MutableStateFlow(0L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val id = Uuid.random()
        var installSeen = false
        try {
            val created = sessions.computeIfAbsentInstalled(
                key = id,
                create = { ConversationSession(id, Conversation.ofId(id), scope, {}) },
                onInstalled = { session ->
                    assertSame("Session must already be published in the map", session, sessions[id])
                    installSeen = true
                    version.update { it + 1 }
                },
            )
            assertTrue(installSeen)
            assertEquals(1L, version.value)

            val same = sessions.computeIfAbsentInstalled(
                key = id,
                create = { error("existing session must not be recreated") },
                onInstalled = { version.update { it + 1 } },
            )
            assertSame(created, same)
            assertEquals("Existing session lookup must not emit a version change", 1L, version.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `new session generation job flow observes job after installation`() = runBlocking {
        val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
        val version = MutableStateFlow(0L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val id = Uuid.random()
        try {
            val observed = async {
                conversationGenerationJobFlow(sessions, version, id).first { it != null }
            }

            val session = sessions.computeIfAbsentInstalled(
                key = id,
                create = { ConversationSession(id, Conversation.ofId(id), scope, {}) },
                onInstalled = { version.update { it + 1 } },
            )
            val job = scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
            session.setJob(job)

            assertSame(job, withTimeout(2_000L) { observed.await() })
            job.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `concurrent session creation installs once and notifies after visibility`() {
        val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
        val version = MutableStateFlow(0L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val id = Uuid.random()
        val createdCount = AtomicInteger()
        val notifiedCount = AtomicInteger()
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(8)
        try {
            val futures = List(8) {
                executor.submit(Callable<ConversationSession> {
                    start.await()
                    sessions.computeIfAbsentInstalled(
                        key = id,
                        create = {
                            createdCount.incrementAndGet()
                            ConversationSession(id, Conversation.ofId(id), scope, {})
                        },
                        onInstalled = { session ->
                            assertSame(session, sessions[id])
                            notifiedCount.incrementAndGet()
                            version.update { it + 1 }
                        },
                    )
                })
            }
            start.countDown()
            val instances = futures.map { it.get(5, TimeUnit.SECONDS) }

            assertEquals(1, createdCount.get())
            assertEquals(1, notifiedCount.get())
            assertEquals(1L, version.value)
            assertTrue(instances.all { it === instances.first() })
        } finally {
            executor.shutdownNow()
            scope.cancel()
        }
    }
}
