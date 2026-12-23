package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.domain.ZoteroKeySaveOutcome
import kotlinx.coroutines.CompletableDeferred

/**
 * The two-step Key change, separated from [MainViewModel] so the rules can be driven on the JVM.
 *
 * Step 1 only asks Zotero whose Key it is and never sends a consent or resets anything. A Key of
 * another account comes back as [ZoteroKeySaveOutcome.ConfirmationRequired] and waits in the UI
 * state for the user's answer. Only the confirmed path resets the selection and reader session,
 * before the repository stores the Key and clears the previous account's library, and the consent
 * names the account captured with the pending state.
 */
internal class ZoteroKeyChangeController(
    private val state: () -> ZoteroKeyValidationUiState,
    private val setState: (ZoteroKeyValidationUiState) -> Unit,
    private val verifyApiKey: suspend (String) -> Result<ZoteroKeyInfo>,
    private val saveVerifiedApiKey: suspend (ZoteroKeyInfo, String?) -> Result<ZoteroKeySaveOutcome>,
    private val resetSelectionAndReaderSession: () -> Unit,
    private val isStaleEpoch: (Long) -> Boolean,
    private val strings: AppStrings,
    private val onSaved: (ZoteroKeyInfo, Boolean) -> Unit,
    private val onError: (Throwable) -> Unit
) {
    /**
     * How many switch questions have been raised. [confirmSwitch] only goes on while the question
     * it answered is still the latest one once the other writers have stopped and every step 1
     * that was running has answered.
     */
    private var switchQuestionsRaised = 0L

    /** Step 1 calls running now, from the entry of [verifyAndSave] to its exit. */
    private var validationsInFlight = 0

    /** Completed when [validationsInFlight] is back at zero while a switch waits for that. */
    private var validationsIdle: CompletableDeferred<Unit>? = null

    /**
     * What the confirmed switch that has passed its decision point shows, or null while no switch
     * is that far. From that point until the switch ends, with its Key stored or with the second
     * wait failed or cancelled, [verifyAndSave] lets no validation start.
     */
    private var switchUnderWay: ZoteroKeyValidationUiState.Validating? = null

    /**
     * Step 1: verifies the Key and stores it immediately unless another account needs consent.
     *
     * A step 1 that reaches this door while a confirmed switch is stopping the transfers or
     * storing its Key is not run: its answer would be decided against an account that is being
     * replaced, and a question raised meanwhile would offer a cancel that says nothing changed.
     * The form is shown the switch instead.
     */
    suspend fun verifyAndSave(key: String, startedEpoch: Long) {
        val underWay = switchUnderWay
        if (underWay != null) {
            setState(underWay)
            return
        }
        validationsInFlight++
        try {
            setState(
                ZoteroKeyValidationUiState.Validating(
                    strings[R.string.viewmodel_zotero_key_validating]
                )
            )
            val verified = verifyApiKey(key)
            verified.onSuccess { info ->
                if (isStaleEpoch(startedEpoch)) return@onSuccess
                store(info, confirmedSwitchFromUserId = null, startedEpoch = startedEpoch)
            }.onFailure { error ->
                if (isStaleEpoch(startedEpoch)) return@onFailure
                onError(error)
            }
        } finally {
            validationsInFlight--
            if (validationsInFlight == 0) validationsIdle?.complete(Unit)
        }
    }

    /**
     * Step 2 of a switch the user agreed to: waits until other writers and transfers have stopped,
     * drops the pointers into the previous account's library, then stores the Key with the account
     * the dialog showed as consent.
     *
     * The answer takes effect at once. The pending state is left here, before [waitForWriters]
     * runs, so the dialog closes and [cancelSwitch] no longer reaches this switch while it waits: a
     * cancel behind that dialog would have told the user "cancelled, nothing changed" and then
     * cleared the library anyway. Only the pending state that is current at this moment is spent;
     * nothing a caller captured earlier can be stored.
     *
     * The consent covers that one question and nothing raised after it. Settings can be closed and
     * reopened while the switch waits, and the Key form then takes another validation. So the
     * switch decides between its two waits, once the other writers have stopped and before the PDF
     * transfers are touched. It first lets every step 1 that is still running answer, so that the
     * answer is on screen when it decides: if a later question was raised, or the library
     * generation moved on, it stops there, having cleared nothing. The stopped writers and the
     * moved generation are not undone.
     *
     * Past that point the switch is committed: it goes on to store its Key unless the second wait
     * fails or is cancelled. From then until it ends [verifyAndSave] lets no validation start, and
     * none is still running, so no later question can reach the form and nothing on screen offers
     * a cancel while the library is being cleared. When either wait fails or is cancelled, the
     * question is put back only if the form still shows this switch, so a dialog the user already
     * closed is not brought back. A store that fails does not put it back: the library may have
     * been cleared by then.
     *
     * [waitForWriters] returns the library generation the switch starts from, captured before it
     * waited.
     */
    suspend fun confirmSwitch(
        waitForWriters: suspend () -> Long,
        stopTransfers: suspend () -> Unit
    ) {
        val pending = state() as? ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
            ?: return
        val answeredQuestion = switchQuestionsRaised
        val switching = ZoteroKeyValidationUiState.Validating(
            strings[R.string.viewmodel_zotero_key_switching_account],
            accountSwitch = true
        )
        setState(switching)
        val startedEpoch = puttingBackOnFailure(pending, switching) {
            val epoch = waitForWriters()
            // Every validation asked for while the switch waited answers before the switch
            // decides; a question it raises then counts below.
            awaitValidations()
            epoch
        }
        if (switchQuestionsRaised != answeredQuestion) return
        if (isStaleEpoch(startedEpoch)) {
            putBackIfStillShowing(pending, switching)
            return
        }
        // From here the switch is committed: no validation starts or goes on, so no later
        // question reaches the form.
        switchUnderWay = switching
        try {
            puttingBackOnFailure(pending, switching) { stopTransfers() }
            // The form may have been closed while the switch waited; say what is happening now.
            setState(switching)
            resetSelectionAndReaderSession()
            store(pending.keyInfo, pending.currentUserId, startedEpoch)
        } finally {
            switchUnderWay = null
        }
    }

    /** Suspends until no step 1 is running. One that begins meanwhile is waited for as well. */
    private suspend fun awaitValidations() {
        while (validationsInFlight > 0) {
            // A new signal every round: one that an earlier step 1 completed would not wait.
            val idle = CompletableDeferred<Unit>()
            validationsIdle = idle
            idle.await()
        }
    }

    /** The question is put back only while the form still shows the switch this call started. */
    private fun putBackIfStillShowing(
        pending: ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation,
        switching: ZoteroKeyValidationUiState.Validating
    ) {
        if (state() === switching) setState(pending)
    }

    /**
     * Runs [block]; when it fails or is cancelled, the question goes back if the form still shows
     * this switch.
     */
    private suspend fun <T> puttingBackOnFailure(
        pending: ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation,
        switching: ZoteroKeyValidationUiState.Validating,
        block: suspend () -> T
    ): T = try {
        block()
    } catch (t: Throwable) {
        putBackIfStillShowing(pending, switching)
        throw t
    }

    private suspend fun store(
        info: ZoteroKeyInfo,
        confirmedSwitchFromUserId: String?,
        startedEpoch: Long
    ) {
        val result = saveVerifiedApiKey(info, confirmedSwitchFromUserId)
        if (isStaleEpoch(startedEpoch)) return
        result.onSuccess { outcome ->
            if (isStaleEpoch(startedEpoch)) return@onSuccess
            when (outcome) {
                is ZoteroKeySaveOutcome.ConfirmationRequired -> {
                    if (confirmedSwitchFromUserId == null) {
                        // Not stored, library intact: the Key waits in the UI state for the user's
                        // answer, together with the account that answer would replace.
                        switchQuestionsRaised++
                        setState(
                            ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation(
                                keyInfo = info,
                                currentUserId = outcome.currentUserId.orEmpty(),
                                currentUsername = outcome.currentUsername
                            )
                        )
                    } else {
                        // The user agreed to replace one specific account, and the configured one
                        // is no longer it: the consent is not theirs to spend, so nothing was saved.
                        setState(
                            ZoteroKeyValidationUiState.Error(
                                strings[R.string.data_zotero_account_switch_key_confirmation_outdated]
                            )
                        )
                    }
                }
                is ZoteroKeySaveOutcome.Saved ->
                    onSaved(outcome.info, outcome.switchedAccount)
            }
        }.onFailure { error ->
            if (isStaleEpoch(startedEpoch)) return@onFailure
            onError(error)
        }
    }

    /** Step back from a pending switch: drops only the pending state. Returns true when it did. */
    fun cancelSwitch(): Boolean {
        if (state() !is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation) return false
        setState(ZoteroKeyValidationUiState.Idle)
        return true
    }
}
