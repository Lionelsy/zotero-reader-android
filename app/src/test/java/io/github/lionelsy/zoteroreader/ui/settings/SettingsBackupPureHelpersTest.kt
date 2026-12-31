package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.ui.MainViewModel
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the pure settings helpers extracted with the settings split: cache-limit option
 * selection, the ordered cache-limit tiers, the backup file name stamp and the clipboard secret
 * match predicate.
 */
class SettingsBackupPureHelpersTest {

    private val megabyte = 1024L * 1024L
    private val gigabyte = 1024L * megabyte

    @Test
    fun isCacheLimitOptionSelectedMatchesExactTiersAndTreatsUnlimitedAsSentinel() {
        val exactTiers = listOf(
            500L * megabyte,
            1L * gigabyte,
            2L * gigabyte,
            5L * gigabyte
        )
        for (tier in exactTiers) {
            val option = CacheLimitOption(bytes = tier)
            assertTrue(
                "exactly $tier bytes must select the $tier option",
                isCacheLimitOptionSelected(currentBytes = tier, option = option)
            )
            assertFalse(
                "one byte below $tier must not select the $tier option",
                isCacheLimitOptionSelected(currentBytes = tier - 1L, option = option)
            )
            assertFalse(
                "one byte above $tier must not select the $tier option",
                isCacheLimitOptionSelected(currentBytes = tier + 1L, option = option)
            )
        }
        val unlimited = CacheLimitOption(bytes = MainViewModel.UNLIMITED_CACHE_BYTES)
        assertTrue(
            isCacheLimitOptionSelected(
                currentBytes = MainViewModel.UNLIMITED_CACHE_BYTES,
                option = unlimited
            )
        )
        assertTrue(
            "an unlimited value above the sentinel must keep unlimited selected",
            isCacheLimitOptionSelected(
                currentBytes = MainViewModel.UNLIMITED_CACHE_BYTES + 1L,
                option = unlimited
            )
        )
        assertFalse(
            "one byte below the sentinel must not select unlimited",
            isCacheLimitOptionSelected(
                currentBytes = MainViewModel.UNLIMITED_CACHE_BYTES - 1L,
                option = unlimited
            )
        )
        assertFalse(
            "zero bytes must not select unlimited",
            isCacheLimitOptionSelected(currentBytes = 0L, option = unlimited)
        )
    }

    @Test
    fun cacheLimitOptionsExposeFiveTiersInOrder() {
        assertEquals(5, CACHE_LIMIT_OPTIONS.size)
        assertEquals(
            listOf(
                500L * megabyte,
                1L * gigabyte,
                2L * gigabyte,
                5L * gigabyte,
                MainViewModel.UNLIMITED_CACHE_BYTES
            ),
            CACHE_LIMIT_OPTIONS.map { it.bytes }
        )
    }

    @Test
    fun defaultBackupFileNameUsesLocalTimePatternWithFileExtension() {
        val extension = ConfigBackupManager.FILE_EXTENSION
        assertEquals(
            "zoterood-backup-20260102-0304.$extension",
            defaultBackupFileName(now = LocalDateTime.of(2026, 1, 2, 3, 4))
        )
        assertEquals(
            "zoterood-backup-20260101-0000.$extension",
            defaultBackupFileName(now = LocalDateTime.of(2026, 1, 1, 0, 0))
        )
        assertEquals(
            "zoterood-backup-20261231-2359.$extension",
            defaultBackupFileName(now = LocalDateTime.of(2026, 12, 31, 23, 59))
        )
        assertEquals(
            "zoterood-backup-20260203-0405.$extension",
            defaultBackupFileName(now = LocalDateTime.of(2026, 2, 3, 4, 5))
        )
    }

    @Test
    fun clipboardMatchRequiresNonBlankSecretAndTrimmedEquality() {
        assertFalse(
            "an empty secret never matches",
            clipboardMatchesSubmittedSecret(clipText = "", submittedSecret = "")
        )
        assertFalse(
            "a whitespace-only secret never matches",
            clipboardMatchesSubmittedSecret(clipText = "   ", submittedSecret = "   ")
        )
        assertFalse(
            "a blank secret never matches a non-empty clipboard",
            clipboardMatchesSubmittedSecret(clipText = "secret", submittedSecret = "")
        )
        assertFalse(
            "a null clipboard never matches",
            clipboardMatchesSubmittedSecret(clipText = null, submittedSecret = "secret")
        )
        assertTrue(
            "an exact match must be accepted",
            clipboardMatchesSubmittedSecret(clipText = "secret", submittedSecret = "secret")
        )
        assertTrue(
            "clipboard text is trimmed before comparison",
            clipboardMatchesSubmittedSecret(clipText = "  secret  ", submittedSecret = "secret")
        )
        assertTrue(
            "leading and trailing whitespace of any kind is trimmed",
            clipboardMatchesSubmittedSecret(clipText = "\nsecret\t", submittedSecret = "secret")
        )
        assertFalse(
            "a different clipboard text must not match",
            clipboardMatchesSubmittedSecret(clipText = "other", submittedSecret = "secret")
        )
        assertFalse(
            "the match must be case sensitive",
            clipboardMatchesSubmittedSecret(clipText = "Secret", submittedSecret = "secret")
        )
        assertFalse(
            "a prefix of the secret must not match",
            clipboardMatchesSubmittedSecret(clipText = "secre", submittedSecret = "secret")
        )
    }
}
