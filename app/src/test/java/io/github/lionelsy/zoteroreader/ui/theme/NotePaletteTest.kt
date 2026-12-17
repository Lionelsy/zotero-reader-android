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
 * Plain JVM tests pin the exact light/dark token table, resolver selection, paper background
 * switching, CSS formatting, theme-token alignment and WCAG contrast without a Compose runtime.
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
    fun lightPaletteMatchesLegacyNoteColors() {
        assertToneTokens(
            paletteName = "light",
            palette = LightNotePalette,
            documentBackground = 0xFFFFFFFF.toInt(),
            paperBackground = 0xFFFFFEFB.toInt(),
            textPrimary = 0xFF181A1F.toInt(),
            textSecondary = 0xFF5D6470.toInt(),
            accent = 0xFF1E40AF.toInt(),
            border = 0xFFE6E2D8.toInt(),
            quoteBackground = 0xFFF6F4EE.toInt(),
            codeBackground = 0xFFF3F1EC.toInt(),
            tableHeaderBackground = 0xFFF4F2EC.toInt(),
            markBackground = 0xFFFEF3C7.toInt(),
            markText = 0xFF78350F.toInt()
        )
    }

    @Test
    fun darkPaletteMatchesLegacyNoteColors() {
        assertToneTokens(
            paletteName = "dark",
            palette = DarkNotePalette,
            documentBackground = 0xFF171A20.toInt(),
            paperBackground = 0xFF15181E.toInt(),
            textPrimary = 0xFFE7EAF0.toInt(),
            textSecondary = 0xFF949CA9.toInt(),
            accent = 0xFF6B9BFF.toInt(),
            border = 0xFF2B303B.toInt(),
            quoteBackground = 0xFF1C2028.toInt(),
            codeBackground = 0xFF20242C.toInt(),
            tableHeaderBackground = 0xFF1F242E.toInt(),
            markBackground = 0xFF423415.toInt(),
            markText = 0xFFFDE68A.toInt()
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
        assertEquals("light accent", AcademicNavyLight.toArgb(), LightNotePalette.accentArgb)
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
        assertEquals(
            "light mark text",
            BilingualOnAmberContainerLight.toArgb(),
            LightNotePalette.markTextArgb
        )

        assertEquals("dark document background", GraphiteSurface.toArgb(), DarkNotePalette.documentBackgroundArgb)
        assertEquals(
            "dark paper background",
            DarkStudyExtendedColors.notePaperSurface.toArgb(),
            DarkNotePalette.paperBackgroundArgb
        )
        assertEquals("dark primary text", GraphiteOnBackground.toArgb(), DarkNotePalette.textPrimaryArgb)
        assertEquals(
            "dark secondary text",
            GraphiteOnSurfaceVariant.toArgb(),
            DarkNotePalette.textSecondaryArgb
        )
        assertEquals("dark accent", AcademicNavyDark.toArgb(), DarkNotePalette.accentArgb)
        assertEquals("dark border", GraphiteOutlineVariant.toArgb(), DarkNotePalette.borderArgb)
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
        assertEquals("dark code background", GraphiteSurfaceVariant.toArgb(), DarkNotePalette.codeBackgroundArgb)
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
        assertEquals("#FFFFFF", LightNotePalette.backgroundColorCss(usePaperBackground = false))
        assertEquals("#FFFEFB", LightNotePalette.backgroundColorCss(usePaperBackground = true))
        assertEquals("#171A20", DarkNotePalette.backgroundColorCss(usePaperBackground = false))
        assertEquals("#15181E", DarkNotePalette.backgroundColorCss(usePaperBackground = true))
    }

    @Test
    fun cssPropertiesAreUppercaseSixDigitHexColors() {
        assertEquals(
            "light text primary css",
            "#181A1F",
            LightNotePalette.textPrimaryCss
        )
        assertEquals("#5D6470", LightNotePalette.textSecondaryCss)
        assertEquals("#1E40AF", LightNotePalette.accentCss)
        assertEquals("#E6E2D8", LightNotePalette.borderCss)
        assertEquals("#F6F4EE", LightNotePalette.quoteBackgroundCss)
        assertEquals("#F3F1EC", LightNotePalette.codeBackgroundCss)
        assertEquals("#F4F2EC", LightNotePalette.tableHeaderBackgroundCss)
        assertEquals("#FEF3C7", LightNotePalette.markBackgroundCss)
        assertEquals("#78350F", LightNotePalette.markTextCss)

        assertEquals("#E7EAF0", DarkNotePalette.textPrimaryCss)
        assertEquals("#949CA9", DarkNotePalette.textSecondaryCss)
        assertEquals("#6B9BFF", DarkNotePalette.accentCss)
        assertEquals("#2B303B", DarkNotePalette.borderCss)
        assertEquals("#1C2028", DarkNotePalette.quoteBackgroundCss)
        assertEquals("#20242C", DarkNotePalette.codeBackgroundCss)
        assertEquals("#1F242E", DarkNotePalette.tableHeaderBackgroundCss)
        assertEquals("#423415", DarkNotePalette.markBackgroundCss)
        assertEquals("#FDE68A", DarkNotePalette.markTextCss)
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

    private fun contrastPairs(palette: NotePalette): List<ContrastPair> = listOf(
        ContrastPair("primary text on document background", palette.textPrimaryArgb, palette.documentBackgroundArgb),
        ContrastPair("primary text on paper background", palette.textPrimaryArgb, palette.paperBackgroundArgb),
        ContrastPair("secondary text on document background", palette.textSecondaryArgb, palette.documentBackgroundArgb),
        ContrastPair("secondary text on paper background", palette.textSecondaryArgb, palette.paperBackgroundArgb),
        ContrastPair("secondary text on quote background", palette.textSecondaryArgb, palette.quoteBackgroundArgb),
        ContrastPair(
            "secondary text on table header background",
            palette.textSecondaryArgb,
            palette.tableHeaderBackgroundArgb
        ),
        ContrastPair("mark text on mark background", palette.markTextArgb, palette.markBackgroundArgb),
        ContrastPair("accent on document background", palette.accentArgb, palette.documentBackgroundArgb),
        ContrastPair("accent on paper background", palette.accentArgb, palette.paperBackgroundArgb),
        ContrastPair("accent on quote background", palette.accentArgb, palette.quoteBackgroundArgb),
        ContrastPair("primary text on quote background", palette.textPrimaryArgb, palette.quoteBackgroundArgb),
        ContrastPair("primary text on code background", palette.textPrimaryArgb, palette.codeBackgroundArgb)
    )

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
