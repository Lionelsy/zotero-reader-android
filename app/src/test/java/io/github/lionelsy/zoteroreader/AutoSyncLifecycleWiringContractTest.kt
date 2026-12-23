package io.github.lionelsy.zoteroreader

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Wiring guard for the auto-sync foreground lifecycle.
 *
 * Whether the application really receives lifecycle callbacks during a cold start, whether the
 * lazy coordinator is first touched before startup arms auto-sync, and how the batch-completion
 * observer reads the background flag can only be verified on a real device; these assertions read
 * `ZoteroOdApp.kt` as source text and pin the wiring that relies on: one field-level lifecycle
 * instance, two deferred callbacks as the only places the coordinator is named, forwarding
 * callbacks registered once with the application, and a single `appInBackground` owner. The exact
 * literal shapes are deliberate; changing the wiring means updating this contract with it.
 * No instrumentation test covers this wiring, so after changing it check on a device that a
 * cold start followed by a trip to the background leaves the coordinator untouched and that
 * auto-sync still fires on the next foreground.
 */
class AutoSyncLifecycleWiringContractTest {

    private val mainRoot: File = file("src/main", "app/src/main")

    private fun file(vararg candidates: String): File =
        candidates.map(::File).firstOrNull { it.exists() }
            ?: throw AssertionError(
                "none of ${candidates.toList()} exists from ${File(".").absolutePath}"
            )

    private fun sourceAt(relativePath: String): String {
        val file = File(mainRoot, relativePath)
        assertTrue("missing ${file.path}", file.isFile)
        return file.readText()
    }

    /** The application source without comments, after checking the stripper on tricky input. */
    private fun strippedAppSource(): String {
        assertCommentStrippingHandlesTrickySample()
        return stripComments(
            sourceAt("java/io/github/lionelsy/zoteroreader/ZoteroOdApp.kt")
        )
    }

    @Test
    fun theCoordinatorIsOnlyReachedThroughTwoDeferredCallbacks() {
        val app = strippedAppSource()

        val foregroundLambda = Regex(
            """onAppForegrounded\s*=\s*\{\s*autoSyncCoordinator\.onAppForegrounded\(\)\s*\}"""
        )
        val cancelLambda = Regex(
            """cancelPendingAutoSync\s*=\s*\{\s*autoSyncCoordinator\.cancelPending\(\)\s*\}"""
        )
        val foregroundMatches = foregroundLambda.findAll(app).toList()
        val cancelMatches = cancelLambda.findAll(app).toList()
        assertEquals(
            "the app must pass autoSyncCoordinator.onAppForegrounded as a deferred lambda so " +
                "constructing the lifecycle never evaluates the lazy coordinator; matches: " +
                foregroundMatches.joinToString { it.value },
            1,
            foregroundMatches.size
        )
        assertEquals(
            "the app must pass autoSyncCoordinator.cancelPending as a deferred lambda so " +
                "constructing the lifecycle never evaluates the lazy coordinator; matches: " +
                cancelMatches.joinToString { it.value },
            1,
            cancelMatches.size
        )

        val methodReferences = Regex("""\bautoSyncCoordinator\s*::""").findAll(app).toList()
        assertTrue(
            "a bound method reference evaluates the lazy coordinator when the lifecycle is " +
                "constructed, re-creating the main-thread stall; found: " +
                methodReferences.joinToString { it.value },
            methodReferences.isEmpty()
        )

        val lifecycleField = Regex(
            """private\s+val\s+autoSyncForegroundLifecycle\s*(?::\s*AutoSyncForegroundLifecycle\s*)?=\s*AutoSyncForegroundLifecycle\s*\("""
        )
        assertEquals(
            "the extracted lifecycle must be one field-level private val initialized in place " +
                "so a repeated onCreate does not reset its state",
            1,
            lifecycleField.findAll(app).count()
        )
        val constructions = Regex("""\bAutoSyncForegroundLifecycle\s*\(""").findAll(app).toList()
        assertEquals(
            "AutoSyncForegroundLifecycle must be constructed exactly once, in its field " +
                "declaration; constructions: " + constructions.joinToString { it.value },
            1,
            constructions.size
        )

        val onCreateBody = functionBlock(app, "override fun onCreate()")
        val onCreateStart = app.indexOf(onCreateBody)
        val onCreateRange = onCreateStart until (onCreateStart + onCreateBody.length)
        assertFalse(
            "the lifecycle field must not be constructed inside onCreate, whose repeated " +
                "reflection call would reset appInBackground and the activity counters",
            constructions.single().range.first in onCreateRange
        )

        val declarations = Regex(
            """\b(?:internal\s+|private\s+|public\s+)?val\s+autoSyncCoordinator\s*:\s*AutoSyncCoordinator\b"""
        ).findAll(app).toList()
        assertEquals(
            "autoSyncCoordinator must have exactly one declaration (the lazy driver) so the " +
                "occurrence audit below is unambiguous",
            1,
            declarations.size
        )
        val declarationRange = declarations.single().range
        val callbackRanges = listOf(foregroundMatches.single().range, cancelMatches.single().range)
        val occurrences = Regex("""\bautoSyncCoordinator\b""").findAll(app).toList()
        val stray = occurrences.filter { match ->
            match.range.first !in declarationRange &&
                callbackRanges.none { match.range.first in it }
        }
        assertTrue(
            "every autoSyncCoordinator occurrence besides its lazy declaration must sit inside " +
                "one of the two deferred lambdas; anything else (a field initializer, init " +
                "block or helper) evaluates the coordinator eagerly at: " +
                stray.joinToString { "line ${lineOf(app, it.range.first)} (${it.value})" },
            stray.isEmpty()
        )
    }

    @Test
    fun lifecycleCallbacksForwardToTheForegroundLifecycleAndAreRegisteredOnce() {
        val app = strippedAppSource()

        val callbacksObject = functionBlock(app, "private val autoSyncLifecycleCallbacks")
        val overrideCount = Regex("""\boverride\s+fun\b""").findAll(callbacksObject).count()
        assertEquals(
            "the ActivityLifecycleCallbacks object must override exactly the seven lifecycle " +
                "methods so every framework callback is accounted for; found $overrideCount in: " +
                callbacksObject,
            7,
            overrideCount
        )

        listOf(
            "onActivityCreated",
            "onActivityResumed",
            "onActivityPaused",
            "onActivitySaveInstanceState",
            "onActivityDestroyed"
        ).forEach { method ->
            val chunk = overrideChunk(callbacksObject, method)
            val body = chunk.substring(chunk.indexOf(')') + 1).trim()
            val isEmpty = Regex("""^=\s*Unit$""").matches(body) ||
                Regex("""^\{\s*\}$""").matches(body)
            assertTrue(
                "callback $method must stay an empty no-op (= Unit or {}); got: $chunk",
                isEmpty
            )
        }

        listOf("onActivityStarted", "onActivityStopped").forEach { method ->
            val chunk = overrideChunk(callbacksObject, method)
            val delegation = Regex(
                """^override\s+fun\s+${Regex.escape(method)}\s*\(\s*activity\s*:\s*Activity\s*\)\s*""" +
                    """(?:=\s*autoSyncForegroundLifecycle\s*\.\s*${Regex.escape(method)}\s*\(\s*activity\s*\.\s*isChangingConfigurations\s*\)""" +
                    """|\{\s*(?:return\s+)?autoSyncForegroundLifecycle\s*\.\s*${Regex.escape(method)}\s*\(\s*activity\s*\.\s*isChangingConfigurations\s*\)\s*\})$"""
            )
            assertTrue(
                "callback $method must forward activity.isChangingConfigurations only to " +
                    "autoSyncForegroundLifecycle.$method, with the same method name and " +
                    "without negation; got: $chunk",
                delegation.matches(chunk)
            )
        }

        val readyDelegation = Regex(
            """internal\s+fun\s+onAppStartupReadyForAutoSync\s*\(\s*\)\s*""" +
                """(?:=\s*autoSyncForegroundLifecycle\s*\.\s*onAppStartupReadyForAutoSync\s*\(\s*\)""" +
                """|\{\s*(?:return\s+)?autoSyncForegroundLifecycle\s*\.\s*onAppStartupReadyForAutoSync\s*\(\s*\)\s*\})"""
        )
        assertEquals(
            "onAppStartupReadyForAutoSync must delegate to " +
                "autoSyncForegroundLifecycle.onAppStartupReadyForAutoSync (expression or block " +
                "body)",
            1,
            readyDelegation.findAll(app).count()
        )
        assertEquals(
            "onAppStartupReadyForAutoSync must have exactly one declaration so the delegation " +
                "assertion covers it",
            1,
            Regex("""\bfun\s+onAppStartupReadyForAutoSync\s*\(""").findAll(app).count()
        )

        val onCreateBody = functionBlock(app, "override fun onCreate()")
        val registrations = Regex(
            """registerActivityLifecycleCallbacks\s*\(\s*autoSyncLifecycleCallbacks\s*\)"""
        ).findAll(onCreateBody).toList()
        assertEquals(
            "onCreate must register autoSyncLifecycleCallbacks exactly once so the production " +
                "lifecycle reaches the extracted state machine; matches: " +
                registrations.joinToString { it.value },
            1,
            registrations.size
        )
    }

    @Test
    fun appInBackgroundHasOneOwner() {
        val app = strippedAppSource()

        assertFalse(
            "ZoteroOdApp.kt must not keep its own appInBackground field; the extracted " +
                "lifecycle is its single owner",
            Regex("""\bvar\s+appInBackground\b""").containsMatchIn(app)
        )

        val bareReads = Regex("""(?<!autoSyncForegroundLifecycle\.)\bappInBackground\b""")
            .findAll(app).toList()
        assertTrue(
            "every appInBackground reference must go through " +
                "autoSyncForegroundLifecycle.appInBackground so the observer reads the live " +
                "owner; bare reads at: " +
                bareReads.joinToString { "line ${lineOf(app, it.range.first)} (${it.value})" },
            bareReads.isEmpty()
        )

        val copies = Regex(
            """(?<!autoSyncForegroundLifecycle\.)\b\w*appinbackground\w*\b""",
            RegexOption.IGNORE_CASE
        ).findAll(app).toList()
        assertTrue(
            "no second or renamed copy of appInBackground may shadow the lifecycle's state; " +
                "found: " +
                copies.joinToString { "line ${lineOf(app, it.range.first)} (${it.value})" },
            copies.isEmpty()
        )

        val observer = functionBlock(app, "private fun observeTransferBatchCompletions()")
        assertTrue(
            "observeTransferBatchCompletions must read " +
                "autoSyncForegroundLifecycle.appInBackground on every emission so foreground " +
                "completions do not notify; observer body: $observer",
            Regex("""autoSyncForegroundLifecycle\s*\.\s*appInBackground\b""").containsMatchIn(observer)
        )

        listOf(
            "startedActivityCount",
            "autoSyncArmed",
            "pendingForegroundTrigger",
            "triggerAutoSyncOnForeground"
        ).forEach { removed ->
            val hits = Regex("""\b${Regex.escape(removed)}\b""").findAll(app).toList()
            assertTrue(
                "$removed moved into AutoSyncForegroundLifecycle and must no longer appear in " +
                    "ZoteroOdApp.kt; found at: " +
                    hits.joinToString { "line ${lineOf(app, it.range.first)}" },
                hits.isEmpty()
            )
        }
    }

    private fun lineOf(source: String, offset: Int): Int =
        source.substring(0, offset).count { it == '\n' } + 1

    private fun functionBlock(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("source must contain $signature", start >= 0)
        val open = source.indexOf('{', start + signature.length)
        assertTrue("missing body for $signature", open >= 0)
        var depth = 0
        for (index in open until source.length) {
            when (source[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, index + 1)
                }
            }
        }
        fail("unterminated body for $signature")
        error("unreachable")
    }

    private fun overrideChunks(objectBody: String): List<String> {
        val starts = Regex("""\boverride\s+fun\b""").findAll(objectBody)
            .map { it.range.first }
            .toList()
        val objectClose = objectBody.lastIndexOf('}')
        return starts.mapIndexed { index, start ->
            val end = if (index + 1 < starts.size) starts[index + 1] else objectClose
            objectBody.substring(start, end).trim()
        }
    }

    private fun overrideChunk(objectBody: String, method: String): String {
        val matching = overrideChunks(objectBody).filter {
            Regex("""^override\s+fun\s+${Regex.escape(method)}\s*\(""").containsMatchIn(it)
        }
        assertEquals(
            "the lifecycle callback object must override $method exactly once; found ${matching.size}",
            1,
            matching.size
        )
        return matching.single()
    }

    private fun assertCommentStrippingHandlesTrickySample() {
        val sample = listOf(
            "/** KDoc citing a `zoterood://oauth/callback` link and a brace { */",
            "private val url = \"https://example.test/a//b\" // trailing note {",
            "private val raw = \"\"\"raw // not a comment /* either */\"\"\"",
            "private val block = /* inline { comment */ 1",
            "private val nested = /* outer /* inner */ still outer */ 2"
        ).joinToString("\n")
        val expected = listOf(
            "",
            "private val url = \"https://example.test/a//b\" ",
            "private val raw = \"\"\"raw // not a comment /* either */\"\"\"",
            "private val block =  1",
            "private val nested =  2"
        ).joinToString("\n")
        assertEquals(
            "comment stripping must drop KDoc, line and nested block comments while keeping " +
                "string literals with // or /* and keeping line breaks",
            expected,
            stripComments(sample)
        )
    }

    /**
     * Removes comments in two string-aware passes: block comments first (so a `//` inside a KDoc
     * cannot truncate the block), then line comments. Newlines inside removed comments are kept so
     * failure messages can still report the original line numbers.
     */
    private fun stripComments(source: String): String =
        stripLineComments(stripBlockComments(source))

    private fun stripBlockComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> {
                    // A line comment is left for the line pass so its body cannot be mistaken for
                    // a string or for a block comment opener here.
                    val newline = source.indexOf('\n', i)
                    val end = if (newline < 0) source.length else newline
                    out.append(source.substring(i, end))
                    i = end
                }
                source.startsWith("/*", i) -> {
                    var depth = 1
                    var j = i + 2
                    while (j < source.length && depth > 0) {
                        when {
                            source.startsWith("/*", j) -> {
                                depth++
                                j += 2
                            }
                            source.startsWith("*/", j) -> {
                                depth--
                                j += 2
                            }
                            else -> {
                                if (source[j] == '\n') out.append('\n')
                                j++
                            }
                        }
                    }
                    i = j
                }
                source[i] == '"' || source[i] == '\'' -> {
                    val end = literalEnd(source, i)
                    out.append(source.substring(i, end))
                    i = end
                }
                else -> {
                    out.append(source[i])
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun stripLineComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> {
                    val newline = source.indexOf('\n', i)
                    i = if (newline < 0) source.length else newline
                }
                source[i] == '"' || source[i] == '\'' -> {
                    val end = literalEnd(source, i)
                    out.append(source.substring(i, end))
                    i = end
                }
                else -> {
                    out.append(source[i])
                    i++
                }
            }
        }
        return out.toString()
    }

    /**
     * Returns the index just past the string or char literal starting at [start], so comment
     * markers inside literals are copied instead of treated as comments. Raw strings end at the
     * next triple quote; quoted strings and chars honour backslash escapes.
     */
    private fun literalEnd(source: String, start: Int): Int {
        if (source.startsWith("\"\"\"", start)) {
            val close = source.indexOf("\"\"\"", start + 3)
            return if (close < 0) source.length else close + 3
        }
        val quote = source[start]
        var i = start + 1
        while (i < source.length) {
            when (source[i]) {
                '\\' -> i += 2
                quote -> return i + 1
                else -> i++
            }
        }
        return source.length
    }

    @Test
    fun theBatchCompletionObserverNotifiesOnlyInTheBackground() {
        val app = strippedAppSource()
        val observer = functionBlock(app, "private fun observeTransferBatchCompletions()")
        val guards = Regex(
            """if\s*\(\s*([^)]*?)\s*\)\s*\{\s*SyncForegroundService\s*\.\s*notifyBatchCompleted\s*\("""
        ).findAll(observer).toList()
        assertEquals(
            "observeTransferBatchCompletions must guard notifyBatchCompleted with exactly one if " +
                "so a negated or relaxed guard cannot slip through; matches: " +
                guards.joinToString { it.value },
            1,
            guards.size
        )
        val condition = guards.single().groupValues[1].filterNot { it.isWhitespace() }
        assertEquals(
            "the batch-completion observer must notify only when newlyTerminal && " +
                "batch.shouldNotifyCompletion && autoSyncForegroundLifecycle.appInBackground; " +
                "a negated guard posts foreground notices and drops background ones; " +
                "observed condition: $condition; observer: $observer",
            "newlyTerminal&&batch.shouldNotifyCompletion&&autoSyncForegroundLifecycle.appInBackground",
            condition
        )
        assertFalse(
            "the batch-completion notification guard must not negate " +
                "autoSyncForegroundLifecycle.appInBackground",
            Regex("""!\s*autoSyncForegroundLifecycle\s*\.\s*appInBackground\b""").containsMatchIn(observer)
        )
    }

    @Test
    fun theCoordinatorStaysALazySingleton() {
        val app = strippedAppSource()
        val lazyDeclarations = Regex(
            """\b(?:internal\s+|private\s+|public\s+)?val\s+autoSyncCoordinator\s*:\s*AutoSyncCoordinator\s+by\s+lazy\b"""
        ).findAll(app).toList()
        assertEquals(
            "autoSyncCoordinator must stay a `by lazy` singleton so the two deferred callbacks " +
                "reach the same instance; a getter that builds a new coordinator makes " +
                "cancelPending() unable to cancel the debounce job onAppForegrounded() launched; " +
                "lazy declarations: " + lazyDeclarations.joinToString { it.value },
            1,
            lazyDeclarations.size
        )
    }
}
