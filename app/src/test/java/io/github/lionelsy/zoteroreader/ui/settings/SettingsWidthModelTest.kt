package io.github.lionelsy.zoteroreader.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM arithmetic behind [SettingsEnglishLayoutContractTest]. Compose cannot measure text in a
 * plain unit test, so the advance widths below were measured from Arial (a stand-in for Roboto,
 * slightly wider, which keeps the conclusions conservative) at the app's own text styles:
 *
 *  - labelSmall = 11sp, letterSpacing 0.5sp
 *  - labelMedium = 12sp, letterSpacing 0.5sp
 *  - titleSmall = 14sp, letterSpacing 0.1sp
 *
 * Widths are in dp at fontScale 1; 200% text doubles them. The Chinese widths are not from
 * Arial, which has no Chinese glyphs: a Han character (and a full-width bracket) is one em square
 * in every Chinese system font, so those are counted as 11.5dp at labelSmall and 12.5dp at
 * labelMedium, letter spacing included, with the few Latin characters inside estimated from
 * Arial. Screen arithmetic for a 360dp phone:
 * the settings LazyColumn pads 18dp each side (`SettingsScreen.kt:738`), a SettingsCard pads 16dp
 * (`SettingsScreen.kt:2969`), so card content is 292dp. The cache picker pads 3dp inside its
 * Surface (286dp), and the security / OneDrive boxes pad 12dp inside theirs (268dp).
 */
class SettingsWidthModelTest {

    // Advance widths (dp at 1x) of the strings these decisions see.
    private val exportEncryptedBackupEn = 143.8f
    private val exportEncryptedBackupZh = 75.0f // "导出加密备份": 6 Han characters at labelMedium
    private val unlimitedEn = 49.9f
    private val unlimitedZh = 23.0f // "不限": 2 Han characters at labelSmall
    private val writeAccessValueEn = 277.1f
    private val writeAccessValueZh = 162.0f // "含写权限（建议换用只读 Key）" at labelSmall
    private val zoteroKeyLabel = 58.3f // "Zotero Key", the same label in both languages
    private val writeDetectedBadgeEn = 348.9f
    private val writeDetectedBadgeZh = 162.5f // "授权包含写权限 · 建议重新登录" at labelSmall
    private val signOutEn = 47.5f
    private val signOutZh = 56.4f // "退出登录": 4 Han characters at labelLarge

    private val cardContentWidthDp = 292f
    private val cachePickerInnerWidthDp = 286f
    private val securityBoxInnerWidthDp = 268f

    // ------------------------------------------------------------------
    // Config backup buttons
    // ------------------------------------------------------------------

    @Test
    fun twoHalfWidthBackupButtonsFitChineseButNotEnglishAt360dp() {
        assertFalse(
            "the Chinese labels fit the old side-by-side row",
            backupActionsStack(cardContentWidthDp, exportEncryptedBackupZh)
        )
        assertTrue(
            "the English labels do not fit the ~95dp left by two equal buttons",
            backupActionsStack(cardContentWidthDp, exportEncryptedBackupEn)
        )
    }

    @Test
    fun theStackedBackupButtonKeepsTheFullLabelSpace() {
        // Stacking is what preserves the label space; this pins the per-button arithmetic.
        val perButton = (cardContentWidthDp - BACKUP_ACTION_GAP_DP) / 2f
        val labelSpace = perButton - 2f * BACKUP_ACTION_HORIZONTAL_PADDING_DP -
            BACKUP_ACTION_ICON_DP - BACKUP_ACTION_ICON_GAP_DP
        assertTrue(
            "an equal button leaves ${labelSpace}dp for a ${exportEncryptedBackupEn}dp label",
            exportEncryptedBackupEn > labelSpace
        )
        val stackedLabelSpace = cardContentWidthDp - 2f * BACKUP_ACTION_HORIZONTAL_PADDING_DP -
            BACKUP_ACTION_ICON_DP - BACKUP_ACTION_ICON_GAP_DP
        assertTrue(
            "a full-width button shows the English label on one line",
            exportEncryptedBackupEn <= stackedLabelSpace
        )
    }

    // ------------------------------------------------------------------
    // Cache limit segments
    // ------------------------------------------------------------------

    @Test
    fun englishUnlimitedKeepsFiveColumnsAtNormalText() {
        assertEquals(
            "five segments already fit the English label at 100% text",
            5,
            cacheLimitColumnCount(cachePickerInnerWidthDp, unlimitedEn)
        )
    }

    @Test
    fun englishUnlimitedDropsToFewerColumnsAtTwoHundredPercentText() {
        val columns = cacheLimitColumnCount(cachePickerInnerWidthDp, unlimitedEn * 2f)
        assertTrue("two lines split or clipped 'Unlimited'", columns < 5)
        assertTrue(
            "every row must give 'Unlimited' its full width plus breathing room",
            cacheLimitOptionWidthDp(cachePickerInnerWidthDp, columns) >= unlimitedEn * 2f +
                CACHE_LIMIT_OPTION_LABEL_ROOM_DP
        )
    }

    @Test
    fun chineseUnlimitedStaysAtFiveColumnsEvenAtTwoHundredPercentText() {
        assertEquals(
            "at 100% text",
            5,
            cacheLimitColumnCount(cachePickerInnerWidthDp, unlimitedZh)
        )
        assertEquals(
            "the Chinese two-character label fits five segments at 200% text",
            5,
            cacheLimitColumnCount(cachePickerInnerWidthDp, unlimitedZh * 2f)
        )
    }

    @Test
    fun chineseCacheLimitSegmentsKeepFortyEightDpOnAThreeTwentyPhone() {
        // A 320dp phone leaves 320 - 2*18 (list) - 2*16 (card) - 2*3 (picker) = 246dp.
        val pickerInnerWidthDp = 246f
        val chineseColumns = cacheLimitColumnCount(pickerInnerWidthDp, unlimitedZh)
        val chineseWidth = cacheLimitOptionWidthDp(pickerInnerWidthDp, chineseColumns)
        assertTrue(
            "Chinese segments must clear the 48dp touch target on a 320dp phone; " +
                "$chineseColumns columns leave ${chineseWidth}dp",
            chineseWidth >= 48f
        )
        val englishColumns = cacheLimitColumnCount(pickerInnerWidthDp, unlimitedEn)
        val englishWidth = cacheLimitOptionWidthDp(pickerInnerWidthDp, englishColumns)
        assertTrue(
            "English segments must clear the 48dp touch target on a 320dp phone; " +
                "$englishColumns columns leave ${englishWidth}dp",
            englishWidth >= 48f
        )
    }

    @Test
    fun theRowOfOptionsNeverOverflowsItsWidth() {
        for (columns in 5 downTo 1) {
            val total = columns * cacheLimitOptionWidthDp(cachePickerInnerWidthDp, columns) +
                CACHE_LIMIT_OPTION_GAP_DP * (columns - 1)
            assertTrue(
                "$columns columns plus gaps must fit ${cachePickerInnerWidthDp}dp, was $total",
                total <= cachePickerInnerWidthDp
            )
        }
    }

    // ------------------------------------------------------------------
    // Security posture row
    // ------------------------------------------------------------------

    @Test
    fun theEnglishWriteAccessValueMovesToItsOwnLine() {
        assertTrue(
            "'read-only key is recommended' used to be ellipsized away",
            securityPostureValueStacks(
                securityBoxInnerWidthDp,
                zoteroKeyLabel,
                writeAccessValueEn
            )
        )
    }

    @Test
    fun theChineseWriteAccessValueStaysInlineAtNormalText() {
        assertFalse(
            securityPostureValueStacks(
                securityBoxInnerWidthDp,
                zoteroKeyLabel,
                writeAccessValueZh
            )
        )
    }

    @Test
    fun theValueStaysInlineExactlyWhileItFits() {
        val room = securityBoxInnerWidthDp - zoteroKeyLabel - SECURITY_POSTURE_LABEL_GAP_DP
        assertFalse(securityPostureValueStacks(securityBoxInnerWidthDp, zoteroKeyLabel, room - 0.1f))
        assertTrue(securityPostureValueStacks(securityBoxInnerWidthDp, zoteroKeyLabel, room + 0.1f))
    }

    // ------------------------------------------------------------------
    // OneDrive write-scope badge
    // ------------------------------------------------------------------

    @Test
    fun theEnglishWriteDetectedBadgeGetsItsOwnRow() {
        assertTrue(
            "the badge is wider than the width Sign out leaves",
            oneDriveBadgeNeedsOwnRow(
                securityBoxInnerWidthDp,
                writeDetectedBadgeEn + STATUS_PILL_FIXED_WIDTH_DP,
                signOutButtonWidthDp(signOutEn)
            )
        )
    }

    @Test
    fun theChineseWriteDetectedBadgeSharesTheRowOnlyWhereItFits() {
        val badge = writeDetectedBadgeZh + STATUS_PILL_FIXED_WIDTH_DP
        val signOut = signOutButtonWidthDp(signOutZh)
        // The badge is thirteen characters in Chinese too: on a 360dp phone the two do not share
        // the 268dp box (before, the badge was squeezed beside the button and wrapped).
        assertTrue(
            "badge $badge + button $signOut do not fit ${securityBoxInnerWidthDp}dp",
            oneDriveBadgeNeedsOwnRow(securityBoxInnerWidthDp, badge, signOut)
        )
        // A wider box (a 411dp phone leaves about 319dp) keeps them on one row.
        assertFalse(oneDriveBadgeNeedsOwnRow(320f, badge, signOut))
    }

    @Test
    fun theSignOutButtonWidthMatchesTheTextButtonMinimumAndPadding() {
        // A label shorter than 34dp still gets the 58dp a TextButton never goes below.
        assertEquals(SIGN_OUT_BUTTON_MIN_WIDTH_DP, signOutButtonWidthDp(20f), 0.01f)
        // Neither real label is that short: the button is the label plus 12dp on each side.
        assertEquals(signOutEn + 2f * SIGN_OUT_BUTTON_HORIZONTAL_PADDING_DP, signOutButtonWidthDp(signOutEn), 0.01f)
        assertEquals(
            signOutZh + 2f * SIGN_OUT_BUTTON_HORIZONTAL_PADDING_DP,
            signOutButtonWidthDp(signOutZh),
            0.01f
        )
        assertTrue(signOutButtonWidthDp(80f) > signOutButtonWidthDp(signOutZh))
    }

    // ------------------------------------------------------------------
    // Re-fetch footer
    // ------------------------------------------------------------------

    @Test
    fun theFooterSharesARowOnlyWhenItHasRoomAndNormalText() {
        assertFalse(syncFooterStacks(cardContentWidthDp, 1.0f))
        assertTrue("200% text moves the re-fetch block below the counts", syncFooterStacks(cardContentWidthDp, 2.0f))
        assertTrue(syncFooterStacks(SYNC_FOOTER_SIDE_BY_SIDE_MIN_WIDTH_DP - 1f, 1.0f))
        assertFalse(syncFooterStacks(SYNC_FOOTER_SIDE_BY_SIDE_MIN_WIDTH_DP, 1.0f))
    }

    // ------------------------------------------------------------------
    // Paste-callback label
    // ------------------------------------------------------------------

    @Test
    fun theShortEnglishCallbackLabelFitsTheOutlinedFieldAtTwoHundredPercent() {
        // Arial 12sp advance of "Paste callback URL" (from the font measurements above) at 2x.
        val labelAt2x = 226.4f
        // The field spans the 292dp card content; its floating label loses ~32dp to field padding.
        val labelRoom = cardContentWidthDp - 32f
        assertTrue(
            "a $labelAt2x dp label must fit $labelRoom dp, not be clipped",
            labelAt2x <= labelRoom
        )
    }
}
