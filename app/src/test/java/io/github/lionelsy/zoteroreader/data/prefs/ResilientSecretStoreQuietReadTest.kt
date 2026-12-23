package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.security.ProviderException
import javax.crypto.AEADBadTagException

/**
 * Direct contract of the resilient store's quiet read, the batch read the crash sanitizer uses.
 * Unlike [ResilientSecretStore.readBatch] it never replays parked operations or attempts a write,
 * and a failing delegate read neither downgrades the store nor leaves a requested key out of the
 * result: every requested key comes back from the parked overlay, the delegate or the defaults.
 */
class ResilientSecretStoreQuietReadTest {

    private val strings = ResourceFileAppStrings()

    private class RecordingStore(override val strings: AppStrings) : SecretStore, BatchSecretReader {
        private val inner = InMemorySecretStore(strings)

        override val isHardwareBackedPersistent: Boolean = true
        override val isInsideSecureHardware: Boolean = true
        override val isStrongBoxBacked: Boolean = true

        val batchRequests = mutableListOf<SecretBatchRequest>()
        private val getStringFailures = ArrayDeque<() -> Throwable>()
        private val readBatchFailures = ArrayDeque<() -> Throwable>()

        /** When set, [readBatch] answers with these values only instead of the in-memory ones. */
        var partialBatchResult: Map<String, SecretBatchValue>? = null

        var getStringCalls: Int = 0
            private set
        var getLongCalls: Int = 0
            private set
        var readBatchCalls: Int = 0
            private set

        /** Every write call, including the refused ones that leave the operation parked. */
        var writeAttempts: Int = 0
            private set

        fun resetCounts() {
            batchRequests.clear()
            getStringCalls = 0
            getLongCalls = 0
            readBatchCalls = 0
            writeAttempts = 0
        }

        fun failGetString(count: Int, error: () -> Throwable) {
            repeat(count) { getStringFailures.addLast(error) }
        }

        fun failReadBatch(count: Int, error: () -> Throwable) {
            repeat(count) { readBatchFailures.addLast(error) }
        }

        fun seedString(key: String, value: String) = inner.putString(key, value)

        fun storedString(key: String): String? = inner.getString(key)

        override fun getString(key: String): String? {
            getStringCalls++
            val failure = nextFailure(getStringFailures)
            if (failure != null) throw failure()
            return inner.getString(key)
        }

        override fun putString(key: String, value: String?) {
            writeAttempts++
            throw IOException("disk unavailable")
        }

        override fun getLong(key: String, defaultValue: Long): Long {
            getLongCalls++
            return inner.getLong(key, defaultValue)
        }

        override fun putLong(key: String, value: Long) {
            writeAttempts++
            throw IOException("disk unavailable")
        }

        override fun removeKeys(vararg keys: String) {
            writeAttempts++
            throw IOException("disk unavailable")
        }

        override fun clearAll() {
            writeAttempts++
            throw IOException("disk unavailable")
        }

        override fun readBatch(request: SecretBatchRequest): SecretBatchResult {
            readBatchCalls++
            batchRequests += request
            val failure = nextFailure(readBatchFailures)
            if (failure != null) throw failure()
            partialBatchResult?.let { return SecretBatchResult(it) }
            return inner.readBatch(request)
        }

        private fun nextFailure(queue: ArrayDeque<() -> Throwable>): (() -> Throwable)? =
            if (queue.isEmpty()) null else queue.removeFirst()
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

    @Test
    fun parkedAnswersOverrideTheDelegateAndLeaveItTheUnparkedKeys() {
        val store = RecordingStore(strings)
        val resilient = ResilientSecretStore(store)
        resilient.removeKeys("stored")
        resilient.putString("mixed", "text")
        resilient.putLong("number", 9L)
        store.resetCounts()
        val request = SecretBatchRequest(
            stringKeys = setOf("stored", "number"),
            longKeys = setOf("mixed", "missing"),
            longDefaults = mapOf("missing" to 7L)
        )

        val batch = resilient.readBatchQuietly(request)

        assertEquals(SecretBatchValue.Text(null), batch.values["stored"])
        assertEquals("a parked PutLong reads as no string", SecretBatchValue.Text(null), batch.values["number"])
        assertEquals("a parked PutString reads as the long default", SecretBatchValue.Number(0L), batch.values["mixed"])
        assertEquals(SecretBatchValue.Number(7L), batch.values["missing"])
        assertEquals("the quiet read must reach the delegate once", 1, store.readBatchCalls)
        val delegated = store.batchRequests.single()
        assertEquals("parked string keys must not be sent to the delegate", emptySet<String>(), delegated.stringKeys)
        assertEquals("only the unparked long key reaches the delegate", setOf("missing"), delegated.longKeys)
        assertEquals("the delegate must see the request's long defaults", request.longDefaults, delegated.longDefaults)
        assertEquals("a batch-capable delegate is not read key by key", 0, store.getStringCalls)
        assertEquals(0, store.getLongCalls)
        assertEquals("a quiet read must not attempt a replay write", 0, store.writeAttempts)
    }

    @Test
    fun nothingReachesTheDelegateWhenEveryKeyIsParked() {
        val store = RecordingStore(strings)
        val resilient = ResilientSecretStore(store)
        resilient.removeKeys("removed")
        resilient.putString("text", "parked-text")
        resilient.putLong("number", 42L)
        store.resetCounts()
        val request = SecretBatchRequest(
            stringKeys = setOf("removed", "text"),
            longKeys = setOf("number")
        )

        val batch = resilient.readBatchQuietly(request)

        assertEquals(SecretBatchValue.Text(null), batch.values["removed"])
        assertEquals(SecretBatchValue.Text("parked-text"), batch.values["text"])
        assertEquals(SecretBatchValue.Number(42L), batch.values["number"])
        assertTrue("the delegate must not have been asked anything: ${store.batchRequests}", store.batchRequests.isEmpty())
        assertEquals("every requested key is parked, so the delegate gets no batch read", 0, store.readBatchCalls)
        assertEquals(0, store.getStringCalls)
        assertEquals(0, store.getLongCalls)
        assertEquals("a quiet read must not attempt a replay write", 0, store.writeAttempts)
    }

    @Test
    fun everyRequestedKeyIsAnsweredWhenTheDelegateAnswersPartlyOrThrows() {
        val request = SecretBatchRequest(
            stringKeys = setOf("present", "absent"),
            longKeys = setOf("storedNumber", "missingNumber"),
            longDefaults = mapOf("missingNumber" to 7L)
        )

        // The delegate answers only part of the request.
        val partialStore = RecordingStore(strings).apply {
            partialBatchResult = mapOf(
                "present" to SecretBatchValue.Text("value"),
                "storedNumber" to SecretBatchValue.Number(42L)
            )
        }
        val partial = ResilientSecretStore(partialStore).readBatchQuietly(request)
        assertQuietResult(
            partial,
            mapOf(
                "present" to SecretBatchValue.Text("value"),
                "absent" to SecretBatchValue.Text(null),
                "storedNumber" to SecretBatchValue.Number(42L),
                "missingNumber" to SecretBatchValue.Number(7L)
            ),
            "a partial delegate answer"
        )
        assertEquals("a partial answer is one read", 1, partialStore.readBatchCalls)
        assertEquals(0, partialStore.writeAttempts)

        // Two possibly transient failures: retried exactly once, then every key falls back to default.
        val transientStore = RecordingStore(strings)
        transientStore.failReadBatch(2) { ProviderException("keystore daemon restarted") }
        val transientResilient = ResilientSecretStore(transientStore)
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val transient = transientResilient.readBatchQuietly(request)
        assertQuietResult(
            transient,
            mapOf(
                "present" to SecretBatchValue.Text(null),
                "absent" to SecretBatchValue.Text(null),
                "storedNumber" to SecretBatchValue.Number(0L),
                "missingNumber" to SecretBatchValue.Number(7L)
            ),
            "a transient failure retried once"
        )
        assertEquals("a transient first failure is retried exactly once", 2, transientStore.readBatchCalls)
        assertTrue("a failed quiet read must not downgrade the store", transientResilient.isHardwareBackedPersistent)
        assertTrue(
            "a failed quiet read must leave no non-fatal record",
            SafeCrashRecorder.getRecentNonFatals().isEmpty()
        )

        // A confirmed-corrupt failure: not retried, not classified into a downgrade, keys defaulted.
        var destroyCalls = 0
        val corruptStore = RecordingStore(strings)
        corruptStore.failReadBatch(1) { AEADBadTagException("simulated corrupt container") }
        val corruptResilient = ResilientSecretStore(
            delegate = corruptStore,
            deleteDiskContainer = {
                destroyCalls++
                ContainerDestruction(filesGone = true, keyDeleted = true)
            }
        )
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val corrupt = corruptResilient.readBatchQuietly(request)
        assertQuietResult(
            corrupt,
            mapOf(
                "present" to SecretBatchValue.Text(null),
                "absent" to SecretBatchValue.Text(null),
                "storedNumber" to SecretBatchValue.Number(0L),
                "missingNumber" to SecretBatchValue.Number(7L)
            ),
            "a confirmed-corrupt failure"
        )
        assertEquals("a confirmed-corrupt read is not retried", 1, corruptStore.readBatchCalls)
        assertEquals("a failed quiet read must not destroy the container", 0, destroyCalls)
        assertTrue("a failed quiet read must not downgrade the store", corruptResilient.isHardwareBackedPersistent)
        assertTrue(
            "a failed quiet read must leave no non-fatal record",
            SafeCrashRecorder.getRecentNonFatals().isEmpty()
        )
    }

    @Test
    fun aDowngradedStoreAnswersFromMemory() {
        val store = RecordingStore(strings)
        store.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "ON_DISK_KEY_0001")
        store.seedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, "ON_DISK_TOKEN_0002")
        val resilient = ResilientSecretStore(store)
        store.failGetString(1) { AEADBadTagException("simulated corrupt container") }

        assertNull(
            "a confirmed-corrupt read degrades instead of throwing",
            resilient.getString(AppPreferences.SECRET_ZOTERO_API_KEY)
        )
        assertFalse("the store must have downgraded to memory", resilient.isHardwareBackedPersistent)
        val memoryToken = "MEMORY_ONLY_TOKEN_0003"
        resilient.putString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, memoryToken)
        store.resetCounts()
        assertEquals(
            "the disk delegate still holds its pre-downgrade token",
            "ON_DISK_TOKEN_0002",
            store.storedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN)
        )

        val batch = resilient.readBatchQuietly(
            SecretBatchRequest(
                stringKeys = setOf(
                    AppPreferences.SECRET_ZOTERO_API_KEY,
                    AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN,
                    "never_stored"
                )
            )
        )

        assertEquals(
            "the memory fallback holds no API key after the downgrade",
            SecretBatchValue.Text(null),
            batch.values[AppPreferences.SECRET_ZOTERO_API_KEY]
        )
        assertEquals(
            "a value written after the downgrade must be answered from memory",
            SecretBatchValue.Text(memoryToken),
            batch.values[AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN]
        )
        assertEquals(
            "a key absent from memory reads as missing",
            SecretBatchValue.Text(null),
            batch.values["never_stored"]
        )
        assertEquals("a downgraded store must not read the delegate", 0, store.readBatchCalls)
        assertEquals(0, store.getStringCalls)
        assertEquals(0, store.getLongCalls)
        assertEquals("a quiet read must not attempt a replay write", 0, store.writeAttempts)
    }

    private fun assertQuietResult(
        result: SecretBatchResult,
        expected: Map<String, SecretBatchValue>,
        what: String
    ) {
        assertEquals("$what must answer exactly the requested keys", expected.keys, result.values.keys)
        expected.forEach { (key, value) ->
            assertEquals("$what must answer $key", value, result.values[key])
        }
    }

    @Test
    fun aParkedLongKeyAnswersTheRequestsDefaultForRemoveAndTypeMismatch() {
        val store = RecordingStore(strings)
        val resilient = ResilientSecretStore(store)
        // Both writes are refused by the delegate, so a removal and a type-mismatched string
        // stay parked in the overlay for different long keys.
        resilient.removeKeys("removedLong")
        resilient.putString("typedLong", "text")
        store.resetCounts()
        val request = SecretBatchRequest(
            longKeys = setOf("removedLong", "typedLong"),
            longDefaults = mapOf("removedLong" to 7L, "typedLong" to 9L)
        )

        val batch = resilient.readBatchQuietly(request)

        assertEquals(
            "a parked Remove on a long key reads as the long default",
            SecretBatchValue.Number(7L),
            batch.values["removedLong"]
        )
        assertEquals(
            "a parked PutString on a long key reads as the long default",
            SecretBatchValue.Number(9L),
            batch.values["typedLong"]
        )
        assertEquals("both keys are parked, so the delegate is not read", 0, store.readBatchCalls)
        assertEquals("a quiet read must not attempt a replay write", 0, store.writeAttempts)
    }
}
