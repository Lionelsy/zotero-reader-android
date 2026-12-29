package io.github.lionelsy.zoteroreader.ui.sidebar

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.rememberAppStrings
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.GazetteSectionRule
import io.github.lionelsy.zoteroreader.ui.theme.GazetteType
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.ui.theme.tabular

/**
 * First-run guide shown in place of the empty library list until the first successful sync.
 *
 * It lays out the three ways to start reading with an explicit hierarchy instead of implying one
 * fixed sequence:
 * 1. Zotero library and notes via a read-only API Key (required, primary button, emphasized
 *    container) — "connect Zotero, then sync" is the move a first-run user must make first;
 * 2. original PDFs already on the phone through a SAF folder (optional),
 * 3. PDFs streamed from OneDrive after the user supplies their own Azure Client ID (optional).
 *
 * Paths 2 and 3 each render their own status and their own recovery action. The legacy
 * [isOneDriveReady] flag means "at least one PDF source is ready" (OneDrive OR local folder), so
 * it is never read as OneDrive completion: a true value leaves an unresolved source at
 * [PdfSourceState.Unknown], and only the explicit per-source inputs below can say "connected".
 *
 * Each path's 前提 / 点击后 / 失败时 (prerequisite / where the tap lands / recovery) sit in a
 * collapsed help section, so a narrow screen keeps the primary action near the top instead of
 * pushing it below three paragraphs. The card hides itself once the first sync lands (the caller
 * hides it when `hasEverSynced` turns true).
 *
 * Stateless apart from the per-path help expansion: every input is a parameter. It lives in
 * `ui.sidebar` only because of the parallel write-scope boundary; it is hosted by the list pane.
 * The list already owns the double masthead rule. This inset uses one paper surface (capped width,
 * content-level scrolling) so unfolded screens simply centre a narrower column instead of
 * stretching the reading measure.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FirstRunGuideCard(
    hasZoteroConfigured: Boolean,
    isOneDriveReady: Boolean,
    syncProgress: SyncProgress,
    onSyncClick: () -> Unit,
    onOpenSettingsForZoteroKey: (() -> Unit)?,
    onOpenExternalUrl: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSettingsForOneDrive: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    // Host hint (false/null = never synced); only affects the progress caption wording.
    hasEverSynced: Boolean = false,
    // Per-source truth, optional for compatibility with hosts that only know the combined
    // [isOneDriveReady] flag. Null means "not resolved": combined==false proves the source is
    // not configured, combined==true proves nothing about either source individually.
    localFolderStatus: LocalMirrorStatus? = null,
    oneDriveSignedIn: Boolean? = null,
    oneDriveClientIdConfigured: Boolean? = null,
    oneDriveSignInPending: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val isSyncing = syncProgress.isRunning
    val strings: AppStrings = rememberAppStrings()

    // Never copy the combined flag into one path: OneDrive's status comes only from its own
    // sign-in inputs, and the local folder's status only from its own readability probe.
    val localPdfStatus = FirstRunGuideCopy.localFolderStatus(
        status = localFolderStatus ?: if (isOneDriveReady) null else LocalMirrorStatus.Disabled,
        strings = strings
    )
    val oneDrivePdfStatus = FirstRunGuideCopy.oneDriveStatus(
        signedIn = oneDriveSignedIn ?: if (isOneDriveReady) null else false,
        clientIdConfigured = oneDriveClientIdConfigured,
        signInPending = oneDriveSignInPending,
        strings = strings
    )

    // Scrolling sits on the content (not the container): a short card is centred while a tall
    // one (small screens / large fonts) still scrolls — no BoxWithConstraints / SubcomposeLayout.
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = GazetteMetrics.margin, vertical = 19.dp)
                .widthIn(max = 520.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                shape = RectangleShape,
                color = colors.surface,
                border = BorderStroke(1.dp, extended.hairlineDivider),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Surface(
                            shape = RectangleShape,
                            color = colors.primaryContainer,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                                    contentDescription = null,
                                    tint = colors.primary,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = stringResource(R.string.guide_title),
                            style = GazetteType.masthead,
                            color = colors.onSurface,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.guide_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = stringResource(R.string.sidebar_first_run_guide_intro),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }

                    Spacer(modifier = Modifier.height(18.dp))

                    // Path 1 — the required move: connect Zotero (read-only API Key), then sync.
                    // The tinted container plus the filled button keep this visually above the
                    // two optional PDF sources.
                    Surface(
                        shape = RectangleShape,
                        color = colors.primaryContainer.copy(alpha = 0.32f),
                        border = BorderStroke(1.dp, colors.primary),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp)) {
                            GuidePath(
                                icon = Icons.Rounded.Key,
                                done = hasZoteroConfigured,
                                doneLabel = if (hasEverSynced) {
                                    stringResource(R.string.sidebar_first_run_guide_zotero_done_synced)
                                } else {
                                    stringResource(R.string.sidebar_first_run_guide_zotero_done_key_saved)
                                },
                                required = !hasZoteroConfigured,
                                title = stringResource(R.string.first_run_path_zotero_title),
                                summary = stringResource(R.string.first_run_path_zotero_body),
                                facts = FirstRunGuideCopy.zoteroFacts(strings)
                            ) {
                                if (!hasZoteroConfigured) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Button(
                                            onClick = {
                                                val open = onOpenSettingsForZoteroKey
                                                if (open != null) open() else onOpenSettings()
                                            },
                                            modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                                            shape = RoundedCornerShape(1.dp),
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = colors.primary,
                                                contentColor = colors.onPrimary
                                            )
                                        ) {
                                            Text(
                                                text = stringResource(R.string.guide_step1_action),
                                                style = MaterialTheme.typography.labelLarge
                                            )
                                        }
                                        TextButton(onClick = { onOpenExternalUrl(UiTerms.ZOTERO_KEYS_URL) }) {
                                            Text(
                                                text = stringResource(R.string.guide_step1_help),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = colors.primary
                                            )
                                        }
                                    }
                                } else {
                                    val fraction = SyncCopy.progressFraction(syncProgress)
                                    if (isSyncing) {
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
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Text(
                                            text = SyncCopy.progressLine(
                                                progress = syncProgress,
                                                hasSyncedBefore = hasEverSynced,
                                                strings = strings
                                            ),
                                            style = MaterialTheme.typography.labelSmall.tabular(),
                                            color = colors.primary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    } else {
                                        Text(
                                            text = stringResource(R.string.sidebar_first_run_guide_zotero_sync_ready),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSurfaceVariant
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(if (isSyncing) 4.dp else 8.dp))
                                    Button(
                                        onClick = onSyncClick,
                                        enabled = !isSyncing,
                                        modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                                        shape = RoundedCornerShape(1.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = colors.primary,
                                            contentColor = colors.onPrimary,
                                            disabledContainerColor = colors.surfaceVariant,
                                            disabledContentColor = colors.onSurfaceVariant
                                        )
                                    ) {
                                        Text(
                                            text = stringResource(R.string.sidebar_term_sync_now),
                                            style = MaterialTheme.typography.labelLarge
                                        )
                                    }
                                }
                            }
                        }
                    }

                    GuidePathDivider()

                    // Path 2 — original PDFs already on the phone, via the SAF folder picker.
                    // The badge and status line come from the folder's own probe; a ready OneDrive
                    // never marks this path connected (and vice versa).
                    GuidePath(
                        icon = Icons.Rounded.FolderOpen,
                        title = stringResource(R.string.first_run_path_local_title),
                        summary = stringResource(R.string.first_run_path_local_body),
                        facts = FirstRunGuideCopy.localFolderFacts(strings),
                        status = localPdfStatus
                    ) {
                        OutlinedButton(
                            modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                            onClick = onOpenSettings,
                            shape = RoundedCornerShape(1.dp),
                            border = BorderStroke(
                                1.dp,
                                if (localPdfStatus.needsAttention) {
                                    extended.warningBorder
                                } else {
                                    extended.inputBorder
                                }
                            ),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = if (localPdfStatus.needsAttention) {
                                    extended.warningText
                                } else {
                                    colors.primary
                                }
                            )
                        ) {
                            Text(
                                text = localPdfStatus.actionLabel,
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }

                    GuidePathDivider()

                    // Path 3 — OneDrive PDFs, after the user supplies their own Client ID.
                    // Never marked done from [isOneDriveReady]: that flag also covers a local
                    // folder, and "some PDF source is ready" is not "OneDrive connected".
                    GuidePath(
                        icon = Icons.Rounded.Cloud,
                        title = stringResource(R.string.first_run_path_onedrive_title),
                        summary = stringResource(R.string.first_run_path_onedrive_body),
                        facts = FirstRunGuideCopy.oneDriveFacts(strings),
                        status = oneDrivePdfStatus
                    ) {
                        OutlinedButton(
                            modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                            onClick = onOpenSettingsForOneDrive ?: onOpenSettings,
                            shape = RoundedCornerShape(1.dp),
                            border = BorderStroke(
                                1.dp,
                                if (oneDrivePdfStatus.needsAttention) {
                                    extended.warningBorder
                                } else {
                                    extended.inputBorder
                                }
                            ),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = if (oneDrivePdfStatus.needsAttention) {
                                    extended.warningText
                                } else {
                                    colors.primary
                                }
                            )
                        ) {
                            Text(
                                text = oneDrivePdfStatus.actionLabel,
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(18.dp))

                    // Unofficial-client disclaimer: the app talks to Zotero and Microsoft APIs but
                    // is not affiliated with either project.
                    Surface(
                        shape = RectangleShape,
                        color = colors.background,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = null,
                                tint = colors.onSurfaceVariant,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = stringResource(R.string.first_run_unofficial_notice),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.sidebar_first_run_guide_footer),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

@Composable
private fun GuidePathDivider() {
    GazetteSectionRule(Modifier.padding(top = GazetteMetrics.sectionGap, bottom = 9.dp))
}

/**
 * One path: a 28dp square icon badge, a title with a state pill, a short summary, the path's own
 * status line, its actions, and finally the collapsed 前提 / 点击后 / 失败时 help.
 *
 * Actions sit before the help so a narrow screen never pushes the primary move below three
 * paragraphs. [status] is null only for the required Zotero path, whose pill comes from
 * [done]/[required]; optional paths pass their own [PdfSourceStatus]. [doneLabel] must be
 * non-blank whenever [done] is true (the pill and the check's contentDescription show it).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GuidePath(
    icon: ImageVector,
    title: String,
    summary: String,
    facts: GuidePathFacts,
    done: Boolean = false,
    doneLabel: String = "",
    required: Boolean = false,
    status: PdfSourceStatus? = null,
    actions: @Composable ColumnScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    var helpExpanded by rememberSaveable { mutableStateOf(false) }

    val connected = status?.connected == true
    val attention = status?.needsAttention == true
    // Only the optional PDF paths carry a [status] (the required Zotero path passes null, see the
    // KDoc). An optional path that is not configured yet must still say "可选": taking
    // `status.badge` unconditionally made the optional badge unreachable and labelled both PDF
    // paths as if they were required steps.
    val optional = status != null
    val unconfiguredOptional = optional &&
        (status?.state == PdfSourceState.NotConfigured || status?.state == PdfSourceState.Unknown)

    val badgeBackground = when {
        done -> colors.primaryContainer
        status == null -> colors.primary
        attention -> extended.warningBg
        connected -> colors.primaryContainer
        else -> colors.surfaceVariant
    }
    val badgeContent = when {
        done -> colors.primary
        status == null -> colors.onPrimary
        attention -> extended.warningText
        connected -> colors.primary
        else -> colors.onSurfaceVariant
    }
    val badgeOptional = stringResource(R.string.sidebar_first_run_guide_badge_optional)
    val pillText = when {
        unconfiguredOptional -> badgeOptional
        status != null -> status.badge
        done -> doneLabel
        required -> stringResource(R.string.sidebar_first_run_guide_badge_required)
        else -> badgeOptional
    }
    val pillBackground = when {
        attention -> extended.warningBg
        status != null -> if (connected) colors.primaryContainer else colors.surfaceVariant
        done || required -> colors.primaryContainer
        else -> colors.surfaceVariant
    }
    val pillContent = when {
        attention -> extended.warningText
        status != null -> if (connected) colors.primary else colors.onSurfaceVariant
        done || required -> colors.primary
        else -> colors.onSurfaceVariant
    }
    val badgeIcon = when {
        done || connected -> Icons.Rounded.Check
        attention -> Icons.Rounded.WarningAmber
        else -> icon
    }
    val badgeDescription = when {
        done -> doneLabel
        connected || attention -> status?.badge
        else -> null
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .background(badgeBackground),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = badgeIcon,
                contentDescription = badgeDescription,
                tint = badgeContent,
                modifier = Modifier.size(16.dp)
            )
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // A long heading keeps the whole line; its status can wrap to a new one.
            FlowRow(
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = title,
                    style = GazetteType.section,
                    color = colors.onSurface
                )
                Surface(
                    shape = RoundedCornerShape(GazetteMetrics.chipRadius),
                    color = pillBackground
                ) {
                    Text(
                        text = pillText,
                        style = MaterialTheme.typography.labelSmall,
                        color = pillContent,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
            if (status != null) {
                val statusColor = when (status.state) {
                    PdfSourceState.Connected -> extended.cachedBadgeText
                    PdfSourceState.NeedsAttention -> extended.warningText
                    else -> colors.onSurfaceVariant
                }
                val statusIcon = when (status.state) {
                    PdfSourceState.Connected -> Icons.Rounded.CheckCircle
                    PdfSourceState.NeedsAttention -> Icons.Rounded.WarningAmber
                    else -> Icons.Rounded.Info
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = statusIcon,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = status.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor
                    )
                }
            }
            actions()
            // The three facts stay one tap away; collapsed by default so the action above is
            // what a first-run user sees first on a narrow screen.
            TextButton(
                modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                onClick = { helpExpanded = !helpExpanded },
                contentPadding = PaddingValues(0.dp)
            ) {
                Text(
                    text = if (helpExpanded) {
                        stringResource(R.string.sidebar_first_run_guide_help_toggle_expanded)
                    } else {
                        stringResource(R.string.sidebar_first_run_guide_help_toggle_collapsed)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary
                )
                Icon(
                    imageVector = if (helpExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(16.dp)
                )
            }
            if (helpExpanded) {
                GuideFact(
                    label = stringResource(R.string.sidebar_first_run_guide_fact_label_prerequisite),
                    text = facts.prerequisite
                )
                GuideFact(
                    label = stringResource(R.string.sidebar_first_run_guide_fact_label_entry),
                    text = facts.entry
                )
                GuideFact(
                    label = stringResource(R.string.sidebar_first_run_guide_fact_label_recovery),
                    text = facts.recovery
                )
            }
        }
    }
}

/** One labelled fact; the label keeps the primary colour and stays inline when text wraps. */
@Composable
private fun GuideFact(label: String, text: String) {
    val colors = MaterialTheme.colorScheme
    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(color = colors.primary, fontWeight = FontWeight.SemiBold)) {
                append(label)
                append("  ")
            }
            append(text)
        },
        style = MaterialTheme.typography.bodySmall,
        color = colors.onSurfaceVariant
    )
}
