package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.ContainerDestruction
import io.github.lionelsy.zoteroreader.data.prefs.CredentialResilienceBridge
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.ParkedDiscardResult
import io.github.lionelsy.zoteroreader.data.prefs.PendingContainerWipe
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.ResilientSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.TestGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.persistentPrefs
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchPolicy
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import javax.crypto.AEADBadTagException

/**
 * Behaviour of [ConfigBackupManager.apply] when the credential store cannot persist every write:
 * a memory-only or unhealthy store is refused before any read or write, every checkpoint and rollback
 * restores the snapshot's old credentials and identity, a downgraded store clears the touched
 * credentials from memory without resurrecting the snapshot, and a rollback that cannot reach disk
 * leaves a durable wipe record for the next launch.
 */
class ConfigBackupCredentialGateTest {

    private val strings = ResourceFileAppStrings()

    private fun lostText(): String =
        CredentialResilienceBridge.resourceString(strings, "settings_backup_import_storage_lost")

    private fun applyOutcome(prefs: AppPreferences, payload: ConfigBackupPayload): Throwable? =
        runCatching { ConfigBackupManager.apply(prefs, payload, strings) }.exceptionOrNull()

    private fun devicePrefsWithOldState(): AppPreferences =
        AppPreferences.createForTesting(strings = strings).apply {
            zoteroApiKey = OldAccountState.API_KEY
            zoteroUserId = OldAccountState.USER_ID
            zoteroUsername = OldAccountState.USERNAME
            zoteroReadOnlyVerified = false
            oneDriveClientId = OldAccountState.CLIENT_ID
            oneDriveBasePath = OldAccountState.BASE_PATH
            oneDriveAccessToken = OldAccountState.ACCESS_TOKEN
            oneDriveTokenExpiresAt = OldAccountState.EXPIRES_AT
            oneDriveRefreshToken = OldAccountState.REFRESH_TOKEN
            oneDriveAccountEmail = OldAccountState.EMAIL
            oneDriveAccountDisplayName = OldAccountState.DISPLAY_NAME
            oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY
            showAutoTags = false
        }

    private fun assertOldOneDriveTuple(
        prefs: AppPreferences,
        accessToken: String?,
        expiresAt: Long,
        refreshToken: String?,
        email: String?,
        displayName: String?
    ) {
        assertEquals(
            "the live OneDrive session must stay as it was",
            listOf<Any?>(accessToken, expiresAt, refreshToken, email, displayName),
            listOf<Any?>(
                prefs.oneDriveAccessToken,
                prefs.oneDriveTokenExpiresAt,
                prefs.oneDriveRefreshToken,
                prefs.oneDriveAccountEmail,
                prefs.oneDriveAccountDisplayName
            )
        )
    }

    @Test
    fun apply_onInMemoryStore_isRejectedBeforeAnyWrite() {
        val prefs = devicePrefsWithOldState()
        val before = payloadState(prefs)

        val e = applyOutcome(prefs, fullBackup())

        assertNotNull("apply on a memory-only store must be rejected, not return a report: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the rejection must use the storage-lost text", lostText(), error.message)
        assertEquals("CP0 must reject before any field changes", before, payloadState(prefs))
    }

    @Test
    fun apply_onInMemoryStore_withPreferencesOnlyBackup_isAlsoRejected() {
        val prefs = AppPreferences.createForTesting(strings = strings)
        prefs.showAutoTags = false
        val payload = ConfigBackupPayload(
            preferences = PreferencesConfigBackup(cacheLimitBytes = 123_456_789L, showAutoTags = true)
        )

        val e = applyOutcome(prefs, payload)

        assertNotNull("even a pure-preferences backup must be rejected on a memory-only store: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the rejection must use the storage-lost text", lostText(), error.message)
        assertFalse("a rejected backup must not change showAutoTags", prefs.showAutoTags)
        assertEquals(
            "a rejected backup must not change the cache limit",
            AppPreferences.DEFAULT_CACHE_LIMIT_BYTES,
            prefs.cacheLimitBytes
        )
    }

    @Test
    fun apply_onHealthyPersistentStore_appliesEverything_andAllWritesArePersisted() {
        val f = OldStateFixture(strings)

        val report = ConfigBackupManager.apply(f.prefs, fullBackup(), strings)

        assertTrue(report.restoredZotero)
        assertTrue(report.restoredOneDrive)
        assertTrue(report.restoredPreferences)
        assertEquals("KEY_BOB", f.prefs.zoteroApiKey)
        assertEquals("222", f.prefs.zoteroUserId)
        assertEquals("bob", f.prefs.zoteroUsername)
        assertTrue(f.prefs.zoteroReadOnlyVerified)
        assertEquals("backup-client", f.prefs.oneDriveClientId)
        assertEquals("New/storage", f.prefs.oneDriveBasePath)
        assertNull(f.prefs.oneDriveAccessToken)
        assertEquals(0L, f.prefs.oneDriveTokenExpiresAt)
        assertEquals("backup-refresh", f.prefs.oneDriveRefreshToken)
        assertEquals("bob@example.com", f.prefs.oneDriveAccountEmail)
        assertEquals("Bob", f.prefs.oneDriveAccountDisplayName)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, f.prefs.oneDriveScopeStatus)
        assertTrue(f.prefs.showAutoTags)
        assertTrue(
            "every credential write of the healthy import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
        assertTrue(
            "a healthy persistent store must remain persistable after the import",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertTrue(
            "the credential snapshot of a healthy store must be complete",
            CredentialResilienceBridge.snapshotComplete(
                CredentialResilienceBridge.readImportCredentialSnapshot(f.prefs)
            )
        )
    }

    @Test
    fun apply_whenTransientReadErrorIsAlreadySet_blocksAtCp0WithoutReadingOrWriting() {
        val f = OldStateFixture(strings)
        val before = payloadState(f.prefs)
        f.fake.getFailure = { IOException("read busy") }
        assertNull(
            "a transient read failure yields no value",
            f.prefs.zoteroApiKey
        )
        f.fake.clearLogs()

        val e = applyOutcome(f.prefs, fullBackup())

        assertNotNull("CP0 must reject an import while a transient read error is set: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the rejection must use the storage-lost text", lostText(), error.message)
        assertTrue(
            "CP0 must run before the snapshot read: no delegate read may happen, got keys=${f.fake.getStringCalls}",
            f.fake.getStringCalls.isEmpty()
        )
        assertTrue(
            "CP0 must run before any delegate write, got keys=${f.fake.putStringCalls.map { it.first }}",
            f.fake.putStringCalls.isEmpty() && f.fake.putLongCalls.isEmpty()
        )
        assertTrue(
            "CP0 must reject before any preference write, got ${f.general.writeLog}",
            f.general.writeLog.isEmpty()
        )
        assertFalse(
            "a pending transient read error must block canPersistCredentials",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertTrue(
            "a transient read error with nothing parked leaves all writes persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
        f.fake.getFailure = null
        assertEquals("state must be untouched", before, payloadState(f.prefs))
    }

    @Test
    fun apply_whenSnapshotReadIsTransientAtStart_abortsWithZeroWrites() {
        val f = OldStateFixture(strings)
        val before = payloadState(f.prefs)
        f.fake.getFailure = { key ->
            if (key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL) IOException("read busy") else null
        }
        f.fake.clearLogs()

        val e = applyOutcome(f.prefs, fullBackup())

        assertNotNull("an incomplete start snapshot must abort the import: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the rejection must use the storage-lost text", lostText(), error.message)
        assertTrue(
            "no delegate string write may happen after an incomplete snapshot, got keys=${f.fake.putStringCalls.map { it.first }}",
            f.fake.putStringCalls.isEmpty()
        )
        assertTrue(
            "no delegate long write may happen after an incomplete snapshot, got keys=${f.fake.putLongCalls.map { it.first }}",
            f.fake.putLongCalls.isEmpty()
        )
        assertTrue(
            "no preference write may happen after an incomplete snapshot, got ${f.general.writeLog}",
            f.general.writeLog.isEmpty()
        )
        f.fake.getFailure = null
        assertEquals("state must be untouched", before, payloadState(f.prefs))
    }

    @Test
    fun apply_whenNewZoteroKeyWriteIsTransientlyParked_rollsBackWithoutDeletingOldKeyOrWritingNewIdentity() {
        val f = OldStateFixture(strings)
        f.fake.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ZOTERO_API_KEY && value == "KEY_BOB") {
                IOException("write busy")
            } else {
                null
            }
        }

        val e = applyOutcome(f.prefs, fullBackup())

        assertNotNull("a parked new Zotero Key must fail the import: $e", e)
        val error = e!!
        assertTrue(
            "the failure must be a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the failure must use the storage-lost text", lostText(), error.message)
        assertEquals("the old Zotero Key must stay on disk", OldAccountState.API_KEY, f.prefs.zoteroApiKey)
        assertEquals("the old user id must be restored", OldAccountState.USER_ID, f.prefs.zoteroUserId)
        assertEquals("the old username must be restored", OldAccountState.USERNAME, f.prefs.zoteroUsername)
        assertFalse("read-only must be restored to the old value", f.prefs.zoteroReadOnlyVerified)
        assertTrue(
            "the rollback must never write a blind null over the old Key, got keys=${f.fake.putStringCalls.map { it.first }}",
            f.fake.putStringCalls.none {
                it.first == AppPreferences.SECRET_ZOTERO_API_KEY && it.second == null
            }
        )
        assertTrue(
            "CP-Z1 must stop the import before any new identity is written, got ${f.general.writeLog}",
            f.general.stringWrites.none { it.second == "bob" || it.second == "222" }
        )
        assertEquals(
            "the user id must be the last identity field written before apply marker restore",
            "putString:zotero_user_id=111",
            f.general.writeLog.dropLast(1).last()
        )
        assertEquals(
            "the durable apply marker must be restored only after the identity",
            "removeKeys:${AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING}",
            f.general.writeLog.last()
        )
        assertOldOneDriveTuple(
            f.prefs,
            OldAccountState.ACCESS_TOKEN,
            OldAccountState.EXPIRES_AT,
            OldAccountState.REFRESH_TOKEN,
            OldAccountState.EMAIL,
            OldAccountState.DISPLAY_NAME
        )
        f.fake.writeFailure = null
        assertEquals(
            "after the transient failure clears, the old Key must still be readable",
            OldAccountState.API_KEY,
            f.prefs.zoteroApiKey
        )
        assertTrue(
            "all credential writes must be persisted after the rollback",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
    }

    @Test
    fun apply_whenOneDriveAccessTokenNullIsParked_keepsOldTokenAndRestoresSession() {
        val f = OldStateFixture(strings)
        f.fake.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN && value == null) {
                IOException("write busy")
            } else {
                null
            }
        }

        val e = applyOutcome(f.prefs, fullBackup())

        assertNotNull("a parked access-token clear must fail the import: $e", e)
        val error = e!!
        assertTrue(
            "the failure must be a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the failure must use the storage-lost text", lostText(), error.message)
        val accessNullWrites = f.fake.putStringCalls.count {
            it.first == AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN && it.second == null
        }
        assertEquals(
            "a transient replay tries twice per call (first attempt + immediate retry): once in the setter and once in its snapshot; the rollback must discard the parked clear instead of writing the delegate again",
            4,
            accessNullWrites
        )
        assertTrue(
            "the parked access-token clear must be discarded, not restored through the delegate",
            f.fake.putStringCalls.none {
                it.first == AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN && it.second == "device-access"
            }
        )
        assertEquals(
            "the old access token must still be readable",
            OldAccountState.ACCESS_TOKEN,
            f.prefs.oneDriveAccessToken
        )
        assertEquals(
            "every old credential and general field must be restored",
            listOf<Any?>(
                OldAccountState.API_KEY,
                OldAccountState.USER_ID,
                OldAccountState.USERNAME,
                false,
                OldAccountState.EXPIRES_AT,
                OldAccountState.REFRESH_TOKEN,
                OldAccountState.EMAIL,
                OldAccountState.DISPLAY_NAME,
                OldAccountState.CLIENT_ID,
                OldAccountState.BASE_PATH,
                OneDriveScopeStatus.VERIFIED_READ_ONLY
            ),
            listOf<Any?>(
                f.prefs.zoteroApiKey,
                f.prefs.zoteroUserId,
                f.prefs.zoteroUsername,
                f.prefs.zoteroReadOnlyVerified,
                f.prefs.oneDriveTokenExpiresAt,
                f.prefs.oneDriveRefreshToken,
                f.prefs.oneDriveAccountEmail,
                f.prefs.oneDriveAccountDisplayName,
                f.prefs.oneDriveClientId,
                f.prefs.oneDriveBasePath,
                f.prefs.oneDriveScopeStatus
            )
        )
        f.fake.writeFailure = null
        assertEquals(
            "after the failure clears, the old access token must still be on disk",
            OldAccountState.ACCESS_TOKEN,
            f.prefs.oneDriveAccessToken
        )
        assertTrue(
            "all credential writes must be persisted after the rollback",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
    }

    @Test
    fun apply_whenEachOneDriveCredentialWriteIsParked_rollsBackPerKeyAndRestoresOldSession() {
        val targets = listOf(
            AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN to "accessToken",
            AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT to "expiresAt",
            AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN to "refreshToken",
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL to "email",
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME to "displayName"
        )
        for ((target, label) in targets) {
            val f = OldStateFixture(strings)
            when (target) {
                AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN -> {
                    f.fake.writeFailure = { key, value ->
                        if (key == target && value == null) IOException("write busy") else null
                    }
                }
                AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT -> {
                    f.fake.longWriteFailure = { key, value ->
                        if (key == target && value == 0L) IOException("write busy") else null
                    }
                }
                AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN -> {
                    f.fake.writeFailure = { key, value ->
                        if (key == target && value == "backup-refresh") IOException("write busy") else null
                    }
                }
                AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL -> {
                    f.fake.writeFailure = { key, value ->
                        if (key == target && value == "bob@example.com") IOException("write busy") else null
                    }
                }
                AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME -> {
                    f.fake.writeFailure = { key, value ->
                        if (key == target && value == "Bob") IOException("write busy") else null
                    }
                }
            }

            val e = applyOutcome(f.prefs, fullBackup())

            assertNotNull("[$label] a parked OneDrive credential write must fail the import: $e", e)
            val error = e!!
            assertTrue(
                "[$label] the failure must be a storage-lost exception, got ${error.javaClass.name}",
                CredentialResilienceBridge.isStorageLost(error)
            )
            assertEquals("[$label] the failure must use the storage-lost text", lostText(), error.message)

            val later = targets.dropWhile { it.first != target }.drop(1).map { it.first }.toSet()
            assertTrue(
                "[$label] expiresAt must not be attempted when a later key parks",
                AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT !in later ||
                    f.fake.putLongCalls.none {
                        it.first == AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT && it.second == 0L
                    }
            )
            assertTrue(
                "[$label] refreshToken must not be attempted when a later key parks",
                AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN !in later ||
                    f.fake.putStringCalls.none {
                        it.first == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && it.second == "backup-refresh"
                    }
            )
            assertTrue(
                "[$label] the email must not be attempted when a later key parks",
                AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL !in later ||
                    f.fake.putStringCalls.none {
                        it.first == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL && it.second == "bob@example.com"
                    }
            )
            assertTrue(
                "[$label] the display name must not be attempted when a later key parks",
                AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME !in later ||
                    f.fake.putStringCalls.none {
                        it.first == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME && it.second == "Bob"
                    }
            )

            when (target) {
                AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN -> assertTrue(
                    "[$label] the parked clear must be discarded, not restored through the delegate",
                    f.fake.putStringCalls.none {
                        it.first == target && it.second == "device-access"
                    }
                )
                AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT -> assertTrue(
                    "[$label] the parked long write must be discarded, not restored through the delegate",
                    f.fake.putLongCalls.none { it.first == target && it.second == 777L }
                )
                AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN -> assertTrue(
                    "[$label] the parked refresh write must be discarded, not restored through the delegate",
                    f.fake.putStringCalls.none {
                        it.first == target && it.second == "device-refresh"
                    }
                )
                AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL -> assertTrue(
                    "[$label] the parked email write must be discarded, not restored through the delegate",
                    f.fake.putStringCalls.none {
                        it.first == target && it.second == "alice@example.com"
                    }
                )
                AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME -> assertTrue(
                    "[$label] the parked display-name write must be discarded, not restored through the delegate",
                    f.fake.putStringCalls.none { it.first == target && it.second == "Alice" }
                )
            }

            assertTrue(
                "[$label] the rollback must leave every credential write persisted before the failure clears",
                CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
            )
            assertTrue(
                "[$label] the rollback must complete without suppressed failures, got ${error.suppressed.map { it.javaClass.simpleName }}",
                error.suppressed.isEmpty()
            )
            val targetWrites = when (target) {
                AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN ->
                    f.fake.putStringCalls.count { it.first == target && it.second == null }
                AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT ->
                    f.fake.putLongCalls.count { it.first == target && it.second == 0L }
                AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN ->
                    f.fake.putStringCalls.count { it.first == target && it.second == "backup-refresh" }
                AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL ->
                    f.fake.putStringCalls.count { it.first == target && it.second == "bob@example.com" }
                AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME ->
                    f.fake.putStringCalls.count { it.first == target && it.second == "Bob" }
                else -> error("unexpected target $target")
            }
            assertEquals(
                "[$label] the forward gate must stop the import at the target write: only the setter's two attempts and its snapshot's two",
                4,
                targetWrites
            )

            f.fake.writeFailure = null
            f.fake.longWriteFailure = null
            assertEquals(
                "[$label] after the failure clears, every field must be back to the old state",
                listOf<Any?>(
                    OldAccountState.API_KEY,
                    OldAccountState.USER_ID,
                    OldAccountState.USERNAME,
                    false,
                    OldAccountState.ACCESS_TOKEN,
                    OldAccountState.EXPIRES_AT,
                    OldAccountState.REFRESH_TOKEN,
                    OldAccountState.EMAIL,
                    OldAccountState.DISPLAY_NAME,
                    OldAccountState.CLIENT_ID,
                    OldAccountState.BASE_PATH,
                    OneDriveScopeStatus.VERIFIED_READ_ONLY
                ),
                listOf<Any?>(
                    f.prefs.zoteroApiKey,
                    f.prefs.zoteroUserId,
                    f.prefs.zoteroUsername,
                    f.prefs.zoteroReadOnlyVerified,
                    f.prefs.oneDriveAccessToken,
                    f.prefs.oneDriveTokenExpiresAt,
                    f.prefs.oneDriveRefreshToken,
                    f.prefs.oneDriveAccountEmail,
                    f.prefs.oneDriveAccountDisplayName,
                    f.prefs.oneDriveClientId,
                    f.prefs.oneDriveBasePath,
                    f.prefs.oneDriveScopeStatus
                )
            )
            assertTrue(
                "[$label] all credential writes must be persisted after the failure clears",
                CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
            )
        }
    }

    @Test
    fun apply_whenStorageDegradesDuringOneDriveEmailWrite_clearsTouchedCredentialsAndRestoresOldIdentity() {
        val f = OldStateFixture(strings)
        f.fake.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL && value == "bob@example.com") {
                AEADBadTagException("bad tag")
            } else {
                null
            }
        }

        val e = applyOutcome(f.prefs, fullBackup())

        assertNotNull("a confirmed-corrupt credential write must fail the import: $e", e)
        val error = e!!
        assertTrue(
            "the failure must be a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the failure must use the storage-lost text", lostText(), error.message)
        assertNull("the degraded memory must not keep the Zotero Key", f.prefs.zoteroApiKey)
        assertNull(f.prefs.oneDriveAccessToken)
        assertNull(f.prefs.oneDriveRefreshToken)
        assertNull(f.prefs.oneDriveAccountEmail)
        assertNull(f.prefs.oneDriveAccountDisplayName)
        assertEquals(0L, f.prefs.oneDriveTokenExpiresAt)
        assertEquals(
            "the old user id must be restored from the snapshot, not cleared",
            OldAccountState.USER_ID,
            f.prefs.zoteroUserId
        )
        assertEquals(
            "the old username must be restored from the snapshot, not cleared",
            OldAccountState.USERNAME,
            f.prefs.zoteroUsername
        )
        assertFalse("read-only must be restored from the snapshot", f.prefs.zoteroReadOnlyVerified)
        assertEquals(
            "the user id must be the last identity field written",
            "putString:zotero_user_id=111",
            f.general.writeLog.last()
        )
        assertEquals(OldAccountState.CLIENT_ID, f.prefs.oneDriveClientId)
        assertEquals(OldAccountState.BASE_PATH, f.prefs.oneDriveBasePath)
        assertEquals(
            "a degraded rollback must leave the touched scope at UNVERIFIED",
            OneDriveScopeStatus.UNVERIFIED,
            f.prefs.oneDriveScopeStatus
        )
        assertFalse("an untouched preference must keep its old value", f.prefs.showAutoTags)

        f.fake.writeFailure = null
        assertNull("after the failure clears the degraded store must still return null for the Zotero Key", f.prefs.zoteroApiKey)
        assertNull("after the failure clears the degraded store must still return null for the email", f.prefs.oneDriveAccountEmail)
        assertNull("after the failure clears the degraded store must still return null for the refresh token", f.prefs.oneDriveRefreshToken)
        assertEquals(0L, f.prefs.oneDriveTokenExpiresAt)
        assertFalse(
            "the store must remain unpublishable after a runtime downgrade",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertFalse(
            "a downgraded store has not persisted its writes",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
        assertEquals(
            "MEMORY_ONLY",
            CredentialResilienceBridge.credentialWriteState(f.prefs, AppPreferences.SECRET_ZOTERO_API_KEY)
        )
    }

    @Test
    fun apply_whenStorageDegradesDuringZoteroKeyWrite_clearsMemoryAndNeverRestoresOldKey() {
        val f = OldStateFixture(strings)
        f.fake.writeFailure = { key, _ ->
            if (key == AppPreferences.SECRET_ZOTERO_API_KEY) AEADBadTagException("bad tag") else null
        }

        val e = applyOutcome(f.prefs, fullBackup())

        assertNotNull("a confirmed-corrupt Zotero Key write must fail the import: $e", e)
        val error = e!!
        assertTrue(
            "the failure must be a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the failure must use the storage-lost text", lostText(), error.message)
        assertNull("the degraded memory must not keep either the old or the new Zotero Key", f.prefs.zoteroApiKey)
        assertEquals("the old user id must be restored from the snapshot", OldAccountState.USER_ID, f.prefs.zoteroUserId)
        assertEquals("the old username must be restored from the snapshot", OldAccountState.USERNAME, f.prefs.zoteroUsername)
        assertFalse(f.prefs.zoteroReadOnlyVerified)
        assertEquals(
            "the user id must be the last identity field written",
            "putString:zotero_user_id=111",
            f.general.writeLog.last()
        )
        assertNull(f.prefs.oneDriveAccessToken)
        assertNull(f.prefs.oneDriveRefreshToken)
        assertNull(f.prefs.oneDriveAccountEmail)
        assertNull(f.prefs.oneDriveAccountDisplayName)
        assertEquals(0L, f.prefs.oneDriveTokenExpiresAt)

        f.fake.writeFailure = null
        assertNull("after the failure clears the degraded store must not resurrect the old Zotero Key", f.prefs.zoteroApiKey)
        assertFalse(
            "the store must remain unpublishable after a runtime downgrade",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertFalse(
            "a downgraded store has not persisted its writes",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
        assertEquals(
            "MEMORY_ONLY",
            CredentialResilienceBridge.credentialWriteState(f.prefs, AppPreferences.SECRET_ZOTERO_API_KEY)
        )
    }

    @Test
    fun apply_whenWritingNewUserIdFails_restoresOldIdentityAndRethrowsOriginal() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        val general = TestGeneralPrefsStore(base = base, failOnPutStringValues = setOf("222"))
        val prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()
        val payload = ConfigBackupPayload(zotero = bobZoteroBackup())

        val e = applyOutcome(prefs, payload)

        assertNotNull("writing the new user id must fail: $e", e)
        val error = e!!
        assertTrue("the original failure must be an IllegalStateException, got ${error.javaClass.name}", error is IllegalStateException)
        assertTrue(
            "the original failure message must name the rejected value, got ${error.message}",
            error.message?.contains("222") == true
        )
        assertEquals("the old Zotero Key must be restored", OldAccountState.API_KEY, prefs.zoteroApiKey)
        assertEquals("the old user id must be restored", OldAccountState.USER_ID, prefs.zoteroUserId)
        assertEquals("the old username must be restored", OldAccountState.USERNAME, prefs.zoteroUsername)
        assertFalse("read-only must be restored", prefs.zoteroReadOnlyVerified)
        assertTrue(
            "an untouched preference must not be rolled back, got ${general.writeLog}",
            general.writeLog.none {
                it.contains("onedrive_client_id") || it.contains("show_auto_tags") || it.contains("pdf_")
            }
        )
        assertFalse("the original failure must not be mapped to storage lost", CredentialResilienceBridge.isStorageLost(error))
        assertTrue(
            "all credential writes must be persisted after the rollback",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
    }

    @Test
    fun apply_whenRollbackRestoreFails_keepsOriginalFailureAndSuppressesRollbackError() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        val general = TestGeneralPrefsStore(base = base, failOnPutStringValues = setOf("222", "alice"))
        val prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()
        val payload = ConfigBackupPayload(zotero = bobZoteroBackup())

        val e = applyOutcome(prefs, payload)

        assertNotNull("writing the new user id must fail: $e", e)
        val error = e!!
        assertTrue("the original failure must be an IllegalStateException, got ${error.javaClass.name}", error is IllegalStateException)
        val thrown = error as IllegalStateException
        assertTrue(
            "the original failure message must name the rejected value, got ${thrown.message}",
            thrown.message?.contains("222") == true
        )
        assertTrue(
            "the failed username restore must be suppressed, got ${thrown.suppressed.map { it.javaClass.simpleName + ": " + it.message }}",
            thrown.suppressed.any { it.message?.contains("alice") == true }
        )
        assertEquals("the Zotero Key restore must succeed", OldAccountState.API_KEY, prefs.zoteroApiKey)
        assertEquals("the user id restore must succeed", OldAccountState.USER_ID, prefs.zoteroUserId)
        assertEquals(
            "the username restore failed, so the forward value stays",
            "bob",
            prefs.zoteroUsername
        )
        assertFalse("read-only must be restored", prefs.zoteroReadOnlyVerified)
        assertFalse("the original failure must not be mapped to storage lost", CredentialResilienceBridge.isStorageLost(thrown))
        assertTrue(
            "the credential write must be persisted even though the username restore failed",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
    }

    @Test
    fun apply_whenStorageDegradesDuringPreferences_rollsBackAtCpFinal() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        var triggered = false
        lateinit var prefs: AppPreferences
        val general = TestGeneralPrefsStore(
            base = base,
            afterPutBoolean = { key, value ->
                if (key == AppPreferences.KEY_SHOW_AUTO_TAGS && value && !triggered) {
                    triggered = true
                    fake.writeFailure = { _, _ -> AEADBadTagException("bad") }
                    runCatching { prefs.oneDrivePkceCodeVerifier = "degrade-at-cp-final" }
                }
            }
        )
        prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()
        val payload = ConfigBackupPayload(
            zotero = bobZoteroBackup(),
            preferences = PreferencesConfigBackup(showAutoTags = true)
        )

        val e = applyOutcome(prefs, payload)

        assertNotNull("a runtime downgrade during the preference write must not let the import succeed: $e", e)
        val error = e!!
        assertTrue(
            "CP-Final must report a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the failure must use the storage-lost text", lostText(), error.message)
        assertFalse("the touched showAutoTags preference must be rolled back", prefs.showAutoTags)
        assertNull("the touched Zotero Key must be cleared from the degraded memory", prefs.zoteroApiKey)
        assertEquals(OldAccountState.USER_ID, prefs.zoteroUserId)
        assertEquals(OldAccountState.USERNAME, prefs.zoteroUsername)
        assertFalse(prefs.zoteroReadOnlyVerified)
        assertFalse(CredentialResilienceBridge.canPersistCredentials(prefs))
        assertFalse(CredentialResilienceBridge.allCredentialWritesPersisted(prefs))
    }

    @Test
    fun apply_whenReadsTurnTransientAfterKeyPersists_completesWithoutStorageLost() {
        val f = OldStateFixture(strings)
        f.fake.afterPutString = { key, value ->
            if (key == AppPreferences.SECRET_ZOTERO_API_KEY && value == "KEY_BOB") {
                f.fake.getFailure = { failingKey ->
                    if (failingKey == AppPreferences.SECRET_ZOTERO_API_KEY) IOException("read busy") else null
                }
            }
        }
        val payload = fullBackup(zotero = sameAccountZotero())

        val report = ConfigBackupManager.apply(f.prefs, payload, strings)

        assertTrue(report.restoredZotero)
        assertTrue(report.restoredOneDrive)
        assertTrue(report.restoredPreferences)
        assertEquals("the Key write must have reached the delegate", "KEY_BOB", f.fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertEquals(OldAccountState.USER_ID, f.prefs.zoteroUserId)
        assertEquals(OldAccountState.USERNAME, f.prefs.zoteroUsername)
        assertTrue(f.prefs.zoteroReadOnlyVerified)
        assertEquals("backup-client", f.prefs.oneDriveClientId)
        assertEquals("New/storage", f.prefs.oneDriveBasePath)
        assertTrue(f.prefs.showAutoTags)
        assertFalse(
            "a transient read error left behind by the write blocks the write-time predicate",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertTrue(
            "the post-write predicate ignores the transient read because every write reached disk",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
        f.fake.getFailure = null
        assertEquals("backup-refresh", f.prefs.oneDriveRefreshToken)
        assertEquals("KEY_BOB", f.prefs.zoteroApiKey)
        assertTrue(
            "after a successful read clears the transient error, the write predicates recover",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
    }

    @Test
    fun apply_signedOutBackupOnHealthyLiveSession_writesNothing() {
        val f = OldStateFixture(strings)
        val payload = ConfigBackupPayload(
            oneDrive = OneDriveConfigBackup(
                clientId = "backup-client",
                basePath = "New/storage",
                refreshToken = null
            )
        )

        val report = ConfigBackupManager.apply(f.prefs, payload, strings)

        assertFalse(report.restoredZotero)
        assertFalse("a signed-out backup does not restore OneDrive", report.restoredOneDrive)
        assertFalse(report.restoredPreferences)
        assertEquals(OldAccountState.REFRESH_TOKEN, f.prefs.oneDriveRefreshToken)
        assertEquals(OldAccountState.CLIENT_ID, f.prefs.oneDriveClientId)
        assertEquals(OldAccountState.BASE_PATH, f.prefs.oneDriveBasePath)
        assertTrue(
            "the live session must remain persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
    }

    @Test
    fun apply_signedOutBackup_whenPreferencesWriteFails_restoresClientIdAndBasePath() {
        val base = InMemoryGeneralPrefsStore()
        base.putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, OldAccountState.CLIENT_ID)
        base.putString(AppPreferences.KEY_ONEDRIVE_BASE_PATH, OldAccountState.BASE_PATH)
        base.putBoolean(AppPreferences.KEY_SHOW_AUTO_TAGS, false)
        val general = TestGeneralPrefsStore(base = base, failOnPutBooleanValues = setOf(true))
        val fake = PersistentFakeSecretStore(strings)
        val prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()
        val payload = ConfigBackupPayload(
            oneDrive = OneDriveConfigBackup(
                clientId = "backup-client",
                basePath = "New/storage",
                refreshToken = null
            ),
            preferences = PreferencesConfigBackup(showAutoTags = true)
        )

        val e = applyOutcome(prefs, payload)

        assertNotNull("the rejected preference write must fail the import: $e", e)
        val error = e!!
        assertTrue("the original failure must be an IllegalStateException, got ${error.javaClass.name}", error is IllegalStateException)
        val message = error.message.orEmpty()
        assertTrue(
            "the failure message must say the value was refused, got $message",
            message.lowercase().contains("refusing") && message.contains("true")
        )
        assertEquals(
            "the signed-out branch's client id must be rolled back",
            OldAccountState.CLIENT_ID,
            prefs.oneDriveClientId
        )
        assertEquals(
            "the signed-out branch's base path must be rolled back",
            OldAccountState.BASE_PATH,
            prefs.oneDriveBasePath
        )
        assertFalse("the failed showAutoTags write must not be applied", prefs.showAutoTags)
        assertTrue(
            "all credential writes must be persisted after the rollback",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
    }

    @Test
    fun apply_whenStorageDegradesAfterPreferencesWrites_restoresAllPreferenceAndCredentialFields() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        base.putBoolean(AppPreferences.KEY_PDF_KEEP_SCREEN_ON, false)
        base.putBoolean(AppPreferences.KEY_PDF_SMART_FIT_ENABLED, false)
        base.putString(AppPreferences.KEY_PDF_PAPER_TINT, PdfPaperTint.SOFT_GRAY.name)
        base.putBoolean(AppPreferences.KEY_PDF_NIGHT_INVERT, false)
        base.putString(AppPreferences.KEY_PDF_LAST_LIGHT_PAPER_TINT, PdfPaperTint.SOFT_GRAY.name)
        var triggered = false
        lateinit var prefs: AppPreferences
        val general = TestGeneralPrefsStore(
            base = base,
            afterPutBoolean = { key, value ->
                if (key == AppPreferences.KEY_PDF_SMART_FIT_ENABLED && value && !triggered) {
                    triggered = true
                    fake.writeFailure = { _, _ -> AEADBadTagException("bad") }
                    runCatching { prefs.oneDrivePkceCodeVerifier = "degrade-end" }
                }
            }
        )
        prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()
        val oldCacheLimit = prefs.cacheLimitBytes
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.pdfPaperTint)
        assertFalse(prefs.pdfSmartFitEnabled)
        val payload = ConfigBackupPayload(
            zotero = bobZoteroBackup(),
            preferences = PreferencesConfigBackup(
                cacheLimitBytes = 123_456_789L,
                showAutoTags = true,
                pdfPaperTint = "NIGHT",
                pdfKeepScreenOn = true,
                pdfSmartFitEnabled = true
            )
        )

        val e = applyOutcome(prefs, payload)

        assertNotNull("a runtime downgrade after the preference writes must not let the import succeed: $e", e)
        val error = e!!
        assertTrue(
            "CP-Final must report a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the failure must use the storage-lost text", lostText(), error.message)
        assertEquals("the cache limit must be rolled back to the snapshot", oldCacheLimit, prefs.cacheLimitBytes)
        assertFalse("showAutoTags must be rolled back to the snapshot", prefs.showAutoTags)
        assertEquals("the paper tint must be rolled back to the snapshot", PdfPaperTint.SOFT_GRAY, prefs.pdfPaperTint)
        assertFalse("keep-screen-on must be rolled back to the snapshot", prefs.pdfKeepScreenOn)
        assertFalse("smart-fit must be rolled back to the snapshot", prefs.pdfSmartFitEnabled)
        assertNull("the touched Zotero Key must be cleared from the degraded memory", prefs.zoteroApiKey)
        assertEquals(OldAccountState.USER_ID, prefs.zoteroUserId)
        assertEquals(OldAccountState.USERNAME, prefs.zoteroUsername)
        assertFalse(prefs.zoteroReadOnlyVerified)
        assertFalse(CredentialResilienceBridge.canPersistCredentials(prefs))
        assertFalse(CredentialResilienceBridge.allCredentialWritesPersisted(prefs))
    }

    @Test
    fun degradedRollbackKeepsOldIdentitySoSavingAnotherAccountKeyStillNeedsSwitchConfirmation() {
        val f = OldStateFixture(strings)
        f.fake.writeFailure = { key, _ ->
            if (key == AppPreferences.SECRET_ZOTERO_API_KEY) AEADBadTagException("bad tag") else null
        }

        val e = applyOutcome(f.prefs, fullBackup())

        assertNotNull("a confirmed-corrupt Key write must fail the import: $e", e)
        val error = e!!
        assertTrue(
            "the failure must be a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the failure must use the storage-lost text", lostText(), error.message)
        assertEquals("the old user id must be restored", OldAccountState.USER_ID, f.prefs.zoteroUserId)
        assertEquals("the old username must be restored", OldAccountState.USERNAME, f.prefs.zoteroUsername)
        assertFalse("read-only must be restored", f.prefs.zoteroReadOnlyVerified)
        assertNull(f.prefs.zoteroApiKey)
        assertNull(f.prefs.oneDriveAccessToken)
        assertNull(f.prefs.oneDriveRefreshToken)
        assertNull(f.prefs.oneDriveAccountEmail)
        assertNull(f.prefs.oneDriveAccountDisplayName)
        assertEquals(0L, f.prefs.oneDriveTokenExpiresAt)
        assertNotNull(
            "saving another account's Key after a degraded rollback must still ask for the switch confirmation",
            ZoteroAccountSwitchPolicy.between(
                f.prefs.zoteroUserId,
                f.prefs.zoteroUsername,
                "222",
                "bob"
            )
        )
        assertNull(
            "saving the old account's Key must not trigger a switch",
            ZoteroAccountSwitchPolicy.between(
                f.prefs.zoteroUserId,
                f.prefs.zoteroUsername,
                OldAccountState.USER_ID,
                OldAccountState.USERNAME
            )
        )
        assertTrue(ZoteroAccountSwitchPolicy.isAccountSwitch("111", "222"))
        assertFalse(ZoteroAccountSwitchPolicy.isAccountSwitch("111", "111"))
        assertFalse(CredentialResilienceBridge.canPersistCredentials(f.prefs))
        assertFalse(CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs))
    }

    @Test
    fun rollbackRestoreWriteParkedLeavesDurableWipeRecordForNextLaunch() {
        val f = OldStateFixture(strings)
        f.fake.writeFailure = { key, value ->
            if (
                (key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL && value == "bob@example.com") ||
                (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && value == "device-refresh")
            ) {
                IOException("write busy")
            } else {
                null
            }
        }

        val e = applyOutcome(f.prefs, fullBackup())

        assertNotNull("a rollback that leaves a parked restore must fail the import: $e", e)
        val error = e!!
        assertTrue(
            "the failure must be a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the failure must use the storage-lost text", lostText(), error.message)
        assertTrue(
            "the rollback must record the pending container wipe for the next launch",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertTrue(
            "the durable wipe record must be written through the general store, got ${f.general.booleanWrites.map { it.first }}",
            f.general.booleanWrites.any {
                it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && it.second
            }
        )
        assertFalse(
            "a parked restore write means not every credential write persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
        assertEquals("the old Zotero Key must be restored", OldAccountState.API_KEY, f.prefs.zoteroApiKey)
        assertEquals(OldAccountState.USER_ID, f.prefs.zoteroUserId)
        assertEquals(OldAccountState.USERNAME, f.prefs.zoteroUsername)
        assertFalse(f.prefs.zoteroReadOnlyVerified)
        assertEquals(OldAccountState.CLIENT_ID, f.prefs.oneDriveClientId)
        assertEquals(OldAccountState.BASE_PATH, f.prefs.oneDriveBasePath)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, f.prefs.oneDriveScopeStatus)
        assertEquals(
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(
                f.prefs,
                AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN
            )
        )
        f.fake.writeFailure = null
        assertEquals(
            "after the failure clears, reading the refresh token must replay the old value",
            OldAccountState.REFRESH_TOKEN,
            f.prefs.oneDriveRefreshToken
        )
    }

    @Test
    fun parkedWriteUnremovableKeepsFailureMessageKeyFreeAndSanitized() {
        val f = OldStateFixture(strings)
        try {
            CredentialResilienceBridge.makeParkedWriteUnremovable(
                f.prefs,
                AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL
            )
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            f.fake.writeFailure = { key, value ->
                if (key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL && value == "bob@example.com") {
                    IOException("write busy")
                } else {
                    null
                }
            }

            val e = applyOutcome(f.prefs, fullBackup())
            val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()

            assertNotNull("an unremovable parked write must fail the import: $e", e)
            val error = e!!
            assertTrue(
                "the failure must be a storage-lost exception, got ${error.javaClass.name}",
                CredentialResilienceBridge.isStorageLost(error)
            )
            assertEquals("the failure must use the storage-lost text", lostText(), error.message)
            val parkedFailure = error.suppressed.firstOrNull {
                it is IllegalStateException &&
                    it.message == "config backup rollback: a credential write is still parked"
            }
            assertNotNull(
                "the rollback must suppress the fixed key-free parked-write failure, got ${error.suppressed.map { it.javaClass.simpleName + ": " + it.message }}",
                parkedFailure
            )
            assertTrue(
                "the rollback failure must be recorded under config_backup_rollback_failed with the fixed message, got $recentNonFatals",
                recentNonFatals.any {
                    it.contains("[config_backup_rollback_failed]") &&
                        it.contains("config backup rollback: a credential write is still parked")
                }
            )
            assertSecretFree("suppressed failures", error.suppressed.joinToString("\n") { it.toString() })
            assertSecretFree("the main exception", error.toString())
            assertSecretFree("SafeCrashRecorder recent non-fatals", recentNonFatals.joinToString("\n"))
            assertEquals(
                "the old Zotero Key must be restored",
                OldAccountState.API_KEY,
                f.prefs.zoteroApiKey
            )
            assertEquals(
                "the old access token must be restored",
                OldAccountState.ACCESS_TOKEN,
                f.prefs.oneDriveAccessToken
            )
            assertEquals(
                "the old expiry must be restored",
                OldAccountState.EXPIRES_AT,
                f.prefs.oneDriveTokenExpiresAt
            )
            assertEquals(
                "the old refresh token must be restored",
                OldAccountState.REFRESH_TOKEN,
                f.prefs.oneDriveRefreshToken
            )
            assertEquals(OldAccountState.USER_ID, f.prefs.zoteroUserId)
            assertEquals(OldAccountState.USERNAME, f.prefs.zoteroUsername)
            assertFalse(f.prefs.zoteroReadOnlyVerified)
            assertEquals(
                "the unremovable write must still be parked",
                "PARKED",
                CredentialResilienceBridge.credentialWriteState(
                    f.prefs,
                    AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL
                )
            )
            assertTrue(
                "the rollback must record the pending container wipe",
                CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun apply_signedOutBackupWhenLiveRefreshReadIsTransient_keepsLiveSessionFromSnapshot() {
        val f = OldStateFixture(strings)
        var refreshReads = 0
        f.fake.getFailure = { key ->
            if (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN) {
                refreshReads++
                if (refreshReads > 1) IOException("read busy") else null
            } else {
                null
            }
        }
        val payload = ConfigBackupPayload(
            oneDrive = OneDriveConfigBackup(
                clientId = "backup-client",
                basePath = "New/storage",
                refreshToken = null
            ),
            preferences = PreferencesConfigBackup(showAutoTags = true)
        )

        val report = ConfigBackupManager.apply(f.prefs, payload, strings)

        assertFalse(report.restoredZotero)
        assertFalse("a signed-out backup does not restore OneDrive", report.restoredOneDrive)
        assertTrue(report.restoredPreferences)
        assertEquals(
            "the strict snapshot must be the only read of the live refresh token",
            1,
            refreshReads
        )
        assertEquals(
            "a transient live read must not misroute a live session into the signed-out branch",
            OldAccountState.CLIENT_ID,
            f.prefs.oneDriveClientId
        )
        assertEquals(OldAccountState.BASE_PATH, f.prefs.oneDriveBasePath)
        assertTrue(f.prefs.showAutoTags)
        assertTrue(
            "the snapshot read must leave the store persistable",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertEquals(
            OldAccountState.REFRESH_TOKEN,
            f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN)
        )
        f.fake.getFailure = null
        assertEquals(OldAccountState.REFRESH_TOKEN, f.prefs.oneDriveRefreshToken)
    }

    @Test
    fun apply_whenStoreDegradesDuringRollbackIdentityRestore_clearsMemoryAndKeepsOldIdentity() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        val general = TestGeneralPrefsStore(base = base, failOnPutStringValues = setOf("222"))
        val prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()
        var keyRestoreCalls = 0
        fake.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ZOTERO_API_KEY && value == "KEY_ALICE") {
                keyRestoreCalls++
                if (keyRestoreCalls <= 4) IOException("write busy") else AEADBadTagException("bad tag")
            } else {
                null
            }
        }
        val payload = ConfigBackupPayload(zotero = bobZoteroBackup())

        val e = applyOutcome(prefs, payload)

        assertNotNull("the rejected user id write must fail the import: $e", e)
        val error = e!!
        assertTrue(
            "the late rollback downgrade must report a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the failure must use the storage-lost text", lostText(), error.message)
        assertEquals(
            "the rollback's fifth restore attempt must be the one that degrades the store",
            5,
            keyRestoreCalls
        )
        assertNull("the degraded memory must not resurrect the old Zotero Key", prefs.zoteroApiKey)
        assertEquals("the old user id must be restored", OldAccountState.USER_ID, prefs.zoteroUserId)
        assertEquals("the old username must be restored", OldAccountState.USERNAME, prefs.zoteroUsername)
        assertFalse("read-only must be restored", prefs.zoteroReadOnlyVerified)
        assertEquals(
            "the user id must be the last general field written",
            "putString:zotero_user_id=111",
            general.writeLog.last()
        )
        assertEquals(
            "MEMORY_ONLY",
            CredentialResilienceBridge.credentialWriteState(prefs, AppPreferences.SECRET_ZOTERO_API_KEY)
        )
        assertFalse(CredentialResilienceBridge.canPersistCredentials(prefs))
        assertFalse(CredentialResilienceBridge.allCredentialWritesPersisted(prefs))
        assertFalse(
            "the test double has no disk container, so the downgrade records no marker itself",
            CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
        )
        fake.writeFailure = null
        assertNull(
            "after the failure clears the degraded store must still return null",
            prefs.zoteroApiKey
        )
    }

    @Test
    fun apply_whenStoreDegradesDuringRollbackGeneralRestore_clearsMemoryAndKeepsScopeUnverified() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        var lateDegradationArmed = false
        val general = TestGeneralPrefsStore(
            base = base,
            afterPutString = { key, value ->
                if (
                    key == AppPreferences.KEY_ONEDRIVE_CLIENT_ID &&
                    value == OldAccountState.CLIENT_ID &&
                    !lateDegradationArmed
                ) {
                    lateDegradationArmed = true
                    fake.writeFailure = { failingKey, failingValue ->
                        if (
                            failingKey == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN &&
                            failingValue == OldAccountState.REFRESH_TOKEN
                        ) {
                            AEADBadTagException("bad tag")
                        } else {
                            null
                        }
                    }
                }
            }
        )
        val prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()
        var earlyRefreshRestoreCalls = 0
        fake.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL && value == "bob@example.com") {
                IOException("write busy")
            } else if (
                key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN &&
                value == OldAccountState.REFRESH_TOKEN
            ) {
                earlyRefreshRestoreCalls++
                if (earlyRefreshRestoreCalls <= 4) IOException("write busy") else AEADBadTagException("bad tag")
            } else {
                null
            }
        }
        val payload = fullBackup()

        val e = applyOutcome(prefs, payload)

        assertNotNull("the rollback that degrades while restoring general fields must fail: $e", e)
        val error = e!!
        assertTrue(
            "the late rollback downgrade must report a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the failure must use the storage-lost text", lostText(), error.message)
        assertTrue("the rollback must have reached the client-id restore", lateDegradationArmed)
        assertEquals(
            "the refresh restore must park four times and then degrade the fifth attempt in the client-id snapshot",
            5,
            fake.putStringCalls.count {
                it.first == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN &&
                    it.second == OldAccountState.REFRESH_TOKEN
            }
        )
        assertNull("the degraded memory must not keep the old Zotero Key", prefs.zoteroApiKey)
        assertNull("the degraded memory must not keep the old refresh token", prefs.oneDriveRefreshToken)
        assertNull("the degraded memory must not keep the old access token", prefs.oneDriveAccessToken)
        assertNull("the degraded memory must not keep the old email", prefs.oneDriveAccountEmail)
        assertNull("the degraded memory must not keep the old display name", prefs.oneDriveAccountDisplayName)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertEquals(OldAccountState.USER_ID, prefs.zoteroUserId)
        assertEquals(OldAccountState.USERNAME, prefs.zoteroUsername)
        assertFalse(prefs.zoteroReadOnlyVerified)
        assertEquals(OldAccountState.CLIENT_ID, prefs.oneDriveClientId)
        assertEquals(OldAccountState.BASE_PATH, prefs.oneDriveBasePath)
        assertEquals(
            "a late degraded rollback must not restore the old verified scope",
            OneDriveScopeStatus.UNVERIFIED,
            prefs.oneDriveScopeStatus
        )
        assertFalse(CredentialResilienceBridge.canPersistCredentials(prefs))
        assertFalse(CredentialResilienceBridge.allCredentialWritesPersisted(prefs))
        assertFalse(
            "the test double has no disk container, so no marker was recorded by the downgrade",
            CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
        )
    }

    @Test
    fun apply_whenRollbackWipeRecordCannotBeDurablyWritten_suppressesFixedFailureAndKeepsStoreBlocked() {
        val variants = listOf<Pair<String, (String, Boolean) -> Boolean?>>(
            "refuses" to { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && value) false else null
            },
            "throws" to { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && value) {
                    throw IllegalStateException("disk full")
                } else {
                    null
                }
            }
        )
        for ((label, durable) in variants) {
            val base = InMemoryGeneralPrefsStore()
            val fake = PersistentFakeSecretStore(strings)
            seedOldState(fake, base)
            val general = TestGeneralPrefsStore(base = base, durableBooleanResult = durable)
            val prefs = persistentPrefs(strings, fake, general)
            fake.clearLogs()
            fake.writeFailure = { key, value ->
                if (
                    (key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL &&
                        value == "bob@example.com") ||
                    (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN &&
                        value == OldAccountState.REFRESH_TOKEN)
                ) {
                    IOException("write busy")
                } else {
                    null
                }
            }
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            try {
                val e = applyOutcome(prefs, fullBackup())
                val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()

                assertNotNull("[$label] a rollback that cannot record the wipe marker must fail: $e", e)
                val error = e!!
                assertTrue(
                    "[$label] the failure must be a storage-lost exception, got ${error.javaClass.name}",
                    CredentialResilienceBridge.isStorageLost(error)
                )
                assertEquals("[$label] the failure must use the storage-lost text", lostText(), error.message)
                val recordFailure = error.suppressed.firstOrNull {
                    it is IllegalStateException &&
                        it.message ==
                        "config backup rollback: pending container wipe record was not written"
                }
                assertNotNull(
                    "[$label] the fixed key-free record failure must be suppressed, got ${error.suppressed.map { it.javaClass.simpleName + ": " + it.message }}",
                    recordFailure
                )
                assertTrue(
                    "[$label] the record failure must be recorded under config_backup_rollback_wipe_record, got $recentNonFatals",
                    recentNonFatals.any {
                        it.contains("[config_backup_rollback_wipe_record]") &&
                            it.contains("config backup rollback: pending container wipe record was not written")
                    }
                )
                assertTrue(
                    "[$label] the rollback failure must also be recorded under config_backup_rollback_failed",
                    recentNonFatals.any {
                        it.contains("[config_backup_rollback_failed]") &&
                            it.contains("config backup rollback: pending container wipe record was not written")
                    }
                )
                assertSecretFree("[$label] suppressed failures", error.suppressed.joinToString("\n") { it.toString() })
                assertSecretFree("[$label] SafeCrashRecorder recent non-fatals", recentNonFatals.joinToString("\n"))
                assertFalse(
                    "[$label] the marker must not be recorded when the durable write failed",
                    CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
                )
                assertFalse(
                    "[$label] the store must stay blocked even after the durable record failed",
                    CredentialResilienceBridge.canPersistCredentials(prefs)
                )
                fake.writeFailure = null
                assertEquals(
                    "[$label] the parked restore must still replay the old refresh token",
                    OldAccountState.REFRESH_TOKEN,
                    prefs.oneDriveRefreshToken
                )
                assertFalse(
                    "[$label] a failed durable record must not be withdrawn by a later replay",
                    CredentialResilienceBridge.canPersistCredentials(prefs)
                )
            } finally {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
            }
        }
    }

    @Test
    fun apply_whenRollbackSucceedsWithOnlyTransientReadError_keepsOriginalFailureWithoutStorageLost() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        val general = TestGeneralPrefsStore(base = base, failOnPutBooleanValues = setOf(true))
        val prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()
        fake.afterPutString = { key, value ->
            if (key == AppPreferences.SECRET_ZOTERO_API_KEY && value == "KEY_BOB") {
                fake.getFailure = { failingKey ->
                    if (failingKey == AppPreferences.SECRET_ZOTERO_API_KEY) {
                        IOException("read busy")
                    } else {
                        null
                    }
                }
            }
        }
        val payload = fullBackup(zotero = sameAccountZotero(readOnlyVerified = false))

        val e = applyOutcome(prefs, payload)

        assertNotNull("the refused preference write must fail the import: $e", e)
        val error = e!!
        assertTrue(
            "the original refusal must survive rollback, got ${error.javaClass.name}: ${error.message}",
            error is IllegalStateException && error.message?.contains("refusing to persist true") == true
        )
        assertFalse(
            "the rollback persisted every write, so a transient read must not turn the failure into storage-lost",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertTrue(
            "no rollback failure may be suppressed, got ${error.suppressed.map { it.javaClass.simpleName + ": " + it.message }}",
            error.suppressed.isEmpty()
        )
        assertTrue(
            "every write reached the disk",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertFalse(
            "the transient read error still blocks the write-time predicate",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
        fake.getFailure = null
        assertEquals(OldAccountState.API_KEY, prefs.zoteroApiKey)
        assertEquals(OldAccountState.REFRESH_TOKEN, prefs.oneDriveRefreshToken)
        assertEquals(OldAccountState.USER_ID, prefs.zoteroUserId)
        assertEquals(OldAccountState.USERNAME, prefs.zoteroUsername)
        assertFalse(prefs.zoteroReadOnlyVerified)
        assertFalse(prefs.showAutoTags)
        assertTrue(
            "after the read recovers the store is usable again",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
    }

    @Test
    fun rollbackRestoreWriteParked_replayWithdrawsWipeRecordAndAllowsReimport() {
        val f = OldStateFixture(strings)
        f.fake.writeFailure = { key, value ->
            if (
                (key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL && value == "bob@example.com") ||
                (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && value == OldAccountState.REFRESH_TOKEN)
            ) {
                IOException("write busy")
            } else {
                null
            }
        }

        val first = applyOutcome(f.prefs, fullBackup())

        assertNotNull("the rollback that leaves a parked restore must fail the import: $first", first)
        assertTrue(
            "the first failure must be storage-lost, got ${first!!.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(first)
        )
        assertTrue(
            "the rollback must record the pending wipe marker",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertFalse(
            "the recorded marker must block persistence until it is withdrawn",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertEquals(
            "the parked restore must be the old refresh token",
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(
                f.prefs,
                AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN
            )
        )

        f.fake.writeFailure = null
        assertEquals(
            "after the disk recovers, reading the refresh token must replay the old value",
            OldAccountState.REFRESH_TOKEN,
            f.prefs.oneDriveRefreshToken
        )
        assertFalse(
            "a successful replay of restored old values must withdraw the wipe marker",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertTrue(
            "the durable marker withdrawal must be written through the general store, got ${f.general.booleanWrites}",
            f.general.booleanWrites.any {
                it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !it.second
            }
        )
        assertTrue(
            "the store must be usable again after the marker was withdrawn",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertTrue(
            "every credential write must be persisted after the replay",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
        assertEquals(
            "the old identity must still be restored",
            listOf<Any?>(OldAccountState.API_KEY, OldAccountState.USER_ID, OldAccountState.USERNAME, false),
            listOf<Any?>(
                f.prefs.zoteroApiKey,
                f.prefs.zoteroUserId,
                f.prefs.zoteroUsername,
                f.prefs.zoteroReadOnlyVerified
            )
        )

        val report = ConfigBackupManager.apply(f.prefs, fullBackup(), strings)

        assertTrue("the retried import must restore Zotero", report.restoredZotero)
        assertTrue("the retried import must restore OneDrive", report.restoredOneDrive)
        assertTrue("the retried import must restore preferences", report.restoredPreferences)
        assertEquals("KEY_BOB", f.prefs.zoteroApiKey)
        assertEquals("bob@example.com", f.prefs.oneDriveAccountEmail)
        assertEquals("backup-refresh", f.prefs.oneDriveRefreshToken)
        assertFalse(
            "a successful retry must not leave the wipe marker for the next launch",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertTrue(
            "the retried import must leave the store persistable",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
    }

    @Test
    fun rollbackUnremovableParkedWrite_replayKeepsWipeRecordAndBlocksPersistence() {
        val f = OldStateFixture(strings)
        CredentialResilienceBridge.makeParkedWriteUnremovable(
            f.prefs,
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL
        )
        f.fake.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL && value == "bob@example.com") {
                IOException("write busy")
            } else {
                null
            }
        }

        val e = applyOutcome(f.prefs, fullBackup())

        assertNotNull("the unremovable parked write must fail the import: $e", e)
        assertTrue(
            "the failure must be a storage-lost exception, got ${e!!.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(e)
        )
        assertTrue(
            "the rollback must record the pending wipe marker",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertFalse(
            "a marker recorded while an unremovable forward write stays parked must block imports",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )

        f.fake.writeFailure = null
        assertEquals(
            "the forward parked write must replay its new value",
            "bob@example.com",
            f.prefs.oneDriveAccountEmail
        )
        assertEquals(
            "the forward parked value must have reached the simulated disk",
            "bob@example.com",
            f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL)
        )
        assertTrue(
            "a replay of a forward parked value must keep the wipe marker",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertFalse(
            "a forward parked value that replayed must not reopen the store for another import",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertFalse(
            "the marker must never be withdrawn while the forward value needs destroying",
            f.general.booleanWrites.any {
                it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !it.second
            }
        )
    }

    @Test
    fun rollbackRestoreWriteParked_whenMarkerWithdrawCannotBePersisted_keepsBlockedAndMarker() {
        val variants = listOf<Pair<String, (String, Boolean) -> Boolean?>>(
            "refuses" to { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value) false else null
            },
            "throws" to { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value) {
                    throw IllegalStateException("disk full")
                } else {
                    null
                }
            }
        )
        for ((label, durable) in variants) {
            val base = InMemoryGeneralPrefsStore()
            val fake = PersistentFakeSecretStore(strings)
            seedOldState(fake, base)
            val general = TestGeneralPrefsStore(base = base, durableBooleanResult = durable)
            val prefs = persistentPrefs(strings, fake, general)
            fake.clearLogs()
            fake.writeFailure = { key, value ->
                if (
                    (key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL && value == "bob@example.com") ||
                    (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && value == OldAccountState.REFRESH_TOKEN)
                ) {
                    IOException("write busy")
                } else {
                    null
                }
            }

            val first = applyOutcome(prefs, fullBackup())

            assertNotNull("[$label] the parked rollback must fail the import: $first", first)
            assertTrue(
                "[$label] a parked rollback must record the durable marker",
                CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
            )
            fake.writeFailure = null
            assertEquals(
                "[$label] the recovery read must replay the parked old refresh token",
                OldAccountState.REFRESH_TOKEN,
                prefs.oneDriveRefreshToken
            )
            assertTrue(
                "[$label] a failed marker withdrawal must leave the durable marker in place",
                CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
            )
            assertFalse(
                "[$label] a failed marker withdrawal must keep the store blocked",
                CredentialResilienceBridge.canPersistCredentials(prefs)
            )
            assertFalse(
                "[$label] no successful durable false write may be recorded, got ${general.booleanWrites}",
                general.booleanWrites.any {
                    it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !it.second
                }
            )
            assertTrue(
                "[$label] the replay itself must have reached disk",
                CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
            )
            val retry = applyOutcome(prefs, fullBackup())
            assertNotNull("[$label] a marker whose withdrawal failed must still block a new import: $retry", retry)
            assertTrue(
                "[$label] the blocked import must be storage-lost, got ${retry!!.javaClass.name}",
                CredentialResilienceBridge.isStorageLost(retry)
            )
            assertEquals("[$label] the blocked import must use the storage-lost text", lostText(), retry.message)
            assertEquals(
                "[$label] the retry must not overwrite the restored old key",
                OldAccountState.API_KEY,
                fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY)
            )
        }
    }

    @Test
    fun preExistingWipeMarker_blocksPersistenceAndReplayDoesNotWithdrawIt() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        base.putBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)
        val general = TestGeneralPrefsStore(base = base)
        val prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()
        assertFalse(
            "a marker already on disk at construction must block persistence",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
        fake.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN && value == "new-access") {
                IOException("write busy")
            } else {
                null
            }
        }
        prefs.oneDriveAccessToken = "new-access"
        assertEquals(
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(prefs, AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN)
        )

        fake.writeFailure = null
        assertEquals("new-access", prefs.oneDriveAccessToken)

        assertTrue(
            "a marker from an earlier process is not auto-cleared by a replay drain",
            CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
        )
        assertFalse(
            "a pre-existing marker must never receive a durable false write from replay",
            general.booleanWrites.any {
                it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !it.second
            }
        )
        assertFalse(
            "the pre-existing marker must keep blocking after replay",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
    }

    @Test
    fun recordPendingImportRollbackWipe_whenNoParkedWrites_immediatelyWithdrawsMarker() {
        val f = OldStateFixture(strings)
        SafeCrashRecorder.clearRecentNonFatalsForTest()

        val recorded = f.prefs.recordPendingImportRollbackWipe(armAutoClear = true)

        assertTrue("the durable true write must succeed", recorded)
        assertTrue(
            "the durable true write must be recorded",
            f.general.booleanWrites.any {
                it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && it.second
            }
        )
        assertTrue(
            "with no parked writes an armed marker must be withdrawn immediately",
            f.general.booleanWrites.any {
                it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !it.second
            }
        )
        assertFalse(
            "the withdraw marker must be false on the simulated disk",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertTrue(
            "the store must be persistable after the immediate withdrawal",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertFalse(
            "the in-process marker flag must be cleared by the immediate withdrawal",
            CredentialResilienceBridge.pendingImportRollbackWipeFlag(f.prefs)
        )
        val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()
        assertTrue(
            "a healthy immediate withdrawal must not emit the rewrite diagnostic, got $recentNonFatals",
            recentNonFatals.none { it.contains("[config_backup_wipe_marker_rewrite_failed]") }
        )
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @Test
    fun degradeToMemory_marksFallbackActiveBeforeClearingPending() {
        val f = OldStateFixture(strings)
        val observed = mutableListOf<Boolean>()
        CredentialResilienceBridge.makePendingObserveClear(f.prefs) {
            observed += CredentialResilienceBridge.resilientHasDegradedFallback(f.prefs)
        }
        f.fake.writeFailure = { _, _ -> AEADBadTagException("bad tag") }

        f.prefs.oneDriveAccessToken = "degrade-trigger"

        assertTrue(
            "the confirmed-corrupt write must have switched the store to memory fallback",
            CredentialResilienceBridge.resilientHasDegradedFallback(f.prefs)
        )
        assertEquals(
            "fallbackActive must already be true when the downgrade clears the parked writes",
            listOf(true),
            observed
        )
        assertFalse(CredentialResilienceBridge.canPersistCredentials(f.prefs))
    }

    @Test
    fun recordPendingImportRollbackWipe_whenDegradeRecordsWipeAfterCondition_keepsDurableMarker() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        var injected = false
        var degradeThread: Thread? = null
        lateinit var prefs: AppPreferences
        lateinit var general: TestGeneralPrefsStore
        general = TestGeneralPrefsStore(
            base = base,
            durableBooleanResult = { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value && !injected) {
                    injected = true
                    val thread = Thread {
                        // A concurrent confirmed-corrupt write downgrades the store, and its
                        // container-wipe record writes durable true before destruction fails.
                        fake.writeFailure = { _, _ -> AEADBadTagException("bad tag") }
                        prefs.oneDriveRefreshToken = "degrade-trigger"
                        general.putBooleanDurable(
                            PendingContainerWipe.NEW_CONTAINER_WIPE_KEY,
                            true
                        )
                    }
                    degradeThread = thread
                    thread.start()
                    thread.join(5_000)
                }
                null
            }
        )
        prefs = persistentPrefs(strings, fake, general)
        SafeCrashRecorder.clearRecentNonFatalsForTest()

        val recorded = prefs.recordPendingImportRollbackWipe(armAutoClear = true)

        assertTrue("the durable true write must succeed", recorded)
        assertTrue("the downgrade must have been triggered during the false write", injected)
        val worker = degradeThread
        assertNotNull("the downgrade worker must have started", worker)
        assertFalse("the downgrade worker must have finished before the false write", worker!!.isAlive)
        assertTrue(
            "the concurrent downgrade must be active",
            CredentialResilienceBridge.resilientHasDegradedFallback(prefs)
        )
        assertTrue(
            "the marker must be true on the simulated disk after the downgrade record",
            CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
        )
        assertTrue(
            "the in-process marker flag must stay set after the repaired withdrawal",
            CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
        )
        assertFalse(CredentialResilienceBridge.canPersistCredentials(prefs))
        assertTrue(
            "the withdrawal must have been attempted and then repaired, got ${general.booleanWrites}",
            general.booleanWrites.any {
                it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !it.second
            }
        )
        assertEquals(
            "the last durable marker write must be true",
            PendingContainerWipe.NEW_CONTAINER_WIPE_KEY to true,
            general.booleanWrites.last { it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY }
        )
        val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()
        assertTrue(
            "a successful write-back must not emit the rewrite diagnostic, got $recentNonFatals",
            recentNonFatals.none { it.contains("[config_backup_wipe_marker_rewrite_failed]") }
        )
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @Test
    fun recordPendingImportRollbackWipe_whenDegradeRewriteFails_keepsInProcessBlockAndDiagnostic() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        var injected = false
        var workerTrueDone = false
        var rewriteRefused = false
        var degradeThread: Thread? = null
        lateinit var prefs: AppPreferences
        lateinit var general: TestGeneralPrefsStore
        general = TestGeneralPrefsStore(
            base = base,
            durableBooleanResult = { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value && !injected) {
                    injected = true
                    val thread = Thread {
                        fake.writeFailure = { _, _ -> AEADBadTagException("bad tag") }
                        prefs.oneDriveRefreshToken = "degrade-trigger"
                        general.putBooleanDurable(
                            PendingContainerWipe.NEW_CONTAINER_WIPE_KEY,
                            true
                        )
                        workerTrueDone = true
                    }
                    degradeThread = thread
                    thread.start()
                    thread.join(5_000)
                    null
                } else if (
                    key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY &&
                    value &&
                    injected &&
                    workerTrueDone
                ) {
                    rewriteRefused = true
                    false
                } else {
                    null
                }
            }
        )
        prefs = persistentPrefs(strings, fake, general)
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            val recorded = prefs.recordPendingImportRollbackWipe(armAutoClear = true)

            assertTrue("the initial durable true write must succeed", recorded)
            assertTrue("the downgrade must have been triggered during the false write", injected)
            val worker = degradeThread
            assertNotNull("the downgrade worker must have started", worker)
            assertFalse("the downgrade worker must have finished before the false write", worker!!.isAlive)
            assertTrue("the concurrent downgrade must be active", CredentialResilienceBridge.resilientHasDegradedFallback(prefs))
            assertTrue("the write-back true attempt must have been refused", rewriteRefused)
            assertFalse(
                "a refused write-back may leave the marker false on disk",
                CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
            )
            assertEquals(
                "the last observable durable marker write must be false",
                PendingContainerWipe.NEW_CONTAINER_WIPE_KEY to false,
                general.booleanWrites.last { it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY }
            )
            assertTrue(
                "the in-process marker flag must stay set after a failed write-back",
                CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
            )
            assertFalse(CredentialResilienceBridge.canPersistCredentials(prefs))
            val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()
            assertTrue(
                "the failed write-back must emit the fixed sanitized diagnostic, got $recentNonFatals",
                recentNonFatals.any {
                    it.contains("[config_backup_wipe_marker_rewrite_failed]") &&
                        it.contains("config backup import: pending container wipe marker could not be restored after downgrade")
                }
            )
            assertSecretFree("SafeCrashRecorder recent non-fatals", recentNonFatals.joinToString("\n"))
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun recordPendingImportRollbackWipe_whenDegradeRewriteFails_recordsDiagnosticOutsideLeafLock() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        var injected = false
        var workerTrueDone = false
        var rewriteRefused = false
        var degradeThread: Thread? = null
        lateinit var prefs: AppPreferences
        lateinit var general: TestGeneralPrefsStore
        general = TestGeneralPrefsStore(
            base = base,
            durableBooleanResult = { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value && !injected) {
                    injected = true
                    val thread = Thread {
                        fake.writeFailure = { _, _ -> AEADBadTagException("bad tag") }
                        prefs.oneDriveRefreshToken = "degrade-trigger"
                        general.putBooleanDurable(
                            PendingContainerWipe.NEW_CONTAINER_WIPE_KEY,
                            true
                        )
                        workerTrueDone = true
                    }
                    degradeThread = thread
                    thread.start()
                    thread.join(5_000)
                    null
                } else if (
                    key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY &&
                    value &&
                    injected &&
                    workerTrueDone
                ) {
                    rewriteRefused = true
                    false
                } else {
                    null
                }
            }
        )
        prefs = persistentPrefs(strings, fake, general)
        val leafLock = AppPreferences::class.java
            .getDeclaredField("pendingImportRollbackWipeLock")
            .apply { isAccessible = true }
            .get(prefs)!!
        val providerLockStates = mutableListOf<Boolean>()
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        SafeCrashRecorder.setExtraSecretsProvider {
            synchronized(providerLockStates) { providerLockStates.add(Thread.holdsLock(leafLock)) }
            emptyList()
        }
        try {
            val recorded = prefs.recordPendingImportRollbackWipe(armAutoClear = true)

            assertTrue("the initial durable true write must succeed", recorded)
            assertTrue("the downgrade must have been triggered during the false write", injected)
            assertTrue("the write-back true attempt must have been refused", rewriteRefused)
            val states = synchronized(providerLockStates) { providerLockStates.toList() }
            assertTrue(
                "the crash sanitizer's secret provider must be consulted when the diagnostic is recorded",
                states.isNotEmpty()
            )
            assertFalse(
                "the rewrite diagnostic must be recorded outside pendingImportRollbackWipeLock, provider lock states: $states",
                states.any { it }
            )
            assertTrue(
                "the failed write-back must still emit the fixed sanitized diagnostic",
                SafeCrashRecorder.getRecentNonFatals().any {
                    it.contains("[config_backup_wipe_marker_rewrite_failed]") &&
                        it.contains("config backup import: pending container wipe marker could not be restored after downgrade")
                }
            )
        } finally {
            SafeCrashRecorder.setExtraSecretsProvider(null)
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun recordPendingImportRollbackWipe_whenStoreDegradesWhileRecording_keepsMarker() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        var triggered = false
        lateinit var actualPrefs: AppPreferences
        val general = TestGeneralPrefsStore(
            base = base,
            durableBooleanResult = { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && value && !triggered) {
                    triggered = true
                    // A runtime downgrade clears pending too; that must not count as a safe drain.
                    fake.writeFailure = { _, _ -> AEADBadTagException("bad tag") }
                    actualPrefs.oneDriveRefreshToken = "degrade-trigger"
                }
                null
            }
        )
        actualPrefs = persistentPrefs(strings, fake, general)
        val prefs = actualPrefs
        fake.clearLogs()
        fake.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN && value == "parked-new") {
                IOException("write busy")
            } else {
                null
            }
        }
        prefs.oneDriveAccessToken = "parked-new"
        assertEquals(
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(prefs, AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN)
        )

        val recorded = prefs.recordPendingImportRollbackWipe(armAutoClear = true)

        assertTrue("the durable true write must succeed", recorded)
        assertTrue("the pending write must have triggered the downgrade callback", triggered)
        assertTrue(
            "the durable true write must be recorded",
            general.booleanWrites.any {
                it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && it.second
            }
        )
        assertTrue(
            "a downgrade-cleared pending list is not a safe drain: the marker must stay true",
            CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
        )
        assertFalse(
            "a downgrade-cleared pending list must not write a durable false marker",
            general.booleanWrites.any {
                it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !it.second
            }
        )
        assertTrue(
            "the in-process marker flag must be set",
            CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
        )
        assertTrue(
            "the downgrade must be active",
            CredentialResilienceBridge.resilientHasDegradedFallback(prefs)
        )
        assertFalse(CredentialResilienceBridge.canPersistCredentials(prefs))
    }

    @Test
    fun apply_whenStoreDegradesDuringRollbackGeneralRestore_clearsAllParkedOldCredentials() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        var armed = false
        val general = TestGeneralPrefsStore(
            base = base,
            failOnPutLongValues = setOf(104_857_600L),
            afterPutString = { key, value ->
                if (
                    key == AppPreferences.KEY_ONEDRIVE_CLIENT_ID &&
                    value == OldAccountState.CLIENT_ID &&
                    !armed
                ) {
                    armed = true
                    fake.writeFailure = { _, _ -> AEADBadTagException("bad tag") }
                    fake.longWriteFailure = null
                }
            }
        )
        val prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()
        fake.writeFailure = { key, value ->
            when {
                key == AppPreferences.SECRET_ZOTERO_API_KEY && value == OldAccountState.API_KEY ->
                    IOException("write busy")
                key == AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN && value == OldAccountState.ACCESS_TOKEN ->
                    IOException("write busy")
                key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && value == OldAccountState.REFRESH_TOKEN ->
                    IOException("write busy")
                key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL && value == OldAccountState.EMAIL ->
                    IOException("write busy")
                key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME && value == OldAccountState.DISPLAY_NAME ->
                    IOException("write busy")
                else -> null
            }
        }
        fake.longWriteFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT && value == OldAccountState.EXPIRES_AT) {
                IOException("write busy")
            } else {
                null
            }
        }

        val e = applyOutcome(
            prefs,
            fullBackup(preferences = PreferencesConfigBackup(cacheLimitBytes = 104_857_600L, showAutoTags = true))
        )

        assertNotNull("the refused cache-limit write must fail the import after all credential writes: $e", e)
        val error = e!!
        assertTrue(
            "the late rollback downgrade must report a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the failure must use the storage-lost text", lostText(), error.message)
        assertTrue("the rollback must have reached the client-id restore", armed)
        assertEquals(
            "all six touched credentials must be in the degraded memory fallback state",
            6,
            listOf(
                AppPreferences.SECRET_ZOTERO_API_KEY,
                AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN,
                AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
                AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN,
                AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL,
                AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME
            ).count { CredentialResilienceBridge.credentialWriteState(prefs, it) == "MEMORY_ONLY" }
        )
        assertNull("the degraded memory must not keep the old Zotero Key", prefs.zoteroApiKey)
        assertNull("the degraded memory must not keep the old access token", prefs.oneDriveAccessToken)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertNull("the degraded memory must not keep the old refresh token", prefs.oneDriveRefreshToken)
        assertNull("the degraded memory must not keep the old email", prefs.oneDriveAccountEmail)
        assertNull("the degraded memory must not keep the old display name", prefs.oneDriveAccountDisplayName)
        assertEquals(
            "a late degraded rollback must not restore the old verified scope",
            OneDriveScopeStatus.UNVERIFIED,
            prefs.oneDriveScopeStatus
        )
        assertEquals(OldAccountState.USER_ID, prefs.zoteroUserId)
        assertEquals(OldAccountState.USERNAME, prefs.zoteroUsername)
        assertFalse(prefs.zoteroReadOnlyVerified)
        assertFalse(CredentialResilienceBridge.canPersistCredentials(prefs))
    }

    @Test
    fun clearAllSecrets_whenCompleteWithdrawsPendingImportMarker_orKeepsBlockedOnFailure() {
        val variants = listOf<Pair<String, ((String, Boolean) -> Boolean?)?>>(
            "clears" to null,
            "withdraw-refused" to { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value) false else null
            },
            "withdraw-throws" to { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value) {
                    throw IllegalStateException("disk full")
                } else {
                    null
                }
            }
        )
        for ((label, durable) in variants) {
            val base = InMemoryGeneralPrefsStore()
            val fake = PersistentFakeSecretStore(strings)
            seedOldState(fake, base)
            base.putBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)
            var withdrawAttempted = false
            val general = TestGeneralPrefsStore(
                base = base,
                durableBooleanResult = { key, value ->
                    if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value) {
                        withdrawAttempted = true
                    }
                    durable?.invoke(key, value)
                }
            )
            val prefs = persistentPrefs(strings, fake, general)

            assertFalse(
                "[$label] the pre-existing marker must block before the wipe",
                CredentialResilienceBridge.canPersistCredentials(prefs)
            )

            val result = prefs.clearAllSecrets()

            assertTrue(
                "[$label] the complete wipe must succeed with no failure/diagnostic: $result",
                result.memoryCleared && result.diskCleared && result.failure == null && result.diagnostic == null
            )
            assertTrue(
                "[$label] a complete wipe must attempt to withdraw the marker durably",
                withdrawAttempted
            )
            if (durable == null) {
                assertFalse(
                    "[$label] a complete wipe must clear the durable marker",
                    CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
                )
                assertTrue(
                    "[$label] a complete wipe must reopen the store for imports",
                    CredentialResilienceBridge.canPersistCredentials(prefs)
                )
            } else {
                assertTrue(
                    "[$label] a failed withdrawal must keep the durable marker",
                    CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
                )
                assertFalse(
                    "[$label] a failed withdrawal must keep the store blocked",
                    CredentialResilienceBridge.canPersistCredentials(prefs)
                )
            }
        }
    }

    @Test
    fun clearAllSecrets_whenWipeIncomplete_doesNotWithdrawPendingImportMarker() {
        val variants = listOf<Triple<String, Throwable, Boolean>>(
            Triple("delegate-clear-transient", IOException("clear busy"), true),
            Triple("delegate-clear-corrupt", AEADBadTagException("bad tag"), true)
        )
        for ((label, error, expectedMemoryCleared) in variants) {
            val base = InMemoryGeneralPrefsStore()
            val fake = PersistentFakeSecretStore(strings)
            seedOldState(fake, base)
            base.putBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)
            var withdrawAttempted = false
            val general = TestGeneralPrefsStore(
                base = base,
                durableBooleanResult = { key, value ->
                    if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value) {
                        withdrawAttempted = true
                    }
                    null
                }
            )
            val prefs = persistentPrefs(strings, fake, general)
            fake.clearFailure = { error }

            val result = prefs.clearAllSecrets()

            assertEquals(
                "[$label] memoryCleared must reflect the wipe outcome: $result",
                expectedMemoryCleared,
                result.memoryCleared
            )
            assertFalse("[$label] an incomplete wipe must report diskCleared=false: $result", result.diskCleared)
            assertFalse(
                "[$label] an incomplete wipe must not attempt to withdraw the marker",
                withdrawAttempted
            )
            assertTrue(
                "[$label] the marker must remain recorded",
                CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
            )
            assertTrue(
                "[$label] the in-process marker flag must remain set",
                CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
            )
            assertFalse(
                "[$label] the store must stay blocked",
                CredentialResilienceBridge.canPersistCredentials(prefs)
            )
            assertFalse(
                "[$label] the durable marker must not be written false",
                general.booleanWrites.any {
                    it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !it.second
                }
            )
        }
    }

    @Test
    fun clearAllSecrets_whenDelegateClearFailsButContainerDestroyed_withdrawsMarker() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        base.putBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)
        var withdrawAttempted = false
        val general = TestGeneralPrefsStore(
            base = base,
            durableBooleanResult = { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value) {
                    withdrawAttempted = true
                }
                null
            }
        )
        val store = ResilientSecretStore(
            delegate = fake,
            deleteDiskContainer = {
                ContainerDestruction(filesGone = true, keyDeleted = true)
            }
        )
        val prefs = AppPreferences.createForTesting(
            secretStore = store,
            generalStore = general,
            strings = strings
        )
        fake.clearFailure = { IOException("clear busy") }

        val result = prefs.clearAllSecrets()

        assertTrue(
            "the reconciled wipe is complete: $result",
            result.memoryCleared && result.diskCleared && result.diskContainerDeleted && result.failure == null
        )
        assertNotNull("the delegate failure must stay visible as a diagnostic: $result", result.diagnostic)
        assertTrue(
            "a complete reconciled wipe must attempt to withdraw the marker",
            withdrawAttempted
        )
        assertFalse(
            "the complete wipe must clear the durable marker",
            CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
        )
        assertFalse(
            "the complete wipe must clear the in-process marker flag",
            CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
        )
        assertFalse(
            "the store degraded to memory by the failed delegate clear itself cannot persist this process",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
    }

    @Test
    fun clearAllSecrets_withDurableOnlyMarker_withdrawsOnSuccess_orReassertsBlockOnFailure() {
        val variants = listOf<Pair<String, ((String, Boolean) -> Boolean?)?>>(
            "success" to null,
            "refused" to { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value) false else null
            },
            "throws" to { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value) {
                    throw IllegalStateException("disk full")
                } else {
                    null
                }
            }
        )
        for ((label, durable) in variants) {
            val base = InMemoryGeneralPrefsStore()
            val fake = PersistentFakeSecretStore(strings)
            seedOldState(fake, base)
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            var withdrawAttempted = false
            val general = TestGeneralPrefsStore(
                base = base,
                durableBooleanResult = { key, value ->
                    if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value) {
                        withdrawAttempted = true
                    }
                    durable?.invoke(key, value)
                }
            )
            val prefs = persistentPrefs(strings, fake, general)
            base.putBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)

            assertFalse(
                "[$label] the in-process flag starts false because the marker was written after construction",
                CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
            )
            val result = prefs.clearAllSecrets()

            assertTrue(
                "[$label] the complete wipe must succeed with no failure/diagnostic: $result",
                result.memoryCleared && result.diskCleared && result.failure == null && result.diagnostic == null
            )
            assertTrue(
                "[$label] a complete wipe must attempt to withdraw the durable-only marker",
                withdrawAttempted
            )
            val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()
            assertTrue(
                "[$label] a withdrawal without a concurrent downgrade must not emit the rewrite diagnostic, got $recentNonFatals",
                recentNonFatals.none { it.contains("[config_backup_wipe_marker_rewrite_failed]") }
            )
            if (durable == null) {
                assertFalse(
                    "[$label] a complete wipe must clear the durable marker",
                    CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
                )
                assertFalse(
                    "[$label] the in-process flag must stay false after the withdrawal",
                    CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
                )
                assertTrue(
                    "[$label] a complete wipe must reopen the store for imports",
                    CredentialResilienceBridge.canPersistCredentials(prefs)
                )
            } else {
                assertTrue(
                    "[$label] a failed withdrawal must keep the durable marker",
                    CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
                )
                assertTrue(
                    "[$label] a failed withdrawal must re-assert the in-process block",
                    CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
                )
                assertFalse(
                    "[$label] a failed withdrawal must keep the store blocked",
                    CredentialResilienceBridge.canPersistCredentials(prefs)
                )
            }
        }
    }

    @Test
    fun clearAllSecrets_withInProcessOnlyMarker_clearsFlagAndMarkerOnSuccess() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        var refuseTrue = true
        val general = TestGeneralPrefsStore(
            base = base,
            durableBooleanResult = { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && value && refuseTrue) {
                    false
                } else {
                    null
                }
            }
        )
        val prefs = persistentPrefs(strings, fake, general)

        val recorded = prefs.recordPendingImportRollbackWipe(armAutoClear = false)

        assertFalse("the refused durable true write must report false", recorded)
        assertTrue(
            "the in-process flag must be set even when the durable write failed",
            CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
        )
        assertFalse(
            "the durable marker must be false",
            CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
        )
        assertFalse(
            "the in-process-only marker must block imports",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
        refuseTrue = false

        val result = prefs.clearAllSecrets()

        assertTrue(
            "the complete clear-all must succeed: $result",
            result.memoryCleared && result.diskCleared && result.failure == null
        )
        assertFalse(
            "the successful clear-all must durably withdraw the marker for the in-process-only flag",
            CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
        )
        assertFalse(
            "the in-process flag must be cleared",
            CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
        )
        assertTrue(
            "the store must reopen for imports",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
    }

    @Test
    fun clearAllSecrets_whenStoreDegradesDuringWithdrawal_rewritesMarkerOrReportsRewriteFailure() {
        for (rewriteSucceeds in listOf(true, false)) {
            val label = if (rewriteSucceeds) "rewrite-succeeds" else "rewrite-fails"
            val base = InMemoryGeneralPrefsStore()
            val fake = PersistentFakeSecretStore(strings)
            seedOldState(fake, base)
            var injected = false
            var workerTrueDone = false
            var rewriteAttempted = false
            var degradeThread: Thread? = null
            lateinit var prefs: AppPreferences
            lateinit var general: TestGeneralPrefsStore
            general = TestGeneralPrefsStore(
                base = base,
                durableBooleanResult = { key, value ->
                    if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !value && !injected) {
                        injected = true
                        val thread = Thread {
                            fake.writeFailure = { _, _ -> AEADBadTagException("bad tag") }
                            prefs.oneDriveRefreshToken = "degrade-trigger"
                            general.putBooleanDurable(
                                PendingContainerWipe.NEW_CONTAINER_WIPE_KEY,
                                true
                            )
                            workerTrueDone = true
                        }
                        degradeThread = thread
                        thread.start()
                        thread.join(5_000)
                        null
                    } else if (
                        key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY &&
                        value &&
                        injected &&
                        workerTrueDone
                    ) {
                        rewriteAttempted = true
                        if (rewriteSucceeds) null else false
                    } else {
                        null
                    }
                }
            )
            prefs = persistentPrefs(strings, fake, general)
            base.putBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)
            val leafLock = AppPreferences::class.java
                .getDeclaredField("pendingImportRollbackWipeLock")
                .apply { isAccessible = true }
                .get(prefs)!!
            val providerLockStates = mutableListOf<Boolean>()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            SafeCrashRecorder.setExtraSecretsProvider {
                synchronized(providerLockStates) { providerLockStates.add(Thread.holdsLock(leafLock)) }
                emptyList()
            }
            try {
                val result = prefs.clearAllSecrets()

                assertTrue(
                    "[$label] the complete wipe must succeed: $result",
                    result.memoryCleared && result.diskCleared && result.failure == null
                )
                assertTrue(
                    "[$label] the withdrawal false write must trigger the concurrent downgrade",
                    injected
                )
                val worker = degradeThread
                assertNotNull("[$label] the downgrade worker must have started", worker)
                assertFalse(
                    "[$label] the downgrade worker must have finished before the false write completes",
                    worker!!.isAlive
                )
                assertTrue("[$label] the write-back true attempt must have run", rewriteAttempted)
                assertTrue(
                    "[$label] the concurrent downgrade must be active",
                    CredentialResilienceBridge.resilientHasDegradedFallback(prefs)
                )
                if (rewriteSucceeds) {
                    assertTrue(
                        "[$label] the rewritten marker must be true on disk",
                        CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
                    )
                    assertEquals(
                        "[$label] the last observable marker write must be the true write-back",
                        PendingContainerWipe.NEW_CONTAINER_WIPE_KEY to true,
                        general.booleanWrites.last { it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY }
                    )
                } else {
                    assertFalse(
                        "[$label] a refused write-back may leave the marker false on disk",
                        CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
                    )
                    assertEquals(
                        "[$label] the last observable marker write must be false",
                        PendingContainerWipe.NEW_CONTAINER_WIPE_KEY to false,
                        general.booleanWrites.last { it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY }
                    )
                }
                assertTrue(
                    "[$label] the in-process marker flag must stay set after the withdrawal",
                    CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
                )
                assertFalse(
                    "[$label] the degraded store must keep imports blocked",
                    CredentialResilienceBridge.canPersistCredentials(prefs)
                )
                val states = synchronized(providerLockStates) { providerLockStates.toList() }
                if (!rewriteSucceeds) {
                    assertTrue(
                        "[$label] the secret provider must be consulted when the rewrite diagnostic is recorded",
                        states.isNotEmpty()
                    )
                }
                assertFalse(
                    "[$label] rewrite diagnostics must be recorded outside pendingImportRollbackWipeLock, provider lock states: $states",
                    states.any { it }
                )
                val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()
                if (rewriteSucceeds) {
                    assertTrue(
                        "[$label] a successful write-back must not emit the rewrite diagnostic, got $recentNonFatals",
                        recentNonFatals.none { it.contains("[config_backup_wipe_marker_rewrite_failed]") }
                    )
                } else {
                    assertTrue(
                        "[$label] the failed write-back must emit the fixed sanitized diagnostic, got $recentNonFatals",
                        recentNonFatals.any {
                            it.contains("[config_backup_wipe_marker_rewrite_failed]") &&
                                it.contains("config backup import: pending container wipe marker could not be restored after downgrade")
                        }
                    )
                }
                assertSecretFree(
                    "[$label] SafeCrashRecorder recent non-fatals",
                    recentNonFatals.joinToString("\n")
                )
            } finally {
                SafeCrashRecorder.setExtraSecretsProvider(null)
                SafeCrashRecorder.clearRecentNonFatalsForTest()
            }
        }
    }

    @Test
    fun clearAllSecrets_withoutAnyMarker_doesNotWriteMarker() {
        val f = OldStateFixture(strings)
        f.general.booleanWrites.clear()

        val result = f.prefs.clearAllSecrets()

        assertTrue(
            "the complete clear-all must succeed with no failure/diagnostic: $result",
            result.memoryCleared && result.diskCleared && result.failure == null && result.diagnostic == null
        )
        assertTrue(
            "a markerless clear-all must not write the wipe marker at all, got ${f.general.booleanWrites}",
            f.general.booleanWrites.none {
                it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY
            }
        )
        assertFalse(CredentialResilienceBridge.pendingImportRollbackWipeFlag(f.prefs))
        assertTrue(CredentialResilienceBridge.canPersistCredentials(f.prefs))
    }

    @Test
    fun rollbackPhase1a_whenConcurrentReplayDrainsParkedWrite_restoresOldValueAndWithdrawsMarker() {
        val f = OldStateFixture(strings)
        var drained = 0
        CredentialResilienceBridge.makeParkedWriteConcurrentlyDrained(
            f.prefs,
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL
        ) {
            drained++
            f.fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, "bob@example.com")
        }
        f.fake.writeFailure = { key, value ->
            if (
                (key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL && value == "bob@example.com") ||
                (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && value == OldAccountState.REFRESH_TOKEN)
            ) {
                IOException("write busy")
            } else {
                null
            }
        }

        val e = applyOutcome(f.prefs, fullBackup())

        assertNotNull("the rollback that leaves a parked restore must fail the import: $e", e)
        val error = e!!
        assertTrue(
            "the failure must be a storage-lost exception, got ${error.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals("the failure must use the storage-lost text", lostText(), error.message)
        assertEquals("the Phase 1a NOT_PARKED race seam must have run once", 1, drained)
        assertEquals(
            "NOT_PARKED must not be treated as discarded: the parked restore must hold the old email",
            OldAccountState.EMAIL,
            f.prefs.oneDriveAccountEmail
        )
        assertEquals(
            "the drained concurrent replay must have put the forward email on the simulated disk",
            "bob@example.com",
            f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL)
        )
        assertEquals(
            "the old refresh token must be the parked restore",
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(
                f.prefs,
                AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN
            )
        )
        assertEquals(
            "the old refresh token must be readable from the parked restore",
            OldAccountState.REFRESH_TOKEN,
            f.prefs.oneDriveRefreshToken
        )
        assertEquals(OldAccountState.API_KEY, f.prefs.zoteroApiKey)
        assertTrue(
            "the rollback must record the pending container wipe",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertTrue(
            "the in-process marker flag must block a new import",
            CredentialResilienceBridge.pendingImportRollbackWipeFlag(f.prefs)
        )
        assertFalse(CredentialResilienceBridge.canPersistCredentials(f.prefs))

        f.fake.writeFailure = null
        assertEquals(
            "after the failure clears, the parked old refresh token must replay",
            OldAccountState.REFRESH_TOKEN,
            f.prefs.oneDriveRefreshToken
        )

        assertFalse(
            "NOT_PARKED must not arm permanent blocking: the drained replay must withdraw the marker",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertFalse(CredentialResilienceBridge.pendingImportRollbackWipeFlag(f.prefs))
        assertTrue(
            "the store must reopen for a later import",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertTrue(
            "every credential write must be persisted after the replay",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
        assertEquals(
            OldAccountState.REFRESH_TOKEN,
            f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN)
        )
        assertEquals(
            "the restored old email must reach the simulated disk after the replay",
            OldAccountState.EMAIL,
            f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL)
        )
    }

    @Test
    fun rollbackPhase1a_whenParkedWriteNeedsRetries_discardsOnThirdAttemptAndWithdrawsMarker() {
        val f = OldStateFixture(strings)
        CredentialResilienceBridge.makeParkedWriteRemovableAfterNullRemoves(
            f.prefs,
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL,
            2
        )
        f.fake.writeFailure = { key, value ->
            if (
                (key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL && value == "bob@example.com") ||
                (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && value == OldAccountState.REFRESH_TOKEN)
            ) {
                IOException("write busy")
            } else {
                null
            }
        }

        val e = applyOutcome(f.prefs, fullBackup())

        assertNotNull("the rollback that leaves a parked restore must fail the import: $e", e)
        assertTrue(
            "the failure must be a storage-lost exception, got ${e!!.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(e)
        )
        assertEquals("the failure must use the storage-lost text", lostText(), e.message)
        assertEquals(
            "the third discard attempt must have removed the parked forward email",
            "PERSISTED",
            CredentialResilienceBridge.credentialWriteState(
                f.prefs,
                AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL
            )
        )
        assertEquals(
            "a discarded forward email must leave the old email untouched on disk",
            OldAccountState.EMAIL,
            f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL)
        )
        assertEquals(
            "the old refresh token must be the parked restore",
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(
                f.prefs,
                AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN
            )
        )
        assertTrue(
            "the rollback must record the pending container wipe",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertFalse(CredentialResilienceBridge.canPersistCredentials(f.prefs))

        f.fake.writeFailure = null
        assertEquals(
            "after the failure clears, the parked old refresh token must replay",
            OldAccountState.REFRESH_TOKEN,
            f.prefs.oneDriveRefreshToken
        )

        assertFalse(
            "a fully discarded forward write must withdraw the armed marker after the replay",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertFalse(CredentialResilienceBridge.pendingImportRollbackWipeFlag(f.prefs))
        assertTrue(
            "the store must reopen for a later import",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertTrue(
            "every credential write must be persisted after the replay",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
        assertEquals(OldAccountState.EMAIL, f.prefs.oneDriveAccountEmail)
    }

    @Test
    fun rollbackPhase1a_whenParkedWriteStaysStuckAfterThreeAttempts_keepsForwardValueAndMarker() {
        val f = OldStateFixture(strings)
        CredentialResilienceBridge.makeParkedWriteRemovableAfterNullRemoves(
            f.prefs,
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL,
            3
        )
        f.fake.writeFailure = { key, value ->
            if (
                (key == AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL && value == "bob@example.com") ||
                (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && value == OldAccountState.REFRESH_TOKEN)
            ) {
                IOException("write busy")
            } else {
                null
            }
        }

        val e = applyOutcome(f.prefs, fullBackup())

        assertNotNull("the rollback that leaves a stuck parked write must fail the import: $e", e)
        assertTrue(
            "the failure must be a storage-lost exception, got ${e!!.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(e)
        )
        assertEquals(
            "the forward write must still be parked after the bounded three attempts",
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(
                f.prefs,
                AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL
            )
        )
        assertTrue(
            "the rollback must record the pending container wipe",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertTrue(
            "the in-process marker flag must block a new import",
            CredentialResilienceBridge.pendingImportRollbackWipeFlag(f.prefs)
        )
        assertFalse(CredentialResilienceBridge.canPersistCredentials(f.prefs))

        f.fake.writeFailure = null
        assertEquals(
            "after recovery, the unremovable forward write must replay its new value",
            "bob@example.com",
            f.prefs.oneDriveAccountEmail
        )
        assertEquals(
            "the forward value must reach the simulated disk after replay",
            "bob@example.com",
            f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL)
        )
        assertTrue(
            "an unremovable forward write must keep the wipe marker after replay",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertFalse(
            "an unremovable forward write must keep imports blocked",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertFalse(
            "the marker must never be withdrawn while a forward value was not discarded, got ${f.general.booleanWrites}",
            f.general.booleanWrites.any {
                it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && !it.second
            }
        )
    }

    @Test
    fun parkedDiscardResultDistinguishesDiscardedNotParkedAndStuck() {
        val f = OldStateFixture(strings)
        f.fake.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ZOTERO_API_KEY && value == "parked-key") {
                IOException("write busy")
            } else {
                null
            }
        }
        f.prefs.zoteroApiKey = "parked-key"
        assertEquals(
            "an ordinary parked write must be discarded atomically",
            ParkedDiscardResult.DISCARDED,
            f.prefs.discardParkedCredentialWriteForRollback(AppPreferences.SECRET_ZOTERO_API_KEY)
        )
        assertEquals(
            "a key with nothing parked must report NOT_PARKED",
            ParkedDiscardResult.NOT_PARKED,
            f.prefs.discardParkedCredentialWriteForRollback(AppPreferences.SECRET_ZOTERO_API_KEY)
        )
        assertFalse(
            "the boolean discard API must stay consistent with NOT_PARKED",
            f.prefs.discardParkedCredentialWrite(AppPreferences.SECRET_ZOTERO_API_KEY)
        )

        f.fake.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ZOTERO_API_KEY && value == "parked-stuck") {
                IOException("write busy")
            } else {
                null
            }
        }
        f.prefs.zoteroApiKey = "parked-stuck"
        assertEquals(
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(f.prefs, AppPreferences.SECRET_ZOTERO_API_KEY)
        )
        CredentialResilienceBridge.makeParkedWriteUnremovable(
            f.prefs,
            AppPreferences.SECRET_ZOTERO_API_KEY
        )
        assertEquals(
            "a pending map that refuses removal must report STILL_PARKED",
            ParkedDiscardResult.STILL_PARKED,
            f.prefs.discardParkedCredentialWriteForRollback(AppPreferences.SECRET_ZOTERO_API_KEY)
        )
        assertEquals(
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(f.prefs, AppPreferences.SECRET_ZOTERO_API_KEY)
        )
    }

    private fun assertSecretFree(label: String, text: String) {
        for (needle in CREDENTIAL_KEY_NAMES + CREDENTIAL_VALUES) {
            assertFalse(
                "$label must not contain credential material ($needle): $text",
                text.contains(needle)
            )
        }
    }

    private companion object {
        val CREDENTIAL_KEY_NAMES = listOf(
            "zotero_api_key",
            "onedrive_access_token",
            "onedrive_refresh_token",
            "onedrive_token_expires_at",
            "onedrive_account_email",
            "onedrive_account_display_name"
        )

        val CREDENTIAL_VALUES = listOf(
            "KEY_ALICE",
            "KEY_BOB",
            "backup-refresh",
            "device-access",
            "device-refresh",
            "alice@example.com",
            "bob@example.com",
            "Alice",
            "Bob"
        )
    }
}
