package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** JVM tests for non-blocking runtime binding and write-free sort hydration. */
class StartupRuntimeBinderTest {

    @Test
    fun startReturnsImmediatelyRunsLoadOffCallerAndDeliversOnceOnScopeContext() = runBlocking {
        val release = CountDownLatch(1)
        val loaded = CompletableDeferred<Result<String>>()
        var loadThread: Thread? = null
        var callbackThread: Thread? = null
        val callerThread = Thread.currentThread()
        val executor = Executors.newSingleThreadExecutor()
        val io = executor.asCoroutineDispatcher()
        try {
            val binder = StartupRuntimeBinder(
                scope = this,
                ioDispatcher = io,
                load = {
                    release.await()
                    loadThread = Thread.currentThread()
                    "bound"
                },
                onLoaded = { result ->
                    callbackThread = Thread.currentThread()
                    loaded.complete(result)
                }
            )
            binder.start()
            binder.start()
            assertFalse("start must not wait for load", loaded.isCompleted)
            release.countDown()
            assertEquals("bound", loaded.await().getOrThrow())
            assertNotEquals("load must run on the IO dispatcher", callerThread, loadThread)
            assertTrue("callback must return to the scope context", callerThread === callbackThread)
        } finally {
            io.close()
        }
    }

    @Test
    fun failedLoadIsDeliveredAsFailureWithoutThrowing() = runBlocking {
        val loaded = CompletableDeferred<Result<String>>()
        val executor = Executors.newSingleThreadExecutor()
        val io = executor.asCoroutineDispatcher()
        try {
            val binder = StartupRuntimeBinder(
                scope = this,
                ioDispatcher = io,
                load = { throw IllegalStateException("boom") },
                onLoaded = { loaded.complete(it) }
            )
            binder.start()
            val result = loaded.await()
            assertTrue(result.isFailure)
            assertEquals("boom", result.exceptionOrNull()?.message)
        } finally {
            io.close()
        }
    }

    @Test
    fun hydrateAppliesRuntimeOrderWithoutPersistingOrClobberingUserPersistPath() {
        var persisted = 0
        val state = SortOrderState(ItemSortOrder.DATE_ADDED_DESC) { persisted++ }

        state.hydrate(ItemSortOrder.YEAR_DESC)
        assertEquals(ItemSortOrder.YEAR_DESC, state.state.value)
        assertEquals("hydration must not write back", 0, persisted)

        state.update(ItemSortOrder.TITLE_ASC)
        assertEquals(ItemSortOrder.TITLE_ASC, state.state.value)
        assertEquals(1, persisted)

        state.hydrate(ItemSortOrder.YEAR_DESC)
        assertEquals(ItemSortOrder.YEAR_DESC, state.state.value)
        assertEquals(1, persisted)
    }
}
