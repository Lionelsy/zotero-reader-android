package io.github.lionelsy.zoteroreader.i18n

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import io.github.lionelsy.zoteroreader.data.onedrive.SafeDownloadException
import io.github.lionelsy.zoteroreader.ui.attachmentFailureNeedsOneDriveSettings
import io.github.lionelsy.zoteroreader.ui.sidebar.UiCopy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

/**
 * The English resources behave like resources: the tests that pin wording run against the default
 * (Chinese) directory, so without this file nothing on the JVM would expand an English `one` form
 * or read an English pattern.
 */
class EnglishCopyTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Test
    fun monthAndDayReadsAsMar5InEnglishAndAsMonthDayInChinese() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val now = Instant.parse("2026-12-05T04:00:00Z").toEpochMilli()
            val fifthOfMarch = Instant.parse("2026-03-05T04:00:00Z").toEpochMilli()
            assertEquals("Mar 5", UiCopy.relativeTimeLabel(fifthOfMarch, now, ZoneOffset.UTC, english))
            assertEquals("Mar 5", UiCopy.dateLabel("2026-03-05T04:00:00Z", ZoneOffset.UTC, now, english))

            assertEquals("3 月 5 日", UiCopy.relativeTimeLabel(fifthOfMarch, now, ZoneOffset.UTC, chinese))
            assertEquals("3 月 5 日", UiCopy.dateLabel("2026-03-05T04:00:00Z", ZoneOffset.UTC, now, chinese))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun everyEnglishPluralSelectsOneForOneAndOtherwiseOther() {
        val fields = R.plurals::class.java.fields.sortedBy { it.name }
        assertTrue("no <plurals> in R", fields.isNotEmpty())
        val args = arrayOf<Any?>("7", "7", "7")

        fields.forEach { field ->
            val name = field.name
            val id = field.getInt(null)
            val one = english.pluralText(name)["one"] ?: error("plurals/$name has no \"one\" form")
            val other = english.pluralText(name)["other"] ?: error("plurals/$name has no \"other\" form")
            listOf(0, 1, 2, 21, 100, 101).forEach { count ->
                val expected = String.format(Locale.ROOT, if (count == 1) one else other, *args)
                assertEquals("plurals/$name for count $count", expected, english.plural(id, count, *args))
            }
        }
    }

    @Test
    fun theCacheNoticeWordingIsNaturalInEnglishAndNeutralInChinese() {
        val englishMismatch = english[R.string.data_onedrive_file_notice_md5_mismatch_accepted]
        val chineseMismatch = chinese[R.string.data_onedrive_file_notice_md5_mismatch_accepted]
        val englishStale = english[R.string.data_onedrive_file_notice_opened_possibly_stale]
        val chineseStale = chinese[R.string.data_onedrive_file_notice_opened_possibly_stale]

        assertEquals(
            "This PDF doesn't match the checksum Zotero recorded. Using the OneDrive file as is; it won't be downloaded again while Zotero's record stays the same",
            englishMismatch
        )
        assertEquals(
            "这份 PDF 与 Zotero 记录的校验和不一致，已按原样使用 OneDrive 上的文件，之后不会为此重复下载",
            chineseMismatch
        )
        assertEquals(
            "Couldn't refresh this PDF. Opened the copy saved on this device, which may not be the latest version",
            englishStale
        )
        assertEquals(
            "无法更新这份 PDF，已打开本机保存的副本，可能不是最新版本",
            chineseStale
        )
        assertFalse("the English notice must not end with the dangling phrase", englishMismatch.endsWith("again for this"))
        assertFalse("Chinese must match the neutral English wording", chineseStale.contains("旧文件"))
    }

    @Test
    fun theEnglishSingularAndPluralFormsReadAsSentences() {
        assertEquals("Updated 1 change", english.plural(R.plurals.sidebar_sync_copy_completion_incremental, 1, 1, ""))
        assertEquals("Updated 2 changes", english.plural(R.plurals.sidebar_sync_copy_completion_incremental, 2, 2, ""))
        assertEquals("1 item synced", english.plural(R.plurals.settings_zotero_sync_count, 1, "1"))
        assertEquals("42 items synced", english.plural(R.plurals.settings_zotero_sync_count, 42, "42"))
        assertEquals("已同步 42 篇文献", chinese.plural(R.plurals.settings_zotero_sync_count, 42, "42"))
    }

    /**
     * `MainViewModel.showAttachmentFailure` used to decide whether to offer "open settings" by
     * looking for a keyword in the failure message, so a keyword spelled one way and a message
     * spelled another silently dropped the action in that language. The decision is typed now
     * (`attachmentFailureNeedsOneDriveSettings`): nothing depends on wording in either language.
     * What this pins for both languages is that the wording alone no longer earns the action,
     * while the failure types that carry those same messages still do.
     */
    @Test
    fun theSettingsActionIsDecidedByFailureTypeInEitherLanguage() {
        val keywordResources = R.string::class.java.fields
            .map { it.name }
            .filter { it.startsWith("viewmodel_attachment_message_") }
        assertTrue("the keyword resources must be deleted: $keywordResources", keywordResources.isEmpty())

        // Messages the keyword rule used to find (they contain 设置 / 登录已过期 / 登录已失效).
        val messagesFoundByKeyword = listOf(
            R.string.data_onedrive_auth_one_drive_session_expired_open_settings,
            R.string.data_onedrive_auth_one_drive_not_configured_before_download,
            R.string.data_onedrive_auth_client_id_changed_open_settings,
            R.string.data_onedrive_auth_token_expired_relogin,
            R.string.data_onedrive_file_auth_failed_sign_in_again_unauthorized,
            R.string.data_onedrive_file_auth_expired_open_settings
        )
        for (strings in listOf(chinese, english)) {
            messagesFoundByKeyword.forEach { id ->
                assertFalse(
                    "wording alone must not earn the action: ${strings[id]}",
                    attachmentFailureNeedsOneDriveSettings(SafeDownloadException(strings[id]))
                )
            }
            // The typed carriers of those messages, with their wording replaced by a placeholder,
            // still do: the decision reads the type, not the text.
            assertTrue(
                attachmentFailureNeedsOneDriveSettings(
                    OneDriveAuthException("x", oauthError = "session_expired", requiresReauth = true)
                )
            )
            assertTrue(
                attachmentFailureNeedsOneDriveSettings(
                    OneDriveAuthException("x", oauthError = "not_configured", requiresReauth = false)
                )
            )
            assertTrue(attachmentFailureNeedsOneDriveSettings(SafeDownloadException("x", requiresOneDriveSignIn = true)))
        }
    }
}
