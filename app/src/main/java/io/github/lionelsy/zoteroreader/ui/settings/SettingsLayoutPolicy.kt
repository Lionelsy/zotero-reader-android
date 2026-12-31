package io.github.lionelsy.zoteroreader.ui.settings

import androidx.annotation.StringRes
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.domain.reading.PdfReadingComfort
import io.github.lionelsy.zoteroreader.ui.MainViewModel

/**
 * Which field the Settings screen should focus when opened. Defined next to the screen so the
 * settings surface compiles independently of the ViewModel; the host may pass
 * [SettingsFocus.ZOTERO_KEY] to jump straight into the API Key field from the first-run guide.
 */
enum class SettingsFocus { NONE, ZOTERO_KEY, ONEDRIVE }

internal data class CacheLimitOption(
    val label: String? = null,
    @StringRes val labelRes: Int? = null,
    val bytes: Long
)

internal val CACHE_LIMIT_OPTIONS: List<CacheLimitOption> = listOf(
    CacheLimitOption(label = "500MB", bytes = 500L * 1024L * 1024L),
    CacheLimitOption(label = "1GB", bytes = 1L * 1024L * 1024L * 1024L),
    CacheLimitOption(label = "2GB", bytes = 2L * 1024L * 1024L * 1024L),
    CacheLimitOption(label = "5GB", bytes = 5L * 1024L * 1024L * 1024L),
    CacheLimitOption(
        labelRes = R.string.settings_cache_limit_option_unlimited,
        bytes = MainViewModel.UNLIMITED_CACHE_BYTES
    )
)

// ---------------------------------------------------------------------------------------------
// Width models for the English layout fixes below.
//
// Compose measures text at runtime; these decisions take the measured widths as floats so the
// same rule can be exercised on the JVM (SettingsWidthDecisionTest). Each constant mirrors a
// composable's padding exactly; changing the composable means changing the constant.
// ---------------------------------------------------------------------------------------------

/** Gap between the two config-backup buttons (horizontal and, when stacked, vertical). */
internal const val BACKUP_ACTION_GAP_DP = 10f

/** Content padding on each side of a config-backup button. */
internal const val BACKUP_ACTION_HORIZONTAL_PADDING_DP = 12f

internal const val BACKUP_ACTION_ICON_DP = 16f
internal const val BACKUP_ACTION_ICON_GAP_DP = 6f

/**
 * True when the two backup buttons must stack: sharing one row would leave less width for the
 * label than it needs, which split "Export encrypted backup" over several lines inside a
 * 141dp button (360dp screen, values-en).
 */
internal fun backupActionsStack(availableWidthDp: Float, longestLabelWidthDp: Float): Boolean {
    val perButton = ((availableWidthDp - BACKUP_ACTION_GAP_DP) / 2f).coerceAtLeast(0f)
    val labelSpace = perButton - 2f * BACKUP_ACTION_HORIZONTAL_PADDING_DP -
        BACKUP_ACTION_ICON_DP - BACKUP_ACTION_ICON_GAP_DP
    return longestLabelWidthDp > labelSpace
}

/** Gap between cache-limit segments. */
internal const val CACHE_LIMIT_OPTION_GAP_DP = 2f

/** Space the label needs inside its segment besides its measured glyph width. */
internal const val CACHE_LIMIT_OPTION_LABEL_ROOM_DP = 4f

/** Minimum touch target width of one cache-limit segment. */
internal const val CACHE_LIMIT_OPTION_MIN_WIDTH_DP = 48f

/**
 * How many equal-width cache-limit segments fit one row. Five columns at 360dp leave ~55dp each;
 * "Unlimited" needs ~95dp at 200% text, so the row used to break the word across two lines and
 * clip it against the rounded corners. Each segment also keeps the 48dp minimum touch target
 * width, so a narrow 320dp phone drops to four columns instead of squeezing every option under
 * 48dp. The result is 5 for every Chinese layout at 360dp (1x and 2x) and for English at 1x, and
 * drops when the measured label or the minimum touch target no longer fits.
 */
internal fun cacheLimitColumnCount(availableWidthDp: Float, widestLabelWidthDp: Float): Int {
    val needed = maxOf(
        widestLabelWidthDp + CACHE_LIMIT_OPTION_LABEL_ROOM_DP,
        CACHE_LIMIT_OPTION_MIN_WIDTH_DP
    )
    for (columns in CACHE_LIMIT_OPTIONS.size downTo 1) {
        val width = cacheLimitOptionWidthDp(availableWidthDp, columns)
        if (width >= needed) return columns
    }
    return 1
}

/**
 * Equal width of one cache-limit segment when [columns] share [availableWidthDp]. The half-dp
 * safety margin keeps each segment's dp→px rounding from pushing the last segment of a full row
 * onto its own line.
 */
internal fun cacheLimitOptionWidthDp(availableWidthDp: Float, columns: Int): Float =
    (availableWidthDp - CACHE_LIMIT_OPTION_GAP_DP * (columns - 1)) / columns - 0.5f

/** Gap between a security-posture label and its value when they share one line. */
internal const val SECURITY_POSTURE_LABEL_GAP_DP = 8f

/**
 * True when the value cannot share a line with its label. The English write-scope value
 * "Has write access (a read-only key is recommended)" measured about 270dp at 1x; the inline
 * value column had ~200dp and ellipsized "read-only key is recommended" away.
 */
internal fun securityPostureValueStacks(
    availableWidthDp: Float,
    labelWidthDp: Float,
    valueWidthDp: Float
): Boolean = labelWidthDp + SECURITY_POSTURE_LABEL_GAP_DP + valueWidthDp > availableWidthDp

/** Fixed part of a status pill: 13dp icon, 4dp gap and 8dp padding on each side. */
internal const val STATUS_PILL_FIXED_WIDTH_DP = 33f

/** A TextButton never shrinks below 58dp and pads 12dp each side of its label. */
internal const val SIGN_OUT_BUTTON_MIN_WIDTH_DP = 58f
internal const val SIGN_OUT_BUTTON_HORIZONTAL_PADDING_DP = 12f

internal fun signOutButtonWidthDp(labelWidthDp: Float): Float =
    maxOf(SIGN_OUT_BUTTON_MIN_WIDTH_DP, labelWidthDp + 2f * SIGN_OUT_BUTTON_HORIZONTAL_PADDING_DP)

/**
 * True when the OneDrive scope badge needs its own row. In the shared row the badge was limited
 * to the width left by "Sign out" (~200dp) and wrapped into a tall block at 200% text.
 */
internal fun oneDriveBadgeNeedsOwnRow(
    availableWidthDp: Float,
    badgeWidthDp: Float,
    signOutWidthDp: Float
): Boolean = badgeWidthDp > availableWidthDp - signOutWidthDp

/** Below this width (or from 150% text) the re-fetch block moves under the sync counts. */
internal const val SYNC_FOOTER_SIDE_BY_SIDE_MIN_WIDTH_DP = 280f

/**
 * True when the sync counts and the re-fetch block cannot share a row. The block used to take
 * its intrinsic width; the two-line English hint measured the whole card width and left the
 * counts with no width at all.
 */
internal fun syncFooterStacks(availableWidthDp: Float, fontScale: Float): Boolean =
    availableWidthDp < SYNC_FOOTER_SIDE_BY_SIDE_MIN_WIDTH_DP || fontScale >= 1.5f

/**
 * Azure "Application (client) ID" is always a GUID. Rejecting obvious paste mistakes (tenant ID,
 * secret value, extra prose) before the browser opens gives a fix the user can act on, instead of a
 * Microsoft error page.
 */
internal val AZURE_CLIENT_ID_PATTERN =
    Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

/**
 * Pure Kotlin rules behind the "Reader comfort" card of the Settings screen: which of the four
 * paper-tint tiles is selected, what the legacy night-invert switch shows beside them, and the
 * fixed tile order, tags and labels. Both the tiles and the legacy switch read the same single
 * resolved tint, so the two controls can never disagree. Kept free of Compose UI so JVM tests can
 * drive it directly.
 */
internal object SettingsReaderComfortPolicy {
    const val PAPER_TINT_TILE_COUNT = 4
    const val PAPER_TINT_TILE_GAP_DP = 8f

    fun effectiveTint(storedTint: PdfPaperTint?, legacyNightInvert: Boolean, appDarkTheme: Boolean): PdfPaperTint =
        PdfReadingComfort.resolvePaperTint(storedTint, legacyNightInvert, appDarkTheme)

    fun nightSwitchChecked(storedTint: PdfPaperTint?, legacyNightInvert: Boolean, appDarkTheme: Boolean): Boolean =
        effectiveTint(storedTint, legacyNightInvert, appDarkTheme).isNight

    fun paperTintTag(tint: PdfPaperTint): String = "settings_paper_tint_" + tint.name.lowercase()

    fun paperTintLabelRes(tint: PdfPaperTint): Int = when (tint) {
        PdfPaperTint.ORIGINAL_WHITE -> R.string.settings_reader_comfort_tint_original_white
        PdfPaperTint.WARM_PAPER -> R.string.settings_reader_comfort_tint_warm_paper
        PdfPaperTint.SOFT_GRAY -> R.string.settings_reader_comfort_tint_soft_gray
        PdfPaperTint.NIGHT -> R.string.settings_reader_comfort_tint_night
    }

    fun paperTintTileWidthDp(availableWidthDp: Float, gapDp: Float = PAPER_TINT_TILE_GAP_DP): Float =
        (availableWidthDp - gapDp * (PAPER_TINT_TILE_COUNT - 1)) / PAPER_TINT_TILE_COUNT

    val PAPER_TINT_ORDER: List<PdfPaperTint> = listOf(
        PdfPaperTint.ORIGINAL_WHITE,
        PdfPaperTint.WARM_PAPER,
        PdfPaperTint.SOFT_GRAY,
        PdfPaperTint.NIGHT
    )
}

internal fun isCacheLimitOptionSelected(currentBytes: Long, option: CacheLimitOption): Boolean {
    return if (option.bytes >= MainViewModel.UNLIMITED_CACHE_BYTES) {
        currentBytes >= MainViewModel.UNLIMITED_CACHE_BYTES
    } else {
        currentBytes == option.bytes
    }
}

internal fun clipboardMatchesSubmittedSecret(clipText: String?, submittedSecret: String): Boolean = submittedSecret.isNotBlank() && clipText?.trim() == submittedSecret
