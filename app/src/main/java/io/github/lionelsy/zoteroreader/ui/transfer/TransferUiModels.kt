package io.github.lionelsy.zoteroreader.ui.transfer

import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchPlan
import io.github.lionelsy.zoteroreader.domain.translation.TranslationDownloadScope
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference

/**
 * One pending bottom confirmation card shared by list multi-select and collection prefetch.
 * The plan is a snapshot taken on IO for [scope] / [formatPreference]; while [updating] is true
 * the user has changed a policy pill and the debounced recomputation has not landed yet.
 */
data class BatchDownloadConfirmState(
    val requestId: Long,
    val sourceLabel: String,
    val plan: TranslationBatchPlan,
    val scope: TranslationDownloadScope,
    val formatPreference: TranslationFormatPreference,
    val updating: Boolean = false,
    val errorMessage: String? = null,
    val originCollectionKey: String? = null,
    val originCollectionName: String? = null
) {
    val canStart: Boolean
        get() = !updating && errorMessage == null && plan.downloadTargets.isNotEmpty()
}
