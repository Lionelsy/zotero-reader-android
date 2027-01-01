package io.github.lionelsy.zoteroreader.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error as semanticsError
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OAuthConstants
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.ui.SystemPickerLaunchResult
import io.github.lionelsy.zoteroreader.ui.launchSystemPicker
import io.github.lionelsy.zoteroreader.ui.sidebar.FirstRunGuideCopy
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun SettingsOneDriveSection(
    settings: AppSettingsSnapshot,
    oneDriveAccount: OneDriveAccountInfo,
    appStrings: AppStrings,
    busy: Boolean,
    state: SettingsOneDriveState,
    clipboard: ClipboardManager,
    oneDriveFocusRequester: BringIntoViewRequester,
    clientIdFocusRequester: FocusRequester,
    clientIdBringIntoView: BringIntoViewRequester,
    pasteCallbackFocusRequester: FocusRequester,
    pasteCallbackBringIntoView: BringIntoViewRequester,
    onPasteOneDriveCallback: ((String) -> Unit)?,
    onCopyFeedback: (String) -> Unit,
    onUpdateLocalMirrorPath: (String) -> Unit,
    oneDriveSignInPending: Boolean,
    oneDriveAuthBrowserLabel: String?,
    onCancelOneDriveSignIn: (() -> Unit)?,
    onSwitchOneDriveBrowser: (() -> Unit)?,
    onRequestSignOut: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    // The local folder is a PDF source of its own, not a sub-state of OneDrive. Show its probe
    // result in the collapsed row so a broken grant is visible without expanding the section.
    val localFolderPdfStatus = FirstRunGuideCopy.localFolderStatus(
        status = state.mirrorStatus,
        strings = appStrings
    )

    val trimmedClientId = state.clientIdInput.trim()
    val clientIdFormatInvalid =
        trimmedClientId.isNotEmpty() && !AZURE_CLIENT_ID_PATTERN.matches(trimmedClientId)
    val clientIdErrorText = when {
        state.showClientIdRequired && trimmedClientId.isEmpty() ->
            stringResource(R.string.settings_onedrive_client_id_required)
        (state.showClientIdRequired || state.clientIdTouched) && clientIdFormatInvalid ->
            stringResource(R.string.settings_onedrive_client_id_invalid)
        else -> null
    }

    val pastedCallbackTrimmed = state.pastedCallbackUrl.trim()
    val pastedCallbackError = when {
        pastedCallbackTrimmed.isEmpty() -> null
        !pastedCallbackTrimmed.startsWith(OAuthConstants.REDIRECT_URI, ignoreCase = true) ->
            stringResource(
                R.string.settings_onedrive_callback_invalid_prefix,
                OAuthConstants.REDIRECT_URI
            )
        !pastedCallbackTrimmed.contains("code=", ignoreCase = true) ->
            stringResource(R.string.settings_onedrive_callback_missing_code)
        !pastedCallbackTrimmed.contains("state=", ignoreCase = true) ->
            stringResource(R.string.settings_onedrive_callback_missing_state)
        else -> null
    }

    SettingsCard(
        icon = if (oneDriveAccount.isSignedIn || settings.hasOneDriveToken) {
            Icons.Rounded.CloudDone
        } else {
            Icons.Rounded.CloudOff
        },
        title = stringResource(R.string.settings_onedrive_card_title),
        measuredForm = true,
        subtitle = stringResource(R.string.settings_onedrive_card_subtitle),
        modifier = Modifier.bringIntoViewRequester(oneDriveFocusRequester)
    ) {
        val isSignedIn = oneDriveAccount.isSignedIn || settings.hasOneDriveToken
        val displayAccount = oneDriveAccount.email
            ?: settings.oneDriveAccountEmail
            ?: oneDriveAccount.displayName
            ?: settings.oneDriveAccountDisplayName

        // Account Status Box
        if (isSignedIn) {
            Surface(
                shape = RectangleShape,
                color = colors.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                // The badge and "Sign out" shared one row, so the badge only got
                // the width Sign out left (~200dp) and a long English label
                // wrapped into a tall block. Measure both: when they cannot share
                // a row, "Sign out" stays next to the account name and the badge
                // moves to its own full-width row.
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp)
                ) {
                    val badgeStyle = MaterialTheme.typography.labelSmall
                        .copy(fontWeight = FontWeight.SemiBold)
                    val signOutStyle = MaterialTheme.typography.labelMedium
                    val scopeBadgeLabel = when (settings.oneDriveScopeStatus) {
                        OneDriveScopeStatus.VERIFIED_READ_ONLY ->
                            stringResource(R.string.settings_onedrive_badge_read_only_verified)
                        OneDriveScopeStatus.WRITE_DETECTED ->
                            stringResource(R.string.settings_onedrive_badge_write_detected)
                        OneDriveScopeStatus.UNVERIFIED ->
                            stringResource(R.string.settings_onedrive_badge_unverified)
                    }
                    val signOutLabel = stringResource(R.string.settings_onedrive_sign_out)
                    val badgeWidthDp =
                        rememberedTextWidthDp(scopeBadgeLabel, badgeStyle) + STATUS_PILL_FIXED_WIDTH_DP
                    val signOutWidthDp =
                        signOutButtonWidthDp(rememberedTextWidthDp(signOutLabel, signOutStyle))
                    val badgeOwnRow = oneDriveBadgeNeedsOwnRow(
                        availableWidthDp = maxWidth.value,
                        badgeWidthDp = badgeWidthDp,
                        signOutWidthDp = signOutWidthDp
                    )
                    val accountName = displayAccount?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.settings_onedrive_account_fallback)
                    // The write-detected branch must stay rendered, not dropped,
                    // whenever the stored grant reports write scope, even though
                    // the app only reads.
                    val scopeBadge: @Composable () -> Unit = {
                        when (settings.oneDriveScopeStatus) {
                            OneDriveScopeStatus.VERIFIED_READ_ONLY -> {
                                StatusPillBadge(
                                    label = stringResource(R.string.settings_onedrive_badge_read_only_verified),
                                    icon = Icons.Rounded.CheckCircle,
                                    iconTint = extended.cachedBadgeIcon,
                                    bgColor = extended.cachedBadgeBg
                                )
                            }
                            OneDriveScopeStatus.WRITE_DETECTED -> {
                                StatusPillBadge(
                                    label = stringResource(R.string.settings_onedrive_badge_write_detected),
                                    icon = Icons.Rounded.WarningAmber,
                                    iconTint = extended.warningText,
                                    bgColor = extended.warningBg
                                )
                            }
                            OneDriveScopeStatus.UNVERIFIED -> {
                                StatusPillBadge(
                                    label = stringResource(R.string.settings_onedrive_badge_unverified),
                                    icon = Icons.Rounded.Shield,
                                    iconTint = colors.onSurfaceVariant,
                                    bgColor = colors.surfaceVariant
                                )
                            }
                        }
                    }
                    if (badgeOwnRow) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = accountName,
                                    style = MaterialTheme.typography.titleSmall
                                        .copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(
                                    colors = settingsTextActionColors(destructive = true),
                                    onClick = onRequestSignOut,
                                    enabled = !busy
                                ) {
                                    Text(
                                        text = signOutLabel,
                                        style = signOutStyle
                                    )
                                }
                            }
                            scopeBadge()
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = accountName,
                                    style = MaterialTheme.typography.titleSmall
                                        .copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                scopeBadge()
                            }

                            TextButton(
                                colors = settingsTextActionColors(destructive = true),
                                onClick = onRequestSignOut,
                                enabled = !busy
                            ) {
                                Text(
                                    text = signOutLabel,
                                    style = signOutStyle
                                )
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        val clientIdContentDescription =
            stringResource(R.string.settings_onedrive_client_id_content_description)
        OutlinedTextField(
            value = state.clientIdInput,
            onValueChange = state::onClientIdChanged,
            enabled = !busy,
            label = {
                Text(
                    stringResource(R.string.settings_onedrive_client_id_label),
                    style = MaterialTheme.typography.labelMedium
                )
            },
            placeholder = {
                Text(
                    stringResource(R.string.settings_onedrive_client_id_placeholder),
                    style = MaterialTheme.typography.bodySmall
                )
            },
            isError = clientIdErrorText != null,
            supportingText = {
                val errorText = clientIdErrorText
                if (errorText != null) {
                    Text(
                        text = errorText,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.error
                    )
                } else {
                    Text(
                        text = stringResource(R.string.settings_onedrive_client_id_help),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant
                    )
                }
            },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Ascii,
                imeAction = ImeAction.Done
            ),
            keyboardActions = KeyboardActions(onDone = { state.saveOneDriveConfig(false) }),
            singleLine = true,
            shape = RoundedCornerShape(GazetteMetrics.inputRadius),
            colors = editorialTextFieldColors(),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(clientIdFocusRequester)
                .bringIntoViewRequester(clientIdBringIntoView)
                .semantics {
                    contentDescription = clientIdContentDescription
                    clientIdErrorText?.let { semanticsError(it) }
                }
        )

        Spacer(modifier = Modifier.height(6.dp))

        SecurityNoticeBadge(
            icon = Icons.Rounded.Info,
            text = stringResource(R.string.settings_onedrive_client_id_not_secret)
        )

        Spacer(modifier = Modifier.height(6.dp))

        // Redirect URI helper with one-tap copy
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RectangleShape)
                .background(colors.surfaceContainerLow)
                .clickable {
                    clipboard.setText(AnnotatedString(OAuthConstants.REDIRECT_URI))
                    onCopyFeedback(
                        appStrings.format(
                            R.string.settings_onedrive_callback_copied,
                            OAuthConstants.REDIRECT_URI
                        )
                    )
                }
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(
                    R.string.settings_onedrive_redirect_uri_label,
                    OAuthConstants.REDIRECT_URI
                ),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = Icons.Rounded.ContentCopy,
                contentDescription = stringResource(
                    R.string.settings_onedrive_copy_callback_content_description
                ),
                tint = colors.primary,
                modifier = Modifier.size(14.dp)
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        OutlinedTextField(
            value = state.basePathInput,
            onValueChange = { state.basePathInput = it },
            enabled = !busy,
            label = {
                Text(
                    stringResource(R.string.settings_onedrive_base_path_label),
                    style = MaterialTheme.typography.labelMedium
                )
            },
            placeholder = { Text("Zotero/storage", style = MaterialTheme.typography.bodySmall) },
            singleLine = true,
            shape = RoundedCornerShape(GazetteMetrics.inputRadius),
            colors = editorialTextFieldColors(),
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(12.dp))

        // A flow row, not a row: the English button texts do not fit side by side on a
        // folded screen, and a Row would squeeze the second button into a sliver.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = state::submitOneDriveSignIn,
                enabled = !oneDriveSignInPending && !busy,
                shape = RoundedCornerShape(1.dp),
                colors = settingsActionColors()
            ) {
                Text(
                    text = if (isSignedIn) {
                        stringResource(R.string.settings_onedrive_sign_in_again)
                    } else {
                        stringResource(R.string.settings_onedrive_sign_in)
                    },
                    style = MaterialTheme.typography.labelLarge
                )
            }

            OutlinedButton(
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = colors.onSurface,
                    disabledContentColor = colors.onSurfaceVariant
                ),
                onClick = { state.saveOneDriveConfig(false) },
                enabled = !busy,
                shape = RoundedCornerShape(1.dp),
                border = BorderStroke(1.dp, extended.inputBorder)
            ) {
                Text(
                    stringResource(R.string.settings_onedrive_save_path),
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }

        if (oneDriveSignInPending) {
            Spacer(modifier = Modifier.height(6.dp))
            Surface(
                shape = RectangleShape,
                color = colors.surfaceContainerLow
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = stringResource(R.string.settings_onedrive_waiting_browser),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.primary
                    )
                    val browser = oneDriveAuthBrowserLabel?.takeIf { it.isNotBlank() }
                    Text(
                        text = if (browser != null) {
                            stringResource(R.string.settings_onedrive_browser_opened, browser)
                        } else {
                            stringResource(R.string.settings_onedrive_return_to_app_hint)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant
                    )
                    val cancel = onCancelOneDriveSignIn
                    val switchBrowser = onSwitchOneDriveBrowser
                    if (cancel != null || switchBrowser != null) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            if (switchBrowser != null) {
                                TextButton(onClick = switchBrowser) {
                                    Text(
                                        text = stringResource(R.string.settings_onedrive_switch_browser),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.primary
                                    )
                                }
                            }
                            if (cancel != null) {
                                TextButton(onClick = cancel) {
                                    Text(
                                        text = stringResource(R.string.settings_onedrive_cancel_waiting),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Fallback when the browser does not bounce back to the app after sign-in:
        // the user pastes the redirect URL and the host re-validates state + TTL.
        val pasteOneDriveCallback = onPasteOneDriveCallback
        if (pasteOneDriveCallback != null) {
            Spacer(modifier = Modifier.height(4.dp))
            TextButton(onClick = { state.togglePasteCallbackExpanded() }) {
                Text(
                    text = stringResource(R.string.settings_paste_callback_toggle),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary
                )
                Icon(
                    imageVector = if (state.pasteCallbackExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(16.dp)
                )
            }
            val pasteCallbackSupportingText: @Composable (() -> Unit)? =
                if (pastedCallbackError != null) {
                    {
                        Text(
                            text = pastedCallbackError,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.error
                        )
                    }
                } else {
                    null
                }
            androidx.compose.animation.AnimatedVisibility(visible = state.pasteCallbackExpanded) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val callbackFieldContentDescription =
                        stringResource(R.string.settings_onedrive_callback_content_description)
                    OutlinedTextField(
                        value = state.pastedCallbackUrl,
                        onValueChange = { state.pastedCallbackUrl = it },
                        enabled = !busy,
                        label = {
                            Text(
                                text = stringResource(R.string.settings_paste_callback_field),
                                style = MaterialTheme.typography.labelMedium
                            )
                        },
                        isError = pastedCallbackError != null,
                        supportingText = pasteCallbackSupportingText,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(onDone = { state.submitPastedCallback(pastedCallbackError) }),
                        singleLine = true,
                        shape = RoundedCornerShape(GazetteMetrics.inputRadius),
                        colors = editorialTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(pasteCallbackFocusRequester)
                            .bringIntoViewRequester(pasteCallbackBringIntoView)
                            .semantics {
                                contentDescription = callbackFieldContentDescription
                                // The URL carries a one-time OAuth code; keep it out
                                // of accessibility announcements and autofill.
                                password()
                                pastedCallbackError?.let { semanticsError(it) }
                            }
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = { state.submitPastedCallback(pastedCallbackError) },
                            enabled = state.pastedCallbackUrl.isNotBlank() &&
                                pastedCallbackError == null && !busy,
                            shape = RoundedCornerShape(1.dp),
                            colors = settingsActionColors()
                        ) {
                            Text(
                                text = stringResource(R.string.settings_paste_callback_action),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                    Text(
                        text = stringResource(
                            R.string.settings_onedrive_callback_help,
                            OAuthConstants.REDIRECT_URI
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant
                    )
                }
            }
        }

        // Collapsible Advanced Option: Optional Local Sync Mirror Path
        Spacer(modifier = Modifier.height(12.dp))
        HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable { state.toggleAdvancedMirrorExpanded() }
                .padding(top = 10.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = localFolderRowTitle(localFolderPdfStatus.badge, appStrings),
                style = MaterialTheme.typography.labelMedium,
                color = if (localFolderPdfStatus.needsAttention) {
                    extended.warningText
                } else {
                    colors.onSurfaceVariant
                },
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = if (state.advancedMirrorExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }

        // Fully-qualified top-level (non-extension) AnimatedVisibility. This content
        // lambda is @Composable () -> Unit (no receiver of its own), so the implicit
        // receivers in scope are the enclosing LazyItemScope/BoxScope/ColumnScope from
        // LazyColumn > item > SettingsScreen's Column. Kotlin 2.1 refuses to bind
        // ColumnScope.AnimatedVisibility to a non-innermost implicit receiver.
        androidx.compose.animation.AnimatedVisibility(visible = state.advancedMirrorExpanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.settings_local_folder_intro),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant
                )

                // Live accessibility status banner so Android 10+ scoped storage
                // restrictions never fail silently.
                when (val st = state.mirrorStatus) {
                    LocalMirrorStatus.Disabled -> Unit
                    else -> {
                        val banner = localMirrorBanner(st)
                        if (banner != null) {
                            val bannerArg = banner.formatArg
                            val bannerText = if (bannerArg != null) {
                                stringResource(banner.messageResId, bannerArg)
                            } else {
                                stringResource(banner.messageResId)
                            }
                            when (banner.tone) {
                                LocalMirrorBannerTone.SUCCESS -> {
                                    Surface(
                                        shape = RectangleShape,
                                        color = extended.cachedBadgeBg,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(
                                                horizontal = 10.dp,
                                                vertical = 8.dp
                                            ),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.CheckCircle,
                                                contentDescription = null,
                                                tint = extended.cachedBadgeText,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = bannerText,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = extended.cachedBadgeText
                                            )
                                        }
                                    }
                                }
                                LocalMirrorBannerTone.WARNING -> {
                                    Surface(
                                        shape = RectangleShape,
                                        color = extended.warningBg,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(
                                                horizontal = 10.dp,
                                                vertical = 8.dp
                                            ),
                                            verticalAlignment = Alignment.Top,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.WarningAmber,
                                                contentDescription = null,
                                                tint = extended.warningText,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = bannerText,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = extended.warningText
                                            )
                                        }
                                    }
                                }
                                LocalMirrorBannerTone.NEUTRAL -> {
                                    Text(
                                        text = stringResource(R.string.settings_local_folder_checking),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    OutlinedButton(
                        modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = colors.onSurface,
                            disabledContentColor = colors.onSurfaceVariant
                        ),
                        onClick = {
                            when (launchSystemPicker { state.mirrorTreePickerLauncher.launch(null) }) {
                                SystemPickerLaunchResult.Launched -> Unit
                                SystemPickerLaunchResult.NoPickerAvailable ->
                                    onCopyFeedback(appStrings[R.string.settings_file_picker_unavailable])
                            }
                        },
                        enabled = !busy,
                        shape = RoundedCornerShape(1.dp),
                        border = BorderStroke(1.dp, extended.inputBorder)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FolderOpen,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (state.localMirrorPath.isBlank()) {
                                stringResource(R.string.settings_local_folder_choose)
                            } else {
                                stringResource(R.string.settings_local_folder_reselect)
                            },
                            style = MaterialTheme.typography.labelMedium
                        )
                    }

                    if (state.localMirrorPath.isNotBlank()) {
                        TextButton(
                            modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                            colors = settingsTextActionColors(destructive = true),
                            enabled = !busy,
                            onClick = {
                                // The ViewModel releases the persistable grant and
                                // clears the persisted path in one ordered step.
                                onUpdateLocalMirrorPath("")
                            }
                        ) {
                            Text(
                                text = stringResource(R.string.settings_local_folder_clear),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }
            }
        }
    }
}
