package io.github.lionelsy.zoteroreader.ui.detail

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FormatQuote
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tag
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.ui.AdaptiveLayoutPolicy
import io.github.lionelsy.zoteroreader.ui.DetailLookup
import io.github.lionelsy.zoteroreader.ui.DetailPaneState
import io.github.lionelsy.zoteroreader.ui.ItemDetailsState
import io.github.lionelsy.zoteroreader.ui.attachmentDownloadingStatusText
import io.github.lionelsy.zoteroreader.ui.detailDownloadWaitLabel
import io.github.lionelsy.zoteroreader.ui.detailPaneState
import io.github.lionelsy.zoteroreader.ui.pdf.BilingualPairSide
import io.github.lionelsy.zoteroreader.ui.pdf.PdfPairSide
import io.github.lionelsy.zoteroreader.ui.pdf.buildPdfPickerEntries
import io.github.lionelsy.zoteroreader.ui.pdf.isBilingualPdf
import io.github.lionelsy.zoteroreader.ui.pdf.pdfDisplayFilename
import io.github.lionelsy.zoteroreader.ui.pdf.pdfDisplayNames
import io.github.lionelsy.zoteroreader.ui.pdf.resolveAnnotationPageIndex
import io.github.lionelsy.zoteroreader.ui.pdf.resolveBilingualPair
import io.github.lionelsy.zoteroreader.ui.rememberAppStrings
import io.github.lionelsy.zoteroreader.ui.sidebar.UiCopy
import io.github.lionelsy.zoteroreader.ui.sidebar.UiTerms
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMastheadRule
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.GazetteSectionRule
import io.github.lionelsy.zoteroreader.ui.theme.GazetteType
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.ui.theme.tabular
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ItemDetailPane(
    itemDetails: ItemDetailsState?,
    downloadStates: Map<String, DownloadState>,
    downloadWaitNotices: Map<String, DownloadWaitNotice>,
    showAutoTags: Boolean,
    showBackButton: Boolean,
    onBack: () -> Unit,
    onToggleReadStatus: (ItemEntity) -> Unit,
    onSelectCollection: (CollectionEntity) -> Unit,
    onSelectTag: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenAttachmentInReader: (item: ItemEntity, attachment: AttachmentEntity, allPdfs: List<AttachmentEntity>) -> Unit,
    onOpenAttachmentExternal: (attachment: AttachmentEntity, useChooser: Boolean) -> Unit,
    onRedownloadAttachment: (AttachmentEntity) -> Unit,
    onRemoveAttachmentCache: (AttachmentEntity) -> Unit,
    onCancelDownload: (attachmentKey: String) -> Unit,
    onOpenNoteFullScreen: (noteKey: String, parentTitle: String?) -> Unit,
    onLoadNoteContent: suspend (noteKey: String) -> NoteEntity?,
    modifier: Modifier = Modifier,
    /**
     * The stored manual original <-> translation pair of [selectedItemKey]. Null/one-sided rows
     * mean automatic detection applies.
     */
    bilingualPair: BilingualPairEntity? = null,
    onAssignBilingualPairSide: ((AttachmentEntity, BilingualPairSide) -> Unit)? = null,
    onClearBilingualPair: (() -> Unit)? = null,
    isOneDriveReady: Boolean = true,
    /**
     * Attachment keys verified on IO to point at an existing, readable, non-empty file. This is
     * the only evidence for "已离线"; a `DownloadState.Cached` or a non-null DB path alone is not.
     */
    offlineAttachmentKeys: Set<String> = emptySet(),
    onOpenSettings: (() -> Unit)? = null,
    detailListState: LazyListState = rememberLazyListState(),
    onOpenAnnotationInPdf: ((annotation: AnnotationEntity, pageIndex: Int) -> Unit)? = null,
    // The item currently selected in the library. Used as a second gate on top of the host's
    // filtering: an aggregate for a different key (the previous selection, still cached while the
    // new query runs) must never be rendered or acted on.
    selectedItemKey: String? = null,
    // True when the left pane is hosting the first-run guide. The detail pane must then not tell
    // the user to "pick a paper on the left": there is nothing to pick until path 1 is done.
    firstRunGuideVisible: Boolean = false,
    // Focus return: while a reader is open, the card/row that opened it carries the host's
    // requester, so closing the reader focuses that card instead of the pane container (whose
    // `focusTarget()` is deliberately not focusable).
    returnFocusNoteKey: String? = null,
    returnFocusNoteRequester: FocusRequester? = null,
    returnFocusAttachmentKey: String? = null,
    returnFocusAttachmentRequester: FocusRequester? = null,
    // How the lookup for [selectedItemKey] ended (see `DetailLookup`). A caller that does not
    // pass one gets "still loading", which is what the pane always showed for a selection without
    // an aggregate on screen.
    detailLookup: DetailLookup<*, *> = DetailLookup.Loading(selectedItemKey),
    // Runs the lookup again. Only offered after it failed: an item that is gone does not come back
    // by asking twice.
    onRetryDetails: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme

    val paneState = detailPaneState(
        selectedItemKey = selectedItemKey,
        detailsKey = itemDetails?.core?.item?.key,
        details = itemDetails,
        lookup = detailLookup
    )
    val currentDetails = (paneState as? DetailPaneState.Loaded)?.details
    if (currentDetails == null) {
        // Loading is only shown while the lookup is still running. A selection whose lookup ended
        // ("no such item any more", or the query failed) must not sit on "正在加载所选文献…"
        // forever with no way out on a phone.
        when (paneState) {
            DetailPaneState.Empty -> EmptyDetailPane(
                modifier = modifier,
                firstRunGuideVisible = firstRunGuideVisible
            )

            DetailPaneState.Missing -> DetailUnavailablePane(
                title = R.string.reader_item_detail_missing_title,
                subtitle = R.string.reader_item_detail_missing_subtitle,
                onRetry = null,
                showBackButton = showBackButton,
                onBack = onBack,
                modifier = modifier
            )

            DetailPaneState.Failed -> DetailUnavailablePane(
                title = R.string.reader_item_detail_failed_title,
                subtitle = R.string.reader_item_detail_failed_subtitle,
                onRetry = onRetryDetails,
                showBackButton = showBackButton,
                onBack = onBack,
                modifier = modifier
            )

            else -> DetailLoadingPane(modifier = modifier)
        }
        return
    }

    val core = currentDetails.core
    val item = core.item
    val pdfAttachments = remember(core) {
        core.activeAttachments
            .map { it.attachment }
            .filter { it.isPdf() && !it.isDeleted }
            .distinctBy { it.key }
            // Stable filename order. `activeAttachments` may put a bilingual copy first; the
            // detail entry must not inherit that as an implicit "primary PDF".
            .sortedWith(
                compareBy(String.CASE_INSENSITIVE_ORDER) { attachment ->
                    attachment.filename.trim().ifBlank { attachment.key }
                }
            )
    }
    val notes = remember(currentDetails.noteSummaries) {
        currentDetails.noteSummaries.distinctBy { it.key }
    }
    // The stored pair belongs to one item; a row still cached from the previous selection must not
    // label this pane's PDFs or menu state.
    val effectiveBilingualPair = remember(bilingualPair, item.key) {
        bilingualPair?.takeIf { it.itemKey == item.key }
    }
    val annotations = remember(core) {
        core.allActiveAnnotations.distinctBy { it.key }
    }
    // Only disambiguate annotation sources when the paper has more than one PDF attachment;
    // a single PDF makes the filename redundant noise on every card.
    val annotationAttachmentNames = remember(core, pdfAttachments.size) {
        if (pdfAttachments.size > 1) {
            core.activeAttachments.associate { it.attachment.key to it.attachment.filename }
        } else {
            emptyMap()
        }
    }
    val collections = remember(core) { core.activeCollections }
    val manualTags = remember(core) {
        core.tags.filter { !it.isAutomatic }.map { it.tag }.distinct().sortedBy { it.lowercase() }
    }
    val autoTags = remember(core) {
        core.tags.filter { it.isAutomatic }.map { it.tag }.distinct().sortedBy { it.lowercase() }
    }
    val authors = remember(item.creatorsJson, item.creatorsSummary) {
        parseCreators(item.creatorsJson, item.creatorsSummary)
    }
    // No primaryPdf guess. A single PDF is unambiguous; with 2+ PDFs the top bar opens an
    // explicit picker of every real filename, and "continue reading" is never inferred from
    // attachment order, cache state or prefetch history.

    // rememberSaveable + MainScreen's SaveableStateHolder keeps these across compact list<->detail
    // and fold/unfold re-composition; plain remember() reset all note previews on every return.
    var authorsExpanded by rememberSaveable(item.key) { mutableStateOf(false) }
    var abstractExpanded by rememberSaveable(item.key) { mutableStateOf(true) }
    var autoTagsExpanded by rememberSaveable(item.key) { mutableStateOf(showAutoTags) }
    var showAllNotes by rememberSaveable(item.key) { mutableStateOf(false) }
    var expandedNoteKeys by rememberSaveable(
        item.key,
        stateSaver = listSaver<Set<String>, String>(
            save = { it.toList() },
            restore = { it.toSet() }
        )
    ) { mutableStateOf(emptySet()) }
    var showSourcePrompt by rememberSaveable(item.key) { mutableStateOf(false) }

    val detailScope = rememberCoroutineScope()
    val sectionIndices = remember(item.abstractNote.isNotBlank(), annotations.size, notes.isNotEmpty()) {
        detailSectionIndices(
            hasAbstract = item.abstractNote.isNotBlank(),
            annotationCount = annotations.size,
            hasNotes = notes.isNotEmpty()
        )
    }
    val jumpTo: (DetailAnchor) -> Unit = { anchor ->
        sectionIndices.indexOf(anchor)?.let { index ->
            detailScope.launch { detailListState.animateScrollToItem(index) }
        }
    }
    val visibleNotes = if (notes.size > NOTE_PREVIEW_LIMIT && !showAllNotes) {
        notes.take(NOTE_PREVIEW_LIMIT)
    } else {
        notes
    }
    val allNotesExpanded = notes.isNotEmpty() && notes.all { it.key in expandedNoteKeys }
    val needsSource: (AttachmentEntity) -> Boolean = { attachment ->
        !isOneDriveReady && attachment.key !in offlineAttachmentKeys
    }
    val openPdf: (AttachmentEntity) -> Unit = { attachment ->
        if (needsSource(attachment)) {
            showSourcePrompt = true
        } else {
            onOpenAttachmentInReader(item, attachment, pdfAttachments)
        }
    }

    // Scroll-to-top on item switch is owned by MainScreen's root LaunchedEffect(selectedItemKey).
    // Keeping it here restarted on every pane re-entry and defeated the hoisted LazyListState.

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
    ) {
        // Top Action Bar
        DetailTopBar(
            item = item,
            showBackButton = showBackButton,
            pdfAttachments = pdfAttachments,
            bilingualPair = effectiveBilingualPair,
            downloadStates = downloadStates,
            offlineAttachmentKeys = offlineAttachmentKeys,
            onBack = onBack,
            onToggleReadStatus = { onToggleReadStatus(item) },
            onQuickReadPdf = { pdf -> openPdf(pdf) }
        )

        GazetteMastheadRule()

        // Centered Editorial Reading Column (optimal reading measure on foldable screens)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .widthIn(max = 760.dp)
                    .fillMaxSize()
                    .navigationBarsPadding(),
                state = detailListState,
                contentPadding = PaddingValues(
                    start = GazetteMetrics.margin,
                    top = 12.dp,
                    end = GazetteMetrics.margin,
                    bottom = 24.dp
                ),
                verticalArrangement = Arrangement.spacedBy(GazetteMetrics.sectionGap)
            ) {
                // 1. Academic Header: Type, Citation Key, Title, Expandable Authors, Metadata
                item(key = "header_${item.key}") {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        ArticleHeading(item)

                        if (authors.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(9.dp))
                            val shownAuthors = if (authorsExpanded || authors.size <= 4) {
                                authors
                            } else {
                                authors.take(4)
                            }
                            val etAl = stringResource(R.string.reader_item_detail_authors_et_al)
                            Text(
                                text = shownAuthors.joinToString(", ") +
                                    if (!authorsExpanded && authors.size > 4) etAl else "",
                                style = GazetteType.byline,
                                color = colors.onBackground
                            )
                            if (authors.size > 4) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = if (authorsExpanded) {
                                        stringResource(R.string.reader_item_detail_collapse_authors)
                                    } else {
                                        pluralStringResource(
                                            R.plurals.reader_item_detail_expand_authors,
                                            authors.size,
                                            authors.size
                                        )
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.primary,
                                    modifier = Modifier
                                        .clip(MaterialTheme.shapes.extraSmall)
                                        .widthIn(min = GazetteMetrics.touch)
                                        .heightIn(min = GazetteMetrics.touch)
                                        .clickable { authorsExpanded = !authorsExpanded }
                                        .padding(vertical = 2.dp)
                                )
                            }
                        }

                        MetadataSummaryCard(
                            item = item,
                            onOpenUrl = onOpenUrl
                        )

                        // Collections & Tags Chips
                        if (collections.isNotEmpty() || manualTags.isNotEmpty() || autoTags.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(14.dp))

                            if (collections.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    collections.forEach { collection ->
                                        Surface(
                                            shape = MaterialTheme.shapes.extraSmall,
                                            color = colors.primaryContainer,
                                            modifier = Modifier
                                                .clip(MaterialTheme.shapes.extraSmall)
                                                .widthIn(min = GazetteMetrics.touch)
                                                .heightIn(min = GazetteMetrics.touch)
                                                .clickable { onSelectCollection(collection) }
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Folder,
                                                    contentDescription = null,
                                                    tint = colors.primary,
                                                    modifier = Modifier.size(13.dp)
                                                )
                                                Text(
                                                    text = collection.name,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = colors.onPrimaryContainer
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            if (manualTags.isNotEmpty() || autoTags.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(8.dp))
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    manualTags.forEach { tag ->
                                        TagChip(
                                            tag = tag,
                                            isAutomatic = false,
                                            onClick = { onSelectTag(tag) }
                                        )
                                    }
                                    if (autoTagsExpanded) {
                                        autoTags.forEach { tag ->
                                            TagChip(
                                                tag = tag,
                                                isAutomatic = true,
                                                onClick = { onSelectTag(tag) }
                                            )
                                        }
                                    }
                                    if (autoTags.isNotEmpty()) {
                                        Surface(
                                            shape = MaterialTheme.shapes.extraSmall,
                                            color = colors.surfaceContainerHigh,
                                            modifier = Modifier
                                                .clip(MaterialTheme.shapes.extraSmall)
                                                .widthIn(min = GazetteMetrics.touch)
                                                .heightIn(min = GazetteMetrics.touch)
                                                .clickable { autoTagsExpanded = !autoTagsExpanded }
                                        ) {
                                            Text(
                                                text = if (autoTagsExpanded) {
                                                    stringResource(R.string.reader_item_detail_hide_auto_tags)
                                                } else {
                                                    pluralStringResource(
                                                        R.plurals.reader_item_detail_show_auto_tags,
                                                        autoTags.size,
                                                        autoTags.size
                                                    )
                                                },
                                                style = MaterialTheme.typography.labelSmall.tabular(),
                                                color = colors.onSurfaceVariant,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Anchor chips: jump straight to a section instead of scrolling a 75-note list.
                        if (pdfAttachments.isNotEmpty() ||
                            item.abstractNote.isNotBlank() ||
                            annotations.isNotEmpty() ||
                            notes.isNotEmpty()
                        ) {
                            Spacer(modifier = Modifier.height(12.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (pdfAttachments.isNotEmpty()) {
                                    DetailJumpChip(
                                        label = stringResource(R.string.detail_jump_pdf, pdfAttachments.size),
                                        onClick = { jumpTo(DetailAnchor.PDF) }
                                    )
                                }
                                if (item.abstractNote.isNotBlank()) {
                                    DetailJumpChip(
                                        label = stringResource(R.string.detail_jump_abstract),
                                        onClick = { jumpTo(DetailAnchor.ABSTRACT) }
                                    )
                                }
                                if (annotations.isNotEmpty()) {
                                    DetailJumpChip(
                                        label = stringResource(R.string.detail_jump_annotations, annotations.size),
                                        onClick = { jumpTo(DetailAnchor.ANNOTATIONS) }
                                    )
                                }
                                if (notes.isNotEmpty()) {
                                    DetailJumpChip(
                                        label = stringResource(R.string.detail_jump_notes, notes.size),
                                        onClick = { jumpTo(DetailAnchor.NOTES) }
                                    )
                                }
                            }
                        }
                    }
                }

                // 2. PDF Attachments Selector Section (Original & Bilingual)
                item(key = "pdfs_${item.key}") {
                    PdfAttachmentsSection(
                        item = item,
                        pdfAttachments = pdfAttachments,
                        bilingualPair = effectiveBilingualPair,
                        downloadStates = downloadStates,
                        downloadWaitNotices = downloadWaitNotices,
                        isOneDriveReady = isOneDriveReady,
                        offlineAttachmentKeys = offlineAttachmentKeys,
                        onOpenSettings = onOpenSettings,
                        onOpenInReader = { attachment ->
                            if (needsSource(attachment)) {
                                showSourcePrompt = true
                            } else {
                                onOpenAttachmentInReader(item, attachment, pdfAttachments)
                            }
                        },
                        onOpenExternal = { attachment, useChooser ->
                            if (needsSource(attachment)) {
                                showSourcePrompt = true
                            } else {
                                onOpenAttachmentExternal(attachment, useChooser)
                            }
                        },
                        onRedownload = { attachment ->
                            if (!isOneDriveReady) {
                                showSourcePrompt = true
                            } else {
                                onRedownloadAttachment(attachment)
                            }
                        },
                        onRemoveCache = onRemoveAttachmentCache,
                        onCancelDownload = onCancelDownload,
                        onAssignBilingualPairSide = onAssignBilingualPairSide,
                        onClearBilingualPair = onClearBilingualPair,
                        returnFocusAttachmentKey = returnFocusAttachmentKey,
                        returnFocusAttachmentRequester = returnFocusAttachmentRequester
                    )
                }

                // 3. Abstract Section
                if (item.abstractNote.isNotBlank()) {
                    item(key = "abstract_${item.key}") {
                        AbstractSectionCard(
                            abstractText = item.abstractNote,
                            expanded = abstractExpanded,
                            onToggleExpand = { abstractExpanded = !abstractExpanded }
                        )
                    }
                }

                // 4. Read-Only Zotero PDF Annotations Section (virtualized in LazyColumn)
                if (annotations.isNotEmpty()) {
                    item(key = "annotations_header_${item.key}") {
                        DetailSectionHeader(
                            title = stringResource(R.string.reader_item_detail_annotations_title),
                            count = annotations.size,
                            subtitle = stringResource(R.string.reader_item_detail_annotations_subtitle)
                        )
                    }

                    items(
                        items = annotations,
                        key = { "ann_${it.key}" }
                    ) { annotation ->
                        val targetPageIndex = remember(annotation.sortIndex, annotation.pageLabel) {
                            resolveAnnotationPageIndex(annotation.sortIndex, annotation.pageLabel)
                        }
                        // The annotation's parent attachment is authoritative. A deleted, missing
                        // or non-PDF parent disables "定位" and explains why; there is deliberately
                        // no fallback to primaryPdf, whose page numbering belongs to another file.
                        val cardTarget = remember(annotation.parentAttachmentKey, pdfAttachments, targetPageIndex) {
                            annotationCardTarget(annotation, pdfAttachments, targetPageIndex)
                        }
                        val annotationPdf = cardTarget.attachment
                        val annotationPage = cardTarget.targetPageIndex
                        val openAtPage: (() -> Unit)? =
                            if (cardTarget.canOpen && annotationPdf != null && annotationPage != null) {
                                onOpenAnnotationInPdf?.let { callback ->
                                    {
                                        // Route through the same "PDF source not ready" prompt as
                                        // every other PDF entry point instead of a bare snackbar.
                                        if (needsSource(annotationPdf)) {
                                            showSourcePrompt = true
                                        } else {
                                            callback(annotation, annotationPage)
                                        }
                                    }
                                }
                            } else {
                                null
                            }
                        val unavailableReasonRes = cardTarget.unavailableReasonRes
                        val unavailableReason: String? = if (unavailableReasonRes != null) {
                            stringResource(unavailableReasonRes)
                        } else {
                            null
                        }
                        AnnotationCard(
                            annotation = annotation,
                            attachmentLabel = annotationAttachmentNames[annotation.parentAttachmentKey],
                            onOpenAtPage = openAtPage,
                            unavailableReason = unavailableReason
                        )
                    }
                }

                // 5. Book-Grade Study Notes Section (CursorWindow-safe summaries + on-demand load)
                if (notes.isNotEmpty()) {
                    item(key = "notes_header_${item.key}") {
                        DetailSectionHeader(
                            title = stringResource(R.string.reader_item_detail_notes_title),
                            count = notes.size,
                            subtitle = stringResource(R.string.reader_item_detail_notes_subtitle),
                            actionLabel = if (allNotesExpanded) {
                                stringResource(R.string.notes_collapse_all)
                            } else {
                                stringResource(R.string.notes_expand_all)
                            },
                            onAction = {
                                if (allNotesExpanded) {
                                    expandedNoteKeys = emptySet()
                                    // Return to the 6-note preview; otherwise the "expand the rest"
                                    // control is hidden and the full list cannot be collapsed.
                                    showAllNotes = false
                                } else {
                                    expandedNoteKeys = notes.mapTo(HashSet()) { it.key }
                                    showAllNotes = true
                                }
                            }
                        )
                    }

                    items(
                        items = visibleNotes,
                        key = { "note_card_${it.key}" }
                    ) { note ->
                        EmbeddedNoteCard(
                            note = note,
                            expanded = note.key in expandedNoteKeys,
                            onToggleExpanded = {
                                expandedNoteKeys = if (note.key in expandedNoteKeys) {
                                    expandedNoteKeys - note.key
                                } else {
                                    expandedNoteKeys + note.key
                                }
                            },
                            onLoadNoteContent = onLoadNoteContent,
                            onOpenUrl = onOpenUrl,
                            onOpenFullScreen = { onOpenNoteFullScreen(note.key, item.title) },
                            focusRequester = returnFocusNoteRequester
                                ?.takeIf { note.key == returnFocusNoteKey }
                        )
                    }

                    if (notes.size > NOTE_PREVIEW_LIMIT && !showAllNotes) {
                        item(key = "notes_more_${item.key}") {
                            TextButton(onClick = { showAllNotes = true }) {
                                Text(
                                    text = stringResource(
                                        R.string.notes_show_remaining,
                                        notes.size - NOTE_PREVIEW_LIMIT
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.primary
                                )
                            }
                        }
                    }
                }

                // Retain the terminal key for restored list positions; the paper margin owns the inset.
                item(key = "bottom_spacer") { Spacer(Modifier.height(0.dp)) }
            }
        }
    }

    // One dialog for every PDF entry point: cached files still open locally without it.
    if (showSourcePrompt) {
        AlertDialog(
            onDismissRequest = { showSourcePrompt = false },
            title = {
                Text(
                    text = stringResource(R.string.pdf_source_prompt_title),
                    style = GazetteType.confirmTitle
                )
            },
            text = {
                // 183 characters at 200% text in landscape are taller than the space an
                // AlertDialog leaves for its body. Material3 measures the button bar before
                // this weighted slot (AlertDialogContent), so a scrollable body keeps both
                // buttons on screen while the whole explanation stays reachable
                // (device checklist UI-48 #4).
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = stringResource(R.string.pdf_source_prompt_text),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    shape = RoundedCornerShape(1.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.onBackground,
                        contentColor = colors.background
                    ),
                    onClick = {
                        showSourcePrompt = false
                        onOpenSettings?.invoke()
                    }
                ) {
                    Text(
                        text = if (onOpenSettings != null) {
                            stringResource(R.string.action_go_to_settings)
                        } else {
                            stringResource(R.string.action_got_it)
                        }
                    )
                }
            },
            dismissButton = {
                TextButton(shape = RoundedCornerShape(1.dp), onClick = { showSourcePrompt = false }) {
                    Text(stringResource(R.string.action_not_now))
                }
            }
        )
    }
}

@Composable
private fun DetailTopBar(
    item: ItemEntity,
    showBackButton: Boolean,
    pdfAttachments: List<AttachmentEntity>,
    bilingualPair: BilingualPairEntity? = null,
    downloadStates: Map<String, DownloadState>,
    offlineAttachmentKeys: Set<String>,
    onBack: () -> Unit,
    onToggleReadStatus: () -> Unit,
    onQuickReadPdf: (AttachmentEntity) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val fontScale = LocalDensity.current.fontScale
    val strings = rememberAppStrings()
    var pdfPickerExpanded by remember { mutableStateOf(false) }
    val effectivePair = remember(pdfAttachments, bilingualPair) {
        resolveBilingualPair(pdfAttachments, bilingualPair)
    }
    val pdfPickerEntries = remember(
        pdfAttachments,
        downloadStates,
        offlineAttachmentKeys,
        strings,
        effectivePair
    ) {
        buildPdfPickerEntries(
            currentAttachment = null,
            candidates = pdfAttachments,
            downloadingKeys = downloadStates.filterValues { it is DownloadState.Downloading }.keys,
            failedKeys = downloadStates.filterValues { it is DownloadState.Failed }.keys,
            offlineKeys = offlineAttachmentKeys,
            strings = strings,
            bilingualPair = effectivePair
        )
    }

    // Narrow details (a 600dp Medium split leaves the pane ~291dp) must be able to wrap: the
    // read control and the PDF action each keep their full label on their own line instead of
    // competing for one fixed-height row.
    val backAction: @Composable () -> Unit = {
        if (showBackButton) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.reader_item_detail_back_to_list),
                    tint = colors.onSurface,
                    modifier = Modifier.size(21.dp)
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
        }
    }

    // Keep the read action secondary to the PDF action, with an independent hit area.
    val readToggle: @Composable () -> Unit = {
        Surface(
            shape = MaterialTheme.shapes.extraSmall,
            color = if (item.isRead) colors.surface else colors.primaryContainer,
            modifier = Modifier
                .clip(MaterialTheme.shapes.extraSmall)
                .widthIn(min = GazetteMetrics.touch)
                .heightIn(min = GazetteMetrics.touch)
                .testTag("detail_read_toggle")
                .clickable(onClick = onToggleReadStatus)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = if (item.isRead) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                    contentDescription = null,
                    tint = if (item.isRead) colors.onSurfaceVariant else colors.primary,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = if (item.isRead) {
                        stringResource(R.string.reader_item_detail_mark_unread)
                    } else {
                        stringResource(R.string.reader_item_detail_mark_read)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (item.isRead) colors.onSurfaceVariant else colors.primary
                )
            }
        }
    }

    val pdfAction: @Composable () -> Unit = {
        if (pdfAttachments.isNotEmpty()) {
            if (pdfAttachments.size == 1) {
                val onlyPdf = pdfAttachments.single()
                // While the PDF downloads, the action shows its progress where the user looks for
                // feedback. A tap never restarts that download: it only moves the open intent back
                // to this PDF, so the reader opens it the moment the file is there (when the user
                // is reading another paper by then, it stays a cached copy until asked for).
                val onlyDownload = downloadStates[onlyPdf.key] as? DownloadState.Downloading
                Surface(
                    shape = RoundedCornerShape(1.dp),
                    color = colors.onBackground,
                    modifier = Modifier
                        .clip(RoundedCornerShape(1.dp))
                        .widthIn(min = GazetteMetrics.touch)
                        .heightIn(min = GazetteMetrics.touch)
                        .testTag("detail_pdf_action")
                        .clickable { onQuickReadPdf(onlyPdf) }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (onlyDownload == null) {
                            Icon(
                                imageVector = if (isBilingualPdf(onlyPdf)) {
                                    Icons.Rounded.Translate
                                } else {
                                    Icons.Rounded.PictureAsPdf
                                },
                                contentDescription = null,
                                tint = colors.background,
                                modifier = Modifier.size(15.dp)
                            )
                        } else {
                            // A ring once the size is known; a spinner while it is not.
                            val downloadProgress = onlyDownload.progress
                            if (downloadProgress != null) {
                                CircularProgressIndicator(
                                    progress = { downloadProgress },
                                    modifier = Modifier.size(15.dp),
                                    color = colors.background,
                                    strokeWidth = 2.dp
                                )
                            } else {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(15.dp),
                                    color = colors.background,
                                    strokeWidth = 2.dp
                                )
                            }
                        }
                        val readLabel = when {
                            onlyDownload != null && onlyDownload.progress != null -> {
                                val percent =
                                    ((onlyDownload.progress ?: 0f) * 100f).roundToInt().toString()
                                if (onlyDownload.isLocalCopy) {
                                    stringResource(
                                        R.string.reader_item_detail_copying_local_percent,
                                        percent
                                    )
                                } else {
                                    stringResource(
                                        R.string.reader_item_detail_downloading_percent,
                                        percent
                                    )
                                }
                            }
                            onlyDownload != null -> if (onlyDownload.isLocalCopy) {
                                stringResource(R.string.reader_pdf_picker_status_copying)
                            } else {
                                stringResource(R.string.reader_pdf_picker_status_downloading)
                            }
                            onlyPdf.lastReadPage > 0 -> stringResource(
                                R.string.reader_item_detail_continue_reading_page,
                                onlyPdf.lastReadPage + 1
                            )
                            isBilingualPdf(onlyPdf) -> stringResource(
                                R.string.reader_item_detail_read_bilingual_pdf
                            )
                            else -> stringResource(R.string.reader_item_detail_read_pdf)
                        }
                        Text(
                            text = readLabel,
                            style = MaterialTheme.typography.labelMedium.tabular().copy(fontWeight = FontWeight.SemiBold),
                            color = colors.background
                        )
                    }
                }
            } else {
                // Multiple PDFs: never guess a primary target. The button opens an explicit list
                // of every real filename with current/downloading/failed/last-page state.
                Box {
                    Surface(
                        shape = RoundedCornerShape(1.dp),
                        color = colors.onBackground,
                        modifier = Modifier
                            .clip(RoundedCornerShape(1.dp))
                            .widthIn(min = GazetteMetrics.touch)
                            .heightIn(min = GazetteMetrics.touch)
                            .testTag("detail_pdf_action")
                            .clickable { pdfPickerExpanded = true }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PictureAsPdf,
                                contentDescription = null,
                                tint = colors.background,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = stringResource(
                                    R.string.reader_item_detail_select_pdf,
                                    pdfAttachments.size
                                ),
                                style = MaterialTheme.typography.labelMedium.tabular().copy(fontWeight = FontWeight.SemiBold),
                                color = colors.onPrimary
                            )
                        }
                    }
                    DropdownMenu(
                        expanded = pdfPickerExpanded,
                        onDismissRequest = { pdfPickerExpanded = false },
                        shape = RectangleShape,
                        containerColor = colors.surface,
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp
                    ) {
                        pdfPickerEntries.forEach { entry ->
                            DropdownMenuItem(
                                // A row whose PDF is downloading stays tappable: asking for it
                                // again only moves the open intent to that download, which keeps
                                // running (the card below follows the same rule).
                                // The bookmark icon only conveys "current" visually; expose the
                                // same state to TalkBack so the attachment owning this session
                                // is announced when the picker opens.
                                modifier = Modifier.semantics {
                                    selected = entry.isCurrent
                                },
                                text = {
                                    Column {
                                        Text(
                                            text = entry.displayName,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            fontWeight = if (entry.isCurrent) {
                                                FontWeight.SemiBold
                                            } else {
                                                FontWeight.Normal
                                            }
                                        )
                                        entry.statusLabel(strings)?.let { status ->
                                            Text(
                                                text = status,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (entry.isFailed) {
                                                    colors.error
                                                } else {
                                                    colors.onSurfaceVariant
                                                }
                                            )
                                        }
                                        entry.pairSideLabel(strings)?.let { pairLabel ->
                                            Text(
                                                text = pairLabel,
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    fontWeight = FontWeight.SemiBold
                                                ),
                                                color = if (entry.pairSide == PdfPairSide.TRANSLATION) {
                                                    extended.bilingualBadgeText
                                                } else {
                                                    colors.primary
                                                }
                                            )
                                        }
                                    }
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (entry.isBilingual) {
                                            Icons.Rounded.Translate
                                        } else {
                                            Icons.Rounded.PictureAsPdf
                                        },
                                        contentDescription = null
                                    )
                                },
                                trailingIcon = if (entry.isCurrent) {
                                    { Icon(Icons.Rounded.Bookmark, contentDescription = null) }
                                } else {
                                    null
                                },
                                onClick = {
                                    pdfPickerExpanded = false
                                    onQuickReadPdf(entry.attachment)
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(DETAIL_TOP_BAR_TEST_TAG)
    ) {
        // The fixed 58dp row must not clip labels when the user's font scale grows the text:
        // 360dp phones and 400dp three-pane details need the wrapped branch at 200% too.
        val wrapRows = AdaptiveLayoutPolicy.detailRowsMustWrap(
            maxWidth.value.roundToInt(),
            fontScale
        )
        if (wrapRows) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    backAction()
                    readToggle()
                }
                if (pdfAttachments.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        pdfAction()
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    // 58dp is a minimum, not a fixed height: when a label takes a second line
                    // the row grows with it instead of clipping the buttons (device checklist
                    // UI-45 #1). At Chinese widths the content is 48dp, so the row still measures
                    // exactly 58dp.
                    .heightIn(min = 58.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                backAction()
                readToggle()
                Spacer(modifier = Modifier.weight(1f))
                pdfAction()
            }
        }
    }
}

/** Keep the venue and publication year with the headline, independent of author expansion. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArticleHeading(item: ItemEntity) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val year = item.year.ifBlank { PUBLICATION_YEAR.find(item.date)?.value.orEmpty() }
    val venue = buildString {
        append(item.publicationTitle)
        if (item.volume.isNotBlank()) {
            if (isNotEmpty()) append("  ·  ")
            append("Vol. ${item.volume}")
        }
        if (item.issue.isNotBlank()) {
            if (isNotEmpty()) append(", ")
            append("No. ${item.issue}")
        }
        if (item.pages.isNotBlank()) {
            if (isNotEmpty()) append(", ")
            append("pp. ${item.pages}")
        }
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        val type = formatItemTypeLabel(item.itemType, rememberAppStrings())
        Text(
            text = if (year.isBlank()) type else "$type  ·  $year",
            style = GazetteType.folio,
            color = colors.onPrimary,
            modifier = Modifier.background(colors.primary).padding(horizontal = 7.dp, vertical = 4.dp)
        )
        if (item.citationKey.isNotBlank()) {
            Text(
                text = "@${item.citationKey}",
                style = GazetteType.folio,
                color = colors.onSurfaceVariant,
                modifier = Modifier.background(colors.surface).padding(horizontal = 7.dp, vertical = 4.dp)
            )
        }
    }
    if (venue.isNotBlank()) {
        val label = stringResource(R.string.reader_item_detail_meta_published_in)
        Text(
            text = venue,
            color = extended.gazetteMeta,
            style = GazetteType.source,
            fontStyle = if (venue.all { it.code < 256 }) FontStyle.Italic else FontStyle.Normal,
            modifier = Modifier.padding(top = 7.dp).semantics { contentDescription = "$label · $venue" }
        )
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        val narrow = maxWidth + GazetteMetrics.margin * 2 <= GazetteMetrics.narrowWidth
        Text(
            text = item.title.ifBlank { stringResource(R.string.reader_item_detail_untitled_item) },
            style = if (narrow) GazetteType.narrowDetailTitle else GazetteType.detailTitle,
            color = colors.onBackground,
            modifier = Modifier.semantics { heading() }
        )
    }
    HorizontalDivider(thickness = GazetteMetrics.hairline, color = extended.hairlineDivider)
}

private val PUBLICATION_YEAR = Regex("""\b(19|20)\d{2}\b""")

@Composable
private fun MetadataSummaryCard(
    item: ItemEntity,
    onOpenUrl: (String) -> Unit
) {
    if (item.publisher.isBlank() && item.doi.isBlank() && item.url.isBlank()) return
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 9.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (item.publisher.isNotBlank()) {
            MetaRow(
                label = stringResource(R.string.reader_item_detail_meta_publisher),
                value = item.publisher
            )
        }
        if (item.doi.isNotBlank()) {
            val safeDoiUrl = resolveSafeDoiUrl(item.doi)
            if (safeDoiUrl != null) {
                MetaLinkRow(
                    label = "DOI",
                    displayValue = item.doi.trim(),
                    valueStyle = GazetteType.doi,
                    onClick = { onOpenUrl(safeDoiUrl) }
                )
            } else {
                MetaRow(label = "DOI", value = item.doi.trim(), valueStyle = GazetteType.doi)
            }
        }
        if (item.url.isNotBlank()) {
            val safeUrl = resolveSafeMetadataUrl(item.url)
            if (safeUrl != null) {
                MetaLinkRow(
                    label = stringResource(R.string.reader_item_detail_meta_link),
                    displayValue = item.url.trim(),
                    onClick = { onOpenUrl(safeUrl) }
                )
            } else {
                MetaRow(
                    label = stringResource(R.string.reader_item_detail_meta_link_plain),
                    value = item.url.trim()
                )
            }
        }
    }
}

@Composable
private fun MetaRow(
    label: String,
    value: String,
    valueStyle: TextStyle = GazetteType.metadata
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
            modifier = Modifier.widthIn(min = 42.dp, max = 76.dp).padding(end = 6.dp)
        )
        Text(
            text = value,
            style = valueStyle,
            color = colors.onSurface,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun MetaLinkRow(
    label: String,
    displayValue: String,
    valueStyle: TextStyle = GazetteType.metadata,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.extraSmall)
            .widthIn(min = GazetteMetrics.touch)
            .heightIn(min = GazetteMetrics.touch)
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
            modifier = Modifier.widthIn(min = 42.dp, max = 76.dp).padding(end = 6.dp)
        )
        Icon(
            imageVector = Icons.Rounded.Link,
            contentDescription = null,
            tint = colors.primary,
            modifier = Modifier.size(13.dp)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = displayValue,
            style = valueStyle,
            color = colors.primary,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
            contentDescription = stringResource(R.string.reader_item_detail_open_in_browser),
            tint = colors.primary,
            modifier = Modifier.size(13.dp)
        )
    }
}

@Composable
private fun TagChip(
    tag: String,
    isAutomatic: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme

    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = if (isAutomatic) colors.surfaceVariant else colors.surface,
        modifier = Modifier
            .clip(MaterialTheme.shapes.extraSmall)
            .widthIn(min = GazetteMetrics.touch)
            .heightIn(min = GazetteMetrics.touch)
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Tag,
                contentDescription = null,
                tint = if (isAutomatic) colors.onSurfaceVariant else colors.primary,
                modifier = Modifier.size(12.dp)
            )
            Text(
                text = tag,
                style = MaterialTheme.typography.labelSmall,
                color = if (isAutomatic) colors.onSurfaceVariant else colors.onSurface
            )
        }
    }
}

@Composable
private fun PdfAttachmentsSection(
    item: ItemEntity,
    pdfAttachments: List<AttachmentEntity>,
    bilingualPair: BilingualPairEntity? = null,
    downloadStates: Map<String, DownloadState>,
    downloadWaitNotices: Map<String, DownloadWaitNotice>,
    isOneDriveReady: Boolean = true,
    offlineAttachmentKeys: Set<String> = emptySet(),
    onOpenSettings: (() -> Unit)? = null,
    onOpenInReader: (AttachmentEntity) -> Unit,
    onOpenExternal: (AttachmentEntity, Boolean) -> Unit,
    onRedownload: (AttachmentEntity) -> Unit,
    onRemoveCache: (AttachmentEntity) -> Unit,
    onCancelDownload: (String) -> Unit,
    onAssignBilingualPairSide: ((AttachmentEntity, BilingualPairSide) -> Unit)? = null,
    onClearBilingualPair: (() -> Unit)? = null,
    // Forwarded to the row that opened the PDF reader, so closing the reader can focus it again.
    returnFocusAttachmentKey: String? = null,
    returnFocusAttachmentRequester: FocusRequester? = null
) {
    val colors = MaterialTheme.colorScheme
    val strings = rememberAppStrings()
    val displayNames = remember(pdfAttachments, strings) {
        pdfDisplayNames(pdfAttachments, strings)
    }
    val hasUncachedPdf = pdfAttachments.any { att -> att.key !in offlineAttachmentKeys }
    // The same pair the reader capsule/list uses, so the cards can mark its two sides. Automatic
    // detection is included; the stored row (when effective) wins over it.
    val pair = remember(pdfAttachments, bilingualPair) {
        resolveBilingualPair(pdfAttachments, bilingualPair)
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DetailSectionHeader(
            title = "PDF",
            count = pdfAttachments.size,
            subtitle = when {
                pdfAttachments.isEmpty() -> null
                pdfAttachments.size > 1 -> pluralStringResource(
                    R.plurals.reader_item_detail_pdf_multiple_subtitle,
                    pdfAttachments.size,
                    pdfAttachments.size
                )
                else -> stringResource(R.string.reader_item_detail_pdf_single_subtitle)
            }
        )

        if (!isOneDriveReady && hasUncachedPdf) {
            Surface(
                shape = RectangleShape,
                color = colors.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloudOff,
                        contentDescription = null,
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.reader_item_detail_pdf_source_offline_notice),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    if (onOpenSettings != null) {
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = colors.primaryContainer,
                            modifier = Modifier
                                .clip(MaterialTheme.shapes.extraSmall)
                                .widthIn(min = GazetteMetrics.touch)
                                .heightIn(min = GazetteMetrics.touch)
                                .clickable(onClick = onOpenSettings)
                        ) {
                            Text(
                                text = stringResource(R.string.reader_item_detail_pdf_go_to_settings),
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }

        if (pdfAttachments.isEmpty()) {
            Surface(
                shape = RectangleShape,
                color = colors.surface
            ) {
                Text(
                    text = stringResource(R.string.reader_item_detail_no_pdf),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 14.dp)
                )
            }
        } else {
            pdfAttachments.forEach { attachment ->
                PdfAttachmentCard(
                    attachment = attachment,
                    displayNameOverride = displayNames[attachment.key],
                    bilingualPair = bilingualPair,
                    pairSide = when {
                        pair.canToggle && pair.original?.key == attachment.key -> PdfPairSide.ORIGINAL
                        pair.canToggle && pair.bilingual?.key == attachment.key -> PdfPairSide.TRANSLATION
                        else -> null
                    },
                    downloadState = downloadStates[attachment.key] ?: DownloadState.Idle,
                    downloadWaitNotices = downloadWaitNotices,
                    isOneDriveReady = isOneDriveReady,
                    isOffline = attachment.key in offlineAttachmentKeys,
                    onOpenSettings = onOpenSettings,
                    onClick = { onOpenInReader(attachment) },
                    onOpenExternal = { onOpenExternal(attachment, false) },
                    onOpenExternalChooser = { onOpenExternal(attachment, true) },
                    onRedownload = { onRedownload(attachment) },
                    onRemoveCache = { onRemoveCache(attachment) },
                    onCancelDownload = { onCancelDownload(attachment.key) },
                    onAssignBilingualPairSide = onAssignBilingualPairSide,
                    onClearBilingualPair = onClearBilingualPair,
                    // Return focus to this exact row when its reader closes.
                    focusRequester = returnFocusAttachmentRequester
                        ?.takeIf { attachment.key == returnFocusAttachmentKey }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PdfAttachmentCard(
    attachment: AttachmentEntity,
    /** Disambiguated row name when same-named PDFs share an item; null keeps the real filename. */
    displayNameOverride: String? = null,
    bilingualPair: BilingualPairEntity? = null,
    /** Original / translation role in the effective pair; null for every other PDF. */
    pairSide: PdfPairSide? = null,
    downloadState: DownloadState,
    downloadWaitNotices: Map<String, DownloadWaitNotice>,
    isOneDriveReady: Boolean = true,
    isOffline: Boolean,
    onOpenSettings: (() -> Unit)? = null,
    onClick: () -> Unit,
    onOpenExternal: () -> Unit,
    onOpenExternalChooser: () -> Unit,
    onRedownload: () -> Unit,
    onRemoveCache: () -> Unit,
    onCancelDownload: () -> Unit,
    onAssignBilingualPairSide: ((AttachmentEntity, BilingualPairSide) -> Unit)? = null,
    onClearBilingualPair: (() -> Unit)? = null,
    /** Attached only for the row that opened the PDF reader. */
    focusRequester: FocusRequester? = null
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val strings = rememberAppStrings()
    var menuExpanded by remember { mutableStateOf(false) }

    val isDownloading = downloadState is DownloadState.Downloading
    val isFailed = downloadState is DownloadState.Failed
    // Only the IO-probed offline set may claim "已离线": a DB path or a leftover DownloadState.Cached
    // is not proof the file still exists. [isOffline] is computed by the ViewModel on IO.
    val isCached = isOffline
    val cachedBytes = when {
        attachment.cachedSizeBytes > 0L -> attachment.cachedSizeBytes
        downloadState is DownloadState.Cached -> downloadState.sizeBytes
        else -> 0L
    }
    val displayName = pdfDisplayFilename(attachment, strings)
    val resolvedDisplayName = displayNameOverride ?: displayName
    // Roles come from the stored pair only; a one-sided/none row leaves both false.
    val isOriginalSide = bilingualPair?.originalAttachmentKey == attachment.key
    val isTranslationSide = bilingualPair?.bilingualAttachmentKey == attachment.key
    val isBilingual = isBilingualPdf(attachment)
    // At 200% English, keep the established two-line measure of the longer pending labels.
    val pendingBadge = if (LocalDensity.current.fontScale >= 1.5f) {
        Modifier.widthIn(max = 192.dp)
    } else {
        Modifier
    }

    HorizontalDivider(thickness = GazetteMetrics.hairline, color = extended.hairlineDivider)
    Surface(
        shape = RectangleShape,
        color = colors.background,
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier
            )
            .clip(RectangleShape)
            // Tapping a card whose PDF is downloading moves the open intent to that download
            // instead of restarting it; the cancel button in the progress row is the only way to
            // stop it.
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp, vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Leading Edition Icon
                Surface(
                    shape = RectangleShape,
                    color = if (isBilingual) extended.bilingualBadgeBg else colors.surface,
                    modifier = Modifier.size(40.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isBilingual) Icons.Rounded.Translate else Icons.Rounded.PictureAsPdf,
                            contentDescription = null,
                            // The edition hue lives on the icon and the chip; text stays neutral.
                            tint = if (isBilingual) extended.bilingualBadgeIcon else colors.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = if (isBilingual) extended.bilingualBadgeBg else colors.surface
                        ) {
                            Text(
                                text = if (isBilingual) {
                                    stringResource(R.string.reader_item_detail_bilingual_copy)
                                } else {
                                    UiTerms.PDF_NEUTRAL
                                },
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = if (isBilingual) extended.bilingualBadgeText else colors.onSurface,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }

                        // Separate from the filename-based 双语副本 badge above: this is the role
                        // in the effective pair (automatic or manual) the reader/list switches
                        // between.
                        if (pairSide != null) {
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = when (pairSide) {
                                    PdfPairSide.TRANSLATION -> extended.bilingualBadgeBg
                                    PdfPairSide.ORIGINAL -> colors.surfaceVariant
                                }
                            ) {
                                Text(
                                    text = when (pairSide) {
                                        PdfPairSide.TRANSLATION ->
                                            stringResource(R.string.reader_pdf_picker_pair_translation)
                                        PdfPairSide.ORIGINAL ->
                                            stringResource(R.string.reader_pdf_picker_pair_original)
                                    },
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontWeight = FontWeight.SemiBold
                                    ),
                                    color = when (pairSide) {
                                        PdfPairSide.TRANSLATION -> extended.bilingualBadgeText
                                        PdfPairSide.ORIGINAL -> colors.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }

                        if (isCached && !isDownloading) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                                modifier = Modifier
                                    .background(extended.cachedBadgeBg, MaterialTheme.shapes.extraSmall)
                                    .padding(horizontal = 5.dp, vertical = 2.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CloudDone,
                                    contentDescription = null,
                                    tint = extended.cachedBadgeIcon,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = if (cachedBytes > 0L) {
                                        stringResource(
                                            R.string.reader_item_detail_cached_with_size,
                                            formatBytes(cachedBytes)
                                        )
                                    } else {
                                        stringResource(R.string.reader_item_detail_cached)
                                    },
                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                    color = extended.cachedBadgeText,
                                    // Wrap to a second line rather than clipping the English label
                                    // at large font scales; anything longer ellipsizes instead of
                                    // being sliced mid-glyph.
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        } else if (!isDownloading) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                                modifier = pendingBadge.padding(vertical = 2.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CloudDownload,
                                    contentDescription = null,
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = if (isOneDriveReady) {
                                        stringResource(R.string.reader_item_detail_not_cached_download_on_open)
                                    } else {
                                        stringResource(R.string.reader_item_detail_pdf_source_required)
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                    // "Not cached, downloads on open" and "Requires OneDrive or a
                                    // local folder" were single-line with no overflow policy, so
                                    // the 2x labels were cut mid-glyph. Let them use a second line,
                                    // and ellipsize when even two lines are not enough.
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    Text(
                        text = resolvedDisplayName,
                        style = GazetteType.byline,
                        color = colors.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    if (attachment.lastReadPage > 0 || attachment.totalPages > 0) {
                        Spacer(modifier = Modifier.height(2.dp))
                        val progressText = if (attachment.totalPages > 0) {
                            stringResource(
                                R.string.reader_item_detail_last_read_of_pages,
                                attachment.lastReadPage + 1,
                                attachment.totalPages
                            )
                        } else {
                            stringResource(
                                R.string.reader_item_detail_last_read_page,
                                attachment.lastReadPage + 1
                            )
                        }
                        Text(
                            text = progressText,
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            color = colors.onSurfaceVariant
                        )
                    }
                }

                // Overflow menu button (`…`)
                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = stringResource(R.string.reader_item_detail_attachment_more_actions),
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        shape = RectangleShape,
                        containerColor = colors.surface,
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp
                    ) {
                        // Kept for PDFs with a real text layer: the built-in reader paints page
                        // bitmaps, so text selection / copy / search may work better in an
                        // external reader. Do not remove this alternative path.
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(R.string.reader_item_detail_open_external),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onOpenExternal()
                            }
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(R.string.reader_item_detail_open_with_other_app),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onOpenExternalChooser()
                            }
                        )
                        DropdownMenuItem(
                            // "重新读取" covers both sources: the ViewModel re-reads the local
                            // folder when it is the usable source and only uses Graph when no
                            // readable folder is configured. Disabled with no usable source.
                            text = {
                                Text(
                                    stringResource(R.string.reader_item_detail_reload_or_redownload),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (isOneDriveReady) colors.onSurface else colors.onSurfaceVariant
                                )
                            },
                            enabled = isOneDriveReady,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onRedownload()
                            }
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(R.string.reader_item_detail_clear_cache),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (isCached) colors.error else colors.onSurfaceVariant
                                )
                            },
                            enabled = isCached,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = null,
                                    tint = if (isCached) colors.error else colors.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onRemoveCache()
                            }
                        )
                        // Manual original <-> translation pairing. Only PDFs reach this card, so
                        // every menu here may offer the pair actions. A check mark shows the role
                        // this file already plays; choosing the other role is rejected by the host
                        // with an explanation, never silently applied.
                        HorizontalDivider(color = extended.hairlineDivider)
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(R.string.reader_bilingual_pair_set_original),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            },
                            trailingIcon = if (isOriginalSide) {
                                { Icon(Icons.Rounded.Check, contentDescription = null) }
                            } else {
                                null
                            },
                            onClick = {
                                menuExpanded = false
                                onAssignBilingualPairSide?.invoke(
                                    attachment,
                                    BilingualPairSide.ORIGINAL
                                )
                            }
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(R.string.reader_bilingual_pair_set_translation),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            },
                            trailingIcon = if (isTranslationSide) {
                                { Icon(Icons.Rounded.Check, contentDescription = null) }
                            } else {
                                null
                            },
                            onClick = {
                                menuExpanded = false
                                onAssignBilingualPairSide?.invoke(
                                    attachment,
                                    BilingualPairSide.BILINGUAL
                                )
                            }
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(R.string.reader_bilingual_pair_clear),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (bilingualPair == null) colors.onSurfaceVariant else colors.onSurface
                                )
                            },
                            enabled = bilingualPair != null,
                            onClick = {
                                menuExpanded = false
                                onClearBilingualPair?.invoke()
                            }
                        )
                    }
                }
            }

            // Live Inline Download Progress Bar + MB Counter + Cancel Button
            AnimatedVisibility(visible = isDownloading) {
                val dl = downloadState as? DownloadState.Downloading
                if (dl != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp)
                    ) {
                        val progress = dl.progress
                        if (progress != null) {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(3.dp),
                                color = colors.primary,
                                trackColor = colors.primaryContainer
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(3.dp),
                                color = colors.primary,
                                trackColor = colors.primaryContainer
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val sizeLabel = detailDownloadWaitLabel(
                                attachmentKey = attachment.key,
                                downloadState = downloadState,
                                waitNotices = downloadWaitNotices,
                                strings = strings
                            ) ?: attachmentDownloadingStatusText(dl, strings)
                            Text(
                                text = sizeLabel,
                                style = MaterialTheme.typography.labelSmall.tabular(),
                                color = colors.primary,
                                modifier = Modifier.weight(1f)
                            )
                            val cancelDownloadDescription = if (dl.isLocalCopy) {
                                stringResource(R.string.reader_item_detail_cancel_copy)
                            } else {
                                stringResource(R.string.reader_item_detail_cancel_download)
                            }
                            Row(
                                modifier = Modifier
                                    // 36dp measured under the 48dp accessibility layout target;
                                    // the cancel action is also the only way out of a slow/failed
                                    // download, so it must stay easy to hit.
                                    .widthIn(min = GazetteMetrics.touch)
                                    .heightIn(min = GazetteMetrics.touch)
                                    .clip(MaterialTheme.shapes.extraSmall)
                                    .clickable(onClick = onCancelDownload)
                                    .semantics {
                                        contentDescription = cancelDownloadDescription
                                        role = Role.Button
                                    }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = null,
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = stringResource(R.string.reader_item_detail_cancel),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // Inline Error Banner when download failed
            AnimatedVisibility(visible = isFailed) {
                val failed = downloadState as? DownloadState.Failed
                if (failed != null) {
                    Surface(
                        shape = RectangleShape,
                        color = colors.errorContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = colors.error,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = if (failed.isNotFound) {
                                        stringResource(R.string.reader_item_detail_pdf_not_found)
                                    } else {
                                        stringResource(R.string.reader_item_detail_download_failed)
                                    },
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.onErrorContainer
                                )
                            }
                            Text(
                                text = stringResource(
                                    R.string.reader_item_detail_failure_detail,
                                    failed.message
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onErrorContainer
                                // Deliberately uncapped: the longest English failure
                                // (data_onedrive_auth_scope_too_broad, 310 characters) puts its
                                // recovery advice in the last sentence, and a two-line cap dropped
                                // everything after the first two lines (device checklist UI-46 #5).
                            )
                            if (onOpenSettings != null) {
                                TextButton(onClick = onOpenSettings) {
                                    Text(
                                        text = stringResource(R.string.action_go_to_settings),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AbstractSectionCard(
    abstractText: String,
    expanded: Boolean,
    onToggleExpand: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors

    Surface(
        shape = RectangleShape,
        color = colors.background
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            GazetteSectionRule()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = GazetteMetrics.touch)
                    .clickable(role = Role.Button, onClick = onToggleExpand)
                    .padding(vertical = 9.dp)
                    // This card draws its own title instead of going through
                    // SectionTitleWithCount, so without the annotation TalkBack's "navigate by
                    // heading" skips the abstract section.
                    .semantics { heading() },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.reader_item_detail_abstract),
                    style = GazetteType.section,
                    color = colors.onSurface
                )
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) {
                        stringResource(R.string.reader_item_detail_collapse_abstract)
                    } else {
                        stringResource(R.string.reader_item_detail_expand_abstract)
                    },
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column {
                    HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)
                    Text(
                        text = abstractText.trim(),
                        style = GazetteType.abstractBody,
                        color = colors.onBackground,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                    HorizontalDivider(thickness = GazetteMetrics.hairline, color = extended.hairlineDivider)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmbeddedNoteCard(
    note: NoteSummaryRow,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onLoadNoteContent: suspend (noteKey: String) -> NoteEntity?,
    onOpenUrl: (String) -> Unit,
    onOpenFullScreen: () -> Unit,
    /** Attached only for the card that opened the note reader (see [returnFocusNoteKey]). */
    focusRequester: FocusRequester? = null
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors

    val defaultNoteTitle = stringResource(R.string.reader_item_detail_note_default_title)
    val noteTitle = remember(note.key, note.title, note.dateModified, defaultNoteTitle) {
        note.title.trim().ifBlank {
            note.previewText.take(240).lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(60)
                ?: defaultNoteTitle
        }
    }
    val previewSnippet = remember(note.key, note.dateModified, note.previewText) {
        note.previewText.take(480).trim().replace(WHITESPACE_RUN_REGEX, " ")
    }
    val strings = rememberAppStrings()
    val modifiedLabel = remember(note.dateModified, strings) {
        UiCopy.dateLabel(note.dateModified, strings = strings)
    }

    Surface(
        shape = RectangleShape,
        color = colors.background,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(thickness = GazetteMetrics.hairline, color = extended.gazetteRail)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = GazetteMetrics.touch)
                    .clickable(role = Role.Button, onClick = onToggleExpanded)
                    .padding(vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Notes,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = noteTitle,
                        style = GazetteType.section,
                        color = colors.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (modifiedLabel.isNotEmpty()) {
                        Text(
                            text = stringResource(
                                R.string.reader_item_detail_note_updated_at,
                                modifiedLabel
                            ),
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            color = colors.onSurfaceVariant
                        )
                    }
                }
            }

            // Put the actions on a separate line so long translations cannot starve the title.
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                // Expand / collapse the Compose summary.
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = colors.surfaceContainerHigh,
                    modifier = Modifier
                        .widthIn(min = GazetteMetrics.touch)
                        .heightIn(min = GazetteMetrics.touch)
                        .clip(MaterialTheme.shapes.extraSmall)
                        .clickable(onClick = onToggleExpanded)
                        .semantics { role = Role.Button }
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (expanded) {
                                stringResource(R.string.reader_item_detail_collapse_preview)
                            } else {
                                stringResource(R.string.reader_item_detail_expand_preview)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                }

                // Full-screen Book Reading Button
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = colors.primaryContainer,
                    modifier = Modifier
                        .then(
                            if (focusRequester != null) {
                                Modifier.focusRequester(focusRequester)
                            } else {
                                Modifier
                            }
                        )
                        .widthIn(min = GazetteMetrics.touch)
                        .heightIn(min = GazetteMetrics.touch)
                        .clip(MaterialTheme.shapes.extraSmall)
                        .clickable(onClick = onOpenFullScreen)
                        .semantics { role = Role.Button }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.OpenInFull,
                            contentDescription = stringResource(
                                R.string.reader_item_detail_fullscreen_note_a11y
                            ),
                            tint = colors.primary,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = stringResource(R.string.reader_item_detail_fullscreen),
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.primary
                        )
                    }
                }
            }

            if (!expanded && previewSnippet.isNotEmpty()) {
                HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)
                Text(
                    text = previewSnippet,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = GazetteMetrics.touch)
                        .clickable(onClick = onToggleExpanded)
                        .padding(vertical = 10.dp)
                )
            }

            if (expanded) {
                Column {
                    HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)
                    // Inline previews are deliberately Compose text, not a WebView. A WebView
                    // inside the detail LazyColumn can consume or interrupt the first fast fling
                    // while it mounts and re-measures; the full HTML reader stays in the
                    // full-screen surface where it owns its own bounded scroll area.
                    val emptyPreviewText = stringResource(
                        R.string.reader_item_detail_note_no_preview_text
                    )
                    val previewBody = remember(
                        note.key,
                        note.dateModified,
                        note.previewText,
                        emptyPreviewText
                    ) {
                        note.previewText.trim().ifBlank { emptyPreviewText }
                    }
                    Text(
                        text = previewBody,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, lineHeight = 26.sp),
                        color = colors.onSurface,
                        maxLines = 12,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 12.dp)
                    )
                    HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            // The expanded-note footer is a primary "open the full note" action
                            // and must also clear the 48dp layout target.
                            .widthIn(min = GazetteMetrics.touch)
                            .heightIn(min = GazetteMetrics.touch)
                            .clickable(onClick = onOpenFullScreen)
                            .semantics { role = Role.Button }
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.OpenInFull,
                            contentDescription = null,
                            tint = colors.primary,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = stringResource(R.string.reader_item_detail_open_full_note),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.primary
                        )
                    }
                }
            }
            HorizontalDivider(thickness = GazetteMetrics.hairline, color = extended.gazetteRail)
        }
    }
}

/**
 * What a detail annotation card may do for its owning PDF: resolve the exact attachment by
 * `parentAttachmentKey`, keep the annotation's page, and explain only when the parent is missing.
 */
internal data class AnnotationCardTarget(
    val attachment: AttachmentEntity?,
    val targetPageIndex: Int?,
    val unavailableReasonRes: Int?
) {
    val canOpen: Boolean get() = attachment != null && targetPageIndex != null
}

internal fun annotationCardTarget(
    annotation: AnnotationEntity,
    pdfAttachments: List<AttachmentEntity>,
    targetPageIndex: Int?
): AnnotationCardTarget {
    val attachment = pdfAttachments.firstOrNull { it.key == annotation.parentAttachmentKey }
    return AnnotationCardTarget(
        attachment = attachment,
        targetPageIndex = targetPageIndex,
        unavailableReasonRes = if (attachment == null) {
            R.string.reader_item_detail_annotation_pdf_unavailable
        } else {
            null
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AnnotationCard(
    annotation: AnnotationEntity,
    attachmentLabel: String? = null,
    onOpenAtPage: (() -> Unit)? = null,
    unavailableReason: String? = null
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val strings = rememberAppStrings()
    val barColor = remember(annotation.color, colors.tertiary) {
        parseSafeHexColor(annotation.color, fallback = colors.tertiary)
    }
    val pageHint = remember(annotation.sortIndex, annotation.pageLabel, strings) {
        formatAnnotationPageHint(annotation.sortIndex, annotation.pageLabel, strings)
    }

    Surface(
        shape = RectangleShape,
        color = extended.quoteTint,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = GazetteMetrics.touch)
            .then(
                if (onOpenAtPage != null) {
                    Modifier
                        .clip(RectangleShape)
                        .clickable(onClick = onOpenAtPage)
                } else {
                    Modifier
                }
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .drawWithContent {
                    drawContent()
                    val barWidthPx = 3.dp.toPx()
                    drawRect(
                        color = barColor,
                        topLeft = Offset.Zero,
                        size = Size(barWidthPx, size.height)
                    )
                }
                .padding(start = 13.dp, end = 10.dp, top = 8.dp, bottom = 8.dp)
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.FormatQuote,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(14.dp)
                )
                if (pageHint != null) {
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = colors.background
                    ) {
                        Text(
                            text = pageHint,
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                        )
                    }
                }
                Text(
                    text = formatAnnotationTypeLabel(annotation.type, strings),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant
                )
                if (unavailableReason != null) {
                    Text(
                        text = unavailableReason,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                        color = colors.error
                    )
                }
                if (onOpenAtPage != null) {
                    Icon(
                        imageVector = Icons.Rounded.PictureAsPdf,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = stringResource(R.string.reader_item_detail_locate),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.primary
                    )
                }
            }

            // Multi-PDF papers: say which attachment this annotation belongs to, so a journal
            // page label ("3678") is not mistaken for the built-in reader's physical page number.
            if (!attachmentLabel.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(
                        R.string.reader_item_detail_from_attachment,
                        attachmentLabel
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (annotation.text.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = annotation.text.trim(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface
                )
            }

            if (annotation.comment.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = annotation.comment.trim(),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun DetailSectionHeader(
    title: String,
    count: Int,
    subtitle: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val compact = !subtitle.isNullOrBlank() || onAction != null
    val titleStyle = if (compact) {
        MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
    } else {
        GazetteType.section
    }
    val countStyle = if (compact) MaterialTheme.typography.labelSmall.tabular() else GazetteType.count
    val subtitleStyle = MaterialTheme.typography.labelSmall
    val actionStyle = MaterialTheme.typography.labelMedium

    fun measuredWidthDp(text: String, style: TextStyle): Float {
        val widthPx = measurer.measure(
            text = text,
            style = style,
            softWrap = false,
            maxLines = 1
        ).size.width
        return with(density) { widthPx.toDp().value }
    }

    Column(Modifier.fillMaxWidth()) {
        GazetteSectionRule()
        // Preserve the existing 20dp measurement budget. At fractional densities, rounding
        // 13dp and 7dp separately can lose two pixels and cross the 340dp inline threshold.
        val inset = with(density) {
            (20.dp.roundToPx() - GazetteMetrics.margin.roundToPx()).coerceAtLeast(0).toDp()
        }
        BoxWithConstraints(
            modifier = Modifier.fillMaxWidth().padding(horizontal = inset, vertical = 7.dp)
        ) {
            val subtitleText = subtitle?.takeIf { it.isNotBlank() }
            val actionText = actionLabel?.takeIf { onAction != null }
            // 340dp used to be the entire rule, picked for the Chinese sentence. The English Notes
            // subtitle is about twice as wide and was cut to "Tap a title to previ…" in a 400dp
            // three-pane detail (device checklist UI-46 #1). The row now also has to fit every part
            // at the current font scale; keeping 340dp as a floor means every Chinese header lands
            // on exactly the layout it had.
            val placeSubtitleInline = detailSectionHeaderFitsInline(
                availableWidthDp = maxWidth.value,
                titleWidthDp = measuredWidthDp(title, titleStyle),
                countBadgeWidthDp = measuredWidthDp(count.toString(), countStyle) +
                    DETAIL_SECTION_COUNT_BADGE_PADDING_DP,
                subtitleWidthDp = subtitleText?.let { measuredWidthDp(it, subtitleStyle) } ?: 0f,
                actionWidthDp = actionText?.let {
                    maxOf(
                        DETAIL_SECTION_ACTION_MIN_WIDTH_DP,
                        measuredWidthDp(it, actionStyle) + DETAIL_SECTION_ACTION_PADDING_DP
                    )
                } ?: 0f
            )
            if (placeSubtitleInline) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SectionTitleWithCount(
                        title = title,
                        count = count,
                        titleStyle = titleStyle,
                        countStyle = countStyle
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    if (!subtitle.isNullOrBlank()) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = subtitle,
                            style = subtitleStyle,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (actionLabel != null && onAction != null) {
                        TextButton(onClick = onAction) {
                            Text(
                                text = actionLabel,
                                style = actionStyle,
                                color = colors.primary
                            )
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    SectionTitleWithCount(
                        title = title,
                        count = count,
                        titleStyle = titleStyle,
                        countStyle = countStyle
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = subtitleStyle,
                            color = colors.onSurfaceVariant
                            // Deliberately uncapped: at 200% text the English sentence needs three
                            // lines, and it is the only text saying what these cards do.
                        )
                    }
                    if (actionLabel != null && onAction != null) {
                        TextButton(
                            onClick = onAction,
                            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp)
                        ) {
                            Text(
                                text = actionLabel,
                                style = actionStyle,
                                color = colors.primary
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SectionTitleWithCount(
    title: String,
    count: Int,
    titleStyle: TextStyle = GazetteType.section,
    countStyle: TextStyle = GazetteType.count
) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = title,
            style = titleStyle,
            color = colors.onBackground,
            // Every section header (inline and stacked alike) renders its title here, so this one
            // heading annotation makes TalkBack's "navigate by heading" reach all of them.
            modifier = Modifier.semantics { heading() }
        )
        Surface(
            shape = MaterialTheme.shapes.extraSmall,
            color = colors.surfaceVariant
        ) {
            Text(
                text = count.toString(),
                style = countStyle,
                color = colors.primary,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
            )
        }
    }
}

internal const val DETAIL_TOP_BAR_TEST_TAG = "detail_top_bar"
// Marks the top edge of the empty pane's content block (the leading icon surface) so rendered
// layout tests can measure the content's vertical placement inside the pane.
internal const val DETAIL_EMPTY_PANE_CONTENT_TEST_TAG = "detail_empty_pane_content"
internal const val DETAIL_SECTION_INLINE_MIN_WIDTH_DP = 340f
internal const val DETAIL_SECTION_TITLE_COUNT_GAP_DP = 6f
internal const val DETAIL_SECTION_SUBTITLE_GAP_DP = 8f
internal const val DETAIL_SECTION_COUNT_BADGE_PADDING_DP = 12f
internal const val DETAIL_SECTION_ACTION_MIN_WIDTH_DP = 58f
internal const val DETAIL_SECTION_ACTION_PADDING_DP = 24f

/**
 * Whether [DetailSectionHeader] may keep the subtitle on the title's row.
 *
 * [availableWidthDp] is the row's measured width. Every other argument is an already measured
 * part of the row, including the count badge's own horizontal padding and the action's minimum
 * width and content padding ([DETAIL_SECTION_COUNT_BADGE_PADDING_DP],
 * [DETAIL_SECTION_ACTION_MIN_WIDTH_DP], [DETAIL_SECTION_ACTION_PADDING_DP]).
 *
 * 340dp is kept as a floor: it was the whole rule before, so every Chinese header stays on the
 * layout it had. Above that floor the row must also fit the parts; the English Notes subtitle is
 * a 69-character sentence and used to be clipped to "Tap a title to previ…" at 400dp.
 */
internal fun detailSectionHeaderFitsInline(
    availableWidthDp: Float,
    titleWidthDp: Float,
    countBadgeWidthDp: Float,
    subtitleWidthDp: Float,
    actionWidthDp: Float
): Boolean {
    if (availableWidthDp < DETAIL_SECTION_INLINE_MIN_WIDTH_DP) return false
    val requiredWidthDp = titleWidthDp +
        DETAIL_SECTION_TITLE_COUNT_GAP_DP +
        countBadgeWidthDp +
        (if (subtitleWidthDp > 0f) DETAIL_SECTION_SUBTITLE_GAP_DP + subtitleWidthDp else 0f) +
        actionWidthDp
    return requiredWidthDp <= availableWidthDp
}

@Composable
private fun DetailJumpChip(
    label: String,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = colors.surfaceContainerHigh,
        modifier = Modifier
            // Section-anchor chips include "笔记 N"; 40dp was below the accessibility target.
            .widthIn(min = GazetteMetrics.touch)
            .heightIn(min = GazetteMetrics.touch)
            .clip(MaterialTheme.shapes.extraSmall)
            .clickable(onClick = onClick)
            .semantics { role = Role.Button }
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurface
            )
        }
    }
}

/**
 * Section anchors for the detail LazyColumn. The indices mirror the exact item emission order:
 * header(0) -> PDFs(1) -> abstract(?) -> annotation header + cards(?) -> notes header(?) -> ...
 */
internal enum class DetailAnchor { PDF, ABSTRACT, ANNOTATIONS, NOTES }

internal data class DetailSectionIndices(
    val pdfs: Int,
    val abstract: Int?,
    val annotationsHeader: Int?,
    val notesHeader: Int?
) {
    fun indexOf(anchor: DetailAnchor): Int? = when (anchor) {
        DetailAnchor.PDF -> pdfs
        DetailAnchor.ABSTRACT -> abstract
        DetailAnchor.ANNOTATIONS -> annotationsHeader
        DetailAnchor.NOTES -> notesHeader
    }
}

internal fun detailSectionIndices(
    hasAbstract: Boolean,
    annotationCount: Int,
    hasNotes: Boolean
): DetailSectionIndices {
    val pdfs = 1
    var next = 2
    val abstract = if (hasAbstract) next++ else null
    val annotationsHeader = if (annotationCount > 0) next++ else null
    val afterAnnotations = next + annotationCount
    val notesHeader = if (hasNotes) afterAnnotations else null
    return DetailSectionIndices(
        pdfs = pdfs,
        abstract = abstract,
        annotationsHeader = annotationsHeader,
        notesHeader = notesHeader
    )
}

@Composable
fun EmptyDetailPane(
    modifier: Modifier = Modifier,
    firstRunGuideVisible: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    // Balance the masthead with the same inset below the page. Center against the entire
    // pane in short landscape windows, even when only the top rule is visible.
    val ruleHeight = with(LocalDensity.current) { GazetteMetrics.ruleHeightPx(density).toDp() }
    Column(modifier.fillMaxSize().background(colors.background)) {
        GazetteMastheadRule()
        CenteredDetailBody(Modifier.weight(1f)) {
            Surface(
                shape = RectangleShape,
                color = colors.surface,
                modifier = Modifier
                    .size(48.dp)
                    .testTag(DETAIL_EMPTY_PANE_CONTENT_TEST_TAG)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
            StateMessage(
                title = if (firstRunGuideVisible) {
                    R.string.reader_item_detail_empty_first_run_title
                } else {
                    R.string.reader_item_detail_empty_title
                },
                subtitle = if (firstRunGuideVisible) {
                    R.string.reader_item_detail_empty_first_run_subtitle
                } else {
                    R.string.reader_item_detail_empty_subtitle
                }
            )
        }
        Spacer(Modifier.height(ruleHeight))
    }
}

@Composable
private fun CenteredDetailBody(modifier: Modifier, content: @Composable () -> Unit) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .padding(horizontal = 24.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            content()
        }
    }
}

@Composable
private fun StateMessage(title: Int, subtitle: Int) {
    val colors = MaterialTheme.colorScheme
    Spacer(Modifier.height(12.dp))
    Text(
        text = stringResource(title),
        style = GazetteType.section,
        color = colors.onBackground,
        textAlign = TextAlign.Center,
        modifier = Modifier.semantics { heading() }
    )
    Spacer(Modifier.height(6.dp))
    Text(
        text = stringResource(subtitle),
        style = MaterialTheme.typography.bodySmall,
        color = colors.onSurfaceVariant,
        textAlign = TextAlign.Center
    )
}

/**
 * Targeted loading state for a newly selected item.
 *
 * Deliberately distinct from [EmptyDetailPane]: while the new key's aggregate is still being
 * queried the pane must not reuse the "pick a paper on the left" empty copy, and it must not
 * render the previous item's core. Every detail action stays unavailable until the aggregate
 * carrying the selected key arrives. Only a selection whose lookup is still running gets this
 * pane; one whose lookup ended without an aggregate gets [DetailUnavailablePane].
 */
@Composable
private fun DetailLoadingPane(
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.fillMaxSize().background(colors.background).statusBarsPadding()) {
        GazetteMastheadRule()
        CenteredDetailBody(Modifier.weight(1f).navigationBarsPadding()) {
            CircularProgressIndicator(
                modifier = Modifier.size(30.dp),
                color = colors.primary,
                strokeWidth = 2.5.dp
            )
            StateMessage(
                title = R.string.reader_item_detail_loading_title,
                subtitle = R.string.reader_item_detail_loading_subtitle
            )
        }
    }
}

/**
 * A selection whose lookup has ended without an aggregate: the item is gone, or the query failed.
 *
 * Loading is over for good here, so the pane says what happened instead of "正在加载所选文献…"
 * and leaves a way out. "重试" is offered only when asking again can help (a failed query); an item
 * that is gone does not come back by asking twice. The back action is the one the item view has,
 * because on a phone the list behind this pane is the only thing left to pick from.
 */
@Composable
private fun DetailUnavailablePane(
    modifier: Modifier = Modifier,
    title: Int,
    subtitle: Int,
    onRetry: (() -> Unit)?,
    showBackButton: Boolean,
    onBack: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
    ) {
        if (showBackButton) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.reader_item_detail_back_to_list),
                    tint = colors.onSurface,
                    modifier = Modifier.size(21.dp)
                )
            }
        }
        GazetteMastheadRule()
        CenteredDetailBody(Modifier.weight(1f).navigationBarsPadding()) {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = colors.error,
                modifier = Modifier.size(28.dp)
            )
            StateMessage(title, subtitle)
            if (onRetry != null) {
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = onRetry,
                    shape = RoundedCornerShape(1.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.onBackground,
                        contentColor = colors.background
                    ),
                    modifier = Modifier.heightIn(min = GazetteMetrics.touch)
                ) {
                    Text(stringResource(R.string.reader_item_detail_retry))
                }
            }
        }
    }
}

private val creatorsJsonParser = Json { ignoreUnknownKeys = true }
private const val NOTE_PREVIEW_LIMIT = 6
private val WHITESPACE_RUN_REGEX = Regex("""\s+""")
private val STRICT_DOI_REGEX = Regex("""^10\.\d{4,9}/\S+$""")
private val BARE_DOMAIN_URL_REGEX = Regex("""^[A-Za-z0-9.-]+\.[A-Za-z]{2,}(/.*)?$""")
private const val MAX_CREATORS_JSON_CHARS = 256 * 1024

internal fun resolveSafeDoiUrl(rawDoi: String?): String? {
    val trimmed = rawDoi?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed.length > 512) return null
    if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null

    if (trimmed.startsWith("https://", ignoreCase = true) ||
        trimmed.startsWith("http://", ignoreCase = true)
    ) {
        if (!isSafeNoteExternalNavigationUrl(trimmed)) return null
        val rest = if (trimmed.startsWith("https://", ignoreCase = true)) {
            trimmed.substring(8)
        } else {
            trimmed.substring(7)
        }
        val host = rest.substringBefore('/').substringBefore('?').substringBefore('#')
            .substringBefore(':').lowercase(Locale.US)
        return if (host == "doi.org" || host == "dx.doi.org") trimmed else null
    }

    val stripped = if (trimmed.startsWith("doi:", ignoreCase = true)) {
        trimmed.substring(4).trim()
    } else {
        trimmed
    }
    return if (STRICT_DOI_REGEX.matches(stripped)) {
        "https://doi.org/$stripped"
    } else {
        null
    }
}

internal fun resolveSafeMetadataUrl(rawUrl: String?): String? {
    val trimmed = rawUrl?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed.length > 4096) return null
    if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
    if (trimmed.startsWith("https://", ignoreCase = true) ||
        trimmed.startsWith("http://", ignoreCase = true)
    ) {
        return trimmed.takeIf { isSafeNoteExternalNavigationUrl(it) }
    }
    if (BARE_DOMAIN_URL_REGEX.matches(trimmed)) {
        val candidate = "https://$trimmed"
        return candidate.takeIf { isSafeNoteExternalNavigationUrl(it) }
    }
    return null
}

private fun parseCreators(creatorsJson: String, fallbackSummary: String): List<String> {
    if (creatorsJson.isNotBlank() && creatorsJson != "[]" && creatorsJson.length <= MAX_CREATORS_JSON_CHARS) {
        val parsed = runCatching {
            val element = creatorsJsonParser.parseToJsonElement(creatorsJson)
            if (element is JsonArray) {
                element.mapNotNull { entry ->
                    val obj = entry as? JsonObject ?: return@mapNotNull null
                    val singleName = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()
                    if (!singleName.isNullOrEmpty()) {
                        singleName
                    } else {
                        val first = obj["firstName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val last = obj["lastName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        listOf(first, last).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { null }
                    }
                }
            } else emptyList()
        }.getOrDefault(emptyList())

        if (parsed.isNotEmpty()) return parsed
    }

    return fallbackSummary
        .take(4096)
        .split(",", ";", "、") // not-ui-text: 解析 Zotero 作者摘要的分隔符，不显示
        .map { it.trim() }
        .filter { it.isNotEmpty() }
}

/**
 * Pure-Kotlin, crash-proof color parser for Zotero annotation hex strings (`#RGB`, `#ARGB`,
 * `#RRGGBB`, `#AARRGGBB`, or common CSS color names). Never calls `android.graphics.Color.parseColor`
 * and never throws on malformed or oversized inputs.
 */
internal fun parseSafeHexColor(raw: String?, fallback: Color): Color {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed.length > 24) return fallback

    val named = when (trimmed.lowercase(Locale.US)) {
        "yellow" -> 0xFFFFD400L
        "red" -> 0xFFFF6666L
        "green" -> 0xFF5FB236L
        "blue" -> 0xFF2EA8E5L
        "purple" -> 0xFFA28AE5L
        "magenta" -> 0xFFE56EEEL
        "orange" -> 0xFFF19837L
        "gray", "grey" -> 0xFFAAAAAAL
        else -> null
    }
    if (named != null) return Color(named)

    val hex = trimmed.removePrefix("#")
    if (hex.isEmpty() || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
        return fallback
    }

    val argb: Long = when (hex.length) {
        3 -> {
            val r = hex[0].digitToInt(16) * 17
            val g = hex[1].digitToInt(16) * 17
            val b = hex[2].digitToInt(16) * 17
            0xFF000000L or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
        }
        4 -> {
            val a = hex[0].digitToInt(16) * 17
            val r = hex[1].digitToInt(16) * 17
            val g = hex[2].digitToInt(16) * 17
            val b = hex[3].digitToInt(16) * 17
            (a.toLong() shl 24) or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
        }
        6 -> hex.toLongOrNull(16)?.let { 0xFF000000L or it } ?: return fallback
        8 -> hex.toLongOrNull(16) ?: return fallback
        else -> return fallback
    }
    return Color(argb)
}

private fun formatItemTypeLabel(itemType: String, strings: AppStrings): String {
    return when (itemType.lowercase(Locale.US)) {
        "journalarticle" -> strings[R.string.reader_item_detail_type_journal_article]
        "conferencepaper" -> strings[R.string.reader_item_detail_type_conference_paper]
        "preprint" -> strings[R.string.reader_item_detail_type_preprint]
        "book" -> strings[R.string.reader_item_detail_type_book]
        "booksection" -> strings[R.string.reader_item_detail_type_book_section]
        "thesis" -> strings[R.string.reader_item_detail_type_thesis]
        "report" -> strings[R.string.reader_item_detail_type_report]
        "webpage" -> strings[R.string.reader_item_detail_type_webpage]
        "blogpost" -> strings[R.string.reader_item_detail_type_blog_post]
        "patent" -> strings[R.string.reader_item_detail_type_patent]
        "presentation" -> strings[R.string.reader_item_detail_type_presentation]
        "manuscript" -> strings[R.string.reader_item_detail_type_manuscript]
        "document" -> strings[R.string.reader_item_detail_type_document]
        else -> itemType.ifBlank { strings[R.string.reader_item_detail_type_default] }
    }
}

internal fun formatAnnotationTypeLabel(type: String, strings: AppStrings): String {
    return when (type.trim().lowercase(Locale.US)) {
        "", "highlight" -> strings[R.string.reader_item_detail_annotation_type_highlight]
        "underline" -> strings[R.string.reader_item_detail_annotation_type_underline]
        "note" -> strings[R.string.reader_item_detail_annotation_type_note]
        "image" -> strings[R.string.reader_item_detail_annotation_type_image]
        "ink" -> strings[R.string.reader_item_detail_annotation_type_ink]
        "text" -> strings[R.string.reader_item_detail_annotation_type_text]
        else -> strings[R.string.reader_item_detail_annotation_type_default]
    }
}

/**
 * User-facing page hint for a Zotero annotation.
 *
 * The built-in reader pages by physical PDF index, while Zotero's `pageLabel` is the journal /
 * printed page (or a Roman numeral). Prefer the physical page from `sortIndex` and keep the
 * printed label beside it when the two differ, so "p. 3678" is no longer mistaken for page 3678
 * of a 20-page PDF. Returns null when neither value can be resolved.
 */
internal fun formatAnnotationPageHint(
    sortIndex: String,
    pageLabel: String,
    strings: AppStrings
): String? {
    val label = pageLabel.trim().take(32)
    val physicalIndex = resolveAnnotationPageIndex(sortIndex, label)
    return when {
        physicalIndex == null && label.isEmpty() -> null
        physicalIndex == null -> strings.format(R.string.reader_item_detail_page_label, label)
        label.isEmpty() || label == (physicalIndex + 1).toString() ->
            strings.format(R.string.reader_item_detail_physical_page, physicalIndex + 1)
        else -> strings.format(
            R.string.reader_item_detail_physical_page_and_label,
            physicalIndex + 1,
            label
        )
    }
}

internal fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}
