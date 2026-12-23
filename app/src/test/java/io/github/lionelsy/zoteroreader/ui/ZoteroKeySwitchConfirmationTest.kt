package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.domain.ZoteroKeySaveOutcome
import io.github.lionelsy.zoteroreader.ui.settings.zoteroKeySwitchDialogState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
 * The fake repository mirrors the production one (`ZoteroSyncRepository.saveVerifiedApiKey`)
 * with account "111" (alice) configured: a Key belonging to account "222" (bob) needs consent, a
 * save carrying the consent "111" stores it as a switch that cleared the previous library, and a
 * Key of the configured account itself is saved directly.
 */
class ZoteroKeySwitchConfirmationTest {

    private val strings = ResourceFileAppStrings()

    /** The single timeline every assertion reads: wait, check, reset, save, saved, error, verify. */
    private val events = mutableListOf<String>()

    private var keyValidationState: ZoteroKeyValidationUiState = ZoteroKeyValidationUiState.Idle

    /** Generations the fake repository reports as moved on; tests add the ones they want stale. */
    private val staleEpochs = mutableSetOf<Long>()

    private var verifyResult: Result<ZoteroKeyInfo> = Result.success(keyInfo("222", "bob"))

    /** When set, [saveVerifiedApiKey] parks on it after recording the attempt. */
    private var saveGate: CompletableDeferred<Unit>? = null

    /** When set, it is completed the moment [saveVerifiedApiKey] is entered, before it parks. */
    private var saveEntered: CompletableDeferred<Unit>? = null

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
            verifyResult
        },
        saveVerifiedApiKey = { info, consent ->
            events += "save:${info.userId}:$consent"
            saveEntered?.complete(Unit)
            saveGate?.await()
            Result.success(saveBehavior(info, consent))
        },
        resetSelectionAndReaderSession = { events += "reset" },
        isStaleEpoch = { epoch ->
            events += "check:$epoch"
            epoch in staleEpochs
        },
        strings = strings,
        onSaved = { info, switchedAccount ->
            events += "saved:${info.userId}:$switchedAccount"
        },
        onError = { error -> events += "error:${error.message}" }
    )

    // The one place where the unfixed and the fixed controller differ. Before the fix the caller
    // checked for a pending question, waited, and then handed over what it had captured; after it
    // the controller waits itself and reads the pending state at its own door.
    private suspend fun ZoteroKeyChangeController.answerThenWait(wait: suspend () -> Long) =
        confirmSwitch(wait)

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
}
