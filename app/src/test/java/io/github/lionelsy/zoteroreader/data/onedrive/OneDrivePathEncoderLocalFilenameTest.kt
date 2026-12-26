package io.github.lionelsy.zoteroreader.data.onedrive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-16 behaviour tests (red on the baseline): [OneDrivePathEncoder.sanitizeLocalFilename] must
 * cap the local filename by real UTF-8 bytes measured per Unicode code point, replace unpaired
 * surrogates before measuring, and stay within the filesystem name limit once the `.part`
 * temporary suffix is appended.
 *
 * All symbols here exist on the baseline (`sanitizeLocalFilename` is public; the matcher is
 * internal to this package), so the file compiles against the baseline and fails at run time.
 */
class OneDrivePathEncoderLocalFilenameTest {

    private val emoji = "\uD83D\uDE00"
    private val cjk = "\u6C49"

    @Test
    fun emojiFilenamesStayWithinTheUtf8ByteBudgetAndPartPathLimit() {
        val cases = listOf(
            emoji.repeat(60) to emoji.repeat(45),
            emoji.repeat(100) to emoji.repeat(45),
            emoji.repeat(60) + ".pdf" to emoji.repeat(44) + ".pdf",
            emoji.repeat(100) + ".pdf" to emoji.repeat(44) + ".pdf"
        )
        for ((input, expected) in cases) {
            val safe = sanitize(input)
            assertEquals("truncated name for ${input.length} UTF-16 units", expected, safe)
            assertTrue(
                "safe name must stay within 180 UTF-8 bytes: ${utf8Bytes(safe)}",
                utf8Bytes(safe) <= 180
            )
            assertEquals("exact UTF-8 byte count", 180, utf8Bytes(safe))
            val partBytes = utf8Bytes("$safe.12345678.part")
            assertTrue("temporary name must stay within the 180+14 budget: $partBytes", partBytes <= 194)
            assertTrue("temporary name must stay within the 255-byte NAME_MAX: $partBytes", partBytes <= 255)
        }
    }

    @Test
    fun mixedCjkAndEmojiTruncationNeverSplitsACodePoint() {
        val input = cjk.repeat(50) + emoji.repeat(30) + ".pdf"
        val expected = cjk.repeat(50) + emoji.repeat(6) + ".pdf"

        val safe = sanitize(input)

        assertEquals(expected, safe)
        assertEquals(178, utf8Bytes(safe))
        assertTrue("safe name must stay within 180 UTF-8 bytes", utf8Bytes(safe) <= 180)
        val stem = safe.removeSuffix(".pdf")
        assertTrue("the stem must be a code-point prefix of the input", input.startsWith(stem))
        assertEquals("50 CJK characters + 6 astral code points", 56, stem.codePointCount(0, stem.length))
        assertValidUnicodeOutput(safe)
    }

    @Test
    fun unpairedSurrogatesAreReplacedAndNeverRemainInTheResult() {
        val cases = listOf(
            "a\uD83Db.pdf" to "a_b.pdf",
            emoji + "\uDE00x" to emoji + "_x",
            "\uD83D".repeat(300) + ".pdf" to "_".repeat(176) + ".pdf"
        )
        for ((input, expected) in cases) {
            val safe = sanitize(input)
            assertEquals("unpaired surrogates must be replaced with '_'", expected, safe)
            assertTrue("safe name must stay within 180 UTF-8 bytes", utf8Bytes(safe) <= 180)
            assertValidUnicodeOutput(safe)
        }
    }

    @Test
    fun asciiAndBmpInputsKeepTheExact180ByteBoundary() {
        val asciiPdf = sanitize("a".repeat(300) + ".pdf")
        assertEquals("a".repeat(176) + ".pdf", asciiPdf)
        assertEquals(180, utf8Bytes(asciiPdf))

        val cjkPdf = sanitize(cjk.repeat(100) + ".pdf")
        assertEquals(cjk.repeat(58) + ".pdf", cjkPdf)
        assertEquals(178, utf8Bytes(cjkPdf))

        val cjkOnly = sanitize(cjk.repeat(100))
        assertEquals(cjk.repeat(60), cjkOnly)
        assertEquals(180, utf8Bytes(cjkOnly))
    }

    @Test
    fun extensionHandlingKeepsTwoToTwelveUnitExtensionsAndExactBytes() {
        val twelveUnitExt = ".abcdefghijk" // dot + 11 characters = 12 UTF-16 units
        val thirteenUnitExt = ".abcdefghijkl" // dot + 12 characters = 13 units
        val cases = listOf(
            "a".repeat(250) + twelveUnitExt to "a".repeat(168) + twelveUnitExt,
            "a".repeat(250) + thirteenUnitExt to "a".repeat(180),
            "a".repeat(250) + "." + emoji to "a".repeat(175) + "." + emoji,
            emoji.repeat(50) + "." + emoji to emoji.repeat(43) + "." + emoji
        )
        for ((input, expected) in cases) {
            val safe = sanitize(input)
            assertEquals("extension handling for ...${input.takeLast(16)}", expected, safe)
            assertTrue(
                "safe name must stay within 180 UTF-8 bytes: ${utf8Bytes(safe)}",
                utf8Bytes(safe) <= 180
            )
            assertValidUnicodeOutput(safe)
        }
        assertEquals(180, utf8Bytes(sanitize("a".repeat(250) + twelveUnitExt)))
        assertEquals(180, utf8Bytes(sanitize("a".repeat(250) + "." + emoji)))
        assertEquals(177, utf8Bytes(sanitize(emoji.repeat(50) + "." + emoji)))
        assertFalse(
            "a 13-unit suffix is not an extension and must not be kept as one",
            sanitize("a".repeat(250) + thirteenUnitExt).contains('.')
        )
    }

    @Test
    fun emptyDotAndAllUnsafeNamesUseTheKeyFallbackOrSafeUnderscores() {
        assertEquals("KEY.pdf", sanitize("   "))
        assertEquals("KEY.pdf", sanitize("///"))
        assertEquals("KEY.pdf", sanitize(".."))
        assertEquals("KEY.bin", sanitize("   ", isPdf = false))
        assertEquals("KEY.bin", sanitize("..", isPdf = false))
        assertEquals("___", sanitize("***"))
        assertEquals("pdf", sanitize(".pdf"))
    }

    @Test
    fun sanitizedNamesNeverContainSeparatorsNulOrTraversalAndStayWithinBytes() {
        val unsafePrefix = ":*?<>|"
        val safe = sanitize(unsafePrefix + emoji.repeat(60))
        val expected = "______" + emoji.repeat(43)
        assertEquals(expected, safe)
        assertEquals(178, utf8Bytes(safe))
        assertTrue("safe name must stay within 180 UTF-8 bytes", utf8Bytes(safe) <= 180)
        assertTrue("all unsafe characters must be replaced", safe.none { it in unsafePrefix })
        assertFalse(safe.contains('/'))
        assertFalse(safe.contains('\\'))
        assertFalse(safe.contains('\u0000'))
        assertFalse(safe == "." || safe == "..")
        assertTrue("temporary name must stay within the 180+14 budget", utf8Bytes("$safe.12345678.part") <= 194)
        assertValidUnicodeOutput(safe)

        val paths = listOf(
            "../../evil.pdf" to "evil.pdf",
            "..\\..\\evil.pdf" to "evil.pdf",
            "/etc/passwd" to "passwd",
            "a\\b\\c.pdf" to "c.pdf"
        )
        for ((input, expectedName) in paths) {
            val result = sanitize(input)
            assertEquals("path input must reduce to its last safe segment: $input", expectedName, result)
            assertFalse(result.contains('/'))
            assertFalse(result.contains('\\'))
            assertFalse(result.contains('\u0000'))
            assertFalse(result == "." || result == "..")
        }

        assertEquals("a_b_c.pdf", sanitize("a\u0001b\u007Fc.pdf"))
    }

    @Test
    fun existingShortNamesAreUnchangedByTheSanitizer() {
        val unchanged = listOf(
            "paper (2024).pdf",
            "a b.pdf",
            "notes",
            "report_final.pdf",
            "\u8BBA\u6587.pdf"
        )
        for (name in unchanged) {
            assertEquals("short safe name must stay unchanged: $name", name, sanitize(name))
        }
    }

    @Test
    fun legacyEmojiCacheNamesStayCompatibleThroughR4OnlyWithAnExtension() {
        // Names the old UTF-16-unit byte counter actually produced and could persist (<= 241 bytes,
        // so the ".part" name stayed within NAME_MAX = 255).
        val oldNoExt = emoji.repeat(60)
        val oldWithExt = emoji.repeat(59) + ".pdf"
        assertEquals(240, utf8Bytes(oldNoExt))
        assertEquals(240, utf8Bytes(oldWithExt))
        assertEquals(254, utf8Bytes("$oldNoExt.12345678.part"))
        assertEquals(254, utf8Bytes("$oldWithExt.12345678.part"))

        val newNoExt = sanitize(oldNoExt)
        val newWithExt = sanitize(oldWithExt)
        assertEquals(emoji.repeat(45), newNoExt)
        assertEquals(emoji.repeat(44) + ".pdf", newWithExt)
        assertEquals(180, utf8Bytes(newNoExt))
        assertEquals(180, utf8Bytes(newWithExt))
        assertEquals(194, utf8Bytes("$newNoExt.12345678.part"))
        assertEquals(194, utf8Bytes("$newWithExt.12345678.part"))

        // No extension on either side: relationRank has no suffix evidence, so the shortened legacy
        // no-extension cache is NONE and is re-downloaded once on upgrade.
        assertEquals(NameMatchRank.NONE, AttachmentNameMatcher.rankForCache(newNoExt, oldNoExt))
        // Same .pdf suffix and the old stem contains the new stem (>= 2 code points): R4 keeps the
        // legacy cache usable offline.
        assertEquals(NameMatchRank.R4, AttachmentNameMatcher.rankForCache(newWithExt, oldWithExt))

        // The old "60 emoji + .pdf" name was 244 bytes; its .part path would be 258 > 255, so it
        // could never have been persisted as a legacy cache.
        assertEquals(258, utf8Bytes("${emoji.repeat(60)}.pdf.12345678.part"))
    }

    @Test
    fun truncatedStemTrimsTrailingDotsAndSpacesAfterTheByteBudget() {
        val trailingDot = "a".repeat(179) + "." + "b".repeat(50)
        val trailingSpace = "a".repeat(179) + " " + "b".repeat(50)
        val expected = "a".repeat(179)
        for (input in listOf(trailingDot, trailingSpace)) {
            val safe = sanitize(input)
            assertEquals("a truncated stem must not end with a dot or space", expected, safe)
            assertEquals(179, utf8Bytes(safe))
            assertFalse(safe.endsWith("."))
            assertFalse(safe.endsWith(" "))
        }
    }

    private fun sanitize(name: String, isPdf: Boolean = true): String =
        OneDrivePathEncoder.sanitizeLocalFilename(name, "KEY", isPdf)

    private fun utf8Bytes(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    private fun assertValidUnicodeOutput(output: String) {
        assertFalse("output must not contain an unpaired surrogate: $output", hasUnpairedSurrogate(output))
        assertFalse("output must not contain U+FFFD", output.contains('\uFFFD'))
        assertEquals(output, String(output.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
    }

    private fun hasUnpairedSurrogate(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) return true
                i += 2
            } else if (ch.isLowSurrogate()) {
                return true
            } else {
                i++
            }
        }
        return false
    }
}
