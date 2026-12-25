package io.github.lionelsy.zoteroreader

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import io.github.lionelsy.zoteroreader.domain.OAuthConstants
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import io.github.lionelsy.zoteroreader.ui.MainScreen
import io.github.lionelsy.zoteroreader.ui.MainViewModel
import io.github.lionelsy.zoteroreader.ui.theme.AppSystemBarAppearanceEffect
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.util.PerfFrameMetricsMonitor
import io.github.lionelsy.zoteroreader.util.PerfFrameMetricsSession
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.perfTrace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels {
        MainViewModel.Factory(zoteroApplication())
    }

    private var frameMetricsSession: PerfFrameMetricsSession? = null

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        perfTrace("mainActivityCreate") {
            enableEdgeToEdge()

            // Read the first-frame theme outside composition: StateFlow.value must not be read
            // from a composable, and the lifecycle-aware collector takes over once STARTED.
            val initialThemeMode = viewModel.settings.value.themeMode
            setContent {
                val themeMode by remember(viewModel) {
                    settingsThemeModeFlow(viewModel.settings)
                }.collectAsStateWithLifecycle(
                    initialValue = initialThemeMode
                )

                // Startup metric only: report "fully drawn" once the list projection has loaded, so
                // `am start -W` / logcat measure the app with real content rather than the skeleton.
                LaunchedEffect(viewModel) {
                    viewModel.listContentLoaded.first { it }
                    reportFullyDrawn()
                }

                val windowSizeClass = calculateWindowSizeClass(this)

                ZoteroStudyTheme(themeMode = themeMode) {
                    AppSystemBarAppearanceEffect()

                    MainScreen(
                        viewModel = viewModel,
                        windowWidthSizeClass = windowSizeClass.widthSizeClass
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        zoteroApplication().foregroundWorkTracker.retryPendingServiceStart()
    }

    override fun onStart() {
        super.onStart()
        if (BuildConfig.DEBUG && frameMetricsSession == null) {
            frameMetricsSession = PerfFrameMetricsMonitor.attach(window)
        }
    }

    override fun onStop() {
        detachFrameMetricsSession()
        super.onStop()
    }

    override fun onDestroy() {
        detachFrameMetricsSession()
        super.onDestroy()
    }

    private fun detachFrameMetricsSession() {
        val session = frameMetricsSession ?: return
        frameMetricsSession = null
        PerfFrameMetricsMonitor.detach(session)
    }
}

/**
 * The only settings value MainActivity needs: the app theme. Mapping first and dropping repeats
 * keeps unrelated settings writes (sync flags, cache limit, account fields) from recomposing the
 * Activity's root content while still emitting whenever the theme changes.
 */
internal fun settingsThemeModeFlow(
    settings: Flow<AppSettingsSnapshot>
): Flow<ThemeMode> = settings.map { it.themeMode }.distinctUntilChanged()

internal fun isAcceptableOAuthCallbackIntent(
    action: String?,
    scheme: String?,
    host: String?,
    path: String?,
    hasActiveSession: Boolean
): Boolean {
    if (!hasActiveSession) return false
    if (action != Intent.ACTION_VIEW) return false
    if (!scheme.equals(OAuthConstants.REDIRECT_SCHEME, ignoreCase = true)) return false
    if (!host.equals(OAuthConstants.REDIRECT_HOST, ignoreCase = true)) return false
    return path == OAuthConstants.REDIRECT_PATH
}

/**
 * Only a structurally valid callback whose reason is "no session yet" or "session expired" is
 * worth pulling MainActivity to the foreground with a static explanation. A state mismatch
 * (forged callback hitting an ACTIVE session) and foreign URIs stay silent: the redirect activity
 * just finishes without touching UI state, so anti-hijacking behaviour is unchanged.
 */
internal fun shouldReturnToAppOnRejectedCallback(rejection: OAuthCallbackRejection?): Boolean =
    rejection == OAuthCallbackRejection.NO_SESSION || rejection == OAuthCallbackRejection.EXPIRED

/**
 * True only when the app itself launched an authorize intent recently. The redirect activity is
 * `exported` for the browser hand-back, so any local app can send the same custom-scheme URI;
 * requiring a real attempt keeps NO_SESSION/EXPIRED from being used as a foreground-popup vector.
 * The window is intentionally wider than the 10-minute PKCE TTL so a genuinely expired callback
 * still gets its explanation.
 */
internal fun hasRecentOneDriveSignInAttempt(
    attemptAtMillis: Long,
    nowMillis: Long,
    windowMillis: Long = 15L * 60L * 1_000L
): Boolean = attemptAtMillis > 0L &&
    nowMillis >= attemptAtMillis &&
    nowMillis - attemptAtMillis <= windowMillis

/** Outcome of evaluating an incoming `zoterood://oauth/callback` intent. */
internal sealed interface OAuthRedirectOutcome {
    data object Accepted : OAuthRedirectOutcome
    data object RefusedCallback : OAuthRedirectOutcome
    data class Rejected(val rejection: OAuthCallbackRejection) : OAuthRedirectOutcome
    data class Dropped(val rejection: OAuthCallbackRejection?) : OAuthRedirectOutcome
}

/**
 * Combines the callback classification with the pure intent-shape and attempt-window rules.
 * Kept free of Android types so the decision is JVM-testable; the activity evaluates the
 * encrypted-store reads off the main thread and passes the results in.
 */
internal fun resolveOAuthRedirectOutcome(
    rejection: OAuthCallbackRejection?,
    action: String?,
    scheme: String?,
    host: String?,
    path: String?,
    hasActiveSession: Boolean,
    attemptAtMillis: Long,
    nowMillis: Long,
    submitCallback: () -> Boolean
): OAuthRedirectOutcome {
    if (rejection == null && isAcceptableOAuthCallbackIntent(action, scheme, host, path, hasActiveSession)) {
        return if (submitCallback()) {
            OAuthRedirectOutcome.Accepted
        } else {
            OAuthRedirectOutcome.RefusedCallback
        }
    }
    if (rejection != null && shouldReturnToAppOnRejectedCallback(rejection) &&
        hasRecentOneDriveSignInAttempt(attemptAtMillis = attemptAtMillis, nowMillis = nowMillis)
    ) {
        return OAuthRedirectOutcome.Rejected(rejection)
    }
    return OAuthRedirectOutcome.Dropped(rejection)
}

/**
 * Receives Microsoft OAuth2 PKCE callback (`zoterood://oauth/callback`), hands the URI to
 * [ZoteroOdApplication.handleOAuthCallback] -> [io.github.lionelsy.zoteroreader.domain.OneDriveAuthService.handleAuthCallback],
 * and brings [MainActivity] back to the foreground cleanly.
 */
class OAuthRedirectActivity : ComponentActivity() {

    private var processJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null && zoteroApplication().isOAuthRedirectWorkActive()) {
            // A configuration change recreated the Activity while the application scope is still
            // evaluating the callback: that job owns the outcome and brings MainActivity forward,
            // so this shell finishes instead of cancelling or re-submitting the callback.
            finish()
            return
        }
        processIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        processIntent(intent)
    }

    private fun processIntent(callbackIntent: Intent?) {
        if (callbackIntent?.action != Intent.ACTION_VIEW) {
            finish()
            return
        }
        val uri = callbackIntent.data ?: run {
            finish()
            return
        }
        val app = zoteroApplication()
        val nowMillis = System.currentTimeMillis()
        processJob?.cancel()
        // Pre-validate redirect structure, 10-minute PKCE TTL (purging expired stale state),
        // and constant-time CSRF state match BEFORE bringing MainActivity to the foreground
        // or transitioning callback UI status to Processing. These checks read (and on expiry
        // clear) the encrypted credential container, so they run off the main thread.
        // The work runs in the application scope, not the Activity's own lifecycle scope: this
        // noHistory Activity can be destroyed by rotation or leaving the task while Keystore work
        // is still running, and that must neither cancel the callback nor drop its hand-back.
        processJob = app.launchOAuthRedirectWork {
            val outcome = withContext(Dispatchers.IO) {
                val rejection = app.oneDriveAuth.oauthCallbackRejection(uri)
                val hasActiveSession =
                    rejection == null && app.oneDriveAuth.hasActiveOAuthSession()
                val attemptAtMillis =
                    if (rejection != null && shouldReturnToAppOnRejectedCallback(rejection)) {
                        app.prefs.oneDriveSignInAttemptAt
                    } else {
                        0L
                    }
                resolveOAuthRedirectOutcome(
                    rejection = rejection,
                    action = callbackIntent.action,
                    scheme = uri.scheme,
                    host = uri.host,
                    path = uri.path,
                    hasActiveSession = hasActiveSession,
                    attemptAtMillis = attemptAtMillis,
                    nowMillis = nowMillis,
                    submitCallback = { app.handleOAuthCallback(uri) }
                )
            }
            when (outcome) {
                OAuthRedirectOutcome.Accepted -> returnToMainActivity()
                OAuthRedirectOutcome.RefusedCallback -> Unit
                is OAuthRedirectOutcome.Rejected -> {
                    app.notifyOAuthCallbackRejected(outcome.rejection)
                    returnToMainActivity()
                }
                is OAuthRedirectOutcome.Dropped -> {
                    SafeCrashRecorder.leaveBreadcrumb(
                        "oauth_cb_dropped:${outcome.rejection?.name ?: "shape"}"
                    )
                }
            }
            if (!isDestroyed) finish()
        }
    }

    private fun returnToMainActivity() {
        // The job outlives this Activity, so use the application context once it is gone.
        val context = if (isDestroyed) applicationContext else this
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        context.startActivity(launchIntent)
    }
}
