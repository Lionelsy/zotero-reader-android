package io.github.lionelsy.zoteroreader.ui.settings

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.ui.MainViewModel
import io.github.lionelsy.zoteroreader.ui.detail.formatBytes
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.GazetteType
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.ui.theme.tabular
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Stable
internal class SettingsDiagnosticsState internal constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val clipboard: ClipboardManager
) {
    var lastCrashReport by mutableStateOf<String?>(null) // sanitized
    var crashReportLoaded by mutableStateOf(false) // first prepare finished or failed
    var crashReportExpanded by mutableStateOf(false)
    var displayNonFatals by mutableStateOf(emptyList<String>()) // sanitized
    var diagnosticsExportText by mutableStateOf("") // sanitized export text
    var diagnosticsGeneration by mutableStateOf(0) // bumped on clear to drop stale prepares
    var techDetailsExpanded by mutableStateOf(false)

    fun copyCrashReport(crashText: String, appStrings: AppStrings, onCopyFeedback: (String) -> Unit) {
        clipboard.setText(AnnotatedString(crashText))
        onCopyFeedback(appStrings[R.string.settings_crash_copy_feedback])
    }

    fun clearCrashReport(appStrings: AppStrings, onCopyFeedback: (String) -> Unit) {
        scope.launch {
            withContext(Dispatchers.IO) { SafeCrashRecorder.clearLastCrash(context) }
            diagnosticsGeneration += 1
            lastCrashReport = null
            crashReportExpanded = false
            diagnosticsExportText = SettingsDiagnosticsCopy.exportTextFromSanitized(
                displayNonFatals = displayNonFatals,
                crashOrNull = null,
                strings = appStrings
            )
            onCopyFeedback(appStrings[R.string.settings_crash_clear_feedback])
        }
    }

    fun copyDiagnosticsExport(appStrings: AppStrings, onCopyFeedback: (String) -> Unit) {
        if (diagnosticsExportText.isNotEmpty()) {
            clipboard.setText(AnnotatedString(diagnosticsExportText))
            onCopyFeedback(appStrings[R.string.settings_diagnostics_copy_feedback])
        }
    }
}

@Composable
internal fun rememberSettingsDiagnosticsState(
    context: Context,
    appStrings: AppStrings,
    clipboard: ClipboardManager,
    coroutineScope: CoroutineScope
): SettingsDiagnosticsState {
    val state = remember {
        SettingsDiagnosticsState(
            context = context,
            scope = coroutineScope,
            clipboard = clipboard
        )
    }
    LaunchedEffect(context, state.techDetailsExpanded) {
        // First open (crashReportLoaded=false) always prepares; expanding refreshes through the
        // same path; collapsing after a completed load does not read again.
        if (!state.techDetailsExpanded && state.crashReportLoaded) return@LaunchedEffect
        val requestGeneration = state.diagnosticsGeneration
        val prepared = try {
            withContext(Dispatchers.IO) {
                val rawNonFatals = SafeCrashRecorder.getRecentNonFatals()
                val rawCrash = SafeCrashRecorder.readLastCrashRaw(context)
                val secrets = SafeCrashRecorder.extraSecretsForDisplay() // exactly one resolution per prepare
                SettingsDiagnosticsCopy.prepare(rawNonFatals, rawCrash, appStrings, secrets)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        if (requestGeneration != state.diagnosticsGeneration) return@LaunchedEffect // cleared meanwhile: drop stale result
        if (prepared != null) {
            state.displayNonFatals = prepared.displayEntries
            state.lastCrashReport = prepared.crashReport
            state.diagnosticsExportText = prepared.exportText
        } else {
            state.displayNonFatals = emptyList()
            state.lastCrashReport = null
            state.diagnosticsExportText = ""
        }
        state.crashReportLoaded = true
    }
    return state
}

@Composable
internal fun SettingsCrashDiagnosticsBanner(
    crashText: String,
    state: SettingsDiagnosticsState,
    appStrings: AppStrings,
    onCopyFeedback: (String) -> Unit
) {
    CrashDiagnosticsCard(
        reportText = crashText,
        expanded = state.crashReportExpanded,
        onToggleExpand = { state.crashReportExpanded = !state.crashReportExpanded },
        onCopyReport = { state.copyCrashReport(crashText, appStrings, onCopyFeedback) },
        onClearReport = { state.clearCrashReport(appStrings, onCopyFeedback) }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsLocalCacheSection(
    settings: AppSettingsSnapshot,
    cacheStats: CacheStats,
    busy: Boolean,
    onUpdateCacheLimit: (Long) -> Unit,
    onRequestClearCache: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    SettingsCard(
        icon = Icons.Rounded.Storage,
        title = stringResource(R.string.settings_local_cache_title),
        measuredForm = true,
        subtitle = stringResource(R.string.settings_local_cache_subtitle)
    ) {
        // Cache Usage Visualization
        val isUnlimited = settings.cacheLimitBytes >= MainViewModel.UNLIMITED_CACHE_BYTES
        val usedFraction = if (isUnlimited || settings.cacheLimitBytes <= 0L) {
            0f
        } else {
            (cacheStats.totalBytes.toFloat() / settings.cacheLimitBytes.toFloat()).coerceIn(0f, 1f)
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = stringResource(R.string.settings_cache_usage_title),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onSurface
            )
            val limitDisplay = if (isUnlimited) {
                stringResource(R.string.settings_cache_limit_unlimited)
            } else {
                formatBytes(settings.cacheLimitBytes)
            }
            Text(
                text = pluralStringResource(
                    R.plurals.settings_cache_usage_value,
                    cacheStats.fileCount,
                    formatBytes(cacheStats.totalBytes),
                    limitDisplay,
                    cacheStats.fileCount
                ),
                style = MaterialTheme.typography.labelMedium.tabular(),
                color = colors.secondary
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        LinearProgressIndicator(
            progress = { if (isUnlimited) 0.08f.takeIf { cacheStats.totalBytes > 0L } ?: 0f else usedFraction },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RectangleShape),
            color = if (usedFraction > 0.88f) colors.tertiary else colors.secondary,
            trackColor = colors.surfaceVariant
        )

        Spacer(modifier = Modifier.height(12.dp))

        Text(
            text = stringResource(R.string.settings_cache_limit_title),
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(6.dp))

        // Segmented Cache Limit Picker. Five fixed equal columns left "Unlimited"
        // ~55dp at 360dp and split/overflowed it at 200% text, so the column count
        // now comes from the measured widest label and the options flow into as
        // many equal-width rows as that needs.
        Surface(
            shape = RoundedCornerShape(GazetteMetrics.chipRadius),
            color = colors.surfaceVariant,
            modifier = Modifier.fillMaxWidth()
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(3.dp)
            ) {
                val optionStyle = MaterialTheme.typography.labelSmall.tabular()
                val optionLabels = CACHE_LIMIT_OPTIONS.map { option ->
                    if (option.labelRes != null) {
                        stringResource(option.labelRes!!)
                    } else {
                        option.label.orEmpty()
                    }
                }
                // Measured in SemiBold, the weight the selected option is painted
                // in: it is a little wider than the Normal weight of the others, and
                // a column count taken from the narrower one could still wrap.
                val measureStyle = optionStyle.copy(fontWeight = FontWeight.SemiBold)
                val widestLabelWidthDp =
                    rememberedWidestTextWidthDp(optionLabels, measureStyle)
                val columns = cacheLimitColumnCount(maxWidth.value, widestLabelWidthDp)
                val optionWidth = cacheLimitOptionWidthDp(maxWidth.value, columns).dp
                FlowRow(
                    modifier = Modifier.fillMaxWidth().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(CACHE_LIMIT_OPTION_GAP_DP.dp),
                    verticalArrangement = Arrangement.spacedBy(CACHE_LIMIT_OPTION_GAP_DP.dp)
                ) {
                    CACHE_LIMIT_OPTIONS.forEachIndexed { index, option ->
                        val selected = isCacheLimitOptionSelected(settings.cacheLimitBytes, option)
                        Box(
                            modifier = Modifier
                                .width(optionWidth)
                                // 48dp: a segmented option is a real control, and
                                // `selectable` exposes the checked state to TalkBack
                                // (the old background/weight-only cue was silent).
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(1.dp))
                                .background(if (selected) colors.onSurface else Color.Transparent)
                                .selectable(
                                    selected = selected,
                                    enabled = !busy,
                                    role = Role.RadioButton,
                                    onClick = { onUpdateCacheLimit(option.bytes) }
                                )
                                .padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = optionLabels[index],
                                style = optionStyle.copy(
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                ),
                                color = if (selected) colors.background else colors.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        OutlinedButton(
            onClick = onRequestClearCache,
            enabled = !busy,
            shape = RoundedCornerShape(1.dp),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = colors.error,
                disabledContentColor = colors.onSurfaceVariant
            ),
            border = BorderStroke(1.dp, colors.error),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                imageVector = Icons.Rounded.DeleteOutline,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                stringResource(R.string.settings_clear_cache_action),
                style = MaterialTheme.typography.labelMedium
            )
        }
    }
}

@Composable
internal fun SettingsSecurityStatusSection(
    settings: AppSettingsSnapshot,
    syncState: SyncStateEntity?,
    appStrings: AppStrings,
    busy: Boolean,
    diagnosticsState: SettingsDiagnosticsState,
    onCopyFeedback: (String) -> Unit,
    onRequestClearCredentials: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    SettingsCard(
        icon = Icons.Rounded.Shield,
        title = stringResource(R.string.settings_security_status_title),
        measuredForm = true,
        subtitle = stringResource(R.string.settings_security_status_subtitle)
    ) {
        // Security Overview & Keystore Encryption Status Box
        Surface(
            shape = RectangleShape,
            color = if (settings.isSecureStorageAvailable) {
                extended.cachedBadgeBg
            } else {
                extended.warningBg
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = if (settings.isSecureStorageAvailable) Icons.Rounded.Lock else Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = if (settings.isSecureStorageAvailable) extended.cachedBadgeText else extended.warningText,
                        modifier = Modifier.size(18.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = when {
                                settings.isSecureStorageAvailable && settings.isStrongBoxBackedKeystore ->
                                    stringResource(R.string.settings_security_strongbox_enabled)
                                settings.isSecureStorageAvailable && settings.isHardwareBackedKeystore ->
                                    stringResource(R.string.settings_security_hardware_enabled)
                                settings.isSecureStorageAvailable ->
                                    stringResource(R.string.settings_security_software_enabled)
                                else ->
                                    stringResource(R.string.settings_security_unavailable)
                            },
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = if (settings.isSecureStorageAvailable) extended.cachedBadgeText else extended.warningText
                        )
                        Text(
                            text = when {
                                settings.isSecureStorageAvailable && settings.isStrongBoxBackedKeystore ->
                                    stringResource(R.string.settings_security_strongbox_detail)
                                settings.isSecureStorageAvailable && settings.isHardwareBackedKeystore ->
                                    stringResource(R.string.settings_security_hardware_detail)
                                settings.isSecureStorageAvailable ->
                                    stringResource(R.string.settings_security_software_detail)
                                else ->
                                    stringResource(R.string.settings_security_initialization_failed)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)

                val zoteroPosture = when {
                    !settings.hasZoteroApiKey ->
                        stringResource(R.string.settings_posture_zotero_unconfigured)
                    settings.zoteroReadOnlyVerified ->
                        stringResource(R.string.settings_posture_zotero_read_only_verified)
                    else ->
                        stringResource(R.string.settings_posture_zotero_write_access)
                }
                val oneDrivePosture = when {
                    !settings.hasOneDriveToken ->
                        stringResource(R.string.settings_posture_onedrive_disconnected)
                    settings.oneDriveScopeStatus == OneDriveScopeStatus.VERIFIED_READ_ONLY ->
                        stringResource(R.string.settings_posture_onedrive_read_only_verified)
                    settings.oneDriveScopeStatus == OneDriveScopeStatus.WRITE_DETECTED ->
                        stringResource(R.string.settings_posture_onedrive_write_detected)
                    else ->
                        stringResource(R.string.settings_posture_onedrive_unverified)
                }

                SecurityPostureRow(label = "Zotero Key", value = zoteroPosture)
                SecurityPostureRow(
                    label = stringResource(R.string.settings_posture_onedrive_label),
                    value = oneDrivePosture
                )
                SecurityPostureRow(
                    label = stringResource(R.string.settings_posture_note_isolation_label),
                    value = stringResource(R.string.settings_posture_note_isolation_value)
                )
                SecurityPostureRow(
                    label = stringResource(R.string.settings_posture_network_label),
                    value = stringResource(R.string.settings_posture_network_value)
                )

                // Raw sync version and storage diagnostics are maintenance details;
                // keep them behind a disclosure so the panel stays readable.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(GazetteMetrics.chipRadius))
                        .clickable { diagnosticsState.techDetailsExpanded = !diagnosticsState.techDetailsExpanded }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.settings_tech_details),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = if (diagnosticsState.techDetailsExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
                androidx.compose.animation.AnimatedVisibility(visible = diagnosticsState.techDetailsExpanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SecurityPostureRow(
                            label = stringResource(R.string.settings_sync_version_label),
                            value = "v${syncState?.libraryVersion ?: 0L}"
                        )
                        SecurityPostureRow(
                            label = stringResource(R.string.settings_storage_diagnostics),
                            value = settings.secureStorageError
                                ?: stringResource(
                                    if (settings.isSecureStorageAvailable) {
                                        R.string.settings_security_storage_ok
                                    } else {
                                        R.string.settings_security_storage_memory_only
                                    }
                                )
                        )
                        SecurityPostureRow(
                            label = stringResource(R.string.settings_diagnostics_non_fatal_title),
                            value = SettingsDiagnosticsCopy.nonFatalSummary(
                                diagnosticsState.displayNonFatals,
                                appStrings
                            )
                        )
                        if (diagnosticsState.displayNonFatals.isNotEmpty()) {
                            Surface(
                                shape = RectangleShape,
                                color = colors.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                SelectionContainer {
                                    Text(
                                        text = diagnosticsState.displayNonFatals.joinToString("\n"),
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontFamily = FontFamily.Monospace
                                        ),
                                        color = colors.onSurfaceVariant,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(10.dp)
                                    )
                                }
                            }
                        }
                        if (diagnosticsState.displayNonFatals.isNotEmpty() || !diagnosticsState.lastCrashReport.isNullOrBlank()) {
                            TextButton(
                                onClick = {
                                    diagnosticsState.copyDiagnosticsExport(appStrings, onCopyFeedback)
                                }
                            ) {
                                Text(stringResource(R.string.settings_diagnostics_copy_action))
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        OutlinedButton(
            onClick = onRequestClearCredentials,
            enabled = !busy,
            shape = RoundedCornerShape(1.dp),
            border = BorderStroke(1.dp, colors.error),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = colors.error,
                disabledContentColor = colors.onSurfaceVariant
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                stringResource(R.string.settings_clear_all_action),
                style = MaterialTheme.typography.labelMedium
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CrashDiagnosticsCard(
    reportText: String,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onCopyReport: () -> Unit,
    onClearReport: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors

    Surface(
        shape = RectangleShape,
        color = extended.warningBg,
        border = BorderStroke(1.dp, extended.warningBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = RectangleShape,
                    color = colors.surface,
                    modifier = Modifier.size(34.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.BugReport,
                            contentDescription = null,
                            tint = extended.warningText,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_crash_title),
                        style = GazetteType.section,
                        modifier = Modifier.semantics { heading() },
                        color = extended.warningText
                    )
                    Text(
                        text = stringResource(R.string.settings_crash_subtitle),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant
                    )
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedButton(
                    onClick = onToggleExpand,
                    shape = RoundedCornerShape(1.dp),
                    border = BorderStroke(1.dp, extended.warningBorder),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = extended.warningText,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (expanded) {
                            stringResource(R.string.settings_crash_collapse)
                        } else {
                            stringResource(R.string.settings_crash_expand)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = extended.warningText
                    )
                }

                Button(
                    onClick = onCopyReport,
                    shape = RoundedCornerShape(1.dp),
                    colors = settingsActionColors(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        stringResource(R.string.settings_crash_copy),
                        style = MaterialTheme.typography.labelMedium
                    )
                }

                TextButton(onClick = onClearReport) {
                    Text(
                        text = stringResource(R.string.settings_crash_clear),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.error
                    )
                }
            }

            androidx.compose.animation.AnimatedVisibility(visible = expanded) {
                Surface(
                    shape = RectangleShape,
                    color = colors.surface,
                    border = BorderStroke(1.dp, extended.inputBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                text = reportText,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = FontFamily.Monospace
                                ),
                                color = colors.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}
