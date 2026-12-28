package me.rerere.rikkahub.ui.pages.chat

internal const val AUTO_FOLLOW_NEAR_BOTTOM_SLOP_PX = 96
private const val AUTO_FOLLOW_MAX_SCROLL_BY_PX = 2000f

internal data class ChatAutoFollowSnapshot(
    val active: Boolean,
    val scrolling: Boolean,
    val canScrollForward: Boolean,
    val totalItemsCount: Int,
    val lastVisibleIndex: Int?,
    val tailBottom: Int,
    val viewportEndOffset: Int,
) {
    val nearBottom: Boolean
        get() = !canScrollForward || (
            lastVisibleIndex != null &&
                lastVisibleIndex >= totalItemsCount - 2 &&
                (tailBottom - viewportEndOffset) <= AUTO_FOLLOW_NEAR_BOTTOM_SLOP_PX
            )
}

internal sealed interface ChatAutoFollowAction {
    data object Stay : ChatAutoFollowAction
    data class ScrollBy(val deltaPx: Float) : ChatAutoFollowAction
    data class ScrollToTail(val itemIndex: Int) : ChatAutoFollowAction
}

/**
 * Pure state machine behind ChatList's streaming auto-follow.
 *
 * Follow mode is armed only while the user is at the bottom. Any active drag/fling away from the
 * bottom disarms it immediately, streaming growth never yanks the viewport while disarmed, and
 * returning to the bottom (or a new non-loading turn at the bottom) re-arms it.
 */
internal class ChatAutoFollowController(initiallyFollowing: Boolean) {
    private var following = initiallyFollowing
    private var previousTotalItems = 0
    private var previousTailBottom = 0

    val isFollowing: Boolean get() = following

    fun seed(totalItemsCount: Int, tailBottom: Int) {
        previousTotalItems = totalItemsCount
        previousTailBottom = tailBottom
    }

    fun onSnapshot(snapshot: ChatAutoFollowSnapshot): ChatAutoFollowAction {
        val action = when {
            snapshot.scrolling -> {
                // User is actively dragging or flinging: disengage auto-follow the moment
                // they move away from the bottom; only re-arm once they reach the bottom.
                following = !snapshot.canScrollForward
                ChatAutoFollowAction.Stay
            }

            !snapshot.active -> {
                following = !snapshot.canScrollForward
                ChatAutoFollowAction.Stay
            }

            !snapshot.canScrollForward -> {
                following = true
                ChatAutoFollowAction.Stay
            }

            following && snapshot.totalItemsCount > 0 -> {
                val contentGrew = snapshot.totalItemsCount > previousTotalItems ||
                    snapshot.tailBottom > previousTailBottom
                if (!contentGrew) {
                    ChatAutoFollowAction.Stay
                } else {
                    val overshoot = (snapshot.tailBottom - snapshot.viewportEndOffset).toFloat()
                    if (snapshot.nearBottom && overshoot > 0f && overshoot < AUTO_FOLLOW_MAX_SCROLL_BY_PX) {
                        ChatAutoFollowAction.ScrollBy(overshoot)
                    } else {
                        ChatAutoFollowAction.ScrollToTail(snapshot.totalItemsCount - 1)
                    }
                }
            }

            else -> ChatAutoFollowAction.Stay
        }
        previousTotalItems = snapshot.totalItemsCount
        previousTailBottom = snapshot.tailBottom
        return action
    }
}
