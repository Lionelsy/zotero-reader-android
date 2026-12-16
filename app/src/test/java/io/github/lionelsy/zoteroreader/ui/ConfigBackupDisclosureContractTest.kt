package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchCopy
import io.github.lionelsy.zoteroreader.ui.settings.ConfigBackupDisclosureCopy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The configuration backup dialogs describe the file as what it is: a credential file. The copy
 * lives in `strings_settings.xml` (the shared warning and export inventory) and in
 * [ConfigBackupDisclosureCopy.importEffects] (the import effects sentence), so the wording itself
 * is asserted here through [ResourceFileAppStrings]; the rest pins that both dialogs actually show
 * it, as a warning, that the export dialog's progress choice starts checked, toggles from its
 * whole row and reaches the export, and that the reassuring half-sentence it replaces is gone.
 *
 * Source-level checks are used for the wiring only, because the dialogs are Compose and cannot be
 * rendered on a plain JVM.
 */
class ConfigBackupDisclosureContractTest {

    private val strings = ResourceFileAppStrings()

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(text: String, startMarker: String, endMarker: String): String {
        val start = text.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = text.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return text.substring(start, end)
    }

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

    /** A `stringResource(R.string.<name>)` call, allowing the named `id =` argument too. */
    private fun resourceCall(name: String) =
        Regex("""stringResource\(\s*(?:id\s*=\s*)?R\.string\.$name\s*\)""")

    @Test
    fun bothDialogsOpenWithTheWarningBuiltFromTheSharedCopy() {
        val settings = source("ui/settings/SettingsScreen.kt")
        val dialog = blockBetween(
            settings,
            "mode?.takeIf { accountSwitch == null }?.let { currentMode ->",
            "confirmButton = {"
        )

        // The warning comes first, ahead of the passphrase field, and on both paths. The export
        // branch is found from the first warning call: the dialog title has its own `if (isExport)`
        // block and must not be mistaken for it.
        val firstWarning = dialog.indexOf("ConfigBackupSecretWarning(")
        assertTrue("missing ConfigBackupSecretWarning call", firstWarning >= 0)
        val exportBranch = dialog.substring(
            dialog.lastIndexOf("if (isExport) {", firstWarning),
            dialog.indexOf("} else {", firstWarning)
        )
        // Everything from the export warning's last line up to the confirm button is the import side.
        val importBranch = dialog.substring(
            dialog.indexOf("advice = stringResource(R.string.settings_backup_advice_export)")
        )
        assertEquals(2, Regex("""ConfigBackupSecretWarning\(""").findAll(dialog).count())
        assertTrue(
            "export warning title, facts and advice",
            resourceCall("settings_backup_warning_title_export").containsMatchIn(exportBranch) &&
                resourceCall("settings_backup_secret_facts_export").containsMatchIn(exportBranch) &&
                resourceCall("settings_backup_advice_export").containsMatchIn(exportBranch)
        )
        assertTrue(
            "import warning title, facts and advice",
            resourceCall("settings_backup_warning_title_import").containsMatchIn(importBranch) &&
                resourceCall("settings_backup_secret_facts_import").containsMatchIn(importBranch) &&
                resourceCall("settings_backup_advice_import").containsMatchIn(importBranch)
        )
        assertTrue(dialog.indexOf("ConfigBackupSecretWarning(") < dialog.indexOf("OutlinedTextField("))

        // The body text is the shared copy too…
        assertTrue(
            "the body text under the warning is the shared copy",
            Regex(
                """text = if \(isExport\) \{\s+""" +
                    """stringResource\(\s*(?:id = )?R\.string\.settings_backup_details_export\s*\)\s+""" +
                    """\} else \{\s+ConfigBackupDisclosureCopy\.importEffects\(strings\)\s+\},"""
            ).containsMatchIn(dialog)
        )
        // …and the reassuring half-sentence it replaces is gone from the screen.
        assertFalse(settings.contains("只有输入同一密码才能恢复"))
        assertFalse(settings.contains("登录刷新令牌和阅读偏好"))
    }

    @Test
    fun exportDialogOffersProgressCheckedByDefault_andPassesItToTheExport() {
        val settings = source("ui/settings/SettingsScreen.kt")
        val card = blockBetween(
            settings,
            "private fun ConfigBackupCard(",
            "private fun defaultBackupFileName(): String {"
        )
        assertTrue(
            "the progress choice starts checked and stays dialog state",
            card.contains("var includeProgress by remember { mutableStateOf(true) }")
        )
        assertFalse(
            "the checkbox must not persist: it is not part of the saved state",
            card.contains("includeProgress by rememberSaveable")
        )

        val dialog = blockBetween(
            card,
            "mode?.takeIf { accountSwitch == null }?.let { currentMode ->",
            "confirmButton = {"
        )
        assertTrue(
            "the export dialog shows the progress checkbox with its own copy",
            dialog.contains("checked = includeProgress") &&
                resourceCall("settings_backup_export_include_progress").containsMatchIn(dialog)
        )
        // The label runs over several lines, so the whole row has to toggle, not only the box:
        // the box itself is given no click handling of its own.
        assertTrue(
            "the whole progress row toggles the choice",
            dialog.contains(".toggleable(") &&
                dialog.contains("value = includeProgress") &&
                dialog.contains("onCheckedChange = null")
        )

        // The system document picker returns after the dialog closed, so the choice has to be kept
        // with the pending passphrase and handed to the export that runs from that callback.
        assertTrue(card.contains("val withProgress = pendingExportIncludeProgress"))
        assertTrue(card.contains("pendingExportIncludeProgress = includeProgress"))
        assertTrue(card.contains("onExport(pass, withProgress)"))
    }

    @Test
    fun theWarningIsDrawnAsAWarning_notAsGreyBodyText() {
        val warning = blockBetween(
            source("ui/settings/ConfigBackupDisclosure.kt"),
            "internal fun ConfigBackupSecretWarning(",
            "\n}\n"
        )
        assertTrue("warning surface", warning.contains("color = extended.warningBg"))
        assertTrue("warning border", warning.contains("border = BorderStroke(1.dp, extended.warningBorder)"))
        assertTrue("warning icon, so the state is not carried by tint alone", warning.contains("Icons.Rounded.WarningAmber"))
        assertTrue("title in the warning colour", warning.contains("color = extended.warningText"))
        // The facts and advice are separate paragraphs in the theme's body style.
        assertTrue(warning.contains("text = facts,"))
        assertTrue(warning.contains("text = advice,"))
    }

    @Test
    fun backupActionsRunOutsideTheScreensCompositionScope() {
        // An import wipes the previous account's library before it writes. The Activity rebuilds
        // for a language, dark-mode or font-size change, so the coroutine must belong to the
        // ViewModel; the screen and the ViewModel need Compose/an Application to run, which is why
        // this wiring is read from the source.
        val settings = source("ui/settings/SettingsScreen.kt")
        val signature = blockBetween(
            settings,
            "fun SettingsScreen(",
            "oneDriveSignInPending: Boolean"
        )
        assertTrue(
            "the screen must accept a launcher that outlives its composition",
            signature.contains("onRunConfigBackupAction: ((suspend () -> Unit) -> Unit)? = null")
        )
        assertTrue(
            "the screen must learn about an action that survived its rebuild",
            signature.contains("configBackupBusy: Boolean = false")
        )
        assertTrue(
            "the shared busy state must include a config-backup action that outlived its rebuild",
            settings.contains("val busy = isSyncing || isClearingAllData || configBackupBusy")
        )
        val cardCall = blockBetween(
            settings,
            "ConfigBackupCard(",
            "onExport = onExportConfigBackup"
        )
        assertTrue(
            "a rebuilt card must not offer a second import or export while the first still runs",
            cardCall.contains("enabled = !busy,")
        )

        val card = blockBetween(
            settings,
            "private fun ConfigBackupCard(",
            "private fun defaultBackupFileName(): String {"
        )
        assertEquals(
            "each card action must go through the injected launcher",
            4,
            Regex("""\brunAction \{""").findAll(card).count()
        )
        assertEquals(
            "the composition scope may only remain as the preview/host fallback",
            1,
            Regex("""\bscope\.launch \{""").findAll(card).count()
        )
        assertTrue(card.contains("launchAction ?: { block -> scope.launch { block() } }"))

        val mainScreen = source("ui/MainScreen.kt")
        assertTrue(
            "MainScreen must supply the ViewModel-scoped launcher",
            mainScreen.contains("onRunConfigBackupAction = viewModel::launchConfigBackupAction")
        )
        assertTrue(
            "MainScreen must pass the busy flag next to the launcher",
            mainScreen.contains("val configBackupBusy by viewModel.configBackupBusy.collectAsStateWithLifecycle()") &&
                mainScreen.contains("configBackupBusy = configBackupBusy")
        )
        val viewModel = source("ui/MainViewModel.kt")
        val launch = blockBetween(
            viewModel,
            "    /** True while an action started by [launchConfigBackupAction] is still running. */",
            "    fun openNote("
        )
        assertTrue(
            "the action must run in the ViewModel scope, not the screen's",
            launch.contains("viewModelScope.launch {") && launch.contains("action()")
        )
        assertTrue(
            "the action outlives the card's own busy state, so a second one is refused meanwhile",
            launch.contains("if (!configBackupActionGate.enter()) return@launch")
        )
        assertTrue(
            "the gate and the busy flag are released however the action ends",
            launch.contains("} finally {") &&
                launch.contains("configBackupActionGate.leave()") &&
                launch.contains("_configBackupBusy.value = false")
        )
    }
}
