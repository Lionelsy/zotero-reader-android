package io.github.lionelsy.zoteroreader.ui.settings

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState
import io.github.lionelsy.zoteroreader.ui.sidebar.SyncCopy
import io.github.lionelsy.zoteroreader.ui.sidebar.UiCopy
import io.github.lionelsy.zoteroreader.ui.sidebar.UiTerms
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.ui.theme.tabular

@Stable
internal class SettingsZoteroKeyState internal constructor() {
    var zoteroKeyInput by mutableStateOf("")
    // A submitted Key stays in the field until the validation it started reports Success: an
    // error, a pending account switch or a cancelled one leaves it there to be edited and retried.
    // The submission remembers the state it started from, so a Success that was already on screen
    // when this screen opened (returning from elsewhere) never wipes text being typed, while a
    // repeated submit of the same Key clears again although its Success object equals the previous
    // one. The decision itself is `zoteroKeySubmissionStep`; it does not need Compose to observe
    // the intermediate Validating state, so a validation that succeeds before a frame still clears.
    var keySubmissionPending by mutableStateOf(false)
    var keySubmissionStartedFrom by mutableStateOf<ZoteroKeyValidationUiState?>(null)

    fun beginSubmission(currentState: ZoteroKeyValidationUiState) {
        keySubmissionPending = true
        keySubmissionStartedFrom = currentState
    }
}

@Composable
internal fun rememberSettingsZoteroKeyState(
    keyValidationState: ZoteroKeyValidationUiState
): SettingsZoteroKeyState {
    val state = remember { SettingsZoteroKeyState() }
    LaunchedEffect(keyValidationState, state.keySubmissionPending, state.keySubmissionStartedFrom) {
        if (!state.keySubmissionPending) return@LaunchedEffect
        when (zoteroKeySubmissionStep(state.keySubmissionStartedFrom, keyValidationState)) {
            ZoteroKeySubmissionStep.KeepWaiting -> Unit
            ZoteroKeySubmissionStep.KeepInput -> {
                state.keySubmissionPending = false
                state.keySubmissionStartedFrom = null
            }
            ZoteroKeySubmissionStep.ClearInput -> {
                state.zoteroKeyInput = ""
                state.keySubmissionPending = false
                state.keySubmissionStartedFrom = null
            }
        }
    }
    return state
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsZoteroSection(
    settings: AppSettingsSnapshot,
    syncProgress: SyncProgress,
    syncState: SyncStateEntity?,
    keyValidationState: ZoteroKeyValidationUiState,
    busy: Boolean,
    firstSection: Boolean,
    appStrings: AppStrings,
    keyState: SettingsZoteroKeyState,
    zoteroKeyFocus: FocusRequester,
    context: Context,
    openExternalUrl: (String) -> Unit,
    onValidateAndSaveZoteroKey: (String) -> Unit,
    onSyncIncremental: () -> Unit,
    onRequestRefetchAll: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    SettingsCard(
        icon = Icons.Rounded.Key,
        title = stringResource(R.string.settings_zotero_card_title),
        measuredForm = true,
        firstSection = firstSection,
        subtitle = stringResource(R.string.settings_zotero_card_subtitle)
    ) {
        // Masked Saved Key Banner (NEVER shows plaintext)
        if (settings.hasZoteroApiKey) {
            Surface(
                shape = RectangleShape,
                color = colors.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = settings.zoteroUsername?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.settings_zotero_account_fallback),
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.onSurface
                            )
                            val idAndMask = buildString {
                                if (!settings.zoteroUserId.isNullOrBlank()) {
                                    append("User ID: ${settings.zoteroUserId}  ·  ")
                                }
                                append("Key: ${settings.maskedZoteroApiKey}")
                            }
                            Text(
                                text = idAndMask,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = colors.onSurfaceVariant
                            )
                        }

                        if (settings.zoteroReadOnlyVerified) {
                            StatusPillBadge(
                                label = stringResource(R.string.settings_zotero_badge_read_only_verified),
                                icon = Icons.Rounded.Shield,
                                iconTint = extended.cachedBadgeIcon,
                                bgColor = extended.cachedBadgeBg
                            )
                        }
                    }

                    // Gentle security advisory if key has write access
                    val keyHasWriteWarning = !settings.zoteroReadOnlyVerified ||
                        (keyValidationState is ZoteroKeyValidationUiState.Success &&
                            keyValidationState.hasWriteAccess)

                    if (keyHasWriteWarning) {
                        Surface(
                            shape = RectangleShape,
                            color = extended.warningBg,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.WarningAmber,
                                    contentDescription = null,
                                    tint = extended.warningText,
                                    modifier = Modifier
                                        .padding(top = 1.dp)
                                        .size(16.dp)
                                )
                                Text(
                                    text = stringResource(R.string.settings_zotero_key_write_warning),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = extended.warningText
                                )
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        // Paste New API Key Input + Verify & Save Button
        val isValidating = keyValidationState is ZoteroKeyValidationUiState.Validating
        val canChangeApiKey = !isValidating && !syncProgress.isRunning && !busy

        OutlinedTextField(
            value = keyState.zoteroKeyInput,
            onValueChange = { keyState.zoteroKeyInput = it },
            enabled = canChangeApiKey,
            label = {
                Text(
                    text = if (settings.hasZoteroApiKey) {
                        stringResource(R.string.settings_zotero_key_label_change)
                    } else {
                        stringResource(R.string.settings_zotero_key_label_paste)
                    },
                    style = MaterialTheme.typography.labelMedium
                )
            },
            placeholder = {
                Text(
                    text = stringResource(R.string.settings_zotero_key_placeholder),
                    style = MaterialTheme.typography.bodySmall
                )
            },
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
                .focusRequester(zoteroKeyFocus)
                .semantics { password() }
        )

        Spacer(modifier = Modifier.height(6.dp))

        // Direct link to where a read-only Key is created (first-run guide target).
        Surface(
            shape = RectangleShape,
            color = colors.surfaceContainerLow,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RectangleShape)
                .clickable { openExternalUrl(UiTerms.ZOTERO_KEYS_URL) }
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Text(
                    text = stringResource(R.string.settings_get_key_link),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.primary,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(13.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        SecurityNoticeBadge(
            icon = Icons.Rounded.Shield,
            text = stringResource(R.string.settings_zotero_key_storage_note)
        )

        if (syncProgress.isRunning && !isValidating) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.settings_zotero_key_busy),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant
            )
        }

        if (keyValidationState is ZoteroKeyValidationUiState.Error) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = keyValidationState.message,
                style = MaterialTheme.typography.labelSmall,
                color = colors.error
            )
        }

        // A Key without note scope syncs an empty "全部笔记"; say so before the user
        // spends a sync wondering where the notes went.
        val missingNotesScope = keyValidationState is ZoteroKeyValidationUiState.Success &&
            keyValidationState.canReadLibrary &&
            !keyValidationState.canReadNotes
        if (missingNotesScope) {
            Spacer(modifier = Modifier.height(6.dp))
            Surface(
                shape = RectangleShape,
                color = extended.warningBg,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = extended.warningText,
                        modifier = Modifier
                            .padding(top = 1.dp)
                            .size(16.dp)
                    )
                    Text(
                        text = stringResource(R.string.settings_zotero_key_missing_notes_scope),
                        style = MaterialTheme.typography.labelSmall,
                        color = extended.warningText
                    )
                }
            }
        }

        if (syncProgress.isRunning) {
            Spacer(modifier = Modifier.height(8.dp))
            val fraction = SyncCopy.progressFraction(syncProgress)
            if (fraction != null) {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = colors.primary,
                    trackColor = colors.primaryContainer
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = colors.primary,
                    trackColor = colors.primaryContainer
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            SettingsSyncProgressLine(
                text = SyncCopy.progressLine(
                    progress = syncProgress,
                    hasSyncedBefore = (syncState?.lastSyncTimestamp ?: 0L) > 0L,
                    strings = appStrings
                )
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Button(
                onClick = {
                    val candidate = keyState.zoteroKeyInput.trim()
                    if (candidate.isNotEmpty()) {
                        keyState.beginSubmission(keyValidationState)
                        onValidateAndSaveZoteroKey(candidate)
                        // The Key stays in the field until the result comes back, so
                        // a rejected one can be corrected; the clipboard copy is
                        // still dropped now rather than when the field is cleared.
                        clearClipboardIfMatches(context, candidate)
                    } else {
                        onValidateAndSaveZoteroKey("")
                    }
                },
                enabled = canChangeApiKey,
                shape = RoundedCornerShape(1.dp),
                colors = settingsActionColors()
            ) {
                if (isValidating) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        color = if (canChangeApiKey) colors.background else colors.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                // The button says what is actually happening: verifying the Key, or
                // storing it after the user confirmed an account switch.
                val validatingLabel =
                    (keyValidationState as? ZoteroKeyValidationUiState.Validating)?.label
                Text(
                    text = validatingLabel
                        ?: stringResource(R.string.settings_zotero_key_verify_action),
                    style = MaterialTheme.typography.labelLarge
                )
            }

            if (settings.hasZoteroApiKey) {
                OutlinedButton(
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = colors.onSurface,
                        disabledContentColor = colors.onSurfaceVariant
                    ),
                    onClick = onSyncIncremental,
                    enabled = !syncProgress.isRunning && !busy,
                    shape = RoundedCornerShape(1.dp),
                    border = BorderStroke(1.dp, extended.inputBorder)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Sync,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        stringResource(R.string.settings_zotero_sync_now),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }

        // After a successful validation, point at the one action that makes the
        // library usable; the first run needs minutes, with a foreground service.
        if (keyValidationState is ZoteroKeyValidationUiState.Success) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.settings_key_verified_next),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant
            )
            if ((syncState?.lastSyncTimestamp ?: 0L) == 0L) {
                Text(
                    text = stringResource(R.string.settings_first_sync_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant
                )
            }
        }

        // Sync Stats Footer
        if (settings.hasZoteroApiKey) {
            val hasEverSynced = (syncState?.lastSyncTimestamp ?: 0L) > 0L
            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)
            Spacer(modifier = Modifier.height(10.dp))

            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                // The re-fetch block used to take its intrinsic width: the
                // two-line English hint measured the whole card and left the
                // sync counts with no width. Stack the block below the counts
                // when the row is narrow or the text is large; otherwise split
                // the width explicitly so both sides always keep some.
                val stack = syncFooterStacks(
                    availableWidthDp = maxWidth.value,
                    fontScale = LocalDensity.current.fontScale
                )
                if (stack) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ZoteroSyncCounts(
                            hasEverSynced = hasEverSynced,
                            syncState = syncState,
                            strings = appStrings,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (hasEverSynced) {
                            ZoteroRefetchBlock(
                                enabled = !syncProgress.isRunning && !busy,
                                onRequestRefetchAll = onRequestRefetchAll,
                                hintMaxLines = 3,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                } else if (hasEverSynced) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ZoteroSyncCounts(
                            hasEverSynced = true,
                            syncState = syncState,
                            strings = appStrings,
                            modifier = Modifier.weight(0.55f)
                        )
                        ZoteroRefetchBlock(
                            enabled = !syncProgress.isRunning && !busy,
                            onRequestRefetchAll = onRequestRefetchAll,
                            hintMaxLines = 2,
                            modifier = Modifier.weight(0.45f),
                            horizontalAlignment = Alignment.End
                        )
                    }
                } else {
                    ZoteroSyncCounts(
                        hasEverSynced = false,
                        syncState = syncState,
                        strings = appStrings,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

/** Left half of the sync footer: what was synced and when, plus the last error. */
@Composable
private fun ZoteroSyncCounts(
    hasEverSynced: Boolean,
    syncState: SyncStateEntity?,
    strings: AppStrings,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier = modifier) {
        Text(
            text = if (hasEverSynced) {
                pluralStringResource(
                    R.plurals.settings_zotero_sync_count,
                    syncState?.totalItemsSynced ?: 0,
                    UiCopy.formatCount(syncState?.totalItemsSynced ?: 0)
                )
            } else {
                stringResource(R.string.settings_zotero_never_synced)
            },
            style = MaterialTheme.typography.labelMedium.tabular(),
            color = colors.onSurface
        )
        if (hasEverSynced) {
            Text(
                text = stringResource(
                    R.string.settings_sync_last_synced,
                    UiCopy.relativeTimeLabel(
                        syncState!!.lastSyncTimestamp,
                        strings = strings
                    )
                ),
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = colors.onSurfaceVariant
            )
        }
        val lastError = syncState?.lastError
        if (!lastError.isNullOrBlank()) {
            Text(
                text = lastError,
                style = MaterialTheme.typography.labelSmall,
                color = colors.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Right half of the sync footer: the full re-fetch action and its hint. The button only asks for
 * confirmation; the screen runs [onSyncFull] after the user confirms the dialog.
 */
@Composable
private fun ZoteroRefetchBlock(
    enabled: Boolean,
    onRequestRefetchAll: () -> Unit,
    hintMaxLines: Int,
    modifier: Modifier = Modifier,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier = modifier, horizontalAlignment = horizontalAlignment) {
        TextButton(
            onClick = onRequestRefetchAll,
            colors = settingsTextActionColors(),
            enabled = enabled
        ) {
            Text(
                text = stringResource(R.string.settings_sync_full_again),
                style = MaterialTheme.typography.labelMedium
            )
        }
        Text(
            text = stringResource(R.string.settings_sync_full_hint),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            maxLines = hintMaxLines,
            overflow = TextOverflow.Ellipsis
        )
    }
}
