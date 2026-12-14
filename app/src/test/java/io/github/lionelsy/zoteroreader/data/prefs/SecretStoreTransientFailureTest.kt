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
import java.security.ProviderException
import javax.crypto.AEADBadTagException

/**
 * Runtime behaviour of the resilient secret store: a possibly transient Keystore failure must never
 * destroy the container or switch the process to memory-only; a confirmed-corrupt one still does;
 * a credential the user deleted is either deleted on the disk, or the container goes with it.
 */
class SecretStoreTransientFailureTest {

    private val strings = ResourceFileAppStrings()

    /** Stands in for the encrypted disk store; [failure] makes every call throw until cleared. */
    private class FlakyDiskStore(override val strings: AppStrings) : SecretStore {
        override val isHardwareBackedPersistent: Boolean = true
        val disk = HashMap<String, String>()
        val diskLongs = HashMap<String, Long>()
        var failure: (() -> Throwable)? = null
        var calls = 0
            private set
        private var failuresLeft = 0
        private var failFromCall = Int.MAX_VALUE

        fun failNextCalls(count: Int, error: () -> Throwable) {
            failuresLeft = count
            failure = null
            nextError = error
        }

        /** Every call from the given one on (counting the calls made so far) throws. */
        fun failOnAndAfterCall(call: Int, error: () -> Throwable) {
            failure = null
            failFromCall = call
            nextError = error
        }

        private var nextError: (() -> Throwable)? = null

        private fun maybeFail() {
            calls++
            if (failuresLeft > 0) {
                failuresLeft--
                throw nextError!!()
            }
            if (calls >= failFromCall) throw nextError!!()
            failure?.let { throw it() }
        }

        override fun getString(key: String): String? { maybeFail(); return disk[key] }
        override fun putString(key: String, value: String?) {
            maybeFail()
            if (value == null) disk.remove(key) else disk[key] = value
        }
        override fun getLong(key: String, defaultValue: Long): Long { maybeFail(); return diskLongs[key] ?: defaultValue }
        override fun putLong(key: String, value: Long) { maybeFail(); diskLongs[key] = value }
        override fun removeKeys(vararg keys: String) {
            maybeFail()
            keys.forEach { disk.remove(it); diskLongs.remove(it) }
        }
        override fun clearAll() { maybeFail(); disk.clear(); diskLongs.clear() }
    }

    private class Harness(
        strings: AppStrings,
        deleteSucceeds: Boolean = true,
        /** A launch that fell back to memory while an encrypted container may still be on disk. */
        detachedContainer: Boolean = false
    ) {
        val disk = FlakyDiskStore(strings)
        var deleteAttempts = 0
        var deleteSucceeds = deleteSucceeds
        val store = ResilientSecretStore(
            delegate = if (detachedContainer) InMemorySecretStore(strings) else disk,
            deleteDiskContainer = {
                deleteAttempts++
                // Stands in for removing the container file: nothing written on it survives.
                // `this.` matters: the bare name is the constructor parameter, frozen at launch.
                if (this.deleteSucceeds) {
                    disk.disk.clear()
                    disk.diskLongs.clear()
                }
                this.deleteSucceeds
            },
            hasDetachedDiskContainer = detachedContainer
        )
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
    }

    private fun transientFailure(): Throwable = ProviderException("keystore daemon restarted")

    private fun forcedWipeMessage(appStrings: AppStrings = strings): String =
        appStrings.format(R.string.settings_secret_removal_forced_wipe, "ProviderException")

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
    fun aTokenSignedOutDuringAnOutageIsNotThereForTheNextLaunch() {
        // A removal kept in this process only used to die with it, and the next launch read the
        // token again: signed out on screen, signed in after a restart.
        val h = Harness(strings)
        h.disk.disk["onedrive_refresh_token"] = "REFRESH"
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.failure = ::transientFailure

        h.prefs.clearOneDriveSession()

        assertNull(h.prefs.oneDriveRefreshToken)
        assertEquals("the container is destroyed at once, not when the user clears all data", 1, h.deleteAttempts)
        assertFalse("nothing is persisted any more in this process", h.prefs.isSecureStorageAvailable)
        assertTrue(h.prefs.secureStorageError.orEmpty().contains(forcedWipeMessage()))

        // What a later process finds when it opens the container, the Keystore being healthy again.
        h.disk.failure = null
        val nextLaunch = ResilientSecretStore(h.disk)
        assertNull("the signed-out token must not come back", nextLaunch.getString("onedrive_refresh_token"))
        assertNull("the container is gone as a whole, the Zotero Key with it", nextLaunch.getString("zotero_api_key"))
    }

    @Test
    fun aClearedKeyDuringAnOutageIsGoneForTheNextLaunchToo() {
        val h = Harness(strings)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.failure = ::transientFailure

        h.prefs.clearZoteroCredentials()

        assertNull(h.prefs.zoteroApiKey)
        assertEquals(1, h.deleteAttempts)
        assertFalse(h.prefs.isSecureStorageAvailable)
        h.prefs.oneDriveAccessToken = "AFTER"
        assertTrue("nothing reaches the destroyed container afterwards", h.disk.disk.isEmpty())
    }

    @Test
    fun aCredentialRemovalIsRetriedOnceBeforeTheContainerIsDestroyed() {
        val h = Harness(strings)
        h.disk.disk["onedrive_refresh_token"] = "REFRESH"
        h.disk.failNextCalls(1, ::transientFailure)

        h.prefs.clearOneDriveSession()

        assertEquals(0, h.deleteAttempts)
        assertTrue(h.prefs.isSecureStorageAvailable)
        assertFalse("the immediate retry reached the disk", h.disk.disk.containsKey("onedrive_refresh_token"))
        assertNull(h.prefs.secureStorageError)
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
    fun aCredentialRemovalBehindABlockedWriteStillDestroysTheContainer() {
        // The ordered replay stops at the first operation the disk refuses. A sign-out that lands
        // behind it is not even tried, and must not stay behind it.
        val h = Harness(strings)
        h.disk.disk["onedrive_refresh_token"] = "REFRESH"
        h.disk.failure = ::transientFailure
        h.prefs.zoteroApiKey = "PARKED"

        h.prefs.clearOneDriveSession()

        assertEquals(1, h.deleteAttempts)
        assertFalse(h.prefs.isSecureStorageAvailable)
        assertNull(h.prefs.oneDriveRefreshToken)
    }

    @Test
    fun whenOnlySomeOfTheRemovedCredentialsReachTheDiskTheContainerStillGoes() {
        // Every key is a disk call of its own. One that got through must not spare the rest.
        val h = Harness(strings)
        h.disk.disk["onedrive_access_token"] = "ACCESS"
        h.disk.disk["onedrive_refresh_token"] = "REFRESH"
        h.disk.failOnAndAfterCall(2, ::transientFailure)

        h.prefs.clearOneDriveSession()

        assertEquals(1, h.deleteAttempts)
        assertFalse(h.prefs.isSecureStorageAvailable)
        assertNull(h.prefs.oneDriveRefreshToken)
    }

    @Test
    fun aForcedWipeWhoseContainerCannotBeDestroyedSaysSo() {
        val h = Harness(strings, deleteSucceeds = false)
        h.disk.disk["onedrive_refresh_token"] = "REFRESH"
        h.disk.failure = ::transientFailure

        h.prefs.clearOneDriveSession()

        val status = h.prefs.secureStorageError.orEmpty()
        assertTrue(status.contains(forcedWipeMessage()))
        assertTrue(
            "the credential may still be on disk, so the status has to say the container survived",
            status.contains(strings[R.string.settings_secret_container_destroy_failed_retry])
        )
        assertEquals(1, h.deleteAttempts)

        h.deleteSucceeds = true
        assertTrue("clearing all data retries the destruction", h.prefs.clearAllSecrets().isSuccess)
        assertEquals(2, h.deleteAttempts)
    }

    @Test
    fun signingOutAgainWhileMemoryOnlyDoesNotTryTheContainerTwice() {
        val h = Harness(strings)
        h.disk.disk["onedrive_refresh_token"] = "REFRESH"
        h.disk.failure = ::transientFailure
        h.prefs.clearOneDriveSession()

        h.prefs.oneDriveAccessToken = "SIGNED-IN-AGAIN"
        h.prefs.clearOneDriveSession()

        assertEquals(1, h.deleteAttempts)
        assertNull(h.prefs.oneDriveAccessToken)
    }

    @Test
    fun theForcedWipeIsReportedOnceInEnglish() {
        val english = EnglishTestStrings()
        val h = Harness(english)
        h.disk.disk["onedrive_refresh_token"] = "REFRESH"
        h.disk.failure = ::transientFailure

        h.prefs.clearOneDriveSession()
        repeat(3) { h.prefs.oneDriveRefreshToken }

        val status = h.prefs.secureStorageError.orEmpty()
        assertEquals("reported once however often the store is read", 1, status.split(forcedWipeMessage(english)).size - 1)
    }

    @Test
    fun signingOutWhileALaunchLeftAContainerBehindDestroysIt() {
        // The launch fell back to memory and could not delete the container. The session in that
        // container is the one the user is signing out of.
        val h = Harness(strings, detachedContainer = true)
        h.disk.disk["onedrive_refresh_token"] = "REFRESH"

        h.prefs.clearOneDriveSession()

        assertEquals(1, h.deleteAttempts)
        assertFalse("nothing of the detached container survives", h.disk.disk.containsKey("onedrive_refresh_token"))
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
        val h = Harness(strings, deleteSucceeds = false)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.failure = ::transientFailure

        val result = h.prefs.clearAllSecrets()

        assertFalse("the disk may still hold the key, so this is not a success", result.isSuccess)
        assertFalse(result.diskCleared)
        assertNotNull(result.failure)
        assertEquals(result.failure, h.prefs.lastSecretWipeFailure)
        assertNull(h.prefs.zoteroApiKey)

        val attemptsBefore = h.deleteAttempts
        h.deleteSucceeds = true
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
}
