package io.github.lionelsy.zoteroreader.domain

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The application kernel keeps its dependency direction one-way: Kotlin sources under `data/`,
 * `domain/` and `sync/` never import or otherwise reference `io.github.lionelsy.zoteroreader.ui.*`,
 * and the pure domain subpackages `domain/reading` and `domain/translation` stay free of Compose
 * and Android UI types once they exist.
 *
 * This is the permanent source-text guard for the layer boundary: a unit test of any single class
 * cannot observe an import that points back into the UI layer.
 */
class LayerDependencyBoundaryTest {

    private fun mainJavaRoot(): File =
        listOf(File("app/src/main/java"), File("src/main/java"))
            .firstOrNull { it.isDirectory }
            ?: throw AssertionError("app/src/main/java not found from ${File(".").absolutePath}")

    private val kernelRoot = File(mainJavaRoot(), "io/github/lionelsy/zoteroreader")
    private val packages = listOf("data", "domain", "sync")

    private val scanned: List<Pair<String, List<String>>> = packages.flatMap { pkg ->
        val dir = File(kernelRoot, pkg)
        if (!dir.isDirectory) {
            emptyList<Pair<String, List<String>>>()
        } else {
            dir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .sortedBy { it.path }
                .map { it.relativeTo(kernelRoot).invariantSeparatorsPath to it.readLines() }
                .toList()
        }
    }

    @Test
    fun dataDomainSyncSourcesNeverImportUi() {
        assertKernelScanIsNonVacuous()
        val hits = scanned.flatMap { (rel, lines) ->
            lines.mapIndexedNotNull { index, line ->
                if (line.trimStart().startsWith("import io.github.lionelsy.zoteroreader.ui.")) {
                    "$rel:${index + 1}: ${line.trim()}"
                } else {
                    null
                }
            }
        }
        assertTrue(
            "data/domain/sync must not import io.github.lionelsy.zoteroreader.ui.* (${hits.size} hits):\n" +
                hits.joinToString("\n"),
            hits.isEmpty()
        )
    }

    @Test
    fun kernelBoundaryScanCoversPackagesAndStableAnchors() {
        assertKernelScanIsNonVacuous()
        assertPureDomainSubpackagesUseNoUiTypes()
    }

    @Test
    fun kernelSourcesDoNotReferenceUiPackagesOutsideCommentsAndImports() {
        val uiPackageReference = Regex("""\bio\.github\.lionelsy\.zoteroreader\.ui\.""")
        val hits = scanned.flatMap { (rel, lines) ->
            val strippedLines = stripComments(lines.joinToString("\n")).split('\n')
            strippedLines.mapIndexedNotNull { index, strippedLine ->
                val trimmed = strippedLine.trimStart()
                if (trimmed.isEmpty() || trimmed.startsWith("import ")) {
                    null
                } else if (uiPackageReference.containsMatchIn(strippedLine)) {
                    "$rel:${index + 1}: ${lines.getOrNull(index)?.trim().orEmpty()}"
                } else {
                    null
                }
            }
        }
        assertTrue(
            "data/domain/sync code must not reference ui.* by fully qualified name (${hits.size} hits):\n" +
                hits.joinToString("\n"),
            hits.isEmpty()
        )
    }

    private fun assertKernelScanIsNonVacuous() {
        packages.forEach { pkg ->
            assertTrue("missing kernel package $pkg", File(kernelRoot, pkg).isDirectory)
            assertTrue(
                "kernel package $pkg must contain at least one Kotlin source",
                scanned.any { (rel, _) -> rel.startsWith("$pkg/") }
            )
        }
        val relPaths = scanned.map { it.first }
        relPaths.forEach { rel ->
            assertTrue(
                "scanned source outside data/domain/sync: $rel",
                rel.startsWith("data/") || rel.startsWith("domain/") || rel.startsWith("sync/")
            )
        }
        assertTrue(
            "scanner must find kernel sources (was ${scanned.size})",
            scanned.size >= 80
        )
        listOf(
            "data/prefs/AppPreferences.kt",
            "data/onedrive/PdfCacheManager.kt",
            "data/onedrive/TranslationBatchModels.kt",
            "data/backup/ConfigBackup.kt",
            "data/onedrive/OneDriveFileManager.kt",
            "domain/Contracts.kt",
            "sync/SyncController.kt",
            "sync/transfer/PdfTransferCoordinator.kt"
        ).forEach { anchor ->
            assertTrue("scanner must include $anchor", relPaths.contains(anchor))
        }
        val uiOrBuildPaths = relPaths.filter {
            "/ui/" in it || it.startsWith("ui/") || "/build/" in it || it.startsWith("build/")
        }
        assertTrue(
            "kernel scan must not descend into ui/ or build dirs: $uiOrBuildPaths",
            uiOrBuildPaths.isEmpty()
        )
    }

    private fun assertPureDomainSubpackagesUseNoUiTypes() {
        val forbiddenImports = listOf(
            "import androidx.compose.",
            "import android.graphics.",
            "import android.content.",
            "import android.app.",
            "import android.view.",
            "import android.widget."
        )
        listOf("domain/reading", "domain/translation").forEach { subpackage ->
            val dir = File(kernelRoot, subpackage)
            if (!dir.isDirectory) return@forEach
            val hits = mutableListOf<String>()
            dir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .sortedBy { it.path }
                .forEach { file ->
                    val rel = file.relativeTo(kernelRoot).invariantSeparatorsPath
                    file.readLines().forEachIndexed { index, line ->
                        val trimmed = line.trimStart()
                        if (forbiddenImports.any { trimmed.startsWith(it) }) {
                            hits += "$rel:${index + 1}: ${line.trim()}"
                        }
                    }
                }
            assertTrue(
                "$subpackage must stay free of Compose and Android UI imports (${hits.size} hits):\n" +
                    hits.joinToString("\n"),
                hits.isEmpty()
            )
        }
    }

    private fun stripComments(source: String): String =
        stripLineComments(stripBlockComments(source))

    private fun stripBlockComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> {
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
}
