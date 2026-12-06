package io.github.lionelsy.zoteroreader.data.onedrive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Quality backlog onedrive-3, wiring half. SAF staging needs a `ContentResolver`, which the plain
 * JVM cannot provide, so this class pins how `resolveSafMirrorFile` uses the pieces that are
 * executed for real in [SafMirrorStagingTest] (`decideMirrorStage`, `stageMirrorCopy`,
 * `judgeStagedMirrorCopy`).
 *
 * The old path copied the local file into a `.part` and moved it over whatever `pdf_cache/<KEY>/`
 * already held, checking only that the copy was non-empty. A copy downloaded from OneDrive (for
 * example the one "重新下载" had just repaired) was replaced by a stale or truncated local file.
 */
class SafMirrorStagingContractTest {

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(text: String, startMarker: String, endMarker: String): String {
        val start = text.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = text.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return text.substring(start, end)
    }

    @Test
    fun safPathDecidesBeforeStagingAndNeverSwapsACopyItDidNotJudge() {
        val safPath = blockBetween(
            source("data/onedrive/OneDriveFileManager.kt"),
            "    private suspend fun resolveSafMirrorFile(",
            "    internal suspend fun stageMirrorCopy("
        )

        val decide = safPath.indexOf("decideMirrorStage(")
        val stage = safPath.indexOf("stageMirrorCopy(")
        assertTrue("the SAF path must decide whether the local file may replace the copy first", decide >= 0)
        assertTrue("and only then stage it", stage > decide)
        assertFalse(
            "the swap belongs to the verified stage; the SAF path must not move the .part itself",
            safPath.contains("atomicMoveFile(partFile, targetFile)")
        )
        assertTrue(
            "a copy that contradicts Zotero's record must become a typed local-folder reason",
            safPath.contains("throw LocalMirrorCopyMismatchException(")
        )
    }

    @Test
    fun stagedCopyIsJudgedBeforeItReplacesTheExistingFile() {
        val stage = blockBetween(
            source("data/onedrive/OneDriveFileManager.kt"),
            "    internal suspend fun stageMirrorCopy(",
            "    internal data class SafChildEntry("
        )

        val judge = stage.indexOf("judgeStagedMirrorCopy(")
        val swap = stage.indexOf("atomicMoveFile(partFile, targetFile)")
        assertTrue("the staged copy must be judged", judge >= 0)
        assertTrue("and only a judged copy may be swapped in", swap > judge)
    }
}
