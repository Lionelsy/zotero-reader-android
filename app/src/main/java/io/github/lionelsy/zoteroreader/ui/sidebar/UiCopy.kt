package io.github.lionelsy.zoteroreader.ui.sidebar

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers
import io.github.lionelsy.zoteroreader.data.db.SearchQueryClassification
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Single source of truth for the user-facing vocabulary (词汇表) and for the small, pure
 * formatting helpers shared by the sidebar, detail and settings panes.
 *
 * Deliberately free of Android / Compose imports so plain JVM unit tests can lock the wording.
 * Translatable terms live in `strings_sidebar.xml` as `sidebar_term_*`. This object keeps only
 * the two language-neutral constants that cannot be translated.
 */
object UiTerms {
    // Neutral label for a PDF that is not detected as a bilingual copy. Never assume it is the
    // English original: a paper may have several unrelated PDFs, scans, supplements or translations.
    const val PDF_NEUTRAL = "PDF"
    const val ZOTERO_KEYS_URL = "https://www.zotero.org/settings/keys"
}

/**
 * The three things every first-run path must state, so an action never leaves its
 * prerequisites, destination or recovery implicit. They live inside each path's collapsible
 * help: on a narrow screen the primary action must stay near the top, not below three
 * paragraphs of explanation.
 */
data class GuidePathFacts(
    val prerequisite: String,
    val entry: String,
    val recovery: String
)

/**
 * Connection state of one optional PDF source on the first-run guide.
 *
 * The state is deliberately per source. The host's legacy "a PDF source is ready" flag is a
 * disjunction over OneDrive and the local folder; reading it as OneDrive completion was the bug
 * this model exists to prevent.
 */
enum class PdfSourceState {
    /** The host could not resolve this source (for example it only knows "some source is ready"). */
    Unknown,

    /** A probe (SAF grant / OAuth callback) is in flight. */
    Checking,

    /** Nothing has been configured for this source. */
    NotConfigured,

    /** A Client ID is saved but OneDrive has not been signed in yet. */
    ReadyToConnect,

    /** Probed and usable. */
    Connected,

    /** Configured before, but the current grant/token cannot be used until the user redoes it. */
    NeedsAttention
}

/**
 * What one optional PDF path renders: a short pill ([badge]), the state sentence ([label]) and
 * the label of the action that resolves or changes that state ([actionLabel]). Every status
 * carries an action so a path is never a dead end.
 */
data class PdfSourceStatus(
    val state: PdfSourceState,
    val badge: String,
    val label: String,
    val actionLabel: String
) {
    val connected: Boolean get() = state == PdfSourceState.Connected
    val needsAttention: Boolean get() = state == PdfSourceState.NeedsAttention
}

/**
 * Copy for the first-run guide's three paths: Zotero library/notes (read-only API Key),
 * a local folder (SAF original PDFs) and OneDrive (self-supplied Azure Client ID).
 *
 * Path 1 (connect Zotero, then sync) is the required one and owns the primary button. Paths 2
 * and 3 are alternative PDF sources: each states its own connection state and its own recovery
 * action, and neither is inferred from "some PDF source is ready". Each path lists 前提 (what
 * must be true before tapping), 点击后 (where the tap lands) and 失败时 (how to recover) in a
 * collapsed help section. The destinations match the current Settings screen: the Zotero
 * card, the OneDrive card and its collapsed "本地文件夹 PDF（可选）" section.
 * Pure Kotlin (the only non-standard-library type, [LocalMirrorStatus], is a plain sealed
 * interface) so plain JVM tests can lock the wording. The wording itself lives in
 * `strings_sidebar.xml` and reaches this object as an [AppStrings] parameter.
 */
object FirstRunGuideCopy {
    // The single-sentence texts (intro, badges, action labels, fact labels, help toggle, footer)
    // have no accessor here: the card reads them straight from R.string.sidebar_first_run_guide_*.
    // This object keeps only the logic that picks between texts, plus the one resource id below
    // that the instrumentation smoke test shares with the card.
    //
    // A resource id, not a literal: the OneDrive path's action while no Client ID is saved. The
    // card shows it through [UiCopy.oneDriveStatus]; OnboardingSmokeTest looks for the same entry,
    // so its assertion cannot be satisfied by a legacy string that production never renders.
    val ONEDRIVE_ACTION_CONNECT: Int = R.string.sidebar_first_run_guide_onedrive_action_connect

    /** The required path's three facts. */
    fun zoteroFacts(strings: AppStrings): GuidePathFacts = GuidePathFacts(
        prerequisite = strings[R.string.sidebar_first_run_guide_zotero_prerequisite],
        entry = strings[R.string.sidebar_first_run_guide_zotero_entry],
        recovery = strings[R.string.sidebar_first_run_guide_zotero_recovery]
    )

    /** The optional local-folder path's three facts. */
    fun localFolderFacts(strings: AppStrings): GuidePathFacts = GuidePathFacts(
        prerequisite = strings[R.string.sidebar_first_run_guide_local_folder_prerequisite],
        entry = strings[R.string.sidebar_first_run_guide_local_folder_entry],
        recovery = strings[R.string.sidebar_first_run_guide_local_folder_recovery]
    )

    /** The optional OneDrive path's three facts. */
    fun oneDriveFacts(strings: AppStrings): GuidePathFacts = GuidePathFacts(
        prerequisite = strings[R.string.sidebar_first_run_guide_onedrive_prerequisite],
        // The card's button starts OAuth directly once a Client ID is saved; the Settings card is
        // only the destination when the ID is missing or a sign-in is already pending. The old
        // "设置 → OneDrive：填好 Client ID" wording sent users to Settings for a button that never
        // goes there, so the paste-the-callback recovery entry was unfindable.
        entry = strings[R.string.sidebar_first_run_guide_onedrive_entry],
        recovery = strings[R.string.sidebar_first_run_guide_onedrive_recovery]
    )

    /**
     * Status of the local SAF folder, measured from its own readability probe.
     *
     * [status] is null only when the host could not resolve the source; that stays [PdfSourceState.Unknown]
     * rather than borrowing the OneDrive state.
     */
    fun localFolderStatus(status: LocalMirrorStatus?, strings: AppStrings): PdfSourceStatus = when (status) {
        null -> PdfSourceStatus(
            state = PdfSourceState.Unknown,
            badge = strings[R.string.sidebar_first_run_guide_local_unknown_badge],
            label = strings[R.string.sidebar_first_run_guide_local_unknown_label],
            actionLabel = strings[R.string.sidebar_first_run_guide_local_action_choose_or_replace]
        )
        LocalMirrorStatus.Disabled -> PdfSourceStatus(
            state = PdfSourceState.NotConfigured,
            badge = strings[R.string.sidebar_first_run_guide_local_not_configured_badge],
            label = strings[R.string.sidebar_first_run_guide_local_not_configured_label],
            actionLabel = strings[R.string.sidebar_first_run_guide_local_action_choose]
        )
        LocalMirrorStatus.Checking -> PdfSourceStatus(
            state = PdfSourceState.Checking,
            badge = strings[R.string.sidebar_first_run_guide_local_checking_badge],
            label = strings[R.string.sidebar_first_run_guide_local_checking_label],
            actionLabel = strings[R.string.sidebar_first_run_guide_local_action_replace]
        )
        is LocalMirrorStatus.SafAccessible, is LocalMirrorStatus.DirectAccessible -> PdfSourceStatus(
            state = PdfSourceState.Connected,
            badge = strings[R.string.sidebar_first_run_guide_local_connected_badge],
            label = strings[R.string.sidebar_first_run_guide_local_connected_label],
            actionLabel = strings[R.string.sidebar_first_run_guide_local_action_replace]
        )
        is LocalMirrorStatus.SafPermissionRevoked -> PdfSourceStatus(
            state = PdfSourceState.NeedsAttention,
            badge = strings[R.string.sidebar_first_run_guide_local_permission_revoked_badge],
            label = strings[R.string.sidebar_first_run_guide_local_permission_revoked_label],
            actionLabel = strings[R.string.sidebar_first_run_guide_local_action_reauthorize]
        )
        is LocalMirrorStatus.SafUnavailable -> PdfSourceStatus(
            state = PdfSourceState.NeedsAttention,
            badge = strings[R.string.sidebar_first_run_guide_local_unavailable_badge],
            label = strings[R.string.sidebar_first_run_guide_local_unavailable_label],
            actionLabel = strings[R.string.sidebar_first_run_guide_local_action_reauthorize]
        )
        is LocalMirrorStatus.DirectUnreadable -> PdfSourceStatus(
            state = PdfSourceState.NeedsAttention,
            badge = strings[R.string.sidebar_first_run_guide_local_unreadable_badge],
            label = strings[R.string.sidebar_first_run_guide_local_unreadable_label],
            actionLabel = strings[R.string.sidebar_first_run_guide_local_action_reauthorize]
        )
    }

    /**
     * Status of OneDrive, measured only from its own Client ID / sign-in inputs.
     *
     * [signedIn] null means "not resolved by the host" (e.g. the host only knows that *some* PDF
     * source is ready). That is never upgraded to [PdfSourceState.Connected]: a local folder (or
     * a cached PDF) does not prove OneDrive is signed in.
     */
    fun oneDriveStatus(
        signedIn: Boolean?,
        clientIdConfigured: Boolean?,
        signInPending: Boolean = false,
        strings: AppStrings
    ): PdfSourceStatus = when {
        signInPending -> PdfSourceStatus(
            state = PdfSourceState.Checking,
            badge = strings[R.string.sidebar_first_run_guide_onedrive_signing_in_badge],
            label = strings[R.string.sidebar_first_run_guide_onedrive_signing_in_label],
            actionLabel = strings[R.string.sidebar_first_run_guide_action_go_to_settings]
        )
        signedIn == true -> PdfSourceStatus(
            state = PdfSourceState.Connected,
            badge = strings[R.string.sidebar_first_run_guide_onedrive_connected_badge],
            label = strings[R.string.sidebar_first_run_guide_onedrive_connected_label],
            actionLabel = strings[R.string.sidebar_first_run_guide_onedrive_action_manage]
        )
        signedIn == false && clientIdConfigured == true -> PdfSourceStatus(
            state = PdfSourceState.ReadyToConnect,
            badge = strings[R.string.sidebar_first_run_guide_onedrive_ready_badge],
            label = strings[R.string.sidebar_first_run_guide_onedrive_ready_label],
            actionLabel = strings[R.string.sidebar_first_run_guide_onedrive_action_sign_in]
        )
        signedIn == false -> PdfSourceStatus(
            state = PdfSourceState.NotConfigured,
            badge = strings[R.string.sidebar_first_run_guide_onedrive_signed_out_badge],
            label = if (clientIdConfigured == false) {
                strings[R.string.sidebar_first_run_guide_onedrive_signed_out_needs_client_id_label]
            } else {
                strings[R.string.sidebar_first_run_guide_onedrive_signed_out_may_continue_label]
            },
            actionLabel = strings[FirstRunGuideCopy.ONEDRIVE_ACTION_CONNECT]
        )
        clientIdConfigured == true -> PdfSourceStatus(
            state = PdfSourceState.Checking,
            badge = strings[R.string.sidebar_first_run_guide_onedrive_checking_badge],
            label = strings[R.string.sidebar_first_run_guide_onedrive_checking_label],
            actionLabel = strings[R.string.sidebar_first_run_guide_onedrive_action_manage]
        )
        else -> PdfSourceStatus(
            state = PdfSourceState.Unknown,
            badge = strings[R.string.sidebar_first_run_guide_onedrive_unknown_badge],
            label = strings[R.string.sidebar_first_run_guide_onedrive_unknown_label],
            actionLabel = strings[R.string.sidebar_first_run_guide_action_go_to_settings]
        )
    }
}

/** Which shared search-query limit, if any, the applied query exceeds. */
enum class SearchLimitNotice { None, TooLong, TooManyWords }

object UiCopy {
    /**
     * Time of day through the locale in effect for each call. Deliberately not a cached field:
     * lint's ConstantLocale flags a [Locale.getDefault] captured at class-load time, and such a
     * formatter would keep a locale the user has since changed.
     */
    internal fun timeOfDayFormat(): DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault(Locale.Category.FORMAT))

    /**
     * Same-year date through the per-language pattern of [patternRes] (`M 月 d 日`, `MMM d`): the
     * resource is a `DateTimeFormatter` pattern, so no language is forced into a numeric
     * month/day pair that another language would read the other way round.
     */
    private fun formatMonthDay(date: LocalDate, patternRes: Int, strings: AppStrings): String =
        date.format(
            DateTimeFormatter.ofPattern(strings[patternRes], Locale.getDefault(Locale.Category.FORMAT))
        )

    /** Thousands-grouped count (6259 -> "6,259") following the user's locale grouping. */
    fun formatCount(count: Int): String = String.format(Locale.getDefault(), "%,d", count)

    /**
     * Human "last sync" label: same local day -> 今天 HH:mm, previous day -> 昨天 HH:mm,
     * same year -> "M 月 d 日", otherwise ISO yyyy-MM-dd. Returns "" for non-positive stamps.
     */
    fun relativeTimeLabel(
        epochMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        strings: AppStrings
    ): String {
        if (epochMillis <= 0L) return ""
        val target = Instant.ofEpochMilli(epochMillis).atZone(zone)
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val date = target.toLocalDate()
        val time = target.format(timeOfDayFormat())
        return when (date) {
            today -> strings.format(R.string.sidebar_ui_copy_relative_today, time)
            today.minusDays(1L) -> strings.format(R.string.sidebar_ui_copy_relative_yesterday, time)
            else -> if (date.year == today.year) {
                formatMonthDay(date, R.string.sidebar_ui_copy_relative_month_day, strings)
            } else {
                date.toString()
            }
        }
    }

    /**
     * Calendar label for a Zotero UTC modification stamp (no time of day): 今天 / 昨天 /
     * "M 月 d 日" / yyyy-MM-dd, converted to [zone] first so a note edited at 23:30 UTC shows the
     * correct local day. Unparseable input falls back to the first 10 characters.
     */
    fun dateLabel(
        rawUtc: String,
        zone: ZoneId = ZoneId.systemDefault(),
        nowMillis: Long = System.currentTimeMillis(),
        strings: AppStrings
    ): String {
        val trimmed = rawUtc.trim()
        if (trimmed.isEmpty()) return ""
        val date = parseUtcInstant(trimmed)?.atZone(zone)?.toLocalDate()
            ?: return trimmed.take(10)
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        return when {
            date == today -> strings[R.string.sidebar_ui_copy_date_today]
            date == today.minusDays(1L) -> strings[R.string.sidebar_ui_copy_date_yesterday]
            date.year == today.year ->
                formatMonthDay(date, R.string.sidebar_ui_copy_date_month_day, strings)
            else -> date.toString()
        }
    }

    private fun parseUtcInstant(raw: String): Instant? {
        // ISO-8601 with an explicit offset, e.g. 2026-12-01T23:30:00Z
        runCatching { OffsetDateTime.parse(raw) }.getOrNull()?.let { return it.toInstant() }
        // Zone-less local date-time; Zotero stamps are UTC.
        runCatching { LocalDateTime.parse(raw) }.getOrNull()?.let { return it.toInstant(ZoneOffset.UTC) }
        // Zotero SQL-style UTC stamp, e.g. 2026-12-01 23:30:00
        runCatching { LocalDateTime.parse(raw.replace(' ', 'T')) }.getOrNull()
            ?.let { return it.toInstant(ZoneOffset.UTC) }
        runCatching { LocalDate.parse(raw) }.getOrNull()
            ?.let { return it.atStartOfDay(ZoneOffset.UTC).toInstant() }
        return null
    }

    /** Title/subtitle pair for an empty list view. [subtitle] is omitted when null. */
    data class EmptyStateCopy(val title: String, val subtitle: String? = null)

    /** Maps an applied (trimmed, debounced) query to the explicit limit state; never truncates. */
    fun searchLimitNotice(appliedSearchQuery: String): SearchLimitNotice =
        when (LibraryQueryHelpers.classifySearchQuery(appliedSearchQuery)) {
            SearchQueryClassification.Empty,
            is SearchQueryClassification.Valid -> SearchLimitNotice.None
            is SearchQueryClassification.OverLimitChars -> SearchLimitNotice.TooLong
            is SearchQueryClassification.OverLimitTerms -> SearchLimitNotice.TooManyWords
        }

    /**
     * Empty-state copy for the current filter, keeping the distinction between "not configured
     * yet", "configured but never synced" and "synced but empty". `hasEverSynced == null` means the
     * sync state has not been read from the database yet (cold start) and suppresses the guide.
     */
    fun emptyState(
        filter: NavigationFilter,
        isSearching: Boolean,
        hasZoteroConfigured: Boolean,
        hasEverSynced: Boolean?,
        strings: AppStrings,
        searchLimit: SearchLimitNotice = SearchLimitNotice.None
    ): EmptyStateCopy {
        when (searchLimit) {
            SearchLimitNotice.TooLong -> return EmptyStateCopy(
                strings.format(
                    R.string.sidebar_ui_copy_search_limit_chars,
                    LibraryQueryHelpers.MAX_LIKE_QUERY_LENGTH.toString()
                )
            )
            SearchLimitNotice.TooManyWords -> return EmptyStateCopy(
                strings.format(
                    R.string.sidebar_ui_copy_search_limit_terms,
                    LibraryQueryHelpers.MAX_FTS_TOKENS.toString()
                )
            )
            SearchLimitNotice.None -> Unit
        }
        val searchSubtitle = when (filter) {
            is NavigationFilter.AllNotes -> strings[R.string.sidebar_ui_copy_empty_search_subtitle_notes]
            else -> strings[R.string.sidebar_ui_copy_empty_search_subtitle_generic]
        }
        return when (filter) {
            NavigationFilter.AllNotes -> when {
                isSearching -> EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_notes_search_title],
                    searchSubtitle
                )
                !hasZoteroConfigured -> EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_notes_unconfigured_title],
                    strings[R.string.sidebar_ui_copy_empty_notes_unconfigured_subtitle]
                )
                hasEverSynced == null -> EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_notes_loading_title]
                )
                hasEverSynced == false -> EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_notes_never_synced_title],
                    strings[R.string.sidebar_ui_copy_empty_notes_never_synced_subtitle]
                )
                else -> EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_notes_synced_title],
                    strings[R.string.sidebar_ui_copy_empty_notes_synced_subtitle]
                )
            }
            NavigationFilter.AllItems -> when {
                isSearching -> EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_items_search_title],
                    searchSubtitle
                )
                hasEverSynced == null -> EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_items_loading_title]
                )
                !hasZoteroConfigured -> EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_items_unconfigured_title],
                    strings[R.string.sidebar_ui_copy_empty_items_unconfigured_subtitle]
                )
                hasEverSynced == false -> EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_items_never_synced_title],
                    strings[R.string.sidebar_ui_copy_empty_items_never_synced_subtitle]
                )
                else -> EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_items_synced_title],
                    strings[R.string.sidebar_ui_copy_empty_items_synced_subtitle]
                )
            }
            NavigationFilter.Unread ->
                if (isSearching) EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_unread_search_title],
                    searchSubtitle
                )
                else EmptyStateCopy(strings[R.string.sidebar_ui_copy_empty_unread_title])
            NavigationFilter.RecentlyRead ->
                if (isSearching) EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_recent_search_title],
                    searchSubtitle
                )
                else EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_recent_title],
                    strings[R.string.sidebar_ui_copy_empty_recent_subtitle]
                )
            NavigationFilter.CachedOffline ->
                if (isSearching) EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_cached_search_title],
                    searchSubtitle
                )
                else EmptyStateCopy(
                    strings[R.string.sidebar_ui_copy_empty_cached_title],
                    strings[R.string.sidebar_ui_copy_empty_cached_subtitle]
                )
            is NavigationFilter.Collection ->
                if (isSearching) {
                    EmptyStateCopy(
                        strings[R.string.sidebar_ui_copy_empty_collection_search_title],
                        searchSubtitle
                    )
                } else {
                    EmptyStateCopy(strings[R.string.sidebar_ui_copy_empty_collection_title])
                }
            is NavigationFilter.Tag ->
                if (isSearching) {
                    EmptyStateCopy(
                        strings[R.string.sidebar_ui_copy_empty_tag_search_title],
                        searchSubtitle
                    )
                } else {
                    EmptyStateCopy(strings[R.string.sidebar_ui_copy_empty_tag_title])
                }
        }
    }

    /**
     * Resolve the tri-state "has ever synced" used by empty states:
     * - null before the first `sync_state` emission (show "正在读取文库…"),
     * - false when the emission is "no row" (configured but never synced),
     * - true only after a successful sync timestamp.
     *
     * Treating null-row as null (the old bug) made a just-saved API Key show "正在读取文库…"
     * forever and suppressed the first-run "立即同步" step.
     */
    fun hasEverSynced(syncStateLoaded: Boolean, lastSyncTimestamp: Long?): Boolean? = when {
        !syncStateLoaded -> null
        lastSyncTimestamp == null -> false
        else -> lastSyncTimestamp > 0L
    }

    /**
     * Whether the list pane should host [FirstRunGuideCard] instead of the empty-state copy.
     *
     * The guide only makes sense for a genuinely empty, unfiltered library in the All Items view
     * that has not yet completed a successful sync. Searching, a collection/tag/unread filter, or
     * a synced library must keep its normal empty-state copy.
     */
    fun shouldShowFirstRunGuide(
        isLibraryEmpty: Boolean,
        isSearching: Boolean,
        hasZoteroConfigured: Boolean,
        hasEverSynced: Boolean?,
        isAllItemsView: Boolean = true
    ): Boolean = isAllItemsView &&
        isLibraryEmpty &&
        !isSearching &&
        (!hasZoteroConfigured || hasEverSynced == false)
}
