package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.currentCrashSanitizerSecrets
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.AEADBadTagException

/**
 * Real-thread behaviour of the crash sanitizer's diagnostics read. A failure recorded while a
 * thread holds the encrypted store's own lock must not need the preferences state lock: taking it
 * closes an ABBA cycle with a secret mutation that already holds the state lock and waits for the
 * store lock. The last case keeps the quiet read under the store's own monitor, so it never
 * overlaps a delegate batch read that already holds it. Everything is observed through public and
 * internal APIs; no source text is inspected.
 */
class SecretDiagnosticsDeadlockTest {

    private val strings = ResourceFileAppStrings()

    /**
     * Stands in for the encrypted disk store. Reads and writes reach an in-memory delegate unless
     * one of the two independent gates is armed, so a test can park one thread inside the store's
     * read path while it holds the resilient lock and let another thread exercise the lock order
     * from outside. Each gate holds its thread for a bounded 30 s; the main thread fails first if
     * the expected arrival never happens.
     */
    private class GatedStore(override val strings: AppStrings) : SecretStore, BatchSecretReader {
        private val lock = Any()
        private val inner = InMemorySecretStore(strings)

        /** The seven credentials the diagnostics batch reads, distinct and long enough to strip. */
        val sentinels: Map<String, String> = linkedMapOf(
            AppPreferences.SECRET_ZOTERO_API_KEY to "SENTINEL-ZOTERO-KEY-01",
            AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN to "SENTINEL-ACCESS-TOKEN-02",
            AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN to "SENTINEL-REFRESH-TOKEN-03",
            AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER to "SENTINEL-PKCE-VERIFIER-04",
            AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE to "SENTINEL-OAUTH-STATE-05",
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL to "SENTINEL-ACCOUNT-EMAIL-06",
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME to "SENTINEL-DISPLAY-NAME-07"
        )

        init {
            sentinels.forEach { (key, value) -> inner.putString(key, value) }
        }

        override val isHardwareBackedPersistent: Boolean = true
        override val isInsideSecureHardware: Boolean = true
        override val isStrongBoxBacked: Boolean = true

        @Volatile
        var getStringCalls: Int = 0
            private set

        @Volatile
        var writeCalls: Int = 0
            private set

        @Volatile
        var readBatchCalls: Int = 0
            private set

        /** Largest number of threads that were ever inside [readBatch] at the same time. */
        @Volatile
        var maxConcurrentReadBatch: Int = 0
            private set
        private var activeReadBatch: Int = 0

        // Key gate: a read of the gated key parks on the latches, then consumes one scripted throw.
        @Volatile
        private var gatedKey: String? = null
        val keyGateEntered = CountDownLatch(1)
        val releaseKeyGate = CountDownLatch(1)
        private val keyGateFailures = ArrayDeque<Throwable>()

        // Batch gate: an armed readBatch parks on the latches before touching the inner store.
        @Volatile
        private var batchGateArmed: Boolean = false
        val batchGateEntered = CountDownLatch(1)
        val releaseBatchGate = CountDownLatch(1)

        fun resetCounters() {
            synchronized(lock) {
                getStringCalls = 0
                writeCalls = 0
                readBatchCalls = 0
                maxConcurrentReadBatch = 0
            }
        }

        fun armKeyGate(key: String, vararg failures: Throwable) {
            synchronized(lock) {
                gatedKey = key
                keyGateFailures.clear()
                failures.forEach { keyGateFailures.addLast(it) }
            }
        }

        fun armBatchGate() {
            batchGateArmed = true
        }

        override fun getString(key: String): String? {
            synchronized(lock) { getStringCalls++ }
            if (key == gatedKey) {
                keyGateEntered.countDown()
                releaseKeyGate.await(GATE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                val failure = synchronized(lock) {
                    if (keyGateFailures.isEmpty()) null else keyGateFailures.removeFirst()
                }
                if (failure != null) throw failure
            }
            return inner.getString(key)
        }

        override fun putString(key: String, value: String?) {
            synchronized(lock) { writeCalls++ }
            inner.putString(key, value)
        }

        override fun getLong(key: String, defaultValue: Long): Long = inner.getLong(key, defaultValue)

        override fun putLong(key: String, value: Long) {
            synchronized(lock) { writeCalls++ }
            inner.putLong(key, value)
        }

        override fun removeKeys(vararg keys: String) {
            synchronized(lock) { writeCalls++ }
            inner.removeKeys(*keys)
        }

        override fun clearAll() {
            synchronized(lock) { writeCalls++ }
            inner.clearAll()
        }

        override fun readBatch(request: SecretBatchRequest): SecretBatchResult {
            synchronized(lock) {
                readBatchCalls++
                activeReadBatch++
                if (activeReadBatch > maxConcurrentReadBatch) {
                    maxConcurrentReadBatch = activeReadBatch
                }
            }
            try {
                if (batchGateArmed) {
                    batchGateEntered.countDown()
                    releaseBatchGate.await(GATE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
                return inner.readBatch(request)
            } finally {
                synchronized(lock) { activeReadBatch-- }
            }
        }

        companion object {
            private const val GATE_TIMEOUT_SECONDS = 30L
        }
    }

    @Before
    fun resetCrashRecorderBeforeTest() {
        SafeCrashRecorder.setExtraSecretsProvider(null)
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @After
    fun resetCrashRecorderAfterTest() {
        SafeCrashRecorder.setExtraSecretsProvider(null)
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @Test
    fun aTransientFailureRecordedUnderTheStoreLockDoesNotDeadlockWithAMutationHoldingTheStateLock() {
        val store = GatedStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.resetCounters()
        val sentinels = store.sentinels
        val apiKeySentinel = sentinels.getValue(AppPreferences.SECRET_ZOTERO_API_KEY)
        val accessTokenSentinel = sentinels.getValue(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN)
        val transientMessage =
            "keystore daemon restarted while reading $apiKeySentinel and $accessTokenSentinel"
        // attempt() retries a possibly transient failure once before noteTransientFailure records
        // it, so the delegate has to throw twice for the reader to reach the record under its lock.
        store.armKeyGate(
            AppPreferences.SECRET_ZOTERO_API_KEY,
            ProviderException(transientMessage),
            ProviderException(transientMessage)
        )
        val captured = AtomicReference<Collection<String>>(emptyList<String>())
        val failures = mutableListOf<Throwable>()
        val reader = Thread({
            runCatching { prefs.zoteroApiKey }
                .onFailure { synchronized(failures) { failures.add(it) } }
        }, "secret-store-reader")
        reader.isDaemon = true
        val writer = Thread({
            runCatching { prefs.oneDriveSignInAttemptAt = 1_700_000_000_000L }
                .onFailure { synchronized(failures) { failures.add(it) } }
        }, "secret-state-writer")
        writer.isDaemon = true
        try {
            SafeCrashRecorder.setExtraSecretsProvider {
                currentCrashSanitizerSecrets(lazyOf(prefs)).also { captured.set(it) }
            }
            reader.start()
            assertTrue(
                "the reader must reach the delegate's getString while holding the resilient store lock; " +
                    "reader state ${reader.state}, entered=${store.keyGateEntered.count}, " +
                    "writer alive=${writer.isAlive}",
                store.keyGateEntered.await(5, TimeUnit.SECONDS)
            )
            writer.start()
            val blockedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (writer.state != Thread.State.BLOCKED && System.nanoTime() < blockedDeadline) {
                Thread.sleep(10)
            }
            assertEquals(
                "the writer must hold secretStateLock and wait for the resilient store lock held by the " +
                    "reader; writer state ${writer.state}, reader state ${reader.state}",
                Thread.State.BLOCKED,
                writer.state
            )
            assertTrue(
                "the reader must still hold the resilient store lock at the gate before it is released; " +
                    "reader state ${reader.state}",
                reader.isAlive
            )

            val releasedAt = System.nanoTime()
            val joinDeadline = releasedAt + TimeUnit.SECONDS.toNanos(10)
            store.releaseKeyGate.countDown()
            joinUntil(reader, joinDeadline)
            joinUntil(writer, joinDeadline)
            val elapsedNanos = System.nanoTime() - releasedAt

            assertFalse(
                "recording a transient failure under the resilient store lock must not deadlock with a " +
                    "mutation holding secretStateLock; the reader is still alive (${reader.state}): " +
                    stuckThreadsReport(listOf(reader, writer)),
                reader.isAlive
            )
            assertFalse(
                "the writer waiting for the resilient store lock must finish once the reader leaves it; " +
                    "the writer is still alive (${writer.state}): " +
                    stuckThreadsReport(listOf(reader, writer)),
                writer.isAlive
            )
            assertTrue("neither thread may throw: $failures", failures.isEmpty())
            assertTrue(
                "both threads must finish within 10 s of the gate opening instead of hanging on a lock; " +
                    "elapsed ${elapsedNanos / 1_000_000} ms",
                elapsedNanos < TimeUnit.SECONDS.toNanos(10)
            )

            val records = SafeCrashRecorder.getRecentNonFatals()
            val transientRecords = records.filter {
                it.contains("[encrypted_prefs_transient]") &&
                    it.contains("java.security.ProviderException")
            }
            assertEquals(
                "the second transient failure must leave exactly one [encrypted_prefs_transient] " +
                    "record naming java.security.ProviderException; recent non-fatals: $records",
                1,
                transientRecords.size
            )
            val record = transientRecords.single()
            assertFalse(
                "the stored API key in the exception message must be replaced by the redaction " +
                    "placeholder: $record",
                record.contains(apiKeySentinel)
            )
            assertFalse(
                "the stored access token in the exception message must be replaced by the redaction " +
                    "placeholder: $record",
                record.contains(accessTokenSentinel)
            )
            assertTrue(
                "the record must carry the redaction placeholder for the stripped credentials: $record",
                record.contains("[REDACTED]")
            )
            assertTrue(
                "the record must keep the non-secret part of the exception message: $record",
                record.contains("keystore daemon restarted")
            )
            assertAllSentinels(
                sentinels,
                captured.get(),
                "the provider asked to redact the transient record"
            )
            assertAllSentinels(
                sentinels,
                prefs.diagnosticsSecretValues(),
                "diagnosticsSecretValues() after the failure was recorded"
            )
            assertTrue(
                "a recorded transient failure must not give up on the encrypted store",
                prefs.isSecureStorageAvailable
            )
            assertEquals(
                "once the failure script is exhausted the stored API key must be readable again",
                apiKeySentinel,
                prefs.zoteroApiKey
            )
        } finally {
            store.releaseKeyGate.countDown()
            val cleanupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            joinUntil(reader, cleanupDeadline)
            joinUntil(writer, cleanupDeadline)
            SafeCrashRecorder.setExtraSecretsProvider(null)
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun aConfirmedCorruptReadRecordedUnderTheStoreLockDoesNotDeadlockWithAMutationHoldingTheStateLock() {
        val store = GatedStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.resetCounters()
        // A confirmed-corrupt failure is never retried, so one scripted throw reaches
        // degradeToMemory and its record under the resilient store lock directly.
        store.armKeyGate(
            AppPreferences.SECRET_ZOTERO_API_KEY,
            AEADBadTagException("encrypted container failed authentication")
        )
        val providerCalls = AtomicInteger(0)
        val captured = AtomicReference<Collection<String>>(emptyList<String>())
        val failures = mutableListOf<Throwable>()
        val reader = Thread({
            runCatching { prefs.zoteroApiKey }
                .onFailure { synchronized(failures) { failures.add(it) } }
        }, "secret-store-reader")
        reader.isDaemon = true
        val writer = Thread({
            runCatching { prefs.oneDriveSignInAttemptAt = 1_700_000_000_000L }
                .onFailure { synchronized(failures) { failures.add(it) } }
        }, "secret-state-writer")
        writer.isDaemon = true
        try {
            SafeCrashRecorder.setExtraSecretsProvider {
                providerCalls.incrementAndGet()
                currentCrashSanitizerSecrets(lazyOf(prefs)).also { captured.set(it) }
            }
            reader.start()
            assertTrue(
                "the reader must reach the delegate's getString while holding the resilient store lock; " +
                    "reader state ${reader.state}, entered=${store.keyGateEntered.count}, " +
                    "writer alive=${writer.isAlive}",
                store.keyGateEntered.await(5, TimeUnit.SECONDS)
            )
            writer.start()
            val blockedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (writer.state != Thread.State.BLOCKED && System.nanoTime() < blockedDeadline) {
                Thread.sleep(10)
            }
            assertEquals(
                "the writer must hold secretStateLock and wait for the resilient store lock held by the " +
                    "reader; writer state ${writer.state}, reader state ${reader.state}",
                Thread.State.BLOCKED,
                writer.state
            )
            assertTrue(
                "the reader must still hold the resilient store lock at the gate before it is released; " +
                    "reader state ${reader.state}",
                reader.isAlive
            )

            val joinDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            store.releaseKeyGate.countDown()
            joinUntil(reader, joinDeadline)
            joinUntil(writer, joinDeadline)

            assertFalse(
                "recording a confirmed-corrupt failure under the resilient store lock must not deadlock " +
                    "with a mutation holding secretStateLock; the reader is still alive " +
                    "(${reader.state}): " + stuckThreadsReport(listOf(reader, writer)),
                reader.isAlive
            )
            assertFalse(
                "the writer waiting for the resilient store lock must finish once the reader leaves it; " +
                    "the writer is still alive (${writer.state}): " +
                    stuckThreadsReport(listOf(reader, writer)),
                writer.isAlive
            )
            assertTrue("neither thread may throw: $failures", failures.isEmpty())
            assertFalse(
                "a confirmed-corrupt read must still downgrade the store to memory-only storage",
                prefs.isSecureStorageAvailable
            )
            val snapshot = prefs.settingsFlow.value
            assertFalse(
                "the downgraded snapshot must stop claiming the API key is saved: $snapshot",
                snapshot.hasZoteroApiKey
            )
            assertEquals(
                "the writer's value must land in the memory fallback after the downgrade",
                1_700_000_000_000L,
                prefs.oneDriveSignInAttemptAt
            )
            assertEquals(
                "the writer's value must not reach the delegate once the store runs on memory",
                0,
                store.writeCalls
            )
            assertEquals(
                "the downgrade must record its failure through the provider once; " +
                    "providerCalls=${providerCalls.get()}",
                1,
                providerCalls.get()
            )
            assertTrue(
                "the provider must see the empty memory fallback after the downgrade: ${captured.get()}",
                captured.get().isEmpty()
            )
        } finally {
            store.releaseKeyGate.countDown()
            val cleanupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            joinUntil(reader, cleanupDeadline)
            joinUntil(writer, cleanupDeadline)
            SafeCrashRecorder.setExtraSecretsProvider(null)
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun aDiagnosticsReadWaitsForTheStoreLock() {
        val store = GatedStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.resetCounters()
        store.armBatchGate()
        val failures = mutableListOf<Throwable>()
        val diagnosticsValues = AtomicReference<List<String>>(emptyList<String>())
        val batchReader = Thread({
            runCatching { prefs.readSecretBatch(AppPreferences.DIAGNOSTICS_SECRET_BATCH) }
                .onFailure { synchronized(failures) { failures.add(it) } }
        }, "diagnostics-batch-reader")
        batchReader.isDaemon = true
        val diagnosticsReader = Thread({
            runCatching { prefs.diagnosticsSecretValues() }
                .onSuccess { diagnosticsValues.set(it) }
                .onFailure { synchronized(failures) { failures.add(it) } }
        }, "diagnostics-quiet-reader")
        diagnosticsReader.isDaemon = true
        try {
            batchReader.start()
            assertTrue(
                "the batch reader must reach the delegate's readBatch while holding the store lock; " +
                    "batch reader state ${batchReader.state}, entered=${store.batchGateEntered.count}, " +
                    "delegate readBatch calls ${store.readBatchCalls}",
                store.batchGateEntered.await(5, TimeUnit.SECONDS)
            )
            diagnosticsReader.start()
            val blockedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (
                diagnosticsReader.state != Thread.State.BLOCKED &&
                System.nanoTime() < blockedDeadline
            ) {
                Thread.sleep(10)
            }
            assertEquals(
                "the diagnostics read must wait for the store lock the batch reader holds; without " +
                    "that lock it would wait inside the delegate's readBatch instead; state was " +
                    "${diagnosticsReader.state}, delegate readBatch calls ${store.readBatchCalls}, " +
                    "max concurrent ${store.maxConcurrentReadBatch}",
                Thread.State.BLOCKED,
                diagnosticsReader.state
            )
            assertTrue(
                "the diagnostics read must not finish before the store lock is released",
                diagnosticsReader.isAlive
            )
            assertEquals(
                "only the batch reader may be inside the delegate's readBatch while it holds the store lock",
                1,
                store.maxConcurrentReadBatch
            )

            val joinDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            store.releaseBatchGate.countDown()
            joinUntil(batchReader, joinDeadline)
            joinUntil(diagnosticsReader, joinDeadline)
            assertFalse(
                "the batch reader must finish once the gate opens; it is still ${batchReader.state}",
                batchReader.isAlive
            )
            assertFalse(
                "the diagnostics read must finish once the store lock is released; it is still " +
                    "${diagnosticsReader.state}",
                diagnosticsReader.isAlive
            )
            assertTrue("neither thread may throw: $failures", failures.isEmpty())
            assertEquals(
                "the quiet read must not enter the delegate's readBatch concurrently with the batch reader",
                1,
                store.maxConcurrentReadBatch
            )
            assertAllSentinels(
                store.sentinels,
                diagnosticsValues.get(),
                "the diagnostics read after the store lock was released"
            )
        } finally {
            store.releaseBatchGate.countDown()
            val cleanupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            joinUntil(batchReader, cleanupDeadline)
            joinUntil(diagnosticsReader, cleanupDeadline)
            SafeCrashRecorder.setExtraSecretsProvider(null)
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    private fun assertAllSentinels(
        expected: Map<String, String>,
        actual: Collection<String>,
        what: String
    ) {
        assertEquals(
            "$what must report every stored credential and nothing else; expected " +
                "${expected.values} but got $actual",
            expected.values.toSet(),
            actual.toSet()
        )
        assertEquals(
            "$what must report each credential once; expected ${expected.size} values but got $actual",
            expected.size,
            actual.size
        )
    }

    /** Waits for [thread] to die, but never past [deadlineNanos]; the caller asserts liveness. */
    private fun joinUntil(thread: Thread, deadlineNanos: Long) {
        while (thread.isAlive) {
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining <= 0L) return
            thread.join(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L))
        }
    }

    /**
     * Diagnostic text for threads that outlived their join deadline. The verdict is always a
     * thread's [Thread.isAlive]; this only says where each thread stands, so a red run names the
     * code each side is blocked in. `ThreadMXBean.findDeadlockedThreads()` would name the monitor
     * cycle itself, but `java.lang.management` is not part of the Android compile classpath.
     */
    private fun stuckThreadsReport(threads: List<Thread>): String =
        threads.joinToString("; ") { thread ->
            // The first frame inside the app says which call is stuck; the frames above it belong
            // to the JDK's monitor entry.
            val stuckIn = runCatching { thread.stackTrace }
                .getOrDefault(emptyArray())
                .firstOrNull { it.className.startsWith("io.github.lionelsy") }
                ?.let { frame ->
                    " in ${frame.className.substringAfterLast('.')}.${frame.methodName}" +
                        "(${frame.fileName}:${frame.lineNumber})"
                }
                .orEmpty()
            "${thread.name} is ${thread.state}$stuckIn"
        }
}
