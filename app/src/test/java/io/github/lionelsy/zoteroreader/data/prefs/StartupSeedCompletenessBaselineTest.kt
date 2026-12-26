package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthManager
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Baseline-compilable red tests for P2-2 (startup seed completeness).
 *
 * They reference only production API that exists at the base commit, so the file compiles there
 * and fails at run time: the default empty startup seed is cached across a transient startup
 * read failure, survives recovery without any extra batch read, and is trusted by
 * [OneDriveAuthManager].
 */
class StartupSeedCompletenessBaselineTest {

    private val strings = ResourceFileAppStrings()

    /**
     * Stands in for the encrypted disk store. [failBatchReads] only breaks batch reads and
     * [failReads] only breaks live single-key getters; a possibly transient failure is retried
     * once inside ResilientSecretStore, so one logical read costs two delegate calls while
     * failing. Every delegate call is counted, failed or not.
     */
    private class FaultyBatchStore(
        override val strings: AppStrings
    ) : SecretStore, BatchSecretReader {
        override val isHardwareBackedPersistent: Boolean = true
        override val isInsideSecureHardware: Boolean = true
        override val isStrongBoxBacked: Boolean = false

        val values = LinkedHashMap<String, String>()
        val longs = LinkedHashMap<String, Long>()

        @Volatile var failBatchReads = false
        @Volatile var failReads = false
        @Volatile var failWrites = false

        @Volatile var batchCalls = 0
            private set
        @Volatile var successfulBatchCalls = 0
            private set
        @Volatile var getterCalls = 0
            private set

        /** Runs at the entry of a successful delegate batch read (one-shot concurrency gate). */
        @Volatile var onSuccessfulReadBatch: (() -> Unit)? = null

        fun resetCounts() {
            batchCalls = 0
            successfulBatchCalls = 0
            getterCalls = 0
        }

        fun resetGetterCalls() {
            getterCalls = 0
        }

        override fun getString(key: String): String? {
            getterCalls++
            if (failReads) throw IOException("secret store unavailable")
            return values[key]
        }

        override fun putString(key: String, value: String?) {
            if (failWrites) throw IOException("secret store unavailable")
            if (value == null) values.remove(key) else values[key] = value
        }

        override fun getLong(key: String, defaultValue: Long): Long {
            getterCalls++
            if (failReads) throw IOException("secret store unavailable")
            return longs[key] ?: defaultValue
        }

        override fun putLong(key: String, value: Long) {
            if (failWrites) throw IOException("secret store unavailable")
            longs[key] = value
        }

        override fun removeKeys(vararg keys: String) {
            if (failWrites) throw IOException("secret store unavailable")
            keys.forEach {
                values.remove(it)
                longs.remove(it)
            }
        }

        override fun clearAll() {
            if (failWrites) throw IOException("secret store unavailable")
            values.clear()
            longs.clear()
        }

        override fun readBatch(request: SecretBatchRequest): SecretBatchResult {
            batchCalls++
            if (failBatchReads) throw IOException("secret store unavailable")
            successfulBatchCalls++
            onSuccessfulReadBatch?.invoke()
            val result = LinkedHashMap<String, SecretBatchValue>()
            request.stringKeys.forEach { key ->
                result[key] = SecretBatchValue.Text(values[key])
            }
            request.longKeys.forEach { key ->
                result[key] = SecretBatchValue.Number(longs[key] ?: request.longDefaults[key] ?: 0L)
            }
            return SecretBatchResult(result)
        }
    }

    private fun seededStore(): FaultyBatchStore = FaultyBatchStore(strings).apply {
        values[AppPreferences.SECRET_ZOTERO_API_KEY] = "zotero-key-1234"
        values[AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN] = "access-token"
        values[AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN] = "refresh-token"
        values[AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL] = "user@example.test"
        values[AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME] = "Test User"
        longs[AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT] = 123_456L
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
    fun seedAfterTransientStartupFailureIsRebuiltFromStorageAndThenCached() {
        val store = seededStore()
        store.failBatchReads = true
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        assertEquals("the startup read fails twice (one immediate retry)", 2, store.batchCalls)
        store.resetCounts()

        val duringFailure = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("a failed seed read retries once at once", 2, store.batchCalls)
        assertFalse(duringFailure.hasAccessToken)
        assertFalse(duringFailure.hasRefreshToken)
        assertFalse(duringFailure.hasAnySessionMaterial)
        assertFalse(duringFailure.account.isSignedIn)
        assertNull(duringFailure.account.email)
        assertNull(duringFailure.account.displayName)
        assertEquals(0L, duringFailure.account.expiresAtMillis)
        assertEquals(prefs.secretRevision, duringFailure.credentialRevision)

        store.failBatchReads = false
        store.resetCounts()
        val recovered = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("recovery must read the store once", 1, store.batchCalls)
        assertTrue(recovered.hasAccessToken)
        assertTrue(recovered.hasRefreshToken)
        assertTrue(recovered.hasAnySessionMaterial)
        assertTrue(recovered.account.isSignedIn)
        assertEquals("Test User", recovered.account.displayName)
        assertEquals("user@example.test", recovered.account.email)
        assertEquals(123_456L, recovered.account.expiresAtMillis)
        assertEquals(prefs.secretRevision, recovered.credentialRevision)

        store.resetCounts()
        val cached = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("a complete seed is cached; later calls read nothing", 0, store.batchCalls)
        assertEquals(recovered, cached)
    }

    @Test
    fun consecutiveSeedReadsDuringFailureNeverCacheOrDegrade() {
        val store = seededStore()
        store.failBatchReads = true
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.resetCounts()

        val first = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("the first failed seed read calls the delegate twice", 2, store.batchCalls)
        assertFalse(first.account.isSignedIn)
        assertTrue("a transient failure must not downgrade the store", prefs.isSecureStorageAvailable)
        assertTrue(
            "a transient failure must be reported as temporarily unavailable: ${prefs.secureStorageError}",
            prefs.secureStorageError.orEmpty().contains(
                strings.format(R.string.settings_secret_temporarily_unavailable, "IOException")
            )
        )
        assertFalse(
            "a transient failure must not claim the store fell back to memory",
            prefs.secureStorageError.orEmpty().contains(
                strings.format(R.string.settings_secret_runtime_fallback, "IOException")
            )
        )

        val second = prefs.oneDriveStartupSeedIfCurrent()
        assertFalse(second.account.isSignedIn)
        assertEquals(
            "a second call while still failing must read again instead of reusing a cached empty seed",
            4,
            store.batchCalls
        )
        assertTrue("repeated failures still must not downgrade the store", prefs.isSecureStorageAvailable)
        assertEquals("transient failures must not move the secret revision", 0L, prefs.secretRevision)

        store.failBatchReads = false
        store.resetCounts()
        val recovered = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("recovery must read the store once", 1, store.batchCalls)
        assertTrue(recovered.account.isSignedIn)
        assertTrue(recovered.hasAccessToken)
        assertTrue(recovered.hasRefreshToken)
        assertEquals("user@example.test", recovered.account.email)
        assertNull("the transient error clears after a complete read", prefs.secureStorageError)
        assertTrue(prefs.isSecureStorageAvailable)

        store.resetCounts()
        val cached = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("the recovered seed is cached", 0, store.batchCalls)
        assertEquals(recovered, cached)
    }

    @Test
    fun recoveredSeedIsRebuiltAfterSecretRevisionChange() {
        val store = seededStore()
        store.failBatchReads = true
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.failBatchReads = false
        store.resetCounts()

        val recovered = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals(1, store.batchCalls)
        assertTrue(recovered.account.isSignedIn)
        assertEquals(prefs.secretRevision, recovered.credentialRevision)

        store.resetCounts()
        prefs.oneDrivePkceCodeVerifier = "pkce-verifier"
        val afterPkce = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals(
            "a secret revision change must rebuild the seed with one batch read",
            1,
            store.batchCalls
        )
        assertTrue(afterPkce.credentialRevision > recovered.credentialRevision)
        assertEquals(prefs.secretRevision, afterPkce.credentialRevision)
        assertTrue(afterPkce.hasAnySessionMaterial)

        store.resetCounts()
        val cached = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("the rebuilt seed is cached", 0, store.batchCalls)
        assertEquals(afterPkce, cached)
    }

    @Test
    fun incompleteSeedHandedToAuthManagerDoesNotLockOutRecoveredSession() {
        val store = seededStore()
        store.failBatchReads = true
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        val seedDuringFailure = prefs.oneDriveStartupSeedIfCurrent()
        assertFalse(seedDuringFailure.account.isSignedIn)

        // The batch read works again by the time the manager is built from the earlier seed.
        store.failBatchReads = false
        val manager = OneDriveAuthManager(
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            strings = strings,
            startupSeed = seedDuringFailure
        )

        val account = manager.accountState.value
        assertTrue(
            "a seed derived from a failed startup read must not lock the manager into signed-out",
            account.isSignedIn
        )
        assertEquals("Test User", account.displayName)
        assertEquals("user@example.test", account.email)
        assertEquals(123_456L, account.expiresAtMillis)
        assertEquals("access-token", prefs.oneDriveAccessToken)
        assertEquals("refresh-token", prefs.oneDriveRefreshToken)
    }

    @Test
    fun authManagerConstructedDuringFailureReadsLiveAndSignsInAfterRefreshRecovery() {
        val server = MockWebServer()
        server.start()
        try {
            val store = seededStore()
            store.failBatchReads = true
            store.failReads = true
            val generalStore = InMemoryGeneralPrefsStore().apply {
                putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, "test-client-id")
            }
            val prefs = AppPreferences.createForTesting(
                secretStore = store,
                generalStore = generalStore,
                strings = strings
            )
            assertEquals("the startup batch read fails twice", 2, store.batchCalls)
            assertEquals("building preferences never reads secrets key by key", 0, store.getterCalls)

            val seed = prefs.oneDriveStartupSeedIfCurrent()
            assertFalse(seed.account.isSignedIn)

            store.resetGetterCalls()
            val manager = OneDriveAuthManager(
                prefs = prefs,
                okHttpClient = OkHttpClient(),
                tokenEndpoint = server.url("/token").toString(),
                strings = strings,
                startupSeed = seed
            ).apply { clock = { 1_000_000L } }
            assertTrue(
                "the auth manager must read live credentials instead of trusting a failed seed: " +
                    "getterCalls=${store.getterCalls}",
                store.getterCalls in 1..26
            )
            assertFalse(
                "during the outage the live reads cannot prove a session",
                manager.accountState.value.isSignedIn
            )

            store.failBatchReads = false
            store.failReads = false
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"token_type":"Bearer","expires_in":3600,"access_token":"new-access","refresh_token":"new-refresh","scope":"Files.Read User.Read offline_access"}"""
                )
            )
            val refresh = runBlocking { manager.forceRefreshAccessToken() }
            assertTrue("refresh must succeed after recovery: ${refresh.exceptionOrNull()}", refresh.isSuccess)
            assertEquals("new-access", refresh.getOrThrow())
            val account = manager.accountState.value
            assertTrue(account.isSignedIn)
            assertEquals("Test User", account.displayName)
            assertEquals("user@example.test", account.email)
            assertEquals("new-access", prefs.oneDriveAccessToken)
            assertEquals("new-refresh", prefs.oneDriveRefreshToken)
            assertTrue(prefs.settingsFlow.value.hasOneDriveToken)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun concurrentFirstSeedReadAfterFailureSerializesToOneBatchRead() {
        val store = seededStore()
        store.failBatchReads = true
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.failBatchReads = false
        store.resetCounts()

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        store.onSuccessfulReadBatch = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val seedA = AtomicReference<OneDriveStartupSeed>()
        val failureA = AtomicReference<Throwable>()
        val seedB = AtomicReference<OneDriveStartupSeed>()
        val failureB = AtomicReference<Throwable>()
        val bStarted = CountDownLatch(1)
        val threadA = Thread({
            runCatching { prefs.oneDriveStartupSeedIfCurrent() }
                .onSuccess { seedA.set(it) }
                .onFailure { failureA.set(it) }
        }, "seed-reader-a")
        var threadB: Thread? = null
        try {
            threadA.start()
            val enteredOk = entered.await(2, TimeUnit.SECONDS)
            if (enteredOk) {
                threadB = Thread({
                    bStarted.countDown()
                    runCatching { prefs.oneDriveStartupSeedIfCurrent() }
                        .onSuccess { seedB.set(it) }
                        .onFailure { failureB.set(it) }
                }, "seed-reader-b")
                threadB.start()
                bStarted.await(2, TimeUnit.SECONDS)
                // Give B a bounded moment to queue behind A on the startup-seed lock.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (threadB.isAlive &&
                    threadB.state != Thread.State.BLOCKED &&
                    System.nanoTime() < deadline
                ) {
                    Thread.sleep(5)
                }
                release.countDown()
            }
            assertTrue("the first recovered seed read must enter the delegate readBatch", enteredOk)
        } finally {
            release.countDown()
            store.onSuccessfulReadBatch = null
            threadA.join(5_000)
            threadB?.join(5_000)
        }
        assertFalse("reader A must finish", threadA.isAlive)
        assertFalse("reader B must finish", threadB?.isAlive == true)
        assertNull("reader A must not throw: ${failureA.get()}", failureA.get())
        assertNull("reader B must not throw: ${failureB.get()}", failureB.get())
        val first = seedA.get()
        val second = seedB.get()
        assertNotNull("reader A must produce a seed", first)
        assertNotNull("reader B must produce a seed", second)
        val seedOne = requireNotNull(first)
        val seedTwo = requireNotNull(second)
        assertTrue(seedOne.account.isSignedIn)
        assertTrue(seedOne.hasAccessToken)
        assertTrue(seedOne.hasRefreshToken)
        assertTrue(seedOne.hasAnySessionMaterial)
        assertEquals("Test User", seedOne.account.displayName)
        assertEquals("user@example.test", seedOne.account.email)
        assertEquals(123_456L, seedOne.account.expiresAtMillis)
        assertEquals("both concurrent readers must see the same complete seed", seedOne, seedTwo)
        assertEquals("only one delegate batch read may succeed", 1, store.successfulBatchCalls)
        assertEquals("both readers together must issue one delegate batch read", 1, store.batchCalls)

        store.resetCounts()
        val cached = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("the recovered seed must now be cached", 0, store.batchCalls)
        assertEquals(seedOne, cached)
    }
}
