package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for the pure cold-start local-mirror staging machine and its effect-applying
 * coordinator: entry priority, staging, replacement, drop and replay rules.
 */
class LocalMirrorStartupStagingTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    /** Recording effects for [LocalMirrorStartupCoordinator]; every effect appends to [events]. */
    private class Effects {
        val events = mutableListOf<String>()
        val begin = mutableListOf<String>()
        val take = mutableListOf<String>()
        val release = mutableListOf<String>()
        val launch = mutableListOf<String>()
        val emit = mutableListOf<String>()

        fun coordinator(strings: AppStrings): LocalMirrorStartupCoordinator =
            LocalMirrorStartupCoordinator(
                strings = strings,
                registerSafRequest = { path ->
                    begin += path
                    events += "begin:$path"
                },
                takeSafGrant = { path ->
                    take += path
                    events += "take:$path"
                },
                releaseSafGrant = { path ->
                    release += path
                    events += "release:$path"
                },
                launchPick = { path, grantAlreadyTaken ->
                    launch += "$path:$grantAlreadyTaken"
                    events += "launch:$path:$grantAlreadyTaken"
                },
                emitReject = { message ->
                    emit += message
                    events += "emit:$message"
                }
            )
    }

    private fun snap(
        deferred: Boolean = true,
        settingsLoaded: Boolean = false,
        startupState: StartupRuntimeState = StartupRuntimeState.LOADING,
        isClearing: Boolean = false,
        configBackupBusy: Boolean = false,
        currentEpoch: Long = 0L,
        clearEpoch: Long = 0L,
        configuredPath: String = "",
        pendingNoteUnresolved: Boolean = false,
        startupResumePresent: Boolean = false
    ): LocalMirrorStartupSnapshot = LocalMirrorStartupSnapshot(
        deferred = deferred,
        settingsLoaded = settingsLoaded,
        startupState = startupState,
        isClearing = isClearing,
        configBackupBusy = configBackupBusy,
        currentEpoch = currentEpoch,
        clearEpoch = clearEpoch,
        configuredPath = configuredPath,
        pendingNoteUnresolved = pendingNoteUnresolved,
        startupResumePresent = startupResumePresent
    )

    /** Combines the clear-all generation and account generation into one library epoch value. */
    private fun epochOf(clearEpoch: Long, accountEpoch: Long): Long =
        (clearEpoch shl 32) or (accountEpoch and 0xFFFF_FFFFL)

    @Test
    fun coldStartPickIsStagedWithoutPreparingClearingOrPersisting() {
        listOf(chinese, english).forEach { strings ->
            val effects = Effects()
            val coordinator = effects.coordinator(strings)

            val decision = coordinator.onPick("  content://picked/tree  ", snap())

            assertEquals(
                LocalMirrorStartupDecision.Stage(
                    path = "content://picked/tree",
                    takeSafGrant = true,
                    releaseAbandonedPath = null
                ),
                decision
            )
            assertFalse(decision is LocalMirrorStartupDecision.Reject)
            assertEquals(
                listOf("begin:content://picked/tree", "take:content://picked/tree"),
                effects.events
            )
            assertEquals(listOf("content://picked/tree"), effects.begin)
            assertEquals(listOf("content://picked/tree"), effects.take)
            assertTrue(effects.emit.isEmpty())
            assertTrue(effects.launch.isEmpty())
            assertTrue(effects.release.isEmpty())
            assertEquals("content://picked/tree", coordinator.pendingPath)
            assertFalse(coordinator.observedClear)
            assertFalse(effects.emit.contains(strings[R.string.startup_ui_preparing]))
            assertFalse(effects.emit.contains(strings[R.string.viewmodel_clearing_in_progress]))
        }
    }

    @Test
    fun stageRequiresDeferredUnloadedContentUriWhileOpenGateProceeds() {
        val strings = chinese
        val preparing = strings[R.string.startup_ui_preparing]

        // 1) The reversed window is stageable too: READY while settings are still unloaded.
        val effects = Effects()
        val coordinator = effects.coordinator(strings)
        val first = coordinator.onPick(
            "content://picked/tree",
            snap(startupState = StartupRuntimeState.READY, settingsLoaded = false)
        )
        assertEquals(LocalMirrorStartupDecision.Stage("content://picked/tree", true, null), first)
        assertEquals("content://picked/tree", coordinator.pendingPath)
        val takeAfterFirst = effects.take.toList()

        // 2) A blank pick in the same window is rejected with the preparing wording and takes nothing.
        val blank = coordinator.onPick(
            "",
            snap(startupState = StartupRuntimeState.READY, settingsLoaded = false)
        )
        assertEquals(LocalMirrorStartupDecision.Reject(preparing, null), blank)
        assertEquals(takeAfterFirst, effects.take)
        assertEquals("content://picked/tree", coordinator.pendingPath)

        // 3) A direct folder path in the same window is rejected with the preparing wording too.
        val direct = coordinator.onPick(
            "/storage/emulated/0/Zotero",
            snap(startupState = StartupRuntimeState.READY, settingsLoaded = false)
        )
        assertEquals(LocalMirrorStartupDecision.Reject(preparing, null), direct)
        assertEquals(takeAfterFirst, effects.take)
        assertEquals("content://picked/tree", coordinator.pendingPath)

        // 4) Once settings are loaded the open gate proceeds and the coordinator itself takes nothing.
        val openEffects = Effects()
        val openCoordinator = openEffects.coordinator(strings)
        val proceed = openCoordinator.onPick(
            "content://x",
            snap(settingsLoaded = true, startupState = StartupRuntimeState.LOADING)
        )
        assertEquals(LocalMirrorStartupDecision.Proceed("content://x", null), proceed)
        assertEquals(listOf("launch:content://x:false"), openEffects.events)
        assertTrue(openEffects.take.isEmpty())
        assertNull(openCoordinator.pendingPath)

        // 5) A non-deferred run keeps the open-gate behaviour even before settings load.
        val legacyEffects = Effects()
        val legacyCoordinator = legacyEffects.coordinator(strings)
        val legacy = legacyCoordinator.onPick(
            "content://picked/tree",
            snap(deferred = false, settingsLoaded = false, startupState = StartupRuntimeState.READY)
        )
        assertEquals(LocalMirrorStartupDecision.Proceed("content://picked/tree", null), legacy)
        assertEquals(listOf("launch:content://picked/tree:false"), legacyEffects.events)
        assertTrue(legacyEffects.take.isEmpty())

        // 6) A failed startup keeps its own wording even when settings are loaded.
        val failedEffects = Effects()
        val failedCoordinator = failedEffects.coordinator(strings)
        val failed = failedCoordinator.onPick(
            "content://picked/tree",
            snap(deferred = true, settingsLoaded = true, startupState = StartupRuntimeState.FAILED)
        )
        assertEquals(
            LocalMirrorStartupDecision.Reject(strings[R.string.viewmodel_startup_load_failed], null),
            failed
        )
        assertTrue(failedEffects.take.isEmpty())
        assertNull(failedCoordinator.pendingPath)
    }

    @Test
    fun writeBlockPriorityMatchesStartupGatePolicyInBothLanguages() {
        val states = listOf(
            StartupRuntimeState.LOADING,
            StartupRuntimeState.READY,
            StartupRuntimeState.FAILED
        )
        listOf(chinese, english).forEach { strings ->
            val clearing = strings[R.string.viewmodel_clearing_in_progress]
            val preparing = strings[R.string.startup_ui_preparing]
            var combinations = 0
            listOf(false, true).forEach { deferred ->
                listOf(false, true).forEach { settingsLoaded ->
                    states.forEach { state ->
                        listOf(false, true).forEach { isClearing ->
                            listOf(false, true).forEach { configBackupBusy ->
                                combinations++
                                val expected = StartupGatePolicy.writeBlockReason(
                                    deferred = deferred,
                                    settingsLoaded = settingsLoaded,
                                    state = state,
                                    isClearing = isClearing,
                                    configBackupBusy = configBackupBusy,
                                    strings = strings,
                                    clearAllNoteUnresolved = false
                                )
                                val effects = Effects()
                                val coordinator = effects.coordinator(strings)
                                val decision = coordinator.onPick(
                                    "content://picked/tree",
                                    snap(
                                        deferred = deferred,
                                        settingsLoaded = settingsLoaded,
                                        startupState = state,
                                        isClearing = isClearing,
                                        configBackupBusy = configBackupBusy
                                    )
                                )
                                val soleDeferredBlock = deferred && !settingsLoaded &&
                                    state != StartupRuntimeState.FAILED &&
                                    !isClearing && !configBackupBusy
                                if (expected == null) {
                                    assertEquals(
                                        LocalMirrorStartupDecision.Proceed("content://picked/tree", null),
                                        decision
                                    )
                                    assertTrue(effects.emit.isEmpty())
                                    assertTrue(effects.take.isEmpty())
                                    assertEquals(
                                        listOf("launch:content://picked/tree:false"),
                                        effects.events
                                    )
                                    assertNull(coordinator.pendingPath)
                                } else if (soleDeferredBlock) {
                                    assertEquals(
                                        LocalMirrorStartupDecision.Stage("content://picked/tree", true, null),
                                        decision
                                    )
                                    assertTrue(effects.emit.isEmpty())
                                    assertEquals(listOf("content://picked/tree"), effects.begin)
                                    assertEquals(listOf("content://picked/tree"), effects.take)
                                    assertFalse(expected == clearing)
                                    assertEquals(preparing, expected)
                                    assertEquals("content://picked/tree", coordinator.pendingPath)
                                } else {
                                    assertEquals(
                                        LocalMirrorStartupDecision.Reject(expected, null),
                                        decision
                                    )
                                    assertEquals(listOf(expected), effects.emit)
                                    assertTrue(effects.take.isEmpty())
                                    assertTrue(effects.launch.isEmpty())
                                    assertTrue(effects.begin.isEmpty())
                                    assertNull(coordinator.pendingPath)
                                }
                            }
                        }
                    }
                }
            }
            assertEquals(48, combinations)
        }
    }

    @Test
    fun latestStagedPickWinsAndReplacedGrantFollowsP28Protection() {
        val strings = chinese
        val a = "content://picked/a"
        val b = "content://picked/b"
        val c = "content://picked/c"
        val d = "content://picked/d"

        // 1) A newer staged pick replaces the previous one and releases only the abandoned grant.
        val effects = Effects()
        val coordinator = effects.coordinator(strings)
        val first = coordinator.onPick(a, snap(configuredPath = ""))
        assertEquals(LocalMirrorStartupDecision.Stage(a, true, null), first)
        val second = coordinator.onPick(b, snap(configuredPath = ""))
        assertEquals(LocalMirrorStartupDecision.Stage(b, true, a), second)
        assertEquals(
            listOf("begin:$a", "take:$a", "begin:$b", "take:$b", "release:$a"),
            effects.events
        )
        assertEquals(b, coordinator.pendingPath)
        assertEquals(listOf(a), effects.release)

        // 2) Re-staging the same URI protects the shared grant: nothing is released.
        val eventsAfterSecond = effects.events.toList()
        val third = coordinator.onPick(b, snap(configuredPath = ""))
        assertEquals(LocalMirrorStartupDecision.Stage(b, true, null), third)
        assertEquals(listOf(a), effects.release)
        assertEquals(eventsAfterSecond + listOf("begin:$b", "take:$b"), effects.events)
        assertEquals(b, coordinator.pendingPath)

        // 3) A fresh coordinator with configuredPath = C protects C when D replaces it.
        val other = Effects()
        val secondCoordinator = other.coordinator(strings)
        val stageC = secondCoordinator.onPick(c, snap(configuredPath = c))
        assertEquals(LocalMirrorStartupDecision.Stage(c, true, null), stageC)
        val stageD = secondCoordinator.onPick(d, snap(configuredPath = c))
        assertEquals(LocalMirrorStartupDecision.Stage(d, true, null), stageD)
        assertTrue(other.release.isEmpty())
        assertEquals(listOf("begin:$c", "take:$c", "begin:$d", "take:$d"), other.events)

        // 4) Loading replays the surviving pick once with the stored grant flag and current epoch.
        val replay = secondCoordinator.onLifecycle(
            snap(settingsLoaded = true, startupState = StartupRuntimeState.READY, configuredPath = c)
        )
        assertEquals(LocalMirrorStartupDecision.Replay(d, grantTaken = true, epoch = 0L), replay)
        assertEquals("launch:$d:true", other.events.last())
        assertEquals(listOf("$d:true"), other.launch)
        assertNull(
            secondCoordinator.onLifecycle(
                snap(settingsLoaded = true, startupState = StartupRuntimeState.READY, configuredPath = c)
            )
        )
        assertEquals(1, other.launch.size)
    }

    @Test
    fun replayWaitsUntilLoadedAndAllowsLoadingStateAndTransientBackupBusy() {
        val strings = chinese
        val a = "content://picked/a"
        val b = "content://picked/b"

        // 1) Before settings are loaded a staged pick stays pending and nothing replays.
        val effects = Effects()
        val coordinator = effects.coordinator(strings)
        assertEquals(LocalMirrorStartupDecision.Stage(a, true, null), coordinator.onPick(a, snap()))
        assertEquals(listOf("begin:$a", "take:$a"), effects.events)
        assertNull(
            coordinator.onLifecycle(snap(settingsLoaded = false, startupState = StartupRuntimeState.READY))
        )
        assertEquals(a, coordinator.pendingPath)
        assertTrue(effects.launch.isEmpty())
        assertEquals(listOf("begin:$a", "take:$a"), effects.events)

        // 2) The LOADING window with settingsLoaded=true is a legal replay slot (READY is not required).
        effects.events.clear()
        val replay = coordinator.onLifecycle(
            snap(settingsLoaded = true, startupState = StartupRuntimeState.LOADING)
        )
        assertEquals(LocalMirrorStartupDecision.Replay(a, grantTaken = true, epoch = 0L), replay)
        assertEquals(listOf("launch:$a:true"), effects.events)
        assertEquals(listOf("$a:true"), effects.launch)
        assertEquals(listOf(a), effects.take)
        assertNull(coordinator.pendingPath)

        // 3) The same snapshot again does not replay twice.
        assertNull(
            coordinator.onLifecycle(snap(settingsLoaded = true, startupState = StartupRuntimeState.LOADING))
        )
        assertEquals(1, effects.launch.size)
        assertEquals(listOf("launch:$a:true"), effects.events)

        // 4) A config backup in progress keeps a fresh staged pick pending and launches nothing.
        val busyEffects = Effects()
        val busyCoordinator = busyEffects.coordinator(strings)
        assertEquals(LocalMirrorStartupDecision.Stage(b, true, null), busyCoordinator.onPick(b, snap()))
        assertNull(
            busyCoordinator.onLifecycle(
                snap(
                    settingsLoaded = true,
                    startupState = StartupRuntimeState.READY,
                    configBackupBusy = true
                )
            )
        )
        assertEquals(b, busyCoordinator.pendingPath)
        assertTrue(busyEffects.launch.isEmpty())

        // 5) Clearing the backup flag replays the retained pick.
        val replayed = busyCoordinator.onLifecycle(
            snap(
                settingsLoaded = true,
                startupState = StartupRuntimeState.READY,
                configBackupBusy = false
            )
        )
        assertEquals(LocalMirrorStartupDecision.Replay(b, grantTaken = true, epoch = 0L), replayed)
        assertEquals(listOf("$b:true"), busyEffects.launch)
    }

    @Test
    fun startupFailureDropsStagedPickWithP28ReleaseAndNeverReplays() {
        val strings = chinese
        val a = "content://picked/a"
        val b = "content://picked/b"
        val failed = strings[R.string.viewmodel_startup_load_failed]

        // 1) A startup failure drops the staged pick and releases its grant when it is not configured.
        val effects = Effects()
        val coordinator = effects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            coordinator.onPick(a, snap(configuredPath = ""))
        )
        val dropped = coordinator.onLifecycle(
            snap(startupState = StartupRuntimeState.FAILED, settingsLoaded = false)
        )
        assertEquals(
            LocalMirrorStartupDecision.DropAndRelease(
                droppedPath = a,
                releaseSafPath = a,
                reason = LocalMirrorStartupDropReason.STARTUP_FAILED
            ),
            dropped
        )
        assertEquals(listOf("begin:$a", "take:$a", "release:$a"), effects.events)
        assertNull(coordinator.pendingPath)
        assertFalse(coordinator.observedClear)

        // 2) After the failure drop a later load never replays the dropped pick.
        assertNull(
            coordinator.onLifecycle(
                snap(startupState = StartupRuntimeState.LOADING, settingsLoaded = false)
            )
        )
        assertNull(
            coordinator.onLifecycle(
                snap(startupState = StartupRuntimeState.READY, settingsLoaded = true)
            )
        )
        assertTrue(effects.launch.isEmpty())
        assertEquals(listOf("begin:$a", "take:$a", "release:$a"), effects.events)

        // 3) On a fresh coordinator a FAILED entry is rejected with the failure wording and takes nothing.
        val failedEffects = Effects()
        val failedCoordinator = failedEffects.coordinator(strings)
        val rejected = failedCoordinator.onPick(
            b,
            snap(startupState = StartupRuntimeState.FAILED, settingsLoaded = false)
        )
        assertEquals(LocalMirrorStartupDecision.Reject(failed, null), rejected)
        assertEquals(listOf(failed), failedEffects.emit)
        assertTrue(failedEffects.take.isEmpty())
        assertNull(failedCoordinator.pendingPath)

        // 4) A staged URI that is the configured folder is dropped without releasing its live grant.
        val configuredEffects = Effects()
        val configuredCoordinator = configuredEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            configuredCoordinator.onPick(a, snap(configuredPath = a))
        )
        val protectedDrop = configuredCoordinator.onLifecycle(
            snap(
                startupState = StartupRuntimeState.FAILED,
                settingsLoaded = false,
                configuredPath = a
            )
        )
        assertEquals(
            LocalMirrorStartupDecision.DropAndRelease(
                droppedPath = a,
                releaseSafPath = null,
                reason = LocalMirrorStartupDropReason.STARTUP_FAILED
            ),
            protectedDrop
        )
        assertTrue(configuredEffects.release.isEmpty())
        assertEquals(listOf("begin:$a", "take:$a"), configuredEffects.events)
    }

    @Test
    fun clearingAndRecoveryFlagsDropStagedPickWithReleaseAndSuppressReplay() {
        val strings = chinese
        val a = "content://picked/a"
        val b = "content://picked/b"
        val c = "content://picked/c"
        val d = "content://picked/d"
        val configured = "content://configured/other"

        // 1) Observing a clear drops the staged pick, releases its non-configured grant and records the clear.
        val effects = Effects()
        val coordinator = effects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            coordinator.onPick(a, snap(configuredPath = configured))
        )
        val dropped = coordinator.onLifecycle(snap(isClearing = true, configuredPath = configured))
        assertEquals(
            LocalMirrorStartupDecision.DropAndRelease(
                a,
                releaseSafPath = a,
                reason = LocalMirrorStartupDropReason.CLEARING
            ),
            dropped
        )
        assertEquals(listOf(a), effects.release)
        assertEquals(listOf("begin:$a", "take:$a", "release:$a"), effects.events)
        assertNull(coordinator.pendingPath)
        assertTrue(coordinator.observedClear)

        // 2) A later loaded lifecycle cannot replay the dropped pick.
        assertNull(
            coordinator.onLifecycle(
                snap(
                    settingsLoaded = true,
                    startupState = StartupRuntimeState.READY,
                    configuredPath = configured
                )
            )
        )
        assertTrue(effects.launch.isEmpty())

        // 3) An unresolved clear note is treated as clearing too and releases its grant.
        val noteEffects = Effects()
        val noteCoordinator = noteEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(b, true, null),
            noteCoordinator.onPick(b, snap(configuredPath = configured))
        )
        val noteDropped = noteCoordinator.onLifecycle(
            snap(
                pendingNoteUnresolved = true,
                isClearing = false,
                configuredPath = configured
            )
        )
        assertEquals(
            LocalMirrorStartupDecision.DropAndRelease(
                b,
                releaseSafPath = b,
                reason = LocalMirrorStartupDropReason.CLEARING
            ),
            noteDropped
        )
        assertEquals(listOf(b), noteEffects.release)

        // 4) A refused startup-resume clear (owed note + resume result) drops with its own reason and releases.
        val resumeEffects = Effects()
        val resumeCoordinator = resumeEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(c, true, null),
            resumeCoordinator.onPick(c, snap(configuredPath = configured))
        )
        val resumeDropped = resumeCoordinator.onLifecycle(
            snap(
                startupResumePresent = true,
                pendingNoteUnresolved = true,
                isClearing = false,
                settingsLoaded = false,
                configuredPath = configured
            )
        )
        assertEquals(
            LocalMirrorStartupDecision.DropAndRelease(
                c,
                releaseSafPath = c,
                reason = LocalMirrorStartupDropReason.STARTUP_RESUME_CLEAR
            ),
            resumeDropped
        )
        assertEquals(listOf(c), resumeEffects.release)
        assertNull(
            resumeCoordinator.onLifecycle(
                snap(
                    settingsLoaded = true,
                    startupState = StartupRuntimeState.READY,
                    configuredPath = configured
                )
            )
        )
        assertTrue(resumeEffects.launch.isEmpty())

        // 5) A staged pick that is the configured folder is protected from release on a clear drop.
        val protectedEffects = Effects()
        val protectedCoordinator = protectedEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            protectedCoordinator.onPick(a, snap(configuredPath = a))
        )
        val protectedDrop = protectedCoordinator.onLifecycle(
            snap(isClearing = true, configuredPath = a)
        )
        assertEquals(
            LocalMirrorStartupDecision.DropAndRelease(
                a,
                releaseSafPath = null,
                reason = LocalMirrorStartupDropReason.CLEARING
            ),
            protectedDrop
        )
        assertTrue(protectedEffects.release.isEmpty())

        // 6) While the clear note is unresolved a new pick is rejected with the existing note wording
        // and takes no grant; a completed startup resume (no running/pending clear) stages then replays.
        val pendingEffects = Effects()
        val pendingCoordinator = pendingEffects.coordinator(strings)
        val pendingReject = pendingCoordinator.onPick(
            d,
            snap(
                pendingNoteUnresolved = true,
                configuredPath = configured
            )
        )
        assertEquals(
            LocalMirrorStartupDecision.Reject(strings[R.string.viewmodel_clear_note_remains], null),
            pendingReject
        )
        assertTrue(pendingEffects.take.isEmpty())
        assertTrue(pendingEffects.release.isEmpty())
        assertEquals(listOf(strings[R.string.viewmodel_clear_note_remains]), pendingEffects.emit)

        val completedEffects = Effects()
        val completedCoordinator = completedEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(d, true, null),
            completedCoordinator.onPick(
                d,
                snap(
                    startupResumePresent = false,
                    pendingNoteUnresolved = false,
                    configuredPath = configured
                )
            )
        )
        assertEquals(
            LocalMirrorStartupDecision.Replay(d, grantTaken = true, epoch = 0L),
            completedCoordinator.onLifecycle(
                snap(
                    settingsLoaded = true,
                    startupState = StartupRuntimeState.READY,
                    configuredPath = configured
                )
            )
        )
        assertEquals(listOf("$d:true"), completedEffects.launch)
    }

    @Test
    fun clearEpochChangeDropsWithReleaseAndFreshPickAfterClearStagesThenReplays() {
        val strings = chinese
        val a = "content://picked/a"
        val b = "content://picked/b"
        val c0 = 1L
        val c1 = 2L
        val e0 = epochOf(c0, 0L)
        val e1 = epochOf(c1, 0L)
        val configured = "content://configured/other"

        // 1) A clear-all epoch change drops the staged pick, releases its grant and records the clear.
        val effects = Effects()
        val coordinator = effects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            coordinator.onPick(a, snap(currentEpoch = e0, clearEpoch = c0, configuredPath = configured))
        )
        val dropped = coordinator.onLifecycle(
            snap(
                currentEpoch = e1,
                clearEpoch = c1,
                settingsLoaded = false,
                startupState = StartupRuntimeState.LOADING,
                configuredPath = configured
            )
        )
        assertEquals(
            LocalMirrorStartupDecision.DropAndRelease(
                a,
                releaseSafPath = a,
                reason = LocalMirrorStartupDropReason.CLEAR_EPOCH_CHANGED
            ),
            dropped
        )
        assertEquals(listOf(a), effects.release)
        assertNull(coordinator.pendingPath)
        assertTrue(coordinator.observedClear)

        // 2) A fresh pick after the clear stages again and clears the observed-clear marker.
        val staged = coordinator.onPick(
            b,
            snap(
                currentEpoch = e1,
                clearEpoch = c1,
                settingsLoaded = false,
                startupState = StartupRuntimeState.LOADING,
                configuredPath = configured
            )
        )
        assertEquals(LocalMirrorStartupDecision.Stage(b, true, null), staged)
        assertFalse(coordinator.observedClear)
        assertEquals(b, coordinator.pendingPath)

        // 3) Once settings load, the post-clear pick replays with the new epoch.
        val replay = coordinator.onLifecycle(
            snap(
                currentEpoch = e1,
                clearEpoch = c1,
                settingsLoaded = true,
                startupState = StartupRuntimeState.READY,
                configuredPath = configured
            )
        )
        assertEquals(LocalMirrorStartupDecision.Replay(b, grantTaken = true, epoch = e1), replay)
        assertEquals(listOf("$b:true"), effects.launch)
        assertEquals("launch:$b:true", effects.events.last())

        // 4) A pick dropped by an observed clear never replays even when a loaded snapshot arrives later.
        val secondEffects = Effects()
        val secondCoordinator = secondEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            secondCoordinator.onPick(
                a,
                snap(currentEpoch = e0, clearEpoch = c0, configuredPath = configured)
            )
        )
        assertEquals(
            LocalMirrorStartupDecision.DropAndRelease(
                a,
                releaseSafPath = a,
                reason = LocalMirrorStartupDropReason.CLEARING
            ),
            secondCoordinator.onLifecycle(
                snap(
                    isClearing = true,
                    currentEpoch = e0,
                    clearEpoch = c0,
                    configuredPath = configured
                )
            )
        )
        assertEquals(listOf(a), secondEffects.release)
        assertNull(
            secondCoordinator.onLifecycle(
                snap(
                    settingsLoaded = true,
                    startupState = StartupRuntimeState.READY,
                    currentEpoch = e0,
                    clearEpoch = c0,
                    configuredPath = configured
                )
            )
        )
        assertTrue(secondEffects.launch.isEmpty())
    }

    @Test
    fun accountEpochChangeDropsWithP28ReleaseAndClearingTakesPriority() {
        val strings = chinese
        val a = "content://picked/a"
        val c0 = 1L
        val c1 = 2L
        val e0 = epochOf(c0, 0L)
        val e1 = epochOf(c0, 1L)
        val configured = "content://configured/other"

        // 1) An account switch drops the staged pick and releases its grant when it is not configured.
        val effects = Effects()
        val coordinator = effects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            coordinator.onPick(a, snap(currentEpoch = e0, clearEpoch = c0, configuredPath = configured))
        )
        val dropped = coordinator.onLifecycle(
            snap(
                currentEpoch = e1,
                clearEpoch = c0,
                settingsLoaded = false,
                configuredPath = configured
            )
        )
        assertEquals(
            LocalMirrorStartupDecision.DropAndRelease(
                a,
                releaseSafPath = a,
                reason = LocalMirrorStartupDropReason.ACCOUNT_EPOCH_CHANGED
            ),
            dropped
        )
        assertEquals(listOf(a), effects.release)
        assertNull(coordinator.pendingPath)
        assertFalse(coordinator.observedClear)
        assertNull(
            coordinator.onLifecycle(
                snap(
                    currentEpoch = e1,
                    clearEpoch = c0,
                    settingsLoaded = true,
                    startupState = StartupRuntimeState.READY,
                    configuredPath = configured
                )
            )
        )
        assertTrue(effects.launch.isEmpty())

        // 2) When the staged URI is the configured folder the account switch drop releases nothing.
        val configuredEffects = Effects()
        val configuredCoordinator = configuredEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            configuredCoordinator.onPick(
                a,
                snap(currentEpoch = e0, clearEpoch = c0, configuredPath = a)
            )
        )
        val protectedDrop = configuredCoordinator.onLifecycle(
            snap(
                currentEpoch = e1,
                clearEpoch = c0,
                settingsLoaded = false,
                configuredPath = a
            )
        )
        assertEquals(
            LocalMirrorStartupDecision.DropAndRelease(
                a,
                releaseSafPath = null,
                reason = LocalMirrorStartupDropReason.ACCOUNT_EPOCH_CHANGED
            ),
            protectedDrop
        )
        assertTrue(configuredEffects.release.isEmpty())

        // 3) A clearing snapshot wins over both epoch changes and releases the staged grant.
        val clearingEffects = Effects()
        val clearingCoordinator = clearingEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            clearingCoordinator.onPick(
                a,
                snap(currentEpoch = e0, clearEpoch = c0, configuredPath = configured)
            )
        )
        val clearingDrop = clearingCoordinator.onLifecycle(
            snap(
                isClearing = true,
                currentEpoch = e1,
                clearEpoch = c1,
                configuredPath = configured
            )
        )
        assertEquals(
            LocalMirrorStartupDecision.DropAndRelease(
                a,
                releaseSafPath = a,
                reason = LocalMirrorStartupDropReason.CLEARING
            ),
            clearingDrop
        )
        assertEquals(listOf(a), clearingEffects.release)
    }

    @Test
    fun rejectedPickReconcilesTaintedStagedStateWhileBackupBusyKeepsItPending() {
        val strings = chinese
        val a = "content://picked/a"
        val b = "content://picked/b"
        val configured = "content://configured/other"
        val clearing = strings[R.string.viewmodel_clearing_in_progress]
        val failed = strings[R.string.viewmodel_startup_load_failed]
        val backupBusy = strings[R.string.viewmodel_config_backup_in_progress]

        // 1) A clearing snapshot rejects the pick and releases the tainted staged grant.
        val clearingEffects = Effects()
        val clearingCoordinator = clearingEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            clearingCoordinator.onPick(a, snap(configuredPath = configured))
        )
        val clearingReject = clearingCoordinator.onPick(
            b,
            snap(isClearing = true, configuredPath = configured)
        )
        assertEquals(LocalMirrorStartupDecision.Reject(clearing, a), clearingReject)
        assertNull(clearingCoordinator.pendingPath)
        assertEquals(listOf(clearing), clearingEffects.emit)
        assertEquals(listOf(a), clearingEffects.take)
        assertEquals(listOf(a), clearingEffects.release)

        // 2) A failed snapshot rejects and releases the tainted staged grant when it is not configured.
        val failedEffects = Effects()
        val failedCoordinator = failedEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            failedCoordinator.onPick(a, snap(configuredPath = configured))
        )
        val failedReject = failedCoordinator.onPick(
            b,
            snap(
                startupState = StartupRuntimeState.FAILED,
                settingsLoaded = false,
                configuredPath = configured
            )
        )
        assertEquals(LocalMirrorStartupDecision.Reject(failed, a), failedReject)
        assertEquals(listOf(a), failedEffects.release)
        assertNull(failedCoordinator.pendingPath)
        assertEquals(listOf(a), failedEffects.take)
        assertEquals(listOf(failed), failedEffects.emit)

        // 3) A config backup in progress rejects the pick but leaves the staged entry pending and untouched.
        val busyEffects = Effects()
        val busyCoordinator = busyEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            busyCoordinator.onPick(a, snap(configuredPath = configured))
        )
        val busyReject = busyCoordinator.onPick(
            b,
            snap(
                settingsLoaded = true,
                startupState = StartupRuntimeState.LOADING,
                configBackupBusy = true,
                configuredPath = configured
            )
        )
        assertEquals(LocalMirrorStartupDecision.Reject(backupBusy, null), busyReject)
        assertEquals(a, busyCoordinator.pendingPath)
        assertTrue(busyEffects.launch.isEmpty())
        assertTrue(busyEffects.release.isEmpty())
        assertEquals(listOf(a), busyEffects.take)

        // 4) Once the backup finishes the retained pick replays.
        val replay = busyCoordinator.onLifecycle(
            snap(
                settingsLoaded = true,
                startupState = StartupRuntimeState.READY,
                configBackupBusy = false,
                configuredPath = configured
            )
        )
        assertEquals(LocalMirrorStartupDecision.Replay(a, grantTaken = true, epoch = 0L), replay)
        assertEquals(listOf("$a:true"), busyEffects.launch)
    }

    @Test
    fun openGatePickSupersedesStagedPickWithNewerRequestProtectionAndReplayIsSilent() {
        val strings = chinese
        val a = "content://picked/a"
        val b = "content://picked/b"
        val configured = "content://configured/other"

        // 1) An open-gate pick supersedes a staged pick for a different URI: release the old grant, then launch.
        val effects = Effects()
        val coordinator = effects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            coordinator.onPick(a, snap(configuredPath = ""))
        )
        val proceed = coordinator.onPick(
            b,
            snap(settingsLoaded = true, startupState = StartupRuntimeState.READY, configuredPath = "")
        )
        assertEquals(LocalMirrorStartupDecision.Proceed(b, releaseAbandonedPath = a), proceed)
        assertEquals(
            listOf("begin:$a", "take:$a", "release:$a", "launch:$b:false"),
            effects.events
        )
        assertNull(coordinator.pendingPath)

        // 2) The same URI picked through the open gate protects the staged shared grant.
        val sameEffects = Effects()
        val sameCoordinator = sameEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            sameCoordinator.onPick(a, snap(configuredPath = ""))
        )
        val sameProceed = sameCoordinator.onPick(
            a,
            snap(settingsLoaded = true, startupState = StartupRuntimeState.READY, configuredPath = "")
        )
        assertEquals(LocalMirrorStartupDecision.Proceed(a, releaseAbandonedPath = null), sameProceed)
        assertTrue(sameEffects.release.isEmpty())

        // 3) A blank pick has no newer path, yet the configured folder still protects the staged grant.
        val blankEffects = Effects()
        val blankCoordinator = blankEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            blankCoordinator.onPick(a, snap(configuredPath = a))
        )
        val blankProceed = blankCoordinator.onPick(
            "   ",
            snap(settingsLoaded = true, startupState = StartupRuntimeState.READY, configuredPath = a)
        )
        assertEquals(LocalMirrorStartupDecision.Proceed("", releaseAbandonedPath = null), blankProceed)
        assertTrue(blankEffects.release.isEmpty())

        // 4) Replay is silent: it launches once with grantAlreadyTaken=true and never re-takes, releases or emits.
        val replayEffects = Effects()
        val replayCoordinator = replayEffects.coordinator(strings)
        assertEquals(
            LocalMirrorStartupDecision.Stage(a, true, null),
            replayCoordinator.onPick(a, snap(configuredPath = configured))
        )
        val replay = replayCoordinator.onLifecycle(
            snap(settingsLoaded = true, startupState = StartupRuntimeState.READY, configuredPath = configured)
        )
        assertEquals(LocalMirrorStartupDecision.Replay(a, grantTaken = true, epoch = 0L), replay)
        assertEquals(listOf("$a:true"), replayEffects.launch)
        assertEquals(listOf(a), replayEffects.take)
        assertTrue(replayEffects.release.isEmpty())
        assertTrue(replayEffects.emit.isEmpty())
        assertFalse(replayEffects.emit.contains(strings[R.string.viewmodel_local_folder_connected]))
        assertFalse(replayEffects.emit.contains(strings[R.string.startup_ui_preparing]))
        assertFalse(replayEffects.emit.contains(strings[R.string.viewmodel_clearing_in_progress]))
        assertEquals(listOf("begin:$a", "take:$a", "launch:$a:true"), replayEffects.events)
        assertNull(
            replayCoordinator.onLifecycle(
                snap(settingsLoaded = true, startupState = StartupRuntimeState.READY, configuredPath = configured)
            )
        )
        assertEquals(listOf("$a:true"), replayEffects.launch)
    }
}
