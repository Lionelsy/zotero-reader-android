package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.AtomicFileContainerStorage
import io.github.lionelsy.zoteroreader.data.prefs.ContainerDestruction
import io.github.lionelsy.zoteroreader.data.prefs.CredentialResilienceBridge
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.KeystoreSecretMigrationTarget
import io.github.lionelsy.zoteroreader.data.prefs.KeystoreSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.LegacyMigrationStatus
import io.github.lionelsy.zoteroreader.data.prefs.LegacySecretContainerReader
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.PendingContainerWipe
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.SecretEntry
import io.github.lionelsy.zoteroreader.data.prefs.SecretKeyHardwareStatus
import io.github.lionelsy.zoteroreader.data.prefs.SecretKeyProvider
import io.github.lionelsy.zoteroreader.data.prefs.SecretStore
import io.github.lionelsy.zoteroreader.data.prefs.SecretStoreStartup
import io.github.lionelsy.zoteroreader.data.prefs.SecretStoreStartupResult
import io.github.lionelsy.zoteroreader.data.prefs.TestGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.destroySecretContainer
import io.github.lionelsy.zoteroreader.data.prefs.newSecretContainerFile
import io.github.lionelsy.zoteroreader.data.prefs.persistentPrefs
import io.github.lionelsy.zoteroreader.data.prefs.resetNewSecretContainerFiles
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchPolicy
import java.io.File
import java.io.IOException
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Imports driven against the real [SecretStoreStartup] and [KeystoreSecretStore] over a temporary
 * container with a software AES key: a launch that fell back to memory (migration pending, pending
 * wipe, Keystore init failure, runtime downgrade) must refuse a configuration backup before any
 * write and keep the old identity and files intact; a healthy launch must still import and survive
 * a reopen; and the existing startup protocol must honour a pending rollback wipe record.
 */
class ConfigBackupMigrationFallbackImportTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()

    private fun blockedText(): String =
        CredentialResilienceBridge.resourceString(strings, "viewmodel_config_import_blocked_secure_storage")

    private fun lostText(): String =
        CredentialResilienceBridge.resourceString(strings, "settings_backup_import_storage_lost")

    private fun pendingProgressFile(): File = File(tempFolder.root, "imported-reading-progress.json")

    private fun newSoftwareKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun entriesA(): Map<String, SecretEntry> = mapOf(
        AppPreferences.SECRET_ZOTERO_API_KEY to SecretEntry.Text("KEY_ALICE"),
        AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN to SecretEntry.Text("refresh-A"),
        AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL to SecretEntry.Text("alice@example.com"),
        AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME to SecretEntry.Text("Alice")
    )

    private class RecordingKeyProvider(private val key: SecretKey) : SecretKeyProvider {
        var loadOrCreateCalls = 0
        var loadExistingCalls = 0
        var deleteCalls = 0
        var containsCalls = 0

        override fun loadOrCreateKey(): SecretKey {
            loadOrCreateCalls++
            return key
        }

        override fun loadExistingKey(): SecretKey? {
            loadExistingCalls++
            return key
        }

        override fun deleteKey(): Boolean {
            deleteCalls++
            return true
        }

        override fun containsKey(): Boolean {
            containsCalls++
            return false
        }

        override fun hardwareStatus(): SecretKeyHardwareStatus =
            SecretKeyHardwareStatus(insideSecureHardware = false, strongBoxBacked = false)
    }

    private class LegacyReader(
        private val present: Boolean,
        private val entries: Map<String, SecretEntry>,
        private val failReads: Boolean = false
    ) : LegacySecretContainerReader {
        var readCalls = 0

        override fun exists(): Boolean = present

        override fun readKnownEntries(): Map<String, SecretEntry> {
            readCalls++
            if (failReads) throw IOException("legacy read busy")
            return entries
        }
    }

    /**
     * One app launch over the same preferences directory and master key. Each launch gets fresh
     * recording key providers so the test can tell a key created for the new empty container from
     * the key alias deleted by the pending wipe.
     */
    private inner class Launch(
        val generalStore: GeneralPrefsStore,
        val dir: File,
        val key: SecretKey,
        val legacyReader: LegacyReader = LegacyReader(present = false, entries = emptyMap()),
        private val openNewStoreOverride: (() -> SecretStore)? = null,
        private val newDestroyerOverride: (() -> ContainerDestruction)? = null,
        private val delaysMs: List<Long> = emptyList()
    ) {
        val openKeyProvider = RecordingKeyProvider(key)
        val destroyKeyProvider = RecordingKeyProvider(key)
        val newDestroyerCalls = intArrayOf(0)
        val legacyDestroyerCalls = intArrayOf(0)
        val file: File get() = newSecretContainerFile(dir)

        fun open(): SecretStoreStartupResult {
            val startup = SecretStoreStartup(
                strings = strings,
                generalStore = generalStore,
                legacyReader = legacyReader,
                migrationTarget = KeystoreSecretMigrationTarget(
                    storage = AtomicFileContainerStorage(file),
                    keyProvider = openKeyProvider
                ),
                legacyDestroyer = {
                    legacyDestroyerCalls[0] = legacyDestroyerCalls[0] + 1
                    ContainerDestruction(filesGone = true, keyDeleted = true)
                },
                newDestroyer = {
                    newDestroyerCalls[0] = newDestroyerCalls[0] + 1
                    newDestroyerOverride?.invoke()
                        ?: destroySecretContainer(AtomicFileContainerStorage(file), destroyKeyProvider)
                },
                resetNewContainerFiles = { resetNewSecretContainerFiles(dir) },
                openNewStore = openNewStoreOverride ?: {
                    KeystoreSecretStore(
                        storage = AtomicFileContainerStorage(file),
                        keyProvider = openKeyProvider,
                        strings = strings
                    )
                },
                legacyArtifactsPresent = { legacyReader.exists() },
                delaysMs = delaysMs,
                sleep = {},
                recordNonFatal = { _, _ -> }
            )
            return startup.start()
        }

        fun prefs(result: SecretStoreStartupResult): AppPreferences = AppPreferences(
            secretStore = result.secretStore,
            generalStore = generalStore,
            secureStorageError = result.error,
            initFailure = result.initFailure
        )
    }

    @Test
    fun migrationPendingFallback_blocksImportOfB_andNextLaunchMigratesA() {
        val general = InMemoryGeneralPrefsStore()
        general.putString(AppPreferences.KEY_ZOTERO_USER_ID, "111")
        general.putString(AppPreferences.KEY_ZOTERO_USERNAME, "alice")
        val dir = tempFolder.newFolder("m01-no-backup")
        val key = newSoftwareKey()

        // 1. First launch: the legacy container is present but its entries cannot be read now.
        val launch1 = Launch(
            generalStore = general,
            dir = dir,
            key = key,
            legacyReader = LegacyReader(present = true, entries = entriesA(), failReads = true)
        )
        val result1 = launch1.open()
        val failure1 = result1.initFailure
        assertNotNull("a migration that cannot read the legacy container must report an init failure", failure1)
        val initFailure1 = failure1!!
        assertTrue("the failure must be the migration-pending fallback", initFailure1.migrationPending)
        assertNull("a migration-pending fallback is not a pending-wipe reason", initFailure1.pendingWipe)
        assertEquals("the legacy container must not be destroyed when migration failed", 0, launch1.legacyDestroyerCalls[0])
        assertFalse("the new container must not be created by a failed migration", launch1.file.exists())
        val prefs1 = launch1.prefs(result1)
        assertNull("the fallback store holds no Zotero Key", prefs1.zoteroApiKey)

        // 2. The real flow refuses Bob's backup while the device is in the migration-pending fallback.
        val events = mutableListOf<String>()
        val payloadB = fullBackup()
        val planB = ConfigBackupManager.planImport(prefs1.zoteroUserId, prefs1.zoteroUsername, payloadB, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = prefs1,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), prefs1, TestProgressStore()),
            strings = strings,
            clearPreviousAccountData = { events += "clear-previous-account" }
        )
        val e = runBlocking { runCatching { flow.apply(planB, true) }.exceptionOrNull() }

        assertNotNull("the flow must not import B into a migration-pending fallback store: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals("the rejection must use the secure-storage blocked text", blockedText(), error.message)
        assertTrue("no effect may run for a blocked import, got events=$events", events.isEmpty())
        assertNull("the fallback must not receive B's Zotero Key", prefs1.zoteroApiKey)
        assertEquals("the old user id must be untouched", "111", prefs1.zoteroUserId)
        assertEquals("the old username must be untouched", "alice", prefs1.zoteroUsername)
        assertEquals("the legacy container must still be intact for the next launch", 0, launch1.legacyDestroyerCalls[0])
        assertFalse("the new container must still not exist", launch1.file.exists())
        assertFalse(
            "the migration-pending store cannot persist credentials",
            CredentialResilienceBridge.canPersistCredentials(prefs1)
        )

        // 3. The manager itself refuses the same store before any write.
        val direct = runCatching { ConfigBackupManager.apply(prefs1, payloadB, strings) }.exceptionOrNull()

        assertNotNull("the manager must also refuse a migration-pending store: $direct", direct)
        val directError = direct!!
        assertTrue(
            "the direct refusal must be a storage-lost exception, got ${directError.javaClass.name}",
            CredentialResilienceBridge.isStorageLost(directError)
        )
        assertEquals("the direct refusal must use the storage-lost text", lostText(), directError.message)
        assertNull("the direct apply must not write B's Key into the fallback", prefs1.zoteroApiKey)
        assertEquals("111", prefs1.zoteroUserId)
        assertEquals("alice", prefs1.zoteroUsername)
        assertEquals("the legacy container must still be intact", 0, launch1.legacyDestroyerCalls[0])
        assertFalse(launch1.file.exists())

        // 4. The next launch, with the legacy container readable again, migrates A and not B.
        val launch2 = Launch(
            generalStore = general,
            dir = dir,
            key = key,
            legacyReader = LegacyReader(present = true, entries = entriesA(), failReads = false)
        )
        val result2 = launch2.open()

        assertNull("the next launch must finish the migration without a failure", result2.initFailure)
        assertEquals("the next launch must migrate the legacy account", LegacyMigrationStatus.MIGRATED, result2.migrationStatus)
        val prefs2 = launch2.prefs(result2)
        assertEquals("the migrated Zotero Key is Alice's", "KEY_ALICE", prefs2.zoteroApiKey)
        assertEquals("111", prefs2.zoteroUserId)
        assertEquals("alice", prefs2.zoteroUsername)
        assertEquals("refresh-A", prefs2.oneDriveRefreshToken)
        assertEquals("alice@example.com", prefs2.oneDriveAccountEmail)
        assertEquals("Alice", prefs2.oneDriveAccountDisplayName)
        assertEquals("B's Key must never have reached the store", "KEY_ALICE", prefs2.zoteroApiKey)
        assertEquals("B's user id must never have reached the store", "111", prefs2.zoteroUserId)
    }

    @Test
    fun pendingWipeFallback_blocksImportAndLeavesIdentityAndFilesIntact() {
        val general = InMemoryGeneralPrefsStore()
        general.putBooleanDurable(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)
        general.putString(AppPreferences.KEY_ZOTERO_USER_ID, "111")
        general.putString(AppPreferences.KEY_ZOTERO_USERNAME, "alice")
        val dir = tempFolder.newFolder("m02-no-backup")
        val key = newSoftwareKey()
        val launch = Launch(
            generalStore = general,
            dir = dir,
            key = key,
            newDestroyerOverride = { ContainerDestruction(filesGone = false, keyDeleted = false) }
        )

        val result = launch.open()
        val failure = result.initFailure

        assertNotNull("an unfinished pending wipe must report an init failure", failure)
        val initFailure = failure!!
        assertEquals(
            "a pending wipe whose container still exists must be reported as still readable",
            AppPreferences.PendingWipe.CONTAINER_STILL_READABLE,
            initFailure.pendingWipe
        )
        assertNull("a pending-wipe fallback carries no key-init error type", initFailure.errorType)
        assertTrue("the recorded wipe must have been attempted at least once", launch.newDestroyerCalls[0] >= 1)
        assertFalse("the fallback must not create a new container", launch.file.exists())
        val prefs = launch.prefs(result)
        assertNull("the fallback store holds no Zotero Key", prefs.zoteroApiKey)

        val events = mutableListOf<String>()
        val payloadB = fullBackup()
        val planB = ConfigBackupManager.planImport(prefs.zoteroUserId, prefs.zoteroUsername, payloadB, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), prefs, TestProgressStore()),
            strings = strings,
            clearPreviousAccountData = { events += "clear-previous-account" }
        )
        val e = runBlocking { runCatching { flow.apply(planB, true) }.exceptionOrNull() }

        assertNotNull("the flow must not import B into a pending-wipe fallback store: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals("the rejection must use the secure-storage blocked text", blockedText(), error.message)
        assertTrue("no effect may run for a blocked import, got events=$events", events.isEmpty())
        assertEquals("the old user id must be untouched", "111", prefs.zoteroUserId)
        assertEquals("the old username must be untouched", "alice", prefs.zoteroUsername)
        assertNull("the fallback store must not receive B's Zotero Key", prefs.zoteroApiKey)
        assertFalse("the new container must still not exist", launch.file.exists())
        assertFalse(
            "the pending-wipe fallback cannot persist credentials",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
    }

    @Test
    fun initFallback_blocksImportAndLeavesIdentityIntact() {
        val general = InMemoryGeneralPrefsStore()
        general.putString(AppPreferences.KEY_ZOTERO_USER_ID, "111")
        general.putString(AppPreferences.KEY_ZOTERO_USERNAME, "alice")
        val dir = tempFolder.newFolder("m03-no-backup")
        val key = newSoftwareKey()
        val launch = Launch(
            generalStore = general,
            dir = dir,
            key = key,
            openNewStoreOverride = { throw IOException("keystore unavailable") },
            delaysMs = listOf(0L)
        )

        val result = launch.open()
        val failure = result.initFailure

        assertNotNull("a Keystore init failure must report an init failure", failure)
        val initFailure = failure!!
        assertTrue(
            "the init failure must carry the sanitized exception type name, got ${initFailure.errorType}",
            initFailure.errorType?.contains("IOException") == true
        )
        assertNull("an init failure is not a pending-wipe reason", initFailure.pendingWipe)
        assertFalse("an init failure is not a migration-pending failure", initFailure.migrationPending)
        assertFalse("the failed init must leave no new container", launch.file.exists())
        val prefs = launch.prefs(result)
        assertNull("the fallback store holds no Zotero Key", prefs.zoteroApiKey)

        val events = mutableListOf<String>()
        val payloadB = fullBackup()
        val planB = ConfigBackupManager.planImport(prefs.zoteroUserId, prefs.zoteroUsername, payloadB, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), prefs, TestProgressStore()),
            strings = strings,
            clearPreviousAccountData = { events += "clear-previous-account" }
        )
        val e = runBlocking { runCatching { flow.apply(planB, true) }.exceptionOrNull() }

        assertNotNull("the flow must not import B into an init-fallback store: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals("the rejection must use the secure-storage blocked text", blockedText(), error.message)
        assertTrue("no effect may run for a blocked import, got events=$events", events.isEmpty())
        assertEquals("the old user id must be untouched", "111", prefs.zoteroUserId)
        assertEquals("the old username must be untouched", "alice", prefs.zoteroUsername)
        assertNull("the fallback store must not receive B's Zotero Key", prefs.zoteroApiKey)
        assertFalse("the failed init must leave no new container", launch.file.exists())
        assertFalse(
            "the init-fallback store cannot persist credentials",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
    }

    @Test
    fun runtimeDegradedStore_blocksImportAndLeavesIdentityIntact() {
        val base = InMemoryGeneralPrefsStore()
        base.putString(AppPreferences.KEY_ZOTERO_USER_ID, "111")
        base.putString(AppPreferences.KEY_ZOTERO_USERNAME, "alice")
        val fake = PersistentFakeSecretStore(strings)
        fake.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "KEY_ALICE")
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, "refresh-A")
        val general = TestGeneralPrefsStore(base)
        val prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()
        fake.getFailure = { key ->
            if (key == AppPreferences.SECRET_ZOTERO_API_KEY) AEADBadTagException("bad tag") else null
        }
        assertNull("a confirmed-corrupt read yields no Zotero Key and downgrades the store", prefs.zoteroApiKey)

        val events = mutableListOf<String>()
        val payload = ConfigBackupPayload(
            zotero = sameAccountZotero(apiKey = "KEY_NEW"),
            oneDrive = bobOneDriveBackup(),
            preferences = null
        )
        val plan = ConfigBackupManager.planImport(prefs.zoteroUserId, prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), prefs, TestProgressStore()),
            strings = strings,
            clearPreviousAccountData = { events += "clear-previous-account" }
        )
        val e = runBlocking { runCatching { flow.apply(plan, true) }.exceptionOrNull() }

        assertNotNull("the flow must not import into a runtime-degraded store: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals("the rejection must use the secure-storage blocked text", blockedText(), error.message)
        assertTrue("no effect may run for a blocked import, got events=$events", events.isEmpty())
        assertEquals("the old user id must be untouched", "111", prefs.zoteroUserId)
        assertEquals("the old username must be untouched", "alice", prefs.zoteroUsername)
        assertNull("the degraded store must not receive the new Zotero Key", prefs.zoteroApiKey)
        assertFalse(
            "the runtime-degraded store cannot persist credentials",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
    }

    @Test
    fun healthyPersistentStartup_importsFullBackupAndSurvivesReopen() {
        val general = InMemoryGeneralPrefsStore()
        general.putString(AppPreferences.KEY_ZOTERO_USER_ID, "111")
        general.putString(AppPreferences.KEY_ZOTERO_USERNAME, "alice")
        general.putBoolean(AppPreferences.KEY_ZOTERO_READ_ONLY_VERIFIED, false)
        val dir = tempFolder.newFolder("m05-no-backup")
        val key = newSoftwareKey()
        val launch1 = Launch(generalStore = general, dir = dir, key = key)

        val result1 = launch1.open()

        assertNull("a healthy first launch must not report an init failure", result1.initFailure)
        assertEquals(
            "no legacy container means NO_LEGACY",
            LegacyMigrationStatus.NO_LEGACY,
            result1.migrationStatus
        )
        val prefs1 = launch1.prefs(result1)
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = sameAccountZotero(apiKey = "KEY_ALICE_ROTATED"))
        val plan = ConfigBackupManager.planImport(prefs1.zoteroUserId, prefs1.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = prefs1,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), prefs1, TestProgressStore()),
            strings = strings
        )

        val outcome = runBlocking { flow.apply(plan, true) }

        val applied = outcome as? ConfigBackupImportOutcome.Applied
        assertNotNull("a healthy persistent store must apply the full backup, got $outcome", applied)
        val report = applied!!.report
        assertTrue("report.restoredZotero", report.restoredZotero)
        assertTrue("report.restoredOneDrive", report.restoredOneDrive)
        assertTrue("report.restoredPreferences", report.restoredPreferences)
        assertEquals(
            "the flow must adopt the restored session around the write",
            listOf("sign-out-onedrive", "adopt-begin", "adopt-end"),
            events
        )
        assertEquals("KEY_ALICE_ROTATED", prefs1.zoteroApiKey)
        assertEquals("111", prefs1.zoteroUserId)
        assertEquals("alice", prefs1.zoteroUsername)
        assertTrue(prefs1.zoteroReadOnlyVerified)
        assertEquals("backup-client", prefs1.oneDriveClientId)
        assertEquals("New/storage", prefs1.oneDriveBasePath)
        assertNull(prefs1.oneDriveAccessToken)
        assertEquals(0L, prefs1.oneDriveTokenExpiresAt)
        assertEquals("backup-refresh", prefs1.oneDriveRefreshToken)
        assertEquals("bob@example.com", prefs1.oneDriveAccountEmail)
        assertEquals("Bob", prefs1.oneDriveAccountDisplayName)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs1.oneDriveScopeStatus)
        assertTrue(prefs1.showAutoTags)
        assertEquals("a healthy import must not destroy the container", 0, launch1.newDestroyerCalls[0])
        assertTrue(
            "all credential writes of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs1)
        )
        assertTrue(
            "the healthy store must remain persistable after the import",
            CredentialResilienceBridge.canPersistCredentials(prefs1)
        )

        val launch2 = Launch(generalStore = general, dir = dir, key = key)
        val result2 = launch2.open()

        assertNull("reopening the container must not report an init failure", result2.initFailure)
        assertEquals(
            "reopening an existing container still has no legacy source",
            LegacyMigrationStatus.NO_LEGACY,
            result2.migrationStatus
        )
        assertEquals("reopening a healthy container destroys nothing", 0, launch2.newDestroyerCalls[0])
        val prefs2 = launch2.prefs(result2)
        assertEquals("KEY_ALICE_ROTATED", prefs2.zoteroApiKey)
        assertEquals("backup-refresh", prefs2.oneDriveRefreshToken)
        assertEquals("bob@example.com", prefs2.oneDriveAccountEmail)
        assertEquals("Bob", prefs2.oneDriveAccountDisplayName)
        assertTrue("the preference written by the import must survive the reopen", prefs2.showAutoTags)
        assertNull("the reopened store must be healthy", prefs2.secureStorageError)
        assertTrue(prefs2.isSecureStorageAvailable)
    }

    @Test
    fun pendingRollbackWipeRecordIsHonouredByRealStartupAndDestroysNewContainer() {
        val general = InMemoryGeneralPrefsStore()
        val dir = tempFolder.newFolder("m06-no-backup")
        val key = newSoftwareKey()

        // 1. A healthy launch writes new credentials into a real container.
        val launch1 = Launch(generalStore = general, dir = dir, key = key)
        val result1 = launch1.open()

        assertNull("the first healthy launch must not report an init failure", result1.initFailure)
        assertEquals(LegacyMigrationStatus.NO_LEGACY, result1.migrationStatus)
        assertTrue(
            "creating the fresh container must create the new master key",
            launch1.openKeyProvider.loadOrCreateCalls >= 1
        )
        val prefs1 = launch1.prefs(result1)
        prefs1.zoteroApiKey = "KEY_BOB"
        prefs1.oneDriveRefreshToken = "backup-refresh"
        prefs1.oneDriveAccountEmail = "bob@example.com"
        prefs1.oneDriveTokenExpiresAt = 1_234L
        assertEquals("KEY_BOB", prefs1.zoteroApiKey)
        assertEquals("backup-refresh", prefs1.oneDriveRefreshToken)
        assertEquals("bob@example.com", prefs1.oneDriveAccountEmail)
        assertEquals(1_234L, prefs1.oneDriveTokenExpiresAt)
        val file = launch1.file
        assertTrue(
            "writing new credentials must create the encrypted container file on disk",
            file.isFile && file.length() > 0L
        )

        // 2. A rollback that could not finish its restore records the pending wipe and leaves the
        //    old identity in place; the next launch must destroy the container before opening it.
        general.putBooleanDurable(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)
        general.putString(AppPreferences.KEY_ZOTERO_USER_ID, "111")
        general.putString(AppPreferences.KEY_ZOTERO_USERNAME, "alice")
        general.putBoolean(AppPreferences.KEY_ZOTERO_READ_ONLY_VERIFIED, false)

        val launch2 = Launch(generalStore = general, dir = dir, key = key)
        val result2 = launch2.open()

        assertTrue("the next launch must run the pending container wipe", launch2.newDestroyerCalls[0] >= 1)
        assertTrue(
            "the pending wipe must delete the new master key alias",
            launch2.destroyKeyProvider.deleteCalls >= 1
        )
        assertFalse("the pending wipe must delete the container file", file.exists())
        assertFalse(
            "the pending wipe record must be cleared once the container is gone",
            general.getBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, false)
        )
        assertNull("the wipe launch must finish with a healthy store", result2.initFailure)
        assertEquals(
            "a container destroyed before opening is a clean launch with no legacy source",
            LegacyMigrationStatus.NO_LEGACY,
            result2.migrationStatus
        )
        assertTrue(
            "the fresh empty container must create the new master key rather than reuse the deleted one",
            launch2.openKeyProvider.loadOrCreateCalls >= 1
        )
        assertNull(
            "the destroyed Zotero Key must not be readable from the new container",
            result2.secretStore.getString(AppPreferences.SECRET_ZOTERO_API_KEY)
        )
        assertNull(
            "the destroyed refresh token must not be readable from the new container",
            result2.secretStore.getString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN)
        )
        assertNull(
            "the destroyed account email must not be readable from the new container",
            result2.secretStore.getString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL)
        )
        assertEquals(
            "the destroyed expiry must read back as the default",
            0L,
            result2.secretStore.getLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, 0L)
        )
        val prefs2 = launch2.prefs(result2)
        assertNull("the preferences must not see the destroyed Zotero Key", prefs2.zoteroApiKey)
        assertNull("the preferences must not see the destroyed refresh token", prefs2.oneDriveRefreshToken)
        assertEquals("the old user id must be preserved", "111", prefs2.zoteroUserId)
        assertEquals("the old username must be preserved", "alice", prefs2.zoteroUsername)
        assertFalse("the old read-only flag must be preserved", prefs2.zoteroReadOnlyVerified)
        assertNotNull(
            "saving another account's Key must still ask for the switch confirmation",
            ZoteroAccountSwitchPolicy.between(prefs2.zoteroUserId, prefs2.zoteroUsername, "222", "bob")
        )
        assertNull(
            "saving the old account's Key must not trigger a switch",
            ZoteroAccountSwitchPolicy.between(prefs2.zoteroUserId, prefs2.zoteroUsername, "111", "alice")
        )
    }
}
