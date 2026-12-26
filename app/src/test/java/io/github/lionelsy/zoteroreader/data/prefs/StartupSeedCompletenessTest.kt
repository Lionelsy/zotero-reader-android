package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthManager
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import javax.crypto.AEADBadTagException

/**
 * Red tests for P2-2 (startup seed completeness) that reference the frozen design's new
 * [OneDriveStartupSeed.complete] field. On the base commit they fail to compile (unresolved
 * reference); after the fix they must compile and pass.
 *
 * The pre-agent fault seam is [FaultyBatchStore]: [failBatchReads] breaks batch reads only and
 * [failReads] breaks live single-key getters only. A possibly transient failure is retried once
 * inside ResilientSecretStore, so one logical failing read costs two delegate calls. Every
 * delegate call is counted, failed or not.
 */
class StartupSeedCompletenessTest {

    private val strings = ResourceFileAppStrings()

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
        @Volatile var corruptKey: String? = null

        /** One-shot hook run at the entry of the next delegate batch read. */
        @Volatile var onNextReadBatch: (() -> Unit)? = null

        private val nextBatchFailures = ArrayDeque<() -> Throwable>()

        @Volatile var batchCalls = 0
            private set
        @Volatile var getterCalls = 0
            private set

        fun failNextBatchCalls(count: Int, error: () -> Throwable) {
            repeat(count) { nextBatchFailures.addLast(error) }
        }

        fun resetCounts() {
            batchCalls = 0
            getterCalls = 0
        }

        fun resetGetterCalls() {
            getterCalls = 0
        }

        override fun getString(key: String): String? {
            getterCalls++
            if (failReads) throw IOException("secret store unavailable")
            if (key == corruptKey) throw AEADBadTagException("corrupt secret container")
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
            val hook = onNextReadBatch
            if (hook != null) {
                onNextReadBatch = null
                hook.invoke()
            }
            if (nextBatchFailures.isNotEmpty()) throw nextBatchFailures.removeFirst().invoke()
            if (failBatchReads) throw IOException("secret store unavailable")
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
    fun incompleteSeedIsMarkedUntrustedAndNeverCachedWhileFailurePersists() {
        val store = seededStore()
        store.failBatchReads = true
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        assertEquals("the startup batch read fails twice", 2, store.batchCalls)
        store.resetCounts()

        val first = prefs.oneDriveStartupSeedIfCurrent()
        assertFalse("a failed batch read must be marked incomplete", first.complete)
        assertFalse(first.hasAccessToken)
        assertFalse(first.hasRefreshToken)
        assertFalse(first.hasAnySessionMaterial)
        assertFalse(first.account.isSignedIn)
        assertEquals("each failed seed read calls the delegate twice", 2, store.batchCalls)
        assertTrue("transient failures must not downgrade the store", prefs.isSecureStorageAvailable)

        val second = prefs.oneDriveStartupSeedIfCurrent()
        assertFalse(second.complete)
        assertFalse(second.account.isSignedIn)
        assertEquals("an incomplete seed must never be cached", 4, store.batchCalls)
        assertEquals("transient failures must not move the secret revision", 0L, prefs.secretRevision)
        assertTrue("the store must stay persistent across repeated failures", prefs.isSecureStorageAvailable)

        store.failBatchReads = false
        store.resetCounts()
        val recovered = prefs.oneDriveStartupSeedIfCurrent()
        assertTrue("a successful read must be marked complete", recovered.complete)
        assertTrue(recovered.hasAccessToken)
        assertTrue(recovered.hasRefreshToken)
        assertTrue(recovered.hasAnySessionMaterial)
        assertTrue(recovered.account.isSignedIn)
        assertEquals("user@example.test", recovered.account.email)
        assertEquals("Test User", recovered.account.displayName)
        assertEquals(123_456L, recovered.account.expiresAtMillis)
        assertEquals(prefs.secretRevision, recovered.credentialRevision)
        assertEquals("recovery reads the store exactly once", 1, store.batchCalls)

        store.resetCounts()
        val cached = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("a complete seed is cached", 0, store.batchCalls)
        assertEquals(recovered, cached)
    }

    @Test
    fun corruptStartupReadYieldsCacheableCompleteEmptySeed() {
        val store = seededStore()
        store.failNextBatchCalls(1) { AEADBadTagException("simulated corrupt container") }
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)

        assertEquals("a confirmed-corrupt batch read is not retried", 1, store.batchCalls)
        assertEquals("the downgrade during startup does not bump the revision", 0L, prefs.secretRevision)
        assertFalse("a confirmed-corrupt read downgrades the store to memory", prefs.isSecureStorageAvailable)

        val beforeFirstSeed = store.batchCalls
        val first = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("the startup seed read must reuse the complete empty seed", beforeFirstSeed, store.batchCalls)
        assertTrue("the memory fallback is authoritative, so the empty seed is complete", first.complete)
        assertFalse(first.hasAccessToken)
        assertFalse(first.hasRefreshToken)
        assertFalse(first.hasAnySessionMaterial)
        assertFalse(first.account.isSignedIn)
        assertEquals(0L, first.credentialRevision)
        assertEquals(prefs.secretRevision, first.credentialRevision)
        assertEquals(1, store.batchCalls)

        store.resetCounts()
        val second = prefs.oneDriveStartupSeedIfCurrent()
        assertTrue(second.complete)
        assertEquals(first, second)
        assertEquals("a complete empty seed may be cached", 0, store.batchCalls)
    }

    @Test
    fun pendingReplayFailureIsIncompleteAndRecoversAfterWritesWork() {
        val store = FaultyBatchStore(strings)
        store.failWrites = true
        val resilient = ResilientSecretStore(store)
        resilient.putString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, "parked-access")
        assertTrue("the write must be parked while the disk refuses writes", resilient.hasParkedWrites)

        val prefs = AppPreferences.createForTesting(secretStore = resilient, strings = strings)
        store.resetCounts()

        val first = prefs.oneDriveStartupSeedIfCurrent()
        assertFalse("a failed pending replay makes the batch read incomplete", first.complete)
        assertTrue("the parked access token is visible in the incomplete seed", first.hasAccessToken)
        assertTrue("fields may look signed-in but the seed is still untrusted", first.account.isSignedIn)
        assertFalse(first.hasRefreshToken)
        assertEquals("reading an uncached incomplete seed goes to the delegate batch", 1, store.batchCalls)

        store.resetCounts()
        val stillFailing = prefs.oneDriveStartupSeedIfCurrent()
        assertFalse(stillFailing.complete)
        assertEquals("an uncached incomplete seed must read again", 1, store.batchCalls)

        store.resetCounts()
        store.failWrites = false
        val recovered = prefs.oneDriveStartupSeedIfCurrent()
        assertTrue("after the replay succeeds the read is complete", recovered.complete)
        assertTrue(recovered.hasAccessToken)
        assertTrue(recovered.account.isSignedIn)
        assertEquals("parked-access", store.values[AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN])
        assertFalse("the parked write must have been replayed", resilient.hasParkedWrites)
        assertEquals(prefs.secretRevision, recovered.credentialRevision)
        assertEquals("recovery reads the delegate batch once", 1, store.batchCalls)

        store.resetCounts()
        val cached = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("the complete seed is cached", 0, store.batchCalls)
        assertEquals(recovered, cached)
    }

    @Test
    fun authManagerRejectsIncompleteSeedEvenWhenFieldsClaimSignedIn() {
        val store = seededStore()
        store.failBatchReads = true
        store.failReads = true
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        assertEquals("the startup batch read fails twice", 2, store.batchCalls)

        val seed = prefs.oneDriveStartupSeedIfCurrent()
        assertFalse(seed.complete)
        assertFalse(seed.account.isSignedIn)

        val forged = seed.copy(
            complete = false,
            hasAccessToken = true,
            hasRefreshToken = true,
            hasAnySessionMaterial = true,
            account = OneDriveAccountInfo(
                isSignedIn = true,
                displayName = "Ghost",
                email = "ghost@example.test",
                expiresAtMillis = 999L
            )
        )
        assertEquals("the forged seed still matches the current revision", prefs.secretRevision, forged.credentialRevision)

        store.resetGetterCalls()
        val manager = OneDriveAuthManager(
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            strings = strings,
            startupSeed = forged
        )
        val account = manager.accountState.value
        assertFalse("fields claiming signed-in must not override complete=false", account.isSignedIn)
        assertNull(account.email)
        assertNull(account.displayName)
        assertEquals(0L, account.expiresAtMillis)
        assertTrue(
            "an untrusted seed must fall back to live secret reads, not be used as fact: " +
                "getterCalls=${store.getterCalls}",
            store.getterCalls in 1..26
        )
    }

    @Test
    fun startupSeedWithoutCompleteDefaultsToTrustedForLegacyConstruction() {
        val legacy = OneDriveStartupSeed(
            7L,
            true,
            false,
            true,
            OneDriveAccountInfo(isSignedIn = true)
        )
        assertTrue("legacy construction without complete must stay trusted", legacy.complete)
        val incomplete = legacy.copy(complete = false)
        assertFalse(incomplete.complete)
        assertEquals(7L, incomplete.credentialRevision)
        assertTrue(incomplete.hasAccessToken)
        assertFalse(incomplete.hasRefreshToken)
        assertTrue(incomplete.hasAnySessionMaterial)
        assertTrue(incomplete.account.isSignedIn)
        assertEquals(legacy.hasAccessToken, incomplete.hasAccessToken)
        assertEquals(legacy.account, incomplete.account)
    }

    @Test
    fun seedReadRacingDowngradeIsStampedWithStartingRevisionAndNeverTrusted() {
        val store = seededStore()
        store.failBatchReads = true
        val resilient = ResilientSecretStore(store)
        val prefs = AppPreferences.createForTesting(secretStore = resilient, strings = strings)

        assertEquals("the initial startup read fails twice", 2, store.batchCalls)
        assertEquals(0L, prefs.secretRevision)
        assertFalse(resilient.hasDegradedFallback)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
        assertFalse(prefs.settingsFlow.value.hasZoteroApiKey)

        store.failBatchReads = false
        store.corruptKey = AppPreferences.SECRET_ZOTERO_API_KEY
        var hookCalls = 0
        store.onNextReadBatch = {
            hookCalls++
            prefs.zoteroApiKey
        }

        val raced = prefs.oneDriveStartupSeedIfCurrent()

        assertEquals("the re-entrant getter must downgrade the store", 1L, prefs.secretRevision)
        assertTrue(resilient.hasDegradedFallback)
        assertTrue("the read itself still completed with the pre-downgrade snapshot", raced.complete)
        assertEquals(
            "the seed must be stamped with the revision captured before the read",
            0L,
            raced.credentialRevision
        )
        assertTrue(raced.account.isSignedIn)
        assertTrue(raced.hasAccessToken)
        assertFalse(
            "the stale-revision seed must not be published as a recovered summary",
            prefs.settingsFlow.value.hasOneDriveToken
        )
        assertFalse(prefs.settingsFlow.value.hasZoteroApiKey)
        assertEquals("the re-entrant downgrade hook must run exactly once", 1, hookCalls)

        val manager = OneDriveAuthManager(
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            strings = strings,
            startupSeed = raced
        )
        assertFalse(
            "the manager must reject a seed stamped with the pre-downgrade revision",
            manager.accountState.value.isSignedIn
        )

        val afterDowngrade = prefs.oneDriveStartupSeedIfCurrent()
        assertTrue(afterDowngrade.complete)
        assertEquals(1L, afterDowngrade.credentialRevision)
        assertEquals(prefs.secretRevision, afterDowngrade.credentialRevision)
        assertFalse(afterDowngrade.hasAccessToken)
        assertFalse(afterDowngrade.hasRefreshToken)
        assertFalse(afterDowngrade.account.isSignedIn)
        assertTrue("the downgraded fallback seed is a different seed", afterDowngrade != raced)

        val batchCallsBeforeCached = store.batchCalls
        val cached = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals(afterDowngrade, cached)
        assertEquals("the fallback seed must be cached", batchCallsBeforeCached, store.batchCalls)
        assertEquals("the one-shot hook must not fire again", 1, hookCalls)
    }

    @Test
    fun recoveredSeedReadPublishesCompleteSummarySoSettingsGatesRecover() {
        val store = seededStore()
        store.failBatchReads = true
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
        assertFalse(prefs.settingsFlow.value.hasZoteroApiKey)

        val duringFault = prefs.oneDriveStartupSeedIfCurrent()
        assertFalse(duringFault.complete)
        assertFalse(duringFault.account.isSignedIn)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
        assertFalse(prefs.settingsFlow.value.hasZoteroApiKey)

        store.failBatchReads = false
        store.resetCounts()
        val recovered = prefs.oneDriveStartupSeedIfCurrent()
        assertTrue(recovered.complete)
        assertTrue(recovered.account.isSignedIn)
        assertEquals(
            "recovery reads once and the summary self-heal must not decrypt again",
            1,
            store.batchCalls
        )

        val snapshot = prefs.settingsFlow.value
        assertTrue("the one-shot recovery summary must restore the OneDrive gate", snapshot.hasOneDriveToken)
        assertTrue("the one-shot recovery summary must restore the Zotero key gate", snapshot.hasZoteroApiKey)
        assertEquals("••••••1234", snapshot.maskedZoteroApiKey)
        assertEquals("user@example.test", snapshot.oneDriveAccountEmail)
        assertEquals("Test User", snapshot.oneDriveAccountDisplayName)
        assertEquals("the summary publication must not issue another batch read", 1, store.batchCalls)

        store.resetGetterCalls()
        val manager = OneDriveAuthManager(
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            strings = strings,
            startupSeed = recovered
        )
        val account = manager.accountState.value
        assertTrue(account.isSignedIn)
        assertEquals("user@example.test", account.email)
        assertEquals("Test User", account.displayName)
        assertEquals(123_456L, account.expiresAtMillis)
        assertEquals("a complete seed is consumed without live secret getters", 0, store.getterCalls)
        assertEquals("manager construction must not decrypt the store", 1, store.batchCalls)

        store.resetCounts()
        val cached = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals(recovered, cached)
        assertEquals("the recovered seed stays cached", 0, store.batchCalls)
    }
}
