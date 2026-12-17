package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CacheNotice
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import io.github.lionelsy.zoteroreader.domain.CacheNoticeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [AppStrings] test double whose active language can be switched while tests run. */
internal class SwitchableAppStrings(english: Boolean = false) : AppStrings {
    private var active: AppStrings =
        if (english) EnglishTestStrings() else ResourceFileAppStrings()

    fun useEnglish() {
        active = EnglishTestStrings()
    }

    fun useChinese() {
        active = ResourceFileAppStrings()
    }

    override fun get(id: Int): String = active[id]

    override fun format(id: Int, vararg args: Any?): String = active.format(id, *args)

    override fun plural(id: Int, count: Int, vararg args: Any?): String = active.plural(id, count, *args)
}

/**
 * The bridge from pending cache notices to the snackbar queue: every notice is queued once before
 * it is consumed, repeated snapshots do not replay old notices, and the wording follows the
 * current language.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CacheNoticeRelayTest {

    private class FakeNoticeSource(private val removeOnConsume: Boolean = true) : CacheNoticeSource {
        private val _notices = MutableStateFlow<List<CacheNotice>>(emptyList())
        override val cacheNotices: StateFlow<List<CacheNotice>> = _notices.asStateFlow()
        val consumed = mutableListOf<Long>()
        var onConsume: (Long) -> Unit = {}

        fun publish(vararg notices: CacheNotice) {
            _notices.value = notices.toList()
        }

        override fun consumeNotice(id: Long) {
            consumed += id
            onConsume(id)
            if (removeOnConsume) {
                _notices.update { current -> current.filterNot { it.id == id } }
            }
        }
    }

    private fun notice(id: Long, kind: CacheNoticeKind) =
        CacheNotice(id = id, attachmentKey = "KEY$id", kind = kind)

    @Test
    fun noticesEmittedOneAfterAnotherAreEachQueuedAndConsumedOnce() = runTest {
        val source = FakeNoticeSource()
        val queue = SnackbarQueue()
        val strings = ResourceFileAppStrings()
        val expectedMessages = mutableMapOf(
            1L to strings[R.string.data_onedrive_file_notice_md5_mismatch_accepted],
            2L to strings[R.string.data_onedrive_file_notice_opened_possibly_stale],
            3L to strings[R.string.data_onedrive_file_notice_md5_mismatch_accepted]
        )
        val seenAtConsume = mutableMapOf<Long, List<String>>()
        source.onConsume = { id ->
            seenAtConsume[id] =
                queue.entries.value.map { snackbarPresentation(it.snackbar, strings).message }
        }
        backgroundScope.launch { relayCacheNotices(source, queue) }
        runCurrent()

        source.publish(notice(1L, CacheNoticeKind.MD5_MISMATCH_ACCEPTED))
        runCurrent()
        source.publish(notice(2L, CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY))
        runCurrent()
        source.publish(notice(3L, CacheNoticeKind.MD5_MISMATCH_ACCEPTED))
        runCurrent()

        assertEquals(
            listOf(expectedMessages.getValue(1L), expectedMessages.getValue(2L), expectedMessages.getValue(3L)),
            queue.entries.value.map { snackbarPresentation(it.snackbar, strings).message }
        )
        assertEquals("each notice is consumed exactly once", listOf(1L, 2L, 3L), source.consumed)
        expectedMessages.forEach { (id, message) ->
            assertTrue(
                "notice $id must be queued before it is consumed",
                seenAtConsume.getValue(id).contains(message)
            )
        }
        assertTrue("consumed notices leave the source", source.cacheNotices.value.isEmpty())
    }

    @Test
    fun aRepeatedSnapshotDoesNotQueueOrConsumeAnOlderNoticeAgain() = runTest {
        val source = FakeNoticeSource(removeOnConsume = false)
        val queue = SnackbarQueue()
        val strings = ResourceFileAppStrings()
        backgroundScope.launch { relayCacheNotices(source, queue) }
        runCurrent()

        source.publish(notice(1L, CacheNoticeKind.MD5_MISMATCH_ACCEPTED))
        runCurrent()
        assertEquals(
            listOf(strings[R.string.data_onedrive_file_notice_md5_mismatch_accepted]),
            queue.entries.value.map { snackbarPresentation(it.snackbar, strings).message }
        )
        assertEquals(listOf(1L), source.consumed)

        // The first notice has been shown; a later snapshot still mentions it alongside a new one.
        queue.onShown(queue.entries.value.single().id)
        assertTrue(queue.entries.value.isEmpty())

        source.publish(
            notice(1L, CacheNoticeKind.MD5_MISMATCH_ACCEPTED),
            notice(2L, CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY)
        )
        runCurrent()

        assertEquals(
            "only the new notice is queued",
            listOf(strings[R.string.data_onedrive_file_notice_opened_possibly_stale]),
            queue.entries.value.map { snackbarPresentation(it.snackbar, strings).message }
        )
        assertEquals("each notice is consumed exactly once", listOf(1L, 2L), source.consumed)
    }

    @Test
    fun noticesAreRenderedInEnglishWithEnglishStrings() = runTest {
        val source = FakeNoticeSource()
        val queue = SnackbarQueue()
        val english = EnglishTestStrings()
        val chinese = ResourceFileAppStrings()
        backgroundScope.launch { relayCacheNotices(source, queue) }
        runCurrent()

        source.publish(
            notice(1L, CacheNoticeKind.MD5_MISMATCH_ACCEPTED),
            notice(2L, CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY)
        )
        runCurrent()

        val entries = queue.entries.value
        assertEquals(
            "the queue carries structured cache notices, not a fixed language",
            listOf(
                SnackbarContent.CacheNotice(CacheNoticeKind.MD5_MISMATCH_ACCEPTED),
                SnackbarContent.CacheNotice(CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY)
            ),
            entries.map { it.snackbar.content }
        )
        assertEquals(
            listOf(
                chinese[R.string.data_onedrive_file_notice_md5_mismatch_accepted],
                chinese[R.string.data_onedrive_file_notice_opened_possibly_stale]
            ),
            entries.map { snackbarPresentation(it.snackbar, chinese).message }
        )
        assertEquals(
            listOf(
                english[R.string.data_onedrive_file_notice_md5_mismatch_accepted],
                english[R.string.data_onedrive_file_notice_opened_possibly_stale]
            ),
            entries.map { snackbarPresentation(it.snackbar, english).message }
        )
        assertTrue(
            "the English wording is not the Chinese one",
            entries.none {
                snackbarPresentation(it.snackbar, english).message ==
                    chinese[R.string.data_onedrive_file_notice_md5_mismatch_accepted]
            }
        )
        assertEquals(listOf(1L, 2L), source.consumed)
    }

    @Test
    fun aQueuedNoticeIsShownInTheLanguageActiveWhenItIsDisplayed() = runTest {
        val source = FakeNoticeSource()
        val queue = SnackbarQueue()
        val language = SwitchableAppStrings()
        backgroundScope.launch { relayCacheNotices(source, queue) }
        runCurrent()

        source.publish(
            notice(1L, CacheNoticeKind.MD5_MISMATCH_ACCEPTED),
            notice(2L, CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY)
        )
        runCurrent()

        assertEquals(listOf(1L, 2L), source.consumed)
        val chinese = ResourceFileAppStrings()
        val english = EnglishTestStrings()
        val chineseMismatch = chinese[R.string.data_onedrive_file_notice_md5_mismatch_accepted]
        val chineseStale = chinese[R.string.data_onedrive_file_notice_opened_possibly_stale]
        val englishMismatch = english[R.string.data_onedrive_file_notice_md5_mismatch_accepted]
        val englishStale = english[R.string.data_onedrive_file_notice_opened_possibly_stale]

        val entries = queue.entries.value
        assertEquals(
            listOf(
                SnackbarContent.CacheNotice(CacheNoticeKind.MD5_MISMATCH_ACCEPTED),
                SnackbarContent.CacheNotice(CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY)
            ),
            entries.map { it.snackbar.content }
        )
        val shownInChinese = entries.map { snackbarPresentation(it.snackbar, language) }
        assertEquals(
            listOf(chineseMismatch, chineseStale),
            shownInChinese.map { it.message }
        )
        assertEquals(SnackbarTiming.SHORT, shownInChinese[0].timing)
        assertEquals(SnackbarTiming.SHORT, shownInChinese[1].timing)

        language.useEnglish()
        val shownInEnglish = entries.map { snackbarPresentation(it.snackbar, language) }
        assertEquals(
            "the queued notices follow the language active when they are shown",
            listOf(englishMismatch, englishStale),
            shownInEnglish.map { it.message }
        )
        assertNotEquals(chineseMismatch, shownInEnglish[0].message)
        assertNotEquals(chineseStale, shownInEnglish[1].message)
        assertEquals(SnackbarTiming.LONG, shownInEnglish[0].timing)
        assertEquals(SnackbarTiming.SHORT, shownInEnglish[1].timing)

        language.useChinese()
        assertEquals(
            "resolving the same queued entries again follows the active language back",
            listOf(chineseMismatch, chineseStale),
            entries.map { snackbarPresentation(it.snackbar, language).message }
        )
    }
}
