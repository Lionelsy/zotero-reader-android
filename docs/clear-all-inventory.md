# 清除全部数据写入盘点（P04）

> **文档状态**：P04 只读盘点输出，供“清除协调员 / 回调驻留员 / 凭据容器员 / 授权会话员 / 下载终止员”实施使用。不是行为验收报告，也不是发布结论。
> **生成日期**：2026-12-03
> **代码基线**：`8b8a82d`（`chore: release foundation`）+ 当前工作区未提交的 P03 改动；本文所有行号以当前工作区为准。
> **方法**：只读阅读源码 + `grep`/`sed` 定点核对；未修改生产代码。
> **本轮未做**：未运行 Docker/Gradle/任何测试，未接触真机/模拟器，未登录真实 Zotero/OneDrive 账号，未做进程重启或 Keystore 故障演练。文中的“会/可能”均为静态代码推断；凡未实测的结论都按“未覆盖”标记。
> **2026-12-04 更新（体检后）**：本文是 2026-12-03 的盘点快照，行号与部分行为已过期。与本文相关的变化：Key 验证/保存已拆为 `verifyApiKey` + `saveVerifiedApiKey`，由 ViewModel 的 `launchClearableWriter`（`zotero-key-validation` / `zotero-key-save`）登记，清除流程会取消并等待它们；换 Zotero 账号（Key 属于另一账号，或导入另一账号的配置备份）必须先经用户确认，确认后才清本地文库与 PDF 缓存。§3.1 W-03、§6 的相关描述以现行代码为准。
> **2026-12-06 更新（「修复与打磨」之后）**：本文第 2 节与第 6 节描述的「清除全部数据」实现已被替换，行号和顺序都不再是现状，正文没有回写。现在：入口是 `ui/MainViewModel.kt` 的 `clearAllCredentials`，它只停本 ViewModel 的写入方并把擦除交给应用级的 `sync/ClearAllDataController.kt`（在 Application 作用域执行，进程被杀后由下次启动接着完成）；顺序见同文件的 `runClearAllWipe`——停写入方 → 停同步 → 等登录回调 → 释放 SAF 授权 → 清 PDF 缓存 → 清文库 → 文库已清才退出 OneDrive、清凭据。第 6.1 节「凭据清除放在库清除之前是合理的」一条是有意推翻的：凭据里带着 Zotero 用户 ID，先删它会让「文库还在、保存另一账号的 Key」绕过换账号确认。对应测试是 `ClearAllDataControllerTest`、`ClearAllWipeOrderTest`、`SafGrantReleaseTest` 与 `ClearAllOwnershipContractTest`，都没有在真机验证。
> **临时默认**（不改变本盘点结论）：LICENSE 暂按 Apache-2.0；保留应用名与 `applicationId=io.github.lionelsy.zoteroreader`；首发按 GitHub Releases 草稿准备但不推送；隐私政策暂不部署公网 URL；OneDrive 继续用户自填 Client ID；release 仅临时演练证书；无设备项标记未覆盖；不提交商店、不创建远端 tag。这些事项集中列在第 9 节。

---

## 0. 结论摘要

1. **清除主流程只“取消并等待”了一个写入方**：`syncJob`。`MainViewModel.clearAllCredentials()`（`app/src/main/java/io/github/lionelsy/zoteroreader/ui/MainViewModel.kt:1499-1540`）没有取消 `activeOpenAttachmentJobs`、没有取消 `activePdfSwitchJob`（只有 `closePdfReader()` 的间接、且带条件的取消）、没有取消 Key 验证任务、没有取消/复位应用级 OAuth 换码任务、也没有停止 `OneDriveFileManager.activeDownloads` 或 SAF 复制。`sed -n '1499,1540p' … | grep -nE "activeOpenAttachmentJobs|activePdfSwitchJob|redownloadAttachment|openAttachmentExternally|openFileExternally|validateAndSave|oauthCallback|applicationScope|activeDownloads|cancelAll"` 退出码 1（无命中）。
2. **最危险的单点**是应用级 OAuth 换码：`ZoteroOdApp.kt:273` 的 `applicationScope.launch` 没有保存 Job；换码在网络返回后才写 `oneDriveAccessToken/oneDriveRefreshToken/oneDriveTokenExpiresAt/oneDriveScopeStatus` 与账户资料（`OneDriveAuthManager.kt:437-452`），并更新 `_accountState`（`:454-455`）。`signOut()` 只在刷新互斥锁上串行，**不等待换码**，所以清除后旧换码仍可把用户重新变成“已登录”。
3. **第二危险**是 Zotero Key 验证：任务没有句柄（`MainViewModel.kt:1341`），网络返回后写 `prefs.zoteroApiKey/zoteroUserId/zoteroUsername/zoteroReadOnlyVerified`（`ZoteroSyncRepository.kt:797-800`）。设置页的 Key 输入/验证按钮只受 `syncProgress.isRunning` 约束（`SettingsScreen.kt:470,649`），清除期间仍可点击。
4. **文件与缓存写入不可被现有清除流程打断**：Graph 下载（`OneDriveFileManager.kt:843-1188`）与 SAF 复制（`:498-614`）都不受 `clearAllCredentials` 控制；SAF 复制循环没有 `ensureActive`/取消检查（`sed -n '559,594p' … | grep -c "ensureActive\|isActive"` 输出 `0`）。清除后完成的下载/复制会在 `files/pdf_cache/` 留下文件，并可能把 `attachments.localCachePath` 等元数据写到已清空的库上（行虽多为 0 行更新，但文件会残留）。
5. **凭据容器存在“降级即跳过磁盘删除”的缺口**：`ResilientSecretStore.clearAll()` 在 `fallbackActive` 时只清内存并直接 `return`（`AppPreferences.kt:262-270`），不删除加密容器；而清除成功提示没有任何磁盘回读/失败反馈（`AppPreferences.kt:716-731` 返回 `Unit`）。这与 P01 记录的 P0-5 缺口一致，需要凭据容器员修复并补测试。
6. **结论**：P0-5 仍为 open。现有实现只能保证“同步不会在库清空后再写回水位”，不能保证“旧响应不会重新落凭据/重新打开 PDF/重新写缓存文件”。本文第 6 节给出建议停止顺序，第 6.2 节给出应新增的内部接口。

---

## 1. 盘点范围与判定口径

### 1.1 范围

以 `MainViewModel.clearAllCredentials()` 为起点，向前追所有可能在其执行期间或之后写入下列位置的协程/任务：

- `AppPreferences` 的加密凭据容器（`zotero_od_secure_secrets`）与普通偏好（`zotero_od_general_prefs`）；
- Room 数据库 `zotero_od.db`（items/attachments/notes/annotations/sync_state/…）；
- `files/pdf_cache/`（Graph 下载、SAF 复制、外部打开预览副本）；
- OS 级 SAF 持久授权；
- 应用内存中的 `MutableStateFlow`/`StateFlow` 派生状态（`_pdfSession`、`_prefetchState`、`_zoteroKeyValidation`、`downloadStates`、`oauthCallbackStatus`、`_accountState` 等），因为它们是“旧响应写回 UI”的通道。

### 1.2 判定口径

- **作用域**：任务挂在哪个 `CoroutineScope`/`Job` 上；是否被 ViewModel/Application 持有句柄。
- **启动点**：哪个 UI 回调、Activity 回调或 `init` 启动它。
- **停止/等待方式**：清除流程当前能否取消、能否 `join`、是否有互斥锁保护、取消是否协作。
- **清除后旧响应可能写回的位置**：具体字段/文件/DB 列/StateFlow，以及触发时间窗口。
- **未实测**：没有为任何竞态构造可控挂起点，也没有新增/运行测试；所有竞态均为代码路径推断。

---

## 2. 当前清除主流程（逐行）

`MainViewModel.clearAllCredentials()`（`MainViewModel.kt:1499-1540`）实际顺序：

| # | 代码 | 动作 | 观察 |
|---|---|---|---|
| 1 | `:1500-1501` | `_isClearingAllData = true` | 只阻止新的 `syncLibrary()`（`:1364-1367`）；不阻止 Key 验证、OneDrive 登录、保存配置、打开 PDF、SAF 选择 |
| 2 | `:1502` | `endOneDriveSignInPending()` | 取消 `signInExpiryPollJob`、`attemptAt=0`、清 pending 标志（`:738-743`） |
| 3 | `:1508-1509` | `syncJob?.cancelAndJoin()` | **唯一真正 cancel + join 的写入方** |
| 4 | `:1510` | `closePdfReader()` | 内部 `cancelPdfAttachmentSwitch()`；后者在 `_pdfSwitchProgress == null` 时**直接 return**（`:1121-1123`），因此切换任务在“算 MD5/查库/等下载”早期阶段不会被取消 |
| 5 | `:1511-1513` | `activePrefetchJob?.cancel()` | 只 cancel，不 join；当前正在下载的那一个 PDF 仍可能继续到写文件 |
| 6 | `:1517-1520` | 读取 `localStorageMirrorPath`，`releasePersistedSafPermissions()` | 先释放 OS 授权；此时若有 SAF 复制已打开输入流，释放授权不会中断已打开的 fd |
| 7 | `:1522` | `deps.oneDriveAuth.signOut()` | 等待 `refreshMutex`（`OneDriveAuthManager.kt:600-606`）；**不等待**已在网络中的换码 |
| 8 | `:1523` | `deps.prefs.clearAllSecrets()` | 加密容器 `clearAll()` + 若干普通键；异步 `apply()`，无回读 |
| 9 | `:1524` | `deps.pdfCache.clearAllCache()` | 持有 `evictionMutex`（`PdfCacheManager.kt:112-126`）；不取消任何下载/复制 |
| 10 | `:1525-1529` | `libraryDao.clearAllLibraryData()` + `walCheckpointTruncate()` + `vacuum()` | 删除 9 类表（`LibraryDao.kt:1437-1448`）；checkpoint/VACUUM 失败被 `runCatching` 吞掉（`AppDatabase.kt:36-56`） |
| 11 | `:1530-1532` | 清 `_selectedItemKey`、`_openNoteTarget`、`_zoteroKeyValidation` | `_pdfSession` 已由 `closePdfReader()` 清；未清 `_downloadStates`、`syncProgress`、`oauthCallbackStatus`、`oneDriveAuthBrowserLabel` |
| 12 | `:1533-1535` | `refreshCacheStats()` + 成功 Snackbar | 无论前置步骤是否部分失败，都会走到这里（除非抛异常） |
| 13 | `:1536-1538` | `finally { _isClearingAllData = false }` | 若 DB 清除抛异常，凭据/缓存已被清、库可能未清，但 UI 只收到 `safeCoroutineHandler` 的通用“出了点问题”提示（`:191-196`） |

### 2.1 现有“安全”的部分

- 同步在库清空之前被 `cancelAndJoin`，且 `ZoteroSyncRepository.performSyncLocked` 对 `CancellationException` 重新抛出、不执行最终水位提交（`ZoteroSyncRepository.kt:499-522,562-565`）；因此不会出现“空库 + 高水位”的最终提交。
- `signOut()` 与 token 刷新共用 `refreshMutex`（`OneDriveAuthManager.kt:488-580,602-606`），因此**刷新**写入与 signOut 清空是串行的：刷新先完成则随后被清；signOut 先完成则后续刷新读不到 refresh_token 而失败。
- 缓存的 `clearAllCache()` 与 LRU/删除路径共用 `PdfCacheEvictor.evictionMutex`（`PdfCacheManager.kt:112-113`，`OneDriveFileManager.kt:167,207`）。
- SAF 授权释放覆盖显式保存的 URI 和所有本应用已持久授权（`MainViewModel.kt:1542-1562`）。

### 2.2 现有“等待/停止”缺口一览

| 写入方 | 取消 | 等待完成 | 说明 |
|---|---|---|---|
| `syncJob` | 是 | 是 | `cancelAndJoin` |
| `activePrefetchJob` | 是 | **否** | 只 cancel |
| `activePdfSwitchJob` | 条件性 | 否 | `_pdfSwitchProgress == null` 时 `cancelPdfAttachmentSwitch` 直接 return |
| `activeOpenAttachmentJobs` | **否** | 否 | 清除流程完全不触碰 |
| 重下载/外部打开任务 | **否** | 否 | 没有句柄（`MainViewModel.kt:1230,1177,1196`） |
| Key 验证任务 | **否** | 否 | 没有句柄（`:1341`） |
| 应用级 OAuth 换码 | **否** | 否 | `applicationScope.launch` 不保存 Job（`ZoteroOdApp.kt:82,273`） |
| `OneDriveFileManager.activeDownloads` | **否** | 否 | 只有单 key `cancelDownload`（`OneDriveFileManager.kt:425-432`）；无批量取消 API（`grep -rn "fun cancelAll\|cancelAllDownloads\|awaitIdle\|joinAll"` 退出码 1） |
| SAF 复制 | **否** | 否 | 复制循环无取消检查（`OneDriveFileManager.kt:567-593`） |
| `signInExpiryPollJob` | 是 | 否（短暂） | `endOneDriveSignInPending()` |

---

## 3. 写入任务清单

> 说明：同一行内若列出多个函数，表示它们共用同一作用域/停止方式/写回目标。行号均指当前工作区文件。

### 3.1 MainViewModel：同步、Key 验证与设置保存

| ID | 写入任务 | 作用域 | 启动点 | 现有停止/等待 | 清除后旧响应可能写回 |
|---|---|---|---|---|---|
| W-01 | `syncLibrary()` → `ZoteroSyncRepository.syncLibrary` | `viewModelScope`（`Main.immediate`），Job 存于 `syncJob`（`MainViewModel.kt:268,1404-1407`）；仓库内 `withContext(IO)` + `syncMutex`（`ZoteroSyncRepository.kt:115,222-227`） | 设置页“同步”、列表错误条、侧栏/顶栏“立即同步”等；`syncLibrary` `:1363-1408` | `clearAllCredentials` 的 `cancelAndJoin`（`:1508-1509`）；仓库重抛 `CancellationException`、不提交最终水位（`ZoteroSyncRepository.kt:562-565`） | 取消前已持久化的批次会保留，但随后被 `clearAllLibraryData()` 删除；`prefs.parseFailureCounts` 在批处理中写（`:499`）可能落到清除前；`syncProgress` 不会被复位（`:564,578-616`），清除后仍可能显示上次同步时间/错误条 |
| W-02 | `retryFailedSync()` | 同 W-01（复用 `syncLibrary`） | 失败 Snackbar 的“重试”（`MainViewModel.kt:1399`）、列表错误条、侧栏 | 同 W-01；但 Snackbar 的 action 捕获的是旧 `forceFullSync`，清除后点击只会因 `hasZoteroApiKey=false` 转到设置（`:1369-1372`） | 无凭据写回；`lastRequestedFullSync` 不复位（`:276,1379`），只影响后续重试模式 |
| W-03 | `validateAndSaveZoteroApiKey()` → `validateAndSaveApiKey` | `viewModelScope`，**无 Job 句柄**（`:1341`）；仓库内 `syncMutex`（`ZoteroSyncRepository.kt:141-143`） | 设置页“验证并保存”（`SettingsScreen.kt:638-654`）；只受 `!isValidating && !syncProgress.isRunning` 约束（`:470`） | **无**。清除流程不取消该 Job；`syncMutex` 也不阻止它与清除并行（清除不取该锁） | `prefs.zoteroApiKey/zoteroUserId/zoteroUsername/zoteroReadOnlyVerified`（`ZoteroSyncRepository.kt:797-800`）、`prefs.parseFailureCounts`（`:792`）；账号不同时还会 `clearAllLibraryData()` + `onAccountSwitched()` → `pdfCache.clearAllCache()`（`:789-795`，`ZoteroOdApp.kt:175-182`）；`_zoteroKeyValidation = Success`（`MainViewModel.kt:1345-1352`） |
| W-04 | `saveOneDriveConfig()` | 调用线程（Main），直接写 prefs | 设置页“保存并登录”/“仅保存”（`SettingsScreen.kt:939-944,957-963`）；只受 `!oneDriveSignInPending` 约束 | **无**（不检查 `isClearingAllData`） | `prefs.oneDriveClientId`、`oneDriveBasePath`、`localStorageMirrorPath`（`MainViewModel.kt:1431-1433`）可在 `clearAllSecrets()` 之后重新落盘 |
| W-05 | `updateLocalMirrorPath()` | 调用线程，直接写 prefs | 设置页 SAF 文件夹选择回调（`SettingsScreen.kt:275-288`）、“取消使用本地文件夹”（`:1281-1293`） | **无** | `prefs.localStorageMirrorPath`（`MainViewModel.kt:1439`）；SAF 选择还会 `takePersistableUriPermission`（`SettingsScreen.kt:280-283`），与“释放全部授权”承诺冲突 |
| W-06 | `buildOneDriveSignInIntent()` → `OneDriveAuthManager.buildAuthorizeIntent/buildReauthorizeIntent`；`onOneDriveAuthorizeLaunched()` | 调用线程（Main）；PKCE 写入在 `synchronized(pkceLock)` 内（`OneDriveAuthManager.kt:246-251`） | 设置页“登录 OneDrive”/“重新登录”（`MainScreen.kt:692-710`）；按钮只受 `!oneDriveSignInPending`（`SettingsScreen.kt:944`） | **无** | `prefs.oneDriveClientId`、`oneDrivePkceCodeVerifier`、`oneDriveOAuthState`、`oneDriveOAuthStateCreatedAt`（`OneDriveAuthManager.kt:247-250`）；`prefs.oneDriveSignInAttemptAt`（`MainViewModel.kt:712`）。若在清除后写入，重启后 `hasActiveOAuthSession()` 为 true（`OneDriveAuthManager.kt:122-128`），会恢复“等待浏览器”面板（`MainViewModel.kt:696-705`） |
| W-07 | `signOutOneDrive()` | `viewModelScope`，无句柄（`:1466`） | 设置页“退出 OneDrive” | 与清除的 `signOut()` 共用 `refreshMutex`，互相串行（`OneDriveAuthManager.kt:602`） | 只删不写；但若它与清除并发，谁先谁后决定最终是否有 token（见 5.3 S-04） |
| W-08 | `setCacheLimitBytes()` → `prefs.cacheLimitBytes` + `pdfCache.evictIfNeeded()` | `viewModelScope`，无句柄（`:1481`） | 设置页缓存上限滑块 | 无 | `prefs.cacheLimitBytes`（保留项，非凭据）；`evictIfNeeded()` 可能删除正在被旧任务使用的缓存文件（`PdfCacheManager.kt:61-68`），与清除的 `clearAllCache()` 串行于 `evictionMutex` |
| W-09 | `clearAllPdfCache()` | `viewModelScope`，无句柄（`:1492`） | 设置页“清空离线缓存” | 无 | 只删；若与下载并发，删完后下载仍可重新创建文件（见 W-37） |
| W-10 | `setShowAutoTags()` / `setSecureScreenEnabled()` / `togglePdfNightInvert()` | 调用线程，直接写 prefs（`:1472-1478,1153-1155`） | 设置页开关 | 无 | 这些键被 `clearAllSecrets()` **有意保留**（`AppPreferences.kt:716-731`），不属于清除承诺范围；但清除期间改动会与快照竞争，最终值取决于调用顺序 |
| W-11 | `openNoteByKey()` / `toggleItemReadStatus()` / `selectCollectionByEntity()` / `toggleCollectionExpanded()` | `viewModelScope`，无句柄（`:910,938,807`）；展开变更在调用线程写 prefs（`:853-858`） | 列表/详情/侧栏交互 | 无 | Room `UPDATE`（`LibraryDao.kt:900-905` 等）在库清空后命中 0 行，不会复活数据；`_openNoteTarget`（`MainViewModel.kt:913`）可能在清除清空后重新打开笔记查看器；`selectCollectionByEntity`/`toggleCollectionExpanded` 会写 `collapsedCollectionKeys`/`pinnedCollectionKeys`（`AppPreferences.kt:608-619`），这两个键被清除有意保留 |
| W-12 | `signInExpiryPollJob` + `endOneDriveSignInPending()` | `viewModelScope`，Job 存于 `signInExpiryPollJob`（`:262,719`） | `onOneDriveAuthorizeLaunched`（`:713`）、`restoreOneDriveSignInPendingState`（`:702`） | `endOneDriveSignInPending()` 取消（`:738-743`），清除在 `:1502` 调用 | 轮询任务本身只写 `_oneDriveSignInPending` 与 `attemptAt=0`（`:726-731`），清除后若被旧回调触发，会再写一次 `attemptAt=0`（无害） |
| W-13 | `observeOAuthCallbackResults()` | `viewModelScope`，长生命周期（`:667`） | `init`（`:661-664`） | 不取消（随 ViewModel 销毁） | 收到延迟的 `OAuthCallbackStatus.Success` 时：`endOneDriveSignInPending()`（写 `attemptAt=0`）、Snackbar“OneDrive 已连接”、`consumeOAuthCallbackStatus()`（`:674-681`）。即使凭据已被清，UI 仍会显示“已连接”，且 `OneDriveAuthManager._accountState` 已被旧换码置为 signed-in |

### 3.2 MainViewModel：PDF 打开、切换、重下载、外部打开与阅读进度

| ID | 写入任务 | 作用域 | 启动点 | 现有停止/等待 | 清除后旧响应可能写回 |
|---|---|---|---|---|---|
| W-14 | `openAttachmentInReader()` | `viewModelScope`，Job 存于 `activeOpenAttachmentJobs[key]`（`:997-1030`） | 列表/详情/批注卡片打开 PDF（`:961-985`） | 只对同 key 的新打开取消旧 Job（`:997`）；`clearAllCredentials` **不取消** | `deps.oneDriveFiles.ensureCachedAttachment()` 返回后：`markItemRead`、`updateAttachmentLastOpened`（`:1001-1006`）、`_pdfSession = PdfDocumentSession(...)`（`:1012-1021`）、`refreshCacheStats()`（`:1022`）。清除后会把阅读器重新打开到已删除的库条目/缓存文件 |
| W-15 | `switchPdfAttachmentInReader()` | `viewModelScope`，Job 存于 `activePdfSwitchJob`（`:1054-1098`） | 阅读器内切换附件 | `cancelPdfAttachmentSwitch()` 只在 `_pdfSwitchProgress != null` 时取消（`:1121-1123`）；清除只通过 `closePdfReader()` 间接调用 | 先写上一附件的 `updateReadProgress`（`:1045-1052`）；下载完成后 `applySwitchedPdfSession()` 写 `updateAttachmentLastOpened` 与 `_pdfSession`（`:1107-1118`）、`refreshCacheStats()` |
| W-16 | `cancelPdfAttachmentSwitch()` / `closePdfReader()` | 调用线程 / `viewModelScope` | 阅读器“取消切换”、返回键/关闭 | 见上；`closePdfReader()` 只清 `_pdfSession`（`:1162-1165`） | 若切换任务已越过 `_pdfSwitchProgress == null` 阶段，不会被取消，之后仍会写 `_pdfSession` |
| W-17 | `onPdfPageChanged()` | 每次调用一个 `viewModelScope.launch(IO)`，**无句柄**（`:1139-1150`） | 阅读器翻页 | 无 | `libraryDao.updateReadProgress` + `markItemRead`（`:1141-1149`）。库清空后 0 行；但若在清空前落库则随后被删。属于“可忽略但会与 VACUUM 竞争”的写 |
| W-18 | `redownloadAttachment()` | `viewModelScope`，**无句柄**（`:1230-1247`） | 阅读器/详情的“重新下载” | 无；`OneDriveFileManager.redownloadAttachment` 只取消同 key 下载（`OneDriveFileManager.kt:416`） | 成功后 `_pdfSession = session.copy(reloadToken = …)`（`:1235-1238`）、Snackbar、`refreshCacheStats()`；下载文件与 DB 元数据见 W-37 |
| W-19 | `openAttachmentExternally()` | `viewModelScope`，**无句柄**（`:1177-1188`） | 详情“用其他应用打开” | 无 | `ensureCachedAttachment` 落文件 + `startActivity` + `refreshCacheStats()`；清除后仍可能拉起外部阅读器 |
| W-20 | `openFileExternally()` → `ExternalPdfOpener.prepareShareableFile()` | `viewModelScope` + `withContext(IO)` 内**阻塞复制**（`:1196-1222`；`ExternalPdfOpener.kt:97-134`） | 外部打开已缓存的文件/镜像文件 | 无；`file.copyTo`（`ExternalPdfOpener.kt:132`）没有 `ensureActive` | `files/pdf_cache/external_preview/<name>.pdf` 可在 `clearAllCache()` 之后被重新写入（`ExternalPdfOpener.kt:110-133`）；随后 `startActivity` |
| W-21 | `removeAttachmentCache()` | `viewModelScope`，无句柄（`:1249-1259`） | 详情“清除离线缓存” | 无 | 删除缓存文件 + `metadataStore.clearAttachmentCache` + `refreshItemAttachmentFlags`（`PdfCacheManager.kt:70-110`）；只删不写 |
| W-22 | `cancelAttachmentDownload()` | 调用线程（`:1261-1265`） | 下载卡片“取消” | 只取消 `activeOpenAttachmentJobs[key]` + `oneDriveFiles.cancelDownload(key)` | 不覆盖切换任务、重下载任务、SAF 复制；清除流程也不调用它 |

### 3.3 预取

| ID | 写入任务 | 作用域 | 启动点 | 现有停止/等待 | 清除后旧响应可能写回 |
|---|---|---|---|---|---|
| W-23 | `prefetchCollection()` → `PdfCacheManager.prefetchCollection()` | `viewModelScope`，Job 存于 `activePrefetchJob`（`:1289-1318`）；服务内 `withContext(IO)`（`PdfCacheManager.kt:153`） | 侧栏/集合“离线缓存” | 清除只 `cancel()` 不 `join`（`MainViewModel.kt:1511-1513`）；服务循环在**每个附件之间**检查 `ensureActive()`（`PdfCacheManager.kt:178-180`） | 正在进行的 `ensureCachedAttachment` 可能已越过检查点：完成后写文件 + DB 元数据（W-37/W-38）；`onProgress` 可能把 `_prefetchState` 重新置值（`MainViewModel.kt:1299-1306`），清除已把它置 null（`:1513`）；`refreshCacheStats()`（`:1311`）在清除后重算 |
| W-24 | `cancelCollectionPrefetch()` | 调用线程（`:1320-1325`） | 预取进度卡片“取消” | 只 `cancel()`，不 join | 同 W-23；`_prefetchState = null` 后旧下载的 `onProgress` 仍可能再写 |

### 3.4 应用级 OAuth（浏览器回跳与粘贴回调）

| ID | 写入任务 | 作用域 | 启动点 | 现有停止/等待 | 清除后旧响应可能写回 |
|---|---|---|---|---|---|
| W-25 | `ZoteroOdApplication.handleOAuthCallback()` → `submitOAuthCallback()` | `applicationScope`（`SupervisorJob + Main.immediate`，`ZoteroOdApp.kt:82`）；`applicationScope.launch` **不保存 Job**（`:273`）；内部 `handleAuthCallback` 用 `withContext(IO)`（`OneDriveAuthManager.kt:313`） | `OAuthRedirectActivity.processIntent()`（`MainActivity.kt:157-190`）→ `app.handleOAuthCallback(uri)` | **无**；`oauthCallbackInFlight` 只是防重入闩（`:218,269`），不是取消句柄；清除不重置它 | 换码结果写 `_oauthCallbackStatus = Success`（`:278`）→ ViewModel 的 W-13 提示“已连接”；`OneDriveAuthManager` 写 token/资料/`_accountState`（W-31） |
| W-26 | `handlePastedOAuthCallback()` | 同 W-25（复用 `submitOAuthCallback`） | 设置页粘贴回调链接（`MainViewModel.completeOneDriveSignInFromPastedUrl` `:759-772`；`SettingsScreen.kt:1081`） | 同 W-25 | 同 W-25 |
| W-27 | `notifyOAuthCallbackRejected()` | 调用线程（`OAuthRedirectActivity`） | 被拒绝的回调且 `hasRecentOneDriveSignInAttempt`（`MainActivity.kt:177-184`） | 无 | `_oauthCallbackStatus = Failure`（`ZoteroOdApp.kt:250-254`）；只写 UI 状态，不写凭据 |
| W-28 | `consumeOAuthCallbackStatus()` | 调用线程/VM | ViewModel 消费后（`ZoteroOdApp.kt:295-297`） | 无 | 把状态复位 Idle；若旧换码在清除后完成，ViewModel 会先收到 Success 再消费，UI 已闪“已连接” |
| W-29 | `restoreOneDriveSignInPendingState()` | `viewModelScope`（`:697`） | ViewModel `init`（`:663`） | 随 ViewModel 销毁；清除不涉及 | 只启动过期轮询；若清除后 PKCE 状态被 W-06 重新写入，重启会恢复“等待浏览器” |

### 3.5 OneDriveAuthManager：换码、刷新、资料写回、待回调状态

| ID | 写入任务 | 作用域 | 启动点 | 现有停止/等待 | 清除后旧响应可能写回 |
|---|---|---|---|---|---|
| W-30 | `buildAuthorizeUrl()`（`buildAuthorizeIntent/buildReauthorizeIntent`） | 调用线程；`synchronized(pkceLock)`（`OneDriveAuthManager.kt:246-251`） | W-06 | 无 | `prefs.oneDriveClientId/oneDrivePkceCodeVerifier/oneDriveOAuthState/oneDriveOAuthStateCreatedAt`（`:247-250`）。清除期间/之后写入会留下“待回调会话” |
| W-31 | `handleAuthCallbackUrl()`（浏览器与粘贴共用） | `withContext(ioDispatcher)`（`:313`）；无 Job 句柄；`synchronized(pkceLock)` 只保护 PKCE 消费（`:340-358`） | W-25/W-26 | **无**。`signOut()` 的 `refreshMutex` 只在最终写回时争用（`:437`），换码网络阶段不持锁（`:424-431`） | ① PKCE 消费（删）：`:354`；② 读 `clientId`：`:413`；③ 换码：`:424-431`；④ **写 token**：`:437-444`；⑤ 写资料：`:446-452`；⑥ `_accountState = signed-in`：`:454-455`。④⑤⑥ 可在 `clearAllSecrets()` 之后执行 |
| W-32 | `getAccessTokenInternal()` / `forceRefreshAccessToken()` | `withContext(ioDispatcher)` + `refreshMutex`（`:485-580`） | 每个 Graph 下载/元数据请求（`OneDriveFileManager.kt:855,872,1014,1038`） | `signOut()` 会等 `refreshMutex`（`:602`），因此刷新与 signOut 串行；但刷新网络在锁内，最多等到 token 客户端 `callTimeout(30s)`（`:87`） | 刷新成功写 `oneDriveAccessToken/oneDriveRefreshToken/oneDriveTokenExpiresAt/oneDriveScopeStatus`（`:554-559`）、`_accountState`（`:560`）。若 signOut 先完成，后续刷新读不到 refresh_token 会失败；若刷新持锁则写完后 signOut 再清。**只要 signOut 在刷新之后，顺序是安全的**；风险主要在清除耗时长和 `invalid_grant` 分支 `clearSessionUnlocked()`（`:573`） |
| W-33 | `signOut()` | `suspend`，`refreshMutex` + `synchronized(pkceLock)`（`:600-614`） | `MainViewModel.clearAllCredentials`（`:1522`）与设置页 `signOutOneDrive`（`:1467`） | 等待 `refreshMutex`；异常被捕获后只把 `_accountState` 置未登录（`:610-613`） | 只删；`clearSessionUnlocked()`（`:620-623`）清 token/资料/PKCE/scope |
| W-34 | `cancelPendingOAuthSession()` | 调用线程（`:299-305`） | 设置页“取消登录”（`MainViewModel.cancelOneDriveSignIn` `:746-752`） | 无 | 只清 PKCE/state/timestamp，保留已登录 token；清除流程不调用它（`signOut` 已覆盖） |
| W-35 | `classifyPendingOAuthCallbackUrl()` / `isValidPendingOAuthCallbackUrl()` | 调用线程；`synchronized(pkceLock)`（`:164-194`） | `OAuthRedirectActivity` 预检（`MainActivity.kt:164`）、`ZoteroOdApplication.submitOAuthCallback`（`ZoteroOdApp.kt:266`） | 无 | 过期分支会 `clearTransientPkceState()`（`:184-186`）——这是删除；`STATE_MISMATCH` 不消费（`:188-192`）。清除后正常应得到 `NO_SESSION` |

### 3.6 OneDriveFileManager：Graph 下载与 SAF 复制

| ID | 写入任务 | 作用域 | 启动点 | 现有停止/等待 | 清除后旧响应可能写回 |
|---|---|---|---|---|---|
| W-36 | `ensureCachedAttachment()` 的 Mode 1/2 | 调用方协程（W-14/W-18/W-19/W-23）；`perKeyLocks` + `withContext(ioDispatcher)`（`OneDriveFileManager.kt:359-405`） | 打开/重下载/外部打开/预取 | 仅同 key `Mutex` 串行；无取消句柄；`cancelDownload` 不影响已在执行的本地命中路径 | Mode 1 返回本地镜像文件（`:371-376`）；Mode 2 命中缓存时写 `updateAttachmentCache`/`updateAttachmentLastOpened`/`refreshItemAttachmentFlags`（`:383-395`）并 `updateState(Cached)`（`:397`）。清除后可能把已删文件的路径写回 DB（若行仍在）或把文件重新登记 |
| W-37 | `downloadFromOneDriveLocked()` | 调用方协程 + `activeDownloads[key]` 句柄（`:356,847-848`）；`withContext(IO)`；下载循环检查 `handle.isCancelled` 与 `currentCoroutineContext().ensureActive()`（`OneDriveGraphClient.kt:684-713`） | W-14/W-18/W-19/W-23 → `ensureCachedAttachment` Mode 3 / `redownloadAttachment` | 只有单 key `cancelDownload()`（`:425-432`）能取消；清除流程**不调用**；无批量取消/等待 API | 完成时：`atomicMoveFile(tempPartFile, targetFile)`（`:1096`）在 `files/pdf_cache/<KEY>/` 落文件；`metadataStore.updateAttachmentCache` + `refreshItemAttachmentFlags`（`:1129-1136`）；`updateState(Cached)`（`:1150`）；调用方再写 `_pdfSession`/`_prefetchState`。即使 DB 行已被清，**文件仍会留下** |
| W-38 | `resolveSafMirrorFile()`（SAF 复制） | 调用方协程 + `withContext(IO)`（`:498-614`）；无 `activeDownloads` 句柄 | W-36 Mode 1（`localStorageMirrorPath` 为 `content://`） | **无任何取消路径**；复制循环 `:567-593` 无 `ensureActive`/`isActive`；`cancelDownload` 对此路径无效；释放 SAF 授权也不会中断已打开的 fd（Android 行为，本轮未实测） | 复制完成后 `atomicMoveFile(partFile, targetFile)`（`:584`）、`targetFile.setLastModified`（`:586`）、`metadataStore.updateAttachmentCache` + `refreshItemAttachmentFlags`（`:597-605`）、`PdfCacheEvictor.evictIfNeeded`（`:606-611`）。可在 `clearAllCache()` 之后重新创建 `pdf_cache/<KEY>/<name>` |
| W-39 | `resolveExistingCachedFile()` → `targetedInvalidateCachedFile()` | 调用方协程（`:711-778,800-835`） | W-36 Mode 2 | 无 | 失效时删除缓存文件并清 DB 缓存列（`targetedInvalidateCachedFile`）。只删；但可能在清除后删掉别的旧任务刚写回的文件 |
| W-40 | `cancelDownload()` | 调用线程（`:425-432`） | `MainViewModel.cancelAttachmentDownload`（`:1264`）、`cancelPdfAttachmentSwitch`（`:1125`）、`removeAttachmentCache`（`PdfCacheManager.kt:75`）、`redownloadAttachment`（`:416`） | 需调用方传入 key；无“取消全部” | 只置 `DownloadState.Idle`；被取消的下载在 catch 中清 `.part`（`:1152-1162`），不会写最终文件 |
| W-41 | `downloadStates` 更新 | 服务单例 `MutableStateFlow`（`:353-354`）；`updateState` 在多个线程调用（`:1190-1197`） | W-36/W-37/W-38/W-40 | 无 | 清除后仍保留旧 key 的 `Cached`/`Downloading` 状态；UI 可能显示“已缓存”并尝试打开已删除文件 |

### 3.7 PdfCacheManager：预取与缓存清理

| ID | 写入任务 | 作用域 | 启动点 | 现有停止/等待 | 清除后旧响应可能写回 |
|---|---|---|---|---|---|
| W-42 | `clearAllCache()` | 调用方协程 + `withContext(ioDispatcher)` + `PdfCacheEvictor.evictionMutex`（`PdfCacheManager.kt:112-126`） | `MainViewModel.clearAllCredentials`（`:1524`）、`MainViewModel.clearAllPdfCache`（`:1493`） | 持锁与 LRU/删除串行；**不取消下载/复制**；无“等待下载空闲” | 删除 `pdf_cache/` 子项（`:115-120`）+ `clearAllAttachmentCaches()` + `refreshAllItemAttachmentFlags()`（`:121-122`）。若下载在 `listFiles()` 之后创建目标文件，目录删除会失败或留下文件（见 5.4 S-07） |
| W-43 | `removeAttachmentCache()` | `withContext(IO)` + `evictionMutex`（`:70-110`） | W-21 | 先 `fileService.cancelDownload(safeKey)`（`:75`） | 删除记录路径/整个 key 目录 + `clearAttachmentCache` + `refreshItemAttachmentFlags`（`:102-106`） |
| W-44 | `evictIfNeeded()` | `withContext(IO)` + `evictionMutex`（`:61-68`） | `setCacheLimitBytes`（`MainViewModel.kt:1483`）、下载后（`OneDriveFileManager.kt:1139-1148`） | 与 `clearAllCache` 串行于 `evictionMutex`；但下载的“落文件 + 写 DB”不在锁内 | 可能删除刚被旧任务写回但尚未登记的缓存文件（`PdfCacheEvictor.scanCachedFiles` 基于磁盘扫描）；也可能在清除后删除其他文件 |
| W-45 | `removeStaleCachePaths()` | `withContext(IO)` + `evictionMutex`（`:128-147`） | `ZoteroSyncRepository.onInvalidateCachedFiles`（`ZoteroOdApp.kt:181`；同步删除批次 `ZoteroSyncRepository.kt:328,475`） | 随同步 Job 取消；`cancelAndJoin` 后不会再调用 | 只删指定路径；删除前会校验在 `cacheRootDir` 内（`:134-137`） |
| W-46 | `prefetchCollection()`（服务层） | 调用方协程（W-23） | W-23 | 只靠调用方 Job 取消；循环间 `ensureActive`（`:178-180`） | 见 W-23/W-37/W-38；`getPdfAttachmentsInCollections` 读到的清单可能在清除前已加载，继续按旧清单下载 |

### 3.8 AppPreferences：凭据写入与降级容器

| ID | 写入任务 | 作用域 | 启动点 | 现有停止/等待 | 清除后旧响应可能写回 |
|---|---|---|---|---|---|
| W-47 | 各 secret setter（`zoteroApiKey`、`oneDriveAccessToken/RefreshToken/TokenExpiresAt`、PKCE、`oneDriveSignInAttemptAt`、account email/displayName） | 调用线程；`activeSecretStore.put*`；`zoteroApiKey`/token/account 字段 setter 会 `emitSnapshot()`（`AppPreferences.kt:431-457,557-579`），PKCE 与 `oneDriveSignInAttemptAt` setter 不 emit（`:466-496`） | W-03/W-06/W-30/W-31/W-32/W-13 | 无全局锁；`OneDriveAuthManager` 仅对 token 写回使用 `refreshMutex`（`:437,488`） | 见第 4 节矩阵；`emitSnapshot()` 会让 `settingsFlow` 立刻反映“已登录/有 Key” |
| W-48 | `clearAllSecrets()` | 调用线程（`AppPreferences.kt:716-731`） | `MainViewModel.clearAllCredentials`（`:1523`） | 同步返回；`EncryptedPrefsSecretStore.clearAll()` 用 `apply()`（`:166-168`），不等待磁盘 | 只删；**无回读/失败反馈**；`fallbackActive` 时 `ResilientSecretStore.clearAll()` 不删磁盘容器（`:262-270`） |
| W-49 | `clearOneDriveSession()` / `clearZoteroCredentials()` / `clearTransientPkceState()` | 调用线程（`:673-709`） | `signOut`、`cancelPendingOAuthSession`、账号切换、`clearAllSecrets` 内部 | 同步返回 | 只删；`apply()` 异步 |
| W-50 | `ResilientSecretStore.clearAll()` 与降级 | 调用线程；`fallbackActive` 为 `@Volatile`（`:185-189,262-270`） | 任意 secret 读写抛异常时 `activateFallback`（`:272-282`） | 无 | `fallbackActive=true` 时只清 `memoryFallback`；磁盘 `zotero_od_secure_secrets` 保留密文。若重启后 Keystore 恢复可读，旧 token/Key 可能重新出现（P01 已记录，未实测） |
| W-51 | `EncryptedPrefsSecretStore` / `SharedPrefsGeneralStore` 的 `apply()` | 调用线程（`:147-168,335-365`） | 所有 prefs 写 | 无 | 清除提示可能在磁盘落盘前出现；进程被杀时删除未必持久。需 `commit()` 或回读验证 |
| W-52 | `InMemorySecretStore` | 内存（`:106-136`） | Keystore 初始化失败（`:937-941`）或测试 | `clearAll()` 清两个 map | 保持进程内存；清除后若旧换码写入，会显示“已登录”但重启消失 |
| W-53 | 迁移 `migrateLegacyAccountEmail/DisplayName` | 构造期（`:396-402,737-757`） | `AppPreferences` 单例初始化（`ZoteroOdApp.kt:171-173`） | 无 | 只写加密容器并删旧明文键；若与清除同时发生（冷启动即清除），可能把旧明文邮箱写回加密容器（极窄窗口） |

### 3.9 其他写入：库清理、SAF 授权、外部预览

| ID | 写入任务 | 作用域 | 启动点 | 现有停止/等待 | 清除后旧响应可能写回 |
|---|---|---|---|---|---|
| W-54 | `clearAllLibraryData()` + `walCheckpointTruncate()` + `vacuum()` | `withContext(IO)`（`MainViewModel.kt:1525-1529`）；DAO `@Transaction`（`LibraryDao.kt:1437-1448`） | 清除主流程 | 在同步 join 之后执行；但其他写入方（W-03/W-37/W-38/W-17）仍可能并发 | 只删；`VACUUM`/checkpoint 失败被吞（`AppDatabase.kt:38-43,52-55`），页残留可能未回收；若 `clearAllLibraryData` 抛异常，凭据已清、库未清（部分清除） |
| W-55 | `releasePersistedSafPermissions()` | `withContext(IO)`（`:1518-1520`）；实现 `:1542-1562` | 清除主流程 | 同步执行；但**在停止 SAF 复制之前**执行 | 释放 OS 授权（删除状态）；已打开的 SAF 输入流仍可读，复制可继续（W-38） |
| W-56 | `ExternalPdfOpener.prepareShareableFile()` | 调用方 IO（`ExternalPdfOpener.kt:97-134`） | W-20 | 无取消检查 | 在 `pdf_cache/external_preview/` 写/覆盖预览副本（`:110-133`），并删除该目录其他文件（`:126-131`） |
| W-57 | SAF 文件夹选择 `takePersistableUriPermission` / “取消使用” `releasePersistableUriPermission` | 调用线程（`SettingsScreen.kt:275-288,1281-1293`） | 设置页选择/取消本地文件夹 | 无；清除期间按钮仍可用 | 清除后重新持久化一个 SAF 授权，与“已释放全部文件夹授权”的提示矛盾 |
| W-58 | `clearAllCredentials()` 自身 | `viewModelScope`（`:1503`），无 Job 句柄（用户不能再次触发，因 `_isClearingAllData` 守卫） | 设置页确认对话框（`SettingsScreen.kt:1661-1674`） | 由 `finally` 复位门闩（`:1536-1538`） | 若在 `finally` 之前抛异常：部分清除且无明确失败分类；若 ViewModel 被销毁，`viewModelScope` 取消，`cancelAndJoin` 可能留下部分状态 |

---

## 4. 清除后旧响应写回矩阵

> “当前拦截”一列指现有 `clearAllCredentials()` 是否阻止该写回；“无”表示没有代码路径阻止。

| # | 写回目标（精确字段/位置） | 写入代码 | 触发窗口 | 当前拦截 | 影响 |
|---|---|---|---|---|---|
| R-01 | `oneDriveAccessToken`、`oneDriveRefreshToken`、`oneDriveTokenExpiresAt`、`oneDriveScopeStatus` | `OneDriveAuthManager.kt:440-443` | 换码网络在 `clearAllSecrets()` 之后返回，且 `clientId` 已在清除前读取（`:413`） | **无** | 清除后仍保持 OneDrive 登录；可继续下载 |
| R-02 | `oneDriveAccountDisplayName`、`oneDriveAccountEmail` | `OneDriveAuthManager.kt:448-450` | 资料请求在清除后返回（换码已写回 token） | **无** | PII 重新落加密容器 |
| R-03 | `OneDriveAuthManager._accountState` → `MainViewModel.oneDriveAccount` | `OneDriveAuthManager.kt:454-455`；`ZoteroOdApp.kt:185-190` | 换码/刷新完成后 | **无**（`signOut` 只清一次） | UI 显示“已连接”；`isOneDriveOrMirrorConfigured()` 变 true（`MainViewModel.kt:949-953`） |
| R-04 | `OAuthCallbackStatus.Success` → Snackbar“OneDrive 已连接” | `ZoteroOdApp.kt:278`；`MainViewModel.kt:674-681` | 旧换码完成后 | **无**（清除体范围内 `grep -c oauthCallbackStatus` 输出 `0`） | 用户先看到“已清除全部…”，随后看到“已连接” |
| R-05 | `zoteroApiKey`、`zoteroUserId`、`zoteroUsername`、`zoteroReadOnlyVerified` | `ZoteroSyncRepository.kt:797-800` | Key 验证网络在清除后返回（验证已越过只受 `syncProgress` 约束的入口） | **无**（无 Job 句柄；设置页仍可点验证） | Zotero 凭据复活；可立即同步 |
| R-06 | `parseFailureCounts` | `ZoteroSyncRepository.kt:499,569,792` | 同步/验证在清除后写 | 同步被 join；验证无 | 非敏感但含 item key；可能影响下次同步的隔离计数 |
| R-07 | `files/pdf_cache/<KEY>/<name>.pdf` + `attachments.localCachePath/remoteETag/cachedSizeBytes/lastOpenedAt` | `OneDriveFileManager.kt:1096,1129-1136`（Graph）；`:584,597-605`（SAF） | 下载/复制在 `clearAllCache()` + DB 清空后完成 | **无**（清除不取消 `activeDownloads`，SAF 复制无取消检查） | 文件残留；DB 行若已删则更新 0 行，但文件仍在 `filesDir` 下，违背“已下载 PDF 已删除” |
| R-08 | `pdf_cache/external_preview/<name>.pdf` | `ExternalPdfOpener.kt:110-133` | 外部打开任务在清除后执行复制 | **无**（W-20 无句柄） | 预览副本残留；并可能拉起外部应用 |
| R-09 | `oneDriveClientId`、`oneDrivePkceCodeVerifier`、`oneDriveOAuthState`、`oneDriveOAuthStateCreatedAt` | `OneDriveAuthManager.kt:247-250` | 清除期间/之后点“登录 OneDrive” | **无**（按钮只受 `!oneDriveSignInPending`） | 留下待回调会话；10 分钟内旧/新回调可完成登录 |
| R-10 | `oneDriveClientId`、`oneDriveBasePath`、`localStorageMirrorPath` | `MainViewModel.kt:1431-1433,1439` | 清除期间点“保存”/选文件夹 | **无** | 配置复活；提示“已清除应用 ID/路径”不成立 |
| R-11 | OS SAF 持久授权 | `SettingsScreen.kt:280-283` | 清除期间选文件夹 | **无** | 与“释放全部授权”承诺矛盾 |
| R-12 | `_pdfSession`（阅读器重新打开） | `MainViewModel.kt:1012-1021`（打开）、`:1113-1118`（切换）、`:1237`（重下载） | 打开/切换/重下载响应在 `closePdfReader()` 后 | 打开任务**无**；切换仅在 `progress != null` 时取消 | 清除后阅读器自动重开，指向已删条目/缓存 |
| R-13 | `_zoteroKeyValidation = Success` | `MainViewModel.kt:1345-1352` | Key 验证在清除后成功 | **无** | 设置页显示“Zotero 已连接” |
| R-14 | `_prefetchState` 重新出现 / `_cacheStats` 重算 | `MainViewModel.kt:1299-1311,1533` | 预取在取消后仍回调 | 部分（cancel 但未 join） | 进度 UI 闪回；缓存统计含残留文件 |
| R-15 | `downloadStates` 旧 `Cached` 项 | `OneDriveFileManager.kt:353-354,1190-1197` | 清除后未清 map | **无** | 列表/阅读器显示“已缓存”，点击后才失败 |
| R-16 | `syncProgress` 旧状态 | `ZoteroSyncRepository.kt:564,578-616` | 同步取消/失败后 | 未复位 | 设置页/错误条可能显示旧“上次同步/错误”，与空库不一致 |
| R-17 | `_isClearingAllData=false` + 通用错误 Snackbar | `MainViewModel.kt:1536-1538,191-196` | DB 清除抛异常 | `finally` 必定复位 | 用户不知道“库未清、凭据已清”的部分状态；再次清除可能因 Key 已无而无法同步 |
| R-18 | WAL/空闲页残留 | `AppDatabase.kt:36-56`（`runCatching` 吞错） | checkpoint/VACUUM 与其他写并发失败 | 失败被吞 | 已删内容可能残留在 `-wal`/freelist（secure_delete 只在连接打开时设置，`AppDatabase.kt:164-171`） |
| R-19 | `last_crash.txt` | `SafeCrashRecorder.kt:90,126`（写入）；清除流程不引用 | 任意崩溃/非致命记录 | **无**（清除体范围内 `grep last_crash` 无命中） | 崩溃文件保留路径/堆栈摘要；是否属于“全部数据”需产品决定（H-12） |
| R-20 | `collapsedCollectionKeys`、`pinnedCollectionKeys`、缓存上限、夜间反色、屏幕保护 | `AppPreferences.kt:588-650,716-731` | 用户操作/清除保留 | 有意保留 | 与设置页文案“阅读偏好会保留”一致；但“全部数据”字面不成立，需文案确认（H-12） |

---

## 5. 竞态时间线（静态推断，未实测）

> 以下均为“若在可控挂起点暂停/放行”的推演；没有构造测试、没有运行，故不作为“已复现”结论。

### S-01 同步：清除先 join，安全但有等待成本

1. 用户点“清除全部数据” → `_isClearingAllData=true`。
2. `syncJob.cancelAndJoin()`；同步在 `performSyncLocked` 的某个挂起点收到 `CancellationException`，仓库置 `isRunning=false` 后重抛（`ZoteroSyncRepository.kt:562-565`），不执行最终 `upsertSyncState`（`:513-522`）。
3. 清除继续清库。
**结论**：最终水位不会落在空库上。风险只剩：取消前的批次写入被随后删除；`syncProgress` 残留；若同步正处在不可取消的阻塞段，清除会等待。

### S-02 Key 验证在清除后落盘（高）

1. 用户在清除开始后（或清除进行中）在设置页粘贴 Key 并点“验证并保存”。设置页的 `canChangeApiKey` 只看 `syncProgress.isRunning`（`SettingsScreen.kt:470`），不接收 `isClearingAllData`（`MainScreen.kt:518` 只把它并入 `isSyncing`，而 `SettingsScreen` 只用 `isSyncing` 控制两个清除按钮 `:1593,1667`）。
2. `validateAndSaveZoteroApiKey` 启动无句柄 Job（`MainViewModel.kt:1341`）；`validateAndSaveApiKey` 取 `syncMutex`（`ZoteroSyncRepository.kt:141-143`）。
3. 网络返回后 `fetchAndPersistKeyInfo` 写 `prefs.zoteroApiKey` 等（`:797-800`）。
4. 若此时 `clearAllSecrets()` 已执行，Key 复活；若未执行，随后被清。窗口取决于网络时延。
**结论**：需要在 UI 层禁用验证入口 + 在 ViewModel 跟踪/取消验证 Job；最好在仓库写回前检查“清除代际”。

### S-03 应用级 OAuth 换码在清除后重新登录（高）

1. 回调到达，`OAuthRedirectActivity` 预检通过（`MainActivity.kt:164-189`），`ZoteroOdApplication.submitOAuthCallback` 置 `Processing` 并在 `applicationScope.launch` 执行换码（`ZoteroOdApp.kt:269-293`）。
2. 用户在换码网络期间点“清除全部数据”。清除 `endOneDriveSignInPending()`、`signOut()`、`clearAllSecrets()`、清缓存/库。
3. 换码网络返回，`handleAuthCallbackUrl` 继续：读 clientId（若已被清则失败，见 `:413-422`；若在清除前已读则继续）→ `refreshMutex.withLock` 写 token（`:437-444`）→ 写资料（`:446-452`）→ `_accountState` signed-in（`:454-455`）→ `oauthCallbackStatus=Success`（`ZoteroOdApp.kt:278`）。
4. ViewModel 的 `observeOAuthCallbackResults` 提示“OneDrive 已连接”（`MainViewModel.kt:674-681`）。
**结论**：这是最明确、用户可见的“清除后复活”。必须让换码 Job 可取消 + 在写回前检查会话代际（只取消 Job 不够，因为 `executeTokenRequest` 是阻塞 `execute()`，`withContext` 取消不保证立刻中断块内写）。

### S-04 刷新与 signOut：互斥锁通常安全

1. 下载调用 `getValidAccessToken`/`forceRefreshAccessToken`，在 `refreshMutex` 内读 refresh_token 并发起刷新（`OneDriveAuthManager.kt:488-580`）。
2. 清除调用 `signOut()`，阻塞在 `refreshMutex`（`:602`）。
3. 刷新写 token（`:554-559`）后释放锁；`signOut` 获得锁并 `clearSessionUnlocked()`（`:620-623`）。
**结论**：只要刷新已经持有锁，清除最终会清掉；若 `signOut` 先完成，后续刷新读不到 refresh_token 会失败（`:516-537`）。风险是清除被刷新阻塞最多 30s（`:87`），以及刷新失败分支 `clearSessionUnlocked()` 的删除（不是写回）。

### S-05 Graph 下载在清除后落文件（中高）

1. 打开 PDF → `ensureCachedAttachment` Mode 3 → `downloadFromOneDriveLocked` 创建 `activeDownloads[key]`（`OneDriveFileManager.kt:847-848`）。
2. 清除执行 `clearAllCache()` 删除 `pdf_cache/` 子项、清 DB、`closePdfReader()`；但 `activeOpenAttachmentJobs` 未被取消，`activeDownloads` 也未被取消。
3. 下载循环继续（`handle.isCancelled=false`），完成后 `atomicMoveFile`（`:1096`）重新创建 `pdf_cache/<KEY>/<name>`，写 `updateAttachmentCache`（`:1129-1136`），`updateState(Cached)`（`:1150`）。
4. ViewModel 打开任务继续：`_pdfSession` 重新赋值（`MainViewModel.kt:1012-1021`）、Snackbar/缓存统计。
**结论**：文件残留 + 阅读器重开。若 DB 已清，`updateAttachmentCache` 更新 0 行，但文件不会被 `clearAllCache()` 再删一次。

### S-06 SAF 复制在清除后落文件（中高）

1. `localStorageMirrorPath=content://…`，`ensureCachedAttachment` Mode 1 → `resolveSafMirrorFile`（`OneDriveFileManager.kt:498-614`）。
2. 清除先 `releasePersistedSafPermissions()`（`MainViewModel.kt:1518-1520`），再 `clearAllCache()`。
3. SAF 复制循环没有取消检查（`:567-593`）；已打开的 `inputStream` 继续读，`atomicMoveFile`（`:584`）与 `updateAttachmentCache`（`:597-605`）在清除后完成。
**结论**：复制的文件在清除后出现；`cancelDownload` 对该路径无效，因为 SAF 复制根本不注册 `activeDownloads` 句柄。

### S-07 缓存清理与下载并发（中）

1. `clearAllCache()` 在 `evictionMutex` 内 `listFiles()` 并递归删除（`PdfCacheManager.kt:112-126`）。
2. 下载的“落文件 + 写 DB”不在 `evictionMutex` 内（`OneDriveFileManager.kt:1096-1136`），只有下载后的 LRU 才取锁（`:1139-1148`）。
3. 若目标文件在目录 `listFiles()` 之后、`delete()` 之前创建，目录删除可能失败或留下新文件；若在删除之后创建，目录会被重新 `mkdirs`（`:938-948`）并落文件。
**结论**：`clearAllCache` 的“已清空”是瞬时快照，不是与下载的屏障。

### S-08 预取取消但未 join（中）

1. `activePrefetchJob.cancel()`（`MainViewModel.kt:1511`）把 Job 置为 cancelling。
2. `PdfCacheManager.prefetchCollection` 只在每个附件之间 `ensureActive()`（`PdfCacheManager.kt:178-180`）；当前 `ensureCachedAttachment` 的 Graph 下载会在循环内 `ensureActive`/`handle` 检查（`OneDriveGraphClient.kt:686-713`），通常较快退出；SAF 复制完全无检查（S-06）。
3. 若当前下载已接近完成，可能在观察不到取消前完成落文件；`onProgress` 还可能重写 `_prefetchState`（`MainViewModel.kt:1299-1306`）。
**结论**：需要 `cancelAndJoin` + 服务层“当前附件操作可取消”的保证。

### S-09 清除期间设置写入（中）

1. `saveOneDriveConfig`、`buildOneDriveSignInIntent`、SAF 选择器都不检查 `_isClearingAllData`（`MainViewModel.kt:1430-1462`；`SettingsScreen.kt:275-288,939-963`）。
2. 若写入发生在 `clearAllSecrets()` 之后，`oneDriveClientId/basePath/mirrorPath`、PKCE/state 会留在磁盘；下次启动可能显示“等待浏览器”或直接使用旧配置。
**结论**：入口需要统一门控，而不是只门控两个清除按钮。

### S-10 部分清除（中）

1. `clearAllSecrets()` 成功后，`libraryDao.clearAllLibraryData()` 抛异常（例如并发写导致锁超时）。
2. `finally` 复位 `_isClearingAllData`；`safeCoroutineHandler` 只发通用 Snackbar（`MainViewModel.kt:191-196`）。
3. 结果：凭据/缓存已清，文库仍在；用户无法同步（无 Key），也没有“库未清”的明确提示。
**结论**：需要分步结果与失败上报；DB 清除应放在可重试、可报告的事务边界内。

---

## 6. 建议的停止顺序

> 目标：先冻结入口，再停止所有“会产生旧响应”的任务，最后才清凭据/缓存/库；每一步都有明确的等待条件与失败处理。顺序按“写回危害”排序，而不是按现有代码顺序。

| 步骤 | 动作 | 覆盖的写入任务 | 等待条件 | 失败处理 |
|---|---|---|---|---|
| 0 | 置 `_isClearingAllData=true`，并让 Settings 接收该标志：禁用 Key 输入/验证、OneDrive 保存/登录/退出、SAF 选择/取消、PDF 打开/重下载/预取、缓存清理 | W-03/04/05/06/07/08/09/14/18/19/23 | UI 层所有入口不可点击 | 入口未禁用则不得开始清除（或至少记录“清除期间仍可写入”的风险） |
| 1 | 取消并等待应用级 OAuth 回调：保存 `oauthCallbackJob`，`cancelAndJoin`；复位 `oauthCallbackInFlight` 与 `oauthCallbackStatus` | W-25/26/27/28 | Job 结束；闩为 false；状态 Idle | 取消失败/超时：仍要提升 OneDrive 会话代际（见步骤 5），并提示“登录回调可能仍在处理” |
| 2 | `syncJob?.cancelAndJoin()`（保留现有顺序与注释） | W-01/02/45 | Job 结束；`syncProgress.isRunning=false` | 超时/异常：记录失败，继续后续步骤但标记“同步可能未完全停止” |
| 3 | `activePrefetchJob?.cancelAndJoin()`；服务层确保当前 `ensureCachedAttachment` 可取消（Graph 已有 handle；SAF 需新增取消检查） | W-23/24/38/46 | Job 结束；无活动预取 | 同步骤 2；不得在未停止时清缓存 |
| 4 | 关闭阅读器前先批量取消并 join：`activeOpenAttachmentJobs`（全部）、`activePdfSwitchJob`（无论 `_pdfSwitchProgress` 是否为空）、重下载/外部打开任务（需新增句柄） | W-14/15/16/17/18/19/20 | 所有 Job 结束；`_pdfSwitchProgress=null`；无进行中的 `prepareShareableFile` 复制 | 任一 Job 无法停止：记录并保留其 key，清缓存后重新扫描/删除 |
| 5 | 让 `OneDriveAuthManager` 提升会话代际（generation/epoch）并 `signOut()`；旧换码/刷新在写回前检查代际，不匹配则丢弃结果 | W-30/31/32/33 | `signOut()` 返回；所有在途换码/刷新要么已结束要么被代际判定丢弃 | 若无法实现代际：至少 `cancelAndJoin` 换码 Job，并接受阻塞 `execute()` 的残余窗口 |
| 6 | 停止 `OneDriveFileManager` 全部下载与 SAF 复制：新增 `cancelAllDownloads()` + `awaitIdle()`（`activeDownloads` 为空、`perKeyLocks` 无占用、SAF 复制循环退出） | W-36/37/38/39/40/41 | 无活动下载/复制；`downloadStates` 已清或标记 Idle | 超时：记录仍活动的 key；清缓存时对这些 key 做二次删除 |
| 7 | 释放 SAF 持久授权（在复制停止之后） | W-55/57 | `persistedUriPermissions` 中本应用条目为 0（或记录残留） | 释放失败：记录 URI，提示用户到系统设置撤销 |
| 8 | `prefs.clearAllSecrets()` + 回读验证；对加密容器使用 `commit()` 或 `clearAllAndVerify()`；`fallbackActive` 时也必须删除磁盘容器（失败要上报） | W-47/48/49/50/51/52 | 回读为空；磁盘删除成功（或明确失败） | 删除失败：不要显示“已清除全部”，改为“凭据清除失败”，保留重试入口 |
| 9 | `pdfCache.clearAllCache()`（在下载停止后）→ `libraryDao.clearAllLibraryData()` → `walCheckpointTruncate()` → `vacuum()`；checkpoint/VACUUM 失败要上报 | W-42/43/44/54 | 缓存目录无文件；DB 表为空；checkpoint/VACUUM 结果可查询 | 失败：标记“库未完全清除”，不要复位为完全成功 |
| 10 | 复位 UI：`_pdfSession`、`_prefetchState`、`_zoteroKeyValidation`、`_selectedItemKey`、`_openNoteTarget`、`downloadStates`、`oauthCallbackStatus`、`cacheStats`；`syncProgress` 复位为初始值 | W-13/41/R-03/R-14/R-15/R-16 | 所有流为初始值 | 残留旧状态时在 UI 标注“需重启” |
| 11 | `finally` 复位 `_isClearingAllData`；若任一步失败，显示分步结果而不是单一成功文案 | W-58 | 门闩复位 | 记录失败步骤与可重试入口 |

### 6.1 顺序理由（关键依赖）

- **OAuth 回调必须在 `signOut()` 之前停止**，否则 `signOut` 清完后换码仍会写回（S-03）。
- **下载/SAF 复制必须在 `clearAllCache()` 与 `releasePersistedSafPermissions()` 之前停止**：前者防止清除后落文件（S-05/S-06），后者保证释放授权时没有已打开的复制流（S-06）。
- **预取必须在缓存清理之前 join**，否则当前附件可能越过检查点落文件（S-08）。
- **凭据清除与库清除之间不要插入可产生凭据写入的任务**；现有顺序把 `signOut`/`clearAllSecrets` 放在库清除之前是合理的，但需要先停止所有能写 prefs 的任务（W-03/04/05/06）。
- **DB 清空最后做**：它是“最终裁决”，任何在它之前的残留都会被删；任何在它之后的文件写入都不会被清（因为缓存清理已先执行）。因此缓存清理应紧随“确认无下载”之后、DB 清空之前；若下载无法确认停止，应在 DB 清空后再做一次缓存目录清理。

### 6.2 建议新增/修改的内部接口（仅建议，本轮未实施）

1. `OneDriveAuthService`：`fun beginClearGeneration(): Long` / `suspend fun awaitAuthWorkIdle()`，或在 `handleAuthCallbackUrl`/`getAccessTokenInternal` 写回前比较 `clearGeneration`；写回不匹配则返回“已取消”。
2. `OneDriveFileService`：`fun cancelAllDownloads()`、`suspend fun awaitDownloadsIdle()`；`resolveSafMirrorFile` 的复制循环加 `currentCoroutineContext().ensureActive()` 与 `clearGeneration` 检查。
3. `PdfCacheService`：`suspend fun awaitPrefetchIdle()` 或在 ViewModel 对 `activePrefetchJob` 使用 `cancelAndJoin`。
4. `MainViewModel`：为 Key 验证、重下载、外部打开保存 Job；`closePdfReader()` 无论 `_pdfSwitchProgress` 是否为空都取消 `activePdfSwitchJob`；`clearAllCredentials` 批量取消 `activeOpenAttachmentJobs`。
5. `ZoteroOdApplication`：保存 `oauthCallbackJob: Job?`；`cancelOAuthCallback()` 复位 `oauthCallbackInFlight`、`oauthCallbackStatus`。
6. `AppPreferences`：`fun clearAllSecretsAndVerify(): Result<Unit>`；加密容器用 `commit()`；`fallbackActive` 时删除 `SECRET_PREFS_NAME` 文件并验证。
7. `AppDatabase`：`walCheckpointTruncate()`/`vacuum()` 返回 `Result` 或在失败时记录可显示错误；`clearAllCredentials` 汇总分步结果。
8. `SettingsScreen`：从 `MainScreen` 接收 `isClearingAllData`，统一禁用所有凭据/配置/PDF 入口；不要只把 `isSyncing` 用于两个清除按钮。

---

## 7. 已覆盖与未覆盖

### 7.1 本文已做的只读核对

| 检查 | 命令/方式 | 结果 |
|---|---|---|
| 目标文件行数 | `wc -l` | MainViewModel 1791；ZoteroOdApp 304；OneDriveAuthManager 931；OneDriveFileManager 1335；PdfCacheManager 236；AppPreferences 1024；OneDriveGraphClient 992 |
| 清除入口 | `grep -rn "clearAllCredentials" app/src --include="*.kt"` | 仅 `MainViewModel.kt:1499` 定义、`MainScreen.kt:502` 传入 |
| 清除体未触达的任务 | `sed -n '1499,1540p' MainViewModel.kt \| grep -nE "activeOpenAttachmentJobs\|activePdfSwitchJob\|redownloadAttachment\|openAttachmentExternally\|openFileExternally\|validateAndSave\|oauthCallback\|applicationScope\|activeDownloads\|cancelAll"` | 无输出，退出码 1 |
| 无批量取消 API | `grep -rn "fun cancelAll\|cancelAllDownloads\|awaitIdle\|joinAll" app/src/main/java/io/github/lionelsy/zoteroreader/data/onedrive app/src/main/java/io/github/lionelsy/zoteroreader/domain/Contracts.kt` | 无输出，退出码 1 |
| SAF 复制无取消检查 | `sed -n '559,594p' OneDriveFileManager.kt \| grep -c "ensureActive\|isActive"` | `0`，退出码 1 |
| 打开任务句柄位置 | `grep -n "activeOpenAttachmentJobs" MainViewModel.kt` | `288,997,1029,1030,1262,1263`；清除体不在其中 |
| 切换取消提前返回 | `sed -n '1121,1127p' MainViewModel.kt` | `val switching = _pdfSwitchProgress.value ?: return` |
| 清除体未复位 OAuth 状态 | `sed -n '1499,1540p' MainViewModel.kt \| grep -c "oauthCallbackStatus"` | `0`，退出码 1 |
| 降级 clearAll | `sed -n '262,270p' AppPreferences.kt` | `memoryFallback.clearAll(); if (fallbackActive) return; …` |
| 清除保留的键 | `sed -n '716,731p' AppPreferences.kt \| grep -n "COLLAPSED\|PINNED\|SCREEN_PROTECTION\|last_crash"` | 无输出，退出码 1（这些键不在 clearAllSecrets 的删除列表） |
| 现有清除相关测试 | `grep -rn "clearAllCredentials\|clearAllSecrets\|isClearingAllData" app/src/test` | 仅 `OAuthSessionLifecycleTest.kt:393` 调用 `clearAllSecrets()` 的偏好测试；无 `ClearAllDataFlowTest`/`AppPreferencesClearTest` |
| Git 基线 | `git rev-parse --show-toplevel`、`git rev-parse --short HEAD`、`git status --porcelain -- .` | 仓库根为项目目录；HEAD `8b8a82d`；工作区含 P03 未提交改动 |

### 7.2 未运行/未覆盖

- 未运行 `testDebugUnitTest`、`lintRelease`、`assembleDebug/Release`、任何 Docker/Gradle 命令；因此没有“测试通过”的结论。
- 未构造可控挂起点验证 S-01～S-10；所有竞态为静态推断。
- 未验证 Keystore 运行时降级后重启是否恢复旧密文；未验证 `apply()` 未落盘时进程被杀的行为。
- 未验证 SAF 授权释放后已打开输入流是否继续可读（Android 行为随版本/提供商而异）。
- 未验证 `VACUUM`/WAL checkpoint 在并发写入下的实际失败率。
- 未接触真机/模拟器；没有进程重启、后台任务、Doze、内存压力场景。
- 未检查 `MainScreen`/`ItemListPane`/`LibrarySidebar` 的所有入口是否都能触发上述任务；本文以 `MainViewModel` 的公开函数为入口枚举。
- 未盘点 `NoteWebView` 的 WebView 数据目录、系统分享/FileProvider 临时授权记录、`cacheDir`；本文只覆盖 `filesDir/pdf_cache`、Room、prefs 与 SAF 持久授权。若“清除全部数据”需要覆盖这些位置，应在 P04 另立盘点项。

---

## 8. 与 P01 结论的对应关系

P01 `docs/decisions.md:212-244` 已把 P0-5 判为 open，并列出“未取消 activeOpenAttachmentJobs/activeDownloads、应用级换码无句柄、Key 验证写回、降级容器不删磁盘、未清 last_crash/分组键”等缺口。本文在其基础上补充：

1. **精确到行号的写入目标**（第 3、4 节），可直接作为 P04 各所有者的修改清单。
2. **新增确认**：`cancelPdfAttachmentSwitch()` 在 `_pdfSwitchProgress == null` 时直接 return，导致“切换任务在早期阶段不可取消”；`closePdfReader()` 无法覆盖该窗口（第 3.2 节 W-15/W-16）。
3. **新增确认**：SAF 复制完全没有取消检查，且不注册 `activeDownloads`，因此 `cancelDownload` 对 SAF 路径无效（W-38）。
4. **新增确认**：设置页只把 `isSyncing` 用于两个清除按钮；Key 验证/OneDrive 登录/保存/SAF 选择在清除期间仍可用（S-02/S-09）。
5. **新增确认**：`clearAllSecrets()` 没有任何磁盘回读/失败反馈；`clearAllCache()` 与下载之间没有屏障（S-07）。
6. **建议停止顺序**（第 6 节）与**建议新增接口**（第 6.2 节），供协调员拆分实现与测试。

---

## 9. 需要维护者决定或真机验证的事项（needsHuman）

| ID | 事项 | 为什么需要人 | 建议默认（本轮临时） |
|---|---|---|---|
| H-C1 | “清除全部数据”是否也应删除 `last_crash.txt`、`collapsedCollectionKeys`、`pinnedCollectionKeys`、缓存上限/夜间反色/屏幕保护等本地偏好 | 这是产品语义，不是代码缺陷；P01 H-12 已提出 | 维持现有“阅读偏好保留”，但在设置文案中逐项列出；崩溃日志是否删除需明确 |
| H-C2 | 退出登录/清除是否调用 Microsoft 撤销端点（revoke） | 涉及外部服务与隐私承诺；离线清除无法真正吊销已发出的 token | 本轮只做本地删除；在隐私政策中说明“本地删除不等于服务端吊销” |
| H-C3 | 清除期间是否允许用户继续操作设置页 | 影响 UI 门控范围与可测试性 | 建议全部禁用；需维护者确认交互 |
| H-C4 | 清除后如果部分步骤失败，产品文案与重试入口 | 需要产品/文案决定 | 建议分步报告“凭据/缓存/文库”三项状态，不显示单一成功 |
| H-C5 | 真机验证：进程重启后加密容器为空、SAF 复制中断、Keystore 降级恢复、后台下载/预取被停止 | 无设备/模拟器，无法完成 | 标记未覆盖；P06/P07 补 |
| H-C6 | 真实账号验证：Zotero 换 Key、OneDrive 换账号/换 Client ID、浏览器/粘贴回调在清除后到达 | 需要真实 Zotero Key 与 Azure/OneDrive 账号 | 标记未覆盖；P07 补 |
| H-C7 | 清除语义是否包含“撤销已下载 PDF 的外部预览副本/分享缓存” | 涉及 FileProvider 临时暴露与用户预期 | 建议包含（`pdf_cache/external_preview/` 在缓存目录内）；需确认 |
| H-C8 | 正式修复范围与文件所有权（MainViewModel/App/Auth/Preferences/FileManager） | P04 协调需要，非本盘点可决定 | 按 P01 的 P04 分工；本文只提供清单 |

---

## 10. 证据索引

### 10.1 主要代码位置（本文引用）

| 主题 | 位置 |
|---|---|
| 清除主流程 | `app/src/main/java/io/github/lionelsy/zoteroreader/ui/MainViewModel.kt:1499-1540` |
| 清除门闩与 Job 字段 | `MainViewModel.kt:268,283-288` |
| 同步入口/重试 | `MainViewModel.kt:1363-1408,1418-1428` |
| Key 验证 | `MainViewModel.kt:1331-1361`；`ZoteroSyncRepository.kt:141-211,779-801` |
| 设置保存/登录 | `MainViewModel.kt:1430-1462,1464-1470` |
| PDF 打开/切换/重下载/外部打开 | `MainViewModel.kt:987-1031,1033-1127,1167-1265` |
| 预取 | `MainViewModel.kt:1280-1325`；`PdfCacheManager.kt:149-214` |
| 应用级 OAuth | `ZoteroOdApp.kt:82,215-297`；`MainActivity.kt:134-190` |
| OAuth 换码/刷新/登出 | `OneDriveAuthManager.kt:238-269,312-471,485-623` |
| Graph 下载 | `OneDriveFileManager.kt:843-1188`；`OneDriveGraphClient.kt:627-721` |
| SAF 复制 | `OneDriveFileManager.kt:498-614` |
| 缓存清理 | `PdfCacheManager.kt:61-147` |
| 凭据容器/降级 | `AppPreferences.kt:106-287,431-496,673-731` |
| 库清空/WAL/VACUUM | `LibraryDao.kt:1437-1448`；`AppDatabase.kt:36-56` |
| SAF 授权释放 | `MainViewModel.kt:1542-1562`；`SettingsScreen.kt:275-288,1281-1293` |
| 外部预览复制 | `ExternalPdfOpener.kt:97-134` |
| 设置页门控 | `MainScreen.kt:474,518`；`SettingsScreen.kt:470,649,751,944,1593,1667` |

### 10.2 本轮命令与退出码

| 命令 | 退出码 | 用途 |
|---|---|---|
| `wc -l <7 个源文件>` | 0 | 确认盘点规模 |
| `grep -rn "clearAllCredentials" app/src --include="*.kt"` | 0 | 仅 2 处命中 |
| `sed -n '1499,1540p' MainViewModel.kt \| grep -nE "activeOpenAttachmentJobs\|activePdfSwitchJob\|redownloadAttachment\|openAttachmentExternally\|openFileExternally\|validateAndSave\|oauthCallback\|applicationScope\|activeDownloads\|cancelAll"` | 1 | 证明清除体未触达这些任务 |
| `grep -rn "fun cancelAll\|cancelAllDownloads\|awaitIdle\|joinAll" app/src/main/java/io/github/lionelsy/zoteroreader/data/onedrive app/src/main/java/io/github/lionelsy/zoteroreader/domain/Contracts.kt` | 1 | 证明没有批量停止/等待 API |
| `sed -n '559,594p' OneDriveFileManager.kt \| grep -c "ensureActive\|isActive"` | 1（输出 0） | 证明 SAF 复制循环无取消检查 |
| `grep -n "activeOpenAttachmentJobs" MainViewModel.kt` | 0 | 5 处，清除体不在其中 |
| `sed -n '1121,1127p' MainViewModel.kt` | 0 | 确认 `cancelPdfAttachmentSwitch` 提前 return |
| `sed -n '1499,1540p' MainViewModel.kt \| grep -c "oauthCallbackStatus"` | 1（输出 0） | 证明清除不复位应用级回调状态 |
| `sed -n '262,270p' AppPreferences.kt` | 0 | 确认 `fallbackActive` 时 clearAll 直接返回 |
| `sed -n '716,731p' AppPreferences.kt \| grep -n "COLLAPSED\|PINNED\|SCREEN_PROTECTION\|last_crash"` | 1 | 证明这些键不在清除列表 |
| `grep -rn "clearAllCredentials\|clearAllSecrets\|isClearingAllData" app/src/test` | 0 | 仅 1 处 `clearAllSecrets` 偏好测试，无清除流程测试 |
| `git rev-parse --show-toplevel` / `--short HEAD` / `status --porcelain -- .` | 0 | 基线记录：仓库根为本目录，HEAD `8b8a82d`，工作区含未提交 P03 改动 |

### 10.3 未运行

- 未运行 `bash docker-build.sh …`（本轮禁止 Docker/Gradle）。
- 未运行 `testDebugUnitTest`/`lintRelease`/`assembleRelease`。
- 未运行 `adb`/设备测试/进程重启/Keystore 故障注入。
- 未运行任何真实 Zotero/OneDrive 网络请求。

---

## 11. 变更记录

| 日期 | 阶段 | 变更 | 作者 |
|---|---|---|---|
| 2026-12-03 | P04 | 初始盘点：清除主流程、写入任务清单、写回矩阵、竞态时间线、建议停止顺序、未覆盖项与 needsHuman | P04 清除写入盘点员 |
