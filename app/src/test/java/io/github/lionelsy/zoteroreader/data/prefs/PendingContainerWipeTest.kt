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

        /** Refuses only the write that drops the record; a real `commit()` leaves the old file then. */
        var refusesClearingTheRecord = false

        /** The write itself blows up, before there is any saying whether it reached the disk. */
        var durableWritesThrow = false

        fun nextLaunch(): QueueingGeneralStore =
            QueueingGeneralStore().also { next -> next.disk.putAll(disk) }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            queued[key] ?: disk[key] ?: defaultValue

        override fun putBoolean(key: String, value: Boolean) {
            queued[key] = value
        }

        override fun putBooleanDurable(key: String, value: Boolean): Boolean {
            if (durableWritesThrow) throw IllegalStateException("general preferences are broken")
            val clearingIsRefused = refusesClearingTheRecord && key == PendingContainerWipe.KEY && !value
            if (refusesDurableWrites || clearingIsRefused) {
                // The way a write that did not reach the disk leaves things: this process already
                // sees the new value, the file on disk keeps the old one.
                queued[key] = value
                return false
            }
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
        assertEquals(WipeRecord.SETTLED, outcome.record)
        assertTrue(outcome.finished)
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
        assertEquals("the next launch knows to try again", WipeRecord.SETTLED, outcome.record)
        assertTrue(general.nextLaunch().getBoolean(PendingContainerWipe.KEY))
    }

    @Test
    fun aRecordThatCouldNotBeWrittenEitherTime_isReportedAsNotOnTheDisk() {
        // The one state nothing gets out of by itself: the container can still be read, and no
        // launch knows it has to destroy it. Whoever shows the status must not promise a retry.
        val general = QueueingGeneralStore().apply { refusesDurableWrites = true }
        val wipe = PendingContainerWipe(general, sleep = {})

        val outcome = wipe.recorded { ContainerDestruction(filesGone = true, keyDeleted = false) }

        assertFalse(outcome.secretsGone)
        assertEquals(WipeRecord.UNRECORDED, outcome.record)
        assertFalse(outcome.finished)
        assertFalse(general.nextLaunch().getBoolean(PendingContainerWipe.KEY))
    }

    @Test
    fun anAttemptThatThrowsWhileTheRecordIsRefused_isReportedAsNotOnTheDiskToo() {
        // The record must be right even for an attempt that did not get to its end: a launch that
        // is told "recorded" would promise a retry that never comes.
        val general = QueueingGeneralStore().apply { refusesDurableWrites = true }
        val wipe = PendingContainerWipe(general, sleep = {})

        val outcome = wipe.recorded { throw IOException("deleteSharedPreferences failed") }

        assertFalse(outcome.secretsGone)
        assertEquals(WipeRecord.UNRECORDED, outcome.record)
    }

    @Test
    fun aRecordedWipeIsFinishedBeforeTheLaunchOpensAnything() {
        val (general, wipe) = launchWithAPendingWipe()
        var attempts = 0

        val unfinished = wipe.finishBeforeOpening {
            attempts++
            ContainerDestruction(filesGone = true, keyDeleted = true)
        }

        assertNull("the launch may open the store", unfinished)
        assertEquals(1, attempts)
        assertFalse("a finished wipe is not done again", wipe.isRecorded)
        assertFalse("and the next launch does not find a record either", general.nextLaunch().getBoolean(PendingContainerWipe.KEY, true))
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
        assertFalse("the record goes with the wipe it finished", general.nextLaunch().getBoolean(PendingContainerWipe.KEY, true))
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
        assertEquals("the record of it is on the disk, so the next launch tries again", WipeRecord.SETTLED, unfinished.record)
        assertEquals("one attempt and one after each wait, then the launch gives up for now", 4, attempts)
        assertEquals(listOf(150L, 400L, 1000L), waits)
        assertTrue("the next launch tries again", general.nextLaunch().getBoolean(PendingContainerWipe.KEY))
    }

    @Test
    fun aRecordThatCouldNotBeClearedKeepsTheLaunchOffTheDisk() {
        // The container is gone, but the disk still says it has to be destroyed. A launch that
        // opened a container now would have the next one delete everything saved into it.
        val waits = mutableListOf<Long>()
        val (general, wipe) = launchWithAPendingWipe(sleep = { waits += it })
        general.refusesClearingTheRecord = true
        var attempts = 0

        val unfinished = wipe.finishBeforeOpening {
            attempts++
            ContainerDestruction(filesGone = true, keyDeleted = true)
        }

        assertNotNull("the launch must not open a container while the disk still asks for a destruction", unfinished)
        assertTrue(unfinished!!.secretsGone)
        assertEquals(WipeRecord.STALE, unfinished.record)
        assertFalse(unfinished.finished)
        assertEquals("clearing the record is tried again after each wait", 4, attempts)
        assertEquals(listOf(150L, 400L, 1000L), waits)
        assertTrue("the next launch finds the record and tries again", general.nextLaunch().getBoolean(PendingContainerWipe.KEY))
        assertFalse(
            "which this process cannot see: the value in memory is the one the disk refused",
            wipe.isRecorded
        )
    }

    @Test
    fun onceTheDiskTakesTheWriteAgain_aNewLaunchClearsTheRecordAndProceeds() {
        val (general, wipe) = launchWithAPendingWipe(sleep = {})
        general.refusesClearingTheRecord = true
        assertNotNull(wipe.finishBeforeOpening { ContainerDestruction(filesGone = true, keyDeleted = true) })

        // The launch that could not clear the record has made up its mind and stays off the disk;
        // this process even believes the record is gone, because the refused write changed only
        // what is in memory. What matters is the next process, which reads the file.
        assertNull(
            "this process sees the value the disk refused, and has nothing left to do",
            wipe.finishBeforeOpening { throw AssertionError("the record is not there as far as this process knows") }
        )
        val nextProcess = general.nextLaunch()
        assertTrue("the file still carries the record", nextProcess.getBoolean(PendingContainerWipe.KEY))

        val nextLaunch = PendingContainerWipe(nextProcess, sleep = {})

        assertNull(
            "nothing is left to destroy, and the disk takes the write",
            nextLaunch.finishBeforeOpening { ContainerDestruction(filesGone = true, keyDeleted = true) }
        )
        assertFalse("so the launch after that finds no record", nextProcess.nextLaunch().getBoolean(PendingContainerWipe.KEY, true))
    }

    @Test
    fun anAttemptWhoseRecordKeepingBlowsUp_keepsTheLaunchOffTheDisk() {
        // Nothing is known about such an attempt: not whether the container can be read, not
        // whether a record of it exists. None of it may be taken for destroyed.
        val general = QueueingGeneralStore()
        general.putBooleanDurable(PendingContainerWipe.KEY, true)
        general.durableWritesThrow = true
        val wipe = PendingContainerWipe(general, delaysMs = listOf(150L), sleep = {})

        val unfinished = wipe.finishBeforeOpening { ContainerDestruction(filesGone = true, keyDeleted = true) }

        assertNotNull("a launch that could not even record the attempt must not open the container", unfinished)
        assertFalse(unfinished!!.secretsGone)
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

    // ---------------------------------------------------------------------------------------
    // Migration record-key ownership (resolved through SecretMigrationBridge until implemented)
    // ---------------------------------------------------------------------------------------

    @Test
    fun threeContainerWipeRecordKeysAreDistinctAndKeepTheirWireValues() {
        val legacy = SecretMigrationBridge.keyConstant()
        val newContainer = SecretMigrationBridge.newContainerWipeKey()
        val cleanup = SecretMigrationBridge.legacyCleanupKey()

        assertEquals("the old record key is a permanent wire value", "secret_container_wipe_pending", legacy)
        assertEquals("the new active container wipe key is separate", "secret_v2_container_wipe_pending", newContainer)
        assertEquals("the post-migration legacy cleanup key is separate", "secret_legacy_container_cleanup_pending", cleanup)
        assertTrue("all three record keys must differ", legacy != newContainer && legacy != cleanup && newContainer != cleanup)
    }

    @Test
    fun recordKeyIsolationWritesAndClearsOnlyItsOwnKey() {
        val legacyKey = SecretMigrationBridge.keyConstant()
        val newContainerKey = SecretMigrationBridge.newContainerWipeKey()
        val cleanupKey = SecretMigrationBridge.legacyCleanupKey()
        val general = QueueingGeneralStore()
        val keyWipe = SecretMigrationBridge.pendingWipe(general, legacyKey, sleep = {})
        val cleanupWipe = SecretMigrationBridge.pendingWipe(general, cleanupKey, sleep = {})
        val newWipe = SecretMigrationBridge.pendingWipe(general, newContainerKey, sleep = {})

        keyWipe.recorded { ContainerDestruction(filesGone = false, keyDeleted = false) }
        assertTrue(general.nextLaunch().getBoolean(legacyKey, false))
        assertFalse(general.nextLaunch().getBoolean(cleanupKey, false))
        assertFalse(general.nextLaunch().getBoolean(newContainerKey, false))

        cleanupWipe.recorded { ContainerDestruction(filesGone = true, keyDeleted = true) }
        assertTrue("the legacy record survives another key's wipe", general.nextLaunch().getBoolean(legacyKey, false))
        assertFalse("a finished cleanup clears its own record", general.nextLaunch().getBoolean(cleanupKey, true))
        assertFalse(general.nextLaunch().getBoolean(newContainerKey, false))

        newWipe.recorded { ContainerDestruction(filesGone = false, keyDeleted = false) }
        assertTrue(general.nextLaunch().getBoolean(legacyKey, false))
        assertFalse(general.nextLaunch().getBoolean(cleanupKey, false))
        assertTrue(general.nextLaunch().getBoolean(newContainerKey, false))

        keyWipe.recorded { ContainerDestruction(filesGone = true, keyDeleted = true) }
        assertFalse("the legacy record is cleared by its own key only", general.nextLaunch().getBoolean(legacyKey, true))
        assertFalse(general.nextLaunch().getBoolean(cleanupKey, false))
        assertTrue("another key's record is untouched", general.nextLaunch().getBoolean(newContainerKey, false))
    }

    @Test
    fun defaultConstructionStillUsesTheLegacyRecordKeyOnly() {
        val legacyKey = SecretMigrationBridge.keyConstant()
        val newContainerKey = SecretMigrationBridge.newContainerWipeKey()
        val cleanupKey = SecretMigrationBridge.legacyCleanupKey()
        val general = QueueingGeneralStore()
        val wipe = SecretMigrationBridge.pendingWipe(general, recordKey = null, sleep = {})

        val outcome = wipe.recorded { ContainerDestruction(filesGone = false, keyDeleted = false) }

        assertFalse(outcome.secretsGone)
        assertTrue(general.nextLaunch().getBoolean(legacyKey, false))
        assertFalse(general.nextLaunch().getBoolean(newContainerKey, false))
        assertFalse(general.nextLaunch().getBoolean(cleanupKey, false))
        assertTrue(wipe.isRecorded)
    }

    @Test
    fun finishBeforeOpeningOnlyConsumesItsOwnRecordKey() {
        val legacyKey = SecretMigrationBridge.keyConstant()
        val newContainerKey = SecretMigrationBridge.newContainerWipeKey()
        val cleanupKey = SecretMigrationBridge.legacyCleanupKey()
        val general = QueueingGeneralStore()
        general.putBooleanDurable(newContainerKey, true)
        general.putBooleanDurable(cleanupKey, true)
        val keyWipe = SecretMigrationBridge.pendingWipe(general, legacyKey, sleep = {})
        val cleanupWipe = SecretMigrationBridge.pendingWipe(general, cleanupKey, sleep = {})
        val newWipe = SecretMigrationBridge.pendingWipe(general, newContainerKey, sleep = {})

        var keyAttempts = 0
        assertNull(
            "the legacy wipe record is absent, so it must not react to other keys",
            keyWipe.finishBeforeOpening {
                keyAttempts++
                ContainerDestruction(filesGone = true, keyDeleted = true)
            }
        )
        assertEquals(0, keyAttempts)

        var newAttempts = 0
        assertNull(newWipe.finishBeforeOpening {
            newAttempts++
            ContainerDestruction(filesGone = true, keyDeleted = true)
        })
        assertEquals(1, newAttempts)
        assertFalse(general.nextLaunch().getBoolean(newContainerKey, true))
        assertTrue("the cleanup record is independent and survives", general.nextLaunch().getBoolean(cleanupKey, true))
        assertFalse(general.nextLaunch().getBoolean(legacyKey, false))

        var cleanupAttempts = 0
        assertNull(cleanupWipe.finishBeforeOpening {
            cleanupAttempts++
            ContainerDestruction(filesGone = true, keyDeleted = true)
        })
        assertEquals(1, cleanupAttempts)
        assertFalse(general.nextLaunch().getBoolean(cleanupKey, true))
        assertFalse(general.nextLaunch().getBoolean(legacyKey, false))
        assertFalse(general.nextLaunch().getBoolean(newContainerKey, false))
    }
}
