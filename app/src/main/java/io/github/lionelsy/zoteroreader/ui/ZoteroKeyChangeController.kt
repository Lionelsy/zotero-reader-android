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
     * Step 2 of a switch the user agreed to: drops the pointers into the previous account's
     * library first, then stores the Key with the account shown in the dialog as consent.
     */
    suspend fun confirmSwitch(
        pending: ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation,
        startedEpoch: Long
    ) {
        setState(
            ZoteroKeyValidationUiState.Validating(
                strings[R.string.viewmodel_zotero_key_switching_account]
            )
        )
        resetSelectionAndReaderSession()
        store(
            info = pending.keyInfo,
            confirmedSwitchFromUserId = pending.currentUserId,
            startedEpoch = startedEpoch
        )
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
