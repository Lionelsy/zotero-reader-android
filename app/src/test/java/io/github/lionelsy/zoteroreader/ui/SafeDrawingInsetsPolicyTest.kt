package io.github.lionelsy.zoteroreader.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test

/**
 * Behaviour of the horizontal safe-area rule applied by every full-screen root (workspace, PDF
 * reader, note reader, settings and its full-screen dialogs): a landscape display cutout on one
 * side and a side navigation bar on the other survive, while status/navigation vertical bars are
 * left to the dedicated vertical padding of each page.
 */
class SafeDrawingInsetsPolicyTest {

    private val density = Density(1f)
    private val landscapeCutoutAndSideBar = WindowInsets(
        left = 44,
        top = 120,
        right = 48,
        bottom = 60
    )

    @Test
    fun horizontalOnlyKeepsCutoutAndSideNavInsetsAndDropsVerticalBars() {
        val horizontal = SafeDrawingInsetsPolicy.horizontalOnly(landscapeCutoutAndSideBar)

        assertEquals(44, horizontal.getLeft(density, LayoutDirection.Ltr))
        assertEquals(48, horizontal.getRight(density, LayoutDirection.Ltr))
        assertEquals(0, horizontal.getTop(density))
        assertEquals(0, horizontal.getBottom(density))
    }

    @Test
    fun horizontalOnlyDropsInsetsThatExistOnlyOnVerticalSides() {
        val verticalOnly = WindowInsets(left = 0, top = 120, right = 0, bottom = 60)
        val horizontal = SafeDrawingInsetsPolicy.horizontalOnly(verticalOnly)

        assertEquals(0, horizontal.getLeft(density, LayoutDirection.Ltr))
        assertEquals(0, horizontal.getRight(density, LayoutDirection.Ltr))
        assertEquals(0, horizontal.getTop(density))
        assertEquals(0, horizontal.getBottom(density))
    }

    @Test
    fun horizontalSafeDrawingPaddingAddsAPaddingModifierForNonZeroHorizontalInsets() {
        val modifier = Modifier.horizontalSafeDrawingPadding(landscapeCutoutAndSideBar)

        assertNotSame(
            "non-zero horizontal safe drawing insets must apply a padding modifier",
            Modifier,
            modifier
        )
    }
}
