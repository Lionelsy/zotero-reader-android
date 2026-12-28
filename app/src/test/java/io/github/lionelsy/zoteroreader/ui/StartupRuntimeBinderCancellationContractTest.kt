package io.github.lionelsy.zoteroreader.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Baseline (red-existing) behavioural contracts for [StartupRuntimeBinder]: a cancellation raised
 * by the startup load and a failure raised by the bind callback must not be delivered as a result
 * or escape the binder's launch. Compiles against baseline `3ec0541` and fails at runtime there.
 */
class StartupRuntimeBinderCancellationContractTest {

    @Test
    fun cancellationFromLoadIsNotDeliveredAsFailureOrSuccess() = runBlocking<Unit> {
        val callbacks = AtomicInteger(0)
        val executor = Executors.newSingleThreadExecutor()
        val io = executor.asCoroutineDispatcher()
        try {
            val job = launch {
                val binder = StartupRuntimeBinder<String>(
                    scope = this,
                    ioDispatcher = io,
                    load = { throw CancellationException("stop") },
                    onLoaded = { callbacks.incrementAndGet() }
                )
                binder.start()
            }
            withTimeout(5_000) { job.join() }
        } finally {
            io.close()
        }
        assertEquals(0, callbacks.get())
    }

    @Test
    fun callbackFailureDoesNotEscapeStartupBinding() = runBlocking<Unit> {
        val called = CompletableDeferred<Unit>()
        val executor = Executors.newSingleThreadExecutor()
        val io = executor.asCoroutineDispatcher()
        try {
            val job = launch {
                val binder = StartupRuntimeBinder<String>(
                    scope = this,
                    ioDispatcher = io,
                    load = { "bound" },
                    onLoaded = {
                        called.complete(Unit)
                        throw IllegalStateException("bind boom")
                    }
                )
                binder.start()
            }
            withTimeout(5_000) { called.await() }
            withTimeout(5_000) { job.join() }
        } finally {
            io.close()
        }
        assertTrue(called.isCompleted)
    }
}
