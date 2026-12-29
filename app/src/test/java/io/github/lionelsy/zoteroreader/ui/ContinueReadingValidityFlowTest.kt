package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.LibraryDatabaseAndQueryStressTest
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingEdition
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for the continue-reading validity pipeline: page/title/edition/timestamp
 * updates on the same `(itemKey, attachmentKey)` identity keep a single live observation, identity
 * changes resubscribe and cancel the previous one, a `false` clears only when it still matches the
 * recorded identity, a null session cancels the active observation and reappearing targets
 * subscribe again, and production wiring observes the lightweight DAO liveness flow once per
 * target.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContinueReadingValidityFlowTest {

    @Test
    fun hundredPageFlipsOnTheSameAttachmentKeepOneLiveSubscription() = runTest {
        val target = ContinueReadingTarget(itemKey = "ITEM", attachmentKey = "ATT")
        val sessions = MutableStateFlow<ContinueReadingSession?>(session(pageIndex = 0))
        val observer = FakeLiveObserver()
        val clears = mutableListOf<ContinueReadingTarget>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            continueReadingValidityPipeline(
                sessions = sessions,
                observeLive = observer::observe,
                currentSession = { sessions.value },
                onClear = { clears += it }
            ).collect { }
        }
        advanceUntilIdle()

        for (page in 1..100) {
            val milestone = page % 10 == 0
            sessions.value = session(
                pageIndex = page,
                totalPages = if (milestone) 200 else 101,
                title = if (milestone) "Paper $page" else "Paper",
                edition = if (milestone) {
                    ContinueReadingEdition.SINGLE_COLUMN
                } else {
                    ContinueReadingEdition.ORIGINAL
                },
                updatedAtEpochMillis = 1_700_000_000_000L + page
            )
            runCurrent()
        }

        assertEquals(1, observer.subscriptions)
        assertEquals(listOf(target), observer.active)
        assertTrue(observer.cancelled.isEmpty())
        assertTrue(clears.isEmpty())
        job.cancelAndJoin()
    }

    @Test
    fun switchingAttachmentOrItemResubscribesAndCancelsThePreviousObservation() = runTest {
        val targetA = ContinueReadingTarget(itemKey = "ITEM", attachmentKey = "ATT")
        val targetB = ContinueReadingTarget(itemKey = "ITEM", attachmentKey = "ATT_B")
        val targetC = ContinueReadingTarget(itemKey = "ITEM2", attachmentKey = "ATT_B")
        val sessions = MutableStateFlow<ContinueReadingSession?>(
            session(itemKey = "ITEM", attachmentKey = "ATT")
        )
        val observer = FakeLiveObserver()
        val clears = mutableListOf<ContinueReadingTarget>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            continueReadingValidityPipeline(
                sessions = sessions,
                observeLive = observer::observe,
                currentSession = { sessions.value },
                onClear = { clears += it }
            ).collect { }
        }
        advanceUntilIdle()

        sessions.value = session(itemKey = "ITEM", attachmentKey = "ATT_B")
        runCurrent()
        assertEquals(2, observer.subscriptions)
        assertEquals(listOf(targetB), observer.active)
        assertEquals(listOf(targetA), observer.cancelled)

        sessions.value = session(itemKey = "ITEM2", attachmentKey = "ATT_B")
        runCurrent()
        assertEquals(3, observer.subscriptions)
        assertEquals(listOf(targetC), observer.active)
        assertEquals(targetB, observer.cancelled.last())
        assertTrue(clears.isEmpty())
        job.cancelAndJoin()
    }

    @Test
    fun liveFalseClearsOnceAndClearingTheSessionCancelsTheObservation() = runTest {
        val targetA = ContinueReadingTarget(itemKey = "ITEM", attachmentKey = "ATT")
        val sessions = MutableStateFlow<ContinueReadingSession?>(session())
        val observer = FakeLiveObserver()
        val clears = mutableListOf<ContinueReadingTarget>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            continueReadingValidityPipeline(
                sessions = sessions,
                observeLive = observer::observe,
                currentSession = { sessions.value },
                onClear = {
                    clears += it
                    sessions.value = null
                }
            ).collect { }
        }
        advanceUntilIdle()

        observer.live.getValue(targetA).value = false
        runCurrent()
        assertEquals(listOf(targetA), clears)
        assertTrue(observer.active.isEmpty())
        assertEquals(1, observer.subscriptions)

        observer.live.getValue(targetA).value = false
        runCurrent()
        assertEquals(listOf(targetA), clears)
        assertTrue(observer.active.isEmpty())
        assertEquals(1, observer.subscriptions)
        job.cancelAndJoin()
    }

    @Test
    fun staleFalseForAnOldTargetNeverClearsTheNewTarget() = runTest {
        val targetA = ContinueReadingTarget(itemKey = "ITEM", attachmentKey = "ATT")
        val targetB = ContinueReadingTarget(itemKey = "ITEM", attachmentKey = "ATT_B")
        val sessionA = session(itemKey = "ITEM", attachmentKey = "ATT")
        val sessionB = session(itemKey = "ITEM", attachmentKey = "ATT_B")
        var current = sessionA
        val sessions = MutableStateFlow<ContinueReadingSession?>(sessionA)
        val observer = FakeLiveObserver()
        val clears = mutableListOf<ContinueReadingTarget>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            continueReadingValidityPipeline(
                sessions = sessions,
                observeLive = observer::observe,
                currentSession = { current },
                onClear = { clears += it }
            ).collect { }
        }
        advanceUntilIdle()

        current = sessionB
        observer.live.getValue(targetA).value = false
        runCurrent()
        assertTrue(clears.isEmpty())

        sessions.value = sessionB
        runCurrent()
        observer.live.getValue(targetB).value = false
        runCurrent()
        assertEquals(listOf(targetB), clears)
        assertEquals(2, observer.subscriptions)
        job.cancelAndJoin()
    }

    @Test
    fun falseForTheSameTargetWithANewerPageStillClears() = runTest {
        val targetA = ContinueReadingTarget(itemKey = "ITEM", attachmentKey = "ATT")
        val sessions = MutableStateFlow<ContinueReadingSession?>(session(pageIndex = 0))
        val observer = FakeLiveObserver()
        val clears = mutableListOf<ContinueReadingTarget>()
        var current = session(pageIndex = 0)
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            continueReadingValidityPipeline(
                sessions = sessions,
                observeLive = observer::observe,
                currentSession = { current },
                onClear = { clears += it }
            ).collect { }
        }
        advanceUntilIdle()

        current = session(
            pageIndex = 7,
            title = "New",
            edition = ContinueReadingEdition.SINGLE_COLUMN,
            updatedAtEpochMillis = 1_700_000_000_099L
        )
        observer.live.getValue(targetA).value = false
        runCurrent()
        assertEquals(listOf(targetA), clears)
        job.cancelAndJoin()
    }

    @Test
    fun nullSessionCancelsTheUpstreamObservationAndReappearingTargetsResubscribe() = runTest {
        val targetA = ContinueReadingTarget(itemKey = "ITEM", attachmentKey = "ATT")
        val sessions = MutableStateFlow<ContinueReadingSession?>(null)
        val observer = FakeLiveObserver()
        val clears = mutableListOf<ContinueReadingTarget>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            continueReadingValidityPipeline(
                sessions = sessions,
                observeLive = observer::observe,
                currentSession = { sessions.value },
                onClear = { clears += it }
            ).collect { }
        }
        advanceUntilIdle()
        assertEquals(0, observer.subscriptions)
        assertTrue(observer.active.isEmpty())
        assertTrue(clears.isEmpty())

        sessions.value = session(itemKey = "ITEM", attachmentKey = "ATT")
        runCurrent()
        assertEquals(1, observer.subscriptions)
        assertEquals(listOf(targetA), observer.active)

        sessions.value = null
        runCurrent()
        assertTrue(observer.active.isEmpty())
        assertEquals(listOf(targetA), observer.cancelled)
        assertEquals(1, observer.subscriptions)
        observer.live.getValue(targetA).value = false
        runCurrent()
        assertTrue(clears.isEmpty())

        sessions.value = session(itemKey = "ITEM", attachmentKey = "ATT")
        runCurrent()
        assertEquals(2, observer.subscriptions)
        assertEquals(listOf(targetA), observer.active)
        assertTrue(clears.isEmpty())
        job.cancelAndJoin()
    }

    @Test
    fun shouldClearContinueReadingValidityComparesOnlyTheTargetIdentity() {
        val targetA = ContinueReadingTarget(itemKey = "ITEM", attachmentKey = "ATT")
        val sessionA = session()

        assertTrue(shouldClearContinueReadingValidity(targetA, sessionA))
        val sameIdentityVariants = listOf(
            session(pageIndex = 7),
            session(totalPages = 200),
            session(title = "Another title"),
            session(edition = ContinueReadingEdition.BILINGUAL_DUAL),
            session(updatedAtEpochMillis = 1_700_000_000_999L),
            session(
                pageIndex = 7,
                totalPages = 200,
                title = "Another title",
                edition = ContinueReadingEdition.SINGLE_COLUMN,
                updatedAtEpochMillis = 1_700_000_000_999L
            )
        )
        sameIdentityVariants.forEach { newer ->
            assertTrue(shouldClearContinueReadingValidity(targetA, newer))
        }
        assertFalse(
            shouldClearContinueReadingValidity(
                targetA,
                session(itemKey = "ITEM", attachmentKey = "ATT_B")
            )
        )
        assertFalse(
            shouldClearContinueReadingValidity(
                targetA,
                session(itemKey = "ITEM2", attachmentKey = "ATT")
            )
        )
        assertFalse(shouldClearContinueReadingValidity(null, sessionA))
        assertFalse(shouldClearContinueReadingValidity(targetA, null))
        assertFalse(shouldClearContinueReadingValidity(null, null))
    }

    @Test
    fun productionWiringObservesTheDaoExistsQueryOncePerTarget() = runTest {
        val dao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        dao.items["ITEM"] = ItemEntity(key = "ITEM", itemType = "journalArticle", title = "Paper")
        dao.attachments["ATT"] = AttachmentEntity(
            key = "ATT",
            parentItemKey = "ITEM",
            filename = "paper.pdf",
            contentType = "application/pdf"
        )
        dao.attachments["ATT_B"] = AttachmentEntity(
            key = "ATT_B",
            parentItemKey = "ITEM",
            filename = "PAPER.PDF",
            contentType = ""
        )
        val sessions = MutableStateFlow<ContinueReadingSession?>(
            session(itemKey = "ITEM", attachmentKey = "ATT", pageIndex = 0)
        )
        val clears = mutableListOf<ContinueReadingTarget>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            continueReadingValidityUpdates(
                dao = dao,
                sessions = sessions,
                currentSession = { sessions.value },
                onClear = { clears += it }
            ).collect { }
        }
        advanceUntilIdle()
        assertEquals(1, dao.observeContinueReadingTargetLiveCalls)
        assertEquals(listOf("ITEM" to "ATT"), dao.observedContinueReadingTargets)

        for (page in 1..100) {
            sessions.value = session(itemKey = "ITEM", attachmentKey = "ATT", pageIndex = page)
            runCurrent()
        }
        assertEquals(1, dao.observeContinueReadingTargetLiveCalls)
        assertEquals(listOf("ITEM" to "ATT"), dao.observedContinueReadingTargets)
        assertTrue(clears.isEmpty())

        sessions.value = session(itemKey = "ITEM", attachmentKey = "ATT_B", pageIndex = 0)
        runCurrent()
        assertEquals(2, dao.observeContinueReadingTargetLiveCalls)
        assertEquals(
            listOf("ITEM" to "ATT", "ITEM" to "ATT_B"),
            dao.observedContinueReadingTargets
        )
        assertTrue(clears.isEmpty())

        sessions.value = null
        runCurrent()
        assertEquals(2, dao.observeContinueReadingTargetLiveCalls)
        assertTrue(clears.isEmpty())
        job.cancelAndJoin()

        val nonPdfDao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        nonPdfDao.items["ITEM"] = ItemEntity(key = "ITEM", itemType = "journalArticle", title = "Paper")
        nonPdfDao.attachments["ATT"] = AttachmentEntity(
            key = "ATT",
            parentItemKey = "ITEM",
            filename = "note.txt",
            contentType = "text/html"
        )
        val nonPdfSessions = MutableStateFlow<ContinueReadingSession?>(
            session(itemKey = "ITEM", attachmentKey = "ATT")
        )
        val nonPdfJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            continueReadingValidityUpdates(
                dao = nonPdfDao,
                sessions = nonPdfSessions,
                currentSession = { nonPdfSessions.value },
                onClear = { clears += it }
            ).collect { }
        }
        advanceUntilIdle()
        assertEquals(1, nonPdfDao.observeContinueReadingTargetLiveCalls)
        assertEquals(listOf("ITEM" to "ATT"), nonPdfDao.observedContinueReadingTargets)
        assertEquals(listOf(ContinueReadingTarget("ITEM", "ATT")), clears)
        nonPdfJob.cancelAndJoin()
    }
}

private class FakeLiveObserver {
    val observed = mutableListOf<ContinueReadingTarget>()
    val active = mutableListOf<ContinueReadingTarget>()
    val cancelled = mutableListOf<ContinueReadingTarget>()
    val live = mutableMapOf<ContinueReadingTarget, MutableStateFlow<Boolean>>()
    val subscriptions: Int get() = observed.size

    fun observe(target: ContinueReadingTarget): Flow<Boolean> {
        observed += target
        val state = MutableStateFlow(true).also { live[target] = it }
        return flow {
            active += target
            try {
                emitAll(state)
            } finally {
                active -= target
                cancelled += target
            }
        }
    }
}

private fun session(
    itemKey: String = "ITEM",
    attachmentKey: String = "ATT",
    pageIndex: Int = 0,
    totalPages: Int = 101,
    title: String = "Paper",
    edition: ContinueReadingEdition = ContinueReadingEdition.ORIGINAL,
    updatedAtEpochMillis: Long = 1_700_000_000_000L
): ContinueReadingSession = ContinueReadingSession(
    itemKey = itemKey,
    attachmentKey = attachmentKey,
    title = title,
    pageIndex = pageIndex,
    totalPages = totalPages,
    edition = edition,
    updatedAtEpochMillis = updatedAtEpochMillis
)
