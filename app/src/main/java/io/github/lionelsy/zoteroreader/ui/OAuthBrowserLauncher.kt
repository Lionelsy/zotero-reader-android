package io.github.lionelsy.zoteroreader.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.annotation.StringRes
import io.github.lionelsy.zoteroreader.R

/**
 * Opens the Microsoft OAuth authorize page in a browser chosen for reliable
 * `zoterood://oauth/callback` hand-back.
 *
 * Why this exists instead of letting the system default browser win:
 * `CustomTabsClient.getPackageName(context, packages, ignoreDefault = false)` inserts the
 * current `ACTION_VIEW` default browser at the FRONT of the candidate list before probing
 * `CustomTabsService`. On a vivo device that means the OEM browser is picked even though the
 * caller listed Edge/Chrome first. Here the trusted Custom Tabs browsers are probed first (Edge
 * to the top), and only when none of them is installed does the default browser get used -
 * as a Custom Tab when it supports one, otherwise as a plain `ACTION_VIEW`.
 *
 * The authorize [Intent] itself is produced by the OAuth manager (already carrying
 * `EXTRA_SESSION` + `CATEGORY_BROWSABLE`); this launcher only decides which package opens it.
 * The authorize URL (containing `state`/`code_challenge`) is never logged.
 */
internal object OAuthBrowserLauncher {

    /**
     * Browsers known to implement the Custom Tabs service. Order matters: Microsoft Edge is
     * preferred because it reliably hands custom-scheme redirects back to the app.
     */
    val TRUSTED_CUSTOM_TABS_BROWSERS: List<String> = listOf(
        "com.microsoft.emmx",
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "org.mozilla.firefox",
        "com.brave.browser",
        "com.sec.android.app.sbrowser",
        "com.opera.browser"
    )

    /**
     * OEM browsers used ONLY for display labels and the manual "换一个浏览器" flow. They are never
     * promoted above [TRUSTED_CUSTOM_TABS_BROWSERS].
     * `com.vivo.browser` is vivo's current browser package; `com.bbk.browser` is the legacy name
     * (not confirmed on device - harmless when absent).
     */
    val OEM_KNOWN_BROWSERS: Map<String, Int> = linkedMapOf(
        "com.vivo.browser" to R.string.viewmodel_oauth_browser_vivo,
        "com.bbk.browser" to R.string.viewmodel_oauth_browser_vivo_legacy
    )

    private const val CUSTOM_TABS_SERVICE_ACTION = "android.support.customtabs.action.CustomTabsService"
    private const val BROWSER_PROBE_URL = "https://login.microsoftonline.com/"
    @StringRes
    private val CHOOSER_TITLE = R.string.viewmodel_oauth_chooser_title

    data class AuthorizeBrowser(val packageName: String, val asCustomTab: Boolean)

    sealed interface LaunchResult {
        data class Launched(val packageName: String, val label: String) : LaunchResult
        data object NoBrowser : LaunchResult
    }

    /**
     * Pure ranking rule (JVM-testable):
     * 1. First installed trusted Custom Tabs browser (list order, Edge first).
     * 2. Otherwise the system default browser: Custom Tab when it supports the service, plain
     *    `ACTION_VIEW` when it does not.
     * 3. null when no default browser can be resolved.
     */
    fun rankAuthorizeBrowsers(
        defaultBrowserPackage: String?,
        supportsCustomTabs: (String) -> Boolean
    ): AuthorizeBrowser? {
        TRUSTED_CUSTOM_TABS_BROWSERS
            .firstOrNull { supportsCustomTabs(it) }
            ?.let { return AuthorizeBrowser(it, asCustomTab = true) }
        val default = defaultBrowserPackage?.takeIf { it.isNotBlank() } ?: return null
        return AuthorizeBrowser(default, asCustomTab = supportsCustomTabs(default))
    }

    /**
     * Launches [authIntent] in the chosen browser. [useChooser] shows the system browser chooser
     * instead (used by the "换一个浏览器重新登录" action).
     */
    fun launch(context: Context, authIntent: Intent, useChooser: Boolean): LaunchResult {
        val authUri = authIntent.data ?: return LaunchResult.NoBrowser
        if (useChooser) {
            val launched = runCatching {
                val chooserTarget = Intent(Intent.ACTION_VIEW, authUri)
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                context.startActivity(Intent.createChooser(chooserTarget, context.getString(CHOOSER_TITLE)))
            }.isSuccess
            return if (launched) LaunchResult.Launched("", "") else LaunchResult.NoBrowser
        }

        val packageManager = context.packageManager
        val defaultBrowser = runCatching {
            packageManager.resolveActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(BROWSER_PROBE_URL)),
                PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
        }.getOrNull()

        val choice = rankAuthorizeBrowsers(defaultBrowser) { packageName ->
            supportsCustomTabs(packageManager, packageName)
        } ?: return LaunchResult.NoBrowser

        val launchedWithChoice = runCatching {
            authIntent.setPackage(choice.packageName)
            context.startActivity(authIntent)
        }.isSuccess
        if (launchedWithChoice) {
            return LaunchResult.Launched(
                packageName = choice.packageName,
                label = browserLabel(context, choice.packageName)
            )
        }

        // Explicit package was rejected (e.g. OEM component disabled): retry implicitly.
        runCatching { authIntent.setPackage(null) }
        return runCatching { context.startActivity(authIntent) }
            .map {
                LaunchResult.Launched(
                    packageName = choice.packageName,
                    label = browserLabel(context, choice.packageName)
                )
            }
            .getOrElse { LaunchResult.NoBrowser }
    }

    /** Best-effort display name for diagnostics; falls back to a known OEM name or the package. */
    fun browserLabel(context: Context, packageName: String): String {
        if (packageName.isBlank()) return ""
        val resolved = runCatching {
            val packageManager = context.packageManager
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrNull()
        return resolved?.takeIf { it.isNotBlank() }
            ?: OEM_KNOWN_BROWSERS[packageName]?.let { context.getString(it) }
            ?: packageName
    }

    /** Same probe as `CustomTabsClient.getPackageName`, without depending on the default list. */
    private fun supportsCustomTabs(packageManager: PackageManager, packageName: String): Boolean =
        runCatching {
            packageManager.resolveService(
                Intent(CUSTOM_TABS_SERVICE_ACTION).setPackage(packageName),
                0
            ) != null
        }.getOrDefault(false)
}
