package io.github.lionelsy.zoteroreader.ui.pdf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the PDF reader's system-bar appearance policy.
 *
 * While the reader is visible its night-invert surface decides the icon polarity; after the
 * reader leaves, the icons must follow the active app theme rather than the system configuration.
 */
class PdfSystemBarAppearanceTest {

    @Test
    fun visibleReaderIconPolarityDependsOnlyOnNightInvert() {
        val lightReader = resolvePdfSystemBarAppearance(nightInvert = false, darkTheme = false)
        val darkReader = resolvePdfSystemBarAppearance(nightInvert = true, darkTheme = false)
        assertTrue(lightReader.whileReaderVisible)
        assertFalse(darkReader.whileReaderVisible)

        // The same night-invert polarity holds regardless of the app theme.
        assertTrue(
            resolvePdfSystemBarAppearance(nightInvert = false, darkTheme = true)
                .whileReaderVisible
        )
        assertFalse(
            resolvePdfSystemBarAppearance(nightInvert = true, darkTheme = true)
                .whileReaderVisible
        )
    }

    @Test
    fun restoredIconPolarityDependsOnlyOnTheAppDarkTheme() {
        assertTrue(
            resolvePdfSystemBarAppearance(nightInvert = false, darkTheme = false)
                .afterReaderLeaves
        )
        assertFalse(
            resolvePdfSystemBarAppearance(nightInvert = false, darkTheme = true)
                .afterReaderLeaves
        )
        assertTrue(
            resolvePdfSystemBarAppearance(nightInvert = true, darkTheme = false)
                .afterReaderLeaves
        )
        assertFalse(
            resolvePdfSystemBarAppearance(nightInvert = true, darkTheme = true)
                .afterReaderLeaves
        )
    }

    @Test
    fun everyCombinationKeepsVisibleAndRestoredAppearancesIndependent() {
        for (nightInvert in listOf(false, true)) {
            for (darkTheme in listOf(false, true)) {
                val appearance = resolvePdfSystemBarAppearance(nightInvert, darkTheme)
                assertTrue(
                    "nightInvert=$nightInvert controls the visible reader appearance",
                    appearance.whileReaderVisible == !nightInvert
                )
                assertTrue(
                    "darkTheme=$darkTheme controls the restored appearance",
                    appearance.afterReaderLeaves == !darkTheme
                )
            }
        }
    }
}
