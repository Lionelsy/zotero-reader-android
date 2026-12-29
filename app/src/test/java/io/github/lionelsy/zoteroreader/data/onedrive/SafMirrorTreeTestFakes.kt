package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.notes.NoteImageLocalResolver
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageAttachmentMetadataSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLimits
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

/** Tree URI used by the shared SAF mirror scan fixture. */
internal const val SAF_TEST_TREE_URI = "content://test/tree/root"

/** MIME type of a SAF directory document. */
internal const val SAF_TEST_DIR_MIME = "vnd.android.document/directory"

/** MIME type of a PDF document. */
internal const val SAF_TEST_PDF_MIME = "application/pdf"

/** MIME type of a PNG note image. */
internal const val SAF_TEST_IMAGE_MIME = "image/png"

/** Default last-modified timestamp of seeded SAF documents. */
internal const val SAF_TEST_LAST_MODIFIED = 1_700_000_000_000L

/** Builds a SAF child entry with the shared defaults. */
internal fun safChildEntry(
    docId: String,
    displayName: String,
    mimeType: String = SAF_TEST_PDF_MIME,
    sizeBytes: Long = 0L,
    lastModified: Long = SAF_TEST_LAST_MODIFIED
): OneDriveFileManager.SafChildEntry =
    OneDriveFileManager.SafChildEntry(docId, displayName, mimeType, sizeBytes, lastModified)

/** Builds a SAF directory entry named [displayName]. */
internal fun safDirEntry(
    displayName: String,
    dirDocId: String = "dir-$displayName"
): OneDriveFileManager.SafChildEntry =
    safChildEntry(
        docId = dirDocId,
        displayName = displayName,
        mimeType = SAF_TEST_DIR_MIME,
        sizeBytes = 0L,
        lastModified = 0L
    )

/** Deterministic PDF-shaped bytes: [size] percent signs. */
internal fun safPdfDocumentBytes(size: Int = 59): ByteArray = ByteArray(size) { 0x25 }

private const val SAF_TEST_PNG_HEADER_BYTES = 24

/**
 * Deterministic PNG bytes of [totalBytes] length whose header advertises [width] x [height].
 * The header satisfies the note image format parser; trailing bytes are padding set to [fill].
 */
internal fun safTestPng(width: Int = 1, height: Int = 1, totalBytes: Int = 33, fill: Byte = 0): ByteArray {
    require(width > 0 && height > 0) { "width and height must be positive" }
    require(totalBytes >= SAF_TEST_PNG_HEADER_BYTES) {
        "a PNG header needs at least $SAF_TEST_PNG_HEADER_BYTES bytes"
    }
    val out = ByteArray(totalBytes) { fill }
    byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(out, 0)
    writeBigEndian32(out, 8, 13L)
    out[12] = 'I'.code.toByte()
    out[13] = 'H'.code.toByte()
    out[14] = 'D'.code.toByte()
    out[15] = 'R'.code.toByte()
    writeBigEndian32(out, 16, width.toLong())
    writeBigEndian32(out, 20, height.toLong())
    return out
}

private fun writeBigEndian32(target: ByteArray, offset: Int, value: Long) {
    target[offset] = ((value ushr 24) and 0xFF).toByte()
    target[offset + 1] = ((value ushr 16) and 0xFF).toByte()
    target[offset + 2] = ((value ushr 8) and 0xFF).toByte()
    target[offset + 3] = (value and 0xFF).toByte()
}

/** Testing preferences whose local mirror path already points at [treeUri]. */
internal fun safTestPreferences(
    strings: AppStrings,
    treeUri: String = SAF_TEST_TREE_URI
): AppPreferences = AppPreferences.createForTesting(strings = strings).apply {
    localStorageMirrorPath = treeUri
}

/** Builds a note image attachment row for [NoteImageLocalResolver]. */
internal fun safTestNoteImageAttachment(
    key: String,
    filename: String = "diagram.png",
    contentType: String = SAF_TEST_IMAGE_MIME,
    parentItemKey: String = "ITEM0001",
    localCachePath: String? = null,
    cachedSizeBytes: Long = 0L,
    isDeleted: Boolean = false
): AttachmentEntity = AttachmentEntity(
    key = key,
    parentItemKey = parentItemKey,
    filename = filename,
    contentType = contentType,
    localCachePath = localCachePath,
    cachedSizeBytes = cachedSizeBytes,
    isDeleted = isDeleted
)

/**
 * In-memory attachment metadata source for [NoteImageLocalResolver] that records every
 * requested key list so tests can assert which keys reached local resolution.
 */
internal class SafMirrorNoteImageMetadataSource(
    var rows: Map<String, AttachmentEntity> = emptyMap()
) : NoteImageAttachmentMetadataSource {
    /** One snapshot per loadAttachments call, in call order. */
    val loadCalls = ArrayList<List<String>>()

    /** Every key requested across calls, in request order. */
    val requestedKeys = ArrayList<String>()

    override suspend fun loadAttachments(keys: List<String>): List<AttachmentEntity> {
        loadCalls.add(keys.toList())
        requestedKeys.addAll(keys)
        return keys.mapNotNull { rows[it] }
    }
}

/**
 * Deterministic in-memory [SafTreeQuery] that records root, key-directory, metadata and open
 * calls. Maps may be edited directly to model a provider whose tree changes between phases.
 */
internal class CountingSafTreeQuery : SafTreeQuery {
    private val dirMime = "vnd.android.document/directory"
    val roots = HashMap<String, MutableList<OneDriveFileManager.SafChildEntry>>()
    val childrenByParent = HashMap<String, MutableList<OneDriveFileManager.SafChildEntry>>()
    val metadata = HashMap<String, OneDriveFileManager.SafChildEntry?>()
    val blobs = HashMap<String, ByteArray>()
    var readGrant: (String) -> Boolean = { true }
    /** When true, each non-root key-directory children() call flips readGrant to false on return. */
    var revokeAfterKeyDirChildren: Boolean = false
    /** Optional hook fired after each non-root children() call returns (also on revalidate's second key-dir query; keep it idempotent). */
    var onKeyDirChildren: (() -> Unit)? = null
    /** Optional hook fired at the start of documentMetadata() before the entry is read (keep it idempotent). */
    var onDocumentMetadata: ((String) -> Unit)? = null
    /** Optional hook fired after each root children() call records its counters and copies its rows (keep it idempotent). */
    var onRootChildren: (() -> Unit)? = null
    var rootReachable: (String) -> Boolean = { true }
    var uriParsable: (String) -> Boolean = { true }
    val rootCalls = ArrayList<String>(); val rootRowsVisited = ArrayList<Int>()
    val keyDirCalls = ArrayList<Pair<String, String>>(); val metadataCalls = ArrayList<Pair<String, String>>()
    val openCalls = ArrayList<Pair<String, String>>()
    fun seedKeyDir(treeUri: String, key: String, dirDocId: String = "dir-$key") {
        roots.getOrPut(treeUri) { ArrayList() }.add(OneDriveFileManager.SafChildEntry(dirDocId, key, dirMime, 0L, 0L))
    }
    fun seedPdf(treeUri: String, key: String, filename: String = "Paper.pdf", bytes: ByteArray = ByteArray(59) { 0x25 },
        lastModified: Long = 1_700_000_000_000L, docId: String = "doc-$key", dirDocId: String = "dir-$key") {
        seedKeyDir(treeUri, key, dirDocId)
        val entry = OneDriveFileManager.SafChildEntry(docId, filename, "application/pdf", bytes.size.toLong(), lastModified)
        childrenByParent.getOrPut("$treeUri|$dirDocId") { ArrayList() }.add(entry)
        metadata[docId] = entry; blobs[docId] = bytes
    }

    /** Adds a raw entry to the root listing of [treeUri]. */
    fun seedRootEntry(
        treeUri: String,
        entry: OneDriveFileManager.SafChildEntry
    ): OneDriveFileManager.SafChildEntry {
        roots.getOrPut(treeUri) { ArrayList() }.add(entry)
        return entry
    }

    /** Adds a directory entry to the root listing without seeding any children or metadata. */
    fun seedRootDir(
        treeUri: String,
        displayName: String,
        dirDocId: String = "dir-$displayName"
    ): OneDriveFileManager.SafChildEntry = seedRootEntry(treeUri, safDirEntry(displayName, dirDocId))

    /** Adds [count] non-target directory entries to the root listing of [treeUri]. */
    fun seedDecoyDirs(treeUri: String, count: Int, prefix: String = "DECOY", startIndex: Int = 0) {
        val list = roots.getOrPut(treeUri) { ArrayList() }
        for (index in startIndex until startIndex + count) {
            list.add(safDirEntry("$prefix$index", "dir-$prefix-$index"))
        }
    }

    /** Returns the mutable children of [dirDocId] under [treeUri], creating the list when absent. */
    fun childrenOf(treeUri: String, dirDocId: String): MutableList<OneDriveFileManager.SafChildEntry> =
        childrenByParent.getOrPut("$treeUri|$dirDocId") { ArrayList() }

    /** Replaces the children of [dirDocId] under [treeUri] with [entries]. */
    fun setKeyDirChildren(
        treeUri: String,
        dirDocId: String,
        entries: List<OneDriveFileManager.SafChildEntry>
    ) {
        childrenByParent["$treeUri|$dirDocId"] = entries.toMutableList()
    }

    /** Adds a document to [dirDocId], registering its metadata entry and open-stream bytes. */
    fun seedDocument(
        treeUri: String,
        dirDocId: String,
        docId: String,
        filename: String = "Paper.pdf",
        bytes: ByteArray = safPdfDocumentBytes(),
        mimeType: String = SAF_TEST_PDF_MIME,
        lastModified: Long = SAF_TEST_LAST_MODIFIED
    ): OneDriveFileManager.SafChildEntry {
        val entry = safChildEntry(docId, filename, mimeType, bytes.size.toLong(), lastModified)
        childrenOf(treeUri, dirDocId).add(entry)
        metadata[docId] = entry
        blobs[docId] = bytes
        return entry
    }

    /** Adds an explicit [entry] to [dirDocId]; optional [bytes] become its open-stream bytes. */
    fun seedDocumentEntry(
        treeUri: String,
        dirDocId: String,
        entry: OneDriveFileManager.SafChildEntry,
        bytes: ByteArray? = null
    ): OneDriveFileManager.SafChildEntry {
        childrenOf(treeUri, dirDocId).add(entry)
        metadata[entry.docId] = entry
        if (bytes != null) blobs[entry.docId] = bytes
        return entry
    }

    /** Seeds a key directory plus one note image document. */
    fun seedNoteImage(
        treeUri: String,
        key: String,
        filename: String = "diagram.png",
        bytes: ByteArray = safTestPng(),
        lastModified: Long = SAF_TEST_LAST_MODIFIED,
        docId: String = "doc-$key",
        dirDocId: String = "dir-$key",
        mimeType: String = SAF_TEST_IMAGE_MIME
    ): OneDriveFileManager.SafChildEntry {
        seedKeyDir(treeUri, key, dirDocId)
        return seedDocument(treeUri, dirDocId, docId, filename, bytes, mimeType, lastModified)
    }

    /** Repoints the first key-directory root entry named [key] to [newDirDocId], seeding it when missing. */
    fun retargetKeyDir(
        treeUri: String,
        key: String,
        newDirDocId: String
    ): OneDriveFileManager.SafChildEntry {
        val list = roots.getOrPut(treeUri) { ArrayList() }
        val replacement = safDirEntry(key, newDirDocId)
        val index = list.indexOfFirst { it.displayName == key && it.mimeType == SAF_TEST_DIR_MIME }
        if (index >= 0) list[index] = replacement else list.add(replacement)
        return replacement
    }

    override fun hasPersistedRead(treeUriString: String): Boolean = readGrant(treeUriString)
    override fun isTreeUriParsable(treeUriString: String): Boolean = uriParsable(treeUriString)
    override fun treeRootDocumentId(treeUriString: String): String = "root"
    override fun isRootReachable(treeUriString: String, rootDocumentId: String): Boolean = rootReachable(treeUriString)
    override fun children(treeUriString: String, parentDocumentId: String): List<OneDriveFileManager.SafChildEntry> {
        val result = if (parentDocumentId == "root") {
            rootCalls += treeUriString; roots[treeUriString].orEmpty().also { rootRowsVisited += it.size }
        } else {
            keyDirCalls += treeUriString to parentDocumentId; childrenByParent["$treeUriString|$parentDocumentId"].orEmpty()
        }
        val copied = result.map { it.copy() }
        if (parentDocumentId == "root") {
            onRootChildren?.invoke()
        } else {
            if (revokeAfterKeyDirChildren) readGrant = { false }
            onKeyDirChildren?.invoke()
        }
        return copied
    }
    override fun documentMetadata(treeUriString: String, documentId: String): OneDriveFileManager.SafChildEntry? {
        metadataCalls += treeUriString to documentId; onDocumentMetadata?.invoke(documentId); return metadata[documentId]?.copy()
    }
    override fun openDocumentStream(treeUriString: String, documentId: String): InputStream? {
        openCalls += treeUriString to documentId; return blobs[documentId]?.let { ByteArrayInputStream(it) }
    }
}

/**
 * Standard JVM setup for the SAF mirror scan tests: a real [OneDriveFileManager] and
 * [PdfCacheManager] wired to one [CountingSafTreeQuery] through `safTreeQueryOverride`, with
 * every `ioDispatcher` set to the caller's test dispatcher. [PdfCacheManager] must share the
 * same dispatcher as the manager so its `withContext` work stays on the test scheduler.
 */
internal class SafMirrorTestHarness(
    val cacheDir: File,
    val dispatcher: CoroutineDispatcher,
    val strings: AppStrings = ResourceFileAppStrings(),
    val treeUri: String = SAF_TEST_TREE_URI,
    val tree: CountingSafTreeQuery = CountingSafTreeQuery(),
    val prefs: AppPreferences = safTestPreferences(strings, treeUri),
    val metadata: FakeAttachmentCacheMetadataStore = FakeAttachmentCacheMetadataStore(),
    authService: OneDriveAuthService = FakeOneDriveAuthService(),
    okHttpClient: OkHttpClient = OkHttpClient(),
    graphBaseUrl: String = OneDriveGraphClient.DEFAULT_GRAPH_BASE_URL,
    unverifiedCopyDirOverride: File? = null
) {
    /** Directory the manager stages unverified local copies into, outside the cache root. */
    val unverifiedCopyDir: File = unverifiedCopyDirOverride ?: File(
        cacheDir.absoluteFile.parentFile ?: cacheDir.absoluteFile,
        OneDriveFileManager.UNVERIFIED_LOCAL_COPY_DIR_NAME
    )

    val manager: OneDriveFileManager = OneDriveFileManager(
        cacheRootDir = cacheDir,
        metadataStore = metadata,
        prefs = prefs,
        authService = authService,
        okHttpClient = okHttpClient,
        graphBaseUrl = graphBaseUrl,
        strings = strings,
        unverifiedCopyDirOverride = unverifiedCopyDir
    ).apply {
        ioDispatcher = dispatcher
        safTreeQueryOverride = tree
    }

    /** Cache manager wired to [manager], without a transfer coordinator. */
    val cacheManager: PdfCacheManager = PdfCacheManager(
        cacheRootDir = cacheDir,
        metadataStore = metadata,
        prefs = prefs,
        fileService = manager,
        strings = strings,
        transferCoordinator = null
    ).apply {
        ioDispatcher = dispatcher
    }

    /** Cache manager wired to [manager] and [coordinator]. */
    fun cacheManagerWithCoordinator(coordinator: PdfTransferCoordinator): PdfCacheManager =
        PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            fileService = manager,
            strings = strings,
            transferCoordinator = coordinator
        ).apply {
            ioDispatcher = dispatcher
        }

    /** Coordinator whose service provider and dispatcher point at this harness. */
    fun coordinator(scope: CoroutineScope): PdfTransferCoordinator =
        PdfTransferCoordinator(
            scope = scope,
            fileServiceProvider = { manager },
            ioDispatcher = dispatcher
        )

    /** Opens an operation-scoped SAF mirror scan scope with the manager's identity. */
    fun openScanScope(targetKeys: Collection<String>): SafMirrorScanScopeHandle =
        manager.openSafMirrorScanScope(targetKeys)

    /** Note image resolver over the real manager with the shared test dispatcher. */
    fun noteImageResolver(
        metadataSource: SafMirrorNoteImageMetadataSource,
        limits: NoteImageLimits = NoteImageLimits()
    ): NoteImageLocalResolver = NoteImageLocalResolver(
        loadAttachments = metadataSource,
        localFiles = manager,
        limits = limits,
        ioDispatcher = dispatcher
    )

    /** Convenience overload building a [SafMirrorNoteImageMetadataSource] from [rows]. */
    fun noteImageResolver(
        rows: Map<String, AttachmentEntity>,
        limits: NoteImageLimits = NoteImageLimits()
    ): NoteImageLocalResolver = noteImageResolver(SafMirrorNoteImageMetadataSource(rows), limits)
}
