package io.github.lionelsy.zoteroreader.sync

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for which SAF grants the "clear all data" wipe releases (`lifecycle-2`: the release
 * moved out of `MainViewModel` with the rest of the wipe, and is a decision on its own now).
 *
 * The decision works on URI strings, so it needs no `ContentResolver`; the call that carries it
 * out is not covered here.
 */
class SafGrantReleaseTest {

    private val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    private val mirror = "content://com.android.externalstorage.documents/tree/primary%3AZotero"

    @Test
    fun theSavedMirrorIsReleasedWithItsReadFlag_evenWhenItIsNoLongerListed() {
        val releases = safGrantsToRelease(savedMirrorUri = mirror, persisted = emptyList())

        assertEquals(listOf(mirror to read), releases)
    }

    @Test
    fun everyPersistedGrantIsReleasedWithExactlyTheFlagsItWasTakenWith() {
        val other = "content://com.android.externalstorage.documents/tree/primary%3ABooks"
        val writable = "content://com.example.provider/tree/notes"

        val releases = safGrantsToRelease(
            savedMirrorUri = mirror,
            persisted = listOf(
                SafGrant(other, isRead = true, isWrite = false),
                SafGrant(writable, isRead = true, isWrite = true)
            )
        )

        assertEquals(
            listOf(mirror to read, other to read, writable to (read or write)),
            releases
        )
    }

    @Test
    fun aMirrorThatIsAlsoListedIsReleasedOnce_forBothFlags() {
        val releases = safGrantsToRelease(
            savedMirrorUri = mirror,
            persisted = listOf(SafGrant(mirror, isRead = true, isWrite = true))
        )

        assertEquals(listOf(mirror to (read or write)), releases)
    }

    @Test
    fun aPlainLocalPathHoldsNoGrant_andAGrantWithoutFlagsIsSkipped() {
        val releases = safGrantsToRelease(
            savedMirrorUri = "/storage/emulated/0/Zotero",
            persisted = listOf(SafGrant("content://com.example.provider/tree/none", isRead = false, isWrite = false))
        )

        assertTrue(releases.isEmpty())
    }

    @Test
    fun theSchemeCheckIgnoresCase() {
        val upper = "CONTENT://com.android.externalstorage.documents/tree/primary%3AZotero"

        assertEquals(listOf(upper to read), safGrantsToRelease(upper, emptyList()))
    }

    @Test
    fun oneRejectedFolderPathIsReleasedAloneWithTheReadFlag() {
        val rejectedUri = "content://com.example.provider/tree/rejected"

        assertEquals(
            listOf(rejectedUri to read),
            safGrantsToRelease(savedMirrorUri = rejectedUri, persisted = emptyList())
        )
    }
}
