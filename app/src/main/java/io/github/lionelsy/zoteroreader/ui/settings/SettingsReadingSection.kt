package io.github.lionelsy.zoteroreader.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.AppLanguage
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.GazetteType
import io.github.lionelsy.zoteroreader.ui.theme.LocalDarkTheme

@Composable
internal fun SettingsReadingAppearanceSection(
    settings: AppSettingsSnapshot,
    appLanguageSupported: Boolean,
    selectedAppLanguage: AppLanguage,
    busy: Boolean,
    onTogglePdfNightInvert: (Boolean) -> Unit,
    onToggleShowAutoTags: (Boolean) -> Unit,
    onSelectThemeMode: (ThemeMode) -> Unit,
    onOpenLanguageDialog: () -> Unit
) {
    SettingsCard(
        icon = Icons.Rounded.DarkMode,
        title = stringResource(R.string.settings_reading_appearance_title),
        subtitle = stringResource(R.string.settings_reading_appearance_subtitle)
    ) {
        // Reading Preference Toggles
        SettingsSwitchRow(
            title = stringResource(R.string.settings_pref_night_invert_title),
            subtitle = stringResource(R.string.settings_pref_night_invert_subtitle),
            checked = SettingsReaderComfortPolicy.nightSwitchChecked(
                settings.pdfPaperTint,
                settings.pdfNightInvert,
                LocalDarkTheme.current
            ),
            onCheckedChange = onTogglePdfNightInvert,
            enabled = !busy,
            switchTag = "settings_night_invert"
        )

        SettingsRowDivider()

        SettingsSwitchRow(
            title = stringResource(R.string.settings_pref_auto_tags_title),
            subtitle = stringResource(R.string.settings_pref_auto_tags_subtitle),
            checked = settings.showAutoTags,
            onCheckedChange = onToggleShowAutoTags,
            enabled = !busy
        )

        SettingsRowDivider()

        SettingsLanguageRow(
            title = stringResource(R.string.settings_language_title),
            subtitle = if (appLanguageSupported) {
                stringResource(appLanguageLabelRes(selectedAppLanguage))
            } else {
                stringResource(R.string.settings_language_unavailable)
            },
            enabled = appLanguageSupported,
            onClick = onOpenLanguageDialog
        )

        SettingsRowDivider()

        SettingsThemeRow(
            selected = settings.themeMode,
            onSelect = onSelectThemeMode
        )
    }
}

@Composable
internal fun SettingsReaderComfortSection(
    settings: AppSettingsSnapshot,
    busy: Boolean,
    onSelectPaperTint: ((PdfPaperTint) -> Unit)?,
    onToggleKeepScreenOn: ((Boolean) -> Unit)?,
    onToggleSmartFit: ((Boolean) -> Unit)?
) {
    val colors = MaterialTheme.colorScheme
    val effectivePaperTint = SettingsReaderComfortPolicy.effectiveTint(
        storedTint = settings.pdfPaperTint,
        legacyNightInvert = settings.pdfNightInvert,
        appDarkTheme = LocalDarkTheme.current
    )
    SettingsCard(
        icon = Icons.Rounded.DarkMode,
        title = stringResource(R.string.settings_reader_comfort_card_title),
        subtitle = stringResource(R.string.settings_reader_comfort_card_subtitle)
    ) {
        Text(
            text = stringResource(R.string.settings_reader_comfort_paper_tint_title),
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = colors.onSurface
        )
        Text(
            text = stringResource(R.string.settings_reader_comfort_paper_tint_subtitle),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        SettingsPaperTintTiles(
            selected = effectivePaperTint,
            enabled = !busy && onSelectPaperTint != null,
            onSelect = { tint -> onSelectPaperTint?.invoke(tint) }
        )

        SettingsRowDivider()

        SettingsSwitchRow(
            title = stringResource(R.string.settings_reader_comfort_keep_screen_on_title),
            subtitle = stringResource(R.string.settings_reader_comfort_keep_screen_on_subtitle),
            checked = settings.pdfKeepScreenOn,
            onCheckedChange = { enabled -> onToggleKeepScreenOn?.invoke(enabled) },
            enabled = !busy && onToggleKeepScreenOn != null,
            switchTag = "settings_keep_screen_on"
        )

        SettingsRowDivider()

        SettingsSwitchRow(
            title = stringResource(R.string.settings_reader_comfort_smart_fit_title),
            subtitle = stringResource(R.string.settings_reader_comfort_smart_fit_subtitle),
            checked = settings.pdfSmartFitEnabled,
            onCheckedChange = { enabled -> onToggleSmartFit?.invoke(enabled) },
            enabled = !busy && onToggleSmartFit != null,
            switchTag = "settings_smart_fit"
        )
    }
}

@Composable
private fun SettingsPaperTintTiles(
    selected: PdfPaperTint,
    enabled: Boolean,
    onSelect: (PdfPaperTint) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tileShape = RoundedCornerShape(GazetteMetrics.chipRadius)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // Equal tile heights even when one label wraps to two lines at 360dp English.
            .height(IntrinsicSize.Min)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(
            SettingsReaderComfortPolicy.PAPER_TINT_TILE_GAP_DP.dp
        )
    ) {
        SettingsReaderComfortPolicy.PAPER_TINT_ORDER.forEach { tint ->
            val isSelected = tint == selected
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    // Four tiles must stay real touch targets (>= 48dp) on the narrowest phones.
                    .heightIn(min = 48.dp)
                    .widthIn(min = 48.dp)
                    .clip(tileShape)
                    .background(
                        color = if (isSelected) colors.primaryContainer else colors.surfaceVariant,
                        shape = tileShape
                    )
                    .border(
                        width = if (isSelected) 2.dp else 1.dp,
                        color = if (isSelected) colors.primary else colors.outline,
                        shape = tileShape
                    )
                    .selectable(
                        selected = isSelected,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { onSelect(tint) }
                    )
                    .testTag(SettingsReaderComfortPolicy.paperTintTag(tint))
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(Color(tint.pageSheetSurfaceArgb))
                        .border(1.dp, colors.outline, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(Color(tint.inkArgb))
                    )
                }
                Text(
                    text = stringResource(SettingsReaderComfortPolicy.paperTintLabelRes(tint)),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isSelected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/**
 * The "Theme" row and its dialog. The choice is a local appearance preference, so it applies on
 * tap without confirmation; the dialog state stays inside this row to keep the screen's own
 * composition unchanged apart from the single callback.
 */
@Composable
private fun SettingsThemeRow(
    selected: ThemeMode,
    onSelect: (ThemeMode) -> Unit
) {
    var showDialog by remember { mutableStateOf(false) }
    SettingsChoiceRow(
        title = stringResource(R.string.settings_theme_title),
        subtitle = stringResource(SettingsThemeSelection.labelRes(selected)),
        enabled = true,
        onClick = { showDialog = true }
    )
    if (showDialog) {
        ThemeModeDialog(
            selected = selected,
            onSelect = { mode ->
                showDialog = false
                onSelect(mode)
            },
            onDismiss = { showDialog = false }
        )
    }
}

/**
 * The three theme choices. Selecting one applies immediately, so the dialog closes before the
 * change and has no confirm button; cancelling or dismissing keeps the current mode.
 */
@Composable
private fun ThemeModeDialog(
    selected: ThemeMode,
    onSelect: (ThemeMode) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.settings_theme_title),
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
                SettingsThemeSelection.options().forEach { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(1.dp))
                            .background(if (mode == selected) colors.onSurface else Color.Transparent)
                            .selectable(
                                selected = mode == selected,
                                role = Role.RadioButton,
                                onClick = { onSelect(mode) }
                            )
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = mode == selected,
                            colors = RadioButtonDefaults.colors(
                                selectedColor = colors.background,
                                unselectedColor = colors.onSurfaceVariant
                            ),
                            onClick = null
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(SettingsThemeSelection.labelRes(mode)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (mode == selected) colors.background else colors.onSurface
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_theme_cancel))
            }
        }
    )
}
