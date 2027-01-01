package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.sync.ClearAllDataController
import io.github.lionelsy.zoteroreader.sync.ClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.ClearAllPendingMarker
import io.github.lionelsy.zoteroreader.sync.ClearAllStart
import io.github.lionelsy.zoteroreader.sync.ClearAllWipeOutcome
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.asClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundWorkTracker
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for the runtime wiring seam that resolves the transfer coordinator,
 * maintenance gate, clear-all owner and sync controller for each view-model construction mode.
 *
 * Every application lookup is a lambda so these tests never need a real application object:
 * injected services must resolve to exactly those services without calling any application
 * lambda, while legacy and deferred construction fall back only where the frozen wiring allows.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelRuntimeWiringTest {

    private class FakeMarker : ClearAllPendingMarker {
        override val isSet: Boolean get() = false
        override fun mark(): Boolean = true
        override fun clear(): Boolean = true
    }

    private class FakeOwner : ClearAllDataOwner {
        private val running = MutableStateFlow(false)
        override val isRunning: StateFlow<Boolean> = running
        private val unresolved = MutableStateFlow(false)
        override val pendingNoteUnresolved: StateFlow<Boolean> = unresolved
        private val resumeResult = MutableStateFlow<ClearAllStart?>(null)
        override val startupResumeResult: StateFlow<ClearAllStart?> = resumeResult

        override fun start(stopWriters: suspend () -> Unit): ClearAllStart = ClearAllStart.STARTED
        override fun takeUnreportedOutcome(): ClearAllWipeOutcome? = null
    }

    /** Application lookups that fail loudly if injected services ever touch them. */
    private class ThrowingApplicationProbe {
        var coordinatorCalls = 0
        var clearAllOwnerCalls = 0
        var syncControllerCalls = 0

        val coordinator: () -> PdfTransferCoordinator? = {
            coordinatorCalls++
            throw AssertionError("application transfer coordinator must not be read for injected services")
        }
        val clearAllOwner: () -> ClearAllDataOwner? = {
            clearAllOwnerCalls++
            throw AssertionError("application clear-all owner must not be read for injected services")
        }
        val syncController: () -> SyncController? = {
            syncControllerCalls++
            throw AssertionError("application sync controller must not be read for injected services")
        }
    }

    private class CountingApplicationProbe(
        val coordinatorInstance: PdfTransferCoordinator,
        val ownerInstance: ClearAllDataOwner,
        val syncInstance: SyncController
    ) {
        var coordinatorCalls = 0
        var clearAllOwnerCalls = 0
        var syncControllerCalls = 0

        val coordinator: () -> PdfTransferCoordinator? = { coordinatorCalls++; coordinatorInstance }
        val clearAllOwner: () -> ClearAllDataOwner? = { clearAllOwnerCalls++; ownerInstance }
        val syncController: () -> SyncController? = { syncControllerCalls++; syncInstance }
    }

    private fun newController(scope: CoroutineScope): ClearAllDataController =
        ClearAllDataController(
            scope = scope,
            pending = FakeMarker(),
            wipe = { ClearAllWipeOutcome() }
        )

    private fun newCoordinator(scope: CoroutineScope, gate: MaintenanceGate): PdfTransferCoordinator =
        PdfTransferCoordinator(
            scope = scope,
            maintenanceGate = gate,
            workTracker = ForegroundWorkTracker()
        )

    private fun newSyncController(scope: CoroutineScope): SyncController =
        SyncController(syncLibrary = { _ -> Result.success(Unit) }, scope = scope)

    @Test
    fun injectedServicesResolveToInjectedCoordinatorGateAndOwnerWithoutTouchingApplication() = runTest {
        val gate = MaintenanceGate()
        val coordinator = newCoordinator(backgroundScope, gate)
        val controller = newController(backgroundScope)
        val services = MainViewModelRuntimeServices(
            transferCoordinator = coordinator,
            maintenanceGate = gate,
            clearAllData = controller
        )
        val app = ThrowingApplicationProbe()
        val wiring = MainViewModelRuntimeWiring(
            deferredRuntime = false,
            runtimeServices = services,
            applicationCoordinator = app.coordinator,
            applicationClearAllOwner = app.clearAllOwner,
            applicationSyncController = app.syncController
        )

        assertSame(coordinator, wiring.explicitCoordinator)
        assertSame(coordinator, wiring.apiCoordinator)
        assertSame(gate, wiring.maintenanceGate)
        assertFalse("injected services are not the legacy application runtime", wiring.usesLegacyApplicationRuntime)
        assertNull("a missing sync controller must stay null", wiring.syncControllerOrNull)

        val expectedOwner = controller.asClearAllDataOwner()
        val owner = wiring.handoffOwner
        assertNotNull("injected services must hand off the injected clear-all controller", owner)
        val resolvedOwner = owner!!
        assertSame(expectedOwner.isRunning, resolvedOwner.isRunning)
        assertSame(expectedOwner.pendingNoteUnresolved, resolvedOwner.pendingNoteUnresolved)
        assertSame(expectedOwner.startupResumeResult, resolvedOwner.startupResumeResult)

        val ownerOrNull = wiring.clearAllOwnerOrNull
        assertNotNull("the injected clear-all controller must also appear as the nullable owner", ownerOrNull)
        assertSame(expectedOwner.isRunning, ownerOrNull!!.isRunning)

        assertEquals("injected services must not read the application coordinator", 0, app.coordinatorCalls)
        assertEquals("injected services must not read the application clear-all owner", 0, app.clearAllOwnerCalls)
        assertEquals("injected services must not read the application sync controller", 0, app.syncControllerCalls)
    }

    @Test
    fun legacyDirectConstructionKeepsTheExplicitBypassAndFallsBackToApplicationOnlyForApiGetters() = runTest {
        val appOwner = FakeOwner()
        val appCoordinator = newCoordinator(backgroundScope, MaintenanceGate())
        val appSync = newSyncController(backgroundScope)
        val app = CountingApplicationProbe(appCoordinator, appOwner, appSync)
        val wiring = MainViewModelRuntimeWiring(
            deferredRuntime = false,
            runtimeServices = null,
            applicationCoordinator = app.coordinator,
            applicationClearAllOwner = app.clearAllOwner,
            applicationSyncController = app.syncController
        )

        assertNull("legacy direct construction must keep explicit callers on the synchronous path", wiring.explicitCoordinator)
        assertNull("legacy direct construction has no maintenance gate", wiring.maintenanceGate)
        assertEquals("explicit construction must not read the application coordinator", 0, app.coordinatorCalls)
        assertEquals("explicit construction must not read the application clear-all owner", 0, app.clearAllOwnerCalls)
        assertEquals("explicit construction must not read the application sync controller", 0, app.syncControllerCalls)

        assertTrue(wiring.usesLegacyApplicationRuntime)
        assertSame(appOwner, wiring.handoffOwner)
        assertEquals("the clear-all hand-off falls back to the application owner", 1, app.clearAllOwnerCalls)
        assertEquals(0, app.coordinatorCalls)
        assertEquals(0, app.syncControllerCalls)

        assertSame(appCoordinator, wiring.apiCoordinator)
        assertEquals("the public coordinator getter falls back to the application coordinator", 1, app.coordinatorCalls)

        assertSame(appOwner, wiring.clearAllOwnerOrNull)
        assertEquals(2, app.clearAllOwnerCalls)

        assertSame(appSync, wiring.syncControllerOrNull)
        assertEquals("the sync getter falls back to the application sync controller", 1, app.syncControllerCalls)
    }

    @Test
    fun deferredRuntimeReturnsNoCoordinatorUntilBoundThenSwitchesToBound() = runTest {
        val appOwner = FakeOwner()
        val boundCoordinator = newCoordinator(backgroundScope, MaintenanceGate())
        val boundGate = MaintenanceGate()
        val boundOwner = FakeOwner()
        val boundSync = newSyncController(backgroundScope)

        var coordinatorSlot: PdfTransferCoordinator? = null
        var gateSlot: MaintenanceGate? = null
        var ownerSlot: ClearAllDataOwner? = null
        var syncSlot: SyncController? = null
        var appOwnerCalls = 0
        var appCoordinatorCalls = 0
        var appSyncCalls = 0

        val wiring = MainViewModelRuntimeWiring(
            deferredRuntime = true,
            runtimeServices = null,
            boundCoordinator = { coordinatorSlot },
            boundGate = { gateSlot },
            boundClearAllOwner = { ownerSlot },
            boundSyncController = { syncSlot },
            applicationCoordinator = {
                appCoordinatorCalls++
                throw AssertionError("a deferred runtime must not read the application coordinator")
            },
            applicationClearAllOwner = {
                appOwnerCalls++
                appOwner
            },
            applicationSyncController = {
                appSyncCalls++
                throw AssertionError("a deferred runtime must not read the application sync controller")
            }
        )

        assertNull(wiring.explicitCoordinator)
        assertNull(wiring.apiCoordinator)
        assertNull(wiring.maintenanceGate)
        assertNull(wiring.handoffOwner)
        assertNull(wiring.syncControllerOrNull)
        assertSame("the nullable owner still resolves the application owner before binding", appOwner, wiring.clearAllOwnerOrNull)
        assertEquals(1, appOwnerCalls)
        assertEquals(0, appCoordinatorCalls)
        assertEquals(0, appSyncCalls)

        coordinatorSlot = boundCoordinator
        gateSlot = boundGate
        ownerSlot = boundOwner
        syncSlot = boundSync

        assertSame(boundCoordinator, wiring.explicitCoordinator)
        assertSame(boundCoordinator, wiring.apiCoordinator)
        assertSame(boundGate, wiring.maintenanceGate)
        assertSame(boundOwner, wiring.clearAllOwnerOrNull)
        assertSame(boundSync, wiring.syncControllerOrNull)
        assertNull("deferred wired handoffOwner stays null even after binding", wiring.handoffOwner)
        assertEquals("binding must not read the application owner again", 1, appOwnerCalls)
        assertEquals(0, appCoordinatorCalls)
        assertEquals(0, appSyncCalls)
    }

    @Test
    fun runtimeServicesCannotBeCombinedWithDeferredRuntime() {
        assertThrows(IllegalArgumentException::class.java) {
            MainViewModelRuntimeWiring(
                deferredRuntime = true,
                runtimeServices = MainViewModelRuntimeServices()
            )
        }
    }

    @Test
    fun injectedServicesNeverFallBackToApplicationWhenAFieldIsNull() {
        val app = ThrowingApplicationProbe()
        val wiring = MainViewModelRuntimeWiring(
            deferredRuntime = false,
            runtimeServices = MainViewModelRuntimeServices(),
            applicationCoordinator = app.coordinator,
            applicationClearAllOwner = app.clearAllOwner,
            applicationSyncController = app.syncController
        )

        assertNull(wiring.explicitCoordinator)
        assertNull(wiring.apiCoordinator)
        assertNull(wiring.maintenanceGate)
        assertNull(wiring.handoffOwner)
        assertNull(wiring.clearAllOwnerOrNull)
        assertNull(wiring.syncControllerOrNull)
        assertFalse(wiring.usesLegacyApplicationRuntime)

        assertEquals("an empty injected bundle must not read the application coordinator", 0, app.coordinatorCalls)
        assertEquals("an empty injected bundle must not read the application clear-all owner", 0, app.clearAllOwnerCalls)
        assertEquals("an empty injected bundle must not read the application sync controller", 0, app.syncControllerCalls)
    }

    @Test
    fun injectedServicesDoNotFallBackPerMissingField() = runTest {
        val gate = MaintenanceGate()
        val coordinator = newCoordinator(backgroundScope, gate)
        val controller = newController(backgroundScope)
        val app = ThrowingApplicationProbe()

        val ownerAndCoordinatorOnly = MainViewModelRuntimeWiring(
            deferredRuntime = false,
            runtimeServices = MainViewModelRuntimeServices(
                transferCoordinator = coordinator,
                clearAllData = controller
            ),
            applicationCoordinator = app.coordinator,
            applicationClearAllOwner = app.clearAllOwner,
            applicationSyncController = app.syncController
        )
        assertSame(coordinator, ownerAndCoordinatorOnly.explicitCoordinator)
        assertSame(coordinator, ownerAndCoordinatorOnly.apiCoordinator)
        assertNull("a missing maintenance gate must not fall back to the application", ownerAndCoordinatorOnly.maintenanceGate)
        val expectedOwner = controller.asClearAllDataOwner()
        val owner = ownerAndCoordinatorOnly.handoffOwner
        assertNotNull(owner)
        val resolvedOwner = owner!!
        assertSame(expectedOwner.isRunning, resolvedOwner.isRunning)
        val ownerOrNull = ownerAndCoordinatorOnly.clearAllOwnerOrNull
        assertNotNull(ownerOrNull)
        assertSame(expectedOwner.isRunning, ownerOrNull!!.isRunning)
        assertNull("a missing sync controller must not fall back to the application", ownerAndCoordinatorOnly.syncControllerOrNull)
        assertFalse(ownerAndCoordinatorOnly.usesLegacyApplicationRuntime)
        assertEquals(0, app.coordinatorCalls)
        assertEquals(0, app.clearAllOwnerCalls)
        assertEquals(0, app.syncControllerCalls)

        val gateOnly = MainViewModelRuntimeWiring(
            deferredRuntime = false,
            runtimeServices = MainViewModelRuntimeServices(maintenanceGate = gate),
            applicationCoordinator = app.coordinator,
            applicationClearAllOwner = app.clearAllOwner,
            applicationSyncController = app.syncController
        )
        assertNull(gateOnly.explicitCoordinator)
        assertNull(gateOnly.apiCoordinator)
        assertSame(gate, gateOnly.maintenanceGate)
        assertNull(gateOnly.handoffOwner)
        assertNull(gateOnly.clearAllOwnerOrNull)
        assertNull(gateOnly.syncControllerOrNull)
        assertFalse(gateOnly.usesLegacyApplicationRuntime)
        assertEquals(0, app.coordinatorCalls)
        assertEquals(0, app.clearAllOwnerCalls)
        assertEquals(0, app.syncControllerCalls)
    }
}
