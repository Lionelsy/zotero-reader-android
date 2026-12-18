package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * JVM behaviour tests for authored data URI canonicalization and the main-frame gate edges.
 *
 * A valid authored image URI may be re-encoded into the single canonical base64 shape the renderer
 * emits, while malformed payloads, signature mismatches and lookalike main-frame URLs stay rejected.
 */
class NoteInlineImageValidationTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun authoredDataUriDecodesPercentPayloadAndNormalizesMimeSpelling() {
        val bytes = pngBytes(1, 1)
        val payload = Base64.getEncoder().encodeToString(bytes)
        val canonical = "src=\"data:image/png;base64,$payload\""

        val percentEncoded = bytes.joinToString("") { "%%%02X".format(it.toInt() and 0xFF) }
        val percentResult = sanitizeNoteHtmlWithImages(
            rawHtml = """<img alt="percent" src="data:image/png,$percentEncoded">""",
            strings = strings
        )
        assertTrue(
            "a valid percent-encoded PNG must be rebuilt as canonical base64: ${percentResult.html}",
            percentResult.html.contains(canonical)
        )

        val upperResult = sanitizeNoteHtmlWithImages(
            rawHtml = """<img alt="upper" src="DATA:IMAGE/PNG;base64,$payload">""",
            strings = strings
        )
        assertTrue(
            "an uppercase data URI must be normalized to the canonical lowercase form: ${upperResult.html}",
            upperResult.html.contains(canonical)
        )
        assertFalse(upperResult.html.contains("DATA:IMAGE"))

        val entityResult = sanitizeNoteHtmlWithImages(
            rawHtml = """<img alt="entity" src="data:image/&#112;ng;base64,$payload">""",
            strings = strings
        )
        assertTrue(
            "entities in the MIME token are decoded before validation: ${entityResult.html}",
            entityResult.html.contains(canonical)
        )
    }

    @Test
    fun malformedPayloadsAndSignatureMismatchesAreRejected() {
        val pngPayload = Base64.getEncoder().encodeToString(pngBytes(1, 1))
        val gifSignature = Base64.getEncoder().encodeToString("GIF89a".toByteArray(Charsets.US_ASCII))
        val jpegSignature = Base64.getEncoder().encodeToString(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
        val rejected = listOf(
            "invalid base64 characters" to """<img src="data:image/png;base64,***">""",
            "invalid base64 length" to """<img src="data:image/png;base64,A">""",
            "truncated comma" to """<img src="data:image/png;base64">""",
            "unknown image format" to """<img src="data:image/bmp;base64,$pngPayload">""",
            "GIF signature declared as PNG" to """<img src="data:image/png;base64,$gifSignature">""",
            "JPEG signature declared as PNG" to """<img src="data:image/png;base64,$jpegSignature">""",
            "percent-encoded SVG declared as PNG" to
                """<img src="data:image/png,%3Csvg%20xmlns%3D%22http%3A%2F%2Fwww.w3.org%2F2000%2Fsvg%22%3E">"""
        )
        for ((name, html) in rejected) {
            val result = sanitizeNoteHtmlWithImages(rawHtml = html, strings = strings)
            assertFalse("$name must not keep a source: ${result.html}", result.html.contains("src="))
            assertFalse("$name must not emit data:image: ${result.html}", result.html.contains("data:image"))
        }

        val jpegResult = sanitizeNoteHtmlWithImages(
            rawHtml = """<img src="data:image/jpeg;base64,$jpegSignature">""",
            strings = strings
        )
        assertTrue(
            "a matching tiny JPEG signature fixture may stay accepted: ${jpegResult.html}",
            jpegResult.html.contains("src=\"data:image/jpeg;base64,$jpegSignature\"")
        )
    }

    @Test
    fun mainFrameGateOnlyAllowsAppDocumentForms() {
        val blocked = listOf(
            "data:text/htmlx;base64,PGh0bWw+",
            "data:text/html/evil",
            "https://zoterood.local/other",
            "https://zoterood.local/?query=1",
            "https://zoterood.local/#bad frag",
            "https://zoterood.local",
            "about:blankx",
            "file:///android_asset/note.html",
            "data:text/plain;base64,aGk="
        )
        for (url in blocked) {
            assertFalse(
                "main-frame gate must reject $url",
                shouldAllowNoteSubresource(url, isForMainFrame = true)
            )
        }
        val allowed = listOf(
            "about:blank",
            "DATA:TEXT/HTML;charset=utf-8;base64,PGh0bWw+",
            "https://zoterood.local/",
            "https://ZOTEROOD.LOCAL/#fn-1"
        )
        for (url in allowed) {
            assertTrue(
                "main-frame gate must keep allowing the generated document form $url",
                shouldAllowNoteSubresource(url, isForMainFrame = true)
            )
        }
    }

    private fun pngBytes(width: Int, height: Int): ByteArray {
        val header = ByteArray(33)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(header, 0)
        header[11] = 13
        header[12] = 'I'.code.toByte()
        header[13] = 'H'.code.toByte()
        header[14] = 'D'.code.toByte()
        header[15] = 'R'.code.toByte()
        header[16] = (width ushr 24).toByte()
        header[17] = (width ushr 16).toByte()
        header[18] = (width ushr 8).toByte()
        header[19] = width.toByte()
        header[20] = (height ushr 24).toByte()
        header[21] = (height ushr 16).toByte()
        header[22] = (height ushr 8).toByte()
        header[23] = height.toByte()
        return header
    }
}
