package io.github.lionelsy.zoteroreader.sync.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the foreground/background state machine that decides when the auto-sync
 * coordinator hears about foreground changes.
 *
 * The coordinator is a lazy dependency whose first access builds Keystore-backed preferences and
 * the sync graph, so before startup arms auto-sync nothing may trigger or cancel it. Two injected
 * lambdas append the callback names to an event list; only the first test also observes the
 * coordinator through a lazy, so the failure points at the callback that touched it.
 */
class AutoSyncForegroundLifecycleTest {

    private data class CoordinatorLog(var foregrounded: Int = 0, var cancels: Int = 0)

    private class Harness {
        val events: MutableList<String> = mutableListOf()
        val lifecycle = AutoSyncForegroundLifecycle(
            onAppForegrounded = { events += "foreground" },
            cancelPendingAutoSync = { events += "cancel" }
        )

        /** `S`: a normal Activity start that moves the app to the foreground. */
        fun start() = lifecycle.onActivityStarted(isChangingConfigurations = false)

        /** `Sc`: a configuration-change Activity start. */
        fun startForConfigChange() = lifecycle.onActivityStarted(isChangingConfigurations = true)

        /** `T`: a normal Activity stop that can move the app to the background. */
        fun stop() = lifecycle.onActivityStopped(isChangingConfigurations = false)

        /** `Tc`: a configuration-change Activity stop. */
        fun stopForConfigChange() = lifecycle.onActivityStopped(isChangingConfigurations = true)

        /** `R`: the startup runtime and settings snapshot are ready to arm auto-sync. */
        fun startupReady() = lifecycle.onAppStartupReadyForAutoSync()
    }

    private fun foregroundCount(events: List<String>): Int = events.count { it == "foreground" }

    private fun cancelCount(events: List<String>): Int = events.count { it == "cancel" }

    @Test
    fun leavingTheForegroundBeforeAutoSyncIsArmedNeverTouchesTheCoordinator() {
        val callbacks = mutableListOf<String>()
        val coordinator = lazy { CoordinatorLog() }
        val lifecycle = AutoSyncForegroundLifecycle(
            onAppForegrounded = {
                callbacks += "foreground"
                coordinator.value.foregrounded++
            },
            cancelPendingAutoSync = {
                callbacks += "cancel"
                coordinator.value.cancels++
            }
        )
        lifecycle.onActivityStarted(isChangingConfigurations = false)
        lifecycle.onActivityStopped(isChangingConfigurations = false)
        assertTrue(
            "startup is not ready; callbacks so far: $callbacks (leaving the foreground before " +
                "auto-sync is armed must call neither coordinator callback)",
            callbacks.isEmpty()
        )
        assertFalse(
            "startup is not ready: the coordinator must not even be built",
            coordinator.isInitialized()
        )
        assertTrue(
            "going to the background before arming must still be tracked, otherwise the " +
                "batch-completion observer would notify for foreground completions",
            lifecycle.appInBackground
        )
        // Going to the background before arming drops the deferred trigger, so startup becoming
        // ready must not build the coordinator either: that is the "armed but not built" state,
        // and one more stop while already in the background must leave it alone.
        lifecycle.onAppStartupReadyForAutoSync()
        lifecycle.onActivityStopped(isChangingConfigurations = false)
        assertTrue(
            "arming after the app already went to the background must not replay a dropped " +
                "trigger; callbacks so far: $callbacks",
            callbacks.isEmpty()
        )
        assertFalse(
            "the coordinator must stay unbuilt until the first armed foreground trigger",
            coordinator.isInitialized()
        )
    }

    @Test
    fun armedForegroundStopCancelsPendingOnce() {
        val harness = Harness()
        harness.start()
        harness.startupReady()
        harness.stop()
        // The start is deferred, startup-ready replays it, and only then does the armed stop
        // cancel: the whole sequence is asserted, so the guard cannot drop the cancel or add one.
        assertEquals(
            "once startup has armed auto-sync, leaving the foreground must cancel the pending " +
                "trigger exactly once; expected the replayed trigger followed by one cancel but " +
                "got ${harness.events}",
            listOf("foreground", "cancel"),
            harness.events
        )
    }

    @Test
    fun foregroundBeforeArmIsDeferredAndReplayedOnceOnReady() {
        val harness = Harness()
        harness.start()
        assertTrue(
            "a foreground start before auto-sync is armed must be deferred, not emitted " +
                "immediately; expected no events but got ${harness.events}",
            harness.events.isEmpty()
        )
        harness.startupReady()
        assertEquals(
            "startup becoming ready while the app is in the foreground must replay the deferred " +
                "trigger exactly once; expected [foreground] but got ${harness.events}",
            listOf("foreground"),
            harness.events
        )
        harness.startupReady()
        assertEquals(
            "a second startup-ready call must be idempotent and not fire the trigger again; " +
                "expected [foreground] but got ${harness.events}",
            listOf("foreground"),
            harness.events
        )
    }

    @Test
    fun backgroundBeforeArmClearsPendingSoReadyDoesNotTrigger() {
        val harness = Harness()
        harness.start()
        harness.stop()
        harness.startupReady()
        assertEquals(
            "startup becoming ready after the app already went to the background must not " +
                "replay the dropped foreground trigger; expected 0 foreground events but got " +
                "${foregroundCount(harness.events)} in ${harness.events}",
            0,
            foregroundCount(harness.events)
        )
        assertTrue(
            "the app is still in the background after leaving it before arming, so the " +
                "observer must treat it as backgrounded; events: ${harness.events}",
            harness.lifecycle.appInBackground
        )
        harness.start()
        val foregroundsAfterStart = foregroundCount(harness.events)
        assertEquals(
            "a fresh foreground start after startup is ready must trigger auto-sync exactly " +
                "once; expected 1 foreground event but got $foregroundsAfterStart in " +
                harness.events.toString(),
            1,
            foregroundsAfterStart
        )
    }

    @Test
    fun aDeferredTriggerIsFollowedByACancelWhenTheAppLeavesAgain() {
        val harness = Harness()
        harness.start()
        harness.stop()
        harness.startupReady()
        harness.start()
        val foregroundsAfterReturn = foregroundCount(harness.events)
        assertEquals(
            "the trigger replayed on ready must be followed by exactly one foreground event " +
                "when the app comes back to the foreground; expected 1 but got " +
                "$foregroundsAfterReturn in " + harness.events.toString(),
            1,
            foregroundsAfterReturn
        )
        assertFalse(
            "a normal foreground start must mark the app as being in the foreground; events: " +
                "${harness.events}",
            harness.lifecycle.appInBackground
        )
        val cancelsAfterFirstStop = cancelCount(harness.events)
        harness.stop()
        assertEquals(
            "leaving the foreground again after an armed foreground trigger must cancel the " +
                "pending trigger exactly once more: expected ${cancelsAfterFirstStop + 1} " +
                "cancels (was $cancelsAfterFirstStop) but got ${cancelCount(harness.events)} " +
                "in ${harness.events}",
            cancelsAfterFirstStop + 1,
            cancelCount(harness.events)
        )
    }

    @Test
    fun aConfigChangeBeforeArmKeepsTheDeferredTriggerForWhenStartupIsReady() {
        val harness = Harness()
        harness.start()
        harness.stopForConfigChange()
        harness.startForConfigChange()
        assertTrue(
            "a configuration-change stop/start before arming must not emit callbacks or drop " +
                "the deferred trigger; expected no events but got ${harness.events}",
            harness.events.isEmpty()
        )
        harness.startupReady()
        assertEquals(
            "the deferred trigger must survive a configuration-change stop/start and replay " +
                "once when startup is ready; expected [foreground] but got ${harness.events}",
            listOf("foreground"),
            harness.events
        )
    }

    @Test
    fun configChangeStartAndStopNeitherTriggerNorCancel() {
        val harness = Harness()
        harness.start()
        harness.startupReady()
        harness.events.clear()
        harness.stopForConfigChange()
        harness.startForConfigChange()
        assertTrue(
            "a configuration change must neither report a foreground event nor cancel the " +
                "pending trigger; expected no events but got ${harness.events}",
            harness.events.isEmpty()
        )
        assertFalse(
            "a configuration change must not put an armed foreground app into the background",
            harness.lifecycle.appInBackground
        )
        harness.stop()
        assertEquals(
            "after the configuration change the app is still in the foreground, so a real " +
                "stop must cancel exactly once; expected [cancel] but got ${harness.events}",
            listOf("cancel"),
            harness.events
        )
    }

    @Test
    fun secondStartedActivityKeepsAppInForeground() {
        val harness = Harness()
        harness.start()
        harness.startupReady()
        harness.events.clear()
        harness.start()
        harness.stop()
        val cancelsWhileStillForeground = cancelCount(harness.events)
        assertEquals(
            "with a second started Activity the app is still in the foreground, so stopping " +
                "the first one must not cancel; expected 0 cancels but got " +
                "$cancelsWhileStillForeground in " + harness.events.toString(),
            0,
            cancelsWhileStillForeground
        )
        assertFalse(
            "the app stays in the foreground while a second Activity is started",
            harness.lifecycle.appInBackground
        )
        harness.stop()
        assertEquals(
            "stopping the last started Activity must cancel the pending trigger exactly once; " +
                "expected [cancel] but got ${harness.events}",
            listOf("cancel"),
            harness.events
        )
    }

    @Test
    fun aSecondStopWhileAlreadyInBackgroundCancelsNothingMore() {
        val harness = Harness()
        harness.start()
        harness.startupReady()
        harness.stop()
        harness.stop()
        assertEquals(
            "a second stop after the app is already in the background must be a no-op; " +
                "expected [foreground, cancel] but got ${harness.events}",
            listOf("foreground", "cancel"),
            harness.events
        )
    }

    @Test
    fun stopWithoutStartStaysInBackground() {
        val harness = Harness()
        harness.stop()
        assertTrue(
            "a stop without a matching start must not produce any callback; expected no " +
                "events but got ${harness.events}",
            harness.events.isEmpty()
        )
        assertTrue(
            "the lifecycle starts in the background and an unmatched stop must keep it there",
            harness.lifecycle.appInBackground
        )
    }

    @Test
    fun appInBackgroundTracksTheForegroundTransitions() {
        val harness = Harness()
        assertTrue(
            "before any Activity starts the app counts as being in the background, so batch " +
                "completions are notified",
            harness.lifecycle.appInBackground
        )
        harness.start()
        assertFalse(
            "a normal foreground start must mark the app as being in the foreground; events: " +
                "${harness.events}",
            harness.lifecycle.appInBackground
        )
        harness.stop()
        assertTrue(
            "the last Activity stopping must mark the app as being in the background again; " +
                "events: ${harness.events}",
            harness.lifecycle.appInBackground
        )
    }

    @Test
    fun configChangeStartInBackgroundDoesNotEnterForegroundOrMakeNextStartFirst() {
        val harness = Harness()
        harness.startForConfigChange()
        harness.start()
        assertTrue(
            "a configuration-change start in the background and the following normal start " +
                "must not produce callbacks; expected no events but got ${harness.events}",
            harness.events.isEmpty()
        )
        assertTrue(
            "a configuration-change start must not move the app to the foreground, and the " +
                "next normal start is no longer the first started Activity",
            harness.lifecycle.appInBackground
        )
    }

    @Test
    fun aNormalStartAfterAConfigChangeStopDoesNotTriggerAgain() {
        val harness = Harness()
        harness.start()
        harness.startupReady()
        harness.stopForConfigChange()
        harness.start()
        assertEquals(
            "leaving on a configuration change must not re-arm the first-foreground trigger, " +
                "so the next normal start must not fire again; expected [foreground] but got " +
                "${harness.events}",
            listOf("foreground"),
            harness.events
        )
    }

    @Test
    fun aConfigChangeStopFollowedByANormalStopStillCancelsOnce() {
        val harness = Harness()
        harness.start()
        harness.startupReady()
        harness.stopForConfigChange()
        harness.stop()
        assertEquals(
            "a configuration-change stop counts the Activity out without leaving the " +
                "foreground, so the following normal stop must cancel exactly once; expected " +
                "[foreground, cancel] but got ${harness.events}",
            listOf("foreground", "cancel"),
            harness.events
        )
    }

    @Test
    fun aRepeatedReadyAfterABackgroundReadyCycleDoesNotTriggerAgain() {
        val harness = Harness()
        harness.start()
        harness.stop()
        harness.startupReady()
        harness.start()
        harness.startupReady()
        val foregrounds = foregroundCount(harness.events)
        assertEquals(
            "a repeated startup-ready after a background-ready cycle must not replay the " +
                "already-consumed deferred trigger; expected 1 foreground event but got " +
                "$foregrounds in " + harness.events.toString(),
            1,
            foregrounds
        )
    }
}
