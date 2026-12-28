package io.github.lionelsy.zoteroreader.domain

import android.content.Context
import android.content.Intent
import android.net.Uri
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * ============================================================================
 * Shared Domain Contracts & Stage-2 Parallel Module Conventions (4 Modules)
 * ============================================================================
 *
 * Next-stage parallel modules MUST implement these exact packages, class names,
 * and constructor / Composable signatures so that App wiring and unit tests
 * compile seamlessly on the first build:
 *
 * 1. Module A — Zotero Web API v3 & Incremental Sync (`io.github.lionelsy.zoteroreader.data.zotero`):
 *    ```kotlin
 *    class ZoteroSyncRepository(
 *        private val database: AppDatabase,
 *        private val prefs: AppPreferences,
 *        private val okHttpClient: OkHttpClient = OkHttpClient(),
 *        private val baseUrl: String = "https://api.zotero.org/"
 *    ) : ZoteroSyncService
 *    ```
 *    - Strictly read-only (HTTP GET only), `Zotero-API-Version: 3`, `Zotero-API-Key`.
 *    - `verifyApiKey(apiKey)` inspects `/keys/current` permissions and returns a `ZoteroKeyInfo`
 *      with `readOnlyVerified = canReadLibrary && !hasWriteAccess`, without writing anything;
 *      `saveVerifiedApiKey(info, confirmedSwitchFromUserId)` then stores it (including
 *      `prefs.zoteroReadOnlyVerified`) so UI warns if a write-enabled key was pasted.
 *    - Sync writes MUST use `libraryDao.upsertItemsPreservingLocalState(...)` and
 *      `libraryDao.upsertAttachmentsPreservingCache(...)` so local PDF caches and
 *      `lastReadPage` / `totalPages` reading progress are preserved across syncs.
 *    - Detect BabelDOC bilingual PDFs via [BilingualPdfDetector.isBilingualDual].
 *
 * 2. Module B — OneDrive OAuth PKCE, On-Demand Download, LRU Cache & External Opener
 *    (`io.github.lionelsy.zoteroreader.data.onedrive` & `io.github.lionelsy.zoteroreader.util`):
 *    ```kotlin
 *    class OneDriveAuthManager(
 *        private val prefs: AppPreferences,
 *        private val okHttpClient: OkHttpClient = OkHttpClient(),
 *        private val tokenEndpoint: String = "${OAuthConstants.AUTHORITY_BASE}/token",
 *        private val graphMeEndpoint: String = "https://graph.microsoft.com/v1.0/me"
 *    ) : OneDriveAuthService
 *    ```
 *    - OAuth2 Authorization Code + PKCE (S256) + CSRF `state`; redirect URI
 *      `zoterood://oauth/callback`; read-only scopes `Files.Read User.Read offline_access`.
 *
 *    ```kotlin
 *    class OneDriveFileManager(
 *        private val context: Context,
 *        private val database: AppDatabase,
 *        private val prefs: AppPreferences,
 *        private val authService: OneDriveAuthService,
 *        private val okHttpClient: OkHttpClient = OkHttpClient(),
 *        private val graphBaseUrl: String = "https://graph.microsoft.com/v1.0/"
 *    ) : OneDriveFileService
 *    ```
 *    - Resolution order:
 *      (1) Optional local mirror (`prefs.localStorageMirrorPath/<KEY>/<filename>`),
 *      (2) Existing valid cached file in `files/pdf_cache/`,
 *      (3) Microsoft Graph download from `${prefs.oneDriveBasePath}/<KEY>/<filename>`
 *          with strict path-segment validation (anti path-traversal), atomic temp-file swap,
 *          and LRU eviction.
 *
 *    ```kotlin
 *    class PdfCacheManager(
 *        private val context: Context,
 *        private val database: AppDatabase,
 *        private val prefs: AppPreferences,
 *        private val fileService: OneDriveFileService
 *    ) : PdfCacheService
 *    ```
 *
 *    ```kotlin
 *    // package io.github.lionelsy.zoteroreader.util
 *    class ExternalPdfOpener() : ExternalPdfOpenerService
 *    ```
 *    - Uses `FileProvider` with `${context.packageName}.fileprovider` and
 *      `FLAG_GRANT_READ_URI_PERMISSION`.
 *
 * 3. Module C — Embedded High-DPI Read-Only PDF Reader (`io.github.lionelsy.zoteroreader.ui.reader`):
 *    ```kotlin
 *    @Composable
 *    fun EmbeddedPdfReaderScreen(
 *        session: PdfDocumentSession,
 *        notes: List<NoteEntity>,
 *        annotations: List<AnnotationEntity>,
 *        nightInvert: Boolean,
 *        isExpandedScreen: Boolean,
 *        callbacks: PdfReaderUiCallbacks,
 *        modifier: Modifier = Modifier
 *    )
 *    ```
 *    - Native `android.graphics.pdf.PdfRenderer` with pinch-to-zoom high-DPI re-rendering,
 *      reading progress persistence via `callbacks.onPageChanged`, one-tap same-page
 *      switching between original and bilingual PDFs, foldable expanded-screen split pane
 *      (left PDF + right study notes/annotations), night invert mode, and secondary external
 *      PDF opener entry via `callbacks.onOpenExternal`.
 *
 * 4. Module D — Editorial Academic UI & App Wiring (`io.github.lionelsy.zoteroreader` & `io.github.lionelsy.zoteroreader.ui`):
 *    - `class ZoteroOdApplication : Application(), AppDependencies`
 *    - `class MainActivity : ComponentActivity()`
 *    - `class OAuthRedirectActivity : ComponentActivity()`
 *      (receives `zoterood://oauth/callback`, delegates to `oneDriveAuth.handleAuthCallback(uri)`)
 * ============================================================================
 */

/**
 * Cache-limit sentinel meaning "unlimited" (1 TB). Settings and the prefetch preflight share this
 * one value so a stored limit at or above it is never treated as a finite budget.
 */
const val UNLIMITED_CACHE_LIMIT_BYTES: Long = 1024L * 1024L * 1024L * 1024L

object OAuthConstants {
    const val REDIRECT_SCHEME = "zoterood"
    const val REDIRECT_HOST = "oauth"
    const val REDIRECT_PATH = "/callback"
    const val REDIRECT_URI = "$REDIRECT_SCHEME://$REDIRECT_HOST$REDIRECT_PATH"
    const val AUTHORITY_BASE = "https://login.microsoftonline.com/consumers/oauth2/v2.0"
    // v2.0 端点上 offline_access 是拿到 refresh_token 的唯一途径；明确定义的 OIDC scope 只有
    // openid/email/profile/offline_access。login 不是 scope（它是 prompt=login，语义是强制重新登录）。
    // https://learn.microsoft.com/entra/identity-platform/scopes-oidc
    // 单空格分隔、顺序固定：authorize / authorization_code 兑换 / refresh_token 三处共用同一个常量。
    const val SCOPES = "Files.Read User.Read offline_access"
    const val FILE_PROVIDER_SUFFIX = ".fileprovider"
    const val PDF_CACHE_DIR_NAME = "pdf_cache"
}

/**
 * Shared detection rule for BabelDOC bilingual dual-column PDFs.
 *
 * [DUAL_FILENAME_MARKER] is the single filename marker used by both sync parsing and the PDF
 * reader. It matches as a case-insensitive substring anywhere in the filename, so suffixes
 * such as browser duplicates or version tags after the marker still count.
 */
object BilingualPdfDetector {
    const val BABELDOC_TAG = "BabelDOC_translated"
    const val DUAL_FILENAME_MARKER = "_zh-CN_dual"

    fun isBilingualDual(filename: String?, tags: Collection<String>): Boolean {
        val matchesTag = tags.any { it.equals(BABELDOC_TAG, ignoreCase = true) }
        val matchesFilename = filename?.contains(DUAL_FILENAME_MARKER, ignoreCase = true) == true
        return matchesTag || matchesFilename
    }
}

// -----------------------------------------------------------------------------
// Zotero Sync Contracts
// -----------------------------------------------------------------------------

data class ZoteroKeyInfo(
    val userId: String,
    val username: String,
    val key: String,
    val canReadLibrary: Boolean,
    val canReadNotes: Boolean = true,
    val hasWriteAccess: Boolean = false,
    val readOnlyVerified: Boolean = canReadLibrary && !hasWriteAccess
) {
    override fun toString(): String {
        val masked = when {
            key.isEmpty() -> ""
            key.length <= 4 -> "••••"
            else -> "••••••${key.takeLast(4)}"
        }
        return "ZoteroKeyInfo(userId=$userId, username=$username, key=$masked, " +
            "canReadLibrary=$canReadLibrary, canReadNotes=$canReadNotes, " +
            "hasWriteAccess=$hasWriteAccess, readOnlyVerified=$readOnlyVerified)"
    }
}

enum class SyncStage {
    IDLE,
    VALIDATING,
    FETCHING_COLLECTIONS,
    FETCHING_ITEMS,
    FETCHING_DELETED,
    REBUILDING_INDEX,
    COMPLETED,
    ERROR
}

data class SyncProgress(
    val isRunning: Boolean = false,
    val stage: SyncStage = SyncStage.IDLE,
    val message: String = "",
    val currentCount: Int = 0,
    val totalCount: Int = 0,
    val lastSyncedAt: Long = 0L,
    val errorMessage: String? = null,
    // ---------------------------------------------------------------------
    // Incremental-sync observability. Every field is defaulted so existing
    // construction sites and `copy(...)` calls remain source compatible.
    //
    // `message` intentionally no longer embeds "x/y": the progress banner
    // appends `currentCount/totalCount` itself, and the old double counting
    // made a 6,259-object library read like "6,200+ papers".
    // ---------------------------------------------------------------------
    /** True when this run re-fetched everything (explicit full sync or first sync). */
    val isFullSync: Boolean = false,
    /** Parsed top-level papers written by this run. */
    val papersChanged: Int = 0,
    /** Parsed child notes written by this run. */
    val notesChanged: Int = 0,
    /** Parsed attachments written by this run. */
    val attachmentsChanged: Int = 0,
    /** Parsed annotations written by this run. */
    val annotationsChanged: Int = 0,
    /** Remote keys applied through `/deleted` during this run. */
    val deletedCount: Int = 0,
    /** Records quarantined this run after repeated parse failures. */
    val skippedParseCount: Int = 0,
    /** Records whose parse failed this run and will be retried on the next sync. */
    val pendingParseCount: Int = 0,
    /** Re-fetched records already applied in an earlier run, excluded from change counts. */
    val replayedDuplicateCount: Int = 0,
    /** 0 while not retrying; 1..n while a retry backoff is in progress. */
    val retryAttempt: Int = 0,
    /** Whole seconds the current retry backoff will wait. */
    val retryDelaySeconds: Int = 0,
    /**
     * Whole seconds the engine is honouring a `Backoff` header returned on a successful
     * response. Unlike [retryAttempt] this is a server-requested cooldown, not a failure retry,
     * but it must still be visible (the next request is deliberately delayed).
     */
    val cooldownSeconds: Int = 0,
    /** Library version (the next `since`) this run started from. */
    val fromVersion: Long = 0L,
    /** Target library version while running; final version once COMPLETED. */
    val toVersion: Long = 0L,
    /** Requested detail keys this run could not cover; the watermark was held below them. */
    val pendingUncoveredCount: Int = 0
) {
    /**
     * [currentCount] excluding records re-fetched but already applied in an earlier run
     * ([replayedDuplicateCount]), clamped at zero. Progress copy, fraction and notification all
     * read this count so replayed duplicates never inflate what is shown as processed.
     */
    val effectiveCurrentCount: Int
        get() = (currentCount - replayedDuplicateCount.coerceAtLeast(0)).coerceAtLeast(0)

    /**
     * [totalCount] excluding [replayedDuplicateCount], clamped at zero. A run whose records were
     * all replays has an effective total of zero and renders as indeterminate/checking.
     */
    val effectiveTotalCount: Int
        get() = (totalCount - replayedDuplicateCount.coerceAtLeast(0)).coerceAtLeast(0)
}

/**
 * Outcome of [ZoteroSyncService.saveVerifiedApiKey]. Split instead of a `Result.failure` because
 * "the user has not agreed yet" is a normal outcome, not an error: nothing failed and nothing was
 * written.
 */
sealed interface ZoteroKeySaveOutcome {
    /**
     * The Key is stored. [switchedAccount] is true when it belongs to another Zotero account than
     * the one configured before, in which case that account's local library (with its read marks
     * and reading positions) and its downloaded PDFs were deleted.
     */
    data class Saved(val info: ZoteroKeyInfo, val switchedAccount: Boolean) : ZoteroKeySaveOutcome

    /**
     * Nothing was written. The Key belongs to another Zotero account than [currentUserId], the one
     * configured right now, so storing it would delete that account's local data. Call again with
     * `confirmedSwitchFromUserId = currentUserId` only after the user agreed to replace exactly
     * that account; a consent that names any other account comes back here again.
     */
    data class ConfirmationRequired(
        val currentUserId: String?,
        val currentUsername: String?
    ) : ZoteroKeySaveOutcome
}

interface ZoteroSyncService {
    val syncProgress: StateFlow<SyncProgress>

    /**
     * Step 1 of a Key change: validates [apiKey] against `GET /keys/current` and reports whose Key
     * it is and what it may read. Writes nothing — not the Key, not the account, not the library —
     * so the caller can ask for confirmation before an account switch destroys local data.
     */
    suspend fun verifyApiKey(apiKey: String): Result<ZoteroKeyInfo>

    /**
     * Step 2 of a Key change: persists a report produced by [verifyApiKey] into [AppPreferences]
     * (including `readOnlyVerified`, so the UI can warn about a write-enabled Key).
     *
     * When the Key belongs to another account than the configured one, the previous account's
     * local library and sync watermark are dropped first, and the caller's PDF cache is told to
     * clear as well. That deletion needs consent: [confirmedSwitchFromUserId] is the account the
     * user agreed to replace, as [ZoteroKeySaveOutcome.ConfirmationRequired] named it, and null
     * when the user has not agreed. The decision is made again here, against the account configured
     * at save time, and only a consent naming that account is honoured; anything else returns
     * [ZoteroKeySaveOutcome.ConfirmationRequired] and changes nothing, so a confirmation can never
     * be reused for a different switch.
     *
     * A save that fails comes back as a failure whose message says whether the previous account's
     * local data had already been cleared; the call never leaves the caller without an answer.
     */
    suspend fun saveVerifiedApiKey(
        verified: ZoteroKeyInfo,
        confirmedSwitchFromUserId: String?
    ): Result<ZoteroKeySaveOutcome>

    /**
     * Incrementally (or fully when [forceFullSync] is true) synchronizes collections,
     * items, notes, attachments, annotations, tags, and deletions from Zotero Web API v3.
     *
     * A full pull that does not complete is not resumed, and a routine sync does not finish it:
     * the error stays on record and "Retry" replays the pull from the beginning.
     */
    suspend fun syncLibrary(forceFullSync: Boolean = false): Result<Unit>

    /**
     * Runs [block] while holding the same mutex that serializes [syncLibrary], [verifyApiKey],
     * [saveVerifiedApiKey] and [abandonPendingFullRefetch]. Used when a configuration import drops
     * the previous account's local data, so no sync can write a stale watermark or rows after the
     * wipe, and the wipe waits for a run that is already in flight.
     *
     * [block] must not call back into this service: the mutex is not reentrant.
     */
    suspend fun <T> withSyncLock(block: suspend () -> T): T

    /**
     * The user gives up on a "re-fetch everything" that did not complete: its error stops being
     * shown, and later runs are no longer reported as that pull's. Nothing is rolled back. The
     * batches it persisted stay, and a full pull can be started again at any time.
     *
     * Returns true once the record is gone. Returns false when no such pull was pending, or when
     * its error could not be cleared and is therefore still shown; the caller confirms nothing
     * in either case.
     */
    suspend fun abandonPendingFullRefetch(): Boolean
}

// -----------------------------------------------------------------------------
// OneDrive OAuth & File Download Contracts
// -----------------------------------------------------------------------------

data class OneDriveAccountInfo(
    val isSignedIn: Boolean = false,
    val displayName: String? = null,
    val email: String? = null,
    val expiresAtMillis: Long = 0L
)

/** What came of the user's own sign-out, see [OneDriveAuthService.signOutForGood]. */
enum class OneDriveSignOut {
    /**
     * The session is gone from the store in use, and no saved credential has to be entered again
     * because of this sign-out. The store may or may not go on persisting: a launch that is already
     * memory-only reports a sign-out too.
     */
    SIGNED_OUT,

    /**
     * Every saved credential is gone and has to be entered again. Either the secure store could
     * not write the removal and gave up on the disk, destroying the container with every saved
     * credential on it, or the store was already memory-only and this sign-out destroyed a
     * container an earlier launch left behind that could still be read.
     */
    SAVED_CREDENTIALS_CLEARED,

    /**
     * The store gave up on the disk, but the container on it could not be destroyed. Each later
     * launch destroys it before it opens anything; until that succeeds, the deleted session may
     * still be read back.
     */
    SAVED_CREDENTIALS_LEFT_BEHIND,

    /**
     * The store gave up on the disk, the container on it could not be destroyed, and the disk
     * refused the record that has later launches destroy it. Nothing retries by itself: a later
     * launch opens the container and reads the deleted session back, unless all data is cleared
     * first.
     */
    SAVED_CREDENTIALS_LEFT_UNRECORDED
}

/**
 * Result of applying a configured OneDrive Azure application (client) ID in the auth layer (see
 * [OneDriveAuthService.applyConfiguredClientId]). It describes only the auth-layer configuration
 * and session outcome; callers write the base path only on a successful value.
 */
enum class OneDriveClientIdUpdate {
    /** No session material, the normalized config is already exact-equal and no issued ID exists: nothing written. */
    UNCHANGED,

    /** No session material; the config was saved and any stale issued ID was durably cleared. */
    SAVED_NO_SESSION,

    /** Config saved; the session belongs to the same app: material and pending PKCE kept (legacy issued recorded). */
    SAVED_SESSION_KEPT,

    /** Config saved; the old session was confirmed cleared (old issued durably cleared or new issued recorded). */
    SAVED_SESSION_ENDED,

    /**
     * Quarantined state (`oneDriveSessionQuarantined`) saved the config only (when the normalized
     * request differs from the current config). Old session material was neither read nor cleared
     * and marker/issued/apply-pending are untouched; the account stays signed out, and only a
     * fresh sign-in whose callback commits `PERSISTED` clears the quarantine and restores sign-in.
     * Callers treat it as saved and show no clear-failure notice.
     */
    SAVED_SIGN_IN_REQUIRED,

    /**
     * Either the clear had started/parked or could not be confirmed (clear failure, issued persist
     * failure after clearing): config and issued ID are restored, the account is signed out, and
     * the old session must not be described as intact; or a zero-write preflight failed (read
     * health unknown, stale issued removal failed, legacy same-app issuance record failed): the
     * previous `accountState` is kept and nothing was written. Both are retryable.
     */
    FAILED_SESSION_CLEAR,

    /** Default placeholder for older implementations; callers treat it as a failure. */
    NOT_SUPPORTED
}

/**
 * Why an incoming `zoterood://oauth/callback` link was NOT accepted for an active sign-in.
 * Pure classification: never carries URL fragments, `code`, or `state` values, so it is safe
 * for breadcrumbs (`name`) and for mapping to static user-facing messages.
 */
enum class OAuthCallbackRejection {
    /** Scheme/host/path do not belong to this app's registered redirect URI. */
    NOT_OUR_CALLBACK,

    /** No sign-in session was ever started (or it was already consumed/cancelled). */
    NO_SESSION,

    /** The 10-minute PKCE session TTL elapsed; stale transient state has been purged. */
    EXPIRED,

    /** Redirect shape is ours but the CSRF `state` does not match the active session. */
    STATE_MISMATCH
}

/**
 * Client-ID-bound OneDrive OAuth contract.
 *
 * Implementations bind the persisted access/refresh token, account profile and pending PKCE
 * session to the Azure application (client) ID that issued them. When the configured Client ID
 * changes, that material is invalidated before it can be used or refreshed, and any token
 * exchange or refresh already in flight discards its response instead of writing it back.
 * Re-saving the same Client ID (case-insensitive) keeps the current session.
 */
interface OneDriveAuthService {
    val accountState: StateFlow<OneDriveAccountInfo>

    /**
     * Applies a configured Azure application (client) ID in the auth layer; [clientId] may be
     * `null` or blank (saving the path clears the configured ID). The result describes only the
     * auth-layer config and session outcome; callers write the base path only on a successful
     * value. [OneDriveClientIdUpdate.SAVED_SIGN_IN_REQUIRED] saves the config only (if changed)
     * while quarantined: old session material was neither read nor cleared, the account stays
     * signed out, and only a fresh sign-in whose callback commits `PERSISTED` clears the
     * quarantine and restores sign-in. [OneDriveClientIdUpdate.FAILED_SESSION_CLEAR]: when the
     * clear had started/parked or could not be confirmed, config and issued ID are restored and
     * the account is signed out; when a zero-write preflight failed, the previous [accountState]
     * is kept and nothing is written; both are retryable. The default keeps older
     * implementations working.
     */
    suspend fun applyConfiguredClientId(clientId: String?): OneDriveClientIdUpdate =
        OneDriveClientIdUpdate.NOT_SUPPORTED

    /**
     * Generates a PKCE S256 code verifier/challenge and CSRF state token, stores them in
     * [AppPreferences] secure storage, saves [clientId], and builds an [Intent] pointing
     * to Microsoft consumer OAuth2 authorize URL.
     *
     * If [clientId] differs (case-insensitively) from the Azure application that issued the
     * persisted access/refresh token, account profile or pending PKCE session, that material is
     * invalidated before the authorize URL is built. Re-saving the same Client ID keeps the
     * current session, so re-authorizing or switching Microsoft accounts on one Azure app does
     * not sign the user out first.
     */
    fun buildAuthorizeIntent(clientId: String): Result<Intent>

    /**
     * Returns true only while a PKCE OAuth authorization session is active and within its TTL.
     */
    fun hasActiveOAuthSession(): Boolean = false

    /**
     * Non-consuming constant-time pre-validation of an incoming OAuth redirect URI before
     * bringing the app to the foreground or updating callback status flows. Verifies redirect
     * scheme/host/path, enforces the PKCE session TTL (cleaning up stale expired state), and
     * checks the CSRF `state` parameter without consuming an active session.
     */
    fun isValidPendingOAuthCallback(redirectUri: Uri): Boolean = false

    /**
     * Validates OAuth state from `zoterood://oauth/callback`, exchanges the authorization
     * code + PKCE verifier for tokens, fetches `/me` profile info, and updates [accountState].
     */
    suspend fun handleAuthCallback(redirectUri: Uri): Result<OneDriveAccountInfo>

    /**
     * Returns a valid bearer access token, silently refreshing via refresh_token when near expiry.
     */
    suspend fun getValidAccessToken(): Result<String>

    /**
     * Forces a single-flight access token refresh (for example after Microsoft Graph returns HTTP 401
     * before local expiry calculation).
     */
    suspend fun forceRefreshAccessToken(): Result<String> = getValidAccessToken()

    /**
     * Clears OneDrive tokens and resets [accountState].
     *
     * Implementations must also invalidate any token exchange or refresh already in progress, so
     * a response that arrives after this call cannot write credentials back.
     */
    suspend fun signOut()

    /**
     * [signOut] for the user's own sign-out, the button in Settings. It ends the session the same
     * way and also does what it can to keep that session from being read back by a later launch:
     * when the secure store cannot write the removal to the disk, the store gives up on the disk
     * (every saved credential with it), and the result says whether a later launch could still
     * read the session back.
     *
     * The default implementation below is a placeholder: it only calls [signOut] and reports
     * [OneDriveSignOut.SIGNED_OUT]. Implementations that offer this contract must override it.
     *
     * Every other way a session ends goes through [signOut] instead: a token that expired or was
     * revoked, a changed application ID, clearing all data, an imported configuration. None of them
     * is worth the Zotero Key, and none of them is a deletion the user asked for. An imported
     * configuration whose sign-out removal cannot be persisted tries to record the durable
     * pending-container-wipe marker instead when session credentials (tokens or account identity)
     * are parked; a park of bookkeeping removals such as the sign-in attempt timestamp does not
     * record it. When that record reaches disk, a later launch destroys the container before it can
     * restore the old session. If the record cannot be written, only this process stays blocked and
     * a later launch may restore the old session; if the process ends before that durable write
     * completes, no diagnostic is possible and a later launch may restore the old session. A
     * complete, successful Clear all data withdraws the marker only when the active store covers
     * the active new container (a legacy pending-wipe fallback does not) and the active container
     * and credentials are cleared; withdrawal restores importability in that run only while the
     * store is persistent and not degraded (a fallback or degraded store stays blocked for the
     * run). If the withdrawal write fails, the in-process block stays in place and any durable marker
     * already on disk stays for the next launch to consume (a marker that never reached disk,
     * such as after a failed record write, leaves no durable marker for the next launch); if a
     * concurrent downgrade starts while the
     * false write is in flight and the write-back of true also fails, the in-process block stays
     * in place, the marker may remain false on disk, and the next launch may not destroy the
     * container.
     */
    suspend fun signOutForGood(): OneDriveSignOut {
        signOut()
        return OneDriveSignOut.SIGNED_OUT
    }

    /**
     * Adopts a OneDrive session that was restored outside this manager (an imported encrypted
     * configuration backup) and rebinds this manager to the restored Client ID.
     *
     * [restore] performs the credential writes itself and its result is returned unchanged. It
     * runs while the manager holds its refresh lock, and the rebind happens before the lock is
     * released, so no token request can see the restored refresh token while the manager is still
     * bound to the previous Client ID — the state its "Client ID changed" guard answers by wiping
     * the session. Afterwards the first token request refreshes with the restored token instead of
     * reporting `client_id_changed`.
     *
     * Deliberately separate from a cache-only account refresh: that only re-reads the account
     * cache, and a settings save that changes the Client ID must keep invalidating the old session.
     * Callers sign out first so an in-flight refresh cannot overwrite the restored token.
     */
    suspend fun <T> adoptRestoredSession(restore: () -> T): T

    /**
     * Pasted-callback sign-in channel: extracts the `zoterood://oauth/callback?...` link from
     * arbitrary user-pasted text (browser address bar) and completes the sign-in through exactly
     * the same validation, CSRF state check, TTL check, one-time consumption and token exchange
     * as browser redirects. [raw] is never logged and never retained as an exception cause.
     */
    suspend fun handlePastedCallbackUrl(raw: String): Result<OneDriveAccountInfo>

    /**
     * Non-consuming classification of a rejected callback link (see [OAuthCallbackRejection]);
     * returns null when [redirectUri] is an acceptable callback for the active session. Same
     * order of checks and side effects as [isValidPendingOAuthCallback]: a state mismatch never
     * consumes an active session, an expired session purges its transient PKCE state.
     */
    fun oauthCallbackRejection(redirectUri: Uri): OAuthCallbackRejection?

    /**
     * Process-local identity of the pending OAuth attempt, or `0` when none is pending (or not
     * yet observed). A restored session gets one when `hasActiveOAuthSession` first observes it;
     * the id survives the code exchange until commit or discard. Pure memory read: safe on the
     * main thread; never persisted, never logged.
     */
    fun pendingOAuthAttemptId(): Long = 0L

    /**
     * User-initiated cancel: clears ONLY the transient PKCE verifier, CSRF state and timestamp;
     * tokens of a signed-in account are kept (not a sign-out) unless their Client ID changed.
     * Legacy zero-argument form cancels whichever attempt is pending when the call runs
     * (including a restored session not yet observed). With nothing pending it is a no-op: no
     * storage write, no generation change (outside the existing Client ID binding reconciliation).
     * An exchange that already consumed the verifier and is waiting on the token endpoint is
     * invalidated too.
     */
    fun cancelPendingOAuthSession()

    /**
     * Cancels the pending OAuth attempt only while it is still [attemptId]. Returns true only
     * when this call cancelled that matching attempt; a stale/unknown id (including 0) returns
     * false. Beyond the existing Client ID binding reconciliation (a changed configured ID still
     * invalidates the stored session), a mismatch writes nothing, clears no PKCE and bumps no
     * generation. The default keeps implementations that override only the zero-argument form
     * working.
     */
    fun cancelPendingOAuthSession(attemptId: Long): Boolean {
        if (attemptId <= 0L || pendingOAuthAttemptId() != attemptId) return false
        cancelPendingOAuthSession()
        return true
    }

    /**
     * Same as [buildAuthorizeIntent] but forces `prompt=select_account` so re-authorizing or
     * switching accounts never silently reuses the browser's current Microsoft session.
     */
    fun buildReauthorizeIntent(clientId: String): Result<Intent> = buildAuthorizeIntent(clientId)
}

sealed interface DownloadState {
    data object Idle : DownloadState

    data class Downloading(
        val attachmentKey: String,
        val bytesRead: Long,
        val totalBytes: Long,
        val isLocalCopy: Boolean = false
    ) : DownloadState {
        val progress: Float?
            get() = if (totalBytes > 0L) (bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
    }

    data class Cached(
        val attachmentKey: String,
        val localFile: File,
        val sizeBytes: Long
    ) : DownloadState

    data class Failed(
        val attachmentKey: String,
        val message: String,
        val isNotFound: Boolean = false
    ) : DownloadState
}

interface OneDriveFileService {
    val downloadStates: StateFlow<Map<String, DownloadState>>

    /**
     * Resolves a readable local [File] for [attachment]:
     * 1. Checks optional `prefs.localStorageMirrorPath/<KEY>/<filename>` if configured.
     * 2. Checks existing local `files/pdf_cache/` file.
     * 3. Downloads on demand from OneDrive (`<oneDriveBasePath>/<KEY>/<filename>`),
     *    swaps atomically, updates DB cache metadata, and runs LRU eviction.
     */
    suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File>

    /**
     * Forces a fresh download of [attachment] from OneDrive, replacing any cached copy.
     */
    suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File>

    /**
     * Cancels an active download for [attachmentKey], if any. A download whose file has already
     * been completely written over the cached copy is kept and only no longer opened.
     */
    fun cancelDownload(attachmentKey: String)
}

/** Why a [CacheNotice] was raised. */
enum class CacheNoticeKind {
    /**
     * The OneDrive copy was downloaded although its checksum differs from the one Zotero recorded;
     * it is used as it is. The mismatch is remembered; while that record is valid, later opens and
     * prefetches neither download it again nor post this notice again. A forced
     * [OneDriveFileService.redownloadAttachment] ignores the record and downloads the file again,
     * posting this notice again if the new copy still differs.
     */
    MD5_MISMATCH_ACCEPTED,

    /** A refresh of a copy that contradicts Zotero's checksum failed, so the old copy was opened. */
    OPENED_POSSIBLY_STALE_COPY
}

/**
 * One pending message about a cached copy that contradicts Zotero's record. It stays in
 * [CacheNoticeSource.cacheNotices] until [CacheNoticeSource.consumeNotice] removes it.
 * The wording is rendered by the UI from [kind] in the current language.
 */
data class CacheNotice(
    val id: Long,
    val attachmentKey: String,
    val kind: CacheNoticeKind
)

/**
 * Observable queue of [CacheNotice]s. Implemented by the OneDrive file manager. A notice that is
 * still pending is not posted again for the same attachment key and kind; a notice is also
 * removed once [consumeNotice] is called for it.
 */
interface CacheNoticeSource {
    /** Pending notices, oldest first. A notice is never dropped before it is consumed. */
    val cacheNotices: StateFlow<List<CacheNotice>>

    /** Removes the notice with [id]; unknown ids are ignored. */
    fun consumeNotice(id: Long)
}

// -----------------------------------------------------------------------------
// Local PDF Cache Management Contracts
// -----------------------------------------------------------------------------

data class CacheStats(
    val totalBytes: Long = 0L,
    val fileCount: Int = 0,
    val limitBytes: Long = AppPreferences.DEFAULT_CACHE_LIMIT_BYTES,
    val cacheDirectoryPath: String = ""
)

interface PdfCacheService {
    suspend fun getCacheStats(): CacheStats

    /**
     * Evicts least-recently-opened cached PDFs until total cached bytes <= `prefs.cacheLimitBytes`.
     * Returns the number of evicted files.
     */
    suspend fun evictIfNeeded(): Int

    /**
     * Removes the cached file for [attachmentKey] and clears its DB cache columns.
     */
    suspend fun removeAttachmentCache(attachmentKey: String): Boolean

    /**
     * Deletes all cached PDFs in `files/pdf_cache/` and resets DB cache metadata.
     * Returns the number of deleted files.
     */
    suspend fun clearAllCache(): Int

    suspend fun clearAllCacheWithReport(): PdfCacheClearReport = PdfCacheClearReport(deletedFileCount = clearAllCache())

    /**
     * Removes specific invalidated cache file paths (confined strictly within `files/pdf_cache/`)
     * when remote attachment filenames/MD5s change or attachments are deleted during sync.
     */
    suspend fun removeStaleCachePaths(paths: Collection<String>): Int = 0

    /**
     * Prefetches all PDF attachments in [collectionKey] (and optionally its subcollections).
     * Returns the count of successfully cached files.
     */
    suspend fun prefetchCollection(
        collectionKey: String,
        includeSubcollections: Boolean = true,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> }
    ): Result<Int>
}

// -----------------------------------------------------------------------------
// External PDF & URL Opener Contracts
// -----------------------------------------------------------------------------

interface ExternalPdfOpenerService {
    fun openPdf(context: Context, file: File, title: String? = null): Result<Unit>
    fun openPdfWithChooser(context: Context, file: File, title: String? = null): Result<Unit>
    fun openUrl(context: Context, url: String): Result<Unit>

    /**
     * Opens a validated `mailto:` link with the system mail intent, so the user picks the email
     * app. Fails when the address is not a safe `mailto:` link or when no app can handle it; the
     * failure message is user-facing. The caller is responsible for the user-gesture gate.
     */
    fun openEmail(context: Context, mailtoUrl: String): Result<Unit>
}

// -----------------------------------------------------------------------------
// Embedded PDF Reader & Main UI Collaboration Contracts
// -----------------------------------------------------------------------------

data class PdfDocumentSession(
    val itemKey: String,
    val itemTitle: String,
    val activeAttachment: AttachmentEntity,
    val filePath: String,
    val alternateAttachments: List<AttachmentEntity> = emptyList(),
    val initialPage: Int = activeAttachment.lastReadPage.coerceAtLeast(0),
    /**
     * True once the reader has reported a page for [activeAttachment] in this session (a settled
     * page, or the exit / switch / reload flush). Only a session that has not landed yet opens at
     * [initialPage]; after that, a rebuilt reader (Activity recreation) or an in-reader redownload
     * resumes `activeAttachment.lastReadPage` instead of jumping back to the open-time page.
     */
    val hasLanded: Boolean = false,
    val showSplitNotes: Boolean = false,
    /**
     * The user's saved two-page-spread choice for this item. The reader still only renders the
     * spread on a wide enough window, but the choice must survive closing and reopening the
     * reader, not just a fold/unfold recomposition.
     */
    val showTwoPageSpread: Boolean = false,
    /**
     * Bumped after an in-reader redownload so the renderer re-opens the same path instead of
     * showing the stale document/error page (file path and attachment key do not change).
     */
    val reloadToken: Long = 0L,
    /** Monotonic reading-session id assigned on publish; 0 is the unassigned default. */
    val sessionGeneration: Long = 0L,
    /**
     * True only when the PDF was verified to open before any read or continue-reading side effect;
     * unverified sessions drive only the reader error overlay and never mark read or persist progress.
     */
    val openVerified: Boolean = true
)

data class PdfReaderUiCallbacks(
    val onClose: () -> Unit,
    val onPageChanged: (attachmentKey: String, pageIndex: Int, totalPages: Int) -> Unit,
    val onSwitchAttachment: (targetAttachment: AttachmentEntity, currentPageIndex: Int) -> Unit,
    val onOpenExternal: (file: File) -> Unit,
    val onToggleNightInvert: (enabled: Boolean) -> Unit,
    val onToggleSplitNotes: (enabled: Boolean) -> Unit,
    /** Persist the user's two-page-spread choice so reopening the item restores it. */
    val onToggleTwoPageSpread: (enabled: Boolean) -> Unit = {},
    val onPageChangedForSession: ((sessionGeneration: Long, attachmentKey: String, pageIndex: Int, totalPages: Int) -> Unit)? = null,
    val onSwitchAttachmentToExplicitPage: ((targetAttachment: AttachmentEntity, pageIndex: Int) -> Unit)? = null
)

// -----------------------------------------------------------------------------
// App Update Check Contracts
// -----------------------------------------------------------------------------

/**
 * Why a manual update check could not answer. The UI builds its sentence from this type; the
 * `detail` next to it is a short fixed phrase (an HTTP status, the name of an exception class),
 * never text from the response.
 */
enum class AppUpdateCheckFailure { OFFLINE, RATE_LIMITED, NO_RELEASE, SERVER_ERROR, UNEXPECTED }

sealed interface AppUpdateCheckResult {
    /** The newest stable release is not newer than the running app. */
    data class UpToDate(val latestVersion: AppVersion) : AppUpdateCheckResult

    /** A newer stable release exists; [releasePageUrl] is where a browser can download it. */
    data class Available(val version: AppVersion, val releasePageUrl: String) : AppUpdateCheckResult

    data class Failed(val reason: AppUpdateCheckFailure, val detail: String) : AppUpdateCheckResult
}

/**
 * Reads the newest stable release of the project on GitHub. Nothing here is automatic: the only
 * trigger is the user tapping "Check for updates" in Settings.
 *
 * One `GET /repos/{owner}/{repo}/releases/latest` per check, with no credentials and no redirect
 * following. Nothing is downloaded besides that JSON document, nothing is installed, and nothing
 * is written: the APK is fetched and installed by the browser and the system installer.
 */
interface AppUpdateService {
    /** The page that lists the releases, for the user who wants to look without checking. */
    val releasesPageUrl: String

    suspend fun checkForUpdate(): AppUpdateCheckResult
}

// -----------------------------------------------------------------------------
// Application Dependency Container Contract
// -----------------------------------------------------------------------------

interface AppDependencies {
    val database: AppDatabase
    val prefs: AppPreferences
    /**
     * User-facing text for everything built without a Composable; follows the app's language
     * (the system language, or the per-app language picked in Settings on Android 13+).
     */
    val strings: AppStrings
    val zoteroSync: ZoteroSyncService
    val oneDriveAuth: OneDriveAuthService
    val oneDriveFiles: OneDriveFileService
    /** Local-only note image reader used by the note reader; never downloads or syncs. */
    val noteImages: NoteImageLocalService
    val pdfCache: PdfCacheService
    val externalOpener: ExternalPdfOpenerService
    val appUpdates: AppUpdateService
}
