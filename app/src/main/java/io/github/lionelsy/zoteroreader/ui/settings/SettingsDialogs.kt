package io.github.lionelsy.zoteroreader.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppLanguage
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.ui.detail.formatBytes
import io.github.lionelsy.zoteroreader.ui.theme.GazetteType

@Composable
internal fun SettingsConfirmationDialog(
    action: SettingsConfirmationAction,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val isSignOut = action == SettingsConfirmationAction.SIGN_OUT_ONEDRIVE
    val title = stringResource(
        if (isSignOut) R.string.settings_sign_out_confirm_title
        else R.string.settings_refetch_all_confirm_title
    )
    val message = stringResource(
        if (isSignOut) R.string.settings_sign_out_confirm_message
        else R.string.settings_refetch_all_confirm_message
    )
    val confirmLabel = stringResource(
        if (isSignOut) R.string.settings_sign_out_confirm_action
        else R.string.settings_refetch_all_confirm_action
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = GazetteType.confirmTitle) },
        text = {
            // The message must stay scrollable at 200% font instead of clipping the buttons.
            Box(
                modifier = Modifier
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !busy,
                shape = RoundedCornerShape(1.dp),
                colors = settingsActionColors(destructive = isSignOut)
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_confirmation_cancel))
            }
        }
    )
}

/**
 * The three language choices. Selecting one is the whole action: the system stores it and the
 * Activity is recreated, so the dialog closes before the change and shows no confirm button.
 */
@Composable
internal fun AppLanguageDialog(
    selected: AppLanguage,
    onSelect: (AppLanguage) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.settings_language_title),
                style = GazetteType.confirmTitle
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                AppLanguage.entries.forEach { language ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(1.dp))
                            .background(if (language == selected) colors.onSurface else Color.Transparent)
                            .selectable(
                                selected = language == selected,
                                role = Role.RadioButton,
                                onClick = { onSelect(language) }
                            )
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = language == selected,
                            colors = RadioButtonDefaults.colors(
                                selectedColor = colors.background,
                                unselectedColor = colors.onSurfaceVariant
                            ),
                            onClick = null
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(appLanguageLabelRes(language)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (language == selected) colors.background else colors.onSurface
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_language_cancel))
            }
        }
    )
}

/**
 * Destructive confirmation for moving to another Zotero account (Key change or backup import).
 * [message] comes from `ZoteroAccountSwitchCopy`, so it always names what is deleted and that read
 * marks and reading positions cannot be recovered. Every way of leaving without [onConfirm] is a
 * cancel: the caller has written nothing when this is shown. Cancelling is therefore never
 * disabled — only the destructive [onConfirm] waits for [enabled] (no sync, no clear-all running).
 */
@Composable
internal fun ZoteroAccountSwitchDialog(
    title: String,
    message: String,
    confirmLabel: String,
    enabled: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(title, style = GazetteType.confirmTitle) },
        text = {
            // The disclosure is long; at 200% font it must scroll instead of clipping the buttons.
            Box(
                modifier = Modifier
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = enabled,
                shape = RoundedCornerShape(1.dp),
                colors = settingsActionColors(destructive = true)
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.settings_account_switch_cancel))
            }
        }
    )
}

// Confirmation Dialog: Clear PDF Cache
@Composable
internal fun SettingsClearCacheDialog(
    cacheStats: CacheStats,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(R.string.settings_clear_cache_dialog_title),
                style = GazetteType.confirmTitle
            )
        },
        text = {
            Text(
                text = pluralStringResource(
                    R.plurals.settings_clear_cache_dialog_body,
                    cacheStats.fileCount,
                    cacheStats.fileCount,
                    formatBytes(cacheStats.totalBytes)
                ),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !busy,
                shape = RoundedCornerShape(1.dp),
                colors = settingsActionColors(destructive = true)
            ) {
                Text(stringResource(R.string.settings_clear_cache_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_clear_cache_cancel))
            }
        }
    )
}

// Confirmation Dialog: Clear All Secrets
@Composable
internal fun SettingsClearCredentialsDialog(
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(R.string.settings_clear_all_dialog_title),
                style = GazetteType.confirmTitle
            )
        },
        text = {
            // At 200% font the long disclosure no longer fits a fixed dialog body, so it must
            // scroll instead of clipping the confirm button off screen.
            Box(
                modifier = Modifier
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = stringResource(R.string.settings_clear_all_dialog_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !busy,
                shape = RoundedCornerShape(1.dp),
                colors = settingsActionColors(destructive = true)
            ) {
                Text(stringResource(R.string.settings_clear_all_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_clear_all_cancel))
            }
        }
    )
}

// The system stores the per-app language and recreates the Activity, so each option applies
// on tap: the dialog closes first and there is nothing left to confirm.
@Composable
internal fun TranslationFormatDialog(
    current: TranslationFormatPreference,
    busy: Boolean,
    onSelect: (TranslationFormatPreference) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_translation_format_title)) },
        text = {
            Column {
                TranslationFormatPreference.entries.forEach { preference ->
                    val label = when (preference) {
                        TranslationFormatPreference.MONO_FIRST ->
                            stringResource(R.string.settings_translation_format_mono_first)
                        TranslationFormatPreference.DUAL_FIRST ->
                            stringResource(R.string.settings_translation_format_dual_first)
                        TranslationFormatPreference.BOTH ->
                            stringResource(R.string.settings_translation_format_both)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .selectable(
                                selected = current == preference,
                                enabled = !busy,
                                role = Role.RadioButton,
                                onClick = {
                                    onSelect(preference)
                                    onDismiss()
                                }
                            )
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = current == preference,
                            onClick = null,
                            enabled = !busy,
                            colors = RadioButtonDefaults.colors(
                                selectedColor = colors.primary,
                                unselectedColor = colors.onSurfaceVariant,
                                disabledSelectedColor = colors.onSurfaceVariant,
                                disabledUnselectedColor = colors.onSurfaceVariant
                            )
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(text = label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.settings_language_cancel))
            }
        }
    )
}
