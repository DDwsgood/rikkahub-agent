package me.rerere.rikkahub.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserViewerUiStateTest {

    private val tabs = listOf(
        BrowserTabInfo(
            id = "tab-1",
            index = 0,
            url = "https://example.com/private",
            title = "Private page",
            isActive = true,
            userAgent = "TestUA",
        )
    )
    private val ownerState = BrowserSessionUiState(
        conversationId = "conv-a",
        tabs = tabs,
        activeTabId = "tab-1",
        currentUrl = "https://example.com/private",
        currentTitle = "Private page",
    )

    @Test
    fun `viewer state is exposed only to the owning conversation`() {
        val states = mapOf("conv-a" to ownerState)
        assertSame(ownerState, states.liveSessionFor("conv-a"))
        assertNull(states.liveSessionFor("conv-b"))
        assertTrue(ownerState.isVisibleForConversation("conv-a"))
        assertFalse(ownerState.isVisibleForConversation("conv-b"))
    }

    @Test
    fun `empty or tabless state never opens the viewer`() {
        assertNull(emptyMap<String, BrowserSessionUiState>().liveSessionFor("conv-a"))
        assertNull(
            mapOf("conv-a" to ownerState.copy(tabs = emptyList(), activeTabId = null)).liveSessionFor("conv-a")
        )
    }

    @Test
    fun `a late page callback from another session leaves the open viewer alone`() {
        val stateB = ownerState.copy(conversationId = "conv-b", currentTitle = "B")
        fun live(id: String) = BrowserController.sessionUiStatesFlow().value.liveSessionFor(id)
        try {
            BrowserController.publishSessionState(ownerState)
            BrowserController.unbindHeadless("conv-a")
            assertNull(live("conv-a"))

            BrowserController.publishSessionState(stateB)
            BrowserController.publishSessionState(ownerState.copy(loadProgress = 80))
            assertSame(stateB, live("conv-b"))

            BrowserController.clearModeIfHeadless("conv-a")
            assertSame("evicting A must not close B", stateB, live("conv-b"))
            assertNull(live("conv-a"))

            BrowserController.clearSessionState("conv-b")
            assertNull("B closing its last tab closes B's viewer", live("conv-b"))
        } finally {
            BrowserController.clearSessionState("conv-a")
            BrowserController.clearSessionState("conv-b")
        }
    }
}
