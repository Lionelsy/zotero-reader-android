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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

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

            setContent {
                val themeMode by remember(viewModel) {
                    settingsThemeModeFlow(viewModel.settings)
                }.collectAsStateWithLifecycle(
                    initialValue = viewModel.settings.value.themeMode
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

/**
 * Receives Microsoft OAuth2 PKCE callback (`zoterood://oauth/callback`), hands the URI to
 * [ZoteroOdApplication.handleOAuthCallback] -> [io.github.lionelsy.zoteroreader.domain.OneDriveAuthService.handleAuthCallback],
 * and brings [MainActivity] back to the foreground cleanly.
 */
class OAuthRedirectActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        if (processIntent(intent)) {
            returnToMainActivity()
        }
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (processIntent(intent)) {
            returnToMainActivity()
        }
        finish()
    }

    private fun processIntent(callbackIntent: Intent?): Boolean {
        if (callbackIntent?.action != Intent.ACTION_VIEW) return false
        val uri = callbackIntent.data ?: return false
        val app = zoteroApplication()
        // Pre-validate redirect structure, 10-minute PKCE TTL (purging expired stale state),
        // and constant-time CSRF state match BEFORE bringing MainActivity to the foreground
        // or transitioning callback UI status to Processing.
        val rejection = app.oneDriveAuth.oauthCallbackRejection(uri)
        if (rejection == null && isAcceptableOAuthCallbackIntent(
                action = callbackIntent.action,
                scheme = uri.scheme,
                host = uri.host,
                path = uri.path,
                // Do not hardcode `true`: re-check the session at the point of use so a session
                // consumed between classification and acceptance cannot be replayed.
                hasActiveSession = app.oneDriveAuth.hasActiveOAuthSession()
            )
        ) {
            return app.handleOAuthCallback(uri)
        }
        if (rejection != null && shouldReturnToAppOnRejectedCallback(rejection) &&
            hasRecentOneDriveSignInAttempt(
                attemptAtMillis = app.prefs.oneDriveSignInAttemptAt,
                nowMillis = System.currentTimeMillis()
            )
        ) {
            app.notifyOAuthCallbackRejected(rejection)
            return true
        }
        SafeCrashRecorder.leaveBreadcrumb("oauth_cb_dropped:${rejection?.name ?: "shape"}")
        return false
    }

    private fun returnToMainActivity() {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        startActivity(launchIntent)
    }
}
