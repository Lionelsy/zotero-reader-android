package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.util.CrashSanitizer
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Red tests for P2-24 (settings diagnostics batch sanitization).
 *
 * They reference the frozen design's new APIs: [SafeCrashRecorder.extraSecretsForDisplay],
 * [SafeCrashRecorder.sanitizeForDisplay] with explicit secrets, [SafeCrashRecorder.sanitizeForDisplayBatch],
 * [SettingsDiagnosticsCopy.prepare], [PreparedDiagnostics] and
 * [SettingsDiagnosticsCopy.exportTextFromSanitized]. On the base commit the file therefore fails
 * to compile (compile-red only); after the fix every test must compile and pass.
 *
 * The synthetic sentinels deliberately avoid being substrings of the redaction placeholders or
 * of the static section titles, so the byte-for-byte comparisons are exact.
 */
class SettingsDiagnosticsPrepareTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    private val bareKey = "SYNTHETIC_BARE_ZOTERO_KEY_A1B2"
    private val bareAccess = "SYNTHETIC_BARE_ACCESS_TOKEN_C3D4"
    private val barePkce = "SYNTHETIC_BARE_PKCE_VERIFIER_E5F6"
    private val bareSentinels = listOf(bareKey, bareAccess, barePkce)

    private val genericBearer = "SYNTHETICBEARERTOKEN12345"
    private val genericEmail = "synthetic.user@example.org"
    private val genericPath = "/storage/emulated/0/Zotero/synthetic_private.pdf"
    private val genericContentUri =
        "content://com.android.externalstorage.documents/document/primary%3AZotero%2Fprivate.pdf"
    private val genericOneDrivePath = "OneDrive/Zotero/storage/SYNTHKEY42/synthetic_cloud.pdf"

    private var providerCalls = 0

    private data class CorpusCase(
        val name: String,
        val strings: AppStrings,
        val entries: List<String>,
        val crash: String?,
        val secrets: List<String>
    )

    @Before
    fun setUp() {
        providerCalls = 0
        SafeCrashRecorder.setExtraSecretsProvider(null)
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @After
    fun tearDown() {
        SafeCrashRecorder.setExtraSecretsProvider(null)
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    private fun installCountingProvider(secrets: List<String>) {
        SafeCrashRecorder.setExtraSecretsProvider {
            providerCalls++
            secrets
        }
    }

    // ---------------------------------------------------------------------------------------
    // Independent baseline oracle: pure formula that does not reuse any rewritten API.
    // ---------------------------------------------------------------------------------------

    private fun oracleDisplay(entries: List<String>, secrets: Collection<String>): List<String> =
        entries.map { raw -> CrashSanitizer.sanitize(raw, secrets) }.filter { it.isNotBlank() }

    private fun oracleCrash(crash: String?, secrets: Collection<String>): String? =
        crash?.let { raw -> CrashSanitizer.sanitize(raw, secrets) }?.takeIf { it.isNotBlank() }

    private fun oracleCompose(nonFatals: List<String>, crash: String?, strings: AppStrings): String =
        buildList {
            if (nonFatals.isNotEmpty()) {
                add(
                    strings[R.string.settings_diagnostics_non_fatal_title] +
                        "\n" + nonFatals.joinToString("\n")
                )
            }
            if (crash != null) {
                add(
                    strings[R.string.settings_diagnostics_last_crash_title] +
                        "\n" + crash
                )
            }
        }.joinToString("\n\n")

    private fun oracleExport(
        entries: List<String>,
        crash: String?,
        strings: AppStrings,
        secrets: Collection<String>
    ): String {
        val display = oracleDisplay(entries, secrets)
        val crashOut = oracleCrash(crash, secrets)
        if (display.isEmpty() && crashOut == null) return ""
        return CrashSanitizer.truncateUtf8(
            CrashSanitizer.sanitize(oracleCompose(display, crashOut, strings), secrets),
            SafeCrashRecorder.MAX_REPORT_BYTES
        )
    }

    // ---------------------------------------------------------------------------------------
    // P24-1 .. P24-7
    // ---------------------------------------------------------------------------------------

    @Test
    fun displayEntriesResolvesRegisteredSecretsOnceForAllEntries() {
        installCountingProvider(bareSentinels)
        val entries = listOf(
            "2026-12-16T10:00:00Z [keystore_init_first] java.lang.IllegalStateException: " +
                "store failed with $bareKey",
            "2026-12-16T10:00:01Z [warmup_prefs] java.lang.RuntimeException: " +
                "token $bareAccess for $genericEmail",
            "2026-12-16T10:00:02Z [warmup_prefs] java.lang.IllegalStateException: " +
                "read $genericContentUri from $genericPath",
            "2026-12-16T10:00:03Z [keystore_init_retry] java.lang.IllegalStateException: " +
                "copy $barePkce to $genericOneDrivePath"
        )

        val displayed = SettingsDiagnosticsCopy.displayEntries(entries)
        assertEquals("one secrets snapshot must serve all entries", 1, providerCalls)
        assertEquals(4, displayed.size)
        val joined = displayed.joinToString("\n")
        bareSentinels.forEach { secret ->
            assertFalse("display must redact $secret\n$joined", joined.contains(secret))
        }
        listOf(genericBearer, genericEmail, genericPath, genericContentUri, genericOneDrivePath).forEach { secret ->
            assertFalse("display must redact $secret\n$joined", joined.contains(secret))
        }
        assertTrue(joined.contains("[REDACTED]"))
        assertTrue(joined.contains("[keystore_init_first]"))
        assertTrue(joined.contains("[warmup_prefs]"))
        assertTrue(joined.contains("[keystore_init_retry]"))
        assertFalse("redaction placeholders must not be wrapped again", joined.contains("[[REDACTED"))
        assertFalse("redaction placeholders must not be wrapped again", joined.contains("[REDACTED]]"))

        providerCalls = 0
        val again = SettingsDiagnosticsCopy.displayEntries(entries)
        assertEquals("each bulk call resolves the provider once", 1, providerCalls)
        assertEquals(displayed, again)

        providerCalls = 0
        assertEquals(
            "an empty list needs no secrets at all",
            emptyList<String>(),
            SettingsDiagnosticsCopy.displayEntries(emptyList())
        )
        assertEquals(0, providerCalls)
    }

    @Test
    fun exportTextResolvesRegisteredSecretsOnceAcrossEntriesCrashAndFinalSanitize() {
        installCountingProvider(bareSentinels)
        val entries = listOf(
            "2026-12-16T10:00:00Z [keystore_init_retry] java.lang.IllegalStateException: " +
                "Zotero-API-Key: $bareKey",
            "2026-12-16T10:00:01Z [warmup_prefs] java.lang.RuntimeException: " +
                "Authorization: Bearer $genericBearer from $genericEmail",
            "2026-12-16T10:00:02Z [warmup_prefs] java.lang.IllegalStateException: " +
                "read $genericContentUri from $genericPath",
            "2026-12-16T10:00:03Z [keystore_init_retry] java.lang.IllegalStateException: " +
                "copy $genericOneDrivePath with $barePkce"
        )
        val crash = listOf(
            "Crash report",
            "Thread: main",
            "java.lang.IllegalStateException: crash Authorization: Bearer $genericBearer",
            "java.io.IOException: token $bareAccess email $genericEmail file $genericPath",
            "api_key=$bareKey uri $genericContentUri",
            "at io.example.synthetic.Diagnostics.run(Diagnostics.kt:42)"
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
            providerCalls = 0
            val exported = SettingsDiagnosticsCopy.exportText(entries, crash, strings)
            assertEquals(
                "entries, crash and the final pass must share one secrets snapshot",
                1,
                providerCalls
            )
            titles.forEach { title ->
                assertTrue("export must contain title \"$title\":\n$exported", exported.contains(title))
            }
            bareSentinels.forEach { secret ->
                assertFalse("export must not contain $secret\n$exported", exported.contains(secret))
            }
            listOf(genericBearer, genericEmail, genericPath, genericContentUri, genericOneDrivePath).forEach { secret ->
                assertFalse("export must not contain $secret\n$exported", exported.contains(secret))
            }
            assertTrue(exported.contains("[REDACTED]"))
            assertFalse("redaction placeholders must not be wrapped again", exported.contains("[[REDACTED"))
            assertFalse("redaction placeholders must not be wrapped again", exported.contains("[REDACTED]]"))
            assertTrue(exported.toByteArray(Charsets.UTF_8).size <= SafeCrashRecorder.MAX_REPORT_BYTES)
        }

        providerCalls = 0
        assertEquals("", SettingsDiagnosticsCopy.exportText(emptyList(), null, chinese))
        assertEquals("nothing to export must not resolve secrets", 0, providerCalls)
    }

    @Test
    fun crashRecorderExplicitSecretApisRedactWithoutProviderReentry() {
        installCountingProvider(bareSentinels)
        val secrets = SafeCrashRecorder.extraSecretsForDisplay()
        assertEquals("extraSecretsForDisplay resolves the provider exactly once", 1, providerCalls)
        assertTrue(secrets.containsAll(bareSentinels))

        providerCalls = 0
        val raw = "failure with $bareKey and $bareAccess Authorization: Bearer $genericBearer " +
            "email $genericEmail path $genericPath"
        val explicit = SafeCrashRecorder.sanitizeForDisplay(raw, secrets)
        assertEquals("the explicit sanitizer must not resolve the provider", 0, providerCalls)
        bareSentinels.forEach { secret -> assertFalse(explicit.contains(secret)) }
        listOf(genericBearer, genericEmail, genericPath).forEach { secret ->
            assertFalse(explicit.contains(secret))
        }
        assertTrue(explicit.contains("[REDACTED]"))

        val raw2 = "second failure $barePkce at $genericContentUri"
        val expectedSecond = SafeCrashRecorder.sanitizeForDisplay(raw2, secrets)
        val batch = SafeCrashRecorder.sanitizeForDisplayBatch(listOf(raw, raw2), secrets)
        assertEquals("the batch helper must not resolve the provider", 0, providerCalls)
        assertEquals(listOf(explicit, expectedSecond), batch)
        assertFalse(batch[1].contains(barePkce))
        assertFalse(batch[1].contains(genericContentUri))

        val single = SafeCrashRecorder.sanitizeForDisplay(raw)
        assertEquals("the legacy single-argument sanitizer still resolves the provider", 1, providerCalls)
        assertEquals(explicit, single)

        providerCalls = 0
        SafeCrashRecorder.setExtraSecretsProvider {
            providerCalls++
            throw IllegalStateException("keystore unavailable")
        }
        assertEquals(
            "a throwing provider degrades to an empty snapshot without throwing",
            emptyList<String>(),
            SafeCrashRecorder.extraSecretsForDisplay()
        )
        assertEquals(1, providerCalls)
    }

    @Test
    fun prepareMatchesIndependentLegacyOracleByteForByteAcrossCorpus() {
        val longLine = "2026-12-16T10:00:00Z [warmup_prefs] java.lang.RuntimeException: " +
            "diagnostic ".repeat(40)
        val placeholderEntry =
            "2026-12-16T10:00:03Z [keystore_init_retry] java.lang.IllegalStateException: " +
                "existing Authorization: [REDACTED] Bearer [REDACTED] email [REDACTED_EMAIL] " +
                "path [REDACTED_PATH] jwt [REDACTED_JWT] base64 [REDACTED_BASE64] api_key=[REDACTED]"
        val emojiEntry = "诊断信息🙂 " + "甲乙丙丁".repeat(12) + " token $bareAccess"
        val multilineEntry = "first line with $bareKey\nsecond line with $barePkce"
        val genericEntry = "2026-12-16T10:00:01Z [warmup_prefs] java.lang.IllegalStateException: " +
            "Authorization: Bearer $genericBearer for $genericEmail at $genericPath"
        val hugeEntry = buildString {
            val repeated = "诊断信息甲乙丙丁🙂".repeat(30)
            repeat(140) { index ->
                append("2026-12-16T10:00:00Z [warmup_prefs] java.lang.RuntimeException: ")
                append("line-$index $repeated")
                append('\n')
            }
        }
        val hugeCrash = buildString {
            val repeated = "诊断信息甲乙丙丁🙂".repeat(30)
            repeat(140) { index ->
                append("Caused by: java.io.IOException: crash-line-$index ")
                append(repeated)
                append('\n')
            }
        }
        val fiveEntries = listOf(
            "2026-12-16T10:00:00Z [keystore_init_retry] java.lang.IllegalStateException: " +
                "Zotero-API-Key: $bareKey",
            "2026-12-16T10:00:01Z [warmup_prefs] java.lang.RuntimeException: " +
                "token $bareAccess for $genericEmail",
            "2026-12-16T10:00:02Z [warmup_prefs] java.lang.IllegalStateException: " +
                "read $genericContentUri from $genericPath",
            "2026-12-16T10:00:03Z [keystore_init_retry] java.lang.IllegalStateException: " +
                "copy $genericOneDrivePath with $barePkce",
            "2026-12-16T10:00:04Z [warmup_prefs] java.lang.IllegalStateException: " +
                "Authorization: Bearer $genericBearer and $emojiEntry"
        )
        val multilineCrash = listOf(
            "Crash report",
            "Thread: main",
            "java.lang.IllegalStateException: crash Authorization: Bearer $genericBearer",
            "java.io.IOException: token $bareAccess email $genericEmail file $genericPath",
            "api_key=$bareKey uri $genericContentUri"
        ).joinToString("\n")

        val cases = listOf(
            CorpusCase("empty", chinese, emptyList(), null, bareSentinels),
            CorpusCase("blank", english, listOf("", "   ", "\n\t"), "  \n\t ", bareSentinels),
            CorpusCase(
                "multiline and bare credentials",
                chinese,
                listOf(multilineEntry, emojiEntry, genericEntry),
                multilineCrash,
                bareSentinels
            ),
            CorpusCase("already sanitized placeholders", chinese, listOf(placeholderEntry), null, bareSentinels),
            CorpusCase("overlong line", english, listOf(longLine), null, emptyList()),
            CorpusCase("five entries and crash", english, fiveEntries, multilineCrash, bareSentinels),
            CorpusCase("large multilingual input", chinese, listOf(hugeEntry), hugeCrash, emptyList()),
            CorpusCase("crash only", chinese, emptyList(), multilineCrash, bareSentinels)
        )

        cases.forEach { case ->
            providerCalls = 0
            installCountingProvider(case.secrets)
            val prepared = SettingsDiagnosticsCopy.prepare(case.entries, case.crash, case.strings, case.secrets)
            assertEquals("${case.name}: prepare must not resolve the provider", 0, providerCalls)
            val expectedDisplay = oracleDisplay(case.entries, case.secrets)
            val expectedCrash = oracleCrash(case.crash, case.secrets)
            val expectedExport = oracleExport(case.entries, case.crash, case.strings, case.secrets)
            assertEquals("${case.name}: displayEntries", expectedDisplay, prepared.displayEntries)
            assertEquals("${case.name}: crashReport", expectedCrash, prepared.crashReport)
            assertEquals("${case.name}: exportText", expectedExport, prepared.exportText)
            assertTrue(
                "${case.name}: export must stay within the 16 KiB cap",
                prepared.exportText.toByteArray(Charsets.UTF_8).size <= SafeCrashRecorder.MAX_REPORT_BYTES
            )
            assertFalse(
                "${case.name}: UTF-8 truncation must not split codepoints",
                prepared.exportText.contains('\uFFFD')
            )
            assertEquals(
                "${case.name}: exportTextFromSanitized must reproduce prepared.exportText",
                prepared.exportText,
                SettingsDiagnosticsCopy.exportTextFromSanitized(
                    prepared.displayEntries,
                    prepared.crashReport,
                    case.strings
                )
            )
            assertEquals("${case.name}: pure refresh must not resolve the provider", 0, providerCalls)
            if (case.secrets.isNotEmpty()) {
                val fieldsText = prepared.displayEntries.joinToString("\n") + "\n" +
                    prepared.crashReport.orEmpty() + "\n" + prepared.exportText + "\n" + prepared.toString()
                case.secrets.forEach { secret ->
                    assertFalse(
                        "${case.name}: prepared diagnostics must not contain $secret",
                        fieldsText.contains(secret)
                    )
                }
            }
        }
        SafeCrashRecorder.setExtraSecretsProvider(null)

        // Explicit boundary expectations from the frozen design.
        val r1 = "x".repeat(270) + "&secret=alice@example.com" + " " + "y".repeat(40)
        val r1Display = "x".repeat(270) + "&secret=[REDACTE" + "...[truncated]"
        val r1Export = chinese[R.string.settings_diagnostics_non_fatal_title] + "\n" +
            "x".repeat(270) + "&secret=[REDACTED]]"
        val r1Prepared = SettingsDiagnosticsCopy.prepare(listOf(r1), null, chinese, bareSentinels)
        assertEquals(listOf(r1Display), r1Prepared.displayEntries)
        assertEquals(r1Export, r1Prepared.exportText)
        assertEquals(
            r1Prepared.exportText,
            SettingsDiagnosticsCopy.exportTextFromSanitized(r1Prepared.displayEntries, null, chinese)
        )

        val jsonR = "j".repeat(264) + "{\"access_token\":\"abcdefghijklmnopqrst\"}" + " " + "k".repeat(40)
        val jsonDisplay = "j".repeat(264) + "{\"access_token\":\"[REDA" + "...[truncated]"
        val jsonExport = chinese[R.string.settings_diagnostics_non_fatal_title] + "\n" +
            "j".repeat(264) + "{\"access_token\":\"[REDACTED]\""
        val jsonPrepared = SettingsDiagnosticsCopy.prepare(listOf(jsonR), null, chinese, bareSentinels)
        assertEquals(listOf(jsonDisplay), jsonPrepared.displayEntries)
        assertEquals(jsonExport, jsonPrepared.exportText)
        assertEquals(
            jsonExport,
            SettingsDiagnosticsCopy.exportTextFromSanitized(jsonPrepared.displayEntries, null, chinese)
        )

        val headerR = "h".repeat(261) + " Authorization: Bearer tok-tok-tok" + "z".repeat(60)
        val headerDisplay = "h".repeat(261) + " Authorization: [REDACTED]"
        assertEquals(287, headerDisplay.length)
        val headerPrepared = SettingsDiagnosticsCopy.prepare(listOf(headerR), null, chinese, bareSentinels)
        assertEquals(listOf(headerDisplay), headerPrepared.displayEntries)
        assertEquals(
            chinese[R.string.settings_diagnostics_non_fatal_title] + "\n" + headerDisplay,
            headerPrepared.exportText
        )
        assertEquals(
            headerPrepared.exportText,
            SettingsDiagnosticsCopy.exportTextFromSanitized(headerPrepared.displayEntries, null, chinese)
        )

        val trailingR = "a".repeat(268) + "&secret=x " + "b".repeat(40)
        val trailingDisplay = "a".repeat(268) + "&secret=[REDACTED]" + "...[truncated]"
        assertEquals(300, trailingDisplay.length)
        val trailingPrepared = SettingsDiagnosticsCopy.prepare(listOf(trailingR), null, chinese, bareSentinels)
        assertEquals(listOf(trailingDisplay), trailingPrepared.displayEntries)
        assertEquals(
            chinese[R.string.settings_diagnostics_non_fatal_title] + "\n" + trailingDisplay,
            trailingPrepared.exportText
        )
        assertEquals(
            trailingPrepared.exportText,
            SettingsDiagnosticsCopy.exportTextFromSanitized(trailingPrepared.displayEntries, null, chinese)
        )

        val placeholderPrepared = SettingsDiagnosticsCopy.prepare(listOf(placeholderEntry), null, chinese, bareSentinels)
        assertEquals(listOf(placeholderEntry), placeholderPrepared.displayEntries)
        assertEquals(
            chinese[R.string.settings_diagnostics_non_fatal_title] + "\n" + placeholderEntry,
            placeholderPrepared.exportText
        )
    }

    @Test
    fun prepareResolvesSecretsOnceForFiveNonFatalsAndCrash() {
        installCountingProvider(bareSentinels)
        val secrets = SafeCrashRecorder.extraSecretsForDisplay()
        assertEquals("resolving the explicit snapshot calls the provider once", 1, providerCalls)
        assertTrue(secrets.containsAll(bareSentinels))

        val entries = listOf(
            "2026-12-16T10:00:00Z [a] java.lang.IllegalStateException: failed $bareKey",
            "2026-12-16T10:00:01Z [b] java.lang.IllegalStateException: token $bareAccess",
            "2026-12-16T10:00:02Z [c] java.lang.IllegalStateException: pkce $barePkce",
            "2026-12-16T10:00:03Z [d] java.lang.IllegalStateException: Bearer $genericBearer for $genericEmail",
            "2026-12-16T10:00:04Z [e] java.lang.IllegalStateException: file $genericPath"
        )
        val crash = "Crash report\njava.lang.IllegalStateException: crash $bareKey and $bareAccess"

        val prepared = SettingsDiagnosticsCopy.prepare(entries, crash, chinese, secrets)
        assertEquals("prepare must reuse the given snapshot without re-resolving", 1, providerCalls)
        assertEquals(5, prepared.displayEntries.size)
        assertNotNull(prepared.crashReport)
        assertTrue(prepared.exportText.isNotBlank())
        val fieldsText = prepared.displayEntries.joinToString("\n") + "\n" +
            prepared.crashReport.orEmpty() + "\n" + prepared.exportText + "\n" + prepared.toString()
        bareSentinels.forEach { secret ->
            assertFalse("prepared output must not contain $secret", fieldsText.contains(secret))
        }

        for (count in 0..5) {
            val subset = entries.take(count)
            val again = SettingsDiagnosticsCopy.prepare(subset, crash, chinese, secrets)
            assertEquals("prepare must not resolve the provider for $count entries", 1, providerCalls)
            assertEquals(count, again.displayEntries.size)
            assertNotNull(again.crashReport)
            assertTrue(again.exportText.isNotBlank())
        }
        assertEquals("repeated prepare calls never touch the provider again", 1, providerCalls)
    }

    @Test
    fun providerFailureDegradesToEmptySecretsAndGenericRedaction() {
        SafeCrashRecorder.setExtraSecretsProvider {
            providerCalls++
            throw RuntimeException("boom")
        }
        val emptySecrets = SafeCrashRecorder.extraSecretsForDisplay()
        assertEquals("the throwing provider is resolved once", 1, providerCalls)
        assertEquals(emptyList<String>(), emptySecrets)

        val genericEntries = listOf(
            "2026-12-16T10:00:00Z [warmup_prefs] java.lang.IllegalStateException: " +
                "Authorization: Bearer $genericBearer for $genericEmail",
            "2026-12-16T10:00:01Z [warmup_prefs] java.lang.IllegalStateException: " +
                "read $genericContentUri from $genericPath"
        )
        val genericCrash = "Crash report\njava.lang.IllegalStateException: " +
            "Bearer $genericBearer email $genericEmail file $genericPath"
        val degraded = SettingsDiagnosticsCopy.prepare(genericEntries, genericCrash, chinese, emptySecrets)
        assertEquals(2, degraded.displayEntries.size)
        assertNotNull(degraded.crashReport)
        assertTrue(degraded.exportText.isNotBlank())
        assertTrue(degraded.exportText.toByteArray(Charsets.UTF_8).size <= SafeCrashRecorder.MAX_REPORT_BYTES)
        val degradedText = degraded.displayEntries.joinToString("\n") + "\n" +
            degraded.crashReport + "\n" + degraded.exportText
        listOf(genericBearer, genericEmail, genericPath, genericContentUri).forEach { secret ->
            assertFalse(
                "generic redaction must still run without explicit secrets: $secret",
                degradedText.contains(secret)
            )
        }
        assertTrue(degradedText.contains("[REDACTED]"))

        // An empty snapshot (what a quiet secret read that filled defaults, or a re-entrant
        // provider call, yields) applies generic rules only: bare custom credentials are the
        // disclosed residual, so only generic redaction is required here.
        val quietEntry = "plain failure with $bareKey and Authorization: Bearer $genericBearer at $genericEmail"
        val quiet = SettingsDiagnosticsCopy.prepare(listOf(quietEntry), null, chinese, emptyList())
        assertEquals(1, quiet.displayEntries.size)
        listOf(genericBearer, genericEmail).forEach { secret ->
            assertFalse(
                "generic redaction must still apply on an empty snapshot: $secret",
                quiet.displayEntries.single().contains(secret)
            )
        }
        assertTrue(quiet.displayEntries.single().contains("[REDACTED]"))

        providerCalls = 0
        installCountingProvider(bareSentinels)
        val secrets = SafeCrashRecorder.extraSecretsForDisplay()
        assertEquals(1, providerCalls)
        val prepared = SettingsDiagnosticsCopy.prepare(
            listOf("failure with $bareKey and $bareAccess"),
            "Crash report\nfailure with $barePkce",
            chinese,
            secrets
        )
        val preparedText = prepared.displayEntries.joinToString("\n") + "\n" +
            prepared.crashReport.orEmpty() + "\n" + prepared.exportText
        bareSentinels.forEach { secret ->
            assertFalse("prepared fields must not contain $secret", preparedText.contains(secret))
            assertFalse("prepared.toString() must not contain $secret", prepared.toString().contains(secret))
        }
        assertTrue(prepared.exportText.contains("[REDACTED]"))

        val resultFields = PreparedDiagnostics::class.java.declaredFields
            .filterNot { it.isSynthetic || it.name == "\$stable" }
            .associate { it.name to it.type }
        assertEquals(
            "PreparedDiagnostics must carry only the three sanitized output fields",
            setOf("displayEntries", "crashReport", "exportText"),
            resultFields.keys
        )
        assertTrue(List::class.java.isAssignableFrom(resultFields.getValue("displayEntries")))
        assertEquals(String::class.java, resultFields.getValue("crashReport"))
        assertEquals(String::class.java, resultFields.getValue("exportText"))
    }

    @Test
    fun exportTextFromSanitizedAfterClearMatchesPrepareWithoutCrashAndZeroProviderCalls() {
        installCountingProvider(bareSentinels)
        val r1 = "x".repeat(270) + "&secret=alice@example.com" + " " + "y".repeat(40)
        val jsonR = "j".repeat(264) + "{\"access_token\":\"abcdefghijklmnopqrst\"}" + " " + "k".repeat(40)
        val headerR = "h".repeat(261) + " Authorization: Bearer tok-tok-tok" + "z".repeat(60)
        val trailingR = "a".repeat(268) + "&secret=x " + "b".repeat(40)
        val entries = listOf(
            "2026-12-16T10:00:00Z [keystore_init_retry] java.lang.IllegalStateException: " +
                "Zotero-API-Key: $bareKey",
            "2026-12-16T10:00:01Z [warmup_prefs] java.lang.RuntimeException: " +
                "token $bareAccess for $genericEmail",
            "2026-12-16T10:00:02Z [warmup_prefs] java.lang.IllegalStateException: " +
                "read $genericPath with $barePkce",
            "2026-12-16T10:00:03Z [keystore_init_retry] java.lang.IllegalStateException: " +
                "copy $genericOneDrivePath",
            "2026-12-16T10:00:04Z [warmup_prefs] java.lang.IllegalStateException: " +
                "Authorization: Bearer $genericBearer",
            r1,
            jsonR,
            headerR,
            trailingR
        )
        val crash = listOf(
            "Crash report",
            "Thread: main",
            "java.lang.IllegalStateException: crash Authorization: Bearer $genericBearer",
            "java.io.IOException: token $bareAccess email $genericEmail file $genericPath",
            "api_key=$bareKey"
        ).joinToString("\n")
        val secrets = SafeCrashRecorder.extraSecretsForDisplay()
        assertEquals(1, providerCalls)

        val prepared = SettingsDiagnosticsCopy.prepare(entries, crash, chinese, secrets)
        val prepareNoCrash = SettingsDiagnosticsCopy.prepare(entries, null, chinese, secrets)
        assertEquals("prepare must not resolve the provider", 1, providerCalls)
        assertTrue(prepared.exportText.contains(chinese[R.string.settings_diagnostics_last_crash_title]))
        assertTrue(prepared.exportText.contains("Crash report"))

        providerCalls = 0
        val afterClear = SettingsDiagnosticsCopy.exportTextFromSanitized(prepared.displayEntries, null, chinese)
        assertEquals("clearing the crash must not resolve secrets or decrypt anything", 0, providerCalls)
        assertEquals("cleared export must match preparing without a crash", prepareNoCrash.exportText, afterClear)
        assertEquals(
            "cleared export must match the independent oracle",
            oracleExport(entries, null, chinese, secrets),
            afterClear
        )
        assertTrue(afterClear.contains(chinese[R.string.settings_diagnostics_non_fatal_title]))
        assertFalse(
            "the cleared crash section must be gone",
            afterClear.contains(chinese[R.string.settings_diagnostics_last_crash_title])
        )
        assertFalse("the old crash content must be gone", afterClear.contains("Crash report"))

        val legacyAfterClear = SettingsDiagnosticsCopy.exportText(prepared.displayEntries, null, chinese)
        assertEquals("the legacy export chain resolves the provider once after the fix", 1, providerCalls)
        assertEquals("cleared export must match the legacy export chain", legacyAfterClear, afterClear)
        assertEquals("prepare(entries, null).exportText must match", prepareNoCrash.exportText, legacyAfterClear)

        providerCalls = 0
        val r1Prepared = SettingsDiagnosticsCopy.prepare(listOf(r1), null, chinese, secrets)
        val r1AfterClear = SettingsDiagnosticsCopy.exportTextFromSanitized(r1Prepared.displayEntries, null, chinese)
        assertEquals(
            chinese[R.string.settings_diagnostics_non_fatal_title] + "\n" +
                "x".repeat(270) + "&secret=[REDACTED]]",
            r1AfterClear
        )
        assertEquals(r1Prepared.exportText, r1AfterClear)

        val crashOnly = SettingsDiagnosticsCopy.prepare(emptyList(), crash, chinese, secrets)
        assertEquals(
            "crash-only export must match the independent oracle",
            oracleExport(emptyList(), crash, chinese, secrets),
            crashOnly.exportText
        )
        val crashOnlyRefresh = SettingsDiagnosticsCopy.exportTextFromSanitized(
            emptyList(),
            crashOnly.crashReport,
            chinese
        )
        assertEquals(oracleExport(emptyList(), crash, chinese, secrets), crashOnlyRefresh)
        assertEquals("", SettingsDiagnosticsCopy.exportTextFromSanitized(emptyList(), null, chinese))
        assertEquals("", SettingsDiagnosticsCopy.exportTextFromSanitized(emptyList(), null, english))
        assertEquals("pure refresh calls must never touch the provider", 0, providerCalls)

        assertEquals(
            "normal corpus: prepared refresh must equal prepared export",
            prepared.exportText,
            SettingsDiagnosticsCopy.exportTextFromSanitized(prepared.displayEntries, prepared.crashReport, chinese)
        )
        assertEquals("pure refresh calls must never touch the provider", 0, providerCalls)
    }
}
