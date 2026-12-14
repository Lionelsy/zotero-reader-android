package io.github.lionelsy.zoteroreader.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * The record that says "the encrypted container was to be destroyed, and that did not finish".
 * It lives in the regular preferences because it has to outlive the process that failed: the next
 * launch destroys what is left before it opens anything, and keeps off the disk while that fails.
 * Otherwise the credential the user deleted would be read back as if nothing had happened.
 */
class PendingContainerWipeTest {

    /**
     * Regular preferences whose queued writes only reach the "disk" when flushed, the way `apply()`
     * is not `commit()`. [nextLaunch] sees what a new process would see.
     */
    private class QueueingGeneralStore : GeneralPrefsStore {
        val disk = HashMap<String, Boolean>()
        private val queued = HashMap<String, Boolean>()
        var refusesDurableWrites = false

        fun nextLaunch(): QueueingGeneralStore =
            QueueingGeneralStore().also { next -> next.disk.putAll(disk) }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            queued[key] ?: disk[key] ?: defaultValue

        override fun putBoolean(key: String, value: Boolean) {
            queued[key] = value
        }

        override fun putBooleanDurable(key: String, value: Boolean): Boolean {
            if (refusesDurableWrites) return false
            disk[key] = value
            queued.remove(key)
            return true
        }

        override fun getString(key: String): String? = null
        override fun putString(key: String, value: String?) = Unit
        override fun getLong(key: String, defaultValue: Long): Long = defaultValue
        override fun putLong(key: String, value: Long) = Unit
        override fun removeKeys(vararg keys: String) = Unit
    }

    /** A wipe an earlier process recorded and did not finish, as the next launch finds it. */
    private fun launchWithAPendingWipe(
        sleep: (Long) -> Unit = {}
    ): Pair<QueueingGeneralStore, PendingContainerWipe> {
        val general = QueueingGeneralStore()
        general.putBooleanDurable(PendingContainerWipe.KEY, true)
        return general to PendingContainerWipe(
            generalStore = general,
            delaysMs = listOf(150L, 400L, 1000L),
            sleep = sleep
        )
    }

    @Test
    fun nothingIsTriedWhenNoWipeIsRecorded() {
        val wipe = PendingContainerWipe(QueueingGeneralStore(), sleep = {})

        assertNull(wipe.finishBeforeOpening { throw AssertionError("the container must not be touched") })
    }

    @Test
    fun theRecordIsOnTheDiskBeforeTheContainerIsTouched() {
        // Written afterwards, it is lost to a process that is killed during the attempt, and that
        // process's next launch opens the container it had decided to destroy.
        val general = QueueingGeneralStore()
        val wipe = PendingContainerWipe(general, sleep = {})
        var seenByANextLaunch: Boolean? = null

        wipe.recorded {
            seenByANextLaunch = general.nextLaunch().getBoolean(PendingContainerWipe.KEY)
            ContainerDestruction(filesGone = true, keyDeleted = false)
        }

        assertEquals(true, seenByANextLaunch)
        assertTrue("the master key is still there, so the record stays", wipe.isRecorded)
    }

    @Test
    fun theRecordGoesOnceTheMasterKeyIsGone_evenIfAFileIsLeftBehind() {
        val (general, wipe) = launchWithAPendingWipe()

        val outcome = wipe.recorded { ContainerDestruction(filesGone = false, keyDeleted = true) }

        assertTrue(outcome.secretsGone)
        assertFalse(
            "nothing can be read back any more, so no later launch has to try again",
            general.nextLaunch().getBoolean(PendingContainerWipe.KEY, true)
        )
    }

    @Test
    fun aRecordThatCouldNotBeWrittenIsTriedAgainAfterTheAttempt() {
        // A disk that refuses the record is the same disk that refused the removal. Destroying the
        // container deletes files, so there may be room afterwards.
        val general = QueueingGeneralStore().apply { refusesDurableWrites = true }
        val wipe = PendingContainerWipe(general, sleep = {})

        val outcome = wipe.recorded {
            general.refusesDurableWrites = false
            ContainerDestruction(filesGone = true, keyDeleted = false)
        }

        assertFalse(outcome.secretsGone)
        assertTrue(general.nextLaunch().getBoolean(PendingContainerWipe.KEY))
    }

    @Test
    fun aRecordedWipeIsFinishedBeforeTheLaunchOpensAnything() {
        val (_, wipe) = launchWithAPendingWipe()
        var attempts = 0

        val unfinished = wipe.finishBeforeOpening {
            attempts++
            ContainerDestruction(filesGone = true, keyDeleted = true)
        }

        assertNull("the launch may open the store", unfinished)
        assertEquals(1, attempts)
        assertFalse("a finished wipe is not done again", wipe.isRecorded)
    }

    @Test
    fun aRecordedWipeIsRetriedWithTheInitWaits_andThenLetsTheLaunchProceed() {
        val waits = mutableListOf<Long>()
        val general = QueueingGeneralStore()
        general.putBooleanDurable(PendingContainerWipe.KEY, true)
        val wipe = PendingContainerWipe(general, delaysMs = listOf(150L, 400L), sleep = { waits += it })
        var attempts = 0

        val unfinished = wipe.finishBeforeOpening {
            attempts++
            if (attempts < 3) ContainerDestruction(filesGone = true, keyDeleted = false)
            else ContainerDestruction(filesGone = true, keyDeleted = true)
        }

        assertNull(unfinished)
        assertEquals(3, attempts)
        assertEquals(listOf(150L, 400L), waits)
    }

    @Test
    fun aRecordedWipeThatCannotBeFinishedKeepsTheLaunchOffTheDisk() {
        // Opening the container now would read back the deleted credential, and anything saved
        // into it would be deleted by the launch that does finish the wipe.
        val waits = mutableListOf<Long>()
        val (general, wipe) = launchWithAPendingWipe(sleep = { waits += it })
        var attempts = 0

        val unfinished = wipe.finishBeforeOpening {
            attempts++
            ContainerDestruction(filesGone = true, keyDeleted = false)
        }

        assertNotNull(unfinished)
        assertFalse(unfinished!!.secretsGone)
        assertEquals("one attempt and one after each wait, then the launch gives up for now", 4, attempts)
        assertEquals(listOf(150L, 400L, 1000L), waits)
        assertTrue("the next launch tries again", general.nextLaunch().getBoolean(PendingContainerWipe.KEY))
    }

    @Test
    fun aDestructionThatKeepsThrowingKeepsTheLaunchOffTheDiskToo() {
        val (general, _) = launchWithAPendingWipe()
        var attempts = 0
        val wipe = PendingContainerWipe(general, delaysMs = listOf(150L), sleep = {})

        val unfinished = wipe.finishBeforeOpening {
            attempts++
            throw IOException("deleteSharedPreferences failed")
        }

        assertNotNull("a launch that could not even try must not open the container", unfinished)
        assertFalse(unfinished!!.secretsGone)
        assertEquals(2, attempts)
        assertTrue(wipe.isRecorded)
    }
}
