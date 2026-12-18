package io.github.lionelsy.zoteroreader.data.onedrive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * JVM behaviour tests for the strict per-key directory resolution used by local note image reads.
 *
 * A user-configured mirror root may itself be a symlink, but the key directory below it must be a
 * real directory reached without traversing a symlink into another key's directory.
 */
class NoteImageKeyDirectoryResolutionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun rootSymlinkIsAllowedWhileKeyDirectorySymlinkIsRejected() {
        val realRoot = tempFolder.newFolder("real_root")
        val keyDir = File(realRoot, "KEYA0001").apply { mkdirs() }
        val rootLink = File(tempFolder.root, "root_link")
        Files.createSymbolicLink(rootLink.toPath(), realRoot.toPath())

        val resolved = OneDrivePathEncoder.canonicalKeyDirectory(rootLink, "KEYA0001")
        assertTrue(
            "a symlinked mirror root must still resolve its real key directory",
            resolved == keyDir.canonicalFile
        )

        val linkedKey = File(realRoot, "KEYB0002")
        Files.createSymbolicLink(linkedKey.toPath(), keyDir.toPath())
        assertFalse(
            "a symlinked key directory must be refused",
            runCatching { OneDrivePathEncoder.canonicalKeyDirectory(realRoot, "KEYB0002") }.isSuccess
        )
    }

    @Test
    fun missingTraversalAndFileKeyDirectoriesAreRejected() {
        val root = tempFolder.newFolder("cache_root")
        File(root, "plain.txt").apply { writeText("not a directory") }

        val invalidSegments = listOf("..", ".", "", "a/b", "a\\b", "bad\u0000key")
        for (segment in invalidSegments) {
            assertFalse(
                "invalid key segment $segment must be refused",
                runCatching { OneDrivePathEncoder.canonicalKeyDirectory(root, segment) }.isSuccess
            )
        }
        assertFalse(
            "a missing key directory must be refused",
            runCatching { OneDrivePathEncoder.canonicalKeyDirectory(root, "MISSING1") }.isSuccess
        )
        assertFalse(
            "a regular file at the key path must be refused",
            runCatching { OneDrivePathEncoder.canonicalKeyDirectory(root, "plain.txt") }.isSuccess
        )
    }
}
