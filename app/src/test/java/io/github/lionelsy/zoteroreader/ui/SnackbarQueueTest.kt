package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The first two tests pin why the old channel (a SharedFlow with a small buffer) was replaced: it
 * lost messages. The rest pin the queue that took its place.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SnackbarQueueTest {

    private fun SnackbarQueue.texts() = entries.value.map { it.snackbar.message }

    private fun report(text: String) = UiSnackbar(text, persistent = true, mustRead = true)

    // ---- the old channel, for contrast ----

    @Test
    fun theOldChannelDropsWhatIsEmittedWithoutAnObserver() = runTest {
        val old = MutableSharedFlow<UiSnackbar>(extraBufferCapacity = 8)
        assertTrue("tryEmit reports success", old.tryEmit(UiSnackbar("lost")))
        val seen = mutableListOf<String>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { old.collect { seen += it.message } }
        assertTrue("nothing replays to a later observer", seen.isEmpty())
        job.cancel()
    }

    @Test
    fun theOldChannelRefusesMessagesFromTheNinthOnWhileTheObserverIsBusy() = runTest {
        val old = MutableSharedFlow<UiSnackbar>(extraBufferCapacity = 8)
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            old.collect { kotlinx.coroutines.awaitCancellation() } // stuck on an Indefinite snackbar
        }
        val accepted = (1..12).map { old.tryEmit(UiSnackbar("m$it")) }
        // One is taken by the stuck collector, eight sit in the buffer, the rest are refused.
        assertEquals(9, accepted.count { it })
        assertFalse(accepted.last())
        job.cancel()
    }

    // ---- the queue ----

    @Test
    fun messagesQueuedWithoutAnObserverAreThereWhenObservingStarts() = runTest {
        val queue = SnackbarQueue()
        queue.enqueue(UiSnackbar("a"))
        queue.enqueue(UiSnackbar("b"))
        assertEquals("a", queue.current.first()?.snackbar?.message)
        assertEquals(listOf("a", "b"), queue.texts())
    }

    @Test
    fun aRecreatedObserverSeesTheMessageThatWasOnScreenFirstAgain() = runTest {
        val queue = SnackbarQueue()
        queue.enqueue(UiSnackbar("a"))
        queue.enqueue(UiSnackbar("b"))
        val firstSeen = mutableListOf<Long?>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            queue.current.collect { firstSeen += it?.id }
        }
        job.cancel() // the Activity is recreated mid-display: nothing reported as shown
        val again = queue.current.first()
        assertEquals("a", again?.snackbar?.message)
        assertEquals(firstSeen.first(), again?.id)
    }

    @Test
    fun aMessageLeavesOnlyWhenItsDisplayIsReportedFinished() = runTest {
        val queue = SnackbarQueue()
        queue.enqueue(UiSnackbar("a"))
        queue.enqueue(UiSnackbar("b"))
        val a = queue.current.first()!!
        assertEquals(listOf("a", "b"), queue.texts())
        queue.onShown(a.id)
        assertEquals(listOf("b"), queue.texts())
        queue.onShown(a.id) // a late duplicate report changes nothing
        assertEquals(listOf("b"), queue.texts())
        queue.onShown(queue.current.first()!!.id)
        assertNull(queue.current.first())
    }

    @Test
    fun twentyIdenticalRefusalsLeaveOneMessage() {
        val queue = SnackbarQueue()
        repeat(20) { queue.enqueue(UiSnackbar("clearing in progress")) }
        assertEquals(listOf("clearing in progress"), queue.texts())
        queue.enqueue(UiSnackbar("other"))
        queue.enqueue(UiSnackbar("clearing in progress"))
        assertEquals(3, queue.entries.value.size)
    }

    @Test
    fun onlyAMessageThatMatchesTheLastOneInEveryWayIsLeftOut() {
        fun queued(vararg messages: UiSnackbar): Int {
            val queue = SnackbarQueue()
            messages.forEach(queue::enqueue)
            return queue.entries.value.size
        }
        val retry = { }
        val withRetry = UiSnackbar("not synced", actionLabel = "Retry", action = retry)

        assertEquals("the same message again", 1, queued(withRetry, withRetry))
        assertEquals(
            // The callback itself is not part of the identity: every emission builds a new lambda,
            // so comparing them would leave out nothing. The user sees the same line either way.
            "the same text and label, another callback",
            1,
            queued(withRetry, UiSnackbar("not synced", actionLabel = "Retry", action = { }))
        )
        assertEquals("same text, another label", 2, queued(withRetry, UiSnackbar("not synced", actionLabel = "Open")))
        assertEquals("same text without the action", 2, queued(withRetry, UiSnackbar("not synced")))
        assertEquals("same text that stays until dismissed", 2, queued(UiSnackbar("a"), UiSnackbar("a", persistent = true)))
        assertEquals("same text as a report", 2, queued(UiSnackbar("a"), report("a")))
        assertEquals("another text", 2, queued(UiSnackbar("a"), UiSnackbar("b")))
    }

    @Test
    fun overTheCapacityTheOldestTransientMessagesGoFirstAndNothingMustReadIsLost() {
        val queue = SnackbarQueue(capacity = 5)
        queue.enqueue(UiSnackbar("first"))
        queue.enqueue(UiSnackbar("sticky", persistent = true))
        queue.enqueue(UiSnackbar("with action", actionLabel = "go", action = {}))
        queue.enqueue(report("report"))
        queue.enqueue(UiSnackbar("t1"))
        queue.enqueue(UiSnackbar("t2"))
        queue.enqueue(UiSnackbar("t3"))
        val texts = queue.texts()
        assertEquals("the first one may be on screen and stays", "first", texts.first())
        assertTrue(texts.containsAll(listOf("sticky", "with action", "report")))
        assertFalse("t1" in texts)
        assertTrue("t3" in texts)
        assertEquals(5, texts.size)
    }

    @Test
    fun aQueueFullOfNonTransientMessagesKeepsAllOfThem() {
        val queue = SnackbarQueue(capacity = 2)
        repeat(4) { queue.enqueue(UiSnackbar("sticky $it", persistent = true)) }
        queue.enqueue(report("report"))
        assertEquals(5, queue.entries.value.size)
    }

    @Test
    fun aReportStaysUntilConfirmed() = runTest {
        val queue = SnackbarQueue(capacity = 3)
        queue.enqueue(report("report"))
        repeat(10) { queue.enqueue(UiSnackbar("noise $it")) }
        assertEquals("report", queue.current.first()?.snackbar?.message)
        queue.onShown(queue.current.first()!!.id)
        assertFalse("report" in queue.texts())
    }

    @Test
    fun aReportIsNotBehindAWaitingPersistentMessage() {
        val queue = SnackbarQueue()
        queue.enqueue(UiSnackbar("transient on screen"))
        queue.enqueue(UiSnackbar("sticky", persistent = true))
        queue.enqueue(UiSnackbar("after"))
        queue.enqueue(report("report 1"))
        queue.enqueue(report("report 2"))
        assertEquals(
            listOf("transient on screen", "report 1", "report 2", "sticky", "after"),
            queue.texts()
        )
    }

    @Test
    fun aReportReplacesAPersistentMessageOnScreenAndThatMessageComesBack() = runTest {
        val queue = SnackbarQueue()
        queue.enqueue(UiSnackbar("sticky", persistent = true))
        queue.enqueue(report("report"))
        assertEquals(listOf("report", "sticky"), queue.texts())
        queue.onShown(queue.current.first()!!.id)
        assertEquals("sticky", queue.current.first()?.snackbar?.message)
    }

    @Test
    fun aReportDoesNotReplaceAReportOnScreen() {
        val queue = SnackbarQueue()
        queue.enqueue(report("one"))
        queue.enqueue(report("two"))
        assertEquals(listOf("one", "two"), queue.texts())
    }

    @Test
    fun aWithdrawnTopicDisappearsEvenWhileOnScreen() = runTest {
        val queue = SnackbarQueue()
        queue.enqueue(UiSnackbar("finishing sign-in", topic = "oauth"))
        queue.enqueue(UiSnackbar("other"))
        queue.removeTopic("oauth")
        assertEquals(listOf("other"), queue.texts())
        assertEquals("other", queue.current.first()?.snackbar?.message)

        // A topic that waits behind other messages goes without taking anything else with it.
        val waiting = SnackbarQueue()
        waiting.enqueue(UiSnackbar("first"))
        waiting.enqueue(UiSnackbar("finishing sign-in", topic = "oauth"))
        waiting.enqueue(UiSnackbar("last"))
        waiting.removeTopic("oauth")
        assertEquals(listOf("first", "last"), waiting.texts())
    }

    @Test
    fun aStructuredNoticeIsDeduplicatedByIdentityWhenItIsTheLastWaitingMessage() {
        val mismatch = SnackbarContent.CacheNotice(CacheNoticeKind.MD5_MISMATCH_ACCEPTED)
        val stale = SnackbarContent.CacheNotice(CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY)

        // The payload carries no language, so a notice enqueued after a language switch has the
        // same identity as one enqueued before it and is still left out.
        val repeated = SnackbarQueue()
        repeated.enqueue(UiSnackbar(content = mismatch))
        repeated.enqueue(UiSnackbar(content = mismatch))
        assertEquals(
            "the same structured notice repeated stays one message",
            listOf<SnackbarContent>(mismatch),
            repeated.entries.value.map { it.snackbar.content }
        )

        val otherKind = SnackbarQueue()
        otherKind.enqueue(UiSnackbar(content = mismatch))
        otherKind.enqueue(UiSnackbar(content = stale))
        assertEquals(
            listOf<SnackbarContent>(mismatch, stale),
            otherKind.entries.value.map { it.snackbar.content }
        )

        val otherPersistence = SnackbarQueue()
        otherPersistence.enqueue(UiSnackbar(content = mismatch))
        otherPersistence.enqueue(UiSnackbar(content = mismatch, persistent = true))
        assertEquals(
            listOf(
                UiSnackbar(content = mismatch),
                UiSnackbar(content = mismatch, persistent = true)
            ),
            otherPersistence.entries.value.map { it.snackbar }
        )
    }

    @Test
    fun aMustReadReportStillJumpsAheadOfAWaitingStructuredNotice() {
        val queue = SnackbarQueue()
        val onScreen = SnackbarContent.Literal("transient on screen")
        val cacheNotice = SnackbarContent.CacheNotice(CacheNoticeKind.MD5_MISMATCH_ACCEPTED)
        val report = SnackbarContent.Literal("report")

        queue.enqueue(UiSnackbar(content = onScreen))
        queue.enqueue(UiSnackbar(content = cacheNotice))
        queue.enqueue(UiSnackbar(content = report, persistent = true, mustRead = true))

        assertEquals(
            listOf<SnackbarContent>(onScreen, report, cacheNotice),
            queue.entries.value.map { it.snackbar.content }
        )
    }

    @Test
    fun overCapacityStructuredNoticeIsStillDroppedAsTransient() {
        val queue = SnackbarQueue(capacity = 2)
        val onScreen = SnackbarContent.Literal("first")
        val mismatch = SnackbarContent.CacheNotice(CacheNoticeKind.MD5_MISMATCH_ACCEPTED)
        val stale = SnackbarContent.CacheNotice(CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY)

        queue.enqueue(UiSnackbar(content = onScreen))
        queue.enqueue(UiSnackbar(content = mismatch))
        queue.enqueue(UiSnackbar(content = stale))

        assertEquals(
            listOf<SnackbarContent>(onScreen, stale),
            queue.entries.value.map { it.snackbar.content }
        )
    }
}
