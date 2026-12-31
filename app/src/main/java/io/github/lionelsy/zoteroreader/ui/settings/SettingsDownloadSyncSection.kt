package io.github.lionelsy.zoteroreader.ui.settings

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference

@Composable
internal fun SettingsDownloadSyncSection(
    settings: AppSettingsSnapshot,
    busy: Boolean,
    context: Context,
    onToggleAutoSync: ((Boolean) -> Unit)?,
    onOpenTranslationFormatDialog: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    SettingsCard(
        icon = Icons.Rounded.Sync,
        title = stringResource(R.string.settings_download_sync_card_title),
        subtitle = stringResource(R.string.settings_download_sync_card_subtitle)
    ) {
        SettingsSwitchRow(
            title = stringResource(R.string.settings_auto_sync_title),
            subtitle = stringResource(R.string.settings_auto_sync_description),
            checked = settings.autoSyncEnabled,
            onCheckedChange = { enabled ->
                onToggleAutoSync?.invoke(enabled)
            },
            enabled = !busy
        )

        SettingsRowDivider()

        SettingsChoiceRow(
            title = stringResource(R.string.settings_translation_format_title),
            subtitle = stringResource(
                when (settings.translationPdfFormatPreference) {
                    TranslationFormatPreference.MONO_FIRST ->
                        R.string.settings_translation_format_mono_first
                    TranslationFormatPreference.DUAL_FIRST ->
                        R.string.settings_translation_format_dual_first
                    TranslationFormatPreference.BOTH ->
                        R.string.settings_translation_format_both
                }
            ),
            enabled = !busy,
            onClick = onOpenTranslationFormatDialog
        )

        SettingsRowDivider()

        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(R.string.settings_notification_settings_hint),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                TextButton(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(
                                        android.provider.Settings.EXTRA_APP_PACKAGE,
                                        context.packageName
                                    )
                            )
                        }
                    }
                ) {
                    Text(text = stringResource(R.string.settings_notification_settings_entry))
                }
            }
        }
    }
}
