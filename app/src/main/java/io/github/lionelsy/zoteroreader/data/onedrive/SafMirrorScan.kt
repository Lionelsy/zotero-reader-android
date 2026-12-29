package io.github.lionelsy.zoteroreader.data.onedrive

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.withContext
import java.io.InputStream
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Injectable read-only SAF tree provider; JVM tests inject a counting fake. */
internal interface SafTreeQuery {
    fun hasPersistedRead(treeUriString: String): Boolean
    fun isTreeUriParsable(treeUriString: String): Boolean = true
    fun treeRootDocumentId(treeUriString: String): String?
    fun isRootReachable(treeUriString: String, rootDocumentId: String): Boolean
    fun children(treeUriString: String, parentDocumentId: String): List<OneDriveFileManager.SafChildEntry>
    fun documentMetadata(treeUriString: String, documentId: String): OneDriveFileManager.SafChildEntry?
    fun openDocumentStream(treeUriString: String, documentId: String): InputStream?
}

/** Production [SafTreeQuery] over Android ContentResolver (SAF, strictly read-only). */
internal class ContentResolverSafTreeQuery(private val context: Context) : SafTreeQuery {
    private fun parseTreeUri(s: String): Uri? = runCatching { Uri.parse(s) }.getOrNull()
    override fun hasPersistedRead(treeUriString: String): Boolean {
        val treeUri = parseTreeUri(treeUriString) ?: return false
        return runCatching {
            context.contentResolver.persistedUriPermissions.any { it.uri == treeUri && it.isReadPermission }
        }.getOrDefault(false)
    }
    override fun isTreeUriParsable(treeUriString: String): Boolean = parseTreeUri(treeUriString) != null
    override fun treeRootDocumentId(treeUriString: String): String? = parseTreeUri(treeUriString)?.let {
        runCatching { DocumentsContract.getTreeDocumentId(it) }.getOrNull()
    }
    override fun isRootReachable(treeUriString: String, rootDocumentId: String): Boolean {
        val treeUri = parseTreeUri(treeUriString) ?: return false
        return runCatching {
            val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocumentId)
            context.contentResolver.query(rootUri, ARRAY_ID, null, null, null)?.use { it.moveToFirst() } ?: false
        }.getOrDefault(false)
    }
    override fun children(treeUriString: String, parentDocumentId: String): List<OneDriveFileManager.SafChildEntry> {
        val treeUri = parseTreeUri(treeUriString) ?: return emptyList()
        return queryEntries(runCatching { DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId) }.getOrNull())
    }
    override fun documentMetadata(treeUriString: String, documentId: String): OneDriveFileManager.SafChildEntry? {
        val treeUri = parseTreeUri(treeUriString) ?: return null
        return queryEntries(runCatching { DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId) }.getOrNull()).firstOrNull()
    }
    override fun openDocumentStream(treeUriString: String, documentId: String): InputStream? {
        val treeUri = parseTreeUri(treeUriString) ?: return null
        return context.contentResolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId))
    }
    private fun queryEntries(uri: Uri?): List<OneDriveFileManager.SafChildEntry> {
        if (uri == null) return emptyList()
        val result = ArrayList<OneDriveFileManager.SafChildEntry>()
        runCatching {
            context.contentResolver.query(uri, SAF_DOCUMENT_PROJECTION, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                while (cursor.moveToNext()) {
                    val docId = if (idIdx >= 0) cursor.getString(idIdx) else null
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    if (docId.isNullOrBlank() || name.isNullOrBlank()) continue
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty() else ""
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                    val mod = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                    result.add(OneDriveFileManager.SafChildEntry(docId, name, mime, size, mod))
                }
            }
        }
        return result
    }
    private companion object {
        val ARRAY_ID = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val SAF_DOCUMENT_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
    }
}

/** Every input that must invalidate an operation-scoped SAF key-directory mapping. */
internal data class SafMirrorScopeIdentity(
    val treeUri: String, val accountToken: String, val cacheGeneration: Long, val clearEpoch: Long
)

/** Operation-scoped SAF mirror scan handle; callers close it in a finally block. */
internal interface SafMirrorScanScopeHandle : AutoCloseable {
    suspend fun <T> run(block: suspend () -> T): T
    override fun close()
    val retainedKeyDirectoryCount: Int
}

internal sealed interface SafScopedSelectResult {
    data class Resolved(val document: SafMirrorDocument?) : SafScopedSelectResult
    object ScopeInvalid : SafScopedSelectResult
}

internal fun openSafMirrorScanScopeOrNull(service: Any?, targetKeys: Collection<String>): SafMirrorScanScopeHandle? =
    if (targetKeys.isEmpty()) null else (service as? OneDriveFileManager)?.openSafMirrorScanScope(targetKeys)

internal fun OneDriveFileManager.SafChildEntry.toSafMirrorDocument(): SafMirrorDocument =
    SafMirrorDocument(docId, displayName, sizeBytes, lastModified)

internal fun OneDriveFileManager.SafChildEntry.isConsistentWith(selected: SafMirrorDocument): Boolean =
    mimeType != DocumentsContract.Document.MIME_TYPE_DIR && displayName == selected.displayName &&
        (selected.sizeBytes <= 0L || sizeBytes <= 0L || sizeBytes == selected.sizeBytes) &&
        (selected.lastModified <= 0L || lastModified <= 0L || lastModified == selected.lastModified)

internal fun OneDriveFileManager.SafChildEntry.mergeWithSelected(selected: SafMirrorDocument): SafMirrorDocument =
    SafMirrorDocument(selected.docId, displayName, if (sizeBytes > 0L) sizeBytes else selected.sizeBytes,
        if (lastModified > 0L) lastModified else selected.lastModified)

internal fun formatSafTreeLabelForTree(treeUriString: String, rootDocumentId: String?, strings: AppStrings): String {
    val docId = rootDocumentId ?: runCatching { Uri.parse(treeUriString).lastPathSegment }.getOrNull() ?: treeUriString
    return if (docId.startsWith("primary:", ignoreCase = true))
        strings.format(R.string.data_onedrive_file_internal_storage_path, docId.substringAfter(':')) else docId
}

internal class SafMirrorScanScopeImpl(
    private val owner: OneDriveFileManager, private val boundAccess: SafMirrorDocumentAccess,
    private val targetKeys: Set<String>, private val strings: AppStrings,
    private val operationGuard: (ActiveOperation?, String) -> Unit
) : SafMirrorScanScopeHandle, AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SafMirrorScanScopeImpl> { const val TAG = "SafMirrorScan" }
    private val monitor = Any()
    private var closed = false
    private var identity: SafMirrorScopeIdentity? = null
    private var keyDirectories: Map<String, OneDriveFileManager.SafChildEntry>? = null
    private val keyDirectoryChildren = HashMap<String, List<OneDriveFileManager.SafChildEntry>>()
    private var retainedCount = 0
    override val retainedKeyDirectoryCount: Int get() = synchronized(monitor) { retainedCount }
    override suspend fun <T> run(block: suspend () -> T): T = withContext(this) { block() }
    override fun close() { synchronized(monitor) { closed = true; identity = null; keyDirectories = null; keyDirectoryChildren.clear(); retainedCount = 0 } }

    fun selectDocument(
        access: SafMirrorDocumentAccess, query: SafTreeQuery, safeKey: String, attachment: AttachmentEntity,
        treeUriString: String, operation: ActiveOperation?
    ): SafScopedSelectResult = synchronized(monitor) {
        val (rootDocId, label) = prepareLocked(access, query, safeKey, treeUriString, operation, owner.currentSafMirrorScopeIdentity())
            ?: return SafScopedSelectResult.ScopeInvalid
        val keyDirDoc = rootIndexLocked(query, treeUriString, rootDocId, label)[safeKey] ?: return SafScopedSelectResult.Resolved(null)
        val children = keyDirectoryChildren[safeKey] ?: query.children(treeUriString, keyDirDoc.docId).also { keyDirectoryChildren[safeKey] = it }
        if (children.isEmpty()) return SafScopedSelectResult.Resolved(null)
        val matchedDoc = when (val selection = owner.selectBestSafChildOutcome(children, attachment)) {
            is OneDriveFileManager.SafeChildSelection.Selected -> selection.child
            is OneDriveFileManager.SafeChildSelection.NoMatch -> throw LocalMirrorMatchException(selection.reason, selection.candidateNames, attachment.isPdf(), strings)
        }
        SafScopedSelectResult.Resolved(matchedDoc.toSafMirrorDocument())
    }

    fun revalidateDocument(
        access: SafMirrorDocumentAccess, query: SafTreeQuery, safeKey: String, attachment: AttachmentEntity,
        treeUriString: String, document: SafMirrorDocument, operation: ActiveOperation?
    ): SafScopedSelectResult = synchronized(monitor) {
        prepareLocked(access, query, safeKey, treeUriString, operation, owner.currentSafMirrorScopeIdentity()) ?: return SafScopedSelectResult.ScopeInvalid
        val index = keyDirectories ?: return SafScopedSelectResult.ScopeInvalid
        val metadata = query.documentMetadata(treeUriString, document.docId)
        if (metadata != null && metadata.isConsistentWith(document)) {
            operationGuard(operation, safeKey); return SafScopedSelectResult.Resolved(metadata.mergeWithSelected(document))
        }
        keyDirectoryChildren.remove(safeKey)
        val keyDirDoc = index[safeKey] ?: return SafScopedSelectResult.ScopeInvalid
        val freshChildren = query.children(treeUriString, keyDirDoc.docId)
        keyDirectoryChildren[safeKey] = freshChildren
        operationGuard(operation, safeKey)
        if (freshChildren.isEmpty()) return SafScopedSelectResult.Resolved(null)
        val reselected = when (val selection = owner.selectBestSafChildOutcome(freshChildren, attachment)) {
            is OneDriveFileManager.SafeChildSelection.Selected -> selection.child.toSafMirrorDocument()
            is OneDriveFileManager.SafeChildSelection.NoMatch -> null
        }
        SafScopedSelectResult.Resolved(reselected)
    }

    private fun prepareLocked(
        access: SafMirrorDocumentAccess, query: SafTreeQuery, safeKey: String, treeUriString: String,
        operation: ActiveOperation?, currentIdentity: SafMirrorScopeIdentity
    ): Pair<String?, String>? {
        if (closed || access !== boundAccess || safeKey !in targetKeys || treeUriString != currentIdentity.treeUri) return null
        operationGuard(operation, safeKey)
        if (!query.isTreeUriParsable(treeUriString)) return null
        val rootDocId = query.treeRootDocumentId(treeUriString)
        val label = formatSafTreeLabelForTree(treeUriString, rootDocId, strings)
        if (!query.hasPersistedRead(treeUriString)) { resetIndexLocked(); Log.w(TAG, "SAF read permission for local mirror tree is missing or revoked"); throw LocalMirrorPermissionRevokedException(label, strings) }
        rebindIdentityLocked(currentIdentity)
        return rootDocId to label
    }

    private fun resetIndexLocked() { keyDirectories = null; keyDirectoryChildren.clear(); retainedCount = 0 }
    private fun rebindIdentityLocked(current: SafMirrorScopeIdentity) {
        val previous = identity
        if (previous == current) return
        if (previous != null) resetIndexLocked()
        identity = current
    }
    private fun rootIndexLocked(query: SafTreeQuery, treeUriString: String, rootDocId: String?, label: String): Map<String, OneDriveFileManager.SafChildEntry> {
        keyDirectories?.let { return it }
        if (rootDocId == null) throw LocalMirrorUnavailableException(label, strings)
        if (!query.isRootReachable(treeUriString, rootDocId)) { Log.w(TAG, "SAF local mirror tree root is not queryable while resolving an attachment"); throw LocalMirrorUnavailableException(label, strings) }
        val matches = HashMap<String, OneDriveFileManager.SafChildEntry>(targetKeys.size)
        for (child in query.children(treeUriString, rootDocId)) {
            if (child.mimeType == DocumentsContract.Document.MIME_TYPE_DIR && child.displayName in targetKeys) {
                if (!matches.containsKey(child.displayName)) matches[child.displayName] = child
            }
        }
        retainedCount = matches.size; keyDirectories = matches
        return matches
    }
}
