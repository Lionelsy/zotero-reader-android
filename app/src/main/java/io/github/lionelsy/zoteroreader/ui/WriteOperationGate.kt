package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings

/**
 * Why a write action cannot start right now, or null.
 *
 * Both the ViewModel entry points and the screen-level pre-checks ask this one gate, so every
 * action that can write credentials, configuration, folder grants or cache state is refused with
 * the same wording while a clear-all or a config-backup action is running.
 */
internal object WriteOperationGate {
    fun blockReason(
        isClearing: Boolean,
        configBackupBusy: Boolean,
        strings: AppStrings,
        clearAllNoteUnresolved: Boolean = false
    ): String? = when {
        isClearing -> strings[R.string.viewmodel_clearing_in_progress]
        clearAllNoteUnresolved -> strings[R.string.viewmodel_clear_note_remains]
        configBackupBusy -> strings[R.string.viewmodel_config_backup_in_progress]
        else -> null
    }
}
