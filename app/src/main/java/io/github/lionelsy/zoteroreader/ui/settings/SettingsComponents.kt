package io.github.lionelsy.zoteroreader.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppLanguage
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.GazetteSectionRule
import io.github.lionelsy.zoteroreader.ui.theme.GazetteType
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.ui.theme.tabular

@Composable
internal fun SettingsCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    firstSection: Boolean = false,
    measuredForm: Boolean = false,
    content: @Composable () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors

    // Preserve the existing 34dp per-side budget for the measured forms. In particular
    // a 360dp pane still has 292dp for backup actions, the sync footer and badge layout.
    val inset = if (measuredForm) 34.dp - GazetteMetrics.margin else 4.dp
    Column(modifier = modifier.fillMaxWidth().background(colors.background)) {
        if (!firstSection) GazetteSectionRule()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = if (firstSection) 0.dp else 9.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = GazetteType.section,
                    color = colors.onBackground,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = extended.gazetteMeta
                )
            }
            Icon(icon, contentDescription = null, tint = colors.primary, modifier = Modifier.size(18.dp))
        }
        SettingsRowDivider()
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = inset).padding(top = 8.dp)) {
            content()
        }
    }
}

@Composable
internal fun SettingsRowDivider() {
    HorizontalDivider(thickness = GazetteMetrics.hairline, color = ZoteroStudyTheme.extendedColors.hairlineDivider)
}

@Composable
internal fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    switchTag: String? = null
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = colors.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            modifier = Modifier.then(
                if (switchTag != null) Modifier.testTag(switchTag) else Modifier
            ),
            colors = SwitchDefaults.colors(
                checkedThumbColor = colors.onPrimary,
                checkedTrackColor = colors.primary,
                uncheckedTrackColor = colors.surfaceVariant,
                uncheckedThumbColor = colors.onSurfaceVariant,
                uncheckedBorderColor = colors.outline,
                disabledCheckedTrackColor = colors.onSurfaceVariant,
                disabledCheckedThumbColor = colors.background,
                disabledUncheckedTrackColor = colors.surfaceVariant,
                disabledUncheckedThumbColor = colors.onSurfaceVariant,
                disabledUncheckedBorderColor = colors.outline
            )
        )
    }
}

/**
 * The "App language" row. It is a navigation row rather than a switch because the choice lives
 * in the system ([io.github.lionelsy.zoteroreader.util.appLanguage]); on Android 12 and below it
 * is not clickable, but the subtitle still explains why and that the app follows the system.
 */
@Composable
internal fun SettingsLanguageRow(
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    SettingsChoiceRow(
        title = title,
        subtitle = subtitle,
        enabled = enabled,
        onClick = onClick
    )
}

/**
 * The shared navigation row used by the appearance rows (language, theme): a 48dp target with
 * a title, the current value as subtitle and a trailing chevron while clickable.
 */
@Composable
internal fun SettingsChoiceRow(
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val keyStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    val valueStyle = MaterialTheme.typography.labelLarge.tabular()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = GazetteMetrics.touch)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        BoxWithConstraints(Modifier.weight(1f)) {
            val stack = securityPostureValueStacks(
                availableWidthDp = maxWidth.value,
                labelWidthDp = rememberedTextWidthDp(title, keyStyle),
                valueWidthDp = rememberedTextWidthDp(subtitle, valueStyle)
            )
            if (stack) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, style = keyStyle, color = colors.onBackground)
                    Text(subtitle, style = valueStyle, color = colors.onSurfaceVariant)
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, style = keyStyle, color = colors.onBackground)
                    Spacer(Modifier.weight(1f))
                    Text(subtitle, style = valueStyle, color = colors.onSurfaceVariant)
                }
            }
        }
        if (enabled) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@StringRes
internal fun appLanguageLabelRes(language: AppLanguage): Int = when (language) {
    AppLanguage.SYSTEM -> R.string.settings_language_follow_system
    AppLanguage.SIMPLIFIED_CHINESE -> R.string.settings_language_chinese_simplified
    AppLanguage.ENGLISH -> R.string.settings_language_english
}

@Composable
internal fun StatusPillBadge(
    label: String,
    icon: ImageVector,
    iconTint: Color,
    bgColor: Color
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(GazetteMetrics.chipRadius),
        color = bgColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(13.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onSurface
            )
        }
    }
}

@Composable
internal fun SecurityNoticeBadge(
    icon: ImageVector,
    text: String
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RectangleShape,
        color = colors.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(14.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant
            )
        }
    }
}

/**
 * Measures [text] as a single unwrapped line and remembers the result until the text, its style,
 * the density/font scale, the layout direction or the measurer changes. Callers still decide how
 * to lay out the label from the live available width.
 */
@Composable
internal fun rememberedTextWidthDp(text: String, style: TextStyle): Float {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val textMeasurer = rememberTextMeasurer()
    return remember(text, style, density, layoutDirection, textMeasurer) {
        with(density) {
            textMeasurer.measure(
                text = AnnotatedString(text),
                style = style,
                softWrap = false,
                maxLines = 1
            ).size.width.toDp().value
        }
    }
}

/**
 * Widest single-line label among [labels], measured together inside one [remember] block so a
 * recomposition with unchanged inputs reuses the result.
 */
@Composable
internal fun rememberedWidestTextWidthDp(labels: List<String>, style: TextStyle): Float {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val textMeasurer = rememberTextMeasurer()
    return remember(labels, style, density, layoutDirection, textMeasurer) {
        with(density) {
            labels.maxOf { label ->
                textMeasurer.measure(
                    text = AnnotatedString(label),
                    style = style,
                    softWrap = false,
                    maxLines = 1
                ).size.width.toDp().value
            }
        }
    }
}

@Composable
internal fun SecurityPostureRow(
    label: String,
    value: String
) {
    val colors = MaterialTheme.colorScheme
    val labelStyle = MaterialTheme.typography.labelSmall
    val valueStyle = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium)
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        // The English write-scope value needs ~270dp and used to be capped to one line inside the
        // ~200dp that "Sign out" and the sharing row left for it, so the recommendation was
        // ellipsized away. Give the value its own line when it cannot share one with the label.
        val stack = securityPostureValueStacks(
            availableWidthDp = maxWidth.value,
            labelWidthDp = rememberedTextWidthDp(label, labelStyle),
            valueWidthDp = rememberedTextWidthDp(value, valueStyle)
        )
        if (stack) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = label,
                    style = labelStyle,
                    color = colors.onSurfaceVariant
                )
                Text(
                    text = value,
                    style = valueStyle,
                    color = colors.onSurface
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = label,
                    style = labelStyle,
                    color = colors.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(SECURITY_POSTURE_LABEL_GAP_DP.dp))
                Text(
                    text = value,
                    style = valueStyle,
                    color = colors.onSurface
                )
            }
        }
    }
}

@Composable
internal fun settingsActionColors(destructive: Boolean = false): ButtonColors = with(MaterialTheme.colorScheme) {
    ButtonDefaults.buttonColors(
        containerColor = if (destructive) error else onSurface,
        contentColor = if (destructive) onError else background,
        disabledContainerColor = surfaceVariant,
        disabledContentColor = onSurfaceVariant
    )
}

@Composable
internal fun settingsTextActionColors(destructive: Boolean = false): ButtonColors = with(MaterialTheme.colorScheme) {
    ButtonDefaults.textButtonColors(
        contentColor = if (destructive) error else primary,
        disabledContentColor = onSurfaceVariant
    )
}

@Composable
internal fun editorialTextFieldColors(): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = MaterialTheme.colorScheme.primary,
    unfocusedBorderColor = ZoteroStudyTheme.extendedColors.inputBorder,
    unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    focusedLabelColor = MaterialTheme.colorScheme.primary,
    focusedContainerColor = MaterialTheme.colorScheme.surface,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
    disabledBorderColor = ZoteroStudyTheme.extendedColors.inputBorder,
    disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    disabledTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
    disabledPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant
)

/**
 * The failure line of the config-backup dialog. It changes while the dialog stays open (a wrong
 * passphrase, an unreadable file), so it is a polite live region: TalkBack re-reads it without the
 * user having to swipe back to the line.
 */
@Composable
internal fun BackupErrorText(message: String) {
    Text(
        text = message,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    )
}

/**
 * The progress sentence of the Zotero card while a sync runs. It is the same sentence as the list's
 * sync strip, but the strip is not on screen while Settings is, so this copy is a polite live
 * region of its own: TalkBack re-reads each new stage without the user finding the line again.
 */
@Composable
internal fun SettingsSyncProgressLine(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.tabular(),
        color = MaterialTheme.colorScheme.primary,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    )
}

internal fun clearClipboardIfMatches(context: Context, submittedSecret: String) {
    if (submittedSecret.isBlank()) return
    runCatching {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = manager.primaryClip ?: return
        if (clip.itemCount <= 0) return
        val clipText = clip.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
        if (clipboardMatchesSubmittedSecret(clipText, submittedSecret)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                manager.clearPrimaryClip()
            } else {
                manager.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        }
    }
}
