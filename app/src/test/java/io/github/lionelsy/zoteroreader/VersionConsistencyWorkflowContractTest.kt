package io.github.lionelsy.zoteroreader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * CI hardening for the Phase 0 tooling batch:
 *  - check.yml builds the debug androidTest APK and runs the offline fixture tests of the
 *    version-consistency and upgrade-rehearsal scripts on every push/PR;
 *  - release.yml uses the strict version checker for the tag gate and verifies the built APK's
 *    output-metadata.json against version.properties before staging release materials.
 *
 * Step names and ordering are pinned here because GitHub Actions has no local runner in this
 * repository; the scripts themselves are covered by their offline fixture tests run from check.yml.
 */
class VersionConsistencyWorkflowContractTest {

    private fun workflow(path: String): String {
        val file = File(path)
        assertTrue("missing workflow: ${file.absolutePath}", file.isFile)
        return file.readText().replace("\r\n", "\n")
    }

    private fun step(workflow: String, name: String): String {
        val marker = "      - name: $name\n"
        val start = workflow.indexOf(marker)
        assertTrue("missing step in workflow: $name", start >= 0)
        assertEquals("the step must be listed once: $name", start, workflow.lastIndexOf(marker))
        val end = workflow.indexOf("\n      - name: ", start + marker.length)
        return if (end < 0) workflow.substring(start) else workflow.substring(start, end)
    }

    private fun position(workflow: String, name: String): Int =
        workflow.indexOf("      - name: $name\n").also {
            assertTrue("missing step: $name", it >= 0)
        }

    @Test
    fun checkWorkflowBuildsAndroidTestAndRunsTheNewOfflineScriptTests() {
        val workflow = workflow("../.github/workflows/check.yml")
        val buildStep = step(workflow, "Run JVM unit tests, release lint, and build androidTest")
        assertTrue(
            "check.yml must run the JVM suite and release lint",
            buildStep.contains(":app:testDebugUnitTest :app:lintRelease")
        )
        assertTrue(
            "check.yml must compile and package androidTest on every push/PR",
            buildStep.contains(":app:assembleDebugAndroidTest")
        )
        assertTrue(
            "check.yml must run the version-consistency fixture tests",
            workflow.contains("bash scripts/tests/check-version-consistency-test.sh")
        )
        assertTrue(
            "check.yml must run the upgrade-rehearsal fixture tests",
            workflow.contains("bash scripts/tests/upgrade-rehearsal-test.sh")
        )
    }

    @Test
    fun releaseWorkflowTagGateUsesTheStrictVersionChecker() {
        val workflow = workflow("../.github/workflows/release.yml")
        val tagStep = step(workflow, "Check tag matches versionName")
        assertTrue(tagStep.contains("if: startsWith(github.ref, 'refs/tags/')"))
        assertTrue(tagStep.contains("set -euo pipefail"))
        assertTrue(
            "the tag gate must call the strict checker",
            tagStep.contains("python3 scripts/check-version-consistency.py tag")
        )
        assertTrue(tagStep.contains("--version-properties version.properties"))
        assertTrue(tagStep.contains("--ref-name \"\${GITHUB_REF_NAME}\""))
        assertFalse(
            "the old first-line sed parser must be gone",
            tagStep.contains("sed -nE") || tagStep.contains("head -n 1")
        )
        assertTrue(
            "the tag gate must run before the build",
            position(workflow, "Check tag matches versionName") <
                position(workflow, "Run unit tests, release lint, and assembleRelease")
        )
    }

    @Test
    fun releaseWorkflowPackagingStepVerifiesArtifactMetadataBeforeStaging() {
        val workflow = workflow("../.github/workflows/release.yml")
        val packaging = step(workflow, "Verify license packaging and stage release materials")
        assertTrue(packaging.contains("set -euo pipefail"))
        assertTrue(
            "packaging must verify output-metadata.json with the strict checker",
            packaging.contains("python3 scripts/check-version-consistency.py artifact")
        )
        assertTrue(packaging.contains("--version-properties version.properties"))
        assertTrue(packaging.contains("--output-metadata \"\${apk_dir}/output-metadata.json\""))
        val checkAt = packaging.indexOf("python3 scripts/check-version-consistency.py artifact")
        val stagingAt = packaging.indexOf("staging=\"release-materials\"")
        assertTrue("staging marker must exist", stagingAt > 0)
        assertTrue(
            "the metadata check must run before release materials are staged",
            checkAt in 0 until stagingAt
        )
        assertNull(
            "packaging must stay unconditionally success-gated",
            packaging.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("if:") }
        )
        assertFalse(
            "the staging step must not copy the mapping",
            packaging.contains("mapping")
        )
    }
}
