package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Source-level wiring test for the ownership of the "clear all data" wipe (quality backlog
 * `lifecycle-2`).
 *
 * The bug, in two parts: the wipe ran in `viewModelScope`, so an Activity that went away (back
 * press on Android 11 and below, "don't keep activities", a process death) cancelled it between
 * two steps and left "credentials gone, library still there" behind with nobody told; and the
 * Zotero user id was deleted *before* the library, so in exactly that leftover state a Key of
 * another account could be saved without the account-switch guard ever firing.
 *
 * The behaviour is in `sync/ClearAllDataController.kt` and is tested in `ClearAllDataControllerTest`
 * and `ClearAllWipeOrderTest`. `MainViewModel` cannot be built on the plain JVM (see
 * `ClearAllDataFlowTest`), so what is pinned here by reading the source is that the ViewModel hands
 * the wipe to the application-scoped owner and keeps no wipe of its own.
 */
class ClearAllOwnershipContractTest {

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

    @Test
    fun theWipeIsOwnedByTheApplication_notByTheViewModelThatAskedForIt() {
        val viewModel = source("ui/MainViewModel.kt")
        val clear = blockBetween(
            viewModel,
            "    fun clearAllCredentials() {",
            "    /** Turns the outcome of a wipe"
        )

        assertFalse(
            "a wipe in viewModelScope dies with the Activity that asked for it",
            clear.contains("viewModelScope.launch")
        )
        assertTrue(
            "the ViewModel must hand the wipe to the application-scoped owner",
            clear.contains("application.clearAllData.start(")
        )
        assertTrue(
            "the ViewModel's own contribution is stopping its writers before anything is wiped",
            clear.contains("application.clearAllData.start(stopWriters = ::stopViewModelWritersForWipe)") &&
                viewModel.contains("clearableWriters.stopAll { attachmentKey ->")
        )
        assertTrue(
            "the clearing state must be the application's, so a ViewModel recreated mid-wipe is locked too",
            viewModel.contains("val isClearingAllData: StateFlow<Boolean> = application.clearAllData.isRunning")
        )
        assertFalse(
            "the ViewModel must not keep a clearing flag of its own that could disagree with the wipe",
            viewModel.contains("_isClearingAllData.compareAndSet") ||
                viewModel.contains("_isClearingAllData.value = false")
        )
        assertFalse(
            "the credential wipe must live in one place, the one the start-up resume also runs",
            viewModel.contains("deps.prefs.clearAllSecrets()")
        )
        assertTrue(
            "a result nobody has shown yet (a resumed wipe, or one that outlived its ViewModel) must be reported",
            viewModel.contains("application.clearAllData.takeUnreportedOutcome()")
        )
    }

    @Test
    fun aRefusedStartLeavesTheScreenAndTheSignInAsTheyWere() {
        val viewModel = source("ui/MainViewModel.kt")
        val clear = blockBetween(
            viewModel,
            "    fun clearAllCredentials() {",
            "    /** Turns the outcome of a wipe"
        )

        val asked = clear.indexOf("application.clearAllData.start(stopWriters = ::stopViewModelWritersForWipe)")
        val refused = clear.indexOf("if (started == ClearAllStart.PENDING_FLAG_NOT_SAVED) {")
        assertTrue("the owner is asked first", asked >= 0 && refused > asked)
        assertTrue(
            "a refusal is only reported, then the function ends",
            clear.contains("emitSnackbar(deps.strings[R.string.viewmodel_clear_start_refused])\n            return")
        )
        // Everything a user can see happens after the owner has said yes. Before, a note that
        // could not be written still closed the reader, cleared the selection and cancelled a
        // sign-in that was in flight, and then wiped nothing.
        for (effect in listOf(
            "clearEpoch.incrementAndGet()",
            "endOneDriveSignInPending()",
            "application.cancelOAuthCallbacks()",
            "_pdfSession.value = null",
            "readerCoordinator.reset()",
            "_selectedItemKey.value = null"
        )) {
            val position = clear.indexOf(effect)
            assertTrue("$effect must follow the refusal", position > refused)
        }
    }

    @Test
    fun theLibraryAndCacheAreGoneBeforeTheZoteroAccountIdentifierIs() {
        val controller = source("sync/ClearAllDataController.kt")
        val wipe = blockBetween(
            controller,
            "internal suspend fun runClearAllWipe(",
            "interface ClearAllPendingMarker"
        )

        val order = listOf(
            "targets.releaseFolderGrants()",
            "targets.clearPdfCache()",
            "targets.clearLibrary()",
            "targets.signOutOneDrive()",
            "targets.clearCredentials()"
        )
        val positions = order.map { step ->
            val index = wipe.indexOf(step)
            if (index < 0) fail("the wipe must contain $step")
            index
        }
        assertTrue(
            "expected ${order.joinToString(" -> ")}, got positions $positions",
            positions.zipWithNext().all { (earlier, later) -> earlier < later }
        )
        assertTrue(
            "credentials (which carry the Zotero user id) must only be cleared once the library is gone",
            wipe.contains("if (libraryCleared) {")
        )
        assertTrue(
            "every step is idempotent, so an interrupted wipe is simply run again from the start",
            wipe.contains("ClearAllAbort.WRITERS") &&
                wipe.contains("ClearAllAbort.SYNC") &&
                wipe.contains("ClearAllAbort.OAUTH_CALLBACKS")
        )
    }

    @Test
    fun thePendingFlagIsOnDiskBeforeAnythingIsTouched_andTheNextLaunchResumesIt() {
        val controller = source("sync/ClearAllDataController.kt")

        val mark = controller.indexOf("if (!pending.mark()) return ClearAllStart.PENDING_FLAG_NOT_SAVED")
        val running = controller.indexOf("_isRunning.value = true")
        val launch = controller.indexOf("val job = scope.launch(start = CoroutineStart.LAZY)")
        assertTrue("the flag must be written before the wipe starts", mark >= 0)
        assertTrue("the flag comes first", mark < running && running < launch)
        assertTrue(
            "a flag that could not be written must refuse the wipe rather than run it unprotected",
            controller.contains("ClearAllStart.PENDING_FLAG_NOT_SAVED")
        )
        assertTrue(
            "a process that finds the flag set finishes the wipe before anything else",
            controller.contains("if (pending.isSet) resume()")
        )
        assertTrue(
            "the flag must be written synchronously: apply() only queues the write",
            controller.contains(".commit()")
        )
        // The flag is only cleared where a wipe has run to its end; a coroutine cancelled with the
        // process must leave it.
        val finish = controller.indexOf("private fun finish(outcome: ClearAllWipeOutcome) {")
        val interrupted = controller.indexOf("private fun onInterrupted(cause: Throwable?) {")
        assertTrue("finish and onInterrupted must both exist", finish >= 0 && interrupted > finish)
        assertTrue(
            "finishing clears the flag",
            controller.substring(finish, interrupted).contains("pending.clear()")
        )
        assertFalse(
            "an interrupted wipe must keep the flag",
            controller.substring(interrupted, minOf(controller.length, interrupted + 700))
                .contains("pending.clear()")
        )

        val application = source("ZoteroOdApp.kt")
        val onCreate = blockBetween(application, "    override fun onCreate() {", "    private val applicationScope")
        assertTrue(
            "the controller must exist from the first line of the process, not when someone asks",
            onCreate.contains("\n        clearAllData\n")
        )
        assertTrue(
            "the wipe must run in the application scope",
            application.contains("ClearAllDataController(") && application.contains("scope = applicationScope")
        )
    }
}
