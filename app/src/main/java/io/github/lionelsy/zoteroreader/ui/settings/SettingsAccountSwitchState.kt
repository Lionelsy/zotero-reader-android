package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportPlan
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountLabel
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitch
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchCopy
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState

/** The two dialogs the config-backup card can show. */
internal enum class ConfigBackupMode { EXPORT, IMPORT }

/** What the settings surface shows for the pending Key switch, built from the pending state alone. */
internal data class ZoteroKeySwitchDialogState(
    val message: String,
    val confirmEnabled: Boolean
)

/**
 * Projects the Key-change confirmation from `keyValidationState`. The account it names as being
 * replaced is the one captured with the question, never the live settings: the text cannot drift
 * to another account while the dialog is open. Null means no confirmation is pending.
 */
internal fun zoteroKeySwitchDialogState(
    keyValidationState: ZoteroKeyValidationUiState,
    busy: Boolean,
    strings: AppStrings
): ZoteroKeySwitchDialogState? {
    val pending =
        keyValidationState as? ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
            ?: return null
    return ZoteroKeySwitchDialogState(
        message = ZoteroAccountSwitchCopy.keyConfirmation(
            ZoteroAccountSwitch(
                current = ZoteroAccountLabel(
                    pending.currentUserId,
                    pending.currentUsername
                ),
                incoming = ZoteroAccountLabel(
                    pending.keyInfo.userId,
                    pending.keyInfo.username
                )
            ),
            strings = strings
        ),
        confirmEnabled = !busy
    )
}

/** The two callback slots of the Key-switch confirmation dialog. */
internal data class ZoteroKeySwitchDialogActions(
    val onConfirm: () -> Unit,
    val onCancel: () -> Unit
)

internal fun zoteroKeySwitchDialogActions(
    onConfirm: () -> Unit,
    onCancel: () -> Unit
): ZoteroKeySwitchDialogActions = ZoteroKeySwitchDialogActions(
    onConfirm = onConfirm,
    onCancel = onCancel
)

/** What the config-backup card renders: the confirmation replaces the import dialog. */
internal sealed interface ConfigBackupDialogPrompt {
    data object None : ConfigBackupDialogPrompt
    data class ModeDialog(val mode: ConfigBackupMode) : ConfigBackupDialogPrompt
    data class AccountSwitchConfirmation(
        val plan: ConfigBackupImportPlan,
        val message: String
    ) : ConfigBackupDialogPrompt
}

/** What a step of the import does next. */
internal sealed interface ConfigBackupImportDecision {
    /** Apply right away (no switch) or after the agreeing tap (switch). */
    data class Apply(
        val plan: ConfigBackupImportPlan,
        val confirmedAccountSwitch: Boolean
    ) : ConfigBackupImportDecision

    /** Step 1 found another account: the confirmation dialog takes the place of the import dialog. */
    data object AwaitingConfirmation : ConfigBackupImportDecision

    /** The confirmation was dismissed; nothing was written and nothing is applied. */
    data object Cancelled : ConfigBackupImportDecision
}

internal data class ConfigBackupImportTransition(
    val state: ConfigBackupImportUiState,
    val decision: ConfigBackupImportDecision?
)

/**
 * Dialog and consent state of the config-backup card:
 *
 * - a pending account switch takes the place of the mode/import dialog;
 * - its message is the `accountSwitchConfirmation` carried by the inspected plan;
 * - a plan that switches accounts only waits for consent; the non-switch plan is applied without
 *   asking;
 * - only the agreeing confirmation yields `Apply(plan, confirmedAccountSwitch = true)`; cancel
 *   yields nothing to apply.
 */
internal data class ConfigBackupImportUiState(
    val mode: ConfigBackupMode? = null,
    val pendingAccountSwitch: ConfigBackupImportPlan? = null
) {
    val prompt: ConfigBackupDialogPrompt
        get() {
            val accountSwitch = pendingAccountSwitch
            val confirmation = accountSwitch?.accountSwitchConfirmation
            if (accountSwitch != null && confirmation != null) {
                return ConfigBackupDialogPrompt.AccountSwitchConfirmation(
                    plan = accountSwitch,
                    message = confirmation
                )
            }
            return mode?.takeIf { accountSwitch == null }
                ?.let { ConfigBackupDialogPrompt.ModeDialog(it) }
                ?: ConfigBackupDialogPrompt.None
        }

    fun openMode(mode: ConfigBackupMode): ConfigBackupImportUiState = copy(mode = mode)

    fun hideMode(): ConfigBackupImportUiState = copy(mode = null)

    fun closeDialog(): ConfigBackupImportUiState =
        copy(mode = null, pendingAccountSwitch = null)

    fun beginApply(): ConfigBackupImportUiState = copy(pendingAccountSwitch = null)

    fun applySucceeded(): ConfigBackupImportUiState =
        copy(mode = null, pendingAccountSwitch = null)

    fun afterInspection(plan: ConfigBackupImportPlan): ConfigBackupImportTransition =
        if (plan.accountSwitchConfirmation != null) {
            ConfigBackupImportTransition(
                state = copy(pendingAccountSwitch = plan),
                decision = ConfigBackupImportDecision.AwaitingConfirmation
            )
        } else {
            ConfigBackupImportTransition(
                state = this,
                decision = ConfigBackupImportDecision.Apply(
                    plan = plan,
                    confirmedAccountSwitch = false
                )
            )
        }

    fun confirmAccountSwitch(): ConfigBackupImportTransition {
        val plan = pendingAccountSwitch
            ?: return ConfigBackupImportTransition(this, decision = null)
        return ConfigBackupImportTransition(
            state = copy(pendingAccountSwitch = null),
            decision = ConfigBackupImportDecision.Apply(
                plan = plan,
                confirmedAccountSwitch = true
            )
        )
    }

    fun cancelAccountSwitch(): ConfigBackupImportTransition {
        if (pendingAccountSwitch == null) {
            return ConfigBackupImportTransition(this, decision = null)
        }
        return ConfigBackupImportTransition(
            state = closeDialog(),
            decision = ConfigBackupImportDecision.Cancelled
        )
    }
}
