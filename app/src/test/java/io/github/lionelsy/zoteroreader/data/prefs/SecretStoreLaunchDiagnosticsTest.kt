package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences.PendingWipe
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences.StoreInitFailure
import io.github.lionelsy.zoteroreader.domain.AppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What Settings says about a launch that could not open the encrypted store: it is built each
 * time it is read, because whether the container on disk can still be read, and whether a later
 * launch is told to destroy it, both change while the app runs.
 *
 * [AppPreferences] is built here the way `initStores` builds it, around the store it hands to a
 * launch that stays off the disk. What a real launch decides is covered on a device.
 */
class SecretStoreLaunchDiagnosticsTest {

    private val strings = ResourceFileAppStrings()

    /** A launch that stayed off the disk, over a disk container that a sign-out may still destroy. */
    private class Launch(
        appStrings: AppStrings,
        pendingWipe: PendingWipe?,
        errorType: String?,
        unfinished: ContainerDestruction
    ) {
        /** Whether the next destruction gets rid of the master key; it did not when the launch tried. */
        var keyDeletionSucceeds = unfinished.secretsGone
        val prefs = AppPreferences(
            secretStore = ResilientSecretStore(
                delegate = InMemorySecretStore(appStrings),
                deleteDiskContainer = {
                    ContainerDestruction(filesGone = true, keyDeleted = keyDeletionSucceeds)
                },
                unfinishedDestruction = unfinished
            ),
            generalStore = InMemoryGeneralPrefsStore(),
            initFailure = StoreInitFailure(pendingWipe = pendingWipe, errorType = errorType)
        )
    }

    private fun aContainerThatCanBeRead(record: WipeRecord = WipeRecord.SETTLED) =
        ContainerDestruction(filesGone = false, keyDeleted = false, record = record)

    private fun aContainerThatIsGone(record: WipeRecord = WipeRecord.SETTLED) =
        ContainerDestruction(filesGone = true, keyDeleted = true, record = record)

    private fun stayedOffForAWipe(appStrings: AppStrings, note: Int) =
        appStrings.format(R.string.settings_secret_pending_wipe_failed, appStrings[note])

    @Test
    fun aLaunchThatCouldNotDestroyTheContainer_saysWhyItIsMemoryOnly_andThatTheNextLaunchRetries() {
        val launch = Launch(
            strings,
            PendingWipe.CONTAINER_STILL_READABLE,
            errorType = null,
            unfinished = aContainerThatCanBeRead()
        )

        assertEquals(stayedOffForAWipe(strings, R.string.settings_secret_container_delete_failed_note), launch.prefs.secureStorageError)
        assertFalse(launch.prefs.isSecureStorageAvailable)
        assertTrue(launch.prefs.savedSecretsMaySurviveWipe)
    }

    @Test
    fun aLaunchWhoseRecordTheDiskRefused_doesNotPromiseThatTheNextLaunchRetries() {
        val launch = Launch(
            strings,
            PendingWipe.CONTAINER_STILL_READABLE,
            errorType = null,
            unfinished = aContainerThatCanBeRead(WipeRecord.UNRECORDED)
        )

        assertEquals(
            stayedOffForAWipe(strings, R.string.settings_secret_container_delete_failed_unrecorded_note),
            launch.prefs.secureStorageError
        )
        assertFalse(launch.prefs.wipeRetryIsRecorded)
    }

    @Test
    fun aLaunchWhoseContainerIsGoneButWhoseRecordStayed_saysWhyItIsStillMemoryOnly() {
        val launch = Launch(
            strings,
            PendingWipe.RECORD_STUCK,
            errorType = null,
            unfinished = aContainerThatIsGone(WipeRecord.STALE)
        )

        assertEquals(strings[R.string.settings_secret_pending_wipe_record_stuck], launch.prefs.secureStorageError)
        assertFalse("nothing can be read back", launch.prefs.savedSecretsMaySurviveWipe)
        assertFalse(launch.prefs.isSecureStorageAvailable)
    }

    @Test
    fun aLaunchTheKeystoreKeptOut_saysSoWithWhatBecameOfTheContainer() {
        fun launchThat(unfinished: ContainerDestruction) =
            Launch(strings, pendingWipe = null, errorType = "KeystoreException", unfinished = unfinished).prefs.secureStorageError

        assertEquals(
            strings.format(
                R.string.settings_secret_unavailable_init,
                "KeystoreException",
                strings[R.string.settings_secret_container_deleted_note]
            ),
            launchThat(aContainerThatIsGone())
        )
        assertEquals(
            strings.format(
                R.string.settings_secret_unavailable_init,
                "KeystoreException",
                strings[R.string.settings_secret_container_delete_failed_note]
            ),
            launchThat(aContainerThatCanBeRead())
        )
        assertEquals(
            strings.format(
                R.string.settings_secret_unavailable_init,
                "KeystoreException",
                strings[R.string.settings_secret_container_delete_failed_unrecorded_note]
            ),
            launchThat(aContainerThatCanBeRead(WipeRecord.UNRECORDED))
        )
    }

    @Test
    fun whatALaunchSaysFollowsASignOutThatDestroysTheContainer() {
        val launch = Launch(
            strings,
            PendingWipe.CONTAINER_STILL_READABLE,
            errorType = null,
            unfinished = aContainerThatCanBeRead()
        )
        launch.keyDeletionSucceeds = true

        assertEquals(
            "the session on that container is the one being signed out of, and the Zotero Key next to it is lost",
            CredentialRemoval.SAVED_CREDENTIALS_CLEARED,
            launch.prefs.signOutOneDriveSession()
        )

        assertEquals(
            "nothing is left to retry",
            stayedOffForAWipe(strings, R.string.settings_secret_container_deleted_note),
            launch.prefs.secureStorageError
        )
        assertFalse(launch.prefs.savedSecretsMaySurviveWipe)
    }

    @Test
    fun aLaunchWhoseContainerIsAlreadyGone_reportsASignOutThatCostNothing() {
        // No session is left on the disk, so this launch had nothing to lose; the record alone is
        // what keeps it off the disk.
        val launch = Launch(
            strings,
            PendingWipe.RECORD_STUCK,
            errorType = null,
            unfinished = aContainerThatIsGone(WipeRecord.STALE)
        )

        assertEquals(CredentialRemoval.NOTHING_PERSISTED, launch.prefs.signOutOneDriveSession())
    }

    @Test
    fun theLaunchTextsAreWordedInEnglishToo() {
        val english = EnglishTestStrings()
        val launchOverAContainer = Launch(
            english,
            PendingWipe.CONTAINER_STILL_READABLE,
            errorType = null,
            unfinished = aContainerThatCanBeRead()
        )
        val launchWithAStuckRecord = Launch(
            english,
            PendingWipe.RECORD_STUCK,
            errorType = null,
            unfinished = aContainerThatIsGone(WipeRecord.STALE)
        )

        assertEquals(
            stayedOffForAWipe(english, R.string.settings_secret_container_delete_failed_note),
            launchOverAContainer.prefs.secureStorageError
        )
        assertEquals(english[R.string.settings_secret_pending_wipe_record_stuck], launchWithAStuckRecord.prefs.secureStorageError)
    }
}
