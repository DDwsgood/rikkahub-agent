package me.rerere.rikkahub.service

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid

/**
 * P3-A7: Always/ChatScope grants are launched on a NonCancellable coroutine so rapid taps can't
 * drop them, and the resumed generation must join that job before snapshotting tool approval
 * state. Otherwise the resumed turn can still see the pre-grant snapshot and ask again.
 */
class ApprovalScopeGrantOrderingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `Always grant completes before resumed turn reads preferences`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val file = File(tempFolder.newFolder(), "tool_approval.preferences_pb")
        val delegate = PreferenceDataStoreFactory.create(scope = scope) { file }
        try {
            val writeStarted = CompletableDeferred<Unit>()
            val releaseWrite = CompletableDeferred<Unit>()
            val gated = GatedWriteDataStore(delegate, writeStarted, releaseWrite)
            val prefs = ToolApprovalPreferences.createForTest(gated)
            val conversationId = Uuid.random()

            val grantJob = launchApprovalScopeGrant(
                scope = scope,
                conversationId = conversationId,
                toolName = "workspace_shell",
                approvalScope = ChatService.ApprovalScope.Always,
                preferences = prefs,
            )
            assertNotNull(grantJob)
            withTimeout(2_000L) { writeStarted.await() }

            var observed = emptySet<String>()
            val resumed = scope.async {
                grantJob?.join()
                observed = prefs.current()
            }
            delay(50L)
            assertFalse("Resumed turn must wait for the pending grant write", resumed.isCompleted)

            releaseWrite.complete(Unit)
            withTimeout(2_000L) { resumed.await() }
            assertTrue(
                "Resumed turn must observe the Always grant that the user just approved",
                "workspace_shell" in observed,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancelling the caller scope or resume waiter does not drop the approval grant`() = runBlocking {
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val file = File(tempFolder.newFolder("cancel"), "tool_approval.preferences_pb")
        val delegate = PreferenceDataStoreFactory.create(scope = storeScope) { file }
        try {
            val writeStarted = CompletableDeferred<Unit>()
            val releaseWrite = CompletableDeferred<Unit>()
            val gated = GatedWriteDataStore(delegate, writeStarted, releaseWrite)
            val prefs = ToolApprovalPreferences.createForTest(gated)
            val conversationId = Uuid.random()

            val grantScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val grantJob = launchApprovalScopeGrant(
                scope = grantScope,
                conversationId = conversationId,
                toolName = "workspace_shell",
                approvalScope = ChatService.ApprovalScope.Always,
                preferences = prefs,
            )
            assertNotNull(grantJob)
            withTimeout(2_000L) { writeStarted.await() }

            // Simulate stop/new turn cancelling the resume waiter and its caller scope.
            val resumed = grantScope.async { grantJob?.join() }
            resumed.cancelAndJoin()
            grantScope.cancel()
            releaseWrite.complete(Unit)

            withTimeout(2_000L) { grantJob?.join() }
            assertTrue(
                "NonCancellable grant write must still persist after caller cancellation",
                "workspace_shell" in prefs.current(),
            )
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun `ChatScope grant is visible by the time join returns and Once grants nothing`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val file = File(tempFolder.newFolder("chat"), "tool_approval.preferences_pb")
        val delegate = PreferenceDataStoreFactory.create(scope = scope) { file }
        val conversationId = Uuid.random()
        try {
            val prefs = ToolApprovalPreferences.createForTest(delegate)
            ToolApprovalAllowList.clearChat(conversationId)

            val chatJob = launchApprovalScopeGrant(
                scope = scope,
                conversationId = conversationId,
                toolName = "workspace_read_file",
                approvalScope = ChatService.ApprovalScope.ChatScope,
                preferences = prefs,
            )
            assertNotNull(chatJob)
            withTimeout(2_000L) { chatJob?.join() }
            assertTrue(ToolApprovalAllowList.isAllowedForChat(conversationId, "workspace_read_file"))

            assertNull(
                launchApprovalScopeGrant(
                    scope = scope,
                    conversationId = conversationId,
                    toolName = "workspace_shell",
                    approvalScope = ChatService.ApprovalScope.Once,
                    preferences = prefs,
                )
            )
            assertFalse(ToolApprovalAllowList.isAllowedForChat(conversationId, "workspace_shell"))
        } finally {
            ToolApprovalAllowList.clearChat(conversationId)
            scope.cancel()
        }
    }

    @Test
    fun `handleToolApproval joins the scope grant before resuming generation`() {
        val source = repoFile("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText()
        val fnStart = source.indexOf("fun handleToolApproval(")
        val fnEnd = source.indexOf("sealed class RerunToolResult", fnStart)
        assertTrue("could not locate handleToolApproval region", fnStart >= 0 && fnEnd > fnStart)
        val body = source.substring(fnStart, fnEnd)
        val joinIndex = body.indexOf("approvalGrantJob?.join()")
        val resumeIndex = body.indexOf("handleMessageComplete(conversationId)")
        assertTrue("handleToolApproval must join the grant job", joinIndex >= 0)
        assertTrue(
            "grant must be awaited before resuming generation",
            resumeIndex > joinIndex,
        )
    }

    private class GatedWriteDataStore(
        private val delegate: DataStore<Preferences>,
        private val writeStarted: CompletableDeferred<Unit>,
        private val releaseWrite: CompletableDeferred<Unit>,
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences>
            get() = delegate.data

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            writeStarted.complete(Unit)
            releaseWrite.await()
            return delegate.updateData(transform)
        }
    }

    private fun repoFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }
            ?: error("could not find $path, tried $candidates")
    }
}
