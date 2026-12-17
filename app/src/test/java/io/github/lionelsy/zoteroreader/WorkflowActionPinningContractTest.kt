package io.github.lionelsy.zoteroreader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Workflow actions are pinned to reviewed full commit SHAs, with the human-readable version kept
 * in a trailing comment. Floating tags can be moved by the upstream project; a pinned SHA cannot.
 * Adding an action means adding its reviewed pin to [ALLOWED_PINS] in the same change.
 */
class WorkflowActionPinningContractTest {

    private companion object {
        val ALLOWED_PINS: Map<String, Map<String, String>> = mapOf(
            "actions/checkout" to mapOf(
                "v7" to "3d3c42e5aac5ba805825da76410c181273ba90b1"
            ),
            "actions/setup-java" to mapOf(
                "v6" to "d1374f8ac74474200d16ef8ecee22c7ae7a51880"
            ),
            "android-actions/setup-android" to mapOf(
                "v4" to "be39fa834029ff78f1a44aa3bb0819b8fc2bd8fd"
            ),
            "actions/upload-artifact" to mapOf(
                "v7" to "cf430e030ddbb5b0abf93d22962f4752f3646cd9"
            )
        )

        val REQUIRED_WORKFLOWS = listOf("check.yml", "release.yml")
        val ACTION_PATTERN = Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
        val FULL_SHA_PATTERN = Regex("^[0-9a-f]{40}$")
    }

    private data class ParsedUses(val action: String, val ref: String, val versionComment: String?)

    @Test
    fun everyWorkflowActionIsPinnedToAFullShaWithVersionComment() {
        val workflowDir = workflowDir()
        val workflows = workflowDir.listFiles { file ->
            file.isFile && (file.name.endsWith(".yml") || file.name.endsWith(".yaml"))
        }?.sortedBy { it.name }.orEmpty()
        assertTrue("no workflow files found in ${workflowDir.absolutePath}", workflows.isNotEmpty())
        for (required in REQUIRED_WORKFLOWS) {
            assertTrue("missing workflow: $required", workflows.any { it.name == required })
        }

        val seenActions = mutableSetOf<String>()
        for (workflow in workflows) {
            val lines = workflow.readText().replace("\r\n", "\n").split("\n")
            for ((index, rawLine) in lines.withIndex()) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val usesMatch = Regex("^\\s*(?:-\\s+)?uses\\s*:\\s*(.+?)\\s*$")
                    .matchEntire(rawLine) ?: continue
                val location = "${workflow.name}:${index + 1}"
                val parsed = parseUsesValue(usesMatch.groupValues[1])
                assertNotNull(
                    "$location: cannot parse uses value '${usesMatch.groupValues[1]}'",
                    parsed
                )
                val uses = parsed!!

                assertTrue(
                    "$location: uses must name owner/repo, got '${uses.action}'",
                    ACTION_PATTERN.matches(uses.action)
                )
                assertTrue(
                    "$location: ${uses.action} must be pinned to a 40-character lowercase commit " +
                        "SHA, got '${uses.ref}'",
                    FULL_SHA_PATTERN.matches(uses.ref)
                )
                val allowedVersions = ALLOWED_PINS[uses.action]
                assertTrue(
                    "$location: unreviewed action ${uses.action}; add its reviewed pin to " +
                        "ALLOWED_PINS before using it",
                    allowedVersions != null
                )
                val versions = allowedVersions!!
                val version = uses.versionComment
                assertNotNull(
                    "$location: ${uses.action} must keep its version in a trailing comment " +
                        "(for example '# v7')",
                    version
                )
                val versionText = version!!
                assertTrue(
                    "$location: version comment '$versionText' for ${uses.action} must be one of " +
                        versions.keys,
                    versions.containsKey(versionText)
                )
                assertEquals(
                    "$location: ${uses.action} $versionText must use its reviewed commit SHA",
                    versions[versionText],
                    uses.ref
                )
                seenActions += uses.action
            }
        }

        assertEquals(
            "the actions used by the workflows must match ALLOWED_PINS; update the allowlist " +
                "when adding or removing an action",
            ALLOWED_PINS.keys,
            seenActions
        )
    }

    @Test
    fun workflowsRemainReadOnlyAndCannotPublish() {
        val workflowDir = workflowDir()
        for (name in REQUIRED_WORKFLOWS) {
            val file = File(workflowDir, name)
            assertTrue("missing workflow: ${file.absolutePath}", file.isFile)
            val text = file.readText().replace("\r\n", "\n")

            assertTrue(
                "$name must keep permissions contents: read",
                Regex("(?m)^permissions[ \\t]*:[ \\t]*\\n[ \\t]+contents[ \\t]*:[ \\t]*read[ \\t]*$")
                    .containsMatchIn(text)
            )
            assertFalse(
                "$name must not request contents: write",
                Regex("\\bcontents\\s*:\\s*['\"]?write\\b").containsMatchIn(text)
            )
            assertFalse("$name must not reference secrets", text.contains("secrets."))
            val forbiddenPublishing = listOf(
                "softprops/action-gh-release",
                "actions/create-release",
                "ncipollo/release-action",
                "create-release",
                "gh release create"
            )
            for (forbidden in forbiddenPublishing) {
                assertFalse("$name must not publish a release: $forbidden", text.contains(forbidden))
            }
        }
    }

    private fun workflowDir(): File {
        val dir = File("../.github/workflows")
        assertTrue("missing workflow directory: ${dir.absolutePath}", dir.isDirectory)
        return dir
    }

    private fun parseUsesValue(spec: String): ParsedUses? {
        val token: String
        val rest: String
        when {
            spec.startsWith("\"") -> {
                val end = spec.indexOf('"', 1)
                if (end < 0) return null
                token = spec.substring(1, end)
                rest = spec.substring(end + 1).trim()
            }
            spec.startsWith("'") -> {
                val end = spec.indexOf('\'', 1)
                if (end < 0) return null
                token = spec.substring(1, end)
                rest = spec.substring(end + 1).trim()
            }
            else -> {
                val end = spec.indexOfFirst { it.isWhitespace() || it == '#' }
                if (end < 0) {
                    token = spec
                    rest = ""
                } else {
                    token = spec.substring(0, end)
                    rest = spec.substring(end).trim()
                }
            }
        }
        val versionComment = if (rest.isEmpty()) {
            null
        } else {
            if (!rest.startsWith("#")) return null
            rest.removePrefix("#").trim().ifEmpty { null }
        }
        val at = token.lastIndexOf('@')
        val action = if (at >= 0) token.substring(0, at) else token
        val ref = if (at >= 0) token.substring(at + 1) else ""
        return ParsedUses(action, ref, versionComment)
    }
}
