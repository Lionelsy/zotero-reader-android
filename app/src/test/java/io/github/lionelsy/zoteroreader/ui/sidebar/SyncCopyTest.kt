package io.github.lionelsy.zoteroreader.ui.sidebar

import io.github.lionelsy.zoteroreader.EnglishTestStrings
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

    @Test
    fun progressLine_excludesReplayedDuplicatesFromChangeCountAndProcessedDenominator() {
        val english = EnglishTestStrings()
        val progress = SyncProgress(
            isRunning = true,
            stage = SyncStage.FETCHING_ITEMS,
            currentCount = 6,
            totalCount = 7,
            papersChanged = 2,
            notesChanged = 1,
            replayedDuplicateCount = 4
        )

        assertEquals(
            "正在同步 3 处变更（论文 2 · 笔记 1） · 已处理 2 / 3",
            SyncCopy.progressLine(progress, strings = strings)
        )
        assertEquals(
            "Syncing 3 changes (Papers 2 · Notes 1) · 2 / 3 processed",
            SyncCopy.progressLine(progress, strings = english)
        )
    }

    @Test
    fun progressLine_subtractsReplayedDuplicatesFromProcessedCount() {
        val english = EnglishTestStrings()
        val progress = SyncProgress(
            isRunning = true,
            stage = SyncStage.FETCHING_ITEMS,
            currentCount = 2,
            totalCount = 2,
            papersChanged = 1,
            pendingParseCount = 1,
            replayedDuplicateCount = 1
        )

        assertEquals(
            "正在同步 1 处变更（论文 1） · 已处理 1 / 1，另有 1 条记录解析失败，将在下次同步重试",
            SyncCopy.progressLine(progress, strings = strings)
        )
        assertEquals(
            "Syncing 1 change (Papers 1) · 1 / 1 processed, " +
                "1 record failed to parse and will be retried on the next sync",
            SyncCopy.progressLine(progress, strings = english)
        )
    }

    @Test
    fun progressLine_subtractsReplayedDuplicatesFromFirstAndFullSyncProcessedCount() {
        val english = EnglishTestStrings()
        val replayed = SyncProgress(
            isRunning = true,
            stage = SyncStage.FETCHING_ITEMS,
            currentCount = 4,
            totalCount = 5,
            replayedDuplicateCount = 2
        )

        assertEquals(
            "首次同步 · 已处理 2 / 3 条",
            SyncCopy.progressLine(replayed, hasSyncedBefore = false, strings = strings)
        )
        assertEquals(
            "First sync · 2 / 3 processed",
            SyncCopy.progressLine(replayed, hasSyncedBefore = false, strings = english)
        )

        val full = replayed.copy(isFullSync = true)
        assertEquals(
            "正在重新拉取整个文库 · 已处理 2 / 3 条",
            SyncCopy.progressLine(full, strings = strings)
        )
        assertEquals(
            "Re-fetching the entire library · 2 / 3 processed",
            SyncCopy.progressLine(full, strings = english)
        )
    }

    @Test
    fun progressFraction_excludesReplayedDuplicatesAndMatchesProgressLine() {
        val excludingReplays = SyncProgress(
            isRunning = true,
            stage = SyncStage.FETCHING_ITEMS,
            currentCount = 6,
            totalCount = 7,
            papersChanged = 2,
            notesChanged = 1,
            replayedDuplicateCount = 4
        )
        assertEquals(2f / 3f, SyncCopy.progressFraction(excludingReplays)!!, 0.0001f)
        assertEquals(
            "正在同步 3 处变更（论文 2 · 笔记 1） · 已处理 2 / 3",
            SyncCopy.progressLine(excludingReplays, strings = strings)
        )

        val completeEffective = excludingReplays.copy(
            currentCount = 2,
            totalCount = 2,
            papersChanged = 1,
            notesChanged = 0,
            replayedDuplicateCount = 1
        )
        assertEquals(1f, SyncCopy.progressFraction(completeEffective)!!, 0.0001f)

        val allReplayed = excludingReplays.copy(
            currentCount = 5,
            totalCount = 5,
            papersChanged = 0,
            notesChanged = 0,
            replayedDuplicateCount = 5
        )
        assertNull(SyncCopy.progressFraction(allReplayed))
        assertEquals("正在检查更新…", SyncCopy.progressLine(allReplayed, strings = strings))

        val replayBeyondTotal = excludingReplays.copy(
            currentCount = 3,
            totalCount = 4,
            replayedDuplicateCount = 9
        )
        assertNull(SyncCopy.progressFraction(replayBeyondTotal))

        val negativeReplay = excludingReplays.copy(
            currentCount = 50,
            totalCount = 100,
            replayedDuplicateCount = -3
        )
        assertEquals(0.5f, SyncCopy.progressFraction(negativeReplay)!!, 0.0001f)

        val collections = excludingReplays.copy(
            stage = SyncStage.FETCHING_COLLECTIONS,
            currentCount = 25,
            totalCount = 100,
            replayedDuplicateCount = 0
        )
        assertEquals(0.25f, SyncCopy.progressFraction(collections)!!, 0.0001f)
        assertNull(SyncCopy.progressFraction(collections.copy(stage = SyncStage.FETCHING_DELETED)))
        assertNull(SyncCopy.progressFraction(collections.copy(stage = SyncStage.REBUILDING_INDEX)))
        assertNull(SyncCopy.progressFraction(excludingReplays.copy(isRunning = false)))
    }

    @Test
    fun progressLine_showsPendingParseWeakHintInBothLanguages() {
        val english = EnglishTestStrings()
        val progress = SyncProgress(
            isRunning = true,
            stage = SyncStage.FETCHING_ITEMS,
            currentCount = 3,
            totalCount = 10,
            papersChanged = 4,
            notesChanged = 2,
            pendingParseCount = 1
        )

        assertEquals(
            "正在同步 10 处变更（论文 4 · 笔记 2） · 已处理 3 / 10，另有 1 条记录解析失败，将在下次同步重试",
            SyncCopy.progressLine(progress, strings = strings)
        )
        assertEquals(
            "Syncing 10 changes (Papers 4 · Notes 2) · 3 / 10 processed, " +
                "1 record failed to parse and will be retried on the next sync",
            SyncCopy.progressLine(progress, strings = english)
        )
    }

    @Test
    fun completionMessage_rendersPendingParseCombinationsInBothLanguages() {
        val english = EnglishTestStrings()

        val pendingOnly = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 0,
            pendingParseCount = 1
        )
        assertEquals(
            "有 1 条记录解析失败，将在下次同步重试",
            SyncCopy.completionMessage(pendingOnly, forceFullSync = false, strings = strings)
        )
        assertEquals(
            "1 record failed to parse and will be retried on the next sync",
            SyncCopy.completionMessage(pendingOnly, forceFullSync = false, strings = english)
        )
        val pendingOnlyPlural = pendingOnly.copy(pendingParseCount = 2)
        assertEquals(
            "有 2 条记录解析失败，将在下次同步重试",
            SyncCopy.completionMessage(pendingOnlyPlural, forceFullSync = false, strings = strings)
        )
        assertEquals(
            "2 records failed to parse and will be retried on the next sync",
            SyncCopy.completionMessage(pendingOnlyPlural, forceFullSync = false, strings = english)
        )

        val pendingWithSkipped = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 0,
            skippedParseCount = 2,
            pendingParseCount = 1
        )
        assertEquals(
            "已跳过 2 条无法解析的记录，另有 1 条记录解析失败，将在下次同步重试",
            SyncCopy.completionMessage(pendingWithSkipped, forceFullSync = false, strings = strings)
        )
        assertEquals(
            "Skipped 2 records that couldn't be parsed, " +
                "1 record failed to parse and will be retried on the next sync",
            SyncCopy.completionMessage(pendingWithSkipped, forceFullSync = false, strings = english)
        )

        val deletedWithPending = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 0,
            deletedCount = 3,
            pendingParseCount = 1
        )
        assertEquals(
            "已清理 3 处删除记录，另有 1 条记录解析失败，将在下次同步重试",
            SyncCopy.completionMessage(deletedWithPending, forceFullSync = false, strings = strings)
        )
        assertEquals(
            "Cleaned up 3 deleted records, " +
                "1 record failed to parse and will be retried on the next sync",
            SyncCopy.completionMessage(deletedWithPending, forceFullSync = false, strings = english)
        )

        val firstWithPending = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 12,
            pendingParseCount = 1
        )
        assertEquals(
            "首次同步完成（11 条），另有 1 条记录解析失败，将在下次同步重试",
            SyncCopy.completionMessage(
                firstWithPending,
                forceFullSync = false,
                hasSyncedBefore = false,
                strings = strings
            )
        )
        assertEquals(
            "First sync finished (11 items), " +
                "1 record failed to parse and will be retried on the next sync",
            SyncCopy.completionMessage(
                firstWithPending,
                forceFullSync = false,
                hasSyncedBefore = false,
                strings = english
            )
        )

        val fullWithPending = firstWithPending.copy(isFullSync = true)
        assertEquals(
            "已重新拉取整个文库（11 条），另有 1 条记录解析失败，将在下次同步重试",
            SyncCopy.completionMessage(fullWithPending, forceFullSync = true, strings = strings)
        )
        assertEquals(
            "Re-fetched the entire library (11 items), " +
                "1 record failed to parse and will be retried on the next sync",
            SyncCopy.completionMessage(fullWithPending, forceFullSync = true, strings = english)
        )

        val incrementalWithPendingAndSkipped = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 8,
            papersChanged = 3,
            notesChanged = 2,
            deletedCount = 1,
            skippedParseCount = 2,
            pendingParseCount = 1
        )
        assertEquals(
            "已更新 5 处变更（论文 3 · 笔记 2），已清理 1 处删除记录，" +
                "已跳过 2 条无法解析的记录，另有 1 条记录解析失败，将在下次同步重试",
            SyncCopy.completionMessage(
                incrementalWithPendingAndSkipped,
                forceFullSync = false,
                strings = strings
            )
        )
        assertEquals(
            "Updated 5 changes (Papers 3 · Notes 2), cleaned up 1 deleted record, " +
                "skipped 2 records that couldn't be parsed, " +
                "1 record failed to parse and will be retried on the next sync",
            SyncCopy.completionMessage(
                incrementalWithPendingAndSkipped,
                forceFullSync = false,
                strings = english
            )
        )

        val incrementalWithReplayed = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 10,
            papersChanged = 3,
            notesChanged = 2,
            pendingParseCount = 1,
            replayedDuplicateCount = 4
        )
        assertEquals(
            "已更新 5 处变更（论文 3 · 笔记 2），另有 1 条记录解析失败，将在下次同步重试",
            SyncCopy.completionMessage(
                incrementalWithReplayed,
                forceFullSync = false,
                strings = strings
            )
        )
        assertEquals(
            "Updated 5 changes (Papers 3 · Notes 2), " +
                "1 record failed to parse and will be retried on the next sync",
            SyncCopy.completionMessage(
                incrementalWithReplayed,
                forceFullSync = false,
                strings = english
            )
        )
    }
}
