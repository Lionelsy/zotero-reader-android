package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The recent non-fatal diagnostics under Settings' tech-details disclosure and the diagnostics
 * text the user can copy out. Entries are sanitized again before display/export, every synthetic
 * credential, email, URI and path is removed, and the exported report stays within the recorder's
 * 16 KB report cap in both languages.
 */
class SettingsDiagnosticsTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    private val fakeZoteroKey = "SYNTHETIC_ZOTERO_KEY_98765"
    private val fakeBearer = "SYNTHETIC_BEARER_TOKEN_12345"
    private val fakeEmail = "synthetic.user@example.org"
    private val fakeContentUri =
        "content://com.android.externalstorage.documents/document/primary%3AZotero%2Fprivate.pdf"
    private val fakeStoragePath = "/storage/emulated/0/Zotero/synthetic_private.pdf"
    private val fakeOneDrivePath = "OneDrive/Zotero/storage/SYNTHKEY42/synthetic_cloud.pdf"

    @Test
    fun nonFatalSummaryUsesLocalizedCountAndEmptyWording() {
        assertEquals(
            chinese[R.string.settings_diagnostics_non_fatal_empty],
            SettingsDiagnosticsCopy.nonFatalSummary(emptyList(), chinese)
        )
        assertEquals("暂无记录", SettingsDiagnosticsCopy.nonFatalSummary(emptyList(), chinese))
        assertEquals("None recorded", SettingsDiagnosticsCopy.nonFatalSummary(emptyList(), english))

        assertEquals(
            "已记录 2 条",
            SettingsDiagnosticsCopy.nonFatalSummary(listOf("first", "second"), chinese)
        )
        assertEquals(
            "2 recorded",
            SettingsDiagnosticsCopy.nonFatalSummary(listOf("first", "second"), english)
        )
    }

    @Test
    fun displayEntriesRedactsCredentialsEmailsUrisAndPathsAndDropsBlankLines() {
        val rawEntries = listOf(
            "2026-12-16T10:00:00Z [warmup_prefs] java.lang.IllegalStateException: " +
                "Authorization: Bearer $fakeBearer for $fakeEmail",
            "2026-12-16T10:00:01Z [warmup_prefs] java.lang.RuntimeException: " +
                "read $fakeContentUri from $fakeStoragePath",
            "2026-12-16T10:00:02Z [keystore_init_retry] java.lang.IllegalStateException: " +
                "copy $fakeOneDrivePath",
            "2026-12-16T10:00:03Z [keystore_init_retry] java.lang.IllegalStateException: " +
                "existing Authorization: [REDACTED] Bearer [REDACTED] email [REDACTED_EMAIL] " +
                "path [REDACTED_PATH] api_key=[REDACTED]",
            "   ",
            ""
        )

        val displayed = SettingsDiagnosticsCopy.displayEntries(rawEntries)

        assertEquals(4, displayed.size)
        assertTrue("blank entries must be dropped", displayed.all { it.isNotBlank() })
        val joined = displayed.joinToString("\n")
        assertTrue(joined.contains("[REDACTED]"))
        assertTrue(joined.contains("[REDACTED_EMAIL]"))
        assertTrue(joined.contains("[REDACTED_PATH]"))
        assertTrue(joined.contains("warmup_prefs"))
        assertTrue(joined.contains("keystore_init_retry"))
        assertFalse("bearer token must be redacted", joined.contains(fakeBearer))
        assertFalse("email must be redacted", joined.contains(fakeEmail))
        assertFalse("content URI must be redacted", joined.contains(fakeContentUri))
        assertFalse("storage path must be redacted", joined.contains(fakeStoragePath))
        assertFalse("OneDrive storage path must be redacted", joined.contains(fakeOneDrivePath))
        assertFalse("OneDrive key path segment must be redacted", joined.contains("SYNTHKEY42"))
        assertFalse("OneDrive filename must be redacted", joined.contains("synthetic_cloud.pdf"))
        assertFalse("storage filename must be redacted", joined.contains("synthetic_private.pdf"))
        assertFalse(
            "redaction placeholders must not be wrapped again",
            joined.contains("[[REDACTED")
        )
        assertFalse(
            "redaction placeholders must not be wrapped again",
            joined.contains("[REDACTED]]")
        )
    }

    @Test
    fun exportTextIncludesSanitizedNonFatalsAndLastCrashWithLocalizedTitles() {
        val entries = listOf(
            "2026-12-16T10:00:00Z [keystore_init_retry] java.lang.IllegalStateException: " +
                "Zotero-API-Key: $fakeZoteroKey",
            "2026-12-16T10:00:01Z [warmup_prefs] java.lang.RuntimeException: " +
                "Authorization: Bearer $fakeBearer from $fakeEmail",
            "2026-12-16T10:00:02Z [warmup_prefs] java.lang.IllegalStateException: " +
                "read $fakeContentUri from $fakeStoragePath",
            "2026-12-16T10:00:03Z [keystore_init_retry] java.lang.IllegalStateException: " +
                "copy $fakeOneDrivePath",
            "2026-12-16T10:00:04Z [keystore_init_retry] java.lang.IllegalStateException: " +
                "existing Authorization: [REDACTED] Bearer [REDACTED] email [REDACTED_EMAIL] " +
                "path [REDACTED_PATH] api_key=[REDACTED]"
        )
        val lastCrash = listOf(
            "Crash report",
            "Thread: main",
            "java.lang.IllegalStateException: crash Authorization: Bearer $fakeBearer",
            "java.io.IOException: email $fakeEmail file $fakeStoragePath",
            "api_key=$fakeZoteroKey uri $fakeContentUri",
            "OneDrive $fakeOneDrivePath",
            "at io.example.synthetic.Diagnostics.run(Diagnostics.kt:42)",
            "Caused by: java.lang.IllegalStateException: boom"
        ).joinToString("\n")

        listOf(
            chinese to listOf(
                chinese[R.string.settings_diagnostics_non_fatal_title],
                chinese[R.string.settings_diagnostics_last_crash_title]
            ),
            english to listOf(
                english[R.string.settings_diagnostics_non_fatal_title],
                english[R.string.settings_diagnostics_last_crash_title]
            )
        ).forEach { (strings, titles) ->
            val exported = SettingsDiagnosticsCopy.exportText(entries, lastCrash, strings)

            assertTrue("export must not be empty", exported.isNotBlank())
            titles.forEach { title ->
                assertTrue(
                    "export must contain localized title \"$title\":\n$exported",
                    exported.contains(title)
                )
            }
            assertTrue(exported.contains("[keystore_init_retry]"))
            assertTrue(exported.contains("[warmup_prefs]"))
            assertTrue(exported.contains("java.lang.IllegalStateException"))
            assertTrue(exported.contains("java.lang.RuntimeException"))
            assertTrue(exported.contains("io.example.synthetic.Diagnostics.run"))

            listOf(
                fakeZoteroKey,
                fakeBearer,
                fakeEmail,
                fakeContentUri,
                fakeStoragePath,
                fakeOneDrivePath,
                "SYNTHKEY42",
                "synthetic_cloud.pdf",
                "synthetic_private.pdf"
            ).forEach { secret ->
                assertFalse(
                    "export must not contain synthetic secret: $secret\n$exported",
                    exported.contains(secret)
                )
            }
            assertFalse(
                "redaction placeholders must not be wrapped again",
                exported.contains("[[REDACTED")
            )
            assertFalse(
                "redaction placeholders must not be wrapped again",
                exported.contains("[REDACTED]]")
            )
        }
    }

    @Test
    fun displayAndExportStripRegisteredBareCredentialsFromNonFatalsAndLastCrash() {
        val bareKey = "SETTINGS_BARE_ZOTERO_KEY_13579"
        val bareAccess = "SETTINGS_BARE_ACCESS_TOKEN_24680"
        val barePkce = "SETTINGS_BARE_PKCE_11223"
        try {
            SafeCrashRecorder.setExtraSecretsProvider { listOf(bareKey, bareAccess, barePkce) }

            val rawEntries = listOf(
                "2026-12-16T10:00:00Z [keystore_init_first] java.lang.IllegalStateException: " +
                    "encrypted store failed with $bareKey",
                "2026-12-16T10:00:01Z [warmup_prefs] java.lang.IllegalStateException: " +
                    "token $bareAccess state $barePkce"
            )
            val displayed = SettingsDiagnosticsCopy.displayEntries(rawEntries)
            assertEquals(2, displayed.size)
            val joined = displayed.joinToString("\n")
            listOf(bareKey, bareAccess, barePkce).forEach { secret ->
                assertFalse("display must redact bare credential $secret\n$joined", joined.contains(secret))
            }
            assertTrue(joined.contains("[REDACTED]"))
            assertTrue(joined.contains("[keystore_init_first]"))
            assertTrue(joined.contains("[warmup_prefs]"))

            val lastCrash = "Crash report\njava.lang.IllegalStateException: crash with " +
                "$bareKey and $bareAccess"
            val exported = SettingsDiagnosticsCopy.exportText(rawEntries, lastCrash, chinese)
            listOf(bareKey, bareAccess, barePkce).forEach { secret ->
                assertFalse("export must redact bare credential $secret\n$exported", exported.contains(secret))
            }
            assertTrue(exported.contains("java.lang.IllegalStateException"))
            assertTrue(exported.contains(chinese[R.string.settings_diagnostics_last_crash_title]))

            val crashDisplay = SettingsDiagnosticsCopy.crashReportForDisplay(lastCrash)
            assertTrue(crashDisplay != null)
            assertFalse(crashDisplay!!.contains(bareKey))
            assertFalse(crashDisplay.contains(bareAccess))
            assertNull(SettingsDiagnosticsCopy.crashReportForDisplay("  \n\t "))
        } finally {
            SafeCrashRecorder.setExtraSecretsProvider(null)
        }
    }

    @Test
    fun exportTextReturnsEmptyStringForEmptyOrBlankInputs() {
        assertEquals("", SettingsDiagnosticsCopy.exportText(emptyList(), null, chinese))
        assertEquals("", SettingsDiagnosticsCopy.exportText(emptyList(), "   \n\t ", chinese))
        assertEquals("", SettingsDiagnosticsCopy.exportText(listOf("", "   "), null, english))
        assertEquals("", SettingsDiagnosticsCopy.exportText(listOf(" ", ""), "\n", english))
    }

    @Test
    fun exportTextCapsLargeMultilineInputAtReportLimitWithoutReplacementCharacters() {
        val repeated = "诊断信息甲乙丙丁🙂".repeat(30)
        val hugeEntry = buildString {
            repeat(140) { index ->
                append("2026-12-16T10:00:00Z [warmup_prefs] java.lang.RuntimeException: ")
                append("line-$index $repeated")
                append('\n')
            }
        }
        val hugeCrash = buildString {
            repeat(140) { index ->
                append("Caused by: java.io.IOException: crash-line-$index ")
                append(repeated)
                append('\n')
            }
        }

        val exported = SettingsDiagnosticsCopy.exportText(listOf(hugeEntry), hugeCrash, chinese)

        assertTrue("a large input must still export a non-empty report", exported.isNotBlank())
        assertTrue(exported.contains(chinese[R.string.settings_diagnostics_non_fatal_title]))
        assertTrue(
            "export must stay within the 16 KB report cap",
            exported.toByteArray(Charsets.UTF_8).size <= SafeCrashRecorder.MAX_REPORT_BYTES
        )
        assertFalse(
            "UTF-8 truncation must not split a codepoint into a replacement character",
            exported.contains('\uFFFD')
        )
    }
}
