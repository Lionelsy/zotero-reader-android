package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.domain.ZoteroKeySaveOutcome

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
     * How many switch questions have been raised. [confirmSwitch] only runs while the question it
     * answered is still the latest one.
     */
    private var switchQuestionsRaised = 0L

    /** Step 1: verifies the Key and stores it immediately unless another account needs consent. */
    suspend fun verifyAndSave(key: String, startedEpoch: Long) {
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
    }

    /**
     * Step 2 of a switch the user agreed to: waits until other writers and transfers have stopped,
     * drops the pointers into the previous account's library, then stores the Key with the account
     * the dialog showed as consent.
     *
     * The answer takes effect at once. The pending state is left here, before [waitUntilQuiet]
     * runs, so the dialog closes and [cancelSwitch] no longer reaches this switch while it waits: a
     * cancel behind that dialog would have told the user "cancelled, nothing changed" and then
     * cleared the library anyway. Only the pending state that is current at this moment is spent;
     * nothing a caller captured earlier can be stored.
     *
     * The consent covers that one question and nothing raised after it. Settings can be closed and
     * reopened while the switch waits, and the Key form then takes another validation, which puts a
     * new question on screen with a cancel button of its own. So before anything is cleared the
     * switch checks that no later question was raised; if one was, it steps aside without
     * touching the current state, and the newer question decides.
     *
     * When waiting fails, or the library generation moved on while waiting, nothing is cleared and
     * nothing is stored; the question is put back only if the form still shows this switch, so a
     * dialog the user already closed is not brought back.
     *
     * [waitUntilQuiet] returns the library generation the switch starts from, captured before it
     * waited.
     */
    suspend fun confirmSwitch(waitUntilQuiet: suspend () -> Long) {
        val pending = state() as? ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation
            ?: return
        val answeredQuestion = switchQuestionsRaised
        val switching = ZoteroKeyValidationUiState.Validating(
            strings[R.string.viewmodel_zotero_key_switching_account]
        )
        setState(switching)
        val startedEpoch = try {
            waitUntilQuiet()
        } catch (t: Throwable) {
            putBackIfStillShowing(pending, switching)
            throw t
        }
        if (switchQuestionsRaised != answeredQuestion) return
        if (isStaleEpoch(startedEpoch)) {
            putBackIfStillShowing(pending, switching)
            return
        }
        // The form may have been closed while the switch waited; say what is happening now.
        setState(
            ZoteroKeyValidationUiState.Validating(
                strings[R.string.viewmodel_zotero_key_switching_account]
            )
        )
        resetSelectionAndReaderSession()
        store(pending.keyInfo, pending.currentUserId, startedEpoch)
    }

    /** The question is put back only while the form still shows the switch this call started. */
    private fun putBackIfStillShowing(
        pending: ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation,
        switching: ZoteroKeyValidationUiState.Validating
    ) {
        if (state() === switching) setState(pending)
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
