package io.github.lionelsy.zoteroreader.ui

import android.content.ActivityNotFoundException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Behaviour of the system-picker launch helper introduced for P2-26 (DESIGN-C §2.3.2/§3.3).
 *
 * Only `ActivityNotFoundException` (no DocumentsUI/SAF handler on the device) maps to
 * `NoPickerAvailable`; `CancellationException`, every `Error` and every other `RuntimeException`
 * propagate as the same instance (no `runCatching`).
 */
class SystemPickerLaunchTest {

    @Test
    fun launchSystemPickerRunsLaunchOnceAndReturnsLaunched() {
        var calls = 0
        val result = launchSystemPicker { calls++ }
        assertEquals(1, calls)
        assertEquals(SystemPickerLaunchResult.Launched, result)
    }

    @Test
    fun activityNotFoundMapsToNoPickerAvailable() {
        val missingPicker = activityNotFoundException()
        var calls = 0
        val result = launchSystemPicker {
            calls++
            throw missingPicker
        }
        assertEquals(1, calls)
        assertEquals(SystemPickerLaunchResult.NoPickerAvailable, result)
    }

    @Test
    fun cancellationExceptionPropagatesUnchanged() {
        val sentinel = CancellationException("SENTINEL_CANCELLATION")
        var calls = 0
        val caught = captureThrown {
            launchSystemPicker {
                calls++
                throw sentinel
            }
        }
        assertSame(sentinel, caught)
        assertEquals(1, calls)
    }

    @Test
    fun errorPropagatesUnchanged() {
        val oom = OutOfMemoryError("SENTINEL_OOM")
        var calls = 0
        val caughtOom = captureThrown {
            launchSystemPicker {
                calls++
                throw oom
            }
        }
        assertSame(oom, caughtOom)
        assertEquals(1, calls)

        val assertion = AssertionError("SENTINEL_ASSERTION")
        assertSame(assertion, captureThrown { launchSystemPicker { throw assertion } })
    }

    @Test
    fun otherRuntimeExceptionsPropagateUnchanged() {
        val illegalState = IllegalStateException("SENTINEL_LAUNCHER_NOT_REGISTERED")
        var calls = 0
        val caughtIllegal = captureThrown {
            launchSystemPicker {
                calls++
                throw illegalState
            }
        }
        assertSame(illegalState, caughtIllegal)
        assertEquals(1, calls)

        val security = SecurityException("SENTINEL_SECURITY_DENIED")
        assertSame(security, captureThrown { launchSystemPicker { throw security } })
    }

    private fun captureThrown(block: () -> Unit): Throwable {
        try {
            block()
        } catch (t: Throwable) {
            return t
        }
        throw AssertionError("Expected the call to throw")
    }

    /**
     * Builds a real `ActivityNotFoundException` instance. Under `unitTests.isReturnDefaultValues`
     * the android.jar constructor may be stubbed (see design C-Q5); if construction throws, allocate
     * an instance of the same framework class so the production catch-by-type is still exercised
     * without substituting a different exception type.
     */
    private fun activityNotFoundException(): ActivityNotFoundException {
        return try {
            ActivityNotFoundException("No Activity found to handle Intent")
        } catch (_: RuntimeException) {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val unsafe = field.get(null)
            val allocate = unsafeClass.getMethods().first { it.name == "allocateInstance" }
            allocate.invoke(unsafe, ActivityNotFoundException::class.java) as ActivityNotFoundException
        }
    }
}
