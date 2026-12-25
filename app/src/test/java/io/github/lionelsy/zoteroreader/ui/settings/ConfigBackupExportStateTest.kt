package io.github.lionelsy.zoteroreader.ui.settings

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * State reset behaviour added for P2-26 (DESIGN-C §2.3.3/§3.3):
 *  - `ConfigBackupExportChoice.clearPending()` drops a captured export choice without touching the
 *    visible checkbox;
 *  - `discardPendingExportPassphrase` zero-fills the staged passphrase buffer and returns null.
 */
class ConfigBackupExportStateTest {

    @Test
    fun clearPendingDropsCapturedChoiceWithoutChangingCheckbox() {
        val choice = ConfigBackupExportChoice()
        assertTrue("a fresh export dialog starts with progress included", choice.included)
        assertTrue(choice.includedFlow.value)

        // Clearing before anything was captured is harmless and must keep the checkbox value.
        choice.clearPending()
        assertTrue(choice.included)
        assertTrue(choice.consumePending())

        choice.setIncluded(false)
        choice.capturePending()
        choice.clearPending()
        assertFalse("clearPending must not change the visible checkbox", choice.included)
        assertFalse(choice.includedFlow.value)
        assertTrue(
            "the captured false must be dropped so consumePending falls back to the default true",
            choice.consumePending()
        )
        assertTrue("consuming again still returns the default", choice.consumePending())

        // capture -> clear keeps the checkbox value untouched as well.
        choice.setIncluded(false)
        choice.capturePending()
        choice.clearPending()
        choice.clearPending()
        assertFalse(choice.included)
        assertTrue(choice.consumePending())

        // resetOnOpen still resets the visible choice and drops any pending capture.
        choice.setIncluded(false)
        choice.capturePending()
        choice.resetOnOpen()
        assertTrue("reopening the export dialog starts checked again", choice.included)
        assertTrue(choice.includedFlow.value)
        assertTrue("a picker that never confirmed cannot reuse the previous capture", choice.consumePending())
    }

    @Test
    fun discardPendingExportPassphraseZeroFillsAndReturnsNull() {
        assertNull(discardPendingExportPassphrase(null))

        val buffer = "SENTINEL_TEST_PASSPHRASE".toCharArray()
        val originalLength = buffer.size
        val returned = discardPendingExportPassphrase(buffer)
        assertNull("the helper must return null so the caller drops its reference", returned)
        assertEquals("the buffer length must not change", originalLength, buffer.size)
        assertTrue(
            "every character must be zero-filled",
            buffer.all { it == '\u0000' }
        )

        // An already-zero buffer is safe to discard again.
        assertNull(discardPendingExportPassphrase(buffer))
        assertTrue(buffer.all { it == '\u0000' })

        val single = charArrayOf('x')
        assertNull(discardPendingExportPassphrase(single))
        assertArrayEquals(charArrayOf('\u0000'), single)
    }
}
