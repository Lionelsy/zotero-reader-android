package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behaviour tests for the pure startup gate policy [StartupGatePolicy]; red-newapi against
 * baseline `3ec0541` (also relies on the H2-04 four-argument `WriteOperationGate.blockReason`).
 */
class StartupGatePolicyTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Test
    fun failedStartupWriteBlockIsNotTheClearingMessage() {
        listOf(chinese, english).forEach { strings ->
            val failed = StartupGatePolicy.writeBlockReason(
                deferred = true,
                settingsLoaded = false,
                state = StartupRuntimeState.FAILED,
                isClearing = false,
                configBackupBusy = false,
                strings = strings
            )
            assertEquals(strings[R.string.viewmodel_startup_load_failed], failed)
            assertNotEquals(strings[R.string.viewmodel_clearing_in_progress], failed)
            assertNotEquals(strings[R.string.viewmodel_coroutine_recovered], failed)

            assertEquals(
                strings[R.string.viewmodel_startup_load_failed],
                StartupGatePolicy.writeBlockReason(
                    deferred = true,
                    settingsLoaded = true,
                    state = StartupRuntimeState.FAILED,
                    isClearing = false,
                    configBackupBusy = false,
                    strings = strings
                )
            )
            assertEquals(
                strings[R.string.viewmodel_startup_load_failed],
                StartupGatePolicy.writeBlockReason(
                    deferred = false,
                    settingsLoaded = false,
                    state = StartupRuntimeState.FAILED,
                    isClearing = false,
                    configBackupBusy = false,
                    strings = strings
                )
            )
            assertNull(
                StartupGatePolicy.writeBlockReason(
                    deferred = true,
                    settingsLoaded = true,
                    state = StartupRuntimeState.READY,
                    isClearing = false,
                    configBackupBusy = false,
                    strings = strings
                )
            )
        }
    }

    @Test
    fun pendingStartupWriteBlockIsPreparingNotClearing() {
        listOf(chinese, english).forEach { strings ->
            listOf(StartupRuntimeState.LOADING, StartupRuntimeState.READY).forEach { state ->
                val reason = StartupGatePolicy.writeBlockReason(
                    deferred = true,
                    settingsLoaded = false,
                    state = state,
                    isClearing = false,
                    configBackupBusy = false,
                    strings = strings
                )
                assertEquals(strings[R.string.startup_ui_preparing], reason)
                assertNotEquals(strings[R.string.viewmodel_clearing_in_progress], reason)
            }
            assertNull(
                StartupGatePolicy.writeBlockReason(
                    deferred = true,
                    settingsLoaded = true,
                    state = StartupRuntimeState.READY,
                    isClearing = false,
                    configBackupBusy = false,
                    strings = strings
                )
            )
            assertNull(
                StartupGatePolicy.writeBlockReason(
                    deferred = false,
                    settingsLoaded = false,
                    state = StartupRuntimeState.READY,
                    isClearing = false,
                    configBackupBusy = false,
                    strings = strings
                )
            )
        }
    }

    @Test
    fun writeBlockPriorityKeepsClearingThenPendingClearThenConfigBackupOverStartupFailure() {
        listOf(chinese, english).forEach { strings ->
            listOf(false, true).forEach { settingsLoaded ->
                val failedReason = { isClearing: Boolean, configBackupBusy: Boolean, clearAllNoteUnresolved: Boolean ->
                    StartupGatePolicy.writeBlockReason(
                        deferred = true,
                        settingsLoaded = settingsLoaded,
                        state = StartupRuntimeState.FAILED,
                        isClearing = isClearing,
                        configBackupBusy = configBackupBusy,
                        strings = strings,
                        clearAllNoteUnresolved = clearAllNoteUnresolved
                    )
                }
                assertEquals(
                    strings[R.string.viewmodel_clearing_in_progress],
                    failedReason(true, true, true)
                )
                assertEquals(
                    strings[R.string.viewmodel_clear_note_remains],
                    failedReason(false, true, true)
                )
                assertEquals(
                    strings[R.string.viewmodel_config_backup_in_progress],
                    failedReason(false, true, false)
                )
                assertEquals(
                    strings[R.string.viewmodel_startup_load_failed],
                    failedReason(false, false, false)
                )
            }
            assertEquals(
                strings[R.string.startup_ui_preparing],
                StartupGatePolicy.writeBlockReason(
                    deferred = true,
                    settingsLoaded = false,
                    state = StartupRuntimeState.LOADING,
                    isClearing = false,
                    configBackupBusy = false,
                    strings = strings,
                    clearAllNoteUnresolved = false
                )
            )
        }
    }

    @Test
    fun settingsEntryOpensOnlyWhenLoadedAndFlagsFailureFirst() {
        assertEquals(
            StartupSettingsDecision.OPEN,
            StartupGatePolicy.settingsDecision(false, false, StartupRuntimeState.READY)
        )
        assertEquals(
            StartupSettingsDecision.OPEN,
            StartupGatePolicy.settingsDecision(false, true, StartupRuntimeState.READY)
        )
        assertEquals(
            StartupSettingsDecision.OPEN,
            StartupGatePolicy.settingsDecision(true, true, StartupRuntimeState.READY)
        )
        assertEquals(
            StartupSettingsDecision.WAIT,
            StartupGatePolicy.settingsDecision(true, false, StartupRuntimeState.LOADING)
        )
        assertEquals(
            StartupSettingsDecision.WAIT,
            StartupGatePolicy.settingsDecision(true, false, StartupRuntimeState.READY)
        )
        assertEquals(
            StartupSettingsDecision.SHOW_FAILURE,
            StartupGatePolicy.settingsDecision(true, false, StartupRuntimeState.FAILED)
        )
        assertEquals(
            StartupSettingsDecision.SHOW_FAILURE,
            StartupGatePolicy.settingsDecision(true, true, StartupRuntimeState.FAILED)
        )
        assertEquals(
            StartupSettingsDecision.SHOW_FAILURE,
            StartupGatePolicy.settingsDecision(false, true, StartupRuntimeState.FAILED)
        )
    }

    @Test
    fun settingsLoadCompletesOnlyAfterRegistrationAndNotFailedOutsideClear() {
        assertTrue(
            StartupGatePolicy.canMarkSettingsLoaded(
                settingsArrived = true,
                ownerBound = true,
                accountArrived = true,
                isClearing = false,
                registrationComplete = true,
                state = StartupRuntimeState.READY
            )
        )
        assertTrue(
            StartupGatePolicy.canMarkSettingsLoaded(
                settingsArrived = true,
                ownerBound = true,
                accountArrived = true,
                isClearing = false,
                registrationComplete = true,
                state = StartupRuntimeState.LOADING
            )
        )
        assertFalse(
            StartupGatePolicy.canMarkSettingsLoaded(
                settingsArrived = false,
                ownerBound = true,
                accountArrived = true,
                isClearing = false,
                registrationComplete = true,
                state = StartupRuntimeState.READY
            )
        )
        assertFalse(
            StartupGatePolicy.canMarkSettingsLoaded(
                settingsArrived = true,
                ownerBound = false,
                accountArrived = true,
                isClearing = false,
                registrationComplete = true,
                state = StartupRuntimeState.READY
            )
        )
        assertFalse(
            StartupGatePolicy.canMarkSettingsLoaded(
                settingsArrived = true,
                ownerBound = true,
                accountArrived = false,
                isClearing = false,
                registrationComplete = true,
                state = StartupRuntimeState.READY
            )
        )
        assertFalse(
            StartupGatePolicy.canMarkSettingsLoaded(
                settingsArrived = true,
                ownerBound = true,
                accountArrived = true,
                isClearing = false,
                registrationComplete = false,
                state = StartupRuntimeState.READY
            )
        )
        assertFalse(
            StartupGatePolicy.canMarkSettingsLoaded(
                settingsArrived = true,
                ownerBound = true,
                accountArrived = true,
                isClearing = true,
                registrationComplete = true,
                state = StartupRuntimeState.READY
            )
        )
        assertFalse(
            StartupGatePolicy.canMarkSettingsLoaded(
                settingsArrived = true,
                ownerBound = true,
                accountArrived = true,
                isClearing = false,
                registrationComplete = true,
                state = StartupRuntimeState.FAILED
            )
        )
    }

    @Test
    fun startupFailureCopyIsDistinctFromRecoveredAndPreparing() {
        assertEquals(
            "应用启动未完成，请重试",
            chinese[R.string.viewmodel_startup_load_failed]
        )
        assertEquals(
            "App startup didn't finish. Try again.",
            english[R.string.viewmodel_startup_load_failed]
        )
        listOf(chinese, english).forEach { strings ->
            val failure = strings[R.string.viewmodel_startup_load_failed]
            assertTrue(failure.isNotBlank())
            assertNotEquals(strings[R.string.viewmodel_coroutine_recovered], failure)
            assertNotEquals(strings[R.string.startup_ui_preparing], failure)
        }
    }

    @Test
    fun startupFailureNoticeIsPersistentMustReadWithRetryActionAndFixedTopic() {
        listOf(chinese, english).forEach { strings ->
            val calls = AtomicInteger(0)
            val notice = StartupGatePolicy.startupFailureNotice(
                message = strings[R.string.viewmodel_startup_load_failed],
                retryLabel = strings[R.string.viewmodel_action_retry],
                onRetry = { calls.incrementAndGet() }
            )
            assertEquals(strings[R.string.viewmodel_startup_load_failed], notice.message)
            assertNotEquals(strings[R.string.viewmodel_coroutine_recovered], notice.message)
            assertNotEquals(strings[R.string.startup_ui_preparing], notice.message)
            assertEquals(strings[R.string.viewmodel_action_retry], notice.actionLabel)
            assertTrue(notice.persistent)
            assertTrue(notice.mustRead)
            assertEquals(STARTUP_FAILURE_TOPIC, notice.topic)
            assertEquals("startup-runtime-failure", STARTUP_FAILURE_TOPIC)
            notice.action!!.invoke()
            assertEquals(1, calls.get())

            val custom = StartupGatePolicy.startupFailureNotice(
                message = strings[R.string.viewmodel_startup_load_failed],
                retryLabel = strings[R.string.viewmodel_action_retry],
                onRetry = { calls.incrementAndGet() },
                topic = "custom"
            )
            assertEquals("custom", custom.topic)
        }
    }

    @Test
    fun canRetryStartupOnlyForDeferredFailed() {
        assertFalse(StartupGatePolicy.canRetryStartup(false, StartupRuntimeState.FAILED))
        assertFalse(StartupGatePolicy.canRetryStartup(false, StartupRuntimeState.READY))
        assertFalse(StartupGatePolicy.canRetryStartup(true, StartupRuntimeState.LOADING))
        assertFalse(StartupGatePolicy.canRetryStartup(true, StartupRuntimeState.READY))
        assertTrue(StartupGatePolicy.canRetryStartup(true, StartupRuntimeState.FAILED))
    }
}
