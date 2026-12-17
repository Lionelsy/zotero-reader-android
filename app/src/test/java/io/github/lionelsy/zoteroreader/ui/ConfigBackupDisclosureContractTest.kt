package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchCopy
import io.github.lionelsy.zoteroreader.ui.settings.CONFIG_BACKUP_WARNING_ICON_TAG
import io.github.lionelsy.zoteroreader.ui.settings.CONFIG_BACKUP_WARNING_TAG
import io.github.lionelsy.zoteroreader.ui.settings.ConfigBackupDisclosureCopy
import io.github.lionelsy.zoteroreader.ui.settings.ConfigBackupExportChoice
import io.github.lionelsy.zoteroreader.ui.settings.configBackupDialogCopy
import io.github.lionelsy.zoteroreader.ui.settings.configBackupWarningPalette
import io.github.lionelsy.zoteroreader.ui.theme.DarkStudyExtendedColors
import io.github.lionelsy.zoteroreader.ui.theme.LightStudyExtendedColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The configuration backup dialogs describe the file as what it is: a credential file. The copy
 * lives in `strings_settings.xml` (the shared warning and export inventory) and in
 * [ConfigBackupDisclosureCopy.importEffects] (the import effects sentence), so the wording itself
 * is asserted here through [ResourceFileAppStrings]; the rest pins that both dialogs actually show
 * it, as a warning, that the export dialog's progress choice starts checked, toggles from its
 * whole row and reaches the export, and that the reassuring half-sentence it replaces is gone.
 *
 * The dialog wiring itself is exercised by the instrumented `ConfigBackupDisclosureUiTest`.
 */
class ConfigBackupDisclosureContractTest {

    private val strings = ResourceFileAppStrings()

    /** The facts both dialogs have to agree on. */
    private val sharedFacts = listOf(
        "Zotero API Key",
        "长期刷新令牌",
        "相当于登录状态",
        "任何拿到这个文件又知道密码的人",
        "以只读方式查看"
    )

    @Test
    fun exportDisclosure_namesTheCredentialsTheFileHolds_andWhatALeakedFileAllows() {
        val facts = strings[R.string.settings_backup_secret_facts_export]
        assertTrue(facts.contains("备份文件里有已保存的 Zotero API Key 和 OneDrive 的长期刷新令牌"))
        assertTrue(
            "whoever holds the file and the passphrase can read the OneDrive",
            facts.contains("任何拿到这个文件又知道密码的人") &&
                facts.contains("以只读方式查看你 OneDrive 里的文件")
        )
        assertTrue(facts.contains("访问你的 Zotero 文库"))

        val advice = strings[R.string.settings_backup_advice_export]
        assertTrue("a strong passphrase used for nothing else", advice.contains("只用于此处的强密码"))
        assertTrue("file and passphrase kept apart", advice.contains("不要把备份文件和密码放在一起保管"))

        val details = strings[R.string.settings_backup_details_export]
        assertTrue(
            "the complete inventory, with the token named as long-lived",
            details.contains("Zotero API Key、OneDrive 应用 ID、长期刷新令牌和阅读偏好")
        )
        assertTrue(
            "the optional progress inventory names what the file carries",
            details.contains("勾选「包含本地阅读进度」时，文件里还会写入已读标记与最后阅读时间") &&
                details.contains("PDF 页码与总页数") &&
                details.contains("折叠与固定的分组")
        )
        assertTrue(
            "whether the progress leaves the device is decided by where the file is saved",
            details.contains("备份文件保存到哪里由你在系统选择器里决定") &&
                details.contains("存到云盘时这些进度也会离开本机")
        )
        assertFalse(
            "the dialog must not claim the exported progress stays on this device",
            details.contains("这些进度只在本机")
        )
        assertTrue(details.contains("AES-256-GCM"))
        assertTrue("a forgotten passphrase cannot be recovered", details.contains("忘记后无法恢复"))
    }

    @Test
    fun exportDisclosure_matchesWhatTheExportActuallyWrites() {
        val prefs = AppPreferences.createForTesting(strings = ResourceFileAppStrings())
        prefs.zoteroApiKey = "zotero-key-of-the-test"
        prefs.oneDriveClientId = "client-of-the-test"
        prefs.oneDriveRefreshToken = "refresh-token-of-the-test"
        prefs.oneDriveAccessToken = "access-token-of-the-test"

        val exported = ConfigBackupManager.capture(prefs, nowMillis = 1L)

        // The dialog says the file holds the Zotero API Key and the OneDrive refresh token: it does.
        assertEquals("zotero-key-of-the-test", exported.zotero?.apiKey)
        assertEquals("refresh-token-of-the-test", exported.oneDrive?.refreshToken)
        assertEquals("client-of-the-test", exported.oneDrive?.clientId)
    }

    @Test
    fun importDisclosure_statesTheSameFactsAndKeepsItsTruthfulEffectsText() {
        val facts = ConfigBackupDisclosureCopy.importEffects(strings)
        assertTrue(facts.contains(ZoteroAccountSwitchCopy.clearedLocalData(strings)))
        assertTrue(facts.contains("覆盖当前配置"))
        assertTrue(facts.contains("会先弹窗确认，确认后才清除"))
        // The import names the token the same way the export does.
        assertTrue(facts.contains("Zotero API Key、OneDrive 登录（长期刷新令牌，备份里有登录时）"))
        assertTrue(
            "the effects text says what happens to imported reading progress",
            facts.contains("备份带阅读进度时") &&
                facts.contains("已读标记和页码只补到本机还没有进度的条目和附件")
        )
        assertTrue(strings[R.string.settings_backup_advice_import].contains("把它和密码分开保管"))
    }

    @Test
    fun exportAndImportAgreeOnTheFactsAboutTheFile() {
        val export = strings[R.string.settings_backup_secret_facts_export]
        val import = strings[R.string.settings_backup_secret_facts_import]
        sharedFacts.forEach { fact ->
            assertTrue("export must state: $fact", export.contains(fact))
            assertTrue("import must state the same: $fact", import.contains(fact))
        }
    }

    @Test
    fun neitherDialogClaimsMoreSafetyThanTheFileHas() {
        val allCopy = listOf(
            strings[R.string.settings_backup_warning_title_export],
            strings[R.string.settings_backup_warning_title_import],
            strings[R.string.settings_backup_secret_facts_export],
            strings[R.string.settings_backup_advice_export],
            strings[R.string.settings_backup_details_export],
            strings[R.string.settings_backup_secret_facts_import],
            strings[R.string.settings_backup_advice_import],
            ConfigBackupDisclosureCopy.importEffects(strings)
        )
        allCopy.forEach { text ->
            for (overclaim in listOf("才能恢复", "不会被删除", "本地文库与 PDF 未被修改", "无法破解", "绝对安全")) {
                assertFalse("overclaim \"$overclaim\" in: $text", text.contains(overclaim))
            }
        }

        // "Read-only" is a statement about the OneDrive grant only. The Zotero Key's permissions
        // are whatever the user gave the Key, so the copy never calls that access read-only.
        listOf(
            strings[R.string.settings_backup_secret_facts_export],
            strings[R.string.settings_backup_secret_facts_import]
        )
            .flatMap { it.split("。") }
            .filter { it.contains("只读") }
            .forEach { sentence ->
                assertTrue("every read-only statement is about OneDrive: $sentence", sentence.contains("OneDrive"))
            }
    }

    @Test
    fun configBackupDialogCopy_putsTheSharedWarningFirstForBothDialogs() {
        val export = configBackupDialogCopy(isExport = true, strings = strings)
        assertEquals(strings[R.string.settings_backup_warning_title_export], export.title)
        assertEquals(strings[R.string.settings_backup_secret_facts_export], export.facts)
        assertEquals(strings[R.string.settings_backup_advice_export], export.advice)
        assertEquals(strings[R.string.settings_backup_details_export], export.body)
        assertEquals(export.sections, listOf(export.title, export.facts, export.advice, export.body))
        assertTrue("all four sections must be non-empty", export.sections.all { it.isNotBlank() })

        val import = configBackupDialogCopy(isExport = false, strings = strings)
        assertEquals(strings[R.string.settings_backup_warning_title_import], import.title)
        assertEquals(strings[R.string.settings_backup_secret_facts_import], import.facts)
        assertEquals(strings[R.string.settings_backup_advice_import], import.advice)
        assertEquals(ConfigBackupDisclosureCopy.importEffects(strings), import.body)
        assertEquals(import.sections, listOf(import.title, import.facts, import.advice, import.body))
        assertNotEquals("export and import warnings name their own action", export.title, import.title)

        val all = export.sections + import.sections
        assertFalse(all.any { it.contains("只有输入同一密码才能恢复") })
        assertFalse(all.any { it.contains("登录刷新令牌和阅读偏好") })
    }

    @Test
    fun exportDialogOffersProgressCheckedByDefault_andPassesItToTheExport() {
        val choice = ConfigBackupExportChoice()
        assertTrue("a new export dialog starts with progress included", choice.included)
        assertTrue(choice.includedFlow.value)
        assertTrue("no pending confirmation falls back to the included default", choice.consumePending())

        choice.toggle()
        assertFalse(choice.included)
        assertFalse(choice.includedFlow.value)
        choice.toggle()
        assertTrue(choice.included)

        // The chosen value is captured before the system picker opens and survives a later toggle.
        choice.setIncluded(false)
        choice.capturePending()
        choice.toggle()
        assertFalse("the captured pending choice is handed to the export", choice.consumePending())
        assertTrue("the captured choice is consumed once", choice.consumePending())

        // Reopening the dialog resets both the visible choice and any pending value.
        choice.setIncluded(false)
        choice.capturePending()
        choice.resetOnOpen()
        assertTrue("reopening the export dialog starts checked again", choice.included)
        assertTrue("a cancelled picker cannot reuse the previous pending choice", choice.consumePending())
    }

    @Test
    fun theWarningIsDrawnAsAWarning_notAsGreyBodyText() {
        for (extended in listOf(LightStudyExtendedColors, DarkStudyExtendedColors)) {
            val palette = configBackupWarningPalette(extended)
            assertEquals(extended.warningBg, palette.background)
            assertEquals(extended.warningBorder, palette.border)
            assertEquals(extended.warningText, palette.text)
        }
        assertNotEquals(LightStudyExtendedColors.warningBg, DarkStudyExtendedColors.warningBg)
        assertEquals("config_backup_secret_warning", CONFIG_BACKUP_WARNING_TAG)
        assertEquals("config_backup_secret_warning_icon", CONFIG_BACKUP_WARNING_ICON_TAG)
    }
}
