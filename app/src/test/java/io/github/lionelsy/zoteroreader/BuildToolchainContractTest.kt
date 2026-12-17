package io.github.lionelsy.zoteroreader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The Android build tools version is part of the reproducible toolchain. `app/build.gradle.kts`
 * must pin it explicitly, and the Docker image and both CI workflows must install the same
 * version, so no build silently falls back to AGP's default build tools.
 */
class BuildToolchainContractTest {

    private companion object {
        const val EXPECTED_BUILD_TOOLS = "35.0.0"
        const val NORMAL = 0
        const val LINE_COMMENT = 1
        const val BLOCK_COMMENT = 2
        const val STRING = 3
        const val RAW_STRING = 4
        const val CHAR = 5
    }

    @Test
    fun buildToolsVersionIsPinnedAndMatchesDockerAndCi() {
        val buildFile = repoFile("../app/build.gradle.kts")
        val declared = declaredBuildTools(buildFile.readText())
        assertTrue(
            "app/build.gradle.kts android block must declare buildToolsVersion = " +
                "\"$EXPECTED_BUILD_TOOLS\"; found $declared",
            declared.isNotEmpty()
        )
        declared.forEach { value ->
            assertEquals(
                "buildToolsVersion must be pinned to $EXPECTED_BUILD_TOOLS",
                EXPECTED_BUILD_TOOLS,
                value
            )
        }

        val toolchainFiles = listOf(
            "docker/Dockerfile" to "../docker/Dockerfile",
            ".github/workflows/check.yml" to "../.github/workflows/check.yml",
            ".github/workflows/release.yml" to "../.github/workflows/release.yml"
        )
        for ((label, path) in toolchainFiles) {
            val installed = installedBuildTools(repoFile(path))
            assertTrue(
                "$label must install build-tools;$EXPECTED_BUILD_TOOLS; found $installed",
                installed.isNotEmpty()
            )
            assertEquals(
                "$label installed build-tools must match app/build.gradle.kts buildToolsVersion",
                setOf(EXPECTED_BUILD_TOOLS),
                installed
            )
        }
    }

    private fun repoFile(relativePath: String): File {
        val file = File(relativePath)
        assertTrue("missing file: ${file.absolutePath}", file.isFile)
        return file
    }

    private fun declaredBuildTools(source: String): List<String> {
        val block = androidBlock(source)
        val commentless = sanitizeKotlin(block, blankStrings = false, blankComments = true)
        return Regex("\\bbuildToolsVersion\\s*=\\s*\"([^\"]+)\"")
            .findAll(commentless)
            .map { it.groupValues[1] }
            .toList()
    }

    private fun installedBuildTools(file: File): Set<String> {
        val lines = file.readText().replace("\r\n", "\n").split("\n")
        val withoutCommentLines = lines.joinToString("\n") { line ->
            if (line.trimStart().startsWith("#")) "" else line
        }
        return Regex("build-tools;([0-9][0-9A-Za-z._-]*)")
            .findAll(withoutCommentLines)
            .map { it.groupValues[1] }
            .toSet()
    }

    private fun androidBlock(source: String): String {
        val braceSafe = sanitizeKotlin(source, blankStrings = true, blankComments = true)
        val header = Regex("\\bandroid\\s*\\{").find(braceSafe)
            ?: error("app/build.gradle.kts has no android {} block")
        val open = header.range.last
        var depth = 0
        var close = -1
        for (index in open until braceSafe.length) {
            when (braceSafe[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        close = index
                        break
                    }
                }
            }
        }
        assertTrue("unterminated android {} block in app/build.gradle.kts", close > open)
        return source.substring(open + 1, close)
    }

    /**
     * Replace comments and, when asked, string literals with spaces without changing the length
     * of the source. Brace matching can then ignore braces inside strings and comments while
     * indices still point into the original text.
     */
    private fun sanitizeKotlin(source: String, blankStrings: Boolean, blankComments: Boolean): String {
        val out = StringBuilder(source.length)
        var index = 0
        var state = NORMAL

        fun emitChar(c: Char, blank: Boolean) {
            out.append(if (blank) (if (c == '\n') '\n' else ' ') else c)
        }

        fun emitText(text: String, blank: Boolean) {
            if (blank) text.forEach { emitChar(it, true) } else out.append(text)
        }

        while (index < source.length) {
            val c = source[index]
            when (state) {
                NORMAL -> when {
                    c == '/' && index + 1 < source.length && source[index + 1] == '/' -> {
                        out.append("  ")
                        index += 2
                        state = LINE_COMMENT
                    }
                    c == '/' && index + 1 < source.length && source[index + 1] == '*' -> {
                        out.append("  ")
                        index += 2
                        state = BLOCK_COMMENT
                    }
                    c == '"' && source.startsWith("\"\"\"", index) -> {
                        emitText("\"\"\"", blankStrings)
                        index += 3
                        state = RAW_STRING
                    }
                    c == '"' -> {
                        emitChar(c, blankStrings)
                        index++
                        state = STRING
                    }
                    c == '\'' -> {
                        emitChar(c, blankStrings)
                        index++
                        state = CHAR
                    }
                    else -> {
                        out.append(c)
                        index++
                    }
                }
                LINE_COMMENT -> {
                    if (c == '\n') {
                        out.append('\n')
                        state = NORMAL
                    } else {
                        emitChar(c, blankComments)
                    }
                    index++
                }
                BLOCK_COMMENT -> {
                    if (c == '*' && index + 1 < source.length && source[index + 1] == '/') {
                        emitText("*/", blankComments)
                        index += 2
                        state = NORMAL
                    } else {
                        emitChar(c, blankComments)
                        index++
                    }
                }
                STRING -> {
                    if (c == '\\' && index + 1 < source.length) {
                        emitChar(c, blankStrings)
                        emitChar(source[index + 1], blankStrings)
                        index += 2
                    } else if (c == '"') {
                        emitChar(c, blankStrings)
                        index++
                        state = NORMAL
                    } else {
                        emitChar(c, blankStrings)
                        index++
                    }
                }
                RAW_STRING -> {
                    if (source.startsWith("\"\"\"", index)) {
                        emitText("\"\"\"", blankStrings)
                        index += 3
                        state = NORMAL
                    } else {
                        emitChar(c, blankStrings)
                        index++
                    }
                }
                else -> {
                    if (c == '\\' && index + 1 < source.length) {
                        emitChar(c, blankStrings)
                        emitChar(source[index + 1], blankStrings)
                        index += 2
                    } else if (c == '\'') {
                        emitChar(c, blankStrings)
                        index++
                        state = NORMAL
                    } else {
                        emitChar(c, blankStrings)
                        index++
                    }
                }
            }
        }
        return out.toString()
    }
}
