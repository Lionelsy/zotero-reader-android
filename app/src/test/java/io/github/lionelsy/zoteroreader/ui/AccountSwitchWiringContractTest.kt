package io.github.lionelsy.zoteroreader.ui

import android.content.Intent
import android.net.Uri
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupException
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportOutcome
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportPlan
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPayload
import io.github.lionelsy.zoteroreader.data.backup.OneDriveConfigBackup
import io.github.lionelsy.zoteroreader.data.backup.PreferencesConfigBackup
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressAttachment
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressConfigBackup
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressGroups
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressItem
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressRestore
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressRestoreReport
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressStore
import io.github.lionelsy.zoteroreader.data.backup.ZoteroConfigBackup
import io.github.lionelsy.zoteroreader.data.backup.readingProgressWiring
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressAttachmentRow
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressItemRow
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthManager
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.CredentialResilienceBridge
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchCopy
import io.github.lionelsy.zoteroreader.domain.AccountSwitchCleanupReport
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CleanupFailureReason
import io.github.lionelsy.zoteroreader.domain.CleanupStep
import io.github.lionelsy.zoteroreader.domain.CleanupStepOutcome
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveSignOut
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearReport
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.domain.ZoteroKeySaveOutcome
import io.github.lionelsy.zoteroreader.ui.settings.ConfigBackupDialogPrompt
import io.github.lionelsy.zoteroreader.ui.settings.ConfigBackupImportDecision
import io.github.lionelsy.zoteroreader.ui.settings.ConfigBackupImportUiState
import io.github.lionelsy.zoteroreader.ui.settings.ConfigBackupMode
import io.github.lionelsy.zoteroreader.ui.settings.zoteroKeySwitchDialogActions
import io.github.lionelsy.zoteroreader.ui.settings.zoteroKeySwitchDialogState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * JVM behaviour tests for the two paths that move the device to another Zotero account (Key
 * change, backup import), the library pointers both clear paths drop, the Settings dialogs and
 * callbacks that carry the answers, and the backup export's optional progress read.
 *
 * [MainViewModel] cannot be built on the plain JVM (see `ClearAllDataFlowTest`), so the rules live
 * in pure Kotlin units that the ViewModel delegates to; these tests drive those units directly with
 * recording fakes and assert what they call, in which order, and what reaches the user-facing state.
 */
class AccountSwitchWiringContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()

    private fun keyInfo(
        userId: String,
        username: String,
        key: String = "KEY_$userId"
    ) = ZoteroKeyInfo(
        userId = userId,
        username = username,
        key = key,
        canReadLibrary = true
    )

    private fun backupPayload(
        apiKey: String? = "KEY_BOB",
        userId: String? = "222",
        username: String? = "bob",
        progress: ReadingProgressConfigBackup? = null
    ) = ConfigBackupPayload(
        zotero = ZoteroConfigBackup(
            apiKey = apiKey,
            userId = userId,
            username = username,
            readOnlyVerified = true
        ),
        oneDrive = OneDriveConfigBackup(
            clientId = "backup-client",
            basePath = "Zotero/storage",
            refreshToken = "backup-refresh",
            accountEmail = "bob@example.com",
            accountDisplayName = "Bob"
        ),
        preferences = PreferencesConfigBackup(showAutoTags = true),
        progress = progress
    )

    private fun devicePrefs() = AppPreferences.createForTesting(
        secretStore = PersistentFakeSecretStore(strings),
        strings = strings
    ).apply {
        zoteroApiKey = "KEY_ALICE"
        zoteroUserId = "111"
        zoteroUsername = "alice"
        zoteroReadOnlyVerified = true
        oneDriveClientId = "device-client"
        oneDriveAccessToken = "device-access"
        oneDriveRefreshToken = "device-refresh"
        oneDriveAccountEmail = "alice@example.com"
        oneDriveAccountDisplayName = "Alice"
        showAutoTags = false
    }

    // -------------------------------------------------------------------------
    // Key change
    // -------------------------------------------------------------------------

    @Test
    fun keyChange_resetsTheSelectionAndReaderSession_onTheConfirmedPathOnly_andBeforeTheRepositoryClears() =
        runBlocking {
            val events = mutableListOf<String>()
            var state: ZoteroKeyValidationUiState = ZoteroKeyValidationUiState.Idle
            var verifyResult: Result<ZoteroKeyInfo> = Result.success(keyInfo("111", "alice"))
            var saveResult: Result<ZoteroKeySaveOutcome> =
                Result.success(ZoteroKeySaveOutcome.Saved(keyInfo("111", "alice"), switchedAccount = false))
            val saved = mutableListOf<Pair<ZoteroKeyInfo, Boolean>>()
            val errors = mutableListOf<Throwable>()
            val controller = ZoteroKeyChangeController(
                state = { state },
                setState = { state = it },
                verifyApiKey = { key ->
                    events += "verify:$key"
                    verifyResult
                },
                saveVerifiedApiKey = { info, consent ->
                    events += "save:${info.userId}:$consent"
                    saveResult
                },
                resetSelectionAndReaderSession = { events += "reset" },
                isStaleEpoch = { false },
                strings = strings,
                onSaved = { info, switchedAccount ->
                    events += "saved:${info.userId}:$switchedAccount"
                    saved += info to switchedAccount
                },
                onError = { error ->
                    events += "error:${error.message}"
                    errors += error
                }
            )

            // Step 1 verifies and only then stores; it never resets or sends a consent.
            controller.verifyAndSave("KEY_ALICE", startedEpoch = 0L)

            assertEquals(
                listOf("verify:KEY_ALICE", "save:111:null", "saved:111:false"),
                events
            )
            assertFalse("verifying must not reset the reader session", events.contains("reset"))
            assertTrue(errors.isEmpty())
            assertEquals(listOf(keyInfo("111", "alice") to false), saved)

            // A failed verification neither stores nor resets anything.
            events.clear()
            saved.clear()
            verifyResult = Result.failure(IOException("rejected"))
            controller.verifyAndSave("KEY_BAD", startedEpoch = 0L)
            assertEquals(listOf("verify:KEY_BAD", "error:rejected"), events)
            assertFalse(events.any { it.startsWith("save:") })
            assertFalse(events.contains("reset"))

            // A Key of another account waits for consent; the library and pointer state stay.
            events.clear()
            val bob = keyInfo("222", "bob")
            verifyResult = Result.success(bob)
            saveResult = Result.success(
                ZoteroKeySaveOutcome.ConfirmationRequired(
                    currentUserId = "111",
                    currentUsername = "alice"
                )
            )
            controller.verifyAndSave("KEY_BOB", startedEpoch = 0L)
            assertEquals(listOf("verify:KEY_BOB", "save:222:null"), events)
            assertFalse(events.contains("reset"))
            val pending = state as ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
            assertEquals(bob, pending.keyInfo)
            assertEquals("111", pending.currentUserId)
            assertEquals("alice", pending.currentUsername)

            // The confirmed path resets before the repository stores and clears, naming the
            // account captured with the dialog as the consent.
            events.clear()
            saveResult = Result.success(ZoteroKeySaveOutcome.Saved(bob, switchedAccount = true))
            controller.confirmSwitch(waitForWriters = { 0L }, stopTransfers = {})
            assertEquals(
                listOf("reset", "save:222:111", "saved:222:true"),
                events
            )
            assertTrue("the reset must come before the repository clears", events.indexOf("reset") < events.indexOf("save:222:111"))
            assertEquals("the consent names the account the dialog showed", "111", events.single { it.startsWith("save:222:") }.substringAfterLast(':'))
            assertTrue(events.none { it == "save:222:null" })
            assertEquals(listOf(bob to true), saved)

            // Cancelling returns to Idle without touching anything else.
            events.clear()
            state = ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation(
                keyInfo = bob,
                currentUserId = "111",
                currentUsername = "alice"
            )
            assertTrue(controller.cancelSwitch())
            assertEquals(ZoteroKeyValidationUiState.Idle, state)
            assertTrue("cancel must trigger no verification, save or reset", events.isEmpty())
            assertFalse("nothing is pending any more", controller.cancelSwitch())
            assertEquals(ZoteroKeyValidationUiState.Idle, state)
        }

    // -------------------------------------------------------------------------
    // Backup import
    // -------------------------------------------------------------------------

    private class RecordingAuth(
        private val events: MutableList<String>
    ) : OneDriveAuthService {
        private val state = MutableStateFlow(OneDriveAccountInfo(isSignedIn = false))
        override val accountState: StateFlow<OneDriveAccountInfo> = state

        var adoptCalls = 0
        var signOutCalls = 0
        var otherCalls = 0
            private set

        private fun recordOther(name: String) {
            otherCalls++
            events += "auth-$name"
        }

        private fun <T> unexpected(name: String): Result<T> {
            recordOther(name)
            return Result.failure(UnsupportedOperationException("unexpected auth call: $name"))
        }

        override fun buildAuthorizeIntent(clientId: String): Result<Intent> =
            unexpected("build-authorize")

        override fun buildReauthorizeIntent(clientId: String): Result<Intent> =
            unexpected("build-reauthorize")

        override fun hasActiveOAuthSession(): Boolean {
            recordOther("has-active-oauth-session")
            return false
        }

        override fun isValidPendingOAuthCallback(redirectUri: Uri): Boolean {
            recordOther("is-valid-pending-callback")
            return false
        }

        override suspend fun handleAuthCallback(redirectUri: Uri): Result<OneDriveAccountInfo> =
            unexpected("handle-auth-callback")

        override suspend fun getValidAccessToken(): Result<String> =
            unexpected("get-valid-access-token")

        override suspend fun forceRefreshAccessToken(): Result<String> =
            unexpected("force-refresh-access-token")

        override suspend fun signOut() {
            signOutCalls++
            events += "auth-sign-out"
            state.value = OneDriveAccountInfo(isSignedIn = false)
        }

        override suspend fun signOutForGood(): OneDriveSignOut {
            recordOther("sign-out-for-good")
            return OneDriveSignOut.SIGNED_OUT
        }

        override suspend fun <T> adoptRestoredSession(restore: () -> T): T {
            adoptCalls++
            events += "adopt-begin"
            val result = restore()
            events += "write"
            state.value = OneDriveAccountInfo(isSignedIn = true)
            events += "adopt-end"
            return result
        }

        override suspend fun handlePastedCallbackUrl(raw: String): Result<OneDriveAccountInfo> =
            unexpected("handle-pasted-callback-url")

        override fun oauthCallbackRejection(redirectUri: Uri): OAuthCallbackRejection? {
            recordOther("oauth-callback-rejection")
            return null
        }

        override fun cancelPendingOAuthSession() {
            recordOther("cancel-pending-oauth-session")
        }
    }

    /**
     * Wraps a real auth manager to record what a flow asks of [OneDriveAuthService]; the in-flight
     * counter lets a refresh observed on the manager be attributed to its adoption or not.
     */
    private class DelegatingRecordingAuth(
        private val delegate: OneDriveAuthService,
        private val events: MutableList<String>
    ) : OneDriveAuthService by delegate {
        var adoptCalls = 0
            private set
        var signOutCalls = 0
            private set
        var adoptInFlight = 0
            private set

        override suspend fun signOut() {
            signOutCalls++
            events += "auth-sign-out"
            delegate.signOut()
        }

        override suspend fun <T> adoptRestoredSession(restore: () -> T): T {
            adoptCalls++
            events += "adopt-begin"
            adoptInFlight++
            try {
                val result = delegate.adoptRestoredSession {
                    restore().also { events += "write" }
                }
                events += "adopt-end"
                return result
            } finally {
                adoptInFlight--
            }
        }
    }

    private class FakeProgressStore : ReadingProgressStore {
        val items = LinkedHashMap<String, ReadingProgressItemRow>()
        val attachments = LinkedHashMap<String, ReadingProgressAttachmentRow>()
        val itemWrites = mutableListOf<ReadingProgressItem>()
        val attachmentWrites = mutableListOf<ReadingProgressAttachment>()
        var reads = 0

        override suspend fun itemRows(keys: List<String>): Map<String, ReadingProgressItemRow> {
            reads++
            return keys.mapNotNull { key -> items[key]?.let { key to it } }.toMap()
        }

        override suspend fun attachmentRows(keys: List<String>): Map<String, ReadingProgressAttachmentRow> {
            reads++
            return keys.mapNotNull { key -> attachments[key]?.let { key to it } }.toMap()
        }

        override suspend fun writeItem(item: ReadingProgressItem) {
            itemWrites += item
            val local = items[item.k] ?: return
            if (local.lastReadAt != 0L) return
            items[item.k] = local.copy(isRead = item.r, lastReadAt = item.t)
        }

        override suspend fun writeAttachment(attachment: ReadingProgressAttachment) {
            attachmentWrites += attachment
            val local = attachments[attachment.k] ?: return
            if (local.lastReadPage != 0) return
            attachments[attachment.k] = local.copy(
                lastReadPage = attachment.p,
                totalPages = if (attachment.n > 0) attachment.n else local.totalPages
            )
        }
    }

    private fun importFlow(
        prefs: AppPreferences,
        auth: OneDriveAuthService,
        restore: ReadingProgressRestore,
        events: MutableList<String>,
        onGroupsApplied: (Set<String>, Set<String>) -> Unit = { _, _ -> }
    ) = ConfigBackupImportFlow(
        currentUserId = { prefs.zoteroUserId },
        currentUsername = { prefs.zoteroUsername },
        prefs = prefs,
        oneDriveAuth = auth,
        readingProgressRestore = restore,
        onGroupsApplied = { collapsed, pinned ->
            onGroupsApplied(collapsed, pinned)
            events += "groups-published"
        },
        signOutOneDrive = { auth.signOut() },
        clearPreviousAccountData = { events += "clear-previous" },
        strings = strings
    )

    @Test
    fun import_step1HasNoSideEffects_andStep2ResetsBeforeTheLibraryIsCleared() = runBlocking {
        val prefs = devicePrefs()
        val before = listOf(
            prefs.zoteroApiKey,
            prefs.zoteroUserId,
            prefs.zoteroUsername,
            prefs.oneDriveClientId,
            prefs.oneDriveRefreshToken,
            prefs.showAutoTags
        )
        val events = mutableListOf<String>()
        val auth = RecordingAuth(events)
        val store = FakeProgressStore()
        val filesDir = tempFolder.newFolder("import-files")
        val pendingFile = File(filesDir, ReadingProgressRestore.PENDING_FILE_NAME)
        val restore = ReadingProgressRestore(
            pendingFile = pendingFile,
            currentUserId = { prefs.zoteroUserId },
            library = store,
            groups = ReadingProgressGroups(
                collapsed = { emptySet() },
                pinned = { emptySet() },
                save = { _, _ -> events += "groups-saved" }
            )
        )
        val flow = importFlow(prefs, auth, restore, events)
        val passphrase = "correct horse battery".toCharArray()
        val backup = backupPayload()
        assertFalse("the restored session starts signed out", auth.accountState.value.isSignedIn)

        // Step 1 decrypts and decides only: no clear, sign-out, reset, restore, apply or adopt.
        val encoded = ConfigBackupManager.encode(backup, passphrase, strings)
        val plan = flow.inspect(encoded, passphrase)

        assertTrue(plan.switchesZoteroAccount)
        assertNotNull(plan.accountSwitchConfirmation)
        assertEquals("inspecting writes nothing of the device", before, listOf(
            prefs.zoteroApiKey,
            prefs.zoteroUserId,
            prefs.zoteroUsername,
            prefs.oneDriveClientId,
            prefs.oneDriveRefreshToken,
            prefs.showAutoTags
        ))
        assertTrue("inspect must not run any effect: $events", events.isEmpty())
        assertEquals(0, store.reads)
        assertFalse(pendingFile.exists())
        assertEquals(0, auth.adoptCalls)
        assertEquals(0, auth.signOutCalls)
        assertEquals(0, auth.otherCalls)

        // Applying without consent refuses before any side effect (the whole plan is passed in).
        val refused = flow.apply(plan, confirmedAccountSwitch = false)
        assertEquals(ConfigBackupImportOutcome.NeedsAccountSwitchConfirmation, refused)
        assertTrue("an unconfirmed import touches nothing: $events", events.isEmpty())
        assertEquals(0, auth.adoptCalls)
        assertEquals(0, auth.signOutCalls)
        assertEquals(0, auth.otherCalls)
        assertEquals(before, listOf(
            prefs.zoteroApiKey,
            prefs.zoteroUserId,
            prefs.zoteroUsername,
            prefs.oneDriveClientId,
            prefs.oneDriveRefreshToken,
            prefs.showAutoTags
        ))

        // Applying with consent: clear, sign out, adopt through adoptRestoredSession(write), and
        // restore progress with the payload's progress section and backup account.
        val progress = ReadingProgressConfigBackup(
            items = listOf(
                ReadingProgressItem(k = "ITEM_A", r = true, t = 1_000L),
                ReadingProgressItem(k = "ITEM_B", r = true, t = 2_000L)
            ),
            attachments = listOf(ReadingProgressAttachment(k = "ATT_A", p = 3, n = 10)),
            collapsedCollectionKeys = listOf("C2"),
            pinnedCollectionKeys = listOf("P2")
        )
        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L)
        store.attachments["ATT_A"] = ReadingProgressAttachmentRow("ATT_A", lastReadPage = 0, totalPages = 0)
        val groupsApplied = mutableListOf<Pair<Set<String>, Set<String>>>()
        val applyingFlow = importFlow(prefs, auth, restore, events) { collapsed, pinned ->
            groupsApplied += collapsed to pinned
        }
        val applyingBackup = backupPayload(progress = progress)
        val applyingPlan = ConfigBackupManager.planImport(
            currentUserId = "111",
            currentUsername = "alice",
            payload = applyingBackup,
            strings = strings
        )
        assertTrue(applyingPlan.switchesZoteroAccount)

        val outcome = applyingFlow.apply(applyingPlan, confirmedAccountSwitch = true)

        assertTrue("expected applied, got $outcome", outcome is ConfigBackupImportOutcome.Applied)
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        val report = (outcome as ConfigBackupImportOutcome.Applied).report
        assertTrue(report.clearedPreviousAccountData)
        assertTrue(report.restoredZotero)
        assertTrue(report.restoredOneDrive)
        assertEquals(
            ReadingProgressRestoreReport.Applied(pendingItems = 1, pendingAttachments = 0),
            report.readingProgress
        )
        assertEquals(
            "clear, sign out, adopt the session around the write, then restore progress",
            listOf(
                "clear-previous",
                "auth-sign-out",
                "adopt-begin",
                "write",
                "adopt-end",
                "groups-saved",
                "groups-published"
            ),
            events
        )
        assertEquals("the restored session is adopted once, in the write's own call", 1, auth.adoptCalls)
        assertEquals(1, auth.signOutCalls)
        assertEquals(
            "only signOut and adoptRestoredSession touch OneDrive auth",
            0,
            auth.otherCalls
        )
        assertTrue("adoption is what signs the session in", auth.accountState.value.isSignedIn)
        assertEquals("KEY_BOB", prefs.zoteroApiKey)
        assertEquals("222", prefs.zoteroUserId)
        assertEquals("backup-client", prefs.oneDriveClientId)
        assertEquals("backup-refresh", prefs.oneDriveRefreshToken)
        assertEquals("the local rows the backup named got the backup's progress", listOf("ITEM_A"), store.itemWrites.map { it.k })
        assertEquals(listOf("ATT_A"), store.attachmentWrites.map { it.k })
        assertTrue("the unmatched row is staged under the backup account's staging file", pendingFile.isFile)
        val staged = pendingFile.readBytes().toString(Charsets.UTF_8)
        assertTrue(staged, staged.contains("\"userId\":\"222\""))
        assertTrue(staged, staged.contains("ITEM_B"))
        assertEquals(setOf("C2"), groupsApplied.single().first)
        assertEquals(setOf("P2"), groupsApplied.single().second)

        // dropPreviousAccount helper: the pointer reset runs on the injected main dispatcher before
        // the library is cleared, and the staged progress is discarded after the wipe.
        val dropEvents = mutableListOf<String>()
        val mainDispatcher = RecordingDispatcher(dropEvents, "main-dispatch")
        dropPreviousAccountLocalDataForImport(
            mainDispatcher = mainDispatcher,
            resetSelectionAndReaderSession = { dropEvents += "reset" },
            clearLibraryRows = { dropEvents += "clear-rows" },
            discardStagedProgress = { dropEvents += "discard-pending"; CleanupStepOutcome.Completed },
            clearParseFailureCounts = { dropEvents += "clear-parse-failures" },
            clearPendingFullRefetch = { dropEvents += "clear-full-refetch" },
            clearPdfCache = { dropEvents += "clear-pdf-cache"; PdfCacheClearReport() }
        )
        assertEquals(
            listOf(
                "main-dispatch",
                "reset",
                "clear-rows",
                "discard-pending",
                "clear-parse-failures",
                "clear-full-refetch",
                "clear-pdf-cache"
            ),
            dropEvents
        )
        assertTrue(dropEvents.indexOf("reset") < dropEvents.indexOf("clear-rows"))
        assertTrue(
            "the staging belongs to the library that is being wiped",
            dropEvents.indexOf("discard-pending") > dropEvents.indexOf("clear-rows")
        )
    }

    @Test
    fun import_adoptsTheRestoredOneDriveSessionThroughAdoptRestoredSession_andNotCacheOnlyRefresh() =
        runBlocking {
            val prefs = devicePrefs()
            val tokenRequests = mutableListOf<String>()
            val tokenClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val body = Buffer().also { buffer ->
                        request.body?.writeTo(buffer)
                    }.readUtf8()
                    tokenRequests += body
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            (
                                "{\"token_type\":\"Bearer\",\"expires_in\":3600," +
                                    "\"access_token\":\"restored-access\"," +
                                    "\"refresh_token\":\"rotated-refresh\"," +
                                    "\"scope\":\"Files.Read User.Read offline_access\"}"
                                ).toResponseBody("application/json".toMediaType())
                        )
                        .build()
                }
                .build()
            val auth = OneDriveAuthManager(
                prefs = prefs,
                okHttpClient = tokenClient,
                tokenEndpoint = "https://example.invalid/token",
                graphMeEndpoint = "https://example.invalid/me",
                strings = strings
            )
            // The manager is bound to the device's previous Client ID at construction.
            assertEquals("device-client", prefs.oneDriveClientId)
            assertEquals(0, tokenRequests.size)

            val events = mutableListOf<String>()
            val recordingAuth = DelegatingRecordingAuth(auth, events)
            var refreshAccountStateCalls = 0
            var refreshesOutsideAdopt = 0
            auth.onRefreshAccountStateFromPrefs = {
                refreshAccountStateCalls++
                events += "refresh-account-state"
                if (recordingAuth.adoptInFlight == 0) refreshesOutsideAdopt++
            }
            val store = FakeProgressStore()
            val restore = ReadingProgressRestore(
                pendingFile = File(
                    tempFolder.newFolder("adopt-session-files"),
                    ReadingProgressRestore.PENDING_FILE_NAME
                ),
                currentUserId = { prefs.zoteroUserId },
                library = store,
                groups = ReadingProgressGroups(
                    collapsed = { emptySet() },
                    pinned = { emptySet() },
                    save = { _, _ -> }
                )
            )
            val flow = importFlow(prefs, recordingAuth, restore, events)
            val plan = ConfigBackupManager.planImport(
                currentUserId = "111",
                currentUsername = "alice",
                payload = backupPayload(),
                strings = strings
            )
            assertTrue(plan.switchesZoteroAccount)

            val outcome = flow.apply(plan, confirmedAccountSwitch = true)

            assertTrue("expected applied, got $outcome", outcome is ConfigBackupImportOutcome.Applied)
            assertTrue(
                "every credential write of the import must be persisted",
                CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
            )
            assertEquals("backup-client", prefs.oneDriveClientId)
            assertEquals("backup-refresh", prefs.oneDriveRefreshToken)
            assertTrue(
                "the adopted session must show as signed in",
                auth.accountState.value.isSignedIn
            )
            assertEquals(1, recordingAuth.adoptCalls)
            assertEquals(1, recordingAuth.signOutCalls)
            assertEquals(
                "the apply path signs out, then adopts the write and its own account refresh",
                listOf(
                    "clear-previous",
                    "auth-sign-out",
                    "adopt-begin",
                    "write",
                    "refresh-account-state",
                    "adopt-end"
                ),
                events
            )
            assertEquals(
                "the account cache is refreshed only by adoptRestoredSession's own rebind",
                1,
                refreshAccountStateCalls
            )
            assertEquals(
                "apply must never call refreshAccountStateFromPrefs itself",
                0,
                refreshesOutsideAdopt
            )

            // The cache-only refresh leaves the manager bound to the previous Client ID, so the
            // first token request after the import reports client_id_changed and wipes the
            // restored session. Only adoption in the write's own call rebinds before the token
            // request, which is what makes the restored session usable.
            val token = auth.getValidAccessToken()
            assertTrue(
                "the restored session must be usable without client_id_changed: ${token.exceptionOrNull()}",
                token.isSuccess
            )
            assertEquals("restored-access", token.getOrThrow())
            assertEquals(1, tokenRequests.size)
            val requestBody = tokenRequests.single()
            assertTrue(requestBody, requestBody.contains("client_id=backup-client"))
            assertTrue(requestBody, requestBody.contains("refresh_token=backup-refresh"))
            assertEquals("restored-access", prefs.oneDriveAccessToken)
        }

    private class RecordingDispatcher(
        private val events: MutableList<String>,
        private val label: String
    ) : CoroutineDispatcher() {
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            events += label
            block.run()
        }
    }

    @Test
    fun theApplicationWiresTheAfterSyncPass_andDropsTheStagingWhenTheAccountChanges() = runBlocking {
        val filesDir = tempFolder.newFolder("app-files")
        val store = FakeProgressStore()
        val events = mutableListOf<String>()
        var collapsed = setOf("LOCAL_C")
        var pinned = setOf("LOCAL_P")
        val wiring = readingProgressWiring(
            filesDir = filesDir,
            currentUserId = { "111" },
            library = store,
            groups = ReadingProgressGroups(
                collapsed = { collapsed },
                pinned = { pinned },
                save = { newCollapsed, newPinned ->
                    collapsed = newCollapsed
                    pinned = newPinned
                }
            ),
            clearPdfCache = { events += "clear-pdf-cache"; PdfCacheClearReport() }
        )
        val pendingFile = File(filesDir, ReadingProgressRestore.PENDING_FILE_NAME)
        val progress = ReadingProgressConfigBackup(
            items = listOf(
                ReadingProgressItem(k = "ITEM_A", r = true, t = 1_000L),
                ReadingProgressItem(k = "ITEM_B", r = true, t = 2_000L)
            ),
            collapsedCollectionKeys = listOf("C2"),
            pinnedCollectionKeys = listOf("P2")
        )

        // Staging lives under the supplied filesDir, not a cache directory.
        wiring.restore.restore(progress, backupUserId = "111")
        assertTrue("the staging sits in filesDir", pendingFile.isFile)
        assertEquals("the supplied filesDir", filesDir, pendingFile.parentFile)

        // A successful sync runs the after-sync backfill and removes the emptied staging.
        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L)
        store.items["ITEM_B"] = ReadingProgressItemRow("ITEM_B", isRead = false, lastReadAt = 0L)
        wiring.onSyncCompleted()
        assertTrue("the backfill ran", store.itemWrites.any { it.k == "ITEM_B" })
        assertFalse(pendingFile.exists())

        // An account switch clears the PDF cache and drops the staging of the old library.
        events.clear()
        val unmatchedProgress = ReadingProgressConfigBackup(
            items = listOf(ReadingProgressItem(k = "ITEM_C", r = true, t = 3_000L))
        )
        wiring.restore.restore(unmatchedProgress, backupUserId = "111")
        assertTrue(pendingFile.isFile)
        wiring.onAccountSwitched()
        assertEquals(listOf("clear-pdf-cache"), events)
        assertFalse("the switch drops the staged progress", pendingFile.exists())
        assertEquals(setOf("LOCAL_C", "C2"), collapsed)
        assertEquals(setOf("LOCAL_P", "P2"), pinned)
    }

    @Test
    fun anAccountSwitchDropsEveryLibraryPointerThatClearAllDrops() = runBlocking {
        val events = mutableListOf<String>()
        val coordinator = ReaderRequestCoordinator()
        val pointers = LibraryUiPointers(
            readerCoordinator = coordinator,
            cancelLastReadAtWrites = { events += "cancel-last-read" },
            cancelAttachmentDownload = { key -> events += "cancel-download:$key" },
            initialSortOrder = ItemSortOrder.TITLE_ASC
        )
        val attachment = AttachmentEntity(
            key = "ATT1",
            parentItemKey = "ITEM1",
            contentType = "application/pdf"
        )
        val pendingKey = ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation(
            keyInfo = keyInfo("222", "bob"),
            currentUserId = "111",
            currentUsername = "alice"
        )

        fun fillPointers() {
            pointers.pdfSession.value = PdfDocumentSession(
                itemKey = "ITEM1",
                itemTitle = "Paper",
                activeAttachment = attachment,
                filePath = "/tmp/paper.pdf"
            )
            pointers.pdfSwitchProgress.value = PdfSwitchProgress(
                targetAttachment = attachment,
                targetPageIndex = 2
            )
            pointers.failedPdfSwitchKeys.value = setOf("ATT_FAILED")
            pointers.selectedItemKey.value = "ITEM1"
            pointers.openNoteTarget.value = NoteViewerTarget(
                note = NoteEntity(key = "NOTE1"),
                parentItemTitle = "Paper"
            )
            pointers.prefetchState.value = CollectionPrefetchState(
                collectionKey = "COL1",
                collectionName = "Collection",
                completed = 1,
                total = 3
            )
            pointers.keyValidation.value = pendingKey
            pointers.localCopyMismatchPrompt.value = LocalCopyMismatchPrompt(
                attachment = attachment,
                item = ItemEntity(key = "ITEM1", itemType = "journalArticle", title = "Paper"),
                allPdfAttachments = listOf(attachment),
                initialPageOverride = null,
                hasOneDriveSource = false
            )
            pointers.oneDriveAuthBrowserLabel.value = "Edge"
            pointers.sortOrder.value = ItemSortOrder.TITLE_ASC
            pointers.lastRequestedFullSync = true
        }

        val switchJob = CoroutineScopeHolder.job()
        val prefetchJob = CoroutineScopeHolder.job()
        val openJob = CoroutineScopeHolder.job()
        fillPointers()
        coordinator.begin(ReaderRequestCoordinator.Kind.OPEN, "ATT1")
        // A switch is a file task like any open: several may be downloading at once.
        pointers.activeOpenAttachmentJobs["ATT2"] = openJob
        pointers.activeOpenAttachmentJobs["ATT3"] = switchJob
        pointers.activePrefetchJob = prefetchJob

        pointers.resetSelectionAndReaderSession()

        assertNull(pointers.pdfSession.value)
        assertNull(pointers.pdfSwitchProgress.value)
        assertEquals(emptySet<String>(), pointers.failedPdfSwitchKeys.value)
        assertNull(pointers.selectedItemKey.value)
        assertNull(pointers.openNoteTarget.value)
        assertNull(pointers.prefetchState.value)
        assertNull(pointers.localCopyMismatchPrompt.value)
        assertNull(pointers.lastRequestedFullSync)
        assertNull(pointers.activePrefetchJob)
        assertTrue(pointers.activeOpenAttachmentJobs.isEmpty())
        assertTrue("the account switch cancels the prefetch where it stands", prefetchJob.isCancelled)
        assertTrue("the switch's download is stopped with the library", switchJob.isCancelled)
        assertTrue(openJob.isCancelled)
        assertTrue(events.contains("cancel-last-read"))
        assertTrue("the intent's own key is cancelled", events.contains("cancel-download:ATT1"))
        assertTrue(
            "every download left in the background is cancelled by its own key",
            events.contains("cancel-download:ATT2") && events.contains("cancel-download:ATT3")
        )
        assertEquals(
            "the OneDrive browser hint belongs to the Microsoft sign-in, not the Zotero library",
            "Edge",
            pointers.oneDriveAuthBrowserLabel.value
        )
        assertEquals(ItemSortOrder.TITLE_ASC, pointers.sortOrder.value)

        // Clear-all drops every pointer too, clears the clearing-specific state; the writers are
        // stopped by the handoff first, so this only forgets their handles.
        events.clear()
        val clearPrefetchJob = CoroutineScopeHolder.job()
        fillPointers()
        coordinator.begin(ReaderRequestCoordinator.Kind.OPEN, "ATT1")
        pointers.activePrefetchJob = clearPrefetchJob
        pointers.activeOpenAttachmentJobs["ATT2"] = CoroutineScopeHolder.job()

        pointers.resetForClearAll()

        assertNull(pointers.pdfSession.value)
        assertNull(pointers.pdfSwitchProgress.value)
        assertEquals(emptySet<String>(), pointers.failedPdfSwitchKeys.value)
        assertNull(pointers.selectedItemKey.value)
        assertNull(pointers.openNoteTarget.value)
        assertNull(pointers.prefetchState.value)
        assertNull(pointers.localCopyMismatchPrompt.value)
        assertNull(pointers.lastRequestedFullSync)
        assertEquals(ZoteroKeyValidationUiState.Idle, pointers.keyValidation.value)
        assertNull(pointers.oneDriveAuthBrowserLabel.value)
        assertEquals(ItemSortOrder.DATE_ADDED_DESC, pointers.sortOrder.value)
        assertTrue(events.contains("cancel-last-read"))
        assertTrue("clear-all stops prefetch through its writer stop, not here", clearPrefetchJob.isActive)
        assertFalse(clearPrefetchJob.isCancelled)

        pointers.forgetStoppedWriters()
        clearPrefetchJob.cancel()
        assertNull(pointers.activePrefetchJob)
        assertTrue(pointers.activeOpenAttachmentJobs.isEmpty())
    }

    private object CoroutineScopeHolder {
        private val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.Unconfined
        )
        fun job() = scope.launch { awaitCancellation() }
    }

    @Test
    fun anImportNeverStartsUnderAPendingKeyConfirmation() {
        val pending = ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation(
            keyInfo = keyInfo("222", "bob"),
            currentUserId = "111",
            currentUsername = "alice"
        )
        val gate = { isClearing: Boolean, syncRunning: Boolean, keyValidation: ZoteroKeyValidationUiState, signInPending: Boolean ->
            ConfigImportGate.blockReason(
                isClearing = isClearing,
                syncRunning = syncRunning,
                keyValidation = keyValidation,
                oneDriveSignInPending = signInPending,
                strings = strings
            )
        }

        assertEquals(
            "a pending Key confirmation blocks the import with its own message",
            strings[R.string.viewmodel_config_import_blocked_pending_switch],
            gate(false, false, pending, false)
        )
        assertEquals(
            "the pending confirmation outranks a pending OneDrive sign-in",
            strings[R.string.viewmodel_config_import_blocked_pending_switch],
            gate(false, false, pending, true)
        )
        assertEquals(
            strings[R.string.viewmodel_clearing_in_progress],
            gate(true, true, pending, true)
        )
        assertEquals(
            strings[R.string.viewmodel_config_import_blocked_sync],
            gate(false, true, ZoteroKeyValidationUiState.Idle, false)
        )
        assertEquals(
            strings[R.string.viewmodel_config_import_blocked_key_validation],
            gate(false, false, ZoteroKeyValidationUiState.Validating("Verifying"), false)
        )
        assertEquals(
            "a confirmed switch that is still running blocks the import with its own message",
            strings[R.string.viewmodel_config_import_blocked_account_switch],
            gate(
                false,
                false,
                ZoteroKeyValidationUiState.Validating("Switching", accountSwitch = true),
                false
            )
        )
        assertEquals(
            strings[R.string.viewmodel_config_import_blocked_sign_in],
            gate(false, false, ZoteroKeyValidationUiState.Idle, true)
        )
        assertEquals(
            "a sign-in whose authorize intent is still being built blocks the import too",
            strings[R.string.viewmodel_config_import_blocked_sign_in],
            ConfigImportGate.blockReason(
                isClearing = false,
                syncRunning = false,
                keyValidation = ZoteroKeyValidationUiState.Idle,
                oneDriveSignInPending = false,
                strings = strings,
                oneDriveSignInBuilding = true
            )
        )
        assertNull(gate(false, false, ZoteroKeyValidationUiState.Idle, false))
        assertNull(gate(false, false, ZoteroKeyValidationUiState.Error("bad"), false))
    }

    // -------------------------------------------------------------------------
    // Settings surface
    // -------------------------------------------------------------------------

    @Test
    fun settings_neverPromisesTheLibrarySurvives_andOnlyTheConfirmationDialogConsents() {
        // The Key confirmation projects from the pending state captured with the question, not the
        // live settings that may have moved on to another account.
        val pending = ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation(
            keyInfo = keyInfo("222", "bob"),
            currentUserId = "111",
            currentUsername = "alice"
        )
        val liveSettingsUserId = "999"
        val liveSettingsUsername = "live"
        val dialog = zoteroKeySwitchDialogState(pending, busy = false, strings = strings)
        assertNotNull(dialog)
        val dialogState = dialog!!
        val message = dialogState.message
        assertTrue(message, message.contains(strings.format(R.string.data_zotero_account_switch_label_with_id, "alice", "111")))
        assertTrue(message, message.contains(strings.format(R.string.data_zotero_account_switch_label_with_id, "bob", "222")))
        assertFalse("the dialog must not name the live settings account", message.contains(liveSettingsUserId))
        assertFalse(message.contains(liveSettingsUsername))
        assertTrue(dialogState.confirmEnabled)
        assertFalse(zoteroKeySwitchDialogState(pending, busy = true, strings = strings)!!.confirmEnabled)
        assertNull(zoteroKeySwitchDialogState(ZoteroKeyValidationUiState.Idle, false, strings))
        assertNull(zoteroKeySwitchDialogState(ZoteroKeyValidationUiState.Validating("x"), false, strings))
        assertNull(
            zoteroKeySwitchDialogState(
                ZoteroKeyValidationUiState.Success("111", "alice", true, true, false, true),
                false,
                strings
            )
        )
        assertNull(zoteroKeySwitchDialogState(ZoteroKeyValidationUiState.Error("x"), false, strings))

        // Both answers reach their callbacks.
        var confirms = 0
        var cancels = 0
        val actions = zoteroKeySwitchDialogActions(
            onConfirm = { confirms++ },
            onCancel = { cancels++ }
        )
        actions.onConfirm()
        actions.onCancel()
        assertEquals(1, confirms)
        assertEquals(1, cancels)

        // Config backup: the confirmation replaces the import dialog, carries the plan's own
        // confirmation message, and only its confirm tap sends confirmedAccountSwitch = true.
        val switchingPlan = ConfigBackupManager.planImport(
            currentUserId = "111",
            currentUsername = "alice",
            payload = backupPayload(),
            strings = strings
        )
        assertTrue(switchingPlan.switchesZoteroAccount)
        assertNotNull(switchingPlan.accountSwitchConfirmation)
        val sameAccountPlan = ConfigBackupManager.planImport(
            currentUserId = "111",
            currentUsername = "alice",
            payload = backupPayload(userId = "111", username = "alice", apiKey = "KEY_ALICE"),
            strings = strings
        )
        assertNull(sameAccountPlan.accountSwitchConfirmation)

        val importState = ConfigBackupImportUiState().openMode(ConfigBackupMode.IMPORT)
        assertEquals(ConfigBackupDialogPrompt.ModeDialog(ConfigBackupMode.IMPORT), importState.prompt)

        val inspected = importState.afterInspection(switchingPlan)
        assertEquals(ConfigBackupImportDecision.AwaitingConfirmation, inspected.decision)
        assertEquals(switchingPlan, inspected.state.pendingAccountSwitch)
        val confirmation = inspected.state.prompt as ConfigBackupDialogPrompt.AccountSwitchConfirmation
        assertEquals(
            "the message is the plan's accountSwitchConfirmation",
            switchingPlan.accountSwitchConfirmation.orEmpty(),
            confirmation.message
        )
        assertEquals(switchingPlan, confirmation.plan)
        assertFalse(
            "the confirmation replaces the import dialog",
            inspected.state.prompt is ConfigBackupDialogPrompt.ModeDialog
        )

        val confirmed = inspected.state.confirmAccountSwitch()
        assertEquals(
            ConfigBackupImportDecision.Apply(switchingPlan, confirmedAccountSwitch = true),
            confirmed.decision
        )
        assertNull(confirmed.state.pendingAccountSwitch)
        assertEquals(ConfigBackupDialogPrompt.ModeDialog(ConfigBackupMode.IMPORT), confirmed.state.prompt)

        val cancelled = inspected.state.cancelAccountSwitch()
        assertEquals(ConfigBackupImportDecision.Cancelled, cancelled.decision)
        assertEquals(ConfigBackupDialogPrompt.None, cancelled.state.prompt)
        assertNull(cancelled.state.mode)
        assertNull(cancelled.state.pendingAccountSwitch)

        val direct = importState.afterInspection(sameAccountPlan)
        assertEquals(
            ConfigBackupImportDecision.Apply(sameAccountPlan, confirmedAccountSwitch = false),
            direct.decision
        )
        assertNull(direct.state.pendingAccountSwitch)
        assertEquals(ConfigBackupDialogPrompt.ModeDialog(ConfigBackupMode.IMPORT), direct.state.prompt)

        // Only the agreeing confirmation ever produces confirmedAccountSwitch = true.
        assertNull(inspected.decision as? ConfigBackupImportDecision.Apply)
        assertEquals(
            "a pending (non-confirmation) plan still hides the mode dialog",
            ConfigBackupDialogPrompt.None,
            ConfigBackupImportUiState(
                mode = ConfigBackupMode.IMPORT,
                pendingAccountSwitch = sameAccountPlan
            ).prompt
        )

        // Settings resources never promise that the library survives an account switch.
        val settingsStrings = ResourceFileAppStrings().stringByName()
            .filterKeys { it.startsWith("settings_") }
        for (overclaim in listOf("不会被删除", "本地文库与 PDF 未被修改")) {
            for ((name, text) in settingsStrings) {
                assertFalse("settings resource $name must not promise: $overclaim", text.contains(overclaim))
            }
        }
        assertEquals(
            ZoteroAccountSwitchCopy.clearedLocalData(strings),
            strings[R.string.data_zotero_account_switch_cleared_local_data]
        )
    }

    @Test
    fun mainScreenWiresBothAnswersAndBothImportSteps() = runBlocking {
        val hostPayload = backupPayload()
        val hostStrings = strings
        val host = FakeHost(hostPayload, hostStrings)
        val actions = mainSettingsActions(host)

        actions.onConfirmZoteroAccountSwitch()
        assertEquals(1, host.confirms)
        assertEquals(0, host.cancels)
        actions.onCancelZoteroAccountSwitch()
        assertEquals(1, host.cancels)

        val bytes = byteArrayOf(1, 2, 3)
        val passphrase = "secret".toCharArray()
        assertEquals(
            host.inspectResult.getOrThrow(),
            actions.onInspectConfigBackup(bytes, passphrase).getOrThrow()
        )
        assertTrue(host.inspectedBytes!!.contentEquals(bytes))
        assertTrue(host.inspectedPassphrase!!.contentEquals(passphrase))

        val plan = host.inspectResult.getOrThrow()
        assertEquals(
            "applied",
            actions.onApplyConfigBackup(plan, true).getOrThrow()
        )
        assertSame(plan, host.appliedPlan)
        assertEquals(true, host.appliedConfirmation)
        actions.onApplyConfigBackup(plan, false)
        assertEquals(false, host.appliedConfirmation)
    }

    private class FakeHost(
        payload: ConfigBackupPayload,
        strings: AppStrings
    ) : SettingsAccountSwitchHost {
        var confirms = 0
        var cancels = 0
        var inspectedBytes: ByteArray? = null
        var inspectedPassphrase: CharArray? = null
        var appliedPlan: ConfigBackupImportPlan? = null
        var appliedConfirmation: Boolean? = null
        val inspectResult = Result.success(
            ConfigBackupManager.planImport(
                currentUserId = "111",
                currentUsername = "alice",
                payload = payload,
                strings = strings
            )
        )
        val applyResult = Result.success("applied")

        override fun confirmZoteroAccountSwitch() {
            confirms++
        }

        override fun cancelZoteroAccountSwitch() {
            cancels++
        }

        override suspend fun inspectConfigBackup(
            bytes: ByteArray,
            passphrase: CharArray
        ): Result<ConfigBackupImportPlan> {
            inspectedBytes = bytes
            inspectedPassphrase = passphrase
            return inspectResult
        }

        override suspend fun applyConfigBackup(
            plan: ConfigBackupImportPlan,
            confirmedAccountSwitch: Boolean
        ): Result<String> {
            appliedPlan = plan
            appliedConfirmation = confirmedAccountSwitch
            return applyResult
        }
    }

    // -------------------------------------------------------------------------
    // Backup export
    // -------------------------------------------------------------------------

    @Test
    fun exportReadsProgressOnIo_andFailsInsteadOfExportingWithoutIt() = runBlocking {
        val prefs = devicePrefs()
        val passphrase = "correct horse battery staple".toCharArray()
        val sampleProgress = ReadingProgressConfigBackup(
            items = listOf(ReadingProgressItem(k = "ITEM_A", r = true, t = 1_000L)),
            attachments = listOf(ReadingProgressAttachment(k = "ATT_A", p = 3, n = 10)),
            collapsedCollectionKeys = listOf("C1"),
            pinnedCollectionKeys = listOf("P1")
        )

        fun exportHarness(
            readProgress: suspend () -> ReadingProgressConfigBackup,
            events: MutableList<String>
        ): Triple<ConfigBackupExport, MutableList<ReadingProgressConfigBackup?>, MutableList<ConfigBackupPayload>> {
            val captured = mutableListOf<ReadingProgressConfigBackup?>()
            val encoded = mutableListOf<ConfigBackupPayload>()
            val export = ConfigBackupExport(
                capture = { progress ->
                    captured += progress
                    events += "capture"
                    ConfigBackupManager.capture(prefs, nowMillis = 1L, progress = progress)
                },
                encode = { payload ->
                    encoded += payload
                    events += "encode"
                    ConfigBackupManager.encode(payload, passphrase, strings)
                },
                readProgress = {
                    events += "read-progress"
                    readProgress()
                },
                strings = strings,
                ioDispatcher = RecordingDispatcher(events, "io-dispatch"),
                workDispatcher = Dispatchers.Unconfined
            )
            return Triple(export, captured, encoded)
        }

        // Including progress: read on IO, capture it into the payload and encode that payload.
        val events = mutableListOf<String>()
        val (withProgress, capturedWith, encodedWith) = exportHarness(
            readProgress = { sampleProgress },
            events = events
        )
        val encrypted = withProgress.export(includeReadingProgress = true).getOrThrow()
        assertTrue(events.indexOf("io-dispatch") in 0 until events.indexOf("read-progress"))
        assertTrue(events.indexOf("read-progress") < events.indexOf("capture"))
        assertTrue(events.indexOf("capture") < events.indexOf("encode"))
        assertEquals(listOf(sampleProgress), capturedWith)
        assertEquals(sampleProgress, encodedWith.single().progress)
        val decoded = ConfigBackupManager.decode(encrypted, passphrase, strings)
        assertEquals("the progress the reader returned is in the backup", sampleProgress, decoded.progress)

        // Without progress: the reader is never called and the payload carries no progress section.
        val skippedEvents = mutableListOf<String>()
        var readerCalled = false
        val (withoutProgress, capturedWithout, encodedWithout) = exportHarness(
            readProgress = {
                readerCalled = true
                sampleProgress
            },
            events = skippedEvents
        )
        val encryptedWithout = withoutProgress.export(includeReadingProgress = false).getOrThrow()
        assertFalse("the progress read only happens for an export that asked for it", readerCalled)
        assertEquals(listOf<ReadingProgressConfigBackup?>(null), capturedWithout)
        assertNull(encodedWithout.single().progress)
        assertNull(ConfigBackupManager.decode(encryptedWithout, passphrase, strings).progress)
        assertFalse(skippedEvents.contains("read-progress"))

        // A failed read fails the whole export before capture/encode, with the user-facing message;
        // no backup is produced without the progress the user asked for.
        val failureEvents = mutableListOf<String>()
        val boom = IOException("disk unreadable")
        val (failing, capturedFailed, encodedFailed) = exportHarness(
            readProgress = { throw boom },
            events = failureEvents
        )
        val result = failing.export(includeReadingProgress = true)
        assertTrue("the export must fail instead of writing without progress", result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue("expected ConfigBackupException, got $failure", failure is ConfigBackupException)
        val error = failure as ConfigBackupException
        assertEquals(strings[R.string.settings_backup_progress_read_failed], error.message)
        assertSame(boom, error.cause)
        assertTrue("no payload is captured after a failed read", capturedFailed.isEmpty())
        assertTrue("no payload is encoded after a failed read", encodedFailed.isEmpty())
        assertFalse(failureEvents.contains("capture"))
        assertFalse(failureEvents.contains("encode"))
    }

    @Test
    fun aRunningSyncOutranksAConfirmedSwitchAtTheImportGate() {
        val switching = ZoteroKeyValidationUiState.Validating("Switching", accountSwitch = true)
        // The gate keeps its baseline priority: clearing, then a running sync, then the Key
        // states. A confirmed switch only names which Key state is blocking; it must not be
        // reported ahead of a sync that is already running.
        assertEquals(
            "a running sync keeps the sync message while a confirmed switch is also running",
            strings[R.string.viewmodel_config_import_blocked_sync],
            ConfigImportGate.blockReason(
                isClearing = false,
                syncRunning = true,
                keyValidation = switching,
                oneDriveSignInPending = false,
                strings = strings
            )
        )
        assertEquals(
            "a pending sign-in does not outrank the running sync next to a confirmed switch",
            strings[R.string.viewmodel_config_import_blocked_sync],
            ConfigImportGate.blockReason(
                isClearing = false,
                syncRunning = true,
                keyValidation = switching,
                oneDriveSignInPending = true,
                strings = strings
            )
        )
    }

    @Test
    fun accountSwitch_pdfCleanupFailure_stillDiscardsStagedProgress_andReportsIndependentSteps() = runBlocking {
        val filesDir = tempFolder.newFolder()
        val store = FakeProgressStore()
        val events = mutableListOf<String>()
        val wiring = readingProgressWiring(
            filesDir = filesDir,
            currentUserId = { "111" },
            library = store,
            groups = ReadingProgressGroups(
                collapsed = { emptySet() },
                pinned = { emptySet() },
                save = { _, _ -> }
            ),
            clearPdfCache = {
                events += "clear-pdf-cache"
                throw IOException("cache unavailable")
            }
        )
        val pendingFile = File(filesDir, ReadingProgressRestore.PENDING_FILE_NAME)
        val unmatchedProgress = ReadingProgressConfigBackup(
            items = listOf(ReadingProgressItem(k = "ITEM_C", r = true, t = 3_000L))
        )
        wiring.restore.restore(unmatchedProgress, backupUserId = "111")

        val report = wiring.onAccountSwitched()

        assertEquals(listOf("clear-pdf-cache"), events)
        assertFalse("the switch must drop the staged progress even when the PDF cleanup fails", pendingFile.exists())
        assertEquals(CleanupStepOutcome.Failed(CleanupFailureReason.UNKNOWN), report.pdfCache)
        assertEquals(CleanupStepOutcome.Completed, report.stagedProgress)
        assertFalse(report.isComplete)
    }

    @Test
    fun accountSwitch_stagedCleanupFailure_isReportedIndependentlyOfPdf() = runBlocking {
        val filesDir = tempFolder.newFolder()
        val store = FakeProgressStore()
        val events = mutableListOf<String>()
        var pdfCalls = 0
        val wiring = readingProgressWiring(
            filesDir = filesDir,
            currentUserId = { "111" },
            library = store,
            groups = ReadingProgressGroups(
                collapsed = { emptySet() },
                pinned = { emptySet() },
                save = { _, _ -> }
            ),
            clearPdfCache = {
                pdfCalls++
                events += "clear-pdf-cache"
                PdfCacheClearReport()
            }
        )
        val pendingFile = File(filesDir, ReadingProgressRestore.PENDING_FILE_NAME)
        val unmatchedProgress = ReadingProgressConfigBackup(
            items = listOf(ReadingProgressItem(k = "ITEM_C", r = true, t = 3_000L))
        )
        wiring.restore.restore(unmatchedProgress, backupUserId = "111")
        pendingFile.delete()
        pendingFile.mkdirs()
        File(pendingFile, "busy").writeText("x")

        val first = wiring.onAccountSwitched()

        assertEquals(listOf("clear-pdf-cache"), events)
        assertEquals(CleanupStepOutcome.Completed, first.pdfCache)
        assertEquals(CleanupStepOutcome.Failed(CleanupFailureReason.DELETE_FAILED), first.stagedProgress)
        assertFalse(first.isComplete)
        assertTrue("the un-deletable staging must remain", pendingFile.exists())

        File(pendingFile, "busy").delete()
        val second = wiring.onAccountSwitched()

        assertEquals(2, pdfCalls)
        assertEquals(CleanupStepOutcome.Completed, second.pdfCache)
        assertEquals(CleanupStepOutcome.Completed, second.stagedProgress)
        assertTrue(second.isComplete)
        assertFalse("the retry must drop the staging", pendingFile.exists())
    }

    @Test
    fun dropPreviousAccountLocalDataForImport_reportsPartialCleanupWithoutSkippingOtherSteps() = runBlocking {
        val dropEvents = mutableListOf<String>()
        val mainDispatcher = RecordingDispatcher(dropEvents, "main-dispatch")
        val report = dropPreviousAccountLocalDataForImport(
            mainDispatcher = mainDispatcher,
            resetSelectionAndReaderSession = { dropEvents += "reset" },
            clearLibraryRows = { dropEvents += "clear-rows" },
            discardStagedProgress = {
                dropEvents += "discard-pending"
                CleanupStepOutcome.Failed(CleanupFailureReason.DELETE_FAILED)
            },
            clearParseFailureCounts = { dropEvents += "clear-parse-failures" },
            clearPendingFullRefetch = { dropEvents += "clear-full-refetch" },
            clearPdfCache = {
                dropEvents += "clear-pdf-cache"
                PdfCacheClearReport(failedDeletionCount = 1)
            }
        )

        assertEquals(
            listOf(
                "main-dispatch",
                "reset",
                "clear-rows",
                "discard-pending",
                "clear-parse-failures",
                "clear-full-refetch",
                "clear-pdf-cache"
            ),
            dropEvents
        )
        assertEquals(CleanupStepOutcome.Completed, report.libraryRows)
        assertEquals(CleanupStepOutcome.Failed(CleanupFailureReason.DELETE_FAILED), report.pdfCache)
        assertEquals(CleanupStepOutcome.Failed(CleanupFailureReason.DELETE_FAILED), report.stagedProgress)
        assertFalse(report.isComplete)
        assertEquals(listOf(CleanupStep.PDF_CACHE, CleanupStep.STAGED_PROGRESS), report.failedSteps())
    }

    @Test
    fun importCleanupIncompleteMessage_listsOnlyFailedSteps_withoutPaths() {
        val report = AccountSwitchCleanupReport(
            libraryRows = CleanupStepOutcome.Completed,
            pdfCache = CleanupStepOutcome.Failed(CleanupFailureReason.DELETE_FAILED),
            stagedProgress = CleanupStepOutcome.Failed(CleanupFailureReason.DELETE_FAILED)
        )
        val pdfLabel = strings[R.string.viewmodel_clear_step_clear_pdf_cache]
        val stagedLabel = strings[R.string.viewmodel_clear_step_discard_staged_progress]

        val message = importCleanupIncompleteMessage(report, strings)

        assertEquals(
            strings.format(
                R.string.settings_backup_import_cleanup_incomplete,
                listOf(pdfLabel, stagedLabel).joinToString(strings[R.string.viewmodel_clear_problem_separator])
            ),
            message
        )
        val onlyPdfFailed = AccountSwitchCleanupReport(
            libraryRows = CleanupStepOutcome.Completed,
            pdfCache = CleanupStepOutcome.Failed(CleanupFailureReason.DELETE_FAILED),
            stagedProgress = CleanupStepOutcome.Completed
        )
        val onlyPdfMessage = importCleanupIncompleteMessage(onlyPdfFailed, strings)
        assertFalse(
            "a report with only the PDF step failed must not name the staged progress step",
            onlyPdfMessage.contains(stagedLabel)
        )
        assertFalse(message.contains("/"))
        assertFalse(message.contains("dropEvents"))
        assertFalse(message.contains("main-dispatch"))
        assertFalse(message.contains("cache unavailable"))
    }
}
