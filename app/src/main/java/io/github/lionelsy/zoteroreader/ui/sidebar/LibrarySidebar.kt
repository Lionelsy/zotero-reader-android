package io.github.lionelsy.zoteroreader.ui.sidebar

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.LibraryBooks
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.automirrored.rounded.ViewSidebar
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.MarkEmailUnread
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Tag
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.db.TagWithCount
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.CollectionPrefetchState
import io.github.lionelsy.zoteroreader.ui.CollectionTreeNode
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
import io.github.lionelsy.zoteroreader.ui.SidebarCounts
import io.github.lionelsy.zoteroreader.ui.StartupRuntimeState
import io.github.lionelsy.zoteroreader.ui.rememberAppStrings
import io.github.lionelsy.zoteroreader.ui.theme.GazetteHeader
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMastheadRule
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.GazetteSectionRule
import io.github.lionelsy.zoteroreader.ui.theme.GazetteType
import io.github.lionelsy.zoteroreader.ui.theme.drawGazetteLeader
import io.github.lionelsy.zoteroreader.ui.theme.gazetteEdge
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.ui.theme.tabular

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun LibrarySidebar(
    activeFilter: NavigationFilter,
    counts: SidebarCounts,
    collections: List<CollectionTreeNode>,
    tags: List<TagWithCount>,
    showAutoTags: Boolean,
    tagFilterQuery: String,
    hasZoteroConfigured: Boolean,
    syncProgress: SyncProgress,
    syncState: SyncStateEntity?,
    prefetchState: CollectionPrefetchState?,
    showCollapseButton: Boolean,
    onCollapseSidebar: () -> Unit,
    onSelectFilter: (NavigationFilter) -> Unit,
    onToggleCollectionExpand: (String) -> Unit,
    onPrefetchCollection: (collectionKey: String, collectionName: String) -> Unit,
    onCancelPrefetch: () -> Unit,
    onToggleShowAutoTags: (Boolean) -> Unit,
    onTagFilterQueryChange: (String) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    // Retries the FAILED sync with its original type (a full pull stays full); null hides the
    // footer action. The host must not wire this to a plain incremental sync.
    onRetrySync: (() -> Unit)? = null,
    listState: LazyListState = rememberLazyListState(),
    settingsLoaded: Boolean = true,
    startupState: StartupRuntimeState = StartupRuntimeState.READY,
    onRetryStartup: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val strings = rememberAppStrings()
    // One resolved status object drives both the header dot/caption and the footer, so the two
    // can never disagree about whether a sync is running or failed. Before the runtime binding
    // lands, a neutral placeholder replaces every credential-derived conclusion.
    val startupFailed = startupState == StartupRuntimeState.FAILED
    val syncStatus = if (startupFailed) {
        SyncStatusPresentation(
            isRunning = false,
            role = SyncDotRole.ERROR,
            headline = strings[R.string.viewmodel_startup_load_failed]
        )
    } else if (!settingsLoaded) {
        SyncStatusPresentation(
            isRunning = syncProgress.isRunning,
            role = if (syncProgress.isRunning) SyncDotRole.RUNNING else SyncDotRole.READY,
            headline = strings[R.string.startup_ui_preparing]
        )
    } else {
        SyncCopy.resolve(
            progress = syncProgress,
            lastError = syncState?.lastError,
            hasZoteroConfigured = hasZoteroConfigured,
            lastSyncTimestamp = syncState?.lastSyncTimestamp ?: 0L,
            strings = strings
        )
    }

    Column(
        modifier = modifier
            .fillMaxHeight()
            .background(colors.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
    ) {
        // Brand Header + Sync Status Dot
        GazetteHeader {
            SidebarHeader(
                syncStatus = syncStatus,
                showCollapseButton = showCollapseButton,
                onCollapseSidebar = onCollapseSidebar
            )
        }

        GazetteMastheadRule()

        // The keyboard can leave less than one tag row below a pinned section. Measure the
        // actual list container height with BoxWithConstraints rather than reading
        // `listState.layoutInfo` inside `LazyColumn { ... }`: reading `layoutInfo` (which uses
        // `neverEqualPolicy()`) inside the lazy content lambda causes `LazyListItemProvider`'s
        // internal `derivedStateOf` to recreate `LazyListIntervalContent` on every measure pass
        // in an infinite 60fps recomposition loop.
        // All sections must switch together: if the tags stop sticking alone, the
        // collections heading remains pinned even after the last collection scrolls away.
        val pinThresholdDp = 296.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        // Keep the section label and its field in the same lazy item. When the IME
        // shrinks the pane, unpin them together without recreating the editor.
        val tagSearch = remember {
            movableContentOf<String, (String) -> Unit> { value, onChange ->
                TagFilterInput(
                    query = value,
                    onQueryChange = onChange,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
                )
            }
        }
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            val pinSections = maxHeight >= pinThresholdDp
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = GazetteMetrics.margin,
                    top = 12.dp,
                    end = GazetteMetrics.margin,
                    bottom = 24.dp
                )
            ) {
            // Quick Views
            sidebarSection(pinSections, key = "static_section_views") {
                StickySectionHeader {
                    SidebarSectionLabel(
                        title = stringResource(R.string.sidebar_library_section_views_title),
                        modifier = Modifier.padding(bottom = 7.dp)
                    )
                }
            }

            item(key = "static_nav_all") {
                QuickViewRow(
                    icon = Icons.AutoMirrored.Rounded.LibraryBooks,
                    label = stringResource(R.string.sidebar_library_nav_all_items),
                    count = counts.allItems,
                    selected = activeFilter == NavigationFilter.AllItems,
                    onClick = { onSelectFilter(NavigationFilter.AllItems) }
                )
            }

            item(key = "static_nav_unread") {
                QuickViewRow(
                    icon = Icons.Rounded.MarkEmailUnread,
                    label = stringResource(R.string.sidebar_library_nav_unread),
                    count = counts.unread,
                    selected = activeFilter == NavigationFilter.Unread,
                    onClick = { onSelectFilter(NavigationFilter.Unread) }
                )
            }

            item(key = "static_nav_recent") {
                QuickViewRow(
                    icon = Icons.Rounded.History,
                    label = stringResource(R.string.sidebar_library_nav_recently_read),
                    count = counts.recentlyRead,
                    selected = activeFilter == NavigationFilter.RecentlyRead,
                    onClick = { onSelectFilter(NavigationFilter.RecentlyRead) }
                )
            }

            item(key = "static_nav_cached") {
                QuickViewRow(
                    icon = Icons.Rounded.CloudDone,
                    label = stringResource(R.string.sidebar_library_nav_cached_offline),
                    count = counts.cached,
                    selected = activeFilter == NavigationFilter.CachedOffline,
                    onClick = { onSelectFilter(NavigationFilter.CachedOffline) }
                )
            }

            item(key = "static_nav_notes") {
                QuickViewRow(
                    icon = Icons.AutoMirrored.Rounded.Notes,
                    label = stringResource(R.string.sidebar_library_nav_all_notes),
                    count = counts.allNotes,
                    selected = activeFilter == NavigationFilter.AllNotes,
                    onClick = { onSelectFilter(NavigationFilter.AllNotes) }
                )
            }

            // Collections Tree Section: the section label stays pinned while the tree scrolls.
            sidebarSection(pinSections, key = "static_section_collections") {
                StickySectionHeader {
                    Spacer(Modifier.height(GazetteMetrics.sectionGap))
                    GazetteSectionRule()
                    SidebarSectionLabel(
                        title = stringResource(R.string.sidebar_library_section_collections_title),
                        modifier = Modifier.padding(top = 9.dp, bottom = 7.dp)
                    )
                }
            }

            val uniqueCollections = collections.distinctBy { it.collection.key }
            if (uniqueCollections.isEmpty()) {
                item(key = "static_collections_empty") {
                    Text(
                        text = when {
                            startupFailed -> stringResource(R.string.viewmodel_startup_load_failed)
                            !settingsLoaded -> stringResource(R.string.startup_ui_preparing)
                            hasZoteroConfigured -> stringResource(R.string.sidebar_library_collections_empty_configured)
                            else -> stringResource(R.string.sidebar_library_collections_empty_unconfigured)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            } else {
                items(
                    items = uniqueCollections,
                    key = { "user_col_${it.collection.key}" }
                ) { node ->
                    val isSelected = activeFilter is NavigationFilter.Collection &&
                        activeFilter.collectionKey == node.collection.key
                    val activePrefetch = prefetchState?.takeIf { it.collectionKey == node.collection.key }
                    val isPrefetchingThis = activePrefetch != null

                    CollectionTreeRow(
                        node = node,
                        selected = isSelected,
                        isPrefetching = isPrefetchingThis,
                        prefetchProgressText = activePrefetch?.takeIf { it.total > 0 }?.let {
                            "${it.completed}/${it.total}"
                        },
                        onSelect = {
                            onSelectFilter(
                                NavigationFilter.Collection(
                                    collectionKey = node.collection.key,
                                    collectionName = node.collection.name
                                )
                            )
                        },
                        onToggleExpand = { onToggleCollectionExpand(node.collection.key) },
                        onPrefetchClick = {
                            if (isPrefetchingThis) {
                                onCancelPrefetch()
                            } else {
                                onPrefetchCollection(node.collection.key, node.collection.name)
                            }
                        }
                    )
                }
            }

            sidebarSection(pinSections, key = "static_section_tags") {
                StickySectionHeader {
                    Spacer(Modifier.height(GazetteMetrics.sectionGap))
                    GazetteSectionRule()
                    SidebarSectionLabel(
                        title = stringResource(R.string.sidebar_library_section_tags_title),
                        modifier = Modifier.padding(top = 9.dp, bottom = 7.dp)
                    )
                    TagModeSegmentedPill(
                        showAutoTags = showAutoTags,
                        onToggle = onToggleShowAutoTags
                    )
                    tagSearch(tagFilterQuery, onTagFilterQueryChange)
                }
            }

            val uniqueTags = tags.distinctBy { it.tag }
            if (uniqueTags.isEmpty()) {
                item(key = "static_tags_empty") {
                    Text(
                        text = if (tagFilterQuery.isNotBlank()) stringResource(R.string.sidebar_library_tags_empty_filtered) else stringResource(R.string.sidebar_library_tags_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            } else {
                items(
                    items = uniqueTags,
                    key = { "user_tag_${it.tag}" }
                ) { tagItem ->
                    val isSelected = activeFilter is NavigationFilter.Tag &&
                        activeFilter.tag == tagItem.tag
                    TagBrowserRow(
                        tagItem = tagItem,
                        selected = isSelected,
                        onClick = { onSelectFilter(NavigationFilter.Tag(tagItem.tag)) }
                    )
                }
            }
            }
        }

        // Subtle Footer: Last Sync Info + Settings Shortcut
        HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)

        AnimatedVisibility(visible = syncProgress.isRunning) {
            val fraction = SyncCopy.progressFraction(syncProgress)
            if (fraction != null) {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = colors.primary,
                    trackColor = colors.primaryContainer
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = colors.primary,
                    trackColor = colors.primaryContainer
                )
            }
        }

        GazetteHeader {
            SidebarFooter(
                syncState = syncState,
                syncStatus = syncStatus,
                onOpenSettings = onOpenSettings,
                onRetrySync = onRetrySync,
                settingsLoaded = settingsLoaded,
                startupFailed = startupFailed,
                onRetryStartup = onRetryStartup
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun LazyListScope.sidebarSection(pin: Boolean, key: String, content: @Composable () -> Unit) {
    if (pin) stickyHeader(key = key) { content() } else item(key = key) { content() }
}

/**
 * Pinned section label. The background must stay opaque so list rows scrolling underneath never
 * bleed through the sticky header.
 */
@Composable
private fun StickySectionHeader(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background),
        content = content
    )
}

@Composable
private fun SidebarHeader(
    syncStatus: SyncStatusPresentation,
    showCollapseButton: Boolean,
    onCollapseSidebar: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val statusDotColor = when (syncStatus.role) {
        SyncDotRole.RUNNING -> colors.primary
        SyncDotRole.ERROR -> colors.error
        SyncDotRole.UNCONFIGURED -> colors.tertiary
        SyncDotRole.READY -> colors.secondary
        SyncDotRole.NEVER_SYNCED -> colors.onSurfaceVariant
    }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth <= GazetteMetrics.narrowWidth
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 58.dp)
                .padding(horizontal = GazetteMetrics.margin, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!narrow && LocalDensity.current.fontScale < 1.5f) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = if (narrow) GazetteType.narrowMasthead else GazetteType.masthead,
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(statusDotColor))
                    Text(
                        text = syncStatus.headline,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (syncStatus.role == SyncDotRole.ERROR) colors.error else colors.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (showCollapseButton) {
                IconButton(
                    onClick = onCollapseSidebar,
                    modifier = Modifier.size(GazetteMetrics.touch)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ViewSidebar,
                        contentDescription = stringResource(R.string.sidebar_library_action_collapse_sidebar),
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SidebarSectionLabel(
    title: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = title,
        style = GazetteType.section,
        color = MaterialTheme.colorScheme.onSurface,
        // Section labels are the sidebar's navigation headings: TalkBack can jump between them.
        modifier = modifier.semantics { heading() }
    )
}

@Composable
private fun QuickViewRow(
    icon: ImageVector,
    label: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val containerColor = if (selected) extended.selectedCardBackground else Color.Transparent
    val contentColor = if (selected) colors.primary else colors.onSurface
    val iconColor = if (selected) colors.primary else colors.onSurfaceVariant
    val labelLayout = remember { arrayOfNulls<TextLayoutResult>(1) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            // 48dp minimum height keeps the row at the minimum touch target at 100% text.
            .heightIn(min = 48.dp)
            .background(containerColor)
            .then(if (selected) Modifier.gazetteEdge(extended.selectedCardBorder) else Modifier)
            // A tab, not a button: the row is one of several mutually exclusive views and TalkBack
            // must read "selected" for the active one.
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconColor,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        // Keep the label filling its weighted slot under tight width constraints so Compose
        // never produces a loose-constraint overflow false positive and 2-line wrapping gets the
        // full slot, then paint the dotted leader into whatever trailing space a 1-line label leaves.
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
            ),
            color = contentColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { labelLayout[0] = it },
            modifier = Modifier
                .weight(1f)
                .drawBehind {
                    val layout = labelLayout[0] ?: return@drawBehind
                    if (layout.lineCount != 1) return@drawBehind
                    val gapPx = 8.dp.toPx()
                    val startX: Float
                    val endX: Float
                    if (layoutDirection == LayoutDirection.Ltr) {
                        startX = layout.getLineRight(0) + gapPx
                        endX = size.width
                    } else {
                        startX = 0f
                        endX = layout.getLineLeft(0) - gapPx
                    }
                    if (endX <= startX) return@drawBehind
                    drawGazetteLeader(
                        color = extended.gazetteRail,
                        startX = startX,
                        endX = endX,
                        centerY = size.height / 2f
                    )
                }
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = count.toString(),
            style = GazetteType.count,
            color = if (selected) colors.primary else colors.onSurfaceVariant
        )
    }
}

@Composable
private fun CollectionTreeRow(
    node: CollectionTreeNode,
    selected: Boolean,
    isPrefetching: Boolean,
    prefetchProgressText: String?,
    onSelect: () -> Unit,
    onToggleExpand: () -> Unit,
    onPrefetchClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val arrowRotation by animateFloatAsState(
        targetValue = if (node.isExpanded) 90f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "collection_arrow"
    )

    val containerColor = if (selected) extended.selectedCardBackground else Color.Transparent
    val levels = CollectionRowBudget.levels(node.depth)
    val railWidth = CollectionRowBudget.railDp(node.depth).dp
    val cancelLabel = stringResource(R.string.sidebar_list_action_cancel_prefetch)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(containerColor)
            .then(if (selected) Modifier.gazetteEdge(extended.selectedCardBorder) else Modifier)
            // The row is the collection's tab; the chevron and the prefetch button inside it stay
            // separately clickable and keep their own nodes.
            .selectable(selected = selected, role = Role.Tab, onClick = onSelect)
            .padding(start = CollectionRowBudget.START_DP.dp, end = CollectionRowBudget.END_DP.dp)
            .drawBehind {
                // One continuous rail, including through a wrapped title, no nested spacers.
                val step = CollectionRowBudget.RAIL_STEP_DP.dp.toPx()
                repeat(levels) { level ->
                    val inset = (level + 0.5f) * step
                    val x = if (layoutDirection == LayoutDirection.Ltr) inset else size.width - inset
                    drawLine(extended.hairlineDivider, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                }
            }
            .padding(start = railWidth),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Expand/collapse chevron (48dp hit target, the same minimum as the other rows)
        if (node.hasChildren) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clickable(onClick = onToggleExpand),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = if (node.isExpanded) {
                        stringResource(R.string.sidebar_library_action_collapse_subcollections)
                    } else {
                        stringResource(R.string.sidebar_library_action_expand_subcollections)
                    },
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier
                        .size(18.dp)
                        .rotate(arrowRotation)
                )
            }
        } else {
            Spacer(modifier = Modifier.width(48.dp))
        }

        val tail = prefetchProgressText ?: node.recursiveItemCount.takeIf { it > 0 }?.toString()
        CollectionCaption(
            name = node.collection.name,
            selected = selected,
            expanded = node.isExpanded,
            tail = tail,
            progress = prefetchProgressText != null,
            modifier = Modifier.weight(1f).padding(vertical = 5.dp)
        )

        // Offline prefetch button for the collection (48dp minimum touch target)
        Box(
            modifier = Modifier
                .size(48.dp)
                .semantics { if (isPrefetching) contentDescription = cancelLabel }
                .clickable(onClick = onPrefetchClick),
            contentAlignment = Alignment.Center
        ) {
            if (isPrefetching) {
                CircularProgressIndicator(
                    strokeWidth = 1.8.dp,
                    color = colors.secondary,
                    modifier = Modifier.size(15.dp)
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.CloudDownload,
                    contentDescription = stringResource(R.string.sidebar_library_action_prefetch_collection_pdf),
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

/** Measure the real tail once before assigning width to the name, without subcomposing each row. */
@Composable
private fun CollectionCaption(
    name: String,
    selected: Boolean,
    expanded: Boolean,
    tail: String?,
    progress: Boolean,
    modifier: Modifier
) {
    val colors = MaterialTheme.colorScheme
    Layout(
        modifier = modifier,
        content = {
            Icon(
                imageVector = if (selected || expanded) Icons.Rounded.FolderOpen else Icons.Rounded.Folder,
                contentDescription = null,
                tint = if (selected) colors.primary else colors.onSurfaceVariant,
                modifier = Modifier.size(CollectionRowBudget.FOLDER_DP.dp)
            )
            Text(
                text = name,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                ),
                color = if (selected) colors.primary else colors.onSurface,
                maxLines = if (LocalDensity.current.fontScale >= 1.5f) Int.MAX_VALUE else 3,
                overflow = TextOverflow.Ellipsis
            )
            if (tail != null) {
                Text(
                    text = tail,
                    style = GazetteType.count,
                    color = when {
                        progress -> colors.secondary
                        selected -> colors.primary
                        else -> colors.onSurfaceVariant
                    }
                )
            }
        }
    ) { children, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val width = constraints.maxWidth
        val end = CollectionRowBudget.TAIL_END_DP.dp.roundToPx()
        val number = children.getOrNull(2)?.measure(loose.copy(maxWidth = (width - end).coerceAtLeast(0)))
        val plan = CollectionRowBudget.allocate(width, number?.width ?: 0, progress, fontScale, density)
        val folder = if (plan.nameStartPx > 0) children[0].measure(loose) else null
        val title = children[1].measure(loose.copy(maxWidth = plan.nameWidthPx))
        val topHeight = maxOf(title.height, folder?.height ?: 0)
        val numberHeight = number?.height ?: 0
        val height = if (plan.stacked) topHeight + numberHeight else maxOf(topHeight, numberHeight)
        layout(width, height) {
            val firstLine = if (plan.stacked) topHeight else height
            folder?.placeRelative(0, (firstLine - folder.height) / 2)
            title.placeRelative(plan.nameStartPx, (firstLine - title.height) / 2)
            number?.placeRelative(
                (width - end - number.width).coerceAtLeast(0),
                if (plan.stacked) topHeight else (height - number.height) / 2
            )
        }
    }
}

@Composable
private fun TagModeSegmentedPill(
    showAutoTags: Boolean,
    onToggle: (Boolean) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors

    Surface(
        shape = RoundedCornerShape(GazetteMetrics.chipRadius),
        color = colors.surfaceVariant,
        border = BorderStroke(1.dp, extended.inputBorder)
    ) {
        Row(
            modifier = Modifier.padding(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TagModeSegment(
                modifier = Modifier.weight(1f),
                label = stringResource(R.string.sidebar_library_tag_mode_manual),
                selected = !showAutoTags,
                onClick = { if (showAutoTags) onToggle(false) }
            )
            TagModeSegment(
                modifier = Modifier.weight(1.6f),
                label = stringResource(R.string.sidebar_library_tag_mode_manual_and_automatic),
                selected = showAutoTags,
                onClick = { if (!showAutoTags) onToggle(true) }
            )
        }
    }
}

@Composable
private fun TagModeSegment(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            // A 48dp minimum in both directions keeps the control at the minimum touch target
            // while the label stays labelSmall. Two mutually exclusive modes: a radio group to
            // TalkBack.
            .heightIn(min = 48.dp)
            .widthIn(min = 48.dp)
            .clip(RoundedCornerShape(1.dp))
            .background(if (selected) colors.onSurface else Color.Transparent)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            ),
            color = if (selected) colors.background else colors.onSurfaceVariant
        )
    }
}

@Composable
private fun TagFilterInput(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors

    Surface(
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(GazetteMetrics.inputRadius),
        color = colors.surface,
        border = BorderStroke(1.dp, extended.inputBorder)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 9.dp, end = 3.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(15.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 6.dp)
            ) {
                if (query.isEmpty()) {
                    Text(
                        text = stringResource(R.string.sidebar_library_tag_search_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (query.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        // 48dp touch target instead of the previous 40dp icon box.
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable { onQueryChange("") },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.sidebar_library_action_clear_tag_search),
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun TagBrowserRow(
    tagItem: TagWithCount,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val containerColor = if (selected) extended.selectedCardBackground else Color.Transparent

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .background(containerColor)
            .then(if (selected) Modifier.gazetteEdge(extended.selectedCardBorder) else Modifier)
            // One tag view at a time, so the active tag is a selected tab; the name and the count
            // stay merged into this row's single announcement.
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Rounded.Tag,
            contentDescription = null,
            tint = if (selected) colors.primary else colors.onSurfaceVariant,
            modifier = Modifier.size(14.dp)
        )
        Spacer(modifier = Modifier.width(7.dp))
        Text(
            text = tagItem.tag,
            style = MaterialTheme.typography.bodySmall.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            ),
            color = if (selected) colors.primary else colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = tagItem.itemCount.toString(),
            style = GazetteType.count,
            color = if (selected) colors.primary else colors.onSurfaceVariant
        )
    }
}

@Composable
private fun SidebarFooter(
    syncState: SyncStateEntity?,
    syncStatus: SyncStatusPresentation,
    onOpenSettings: () -> Unit,
    onRetrySync: (() -> Unit)? = null,
    settingsLoaded: Boolean = true,
    startupFailed: Boolean = false,
    onRetryStartup: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val strings = rememberAppStrings()
    val lastSyncLabel = when {
        startupFailed -> strings[R.string.viewmodel_startup_load_failed]
        !settingsLoaded -> strings[R.string.startup_ui_preparing]
        syncStatus.isRunning -> syncStatus.headline
        (syncState?.lastSyncTimestamp ?: 0L) > 0L ->
            strings.format(
                R.string.sidebar_library_last_synced,
                UiCopy.relativeTimeLabel(syncState!!.lastSyncTimestamp, strings = strings)
            )
        else -> strings[R.string.sidebar_sync_copy_state_never]
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(onClick = onOpenSettings)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = lastSyncLabel,
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = colors.onSurface,
                maxLines = if (syncStatus.isRunning) 2 else 1,
                overflow = TextOverflow.Ellipsis
            )
            val detail = syncStatus.detail
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (syncStatus.role == SyncDotRole.ERROR) colors.error else colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (startupFailed && onRetryStartup != null) {
            TextButton(onClick = onRetryStartup) {
                Text(
                    text = stringResource(R.string.viewmodel_action_retry),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary
                )
            }
        }
        if (!startupFailed && syncStatus.role == SyncDotRole.ERROR && onRetrySync != null) {
            TextButton(onClick = onRetrySync) {
                Text(
                    text = stringResource(R.string.action_retry),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary
                )
            }
        }
        Icon(
            imageVector = Icons.Rounded.Settings,
            contentDescription = stringResource(R.string.sidebar_library_action_settings),
            tint = colors.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
}
