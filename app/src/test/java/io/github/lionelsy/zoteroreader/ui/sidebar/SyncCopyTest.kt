package io.github.lionelsy.zoteroreader.ui.sidebar

import io.github.lionelsy.zoteroreader.R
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
 * Locks the user-facing sync vocabulary shared by the sidebar, the list strip and the
 * completion snackbar. Pure JVM: no Compose, no Android runtime.
 */
class SyncCopyTest {

    /** The shared sync vocabulary reads its wording from the default (Chinese) resources. */
    private val strings: AppStrings = ResourceFileAppStrings()

    @Test
    fun progressFraction_onlyUsesStagesWhoseCountersAreCurrent() {
        val items = SyncProgress(
            isRunning = true,
            stage = SyncStage.FETCHING_ITEMS,
            currentCount = 50,
            totalCount = 100
        )
        assertEquals(0.5f, SyncCopy.progressFraction(items)!!, 0.0001f)
        assertEquals(
            0.25f,
            SyncCopy.progressFraction(
                items.copy(stage = SyncStage.FETCHING_COLLECTIONS, currentCount = 25)
            )!!,
            0.0001f
        )

        // Deletion/index stages reuse the previous item counters, so a determinate bar would lie.
        assertNull(SyncCopy.progressFraction(items.copy(stage = SyncStage.FETCHING_DELETED)))
        assertNull(SyncCopy.progressFraction(items.copy(stage = SyncStage.REBUILDING_INDEX)))
        assertNull(SyncCopy.progressFraction(items.copy(totalCount = 0)))
        assertNull(SyncCopy.progressFraction(items.copy(isRunning = false)))
    }

    @Test
    fun retryLine_isStageIndependentAndDoesNotMislabelServerBackoffAsNetwork() {
        val retrying = SyncProgress(
            isRunning = true,
            stage = SyncStage.FETCHING_DELETED,
            retryAttempt = 2,
            retryDelaySeconds = 5
        )
        val line = SyncCopy.progressLine(retrying, strings = strings)
        assertTrue("Expected retry wording, got: $line", line.contains("正在重试（第 2 次）"))
        assertTrue("Expected countdown, got: $line", line.contains("5 秒后继续"))
        assertFalse("Rate limiting must not be labelled a network problem", line.contains("网络不稳定"))

        val noCountdown = SyncCopy.progressLine(retrying.copy(retryDelaySeconds = 0), strings = strings)
        assertEquals("正在重试（第 2 次）…", noCountdown)
    }

    @Test
    fun progressLine_distinguishesFirstFullAndIncrementalRuns() {
        val first = SyncProgress(
            isRunning = true,
            stage = SyncStage.FETCHING_ITEMS,
            currentCount = 3,
            totalCount = 10
        )
        assertTrue(SyncCopy.progressLine(first, hasSyncedBefore = false, strings = strings).contains("首次同步"))

        val full = first.copy(isFullSync = true)
        assertTrue(SyncCopy.progressLine(full, strings = strings).contains("重新拉取整个文库"))

        val incremental = first.copy(
            isFullSync = false,
            papersChanged = 4,
            notesChanged = 6,
            deletedCount = 1
        )
        val incrementalLine = SyncCopy.progressLine(incremental, strings = strings)
        assertTrue(incrementalLine.contains("正在同步 10 处变更"))
        assertTrue(incrementalLine.contains("论文 4"))
        assertTrue(incrementalLine.contains("笔记 6"))
        assertTrue(incrementalLine.contains("已清理 1 处删除记录"))
        assertFalse(
            "Deletion tombstones are not part of totalCount and must stay outside the bracket",
            incrementalLine.contains("删除 1）")
        )
    }

    /**
     * The incremental sentence reuses `%1$s` for the total count; the expanded text must equal
     * the old Kotlin template with the breakdown bracket and deletion suffix.
     */
    @Test
    fun progressLine_expandsRepeatedTotalPlaceholderInTheIncrementalSentence() {
        val progress = SyncProgress(
            isRunning = true,
            stage = SyncStage.FETCHING_ITEMS,
            currentCount = 3,
            totalCount = 10,
            papersChanged = 4,
            notesChanged = 6,
            deletedCount = 1
        )
        assertEquals(
            "正在同步 10 处变更（论文 4 · 笔记 6） · 已处理 3 / 10，已清理 1 处删除记录",
            SyncCopy.progressLine(progress, strings = strings)
        )
    }

    @Test
    fun progressLine_showsSuccessfulResponseBackoffAsCooldown() {
        val cooling = SyncProgress(
            isRunning = true,
            stage = SyncStage.FETCHING_ITEMS,
            totalCount = 10,
            cooldownSeconds = 4
        )
        assertEquals("服务器请求冷却中，4 秒后继续…", SyncCopy.progressLine(cooling, strings = strings))
    }

    @Test
    fun completionMessage_coversUpToDateFirstFullAndIncremental() {
        val upToDate = SyncProgress(stage = SyncStage.COMPLETED, totalCount = 0)
        assertEquals(
            strings[R.string.sidebar_sync_copy_up_to_date],
            SyncCopy.completionMessage(upToDate, forceFullSync = false, strings = strings)
        )

        val deletedOnly = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 0,
            deletedCount = 3
        )
        assertEquals(
            "已清理 3 处删除记录",
            SyncCopy.completionMessage(deletedOnly, forceFullSync = false, strings = strings)
        )

        val first = SyncProgress(stage = SyncStage.COMPLETED, totalCount = 12)
        assertEquals(
            "首次同步完成（12 条）",
            SyncCopy.completionMessage(first, forceFullSync = false, hasSyncedBefore = false, strings = strings)
        )

        val full = first.copy(isFullSync = true)
        assertEquals(
            "已重新拉取整个文库（12 条）",
            SyncCopy.completionMessage(full, forceFullSync = true, strings = strings)
        )

        val incremental = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 8,
            papersChanged = 5,
            notesChanged = 2,
            deletedCount = 1
        )
        assertEquals(
            "已更新 8 处变更（论文 5 · 笔记 2），已清理 1 处删除记录",
            SyncCopy.completionMessage(incremental, forceFullSync = false, strings = strings)
        )

        val withSkipped = incremental.copy(papersChanged = 4, deletedCount = 0, skippedParseCount = 2)
        assertEquals(
            "已更新 6 处变更（论文 4 · 笔记 2），已跳过 2 条无法解析的记录",
            SyncCopy.completionMessage(withSkipped, forceFullSync = false, strings = strings)
        )

        val skipOnly = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 0,
            skippedParseCount = 2
        )
        assertEquals(
            "已跳过 2 条无法解析的记录",
            SyncCopy.completionMessage(skipOnly, forceFullSync = false, strings = strings)
        )
    }

    @Test
    fun resolve_precedence_runningThenErrorThenConfigurationThenHistory() {
        val running = SyncProgress(
            isRunning = true,
            stage = SyncStage.FETCHING_ITEMS,
            currentCount = 1,
            totalCount = 4
        )
        assertEquals(
            SyncDotRole.RUNNING,
            SyncCopy.resolve(
                running,
                lastError = "old",
                hasZoteroConfigured = true,
                lastSyncTimestamp = 1L,
                strings = strings
            ).role
        )

        val errored = SyncCopy.resolve(
            progress = SyncProgress(stage = SyncStage.ERROR),
            lastError = "同步失败：网络中断",
            hasZoteroConfigured = true,
            lastSyncTimestamp = 1L,
            strings = strings
        )
        assertEquals(SyncDotRole.ERROR, errored.role)
        assertEquals(strings[R.string.sidebar_sync_copy_state_unfinished], errored.headline)
        assertEquals("同步失败：网络中断", errored.detail)

        assertEquals(
            SyncDotRole.UNCONFIGURED,
            SyncCopy.resolve(
                SyncProgress(),
                null,
                hasZoteroConfigured = false,
                lastSyncTimestamp = 0L,
                strings = strings
            ).role
        )
        assertEquals(
            SyncDotRole.NEVER_SYNCED,
            SyncCopy.resolve(
                SyncProgress(),
                null,
                hasZoteroConfigured = true,
                lastSyncTimestamp = 0L,
                strings = strings
            ).role
        )
    }
}
