package io.github.lionelsy.zoteroreader.ui.list

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.SyncStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the list-pane sync strip contract: wording comes from the shared vocabulary, numbers come
 * only from the structured counters, and the repository's own sentence is never echoed.
 */
class ListSyncBannerTest {

    private val strings: AppStrings = ResourceFileAppStrings()

    private fun progress(
        stage: SyncStage,
        current: Int = 0,
        total: Int = 0,
        isFullSync: Boolean = false,
        message: String = ""
    ) = SyncProgress(
        isRunning = true,
        stage = stage,
        message = message,
        currentCount = current,
        totalCount = total,
        isFullSync = isFullSync
    )

    @Test
    fun runningItemStageNeverEchoesRepositoryMessage() {
        val banner = resolveListSyncBanner(
            progress(
                stage = SyncStage.FETCHING_ITEMS,
                current = 40,
                total = 83,
                message = "正在同步文献与附件 (40/83)…"
            ),
            hasSyncedBefore = true,
            strings = strings
        )

        assertTrue(banner.isRunning)
        assertEquals("正在同步 83 处变更 · 已处理 40 / 83", banner.text)
        assertFalse("repository sentence must not leak", banner.text.contains("文献与附件"))
        assertFalse("counters must not be duplicated", banner.text.contains("(40/83)"))
        assertEquals(40f / 83f, banner.fraction!!, 1e-4f)
    }

    @Test
    fun firstSyncAndFullSyncUseTheirOwnWording() {
        val incremental = progress(SyncStage.FETCHING_ITEMS, current = 10, total = 6259)
        assertTrue(
            resolveListSyncBanner(incremental, hasSyncedBefore = false, strings = strings)
                .text.contains("首次同步")
        )

        val full = incremental.copy(isFullSync = true)
        assertTrue(
            resolveListSyncBanner(full, hasSyncedBefore = true, strings = strings)
                .text.contains("重新拉取整个文库")
        )
    }

    @Test
    fun nonItemStagesIgnoreStaleCountsAndShowNoNumbers() {
        val deleted = resolveListSyncBanner(
            progress(SyncStage.FETCHING_DELETED, current = 6259, total = 6259),
            hasSyncedBefore = true,
            strings = strings
        )
        assertEquals("正在清理云端已删除的内容…", deleted.text)
        assertNull(deleted.fraction)

        val indexing = resolveListSyncBanner(
            progress(SyncStage.REBUILDING_INDEX, current = 6259, total = 6259),
            hasSyncedBefore = true,
            strings = strings
        )
        assertEquals("正在更新本地索引…", indexing.text)
        assertNull(indexing.fraction)

        val checking = resolveListSyncBanner(
            progress(SyncStage.FETCHING_ITEMS, current = 0, total = 0),
            hasSyncedBefore = true,
            strings = strings
        )
        assertEquals("正在检查更新…", checking.text)
        assertNull(checking.fraction)
    }

    @Test
    fun fractionIsClampedToBounds() {
        val over = resolveListSyncBanner(
            progress(SyncStage.FETCHING_ITEMS, current = 200, total = 100),
            hasSyncedBefore = true,
            strings = strings
        )
        assertEquals(1f, over.fraction!!, 0f)
    }

    @Test
    fun idleProgressHasNoStripContent() {
        val idle = SyncProgress(isRunning = false, stage = SyncStage.IDLE)
        val banner = resolveListSyncBanner(idle, hasSyncedBefore = true, strings = strings)
        assertFalse(banner.isRunning)
        assertNull(banner.fraction)
        assertEquals("Idle progress must expose no strip text at all", "", banner.text)
    }

    @Test
    fun runningItemStageExcludesReplayedDuplicatesFromChangeCountAndDenominator() {
        val banner = resolveListSyncBanner(
            SyncProgress(
                isRunning = true,
                stage = SyncStage.FETCHING_ITEMS,
                currentCount = 6,
                totalCount = 7,
                papersChanged = 2,
                notesChanged = 1,
                replayedDuplicateCount = 4
            ),
            hasSyncedBefore = true,
            strings = strings
        )

        assertEquals("正在同步 3 处变更（论文 2 · 笔记 1） · 已处理 2 / 3", banner.text)
    }

    @Test
    fun runningItemStageDoesNotShowProcessedAboveEffectiveTotal() {
        val banner = resolveListSyncBanner(
            SyncProgress(
                isRunning = true,
                stage = SyncStage.FETCHING_ITEMS,
                currentCount = 2,
                totalCount = 2,
                papersChanged = 1,
                replayedDuplicateCount = 1
            ),
            hasSyncedBefore = true,
            strings = strings
        )

        assertEquals("正在同步 1 处变更（论文 1） · 已处理 1 / 1", banner.text)
    }

    @Test
    fun runningItemStageFractionExcludesReplayedDuplicates() {
        val excludingReplays = resolveListSyncBanner(
            SyncProgress(
                isRunning = true,
                stage = SyncStage.FETCHING_ITEMS,
                currentCount = 6,
                totalCount = 7,
                papersChanged = 2,
                notesChanged = 1,
                replayedDuplicateCount = 4
            ),
            hasSyncedBefore = true,
            strings = strings
        )

        assertEquals(2f / 3f, excludingReplays.fraction!!, 1e-4f)
        assertEquals(
            "正在同步 3 处变更（论文 2 · 笔记 1） · 已处理 2 / 3",
            excludingReplays.text
        )

        val allReplayed = resolveListSyncBanner(
            SyncProgress(
                isRunning = true,
                stage = SyncStage.FETCHING_ITEMS,
                currentCount = 5,
                totalCount = 5,
                replayedDuplicateCount = 5
            ),
            hasSyncedBefore = true,
            strings = strings
        )

        assertNull(allReplayed.fraction)
        assertEquals("正在检查更新…", allReplayed.text)
    }

    @Test
    fun runningItemStageShowsPendingParseWeakHint() {
        val banner = resolveListSyncBanner(
            SyncProgress(
                isRunning = true,
                stage = SyncStage.FETCHING_ITEMS,
                currentCount = 2,
                totalCount = 4,
                papersChanged = 3,
                pendingParseCount = 1
            ),
            hasSyncedBefore = true,
            strings = strings
        )

        assertEquals(
            "正在同步 4 处变更（论文 3） · 已处理 2 / 4，" +
                "另有 1 条记录解析失败，将在下次同步重试",
            banner.text
        )
    }
}
