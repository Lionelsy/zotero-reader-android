package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportPlan

/** The account-switch and backup-import entry points of the ViewModel that Settings calls. */
internal interface SettingsAccountSwitchHost {
    fun confirmZoteroAccountSwitch()
    fun cancelZoteroAccountSwitch()
    suspend fun inspectConfigBackup(bytes: ByteArray, passphrase: CharArray): Result<ConfigBackupImportPlan>
    suspend fun applyConfigBackup(
        plan: ConfigBackupImportPlan,
        confirmedAccountSwitch: Boolean
    ): Result<String>
}

/** The four Settings callbacks MainScreen forwards, bundled so their wiring can be tested. */
internal data class SettingsScreenAccountActions(
    val onConfirmZoteroAccountSwitch: () -> Unit,
    val onCancelZoteroAccountSwitch: () -> Unit,
    val onInspectConfigBackup: suspend (ByteArray, CharArray) -> Result<ConfigBackupImportPlan>,
    val onApplyConfigBackup:
        suspend (ConfigBackupImportPlan, confirmedAccountSwitch: Boolean) -> Result<String>
)

internal fun mainSettingsActions(host: SettingsAccountSwitchHost): SettingsScreenAccountActions =
    SettingsScreenAccountActions(
        onConfirmZoteroAccountSwitch = host::confirmZoteroAccountSwitch,
        onCancelZoteroAccountSwitch = host::cancelZoteroAccountSwitch,
        onInspectConfigBackup = host::inspectConfigBackup,
        onApplyConfigBackup = host::applyConfigBackup
    )

/** Adapts [MainViewModel] to the host interface without exposing it as a supertype. */
internal fun MainViewModel.settingsAccountSwitchHost(): SettingsAccountSwitchHost =
    object : SettingsAccountSwitchHost {
        override fun confirmZoteroAccountSwitch() =
            this@settingsAccountSwitchHost.confirmZoteroAccountSwitch()

        override fun cancelZoteroAccountSwitch() =
            this@settingsAccountSwitchHost.cancelZoteroAccountSwitch()

        override suspend fun inspectConfigBackup(bytes: ByteArray, passphrase: CharArray) =
            this@settingsAccountSwitchHost.inspectConfigBackup(bytes, passphrase)

        override suspend fun applyConfigBackup(
            plan: ConfigBackupImportPlan,
            confirmedAccountSwitch: Boolean
        ) = this@settingsAccountSwitchHost.applyConfigBackup(plan, confirmedAccountSwitch)
    }
