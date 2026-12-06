# 附件匹配行为契约（P03 / P0-4）

> **文档状态**：P03 附件契约输出；DC-05 轮次更新了严格名称匹配（R3 词干等价 / R4 仅相似）与多 PDF 快捷选择行为。实现（云端选件、本地缓存、SAF 镜像、阅读器/详情入口）与测试共同引用本文件；它不是发布公告，也不替代测试结论。
> **生成/核对日期**：2026-12-03（DC-05 更新）
> **本轮依据**：只读并修改 `OneDriveGraphClient.kt`、`OneDriveFileManager.kt`、`PdfReaderLogic.kt`、`PdfViewerScreen.kt`、`ItemDetailPane.kt`，以及对应 JVM 测试；另只读 `Contracts.kt`、`LibraryDao.kt`、`LibraryModels.kt`、`MainViewModel.kt`、`SettingsScreen.kt`、`Entities.kt`。
> **本轮约束**：改动了附件选择与 UI 入口代码；**未运行** Docker/Gradle，未运行任何测试；无真机/模拟器。文中“已实现（静态核对）”指源码阅读结论，**不是**运行结果；行号会随代码变动，优先按符号名检索。
> **规范用语**：**必须 / 不得** 是验收条款；**建议** 是方向性说明；**现状** 描述当前代码，不自动等于契约已满足。

---

## 0. 契约的地位与证据等级

1. 本契约规定“给定一个 Zotero 附件，怎样才算找到了**唯一且可证明是它**的文件”，以及匹配失败时**允许和禁止**发生什么。
2. 条款分为三类：
   - **身份/选择规则**（§3、§4、§7）：决定返回哪个文件；
   - **失败语义**（§5、§8）：决定失败时不得留下什么、UI 必须给什么；
   - **缓存与保留行为**（§6、§9）：决定旧缓存能否复用、什么必须保留。
3. 若实现与本文冲突，以本文为验收标准；若本文与 `docs/decisions.md` 冲突，以本文的附件匹配部分为准，并把冲突记入 §13。
4. 本文中的“现状：已实现”只表示**本轮读到的代码路径符合条款**，不表示测试已通过；“现状：未实现/未覆盖”表示代码或测试中未找到对应实现。

---

## 1. 范围、术语与全局不变量

### 1.1 范围

本契约约束以下入口：

- Graph 精确路径：`/Zotero/storage/<附件Key>/<文件名>`（`basePath` 可配置，默认 `Zotero/storage`，见 `AppPreferences.kt:882`）。
- Graph 精确路径 404 后的 `/children` 候选选择。
- 应用私有缓存 `files/pdf_cache/<附件Key>/` 的复用与定向失效（`resolveExistingCachedFile`）。
- 用户只读本地镜像：普通目录（直接文件系统）与 SAF `content://` 树。
- 匹配失败时的 `DownloadState`、缓存副作用、UI 可恢复提示。

不覆盖：Zotero 同步协议本身、OAuth 刷新细节、PDF 渲染、LRU 淘汰算法、下载重试策略（仅要求匹配失败不得触发下载/写缓存）。

### 1.2 术语

| 术语 | 定义 | 代码依据 |
|---|---|---|
| `expectedName` | `attachment.filename.trim()`。只使用 `filename`，**不使用 `title`**。空字符串是合法输入，但不得据此自动选文件。 | `OneDriveFileManager.kt:856`、`OneDriveGraphClient.kt:591` |
| `NFC(s)` | `Normalizer.normalize(s, Normalizer.Form.NFC)`。 | `OneDriveGraphClient.kt:419` |
| `normalize(s)` | `NFC(s.trim()).lowercase(Locale.ROOT)`。只做 NFC、去首尾空白、大小写折叠；**不做**去重音、空白折叠、扩展名剥离、标点替换。 | `OneDriveGraphClient.kt:421` |
| `ext(s)` | 最后一个 `.` 之后的后缀并小写；`.` 在首位、末位或无 `.` 时返回 `null`。 | `OneDriveGraphClient.kt:408-412` |
| `stem(s)` | 去掉最后一个后缀后的部分；无后缀时是整名。 | `OneDriveGraphClient.kt:414-417`、`OneDriveFileManager.kt:51-55` |
| 合格候选 | 非文件夹、名称非空且不以 `.` 开头、`size > 0`、同一数据源内非空 `id` 不重复；PDF 附件还必须是 PDF。 | `OneDriveGraphClient.kt:353-362`、`:403-405` |
| PDF 附件 | `attachment.isPdf()`：`contentType == application/pdf` 或 `filename` 以 `.pdf` 结尾（忽略大小写）。 | `Entities.kt:148-150` |
| 唯一匹配 | 在某一优先级内**恰好一个**候选满足条件；零个表示该优先级不命中，多个表示歧义。 | `OneDriveGraphClient.kt:390-401` |
| 可读缓存文件 | 位于 `cacheRootDir` 内、`exists() && isFile && canRead() && length() > 0`，且不是 `.part`、不以 `.` 开头。 | `OneDriveFileManager.kt:884-887` |
| key 回退名 | `sanitizeLocalFilename` 在 filename 为空/不可用时生成的 `<KEY>.pdf`（非 PDF 为 `<KEY>.bin`）。它只是落盘名，**不是名称依据**。 | `OneDriveGraphClient.kt:162-178`、`OneDriveFileManager.kt:61-64` |

### 1.3 命名关系 `rank(expected, candidate)`

所有数据源（Graph `/children`、SAF、缓存复用）必须使用同一个关系实现：`AttachmentNameMatcher`。但**选择策略与缓存策略不同**：

- `rankForSelection` 是 Graph `/children` 与 SAF 选择器使用的严格关系（R1/R2/R3 可选，R4/NONE 拒绝）；
- 普通本地镜像（E1）仍只接受 R1/R2 的唯一匹配（更严格，不会因 R3/R4 选错）；
- `rankForCache`（`resolveExistingCachedFile` 的旧缓存核对）接受 R1/R2/R3/R4，以保留旧版本已经下载的 stem 包含文件。

rank 取最高命中：

| rank | 名称 | 判定（必须逐条实现） | 可用于自动选择 |
|---|---|---|---|
| `R1` | NFC 精确 | `NFC(expected) == NFC(candidate)`，大小写敏感，不 trim 候选。 | 是（唯一时） |
| `R2` | 规范化唯一 | `normalize(expected) == normalize(candidate)`，且不满足 R1（典型是大小写或首尾空白差异）。 | 是（唯一时） |
| `R3` | 同后缀 + 词干等价 | `ext(expected)` 与 `ext(candidate)` 均非空且忽略大小写相等；两个 `stem` 均非空；`normalize(stemExpected) == normalize(stemCandidate)`，且不满足 R1/R2（典型是词干内空白等格式差异）。 | 是（唯一时） |
| `R4` | 同后缀 + 词干包含 | `ext` 相等；两个 `stem` 非空；`normalize(stemExpected).contains(normalize(stemCandidate))` 或反向包含；且较短词干至少 **2 个 Unicode 码点**（临时安全下限，见 §13）。 | **否**：只属于“相似”，必须 `WRONG_NAME_ONLY` 并显示实际候选名 |
| `NONE` | 无名称依据 | 其他一切情况：后缀不同、词干无包含、空名、只有非 PDF、key 回退名冒充等。 | 否 |

**R3 不是包含**：词干必须规范化后**相等**。`Paper.pdf` 对 `Paper_v2.pdf`、`Paper_补充材料.pdf` 是 R4——有相似性但**没有身份证明**，自动选择必须失败并让 UI 展示实际候选，不得静默打开。

**R4 也不是“看起来像”**：只允许词干子串包含；不允许编辑距离、拼音、标题相似度、文件大小相近、修改时间等模糊推断。较短词干 2 码点下限是为了避免 `a.pdf` 命中 `Paper.pdf`；该下限是临时默认，需维护者确认（§13）。

**重要边界**：`ActualPaper.pdf` 对 `Paper.pdf` 是 R4（`paper` 是 `actualpaper` 的子串），但 R4 只用于展示候选与缓存兼容，不再构成自动选择依据。只有 rank 为 `NONE` 才是完全无关；R4 是“相似但不可证明”。

### 1.4 全局不变量

- **I1 唯一性与可证明性**：自动匹配只能在 R1/R2/R3 的“唯一匹配”时返回文件；歧义、仅 R4 相似、仅错名、仅非 PDF 一律失败。
- **I2 无任意文件**：不得以“最大文件”“第一个文件”“最近修改”“双语标记”等与名称无关的理由兜底；R4 的“唯一/最大相似文件”同样不是名称证明。
- **I3 无错误缓存**：匹配失败不得写 `localCachePath`、`remoteETag`、`cachedSizeBytes`，不得让 `hasCachedPdf` 变为 true，不得留下 `.part`。
- **I4 只读用户目录**：普通镜像与 SAF 镜像只读；不得在用户授权目录内创建、改名、删除任何文件。
- **I5 精确路径优先且终局**：精确路径 200 且是文件即命中；200 但是文件夹是失败；只有 404 才能进入 `/children`。401/403/5xx/解析失败/路径非法不得降级为“猜一个文件”。
- **I6 缓存先核对名称**：复用旧缓存前必须核对缓存文件名与期望文件名；只失效错件，不整目录清空。
- **I7 进度不因匹配失效而丢失**：定向失效只清缓存列，`lastReadPage`、`totalPages` 必须保留。
- **I8 同一语义**：Graph 与 SAF 对同一组候选必须给出相同的选择/失败结果（同一 `AttachmentNameMatcher`）。
- **I9 失败可归因**：失败原因必须能区分歧义、仅错名、仅非 PDF、无候选、缺文件名；不得只给一句泛化“下载失败”。

---

## 2. 入口与预期结果总表

下表是验收的最小集合。ID 供实现注释、测试方法名和 UI 文案引用。**“失败时不得”列是硬约束。**

| ID | 入口 / 触发 | 输入 / 前置 | 预期结果 | 失败时不得 |
|---|---|---|---|---|
| **E0** | `ensureCachedAttachment`，`filename` 为空 | `attachment.filename.trim().isEmpty()` | 跳过精确路径；仍会请求 `/children`，但自动选择返回 `EMPTY_FILENAME` | 不得按后缀/大小选一个 PDF；不得下载；不得写缓存 |
| **E1** | `ensureCachedAttachment` → 普通本地镜像 | `prefs.localStorageMirrorPath` 是非 `content://` 的可读目录 | 先找 `<mirror>/<KEY>/<expectedName>` 精确名；否则只允许 R1/R2 的**唯一**匹配；命中直接返回镜像文件 | 不得按大小/第一个兜底；R1/R2 多候选视为歧义并跳过镜像；不得删除/改名镜像文件；不得把镜像文件登记为可淘汰缓存 |
| **E2** | `ensureCachedAttachment` → SAF 镜像 | `localStorageMirrorPath` 是 `content://` 且持有持久读权限 | 按 §7 与 Graph 同一 rank 选唯一候选，复制到 `pdf_cache/<KEY>/` 后返回 | 权限失效/无唯一候选时返回 null 并保留原因；不得返回任意 SAF 文件；不得在用户目录写入 |
| **E3** | `ensureCachedAttachment` → 旧缓存 | `files/pdf_cache/<KEY>/` 已有记录/默认路径 | 按 §6 先核对文件名、再核对 MD5；命中零网络复用 | 错名或 MD5 不符的单个文件定向失效；不得清空同 key 的匹配文件；不得重置阅读进度 |
| **E4** | `ensureCachedAttachment` → Graph 精确路径 | `expectedName` 非空 | `GET {graph}/v1.0/me/drive/root:/<basePath>/<KEY>/<encodedFilename>` 返回 200 且 `folder == null` → 精确命中并下载 | 200 + folder → `FOLDER_NOT_FILE` 终局失败；404 → 进入 E5；401 → 刷新一次后重试、仍 401 则授权失败；其他状态/解析失败 → 失败且**不**进入 E5 |
| **E5** | Graph 精确路径 404 → `/children` | 同 key 文件夹 | 按 §4 选唯一候选并下载 | 歧义/仅错名/仅非 PDF/无候选/空文件名 → 失败，不下载 |
| **E6** | `redownloadAttachment` | 用户明确重下 | 跳过 E1/E2/E3，直接走 E4/E5；成功后替换缓存 | 与 E4/E5 相同；不得因“已有缓存”跳过 |
| **E7** | `PdfCacheManager.removeStaleCachePaths` | 同步层报告的失效路径 | 只删除 `cacheRootDir` 内的普通文件；删除后修剪空目录 | 目录外路径必须跳过（含 canonical 校验失败）；不得递归删目录 |
| **E8** | `PdfCacheManager.removeAttachmentCache` | 用户显式“清除此附件缓存” | 删除该 key 目录并清缓存列 | 只允许用户显式触发；匹配器内部**不得**调用它来“失效错件” |
| **E9** | `cancelDownload` | 下载进行中 | 取消网络调用、删除 `.part`、状态回 `Idle` | 不得留下最终文件/半成品；不得把状态停在 `Downloading` |
| **E10** | UI 打开/重试失败附件 | `DownloadState.Failed` | 展示 §8 的可恢复提示与动作 | 不得显示“已离线/已缓存”；不得只给一个“去设置”；不得静默 snackbar 后无动作 |

**E4 的“精确命中”定义**：Graph 对该完整路径返回 200 且响应是文件（`folder == null`，`OneDriveGraphClient.kt:768-775`）。精确路径是最高身份依据，**不要求**响应 `name` 与 `expectedName` 逐字相等（OneDrive 大小写保留、大小写不敏感；请求 `paper.pdf` 可能返回 `Paper.pdf` 的同一文件）。响应是 folder 时是失败，不是命中。

**执行顺序**：`ensureCachedAttachment` 固定为 本地镜像 → 旧缓存 → Graph（`OneDriveFileManager.kt:515-546`）。这意味着：即使 Graph 精确路径可用，只要本地镜像或旧缓存有**通过名称核对**的副本，就不会发网络请求。这不是“任意兜底”，因为 E1/E3 各自有名称核对。

---

## 3. 正常路径：精确路径命中

### 3.1 URL 形态

- 精确路径：`{v1BaseUrl}me/drive/root:/{encodedBasePath}/{encodedKey}/{encodedFilename}`（`OneDriveGraphClient.kt:540-551`）。
- 目录：`{v1BaseUrl}me/drive/root:/{encodedBasePath}/{encodedKey}:/children`（`OneDriveGraphClient.kt:553-561`）。
- `basePath` 默认 `Zotero/storage`；编码必须保持 RFC 3986 单段编码，中文/空格/冒号/`#`/`?` 不得裸传。现有测试 `OneDriveGraphClientTest.kt:75-101` 锁定该行为，必须保留。
- `attachmentKey` 必须匹配 `^[A-Za-z0-9_-]{1,64}$`；非法 key 在发请求前失败（`OneDriveGraphClient.kt:83`、`:132-138`；`OneDriveFileManager.kt:504-510`）。
- `filename` 不得含 `/`、`\`、NUL，不得是 `.`/`..`；非法 filename 是终止失败，**不**降级到 `/children`（`OneDriveGraphClient.kt:144-157`、`:593-597`）。

### 3.2 判定顺序

对 `resolveDriveItem`（`OneDriveGraphClient.kt:579-621`）必须按以下顺序：

1. `expectedName` 为空：跳过精确路径，直接构造 `/children` URL；由选择器返回 `EMPTY_FILENAME`（`OneDriveFileManager.kt:856-860`、`OneDriveGraphClient.kt:347-350`）。
2. 精确路径 200 + 文件 → 返回 `Found`；进入下载（`OneDriveGraphClient.kt:760-775`）。
3. 精确路径 200 + folder → `FOLDER_NOT_FILE` 终局失败，**不得**进入 `/children`（`OneDriveGraphClient.kt:603-607`、`:768-772`）。
4. 精确路径 404 → 进入 `/children`（`OneDriveGraphClient.kt:608-609`、`:778`）。
5. 精确路径 401 → `Unauthorized`；由 `OneDriveFileManager` 强制刷新 token 一次并重试整个解析（`OneDriveFileManager.kt:1010-1024`）。
6. 其他状态码 / JSON 解析失败 → `Error` 失败；**不得**进入 `/children`（`OneDriveGraphClient.kt:779-783`、`:763-767`）。
7. 429/503 → 按 `Retry-After`（1..30s，默认 5s）重试一次元数据查询；仍失败则 `Error`（`OneDriveFileManager.kt:1026-1048`、`:1477-1490`）。

### 3.3 精确命中后不得做的事

- 精确路径是网络阶段最高身份依据：一次 200 + 文件即终局，不得再按 `/children` 重选。但本地阶段 E3 先于 E4 执行；若 E3 已按 §6 核对文件名且内容一致，可复用缓存、不发网络请求。两者不矛盾：E3 的复用本身也必须通过名称核对。
- 不得把 folder 当文件下载，也不得对 folder 调用 `/content`。
- 不得把精确路径的 200 响应改写成“按 children 再选一次”；精确路径命中即终局。
- 不得在精确路径 200 后再次比较 `item.name` 并因大小写/空格差异拒绝；名称身份已由路径证明。

---

## 4. 404 后 `/children` 的候选优先级

### 4.1 候选资格（Graph 与 SAF 共用）

一个候选进入选择器前必须同时满足（`OneDriveGraphClient.kt:353-362`）：

1. 不是文件夹（Graph `folder == null`；SAF `mimeType != MIME_TYPE_DIR`）。
2. `name` / `displayName` 非空，且不以 `.` 开头（排除 `.zotero-ft-cache`、`.zotero-reader-state`、`.zotero-sdt-cache`、`.DS_Store` 等）。
3. `size > 0`（零字节文件不可能是可用 PDF；Graph 与 SAF 统一）。
4. PDF 附件：候选必须是 PDF —— `ext(name) == "pdf"` 或 `mimeType == application/pdf`。非 PDF 附件不做此限制。
5. 同一响应内按 Graph item `id` / SAF `docId` 去重；非空 id 重复时只保留一个（空 id 不参与去重）。

不满足者**不得**进入任何优先级，尤其不得进入“最大文件”兜底。

### 4.2 选择算法（必须逐字实现）

实现入口：`AttachmentNameMatcher.selectUnique`（`OneDriveGraphClient.kt`，`rankForSelection`）。算法：

```
selectUnique(expectedName, candidates, requirePdf):
  0. expected = expectedName.trim()
     if expected.isEmpty(): return NoMatch(EMPTY_FILENAME)
  1. eligible = candidates where:
         !isFolder
         && name.isNotBlank()
         && !name.startsWith(".")
         && sizeBytes > 0
         && (id.isBlank() || id 首次出现)
  2. pool = if (requirePdf) eligible.filter(isPdfLike) else eligible
     if pool.isEmpty():
         return NoMatch(
             if (requirePdf && eligible.isNotEmpty()) NON_PDF_ONLY
             else NO_CANDIDATES
         )
  3. r1 = pool where rankForSelection(expected, name) == R1
     if r1.size == 1: return Selected(r1[0])
     if r1.size > 1: return NoMatch(AMBIGUOUS)      // 立即失败，不退到 R2/R3
  4. r2 = pool where rankForSelection(expected, name) == R2
     if r2.size == 1: return Selected(r2[0])
     if r2.size > 1: return NoMatch(AMBIGUOUS)      // 仅大小写不同的双副本也必须失败
  5. r3 = pool where rankForSelection(expected, name) == R3   // 同后缀 + 词干等价
     if r3.size == 1: return Selected(r3[0])
     if r3.size > 1: return NoMatch(AMBIGUOUS)
  6. // R4（词干包含）与 NONE 都不能证明身份；只报告实际候选，绝不按大小挑选。
     return NoMatch(WRONG_NAME_ONLY, candidateNames = pool.map { it.name })
```

`isPdfLike`：`ext(name) == "pdf"` 或 `mimeType.equals("application/pdf", ignoreCase = true)`（`OneDriveGraphClient.kt`，`isPdfLike`）。

**缓存策略单独保留 R4**：`resolveExistingCachedFile` 使用 `rankForCache`，R1/R2/R3/R4 都算名称证据（§6.4）。这不会放宽新选择；它只保证旧版本已下载的 `Paper_v2.pdf` 仍可离线打开，不会被新策略删除或强制重下。

### 4.3 关键规则

- **R1 优先于一切**：R1 命中多个 → 立即 `AMBIGUOUS`，**不得**退到 R2/R3 继续找。
- **R2 只接受规范化后唯一**：两个仅大小写/首尾空白不同的候选也必须失败，不能取第一个。
- **R3 只接受词干等价**：“同后缀 + `normalize(stem)` 相等”的唯一候选才可选；词干包含不属于 R3。
- **R4 永不自动选择**：`Paper.pdf` 对 `Paper_v2.pdf`、`Paper_补充材料.pdf` 只返回 `WRONG_NAME_ONLY`，并把实际候选文件名交给 UI。
- **没有大小兜底**：不得在 R4 集合内选最大、不得按“最接近”/修改时间/响应顺序/双语标记打破并列；R4 一律失败。
- **空文件名不选文件**：`EMPTY_FILENAME` 是失败，不是“按后缀选一个”。

### 4.4 失败分类

`selectUnique` 只返回以下 reason（`OneDriveGraphClient.kt:255-264`）：

| reason | 触发条件 | 用户含义 |
|---|---|---|
| `EMPTY_FILENAME` | `expectedName.trim()` 为空 | 附件没有文件名 |
| `NO_CANDIDATES` | 没有任何合格文件（eligible 为空） | 文件夹为空或只有文件夹/隐藏文件/零字节文件 |
| `NON_PDF_ONLY` | PDF 附件，eligible 非空，但没有任何合格 PDF | 文件夹里没有 PDF |
| `WRONG_NAME_ONLY` | 有合格 PDF，但没有 R1/R2/R3 的唯一命中（全是 R4 相似名或 NONE） | 只找到文件名不匹配/仅有相似名的 PDF；必须显示实际候选名 |
| `AMBIGUOUS` | R1/R2/R3 多候选 | 多个同名/等价文件，无法确定 |

`WRONG_NAME_ONLY` 必须携带实际候选文件名（最多展示 3 个，多余用省略号），供详情失败横幅、阅读器菜单与后续“手动指定”使用；不得只给一句泛化“不匹配”。

### 4.5 必须失败的场景（不得返回任意文件）

| 场景 | 期望 | 禁止 |
|---|---|---|
| `/children` 有两个 NFC 同名文件 | `AMBIGUOUS` | 取第一个 |
| 两个仅大小写不同的文件（`paper.pdf` / `PAPER.pdf`） | `AMBIGUOUS` | 取第一个 |
| 两个同后缀且词干等价的文件（`Paper .pdf` / `Paper .PDF`） | `AMBIGUOUS` | 任取一个 |
| 只有一个 `Paper_v2.pdf`，期望 `Paper.pdf` | `WRONG_NAME_ONLY`，消息含 `Paper_v2.pdf` | 返回 `Paper_v2.pdf`，或因为它是唯一/较大候选就选它 |
| `Paper_v1.pdf`(100B) 与 `Paper_v2.pdf`(200B)，期望 `Paper.pdf` | `WRONG_NAME_ONLY`，列出两个候选 | 按最大选 `Paper_v2.pdf` |
| 只有一个 `Paper_补充材料.pdf`，期望 `Paper.pdf` | `WRONG_NAME_ONLY`，消息含实际候选名 | 静默打开补充材料 |
| 只有一个 `ActualPaper.pdf`，期望 `MissingRenamedPaper.pdf` | `WRONG_NAME_ONLY` | 返回 `ActualPaper.pdf` |
| 只有 `notes.txt`（可见非 PDF） | `NON_PDF_ONLY` | 返回最大的非 PDF |
| 只有 `.zotero-ft-cache`（隐藏文件，被资格过滤） | `NO_CANDIDATES` | 把隐藏文件当 PDF |
| 只有文件夹 | `NO_CANDIDATES` | 把文件夹当文件 |
| `expectedName` 为空 | `EMPTY_FILENAME` | 按后缀/大小选一个 PDF |
| 候选列表为空 | `NO_CANDIDATES` | 继续下载任意 item |
| 只有一个 `.zotero-ft-cache`（9MB）和一个 `Paper.pdf`（1KB） | 选 `Paper.pdf` | 选大隐藏文件 |

“只有错名 PDF”中的“错名”指 **rank 为 R4 或 NONE**；R4 只表示“相似”，同样不得自动选择。R1/R2/R3 的唯一命中才是名称依据。

### 4.6 明确禁止的兜底

以下逻辑不得出现在任何数据源：

- 同后缀直接取最大（没有词干关系也选）；
- 同后缀且词干包含（R4）的唯一候选直接选；
- 任意最大非隐藏文件兜底；
- 双语标记（`isBilingualDual`）优先；
- 重复同名取 `firstOrNull`；
- 按修改时间/响应顺序/大小相近挑选；
- 把 `/children` 的 404 当成“空文件夹”继续下载；
- 把非 PDF 文件改名为 `.pdf` 后返回。

---

## 5. 失败语义

### 5.1 失败原因枚举

`AttachmentMatchFailureReason` 必须保留以下值（`OneDriveGraphClient.kt:255-264`）：

```kotlin
enum class AttachmentMatchFailureReason {
    EMPTY_FILENAME,      // 附件没有 filename
    FOLDER_NOT_FILE,     // 精确路径 200 但响应是 folder
    FOLDER_MISSING,      // /children 404
    NO_CANDIDATES,       // 没有任何合格候选
    WRONG_NAME_ONLY,     // 有 PDF 候选，但没有 R1/R2/R3 唯一命中（R4 相似或 NONE）
    NON_PDF_ONLY,        // PDF 附件没有任何 PDF 候选
    AMBIGUOUS,           // R1/R2/R3 多候选
    INVALID_PATH         // 保留值；当前未在生产路径产生，见 §10
}
```

### 5.2 失败副作用（必须为零）

匹配失败时：

- 不得发起 `/content` 或预签名 URL 下载；不得创建 `.part`。
- 不得调用 `updateAttachmentCache`；`localCachePath`、`remoteETag`、`cachedSizeBytes` 保持原值（若旧缓存被定向失效，则只清该 key 的缓存列，见 §6.6）。
- 不得调用 `refreshItemAttachmentFlags` 把 `hasCachedPdf` 置 true；允许调用以刷新为 false。
- `DownloadState` 必须是 `Failed(attachmentKey, message, isNotFound = true)`（`Contracts.kt:376-380`、`OneDriveFileManager.kt:1052-1056`）。
- 失败消息必须经 `SecretRedactor`/`safeDownloadFailureMessage` 清洗，不得含完整 URL、SAS 参数、Bearer token（`OneDriveFileManager.kt:111-141`、`:1053`）。
- 同一失败在 `ensureCachedAttachment` 的 `Result.failure` 与 `downloadStates` 中必须一致；不得一边失败一边把文件登记为 Cached。
- 不得把失败缓存成“已离线”；下次打开必须重新走完整匹配。

### 5.3 失败到 UI 的映射

| reason | `DownloadState.Failed.isNotFound` | 消息（当前实现，`OneDriveGraphClient.kt:966-990`） | 可恢复动作（§8） |
|---|---|---|---|
| `AMBIGUOUS` | true | `附件匹配失败：文件夹里有多个相近文件，无法确定是哪一个。` | 重新选择 / 改名后重试 / 手动指定 |
| `WRONG_NAME_ONLY` | true | PDF 附件：`附件匹配失败：只找到文件名不匹配的 PDF。实际候选：<name1>、<name2>。`；非 PDF：`附件匹配失败：只找到文件名不匹配的文件。实际候选：…` | 显示实际候选名 / 改名后重试 / 手动指定 / 重新选择 |
| `NON_PDF_ONLY` | true | `附件匹配失败：文件夹里没有 PDF 文件。` | 重新选择 / 手动指定 |
| `EMPTY_FILENAME` | true | `附件匹配失败：附件缺少文件名。` | 重新选择 / 手动指定 |
| `FOLDER_NOT_FILE` | true | `OneDrive 路径指向的是文件夹，不是文件` | 重新选择 |
| `FOLDER_MISSING` | true | `OneDrive 中找不到这个附件所在的文件夹` | 重新选择 |
| `NO_CANDIDATES` | true | `附件匹配失败：文件夹里没有可用文件。` | 重新选择 / 手动指定 |
| 网络/401/5xx/MD5 等 | false | `下载失败` + 清洗后的原因 | 重试 / 去设置（按现有逻辑） |

`isNotFound = true` 只表示“可归因于附件缺失/不匹配”，不得用于网络错误；这样 UI 才能区分“去设置登录”与“处理文件不匹配”。

---

## 6. 本地缓存复用契约（`resolveExistingCachedFile`）

### 6.1 目标

在发起任何网络请求前，判断 `files/pdf_cache/<KEY>/` 中是否已有**属于当前期望文件**的可读副本。旧实现只信任 `dbRow.localCachePath` / `attachment.localCachePath` 并做 MD5，不核对文件名；这会让上一次错件 fallback 缓存的 `ActualPaper.pdf` 在下次打开时被直接复用，形成“错件永久离线”的 P0 缺陷。本契约要求**先核对文件名，再核对 MD5**。

实现入口：`OneDriveFileManager.resolveExistingCachedFile`（`OneDriveFileManager.kt:855-917`），当前为 `internal`，测试可直接调用。

### 6.2 输入与前置条件

- `safeKey` 已通过 `validateAttachmentKey`。
- `expectedName = attachment.filename.trim()`；为空时**直接返回 null**（`OneDriveFileManager.kt:856-860`）。没有名称依据时，任何缓存都可能是旧 fallback 留下的任意文件，不得自动复用。
- `expectedLocalName = sanitizeLocalFilename(expectedName, safeKey, attachment.isPdf())`（`OneDriveFileManager.kt`）。本地名经过非法字符替换、首尾点清理、180 字节截断（`OneDriveGraphClient.kt` `sanitizeLocalFilename`）；直接用原始 filename 逐字比较会把已接受的 R2/R3/R4 缓存文件在下次打开时误判为错件，导致反复重下或删除可用离线副本。
- `expectedMd5 = firstValidMd5(dbRow.md5, attachment.md5)`；只有 32 位十六进制才算有效（`OneDriveFileManager.kt:869`、`:1492-1493`、`:1515-1518`）。

### 6.3 候选来源与顺序

必须按以下顺序检查，先命中即返回（`OneDriveFileManager.kt:871-875`）：

1. `dbRow.localCachePath`（非空白）；
2. `attachment.localCachePath`（非空白）；
3. 确定性默认路径：`File(cacheRootDir, safeKey) / expectedLocalName`。

规则：

- 每个候选先经 `ensureWithinDirectory(cacheRootDir, ...)` canonical 校验；失败只跳过，**永不删除**（`OneDriveFileManager.kt:878-881`）。
- 同一 canonical 文件只处理一次（`OneDriveFileManager.kt:884`），避免失败后再次命中。
- 必须位于 `cacheRootDir/<safeKey>/` 内才可**复用**。位于 cache root 但属于其他 key 的路径视为不可复用：可以清该附件的缓存列，但不得删除文件。当前实现只校验 cache root、未校验 key 目录（见 §10），这是本契约新增的防御性要求。
- 非普通文件、不可读、零字节、`.` 开头、`.part` 一律跳过（`OneDriveFileManager.kt:885-887`）。

### 6.4 名称核对规则

`isCacheNameCompatible(expectedLocalName, cachedName, safeKey)` 必须满足（`OneDriveFileManager.kt:1501-1513`）：

1. 若 `cachedName` 的 `stem` 等于 `safeKey`（忽略大小写），返回 false —— key 回退名不是名称依据（`OneDriveFileManager.kt`，`isKeyFallbackName`）。
2. 否则 `AttachmentNameMatcher.rankForCache(expectedLocalName, cachedName) != NONE` 才可复用；R1/R2/R3/R4 均接受。
   - **R4 只在这里被接受**：这是旧版本选择策略的兼容面。它不会让新下载选择变宽松，也不会因新策略收紧而删除/重下这份旧缓存。
   - 若产品决定不再接受某个旧 rank，必须先提供迁移证据（size/MD5/provenance），不得直接 `targetedInvalidateCachedFile` 删除用户仍可离线阅读的文件。

**顺序硬约束**：名称核对在 MD5 之前（`OneDriveFileManager.kt:890-908`）。即使 MD5 为空（Zotero 未提供），错名文件也不得复用。

**不得**：

- 用 `cachedName == expectedName` 代替 rank（会拒绝合法的 R2/R3/R4 旧缓存）；
- 用 `title` 推导期望名；
- 把 `.part` 当缓存；
- 因为一个候选错名就放弃后面的候选。

### 6.5 算法（必须按顺序）

```
resolveExistingCachedFile(safeKey, attachment):
  expectedName = attachment.filename.trim()
  if expectedName.isEmpty(): return null
  if !cacheRootDir.exists(): return null

  expectedLocalName = sanitizeLocalFilename(expectedName, safeKey, attachment.isPdf())
  dbRow = metadataStore.getAttachmentByKey(safeKey)
  expectedMd5 = firstValidMd5(dbRow?.md5, attachment.md5)

  candidates = canonicalDistinct(
      dbRow?.localCachePath,
      attachment.localCachePath,
      File(cacheRootDir, safeKey) / expectedLocalName
  )
  visited = mutableSetOf<canonicalPath>()

  for path in candidates:
      file = ensureWithinDirectory(cacheRootDir, path) or continue
      if canonical(file) in visited: continue
      if !readableNonEmpty(file): continue
      if file.name.startsWith(".") || file.name.endsWith(".part"): continue
      if !isInsideKeyDir(file, safeKey): continue          // 不可复用，不删除
      if !isCacheNameCompatible(expectedLocalName, file.name, safeKey):
          targetedInvalidate(file, safeKey, attachment)
          continue
      when verifyMd5(file, expectedMd5):
          true  -> return file
          false -> targetedInvalidate(file, safeKey, attachment); continue
          null  -> continue                              // 无法计算 MD5：跳过，不删除
  return null
```

### 6.6 定向失效（只失效错件）

`targetedInvalidateCachedFile(file, safeKey, attachment, reason)` 必须（`OneDriveFileManager.kt:928-973`）：

1. 只删除 `file` 这一个普通文件；删除前再次 `ensureWithinDirectory(cacheRootDir, file)`。
2. 仅在 `file` 位于 `cacheRootDir/<safeKey>/` 内时删除；位于 cache root 内但属于其他 key 目录时**只清本 key 缓存列、绝不删除该文件**；位于 cache root 外时**直接跳过，不删除也不清列**（`OneDriveFileManager.kt:934-959`）。
3. 仅当父目录为空时修剪父目录（`PdfCacheEvictor.pruneEmptyParentDir`，`OneDriveFileManager.kt:436-451`）。
4. 调用 `metadataStore.clearAttachmentCache(safeKey)`；该 DAO 只把 `localCachePath`、`remoteETag`、`cachedSizeBytes` 置空/0（`LibraryDao.kt:805-814`）。
5. 调用 `refreshItemAttachmentFlags(parentItemKey)`，让 `hasCachedPdf` 回到 false（`LibraryDao.kt:934-958`）。
6. 记录 breadcrumb/日志（不带路径中的敏感信息）。

**不得**：

- 调用 `PdfCacheManager.removeAttachmentCache(safeKey)`（它会递归删除整个 `pdf_cache/<KEY>/`，可能连带删除同 key 下匹配的缓存；`PdfCacheManager.kt:78-118`）。
- 调用 `clearAllAttachmentCaches()`、`clearAllCache()`、`deleteRecursively`。
- 删除 key 目录之外的任何文件。
- 重置 `attachment.lastReadPage` / `totalPages`。

### 6.7 保留匹配缓存与阅读进度

- 如果 DB 记录路径是错件、但默认路径是同 key 的正确文件：只删错件，返回正确文件，**零网络**。这就是“保留匹配缓存”（`OneDriveFileManager.kt:871-916`）。
- 如果两个候选都匹配且都通过 MD5：返回顺序中第一个，不删除第二个（避免误删）；后续下载成功后的同 key 清理会处理孤儿（§6.8）。
- 阅读进度是 `attachments.lastReadPage/totalPages`，不属于缓存列。`clearAttachmentCache` 不触碰它们（`LibraryDao.kt:805-814`），因此定向失效不会丢进度。
- **边界**：Zotero 同步在检测到 filename 变化或 MD5 变化时会主动把 `localCachePath` 置空，并在文件名变化时把 `lastReadPage`/`totalPages` 归零（`LibraryDao.kt:1191-1203`）。这是同步层的既有语义，不是本契约能恢复的；本契约只要求“附件匹配器自身不得重置进度”。若要跨改名保留进度，需单独变更同步层，不在 P0-4 范围。

### 6.8 与下载后清理的边界

下载成功后，`OneDriveFileManager` 会：

- 删除 `previousPath`（仅当它位于当前 key 目录且不是目标文件）；
- 扫描当前 key 目录，删除除目标文件外的所有非 `.part` 兄弟文件（`OneDriveFileManager.kt:2740-2746`）；
- 更新 `localCachePath`/`remoteETag`/`cachedSizeBytes`/`lastOpenedAt` 并刷新父条目 flag（`OneDriveFileManager.kt:1313-1322`）。

该清理范围必须限制在 `cacheRootDir/<KEY>/` 内；不得删除其他 key 的缓存或用户镜像。清理兄弟文件是“下载成功后”的动作，不得在匹配失败时执行。

---

## 7. SAF 与 Graph 共用同一语义

### 7.1 必须共用选择器

Graph `/children` 与 SAF 目录必须调用同一个纯函数 `AttachmentNameMatcher.selectUnique`：

- Graph：`selectBestChildOutcome` 把 `GraphDriveItemDto` 转成 `MatchCandidate`，再调用选择器（`OneDriveGraphClient.kt:922-953`）。
- SAF：`selectBestSafChild` 把 `SafChildEntry` 转成 `MatchCandidate`，再调用同一选择器（`OneDriveFileManager.kt:812-842`）。

`MatchCandidate` / `MatchOutcome` 必须保持数据源中立（`OneDriveGraphClient.kt:273-284`）：

```kotlin
data class MatchCandidate(
    val id: String,
    val name: String,
    val sizeBytes: Long,
    val isFolder: Boolean,
    val mimeType: String?
)

sealed interface MatchOutcome {
    data class Selected(val candidate: MatchCandidate) : MatchOutcome
    data class NoMatch(val reason: AttachmentMatchFailureReason) : MatchOutcome
}
```

不得为 SAF 再写一套“NFC/大小写 + 最大 PDF”的独立逻辑；否则语义分叉，违反 I8。

### 7.2 SAF 特有规则

- 只在 `prefs.localStorageMirrorPath` 以 `content://` 开头时启用（`OneDriveFileManager.kt:583-585`）。
- 必须持有该 tree URI 的持久读权限；没有权限时返回 null，并记录权限缺失日志，由 UI 提示“重新选择”（`OneDriveFileManager.kt:650-656`、`SettingsScreen.kt:1379`）。
- 根目录下按 `displayName == safeKey` 且 MIME 为目录查找 key 目录；找不到返回 null（`OneDriveFileManager.kt:658-663`）。
- 子项先转成 `MatchCandidate`；文件夹、空名、`.` 开头、`size <= 0` 由共用选择器过滤（`OneDriveFileManager.kt:665-670`、`OneDriveGraphClient.kt:353-362`）。
- 选中后复制到 `pdf_cache/<KEY>/`，使用 `.part` + 原子移动；复用已存在的 staged 文件时校验 size、mtime、可选 MD5（`OneDriveFileManager.kt:695-738`）。不得在用户 SAF 目录写入/改名/删除。
- 成功后 `remoteETag = "saf:<lastModified>:<size>"`（`OneDriveFileManager.kt:740-755`），保留现状。
- 若 SAF 无唯一候选（歧义/错名/非 PDF），**不得**把任意 SAF 文件交回；Graph 优先模式下返回 null 并保留原因、继续尝试 E3/E4；本地-only 入口（`ensureLocalMirrorAttachment`）抛 `LocalMirrorMatchException`，其消息包含 reason 与实际候选名。若后续 Graph 也失败，最终 UI 消息应优先采用 SAF 的具体原因（歧义/错名/无 PDF），而不是笼统的“下载失败”（跨阶段合并见 §10.1 第 2 条）。

### 7.3 语义一致性验收

同一组候选（只替换数据源）在 Graph 与 SAF 下必须得到相同的 `MatchOutcome`：

| 候选集 | Graph | SAF |
|---|---|---|
| `[OtherBig.pdf, Café_Paper.pdf(NFD)]`，期望 NFC `Café_Paper.pdf` | 选 Café | 选 Café |
| `[paper.pdf, PAPER.pdf]`，期望 `Paper.pdf` | `AMBIGUOUS` | `AMBIGUOUS` |
| `[ActualPaper.pdf]`，期望 `MissingRenamedPaper.pdf` | `WRONG_NAME_ONLY`（候选：ActualPaper.pdf） | `WRONG_NAME_ONLY`（候选：ActualPaper.pdf） |
| `[notes.txt]`，期望 `Paper.pdf` | `NON_PDF_ONLY` | `NON_PDF_ONLY` |
| `[Paper .pdf]`，期望 `Paper.pdf` | 选 Paper .pdf（R3 词干等价） | 选 Paper .pdf（R3） |
| `[Paper_v2.pdf]`，期望 `Paper.pdf` | `WRONG_NAME_ONLY`（候选：Paper_v2.pdf） | `WRONG_NAME_ONLY`（候选：Paper_v2.pdf） |
| `[.zotero-ft-cache, Paper.pdf]` | 选 Paper | 选 Paper |
| `[Paper_v1.pdf 100, Paper_v2.pdf 200]`，期望 `Paper.pdf` | `WRONG_NAME_ONLY`（不得按大小选 v2） | `WRONG_NAME_ONLY` |

### 7.4 失败原因传播（硬要求）

当前 SAF 路径在 `NoMatch` 时只记录日志并返回 null（`OneDriveFileManager.kt:834-840`），随后 `runCatching { resolveSafMirrorFile(...) }.getOrNull()` 把原因吞掉（`OneDriveFileManager.kt:516`）。这会导致：

- SAF 里只有错名 PDF → 继续 Graph；Graph 也失败时，用户只看到 Graph 的 `FOLDER_MISSING` 或泛化“下载失败”，而不是“只找到文件名不匹配的 PDF”；
- SAF 里歧义 → 用户无法知道是歧义，无法采取“手动指定”。

契约要求：SAF 的 `NoMatch.reason` 必须向上传递（至少传给 `OneDriveFileManager` 的失败归因），最终 UI 消息按以下优先级选择：

1. 若 Graph 返回了具体的匹配失败 reason（`AMBIGUOUS`/`WRONG_NAME_ONLY`/`NON_PDF_ONLY`/`NO_CANDIDATES`/`EMPTY_FILENAME`），用 Graph 的；
2. 否则若 SAF 返回了具体 reason，用 SAF 的；
3. 否则用现有的网络/路径错误消息。

实现建议：让 `resolveLocalMirrorFile` 返回 `MirrorResolution`（`Found`/`NotFound(reason)`/`Disabled`），而不是 `File?`；`ensureCachedAttachment` 保存最后一个匹配 reason，供失败映射使用。该改动不得改变成功路径的返回文件。

---

## 8. UI 可恢复提示

### 8.1 展示位置

- 条目详情页的附件卡片：内联失败横幅（`ItemDetailPane.kt:1467-1506`），必须显示标题、原因、期望文件名和动作按钮。
- 从列表/批注直接打开 PDF 的入口：snackbar 只能作为摘要，必须带“处理”动作打开同一个可恢复面板；不得只显示一句消息（现状 `MainViewModel.kt:1960-1978` 对非认证错误只发普通 snackbar）。
- 阅读器内的附件切换失败：保留“切换附件失败”前缀，并附同样的动作。

### 8.2 三个动作（必须同时提供可发现入口）

| 动作 | 行为 | 现有基础 |
|---|---|---|
| **重新选择** | 打开设置并定位到 OneDrive 段；若配置了 SAF 本地镜像，直接触发“重新选择文件夹”的 `OpenDocumentTree` 流程 | `SettingsFocus.ONEDRIVE`、`openSettingsFor`、`SettingsScreen.kt:1458` |
| **改名后重试** | 展示期望文件名与复制按钮；提示用户在 Zotero 桌面端/OneDrive 中把文件改成该名并同步；点击“重试”调用 `redownloadAttachment(attachment)` | `redownloadAttachment` 已存在（`OneDriveFileManager.kt:551-567`） |
| **手动指定** | 请求 `/children` 并把合格候选（名称、大小、修改时间、PDF 标记）列给用户；用户选定后下载该 item，并记录“手动匹配”绑定 | **现状无此 UI/数据模型**，见 §13 |

“手动指定”规则：

- 只允许选择 PDF 候选（PDF 附件）；不得让用户选 folder 或非 PDF。
- 选择后仍要校验可读、非空、可选 MD5；失败则提示并保留原状态。
- 手动匹配按 `attachment.key` 持久化（建议字段 `manualRemoteItemId`、`manualRemoteName`、`manualRemoteETag`，或独立表）；后续打开优先使用它，跳过自动 rank。
- 手动匹配在以下情况失效：同步检测到 filename/version 变化、远端 item 404、用户点“重新匹配”、清除全部数据。
- 手动匹配不得把任意文件写进缓存而不记录来源；`localCachePath` 仍指向真实下载文件。

### 8.3 文案（建议逐字，便于 `UiCopyTest` 断言）

- 歧义：`附件匹配失败：文件夹里有多个相近文件，无法确定是哪一个。`
- 仅错名：`附件匹配失败：只找到文件名不匹配的 PDF。实际候选：<文件名>、…`（非 PDF 附件用“文件”）
- 仅非 PDF：`附件匹配失败：文件夹里没有 PDF 文件。`
- 缺文件名：`附件匹配失败：附件缺少文件名。`
- 通用指引：`请在 Zotero 桌面端或 OneDrive 中确认文件名，或手动指定文件。`
- 动作标签：`重新选择`、`改名后重试`、`手动指定`。
- 期望文件名展示：`期望文件名：<filename>`；filename 为空时显示 `（空）`。

### 8.4 多 PDF 入口（快捷选择 / 双语胶囊）

本条约束 UI 选择入口，防止“第一份异类附件”被当成目标：

1. **主入口必须列出全部 PDF 的真实文件名**：详情页顶部动作在 `pdfAttachments.size >= 2` 时必须打开显式列表；阅读器更多菜单在候选数 ≥2 时必须逐行列名。每行使用 `attachment.filename`（为空时用可识别占位，**不得**用 Zotero `title` 冒充文件名），并标记 `当前`（阅读器会话）/`下载中`/`下载失败`（详情页由宿主 `downloadStates` 提供）/`上次第 N 页`。阅读器桥目前只接收 `switchingAttachmentKey`，所以失败态在详情入口完整展示，阅读器内以当前文档错误覆盖层呈现（见 §13 第 13 条）。
2. **不得用“第一份异类附件”猜目标**：`LibraryModels`/DAO 的排序、预取、缓存命中、双语标记均不得决定打开哪份 PDF。详情页不再保留 `primaryPdf = ... ?: firstOrNull()`。
3. **双语胶囊只在已证明配对时出现**：恰好一份双语 PDF + 恰好一份非双语 PDF，且当前附件是其中一方（`resolveBilingualTargets(...).canToggle == true`）。3 份及以上（原版 + 双语 + 补充材料，或双语 + 两份非双语）一律 `canToggle = false`，显示完整列表。
4. **页码迁移只对已证明配对**：`isProvenBilingualPairSwitch(current, target, candidates)` 为真时才转移页码；切到补充材料/扫描件/其它版次使用 `target.lastReadPage`。
5. **列表徽标与文件级事实**：item 级双语徽标（现状仍为 `UiTerms.PDF_BILINGUAL`，本轮未改 `ItemListPane.kt`）只表示该条目含双语副本；详情附件卡“双语副本”是文件级事实；两者都不表示当前就是配对。

### 8.5 禁止

- 匹配失败时显示“已离线”“已缓存”或绿色缓存标记；`hasCachedPdf` 必须为 false，除非确实存在通过 §6 核对的缓存。
- 只给“去设置”一个动作；附件不匹配不是登录问题，用户需要的是重新选择/改名/手动指定。
- 把完整 OneDrive URL、SAS 参数、内部异常堆栈显示给用户。
- 在失败后自动重试并再次选中同一个错件；重试必须重新走完整匹配。
- 把 `AMBIGUOUS`/`WRONG_NAME_ONLY` 笼统显示成“网络失败”。

---

## 9. 必须保留的现有行为

以下行为与本契约不冲突，实现修改时不得回退。行号为 2026-12-03 快照。

| # | 行为 | 证据 |
|---|---|---|
| P1 | 精确路径与 `/children` 的 RFC 3986 分段编码；中文/空格/冒号正确编码 | `OneDriveGraphClient.kt:92-127`、`:540-561`；`OneDriveGraphClientTest.kt:75-101` |
| P2 | filename 非空时只有精确路径 404 才进入 `/children`；401/其他错误不降级；filename 为空时跳过精确路径，仍请求 children 但不自动选择 | `OneDriveGraphClient.kt:591-620`、`:763-783` |
| P3 | `/children` 过滤 folder、空名、`.` 开头隐藏文件（`.zotero-*`、`.DS_Store`）、零字节文件 | `OneDriveGraphClient.kt:353-362`；`OneDriveGraphClientTest.kt:178-239` |
| P4 | 精确路径 200 但 `folder != null` 是 `FOLDER_NOT_FILE` 终局失败，不进入 `/children` | `OneDriveGraphClient.kt:603-607`、`:768-772` |
| P5 | 401 强制刷新 token 一次并重试整个解析 | `OneDriveFileManager.kt:1010-1024` |
| P6 | 429/503 元数据查询按 `Retry-After`（1..30s，默认 5s）重试一次 | `OneDriveFileManager.kt:1026-1048`、`:1477-1490` |
| P7 | 预签名 URL 仅 HTTPS、公网 FQDN、无凭据；非法则回退 `/content` | `OneDriveGraphClient.kt:635-654`、`:723-742`、`:888-901` |
| P8 | 预签名请求不带 Bearer；跨域重定向剥离 Bearer；禁止 HTTPS→HTTP | `OneDriveGraphClient.kt:53-75`；`OneDriveGraphClientTest.kt:606-648` |
| P9 | 流式 `.part` + 原子移动；失败/取消清理 `.part`；无 Range 续传 | `OneDriveFileManager.kt:1279-1280`、`:1431-1446`、`:1344-1410` |
| P10 | 有有效 MD5 时校验缓存内容；不符则失效重下 | `OneDriveFileManager.kt:896-908`、`:976-981`；`OneDriveGraphClientTest.kt:381-429` |
| P11 | LRU 按 `lastOpenedAt ASC`，保护当前 key；统计排除 `.part` 和隐藏文件 | `PdfCacheEvictor`（`OneDriveFileManager.kt:181-451`）、`PdfCacheManager.kt:58-76` |
| P12 | SAF 严格只读；必须持有持久读权限；不在用户目录写文件 | `OneDriveFileManager.kt:642-758`、`:812-842` |
| P13 | 本地镜像文件不登记为可淘汰缓存（只更新 `lastOpenedAt`） | `OneDriveFileManager.kt:515-520`；`OneDriveGraphClientTest.kt:345-367` |
| P14 | key/filename 路径穿越校验；非法输入发请求前失败 | `OneDriveGraphClient.kt:83-89`、`:132-157`、`:183-191`；`OneDriveGraphClientTest.kt:369-379` |
| P15 | 下载进度合并上报（约 5 次/秒或 512 KiB），支持即时取消 | `OneDriveGraphClient.kt:851-855`、`:698-715`；`OneDriveGraphClientTest.kt:776-801` |
| P16 | 缓存元数据更新 + 父条目 `hasPdfAttachment/hasCachedPdf` 刷新 | `OneDriveFileManager.kt:1313-1322`；`LibraryDao.kt:934-958` |
| P17 | `clearAttachmentCache` 只清缓存列，不动阅读进度 | `LibraryDao.kt:805-814` |
| P18 | 下载成功后清理同 key 目录内旧兄弟文件；范围限制在 cache root | `OneDriveFileManager.kt:2740-2746` |
| P19 | 取消后状态回 Idle；失败状态带 `isNotFound` 区分 | `OneDriveFileManager.kt:1344-1382`、`:1052-1056`；`Contracts.kt:358-381` |
| P20 | 错误消息清洗，不泄露 SAS/URL/token | `OneDriveFileManager.kt:74-104`；`OneDriveGraphClientTest.kt:649-692` |
| P21 | `removeStaleCachePaths` 只删除 cache root 内文件 | `PdfCacheManager.kt:136-155`；`PdfCacheManagerTest.kt:73-82` |
| P22 | `PdfCacheManager.removeAttachmentCache` 是用户显式清除入口，递归删除该 key 目录 | `PdfCacheManager.kt:78-118` |
| P23 | 精确路径命中后本地落盘名使用 `driveItem.name`（保留 OneDrive 大小写），不强制改写成 `attachment.filename` | `OneDriveFileManager.kt:1094-1105` |
| P24 | 缓存复用命中后若 `dbRow.localCachePath` 与命中文件不同，会补写 `updateAttachmentCache` 并刷新 flag | `OneDriveFileManager.kt:526-540` |
| P25 | 旧版 R4/stem 包含缓存继续可复用（`rankForCache`），新选择策略不删除、不强制重下 | `OneDriveFileManager.kt` `isCacheNameCompatible`；`AttachmentNameMatcherStrictTest` |
| P26 | 多 PDF 入口逐行展示真实文件名与当前/下载中/失败状态；只有已证明配对才出现双语胶囊 | `PdfReaderLogic.kt` `buildPdfPickerEntries`/`resolveBilingualTargets`；`PdfViewerScreen.kt`；`ItemDetailPane.kt` |

**说明**：P23/P24 是容易在“名称必须逐字相等”误解下被改坏的行为。精确路径命中时，OneDrive 返回的 `name` 可能只是大小写不同；本地落盘用 `driveItem.name`，下次复用靠 R2 接受，不得因此判为错件。

---

## 10. 实现对照（DC-05 静态核对）

> 本节不是“已完成”声明，而是契约条款与当前代码的逐项对照。按符号名检索；“已实现（静态核对）”指代码路径符合条款，**本轮未运行测试**。

| 契约条款 | 现状 | 证据 | 结论 |
|---|---|---|---|
| §4.2 R1 NFC 精确 | `rankForSelection` 用 NFC 比较，大小写敏感 | `OneDriveGraphClient.kt` `rankForSelection` | 已实现（静态核对） |
| §4.2 R2 规范化唯一 | `normalize` = NFC+trim+lowercase，唯一才选 | `OneDriveGraphClient.kt` `rankForSelection`/`selectUnique` | 已实现（静态核对） |
| §4.2 R3 同后缀+词干等价 | 规范化词干相等，唯一才选；不再有最大兜底 | `OneDriveGraphClient.kt` `rankForSelection`/`selectUnique` | 已实现（静态核对） |
| §4.2 R4 相似仅拒绝 | 词干包含 → `WRONG_NAME_ONLY` + `candidateNames`；无 `maxBy(size)` | `OneDriveGraphClient.kt` `selectUnique`、`MatchOutcome.NoMatch` | 已实现（静态核对） |
| §4.2 歧义失败 | R1/R2/R3 多候选 → `AMBIGUOUS` | `OneDriveGraphClient.kt` `selectByRank` | 已实现（静态核对） |
| §4.1 候选资格 | 过滤 folder/空名/`.` 开头/零字节/重复 id | `OneDriveGraphClient.kt` `selectUnique` | 已实现（静态核对） |
| §4.1 PDF 资格 | `ext == pdf` 或 `mimeType == application/pdf` | `OneDriveGraphClient.kt` `isPdfLike` | 已实现（静态核对） |
| §5 失败原因可区分 | `AttachmentMatchFailureReason` + `matchFailureMessage(candidateNames)` | `OneDriveGraphClient.kt` | Graph 已实现（静态核对） |
| §5.2 失败无缓存/无下载 | NotFound → `FileNotFoundException`，不进入下载；测试断言 2 个请求、无缓存、无 `.part` | `OneDriveFileManager.kt` `downloadFromOneDriveLocked`；`OneDriveGraphClientTest` | 已实现（测试未运行） |
| §6.3 候选顺序 | DB 路径 → attachment 路径 → 默认路径 | `OneDriveFileManager.kt:871-875` | 已实现 |
| §6.3 仅 cache root 校验 | `ensureWithinDirectory(cacheRootDir, ...)`，未要求当前 key 目录 | `OneDriveFileManager.kt:878-881` | **部分实现**：复用可命中其他 key 的同名文件（见 §10.1 第 1 条） |
| §6.4 名称先于 MD5 | `isCacheNameCompatible` 在 `cachedFileMatchesExpectedMd5` 之前 | `OneDriveFileManager.kt` `resolveExistingCachedFile` | 已实现（静态核对） |
| §6.4 旧 R4 缓存保留 | `rankForCache` 接受 R1/R2/R3/R4；收紧选择不删除旧缓存 | `OneDriveFileManager.kt` `isCacheNameCompatible`；`OneDriveFileManagerAttachmentMatchTest` | 已实现（静态核对） |
| §6.4 key 回退名不是依据 | `isKeyFallbackName` → false | `OneDriveFileManager.kt` `isKeyFallbackName` | 已实现（静态核对） |
| §6.6 定向失效 | 只删单文件、限 key 目录、清缓存列、刷新 flag | `OneDriveFileManager.kt:928-973` | 已实现 |
| §6.7 保留进度 | `clearAttachmentCache` 不触碰 `lastReadPage/totalPages` | `LibraryDao.kt:805-814` | 已实现（同步改名另计，见 §6.7 边界） |
| §7.1 SAF 共用选择器 | `selectBestSafChild`/`selectBestSafChildOutcome` 调用 `AttachmentNameMatcher.selectUnique` | `OneDriveFileManager.kt` | 已实现（静态核对） |
| §7.4 SAF 原因传播 | `SafeChildSelection.NoMatch` 携带 reason/candidateNames；本地-only 入口抛 `LocalMirrorMatchException` 并映射为具体消息；Graph 优先模式仍继续 Graph | `OneDriveFileManager.kt`；`OneDriveFileManagerAttachmentMatchTest` | **部分实现**：本地-only 已接线，Graph 同时失败时的跨阶段合并未接线 |
| §8.2 UI 三动作 | 失败横幅显示 reason+实际候选名；仍无“手动指定/改名后重试”的持久化动作 | `ItemDetailPane.kt`；`OneDriveGraphClient.matchFailureMessage` | **部分实现** |
| §8.2 手动匹配持久化 | `AttachmentEntity` 无 manual 字段/表 | `Entities.kt:128-147` | **未实现**（设计待定） |
| §5.1 `INVALID_PATH` | 枚举值存在，但生产路径未产生；非法 filename 走 `GraphResolveResult.Error` | `OneDriveGraphClient.kt:263`、`:593-597`、`:988` | **未使用**（低危） |
| §13 测试覆盖 | 新增 `AttachmentNameMatcherStrictTest`、Graph/SAF/缓存/多 PDF 用例；**本轮未运行 Gradle，结果未验证** | §11、§12 | 已编写，未运行 |

### 10.1 当前代码与契约的已知差异（按优先级）

1. **中（正确性，需异常 DB 路径才触发）**：`resolveExistingCachedFile` 的复用范围只校验 `cacheRootDir`，不校验 `cacheRootDir/<safeKey>/`。若 `localCachePath` 被错误地指向另一个 key 的同名缓存（DB 损坏、手工改库、旧数据迁移），可能把别的附件的文件当作本附件的缓存返回。契约要求“复用必须在本 key 目录内；目录外只清列不删除”。
2. **中（可恢复性）**：SAF `NoMatch` 在本地-only 模式已通过 `LocalMirrorMatchException` 带出 reason/candidateNames；在 Graph 优先模式下 `resolveSafMirrorFile` 仍会继续尝试 Graph，若 Graph 也失败，最终消息仍以 Graph 原因为主。跨阶段合并尚未接线。
3. **中（可恢复性）**：UI 仍未实现“手动指定”持久化；详情页失败横幅会显示 `FAILED` 消息（含实际候选名），但没有候选选择/绑定模型。
4. **低（一致性）**：`INVALID_PATH` 未使用；非法 filename 的用户消息是英文 `Invalid filename segment`，未走 `matchFailureMessage`。
5. **低（测试）**：新增的严格匹配/多 PDF 选择用例已落地源码，但本轮未运行 Gradle，结果未验证，见 §11/§12。

---

## 11. 测试契约（供错件样例员直接落地）

### 11.1 测试类

| 测试类 | 职责 |
|---|---|
| `OneDriveGraphClientTest` | 保留现有编码/下载/认证/安全测试；404 fallback 的 R4 相似名断言改为 `WRONG_NAME_ONLY`；新增 R3 等价/R4 不同大小拒绝用例 |
| `OneDriveFileManagerAttachmentMatchTest` | 旧缓存复用（含 legacy R4）、定向失效、保留匹配缓存与阅读进度、失败无缓存记录、SAF 结构化 refusal |
| `AttachmentNameMatcherStrictTest` | 纯表驱动：R1/R2/R3/R4/NONE、歧义、无最大兜底、候选名消息 |
| `PdfReaderLogicTest` | 已证明双语配对、3 PDF/补充材料、页码迁移边界、多 PDF picker 的真实文件名与状态 |
| `PdfSwitchLifecycleContractTest` | 源码契约：旧 `isBilingualPdf(target) != ...` 启发式必须不存在；多 PDF 入口必须列名 |
| `PdfCacheManagerTest` | 保留 LRU/统计/范围外不删除；新增“定向失效不整目录删除”的对照用例（如需要） |
| `UiCopyTest` / 新增纯映射测试 | §5.3/§8.3 文案与动作映射；不依赖 Compose 渲染 |
| SAF ContentResolver 集成 | 需 Robolectric 或真机；本轮无 androidTest，标记未覆盖（§13） |

### 11.2 最小用例矩阵

“现状覆盖”列是本轮 `grep/find` 的静态结论，**不是运行结果**；“未覆盖”表示没有找到对应测试方法。

| ID | Fixture | 断言 | 现状覆盖 |
|---|---|---|---|
| AM-01 | 精确路径 200 `Paper.pdf` | 成功；只发一次元数据请求；缓存路径正确 | 已有：`OneDriveGraphClientTest.kt:103-176` |
| AM-02 | 精确路径 404；children `[OtherBig.pdf 900k, Café_Paper.pdf NFD]`，期望 NFC `Café_Paper.pdf` | 选 Café；不选大文件 | 已有：`:241-283` |
| AM-03 | children `[Paper.PDF]`，期望 `paper.pdf` | R2 唯一，成功 | 新增：`AttachmentNameMatcherStrictTest.caseOnlyDifference_isR2_andSelectedOnlyWhenUnique` |
| AM-04 | children `[paper.pdf, PAPER.pdf]`，期望 `Paper.pdf` | `AMBIGUOUS`，无下载 | 已有：`OneDriveGraphClientTest` case-only 用例 |
| AM-05 | children `[Attention Is All You Need.pdf 100, Attention Is All You Need (supplement).pdf 200, Other.pdf 999]`，期望前者 | `WRONG_NAME_ONLY`（R4 相似），列出候选，不选 supplement/Other | 新增：`AttachmentNameMatcherStrictTest.twoStemSimilarCandidates...` |
| AM-06 | children `[Paper_v1.pdf 100, Paper_v2.pdf 200]`，期望 `Paper.pdf` | `WRONG_NAME_ONLY`，不得按最大选 v2 | 新增：`AttachmentNameMatcherStrictTest.twoStemSimilarCandidates_areRefusedRegardlessOfSize`、`OneDriveGraphClientTest.primaryPath404_stemSimilarCandidatesOfDifferentSizes...` |
| AM-06b | children `[Paper .pdf]`，期望 `Paper.pdf` | R3 词干等价，成功 | 新增：`OneDriveGraphClientTest.primaryPath404_stemEquivalentName_isStillSelected` |
| AM-07 | children `[ActualPaper.pdf 500]`，期望 `MissingRenamedPaper.pdf` | `WRONG_NAME_ONLY`（消息含候选名）；无 `/content`；无 `.part`；无 `localCachePath` | 已有：`OneDriveGraphClientTest`（消息已更新） |
| AM-08 | children `[notes.txt 1MB, .zotero-ft-cache 9MB]`，期望 `Paper.pdf` | `NON_PDF_ONLY`；不下载 txt | 未覆盖 |
| AM-09 | children `[.zotero-ft-cache 9MB, Paper.pdf 1k]` | 选 Paper | 部分：`:178-239` 过滤了隐藏文件，但结果是错名失败；无“隐藏+正确 PDF”成功用例 |
| AM-10 | 精确路径 200 但 `folder` | `FOLDER_NOT_FILE`；不下载；不请求 children | 未覆盖 |
| AM-11 | 精确路径 401 | 不请求 children；刷新一次后重试 | 未覆盖（现有 401 测试是下载阶段，`:431-500`） |
| AM-12 | children 404 | `FOLDER_MISSING`；不下载 | 未覆盖 |
| AM-13 | children 500 | `Error`；不下载；不误报 not found | 未覆盖 |
| AM-C01 | 缓存 `Paper.pdf`，期望 `Paper.pdf`，MD5 匹配 | 复用；0 网络；`lastReadPage` 不变 | 部分：`:103-176` 第二次调用 0 网络；未断言进度 |
| AM-C02 | 缓存 `paper.pdf`，期望 `Paper.pdf` | R2 复用；0 网络 | 已有：`OneDriveFileManagerAttachmentMatchTest.resolveExistingCachedFile_acceptsR2...` |
| AM-C03 | 缓存 `Paper_v2.pdf`，期望 `Paper.pdf` | **旧 R4 兼容**复用；0 网络；文件不删 | 已有：同名测试中 legacy 部分 |
| AM-C04 | DB 路径 `ActualPaper.pdf`，期望 `MissingRenamedPaper.pdf`，远端有正确文件 | 删除 ActualPaper；清该 key 缓存列；下载正确文件；`lastReadPage` 不变 | 未覆盖 |
| AM-C05 | DB 路径错件 + 默认路径正确件 | 删错件；复用正确件；0 网络 | 已有：`resolveExistingCachedFile_keepsMatchingDefaultCopy...` |
| AM-C06 | 同名 `Paper.pdf`，MD5 不符 | 定向失效并重下 | 已有：`:381-429` |
| AM-C07 | 记录路径在 cache root 外 | 跳过；绝不删除 | 未覆盖（`PdfCacheManagerTest.kt:73-82` 只覆盖 `removeStaleCachePaths`） |
| AM-C08 | 记录路径指向其他 key 的同名缓存 | 不复用；不删除；不得把该路径写回本附件缓存 | 已有：`resolveExistingCachedFile_neverDeletesOrReusesAFileFromAnotherAttachmentKeyDirectory` |
| AM-S01 | SAF `[ActualPaper.pdf]`，期望 `MissingRenamedPaper.pdf` | 不返回任意文件；`SafeChildSelection.NoMatch(WRONG_NAME_ONLY)`；继续 Graph | 已有：`selectBestSafChild_wrongNamedPdfOnly...` |
| AM-S02 | SAF `[Paper_v2.pdf]`，期望 `Paper.pdf` | 与 Graph 相同：拒绝并列出 Paper_v2.pdf | 已有：`selectBestSafChild_stemSimilarPdfOnly...` |
| AM-S03 | SAF `[paper.pdf, PAPER.pdf]`，期望 `Paper.pdf` | `AMBIGUOUS` | 已有：`selectBestSafChild_duplicateCaseOrNfcEquivalentNames...` |
| AM-U01 | 每个 reason | 标题/指引/动作映射符合 §5.3/§8.3 | 部分：`AttachmentNameMatcherStrictTest.failureMessage_namesTheActualCandidates` |
| AM-N01 | 任一匹配失败 | `DownloadState.Failed(isNotFound=true)`；`hasCachedPdf=false`；无 `.part`；无缓存记录 | 已有：`assertNameMatchFailedWithoutDownload` |

### 11.3 负例必须同时断言

每个“必须失败”的用例至少断言四件事，不能只断言 `Result.isFailure`：

1. 返回值不是错件（`Result.getOrNull()` 为 null 或抛出 `FileNotFoundException`，消息含具体 reason 与实际候选名）；
2. 没有发起 `/content` 或预签名下载请求（`server.requestCount` 精确等于元数据请求数）；
3. 没有新缓存记录（`localCachePath` 为 null、`cachedSizeBytes == 0`），没有 `.part`；
4. `DownloadState.Failed.isNotFound == true`，且父条目 `hasCachedPdf == false`（若测试能访问 flag）。

### 11.4 多 PDF / 双语配对用例（DC-05）

| ID | Fixture | 断言 | 现状 |
|---|---|---|---|
| MP-01 | 原版 + 双语 + 补充材料，current 分别为三者 | `resolveBilingualTargets(...).canToggle == false`；不出现单一配对目标 | 新增：`PdfReaderLogicTest.resolveBilingualTargets_originalPlusBilingualPlusSupplement_hasNoPair` |
| MP-02 | 双语 + 2 份非双语 | 同上（无法证明哪份是原版） | 新增：`resolveBilingualTargets_bilingualPlusTwoOrdinaryPdfs_hasNoPair` |
| MP-03 | 原版 + 双语 | `canToggle == true`；`isProvenBilingualPairSwitch` 双向为真 | 新增：`PdfReaderLogicTest.resolveBilingualTargets_exactlyOneEach_isTheOnlyPair`、`isProvenBilingualPairSwitch...` |
| MP-04 | 原版 + 双语 + 补充材料，切到补充材料 | 不迁移页码，使用 `target.lastReadPage` | 新增：`isProvenBilingualPairSwitch_onlyAllowsTheTwoProvenSides` + 源码契约 |
| MP-05 | 3 份 PDF，其中一份下载中、一份失败 | picker 列出全部真实文件名，标当前/下载中/下载失败 | 新增：`PdfReaderLogicTest.buildPdfPickerEntries_listsEveryRealFilenameWithItsOwnState` |
| MP-06 | filename 为空但有 title | picker 不得用 title 冒充文件名 | 新增：`buildPdfPickerEntries_neverUsesTitleAsTheFilename` |

### 11.5 可测试性

以下成员已是 `internal`，JVM 测试可直接调用，不需要 MockWebServer：

- `AttachmentNameMatcher.selectUnique` / `rankForSelection` / `rankForCache`；
- `OneDriveGraphClient.selectBestChildOutcome`；
- `OneDriveFileManager.selectBestSafChild` / `selectBestSafChildOutcome`；
- `OneDriveFileManager.resolveExistingCachedFile`；
- `OneDriveFileManager.isCacheNameCompatible`；
- `OneDriveFileManager.computeFileMd5Hex`；
- `PdfReaderLogic.resolveBilingualTargets` / `isProvenBilingualPairSwitch` / `buildPdfPickerEntries`。

建议把 `AttachmentNameMatcher` 的 R1/R2/R3/R4/NONE/歧义/空集做成表驱动测试；把 SAF 的端到端 ContentResolver 行为留给设备剧本（§13）。

---

## 12. 验收命令与未执行事项

`docs/decisions.md:200-206` 指定的命令：

```bash
bash docker-build.sh :app:testDebugUnitTest \
  --tests 'io.github.lionelsy.zoteroreader.data.onedrive.OneDriveGraphClientTest' \
  --tests 'io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManagerAttachmentMatchTest' \
  --tests 'io.github.lionelsy.zoteroreader.data.zotero.ZoteroSyncRepositoryTest' \
  --tests 'io.github.lionelsy.zoteroreader.ui.SyncRetryFlowTest'
```

**本轮未运行**：未执行 Gradle/Docker，未执行上述命令；因此下列编号用例（含新增的 `AttachmentNameMatcherStrictTest`、`PdfReaderLogicTest` 多 PDF 用例）**均未运行**，不构成测试通过结论。

**本轮实际执行的静态检查**（2026-12-03，均在本轮执行）：

- `grep -rn "isBilingualPdf(target) != isBilingualPdf(currentAttachment)" app/src/main`：应为空（旧启发式已删除）；
- `grep -rn "rankForSelection\|rankForCache\|selectBestSafChildOutcome\|buildPdfPickerEntries" app/src/main app/src/test`：应能看到新实现与测试引用；
- `grep -rn "attachment.isBilingualDual" app/src/main/java/io/github/lionelsy/zoteroreader/ui/detail/ItemDetailPane.kt`：应为空（详情卡片改用 `isBilingualPdf`）；
- `grep -rn "maxOf { it.sizeBytes }\|maxBy.*sizeBytes" app/src/main/java/io/github/lionelsy/zoteroreader/data/onedrive`：不应再出现在选择器内。

因此：本契约的“现状”均为源码阅读结论，不是测试结论；任何“已实现（静态核对）”都不等于“已验证”。

---

## 13. 维护者待决（needsHuman）

以下事项只有维护者/真机/真实账号能定；本轮采用临时默认，不阻塞契约落地，但实现前应确认。

1. **R4 词干包含的去留**：本轮已把“词干包含”降级为仅展示/缓存兼容的 R4，不再自动选择；`Paper.pdf` 对 `Paper_v2.pdf` 会失败并显示候选。若维护者希望重新允许“版本名自动选择”，必须显式修改 §1.3/§4.2 并恢复专门的唯一性/歧义测试；不得以“唯一候选”为由静默恢复。
2. **R4 的缓存兼容期限**：`rankForCache` 暂时接受旧 R4 缓存以保持离线可读。若未来要停止兼容，需要迁移证据（size/MD5/provenance）并保留 `targetedInvalidate` 之外的保留路径；不得因选择收紧直接删缓存。
3. **零字节候选**：临时默认 Graph 与 SAF 统一 `size > 0`。若维护者认为零字节文件仍应允许按 R1/R2 精确名命中，可改为“零字节只允许 R1/R2”，不得参与 R3/R4。
4. **双语标记优先级**：自动选名已完全不使用 `isBilingualDual`；配对只由 `resolveBilingualTargets` 的“恰好一份双语 + 恰好一份普通”证明。若维护者认为双语版必须优先于同名普通版，需要单独设计并补歧义测试。
5. **跨 key 缓存复用**：本契约新增“复用候选必须位于 `cacheRootDir/<safeKey>/`”的防御性要求（§6.3）。需确认历史数据中没有合法的跨 key `localCachePath`；若有，迁移方案需维护者决定。
6. **“手动指定”的持久化模型**：临时默认在 `AttachmentEntity` 增加 `manualRemoteItemId/manualRemoteName/manualRemoteETag`（或独立表），按 filename/version 变化失效；是否接受新增 schema 需维护者确认。
7. **“重新选择”落点**：临时默认打开设置 OneDrive 段；若配置 SAF 镜像则触发现有 `OpenDocumentTree` 重新选文件夹；是否新增 `SettingsFocus.LOCAL_MIRROR` 由实现决定。
8. **SAF 端到端验证**：无 androidTest/真机，ContentResolver 的真实行为（权限撤销、文档提供器差异、`COLUMN_SIZE` 缺失）未覆盖；需设备剧本补验。
9. **SAF 失败原因合并**：`selectBestSafChildOutcome` 已返回 reason/candidateNames，本地-only 入口通过 `LocalMirrorMatchException` 显示；Graph 优先模式下 `resolveSafMirrorFile` 仍继续 Graph，若 Graph 也失败，跨阶段原因合并需要改调用链，需确认归属角色。
10. **旧测试改写责任**：`OneDriveGraphClientTest` / `OneDriveFileManagerAttachmentMatchTest` 中旧的 R3 选中断言已按新契约改为 `WRONG_NAME_ONLY`；新增用例见 §11.4。**不得删除安全/只读断言，不得 `@Ignore`。**
11. **`docs/decisions.md:210` 状态陈旧**：该行仍写“现有 220 项中的相关断言仍把错件当成功”，但相关断言已改为 `WRONG_NAME_ONLY` 负例；需文档所有者更新。
12. **`INVALID_PATH` 的去留**：枚举值当前未产生；是删除，还是让非法 filename/key 走 `INVALID_PATH` 并映射到中文消息，需实现者决定（低危）。
13. **多 PDF 快捷选择的目标形态**：本轮选择“详情页 + 阅读器菜单完整列名 + 状态”，没有新增独立选择弹层；若维护者要求“点主按钮直接弹全屏选择器”，需在 Compose 层另开用例，但不得恢复单一猜测目标。阅读器桥目前未接收宿主 `downloadStates`，因此“失败”标记在详情入口完整、在阅读器菜单只覆盖当前/下载中/上次页；如需阅读器内标记兄弟附件失败，需要扩展 `EmbeddedPdfReaderScreen` 参数（不在本轮可编辑清单内）。`MainScreen.kt` 的切换浮层仍保留 `另一个 PDF` 占位文案（不在本轮可编辑清单内），它只描述正在切换的目标，不参与选择。
14. **发布相关临时默认（本轮沿用，不影响附件契约）**：LICENSE 暂定 Apache-2.0；保留现有应用名与 `applicationId=io.github.lionelsy.zoteroreader`；首发按 GitHub Releases 草稿准备，不推送不发布；隐私政策暂不部署公网 URL，应用内展示本地文本；OneDrive 继续使用用户自填 Azure Client ID，公共 Client ID 延期；release 签名本轮只用临时演练证书，正式 keystore 由维护者提供；无真机/模拟器，设备项标记未覆盖；不提交 F-Droid/Play，不创建远端 tag。

---

## 附：一句话记忆

**精确路径 200 是终局；404 才看 children；children 只认 R1 唯一、R2 唯一、R3 同后缀词干等价的唯一者；R4 词干相似一律 WRONG_NAME_ONLY 并显示实际候选，绝不按最大兜底；歧义/错名/非 PDF 一律失败；缓存先比名字再比 MD5，旧 R4 缓存仍可离线复用，只删错件，不丢进度；SAF 与 Graph 同一选择器；多 PDF 入口逐行列出真实文件名与状态，只有已证明的“一份双语 + 一份普通”才出现双语快捷配对。**
