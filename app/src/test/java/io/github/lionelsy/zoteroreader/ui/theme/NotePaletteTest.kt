package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract for the note WebView document palette.
 *
 * Plain JVM tests pin the exact light/dark token table (warm paper and charcoal),
 * resolver selection, paper background switching, CSS formatting, theme-token alignment and WCAG
 * contrast without a Compose runtime.
 */
class NotePaletteTest {

    private fun assertToneTokens(
        paletteName: String,
        palette: NotePalette,
        documentBackground: Int,
        paperBackground: Int,
        textPrimary: Int,
        textSecondary: Int,
        accent: Int,
        border: Int,
        quoteBackground: Int,
        codeBackground: Int,
        tableHeaderBackground: Int,
        markBackground: Int,
        markText: Int
    ) {
        assertEquals("$paletteName documentBackgroundArgb", documentBackground, palette.documentBackgroundArgb)
        assertEquals("$paletteName paperBackgroundArgb", paperBackground, palette.paperBackgroundArgb)
        assertEquals("$paletteName textPrimaryArgb", textPrimary, palette.textPrimaryArgb)
        assertEquals("$paletteName textSecondaryArgb", textSecondary, palette.textSecondaryArgb)
        assertEquals("$paletteName accentArgb", accent, palette.accentArgb)
        assertEquals("$paletteName borderArgb", border, palette.borderArgb)
        assertEquals("$paletteName quoteBackgroundArgb", quoteBackground, palette.quoteBackgroundArgb)
        assertEquals("$paletteName codeBackgroundArgb", codeBackground, palette.codeBackgroundArgb)
        assertEquals(
            "$paletteName tableHeaderBackgroundArgb",
            tableHeaderBackground,
            palette.tableHeaderBackgroundArgb
        )
        assertEquals("$paletteName markBackgroundArgb", markBackground, palette.markBackgroundArgb)
        assertEquals("$paletteName markTextArgb", markText, palette.markTextArgb)
    }

    @Test
    fun lightPaletteMatchesTheWarmPaperNoteColors() {
        assertToneTokens(
            paletteName = "light",
            palette = LightNotePalette,
            documentBackground = 0xFFE8DEC9.toInt(),
            paperBackground = 0xFFF3ECDD.toInt(),
            textPrimary = 0xFF1D1A16.toInt(),
            textSecondary = 0xFF5B5144.toInt(),
            accent = 0xFF8A1F24.toInt(),
            border = 0xFFC4BAAA.toInt(),
            quoteBackground = 0xFFE8DEC9.toInt(),
            codeBackground = 0xFFE8DEC9.toInt(),
            tableHeaderBackground = 0xFFEFE5D3.toInt(),
            markBackground = 0xFFF7E3A8.toInt(),
            markText = 0xFF5A3A08.toInt()
        )
    }

    @Test
    fun darkPaletteMatchesTheWarmCharcoalNoteColors() {
        assertToneTokens(
            paletteName = "dark",
            palette = DarkNotePalette,
            documentBackground = 0xFF28221F.toInt(),
            paperBackground = 0xFF1B1715.toInt(),
            textPrimary = 0xFFF4EBDD.toInt(),
            textSecondary = 0xFFC7B7A3.toInt(),
            accent = 0xFFEAA09A.toInt(),
            border = 0xFF554940.toInt(),
            quoteBackground = 0xFF28221F.toInt(),
            codeBackground = 0xFF302925.toInt(),
            tableHeaderBackground = 0xFF28221F.toInt(),
            markBackground = 0xFF4A3B1A.toInt(),
            markText = 0xFFF5DFA6.toInt()
        )
    }

    @Test
    fun existingTokensAlignWithTheThemeColorTable() {
        assertEquals("light document background", PaperSurface.toArgb(), LightNotePalette.documentBackgroundArgb)
        assertEquals(
            "light paper background",
            LightStudyExtendedColors.notePaperSurface.toArgb(),
            LightNotePalette.paperBackgroundArgb
        )
        assertEquals("light primary text", PaperOnBackground.toArgb(), LightNotePalette.textPrimaryArgb)
        assertEquals(
            "light secondary text",
            PaperOnSurfaceVariant.toArgb(),
            LightNotePalette.textSecondaryArgb
        )
        assertEquals("light accent", OxbloodLight.toArgb(), LightNotePalette.accentArgb)
        assertEquals("light border", PaperOutlineVariant.toArgb(), LightNotePalette.borderArgb)
        assertEquals(
            "light border matches the hairline divider",
            LightStudyExtendedColors.hairlineDivider.toArgb(),
            LightNotePalette.borderArgb
        )
        assertEquals(
            "light quote background",
            LightStudyExtendedColors.quoteTint.toArgb(),
            LightNotePalette.quoteBackgroundArgb
        )
        assertEquals("light code background", PaperSurfaceVariant.toArgb(), LightNotePalette.codeBackgroundArgb)
        assertEquals("light table header background", PaperSurfaceContainer.toArgb(), LightNotePalette.tableHeaderBackgroundArgb)
        assertEquals(
            "light mark text",
            OnHoneyContainerLight.toArgb(),
            LightNotePalette.markTextArgb
        )
        assertTrue(
            "the light reading paper is not the document surface",
            LightNotePalette.paperBackgroundArgb != LightNotePalette.documentBackgroundArgb
        )

        assertEquals("dark document background", CocoaSurface.toArgb(), DarkNotePalette.documentBackgroundArgb)
        assertEquals(
            "dark paper background",
            DarkStudyExtendedColors.notePaperSurface.toArgb(),
            DarkNotePalette.paperBackgroundArgb
        )
        assertEquals("dark primary text", CocoaOnBackground.toArgb(), DarkNotePalette.textPrimaryArgb)
        assertEquals(
            "dark secondary text",
            CocoaOnSurfaceVariant.toArgb(),
            DarkNotePalette.textSecondaryArgb
        )
        assertEquals("dark accent", OxbloodDark.toArgb(), DarkNotePalette.accentArgb)
        assertEquals("dark border", CocoaOutlineVariant.toArgb(), DarkNotePalette.borderArgb)
        assertEquals(
            "dark border matches the hairline divider",
            DarkStudyExtendedColors.hairlineDivider.toArgb(),
            DarkNotePalette.borderArgb
        )
        assertEquals(
            "dark quote background",
            DarkStudyExtendedColors.quoteTint.toArgb(),
            DarkNotePalette.quoteBackgroundArgb
        )
        assertEquals("dark code background", CocoaSurfaceVariant.toArgb(), DarkNotePalette.codeBackgroundArgb)
        assertEquals("dark table header background", CocoaSurfaceContainer.toArgb(), DarkNotePalette.tableHeaderBackgroundArgb)
        assertTrue(
            "the dark reading paper is distinct from the document surface",
            DarkNotePalette.paperBackgroundArgb != DarkNotePalette.documentBackgroundArgb
        )
    }

    @Test
    fun everyTokenIsOpaque() {
        for ((name, palette) in listOf("light" to LightNotePalette, "dark" to DarkNotePalette)) {
            val tokens = mapOf(
                "documentBackgroundArgb" to palette.documentBackgroundArgb,
                "paperBackgroundArgb" to palette.paperBackgroundArgb,
                "textPrimaryArgb" to palette.textPrimaryArgb,
                "textSecondaryArgb" to palette.textSecondaryArgb,
                "accentArgb" to palette.accentArgb,
                "borderArgb" to palette.borderArgb,
                "quoteBackgroundArgb" to palette.quoteBackgroundArgb,
                "codeBackgroundArgb" to palette.codeBackgroundArgb,
                "tableHeaderBackgroundArgb" to palette.tableHeaderBackgroundArgb,
                "markBackgroundArgb" to palette.markBackgroundArgb,
                "markTextArgb" to palette.markTextArgb
            )
            for ((tokenName, argb) in tokens) {
                assertEquals(
                    "$name $tokenName must be opaque",
                    0xFF,
                    (argb ushr 24) and 0xFF
                )
            }
        }
    }

    @Test
    fun resolverSelectsLightOrDarkOnlyFromNoteDarkTheme() {
        assertSame("isDarkTheme=false resolves the light palette", LightNotePalette, resolveNotePalette(false))
        assertSame("isDarkTheme=true resolves the dark palette", DarkNotePalette, resolveNotePalette(true))
        assertFalse("the light and dark palettes must stay distinct", LightNotePalette == DarkNotePalette)
    }

    @Test
    fun paperBackgroundSwitchesOnlyTheBackgroundToken() {
        for ((name, palette) in listOf("light" to LightNotePalette, "dark" to DarkNotePalette)) {
            assertEquals(
                "$name non-paper background",
                palette.documentBackgroundArgb,
                palette.backgroundColorArgb(usePaperBackground = false)
            )
            assertEquals(
                "$name paper background",
                palette.paperBackgroundArgb,
                palette.backgroundColorArgb(usePaperBackground = true)
            )
        }
        assertEquals("#E8DEC9", LightNotePalette.backgroundColorCss(usePaperBackground = false))
        assertEquals("#F3ECDD", LightNotePalette.backgroundColorCss(usePaperBackground = true))
        assertEquals("#28221F", DarkNotePalette.backgroundColorCss(usePaperBackground = false))
        assertEquals("#1B1715", DarkNotePalette.backgroundColorCss(usePaperBackground = true))
    }

    @Test
    fun cssPropertiesAreUppercaseSixDigitHexColors() {
        assertEquals(
            "light text primary css",
            "#1D1A16",
            LightNotePalette.textPrimaryCss
        )
        assertEquals("#5B5144", LightNotePalette.textSecondaryCss)
        assertEquals("#8A1F24", LightNotePalette.accentCss)
        assertEquals("#C4BAAA", LightNotePalette.borderCss)
        assertEquals("#E8DEC9", LightNotePalette.quoteBackgroundCss)
        assertEquals("#E8DEC9", LightNotePalette.codeBackgroundCss)
        assertEquals("#EFE5D3", LightNotePalette.tableHeaderBackgroundCss)
        assertEquals("#F7E3A8", LightNotePalette.markBackgroundCss)
        assertEquals("#5A3A08", LightNotePalette.markTextCss)

        assertEquals("#F4EBDD", DarkNotePalette.textPrimaryCss)
        assertEquals("#C7B7A3", DarkNotePalette.textSecondaryCss)
        assertEquals("#EAA09A", DarkNotePalette.accentCss)
        assertEquals("#554940", DarkNotePalette.borderCss)
        assertEquals("#28221F", DarkNotePalette.quoteBackgroundCss)
        assertEquals("#302925", DarkNotePalette.codeBackgroundCss)
        assertEquals("#28221F", DarkNotePalette.tableHeaderBackgroundCss)
        assertEquals("#4A3B1A", DarkNotePalette.markBackgroundCss)
        assertEquals("#F5DFA6", DarkNotePalette.markTextCss)
    }

    @Test
    fun cssHexFormatterKeepsLeadingZerosUppercaseAndDropsAlpha() {
        assertEquals("#000000", noteCssHexColor(0xFF000000.toInt()))
        assertEquals("#0A0B0C", noteCssHexColor(0xFF0A0B0C.toInt()))
        assertEquals("#00FF10", noteCssHexColor(0xFF00FF10.toInt()))
        assertEquals("#102030", noteCssHexColor(0x00102030))
        assertEquals("#ABCDEF", noteCssHexColor(0xFFABCDEF.toInt()))
    }

    private data class ContrastPair(
        val name: String,
        val foregroundArgb: Int,
        val backgroundArgb: Int
    )

    private fun contrastPairs(palette: NotePalette): List<ContrastPair> {
        val foregrounds = listOf(
            "primary" to palette.textPrimaryArgb,
            "secondary" to palette.textSecondaryArgb,
            "accent" to palette.accentArgb
        )
        val surfaces = listOf(
            "document" to palette.documentBackgroundArgb,
            "paper" to palette.paperBackgroundArgb,
            "quote" to palette.quoteBackgroundArgb,
            "code" to palette.codeBackgroundArgb,
            "table header" to palette.tableHeaderBackgroundArgb
        )
        return surfaces.flatMap { (surfaceName, background) ->
            foregrounds.map { (textName, foreground) ->
                ContrastPair("$textName on $surfaceName", foreground, background)
            }
        } + ContrastPair("mark text on mark background", palette.markTextArgb, palette.markBackgroundArgb)
    }

    @Test
    fun noteTextPairsClearWcagAaInLightAndDark() {
        for ((paletteName, palette) in listOf("light" to LightNotePalette, "dark" to DarkNotePalette)) {
            for (pair in contrastPairs(palette)) {
                val ratio = PdfReaderAccessibility.contrastRatio(pair.foregroundArgb, pair.backgroundArgb)
                assertTrue(
                    "$paletteName ${pair.name} must be >= " +
                        "${PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO}:1, " +
                        "measured ${"%.2f".format(ratio)}:1",
                    ratio >= PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO
                )
            }
        }
    }
}
