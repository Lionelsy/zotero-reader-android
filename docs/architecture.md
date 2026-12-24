# Zotero Reader 架构与数据流

本文给要读代码、准备提 PR 的贡献者看。Zotero Reader 是一个只读的 Zotero Android 客户端：它从 Zotero Web API 拉取书目、笔记和批注，从本地文件夹或 OneDrive 取 PDF，应用自己的数据只写在本机。文中提到实现时以文件路径、类名和函数名为准，不引用行号；代码变化后，行号会失真，符号名不会。

## 1. 总览：模块与数据流

整个应用只有一个 Gradle 模块 `:app`。单模块不等于单层：`domain/` 放服务契约、跨层模型和 `AppDependencies`（由 `ZoteroOdApplication` 手工装配，没有 Hilt/Koin），`data/*` 放 Zotero/OneDrive/Room/偏好/备份/更新实现，`sync/` 放应用级同步与擦除控制器，`ui/` 是 Compose 和 `MainViewModel`，`util/` 放崩溃记录、脱敏和外部打开。

两条主数据流：

```text
Zotero API ──GET──► ZoteroSyncRepository ──► Room ──Flow──► MainViewModel ──► Compose
普通本地文件夹（只读）────────────────────────────────► PdfPageRenderer ──► 阅读器
SAF 镜像 / Microsoft Graph ──► files/pdf_cache/<附件Key>/ ──► PdfPageRenderer ──► 阅读器
```

两条流只在附件行相交：同步保留 `localCachePath`、`remoteETag`、`cachedSizeBytes`、`lastReadPage` 等本地列；但远端文件名/MD5 变化或附件被删除时，批次事务会清空缓存指针，并把旧路径交给 `onInvalidateCachedFiles` 让缓存失效/删除。打开 PDF 成功后回写缓存元数据和阅读进度。另有第三条很小的只读流：设置页的“检查更新”只匿名读取 GitHub 的 `releases/latest`，结果留在内存，不写库、不写偏好，也不在应用内下载或安装。

`MainActivity` 只有一个，界面是 Compose；布局由 `AdaptiveLayoutPolicy.resolve` 分档：`<600dp` 单栏，`600–839dp` 两栏加抽屉；`840dp` 只是“三栏候选”——840–1001dp 实际仍为两栏加抽屉，只有侧栏处于展开状态且详情宽度仍 ≥400dp（约 1002dp）时才排三栏；侧栏收起时，即使更宽也可能是两栏。列表查询结果整体进入内存，没有 Paging 库；大库靠投影、索引和 FTS 控制开销。

## 2. 同步：Zotero API → 本地数据库 → 界面

### 2.1 只读边界

`ZoteroApi` 只声明 GET：`getCurrentKey`、`getCollections`、`getItemVersions`、`getItemsByKeys`、`getTopItems`、`getDeleted`。`ZoteroApiClientFactory` 在 Retrofit 客户端上装两道防线：

- `ZoteroReadOnlyHeaderInterceptor` 拒绝任何非 GET，并为每个请求加 `Zotero-API-Version: 3`。
- `ZoteroHostPinInterceptor` 在网络层再次拒绝非 GET，校验 host/port，配置为 HTTPS 时拒绝明文。

客户端同时关闭普通重定向与 SSL 重定向；Key 不进入日志，工厂会尝试对已安装的日志拦截器调用 `redactHeader`。这条边界保证应用对 Zotero 永远只读。

### 2.2 一次同步的顺序

入口是 `ZoteroSyncService.syncLibrary(forceFullSync)`，实现为 `ZoteroSyncRepository.syncLibraryWithResult`，由 `syncMutex` 单飞。`SyncController.start` 把任务放进应用级作用域，并启动 `SyncForegroundService` 保持进程；前台服务只负责存活和通知，不访问网络或数据库。

一次同步按固定顺序执行：

1. 读取 `sync_state` 的 `libraryVersion`；`forceFullSync` 或水位为 0 视为全量。先拉 collections，然后在任何条目批次之前拉 `/deleted`——它的 `Last-Modified-Version` 是后续所有检查点的上限，先处理删除再处理条目，避免水位越过尚未应用的墓碑。全量同步的删除事务同样跳过批内 FTS 维护，并留下待重建标记。
2. 拉取 `items?format=versions`，按版本升序排序。只有首次全量同步（水位为 0 且本地没有活跃文献）且变更 key 数达到阈值时，才先 best-effort 拉 `/items/top` 预取顶层条目；这趟不推进水位，但记录它已写入的 key 与版本。主循环里同一版本或更旧版本已被预取消化的条目既不发详情请求也不再写一遍，同时仍保留它们在排序 key 列表中的位置，检查点继续落在最低未持久化版本之下。显式全量重拉和本地已有活跃文献的同步不做这趟预取。
3. 每 50 个 key 一批拉详情；每批解析后在一个 Room 事务里写入条目、关系、标签、笔记、批注和附件派生标记。批次请求或读取遇到响应/记录过大或内存不足时，不再整批失败：仓库在同一顶层 50-key 块的共享重试预算下，按排序 key 区间折半递归拆小（先左半后右半），直到某个子批成功，或待取 key 只剩一个仍失败而跳过，详见 2.9。增量同步在同一事务里只重建本批触达的 FTS 行；全量同步（首次或显式重拉）跳过批内 FTS 维护，在同一事务里给索引留下待重建标记，供末尾一次整库重建。事务成功后推进水位并报告进度。全量同步进行中直到重建完成前，新写入条目的全文/作者搜索暂不完整，重建完成后恢复。
4. 全量同步在末尾整库重建 FTS（`rebuildFtsIndex` 在单个 Room 事务里分页读取活跃条目、分批读取标签与笔记并写入，首句先删空旧索引，待重建标记随删空一并消失）；显式全量还重建全部附件标记。中途被用户取消或失败时，收尾会在不可取消的上下文里为已写入批次补建 FTS；本轮内的整库重建若已经失败，收尾不再重试，而是把已提交的待重建标记留给下一轮。收尾修复若遇到非取消失败（包括内存不足），会记一条固定 tag、固定消息的诊断后吞掉，不掩盖原来的失败或取消；修复自身被取消时按取消路径收尾并继续传播取消，不记诊断。进程被杀留下的待重建标记由下一次同步的最前面先补建（包括空 Key 或长冷却不发网络请求就提前返回的路径），因此离线重试或同步较早失败时已入库的条目仍可搜索，随后这些路径仍按原语义报告各自错误。只有整次运行成功才写 `lastSyncTimestamp` 并清空 `lastError`。

检查点取“已持久化的最低版本前缀”：`max(floor, min(nextUnpersistedVersion - 1, min(LMV(/deleted), LMV(/items))))`。`advanceWatermarks` 再做一次单调合并，水位绝不后退。解析失败的记录会把检查点压在其版本之下，下一轮重试；同一 key 连续失败达到阈值后被隔离，避免一条坏数据永久钉住整个文库。无法确定 key 或版本的记录不以单条计，而是按顶层 50-key 块的合成键在整块完成时结算，达到 3 轮后隔离；未满阈值时只压本轮检查点并计入待重试，详见 2.9。拆批后干净左半的提交会把持久水位推到左半检查点，下一轮 `since` 过滤可能让顶层块首 key 前移、合成键随之改名，新键的失败轮数从 1 重新开始（若块尾 key 因新增或更新持续变化，隔离可能进一步延后）；一次成功运行结束时会清掉本次完成的顶层块之外残留的旧 `__unidentified_` 键，使待重试计数与回放基线在愈合或隔离后正确归零，失败或取消的运行则保留全部计数以便重试。全量重建时，低于水位地板的坏记录无法靠增量重试补回，会计入 `skippedParseCount`，不会假装成功；全量重拉遇到块首版本不高于水位地板的合成键记录时同样立即计入 `skippedParseCount` 并清掉该键此前的待重试计数。

**一个容易误判的行为**：给已有 Zotero Key 补开笔记读取权限后，增量同步不会重新请求未变化的旧笔记，因为 `since` 水位只看变更。设置页的“重新拉取全部”必须先点一次，否则“全部笔记”仍会是空的；这不是同步失败。

### 2.3 失败、重试与全量重拉

- `executeWithRetryAndRead` 在调用阶段处理 429/500/502/503/504 与网络 I/O；`Retry-After`/`Backoff` 优先于本地指数退避。默认最多 6 次重试，重试墙钟预算默认 180 秒，`items_batch` 的顶层 50-key 块共享一份 `ChunkRetryBudget`（从该块第一次失败起算，含读阶段与拆批，见 2.9），其他端点每次调用各自建立预算；服务端提示超过 60 秒时直接失败，不会把等待缩短后再提前请求。成功响应上的 `Backoff` 也会被遵守，过长同样失败。请求之间保持最小间隔，并严格串行。读取响应体阶段抛出的网络 `IOException` 按同一套重试决策处理；取消、响应超过端点上限、单条记录过大、读取时内存不足以及普通解析异常都不重试，关闭响应后直接上抛。
- 失败不会回滚已提交的批次。增量同步的进度是检查点，重启后从已保存水位继续。
- “重新拉取全部”从版本 0 重放 collections、`/deleted` 和条目，但不重置、也不后退已有水位：开始时把已有的 `libraryVersion` 当作检查点公式中的 `floor`，批次仍按 `max(floor, min(下一个未持久化版本 - 1, 本轮上限))` 计算并单调合并，同时受解析失败上限约束。未处理剩余记录的版本都不高于 `floor` 时水位停在 `floor`；下一批版本高于 `floor` 或处理到末尾时检查点继续上升；成功结束时最终水位可以升到本轮 `min(LMV(/deleted), LMV(/items))`。失败不回滚已提交批次推进过的水位，但它的进度不是可续跑的检查点，失败后重试仍从版本 0 重放全量，失败提示会明说这一点。仓库还把“这次失败属于全量重拉”写到偏好里，错误文字写成功后才写这条记录，所以进程重启后错误条上的“重试”仍会重放全量。
- 一次未完成的全量重拉不会自己消失：之后的普通同步成功后，错误文字会换成不带原因和计数的“重新拉取尚未完成”，用户必须在列表错误条上点“放弃重拉”才能清除提醒；已写入的内容不回退。这条记录也会在全量重拉重试成功、换 Zotero 账号、导入另一账号的配置备份清库和“清除全部数据”时清除；普通同步成功则保留。

### 2.4 换账号与界面读路径

Key 的验证与保存拆成两步：`verifyApiKey` 只做网络和解析，不落盘；`saveVerifiedApiKey` 在保存前再次比较当前 Zotero 用户 ID。Key 属于另一个账号时先返回 `ConfirmationRequired`，用户确认后才清空上一个账号的本地文库（连同只存在于本机的已读标记和阅读位置），并通过 `onAccountSwitched` 清空 PDF 缓存。已读状态和阅读位置无法从服务器恢复，所以这一步必须显式确认。

`MainViewModel` 不直接调用网络，只组合 Room `Flow`、偏好和服务状态。列表使用 `ItemListRow` 投影，不加载摘要/笔记全文；搜索的执行与视图范围见 2.5。Room 流用 `stateIn(..., WhileSubscribed(5_000))` 共享，列表不在屏上时停止收集。

### 2.5 搜索

全文索引是 `item_fts`（FTS4），列为 `itemKey`（`notindexed`）、`title`、`creatorsSummary`、`creatorsText`、`publicationTitle`、`abstractNote`、`tagsText`、`notesText`。`creatorsSummary` 仍是列表显示的那行摘要（三位及以上作者时只有第一作者）；`creatorsText` 由 `CreatorNames.buildFtsText` 从 `items.creatorsJson` 生成，覆盖每位作者的 `名 姓`、`姓, 名`、机构名，以及中文姓名的连写形式，重复写法只保留一次。摘要截到 8000 字符，单个条目的笔记文本合计截到 32000 字符。

`item_fts` 使用 FTS4 的默认 `simple` 分词器：`ItemFtsEntity` 的 `@Fts4` 注解和迁移里的建表语句都没有声明 `tokenizer` 或 `tokenize=`。`simple` 把非 ASCII 字符都当作词内字符，连续汉字（包括夹在中间的全角标点）是一个 token，前缀匹配只能命中以查询词开头的 token；`buildFtsMatchQuery` 按非字母数字切词，与 `simple` 处理全角标点的方式不一致。因此中文子串搜索实际由同一次搜索的 `LIKE` 那一半完成。条目 `LIKE` 覆盖 `title`、`creatorsSummary`、`creatorsText`（经 `item_fts.creatorsText` 的非相关子查询）、整段 `abstractNote`、`publicationTitle`、`citationKey`、`doi`、`item_tags.tag` 和未删除笔记的整段 `plainText`，不覆盖 `extra`、`url`、`publisher`、`volume`、`issue`、`pages`、`date` 等字段；笔记搜索没有 FTS，同样是逐词 `LIKE`。这个现状下功能结果正确，但中文词每次要对 `items`、`item_tags`、`notes` 做 `LIKE` 扫描，拿不到 FTS 索引加速，也没有相关度排序或 snippet；目前不换分词器，若以后文库规模需要再评估汉字切分或 `unicode61`，要改表结构和迁移并以实测为依据。`simple` 分词器和 `LIKE` 都不做重音折叠。

条目搜索默认同时执行 FTS4 与 `LIKE` 两条查询，按 key 合并去重：同一 key 两边都命中时保留 FTS 的行，仅 `LIKE` 命中的行补在后面，之后由列表按用户选择的排序在内存中重排。FTS 对整条查询做一次 `MATCH`，tokenizer 本身要求每个词都命中；查询需要超过 32 个 token 时不发 `MATCH`（`buildFtsMatchQuery` 返回空串），整个搜索交给 `LIKE` 回退，避免截断的 `MATCH` 放行只命中前几个词的条目。`LIKE` 回退用 `LibraryQueryHelpers.splitSearchTerms` 按空白拆词（忽略大小写去重，每个词按 200 字符截断），每个词一次 `LIKE`，再用 `intersectByKey` 按键求交集。因此每个词都必须命中同一个条目，但可以落在不同列。去重后超过 32 个词时，条目搜索和笔记搜索都在执行任何查询之前返回空：逐词 `LIKE` 一次也不执行，`MATCH` 也不执行（它按非字母数字分词，token 集合与空白词不同，不能单独放行）；词数按整条查询统计，不会被总长度截断掩盖。`splitSearchTerms` 返回 `SearchTermSplit`，用 `exceedsLimit` 把“没有词”和“词太多”分开，两个搜索都必须先看这个标记。`LIKE` 对作者的匹配落在 `item_fts.creatorsText` 上（`items.key IN (SELECT itemKey FROM item_fts WHERE creatorsText LIKE …)`，写成非相关子查询，每次查询只扫一遍虚拟表），不再匹配 `items.creatorsJson` 原文：原文里的 `firstName`、`lastName` 等键名会让 `name`、`first`、`last` 这类词命中几乎整个文库。取舍是 v4 升级后、`creatorsText` 在后台重建完成之前，第二、第三作者暂时搜不到，第一作者仍能通过 `creatorsSummary` 搜到；这个窗口只出现一次，通常几秒。每条 `LIKE` 都带 `ESCAPE '\'`，`buildLikePattern` 先截断到 200 字符，再给 `\`、`%`、`_` 加转义符，所以逐词 `LIKE` 这一半会把带下划线的 citation key、DOI 和笔记里的 `snake_case` 按字面匹配；同一条搜索还会对全文索引执行一次 `MATCH`，`buildFtsMatchQuery` 把 `_` 和 `%` 当分隔符切开再做前缀匹配，所以搜 `snake_case` 仍可能经 FTS 带出含「snake case」的条目。笔记搜索没有 FTS：同样逐词 `LIKE` 后取交集，匹配 `notes.plainText`、笔记标题和父条目标题，词数上限相同。

命中作者提示只对条目：搜索投影 `ItemSearchListRow` 多带一列 `creatorsJson`。`CreatorNames.matchedHiddenAuthor` 只在条目有三位及以上作者（`creatorsSummary` 只显示第一作者）时，找出姓名包含全部查询词、但摘要没有显示的那位作者，返回其显示名；查询词分散在作者名和其他字段时不会给出提示。列表随后在元数据行追加「命中：姓名」，并允许这一行显示两行。两位及以下作者时摘要已列出全部作者，不显示提示。

搜索范围由 `resolveListSource` 与 `isSearchScopedToView` 决定。全部文献和全部笔记不限定范围；未读、最近阅读、已缓存离线、分组和标签把全库命中与该视图自己的列表求交（`intersectSearchWithView`），只借视图列表判断成员资格，结果仍来自搜索命中并保持去重，`Preordered.NONE` 表示之后的排序选择对交集结果照常生效。视图列表按空查询加载，所以最近阅读只在它自己的范围内匹配。筛选条的「搜整个文库」调用 `searchWholeLibrary`，切到全部文献并保留搜索词，只是一次性动作，不改变之后切换视图的行为。

全部笔记的列表、笔记搜索和侧栏的笔记计数共用 `LibraryDao.NOTE_PARENT_NOT_TRASHED_SQL`：父条目 `isTrashed = 1` 或 `deleted = 1` 时，其子笔记不出现在这些跨条目结果里；独立笔记（`parentItemKey` 为空）和父行缺失的笔记仍然显示。单条目的笔记查询不经过这条条件，父条目恢复后子笔记自然回到列表。

升级重建：`MIGRATION_3_4` 删除并重建 `item_fts`（FTS4 不能原地加列），从现有表回填原有列，`creatorsText` 先留空，其他列的搜索在重建前后都能用。数据库打开后，`ZoteroOdApplication` 在后台调用 `FtsCreatorsIndexUpgrade.runOnce`：没有标记且文库有条目时执行 `rebuildFtsIndex`，成功后写入持久标记；失败不写标记，下次启动重试；空文库直接写标记，首次同步的增量索引会自己填 `creatorsText`。清除全部数据会删掉这个标记。

**有界重建与增量维护。** `FtsRebuildEngine.kt` 的分页辅助与 `LibraryDao` 把整库 FTS 重建实现为分页读取、分批写入，不把全部条目、标签或笔记一次读进内存。`rebuildFtsIndex` 在单个 Room 事务里执行，首句先删空 `item_fts`（空文库也执行，待重建标记随之消失）；随后按 SQLite `BINARY` 排序做 keyset 分页，每页 100 个活跃条目（续页条件 `key > :afterKey`），页内和跨页都要求 key 严格递增；每页再按 25 个父条目分批，每批读 1 次标签（`ORDER BY itemKey, tag`）、按 32 行一页读取笔记（`ORDER BY parentItemKey, rowid`），并用 1 次不超过 25 条的插入写入（插入批次上限 200 条，因父批至多 25 条，每批只调用一次）。条目投影用 `SUBSTR(abstractNote, 1, 8000)`，从不读取笔记的 `htmlContent`；笔记投影取 `SUBSTR(plainText, 1, 32000)` 与真实 `rowid AS rowId`。每条父条目的笔记文本合计截到 32,000 个 Unicode 码点：`BoundedFtsNotesTextBuilder` 按码点累加、不劈开代理对，分隔空格也计入预算，全部父条目达到上限后不再请求下一页。笔记分页逐行校验父条目非空白、属于本批、`rowId > 0`，页内 `(parentItemKey, rowId)` 按 `BINARY` 与数值顺序严格递增；非空页的首行还必须严格前进超过上次请求的光标 `(parentItemKey, rowId)`（页内严格递增，因此首行前进即整页前进，重叠前缀页会被拒绝），否则抛 `IllegalArgumentException("FTS notes page did not advance")`。内容完全相同的笔记因 rowid 不同仍被接受，只有页不前进才报错。增量维护 `rebuildFtsIndexForItems` 先把输入 key 去首尾空白、丢弃空串并保序去重，再按 500 个 key 一块删除旧行、每块按 25 个父条目取活跃条目并按同一套标签、笔记分页与 200 条插入上限重建；`rebuildFtsIndexForNormalizedItems` 则不做 trim、去空或去重，允许重复键（重复删除幂等，活跃行由 SQL `IN` 只匹配一次），供删除事务调用。

**删除路径与待重建标记。** `/deleted` 的键已由解析器规范化为去空白、去空、保序去重的列表，`applyRemoteDeletions` 直接原样传入；`applyDeletedKeysAndMaintainDerivedState` 把 `uniqueItems + noteParentKeys` 拼接后交给规范化重建，不预先去重（同一父条目与笔记同时被删时会出现重复键），`maintainFts` 为真时同一事务完成增量维护，为假（全量同步）且 item 删除非空时只写待重建标记。待重建标记是 `item_fts` 里 `docid = -1` 的标记行，`isFtsRebuildPending` 按该 docid 查询；任何 `DELETE FROM item_fts`（整库重建的首句与清除全部数据）都会把它一并删掉，所以它不会比所要求的重建留得更久。

### 2.6 并发、生命周期与清除

同步任务挂在应用级作用域，由 `syncMutex` 单飞；项目没有 WorkManager、AlarmManager 或开机自启，进程被杀后不会自动续跑，下次由用户触发的同步从已保存水位继续。可选的「回到应用时自动增量同步」默认关闭、阈值固定 6 小时，只在应用回到前台时按纯策略 `AutoSyncPolicy` 决定是否发起一次仅增量同步，失败按 30 分钟起指数退避，不申请网络状态权限。同步与 PDF 下载共用一个 `ForegroundWorkTracker` / 升级后的 `SyncForegroundService` 租约与一条合并通知；通知动作单一取消全部活跃后台工作，应用内队列「取消全部」只取消 PDF。

清库、清缓存、切账号和配置导入先获取 `MaintenanceGate` 独占租约，再按固定锁序停止 writer、PDF 队列与同步；`PdfTransferCoordinator` 负责内存队列、优先级（交互保留 1 路、批量/预取最多 2 路）、同附件去重、显式排队位置、取消/重试与维护代次，队列不持久化也不升 schema。清除开始时 `beginClear`/`DownloadQuiescer` 与按 key 的 `KeyDownloadQuiescer` 拒绝新操作并取消在途下载与 SAF 复制；普通取消/系统超时保留已提交缓存，只有清缓存/清库的 discard 路径才删除或回滚。UI 侧 `clearEpoch` 让晚到的协程结果作废，防止清除后旧结果把数据或阅读器状态写回来。

多篇 PDF 可以同时下载。OneDrive 传输最多 `DEFAULT_MAX_CONCURRENT_DOWNLOADS`（3）路并行，这个上限可以在构造 `OneDriveFileManager` 时注入（测试用）；超出的下载在管理器内部排队等空位，期间保持 `Downloading` 状态并发布一条 `DownloadWaitReason.QUEUED` 等待提示（只有原因，没有倒计时），排队中同样可以随时取消，清库也会把排队中的一并停掉并等待。拿到名额后会确认操作仍在途：名额恰好在取消落地的那一刻释放时，等待者会被直接唤醒并取到名额，这时名额原样归还，不会为一次已经取消的下载去取访问令牌或发请求。每把 `perKeyLocks` 仍保证同一个附件不会重复下载。排队等待只通过不挂起的 `tryAcquire` 取名额，释放名额时唤醒等待者；不把挂起的 `acquire()` 包进超时，是因为放行与超时同时发生时可能丢掉一个名额，上限就会在进程余下的时间里变小。

### 2.7 笔记渲染

笔记从同步写入的 `notes.htmlContent` 到显示有两条路径。详情页的 `EmbeddedNoteCard` 是 Compose 纯文本预览，不是 WebView：它只使用 `NoteSummaryRow.previewText`（`LibraryDao` 对 `notes.plainText` 的 `SUBSTR(..., 1, 500)` 投影，不读取 `htmlContent`）；折叠时显示前 480 字符并压缩空白、最多 3 行，展开时显示去掉首尾空白的纯文本（空白时显示无预览文案）、最多 12 行，再由「全屏」按钮打开完整阅读器。完整 HTML 渲染由 `NoteWebView` 完成：它在关闭 JavaScript、拦截远程子资源的前提下渲染，只用于全屏笔记阅读器 `FullScreenNoteReader`（详情页和「全部笔记」都会打开它）以及 PDF 阅读器的分屏笔记栏（点「展开正文」后）。四条与用户可见行为有关的规则：

- **超大笔记的提示。** `ZoteroJsonParser` 在笔记超过约 1 MB 时先移除内嵌 base64 图片，仍然超限再按 UTF-8 字节截断尾部。两种情况下写进 `htmlContent` 的是语言中立的空段落标记（`NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER` 与 `TRUNCATED_END_MARKER`，形如 `<p data-zoterood-note-notice="..."></p>`），不是句子：标记不含任何一种语言的文字，并能原样通过 `sanitizeNoteHtml`（HTML 注释会被清洗掉）。显示时，编辑正文由 `NoteNoticeLocalisingSink` 在清洗写出过程中流式完成同一套替换：把两种存储标记及各自旧版中文提示按原文识别并换成当前界面语言的文案，不回填数据库；纯文本兜底仍经 `localizeNoteNotices` 后处理。
- **排版失败后的重试。** WebView 初始化失败或渲染进程退出时，`NoteWebView` 改用纯文本视图。纯文本视图按 `noteWebViewRetryPlan` 的结论显示「重试加载排版」：每次点击把代次计数加一、以新键重建 WebView，而不是只重排纯文本；最多 `MAX_NOTE_WEBVIEW_RETRY_ATTEMPTS`（2）次，之后不再显示按钮，避免反复失败的渲染器陷入循环。
- **邮件链接。** 笔记里的链接只在 `request.hasGesture()` 为真时处理，`isSafeNoteExternalNavigationUrl` 只放行 `http://`、`https://` 和通过 `normalizeSafeMailtoUrl` 校验的 `mailto:`，其他 scheme 一律拒绝。`MainViewModel.resolveExternalUrlOpenPlan` 再把地址分为网页、邮件和不支持三类：邮件走 `ExternalPdfOpener.openEmail` 的 `ACTION_SENDTO` 意图，由系统让用户选择邮件应用；`mailto:` 不再被改写成 `https://`，没有可处理的应用时只提示。
- **笔记内嵌图片。** 带 `data-attachment-key` 的附件图片只从本机已有来源读取：`NoteHtmlSanitizer` 对这类 `<img>` 一律丢弃作者写的 `src`，只按清洗后仍然有效的附件 Key 解析；`NoteImageLocalResolver` 按同步入库的附件元数据区分缺失、已删除、非图片与不支持的图片类型，再依次尝试本地镜像和 `files/pdf_cache/` 中已有且通过路径、文件名与 MD5 校验的缓存副本。本地镜像由 `OneDriveFileManager.readMirrorImage` 只读访问：普通目录原地读取，SAF 授权目录流式读取，不复制进 `files/pdf_cache/`；这条路径不请求令牌或 Graph，不下载、同步或上传，也不写入缓存元数据。附件元数据随同步全部入库，无需数据库迁移。图片只接受 PNG、JPEG、GIF 和 WebP，由 `NoteImageFormat` 按 magic bytes 识别并拒绝 SVG；`NoteImageInlineLimits` 限制单张 5 MB 与 1600 万像素，单次渲染合计 20 MB、1600 万像素且最多 32 张。`noteImageFallbackKind` 把单张过大、单张像素过多、合计字节超限与解析张数超限（`IMAGE_TOO_LARGE`、`IMAGE_TOO_MANY_PIXELS`、`TOTAL_BYTES_EXCEEDED`、`TOO_MANY_IMAGES`）映射为「图片超出显示限制」占位，其余缺失、无效、不支持与本地来源不可用等情况映射为「图片不可用」占位，占位保留原有 alt 文本；单张超限只在 `decideInlineNoteImage` 中跳过该图（旧 `attemptInlineNoteImage` 仅保留为无生产调用的兼容包装），后续图片仍继续判断。合计限额按剩余额度逐张判断：`NoteImageLocalResolver.validateBytes` 只拒绝超过 `maxTotalBytes` 剩余额度的图片（刚好等于剩余额度仍可用），且只有 `Available` 才累加 `reservedBytes`，因此合计字节被拒的那张之后更小的图片仍可能按剩余额度解析成功；渲染层 `NoteInlineImageBudget.reserve` 同样允许刚好用完剩余额度，只有放不进剩余字节、像素或张数预算时才返回失败并把预算标记为耗尽，当前及之后的带 key 图片都降级为占位（解析阶段被拒绝的图片不消耗渲染预算）。`resolveNoteInlineImages` 对超过 32 个不同附件 Key 的笔记只取前 32 个解析，其余 Key 没有解析结果，清洗末尾走默认分支落为「图片不可用」占位，而不是超限占位。未带 `data-attachment-key` 的作者内联 `data:image` 仍按既有规则校验（非 SVG、magic bytes、单张限额），并与附件图片共用同一次渲染的预算。解析结果不跨调用保存、不落盘；渲染文档缓存有界，`noteImageRevision` 在缓存清空或淘汰、同步完成、切换账号和界面回到前台时递增，使旧结果失效并重新从本地读取。WebView 仍关闭 JavaScript、禁用文件与内容访问、阻止网络加载并施加 `img-src data:` 的 CSP，内联图片只以 `data:image` 形式进入文档；详情页的 `EmbeddedNoteCard` 仍只显示纯文本预览，内嵌图片只在全屏笔记阅读器和 PDF 分屏正文中显示。这条路径没有新增第三方依赖，NOTICE 不变。

**构建内存与精确容量。** 正文构建不依赖启发式估算：未显式给出有效页面语言时，`buildEditorialNoteHtml` 先对一次不带图片的 `sanitizeNoteHtml` 清洗结果做语言取样；空正文直接写本地化占位文案；非空正文先跑精确计数遍 `measureEditorialBodyChars`，用与写遍相同的 `sanitizeNoteHtmlWithImagesInto`、`NoteNoticeLocalisingSink`、图片限制和回退标志向 `CountingNoteHtmlSink` 写入（只统计字符总数与是否存在非空白字符，不编码 base64），再用 `saturatingAdd` 把前缀、正文与后缀相加并夹在 `16..Int.MAX_VALUE-8`，按精确字符数一次分配 `StringBuilder` 完成唯一的写遍；写遍结果若仍为 Kotlin 空白则换占位文案，最后由 `trimIndentInPlace` 以 O(1) 额外内存原地完成与 `String.trimIndent()` 等价的 CRLF/CR 归一、最小缩进和首尾空行处理。输入长度超过 `MAX_NOTE_HTML_SANITIZE_CHARS`（1,048,576 字符）时，计数遍与写遍都直接落到既有回退文案。包装入口 `sanitizeNoteHtmlWithImages`（`sanitizeNoteHtml` 转调它）的正常路径同样走两遍：先用 `CountingNoteHtmlSink` 精确计数并原样透传 `emitImageFallbacks`，再用 `StringBuilder(exact)` 写出 HTML 并由第二遍返回 metadata，输出与既有实现逐字节一致，空输入与超限回退分支保持不变。带 `data-attachment-key` 的内联图片只经 `appendInlineImageDataUri` 这一个发射点，由 `NoteHtmlSink.writeBase64` 按 12,288 字节一块（对应 16,384 个 base64 字符）分块编码写出，不在内存里构造完整的 data URI 字符串；未带附件 Key 的作者 `data:image` 仍走原有有界字符串路径（受 1 MiB raw 上限与图片限额约束）；`NoteNoticeLocalisingSink` 只保留最长模式长度减 1 的尾巴。WebView 的 CSP、关闭 JavaScript、禁用文件与内容访问、阻止网络加载，以及单张 5 MB、合计 20 MB、1600 万像素、最多 32 张等图片限额全部保持不变；正文缓冲容量只取精确计数结果，不使用启发式估算上界或额外余量。

**渲染 OOM 的两级降级。** `renderNoteDocumentWithFallback` 返回 `NoteDisplayRenderResult`（`Document` 或 `PlainText`，对 `PlainText` 读取 `html` 会直接失败），并用 `NoteRenderDegradation` 标记级别（`NONE`、`IMAGES_DROPPED`、`PLAIN_TEXT`、`PLAIN_TEXT_FAILED`）。这个状态机只捕获 `OutOfMemoryError`，取消与其他错误/异常原样传播，重试和记录降级诊断前都先 `ensureActive()`。有内联图片时，首次 OOM 记固定诊断后用空图片映射重试一次 HTML（成功即 `IMAGES_DROPPED`）；仍 OOM 或本来无图时，记固定诊断并构建纯文本（`PLAIN_TEXT`）；纯文本构建再 OOM 则记固定诊断并返回空文本终态 `PlainText("", 0, failed = true)`（`PLAIN_TEXT_FAILED`）。`NoteRenderSession` 与 `routeNoteRenderResult` 只在 `NONE` 时按原 key 写文档缓存；`IMAGES_DROPPED` 的提交接受但不缓存原 key，随后 `acceptImageFreeSnapshot` 把 `key.copy(imageFingerprint = "")` 作为无图正常文档返回 `Ready`：在缓存预算内写入文档缓存，超预算（估算字节超过缓存上限）时不写入有界缓存，而是由协调器保留唯一的非缓存交接槽（`uncachedHandoff`），同一身份的紧随重组直接复用该 `Ready` 文档而不再触发第三次渲染；交接槽在 identity 变化、`invalidate`/缓存清除、下一次其他 key 的 `begin` 或其他提交时丢弃，不计入缓存大小与字节数。路由结果据此清空已解析图片并递增 `renderEpoch`；陈旧 identity、token、key 或缓存清除代次之后的降级与纯文本结果都返回 `Ignored`。`NoteWebView` 用一组纯函数状态转换承接渲染 OOM：`routeNoteLoadDataOutOfMemory` 在 `loadDataWithBaseURL` 抛 OOM 时记固定诊断、清掉大文档与图片引用并置 `plainTextPending`，由 `buildNotePlainTextForLoadOutOfMemory` 在 `Dispatchers.Default` 上构建纯文本，`routeLoadOutOfMemoryPlainTextBuilt` 只在仍 pending 时发布；`requestPlainTextRetry` 让 OOM 纯文本状态下的重试与初始化失败的重试共用 `MAX_NOTE_WEBVIEW_RETRY_ATTEMPTS`（2）预算并递增 `renderEpoch`；`resolveNotePlainTextBody` 区分 pending（不显示）、显式文本或失败空串（不回退旧逻辑）与 legacy 纯文本。`resolveNoteInlineImages` 与 `resolveNoteInlineImagesForRender` 的外层 try 覆盖解析与分发边界：OOM 时先 `ensureActive()`，经 `notifyImageResolveOutOfMemory`（只吞回调自身的 OOM）记固定诊断后返回 `NoteResolvedInlineImages.EMPTY`；取消与其他错误传播，图片服务抛出的普通 `Exception` 仍降级为空结果且不记 OOM 诊断。上述诊断只写固定短 tag 与固定英文消息，不携带异常原文、正文、标题、路径或 key；记录器自身 OOM 时吞掉，取消与其他 Error 继续传播。

### 2.8 主题模式与阅读器配色

应用主题由 `domain/ThemeMode` 的三档枚举（`SYSTEM`、`LIGHT`、`DARK`）描述，`resolveDarkTheme(systemInDarkTheme)` 把它解析成唯一的深色标志，`fromPersisted` 只接受枚举名称，缺失或无法识别的值回退到 `SYSTEM`。`AppPreferences.themeMode` 把选择以枚举名称写进普通偏好（键 `theme_mode`，不是敏感存储），随 `settingsFlow` 的 `AppSettingsSnapshot.themeMode` 发布；它不进入配置备份，「清除全部数据」只清凭据与用户数据，保留这项偏好。`MainActivity` 只订阅设置快照里的 `themeMode`（经 `map` 与 `distinctUntilChanged` 去掉无关变化），把它传给 `ZoteroStudyTheme`；设置页「阅读与外观」卡片的「主题」行（`SettingsThemeRow`）通过 `MainViewModel.setThemeMode` 写偏好并立即发布新快照，取消对话框不改变选择。

`ZoteroStudyTheme` 是系统明暗查询与用户设置合并的唯一位置：默认参数调用 `themeMode.resolveDarkTheme(isSystemInDarkTheme())` 得到深色标志，再同时驱动 Material `colorScheme`、`ZoteroStudyTheme.extendedColors` 与 `LocalDarkTheme`；屏幕、笔记和系统栏只读取 `LocalDarkTheme`，不直接查询系统配置。`MainActivity` 在主题内调用 `AppSystemBarAppearanceEffect`，按 `LocalDarkTheme` 用 `enableEdgeToEdge` 设置状态栏与导航栏的深浅图标样式（深色主题用 `SystemBarStyle.dark`，浅色主题用 `SystemBarStyle.light`）。`SYSTEM` 跟随系统深色模式：清单没有拦截 `uiMode` 配置变化，系统切换深色模式时 Activity 重建并重新解析；Compose 层的 `LocalConfiguration` 变化也会触发同一解析路径更新。高对比模式（`highContrast`）目前仍是预留的显式参数，设置页不提供开关。

内置 PDF 阅读器与笔记有各自的配色规则。阅读器有四档纸色 `PdfPaperTint`（`ORIGINAL_WHITE`、`WARM_PAPER`、`SOFT_GRAY`、`NIGHT`）；`AppPreferences.pdfPaperTint` 以枚举名保存在普通偏好（键 `pdf_paper_tint`，未选过为 `null`），并另存最近一次非夜间纸色（键 `pdf_last_light_paper_tint`）。生效纸色由纯策略 `PdfReadingComfort.resolvePaperTint(storedTint, legacyNightInvert, appDarkTheme)` 决定：已存纸色优先；未存时旧「夜间护眼反色」开关 `AppPreferences.pdfNightInvert` 为真取 `NIGHT`；否则浅色应用主题默认 `WARM_PAPER`，深色应用主题默认 `NIGHT`。两个写入口保持同一状态：`pdfPaperTint` 的 setter 同步把 `pdfNightInvert` 写为 `tint.isNight` 并记住浅色纸；`pdfNightInvert` 的 setter 打开时写 `NIGHT`，关闭时写记住的浅色纸（没有时为 `WARM_PAPER`）。`PdfViewerScreen` 把生效纸色经 `resolvePdfReaderPalette(tint, appDarkTheme)` 解析为 `PdfReaderPalette`，不跟随高对比；阅读器更多菜单的四档纸色、浮层 `PdfSwitchDownloadOverlay`（`PdfOverlayPalettePolicy.paletteFor`）与设置页「阅读舒适度」卡片（`SettingsScreen` 的 `SettingsReaderComfortPolicy`）共用这一解析，旧开关的选中态由 `SettingsReaderComfortPolicy.nightSwitchChecked` 按生效纸色是否为 `NIGHT` 给出。阅读器顶栏夜间按钮经 `PdfReadingComfort.toggledPaperTint` 在夜间纸色与最近浅色纸之间切换，最近浅色纸来自 `lastLightPaperTintFor` 与快照字段 `pdfLastLightPaperTint`。阅读器可见时 `PdfSystemBarAppearanceEffect` 按 `chromeDark`（夜间纸色或深色应用主题）切换系统栏图标极性，离开阅读器后按 `LocalDarkTheme` 恢复当前应用主题的图标极性。屏幕常亮默认关闭，`PdfKeepScreenOnEffect` 只在阅读器可见时设置视图的 `keepScreenOn`（离开或关闭开关即恢复，不需要权限或 wakelock）；双击智能适宽默认打开，由 `PdfReadingComfort.resolveSmartFitEnabled` 解析，在整页、非双页对开时双击先扫描页面正文边界，能生成计划就放大到 `PdfReadingComfort.SMART_FIT_MAX_SCALE` 以内的去白边适宽，否则按普通双击缩放。三项舒适度偏好（`pdf_paper_tint`、`pdf_keep_screen_on`、`pdf_smart_fit_enabled`）随 `AppSettingsSnapshot` 发布，「清除全部数据」保留，配置备份收录（见第 5 节）。阅读器分屏笔记把 `darkThemeOverride` 设为 `nightInvert`，因此跟随阅读器的夜间护眼反色；全文笔记阅读器不传 override，跟随 `LocalDarkTheme`（`resolveNoteDarkTheme` 中显式 override 优先），笔记文档的渲染键包含深色标志，切换主题会重建文档缓存。应用明暗主题的文字 token 需满足 WCAG AA 4.5:1，轮廓与输入边框需满足非文字对比度 3:1；`ThemeContrastTest`、`NotePaletteTest`、`PdfReaderPaletteTest` 等 JVM 测试固化这些数值与对比度，高对比变体不在基础主题要求内。

### 2.9 Zotero 同步响应上限与流式解析

**响应字节上限。** `ZoteroResponseBounds.kt` 给同步接口定义了 7 档硬上限（实现常量，不是用户设置）：`keys/current` 1 MiB、`collections` 单页 8 MiB、`items?format=versions` 32 MiB、`deleted` 16 MiB、`items` 批次 32 MiB、`items/top` 单页 32 MiB、非 2xx 错误体 1 MiB。`SyncResponseLimits` 在每次抓取开始时快照这些上限与解析预算（含 6,500,000 字符的单元素文本上限、100,000 的单元素节点上限、262,144 字符的小响应快路径阈值）；生产使用默认常量，测试可替换 `responseLimits` 或 `itemsBatchParser` 注入边界。另有 JSON 嵌套深度上限 128、标量根上限 6,500,000 个原始字符（对 items_batch、`items?format=versions` 与 `deleted` 的标量根统一生效，含引号与转义计数）、扁平游标对需要物化的键/值 token 的长度上限 262,144 字符（超过抛固定 `SerializationException("token exceeds limit")`；跳过而不物化的未知字段、嵌套对象/数组、非数组已知字段与未知/嵌套值时不受该上限约束，仅受响应字节上限约束）、超长笔记捕获字节目标 1,000,064 和 64 KiB 的读取块。

**有界读取。** `readBoundedText`（用于 key info 与 collections）先检查取消，再看声明的 `Content-Length`，超过上限时一个字节都不读就抛 `ResponseTooLargeException`；否则按 `min(剩余额度 + 1, 64 KiB)` 分块读取，每次底层读后检查取消，缓冲最多到上限 + 1 字节，字节数恰等于上限仍接受、再多 1 字节即失败，EOF 后再检查一次取消。`readBoundedChars`（用于 versions、items_batch、top、deleted）同样先做取消与声明长度预检，再经 `BoundedResponseInputStream` 与 `InputStreamReader` 单遍解码：`BoundedResponseInputStream` 的单字节 `read()` 与批量读共用一个计数器，每次读取前与读到数据后都 `checkActive()`（取消优先于同时发生的超限；上游返回 EOF 的那次读不单独检查，`readBoundedChars` 由调用方返回后的挂起点观察取消，`readBoundedText` 另有 EOF 终检），累计超过上限即抛 `ResponseTooLargeException`。两种读取都按响应字符集解码并镜像 OkHttp 4.12 `ResponseBody.string()` 的 BOM 消费行为（按该版本 `UNICODE_BOMS` 的实际字节与顺序匹配并消费开头 BOM：UTF-8、UTF-16BE、UTF-16LE 及该版本常量 `0000ffff`/`ffff0000` 所对应的 UTF-32 分支；标准 UTF-32BE BOM 不匹配而回退到 Content-Type 字符集，标准 UTF-32LE BOM 先被 UTF-16LE 前缀匹配，与旧 `ResponseBody.string()` 的既有退化保持一致）。`ResponseTooLargeException` 是 `RuntimeException` 而非 `IOException`，所以尺寸超限不会被当成可重试的网络错误；异常里的端点只取固定标识，消息不回显 URL、key 或响应内容。`closeResponseQuietly` 依次关闭 error body、success body 与 raw response，`CancellationException` 原样重抛，其他 `Exception` 忽略，`Error` 传播。

**流式端点与错误体。** `ZoteroApi` 的 6 个 GET 端点全部标注 `@Streaming`（`getCurrentKey`、`getCollections`、`getItemVersions`、`getItemsByKeys`、`getTopItems`、`getDeleted`），调用返回时不会把成功响应体整段读入内存。客户端在 `ZoteroReadOnlyHeaderInterceptor` 之后注册 `ZoteroErrorBodyLimitInterceptor`：成功响应与 `body == null` 的响应原样放行（真实 OkHttp 304 携带非 null 的空 body，会与成功响应一样通过，不读取任何字节，头部与空读取语义不变）；非 2xx 若声明的 `Content-Length` 超过 1 MiB，不读取原 body，直接关闭并以空 body 重建响应，状态码和全部响应头（含 `Backoff`、`Retry-After`、`Last-Modified-Version`）保留；其余非 2xx 响应包一层 `ForwardingSource`，送满上限字节后返回 EOF（覆盖 chunked、未知长度和少报长度）。`fetchKeyInfo` 与 `fetchAllCollections` 使用上述有界读取（`collections` 单页 8 MiB 仍在解析前整段读入并整树 `parseToJsonElement`，无节点预算）；`fetchItemVersions`、`fetchItemsBatch`、`fetchTopItems`、`fetchDeleted` 使用有界读取加流式解析，304 与 null body 的既有语义不变；`/items/top` 预取仍是 best-effort，取消重抛，其他 `Throwable` 记一条非致命后继续主循环。

**items 批次的流式扫描。** `parseItemsBatchStreaming` / `parseItemsBatchStreamingWithStats` 先读取最多 `threshold + 1` 个字符（默认阈值 262,144）：若读到 EOF 且未超过阈值，就把整段交给旧整树 `parseItemsBatch` 并把统计值填 0；否则用 `ReplayCharSource` 把已读前缀与剩余 reader 拼回，交给 `ZoteroItemsBatchScanner`。扫描器先看根：顶层数组逐元素扫描，单个对象作为一条记录，标量根最多 6,500,000 字符并只交旧 JSON 解析器校验、不产出记录。每个元素按严格 JSON 扫描，拒绝尾逗号、尾随垃圾和超过 128 层的嵌套；元素原文累计超过 `maxElementTextChars` 即抛 `RecordTooLargeException`，节点数超过 `maxElementNodes` 即抛其子类 `ElementNodeLimitException`，两种异常都只报告上限与 `limit + 1`，不回显真实大小；节点数在每个元素开始时清零，按 JSON 值计数（对象成员键和值各计 1，数组元素逐个计，字符串值计 1，超长笔记的内容不展开计数）。`data.note` 字符串逐字符解码并按 UTF-8 字节累计；一旦解码字节超过 1,000,000（`MAX_STORED_NOTE_HTML_UTF8_BYTES`），扫描器把该元素里已累计的 `note` 原文替换为 `""`，把已解码的部分交给 `StreamingBase64Stripper`，后续字符边解码边送入剥离器与 `NoteStreamCapture`。剥离器是搜索、头部、负载、已确认负载四状态的流式状态机，与既有 `stripInlineBase64DataUris` 行为等价，只剥除合格的内联 base64 data URI，待定缓冲有界且不随负载长度增长。`NoteStreamCapture` 只为纯文本扫描和标题提取保留有界前缀（达到 500,000 字符扫描上限且约 1 MB 字节目标后停止追加），在 `finish()` 中复用 `plainTextOfNoteHtml`、`extractNoteTitle`、`utf8ByteLength` 与 `truncateToUtf8Bytes` 产出 `StreamedNoteContent(htmlContent, plainText, title)`：发生剥离时加超限图片通知，并按前缀与总剥离字节判断是否溢出 1,000,000 字节存储预算，溢出时截断到预算内并追加截断通知。`parseNote` 收到流式结果时直接采用这三个字段；非流式路径语义不变。

**versions 与 deleted 的扁平流式解析。** `parseItemVersionsStreaming` 与 `parseDeletedStreaming` 先读最多 `threshold + 1` 个字符（默认阈值 262,144；负阈值被 `require` 拒绝，0 强制流式）：读到 EOF 且未超阈值时委托旧整树解析器，否则用 `ReplayCharSource` 拼回后交给 `FlatJsonCursor` 扁平解析，不建 `JsonElement` 树也不复制整段输入。versions 逐键解码顶层对象：key 去首尾空白、忽略空串，`LinkedHashMap` 按首个映射到该规范化键的原始键首次出现顺序建键；取值与旧整树解析逐项一致，包括重复原始键与 trim 后碰撞键的交错：旧实现按原始键首次出现顺序遍历、每个原始键最后值生效并写入 `result[key.trim()]`，因此每个规范化键最终取“首次出现最晚的原始键的最后值”；规范原始键走零额外分配的快速路径，只有出现与 trim 结果不同的原始键时才建碰撞状态，嵌套深度把根对象计为第 1 层。值按旧规则用 `JsonPrimitive.longOrNull`、再 `trim().toLongOrNull()`、最后回退 0 转成 `Long`，对象或数组值为 0；空输入与非对象根返回空表，畸形和尾垃圾抛异常。deleted 只识别 `collections`、`items`、`searches`、`tags` 四个精确字段名：字符串元素 trim、去空并以 `LinkedHashSet` 保序去重，非 `null` 标量按去空白字面值收入集合，嵌套对象/数组跳过（根对象计为第 1 层、其字段值与 `items` 等数组元素继续按层计数）；重复字段 last-wins，非数组的已知字段视为空数组，未知字段跳过；空输入与非对象根返回空响应，畸形抛异常。非对象、非数组的标量根（字符串、数字、`true`/`false`/`null`）经 `skipRootValue` 只校验并计数、不物化，原始字符（含引号与转义）超过 6,500,000 即抛固定 `"scalar root exceeds limit"`（数组根与嵌套对象/数组同样逐 token 校验，不建 `JsonElement` 树也不复制整段输入或跳过的大字符串）；需要进入结果或在键位读取的 token（versions 原始键与字符串值、deleted 未知外的字段键与已知数组中的字符串/标量元素）仍会物化并受 262,144 字符上限约束，超过即抛固定 `"token exceeds limit"`（正常响应远小于该值；病理超长 token 改为永久解析失败而不是分配整串）。

**记录级异常传播与读取重试。** `ZoteroJsonParser` 的 10 个记录解析点（key info、collections 页、creators 与 tags 的线上解码器，以及 `BatchAccumulator` 里的 envelope、meta、attachment、note、annotation、library item）统一经 `runCatchingRecord`：普通 `Throwable` 返回 null，由各调用点按既有语义忽略该条目或记为解析失败；`OutOfMemoryError`、`CancellationException`、`ResponseTooLargeException`、`RecordTooLargeException`（含节点超限子类）原样上抛。批次解析抽出顶层 `ZoteroItemRecordSeams` 的 5 个缝（envelope、可返回 null 的 meta、attachment、annotation、library item）与 `BatchAccumulator`，整树快路径与流式路径都用同一组缝。`executeWithRetryAndRead` 读取响应体时按取消、`ZoteroSyncException`、`ResponseTooLargeException`、`RecordTooLargeException`、`OutOfMemoryError`、`IOException`、其他 `Throwable` 的顺序捕获：取消、`ZoteroSyncException`、尺寸超限、记录过大、读取 OOM 和解析异常都先关闭响应再上抛，其中三处尺寸/内存 catch 还会 `ensureActive()` 并调用 `retryBudget.noteFailure()`；只有 `IOException` 关闭响应后进入与调用阶段相同的重试决策（同样调用 `noteFailure()`）。每轮请求前先等请求槽位；成功响应到达时若本 chunk 重试过，先清掉重试浮层，再处理成功响应上的 `Backoff`（过长直接失败）。

**批次拆分与单条跳过。** `synchronizeRange` 只捕获 `ResponseTooLargeException`、`RecordTooLargeException` 和 `OutOfMemoryError`，取消原样重抛，其他异常不拆批；捕获后把原因归为内存或尺寸、清掉失败引用、`ensureActive()` 并调用 `topChunk.retryBudget.noteFailure()`。待取 key 多于 1 个时，对同一顶层块同一原因至多记一条拆分诊断，按 `mid = start + (end - start) / 2` 先左半后右半递归；待取 key 只剩 1 个仍失败时走 `commitSkippedSingleInRange`：再次 `ensureActive()`、记该原因的固定诊断、把列表版本与跳过版本并入已见最大版本、把失败 key 计入 `skippedParseCount`（本轮只记一次）并清掉本段失败计数、只经 `advanceWatermarks` 推进水位（需要时写 `sync_state`），不写条目数据、不执行 FTS 或待重建标记维护。`fetchItemsBatch` 使用所属顶层 50-key 块的 `ChunkRetryBudget`，所有递归子区间与调用/读取阶段的重试共用这份次数与墙钟；读取阶段三处尺寸/内存 catch 与拆批入口都会调用 `noteFailure()` 记首次失败，其他端点每次逻辑请求各自使用独立预算。拆分诊断与单条跳过诊断都只写固定 tag 与固定消息，不携带 key、正文或异常原文。只有 `items_batch` 主循环拆批；持久化与提交阶段的 OOM、非批次端点以及 `/items/top` 预取不拆。

**合成键与水位。** 顶层 50-key 块在整块完成时（子段 `end == topChunk.end`）用合成键 `__unidentified_${firstKey}_${lastKey}` 结算本批无法识别 key 或版本的记录：计数为 0 时清掉该键的旧计数；计数大于 0 且块首版本不高于水位地板时直接计入 `skippedParseCount` 并清掉该键的旧计数；否则对同一合成键把连续失败轮数加一，达到 3 轮则隔离并计入 `skippedParseCount`，未满则计入 `pendingParse` 并把失败上限压到块首版本 - 1。中间子段（`end != topChunk.end`）若已见到无法识别记录且块首版本高于水位地板，只把本段本地检查点夹到块首版本 - 1，不改全局计数与上限。每个段的检查点再与 `parseFailureCap` 取最小，`advanceWatermarks` 始终做单调最大合并，因此拆分可能让持久水位高于不拆：左半干净提交可把持久水位推进到 `sortedKeys[mid].value - 1`，右半完成时若出现未达阈值的无法识别记录，本地检查点与最终上报的 `toVersion` 至多压到 `topFirstVersion - 1`；提交成功时也以 `maxOf(persistedBeforeFinalCommit, finalLibraryVersion)` 写水位，绝不回退。下一轮 `since` 取持久水位，仍会重新请求右半全部 key（右半版本都不低于 `sortedKeys[mid].value`）以及随右半响应返回的待重试记录；若旧块首因此被过滤，顶层块首 key 会前移、合成键改名，新键的失败轮数从 1 重计（静态 key 集合下从第 4 轮起才隔离，右侧继续拆批时更久，块尾 key 因新增或更新持续变化时还会进一步延后）。最终 `upsertSyncState` 成功后，收尾会从 `parseFailureCounts` 删除所有以 `__unidentified_` 开头、但不属于本次已完成顶层块的键；失败或取消的运行不做这一步陈旧键清理，使未完成块的旧键计数与回放基线不被误清（已到达 completion 的当前键计数仍按既有规则在 finally 保存）。拆分模式下的残余是服务器额外返回、不在本次请求 key 集合内且版本不高于左半已提交检查点的 malformed 记录，拆批后不会重取；其余同版本兄弟记录仍受正常检查点保护。

**删除、回调与外层诊断。** `applyRemoteDeletions` 把已由 `/deleted` 解析器规范化好的 `deletedData.items` 直接交给 `applyDeletedKeysAndMaintainDerivedState`，仓库与 DAO 都不再做 filter 或 distinct（`uniqueItems` 原样保留，删除幂等，允许重复）；增量时同一事务按 `uniqueItems + noteParentKeys` 拼接（不预先去重）维护 FTS，全量时该事务仅在 item 删除非空时写待重建标记。缓存失效回调 `onInvalidateCachedFiles` 在 3 处经 `notifyInvalidatedCachedFiles` 调用：`/deleted` 的失效路径、`commitFetchedRange` 的 `invalidatedPaths` 和 `fetchTopItems` 的 `invalidatedPaths`；回调抛取消时原样重抛，普通 `Exception` 吞掉，`OutOfMemoryError` 与其他 `Error` 传播。整次运行失败写外层诊断时用 `outerSyncDiagnosticTag`：`ResponseTooLargeException` 与 `RecordTooLargeException` 各给一个固定 tag 以防代码压缩改名，其余异常按固定前缀加异常类简单名生成；用户可见文案仍经既有脱敏。

## 3. PDF：本地文件夹或 OneDrive → 缓存 → 渲染

### 3.1 解析顺序

`OneDriveFileManager.resolveCachedAttachment` 固定按三步解析，前一步命中就不发网络请求：`resolveLocalMirrorFile`（只读本地副本，普通路径或 SAF tree URI）→ `resolveExistingCachedFile`（`files/pdf_cache/<附件Key>/` 中通过名称与 MD5 核对的副本）→ `downloadFromOneDriveLocked`（Graph 按需下载）。

本地文件夹与 OneDrive 同时配置时，本地匹配被拒绝（如 `LocalMirrorMatchException` 的 `WRONG_NAME_ONLY` 及实际候选）只记录原因，仍继续尝试已校验的 `pdf_cache` 副本和 OneDrive：OneDrive 成功就使用下载的文件；OneDrive 失败（取消与预取预算跳过除外）时返回该 `LocalMirrorMatchException`，异常与 `DownloadState.Failed` 文案使用本地匹配原因和候选文件名，OneDrive 的失败作为 suppressed 保留用于诊断，不被通用 OneDrive 错误覆盖。

普通目录镜像按 `<mirrorRoot>/<附件Key>/<filename>` 找精确名；找不到时只接受唯一的 NFC/大小写等价候选（R1/R2），多候选视为歧义并跳过镜像。它原地只读打开，不复制进 `pdf_cache`，所以不计入缓存统计，也不被 LRU 删除；预取和普通打开都不会在用户目录里创建、改名或删除文件。SAF 镜像则复制进 `pdf_cache`、写缓存元数据、计入缓存统计并参与 LRU，因此界面文案必须区分两种镜像，不能笼统说“本地文件夹不占空间”。

SAF 镜像必须持有 tree URI 的持久读权限。它和 Graph 目录回退共用 `AttachmentNameMatcher` 选唯一候选，选中后复制到应用私有的 `pdf_cache/<附件Key>/` 再交给渲染器；复制先写 `.part`。有 Zotero MD5 时由 MD5 决定是否替换；没有 MD5 且现有副本来自 OneDrive（`remoteETag` 非空且非 `saf:`）时直接保留现有副本、不暂存，以保护用户“重新下载”修好的文件；没有现有副本时，提供方声明的大小不符也仍会接受。所有写操作都只发生在 `pdf_cache`。

校验不一致的副本不会保留为 `pdf_cache` 的缓存副本：SAF 复制先写 `pdf_cache/<附件Key>/<文件名>.<随机>.part`，MD5 不一致时删除该 `.part` 并抛 `LocalMirrorCopyMismatchException`。阅读器的主打开入口（`resolveAttachmentFile` 的两条路径：配置了 OneDrive 时的 `ensureCachedAttachmentForReader`、只配置本地文件夹时的 `ensureLocalMirrorAttachment`）把该异常交给 `MainViewModel`，由它弹对话框；已有通过校验的 `pdf_cache` 副本时缓存先返回，也不会弹。OneDrive 与本地文件夹同时配置时，阅读器内切换 PDF 和用外部阅读器打开走 `ensureCachedAttachment`，不弹这个对话框，仍按原来的顺序使用已校验的缓存或从 OneDrive 下载；只配置本地文件夹时没有回退，这两个入口保持原来的文件夹错误提示。“仍打开”调用 `openUnverifiedLocalCopy`，把同一份 SAF 文档复制到 `cacheDir/unverified_local_copies/<附件Key>/` 再交给阅读器：这份临时副本不写附件表的缓存路径和 ETag、不计入缓存统计、不参与 LRU、不进“已缓存离线”，普通打开路径从不读它，所以下次打开会重新校验；清空缓存和“清除全部数据”会一并删除它。“改从 OneDrive 重新下载”只在有 OneDrive 来源时出现，走与“重新下载”相同的来源选择（OneDrive 优先，OneDrive 失败且非取消、本地文件夹可读时回退本地镜像）；下载成功后直接发布目标 PDF 的阅读器会话，沿用这次打开的目标页码、跟随下载返回的文件路径并刷新已读与缓存状态，不再只弹“已重新读取”提示；失败仍显示“重新读取失败”提示，取消对话框不开始下载，取消下载（包括文件已提交后才取消的窄窗口）不打开 PDF，已提交的副本按原语义保留给下次打开复用。预取不弹这个对话框：配置了 OneDrive 时（`ensureCachedForPrefetch`）把不一致当成“没有可用的镜像文件”，继续沿用缓存或 Graph 的旧回退；只配置本地文件夹时（`ensureLocalMirrorForPrefetch`）记为失败。可直接读取的普通目录镜像本来就不做 MD5 比较，所以不会出现这个对话框。

本地来源不可用时，镜像根目录不存在、不是目录或不可读、权限被撤销，都会返回带类型的可恢复错误，不会改走 OneDrive；只配置本地文件夹时，附件缺失或为空也一样。权限失效时先只用已复制到 `pdf_cache` 的副本；没有副本就提示重新选择文件夹，而不是改从 Graph 下载。附件菜单里主动点“重新下载”才直接走 OneDrive。

### 3.2 下载、缓存与“已离线”

下载的查找顺序是先走精确路径、再走目录回退（见“附件匹配”一节）；实际网络调用先取 token，再解析 driveItem。解析遇 401 刷新令牌后重试一次，429/503 则按 `Retry-After` 重试一次。随后清理同 key 目录的遗留 `.part`，用 `driveItem.name` 生成落盘名，流式写入 `<name>.<random>.part`，原子 move 到最终文件，再清理同 key 的旧兄弟文件并回写 `localCachePath` / `remoteETag` / `cachedSizeBytes` / `lastOpenedAt`，最后触发 LRU（保护当前附件）。

传输优先使用 Graph 返回的预签名 `@microsoft.graph.downloadUrl`；该 URL 必须是 HTTPS 公网域名，不能是 IP 字面量、localhost、内网后缀或含内嵌凭据。预签名请求不带 Bearer；过期时回退到带 Bearer 的 `/me/drive/items/{id}/content`。下载按块写 `.part`，可取消，可感知“清除全部数据”；瞬态 I/O 失败整文件重试，每次重试先删 `.part`，不使用 Range 续传。

缓存根目录固定为 `filesDir/pdf_cache`，布局是 `pdf_cache/<附件Key>/<sanitized filename>`；另有 `pdf_cache/external_preview/<sanitized filename>`，存放“用其他应用打开”时对位于 `files/pdf_cache/` 之外的本地镜像文件制作的只读预览副本（`ExternalPdfOpener.prepareShareableFile` 写入，因为 `file_paths.xml` 只暴露 `files/pdf_cache/`），每次暂存会清理该目录中更早的副本。这个目录不是隐藏目录，会计入 `PdfCacheEvictor.scanCachedFiles` 与缓存统计，超限时作为没有附件元数据的孤儿文件优先淘汰；清空缓存和“清除全部数据”会随 `pdf_cache` 一并删除它。`PdfCacheEvictor` 按 `lastOpenedAt` 从旧到新淘汰，从未打开过的预取文件排在最前；当前阅读的附件通过 `protectedAttachmentKeys` 跳过本轮清理，因此一轮淘汰可能暂时高于上限，但不会删掉正在看的 PDF。默认上限 2 GB，设置页可选 500 MB / 1 GB / 2 GB / 5 GB / 不限。

一次淘汰不删除任何“有操作在途”的附件 key 目录里的文件，已跟踪的副本和尚无缓存指针的新文件都算在内。多路下载并行时，某一路刚把文件原子落盘、还没写缓存指针，这次扫描就会把它当成孤儿；另一路下载提交时触发的淘汰不能把它删掉。这些字节仍计入总量，所以同一轮会转而清理其他文件，一轮下来可能暂时高于上限。在途的 key 不是一次性快照：读已跟踪的行时问一次，磁盘扫描之后再问一次，每次删除前再问一次，因为一轮淘汰可能等锁很久，期间会有新的下载登记。真要删除时还会把缓存行再读一遍：在这轮读行与扫描之间刚提交完的下载已经不在“在途”集合里，只有它的行能为它的文件作保；这样的文件这一轮不动，下一轮起按已跟踪处理。管理器提交后的那次淘汰和 `PdfCacheManager` 的淘汰（设置页改上限、预取收尾）都通过 `activeOperationKeys()` 取到在途的 key。

缓存扫描不认 `.part`，所以进程在下载或 SAF 复制途中被结束时，残留的 `.part` 既不计入统计也不受上限约束。`OneDriveFileManager` 实现 `OrphanPartSweeper`：`ZoteroOdApplication` 在启动时、`PdfCacheManager.getCacheStats` 在测量缓存前调用 `sweepOrphanPartFiles`，删除 `pdf_cache` 下超过 `ORPHAN_PART_MIN_AGE_MS`（10 分钟）且所属附件没有在途操作的 `.part` 文件；`pdf_cache` 以外的目录不动。

单篇、翻译版批量与分组预取都通过应用级 `PdfTransferCoordinator` 入队，队列只存内存；`PdfCacheManager.prefetchTranslationBatch` 同时在 `activePrefetches` 登记批次协程，清缓存时能看见并取消。翻译版批量由独立 `TranslationPdfSelector` 按手动配对 > `BabelDOC_translated` 标签 > 严格文件名标记选择，默认仅译版、单栏优先；计划与确认卡共享 `CacheBudgetEstimator` 的预算口径，确认卡策略胶囊约 1 秒 debounce 重算且不自动开始。旧 `BilingualPdfDetector`/`isBilingualDual` 语义保持不变。只配置本地文件夹时走 `ensureLocalMirrorForPrefetch`，缺失文件计为跳过/失败而不耗预算，单篇失败只记录并继续，整批没有任何可用文件才返回失败。

**下载的生命周期与“打开哪一篇”是两件事。** 界面侧由 `PdfFileTaskCoordinator` 为每个附件保留至多一个取文件任务（解析、下载、提交缓存），任务的寿命只取决于文件何时到手；“打开哪一篇”是单独的意图，即 `ReaderRequestCoordinator` 的当前请求。打开另一篇 PDF、关闭阅读器、在阅读器里切换附件都只移动意图，不取消任何下载；只有用户点卡片或浮层上的「取消下载」才会停掉对应附件的任务，其余正在下载的 PDF 不受影响。文件到手时任务按当时的意图交付：意图仍指向这一篇就打开它，或提交阅读器内的切换；否则只刷新缓存统计与「已离线」状态，不抢屏，也不弹提示。已被取代的下载失败时同样安静：失败只反映在该附件自己的卡片上（`DownloadState.Failed`；本地副本校验不一致这种原本会弹对话框的失败，由 `DetachedDownloadFailurePublisher` 补发到卡片上），不弹对话框；而且只在该附件没有操作在途、状态也不是下载中或已缓存时才写上去，迟到的失败盖不住更新的状态。每个任务都按阅读器打开的方式取文件：本地副本与 Zotero 的校验和不一致时，这个不一致作为结果返回；阅读器内切换从不问这个问题，拿到它时改为直接取 OneDrive 的副本。因此同一路下载无论由卡片打开还是阅读器内切换发起，含义都一样，两类意图都可以接管它而不必重来。再次点击仍在下载的 PDF（包括批注的「定位」）不会重启下载，而是把意图重新绑回这路在途下载，落点以这一次点击为准；落点在阅读器会话写入前才读取，「定位」在打开途中到达也生效。在阅读器里切换到一篇此前已在后台下载的 PDF 时直接沿用那次下载。被明确取消或替换的任务，以及熬过一次清库的任务，结果直接丢弃：不打开、不提示、不刷新，也不把失败写到卡片上；清库之前留下、仍卡在阻塞读取里的任务不会被下一次打开沿用。切换的结果是取消时（例如清缓存），浮层随之消失。换账号、导入配置备份与「清除全部数据」会取消全部在途任务：「清除全部数据」先经 `ClearAllWriters` 逐个取消并等待每个任务结束；另外两条路径取消任务协程，再由 `PdfCacheManager.clearAllCache` 经 `DownloadQuiescer` 等待全部操作退出后才清缓存。下载提交之后、发布 `Cached` 之前如果文件已经不可读（例如被外部清理工具删掉），这次提交写入的缓存指针会被回滚，不留指向缺失文件的行。

“已缓存离线”只认一个事实：路径存在、是普通文件、可读、长度大于 0，并且位于本附件的 `pdf_cache/<附件Key>/` 内、文件名与期望名有名称依据。`.part`、隐藏文件、其他附件的 key 目录、名称不符的旧文件都不算。界面上的离线标记和阅读器的缓存命中共用同一套 `inspectCachedCandidate` 检查，所以徽标与打开行为不会互相矛盾；缓存扫描/淘汰路径会发现数据库里的陈旧指针并清掉缓存列，而不是继续显示“已离线”。

### 3.3 渲染

`PdfViewerScreen` 在文件路径、附件 key 或重载令牌变化时调用 `PdfPageRenderer.open`。打开在单线程 `ZoteroPdfRenderer` executor 上串行执行：校验文件存在、可读、长度大于 0、PDF 头有效，`ParcelFileDescriptor` 只读打开，构造 `android.graphics.pdf.PdfRenderer`，页数为 0 视为损坏。打开失败分为 missing / empty / password-protected / corrupted，UI 据此提供“重新下载”或“外部打开”。

所有 native 调用（openPage/render/close）都在同一个 executor 上串行。页面位图按 `(pageIndex, widthBucketPx, renderTier)` 缓存，`LruCache` 容量约为 VM 最大内存的 1/6，并夹在 16–128 MiB 的安全上下限内；宽度按 32px 分桶，位图有边长与像素上限。`prefetchPage` 预热相邻页，预热窗口会参考缓存容量，避免把当前页挤出。

页面落定后，`MainViewModel.onPdfPageChanged` 写入 `attachments.lastReadPage` / `totalPages`，下次全新打开从该页开始；Activity 重建或阅读器内“重新下载”不是全新打开，会话会报告最新的落点。退出、切换附件或重载时会先 flush 当前页。

列表顶部的「继续阅读」记录由 `MainViewModel` 维护：`ContinueReadingSession`（条目键、附件键、标题、页码、总页数、`ContinueReadingEdition`、时间戳）与 `StoredContinueReadingDismissal` 由 `ContinueReadingSessionCodec` 编解码，以 JSON 存在普通偏好 `continue_reading_session` / `continue_reading_dismissal`（`AppPreferences.readContinueReadingSession`、`writeContinueReadingSession`、`readContinueReadingDismissal`、`writeContinueReadingDismissal`、`clearContinueReading`），不写数据库、不进 `AppSettingsSnapshot`、不进配置备份，写入也不调用 `emitSnapshot()`。`publishOpenedPdfSession`、`onPdfPageChanged` 和 `commitSwitchedPdfSession` 在打开、翻页和切换附件时调用 `rememberContinueReading` 更新记录；`resolveContinueReadingEdition` 按双语标记或 `TranslationPdfSelector.classifyFilename` 的格式给出 `SINGLE_COLUMN`、`BILINGUAL_DUAL` 或 `ORIGINAL`。`MainScreen` 用 `ContinueReadingPolicy.isVisible` 决定是否把记录交给 `ItemListPane` 在条目列表顶部渲染 `ContinueReadingCard`（笔记视图、空态和多选模式不显示）；`dismissContinueReading` 收起当前记录，同一篇文献再次阅读产生更晚的记录或改读其他文献时重新出现；`openContinueReading` 重新选中条目并打开记录的附件与页码，条目或附件已不存在时清除记录，没有可用 PDF 来源时只选中条目详情并保留记录；`observeContinueReadingValidity` 在条目被删除、移入回收站或所记附件不再存在时清除记录。清除全部数据、切换 Zotero 账号和导入另一个账号的配置备份（`resetLibraryPointersForClearAll`、`resetSelectionAndReaderSession`、`clearAllSecrets`）都会清掉它。

`MainActivity` 声明 `configChanges`，折叠/旋转不重建 Activity；深色模式、字体大小或语言变化仍会重建，阅读器靠 `hasLanded` 落到最新页、缩放回 1x。应用语言在 Android 13 及以上由 `LocaleManager.applicationLocales` 保存：`AppLanguageApi33` 只在 SDK ≥ 33 时加载，清单里的 `android:localeConfig` 指向 `res/xml/locales_config.xml`，声明 zh-CN 与 en，系统设置的应用信息页因此也会出现「应用语言」；Android 12 及以下没有这个 API，设置行只显示说明并保持禁用。语言不在 `configChanges` 里，所以切换后 Activity 会重建并按新的应用语言重新解析文案。Zotero Key、粘贴的回调 URL 和备份口令是普通 `remember`，不会进 Activity 的 saved instance state；Client ID 与 base path 等非敏感草稿才用 `rememberSaveable`。

## 4. 附件匹配与缓存复用

附件匹配回答的是“给定一个 Zotero 附件，哪个文件才算它”。规则集中在 `AttachmentNameMatcher`，Graph `/children`、SAF 目录和旧缓存复用共用同一套名称关系；不同入口的选择策略不完全一样。

### 4.1 候选资格与三级名称关系

候选进入选择器前必须同时满足：不是文件夹；名称非空且不以 `.` 开头；大小大于 0；同一数据源内非空 id 不重复。PDF 附件的候选还必须是 PDF（后缀 `.pdf` 或 MIME `application/pdf`）。空文件名、零字节文件、隐藏文件和文件夹都不参与自动选择。

名称关系按最高命中取一级：

- **R1 精确匹配**：`NFC(期望名) == NFC(候选名)`，大小写敏感，不 trim 候选名。
- **R2 规范化后唯一**：两侧都做 `NFC(trim(name)).lowercase(Locale.ROOT)` 后相等，但不满足 R1；典型是大小写或首尾空白差异。
- **R3 同后缀且词干等价**：两侧后缀都非空、忽略大小写相等，两个词干规范化后相等，但不满足 R1/R2；典型是词干首尾空白的差异。
- **R4 同后缀且词干包含**：只表示“相似”，不是身份证明。自动选择必须拒绝 R4；为避免 `a.pdf` 命中 `Paper.pdf`，较短词干还要求至少 2 个 Unicode 码点。
- **NONE**：其他一切情况。

规范化只做 NFC、去首尾空白、大小写折叠；不去重音、不折叠空白、不剥扩展名、不替换标点。R3 要求词干相等，不是包含；`Paper.pdf` 对 `Paper_v2.pdf`、`Paper_补充材料.pdf` 都是 R4。选择器不会按文件大小、修改时间、响应顺序或“唯一的相似文件”兜底。

### 4.2 精确路径、目录回退与失败

`OneDriveGraphClient.resolveDriveItem` 是两段式查找：

1. 精确路径 `GET /me/drive/root:/<basePath>/<附件Key>/<filename>`。返回 200 且响应是文件即命中，**终局**。
2. 只有精确路径返回 404 才查 `<附件Key>:/children`，在子项中按 `AttachmentNameMatcher.selectUnique` 选唯一候选。

精确路径返回 200 但响应是 folder 是 `FOLDER_NOT_FILE` 终局失败，不得进入目录回退；401 刷新 token 后重试一次，其他状态码或解析失败直接失败，都不降级为“猜一个文件”。`filename` 为空时跳过精确路径，仍会请求目录，但选择器返回 `EMPTY_FILENAME`，不会按后缀选一个。

自动选择只在 R1、R2、R3 各自“恰好一个”候选时返回文件；同一级出现多个候选立即 `AMBIGUOUS`，不会退到下一级。R4 和 NONE 都返回 `WRONG_NAME_ONLY`，并带上实际候选文件名（最多展示 3 个）。失败原因能区分 `EMPTY_FILENAME`（附件无文件名）、`FOLDER_NOT_FILE`（精确路径是文件夹）、`FOLDER_MISSING`（目录回退 404）、`NO_CANDIDATES`（无合格文件）、`NON_PDF_ONLY`（PDF 附件无 PDF 候选）、`WRONG_NAME_ONLY`（无 R1/R2/R3 唯一命中）和 `AMBIGUOUS`（可选择级别多候选）。

匹配失败时不得下载、不得创建 `.part`、不得写 `localCachePath`/`remoteETag`/`cachedSizeBytes`、不得把 `hasCachedPdf` 置真，也不得把失败缓存成“已离线”；下次打开必须重新走完整匹配。详情页的附件卡显示期望文件名；`WRONG_NAME_ONLY` 的失败消息才带实际候选名（最多展示 3 个），其他原因不会带候选列表。恢复入口按失败类型分流：本地文件夹问题回到文件夹选择器，认证问题才去设置；匹配失败可改名后在 Zotero/OneDrive 修正并重新下载。“手动指定某个远端候选”目前没有持久化模型（`AttachmentEntity` 没有对应字段），属于待做能力。

普通目录镜像比 Graph/SAF 更严格：精确名失败后只接受唯一的 R1/R2，多候选直接跳过镜像；SAF 和 Graph 目录共用 R1–R3 的选择器。

### 4.3 旧缓存复用

`resolveExistingCachedFile` 在发网络请求前判断 `pdf_cache/<附件Key>/` 是否已有属于当前期望文件的副本，顺序是“先文件名、后 MD5”：

- 期望文件名为空时直接不复用；没有名称依据时，任何缓存都可能是旧版本 fallback 留下的任意文件。
- 候选来自数据库记录路径、附件记录路径、确定性默认路径；每个候选先规范化到 `pdf_cache` 内，再要求位于本附件的 `<附件Key>/` 目录内。
- 名称核对用 `isCacheNameCompatible` 和 `AttachmentNameMatcher.rankForCache`，接受 R1/R2/R3/R4；R4 只为兼容旧版本已经下载的 `Paper_v2.pdf` 一类文件，不会放宽新下载的选择。`<KEY>.pdf` 这种 key 回退名不算名称依据。
- 名称通过后才核对 Zotero 提供的 MD5；没有有效 MD5 时跳过这一项，但错名文件仍不得复用。

名称不符时只定向失效那一个文件：删除它、清该附件的缓存列、刷新父条目的离线标记；同目录其他仍匹配的文件、`lastReadPage` 和 `totalPages` 都保留，绝不递归删除整个附件目录。候选在 `pdf_cache` 内、但不在本附件 key 目录时只清缓存列，不删除文件；候选本身不在 `pdf_cache` 内（以及不可读、隐藏或 `.part`）时直接跳过。

MD5 不符时不删除文件。这份副本作为“可能过期的副本”留在原处，连同它的缓存列，本地文件夹没有失效时先尝试从 OneDrive 下载：下载成功就用新文件原子替换；下载失败（离线、未登录、令牌失效、服务器错误）就打开旧副本，并产生一条 `OPENED_POSSIBLY_STALE_COPY` 提示（离线预取只把它记为缓存，不算打开，也不产生提示）；本地文件夹本身已失效时直接提示失败，既不尝试从 OneDrive 下载，也不打开旧副本；用户取消下载时不打开；取消发生在替换旧副本之前时旧副本仍保留，取消发生在替换旧副本之后时刚下载的新文件会被保留下来供下次打开直接复用，只有清空缓存或清除全部数据发起的取消才会删除它；替换后的缓存记录写入失败时仍删除刚下载的新文件，旧副本也已被替换或删除，不再保留。下载提交前先核对字节数（Graph 给出的 `size` 已知时必须相等，不等按瞬态失败整份重试）；再在 `.part` 上算 MD5，与 Zotero 记录不一致时仍然提交，打开时按原样使用（离线预取只把它记为缓存，不打开文件），同时把 `odmm:<Zotero 的 MD5>:<文件的 MD5>` 写进 `remoteETag`，并产生一条 `MD5_MISMATCH_ACCEPTED` 提示。这条记录只在 Zotero 的 MD5 没变、文件算出的 MD5 仍是记录里的那个值时有效，有效期间打开和预取都不再作废、不再重新下载，也不再重复提示；任一项变了，就按上一段重新尝试下载。`odmm:` 和 `saf:` 一样不是 Graph eTag，但它仍表示这份文件来自 OneDrive。提示由 `OneDriveFileManager.cacheNotices` 提供，每条是包含 id、附件键与类型（kind）的语言无关记录，界面按当前语言渲染文案，入队后调用 `consumeNotice`；待取提示按附件键与类型（kind）去重，同一附件同一类型在消费前只保留一条，且消费前不会丢弃。预取不算打开，不产生 `OPENED_POSSIBLY_STALE_COPY`。

精确路径命中时，本地落盘名使用 OneDrive 返回的 `driveItem.name`，可能与 Zotero 文件名只有大小写差异。下次复用按 R2 接受这种差异，不得因为“名称必须逐字相等”判为错件。缓存复用命中后，如果数据库记录的路径与命中的文件不同，会把实际的 `localCachePath` 补写回附件行并刷新离线标记。

**边界**：附件匹配器只保证自身不重置 `lastReadPage` / `totalPages`。Zotero 同步检测到文件名变化时会把这两列归零，这是同步层的既有语义；跨改名保留阅读进度需要单独改同步层，不在匹配器内。

### 4.4 多 PDF 与双语配对

同一文献有多份 PDF 时，详情页和阅读器不会默认打开第一份。详情页在候选数 ≥2 时打开显式列表；阅读器更多菜单也逐行列出。每行使用真实的 `attachment.filename`（为空时用可识别占位），并标记当前、下载中、下载失败或上次阅读页，**不得用 Zotero 标题冒充文件名**。「下载中」的行与详情页的附件卡仍然可以点击：点击只把打开意图移到这路在途下载，不会重启它。两份或多份 PDF 的文件名在忽略首尾空白与大小写后相同（或仅大小写不同）时，在真实文件名前加短附件 key 前缀区分（取 key 末尾最多 4 个字符，碰撞时加长，如 `1234 · Paper.pdf`），让单行省略时区分信息仍在行首可见；前缀只用于区分、不替代真实文件名，唯一文件名和空文件名占位保持原样，详情页附件卡与两处列表共用同一映射，列表按文件名与附件 key 稳定排序。§4.2 的匹配失败候选提示与“不提供手动路径映射或手动候选选择”的边界保持不变。

“原版 / 双语”快捷切换的配对来源有两条：用户手动指定优先，其后才是文件名自动判断。`resolveBilingualPair`（PDF 列表）与 `resolveBilingualTargets`（当前附件的切换）都按这个顺序取值。自动规则仍是排除文件名像补充材料的 PDF 后，恰好一份双语 PDF 加恰好一份普通 PDF；自动判断下补充材料不会被选为任何一方，也不占普通 PDF 的名额；两份普通 PDF、多个双语副本或缺少一方时不出现开关，不猜配对。这里的“双语 PDF”由 `BilingualPdfDetector.isBilingualDual` 统一判定：文件名包含 `BilingualPdfDetector.DUAL_FILENAME_MARKER`（`_zh-CN_dual`，大小写不敏感的任意位置子串，`Paper_zh-CN_dual (1).pdf`、`Paper_zh-CN_dual_v2.pdf` 这类副本或版本后缀都算），或带 `BabelDOC_translated` 标签（忽略大小写）；同步解析 `ZoteroJsonParser` 与阅读器 `PdfReaderLogic` 共用这一判定和同一个常量，没有第二套文件名标记。手动配对存在 `bilingual_pairs` 表：主键是文献键，`originalAttachmentKey` 与 `bilingualAttachmentKey` 各存一个附件键，可以只填一边。它只在两边都指向该文献下现存、未删除的 PDF 且不是同一份文件时生效，生效后优先于自动规则，文件名不再参与判断，改名不会破坏配对。只填一边、附件被删除或键不再对得上时视为无效，回到自动规则；解析过程不改写这一行，下一次设置配对时才会丢弃已不存在的附件键再写回。详情页的附件菜单负责设置与清除，详情页和阅读器的 PDF 列表用同一个 `resolveBilingualPair` 标出「原版」「双语译文」。

无论配对来自手动还是自动，阅读器的切换都要求当前附件是配对的一方；打开第三份 PDF 时不显示这对切换，但详情页与阅读器的 PDF 列表仍会标出配对的两侧。页码迁移只对 `isProvenBilingualPairSwitch` 为真的两侧（即生效配对的两侧）执行；不是这两侧的文件使用目标附件自己的 `lastReadPage`——自动判断时补充材料、扫描件或其他版次都在这类文件里，而手动配对把它们设为一方后，它们就是配对的两侧，页码照常迁移。

笔记详情默认只渲染前 6 条，其余通过“展开其余 N 条笔记”出现（例如 75 条笔记只渲染 6 条，展开其余 69 条），“全部展开”才把全部条目放进列表。PDF 分屏只显示笔记摘要 chip，切换 chip 不加载正文；只有点“展开正文”时，`PdfSplitNoteBodyController` 才读取并缓存一条正文。这个按需加载契约是几十条笔记的论文不卡顿的前提。

## 5. 存储

Room 数据库 `zotero_od.db` 当前 schema 版本 4，十张表：`collections`、`items`、`item_collections`、`item_tags` 存书目、分组、关系和标签；`notes` 存笔记 HTML 与纯文本；`annotations` 存批注、摘录、评论和页码标签；`attachments` 存文件名、Content-Type、MD5、`localCachePath`、`remoteETag`、`cachedSizeBytes`、`lastOpenedAt`、`lastReadPage`、`totalPages` 和双语标记；`item_fts` 是手工维护的 FTS4 索引（列为标题、作者摘要、全部作者姓名、出版物、摘要、标签和笔记文本，`itemKey` 声明为 `notindexed`，见 2.5）；`bilingual_pairs` 存用户手动指定的双语配对（文献键、原版附件键、译文附件键，两侧都可为空）；`sync_state` 是单行，保存文库水位、collection 水位、上次同步时间和 `lastError`。

FTS 和三个附件派生标记（`hasPdfAttachment`、`hasBilingualDualPdf`、`hasCachedPdf`）随同步批次维护附件标记；增量同步只对批次触达的 item 增量维护 FTS，首次全量同步和显式全量重拉（包括 `/deleted` 删除事务与 `/items/top` 预取）在批内跳过 FTS 维护并在末尾重建一次（显式重拉同时重建全部附件标记），中断收尾由待重建标记兜底补建，下一次同步（含空 Key/长冷却早退路径）会完成待重建的索引；整库重建在单个 Room 事务里分页进行，首句删空旧索引，本轮内重建若已失败，收尾不再重试而是留待下一轮，收尾修复的非取消失败记固定诊断后吞掉、不掩盖原失败或取消。全量重建完成前新写入条目的搜索暂不完整，v4 升级后的那一次重建也走同一分页与分批路径；分页细节见 2.5，拆批与同轮修复见 2.9。迁移是非破坏性的：`AppDatabase` 显式注册 `MIGRATION_1_2`、`MIGRATION_2_3`、`MIGRATION_3_4`，`fallbackToDestructiveMigration` 被刻意禁用；不要用“删库重建”换 schema。`MIGRATION_3_4` 重建的是派生索引 `item_fts`，不丢用户状态。

本地库**不做应用层加密**：没有 SQLCipher 一类的依赖，依赖 Android 应用沙盒与系统文件级加密；连接打开时执行 `PRAGMA secure_delete = ON`，减少删除后的页残留，但不等于给数据库加密。Zotero Key、OneDrive 令牌和账号资料不在数据库里，而在 Android Keystore AES-256-GCM 加密凭据容器 `noBackupFilesDir/zotero_reader_secure_secrets_v2.bin` 中（见 5.1）；旧版 `EncryptedSharedPreferences` 容器只在升级后用于只读迁移。设置快照里的凭据摘要按密钥版本号缓存，非敏感偏好写入只用普通偏好和这份摘要构建新快照，不再解密凭据容器；只有密钥发生变更或运行时降级到内存存储时才重新读取凭据。配置备份是另一条路径：PBKDF2-HMAC-SHA256 + AES-256-GCM 的加密容器，格式版本 2；默认含 Zotero 凭据、OneDrive Client ID/刷新令牌与账号资料、云端路径和阅读偏好（缓存上限、自动标签、夜间护眼反色，以及纸色、屏幕常亮、双击智能适宽）；导出时勾选「包含本地阅读进度」还会带上条目 key 与已读标记/最后阅读时间、附件 key 与页码/总页数、折叠与固定分组 key（只有标识符、数字和布尔值），不含文库、笔记、批注或 PDF。纸色、屏幕常亮和双击智能适宽是追加的可空字段，不改格式版本：`ConfigBackupManager.capture` 在用户没选过纸色且旧开关只是默认值时把 `pdfNightInvert` 留空；`ConfigBackupManager.apply` 里备份的纸色优先于旧 `pdfNightInvert`，只有旧字段时经 `AppPreferences.restoreLegacyNightInvert` 迁移（开→`NIGHT`，关→本机记住的浅色纸，没有时清除已选纸色），备份缺少这些字段时本机对应偏好保持原值。版本 1 的旧备份仍可导入，未勾选时写出的仍是版本 2、不带 `progress` 段。配置备份的导入还受凭据存储状态约束：入口闸门 `ConfigImportGate` 在解密前先检查安全存储当前能否把凭据写入磁盘，不能时统一拒绝（含只含阅读偏好的备份）；写入层 `ConfigBackupManager.apply` 在写任何字段前（CP0 与严格旧值快照）、Zotero Key 写入后且写用户名/只读标记/用户 ID 前（CP-Z1）、写完用户名/只读标记/用户 ID 后（CP-Z2）、写 OneDrive Client ID/路径前（CP-O1）、逐个写入 OneDrive 凭据后（CP-O2）与报告成功前（CP-Final）再检查。中途发现不可持久化时按每个键的实际写入状态回滚本次写入：尚未落盘的停靠写入直接丢弃，已落盘的恢复为导入前的旧值，已降级到只用内存时清除本次写入的凭据（包括内存中可能残留的旧值）并把账号身份恢复为导入前的值，使本地文库、水位与账号身份保持一致，之后保存另一个账号的 Key 仍会按账号切换确认并清库；若降级发生在回滚的恢复写触发快照重放时，恢复身份后会再次清空已触碰凭据并把已还原的旧 scope 改回 `UNVERIFIED`。若回滚仍留下停靠写入（恢复写本身未能落盘），写入层会记录待销毁新容器的标记并暂时阻止再次导入；若本进程内后续重放把所有停靠写入成功写回且它们都是恢复旧快照值的写入，则该标记被撤销并恢复可导入；若停靠写入无法丢弃（可能仍带着前向新值）或标记撤销写不进去，则标记保留并继续阻止再次导入，下次启动在打开任何容器前先销毁该新容器，避免本次写入的新凭据在重启后静默生效；且不报告为已恢复。若待销毁标记本身的耐久写入失败（返回失败或抛异常），当前进程内仍保持阻止再次导入并记录脱敏诊断（`config_backup_rollback_wipe_record`），但磁盘没有该标记，重启后不保证自动销毁容器，也不保证旧会话不被恢复（与启动待删除记录写入失败同类）；若进程在标记耐久写入完成前结束（包括被强停），进程内阻塞与诊断都来不及留下，磁盘也可能没有该标记，重启后同样不保证自动销毁容器或旧会话不被恢复；两种情况都需在安全存储恢复后重新导入或清除全部数据。只带 Client ID/路径的已签出备份依据写入前取得的严格快照判断是否存在活动 OneDrive 登录，不读取实时 getter，避免瞬时读失败把活动会话误判为已签出。导入在写入恢复的 OneDrive 登录前会先签出旧的 OneDrive 会话，写入失败回滚时旧 OneDrive 登录不会恢复，需要重新登录；若签出本身的删除未能落盘并停靠（或签出在停靠后被取消），导入在 CP-S1b（或被取消的签出路径）记录同一个待销毁新容器标记（仅当停靠的是访问/刷新令牌或账号资料这类会话凭据；仅停靠登录尝试时间或 PKCE 等记账键不记录）：标记耐久写入成功时，本进程内停靠删除成功重放后标记撤销，若进程在重放前结束则下次启动先销毁容器，旧 OneDrive 登录不会恢复；若标记本身的耐久写入失败，只在当前进程内阻止再次导入并记录脱敏诊断，磁盘没有该标记，重启后不保证旧 OneDrive 登录不会恢复；若进程在签出执行中、停靠后或标记耐久写入完成前结束（包括被强停），重启后同样不保证旧 OneDrive 登录不会恢复。普通偏好（用户 ID、用户名、只读标记、Client ID、路径、scope 状态与阅读偏好）仍走普通偏好的异步 `apply()`，不是跨两个存储的原子事务。

阅读进度的恢复由 `ReadingProgressRestore` 负责，它是应用级单例，不随发起导入的界面销毁，也不放进数据库。导入写完配置并通过写入层的写后检查后调用 `restore`（写后检查未通过时不恢复进度，也不报告导入成功）：先比较备份的 `zotero.userId` 与当前账号（两者都 trim，空值不匹配），不一致返回 `ForeignAccount`，不写任何进度，也不写暂存；一致则先写条目与附件的进度，最后才把备份的折叠/固定分组 key 与本机偏好取并集、保存并发布到界面；暂存文件或数据库写入失败时，分组状态保持原样。写入只发生在本地 `lastReadAt == 0` 或 `lastReadPage == 0` 的行，SQL 的 `WHERE` 会再检查一次；本机已有进度的行保留原值，也算已匹配。文库还没有的行（`getItemsWithReadState` 与 `getAttachmentPageStates` 查不到）写进 `filesDir/imported-reading-progress.json`：文件带备份账号 ID，先写临时文件再改名，不是数据库表，也不在 cacheDir，清除缓存不会删掉它。一次同步成功完成、`COMPLETED` 上报之前，`ZoteroSyncRepository` 通过 `onSyncCompleted` 回调再跑同一段逻辑，只保留仍未匹配的 key，全部匹配后删除文件；账号在导入后改变时直接删除暂存。导入的配置不带 Key 时不会切换账号，进度按当前账号判断。恢复失败只体现在 `ReadingProgressRestoreReport`（导入结果显示「阅读进度没有恢复」），不会让导入或同步失败；「清除全部数据」和换账号确认后的清库也会删除暂存文件。

### 5.1 加密凭据容器

活动凭据存储是 `KeystoreSecretStore`（`KeystoreSecretStore.kt`、`SecretContainerFormat.kt`、`SecretContainerStorage.kt`），与旧版 `EncryptedSharedPreferences` 容器完全分离。它只使用 Android Keystore 与 Java 标准库，不使用 `EncryptedSharedPreferences`、`MasterKey` 或 Tink；`androidx.security:security-crypto:1.1.0-alpha06`（及其传递依赖 Tink 与 Gson）仅保留一个版本，只作为旧容器的只读迁移读取器，不用于写入新凭据。后续移除该依赖并同步更新 `NOTICE` 需要维护者确认。

- **位置与密钥**：容器文件是 `noBackupFilesDir/zotero_reader_secure_secrets_v2.bin`，临时文件是同目录的 `zotero_reader_secure_secrets_v2.bin.tmp`，由 `AtomicFileContainerStorage` 管理。主密钥是 Android Keystore 中的 256 位 AES 密钥（AES/GCM/NoPadding，要求随机加密，不需要用户认证），按代际存放在两个别名：偶数代用 `zoteroreader_secret_master_v2`，奇数代用 `zoteroreader_secret_master_v2_rotation`；整套删除会清理两个别名。API 28+ 且设备声明 `FEATURE_STRONGBOX_KEYSTORE` 时由 `StrongBoxKeyPolicy` 优先申请 StrongBox，创建失败才回退普通 Android Keystore；更早的 API 或未声明时不申请。硬件状态按 `KeyInfo` 报告：API 31+ 用 `securityLevel`，更早系统用 `isInsideSecureHardware`。`isHardwareBackedPersistent` 只表示持久化的磁盘加密存储仍在用，不是硬件密钥证明；`isInsideSecureHardware` 与 `isStrongBoxBacked` 才是硬件状态。已有容器冷启动时只加载该容器头部代际对应的既有 AES 主密钥，绝不创建或覆盖 Keystore 别名；别名条目不是 AES 密钥时按确认损坏处理；主密钥暂时不可用时先重试，重试期间保留容器与原密钥。
- **容器格式**：`SecretContainerFormat` 当前写 `ZRS2` 格式（版本 2）：`MAGIC("ZRS2", 4 字节) | 版本(1 字节) | 随机 12 字节 nonce | 密钥代号(4 字节大端) | 单调写入序号(8 字节大端) | AES-256-GCM 密文`（密文含 16 字节认证标签）。AAD 绑定协议域 `io.github.lionelsy.zoteroreader.secret_container`、`ZRS2`、容器版本、密钥代号与写入序号。活动存储 `KeystoreSecretStore` 与迁移目标只写并只接受 `ZRS2`：旧容器迁移写入的目标直接使用 `ZRS2`（代号 0、写入序号 1），不再接受无代号/无序号绑定的 `ZRSC`（`SecretContainerFormat.seal/open` 仅保留为旧格式原语与测试夹具，不在活动路径使用）。每次写入递增写入序号并把高水位持久化到常规偏好（与存储文件分开），读取时认证成功但序号低于高水位的容器按重放拒绝（`SecretContainerCorruptedException`），因此同一密钥代号内的旧容器快照也不能恢复已删除或已替换的凭据。加密载荷是 `载荷版本(1) | 条数(4) | 条目`，条目按键的 UTF-8 字节排序，每项为 `键长(4) | 键 UTF-8 | 类型(1，1=String、2=Long) | 值`（String 带 4 字节长度，Long 为 8 字节）；键名和值都在密文内，明文头只有魔数、版本、nonce 与代号。容器上限 4 MiB，键上限 4096 字节。加密时调用方不提供 IV，由 provider 生成随机 nonce 并回传 12 字节；解密使用 `GCMParameterSpec(128, nonce)` 并校验 AAD。认证标签不符或 AAD/密文被篡改时抛出 `AEADBadTagException`；头、版本、长度或条目结构校验失败抛出 `SecretContainerCorruptedException`；异常消息固定且脱敏，不含键名、值、路径或密文。迁移目标写入已有容器时保留原密钥代号与递增写入序号，只加载该代既有主密钥，不创建新密钥；该代主密钥缺失按确认损坏报告。
- **原子写入与文件安全**：`AtomicFileContainerStorage` 先用 `CREATE_NEW` + `NOFOLLOW_LINKS` 打开临时文件写入，`FileChannel.force(true)` 刷盘，再用 `ATOMIC_MOVE` + `REPLACE_EXISTING` 替换目标；任一步失败都会删除临时文件并保留原目标。读取拒绝符号链接或非普通目标文件；写入拒绝目标或临时路径的符号链接，并拒绝已存在且非普通文件的临时路径；读取不跟随链接并限制 4 MiB。错误消息不携带路径或内容。
- **失败、轮换与待删除**：`SecretFailureClassifier` 沿异常原因链做两遍判定：只有出现硬损坏证据时才判为确认损坏——应用自抛的 `SecretKeyPermanentlyUnusableException`、`SecretContainerCorruptedException`、`AEADBadTagException`、`KeyPermanentlyInvalidatedException`、Tink 的 `InvalidProtocolBufferException`、`UnrecoverableKeyException` 的两条精确消息（`User changed or deleted their auth credentials` 与 `Key algorithm unknown`），或带永久错误码的 Android Keystore 异常（API 26–30 的 keystore1 错误码 7、8、17；API 33 及以上的 keystore2 错误码 6、7；API 31–32 的数值域未核实，不采信数值码）；普通 `UnrecoverableKeyException`（包括被 Keystore 服务错误包装的瞬时失败）、`KeyStoreException`、`ProviderException` 等判为可能瞬时；旧 Tink/EncryptedSharedPreferences 的 keyset 损坏、容器拒绝解密消息和主密钥缺失消息只在原因链上没有上述瞬时 Keystore 证据时才作为损坏证据。API 26–28 不提供 `KeyPermanentlyInvalidatedException` 转换，也没有 keystore1 错误码 17；真永久失效若以错误码 7、8 出现会同判损坏，否则按瞬时走重试或重置。API 28–30 上 Keystore 未初始化时是否会把暂时错误转换为无原因链的 `KeyPermanentlyInvalidatedException` 尚未核实，在核实前不宣称这些版本已完全避免暂时错误被当作确认损坏。`SecretInitRetry` 按 150/400/1000 毫秒最多重试 3 次（每轮约 1.55 秒），确认损坏不等待；冷启动串联完成旧的待删除记录、迁移读取与打开新容器时，瞬时失败可先后经历约 3 轮等待（每轮 150/400/1000ms，约 1.55 秒；合计约 4.65 秒），重试期间不删除容器文件；该合计为典型值而非严格上界，迁移写入/回读/清理、待删除新容器记录与回读等阶段各自经重试包装，可按实际参与阶段累计。`SecretKeyPermanentlyUnusableException` 在设置页诊断中仍显示为 `UnrecoverableKeyException`。主密钥别名是否存在的判定一律直接读取 `getKey`；删除主密钥别名一律直接 `deleteEntry` 再用 `getKey` 复核——API 31 及以上 `getKey` 为空即可证明已删除，API 30 及以下还要求 `deleteEntry` 正常返回，`getKey` 仍返回密钥或抛错都算未证明删除（存在性查询抛错保守视为仍存在）。轮换先在另一别名创建下一代密钥，新容器原子写入并回读校验成功后才删除旧代密钥；若保留分支留下与当前活动代同别名槽的读后旧钥清理记录，再次轮换创建新代密钥时会清除该记录，成功读出时也不会删除与当前活动代同槽的密钥。`ResilientSecretStore` 对读写做一次立即重试：确认损坏时转入纯内存并销毁容器与两个主密钥别名；瞬时错误时读取返回空或默认值，写入与删除按键按序暂存并在恢复后重放；崩溃记录器为脱敏而读取密钥时不重放、不降级，读不到的键按缺失处理；设置页诊断只显示脱敏状态与异常类型。`removeCredentials`（退出登录）不进暂存队列，直接同步写入并轮换主密钥：先在另一别名创建下一代密钥，用新密钥和代号封装并原子写入新容器，回读逐项校验后才删除旧代密钥；创建、写入或校验失败时底层保留或恢复旧容器与旧密钥（回滚时写回旧容器失败、删除旧容器失败都算回滚失败；回滚失败则保留新容器与新密钥，旧密钥待下次成功读出后清理），退出登录立即重试一次，仍失败才转纯内存并销毁容器与主密钥。结果由 `CredentialRemoval` 区分 `PERSISTED`、`NOTHING_PERSISTED`、`SAVED_CREDENTIALS_CLEARED`、`SAVED_CREDENTIALS_LEFT_BEHIND` 与 `SAVED_CREDENTIALS_LEFT_UNRECORDED`。`wipeAllSecrets`/`clearAll` 轮换任一步失败（含旧代密钥删除失败）都会尝试销毁容器与主密钥，销毁也失败时不得报告成功。每次销毁或清理容器前先经 `PendingContainerWipe` 在常规偏好里持久化布尔记录（不含键名）：旧版本容器的 `secret_container_wipe_pending`、新活动容器的 `secret_v2_container_wipe_pending` 与迁移后旧容器清理的 `secret_legacy_container_cleanup_pending` 相互独立；记录先写后删，销毁或清理未完成时下次启动不打开容器、只用内存，记录删不掉也保持只用内存；旧版本留下的待删除记录只销毁旧容器，绝不迁移其中的值。启动时新容器打开失败（暂时性重试耗尽或确认损坏）先删除新容器文件与 `.tmp`（保留主密钥别名）再试一次，仍失败才销毁容器与别名转纯内存；迁移未完成且旧容器仍可读时保留旧容器、本次只用内存、诊断显示迁移未完成。
- **旧读取器与迁移流程**：`AndroidLegacySecretContainerReader` 在旧 XML `shared_prefs/zotero_od_secure_secrets.xml` 或其 `.bak` 备份存在时工作：优先以不跟随链接的直读（上限 4 MiB）读取 Android SharedPreferences 会恢复的源文件（`.bak` 存在时读 `.bak`，否则读 XML），拒绝带 `DOCTYPE`/`ENTITY` 的 XML（包括 UTF-16/32 编码变体），用安全 DOM 解析校验 `<map>` 结构与两个旧 keyset 字符串（按存储的 hex 格式校验），再直接读取旧主密钥别名确认它仍是 AES 密钥（不先按 `containsAlias` 判断存在性：非 AES 或非 `SecretKey` 判为确认损坏，`getKey` 抛出的异常交分类器判定；API 31 及以上取不到密钥判为确认损坏，API 30 及以下取不到密钥按瞬时保留旧容器等待重试），之后才用旧 `EncryptedSharedPreferences` 只读接口按 `ALL_SECRET_KEYS` 的 10 个已知键逐项读取 String/Long（其中 3 个时间戳为 Long）；从不调用 `getAll()`，从不经旧接口写入。旧读取器打开旧 `EncryptedSharedPreferences` 时所用 AndroidX 的 `MasterKey.Builder.build()` 内部仍会走 `MasterKeys.getOrCreate`：即使前一步已直接 `getKey` 确认旧主密钥存在，只要平台在 Keystore 查询失败时对 `containsAlias` 静默返回 `false`（API 26–35 均可能出现），它就可能在同一旧别名上重新生成主密钥并替换旧密钥；随后旧密钥解密失败若被分类为确认损坏（`LEGACY_CORRUPT`），迁移会零重试进入确认损坏清理，删除旧容器（XML 与 `.bak`）和旧主密钥别名，旧凭据永久不可恢复。该写副作用位于第三方只读读取实现内部，当前版本未替换它，列为残余风险，以真机迁移探针验证。`.bak` 是 SharedPreferences 写入中断时留下的可恢复副本：仅剩 `.bak` 且旧主密钥别名可用（直接 `getKey` 返回密钥）时视为可读旧容器并迁移读取（打开旧接口时系统会把 `.bak` 恢复为 XML）；只有 `.bak` 或仅旧别名残留且旧主密钥别名不可用时按不可读残留直接走记录清理，不读取条目；旧主密钥别名是否可用按直接 `getKey` 是否返回密钥判断（查询抛错时保守视为仍存在；API 30 及以下返回空可能是 Keystore 查询失败的假阴性）。`SecretStoreStartup.start()` 的顺序是：完成旧版本留下的待删除记录（只销毁旧容器）→ 完成新活动容器的待删除记录 → 快照 `secret_store_v2_verified` 标记与旧容器是否存在 → 运行 `LegacySecretMigration.migrate()` → 打开新容器。未验证时的迁移协议：带重试读取旧容器已知条目 → 持久化标记 false → 整批原子写入新容器（`ZRS2`，代号 0，带写入序号）→ 独立回读并逐项比较 → 持久化标记 true → 写入旧容器清理记录并销毁旧 XML/.bak 与旧主密钥别名。回读或校验失败会回滚或删除新容器并保留旧容器与标记；确认旧容器损坏时不写新目标、经记录清理旧容器并按确认损坏路径处理；瞬时失败（包括查询旧主密钥时的 Keystore 服务错误）保留旧容器并重试。迁移目标写入已有容器时保留其原密钥代号与递增写入序号，只加载该代既有主密钥，绝不创建或覆盖别名，缺钥按确认损坏报告；写入目标前发现其头部不支持或损坏时明确报出损坏错误，不吞掉后覆写。未验证迁移写入已有目标失败且判为确认损坏（或目标头损坏）时，先删除损坏目标，再按代号 0 的新目标重建一次；删除或重建仍失败则保留旧容器与迁移标记，下次启动重试。已验证后新容器是唯一权威，不再从旧容器回读，剩余旧容器残留只走清理记录；只有迁移清理全部完成（文件、旧别名均消失后写入 `secret_store_v2_legacy_cleanup_done`）且旧容器再次可读（用户回退旧版本并在旧版本重新保存凭据，旧主密钥别名也由旧版本重建）时，才把旧容器已知条目合并进已校验的新容器，回读校验一致后才清理旧容器，避免回退期间的凭据丢失；清理未完成时不回填。若迁移未完成且旧容器仍可读，本次启动只用内存并保留下次重试，否则打开新容器；清理未完成时保留清理记录，由下次启动或退出登录、清除全部数据经 `legacyCleanupHook` 重试，绝不把仍可读残留报告为已清除。配置备份仍走独立的既有格式（PBKDF2 + AES-256-GCM，版本 2），但导入依赖凭据存储能持久化写入：处于纯内存回退、运行时降级、瞬时错误或仍有停靠写入时，入口闸门在解密前就拒绝导入（只含阅读偏好的备份也一并拒绝）；写入中途发现不可持久化时按写入层检查点撤销本次写入并报告失败，不声称已恢复。

## 6. 清除全部数据

“清除全部数据”由 `sync/ClearAllDataController` 在应用级作用域执行，不随发起它的 Activity 或 ViewModel 取消。顺序固定：停本 ViewModel 的写入方 → 停同步并等待结束 → 等待在途的 OAuth 回调 → 释放全部 SAF 持久授权（含历史授权）→ 清空 PDF 缓存 → 清空本地文库 → 文库确实清掉后，退出 OneDrive、清凭据。

**清掉的内容**：Zotero API Key、用户 ID/用户名；OneDrive 的 access token、refresh token、账号资料、scope 状态、PKCE/state；OneDrive Client ID、base path、本地文件夹路径；`pdf_cache` 下的全部文件及附件缓存列；`items`/`collections`/`notes`/`annotations`/`attachments`/标签/关系/FTS/`sync_state`；解析失败计数、列表排序偏好 `itemSortOrder`（恢复为默认的按添加日期倒序）、“上次失败是全量重拉”的记录，以及继续阅读记录（普通偏好 `continue_reading_session`、`continue_reading_dismissal`，含条目标题）。清库后还会做 WAL checkpoint 和 `VACUUM`。只在本机删除，不调用 Microsoft 的撤销端点。

**保留的内容**：阅读偏好（缓存上限、夜间反色、自动标签、纸色、屏幕常亮、双击智能适宽、折叠/固定分组等，不含列表排序偏好）；`filesDir/last_crash.txt`（脱敏后的崩溃记录，不在擦除目标里）；用户自己通过 SAF 保存的配置备份文件；用户本地文件夹里的原始文件。应用只删除自己私有目录中的 PDF 缓存，绝不会去用户授权目录里删文件。

凭据最后清，是因为凭据里带着 Zotero 用户 ID；这个 ID 既是“保存另一个账号的 Key 时要先确认”的依据，也是确认后清掉旧文库的依据。先清凭据会留下一个窗口：旧账号的文库还在设备上，却又能保存另一个账号的 Key，绕过换账号确认。因此文库没清掉时，凭据（和用户 ID）保留，账号切换保护仍然有效。

擦除开始前先在独立的 SharedPreferences 文件里同步写入“清除未完成”标记（`commit()`，不参与备份）。协程被取消（典型是进程被杀）会留下标记，下次启动 `ClearAllDataController` 在 `init` 里发现它就补做一次。擦除跑到终点，包括中止、步骤失败或自身抛错，都会尝试清掉标记；失败或中止的运行不会自动重试，结果会逐项报告。若标记本身删不掉，结果会带上 `noteRemains`，下次启动仍会再擦一次——磁盘上和“进程被杀后继续”看起来一样。标记写不进去时拒绝开始擦除，避免一次无法续做的半清除。

清空凭据会轮换主密钥并清理旧版本容器残留；销毁失败时按 5.1 节的待删除记录与结果报告处理，不会把仍可读取的凭据当成已清除。若清空凭据完整成功（内存与磁盘均已清除，且当前存储覆盖活动新容器；旧容器待删回退只用内存完成旧容器销毁、不会触碰新容器，不算覆盖），会耐久撤销配置导入留下的待销毁新容器标记；只有当前存储本身可持久化（不在回退或降级状态）时本次运行才恢复可导入，若本次启动仍在待删回退或已降级则继续不可导入，待下次正常启动后恢复。撤标写不进去则保留进程内阻塞。若清除完成后、采样前发生并发确认损坏降级，且该降级在销毁已清空容器失败时先写入了自己的待销毁记录，本次采到 `degradedBefore=true`，写 false 成功会覆盖它且不尝试写回、不记录该诊断（容器已被本次清库清空，不恢复旧凭据；降级态仍使本次运行保持阻塞，下次启动不会自动重试销毁，窄残余）。只有采样时存储健康、而在写 false 期间才发生并发降级时才进入复核：写回 true，若写回也失败则记录固定诊断 `config_backup_wipe_marker_rewrite_failed`，磁盘标记可能停在 false，本次运行仍保持进程内阻塞，下次启动不会自动重试销毁（窄残余）。销毁失败或未完整成功时保留待删除记录与导入标记，由下次启动先完成销毁。

## 7. 安全不变量

这些是代码层不变量，不等于已经通过安全审计或设备验证。

- **Zotero 只读**：只声明 GET；应用层与网络层两道拦截器都拒绝其他方法；host pin；禁用重定向。Key 不落明文、不写日志。
- **同步响应有界**：`ZoteroApi` 六个成功响应均以 `@Streaming` 返回，读取阶段有硬字节上限（见 2.9）；非 2xx 错误体由拦截器封顶 1 MiB，声明超限时丢弃原响应体并保留响应头；`items` 批次逐元素校验，单元素文本上限 6,500,000 字符、每元素节点上限 100,000，记录过大异常只报告上限与 `limit + 1`，固定消息不包含 key、正文或 URL；流式扫描严格拒绝尾逗号、尾随垃圾与超过 128 层的嵌套；超长笔记在解码字节超过 1,000,000 时原地缩减为 `""` 并改用有界流式剥离与捕获；`items_batch` 遇到响应上限、记录过大或内存不足时按 key 区间折半拆批，单 key 仍失败则跳过并推进水位，不把整批或整个文库钉死。
- **诊断脱敏**：`SafeCrashRecorder` 的全局崩溃处理器、`recordNonFatal` 和设置页的诊断展示/导出共用同一个晚绑定的额外敏感值提供器（`extraSecretsProvider`，由 `ZoteroOdApplication` 经 `AppPreferences.diagnosticsSecretValues()` 提供 Zotero API Key、OneDrive access/refresh token、待回调 PKCE verifier 与 OAuth state、OneDrive 账号邮箱与显示名），所以非致命异常摘要进入内存历史前也会按同一组值脱敏；展示或复制前（包括最近非致命列表、导出文本和历史 `last_crash.txt` 的崩溃卡片）会再次按同一提供器脱敏，覆盖 provider 重入或偏好尚未就绪时记录的裸值；提供器自身抛错时按空集合继续记录。
- **OneDrive 只读**：Graph 客户端在应用层和网络层各一道 `GraphReadOnlyInterceptor`，联网前拒绝非 GET；只有令牌端点的 POST 走单独客户端。预签名下载 URL 不带 Bearer，跨源重定向剥离 Authorization，拒绝 HTTPS→HTTP。
- **OneDrive 最小权限**：登录固定走 `consumers` 端点，界面不显示租户类型，只申请 `Files.Read`、`User.Read`、`offline_access`。待回调的 PKCE 会话 10 分钟有效，PKCE 为 S256 且一次性消费，`state` 用常量时间比较；浏览器回调和“粘贴回调”走同一套校验。换浏览器会重新生成 state 与 PKCE，旧回调作废。要换 Microsoft 账号时不要先退出登录，直接点“重新登录”，界面会用 `prompt=select_account` 强制选择账号。
- **令牌响应的 scope 白名单**：响应里出现三项之外的任何 scope 就不保存、不使用这组令牌；旧版本留下的过宽授权会在管理器创建时或取令牌前被丢弃。
- **OneDrive Client ID 变更**：忽略大小写和首尾空白后 ID 不同时，清除 access token、refresh token、账号资料、scope 状态和待回调 PKCE，并让在途兑换/刷新结果作废；只改大小写不失效。只点“保存路径”时失效是惰性的，要等下一次取令牌、回调或登录才发生；改回旧 ID 不会恢复已删除的令牌。这个绑定只记在进程内存里，启动时把磁盘上现有的会话材料直接当成当前配置的 ID 签发的：如果保存新 ID 后、在下一次取令牌、回调或登录之前进程就结束，下次启动不会发现 ID 变过，未过期的 access token 仍会被使用，10 分钟内的待回调 PKCE 也仍会被预检接受。
- **更新检查匿名且只读**：只声明一个 GitHub GET，应用拦截器拒绝非 GET 并去掉 `Authorization` 与 `Cookie`，网络拦截器锁定 `api.github.com`、要求 HTTPS、禁重定向和自动重试。结果只用于在浏览器打开发布页；没有 `REQUEST_INSTALL_PACKAGES`，也不在应用内下载或安装。
- **本地路径不越界**：附件 key 和远端文件名有白名单校验，所有本地目标经 `ensureWithinDirectory` 规范化；只删除 `pdf_cache` 内的文件。普通目录和 SAF 镜像都只读，不在用户授权目录内创建、改名或删除文件。
- **外部打开只读**：非导出 `FileProvider`，只加 `FLAG_GRANT_READ_URI_PERMISSION`。笔记 WebView 关闭 JavaScript、文件/内容访问、DOM 存储和网络加载，HTML 清洗并施加 CSP；子资源请求被拦截。
- **笔记内嵌图片只读本地**：带 `data-attachment-key` 的附件图片只从本地文件夹或 `files/pdf_cache/` 已有校验副本读取，不发起 OneDrive、Zotero 或外部网络请求；按 magic bytes 只接受 PNG、JPEG、GIF、WebP 并拒绝 SVG，限制单图与单次渲染的字节、像素和张数，缺失、无效或超限降级为本地化占位提示。内联为 `data:image` 的图片仍遵守笔记 WebView 关闭 JavaScript、拒绝文件/内容访问、阻止网络加载和 `img-src data:` CSP 的约束。
- **凭据与备份**：`allowBackup=false`、`fullBackupContent=false`、`dataExtractionRules`，`usesCleartextTraffic=false`；清单只声明 `INTERNET`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS` 四个平台权限，没有运行时权限申请。
- **Keystore 降级**：活动凭据存储是 `KeystoreSecretStore`（见 5.1）。初始化失败（包括暂时性错误重试耗尽）时先删除新容器文件与 `.tmp` 临时文件（保留主密钥别名）并重建一次，仍失败才切到纯内存存储并销毁容器和两个主密钥别名，绝不把密钥降级成明文 SharedPreferences。初始化遇到可能是暂时的错误（包括被包装成普通 `UnrecoverableKeyException` 的 Keystore 服务错误）时先最多重试 3 次（150/400/1000 毫秒，每轮约 1.55 秒），期间不删除文件，重试耗尽后才按上文的既有重置策略删除新容器文件与 `.tmp` 再试一次；确认损坏立即失败。运行时按 `SecretFailureClassifier` 的两遍规则分类处理：确认损坏（`SecretKeyPermanentlyUnusableException`、`SecretContainerCorruptedException`、`AEADBadTagException`、`KeyPermanentlyInvalidatedException`、带永久错误码的 Android Keystore 异常、`UnrecoverableKeyException` 的两条精确消息，以及没有瞬时 Keystore 证据时旧 Tink/EncryptedSharedPreferences 的 keyset 损坏、容器拒绝解密或主密钥缺失消息）时销毁磁盘容器和主密钥，切到只用内存的存储；普通 `UnrecoverableKeyException`、`KeyStoreException`、`ProviderException` 等其余错误按暂时性处理，立即重试一次，仍失败时读取返回空或默认值、写入和删除按顺序暂存在内存里并在存储恢复后写回，不销毁容器，设置页的存储诊断提示“暂时不可用”。崩溃记录器为脱敏而读取密钥时不重放、不降级，读不到的键按缺失处理。退出登录的 `removeCredentials` 直写磁盘并轮换主密钥，不走暂存队列：成功时在另一别名生成下一代密钥、原子写入并回读校验新容器后删除旧代密钥；确认损坏或立即重试一次后仍暂时失败时转为只用内存并销毁容器与主密钥；`CredentialRemoval` 的五个结果中，正常持久化与本次启动未持久化且没有遗留可读容器按正常退出处理，其余三种（已保存的凭据随之清除；容器没能销毁但已记下待删除，下次启动先再删；容器没能销毁且连待删除也没能记下，下次启动不一定会自动再试）的提示留在屏幕上直到关闭，并说明已保存的凭据需要重新输入。“清除全部数据”的 `wipeAllSecrets` 磁盘未清干净不得报告成功：清空凭据会轮换主密钥，任何一步失败（含旧代主密钥删除失败）都会尝试销毁容器和主密钥，销毁也失败时报告失败。每次销毁或清理容器前先在常规偏好里写入布尔待删除/待清理记录（不含键名）：旧版本容器的 `secret_container_wipe_pending`、新活动容器的 `secret_v2_container_wipe_pending` 与迁移后旧容器清理的 `secret_legacy_container_cleanup_pending` 各自独立；下次启动完成不了就不打开容器、只用内存，连记录都写不进去时提示里说明下次启动不一定会自动重试；旧版本留下的待删除记录只销毁旧容器，绝不迁移。启动时迁移未完成且旧容器仍可读时保留旧容器、本次只用内存、诊断显示迁移未完成。设置页诊断只显示脱敏状态与异常类型，错误消息不含密钥名、值、路径或明文。配置备份导入同样受上述纯内存回退、运行时降级、瞬时错误与停靠状态约束：入口闸门在解密前拒绝，写入层按检查点在写前与写后复核，失败时按每个凭据键的实际状态撤销本次写入并如实报告未完成，不报告为已恢复。若回滚的恢复写本身也未能落盘（仍有停靠写入），写入层会记录待销毁新容器的标记并暂时阻止再次导入；全部停靠写入都是旧快照值且在本进程内成功重放时该标记撤销，否则（含停靠写入可能带前向新值或撤销写失败）保留到下次启动，在打开任何容器前先销毁该新容器，避免本次写入的新凭据在重启后静默生效。上述保证以标记耐久写入成功为前提：若标记本身的耐久写入失败，当前进程内仍阻止再次导入并记录脱敏诊断，磁盘没有该标记，重启后不保证自动销毁容器（与启动待删除记录写入失败同类）；若进程在标记耐久写入完成前结束（包括被强停），进程内阻塞与诊断都不存在，磁盘可能没有该标记，重启后同样不保证自动销毁容器。导入在写入恢复的 OneDrive 登录前会先签出旧的 OneDrive 会话；签出本身的删除未落盘而停靠（或签出在停靠后被取消）时，仅当停靠的是访问/刷新令牌或账号资料这类会话凭据才记录该标记（仅停靠登录尝试时间或 PKCE 等记账键不记录），标记耐久写入成功时保证进程重启后旧 OneDrive 登录不会恢复；若标记耐久写入失败，重启后旧 OneDrive 登录可能恢复；若进程在签出执行中、停靠后或标记耐久写入完成前结束（包括被强停），重启后也同样可能恢复。

## 8. 测试与构建

`app/src/test` 是纯 JVM 测试，`app/src/androidTest` 有十三个需要设备的仪器测试类：`MigrationInstrumentedTest`（数据库迁移）、`SecretStoreInstrumentedTest`（新 Keystore 凭据容器、旧容器只读迁移、篡改与待删除清理）、`OnboardingSmokeTest`（首启引导与设置入口）、`ItemListSortEntryTest` 与 `ItemListSearchUiTest`（文献列表的排序入口与搜索界面）、`ListOrderingInstrumentedTest`（设备上的标题排序）、`SnackbarQueueDisplayUiTest`（提示消息的显示，后台不丢），以及读屏软件这一侧的 `SidebarAccessibilityUiTest`、`ListAccessibilityUiTest`、`DetailSectionHeadingUiTest`、`DetailTouchTargetUiTest`、`SettingsAccessibilityUiTest` 和 `ListSyncStripLiveRegionUiTest`（选中状态、标题、朗读区域与触控目标）。常用命令：

```bash
./gradlew :app:testDebugUnitTest          # JVM 测试
./gradlew :app:lintRelease                # release lint
./gradlew :app:assembleDebugAndroidTest   # 只编译仪器测试，不执行
./gradlew :app:connectedDebugAndroidTest  # 需要设备或模拟器
bash docker-build.sh                      # 默认跑 testDebugUnitTest + assembleDebug + 编译 androidTest
```

CI 的 `check.yml` 在每次 push/PR 上跑 `:app:testDebugUnitTest :app:lintRelease`；`release.yml` 额外构建未签名 release。CI 不跑 `androidTest`；`docker-build.sh` 默认只编译它。仓库里没有设备执行记录，真机行为不能由 JVM 测试替代。

`release` 构建类型开启 R8 minify 与资源压缩（规则为 `proguard-android-optimize.txt` 加 `app/proguard-rules.pro`），并生成 `app/build/outputs/mapping/release/mapping.txt`；`minifiedDebug` 是沿用 debug 签名、`isDebuggable = true` 的压缩冒烟变体，使用同一套 release 规则并附加仅保留共享测试运行时 API 的 `app/minified-debug-app-rules.pro`，传 `-PminifiedSmoke` 时 `testBuildType` 从 `debug` 切到它。`release.yml` 把 `mapping.txt` 作为独立于 `release-materials/` 的 workflow artifact 上传。

各类测试守的东西不同：

- **Zotero 解析与同步**：`ZoteroJsonParserTest`、`ZoteroSyncRepositoryTest`、`ZoteroAccountSwitchTest`、`SyncRetryFlowTest` 守字段解析、水位/批次、重试模式和换账号确认。
- **附件匹配与缓存**：`AttachmentNameMatcherStrictTest` 是 R1/R2/R3/R4/歧义/空集的表驱动测试；`OneDriveGraphClientTest` 守精确路径、404 回退、失败无下载；`OneDriveFileManagerAttachmentMatchTest` 守旧缓存复用、定向失效和保留阅读进度；`PdfCacheManagerTest`、`OfflineTruthTest` 守 LRU、删除范围和离线判定；`DownloadConcurrencyTest` 守并发下载上限、排队与排队中取消、清库时排队与在途下载一起收口、淘汰不碰在途 key 目录，以及后台失败的卡片状态。
- **数据库**：`Migration2To3ExecutionTest`、`Migration3To4ExecutionTest` 用桌面 SQLite JDBC 执行迁移，`LibraryDatabaseAndQueryStressTest` 守查询与规模；这能抓 SQL 语法和 FTS 回填错误，但不能替代设备上的 Room 迁移执行。
- **加密凭据存储**：`SecretContainerFormatTest`、`SecretContainerStorageTest`、`KeystoreSecretStoreTest`、`SecretKeyRotationTest`、`SecretMigrationTest`、`SecretMigrationTargetTest`、`SecretStoreStartupTest`、`SecretStoreStartupPreferencesTest`、`SecretStoreLaunchDiagnosticsTest`、`SecretStoreTransientFailureTest`、`PendingContainerWipeTest`、`ResilientLegacyCleanupTest`、`LegacySecretDetectionTest`、`SecretFailureClassifierTest` 与 `AppPreferencesDiagnosticsSecretsTest` 等 JVM 测试通过可注入的 GCM、KeyProvider、文件操作、旧读取器与迁移目标缝验证容器格式、AAD 绑定、nonce、原子写入、代际轮换、迁移与启动编排；`SecretStoreInstrumentedTest` 等设备测试才覆盖真实 Android Keystore 容器、旧 `security-crypto` 只读读取器、篡改与错误密钥、迁移清理与待删除流程，StrongBox 申请与回退策略由 JVM 策略测试覆盖；真机上的 StrongBox 硬件密钥与同签名覆盖升级后的真实旧容器迁移仍需设备证据，不能由 JVM 或模拟器结果替代。
- **清除全部数据**：`ClearAllDataControllerTest`、`ClearAllWipeOrderTest` 守应用级所有权、顺序和续做语义；`ClearAllOwnershipContractTest`、`ClearAllDataFlowTest` 守 ViewModel 不再自己擦除。
- **PDF 与 UI 逻辑**：`PdfReaderLogicTest` 守双语文档配对、页码迁移、picker 文件名；`PdfFileTaskCoordinatorTest` 守“下载不随打开意图中断”的全部次序：打开别的 PDF 不取消下载、完成后不抢屏、多篇并发只有最新意图自动打开、再次点击重新绑定、单篇取消互不影响、阅读器内切换沿用后台下载、关闭阅读器后安静落盘、非焦点失败只上卡片；`PdfSplitNoteBodyControllerTest` 守“切 chip 不读正文、展开只读一条”；`AdaptiveLayoutPolicyTest` 守 600/840/1002dp 分档；`SafeDrawingInsetsPolicyTest` 守横向安全区只保留左右两侧 inset 且在根修饰符上生效。
- **笔记内嵌图片**：`NoteImageLocalResolverTest`、`OneDriveNoteImageLocalSourceTest`、`NoteImageLocalResolutionPreconditionTest` 守本地来源只读、magic bytes 格式校验、单图与合计限额，以及不为图片发起下载或写入缓存元数据；`NoteInlineImageRenderTest`、`NoteInlineImagePipelineTest`、`NoteInlineImageSecurityHardeningTest` 守清洗与 `data-attachment-key` 处理、单图与合计预算差异、占位降级、32 个 key 截断和 WebView 侧不变量；`NoteImageCacheLifecycleTest` 守文档缓存有界、文件字节变化或删除、缓存失效与换账号后的重解析。
- **更新检查**：`AppUpdateCheckerTest`、`GitHubClientGuardTest`、`GitHubReleaseParserTest` 与 `AppUpdateContractTest` 一起守“只有设置按钮能触发、匿名、只读、不安装”。
- **国际化与文案**：`ResourceParityTest`、`HardcodedUiTextTest`、`StringResourceCallSiteTest` 等守中英资源、占位符和硬编码界面文案。
- **笔记渲染内存与 OOM 降级**：`NoteEditorialBuilderUnitTest`、`NoteEditorialBaselineMemoryTest` 守精确容量计数遍、包装入口两遍、流式 base64、流式通知本地化、`trimIndentInPlace` 与旧输出的逐字节等价，以及大笔记渲染的分配预算；`NoteRenderOomDegradationTest`、`NoteRenderDegradationSessionTest`、`NoteRenderOutcomeRouterTest`、`NoteRenderOomBaselineRedTest`、`NoteInlineImageResolveOomTest` 守只捕 OOM 的两级降级、降级结果的路由与缓存（一级降级不按原 key 缓存、无图 key 以空 `imageFingerprint` 缓存）、`loadDataWithBaseURL` OOM 后的离主线程纯文本构建、共享重试预算与 `renderEpoch`、图片解析外层 OOM 诊断 best-effort，以及取消与其他错误原样传播。
- **FTS 分页重建与修复**：`FtsRebuildPagingBehaviorTest`、`FtsRebuildEngineTest`、`FtsRebuildPaginationSqlTest`、`FtsRepairAfterInterruptTest` 与共享支持文件 `FtsTestSupport`（独立 oracle 与夹具）守 100/25/32 分页、500 键删除块与 25 父条目批次、32,000 码点笔记上限、SQLite `BINARY` 排序与 keyset 推进、notes 页 `rowid` 严格前进守卫、规范化输入允许重复与拼接不去重，以及重建失败后同轮不重试、收尾修复的取消与固定诊断语义。
- **同步有界读取、流式解析与拆批**：`ZoteroResponseBoundsTest`、`ZoteroStreamingParserTest`、`ZoteroItemVersionsDeletedStreamingTest`、`ZoteroJsonParserOomPropagationTest`、`ZoteroApiStreamingTest`、`ZoteroSyncBatchResilienceTest` 与共享支持文件 `ZoteroTestFixtures` 守 7 档上限与分块读取、`@Streaming` 与错误体拦截器、items 扫描器的字符/节点/深度预算与超长笔记流式剥离捕获、versions/deleted 扁平解析与阈值委托、`runCatchingRecord` 与解析缝的异常传播、批次二分拆分/单 key 跳过/共享重试墙钟、unidentified 合成键与水位不变量，以及缓存失效回调的异常边界。

本批新增的 17 个测试类与 2 个共享支持文件（共 19 个新测试文件）全部是行为测试，没有新增只读源码文本的静态/规则测试；既有测试只改了 `ZoteroSyncRepositoryTest` 与 `LibraryDatabaseAndQueryStressTest` 两处夹具（断言未改），仪器测试没有新增。

其中一批 `*ContractTest` 只读源码文本，证明的是“文件里写了什么”，不是运行时行为。新行为多数只有 JVM 测试；PR 中要区分“JVM 通过”“仪器测试编译通过”和“设备实测”三种证据，设备项没跑就标未覆盖。

### 横屏挖孔与侧边导航栏（模拟器人工验证）

`SafeDrawingInsetsPolicyTest` 验证横向 safe drawing 策略只保留左右两侧、去掉上下两侧，并检查根修饰符实际携带的 inset 数值只有左右 44/48；`OnboardingSmokeTest` 在设置页根上注入合成的横屏挖孔（左 44dp）和侧边导航栏（右 48dp）inset，断言真实设置页的返回按钮与列表都落在左右安全区内。工作区、PDF 阅读器、全屏笔记阅读器、设置页及其全屏对话框共用 `Modifier.horizontalSafeDrawingPadding()`。真实挖孔和侧边导航栏是否遮挡仍要在模拟器上人工确认，JVM 测试与合成 inset 的布局测试不能代替：

1. 在 Android Studio Device Manager 新建或编辑 API 30+ 的 AVD，在 Show Advanced Settings 里把 Display cutout 设为 Corner 或 Tall；分别用三键导航和手势导航各跑一遍，平板尺寸的 AVD 另测 600dp/840dp/1002dp 分档。
2. 启动后固定横屏（关闭自动旋转并切到横向）：
   `adb shell settings put system accelerometer_rotation 0`
   `adb shell settings put system user_rotation 1`（反向横屏用 `user_rotation 3`；恢复竖屏用 `0`）。
   也可用模拟器工具栏的旋转按钮。需要切换挖孔样式时用 `adb shell cmd overlay list | grep cutout` 查看，启用 `com.android.internal.display.cutout.emulation.tall` 之类的覆盖层后重启 Activity 或 System UI。
3. 中英文界面各检查：工作区列表/详情（含抽屉与弹出提示）、PDF 阅读器（含切换 PDF 的浮层）、全屏笔记阅读器、设置页以及全屏隐私政策和许可对话框；确认标题、返回按钮、列表行、PDF 画布与控件、设置卡片和按钮都不被挖孔或侧边导航栏覆盖，背景仍铺满全屏；转回竖屏后选中项与滚动位置保持。
4. 在 `docs/releasing.md` §9 的横屏条目下记录 AVD 名称、API 级别、挖孔与导航配置、语言和结果；没跑就写未验证，不能用 JVM 测试结果顶替设备记录。

项目没有声明 `abiFilters`，native 库按四个 ABI 全量打包；当前唯一的 native 依赖是 `libandroidx.graphics.path.so`。以后引入新的 native 依赖时，四 ABI 全量打包会成倍放大体积，需要重新评估 `abiFilters`、App Bundle 或按 ABI 分包，而不是假定当前体积不变。

## 9. 延伸阅读

界面文案与测试要求见 [`CONTRIBUTING.md`](../CONTRIBUTING.md)；签名、发布和发布前设备检查清单见 [`docs/releasing.md`](releasing.md)；只读边界、数据库不加密等设计取舍见 [`docs/decisions.md`](decisions.md)。
