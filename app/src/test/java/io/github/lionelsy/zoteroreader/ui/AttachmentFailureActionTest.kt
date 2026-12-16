package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.GraphUnauthorizedException
import io.github.lionelsy.zoteroreader.data.onedrive.InvalidOneDrivePathException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorAttachmentMissingException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorCopyMismatchException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorPermissionRevokedException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUnavailableException
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import io.github.lionelsy.zoteroreader.data.onedrive.OneDrivePathError
import io.github.lionelsy.zoteroreader.data.onedrive.SafeAttachmentNotFoundException
import io.github.lionelsy.zoteroreader.data.onedrive.SafeDownloadException
import io.github.lionelsy.zoteroreader.data.onedrive.safeDownloadException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * The "去设置" action on an attachment failure is decided by [attachmentFailureNeedsOneDriveSettings],
 * which reads the type of the failure and its typed state and never its wording.
 *
 * The rule it replaces searched the user-facing text for three keywords. That made the action
 * depend on how each language spells its messages, and it was the only thing that told a Graph 401
 * apart from any other download failure once its text had been sanitized.
 */
class AttachmentFailureActionTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Test
    fun signInProblemsOnlyTheSettingsCardCanFix_getTheAction() {
        val fixable = listOf(
            // The session expired or was replaced; the message asks for Settings in so many words.
            OneDriveAuthException("x", oauthError = "session_expired", requiresReauth = true),
            OneDriveAuthException("x", oauthError = "not_signed_in", requiresReauth = true),
            OneDriveAuthException("x", oauthError = "client_id_changed", requiresReauth = true),
            OneDriveAuthException("x", oauthError = "session_invalidated", requiresReauth = true),
            // The token endpoint answered invalid_grant (or a scope wider than requested).
            OneDriveAuthException("x", oauthError = "invalid_grant", requiresReauth = true),
            OneDriveAuthException("x", oauthError = "scope_too_broad", requiresReauth = true),
            // OneDrive is not configured at all.
            OneDriveAuthException("x", oauthError = "not_configured", requiresReauth = false),
            OneDriveAuthException("x", oauthError = "not_configured", requiresReauth = true)
        )
        fixable.forEach { failure ->
            assertTrue("$failure", attachmentFailureNeedsOneDriveSettings(failure))
        }
    }

    @Test
    fun failuresNoSettingsPageCanFix_doNot() {
        val notFixable = listOf<Throwable?>(
            // The token request itself failed on the network or the server: Settings has no fix.
            OneDriveAuthException("x", oauthError = null, requiresReauth = false),
            OneDriveAuthException("x", oauthError = "auth_unavailable", requiresReauth = false),
            OneDriveAuthException("x", oauthError = "temporarily_unavailable", requiresReauth = false),
            // A sanitized download failure that was not a 401.
            SafeDownloadException("x"),
            SafeDownloadException("OneDrive 登录已失效，请重新登录"),
            SafeAttachmentNotFoundException("x"),
            IOException("go to Settings"),
            IllegalStateException("登录已过期"),
            null
        )
        notFixable.forEach { failure ->
            assertFalse("$failure", attachmentFailureNeedsOneDriveSettings(failure))
        }
    }

    @Test
    fun everyFolderProblemGetsTheFolderPicker_neverTheOneDriveCard() {
        // A copy that contradicts Zotero's checksum is a folder problem too: only the user can
        // replace that file, so the snackbar must offer "重新选择文件夹" like the other three.
        val folderProblems = listOf<Throwable>(
            LocalMirrorPermissionRevokedException("folder", chinese),
            LocalMirrorUnavailableException("/mirror", chinese),
            LocalMirrorAttachmentMissingException("/mirror", chinese),
            LocalMirrorCopyMismatchException(chinese)
        )
        folderProblems.forEach { failure ->
            assertTrue("$failure must route to the folder picker", attachmentFailureIsLocalFolderProblem(failure))
            assertFalse(
                "$failure must not offer the OneDrive settings card",
                attachmentFailureNeedsOneDriveSettings(failure)
            )
        }
        assertFalse(attachmentFailureIsLocalFolderProblem(null))
        assertFalse(attachmentFailureIsLocalFolderProblem(SafeDownloadException("x")))
        assertFalse(attachmentFailureIsLocalFolderProblem(OneDriveAuthException("x", requiresReauth = true)))
    }

    @Test
    fun theTextIsNeverRead_evenWhenItSpellsTheOldKeywords() {
        // Both spellings of the message the keyword rule matched for a Graph 401.
        val message = R.string.data_onedrive_file_auth_failed_sign_in_again_unauthorized
        assertFalse(attachmentFailureNeedsOneDriveSettings(SafeDownloadException(chinese[message])))
        assertFalse(attachmentFailureNeedsOneDriveSettings(SafeDownloadException(english[message])))
        // …and the same text with the typed fact behind it.
        assertTrue(attachmentFailureNeedsOneDriveSettings(SafeDownloadException("x", requiresOneDriveSignIn = true)))
        assertTrue(attachmentFailureNeedsOneDriveSettings(SafeDownloadException(chinese[message], true)))
    }

    @Test
    fun aSanitizedGraph401KeepsTheFact_andAnyOtherCauseDoesNotGainIt() {
        val unauthorized = safeDownloadException(GraphUnauthorizedException(), "message")
        assertTrue(unauthorized.requiresOneDriveSignIn)
        assertEquals("message", unauthorized.message)
        assertTrue(attachmentFailureNeedsOneDriveSettings(unauthorized))

        val other = listOf(
            SocketTimeoutException(), IOException(), SafeDownloadException("x"), IllegalStateException(),
            OneDriveAuthException("x", requiresReauth = true)
        )
        other.forEach { cause ->
            val sanitized = safeDownloadException(cause, "message")
            assertFalse("$cause", sanitized.requiresOneDriveSignIn)
        }
        // The raw refusal counts too, in case it reaches the UI unwrapped.
        assertTrue(attachmentFailureNeedsOneDriveSettings(GraphUnauthorizedException()))
    }

    /**
     * Every OneDrive message the keyword rule ever matched has to be carried by a typed failure
     * that the typed rule still answers for. The table is what production constructs for that
     * message; the first assertion makes sure a new message with one of the old keywords in it
     * cannot be added without a row here.
     */
    @Test
    fun everyMessageTheKeywordRuleFoundIsCarriedByATypedFailure() {
        val oldKeywords = listOf("设置", "登录已过期", "登录已失效")
        val messagesWithAKeyword = chinese.stringByName()
            .filterKeys { it.startsWith("data_onedrive_") }
            .filterValues { text -> oldKeywords.any { it in text } }
            .keys
            .sorted()

        // R.string name → the failure production builds for it.
        val carrier: (String) -> Throwable? = { name ->
            val id = R.string::class.java.fields.first { it.name == name }.getInt(null)
            val raw = chinese.stringByName().getValue(name)
            // The folder messages name the folder in the text; fill the placeholder in.
            val text = if ('%' in raw) chinese.format(id, "folder") else raw
            when (name) {
                "data_onedrive_auth_azure_client_id_missing" ->
                    OneDriveAuthException(text, oauthError = "not_configured", requiresReauth = false)
                "data_onedrive_auth_client_id_changed_open_settings" ->
                    OneDriveAuthException(text, oauthError = "client_id_changed", requiresReauth = true)
                "data_onedrive_auth_one_drive_not_configured_before_download" ->
                    OneDriveAuthException(text, oauthError = "not_configured", requiresReauth = false)
                "data_onedrive_auth_one_drive_not_configured_requires_reauth" ->
                    OneDriveAuthException(text, oauthError = "not_configured", requiresReauth = true)
                "data_onedrive_auth_one_drive_not_signed_in_before_download" ->
                    OneDriveAuthException(text, oauthError = "not_signed_in", requiresReauth = true)
                "data_onedrive_auth_one_drive_session_expired_open_settings" ->
                    OneDriveAuthException(text, oauthError = "session_expired", requiresReauth = true)
                "data_onedrive_auth_token_expired_relogin" ->
                    OneDriveAuthException(text, oauthError = "invalid_grant", requiresReauth = true)
                "data_onedrive_file_auth_expired_open_settings" ->
                    OneDriveAuthException(text, oauthError = "session_expired", requiresReauth = true)
                // A Graph 401 whose text was made safe: the type keeps what the wording used to say.
                "data_onedrive_file_auth_failed_sign_in_again_unauthorized" ->
                    safeDownloadException(GraphUnauthorizedException(), text)
                // The fallback text of an expired session; the exception itself passes through typed.
                "data_onedrive_file_auth_failed_sign_in_again" ->
                    OneDriveAuthException(text, oauthError = "session_expired", requiresReauth = true)
                // Base-path validation failures localized into messages that point at Settings:
                // the typed path reason marks them as fixable there.
                "data_onedrive_graph_invalid_path_characters" ->
                    safeDownloadException(
                        InvalidOneDrivePathException(OneDrivePathError.INVALID_PATH_CHARACTERS),
                        text
                    )
                "data_onedrive_graph_empty_base_path" ->
                    safeDownloadException(
                        InvalidOneDrivePathException(OneDrivePathError.EMPTY_BASE_PATH),
                        text
                    )
                "data_onedrive_graph_path_traversal_segment" ->
                    safeDownloadException(
                        InvalidOneDrivePathException(OneDrivePathError.PATH_TRAVERSAL_SEGMENT),
                        text
                    )
                // Local-folder problems: typed as well, and routed to the folder picker instead of
                // the OneDrive card, so the OneDrive decision must answer "no" for them.
                "data_onedrive_file_local_folder_permission_revoked" ->
                    LocalMirrorPermissionRevokedException("folder", chinese)
                "data_onedrive_file_local_folder_not_readable" ->
                    LocalMirrorUnavailableException("/mirror", chinese)
                "data_onedrive_file_local_folder_attachment_missing" ->
                    LocalMirrorAttachmentMissingException("/mirror", chinese)
                else -> null
            }
        }

        assertEquals(
            "a OneDrive message containing one of the old keywords was added without a typed carrier",
            emptyList<String>(),
            messagesWithAKeyword.filter { carrier(it) == null }
        )
        messagesWithAKeyword.forEach { name ->
            val failure = carrier(name)!!
            val localFolderProblem = attachmentFailureIsLocalFolderProblem(failure)
            if (localFolderProblem) {
                assertFalse("$name is a folder problem", attachmentFailureNeedsOneDriveSettings(failure))
            } else {
                assertTrue("$name must still offer the way to Settings", attachmentFailureNeedsOneDriveSettings(failure))
            }
        }
    }
}
