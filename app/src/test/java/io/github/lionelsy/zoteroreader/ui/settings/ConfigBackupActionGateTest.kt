package io.github.lionelsy.zoteroreader.ui.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One config-backup action at a time. The card's own busy state does not survive an Activity
 * rebuild while the action does, so this gate is what keeps a second import or export from
 * overlapping the first.
 */
class ConfigBackupActionGateTest {

    @Test
    fun aSecondActionIsRefusedWhileTheFirstIsStillRunning() {
        val gate = ConfigBackupActionGate()

        assertTrue("the first action is admitted", gate.enter())
        assertFalse("one import or export at a time", gate.enter())
        assertFalse("still running: a third attempt is refused as well", gate.enter())
    }

    @Test
    fun anEndedActionFreesTheGateForTheNextOne() {
        val gate = ConfigBackupActionGate()
        gate.enter()

        gate.leave()

        assertTrue("the next action starts once the previous one has ended", gate.enter())
    }
}
