package io.github.lionelsy.zoteroreader.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Behaviour of the pending-confirmation state behind "Re-fetch all" and "Sign out of OneDrive":
 * opening the dialog never runs the action, cancelling leaves without one, a busy dialog stays
 * pending, and confirming runs only the matching callback once.
 */
class SettingsActionConfirmationTest {

    @Test
    fun requestOpensTheDialogWithoutRunningAnAction() {
        val refetchCalls = mutableListOf<String>()
        val signOutCalls = mutableListOf<String>()
        val initial = SettingsConfirmationState()

        val requested = initial.request(SettingsConfirmationAction.REFETCH_ALL)

        assertEquals(SettingsConfirmationAction.REFETCH_ALL, requested.pending)
        assertNull(initial.pending)
        assertEquals(emptyList<String>(), refetchCalls)
        assertEquals(emptyList<String>(), signOutCalls)
    }

    @Test
    fun cancelDropsThePendingActionWithoutRunningAnything() {
        val calls = mutableListOf<String>()
        val state = SettingsConfirmationState()
            .request(SettingsConfirmationAction.SIGN_OUT_ONEDRIVE)
            .cancel()

        val afterCancel = state.confirmAndRun(
            enabled = true,
            onRefetchAll = { calls += "refetch" },
            onSignOutOneDrive = { calls += "sign-out" }
        )

        assertNull(state.pending)
        assertNull(afterCancel.pending)
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun confirmingRefetchRunsOnlyTheRefetchCallbackOnceAndClearsPending() {
        val calls = mutableListOf<String>()
        val state = SettingsConfirmationState()
            .request(SettingsConfirmationAction.REFETCH_ALL)

        val afterConfirm = state.confirmAndRun(
            enabled = true,
            onRefetchAll = { calls += "refetch" },
            onSignOutOneDrive = { calls += "sign-out" }
        )

        assertNull(afterConfirm.pending)
        assertEquals(listOf("refetch"), calls)

        // A second confirmation on the cleared state has nothing left to run.
        val afterSecond = afterConfirm.confirmAndRun(
            enabled = true,
            onRefetchAll = { calls += "refetch-again" },
            onSignOutOneDrive = { calls += "sign-out-again" }
        )
        assertNull(afterSecond.pending)
        assertEquals(listOf("refetch"), calls)
    }

    @Test
    fun confirmingSignOutRunsOnlyTheSignOutCallbackOnceAndClearsPending() {
        val calls = mutableListOf<String>()
        val state = SettingsConfirmationState()
            .request(SettingsConfirmationAction.SIGN_OUT_ONEDRIVE)

        val afterConfirm = state.confirmAndRun(
            enabled = true,
            onRefetchAll = { calls += "refetch" },
            onSignOutOneDrive = { calls += "sign-out" }
        )

        assertNull(afterConfirm.pending)
        assertEquals(listOf("sign-out"), calls)

        afterConfirm.confirmAndRun(
            enabled = true,
            onRefetchAll = { calls += "refetch-again" },
            onSignOutOneDrive = { calls += "sign-out-again" }
        )
        assertEquals(listOf("sign-out"), calls)
    }

    @Test
    fun aBusyDialogStaysPendingAndRunsNothingUntilEnabled() {
        val calls = mutableListOf<String>()
        val state = SettingsConfirmationState()
            .request(SettingsConfirmationAction.REFETCH_ALL)

        val whileBusy = state.confirmAndRun(
            enabled = false,
            onRefetchAll = { calls += "refetch" },
            onSignOutOneDrive = { calls += "sign-out" }
        )

        assertEquals(SettingsConfirmationAction.REFETCH_ALL, whileBusy.pending)
        assertEquals(emptyList<String>(), calls)

        val afterBusy = whileBusy.confirmAndRun(
            enabled = true,
            onRefetchAll = { calls += "refetch" },
            onSignOutOneDrive = { calls += "sign-out" }
        )
        assertNull(afterBusy.pending)
        assertEquals(listOf("refetch"), calls)
    }

    @Test
    fun confirmingWithoutAPendingActionRunsNothing() {
        val calls = mutableListOf<String>()
        val state = SettingsConfirmationState()

        val afterConfirm = state.confirmAndRun(
            enabled = true,
            onRefetchAll = { calls += "refetch" },
            onSignOutOneDrive = { calls += "sign-out" }
        )

        assertNull(afterConfirm.pending)
        assertEquals(emptyList<String>(), calls)
    }
}
