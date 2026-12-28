package io.github.lionelsy.zoteroreader.data.onedrive
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearReport
import kotlinx.coroutines.CancellationException
import java.io.File; import java.nio.file.Files
internal fun deleteRecursivelyCountingRegularFiles(
    target: File,
    listChildren: (File) -> Array<File>? = { it.listFiles() },
    deleteFile: (File) -> Boolean = { it.delete() },
    countsAsCachedFile: (File) -> Boolean = { f ->
        !f.name.startsWith(".") && !f.name.endsWith(".part", ignoreCase = true)
    }
): PdfCacheClearReport {
    if (Files.isSymbolicLink(target.toPath())) return PdfCacheClearReport()
    if (target.isDirectory) {
        val children = safeList(listChildren, target) ?: return PdfCacheClearReport(enumerationFailureCount = 1)
        var report = PdfCacheClearReport()
        for (child in children) report += deleteRecursivelyCountingRegularFiles(child, listChildren, deleteFile, countsAsCachedFile)
        if (safeDelete(deleteFile, target) || !target.exists()) return report
        val remaining = safeList(listChildren, target) ?: return report + PdfCacheClearReport(enumerationFailureCount = 1)
        if (remaining.isEmpty()) return report + PdfCacheClearReport(failedDeletionCount = 1)
        // Directory left with only skipped symlinks is complete: symlinks are never followed.
        if (remaining.all { Files.isSymbolicLink(it.toPath()) }) return report
        return report + PdfCacheClearReport(failedDeletionCount = 1)
    }
    if (!target.exists()) return PdfCacheClearReport()
    val deleted = safeDelete(deleteFile, target)
    return when {
        deleted -> PdfCacheClearReport(deletedFileCount = if (countsAsCachedFile(target)) 1 else 0)
        !target.exists() -> PdfCacheClearReport()
        else -> PdfCacheClearReport(failedDeletionCount = 1)
    }
}
private fun safeList(listChildren: (File) -> Array<File>?, target: File): Array<File>? =
    try { listChildren(target) } catch (ce: CancellationException) { throw ce } catch (e: Error) { throw e } catch (_: Throwable) { null }
private fun safeDelete(deleteFile: (File) -> Boolean, target: File): Boolean =
    try { deleteFile(target) } catch (ce: CancellationException) { throw ce } catch (e: Error) { throw e } catch (_: Throwable) { false }
