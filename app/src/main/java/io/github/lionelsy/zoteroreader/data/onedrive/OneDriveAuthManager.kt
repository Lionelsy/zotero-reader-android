package io.github.lionelsy.zoteroreader.data.onedrive

import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.browser.customtabs.CustomTabsIntent
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.CredentialRemoval
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveSessionMaterialState
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveStartupSeed
import io.github.lionelsy.zoteroreader.data.prefs.SecretBatchCommitOutcome
import io.github.lionelsy.zoteroreader.data.prefs.SecretReadHealth
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import io.github.lionelsy.zoteroreader.domain.OAuthConstants
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveClientIdUpdate
import io.github.lionelsy.zoteroreader.domain.OneDriveSignOut
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.SafeUserMessageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Authenticator
import okhttp3.ConnectionSpec
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

class OneDriveAuthException(
    message: String,
    val oauthError: String? = null,
    val requiresReauth: Boolean = false,
    cause: Throwable? = null
) : IOException(message, cause), SafeUserMessageException

/**
 * Microsoft Identity Platform OAuth 2.0 Authorization Code + PKCE (S256) manager
 * targeting personal Microsoft accounts (`consumers` tenant) with strictly read-only scopes:
 * `Files.Read User.Read offline_access`.
 *
 * Security guarantees:
 * - All tokens, PKCE verifiers, CSRF states, and PKCE timestamps are stored exclusively in
 *   [AppPreferences] over the Android Keystore AES-256-GCM container (memory-only fallback if
 *   Keystore fails).
 * - Sensitive material (`code`, `code_verifier`, `state`, `access_token`, `refresh_token`,
 *   `Authorization` header, raw callback query, raw token JSON) is NEVER written to logs or
 *   retained in exception causes.
 * - `/token` requests use a dedicated derived [OkHttpClient] with `followRedirects(false)`,
 *   `followSslRedirects(false)`, and `retryOnConnectionFailure(false)`, so the app never
 *   forwards non-idempotent POST bodies (`code_verifier`, `refresh_token`) across 307/308
 *   redirects and never replays them on its own. OkHttp 4.12.0 still resends the request once
 *   by itself for a 503 with `Retry-After: 0` or a 421 on a coalesced connection; those two
 *   cases are outside these switches and are stated in the privacy policy.
 * - CSRF `state` verification, 10-minute session TTL check, and one-time PKCE consumption execute
 *   atomically inside a synchronized critical section: mismatched callbacks NEVER clear an active
 *   sign-in session, and concurrent duplicate callbacks exchange the code at most once.
 * - The pasted-callback channel (`handlePastedCallbackUrl`) reuses the exact same
 *   `handleAuthCallbackUrl` validation/exchange path and the same atomic one-time consumption, so
 *   it cannot be used to bypass state/TTL checks.
 * - Tokens, refresh token, profile and pending PKCE state are bound to the Azure application
 *   (client) ID that issued them. Within one process, when the configured ID changes, that
 *   material is cleared before it can be used; re-saving the same ID keeps the session.
 *   The binding lives in memory only: startup takes whatever session material is stored to belong
 *   to the ID configured then, so a change saved before the previous process ended is not detected
 *   by the next launch, which can still use an unexpired access token and pass the pre-check for
 *   a pending callback still within its TTL, under the new ID. Exchanges and refreshes capture a
 *   session generation before their network call and discard the result if the generation moved
 *   (clear-all/sign-out, cancel, new authorization attempt) or the Client ID changed meanwhile.
 *   The one exception to that invalidation is [adoptRestoredSession]: credentials an imported
 *   backup just wrote are adopted under the backup's Client ID, so the restored sign-in is usable
 *   in the same process.
 * - A token response whose `scope` reports anything beyond the three requested read-only scopes
 *   (`Files.Read`, `User.Read`, `offline_access`) is a broader grant: any write permission,
 *   `Files.ReadWrite*`, `Sites.*`, `*.All`, or any other permission the app did not ask for. Such a
 *   token set is never stored and never used. The sign-in fails with an explanation that names the
 *   remedy (revoke the app's consent in the Microsoft account, then sign in again); a refresh that
 *   returns one is handled like `invalid_grant` and the stored session is dropped. A session an
 *   earlier version stored with such a grant is dropped before anything can use or refresh it.
 * - Unconfigured or signed-out states always return safe [Result.failure] values without throwing
 *   uncaught exceptions or issuing network requests.
 */
class OneDriveAuthManager(
    private val prefs: AppPreferences,
    okHttpClient: OkHttpClient = OkHttpClient(),
    private val tokenEndpoint: String = "${OAuthConstants.AUTHORITY_BASE}/token",
    private val graphMeEndpoint: String = DEFAULT_GRAPH_ME_ENDPOINT,
    private val strings: AppStrings,
    private val startupSeed: OneDriveStartupSeed? = null
) : OneDriveAuthService {

    internal var authorizeEndpoint: String = "${OAuthConstants.AUTHORITY_BASE}/authorize"
    internal var clock: () -> Long = { System.currentTimeMillis() }
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    internal val tokenHttpClient: OkHttpClient = okHttpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE)
        .callTimeout(TOKEN_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .apply {
            if (tokenEndpoint.startsWith("https://", ignoreCase = true)) {
                connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            }
        }
        .build()

    // The only OneDrive request that is not a GET is the `/token` POST above. The Graph `/me`
    // client gets the same read-only guard as [OneDriveGraphClient], so no code path through this
    // manager can send a bearer token with a mutating method.
    internal val graphMeHttpClient: OkHttpClient = okHttpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE)
        .addInterceptor(GraphReadOnlyInterceptor())
        .addNetworkInterceptor(GraphReadOnlyInterceptor())
        .apply {
            if (graphMeEndpoint.startsWith("https://", ignoreCase = true)) {
                connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            }
        }
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val pkceLock = Any()
    private val refreshMutex = Mutex()

    /**
     * Azure application (client) ID that issued the persisted access/refresh token, profile and
     * pending PKCE session. `clientIdBindingKnown == false` means the manager has not observed
     * any stored material yet (fresh install, JVM test double), in which case the configured ID
     * is adopted lazily. Once known, a different configured ID means the credentials belong to
     * another Azure application and must never be used again.
     *
     * Guarded by [pkceLock].
     */
    private var boundClientId: String? = null
    private var clientIdBindingKnown: Boolean = false

    /**
     * True when a Client ID change was started but the old session could not be confirmed cleared.
     * Reads, refreshes, authorizations and saves stay fail-closed until a successful confirmation,
     * commit, adopted restore or explicit sign-out resets it. Guarded by [pkceLock].
     */
    private var sessionClearUnconfirmed: Boolean = false

    /**
     * Normalized Client ID of a brand-new authorization attempt started while the stored session
     * is quarantined; only that attempt may pass the quarantine gate on callback. Guarded by
     * [pkceLock]. Never persisted and never logged.
     */
    private var quarantineReloginClientId: String? = null

    /**
     * Bumped whenever the stored session is cleared, a new authorization attempt starts, or a
     * pending sign-in is cancelled. Token exchanges and refreshes capture it before their
     * network call and discard the response when it changed, so a late response can never
     * resurrect credentials that were cleared or re-bound to another Client ID.
     *
     * Guarded by [pkceLock].
     */
    private var sessionGeneration: Long = 0L

    /**
     * Bumped whenever the stored token set is written or cleared (sign-in commit, refresh commit,
     * token-only clear, full session end, adopted session, failed sign-out cleanup). Refreshes
     * capture it with [sessionGeneration] and discard a stale result; a token-only clear never
     * touches [sessionGeneration] or a pending PKCE session.
     *
     * Guarded by [pkceLock].
     */
    private var tokenGeneration: Long = 0L

    /**
     * Process-local identity of the pending OAuth authorization attempt, or 0 when none is
     * pending. Written only under [pkceLock]; [@Volatile] because [pendingOAuthAttemptId] is a
     * pure memory read callable from the main thread. Never persisted and never logged.
     */
    @Volatile
    private var activeOAuthAttemptId: Long = 0L

    /** Monotonic allocator for [activeOAuthAttemptId]; guarded by [pkceLock]. */
    private var lastOAuthAttemptId: Long = 0L

    /** The seed is usable only while no secret changed since it was derived. */
    private fun currentStartupSeed(): OneDriveStartupSeed? =
        startupSeed?.takeIf { it.complete && it.credentialRevision == prefs.secretRevision }

    private val _accountState = MutableStateFlow(
        currentStartupSeed()?.account ?: readAccountStateFromPrefs()
    )
    override val accountState: StateFlow<OneDriveAccountInfo> = _accountState.asStateFlow()

    init {
        synchronized(pkceLock) {
            val seed = currentStartupSeed()
            if (startupSeed != null && seed == null) {
                // A credential write raced construction: refresh the account from storage before
                // the binding/grant checks below decide anything.
                _accountState.value = readAccountStateFromPrefs()
            }
            // First, before the stored session can be used or refreshed: a grant wider than the
            // requested read-only scopes is dropped even when an earlier version kept it.
            val dropped = dropOverbroadStoredGrantLocked(seed)
            // Reconcile credentials restored from a previous process with the Client ID and the
            // durable issuer record at startup. A later settings save then compares against this
            // binding and invalidates; uncertain states stay fail-closed and signed out.
            reconcileStoredBindingAtStartupLocked(if (dropped) null else seed)
        }
    }

    fun isConfigured(): Boolean = runCatching {
        !prefs.oneDriveClientId.isNullOrBlank()
    }.getOrDefault(false)

    override fun hasActiveOAuthSession(): Boolean = synchronized(pkceLock) {
        if (syncClientBindingLocked() != ClientBindingSyncResult.SYNCED &&
            !quarantineReloginAttemptLocked()
        ) {
            return@synchronized false
        }
        if (effectiveClientIdLocked() == null && prefs.oneDriveIssuedClientId == null) {
            return@synchronized false
        }
        val state = prefs.oneDriveOAuthState
        val createdAt = prefs.oneDriveOAuthStateCreatedAt
        if (state.isNullOrBlank() || createdAt <= 0L) return@synchronized false
        val elapsed = clock() - createdAt
        if (elapsed !in -MAX_CLOCK_SKEW_MS..OAUTH_SESSION_TTL_MS) {
            // H2-07: past TTL and never consumed, so no exchange can be in flight: retire the
            // id in memory only; nothing is written while polling.
            activeOAuthAttemptId = 0L
            return@synchronized false
        }
        // H2-07: observing a restored pending session gives it an identity so a later cancel
        // can name it.
        ensureActiveOAuthAttemptIdLocked()
        true
    }

    override fun isValidPendingOAuthCallback(redirectUri: Uri): Boolean {
        val rawUrl = runCatching { redirectUri.toString() }.getOrDefault("")
        return isValidPendingOAuthCallbackUrl(rawUrl)
    }

    override fun oauthCallbackRejection(redirectUri: Uri): OAuthCallbackRejection? {
        val rawUrl = runCatching { redirectUri.toString() }.getOrDefault("")
        return classifyPendingOAuthCallbackUrl(rawUrl)
    }

    /**
     * Non-consuming, constant-time pre-validation used by [io.github.lionelsy.zoteroreader.OAuthRedirectActivity]
     * and [io.github.lionelsy.zoteroreader.ZoteroOdApplication] before pulling MainActivity to the foreground
     * or setting callback status to Processing.
     */
    internal fun isValidPendingOAuthCallbackUrl(redirectUrl: String): Boolean =
        classifyPendingOAuthCallbackUrl(redirectUrl) == null

    /**
     * Classifies why an incoming `zoterood://oauth/callback` link is not acceptable for the active
     * sign-in, or returns null when it is a valid callback for the current PKCE session.
     *
     * Order of checks and side effects are intentionally identical to the previous boolean
     * pre-check:
     * - Wrong scheme/host/path returns [OAuthCallbackRejection.NOT_OUR_CALLBACK] without touching
     *   PKCE state.
     * - Missing/consumed session returns [OAuthCallbackRejection.NO_SESSION].
     * - An elapsed 10-minute TTL purges stale PKCE state and returns [OAuthCallbackRejection.EXPIRED].
     * - CSRF `state` is compared in constant time last and a mismatch returns
     *   [OAuthCallbackRejection.STATE_MISMATCH] WITHOUT consuming the active session (so a forged
     *   callback from another local app can never cancel an ongoing sign-in).
     *
     * Never carries URL fragments, `code` or `state` values.
     */
    internal fun classifyPendingOAuthCallbackUrl(rawUrl: String): OAuthCallbackRejection? {
        val parsedUri = try {
            URI(rawUrl)
        } catch (_: Exception) {
            return OAuthCallbackRejection.NOT_OUR_CALLBACK
        }
        val schemeMatches = parsedUri.scheme.equals(OAuthConstants.REDIRECT_SCHEME, ignoreCase = true)
        val hostMatches = parsedUri.host.equals(OAuthConstants.REDIRECT_HOST, ignoreCase = true)
        val pathMatches = (parsedUri.path ?: "") == OAuthConstants.REDIRECT_PATH
        if (!schemeMatches || !hostMatches || !pathMatches) {
            return OAuthCallbackRejection.NOT_OUR_CALLBACK
        }

        val returnedState = parseQueryParameters(parsedUri.rawQuery)["state"]
        return synchronized(pkceLock) {
            // A Client ID change invalidates the pending PKCE session before it is inspected,
            // so a callback started for the previous Azure application can never be accepted.
            if (syncClientBindingLocked() != ClientBindingSyncResult.SYNCED &&
                !quarantineReloginAttemptLocked()
            ) {
                return@synchronized OAuthCallbackRejection.NO_SESSION
            }
            if (effectiveClientIdLocked() == null && prefs.oneDriveIssuedClientId == null) {
                return@synchronized OAuthCallbackRejection.NO_SESSION
            }
            val expectedState = prefs.oneDriveOAuthState
            val createdAt = prefs.oneDriveOAuthStateCreatedAt
            if (expectedState.isNullOrBlank() || createdAt <= 0L) {
                return@synchronized OAuthCallbackRejection.NO_SESSION
            }
            if (!hasActiveOAuthSession()) {
                discardPendingPkceLocked()
                return@synchronized OAuthCallbackRejection.EXPIRED
            }
            if (PkceHelper.constantTimeEquals(expectedState, returnedState)) {
                null
            } else {
                OAuthCallbackRejection.STATE_MISMATCH
            }
        }
    }

    override fun buildAuthorizeIntent(clientId: String): Result<Intent> {
        return buildAuthorizeUrl(clientId).mapCatching(::buildAuthorizeIntentFromUrl)
    }

    /**
     * Same as [buildAuthorizeIntent] but forces `prompt=select_account`, so re-authorizing or
     * switching accounts never silently reuses the browser's current Microsoft session.
     */
    override fun buildReauthorizeIntent(clientId: String): Result<Intent> {
        return buildAuthorizeUrl(clientId, prompt = PROMPT_SELECT_ACCOUNT)
            .mapCatching(::buildAuthorizeIntentFromUrl)
    }

    /**
     * Builds a Custom Tabs [Intent] for the authorize URL, falling back to a plain
     * `ACTION_VIEW` intent when Custom Tabs extras cannot be constructed.
     */
    private fun buildAuthorizeIntentFromUrl(urlString: String): Intent {
        val parsedUri = Uri.parse(urlString)
        return try {
            val customTabsIntent = CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
            customTabsIntent.intent.apply {
                data = parsedUri
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
        } catch (_: Throwable) {
            Intent(Intent.ACTION_VIEW, parsedUri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
        }
    }

    /**
     * Generates a PKCE S256 session + CSRF state, atomically stores secrets + timestamp in
     * [AppPreferences], and constructs the Microsoft consumer OAuth2 authorize URL.
     *
     * [prompt] is omitted by default: the v2.0 endpoint then signs in the sole current user,
     * shows the account picker for multiple users, or shows the login page when nobody is signed
     * in. `prompt=select_account` is only requested for explicit re-authorization.
     */
    internal fun buildAuthorizeUrl(clientId: String, prompt: String? = null): Result<String> = runCatching {
        val trimmedClientId = clientId.trim()
        require(trimmedClientId.isNotEmpty()) {
            "Microsoft Application (client) ID is required"
        }

        val session = PkceHelper.createSession()
        val createdAt = clock()
        synchronized(pkceLock) {
            // The settings-save path writes AppPreferences directly, outside this class. Reconcile
            // the requested ID with the material already on disk so "save settings, then sign
            // in" behaves exactly like a direct sign-in with a new ID: old tokens/profile/pending
            // PKCE are discarded before the new authorize URL is built.
            if (!applyAuthorizeClientIdLocked(trimmedClientId)) {
                throw OneDriveAuthException(
                    message = strings[R.string.settings_onedrive_client_id_change_clear_failed],
                    oauthError = "session_clear_unconfirmed",
                    requiresReauth = false
                )
            }
            prefs.oneDrivePkceCodeVerifier = session.codeVerifier
            prefs.oneDriveOAuthState = session.state
            prefs.oneDriveOAuthStateCreatedAt = createdAt
            // Every authorization attempt -- first sign-in, re-authorization or "switch browser"
            // -- gets a fresh identity; a cancel captured for the previous attempt cannot match it.
            lastOAuthAttemptId += 1L
            activeOAuthAttemptId = lastOAuthAttemptId
            // Option A (W1F-C2A-M1): only a brand-new attempt started while isolated may carry
            // the callback through the quarantine gate; non-isolated builds clear any stale flag.
            quarantineReloginClientId = if (prefs.oneDriveSessionQuarantined) trimmedClientId else null
            // A new authorization attempt invalidates any exchange still in flight for a
            // previous attempt (even for the same Client ID, e.g. switching accounts).
            sessionGeneration++
        }
        // Pending PKCE material is bookkeeping that does not publish a snapshot by itself.
        // Refresh the cached non-secret summary here (buildAuthorizeUrl runs off the main thread)
        // so the next Settings write stays on the fast path without touching the container.
        prefs.publishSnapshotAfterBookkeeping()

        val urlBuilder = authorizeEndpoint.toHttpUrl().newBuilder()
            .addQueryParameter("client_id", trimmedClientId)
            .addQueryParameter("response_type", "code")
            .addQueryParameter("redirect_uri", OAuthConstants.REDIRECT_URI)
            .addQueryParameter("response_mode", "query")
            .addQueryParameter("scope", OAuthConstants.SCOPES)
            .addQueryParameter("state", session.state)
            .addQueryParameter("code_challenge", session.codeChallenge)
            .addQueryParameter("code_challenge_method", "S256")
        if (prompt != null) {
            urlBuilder.addQueryParameter("prompt", prompt)
        }
        val authorizeUrl = urlBuilder.build().toString()

        runCatching { Log.d(TAG, "Built OneDrive OAuth PKCE authorize request") }
        authorizeUrl
    }

    override suspend fun handleAuthCallback(redirectUri: Uri): Result<OneDriveAccountInfo> {
        val rawUrl = runCatching { redirectUri.toString() }.getOrDefault("")
        return handleAuthCallbackUrl(rawUrl)
    }

    /**
     * Pasted-callback sign-in channel (browser stayed on the consent/result page and never
     * handed `zoterood://oauth/callback` back to the app).
     *
     * The user pastes whatever the browser address bar holds; [extractPastedCallbackUrl] pulls
     * out the callback link and the exchange then runs through [handleAuthCallbackUrl] - the exact
     * same scheme/host/path validation, constant-time CSRF state check, 10-minute TTL check,
     * one-time PKCE consumption and token exchange as a real browser redirect.
     *
     * [raw] (and the extracted link) is never logged and never retained as an exception cause.
     */
    override suspend fun handlePastedCallbackUrl(raw: String): Result<OneDriveAccountInfo> {
        val extracted = extractPastedCallbackUrl(raw)
            ?: return Result.failure(
                OneDriveAuthException(
                    message = strings[R.string.data_onedrive_auth_pasted_callback_link_missing],
                    oauthError = "invalid_callback_input",
                    requiresReauth = false
                )
            )
        return handleAuthCallbackUrl(extracted)
    }

    override fun pendingOAuthAttemptId(): Long = activeOAuthAttemptId

    override fun cancelPendingOAuthSession() {
        var cancelled = false
        synchronized(pkceLock) {
            // A Client ID change while a callback is in flight invalidates the stored session
            // before the pending PKCE material is dropped.
            syncClientBindingLocked()
            // Legacy zero-argument call: cancel whichever attempt is pending right now; a restored
            // session not yet observed gets an id here. With nothing pending this is a no-op.
            if (activeOAuthAttemptId == 0L && pendingOAuthSessionMaterialLocked()) {
                activeOAuthAttemptId = ++lastOAuthAttemptId
            }
            cancelled = cancelPendingOAuthSessionLocked(activeOAuthAttemptId)
        }
        if (cancelled) logPendingOAuthCancelled()
    }

    override fun cancelPendingOAuthSession(attemptId: Long): Boolean {
        var cancelled = false
        synchronized(pkceLock) {
            syncClientBindingLocked()
            cancelled = cancelPendingOAuthSessionLocked(attemptId)
        }
        if (cancelled) logPendingOAuthCancelled()
        return cancelled
    }

    /**
     * Cancels the pending attempt only when [attemptId] matches it. Signed-in tokens survive a
     * plain cancel; a Client ID change clears them via [syncClientBindingLocked] beforehand.
     * Caller must hold [pkceLock].
     */
    private fun cancelPendingOAuthSessionLocked(attemptId: Long): Boolean {
        if (attemptId <= 0L || activeOAuthAttemptId != attemptId) return false
        discardPendingPkceLocked()
        // Invalidates an exchange that already consumed the verifier and is waiting on the
        // token endpoint, so it cannot complete a sign-in the user just cancelled.
        sessionGeneration++
        return true
    }

    private fun logPendingOAuthCancelled() {
        runCatching { Log.i(TAG, "OneDrive pending sign-in cancelled by user") }
    }

    /**
     * String-based callback handler so both Android [Uri] redirects, pasted links and pure JVM
     * tests share the exact same validation, CSRF check, TTL check, token exchange, and profile
     * fetch logic.
     */
    internal suspend fun handleAuthCallbackUrl(redirectUrl: String): Result<OneDriveAccountInfo> {
        return withContext(ioDispatcher) {
            try {
                val parsedUri = try {
                    URI(redirectUrl)
                } catch (_: Exception) {
                    // Never pass URISyntaxException as cause since its message echoes the raw URL
                    // containing OAuth code/state parameters.
                    return@withContext Result.failure(
                        OneDriveAuthException(strings[R.string.data_onedrive_auth_callback_url_unrecognized])
                    )
                }

                val schemeMatches = parsedUri.scheme.equals(OAuthConstants.REDIRECT_SCHEME, ignoreCase = true)
                val hostMatches = parsedUri.host.equals(OAuthConstants.REDIRECT_HOST, ignoreCase = true)
                val pathMatches = (parsedUri.path ?: "") == OAuthConstants.REDIRECT_PATH
                if (!schemeMatches || !hostMatches || !pathMatches) {
                    return@withContext Result.failure(
                        OneDriveAuthException(strings[R.string.data_onedrive_auth_callback_url_invalid])
                    )
                }

                val queryParams = parseQueryParameters(parsedUri.rawQuery)
                val returnedState = queryParams["state"]

                // Critical section: verify CSRF state BEFORE reading/consuming transient PKCE secrets
                // so a forged intent from another local app cannot DoS an active sign-in flow and
                // concurrent duplicate callbacks can consume the session at most once.
                var callbackClientId: String? = null
                var callbackGeneration = 0L
                var bindingInvalidatedBeforeCallback = false
                var consumedAttemptId = 0L
                try {
                val consumption: PkceConsumptionResult = synchronized(pkceLock) {
                    // A Client ID changed after the PKCE session was issued invalidates that
                    // session: the callback would otherwise exchange a code for an app the user
                    // no longer configured.
                    bindingInvalidatedBeforeCallback =
                        (syncClientBindingLocked() != ClientBindingSyncResult.SYNCED &&
                            !quarantineReloginAttemptLocked()) ||
                            (effectiveClientIdLocked() == null && prefs.oneDriveIssuedClientId == null)
                    val expectedState = prefs.oneDriveOAuthState
                    if (!PkceHelper.constantTimeEquals(expectedState, returnedState)) {
                        PkceConsumptionResult.InvalidState
                    } else {
                        val storedVerifier = prefs.oneDrivePkceCodeVerifier
                        val createdAt = prefs.oneDriveOAuthStateCreatedAt
                        val now = clock()
                        val elapsed = now - createdAt
                        if (createdAt <= 0L || elapsed > OAUTH_SESSION_TTL_MS || elapsed < -MAX_CLOCK_SKEW_MS) {
                            discardPendingPkceLocked()
                            PkceConsumptionResult.Expired
                        } else {
                            // State and TTL verified: consume PKCE verifier, CSRF state, and timestamp atomically.
                            // Keep the attempt identity through the code exchange; a matching
                            // cancel must still invalidate it until commit or discard.
                            consumedAttemptId = ensureActiveOAuthAttemptIdLocked()
                            clearTransientPkceState()
                            // Snapshot the client ID and generation this exchange belongs to. The
                            // commit below refuses to write tokens/profile if either changed while
                            // the network calls were in flight.
                            callbackClientId = effectiveClientIdLocked()
                            callbackGeneration = sessionGeneration
                            PkceConsumptionResult.Consumed(storedVerifier)
                        }
                    }
                }
                if (bindingInvalidatedBeforeCallback) {
                    runCatching {
                        Log.w(TAG, "OneDrive OAuth callback rejected: configured Client ID changed")
                    }
                    return@withContext Result.failure(
                        OneDriveAuthException(
                            message = strings[R.string.data_onedrive_auth_client_id_changed_relogin],
                            oauthError = "client_id_changed",
                            requiresReauth = true
                        )
                    )
                }
                val codeVerifier = when (consumption) {
                    PkceConsumptionResult.InvalidState -> {
                        runCatching {
                            Log.w(TAG, "OneDrive OAuth CSRF state validation failed; preserving active PKCE session")
                        }
                        return@withContext Result.failure(
                            OneDriveAuthException(
                                message = strings[R.string.data_onedrive_auth_state_mismatch_ignored],
                                oauthError = "invalid_state",
                                requiresReauth = false
                            )
                        )
                    }
                    PkceConsumptionResult.Expired -> {
                        runCatching {
                            Log.w(TAG, "OneDrive OAuth PKCE session expired; cleared stale transient state")
                        }
                        return@withContext Result.failure(
                            OneDriveAuthException(
                                message = strings[R.string.data_onedrive_auth_session_expired_restart],
                                oauthError = "expired_state",
                                requiresReauth = false
                            )
                        )
                    }
                    is PkceConsumptionResult.Consumed -> consumption.codeVerifier
                }

                val rawOAuthError = queryParams["error"]?.trim()
                if (!rawOAuthError.isNullOrBlank()) {
                    val safeErrorCode = sanitizeOAuthErrorCode(rawOAuthError)
                    runCatching {
                        Log.w(TAG, "OneDrive authorization returned OAuth error: $safeErrorCode")
                    }
                    return@withContext Result.failure(
                        OneDriveAuthException(
                            message = mapSafeOAuthCallbackError(safeErrorCode, strings),
                            oauthError = safeErrorCode,
                            requiresReauth = true
                        )
                    )
                }

                val authCode = queryParams["code"]?.trim()
                if (authCode.isNullOrEmpty()) {
                    return@withContext Result.failure(
                        OneDriveAuthException(strings[R.string.data_onedrive_auth_callback_missing_code])
                    )
                }
                if (codeVerifier.isNullOrBlank()) {
                    return@withContext Result.failure(
                        OneDriveAuthException(strings[R.string.data_onedrive_auth_session_material_missing])
                    )
                }
                val clientId = callbackClientId
                if (clientId.isNullOrEmpty()) {
                    return@withContext Result.failure(
                        OneDriveAuthException(
                            message = strings[R.string.data_onedrive_auth_azure_client_id_missing],
                            oauthError = "not_configured",
                            requiresReauth = false
                        )
                    )
                }

                val exchangeResult = exchangeAuthorizationCode(
                    clientId = clientId,
                    code = authCode,
                    codeVerifier = codeVerifier
                )
                val validatedToken = exchangeResult.getOrElse { error ->
                    return@withContext Result.failure(error)
                }
                val tokenResponse = validatedToken.dto

                val expiresAtMillis = computeExpiresAtMillis(tokenResponse.expiresIn)
                // /me is fetched BEFORE the commit so the token/profile pair can be validated and
                // written in one guarded critical section. A Client ID change or a new/cancelled
                // sign-in while either network call was in flight discards the whole result.
                val profile = fetchUserProfile(tokenResponse.accessToken)
                var committedInfo: OneDriveAccountInfo? = null
                var commitFailure: SecretBatchCommitOutcome? = null
                val committed = refreshMutex.withLock {
                    synchronized(pkceLock) {
                        // Reconcile first: if settings changed the Client ID while the exchange
                        // was in flight, this clears the stale session and bumps the generation.
                        val invalidatedDuringExchange =
                            syncClientBindingLocked() != ClientBindingSyncResult.SYNCED &&
                                !quarantineReloginAttemptLocked()
                        if (invalidatedDuringExchange ||
                            sessionGeneration != callbackGeneration ||
                            !clientIdsMatch(effectiveClientIdLocked(), clientId)
                        ) {
                            false
                        } else {
                            val outcome = prefs.commitOneDriveAuthorization(
                                accessToken = tokenResponse.accessToken,
                                refreshToken = tokenResponse.refreshToken?.ifBlank { null },
                                expiresAtMillis = expiresAtMillis,
                                scopeStatus = validatedToken.scopeStatus,
                                accountEmail = profile?.effectiveEmail,
                                accountDisplayName = profile?.displayName,
                                issuerClientId = clientId
                            )
                            if (outcome == SecretBatchCommitOutcome.PERSISTED) {
                                // A completed sign-in is a new token set: invalidate snapshots taken before it.
                                tokenGeneration++
                                boundClientId = clientId
                                clientIdBindingKnown = true
                                sessionClearUnconfirmed = false
                                if (releaseOAuthAttemptIdLocked(consumedAttemptId)) {
                                    quarantineReloginClientId = null
                                }
                                val info = readAccountStateFromPrefs()
                                _accountState.value = info
                                committedInfo = info
                                true
                            } else {
                                commitFailure = outcome
                                false
                            }
                        }
                    }
                }
                if (!committed) {
                    val outcome = commitFailure
                    if (outcome != null) {
                        runCatching { Log.w(TAG, "OneDrive OAuth commit failed: ${outcome.name}") }
                        val requiresReauth = outcome == SecretBatchCommitOutcome.PARTIAL_UNKNOWN ||
                            outcome == SecretBatchCommitOutcome.STORAGE_DEGRADED
                        if (requiresReauth) {
                            _accountState.value = OneDriveAccountInfo(isSignedIn = false)
                        }
                        return@withContext Result.failure(
                            OneDriveAuthException(
                                message = strings[R.string.data_onedrive_auth_sign_in_verification_failed],
                                oauthError = "credential_commit_failed",
                                requiresReauth = requiresReauth,
                                cause = null
                            )
                        )
                    }
                    runCatching {
                        Log.w(TAG, "OneDrive OAuth result discarded: session changed during exchange")
                    }
                    return@withContext Result.failure(
                        OneDriveAuthException(
                            message = strings[R.string.data_onedrive_auth_sign_in_invalidated],
                            oauthError = "session_invalidated",
                            requiresReauth = true
                        )
                    )
                }

                val updatedInfo = committedInfo ?: readAccountStateFromPrefs()
                runCatching { Log.i(TAG, "OneDrive OAuth sign-in completed") }
                Result.success(updatedInfo)
                } finally {
                    if (consumedAttemptId != 0L) {
                        synchronized(pkceLock) {
                            if (releaseOAuthAttemptIdLocked(consumedAttemptId)) {
                                quarantineReloginClientId = null
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                SafeCrashRecorder.recordNonFatal("onedrive_oauth_callback", t)
                runCatching {
                    Log.e(TAG, "OneDrive OAuth callback handling failed: ${t.javaClass.simpleName}")
                }
                Result.failure(
                    t as? OneDriveAuthException
                        ?: OneDriveAuthException(strings[R.string.data_onedrive_auth_sign_in_verification_failed], cause = null)
                )
            }
        }
    }

    override suspend fun getValidAccessToken(): Result<String> {
        return getAccessTokenInternal(forceRefresh = false)
    }

    /**
     * Forces a single-flight token refresh (used when Graph API returns HTTP 401 before local
     * expiry calculation).
     */
    override suspend fun forceRefreshAccessToken(): Result<String> {
        return getAccessTokenInternal(forceRefresh = true)
    }

    private suspend fun getAccessTokenInternal(forceRefresh: Boolean): Result<String> {
        return withContext(ioDispatcher) {
            try {
                refreshMutex.withLock {
                    // Settings saves write the Client ID directly to AppPreferences. Reconcile
                    // before any token is read so credentials issued by a previous Azure
                    // application are cleared instead of being sent to Graph or refreshed.
                    // The token set and generation are read in the same critical section so a
                    // refresh never pairs a Client ID with tokens from another application.
                    //
                    // The same read refuses a token set whose grant is broader than the read-only
                    // scopes: it is dropped here and never returned or refreshed, even when the
                    // access token still looks fresh.
                    var overbroadStoredGrant = false
                    var blockedByUncertainState = false
                    val snapshot = synchronized(pkceLock) {
                        if (sessionClearUnconfirmed && canConfirmSessionClearedLocked()) {
                            sessionClearUnconfirmed = false
                        }
                        val quarantined = prefs.oneDriveSessionQuarantined
                        val health = if (quarantined) {
                            SecretReadHealth.UNKNOWN
                        } else {
                            prefs.secretReadHealth()
                        }
                        val blocked = quarantined ||
                            health != SecretReadHealth.HEALTHY ||
                            prefs.hasParkedSecretWrites ||
                            sessionClearUnconfirmed
                        val bindingResult = if (blocked) {
                            blockedByUncertainState = true
                            ClientBindingSyncResult.UNCERTAIN
                        } else {
                            syncClientBindingLocked()
                        }
                        when (bindingResult) {
                            ClientBindingSyncResult.UNCERTAIN -> {
                                blockedByUncertainState = true
                                null
                            }
                            ClientBindingSyncResult.INVALIDATED -> null
                            ClientBindingSyncResult.SYNCED -> {
                                if (dropOverbroadStoredGrantLocked()) {
                                    overbroadStoredGrant = true
                                    null
                                } else {
                                    val built = TokenSnapshot(
                                        clientId = effectiveClientIdLocked(),
                                        accessToken = prefs.oneDriveAccessToken,
                                        refreshToken = prefs.oneDriveRefreshToken,
                                        expiresAt = prefs.oneDriveTokenExpiresAt,
                                        generation = sessionGeneration,
                                        tokenGeneration = tokenGeneration
                                    )
                                    val postQuarantined = prefs.oneDriveSessionQuarantined
                                    val postHealth = if (postQuarantined) {
                                        SecretReadHealth.UNKNOWN
                                    } else {
                                        prefs.secretReadHealth()
                                    }
                                    if (postHealth != SecretReadHealth.HEALTHY ||
                                        prefs.hasParkedSecretWrites ||
                                        postQuarantined ||
                                        sessionClearUnconfirmed
                                    ) {
                                        // The snapshot reads themselves hit a transient failure / parked write.
                                        blockedByUncertainState = true
                                        null
                                    } else {
                                        built
                                    }
                                }
                            }
                        }
                    }
                    if (snapshot == null) {
                        return@withLock Result.failure(
                            when {
                                overbroadStoredGrant -> scopeTooBroadException(strings)
                                blockedByUncertainState -> {
                                    _accountState.value = OneDriveAccountInfo(isSignedIn = false)
                                    OneDriveAuthException(
                                        message = strings[R.string.data_onedrive_auth_state_check_failed_relogin],
                                        oauthError = "auth_unavailable",
                                        requiresReauth = true
                                    )
                                }
                                else -> OneDriveAuthException(
                                    message = strings[R.string.data_onedrive_auth_client_id_changed_open_settings],
                                    oauthError = "client_id_changed",
                                    requiresReauth = true
                                )
                            }
                        )
                    }
                    val clientId = snapshot.clientId
                    val currentToken = snapshot.accessToken
                    val refreshToken = snapshot.refreshToken
                    val expiresAt = snapshot.expiresAt
                    val now = clock()
                    val legacyMaterialWithoutOwner = clientId.isNullOrEmpty() &&
                        prefs.oneDriveIssuedClientId == null &&
                        (!currentToken.isNullOrBlank() ||
                            !refreshToken.isNullOrBlank() ||
                            !prefs.oneDriveAccountEmail.isNullOrBlank() ||
                            !prefs.oneDriveAccountDisplayName.isNullOrBlank())
                    if (legacyMaterialWithoutOwner) {
                        _accountState.value = OneDriveAccountInfo(isSignedIn = false)
                        return@withLock Result.failure(
                            OneDriveAuthException(
                                message = strings[R.string.data_onedrive_auth_one_drive_not_configured_requires_reauth],
                                oauthError = "not_configured",
                                requiresReauth = true
                            )
                        )
                    }

                    if (clientId.isNullOrEmpty() &&
                        currentToken.isNullOrBlank() &&
                        refreshToken.isNullOrBlank()
                    ) {
                        _accountState.value = OneDriveAccountInfo(isSignedIn = false)
                        return@withLock Result.failure(
                            OneDriveAuthException(
                                message = strings[R.string.data_onedrive_auth_one_drive_not_configured_before_download],
                                oauthError = "not_configured",
                                requiresReauth = false
                            )
                        )
                    }

                    if (!forceRefresh &&
                        !currentToken.isNullOrBlank() &&
                        now + REFRESH_BUFFER_MILLIS < expiresAt
                    ) {
                        if (!_accountState.value.isSignedIn) {
                            _accountState.value = readAccountStateFromPrefs()
                        }
                        return@withLock Result.success(currentToken)
                    }

                    if (refreshToken.isNullOrBlank()) {
                        val neverSignedIn = currentToken.isNullOrBlank() &&
                            prefs.oneDriveAccountEmail.isNullOrBlank()
                        if (neverSignedIn) {
                            _accountState.value = OneDriveAccountInfo(isSignedIn = false)
                            return@withLock Result.failure(
                                OneDriveAuthException(
                                    message = strings[R.string.data_onedrive_auth_one_drive_not_signed_in_before_download],
                                    oauthError = "not_signed_in",
                                    requiresReauth = true
                                )
                            )
                        }
                        synchronized(pkceLock) {
                            if (tokenGeneration == snapshot.tokenGeneration &&
                                clientIdsMatch(effectiveClientIdLocked(), clientId)
                            ) {
                                clearTokenSessionLocked()
                            } else {
                                runCatching {
                                    Log.w(TAG, "OneDrive expired session clear ignored: session changed")
                                }
                            }
                        }
                        return@withLock Result.failure(
                            OneDriveAuthException(
                                message = strings[R.string.data_onedrive_auth_one_drive_session_expired_open_settings],
                                oauthError = "session_expired",
                                requiresReauth = true
                            )
                        )
                    }

                    if (clientId.isNullOrEmpty()) {
                        return@withLock Result.failure(
                            OneDriveAuthException(
                                message = strings[R.string.data_onedrive_auth_one_drive_not_configured_requires_reauth],
                                oauthError = "not_configured",
                                requiresReauth = true
                            )
                        )
                    }

                    val refreshGeneration = snapshot.generation
                    val refreshResult = refreshWithToken(clientId = clientId, refreshToken = refreshToken)
                    refreshResult.fold(
                        onSuccess = { validated ->
                            val response = validated.dto
                            val newExpiresAt = computeExpiresAtMillis(response.expiresIn)
                            // Test-only seam; production leaves it null. Invoked outside pkceLock
                            // so a test can commit newer tokens without lock re-entry.
                            beforeRefreshCommitForTest?.invoke()
                            var commitFailure: SecretBatchCommitOutcome? = null
                            val committed = synchronized(pkceLock) {
                                // A Client ID change while the refresh was on the wire clears the
                                // old session and bumps the generation; a new authorization
                                // attempt or a sign-out bumps it too. Never write either result.
                                val invalidatedDuringRefresh =
                                    syncClientBindingLocked() != ClientBindingSyncResult.SYNCED
                                if (invalidatedDuringRefresh ||
                                    sessionGeneration != refreshGeneration ||
                                    tokenGeneration != snapshot.tokenGeneration ||
                                    !clientIdsMatch(effectiveClientIdLocked(), clientId)
                                ) {
                                    false
                                } else {
                                    val outcome = prefs.commitOneDriveRefresh(
                                        accessToken = response.accessToken,
                                        refreshToken = response.refreshToken?.takeIf { it.isNotBlank() },
                                        expiresAtMillis = newExpiresAt,
                                        scopeStatus = validated.scopeStatus,
                                        issuerClientId = clientId
                                    )
                                    if (outcome == SecretBatchCommitOutcome.PERSISTED) {
                                        tokenGeneration++
                                        boundClientId = clientId
                                        clientIdBindingKnown = true
                                        sessionClearUnconfirmed = false
                                        _accountState.value = readAccountStateFromPrefs()
                                        true
                                    } else {
                                        commitFailure = outcome
                                        false
                                    }
                                }
                            }
                            if (!committed) {
                                val outcome = commitFailure
                                if (outcome != null) {
                                    runCatching { Log.w(TAG, "OneDrive refresh commit failed: ${outcome.name}") }
                                    val requiresReauth = outcome == SecretBatchCommitOutcome.PARTIAL_UNKNOWN ||
                                        outcome == SecretBatchCommitOutcome.STORAGE_DEGRADED
                                    if (requiresReauth) {
                                        _accountState.value = OneDriveAccountInfo(isSignedIn = false)
                                    }
                                    Result.failure(
                                        OneDriveAuthException(
                                            message = strings[R.string.data_onedrive_auth_state_check_failed_relogin],
                                            oauthError = if (outcome == SecretBatchCommitOutcome.PARTIAL_UNKNOWN) {
                                                "session_invalidated"
                                            } else {
                                                "credential_commit_failed"
                                            },
                                            requiresReauth = requiresReauth
                                        )
                                    )
                                } else {
                                    runCatching {
                                        Log.w(TAG, "OneDrive token refresh discarded: session changed while refreshing")
                                    }
                                    Result.failure(
                                        OneDriveAuthException(
                                            message = strings[R.string.data_onedrive_auth_state_changed_relogin],
                                            oauthError = "session_invalidated",
                                            requiresReauth = true
                                        )
                                    )
                                }
                            } else {
                                runCatching { Log.d(TAG, "OneDrive access token refreshed successfully") }
                                Result.success(response.accessToken)
                            }
                        },
                        onFailure = { err ->
                            val authErr = err as? OneDriveAuthException
                            if (authErr?.requiresReauth == true) {
                                // Only clear if this rejection still belongs to the token set that
                                // issued the refresh; an old invalid_grant must not wipe tokens
                                // written or cleared since the snapshot, another Client ID's
                                // session, or a pending PKCE session started meanwhile.
                                val cleared = synchronized(pkceLock) {
                                    if (tokenGeneration == snapshot.tokenGeneration &&
                                        clientIdsMatch(effectiveClientIdLocked(), clientId)
                                    ) {
                                        clearTokenSessionLocked()
                                        true
                                    } else {
                                        false
                                    }
                                }
                                if (cleared) {
                                    runCatching {
                                        Log.w(
                                            TAG,
                                            "OneDrive refresh rejected (${sanitizeOAuthErrorCode(authErr.oauthError)}); clearing tokens"
                                        )
                                    }
                                } else {
                                    runCatching {
                                        Log.w(TAG, "OneDrive refresh rejection ignored: session changed")
                                    }
                                }
                            } else {
                                runCatching { Log.w(TAG, "OneDrive token refresh failed transiently") }
                            }
                            Result.failure(err)
                        }
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                SafeCrashRecorder.recordNonFatal("onedrive_get_token", t)
                runCatching {
                    Log.w(TAG, "OneDrive access token lookup failed safely: ${t.javaClass.simpleName}")
                }
                Result.failure(
                    OneDriveAuthException(
                        message = strings[R.string.data_onedrive_auth_state_check_failed_relogin],
                        oauthError = "auth_unavailable",
                        requiresReauth = false,
                        cause = null
                    )
                )
            }
        }
    }

    override suspend fun signOut() {
        endSession(removalForGood = false)
    }

    override suspend fun signOutForGood(): OneDriveSignOut = endSession(removalForGood = true)

    /**
     * Ends the session under both locks, off the caller's thread because the removal waits for the
     * disk. [removalForGood] is the user's own sign-out; every other caller ends the session the
     * ordinary way (see [signOutForGood]). The outcome is taken from what the removal returned and,
     * if something after it threw, from the state of the store: a result nobody reports would let
     * the user believe a session gone that a later launch reads back.
     */
    private suspend fun endSession(removalForGood: Boolean): OneDriveSignOut {
        var wasPersisting = prefs.isSecureStorageAvailable
        // Whether a container of an earlier launch can still be read before this sign-out. One that
        // this sign-out destroys is a loss the outcome has to name, whatever else goes wrong.
        var wasSurviving = prefs.savedSecretsMaySurviveWipe
        val outcome = withContext(ioDispatcher) {
            try {
                refreshMutex.withLock {
                    synchronized(pkceLock) {
                        // Read under the lock, so that it is this sign-out's "before" and not
                        // whatever another path did to the store while this one waited for it.
                        wasPersisting = prefs.isSecureStorageAvailable
                        wasSurviving = prefs.savedSecretsMaySurviveWipe
                        val removal = if (removalForGood) signOutLocked() else {
                            endSessionLocked()
                            sessionClearUnconfirmed = false
                            quarantineReloginClientId = null
                            CredentialRemoval.PERSISTED
                        }
                        when (removal) {
                            CredentialRemoval.PERSISTED, CredentialRemoval.NOTHING_PERSISTED ->
                                OneDriveSignOut.SIGNED_OUT
                            CredentialRemoval.SAVED_CREDENTIALS_CLEARED -> OneDriveSignOut.SAVED_CREDENTIALS_CLEARED
                            CredentialRemoval.SAVED_CREDENTIALS_LEFT_BEHIND ->
                                OneDriveSignOut.SAVED_CREDENTIALS_LEFT_BEHIND
                            CredentialRemoval.SAVED_CREDENTIALS_LEFT_UNRECORDED ->
                                OneDriveSignOut.SAVED_CREDENTIALS_LEFT_UNRECORDED
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                SafeCrashRecorder.recordNonFatal("onedrive_sign_out", t)
                // Even if clearing storage failed, invalidate in-flight exchange/refresh writes so a
                // late response cannot be mistaken for a live session.
                synchronized(pkceLock) {
                    sessionGeneration++
                    tokenGeneration++
                    boundClientId = effectiveClientIdLocked()
                    clientIdBindingKnown = true
                    activeOAuthAttemptId = 0L
                    quarantineReloginClientId = null
                }
                _accountState.value = OneDriveAccountInfo(isSignedIn = false)
                when {
                    // Read after the failure, the way the removal's own result is judged by the
                    // state it left: whether a container can still be read, and whether a later
                    // launch is told to destroy it.
                    prefs.savedSecretsMaySurviveWipe && prefs.wipeRetryIsRecorded ->
                        OneDriveSignOut.SAVED_CREDENTIALS_LEFT_BEHIND
                    prefs.savedSecretsMaySurviveWipe -> OneDriveSignOut.SAVED_CREDENTIALS_LEFT_UNRECORDED
                    // The store gave up here, or a container that could still be read until this
                    // sign-out destroyed it: the saved credentials are gone either way.
                    wasSurviving || wasPersisting && !prefs.isSecureStorageAvailable ->
                        OneDriveSignOut.SAVED_CREDENTIALS_CLEARED
                    else -> OneDriveSignOut.SIGNED_OUT
                }
            }
        }
        runCatching { Log.i(TAG, "OneDrive session signed out") }
        return outcome
    }

    /**
     * Observes every call to [refreshAccountStateFromPrefs]. Test seam: production leaves it null.
     */
    @Volatile
    internal var onRefreshAccountStateFromPrefs: (() -> Unit)? = null

    /**
     * Re-reads the persisted account identity into [accountState]. Only that cache is refreshed:
     * the manager stays bound to the Client ID it bound to when it last signed in, so this must
     * not be used to adopt credentials written by someone else — that is [adoptRestoredSession].
     * Internal, not part of [OneDriveAuthService]: production calls it only from
     * [adoptRestoredSession], and a public interface member would invite the unsafe sequence.
     */
    internal fun refreshAccountStateFromPrefs() {
        _accountState.value = readAccountStateFromPrefs()
        onRefreshAccountStateFromPrefs?.invoke()
    }

    /**
     * Observes every refresh success right before it enters the commit critical section.
     * Test seam: production leaves it null. Any test that sets it must reset it to null in a
     * `finally` block so later tests never observe a stale handler.
     */
    @Volatile
    internal var beforeRefreshCommitForTest: (() -> Unit)? = null

    /**
     * Test-only token commit used to force an interleaving with a refresh that is about to commit.
     * Never call from production code. The caller must not hold `refreshMutex` when invoking it:
     * this method only takes [pkceLock], which keeps it out of the refreshMutex -> pkceLock lock
     * order and avoids lock-order recursion.
     */
    internal fun commitTokensForTest(
        clientId: String,
        accessToken: String,
        refreshToken: String?,
        expiresAt: Long,
        scopeStatus: OneDriveScopeStatus,
        email: String?,
        displayName: String?
    ) {
        synchronized(pkceLock) {
            val oldRefresh = prefs.oneDriveRefreshToken
            val oldEmail = prefs.oneDriveAccountEmail
            val outcome = prefs.commitOneDriveAuthorization(
                accessToken = accessToken,
                refreshToken = refreshToken?.ifBlank { null } ?: oldRefresh,
                expiresAtMillis = expiresAt,
                scopeStatus = scopeStatus,
                accountEmail = email ?: oldEmail,
                accountDisplayName = displayName,
                issuerClientId = clientId
            )
            if (outcome == SecretBatchCommitOutcome.PERSISTED) {
                tokenGeneration++
                boundClientId = clientId
                clientIdBindingKnown = true
                sessionClearUnconfirmed = false
                _accountState.value = readAccountStateFromPrefs()
            }
        }
    }

    /**
     * Adopts a OneDrive session that was restored outside this manager (an imported configuration
     * backup) and rebinds this manager to the restored Client ID.
     *
     * [restore] performs the credential writes while this manager holds [refreshMutex], and the
     * rebind happens before the lock is released. Without the lock a token request from a download
     * that is still running could land between the write and the rebind, see the new refresh token
     * under the old binding and be treated exactly like a Settings save: `client_id_changed`, then
     * the session wiped — the restored sign-in gone before it was ever used. With the rebind in
     * place the first token request refreshes with the restored token instead.
     *
     * This is the only place that adopts stored material without asking [syncClientBindingLocked]
     * (it does what `init` does for a session restored by a previous process). That guard is left
     * untouched, so changing the Client ID in Settings still invalidates the previous session.
     *
     * Deliberately not part of [refreshAccountStateFromPrefs]: that only re-reads the account
     * cache, and a caller that used it after a Settings save would hand the old token to the new
     * Client ID. Callers sign out first, so a refresh already on the wire cannot overwrite the
     * restored token afterwards.
     */
    override suspend fun <T> adoptRestoredSession(restore: () -> T): T = refreshMutex.withLock {
        val restored = restore()
        synchronized(pkceLock) {
            // An exchange or refresh that captured the previous session before the restore must
            // not write its result over the restored credentials.
            sessionGeneration++
            tokenGeneration++
            activeOAuthAttemptId = 0L
            quarantineReloginClientId = null
            sessionClearUnconfirmed = false
            val configuredClientId = effectiveClientIdLocked()
            val quarantined = prefs.oneDriveSessionQuarantined
            val healthy = !quarantined && prefs.secretReadHealth() == SecretReadHealth.HEALTHY
            val issuedRecorded = when {
                quarantined -> true
                !healthy -> false
                else -> {
                    val desired = if (hasTokenOrProfileMaterialLocked()) configuredClientId else null
                    prefs.oneDriveIssuedClientId == desired ||
                        prefs.persistOneDriveIssuedClientIdDurably(desired)
                }
            }
            boundClientId = if (quarantined) prefs.oneDriveIssuedClientId ?: configuredClientId else configuredClientId
            clientIdBindingKnown = issuedRecorded
        }
        refreshAccountStateFromPrefs()
        restored
    }

    private fun ensureActiveOAuthAttemptIdLocked(): Long {
        if (activeOAuthAttemptId == 0L) {
            lastOAuthAttemptId += 1L
            activeOAuthAttemptId = lastOAuthAttemptId
        }
        return activeOAuthAttemptId
    }

    private fun releaseOAuthAttemptIdLocked(attemptId: Long): Boolean {
        if (attemptId != 0L && activeOAuthAttemptId == attemptId) {
            activeOAuthAttemptId = 0L
            return true
        }
        return false
    }

    private fun pendingOAuthSessionMaterialLocked(): Boolean =
        !prefs.oneDrivePkceCodeVerifier.isNullOrBlank() ||
            !prefs.oneDriveOAuthState.isNullOrBlank() ||
            prefs.oneDriveOAuthStateCreatedAt > 0L

    private fun discardPendingPkceLocked() {
        clearTransientPkceState()
        activeOAuthAttemptId = 0L
        quarantineReloginClientId = null
    }

    private fun clearTransientPkceState() {
        prefs.clearTransientPkceState()
        // The removal is bookkeeping that does not emit a snapshot; refresh the cached summary so
        // the next non-sensitive write does not rebuild it (and decrypt the container) on main.
        prefs.publishSnapshotAfterBookkeeping()
    }

    /** Configured Azure application ID, normalized. Caller must hold [pkceLock]. */
    private fun effectiveClientIdLocked(): String? =
        OneDriveClientIdBinding.normalize(prefs.oneDriveClientId)

    /**
     * Azure client IDs are GUIDs and therefore case-insensitive. A settings save that only
     * changes casing must not be treated as switching to another application.
     */
    private fun clientIdsMatch(first: String?, second: String?): Boolean =
        OneDriveClientIdBinding.equivalent(first, second)

    /** Any persisted artifact whose lifetime is tied to one Azure application. */
    private fun hasSessionMaterialLocked(seed: OneDriveStartupSeed? = null): Boolean {
        if (seed != null) return seed.hasAnySessionMaterial
        return !prefs.oneDriveAccessToken.isNullOrBlank() ||
            !prefs.oneDriveRefreshToken.isNullOrBlank() ||
            !prefs.oneDriveAccountDisplayName.isNullOrBlank() ||
            !prefs.oneDriveAccountEmail.isNullOrBlank() ||
            !prefs.oneDrivePkceCodeVerifier.isNullOrBlank() ||
            !prefs.oneDriveOAuthState.isNullOrBlank() ||
            prefs.oneDriveOAuthStateCreatedAt > 0L
    }

    private fun reconcileStoredBindingAtStartupLocked(seed: OneDriveStartupSeed?) {
        val configuredClientId = effectiveClientIdLocked()
        val issuedClientId = prefs.oneDriveIssuedClientId
        if (prefs.oneDriveSessionQuarantined ||
            prefs.hasParkedSecretWrites ||
            prefs.secretReadHealth() != SecretReadHealth.HEALTHY
        ) {
            boundClientId = issuedClientId ?: configuredClientId
            clientIdBindingKnown = false
            _accountState.value = OneDriveAccountInfo(isSignedIn = false)
            return
        }
        val hasMaterial = hasSessionMaterialLocked(seed)
        if (prefs.hasParkedSecretWrites ||
            prefs.secretReadHealth() != SecretReadHealth.HEALTHY
        ) {
            boundClientId = issuedClientId ?: configuredClientId
            clientIdBindingKnown = false
            _accountState.value = OneDriveAccountInfo(isSignedIn = false)
            return
        }
        if (!hasMaterial) {
            if (issuedClientId != null && !prefs.persistOneDriveIssuedClientIdDurably(null)) {
                boundClientId = issuedClientId
                clientIdBindingKnown = false
            }
            return
        }
        if (issuedClientId != null) {
            if (clientIdsMatch(issuedClientId, configuredClientId)) {
                boundClientId = configuredClientId
                clientIdBindingKnown = true
                return
            }
            val cleared = clearSessionForClientChangeLocked(issuedClientId)
            boundClientId = if (cleared) configuredClientId else issuedClientId
            clientIdBindingKnown = true
            return
        }
        if (configuredClientId != null) {
            // Legacy/unknown provenance: trust current config once and record it durably.
            if (prefs.persistOneDriveIssuedClientIdDurably(configuredClientId)) {
                boundClientId = configuredClientId
                clientIdBindingKnown = true
            } else {
                boundClientId = null
                clientIdBindingKnown = false
            }
            return
        }
        // No issued record and no configured ID: persisted material has no attributable owner.
        boundClientId = null
        clientIdBindingKnown = false
    }

    private fun hasTokenOrProfileMaterialLocked(): Boolean =
        !prefs.oneDriveAccessToken.isNullOrBlank() ||
            !prefs.oneDriveRefreshToken.isNullOrBlank() ||
            !prefs.oneDriveAccountEmail.isNullOrBlank() ||
            !prefs.oneDriveAccountDisplayName.isNullOrBlank()

    /**
     * Ends the session the way the app does it on its own; [signOutLocked] is the user's way.
     * Wipes tokens, refresh token, profile, expiry/scope status and pending PKCE state, and
     * advances [sessionGeneration]. Caller must hold [pkceLock].
     */
    private fun endSessionLocked() {
        endingSession { prefs.clearOneDriveSession() }
    }

    /**
     * Ends the session at the user's request. The credentials are removed so that a later launch
     * cannot read them back, see [AppPreferences.signOutOneDriveSession]; what that came to is
     * returned. Caller must hold [pkceLock].
     */
    private fun signOutLocked(): CredentialRemoval {
        val result = endingSession { prefs.signOutOneDriveSession() }
        sessionClearUnconfirmed = false
        return result
    }

    /**
     * The part both ways share. The generation bump happens in `finally` so even a storage failure
     * invalidates in-flight exchange/refresh results instead of letting them write back later.
     */
    private inline fun <T> endingSession(end: () -> T): T = try {
        end()
    } finally {
        sessionGeneration++
        tokenGeneration++
        boundClientId = effectiveClientIdLocked()
        clientIdBindingKnown = true
        activeOAuthAttemptId = 0L
        quarantineReloginClientId = null
        _accountState.value = OneDriveAccountInfo(isSignedIn = false)
    }

    /**
     * G8/G15 confirmation predicate: the old session may be treated as gone only when the
     * secret store is healthy and every removal is persisted/confirmed.
     */
    private fun canConfirmSessionClearedLocked(): Boolean =
        !hasSessionMaterialLocked() &&
            !prefs.hasParkedSecretWrites &&
            !prefs.savedSecretsMaySurviveWipe &&
            (!prefs.isSecureStorageAvailable || prefs.allCredentialWritesPersisted) &&
            prefs.secretReadHealth() == SecretReadHealth.HEALTHY

    private fun confirmedMaterialStateLocked(): OneDriveSessionMaterialState {
        if (prefs.oneDriveSessionQuarantined) return OneDriveSessionMaterialState.UNKNOWN
        if (sessionClearUnconfirmed) {
            if (!canConfirmSessionClearedLocked()) return OneDriveSessionMaterialState.UNKNOWN
            sessionClearUnconfirmed = false
            return OneDriveSessionMaterialState.NONE
        }
        val state = prefs.oneDriveSessionMaterialState()
        if (state == OneDriveSessionMaterialState.UNKNOWN) return state
        if (prefs.oneDriveSessionQuarantined ||
            prefs.hasParkedSecretWrites ||
            prefs.secretReadHealth() != SecretReadHealth.HEALTHY
        ) {
            return OneDriveSessionMaterialState.UNKNOWN
        }
        return state
    }

    /** Durably restores the issued record after a failed change; falls back in-memory + nonfatal. */
    private fun restoreIssuedClientIdLocked(issuedClientId: String?): Boolean {
        if (prefs.persistOneDriveIssuedClientIdDurably(issuedClientId)) return true
        // Disk write failed: keep this process fail-closed with the in-memory value.
        runCatching { prefs.oneDriveIssuedClientId = issuedClientId }
        SafeCrashRecorder.recordNonFatal(
            "onedrive_client_id_change",
            IOException("issued client id restore was not durable")
        )
        return false
    }

    /**
     * Shared by reconcile/startup, syncClientBindingLocked, applyAuthorizeClientIdLocked and
     * applyConfiguredClientIdLocked: ends the old session under pkceLock and confirms it via
     * canConfirmSessionClearedLocked. On any failure/cancellation the issued record is restored
     * durably, the state stays fail-closed, and false is returned.
     */
    private fun clearSessionForClientChangeLocked(issuedBefore: String?): Boolean {
        val cleared = try {
            endSessionLocked()
            canConfirmSessionClearedLocked()
        } catch (ce: CancellationException) {
            restoreIssuedClientIdLocked(issuedBefore)
            sessionClearUnconfirmed = true
            throw ce
        } catch (t: Throwable) {
            SafeCrashRecorder.recordNonFatal("onedrive_client_id_change", t)
            false
        }
        if (!cleared) {
            restoreIssuedClientIdLocked(issuedBefore)
            sessionClearUnconfirmed = true
            return false
        }
        sessionClearUnconfirmed = false
        return true
    }

    /** Signs the account out for FAILED_SESSION_CLEAR paths where clearing has started, is parked, or could not be confirmed (W1F-C2A-L1 / W1H-07-M1). */
    private fun failSessionClearLocked(): OneDriveClientIdUpdate {
        _accountState.value = OneDriveAccountInfo(isSignedIn = false)
        return OneDriveClientIdUpdate.FAILED_SESSION_CLEAR
    }

    /**
     * Clears only the persisted token set and account identity (see [AppPreferences.clearOneDriveTokens])
     * and invalidates refresh snapshots through [tokenGeneration]. Leaves [sessionGeneration], the
     * Client ID binding and any pending PKCE/sign-in-attempt bookkeeping (including its attempt
     * identity) untouched, so a pending re-authorization survives. Caller must hold [pkceLock].
     */
    private fun clearTokenSessionLocked() {
        try {
            prefs.clearOneDriveTokens()
        } finally {
            tokenGeneration++
            _accountState.value = OneDriveAccountInfo(isSignedIn = false)
        }
    }

    /**
     * Drops a stored token set whose grant is broader than the requested read-only scopes, so that
     * it can be neither returned nor refreshed. Returns true when a session was dropped.
     *
     * Only a session stored by an earlier version can be in this state: that version kept such
     * tokens and only badged them, whereas [executeTokenRequest] now refuses the token set before
     * either commit path could write it.
     *
     * Caller must hold [pkceLock].
     */
    private fun dropOverbroadStoredGrantLocked(seed: OneDriveStartupSeed? = null): Boolean {
        val hasTokens = if (seed != null) {
            seed.hasAccessToken || seed.hasRefreshToken
        } else {
            !prefs.oneDriveAccessToken.isNullOrBlank() ||
                !prefs.oneDriveRefreshToken.isNullOrBlank()
        }
        val scope = seed?.oneDriveScopeStatus ?: prefs.oneDriveScopeStatus
        if (!hasTokens || scope != OneDriveScopeStatus.WRITE_DETECTED) {
            return false
        }
        clearTokenSessionLocked()
        runCatching {
            Log.w(TAG, "OneDrive session dropped: stored grant exceeds the requested read-only scopes")
        }
        return true
    }

    private enum class ClientBindingSyncResult { SYNCED, INVALIDATED, UNCERTAIN }

    private fun quarantineReloginAttemptLocked(): Boolean =
        prefs.oneDriveSessionQuarantined &&
            quarantineReloginClientId != null &&
            OneDriveClientIdBinding.equivalent(quarantineReloginClientId, effectiveClientIdLocked())

    private fun syncClientBindingLocked(): ClientBindingSyncResult {
        val configuredClientId = effectiveClientIdLocked()
        val issuedClientId = prefs.oneDriveIssuedClientId
        if (sessionClearUnconfirmed && canConfirmSessionClearedLocked()) {
            sessionClearUnconfirmed = false
        }
        val health = if (prefs.oneDriveSessionQuarantined) {
            SecretReadHealth.UNKNOWN
        } else {
            // Probing here replays parked removals / clears a stale transient error when the
            // store recovered; quarantine skips probing so no secret work happens while isolated.
            prefs.secretReadHealth()
        }
        if (health != SecretReadHealth.HEALTHY ||
            prefs.hasParkedSecretWrites ||
            sessionClearUnconfirmed
        ) {
            boundClientId = issuedClientId ?: configuredClientId
            clientIdBindingKnown = false
            return ClientBindingSyncResult.UNCERTAIN
        }
        // Fast path: the configured ID is unchanged since the last observation. Only the
        // plaintext general preference is read, so token lookups that happen for every Graph
        // request do not decrypt the whole secret store.
        if (clientIdBindingKnown && clientIdsMatch(boundClientId, configuredClientId)) {
            if (OneDriveClientIdBinding.sessionBelongsToConfigured(issuedClientId, configuredClientId)) {
                return ClientBindingSyncResult.SYNCED
            }
        }
        val hasMaterial = hasSessionMaterialLocked()
        val postHealth = if (prefs.oneDriveSessionQuarantined) {
            SecretReadHealth.UNKNOWN
        } else {
            prefs.secretReadHealth()
        }
        if (prefs.hasParkedSecretWrites || postHealth != SecretReadHealth.HEALTHY) {
            boundClientId = issuedClientId ?: configuredClientId
            clientIdBindingKnown = false
            return ClientBindingSyncResult.UNCERTAIN
        }
        if (!hasMaterial) {
            if (issuedClientId != null && !prefs.persistOneDriveIssuedClientIdDurably(null)) {
                boundClientId = issuedClientId
                clientIdBindingKnown = false
                return ClientBindingSyncResult.UNCERTAIN
            }
            boundClientId = configuredClientId
            clientIdBindingKnown = true
            return ClientBindingSyncResult.SYNCED
        }
        if (issuedClientId == null && configuredClientId == null) {
            boundClientId = null
            clientIdBindingKnown = false
            return ClientBindingSyncResult.SYNCED
        }
        if (!clientIdBindingKnown) {
            // Legacy/unknown provenance (for example material restored before this manager
            // observed it): the currently configured ID is the only candidate.
            if (issuedClientId == null || clientIdsMatch(issuedClientId, configuredClientId)) {
                if (issuedClientId == null && configuredClientId != null &&
                    !prefs.persistOneDriveIssuedClientIdDurably(configuredClientId)
                ) {
                    boundClientId = null
                    clientIdBindingKnown = false
                    return ClientBindingSyncResult.UNCERTAIN
                }
                boundClientId = configuredClientId
                clientIdBindingKnown = true
                return ClientBindingSyncResult.SYNCED
            }
        }
        val issuedBefore = issuedClientId
        val previousBinding = issuedBefore ?: boundClientId.takeIf { clientIdBindingKnown }
        if (clearSessionForClientChangeLocked(issuedBefore)) {
            boundClientId = configuredClientId
            clientIdBindingKnown = true
        } else {
            boundClientId = previousBinding
            clientIdBindingKnown = previousBinding != null
        }
        return ClientBindingSyncResult.INVALIDATED
    }

    /**
     * Applies [requestedClientId] for a fresh authorization attempt, invalidating credentials
     * and pending PKCE state issued by a different Client ID first. Caller must hold [pkceLock].
     *
     * Returns false when the previous session could not be confirmed cleared or the issuer record
     * could not be persisted: no configuration, issuer record or new PKCE state is written then.
     */
    private fun applyAuthorizeClientIdLocked(requestedClientId: String): Boolean {
        val previouslyConfiguredClientId = effectiveClientIdLocked()
        val issuedClientId = prefs.oneDriveIssuedClientId
        if (prefs.oneDriveSessionQuarantined) {
            // Option A (W1F-C2A-M1): isolated state may save a new configuration and start a
            // brand-new authorization attempt without touching old session material or evidence.
            if (previouslyConfiguredClientId != requestedClientId) {
                prefs.oneDriveClientId = requestedClientId
            }
            boundClientId = issuedClientId ?: requestedClientId
            clientIdBindingKnown = false
            _accountState.value = OneDriveAccountInfo(isSignedIn = false)
            return true
        }
        val materialState = confirmedMaterialStateLocked()
        if (materialState == OneDriveSessionMaterialState.UNKNOWN) return false
        if (materialState == OneDriveSessionMaterialState.NONE) {
            if (issuedClientId != requestedClientId &&
                !prefs.persistOneDriveIssuedClientIdDurably(requestedClientId)
            ) {
                return false
            }
            if (previouslyConfiguredClientId != requestedClientId) {
                prefs.oneDriveClientId = requestedClientId
            }
            boundClientId = requestedClientId
            clientIdBindingKnown = true
            sessionClearUnconfirmed = false
            return true
        }
        val provenance = issuedClientId ?: when {
            clientIdBindingKnown -> boundClientId
            previouslyConfiguredClientId != null -> previouslyConfiguredClientId
            else -> null
        }
        if (provenance != null && clientIdsMatch(provenance, requestedClientId)) {
            if (issuedClientId == null) {
                // Legacy attribution (G15-3): record the configured/provenance ID durably once.
                val recordValue = previouslyConfiguredClientId ?: provenance
                if (!prefs.persistOneDriveIssuedClientIdDurably(recordValue)) return false
            }
            prefs.oneDriveClientId = requestedClientId
            boundClientId = requestedClientId
            clientIdBindingKnown = true
            sessionClearUnconfirmed = false
            return true
        }
        val previousBinding = provenance ?: previouslyConfiguredClientId
        val cleared = clearSessionForClientChangeLocked(issuedClientId)
        if (!cleared) {
            boundClientId = previousBinding
            clientIdBindingKnown = previousBinding != null
            return false
        }
        if (!prefs.persistOneDriveIssuedClientIdDurably(requestedClientId)) {
            restoreIssuedClientIdLocked(issuedClientId)
            boundClientId = previousBinding
            clientIdBindingKnown = previousBinding != null
            sessionClearUnconfirmed = true
            return false
        }
        prefs.oneDriveClientId = requestedClientId
        boundClientId = requestedClientId
        clientIdBindingKnown = true
        sessionClearUnconfirmed = false
        return true
    }

    override suspend fun applyConfiguredClientId(clientId: String?): OneDriveClientIdUpdate =
        withContext(ioDispatcher) {
            refreshMutex.withLock {
                synchronized(pkceLock) { applyConfiguredClientIdLocked(clientId) }
            }
        }

    private fun applyConfiguredClientIdLocked(rawClientId: String?): OneDriveClientIdUpdate {
        val requested = OneDriveClientIdBinding.normalize(rawClientId)
        val configured = effectiveClientIdLocked()
        val issued = prefs.oneDriveIssuedClientId
        if (prefs.oneDriveSessionQuarantined) {
            // Option A (W1F-C2A-M1): isolated state only saves the configuration. Old session
            // material and marker/issued/apply-pending evidence stay untouched; the user must
            // complete a fresh sign-in whose PERSISTED commit clears quarantine.
            if (requested != configured) prefs.oneDriveClientId = requested
            _accountState.value = OneDriveAccountInfo(isSignedIn = false)
            boundClientId = issued ?: requested
            clientIdBindingKnown = false
            return OneDriveClientIdUpdate.SAVED_SIGN_IN_REQUIRED
        }
        quarantineReloginClientId = null
        val materialState = confirmedMaterialStateLocked()
        if (materialState == OneDriveSessionMaterialState.UNKNOWN) {
            // Zero-write preflight failure: no clearing started; keep the previous accountState (W1H-07-M1).
            return OneDriveClientIdUpdate.FAILED_SESSION_CLEAR
        }
        if (materialState == OneDriveSessionMaterialState.NONE) {
            if (requested == configured && issued == null) return OneDriveClientIdUpdate.UNCHANGED
            if (issued != null && !prefs.persistOneDriveIssuedClientIdDurably(null)) {
                // Zero-write preflight failure (no session material): keep the previous accountState.
                return OneDriveClientIdUpdate.FAILED_SESSION_CLEAR
            }
            if (requested != configured) prefs.oneDriveClientId = requested
            boundClientId = requested
            clientIdBindingKnown = true
            sessionClearUnconfirmed = false
            return OneDriveClientIdUpdate.SAVED_NO_SESSION
        }
        val provenance = issued ?: if (clientIdBindingKnown) boundClientId else configured
        val sameApplication = if (provenance != null) {
            clientIdsMatch(provenance, requested)
        } else {
            requested == null && configured == null
        }
        if (sameApplication) {
            val configChanged = requested != configured
            val recordAdded = issued == null && provenance != null
            if (recordAdded) {
                // Legacy attribution (G15-3): configured spelling is recorded once, durably.
                val recordValue = configured ?: provenance
                if (!prefs.persistOneDriveIssuedClientIdDurably(recordValue)) {
                    // Zero-write preflight failure (existing material untouched): keep the previous accountState.
                    return OneDriveClientIdUpdate.FAILED_SESSION_CLEAR
                }
            }
            if (configChanged) prefs.oneDriveClientId = requested
            boundClientId = requested
            clientIdBindingKnown = true
            sessionClearUnconfirmed = false
            return if (configChanged || recordAdded) {
                OneDriveClientIdUpdate.SAVED_SESSION_KEPT
            } else {
                OneDriveClientIdUpdate.UNCHANGED
            }
        }
        val issuedBefore = issued
        val previousBinding = issuedBefore ?: boundClientId.takeIf { clientIdBindingKnown } ?: configured
        val cleared = clearSessionForClientChangeLocked(issuedBefore)
        if (!cleared) {
            boundClientId = previousBinding
            clientIdBindingKnown = previousBinding != null
            return failSessionClearLocked()
        }
        if (issuedBefore != null) {
            if (!prefs.persistOneDriveIssuedClientIdDurably(null)) {
                restoreIssuedClientIdLocked(issuedBefore)
                boundClientId = previousBinding
                clientIdBindingKnown = previousBinding != null
                sessionClearUnconfirmed = true
                return failSessionClearLocked()
            }
        } else if (requested != null) {
            // Legacy unattributed material (G15-3): only after the old session is confirmed
            // cleared may the new configuration/issuer be recorded.
            if (!prefs.persistOneDriveIssuedClientIdDurably(requested)) {
                restoreIssuedClientIdLocked(null)
                boundClientId = previousBinding
                clientIdBindingKnown = previousBinding != null
                sessionClearUnconfirmed = true
                return failSessionClearLocked()
            }
        }
        prefs.oneDriveClientId = requested
        boundClientId = requested
        clientIdBindingKnown = true
        sessionClearUnconfirmed = false
        return OneDriveClientIdUpdate.SAVED_SESSION_ENDED
    }

    private fun readAccountStateFromPrefs(): OneDriveAccountInfo {
        if (prefs.oneDriveSessionQuarantined) {
            return OneDriveAccountInfo(isSignedIn = false)
        }
        return runCatching {
            val hasTokens = !prefs.oneDriveAccessToken.isNullOrBlank() ||
                !prefs.oneDriveRefreshToken.isNullOrBlank()
            OneDriveAccountInfo(
                isSignedIn = hasTokens,
                displayName = if (hasTokens) prefs.oneDriveAccountDisplayName else null,
                email = if (hasTokens) prefs.oneDriveAccountEmail else null,
                expiresAtMillis = if (hasTokens) prefs.oneDriveTokenExpiresAt else 0L
            )
        }.getOrDefault(OneDriveAccountInfo(isSignedIn = false))
    }

    private fun computeExpiresAtMillis(expiresInSeconds: Long): Long {
        val safeSeconds = if (expiresInSeconds > 0L) expiresInSeconds else DEFAULT_EXPIRES_IN_SECONDS
        return clock() + safeSeconds * 1000L
    }

    private fun exchangeAuthorizationCode(
        clientId: String,
        code: String,
        codeVerifier: String
    ): Result<ValidatedTokenResponse> {
        val formBody = FormBody.Builder()
            .add("client_id", clientId)
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", OAuthConstants.REDIRECT_URI)
            .add("code_verifier", codeVerifier)
            .add("scope", OAuthConstants.SCOPES)
            .build()

        return executeTokenRequest(formBody)
    }

    private fun refreshWithToken(
        clientId: String,
        refreshToken: String
    ): Result<ValidatedTokenResponse> {
        val formBody = FormBody.Builder()
            .add("client_id", clientId)
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("scope", OAuthConstants.SCOPES)
            .build()

        return executeTokenRequest(formBody)
    }

    private fun executeTokenRequest(formBody: FormBody): Result<ValidatedTokenResponse> {
        val request = Request.Builder()
            .url(tokenEndpoint)
            .post(formBody)
            .header("Accept", "application/json")
            .build()

        return try {
            tokenHttpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val errorDto = runCatching {
                        json.decodeFromString(OAuthErrorDto.serializer(), rawBody)
                    }.getOrNull()
                    val errorCode = errorDto?.error?.takeIf { it.isNotBlank() }?.let {
                        sanitizeOAuthErrorCode(it)
                    }
                    val requiresReauth = errorCode != null &&
                        REAUTH_ERROR_CODES.any { it.equals(errorCode, ignoreCase = true) }
                    val safeMessage = when {
                        // OAuth error codes are diagnostics for logs, not vocabulary for the UI.
                        requiresReauth -> strings[R.string.data_onedrive_auth_token_expired_relogin]
                        response.code in 300..399 ->
                            strings[R.string.data_onedrive_auth_token_redirect_incomplete]
                        errorCode.equals("invalid_client", ignoreCase = true) ->
                            strings[R.string.data_onedrive_auth_token_invalid_client]
                        errorCode != null -> strings[R.string.data_onedrive_auth_token_failed_with_code]
                        else -> strings[R.string.data_onedrive_auth_token_failed_unknown]
                    }
                    return Result.failure(
                        OneDriveAuthException(
                            message = safeMessage,
                            oauthError = errorCode,
                            requiresReauth = requiresReauth,
                            cause = null
                        )
                    )
                }

                val dto = json.decodeFromString(TokenResponseDto.serializer(), rawBody)
                if (dto.accessToken.isBlank()) {
                    return Result.failure(
                        OneDriveAuthException(
                            message = strings[R.string.data_onedrive_auth_token_missing_access_token],
                            oauthError = "missing_access_token",
                            requiresReauth = true,
                            cause = null
                        )
                    )
                }
                if (!dto.tokenType.equals("Bearer", ignoreCase = true)) {
                    return Result.failure(
                        OneDriveAuthException(
                            message = strings[R.string.data_onedrive_auth_token_invalid_token_type],
                            oauthError = "token_type_invalid",
                            requiresReauth = true,
                            cause = null
                        )
                    )
                }

                val scopeStatus = evaluateGrantedScopeStatus(dto.scope)
                if (scopeStatus == OneDriveScopeStatus.WRITE_DETECTED) {
                    // A broader grant than the app asked for. This is the single place both token
                    // paths go through, so neither commit path ever sees these tokens: the sign-in
                    // reports the failure without writing anything, and a refresh treats it like
                    // `invalid_grant` (requiresReauth) and drops the stored session. Only scope
                    // names reach the log; the tokens and the raw response never do.
                    runCatching {
                        Log.w(
                            TAG,
                            "OneDrive token response reports scopes beyond the requested read-only " +
                                "set; rejected: ${describeGrantedScopes(dto.scope)}"
                        )
                    }
                    return Result.failure(scopeTooBroadException(strings))
                }
                Result.success(ValidatedTokenResponse(dto = dto, scopeStatus = scopeStatus))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ioe: IOException) {
            runCatching { Log.w(TAG, "OneDrive token request network error: ${ioe.javaClass.simpleName}") }
            Result.failure(
                OneDriveAuthException(
                    message = strings[R.string.data_onedrive_auth_token_network_failed],
                    cause = null
                )
            )
        } catch (t: Throwable) {
            // Never retain SerializationException as cause because its message may include
            // fragments of raw JSON containing access_token or refresh_token.
            runCatching { Log.w(TAG, "Failed to parse OneDrive token response: ${t.javaClass.simpleName}") }
            Result.failure(
                OneDriveAuthException(
                    message = strings[R.string.data_onedrive_auth_token_response_parse_failed],
                    cause = null
                )
            )
        }
    }

    private fun fetchUserProfile(accessToken: String): GraphUserProfileDto? {
        val request = Request.Builder()
            .url(graphMeEndpoint)
            .get()
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .build()

        return try {
            graphMeHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    runCatching { Log.w(TAG, "Graph /me profile fetch returned HTTP ${response.code}") }
                    return null
                }
                val body = response.body?.string().orEmpty()
                if (body.isBlank()) return null
                json.decodeFromString(GraphUserProfileDto.serializer(), body)
            }
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "Graph /me profile fetch failed: ${t.javaClass.simpleName}") }
            null
        }
    }

    private sealed interface PkceConsumptionResult {
        data class Consumed(val codeVerifier: String?) : PkceConsumptionResult
        data object InvalidState : PkceConsumptionResult
        data object Expired : PkceConsumptionResult
    }

    /**
     * A token set that passed every check. [scopeStatus] is therefore never
     * [OneDriveScopeStatus.WRITE_DETECTED]: [executeTokenRequest] turns such a response into a
     * failure instead, which is what keeps the commit paths from ever persisting one.
     */
    private data class ValidatedTokenResponse(
        val dto: TokenResponseDto,
        val scopeStatus: OneDriveScopeStatus
    )

    /**
     * Consistent read of the persisted token set plus the generations it belongs to. Taken under
     * [pkceLock] so a Client ID change can never pair one application's ID with another
     * application's tokens.
     */
    private data class TokenSnapshot(
        val clientId: String?,
        val accessToken: String?,
        val refreshToken: String?,
        val expiresAt: Long,
        val generation: Long,
        val tokenGeneration: Long
    )

    @Serializable
    private data class TokenResponseDto(
        @SerialName("access_token") val accessToken: String = "",
        @SerialName("refresh_token") val refreshToken: String? = null,
        @SerialName("expires_in") val expiresIn: Long = DEFAULT_EXPIRES_IN_SECONDS,
        @SerialName("token_type") val tokenType: String = "Bearer",
        @SerialName("scope") val scope: String? = null
    )

    @Serializable
    private data class OAuthErrorDto(
        @SerialName("error") val error: String? = null,
        @SerialName("error_description") val errorDescription: String? = null
    )

    @Serializable
    private data class GraphUserProfileDto(
        @SerialName("displayName") val displayName: String? = null,
        @SerialName("mail") val mail: String? = null,
        @SerialName("userPrincipalName") val userPrincipalName: String? = null
    ) {
        val effectiveEmail: String?
            get() = mail?.trim()?.ifEmpty { null }
                ?: userPrincipalName?.trim()?.ifEmpty { null }
    }

    companion object {
        private const val TAG = "OneDriveAuthManager"
        const val DEFAULT_GRAPH_ME_ENDPOINT = "https://graph.microsoft.com/v1.0/me"
        internal const val REFRESH_BUFFER_MILLIS = 2L * 60L * 1000L // 2 minutes
        internal const val OAUTH_SESSION_TTL_MS = 10L * 60L * 1000L // 10 minutes
        internal const val PROMPT_SELECT_ACCOUNT = "select_account"
        private const val MAX_CLOCK_SKEW_MS = 60L * 1000L
        private const val MAX_PASTED_CALLBACK_INPUT_CHARS = 4096
        /** Upper bound on scope names written to the log for one rejected token response. */
        private const val MAX_LOGGED_SCOPE_NAMES = 12
        private const val TOKEN_CALL_TIMEOUT_SECONDS = 30L
        private const val DEFAULT_EXPIRES_IN_SECONDS = 3600L

        /**
         * Extracts the first `zoterood://oauth/callback?...` link from arbitrary pasted text
         * (address bar contents, share sheets, chat messages).
         *
         * Case-insensitive scheme/host but a case-sensitive `/callback` path; the link must not be
         * followed by another URL character, so `zoterood://oauth/callback/extra`,
         * `zoterood://oauth/callback/`, `zoterood://oauth/callbackX` and foreign schemes never match.
         * Surrounding quotes, angle brackets, CJK parentheses or prose are ignored. Only extracts -
         * never rewrites - the URL; all validation still happens in [handleAuthCallbackUrl].
         */
        internal fun extractPastedCallbackUrl(raw: String): String? {
            if (raw.isBlank() || raw.length > MAX_PASTED_CALLBACK_INPUT_CHARS) return null
            return PASTED_CALLBACK_REGEX.find(raw)?.value
        }

        private val PASTED_CALLBACK_REGEX = Regex(
            """(?i)zoterood://oauth/callback(?:\?[A-Za-z0-9\-._~%!$&*+,;=:@/?#]*)?(?![A-Za-z0-9\-._~%!$&*+,;=:@/?#])"""
        )

        private val REAUTH_ERROR_CODES = setOf(
            "invalid_grant",
            "interaction_required",
            "consent_required",
            "login_required"
        )

        /**
         * The only scopes the app requests ([OAuthConstants.SCOPES], lower-cased). A token response
         * is acceptable when every scope it reports is one of them.
         */
        private val REQUESTED_READ_ONLY_SCOPES = setOf("files.read", "user.read", "offline_access")

        /** [OneDriveAuthException.oauthError] of the rejection issued for a broader grant. */
        internal const val OAUTH_ERROR_SCOPE_TOO_BROAD = "scope_too_broad"

        /**
         * What the user is told when a token set carries a broader grant than the app asked for.
         * It names the cause (the consent the Microsoft account gave this app is too wide, not a
         * network or configuration fault) and the only remedy that narrows it again.
         *
         * Static text only, like every other [OneDriveAuthException] message: it reaches the UI
         * through `SecretRedactor.userFacing` unchanged. The sentence is one resource
         * (`data_onedrive_auth_scope_too_broad`) even though the source used adjacent literals.
         */
        private fun scopeTooBroadException(strings: AppStrings): OneDriveAuthException = OneDriveAuthException(
            message = strings[R.string.data_onedrive_auth_scope_too_broad],
            oauthError = OAUTH_ERROR_SCOPE_TOO_BROAD,
            requiresReauth = true,
            cause = null
        )

        internal fun sanitizeOAuthErrorCode(raw: String?): String {
            if (raw.isNullOrBlank()) return "unknown"
            val cleaned = buildString(64) {
                for (ch in raw.trim()) {
                    if (ch.isLetterOrDigit() || ch == '_' || ch == '.' || ch == '-') {
                        append(ch)
                        if (length >= 64) break
                    }
                }
            }
            return cleaned.ifEmpty { "unknown" }
        }

        private fun splitScopes(rawScope: String?): List<String> = rawScope.orEmpty()
            .trim()
            .split(Regex("\\s+"))
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }

        /**
         * Scope names of a rejected response, for the log only. Each name is reduced to the same
         * safe alphabet as [sanitizeOAuthErrorCode]; nothing else from the response is read.
         */
        private fun describeGrantedScopes(rawScope: String?): String = splitScopes(rawScope)
            .take(MAX_LOGGED_SCOPE_NAMES)
            .joinToString(" ") { sanitizeOAuthErrorCode(it) }

        /**
         * Classifies the `scope` a token response reports.
         *
         * - Blank or absent: [OneDriveScopeStatus.UNVERIFIED]. The consumers tenant may leave the
         *   field out; nothing in such a response says the grant is broader than requested.
         * - Any scope outside [REQUESTED_READ_ONLY_SCOPES]: [OneDriveScopeStatus.WRITE_DETECTED].
         *   An allow-list rather than a list of known write scopes, so it catches a write
         *   permission (`Files.ReadWrite*`) just like a broader read one (`Files.Read.All`,
         *   `Sites.*`, `*.All`) or a permission this app never asked for.
         * - Requested scopes only, `Files.Read` among them: [OneDriveScopeStatus.VERIFIED_READ_ONLY].
         * - Requested scopes only, without `Files.Read`: [OneDriveScopeStatus.UNVERIFIED]. Such a
         *   token cannot read files, but it is not broader than what was asked for.
         *
         * [OneDriveScopeStatus.WRITE_DETECTED] keeps its name and persisted value (the Settings
         * badge and stored state depend on them) and now means "broader than requested".
         */
        internal fun evaluateGrantedScopeStatus(rawScope: String?): OneDriveScopeStatus {
            val scopes = splitScopes(rawScope)
            if (scopes.isEmpty()) return OneDriveScopeStatus.UNVERIFIED

            val hasWriteOrBroadScope = scopes.any { token -> token !in REQUESTED_READ_ONLY_SCOPES }
            if (hasWriteOrBroadScope) return OneDriveScopeStatus.WRITE_DETECTED

            return if ("files.read" in scopes) {
                OneDriveScopeStatus.VERIFIED_READ_ONLY
            } else {
                OneDriveScopeStatus.UNVERIFIED
            }
        }

        private fun mapSafeOAuthCallbackError(oauthError: String, strings: AppStrings): String {
            return when (oauthError.lowercase()) {
                "access_denied" -> strings[R.string.data_onedrive_auth_callback_access_denied]
                "consent_required", "interaction_required", "login_required" ->
                    strings[R.string.data_onedrive_auth_callback_consent_required]
                "temporarily_unavailable", "server_error" ->
                    strings[R.string.data_onedrive_auth_callback_service_unavailable]
                "invalid_scope", "unauthorized_client", "invalid_client" ->
                    strings[R.string.data_onedrive_auth_callback_invalid_client]
                else -> strings[R.string.data_onedrive_auth_callback_unknown_error]
            }
        }

        internal fun parseQueryParameters(rawQuery: String?): Map<String, String> {
            if (rawQuery.isNullOrBlank()) return emptyMap()
            val result = LinkedHashMap<String, String>()
            rawQuery.split('&').forEach { pair ->
                if (pair.isBlank()) return@forEach
                val idx = pair.indexOf('=')
                val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
                val rawVal = if (idx >= 0) pair.substring(idx + 1) else ""
                val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault("")
                val value = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault("")
                if (key.isNotEmpty()) {
                    result[key] = value
                }
            }
            return result
        }
    }
}

internal object OneDriveClientIdBinding {
    fun normalize(raw: String?): String? = raw?.trim()?.ifEmpty { null }
    fun equivalent(rawFirst: String?, rawSecond: String?): Boolean {
        val first = normalize(rawFirst)
        val second = normalize(rawSecond)
        if (first == null || second == null) return first == null && second == null
        return first.equals(second, ignoreCase = true)
    }
    fun sessionBelongsToConfigured(issuedClientId: String?, configuredClientId: String?): Boolean =
        issuedClientId == null || equivalent(issuedClientId, configuredClientId)
    fun sessionValueIfConsistent(issuedClientId: String?, configuredClientId: String?, value: String?): String? =
        value?.takeIf { it.isNotBlank() && sessionBelongsToConfigured(issuedClientId, configuredClientId) }
}
