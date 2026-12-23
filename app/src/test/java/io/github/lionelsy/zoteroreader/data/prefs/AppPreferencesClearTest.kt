package io.github.lionelsy.zoteroreader.data.prefs

import android.content.SharedPreferences
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import javax.crypto.AEADBadTagException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Clear-all regression tests for the encrypted credential container: a failed Keystore operation
 * must not leave credential ciphertext on disk while the UI reports the data as cleared.
 *
 * The production behaviours pinned here are in [AppPreferences]:
 *
 *  - `ResilientSecretStore.clearAll()` must NOT return early when the runtime fallback is active:
 *    it delegates to `wipeAllSecrets()` (`AppPreferences.kt:352-433`), which always runs
 *    `delegate.clearAll()` and then destroys the on-disk container when the app is (or became)
 *    memory-only. Before the fix, a Keystore failure meant the ciphertext container stayed on disk
 *    while the UI reported the credentials as cleared.
 *  - `destroyDiskContainerSafely()` / `degradeToMemory()` must make a
 *    failed container deletion visible through [SecretWipeResult.failure],
 *    [AppPreferences.lastSecretWipeFailure] and the `secureStorageError` surfaced in
 *    `settingsFlow`. A failed encrypted commit that is remediated by deleting the container is not
 *    a `failure`, but its diagnostic must stay visible through
 *    [SecretWipeResult.diagnostic] / [AppPreferences.lastSecretWipeFailure].
 *  - The degraded-init construction from `initStores`' second catch
 *    (`AppPreferences.kt:1167-1199`: `ResilientSecretStore(InMemorySecretStore(),
 *    deleteDiskContainer, unfinishedDestruction = <a container that survived>)`) must still delete the leftover
 *    container on the next clear.
 *
 * [AppPreferences.createForTesting] deliberately passes `deleteDiskContainer = null`, so the
 * deletion callback cannot be observed through the public factory, and it accepts only the
 * [GeneralPrefsStore] interface. These tests therefore instantiate the real (file-private)
 * `ResilientSecretStore` through reflection to inject a recording deleter, and the real
 * (file-private) `SharedPrefsGeneralStore` to observe its durable write; every assertion still
 * runs against the production implementation.
 */
class AppPreferencesClearTest {

    private val strings = ResourceFileAppStrings()

    /** A destruction that got rid of the files and of the master key, and one that got rid of neither. */
    private fun destroyed() = ContainerDestruction(filesGone = true, keyDeleted = true)
    private fun notDestroyed() = ContainerDestruction(filesGone = false, keyDeleted = false)

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    /**
     * Instantiates the production `ResilientSecretStore` with a controllable container deleter.
     * `AppPreferences` recognises the real class and uses it directly instead of wrapping it in a
     * second resilient layer (see the store-selection `when` in `AppPreferences`).
     */
    private fun newResilientSecretStore(
        delegate: SecretStore,
        deleteDiskContainer: (() -> ContainerDestruction)?,
        /** What the launch that fell back to memory left behind, or null for an open store. */
        unfinishedDestruction: ContainerDestruction?
    ): SecretStore {
        val type = Class.forName("io.github.lionelsy.zoteroreader.data.prefs.ResilientSecretStore")
        val constructor = type.declaredConstructors.single {
            !it.isSynthetic && it.parameterCount == 4
        }
        constructor.isAccessible = true
        // clearAllCoversActiveContainer=true: these fixtures are ordinary stores, not the legacy
        // pending-wipe fallback whose clear-all cannot reach the active new container.
        return constructor.newInstance(
            delegate,
            deleteDiskContainer,
            unfinishedDestruction,
            true
        ) as SecretStore
    }

    /**
     * Instantiates the production `SharedPrefsGeneralStore` over [prefs]. The class is file-private,
     * so a JVM test can reach the real durable write only through reflection.
     */
    private fun newSharedPrefsGeneralStore(prefs: SharedPreferences): GeneralPrefsStore {
        val type = Class.forName("io.github.lionelsy.zoteroreader.data.prefs.SharedPrefsGeneralStore")
        val constructor = type.declaredConstructors.single { it.parameterCount == 1 }
        constructor.isAccessible = true
        return constructor.newInstance(prefs) as GeneralPrefsStore
    }

    /**
     * [failOnRead] throws a confirmed-corrupt failure ([AEADBadTagException]); a possibly
     * transient one would deliberately not destroy the container (see
     * [SecretStoreTransientFailureTest]).
     */
    private class RecordingSecretStore(
        override val strings: AppStrings,
        private val failOnRead: Boolean = false,
        private val failOnClear: Boolean = false,
        private val onClearAll: (() -> Unit)? = null
    ) : SecretStore {
        override val isHardwareBackedPersistent: Boolean = true
        private val values = HashMap<String, String>()
        private val longs = HashMap<String, Long>()

        var clearAllCalls: Int = 0
            private set

        override fun getString(key: String): String? {
            if (failOnRead) throw AEADBadTagException("keystore key invalidated")
            return values[key]
        }

        override fun putString(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }

        override fun getLong(key: String, defaultValue: Long): Long {
            if (failOnRead) throw AEADBadTagException("keystore key invalidated")
            return longs[key] ?: defaultValue
        }

        override fun putLong(key: String, value: Long) {
            longs[key] = value
        }

        override fun removeKeys(vararg keys: String) {
            keys.forEach {
                values.remove(it)
                longs.remove(it)
            }
        }

        override fun clearAll() {
            clearAllCalls++
            if (failOnClear) throw GeneralSecurityException("encrypted commit failed")
            onClearAll?.invoke()
            values.clear()
            longs.clear()
        }
    }

    /**
     * [SharedPreferences] that records how a write was asked to reach the disk: [commitCount]
     * counts synchronous writes, [applyCount] the queued ones. A queued write is not readable
     * here, like the real one until the process flushes it.
     */
    private class RecordingSharedPreferences : SharedPreferences {
        private val values = HashMap<String, Any?>()

        /** What a `commit()` answers; false models a disk that cannot be written. */
        var commitAnswer = true

        var commitCount = 0
            private set

        var applyCount = 0
            private set

        override fun getAll(): MutableMap<String, *> = HashMap(values)

        override fun getString(key: String, defValue: String?): String? =
            values[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue

        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue

        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue

        override fun getBoolean(key: String, defValue: Boolean): Boolean =
            values[key] as? Boolean ?: defValue

        override fun contains(key: String): Boolean = values.containsKey(key)

        override fun edit(): SharedPreferences.Editor = RecordingEditor()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        private inner class RecordingEditor : SharedPreferences.Editor {
            private val puts = HashMap<String, Any?>()
            private val removals = HashSet<String>()

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun putStringSet(
                key: String,
                values: MutableSet<String>?
            ): SharedPreferences.Editor {
                puts[key] = values
                return this
            }

            override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun putLong(key: String, value: Long): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun remove(key: String): SharedPreferences.Editor {
                removals += key
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                removals += this@RecordingSharedPreferences.values.keys
                return this
            }

            override fun commit(): Boolean {
                commitCount++
                if (!commitAnswer) return false
                this@RecordingSharedPreferences.values.keys.removeAll(removals)
                this@RecordingSharedPreferences.values.putAll(puts)
                return true
            }

            override fun apply() {
                applyCount++
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Runtime fallback (Keystore failed while the app was running)
    // ---------------------------------------------------------------------------------------

    @Test
    fun runtimeFallback_stillClearsDelegateAndDeletesTheContainerOnClear() {
        val delegate = RecordingSecretStore(strings = strings, failOnRead = true)
        val deletionAttempts = AtomicInteger(0)
        var deletionSucceeds = false
        val resilient = newResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = {
                deletionAttempts.incrementAndGet()
                if (deletionSucceeds) destroyed() else notDestroyed()
            },
            unfinishedDestruction = null
        )
        val prefs = AppPreferences.createForTesting(secretStore = resilient, strings = strings)

        // Construction reads the encrypted store. The read failure activates the memory-only
        // fallback and the first container-deletion attempt fails; that must be visible at once.
        assertEquals("activation must attempt to destroy the ciphertext container", 1, deletionAttempts.get())
        assertFalse(prefs.isSecureStorageAvailable)
        assertNotNull(prefs.secureStorageError)
        assertTrue(
            "a failed container deletion must reach the settings error surface",
            prefs.secureStorageError.orEmpty().contains(strings[R.string.settings_secret_container_destroy_failed_retry])
        )
        assertTrue(
            prefs.settingsFlow.value.secureStorageError.orEmpty()
                .contains(strings[R.string.settings_secret_container_destroy_failed_retry])
        )

        prefs.zoteroApiKey = "MEMORY-ONLY-KEY"
        deletionSucceeds = true

        val result = prefs.clearAllSecrets()

        assertEquals(
            "the encrypted delegate must still be cleared after the fallback",
            1,
            delegate.clearAllCalls
        )
        assertEquals(
            "clear-all must retry the container deletion that failed during activation",
            2,
            deletionAttempts.get()
        )
        assertTrue(result.isSuccess)
        assertTrue("the degraded store must report the container as deleted", result.diskContainerDeleted)
        assertNull("a successful retry must clear the wipe failure", prefs.lastSecretWipeFailure)
        assertNull(prefs.zoteroApiKey)
        assertFalse(prefs.settingsFlow.value.hasZoteroApiKey)
    }

    @Test
    fun runtimeFallback_clearAllThatRecreatesContainer_destroysItAgain() {
        val containerOnDisk = AtomicBoolean(true)
        val deletionAttempts = AtomicInteger(0)
        val delegate = RecordingSecretStore(
            strings = strings,
            failOnRead = true,
            onClearAll = { containerOnDisk.set(true) }
        )
        val resilient = newResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = {
                deletionAttempts.incrementAndGet()
                containerOnDisk.set(false)
                destroyed()
            },
            unfinishedDestruction = null
        )
        val prefs = AppPreferences.createForTesting(secretStore = resilient, strings = strings)
        assertEquals("activation must destroy the existing container", 1, deletionAttempts.get())
        assertFalse(containerOnDisk.get())
        prefs.zoteroApiKey = "MEMORY-ONLY-KEY"

        val result = prefs.clearAllSecrets()

        assertEquals(1, delegate.clearAllCalls)
        assertEquals(
            "clear-all must destroy the container recreated by the delegate",
            2,
            deletionAttempts.get()
        )
        assertTrue(result.isSuccess)
        assertTrue(result.diskContainerDeleted)
        assertFalse("no container may remain after the fallback wipe", containerOnDisk.get())
        assertNull(prefs.zoteroApiKey)
    }

    @Test
    fun containerDeletionFailure_isReportedInsteadOfClaimingSuccess() {
        val delegate = RecordingSecretStore(strings = strings, failOnRead = true)
        val deletionAttempts = AtomicInteger(0)
        val resilient = newResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = {
                deletionAttempts.incrementAndGet()
                notDestroyed()
            },
            unfinishedDestruction = null
        )
        val prefs = AppPreferences.createForTesting(secretStore = resilient, strings = strings)
        prefs.zoteroApiKey = "MEMORY-ONLY-KEY"

        val result = prefs.clearAllSecrets()

        assertEquals("deletion must be retried on clear", 2, deletionAttempts.get())
        assertEquals(1, delegate.clearAllCalls)
        assertFalse("a surviving container must not be reported as a successful wipe", result.isSuccess)
        assertFalse(result.diskCleared)
        assertFalse(result.diskContainerDeleted)
        assertNotNull(result.failure)
        assertTrue(result.failure.orEmpty().contains(strings[R.string.settings_secret_container_destroy_failed_retry]))
        assertEquals(result.failure, prefs.lastSecretWipeFailure)
        assertEquals("the failure must be kept as the last wipe result", result, prefs.lastSecretWipeResult)
        assertTrue(
            prefs.settingsFlow.value.secureStorageError.orEmpty()
                .contains(strings[R.string.settings_secret_container_destroy_failed_retry])
        )
        assertNull("memory is still cleared even when the disk container survives", prefs.zoteroApiKey)
    }

    // ---------------------------------------------------------------------------------------
    // Degraded init (Keystore unavailable on this launch, container may still exist on disk)
    // ---------------------------------------------------------------------------------------

    @Test
    fun degradedInit_stillDeletesDetachedContainerOnClear() {
        val deletionAttempts = AtomicInteger(0)
        val resilient = newResilientSecretStore(
            delegate = InMemorySecretStore(strings),
            deleteDiskContainer = {
                deletionAttempts.incrementAndGet()
                destroyed()
            },
            unfinishedDestruction = notDestroyed()
        )
        val prefs = AppPreferences(
            secretStore = resilient,
            generalStore = InMemoryGeneralPrefsStore(),
            secureStorageError = strings.format(
                R.string.settings_secret_unavailable_init,
                "KeyStoreException",
                strings[R.string.settings_secret_container_delete_failed_note]
            )
        )
        assertEquals("nothing is deleted before the clear runs", 0, deletionAttempts.get())
        prefs.oneDriveAccessToken = "MEMORY-TOKEN"

        val result = prefs.clearAllSecrets()

        assertEquals(
            "a container left behind by a degraded init must be destroyed on clear",
            1,
            deletionAttempts.get()
        )
        assertTrue(result.isSuccess)
        assertTrue(result.diskContainerDeleted)
        assertNull(prefs.oneDriveAccessToken)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
    }

    @Test
    fun degradedInitDeletionFailure_isVisibleInResultAndSettings() {
        val resilient = newResilientSecretStore(
            delegate = InMemorySecretStore(strings),
            deleteDiskContainer = { notDestroyed() },
            unfinishedDestruction = notDestroyed()
        )
        val prefs = AppPreferences(
            secretStore = resilient,
            generalStore = InMemoryGeneralPrefsStore(),
            secureStorageError = strings.format(
                R.string.settings_secret_unavailable_init,
                "KeyStoreException",
                strings[R.string.settings_secret_container_delete_failed_note]
            )
        )

        val result = prefs.clearAllSecrets()

        assertFalse(result.isSuccess)
        assertFalse(result.diskCleared)
        assertNotNull(result.failure)
        assertTrue(result.failure.orEmpty().contains(strings[R.string.settings_secret_container_destroy_failed_retry]))
        assertEquals(result.failure, prefs.lastSecretWipeFailure)
        assertEquals("the failure must be kept as the last wipe result", result, prefs.lastSecretWipeResult)
        assertTrue(
            prefs.settingsFlow.value.secureStorageError.orEmpty()
                .contains(strings[R.string.settings_secret_container_destroy_failed_retry])
        )
    }

    // ---------------------------------------------------------------------------------------
    // Encrypted commit failure is only remediated by deleting the container
    // ---------------------------------------------------------------------------------------

    @Test
    fun encryptedCommitFailure_isRemediatedByContainerDeletion_andKeepsDiagnostic() {
        val delegate = RecordingSecretStore(strings = strings, failOnClear = true)
        val deletionAttempts = AtomicInteger(0)
        val resilient = newResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = {
                deletionAttempts.incrementAndGet()
                destroyed()
            },
            unfinishedDestruction = null
        )
        val prefs = AppPreferences.createForTesting(secretStore = resilient, strings = strings)
        prefs.zoteroApiKey = "KEY-ON-DISK"

        val result = prefs.clearAllSecrets()

        assertEquals(1, delegate.clearAllCalls)
        assertTrue("the fallback activation must destroy the container", deletionAttempts.get() >= 1)
        assertTrue("no recoverable copy remains once the container is gone", result.isSuccess)
        assertTrue(result.diskContainerDeleted)
        // A remediated wipe carries no residual-risk failure, but the failed commit must stay
        // visible on the settings diagnostic surface (lastSecretWipeFailure / secureStorageError).
        assertNull("a remediated wipe carries no residual-risk failure", result.failure)
        val diagnostic = prefs.lastSecretWipeFailure.orEmpty()
        val delegateFailure = strings.format(
            R.string.settings_secret_delegate_clear_failed,
            GeneralSecurityException::class.java.simpleName
        )
        assertEquals(
            "the failed encrypted commit must stay visible even after remediation",
            strings.format(R.string.settings_secret_remediated_diagnostic, delegateFailure),
            diagnostic
        )
        // The runtime fallback that remediated the failed commit is reported too, so the settings
        // surface carries both diagnostics separated by `；`; the container note must still be there.
        val containerDestroyedNote = strings[R.string.settings_secret_container_deleted_note]
            .substringAfter("，")
        assertTrue(
            "the container remediation must stay visible on the settings surface",
            prefs.settingsFlow.value.secureStorageError.orEmpty().contains(containerDestroyedNote)
        )
    }

    // ---------------------------------------------------------------------------------------
    // The record that says the persisted sync error came from a full re-fetch
    // ---------------------------------------------------------------------------------------

    @Test
    fun theRetryRecordIsWrittenToDiskBeforeTheSetterReturns() {
        val backing = InMemoryGeneralPrefsStore()
        val durableWrites = mutableListOf<Pair<String, Boolean>>()
        val store = object : GeneralPrefsStore by backing {
            override fun putBooleanDurable(key: String, value: Boolean): Boolean {
                durableWrites += key to value
                return super.putBooleanDurable(key, value)
            }
        }
        val prefs = AppPreferences.createForTesting(generalStore = store, strings = strings)

        prefs.lastSyncFailureWasFullRefetch = true
        prefs.cacheLimitBytes = 1L // an ordinary preference, for contrast
        assertTrue(prefs.lastSyncFailureWasFullRefetch)
        prefs.lastSyncFailureWasFullRefetch = false

        assertEquals(
            "the record is read by the next process, so it must not be left in the write queue",
            listOf("zotero_last_sync_failure_was_full_refetch" to true, "zotero_last_sync_failure_was_full_refetch" to false),
            durableWrites
        )

        // The real store must commit the write before returning: the recording
        // SharedPreferences tells the synchronous write apart from the queued one.
        val recordingPrefs = RecordingSharedPreferences()
        val realStore = newSharedPrefsGeneralStore(recordingPrefs)
        val key = "zotero_last_sync_failure_was_full_refetch"

        assertTrue(realStore.putBooleanDurable(key, true))
        assertEquals(
            "the durable write must be on disk before it returns",
            1,
            recordingPrefs.commitCount
        )
        assertEquals("a queued write would not be on disk", 0, recordingPrefs.applyCount)
        assertTrue(recordingPrefs.getBoolean(key, false))

        recordingPrefs.commitAnswer = false
        assertFalse(
            "the store must report what the commit reported, not a constant",
            realStore.putBooleanDurable(key, false)
        )
        assertEquals(2, recordingPrefs.commitCount)
        assertEquals(0, recordingPrefs.applyCount)
    }

    // ---------------------------------------------------------------------------------------
    // The once-only creatorsText rebuild marker
    // ---------------------------------------------------------------------------------------

    @Test
    fun ftsCreatorsRebuildMarker_survivesANewProcessAndIsRemovedByClearAll() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = AppPreferences.createForTesting(generalStore = store, strings = strings)
        prefs.ftsCreatorsRebuiltForV4 = true

        assertTrue(
            "the marker must survive process death, or every launch rebuilds the index",
            AppPreferences.createForTesting(generalStore = store, strings = strings)
                .ftsCreatorsRebuiltForV4
        )

        val result = prefs.clearAllSecrets()

        assertTrue(result.isSuccess)
        assertFalse(
            "a cleared library must rebuild creatorsText from its next sync",
            prefs.ftsCreatorsRebuiltForV4
        )
    }

    // ---------------------------------------------------------------------------------------
    // Ordinary clear: credentials + UI snapshot wiped, non-sensitive preferences preserved
    // ---------------------------------------------------------------------------------------

    @Test
    fun clearAllSecrets_wipesCredentialsAndPublishesCleanSnapshotButKeepsUiPreferences() {
        val prefs = AppPreferences.createForTesting(strings = strings)
        prefs.zoteroApiKey = "KEY-1234"
        prefs.zoteroUserId = "42"
        prefs.zoteroUsername = "researcher"
        prefs.oneDriveAccessToken = "ACCESS-TOKEN"
        prefs.oneDriveRefreshToken = "REFRESH-TOKEN"
        prefs.oneDriveTokenExpiresAt = 123_456L
        prefs.oneDriveAccountEmail = "user@example.com"
        prefs.oneDriveAccountDisplayName = "User"
        prefs.oneDriveClientId = "client-id"
        prefs.oneDriveBasePath = "Custom/Zotero"
        prefs.cacheLimitBytes = 500L * 1024L * 1024L
        prefs.showAutoTags = true
        // Left by a "re-fetch everything" that did not complete, next to the sync error of the
        // library this wipe deletes.
        prefs.lastSyncFailureWasFullRefetch = true
        prefs.parseFailureCounts = mapOf("BROKEN1" to 1)
        prefs.parseFailureAppliedThroughVersion = 110L

        val result = prefs.clearAllSecrets()

        assertTrue("an in-memory store has no disk container to survive", result.isSuccess)
        assertNull(prefs.zoteroApiKey)
        assertNull(prefs.zoteroUserId)
        assertNull(prefs.zoteroUsername)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertNull(prefs.oneDriveClientId)
        assertTrue("parse-failure streaks belong to the deleted library", prefs.parseFailureCounts.isEmpty())
        assertEquals(
            "the applied-through baseline belongs to the deleted library",
            0L,
            prefs.parseFailureAppliedThroughVersion
        )
        assertFalse(
            "the sync error of the deleted library is gone, so its retry record must be too",
            prefs.lastSyncFailureWasFullRefetch
        )

        val snapshot = prefs.settingsFlow.value
        assertFalse(snapshot.hasZoteroApiKey)
        assertEquals("", snapshot.maskedZoteroApiKey)
        assertFalse(snapshot.hasOneDriveToken)
        assertNull(snapshot.zoteroUserId)
        assertNull(snapshot.oneDriveAccountEmail)
        assertNull(snapshot.oneDriveClientId)

        // Non-sensitive UI preferences are intentionally preserved (AppPreferences.kt:895-900).
        assertEquals(500L * 1024L * 1024L, prefs.cacheLimitBytes)
        assertTrue(prefs.showAutoTags)
    }
}
