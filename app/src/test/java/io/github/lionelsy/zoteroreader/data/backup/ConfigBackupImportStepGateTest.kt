package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressItemRow
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.CredentialResilienceBridge
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.PendingContainerWipe
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.TestGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.persistentPrefs
import io.github.lionelsy.zoteroreader.ui.ConfigBackupImportFlow
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/**
 * Behaviour of the persistence gates of [ConfigBackupImportStep] and of the real
 * [ConfigBackupImportFlow] wiring: a fail-closed default, the pre-write predicate at CP-S0/CP-S1
 * and CP-S1b, the post-write predicate at CP-S2/CP-S2'/CP-S3, the storage-lost text mapping
 * (after-clear only once the wipe returned), and the event order of the account-switch, sign-out
 * and adopt effects.
 */
class ConfigBackupImportStepGateTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()

    private fun blockedText(): String =
        CredentialResilienceBridge.resourceString(strings, "viewmodel_config_import_blocked_secure_storage")

    private fun lostText(): String =
        CredentialResilienceBridge.resourceString(strings, "settings_backup_import_storage_lost")

    private fun afterClearText(): String =
        CredentialResilienceBridge.resourceString(strings, "settings_backup_import_storage_lost_after_clear")

    private fun pendingProgressFile(): File = File(tempFolder.root, "imported-reading-progress.json")

    private fun stepApplyOutcome(
        step: ConfigBackupImportStep,
        plan: ConfigBackupImportPlan,
        confirmedAccountSwitch: Boolean
    ): Throwable? = runBlocking {
        runCatching { step.apply(plan, confirmedAccountSwitch) }.exceptionOrNull()
    }

    private fun flowApplyOutcome(
        flow: ConfigBackupImportFlow,
        plan: ConfigBackupImportPlan,
        confirmedAccountSwitch: Boolean
    ): Throwable? = runBlocking {
        runCatching { flow.apply(plan, confirmedAccountSwitch) }.exceptionOrNull()
    }

    @Test
    fun fourArgumentStepDefaultsFailClosedBeforeAnySideEffect() {
        val events = mutableListOf<String>()
        val effects = ConfigBackupImportEffects(
            clearPreviousAccountData = { events += "clear" },
            signOutOneDrive = { events += "sign-out" },
            writeConfiguration = {
                events += "write"
                ConfigBackupApplyReport(
                    restoredZotero = true,
                    restoredOneDrive = true,
                    restoredPreferences = true
                )
            },
            adoptRestoredOneDriveSession = { write ->
                events += "adopt-begin"
                val result = write()
                events += "adopt-end"
                result
            },
            restoreReadingProgress = {
                events += "progress"
                ReadingProgressRestoreReport.NotIncluded
            }
        )
        val step = ConfigBackupImportStep(
            currentUserId = { "111" },
            currentUsername = { "alice" },
            effects = effects,
            strings = strings
        )
        val payload = fullBackup(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport("111", "alice", payload, strings)

        val e = stepApplyOutcome(step, plan, confirmedAccountSwitch = true)

        assertNotNull("a step built with only four arguments must fail closed, not apply: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals("the rejection must use the secure-storage blocked text", blockedText(), error.message)
        assertTrue(
            "CP-S0 must run before any side effect, got events=$events",
            events.isEmpty()
        )
    }

    @Test
    fun stepWithDefaultAllPredicate_blocksAfterWriteCheck() {
        val events = mutableListOf<String>()
        val effects = ConfigBackupImportEffects(
            clearPreviousAccountData = { events += "clear" },
            signOutOneDrive = { events += "sign-out" },
            writeConfiguration = {
                events += "write"
                ConfigBackupApplyReport(
                    restoredZotero = true,
                    restoredOneDrive = false,
                    restoredPreferences = false
                )
            },
            adoptRestoredOneDriveSession = { write ->
                events += "adopt-begin"
                val result = write()
                events += "adopt-end"
                result
            },
            restoreReadingProgress = {
                events += "progress"
                ReadingProgressRestoreReport.NotIncluded
            }
        )
        val step = CredentialResilienceBridge.stepWithDefaultAll(
            { "111" },
            { "alice" },
            effects,
            strings,
            { true }
        )
        val payload = ConfigBackupPayload(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport("111", "alice", payload, strings)

        val e = stepApplyOutcome(step, plan, confirmedAccountSwitch = false)

        assertNotNull("the default post-write predicate must fail closed after the write: $e", e)
        val error = e!!
        assertTrue(
            "the failure must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals("the failure must use the storage-lost text", lostText(), error.message)
        assertEquals("only the write may have run before CP-S2'", listOf("write"), events)
        assertFalse(
            "CP-S2' throws a plain ConfigBackupException, not a storage-lost one",
            CredentialResilienceBridge.isStorageLost(error)
        )
    }

    @Test
    fun stepUsesCanPersistAtCpS0_notOnlyThePostWritePredicate() {
        val events = mutableListOf<String>()
        val effects = ConfigBackupImportEffects(
            clearPreviousAccountData = { events += "clear" },
            signOutOneDrive = { events += "sign-out" },
            writeConfiguration = {
                events += "write"
                ConfigBackupApplyReport(
                    restoredZotero = true,
                    restoredOneDrive = true,
                    restoredPreferences = true
                )
            },
            adoptRestoredOneDriveSession = { write ->
                events += "adopt-begin"
                val result = write()
                events += "adopt-end"
                result
            },
            restoreReadingProgress = {
                events += "progress"
                ReadingProgressRestoreReport.NotIncluded
            }
        )
        val step = CredentialResilienceBridge.stepWithGates(
            { "111" },
            { "alice" },
            effects,
            strings,
            { false },
            { true }
        )
        val payload = fullBackup(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport("111", "alice", payload, strings)

        val e = stepApplyOutcome(step, plan, confirmedAccountSwitch = false)

        assertNotNull("CP-S0 must block when only the write-time predicate is false: $e", e)
        val error = e!!
        assertTrue(
            "the failure must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals("the CP-S0 text must be the secure-storage blocked text", blockedText(), error.message)
        assertTrue(
            "CP-S0 must run before any side effect, got events=$events",
            events.isEmpty()
        )
    }

    @Test
    fun consentIsCheckedBeforeTheGateAndPredicateIsNotEvaluated() {
        val events = mutableListOf<String>()
        var canPersistCalls = 0
        val effects = ConfigBackupImportEffects(
            clearPreviousAccountData = { events += "clear" },
            signOutOneDrive = { events += "sign-out" },
            writeConfiguration = {
                events += "write"
                ConfigBackupApplyReport(
                    restoredZotero = true,
                    restoredOneDrive = true,
                    restoredPreferences = true
                )
            },
            adoptRestoredOneDriveSession = { write ->
                events += "adopt-begin"
                val result = write()
                events += "adopt-end"
                result
            },
            restoreReadingProgress = {
                events += "progress"
                ReadingProgressRestoreReport.NotIncluded
            }
        )
        val step = CredentialResilienceBridge.stepWithGates(
            { "111" },
            { "alice" },
            effects,
            strings,
            { canPersistCalls++; false },
            { true }
        )
        val plan = ConfigBackupManager.planImport("111", "alice", fullBackup(), strings)

        val outcome = runBlocking { step.apply(plan, confirmedAccountSwitch = false) }

        assertEquals(
            "an unconfirmed account switch must be answered before any gate runs",
            ConfigBackupImportOutcome.NeedsAccountSwitchConfirmation,
            outcome
        )
        assertEquals("the persistence predicate must not be evaluated before consent is known", 0, canPersistCalls)
        assertTrue("no effect may run before consent is known, got events=$events", events.isEmpty())
    }

    @Test
    fun flow_purePreferencesBackup_onInMemoryStore_isBlockedBeforeAnyEffect() {
        val prefs = AppPreferences.createForTesting(strings = strings)
        val events = mutableListOf<String>()
        val payload = ConfigBackupPayload(
            preferences = PreferencesConfigBackup(showAutoTags = true)
        )
        val plan = ConfigBackupManager.planImport(prefs.zoteroUserId, prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        val store = TestProgressStore()
        val flow = backupImportFlow(
            prefs = prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), prefs, store),
            strings = strings,
            clearPreviousAccountData = { events += "clear-previous-account" }
        )

        val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = false)

        assertNotNull("the real flow must block a pure-preferences import on a memory-only store: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals("the rejection must use the secure-storage blocked text", blockedText(), error.message)
        assertFalse("a rejected import must not change showAutoTags", prefs.showAutoTags)
        assertTrue("no effect may run for a blocked pure-preferences import, got events=$events", events.isEmpty())
    }

    @Test
    fun flowWithHealthyPersistentStore_appliesAllSectionsAndRestoresProgress() {
        val f = OldStateFixture(strings)
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport(f.prefs.zoteroUserId, f.prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        val store = TestProgressStore()
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, store),
            strings = strings
        )

        val outcome = runBlocking { flow.apply(plan, confirmedAccountSwitch = true) }

        val applied = outcome as? ConfigBackupImportOutcome.Applied
        assertNotNull("a healthy persistent store must apply the backup, got $outcome", applied)
        val report = applied!!.report
        assertTrue("report.restoredZotero", report.restoredZotero)
        assertTrue("report.restoredOneDrive", report.restoredOneDrive)
        assertTrue("report.restoredPreferences", report.restoredPreferences)
        assertFalse("a same-account import clears no local data", report.clearedPreviousAccountData)
        assertEquals(
            "the flow must sign the old session out and adopt the restored one around the write",
            listOf("sign-out-onedrive", "adopt-begin", "adopt-end"),
            events
        )
        assertEquals("KEY_BOB", f.prefs.zoteroApiKey)
        assertEquals(OldAccountState.USER_ID, f.prefs.zoteroUserId)
        assertEquals(OldAccountState.USERNAME, f.prefs.zoteroUsername)
        assertTrue(f.prefs.zoteroReadOnlyVerified)
        assertEquals("backup-client", f.prefs.oneDriveClientId)
        assertEquals("New/storage", f.prefs.oneDriveBasePath)
        assertNull(f.prefs.oneDriveAccessToken)
        assertEquals(0L, f.prefs.oneDriveTokenExpiresAt)
        assertEquals("backup-refresh", f.prefs.oneDriveRefreshToken)
        assertEquals("bob@example.com", f.prefs.oneDriveAccountEmail)
        assertEquals("Bob", f.prefs.oneDriveAccountDisplayName)
        assertEquals(io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus.UNVERIFIED, f.prefs.oneDriveScopeStatus)
        assertTrue(f.prefs.showAutoTags)
        assertTrue(
            "every credential write of the flow import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
        assertTrue(
            "the flow must leave a healthy store persistable",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
    }

    @Test
    fun flow_blocksWhenOnlyTheWriteTimePredicateIsFalse() {
        val f = OldStateFixture(strings)
        f.fake.getFailure = { key ->
            if (key == AppPreferences.SECRET_ZOTERO_API_KEY) IOException("read busy") else null
        }
        assertNull("a transient read failure yields no Zotero Key", f.prefs.zoteroApiKey)
        f.fake.clearLogs()
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport(f.prefs.zoteroUserId, f.prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, TestProgressStore()),
            strings = strings,
            clearPreviousAccountData = { events += "clear-previous-account" }
        )

        val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = true)

        assertNotNull("the flow must block while a transient read error blocks persistence: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals("CP-S0 must use the secure-storage blocked text", blockedText(), error.message)
        assertTrue("no effect may run when CP-S0 blocks, got events=$events", events.isEmpty())
        assertTrue(
            "CP-S0 must block before any delegate write",
            f.fake.putStringCalls.isEmpty()
        )
        assertTrue(
            "CP-S0 must block before any preference write, got ${f.general.writeLog}",
            f.general.writeLog.isEmpty()
        )
    }

    @Test
    fun flow_afterClearLosesPersistence_throwsAfterClearMessageBeforeSignOut() {
        val f = OldStateFixture(strings)
        val events = mutableListOf<String>()
        val payload = fullBackup()
        val plan = ConfigBackupManager.planImport(f.prefs.zoteroUserId, f.prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, TestProgressStore()),
            strings = strings,
            clearPreviousAccountData = {
                events += "clear-previous-account"
                f.fake.persistent = false
            }
        )

        val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = true)

        assertNotNull("losing persistence during the clear must fail the import: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals(
            "after a completed clear the failure must use the after-clear text",
            afterClearText(),
            error.message
        )
        assertEquals(
            "CP-S1 must stop before the sign-out, adopt or write",
            listOf("clear-previous-account"),
            events
        )
        assertEquals("the old user id must be untouched", OldAccountState.USER_ID, f.prefs.zoteroUserId)
        assertEquals("the old username must be untouched", OldAccountState.USERNAME, f.prefs.zoteroUsername)
        assertEquals("the old Zotero Key must be untouched", OldAccountState.API_KEY, f.prefs.zoteroApiKey)
    }

    @Test
    fun flow_signOutThatDegradesTheStore_reportsStorageLostNotBlocked() {
        val f = OldStateFixture(strings)
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport(f.prefs.zoteroUserId, f.prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, TestProgressStore()),
            strings = strings,
            signOutOneDrive = {
                events += "sign-out-onedrive"
                f.fake.removeFailure = { keys ->
                    if (keys.contains(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN)) {
                        IOException("disk refuses removal")
                    } else {
                        null
                    }
                }
                CredentialResilienceBridge.resilientStore(f.prefs).removeCredentials(
                    AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN,
                    AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN,
                    AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL,
                    AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME
                )
                Unit
            }
        )

        val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = true)

        assertNotNull("a sign-out that degrades the store must fail the import: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals(
            "CP-S1b must report storage lost (not the entry-gate blocked text)",
            lostText(),
            error.message
        )
        assertFalse(
            "CP-S1b throws a plain ConfigBackupException, not a storage-lost one",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals(
            "CP-S1b must stop after the sign-out and before adopt or write",
            listOf("sign-out-onedrive"),
            events
        )
        assertEquals("the old user id must be untouched", OldAccountState.USER_ID, f.prefs.zoteroUserId)
        assertEquals("the old username must be untouched", OldAccountState.USERNAME, f.prefs.zoteroUsername)
        assertFalse(
            "the degraded store cannot persist writes",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertFalse(
            "the degraded store has not persisted its writes",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
    }

    @Test
    fun flow_whenStorageDegradesInsideAdoptAfterTheWrite_throwsAtCpS2WithoutProgress() {
        val f = OldStateFixture(strings)
        val events = mutableListOf<String>()
        val store = TestProgressStore()
        store.items["ITEM1"] = ReadingProgressItemRow("ITEM1", isRead = false, lastReadAt = 0L)
        val payload = fullBackup(
            zotero = sameAccountZotero(),
            progress = ReadingProgressConfigBackup(
                items = listOf(ReadingProgressItem("ITEM1", r = true, t = 1_000L))
            )
        )
        val plan = ConfigBackupManager.planImport(f.prefs.zoteroUserId, f.prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        auth.afterRestore = {
            f.fake.writeFailure = { _, _ -> AEADBadTagException("bad") }
            runCatching { f.prefs.oneDrivePkceCodeVerifier = "degrade-in-adopt" }
            Unit
        }
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, store) { _, _ ->
                events += "groups-published"
            },
            strings = strings
        )

        val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = true)

        assertNotNull("a runtime downgrade inside adopt must fail the import at CP-S2: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals("CP-S2 must use the storage-lost text", lostText(), error.message)
        assertFalse(
            "CP-S2 throws a plain ConfigBackupException, not a storage-lost one",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals(
            "CP-S2 must stop before the progress restore",
            listOf("sign-out-onedrive", "adopt-begin", "adopt-end"),
            events
        )
        assertFalse(
            "the real writer gate must stop before the progress row is written",
            store.items["ITEM1"]?.isRead == true
        )
        assertTrue(
            "the progress restore must not write the imported item",
            store.itemWrites.isEmpty()
        )
        assertFalse(
            "the degraded store cannot persist writes",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertFalse(
            "the degraded store has not persisted its writes",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
        assertEquals(
            "the Manager write must already have replaced the Zotero Key on disk before CP-S2",
            "KEY_BOB",
            f.fake.peekString(AppPreferences.SECRET_ZOTERO_API_KEY)
        )
        assertTrue(
            "the Manager write must already have changed the read-only flag before CP-S2, got ${f.general.writeLog}",
            f.general.writeLog.contains("putBoolean:zotero_read_only_verified=true")
        )
        assertEquals(
            "the backup uses the same account, so the user id is the old value for both old and new config",
            OldAccountState.USER_ID,
            f.prefs.zoteroUserId
        )
        assertEquals(
            "the backup uses the same account, so the username is the old value for both old and new config",
            OldAccountState.USERNAME,
            f.prefs.zoteroUsername
        )
    }

    @Test
    fun cpS1bCancellationAfterParkedRemovalRecordsMarkerAndRethrows() {
        val variants = listOf<Triple<String, Boolean?, Boolean>>(
            Triple("marker-recorded", true, true),
            Triple("marker-record-failed", false, true),
            Triple("healthy-cancel", null, false)
        )
        for ((label, recordedResult, markNotPersistable) in variants) {
            val events = mutableListOf<String>()
            var persistable = true
            var recordCalls = 0
            val effects = ConfigBackupImportEffects(
                clearPreviousAccountData = { events += "clear" },
                signOutOneDrive = {
                    events += "sign-out"
                    if (markNotPersistable) persistable = false
                    throw CancellationException("import cancelled after sign-out parked removals")
                },
                writeConfiguration = {
                    events += "write"
                    ConfigBackupApplyReport(
                        restoredZotero = true,
                        restoredOneDrive = true,
                        restoredPreferences = true
                    )
                },
                adoptRestoredOneDriveSession = { write ->
                    events += "adopt"
                    write()
                },
                restoreReadingProgress = {
                    events += "progress"
                    ReadingProgressRestoreReport.NotIncluded
                },
                recordPendingImportRollbackWipe = {
                    recordCalls++
                    events += "record-marker"
                    recordedResult == true
                }
            )
            val step = ConfigBackupImportStep(
                currentUserId = { OldAccountState.USER_ID },
                currentUsername = { OldAccountState.USERNAME },
                effects = effects,
                strings = strings,
                canPersist = { persistable },
                allCredentialWritesPersisted = { persistable }
            )
            val payload = fullBackup(zotero = sameAccountZotero())
            val plan = ConfigBackupManager.planImport(
                OldAccountState.USER_ID,
                OldAccountState.USERNAME,
                payload,
                strings
            )
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            try {
                val e = stepApplyOutcome(step, plan, confirmedAccountSwitch = true)
                val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()

                assertTrue(
                    "[$label] cancellation must propagate unchanged, got ${e?.javaClass?.name}",
                    e is CancellationException
                )
                if (!markNotPersistable) {
                    assertEquals(
                        "[$label] a healthy cancellation must not attempt to record the marker",
                        0,
                        recordCalls
                    )
                    assertEquals(
                        "[$label] a healthy cancellation must stop after the sign-out",
                        listOf("sign-out"),
                        events
                    )
                    assertFalse(
                        "[$label] a healthy cancellation must not emit the failure diagnostic, got $recentNonFatals",
                        recentNonFatals.any { it.contains("[config_backup_sign_out_wipe_record]") }
                    )
                } else {
                    assertEquals("[$label] the marker effect must be attempted once", 1, recordCalls)
                    assertEquals(
                        "[$label] the cancelled sign-out must stop before adopt, write or progress",
                        listOf("sign-out", "record-marker"),
                        events
                    )
                    if (recordedResult == true) {
                        assertFalse(
                            "[$label] a recorded marker must not emit the failure diagnostic, got $recentNonFatals",
                            recentNonFatals.any { it.contains("[config_backup_sign_out_wipe_record]") }
                        )
                    } else {
                        assertTrue(
                            "[$label] a failed marker record must emit the fixed sanitized diagnostic, got $recentNonFatals",
                            recentNonFatals.any {
                                it.contains("[config_backup_sign_out_wipe_record]") &&
                                    it.contains("config backup import: pending container wipe record was not written")
                            }
                        )
                    }
                }
            } finally {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
            }
        }
    }

    @Test
    fun cpS1bEffectFailureAndDefaultRecordAreHandledSafely() {
        val variants = listOf<Triple<String, Boolean, (() -> Boolean)?>>(
            Triple("effect-throws", true, { throw IllegalStateException("disk full") }),
            Triple("effect-default", false, null)
        )
        for ((label, shouldDiagnose, recordEffect) in variants) {
            val events = mutableListOf<String>()
            var persistable = true
            val baseEffects = ConfigBackupImportEffects(
                clearPreviousAccountData = { events += "clear" },
                signOutOneDrive = {
                    events += "sign-out"
                    persistable = false
                },
                writeConfiguration = {
                    events += "write"
                    ConfigBackupApplyReport(
                        restoredZotero = true,
                        restoredOneDrive = true,
                        restoredPreferences = true
                    )
                },
                adoptRestoredOneDriveSession = { write ->
                    events += "adopt"
                    write()
                },
                restoreReadingProgress = {
                    events += "progress"
                    ReadingProgressRestoreReport.NotIncluded
                },
                recordPendingImportRollbackWipe = recordEffect ?: { true }
            )
            val step = ConfigBackupImportStep(
                currentUserId = { OldAccountState.USER_ID },
                currentUsername = { OldAccountState.USERNAME },
                effects = if (recordEffect == null) {
                    ConfigBackupImportEffects(
                        clearPreviousAccountData = baseEffects.clearPreviousAccountData,
                        signOutOneDrive = baseEffects.signOutOneDrive,
                        writeConfiguration = baseEffects.writeConfiguration,
                        adoptRestoredOneDriveSession = baseEffects.adoptRestoredOneDriveSession,
                        restoreReadingProgress = baseEffects.restoreReadingProgress
                    )
                } else {
                    baseEffects
                },
                strings = strings,
                canPersist = { persistable },
                allCredentialWritesPersisted = { persistable }
            )
            val payload = fullBackup(zotero = sameAccountZotero())
            val plan = ConfigBackupManager.planImport(
                OldAccountState.USER_ID,
                OldAccountState.USERNAME,
                payload,
                strings
            )
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            try {
                val e = stepApplyOutcome(step, plan, confirmedAccountSwitch = true)
                val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()

                assertNotNull("[$label] CP-S1b must reject the import: $e", e)
                val error = e!!
                assertTrue(
                    "[$label] CP-S1b must be a ConfigBackupException, got ${error.javaClass.name}",
                    error is ConfigBackupException
                )
                assertEquals("[$label] CP-S1b must use the storage-lost text", lostText(), error.message)
                assertFalse(
                    "[$label] CP-S1b throws a plain ConfigBackupException, not a storage-lost one",
                    CredentialResilienceBridge.isStorageLost(error)
                )
                assertEquals(
                    "[$label] CP-S1b must stop after the sign-out and before adopt or write",
                    listOf("sign-out"),
                    events
                )
                assertFalse(
                    "[$label] the effect failure must not leak its raw message",
                    recentNonFatals.joinToString("\n").contains("disk full")
                )
                if (shouldDiagnose) {
                    assertTrue(
                        "[$label] the throwing effect must produce the fixed sanitized diagnostic, got $recentNonFatals",
                        recentNonFatals.any {
                            it.contains("[config_backup_sign_out_wipe_record]") &&
                                it.contains("config backup import: pending container wipe record was not written")
                        }
                    )
                } else {
                    assertFalse(
                        "[$label] the default no-op effect must not emit the failure diagnostic, got $recentNonFatals",
                        recentNonFatals.any { it.contains("[config_backup_sign_out_wipe_record]") }
                    )
                }
            } finally {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
            }
        }
    }

    @Test
    fun flow_signOutDegradeWithExternalWipeMarker_neverTouchesTheMarker() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        val markerCalls = mutableListOf<Pair<String, Boolean>>()
        val general = TestGeneralPrefsStore(
            base = base,
            durableBooleanResult = { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY) markerCalls += key to value
                null
            }
        )
        val prefs = persistentPrefs(strings, fake, general)
        // Seed an external/degraded marker after construction, so the in-process import flag stays
        // false and CP-S0 can pass; only the store's degraded sign-out reaches CP-S1b.
        general.putBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)
        markerCalls.clear()
        fake.clearLogs()
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport(prefs.zoteroUserId, prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), prefs, TestProgressStore()),
            strings = strings,
            signOutOneDrive = {
                events += "sign-out-onedrive"
                fake.removeFailure = { keys ->
                    if (keys.contains(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN)) {
                        IOException("disk refuses removal")
                    } else {
                        null
                    }
                }
                CredentialResilienceBridge.resilientStore(prefs).removeCredentials(
                    AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN,
                    AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN,
                    AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL,
                    AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME
                )
                Unit
            }
        )

        val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = true)

        assertNotNull("a degraded sign-out must fail the import: $e", e)
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${e!!.javaClass.name}",
            e is ConfigBackupException
        )
        assertEquals("CP-S1b must use the storage-lost text", lostText(), e.message)
        assertEquals(
            "CP-S1b must stop after the degraded sign-out and before adopt or write",
            listOf("sign-out-onedrive"),
            events
        )
        assertTrue(
            "CP-S1b must leave an external/degraded marker untouched when nothing is parked, got $markerCalls",
            markerCalls.isEmpty()
        )
        assertTrue(
            "the external/degraded marker must stay recorded",
            CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
        )
        assertFalse(CredentialResilienceBridge.canPersistCredentials(prefs))
        assertFalse(
            "the degraded store has not persisted its writes",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
    }

    @Test
    fun flow_signOutParkedAfterAccountSwitch_usesAfterClearTextAndRecordsWipeMarker() {
        val f = OldStateFixture(strings)
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = bobZoteroBackup())
        val plan = ConfigBackupManager.planImport(f.prefs.zoteroUserId, f.prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, TestProgressStore()),
            strings = strings,
            clearPreviousAccountData = { events += "clear-previous-account" },
            signOutOneDrive = {
                events += "sign-out-onedrive"
                f.fake.removeFailure = { keys ->
                    if (keys.any { it == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN }) {
                        IOException("disk busy")
                    } else {
                        null
                    }
                }
                f.prefs.clearOneDriveSession()
            }
        )

        val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = true)

        assertNotNull("a parked sign-out after an account switch must fail the import: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals(
            "a switch that already cleared the old library must use the after-clear text",
            afterClearText(),
            error.message
        )
        assertFalse(
            "CP-S1b throws a plain ConfigBackupException, not a storage-lost one",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals(
            "CP-S1b must stop after clearing and signing out, before adopt or write",
            listOf("clear-previous-account", "sign-out-onedrive"),
            events
        )
        assertTrue(
            "the parked sign-out must record the pending container wipe marker",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertFalse(
            "the marker must block further persistence",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertEquals(
            "the old refresh token must still be on the simulated disk",
            OldAccountState.REFRESH_TOKEN,
            f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN)
        )
        assertEquals("the old user id must be untouched", OldAccountState.USER_ID, f.prefs.zoteroUserId)
        assertEquals("the old username must be untouched", OldAccountState.USERNAME, f.prefs.zoteroUsername)
    }

    @Test
    fun flow_cancelledHealthySignOutDoesNotRecordMarker() {
        val f = OldStateFixture(strings)
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport(
            f.prefs.zoteroUserId,
            f.prefs.zoteroUsername,
            payload,
            strings
        )
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, TestProgressStore()),
            strings = strings,
            signOutOneDrive = {
                events += "sign-out-onedrive"
                throw CancellationException("cancelled before parking anything")
            }
        )
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = true)
            val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()

            assertTrue(
                "a healthy cancellation must propagate unchanged, got ${e?.javaClass?.name}",
                e is CancellationException
            )
            assertEquals(
                "a healthy cancellation must stop after the sign-out and before adopt or write",
                listOf("sign-out-onedrive"),
                events
            )
            assertFalse(
                "a healthy cancellation must not record the pending wipe marker",
                CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
            )
            assertFalse(
                "a healthy cancellation must not write any durable marker, got ${f.general.booleanWrites}",
                f.general.booleanWrites.any {
                    it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY
                }
            )
            assertFalse(
                "a healthy cancellation must not set the in-process marker flag",
                CredentialResilienceBridge.pendingImportRollbackWipeFlag(f.prefs)
            )
            assertTrue(
                "a healthy cancellation must leave the store persistable",
                CredentialResilienceBridge.canPersistCredentials(f.prefs)
            )
            assertFalse(
                "a healthy cancellation must not emit the wipe-record diagnostic, got $recentNonFatals",
                recentNonFatals.any { it.contains("[config_backup_sign_out_wipe_record]") }
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun flow_cancelledBookkeepingOnlyParkedSignOutDoesNotRecordMarker() {
        val f = OldStateFixture(strings)
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport(
            f.prefs.zoteroUserId,
            f.prefs.zoteroUsername,
            payload,
            strings
        )
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, TestProgressStore()),
            strings = strings,
            signOutOneDrive = {
                events += "sign-out-onedrive"
                f.fake.removeFailure = { keys ->
                    if (keys.contains(AppPreferences.SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT)) {
                        IOException("disk busy")
                    } else {
                        null
                    }
                }
                f.prefs.oneDriveSignInAttemptAt = 0L
                throw CancellationException("cancelled with only a bookkeeping removal parked")
            }
        )
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = true)
            val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()

            assertTrue(
                "a bookkeeping-only cancellation must propagate unchanged, got ${e?.javaClass?.name}",
                e is CancellationException
            )
            assertEquals(
                "a bookkeeping-only cancellation must stop after the sign-out",
                listOf("sign-out-onedrive"),
                events
            )
            assertEquals(
                "the sign-in attempt removal must be parked",
                "PARKED",
                CredentialResilienceBridge.credentialWriteState(
                    f.prefs,
                    AppPreferences.SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT
                )
            )
            assertFalse(
                "a bookkeeping-only park must not record the pending container wipe marker",
                CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
            )
            assertFalse(
                "a bookkeeping-only park must not write the durable marker, got ${f.general.booleanWrites}",
                f.general.booleanWrites.any {
                    it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY
                }
            )
            assertFalse(
                "a bookkeeping-only park must not set the in-process marker flag",
                CredentialResilienceBridge.pendingImportRollbackWipeFlag(f.prefs)
            )
            assertFalse(CredentialResilienceBridge.canPersistCredentials(f.prefs))
            assertFalse(
                "a bookkeeping-only park must not emit the wipe-record diagnostic, got $recentNonFatals",
                recentNonFatals.any { it.contains("[config_backup_sign_out_wipe_record]") }
            )

            f.fake.removeFailure = null
            assertEquals(
                "after the disk recovers, the parked bookkeeping removal must replay",
                0L,
                f.prefs.oneDriveSignInAttemptAt
            )
            assertTrue(
                "the replayed bookkeeping removal must leave the store persistable",
                CredentialResilienceBridge.canPersistCredentials(f.prefs)
            )
            assertFalse(
                "the bookkeeping replay must not record a marker, got ${f.general.booleanWrites}",
                f.general.booleanWrites.any {
                    it.first == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY
                }
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun flow_cancelledParkedSessionRemovalRecordsMarkerAndReplaysWithdraw() {
        val f = OldStateFixture(strings)
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport(
            f.prefs.zoteroUserId,
            f.prefs.zoteroUsername,
            payload,
            strings
        )
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, TestProgressStore()),
            strings = strings,
            signOutOneDrive = {
                events += "sign-out-onedrive"
                f.fake.removeFailure = { keys ->
                    if (keys.any { it == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN }) {
                        IOException("disk busy")
                    } else {
                        null
                    }
                }
                f.prefs.clearOneDriveSession()
                throw CancellationException("cancelled with a parked session removal")
            }
        )
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = true)
            val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()

            assertTrue(
                "a parked-session cancellation must propagate unchanged, got ${e?.javaClass?.name}",
                e is CancellationException
            )
            assertEquals(
                "a parked-session cancellation must stop after the sign-out",
                listOf("sign-out-onedrive"),
                events
            )
            assertEquals(
                "the refresh token removal must be parked",
                "PARKED",
                CredentialResilienceBridge.credentialWriteState(
                    f.prefs,
                    AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN
                )
            )
            assertTrue(
                "a parked session removal must record the durable pending container wipe marker",
                CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
            )
            assertTrue(
                "a parked session removal must set the in-process marker flag",
                CredentialResilienceBridge.pendingImportRollbackWipeFlag(f.prefs)
            )
            assertFalse(CredentialResilienceBridge.canPersistCredentials(f.prefs))
            assertEquals(
                "the old refresh token must still be on the simulated disk",
                OldAccountState.REFRESH_TOKEN,
                f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN)
            )
            assertFalse(
                "a recorded parked-session marker must not emit the failure diagnostic, got $recentNonFatals",
                recentNonFatals.any { it.contains("[config_backup_sign_out_wipe_record]") }
            )

            f.fake.removeFailure = null
            assertNull(
                "after the disk recovers, the parked refresh-removal replay must clear the token",
                f.prefs.oneDriveRefreshToken
            )
            assertFalse(
                "the drained sign-out replay must withdraw the armed marker",
                CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
            )
            assertFalse(
                "the drained sign-out replay must clear the in-process marker flag",
                CredentialResilienceBridge.pendingImportRollbackWipeFlag(f.prefs)
            )
            assertTrue(
                "the drained sign-out replay must reopen the store for a later import",
                CredentialResilienceBridge.canPersistCredentials(f.prefs)
            )
            assertTrue(
                "every credential write must be persisted after the replay",
                CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
            )
            assertNull(f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun flow_whenStorageDegradesDuringProgress_throwsAtCpS3AndDoesNotReturnApplied() {
        val f = OldStateFixture(strings)
        val events = mutableListOf<String>()
        val store = TestProgressStore()
        store.items["ITEM1"] = ReadingProgressItemRow("ITEM1", isRead = false, lastReadAt = 0L)
        val progress = ReadingProgressConfigBackup(
            items = listOf(ReadingProgressItem("ITEM1", r = true, t = 1_000L))
        )
        val payload = fullBackup(zotero = sameAccountZotero(), progress = progress)
        val plan = ConfigBackupManager.planImport(f.prefs.zoteroUserId, f.prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        var triggered = false
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, store),
            strings = strings,
            onGroupsApplied = { _, _ ->
                events += "groups-published"
                if (!triggered) {
                    triggered = true
                    f.fake.writeFailure = { _, _ -> AEADBadTagException("bad") }
                    runCatching { f.prefs.oneDrivePkceCodeVerifier = "degrade-during-progress" }
                }
            }
        )

        val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = true)

        assertNotNull("a runtime downgrade during the progress restore must fail at CP-S3: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals("CP-S3 must use the storage-lost text", lostText(), error.message)
        assertFalse(
            "CP-S3 throws a plain ConfigBackupException, not a storage-lost one",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals(
            "the progress restore must have run (and published the groups) before CP-S3 failed",
            listOf("sign-out-onedrive", "adopt-begin", "adopt-end", "groups-published"),
            events
        )
        assertEquals("the progress row must have been written to the library", true, store.items["ITEM1"]?.isRead)
        assertEquals(1_000L, store.items["ITEM1"]?.lastReadAt)
        assertFalse(
            "the degraded store cannot persist writes",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertFalse(
            "the degraded store has not persisted its writes",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
    }

    @Test
    fun flowWithoutOneDrive_healthyPersistentStore_appliesAndChecksAllWrites() {
        val f = OldStateFixture(strings)
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = sameAccountZotero(), oneDrive = null)
        val plan = ConfigBackupManager.planImport(f.prefs.zoteroUserId, f.prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, TestProgressStore()),
            strings = strings
        )

        val outcome = runBlocking { flow.apply(plan, confirmedAccountSwitch = true) }

        val applied = outcome as? ConfigBackupImportOutcome.Applied
        assertNotNull("a backup without OneDrive must apply on a healthy store, got $outcome", applied)
        val report = applied!!.report
        assertTrue("report.restoredZotero", report.restoredZotero)
        assertFalse("report.restoredOneDrive", report.restoredOneDrive)
        assertTrue("report.restoredPreferences", report.restoredPreferences)
        assertTrue(
            "a backup without OneDrive must not sign out or adopt, got events=$events",
            events.isEmpty()
        )
        assertEquals("KEY_BOB", f.prefs.zoteroApiKey)
        assertEquals(OldAccountState.USER_ID, f.prefs.zoteroUserId)
        assertEquals(OldAccountState.USERNAME, f.prefs.zoteroUsername)
        assertTrue(f.prefs.zoteroReadOnlyVerified)
        assertTrue(f.prefs.showAutoTags)
        assertTrue(
            "all credential writes of the direct branch must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
        assertTrue(
            "the healthy store must remain persistable",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
    }

    @Test
    fun step_mapsStorageLostToAfterClearOnlyWhenDataWasCleared() {
        // 1. A confirmed switch that clears the account first reports the after-clear text.
        val switchEvents = mutableListOf<String>()
        val switchEffects = ConfigBackupImportEffects(
            clearPreviousAccountData = { switchEvents += "clear" },
            signOutOneDrive = { switchEvents += "sign-out" },
            writeConfiguration = { throw CredentialResilienceBridge.storageLost("lost") as Throwable },
            adoptRestoredOneDriveSession = { write ->
                switchEvents += "adopt-begin"
                write()
            },
            restoreReadingProgress = {
                switchEvents += "progress"
                ReadingProgressRestoreReport.NotIncluded
            }
        )
        val switchStep = CredentialResilienceBridge.stepWithGates(
            { "111" },
            { "alice" },
            switchEffects,
            strings,
            { true },
            { true }
        )
        val switchPlan = ConfigBackupManager.planImport("111", "alice", fullBackup(), strings)

        val switchError = stepApplyOutcome(switchStep, switchPlan, confirmedAccountSwitch = true)

        assertNotNull("a storage-lost write on a switch must fail the import: $switchError", switchError)
        val switchException = switchError!!
        assertTrue(
            "the failure must be a plain ConfigBackupException, got ${switchException.javaClass.name}",
            switchException is ConfigBackupException
        )
        assertFalse(
            "the step wraps the storage-lost manager failure in a plain exception",
            CredentialResilienceBridge.isStorageLost(switchException)
        )
        assertEquals(
            "a cleared account must report the after-clear text",
            afterClearText(),
            switchException.message
        )
        assertTrue(
            "the storage-lost cause must be preserved on a switch",
            CredentialResilienceBridge.isStorageLost(switchException.cause!!)
        )
        assertEquals(
            "the switch order must be clear, sign-out, adopt and stop at the failing write",
            listOf("clear", "sign-out", "adopt-begin"),
            switchEvents
        )

        // 2. The same losing write without a switch reports the plain storage-lost text.
        val sameEvents = mutableListOf<String>()
        val sameEffects = ConfigBackupImportEffects(
            clearPreviousAccountData = { sameEvents += "clear" },
            signOutOneDrive = { sameEvents += "sign-out" },
            writeConfiguration = { throw CredentialResilienceBridge.storageLost("lost") as Throwable },
            adoptRestoredOneDriveSession = { write ->
                sameEvents += "adopt-begin"
                write()
            },
            restoreReadingProgress = {
                sameEvents += "progress"
                ReadingProgressRestoreReport.NotIncluded
            }
        )
        val sameStep = CredentialResilienceBridge.stepWithGates(
            { "111" },
            { "alice" },
            sameEffects,
            strings,
            { true },
            { true }
        )
        val samePlan = ConfigBackupManager.planImport("111", "alice", fullBackup(zotero = sameAccountZotero()), strings)

        val sameError = stepApplyOutcome(sameStep, samePlan, confirmedAccountSwitch = true)

        assertNotNull("a storage-lost write without a switch must fail the import: $sameError", sameError)
        val sameException = sameError!!
        assertTrue(
            "the failure must be a plain ConfigBackupException, got ${sameException.javaClass.name}",
            sameException is ConfigBackupException
        )
        assertFalse(
            "the step wraps the storage-lost manager failure in a plain exception",
            CredentialResilienceBridge.isStorageLost(sameException)
        )
        assertEquals(
            "without a clear the failure must use the plain storage-lost text",
            lostText(),
            sameException.message
        )
        assertTrue(
            "the storage-lost cause must be preserved without a switch",
            CredentialResilienceBridge.isStorageLost(sameException.cause!!)
        )
        assertEquals(
            "the order must be sign-out, adopt and stop at the failing write",
            listOf("sign-out", "adopt-begin"),
            sameEvents
        )
    }

    @Test
    fun flow_afterSuccessfulWriteWithTransientReadError_returnsApplied() {
        val f = OldStateFixture(strings)
        f.fake.afterPutString = { key, value ->
            if (key == AppPreferences.SECRET_ZOTERO_API_KEY && value == "KEY_BOB") {
                f.fake.getFailure = { failingKey ->
                    if (failingKey == AppPreferences.SECRET_ZOTERO_API_KEY) IOException("busy") else null
                }
            }
        }
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport(f.prefs.zoteroUserId, f.prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, TestProgressStore()),
            strings = strings
        )

        val outcome = runBlocking { flow.apply(plan, confirmedAccountSwitch = true) }

        val applied = outcome as? ConfigBackupImportOutcome.Applied
        assertNotNull("a transient read error after the write must not fail an import whose writes reached disk, got $outcome", applied)
        val report = applied!!.report
        assertTrue("report.restoredZotero", report.restoredZotero)
        assertTrue("report.restoredOneDrive", report.restoredOneDrive)
        assertTrue("report.restoredPreferences", report.restoredPreferences)
        assertEquals(
            "the flow must have adopted the restored session and stopped before progress",
            listOf("sign-out-onedrive", "adopt-begin", "adopt-end"),
            events
        )
        assertFalse(
            "the transient read error left behind blocks the write-time predicate",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertTrue(
            "the post-write predicate ignores the transient read because every write persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
        f.fake.getFailure = null
        assertEquals("the written Zotero Key must be readable after recovery", "KEY_BOB", f.prefs.zoteroApiKey)
    }

    @Test
    fun flow_signOutThatOnlyParksRemoval_recordsWipeMarkerAndReplayWithdrawsIt() {
        val f = OldStateFixture(strings)
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport(f.prefs.zoteroUserId, f.prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, TestProgressStore()),
            strings = strings,
            signOutOneDrive = {
                events += "sign-out-onedrive"
                f.fake.removeFailure = { keys ->
                    if (keys.any { it == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN }) {
                        IOException("disk busy")
                    } else {
                        null
                    }
                }
                // The production signOut() path: endSessionLocked -> clearOneDriveSession -> removeKeys.
                f.prefs.clearOneDriveSession()
            }
        )

        val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = true)

        assertNotNull("a sign-out whose removal stays parked must fail the import: $e", e)
        val error = e!!
        assertTrue(
            "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
            error is ConfigBackupException
        )
        assertEquals("CP-S1b must use the storage-lost text", lostText(), error.message)
        assertFalse(
            "CP-S1b throws a plain ConfigBackupException, not a storage-lost one",
            CredentialResilienceBridge.isStorageLost(error)
        )
        assertEquals(
            "CP-S1b must stop after the sign-out and before adopt or write",
            listOf("sign-out-onedrive"),
            events
        )
        assertEquals("the old user id must be untouched", OldAccountState.USER_ID, f.prefs.zoteroUserId)
        assertEquals("the old username must be untouched", OldAccountState.USERNAME, f.prefs.zoteroUsername)
        assertEquals("the old Zotero Key must be untouched", OldAccountState.API_KEY, f.prefs.zoteroApiKey)
        assertTrue("a parked sign-out must not degrade the store", f.prefs.isSecureStorageAvailable)
        assertEquals(
            "the sign-out removal must stay parked",
            "PARKED",
            CredentialResilienceBridge.credentialWriteState(
                f.prefs,
                AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN
            )
        )
        assertEquals(
            "the old refresh token must still be on the simulated disk",
            OldAccountState.REFRESH_TOKEN,
            f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN)
        )
        assertTrue(
            "the parked sign-out must record the pending container wipe marker",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertFalse(
            "the store must not persist writes while the sign-out stays parked",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertFalse(
            "the pending removal must not be reported as persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )

        f.fake.removeFailure = null
        assertNull(
            "after the disk recovers, reading the refresh token must replay the removal",
            f.prefs.oneDriveRefreshToken
        )
        assertNull(
            "the old refresh token must be gone from the simulated disk",
            f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN)
        )
        assertNull(
            "the old email must be gone from the simulated disk",
            f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL)
        )
        assertFalse(
            "a successful replay of the removals must withdraw the pending wipe marker",
            CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
        )
        assertTrue(
            "the store must be persistable again after the removal replayed",
            CredentialResilienceBridge.canPersistCredentials(f.prefs)
        )
        assertTrue(
            "every removal must be persisted after replay",
            CredentialResilienceBridge.allCredentialWritesPersisted(f.prefs)
        )
    }

    @Test
    fun flow_signOutParkedWhenWipeRecordCannotBeWritten_reportsStorageLostAndKeepsStoreBlocked() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        val general = TestGeneralPrefsStore(
            base = base,
            durableBooleanResult = { key, value ->
                if (key == PendingContainerWipe.NEW_CONTAINER_WIPE_KEY && value) false else null
            }
        )
        val prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport(prefs.zoteroUserId, prefs.zoteroUsername, payload, strings)
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), prefs, TestProgressStore()),
            strings = strings,
            signOutOneDrive = {
                events += "sign-out-onedrive"
                fake.removeFailure = { keys ->
                    if (keys.any { it == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN }) {
                        IOException("disk busy")
                    } else {
                        null
                    }
                }
                prefs.clearOneDriveSession()
            }
        )
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = true)
            val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()

            assertNotNull("a sign-out whose wipe record cannot be written must fail the import: $e", e)
            val error = e!!
            assertTrue(
                "the rejection must be a ConfigBackupException, got ${error.javaClass.name}",
                error is ConfigBackupException
            )
            assertEquals("CP-S1b must use the storage-lost text", lostText(), error.message)
            assertFalse(
                "CP-S1b throws a plain ConfigBackupException, not a storage-lost one",
                CredentialResilienceBridge.isStorageLost(error)
            )
            assertEquals(
                "CP-S1b must stop after the sign-out and before adopt or write",
                listOf("sign-out-onedrive"),
                events
            )
            assertEquals("the old user id must be untouched", OldAccountState.USER_ID, prefs.zoteroUserId)
            assertEquals("the old username must be untouched", OldAccountState.USERNAME, prefs.zoteroUsername)
            assertEquals(
                "the old refresh token must still be on the simulated disk",
                OldAccountState.REFRESH_TOKEN,
                fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN)
            )
            assertFalse(
                "the durable marker must not be recorded when the durable write failed",
                CredentialResilienceBridge.pendingContainerWipeRecorded(prefs)
            )
            assertFalse(
                "the store must stay blocked even after the durable record failed",
                CredentialResilienceBridge.canPersistCredentials(prefs)
            )
            assertTrue(
                "the record failure must be recorded under config_backup_sign_out_wipe_record with the fixed message, got $recentNonFatals",
                recentNonFatals.any {
                    it.contains("[config_backup_sign_out_wipe_record]") &&
                        it.contains("config backup import: pending container wipe record was not written")
                }
            )
            assertFalse(
                "the sanitized record failure must not leak the old refresh token, got $recentNonFatals",
                recentNonFatals.joinToString("\n").contains(OldAccountState.REFRESH_TOKEN)
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun hasParkedOneDriveSessionWrites_matchesOnlySessionCredentialKeys() {
        val f = OldStateFixture(strings)
        val store = CredentialResilienceBridge.resilientStore(f.prefs)
        val sessionKeys = listOf(
            AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN,
            AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN,
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL,
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME
        )
        val bookkeepingKeys = listOf(
            AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
            AppPreferences.SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT,
            AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER,
            AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE,
            AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT
        )
        assertFalse("nothing is parked at the start", f.prefs.hasParkedOneDriveSessionWrites)
        for (key in sessionKeys + bookkeepingKeys) {
            val expectedSession = key in sessionKeys
            f.fake.removeFailure = { keys ->
                if (keys.contains(key)) IOException("disk busy") else null
            }
            store.removeKeys(key)
            assertEquals(
                "[$key] the single removal must be parked",
                "PARKED",
                CredentialResilienceBridge.credentialWriteState(f.prefs, key)
            )
            assertTrue("[$key] the parked write must be visible", f.prefs.hasParkedSecretWrites)
            assertEquals(
                "[$key] only the four session credentials count as session writes",
                expectedSession,
                f.prefs.hasParkedOneDriveSessionWrites
            )
            f.fake.removeFailure = null
            store.removeKeys(key)
            assertFalse("[$key] the replay must drain the park", f.prefs.hasParkedSecretWrites)
            assertFalse(
                "[$key] the session predicate must clear after replay",
                f.prefs.hasParkedOneDriveSessionWrites
            )
        }
    }

    @Test
    fun flow_cancelledEmailOnlyParkedSignOutRecordsMarkerAndReplaysWithdraw() {
        val f = OldStateFixture(strings)
        val events = mutableListOf<String>()
        val payload = fullBackup(zotero = sameAccountZotero())
        val plan = ConfigBackupManager.planImport(
            f.prefs.zoteroUserId,
            f.prefs.zoteroUsername,
            payload,
            strings
        )
        val auth = FakeOneDriveAuthService(events)
        val flow = backupImportFlow(
            prefs = f.prefs,
            auth = auth,
            restore = progressRestore(pendingProgressFile(), f.prefs, TestProgressStore()),
            strings = strings,
            signOutOneDrive = {
                events += "sign-out-onedrive"
                f.fake.removeFailure = { keys ->
                    if (keys.contains(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL)) {
                        IOException("disk busy")
                    } else {
                        null
                    }
                }
                CredentialResilienceBridge.resilientStore(f.prefs)
                    .removeKeys(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL)
                throw CancellationException("cancelled with a parked account identity removal")
            }
        )
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            val e = flowApplyOutcome(flow, plan, confirmedAccountSwitch = true)
            val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()

            assertTrue(
                "an email-only parked cancellation must propagate unchanged, got ${e?.javaClass?.name}",
                e is CancellationException
            )
            assertEquals(
                "an email-only parked cancellation must stop after the sign-out",
                listOf("sign-out-onedrive"),
                events
            )
            assertEquals(
                "the account email removal must be parked",
                "PARKED",
                CredentialResilienceBridge.credentialWriteState(
                    f.prefs,
                    AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL
                )
            )
            assertTrue(
                "a parked account identity removal must record the durable wipe marker",
                CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
            )
            assertTrue(
                "a parked account identity removal must set the in-process marker flag",
                CredentialResilienceBridge.pendingImportRollbackWipeFlag(f.prefs)
            )
            assertFalse(CredentialResilienceBridge.canPersistCredentials(f.prefs))
            assertFalse(
                "a recorded parked-identity marker must not emit the failure diagnostic, got $recentNonFatals",
                recentNonFatals.any { it.contains("[config_backup_sign_out_wipe_record]") }
            )

            f.fake.removeFailure = null
            assertNull(
                "after recovery, reading the email must replay its parked removal",
                f.prefs.oneDriveAccountEmail
            )
            assertNull(
                "the old email must be gone from the simulated disk",
                f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL)
            )
            assertFalse(
                "the drained identity-removal replay must withdraw the armed marker",
                CredentialResilienceBridge.pendingContainerWipeRecorded(f.prefs)
            )
            assertFalse(
                "the drained identity-removal replay must clear the in-process marker flag",
                CredentialResilienceBridge.pendingImportRollbackWipeFlag(f.prefs)
            )
            assertTrue(
                "the drained identity-removal replay must reopen the store for a later import",
                CredentialResilienceBridge.canPersistCredentials(f.prefs)
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
}
