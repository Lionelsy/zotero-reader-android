package io.github.lionelsy.zoteroreader.domain

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Locks the PRIVACY contract defaults of [NoteImageLimits]: per-image 5 MiB, per-resolve total
 * 20 MiB, 16,000,000 pixels per image and at most 32 images per resolve. Production constructs
 * `NoteImageLimits()` with these defaults (`ZoteroOdApp` and `NoteImageLocalResolver`), so a drift
 * in any default would silently widen the note-image memory budget without failing a resolver test
 * that only passes explicit limits.
 */
class NoteImageLimitsDefaultsTest {

    @Test
    fun defaultLocalNoteImageLimitsMatchPrivacyBudget() {
        val limits = NoteImageLimits()
        assertEquals("per-image byte budget", 5L * 1024L * 1024L, limits.maxBytesPerImage)
        assertEquals("per-resolve total byte budget", 20L * 1024L * 1024L, limits.maxTotalBytes)
        assertEquals("per-image pixel budget", 16_000_000L, limits.maxPixelsPerImage)
        assertEquals("per-resolve image count budget", 32, limits.maxImagesPerResolve)
    }

    @Test
    fun defaultLimitsKeepSingleImageWithinTotalAndTotalPixelBoundConsistent() {
        val limits = NoteImageLimits()
        // 4 x 5 MiB = 20 MiB: the total allows exactly four maximum-sized images before the
        // 32-image count and 16M total-pixel budgets take over.
        assertEquals(limits.maxTotalBytes, limits.maxBytesPerImage * 4L)
        assertEquals(16_000_000L, limits.maxPixelsPerImage)
    }
}
