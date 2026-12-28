package io.github.lionelsy.zoteroreader.domain
import kotlinx.coroutines.CancellationException
enum class CleanupFailureReason { ENUMERATION_FAILED, DELETE_FAILED, IO_ERROR, UNKNOWN }
sealed interface CleanupStepOutcome { data object Completed : CleanupStepOutcome; data object AlreadyClean : CleanupStepOutcome; data class Failed(val reason: CleanupFailureReason) : CleanupStepOutcome }
enum class CleanupStep { LIBRARY_ROWS, PDF_CACHE, STAGED_PROGRESS }
data class AccountSwitchCleanupReport(
    val libraryRows: CleanupStepOutcome = CleanupStepOutcome.AlreadyClean, val pdfCache: CleanupStepOutcome = CleanupStepOutcome.AlreadyClean,
    val stagedProgress: CleanupStepOutcome = CleanupStepOutcome.AlreadyClean, val noteImageStateInvalidated: Boolean = false
) {
    val isComplete: Boolean get() = libraryRows !is CleanupStepOutcome.Failed && pdfCache !is CleanupStepOutcome.Failed && stagedProgress !is CleanupStepOutcome.Failed
    fun failedSteps(): List<CleanupStep> = buildList {
        if (libraryRows is CleanupStepOutcome.Failed) add(CleanupStep.LIBRARY_ROWS)
        if (pdfCache is CleanupStepOutcome.Failed) add(CleanupStep.PDF_CACHE)
        if (stagedProgress is CleanupStepOutcome.Failed) add(CleanupStep.STAGED_PROGRESS)
    }
}
data class PdfCacheClearReport(val deletedFileCount: Int = 0, val failedDeletionCount: Int = 0, val enumerationFailureCount: Int = 0) {
    val isComplete: Boolean get() = failedDeletionCount == 0 && enumerationFailureCount == 0
    val failedCount: Int get() = failedDeletionCount + enumerationFailureCount
    fun toCleanupStepOutcome(): CleanupStepOutcome = when {
        isComplete -> CleanupStepOutcome.Completed
        failedDeletionCount > 0 -> CleanupStepOutcome.Failed(CleanupFailureReason.DELETE_FAILED)
        else -> CleanupStepOutcome.Failed(CleanupFailureReason.ENUMERATION_FAILED)
    }
    operator fun plus(other: PdfCacheClearReport): PdfCacheClearReport = PdfCacheClearReport(
        deletedFileCount + other.deletedFileCount, failedDeletionCount + other.failedDeletionCount, enumerationFailureCount + other.enumerationFailureCount)
}
class PdfCacheClearIncompleteException(val report: PdfCacheClearReport) : RuntimeException("PDF cache could not be fully cleared")
internal suspend fun runCleanupStep(block: suspend () -> CleanupStepOutcome): CleanupStepOutcome =
    try { block() } catch (ce: CancellationException) { throw ce } catch (e: Error) { throw e } catch (_: Throwable) { CleanupStepOutcome.Failed(CleanupFailureReason.UNKNOWN) }
