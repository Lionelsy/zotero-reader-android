package io.github.lionelsy.zoteroreader.ui

/** Resumable one-time registration of the startup observers; see semantics below. */
internal class StartupObserverGate {
    private val lock = Any()
    private val completed = HashSet<String>()
    private val inFlight = HashSet<String>()
    private var expected: List<String> = emptyList()
    private var declared = false

    /** True when the latest [runSteps] declaration exists and every declared step has completed. */
    val isComplete: Boolean
        get() = synchronized(lock) { declared && expected.all { it in completed } }

    /** Whether [step] already returned normally in an earlier run. */
    fun isStepComplete(step: String): Boolean = synchronized(lock) { step in completed }

    /**
     * Runs the ordered named [steps] that are neither completed nor running. A step is recorded
     * only after its action returns; a throwing action is not recorded and rethrows, leaving
     * [isComplete] false so a later call resumes from it. Calling again after completion runs
     * nothing. Returns [isComplete].
     */
    fun runSteps(steps: List<Pair<String, () -> Unit>>): Boolean {
        synchronized(lock) {
            expected = steps.map { it.first }
            declared = true
        }
        for ((id, action) in steps) {
            if (!claim(id)) continue
            var completedOk = false
            try {
                action()
                completedOk = true
            } finally {
                synchronized(lock) {
                    inFlight -= id
                    if (completedOk) completed += id
                }
            }
        }
        return isComplete
    }

    private fun claim(id: String): Boolean = synchronized(lock) {
        if (id in completed || id in inFlight) {
            false
        } else {
            inFlight += id
            true
        }
    }
}
