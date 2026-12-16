package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.domain.AppStrings

/**
 * Presentation and export copy for the recent non-fatal diagnostics shown under the Settings
 * screen's tech-details disclosure. Kept free of Android APIs so it can be exercised on the JVM;
 * all user-visible text comes from [AppStrings] and entries are sanitized before display or
 * export.
 */
internal object SettingsDiagnosticsCopy {
    /** Returns the entries safe to display and export: sanitized again, blank entries dropped. */
    fun displayEntries(entries: List<String>): List<String> = emptyList()

    /** Localized summary of how many recent non-fatal entries are recorded. */
    fun nonFatalSummary(entries: List<String>, strings: AppStrings): String = ""

    /**
     * Sanitized, size-bounded export text combining the recent non-fatal entries and the last
     * crash report, or the empty string when there is nothing to export.
     */
    fun exportText(
        recentNonFatals: List<String>,
        lastCrash: String?,
        strings: AppStrings
    ): String = ""
}
