package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AccountSwitchCleanupReport
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CleanupStep
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo

/**
 * How one Zotero account is named in the messages below. [username] is what the user recognizes;
 * [userId] is the stable identity the decision is actually made on.
 */
internal data class ZoteroAccountLabel(
    val userId: String?,
    val username: String?
) {
    /** e.g. `alice（ID 123456）`; falls back to the bare ID, and never prints an empty label. */
    fun display(strings: AppStrings): String {
        val id = userId?.trim().orEmpty()
        val name = username?.trim().orEmpty()
        return when {
            name.isNotEmpty() && name != id ->
                strings.format(R.string.data_zotero_account_switch_label_with_id, name, id)
            id.isNotEmpty() -> "ID $id"
            else -> strings[R.string.data_zotero_account_switch_label_unknown]
        }
    }
}

/**
 * The one decision behind every path that can move this device to another Zotero account: saving
 * a Key and importing a configuration backup.
 *
 * Pure Kotlin (no Android, Room or coroutines) so both callers share it and the JVM tests lock it.
 */
internal object ZoteroAccountSwitchPolicy {

    /**
     * True when [incomingUserId] is a different account than the one configured on this device.
     *
     * A device that has no Zotero account yet has nothing of another account to protect: it never
     * needs a confirmation and nothing is cleared. A backup that restores a Key but does not record
     * which user issued it cannot be proven to be the same account, so it counts as a switch.
     */
    fun isAccountSwitch(currentUserId: String?, incomingUserId: String?): Boolean {
        val current = currentUserId?.trim().orEmpty()
        if (current.isEmpty()) return false
        return current != incomingUserId?.trim().orEmpty()
    }

    fun between(
        currentUserId: String?,
        currentUsername: String?,
        incomingUserId: String?,
        incomingUsername: String?
    ): ZoteroAccountSwitch? {
        if (!isAccountSwitch(currentUserId, incomingUserId)) return null
        return ZoteroAccountSwitch(
            current = ZoteroAccountLabel(currentUserId, currentUsername),
            incoming = ZoteroAccountLabel(incomingUserId, incomingUsername)
        )
    }
}

/** An account switch that is about to happen: who is configured now, who is coming in. */
internal data class ZoteroAccountSwitch(
    val current: ZoteroAccountLabel,
    val incoming: ZoteroAccountLabel
)

/**
 * User-facing wording for an account switch. Both confirmations and both result messages are
 * produced here so they cannot drift apart, and so the JVM tests can lock the wording: every text
 * names exactly [clearedLocalData] and says that read marks and reading positions are lost.
 */
internal object ZoteroAccountSwitchCopy {

    /** What an account switch deletes from this device. */
    fun clearedLocalData(strings: AppStrings): String =
        strings[R.string.data_zotero_account_switch_cleared_local_data]

    /** The part the user cannot get back by syncing again. */
    fun irrecoverable(strings: AppStrings): String =
        strings[R.string.data_zotero_account_switch_irrecoverable]

    /**
     * A Key could not be stored after the previous account's local library had already been
     * cleared: the switch is half done, and saying only "failed" would hide the loss. The PDF
     * cache is cleared by a callback of its own, so whether that had run is not known here.
     */
    fun keySaveFailedAfterClear(strings: AppStrings): String =
        strings.format(
            R.string.data_zotero_account_switch_key_save_failed_after_clear,
            irrecoverable(strings)
        )

    fun keySaveFailedCleanupIncomplete(report: AccountSwitchCleanupReport, strings: AppStrings): String =
        strings.format(R.string.data_zotero_account_switch_key_save_failed_cleanup_incomplete,
            report.failedSteps().joinToString(strings[R.string.viewmodel_clear_problem_separator]) { cleanupStepLabel(it, strings) })

    /**
     * [restored] is what this particular backup brings back, e.g. `Zotero Key、阅读偏好`, so the
     * dialog never promises an OneDrive login the backup does not contain.
     *
     * [readingProgressCarried] is true when the backup's own reading progress will be restored.
     * Then the sentence "read marks cannot be recovered after clearing" would contradict the
     * line above it: only the previous account's progress is lost, and the backup's belongs to
     * the incoming account. A variant states that instead.
     */
    fun importConfirmation(
        switch: ZoteroAccountSwitch,
        restored: String,
        strings: AppStrings,
        readingProgressCarried: Boolean = false
    ): String =
        if (readingProgressCarried) {
            strings.format(
                R.string.data_zotero_account_switch_import_confirmation_with_progress,
                switch.incoming.display(strings),
                switch.current.display(strings),
                clearedLocalData(strings),
                restored
            )
        } else {
            strings.format(
                R.string.data_zotero_account_switch_import_confirmation,
                switch.incoming.display(strings),
                switch.current.display(strings),
                clearedLocalData(strings),
                restored,
                irrecoverable(strings)
            )
        }

    fun keyConfirmation(switch: ZoteroAccountSwitch, strings: AppStrings): String =
        strings.format(
            R.string.data_zotero_account_switch_key_confirmation,
            switch.incoming.display(strings),
            switch.current.display(strings),
            clearedLocalData(strings),
            irrecoverable(strings)
        )

    /**
     * Result line of an import that switched accounts. [restored] is what the import wrote, e.g.
     * `Zotero Key、OneDrive 登录`.
     *
     * [readingProgressCarried] is true when the backup carries reading progress: that progress
     * belongs to the incoming account, so the sentence must not say read marks and reading
     * positions cannot be recovered. The progress itself is described by the import result around
     * this line.
     */
    fun importSwitchedAccount(
        restored: String,
        strings: AppStrings,
        readingProgressCarried: Boolean = false
    ): String = strings.format(
        if (readingProgressCarried) {
            R.string.data_zotero_account_switch_import_switched_account_with_progress
        } else {
            R.string.data_zotero_account_switch_import_switched_account
        },
        restored,
        clearedLocalData(strings)
    )

    /** Snackbar after a Key change that switched accounts; [statusLabel] is the Key's read-only verdict. */
    fun keySavedAfterSwitch(info: ZoteroKeyInfo, statusLabel: String, strings: AppStrings): String =
        strings.format(
            R.string.data_zotero_account_switch_key_saved_after_switch,
            info.username,
            statusLabel,
            clearedLocalData(strings)
        )
}

internal fun cleanupStepLabel(step: CleanupStep, strings: AppStrings): String = when (step) {
    CleanupStep.LIBRARY_ROWS -> strings[R.string.viewmodel_clear_step_clear_library]
    CleanupStep.PDF_CACHE -> strings[R.string.viewmodel_clear_step_clear_pdf_cache]
    CleanupStep.STAGED_PROGRESS -> strings[R.string.viewmodel_clear_step_discard_staged_progress]
}
