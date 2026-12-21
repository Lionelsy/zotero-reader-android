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
 * Plain JVM tests pin the exact light/dark token table (the v1.3.0 warm paper / cocoa palette),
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
            documentBackground = 0xFFFDF8F0.toInt(),
            paperBackground = 0xFFF8F0E2.toInt(),
            textPrimary = 0xFF2F2721.toInt(),
            textSecondary = 0xFF6A5C4E.toInt(),
            accent = 0xFF974B29.toInt(),
            border = 0xFFE4D9C9.toInt(),
            quoteBackground = 0xFFECE3D5.toInt(),
            codeBackground = 0xFFF3EBDD.toInt(),
            tableHeaderBackground = 0xFFF1E9DC.toInt(),
            markBackground = 0xFFF7E3A8.toInt(),
            markText = 0xFF5A3A08.toInt()
        )
    }

    @Test
    fun darkPaletteMatchesTheCocoaNoteColors() {
        assertToneTokens(
            paletteName = "dark",
            palette = DarkNotePalette,
            documentBackground = 0xFF211B17.toInt(),
            paperBackground = 0xFF27201B.toInt(),
            textPrimary = 0xFFF3EADF.toInt(),
            textSecondary = 0xFFC3B3A1.toInt(),
            accent = 0xFFEBA986.toInt(),
            border = 0xFF332A24.toInt(),
            quoteBackground = 0xFF2E2620.toInt(),
            codeBackground = 0xFF2E2620.toInt(),
            tableHeaderBackground = 0xFF2E2620.toInt(),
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
        assertEquals("light accent", TerracottaLight.toArgb(), LightNotePalette.accentArgb)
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
        assertEquals("light table header background", PaperSurfaceContainer.toArgb(), LightNotePalette.tableHeaderBackgroundArgb)
        assertEquals(
            "light mark text",
            OnHoneyContainerLight.toArgb(),
            LightNotePalette.markTextArgb
        )
        // The note paper is warmer than the document so the reading surface reads as paper.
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
        assertEquals("dark accent", TerracottaDark.toArgb(), DarkNotePalette.accentArgb)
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
        assertEquals("#FDF8F0", LightNotePalette.backgroundColorCss(usePaperBackground = false))
        assertEquals("#F8F0E2", LightNotePalette.backgroundColorCss(usePaperBackground = true))
        assertEquals("#211B17", DarkNotePalette.backgroundColorCss(usePaperBackground = false))
        assertEquals("#27201B", DarkNotePalette.backgroundColorCss(usePaperBackground = true))
    }

    @Test
    fun cssPropertiesAreUppercaseSixDigitHexColors() {
        assertEquals(
            "light text primary css",
            "#2F2721",
            LightNotePalette.textPrimaryCss
        )
        assertEquals("#6A5C4E", LightNotePalette.textSecondaryCss)
        assertEquals("#974B29", LightNotePalette.accentCss)
        assertEquals("#E4D9C9", LightNotePalette.borderCss)
        assertEquals("#ECE3D5", LightNotePalette.quoteBackgroundCss)
        assertEquals("#F3EBDD", LightNotePalette.codeBackgroundCss)
        assertEquals("#F1E9DC", LightNotePalette.tableHeaderBackgroundCss)
        assertEquals("#F7E3A8", LightNotePalette.markBackgroundCss)
        assertEquals("#5A3A08", LightNotePalette.markTextCss)

        assertEquals("#F3EADF", DarkNotePalette.textPrimaryCss)
        assertEquals("#C3B3A1", DarkNotePalette.textSecondaryCss)
        assertEquals("#EBA986", DarkNotePalette.accentCss)
        assertEquals("#332A24", DarkNotePalette.borderCss)
        assertEquals("#2E2620", DarkNotePalette.quoteBackgroundCss)
        assertEquals("#2E2620", DarkNotePalette.codeBackgroundCss)
        assertEquals("#2E2620", DarkNotePalette.tableHeaderBackgroundCss)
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
