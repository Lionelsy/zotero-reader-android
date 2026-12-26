package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Behaviour tests for P2-25 (DESIGN-A §3.2 and §6.1.2): the interrupted backup-export dispatch,
 * the conservative empty-document predicate, the pure-JVM delete core seam
 * (`deleteCreatedEmptyBackupDocumentCore`), the cleanup coordinator's feedback/IO/exception rules,
 * the busy-gate path, and the frozen interrupted-export copy in both language resources.
 *
 * The thin Android adapter `deleteCreatedEmptyBackupDocument(context, uri, nowMillis)` only maps
 * platform calls onto the core and is NOT-RUN-DEVICE on the plain JVM.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackupExportInterruptedTest {

    @Test
    fun pickerActionDispatchMatrix() {
        assertEquals(
            "a cancelled picker with a captured passphrase is ignored",
            BackupExportPickerAction.Ignore,
            backupExportPickerAction(hasUri = false, hasPassphrase = true)
        )
        assertEquals(
            "a cancelled picker without a passphrase is ignored",
            BackupExportPickerAction.Ignore,
            backupExportPickerAction(hasUri = false, hasPassphrase = false)
        )
        assertEquals(
            "a returned URI with a passphrase runs the normal export",
            BackupExportPickerAction.Export,
            backupExportPickerAction(hasUri = true, hasPassphrase = true)
        )
        assertEquals(
            "a returned URI without a passphrase is an interrupted export",
            BackupExportPickerAction.CleanupInterrupted,
            backupExportPickerAction(hasUri = true, hasPassphrase = false)
        )
    }

    @Test
    fun shouldDeleteOnlyFreshZeroByteDeletableDocument() {
        assertEquals(600_000L, EMPTY_EXPORT_MAX_AGE_MILLIS)
        assertEquals(60_000L, EMPTY_EXPORT_CLOCK_SKEW_MILLIS)

        // Uses the production defaults of maxAgeMillis / clockSkewMillis.
        fun shouldDelete(
            isDocumentUri: Boolean = true,
            sizeBytes: Long? = 0L,
            lastModifiedMillis: Long? = FIXED_NOW_MILLIS - 1_000L,
            supportsDelete: Boolean = true,
            nowMillis: Long = FIXED_NOW_MILLIS
        ): Boolean = shouldDeleteCreatedEmptyDocument(
            isDocumentUri = isDocumentUri,
            sizeBytes = sizeBytes,
            lastModifiedMillis = lastModifiedMillis,
            supportsDelete = supportsDelete,
            nowMillis = nowMillis
        )

        // Fully satisfying case: a fresh, zero-byte, deletable document URI.
        assertTrue(shouldDelete())

        // Non-document URIs are never deleted, even when everything else matches.
        assertFalse("a non-document URI must never be deleted", shouldDelete(isDocumentUri = false))

        // Size must be exactly zero; unknown (null) and non-zero sizes are rejected.
        assertFalse("unknown size must not be deleted", shouldDelete(sizeBytes = null))
        assertFalse("negative size must not be deleted", shouldDelete(sizeBytes = -1L))
        assertFalse("non-empty document must not be deleted", shouldDelete(sizeBytes = 1L))
        assertTrue("zero-byte document is eligible", shouldDelete(sizeBytes = 0L))

        // Delete support: only true is accepted.
        assertFalse("a document without delete support must not be deleted", shouldDelete(supportsDelete = false))
        assertTrue("a deletable document is eligible", shouldDelete(supportsDelete = true))

        // lastModifiedMillis: null / 0 / negative are unknown and rejected.
        assertFalse("null lastModified must not be deleted", shouldDelete(lastModifiedMillis = null))
        assertFalse("zero lastModified must not be deleted", shouldDelete(lastModifiedMillis = 0L))
        assertFalse("negative lastModified must not be deleted", shouldDelete(lastModifiedMillis = -5L))

        // Age boundaries: age = nowMillis - lastModifiedMillis.
        assertTrue(
            "age = -60_000 (exact clock-skew tolerance) is allowed",
            shouldDelete(lastModifiedMillis = FIXED_NOW_MILLIS + 60_000L)
        )
        assertFalse(
            "age = -60_001 (beyond clock-skew tolerance) is rejected",
            shouldDelete(lastModifiedMillis = FIXED_NOW_MILLIS + 60_001L)
        )
        assertTrue(
            "age = 600_000 (exact max age) is allowed",
            shouldDelete(lastModifiedMillis = FIXED_NOW_MILLIS - 600_000L)
        )
        assertFalse(
            "age = 600_001 (older than max age) is rejected",
            shouldDelete(lastModifiedMillis = FIXED_NOW_MILLIS - 600_001L)
        )
        assertTrue("age = 0 is allowed", shouldDelete(lastModifiedMillis = FIXED_NOW_MILLIS))

        // now earlier than mtime beyond tolerance, and now far after mtime.
        assertFalse(
            "now earlier than mtime beyond tolerance is rejected",
            shouldDelete(lastModifiedMillis = FIXED_NOW_MILLIS + 60_001L, nowMillis = FIXED_NOW_MILLIS)
        )
        assertFalse(
            "a much older empty file is rejected",
            shouldDelete(lastModifiedMillis = FIXED_NOW_MILLIS - 10_000_000L, nowMillis = FIXED_NOW_MILLIS)
        )

        // Custom maxAgeMillis / clockSkewMillis override the defaults.
        assertTrue(
            "custom maxAge within limit",
            shouldDeleteCreatedEmptyDocument(
                isDocumentUri = true,
                sizeBytes = 0L,
                lastModifiedMillis = FIXED_NOW_MILLIS - 1_000L,
                supportsDelete = true,
                nowMillis = FIXED_NOW_MILLIS,
                maxAgeMillis = 1_000L,
                clockSkewMillis = 100L
            )
        )
        assertFalse(
            "custom maxAge beyond limit",
            shouldDeleteCreatedEmptyDocument(
                isDocumentUri = true,
                sizeBytes = 0L,
                lastModifiedMillis = FIXED_NOW_MILLIS - 1_001L,
                supportsDelete = true,
                nowMillis = FIXED_NOW_MILLIS,
                maxAgeMillis = 1_000L,
                clockSkewMillis = 100L
            )
        )
        assertTrue(
            "custom clock skew within limit",
            shouldDeleteCreatedEmptyDocument(
                isDocumentUri = true,
                sizeBytes = 0L,
                lastModifiedMillis = FIXED_NOW_MILLIS + 100L,
                supportsDelete = true,
                nowMillis = FIXED_NOW_MILLIS,
                maxAgeMillis = 1_000L,
                clockSkewMillis = 100L
            )
        )
        assertFalse(
            "custom clock skew beyond limit",
            shouldDeleteCreatedEmptyDocument(
                isDocumentUri = true,
                sizeBytes = 0L,
                lastModifiedMillis = FIXED_NOW_MILLIS + 101L,
                supportsDelete = true,
                nowMillis = FIXED_NOW_MILLIS,
                maxAgeMillis = 1_000L,
                clockSkewMillis = 100L
            )
        )
    }

    @Test
    fun handleFeedbackBeforeActionAndDeleteOnInjectedIoDispatcher() {
        runTest {
            val ioDispatcher = StandardTestDispatcher(testScheduler)
            var feedbackCalls = 0
            var deleteCalls = 0
            var actionCompleted = false
            var captured: ContinuationInterceptor? = null
            val events = mutableListOf<String>()

            handleInterruptedBackupExport(
                runAction = { block ->
                    events += "runAction"
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        block()
                        actionCompleted = true
                    }
                },
                onFeedback = {
                    feedbackCalls++
                    events += "feedback"
                },
                ioDispatcher = ioDispatcher,
                deleteDocument = {
                    deleteCalls++
                    captured = currentCoroutineContext()[ContinuationInterceptor]
                    true
                }
            )

            assertEquals("onFeedback must run exactly once", 1, feedbackCalls)
            assertEquals("feedback must be delivered before runAction receives the block", listOf("feedback", "runAction"), events)
            assertEquals("deleteDocument must wait for the injected IO dispatcher", 0, deleteCalls)
            assertFalse("the action must not complete before the IO dispatcher runs", actionCompleted)

            // backgroundScope work is delivered at the current virtual time by runCurrent().
            runCurrent()

            assertEquals("deleteDocument must run exactly once", 1, deleteCalls)
            assertSame("deleteDocument must run on the injected IO dispatcher", ioDispatcher, captured)
            assertTrue("the action must complete once the IO dispatcher has run", actionCompleted)
            assertEquals("onFeedback must still have run exactly once", 1, feedbackCalls)
        }

        // Real single-thread IO dispatcher: the delete actually leaves the caller thread.
        val executor = Executors.newSingleThreadExecutor()
        val realIo = executor.asCoroutineDispatcher()
        try {
            val callerThread = Thread.currentThread()
            var deleteCalls = 0
            var deleteThread: Thread? = null
            runBlocking {
                handleInterruptedBackupExport(
                    runAction = { block -> launch { block() } },
                    onFeedback = { },
                    ioDispatcher = realIo,
                    deleteDocument = {
                        deleteCalls++
                        deleteThread = Thread.currentThread()
                        true
                    }
                )
            }
            assertEquals(1, deleteCalls)
            val executedOn = deleteThread
            assertNotNull("deleteDocument must have run", executedOn)
            assertNotEquals("deleteDocument must not run on the caller thread", callerThread, executedOn)
        } finally {
            realIo.close()
        }
    }

    @Test
    fun deleteCoreHonorsDocumentUriAndMetadataPresence() {
        // isDocumentUri = false: even fully satisfying metadata must neither query nor delete.
        var queryCalls = 0
        var deleteCalls = 0
        val nonDocumentResult = deleteCreatedEmptyBackupDocumentCore(
            isDocumentUri = false,
            queryMetadata = {
                queryCalls++
                freshMetadata()
            },
            deleteDocument = {
                deleteCalls++
                true
            },
            nowMillis = FIXED_NOW_MILLIS
        )
        assertFalse("a non-document URI must return false", nonDocumentResult)
        assertEquals("isDocumentUri=false must not query metadata", 0, queryCalls)
        assertEquals("isDocumentUri=false must not delete", 0, deleteCalls)

        // Missing metadata row (null cursor / empty cursor / unknown): no delete.
        queryCalls = 0
        deleteCalls = 0
        val nullMetadataResult = deleteCreatedEmptyBackupDocumentCore(
            isDocumentUri = true,
            queryMetadata = {
                queryCalls++
                null
            },
            deleteDocument = {
                deleteCalls++
                true
            },
            nowMillis = FIXED_NOW_MILLIS
        )
        assertFalse("unknown metadata must return false", nullMetadataResult)
        assertEquals("metadata must be queried once", 1, queryCalls)
        assertEquals("unknown metadata must not delete", 0, deleteCalls)

        // Each unknown/missing column falls back to null and thus to a conservative false.
        val unknownColumns = listOf(
            "sizeBytes=null" to freshMetadata(sizeBytes = null),
            "lastModifiedMillis=null" to freshMetadata(lastModifiedMillis = null),
            "supportsDelete=null" to freshMetadata(supportsDelete = null),
            "supportsDelete=false" to freshMetadata(supportsDelete = false)
        )
        for ((label, meta) in unknownColumns) {
            var deletes = 0
            val result = deleteCreatedEmptyBackupDocumentCore(
                isDocumentUri = true,
                queryMetadata = { meta },
                deleteDocument = {
                    deletes++
                    true
                },
                nowMillis = FIXED_NOW_MILLIS
            )
            assertFalse("$label must not delete", result)
            assertEquals("$label must not call deleteDocument", 0, deletes)
        }
    }

    @Test
    fun deleteCoreTrueBoundariesOnlyCallDeleteOnce() {
        val trueBoundaries = listOf(
            "age=0" to FIXED_NOW_MILLIS,
            "age=-60_000 (clock skew edge)" to FIXED_NOW_MILLIS + 60_000L,
            "age=60_000" to FIXED_NOW_MILLIS - 60_000L,
            "age=600_000 (max age edge)" to FIXED_NOW_MILLIS - 600_000L
        )
        for ((label, lastModified) in trueBoundaries) {
            val recorder = DeleteCoreRecorder(metadata = freshMetadata(lastModifiedMillis = lastModified))
            val result = recorder.invoke(nowMillis = FIXED_NOW_MILLIS)
            assertTrue("$label must be accepted", result)
            assertEquals("$label must query metadata exactly once", 1, recorder.queryCalls)
            assertEquals("$label must delete exactly once", 1, recorder.deleteCalls)
        }

        val falseCases = listOf(
            "sizeBytes=1" to freshMetadata(sizeBytes = 1L),
            "sizeBytes=-1" to freshMetadata(sizeBytes = -1L),
            "sizeBytes=null" to freshMetadata(sizeBytes = null),
            "age=-60_001" to freshMetadata(lastModifiedMillis = FIXED_NOW_MILLIS + 60_001L),
            "age=600_001" to freshMetadata(lastModifiedMillis = FIXED_NOW_MILLIS - 600_001L),
            "lastModifiedMillis=0" to freshMetadata(lastModifiedMillis = 0L),
            "lastModifiedMillis=null" to freshMetadata(lastModifiedMillis = null),
            "supportsDelete=false" to freshMetadata(supportsDelete = false),
            "supportsDelete=null" to freshMetadata(supportsDelete = null)
        )
        for ((label, meta) in falseCases) {
            val recorder = DeleteCoreRecorder(metadata = meta)
            val result = recorder.invoke(nowMillis = FIXED_NOW_MILLIS)
            assertFalse("$label must be rejected", result)
            assertEquals("$label must query metadata exactly once", 1, recorder.queryCalls)
            assertEquals("$label must not delete", 0, recorder.deleteCalls)
        }

        // Custom maxAgeMillis / clockSkewMillis are forwarded to the predicate.
        val customAgeWithin = DeleteCoreRecorder(
            metadata = freshMetadata(lastModifiedMillis = FIXED_NOW_MILLIS - 1_000L)
        )
        assertTrue(customAgeWithin.invoke(nowMillis = FIXED_NOW_MILLIS, maxAgeMillis = 1_000L))
        assertEquals(1, customAgeWithin.deleteCalls)

        val customAgeBeyond = DeleteCoreRecorder(
            metadata = freshMetadata(lastModifiedMillis = FIXED_NOW_MILLIS - 1_001L)
        )
        assertFalse(customAgeBeyond.invoke(nowMillis = FIXED_NOW_MILLIS, maxAgeMillis = 1_000L))
        assertEquals(0, customAgeBeyond.deleteCalls)

        val customSkewWithin = DeleteCoreRecorder(
            metadata = freshMetadata(lastModifiedMillis = FIXED_NOW_MILLIS + 100L)
        )
        assertTrue(customSkewWithin.invoke(nowMillis = FIXED_NOW_MILLIS, clockSkewMillis = 100L))
        assertEquals(1, customSkewWithin.deleteCalls)

        val customSkewBeyond = DeleteCoreRecorder(
            metadata = freshMetadata(lastModifiedMillis = FIXED_NOW_MILLIS + 101L)
        )
        assertFalse(customSkewBeyond.invoke(nowMillis = FIXED_NOW_MILLIS, clockSkewMillis = 100L))
        assertEquals(0, customSkewBeyond.deleteCalls)

        // deleteDocument returning false is reported as false after exactly one delete attempt.
        val falseDelete = DeleteCoreRecorder(deleteResult = false)
        assertFalse(falseDelete.invoke())
        assertEquals(1, falseDelete.deleteCalls)

        // Second call after the document is gone (metadata null) is idempotent and does not delete again.
        val idempotent = DeleteCoreRecorder()
        assertTrue(idempotent.invoke())
        assertEquals(1, idempotent.deleteCalls)
        idempotent.metadata = null
        assertFalse("a second call with missing metadata must return false", idempotent.invoke())
        assertEquals("a second call must not delete again", 1, idempotent.deleteCalls)
    }

    @Test
    fun deleteCoreSwallowsQueryAndDeleteExceptionsButPropagatesCancellationAndError() {
        // queryMetadata throwing ordinary exceptions is swallowed as false; delete is never called.
        val queryFailures = listOf<Exception>(
            SecurityException("query denied"),
            IllegalStateException("query state"),
            RuntimeException("query runtime")
        )
        for (failure in queryFailures) {
            var deleteCalls = 0
            val result = deleteCreatedEmptyBackupDocumentCore(
                isDocumentUri = true,
                queryMetadata = { throw failure },
                deleteDocument = {
                    deleteCalls++
                    true
                },
                nowMillis = FIXED_NOW_MILLIS
            )
            assertFalse("query failure ${failure::class.java.simpleName} must be swallowed", result)
            assertEquals("query failure must not call deleteDocument", 0, deleteCalls)
        }

        // deleteDocument throwing ordinary exceptions is swallowed as false.
        val deleteFailures = listOf<Exception>(
            SecurityException("delete denied"),
            FileNotFoundException("delete missing"),
            IllegalArgumentException("delete bad"),
            UnsupportedOperationException("delete unsupported"),
            IllegalStateException("delete state"),
            IOException("delete io"),
            RuntimeException("delete runtime")
        )
        for (failure in deleteFailures) {
            var deleteCalls = 0
            val result = deleteCreatedEmptyBackupDocumentCore(
                isDocumentUri = true,
                queryMetadata = { freshMetadata() },
                deleteDocument = {
                    deleteCalls++
                    throw failure
                },
                nowMillis = FIXED_NOW_MILLIS
            )
            assertFalse("delete failure ${failure::class.java.simpleName} must be swallowed", result)
            assertEquals("delete failure still attempted delete exactly once", 1, deleteCalls)
        }

        // CancellationException from queryMetadata propagates as the same instance.
        val queryCancellation = CancellationException("query cancelled")
        var deleteCallsAfterQueryCancel = 0
        val thrownFromQuery = captureThrowable {
            deleteCreatedEmptyBackupDocumentCore(
                isDocumentUri = true,
                queryMetadata = { throw queryCancellation },
                deleteDocument = {
                    deleteCallsAfterQueryCancel++
                    true
                },
                nowMillis = FIXED_NOW_MILLIS
            )
        }
        assertSame(queryCancellation, thrownFromQuery)
        assertEquals(0, deleteCallsAfterQueryCancel)

        // CancellationException from deleteDocument propagates as the same instance.
        val deleteCancellation = CancellationException("delete cancelled")
        var deleteCallsWithCancel = 0
        val thrownFromDelete = captureThrowable {
            deleteCreatedEmptyBackupDocumentCore(
                isDocumentUri = true,
                queryMetadata = { freshMetadata() },
                deleteDocument = {
                    deleteCallsWithCancel++
                    throw deleteCancellation
                },
                nowMillis = FIXED_NOW_MILLIS
            )
        }
        assertSame(deleteCancellation, thrownFromDelete)
        assertEquals(1, deleteCallsWithCancel)

        // Errors (AssertionError / OutOfMemoryError) propagate as the same instance from queryMetadata.
        val queryAssertion = AssertionError("query error")
        val thrownQueryAssertion = captureThrowable {
            deleteCreatedEmptyBackupDocumentCore(
                isDocumentUri = true,
                queryMetadata = { throw queryAssertion },
                deleteDocument = { true },
                nowMillis = FIXED_NOW_MILLIS
            )
        }
        assertSame(queryAssertion, thrownQueryAssertion)

        val queryOom = OutOfMemoryError("query oom")
        val thrownQueryOom = captureThrowable {
            deleteCreatedEmptyBackupDocumentCore(
                isDocumentUri = true,
                queryMetadata = { throw queryOom },
                deleteDocument = { true },
                nowMillis = FIXED_NOW_MILLIS
            )
        }
        assertSame(queryOom, thrownQueryOom)

        // ...and from deleteDocument.
        val deleteAssertion = AssertionError("delete error")
        val thrownDeleteAssertion = captureThrowable {
            deleteCreatedEmptyBackupDocumentCore(
                isDocumentUri = true,
                queryMetadata = { freshMetadata() },
                deleteDocument = { throw deleteAssertion },
                nowMillis = FIXED_NOW_MILLIS
            )
        }
        assertSame(deleteAssertion, thrownDeleteAssertion)

        val deleteOom = OutOfMemoryError("delete oom")
        val thrownDeleteOom = captureThrowable {
            deleteCreatedEmptyBackupDocumentCore(
                isDocumentUri = true,
                queryMetadata = { freshMetadata() },
                deleteDocument = { throw deleteOom },
                nowMillis = FIXED_NOW_MILLIS
            )
        }
        assertSame(deleteOom, thrownDeleteOom)

        // An exception leaves no internal state behind: a reused lambda still works afterwards.
        var throwOnce = true
        var deleteCalls = 0
        val flakyDelete: () -> Boolean = {
            deleteCalls++
            if (throwOnce) {
                throwOnce = false
                throw SecurityException("first attempt")
            }
            true
        }
        val firstAttempt = deleteCreatedEmptyBackupDocumentCore(
            isDocumentUri = true,
            queryMetadata = { freshMetadata() },
            deleteDocument = flakyDelete,
            nowMillis = FIXED_NOW_MILLIS
        )
        assertFalse("the first, throwing attempt returns false", firstAttempt)
        val secondAttempt = deleteCreatedEmptyBackupDocumentCore(
            isDocumentUri = true,
            queryMetadata = { freshMetadata() },
            deleteDocument = flakyDelete,
            nowMillis = FIXED_NOW_MILLIS
        )
        assertTrue("a later normal call still deletes", secondAttempt)
        assertEquals(2, deleteCalls)
    }

    @Test
    fun handleSwallowsDeleteExceptionsButNotCancellationOrError() {
        fun runSynchronously(
            onFeedback: () -> Unit,
            ioDispatcher: CoroutineDispatcher? = null,
            deleteDocument: suspend () -> Boolean
        ) {
            if (ioDispatcher == null) {
                handleInterruptedBackupExport(
                    runAction = { block -> runBlocking { block() } },
                    onFeedback = onFeedback,
                    deleteDocument = deleteDocument
                )
            } else {
                handleInterruptedBackupExport(
                    runAction = { block -> runBlocking { block() } },
                    onFeedback = onFeedback,
                    ioDispatcher = ioDispatcher,
                    deleteDocument = deleteDocument
                )
            }
        }

        // Ordinary exceptions from deleteDocument are swallowed; feedback still lands exactly once.
        val swallowFailures = listOf<Exception>(
            SecurityException("denied"),
            FileNotFoundException("missing"),
            UnsupportedOperationException("unsupported"),
            IllegalArgumentException("bad"),
            IllegalStateException("state"),
            IOException("io"),
            RuntimeException("runtime")
        )
        for (failure in swallowFailures) {
            var feedbackCalls = 0
            var deleteCalls = 0
            runSynchronously(
                onFeedback = { feedbackCalls++ },
                ioDispatcher = Dispatchers.Unconfined,
                deleteDocument = {
                    deleteCalls++
                    throw failure
                }
            )
            assertEquals("${failure::class.java.simpleName} must not change the feedback count", 1, feedbackCalls)
            assertEquals("${failure::class.java.simpleName} still attempts delete exactly once", 1, deleteCalls)
        }

        // deleteDocument returning false (with the default IO dispatcher) is also silent and runs
        // off the caller thread.
        val callerThread = Thread.currentThread()
        var deleteThread: Thread? = null
        var falseFeedbackCalls = 0
        var falseDeleteCalls = 0
        runSynchronously(
            onFeedback = { falseFeedbackCalls++ },
            deleteDocument = {
                deleteThread = Thread.currentThread()
                falseDeleteCalls++
                false
            }
        )
        assertNotNull("deleteDocument must run on the default IO dispatcher", deleteThread)
        assertNotEquals(
            "default ioDispatcher must not run deleteDocument on the caller thread",
            callerThread,
            deleteThread
        )
        assertEquals("delete=false must still show feedback exactly once", 1, falseFeedbackCalls)
        assertEquals("delete=false still attempts delete exactly once", 1, falseDeleteCalls)

        // CancellationException from deleteDocument propagates as the same instance.
        val cancellation = CancellationException("cancelled export cleanup")
        var cancellationFeedback = 0
        var cancellationDeleteCalls = 0
        val thrownCancellation = captureThrowable {
            runSynchronously(
                onFeedback = { cancellationFeedback++ },
                ioDispatcher = Dispatchers.Unconfined,
                deleteDocument = {
                    cancellationDeleteCalls++
                    throw cancellation
                }
            )
        }
        assertSame(cancellation, thrownCancellation)
        assertEquals("feedback must have fired before the cancellation escaped", 1, cancellationFeedback)
        assertEquals(1, cancellationDeleteCalls)

        // Errors (AssertionError / OutOfMemoryError / custom Error subclass) propagate as the same instance.
        val errors = listOf<Error>(
            AssertionError("assert"),
            OutOfMemoryError("oom"),
            object : Error("custom error") {}
        )
        for (error in errors) {
            var errorFeedback = 0
            var errorDeleteCalls = 0
            val thrownError = captureThrowable {
                runSynchronously(
                    onFeedback = { errorFeedback++ },
                    ioDispatcher = Dispatchers.Unconfined,
                    deleteDocument = {
                        errorDeleteCalls++
                        throw error
                    }
                )
            }
            assertSame(error, thrownError)
            assertEquals("feedback must have fired before the error escaped", 1, errorFeedback)
            assertEquals(1, errorDeleteCalls)
        }
    }

    @Test
    fun gateBusyStillShowsFeedbackAndSkipsDelete() = runTest {
        // A runAction that silently drops the block models a busy ConfigBackupActionGate.
        var fakeFeedbackCalls = 0
        var fakeDeleteCalls = 0
        handleInterruptedBackupExport(
            runAction = { /* busy gate: the cleanup block is dropped */ },
            onFeedback = { fakeFeedbackCalls++ },
            ioDispatcher = Dispatchers.Unconfined,
            deleteDocument = {
                fakeDeleteCalls++
                true
            }
        )
        assertEquals("feedback must still be shown when the action is dropped", 1, fakeFeedbackCalls)
        assertEquals("a dropped action must not delete", 0, fakeDeleteCalls)

        // Real ConfigBackupActionRunner: while its gate is held, the cleanup block is refused but
        // the user still gets the feedback; once the gate is free, the cleanup runs.
        val runner = ConfigBackupActionRunner(backgroundScope)
        val release = CompletableDeferred<Unit>()
        runner.launch { release.await() }
        runCurrent()
        assertTrue("the first action must hold the runner busy", runner.busy.value)

        var feedbackCalls = 0
        var deleteCalls = 0
        handleInterruptedBackupExport(
            runAction = runner::launch,
            onFeedback = { feedbackCalls++ },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            deleteDocument = {
                deleteCalls++
                true
            }
        )
        assertEquals("feedback must be delivered synchronously even while the gate is busy", 1, feedbackCalls)
        // backgroundScope work (including a refused action) is delivered by runCurrent().
        runCurrent()
        assertEquals("busy gate must not swallow the interrupted feedback", 1, feedbackCalls)
        assertEquals("busy gate must drop the cleanup action", 0, deleteCalls)
        assertTrue("the first action still holds the gate", runner.busy.value)

        release.complete(Unit)
        runCurrent()
        assertFalse("the runner must be free once the first action ends", runner.busy.value)

        handleInterruptedBackupExport(
            runAction = runner::launch,
            onFeedback = { feedbackCalls++ },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            deleteDocument = {
                deleteCalls++
                true
            }
        )
        // backgroundScope work (including a refused action) is delivered by runCurrent().
        runCurrent()
        assertEquals("feedback must fire once per interrupted export", 2, feedbackCalls)
        assertEquals("a free gate must run the cleanup delete", 1, deleteCalls)
    }

    @Test
    fun handleFeedbackThrowingSkipsAction() {
        val boom = RuntimeException("feedback failed")
        var runActionCalls = 0
        var deleteCalls = 0

        val thrown = captureThrowable {
            handleInterruptedBackupExport(
                runAction = { runActionCalls++ },
                onFeedback = { throw boom },
                ioDispatcher = Dispatchers.Unconfined,
                deleteDocument = {
                    deleteCalls++
                    true
                }
            )
        }

        assertSame(boom, thrown)
        assertEquals("a throwing feedback must prevent runAction from being invoked", 0, runActionCalls)
        assertEquals("no delete may be attempted when feedback throws", 0, deleteCalls)
    }

    @Test
    fun handleRunActionThrowingPropagatesAfterFeedback() {
        val boom = IllegalStateException("launcher cancelled")
        var runActionCalls = 0
        var feedbackCalls = 0
        var deleteCalls = 0

        val thrown = captureThrowable {
            handleInterruptedBackupExport(
                runAction = {
                    runActionCalls++
                    throw boom
                },
                onFeedback = { feedbackCalls++ },
                ioDispatcher = Dispatchers.Unconfined,
                deleteDocument = {
                    deleteCalls++
                    true
                }
            )
        }

        assertSame(boom, thrown)
        assertEquals("the launcher must have been called once", 1, runActionCalls)
        assertEquals("feedback must already have been delivered before the launcher throws", 1, feedbackCalls)
        assertEquals("no delete may be attempted when the launcher throws", 0, deleteCalls)
    }

    @Test
    fun interruptedCopyResourcesAreFrozen() {
        val chinese = ResourceFileAppStrings()
        val english = EnglishTestStrings()

        val zh = chinese[R.string.settings_backup_export_interrupted]
        val en = english[R.string.settings_backup_export_interrupted]

        assertEquals("备份导出已中断，请重新输入密码并导出", zh)
        assertEquals("Backup export was interrupted. Enter the password again to export", en)

        for ((language, text) in listOf("zh" to zh, "en" to en)) {
            assertFalse("$language copy must not contain a percent sign", text.contains('%'))
            assertEquals("$language copy must not carry surrounding whitespace", text.trim(), text)
            assertTrue("$language copy must not be empty", text.isNotEmpty())
            assertFalse(
                "$language copy must not contain a line break",
                text.contains('\n') || text.contains('\r')
            )
        }
        assertFalse(
            "English copy must be plain ASCII without control characters",
            en.any { it.code !in 0x20..0x7E }
        )

        assertTrue(
            "values/strings_settings.xml must define settings_backup_export_interrupted",
            chinese.stringNames().contains("settings_backup_export_interrupted")
        )
        assertEquals(
            "备份导出已中断，请重新输入密码并导出",
            chinese.stringByName()["settings_backup_export_interrupted"]
        )
        assertEquals(
            "Backup export was interrupted. Enter the password again to export",
            english.stringByName()["settings_backup_export_interrupted"]
        )

        val zhNames = chinese.stringByName().keys.toList()
        val enNames = english.stringByName().keys.toList()
        val zhPickerIndex = zhNames.indexOf("settings_file_picker_unavailable")
        val enPickerIndex = enNames.indexOf("settings_file_picker_unavailable")
        assertTrue("chinese resources must keep settings_file_picker_unavailable", zhPickerIndex >= 0)
        assertTrue("english resources must keep settings_file_picker_unavailable", enPickerIndex >= 0)

        assertEquals(
            "the chinese interrupted copy must immediately follow settings_file_picker_unavailable",
            zhPickerIndex + 1,
            zhNames.indexOf("settings_backup_export_interrupted")
        )
        assertEquals(
            "the english interrupted copy must immediately follow settings_file_picker_unavailable",
            enPickerIndex + 1,
            enNames.indexOf("settings_backup_export_interrupted")
        )
        assertEquals(
            "both language files must place the new key in the same relative order",
            zhNames.indexOf("settings_backup_export_interrupted") - zhPickerIndex,
            enNames.indexOf("settings_backup_export_interrupted") - enPickerIndex
        )
    }
}

private const val FIXED_NOW_MILLIS = 1_700_000_000_000L

private fun freshMetadata(
    sizeBytes: Long? = 0L,
    lastModifiedMillis: Long? = FIXED_NOW_MILLIS - 1_000L,
    supportsDelete: Boolean? = true
): BackupDocumentMetadata = BackupDocumentMetadata(
    sizeBytes = sizeBytes,
    lastModifiedMillis = lastModifiedMillis,
    supportsDelete = supportsDelete
)

private class DeleteCoreRecorder(
    var metadata: BackupDocumentMetadata? = freshMetadata(),
    var deleteResult: Boolean = true
) {
    var queryCalls = 0
    var deleteCalls = 0

    fun invoke(
        nowMillis: Long = FIXED_NOW_MILLIS,
        maxAgeMillis: Long = EMPTY_EXPORT_MAX_AGE_MILLIS,
        clockSkewMillis: Long = EMPTY_EXPORT_CLOCK_SKEW_MILLIS
    ): Boolean = deleteCreatedEmptyBackupDocumentCore(
        isDocumentUri = true,
        queryMetadata = {
            queryCalls++
            metadata
        },
        deleteDocument = {
            deleteCalls++
            deleteResult
        },
        nowMillis = nowMillis,
        maxAgeMillis = maxAgeMillis,
        clockSkewMillis = clockSkewMillis
    )
}

private fun captureThrowable(block: () -> Unit): Throwable? =
    try {
        block()
        null
    } catch (t: Throwable) {
        t
    }
