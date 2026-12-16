package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.ui.settings.LocalFolderPickerResult
import io.github.lionelsy.zoteroreader.ui.settings.LocalMirrorBannerSpec
import io.github.lionelsy.zoteroreader.ui.settings.LocalMirrorBannerTone
import io.github.lionelsy.zoteroreader.ui.settings.OneDriveSaveSubmission
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocus
import io.github.lionelsy.zoteroreader.ui.settings.localFolderRowTitle
import io.github.lionelsy.zoteroreader.ui.settings.localMirrorBanner
import io.github.lionelsy.zoteroreader.ui.settings.localMirrorRowStartsExpanded
import io.github.lionelsy.zoteroreader.ui.settings.planOneDriveConfigSave
import io.github.lionelsy.zoteroreader.ui.settings.resolveLocalFolderPickerResult
import io.github.lionelsy.zoteroreader.ui.settings.resolveOneDriveSaveSubmission
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Supplement to [LocalMirrorGrantPolicyTest]: no non-accessible probe result may ever become
 * "已连接", and the ViewModel may persist the picked path only when the typed decision says so.
 *
 * The old bug persisted the picker's URI before/without checking `takePersistableUriPermission`
 * and the real readability probe. These assertions cover all non-connected statuses plus the
 * probe -> guard -> decision -> persistence planning in `updateLocalMirrorPath`.
 *
 * The same pure seams own the OneDrive form's save feedback, the Settings folder row/banner and
 * the first-run picker hint, so the wiring that used to be read as source text is exercised here.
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
    // Production planning seams
    // ------------------------------------------------------------------

    @Test
    fun failedProbeNeverPersistsThePathOrEmitsConnected() {
        val trimmed = "content://picked/tree"
        val previous = "content://previous/tree"
        val rejectedStatuses = listOf(
            LocalMirrorStatus.SafPermissionRevoked("内部存储/Zotero"),
            LocalMirrorStatus.SafUnavailable("内部存储/Zotero"),
            LocalMirrorStatus.DirectUnreadable("/storage/emulated/0/Zotero"),
            LocalMirrorStatus.Checking,
            LocalMirrorStatus.Disabled
        )

        rejectedStatuses.forEach { status ->
            val outcome = decideLocalMirrorUpdate(trimmed, status, strings)
            val plan = planLocalMirrorUpdate(outcome, trimmed, previous)
            assertNull("a rejected probe must not persist a path", plan.persistedPath)
            assertNull("a rejected probe must not release the previous grant", plan.releasePreviousPath)
            val snackbar = plan.snackbar
            assertTrue(
                "$status must stay rejected, got $snackbar",
                snackbar is LocalMirrorUpdateSnackbar.Rejected
            )
            snackbar as LocalMirrorUpdateSnackbar.Rejected
            assertEquals((outcome as LocalMirrorUpdateOutcome.Rejected).message, snackbar.message)
            assertEquals(R.string.viewmodel_action_reselect_folder, snackbar.actionLabelRes)
            assertSame("the retained status explains the rejection", status, snackbar.status)
        }

        val disabled = planLocalMirrorUpdate(LocalMirrorUpdateOutcome.Disabled, trimmed, previous)
        assertEquals("", disabled.persistedPath)
        assertNull(disabled.releasePreviousPath)
        assertTrue(disabled.snackbar is LocalMirrorUpdateSnackbar.Disabled)
        assertNotEquals(
            "a disabled outcome must not claim connected",
            R.string.viewmodel_local_folder_connected,
            (disabled.snackbar as LocalMirrorUpdateSnackbar.Disabled).messageRes
        )

        val connectedOutcome = decideLocalMirrorUpdate(
            trimmed,
            LocalMirrorStatus.SafAccessible("内部存储/Zotero"),
            strings
        )
        val connected = planLocalMirrorUpdate(connectedOutcome, "  $trimmed  ", previous)
        assertEquals(
            "only the verified branch persists the trimmed path",
            trimmed,
            connected.persistedPath
        )
        assertEquals(
            "a changed SAF tree releases the old grant",
            previous,
            connected.releasePreviousPath
        )
        val connectedSnackbar = connected.snackbar
        assertTrue(connectedSnackbar is LocalMirrorUpdateSnackbar.Connected)
        assertEquals(
            "there is one connected snackbar description",
            R.string.viewmodel_local_folder_connected,
            (connectedSnackbar as LocalMirrorUpdateSnackbar.Connected).messageRes
        )

        val samePath = planLocalMirrorUpdate(connectedOutcome, trimmed, trimmed)
        assertNull("keeping the same SAF tree must not release its own grant", samePath.releasePreviousPath)
        val directPrevious = planLocalMirrorUpdate(
            connectedOutcome,
            trimmed,
            "/storage/emulated/0/Zotero"
        )
        assertNull(
            "only a SAF tree has a persisted grant to release",
            directPrevious.releasePreviousPath
        )

        val clear = planLocalMirrorClear(previous)
        assertEquals("", clear.persistedPath)
        assertEquals(previous, clear.releaseSafPath)
        assertEquals(R.string.viewmodel_local_folder_disabled, clear.snackbarRes)
        assertNull(planLocalMirrorClear("/storage/emulated/0/Zotero").releaseSafPath)
    }

    @Test
    fun probeAndStalePickGuardsRunBeforeThePersistenceDecision() = runBlocking {
        assertEquals(
            "a SAF tree path needs its persistable grant before probing",
            "content://picked/tree",
            localMirrorGrantToTake("  content://picked/tree  ")
        )
        assertNull(
            "a directly readable folder path has no SAF grant",
            localMirrorGrantToTake("/storage/emulated/0/Zotero")
        )
        assertNull(localMirrorGrantToTake("   "))

        val gate = LocalMirrorProbeGate()
        val updateId = gate.begin()
        val probed = mutableListOf<String>()
        val decided = probeLocalMirrorUpdate(
            gate = gate,
            updateId = updateId,
            requestedPath = " content://picked/tree ",
            previousPath = "content://old/tree",
            probeStatus = {
                probed += it
                LocalMirrorStatus.SafAccessible("内部存储/Zotero")
            },
            releaseSafGrant = { probed += "release:$it" },
            isClearing = { false },
            strings = strings
        )
        assertEquals(
            "the real readability probe runs before deciding",
            listOf("content://picked/tree"),
            probed
        )
        assertTrue(decided is LocalMirrorProbeOutcome.Decided)
        val plan = (decided as LocalMirrorProbeOutcome.Decided).plan
        assertEquals("content://picked/tree", plan.persistedPath)
        assertTrue(plan.snackbar is LocalMirrorUpdateSnackbar.Connected)

        // A newer pick while the probe runs supersedes it: the changed pick's grant is released
        // and no persistence decision is made.
        val supersedingGate = LocalMirrorProbeGate()
        val oldPick = supersedingGate.begin()
        val supersedingEvents = mutableListOf<String>()
        val superseded = probeLocalMirrorUpdate(
            gate = supersedingGate,
            updateId = oldPick,
            requestedPath = "content://picked/tree",
            previousPath = "content://old/tree",
            probeStatus = {
                supersedingEvents += "probe"
                supersedingGate.begin()
                LocalMirrorStatus.SafAccessible("内部存储/Zotero")
            },
            releaseSafGrant = { supersedingEvents += "release:$it" },
            isClearing = { true },
            strings = strings
        )
        assertEquals(LocalMirrorProbeOutcome.Superseded, superseded)
        assertEquals(
            "the stale guard wins over the clearing guard and still releases the changed pick's grant",
            listOf("probe", "release:content://picked/tree"),
            supersedingEvents
        )

        // A superseded re-pick of the already configured folder keeps its live grant.
        val sameFolderGate = LocalMirrorProbeGate()
        val sameFolderEvents = mutableListOf<String>()
        val sameFolderSuperseded = probeLocalMirrorUpdate(
            gate = sameFolderGate,
            updateId = sameFolderGate.begin(),
            requestedPath = "content://configured/tree",
            previousPath = " content://configured/tree ",
            probeStatus = {
                sameFolderEvents += "probe"
                sameFolderGate.begin()
                LocalMirrorStatus.SafAccessible("内部存储/Zotero")
            },
            releaseSafGrant = { sameFolderEvents += "release:$it" },
            isClearing = { false },
            strings = strings
        )
        assertEquals(LocalMirrorProbeOutcome.Superseded, sameFolderSuperseded)
        assertEquals(
            "re-picking the configured folder must not release its live grant when superseded",
            listOf("probe"),
            sameFolderEvents
        )

        // A probe that throws releases the changed pick's just-taken grant and persists nothing.
        val failingGate = LocalMirrorProbeGate()
        val failingEvents = mutableListOf<String>()
        val failure = runCatching {
            probeLocalMirrorUpdate(
                gate = failingGate,
                updateId = failingGate.begin(),
                requestedPath = "content://picked/tree",
                previousPath = "content://old/tree",
                probeStatus = {
                    failingEvents += "probe:$it"
                    throw IOException("probe failed")
                },
                releaseSafGrant = { failingEvents += "release:$it" },
                isClearing = { false },
                strings = strings
            )
        }.exceptionOrNull()
        assertTrue("the probe exception must still reach the caller", failure is IOException)
        assertEquals(
            "a probe failure must release the grant taken for the new SAF folder",
            listOf("probe:content://picked/tree", "release:content://picked/tree"),
            failingEvents
        )

        val directFailureGate = LocalMirrorProbeGate()
        val directFailureEvents = mutableListOf<String>()
        val directFailure = runCatching {
            probeLocalMirrorUpdate(
                gate = directFailureGate,
                updateId = directFailureGate.begin(),
                requestedPath = "/storage/emulated/0/Zotero",
                previousPath = "content://old/tree",
                probeStatus = {
                    directFailureEvents += "probe"
                    throw IOException("direct probe failed")
                },
                releaseSafGrant = { directFailureEvents += "release:$it" },
                isClearing = { false },
                strings = strings
            )
        }.exceptionOrNull()
        assertTrue(directFailure is IOException)
        assertEquals(
            "a failed direct-folder probe has no SAF grant to release",
            listOf("probe"),
            directFailureEvents
        )

        // A wipe during the probe releases the just-taken grant and never persists.
        val clearingGate = LocalMirrorProbeGate()
        val clearingPick = clearingGate.begin()
        val clearingEvents = mutableListOf<String>()
        val aborted = probeLocalMirrorUpdate(
            gate = clearingGate,
            updateId = clearingPick,
            requestedPath = "content://picked/tree",
            previousPath = "content://old/tree",
            probeStatus = {
                clearingEvents += "probe:$it"
                LocalMirrorStatus.SafAccessible("内部存储/Zotero")
            },
            releaseSafGrant = { clearingEvents += "release:$it" },
            isClearing = { true },
            strings = strings
        )
        assertEquals(LocalMirrorProbeOutcome.AbortedForClear, aborted)
        assertEquals(
            "the clearing guard releases the new grant instead of deciding",
            listOf(
                "probe:content://picked/tree",
                "release:content://picked/tree"
            ),
            clearingEvents
        )

        // A direct folder probes and decides the same way without any SAF grant.
        val directGate = LocalMirrorProbeGate()
        val directEvents = mutableListOf<String>()
        val direct = probeLocalMirrorUpdate(
            gate = directGate,
            updateId = directGate.begin(),
            requestedPath = "/storage/emulated/0/Zotero",
            previousPath = "",
            probeStatus = { directEvents += "probe"; LocalMirrorStatus.DirectAccessible(it) },
            releaseSafGrant = { directEvents += "release" },
            isClearing = { false },
            strings = strings
        )
        assertTrue(direct is LocalMirrorProbeOutcome.Decided)
        assertEquals(listOf("probe"), directEvents)
        assertEquals(
            "/storage/emulated/0/Zotero",
            (direct as LocalMirrorProbeOutcome.Decided).plan.persistedPath
        )

        assertEquals(LocalMirrorProbeDecision.Stale, gate.applyDecision(updateId - 1, clearing = true))
        assertEquals(LocalMirrorProbeDecision.AbortAndRelease, gate.applyDecision(updateId, clearing = true))
        assertEquals(LocalMirrorProbeDecision.Apply, gate.applyDecision(updateId, clearing = false))
    }

    @Test
    fun aRejectedNewSafFolderReleasesTheGrantJustTakenForIt() = runBlocking {
        listOf(
            LocalMirrorStatus.SafPermissionRevoked("内部存储/Zotero"),
            LocalMirrorStatus.SafUnavailable("内部存储/Zotero")
        ).forEach { status ->
            val gate = LocalMirrorProbeGate()
            val events = mutableListOf<String>()
            val outcome = probeLocalMirrorUpdate(
                gate = gate,
                updateId = gate.begin(),
                requestedPath = "  content://picked/tree  ",
                previousPath = "content://configured/tree",
                probeStatus = {
                    events += "probe:$it"
                    status
                },
                releaseSafGrant = { events += "release:$it" },
                isClearing = { false },
                strings = strings
            )
            assertTrue(
                "$status must still decide so the caller shows the rejection",
                outcome is LocalMirrorProbeOutcome.Decided
            )
            val plan = (outcome as LocalMirrorProbeOutcome.Decided).plan
            assertNull("a rejected new folder must not be persisted", plan.persistedPath)
            assertNull("the configured folder keeps its grant", plan.releasePreviousPath)
            assertTrue(
                "$status must stay rejected, got ${plan.snackbar}",
                plan.snackbar is LocalMirrorUpdateSnackbar.Rejected
            )
            assertEquals(
                "$status must release the grant taken for the rejected folder",
                listOf(
                    "probe:content://picked/tree",
                    "release:content://picked/tree"
                ),
                events
            )
        }
    }

    @Test
    fun rePickingTheConfiguredSafFolderRejectedKeepsItsGrant() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val releaseEvents = mutableListOf<String>()
        val outcome = probeLocalMirrorUpdate(
            gate = gate,
            updateId = gate.begin(),
            requestedPath = "content://configured/tree",
            previousPath = " content://configured/tree ",
            probeStatus = { LocalMirrorStatus.SafUnavailable("内部存储/Zotero") },
            releaseSafGrant = { releaseEvents += "release:$it" },
            isClearing = { false },
            strings = strings
        )
        assertTrue(outcome is LocalMirrorProbeOutcome.Decided)
        val plan = (outcome as LocalMirrorProbeOutcome.Decided).plan
        assertNull(plan.persistedPath)
        assertNull(plan.releasePreviousPath)
        assertTrue(plan.snackbar is LocalMirrorUpdateSnackbar.Rejected)
        assertEquals(
            "re-picking the configured folder must not release its live grant",
            emptyList<String>(),
            releaseEvents
        )
    }

    @Test
    fun aRejectedDirectFolderReleasesNoSafGrant() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val releaseEvents = mutableListOf<String>()
        val requested = "/storage/emulated/0/Zotero"
        val outcome = probeLocalMirrorUpdate(
            gate = gate,
            updateId = gate.begin(),
            requestedPath = requested,
            previousPath = "content://configured/tree",
            probeStatus = { LocalMirrorStatus.DirectUnreadable(requested) },
            releaseSafGrant = { releaseEvents += "release:$it" },
            isClearing = { false },
            strings = strings
        )
        assertTrue(outcome is LocalMirrorProbeOutcome.Decided)
        val plan = (outcome as LocalMirrorProbeOutcome.Decided).plan
        assertNull(plan.persistedPath)
        assertNull(plan.releasePreviousPath)
        assertTrue(plan.snackbar is LocalMirrorUpdateSnackbar.Rejected)
        assertEquals(
            "a rejected direct folder has no SAF grant to release",
            emptyList<String>(),
            releaseEvents
        )
    }

    @Test
    fun theRejectedGrantDecisionReleasesOnlyAChangedSafPick() {
        assertEquals(
            "a changed SAF pick gives its just-taken grant back",
            "content://picked/tree",
            rejectedSafGrantToRelease("  content://picked/tree  ", "content://configured/tree")
        )
        assertEquals(
            "the scheme check is case-insensitive like the take",
            "CONTENT://picked/tree",
            rejectedSafGrantToRelease("CONTENT://picked/tree", "")
        )
        assertEquals(
            "a configured direct path never covers the new SAF pick's grant",
            "content://picked/tree",
            rejectedSafGrantToRelease("content://picked/tree", "/storage/emulated/0/Zotero")
        )
        assertNull(
            "re-picking the configured folder keeps its live grant",
            rejectedSafGrantToRelease("content://configured/tree", " content://configured/tree ")
        )
        assertNull(
            "a direct folder holds no SAF grant",
            rejectedSafGrantToRelease("/storage/emulated/0/Zotero", "content://configured/tree")
        )
        assertNull(rejectedSafGrantToRelease("   ", "content://configured/tree"))
    }

    @Test
    fun savingOneDriveConfigAddsItsOwnConfigurationLineOnceAfterTheFolderHandOff() {
        val validGuid = "12345678-1234-1234-1234-123456789abc"
        val changed = planOneDriveConfigSave(
            clientId = validGuid,
            localMirrorPath = "  content://picked/tree  ",
            previousPath = "content://old/tree"
        )
        assertEquals(
            "a changed folder is handed to the validated path",
            "content://picked/tree",
            changed.folderHandOff
        )
        assertEquals(R.string.settings_onedrive_config_saved, changed.ownFeedbackRes)
        assertNotEquals(R.string.viewmodel_local_folder_connected, changed.ownFeedbackRes)

        val blankId = planOneDriveConfigSave(
            clientId = "   ",
            localMirrorPath = "content://picked/tree",
            previousPath = "content://old/tree"
        )
        assertEquals("content://picked/tree", blankId.folderHandOff)
        assertEquals(R.string.settings_onedrive_path_saved_needs_client_id, blankId.ownFeedbackRes)

        val unchanged = planOneDriveConfigSave(
            clientId = validGuid,
            localMirrorPath = "  content://same/tree ",
            previousPath = "content://same/tree"
        )
        assertNull("an unchanged folder must not be handed off again", unchanged.folderHandOff)
        assertEquals(
            "the save still emits its own single configuration line",
            R.string.settings_onedrive_config_saved,
            unchanged.ownFeedbackRes
        )

        assertEquals(
            OneDriveSaveSubmission.Save(validGuid, "Zotero/storage", "content://picked/tree"),
            resolveOneDriveSaveSubmission(
                clientIdInput = "  $validGuid  ",
                basePathInput = "  Zotero/storage  ",
                localMirrorPath = "content://picked/tree",
                requireClientId = false
            )
        )
        assertEquals(
            OneDriveSaveSubmission.ClientIdInvalid,
            resolveOneDriveSaveSubmission(
                "not-a-guid",
                "Zotero/storage",
                "content://picked/tree",
                requireClientId = true
            )
        )
        assertEquals(
            OneDriveSaveSubmission.ClientIdRequired,
            resolveOneDriveSaveSubmission(
                "   ",
                "Zotero/storage",
                "content://picked/tree",
                requireClientId = true
            )
        )
        assertEquals(
            "saving just the folder does not require a client id",
            OneDriveSaveSubmission.Save("", "Zotero/storage", "content://picked/tree"),
            resolveOneDriveSaveSubmission(
                "   ",
                " Zotero/storage ",
                "content://picked/tree",
                requireClientId = false
            )
        )
    }

    @Test
    fun statusProbeRequiresOsGrantAndDirectoryReadability() {
        val label = "内部存储/Zotero"
        val saf = "content://com.android.externalstorage.documents/tree/primary%3AZotero"
        assertEquals(LocalMirrorStatus.Disabled, classifyLocalMirrorStatus("   "))
        assertEquals(
            "an unparsable SAF URI must not be trusted",
            LocalMirrorStatus.SafPermissionRevoked(saf),
            classifyLocalMirrorStatus(saf, safUriParseOk = false)
        )
        assertEquals(
            "a SAF tree is connected only with a persisted read grant",
            LocalMirrorStatus.SafPermissionRevoked(label),
            classifyLocalMirrorStatus(
                mirrorPath = saf,
                safUriParseOk = true,
                safDisplayLabel = label,
                hasPersistedReadGrant = false,
                treeRootQueryable = true
            )
        )
        assertEquals(
            "a persisted grant is not enough without a queryable tree root",
            LocalMirrorStatus.SafUnavailable(label),
            classifyLocalMirrorStatus(
                mirrorPath = saf,
                safUriParseOk = true,
                safDisplayLabel = label,
                hasPersistedReadGrant = true,
                treeRootQueryable = false
            )
        )
        val safAccessible = classifyLocalMirrorStatus(
            mirrorPath = saf,
            safUriParseOk = true,
            safDisplayLabel = label,
            hasPersistedReadGrant = true,
            treeRootQueryable = true
        )
        assertEquals(LocalMirrorStatus.SafAccessible(label), safAccessible)
        assertTrue(safAccessible.isAccessible)

        val direct = "/storage/emulated/0/Zotero"
        assertEquals(
            "a direct folder must exist",
            LocalMirrorStatus.DirectUnreadable(direct),
            classifyLocalMirrorStatus(
                direct,
                directExists = false,
                directIsDirectory = true,
                directCanRead = true
            )
        )
        assertEquals(
            "a direct path must be a directory",
            LocalMirrorStatus.DirectUnreadable(direct),
            classifyLocalMirrorStatus(
                direct,
                directExists = true,
                directIsDirectory = false,
                directCanRead = true
            )
        )
        assertEquals(
            "a direct directory must be readable",
            LocalMirrorStatus.DirectUnreadable(direct),
            classifyLocalMirrorStatus(
                direct,
                directExists = true,
                directIsDirectory = true,
                directCanRead = false
            )
        )
        assertEquals(
            "a readable directory is connected",
            LocalMirrorStatus.DirectAccessible(direct),
            classifyLocalMirrorStatus(
                direct,
                directExists = true,
                directIsDirectory = true,
                directCanRead = true
            )
        )
        assertEquals(
            LocalMirrorStatus.DirectAccessible(direct),
            classifyLocalMirrorStatus(
                "  $direct  ",
                directExists = true,
                directIsDirectory = true,
                directCanRead = true
            )
        )
    }

    @Test
    fun settingsShowsTheRevokedGrantAsAWarningNotAsConnected() {
        val revoked = localMirrorBanner(LocalMirrorStatus.SafPermissionRevoked("内部存储/Zotero"))
            ?: error("a revoked grant must show a banner")
        assertEquals(R.string.settings_local_folder_permission_revoked, revoked.messageResId)
        assertEquals("内部存储/Zotero", revoked.formatArg)
        assertEquals(LocalMirrorBannerTone.WARNING, revoked.tone)
        assertNotEquals(R.string.settings_local_folder_authorized, revoked.messageResId)
        assertNotEquals(R.string.settings_local_folder_direct_accessible, revoked.messageResId)
        assertNotEquals(R.string.viewmodel_local_folder_connected, revoked.messageResId)

        val english = EnglishTestStrings()
        val chineseText = strings.format(revoked.messageResId, revoked.formatArg)
        val englishText = english.format(revoked.messageResId, revoked.formatArg)
        assertFalse("a revoked grant must not say 已连接", chineseText.contains("已连接"))
        assertFalse(
            "a revoked grant must not say connected",
            englishText.contains("connected", ignoreCase = true)
        )

        assertEquals(
            LocalMirrorBannerSpec(
                R.string.settings_local_folder_authorized,
                "内部存储/Zotero",
                LocalMirrorBannerTone.SUCCESS
            ),
            localMirrorBanner(LocalMirrorStatus.SafAccessible("内部存储/Zotero"))
        )
        assertEquals(
            LocalMirrorBannerSpec(
                R.string.settings_local_folder_unavailable,
                "内部存储/Zotero",
                LocalMirrorBannerTone.WARNING
            ),
            localMirrorBanner(LocalMirrorStatus.SafUnavailable("内部存储/Zotero"))
        )
        assertEquals(
            LocalMirrorBannerSpec(
                R.string.settings_local_folder_direct_accessible,
                "/storage/Zotero",
                LocalMirrorBannerTone.SUCCESS
            ),
            localMirrorBanner(LocalMirrorStatus.DirectAccessible("/storage/Zotero"))
        )
        assertEquals(
            LocalMirrorBannerSpec(
                R.string.settings_local_folder_direct_unreadable,
                "/storage/Zotero",
                LocalMirrorBannerTone.WARNING
            ),
            localMirrorBanner(LocalMirrorStatus.DirectUnreadable("/storage/Zotero"))
        )
        assertEquals(
            LocalMirrorBannerSpec(
                R.string.settings_local_folder_checking,
                null,
                LocalMirrorBannerTone.NEUTRAL
            ),
            localMirrorBanner(LocalMirrorStatus.Checking)
        )
        assertNull(localMirrorBanner(LocalMirrorStatus.Disabled))
    }

    // ------------------------------------------------------------------
    // The entry the in-app hints point at must be the one Settings shows
    // ------------------------------------------------------------------

    @Test
    fun cancelledFirstFolderPickPointsAtTheRowTheSettingsPageActuallyShows() {
        val english = EnglishTestStrings()
        val firstCancel = resolveLocalFolderPickerResult(
            treeUri = null,
            hasConfiguredPath = false,
            status = LocalMirrorStatus.Disabled
        )
        assertEquals(
            "a cancelled first pick must hint at the Settings card row",
            LocalFolderPickerResult.SetupHint(
                messageRes = R.string.viewmodel_local_folder_not_selected,
                focus = SettingsFocus.ONEDRIVE
            ),
            firstCancel
        )
        assertEquals(
            "without a configured folder the unreadable hint does not apply",
            firstCancel,
            resolveLocalFolderPickerResult(
                treeUri = null,
                hasConfiguredPath = false,
                status = LocalMirrorStatus.SafPermissionRevoked("内部存储/Zotero")
            )
        )

        // The hint wording leads to the row title Settings actually shows, in both languages.
        val chineseRowTitle = localFolderRowTitle("状态", strings)
        val chineseRowTitleBase = chineseRowTitle.substringBefore("·").trim()
        val chineseHint = strings[R.string.viewmodel_local_folder_not_selected]
        assertTrue(
            "the hint must name the Settings row title: $chineseHint vs $chineseRowTitle",
            chineseHint.contains(chineseRowTitleBase)
        )
        assertTrue("the hint must lead to the OneDrive card", chineseHint.contains("OneDrive"))

        val englishRowTitle = localFolderRowTitle("Status", english)
        val englishRowTitleBase = englishRowTitle.substringBefore("·").trim()
        val englishHint = english[R.string.viewmodel_local_folder_not_selected]
        assertTrue(
            "the English hint must name the Settings row title: $englishHint vs $englishRowTitle",
            englishHint.contains(englishRowTitleBase)
        )
        assertTrue(englishHint.contains("OneDrive"))

        // The row is collapsed while no folder is chosen, hence the hint says to expand it.
        assertFalse(localMirrorRowStartsExpanded(""))
        assertFalse(localMirrorRowStartsExpanded("   "))
        assertTrue(localMirrorRowStartsExpanded("content://picked/tree"))
        assertTrue(localMirrorRowStartsExpanded("/storage/emulated/0/Zotero"))

        // Re-selecting keeps the old configuration, or explains a broken one.
        listOf(
            LocalMirrorStatus.SafPermissionRevoked("内部存储/Zotero"),
            LocalMirrorStatus.SafUnavailable("内部存储/Zotero"),
            LocalMirrorStatus.DirectUnreadable("/storage/Zotero")
        ).forEach { status ->
            assertEquals(
                LocalFolderPickerResult.SetupHint(
                    R.string.viewmodel_local_folder_unreadable,
                    SettingsFocus.ONEDRIVE
                ),
                resolveLocalFolderPickerResult(
                    treeUri = null,
                    hasConfiguredPath = true,
                    status = status
                )
            )
        }
        assertEquals(
            LocalFolderPickerResult.Snackbar(R.string.viewmodel_local_folder_kept),
            resolveLocalFolderPickerResult(
                treeUri = null,
                hasConfiguredPath = true,
                status = LocalMirrorStatus.DirectAccessible("/storage/Zotero")
            )
        )
        assertEquals(
            LocalFolderPickerResult.ApplyPath("content://picked/tree"),
            resolveLocalFolderPickerResult(
                treeUri = "content://picked/tree",
                hasConfiguredPath = false,
                status = LocalMirrorStatus.Disabled
            )
        )

        // No user-facing entry may point at the non-existent "高级选项" row.
        listOf(strings, english).forEach { copy ->
            assertFalse(copy[R.string.viewmodel_local_folder_not_selected].contains("高级选项"))
            assertFalse(localFolderRowTitle("状态", copy).contains("高级选项"))
        }
    }
}
