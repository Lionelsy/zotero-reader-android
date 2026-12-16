package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM behaviour tests for resolving the current page from the visible viewport center:
 * the row that actually contains the visible center wins over a shorter neighbouring row
 * whose center happens to be nearer.
 */
class PdfVisibleCenterPageTest {

    private class FakeListItemInfo(
        override val index: Int,
        override val offset: Int,
        override val size: Int
    ) : LazyListItemInfo {
        override val key: Any get() = index
    }

    private class FakeLayoutInfo(
        override val visibleItemsInfo: List<LazyListItemInfo>,
        override val viewportStartOffset: Int,
        override val viewportEndOffset: Int
    ) : LazyListLayoutInfo {
        override val totalItemsCount: Int get() = visibleItemsInfo.size
    }

    @Test
    fun visibleCenterUsesTheRowContainingItInsteadOfTheNearestRowCenter() {
        val shortCoverThenTallPage = resolveCenteredRowIndex(
            firstVisibleItemIndex = 0,
            layoutInfo = FakeLayoutInfo(
                visibleItemsInfo = listOf(
                    FakeListItemInfo(index = 0, offset = 0, size = 80),
                    FakeListItemInfo(index = 1, offset = 80, size = 2000)
                ),
                viewportStartOffset = 0,
                viewportEndOffset = 300
            )
        )
        assertEquals(
            "the visible center 150 falls inside row 1 (80..2080), not row 0",
            1,
            shortCoverThenTallPage
        )

        val tallSecondRowAfterShortFirst = resolveCenteredRowIndex(
            firstVisibleItemIndex = 0,
            layoutInfo = FakeLayoutInfo(
                visibleItemsInfo = listOf(
                    FakeListItemInfo(index = 0, offset = 0, size = 100),
                    FakeListItemInfo(index = 1, offset = 100, size = 2000)
                ),
                viewportStartOffset = 0,
                viewportEndOffset = 400
            )
        )
        assertEquals(
            "the visible center 200 falls inside row 1 (100..2100), not row 0",
            1,
            tallSecondRowAfterShortFirst
        )
    }
}
