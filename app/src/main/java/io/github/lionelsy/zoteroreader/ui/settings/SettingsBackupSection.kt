package io.github.lionelsy.zoteroreader.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.backup.BackupPassphraseStrength
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupDocumentWriter
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportPlan
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPassphrasePolicy
import io.github.lionelsy.zoteroreader.ui.SystemPickerLaunchResult
import io.github.lionelsy.zoteroreader.ui.launchSystemPicker
import io.github.lionelsy.zoteroreader.ui.rememberAppStrings
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.GazetteType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Bridge between the config-backup card (a lazy list item that can leave composition) and its
 * dialog host (composed outside the list), so an open export/import dialog and its passphrase
 * survive the card's item being disposed while the soft keyboard shrinks the list viewport.
 */
internal class ConfigBackupDialogController {
    var openExport: () -> Unit = {}
    var openImport: () -> Unit = {}
}

/**
 * Portable encrypted backup for the credentials that a normal app update preserves but an
 * uninstall, a signature change or "clear all data" destroys. The library is not included: it is
 * re-synced from Zotero, and PDFs are re-downloaded.
 *
 * The import is two steps. `onInspect` decrypts and decides (nothing is written). A backup from the
 * same Zotero account, or from a device without a Key, is applied right away; a backup from another
 * account first shows the confirmation carried by `ConfigBackupImportPlan.accountSwitchConfirmation`,
 * because applying it clears the previous account's local library, read marks, reading positions and
 * PDFs. Only the agreeing tap calls `onApply` with `confirmedAccountSwitch = true`.
 *
 * The card itself only renders the card and its two buttons; the dialog state, passphrase and file
 * launchers live in [ConfigBackupDialogHost] outside the lazy list, because a list item can be
 * disposed (for example when the IME shrinks the viewport) and would otherwise take an open dialog
 * and the text typed into it with it.
 */
@Composable
internal fun ConfigBackupCard(
    enabled: Boolean,
    actions: ConfigBackupDialogController
) {
    val colors = MaterialTheme.colorScheme
    SettingsCard(
        icon = Icons.Rounded.Save,
        title = stringResource(R.string.settings_backup_card_title),
        measuredForm = true,
        subtitle = stringResource(R.string.settings_backup_card_subtitle)
    ) {
        Text(
            text = stringResource(R.string.settings_backup_card_hint),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(10.dp))

        // Two half-width buttons leave ~95dp for a label. "Export encrypted backup" needs ~144dp
        // in values-en, which split it into a very tall multi-line block at 360dp; measure the
        // labels and stack the buttons when the row cannot show them on one line.
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val actionStyle = MaterialTheme.typography.labelMedium
            val exportLabel = stringResource(R.string.settings_backup_export_action)
            val importLabel = stringResource(R.string.settings_backup_import_action)
            val longestLabelWidthDp =
                rememberedWidestTextWidthDp(listOf(exportLabel, importLabel), actionStyle)
            val stack = backupActionsStack(maxWidth.value, longestLabelWidthDp)

            if (stack) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(BACKUP_ACTION_GAP_DP.dp)
                ) {
                    BackupActionButton(
                        icon = Icons.Rounded.Save,
                        label = exportLabel,
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { actions.openExport() }
                    )
                    BackupActionButton(
                        icon = Icons.Rounded.UploadFile,
                        label = importLabel,
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { actions.openImport() }
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(BACKUP_ACTION_GAP_DP.dp)
                ) {
                    BackupActionButton(
                        icon = Icons.Rounded.Save,
                        label = exportLabel,
                        enabled = enabled,
                        modifier = Modifier.weight(1f),
                        onClick = { actions.openExport() }
                    )
                    BackupActionButton(
                        icon = Icons.Rounded.UploadFile,
                        label = importLabel,
                        enabled = enabled,
                        modifier = Modifier.weight(1f),
                        onClick = { actions.openImport() }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = stringResource(
                R.string.settings_backup_passphrase_hint,
                ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
            ),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant
        )
    }
}

/**
 * State and dialogs of the config-backup card. Composed once by SettingsScreen outside the
 * LazyColumn so the export/import dialog and the passphrases typed into it outlive the card's
 * list item.
 */
@Composable
internal fun ConfigBackupDialogHost(
    enabled: Boolean,
    onExport: suspend (CharArray, Boolean) -> Result<ByteArray>,
    onInspect: suspend (ByteArray, CharArray) -> Result<ConfigBackupImportPlan>,
    onApply: suspend (ConfigBackupImportPlan, confirmedAccountSwitch: Boolean) -> Result<String>,
    onFeedback: (String) -> Unit,
    launchAction: ((suspend () -> Unit) -> Unit)? = null,
    controller: ConfigBackupDialogController
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // An export/import keeps writing the file or the library after the dialog's composition goes
    // away (the activity rebuilds for a language, dark-mode or font-size change). The host's
    // launcher runs those actions in the ViewModel scope; without one, the composition scope is
    // still the fallback for previews.
    val runAction: ((suspend () -> Unit) -> Unit) =
        launchAction ?: { block -> scope.launch { block() } }
    val strings = rememberAppStrings()

    var backupUiState by remember { mutableStateOf(ConfigBackupImportUiState()) }
    var passphrase by remember { mutableStateOf("") }
    var confirmPassphrase by remember { mutableStateOf("") }
    // Whether the export carries the local reading progress. Not persisted: every export dialog
    // opens with the choice on again, and only the pending export carries it to the file picker.
    val exportChoice = remember { ConfigBackupExportChoice() }
    val includeProgress by exportChoice.includedFlow.collectAsState()
    var backupError by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var workingLabel by remember { mutableStateOf(strings[R.string.settings_backup_working_checking]) }
    var pendingExportPassphrase by remember { mutableStateOf<CharArray?>(null) }
    var pendingImportBytes by remember { mutableStateOf<ByteArray?>(null) }

    val createDocument = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ConfigBackupManager.MIME_TYPE)
    ) { uri ->
        val pass = pendingExportPassphrase
        val withProgress = exportChoice.consumePending()
        pendingExportPassphrase = null
        when (backupExportPickerAction(hasUri = uri != null, hasPassphrase = pass != null)) {
            BackupExportPickerAction.Ignore -> {
                pass?.fill('\u0000')
                return@rememberLauncherForActivityResult
            }
            BackupExportPickerAction.CleanupInterrupted -> {
                val targetUri = uri
                if (targetUri != null) {
                    handleInterruptedBackupExport(
                        runAction = runAction,
                        onFeedback = { onFeedback(strings[R.string.settings_backup_export_interrupted]) },
                        deleteDocument = { deleteCreatedEmptyBackupDocument(context, targetUri) }
                    )
                }
                return@rememberLauncherForActivityResult
            }
            BackupExportPickerAction.Export -> Unit
        }
        // Export 分支保证 uri 与 pass 均非空；保留原守卫给出编译期非空并防御意外状态。
        if (uri == null || pass == null) {
            pass?.fill('\u0000')
            return@rememberLauncherForActivityResult
        }
        runAction {
            working = true
            val encrypted = onExport(pass, withProgress)
            pass.fill('\u0000')
            val message = encrypted.fold(
                onSuccess = { bytes ->
                    runCatching {
                        withContext(Dispatchers.IO) {
                            ConfigBackupDocumentWriter(
                                ContentResolverBackupDocumentIo(context.contentResolver, uri),
                                strings
                            ).write(bytes)
                        }
                    }.fold(
                        onSuccess = { strings[R.string.settings_backup_exported] },
                        onFailure = {
                            it.message ?: strings.format(
                                R.string.settings_backup_export_failed,
                                strings[R.string.settings_backup_write_failed_fallback]
                            )
                        }
                    )
                },
                onFailure = {
                    strings.format(
                        R.string.settings_backup_export_encrypt_failed,
                        it.message ?: strings[R.string.settings_backup_encrypt_failed_fallback]
                    )
                }
            )
            working = false
            onFeedback(message)
        }
    }

    val openDocument = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runAction {
            working = true
            val read = runCatching {
                withContext(Dispatchers.IO) {
                    val limit = ConfigBackupManager.MAX_BACKUP_BYTES
                    val size = context.contentResolver.openFileDescriptor(uri, "r")
                        ?.use { it.statSize } ?: -1L
                    if (size > limit) {
                        error(strings[R.string.settings_backup_file_too_large_open])
                    }
                    // statSize is -1 for many providers and can be wrong. Enforce the cap while
                    // reading so a huge or lying file is never pulled into memory in full.
                    val input = context.contentResolver.openInputStream(uri)
                        ?: error(strings[R.string.settings_backup_read_selected_failed])
                    val buffer = ByteArrayOutputStream()
                    input.use { stream ->
                        val chunk = ByteArray(64 * 1024)
                        while (true) {
                            val readCount = stream.read(chunk)
                            if (readCount < 0) break
                            if (buffer.size().toLong() + readCount > limit) {
                                error(strings[R.string.settings_backup_file_too_large_read])
                            }
                            buffer.write(chunk, 0, readCount)
                        }
                    }
                    buffer.toByteArray()
                }
            }
            working = false
            read.onSuccess { bytes ->
                pendingImportBytes = bytes
                passphrase = ""
                confirmPassphrase = ""
                backupError = null
                backupUiState = backupUiState.openMode(ConfigBackupMode.IMPORT)
            }.onFailure {
                onFeedback(
                    strings.format(
                        R.string.settings_backup_read_failed,
                        it.message ?: strings[R.string.settings_backup_read_failed_fallback]
                    )
                )
            }
        }
    }

    fun closeDialog() {
        if (working) return
        backupUiState = backupUiState.closeDialog()
        passphrase = ""
        confirmPassphrase = ""
        backupError = null
        pendingImportBytes = null
    }

    /** Step 2. Replaces both dialogs with the progress row while it runs and reports the result. */
    suspend fun applyImport(plan: ConfigBackupImportPlan, confirmedAccountSwitch: Boolean) {
        backupUiState = backupUiState.beginApply()
        working = true
        workingLabel = strings[R.string.settings_backup_restoring]
        backupError = null
        val result = onApply(plan, confirmedAccountSwitch)
        working = false
        result.onSuccess { message ->
            backupUiState = backupUiState.applySucceeded()
            pendingImportBytes = null
            passphrase = ""
            confirmPassphrase = ""
            onFeedback(message)
        }.onFailure {
            backupError = it.message ?: strings[R.string.settings_backup_import_failed]
        }
    }

    controller.openExport = {
        passphrase = ""
        confirmPassphrase = ""
        exportChoice.resetOnOpen()
        backupError = null
        backupUiState = backupUiState.openMode(ConfigBackupMode.EXPORT)
    }
    controller.openImport = {
        when (launchSystemPicker { openDocument.launch(arrayOf("*/*")) }) {
            SystemPickerLaunchResult.Launched -> Unit
            SystemPickerLaunchResult.NoPickerAvailable ->
                onFeedback(strings[R.string.settings_file_picker_unavailable])
        }
    }

    // A backup from another Zotero account takes the place of the import dialog until the user
    // decides. Nothing has been written at this point, so cancelling really changes nothing.
    val mode = backupUiState.mode
    val accountSwitch = backupUiState.pendingAccountSwitch
    val backupPrompt = backupUiState.prompt
    if (backupPrompt is ConfigBackupDialogPrompt.AccountSwitchConfirmation) {
        ZoteroAccountSwitchDialog(
            title = stringResource(R.string.data_zotero_account_switch_import_confirm_title),
            message = backupPrompt.message,
            confirmLabel = stringResource(R.string.data_zotero_account_switch_import_confirm_action),
            enabled = enabled,
            onConfirm = {
                val confirmed = backupUiState.confirmAccountSwitch()
                backupUiState = confirmed.state
                val apply = confirmed.decision as? ConfigBackupImportDecision.Apply
                if (apply != null) {
                    runAction {
                        applyImport(apply.plan, confirmedAccountSwitch = apply.confirmedAccountSwitch)
                    }
                }
            },
            onCancel = {
                backupUiState = backupUiState.cancelAccountSwitch().state
                closeDialog()
                onFeedback(strings[R.string.data_zotero_account_switch_import_cancelled])
            }
        )
    }

    // The confirmation replaces the import dialog rather than stacking a second dialog on it.
    mode?.takeIf { accountSwitch == null }?.let { currentMode ->
        val isExport = currentMode == ConfigBackupMode.EXPORT
        val minPassphraseLength = if (isExport) {
            ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
        } else {
            ConfigBackupManager.IMPORT_MIN_PASSPHRASE_LENGTH
        }
        AlertDialog(
            onDismissRequest = { closeDialog() },
            title = {
                Text(
                    text = if (isExport) {
                        stringResource(R.string.settings_backup_export_dialog_title)
                    } else {
                        stringResource(R.string.settings_backup_import_dialog_title)
                    },
                    style = GazetteType.confirmTitle
                )
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // Leads both dialogs: the file is a credential file, and what a leaked one
                    // allows. Same facts and same words in export and import (see the copy object).
                    val dialogCopy = configBackupDialogCopy(isExport, strings)
                    ConfigBackupSecretWarning(
                        title = dialogCopy.title,
                        facts = dialogCopy.facts,
                        advice = dialogCopy.advice
                    )

                    Text(
                        text = dialogCopy.body,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = {
                            passphrase = it
                            backupError = null
                        },
                        enabled = !working,
                        label = {
                            Text(
                                stringResource(
                                    R.string.settings_backup_passphrase_label,
                                    minPassphraseLength
                                )
                            )
                        },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Password,
                            imeAction = if (isExport) ImeAction.Next else ImeAction.Done
                        ),
                        singleLine = true,
                        shape = RoundedCornerShape(GazetteMetrics.inputRadius),
                        colors = editorialTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { password() }
                    )

                    if (isExport) {
                        val strength = ConfigBackupPassphrasePolicy.strength(passphrase)
                        Text(
                            text = ConfigBackupPassphraseCopy.strengthHint(strength, strings),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (strength == BackupPassphraseStrength.WEAK) {
                                colors.error
                            } else {
                                colors.onSurfaceVariant
                            }
                        )
                        OutlinedTextField(
                            value = confirmPassphrase,
                            onValueChange = {
                                confirmPassphrase = it
                                backupError = null
                            },
                            enabled = !working,
                            label = { Text(stringResource(R.string.settings_backup_passphrase_confirm_label)) },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Password,
                                imeAction = ImeAction.Done
                            ),
                            singleLine = true,
                            shape = RoundedCornerShape(GazetteMetrics.inputRadius),
                            colors = editorialTextFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { password() }
                        )

                        // Optional since schema version 2. The state is dialog-only: reopening the
                        // dialog starts checked again, and nothing here reaches the preferences.
                        // The whole row toggles: the label runs over several lines, and a target
                        // that is only the small box is easy to miss at 200% text.
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = includeProgress,
                                    enabled = !working,
                                    role = Role.Checkbox,
                                    onValueChange = {
                                        exportChoice.setIncluded(it)
                                        backupError = null
                                    }
                                ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = includeProgress,
                                onCheckedChange = null,
                                enabled = !working,
                                colors = CheckboxDefaults.colors(
                                    checkedColor = colors.primary,
                                    uncheckedColor = colors.onSurfaceVariant,
                                    checkmarkColor = if (working) colors.background else colors.onPrimary,
                                    disabledCheckedColor = colors.onSurfaceVariant,
                                    disabledUncheckedColor = colors.onSurfaceVariant
                                ),
                                modifier = Modifier.padding(horizontal = 12.dp)
                            )
                            Text(
                                text = stringResource(R.string.settings_backup_export_include_progress),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    if (working) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                            Text(
                                text = if (isExport) {
                                    stringResource(R.string.settings_backup_encrypting)
                                } else {
                                    workingLabel
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }

                    backupError?.let {
                        BackupErrorText(it)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val pass = passphrase
                        if (pass.length < minPassphraseLength) {
                            backupError = strings.format(
                                R.string.settings_backup_passphrase_too_short_dialog,
                                minPassphraseLength
                            )
                            return@Button
                        }
                        if (isExport) {
                            if (pass != confirmPassphrase) {
                                backupError = strings[R.string.settings_backup_passphrase_mismatch]
                                return@Button
                            }
                            if (ConfigBackupPassphrasePolicy.isDegenerate(pass)) {
                                backupError = strings[R.string.settings_backup_passphrase_too_weak]
                                return@Button
                            }
                            pendingExportPassphrase = pass.toCharArray()
                            exportChoice.capturePending()
                            backupUiState = backupUiState.hideMode()
                            passphrase = ""
                            confirmPassphrase = ""
                            backupError = null
                            if (launchSystemPicker { createDocument.launch(defaultBackupFileName()) } ==
                                SystemPickerLaunchResult.NoPickerAvailable
                            ) {
                                pendingExportPassphrase = discardPendingExportPassphrase(pendingExportPassphrase)
                                exportChoice.clearPending()
                                onFeedback(strings[R.string.settings_file_picker_unavailable])
                            }
                        } else {
                            val bytes = pendingImportBytes
                            if (bytes == null) {
                                backupError = strings[R.string.settings_backup_select_file_required]
                                return@Button
                            }
                            val chars = pass.toCharArray()
                            runAction {
                                working = true
                                workingLabel = strings[R.string.settings_backup_working_checking_import]
                                backupError = null
                                // Step 1 writes nothing. A backup from another Zotero account only
                                // gets its confirmation shown here; the wipe happens in step 2.
                                val inspected = onInspect(bytes, chars)
                                chars.fill('\u0000')
                                inspected.onSuccess { plan ->
                                    val transition = backupUiState.afterInspection(plan)
                                    backupUiState = transition.state
                                    when (val decision = transition.decision) {
                                        ConfigBackupImportDecision.AwaitingConfirmation -> {
                                            working = false
                                            // The passphrase is no longer needed: step 2 works on
                                            // the decrypted plan.
                                            passphrase = ""
                                        }
                                        is ConfigBackupImportDecision.Apply ->
                                            applyImport(decision.plan, decision.confirmedAccountSwitch)
                                        ConfigBackupImportDecision.Cancelled -> Unit
                                        null -> Unit
                                    }
                                }.onFailure {
                                    working = false
                                    backupError = it.message
                                        ?: strings[R.string.settings_backup_import_failed_inspect]
                                }
                            }
                        }
                    },
                    enabled = !working &&
                        passphrase.length >= minPassphraseLength &&
                        (!isExport || passphrase == confirmPassphrase),
                    shape = RoundedCornerShape(1.dp),
                    colors = settingsActionColors()
                ) {
                    Text(
                        if (isExport) {
                            stringResource(R.string.settings_backup_choose_location)
                        } else {
                            stringResource(R.string.settings_backup_decrypt_and_import)
                        }
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { closeDialog() },
                    enabled = !working,
                    colors = settingsTextActionColors()
                ) {
                    Text(stringResource(R.string.settings_backup_cancel))
                }
            }
        )
    }
}

/**
 * One config-backup action button. The content padding, icon size and icon gap are mirrored by
 * [BACKUP_ACTION_HORIZONTAL_PADDING_DP] / [BACKUP_ACTION_ICON_DP] / [BACKUP_ACTION_ICON_GAP_DP],
 * which [backupActionsStack] uses to decide whether two buttons fit one row.
 */
@Composable
private fun BackupActionButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(1.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = colors.onSurface,
            contentColor = colors.background,
            disabledContainerColor = colors.surfaceVariant,
            disabledContentColor = colors.onSurfaceVariant
        ),
        contentPadding = PaddingValues(
            horizontal = BACKUP_ACTION_HORIZONTAL_PADDING_DP.dp,
            vertical = 8.dp
        ),
        modifier = modifier.heightIn(min = 48.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(BACKUP_ACTION_ICON_DP.dp)
        )
        Spacer(modifier = Modifier.width(BACKUP_ACTION_ICON_GAP_DP.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium
        )
    }
}

internal fun defaultBackupFileName(now: LocalDateTime = LocalDateTime.now()): String {
    val stamp = now.format(
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmm", Locale.US)
    )
    return "zoterood-backup-$stamp.${ConfigBackupManager.FILE_EXTENSION}"
}
