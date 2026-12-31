package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.sync.transfer.TransferCancelReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Copy shown when a transfer ends without success. The system timeout has its own wording; every
 * other cancel reason shares the generic prefetch-cancelled wording. Only the reason chooses the
 * copy, in both languages, regardless of the notice id or attachment key.
 */
class TransferCancelNoticeCopyTest {

    @Test
    fun systemTimeoutNoticeUsesTheSystemTimeoutCopy() {
        val chinese = ResourceFileAppStrings()
        val english = EnglishTestStrings()
        val notice = TransferNotice(
            id = 1L,
            reason = TransferCancelReason.SYSTEM_TIMEOUT,
            attachmentKey = "key-1"
        )

        val chineseTimeout = chinese[R.string.transfer_system_timeout_notice]
        val englishTimeout = english[R.string.transfer_system_timeout_notice]
        assertTrue("the timeout copy is defined in Chinese", chineseTimeout.isNotBlank())
        assertTrue("the timeout copy is defined in English", englishTimeout.isNotBlank())
        assertEquals(chineseTimeout, transferCancelNoticeMessage(notice, chinese))
        assertEquals(englishTimeout, transferCancelNoticeMessage(notice, english))
        assertNotEquals(
            "the timeout notice must not fall back to the generic cancelled copy",
            chinese[R.string.viewmodel_prefetch_cancelled],
            transferCancelNoticeMessage(notice, chinese)
        )
        assertNotEquals(
            "the timeout notice must not fall back to the generic cancelled copy",
            english[R.string.viewmodel_prefetch_cancelled],
            transferCancelNoticeMessage(notice, english)
        )
    }

    @Test
    fun everyOtherCancelReasonUsesThePrefetchCancelledCopy() {
        val chinese = ResourceFileAppStrings()
        val english = EnglishTestStrings()
        val otherReasons = TransferCancelReason.entries.filter { it != TransferCancelReason.SYSTEM_TIMEOUT }
        assertEquals("six reasons besides the system timeout", 6, otherReasons.size)

        val chineseCopy = chinese[R.string.viewmodel_prefetch_cancelled]
        val englishCopy = english[R.string.viewmodel_prefetch_cancelled]
        assertNotEquals(chinese[R.string.transfer_system_timeout_notice], chineseCopy)
        assertNotEquals(english[R.string.transfer_system_timeout_notice], englishCopy)

        otherReasons.forEach { reason ->
            val notice = TransferNotice(id = 7L, reason = reason, attachmentKey = "key-1")
            assertEquals(
                "Chinese copy for $reason",
                chineseCopy,
                transferCancelNoticeMessage(notice, chinese)
            )
            assertEquals(
                "English copy for $reason",
                englishCopy,
                transferCancelNoticeMessage(notice, english)
            )
        }
    }

    @Test
    fun noticeCopyIgnoresAttachmentKeyAndId() {
        val chinese = ResourceFileAppStrings()
        val english = EnglishTestStrings()
        TransferCancelReason.entries.forEach { reason ->
            val withKey = TransferNotice(id = 1L, reason = reason, attachmentKey = "key-1")
            val withoutKey = TransferNotice(id = Long.MAX_VALUE, reason = reason, attachmentKey = null)
            assertEquals(
                "Chinese copy must not depend on the notice id or attachment key for $reason",
                transferCancelNoticeMessage(withKey, chinese),
                transferCancelNoticeMessage(withoutKey, chinese)
            )
            assertEquals(
                "English copy must not depend on the notice id or attachment key for $reason",
                transferCancelNoticeMessage(withKey, english),
                transferCancelNoticeMessage(withoutKey, english)
            )
        }

        val timeoutWithKey = TransferNotice(
            id = 1L,
            reason = TransferCancelReason.SYSTEM_TIMEOUT,
            attachmentKey = "key-1"
        )
        val timeoutWithoutKey = TransferNotice(
            id = 2L,
            reason = TransferCancelReason.SYSTEM_TIMEOUT,
            attachmentKey = null
        )
        assertEquals(
            chinese[R.string.transfer_system_timeout_notice],
            transferCancelNoticeMessage(timeoutWithKey, chinese)
        )
        assertEquals(
            chinese[R.string.transfer_system_timeout_notice],
            transferCancelNoticeMessage(timeoutWithoutKey, chinese)
        )
        assertEquals(
            english[R.string.transfer_system_timeout_notice],
            transferCancelNoticeMessage(timeoutWithKey, english)
        )
        assertEquals(
            english[R.string.transfer_system_timeout_notice],
            transferCancelNoticeMessage(timeoutWithoutKey, english)
        )
    }
}
