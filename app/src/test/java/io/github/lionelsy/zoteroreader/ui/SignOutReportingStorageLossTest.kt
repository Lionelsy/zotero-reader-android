package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sign-out confirmation changes only when this sign-out is what made the secure store stop
 * persisting. A store that was memory-only before the tap is reported by the settings
 * diagnostics, not blamed on a sign-out that merely reached memory.
 */
class SignOutReportingStorageLossTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun signingOutWithAHealthyStoreOnlyConfirmsTheSignOut() = runTest {
        val message = signOutReportingStorageLoss(isPersistent = { true }, signOut = {}, strings = strings)

        assertEquals(strings[R.string.viewmodel_onedrive_signed_out], message)
    }

    @Test
    fun aSignOutThatMadeTheStoreGiveUpPersistingSaysTheSavedCredentialsAreGone() = runTest {
        var persistent = true

        val message = signOutReportingStorageLoss(
            isPersistent = { persistent },
            signOut = { persistent = false },
            strings = strings
        )

        assertEquals(strings[R.string.viewmodel_onedrive_signed_out_storage_cleared], message)
        assertTrue(message.contains("Zotero Key"))
    }

    @Test
    fun aStoreThatWasAlreadyMemoryOnlyDoesNotBlameThisSignOut() = runTest {
        val message = signOutReportingStorageLoss(isPersistent = { false }, signOut = {}, strings = strings)

        assertEquals(strings[R.string.viewmodel_onedrive_signed_out], message)
    }

    @Test
    fun theStoreIsAskedOnceBeforeTheSignOutAndOnceAfterIt() = runTest {
        val calls = mutableListOf<String>()

        signOutReportingStorageLoss(
            isPersistent = { calls += "store"; true },
            signOut = { calls += "sign-out" },
            strings = strings
        )

        assertEquals(listOf("store", "sign-out", "store"), calls)
    }
}
