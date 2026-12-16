package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.sync.SyncCancelReason
import io.github.lionelsy.zoteroreader.sync.SyncCancellationNotice
import io.github.lionelsy.zoteroreader.sync.SyncCancellationNoticeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCancellationRelayTest {

    private class FakeNoticeSource(private val removeOnConsume: Boolean = true) : SyncCancellationNoticeSource {
        private val _notices = MutableStateFlow<List<SyncCancellationNotice>>(emptyList())
        override val cancellationNotices: StateFlow<List<SyncCancellationNotice>> = _notices.asStateFlow()
        val consumed = mutableListOf<Long>()
        var onConsume: (Long) -> Unit = {}

        fun publish(vararg notices: SyncCancellationNotice) {
            _notices.value = notices.toList()
        }

        override fun consumeNotice(id: Long): Boolean {
            consumed += id
            onConsume(id)
            if (_notices.value.none { it.id == id }) return false
            if (removeOnConsume) {
                _notices.update { current -> current.filterNot { it.id == id } }
            }
            return true
        }
    }

    private fun notice(id: Long, reason: SyncCancelReason) =
        SyncCancellationNotice(id = id, reason = reason)

    @Test
    fun noticesAreQueuedOldestFirstAndConsumedOnce() = runTest {
        val source = FakeNoticeSource()
        val queue = SnackbarQueue()
        val strings = ResourceFileAppStrings()
        val expectedMessages = mapOf(
            1L to strings[R.string.viewmodel_zotero_sync_cancelled],
            2L to strings[R.string.viewmodel_zotero_sync_timed_out],
            3L to strings[R.string.viewmodel_zotero_sync_cancelled]
        )
        val seenAtConsume = mutableMapOf<Long, List<String>>()
        source.onConsume = { id ->
            seenAtConsume[id] = queue.entries.value.map { it.snackbar.message }
        }
        backgroundScope.launch { relaySyncCancellationNotices(source, queue, strings) }
        runCurrent()

        source.publish(notice(1L, SyncCancelReason.USER))
        runCurrent()
        source.publish(notice(2L, SyncCancelReason.SYSTEM_TIMEOUT))
        runCurrent()
        source.publish(notice(3L, SyncCancelReason.USER))
        runCurrent()

        assertEquals(
            listOf(expectedMessages.getValue(1L), expectedMessages.getValue(2L), expectedMessages.getValue(3L)),
            queue.entries.value.map { it.snackbar.message }
        )
        assertEquals("each notice is consumed exactly once", listOf(1L, 2L, 3L), source.consumed)
        expectedMessages.forEach { (id, message) ->
            assertTrue(
                "notice $id must be queued before it is consumed",
                seenAtConsume.getValue(id).contains(message)
            )
        }
        assertTrue("consumed notices leave the source", source.cancellationNotices.value.isEmpty())
    }

    @Test
    fun aRepeatedSnapshotDoesNotQueueOrConsumeAnOlderNoticeAgain() = runTest {
        val source = FakeNoticeSource(removeOnConsume = false)
        val queue = SnackbarQueue()
        val strings = ResourceFileAppStrings()
        backgroundScope.launch { relaySyncCancellationNotices(source, queue, strings) }
        runCurrent()

        source.publish(notice(1L, SyncCancelReason.USER))
        runCurrent()
        assertEquals(
            listOf(strings[R.string.viewmodel_zotero_sync_cancelled]),
            queue.entries.value.map { it.snackbar.message }
        )
        assertEquals(listOf(1L), source.consumed)

        queue.onShown(queue.entries.value.single().id)
        assertTrue(queue.entries.value.isEmpty())

        source.publish(
            notice(1L, SyncCancelReason.USER),
            notice(2L, SyncCancelReason.SYSTEM_TIMEOUT)
        )
        runCurrent()

        assertEquals(
            "only the new notice is queued",
            listOf(strings[R.string.viewmodel_zotero_sync_timed_out]),
            queue.entries.value.map { it.snackbar.message }
        )
        assertEquals("each notice is consumed exactly once", listOf(1L, 2L), source.consumed)
    }

    @Test
    fun noticesAreRenderedInEnglishWithEnglishStrings() = runTest {
        val source = FakeNoticeSource()
        val queue = SnackbarQueue()
        val english = EnglishTestStrings()
        val chinese = ResourceFileAppStrings()
        backgroundScope.launch { relaySyncCancellationNotices(source, queue, english) }
        runCurrent()

        source.publish(
            notice(1L, SyncCancelReason.USER),
            notice(2L, SyncCancelReason.SYSTEM_TIMEOUT)
        )
        runCurrent()

        assertEquals(
            listOf(
                english[R.string.viewmodel_zotero_sync_cancelled],
                english[R.string.viewmodel_zotero_sync_timed_out]
            ),
            queue.entries.value.map { it.snackbar.message }
        )
        assertTrue(
            "the English wording is not the Chinese one",
            queue.entries.value.none {
                it.snackbar.message == chinese[R.string.viewmodel_zotero_sync_cancelled] ||
                    it.snackbar.message == chinese[R.string.viewmodel_zotero_sync_timed_out]
            }
        )
        assertEquals(listOf(1L, 2L), source.consumed)
    }

    @Test
    fun clearingAllDataConsumesNoticesWithoutASnackbar() = runTest {
        val source = FakeNoticeSource()
        val queue = SnackbarQueue()
        val strings = ResourceFileAppStrings()
        var clearing = true
        backgroundScope.launch {
            relaySyncCancellationNotices(
                source = source,
                queue = queue,
                strings = strings,
                isClearingAllData = { clearing }
            )
        }
        runCurrent()

        source.publish(notice(1L, SyncCancelReason.USER))
        runCurrent()

        assertTrue("clear-all reports its own outcome; no cancel snackbar", queue.entries.value.isEmpty())
        assertEquals(listOf(1L), source.consumed)
        assertTrue(source.cancellationNotices.value.isEmpty())

        clearing = false
        source.publish(notice(2L, SyncCancelReason.SYSTEM_TIMEOUT))
        runCurrent()

        assertEquals(
            listOf(strings[R.string.viewmodel_zotero_sync_timed_out]),
            queue.entries.value.map { it.snackbar.message }
        )
        assertEquals(listOf(1L, 2L), source.consumed)
    }
}
