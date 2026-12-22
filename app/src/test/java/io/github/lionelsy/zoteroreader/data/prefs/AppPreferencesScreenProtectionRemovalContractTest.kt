package io.github.lionelsy.zoteroreader.data.prefs

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wiring guard for the removed screen-capture protection feature.
 *
 * The window flag can only be observed on a real device; this source scan guards the wiring that
 * the app no longer sets the window-level screen-capture flag and that Settings exposes no entry
 * for it. The on-device counterpart is MainActivityThemeWiringInstrumentedTest.
 */
class AppPreferencesScreenProtectionRemovalContractTest {

    private val mainRoot: File = file("src/main", "app/src/main")

    private val scannedFiles: List<Pair<String, List<String>>> =
        mainRoot.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }
            .map { it.relativeTo(mainRoot).invariantSeparatorsPath to it.readLines() }
            .toList()

    private fun file(vararg candidates: String): File =
        candidates.map(::File).firstOrNull { it.exists() }
            ?: throw AssertionError(
                "none of ${candidates.toList()} exists from ${File(".").absolutePath}"
            )

    @Test
    fun mainSourcesAndResourcesContainNoRemovedProtectionWiring() {
        val paths = scannedFiles.map { it.first }
        assertTrue("the scanner must find app/src/main files", scannedFiles.size > 1)
        listOf("SettingsScreen.kt", "AppPreferences.kt", "ConfigBackup.kt").forEach { name ->
            assertTrue("scanner must include $name", paths.any { it.endsWith("/$name") })
        }
        listOf(
            "res/values/strings_settings.xml",
            "res/values-en/strings_settings.xml"
        ).forEach { suffix ->
            assertTrue("scanner must include $suffix", paths.any { it.endsWith(suffix) })
        }

        val forbidden = listOf(
            "FLAG_" + "SECURE",
            "secure" + "Screen",
            "Secure" + "Screen",
            "settings_pref_secure_" + "screen",
            "settings_posture_secure_" + "screen"
        )
        val oldField = "screen" + "Protection"
        val oldKey = "screen_protection_" + "enabled"

        scannedFiles.forEach { (path, lines) ->
            lines.forEachIndexed { index, line ->
                val where = "$path:${index + 1}"
                forbidden.forEach { token ->
                    assertFalse("$where: removed feature wiring remains", line.contains(token))
                }
                if (line.contains(oldField)) {
                    val allowedComment = path.endsWith("/data/backup/ConfigBackup.kt") &&
                        isCommentLine(line)
                    assertTrue(
                        "$where: removed backup field may only remain in ConfigBackup.kt comments",
                        allowedComment
                    )
                }
                if (line.contains(oldKey)) {
                    val allowedDeclaration = path.endsWith("/data/prefs/AppPreferences.kt") &&
                        line.contains("LEGACY_KEY_SCREEN_PROTECTION_ENABLED")
                    assertTrue(
                        "$where: removed preference key may only remain in the AppPreferences.kt constant",
                        allowedDeclaration
                    )
                }
            }
        }
    }

    private fun isCommentLine(line: String): Boolean {
        val trimmed = line.trimStart()
        return trimmed.startsWith("*") ||
            trimmed.startsWith("/**") ||
            trimmed.startsWith("/*") ||
            trimmed.startsWith("//")
    }
}
