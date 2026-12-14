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
 * a deletion must never be reported as done while the disk still holds the credential.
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

        fun failNextCalls(count: Int, error: () -> Throwable) {
            failuresLeft = count
            failure = null
            nextError = error
        }

        private var nextError: (() -> Throwable)? = null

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

    private class Harness(strings: AppStrings, deleteSucceeds: Boolean = true) {
        val disk = FlakyDiskStore(strings)
        var deleteAttempts = 0
        var deleteSucceeds = deleteSucceeds
        val store = ResilientSecretStore(
            delegate = disk,
            deleteDiskContainer = { deleteAttempts++; this.deleteSucceeds },
            hasDetachedDiskContainer = false
        )
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
    }

    private fun transientFailure(): Throwable = ProviderException("keystore daemon restarted")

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
    fun aRemovalDuringAnOutageHidesTheValueRecordsTheFailureAndReachesTheDiskOnRecovery() {
        val h = Harness(strings)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.failure = ::transientFailure

        h.prefs.clearZoteroCredentials()

        assertNull("the cleared key is gone for the app at once", h.prefs.zoteroApiKey)
        assertEquals("the disk could not be touched yet", "SAVED-KEY", h.disk.disk["zotero_api_key"])
        assertTrue(
            "the pending removal is reported, not hidden",
            h.prefs.secureStorageError.orEmpty().contains(strings[R.string.settings_secret_removal_pending])
        )
        assertEquals(0, h.deleteAttempts)

        h.disk.failure = null
        assertNull(h.prefs.zoteroApiKey)

        assertFalse("no residue of the removed key on disk", h.disk.disk.containsKey("zotero_api_key"))
        assertNull(h.prefs.secureStorageError)
    }

    @Test
    fun theRemovalNoteIsReportedOnceInEnglishAndClearsAfterRecovery() {
        // The English note contains the English separator ("; "); editing it in and out of the
        // status as text used to leave half of it behind for good.
        val english = EnglishTestStrings()
        val h = Harness(english)
        h.disk.disk["zotero_api_key"] = "SAVED-KEY"
        h.disk.failure = ::transientFailure

        h.prefs.clearZoteroCredentials()
        repeat(3) { h.prefs.zoteroApiKey }
        val note = english[R.string.settings_secret_removal_pending]
        val status = h.prefs.secureStorageError.orEmpty()
        assertEquals("reported once however often the replay fails", 1, status.split(note).size - 1)
        assertTrue(status.endsWith(note))

        h.disk.failure = null
        h.prefs.zoteroApiKey
        assertNull("nothing is left of the note once the removal has reached the disk", h.prefs.secureStorageError)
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
