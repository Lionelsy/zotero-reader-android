package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.backup.BackupPassphraseStrength
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchCopy
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Wording of the settings surface, pinned at the resource layer.
 *
 * `MigratedResourceValuesTest` freezes every resource's decoded value; this test covers the other
 * half: placeholder sentences must expand to exactly the sentence the settings screen shows, so a
 * change in placeholder numbering or order fails. The credentials and file names passed here are
 * fixed test values.
 */
class SettingsCopyResourcesTest {

    private val strings = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    private val redirectUri = "https://login.microsoftonline.com/common/oauth2/nativeclient"

    @Test
    fun placeholderSentencesExpandLikeTheOldTemplates() {
        assertEquals("已同步 42 篇文献", strings.plural(R.plurals.settings_zotero_sync_count, 42, "42"))

        assertEquals(
            "链接应以 $redirectUri 开头。请回到浏览器地址栏复制完整地址（含 code=…）后再粘贴。",
            strings.format(R.string.settings_onedrive_callback_invalid_prefix, redirectUri)
        )
        assertEquals(
            "已复制回调地址：$redirectUri",
            strings.format(R.string.settings_onedrive_callback_copied, redirectUri)
        )
        assertEquals(
            "登录回调地址：$redirectUri",
            strings.format(R.string.settings_onedrive_redirect_uri_label, redirectUri)
        )
        assertEquals(
            "已打开 Edge；完成后会自动回到 App。",
            strings.format(R.string.settings_onedrive_browser_opened, "Edge")
        )
        assertEquals(
            "从浏览器地址栏复制以 $redirectUri 开头的完整链接（含 code=… 与 state=…）。" +
                "App 会校验登录状态与有效期，失败不会覆盖现有登录。",
            strings.format(R.string.settings_onedrive_callback_help, redirectUri)
        )
    }

    @Test
    fun localFolderSentencesKeepTheirPlaceholders() {
        assertEquals(
            "本地文件夹 PDF（可选）· 已连接",
            strings.format(R.string.settings_local_folder_row_title, "已连接")
        )
        assertEquals(
            "已授权读取文件夹：Zotero",
            strings.format(R.string.settings_local_folder_authorized, "Zotero")
        )
        assertEquals(
            "文件夹「Zotero」的读取权限已失效，请重新选择。",
            strings.format(R.string.settings_local_folder_permission_revoked, "Zotero")
        )
        assertEquals(
            "文件夹「Zotero」当前无法访问（授权仍在，但提供方不可用或文件夹已移动），请重新选择。",
            strings.format(R.string.settings_local_folder_unavailable, "Zotero")
        )
        assertEquals(
            "本地文件夹可读取：/storage/emulated/0/Zotero",
            strings.format(R.string.settings_local_folder_direct_accessible, "/storage/emulated/0/Zotero")
        )
        assertEquals(
            "系统不允许直接读取「/storage/emulated/0/Zotero」。请点下方「重新选择文件夹」，" +
                "改用系统文件选择器授权；应用不会自动改从 OneDrive 下载。",
            strings.format(
                R.string.settings_local_folder_direct_unreadable,
                "/storage/emulated/0/Zotero"
            )
        )
    }

    @Test
    fun multiPlaceholderSentencesUseTheNumberedOrderTheOldTemplatesHad() {
        assertEquals(
            "1.5 MB / 不限 · 3 个 PDF",
            strings.plural(R.plurals.settings_cache_usage_value, 3, "1.5 MB", "不限", 3)
        )
        assertEquals(
            "将删除 3 个已下载的 PDF（共 1.5 MB）。文献信息、笔记与阅读进度会保留。",
            strings.plural(R.plurals.settings_clear_cache_dialog_body, 3, 3, "1.5 MB")
        )
        assertEquals(
            "内置隐私文本读取失败（boom）。不影响正常使用；下面是应用内摘要。",
            strings.format(R.string.settings_privacy_load_failed, "boom")
        )
        assertEquals(
            "内置许可文本读取失败（boom）。该文件应位于 assets/licenses/LICENSE；" +
                "请重试或重新安装完整 APK。",
            strings.format(R.string.settings_license_load_failed, "boom", "LICENSE")
        )
    }

    @Test
    fun backupSentencesExpandLikeTheOldTemplates() {
        assertEquals(
            "导出失败：disk full",
            strings.format(R.string.settings_backup_export_failed, "disk full")
        )
        assertEquals(
            "导出失败：no entropy",
            strings.format(R.string.settings_backup_export_encrypt_failed, "no entropy")
        )
        assertEquals(
            "读取备份失败：io error",
            strings.format(R.string.settings_backup_read_failed, "io error")
        )
        assertEquals(
            "导出备份时密码至少 12 位，旧备份仍可用原密码导入；密码忘记后无法找回；本地文件夹授权需要在系统选择器里重新授权。",
            strings.format(
                R.string.settings_backup_passphrase_hint,
                ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
            )
        )
        assertEquals(
            "备份密码（至少 12 位）",
            strings.format(
                R.string.settings_backup_passphrase_label,
                ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
            )
        )
        assertEquals(
            "备份密码至少需要 12 位",
            strings.format(
                R.string.settings_backup_passphrase_too_short_dialog,
                ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
            )
        )
        assertEquals(
            "上次同步：3 分钟前",
            strings.format(R.string.settings_sync_last_synced, "3 分钟前")
        )
        assertEquals(
            "导入会用备份里的 Zotero API Key、OneDrive 登录（长期刷新令牌，备份里有登录时）和阅读偏好" +
                "覆盖当前配置。\n\n" +
                "备份属于另一个 Zotero 账号时，会先弹窗确认，确认后才清除上一个账号的" +
                "${ZoteroAccountSwitchCopy.clearedLocalData(strings)}；" +
                "同一账号（或本机还没有 Key）时这些配置都不动，只有备份里的缓存上限更小时，" +
                "超出上限的 PDF 会被自动清理。\n\n" +
                "备份带阅读进度时，导入后分组的折叠与固定状态立即与本机已有的取并集；" +
                "已读标记和页码只补到本机还没有进度的条目和附件，文库还没同步到的行在同步成功后补回。",
            ConfigBackupDisclosureCopy.importEffects(strings)
        )
    }

    @Test
    fun backupPassphraseLengthsAndStrengthHintsReadAsSentencesInBothLanguages() {
        assertEquals(12, ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH)
        assertEquals(8, ConfigBackupManager.IMPORT_MIN_PASSPHRASE_LENGTH)

        assertEquals(
            "导出备份时密码至少 12 位，旧备份仍可用原密码导入；密码忘记后无法找回；" +
                "本地文件夹授权需要在系统选择器里重新授权。",
            strings.format(
                R.string.settings_backup_passphrase_hint,
                ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
            )
        )
        assertEquals(
            "When exporting, the backup password must be at least 12 characters; older backups" +
                " can still be imported with their original password. A forgotten password can't" +
                " be recovered. Local folder access must be granted again in the system picker.",
            english.format(
                R.string.settings_backup_passphrase_hint,
                ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
            )
        )

        assertEquals(
            "强度偏弱：备份密码至少 12 位，不要全是空格或同一个字符；建议混合大小写字母、数字和符号",
            ConfigBackupPassphraseCopy.strengthHint(BackupPassphraseStrength.WEAK, strings)
        )
        assertEquals(
            "Weak: the backup password must be at least 12 characters and can't be all spaces" +
                " or one repeated character; mixing upper and lower case letters, digits," +
                " and symbols helps",
            ConfigBackupPassphraseCopy.strengthHint(BackupPassphraseStrength.WEAK, english)
        )
        assertEquals(
            "强度一般：已达到最低长度；混合大小写字母、数字和符号，或加长到 16 位以上会更安全",
            ConfigBackupPassphraseCopy.strengthHint(BackupPassphraseStrength.FAIR, strings)
        )
        assertEquals(
            "Fair: meets the minimum length; mixing upper and lower case letters, digits," +
                " and symbols, or using 16 or more characters, is safer",
            ConfigBackupPassphraseCopy.strengthHint(BackupPassphraseStrength.FAIR, english)
        )
        assertEquals(
            "强度较好：请把密码和备份文件分开保管",
            ConfigBackupPassphraseCopy.strengthHint(BackupPassphraseStrength.STRONG, strings)
        )
        assertEquals(
            "Strong: keep the password and the backup file in separate places",
            ConfigBackupPassphraseCopy.strengthHint(BackupPassphraseStrength.STRONG, english)
        )
        assertEquals(
            "备份密码太简单：不能全是空格或同一个字符",
            strings[R.string.settings_backup_passphrase_too_weak]
        )
        assertEquals(
            "The backup password is too simple: it can't be all spaces or one repeated character",
            english[R.string.settings_backup_passphrase_too_weak]
        )
    }

    @Test
    fun mergedDisclosureSentencesReadAsOneSentence() {
        assertEquals(
            "备份文件里有已保存的 Zotero API Key 和 OneDrive 的长期刷新令牌（相当于登录状态）。" +
                "任何拿到这个文件又知道密码的人，都能用其中的 Key 访问你的 Zotero 文库，" +
                "并以只读方式查看你 OneDrive 里的文件。",
            strings[R.string.settings_backup_secret_facts_export]
        )
        assertEquals(
            "备份包含 Zotero API Key、OneDrive 应用 ID、长期刷新令牌和阅读偏好，不含文库和 PDF。" +
                "勾选「包含本地阅读进度」时，文件里还会写入已读标记与最后阅读时间、PDF 页码与总页数，" +
                "以及折叠与固定的分组；" +
                "备份文件保存到哪里由你在系统选择器里决定，存到云盘时这些进度也会离开本机。" +
                "文件用 AES-256-GCM 加密，但能否被解开取决于密码：密码太简单可能被猜出，忘记后无法恢复。",
            strings[R.string.settings_backup_details_export]
        )
        assertEquals(
            "备份文件里有导出时保存的 Zotero API Key 和 OneDrive 的长期刷新令牌（相当于登录状态）。" +
                "任何拿到这个文件又知道密码的人，都能用其中的 Key 访问备份对应的 Zotero 文库，" +
                "并以只读方式查看对应 OneDrive 里的文件。",
            strings[R.string.settings_backup_secret_facts_import]
        )
    }

    @Test
    fun settingsActionConfirmationAndMissingBackupCopyArePinnedInBothLanguages() {
        assertEquals("备份缺少版本号，不能导入", strings[R.string.settings_backup_schema_missing])
        assertEquals(
            "This backup is missing its version number and can't be imported",
            english[R.string.settings_backup_schema_missing]
        )
        assertEquals("备份缺少应用包名，不能导入", strings[R.string.settings_backup_package_missing])
        assertEquals(
            "This backup is missing its app package name and can't be imported",
            english[R.string.settings_backup_package_missing]
        )

        assertEquals("重新拉取全部？", strings[R.string.settings_refetch_all_confirm_title])
        assertEquals("Re-fetch all items?", english[R.string.settings_refetch_all_confirm_title])
        assertEquals(
            "会重新拉取全部文献、笔记和附件信息，耗时和流量比增量同步多。",
            strings[R.string.settings_refetch_all_confirm_message]
        )
        assertEquals(
            "All item, note, and attachment information will be fetched again. This takes longer" +
                " and uses more data than an incremental sync.",
            english[R.string.settings_refetch_all_confirm_message]
        )
        assertEquals("重新拉取全部", strings[R.string.settings_refetch_all_confirm_action])
        assertEquals("Re-fetch all", english[R.string.settings_refetch_all_confirm_action])

        assertEquals("退出 OneDrive 登录？", strings[R.string.settings_sign_out_confirm_title])
        assertEquals("Sign out of OneDrive?", english[R.string.settings_sign_out_confirm_title])
        assertEquals(
            "退出后需重新登录才能从云端下载 PDF；本地文库、笔记和已下载的 PDF 缓存不会删除。",
            strings[R.string.settings_sign_out_confirm_message]
        )
        assertEquals(
            "After signing out, you will need to sign in again to download PDFs from the cloud." +
                " Your local library, notes, and downloaded PDF cache will be kept.",
            english[R.string.settings_sign_out_confirm_message]
        )
        assertEquals("退出登录", strings[R.string.settings_sign_out_confirm_action])
        assertEquals("Sign out", english[R.string.settings_sign_out_confirm_action])

        assertEquals("取消", strings[R.string.settings_confirmation_cancel])
        assertEquals("Cancel", english[R.string.settings_confirmation_cancel])
    }
}
