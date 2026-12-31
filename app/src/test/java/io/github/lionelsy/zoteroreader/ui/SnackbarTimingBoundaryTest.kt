package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Boundary cases of [snackbarTiming]: the long-message character limit is inclusive, a single
 * newline anywhere forces the long duration, and a persistent message stays until dismissed no
 * matter how long it is or whether it carries an action.
 */
class SnackbarTimingBoundaryTest {

    @Test
    fun exactlySnackbarLongMessageCharactersStaysShortAndOneMoreIsLong() {
        assertEquals("the long-message boundary is 120 characters", 120, SNACKBAR_LONG_MESSAGE_CHARACTERS)
        val atLimit = "a".repeat(SNACKBAR_LONG_MESSAGE_CHARACTERS)
        val oneOver = "a".repeat(SNACKBAR_LONG_MESSAGE_CHARACTERS + 1)

        assertEquals("exactly the limit is still short", SnackbarTiming.SHORT, snackbarTiming(UiSnackbar(atLimit)))
        assertEquals("one character over the limit is long", SnackbarTiming.LONG, snackbarTiming(UiSnackbar(oneOver)))

        // The explicit display text is the string the length rule reads.
        assertEquals(
            "an overlong display text forces the long duration",
            SnackbarTiming.LONG,
            snackbarTiming(UiSnackbar("short"), text = oneOver)
        )
        assertEquals(
            "a short display text keeps the short duration even for a long literal",
            SnackbarTiming.SHORT,
            snackbarTiming(UiSnackbar(oneOver), text = atLimit)
        )

        // The limit counts characters, not UTF-8 bytes.
        assertEquals(
            SnackbarTiming.SHORT,
            snackbarTiming(UiSnackbar("\u00e9".repeat(SNACKBAR_LONG_MESSAGE_CHARACTERS)))
        )
        assertEquals(
            SnackbarTiming.LONG,
            snackbarTiming(UiSnackbar("\u00e9".repeat(SNACKBAR_LONG_MESSAGE_CHARACTERS + 1)))
        )
    }

    @Test
    fun aSingleNewlineForcesTheLongDuration() {
        val shortPrefix = "a".repeat(SNACKBAR_LONG_MESSAGE_CHARACTERS - 1)

        assertEquals(
            "a newline at the end of an otherwise short limit-length text is long",
            SnackbarTiming.LONG,
            snackbarTiming(UiSnackbar("$shortPrefix\n"))
        )
        assertEquals(
            "a newline at the start of an otherwise short limit-length text is long",
            SnackbarTiming.LONG,
            snackbarTiming(UiSnackbar("\n$shortPrefix"))
        )
        assertEquals(
            "a single newline between short lines is long",
            SnackbarTiming.LONG,
            snackbarTiming(UiSnackbar("line one\nline two"))
        )
        assertEquals(
            "a lone newline is long",
            SnackbarTiming.LONG,
            snackbarTiming(UiSnackbar("\n"))
        )
        assertEquals(
            "a trailing newline is long",
            SnackbarTiming.LONG,
            snackbarTiming(UiSnackbar("line\n"))
        )

        // The same limit-length text without a newline stays short.
        assertEquals(
            SnackbarTiming.SHORT,
            snackbarTiming(UiSnackbar("a".repeat(SNACKBAR_LONG_MESSAGE_CHARACTERS)))
        )
        assertEquals(
            "an explicit display text with a newline is long",
            SnackbarTiming.LONG,
            snackbarTiming(UiSnackbar("short"), text = "line one\nline two")
        )
    }

    @Test
    fun persistentOutranksActionAndOverlongText() {
        val overlong = "a".repeat(SNACKBAR_LONG_MESSAGE_CHARACTERS + 1)

        assertEquals(
            "a persistent short message stays until dismissed",
            SnackbarTiming.UNTIL_DISMISSED,
            snackbarTiming(UiSnackbar("short", persistent = true))
        )
        assertEquals(
            "persistent outranks an action",
            SnackbarTiming.UNTIL_DISMISSED,
            snackbarTiming(UiSnackbar("short", actionLabel = "Open", action = {}, persistent = true))
        )
        assertEquals(
            "persistent outranks overlong multi-line text",
            SnackbarTiming.UNTIL_DISMISSED,
            snackbarTiming(
                UiSnackbar("$overlong\nsecond line", actionLabel = "Open", action = {}, persistent = true)
            )
        )
        assertEquals(
            "persistent outranks an overlong explicit display text",
            SnackbarTiming.UNTIL_DISMISSED,
            snackbarTiming(UiSnackbar("short", persistent = true), text = overlong)
        )

        // The same inputs without persistent get the long duration instead.
        assertEquals(
            SnackbarTiming.LONG,
            snackbarTiming(UiSnackbar("short", actionLabel = "Open", action = {}))
        )
        assertEquals(SnackbarTiming.LONG, snackbarTiming(UiSnackbar(overlong)))
        assertEquals(SnackbarTiming.LONG, snackbarTiming(UiSnackbar("$overlong\nsecond line")))
    }
}
