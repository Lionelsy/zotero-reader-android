package io.github.lionelsy.zoteroreader.ui.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 系统 CreateDocument 回调的结果分派（RULINGS A2.1/A2.2）。 */
internal enum class BackupExportPickerAction {
    /** 用户取消选择器（uri == null）：清零已捕获口令后静默返回。 */
    Ignore,
    /** uri != null 且口令仍在：既有正常导出分支。 */
    Export,
    /** uri != null 但口令因重建/进程回收丢失：best-effort 清理 + 中断提示。 */
    CleanupInterrupted
}

internal fun backupExportPickerAction(
    hasUri: Boolean,
    hasPassphrase: Boolean
): BackupExportPickerAction = when {
    !hasUri -> BackupExportPickerAction.Ignore
    !hasPassphrase -> BackupExportPickerAction.CleanupInterrupted
    else -> BackupExportPickerAction.Export
}

/** 新建空导出文档的最大可删年龄：10 分钟。 */
internal const val EMPTY_EXPORT_MAX_AGE_MILLIS: Long = 600_000L

/** 允许 provider 修改时间略超本机时钟的宽容量：60 秒。 */
internal const val EMPTY_EXPORT_CLOCK_SKEW_MILLIS: Long = 60_000L

/**
 * 保守判定“本次 CreateDocument 新建的 0 字节空文档”：全部条件成立才 true；任何未知/不满足一律 false。
 * 纯函数、无 Android 依赖。
 */
internal fun shouldDeleteCreatedEmptyDocument(
    isDocumentUri: Boolean,
    sizeBytes: Long?,
    lastModifiedMillis: Long?,
    supportsDelete: Boolean,
    nowMillis: Long,
    maxAgeMillis: Long = EMPTY_EXPORT_MAX_AGE_MILLIS,
    clockSkewMillis: Long = EMPTY_EXPORT_CLOCK_SKEW_MILLIS
): Boolean {
    if (!isDocumentUri) return false
    if (sizeBytes != 0L) return false                 // null / -1 / > 0 均否
    if (!supportsDelete) return false
    if (lastModifiedMillis == null || lastModifiedMillis <= 0L) return false
    val age = nowMillis - lastModifiedMillis
    return age >= -clockSkewMillis && age <= maxAgeMillis
}

/** SAF 文档元数据（纯 JVM；null 表示该列缺失/为 null/无法读取）。 */
internal data class BackupDocumentMetadata(
    val sizeBytes: Long?,
    val lastModifiedMillis: Long?,
    val supportsDelete: Boolean?
)

/**
 * 纯 JVM 删除决策核心 seam（ADDENDUM §2）：Android adapter 只负责把平台调用映射为三个 lambda/值。
 * 冻结语义：
 *  - `!isDocumentUri` → 直接 false，**不调用** [queryMetadata] / [deleteDocument]；
 *  - [queryMetadata] 返回 null → false，不调用 [deleteDocument]；
 *  - 仅当 [shouldDeleteCreatedEmptyDocument] 为 true（`supportsDelete == true` 才等价 true）才调用
 *    [deleteDocument] 并返回其结果；
 *  - 任意 `CancellationException` 原样重抛；`Error` 原样重抛；其余 `Exception` 吞为 false；
 *  - 不日志、无 Android 依赖；可重复调用且无内部状态（第二次调用若 metadata 不再满足即返回 false）。
 */
internal fun deleteCreatedEmptyBackupDocumentCore(
    isDocumentUri: Boolean,
    queryMetadata: () -> BackupDocumentMetadata?,
    deleteDocument: () -> Boolean,
    nowMillis: Long,
    maxAgeMillis: Long = EMPTY_EXPORT_MAX_AGE_MILLIS,
    clockSkewMillis: Long = EMPTY_EXPORT_CLOCK_SKEW_MILLIS
): Boolean {
    return try {
        if (!isDocumentUri) return false
        val metadata = queryMetadata() ?: return false
        if (!shouldDeleteCreatedEmptyDocument(
                isDocumentUri = true,
                sizeBytes = metadata.sizeBytes,
                lastModifiedMillis = metadata.lastModifiedMillis,
                supportsDelete = metadata.supportsDelete == true,
                nowMillis = nowMillis,
                maxAgeMillis = maxAgeMillis,
                clockSkewMillis = clockSkewMillis
            )
        ) {
            return false
        }
        deleteDocument()
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Error) {
        throw e
    } catch (_: Exception) {
        false
    }
}

/**
 * 导出中断清理协调（RULINGS A2.2），冻结语义：
 *  - [onFeedback] 先于 [runAction] 同步调用**恰好一次**（调用线程即 CreateDocument 回调的主线程），
 *    不依赖 ConfigBackupActionGate 是否接受清理动作；因此 gate 忙丢弃块时提示仍送达。
 *  - 删除只通过 [runAction] 提交（ViewModel 作用域）；块内 `withContext(ioDispatcher)`（默认
 *    Dispatchers.IO）调用 [deleteDocument]，绝不在调用线程/主线程做 ContentResolver IO。
 *  - 块内 `deleteDocument` 的 `CancellationException` 原样重抛、其它 `Exception` 吞为 false、
 *    `Error` 经 `catch (e: Error) { throw e }` 原样重抛；返回值 true/false 均静默忽略（失败不崩溃、不打印 URI/文件名/异常消息）。
 */
internal fun handleInterruptedBackupExport(
    runAction: (suspend () -> Unit) -> Unit,
    onFeedback: () -> Unit,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    deleteDocument: suspend () -> Boolean
) {
    onFeedback()
    runAction {
        withContext(ioDispatcher) {
            try {
                deleteDocument()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Error) { throw e } catch (_: Exception) {
                false
            }
        }
        Unit
    }
}
