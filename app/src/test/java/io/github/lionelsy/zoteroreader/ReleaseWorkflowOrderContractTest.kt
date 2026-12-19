package io.github.lionelsy.zoteroreader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The release workflow's license gate runs before the APK is uploaded, and the reports are
 * uploaded whatever the outcome.
 *
 * Until 2026-12-06 the gate (`scripts/license-check.sh`) ran after the upload, so a build whose
 * dependency list disagreed with `NOTICE` was already a downloadable artifact when the job turned
 * red. The workflow only runs on a pushed `v*` tag or by hand, and the repository owner has not
 * authorised a run, so nothing here has been observed on GitHub Actions. What can be pinned
 * without a run is the file itself: the order of the steps and the `if` each one carries.
 *
 * The workflow has no other reader. If it is split into jobs, this is the test to rewrite.
 */
class ReleaseWorkflowOrderContractTest {

    private companion object {
        const val GATE = "Verify NOTICE dependency list and embedded OkHttp PSL NOTICE"
        const val APK_UPLOAD = "Upload unsigned release APK and license materials"
        const val MAPPING_UPLOAD = "Upload release mapping"
        val REPORT_UPLOADS = listOf("Upload unit test reports", "Upload lint reports")
    }

    private fun workflow(): String {
        val file = File("../.github/workflows/release.yml")
        assertTrue("missing release workflow: ${file.absolutePath}", file.isFile)
        return file.readText().replace("\r\n", "\n")
    }

    /** One step, from its `- name:` line up to the next step's `- name:` line. */
    private fun step(workflow: String, name: String): String {
        val marker = "      - name: $name\n"
        val start = workflow.indexOf(marker)
        assertTrue("missing step in release.yml: $name", start >= 0)
        assertEquals("the step must be listed once: $name", start, workflow.lastIndexOf(marker))
        val end = workflow.indexOf("\n      - name: ", start + marker.length)
        return if (end < 0) workflow.substring(start) else workflow.substring(start, end)
    }

    private fun position(workflow: String, name: String): Int =
        workflow.indexOf("      - name: $name\n").also { assertTrue("missing step: $name", it >= 0) }

    /**
     * The condition a step carries (`success()`, `always()`, `failure()`, an expression), or null
     * when it carries none. Read line by line: a step is several lines, so an anchored pattern has
     * to be multi-line, or it never matches and "there is no `if`" would hold for any file.
     */
    private fun conditional(step: String): String? =
        step.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("if:") }
            ?.removePrefix("if:")
            ?.trim()
            ?.trim('\'')

    @Test
    fun theLicenseGateRunsAfterTheBuild_andBeforeTheApkIsUploaded() {
        val workflow = workflow()
        val build = position(workflow, "Run unit tests, release lint, and assembleRelease")
        val packaging = position(workflow, "Verify license packaging and stage release materials")
        val gate = position(workflow, GATE)
        val upload = position(workflow, APK_UPLOAD)

        assertTrue("the gate reads the built APK, so the build comes first", build in 0 until gate)
        assertTrue("staging the materials comes first: the upload hands that directory over", packaging < gate)
        assertTrue(
            "a build that fails the license gate must never become an uploaded artifact",
            gate < upload
        )
        // The gate is the real script and it is not optional: no `if` can skip it.
        val step = step(workflow, GATE)
        assertTrue(step.contains("bash scripts/license-check.sh --runner gradle"))
        assertNull("no condition may skip the gate", conditional(step))
        // `set -euo pipefail`: a failing check fails the step instead of printing and moving on.
        assertTrue(step.contains("set -euo pipefail"))
    }

    @Test
    fun theApkIsUploadedOnlyWhenEveryStepBeforeItSucceeded() {
        val upload = step(workflow(), APK_UPLOAD)
        // No `if` means the default `success()`: one failed step above, and this is skipped.
        assertNull(
            "the APK upload must carry no condition: the default is what keeps a failed build " +
                "from being uploaded",
            conditional(upload)
        )
        assertTrue(upload.contains("path: release-materials/"))
        assertTrue(upload.contains("if-no-files-found: error"))
    }

    @Test
    fun theReleaseMappingIsUploadedSeparatelyAfterTheLicenseGate() {
        val workflow = workflow()
        val gate = position(workflow, GATE)
        val mapping = position(workflow, MAPPING_UPLOAD)
        assertTrue(
            "the R8 mapping must only be archived after the license gate passed",
            gate < mapping
        )
        val upload = step(workflow, MAPPING_UPLOAD)
        assertNull(
            "the mapping upload must carry no condition: the default is what keeps a build " +
                "that failed the gate from leaving a mapping artifact behind",
            conditional(upload)
        )
        assertTrue(upload.contains("name: zoterood-release-mapping"))
        assertTrue(upload.contains("path: app/build/outputs/mapping/release/mapping.txt"))
        assertTrue(upload.contains("if-no-files-found: error"))
        assertFalse(
            "the mapping must stay out of the staged release materials",
            upload.contains("release-materials/")
        )
        assertFalse(
            "the APK upload hands over release materials only, never the mapping",
            step(workflow, APK_UPLOAD).contains("mapping")
        )
        assertFalse(
            "the staging step must not copy the mapping into release-materials",
            step(workflow, "Verify license packaging and stage release materials").contains("mapping")
        )
    }

    @Test
    fun theReportsAreUploadedWhateverTheGateDecided() {
        val workflow = workflow()
        for (name in REPORT_UPLOADS) {
            val upload = step(workflow, name)
            assertEquals(
                "$name must not depend on the job's outcome",
                "always()",
                conditional(upload)
            )
            // A build that fails before Gradle writes a report has none to upload: that is a
            // warning, not a second failure hiding the first.
            assertTrue(upload.contains("if-no-files-found: warn"))
            assertTrue("$name must follow the APK upload so the gate is never delayed by it", position(workflow, name) > position(workflow, APK_UPLOAD))
        }
        assertTrue(
            step(workflow, REPORT_UPLOADS[0]).contains("app/build/reports/tests/testDebugUnitTest/")
        )
        assertTrue(step(workflow, REPORT_UPLOADS[1]).contains("app/build/reports/lint-results-release."))
    }

    @Test
    fun theWorkflowStillHasNoWayToPublish() {
        // What a file can show: a read-only token, no action that would create a release, and no
        // secret at all reaching the job, so no signing key can either.
        val workflow = workflow()
        assertTrue(workflow.contains("permissions:\n  contents: read\n"))
        assertFalse("CI must not create a release", workflow.contains("softprops/action-gh-release"))
        assertFalse(workflow.contains("create-release"))
        assertFalse("the job must load no secret", workflow.contains("secrets."))
        assertTrue(workflow.contains("CI must never sign a release"))
    }
}
