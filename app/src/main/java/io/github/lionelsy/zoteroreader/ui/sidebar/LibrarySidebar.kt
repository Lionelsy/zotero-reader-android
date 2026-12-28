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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.LibraryBooks
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.Notes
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
import androidx.compose.material.icons.rounded.ViewSidebar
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
import io.github.lionelsy.zoteroreader.ui.theme.EditorialSerif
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
        SidebarHeader(
            syncStatus = syncStatus,
            showCollapseButton = showCollapseButton,
            onCollapseSidebar = onCollapseSidebar
        )

        HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            // Quick Views
            stickyHeader(key = "static_section_views") {
                StickySectionHeader {
                    SidebarSectionLabel(
                        title = stringResource(R.string.sidebar_library_section_views_title),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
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
            stickyHeader(key = "static_section_collections") {
                StickySectionHeader {
                    Column {
                        Spacer(modifier = Modifier.height(14.dp))
                        SidebarSectionLabel(
                            title = stringResource(R.string.sidebar_library_section_collections_title),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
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
                    val isPrefetchingThis = prefetchState?.collectionKey == node.collection.key

                    CollectionTreeRow(
                        node = node,
                        selected = isSelected,
                        isPrefetching = isPrefetchingThis,
                        prefetchProgressText = if (isPrefetchingThis && prefetchState != null && prefetchState.total > 0) {
                            "${prefetchState.completed}/${prefetchState.total}"
                        } else null,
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

            // Tags Browser Section: label + manual/auto segment + search stay pinned together.
            stickyHeader(key = "static_section_tags") {
                StickySectionHeader {
                    Column {
                        Spacer(modifier = Modifier.height(14.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            SidebarSectionLabel(title = stringResource(R.string.sidebar_library_section_tags_title))
                            TagModeSegmentedPill(
                                showAutoTags = showAutoTags,
                                onToggle = onToggleShowAutoTags
                            )
                        }
                        TagFilterInput(
                            query = tagFilterQuery,
                            onQueryChange = onTagFilterQueryChange,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 6.dp)
                        )
                    }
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

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = colors.primaryContainer,
            modifier = Modifier.size(34.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(19.dp)
                )
            }
        }

        Spacer(modifier = Modifier.width(10.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = EditorialSerif,
                    fontWeight = FontWeight.Bold
                ),
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(statusDotColor)
                )
                Text(
                    text = syncStatus.headline,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (syncStatus.role == SyncDotRole.ERROR) colors.error else colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (showCollapseButton) {
            IconButton(
                onClick = onCollapseSidebar,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.ViewSidebar,
                    contentDescription = stringResource(R.string.sidebar_library_action_collapse_sidebar),
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(19.dp)
                )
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
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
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

    Row(
        modifier = Modifier
            .fillMaxWidth()
            // 48dp minimum height keeps the row at the minimum touch target at 100% text.
            .heightIn(min = 48.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(containerColor)
            // A tab, not a button: the row is one of several mutually exclusive views and TalkBack
            // must read "selected" for the active one.
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconColor,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
            ),
            color = contentColor,
            // At 252dp + 200% text "Recently read" / "Cached offline" did not fit one line and
            // the ellipsis cut through a word. A second line keeps every word whole; the row
            // grows vertically and the count stays centred.
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelMedium.tabular(),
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
    val clampedDepth = node.depth.coerceAtMost(5)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(containerColor)
            // The row is the collection's tab; the chevron and the prefetch button inside it stay
            // separately clickable and keep their own nodes.
            .selectable(selected = selected, role = Role.Tab, onClick = onSelect)
            .padding(start = 6.dp, end = 4.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Subtle vertical indent guide lines for nested collections
        if (clampedDepth > 0) {
            Row(
                modifier = Modifier.height(24.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                repeat(clampedDepth) {
                    Spacer(modifier = Modifier.width(7.dp))
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(extended.hairlineDivider)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
            }
        }

        // Expand/collapse chevron (48dp hit target, the same minimum as the other rows)
        if (node.hasChildren) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(MaterialTheme.shapes.medium)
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

        Icon(
            imageVector = if (selected || node.isExpanded) Icons.Rounded.FolderOpen else Icons.Rounded.Folder,
            contentDescription = null,
            tint = if (selected) colors.primary else colors.onSurfaceVariant,
            modifier = Modifier.size(16.dp)
        )

        Spacer(modifier = Modifier.width(7.dp))

        Text(
            text = node.collection.name,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            ),
            color = if (selected) colors.primary else colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )

        if (prefetchProgressText != null || node.recursiveItemCount > 0) {
            Spacer(modifier = Modifier.width(8.dp))
        }

        if (prefetchProgressText != null) {
            Text(
                text = prefetchProgressText,
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = colors.secondary,
                modifier = Modifier.padding(end = 4.dp)
            )
        } else if (node.recursiveItemCount > 0) {
            Text(
                text = node.recursiveItemCount.toString(),
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = if (selected) colors.primary else colors.onSurfaceVariant,
                modifier = Modifier.padding(end = 2.dp)
            )
        }

        // Offline prefetch button for the collection (48dp minimum touch target)
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(MaterialTheme.shapes.medium)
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

@Composable
private fun TagModeSegmentedPill(
    showAutoTags: Boolean,
    onToggle: (Boolean) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = colors.surfaceVariant,
        border = BorderStroke(1.dp, extended.hairlineDivider)
    ) {
        Row(
            modifier = Modifier.padding(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TagModeSegment(
                label = stringResource(R.string.sidebar_library_tag_mode_manual),
                selected = !showAutoTags,
                onClick = { if (showAutoTags) onToggle(false) }
            )
            TagModeSegment(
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
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            // A 48dp minimum in both directions keeps the control at the minimum touch target
            // while the label stays labelSmall. Two mutually exclusive modes: a radio group to
            // TalkBack.
            .heightIn(min = 48.dp)
            .widthIn(min = 48.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(if (selected) colors.surface else Color.Transparent)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            ),
            color = if (selected) colors.primary else colors.onSurfaceVariant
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
        shape = MaterialTheme.shapes.medium,
        color = colors.surface,
        border = BorderStroke(1.dp, extended.hairlineDivider)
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
            .clip(MaterialTheme.shapes.medium)
            .background(containerColor)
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
            style = MaterialTheme.typography.labelSmall.tabular(),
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
