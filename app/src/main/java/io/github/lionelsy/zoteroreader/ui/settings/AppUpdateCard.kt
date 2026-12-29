package io.github.lionelsy.zoteroreader.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckFailure
import io.github.lionelsy.zoteroreader.ui.UpdateCheckUiState
import io.github.lionelsy.zoteroreader.ui.rememberAppStrings
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.ui.theme.tabular

/**
 * The status sentence of the "Version and updates" card, one per [UpdateCheckUiState]; null
 * until a check has run in this process.
 *
 * Every sentence comes from a resource, so it follows the app's language (system or per-app),
 * and the only thing taken from the check is what [UpdateCheckUiState] carries: a version in its
 * canonical text and a fixed failure detail. Nothing here repeats text a server sent.
 */
internal object UpdateCheckCopy {

    fun status(state: UpdateCheckUiState, strings: AppStrings): String? = when (state) {
        UpdateCheckUiState.Idle -> null
        UpdateCheckUiState.Checking -> strings[R.string.settings_update_state_checking]
        is UpdateCheckUiState.UpToDate -> strings.format(R.string.settings_update_state_up_to_date, state.version)
        is UpdateCheckUiState.Available -> strings.format(R.string.settings_update_state_available, state.version)
        is UpdateCheckUiState.Failed -> when (state.reason) {
            AppUpdateCheckFailure.OFFLINE ->
                strings.format(R.string.settings_update_state_failed_offline, state.detail)
            AppUpdateCheckFailure.RATE_LIMITED ->
                strings.format(R.string.settings_update_state_failed_rate_limited, state.detail)
            AppUpdateCheckFailure.NO_RELEASE -> strings[R.string.settings_update_state_failed_no_release]
            AppUpdateCheckFailure.SERVER_ERROR ->
                strings.format(R.string.settings_update_state_failed_server, state.detail)
            AppUpdateCheckFailure.UNEXPECTED ->
                strings.format(R.string.settings_update_state_failed_unexpected, state.detail)
        }
    }

    /**
     * The page the second button opens: the release that was found, otherwise the list of all
     * releases. Empty when the host wired no page, and then the button is disabled.
     */
    fun targetPage(state: UpdateCheckUiState, releasesPageUrl: String): String =
        (state as? UpdateCheckUiState.Available)?.releasePageUrl ?: releasesPageUrl
}

/**
 * Body of the "Version and updates" card: the result of the last manual check, a button
 * that runs another one, and a button that opens the releases page in the browser. Only the button
 * starts a check; nothing here checks, downloads or installs on its own. The download
 * and the install are the browser's and the system installer's; this card only reads.
 *
 * The two buttons sit in a `FlowRow`, so a narrow window or a large font stacks them instead of
 * squeezing either label. Nothing here has a fixed width, so it needs no width model of the kind
 * `SettingsScreen.kt` keeps for its rows.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AppUpdateCardContent(
    state: UpdateCheckUiState,
    releasesPageUrl: String,
    modifier: Modifier = Modifier,
    onCheck: () -> Unit,
    onOpenUrl: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val status = UpdateCheckCopy.status(state, rememberAppStrings())
    val checking = state is UpdateCheckUiState.Checking
    val targetPage = UpdateCheckCopy.targetPage(state, releasesPageUrl)

    Column(modifier = modifier.fillMaxWidth()) {
        if (status != null) {
            Text(
                text = status,
                style = MaterialTheme.typography.bodyMedium.tabular(),
                color = when (state) {
                    is UpdateCheckUiState.Failed -> colors.error
                    is UpdateCheckUiState.Available -> colors.primary
                    else -> colors.onSurface
                },
                // The result replaces the sentence in place; a blind user must hear it without
                // finding the line again. Polite: it never interrupts the button that was pressed.
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            OutlinedButton(
                onClick = onCheck,
                enabled = !checking,
                modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                shape = RoundedCornerShape(1.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = colors.onSurface,
                    disabledContentColor = colors.onSurfaceVariant
                ),
                border = BorderStroke(1.dp, extended.inputBorder)
            ) {
                if (checking) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text(
                    text = stringResource(R.string.settings_update_action_check),
                    style = MaterialTheme.typography.labelMedium
                )
            }
            TextButton(
                onClick = { onOpenUrl(targetPage) },
                enabled = targetPage.isNotBlank(),
                modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                shape = RoundedCornerShape(1.dp),
                colors = ButtonDefaults.textButtonColors(disabledContentColor = colors.onSurfaceVariant)
            ) {
                Text(
                    text = stringResource(R.string.settings_update_action_releases),
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = stringResource(R.string.settings_update_hint),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant
        )
    }
}
