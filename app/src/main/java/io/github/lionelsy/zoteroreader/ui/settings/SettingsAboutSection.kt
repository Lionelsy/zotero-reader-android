package io.github.lionelsy.zoteroreader.ui.settings

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ui.horizontalSafeDrawingPadding
import io.github.lionelsy.zoteroreader.ui.theme.GazetteType
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun SettingsPrivacySection(
    onOpenPrivacyPolicy: () -> Unit,
    onOpenLicenses: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    SettingsCard(
        icon = Icons.Rounded.Shield,
        title = stringResource(R.string.settings_privacy_card_title),
        subtitle = stringResource(R.string.settings_privacy_card_subtitle)
    ) {
        Text(
            text = stringResource(R.string.settings_privacy_policy_body),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(10.dp))

        OutlinedButton(
            onClick = onOpenPrivacyPolicy,
            shape = RoundedCornerShape(1.dp),
            border = BorderStroke(1.dp, extended.inputBorder)
        ) {
            Icon(
                imageVector = Icons.Rounded.Shield,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.settings_privacy_policy_open),
                style = MaterialTheme.typography.labelMedium
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = stringResource(R.string.settings_privacy_body_note),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(12.dp))
        HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)
        Spacer(modifier = Modifier.height(10.dp))

        Text(
            text = stringResource(R.string.settings_licenses_title),
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = colors.onSurface
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.settings_licenses_summary),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
            onClick = onOpenLicenses,
            shape = RoundedCornerShape(1.dp),
            border = BorderStroke(1.dp, extended.inputBorder)
        ) {
            Icon(
                imageVector = Icons.Rounded.Info,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.settings_licenses_open),
                style = MaterialTheme.typography.labelMedium
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)
        Spacer(modifier = Modifier.height(10.dp))

        Text(
            text = stringResource(R.string.settings_unofficial_title),
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = colors.onSurface
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.first_run_unofficial_notice),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant
        )
    }
}

@Composable
internal fun SettingsPrivacyPolicyDialog(onClose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val context = LocalContext.current
    var privacyPolicyText by remember { mutableStateOf<String?>(null) }
    var privacyPolicyError by remember { mutableStateOf<String?>(null) }
    var privacyReloadToken by remember { mutableStateOf(0) }

    LaunchedEffect(privacyReloadToken) {
        if (privacyPolicyText != null) return@LaunchedEffect
        privacyPolicyError = null
        val loaded = readPackagedAsset(context, PRIVACY_POLICY_ASSET)
        loaded.onSuccess { privacyPolicyText = it }
        loaded.onFailure {
            privacyPolicyError = it.message?.takeIf { message -> message.isNotBlank() }
                ?: it.javaClass.simpleName
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = colors.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    // The dialog is its own window, outside the Settings root insets.
                    .horizontalSafeDrawingPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onClose) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.privacy_policy_close),
                            tint = colors.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.privacy_policy_title),
                            style = GazetteType.masthead,
                            color = colors.onBackground
                        )
                        Text(
                            text = stringResource(R.string.settings_privacy_dialog_subtitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)

                val policyError = privacyPolicyError
                when {
                    policyError != null -> Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(
                            shape = RectangleShape,
                            color = extended.warningBg,
                            border = BorderStroke(1.dp, extended.warningBorder),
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
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = stringResource(
                                        R.string.settings_privacy_load_failed,
                                        policyError
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = extended.warningText
                                )
                            }
                        }
                        Text(
                            text = stringResource(R.string.settings_privacy_policy_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurface
                        )
                        Text(
                            text = stringResource(R.string.settings_privacy_repo_note),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick = {
                                privacyPolicyText = null
                                privacyPolicyError = null
                                privacyReloadToken += 1
                            },
                            shape = RoundedCornerShape(1.dp)
                        ) {
                            Text(stringResource(R.string.settings_privacy_retry))
                        }
                    }
                    privacyPolicyText == null -> Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = stringResource(R.string.settings_privacy_loading),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                    else -> Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 16.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                text = privacyPolicyText.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SettingsLicensesDialog(onClose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val context = LocalContext.current
    var selectedLicenseDocument by remember { mutableStateOf<LicenseDocument?>(null) }
    var licenseText by remember { mutableStateOf<String?>(null) }
    var licenseError by remember { mutableStateOf<String?>(null) }
    var licenseReloadToken by remember { mutableStateOf(0) }

    LaunchedEffect(selectedLicenseDocument, licenseReloadToken) {
        val document = selectedLicenseDocument ?: return@LaunchedEffect
        licenseError = null
        val loaded = readPackagedAsset(context, "$LICENSES_ASSET_DIR/${document.assetName}")
        loaded.onSuccess { licenseText = it }
        loaded.onFailure {
            licenseText = null
            licenseError = it.message?.takeIf { message -> message.isNotBlank() }
                ?: it.javaClass.simpleName
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = colors.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    // The dialog is its own window, outside the Settings root insets.
                    .horizontalSafeDrawingPadding()
            ) {
                val openDocument = selectedLicenseDocument
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            if (openDocument == null) {
                                onClose()
                            } else {
                                selectedLicenseDocument = null
                                licenseText = null
                                licenseError = null
                            }
                        }
                    ) {
                        Icon(
                            imageVector = if (openDocument == null) {
                                Icons.Rounded.Close
                            } else {
                                Icons.AutoMirrored.Rounded.ArrowBack
                            },
                            contentDescription = if (openDocument == null) {
                                stringResource(R.string.settings_licenses_close_content_description)
                            } else {
                                stringResource(R.string.settings_licenses_back_content_description)
                            },
                            tint = colors.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = when {
                                openDocument == null ->
                                    stringResource(R.string.settings_licenses_dialog_title)
                                openDocument.titleRes != null ->
                                    stringResource(openDocument.titleRes!!)
                                else ->
                                    openDocument.title.orEmpty()
                            },
                            style = GazetteType.masthead,
                            color = colors.onBackground
                        )
                        Text(
                            text = openDocument?.let { "assets/licenses/${it.assetName}" }
                                ?: stringResource(R.string.settings_licenses_dialog_subtitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)

                when {
                    openDocument == null -> Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 18.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_licenses_intro),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant
                        )
                        LICENSE_DOCUMENTS.forEach { document ->
                            Surface(
                                shape = RectangleShape,
                                color = colors.surface,
                                border = BorderStroke(1.dp, extended.inputBorder),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selectedLicenseDocument = document
                                        licenseText = null
                                        licenseError = null
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Info,
                                        contentDescription = null,
                                        tint = colors.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = when {
                                                document.titleRes != null ->
                                                    stringResource(document.titleRes!!)
                                                else ->
                                                    document.title.orEmpty()
                                            },
                                            style = MaterialTheme.typography.labelMedium,
                                            color = colors.onSurface
                                        )
                                        Text(
                                            text = stringResource(document.subtitleRes),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSurfaceVariant
                                        )
                                    }
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                        contentDescription = null,
                                        tint = colors.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                    licenseError != null -> Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(
                            shape = RectangleShape,
                            color = extended.warningBg,
                            border = BorderStroke(1.dp, extended.warningBorder),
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
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = stringResource(
                                        R.string.settings_license_load_failed,
                                        licenseError ?: "null",
                                        openDocument.assetName
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = extended.warningText
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                licenseText = null
                                licenseError = null
                                licenseReloadToken += 1
                            },
                            shape = RoundedCornerShape(1.dp)
                        ) {
                            Text(stringResource(R.string.settings_license_retry))
                        }
                    }
                    licenseText == null -> Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = stringResource(R.string.settings_license_loading),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                    else -> Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 16.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                text = licenseText.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Reads a packaged asset on the IO dispatcher; callers decide how to present a failure. */
internal suspend fun readPackagedAsset(context: Context, assetPath: String): Result<String> =
    withContext(Dispatchers.IO) {
        runCatching {
            context.assets.open(assetPath)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        }
    }

/** Packaged with the APK; read locally so the policy works with no network and no public URL. */
private const val PRIVACY_POLICY_ASSET = "privacy_policy.txt"

/**
 * License and notice texts copied from the repository root and `third_party/licenses/` into the
 * APK. The release workflow verifies every packaged copy against its source before upload, so the
 * in-app reader never needs a network request or an external URL.
 */
private const val LICENSES_ASSET_DIR = "licenses"

private data class LicenseDocument(
    val assetName: String,
    val title: String? = null,
    @StringRes val titleRes: Int? = null,
    @StringRes val subtitleRes: Int
)

private val LICENSE_DOCUMENTS = listOf(
    LicenseDocument(
        assetName = "LICENSE",
        title = "Apache License 2.0",
        subtitleRes = R.string.settings_license_subtitle_apache
    ),
    LicenseDocument(
        assetName = "NOTICE",
        titleRes = R.string.settings_license_title_notice,
        subtitleRes = R.string.settings_license_subtitle_notice
    ),
    LicenseDocument(
        assetName = "MPL-2.0.txt",
        title = "Mozilla Public License 2.0",
        subtitleRes = R.string.settings_license_subtitle_okhttp_public_suffix
    ),
    LicenseDocument(
        assetName = "okhttp-publicsuffix-NOTICE.txt",
        title = "Public Suffix List NOTICE",
        subtitleRes = R.string.settings_license_subtitle_mpl_notice
    ),
    LicenseDocument(
        assetName = "protobuf-BSD-3-Clause.txt",
        titleRes = R.string.settings_license_title_protobuf,
        subtitleRes = R.string.settings_license_subtitle_protobuf
    ),
    LicenseDocument(
        assetName = "INDEX.txt",
        titleRes = R.string.settings_license_title_index,
        subtitleRes = R.string.settings_license_subtitle_index
    )
)
