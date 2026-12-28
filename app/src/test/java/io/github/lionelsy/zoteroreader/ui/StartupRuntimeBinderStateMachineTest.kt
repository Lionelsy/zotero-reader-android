package io.github.lionelsy.zoteroreader.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behaviour tests for the retryable startup state machine in [StartupRuntimeBinder]
 * (`StartupRuntimeState`, `state`, `retry()`); red-newapi against baseline `3ec0541`.
 */
class StartupRuntimeBinderStateMachineTest {

    @Test
    fun failedLoadMovesToFailedAndRetryReRunsLoadUntilReady() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val io = executor.asCoroutineDispatcher()
        try {
            val loads = AtomicInteger(0)
            val thirdLoadEntered = CompletableDeferred<Unit>()
            val results = CopyOnWriteArrayList<Result<String>>()
            val binder = StartupRuntimeBinder(
                scope = this,
                ioDispatcher = io,
                load = {
                    if (loads.incrementAndGet() == 1) throw IllegalStateException("boom")
                    if (loads.get() >= 3) thirdLoadEntered.complete(Unit)
                    "bound"
                },
                onLoaded = { results += it }
            )
            assertEquals(StartupRuntimeState.LOADING, binder.state.value)
            binder.start()
            awaitState(binder, StartupRuntimeState.FAILED)
            assertEquals(1, loads.get())
            assertEquals(1, results.size)
            assertEquals("boom", results[0].exceptionOrNull()?.message)

            binder.start()
            assertEquals(1, loads.get())

            binder.retry()
            assertEquals(StartupRuntimeState.LOADING, binder.state.value)
            awaitState(binder, StartupRuntimeState.READY)
            assertEquals(2, loads.get())
            assertEquals(2, results.size)
            assertEquals("bound", results[1].getOrThrow())

            binder.retry()
            assertFalse(eventWithin(event = thirdLoadEntered))
            assertEquals(2, loads.get())
            assertEquals(2, results.size)
        } finally {
            io.close()
        }
    }

    @Test
    fun retryIsIgnoredBeforeStartWhileLoadingAndAfterReady() = runBlocking {
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val io = executor.asCoroutineDispatcher()
        try {
            val loads = AtomicInteger(0)
            val entered = CompletableDeferred<Unit>()
            val extraLoadEntered = CompletableDeferred<Unit>()
            val results = CopyOnWriteArrayList<Result<String>>()
            val binder = StartupRuntimeBinder(
                scope = this,
                ioDispatcher = io,
                load = {
                    if (loads.incrementAndGet() >= 2) extraLoadEntered.complete(Unit)
                    entered.complete(Unit)
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    "bound"
                },
                onLoaded = { results += it }
            )
            assertEquals(StartupRuntimeState.LOADING, binder.state.value)
            binder.retry()
            assertEquals(0, loads.get())
            assertEquals(StartupRuntimeState.LOADING, binder.state.value)

            binder.start()
            withTimeout(5_000) { entered.await() }
            binder.retry()
            binder.start()
            assertEquals(1, loads.get())
            assertTrue(results.isEmpty())
            assertEquals(StartupRuntimeState.LOADING, binder.state.value)

            release.countDown()
            awaitState(binder, StartupRuntimeState.READY)
            assertEquals(1, loads.get())
            assertEquals(1, results.size)

            binder.retry()
            assertFalse(eventWithin(event = extraLoadEntered))
            assertEquals(1, loads.get())
            assertEquals(1, results.size)
            assertEquals(StartupRuntimeState.READY, binder.state.value)
        } finally {
            release.countDown()
            io.close()
        }
    }

    @Test
    fun repeatedFailuresStayRetryableAndDeliverSuccessOnce() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val io = executor.asCoroutineDispatcher()
        try {
            val loads = AtomicInteger(0)
            val fourthLoadEntered = CompletableDeferred<Unit>()
            val results = CopyOnWriteArrayList<Result<String>>()
            val binder = StartupRuntimeBinder(
                scope = this,
                ioDispatcher = io,
                load = {
                    when (loads.incrementAndGet()) {
                        1 -> throw IllegalStateException("fail1")
                        2 -> throw IllegalStateException("fail2")
                        4 -> {
                            fourthLoadEntered.complete(Unit)
                            "ok"
                        }
                        else -> "ok"
                    }
                },
                onLoaded = { results += it }
            )
            binder.start()
            awaitState(binder, StartupRuntimeState.FAILED)
            assertEquals(1, loads.get())
            assertEquals(1, results.size)
            assertEquals("fail1", results[0].exceptionOrNull()?.message)

            binder.start()
            assertEquals(1, loads.get())

            binder.retry()
            awaitState(binder, StartupRuntimeState.FAILED)
            assertEquals(2, loads.get())
            assertEquals(2, results.size)
            assertEquals("fail2", results[1].exceptionOrNull()?.message)

            binder.start()
            assertEquals(2, loads.get())

            binder.retry()
            awaitState(binder, StartupRuntimeState.READY)
            assertEquals(3, loads.get())
            assertEquals(3, results.size)
            assertEquals("ok", results[2].getOrThrow())

            binder.retry()
            assertFalse(eventWithin(event = fourthLoadEntered))
            assertEquals(3, loads.get())
            assertEquals(3, results.size)
        } finally {
            io.close()
        }
    }

    @Test
    fun bindingCallbackFailureMovesToFailedAndRetrySuccessDeliversAgain() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val io = executor.asCoroutineDispatcher()
        try {
            val loads = AtomicInteger(0)
            val callbacks = AtomicInteger(0)
            val thirdLoadEntered = CompletableDeferred<Unit>()
            val binder = StartupRuntimeBinder(
                scope = this,
                ioDispatcher = io,
                load = {
                    if (loads.incrementAndGet() >= 3) thirdLoadEntered.complete(Unit)
                    "bound"
                },
                onLoaded = {
                    if (callbacks.incrementAndGet() == 1) throw IllegalStateException("bind boom")
                }
            )
            binder.start()
            awaitState(binder, StartupRuntimeState.FAILED)
            assertEquals(1, loads.get())
            assertEquals(1, callbacks.get())

            binder.retry()
            awaitState(binder, StartupRuntimeState.READY)
            assertEquals(2, loads.get())
            assertEquals(2, callbacks.get())

            binder.retry()
            assertFalse(eventWithin(event = thirdLoadEntered))
            assertEquals(2, loads.get())
            assertEquals(2, callbacks.get())
        } finally {
            io.close()
        }
    }

    @Test
    fun concurrentStartAndRetryOnlyRunOneAttemptAtATime() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val releaseFirst = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val io = executor.asCoroutineDispatcher()
        try {
            val loads = AtomicInteger(0)
            val firstEntered = CompletableDeferred<Unit>()
            val successes = AtomicInteger(0)
            val failures = AtomicInteger(0)
            val binder = StartupRuntimeBinder(
                scope = scope,
                ioDispatcher = io,
                load = {
                    if (loads.incrementAndGet() == 1) {
                        firstEntered.complete(Unit)
                        assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                        throw IllegalStateException("boom")
                    }
                    "bound"
                },
                onLoaded = { result ->
                    if (result.isSuccess) successes.incrementAndGet() else failures.incrementAndGet()
                }
            )
            val startBarrier = CyclicBarrier(2)
            val startArrivals = CopyOnWriteArrayList<Int>()
            val starts = List(2) {
                scope.launch {
                    startArrivals += startBarrier.await(5, TimeUnit.SECONDS)
                    binder.start()
                }
            }
            starts.forEach { withTimeout(5_000) { it.join() } }
            assertEquals(setOf(0, 1), startArrivals.toSet())
            releaseFirst.countDown()
            awaitState(binder, StartupRuntimeState.FAILED)
            assertEquals(1, loads.get())

            val retryBarrier = CyclicBarrier(2)
            val retryArrivals = CopyOnWriteArrayList<Int>()
            val retries = List(2) {
                scope.launch {
                    retryArrivals += retryBarrier.await(5, TimeUnit.SECONDS)
                    binder.retry()
                }
            }
            retries.forEach { withTimeout(5_000) { it.join() } }
            assertEquals(setOf(0, 1), retryArrivals.toSet())
            awaitState(binder, StartupRuntimeState.READY)
            assertEquals(2, loads.get())
            assertEquals(1, successes.get())
            assertEquals(1, failures.get())
        } finally {
            releaseFirst.countDown()
            scope.cancel()
            io.close()
        }
    }

    @Test
    fun cancellationFromLoadKeepsBinderLoadingWithoutCallback() = runBlocking {
        val callbacks = AtomicInteger(0)
        val executor = Executors.newSingleThreadExecutor()
        val io = executor.asCoroutineDispatcher()
        try {
            lateinit var binder: StartupRuntimeBinder<String>
            val job = launch {
                binder = StartupRuntimeBinder(
                    scope = this,
                    ioDispatcher = io,
                    load = { throw CancellationException("stop") },
                    onLoaded = { callbacks.incrementAndGet() }
                )
                binder.start()
            }
            withTimeout(5_000) { job.join() }
            assertEquals(0, callbacks.get())
            assertEquals(StartupRuntimeState.LOADING, binder.state.value)
        } finally {
            io.close()
        }
    }
}

private suspend fun <T> awaitState(binder: StartupRuntimeBinder<T>, target: StartupRuntimeState) =
    withTimeout(5_000) { binder.state.first { it == target } }

private suspend fun eventWithin(millis: Long = 250L, event: CompletableDeferred<Unit>): Boolean =
    withTimeoutOrNull(millis) { event.await() } != null
