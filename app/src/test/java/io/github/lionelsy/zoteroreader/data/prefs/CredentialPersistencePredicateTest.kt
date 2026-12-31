package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import java.io.IOException
import javax.crypto.AEADBadTagException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour tests for the P1-9 credential-persistence predicates, per-key write state, parked
 * write counter, discard and import snapshot (WAVE1-CONTRACT-v2 §4.1, §4.2, §5.2.3 predicate cases).
 *
 * Every fixture goes through [persistentPrefs], so the production [ResilientSecretStore] wraps the
 * persistent fake and the tests observe the real parking, replay, transient-error and downgrade
 * paths. The new AppPreferences / ResilientSecretStore members do not exist on the baseline, so
 * the tests reach them through [CredentialResilienceBridge]; each call inside a test body fails
 * with the bridge's AssertionError naming the missing API until the implementation lands.
 */
class CredentialPersistencePredicateTest {

    private val strings = ResourceFileAppStrings()

    @After
    fun clearRecordedNonFatals() {
        // Transient reads and downgrades record sanitized non-fatals in the process-wide recorder;
        // leave no residue for tests that inspect its recent history.
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    private fun initFailurePrefs(): AppPreferences = AppPreferences(
        secretStore = ResilientSecretStore(InMemorySecretStore(strings)),
        generalStore = TestGeneralPrefsStore(),
        initFailure = AppPreferences.StoreInitFailure(pendingWipe = null, errorType = "KeystoreInit")
    )

    @Test
    fun healthyPersistentStoreReportsBothPredicatesTrue_andWriteStatePersisted() {
        val fake = PersistentFakeSecretStore(strings).apply {
            seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "KEY_ALICE")
            seedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, "device-access")
            seedString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, "device-refresh")
            seedLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, 777L)
        }
        val prefs = persistentPrefs(strings, fake)

        assertTrue(
            "a healthy persistent store with no parked writes must accept new writes",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
        assertTrue(
            "every write on a healthy persistent store is on disk",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertEquals(
            "a key with no parked operation must be reported as persisted",
            "PERSISTED",
            CredentialResilienceBridge.credentialWriteState(prefs, AppPreferences.SECRET_ZOTERO_API_KEY)
        )
        val snapshot = CredentialResilienceBridge.readImportCredentialSnapshot(prefs)
        assertTrue(
            "the import snapshot must be complete on a healthy persistent store",
            CredentialResilienceBridge.snapshotComplete(snapshot)
        )
        assertEquals(
            "the snapshot must carry the stored Zotero Key",
            "KEY_ALICE",
            CredentialResilienceBridge.snapshotProperty(snapshot, "zoteroApiKey")
        )
        assertEquals(
            "the snapshot must carry the stored access token",
            "device-access",
            CredentialResilienceBridge.snapshotProperty(snapshot, "oneDriveAccessToken")
        )
        assertEquals(
            "the snapshot must carry the stored refresh token",
            "device-refresh",
            CredentialResilienceBridge.snapshotProperty(snapshot, "oneDriveRefreshToken")
        )
        assertEquals(
            "the snapshot must carry the stored token expiry",
            777L,
            CredentialResilienceBridge.snapshotProperty(snapshot, "oneDriveTokenExpiresAt")
        )
    }

    @Test
    fun inMemoryStoreIsNotPersistable_andStateIsMemoryOnly() {
        val prefs = AppPreferences.createForTesting(strings = strings)

        assertFalse(
            "the default in-memory testing store cannot persist writes",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
        assertFalse(
            "the default in-memory testing store never has persisted writes",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertEquals(
            "a non-persistent store must report MEMORY_ONLY, not NOT_PERSISTENT (which is reserved for an init failure)",
            "MEMORY_ONLY",
            CredentialResilienceBridge.credentialWriteState(prefs, AppPreferences.SECRET_ZOTERO_API_KEY)
        )
        val snapshot = CredentialResilienceBridge.readImportCredentialSnapshot(prefs)
        assertTrue(
            "a non-Resilient in-memory store builds a literal complete snapshot; CP0 rejects it before the snapshot is used",
            CredentialResilienceBridge.snapshotComplete(snapshot)
        )
    }

    @Test
    fun initFailureStore_isNotPersistable_andStateIsNotPersistent() {
        val prefs = initFailurePrefs()

        assertFalse(
            "a launch whose init failed cannot persist new credentials",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
        assertFalse(
            "a launch whose init failed has no persisted credential writes",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertEquals(
            "an init failure must report NOT_PERSISTENT, distinct from the runtime MEMORY_ONLY downgrade",
            "NOT_PERSISTENT",
            CredentialResilienceBridge.credentialWriteState(prefs, AppPreferences.SECRET_ZOTERO_API_KEY)
        )
        val snapshot = CredentialResilienceBridge.readImportCredentialSnapshot(prefs)
        assertFalse(
            "an init-failed launch can never produce a complete snapshot",
            CredentialResilienceBridge.snapshotComplete(snapshot)
        )
    }

    @Test
    fun parkedWriteOnOneKeyBlocksGlobalPersistence_andThatKeyIsParked() {
        val fake = PersistentFakeSecretStore(strings).apply {
            seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "KEY_ALICE")
        }
        val prefs = persistentPrefs(strings, fake)
        fake.writeFailure = fake.writeFailureFor(AppPreferences.SECRET_ZOTERO_API_KEY, "KEY_BOB")

        prefs.zoteroApiKey = "KEY_BOB"

        assertEquals(
            "a parked write is visible to readers through the pending operation",
            "KEY_BOB",
            prefs.zoteroApiKey
        )
        assertFalse(
            "any parked write must block the write-time predicate",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
        assertFalse(
            "a parked write means not all credential writes reached disk",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertEquals(
            "the key with the parked write must report PARKED",
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(prefs, AppPreferences.SECRET_ZOTERO_API_KEY)
        )
        assertEquals(
            "a key without a parked write still reports PERSISTED",
            "PERSISTED",
            CredentialResilienceBridge.credentialWriteState(prefs, AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN)
        )
        val snapshot = CredentialResilienceBridge.readImportCredentialSnapshot(prefs)
        assertFalse(
            "a snapshot taken while a write is parked cannot be complete",
            CredentialResilienceBridge.snapshotComplete(snapshot)
        )
    }

    @Test
    fun parkedLongAndRemoveKeysAreParked_andReplayRestoresPersistence() {
        val expiresKey = AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT
        val signInKey = AppPreferences.SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT

        // (1) A parked long write.
        val longFake = PersistentFakeSecretStore(strings)
        val longPrefs = persistentPrefs(strings, longFake)
        longFake.longWriteFailure = { key, _ ->
            if (key == expiresKey) IOException("long write busy") else null
        }
        longPrefs.oneDriveTokenExpiresAt = 123L

        assertEquals(
            "a parked long write must report PARKED",
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(longPrefs, expiresKey)
        )
        assertFalse(
            "a parked long write means not all credential writes reached disk",
            CredentialResilienceBridge.allCredentialWritesPersisted(longPrefs)
        )

        longFake.longWriteFailure = null
        assertEquals(
            "reading replays the parked long write to the delegate",
            123L,
            longPrefs.oneDriveTokenExpiresAt
        )
        assertEquals(
            "after a successful replay the key is persisted",
            "PERSISTED",
            CredentialResilienceBridge.credentialWriteState(longPrefs, expiresKey)
        )
        assertTrue(
            "after a successful replay all writes are persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(longPrefs)
        )
        assertTrue(
            "after a successful replay the store accepts new writes again",
            CredentialResilienceBridge.canPersistCredentials(longPrefs)
        )

        // (2) A parked removeKeys (setting the sign-in attempt marker to 0 removes it).
        val removeFake = PersistentFakeSecretStore(strings).apply { seedLong(signInKey, 1L) }
        val removePrefs = persistentPrefs(strings, removeFake)
        assertEquals("the fixture must start with a stored attempt marker", 1L, removePrefs.oneDriveSignInAttemptAt)
        removeFake.removeFailure = { keys -> if (signInKey in keys) IOException("remove busy") else null }
        removePrefs.oneDriveSignInAttemptAt = 0L

        assertEquals(
            "a parked removal must report PARKED",
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(removePrefs, signInKey)
        )
        assertFalse(
            "a parked removal means not all credential writes reached disk",
            CredentialResilienceBridge.allCredentialWritesPersisted(removePrefs)
        )

        removeFake.removeFailure = null
        assertEquals(
            "reading replays the parked removal to the delegate",
            0L,
            removePrefs.oneDriveSignInAttemptAt
        )
        assertEquals(
            "after a successful replay the removed key is persisted",
            "PERSISTED",
            CredentialResilienceBridge.credentialWriteState(removePrefs, signInKey)
        )
        assertTrue(
            "after a successful replay of the removal all writes are persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(removePrefs)
        )
    }

    @Test
    fun removeCredentialsAndWipeAllSecretsClearParkedWrites() {
        val apiKey = AppPreferences.SECRET_ZOTERO_API_KEY
        val fake = PersistentFakeSecretStore(strings).apply { seedString(apiKey, "KEY_ALICE") }
        val prefs = persistentPrefs(strings, fake)

        // (1) removeCredentials clears the parked operation for that key.
        fake.writeFailure = fake.writeFailureFor(apiKey, "KEY_BOB")
        prefs.zoteroApiKey = "KEY_BOB"
        assertEquals(
            "the fixture must have parked the new Key",
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(prefs, apiKey)
        )
        fake.writeFailure = null

        val resilient = CredentialResilienceBridge.resilientStore(prefs)
        val removal = resilient.removeCredentials(apiKey)

        assertEquals(
            "a removal written through to a healthy persistent delegate must report PERSISTED",
            CredentialRemoval.PERSISTED,
            removal
        )
        assertEquals(
            "removeCredentials must drop the parked operation for the removed key",
            0,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )
        assertEquals(
            "the removed key must no longer be parked",
            "PERSISTED",
            CredentialResilienceBridge.credentialWriteState(prefs, apiKey)
        )
        assertNull(
            "the removed credential must read back as absent",
            prefs.zoteroApiKey
        )
        assertTrue(
            "after the removal all credential writes are persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )

        // (2) wipeAllSecrets clears every parked operation.
        fake.writeFailure = fake.writeFailureFor(apiKey, "KEY_CAROL")
        prefs.zoteroApiKey = "KEY_CAROL"
        assertEquals(
            "the second fixture step must have parked exactly one write",
            1,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )

        val wipe = resilient.wipeAllSecrets()

        assertTrue(
            "wipeAllSecrets on a healthy persistent delegate must succeed: $wipe",
            wipe.isSuccess
        )
        assertEquals(
            "wipeAllSecrets must clear the parked write counter",
            0,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )
        assertEquals(
            "after the wipe no key is parked",
            "PERSISTED",
            CredentialResilienceBridge.credentialWriteState(prefs, apiKey)
        )
        assertNull(
            "after the wipe the credential must read back as absent",
            prefs.zoteroApiKey
        )
    }

    @Test
    fun parkedWriteCountMirrorsEveryMutationSite() {
        val apiKey = AppPreferences.SECRET_ZOTERO_API_KEY
        val expiresKey = AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT
        val signInKey = AppPreferences.SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT
        val fake = PersistentFakeSecretStore(strings)
        val prefs = persistentPrefs(strings, fake)
        val resilient = CredentialResilienceBridge.resilientStore(prefs)

        assertEquals(
            "a freshly built healthy store must have no parked writes",
            0,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )

        // 1. putString parks one write.
        fake.writeFailure = { key, _ -> if (key == apiKey) IOException("write busy") else null }
        prefs.zoteroApiKey = "KEY_BOB"
        assertEquals(
            "parking a putString must be counted",
            1,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )

        // 2. putLong parks a second write.
        fake.longWriteFailure = { key, _ -> if (key == expiresKey) IOException("long busy") else null }
        prefs.oneDriveTokenExpiresAt = 5L
        assertEquals(
            "parking a putLong must be counted",
            2,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )

        // 3. removeKeys parks a third write.
        fake.removeFailure = { keys -> if (signInKey in keys) IOException("remove busy") else null }
        prefs.oneDriveSignInAttemptAt = 0L
        assertEquals(
            "parking a removeKeys must be counted",
            3,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )

        // 4. removeCredentials drops the parked operation of the removed key.
        fake.writeFailure = null
        fake.longWriteFailure = null
        fake.removeFailure = null
        val removal = resilient.removeCredentials(apiKey)
        assertEquals(
            "removing one credential from a healthy persistent delegate must report PERSISTED",
            CredentialRemoval.PERSISTED,
            removal
        )
        assertEquals(
            "removeCredentials must remove that key's parked operation from the count",
            2,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )

        // 6. replaying the remaining parked operations removes them from the count one by one.
        assertEquals(
            "reading replays the parked long write",
            5L,
            prefs.oneDriveTokenExpiresAt
        )
        assertEquals(
            "a successful replay must leave no parked writes",
            0,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )

        // 5. wipeAllSecrets clears the parked map.
        fake.writeFailure = { key, _ -> if (key == apiKey) IOException("write busy") else null }
        prefs.zoteroApiKey = "KEY_CAROL"
        assertEquals(
            "parking again must be counted before the wipe",
            1,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )
        val wipe = resilient.wipeAllSecrets()
        assertTrue("wipeAllSecrets on the healthy fake must succeed: $wipe", wipe.isSuccess)
        assertEquals(
            "wipeAllSecrets must clear the parked write count",
            0,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )

        // 7. a write that triggers the confirmed-corrupt downgrade clears the pending map.
        prefs.zoteroApiKey = "KEY_DAVE"
        assertEquals(
            "parking after the wipe must be counted",
            1,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )
        fake.writeFailure = { _, _ -> AEADBadTagException("bad tag") }
        prefs.oneDrivePkceCodeVerifier = "degrade-now"
        assertEquals(
            "a downgrade to memory must clear the parked write count",
            0,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )

        // 8a. discarding on a degraded store is refused and leaves the count untouched.
        assertFalse(
            "a degraded store cannot discard a parked write",
            CredentialResilienceBridge.discardParkedCredentialWrite(prefs, apiKey)
        )
        assertEquals(
            "a refused discard on a degraded store must not change the count",
            0,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )

        // 8b. discarding on a healthy store drops exactly the parked operation.
        // A fresh fixture: the downgrade above is irreversible for the rest of the process.
        val healthyFake = PersistentFakeSecretStore(strings)
        val healthyPrefs = persistentPrefs(strings, healthyFake)
        healthyFake.writeFailure = { key, _ -> if (key == apiKey) IOException("write busy") else null }
        healthyPrefs.zoteroApiKey = "KEY_BOB"
        assertEquals(
            "the healthy fixture must have one parked write before discarding",
            1,
            CredentialResilienceBridge.parkedWriteCount(healthyPrefs)
        )
        assertTrue(
            "discarding a parked write on a healthy store must succeed",
            CredentialResilienceBridge.discardParkedCredentialWrite(healthyPrefs, apiKey)
        )
        assertEquals(
            "discarding a parked write must clear the count",
            0,
            CredentialResilienceBridge.parkedWriteCount(healthyPrefs)
        )
    }

    @Test
    fun discardParkedWriteRemovesOnlyPendingAndLeavesDelegateUntouched() {
        val apiKey = AppPreferences.SECRET_ZOTERO_API_KEY
        val fake = PersistentFakeSecretStore(strings).apply { seedString(apiKey, "KEY_ALICE") }
        val prefs = persistentPrefs(strings, fake)
        fake.writeFailure = fake.writeFailureFor(apiKey, "KEY_BOB")
        prefs.zoteroApiKey = "KEY_BOB"
        assertEquals(
            "the fixture must have parked the new Key",
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(prefs, apiKey)
        )
        fake.clearLogs()

        assertTrue(
            "discarding a parked write must report success",
            CredentialResilienceBridge.discardParkedCredentialWrite(prefs, apiKey)
        )
        assertTrue(
            "discarding must not write a string to the delegate: ${fake.putStringCalls}",
            fake.putStringCalls.isEmpty()
        )
        assertTrue(
            "discarding must not write a long to the delegate: ${fake.putLongCalls}",
            fake.putLongCalls.isEmpty()
        )
        assertTrue(
            "discarding must not remove keys on the delegate: ${fake.removeKeyCalls}",
            fake.removeKeyCalls.isEmpty()
        )
        assertEquals(
            "discarding the parked write must leave the old Key on the delegate",
            "KEY_ALICE",
            prefs.zoteroApiKey
        )
        assertEquals(
            "no parked writes may remain after a discard",
            0,
            CredentialResilienceBridge.parkedWriteCount(prefs)
        )
        assertTrue(
            "after a discard every credential write is persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )

        fake.writeFailure = null
        assertEquals(
            "reading after clearing the failure still returns the old Key",
            "KEY_ALICE",
            prefs.zoteroApiKey
        )
    }

    @Test
    fun discardParkedWriteReturnsFalseWhenNotParkedOrDegraded() {
        val apiKey = AppPreferences.SECRET_ZOTERO_API_KEY

        // Nothing parked on a healthy store.
        val healthyFake = PersistentFakeSecretStore(strings)
        val healthyPrefs = persistentPrefs(strings, healthyFake)
        healthyFake.clearLogs()
        assertFalse(
            "discarding a key that is not parked must report false",
            CredentialResilienceBridge.discardParkedCredentialWrite(healthyPrefs, apiKey)
        )
        assertTrue(
            "a refused discard must not write a string to the delegate: ${healthyFake.putStringCalls}",
            healthyFake.putStringCalls.isEmpty()
        )
        assertTrue(
            "a refused discard must not write a long to the delegate: ${healthyFake.putLongCalls}",
            healthyFake.putLongCalls.isEmpty()
        )
        assertTrue(
            "a refused discard must not remove keys on the delegate: ${healthyFake.removeKeyCalls}",
            healthyFake.removeKeyCalls.isEmpty()
        )

        // Degraded store: pending writes were already cleared, and a discard is refused.
        val degradedFake = PersistentFakeSecretStore(strings).apply { seedString(apiKey, "KEY_ALICE") }
        val degradedPrefs = persistentPrefs(strings, degradedFake)
        degradedFake.getFailure = { key -> if (key == apiKey) AEADBadTagException("bad tag") else null }
        assertNull(
            "a confirmed-corrupt read must degrade the store and return no key",
            degradedPrefs.zoteroApiKey
        )
        assertEquals(
            "the degraded store must report MEMORY_ONLY",
            "MEMORY_ONLY",
            CredentialResilienceBridge.credentialWriteState(degradedPrefs, apiKey)
        )
        degradedFake.clearLogs()
        assertFalse(
            "a degraded store must refuse to discard a parked write",
            CredentialResilienceBridge.discardParkedCredentialWrite(degradedPrefs, apiKey)
        )
        assertTrue(
            "a refused discard on a degraded store must not write a string to the delegate: ${degradedFake.putStringCalls}",
            degradedFake.putStringCalls.isEmpty()
        )
        assertTrue(
            "a refused discard on a degraded store must not write a long to the delegate: ${degradedFake.putLongCalls}",
            degradedFake.putLongCalls.isEmpty()
        )
        assertTrue(
            "a refused discard on a degraded store must not remove keys on the delegate: ${degradedFake.removeKeyCalls}",
            degradedFake.removeKeyCalls.isEmpty()
        )
    }

    @Test
    fun runtimeDegradeMakesStateMemoryOnlyAndSnapshotIncomplete() {
        val apiKey = AppPreferences.SECRET_ZOTERO_API_KEY
        val fake = PersistentFakeSecretStore(strings).apply { seedString(apiKey, "KEY_ALICE") }
        val prefs = persistentPrefs(strings, fake)
        fake.getFailure = { key -> if (key == apiKey) AEADBadTagException("bad tag") else null }

        assertNull(
            "a confirmed-corrupt read must switch the store to memory only and return no key",
            prefs.zoteroApiKey
        )

        assertFalse(
            "a degraded store cannot persist new writes",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
        assertFalse(
            "a degraded store has no persisted writes",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertEquals(
            "a runtime downgrade must report MEMORY_ONLY",
            "MEMORY_ONLY",
            CredentialResilienceBridge.credentialWriteState(prefs, apiKey)
        )
        val snapshot = CredentialResilienceBridge.readImportCredentialSnapshot(prefs)
        assertFalse(
            "a snapshot from a degraded store must be incomplete",
            CredentialResilienceBridge.snapshotComplete(snapshot)
        )
        assertNull(
            "the degraded store must not expose the old key from memory",
            prefs.zoteroApiKey
        )
        assertFalse(
            "ResilientSecretStore.canPersistWritesNow must be false after a downgrade",
            CredentialResilienceBridge.resilientCanPersistWritesNow(prefs)
        )
        assertFalse(
            "ResilientSecretStore.allWritesPersisted must be false after a downgrade",
            CredentialResilienceBridge.resilientAllWritesPersisted(prefs)
        )
    }

    @Test
    fun transientReadErrorBlocksCanPersistButNotAllWritesPersisted() {
        val apiKey = AppPreferences.SECRET_ZOTERO_API_KEY
        val fake = PersistentFakeSecretStore(strings).apply { seedString(apiKey, "KEY_ALICE") }
        val prefs = persistentPrefs(strings, fake)
        fake.getFailure = { key -> if (key == apiKey) IOException("read busy") else null }

        assertNull(
            "a transient read failure yields no value",
            prefs.zoteroApiKey
        )
        assertFalse(
            "a recorded transient error must block the write-time predicate",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
        assertTrue(
            "a transient read error must not hide writes that already reached disk",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertEquals(
            "no parked write exists, so the key still reports PERSISTED",
            "PERSISTED",
            CredentialResilienceBridge.credentialWriteState(prefs, apiKey)
        )
    }

    @Test
    fun snapshotReflectsAllCredentialAndBackupRelevantPreferenceValues() {
        val fake = PersistentFakeSecretStore(strings).apply {
            seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "KEY_ALICE")
            seedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, "device-access")
            seedString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, "device-refresh")
            seedLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, 777L)
            seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, "alice@example.com")
            seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, "Alice")
        }
        val prefs = persistentPrefs(strings, fake)

        prefs.zoteroUserId = "111"
        prefs.zoteroUsername = "alice"
        prefs.zoteroReadOnlyVerified = true
        prefs.oneDriveClientId = "c"
        prefs.oneDriveBasePath = "B/path"
        prefs.oneDriveScopeStatus = OneDriveScopeStatus.WRITE_DETECTED
        // 123456 is below MIN_CACHE_LIMIT_BYTES, so the production setter clamps it; the snapshot
        // must agree with the value the preference actually exposes.
        prefs.cacheLimitBytes = 123_456L
        prefs.showAutoTags = true
        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY
        prefs.pdfKeepScreenOn = true
        prefs.pdfSmartFitEnabled = true

        val snapshot = CredentialResilienceBridge.readImportCredentialSnapshot(prefs)

        assertTrue(
            "the snapshot of a healthy persistent store must be complete",
            CredentialResilienceBridge.snapshotComplete(snapshot)
        )
        assertEquals(
            "snapshot.zoteroApiKey",
            "KEY_ALICE",
            CredentialResilienceBridge.snapshotProperty(snapshot, "zoteroApiKey")
        )
        assertEquals(
            "snapshot.zoteroUserId",
            "111",
            CredentialResilienceBridge.snapshotProperty(snapshot, "zoteroUserId")
        )
        assertEquals(
            "snapshot.zoteroUsername",
            "alice",
            CredentialResilienceBridge.snapshotProperty(snapshot, "zoteroUsername")
        )
        assertEquals(
            "snapshot.zoteroReadOnlyVerified",
            true,
            CredentialResilienceBridge.snapshotProperty(snapshot, "zoteroReadOnlyVerified")
        )
        assertEquals(
            "snapshot.oneDriveAccessToken",
            "device-access",
            CredentialResilienceBridge.snapshotProperty(snapshot, "oneDriveAccessToken")
        )
        assertEquals(
            "snapshot.oneDriveRefreshToken",
            "device-refresh",
            CredentialResilienceBridge.snapshotProperty(snapshot, "oneDriveRefreshToken")
        )
        assertEquals(
            "snapshot.oneDriveTokenExpiresAt",
            777L,
            CredentialResilienceBridge.snapshotProperty(snapshot, "oneDriveTokenExpiresAt")
        )
        assertEquals(
            "snapshot.oneDriveAccountEmail",
            "alice@example.com",
            CredentialResilienceBridge.snapshotProperty(snapshot, "oneDriveAccountEmail")
        )
        assertEquals(
            "snapshot.oneDriveAccountDisplayName",
            "Alice",
            CredentialResilienceBridge.snapshotProperty(snapshot, "oneDriveAccountDisplayName")
        )
        assertEquals(
            "snapshot.oneDriveClientId",
            "c",
            CredentialResilienceBridge.snapshotProperty(snapshot, "oneDriveClientId")
        )
        assertEquals(
            "snapshot.oneDriveBasePath",
            "B/path",
            CredentialResilienceBridge.snapshotProperty(snapshot, "oneDriveBasePath")
        )
        assertEquals(
            "snapshot.oneDriveScopeStatus",
            OneDriveScopeStatus.WRITE_DETECTED,
            CredentialResilienceBridge.snapshotProperty(snapshot, "oneDriveScopeStatus")
        )
        assertEquals(
            "snapshot.cacheLimitBytes must match the clamped preference value",
            AppPreferences.MIN_CACHE_LIMIT_BYTES,
            CredentialResilienceBridge.snapshotProperty(snapshot, "cacheLimitBytes")
        )
        assertEquals(
            "snapshot.showAutoTags",
            true,
            CredentialResilienceBridge.snapshotProperty(snapshot, "showAutoTags")
        )
        assertEquals(
            "snapshot.pdfNightInvert must be false for the SOFT_GRAY tint",
            false,
            CredentialResilienceBridge.snapshotProperty(snapshot, "pdfNightInvert")
        )
        assertEquals(
            "snapshot.pdfPaperTint",
            PdfPaperTint.SOFT_GRAY,
            CredentialResilienceBridge.snapshotProperty(snapshot, "pdfPaperTint")
        )
        assertEquals(
            "snapshot.pdfKeepScreenOn",
            true,
            CredentialResilienceBridge.snapshotProperty(snapshot, "pdfKeepScreenOn")
        )
        assertEquals(
            "snapshot.pdfSmartFitEnabled",
            true,
            CredentialResilienceBridge.snapshotProperty(snapshot, "pdfSmartFitEnabled")
        )
    }

    @Test
    fun snapshotIsIncompleteWhenReadTransientDegradedOrInitFailed() {
        val apiKey = AppPreferences.SECRET_ZOTERO_API_KEY
        val emailKey = AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL

        // (1) A transient read failure during the snapshot.
        val transientFake = PersistentFakeSecretStore(strings).apply {
            seedString(apiKey, "KEY_ALICE")
            seedString(emailKey, "alice@example.com")
        }
        val transientPrefs = persistentPrefs(strings, transientFake)
        transientFake.getFailure = { key -> if (key == emailKey) IOException("read busy") else null }
        val transientSnapshot = CredentialResilienceBridge.readImportCredentialSnapshot(transientPrefs)
        assertFalse(
            "a transient read while building the snapshot must mark it incomplete",
            CredentialResilienceBridge.snapshotComplete(transientSnapshot)
        )

        // (2) A runtime downgrade.
        val degradedFake = PersistentFakeSecretStore(strings).apply { seedString(apiKey, "KEY_ALICE") }
        val degradedPrefs = persistentPrefs(strings, degradedFake)
        degradedFake.getFailure = { key -> if (key == apiKey) AEADBadTagException("bad tag") else null }
        assertNull(
            "the fixture must degrade the store before taking the snapshot",
            degradedPrefs.zoteroApiKey
        )
        val degradedSnapshot = CredentialResilienceBridge.readImportCredentialSnapshot(degradedPrefs)
        assertFalse(
            "a snapshot from a degraded store must be incomplete",
            CredentialResilienceBridge.snapshotComplete(degradedSnapshot)
        )

        // (3) An init failure.
        val failedPrefs = initFailurePrefs()
        val failedSnapshot = CredentialResilienceBridge.readImportCredentialSnapshot(failedPrefs)
        assertFalse(
            "a snapshot from an init-failed launch must be incomplete",
            CredentialResilienceBridge.snapshotComplete(failedSnapshot)
        )

        // (4) A healthy store as the control.
        val healthyFake = PersistentFakeSecretStore(strings).apply { seedString(apiKey, "KEY_ALICE") }
        val healthyPrefs = persistentPrefs(strings, healthyFake)
        val healthySnapshot = CredentialResilienceBridge.readImportCredentialSnapshot(healthyPrefs)
        assertTrue(
            "a healthy persistent store must produce a complete snapshot",
            CredentialResilienceBridge.snapshotComplete(healthySnapshot)
        )
    }

    @Test
    fun successfulOperationClearsTransientErrorAndRestoresCanPersist() {
        val apiKey = AppPreferences.SECRET_ZOTERO_API_KEY
        val fake = PersistentFakeSecretStore(strings).apply { seedString(apiKey, "KEY_ALICE") }
        val prefs = persistentPrefs(strings, fake)
        fake.getFailure = { key -> if (key == apiKey) IOException("read busy") else null }
        assertNull("the transient read must return no value", prefs.zoteroApiKey)
        assertFalse(
            "a transient error must block the write-time predicate",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
        assertTrue(
            "the persisted write is still on disk",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )

        fake.getFailure = null

        assertEquals(
            "a successful read after the failure clears must return the stored Key",
            "KEY_ALICE",
            prefs.zoteroApiKey
        )
        assertTrue(
            "a successful operation must clear the transient error and restore canPersist",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
        assertTrue(
            "all writes remain persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
    }

    @Test
    fun nonPersistentWrappedDelegateIsMemoryOnlyAndIncomplete() {
        val apiKey = AppPreferences.SECRET_ZOTERO_API_KEY
        val fake = PersistentFakeSecretStore(strings, persistent = false).apply {
            seedString(apiKey, "KEY_ALICE")
        }
        val prefs = persistentPrefs(strings, fake)

        assertFalse(
            "a non-persistent delegate under the resilient wrapper cannot persist writes",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
        assertFalse(
            "a non-persistent delegate never has persisted writes",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertEquals(
            "a non-persistent delegate must report MEMORY_ONLY",
            "MEMORY_ONLY",
            CredentialResilienceBridge.credentialWriteState(prefs, apiKey)
        )
        val snapshot = CredentialResilienceBridge.readImportCredentialSnapshot(prefs)
        assertFalse(
            "the resilient snapshot completeness must be false when the delegate is not persistent",
            CredentialResilienceBridge.snapshotComplete(snapshot)
        )
    }
}
