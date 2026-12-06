package io.github.lionelsy.zoteroreader.ui.sidebar

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Locks the empty-state and first-run-guide wording shared by the list pane and settings. */
class UiCopyTest {

    /** The first-run guide reads its wording from the default (Chinese) string resources. */
    private val strings: AppStrings = ResourceFileAppStrings()

    @Test
    fun emptyState_distinguishesUnconfiguredNeverSyncedAndSyncedEmpty() {
        val unconfigured = UiCopy.emptyState(
            filter = NavigationFilter.AllItems,
            isSearching = false,
            hasZoteroConfigured = false,
            hasEverSynced = true,
            strings = strings
        )
        assertEquals("还没有文献", unconfigured.title)

        val neverSynced = UiCopy.emptyState(
            filter = NavigationFilter.AllItems,
            isSearching = false,
            hasZoteroConfigured = true,
            hasEverSynced = false,
            strings = strings
        )
        assertEquals("文库还是空的", neverSynced.title)
        assertTrue(neverSynced.subtitle.orEmpty().contains("同步"))

        val syncedEmpty = UiCopy.emptyState(
            filter = NavigationFilter.AllItems,
            isSearching = false,
            hasZoteroConfigured = true,
            hasEverSynced = true,
            strings = strings
        )
        assertEquals("文库里还没有文献", syncedEmpty.title)

        val notesLoading = UiCopy.emptyState(
            filter = NavigationFilter.AllNotes,
            isSearching = false,
            hasZoteroConfigured = true,
            hasEverSynced = null,
            strings = strings
        )
        assertEquals("正在读取文库…", notesLoading.title)
    }

    @Test
    fun emptyState_usesSearchWordingForEveryFilter() {
        val search = UiCopy.emptyState(
            filter = NavigationFilter.AllItems,
            isSearching = true,
            hasZoteroConfigured = true,
            hasEverSynced = true,
            strings = strings
        )
        assertEquals("没有找到匹配的文献", search.title)
        assertTrue(search.subtitle.orEmpty().contains("标题、作者、摘要、标签与笔记"))

        val notesSearch = UiCopy.emptyState(
            filter = NavigationFilter.AllNotes,
            isSearching = true,
            hasZoteroConfigured = true,
            hasEverSynced = true,
            strings = strings
        )
        assertEquals("没有找到匹配的笔记", notesSearch.title)

        listOf(
            NavigationFilter.RecentlyRead,
            NavigationFilter.CachedOffline,
            NavigationFilter.Collection("COL1", "深度学习"),
            NavigationFilter.Tag("transformer")
        ).forEach { filter ->
            val copy = UiCopy.emptyState(
                filter = filter,
                isSearching = true,
                hasZoteroConfigured = true,
                hasEverSynced = true,
                strings = strings
            )
            assertEquals(
                "Filtered search in $filter must say no match, not no content",
                "没有找到匹配的文献",
                copy.title
            )
        }
    }

    @Test
    fun emptyState_coldStartSuppressesPrematureClaims() {
        val loading = UiCopy.emptyState(
            filter = NavigationFilter.AllItems,
            isSearching = false,
            hasZoteroConfigured = true,
            hasEverSynced = null,
            strings = strings
        )
        assertEquals("正在读取文库…", loading.title)
        assertNull(loading.subtitle)
    }

    @Test
    fun emptyState_filterSpecificWordingDoesNotInventContent() {
        val unread = UiCopy.emptyState(
            filter = NavigationFilter.Unread,
            isSearching = false,
            hasZoteroConfigured = true,
            hasEverSynced = true,
            strings = strings
        )
        assertEquals("没有未读文献", unread.title)
        assertNull(unread.subtitle)

        val cached = UiCopy.emptyState(
            filter = NavigationFilter.CachedOffline,
            isSearching = false,
            hasZoteroConfigured = true,
            hasEverSynced = true,
            strings = strings
        )
        assertEquals("还没有离线缓存的 PDF", cached.title)
    }

    @Test
    fun hasEverSynced_distinguishesUnreadNoRowAndSynced() {
        assertNull(
            "Before the first sync_state emission the UI must stay in loading state",
            UiCopy.hasEverSynced(syncStateLoaded = false, lastSyncTimestamp = null)
        )
        assertEquals(
            false,
            UiCopy.hasEverSynced(syncStateLoaded = true, lastSyncTimestamp = null)
        )
        assertEquals(
            false,
            UiCopy.hasEverSynced(syncStateLoaded = true, lastSyncTimestamp = 0L)
        )
        assertEquals(
            true,
            UiCopy.hasEverSynced(syncStateLoaded = true, lastSyncTimestamp = 1L)
        )
    }

    @Test
    fun pdfLabels_doNotAssumeAnEnglishOriginal() {
        // A paper may have several unrelated PDFs, scans, supplements or translations. Only a
        // detected bilingual copy gets the "双语" label; every other PDF is presented neutrally.
        assertEquals("PDF", UiTerms.PDF_NEUTRAL)
        assertEquals("双语", strings[R.string.sidebar_term_pdf_bilingual])
        assertEquals("双语", strings[R.string.sidebar_term_pdf_bilingual_short])
    }

    @Test
    fun firstRunGuide_onlyHostedForUnsyncedEmptyUnfilteredLibrary() {
        assertTrue(
            "Unconfigured empty library needs the setup guide",
            UiCopy.shouldShowFirstRunGuide(
                isLibraryEmpty = true,
                isSearching = false,
                hasZoteroConfigured = false,
                hasEverSynced = null,
            )
        )
        assertTrue(
            "Configured but never synced needs the sync step",
            UiCopy.shouldShowFirstRunGuide(
                isLibraryEmpty = true,
                isSearching = false,
                hasZoteroConfigured = true,
                hasEverSynced = false,
            )
        )

        assertFalse(
            "A completed sync must show the normal empty library view",
            UiCopy.shouldShowFirstRunGuide(
                isLibraryEmpty = true,
                isSearching = false,
                hasZoteroConfigured = true,
                hasEverSynced = true,
            )
        )
        assertFalse(
            "Cold start must not flash the guide before sync state is read",
            UiCopy.shouldShowFirstRunGuide(
                isLibraryEmpty = true,
                isSearching = false,
                hasZoteroConfigured = true,
                hasEverSynced = null,
            )
        )
        assertFalse(
            "An active search must keep the no-results copy",
            UiCopy.shouldShowFirstRunGuide(
                isLibraryEmpty = true,
                isSearching = true,
                hasZoteroConfigured = false,
                hasEverSynced = false,
            )
        )
        assertFalse(
            "A non-empty library must render items",
            UiCopy.shouldShowFirstRunGuide(
                isLibraryEmpty = false,
                isSearching = false,
                hasZoteroConfigured = true,
                hasEverSynced = false,
            )
        )
        assertFalse(
            "An empty collection/tag/unread view must keep its filter-specific copy",
            UiCopy.shouldShowFirstRunGuide(
                isLibraryEmpty = true,
                isSearching = false,
                hasZoteroConfigured = true,
                hasEverSynced = false,
                isAllItemsView = false
            )
        )
    }

    @Test
    fun firstRunGuide_oneDriveStatusIsNeverInferredFromAnotherPdfSource() {
        // Host only knows "at least one PDF source is ready" (for example a local SAF folder).
        // That is not proof of a OneDrive login, so the path must stay unresolved.
        val unresolved = FirstRunGuideCopy.oneDriveStatus(
            signedIn = null,
            clientIdConfigured = null,
            strings = strings
        )
        assertEquals(PdfSourceState.Unknown, unresolved.state)
        assertEquals("未确认", unresolved.badge)
        assertFalse("any PDF source must not become OneDrive connected", unresolved.badge.contains("已连接"))

        // Only a signed-in flag may produce Connected.
        val signedIn = FirstRunGuideCopy.oneDriveStatus(
            signedIn = true,
            clientIdConfigured = null,
            strings = strings
        )
        assertEquals(PdfSourceState.Connected, signedIn.state)
        assertEquals("已连接", signedIn.badge)
        assertEquals(strings[R.string.sidebar_first_run_guide_onedrive_action_manage], signedIn.actionLabel)

        // Client ID saved but no login yet is a distinct state with its own recovery action.
        val readyToConnect = FirstRunGuideCopy.oneDriveStatus(
            signedIn = false,
            clientIdConfigured = true,
            strings = strings
        )
        assertEquals(PdfSourceState.ReadyToConnect, readyToConnect.state)
        assertEquals(strings[R.string.sidebar_first_run_guide_onedrive_action_sign_in], readyToConnect.actionLabel)

        // No Client ID and no login: the path is unconfigured, not "done" because the local
        // folder happens to work.
        val unconfigured = FirstRunGuideCopy.oneDriveStatus(
            signedIn = false,
            clientIdConfigured = false,
            strings = strings
        )
        assertEquals(PdfSourceState.NotConfigured, unconfigured.state)
        assertEquals(strings[R.string.sidebar_first_run_guide_onedrive_action_connect], unconfigured.actionLabel)

        // A browser hand-back in flight is its own state, not Connected.
        val pending = FirstRunGuideCopy.oneDriveStatus(
            signedIn = false,
            clientIdConfigured = true,
            signInPending = true,
            strings = strings
        )
        assertEquals(PdfSourceState.Checking, pending.state)
    }

    @Test
    fun firstRunGuide_localFolderStatusComesFromItsOwnProbe() {
        val notChosen = FirstRunGuideCopy.localFolderStatus(
            status = LocalMirrorStatus.Disabled,
            strings = strings
        )
        assertEquals(PdfSourceState.NotConfigured, notChosen.state)
        assertEquals(strings[R.string.sidebar_first_run_guide_local_action_choose], notChosen.actionLabel)

        val checking = FirstRunGuideCopy.localFolderStatus(
            status = LocalMirrorStatus.Checking,
            strings = strings
        )
        assertEquals(PdfSourceState.Checking, checking.state)

        val saf = FirstRunGuideCopy.localFolderStatus(
            status = LocalMirrorStatus.SafAccessible("内部存储/Zotero"),
            strings = strings
        )
        assertEquals(PdfSourceState.Connected, saf.state)
        assertEquals("已连接", saf.badge)
        assertEquals(strings[R.string.sidebar_first_run_guide_local_action_replace], saf.actionLabel)

        val direct = FirstRunGuideCopy.localFolderStatus(
            status = LocalMirrorStatus.DirectAccessible("/sdcard/Zotero"),
            strings = strings
        )
        assertEquals(PdfSourceState.Connected, direct.state)

        // A revoked/unreadable grant is actionable, never shown as connected and never with the
        // "choose a folder" label that pretends nothing was configured.
        listOf(
            LocalMirrorStatus.SafPermissionRevoked("内部存储/Zotero"),
            LocalMirrorStatus.SafUnavailable("内部存储/Zotero"),
            LocalMirrorStatus.DirectUnreadable("/sdcard/Zotero")
        ).forEach { status ->
            val copy = FirstRunGuideCopy.localFolderStatus(status = status, strings = strings)
            assertEquals("$status must need attention", PdfSourceState.NeedsAttention, copy.state)
            assertEquals(strings[R.string.sidebar_first_run_guide_local_action_reauthorize], copy.actionLabel)
            assertFalse("$status must not claim connected", copy.badge == "已连接")
        }

        // The host might not have resolved the source yet (combined flag true, no per-source
        // value). "Unknown" keeps the local folder from inheriting OneDrive's status.
        val unresolved = FirstRunGuideCopy.localFolderStatus(status = null, strings = strings)
        assertEquals(PdfSourceState.Unknown, unresolved.state)
        assertTrue(unresolved.actionLabel.isNotBlank())
    }

    @Test
    fun firstRunGuide_everyOptionalPathStatesItsOwnOutcomeAndAction() {
        val statuses = listOf(
            FirstRunGuideCopy.localFolderStatus(status = LocalMirrorStatus.Disabled, strings = strings),
            FirstRunGuideCopy.localFolderStatus(status = LocalMirrorStatus.Checking, strings = strings),
            FirstRunGuideCopy.localFolderStatus(status = LocalMirrorStatus.SafAccessible("x"), strings = strings),
            FirstRunGuideCopy.localFolderStatus(
                status = LocalMirrorStatus.SafPermissionRevoked("x"),
                strings = strings
            ),
            FirstRunGuideCopy.localFolderStatus(status = null, strings = strings),
            FirstRunGuideCopy.oneDriveStatus(signedIn = null, clientIdConfigured = null, strings = strings),
            FirstRunGuideCopy.oneDriveStatus(signedIn = false, clientIdConfigured = false, strings = strings),
            FirstRunGuideCopy.oneDriveStatus(signedIn = false, clientIdConfigured = true, strings = strings),
            FirstRunGuideCopy.oneDriveStatus(signedIn = true, clientIdConfigured = null, strings = strings)
        )
        statuses.forEach { status ->
            assertTrue("every status needs a pill", status.badge.isNotBlank())
            assertTrue("every status needs a sentence", status.label.isNotBlank())
            assertTrue("every status needs an action", status.actionLabel.isNotBlank())
        }

        // Connected and broken are different user situations, so they cannot share the same
        // action; otherwise the card collapses both optional sources into one "go to settings".
        val connected = FirstRunGuideCopy.localFolderStatus(
            status = LocalMirrorStatus.SafAccessible("x"),
            strings = strings
        )
        val broken = FirstRunGuideCopy.localFolderStatus(
            status = LocalMirrorStatus.SafPermissionRevoked("x"),
            strings = strings
        )
        assertFalse(connected.actionLabel == broken.actionLabel)

        // The three facts are one tap away, not printed under every path by default.
        assertEquals(
            "前提 · 点击后 · 失败时",
            strings[R.string.sidebar_first_run_guide_help_toggle_collapsed]
        )
        assertEquals(
            "收起前提与恢复",
            strings[R.string.sidebar_first_run_guide_help_toggle_expanded]
        )

        // The intro still leads with the required path and labels the other two as PDF sources.
        val intro = strings[R.string.sidebar_first_run_guide_intro]
        assertTrue(intro.startsWith("先完成第 1 条"))
        assertTrue(intro.contains("PDF 来源"))
    }

    @Test
    fun firstRunGuide_unresolvedOneDriveWithAClientIdIsStillOnlyChecking() {
        // A saved Client ID tells the card which login to offer, not that a token exists.
        val checking = FirstRunGuideCopy.oneDriveStatus(
            signedIn = null,
            clientIdConfigured = true,
            strings = strings
        )
        assertEquals(PdfSourceState.Checking, checking.state)
        assertEquals("检查中", checking.badge)
        assertEquals(strings[R.string.sidebar_first_run_guide_onedrive_action_manage], checking.actionLabel)

        val unknown = FirstRunGuideCopy.oneDriveStatus(
            signedIn = null,
            clientIdConfigured = false,
            strings = strings
        )
        assertEquals(PdfSourceState.Unknown, unknown.state)
        assertEquals("未确认", unknown.badge)
        assertEquals(strings[R.string.sidebar_first_run_guide_action_go_to_settings], unknown.actionLabel)
    }

    @Test
    fun firstRunGuide_pendingSignInOutranksAStaleSignedInFlag() {
        // While the browser hand-back is in flight the source is neither Connected nor a reason
        // to show the management label; it is a transient "登录中".
        val pending = FirstRunGuideCopy.oneDriveStatus(
            signedIn = true,
            clientIdConfigured = true,
            signInPending = true,
            strings = strings
        )

        assertEquals(PdfSourceState.Checking, pending.state)
        assertEquals("登录中", pending.badge)
        assertEquals(strings[R.string.sidebar_first_run_guide_action_go_to_settings], pending.actionLabel)
    }

    @Test
    fun firstRunGuide_attentionAndConnectedBadgesAreDistinct() {
        val connected = FirstRunGuideCopy.localFolderStatus(
            status = LocalMirrorStatus.SafAccessible("x"),
            strings = strings
        )
        assertEquals("已连接", connected.badge)
        assertTrue(connected.connected)
        assertFalse(connected.needsAttention)

        listOf(
            LocalMirrorStatus.SafPermissionRevoked("x"),
            LocalMirrorStatus.SafUnavailable("x"),
            LocalMirrorStatus.DirectUnreadable("x")
        ).forEach { status ->
            val copy = FirstRunGuideCopy.localFolderStatus(status = status, strings = strings)
            assertEquals("$status", PdfSourceState.NeedsAttention, copy.state)
            assertEquals("$status", "需处理", copy.badge)
            assertEquals("$status", strings[R.string.sidebar_first_run_guide_local_action_reauthorize], copy.actionLabel)
            assertTrue("$status", copy.needsAttention)
            assertFalse("$status", copy.connected)
        }
    }

    @Test
    fun firstRunGuide_everyPathStatesPrerequisiteDestinationAndRecovery() {
        listOf(
            FirstRunGuideCopy.zoteroFacts(strings),
            FirstRunGuideCopy.localFolderFacts(strings),
            FirstRunGuideCopy.oneDriveFacts(strings)
        ).forEach { facts ->
            assertTrue(facts.prerequisite.isNotBlank())
            assertTrue(facts.entry.isNotBlank())
            assertTrue(facts.recovery.isNotBlank())
        }

        // The local action names the system picker; it must not send users to Settings for a
        // picker the button itself opens.
        val localAction = strings[R.string.sidebar_first_run_guide_local_action_choose]
        assertEquals("选择本地文件夹", localAction)
        assertFalse(localAction.contains("设置"))
        // OneDrive's unconfigured action is its own "去连接", not the local folder's action.
        val unconfigured = FirstRunGuideCopy.oneDriveStatus(
            signedIn = false,
            clientIdConfigured = false,
            strings = strings
        )
        assertEquals(strings[R.string.sidebar_first_run_guide_onedrive_action_connect], unconfigured.actionLabel)
        assertFalse(unconfigured.actionLabel == localAction)
    }

    /**
     * The three paths' sentences, word for word. They used to be Kotlin constants that only had
     * `isNotBlank` checks; as resources they can be edited by anyone touching the XML, so the
     * wording a first-run user reads is pinned here exactly as it was before the migration.
     */
    @Test
    fun firstRunGuide_pathSentencesKeepTheirWording() {
        val zotero = FirstRunGuideCopy.zoteroFacts(strings)
        assertEquals("有 Zotero 账号；API Key 只勾选文库与笔记的读取权限，不勾写入", zotero.prerequisite)
        assertEquals("设置 →「Zotero 文库」：粘贴 Key 并保存；回到本页点「立即同步」", zotero.entry)
        assertEquals(
            "提示「Key 无效或权限不足」：打开侧边栏 → 设置 →「Zotero 文库」换一个只读 Key；网络失败：稍后点「立即同步」重试",
            zotero.recovery
        )

        val localFolder = FirstRunGuideCopy.localFolderFacts(strings)
        assertEquals("手机里已有 Zotero/storage 的副本，且文库已同步过（同步后才能把文献对到文件）", localFolder.prerequisite)
        assertEquals(
            "按钮直接打开系统文件选择器：选直接包含 8 位 Key 子文件夹的 Zotero/storage 目录；也可在设置 → OneDrive 卡片底部「本地文件夹 PDF（可选）」重新选择",
            localFolder.entry
        )
        assertEquals(
            "读取权限失效或选错目录：重新选择；若系统不允许直接读取，改用文件选择器授权，或改为从 OneDrive 下载",
            localFolder.recovery
        )

        val oneDrive = FirstRunGuideCopy.oneDriveFacts(strings)
        assertEquals("先在 Azure 门户创建应用并填入 Client ID（不是密码），再登录 Microsoft", oneDrive.prerequisite)
        assertEquals(
            "已保存 Client ID 时点本卡「登录 OneDrive」直接打开浏览器授权；尚未保存时会先打开设置 → OneDrive 卡片填写 Client ID，保存后再点「登录 OneDrive」",
            oneDrive.entry
        )
        assertEquals(
            "浏览器没跳回 App：在设置 → OneDrive 展开「登录后没有自动跳回 App？」并粘贴回调地址；授权被拒或失败：核对 Client ID 与回调地址后再点「登录 OneDrive」",
            oneDrive.recovery
        )

        assertEquals(
            "先完成第 1 条：连接 Zotero 并同步文库与笔记。第 2、3 条是 PDF 来源，按需选一个或都配，也可以稍后在设置里补上。",
            strings[R.string.sidebar_first_run_guide_intro]
        )
        assertEquals(
            "Key 已保存；点「立即同步」拉取文库与笔记",
            strings[R.string.sidebar_first_run_guide_zotero_sync_ready]
        )
        assertEquals(
            "以上配置随时可以在设置里修改；文库与笔记始终只读。",
            strings[R.string.sidebar_first_run_guide_footer]
        )
    }

    /** Each state of each optional PDF source shows its own badge and sentence. */
    @Test
    fun firstRunGuide_statusSentencesKeepTheirWording() {
        fun local(status: LocalMirrorStatus?) =
            FirstRunGuideCopy.localFolderStatus(status = status, strings = strings)

        val unknown = local(null)
        assertEquals("未确认", unknown.badge)
        assertEquals("本地文件夹状态未确认；已配置的 PDF 来源也可能是 OneDrive", unknown.label)
        val notConfigured = local(LocalMirrorStatus.Disabled)
        assertEquals("未配置", notConfigured.badge)
        assertEquals("未选择本地文件夹", notConfigured.label)
        val checking = local(LocalMirrorStatus.Checking)
        assertEquals("检查中", checking.badge)
        assertEquals("正在检查文件夹权限…", checking.label)
        val connected = local(LocalMirrorStatus.SafAccessible("x"))
        assertEquals("已授权，打开 PDF 时优先从本机读取", connected.label)
        val revoked = local(LocalMirrorStatus.SafPermissionRevoked("x"))
        assertEquals("文件夹读取权限已失效，需要重新选择", revoked.label)
        assertEquals("需处理", revoked.badge)
        val unavailable = local(LocalMirrorStatus.SafUnavailable("x"))
        assertEquals("需处理", unavailable.badge)
        assertEquals("文件夹当前无法访问（可能已移动，或提供方不可用），请重新选择", unavailable.label)
        val unreadable = local(LocalMirrorStatus.DirectUnreadable("x"))
        assertEquals("需处理", unreadable.badge)
        assertEquals("系统不允许直接读取该文件夹，请改用文件选择器授权", unreadable.label)

        fun oneDrive(signedIn: Boolean?, clientIdConfigured: Boolean?, signInPending: Boolean = false) =
            FirstRunGuideCopy.oneDriveStatus(
                signedIn = signedIn,
                clientIdConfigured = clientIdConfigured,
                signInPending = signInPending,
                strings = strings
            )

        val signingIn = oneDrive(signedIn = true, clientIdConfigured = true, signInPending = true)
        assertEquals("登录中", signingIn.badge)
        assertEquals("正在等待浏览器完成登录并跳回 App", signingIn.label)
        val signedIn = oneDrive(signedIn = true, clientIdConfigured = null)
        assertEquals("已登录 Microsoft 账号，点开文献时按需下载 PDF", signedIn.label)
        val ready = oneDrive(signedIn = false, clientIdConfigured = true)
        assertEquals("待登录", ready.badge)
        assertEquals("已填 Azure 应用 ID，尚未登录 Microsoft", ready.label)
        val signedOut = oneDrive(signedIn = false, clientIdConfigured = false)
        assertEquals("未登录", signedOut.badge)
        assertEquals("未登录 OneDrive；需要自己的 Azure 应用 ID", signedOut.label)
        val mayContinue = oneDrive(signedIn = false, clientIdConfigured = null)
        assertEquals("未登录", mayContinue.badge)
        assertEquals("未登录 OneDrive；若已填 Azure 应用 ID，可直接继续登录", mayContinue.label)
        val probing = oneDrive(signedIn = null, clientIdConfigured = true)
        assertEquals("检查中", probing.badge)
        assertEquals("已填 Azure 应用 ID，正在确认登录状态", probing.label)
        val unresolved = oneDrive(signedIn = null, clientIdConfigured = false)
        assertEquals("未确认", unresolved.badge)
        assertEquals("登录状态未确认；本地文件夹可用不代表已登录 OneDrive", unresolved.label)
    }

    /**
     * The relative/date labels are templates now; their expanded sentences must equal the old
     * Kotlin interpolation (`今天 11:30`, `${month} 月 ${day} 日`).
     */
    @Test
    fun relativeAndDateLabelsExpandToTheSameChineseSentences() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val now = Instant.parse("2026-12-02T04:00:00Z").toEpochMilli() // 12:00 in Shanghai

        assertEquals(
            "今天 11:30",
            UiCopy.relativeTimeLabel(
                Instant.parse("2026-12-02T03:30:00Z").toEpochMilli(),
                now,
                shanghai,
                strings
            )
        )
        assertEquals(
            "昨天 18:00",
            UiCopy.relativeTimeLabel(
                Instant.parse("2026-12-01T10:00:00Z").toEpochMilli(),
                now,
                shanghai,
                strings
            )
        )
        assertEquals(
            "1 月 5 日",
            UiCopy.relativeTimeLabel(
                Instant.parse("2026-01-05T10:00:00Z").toEpochMilli(),
                now,
                shanghai,
                strings
            )
        )
        assertEquals("", UiCopy.relativeTimeLabel(0L, now, shanghai, strings))

        assertEquals("今天", UiCopy.dateLabel("2026-12-01T20:30:00Z", shanghai, now, strings))
        assertEquals("昨天", UiCopy.dateLabel("2026-11-30T20:30:00Z", shanghai, now, strings))
        assertEquals("11 月 30 日", UiCopy.dateLabel("2026-11-29T20:30:00Z", shanghai, now, strings))
    }

    @Test
    fun firstRunGuide_cardKeepsPathOnePrimaryAndHelpCollapsed() {
        val file = File(
            "src/main/java/io/github/lionelsy/zoteroreader/ui/sidebar/FirstRunGuideCard.kt"
        )
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        val source = file.readText().replace("\r\n", "\n")

        // Path 1 owns the tinted container and the filled button; the optional PDF sources use
        // outlined buttons so a narrow first-run screen shows the required action first.
        assertTrue(source.contains("colors.primaryContainer.copy(alpha = 0.32f)"))
        val firstFilledButton = source.indexOf("Button(")
        val firstOutlinedButton = source.indexOf("OutlinedButton(")
        assertTrue("path 1 must use a filled Button", firstFilledButton in 0 until firstOutlinedButton)

        // Each optional path receives its own probe/fact status, never the combined flag.
        assertTrue(source.contains("status = localPdfStatus"))
        assertTrue(source.contains("status = oneDrivePdfStatus"))
        assertTrue(source.contains("FirstRunGuideCopy.localFolderStatus("))
        assertTrue(source.contains("FirstRunGuideCopy.oneDriveStatus("))
        assertTrue(
            "combined==true must not resolve the local folder",
            source.contains(
                "localFolderStatus ?: if (isOneDriveReady) null else LocalMirrorStatus.Disabled"
            )
        )
        assertTrue(
            "combined==true must not resolve OneDrive sign-in",
            source.contains("oneDriveSignedIn ?: if (isOneDriveReady) null else false")
        )

        // Help is collapsed by default, and the action sits above it so the three facts cannot
        // push the primary control off a narrow screen.
        assertTrue(
            source.contains("var helpExpanded by rememberSaveable { mutableStateOf(false) }")
        )
        val actions = source.indexOf("actions()")
        val toggle = source.indexOf("helpExpanded = !helpExpanded")
        val expandedBranch = source.indexOf("if (helpExpanded) {")
        assertTrue("actions() must exist", actions >= 0)
        assertTrue("help toggle must exist", toggle > actions)
        assertTrue("help facts must be hidden until expanded", expandedBranch > toggle)

        // The wording is no longer in the Kotlin: the card hands one AppStrings to both status
        // calls and to the three fact builders, and reads single sentences from the sidebar
        // string resources (whose Chinese text the tests above pin down).
        assertTrue(
            "the card must obtain AppStrings from rememberAppStrings() (type inference allowed)",
            Regex("""val\s+strings\s*(?::\s*AppStrings)?\s*=\s*rememberAppStrings\(\)""")
                .containsMatchIn(source)
        )
        assertTrue(source.contains("strings = strings"))
        listOf("zoteroFacts", "localFolderFacts", "oneDriveFacts").forEach { name ->
            assertTrue(
                "the card must call FirstRunGuideCopy.$name with the same strings",
                Regex("""FirstRunGuideCopy\.$name\(\s*(?:strings\s*=\s*)?strings\s*\)""")
                    .containsMatchIn(source)
            )
        }
        listOf(
            "sidebar_first_run_guide_intro",
            "sidebar_first_run_guide_zotero_done_synced",
            "sidebar_first_run_guide_zotero_done_key_saved",
            "sidebar_first_run_guide_zotero_sync_ready",
            "sidebar_first_run_guide_badge_required",
            "sidebar_first_run_guide_badge_optional",
            "sidebar_first_run_guide_help_toggle_expanded",
            "sidebar_first_run_guide_help_toggle_collapsed",
            "sidebar_first_run_guide_fact_label_prerequisite",
            "sidebar_first_run_guide_fact_label_entry",
            "sidebar_first_run_guide_fact_label_recovery",
            "sidebar_first_run_guide_footer"
        ).forEach { name ->
            assertTrue(
                "the card must read R.string.$name through stringResource",
                Regex("""stringResource\(\s*(?:id\s*=\s*)?R\.string\.$name\s*\)""")
                    .containsMatchIn(source)
            )
        }
    }

    /**
     * lint ConstantLocale: a `DateTimeFormatter` cached in a field keeps the Locale.getDefault()
     * from class-load time, while the user can change the system language during the process's
     * life. The HH:mm pattern must be built from the locale in effect for each call.
     */
    @Test
    fun relativeTimeDoesNotFormatWithALocaleFrozenAtClassLoad() {
        val cachedFormatters = UiCopy::class.java.declaredFields
            .filter { DateTimeFormatter::class.java.isAssignableFrom(it.type) }
        assertTrue(
            "UiCopy must not cache a DateTimeFormatter (found ${cachedFormatters.map { it.name }})",
            cachedFormatters.isEmpty()
        )
        val source = File("src/main/java/io/github/lionelsy/zoteroreader/ui/sidebar/UiCopy.kt")
            .readText()
            .replace("\r\n", "\n")
        assertTrue(
            "the HH:mm formatter must read Locale.getDefault(...) when it is created",
            Regex("""DateTimeFormatter\.ofPattern\(\s*"HH:mm"\s*,\s*Locale\.getDefault\(""")
                .containsMatchIn(source)
        )
    }

    @Test
    fun firstRunGuide_hasNoGenericPdfSourceReadyClaim() {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/ui/sidebar/UiCopy.kt")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        val source = file.readText().replace("\r\n", "\n")

        assertFalse(
            "a generic 'PDF source ready' sentence is what made OneDrive look configured",
            source.contains("PDF_SOURCE_READY")
        )
        val resourceValues = ResourceFileAppStrings().allStrings()
        listOf("PDF 来源已就绪", "PDF 来源已可用").forEach { phrase ->
            assertFalse(
                "no string resource may restore the generic claim: $phrase",
                resourceValues.any { it.contains(phrase) }
            )
        }
    }
}
