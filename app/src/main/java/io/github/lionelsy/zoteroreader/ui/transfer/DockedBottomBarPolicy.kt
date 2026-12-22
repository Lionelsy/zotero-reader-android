package io.github.lionelsy.zoteroreader.ui.transfer

import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot

/** Slots of the docked bottom stack, always stacked in this top-to-bottom order. */
internal enum class DockedBarSlot {
    QUEUE_BAR,
    CONFIRM_CARD,
    SNACKBAR
}

/**
 * Pure layout policy for the docked bottom stack (queue bar, batch confirm card, snackbar).
 * The bars sit flush against the bottom edge with a hairline divider and no floating shadow, and
 * their measured height becomes the list's bottom content inset.
 */
internal object DockedBottomBarPolicy {
    const val SIDE_MARGIN_DP = 0f
    const val SHADOW_ELEVATION_DP = 0f
    const val TOP_DIVIDER_DP = 1f

    fun queueBarVisible(snapshot: TransferQueueSnapshot): Boolean = snapshot.hasVisibleEntry

    fun confirmCardVisible(state: BatchDownloadConfirmState?): Boolean = state != null

    fun orderedSlots(
        queueVisible: Boolean,
        confirmVisible: Boolean,
        snackbarVisible: Boolean
    ): List<DockedBarSlot> = buildList {
        if (queueVisible) add(DockedBarSlot.QUEUE_BAR)
        if (confirmVisible) add(DockedBarSlot.CONFIRM_CARD)
        if (snackbarVisible) add(DockedBarSlot.SNACKBAR)
    }

    fun listBottomInsetDp(dockedBarsHeightPx: Int, density: Float): Float =
        if (dockedBarsHeightPx <= 0 || density <= 0f) 0f else dockedBarsHeightPx / density
}
