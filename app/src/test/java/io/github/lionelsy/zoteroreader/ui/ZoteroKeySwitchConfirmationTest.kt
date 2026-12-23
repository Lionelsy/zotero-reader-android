package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.domain.ZoteroKeySaveOutcome
import io.github.lionelsy.zoteroreader.ui.settings.zoteroKeySwitchDialogState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * JVM behaviour tests for the account-switch confirmation of a Zotero Key change.
 *
 * [MainViewModel] cannot be built on the plain JVM (see `ClearAllDataFlowTest`), so the rules of
 * the two-step Key change live in [ZoteroKeyChangeController]. These tests drive the real
 * controller and assert what the user sees and what reaches the repository around one answer:
 * a confirmed switch must leave the pending state at once so the dialog's cancel cannot be
 * accepted behind a switch that is about to clear the library; a cancel accepted for a newer
 * question raised while the old switch waits must veto that switch; and a wait that fails or
 * whose generation moved on must clear nothing and must not overwrite a newer state.
 *
 * The follow-up cases pin the decision point between the two waits and the exclusivity that
 * follows it: a confirmed switch first lets every step 1 that is still running answer, so a
 * question raised or a validation that fails while it waits is decided before the PDF transfers
 * are touched; once it has decided to go on, it refuses any step 1 that arrives until its Key is
 * stored, showing its own state instead of asking Zotero. They also pin that a wait or a transfer
 * stop which fails or is cancelled puts the question back only while the form still shows that
 * switch, that a store which fails or throws never puts it back, and that an equal state assigned
 * over the waiting switch cannot keep the question from coming back. They also pin that a
 * validation begun just as another one answers is waited for as well, that a switch cancelled
 * while it waits for a running validation puts the question back, that a validation cancelled
 * while the switch waits for it does not keep the switch waiting, and that a validation asked
 * for after a switch stepped aside, was vetoed, failed or was cancelled is answered as usual.
 *
 * The fake repository mirrors the production one (`ZoteroSyncRepository.saveVerifiedApiKey`)
 * with account "111" (alice) configured: a Key belonging to account "222" (bob) needs consent, a
 * save carrying the consent "111" stores it as a switch that cleared the previous library, and a
 * Key of the configured account itself is saved directly.
 */
class ZoteroKeySwitchConfirmationTest {

    private val strings = ResourceFileAppStrings()

    /** The single timeline every assertion reads: wait, check, reset, save, saved, error, verify. */
    private val events = mutableListOf<String>()

    /**
     * The Key form's state, backed by a [MutableStateFlow] like the ViewModel's: a value equal to
     * the current one does not replace it, which is what lets the controller tell its own state
     * from another one by identity.
     */
    private val keyValidationFlow =
        MutableStateFlow<ZoteroKeyValidationUiState>(ZoteroKeyValidationUiState.Idle)

    private var keyValidationState: ZoteroKeyValidationUiState
        get() = keyValidationFlow.value
        set(value) {
            keyValidationFlow.value = value
        }

    /** Generations the fake repository reports as moved on; tests add the ones they want stale. */
    private val staleEpochs = mutableSetOf<Long>()

    private var verifyResult: Result<ZoteroKeyInfo> = Result.success(keyInfo("222", "bob"))

    /** When set, [saveVerifiedApiKey] parks on it after recording the attempt. */
    private var saveGate: CompletableDeferred<Unit>? = null

    /** When set, it is completed the moment [saveVerifiedApiKey] is entered, before it parks. */
    private var saveEntered: CompletableDeferred<Unit>? = null

    /** When set, [verifyApiKey] parks on it after recording the attempt. */
    private var verifyGate: CompletableDeferred<Unit>? = null

    /** When set, a step 1 save (no consent) parks on it after recording the attempt. */
    private var questionSaveGate: CompletableDeferred<Unit>? = null

    /** When set, it is completed the moment a step 1 save is entered, before it parks. */
    private var questionSaveEntered: CompletableDeferred<Unit>? = null

    /** When set, the confirmed switch's save parks on it after recording the attempt. */
    private var switchSaveGate: CompletableDeferred<Unit>? = null

    /** When set, it is completed the moment the confirmed switch's save is entered, before it parks. */
    private var switchSaveEntered: CompletableDeferred<Unit>? = null

    /** When set, the confirmed switch's save fails with it. */
    private var switchSaveFailure: Throwable? = null

    /** When set, the confirmed switch's save throws it, the way a cancelled save does. */
    private var switchSaveThrow: Throwable? = null

    /** When set, the confirmed switch's save returns it as a normal outcome, not a failure. */
    private var switchSaveOutcome: ZoteroKeySaveOutcome? = null

    private val saveBehavior: (ZoteroKeyInfo, String?) -> ZoteroKeySaveOutcome = { info, consent ->
        when {
            // The configured account is "111"/alice: its own Key is stored without a question.
            info.userId == "111" -> ZoteroKeySaveOutcome.Saved(info, switchedAccount = false)
            // Another account's Key needs consent that names the configured account.
            consent == null -> ZoteroKeySaveOutcome.ConfirmationRequired(
                currentUserId = "111",
                currentUsername = "alice"
            )
            // The consent names the account the dialog showed, so the switch is carried out.
            else -> ZoteroKeySaveOutcome.Saved(info, switchedAccount = true)
        }
    }

    private fun keyInfo(
        userId: String,
        username: String,
        key: String = "KEY_$userId"
    ) = ZoteroKeyInfo(
        userId = userId,
        username = username,
        key = key,
        canReadLibrary = true
    )

    /** Every stored Key attempt recorded on the timeline, in order. */
    private fun saves(): List<String> = events.filter { it.startsWith("save:") }

    private fun newController() = ZoteroKeyChangeController(
        state = { keyValidationState },
        setState = { keyValidationState = it },
        verifyApiKey = { key ->
            events += "verify:$key"
            verifyGate?.await()
            verifyResult
        },
        saveVerifiedApiKey = { info, consent ->
            events += "save:${info.userId}:$consent"
            saveEntered?.complete(Unit)
            saveGate?.await()
            if (consent == null) {
                questionSaveEntered?.complete(Unit)
                questionSaveGate?.await()
                Result.success(saveBehavior(info, consent))
            } else {
                switchSaveEntered?.complete(Unit)
                switchSaveGate?.await()
                switchSaveThrow?.let { throw it }
                val failure = switchSaveFailure
                if (failure != null) {
                    Result.failure(failure)
                } else {
                    Result.success(switchSaveOutcome ?: saveBehavior(info, consent))
                }
            }
        },
        resetSelectionAndReaderSession = { events += "reset" },
        isStaleEpoch = { epoch ->
            events += "check:$epoch"
            epoch in staleEpochs
        },
        strings = strings,
        onSaved = { info, switchedAccount ->
            events += "saved:${info.userId}:$switchedAccount"
            keyValidationState = ZoteroKeyValidationUiState.Success(
                userId = info.userId,
                username = info.username,
                canReadLibrary = info.canReadLibrary,
                canReadNotes = info.canReadNotes,
                hasWriteAccess = info.hasWriteAccess,
                readOnlyVerified = info.readOnlyVerified
            )
        },
        onError = { error ->
            events += "error:${error.message}"
            keyValidationState = ZoteroKeyValidationUiState.Error(error.message ?: "error")
        }
    )

    // The one place where the unfixed and the fixed controller differ. Before the fix the caller
    // checked for a pending question, waited, and then handed over what it had captured; after it
    // the controller waits itself and reads the pending state at its own door.
    private suspend fun ZoteroKeyChangeController.answerThenWait(wait: suspend () -> Long) =
        confirmSwitch(waitForWriters = wait, stopTransfers = {})

    private suspend fun ZoteroKeyChangeController.answerThenWait(
        wait: suspend () -> Long,
        stopTransfers: suspend () -> Unit
    ) = confirmSwitch(waitForWriters = wait, stopTransfers = stopTransfers)

    /**
     * Raises the pending question for bob's Key through the real step 1, so any question counter
     * the controller keeps is advanced by the production path rather than by a hand-written state
     * assignment. The timeline is cleared so assertions only see what the answer does.
     */
    private suspend fun ZoteroKeyChangeController.raiseBobQuestion(): ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation {
        verifyAndSave("KEY_BOB", startedEpoch = 0L)
        val pending = keyValidationState
            as? ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
            ?: error("step 1 must leave bob's Key awaiting consent; got $keyValidationState")
        events.clear()
        return pending
    }

    private class AnswerRun {
        lateinit var job: Job
        var caught: Throwable? = null
    }

    /**
     * Starts one answer the way the ViewModel's key-save writer does: undispatched, so it enters
     * the controller and parks on the wait's gate before this returns. A failure is captured here
     * instead of failing the coroutine, so a failing implementation shows up in an assertion
     * instead of cancelling the test scope before the assertions run.
     */
    private fun CoroutineScope.startAnswer(
        controller: ZoteroKeyChangeController,
        wait: suspend () -> Long
    ): AnswerRun {
        val run = AnswerRun()
        run.job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                controller.answerThenWait(wait)
            } catch (t: Throwable) {
                run.caught = t
            }
        }
        return run
    }

    /**
     * Starts one answer whose transfer stop is arranged by the caller, for the cases where the
     * second wait must park, fail or be cancelled. Undispatched and capturing a failure like the
     * two-argument [startAnswer], so a failing implementation shows up in an assertion instead of
     * cancelling the test scope before the assertions run.
     */
    private fun CoroutineScope.startAnswer(
        controller: ZoteroKeyChangeController,
        wait: suspend () -> Long,
        stopTransfers: suspend () -> Unit
    ): AnswerRun {
        val run = AnswerRun()
        run.job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                controller.answerThenWait(wait, stopTransfers)
            } catch (t: Throwable) {
                run.caught = t
            }
        }
        return run
    }

    private class ValidationRun {
        lateinit var job: Job
        var caught: Throwable? = null
    }

    /**
     * Starts one step 1 the way the ViewModel's key-validation writer does: undispatched, so it
     * enters the controller and parks on its gate before this returns.
     */
    private fun CoroutineScope.startValidation(
        controller: ZoteroKeyChangeController,
        key: String
    ): ValidationRun {
        val run = ValidationRun()
        run.job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                controller.verifyAndSave(key, startedEpoch = 0L)
            } catch (t: Throwable) {
                run.caught = t
            }
        }
        return run
    }

    /**
     * Runs one more step 1 with carol's Key and asserts it is answered as usual after what [after]
     * names: it reaches Zotero, saves nothing but its own question and raises carol's question. A
     * switch that ended, stepped aside, failed or was cancelled must leave the door open.
     */
    private suspend fun assertAValidationRunsAsUsualAfter(
        controller: ZoteroKeyChangeController,
        after: String
    ) {
        verifyResult = Result.success(keyInfo("333", "carol"))
        controller.verifyAndSave("KEY_CAROL", startedEpoch = 0L)
        val state = keyValidationState
        assertTrue(
            "a validation asked for $after must run as usual and raise carol's question; " +
                "state=$state, timeline=$events",
            state is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
        )
        assertEquals(
            "the question raised by a validation asked for $after must be carol's; state=$state",
            "333",
            (state as ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation).keyInfo.userId
        )
        assertEquals(
            "a validation asked for $after must be the only save on the timeline; timeline=$events",
            listOf("save:333:null"),
            saves()
        )
    }

    /** A wait that records its entry, parks on [gate], then reports [epoch] as its generation. */
    private fun gatedWait(
        gate: CompletableDeferred<Unit>,
        epoch: Long = 0L
    ): suspend () -> Long = {
        events += "wait"
        gate.await()
        epoch
    }

    /** A wait that records its entry, parks on [gate], then fails with [boom]. */
    private fun gatedFailure(
        gate: CompletableDeferred<Unit>,
        boom: Throwable
    ): suspend () -> Long = {
        events += "wait"
        gate.await()
        throw boom
    }

    // -------------------------------------------------------------------------------------
    // Cases that fail on the unfixed controller
    // -------------------------------------------------------------------------------------

    @Test
    fun aSwitchCancelledWhileTheWriterWaitsIsRefusedAndStillCompletes() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val gate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(gate))
        try {
            val cancelled = controller.cancelSwitch()
            gate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertFalse(
                "after the user confirmed, the dialog's cancel must be refused: an accepted " +
                    "cancel would tell the user nothing changed and then clear the library " +
                    "anyway; accepted=$cancelled",
                cancelled
            )
            assertEquals(
                "the confirmed switch must still store the Key exactly once with the account " +
                    "the dialog showed as consent; timeline=$events",
                listOf("save:222:111"),
                saves()
            )
            assertTrue(
                "the confirmed switch must still report the account switch to onSaved; " +
                    "timeline=$events",
                "saved:222:true" in events
            )
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun aConfirmedSwitchLeavesThePendingStateWhileItWaits() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val gate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(gate))
        try {
            val atGate = keyValidationState
            assertTrue(
                "confirming must leave the pending state before waiting, so the dialog's " +
                    "cancel button is gone for good; state was $atGate",
                atGate is ZoteroKeyValidationUiState.Validating
            )
            assertEquals(
                "the waiting switch must say that the account is being switched",
                strings[R.string.viewmodel_zotero_key_switching_account],
                (atGate as ZoteroKeyValidationUiState.Validating).label
            )
            val dialog = zoteroKeySwitchDialogState(atGate, busy = false, strings = strings)
            assertNull(
                "the confirmation dialog must read as closed while the switch waits; " +
                    "dialog=$dialog",
                dialog
            )
            val cancelled = controller.cancelSwitch()
            assertFalse(
                "no cancel entry may be accepted while the confirmed switch waits; " +
                    "state=$keyValidationState",
                cancelled
            )
            assertSame(
                "a refused cancel must leave the state object the switch wrote untouched; " +
                    "state=$keyValidationState",
                atGate,
                keyValidationState
            )
            gate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertEquals(
                "the wait reports the generation, the check runs before the clear, then the " +
                    "store saves with the captured consent and reports once; timeline=$events",
                listOf(
                    "wait",
                    "check:0",
                    "reset",
                    "save:222:111",
                    "check:0",
                    "check:0",
                    "saved:222:true"
                ),
                events
            )
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun aCancelAcceptedForAQuestionRaisedWhileASwitchWaitsVetoesThatSwitch() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val gate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(gate))
        try {
            // Closing Settings while the switch waits leaves the Key form editable again.
            keyValidationState = ZoteroKeyValidationUiState.Idle
            // Reopening it and validating the same Key raises a fresh question via real step 1.
            controller.verifyAndSave("KEY_BOB", startedEpoch = 0L)
            assertTrue(
                "the newer question must be pending so its cancel is meaningful; " +
                    "state=$keyValidationState",
                controller.cancelSwitch()
            )
            events.clear()
            gate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertFalse(
                "a cancel accepted for the newer question must veto the older switch before " +
                    "any library pointer is reset; timeline=$events",
                events.contains("reset")
            )
            assertEquals(
                "a vetoed switch must store nothing; timeline=$events",
                emptyList<String>(),
                saves()
            )
            assertEquals(
                "the state must stay the Idle the newer question's cancel produced; " +
                    "state=$keyValidationState",
                ZoteroKeyValidationUiState.Idle,
                keyValidationState
            )
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun aQuestionRaisedWhileASwitchWaitsIsLeftToTheUserAndTheOldConsentIsNotSpent() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val gate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(gate))
        try {
            keyValidationState = ZoteroKeyValidationUiState.Idle
            controller.verifyAndSave("KEY_BOB", startedEpoch = 0L)
            val newerQuestion = keyValidationState
                as? ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
                ?: error("step 1 must raise a new question; got $keyValidationState")
            events.clear()
            gate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertFalse(
                "a newer question still on screen must keep the older switch from resetting " +
                    "library pointers; timeline=$events",
                events.contains("reset")
            )
            assertEquals(
                "a newer question still on screen must keep the older switch from storing the " +
                    "Key; timeline=$events",
                emptyList<String>(),
                saves()
            )
            assertSame(
                "the newer question must stay on screen as the same instance; " +
                    "state=$keyValidationState",
                newerQuestion,
                keyValidationState
            )
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun aSecondAnswerWhileASwitchIsWaitingStartsNothing() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val gate = CompletableDeferred<Unit>()
        val first = startAnswer(controller, gatedWait(gate))
        val second = startAnswer(controller, gatedWait(gate))
        try {
            gate.complete(Unit)
            withTimeout(5_000L) { first.job.join() }
            withTimeout(5_000L) { second.job.join() }
            assertEquals(
                "a second answer arriving while the first switch waits must not start a second " +
                    "wait; waits=${events.count { it == "wait" }}, timeline=$events",
                1,
                events.count { it == "wait" }
            )
            assertEquals(
                "the repository must be asked to store the Key exactly once; timeline=$events",
                listOf("save:222:111"),
                saves()
            )
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun aStaleGenerationIsCaughtBeforeAnythingIsCleared() = runBlocking {
        val controller = newController()
        val pending = controller.raiseBobQuestion()
        staleEpochs += 7L
        val gate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(gate, epoch = 7L))
        try {
            gate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertFalse(
                "a generation that moved on while the switch waited must stop it before any " +
                    "library pointer is reset; timeline=$events",
                events.contains("reset")
            )
            assertEquals(
                "a stale switch must store nothing; timeline=$events",
                emptyList<String>(),
                saves()
            )
            assertSame(
                "the question must be put back for the user to answer or cancel; " +
                    "state=$keyValidationState",
                pending,
                keyValidationState
            )
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun theGenerationTheWaitReturnsIsTheOneCheckedBeforeClearingAndPassedToTheStore() =
        runBlocking {
            val controller = newController()
            controller.raiseBobQuestion()
            val gate = CompletableDeferred<Unit>()
            val answer = startAnswer(controller, gatedWait(gate, epoch = 7L))
            try {
                gate.complete(Unit)
                withTimeout(5_000L) { answer.job.join() }
                assertTrue(
                    "the generation check must happen before the library pointers are reset; " +
                        "timeline=$events",
                    events.indexOf("check:7") in 0 until events.indexOf("reset")
                )
                assertEquals(
                    "the generation the wait captured must be the only one checked, once before " +
                        "clearing and twice after the save; timeline=$events",
                    listOf("check:7", "check:7", "check:7"),
                    events.filter { it.startsWith("check:") }
                )
            } finally {
                gate.complete(Unit)
            }
        }

    @Test
    fun aStaleGenerationAfterTheSettingsWereClosedDoesNotBringTheDialogBack() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        staleEpochs += 7L
        val gate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(gate, epoch = 7L))
        try {
            keyValidationState = ZoteroKeyValidationUiState.Idle
            gate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertFalse(
                "a stale switch must not reset library pointers; timeline=$events",
                events.contains("reset")
            )
            assertEquals(
                "a stale switch must store nothing; timeline=$events",
                emptyList<String>(),
                saves()
            )
            assertEquals(
                "a dialog closed while the switch waited must stay closed when the generation " +
                    "check fails; state=$keyValidationState",
                ZoteroKeyValidationUiState.Idle,
                keyValidationState
            )
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun aNewQuestionShowingWhenTheGenerationMovedOnIsNotOverwritten() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        staleEpochs += 7L
        val gate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(gate, epoch = 7L))
        try {
            keyValidationState = ZoteroKeyValidationUiState.Idle
            controller.verifyAndSave("KEY_BOB", startedEpoch = 0L)
            val newerQuestion = keyValidationState
                as? ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
                ?: error("step 1 must raise a new question; got $keyValidationState")
            events.clear()
            gate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertFalse(
                "a switch whose generation moved on must not reset library pointers; " +
                    "timeline=$events",
                events.contains("reset")
            )
            assertEquals(
                "a switch whose generation moved on must store nothing; timeline=$events",
                emptyList<String>(),
                saves()
            )
            assertSame(
                "the newer question must not be overwritten by the stale switch; " +
                    "state=$keyValidationState",
                newerQuestion,
                keyValidationState
            )
        } finally {
            gate.complete(Unit)
        }
    }

    // -------------------------------------------------------------------------------------
    // Cases that already hold on the unfixed controller and must keep holding after the fix
    // -------------------------------------------------------------------------------------

    @Test
    fun nothingIsPendingWhenTheAnswerArrives() = runBlocking {
        val controller = newController()
        assertEquals(ZoteroKeyValidationUiState.Idle, keyValidationState)

        controller.answerThenWait {
            events += "wait"
            0L
        }

        assertEquals(
            "an answer with no pending question must not start a wait; timeline=$events",
            0,
            events.count { it == "wait" }
        )
        assertEquals(
            "an answer with no pending question must have no effect at all; timeline=$events",
            emptyList<String>(),
            events
        )
        assertEquals(
            "an answer with no pending question must leave the state alone; " +
                "state=$keyValidationState",
            ZoteroKeyValidationUiState.Idle,
            keyValidationState
        )
    }

    @Test
    fun aSwitchWhoseWaitingFailsPutsTheQuestionBackAndClearsNothing() = runBlocking {
        val controller = newController()
        val pending = controller.raiseBobQuestion()
        val boom = IOException("writers did not stop")
        val wait: suspend () -> Long = {
            events += "wait"
            throw boom
        }
        val answer = startAnswer(controller, wait)
        withTimeout(5_000L) { answer.job.join() }

        assertSame(
            "the wait's own failure must reach the caller unchanged; caught=${answer.caught}",
            boom,
            answer.caught
        )
        assertTrue(
            "a failed wait must not be reported as a Key validation error; timeline=$events",
            events.none { it.startsWith("error:") }
        )
        assertSame(
            "the question must be put back for the user to answer or cancel; " +
                "state=$keyValidationState",
            pending,
            keyValidationState
        )
        assertFalse(
            "a failed wait must not reset any library pointer; timeline=$events",
            events.contains("reset")
        )
        assertEquals(
            "a failed wait must not store the Key; timeline=$events",
            emptyList<String>(),
            saves()
        )
        assertTrue(
            "the question put back after a failed wait must be cancellable again; " +
                "state=$keyValidationState",
            controller.cancelSwitch()
        )
    }

    @Test
    fun aSwitchCancelledWhileItWaitsLeavesTheLibraryIntact() = runBlocking {
        val controller = newController()
        val pending = controller.raiseBobQuestion()
        val gate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(gate))
        try {
            answer.job.cancel()
            withTimeout(5_000L) { answer.job.join() }
            assertSame(
                "cancelling the waiting writer must put the question back; " +
                    "state=$keyValidationState",
                pending,
                keyValidationState
            )
            assertFalse(
                "a cancelled wait must not reset library pointers; timeline=$events",
                events.contains("reset")
            )
            assertEquals(
                "a cancelled wait must not store the Key; timeline=$events",
                emptyList<String>(),
                saves()
            )
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun aConfirmedSwitchSurvivesTheSettingsBeingClosedWhileItWaits() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val gate = CompletableDeferred<Unit>()
        val storeGate = CompletableDeferred<Unit>()
        saveGate = storeGate
        val entered = CompletableDeferred<Unit>()
        saveEntered = entered
        val answer = startAnswer(controller, gatedWait(gate))
        try {
            // Closing Settings overwrites the state with Idle while the switch still waits.
            keyValidationState = ZoteroKeyValidationUiState.Idle
            gate.complete(Unit)
            // The repository parks on its own gate, so the state the commit shows can be read.
            withTimeout(5_000L) { entered.await() }
            val whileStoring = keyValidationState
            assertTrue(
                "the commit must say again that the account is being switched, even though " +
                    "Settings closed over the wait; state was $whileStoring",
                whileStoring is ZoteroKeyValidationUiState.Validating
            )
            assertEquals(
                "the committing switch must show the switching text, not a stale idle form",
                strings[R.string.viewmodel_zotero_key_switching_account],
                (whileStoring as ZoteroKeyValidationUiState.Validating).label
            )
            assertFalse(
                "no cancel entry may be accepted once the confirmed switch commits; " +
                    "state=$keyValidationState",
                controller.cancelSwitch()
            )
            storeGate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertEquals(
                "closing Settings is not a withdrawal: the confirmed switch must store once; " +
                    "timeline=$events",
                listOf("save:222:111"),
                saves()
            )
            assertEquals(
                "the consent must still name the account the dialog showed",
                "111",
                saves().single().substringAfterLast(':')
            )
        } finally {
            gate.complete(Unit)
            storeGate.complete(Unit)
        }
    }

    @Test
    fun aCancelDuringTheStoringDoesNotUndoTheSwitch() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val storeGate = CompletableDeferred<Unit>()
        saveGate = storeGate
        val answer = startAnswer(controller) {
            events += "wait"
            0L
        }
        try {
            val atStore = keyValidationState
            assertTrue(
                "while the repository stores, the form must still say the account is being " +
                    "switched; state was $atStore",
                atStore is ZoteroKeyValidationUiState.Validating
            )
            assertEquals(
                "the storing switch must keep saying the account is being switched",
                strings[R.string.viewmodel_zotero_key_switching_account],
                (atStore as ZoteroKeyValidationUiState.Validating).label
            )
            val cancelled = controller.cancelSwitch()
            assertFalse(
                "a cancel during the store must be refused; state=$keyValidationState",
                cancelled
            )
            assertSame(
                "a refused cancel must leave the state object the switch wrote untouched; " +
                    "state=$keyValidationState",
                atStore,
                keyValidationState
            )
            storeGate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertEquals(
                "the store must happen exactly once; timeline=$events",
                listOf("save:222:111"),
                saves()
            )
            assertTrue(
                "the switch must report its success to onSaved; timeline=$events",
                "saved:222:true" in events
            )
        } finally {
            storeGate.complete(Unit)
        }
    }

    @Test
    fun aFailedWaitAfterTheSettingsWereClosedDoesNotBringTheDialogBack() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val boom = IOException("writers did not stop")
        val gate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedFailure(gate, boom))
        try {
            keyValidationState = ZoteroKeyValidationUiState.Idle
            gate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertSame(
                "the wait's own failure must reach the caller unchanged; caught=${answer.caught}",
                boom,
                answer.caught
            )
            assertEquals(
                "a dialog closed while the switch waited must stay closed when the wait fails; " +
                    "state=$keyValidationState",
                ZoteroKeyValidationUiState.Idle,
                keyValidationState
            )
            assertFalse(
                "a failed wait must not reset library pointers; timeline=$events",
                events.contains("reset")
            )
            assertEquals(
                "a failed wait must not store the Key; timeline=$events",
                emptyList<String>(),
                saves()
            )
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun aNewQuestionShowingWhenTheWaitFailsIsNotOverwrittenByTheOldQuestion() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val boom = IOException("writers did not stop")
        val gate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedFailure(gate, boom))
        try {
            keyValidationState = ZoteroKeyValidationUiState.Idle
            controller.verifyAndSave("KEY_BOB", startedEpoch = 0L)
            val newerQuestion = keyValidationState
                as? ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
                ?: error("step 1 must raise a new question; got $keyValidationState")
            events.clear()
            gate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertSame(
                "the wait's own failure must reach the caller unchanged; caught=${answer.caught}",
                boom,
                answer.caught
            )
            assertSame(
                "a failing wait must not overwrite the newer question; state=$keyValidationState",
                newerQuestion,
                keyValidationState
            )
            assertFalse(
                "a failing wait must not reset library pointers; timeline=$events",
                events.contains("reset")
            )
            assertEquals(
                "a failing wait must not store the Key; timeline=$events",
                emptyList<String>(),
                saves()
            )
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun aVerificationThatRaisesNoQuestionDoesNotVetoAConfirmedSwitch() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val gate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(gate))
        try {
            keyValidationState = ZoteroKeyValidationUiState.Idle
            // Step 1 for a Key of the already configured account saves directly and raises no
            // question; only a new question on screen may veto the switch that is waiting.
            verifyResult = Result.success(keyInfo("111", "alice"))
            controller.verifyAndSave("KEY_ALICE", startedEpoch = 0L)
            assertTrue(
                "the same-account step 1 must save directly without raising a question; " +
                    "timeline=$events, state=$keyValidationState",
                "saved:111:false" in events
            )
            assertFalse(
                "the direct save must leave no question on screen; state=$keyValidationState",
                keyValidationState is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
            )
            events.clear()
            gate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            val storedForBob = saves().filter { it.startsWith("save:222:") }
            assertEquals(
                "a verification that raised no question must not veto the confirmed switch; " +
                    "timeline=$events",
                listOf("save:222:111"),
                storedForBob
            )
            assertEquals(
                "the consent must still name the account the dialog showed",
                "111",
                storedForBob.single().substringAfterLast(':')
            )
        } finally {
            gate.complete(Unit)
        }
    }

    // -------------------------------------------------------------------------------------
    // Cases for the follow-up: the decision point between the two waits, and the form owned
    // by a switch that has passed it
    // -------------------------------------------------------------------------------------

    @Test
    fun aValidationStillSavingWhenTheWritersHaveStoppedAnswersFirstAndVetoesTheSwitch() =
        runBlocking {
            val controller = newController()
            controller.raiseBobQuestion()
            val questionGate = CompletableDeferred<Unit>()
            val waitGate = CompletableDeferred<Unit>()
            questionSaveGate = questionGate
            val answer = startAnswer(controller, gatedWait(waitGate)) {
                events += "stop-transfers"
            }
            try {
                keyValidationState = ZoteroKeyValidationUiState.Idle
                verifyResult = Result.success(keyInfo("333", "carol"))
                val validation = startValidation(controller, "KEY_CAROL")
                waitGate.complete(Unit)
                assertTrue(
                    "the switch must wait for a step 1 that is still saving, so the writer must " +
                        "still be running once the other writers have stopped; timeline=$events",
                    answer.job.isActive
                )
                assertEquals(
                    "the only save so far must be the running validation's step 1 attempt; " +
                        "timeline=$events",
                    listOf("save:333:null"),
                    saves()
                )
                assertFalse(
                    "the PDF transfers must not be stopped while a step 1 is still answering; " +
                        "timeline=$events",
                    events.contains("stop-transfers")
                )
                questionGate.complete(Unit)
                withTimeout(5_000L) { validation.job.join() }
                withTimeout(5_000L) { answer.job.join() }
                assertNull(
                    "the validation must answer normally; caught=${validation.caught}",
                    validation.caught
                )
                assertNull(
                    "the switch must step aside normally; caught=${answer.caught}",
                    answer.caught
                )
                assertEquals(
                    "the validation's question must veto the switch before it stores anything; " +
                        "timeline=$events",
                    listOf("save:333:null"),
                    saves()
                )
                assertFalse(
                    "a vetoed switch must not reset library pointers; timeline=$events",
                    events.contains("reset")
                )
                assertFalse(
                    "a vetoed switch must not stop the PDF transfers; timeline=$events",
                    events.contains("stop-transfers")
                )
                val state = keyValidationState
                assertTrue(
                    "the validation's question for carol must stay on screen; state=$state",
                    state is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
                )
                assertEquals(
                    "the question on screen must be the validation's one for carol, not bob's; " +
                        "state=$state",
                    "333",
                    (state as ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation)
                        .keyInfo.userId
                )
                assertTrue(
                    "the validation's question must be cancellable; state=$keyValidationState",
                    controller.cancelSwitch()
                )
            } finally {
                waitGate.complete(Unit)
                questionGate.complete(Unit)
            }
        }

    @Test
    fun aValidationStillCheckingWhenTheWritersHaveStoppedAnswersFirstAndVetoesTheSwitch() =
        runBlocking {
            val controller = newController()
            controller.raiseBobQuestion()
            val verifyCheck = CompletableDeferred<Unit>()
            verifyGate = verifyCheck
            verifyResult = Result.success(keyInfo("333", "carol"))
            val waitGate = CompletableDeferred<Unit>()
            val answer = startAnswer(controller, gatedWait(waitGate)) {
                events += "stop-transfers"
            }
            try {
                keyValidationState = ZoteroKeyValidationUiState.Idle
                val validation = startValidation(controller, "KEY_CAROL")
                waitGate.complete(Unit)
                assertEquals(
                    "the switch must wait for a step 1 that is still checking, so nothing may " +
                        "be saved once the other writers have stopped; timeline=$events",
                    emptyList<String>(),
                    saves()
                )
                assertTrue(
                    "the switch must still be waiting for the validation, not finished; " +
                        "timeline=$events",
                    answer.job.isActive
                )
                verifyCheck.complete(Unit)
                withTimeout(5_000L) { validation.job.join() }
                withTimeout(5_000L) { answer.job.join() }
                assertNull(
                    "the validation must answer normally; caught=${validation.caught}",
                    validation.caught
                )
                assertNull(
                    "the switch must step aside normally; caught=${answer.caught}",
                    answer.caught
                )
                assertEquals(
                    "the validation's question must veto the switch before it stores anything; " +
                        "timeline=$events",
                    listOf("save:333:null"),
                    saves()
                )
                assertFalse(
                    "a vetoed switch must not reset library pointers; timeline=$events",
                    events.contains("reset")
                )
                assertFalse(
                    "a vetoed switch must not stop the PDF transfers; timeline=$events",
                    events.contains("stop-transfers")
                )
                val state = keyValidationState
                assertTrue(
                    "the validation's question for carol must stay on screen; state=$state",
                    state is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
                )
                assertEquals(
                    "the question on screen must be the validation's one for carol, not bob's; " +
                        "state=$state",
                    "333",
                    (state as ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation)
                        .keyInfo.userId
                )
                assertTrue(
                    "the validation's question must be cancellable; state=$keyValidationState",
                    controller.cancelSwitch()
                )
            } finally {
                waitGate.complete(Unit)
                verifyCheck.complete(Unit)
            }
        }

    @Test
    fun aFailedValidationBegunWhileASwitchWaitsIsShownAndTheSwitchStillGoesOn() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val verifyCheck = CompletableDeferred<Unit>()
        val waitGate = CompletableDeferred<Unit>()
        verifyGate = verifyCheck
        verifyResult = Result.failure(IOException("carol rejected"))
        val answer = startAnswer(controller, gatedWait(waitGate)) {
            events += "stop-transfers"
        }
        try {
            keyValidationState = ZoteroKeyValidationUiState.Idle
            val validation = startValidation(controller, "KEY_CAROL")
            waitGate.complete(Unit)
            verifyCheck.complete(Unit)
            withTimeout(5_000L) { validation.job.join() }
            // The switch is queued ahead of this coroutine when the validation leaves, so it has
            // stored its Key by the time join returns; only the order on the timeline is left.
            withTimeout(5_000L) { answer.job.join() }
            assertNull(
                "the validation must answer normally; caught=${validation.caught}",
                validation.caught
            )
            assertNull(
                "the switch must still go on after the failed validation; caught=${answer.caught}",
                answer.caught
            )
            assertEquals(
                "the failed validation must be reported, and nothing else; timeline=$events",
                listOf("error:carol rejected"),
                events.filter { it.startsWith("error:") }
            )
            assertTrue(
                "the failed validation must answer before the switch stores its Key; " +
                    "timeline=$events",
                events.indexOf("error:carol rejected") < events.indexOf("save:222:111")
            )
            assertEquals(
                "the switch must still store the Key exactly once after the failed validation; " +
                    "timeline=$events",
                listOf("save:222:111"),
                saves()
            )
            assertTrue(
                "the switch must still report its success to onSaved; timeline=$events",
                "saved:222:true" in events
            )
            assertTrue(
                "the switch must still stop the PDF transfers once it goes on; timeline=$events",
                events.contains("stop-transfers")
            )
            val state = keyValidationState
            assertTrue(
                "the switch's own success must replace the validation's error; state=$state",
                state is ZoteroKeyValidationUiState.Success
            )
            assertEquals(
                "the success on screen must be the switched account bob's; state=$state",
                "222",
                (state as ZoteroKeyValidationUiState.Success).userId
            )
        } finally {
            waitGate.complete(Unit)
            verifyCheck.complete(Unit)
        }
    }

    @Test
    fun aValidationAskedForWhileTheSwitchStopsTheTransfersIsRefused() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val stopGate = CompletableDeferred<Unit>()
        verifyResult = Result.success(keyInfo("333", "carol"))
        val answer = startAnswer(controller, wait = { events += "wait"; 0L }) {
            events += "stop-transfers"
            stopGate.await()
        }
        try {
            controller.verifyAndSave("KEY_CAROL", startedEpoch = 0L)
            assertFalse(
                "a validation arriving while the confirmed switch stops the transfers must be " +
                    "refused without asking Zotero: expected no verify: entry; timeline=$events",
                events.any { it.startsWith("verify:") }
            )
            assertEquals(
                "a refused validation must not store anything; timeline=$events",
                emptyList<String>(),
                saves()
            )
            val state = keyValidationState
            assertTrue(
                "the form must keep showing the switch while it stops the transfers; " +
                    "state=$state",
                state is ZoteroKeyValidationUiState.Validating
            )
            assertEquals(
                "the refused validation must leave the switch's own label on the button; " +
                    "state=$state",
                strings[R.string.viewmodel_zotero_key_switching_account],
                (state as ZoteroKeyValidationUiState.Validating).label
            )
            assertTrue(
                "the state must say that this is an account switch while it stops " +
                    "the transfers; state=$state",
                (state as ZoteroKeyValidationUiState.Validating).accountSwitch
            )
            assertFalse(
                "no cancel must be accepted while the confirmed switch stops the transfers; " +
                    "state=$keyValidationState",
                controller.cancelSwitch()
            )
            stopGate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertNull(
                "the switch must go on normally after the refused validation; " +
                    "caught=${answer.caught}",
                answer.caught
            )
            assertEquals(
                "the switch must still store the Key exactly once; timeline=$events",
                listOf("save:222:111"),
                saves()
            )
            val done = keyValidationState
            assertTrue(
                "the switch must still report its success; state=$done",
                done is ZoteroKeyValidationUiState.Success
            )
            assertEquals(
                "the success on screen must be the switched account bob's; state=$done",
                "222",
                (done as ZoteroKeyValidationUiState.Success).userId
            )
        } finally {
            stopGate.complete(Unit)
        }
    }

    @Test
    fun aValidationAskedForWhileTheSwitchStoresItsKeyIsRefused() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val storeGate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        switchSaveGate = storeGate
        switchSaveEntered = entered
        verifyResult = Result.success(keyInfo("333", "carol"))
        val answer = startAnswer(controller) {
            events += "wait"
            0L
        }
        try {
            withTimeout(5_000L) { entered.await() }
            keyValidationState = ZoteroKeyValidationUiState.Idle
            controller.verifyAndSave("KEY_CAROL", startedEpoch = 0L)
            assertFalse(
                "a validation arriving while the confirmed switch stores its Key must be " +
                    "refused without asking Zotero: expected no verify: entry; timeline=$events",
                events.any { it.startsWith("verify:") }
            )
            assertEquals(
                "only the switch's own store may have been attempted; timeline=$events",
                listOf("save:222:111"),
                saves()
            )
            val state = keyValidationState
            assertTrue(
                "the form must keep showing the switch while it stores its Key; state=$state",
                state is ZoteroKeyValidationUiState.Validating
            )
            assertEquals(
                "the refused validation must leave the switch's own label on the button; " +
                    "state=$state",
                strings[R.string.viewmodel_zotero_key_switching_account],
                (state as ZoteroKeyValidationUiState.Validating).label
            )
            assertTrue(
                "the state must say that this is an account switch while it stores " +
                    "its Key; state=$state",
                (state as ZoteroKeyValidationUiState.Validating).accountSwitch
            )
            assertFalse(
                "no cancel must be accepted while the confirmed switch stores its Key; " +
                    "state=$keyValidationState",
                controller.cancelSwitch()
            )
            storeGate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertNull(
                "the switch must finish normally after the refused validation; " +
                    "caught=${answer.caught}",
                answer.caught
            )
            val done = keyValidationState
            assertTrue(
                "the switch must still report its success; state=$done",
                done is ZoteroKeyValidationUiState.Success
            )
            assertEquals(
                "the success on screen must be the switched account bob's; state=$done",
                "222",
                (done as ZoteroKeyValidationUiState.Success).userId
            )
        } finally {
            storeGate.complete(Unit)
        }
    }

    @Test
    fun aQuestionRaisedWhileTheWritersStopVetoesTheSwitchBeforeTheTransfersAreStopped() =
        runBlocking {
            val controller = newController()
            controller.raiseBobQuestion()
            val waitGate = CompletableDeferred<Unit>()
            val answer = startAnswer(controller, gatedWait(waitGate)) {
                events += "stop-transfers"
            }
            try {
                keyValidationState = ZoteroKeyValidationUiState.Idle
                controller.verifyAndSave("KEY_BOB", startedEpoch = 0L)
                val newer = keyValidationState
                events.clear()
                waitGate.complete(Unit)
                withTimeout(5_000L) { answer.job.join() }
                assertNull(
                    "the switch must step aside normally; caught=${answer.caught}",
                    answer.caught
                )
                assertFalse(
                    "a question raised while the other writers stop must veto the switch before " +
                        "the PDF transfers are stopped; timeline=$events",
                    events.contains("stop-transfers")
                )
                assertFalse(
                    "a vetoed switch must not reset library pointers; timeline=$events",
                    events.contains("reset")
                )
                assertEquals(
                    "a vetoed switch must store nothing; timeline=$events",
                    emptyList<String>(),
                    saves()
                )
                assertSame(
                    "the newer question must stay on screen as the same instance; " +
                        "state=$keyValidationState",
                    newer,
                    keyValidationState
                )
                assertTrue(
                    "the newer question must be cancellable; state=$keyValidationState",
                    controller.cancelSwitch()
                )
                assertAValidationRunsAsUsualAfter(
                    controller,
                    "a switch that stepped aside for a newer question"
                )
            } finally {
                waitGate.complete(Unit)
            }
        }

    @Test
    fun aStaleGenerationVetoesTheSwitchBeforeTheTransfersAreStopped() = runBlocking {
        val controller = newController()
        val pending = controller.raiseBobQuestion()
        staleEpochs += 7L
        val waitGate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(waitGate, epoch = 7L)) {
            events += "stop-transfers"
        }
        try {
            waitGate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertNull(
                "the switch must step aside normally; caught=${answer.caught}",
                answer.caught
            )
            assertFalse(
                "a generation that moved on while the switch waited must veto it before the PDF " +
                    "transfers are stopped; timeline=$events",
                events.contains("stop-transfers")
            )
            assertFalse(
                "a stale switch must not reset library pointers; timeline=$events",
                events.contains("reset")
            )
            assertEquals(
                "a stale switch must store nothing; timeline=$events",
                emptyList<String>(),
                saves()
            )
            assertSame(
                "the stale question must be put back for the user; state=$keyValidationState",
                pending,
                keyValidationState
            )
            assertTrue(
                "the question put back for a stale switch must be cancellable; " +
                    "state=$keyValidationState",
                controller.cancelSwitch()
            )
            assertAValidationRunsAsUsualAfter(controller, "a switch vetoed by a stale generation")
        } finally {
            waitGate.complete(Unit)
        }
    }

    @Test
    fun aValidationOfTheConfiguredAccountsOwnKeyAnswersBeforeTheSwitchStoresItsKey() =
        runBlocking {
            val controller = newController()
            controller.raiseBobQuestion()
            val verifyCheck = CompletableDeferred<Unit>()
            verifyGate = verifyCheck
            verifyResult = Result.success(keyInfo("111", "alice"))
            val waitGate = CompletableDeferred<Unit>()
            val answer = startAnswer(controller, gatedWait(waitGate)) {
                events += "stop-transfers"
            }
            try {
                keyValidationState = ZoteroKeyValidationUiState.Idle
                val validation = startValidation(controller, "KEY_111")
                waitGate.complete(Unit)
                verifyCheck.complete(Unit)
                withTimeout(5_000L) { validation.job.join() }
                withTimeout(5_000L) { answer.job.join() }
                assertNull(
                    "the validation must answer normally; caught=${validation.caught}",
                    validation.caught
                )
                assertNull(
                    "the switch must finish normally; caught=${answer.caught}",
                    answer.caught
                )
                assertEquals(
                    "the running validation must answer before the switch stores its Key; " +
                        "timeline=$events",
                    listOf("save:111:null", "save:222:111"),
                    saves()
                )
                assertTrue(
                    "the validation's direct save must be reported; timeline=$events",
                    "saved:111:false" in events
                )
                assertTrue(
                    "the switch must still report its success; timeline=$events",
                    "saved:222:true" in events
                )
                val state = keyValidationState
                assertTrue(
                    "the switch's own success must be what stays on screen; state=$state",
                    state is ZoteroKeyValidationUiState.Success
                )
                assertEquals(
                    "the success on screen must be the switched account bob's, not alice's; " +
                        "state=$state",
                    "222",
                    (state as ZoteroKeyValidationUiState.Success).userId
                )
            } finally {
                waitGate.complete(Unit)
                verifyCheck.complete(Unit)
            }
        }

    @Test
    fun aSwitchThatStepsAsideKeepsTheAnswerOfAValidationThatWasAlreadyRunning() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val check = CompletableDeferred<Unit>()
        verifyGate = check
        verifyResult = Result.success(keyInfo("333", "carol"))
        val waitGate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(waitGate)) {
            events += "stop-transfers"
        }
        try {
            keyValidationState = ZoteroKeyValidationUiState.Idle
            val validation = startValidation(controller, "KEY_CAROL")
            verifyGate = null
            controller.verifyAndSave("KEY_BOB", startedEpoch = 0L)
            events.clear()
            waitGate.complete(Unit)
            check.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertNull(
                "the switch must step aside normally; caught=${answer.caught}",
                answer.caught
            )
            withTimeout(5_000L) { validation.job.join() }
            assertNull(
                "the validation that was already running must answer normally; " +
                    "caught=${validation.caught}",
                validation.caught
            )
            assertEquals(
                "the validation that was already running must still save and raise its " +
                    "question; timeline=$events",
                listOf("save:333:null"),
                saves()
            )
            assertFalse(
                "a switch that stepped aside must not reset library pointers; timeline=$events",
                events.contains("reset")
            )
            val state = keyValidationState
            assertTrue(
                "the running validation's question for carol must stay on screen; state=$state",
                state is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
            )
            assertEquals(
                "the question on screen must be the running validation's one for carol; " +
                    "state=$state",
                "333",
                (state as ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation)
                    .keyInfo.userId
            )
            assertTrue(
                "the running validation's question must be cancellable; state=$keyValidationState",
                controller.cancelSwitch()
            )
        } finally {
            waitGate.complete(Unit)
            check.complete(Unit)
        }
    }

    @Test
    fun aSwitchWhoseWaitFailsKeepsTheAnswerOfAValidationThatWasAlreadyRunning() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val check = CompletableDeferred<Unit>()
        verifyGate = check
        verifyResult = Result.success(keyInfo("444", "dave"))
        val boom = IOException("writers did not stop")
        val waitGate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedFailure(waitGate, boom))
        try {
            keyValidationState = ZoteroKeyValidationUiState.Idle
            val validation = startValidation(controller, "KEY_DAVE")
            waitGate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertSame(
                "the wait's own failure must reach the caller unchanged; caught=${answer.caught}",
                boom,
                answer.caught
            )
            val state = keyValidationState
            assertTrue(
                "a failed wait must not put the old question back over the running validation; " +
                    "state=$state",
                state is ZoteroKeyValidationUiState.Validating
            )
            assertEquals(
                "the state on screen must be the running validation's own, not the old " +
                    "switch's; state=$state",
                strings[R.string.viewmodel_zotero_key_validating],
                (state as ZoteroKeyValidationUiState.Validating).label
            )
            check.complete(Unit)
            withTimeout(5_000L) { validation.job.join() }
            assertNull(
                "the running validation must answer normally; caught=${validation.caught}",
                validation.caught
            )
            val raised = keyValidationState
            assertTrue(
                "the running validation must still raise dave's question; state=$raised",
                raised is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
            )
            assertEquals(
                "the question on screen must be dave's; state=$raised",
                "444",
                (raised as ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation)
                    .keyInfo.userId
            )
            assertEquals(
                "the running validation must still save and ask; timeline=$events",
                listOf("save:444:null"),
                saves()
            )
            assertFalse(
                "the failing switch must not reset library pointers; timeline=$events",
                events.contains("reset")
            )
            assertTrue(
                "dave's question must be cancellable; state=$keyValidationState",
                controller.cancelSwitch()
            )
        } finally {
            waitGate.complete(Unit)
            check.complete(Unit)
        }
    }

    @Test
    fun aFailedTransferStopPutsTheQuestionBackAndLetsTheNextValidationRun() = runBlocking {
        val controller = newController()
        val pending = controller.raiseBobQuestion()
        val boom = IOException("transfers did not stop")
        val answer = startAnswer(controller, wait = { events += "wait"; 0L }) { throw boom }
        withTimeout(5_000L) { answer.job.join() }
        assertSame(
            "the transfer stop's own failure must reach the caller unchanged; " +
                "caught=${answer.caught}",
            boom,
            answer.caught
        )
        assertSame(
            "a failed transfer stop must put the question back for the user; " +
                "state=$keyValidationState",
            pending,
            keyValidationState
        )
        assertFalse(
            "a failed transfer stop must not reset library pointers; timeline=$events",
            events.contains("reset")
        )
        assertEquals(
            "a failed transfer stop must not store the Key; timeline=$events",
            emptyList<String>(),
            saves()
        )
        assertTrue(
            "a failed transfer stop must not be reported as a Key validation error; " +
                "timeline=$events",
            events.none { it.startsWith("error:") }
        )
        assertTrue(
            "the question put back after a failed transfer stop must be cancellable; " +
                "state=$keyValidationState",
            controller.cancelSwitch()
        )
        verifyResult = Result.success(keyInfo("333", "carol"))
        controller.verifyAndSave("KEY_CAROL", startedEpoch = 0L)
        val state = keyValidationState
        assertTrue(
            "a validation started after a failed transfer stop must run and raise carol's " +
                "question; state=$state, timeline=$events",
            state is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
        )
        assertEquals(
            "the question raised after a failed transfer stop must be carol's; state=$state",
            "333",
            (state as ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation)
                .keyInfo.userId
        )
        assertEquals(
            "the validation after a failed transfer stop must save once and ask; " +
                "timeline=$events",
            listOf("save:333:null"),
            saves()
        )
    }

    @Test
    fun aFailedTransferStopAfterTheSettingsWereClosedDoesNotBringTheDialogBack() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val boom = IOException("transfers did not stop")
        val waitGate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(waitGate)) { throw boom }
        try {
            keyValidationState = ZoteroKeyValidationUiState.Idle
            waitGate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertSame(
                "the transfer stop's own failure must reach the caller unchanged; " +
                    "caught=${answer.caught}",
                boom,
                answer.caught
            )
            assertEquals(
                "a dialog closed while the switch waited must stay closed when the transfer " +
                    "stop fails; state=$keyValidationState",
                ZoteroKeyValidationUiState.Idle,
                keyValidationState
            )
            assertFalse(
                "a failed transfer stop must not reset library pointers; timeline=$events",
                events.contains("reset")
            )
            assertEquals(
                "a failed transfer stop must not store the Key; timeline=$events",
                emptyList<String>(),
                saves()
            )
        } finally {
            waitGate.complete(Unit)
        }
    }

    @Test
    fun aCancelDuringTheTransferStopPutsTheQuestionBackAndLetsTheNextValidationRun() = runBlocking {
        val controller = newController()
        val pending = controller.raiseBobQuestion()
        val stopGate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, wait = { 0L }) { stopGate.await() }
        try {
            answer.job.cancel()
            withTimeout(5_000L) { answer.job.join() }
            assertTrue(
                "a cancelled transfer stop must keep its cancellation and not swallow it; " +
                    "caught=${answer.caught}",
                answer.caught is CancellationException
            )
            assertSame(
                "a cancellation during the transfer stop must put the question back; " +
                    "state=$keyValidationState",
                pending,
                keyValidationState
            )
            assertFalse(
                "a cancelled transfer stop must not reset library pointers; timeline=$events",
                events.contains("reset")
            )
            assertEquals(
                "a cancelled transfer stop must not store the Key; timeline=$events",
                emptyList<String>(),
                saves()
            )
        } finally {
            stopGate.complete(Unit)
        }
        assertTrue(
            "the question put back after a cancelled transfer stop must be cancellable; " +
                "state=$keyValidationState",
            controller.cancelSwitch()
        )
        verifyResult = Result.success(keyInfo("333", "carol"))
        controller.verifyAndSave("KEY_CAROL", startedEpoch = 0L)
        val state = keyValidationState
        assertTrue(
            "a validation started after a cancelled transfer stop must run and raise carol's " +
                "question; state=$state, timeline=$events",
            state is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
        )
        assertEquals(
            "the question raised after a cancelled transfer stop must be carol's; state=$state",
            "333",
            (state as ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation)
                .keyInfo.userId
        )
        assertEquals(
            "the validation after a cancelled transfer stop must save once and ask; " +
                "timeline=$events",
            listOf("save:333:null"),
            saves()
        )
    }

    @Test
    fun aStoreThatThrowsDoesNotBringTheQuestionBack() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val disk = IOException("disk")
        switchSaveThrow = disk
        val answer = startAnswer(controller) {
            events += "wait"
            0L
        }
        withTimeout(5_000L) { answer.job.join() }
        assertSame(
            "an exception thrown by the store must reach the caller unchanged; " +
                "caught=${answer.caught}",
            disk,
            answer.caught
        )
        val state = keyValidationState
        assertTrue(
            "the question must not be put back when the store throws: the library may already " +
                "be cleared; state=$state",
            state is ZoteroKeyValidationUiState.Validating
        )
        assertEquals(
            "the form must still show the switch's own label after the store threw; " +
                "state=$state",
            strings[R.string.viewmodel_zotero_key_switching_account],
            (state as ZoteroKeyValidationUiState.Validating).label
        )
        assertFalse(
            "no cancel may be accepted after the store threw; state=$keyValidationState",
            controller.cancelSwitch()
        )
        assertTrue(
            "a throwing store must not report a success; timeline=$events",
            events.none { it.startsWith("saved:") }
        )
        assertEquals(
            "the pointers must have been reset exactly once before the store; timeline=$events",
            1,
            events.count { it == "reset" }
        )
        events.clear()
        verifyResult = Result.success(keyInfo("333", "carol"))
        controller.verifyAndSave("KEY_CAROL", startedEpoch = 0L)
        val next = keyValidationState
        assertTrue(
            "a validation after a throwing store must run and raise carol's question; " +
                "state=$next, timeline=$events",
            next is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
        )
        assertEquals(
            "the question raised after a throwing store must be carol's; state=$next",
            "333",
            (next as ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation)
                .keyInfo.userId
        )
        assertEquals(
            "the validation after a throwing store must save once and ask; timeline=$events",
            listOf("save:333:null"),
            saves()
        )
    }

    @Test
    fun aFailedStoreIsReportedAndDoesNotBringTheQuestionBack() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val disk = IOException("disk")
        switchSaveFailure = disk
        val answer = startAnswer(controller) {
            events += "wait"
            0L
        }
        withTimeout(5_000L) { answer.job.join() }
        assertNull(
            "a store that fails as a result must not throw; caught=${answer.caught}",
            answer.caught
        )
        assertEquals(
            "the store's failure must be reported to onError exactly once; timeline=$events",
            listOf("error:disk"),
            events.filter { it.startsWith("error:") }
        )
        val state = keyValidationState
        assertTrue(
            "the store's failure must show as an error; state=$state, timeline=$events",
            state is ZoteroKeyValidationUiState.Error
        )
        assertEquals(
            "the error on screen must be the store's own failure; state=$state",
            "disk",
            (state as ZoteroKeyValidationUiState.Error).message
        )
        assertFalse(
            "no cancel may be accepted after the store failed; state=$keyValidationState",
            controller.cancelSwitch()
        )
        assertTrue(
            "a failed store must not report a success; timeline=$events",
            events.none { it.startsWith("saved:") }
        )
        assertEquals(
            "the pointers must have been reset exactly once before the store; timeline=$events",
            1,
            events.count { it == "reset" }
        )
        events.clear()
        verifyResult = Result.success(keyInfo("333", "carol"))
        controller.verifyAndSave("KEY_CAROL", startedEpoch = 0L)
        val next = keyValidationState
        assertTrue(
            "a validation after a failed store must run and raise carol's question; " +
                "state=$next, timeline=$events",
            next is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
        )
        assertEquals(
            "the question raised after a failed store must be carol's; state=$next",
            "333",
            (next as ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation)
                .keyInfo.userId
        )
        assertEquals(
            "the validation after a failed store must save once and ask; timeline=$events",
            listOf("save:333:null"),
            saves()
        )
    }

    @Test
    fun aFailedWaitAfterAnotherValidationErrorDoesNotBringTheDialogBack() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val boom = IOException("writers did not stop")
        val waitGate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedFailure(waitGate, boom))
        try {
            verifyResult = Result.failure(IllegalStateException("bad"))
            controller.verifyAndSave("KEY_BAD", startedEpoch = 0L)
            assertTrue(
                "the failing validation must be reported as its own error; timeline=$events",
                "error:bad" in events
            )
            val errorState = keyValidationState
            assertTrue(
                "the failing validation must leave its error on screen; state=$errorState",
                errorState is ZoteroKeyValidationUiState.Error
            )
            waitGate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertSame(
                "the wait's own failure must reach the caller unchanged; caught=${answer.caught}",
                boom,
                answer.caught
            )
            assertSame(
                "a failing wait must not replace the validation's error with the old question; " +
                    "state=$keyValidationState",
                errorState,
                keyValidationState
            )
            assertEquals(
                "neither the validation nor the failing wait may store anything; " +
                    "timeline=$events",
                emptyList<String>(),
                saves()
            )
            assertFalse(
                "a failing wait must not reset library pointers; timeline=$events",
                events.contains("reset")
            )
            assertAValidationRunsAsUsualAfter(controller, "a failed wait")
        } finally {
            waitGate.complete(Unit)
        }
    }

    @Test
    fun aSwitchCancelledWhileItWaitsPutsTheQuestionBackAndRethrowsTheCancellation() = runBlocking {
        val controller = newController()
        val pending = controller.raiseBobQuestion()
        val waitGate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(waitGate))
        try {
            answer.job.cancel()
            withTimeout(5_000L) { answer.job.join() }
            assertTrue(
                "a cancelled wait must keep its cancellation and not swallow it; " +
                    "caught=${answer.caught}",
                answer.caught is CancellationException
            )
            assertSame(
                "a cancelled wait must put the question back; state=$keyValidationState",
                pending,
                keyValidationState
            )
            assertFalse(
                "a cancelled wait must not reset library pointers; timeline=$events",
                events.contains("reset")
            )
            assertEquals(
                "a cancelled wait must not store the Key; timeline=$events",
                emptyList<String>(),
                saves()
            )
            assertTrue(
                "the question put back after a cancelled wait must be cancellable; " +
                    "state=$keyValidationState",
                controller.cancelSwitch()
            )
            assertAValidationRunsAsUsualAfter(controller, "a cancelled wait")
        } finally {
            waitGate.complete(Unit)
        }
    }

    @Test
    fun aValidationBegunAfterTheSwitchEndedIsAnsweredAsUsual() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        controller.answerThenWait {
            events += "wait"
            0L
        }
        assertTrue(
            "the switch must complete and report its success; timeline=$events",
            "saved:222:true" in events
        )
        val done = keyValidationState
        assertTrue(
            "the completed switch must leave bob's success on screen; state=$done",
            done is ZoteroKeyValidationUiState.Success
        )
        assertEquals(
            "the success must be for the switched account bob; state=$done",
            "222",
            (done as ZoteroKeyValidationUiState.Success).userId
        )
        verifyResult = Result.success(keyInfo("333", "carol"))
        controller.verifyAndSave("KEY_CAROL", startedEpoch = 0L)
        val next = keyValidationState
        assertTrue(
            "a validation started after the switch ended must be answered as usual, raising " +
                "carol's question over the success; state=$next",
            next is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
        )
        assertEquals(
            "the question must be carol's; state=$next",
            "333",
            (next as ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation).keyInfo.userId
        )
        assertTrue(
            "carol's question must be cancellable; state=$keyValidationState",
            controller.cancelSwitch()
        )
    }

    @Test
    fun anEqualStateAssignedOverTheWaitingSwitchDoesNotKeepTheQuestionFromComingBack() =
        runBlocking {
            val controller = newController()
            val pending = controller.raiseBobQuestion()
            val boom = IOException("writers did not stop")
            val waitGate = CompletableDeferred<Unit>()
            val answer = startAnswer(controller, gatedFailure(waitGate, boom))
            try {
                val atWait = keyValidationState
                keyValidationState = (atWait as ZoteroKeyValidationUiState.Validating).copy()
                assertSame(
                    "assigning an equal state must not replace the current one, so the " +
                        "controller can still recognise its own state by identity; " +
                        "before=$atWait after=$keyValidationState",
                    atWait,
                    keyValidationState
                )
                waitGate.complete(Unit)
                withTimeout(5_000L) { answer.job.join() }
                assertSame(
                    "the wait's own failure must reach the caller unchanged; " +
                        "caught=${answer.caught}",
                    boom,
                    answer.caught
                )
                assertSame(
                    "the question must come back as the same instance once the equal assignment " +
                        "was ignored; state=$keyValidationState",
                    pending,
                    keyValidationState
                )
            } finally {
                waitGate.complete(Unit)
            }
        }

    @Test
    fun aValidationThatBeginsAsTheLastOneAnswersIsWaitedForAsWell() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val firstGate = CompletableDeferred<Unit>()
        verifyGate = firstGate
        verifyResult = Result.success(keyInfo("333", "carol"))
        val secondGate = CompletableDeferred<Unit>()
        val waitGate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(waitGate))
        try {
            keyValidationState = ZoteroKeyValidationUiState.Idle
            val scope = this
            val first = ValidationRun()
            val second = ValidationRun()
            first.job = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    controller.verifyAndSave("KEY_CAROL", startedEpoch = 0L)
                } catch (t: Throwable) {
                    first.caught = t
                }
                // Step 1 has returned, so the switch is queued to resume. Another validation
                // begins before it does, the way one begun by a tap would. It goes into the
                // test's scope, not under this coroutine, so this one ends here as it should.
                verifyGate = secondGate
                verifyResult = Result.success(keyInfo("444", "dave"))
                second.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        controller.verifyAndSave("KEY_DAVE", startedEpoch = 0L)
                    } catch (t: Throwable) {
                        second.caught = t
                    }
                }
            }
            waitGate.complete(Unit)
            firstGate.complete(Unit)
            withTimeout(5_000L) { first.job.join() }
            assertNull(
                "the first validation must end normally; caught=${first.caught}",
                first.caught
            )
            assertTrue(
                "a validation that began as the last one answered must be waited for as well, " +
                    "so that its question counts before the switch decides; timeline=$events",
                answer.job.isActive
            )
            assertEquals(
                "the switch must store nothing while a validation is running; timeline=$events",
                listOf("save:333:null"),
                saves()
            )
            assertFalse(
                "the PDF transfers must not be stopped while a validation is running; " +
                    "timeline=$events",
                events.contains("stop-transfers")
            )
            secondGate.complete(Unit)
            withTimeout(5_000L) { second.job.join() }
            withTimeout(5_000L) { answer.job.join() }
            assertNull(
                "the second validation must end normally; caught=${second.caught}",
                second.caught
            )
            assertNull(
                "the switch must step aside without failing; caught=${answer.caught}",
                answer.caught
            )
            assertEquals(
                "both validations must be answered and nothing of the switch stored; " +
                    "timeline=$events",
                listOf("save:333:null", "save:444:null"),
                saves()
            )
            assertFalse(
                "a switch that stepped aside must reset nothing; timeline=$events",
                events.contains("reset")
            )
            val state = keyValidationState
            assertTrue(
                "the latest question must be on screen; state=$state",
                state is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
            )
            assertEquals(
                "the latest question must be dave's; state=$state",
                "444",
                (state as ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation)
                    .keyInfo.userId
            )
            assertTrue(
                "dave's question must be cancellable; state=$keyValidationState",
                controller.cancelSwitch()
            )
        } finally {
            waitGate.complete(Unit)
            firstGate.complete(Unit)
            secondGate.complete(Unit)
        }
    }

    @Test
    fun aSwitchCancelledWhileItWaitsForARunningValidationPutsTheQuestionBack() = runBlocking {
        val controller = newController()
        val checkGate = CompletableDeferred<Unit>()
        verifyGate = checkGate
        verifyResult = Result.success(keyInfo("333", "carol"))
        // A validation is still running when a question is raised and answered, as happens
        // when two Keys were checked one behind the other.
        val validation = startValidation(controller, "KEY_CAROL")
        verifyGate = null
        controller.verifyAndSave("KEY_BOB", startedEpoch = 0L)
        val pending = keyValidationState
            as? ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
            ?: error("step 1 must leave bob's Key awaiting consent; got $keyValidationState")
        events.clear()
        val waitGate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(waitGate))
        try {
            waitGate.complete(Unit)
            // The writers have stopped; let the switch run on until it waits for the validation.
            yield()
            answer.job.cancel()
            withTimeout(5_000L) { answer.job.join() }
            assertTrue(
                "the cancellation must be rethrown, not swallowed; caught=${answer.caught}",
                answer.caught is CancellationException
            )
            assertSame(
                "the form still showed this switch when it was cancelled, so the question " +
                    "must be put back; state=$keyValidationState",
                pending,
                keyValidationState
            )
            assertFalse(
                "a cancelled switch must reset nothing; timeline=$events",
                events.contains("reset")
            )
            assertEquals(
                "a cancelled switch must store nothing; timeline=$events",
                emptyList<String>(),
                saves()
            )
            checkGate.complete(Unit)
            withTimeout(5_000L) { validation.job.join() }
            assertNull(
                "the validation must end normally; caught=${validation.caught}",
                validation.caught
            )
        } finally {
            waitGate.complete(Unit)
            checkGate.complete(Unit)
        }
    }

    @Test
    fun aValidationCancelledWhileTheSwitchWaitsForItDoesNotKeepTheSwitchWaiting() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val checkGate = CompletableDeferred<Unit>()
        verifyGate = checkGate
        verifyResult = Result.success(keyInfo("333", "carol"))
        val waitGate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(waitGate)) {
            events += "stop-transfers"
        }
        try {
            keyValidationState = ZoteroKeyValidationUiState.Idle
            val validation = startValidation(controller, "KEY_CAROL")
            waitGate.complete(Unit)
            // The writers have stopped; let the switch run on until it waits for the validation.
            yield()
            // The way clearableWriters.stopAll treats a validation that was running when the
            // switch was confirmed: cancelled where it is suspended.
            validation.job.cancel()
            withTimeout(5_000L) { validation.job.join() }
            assertTrue(
                "the cancelled validation must end by its cancellation; " +
                    "caught=${validation.caught}",
                validation.caught is CancellationException
            )
            withTimeout(5_000L) { answer.job.join() }
            assertNull(
                "the switch must go on once the cancelled validation has left; " +
                    "caught=${answer.caught}",
                answer.caught
            )
            assertEquals(
                "the switch must store its Key exactly once; timeline=$events",
                listOf("save:222:111"),
                saves()
            )
            assertTrue(
                "the switch must still stop the PDF transfers; timeline=$events",
                "stop-transfers" in events
            )
            val state = keyValidationState
            assertTrue(
                "the switch must finish with its own success; state=$state",
                state is ZoteroKeyValidationUiState.Success
            )
            assertEquals(
                "the success on screen must be the switched account bob's; state=$state",
                "222",
                (state as ZoteroKeyValidationUiState.Success).userId
            )
        } finally {
            waitGate.complete(Unit)
            checkGate.complete(Unit)
        }
    }

    @Test
    fun theWaitingAndTheStoringSwitchSayTheyAreAnAccountSwitch() = runBlocking {
        val controller = newController()
        controller.raiseBobQuestion()
        val storeGate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        switchSaveGate = storeGate
        switchSaveEntered = entered
        val waitGate = CompletableDeferred<Unit>()
        val answer = startAnswer(controller, gatedWait(waitGate))
        try {
            val atWait = keyValidationState
            assertTrue(
                "a confirmed switch that is waiting for the writers must say so by its state; " +
                    "state=$atWait",
                atWait is ZoteroKeyValidationUiState.Validating &&
                    (atWait as ZoteroKeyValidationUiState.Validating).accountSwitch
            )
            waitGate.complete(Unit)
            withTimeout(5_000L) { entered.await() }
            val atStore = keyValidationState
            assertTrue(
                "a confirmed switch that is storing its Key must still say so by its state; " +
                    "state=$atStore",
                atStore is ZoteroKeyValidationUiState.Validating &&
                    (atStore as ZoteroKeyValidationUiState.Validating).accountSwitch
            )
            storeGate.complete(Unit)
            withTimeout(5_000L) { answer.job.join() }
            assertNull(
                "the switch must finish normally; caught=${answer.caught}",
                answer.caught
            )
            val done = keyValidationState
            assertTrue(
                "the switch must still end with its success; state=$done",
                done is ZoteroKeyValidationUiState.Success
            )
        } finally {
            waitGate.complete(Unit)
            storeGate.complete(Unit)
        }
        // An ordinary validation is not an account switch, or every import would be told so.
        val check = CompletableDeferred<Unit>()
        verifyGate = check
        verifyResult = Result.success(keyInfo("333", "carol"))
        val validation = startValidation(controller, "KEY_CAROL")
        val validating = keyValidationState
        assertTrue(
            "an ordinary validation must not say that it is an account switch; " +
                "state=$validating",
            validating is ZoteroKeyValidationUiState.Validating &&
                !(validating as ZoteroKeyValidationUiState.Validating).accountSwitch
        )
        check.complete(Unit)
        withTimeout(5_000L) { validation.job.join() }
        assertNull(
            "the ordinary validation must end normally; caught=${validation.caught}",
            validation.caught
        )
    }

    @Test
    fun aConfirmedSwitchWhoseConsentIsOutdatedReportsTheOutdatedErrorAndRaisesNoNewQuestion() =
        runBlocking {
            val controller = newController()
            controller.raiseBobQuestion()
            // The repository refuses the consent "111" by the time the answer is saved: the
            // configured account is now "333"/carol, so nothing was written.
            switchSaveOutcome = ZoteroKeySaveOutcome.ConfirmationRequired(
                currentUserId = "333",
                currentUsername = "carol"
            )
            controller.answerThenWait {
                events += "wait"
                0L
            }
            val state = keyValidationState
            assertEquals(
                "a consent that no longer names the configured account must end the switch " +
                    "with the outdated error, not a new question; state=$state, timeline=$events",
                ZoteroKeyValidationUiState.Error(
                    strings[R.string.data_zotero_account_switch_key_confirmation_outdated]
                ),
                state
            )
            assertNull(
                "no confirmation dialog may be offered after the confirmed switch has ended; " +
                    "state=$state",
                zoteroKeySwitchDialogState(state, busy = false, strings = strings)
            )
            assertFalse(
                "the ended switch must not leave a pending question for cancelSwitch to accept; " +
                    "state=$state",
                controller.cancelSwitch()
            )
            assertTrue(
                "an outdated consent must not report a success; timeline=$events",
                events.none { it.startsWith("saved:") }
            )
            assertEquals(
                "the consent from the dialog must be sent exactly once; timeline=$events",
                listOf("save:222:111"),
                saves()
            )
        }
}
