package io.github.lionelsy.zoteroreader.sync

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.SecretWipeResult
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearIncompleteException
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the order of the "clear all data" wipe (quality backlog `lifecycle-2`, second
 * half).
 *
 * The bug: the credentials, which carry the Zotero user id, were cleared *before* the library.
 * The user id is what makes saving a Key of another account ask for confirmation and drop the old
 * library, so in the leftover state of an interrupted wipe (or after a failed "clear library"
 * step) a Key of account B could be saved into a device that still held the library of account A,
 * without either happening: two accounts in one library.
 *
 * [runClearAllWipe] takes its steps as calls, so the order is asserted on the real function; the
 * credentials are the real [AppPreferences], which is what carries the user id. Room is not
 * available on the JVM test classpath, so "the library is cleared" is a recorded call.
 */
class ClearAllWipeOrderTest {

    private val strings = ResourceFileAppStrings()

    /** What each step does besides recording that it ran. */
    private class Steps(
        val stopWriters: suspend () -> Unit = {},
        val stopTransfers: suspend () -> Unit = {},
        val joinSync: suspend () -> Unit = {},
        val awaitOAuthCallbacks: suspend () -> Unit = {},
        val releaseFolderGrants: suspend () -> Unit = {},
        val clearPdfCache: suspend () -> Int = { 0 },
        val clearLibrary: suspend () -> Unit = {},
        val signOutOneDrive: suspend () -> Unit = {},
        val clearCredentials: suspend () -> SecretWipeResult = { SecretWipeResult.Success }
    )

    /** What a run left behind: the steps that ran, in order, and the failures that were recorded. */
    private class Run {
        val calls = mutableListOf<String>()
        val nonFatals = mutableListOf<String>()
    }

    private val everything = listOf(
        "stopWriters",
        "stopTransfers",
        "joinSync",
        "awaitOAuthCallbacks",
        "releaseFolderGrants",
        "clearPdfCache",
        "clearLibrary",
        "signOutOneDrive",
        "clearCredentials"
    )

    private suspend fun wipe(steps: Steps, run: Run = Run()): Pair<ClearAllWipeOutcome, Run> {
        val calls = run.calls
        val targets = ClearAllWipeTargets(
            stopTransfers = {
                calls += "stopTransfers"
                steps.stopTransfers()
            },
            joinSync = {
                calls += "joinSync"
                steps.joinSync()
            },
            awaitOAuthCallbacks = {
                calls += "awaitOAuthCallbacks"
                steps.awaitOAuthCallbacks()
            },
            releaseFolderGrants = {
                calls += "releaseFolderGrants"
                steps.releaseFolderGrants()
            },
            clearPdfCache = {
                calls += "clearPdfCache"
                steps.clearPdfCache()
            },
            clearLibrary = {
                calls += "clearLibrary"
                steps.clearLibrary()
            },
            signOutOneDrive = {
                calls += "signOutOneDrive"
                steps.signOutOneDrive()
            },
            clearCredentials = {
                calls += "clearCredentials"
                steps.clearCredentials()
            }
        )
        val outcome = runClearAllWipe(
            targets = targets,
            stopWriters = {
                calls += "stopWriters"
                steps.stopWriters()
            },
            strings = strings,
            recordNonFatal = { tag, _ -> run.nonFatals += tag }
        )
        return outcome to run
    }

    @Test
    fun writersAndSyncStopFirst_thenFolderCacheAndLibrary_andOnlyThenTheSignOutAndTheCredentials() = runTest {
        val (outcome, run) = wipe(Steps(clearPdfCache = { 3 }))

        assertEquals(everything, run.calls)
        assertEquals(ClearAllWipeOutcome(clearedFiles = 3), outcome)
        assertTrue(outcome.isComplete)
        assertTrue(run.nonFatals.isEmpty())
    }

    @Test
    fun theZoteroUserIdIsStillThereWhileTheLibraryIsCleared_andGoneAfterwards() = runTest {
        val prefs = AppPreferences.createForTesting(strings = strings)
        prefs.zoteroApiKey = "KEY-OF-ACCOUNT-A"
        prefs.zoteroUserId = "ACCOUNT-A"
        var userIdSeenWhileTheLibraryWasCleared: String? = "never read"

        val (outcome, _) = wipe(
            Steps(
                clearLibrary = { userIdSeenWhileTheLibraryWasCleared = prefs.zoteroUserId },
                clearCredentials = { prefs.clearAllSecrets() }
            )
        )

        assertEquals(
            "the account switch guard must still be armed while the old rows are deleted",
            "ACCOUNT-A",
            userIdSeenWhileTheLibraryWasCleared
        )
        assertNull("the user id goes with the credentials, after the library", prefs.zoteroUserId)
        assertNull(prefs.zoteroApiKey)
        assertTrue(outcome.isComplete)
    }

    @Test
    fun aLibraryThatCannotBeClearedKeepsTheCredentials_soAnotherAccountIsStillRecognisedAsASwitch() = runTest {
        val prefs = AppPreferences.createForTesting(strings = strings)
        prefs.zoteroApiKey = "KEY-OF-ACCOUNT-A"
        prefs.zoteroUserId = "ACCOUNT-A"

        val (outcome, run) = wipe(
            Steps(
                clearLibrary = { throw IllegalStateException("database disk image is malformed") },
                clearCredentials = { prefs.clearAllSecrets() }
            )
        )

        assertEquals(
            "neither the sign-out nor the credential wipe is reached",
            everything.take(7),
            run.calls
        )
        assertEquals("ACCOUNT-A", prefs.zoteroUserId)
        assertEquals("KEY-OF-ACCOUNT-A", prefs.zoteroApiKey)
        assertFalse(outcome.isComplete)
        assertEquals(listOf(strings[R.string.viewmodel_clear_step_clear_library]), outcome.failedSteps)
        assertNull(outcome.credentialFailure)
        assertEquals(listOf("clear_all_clear_library"), run.nonFatals)
    }

    @Test
    fun aCredentialWipeThatReportsAFailureIsNamedInTheOutcome() = runTest {
        val (named, _) = wipe(
            Steps(
                clearCredentials = {
                    SecretWipeResult(memoryCleared = false, diskCleared = false, failure = "keystore unavailable")
                }
            )
        )
        assertEquals("keystore unavailable", named.credentialFailure)
        assertFalse(named.isComplete)

        val (unnamed, _) = wipe(
            Steps(clearCredentials = { SecretWipeResult(memoryCleared = false, diskCleared = false) })
        )
        assertEquals(
            "a failure without a description still has to be said",
            strings[R.string.viewmodel_clear_credentials_may_remain],
            unnamed.credentialFailure
        )
        assertFalse(unnamed.isComplete)
    }

    @Test
    fun aStepThatThrowsIsReported_andTheStepsAfterItStillRun() = runTest {
        val (outcome, run) = wipe(
            Steps(releaseFolderGrants = { throw IllegalStateException("DocumentsProvider is gone") })
        )

        assertEquals(everything, run.calls)
        assertFalse(outcome.isComplete)
        assertEquals(
            listOf(strings[R.string.viewmodel_clear_step_release_folder_grant]),
            outcome.failedSteps
        )
        assertEquals(listOf("clear_all_saf_permissions"), run.nonFatals)
    }

    @Test
    fun writersThatCannotBeStoppedAbortTheWipeBeforeAnythingIsTouched() = runTest {
        val (outcome, run) = wipe(Steps(stopWriters = { throw IllegalStateException("join failed") }))

        assertEquals(listOf("stopWriters"), run.calls)
        assertEquals(ClearAllAbort.WRITERS, outcome.aborted)
        assertFalse(outcome.isComplete)
        assertEquals(listOf("clear_all_stop_writers"), run.nonFatals)
    }

    @Test
    fun writersStopBeforeTransfers_andTransfersStopBeforeSyncAndAnyWipeWork() = runTest {
        val (outcome, run) = wipe(Steps())
        assertEquals(everything, run.calls)
        assertTrue(outcome.isComplete)
    }

    @Test
    fun transfersThatCannotBeStoppedAbortTheWipeBeforeAnySyncOrDataIsTouched() = runTest {
        val (outcome, run) = wipe(Steps(stopTransfers = { throw IllegalStateException("transfer join failed") }))
        assertEquals(listOf("stopWriters", "stopTransfers"), run.calls)
        assertEquals(ClearAllAbort.TRANSFERS, outcome.aborted)
        assertFalse(outcome.isComplete)
        assertEquals(listOf("clear_all_stop_transfers"), run.nonFatals)
    }

    @Test
    fun aSyncOrACallbackThatCannotBeStoppedAbortsTheWipeToo() = runTest {
        val (sync, syncRun) = wipe(Steps(joinSync = { throw IllegalStateException("sync join failed") }))
        assertEquals(listOf("stopWriters", "stopTransfers", "joinSync"), syncRun.calls)
        assertEquals(ClearAllAbort.SYNC, sync.aborted)

        val (oauth, oauthRun) = wipe(
            Steps(awaitOAuthCallbacks = { throw IllegalStateException("still exchanging") })
        )
        assertEquals(listOf("stopWriters", "stopTransfers", "joinSync", "awaitOAuthCallbacks"), oauthRun.calls)
        assertEquals(ClearAllAbort.OAUTH_CALLBACKS, oauth.aborted)
    }

    @Test
    fun cancellationStopsTheWipe_andIsNotReportedAsAFailedStep() = runTest {
        val killed = CancellationException("process killed")
        val run = Run()
        val thrown = try {
            wipe(Steps(clearPdfCache = { throw killed }), run)
            null
        } catch (e: CancellationException) {
            e
        }

        assertSame(killed, thrown)
        assertEquals(
            "nothing runs after the wipe is cancelled",
            everything.take(6),
            run.calls
        )
        assertTrue("a cancelled wipe is not a failed one", run.nonFatals.isEmpty())
    }

    @Test
    fun incompletePdfCacheClearIsReportedAsFailedStep_andLibraryCredentialsStillClear() = runTest {
        val (outcome, run) = wipe(
            Steps(clearPdfCache = { throw PdfCacheClearIncompleteException(PdfCacheClearReport(failedDeletionCount = 1)) })
        )

        assertEquals(everything, run.calls)
        assertEquals(listOf(strings[R.string.viewmodel_clear_step_clear_pdf_cache]), outcome.failedSteps)
        assertEquals(0, outcome.clearedFiles)
        assertFalse(outcome.isComplete)
        assertTrue("clear_all_clear_pdf_cache" in run.nonFatals)
    }
}
