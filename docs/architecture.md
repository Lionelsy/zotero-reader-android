# ZoteroOneDriveAndroid 架构与数据流

本文说明当前源码的单模块架构，以及两条主数据流。现状句与行号最近一次对照仓库核对于 2026-12-05（当时的提交加工作区改动；此后又随 2026-12-06 的改动搬过行号。同日仓库历史压缩成一个提交，更早的提交 SHA 不再能在仓库里解析）：

1. **Zotero Web API → Room → Compose UI**（书目、笔记、批注的只读同步与展示）
2. **Microsoft Graph → `files/pdf_cache/` → `PdfRenderer`**（PDF 按需获取与渲染）

> **文档范围与证据纪律**：本文只基于源码阅读和只读命令撰写。撰写与 2026-12-05 核对时都**没有运行 Gradle、Docker、adb，也没有连接真机或模拟器**。文中行号对应该次核对时的工作区，代码变动后可能偏移，引用时以函数 / 类名为准。构建与测试的运行记录见 §8.2，验证入口见 §8。

---

## 1. 事实基线

| 项目 | 当前值 | 证据 |
| :--- | :--- | :--- |
| Gradle 模块 | 只有一个应用模块 `:app`，没有 `:core`、`:data`、`:feature` 等子模块 | `settings.gradle.kts:23-24` |
| 应用身份 | `applicationId = io.github.lionelsy.zoteroreader`，桌面名 `Zotero Reader` | `app/build.gradle.kts:73`（`namespace`）、`:77`（`applicationId`）、`app/src/main/res/values/strings.xml:3` |
| SDK / 版本 | `compileSdk 35`、`minSdk 26`、`targetSdk 35`；`versionCode 2`、`versionName 1.0.1`（唯一来源是根目录 `version.properties`，构建脚本在配置阶段读取） | `app/build.gradle.kts:17-33,74-81`、`version.properties:4-5` |
| UI | Jetpack Compose，单 `MainActivity`；窗口宽度驱动 1/2/3 栏布局 | `app/src/main/java/io/github/lionelsy/zoteroreader/MainActivity.kt:27-89`、`ui/MainScreen.kt:136-245`（`AdaptiveLayoutPolicy`）与 `:927`（调用点） |
| 持久化 | Room 2.6.1，数据库 `zotero_od.db`，schema 版本 3，显式迁移 | `data/db/AppDatabase.kt:12-26,59,68-162` |
| 网络 | OkHttp 4.12 + Retrofit 2.11；无自建后端 | `app/build.gradle.kts:177-182`；`PRIVACY.md` 第 1 节「摘要」 |
| 依赖装配 | 无 Hilt/Koin；`ZoteroOdApplication` 手工实现 `AppDependencies`，服务为进程级单例 | `domain/Contracts.kt:633`（`AppDependencies`）、`ZoteroOdApp.kt:79,227-289` |
| 数据库加密 | 未使用 SQLCipher；依赖应用沙盒与系统文件级加密 | `PRIVACY.md` §5.1；`AppDatabase.kt:164-171` |

**单模块不等于单层。** 代码用包边界维持分层：`domain` 定义服务契约与跨层模型，`data/*` 实现网络、数据库和缓存，`ui/*` 只消费 `StateFlow`，`util/*` 提供崩溃记录、脱敏和外部打开。`ZoteroOdApplication` 是唯一的装配点，因此测试可以在不启动 Android 的情况下替换 `AppDependencies` 的假实现。

> 注意：`domain/Contracts.kt:85-102` 仍保留阶段 2 的接口约定注释（`io.github.lionelsy.zoteroreader.ui.reader`、`EmbeddedPdfReaderScreen`）。当前实际实现位于 `ui/pdf/PdfViewerScreen.kt`；读代码时以实际类为准，这段注释是历史约定。

---

## 2. 总览

```text
┌────────────────────────────── Android 进程 ──────────────────────────────┐
│                                                                          │
│  Zotero Web API v3                 Microsoft Graph v1.0                  │
│  api.zotero.org (GET only)         graph.microsoft.com (GET)             │
│        │                                  │                              │
│        ▼                                  ▼                              │
│  data/zotero                        data/onedrive                        │
│  ZoteroApi (Retrofit)               OneDriveAuthManager (PKCE)           │
│  ZoteroSyncRepository               OneDriveGraphClient                  │
│  ZoteroJsonParser                   OneDriveFileManager ──► pdf_cache/   │
│        │                                  │                    │         │
│        ▼                                  ▼                    ▼         │
│  data/db (Room v3)  ◄──────────  attachment cache metadata   ui/pdf      │
│  items/notes/.../sync_state       (localCachePath, ETag,      PdfPage     │
│        │                           lastOpenedAt)              Renderer    │
│        │ Flow<...>                                                │      │
│        ▼                                                          ▼      │
│  ui/MainViewModel  ──StateFlow──►  ui/MainScreen / list / detail / reader│
│                                                                          │
│  data/prefs: EncryptedSharedPreferences (secrets) + SharedPreferences    │
└──────────────────────────────────────────────────────────────────────────┘
```

两条流只在两个点相交：

- 同步写入 `attachments` 行时保留 `localCachePath`、`remoteETag`、`cachedSizeBytes`、`lastReadPage` 等本地列；远端文件名/MD5 变化时返回需要删除的缓存路径。
- 打开 PDF 成功后，`OneDriveFileManager` 回写缓存元数据，`MainViewModel` 更新 `isRead`、`lastReadAt`、附件 `lastOpenedAt` 与阅读进度。

另有第三条很小的只读流（H-48）：设置页「版本与更新」卡片的「检查更新」→ `data/updates/AppUpdateChecker.kt:78-111` → `api.github.com` 的一次匿名 `GET`。它的结果只进入 `MainViewModel.updateCheck`（`ui/MainViewModel.kt:2509-2510`，内存里的状态，不写库、不写偏好），卡片上的「打开发布页」把下载和安装交给浏览器与系统安装器。没有任何启动、定时或后台路径会触发它。

---

## 3. 流程 A：Zotero API → Room → UI

### 3.1 只读 API 边界

`ZoteroApi` 只声明 6 个 `GET` 调用、5 个端点（`data/zotero/ZoteroApi.kt:25-77`）：

| 调用 | 端点 | 用途 |
| :--- | :--- | :--- |
| `getCurrentKey` | `GET /keys/current` | 校验 Key、读取用户 ID 与权限 |
| `getCollections` | `GET /users/{uid}/collections` | 分组，`limit=100` 自动翻页 |
| `getItemVersions` | `GET /users/{uid}/items?format=versions` | 变更 key + 版本 |
| `getItemsByKeys` | `GET /users/{uid}/items?itemKey=...` | 每批 50 个 key 的详情 |
| `getTopItems` | `GET /users/{uid}/items/top` | 大库全量同步时的「论文优先」预取，best-effort，不推进水位 |
| `getDeleted` | `GET /users/{uid}/deleted` | 远端删除墓碑 |

`ZoteroApiClientFactory` 在 Retrofit 客户端上追加两道拦截器（`ZoteroApi.kt:98-140,150-161`）：

- `ZoteroReadOnlyHeaderInterceptor`：拒绝任何非 `GET` 请求，并附加 `Zotero-API-Version: 3`。
- `ZoteroHostPinInterceptor`：校验 host/port，禁止明文 HTTP，再次拒绝非 `GET`。
- 客户端同时关闭普通重定向与 SSL 重定向（`ZoteroApi.kt:151-152`），并在 `ZoteroOdApplication` 中构建独立的 Zotero OkHttp 客户端（`ZoteroOdApp.kt:201-207`）。

Key 本身不进入日志；`ZoteroApiClientFactory` 会尝试对已安装的日志拦截器调用 `redactHeader`（`ZoteroApi.kt:176-187`）。

### 3.2 同步状态机

入口是 `ZoteroSyncService.syncLibrary(forceFullSync)`（`ZoteroSyncService` 契约在 `domain/Contracts.kt:249` 起）。同步任务由 `sync/SyncController.start` 放进应用级作用域，运行期间启动前台服务（见 §5）。实现为 `ZoteroSyncRepository`：

```text
syncLibrary
  └─ syncLibraryWithResult          (syncMutex 单飞, IO dispatcher)
       └─ performSyncLocked
            1. 读取 sync_state 水位；forceFullSync 或水位为 0 ⇒ 全量
            2. GET /collections      (since = 0 或 lastCollectionVersion)
            3. GET /deleted          (先于 item 批次，取 Last-Modified-Version 作为上限)
            4. GET /items?format=versions
            4b. 全量且变更数达到阈值时，先 best-effort GET /items/top 预取顶层条目（不推进水位）
            5. 按版本升序排序，每 50 个 key 一批 GET 详情
            6. 每批：解析 → 一个 Room 事务写入 → 推进水位 → 报告进度
            7. forceFullSync：重建附件标记与 FTS
            8. 全部成功：写 lastSyncTimestamp
            9. 失败：把原因写回 sync_state.lastError；全量重拉（或它未完成期间的任何一次失败）还在同一行错误里写下「重试会从头开始」，并在错误写成功后记下这次是全量重拉
```

对应代码：

| 阶段 | 位置 |
| :--- | :--- |
| 单飞锁与入口 | `data/zotero/ZoteroSyncRepository.kt:144,316-317` |
| 水位读取与全量判定 | `ZoteroSyncRepository.kt:355-364` |
| 分组拉取 | `ZoteroSyncRepository.kt:417-425`；实现 `:1104` |
| 删除流优先 | `ZoteroSyncRepository.kt:434-447`；实现 `:1291` |
| 变更版本列表 | `ZoteroSyncRepository.kt:490-495`；实现 `:1176` |
| 论文优先预取 | `ZoteroSyncRepository.kt:520-535`；实现 `:1236` |
| 50-key 批次循环 | `ZoteroSyncRepository.kt:538-655`；实现 `:1206` |
| 批次事务写入 | `ZoteroSyncRepository.kt:632-642` |
| 水位推进 | `ZoteroSyncRepository.kt:644`、`:987` |
| 全量重建派生索引 | `ZoteroSyncRepository.kt:662-663` |

为什么 `/deleted` 必须先跑：它的 `Last-Modified-Version` 是后续所有检查点的上限；如果先拉 item 批次再处理删除，水位可能越过尚未应用的墓碑，留下永久孤立的行（代码注释见 `ZoteroSyncRepository.kt:432-435`）。

全量重拉的进度不是检查点：处理低于原水位的批次时检查点仍等于原水位（`ZoteroSyncRepository.kt:355-364,625-655`），所以失败后重试从版本 0 重来。失败原因照常进入 `sync_state.lastError`；全量重拉还把整句失败提示写进同一行（`:761-784`），并在错误写成功后把 `AppPreferences.lastSyncFailureWasFullRefetch` 置真（`:782-784`），让进程重启后「重试」仍知道上一次是全量。全量重拉重试成功、用户点「放弃重拉」（`ZoteroSyncService.abandonPendingFullRefetch`）、换 Key 清库（`:1078`）、备份导入跨账号清库（`ui/MainViewModel.kt:3176-3185`）与「清除全部数据」（`data/prefs/AppPreferences.kt:968-980`）时，这条记录随错误/文库一起清除。

未完成的全量重拉一直挂到重试成功或用户放弃为止。期间的一次普通同步仍是增量：照常从水位读取并推进水位，但不清错误，也不清这条记录；期间任何一次同步失败，都按「重新拉取尚未完成，重试会从头开始」报告，带上这一次失败的原因，不带计数（普通同步的计数说明不了那次重拉），失败提示里的「重试」也就与错误条上的「重试」一致，都是续跑全量。普通同步成功之后，错误文字换成不带原因和计数的一句「重新拉取尚未完成，重试会从头开始」（`data_zotero_sync_full_refetch_unfinished`）：旧句子里的原因属于失败的那一次，而这一次已经成功。

### 3.3 批次事务与水位

每个批次调用 `LibraryDao.persistSyncBatchAndMaintainDerivedState`（`data/db/LibraryDao.kt:1316-1358`），在一个 Room 事务里：

1. `upsertItemsPreservingLocalState` 写入条目并保留本地阅读状态（`LibraryDao.kt:1167-1188`）。
2. 替换该条目的 collection 关联与标签（`LibraryDao.kt:1246`）。
3. `upsertAttachmentsPreservingCache` 写入附件并保留缓存指针；返回因远端文件名/MD5 变化而失效的本地路径（`LibraryDao.kt:1200-1243`）。
4. 写入 notes、annotations。
5. 只对本次触达的 item（以及被触达 note 的父 item）重建 FTS 行。
6. 只刷新相关 item 的 `hasPdfAttachment` / `hasBilingualDualPdf` / `hasCachedPdf` 派生标记。

水位推进策略（`ZoteroSyncRepository.kt:522-531,595-597`）：

```text
checkpoint = max(floor,
                 min(nextUnpersistedVersion - 1,
                     min(LMV(/deleted), LMV(/items))))
```

即水位只会落在"已持久化的最低版本前缀"之内，不会跳过任何未写入的变更。`advanceWatermarks` 再做一次单调合并，绝不后退（`ZoteroSyncRepository.kt:923-942`）。

**解析失败的处理**：坏记录会把检查点压在其版本之下，下一轮重试；同一 key 连续失败达到阈值后被隔离（quarantined），避免一条坏数据永久钉住整个文库（`ZoteroSyncRepository.kt:507-597`）。全量重建时，低于水位地板的坏记录无法通过增量重试补回，会计入 `skippedParseCount` 而不是假装成功（`:572-577`）。

### 3.4 Room 模型

`AppDatabase` 的实体列表见 `data/db/AppDatabase.kt:12-26`：

| 表 | 实体 | 关键内容 |
| :--- | :--- | :--- |
| `collections` | `CollectionEntity` | key、name、parentKey、version、isDeleted |
| `items` | `ItemEntity` | 书目字段、`isRead`、`lastReadAt`、三个 PDF 派生标记 |
| `item_collections` | `ItemCollectionCrossRef` | 多对多关联 |
| `item_tags` | `ItemTagEntity` | 手动/自动标签 |
| `notes` | `NoteEntity` | HTML 正文、纯文本、父条目 |
| `attachments` | `AttachmentEntity` | filename、contentType、`localCachePath`、`remoteETag`、`cachedSizeBytes`、`lastOpenedAt`、`lastReadPage`、`totalPages` |
| `annotations` | `AnnotationEntity` | 类型、摘录、评论、颜色、页码标签、sortIndex |
| `item_fts` | `ItemFtsEntity` | 手工维护的 FTS4 索引；`itemKey` 为 `notindexed` |
| `sync_state` | `SyncStateEntity` | 单行；libraryVersion、lastCollectionVersion、lastSyncTimestamp、lastError |

设计要点：

- **本地列不被远端覆盖**：`upsertItemsPreservingLocalState` 与 `upsertAttachmentsPreservingCache` 显式保留阅读状态和缓存路径（`LibraryDao.kt:1167-1243`）。这是"同步不丢阅读进度"的实现基础。
- **派生数据增量维护**：FTS 与三个附件标记只对批次触达的 key 更新（`LibraryDao.kt:1334-1337`），不再每次同步全量重建。
- **迁移非破坏性**：v1→v2 只加索引；v2→v3 加索引并重建 `item_fts`。`fallbackToDestructiveMigration` 被刻意禁用（`AppDatabase.kt:154-162`）。
- **删除墓碑**：`/deleted` 通过 `applyDeletedKeysAndMaintainDerivedState` 在一个事务里标记删除、刷新派生标记并重建相关 FTS（`LibraryDao.kt:1369-1397`）。

### 3.5 UI 读路径

`MainViewModel` 不直接调用网络，只组合 Room `Flow` 与偏好/服务状态：

```text
LibraryDao.observeAllItemListRows()  ─┐
observeUnreadItemListRows()          ─┤
observeItemListRowsByCollection...() ─┼─► rawFilteredItems ─► applyOrder ─► displayedItems
searchItemListRowsFts/Like()         ─┤        ▲
observeCachedItemListRows()          ─┘        │
                                    navigationFilter + debouncedSearchQuery + sortOrder
```

| 状态 | 位置 |
| :--- | :--- |
| 服务与偏好直通 | `ui/MainViewModel.kt:889-892` |
| `sync_state` 观察 | `ui/MainViewModel.kt:967-982` |
| 侧栏计数 | `ui/MainViewModel.kt:1008-1024` |
| 列表投影与过滤 | `ui/MainViewModel.kt:1108-1158` |
| 选中详情 | `ui/MainViewModel.kt:1309-1344` |
| 当前 PDF 状态 | `ui/MainViewModel.kt:1382-1402` |

列表使用 Room 投影（只取 `ItemListRow` 需要的列，不加载 `abstractNote`/`htmlContent` 全文），并按导航过滤器切换 DAO 查询；搜索同时执行 FTS4 与 `LIKE` 两条查询，再按键合并去重（FTS 结果优先），任一查询失败都降级为空结果而不是崩溃（`MainViewModel.kt:3461-3485`；DAO 查询见 `LibraryDao.kt:433,463`）。当前实现**没有分页库**：查询结果整体进入内存，再交给 Compose `LazyColumn`；对大库的约束由索引和投影控制，而不是 Paging3。

布局按窗口宽度与可用详情宽度分档（`ui/MainScreen.kt` 的 `AdaptiveLayoutPolicy.resolve`）：

- `>= 840dp`（Expanded）：**候选**三栏。侧栏(252) + 列表(348) + 详情三列后详情仍需 ≥400dp（窗口 ≥1002dp）才真正排三栏；否则沿用 839dp 的两栏分栏，侧栏改为抽屉，且只有宽度 ≥1002dp 时才提供内联展开按钮。
- `600–839dp`：抽屉侧栏 + 列表/详情两栏。
- `< 600dp`：单栏，列表与详情通过选中状态切换。

因此 840dp 的 Expanded 首帧不会把详情从 839dp 的 478dp 压到 238dp；代价是 840–1001dp 的折叠屏内屏为两栏 + 抽屉，而不是三栏。

`MainActivity` 声明了 `configChanges`，折叠/展开不会重建 Activity（`AndroidManifest.xml:41-46`），选中项与滚动位置由 Compose 状态保存。

#### 3.5.1 字符串资源与取文案

界面文案集中在 `app/src/main/res/values/strings*.xml`，按区域分文件：`strings.xml`（应用级、通知与平台入口）、`strings_data_onedrive.xml`、`strings_data_zotero.xml`、`strings_viewmodel.xml`、`strings_sidebar.xml`、`strings_settings.xml`、`strings_reader.xml`。`values/` 是中文默认资源，`values-en/` 是逐文件、逐资源名对应的英文资源（同名 `strings*.xml`）；没有 `values-zh/`，也没有应用内语言切换，系统语言是中文或英文时取对应资源，其他语言回退到默认中文。可翻译文案不写进 Kotlin 字面量，资源名带区域前缀，一条源字面量对应一条资源。

Composable 自己显示的文字用 `stringResource(R.string.…)` / `pluralStringResource(R.plurals.…, count, …)`；Composable 要把文案交给非 Composable 的 copy 对象或纯函数时用 `rememberAppStrings()`；`MainViewModel` 通过 `deps.strings` 取，应用入口通过 `AppDependencies.strings` 暴露 `ResourceAppStrings`（`ZoteroOdApp.kt:252`、`domain/Contracts.kt:637`）。`AppStrings` 只有 `get`/`format`/`plural` 三个方法，分别对应 `Resources.getString` 与 `getQuantityString`（`domain/AppStrings.kt:25-37`、`ResourceAppStrings.kt:15-31`）；文案每次调用时解析，跟随系统 locale。新增资源用 `%1$s` 形式的编号占位符，字面百分号写 `%%` 并用 `format`；复数在英文侧必须提供 `one` 与 `other`。

`i18n/ResourceParityTest` 检查中英文件名、资源名、占位符与英文复数形式一致；`i18n/HardcodedUiTextTest` 检查 `app/src/main/java` 里没有写死的中文界面文案（`// not-ui-text: <原因>` 标注不到界面的文字，`// deferred-ui-text: H-<编号> <原因>` 标注按 `docs/decisions.md` 的决定暂时留在代码里的文字）；`i18n/MigratedResourceValuesTest` 冻结每个区域文件的中文取值；`i18n/StringResourceCallSiteTest` 静态核对每个取资源的调用点与资源里的占位符匹配；`i18n/EnglishCopyTest` 在 JVM 上展开英文的 `one`/`other` 与英文日期模式。隐私政策与 `NOTICE` 不参与这套资源，仍是只有中文的法律/许可文本（H-39）；是否提供应用内切换或 Android 13+ 的系统语言入口登记为 H-40。英文资源已存在，但英文排版与系统语言切换行为未在真机验证。

### 3.6 失败、重试与账号切换

- `SyncProgress` 是 `StateFlow`，包含 stage、当前/总数、错误文本与是否全量（`domain/Contracts.kt` 中 `SyncProgress` 定义；UI 消费见 `MainScreen.kt:587-599,647-687`）。
- 网络层对 `429`、`503`、`Retry-After`、`Backoff` 做有界等待；成功后若仍有 `Backoff`，超过阈值会直接报错而不是静默缩短（`ZoteroSyncRepository.kt:1361` 起的 `executeWithRetry`）。
- 失败不会回滚已提交的批次；增量同步的进度是检查点，重启后从已保存水位继续。「重新拉取全部」是例外：它的批次不推进水位，进度不是检查点，重试从版本 0 开始；失败提示直接写明这一点，不再说「进度已保存」（`failureMessage`，`ZoteroSyncRepository.kt:881-914`）。
- 全量重建不会重置水位（`ZoteroSyncRepository.kt:355-364,625-655`）。错误条/侧栏的「重试」按失败操作的模式重放：`MainViewModel.retryFailedSync`（`ui/MainViewModel.kt:2875-2885`）把三个输入交给 `nextSyncRetryMode`（`:3755-3765`），按优先级判断——仓库持久化的“上次失败是全量重拉”为真即全量；否则 ViewModel 记下的请求模式说了算；两者都没有观察过时才看失败进度的 `isFullSync`。前两个内存输入在进程被杀后都不在了，重启后依据的是 `AppPreferences.lastSyncFailureWasFullRefetch`：仓库只在 `lastError` 写成功后写它（`ZoteroSyncRepository.kt:769-784`），全量重拉重试成功（`:680-702`；普通同步成功时若仍有未完成的全量重拉，错误与记录都保留）、用户放弃（`:332-351`）、账号切换（`:1078`）、备份导入跨账号清库（`ui/MainViewModel.kt:3176-3185`）与「清除全部数据」（`data/prefs/AppPreferences.kt:968-980`）时清除。因此重启后点「重试」仍是一次全量重拉。
- 未完成的全量重拉不会自己消失（`docs/decisions.md` H-42）。列表顶栏、空状态与设置页的普通同步仍按增量运行，不会被它卡住，但成功后错误条留着，只把文字换成不带原因的一句；「放弃重拉」（只在列表错误条上出现）才清除提醒，已写入的内容不回退，要完成重建再到设置页点「重新拉取全部」。这个动作只在 `MainViewModel.fullRefetchPending` 为真时交给列表（`ui/MainViewModel.kt:985-1003`）：它由两个各占一半的事实共同决定——`sync_state.lastError` 非空，且 `AppPreferences.lastSyncFailureWasFullRefetch` 为真（`MainViewModel.isFullRefetchPending`）。两者先后落盘（先错误、后记录），所以任一变化时都重新读取（仓库侧的同一判定是 `isFullRefetchPending`，`ZoteroSyncRepository.kt:323-330`；成功路径见 `:680-702`，失败路径见 `:761-784`）；仓库在两者都写完之后才报告「不再运行中」，放弃时重写的是错误那一行。放弃走 `abandonFullRefetch`（`ui/MainViewModel.kt:2887-2915`）：清除全部数据进行中或正在同步时直接返回，否则作为可被清除全部数据中止的写入任务调用仓库，仓库拿到互斥锁后再核对一次是否确有未完成的全量重拉，只有真的清掉了才提示「已放弃未完成的全量重拉」。失败提示条（Snackbar）上的「重试」重放的是它那句话所说的操作：发送失败结果时读取记录，而不是在点击时读取。
- 账号切换：验证到的 Key 属于另一个 Zotero 用户时，`saveVerifiedApiKey` 先返回 `ConfirmationRequired`，界面弹窗说明后果；用户确认后才保存。保存时 `persistKeyInfo` 在一个事务里清空上一个账号的本地文库（连同只存在于本机的已读标记和阅读位置），再通过 `onAccountSwitched` 清空 PDF 缓存（`domain/Contracts.kt:229-247`、`ZoteroSyncRepository.kt:1065-1082`、`ZoteroOdApp.kt:257-264`）。

---

## 4. 流程 B：Graph → PDF 缓存 → PdfRenderer

### 4.1 入口与前置检查

`MainViewModel.openAttachmentInReader`（`ui/MainViewModel.kt:1788-1808,1838-1930`）先判断：

- 是否正在"清除全部数据"（`rejectWhileClearing`）；
- 附件是否已有可读本地文件；
- 没有本地文件且 OneDrive/本地文件夹都未配置时，直接提示"需要先连接 PDF 来源"，不发起网络请求。

通过后，同一附件如果已有打开请求在途（`readerCoordinator.inFlightFor`，`:601`），本次点击就沿用那个请求：普通重复点击什么也不做，带页码的「定位」只经 `OpenLandingPage` 修正落点（`:654`），不会取消下载从 0 字节重来；请求在协程结束时 `finish`（`:1825-1830`），取消后不留下过期的在途记录。没有在途请求才调用 `OneDriveFileService.ensureCachedAttachment`，把结果变成 `PdfDocumentSession`；`openPdfState` 再组合会话、笔记、批注与切换进度（`MainViewModel.kt:1382-1402`）。

### 4.2 三级解析顺序

`OneDriveFileManager.ensureCachedAttachment`（`data/onedrive/OneDriveFileManager.kt:1186-1200`）与预取用的 `ensureCachedForPrefetch`（`:1193-1200`）都走 `resolveCachedAttachment`（`:1208-1343`）：

```text
1. resolveLocalMirrorFile       用户授权的本地副本（普通路径或 SAF tree URI）
2. resolveExistingCachedFile    files/pdf_cache/<KEY>/ 中仍有效的文件
3. downloadFromOneDriveLocked   Microsoft Graph 按需下载
```

- **本地镜像**优先且只读。普通路径按 `<mirrorRoot>/<KEY>/<filename>` 解析；文件名精确匹配失败时，只接受唯一的 NFC/大小写等价候选，多个候选视为歧义并跳过（`OneDriveFileManager.kt:1725` 起的 `resolveLocalMirrorFile`）。镜像已配置但读不到（授权被撤销、目录不存在或不可读）时不会改走 Graph：只用此前已复制到 `pdf_cache` 的副本，没有副本就返回“重新选择文件夹”的可恢复错误；附件菜单里主动点“重新下载”才直接走 OneDrive（`resolveCachedAttachment` 里 `localMirrorFailure` 的分支与 `redownloadAttachment`）。
- **SAF 镜像**通过 `content://` tree URI 读取，校验持久化读权限，并把内容复制到 `pdf_cache/<KEY>/` 后再交给 `PdfRenderer`（`OneDriveFileManager.kt:1809` 起的 `resolveSafMirrorFile`）。复制前先由 `decideMirrorStage`（`:292-300`）判断：没有 Zotero MD5 且现有副本来自 OneDrive（`remoteETag` 非空且非 `saf:`）时保留现有副本、不暂存；其余情况先写到 `.part`，由 `judgeStagedMirrorCopy`（`:329-350`）按 MD5（没有 MD5 时按提供方声明的大小）判定，通过后才替换现有文件，校验不符抛 `LocalMirrorCopyMismatchException`（`:1950-1956`）。
- **已有缓存**必须同时满足：路径存在、是文件、可读、长度 > 0。命中后是否更新 `lastOpenedAt` 取决于入口：阅读器打开传 `recordOpen=true`，集合预取传 `false`（`:1185-1198`），所以预取不会把文件标成读过。
- 三级都不命中才进入 Graph。

集合预取在 `PdfCacheManager.prefetchCollectionWithReport`（`data/onedrive/PdfCacheManager.kt:495-647`）：只配置本地文件夹时传 `localOnly=true`，循环走 `ensureLocalMirrorForPrefetch`（`OneDriveFileManager.kt:1360-1367`），本地缺一篇只记该附件失败并继续处理下一个；其它配置走 `ensureCachedForPrefetch`。整批没有可用文件时才返回失败，并透传本地文件夹的失败类型。预取循环内的提交后淘汰把阅读器当前附件作为 `additionalProtectedAttachmentKeys` 传下去（`PdfCacheManager.kt:530-543`；`OneDriveFileManager.kt:907-930`）。

### 4.3 Graph 解析

`OneDriveGraphClient.resolveDriveItem`（`data/onedrive/OneDriveGraphClient.kt` 的 `resolveDriveItem`）是两段式查找：

1. **精确路径**：`GET /me/drive/root:/<basePath>/<attachmentKey>/<filename>`（URL 构造见同文件的 `buildDirectItemUrl`）。
2. **目录回退**：精确路径返回 404 时，`GET /me/drive/root:/<basePath>/<attachmentKey>:/children`（同文件的 `buildChildrenUrl`），在子项中按名称匹配规则挑候选。

匹配遵循 `docs/attachment-match-contract.md`：精确名 → 唯一的大小写/NFC 等价名 → 其他有名称依据的候选；不再使用"最大文件"兜底。隐藏文件（`.` 开头）被排除。

路径安全：`OneDrivePathEncoder` 校验 attachment key 与远端文件名，拒绝 `..`、路径分隔符、控制字符等；所有本地目标都经 `ensureWithinDirectory` 规范化，确保不逃出 `pdf_cache`。

### 4.4 下载与提交

`downloadFromOneDriveLocked`（`OneDriveFileManager.kt:2374` 起的 `downloadFromOneDriveLocked`）：

```text
getValidAccessToken
  → resolveDriveItem (401 时强制刷新令牌后重试一次)
  → 429/503 时按 Retry-After 等待后重试解析
  → 选中 driveItem
  → 创建 files/pdf_cache/<KEY>/
  → 清理该目录内遗留的 .part
  → 选择最终文件名（sanitize）
  → 下载到 <filename>.<random>.part
  → 原子 move 到最终文件
  → 删除同目录旧文件/兄弟文件
  → 写 attachments.localCachePath / remoteETag / cachedSizeBytes / lastOpenedAt
  → 触发 LRU（保护本附件）
```

传输细节：

- 优先使用 Graph 返回的预签名 `@microsoft.graph.downloadUrl`；该 URL 必须是 HTTPS 公网域名，不能是 IP 字面量、localhost、内网后缀或含内嵌凭据（`OneDriveGraphClient.kt` 的 `isAcceptablePreSignedDownloadUrl`）。
- 预签名 URL 返回 401/403 视为过期，回退到带 Bearer 的 `/me/drive/items/{id}/content`（`OneDriveGraphClient.kt` 的 `downloadToPartFile`；`OneDriveFileManager.kt` 的 `downloadFromOneDriveLocked`）。
- 预签名请求**不发送** `Authorization` 头；Bearer 只用于 Graph 官方端点。
- 下载流按块写入 `.part` 并上报字节进度；可取消、可感知"清除全部数据"。
- 瞬态 I/O 失败与 429/503 做有界整文件重试；每次重试先删 `.part`，不使用 Range 续传（服务器支持未验证）。
- 原子 move 使用 `Files.move(..., ATOMIC_MOVE)`；失败时回退普通 move（`OneDriveFileManager.kt` 的 `atomicMoveFile`）。
- 提交与清除竞争：`beginClear` 会冻结新的下载/复制并取消在途操作；晚到的提交会回滚缓存指针并删除文件（`OneDriveFileManager.kt:598-614` 的 `DownloadQuiescer`、`:1534-1551`、`rollbackCommittedCachePointer`；`PdfCacheManager.kt:384` 起的 `clearAllCache`）。

### 4.5 缓存与 LRU

缓存根目录固定为 `context.filesDir/pdf_cache`（`PdfCacheManager.kt:221-235`），布局为：

```text
files/pdf_cache/
  <attachmentKey>/
    <sanitized filename>
```

`PdfCacheEvictor`（`OneDriveFileManager.kt:794` 起的 `PdfCacheEvictor`）：

- `scanCachedFiles` 递归统计非隐藏、非 `.part` 文件。
- `evictIfNeeded` 从 Room 读取 `localCachePath` 非空的附件，按 `lastOpenedAt ASC` 排序（`LibraryDao.kt:741-748`）。
- 只删除规范化后位于 `pdf_cache` 内的文件；外部路径永远不删。
- 刚下载的附件通过 `protectedAttachmentKey` 跳过本轮清理。

`PdfCacheManager` 还提供：

- `getCacheStats`：磁盘实际字节数 + 文件数 + 当前上限（`:279-287`）。
- `clearAllCache`：先冻结/取消在途下载与预取，再递归删除并清空数据库缓存列（`:374-421`）。
- `prefetchCollection`：按 collection（可含子 collection）顺序预取，遇认证失败立即停止整批（`:470`、`:481`）。
- `removeStaleCachePaths`：同步发现远端附件变化时删除失效缓存（`:423` 起）。

缓存上限的 UI 选项为 500 MB / 1 GB / 2 GB / 5 GB / 不限，默认 2 GB（`ui/settings/SettingsScreen.kt:173-184` 的 `CACHE_LIMIT_OPTIONS`、`data/prefs/AppPreferences.kt:1102`）。

### 4.6 渲染

`PdfViewerScreen`（`ui/pdf/PdfViewerScreen.kt:538-540`）在文件路径、附件 key 或重载令牌变化时调用 `PdfPageRenderer.open`。

`PdfPageRenderer`（`ui/pdf/PdfPageRenderer.kt`）：

- `open`（`:473-552`）在单线程 `ZoteroPdfRenderer` executor 上：
  1. 校验文件存在、可读、长度 > 0、PDF 头有效；
  2. `ParcelFileDescriptor.open(..., MODE_READ_ONLY)`；
  3. 构造 `android.graphics.pdf.PdfRenderer`；
  4. 读取页数，页数为 0 视为损坏；
  5. 同步探测前几页尺寸，其余页后台探测。
- 所有 native 调用（openPage/render/close）都在同一 executor 上串行，避免 `PdfRenderer` 并发限制。
- 页面位图按 `(pageIndex, widthBucketPx, renderTier)` 缓存；`LruCache` 容量约为 VM 最大内存的 1/6，并夹在安全上下限内（`:110` 起的 `bitmapCache`、`:554-560` 的 `computeCacheCapacityKb`）。
- 每页渲染前填入不透明白色，避免透明背景变黑。
- `PdfRenderTier` 按缩放选择渲染倍率（`ui/pdf/PdfReaderLogic.kt:29-43`）；宽度按 32px 分桶（`:78`）；位图尺寸有像素与边长上限（`:75-77`）。
- `prefetchPage` 预热相邻页，预热窗口会参考缓存容量，避免把当前页挤出（`PdfReaderLogic.kt:452` 起的 `planPrefetchWindow`）。
- 打开失败被分类为 missing / empty / password-protected / corrupted，UI 据此提供"重新下载"或"外部打开"（`PdfReaderLogic.kt:620-645`）。

阅读进度：页面变化后由 `MainViewModel.onPdfPageChanged`（`ui/MainViewModel.kt:2229`）节流写入 `attachments.lastReadPage` / `totalPages`（`:2259`），下次全新打开从该页开始。Activity 重建或阅读器内「重新下载」不是全新打开：会话在报告页码时把 `hasLanded` 置真（`:2245`），桥接层据此用会话里最新的 `lastReadPage` 作为落点（`ui/pdf/PdfReaderLogic.kt:731-735`、`ui/pdf/EmbeddedPdfReaderBridge.kt:53-62`）；切换附件时 `hasLanded` 复位（`:2161`）。退出、切换附件或重载时还会先 flush 当前页（`ui/pdf/PdfViewerScreen.kt:757-772`）。缩放在重建后仍回 1x。

---

## 5. 状态、并发与生命周期

| 机制 | 位置 | 说明 |
| :--- | :--- | :--- |
| 进程级服务 | `ZoteroOdApp.kt`（`onCreate`、`clearAllData`、`warmUpCriticalDependencies`） | `by lazy` 单例；冷启动在 IO 线程并行预热 prefs、数据库、服务与 WebView 加固；`onCreate` 触碰应用级 `clearAllData`，补做上次进程未完成的擦除 |
| 同步单飞 | `ZoteroSyncRepository.kt:139,306-311` | `Mutex` 保证同一时刻只有一个同步；重复点击不会并发写库 |
| 同步前台服务 | `sync/SyncController.kt:35-64`；`sync/SyncForegroundService.kt:38-200`；`AndroidManifest.xml:73-77` | 每次同步被 `SyncController.start` 接受时启动一个 `dataSync` 类型的前台服务；它只负责保持进程存活和显示进度通知，自己不访问网络和数据库。同步结束、被取消，或启动后 5 秒内没有进入运行态时停止；Android 15+ 的 dataSync 超时回调会取消同步。没有 WorkManager、AlarmManager 或开机自启 |
| 请求节流 | `ZoteroSyncRepository.kt:161,1261-1295` | `requestGate` 限制请求速率，并处理服务端冷却 |
| 下载单飞 | `OneDriveFileManager.kt:1136-1137,1165` | 每个 attachment key 一把 `Mutex`；同一附件不会并行下载两次 |
| 清除协调 | `OneDriveFileManager.kt:598-614,1534-1551`；`PdfCacheManager.kt:384-431` | 清除开始时拒绝新操作、取消在途操作；晚到的缓存指针会回滚 |
| UI 清除纪元 | `MainViewModel.kt:907` | `clearEpoch` 让晚到的协程结果被识别为过期，避免清除后"复活"数据 |
| 清除全部数据的归属 | `sync/ClearAllDataController.kt`；`ZoteroOdApp.kt`（`clearAllData`） | 「清除全部数据」的擦除在应用级作用域运行，不随发起它的 Activity 或 ViewModel 取消；开始前同步写入“清除未完成”标记（单独的 SharedPreferences 文件，不参与备份），下次启动发现标记就补做一次。顺序固定：停 ViewModel 的写入方 → 停同步 → 等登录回调 → 释放文件夹授权（`sync/SafGrantRelease.kt`）→ 清 PDF 缓存 → 清文库 → 退出 OneDrive → 清凭据；文库没清掉时凭据（含 Zotero 用户 ID）保留，账号切换保护仍在。擦除跑到终点（包括中止、步骤失败、擦除自身抛错）就清除标记；只有协程被取消（进程被杀）才保留到下次启动补做，所以失败或中止的擦除不会自动重试。标记写不进去时拒绝擦除。 |
| 进程死亡 | Room + `sync_state` + prefs | 已提交批次与水位持久化；重启后列表与阅读位置来自数据库，不依赖内存缓存。失败的全量重拉另把“这次是全量”记在 prefs，重启后「重试」仍按全量重跑（§3.6） |
| 配置变化 | `AndroidManifest.xml:41-46` | 折叠/旋转不重建 Activity；Compose `rememberSaveable` 保存阅读器模式与设置页未保存的 Client ID、本地文件夹路径（Zotero Key、粘贴的回调 URL 与备份口令是普通 `remember`，不写入 saved instance state）。深色模式、字体大小或语言变化仍会重建 Activity，阅读器用会话的 `hasLanded` 落到最新页（§7），缩放在重建后回到 1x |

`MainViewModel` 的所有 Room 流都用 `stateIn(..., SharingStarted.WhileSubscribed(5_000), ...)` 共享，列表不在屏上时停止收集，既避免重复查询，也不在后台跟着 Room 的失效通知重算（唯一的 `Eagerly` 是 `listContentLoaded` 这一个布尔值，`:1240-1247`）；异常统一走 `SafeCrashRecorder.recordNonFatal` 并降级为空列表/空状态（列表查询抛出时 `displayedList`/`displayedNoteList` 为空值），而不是让界面崩溃（`MainViewModel.kt:1100-1148`、`:1218-1260`）。

---

## 6. 跨层安全不变量

| 不变量 | 实现 | 证据 |
| :--- | :--- | :--- |
| Zotero 只读 | 只声明 GET；两道拦截器拒绝非 GET；host pin；禁重定向 | `ZoteroApi.kt:25-77,98-140,150-161` |
| Zotero Key 不落明文 | `EncryptedSharedPreferences`；Keystore 异常时纯内存回退 | `AppPreferences.kt:567-594` |
| OneDrive 最小权限 | consumer 租户 + `Files.Read User.Read offline_access`；PKCE S256；state 常量时间比较；10 分钟 TTL；一次性消费；令牌响应的 `scope` 按白名单判定，出现这三项以外的任何一项就不保存、不使用这组令牌（登录提示撤销授权后重新登录，刷新按需重新登录并清除会话；旧版本留下的“检测到写权限范围”会话在管理器创建时与取令牌前被清除） | `Contracts.kt:113-123`；`OneDriveAuthManager.kt` 的 `buildAuthorizeUrl`、`handleAuthCallbackUrl`、`executeTokenRequest`、`evaluateGrantedScopeStatus`、`dropOverbroadStoredGrantLocked`；`PkceHelper.kt:32-78` |
| OneDrive 请求只读 | 经过 OneDrive 客户端的请求只放行 `GET`：应用拦截器与网络拦截器各一道，在联网前拒绝其他方法；令牌端点的 `POST` 走单独的客户端 | `OneDriveGraphClient.kt:90-103` 的 `GraphReadOnlyInterceptor`，装配于同文件 `:627-628` 与 `OneDriveAuthManager.kt:117-118` |
| GitHub 发布接口只读且匿名 | 只声明一个 GET；应用拦截器拒绝非 GET 并去掉 `Authorization` 与 `Cookie`；网络拦截器要求 HTTPS、锁定 `api.github.com`；禁重定向、禁自动重试；发布页地址由仓库名和解析通过的版本号拼出，不采用返回里的链接 | `data/updates/GitHubReleasesApi.kt:53-107`（两道拦截器）、`:109-142`（装配：禁用重定向）；`data/updates/AppUpdateChecker.kt:113-114`（`releasePageUrl`）；清单权限不变（没有 `REQUEST_INSTALL_PACKAGES`），由 `data/updates/AppUpdateContractTest.kt` 读源码钉住 |
| 下载地址不泄令牌 | 预签名 URL 不带 Bearer；跨源重定向剥离 Authorization；拒绝 HTTPS→HTTP | `OneDriveGraphClient.kt` 的 `BearerHostGuardInterceptor`、`isAcceptablePreSignedDownloadUrl` |
| 本地路径不越界 | attachment key/文件名白名单；`ensureWithinDirectory`；只删 `pdf_cache` 内文件 | `OneDriveFileManager.kt` 的 `PdfCacheEvictor`；`OneDrivePathEncoder.ensureWithinDirectory`；`PdfCacheManager.kt` 的 `removeAttachmentCache` |
| 备份/明文流量关闭 | `allowBackup=false`、`fullBackupContent=false`、`dataExtractionRules`；`usesCleartextTraffic=false` | `AndroidManifest.xml:26-28,38`；`res/xml/network_security_config.xml` |
| 外部打开只读 | 非导出 `FileProvider` + `FLAG_GRANT_READ_URI_PERMISSION` | `AndroidManifest.xml:79-87`；`util/ExternalPdfOpener.kt:44,82` |
| 笔记 WebView 零外联 | JS/文件/内容/DOM/网络加载关闭；HTML 清洗；严格 CSP；子资源拦截 | `ui/detail/NoteWebView.kt` |
| 崩溃日志不泄密 | 本地文件、16 KB 上限、写盘前脱敏 | `util/SafeCrashRecorder.kt`；`util/SecretRedactor.kt` |
| 清单权限最小化 | 只声明 `INTERNET`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS` 四个平台权限；没有运行时权限申请；本地文件夹走 SAF 选择器 | `AndroidManifest.xml:5-8`；在 `app/src/main` 下 grep `requestPermission`、`RequestPermission`、`areNotificationsEnabled` 均无命中 |

这些是**代码层不变量**，不等于已经通过安全审计或设备验证。

---

## 7. 已知架构约束

- **无分页**：列表是 Room 查询结果整体进内存。大库依赖索引、投影和 FTS；如果未来数据量继续增长，需要引入 Paging 或窗口化查询。
- **无数据库加密**：Room 依赖应用沙盒与 FBE；root/解锁 Bootloader 的设备可读取本地缓存（`PRIVACY.md` §5.1 与 §12）。这是已披露的边界，不是 bug。
- **同步与 UI 同进程**：同步在 `Dispatchers.IO`，但结果通过进程内 `StateFlow` 分发。同步任务挂在应用级作用域（`SyncController`），运行期间有前台服务保持进程存活，所以不随 Activity 重建或退到后台而取消；但没有 WorkManager 一类的后台任务，进程被杀后不会自动续传（下次由用户触发的同步从水位继续）。
- **本地镜像有两种形态**：普通文件路径的镜像被原地只读打开，不进入 `pdf_cache`，因此不计入缓存、也不被 LRU 删除；SAF tree URI 的镜像会先复制到 `pdf_cache/<KEY>/`，写入缓存元数据并参与 LRU（`OneDriveFileManager.kt:1686-1758` 与 `:1766` 起）。UI 文案与缓存统计必须区分这两种情况，不能笼统说"本地文件夹不占空间"。
- **预取是前台协程**：`prefetchCollection` 随界面生命周期运行，不是系统调度任务。

---

## 8. 测试与验证入口

### 8.1 仓库内测试

`app/src/test/` 是纯 JVM 测试（2026-12-07 实现 H-48 的检查更新之后的完整门禁是 112 个测试类、926 个用例，见 `docs/quality-backlog.md`「门禁记录」；当前数量用 `grep -rho '@Test\b' app/src/test | wc -l` 统计）。`app/src/androidTest/` 下另有 3 个仪器测试类、9 个 `@Test`（`data/db/MigrationInstrumentedTest.kt`、`data/prefs/SecretStoreInstrumentedTest.kt`、`ui/OnboardingSmokeTest.kt`），它们需要设备或模拟器，在仓库里从未执行过；Docker 脚本默认只编译 `:app:assembleDebugAndroidTest`（不执行），CI 也不包含任何 `androidTest` 任务。JVM 测试覆盖大致分为：

| 领域 | 示例测试类 |
| :--- | :--- |
| Zotero 解析与同步 | `data/zotero/ZoteroJsonParserTest.kt`、`ZoteroSyncRepositoryTest.kt` |
| 数据库与迁移 | `data/db/Migration2To3ExecutionTest.kt`、`LibraryDatabaseAndQueryStressTest.kt` |
| OneDrive / Graph / 缓存 | `data/onedrive/OneDriveGraphClientTest.kt`、`OneDriveFileManagerAttachmentMatchTest.kt`、`PdfCacheManagerTest.kt`、`OAuthSessionLifecycleTest.kt` |
| PDF 逻辑 | `ui/pdf/PdfReaderLogicTest.kt` |
| 更新检查 | `data/updates/AppUpdateCheckerTest.kt`、`GitHubClientGuardTest.kt`、`GitHubReleaseParserTest.kt`、`AppUpdateContractTest.kt`；`domain/AppVersionTest.kt`；`ui/settings/UpdateCheckCopyTest.kt` |
| UI 逻辑与安全 | `ui/UiLogicAndSecurityTest.kt`、`ui/sidebar/*Test.kt`、`util/*Test.kt` |

迁移测试使用桌面 SQLite JDBC，而不是 Android SQLite（`app/build.gradle.kts:194-197`）。它验证 SQL 语法与 FTS 回填，但不能替代设备上的 Room 迁移执行。

### 8.2 命令

```bash
# Docker，默认 testDebugUnitTest + assembleDebug
bash docker-build.sh

# 直接 Gradle
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease   # 默认未签名；根目录有 keystore.properties 且四项齐全时才签名
./gradlew :app:connectedDebugAndroidTest   # 仪器测试，需要设备或模拟器；仓库内没有执行记录
```

CI 定义为 `.github/workflows/check.yml:62` 与 `.github/workflows/release.yml:80`。运行记录在 GitHub Actions 上而不在仓库里：仓库历史在 2026-12-06 做公开准备时压缩成了一个提交，压缩之前的提交和它们的 `check.yml` 运行记录（9 次，全部通过）不在仓库里，当前提交的结果以 GitHub Actions 为准；`release.yml` 没有任何运行记录（用 `gh run list --workflow check.yml` / `--workflow release.yml` 复核；另见 `SECURITY.md` 与 `CHANGELOG.md`）。

> **本文没有运行上述任何命令。** 仓库里的测试结论来自两处外部记录，都只对应各自的运行：`check.yml` 在当前提交上的运行（历史压缩之前的运行记录不在仓库里；`check.yml` 不上传测试报告）；以及 `docs/quality-backlog.md`「门禁记录」记下的本地 Docker 门禁（2026-12-04 是 62 个测试类、605 个用例；2026-12-05 两次，先是 63 个测试类、631 个用例，中英双语之后是 73 个测试类、686 个用例；修复与打磨这一轮收尾后是 105 个测试类、868 个用例；同日实现 H-42、H-46、H-47 之后是 106 个测试类、883 个用例；2026-12-07 实现检查更新（H-48）之后是 112 个测试类、926 个用例；每次都是 0 失败、0 错误、1 跳过，`lintRelease` 0 错误，`assembleRelease` 产出未签名 APK）。这两处记录之后的新改动是否仍然通过，必须以针对该提交的实际运行结果为准。

### 8.3 文档不能替代的验证

以下项目只能由真机/模拟器或真实账号确认，本文与仓库内 JVM 测试都不能证明：

- OAuth 浏览器回跳与"粘贴回调"在真实浏览器/厂商 ROM 上的行为；
- Keystore/StrongBox 实际安全级别与降级路径；
- SAF 持久化授权在重启、换机、权限回收后的行为；
- `PdfRenderer` 对真实 PDF（加密、损坏、超大页、双语）的渲染结果；
- 折叠屏展开/折叠的布局与状态保持；
- 无障碍、字体缩放、RTL、输入法遮挡；
- 同步期间退到后台后进程是否存活到同步结束，以及 Android 13+ 上未授予通知权限时前台服务通知的实际呈现（依据官方文档与代码推断，未在真机验证）。

---

## 9. 与发布相关的架构事实

- `release` 构建类型的签名是可选的：根目录存在 `keystore.properties` 且四项齐全时才注册并使用 `signingConfigs.release`，否则 `assembleRelease` 只产出未签名 APK（`app/build.gradle.kts:35-70,86-95,100-102`）。仓库不提供 keystore，CI 上也没有这个文件；通过 `docker-build.sh` 构建时，仓库外的 keystore 在容器里不可见，目前做不出本地签名的 release 包（`docs/releasing.md` §5.3 第 6 条）。
- 没有公共 OneDrive Client ID；用户必须自填 Entra Application ID（`docs/oauth-client-id.md`）。
- 隐私政策文本随 APK 打包在 `app/src/main/assets/privacy_policy.txt`，设置页「隐私政策」卡片的「查看完整隐私说明」按钮可以离线打开它（卡片与按钮在 `ui/settings/SettingsScreen.kt:2355-2374`，读取随包文本在 `:495-503`，全屏对话框从 `:2605` 起）。文本对应 `PRIVACY.md` 文档版本 1.0.2（更新与生效日期 2026-12-07，不是法律意见），当前没有公网网址；最终文本、是否部署公网网址与联系方式仍待维护者确认（`docs/decisions.md` 的 H-03 与 §3.4.1）。
- 设置页「版本与更新」卡片的「检查更新」只读 GitHub 的 `releases/latest`（`data/updates/AppUpdateChecker.kt:78-111`）：草稿和 pre-release 不会被看到，tag 必须是 `v` + `versionName` 才被识别，比较用 `domain/AppVersion.kt:47-61` 的 `parse`。它要等仓库公开、并且有一个正式 Release 之后才有内容可查。应用内不下载、不安装，所以正式签名（H-04）仍是任何一次实际升级的前提。卡片在 `ui/settings/AppUpdateCard.kt:77`，入口在 `ui/settings/SettingsScreen.kt:2448-2473`。
- 许可证文本随 APK 打包在 `app/src/main/assets/licenses/`，设置页「隐私政策」卡片内有「查看开源许可」入口；`release.yml` 构建后逐字节校验这些副本与仓库源一致（`.github/workflows/release.yml:111-115,129-134`）。
- 截图尚未采集；采集计划见 `docs/screenshots/README.md`。
- `applicationId` 已定为 `io.github.lionelsy.zoteroreader`（`docs/decisions.md` D-16）。应用名与商标（H-02）维护者已于 2026-12-06 决定不改名、不申请许可；许可证最终文本（H-01）、正式签名（H-04）仍是维护者待确认项。
