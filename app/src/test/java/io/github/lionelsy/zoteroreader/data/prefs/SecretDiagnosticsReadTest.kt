package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.currentCrashSanitizerSecrets
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.SecretRedactor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Behaviour of the crash sanitizer's secret read ([AppPreferences.diagnosticsSecretValues]): the
 * read the sanitizer performs while a failure is being recorded must not take the preferences
 * state lock, replay parked operations, classify a failure into a downgrade, or leave a note and a
 * non-fatal record behind, while still reporting every stored credential. The tests drive only the
 * API that exists before the fix, so the same file compiles and runs against the old and the fixed
 * implementation.
 */
class SecretDiagnosticsReadTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()

    /**
     * Stands in for the encrypted disk store: an in-memory store behind counters, a write refusal
     * switch and per-method exception scripts. A refused write throws before touching the inner
     * store, so the resilient wrapper parks it exactly like a disk that refuses a commit.
     */
    private class ScriptedStore(override val strings: AppStrings) : SecretStore, BatchSecretReader {
        private val inner = InMemorySecretStore(strings)

        override val isHardwareBackedPersistent: Boolean = true
        override val isInsideSecureHardware: Boolean = true
        override val isStrongBoxBacked: Boolean = true

        /** Every write throws [IOException], leaving the resilient wrapper to park it. */
        var refuseWrites: Boolean = false

        private val getStringFailures = ArrayDeque<() -> Throwable>()
        private val getLongFailures = ArrayDeque<() -> Throwable>()
        private val readBatchFailures = ArrayDeque<() -> Throwable>()

        /** Runs once inside the next successful putString, after the value has landed. */
        var onNextPutStringSuccess: (() -> Unit)? = null

        /** Runs once inside the next successful putLong, after the value has landed. */
        var onNextPutLongSuccess: (() -> Unit)? = null

        /** Runs once inside the next successful removeKeys, after the keys are gone. */
        var onNextRemoveKeysSuccess: (() -> Unit)? = null

        var getStringCalls: Int = 0
            private set
        var getLongCalls: Int = 0
            private set
        var readBatchCalls: Int = 0
            private set

        /** Every write call, including the ones that throw. */
        var writeAttempts: Int = 0
            private set

        /** Write calls that reached the inner store. */
        var successfulWrites: Int = 0
            private set

        /** The last batch request the store received, whether it succeeded or threw. */
        var lastBatchRequest: SecretBatchRequest? = null
            private set

        fun resetCounts() {
            getStringCalls = 0
            getLongCalls = 0
            readBatchCalls = 0
            writeAttempts = 0
            successfulWrites = 0
            lastBatchRequest = null
        }

        fun failGetString(count: Int, error: () -> Throwable) {
            repeat(count) { getStringFailures.addLast(error) }
        }

        fun failGetLong(count: Int, error: () -> Throwable) {
            repeat(count) { getLongFailures.addLast(error) }
        }

        fun failReadBatch(count: Int, error: () -> Throwable) {
            repeat(count) { readBatchFailures.addLast(error) }
        }

        fun seedString(key: String, value: String) = inner.putString(key, value)

        fun storedString(key: String): String? = inner.getString(key)

        fun storedLong(key: String, defaultValue: Long = 0L): Long = inner.getLong(key, defaultValue)

        override fun getString(key: String): String? {
            getStringCalls++
            val failure = nextFailure(getStringFailures)
            if (failure != null) throw failure()
            return inner.getString(key)
        }

        override fun putString(key: String, value: String?) {
            writeAttempts++
            if (refuseWrites) throw IOException("simulated refused write")
            inner.putString(key, value)
            successfulWrites++
            val callback = onNextPutStringSuccess
            onNextPutStringSuccess = null
            callback?.invoke()
        }

        override fun getLong(key: String, defaultValue: Long): Long {
            getLongCalls++
            val failure = nextFailure(getLongFailures)
            if (failure != null) throw failure()
            return inner.getLong(key, defaultValue)
        }

        override fun putLong(key: String, value: Long) {
            writeAttempts++
            if (refuseWrites) throw IOException("simulated refused write")
            inner.putLong(key, value)
            successfulWrites++
            val callback = onNextPutLongSuccess
            onNextPutLongSuccess = null
            callback?.invoke()
        }

        override fun removeKeys(vararg keys: String) {
            writeAttempts++
            if (refuseWrites) throw IOException("simulated refused write")
            inner.removeKeys(*keys)
            successfulWrites++
            val callback = onNextRemoveKeysSuccess
            onNextRemoveKeysSuccess = null
            callback?.invoke()
        }

        override fun clearAll() {
            writeAttempts++
            if (refuseWrites) throw IOException("simulated refused write")
            inner.clearAll()
            successfulWrites++
        }

        override fun readBatch(request: SecretBatchRequest): SecretBatchResult {
            readBatchCalls++
            lastBatchRequest = request
            val failure = nextFailure(readBatchFailures)
            if (failure != null) throw failure()
            return inner.readBatch(request)
        }

        private fun nextFailure(queue: ArrayDeque<() -> Throwable>): (() -> Throwable)? =
            if (queue.isEmpty()) null else queue.removeFirst()
    }

    /**
     * Real container storage whose next successful write arms the readback failures and the single
     * rollback write failure of a master-key rotation window. Unlike the fixture in
     * SecretKeyRotationTest, the write failure is consumed by one write attempt, so the writes
     * after the failed rollback reach the disk again and the sign-out's second half is not parked.
     */
    private class RotationFlakyReadStorage(
        private val delegate: SecretContainerStorage
    ) : SecretContainerStorage {
        var failReadsAfterNextWrite: Int = 0
        var failWritesAfterNextWrite: Int = 0

        private var readsToFail: Int = 0
        private var writesToFail: Int = 0

        override fun exists(): Boolean = delegate.exists()

        override fun read(): ByteArray? {
            if (readsToFail > 0) {
                readsToFail--
                throw IOException("simulated readback failure")
            }
            return delegate.read()
        }

        override fun writeAtomically(bytes: ByteArray) {
            if (writesToFail > 0) {
                writesToFail--
                throw IOException("simulated rollback write failure")
            }
            delegate.writeAtomically(bytes)
            if (failReadsAfterNextWrite > 0) {
                readsToFail = failReadsAfterNextWrite
                failReadsAfterNextWrite = 0
            }
            if (failWritesAfterNextWrite > 0) {
                writesToFail = failWritesAfterNextWrite
                failWritesAfterNextWrite = 0
            }
        }

        override fun delete(): Boolean = delegate.delete()
    }

    /** Software AES keys per generation slot, standing in for the two Android Keystore aliases. */
    private class RotationTestKeyProvider : GenerationSecretKeyProvider {
        private val slots = arrayOfNulls<SecretKey>(2)

        fun hasKey(generation: Int): Boolean = slots[generation % 2] != null

        override fun createKeyForGeneration(generation: Int): SecretKey {
            val created = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            slots[generation % 2] = created
            return created
        }

        override fun loadOrCreateKeyForGeneration(generation: Int): SecretKey =
            slots[generation % 2] ?: createKeyForGeneration(generation)

        override fun loadExistingKeyForGeneration(generation: Int): SecretKey? =
            slots[generation % 2]

        override fun deleteKeyForGeneration(generation: Int): Boolean {
            slots[generation % 2] = null
            return true
        }

        override fun containsKeyForGeneration(generation: Int): Boolean =
            slots[generation % 2] != null

        override fun loadOrCreateKey(): SecretKey = loadOrCreateKeyForGeneration(0)

        override fun loadExistingKey(): SecretKey? = loadExistingKeyForGeneration(0)

        override fun deleteKey(): Boolean {
            slots[0] = null
            slots[1] = null
            return true
        }

        override fun containsKey(): Boolean = slots.any { it != null }

        override fun hardwareStatus(): SecretKeyHardwareStatus =
            SecretKeyHardwareStatus(insideSecureHardware = true, strongBoxBacked = true)

        override fun hardwareStatusForGeneration(generation: Int): SecretKeyHardwareStatus =
            SecretKeyHardwareStatus(insideSecureHardware = true, strongBoxBacked = true)
    }

    @Before
    fun resetCrashRecorderBefore() {
        SafeCrashRecorder.setExtraSecretsProvider(null)
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @After
    fun resetCrashRecorderAfter() {
        SafeCrashRecorder.setExtraSecretsProvider(null)
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    /** Installs the same provider the application registers, with an already-initialized lazy. */
    private fun installProductionProvider(prefs: AppPreferences) {
        SafeCrashRecorder.setExtraSecretsProvider { currentCrashSanitizerSecrets(lazyOf(prefs)) }
    }

    private fun newContainerFile(): File =
        File(tempFolder.newFolder(), NEW_SECRET_CONTAINER_FILE_NAME)

    /** Seeds all seven diagnostics keys with distinct, generically unremarkable sentinels. */
    private fun seedDiagnosticsSecrets(store: ScriptedStore): List<String> {
        val keys = listOf(
            AppPreferences.SECRET_ZOTERO_API_KEY,
            AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN,
            AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN,
            AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER,
            AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE,
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL,
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME
        )
        val values = listOf(
            "SEEDED_ZOTERO_KEY_1001",
            "SEEDED_ACCESS_TOKEN_1002",
            "SEEDED_REFRESH_TOKEN_1003",
            "SEEDED_PKCE_VERIFIER_1004",
            "SEEDED_OAUTH_STATE_1005",
            "SEEDED_ACCOUNT_EMAIL_1006",
            "SEEDED_ACCOUNT_NAME_1007"
        )
        keys.zip(values).forEach { (key, value) -> store.seedString(key, value) }
        return values
    }

    @Test
    fun aRecordMadeWhileAParkedWriteIsReplayedDoesNotBreakTheReplay() {
        val store = ScriptedStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        val token = "ACCESS_TOKEN_SENTINEL_4411"
        val parkedKey = "ZOTERO_KEY_SENTINEL_5522"
        prefs.oneDriveAccessToken = token
        store.refuseWrites = true
        prefs.zoteroApiKey = parkedKey
        assertNull(
            "the refused write must be parked, not stored on the delegate",
            store.storedString(AppPreferences.SECRET_ZOTERO_API_KEY)
        )

        store.refuseWrites = false
        store.resetCounts()
        store.onNextPutStringSuccess = {
            SafeCrashRecorder.recordNonFatal("probe", IllegalStateException("saw $token"))
        }
        try {
            installProductionProvider(prefs)
            SafeCrashRecorder.clearRecentNonFatalsForTest()

            val read = runCatching { prefs.zoteroApiKey }

            assertTrue(
                "reading the parked key must replay it without breaking the replay iterator; " +
                    "expected no exception, got ${read.exceptionOrNull()}",
                read.isSuccess
            )
            assertEquals("the getter must see the replayed value", parkedKey, read.getOrNull())
            assertEquals(
                "the replay must land the parked value on the delegate",
                parkedKey,
                store.storedString(AppPreferences.SECRET_ZOTERO_API_KEY)
            )
            assertEquals(
                "the parked write must be replayed exactly once, not once per re-entrant read",
                1,
                store.successfulWrites
            )
            val records = SafeCrashRecorder.getRecentNonFatals()
            assertEquals("the replay must have written the one probe record: $records", 1, records.size)
            val record = records.single()
            assertTrue(
                "the probe record must be the one recorded during replay: $record",
                record.contains("[probe]")
            )
            assertFalse(
                "the non-fatal record must not contain the stored access token: $record",
                record.contains(token)
            )
            assertTrue(
                "the stored access token must be redacted in the record: $record",
                record.contains(SecretRedactor.REDACTED)
            )
        } finally {
            SafeCrashRecorder.setExtraSecretsProvider(null)
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun aRotationThatFailedItsRollbackKeepsTheRetainedCredentialWhenDiagnosticsAskForSecrets() {
        val file = newContainerFile()
        val provider = RotationTestKeyProvider()
        val storage = RotationFlakyReadStorage(AtomicFileContainerStorage(file))
        val delegate = KeystoreSecretStore(
            storage = storage,
            keyProvider = provider,
            strings = strings
        )
        val retainedKey = "ROTATION_RETAINED_KEY_3311"
        val removedToken = "ROTATION_REMOVED_TOKEN_4422"
        // Seed before arming any failure: the rotation needs previous bytes and generation 0.
        delegate.putString(AppPreferences.SECRET_ZOTERO_API_KEY, retainedKey)
        delegate.putString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, removedToken)
        var destroyCalls = 0
        val resilient = ResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = {
                destroyCalls++
                destroySecretContainer(AtomicFileContainerStorage(file), provider)
            }
        )
        val prefs = AppPreferences.createForTesting(secretStore = resilient, strings = strings)

        // The next write is the new container; the two reads after it fail verification, and the
        // rollback write fails once. Everything after that succeeds again.
        storage.failReadsAfterNextWrite = 2
        storage.failWritesAfterNextWrite = 1
        try {
            installProductionProvider(prefs)

            val removal = prefs.signOutOneDriveSession()

            assertEquals(
                "a failed rollback must still report the removal as persisted",
                CredentialRemoval.PERSISTED,
                removal
            )
            assertEquals(
                "the diagnostics read in the rotation window must not destroy the container",
                0,
                destroyCalls
            )
            assertTrue("the store must still be persisting to disk", prefs.isSecureStorageAvailable)
            assertEquals(
                "the retained Zotero Key must still be readable after the sign-out",
                retainedKey,
                prefs.zoteroApiKey
            )
            assertNull("the signed-out refresh token must be gone", prefs.oneDriveRefreshToken)
            assertTrue("the new generation key must be kept", provider.hasKey(1))
            assertEquals(
                "a store reopened from the disk must still read the retained Zotero Key",
                retainedKey,
                KeystoreSecretStore(
                    storage = AtomicFileContainerStorage(file),
                    keyProvider = provider,
                    strings = strings
                ).getString(AppPreferences.SECRET_ZOTERO_API_KEY)
            )
        } finally {
            SafeCrashRecorder.setExtraSecretsProvider(null)
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun aDiagnosticsReadDoesNotReplayParkedWrites() {
        val store = ScriptedStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        val oldKey = "OLD_ZOTERO_KEY_1101"
        val oldToken = "OLD_ACCESS_TOKEN_1102"
        val newKey = "NEW_ZOTERO_KEY_1103"
        val newToken = "NEW_ACCESS_TOKEN_1104"
        prefs.zoteroApiKey = oldKey
        prefs.oneDriveAccessToken = oldToken
        store.refuseWrites = true
        prefs.zoteroApiKey = newKey
        prefs.oneDriveAccessToken = newToken
        store.resetCounts()

        val values = prefs.diagnosticsSecretValues()

        assertEquals("the parked values must answer the diagnostics read", listOf(newKey, newToken), values)
        assertEquals(
            "the delegate must still hold the old key, proving the answer came from the overlay",
            oldKey,
            store.storedString(AppPreferences.SECRET_ZOTERO_API_KEY)
        )
        assertEquals(
            "the delegate must still hold the old token, proving the answer came from the overlay",
            oldToken,
            store.storedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN)
        )
        assertEquals(
            "a diagnostics read must not attempt to replay parked writes",
            0,
            store.writeAttempts
        )
    }

    @Test
    fun aConfirmedCorruptReadIsReportedAsMissingAndDoesNotGiveUpOnTheDisk() {
        val store = ScriptedStore(strings)
        var destroyCalls = 0
        val resilient = ResilientSecretStore(
            delegate = store,
            deleteDiskContainer = {
                destroyCalls++
                ContainerDestruction(filesGone = true, keyDeleted = true)
            }
        )
        val prefs = AppPreferences.createForTesting(secretStore = resilient, strings = strings)
        val parkedKey = "PARKED_KEY_SENTINEL_8811"
        store.refuseWrites = true
        prefs.zoteroApiKey = parkedKey
        store.failReadBatch(1) { AEADBadTagException("simulated corrupt container") }
        store.failGetString(1) { AEADBadTagException("simulated corrupt container") }
        store.resetCounts()
        SafeCrashRecorder.clearRecentNonFatalsForTest()

        val values = prefs.diagnosticsSecretValues()

        assertEquals("only the parked value is known to the diagnostics read", listOf(parkedKey), values)
        assertEquals("a diagnostics read must not destroy the container", 0, destroyCalls)
        assertTrue("a failed diagnostics read must not downgrade the store", prefs.isSecureStorageAvailable)
        val records = SafeCrashRecorder.getRecentNonFatals()
        assertTrue("a failed diagnostics read must leave no non-fatal record: $records", records.isEmpty())
        assertEquals("a confirmed-corrupt read is not retried", 1, store.readBatchCalls)

        // The store was left on the disk, so a later ordinary read that finds corruption degrades.
        store.refuseWrites = false
        val ordinary = prefs.oneDriveAccessToken

        assertNull("the corrupt ordinary read returns no value", ordinary)
        assertEquals("an ordinary confirmed-corrupt read still destroys the container", 1, destroyCalls)
        assertFalse(
            "an ordinary confirmed-corrupt read still downgrades the store",
            prefs.isSecureStorageAvailable
        )
    }

    @Test
    fun aDiagnosticsReadNeitherClearsNorSetsTheTemporarilyUnavailableNote() {
        val store = ScriptedStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        val storedKey = "NOTE_SENTINEL_KEY_3301"
        prefs.zoteroApiKey = storedKey
        store.failGetString(2) { ProviderException("simulated keystore daemon restart") }

        assertNull("two failed reads must leave the stored key unreadable", prefs.zoteroApiKey)
        val unavailableNote = strings.format(
            R.string.settings_secret_temporarily_unavailable,
            "ProviderException"
        )
        assertEquals(
            "a transient failure must show the temporarily-unavailable note",
            unavailableNote,
            prefs.secureStorageError
        )
        SafeCrashRecorder.clearRecentNonFatalsForTest()

        val values = prefs.diagnosticsSecretValues()

        assertEquals(
            "the delegate is healthy again, so the diagnostics read succeeds",
            listOf(storedKey),
            values
        )
        assertEquals(
            "a successful diagnostics read must not clear the temporarily-unavailable note",
            unavailableNote,
            prefs.secureStorageError
        )
        val records = SafeCrashRecorder.getRecentNonFatals()
        assertTrue("a successful diagnostics read must leave no non-fatal record: $records", records.isEmpty())

        assertEquals("an ordinary read succeeds once the delegate is healthy", storedKey, prefs.zoteroApiKey)
        assertNull(
            "a successful ordinary read clears the temporarily-unavailable note",
            prefs.secureStorageError
        )
    }

    @Test
    fun aRecordMadeDuringAWriteIsRedactedWithTheStoredSecretsAndTheWriteStillLands() {
        val store = ScriptedStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        val token = "ACCESS_TOKEN_SENTINEL_7711"
        val writeValue = 1_700_000_123_456L
        prefs.oneDriveAccessToken = token
        store.resetCounts()
        store.onNextPutLongSuccess = {
            SafeCrashRecorder.recordNonFatal("probe", IllegalStateException("saw $token"))
        }
        try {
            installProductionProvider(prefs)
            SafeCrashRecorder.clearRecentNonFatalsForTest()

            val write = runCatching { prefs.oneDriveOAuthStateCreatedAt = writeValue }

            assertTrue(
                "writing a long key while the sanitizer records must not break the replay iterator; " +
                    "expected no exception, got ${write.exceptionOrNull()}",
                write.isSuccess
            )
            assertEquals(
                "the long write must land on the delegate",
                writeValue,
                store.storedLong(AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT)
            )
            assertEquals(
                "the getter must read back the stored long value",
                writeValue,
                prefs.oneDriveOAuthStateCreatedAt
            )
            assertEquals(
                "the long write must be attempted exactly once, not once per re-entrant read",
                1,
                store.writeAttempts
            )
            val records = SafeCrashRecorder.getRecentNonFatals()
            assertEquals("the write must have written the one probe record: $records", 1, records.size)
            val record = records.single()
            assertTrue(
                "the probe record must be the one recorded during the write: $record",
                record.contains("[probe]")
            )
            assertFalse(
                "the non-fatal record must not contain the stored access token: $record",
                record.contains(token)
            )
            assertTrue(
                "the stored access token must be redacted in the record: $record",
                record.contains(SecretRedactor.REDACTED)
            )
        } finally {
            SafeCrashRecorder.setExtraSecretsProvider(null)
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun aTransientFailureFollowedByACorruptOneIsNotTreatedAsCorruption() {
        val store = ScriptedStore(strings)
        var destroyCalls = 0
        val resilient = ResilientSecretStore(
            delegate = store,
            deleteDiskContainer = {
                destroyCalls++
                ContainerDestruction(filesGone = true, keyDeleted = true)
            }
        )
        val prefs = AppPreferences.createForTesting(secretStore = resilient, strings = strings)
        store.resetCounts()
        store.failReadBatch(1) { IOException("simulated transient read failure") }
        store.failReadBatch(1) { AEADBadTagException("simulated corrupt container") }
        SafeCrashRecorder.clearRecentNonFatalsForTest()

        val values = prefs.diagnosticsSecretValues()

        assertTrue("every key must be reported as missing when both reads fail: $values", values.isEmpty())
        assertTrue("a corrupt-looking retry must not downgrade the store", prefs.isSecureStorageAvailable)
        assertEquals("a failed diagnostics read must not destroy the container", 0, destroyCalls)
        val records = SafeCrashRecorder.getRecentNonFatals()
        assertTrue("a failed diagnostics read must leave no non-fatal record: $records", records.isEmpty())
        assertEquals("a transient first failure is retried exactly once", 2, store.readBatchCalls)
    }

    @Test
    fun aDiagnosticsReadThatFailsTwiceLeavesNoNoteAndNoRecord() {
        val store = ScriptedStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.resetCounts()
        store.failReadBatch(2) { ProviderException("simulated keystore daemon restart") }
        SafeCrashRecorder.clearRecentNonFatalsForTest()

        val values = prefs.diagnosticsSecretValues()

        assertTrue("every key must be reported as missing: $values", values.isEmpty())
        assertNull(
            "a failed diagnostics read must not leave the temporarily-unavailable note",
            prefs.secureStorageError
        )
        val records = SafeCrashRecorder.getRecentNonFatals()
        assertTrue("a failed diagnostics read must leave no non-fatal record: $records", records.isEmpty())
        assertTrue("a failed diagnostics read must not downgrade the store", prefs.isSecureStorageAvailable)
        assertEquals("both reads of the single immediate retry must have been used", 2, store.readBatchCalls)
    }

    @Test
    fun aParkedNewValueSurvivesWhenAReplayWouldSucceedButTheReadFails() {
        val store = ScriptedStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        val parkedKey = "PARKED_KEY_SENTINEL_6633"
        store.refuseWrites = true
        prefs.zoteroApiKey = parkedKey
        store.refuseWrites = false
        store.failReadBatch(2) { ProviderException("simulated keystore daemon restart") }
        store.resetCounts()

        val values = prefs.diagnosticsSecretValues()

        assertEquals(
            "the parked value must answer the diagnostics read even though the delegate read fails",
            listOf(parkedKey),
            values
        )
        assertEquals(
            "the diagnostics read must answer from the parked write without replaying it",
            0,
            store.writeAttempts
        )
    }

    @Test
    fun aHealthyStoreIsReadOnceInOneBatchAndNothingIsWritten() {
        val store = ScriptedStore(strings)
        val sentinels = seedDiagnosticsSecrets(store)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.resetCounts()

        val values = prefs.diagnosticsSecretValues()

        assertEquals("all seven stored credentials must be reported", sentinels.toSet(), values.toSet())
        assertEquals(7, values.size)
        assertEquals("a healthy diagnostics read must decrypt the container once", 1, store.readBatchCalls)
        assertEquals("a batch-capable store must not be read key by key", 0, store.getStringCalls)
        assertEquals(0, store.getLongCalls)
        assertEquals("a diagnostics read must not write or remove anything", 0, store.writeAttempts)
        assertEquals(
            "the batch request must be the diagnostics request",
            AppPreferences.DIAGNOSTICS_SECRET_BATCH,
            store.lastBatchRequest
        )
    }

    @Test
    fun aParkedNullWriteHidesTheValueTheDiskStillHolds() {
        val store = ScriptedStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        val oldRefresh = "OLD_REFRESH_TOKEN_2201"
        val oldState = "OLD_OAUTH_STATE_2202"
        prefs.oneDriveRefreshToken = oldRefresh
        prefs.oneDriveOAuthState = oldState
        store.refuseWrites = true
        prefs.oneDriveRefreshToken = null
        prefs.oneDriveOAuthState = null

        val values = prefs.diagnosticsSecretValues()

        assertEquals(
            "the disk must still hold the old refresh token",
            oldRefresh,
            store.storedString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN)
        )
        assertEquals(
            "the disk must still hold the old OAuth state",
            oldState,
            store.storedString(AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE)
        )
        assertFalse("a parked null write must hide the old refresh token: $values", values.contains(oldRefresh))
        assertFalse("a parked null write must hide the old OAuth state: $values", values.contains(oldState))
        assertTrue("no other credential was stored, so nothing may be reported: $values", values.isEmpty())
    }

    @Test
    fun aTransientReadFailureIsRetriedOnceAndLeavesNoNote() {
        val store = ScriptedStore(strings)
        val sentinels = seedDiagnosticsSecrets(store)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.resetCounts()
        store.failReadBatch(1) { ProviderException("simulated keystore daemon restart") }
        SafeCrashRecorder.clearRecentNonFatalsForTest()

        val values = prefs.diagnosticsSecretValues()

        assertEquals("the retried batch read must return every credential", sentinels.toSet(), values.toSet())
        assertEquals("the transient failure must be retried exactly once", 2, store.readBatchCalls)
        val records = SafeCrashRecorder.getRecentNonFatals()
        assertTrue("a recovered diagnostics read must leave no non-fatal record: $records", records.isEmpty())
        assertNull("a recovered diagnostics read must leave no note", prefs.secureStorageError)
    }

    @Test
    fun valuesWrittenAfterADowngradeAreReportedFromMemory() {
        val store = ScriptedStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.failGetString(1) { AEADBadTagException("simulated corrupt container") }

        val downgrade = runCatching { prefs.zoteroApiKey }

        assertTrue(
            "a confirmed-corrupt read must downgrade instead of throwing: ${downgrade.exceptionOrNull()}",
            downgrade.isSuccess
        )
        assertFalse("the store must have downgraded to memory", prefs.isSecureStorageAvailable)
        assertFalse(
            "the published snapshot must show the downgraded store",
            prefs.settingsFlow.value.isSecureStorageAvailable
        )
        val memoryToken = "MEMORY_ONLY_TOKEN_5501"
        store.resetCounts()
        prefs.oneDriveAccessToken = memoryToken
        assertEquals("a write after the downgrade must not reach the delegate", 0, store.writeAttempts)

        assertEquals(
            "the diagnostics read must report the value written to the memory fallback",
            listOf(memoryToken),
            prefs.diagnosticsSecretValues()
        )
    }

    @Test
    fun valuesWrittenThisProcessAreReportedWhenTheStoreRunsOnADetachedMemoryDelegate() {
        val resilient = ResilientSecretStore(InMemorySecretStore(strings))
        val prefs = AppPreferences.createForTesting(secretStore = resilient, strings = strings)
        val apiKey = "DETACHED_MEMORY_KEY_9101"
        val accessToken = "DETACHED_MEMORY_TOKEN_9102"
        prefs.zoteroApiKey = apiKey
        prefs.oneDriveAccessToken = accessToken

        val values = prefs.diagnosticsSecretValues()

        assertEquals(
            "values written to the in-memory delegate in this process must be reported",
            listOf(apiKey, accessToken),
            values
        )
    }

    @Test
    fun aHealthyKeystoreBackedStoreReportsItsStoredSecrets() {
        val file = newContainerFile()
        val keyProvider = RotationTestKeyProvider()
        val storage = RotationFlakyReadStorage(AtomicFileContainerStorage(file))
        val delegate = KeystoreSecretStore(
            storage = storage,
            keyProvider = keyProvider,
            strings = strings
        )
        val apiKey = "KEYSTORE_ZOTERO_KEY_6101"
        val accessToken = "KEYSTORE_ACCESS_TOKEN_6102"
        // Seed through the real delegate so the container is written under generation 0.
        delegate.putString(AppPreferences.SECRET_ZOTERO_API_KEY, apiKey)
        delegate.putString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, accessToken)
        var destroyCalls = 0
        val resilient = ResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = {
                destroyCalls++
                destroySecretContainer(AtomicFileContainerStorage(file), keyProvider)
            }
        )
        val prefs = AppPreferences.createForTesting(secretStore = resilient, strings = strings)

        assertTrue("a seeded keystore store must be persisting", prefs.isSecureStorageAvailable)
        val values = prefs.diagnosticsSecretValues()

        assertEquals(
            "the diagnostics read must reach the real keystore delegate and report its stored credentials",
            listOf(apiKey, accessToken),
            values
        )
        assertEquals("a healthy diagnostics read must not destroy the container", 0, destroyCalls)
    }
}
