package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The account-switch decision and wording shared by the Key change and the backup import.
 * Pure JVM: these tests lock the one rule both paths must agree on and the texts the user reads.
 */
class ZoteroAccountSwitchTest {

    private val strings = ResourceFileAppStrings()

    private fun keyInfo(userId: String, username: String) = ZoteroKeyInfo(
        userId = userId,
        username = username,
        key = "KEY_$userId",
        canReadLibrary = true
    )

    // -------------------------------------------------------------------------
    // Decision
    // -------------------------------------------------------------------------

    @Test
    fun aDeviceWithoutAZoteroAccountNeverSwitches() {
        // Fresh install, or "clear all data" followed by a restore: there is no previous account
        // whose local data could be lost, so nothing may be cleared and nothing needs consent.
        assertFalse(ZoteroAccountSwitchPolicy.isAccountSwitch(null, "123456"))
        assertFalse(ZoteroAccountSwitchPolicy.isAccountSwitch("", "123456"))
        assertFalse(ZoteroAccountSwitchPolicy.isAccountSwitch("   ", "123456"))
        assertFalse(ZoteroAccountSwitchPolicy.isAccountSwitch(null, null))
        assertNull(ZoteroAccountSwitchPolicy.between(null, null, "123456", "alice"))
    }

    @Test
    fun theSameAccountIsNotASwitch() {
        assertFalse(ZoteroAccountSwitchPolicy.isAccountSwitch("123456", "123456"))
        // The stored ID and the reported ID are compared trimmed, as both callers pass them.
        assertFalse(ZoteroAccountSwitchPolicy.isAccountSwitch(" 123456 ", "123456 "))
        assertNull(ZoteroAccountSwitchPolicy.between("123456", "alice", "123456", "alice"))
    }

    @Test
    fun anotherAccountIsASwitch() {
        assertTrue(ZoteroAccountSwitchPolicy.isAccountSwitch("123456", "999999"))
        assertTrue(ZoteroAccountSwitchPolicy.isAccountSwitch("123456", null))
        assertTrue(
            "a blank incoming ID cannot be proven to be the same account",
            ZoteroAccountSwitchPolicy.isAccountSwitch("123456", "  ")
        )

        val keySwitch = ZoteroAccountSwitchPolicy.between("123456", "alice", "999999", "bob")
        assertNotNull(keySwitch)
        assertEquals("123456", keySwitch!!.current.userId)
        assertEquals("alice", keySwitch.current.username)
        assertEquals("999999", keySwitch.incoming.userId)
        assertEquals("bob", keySwitch.incoming.username)

        val backupSwitch = ZoteroAccountSwitchPolicy.between(
            currentUserId = "123456",
            currentUsername = "alice",
            incomingUserId = "999999",
            incomingUsername = "bob"
        )
        assertNotNull(backupSwitch)
        assertEquals(keySwitch, backupSwitch)
    }

    // -------------------------------------------------------------------------
    // Labels
    // -------------------------------------------------------------------------

    @Test
    fun accountLabelsNameTheUserAndKeepTheIdAsTheStableIdentity() {
        assertEquals(
            strings.format(R.string.data_zotero_account_switch_label_with_id, "alice", "123456"),
            ZoteroAccountLabel("123456", "alice").display(strings)
        )
        assertEquals("ID 123456", ZoteroAccountLabel("123456", null).display(strings))
        assertEquals("ID 123456", ZoteroAccountLabel("123456", "  ").display(strings))
        assertEquals("ID 123456", ZoteroAccountLabel(" 123456 ", "123456").display(strings))
        assertEquals(
            strings[R.string.data_zotero_account_switch_label_unknown],
            ZoteroAccountLabel(null, null).display(strings)
        )
    }

    // -------------------------------------------------------------------------
    // Wording: every message says what is deleted and what cannot come back
    // -------------------------------------------------------------------------

    private val switch = ZoteroAccountSwitch(
        current = ZoteroAccountLabel("123456", "alice"),
        incoming = ZoteroAccountLabel("999999", "bob")
    )

    private fun accountLabel(name: String, id: String): String =
        strings.format(R.string.data_zotero_account_switch_label_with_id, name, id)

    private fun expectedImportConfirmation(restored: String): String = strings.format(
        R.string.data_zotero_account_switch_import_confirmation,
        accountLabel("bob", "999999"),
        accountLabel("alice", "123456"),
        ZoteroAccountSwitchCopy.clearedLocalData(strings),
        restored,
        ZoteroAccountSwitchCopy.irrecoverable(strings)
    )

    private fun expectedImportConfirmationWithProgress(restored: String): String = strings.format(
        R.string.data_zotero_account_switch_import_confirmation_with_progress,
        accountLabel("bob", "999999"),
        accountLabel("alice", "123456"),
        ZoteroAccountSwitchCopy.clearedLocalData(strings),
        restored
    )

    private fun assertDisclosesLoss(message: String) {
        assertTrue(
            "must name everything an account switch deletes:\n$message",
            message.contains(ZoteroAccountSwitchCopy.clearedLocalData(strings))
        )
        for (part in listOf("本地文库", "已读标记", "阅读位置", "已下载 PDF")) {
            assertTrue("'$part' must be listed as deleted:\n$message", message.contains(part))
        }
        assertTrue(
            "must say that read marks and reading positions cannot be recovered:\n$message",
            message.contains("已读标记与阅读位置") && message.contains("无法恢复")
        )
        // …and must not promise the opposite anywhere.
        assertFalse("must not claim the library survives:\n$message", message.contains("不会被删除"))
        assertFalse("must not claim the library survives:\n$message", message.contains("未被修改"))
        assertFalse("must not claim read marks survive:\n$message", message.contains("阅读进度会保留"))
    }

    @Test
    fun importConfirmation_namesBothAccounts_disclosesTheLoss_andOffersACleanCancel() {
        val message = ZoteroAccountSwitchCopy.importConfirmation(
            switch,
            restored = "Zotero Key、OneDrive 登录、阅读偏好",
            strings = strings
        )
        assertDisclosesLoss(message)
        assertEquals(
            expectedImportConfirmation("Zotero Key、OneDrive 登录、阅读偏好"),
            message
        )
        assertTrue(message.contains(accountLabel("bob", "999999")))
        assertTrue(message.contains(accountLabel("alice", "123456")))
        assertTrue(
            message.endsWith(
                strings.raw(R.string.data_zotero_account_switch_import_confirmation)
                    .substringAfterLast("\n\n")
            )
        )
    }

    @Test
    fun importConfirmation_onlyPromisesWhatThisBackupRestores() {
        // A backup exported while signed out of OneDrive brings no login: the dialog must not
        // tell the user one will be restored (the device's own session is what stays).
        val message = ZoteroAccountSwitchCopy.importConfirmation(
            switch,
            restored = "Zotero Key",
            strings = strings
        )
        assertEquals(expectedImportConfirmation("Zotero Key"), message)
        assertFalse(message.contains("OneDrive 登录"))
        assertFalse(message.contains("阅读偏好"))
    }

    @Test
    fun importConfirmation_withProgress_doesNotClaimTheBackupProgressIsLost() {
        val message = ZoteroAccountSwitchCopy.importConfirmation(
            switch,
            restored = "Zotero Key、阅读进度",
            strings = strings,
            readingProgressCarried = true
        )
        assertEquals(expectedImportConfirmationWithProgress("Zotero Key、阅读进度"), message)
        assertTrue(message.contains(ZoteroAccountSwitchCopy.clearedLocalData(strings)))
        assertTrue(
            "only the previous account's progress is lost:\n$message",
            message.contains("上一个账号的已读标记与阅读位置不会带入新账号")
        )
        assertFalse(
            "the backup restores its own progress, so the unrecoverable sentence must not appear:\n$message",
            message.contains(ZoteroAccountSwitchCopy.irrecoverable(strings))
        )
    }

    @Test
    fun keyConfirmation_namesBothAccounts_disclosesTheLoss_andKeepsTheOldKeyOnCancel() {
        val message = ZoteroAccountSwitchCopy.keyConfirmation(switch, strings)
        assertDisclosesLoss(message)
        assertEquals(
            strings.format(
                R.string.data_zotero_account_switch_key_confirmation,
                accountLabel("bob", "999999"),
                accountLabel("alice", "123456"),
                ZoteroAccountSwitchCopy.clearedLocalData(strings),
                ZoteroAccountSwitchCopy.irrecoverable(strings)
            ),
            message
        )
        assertTrue(message.contains(accountLabel("bob", "999999")))
        assertTrue(message.contains(accountLabel("alice", "123456")))
    }

    @Test
    fun resultMessages_afterASwitch_sayThatLocalDataWasCleared() {
        val importResult = ZoteroAccountSwitchCopy.importSwitchedAccount(
            "Zotero Key、阅读偏好",
            strings
        )
        assertEquals(
            strings.format(
                R.string.data_zotero_account_switch_import_switched_account,
                "Zotero Key、阅读偏好",
                ZoteroAccountSwitchCopy.clearedLocalData(strings)
            ),
            importResult
        )
        assertDisclosesLoss(importResult)

        val keyResult = ZoteroAccountSwitchCopy.keySavedAfterSwitch(
            keyInfo("999999", "bob"),
            statusLabel = "只读验证通过",
            strings = strings
        )
        assertEquals(
            strings.format(
                R.string.data_zotero_account_switch_key_saved_after_switch,
                "bob",
                "只读验证通过",
                ZoteroAccountSwitchCopy.clearedLocalData(strings)
            ),
            keyResult
        )
        assertDisclosesLoss(keyResult)
    }

    @Test
    fun cancelMessages_stateThatNothingChanged() {
        for (message in listOf(
            strings[R.string.data_zotero_account_switch_import_cancelled],
            strings[R.string.data_zotero_account_switch_key_change_cancelled]
        )) {
            assertTrue(message, message.startsWith("已取消"))
            assertTrue(message, message.contains("本地数据未改动"))
            assertFalse(message, message.contains(ZoteroAccountSwitchCopy.clearedLocalData(strings)))
        }
    }

    // -------------------------------------------------------------------------
    // When a save does not go through: the message says exactly what was left behind
    // -------------------------------------------------------------------------

    @Test
    fun aFailedSaveThatChangedNothing_mustNotMentionALoss() {
        val message = strings[R.string.data_zotero_account_switch_key_save_failed_nothing_changed]
        assertTrue(message.contains("没有保存成功"))
        assertTrue(message.contains("本地数据都没有改动"))
        assertFalse("nothing was cleared, so nothing may be reported as cleared:\n$message", message.contains("清除"))
    }

    @Test
    fun aFailedSaveAfterTheClear_mustNotHideTheLoss() {
        val message = ZoteroAccountSwitchCopy.keySaveFailedAfterClear(strings)
        assertTrue(message.contains("没有保存成功"))
        assertTrue("the library is already gone:\n$message", message.contains("本地文库已经清除"))
        assertTrue(message.contains(ZoteroAccountSwitchCopy.irrecoverable(strings)))
        assertTrue("the PDF cache is cleared by a callback, so it can only be reported as maybe:\n$message", message.contains("可能已被清除"))
        assertTrue(message.contains("请重新验证并保存 Key"))
    }

    @Test
    fun anOutdatedConfirmation_saysTheKeyWasNotSaved() {
        val message = strings[R.string.data_zotero_account_switch_key_confirmation_outdated]
        assertTrue(message.contains("账号已经变化"))
        assertTrue(message.contains("新 Key 没有保存"))
        assertFalse("nothing was cleared, so nothing may be reported as cleared:\n$message", message.contains("清除"))
    }
}
