package io.github.lionelsy.zoteroreader.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InspectableValue
import androidx.compose.ui.platform.isDebugInspectorInfoEnabled
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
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
        val previousInspectorState = isDebugInspectorInfoEnabled
        isDebugInspectorInfoEnabled = true
        try {
            val modifier = Modifier.horizontalSafeDrawingPadding(landscapeCutoutAndSideBar)

            assertNotSame(
                "non-zero horizontal safe drawing insets must apply a padding modifier",
                Modifier,
                modifier
            )

            val applied = appliedWindowInsets(modifier)
            assertTrue(
                "the padding modifier must carry its window insets",
                applied.isNotEmpty()
            )
            assertTrue(
                "the carried insets must keep the 44/48 horizontal sides and drop vertical bars",
                applied.all { carried ->
                    carried.getLeft(density, LayoutDirection.Ltr) == 44 &&
                        carried.getRight(density, LayoutDirection.Ltr) == 48 &&
                        carried.getTop(density) == 0 &&
                        carried.getBottom(density) == 0
                }
            )

            val verticalOnly = appliedWindowInsets(
                Modifier.horizontalSafeDrawingPadding(
                    WindowInsets(left = 0, top = 120, right = 0, bottom = 60)
                )
            )
            assertTrue(
                "vertical-only insets must not pad any side",
                verticalOnly.all { carried ->
                    carried.getLeft(density, LayoutDirection.Ltr) == 0 &&
                        carried.getRight(density, LayoutDirection.Ltr) == 0 &&
                        carried.getTop(density) == 0 &&
                        carried.getBottom(density) == 0
                }
            )
        } finally {
            isDebugInspectorInfoEnabled = previousInspectorState
        }
    }

    /**
     * The window-insets argument a modifier chain carries. Compose keeps it in an internal
     * padding element, so read it from the element's inspector info (or fields) rather than from
     * the rendered frame: this still exercises the real modifier factory and checks the values
     * it pads with.
     */
    private fun appliedWindowInsets(modifier: Modifier): List<WindowInsets> {
        val found = mutableListOf<WindowInsets>()
        modifier.foldIn(Unit) { _, element ->
            if (element is InspectableValue) {
                element.inspectableElements.forEach { value ->
                    (value.value as? WindowInsets)?.let(found::add)
                }
            }
            var type: Class<*>? = element.javaClass
            while (type != null && type != Any::class.java) {
                for (field in type.declaredFields) {
                    if (!WindowInsets::class.java.isAssignableFrom(field.type)) continue
                    field.isAccessible = true
                    (field.get(element) as? WindowInsets)?.let(found::add)
                }
                type = type.superclass
            }
        }
        return found
    }
}
