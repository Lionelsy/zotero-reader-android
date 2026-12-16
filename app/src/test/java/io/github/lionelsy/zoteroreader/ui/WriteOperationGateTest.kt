package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WriteOperationGateTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Test
    fun clearingTakesPriorityOverAConfigBackup() {
        assertEquals(
            chinese[R.string.viewmodel_clearing_in_progress],
            WriteOperationGate.blockReason(
                isClearing = true,
                configBackupBusy = true,
                strings = chinese
            )
        )
        assertEquals(
            english[R.string.viewmodel_clearing_in_progress],
            WriteOperationGate.blockReason(
                isClearing = true,
                configBackupBusy = true,
                strings = english
            )
        )
        assertEquals(
            chinese[R.string.viewmodel_clearing_in_progress],
            WriteOperationGate.blockReason(
                isClearing = true,
                configBackupBusy = false,
                strings = chinese
            )
        )
    }

    @Test
    fun configBackupBusyIsRefusedWithItsOwnMessage() {
        assertEquals(
            chinese[R.string.viewmodel_config_backup_in_progress],
            WriteOperationGate.blockReason(
                isClearing = false,
                configBackupBusy = true,
                strings = chinese
            )
        )
        assertEquals(
            english[R.string.viewmodel_config_backup_in_progress],
            WriteOperationGate.blockReason(
                isClearing = false,
                configBackupBusy = true,
                strings = english
            )
        )
    }

    @Test
    fun neitherBusyStateAllowsTheAction() {
        assertNull(
            WriteOperationGate.blockReason(
                isClearing = false,
                configBackupBusy = false,
                strings = chinese
            )
        )
    }
}
