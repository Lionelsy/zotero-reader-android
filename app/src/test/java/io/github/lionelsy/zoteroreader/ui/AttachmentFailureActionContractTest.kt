package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorAttachmentMissingException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorCopyMismatchException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorPermissionRevokedException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUnavailableException
import io.github.lionelsy.zoteroreader.data.onedrive.SafeDownloadException
import io.github.lionelsy.zoteroreader.domain.AppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * The "去设置" action on an attachment failure (`MainViewModel.showAttachmentFailure`,
 * quality backlog `typed-failure`). The decision itself is [attachmentFailureNeedsOneDriveSettings],
 * tested in `AttachmentFailureActionTest`; this class drives the pure
 * [attachmentFailureSnackbar] model that turns a typed failure into the snackbar message and
 * action, in both languages, without reading the failure wording.
 */
class AttachmentFailureActionContractTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    private class KeywordTextStrings(
        private val base: AppStrings,
        private val overrides: Map<Int, String>
    ) : AppStrings {
        override fun get(id: Int): String = overrides[id] ?: base[id]

        override fun format(id: Int, vararg args: Any?): String = base.format(id, *args)

        override fun plural(id: Int, count: Int, vararg args: Any?): String = base.plural(id, count, *args)
    }

    @Test
    fun theSettingsActionIsDecidedByTheFailureType_neverByItsWording() {
        listOf(chinese to "中文", english to "English").forEach { (strings, language) ->
            val unauthorizedText =
                strings[R.string.data_onedrive_file_auth_failed_sign_in_again_unauthorized]
            val wordingOnly = attachmentFailureSnackbar(
                prefix = null,
                error = SafeDownloadException(unauthorizedText),
                strings = strings
            )
            assertEquals(
                "$language wording alone must not add an action",
                AttachmentFailureActionType.NONE,
                wordingOnly.action
            )
            assertNull(wordingOnly.actionLabelRes)
            assertEquals(unauthorizedText, wordingOnly.message)

            val typed = attachmentFailureSnackbar(
                prefix = null,
                error = SafeDownloadException(unauthorizedText, requiresOneDriveSignIn = true),
                strings = strings
            )
            assertEquals(AttachmentFailureActionType.OPEN_SETTINGS, typed.action)
            assertEquals(
                R.string.viewmodel_action_open_settings_attachment,
                typed.actionLabelRes
            )
            assertEquals(unauthorizedText, typed.message)
        }

        val oldKeywordText = "登录已过期，请去设置；登录已失效"
        val oldKeywords = attachmentFailureSnackbar(
            prefix = null,
            error = IOException(oldKeywordText),
            strings = chinese
        )
        assertEquals(
            "old keyword wording on an untyped failure must not add an action",
            AttachmentFailureActionType.NONE,
            oldKeywords.action
        )
        assertNull(oldKeywords.actionLabelRes)
        assertEquals(
            "a plain IOException still shows the safe fallback, not its text",
            chinese[R.string.viewmodel_attachment_load_failed],
            oldKeywords.message
        )

        val unauthorizedText =
            chinese[R.string.data_onedrive_file_auth_failed_sign_in_again_unauthorized]
        val prefixed = attachmentFailureSnackbar(
            prefix = "批量预取失败",
            error = SafeDownloadException(unauthorizedText, requiresOneDriveSignIn = true),
            strings = chinese
        )
        assertEquals(
            chinese.format(
                R.string.viewmodel_attachment_failure_with_prefix,
                "批量预取失败",
                unauthorizedText
            ),
            prefixed.message
        )
        assertEquals(AttachmentFailureActionType.OPEN_SETTINGS, prefixed.action)
    }

    @Test
    fun everyLocalFolderProblemGetsTheReselectAction_evenWhenItsWordingMatchesTheOldKeywords() {
        val folderProblems = listOf<Throwable>(
            LocalMirrorPermissionRevokedException("内部存储/Zotero", chinese),
            LocalMirrorUnavailableException("/storage/Zotero", chinese),
            LocalMirrorAttachmentMissingException("/storage/Zotero", chinese),
            LocalMirrorCopyMismatchException(chinese)
        )
        folderProblems.forEach { error ->
            listOf(chinese, english).forEach { strings ->
                val snackbar = attachmentFailureSnackbar(
                    prefix = null,
                    error = error,
                    strings = strings
                )
                assertEquals(
                    "$error must offer the folder picker",
                    AttachmentFailureActionType.RESELECT_FOLDER,
                    snackbar.action
                )
                assertEquals(
                    R.string.viewmodel_action_reselect_folder_attachment,
                    snackbar.actionLabelRes
                )
                assertNotEquals(
                    R.string.viewmodel_action_open_settings_attachment,
                    snackbar.actionLabelRes
                )
            }
        }

        // A local-folder failure whose wording spells the old keywords still stays on the folder
        // picker: a local problem outranks the OneDrive settings card.
        val keywordText = "登录已过期，请到设置重新选择文件夹；登录已失效"
        val keywordStrings = KeywordTextStrings(
            base = chinese,
            overrides = mapOf(
                R.string.data_onedrive_file_mirror_attachment_missing_exception to keywordText
            )
        )
        val localWithKeywords = attachmentFailureSnackbar(
            prefix = null,
            error = LocalMirrorAttachmentMissingException("/storage/Zotero", keywordStrings),
            strings = keywordStrings
        )
        assertEquals(keywordText, localWithKeywords.message)
        assertEquals(AttachmentFailureActionType.RESELECT_FOLDER, localWithKeywords.action)
        assertEquals(
            R.string.viewmodel_action_reselect_folder_attachment,
            localWithKeywords.actionLabelRes
        )
        val localProblem = LocalMirrorAttachmentMissingException("/storage/Zotero", keywordStrings)
        assertTrue(attachmentFailureIsLocalFolderProblem(localProblem))
        assertFalse(attachmentFailureNeedsOneDriveSettings(localProblem))
    }
}
