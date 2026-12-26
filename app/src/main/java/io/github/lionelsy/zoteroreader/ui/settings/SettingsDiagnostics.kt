package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.util.CrashSanitizer
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder

/** Sanitized diagnostics output ready for display, clipboard copy and export. */
internal data class PreparedDiagnostics(
    val displayEntries: List<String>,
    val crashReport: String?,
    val exportText: String
)

/**
 * Presentation and export copy for the recent non-fatal diagnostics shown under the Settings
 * screen's tech-details disclosure. Kept free of Android APIs so it can be exercised on the JVM;
 * all user-visible text comes from [AppStrings] and entries are sanitized before display or
 * export.
 */
internal object SettingsDiagnosticsCopy {
    private fun sanitizeEntries(entries: List<String>, secrets: Collection<String>): List<String> =
        entries.asSequence()
            .map { entry -> SafeCrashRecorder.sanitizeForDisplay(entry, secrets) }
            .filter { entry -> entry.isNotBlank() }
            .toList()

    private fun composeSections(nonFatals: List<String>, crash: String?, strings: AppStrings): String =
        buildList {
            if (nonFatals.isNotEmpty()) add(strings[R.string.settings_diagnostics_non_fatal_title] +
                "\n" + nonFatals.joinToString("\n"))
            if (crash != null) add(strings[R.string.settings_diagnostics_last_crash_title] +
                "\n" + crash)
        }.joinToString("\n\n")

    /**
     * Batch-sanitizes recent non-fatal entries, the raw last-crash text and the combined export
     * with one explicit secrets snapshot. Never resolves the provider; the output matches the
     * per-entry legacy chain byte for byte.
     */
    fun prepare(recentNonFatals: List<String>, lastCrashRaw: String?, strings: AppStrings,
                secrets: Collection<String>): PreparedDiagnostics {
        val display = sanitizeEntries(recentNonFatals, secrets)
        val crash = lastCrashRaw
            ?.let { raw -> SafeCrashRecorder.sanitizeForDisplay(raw, secrets) }
            ?.takeIf { report -> report.isNotBlank() }
        val export = if (display.isEmpty() && crash == null) ""
        else CrashSanitizer.truncateUtf8(
            SafeCrashRecorder.sanitizeForDisplay(composeSections(display, crash, strings), secrets),
            SafeCrashRecorder.MAX_REPORT_BYTES
        )
        return PreparedDiagnostics(display, crash, export)
    }

    /**
     * Rebuilds the export text from already-sanitized sections without resolving secrets or
     * decrypting anything (used after the crash report is cleared). Applies one pure generic
     * sanitize pass after composing so a placeholder fragment cut by the first pass's line
     * truncation converges exactly as [prepare] does.
     */
    fun exportTextFromSanitized(displayNonFatals: List<String>, crashOrNull: String?,
                                strings: AppStrings): String {
        val nonFatals = displayNonFatals.filter { it.isNotBlank() }
        val crash = crashOrNull?.takeIf { it.isNotBlank() }
        if (nonFatals.isEmpty() && crash == null) return ""
        // Pure generic pass only: 0 provider lookups / 0 secret snapshot / 0 decryption.
        // `composeSections` can still contain a non-canonical placeholder fragment cut by the
        // first pass's 300-char line truncation (e.g. `[REDACTE...[truncated]`), so the composed
        // text must go through the generic sanitizer once more to match prepare(...).exportText.
        val composed = composeSections(nonFatals, crash, strings)
        return CrashSanitizer.truncateUtf8(
            SafeCrashRecorder.sanitize(composed, emptyList()),
            SafeCrashRecorder.MAX_REPORT_BYTES
        )
    }

    /** Returns the entries safe to display and export: sanitized again, blank entries dropped. */
    fun displayEntries(entries: List<String>): List<String> {
        if (entries.isEmpty()) return emptyList()
        return sanitizeEntries(entries, SafeCrashRecorder.extraSecretsForDisplay())
    }

    /**
     * Sanitized last-crash text for the diagnostics card and export, or null when the stored
     * report is blank. Uses the registered explicit secrets as well as the generic patterns.
     */
    fun crashReportForDisplay(raw: String?): String? =
        raw
            ?.let { report -> SafeCrashRecorder.sanitizeForDisplay(report) }
            ?.takeIf { report -> report.isNotBlank() }

    /** Localized summary of how many recent non-fatal entries are recorded. */
    fun nonFatalSummary(entries: List<String>, strings: AppStrings): String =
        if (entries.isEmpty()) {
            strings[R.string.settings_diagnostics_non_fatal_empty]
        } else {
            strings.format(R.string.settings_diagnostics_non_fatal_count, entries.size.toString())
        }

    /**
     * Sanitized, size-bounded export text combining the recent non-fatal entries and the last
     * crash report, or the empty string when there is nothing to export. Resolves the registered
     * secrets once for the entries, the crash and the final pass.
     */
    fun exportText(
        recentNonFatals: List<String>,
        lastCrash: String?,
        strings: AppStrings
    ): String {
        if (recentNonFatals.isEmpty() && lastCrash == null) return ""
        return prepare(
            recentNonFatals,
            lastCrash,
            strings,
            SafeCrashRecorder.extraSecretsForDisplay()
        ).exportText
    }
}
