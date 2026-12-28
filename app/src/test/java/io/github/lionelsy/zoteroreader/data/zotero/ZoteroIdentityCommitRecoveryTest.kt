package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupCaptureIncompleteException
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsWrite
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.SecretBatchCommitOutcome
import io.github.lionelsy.zoteroreader.data.prefs.SecretMutation
import io.github.lionelsy.zoteroreader.data.prefs.SecretStore
import io.github.lionelsy.zoteroreader.data.prefs.SecretWriteBatch
import io.github.lionelsy.zoteroreader.data.prefs.TestGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.ZoteroIdentityCommitOutcome
import io.github.lionelsy.zoteroreader.data.prefs.persistentPrefs
import io.github.lionelsy.zoteroreader.domain.AppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import javax.crypto.AEADBadTagException

/**
 * H2-02 red-newapi tests for the Zotero identity commit state machine and its startup recovery.
 *
 * The tests drive the frozen new APIs (`commitZoteroIdentity`, `readZoteroIdentitySnapshot`,
 * `zoteroIdentityRecoveryRequired`, `SecretReadHealth`, `SecretWriteBatch`, ...).
 */
class ZoteroIdentityCommitRecoveryTest {

    private val strings = ResourceFileAppStrings()

    private fun seedZoteroLegacy(
        fake: PersistentFakeSecretStore,
        general: GeneralPrefsStore,
        apiKey: String = "OLD",
        userId: String = "111",
        username: String = "old-user",
        readOnly: Boolean = false
    ) {
        fake.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, apiKey)
        general.putString(AppPreferences.KEY_ZOTERO_USER_ID, userId)
        general.putString(AppPreferences.KEY_ZOTERO_USERNAME, username)
        general.putBoolean(AppPreferences.KEY_ZOTERO_READ_ONLY_VERIFIED, readOnly)
    }

    private fun seedZoteroNewFormat(
        fake: PersistentFakeSecretStore,
        general: GeneralPrefsStore,
        apiKey: String = "OLD",
        userId: String = "111",
        username: String = "old-user",
        readOnly: Boolean = false,
        activeId: String = "A",
        secretCommitId: String = activeId
    ) {
        seedZoteroLegacy(fake, general, apiKey, userId, username, readOnly)
        general.putString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID, activeId)
        fake.seedString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID, secretCommitId)
    }

    private fun seedZoteroPending(
        general: GeneralPrefsStore,
        commitId: String? = null,
        intentReady: String? = null,
        oldCommitId: String? = null,
        userId: String? = null,
        username: String? = null,
        readOnly: String? = null,
        hadPreviousKey: String? = null
    ) {
        general.putString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID, commitId)
        general.putString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY, intentReady)
        general.putString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_OLD_COMMIT_ID, oldCommitId)
        general.putString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_USER_ID, userId)
        general.putString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_USERNAME, username)
        general.putString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_READ_ONLY, readOnly)
        general.putString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_HAD_PREVIOUS_KEY, hadPreviousKey)
    }

    private fun assertZoteroPendingAbsent(general: GeneralPrefsStore) {
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID))
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY))
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_OLD_COMMIT_ID))
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_USER_ID))
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_USERNAME))
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_READ_ONLY))
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_HAD_PREVIOUS_KEY))
    }

    private fun assertZoteroPending(
        general: GeneralPrefsStore,
        commitId: String,
        intentReady: String,
        oldCommitId: String?,
        userId: String?,
        username: String?,
        readOnly: String,
        hadPreviousKey: String
    ) {
        assertEquals(commitId, general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID))
        assertEquals(intentReady, general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY))
        assertEquals(oldCommitId, general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_OLD_COMMIT_ID))
        assertEquals(userId, general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_USER_ID))
        assertEquals(username, general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_USERNAME))
        assertEquals(readOnly, general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_READ_ONLY))
        assertEquals(hadPreviousKey, general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_HAD_PREVIOUS_KEY))
    }

    @Test
    fun commitZoteroIdentitySuccessWritesConsistentSecretAndGeneralMarkers() {
        val fake = PersistentFakeSecretStore(strings)
        val general = TestGeneralPrefsStore()
        seedZoteroLegacy(fake, general)
        val prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()

        val outcome = prefs.commitZoteroIdentity("NEW", "222", "new-user", true)

        assertEquals(ZoteroIdentityCommitOutcome.COMMITTED, outcome)
        assertEquals("NEW", prefs.zoteroApiKey)
        assertEquals("222", prefs.zoteroUserId)
        assertEquals("new-user", prefs.zoteroUsername)
        assertTrue(prefs.zoteroReadOnlyVerified)
        assertEquals("NEW", fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        val secretCommitId = fake.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID)
        assertNotNull(secretCommitId)
        assertTrue(secretCommitId!!.isNotBlank())
        assertEquals(secretCommitId, general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID))
        assertNull(fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertZoteroPendingAbsent(general)
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING))
        assertTrue(prefs.readZoteroIdentitySnapshot().complete)
        assertTrue(prefs.settingsFlow.value.hasZoteroApiKey)
        assertEquals("••••", prefs.settingsFlow.value.maskedZoteroApiKey)
    }

    @Test
    fun commitZoteroIdentitySecretBatchFailureRestoresOldPairWithNoPending() {
        // A: a secret-batch failure restores the old pair and clears the intent.
        val fakeA = PersistentFakeSecretStore(strings)
        val generalA = TestGeneralPrefsStore()
        seedZoteroLegacy(fakeA, generalA)
        val prefsA = persistentPrefs(strings, fakeA, generalA)
        fakeA.clearLogs()
        fakeA.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID && value != null) {
                IOException("write busy")
            } else {
                null
            }
        }

        val outcomeA = prefsA.commitZoteroIdentity("NEW", "222", "new-user", true)
        fakeA.writeFailure = null

        assertEquals(ZoteroIdentityCommitOutcome.NOT_COMMITTED, outcomeA)
        assertEquals("OLD", prefsA.zoteroApiKey)
        assertEquals("111", prefsA.zoteroUserId)
        assertEquals("old-user", prefsA.zoteroUsername)
        assertFalse(prefsA.zoteroReadOnlyVerified)
        assertEquals("OLD", fakeA.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertNull(fakeA.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertNull(fakeA.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertZoteroPendingAbsent(generalA)
        assertNull(generalA.getString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID))
        assertNull(generalA.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING))
        assertFalse(prefsA.zoteroIdentityRecoveryRequired)
        assertTrue(prefsA.readZoteroIdentitySnapshot().complete)

        // B: a failed intent write (with a simulated partial write) never touches the secret store.
        val fakeB = PersistentFakeSecretStore(strings)
        val backingB = InMemoryGeneralPrefsStore()
        val generalB = ScriptedGeneralStore(backingB)
        seedZoteroLegacy(fakeB, generalB)
        val prefsB = AppPreferences.createForTesting(
            secretStore = fakeB,
            generalStore = generalB,
            strings = strings
        )
        fakeB.clearLogs()
        var intentWriteAttempts = 0
        generalB.writeDurablyScript = { write ->
            if (write.strings[AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY] != null) {
                intentWriteAttempts++
                backingB.putString(
                    AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_USER_ID,
                    write.strings[AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_USER_ID]
                )
                backingB.putString(
                    AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID,
                    write.strings[AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID]
                )
                false
            } else {
                null
            }
        }

        val outcomeB = prefsB.commitZoteroIdentity("NEW", "222", "new-user", true)

        assertEquals("the scripted intent write must have been attempted once", 1, intentWriteAttempts)
        assertEquals(ZoteroIdentityCommitOutcome.NOT_COMMITTED, outcomeB)
        assertTrue("a failed intent write must not write any secret", fakeB.putStringCalls.isEmpty())
        assertTrue(fakeB.putLongCalls.isEmpty())
        assertEquals("OLD", fakeB.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertNull(fakeB.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertNull(fakeB.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertZoteroPendingAbsent(generalB)
        assertEquals("111", prefsB.zoteroUserId)
        assertEquals("old-user", prefsB.zoteroUsername)
        assertFalse(prefsB.zoteroReadOnlyVerified)
        assertNull(generalB.getString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID))
        assertFalse(prefsB.zoteroIdentityRecoveryRequired)
        assertEquals("OLD", prefsB.zoteroApiKey)
        assertTrue(prefsB.readZoteroIdentitySnapshot().complete)
    }

    @Test
    fun commitZoteroIdentityGeneralCommitFailureRestoresOldSecretAndGeneral() {
        // A: a failed general commit write rolls the secret batch and general identity back.
        val fakeA = PersistentFakeSecretStore(strings)
        val generalA = ScriptedGeneralStore()
        seedZoteroLegacy(fakeA, generalA)
        val prefsA = AppPreferences.createForTesting(
            secretStore = fakeA,
            generalStore = generalA,
            strings = strings
        )
        fakeA.clearLogs()
        generalA.writeDurablyScript = { write ->
            if (write.strings[AppPreferences.KEY_ZOTERO_USER_ID] == "222") false else null
        }

        val outcomeA = prefsA.commitZoteroIdentity("NEW", "222", "new-user", true)

        assertEquals(ZoteroIdentityCommitOutcome.NOT_COMMITTED, outcomeA)
        assertEquals("OLD", prefsA.zoteroApiKey)
        assertEquals("111", prefsA.zoteroUserId)
        assertEquals("old-user", prefsA.zoteroUsername)
        assertFalse(prefsA.zoteroReadOnlyVerified)
        assertEquals("OLD", fakeA.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertNull(fakeA.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertNull(fakeA.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertZoteroPendingAbsent(generalA)
        assertNull(generalA.getString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID))
        assertFalse(prefsA.zoteroIdentityRecoveryRequired)
        assertTrue(prefsA.readZoteroIdentitySnapshot().complete)

        // B: when the secret rollback also fails, recovery is required and the backup is kept.
        val fakeB = PersistentFakeSecretStore(strings)
        val generalB = ScriptedGeneralStore()
        seedZoteroLegacy(fakeB, generalB)
        val prefsB = AppPreferences.createForTesting(
            secretStore = fakeB,
            generalStore = generalB,
            strings = strings
        )
        fakeB.clearLogs()
        generalB.writeDurablyScript = { write ->
            if (write.strings[AppPreferences.KEY_ZOTERO_USER_ID] == "222") false else null
        }
        fakeB.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ZOTERO_API_KEY && value == "OLD") {
                IOException("rollback busy")
            } else {
                null
            }
        }

        val outcomeB = prefsB.commitZoteroIdentity("NEW", "222", "new-user", true)

        assertEquals(ZoteroIdentityCommitOutcome.RECOVERY_REQUIRED, outcomeB)
        assertTrue(prefsB.zoteroIdentityRecoveryRequired)
        assertNull(prefsB.zoteroApiKey)
        assertEquals("111", prefsB.zoteroUserId)
        assertEquals("old-user", prefsB.zoteroUsername)
        assertFalse(prefsB.zoteroReadOnlyVerified)
        assertZoteroPendingAbsent(generalB)
        assertEquals(
            "the backup written by the failed commit must stay until a rollback succeeds",
            "OLD",
            fakeB.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT)
        )
        assertFalse(prefsB.readImportCredentialSnapshot().complete)
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefsB, nowMillis = 1L)
        }
        assertFalse(prefsB.settingsFlow.value.hasZoteroApiKey)
        assertEquals("", prefsB.settingsFlow.value.maskedZoteroApiKey)

        fakeB.writeFailure = null
        generalB.writeDurablyScript = null
        val finalOutcome = prefsB.commitZoteroIdentity("NEW2", "222", "new-user", true)

        assertEquals(ZoteroIdentityCommitOutcome.COMMITTED, finalOutcome)
        assertFalse(prefsB.zoteroIdentityRecoveryRequired)
        assertEquals("NEW2", prefsB.zoteroApiKey)
        assertEquals("222", prefsB.zoteroUserId)
        assertEquals("new-user", prefsB.zoteroUsername)
        assertTrue(prefsB.zoteroReadOnlyVerified)
        assertZoteroPendingAbsent(generalB)
        assertNull(generalB.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING))
        assertNull(fakeB.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertTrue(prefsB.readZoteroIdentitySnapshot().complete)
        assertNotNull(ConfigBackupManager.capture(prefsB, nowMillis = 1L))
    }

    @Test
    fun startupPendingWithMatchingSecretCommitPromotesNewIdentityAndCleansBackup() {
        val fake = PersistentFakeSecretStore(strings)
        val base = InMemoryGeneralPrefsStore()
        val general = TestGeneralPrefsStore(base)
        seedZoteroNewFormat(fake, general, apiKey = "OLD", activeId = "A", secretCommitId = "A")
        seedZoteroPending(
            general,
            commitId = "P",
            intentReady = "P",
            oldCommitId = "A",
            userId = "222",
            username = "new-user",
            readOnly = "true",
            hadPreviousKey = "true"
        )
        fake.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "NEW")
        fake.seedString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID, "P")
        fake.seedString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT, "OLD")

        val prefs = persistentPrefs(strings, fake, general)

        assertEquals("NEW", prefs.zoteroApiKey)
        assertEquals("222", prefs.zoteroUserId)
        assertEquals("new-user", prefs.zoteroUsername)
        assertTrue(prefs.zoteroReadOnlyVerified)
        assertEquals("P", general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID))
        assertZoteroPendingAbsent(general)
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING))
        assertNull(fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertFalse(prefs.zoteroIdentityRecoveryRequired)
        assertTrue(prefs.readZoteroIdentitySnapshot().complete)

        val payload = ConfigBackupManager.capture(prefs, nowMillis = 1L)
        assertEquals("NEW", payload.zotero?.apiKey)
        assertEquals("222", payload.zotero?.userId)
        assertEquals("new-user", payload.zotero?.username)
        assertTrue(payload.zotero?.readOnlyVerified == true)
    }

    @Test
    fun startupPendingWithoutMatchingCommitRestoresOldKeyFromBackup() {
        val fake = PersistentFakeSecretStore(strings)
        val base = InMemoryGeneralPrefsStore()
        val general = TestGeneralPrefsStore(base)
        seedZoteroNewFormat(fake, general, apiKey = "OLD", activeId = "A", secretCommitId = "A")
        seedZoteroPending(
            general,
            commitId = "P",
            intentReady = "P",
            oldCommitId = "A",
            userId = "222",
            username = "new-user",
            readOnly = "true",
            hadPreviousKey = "true"
        )
        fake.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "NEW_PARTIAL")
        fake.seedString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT, "OLD")
        // No secret commit id: the pending commit did not land the new marker.

        val prefs = persistentPrefs(strings, fake, general)

        assertFalse(prefs.zoteroIdentityRecoveryRequired)
        assertEquals("OLD", prefs.zoteroApiKey)
        assertEquals("OLD", fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertEquals("A", fake.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertNull(fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertEquals("111", prefs.zoteroUserId)
        assertEquals("old-user", prefs.zoteroUsername)
        assertFalse(prefs.zoteroReadOnlyVerified)
        assertEquals("A", general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID))
        assertZoteroPendingAbsent(general)
        assertTrue(prefs.readZoteroIdentitySnapshot().complete)
    }

    @Test
    fun startupMarkerMismatchQuarantinesApiKeyAndFailsIdentitySnapshot() {
        // Startup mismatch: active id A vs secret commit id B.
        val fakeM = PersistentFakeSecretStore(strings)
        val generalM = TestGeneralPrefsStore()
        seedZoteroNewFormat(fakeM, generalM, apiKey = "KEY", activeId = "A", secretCommitId = "B")
        val prefsM = persistentPrefs(strings, fakeM, generalM)

        assertTrue(prefsM.zoteroIdentityRecoveryRequired)
        assertNull(prefsM.zoteroApiKey)
        assertEquals("111", prefsM.zoteroUserId)
        val snapshotM = prefsM.readZoteroIdentitySnapshot()
        assertFalse(snapshotM.complete)
        assertTrue(snapshotM.recoveryRequired)
        assertNull(snapshotM.pendingCommitId)
        assertNull(snapshotM.apiKey)
        assertFalse(prefsM.settingsFlow.value.hasZoteroApiKey)
        assertEquals("", prefsM.settingsFlow.value.maskedZoteroApiKey)
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefsM, nowMillis = 1L)
        }

        // A pending commit id written after construction makes capture fail too.
        generalM.putString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID, "P")
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefsM, nowMillis = 1L)
        }

        // Pending alone (healthy identity, pending commit id non-null) must also fail capture.
        val fakeP = PersistentFakeSecretStore(strings)
        val generalP = TestGeneralPrefsStore()
        seedZoteroNewFormat(fakeP, generalP, apiKey = "KEY", activeId = "A", secretCommitId = "A")
        val prefsP = persistentPrefs(strings, fakeP, generalP)
        generalP.putString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID, "P")
        val snapshotP = prefsP.readZoteroIdentitySnapshot()
        assertFalse(snapshotP.complete)
        assertEquals("P", snapshotP.pendingCommitId)
        assertFalse(prefsP.zoteroIdentityRecoveryRequired)
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefsP, nowMillis = 1L)
        }

        // In-progress commit: a hook observes capture failure and the re-entrant commit refusal.
        val baseI = InMemoryGeneralPrefsStore()
        val fakeI = PersistentFakeSecretStore(strings)
        var hookFires = 0
        var captureThrewInCommit = false
        var reentrantCommitOutcome: ZoteroIdentityCommitOutcome? = null
        lateinit var prefsI: AppPreferences
        val generalI = TestGeneralPrefsStore(
            base = baseI,
            afterPutString = { key, value ->
                if (
                    key == AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY &&
                    value != null &&
                    hookFires == 0
                ) {
                    hookFires++
                    captureThrewInCommit = runCatching {
                        ConfigBackupManager.capture(prefsI, nowMillis = 1L)
                    }.exceptionOrNull() is ConfigBackupCaptureIncompleteException
                    reentrantCommitOutcome = prefsI.commitZoteroIdentity(
                        "OTHER",
                        "333",
                        "other",
                        false
                    )
                }
            }
        )
        seedZoteroLegacy(fakeI, generalI)
        prefsI = persistentPrefs(strings, fakeI, generalI)

        val outcomeI = prefsI.commitZoteroIdentity("NEW", "222", "new-user", true)

        assertEquals("the in-progress hook must have fired once", 1, hookFires)
        assertTrue("capture during the in-progress commit must throw", captureThrewInCommit)
        assertEquals(ZoteroIdentityCommitOutcome.NOT_COMMITTED, reentrantCommitOutcome)
        assertEquals(ZoteroIdentityCommitOutcome.COMMITTED, outcomeI)
        assertEquals("NEW", prefsI.zoteroApiKey)
    }

    private fun seedRecoveryGeneral(base: InMemoryGeneralPrefsStore) {
        base.putString(AppPreferences.KEY_ZOTERO_USER_ID, "111")
        base.putString(AppPreferences.KEY_ZOTERO_USERNAME, "old-user")
        base.putBoolean(AppPreferences.KEY_ZOTERO_READ_ONLY_VERIFIED, false)
        base.putString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID, "A")
        seedZoteroPending(
            general = base,
            commitId = "P1",
            intentReady = "P1",
            oldCommitId = "A",
            userId = "111",
            username = "old-user",
            readOnly = "false",
            hadPreviousKey = "true"
        )
        base.putString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING, "true")
    }

    private fun assertRecoveryPendingPreserved(general: GeneralPrefsStore) {
        assertZoteroPending(general, "P1", "P1", "A", "111", "old-user", "false", "true")
        assertEquals("true", general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING))
        assertEquals("A", general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID))
    }

    @Test
    fun recoveryStateRecommitFailureKeepsPriorPendingBackupAndRecovery() {
        val fake = PersistentFakeSecretStore(strings)
        val base = InMemoryGeneralPrefsStore()
        seedRecoveryGeneral(base)
        fake.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "NEW")
        fake.seedString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID, "P1")
        fake.seedString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT, "OLD")
        val general = ScriptedGeneralStore(base)
        val prefs = AppPreferences.createForTesting(
            secretStore = fake,
            generalStore = general,
            strings = strings
        )

        assertTrue(prefs.zoteroIdentityRecoveryRequired)
        assertNull(prefs.zoteroApiKey)
        assertRecoveryPendingPreserved(general)
        assertEquals("111", prefs.zoteroUserId)
        assertEquals("OLD", fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefs, nowMillis = 1L)
        }

        // a) The secret batch fails with NOT_PERSISTED; prior pending and backup stay.
        fake.writeFailure = { key, value ->
            if (
                key == AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID &&
                value != null &&
                value != "P1"
            ) {
                IOException("write busy")
            } else {
                null
            }
        }
        val outcomeA = prefs.commitZoteroIdentity("NEW2", "222", "new-user", true)
        fake.writeFailure = null

        assertEquals(ZoteroIdentityCommitOutcome.RECOVERY_REQUIRED, outcomeA)
        assertTrue(prefs.zoteroIdentityRecoveryRequired)
        assertNull(prefs.zoteroApiKey)
        assertRecoveryPendingPreserved(general)
        assertEquals("111", prefs.zoteroUserId)
        assertEquals("OLD", fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertEquals("NEW", fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertEquals("P1", fake.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefs, nowMillis = 1L)
        }

        // b) The general commit write fails; the secret rollback restores the prior backup.
        general.writeDurablyScript = { write ->
            if (write.strings[AppPreferences.KEY_ZOTERO_USER_ID] == "222") false else null
        }
        val outcomeB = prefs.commitZoteroIdentity("NEW2", "222", "new-user", true)

        assertEquals(ZoteroIdentityCommitOutcome.RECOVERY_REQUIRED, outcomeB)
        assertTrue(prefs.zoteroIdentityRecoveryRequired)
        assertNull(prefs.zoteroApiKey)
        assertRecoveryPendingPreserved(general)
        assertEquals("111", prefs.zoteroUserId)
        assertEquals("OLD", fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertEquals("NEW", fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertEquals("P1", fake.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefs, nowMillis = 1L)
        }

        // c) An atomic volatile-only delegate applies then reports APPLIED_VOLATILE_ONLY; the
        // reverse batch restores the values and keeps PREVIOUS=OLD, still requiring recovery.
        val baseC = InMemoryGeneralPrefsStore()
        seedRecoveryGeneral(baseC)
        val generalC = TestGeneralPrefsStore(baseC)
        val volatileStore = VolatileBatchSecretStore(strings)
        volatileStore.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "NEW")
        volatileStore.seedString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID, "P1")
        volatileStore.seedString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT, "OLD")
        val prefsC = AppPreferences.createForTesting(
            secretStore = volatileStore,
            generalStore = generalC,
            strings = strings
        )
        assertTrue(prefsC.zoteroIdentityRecoveryRequired)

        val outcomeC = prefsC.commitZoteroIdentity("NEW2", "222", "new-user", true)

        assertEquals(ZoteroIdentityCommitOutcome.RECOVERY_REQUIRED, outcomeC)
        assertTrue(prefsC.zoteroIdentityRecoveryRequired)
        assertNull(prefsC.zoteroApiKey)
        assertEquals("OLD", volatileStore.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertEquals("NEW", volatileStore.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertEquals("P1", volatileStore.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertRecoveryPendingPreserved(generalC)
        assertEquals("111", prefsC.zoteroUserId)
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefsC, nowMillis = 1L)
        }

        // After clearing both injected failures, the next commit completes and clears the backup.
        general.writeDurablyScript = null
        val finalOutcome = prefs.commitZoteroIdentity("NEW2", "222", "new-user", true)

        assertEquals(ZoteroIdentityCommitOutcome.COMMITTED, finalOutcome)
        assertFalse(prefs.zoteroIdentityRecoveryRequired)
        assertEquals("NEW2", prefs.zoteroApiKey)
        assertEquals("222", prefs.zoteroUserId)
        assertEquals("new-user", prefs.zoteroUsername)
        assertTrue(prefs.zoteroReadOnlyVerified)
        assertZoteroPendingAbsent(general)
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING))
        assertNull(fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertTrue(prefs.readZoteroIdentitySnapshot().complete)
        assertNotNull(ConfigBackupManager.capture(prefs, nowMillis = 1L))
    }

    @Test
    fun startupZoteroPendingRespectsHadPreviousKeyAndIntentCompleteness() {
        // a) Only PENDING_COMMIT_ID=P: an incomplete intent never touches the healthy old pair.
        val fakeA = PersistentFakeSecretStore(strings)
        val generalA = TestGeneralPrefsStore()
        seedZoteroNewFormat(fakeA, generalA, apiKey = "OLD", activeId = "A", secretCommitId = "A")
        seedZoteroPending(generalA, commitId = "P")
        val prefsA = persistentPrefs(strings, fakeA, generalA)

        assertTrue(prefsA.zoteroIdentityRecoveryRequired)
        assertNull(prefsA.zoteroApiKey)
        assertEquals("111", prefsA.zoteroUserId)
        assertEquals("A", generalA.getString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID))
        assertEquals("OLD", fakeA.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertEquals("A", fakeA.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertEquals("P", generalA.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID))
        assertNull(generalA.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY))
        assertNull(generalA.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_READ_ONLY))
        assertNull(generalA.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_HAD_PREVIOUS_KEY))

        // b) Complete pending with hadPreviousKey=true but no previous backup: recovery, apiKey kept.
        val fakeB = PersistentFakeSecretStore(strings)
        val generalB = TestGeneralPrefsStore()
        seedZoteroNewFormat(fakeB, generalB, apiKey = "OLD", activeId = "A", secretCommitId = "A")
        seedZoteroPending(
            generalB,
            commitId = "P",
            intentReady = "P",
            oldCommitId = "A",
            userId = "222",
            username = "new-user",
            readOnly = "true",
            hadPreviousKey = "true"
        )
        val prefsB = persistentPrefs(strings, fakeB, generalB)

        assertTrue(prefsB.zoteroIdentityRecoveryRequired)
        assertNull(prefsB.zoteroApiKey)
        assertEquals("111", prefsB.zoteroUserId)
        assertEquals("A", generalB.getString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID))
        assertEquals("OLD", fakeB.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertEquals("A", fakeB.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertNull(fakeB.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertZoteroPending(generalB, "P", "P", "A", "222", "new-user", "true", "true")

        // c) Complete pending with hadPreviousKey=false and no old identity: clear the half-write.
        val fakeC = PersistentFakeSecretStore(strings)
        val generalC = TestGeneralPrefsStore()
        seedZoteroPending(
            generalC,
            commitId = "P",
            intentReady = "P",
            oldCommitId = null,
            userId = "222",
            username = "new-user",
            readOnly = "true",
            hadPreviousKey = "false"
        )
        fakeC.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "NEW_PARTIAL")
        val prefsC = persistentPrefs(strings, fakeC, generalC)

        assertFalse(prefsC.zoteroIdentityRecoveryRequired)
        assertNull(fakeC.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertNull(fakeC.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertNull(fakeC.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertZoteroPendingAbsent(generalC)
        assertNull(prefsC.zoteroApiKey)
        assertNull(prefsC.zoteroUserId)
        assertNull(prefsC.zoteroUsername)
        assertFalse(prefsC.zoteroReadOnlyVerified)
        val snapshotC = prefsC.readZoteroIdentitySnapshot()
        assertTrue(snapshotC.complete)
        assertNull(snapshotC.apiKey)
        assertNull(snapshotC.userId)
        assertNull(snapshotC.username)
        assertFalse(snapshotC.readOnlyVerified)

        // d) Complete pending with hadPreviousKey=false but an old healthy identity: keep the old key.
        val fakeD = PersistentFakeSecretStore(strings)
        val generalD = TestGeneralPrefsStore()
        seedZoteroNewFormat(fakeD, generalD, apiKey = "OLD", activeId = "A", secretCommitId = "A")
        seedZoteroPending(
            generalD,
            commitId = "P",
            intentReady = "P",
            oldCommitId = null,
            userId = "222",
            username = "new-user",
            readOnly = "true",
            hadPreviousKey = "false"
        )
        val prefsD = persistentPrefs(strings, fakeD, generalD)

        assertTrue(prefsD.zoteroIdentityRecoveryRequired)
        assertNull(prefsD.zoteroApiKey)
        assertEquals("111", prefsD.zoteroUserId)
        assertEquals("A", generalD.getString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID))
        assertEquals("OLD", fakeD.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertEquals("A", fakeD.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertZoteroPending(generalD, "P", "P", null, "222", "new-user", "true", "false")
    }

    @Test
    fun previousKeyBackupIsRemovedBeforeIntentAndRetriedAfterCommit() {
        // A: startup removes a stale previous-key backup and keeps the active key.
        val fakeA = PersistentFakeSecretStore(strings)
        val generalA = TestGeneralPrefsStore()
        seedZoteroNewFormat(fakeA, generalA, apiKey = "OLD", activeId = "C1", secretCommitId = "C1")
        fakeA.seedString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT, "OLDER")
        val prefsA = persistentPrefs(strings, fakeA, generalA)

        assertNull(fakeA.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertEquals("OLD", prefsA.zoteroApiKey)
        assertEquals("OLD", fakeA.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertFalse(prefsA.zoteroIdentityRecoveryRequired)
        assertTrue(prefsA.readZoteroIdentitySnapshot().complete)

        // B: a failed pre-delete of PREVIOUS aborts before intent and keeps the backup.
        val fakeB = PersistentFakeSecretStore(strings)
        val generalB = TestGeneralPrefsStore()
        seedZoteroNewFormat(fakeB, generalB, apiKey = "OLD", activeId = "C1", secretCommitId = "C1")
        fakeB.seedString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT, "OLDER")
        val prefsB = persistentPrefs(strings, fakeB, generalB)
        // Startup cleanup removed the stale backup; re-seed it at commit time.
        assertNull(fakeB.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        fakeB.seedString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT, "OLDER")
        fakeB.clearLogs()
        val generalLogBefore = generalB.writeLog.toList()
        fakeB.removeFailure = { keys ->
            if (AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT in keys) {
                IOException("remove busy")
            } else {
                null
            }
        }

        val outcomeB = prefsB.commitZoteroIdentity("NEW", "222", "new-user", true)

        assertEquals(ZoteroIdentityCommitOutcome.NOT_COMMITTED, outcomeB)
        assertEquals("OLD", fakeB.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertEquals("C1", fakeB.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertEquals(
            "OLDER",
            fakeB.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT)
        )
        assertTrue("a failed pre-delete must write no secret strings", fakeB.putStringCalls.isEmpty())
        assertTrue("a failed pre-delete must write no secret longs", fakeB.putLongCalls.isEmpty())
        assertTrue(
            "the failed pre-delete must have been attempted",
            fakeB.removeKeyCalls.any {
                it == listOf(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT)
            }
        )
        assertZoteroPendingAbsent(generalB)
        assertEquals("no intent may be written after a failed pre-delete", generalLogBefore, generalB.writeLog)
        assertEquals("C1", generalB.getString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID))
        assertEquals("111", prefsB.zoteroUserId)
        assertEquals("old-user", prefsB.zoteroUsername)
        assertFalse(prefsB.zoteroReadOnlyVerified)
        assertTrue(prefsB.hasParkedSecretWrites)

        // C: a post-commit cleanup failure leaves PREVIOUS residue; restart retries and deletes it.
        val fakeC = PersistentFakeSecretStore(strings)
        val generalC = TestGeneralPrefsStore()
        seedZoteroLegacy(fakeC, generalC)
        val prefsC = persistentPrefs(strings, fakeC, generalC)
        fakeC.clearLogs()
        var previousRemoveAttempts = 0
        fakeC.removeFailure = { keys ->
            if (AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT in keys) {
                previousRemoveAttempts++
                if (previousRemoveAttempts >= 2) IOException("remove busy") else null
            } else {
                null
            }
        }

        val outcomeC = prefsC.commitZoteroIdentity("NEW", "222", "new-user", true)

        assertEquals(ZoteroIdentityCommitOutcome.COMMITTED, outcomeC)
        assertTrue(
            "the pre-delete and the post-commit cleanup must both have been attempted",
            previousRemoveAttempts >= 2
        )
        assertEquals(
            "the failed post-commit cleanup must leave the backup behind",
            "OLD",
            fakeC.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT)
        )
        assertEquals("NEW", fakeC.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertEquals("NEW", prefsC.zoteroApiKey)
        assertEquals("222", prefsC.zoteroUserId)
        assertEquals("new-user", prefsC.zoteroUsername)
        assertTrue(prefsC.zoteroReadOnlyVerified)
        assertFalse(prefsC.zoteroIdentityRecoveryRequired)

        fakeC.removeFailure = null
        val restartedC = AppPreferences.createForTesting(
            secretStore = fakeC,
            generalStore = generalC,
            strings = strings
        )

        assertNull(
            "the restarted startup chain 2 must delete the previous-key backup",
            fakeC.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT)
        )
        assertEquals("NEW", restartedC.zoteroApiKey)
        assertEquals("NEW", fakeC.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertFalse(restartedC.zoteroIdentityRecoveryRequired)
        assertTrue(restartedC.readZoteroIdentitySnapshot().complete)
    }

    @Test
    fun volatileOnlyAndDegradedSecretOutcomesQuarantineZoteroIdentity() {
        // A: APPLIED_VOLATILE_ONLY is reversed; the old pair stays and recovery is false.
        val volatileStore = VolatileBatchSecretStore(strings)
        volatileStore.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "OLD")
        volatileStore.seedString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID, "A")
        val baseA = InMemoryGeneralPrefsStore()
        baseA.putString(AppPreferences.KEY_ZOTERO_USER_ID, "111")
        baseA.putString(AppPreferences.KEY_ZOTERO_USERNAME, "old-user")
        baseA.putBoolean(AppPreferences.KEY_ZOTERO_READ_ONLY_VERIFIED, false)
        baseA.putString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID, "A")
        val generalA = TestGeneralPrefsStore(baseA)
        val prefsA = AppPreferences.createForTesting(
            secretStore = volatileStore,
            generalStore = generalA,
            strings = strings
        )

        val outcomeA = prefsA.commitZoteroIdentity("NEW", "222", "new-user", true)

        assertEquals(ZoteroIdentityCommitOutcome.NOT_COMMITTED, outcomeA)
        assertEquals("OLD", volatileStore.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertEquals("A", volatileStore.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertNull(volatileStore.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertFalse(prefsA.zoteroIdentityRecoveryRequired)
        assertEquals("OLD", prefsA.zoteroApiKey)
        assertEquals("111", prefsA.zoteroUserId)
        assertEquals("old-user", prefsA.zoteroUsername)
        assertFalse(prefsA.zoteroReadOnlyVerified)
        assertZoteroPendingAbsent(generalA)
        assertNull(generalA.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING))
        assertEquals("A", generalA.getString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID))
        val snapshotA = prefsA.settingsFlow.value
        assertTrue(snapshotA.hasZoteroApiKey)
        assertEquals(prefsA.maskedZoteroApiKey(), snapshotA.maskedZoteroApiKey)
        assertEquals("••••", snapshotA.maskedZoteroApiKey)
        assertEquals(prefsA.zoteroUserId, snapshotA.zoteroUserId)
        assertEquals(prefsA.zoteroUsername, snapshotA.zoteroUsername)

        // B: writeBatch throwing AEADBadTagException degrades the store and requires recovery.
        val storeB = AeadFailingBatchSecretStore(strings)
        storeB.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "OLD")
        storeB.seedString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID, "A")
        val baseB = InMemoryGeneralPrefsStore()
        baseB.putString(AppPreferences.KEY_ZOTERO_USER_ID, "111")
        baseB.putString(AppPreferences.KEY_ZOTERO_USERNAME, "old-user")
        baseB.putBoolean(AppPreferences.KEY_ZOTERO_READ_ONLY_VERIFIED, false)
        baseB.putString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID, "A")
        val generalB = TestGeneralPrefsStore(baseB)
        val prefsB = AppPreferences.createForTesting(
            secretStore = storeB,
            generalStore = generalB,
            strings = strings
        )

        val outcomeB = prefsB.commitZoteroIdentity("NEW", "222", "new-user", true)

        assertEquals(ZoteroIdentityCommitOutcome.RECOVERY_REQUIRED, outcomeB)
        assertTrue(prefsB.zoteroIdentityRecoveryRequired)
        assertNull(prefsB.zoteroApiKey)
        assertEquals("111", prefsB.zoteroUserId)
        assertEquals("old-user", prefsB.zoteroUsername)
        assertZoteroPendingAbsent(generalB)
        assertEquals("OLD", storeB.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertEquals("A", storeB.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertNull(storeB.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefsB, nowMillis = 1L)
        }
        val snapshotB = prefsB.settingsFlow.value
        assertFalse(snapshotB.hasZoteroApiKey)
        assertEquals("", snapshotB.maskedZoteroApiKey)
        assertEquals("111", snapshotB.zoteroUserId)
    }

    private class ScriptedGeneralStore(
        private val backing: GeneralPrefsStore = InMemoryGeneralPrefsStore()
    ) : GeneralPrefsStore {
        var writeDurablyScript: ((GeneralPrefsWrite) -> Boolean?)? = null

        override fun getString(key: String): String? = backing.getString(key)

        override fun putString(key: String, value: String?) = backing.putString(key, value)

        override fun getLong(key: String, defaultValue: Long): Long = backing.getLong(key, defaultValue)

        override fun putLong(key: String, value: Long) = backing.putLong(key, value)

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            backing.getBoolean(key, defaultValue)

        override fun putBoolean(key: String, value: Boolean) = backing.putBoolean(key, value)

        override fun putBooleanDurable(key: String, value: Boolean): Boolean =
            backing.putBooleanDurable(key, value)

        override fun removeKeys(vararg keys: String) = backing.removeKeys(*keys)

        override fun writeDurably(write: GeneralPrefsWrite): Boolean {
            writeDurablyScript?.invoke(write)?.let { return it }
            return backing.writeDurably(write)
        }
    }

    private class VolatileBatchSecretStore(
        override val strings: AppStrings
    ) : SecretStore {
        private val lock = Any()
        private val values = LinkedHashMap<String, String>()
        private val longs = LinkedHashMap<String, Long>()

        override val isHardwareBackedPersistent: Boolean = true
        override val supportsAtomicBatchWrites: Boolean = true

        fun seedString(key: String, value: String?) = synchronized(lock) {
            if (value == null) values.remove(key) else values[key] = value
        }

        fun seedLong(key: String, value: Long) = synchronized(lock) {
            longs[key] = value
        }

        fun peekString(key: String): String? = synchronized(lock) { values[key] }

        override fun getString(key: String): String? = synchronized(lock) { values[key] }

        override fun putString(key: String, value: String?) {
            synchronized(lock) {
                if (value == null) values.remove(key) else values[key] = value
            }
        }

        override fun getLong(key: String, defaultValue: Long): Long = synchronized(lock) {
            longs[key] ?: defaultValue
        }

        override fun putLong(key: String, value: Long) = synchronized(lock) {
            longs[key] = value
        }

        override fun removeKeys(vararg keys: String) = synchronized(lock) {
            keys.forEach {
                values.remove(it)
                longs.remove(it)
            }
        }

        override fun clearAll() = synchronized(lock) {
            values.clear()
            longs.clear()
        }

        override fun writeBatch(batch: SecretWriteBatch): SecretBatchCommitOutcome = synchronized(lock) {
            batch.mutations.forEach { mutation ->
                when (mutation) {
                    is SecretMutation.PutString -> {
                        val value = mutation.value
                        if (value == null) values.remove(mutation.key) else values[mutation.key] = value
                    }
                    is SecretMutation.PutLong -> {
                        val value = mutation.value
                        if (value == null) longs.remove(mutation.key) else longs[mutation.key] = value
                    }
                    is SecretMutation.Remove -> {
                        values.remove(mutation.key)
                        longs.remove(mutation.key)
                    }
                }
            }
            SecretBatchCommitOutcome.APPLIED_VOLATILE_ONLY
        }
    }

    private class AeadFailingBatchSecretStore(
        override val strings: AppStrings
    ) : SecretStore {
        private val lock = Any()
        private val values = LinkedHashMap<String, String>()
        private val longs = LinkedHashMap<String, Long>()

        override val isHardwareBackedPersistent: Boolean = true
        override val supportsAtomicBatchWrites: Boolean = true

        fun seedString(key: String, value: String?) = synchronized(lock) {
            if (value == null) values.remove(key) else values[key] = value
        }

        fun seedLong(key: String, value: Long) = synchronized(lock) {
            longs[key] = value
        }

        fun peekString(key: String): String? = synchronized(lock) { values[key] }

        override fun getString(key: String): String? = synchronized(lock) { values[key] }

        override fun putString(key: String, value: String?) {
            synchronized(lock) {
                if (value == null) values.remove(key) else values[key] = value
            }
        }

        override fun getLong(key: String, defaultValue: Long): Long = synchronized(lock) {
            longs[key] ?: defaultValue
        }

        override fun putLong(key: String, value: Long) = synchronized(lock) {
            longs[key] = value
        }

        override fun removeKeys(vararg keys: String) = synchronized(lock) {
            keys.forEach {
                values.remove(it)
                longs.remove(it)
            }
        }

        override fun clearAll() = synchronized(lock) {
            values.clear()
            longs.clear()
        }

        override fun writeBatch(batch: SecretWriteBatch): SecretBatchCommitOutcome {
            throw AEADBadTagException("simulated corrupt secret container")
        }
    }
}
