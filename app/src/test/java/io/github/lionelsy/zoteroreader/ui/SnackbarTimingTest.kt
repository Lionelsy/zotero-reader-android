package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchCopy
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How long a notice stays on screen follows from its content, in every language: the English text
 * of a notice is several times longer than the Chinese one, and a four-second snackbar cannot be
 * read in that time.
 */
class SnackbarTimingTest {

    @Test
    fun aShortNoticeWithoutAnActionIsShort() {
        assertEquals(SnackbarTiming.SHORT, snackbarTiming(UiSnackbar("已同步")))
        assertEquals(SnackbarTiming.SHORT, snackbarTiming(UiSnackbar("x".repeat(SNACKBAR_LONG_MESSAGE_CHARACTERS))))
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
}
