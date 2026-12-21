package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.sync.SyncNotificationModel
import io.github.lionelsy.zoteroreader.sync.SyncServiceCommand
import io.github.lionelsy.zoteroreader.sync.resolveSyncServiceCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TransferNotificationModelTest {

    private val chinese = FormattingStrings(ResourceFileAppStrings())
    private val english = EnglishTestStrings()

    private fun item(
        id: String,
        state: TransferItemState,
        key: String = "K$id"
    ) = TransferItemSnapshot(
        id = id,
        attachmentKey = key,
        displayName = "paper-$id.pdf",
        kind = TransferKind.TRANSLATION_BATCH,
        priority = TransferPriority.USER_BATCH,
        state = state
    )

    @Test
    fun syncOnlyDelegatesExactlyToTheLegacySyncNotificationModel() {
        val progress = SyncProgress(currentCount = 3, totalCount = 10)
        val model = TransferNotificationModel.from(
            AppWorkSnapshot(syncActive = true),
            progress,
            TransferQueueSnapshot(),
            chinese
        )
        val legacy = SyncNotificationModel.from(progress, chinese)
        assertEquals(legacy.title, model.title)
        assertEquals(legacy.text, model.text)
        assertEquals(legacy.bigText, model.bigText)
        assertEquals(legacy.progressPercent, model.progressPercent)
        assertEquals(legacy.indeterminate, model.indeterminate)
        assertEquals(legacy.cancelActionLabel, model.cancelActionLabel)
        assertEquals(TransferNotificationAction.CANCEL_SYNC, model.action)
    }

    @Test
    fun pdfOnlyReportsCompletedTotalActiveAndQueuedWithCancelTransfersAction() {
        val queue = TransferQueueSnapshot(
            items = listOf(
                item("1", TransferItemState.SUCCEEDED),
                item("2", TransferItemState.SUCCEEDED),
                item("3", TransferItemState.RUNNING),
                item("4", TransferItemState.QUEUED),
                item("6", TransferItemState.CANCELLED)
            ),
            activeCount = 1,
            queuedCount = 1
        )
        val model = TransferNotificationModel.from(
            AppWorkSnapshot(transferActive = true),
            SyncProgress(),
            queue,
            chinese
        )
        assertEquals(chinese[R.string.transfer_notification_title_pdf], model.title)
        assertEquals("已完成 2 / 4 · 下载中 1 项 · 排队 1 项", model.text)
        assertEquals(model.text, model.bigText)
        assertTrue(model.expandable)
        assertEquals(50, model.progressPercent)
        assertFalse(model.indeterminate)
        assertEquals(chinese[R.string.transfer_notification_action_cancel_download], model.cancelActionLabel)
        assertEquals(TransferNotificationAction.CANCEL_TRANSFERS, model.action)

        val noActive = TransferNotificationModel.from(
            AppWorkSnapshot(transferActive = true),
            SyncProgress(),
            queue.copy(activeCount = 0),
            chinese
        )
        assertEquals("已完成 2 / 4 · 排队 1 项", noActive.text)
        assertEquals(50, noActive.progressPercent)
    }

    @Test
    fun pdfOnlyWithoutKnownTotalIsIndeterminate() {
        val model = TransferNotificationModel.from(
            AppWorkSnapshot(transferActive = true),
            SyncProgress(),
            TransferQueueSnapshot(),
            chinese
        )
        assertEquals(0, model.progressPercent)
        assertTrue(model.indeterminate)
    }

    @Test
    fun mergedNotificationContainsBothLinesUsesSyncProgressAndCancelsAll() {
        val queue = TransferQueueSnapshot(
            items = listOf(
                item("1", TransferItemState.SUCCEEDED),
                item("2", TransferItemState.RUNNING),
                item("3", TransferItemState.QUEUED)
            ),
            queuedCount = 1
        )
        val model = TransferNotificationModel.from(
            AppWorkSnapshot(syncActive = true, transferActive = true),
            SyncProgress(currentCount = 4, totalCount = 10),
            queue,
            chinese
        )
        assertEquals(chinese[R.string.transfer_notification_title_sync_and_pdf], model.title)
        assertEquals("同步：已处理 4 / 10 条", model.text)
        assertTrue(model.bigText.contains("同步：已处理 4 / 10 条"))
        assertTrue(model.bigText.contains("PDF：已完成 1 / 3，排队 1"))
        assertEquals(40, model.progressPercent)
        assertFalse(model.indeterminate)
        assertTrue(model.expandable)
        assertEquals(chinese[R.string.transfer_notification_action_cancel_all], model.cancelActionLabel)
        assertEquals(TransferNotificationAction.CANCEL_ALL, model.action)

        val preparing = TransferNotificationModel.from(
            AppWorkSnapshot(syncActive = true, transferActive = true),
            SyncProgress(),
            queue,
            chinese
        )
        assertTrue(preparing.bigText.startsWith("同步：正在准备…"))
        assertTrue(preparing.indeterminate)
    }

    @Test
    fun englishCopyMirrorsChineseAndUsesTheSameActions() {
        val queue = TransferQueueSnapshot(
            items = listOf(item("1", TransferItemState.RUNNING))
        )
        val model = TransferNotificationModel.from(
            AppWorkSnapshot(syncActive = true, transferActive = true),
            SyncProgress(currentCount = 1, totalCount = 2),
            queue,
            english
        )
        assertEquals(english[R.string.transfer_notification_title_sync_and_pdf], model.title)
        assertEquals("Sync: 1 / 2 processed", model.text)
        assertTrue(model.bigText.contains("PDF: 0 / 1 done, 0 queued"))
        assertEquals(english[R.string.transfer_notification_action_cancel_all], model.cancelActionLabel)
        assertEquals(TransferNotificationAction.CANCEL_ALL, model.action)
    }

    @Test
    fun serviceCommandsMapAllThreeActionsAndDefaultToStart() {
        assertEquals(
            SyncServiceCommand.CANCEL,
            resolveSyncServiceCommand(SyncNotificationModel.ACTION_CANCEL_SYNC)
        )
        assertEquals(
            SyncServiceCommand.CANCEL_TRANSFERS,
            resolveSyncServiceCommand(TransferNotificationModel.ACTION_CANCEL_TRANSFERS)
        )
        assertEquals(
            SyncServiceCommand.CANCEL_ALL,
            resolveSyncServiceCommand(TransferNotificationModel.ACTION_CANCEL_ALL)
        )
        assertEquals(SyncServiceCommand.START, resolveSyncServiceCommand(null))
        assertEquals(SyncServiceCommand.START, resolveSyncServiceCommand(""))
        assertEquals(SyncServiceCommand.START, resolveSyncServiceCommand("unknown"))
    }

    /** Formats legacy `%1$d` placeholders the way Android Resources does. */
    private class FormattingStrings(private val base: ResourceFileAppStrings) : AppStrings {
        override fun get(id: Int): String = base[id]

        override fun format(id: Int, vararg args: Any?): String {
            val text = base.raw(id).replace(TYPED_PLACEHOLDER) { match ->
                "%${match.groupValues[1]}\$s"
            }
            return String.format(Locale.ROOT, text, *args.map { it.toString() }.toTypedArray())
        }

        override fun plural(id: Int, count: Int, vararg args: Any?): String =
            base.plural(id, count, *args)

        companion object {
            private val TYPED_PLACEHOLDER = Regex("""%(\d+)\${'$'}d""")
        }
    }
}
