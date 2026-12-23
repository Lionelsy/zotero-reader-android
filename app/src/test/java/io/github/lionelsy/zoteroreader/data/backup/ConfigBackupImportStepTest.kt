package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.CredentialResilienceBridge
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchCopy
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Step 2 of the backup import ("apply"), driven with an event log instead of Room, files and the
 * OneDrive manager. [MainViewModel] cannot be built on the plain JVM, so the rules that protect the
 * previous account's local data are pinned here, on the unit the ViewModel delegates to:
 *
 * - a backup from another Zotero account clears nothing and writes nothing unless the user
 *   confirmed the switch — and a confirmation only clears the account it named;
 * - the same account (or a device without a Key) never asks and never clears;
 * - a confirmation only clears the account it named, and a cancelled import writes nothing
 *   after the wipe;
 * - the summary says what really happened to the local library and the PDFs.
 */
class ConfigBackupImportStepTest {

    private val strings = ResourceFileAppStrings()
    private lateinit var prefs: AppPreferences

    /** Order in which the step invoked the app's side effects. */
    private val events = mutableListOf<String>()

    /** The device's Zotero account "right now"; a test may change it between the two steps. */
    private var deviceUserId: String? = "111"
    private var deviceUsername: String? = "alice"

    @Before
    fun setUp() {
        events.clear()
        deviceUserId = "111"
        deviceUsername = "alice"
        prefs = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = ResourceFileAppStrings()
        )
        // Account 111 is configured and in use: a Key, a live OneDrive session, a preference.
        prefs.zoteroApiKey = "KEY_ALICE"
        prefs.zoteroUserId = "111"
        prefs.zoteroUsername = "alice"
        prefs.zoteroReadOnlyVerified = true
        prefs.oneDriveClientId = "device-client"
        prefs.oneDriveAccessToken = "device-access"
        prefs.oneDriveRefreshToken = "device-refresh"
        prefs.oneDriveAccountEmail = "alice@example.com"
        prefs.oneDriveAccountDisplayName = "Alice"
        prefs.showAutoTags = false
    }

    private fun backup(
        apiKey: String? = "KEY_BOB",
        userId: String? = "222",
        username: String? = "bob",
        clientId: String? = "backup-client",
        refreshToken: String? = "backup-refresh"
    ) = ConfigBackupPayload(
        zotero = ZoteroConfigBackup(
            apiKey = apiKey,
            userId = userId,
            username = username,
            readOnlyVerified = true
        ),
        oneDrive = OneDriveConfigBackup(
            clientId = clientId,
            basePath = "Zotero/storage",
            refreshToken = refreshToken,
            accountEmail = "bob@example.com",
            accountDisplayName = "Bob"
        ),
        preferences = PreferencesConfigBackup(showAutoTags = true)
    )

    /** Everything a wrong decision could damage on this device. */
    private fun deviceState(): List<Any?> = listOf(
        prefs.zoteroApiKey,
        prefs.zoteroUserId,
        prefs.zoteroUsername,
        prefs.zoteroReadOnlyVerified,
        prefs.oneDriveClientId,
        prefs.oneDriveAccessToken,
        prefs.oneDriveRefreshToken,
        prefs.oneDriveAccountEmail,
        prefs.oneDriveAccountDisplayName,
        prefs.showAutoTags
    )

    private fun stepWith(effects: ConfigBackupImportEffects): ConfigBackupImportStep =
        CredentialResilienceBridge.stepWithGates(
            { deviceUserId },
            { deviceUsername },
            effects,
            strings,
            { CredentialResilienceBridge.canPersistCredentials(prefs) },
            { CredentialResilienceBridge.allCredentialWritesPersisted(prefs) }
        )

    private fun step(
        payload: ConfigBackupPayload,
        progress: ReadingProgressRestoreReport = ReadingProgressRestoreReport.NotIncluded
    ) = stepWith(
        ConfigBackupImportEffects(
            clearPreviousAccountData = { events += "clear-previous-account" },
            signOutOneDrive = { events += "sign-out-onedrive" },
            writeConfiguration = {
                events += "write"
                ConfigBackupManager.apply(prefs, payload, strings)
            },
            adoptRestoredOneDriveSession = { write ->
                events += "adopt-begin"
                val report = write()
                events += "adopt-end"
                report
            },
            restoreReadingProgress = {
                events += "restore-progress"
                progress
            }
        )
    )

    /** Step 1 ("decrypt and decide") against the device account as it is right now. */
    private fun plan(payload: ConfigBackupPayload): ConfigBackupImportPlan =
        ConfigBackupManager.planImport(deviceUserId, deviceUsername, payload, strings)

    /** Both steps, with the device account unchanged in between. */
    private suspend fun apply(
        payload: ConfigBackupPayload,
        confirmedAccountSwitch: Boolean,
        progress: ReadingProgressRestoreReport = ReadingProgressRestoreReport.NotIncluded
    ): ConfigBackupImportOutcome =
        step(payload, progress).apply(plan(payload), confirmedAccountSwitch)

    private fun appliedReport(outcome: ConfigBackupImportOutcome): ConfigBackupApplyReport {
        assertTrue("expected the import to be applied, got $outcome", outcome is ConfigBackupImportOutcome.Applied)
        return (outcome as ConfigBackupImportOutcome.Applied).report
    }

    // -------------------------------------------------------------------------
    // Another account: nothing happens without consent
    // -------------------------------------------------------------------------

    @Test
    fun crossAccountBackup_withoutConfirmation_clearsNothingAndWritesNothing() = runBlocking {
        val before = deviceState()

        val outcome = apply(backup(), confirmedAccountSwitch = false)

        assertEquals(ConfigBackupImportOutcome.NeedsAccountSwitchConfirmation, outcome)
        assertEquals("no side effect may run", emptyList<String>(), events)
        assertEquals("the configuration must be exactly as it was", before, deviceState())
        assertEquals("KEY_ALICE", prefs.zoteroApiKey)
        assertEquals("111", prefs.zoteroUserId)
        assertEquals("device-refresh", prefs.oneDriveRefreshToken)
        assertFalse(prefs.showAutoTags)
    }

    @Test
    fun crossAccountBackup_withConfirmation_clearsFirst_thenSignsOut_thenWritesAndRebinds() = runBlocking {
        val report = appliedReport(apply(backup(), confirmedAccountSwitch = true))

        assertEquals(
            listOf(
                "clear-previous-account",
                "sign-out-onedrive",
                "adopt-begin",
                "write",
                "adopt-end",
                "restore-progress"
            ),
            events
        )
        assertTrue(report.clearedPreviousAccountData)
        assertTrue(report.restoredZotero)
        assertTrue(report.restoredOneDrive)
        assertTrue(report.restoredPreferences)
        assertEquals("KEY_BOB", prefs.zoteroApiKey)
        assertEquals("222", prefs.zoteroUserId)
        assertEquals("bob", prefs.zoteroUsername)
        assertEquals("backup-client", prefs.oneDriveClientId)
        assertEquals("backup-refresh", prefs.oneDriveRefreshToken)
        assertTrue(prefs.showAutoTags)
    }

    // -------------------------------------------------------------------------
    // Same account / no account: never asks, never clears
    // -------------------------------------------------------------------------

    @Test
    fun sameAccountBackup_needsNoConfirmation_andKeepsTheLocalData() = runBlocking {
        val payload = backup(userId = "111", username = "alice", apiKey = "KEY_ALICE_ROTATED")

        val report = appliedReport(apply(payload, confirmedAccountSwitch = false))

        assertFalse(report.clearedPreviousAccountData)
        assertEquals(
            "the OneDrive restore sequence runs, then the progress; nothing of the library is touched",
            listOf("sign-out-onedrive", "adopt-begin", "write", "adopt-end", "restore-progress"),
            events
        )
        assertEquals("KEY_ALICE_ROTATED", prefs.zoteroApiKey)
        assertEquals("111", prefs.zoteroUserId)
    }

    @Test
    fun deviceWithoutAZoteroAccount_neverAsks_evenForAnyBackupAccount() = runBlocking {
        deviceUserId = null
        deviceUsername = null
        prefs.zoteroApiKey = null
        prefs.zoteroUserId = null
        prefs.zoteroUsername = null

        val report = appliedReport(apply(backup(), confirmedAccountSwitch = false))

        assertFalse(report.clearedPreviousAccountData)
        assertFalse("nothing of another account exists, so nothing is cleared", events.contains("clear-previous-account"))
        assertEquals("222", prefs.zoteroUserId)
    }

    @Test
    fun backupWithoutAZoteroKey_cannotSwitchAccounts() = runBlocking {
        // Only a backup that brings its own Key can change the account.
        val payload = backup(apiKey = null, userId = "222", username = null)

        val plan = ConfigBackupManager.planImport(deviceUserId, deviceUsername, payload, strings)
        assertFalse(plan.switchesZoteroAccount)
        assertNull(plan.accountSwitchConfirmation)

        val report = appliedReport(apply(payload, confirmedAccountSwitch = false))
        assertFalse(report.clearedPreviousAccountData)
        assertFalse(events.contains("clear-previous-account"))
        assertEquals("111", prefs.zoteroUserId)
        assertEquals("KEY_ALICE", prefs.zoteroApiKey)
    }

    @Test
    fun signedOutBackup_isWrittenWithoutTouchingTheOneDriveSession() = runBlocking {
        // Same account, and the backup carries no OneDrive token (it was exported signed out).
        val payload = backup(
            apiKey = "KEY_ALICE_ROTATED",
            userId = "111",
            username = "alice",
            refreshToken = null
        )

        appliedReport(apply(payload, confirmedAccountSwitch = false))

        assertEquals(listOf("write", "restore-progress"), events)
        assertEquals("device-refresh", prefs.oneDriveRefreshToken)
        assertEquals("device-access", prefs.oneDriveAccessToken)
    }

    // -------------------------------------------------------------------------
    // The decision is the one made now, not the one made earlier
    // -------------------------------------------------------------------------

    @Test
    fun decisionIsRemadeAtApplyTime_andAStaleNonSwitchPlanIsStillRefused() = runBlocking {
        val payload = backup()
        // Inspected while the device already used account 222: no switch, nothing to confirm.
        deviceUserId = "222"
        deviceUsername = "bob"
        val stalePlan = plan(payload)
        assertNull(stalePlan.accountSwitchConfirmation)

        // By the time the user confirms the import the device is back on 111: that is a switch.
        deviceUserId = "111"
        deviceUsername = "alice"
        val before = deviceState()

        val outcome = step(payload).apply(stalePlan, confirmedAccountSwitch = false)

        assertEquals(ConfigBackupImportOutcome.NeedsAccountSwitchConfirmation, outcome)
        assertEquals(emptyList<String>(), events)
        assertEquals(before, deviceState())
    }

    @Test
    fun aConfirmationIsNeverSpentOnAClearThatIsNotNeeded() = runBlocking {
        val payload = backup()
        // Inspected as a switch (111 → 222) and confirmed by the user …
        val confirmedPlan = plan(payload)
        assertTrue(confirmedPlan.switchesZoteroAccount)
        assertEquals("111", confirmedPlan.decidedAgainstUserId)
        // … but the device moved to 222 meanwhile, so there is nothing left to clear.
        deviceUserId = "222"
        deviceUsername = "bob"

        val report = appliedReport(step(payload).apply(confirmedPlan, confirmedAccountSwitch = true))

        assertFalse(report.clearedPreviousAccountData)
        assertFalse(events.contains("clear-previous-account"))
        assertTrue("the result must not claim a clear that did not happen", report.summary(strings).contains("未被修改"))
    }

    @Test
    fun aConfirmationOnlyClearsTheAccountItNamed() = runBlocking {
        val payload = backup()
        // The user agreed to replace account 111 with 222 …
        val confirmedPlan = plan(payload)
        assertTrue(confirmedPlan.switchesZoteroAccount)
        // … but by the time the answer is applied, a third account (333) is configured. The same
        // "yes" would now delete 333's local data, which nobody was asked about.
        deviceUserId = "333"
        deviceUsername = "carol"
        prefs.zoteroUserId = "333"
        prefs.zoteroUsername = "carol"
        prefs.zoteroApiKey = "KEY_CAROL"
        val before = deviceState()

        val outcome = step(payload).apply(confirmedPlan, confirmedAccountSwitch = true)

        assertEquals(ConfigBackupImportOutcome.NeedsAccountSwitchConfirmation, outcome)
        assertEquals("nothing of account 333 may be cleared or overwritten", emptyList<String>(), events)
        assertEquals(before, deviceState())
    }

    @Test
    fun aConfirmationForTheTrimmedIdIsStillTheSameAccount() = runBlocking {
        // The stored ID may carry whitespace; the plan and the decision must agree on the account.
        deviceUserId = " 111 "
        val confirmedPlan = plan(backup())
        assertEquals("111", confirmedPlan.decidedAgainstUserId)

        val report = appliedReport(step(backup()).apply(confirmedPlan, confirmedAccountSwitch = true))

        assertTrue(report.clearedPreviousAccountData)
        assertEquals(
            listOf(
                "clear-previous-account",
                "sign-out-onedrive",
                "adopt-begin",
                "write",
                "adopt-end",
                "restore-progress"
            ),
            events
        )
    }

    @Test
    fun anImportCancelledByAClearAll_duringTheWipe_writesNothingAfterwards() = runBlocking {
        val payload = backup()
        val confirmedPlan = plan(payload)
        // "Clear all data" gives up waiting for a writer after a few seconds and wipes anyway. The
        // import's job is cancelled while the wipe is still running, i.e. before any credential
        // of the backup could be written.
        val cancellingStep = stepWith(
            ConfigBackupImportEffects(
                clearPreviousAccountData = {
                    events += "clear-previous-account"
                    currentCoroutineContext().job.cancel()
                },
                signOutOneDrive = { events += "sign-out-onedrive" },
                writeConfiguration = {
                    events += "write"
                    ConfigBackupManager.apply(prefs, payload, strings)
                },
                adoptRestoredOneDriveSession = { write ->
                    events += "adopt-begin"
                    val report = write()
                    events += "adopt-end"
                    report
                },
                restoreReadingProgress = {
                    events += "restore-progress"
                    ReadingProgressRestoreReport.NotIncluded
                }
            )
        )

        val job = launch {
            runCatching { cancellingStep.apply(confirmedPlan, confirmedAccountSwitch = true) }
                .onSuccess { fail("a cancelled import must not report an outcome") }
        }
        job.join()

        assertTrue("the import must end cancelled", job.isCancelled)
        assertEquals(listOf("clear-previous-account"), events)
        assertEquals("the backup's Key must not be written after the wipe", "KEY_ALICE", prefs.zoteroApiKey)
        assertEquals("device-refresh", prefs.oneDriveRefreshToken)
    }

    @Test
    fun anInvalidBackupIsRefusedBeforeAnySideEffect() {
        val payload = backup().let { it.copy(oneDrive = it.oneDrive?.copy(clientId = "  ")) }

        assertThrows(ConfigBackupException::class.java) {
            runBlocking { apply(payload, confirmedAccountSwitch = true) }
        }
        assertEquals(emptyList<String>(), events)
        assertEquals("KEY_ALICE", prefs.zoteroApiKey)
    }

    // -------------------------------------------------------------------------
    // Step 1: the plan
    // -------------------------------------------------------------------------

    @Test
    fun plan_carriesTheConfirmationOnlyForAnotherAccount() {
        val switching = ConfigBackupManager.planImport("111", "alice", backup(), strings)
        assertTrue(switching.switchesZoteroAccount)
        assertTrue(switching.restoresZotero)
        assertTrue(switching.restoresOneDrive)
        assertTrue(switching.restoresPreferences)
        val confirmation = switching.accountSwitchConfirmation
        assertNotNull(confirmation)
        assertTrue(confirmation!!.contains("bob（ID 222）"))
        assertTrue(confirmation.contains("alice（ID 111）"))
        assertTrue(confirmation.contains("取消不会改动任何内容"))

        assertNull(ConfigBackupManager.planImport("111", "alice", backup(userId = "111"), strings).accountSwitchConfirmation)
        assertNull(ConfigBackupManager.planImport(null, null, backup(), strings).accountSwitchConfirmation)
        assertEquals("111", switching.decidedAgainstUserId)
        assertNull("no account configured: nothing to tie a consent to", ConfigBackupManager.planImport(null, null, backup(), strings).decidedAgainstUserId)
    }

    @Test
    fun plan_neverPrintsTheDecryptedBackup() {
        val payload = backup()
        val plan = ConfigBackupManager.planImport("111", "alice", payload, strings)

        // A plan is handed to the UI and can end up in a log or a crash breadcrumb.
        for (text in listOf(plan.toString(), plan.payload.toString(), payload.toString())) {
            for (secret in listOf("KEY_BOB", "backup-refresh", "bob@example.com", "apiKey=")) {
                assertFalse("'$secret' must not appear in:\n$text", text.contains(secret))
            }
        }
        // …while still being useful for debugging.
        assertTrue(plan.toString(), plan.toString().contains("switchesZoteroAccount=true"))
        assertTrue(plan.toString(), plan.toString().contains("decidedAgainstUserId=111"))
        assertTrue(payload.toString(), payload.toString().contains("hasApiKey=true"))
        assertTrue(payload.toString(), payload.toString().contains("hasRefreshToken=true"))
    }

    // -------------------------------------------------------------------------
    // The result line no longer claims "not modified" unconditionally
    // -------------------------------------------------------------------------

    private fun expectedRestoredSummary(readingProgress: Boolean = false): String = buildList {
        add("Zotero Key")
        add(strings[R.string.settings_backup_restored_one_drive_login])
        add(strings[R.string.settings_backup_restored_preferences])
        if (readingProgress) add(strings[R.string.settings_backup_restored_reading_progress])
    }.joinToString(strings[R.string.settings_backup_restored_separator])

    @Test
    fun summary_saysTheLocalDataWasCleared_afterAnAccountSwitch() = runBlocking {
        val summary = appliedReport(apply(backup(), confirmedAccountSwitch = true)).summary(strings)
        val clearedLocalData = ZoteroAccountSwitchCopy.clearedLocalData(strings)

        assertEquals(
            strings.format(
                R.string.data_zotero_account_switch_import_switched_account,
                expectedRestoredSummary(),
                clearedLocalData
            ),
            summary
        )
        assertTrue(summary, summary.contains("$clearedLocalData 已清除"))
        assertTrue(summary, summary.contains("已读标记与阅读位置无法恢复"))
        assertFalse("the old unconditional promise must be gone", summary.contains("未被修改"))
        assertFalse(summary, summary.contains("PDF 未被修改"))
    }

    @Test
    fun summary_promisesUntouchedLocalData_onlyWhenNothingWasCleared() {
        // The bare preference write really never touches the library, so its line is true…
        val barePrefs = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = ResourceFileAppStrings()
        )
        val bareWrite = ConfigBackupManager.apply(
            barePrefs,
            backup(),
            strings
        )
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(barePrefs)
        )
        assertFalse(bareWrite.clearedPreviousAccountData)
        assertFalse(bareWrite.restoredCacheLimit)
        val restored = expectedRestoredSummary()
        assertEquals(
            strings.format(R.string.settings_backup_summary_restored, restored),
            bareWrite.summary(strings)
        )

        // …and the same restored set reads differently once the switch cleared the library.
        val cleared = bareWrite.copy(clearedPreviousAccountData = true)
        assertEquals(
            strings.format(
                R.string.data_zotero_account_switch_import_switched_account,
                restored,
                ZoteroAccountSwitchCopy.clearedLocalData(strings)
            ),
            cleared.summary(strings)
        )
        assertFalse(cleared.summary(strings).contains("未被修改"))
        assertTrue(cleared.summary(strings).contains("已清除"))

        // A restored cache limit can evict PDFs above it, so that case says so as well.
        val withLimitPrefs = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = ResourceFileAppStrings()
        )
        val withLimit = ConfigBackupManager.apply(
            withLimitPrefs,
            backup().copy(preferences = PreferencesConfigBackup(cacheLimitBytes = 1L, showAutoTags = true)),
            strings
        )
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(withLimitPrefs)
        )
        assertTrue(withLimit.restoredCacheLimit)
        assertEquals(
            strings.format(R.string.settings_backup_summary_restored_with_cache_limit, restored),
            withLimit.summary(strings)
        )
        assertTrue(withLimit.summary(strings).contains("缓存上限已按备份恢复"))

        assertEquals(
            strings[R.string.settings_backup_nothing_to_restore],
            ConfigBackupApplyReport(
                restoredZotero = false,
                restoredOneDrive = false,
                restoredPreferences = false
            ).summary(strings)
        )
    }

    @Test
    fun summary_listsReadingProgress_whenEveryRowMatchedImmediately() = runBlocking {
        val report = appliedReport(
            apply(
                backup(userId = "111", username = "alice", apiKey = "KEY_ALICE_ROTATED"),
                confirmedAccountSwitch = false,
                progress = ReadingProgressRestoreReport.Applied()
            )
        )

        assertEquals(ReadingProgressRestoreReport.Applied(), report.readingProgress)
        val summary = report.summary(strings)
        assertEquals(
            strings.format(
                R.string.settings_backup_summary_restored_with_progress,
                expectedRestoredSummary(readingProgress = true)
            ),
            summary
        )
        assertTrue(summary, summary.contains("阅读进度"))
        assertFalse("nothing is left for a sync", summary.contains("同步后会补回"))
        assertFalse("the summary must not claim read marks were untouched", summary.contains("未被修改"))
    }

    @Test
    fun summary_saysTheRestComesAfterTheSync_whenSomeRowsAreStillStaged() = runBlocking {
        val report = appliedReport(
            apply(
                backup(userId = "111", username = "alice", apiKey = "KEY_ALICE_ROTATED"),
                confirmedAccountSwitch = false,
                progress = ReadingProgressRestoreReport.Applied(pendingItems = 2, pendingAttachments = 1)
            )
        )

        val summary = report.summary(strings)
        assertEquals(
            strings.format(
                R.string.settings_backup_summary_with_note,
                strings.format(
                    R.string.settings_backup_summary_restored_with_progress,
                    expectedRestoredSummary()
                ),
                strings[R.string.settings_backup_progress_pending_sync]
            ),
            summary
        )
        assertTrue(summary, summary.contains("文库同步后会补回阅读进度"))
        assertFalse("a partly staged progress is not listed as restored", summary.contains("、阅读进度"))
    }

    @Test
    fun summary_saysReadingProgressWasNotRestored_forAForeignAccountOrAFailure() = runBlocking {
        // A foreign account is refused before anything could be written, so the plain "local data
        // untouched" line is still true for it. A restore that failed may already have written a
        // mark, so its base line must not promise that either.
        val cases = listOf(
            ReadingProgressRestoreReport.ForeignAccount to R.string.settings_backup_summary_restored,
            ReadingProgressRestoreReport.Failed to R.string.settings_backup_summary_restored_with_progress
        )
        for ((progress, base) in cases) {
            val report = appliedReport(
                apply(
                    backup(userId = "111", username = "alice", apiKey = "KEY_ALICE_ROTATED"),
                    confirmedAccountSwitch = false,
                    progress = progress
                )
            )

            val summary = report.summary(strings)
            assertEquals(
                strings.format(
                    R.string.settings_backup_summary_with_note,
                    strings.format(base, expectedRestoredSummary()),
                    strings[R.string.settings_backup_progress_not_restored]
                ),
                summary
            )
            assertTrue(summary, summary.contains("阅读进度没有恢复"))
        }
    }

    @Test
    fun summary_stillPromisesUntouchedLocalData_forABackupWithoutProgress() = runBlocking {
        val report = appliedReport(
            apply(
                backup(userId = "111", username = "alice", apiKey = "KEY_ALICE_ROTATED"),
                confirmedAccountSwitch = false
            )
        )

        assertEquals(ReadingProgressRestoreReport.NotIncluded, report.readingProgress)
        val summary = report.summary(strings)
        assertEquals(
            strings.format(R.string.settings_backup_summary_restored, expectedRestoredSummary()),
            summary
        )
        assertFalse(summary, summary.contains("阅读进度"))
    }

    @Test
    fun aFailingProgressRestore_neverFailsTheImport() = runBlocking {
        val payload = backup(userId = "111", username = "alice", apiKey = "KEY_ALICE_ROTATED")
        val failingStep = stepWith(
            ConfigBackupImportEffects(
                clearPreviousAccountData = { events += "clear-previous-account" },
                signOutOneDrive = { events += "sign-out-onedrive" },
                writeConfiguration = {
                    events += "write"
                    ConfigBackupManager.apply(prefs, payload, strings)
                },
                adoptRestoredOneDriveSession = { write -> write() },
                // The configuration is already written when this runs; its failure must stay in
                // the report instead of turning the import into an error.
                restoreReadingProgress = { throw IOException("disk full") }
            )
        )

        val report = appliedReport(
            failingStep.apply(plan(payload), confirmedAccountSwitch = false)
        )

        assertEquals(ReadingProgressRestoreReport.Failed, report.readingProgress)
        assertTrue(report.restoredZotero)
        assertEquals("KEY_ALICE_ROTATED", prefs.zoteroApiKey)
        assertEquals("111", prefs.zoteroUserId)
        assertTrue(report.summary(strings), report.summary(strings).contains("阅读进度没有恢复"))
    }

    @Test
    fun plan_listsReadingProgressInTheSwitchConfirmation_onlyWhenItHasAnOwner() {
        val withProgress = backup().copy(
            progress = ReadingProgressConfigBackup(
                items = listOf(ReadingProgressItem(k = "ITEM1", r = true, t = 10))
            )
        )
        val confirmation = ConfigBackupManager.planImport("111", "alice", withProgress, strings)
            .accountSwitchConfirmation
        assertNotNull(confirmation)
        val listed = confirmation!!
        assertTrue(listed, listed.contains(strings[R.string.settings_backup_restored_reading_progress]))
        assertTrue(
            "the backup's own progress comes back, so only the previous account's is lost:\n$listed",
            listed.contains("上一个账号的已读标记与阅读位置不会带入新账号")
        )
        assertFalse(
            "the confirmation must not say the restored progress cannot be recovered:\n$listed",
            listed.contains(ZoteroAccountSwitchCopy.irrecoverable(strings))
        )

        // No owning account in the backup: the confirmation must not promise progress the account
        // rule will refuse, even though the section is present.
        val ownerless = withProgress.copy(
            zotero = ZoteroConfigBackup(apiKey = "KEY_BOB", userId = "  ", username = "bob")
        )
        val ownerlessConfirmation = ConfigBackupManager.planImport("111", "alice", ownerless, strings)
            .accountSwitchConfirmation
        assertNotNull(ownerlessConfirmation)
        val ownerlessListed = ownerlessConfirmation!!
        assertFalse(
            ownerlessListed,
            ownerlessListed.contains(strings[R.string.settings_backup_restored_reading_progress])
        )
    }
}
