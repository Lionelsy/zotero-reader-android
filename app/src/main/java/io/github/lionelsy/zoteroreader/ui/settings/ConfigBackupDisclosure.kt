package io.github.lionelsy.zoteroreader.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.backup.BackupPassphraseStrength
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchCopy
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme

/**
 * What the export and import dialogs of the configuration backup say about the file.
 *
 * A backup is a credential file (`ConfigBackupManager.capture`): the Zotero API Key, the OneDrive
 * Client ID with its long-lived refresh token, account labels and a few reading preferences. Since
 * schema version 2 an export can also carry the local reading progress (read marks and last read
 * times, PDF page positions and total pages, and the collapsed/pinned group keys) — keys, numbers
 * and booleans only, never titles or note text. The export writes that progress into the encrypted
 * file, and the system picker decides where the file goes: a copy saved to a cloud drive leaves
 * the device. The encryption only protects it as well as the passphrase does, so the dialogs say
 * plainly what is inside and what a leaked file allows, instead of stopping at "encrypted".
 *
 * Both dialogs state the same facts in the same words, so neither can drift into describing the
 * file as more or less sensitive than the other.
 */
internal object ConfigBackupDisclosureCopy {
    /**
     * What an import changes. Must stay truthful: a backup from another Zotero account does clear
     * the previous account's local data, and that only after the confirmation that follows.
     *
     * The warning title, the facts about the file, the advice and the export inventory are read
     * with `stringResource` at the dialog: they are single sentences shown by a Composable, so
     * they live in `strings_settings.xml`.
     */
    fun importEffects(strings: AppStrings): String = strings.format(
        R.string.settings_backup_import_effects,
        ZoteroAccountSwitchCopy.clearedLocalData(strings)
    )
}

/**
 * Wording of the real-time passphrase strength hint shown under the export passphrase field.
 * Kept here so the Compose dialog and the JVM copy tests expand the same resource sentences.
 */
internal object ConfigBackupPassphraseCopy {
    fun strengthHint(strength: BackupPassphraseStrength, strings: AppStrings): String =
        when (strength) {
            BackupPassphraseStrength.WEAK -> strings.format(
                R.string.settings_backup_passphrase_strength_weak,
                ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
            )
            BackupPassphraseStrength.FAIR -> strings[R.string.settings_backup_passphrase_strength_fair]
            BackupPassphraseStrength.STRONG ->
                strings[R.string.settings_backup_passphrase_strength_strong]
        }
}

/**
 * The warning both backup dialogs open with: the file holds long-lived credentials. It is drawn as
 * a warning rather than as the dialog's grey body text because the consequences of a leaked file
 * are invisible from the card's "加密备份" wording.
 *
 * The state is carried by an icon and by the text itself, never by the tint alone.
 */
@Composable
internal fun ConfigBackupSecretWarning(
    title: String,
    facts: String,
    advice: String
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = extended.warningBg,
        border = BorderStroke(1.dp, extended.warningBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = extended.warningText,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(18.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = extended.warningText
                )
                Text(
                    text = facts,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurface
                )
                Text(
                    text = advice,
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                    color = colors.onSurface
                )
            }
        }
    }
}
