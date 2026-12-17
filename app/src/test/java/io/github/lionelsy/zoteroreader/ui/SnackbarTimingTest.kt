package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchCopy
import io.github.lionelsy.zoteroreader.domain.CacheNotice
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import io.github.lionelsy.zoteroreader.domain.CacheNoticeSource
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How long a notice stays on screen follows from its content, in every language: the English text
 * of a notice is several times longer than the Chinese one, and a four-second snackbar cannot be
 * read in that time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SnackbarTimingTest {

    private class FakeNoticeSource : CacheNoticeSource {
        private val _notices = MutableStateFlow<List<CacheNotice>>(emptyList())
        override val cacheNotices: StateFlow<List<CacheNotice>> = _notices

        fun publish(vararg notices: CacheNotice) {
            _notices.value = notices.toList()
        }

        override fun consumeNotice(id: Long) {
            _notices.update { current -> current.filterNot { it.id == id } }
        }
    }

    @Test
    fun aShortNoticeWithoutAnActionIsShort() {
        assertEquals(SnackbarTiming.SHORT, snackbarTiming(UiSnackbar("已同步")))
        assertEquals(SnackbarTiming.SHORT, snackbarTiming(UiSnackbar("x".repeat(SNACKBAR_LONG_MESSAGE_CHARACTERS))))
        assertEquals(
            "a literal message keeps its text in every language",
            "已同步",
            snackbarPresentation(UiSnackbar("已同步"), EnglishTestStrings()).message
        )
    }

    @Test
    fun anActionToTapGetsTheLongDuration() {
        assertEquals(SnackbarTiming.LONG, snackbarTiming(UiSnackbar("去设置", actionLabel = "去设置", action = {})))
    }

    @Test
    fun aTextTooLongToReadInFourSecondsGetsTheLongDuration() {
        assertEquals(
            SnackbarTiming.LONG,
            snackbarTiming(UiSnackbar("x".repeat(SNACKBAR_LONG_MESSAGE_CHARACTERS + 1)))
        )
        assertEquals(SnackbarTiming.LONG, snackbarTiming(UiSnackbar("第一行\n第二行")))
        assertEquals(SnackbarTiming.LONG, snackbarTiming(UiSnackbar("长".repeat(SNACKBAR_LONG_MESSAGE_CHARACTERS + 1))))
    }

    @Test
    fun aPersistentNoticeStaysUntilDismissed() {
        assertEquals(
            SnackbarTiming.UNTIL_DISMISSED,
            snackbarTiming(UiSnackbar("短", actionLabel = "打开", action = {}, persistent = true))
        )
    }

    /**
     * The switch result reports an irreversible clearing, so it is the one message marked
     * persistent. Its Chinese text is shorter than the length rule: left to that rule alone it would
     * flash for four seconds, which is why the rule is not enough and the message carries the flag.
     */
    @Test
    fun theAccountSwitchResultStaysUntilDismissedInBothLanguages() {
        val chinese = ResourceFileAppStrings()
        val english = EnglishTestStrings()
        val info = ZoteroKeyInfo(
            userId = "1",
            username = "someone",
            key = "TESTKEY",
            canReadLibrary = true
        )
        val zh = ZoteroAccountSwitchCopy.keySavedAfterSwitch(
            info, chinese[R.string.viewmodel_zotero_key_read_only_verified], chinese
        )
        val en = ZoteroAccountSwitchCopy.keySavedAfterSwitch(
            info, english[R.string.viewmodel_zotero_key_read_only_verified], english
        )
        assertTrue("the Chinese result is a multi-clause sentence: ${zh.length}", zh.length > 80)
        assertTrue("the English result is long: ${en.length}", en.length > SNACKBAR_LONG_MESSAGE_CHARACTERS)
        assertEquals(SnackbarTiming.LONG, snackbarTiming(UiSnackbar(en)))
        assertEquals(SnackbarTiming.UNTIL_DISMISSED, snackbarTiming(UiSnackbar(zh, persistent = true)))
        assertEquals(SnackbarTiming.UNTIL_DISMISSED, snackbarTiming(UiSnackbar(en, persistent = true)))
    }

    @Test
    fun aStructuredCacheNoticeGetsItsDurationFromTheLanguageItIsShownIn() = runTest {
        val chinese = ResourceFileAppStrings()
        val english = EnglishTestStrings()
        val source = FakeNoticeSource()
        val queue = SnackbarQueue()
        backgroundScope.launch { relayCacheNotices(source, queue) }
        runCurrent()

        source.publish(
            CacheNotice(1L, "KEY1", CacheNoticeKind.MD5_MISMATCH_ACCEPTED),
            CacheNotice(2L, "KEY2", CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY)
        )
        runCurrent()
        val entries = queue.entries.value
        assertEquals(2, entries.size)
        assertEquals(
            listOf(
                SnackbarContent.CacheNotice(CacheNoticeKind.MD5_MISMATCH_ACCEPTED),
                SnackbarContent.CacheNotice(CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY)
            ),
            entries.map { it.snackbar.content }
        )

        val inChinese = entries.map { snackbarPresentation(it.snackbar, chinese) }
        assertEquals(
            listOf(
                chinese[R.string.data_onedrive_file_notice_md5_mismatch_accepted],
                chinese[R.string.data_onedrive_file_notice_opened_possibly_stale]
            ),
            inChinese.map { it.message }
        )
        assertEquals(SnackbarTiming.SHORT, inChinese[0].timing)
        assertEquals(SnackbarTiming.SHORT, inChinese[1].timing)

        val inEnglish = entries.map { snackbarPresentation(it.snackbar, english) }
        assertEquals(
            listOf(
                english[R.string.data_onedrive_file_notice_md5_mismatch_accepted],
                english[R.string.data_onedrive_file_notice_opened_possibly_stale]
            ),
            inEnglish.map { it.message }
        )
        assertEquals(SnackbarTiming.LONG, inEnglish[0].timing)
        assertEquals(SnackbarTiming.SHORT, inEnglish[1].timing)

        val englishReport = UiSnackbar(
            content = SnackbarContent.CacheNotice(CacheNoticeKind.MD5_MISMATCH_ACCEPTED),
            persistent = true,
            mustRead = true
        )
        assertEquals(
            SnackbarTiming.UNTIL_DISMISSED,
            snackbarPresentation(englishReport, english).timing
        )
    }
}
