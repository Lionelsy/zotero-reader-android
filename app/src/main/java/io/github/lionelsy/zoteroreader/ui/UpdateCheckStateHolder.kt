package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckFailure
import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-process memory of the manual update check. One holder belongs to the ViewModel, so closing
 * and reopening Settings or an Activity rebuild keeps the last result while a process restart
 * starts again at [UpdateCheckUiState.Idle]. Nothing here starts a check on its own.
 */
class UpdateCheckStateHolder {
    private val mutableUpdateCheck = MutableStateFlow<UpdateCheckUiState>(UpdateCheckUiState.Idle)
    val updateCheck: StateFlow<UpdateCheckUiState> = mutableUpdateCheck.asStateFlow()

    /** Guards against a second tap while a check runs and moves the card to Checking. */
    fun tryStart(): Boolean {
        if (mutableUpdateCheck.value is UpdateCheckUiState.Checking) return false
        mutableUpdateCheck.value = UpdateCheckUiState.Checking
        return true
    }

    /** Publishes the finished check through the same mapping the card already used. */
    fun complete(result: AppUpdateCheckResult) {
        mutableUpdateCheck.value = MainViewModel.toUpdateCheckUiState(result)
    }

    /** Never leaves the card saying "checking" when the request threw unexpectedly. */
    fun failUnexpected(detail: String) {
        mutableUpdateCheck.value = UpdateCheckUiState.Failed(
            AppUpdateCheckFailure.UNEXPECTED,
            detail
        )
    }
}
