package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.ProviderException
import javax.crypto.AEADBadTagException

/**
 * Runtime behaviour of the resilient secret store: a possibly transient failure must never destroy
 * the container or switch the process to memory-only; a confirmed-corrupt one still does; a
 * credential the user deleted is gone from the disk afterwards, or the store has given up on the
 * disk and the result says whether the old credentials may still come back.
 */
class SecretStoreTransientFailureTest {

    private val strings = ResourceFileAppStrings()

    private val accessToken = "onedrive_access_token"
    private val refreshToken = "onedrive_refresh_token"
    private val accountEmail = "onedrive_account_email"
    private val accountDisplayName = "onedrive_account_display_name"

    /**
     * Stands in for the encrypted disk store. [failure] makes every call throw until cleared; the
     * flags refuse one kind of call each, the way a disk that is running out of space does.
     */
    private class FlakyDiskStore(override val strings: AppStrings) : SecretStore {
        override val isHardwareBackedPersistent: Boolean = true
        val disk = HashMap<String, String>()
        val diskLongs = HashMap<String, Long>()
        /** Keys taken through the ordinary removal, which only queues the change. */
        val queuedRemovals = mutableListOf<String>()
        /** Keys taken through the write-through removal, which waits for the disk. */
        val writtenThroughRemovals = mutableListOf<String>()
        var failure: (() -> Throwable)? = null
        /** Writes are refused; reads and removals still work. */
        var refusesWrites = false
        /** Ordinary removals are refused; they can only be parked. */
        var refusesQueuedRemovals = false
        /** Every other call works; only the write-through of a removal reports failure. */
        var refusesCredentialCommits = false
        var calls = 0
            private set
        private var failuresLeft = 0
        private var nextError: (() -> Throwable)? = null

        fun failNextCalls(count: Int, error: () -> Throwable) {
            failuresLeft = count
            nextError = error
        }

        private fun maybeFail() {
            calls++
            if (failuresLeft > 0) {
                failuresLeft--
                throw nextError!!()
            }
            failure?.let { throw it() }
        }

        override fun getString(key: String): String? { maybeFail(); return disk[key] }
        override fun putString(key: String, value: String?) {
            maybeFail()
            if (refusesWrites) throw IOException("No space left on device")
            if (value == null) disk.remove(key) else disk[key] = value
        }
        override fun getLong(key: String, defaultValue: Long): Long { maybeFail(); return diskLongs[key] ?: defaultValue }
        override fun putLong(key: String, value: Long) {
            maybeFail()
            if (refusesWrites) throw IOException("No space left on device")
            diskLongs[key] = value
        }
        override fun removeKeys(vararg keys: String) {
            maybeFail()
            if (refusesQueuedRemovals) throw ProviderException("keystore daemon restarted")
            keys.forEach {
                queuedRemovals += it
                disk.remove(it)
                diskLongs.remove(it)
            }
        }

        /** Stands in for a `commit()` that reports failure while every other call still works. */
        override fun removeCredentials(vararg keys: String): CredentialRemoval {
            maybeFail()
            if (refusesCredentialCommits) throw IOException("EncryptedSharedPreferences removal commit returned false")
            keys.forEach {
                writtenThroughRemovals += it
                disk.remove(it)
                diskLongs.remove(it)
            }
            return CredentialRemoval.PERSISTED
        }

        override fun clearAll() { maybeFail(); disk.clear(); diskLongs.clear() }
    }

    private class Harness(
        strings: AppStrings,
        /** Whether destroying the container gets rid of its master key. */
        keyDeletionSucceeds: Boolean = true,
        /** Whether it also gets rid of the files. */
        fileDeletionSucceeds: Boolean = keyDeletionSucceeds,
        /** A launch that fell back to memory while an encrypted container may still be on disk. */
        detachedContainer: Boolean = false,
        /** What the regular preferences say about the record that has the next launch retry. */
        var record: WipeRecord = WipeRecord.SETTLED,
        generalStore: GeneralPrefsStore = InMemoryGeneralPrefsStore(),
        /** The real record-keeping around the destruction, as production wires it. */
        wipe: PendingContainerWipe? = null
    ) {
        val disk = FlakyDiskStore(strings)
        var deleteAttempts = 0
        var keyDeletionSucceeds = keyDeletionSucceeds

        /** The destruction itself blows up, before anyone can tell what it achieved. */
        var deleterThrows = false
        private val destroy: () -> ContainerDestruction = {
            deleteAttempts++
            if (deleterThrows) throw IOException("deleteSharedPreferences failed")
            // Stands in for removing the container's master key: nothing written on it can be
            // decrypted afterwards. `this.` matters: the bare name is the constructor parameter,
            // frozen at launch.
            if (this.keyDeletionSucceeds) {
                disk.disk.clear()
                disk.diskLongs.clear()
            }
            ContainerDestruction(
                filesGone = this.keyDeletionSucceeds && fileDeletionSucceeds,
                keyDeleted = this.keyDeletionSucceeds,
                record = record
            )
        }
        val store = ResilientSecretStore(
            delegate = if (detachedContainer) InMemorySecretStore(strings) else disk,
            deleteDiskContainer = wipe?.let { { it.recorded(destroy) } } ?: destroy,
            // What the launch that fell back to memory left behind: a container that can still be read.
            unfinishedDestruction = if (detachedContainer) ContainerDestruction(filesGone = false, keyDeleted = false) else null
        )
        val prefs = AppPreferences.createForTesting(
            secretStore = store,
            generalStore = generalStore,
            strings = strings
        )
    }

    private fun transientFailure(): Throwable = ProviderException("keystore daemon restarted")

    private fun forcedWipeMessage(appStrings: AppStrings = strings): String =
        appStrings.format(R.string.settings_secret_removal_forced_wipe, "ProviderException")

    private fun retryPromisedNote(appStrings: AppStrings = strings): String =
        appStrings[R.string.settings_secret_container_destroy_failed_retry]

    private fun noRetryPromisedNote(appStrings: AppStrings = strings): String =
        appStrings[R.string.settings_secret_container_destroy_failed_unrecorded]

    private fun commitRefusedMessage(appStrings: AppStrings = strings): String =
        appStrings.format(R.string.settings_secret_removal_forced_wipe, "IOException")

    @Test
    fun aSingleTransientFailureDoesNotDestroyTheContainerAndLaterAccessWorks() {
        val h = Harness(strings)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.failNextCalls(1, ::transientFailure)

        assertEquals("the immediate retry reads the saved key", "SAVED-KEY", h.prefs.zoteroApiKey)

        assertEquals("no container deletion", 0, h.deleteAttempts)
        assertTrue(h.prefs.isSecureStorageAvailable)
        assertNull(h.prefs.secureStorageError)
        h.prefs.oneDriveRefreshToken = "REFRESH"
        assertEquals("REFRESH", h.disk.disk["onedrive_refresh_token"])
        assertEquals("SAVED-KEY", h.prefs.zoteroApiKey)
    }

    @Test
    fun aLongTransientOutageNeverDestroysAndRecoversWithDataIntact() {
        val h = Harness(strings)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.failure = ::transientFailure

        repeat(50) { assertNull(h.prefs.zoteroApiKey) }

        assertEquals("repeated transient failures never add up to a deletion", 0, h.deleteAttempts)
        assertTrue("the disk container is still the active store", h.prefs.isSecureStorageAvailable)
        assertTrue(
            h.prefs.secureStorageError.orEmpty().contains(
                strings.format(R.string.settings_secret_temporarily_unavailable, "ProviderException")
            )
        )
        assertFalse(
            "temporarily unavailable is not the memory-only message",
            h.prefs.secureStorageError.orEmpty().contains(
                strings.format(R.string.settings_secret_runtime_fallback, "ProviderException")
            )
        )

        h.disk.failure = null
        assertEquals("SAVED-KEY", h.prefs.zoteroApiKey)
        assertNull("the status clears once the store answers", h.prefs.secureStorageError)
        assertEquals("SAVED-KEY", h.disk.disk["zotero_api_key"])
    }

    @Test
    fun aWriteDuringAnOutageIsReadBackAndWrittenToDiskAfterRecovery() {
        val h = Harness(strings)
        h.disk.disk["zotero_api_key"] = "OLD-KEY"
        h.disk.failure = ::transientFailure

        h.prefs.zoteroApiKey = "NEW-KEY"
        h.prefs.oneDriveTokenExpiresAt = 99L

        assertEquals("same process sees the new value, not the stale disk one", "NEW-KEY", h.prefs.zoteroApiKey)
        assertEquals(99L, h.prefs.oneDriveTokenExpiresAt)
        assertEquals("OLD-KEY", h.disk.disk["zotero_api_key"])
        assertEquals(0, h.deleteAttempts)

        h.disk.failure = null
        assertEquals("NEW-KEY", h.prefs.zoteroApiKey)

        assertEquals("NEW-KEY", h.disk.disk["zotero_api_key"])
        assertEquals(99L, h.disk.diskLongs["onedrive_token_expires_at"])
        assertNull(h.prefs.secureStorageError)
    }

    @Test
    fun aNextWriteAlsoFlushesEarlierParkedWrites() {
        val h = Harness(strings)
        h.disk.failure = ::transientFailure
        h.prefs.zoteroApiKey = "PARKED"
        h.disk.failure = null

        h.prefs.oneDriveAccessToken = "TOKEN"

        assertEquals("PARKED", h.disk.disk["zotero_api_key"])
        assertEquals("TOKEN", h.disk.disk["onedrive_access_token"])
    }

    @Test
    fun confirmedCorruptionStillDegradesAndDestroysTheContainer() {
        val h = Harness(strings)
        h.disk.failure = { SecurityException("Could not decrypt", AEADBadTagException("tag")) }

        assertNull(h.prefs.zoteroApiKey)

        assertEquals(1, h.deleteAttempts)
        assertFalse(h.prefs.isSecureStorageAvailable)
        assertTrue(
            h.prefs.secureStorageError.orEmpty()
                .contains(strings.format(R.string.settings_secret_runtime_fallback, "SecurityException"))
        )
        h.prefs.zoteroApiKey = "MEMORY-ONLY"
        assertEquals("MEMORY-ONLY", h.prefs.zoteroApiKey)
        assertTrue("nothing reaches the disk container afterwards", h.disk.disk.isEmpty())
    }

    @Test
    fun valuesParkedBeforeCorruptionAreKeptInMemory() {
        val h = Harness(strings)
        h.disk.failure = ::transientFailure
        h.prefs.zoteroApiKey = "PARKED"
        h.disk.failure = { AEADBadTagException("now corrupt") }

        assertEquals("PARKED", h.prefs.zoteroApiKey)
        assertEquals(1, h.deleteAttempts)
        assertFalse(h.prefs.isSecureStorageAvailable)
    }

    @Test
    fun signingOutWritesTheFourCredentialsThroughAndLeavesTheBookkeepingOrdinary() {
        val h = Harness(strings)
        h.disk.disk[accessToken] = "ACCESS"
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.disk[accountEmail] = "user@example.com"
        h.disk.disk[accountDisplayName] = "User"
        h.disk.diskLongs["onedrive_token_expires_at"] = 99L

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.PERSISTED, removal)
        assertEquals(
            "tokens and account identity are what must not come back",
            setOf(accessToken, refreshToken, accountEmail, accountDisplayName),
            h.disk.writtenThroughRemovals.toSet()
        )
        assertTrue(
            "expiry and sign-in bookkeeping may be lost with the process",
            h.disk.queuedRemovals.containsAll(
                listOf(
                    "onedrive_token_expires_at",
                    "onedrive_sign_in_attempt_at",
                    "onedrive_pkce_verifier",
                    "onedrive_oauth_state",
                    "onedrive_oauth_state_created_at"
                )
            )
        )
        assertEquals(0, h.deleteAttempts)
        assertTrue(h.prefs.isSecureStorageAvailable)
    }

    @Test
    fun aSessionTheAppEndsOnItsOwnRemovesNothingForGood() {
        // A dead or replaced token is not worth the Zotero Key, so the app's own ways of ending a
        // session take the ordinary removal, even on a healthy disk.
        val h = Harness(strings)
        h.disk.disk[accessToken] = "ACCESS"
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"

        h.prefs.clearOneDriveSession()

        assertTrue(h.disk.writtenThroughRemovals.isEmpty())
        assertNull(h.prefs.oneDriveAccessToken)
        assertNull(h.prefs.oneDriveRefreshToken)
        assertEquals("SAVED-KEY", h.disk.disk["zotero_api_key"])
        assertEquals(0, h.deleteAttempts)
        assertTrue(h.prefs.isSecureStorageAvailable)
    }

    @Test
    fun aTokenSignedOutDuringAnOutageIsNotThereForTheNextLaunch() {
        // A removal kept in this process only used to die with it, and the next launch read the
        // token again: signed out on screen, signed in after a restart.
        val h = Harness(strings)
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.failure = ::transientFailure

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_CLEARED, removal)
        assertNull(h.prefs.oneDriveRefreshToken)
        assertEquals("the container is destroyed at once, not when the user clears all data", 1, h.deleteAttempts)
        assertFalse("nothing is persisted any more in this process", h.prefs.isSecureStorageAvailable)
        assertTrue(h.prefs.secureStorageError.orEmpty().contains(forcedWipeMessage()))

        // What a later process finds when it opens the container, the Keystore being healthy again.
        h.disk.failure = null
        val nextLaunch = ResilientSecretStore(h.disk)
        assertNull("the signed-out token must not come back", nextLaunch.getString(refreshToken))
        assertNull("the container is gone as a whole, the Zotero Key with it", nextLaunch.getString("zotero_api_key"))
    }

    @Test
    fun aRemovalTheDiskReportsAsNotCommittedEndsInTheContainerBeingDestroyed() {
        // The failure a real EncryptedSharedPreferences can actually raise at this point: every
        // other call works, only the commit of the removal reports that it did not reach the disk.
        val h = Harness(strings)
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.refusesCredentialCommits = true

        val removal = h.store.removeCredentials(refreshToken)

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_CLEARED, removal)
        assertEquals(1, h.deleteAttempts)
        assertFalse("the disk could not be trusted with the removal", h.disk.disk.containsKey(refreshToken))
        assertTrue(h.prefs.secureStorageError.orEmpty().contains(commitRefusedMessage()))
    }

    @Test
    fun aRemovalThatFailsBecauseTheContainerIsCorruptIsStillAStoreThatGaveUp() {
        // The removal itself is what found the corruption. The store gave up on the disk all the
        // same, and the result must say so instead of pretending the removal was saved.
        val h = Harness(strings)
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.failure = { SecurityException("Could not decrypt value.") }

        val removal = h.store.removeCredentials(refreshToken)

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_CLEARED, removal)
        assertEquals(1, h.deleteAttempts)
        assertFalse(h.store.isHardwareBackedPersistent)
    }

    @Test
    fun aCredentialRemovalIsRetriedOnceBeforeTheContainerIsDestroyed() {
        // Two failures in a row: one more retry than that would reach the disk and spare the
        // container, which is exactly what this must not do.
        val h = Harness(strings)
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.failNextCalls(2, ::transientFailure)

        val removal = h.store.removeCredentials(refreshToken)

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_CLEARED, removal)
        assertEquals(1, h.deleteAttempts)
    }

    @Test
    fun aSingleFailureIsRetriedAndReachesTheDiskWithoutAnyHarm() {
        val h = Harness(strings)
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.failNextCalls(1, ::transientFailure)

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.PERSISTED, removal)
        assertEquals(0, h.deleteAttempts)
        assertTrue(h.prefs.isSecureStorageAvailable)
        assertFalse("the immediate retry reached the disk", h.disk.disk.containsKey(refreshToken))
        assertNull(h.prefs.secureStorageError)
    }

    @Test
    fun aCredentialRemovalDoesNotQueueBehindAWriteTheDiskRefuses() {
        // The replay of parked operations stops at the first one the disk refuses. A removal put
        // at the end of that queue would not even be tried, and the container would go for a
        // removal the disk was perfectly able to take.
        val h = Harness(strings)
        h.disk.disk[accessToken] = "ACCESS"
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.refusesWrites = true
        h.prefs.zoteroApiKey = "NEW-KEY"
        assertEquals("the write is parked, not on disk", "SAVED-KEY", h.disk.disk["zotero_api_key"])

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.PERSISTED, removal)
        assertEquals(0, h.deleteAttempts)
        assertTrue(h.prefs.isSecureStorageAvailable)
        assertFalse("the removal went straight to the disk", h.disk.disk.containsKey(accessToken))

        h.disk.refusesWrites = false
        assertEquals("the parked write is still replayed", "NEW-KEY", h.prefs.zoteroApiKey)
        assertEquals("NEW-KEY", h.disk.disk["zotero_api_key"])
    }

    @Test
    fun aParkedValueOfARemovedCredentialIsNotReplayedAfterwards() {
        // A token saved during an outage is only parked. Signing out afterwards voids it: replayed
        // later, it would put the signed-out token back on the disk.
        val h = Harness(strings)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.failure = ::transientFailure
        h.prefs.oneDriveAccessToken = "PARKED-TOKEN"
        h.disk.failure = null

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.PERSISTED, removal)
        h.prefs.zoteroApiKey
        assertFalse("the parked token must not reach the disk", h.disk.disk.containsKey(accessToken))
        assertNull(h.prefs.oneDriveAccessToken)
        assertEquals(0, h.deleteAttempts)
    }

    @Test
    fun bookkeepingTheDiskRefusesDoesNotMakeASignOutLookFailed() {
        // Expiry and sign-in state may be lost with the process. Only the credentials decide.
        val h = Harness(strings)
        h.disk.disk[accessToken] = "ACCESS"
        h.disk.diskLongs["onedrive_token_expires_at"] = 99L
        h.disk.refusesQueuedRemovals = true

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.PERSISTED, removal)
        assertFalse(h.disk.disk.containsKey(accessToken))
        assertEquals(0, h.deleteAttempts)
        assertTrue(h.prefs.isSecureStorageAvailable)
    }

    @Test
    fun aStoreThatWasAlreadyMemoryOnlyReportsThatItChangedNothing() {
        val h = Harness(strings)
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.failure = ::transientFailure
        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_CLEARED, h.prefs.signOutOneDriveSession())

        h.prefs.oneDriveAccessToken = "SIGNED-IN-AGAIN"
        val again = h.prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.NOTHING_PERSISTED, again)
        assertNull(h.prefs.oneDriveAccessToken)
        assertEquals(1, h.deleteAttempts)
    }

    @Test
    fun signingOutWhileALaunchLeftAContainerBehindDestroysIt_andSaysTheSavedCredentialsAreGone() {
        // The launch fell back to memory and could not delete the container. The session in that
        // container is the one the user is signing out of, and the Zotero Key in it would have been
        // back with the next launch. Destroying it now is a loss the user has to hear about.
        val h = Harness(strings, detachedContainer = true)
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        assertTrue(h.store.savedSecretsMaySurviveWipe)

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_CLEARED, removal)
        assertEquals(1, h.deleteAttempts)
        assertTrue("nothing of the detached container survives", h.disk.disk.isEmpty())
        assertFalse(h.store.savedSecretsMaySurviveWipe)
    }

    @Test
    fun signingOutWhileTheLeftBehindContainerCannotBeDestroyedSaysSo() {
        val h = Harness(strings, detachedContainer = true, keyDeletionSucceeds = false)
        h.disk.disk[refreshToken] = "REFRESH"

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_LEFT_BEHIND, removal)
        assertTrue(h.store.savedSecretsMaySurviveWipe)
        assertEquals(1, h.deleteAttempts)
    }

    @Test
    fun aForcedWipeWhoseContainerCannotBeDestroyedSaysSo() {
        val h = Harness(strings, keyDeletionSucceeds = false)
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.failure = ::transientFailure

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_LEFT_BEHIND, removal)
        assertTrue("the credential may still be on disk", h.store.savedSecretsMaySurviveWipe)
        val status = h.prefs.secureStorageError.orEmpty()
        assertTrue("the Zotero Key cannot be read in this run, so it has to be entered again", status.contains(forcedWipeMessage()))
        assertTrue(status.contains(retryPromisedNote()))
        assertFalse(status.contains(noRetryPromisedNote()))
        assertEquals(1, h.deleteAttempts)

        h.keyDeletionSucceeds = true
        assertTrue("clearing all data retries the destruction", h.prefs.clearAllSecrets().isSuccess)
        assertEquals(2, h.deleteAttempts)
        assertFalse(h.store.savedSecretsMaySurviveWipe)
        val after = h.prefs.secureStorageError.orEmpty()
        assertTrue("now the saved credentials are really gone", after.contains(forcedWipeMessage()))
        assertFalse("and nothing is left to retry", after.contains(retryPromisedNote()))
    }

    @Test
    fun aSurvivingContainerWhoseRecordCouldNotBeWritten_isReportedAsOneNothingWillRetry() {
        // Nothing makes the next launch destroy it. The removal must not be reported as one whose
        // session will be dealt with, and the status must not say the next launch will.
        val h = Harness(strings, keyDeletionSucceeds = false, record = WipeRecord.UNRECORDED)
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.failure = ::transientFailure

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_LEFT_UNRECORDED, removal)
        assertFalse(h.prefs.wipeRetryIsRecorded)
        val status = h.prefs.secureStorageError.orEmpty()
        assertFalse(status.contains(retryPromisedNote()))
        assertTrue(status.endsWith(noRetryPromisedNote()))
    }

    @Test
    fun aContainerWhoseDestructionThrew_isTreatedAsReadableAndUnrecorded() {
        // Nothing is known about such an attempt: not whether the container can be read, not
        // whether a record of it exists. Neither may be assumed in the app's favour.
        val h = Harness(strings)
        h.deleterThrows = true
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.failure = ::transientFailure

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_LEFT_UNRECORDED, removal)
        assertTrue(h.store.savedSecretsMaySurviveWipe)
        assertFalse(h.store.wipeRetryIsRecorded)
        assertTrue(h.prefs.secureStorageError.orEmpty().endsWith(noRetryPromisedNote()))
    }

    @Test
    fun aRecordThatWouldNotGo_isStuckOnlyWhileTheContainerIsGone() {
        // The disk refused to drop the record after a destruction that succeeded. Nothing can be
        // read back, so this is not a credential that survives; the record itself is a launch's
        // problem, and the store must not report the session as one that may come back.
        val h = Harness(strings, record = WipeRecord.STALE)
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.refusesCredentialCommits = true

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_CLEARED, removal)
        assertFalse(h.store.savedSecretsMaySurviveWipe)
        assertTrue(h.store.wipeRetryIsRecorded)
    }

    @Test
    fun aContainerThatIsStillThereIsDestroyedAgainByALaterSignOut() {
        // With a destruction that keeps failing, "not destroyed again" cannot hide behind the
        // cache of an earlier success.
        val h = Harness(strings, keyDeletionSucceeds = false)
        h.disk.failure = ::transientFailure

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_LEFT_BEHIND, h.prefs.signOutOneDriveSession())
        h.prefs.oneDriveAccessToken = "SIGNED-IN-AGAIN"
        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_LEFT_BEHIND, h.prefs.signOutOneDriveSession())
        assertEquals("each sign-out tries the destruction again", 2, h.deleteAttempts)

        h.keyDeletionSucceeds = true
        assertEquals(
            "the sign-out that finally destroys the container is the one that cost the saved credentials",
            CredentialRemoval.SAVED_CREDENTIALS_CLEARED,
            h.prefs.signOutOneDriveSession()
        )
        assertEquals("and the one that succeeds is the last", 3, h.deleteAttempts)

        assertEquals(CredentialRemoval.NOTHING_PERSISTED, h.prefs.signOutOneDriveSession())
        assertEquals("a container that is gone is not destroyed again", 3, h.deleteAttempts)
    }

    @Test
    fun aContainerFileThatRefusesToGoDoesNotCountAsASurvivingContainer() {
        // Without its master key the leftover file cannot be decrypted by anyone.
        val h = Harness(strings, fileDeletionSucceeds = false)
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.refusesCredentialCommits = true

        val removal = h.store.removeCredentials(refreshToken)

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_CLEARED, removal)
        assertFalse(h.store.savedSecretsMaySurviveWipe)
    }

    @Test
    fun theForcedWipeIsReportedOnceInEnglish() {
        val english = EnglishTestStrings()
        val h = Harness(english)
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.failure = ::transientFailure

        h.prefs.signOutOneDriveSession()
        repeat(3) { h.prefs.oneDriveRefreshToken }

        val status = h.prefs.secureStorageError.orEmpty()
        assertEquals("reported once however often the store is read", 1, status.split(forcedWipeMessage(english)).size - 1)
    }

    @Test
    fun clearingTheZoteroKeyIsAnOrdinaryRemovalThatKeepsTheContainer() {
        // Nothing in the app calls this today. If something does one day, it must not take the
        // OneDrive session with it.
        val h = Harness(strings)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.disk[refreshToken] = "REFRESH"
        h.disk.failure = ::transientFailure

        h.prefs.clearZoteroCredentials()

        assertNull(h.prefs.zoteroApiKey)
        assertEquals(0, h.deleteAttempts)
        assertTrue(h.prefs.isSecureStorageAvailable)
        assertTrue(h.disk.writtenThroughRemovals.isEmpty())
    }

    @Test
    fun aRemovalThatIsNotAUserDeletionStaysParkedAndKeepsTheContainer() {
        // A sign-in timestamp and a finished sign-in's CSRF state are bookkeeping. Losing them
        // with the process costs nothing, so they must not cost the saved credentials either.
        val h = Harness(strings)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.disk["onedrive_pkce_verifier"] = "VERIFIER"
        h.disk.diskLongs["onedrive_sign_in_attempt_at"] = 5L
        h.disk.failure = ::transientFailure

        h.prefs.oneDriveSignInAttemptAt = 0L
        h.prefs.clearTransientPkceState()
        repeat(3) { h.prefs.oneDriveSignInAttemptAt }

        assertEquals(0L, h.prefs.oneDriveSignInAttemptAt)
        assertEquals("the container and the saved key are left alone", 0, h.deleteAttempts)
        assertTrue(h.prefs.isSecureStorageAvailable)
        assertFalse(h.prefs.secureStorageError.orEmpty().contains(forcedWipeMessage()))

        h.disk.failure = null
        h.prefs.oneDriveSignInAttemptAt
        assertFalse(
            "the parked removals reach the disk once the store answers",
            h.disk.diskLongs.containsKey("onedrive_sign_in_attempt_at") || h.disk.disk.containsKey("onedrive_pkce_verifier")
        )
        assertEquals("SAVED-KEY", h.disk.disk["zotero_api_key"])
    }

    @Test
    fun clearAllDuringAnOutageDestroysTheContainerSoNothingRecoverableRemains() {
        val h = Harness(strings)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.failure = ::transientFailure
        h.prefs.oneDriveRefreshToken = "PARKED-TOKEN"

        val result = h.prefs.clearAllSecrets()

        assertTrue(result.isSuccess)
        assertTrue(result.diskContainerDeleted)
        assertEquals(1, h.deleteAttempts)
        assertNull(h.prefs.zoteroApiKey)
        assertNull("a parked value must not survive the wipe", h.prefs.oneDriveRefreshToken)
    }

    @Test
    fun clearAllDuringAnOutageThatCannotDestroyTheContainerReportsTheFailure() {
        val h = Harness(strings, keyDeletionSucceeds = false)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.failure = ::transientFailure

        val result = h.prefs.clearAllSecrets()

        assertFalse("the disk may still hold the key, so this is not a success", result.isSuccess)
        assertFalse(result.diskCleared)
        assertNotNull(result.failure)
        assertEquals(result.failure, h.prefs.lastSecretWipeFailure)
        assertNull(h.prefs.zoteroApiKey)

        val attemptsBefore = h.deleteAttempts
        h.keyDeletionSucceeds = true
        val retry = h.prefs.clearAllSecrets()
        assertTrue("clear-all retries the destruction", retry.isSuccess)
        assertEquals(attemptsBefore + 1, h.deleteAttempts)
    }

    @Test
    fun aParkedValueIsNotReplayedAfterAWipeThatSucceededOnTheDisk() {
        val h = Harness(strings)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.failure = ::transientFailure
        h.prefs.zoteroApiKey = "PARKED"
        h.disk.failure = null

        val result = h.prefs.clearAllSecrets()
        assertTrue(result.isSuccess)
        assertNull(h.prefs.zoteroApiKey)
        h.prefs.oneDriveAccessToken = "AFTER"

        assertFalse(h.disk.disk.containsKey("zotero_api_key"))
        assertEquals("AFTER", h.disk.disk["onedrive_access_token"])
        assertEquals(0, h.deleteAttempts)
    }

    @Test
    fun aWipeOfTheStoreItselfDropsWhatWasParked() {
        // `clearAllSecrets` removes every key first, and that already replays the parked writes.
        // The store's own wipe has to stand on its own as well.
        val h = Harness(strings)
        h.disk.failure = ::transientFailure
        h.prefs.zoteroApiKey = "PARKED"
        h.disk.failure = null

        assertTrue(h.store.wipeAllSecrets().isSuccess)

        h.prefs.oneDriveAccessToken = "AFTER"
        assertFalse("the parked value must not come back after the wipe", h.disk.disk.containsKey("zotero_api_key"))
        assertEquals("AFTER", h.disk.disk["onedrive_access_token"])
    }

    @Test
    fun clearingAllDataLeavesTheRecordOfADestructionItCannotFinish() {
        // The launch stayed off the disk because of the record, and is memory-only. The next launch
        // needs the record to destroy the container before it opens anything; it is not an account
        // identifier, so only a destruction that succeeds may remove it, and this one does not.
        val general = InMemoryGeneralPrefsStore()
        val wipe = PendingContainerWipe(general, sleep = {})
        general.putBooleanDurable(PendingContainerWipe.KEY, true)
        val h = Harness(
            strings,
            keyDeletionSucceeds = false,
            detachedContainer = true,
            generalStore = general,
            wipe = wipe
        )
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"

        val result = h.prefs.clearAllSecrets()

        assertFalse("the container is still readable", result.isSuccess)
        assertEquals(1, h.deleteAttempts)
        assertTrue("the next launch tries again", general.getBoolean(PendingContainerWipe.KEY))
    }

    @Test
    fun clearingAllDataDropsTheRecordOnceTheContainerIsDestroyed() {
        val general = InMemoryGeneralPrefsStore()
        val wipe = PendingContainerWipe(general, sleep = {})
        general.putBooleanDurable(PendingContainerWipe.KEY, true)
        val h = Harness(strings, detachedContainer = true, generalStore = general, wipe = wipe)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"

        assertTrue(h.prefs.clearAllSecrets().isSuccess)

        assertTrue("nothing of the container survives", h.disk.disk.isEmpty())
        assertFalse("nothing is left to finish, so no launch has to try again", general.getBoolean(PendingContainerWipe.KEY))
    }

    @Test
    fun clearAllOfAHealthyStoreDoesNotTouchTheRecord() {
        // The store is open and persisting, so clear-all has no container to destroy. Whatever it
        // does to the regular preferences must not reach the record: that is for launches that
        // could not open the store, and for the destruction alone to remove.
        val general = InMemoryGeneralPrefsStore()
        general.putBooleanDurable(PendingContainerWipe.KEY, true)
        val h = Harness(strings, generalStore = general)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"

        assertTrue(h.prefs.clearAllSecrets().isSuccess)

        assertEquals(0, h.deleteAttempts)
        assertTrue(general.getBoolean(PendingContainerWipe.KEY))
    }

    @Test
    fun aRuntimeCorruptionFoundByASnapshotSkippedKeyRefreshesTheSettingsSnapshot() {
        // Settings renders settingsFlow, which the setters refresh. A getter that finds the
        // container corrupt (PKCE state is not one of the keys the snapshot probes) degrades the
        // store without going through a setter, and the snapshot used to stay as it was: encrypted
        // storage available, no error.
        val h = Harness(strings)
        assertTrue(h.prefs.settingsFlow.value.isSecureStorageAvailable)

        h.disk.failure = { SecurityException("Could not decrypt", AEADBadTagException("tag")) }
        assertNull(h.prefs.oneDrivePkceCodeVerifier)

        val snapshot = h.prefs.settingsFlow.value
        assertFalse("the degraded store must not keep showing as available", snapshot.isSecureStorageAvailable)
        assertTrue(
            snapshot.secureStorageError.orEmpty()
                .contains(strings.format(R.string.settings_secret_runtime_fallback, "SecurityException"))
        )
    }

    @Test
    fun onlyTheLatestDestructionAttemptIsDescribedInTheStatus() {
        // The first destruction could not leave a record, so it says nothing will retry. The second
        // one was recorded but still could not delete the master key, so it promises a retry. Both
        // notes in the same status would contradict each other.
        val h = Harness(strings, keyDeletionSucceeds = false, record = WipeRecord.UNRECORDED)
        h.disk.failure = ::transientFailure

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_LEFT_UNRECORDED, h.prefs.signOutOneDriveSession())
        assertTrue(h.prefs.secureStorageError.orEmpty().contains(noRetryPromisedNote()))

        h.record = WipeRecord.SETTLED
        h.prefs.oneDriveAccessToken = "SIGNED-IN-AGAIN"
        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_LEFT_BEHIND, h.prefs.signOutOneDriveSession())

        val status = h.prefs.secureStorageError.orEmpty()
        assertTrue(status.contains(retryPromisedNote()))
        assertFalse(
            "the earlier attempt's note must not stand beside the one that replaced it",
            status.contains(noRetryPromisedNote())
        )
    }

    @Test
    fun aLaunchThatOnlyHoldsSecretsInMemoryDeletesTheSignedOutTokenThere() {
        // A launch whose Keystore never opened keeps the session in the in-memory store. Signing
        // out must delete it there; reporting that nothing persisted is not enough.
        val memory = InMemorySecretStore(strings)
        memory.putString(refreshToken, "REFRESH")
        val store = ResilientSecretStore(delegate = memory)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)

        val removal = prefs.signOutOneDriveSession()

        assertEquals(CredentialRemoval.NOTHING_PERSISTED, removal)
        assertNull("the token must be deleted from the store the launch reads", store.getString(refreshToken))
        assertNull(prefs.oneDriveRefreshToken)
    }
}
