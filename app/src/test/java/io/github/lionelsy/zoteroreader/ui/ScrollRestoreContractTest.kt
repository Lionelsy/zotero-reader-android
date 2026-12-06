package io.github.lionelsy.zoteroreader.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Contract for the hoisted `LazyListState`s in `MainScreen`: `rememberLazyListState()` is
 * `rememberSaveable(saver = LazyListState.Saver)`, so the saver must round-trip index + offset.
 * `MainScreen` keeps both states outside the compact `Crossfade` and outside the three form-factor
 * branches; this test pins the save/restore half of that guarantee.
 */
class ScrollRestoreContractTest {

    @Test
    fun lazyListStateSaver_roundTripsIndexAndOffset() {
        // Compose foundation is a JVM library. This is a hard contract check: if the class ever
        // stops loading on the unit-test JVM, the test must fail instead of silently skipping.
        val state = LazyListState(firstVisibleItemIndex = 150, firstVisibleItemScrollOffset = 40)

        @Suppress("UNCHECKED_CAST")
        val saver = LazyListState.Saver as Saver<LazyListState, Any>

        // `Saver.save` is a member extension of `Saver` whose extension receiver is `SaverScope`:
        // the `Saver` must be an implicit dispatch receiver and `SaverScope` the extension
        // receiver, so each needs its own `with` scope (`saver.save(...)` cannot bind them).
        val saved = with(saver) { with(SaverScope { true }) { save(state) } }
        assertEquals(listOf(150, 40), saved)

        val restored = saver.restore(saved!!)!!
        assertEquals(150, restored.firstVisibleItemIndex)
        assertEquals(40, restored.firstVisibleItemScrollOffset)
    }
}
