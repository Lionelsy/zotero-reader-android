package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.util.CrashSanitizer
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder

/**
 * Presentation and export copy for the recent non-fatal diagnostics shown under the Settings
 * screen's tech-details disclosure. Kept free of Android APIs so it can be exercised on the JVM;
 * all user-visible text comes from [AppStrings] and entries are sanitized before display or
 * export.
 */
internal object SettingsDiagnosticsCopy {
    /** Returns the entries safe to display and export: sanitized again, blank entries dropped. */
    fun displayEntries(entries: List<String>): List<String> =
        entries.asSequence()
            .map { entry -> SafeCrashRecorder.sanitizeForDisplay(entry) }
            .filter { entry -> entry.isNotBlank() }
            .toList()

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
     * crash report, or the empty string when there is nothing to export.
     */
    fun exportText(
        recentNonFatals: List<String>,
        lastCrash: String?,
        strings: AppStrings
    ): String {
        val nonFatals = displayEntries(recentNonFatals)
        val crash = crashReportForDisplay(lastCrash)
        if (nonFatals.isEmpty() && crash == null) return ""

        val sections = buildList {
            if (nonFatals.isNotEmpty()) {
                add(
                    buildString {
                        append(strings[R.string.settings_diagnostics_non_fatal_title])
                        append('\n')
                        append(nonFatals.joinToString("\n"))
                    }
                )
            }
            if (crash != null) {
                add(
                    buildString {
                        append(strings[R.string.settings_diagnostics_last_crash_title])
                        append('\n')
                        append(crash)
                    }
                )
            }
        }
        val combined = sections.joinToString("\n\n")
        return CrashSanitizer.truncateUtf8(
            SafeCrashRecorder.sanitizeForDisplay(combined),
            SafeCrashRecorder.MAX_REPORT_BYTES
        )
    }
}
