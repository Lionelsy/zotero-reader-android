package io.github.lionelsy.zoteroreader.data.backup

import android.content.Intent
import android.net.Uri
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressAttachmentRow
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressItemRow
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.TestGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.persistentPrefs
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveSignOut
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import io.github.lionelsy.zoteroreader.ui.ConfigBackupImportFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Shared fakes and payload helpers for the P1-9 configuration backup import tests.
 *
 * Everything here is a plain JVM test double: no Android framework call is made on the exercised
 * paths, so the import rules can be driven directly. The OneDrive fake records only the events the
 * import step is expected to produce, in order, through the injected effects and the adopt wrapper.
 */
internal class FakeOneDriveAuthService(
    private val events: MutableList<String>
) : OneDriveAuthService {

    /**
     * Runs after the restored configuration was written and before "adopt-end" is recorded.
     * S10 uses it to degrade the credential store at the exact moment the manager hands control
     * back to the step, so the post-write checkpoint has to catch the loss.
     */
    var afterRestore: (() -> Unit)? = null

    override val accountState: StateFlow<OneDriveAccountInfo> =
        MutableStateFlow(OneDriveAccountInfo())

    override fun buildAuthorizeIntent(clientId: String): Result<Intent> =
        Result.failure(UnsupportedOperationException("not used in backup tests"))

    override fun hasActiveOAuthSession(): Boolean = false

    override fun isValidPendingOAuthCallback(redirectUri: Uri): Boolean = false

    override suspend fun handleAuthCallback(redirectUri: Uri): Result<OneDriveAccountInfo> =
        Result.failure(UnsupportedOperationException("not used in backup tests"))

    override suspend fun getValidAccessToken(): Result<String> =
        Result.failure(UnsupportedOperationException("not used in backup tests"))

    override suspend fun forceRefreshAccessToken(): Result<String> =
        Result.failure(UnsupportedOperationException("not used in backup tests"))

    override suspend fun signOut() {
        events += "sign-out-onedrive"
    }

    override suspend fun signOutForGood(): OneDriveSignOut = OneDriveSignOut.SIGNED_OUT

    override suspend fun <T> adoptRestoredSession(restore: () -> T): T {
        events += "adopt-begin"
        val result = restore()
        afterRestore?.invoke()
        events += "adopt-end"
        return result
    }

    override suspend fun handlePastedCallbackUrl(raw: String): Result<OneDriveAccountInfo> =
        Result.failure(UnsupportedOperationException("not used in backup tests"))

    override fun oauthCallbackRejection(redirectUri: Uri): OAuthCallbackRejection? = null

    override fun cancelPendingOAuthSession() = Unit

    override fun buildReauthorizeIntent(clientId: String): Result<Intent> =
        Result.failure(UnsupportedOperationException("not used in backup tests"))
}

/**
 * In-memory [ReadingProgressStore] mirroring the production row rules: an imported mark or page is
 * written only into a local row that has no progress yet; a row with local progress keeps it.
 */
internal class TestProgressStore : ReadingProgressStore {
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

/**
 * Builds the restore step over [prefs] and [store] with the same wiring the app uses: no local
 * collapsed/pinned groups, the save callback forwarded to [onGroups]. Flow's own
 * `onGroupsApplied` callback still runs afterwards, so tests observe the published groups once.
 */
internal fun progressRestore(
    pendingFile: File,
    prefs: AppPreferences,
    store: TestProgressStore,
    onGroups: (Set<String>, Set<String>) -> Unit = { _, _ -> }
): ReadingProgressRestore = ReadingProgressRestore(
    pendingFile = pendingFile,
    currentUserId = { prefs.zoteroUserId },
    library = store,
    groups = ReadingProgressGroups(
        collapsed = { emptySet() },
        pinned = { emptySet() },
        save = { collapsed, pinned -> onGroups(collapsed, pinned) }
    )
)

/**
 * Builds the real [ConfigBackupImportFlow] over [prefs] with injectable account-switch side
 * effects. The constructor is unchanged by P1-9; only the step it builds inside gains the
 * persistence predicates.
 */
internal fun backupImportFlow(
    prefs: AppPreferences,
    auth: FakeOneDriveAuthService,
    restore: ReadingProgressRestore,
    strings: AppStrings,
    onGroupsApplied: (Set<String>, Set<String>) -> Unit = { _, _ -> },
    clearPreviousAccountData: suspend () -> Unit = { },
    signOutOneDrive: suspend () -> Unit = { auth.signOut() }
): ConfigBackupImportFlow = ConfigBackupImportFlow(
    currentUserId = { prefs.zoteroUserId },
    currentUsername = { prefs.zoteroUsername },
    prefs = prefs,
    oneDriveAuth = auth,
    readingProgressRestore = restore,
    onGroupsApplied = onGroupsApplied,
    signOutOneDrive = signOutOneDrive,
    clearPreviousAccountData = clearPreviousAccountData,
    strings = strings
)

/** The old "Alice" account and its live OneDrive session, as seeded by the backup tests. */
internal object OldAccountState {
    const val API_KEY = "KEY_ALICE"
    const val USER_ID = "111"
    const val USERNAME = "alice"
    const val ACCESS_TOKEN = "device-access"
    const val EXPIRES_AT = 777L
    const val REFRESH_TOKEN = "device-refresh"
    const val EMAIL = "alice@example.com"
    const val DISPLAY_NAME = "Alice"
    const val CLIENT_ID = "device-client"
    const val BASE_PATH = "Old/storage"
}

/**
 * Writes the old account straight into the raw stores, before any [AppPreferences] exists, so no
 * setter, hook or failure lambda installed later can interfere with the fixture state. The logs of
 * the fake are cleared by [OldStateFixture] after the preferences were constructed and read them.
 */
internal fun seedOldState(
    fake: PersistentFakeSecretStore,
    general: InMemoryGeneralPrefsStore
) {
    fake.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, OldAccountState.API_KEY)
    fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, OldAccountState.ACCESS_TOKEN)
    fake.seedLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, OldAccountState.EXPIRES_AT)
    fake.seedString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, OldAccountState.REFRESH_TOKEN)
    fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, OldAccountState.EMAIL)
    fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, OldAccountState.DISPLAY_NAME)
    general.putString(AppPreferences.KEY_ZOTERO_USER_ID, OldAccountState.USER_ID)
    general.putString(AppPreferences.KEY_ZOTERO_USERNAME, OldAccountState.USERNAME)
    general.putBoolean(AppPreferences.KEY_ZOTERO_READ_ONLY_VERIFIED, false)
    general.putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, OldAccountState.CLIENT_ID)
    general.putString(AppPreferences.KEY_ONEDRIVE_BASE_PATH, OldAccountState.BASE_PATH)
    general.putString(
        AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS,
        OneDriveScopeStatus.VERIFIED_READ_ONLY.persistedValue
    )
    general.putBoolean(AppPreferences.KEY_SHOW_AUTO_TAGS, false)
}

/**
 * A persistent fake wrapped by the production [AppPreferences] over the old account state.
 * [seedExtra] runs after the shared old state and before the preferences are created, so a test
 * can seed extra general values (e.g. the old PDF comfort preferences) without touching setters.
 */
internal class OldStateFixture(
    strings: AppStrings,
    seedExtra: (PersistentFakeSecretStore, InMemoryGeneralPrefsStore) -> Unit = { _, _ -> }
) {
    val base = InMemoryGeneralPrefsStore()
    val general = TestGeneralPrefsStore(base)
    val fake = PersistentFakeSecretStore(strings)
    val prefs: AppPreferences

    init {
        seedOldState(fake, base)
        seedExtra(fake, base)
        prefs = persistentPrefs(strings, fake, general)
        fake.clearLogs()
    }
}

/** The backup's "Bob" Zotero account. */
internal fun bobZoteroBackup(
    apiKey: String = "KEY_BOB",
    userId: String = "222",
    username: String = "bob",
    readOnlyVerified: Boolean = true
): ZoteroConfigBackup = ZoteroConfigBackup(
    apiKey = apiKey,
    userId = userId,
    username = username,
    readOnlyVerified = readOnlyVerified
)

/** The backup's "Bob" OneDrive session. */
internal fun bobOneDriveBackup(
    clientId: String = "backup-client",
    basePath: String = "New/storage",
    refreshToken: String? = "backup-refresh",
    accountEmail: String? = "bob@example.com",
    accountDisplayName: String? = "Bob"
): OneDriveConfigBackup = OneDriveConfigBackup(
    clientId = clientId,
    basePath = basePath,
    refreshToken = refreshToken,
    accountEmail = accountEmail,
    accountDisplayName = accountDisplayName
)

/** A Zotero block that keeps the device on its current "Alice" account (same user id and name). */
internal fun sameAccountZotero(
    apiKey: String = "KEY_BOB",
    userId: String = OldAccountState.USER_ID,
    username: String = OldAccountState.USERNAME,
    readOnlyVerified: Boolean = true
): ZoteroConfigBackup = ZoteroConfigBackup(
    apiKey = apiKey,
    userId = userId,
    username = username,
    readOnlyVerified = readOnlyVerified
)

/** The shared full backup: Bob's Zotero account, Bob's OneDrive session and auto tags on. */
internal fun fullBackup(
    zotero: ZoteroConfigBackup? = bobZoteroBackup(),
    oneDrive: OneDriveConfigBackup? = bobOneDriveBackup(),
    preferences: PreferencesConfigBackup? = PreferencesConfigBackup(showAutoTags = true),
    progress: ReadingProgressConfigBackup? = null
): ConfigBackupPayload = ConfigBackupPayload(
    zotero = zotero,
    oneDrive = oneDrive,
    preferences = preferences,
    progress = progress
)

/**
 * Every observable field the import can change, in a fixed order. Comparing before/after lists
 * makes "the rejected import touched nothing" a single, complete assertion.
 */
internal fun payloadState(prefs: AppPreferences): List<Any?> = listOf(
    prefs.zoteroApiKey,
    prefs.zoteroUserId,
    prefs.zoteroUsername,
    prefs.zoteroReadOnlyVerified,
    prefs.oneDriveClientId,
    prefs.oneDriveBasePath,
    prefs.oneDriveAccessToken,
    prefs.oneDriveTokenExpiresAt,
    prefs.oneDriveRefreshToken,
    prefs.oneDriveAccountEmail,
    prefs.oneDriveAccountDisplayName,
    prefs.oneDriveScopeStatus,
    prefs.cacheLimitBytes,
    prefs.showAutoTags,
    prefs.pdfPaperTint,
    prefs.pdfKeepScreenOn,
    prefs.pdfSmartFitEnabled
)
