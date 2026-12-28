package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAutoFollowControllerTest {
    private fun snapshot(
        active: Boolean = true,
        scrolling: Boolean = false,
        canScrollForward: Boolean = true,
        totalItemsCount: Int = 3,
        lastVisibleIndex: Int? = 2,
        tailBottom: Int = 1_000,
        viewportEndOffset: Int = 900,
    ) = ChatAutoFollowSnapshot(
        active = active,
        scrolling = scrolling,
        canScrollForward = canScrollForward,
        totalItemsCount = totalItemsCount,
        lastVisibleIndex = lastVisibleIndex,
        tailBottom = tailBottom,
        viewportEndOffset = viewportEndOffset,
    )

    @Test
    fun `streaming growth near bottom scrolls by the small overshoot`() {
        val controller = ChatAutoFollowController(initiallyFollowing = true).apply {
            seed(totalItemsCount = 3, tailBottom = 1_000)
        }

        val action = controller.onSnapshot(
            snapshot(totalItemsCount = 3, tailBottom = 1_040, viewportEndOffset = 1_000),
        )

        assertTrue(action is ChatAutoFollowAction.ScrollBy)
        assertEquals(40f, (action as ChatAutoFollowAction.ScrollBy).deltaPx)
        assertTrue(controller.isFollowing)
    }

    @Test
    fun `large growth away from the tail jumps to the last item`() {
        val controller = ChatAutoFollowController(initiallyFollowing = true).apply {
            seed(totalItemsCount = 3, tailBottom = 1_000)
        }

        val action = controller.onSnapshot(
            snapshot(
                totalItemsCount = 5,
                lastVisibleIndex = 2,
                tailBottom = 5_000,
                viewportEndOffset = 1_000,
            ),
        )

        assertEquals(ChatAutoFollowAction.ScrollToTail(4), action)
    }

    @Test
    fun `user scrolling up disarms follow until returning to the bottom`() {
        val controller = ChatAutoFollowController(initiallyFollowing = true).apply {
            seed(totalItemsCount = 3, tailBottom = 1_000)
        }

        // User starts dragging/flinging while the stream is still growing.
        assertEquals(
            ChatAutoFollowAction.Stay,
            controller.onSnapshot(snapshot(scrolling = true, canScrollForward = true)),
        )
        assertFalse(controller.isFollowing)

        // Content grows while the user reads higher up: never yank the viewport.
        assertEquals(
            ChatAutoFollowAction.Stay,
            controller.onSnapshot(
                snapshot(totalItemsCount = 4, tailBottom = 1_800, viewportEndOffset = 1_000),
            ),
        )
        assertFalse(controller.isFollowing)

        // Reaching the bottom re-arms follow.
        assertEquals(
            ChatAutoFollowAction.Stay,
            controller.onSnapshot(snapshot(canScrollForward = false, tailBottom = 1_800, viewportEndOffset = 1_800)),
        )
        assertTrue(controller.isFollowing)

        // Next growth follows again.
        val next = controller.onSnapshot(
            snapshot(totalItemsCount = 4, tailBottom = 1_850, viewportEndOffset = 1_800),
        )
        assertTrue(next is ChatAutoFollowAction.ScrollBy)
        assertEquals(50f, (next as ChatAutoFollowAction.ScrollBy).deltaPx)
    }

    @Test
    fun `inactive generation never scrolls and re-arms only when already at bottom`() {
        val controller = ChatAutoFollowController(initiallyFollowing = true).apply {
            seed(totalItemsCount = 3, tailBottom = 1_000)
        }

        // While not generating, growth is ignored even if the user is away from the bottom.
        assertEquals(
            ChatAutoFollowAction.Stay,
            controller.onSnapshot(snapshot(active = false, canScrollForward = true, tailBottom = 1_200)),
        )
        assertFalse(controller.isFollowing)

        // Still inactive but at the bottom keeps follow armed for the next run.
        assertEquals(
            ChatAutoFollowAction.Stay,
            controller.onSnapshot(snapshot(active = false, canScrollForward = false, tailBottom = 1_200)),
        )
        assertTrue(controller.isFollowing)

        val action = controller.onSnapshot(
            snapshot(active = true, canScrollForward = true, tailBottom = 1_250, viewportEndOffset = 1_200),
        )
        assertTrue(action is ChatAutoFollowAction.ScrollBy)
        assertEquals(50f, (action as ChatAutoFollowAction.ScrollBy).deltaPx)
    }

    @Test
    fun `seeded unchanged layout does not trigger a scroll`() {
        val controller = ChatAutoFollowController(initiallyFollowing = true).apply {
            seed(totalItemsCount = 3, tailBottom = 1_000)
        }

        assertEquals(
            ChatAutoFollowAction.Stay,
            controller.onSnapshot(snapshot(totalItemsCount = 3, tailBottom = 1_000, viewportEndOffset = 900)),
        )
    }

    @Test
    fun `content growth only checks count or tail height changes`() {
        val controller = ChatAutoFollowController(initiallyFollowing = true).apply {
            seed(totalItemsCount = 3, tailBottom = 1_000)
        }

        // Unrelated layout churn (viewport moved but no new content) must not scroll.
        assertEquals(
            ChatAutoFollowAction.Stay,
            controller.onSnapshot(snapshot(totalItemsCount = 3, tailBottom = 1_000, viewportEndOffset = 800)),
        )
        // Tail height growing (same item count) is recognized as new content.
        val action = controller.onSnapshot(
            snapshot(totalItemsCount = 3, tailBottom = 1_050, viewportEndOffset = 1_000),
        )
        assertTrue(action is ChatAutoFollowAction.ScrollBy)
    }
}
