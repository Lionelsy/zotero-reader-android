package io.github.lionelsy.zoteroreader.ui.transfer

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.UNLIMITED_CACHE_LIMIT_BYTES
import io.github.lionelsy.zoteroreader.ui.detail.formatBytes
import io.github.lionelsy.zoteroreader.ui.pdf.TranslationDownloadScope
import io.github.lionelsy.zoteroreader.ui.pdf.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme

/**
 * Shared bottom confirmation card for list multi-select and collection prefetch. Policy pills
 * update the plan after a short debounce in the ViewModel and never start a download by
 * themselves: only an explicit tap on "Start download" does.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BatchDownloadConfirmCard(
    state: BatchDownloadConfirmState,
    onSelectScope: (TranslationDownloadScope) -> Unit,
    onSelectFormatPreference: (TranslationFormatPreference) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    confirmEnabled: Boolean = true
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val plan = state.plan
    val unlimited = plan.cacheLimitBytes <= 0L ||
        plan.cacheLimitBytes >= UNLIMITED_CACHE_LIMIT_BYTES
    val showFormatPills = plan.optionSummary.scope != TranslationDownloadScope.ALL_PDFS &&
        (plan.optionSummary.formatChoiceRelevant ||
            state.formatPreference != TranslationFormatPreference.MONO_FIRST)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("batch_confirm_card"),
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 0.dp, bottomEnd = 0.dp),
        color = colors.surface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(
                thickness = DockedBottomBarPolicy.TOP_DIVIDER_DP.dp,
                color = extended.hairlineDivider
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.batch_confirm_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface,
                            modifier = Modifier.semantics { heading() }
                        )
                        Text(
                            text = state.sourceLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.batch_confirm_action_cancel),
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                if (state.updating) {
                    Text(
                        text = stringResource(R.string.batch_confirm_updating),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.primary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                }

                Text(
                    text = stringResource(
                        R.string.batch_confirm_selected_summary,
                        plan.selectedPaperCount,
                        plan.papersToDownload,
                        plan.filesToDownload
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface
                )

                if (plan.papersWithoutTranslation > 0 ||
                    plan.papersAmbiguous > 0 ||
                    plan.papersAlreadyOffline > 0
                ) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = stringResource(
                            R.string.batch_confirm_skipped_summary,
                            plan.papersWithoutTranslation,
                            plan.papersAmbiguous,
                            plan.papersAlreadyOffline
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }

                if (plan.downloadTargets.isEmpty() && !state.updating) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.batch_confirm_summary_no_files),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))

                val budgetText = if (unlimited) {
                    stringResource(
                        R.string.batch_confirm_budget_unlimited,
                        formatBytes(plan.estimatedDownloadBytes),
                        formatBytes(plan.currentCacheBytes)
                    )
                } else {
                    stringResource(
                        R.string.batch_confirm_budget,
                        formatBytes(plan.estimatedDownloadBytes),
                        formatBytes(plan.currentCacheBytes),
                        formatBytes(plan.cacheLimitBytes)
                    )
                }
                Text(
                    text = budgetText,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )

                if (plan.exceedsCacheLimit) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = colors.errorContainer
                    ) {
                        Text(
                            text = stringResource(
                                R.string.batch_confirm_budget_exceeded,
                                formatBytes(plan.availableCacheBytes)
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                        )
                    }
                }

                if (plan.unavailableInLocalFolder > 0) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(
                            R.string.batch_confirm_local_unavailable,
                            plan.unavailableInLocalFolder
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error
                    )
                }

                if (state.formatPreference == TranslationFormatPreference.BOTH &&
                    plan.optionSummary.scope != TranslationDownloadScope.ALL_PDFS
                ) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.batch_confirm_format_both_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }

                state.errorMessage?.let { message ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.batch_confirm_scope_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurface
                )
                Spacer(modifier = Modifier.height(4.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ScopePill(
                        text = stringResource(R.string.batch_confirm_scope_translations_only),
                        selected = state.scope == TranslationDownloadScope.TRANSLATIONS_ONLY,
                        onClick = { onSelectScope(TranslationDownloadScope.TRANSLATIONS_ONLY) },
                        tag = "batch_confirm_scope_translations_only"
                    )
                    ScopePill(
                        text = stringResource(R.string.batch_confirm_scope_fallback_original),
                        selected = state.scope == TranslationDownloadScope.FALLBACK_TO_ORIGINAL,
                        onClick = { onSelectScope(TranslationDownloadScope.FALLBACK_TO_ORIGINAL) },
                        tag = "batch_confirm_scope_fallback_original"
                    )
                    ScopePill(
                        text = stringResource(R.string.batch_confirm_scope_all_pdfs),
                        selected = state.scope == TranslationDownloadScope.ALL_PDFS,
                        onClick = { onSelectScope(TranslationDownloadScope.ALL_PDFS) },
                        tag = "batch_confirm_scope_all_pdfs"
                    )
                }

                if (showFormatPills) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.batch_confirm_format_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ScopePill(
                            text = stringResource(R.string.batch_confirm_format_mono_first),
                            selected = state.formatPreference == TranslationFormatPreference.MONO_FIRST,
                            onClick = { onSelectFormatPreference(TranslationFormatPreference.MONO_FIRST) },
                            tag = "batch_confirm_format_mono_first"
                        )
                        ScopePill(
                            text = stringResource(R.string.batch_confirm_format_dual_first),
                            selected = state.formatPreference == TranslationFormatPreference.DUAL_FIRST,
                            onClick = { onSelectFormatPreference(TranslationFormatPreference.DUAL_FIRST) },
                            tag = "batch_confirm_format_dual_first"
                        )
                        ScopePill(
                            text = stringResource(R.string.batch_confirm_format_both),
                            selected = state.formatPreference == TranslationFormatPreference.BOTH,
                            onClick = { onSelectFormatPreference(TranslationFormatPreference.BOTH) },
                            tag = "batch_confirm_format_both"
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("batch_confirm_cancel")
                    ) {
                        Text(stringResource(R.string.batch_confirm_action_cancel))
                    }
                    Spacer(modifier = Modifier.size(4.dp))
                    Button(
                        onClick = onConfirm,
                        enabled = confirmEnabled && state.canStart,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("batch_confirm_start")
                    ) {
                        Text(stringResource(R.string.batch_confirm_action_start))
                    }
                }
            }
        }
    }
}

@Composable
private fun ScopePill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String? = null
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .then(if (tag != null) Modifier.testTag(tag) else Modifier),
        shape = CircleShape,
        color = if (selected) colors.primaryContainer else colors.surfaceVariant
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
        )
    }
}
