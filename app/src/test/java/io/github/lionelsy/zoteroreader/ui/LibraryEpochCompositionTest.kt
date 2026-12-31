package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the composite library epoch: the clear-all generation lives in the upper 32 bits
 * and the Zotero account generation in the lower 32 bits, so either advancing invalidates older
 * async results while the same composite stays current.
 */
class LibraryEpochCompositionTest {

    @Test
    fun composeEncodesClearAllEpochInUpperBitsAndAccountEpochInLowerBits() {
        assertEquals(
            1L shl 32,
            composeLibraryEpoch(clearAllEpoch = 1L, zoteroAccountEpoch = 0L)
        )
        assertEquals(1L, composeLibraryEpoch(clearAllEpoch = 0L, zoteroAccountEpoch = 1L))
        assertEquals(
            (1L shl 32) or 2L,
            composeLibraryEpoch(clearAllEpoch = 1L, zoteroAccountEpoch = 2L)
        )
        assertEquals(0L, composeLibraryEpoch(clearAllEpoch = 0L, zoteroAccountEpoch = 0L))
        assertEquals(
            "the account generation must stay within the lower 32 bits",
            1L,
            composeLibraryEpoch(clearAllEpoch = 0L, zoteroAccountEpoch = 0x1_0000_0001L)
        )
        assertEquals(
            "high account generations must not bleed into the clear-all bits",
            (2L shl 32) or 1L,
            composeLibraryEpoch(clearAllEpoch = 2L, zoteroAccountEpoch = 0x1_0000_0001L)
        )
    }

    @Test
    fun changingEitherEpochChangesTheComposite() {
        val original = composeLibraryEpoch(clearAllEpoch = 0L, zoteroAccountEpoch = 0L)
        val clearAdvanced = composeLibraryEpoch(clearAllEpoch = 1L, zoteroAccountEpoch = 0L)
        val accountAdvanced = composeLibraryEpoch(clearAllEpoch = 0L, zoteroAccountEpoch = 1L)
        assertNotEquals(original, clearAdvanced)
        assertNotEquals(original, accountAdvanced)
        assertNotEquals(clearAdvanced, accountAdvanced)
        assertNotEquals(
            composeLibraryEpoch(clearAllEpoch = 1L, zoteroAccountEpoch = 2L),
            composeLibraryEpoch(clearAllEpoch = 2L, zoteroAccountEpoch = 1L)
        )
    }

    @Test
    fun isStaleLibraryEpochIsFalseOnlyForTheSameComposite() {
        val samples = listOf(
            0L,
            1L,
            2L,
            1L shl 32,
            (1L shl 32) or 2L,
            (3L shl 32) or 0xffff_ffffL
        )
        for (epoch in samples) {
            assertFalse(
                "epoch $epoch must not be stale against itself",
                isStaleLibraryEpoch(startedEpoch = epoch, currentEpoch = epoch)
            )
        }
        assertTrue(isStaleLibraryEpoch(startedEpoch = 0L, currentEpoch = 1L))
        assertTrue(isStaleLibraryEpoch(startedEpoch = 1L, currentEpoch = 0L))
        assertTrue(
            isStaleLibraryEpoch(
                startedEpoch = 1L shl 32,
                currentEpoch = (1L shl 32) or 1L
            )
        )
        assertTrue(
            isStaleLibraryEpoch(
                startedEpoch = (1L shl 32) or 2L,
                currentEpoch = (1L shl 32) or 3L
            )
        )
        assertTrue(isStaleLibraryEpoch(startedEpoch = 1L, currentEpoch = 1L shl 32))
    }

    @Test
    fun isStaleLibraryEpochMatchesIsStaleClearResultForTheSameEpochs() {
        val epochs = listOf(0L, 1L, (1L shl 32) or 2L)
        for (started in epochs) {
            for (current in epochs) {
                assertEquals(
                    "stale decision must match isStaleClearResult for ($started, $current)",
                    isStaleClearResult(resultEpoch = started, currentEpoch = current),
                    isStaleLibraryEpoch(startedEpoch = started, currentEpoch = current)
                )
            }
        }
    }
}
