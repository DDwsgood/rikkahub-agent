package me.rerere.rikkahub.ui.components.rikkaui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class RikkaUiStateStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `migration shared field merging and deletion are isolated by owner`() = runTest {
        val chat = Uuid.random()
        val message = Uuid.random()
        val surface = "${message}_2"
        val namespace = "$chat:$surface"
        val shared = "$chat:shared"
        val dir = temp.newFolder("rikka_ui_kv")
        val old = dir.resolve("kv_${RikkaUiDataBridge.storageKey(namespace, "study")}.json")
        old.writeText("""{"score":7}""")
        val store = RikkaUiStateStore(temp.root, backgroundScope)
        val own = store.observePersisted(namespace, "study")
        assertEquals(7.0, own.value["score"])
        assertFalse(old.exists())
        val observer = store.observePersisted(shared, "study")
        store.savePersisted(shared, "study", mapOf("score" to 4.0))
        store.savePersisted(shared, "study", mapOf("topic" to "math"))
        assertEquals(mapOf("score" to 4.0, "topic" to "math"), observer.value)
        store.pinWidget(PinnedRikkaWidget("id", "title", source = "<card/>", pinnedAtMs = 0,
            conversationId = chat.toString(), surfaceKey = surface))
        runCurrent()
        assertTrue(dir.resolve(RikkaUiDataBridge.storageFileName(shared, "study")).isFile)
        store.savePersisted(namespace, "study", mapOf("score" to 9.0))
        store.removeOwner(chat, message)
        runCurrent()
        assertFalse(store.isPinned("id"))
        assertFalse(dir.resolve(RikkaUiDataBridge.storageFileName(namespace, "study")).exists())
        val reopened = RikkaUiStateStore(temp.root, backgroundScope)
        assertEquals(observer.value, reopened.observePersisted(shared, "study").value)
        reopened.removeOwner(chat)
        runCurrent()
        assertTrue(dir.listFiles()!!.isEmpty())
    }
}
