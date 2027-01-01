package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * JVM behaviour contract for the reader's SavedState savers of the paper-tint state.
 *
 * Both savers persist only the stable enum name (`PdfPaperTint.name`) instead of the enum class
 * identity: the nullable saver saves an absent tint as null and restores unknown names as null,
 * while the non-null light-tint saver restores any unknown name to `WARM_PAPER` (the default
 * light paper). Real Activity recreation and Bundle round-trips stay outside JVM reach.
 */
class PdfPaperTintSavedStateSaverTest {

    private val frozenTintNames = listOf("ORIGINAL_WHITE", "WARM_PAPER", "SOFT_GRAY", "NIGHT")

    private fun saveNullable(
        saver: Saver<PdfPaperTint?, String>,
        value: PdfPaperTint?
    ): String? = with(saver) { with(SaverScope { true }) { save(value) } }

    private fun restoreNullable(
        saver: Saver<PdfPaperTint?, String>,
        name: String
    ): PdfPaperTint? = saver.restore(name)

    private fun saveNonNull(
        saver: Saver<PdfPaperTint, String>,
        value: PdfPaperTint
    ): String? = with(saver) { with(SaverScope { true }) { save(value) } }

    private fun restoreNonNull(
        saver: Saver<PdfPaperTint, String>,
        name: String
    ): PdfPaperTint? = saver.restore(name)

    @Test
    fun savesTintAsItsEnumNameAndRestoresSameEntry() {
        val saver = PdfPaperTintSavedStateSaver

        val savedNames = PdfPaperTint.entries.map { tint ->
            val saved = saveNullable(saver, tint)
            assertEquals("save must persist the enum name of $tint", tint.name, saved)
            val restored = restoreNullable(saver, saved!!)
            assertSame("restoring $saved must return the same entry", tint, restored)
            saved
        }

        assertEquals(
            "the saved payload uses the frozen paper-tint names",
            frozenTintNames,
            savedNames
        )
    }

    @Test
    fun savesNullTintAsAbsentAndRestoresNull() {
        val saver = PdfPaperTintSavedStateSaver

        assertNull(
            "an absent tint must save as null so rememberSaveable leaves it out of the bundle",
            saveNullable(saver, null)
        )
        assertNull(
            "an unknown name must restore as null",
            restoreNullable(saver, "NOT_A_TINT")
        )
        assertNull("an empty name must restore as null", restoreNullable(saver, ""))
        assertNull(
            "a name that differs only in case must restore as null",
            restoreNullable(saver, "warm_paper")
        )
    }

    @Test
    fun nonNullSaverRoundTripsEachTintAndFallsBackToWarmPaperOnUnknownName() {
        val saver = PdfLightPaperTintSavedStateSaver

        val savedNames = PdfPaperTint.entries.map { tint ->
            val saved = saveNonNull(saver, tint)
            assertEquals("save must persist the enum name of $tint", tint.name, saved)
            val restored = restoreNonNull(saver, saved!!)
            assertSame("restoring $saved must return the same entry", tint, restored)
            saved
        }

        assertEquals(
            "the saved payload uses the frozen paper-tint names",
            frozenTintNames,
            savedNames
        )
        assertSame(
            "an unknown name falls back to the default light paper",
            PdfPaperTint.WARM_PAPER,
            restoreNonNull(saver, "UNKNOWN")
        )
        assertSame(
            "an empty name falls back to the default light paper",
            PdfPaperTint.WARM_PAPER,
            restoreNonNull(saver, "")
        )
        assertSame(
            "a name that differs only in case falls back to the default light paper",
            PdfPaperTint.WARM_PAPER,
            restoreNonNull(saver, "warm_paper")
        )
    }
}
