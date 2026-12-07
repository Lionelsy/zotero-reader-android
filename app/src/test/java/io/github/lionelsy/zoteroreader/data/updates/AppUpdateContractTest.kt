package io.github.lionelsy.zoteroreader.data.updates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The update check stays a check.
 *
 * `AppUpdateCheckerTest` and `GitHubClientGuardTest` run the checker. These assertions read the
 * sources instead, for what a unit test of the checker cannot see: that nothing but the Settings
 * button can start a check (no effect, receiver, service or startup path), that the manifest
 * gained no install permission and no code downloads or installs an APK, that startup never
 * builds the update service or its GitHub client (both are lazy: opening the Settings screen
 * builds them, and nothing is requested before the button is tapped), and that the privacy
 * policy and its packaged copy both describe the endpoint.
 *
 * `docs/decisions.md` records the manual, read-only update check; this is the code that keeps it.
 */
class AppUpdateContractTest {

    private val mainJava: File =
        file("src/main/java/io/github/lionelsy/zoteroreader", "app/src/main/java/io/github/lionelsy/zoteroreader")

    private val sources: List<Pair<String, String>> = mainJava.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .map { it.relativeTo(mainJava).invariantSeparatorsPath to it.readText() }
        .toList()

    private fun source(relative: String): String =
        sources.single { it.first == relative }.second

    private fun file(vararg candidates: String): File =
        candidates.map(::File).firstOrNull { it.exists() }
            ?: throw AssertionError("none of ${candidates.toList()} exists from ${File(".").absolutePath}")

    @Test
    fun onlyTheSettingsButtonCanStartACheck() {
        val callers = sources.filter { (_, text) -> ".checkForUpdate()" in text }.map { it.first }
        assertEquals("exactly one place asks the service, and it is the ViewModel's action", listOf("ui/MainViewModel.kt"), callers)

        val viewModel = source("ui/MainViewModel.kt")
        val functionStart = viewModel.indexOf("fun checkForUpdates()")
        assertTrue("MainViewModel.checkForUpdates() is missing", functionStart >= 0)
        val functionEnd = viewModel.indexOf("\n    fun ", functionStart + 1)
        assertTrue(
            "the request must live inside checkForUpdates(), not next to it",
            viewModel.substring(functionStart, functionEnd).contains(".checkForUpdate()")
        )

        // The screen receives the action and hands it to one button; it never calls it.
        val settings = source("ui/settings/SettingsScreen.kt")
        assertTrue(settings.contains("onCheck = onCheckForUpdates"))
        assertTrue(settings.contains("if (onCheckForUpdates != null)"))
        val card = source("ui/settings/AppUpdateCard.kt")
        assertTrue(card.contains("onClick = onCheck"))
        val host = source("ui/MainScreen.kt")
        assertTrue(host.contains("onCheckForUpdates = viewModel::checkForUpdates"))

        // No source invokes either name: the only occurrence of `checkForUpdates()` is its own
        // declaration, which the look-behind skips.
        sources.forEach { (path, text) ->
            assertFalse("$path invokes the action on its own", Regex("""onCheckForUpdates\s*\(""").containsMatchIn(text))
            assertFalse(
                "$path invokes the action on its own",
                Regex("""(?<!fun )\bcheckForUpdates\s*\(\s*\)""").containsMatchIn(text)
            )
        }
    }

    @Test
    fun nothingRunsOnASchedule_onStartup_orOnALifecycleEvent() {
        val updateSources = sources.filter { (path, _) ->
            path.startsWith("data/updates/") || path == "ui/settings/AppUpdateCard.kt"
        }.map { it.first to it.second } + ("domain/AppVersion.kt" to source("domain/AppVersion.kt"))
        updateSources.forEach { (path, text) ->
            listOf(
                "LaunchedEffect", "DisposableEffect", "LifecycleEventObserver", "onResume", "onStart",
                "WorkManager", "AlarmManager", "JobScheduler", "BroadcastReceiver", "registerReceiver",
                "startService", "startForegroundService", "SharedPreferences", "AppPreferences", "getSharedPreferences"
            ).forEach { forbidden ->
                assertFalse("$path must not use $forbidden: the check has no trigger but a tap and keeps no state", forbidden in text)
            }
        }
        // The service is declared once, wired once and used from one place only.
        assertEquals(
            setOf("domain/Contracts.kt", "ZoteroOdApp.kt", "ui/MainViewModel.kt"),
            sources.filter { "appUpdates" in it.second }.map { it.first }.toSet()
        )
        assertEquals(
            1,
            Regex("""\bappUpdates\.checkForUpdate\(\)""").findAll(source("ui/MainViewModel.kt")).count()
        )
    }

    @Test
    fun theServiceAndItsClientAreLazy_andStartupNeverBuildsThem() {
        // The Settings screen reads the releases page URL to enable its second button, so opening
        // Settings is what first builds the service and its client. No request leaves before a tap;
        // that part is pinned by onlyTheSettingsButtonCanStartACheck.
        val app = source("ZoteroOdApp.kt")
        val warmupStart = app.indexOf("private fun warmUpCriticalDependencies()")
        val warmupEnd = app.indexOf("private val baseOkHttpClient")
        assertTrue(warmupStart in 0 until warmupEnd)
        val warmup = app.substring(warmupStart, warmupEnd)
        assertFalse("startup must not touch the update service", "appUpdates" in warmup)
        assertFalse("startup must not build the GitHub client", "githubOkHttpClient" in warmup)

        assertTrue(app.contains("override val appUpdates: AppUpdateService by lazy"))
        assertTrue(app.contains("currentVersion = { BuildConfig.VERSION_NAME }"))
        val githubClientStart = app.indexOf("private val githubOkHttpClient")
        val githubClient = app.substring(githubClientStart, app.indexOf("override val database", githubClientStart))
        assertTrue(githubClient.contains(".followRedirects(false)"))
        assertTrue(githubClient.contains(".retryOnConnectionFailure(false)"))
    }

    @Test
    fun theManifestGainedNoPermission_andNothingDownloadsOrInstallsAnApk() {
        val manifest = file("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").readText()
        val permissions = Regex("""uses-permission[^>]*android:name="([^"]+)"""")
            .findAll(manifest).map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf(
                "android.permission.INTERNET",
                "android.permission.FOREGROUND_SERVICE",
                "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
                "android.permission.POST_NOTIFICATIONS"
            ),
            permissions
        )

        sources.forEach { (path, text) ->
            listOf(
                "PackageInstaller", "ACTION_INSTALL_PACKAGE", "canRequestPackageInstalls",
                "vnd.android.package-archive", "REQUEST_INSTALL_PACKAGES", "QUERY_ALL_PACKAGES", "DownloadManager"
            ).forEach { forbidden ->
                assertFalse("$path must not contain $forbidden: the update check is read-only, the browser downloads and the system installs", forbidden in text)
            }
        }
        // The update client attaches no credential of any kind; it only ever removes them.
        sources.filter { it.first.startsWith("data/updates/") }.forEach { (path, text) ->
            listOf(
                ".apk", "@POST", "@PUT", "@PATCH", "@DELETE", "@HTTP", "addHeader(",
                "header(\"Authorization", "header(\"Cookie", "Bearer ", "Zotero-API-Key", "apikey"
            ).forEach { forbidden ->
                assertFalse("$path must not contain $forbidden", forbidden in text)
            }
        }
    }

    @Test
    fun thePrivacyPolicyDescribesTheEndpoint_inTheSourceAndInThePackagedCopy() {
        val privacy = file("../PRIVACY.md", "PRIVACY.md").readText()
        val packaged = file("src/main/assets/privacy_policy.txt", "app/src/main/assets/privacy_policy.txt").readText()

        listOf("api.github.com", "检查更新", "不会自动检查更新", "6.6 检查更新").forEach { expected ->
            assertTrue("PRIVACY.md must mention $expected", expected in privacy)
            assertTrue("the packaged copy must mention $expected", expected in packaged)
        }

        // The copy is the Markdown with its heading markers removed (and the one inline code span
        // it never had); nothing else is edited by hand, so the two cannot drift apart unnoticed.
        val rendered = privacy.split("\n").joinToString("\n") { line ->
            line.replace(Regex("^#{1,6} "), "").replace("`.zoterood`", ".zoterood")
        }
        assertEquals("app/src/main/assets/privacy_policy.txt is not PRIVACY.md rendered to plain text", rendered, packaged)
    }
}
