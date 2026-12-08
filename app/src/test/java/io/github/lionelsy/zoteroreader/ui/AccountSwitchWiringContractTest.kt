package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level wiring test for the two paths that move the device to another Zotero account
 * (Key change, backup import), plus the backup export's optional progress read.
 *
 * [MainViewModel] cannot be built on the plain JVM (see `ClearAllDataFlowTest`), so the decisions
 * live in units that are tested directly — `ZoteroSyncRepositoryTest` (save refuses an unconfirmed
 * switch), `ConfigBackupImportStepTest` (import clears nothing unconfirmed),
 * `OAuthSessionLifecycleTest` (restored OneDrive session), `ZoteroAccountSwitchTest` (wording),
 * `ConfigBackupTest` (progress payload and the size limit), `ReadingProgressRestoreTest` (the
 * progress rules). What is left to pin is that the ViewModel and the settings screen call those
 * units the way the rules require, which is what this test reads out of the source.
 */
class AccountSwitchWiringContractTest {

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

    /**
     * Everything that points into the current library, or speaks for it: "clear all" drops all of
     * it, and so must an account switch, which deletes the same rows.
     */
    private val libraryPointers = listOf(
        "_pdfSession.value = null",
        "readerCoordinator.reset()",
        "lastReadAtWrites.cancel()",
        "_pdfSwitchProgress.value = null",
        "_failedPdfSwitchKeys.value = emptySet()",
        "_selectedItemKey.value = null",
        "_openNoteTarget.value = null",
        // The collection prefetch keeps downloading for rows that are about to be deleted, and its
        // progress card and summary would describe an account the user has left.
        "_prefetchState.value = null",
        "activePrefetchJob = null",
        // No failed sync attempt is replayed after the library was wiped.
        "lastRequestedFullSync = null"
    )

    // -------------------------------------------------------------------------
    // Key change
    // -------------------------------------------------------------------------

    @Test
    fun keyChange_resetsTheSelectionAndReaderSession_onTheConfirmedPathOnly_andBeforeTheRepositoryClears() {
        val viewModel = source("ui/MainViewModel.kt")

        // Verifying is step 1 and must stay free of every destructive effect.
        val verify = blockBetween(
            viewModel,
            "    fun validateAndSaveZoteroApiKey(rawApiKey: String) {",
            "    /**\n     * Step 2 of a Key change"
        )
        assertTrue(verify.contains("deps.zoteroSync.verifyApiKey(key)"))
        assertFalse(verify.contains("clearAllLibraryData"))
        assertFalse(verify.contains("resetSelectionAndReaderSession"))
        assertTrue("verifying stores a Key only without any consent", verify.contains("confirmedSwitchFromUserId = null"))

        // The confirmed save drops the pointers first, then lets the repository clear the library.
        val confirm = blockBetween(
            viewModel,
            "    fun confirmZoteroAccountSwitch() {",
            "    /**\n     * The user backed out of an account switch."
        )
        val reset = confirm.indexOf("resetSelectionAndReaderSession()")
        // …and the consent it sends is the account the dialog named, never a bare "yes".
        val save = confirm.indexOf("storeZoteroApiKey(")
        assertTrue(save >= 0)
        assertTrue(
            "the consent must name the account the dialog showed as being replaced",
            confirm.contains("confirmedSwitchFromUserId = pending.currentUserId")
        )
        assertFalse(confirm.contains("confirmedSwitchFromUserId = null"))
        assertTrue("the confirmed switch must reset the selection and reader session", reset >= 0)
        assertTrue("the reset must happen before the repository wipes the library", save > reset)

        // Cancelling only drops the pending Key: nothing is cleared, stored or reset.
        val cancel = blockBetween(
            viewModel,
            "    fun cancelZoteroAccountSwitch() {",
            "    fun syncLibrary(forceFullSync: Boolean = false) {"
        )
        assertTrue(cancel.contains("ZoteroKeyValidationUiState.Idle"))
        for (effect in listOf("resetSelectionAndReaderSession", "clearAll", "saveVerifiedApiKey", "clearAllCache")) {
            assertFalse("cancel must not $effect", cancel.contains(effect))
        }
    }

    // -------------------------------------------------------------------------
    // Backup import
    // -------------------------------------------------------------------------

    @Test
    fun import_step1HasNoSideEffects_andStep2ResetsBeforeTheLibraryIsCleared() {
        val viewModel = source("ui/MainViewModel.kt")

        val inspect = blockBetween(
            viewModel,
            "    suspend fun inspectConfigBackup(",
            "    /**\n     * Step 2 of an import"
        )
        for (effect in listOf(
            "clearAllLibraryData",
            "clearAllCache",
            "signOut",
            "resetSelectionAndReaderSession",
            "ConfigBackupManager.apply",
            "adoptRestoredSession",
            "readingProgressRestore"
        )) {
            assertFalse("decrypting and deciding must not $effect", inspect.contains(effect))
        }

        val apply = blockBetween(
            viewModel,
            "    suspend fun applyConfigBackup(",
            "    /** Why an import cannot start right now"
        )
        // The decision and its order live in the tested unit, not in the ViewModel. The whole plan
        // goes in, not just its payload: the plan carries the account the consent was given for.
        assertTrue(apply.contains("ConfigBackupImportStep("))
        assertTrue(apply.contains("step.apply(plan, confirmedAccountSwitch)"))
        assertFalse(apply.contains("step.apply(plan.payload,"))
        // The restored OneDrive session is adopted in the same call that writes it; the
        // cache-only refresh can never rebind the Client ID.
        assertTrue(apply.contains("deps.oneDriveAuth.adoptRestoredSession(write)"))
        assertFalse(apply.contains("refreshAccountStateFromPrefs"))
        // The progress restore is a side effect of the apply step, through the unit tested above.
        // The payload's section goes in with the account it belongs to; the union the unit
        // persists is also published to the two flows the sidebar renders.
        assertTrue(apply.contains("restoreReadingProgress = {"))
        assertTrue(apply.contains("application.readingProgressRestore.restore("))
        assertTrue(apply.contains("progress = plan.payload.progress"))
        assertTrue(apply.contains("backupUserId = plan.payload.zotero?.userId"))
        assertTrue(apply.contains("_collapsedCollectionKeys.value = collapsed"))
        assertTrue(apply.contains("_pinnedCollectionKeys.value = pinned"))

        val clear = blockBetween(
            viewModel,
            "    private suspend fun dropPreviousAccountLocalData() {",
            "    /**\n     * Drops every pointer into the current library"
        )
        val reset = clear.indexOf("resetSelectionAndReaderSession()")
        val wipe = clear.indexOf("libraryDao.clearAllLibraryData()")
        assertTrue(reset >= 0)
        assertTrue("the pointers must go before the rows do", wipe > reset)
        // The reader coordinator is documented for the main dispatcher only.
        assertTrue(clear.contains("withContext(Dispatchers.Main.immediate) { resetSelectionAndReaderSession() }"))
        // Staged imported progress describes the library that just went. Deleting it is best
        // effort; the account check on every use is the real guard.
        val discard = clear.indexOf("readingProgressRestore.discardPending()")
        assertTrue("an account switch must drop the staged import progress", discard >= 0)
        assertTrue("the staging belongs to the library that is being wiped", discard > wipe)
    }

    @Test
    fun theApplicationWiresTheAfterSyncPass_andDropsTheStagingWhenTheAccountChanges() {
        // Wiring inside the Application cannot run on the JVM. The callback contract itself is
        // tested in ZoteroSyncRepositoryTest; this only pins that production connects it to the
        // restore owner, and that the Key-change path also drops a staging of the old library.
        val application = source("ZoteroOdApp.kt")
        assertTrue(
            application.contains(
                "onSyncCompleted = { readingProgressRestore.restorePendingAfterSync() }"
            )
        )
        assertTrue(
            "the staging is private app state, so it belongs in filesDir, not a cache the OS may clear",
            application.contains(
                "pendingFile = File(filesDir, ReadingProgressRestore.PENDING_FILE_NAME)"
            )
        )
        val switch = blockBetween(
            application,
            "            onAccountSwitched = {",
            "            onInvalidateCachedFiles ="
        )
        assertTrue(
            "a Key change wipes the library the staging describes",
            switch.contains("readingProgressRestore.discardPending()")
        )
    }

    @Test
    fun anAccountSwitchDropsEveryLibraryPointerThatClearAllDrops() {
        val viewModel = source("ui/MainViewModel.kt")
        val reset = blockBetween(
            viewModel,
            "    private fun resetSelectionAndReaderSession() {",
            "    fun setShowAutoTags("
        )
        // The wipe itself moved out of the ViewModel (it runs in the application scope now, see
        // `ClearAllOwnershipContractTest`); what it still drops itself is the block up to the
        // function that reports the wipe's outcome.
        val clearAll = blockBetween(
            viewModel,
            "    fun clearAllCredentials() {",
            "    /** Turns the outcome of a wipe"
        )
        for (statement in libraryPointers) {
            assertTrue("an account switch must also drop: $statement", reset.contains(statement))
            assertTrue("clear-all must drop it too, so the two stay in step: $statement", clearAll.contains(statement))
        }
        // A switch has no writer stop of its own, so the prefetch job is cancelled where it stands
        // (clear-all cancels every writer first and only forgets the handle here).
        assertTrue(reset.contains("activePrefetchJob?.cancel()"))
        // The OneDrive browser hint belongs to the Microsoft sign-in, not to the Zotero library: a
        // Zotero account switch does not end that sign-in and must not drop it.
        assertFalse(reset.contains("_oneDriveAuthBrowserLabel"))
    }

    @Test
    fun anImportNeverStartsUnderAPendingKeyConfirmation() {
        val viewModel = source("ui/MainViewModel.kt")
        val blockReason = blockBetween(
            viewModel,
            "    private fun configImportBlockReason(): String? = when {",
            "    /**\n     * Drops the previous account's local library"
        )
        // The pending Key confirmation names the account it would replace; an import that changed
        // the configured account under that dialog would leave its text wrong.
        assertTrue(
            blockReason.contains(
                "_zoteroKeyValidation.value is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation"
            )
        )
    }

    // -------------------------------------------------------------------------
    // Settings surface
    // -------------------------------------------------------------------------

    @Test
    fun settings_neverPromisesTheLibrarySurvives_andOnlyTheConfirmationDialogConsents() {
        val settings = source("ui/settings/SettingsScreen.kt")
        assertFalse(settings.contains("不会被删除"))
        assertFalse(settings.contains("本地文库与 PDF 未被修改"))

        val card = blockBetween(
            settings,
            "private fun ConfigBackupCard(",
            "private fun defaultBackupFileName(): String {"
        )
        // …and it takes the place of the import dialog instead of stacking a second one on it.
        val confirmation = blockBetween(
            card,
            "val accountSwitch = pendingAccountSwitch",
            "mode?.takeIf { accountSwitch == null }?.let { currentMode ->"
        )
        assertTrue(confirmation.contains("ZoteroAccountSwitchDialog("))
        assertTrue(confirmation.contains("message = accountSwitch.accountSwitchConfirmation.orEmpty()"))
        assertTrue(confirmation.contains("applyImport(accountSwitch, confirmedAccountSwitch = true)"))
        // Without a switch nothing is asked and nothing needs consent.
        assertTrue(card.contains("applyImport(plan, confirmedAccountSwitch = false)"))
        assertEquals(
            "only the confirmation dialog may consent to an account switch",
            1,
            Regex("confirmedAccountSwitch = true").findAll(card).count()
        )

        // The Key confirmation is driven by the pending state and wired to both answers …
        assertTrue(
            settings.contains(
                "keyValidationState as? ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation"
            )
        )
        assertTrue(settings.contains("onConfirm = onConfirmZoteroAccountSwitch"))
        assertTrue(settings.contains("onCancel = onCancelZoteroAccountSwitch"))
        // …and the account it names as being replaced is the one captured with the question, so
        // the text cannot drift to another account while the dialog is open.
        val keyDialog = blockBetween(
            settings,
            "val pendingZoteroAccountSwitch =",
            "    // Offline privacy policy."
        )
        assertTrue(keyDialog.contains("pendingZoteroAccountSwitch.currentUserId"))
        assertFalse(
            "the dialog must not read the account from the live settings",
            keyDialog.contains("settings.zotero")
        )
    }

    @Test
    fun mainScreenWiresBothAnswersAndBothImportSteps() {
        val mainScreen = source("ui/MainScreen.kt")
        assertTrue(mainScreen.contains("onConfirmZoteroAccountSwitch = viewModel::confirmZoteroAccountSwitch"))
        assertTrue(mainScreen.contains("onCancelZoteroAccountSwitch = viewModel::cancelZoteroAccountSwitch"))
        assertTrue(mainScreen.contains("onInspectConfigBackup = viewModel::inspectConfigBackup"))
        assertTrue(mainScreen.contains("onApplyConfigBackup = viewModel::applyConfigBackup"))
    }

    // -------------------------------------------------------------------------
    // Backup export
    // -------------------------------------------------------------------------

    @Test
    fun exportReadsProgressOnIo_andFailsInsteadOfExportingWithoutIt() {
        val viewModel = source("ui/MainViewModel.kt")
        val export = blockBetween(
            viewModel,
            "    suspend fun exportConfigBackup(",
            "    /**\n     * Step 1 of an import"
        )
        assertTrue(
            "the progress read only happens for an export that asked for it",
            export.contains("val progress = if (includeReadingProgress) captureReadingProgress() else null")
        )
        assertTrue(export.contains("ConfigBackupManager.capture(deps.prefs, progress = progress)"))

        val read = blockBetween(
            viewModel,
            "    private suspend fun captureReadingProgress(",
            "    /**\n     * Step 1 of an import"
        )
        assertTrue("the rows are read off the main thread", read.contains("withContext(Dispatchers.IO)"))
        assertTrue(
            "a failed read fails the export instead of returning a backup without progress",
            read.contains("throw ConfigBackupException(")
        )
        assertTrue(read.contains("R.string.settings_backup_progress_read_failed"))
    }
}
