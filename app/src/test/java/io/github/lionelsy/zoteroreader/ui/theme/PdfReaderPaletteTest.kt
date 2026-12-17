package io.github.lionelsy.zoteroreader.ui.theme

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Red contract for the PDF reader colour palette.
 *
 * The palette-value, resolver and contrast assertions join this class once the palette type
 * exists; this guard compiles against the current tree and fails until the viewer stops
 * painting bare colour literals and delegates to the resolved reader palette.
 */
class PdfReaderPaletteTest {

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    @Test
    fun pdfViewerScreenUsesTheReaderPaletteInsteadOfBareColors() {
        val viewer = source("ui/pdf/PdfViewerScreen.kt")
        val bareColorLiterals = listOf(
            "Color(0x",
            "Color.White",
            "Color.Black",
            "Color.Transparent"
        )
        for (literal in bareColorLiterals) {
            assertFalse(
                "PdfViewerScreen.kt must not contain bare color literal $literal",
                viewer.contains(literal)
            )
        }
        assertTrue(
            "PdfViewerScreen.kt must read its colors through resolvePdfReaderPalette",
            viewer.contains("resolvePdfReaderPalette")
        )
    }
}
