package io.github.lionelsy.zoteroreader.ui.list

import org.junit.Assert.assertEquals
import org.junit.Test

class GazetteLeadTest {
    @Test
    fun plateYieldsToReadingProgressAndCloseTargetAsTypeGrows() {
        assertEquals(74, leadPlateWidthDp(334f, 1f))
        assertEquals(58, leadPlateWidthDp(282f, 1f))
        assertEquals(58, leadPlateWidthDp(282f, 1.3f))
        assertEquals(0, leadPlateWidthDp(282f, 1.5f))
        assertEquals(0, leadPlateWidthDp(334f, 2f))
        assertEquals(0, leadPlateWidthDp(200f, 0.85f))
    }

    @Test
    fun theFortySecondPageIsOneBasedOnlyInTheVisibleFraction() {
        val state = ContinueReadingUiState("p", "Document", "attachment", 41, 173, 1)
        assertEquals(42f / 173f, ContinueReadingPolicy.progressFraction(state), 0f)
        assertEquals(0f, ContinueReadingPolicy.progressFraction(state.copy(totalPages = 0)), 0f)
    }
}
