package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Supplement to [LocalMirrorGrantPolicyTest]: no non-accessible probe result may ever become
 * "已连接", and the ViewModel may persist the picked path only inside the `Connected` branch.
 *
 * The old bug persisted the picker's URI before/without checking `takePersistableUriPermission`
 * and the real readability probe. These assertions cover all non-connected statuses plus the
 * order of probe -> decision -> persistence in `updateLocalMirrorPath`.
 *
 * The same two sources own the OneDrive form's save feedback. `SettingsScreen` is Compose and
 * `MainViewModel` needs an Application and its dependency graph, so the snackbar sequence a save
 * produces can only be observed on a device. What is pinned here instead is the split: the screen
 * only forwards the values, the save hands a changed folder to the validated probe and always emits
 * its own configuration line afterwards. Which sentence that line uses is behavior-tested in
 * `OneDriveSaveFeedbackTest`; a changed folder's probe reports its own outcome in addition, so such
 * a save shows two lines — the probe's and this one.
 */
class LocalMirrorConnectionTruthRegressionTest {

    private val strings = ResourceFileAppStrings()

    private fun expectedRejectionMessage(status: LocalMirrorStatus): String = when (status) {
        is LocalMirrorStatus.SafPermissionRevoked ->
            strings.format(R.string.data_onedrive_file_mirror_grant_missing, status.displayLabel)
        is LocalMirrorStatus.SafUnavailable ->
            strings.format(R.string.data_onedrive_file_mirror_unavailable, status.displayLabel)
        is LocalMirrorStatus.DirectUnreadable ->
            strings.format(R.string.data_onedrive_file_mirror_direct_unreadable, status.path)
        LocalMirrorStatus.Checking -> strings[R.string.data_onedrive_file_mirror_checking]
        LocalMirrorStatus.Disabled -> strings[R.string.data_onedrive_file_mirror_disabled]
        else -> error("not a rejection status: $status")
    }

    private fun rejection(status: LocalMirrorStatus): LocalMirrorUpdateOutcome.Rejected {
        val outcome = decideLocalMirrorUpdate("content://picked/tree", status, strings)
        assertTrue("$status must be rejected, got $outcome", outcome is LocalMirrorUpdateOutcome.Rejected)
        return outcome as LocalMirrorUpdateOutcome.Rejected
    }

    @Test
    fun everyNonAccessibleStatusIsRejectedAndNeverSaysConnected() {
        val statuses = listOf(
            LocalMirrorStatus.SafPermissionRevoked("内部存储/Zotero"),
            LocalMirrorStatus.SafUnavailable("内部存储/Zotero"),
            LocalMirrorStatus.DirectUnreadable("/storage/emulated/0/Zotero"),
            LocalMirrorStatus.Checking,
            LocalMirrorStatus.Disabled
        )

        statuses.forEach { status ->
            val rejected = rejection(status)
            assertEquals(
                "$status must carry its own recoverable explanation",
                expectedRejectionMessage(status),
                rejected.message
            )
            assertSame("the reason must be preserved for the UI", status, rejected.status)
        }
    }

    @Test
    fun aFailedSafGrantIsRejectedEvenWhenThePathLooksValid() {
        val rejected = rejection(LocalMirrorStatus.SafPermissionRevoked("内部存储/Zotero"))

        assertEquals(
            strings.format(
                R.string.data_onedrive_file_mirror_grant_missing,
                "内部存储/Zotero"
            ),
            rejected.message
        )
    }

    @Test
    fun aGrantWhoseTreeRootIsNotQueryableIsRejectedInsteadOfConnected() {
        val rejected = rejection(LocalMirrorStatus.SafUnavailable("内部存储/Zotero"))

        assertEquals(
            strings.format(
                R.string.data_onedrive_file_mirror_unavailable,
                "内部存储/Zotero"
            ),
            rejected.message
        )
    }

    @Test
    fun anUnreadableDirectDirectoryIsRejectedEvenWhenItExistsOnDisk() {
        val rejected = rejection(
            LocalMirrorStatus.DirectUnreadable("/storage/emulated/0/Zotero/storage")
        )

        assertEquals(
            strings.format(
                R.string.data_onedrive_file_mirror_direct_unreadable,
                "/storage/emulated/0/Zotero/storage"
            ),
            rejected.message
        )
    }

    @Test
    fun probeInFlightIsRejectedInsteadOfOptimisticallyConnecting() {
        val rejected = rejection(LocalMirrorStatus.Checking)
        assertEquals(strings[R.string.data_onedrive_file_mirror_checking], rejected.message)
    }

    @Test
    fun clearingThePathIsDisabledRegardlessOfAnyProbedStatus() {
        assertEquals(
            LocalMirrorUpdateOutcome.Disabled,
            decideLocalMirrorUpdate("   ", LocalMirrorStatus.SafAccessible("内部存储/Zotero"), strings)
        )
    }

    @Test
    fun onlyAProbedReadableStatusCarriesTheConnectedOutcome() {
        val saf = decideLocalMirrorUpdate(
            "content://picked/tree",
            LocalMirrorStatus.SafAccessible("内部存储/Zotero"),
            strings
        )
        assertTrue(saf is LocalMirrorUpdateOutcome.Connected)
        assertEquals("内部存储/Zotero", (saf as LocalMirrorUpdateOutcome.Connected).displayLabel)

        val direct = decideLocalMirrorUpdate(
            "/storage/emulated/0/Zotero",
            LocalMirrorStatus.DirectAccessible("/storage/emulated/0/Zotero"),
            strings
        )
        assertTrue(direct is LocalMirrorUpdateOutcome.Connected)
        assertEquals("/storage/emulated/0/Zotero", (direct as LocalMirrorUpdateOutcome.Connected).displayLabel)
    }

    // ------------------------------------------------------------------
    // Production wiring
    // ------------------------------------------------------------------

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(source: String, startMarker: String, endMarker: String): String {
        val start = source.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = source.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return source.substring(start, end)
    }

    /** Strips comments so a commented-out emit cannot satisfy a code-presence check. */
    private fun sourceCodeOnly(source: String): String =
        source
            .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("//[^\n]*"), "")

    @Test
    fun failedProbeNeverPersistsThePathOrEmitsConnected() {
        val viewModel = source("ui/MainViewModel.kt")
        val update = blockBetween(
            viewModel,
            "    fun updateLocalMirrorPath(mirrorPathOrTreeUri: String) {",
            "    fun buildOneDriveSignInIntent("
        )

        val connected = update.indexOf("is LocalMirrorUpdateOutcome.Connected ->")
        val rejected = update.indexOf("is LocalMirrorUpdateOutcome.Rejected ->")
        val disabled = update.indexOf("LocalMirrorUpdateOutcome.Disabled ->")
        assertTrue(connected >= 0 && rejected > connected && disabled > rejected)

        val connectedBlock = update.substring(connected, rejected)
        val rejectedBlock = update.substring(rejected, disabled)

        assertTrue(
            "only the verified branch may persist the new path",
            connectedBlock.contains("deps.prefs.localStorageMirrorPath = trimmed")
        )
        assertTrue(
            "only the verified branch may claim 已连接",
            connectedBlock.contains("deps.strings[R.string.viewmodel_local_folder_connected]")
        )
        assertFalse(
            "a rejected probe must keep the previous path",
            rejectedBlock.contains("localStorageMirrorPath =")
        )
        assertEquals(
            "there must be exactly one connected snackbar in this flow",
            1,
            Regex("R\\.string\\.viewmodel_local_folder_connected").findAll(update).count()
        )
    }

    @Test
    fun probeAndStalePickGuardsRunBeforeThePersistenceDecision() {
        val viewModel = source("ui/MainViewModel.kt")
        val update = blockBetween(
            viewModel,
            "    fun updateLocalMirrorPath(mirrorPathOrTreeUri: String) {",
            "    fun buildOneDriveSignInIntent("
        )

        val takeGrant = update.indexOf("takePersistableUriPermission(")
        val probe = update.indexOf("OneDriveFileManager.checkLocalMirrorStatus(application, trimmed, deps.strings)")
        val staleGuard = update.indexOf("if (localFolderProbe.get() != updateId) return@launch")
        // The clearing state is the application's since the wipe moved out of the ViewModel
        // (`ClearAllOwnershipContractTest`); the guard itself is unchanged.
        val clearingGuard = update.indexOf("if (isClearingAllData.value) {")
        val decision = update.indexOf("decideLocalMirrorUpdate(trimmed, status, deps.strings)")

        assertTrue("the SAF grant must be attempted before probing", takeGrant >= 0)
        assertTrue("the real readability probe must run before deciding", probe > takeGrant)
        assertTrue("a newer pick must invalidate this probe", staleGuard > probe && staleGuard < decision)
        assertTrue("a data wipe must invalidate this probe", clearingGuard > staleGuard && clearingGuard < decision)
        assertTrue("the pure decision comes last", decision > clearingGuard)
    }

    @Test
    fun savingOneDriveConfigAddsItsOwnConfigurationLineOnceAfterTheFolderHandOff() {
        val viewModel = source("ui/MainViewModel.kt")
        val save = blockBetween(
            viewModel,
            "    fun saveOneDriveConfig(clientId: String, basePath: String, localMirrorPath: String) {",
            "    /**\n     * Applies a user-selected local folder."
        )

        val folderChanged = save.indexOf("if (trimmedMirror != deps.prefs.localStorageMirrorPath) {")
        val handOff = save.indexOf("updateLocalMirrorPath(trimmedMirror)")
        val feedback = save.indexOf("emitSnackbar(deps.strings[oneDriveConfigSavedMessage(clientId.isBlank())])")
        assertTrue("a changed folder is detected before the hand-off", folderChanged >= 0)
        assertTrue("a changed folder still goes through the validated path", handOff > folderChanged)
        assertTrue("the configuration line follows the folder hand-off", feedback > handOff)

        // Only real code counts: a commented-out emit must not satisfy the check. A changed folder's
        // probe line belongs to updateLocalMirrorPath and is not repeated here.
        val code = sourceCodeOnly(save)
        assertEquals(
            "the save emits exactly one line of its own",
            1,
            Regex("emitSnackbar\\(").findAll(code).count()
        )
        assertTrue(code.contains("oneDriveConfigSavedMessage(clientId.isBlank())"))
        assertFalse(
            "the folder probe's line belongs to updateLocalMirrorPath",
            code.contains("viewmodel_local_folder_connected")
        )

        val settings = source("ui/settings/SettingsScreen.kt")
        val saveOnClick = blockBetween(
            settings,
            "    val saveOneDriveConfig: (Boolean) -> Unit = { requireClientId ->",
            "    val submitOneDriveSignIn: () -> Unit = {"
        )
        assertTrue(
            "the screen only forwards the save to the ViewModel",
            saveOnClick.contains("onSaveOneDriveConfig(trimmedId, basePathInput.trim(), localMirrorPath)")
        )
        assertFalse(
            "the screen must not add a second success line of its own",
            saveOnClick.contains("onCopyFeedback")
        )
    }

    @Test
    fun statusProbeRequiresOsGrantAndDirectoryReadability() {
        val manager = source("data/onedrive/OneDriveFileManager.kt")
        val probe = blockBetween(
            manager,
            "        fun checkLocalMirrorStatus(",
            "        fun formatSafTreeLabel("
        )

        assertTrue(
            "SAF connectedness must come from the persisted grant, not the returned URI",
            probe.contains("persistedUriPermissions.any")
        )
        assertTrue(probe.contains("it.isReadPermission"))
        assertTrue(
            "a persisted grant is not enough: the tree root must actually be queryable",
            probe.contains("buildDocumentUriUsingTree") && probe.contains("contentResolver.query(")
        )
        assertTrue(
            "a direct folder must exist, be a directory and be readable",
            probe.contains("dir.exists() && dir.isDirectory && dir.canRead()")
        )
    }

    @Test
    fun settingsShowsTheRevokedGrantAsAWarningNotAsConnected() {
        val settings = source("ui/settings/SettingsScreen.kt")
        val revoked = blockBetween(
            settings,
            "is LocalMirrorStatus.SafPermissionRevoked ->",
            "is LocalMirrorStatus.DirectAccessible ->"
        )

        assertTrue(
            "a revoked grant must be described as a permission failure",
            revoked.contains("R.string.settings_local_folder_permission_revoked")
        )
        assertFalse(
            "a revoked grant must not reuse the connected/authorized copy",
            revoked.contains("R.string.settings_local_folder_authorized") ||
                revoked.contains("R.string.settings_local_folder_direct_accessible")
        )
        assertFalse("a revoked grant must not say 已连接", revoked.contains("已连接"))
    }

    // ------------------------------------------------------------------
    // The entry the in-app hints point at must be the one Settings shows
    // ------------------------------------------------------------------

    @Test
    fun cancelledFirstFolderPickPointsAtTheRowTheSettingsPageActuallyShows() {
        val mainScreen = source("ui/MainScreen.kt")
        val settings = source("ui/settings/SettingsScreen.kt")

        // The picker callback's "nothing chosen yet" branch.
        val picker = blockBetween(
            mainScreen,
            "val localFolderPicker = rememberLauncherForActivityResult(",
            "val pickLocalFolder: () -> Unit = {"
        )
        val rowTitle = "本地文件夹 PDF（可选）"
        val hint = "还没有选择本地文件夹；可在设置 → OneDrive 卡片展开「$rowTitle」后重新选择"
        assertTrue(
            "the hint must lead to the Settings card and its row",
            picker.contains("message = strings[R.string.viewmodel_local_folder_not_selected]")
        )
        assertEquals(
            "the hint wording must keep leading to the Settings card and its row",
            hint,
            strings[R.string.viewmodel_local_folder_not_selected]
        )
        assertTrue(picker.contains("focus = SettingsFocus.ONEDRIVE"))

        // That row exists under exactly that name: the title of the collapsible row in the OneDrive
        // card, in front of its status suffix. The row text is a string resource now, so the
        // wording is checked against the resource value and the source must still bind the badge.
        assertTrue(
            "Settings must show a row titled \"$rowTitle\"",
            settings.contains("R.string.settings_local_folder_row_title") &&
                settings.contains("localFolderPdfStatus.badge") &&
                // The title is a template; the badge fills its only placeholder.
                strings.format(R.string.settings_local_folder_row_title, "状态").startsWith("$rowTitle·")
        )
        // …and it is collapsed while no folder is chosen, which is why the hint says 展开.
        assertTrue(
            settings.contains(
                "var advancedMirrorExpanded by remember { mutableStateOf(settings.localStorageMirrorPath.isNotBlank()) }"
            )
        )

        // Nothing under the app's sources may send the user to an entry that does not exist.
        val stale = File("src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                file.readLines().withIndex().filter { "高级选项" in it.value }.map { "${file.name}:${it.index + 1}" }
            }
            .toList()
        assertEquals("no source may name the non-existent「高级选项」entry: $stale", emptyList<String>(), stale)
    }
}
