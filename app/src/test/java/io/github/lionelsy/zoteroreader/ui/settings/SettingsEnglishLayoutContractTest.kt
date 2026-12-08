package io.github.lionelsy.zoteroreader.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM checks for the English layout risks of the settings screen that the 2026-12-05 bilingual
 * record left to this round (device checklist UI-47 #1/#3/#4/#5/#6, UI-48 #1, and the English
 * layout entry of the backlog: the config-backup buttons, the cache-limit segments, the security
 * posture value, the OneDrive write-scope badge, the re-fetch footer, and the paste-callback
 * label).
 *
 * Compose layout needs a device, so each check pins the part that can be decided on the JVM:
 *  - the source-level layout branch (a measured decision function instead of a fixed weight or
 *    `maxLines = 1`), which fails if the old shape is restored;
 *  - the measured-width decisions themselves, in [SettingsWidthModelTest], with advance widths
 *    that are representative of Roboto at the app's own text styles.
 *
 * The same applies to the Key field keeping its text: the clear runs in a `LaunchedEffect` of the
 * composable, which this source set cannot compose, so only a device shows the field actually
 * retaining and dropping its text. [ZoteroKeyInputClearingTest] covers the pure decision; what is
 * pinned here is the wiring around it — the submit keeps the text while still dropping the
 * clipboard copy, and the only assignment that empties the field sits behind the Success of the
 * submission that just ran.
 */
class SettingsEnglishLayoutContractTest {

    // ------------------------------------------------------------------
    // Config backup: two half-width buttons
    // ------------------------------------------------------------------

    @Test
    fun theBackupButtonsMeasureTheirLabelsInsteadOfAlwaysSplittingTheWidth() {
        val card = blockBetween(
            "private fun ConfigBackupCard(",
            "private fun defaultBackupFileName(): String {"
        )
        assertTrue(
            "the two equal-weight buttons squeeze 'Export encrypted backup' into a tall block",
            card.contains("backupActionsStack(")
        )
        assertTrue(
            "the card needs the measured card width, not a fixed threshold",
            card.contains("BoxWithConstraints(")
        )
        // Only the stacked branch: the dialog further down in this card also stacks, so a search
        // over the whole card would pass with the buttons' own spacing gone.
        val branchStart = card.indexOf("if (stack) {")
        assertTrue("the card must choose between stacking and sharing a row", branchStart >= 0)
        val stacked = card.substring(branchStart, card.indexOf("} else {", branchStart))
        assertTrue(
            "the stacked buttons must keep their gap",
            stacked.contains("verticalArrangement = Arrangement.spacedBy(BACKUP_ACTION_GAP_DP.dp)")
        )
        assertEquals(
            "the column and both buttons span the row",
            3,
            Regex("modifier = Modifier\\.fillMaxWidth\\(\\)").findAll(stacked).count()
        )
        assertFalse("a stacked button must not keep the shared-row weight", stacked.contains("weight(1f)"))
    }

    // ------------------------------------------------------------------
    // Cache limit: five equal segments
    // ------------------------------------------------------------------

    @Test
    fun theCacheLimitSegmentsChooseTheirColumnCountFromTheWidestLabel() {
        val picker = blockBetween(
            "// Segmented Cache Limit Picker",
            "// Security Overview & Keystore Encryption Status Box"
        )
        assertTrue(
            "five fixed equal columns split 'Unlimited' mid-word at 200% text",
            picker.contains("cacheLimitColumnCount(")
        )
        assertTrue(
            "the options must flow into fewer columns instead of staying at five",
            picker.contains("FlowRow(")
        )
        assertTrue(
            "every option in a row keeps the same width",
            picker.contains("cacheLimitOptionWidthDp(")
        )
    }

    // ------------------------------------------------------------------
    // Security posture row
    // ------------------------------------------------------------------

    @Test
    fun thePostureValueGetsItsOwnLineWhenItCannotShareOne() {
        val row = blockBetween(
            "private fun SecurityPostureRow(",
            "private fun editorialTextFieldColors()"
        )
        assertTrue(
            "the English write-scope value is ~270dp wide and was ellipsized in a ~200dp column",
            row.contains("securityPostureValueStacks(")
        )
        assertTrue(
            "the value must be measured, not capped at one line unconditionally",
            row.contains("BoxWithConstraints(")
        )
        assertTrue(
            "the stacked branch must not truncate the recommendation",
            row.contains("valueStyle")
        )
    }

    // ------------------------------------------------------------------
    // OneDrive write-scope badge next to "Sign out"
    // ------------------------------------------------------------------

    @Test
    fun theWriteScopeBadgeMovesOutOfTheSignOutRowWhenItNeedsMoreWidth() {
        val account = blockBetween(
            "// Account Status Box",
            "val clientIdContentDescription ="
        )
        assertTrue(
            "the badge and Sign out share one row and the badge wraps into a tall block",
            account.contains("oneDriveBadgeNeedsOwnRow(")
        )
        assertTrue(
            "the decision needs the measured badge and sign-out widths",
            account.contains("badgeWidthDp")
        )
        assertTrue(
            "the decision needs the card width",
            account.contains("BoxWithConstraints(")
        )
        // The write-detected branch must still be rendered: the stored grant can report write scope.
        assertTrue(account.contains("settings_onedrive_badge_write_detected"))
    }

    // ------------------------------------------------------------------
    // Re-fetch footer
    // ------------------------------------------------------------------

    @Test
    fun theRefetchFooterNeverLetsTheRightColumnConsumeTheSyncCounts() {
        val footer = blockBetween(
            "// Sync Stats Footer",
            "// Section 2: OneDrive Personal"
        )
        assertTrue(
            "the two-line English hint measured ~292dp and left the counts with zero width",
            footer.contains("syncFooterStacks(")
        )
        assertTrue(
            "the side-by-side branch must divide the width explicitly, never by intrinsic width",
            footer.contains("Modifier.weight(0.55f)") && footer.contains("Modifier.weight(0.45f)")
        )
        assertTrue(
            "the narrow / large-font branch must move the re-fetch block below the counts with room for the hint",
            footer.contains("ZoteroRefetchBlock(") && footer.contains("hintMaxLines = 3")
        )
    }

    // ------------------------------------------------------------------
    // Paste-callback label
    // ------------------------------------------------------------------

    @Test
    fun thePasteCallbackLabelFitsA360dpFieldAtTwoHundredPercentText() {
        val label = xmlString("settings_paste_callback_field")
        assertTrue(
            "the English label is ${label.length} characters; the outlined field clipped its tail",
            label.length <= 24
        )
        assertTrue("the label must still identify the callback field", label.contains("callback", ignoreCase = true))
    }

    // ------------------------------------------------------------------
    // Inputs: non-secret drafts survive an Activity rebuild, secrets do not
    // ------------------------------------------------------------------

    @Test
    fun nonSecretSettingsInputsUseRememberSaveableAndSecretsStayOut() {
        // Client ID and folder path are configuration, not credentials: they survive a rebuild.
        for (declaration in listOf(
            "var clientIdInput by rememberSaveable",
            "var basePathInput by rememberSaveable"
        )) {
            assertTrue("missing rememberSaveable: $declaration", settings.contains(declaration))
        }
        // The Zotero API Key and the pasted callback URL (which carries a one-time OAuth code)
        // must never be written into the system-saved Activity instance state: it is an ordinary
        // Bundle, while the app's posture is that a key only lives in encrypted storage.
        for (declaration in listOf(
            "var zoteroKeyInput by remember { mutableStateOf(\"\") }",
            "var pastedCallbackUrl by remember { mutableStateOf(\"\") }"
        )) {
            assertTrue("a secret must stay a plain remember: $declaration", settings.contains(declaration))
        }
        assertFalse(
            "the Zotero API Key must not be rememberSaveable: it would enter the saved state",
            settings.contains("var zoteroKeyInput by rememberSaveable")
        )
        assertFalse(
            "the pasted callback URL must not be rememberSaveable: it carries a one-time code",
            settings.contains("var pastedCallbackUrl by rememberSaveable")
        )
        val backupCard = blockBetween(
            "private fun ConfigBackupCard(",
            "private fun defaultBackupFileName(): String {"
        )
        assertTrue(
            "the backup passphrase is a secret and must stay out of the saved state",
            backupCard.contains("var passphrase by remember { mutableStateOf(\"\") }")
        )
    }

    // ------------------------------------------------------------------
    // Key input: kept until the submitted Key verifies
    // ------------------------------------------------------------------

    @Test
    fun theSubmittedKeyStaysInTheFieldUntilItsValidationSucceeds() {
        val submit = blockBetween(
            "val candidate = zoteroKeyInput.trim()",
            "enabled = canChangeApiKey,"
        )
        assertTrue(
            "the clipboard copy must still be dropped when the Key is submitted",
            submit.contains("clearClipboardIfMatches(context, candidate)")
        )
        assertFalse(
            "a rejected Key must stay in the field to be corrected and retried",
            submit.contains("zoteroKeyInput = \"\"")
        )
        assertTrue(
            "the submit must record that the Key is waiting for its result",
            submit.contains("keySubmissionPending = true")
        )

        val clearing = blockBetween(
            "LaunchedEffect(keyValidationState, keySubmissionPending)",
            "var clientIdInput by rememberSaveable"
        )
        assertTrue(
            "no result exists before the user submits",
            clearing.contains("if (!keySubmissionPending) return@LaunchedEffect")
        )
        assertTrue(
            "the clear must follow the tested decision, not a second copy of the rule",
            clearing.contains("clearsZoteroKeyInputAfter(")
        )
        assertFalse(
            "the Success decision must come from clearsZoteroKeyInputAfter, not a duplicated state check",
            clearing.contains("is ZoteroKeyValidationUiState.Success")
        )
        val clearStart = clearing.indexOf("clearsZoteroKeyInputAfter(keyValidationState) ->")
        val awaitingStart =
            clearing.indexOf("keyValidationState is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation")
        assertTrue(
            "the effect must branch on the tested decision",
            clearStart >= 0 && awaitingStart > clearStart
        )
        val clearingBranch = clearing.substring(clearStart, awaitingStart)
        assertTrue(
            "only a Success that followed this submission's Validating may clear the field",
            clearingBranch.contains("keySubmissionValidatingSeen")
        )
        assertTrue(
            "a successful validation empties the field",
            clearingBranch.contains("zoteroKeyInput = \"\"")
        )
        assertEquals(
            "the field may only be emptied by a success",
            1,
            Regex("zoteroKeyInput = \"\"").findAll(clearing).count()
        )
    }

    // ------------------------------------------------------------------
    // Dialogs: the body scrolls and the buttons stay outside it
    // ------------------------------------------------------------------

    @Test
    fun theClearAllDialogScrollsItsBodyBeforeTheButtons() {
        val dialog = blockBetween(
            "if (showClearCredentialsDialog) {",
            "// Confirmation Dialog: a Key from another Zotero account"
        )
        assertTrue(dialog.contains("verticalScroll(rememberScrollState())"))
        assertTrue(dialog.contains("R.string.settings_clear_all_confirm"))
        assertTrue(
            "the body scroll container must end before the confirm button",
            dialog.indexOf("verticalScroll(rememberScrollState())") < dialog.indexOf("confirmButton = {")
        )
    }

    @Test
    fun theAccountSwitchDialogScrollsItsBodyBeforeTheButtons() {
        val dialog = blockBetween(
            "private fun ZoteroAccountSwitchDialog(",
            "private fun defaultBackupFileName(): String {"
        )
        assertTrue(dialog.contains("verticalScroll(rememberScrollState())"))
        assertTrue(dialog.indexOf("verticalScroll(rememberScrollState())") < dialog.indexOf("confirmButton = {"))
    }

    @Test
    fun theConfigBackupDialogScrollsItsBodyBeforeTheButtons() {
        val dialog = blockBetween(
            "mode?.takeIf { accountSwitch == null }?.let { currentMode ->",
            "confirmButton = {"
        )
        assertTrue(dialog.contains("verticalScroll(rememberScrollState())"))
        assertTrue(dialog.contains("OutlinedTextField("))
    }

    // ------------------------------------------------------------------
    // Source helpers
    // ------------------------------------------------------------------

    private val settings: String by lazy {
        source("src/main/java/io/github/lionelsy/zoteroreader/ui/settings/SettingsScreen.kt")
    }

    private fun source(path: String): String {
        val file = File(path)
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(startMarker: String, endMarker: String): String {
        val start = settings.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = settings.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return settings.substring(start, end)
    }

    private fun xmlString(name: String): String {
        val text = source("src/main/res/values-en/strings.xml")
        val match = Regex("""<string name="$name">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .find(text)
        assertNotNull("missing English string: $name", match)
        return match!!.groupValues[1]
    }
}
