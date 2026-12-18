package io.github.lionelsy.zoteroreader.ui.sidebar

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Renders the real [FirstRunGuideCard] and inspects what it paints:
 *
 * - path 1 owns a container tinted with `primaryContainer` at 32% over the card surface, so the
 *   required Zotero move is visually distinct from the two optional PDF paths;
 * - path 1's primary action is a filled button (painted with the theme primary), while the two
 *   optional PDF actions are outlined buttons without a filled primary background, and the
 *   filled path-1 action sits above both optional ones.
 */
@RunWith(AndroidJUnit4::class)
class FirstRunGuideCardStyleUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private val customSurface = Color.White
    private val customPrimary = Color(0xFF0B6E4F)
    private val customPrimaryContainer = Color(0xFF0040FF)

    private fun colorDistance(first: Color, second: Color): Float = maxOf(
        abs(first.red - second.red),
        abs(first.green - second.green),
        abs(first.blue - second.blue),
        abs(first.alpha - second.alpha)
    )

    private fun srgbToLinear(channel: Float): Float = if (channel <= 0.04045f) {
        channel / 12.92f
    } else {
        ((channel + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
    }

    private fun linearToSrgb(channel: Float): Float = if (channel <= 0.0031308f) {
        channel * 12.92f
    } else {
        (1.055f * channel.toDouble().pow(1.0 / 2.4) - 0.055f).toFloat()
    }

    private fun compositeSrgb(overlay: Color, alpha: Float, under: Color): Color = Color(
        red = overlay.red * alpha + under.red * (1f - alpha),
        green = overlay.green * alpha + under.green * (1f - alpha),
        blue = overlay.blue * alpha + under.blue * (1f - alpha),
        alpha = 1f
    )

    private fun compositeLinear(overlay: Color, alpha: Float, under: Color): Color = Color(
        red = linearToSrgb(
            srgbToLinear(overlay.red) * alpha + srgbToLinear(under.red) * (1f - alpha)
        ),
        green = linearToSrgb(
            srgbToLinear(overlay.green) * alpha + srgbToLinear(under.green) * (1f - alpha)
        ),
        blue = linearToSrgb(
            srgbToLinear(overlay.blue) * alpha + srgbToLinear(under.blue) * (1f - alpha)
        ),
        alpha = 1f
    )

    private fun colorRatio(image: ImageBitmap, expected: Color): Float {
        val pixels = image.toPixelMap()
        var matches = 0
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                if (colorDistance(pixels[x, y], expected) <= 0.06f) {
                    matches++
                }
            }
        }
        return matches.toFloat() / (pixels.width * pixels.height).toFloat()
    }

    @Test
    fun pathOneKeepsTheTintedContainerAndFilledButtonAboveTheOutlinedPdfPaths() {
        val palette = mutableStateOf<ColorScheme?>(null)
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                val themed = MaterialTheme.colorScheme.copy(
                    surface = customSurface,
                    primary = customPrimary,
                    onPrimary = Color.White,
                    primaryContainer = customPrimaryContainer,
                    onPrimaryContainer = Color.Black,
                    surfaceVariant = Color(0xFFEEEEEE),
                    onSurfaceVariant = Color(0xFF404040),
                    onSurface = Color(0xFF111111)
                )
                MaterialTheme(colorScheme = themed) {
                    palette.value = MaterialTheme.colorScheme
                    FirstRunGuideCard(
                        hasZoteroConfigured = false,
                        isOneDriveReady = false,
                        syncProgress = SyncProgress(),
                        onSyncClick = {},
                        onOpenSettingsForZoteroKey = {},
                        onOpenExternalUrl = {},
                        onOpenSettings = {},
                        localFolderStatus = LocalMirrorStatus.Disabled,
                        oneDriveSignedIn = false,
                        oneDriveClientIdConfigured = false
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val colors = requireNotNull(palette.value)

        val zoteroTitle = app.getString(R.string.first_run_path_zotero_title)
        composeRule.onNodeWithText(zoteroTitle).performScrollTo()
        composeRule.waitForIdle()

        val rootNode = composeRule.onRoot().fetchSemanticsNode()
        val density = rootNode.layoutInfo.density.density
        val rootBounds = rootNode.boundsInRoot
        val rootImage = composeRule.onRoot().captureToImage()
        val titleBounds = composeRule
            .onNodeWithText(zoteroTitle, useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val scaleX = rootImage.width / rootBounds.width
        val scaleY = rootImage.height / rootBounds.height
        // Path 1's container starts 54dp left of its title (14dp card padding + 28dp badge + 12dp
        // gap) and 14dp above it; this point sits in the container's plain left padding.
        val sampleX = ((titleBounds.left - rootBounds.left - 47f * density) * scaleX).roundToInt()
        val sampleY = ((titleBounds.top - rootBounds.top + 10f * density) * scaleY).roundToInt()
        assertTrue(
            "sample point must be inside the captured card: ($sampleX, $sampleY) in " +
                "${rootImage.width}x${rootImage.height}",
            sampleX in 0 until rootImage.width && sampleY in 0 until rootImage.height
        )
        val actualTint = rootImage.toPixelMap()[sampleX, sampleY]
        val srgbBlend = compositeSrgb(colors.primaryContainer, 0.32f, colors.surface)
        val linearBlend = compositeLinear(colors.primaryContainer, 0.32f, colors.surface)
        val tintDistance = minOf(
            colorDistance(actualTint, srgbBlend),
            colorDistance(actualTint, linearBlend)
        )
        assertTrue(
            "path 1 must paint primaryContainer at 32% alpha over surface " +
                "(actual=$actualTint, expected=$srgbBlend or $linearBlend, distance=$tintDistance)",
            tintDistance <= 0.04f
        )
        assertTrue(
            "path 1's tint must remain visible against the card surface (actual=$actualTint)",
            colorDistance(actualTint, colors.surface) > 0.08f
        )
        assertTrue(
            "path 1 must not paint primaryContainer at full opacity (actual=$actualTint)",
            colorDistance(actualTint, colors.primaryContainer) > 0.08f
        )

        val actionLabel = app.getString(R.string.guide_step1_action)
        val localAction = app.getString(R.string.sidebar_first_run_guide_local_action_choose)
        val oneDriveAction = app.getString(FirstRunGuideCopy.ONEDRIVE_ACTION_CONNECT)
        val pathOneAction = hasText(actionLabel) and hasClickAction()
        val localActionNode = hasText(localAction) and hasClickAction()
        val oneDriveActionNode = hasText(oneDriveAction) and hasClickAction()

        val pathOneTop = composeRule.onNode(pathOneAction).getUnclippedBoundsInRoot().top.value
        val localTop = composeRule.onNode(localActionNode).getUnclippedBoundsInRoot().top.value
        val oneDriveTop = composeRule.onNode(oneDriveActionNode).getUnclippedBoundsInRoot().top.value
        assertTrue(
            "the filled path-1 action must sit above the optional local PDF action " +
                "(path1=$pathOneTop, local=$localTop)",
            pathOneTop < localTop
        )
        assertTrue(
            "the filled path-1 action must sit above the optional OneDrive action " +
                "(path1=$pathOneTop, oneDrive=$oneDriveTop)",
            pathOneTop < oneDriveTop
        )
        assertTrue(
            "the local PDF action must sit above the OneDrive action " +
                "(local=$localTop, oneDrive=$oneDriveTop)",
            localTop < oneDriveTop
        )

        composeRule.onNode(pathOneAction).performScrollTo()
        composeRule.waitForIdle()
        val pathOneImage = composeRule.onNode(pathOneAction).captureToImage()
        composeRule.onNode(localActionNode).performScrollTo()
        composeRule.waitForIdle()
        val localImage = composeRule.onNode(localActionNode).captureToImage()
        composeRule.onNode(oneDriveActionNode).performScrollTo()
        composeRule.waitForIdle()
        val oneDriveImage = composeRule.onNode(oneDriveActionNode).captureToImage()

        val pathOnePrimaryRatio = colorRatio(pathOneImage, colors.primary)
        val localPrimaryRatio = colorRatio(localImage, colors.primary)
        val oneDrivePrimaryRatio = colorRatio(oneDriveImage, colors.primary)
        assertTrue(
            "path 1 must use a filled primary button, primary coverage=$pathOnePrimaryRatio",
            pathOnePrimaryRatio > 0.5f
        )
        assertTrue(
            "the local PDF path must stay an outlined button, primary coverage=$localPrimaryRatio",
            localPrimaryRatio < 0.35f
        )
        assertTrue(
            "the OneDrive path must stay an outlined button, primary coverage=$oneDrivePrimaryRatio",
            oneDrivePrimaryRatio < 0.35f
        )
    }
}
