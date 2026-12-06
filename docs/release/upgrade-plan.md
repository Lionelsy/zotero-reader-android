# 同签名原位升级演练计划：1.0.1（首次发布）

> **状态**：剧本与检查项已写完并做了主机侧自测；**本轮没有真机/模拟器，没有执行任何 `adb install`、`adb install -r`、`adb uninstall`、数据快照或 UI 核对**。所有设备项一律 **notCovered**。
> **角色**：P07 升级演练员。
> **日期**：2026-12-03。
> **证据边界**：本文件只读源码、构建配置、现有产物与文档，并实际运行了 `bash -n`、脚本的 `--list` / `--plan` / `--preflight` / 无设备 `--run` 分支，以及一个合成 SQLite 数据库的摘要解析测试。**没有**运行 Docker、Gradle、`adb`、`aapt`、`apksigner`、`apkanalyzer`、`zipalign`；宿主这些工具均不存在（`command -v` 退出码 1，见 §8；2026-12-05 复核仍然如此）。
> **结论口径**：本文件是**执行计划与失败判据**，不是通过记录。它不证明同签名升级可用、不证明数据保留、不证明旧 Debug 用户风险已消除、不证明正式签名或可分发。
> **2026-12-04 更新**：包名已变更为 `io.github.lionelsy.zoteroreader`（`docs/decisions.md` D-16）。本文中的包名与包路径已按新包名机械替换；同签名升级演练应使用新包名的构建，改名前的构建不参与升级链。
> **2026-12-05 更新（事实基线）**：版本是 `1.0.1` / versionCode 2，仍未发布、没有 tag；`dist/` 里没有演练签名包；演练证书不在仓库内，由维护者保管；通过仓库规定的 Docker 入口，本地签名 release 目前做不出来（`docs/releasing.md` §5.3 第 6 条）；设置页已有「配置备份」，可导出/导入凭据与偏好（文库、阅读进度、PDF、本地文件夹授权不在备份里）。§1、§2、§3、§5.5、§7、§9、§10 已按这些现状改写；§8 是 2026-12-03 的执行记录，其中引用的 APK 已不存在，命令现在不能照抄复跑。
> **临时默认**（沿用本轮）：`applicationId=io.github.lionelsy.zoteroreader`、应用名 `Zotero Reader` 不变；release 只用演练证书（不在仓库内，需要时由维护者提供）；首发只准备 GitHub Releases 草稿，不推送不发布；不提交 F-Droid/Play；不创建远端 tag；无设备项标记未覆盖。

---

## 0. 一句话结论

| 项 | 结果 | 依据 |
|---|---|---|
| 演练脚本 | 新增 `scripts/upgrade-rehearsal.sh`（`bash -n` exit 0） | §8 |
| 本轮设备执行 | **0**；无 adb、无真机/模拟器 | §8 |
| 设备用例 | `UPG-01`、`UPG-02`、`DBG-01`、`DBG-02` 全部 **notCovered** | 脚本 `--run` 无设备分支，exit 3 |
| 主机预检 | `PRE-01` **notCovered**：宿主缺 `aapt`/`apksigner`，无法读包元数据/签名 | `--preflight` exit 3 |
| 升级门 | **仍开放**；同签名升级与数据保留没有设备证据 | 全文 |
| 真实首次升级（2→3） | **未演练**；首次发布没有“上一版”，需临时 worktree 的内部演练包 | §3 |

---

## 1. 事实基线（只读源码/文档）

| 项 | 值 | 证据 |
|---|---|---|
| `applicationId` / `namespace` | `io.github.lionelsy.zoteroreader` | `app/build.gradle.kts:73,77` |
| `versionCode` / `versionName` | `2` / `1.0.1`（未发布，没有 tag） | `version.properties:4-5` |
| `minSdk` / `targetSdk` / `compileSdk` | `26` / `35` / `35` | `app/build.gradle.kts:74,78-79` |
| release 构建类型 | 可选 `signingConfigs.release`，由根目录 `keystore.properties` 启用；该文件不在仓库里，所以 `assembleRelease` 现在只产未签名包。构建统一走 Docker，而容器看不到仓库外的 keystore，本地签名 release 目前做不出来 | `app/build.gradle.kts:35-70,86-102`；`docs/releasing.md` §5.3 第 6 条 |
| 演练候选 | **没有现成的演练签名包**：`dist/` 里没有任何 APK；演练证书不在仓库内，由维护者保管 | `ls dist/`；`docs/releasing.md` §5.2 |
| Room DB | `zotero_od.db`，schema `version=3`，迁移 1→2、2→3 | `app/src/main/java/io/github/lionelsy/zoteroreader/data/db/AppDatabase.kt:24,59,68,108,162` |
| 破坏性迁移 | 没有启用 `fallbackToDestructiveMigration`（源码注释写明刻意禁用，单元测试会检查源码里没有它），未来升级必须追加已测迁移 | `AppDatabase.kt:157,162-183`；`app/src/test/java/io/github/lionelsy/zoteroreader/data/db/LibraryDatabaseAndQueryStressTest.kt:820-822` |
| 已读状态 | `items.isRead`、`items.lastReadAt` | `app/src/main/java/io/github/lionelsy/zoteroreader/data/db/Entities.kt:58-59`；`LibraryDao.kt:929-937`（`markItemRead`） |
| 阅读页码 | `attachments.lastReadPage`（0-based）、`totalPages` | `Entities.kt:143-144`；`LibraryDao.kt:804-818`（`updateReadProgress`） |
| 离线 PDF 指针 | `attachments.localCachePath` | `Entities.kt:139,152` |
| 离线 PDF 目录 | `files/pdf_cache/`（`PDF_CACHE_DIR_NAME="pdf_cache"`） | `app/src/main/java/io/github/lionelsy/zoteroreader/domain/Contracts.kt:125`；`PdfCacheManager.kt:234` |
| 凭据/偏好 | `zotero_od_secure_secrets`（EncryptedSharedPreferences）、`zotero_od_general_prefs` | `app/src/main/java/io/github/lionelsy/zoteroreader/data/prefs/AppPreferences.kt:1112-1113` |
| 备份/迁移 | `allowBackup=false`、`fullBackupContent=false`，data-extraction 全域排除 | `app/src/main/AndroidManifest.xml` 的 `<application>`；`app/src/main/res/xml/data_extraction_rules.xml:6-19` |
| 配置备份 | 设置页「配置备份（重装 / 换机）」可导出/导入 Zotero Key、OneDrive 登录与阅读偏好；文库、阅读进度、PDF、SAF 授权不在备份里 | `app/src/main/java/io/github/lionelsy/zoteroreader/data/backup/ConfigBackup.kt:182-208`；`docs/releasing.md` §7 |
| 现有 Debug 包 | `app/build/outputs/apk/debug/app-debug.apk`，debug 证书，大小与哈希随每次构建变化 | `app/build.gradle.kts:108-110`（`debug` 构建类型）；`docker-build.sh:67-68` |
| Debug 签名卷 | `zoterood-android-debug-home` 保存 debug 私钥；删除会让后续 debug 包换证书 | `docker-build.sh:7-11,61,74-75` |

### 1.1 为什么“同签名”是硬条件

`adb install -r` 保留数据必须同时满足（`docs/releasing.md` §6.1）：

1. `applicationId` 相同；
2. 签名证书相同（同一 keystore + 同一 alias）；
3. 新包 `versionCode` ≥ 已安装值；
4. 不是 `debuggable` 与正式包混装。

缺任一条，Android 拒绝安装或要求卸载。**卸载会删除应用私有数据**（见 §7）。

---

## 2. 升级矩阵（本项目的具体化）

| 已安装 → 新包 | 预期结果 | 本地数据 | 本项目适用性 |
|---|---|---|---|
| Debug（debug 证书）→ 候选（演练/正式证书） | `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 必须卸载；卸载前可用配置备份保住凭据与偏好，其余丢失（§7.1） | **DBG-01 验证** |
| 内部演练基线（证书 X，VC=2）→ 内部演练候选（证书 X，VC=3） | `adb install -r` 成功 | 保留 | **UPG-01 验证** |
| 候选（VC=3）→ 旧基线（VC=2） | `INSTALL_FAILED_VERSION_DOWNGRADE` | 不允许；不要用 `-d` 绕过 | 脚本 F2 在安装前拒绝 |
| 演练签名包（VC=2）→ 同证书 VC=2 基线 | 同版本覆盖，成功但**不是升级** | 保留 | 脚本不覆盖；见 §3.3 |
| 演练签名包（VC=2）→ 更低 versionCode（含 0） | 不作为演练路径；`versionCode=0` 的合法性未验证 | — | 方案 A/B 改用 VC=3 候选，避免依赖此假设 |

> debug 包用的是 Docker 卷 `zoterood-android-debug-home` 里的 debug 密钥（`docker-build.sh:7-11,61`），与任何演练/正式证书都不同（`docs/releasing.md` §6.2）。**Debug 用户不存在原位升级到候选包的路径**；卸载前能保留什么见 §7。

---

## 3. 首次发布没有“上一版”：三种包准备方案

仓库 `versionCode=2`（`version.properties:4`），没有已发布版本。要演练“安装上一版 → 原位升到候选”，必须准备两个**同包名、同签名、versionCode 递增**的包。发布仓库的 `version.properties` **不得**为演练而改（`docs/releasing.md` §2.3）。

### 3.1 方案 A（推荐，可自动取证）：同 debug 证书的两个内部演练包

- 在**临时 worktree** 里构建两个 **debug** 包：基线 `versionCode=2`、候选 `versionCode=3`；
- 两次构建都通过 `docker-build.sh`，共用 Docker 卷 `zoterood-android-debug-home` 里的同一把 debug 私钥（`docker-build.sh:11,61`）；
- 两个包都 `debuggable=true`，`run-as` 可读 Room DB 与 `files/pdf_cache`，脚本能自动做前后快照 diff。

```bash
# 以下命令未执行；只在临时 worktree 改 versionCode，发布仓库保持 2。
git worktree add /tmp/zoterood-upgrade-v1 HEAD
git worktree add /tmp/zoterood-upgrade-v2 HEAD
# 把 /tmp/zoterood-upgrade-v2/version.properties 里的 versionCode=2 改成 versionCode=3（versionName 不动）

bash /tmp/zoterood-upgrade-v1/docker-build.sh :app:assembleDebug
bash /tmp/zoterood-upgrade-v2/docker-build.sh :app:assembleDebug

# 候选包产物（worktree 内）：
#   /tmp/zoterood-upgrade-v1/app/build/outputs/apk/debug/app-debug.apk
#   /tmp/zoterood-upgrade-v2/app/build/outputs/apk/debug/app-debug.apk

apksigner verify --print-certs /tmp/zoterood-upgrade-v1/app/build/outputs/apk/debug/app-debug.apk
apksigner verify --print-certs /tmp/zoterood-upgrade-v2/app/build/outputs/apk/debug/app-debug.apk
aapt dump badging /tmp/zoterood-upgrade-v1/app/build/outputs/apk/debug/app-debug.apk | head -1
aapt dump badging /tmp/zoterood-upgrade-v2/app/build/outputs/apk/debug/app-debug.apk | head -1
# apksigner/aapt 在构建容器内执行（宿主当前没有 Android SDK）。

git worktree remove --force /tmp/zoterood-upgrade-v1
git worktree remove --force /tmp/zoterood-upgrade-v2
```

**边界**：方案 A 证明的是 Android 升级机制、同签名覆盖与数据保留，**不证明** release 构建类型或演练/正式签名身份。两个 debug 包的 signer SHA-256 必须相同；若不同，说明两次构建用了不同 debug 私钥（例如换了机器或删了 Docker 卷），演练无效。方案 A 的 debug 候选**不能**用于 DBG-01/DBG-02：它与旧 Debug 同证书，覆盖会成功（见 §5.4）。

### 3.2 方案 B（发布同款）：同演练证书的两个 release 包

- 临时 worktree 里构建 release 包（VC=2 与 VC=3），用**同一把**演练证书 + 同一个 alias 分别 `apksigner sign`；
- 演练证书不在仓库内，由维护者提供（`docs/releasing.md` §5.2）；仓库里没有可复用的演练签名包，两个包必须现做；
- 两个包都 `debuggable=false`：`run-as` 不可用。DB 级自动 diff 需要 **root adb**（`--allow-adb-root`，仅 userdebug/emulator）否则只能人工核对，UPG-01 记 notCovered。

```bash
# 以下命令本轮未执行；口令只经环境变量/交互输入，不写进仓库或日志。
# apksigner 路径 /opt/android-sdk/... 是构建镜像内的，只能在容器内执行（宿主没有 Android SDK）。
# 构建容器只挂载项目目录，演练证书不在仓库内，要由维护者提供并另外只读挂载进容器（docs/releasing.md §5.2）。
/opt/android-sdk/build-tools/35.0.0/apksigner sign \
  --ks <演练证书在容器内的路径> \
  --ks-key-alias <alias> \
  --ks-pass env:REHEARSAL_STORE_PASS \
  --key-pass env:REHEARSAL_KEY_PASS \
  --out dist/drill/rehearsal-v1.apk \
  /tmp/zoterood-upgrade-v1/app/build/outputs/apk/release/app-release-unsigned.apk
# 对 v2 重复同一命令；两包必须同 keystore + 同 alias。
```

**边界**：演练证书包**不可分发**、不得上传 Release、不得作为真实用户升级链基线（`docs/releasing.md` §5.2）。

### 3.3 方案 C：现成的演练签名包做同版本覆盖（目前没有这样的包）

它只能用于：

- **干净安装**后的功能/回归验证；
- 与**同证书、同 versionCode** 的基线做**同版本覆盖**（`adb install -r` 允许 `new == installed`），证明签名兼容与数据保留，但**不是 versionCode 升级**。

它**不能**作为“升到候选”的升级目标，因为首次发布没有更低的已发布版本。目前 `dist/` 里没有任何 APK，这个方案暂时没有输入。脚本 `UPG-01` 要求 baseline.versionCode **严格小于** candidate.versionCode，所以不会把同版本覆盖伪装成升级。

**真实首次升级（2→3）必须在正式 keystore 下另行演练**；本轮不覆盖，列入 §10 needsHuman。

---

## 4. 记录什么：已读、页码、离线 PDF

脚本在可读私有数据时（debuggable 包或 root adb）从设备拉取 Room DB（`databases/zotero_od.db` + `-wal` + `-shm`）并在主机解析；不可读时降级为人工记录/核对，并标 notCovered。

### 4.1 已读状态

| 项 | 位置 | 说明 |
|---|---|---|
| 已读布尔 | `items.isRead` | `Entities.kt:58`；详情页按钮文案在「标记已读/标记未读」之间切换（`ItemDetailPane.kt`） |
| 已读时间 | `items.lastReadAt` | 打开 PDF 时写入（`MainViewModel.kt`）；手动切换已读也会写（`LibraryDao.kt:929-937`，`markItemRead`） |
| 快照文件 | `snapshots/<phase>/read-items.tsv` | `key \t lastReadAt`，按 key 排序；逐字节 diff |
| 人工字段 | `manual/pre.txt` 的 `read_title` | 非 debuggable 且无 root 时由执行者填写 |

### 4.2 页码

| 项 | 位置 | 说明 |
|---|---|---|
| 断点页 | `attachments.lastReadPage` | **0-based**；UI 显示 `lastReadPage + 1`（`ItemDetailPane.kt`） |
| 总页数 | `attachments.totalPages` | `Entities.kt:144` |
| 写入路径 | `MainViewModel.onPdfPageChanged` → `LibraryDao.updateReadProgress` | `MainViewModel.onPdfPageChanged`；`LibraryDao.kt:804-818`，`updateReadProgress` |
| 快照文件 | `snapshots/<phase>/page-progress.tsv` | `key, parentItemKey, filename, lastReadPage, totalPages, localCachePath`，按 key 排序 |
| 人工字段 | `manual/pre.txt` 的 `page_1based` | 执行者填 1-based 页码，便于对照 UI |

> 验收时看 UI 的「继续读 · 第 N 页」（`ItemDetailPane.kt`），同时用 DB 的 `lastReadPage` 做机器比对；两者必须指向同一页。

### 4.3 离线 PDF

| 项 | 位置 | 说明 |
|---|---|---|
| DB 指针 | `attachments.localCachePath` | 非空表示已缓存（`Entities.kt`） |
| 文件位置 | `files/pdf_cache/<附件Key>/<文件名>` | `Contracts.kt:125`；`PdfCacheManager.kt:234` |
| 快照文件 | `snapshots/<phase>/cached-pdfs.tsv` | `key, localCachePath, cachedSizeBytes` |
| 文件清单 | `snapshots/<phase>/pdf-files.tsv` | 每文件 `sha256 \t size \t path`；设备无 `sha256sum` 时 hash 记 `UNAVAILABLE`，只比 size/path，并在 `access.txt` 标注 `pdf_hash=unavailable`（不得声称内容哈希已验证） |
| 人工字段 | `manual/pre.txt` 的 `pdf_filename` | 执行者填升级前打开过的 PDF 文件名 |
| UI 核对 | 飞行模式下打开 PDF | 由执行者手动开飞行模式；脚本不自动改系统设置 |

### 4.4 凭据（只核对“还在”，不解密）

- `zotero_od_secure_secrets` 由 Android Keystore + EncryptedSharedPreferences 保护（`AppPreferences.kt:1112,1315-1329`）。
- 脚本只列 `shared_prefs/` 文件名并检查两个容器是否存在，**不读取、不解密、不打印**内容；凭据是否仍可解密只能由执行者在设置页观察（Zotero Key 仍为掩码、OneDrive 仍为已登录）。
- 升级后若要求重新输入 Key / 重新登录，记 **F18 fail**。

---

## 5. 执行剧本与 adb 命令

### 5.1 主机预检（不需要设备）

```bash
cd /path/to/ZoteroOneDriveAndroid

scripts/upgrade-rehearsal.sh --preflight \
  --baseline dist/drill/app-debug-v1.apk \
  --candidate dist/drill/app-debug-v2.apk
```

检查项（`PRE-01`）：

1. 两个 APK 存在、可读，记录 SHA-256；
2. `package` 均为 `io.github.lionelsy.zoteroreader`；
3. `baseline.versionCode < candidate.versionCode`；
4. `apksigner verify --print-certs` 的 `Signer #1 certificate SHA-256` 完全一致；
5. 记录 `debuggable`、`versionName`、签名方案。

失败判据：**F1** 包名不一致、**F2** 版本序不递增、**F3** 签名不一致/未签名。任一失败就停止，不进入安装。宿主缺 `aapt`/`apksigner` 时 `PRE-01` 记 **notCovered**，运行时以 `adb install -r` 是否成功作为签名兼容性的最终判据。

### 5.2 同签名原位升级（UPG-01）

```bash
# 基线：干净安装。确保设备上没有同包名应用；如已有，先 adb uninstall（破坏性，会删数据）。
adb install dist/drill/app-debug-v1.apk

# 启动并播种（手动）：
#   同步 ≥1 篇带 PDF 的文献 → 标记已读 → 打开 PDF 翻到第 N 页 → 返回列表

# 候选：同签名覆盖安装
adb install -r dist/drill/app-debug-v2.apk

# 版本核对
adb shell dumpsys package io.github.lionelsy.zoteroreader | grep -E "versionCode|versionName"
```

脚本对应命令：

```bash
scripts/upgrade-rehearsal.sh --run \
  --baseline dist/drill/app-debug-v1.apk \
  --candidate dist/drill/app-debug-v2.apk \
  --evidence-dir dist/upgrade-evidence/2026-12-03-upg
```

> 若设备上已有同包名应用，`UPG-01` 会先记 notCovered；需先手动 `adb uninstall`，或同时给 `--uninstall-first --allow-destructive-uninstall`（破坏性）。

通过标准：

- `adb install -r` 退出码 0，无 `INSTALL_FAILED_*`；
- `dumpsys` 的 `versionCode` 等于候选值；
- `counts.txt`、`read-items.tsv`、`page-progress.tsv`、`cached-pdfs.tsv`、`pdf-files.tsv` 与升级前**逐字节一致**；
- 任一用户状态变化即失败。

### 5.3 升级后人工核对（UPG-02）

```bash
adb shell am start -W -n io.github.lionelsy.zoteroreader/.MainActivity
```

逐项由执行者判定：

1. 冷启动无崩溃/ANR；`crash` buffer 中本包崩溃计数不增加；
2. 原已读条目仍为已读（详情按钮显示「标记未读」）；
3. 详情「继续读 · 第 N 页」与升级前一致；打开 PDF 落到同一页；
4. 手动开飞行模式，离线 PDF 仍可打开、翻页、缩放；
5. 设置页 Zotero Key 仍为掩码、OneDrive 仍为已登录，无需重新授权。

### 5.4 旧 Debug 包（DBG-01/DBG-02）

> **候选包必须与旧 Debug 包证书不同**（方案 B 的 rehearsal 包，或正式签名包）。方案 A 的 debug 候选与旧 Debug 同证书，覆盖会成功，DBG-01 会按 **F15** 判失败；它只能用于 UPG-01。

```bash
# 破坏性：会删除本地文库、凭据、PDF 缓存、阅读进度
adb uninstall io.github.lionelsy.zoteroreader
adb install app/build/outputs/apk/debug/app-debug.apk

# 播种后，尝试用 release/rehearsal 签名的候选包覆盖（预期失败）
adb install -r dist/drill/rehearsal-v2.apk

# 预期输出包含：
#   Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: ... signatures do not match ...]

# 风险确认（破坏性）：卸载后数据不可恢复
adb uninstall io.github.lionelsy.zoteroreader
adb install dist/drill/rehearsal-v2.apk
```

脚本对应命令（`--baseline`/`--candidate` 是 release 同签名对，只用于 PRE-01；DBG 实际用 `--debug-apk` + `--candidate`）：

```bash
scripts/upgrade-rehearsal.sh --run \
  --baseline dist/drill/rehearsal-v1.apk \
  --candidate dist/drill/rehearsal-v2.apk \
  --debug-apk app/build/outputs/apk/debug/app-debug.apk \
  --allow-destructive-uninstall \
  --case DBG-01 DBG-02 \
  --evidence-dir dist/upgrade-evidence/2026-12-03-dbg
```

> **不要**使用 `adb install -r -d` 绕过版本回退；证书不同，`-d` 无效且会误导（`docs/releasing.md` §7.3）。**不要**建议用户“清除应用数据”来修复升级失败；同样会丢数据。

### 5.5 数据访问矩阵

| 已安装包 | `run-as` | `adb root`（userdebug/emulator） | 脚本行为 |
|---|---|---|---|
| debug / 方案 A 的 debug 演练包 | 可用 | 不需要 | 自动拉 DB + pdf_cache，逐文件 diff |
| release 演练包（方案 B） | 不可用（`debuggable=false`） | 可用则自动 diff | 无 root 时 UPG-01 记 notCovered，UPG-02 人工核对 |
| 任何演练签名包（方案 B 的产物；目前没有） | 不可用 | 可用则自动 diff | 同上；只能做干净安装/同版本覆盖 |

`--allow-adb-root` 只对 userdebug/emulator 有效；生产设备 `adb root` 会失败，脚本回落到 notCovered。

---

## 6. 失败判据（脚本与执行者共用）

| 编号 | 判据 | 结果 | 处置 |
|---|---|---|---|
| F1 | 任一 APK `package != io.github.lionelsy.zoteroreader` | fail | 停止；换正确包 |
| F2 | `baseline.versionCode >= candidate.versionCode` | fail | 停止；重新准备递增版本 |
| F3 | 两包 signer SHA-256 不一致或任一未签名 | fail | 停止；同 keystore + 同 alias 重签 |
| F4 | 基线 `adb install` 失败、未出现在 `pm list packages`、启动失败 | fail | 查设备空间/API/包完整性 |
| F5 | 候选 `adb install -r` 非 0 | fail | `UPDATE_INCOMPATIBLE`→签名不一致；`VERSION_DOWNGRADE`→版本序错；其他看原文 |
| F6 | 安装后 `versionCode` 不等于候选值，或包不存在 | fail | 视为安装异常，停止 |
| F7 | 种子数据不足（`items_read>=1`、`lastReadPage>0`、`localCachePath` 非空、pdf_cache 文件各≥1） | notCovered | 重新播种；不得写成 pass |
| F8 | 数据不可读/快照缺失（非 debuggable 且无 root，或 DB 解析失败） | notCovered | 用 root emulator 或 debug 演练包重跑；否则人工核对 |
| F9 | DB 用户状态变化：已读集合、`lastReadAt`、`lastReadPage`、`totalPages`、`localCachePath` 任一不同 | fail | 视为数据丢失/迁移破坏，回 P07 排查 |
| F10 | `pdf_cache` 文件缺失、size 变化，或 hash 变化（hash 可用时） | fail | 视为离线 PDF 丢失/损坏 |
| F11 | 冷启动崩溃/ANR，或 crash buffer 新增本包崩溃 | fail | 抓 `logcat -b crash`，停止 |
| F12 | 原已读条目变为未读 | fail | 视为 `isRead` 丢失 |
| F13 | 「继续读」页码或打开落点与升级前不同 | fail | 视为 `lastReadPage` 丢失/错位 |
| F14 | 飞行模式下离线 PDF 打不开、要求重新下载 | fail | 视为 `localCachePath`/缓存文件丢失 |
| F15 | 旧 Debug 包竟可被候选包 `install -r` 覆盖成功 | fail | 说明两包证书相同或候选是 debug 证书，前提错误 |
| F16 | 预期失败的 `install -r` 卸载/改动了旧包或旧数据 | fail | 视为安装器/包异常，停止 |
| F17 | `adb uninstall` 后包仍存在，或（root 下）`/data/data/<pkg>` 仍存在 | fail | 记录；不要继续安装 |
| F18 | 升级后需要重新输入 Zotero Key / 重新登录 OneDrive / 重新授权 SAF | fail | 视为凭据/授权丢失 |
| F19 | 候选包 `debuggable=true` 却声称是 release 口径 | warning | 只允许作为内部演练包；不得分发 |
| F20 | 设备 API < `minSdk=26` | notCovered | 换设备；不是产品失败 |

> `F7`/`F8`/`F20` 是**覆盖不足**，不是通过，也不是产品失败；最终退出码 3。`F1`–`F6`、`F9`–`F18` 是失败。

---

## 7. 旧 Debug 用户：卸载风险

### 7.1 事实

- debug 包使用 Docker 卷里的 debug 密钥签名（`docker-build.sh:7-11,61`），与候选包的演练/正式证书不同；`adb install -r` 必然 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`（`docs/releasing.md` §6.2）。
- 存在两类旧用户，处境不同（`docs/releasing.md` §7.1）：
  - **改名前安装的包**是另一个应用（`applicationId` 是改名前的包名），新包不会覆盖它；它导出的配置备份带旧包名，新应用拒绝导入。**这批用户只能重新配置。**
  - **改名后的同包名 debug 包**与候选包包名相同、证书不同，适用下面的“先导出再卸载”。
- `allowBackup=false` 且 `data_extraction_rules` 对 `sharedpref`、`file`、`database`、`root`、`external` 全域排除（`app/src/main/AndroidManifest.xml` 的 `<application>`；`app/src/main/res/xml/data_extraction_rules.xml:6-19`），所以卸载/换机**没有任何系统备份可恢复**。
- 卸载会删除：
  - Room 文库、笔记、批注——可重新同步；
  - 加密保存的 Zotero API Key、OneDrive 令牌与自填 Client ID——**可用配置备份恢复**；
  - SAF 本地文件夹授权——需重新授权；
  - `files/pdf_cache/` 下的离线 PDF——可重新下载；
  - `isRead` / `lastReadPage` 等阅读进度——**无法恢复**。
- 设置页「配置备份（重装 / 换机）」可以在卸载前导出、重装后导入：恢复的只有 Zotero Key 与账号信息、OneDrive 的 Client ID / 云端路径 / 刷新令牌 / 账号显示信息，以及缓存上限、自动标签、夜间反色、防截屏四项偏好（`app/src/main/java/io/github/lionelsy/zoteroreader/data/backup/ConfigBackup.kt:182-208`）。配置备份的加解密与导入逻辑只有 JVM 测试，“导出 → 卸载 → 重装 → 导入”的完整往返**没有在真机上验证过**。

### 7.2 发布说明必须包含（与 `docs/releasing.md` §7.2 保持一致，可直接复制）

> **从旧 Debug 版升级须知**：旧 Debug 版使用调试证书，无法覆盖安装正式版，需要卸载后重装。卸载前请先分清你装的是哪一种：
>
> - **升级后桌面出现两个“Zotero Reader”**：说明你装的是改名前的版本。它是另一个应用，新版本不会覆盖它；它导出的配置备份**不能**导入新版本。请卸载旧应用、安装新版本，然后重新填写 Zotero API Key、Azure Client ID，重新登录 OneDrive、重新授权本地文件夹并全量同步。
> - **只安装过当前包名的 Debug 版**：卸载前先到设置页「配置备份（重装 / 换机）」导出加密备份，安装正式版后导入，可恢复 Zotero Key、OneDrive 登录与阅读偏好。
>
> 两种情况下的卸载都会删除本地文库、笔记与批注、已下载 PDF、本地文件夹授权和阅读进度。文库与 PDF 可以重新同步、重新下载，本地文件夹可以重新授权；**阅读进度（已读标记、上次阅读页码）无法恢复**。

### 7.3 支持口径

- 不要建议“直接覆盖安装”；
- 不要建议 `adb install -r -d`（证书不同，`-d` 无效，`docs/releasing.md` §7.3）；
- 不要建议“清除应用数据”修复升级失败（同样丢数据）；
- 不要引导改名前安装的用户“先导出再导入”：他们的备份导不进新应用（`docs/releasing.md` §7.3）；
- 不得把 debug APK 作为 GitHub Release 资产（`docs/releasing.md` §8.3）。

### 7.4 脚本如何验证这条风险

- **DBG-01**：旧 Debug 包装数据 → `adb install -r` **release/rehearsal 签名的**候选包 → 预期非 0 且含 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` → 旧包仍在、版本未变、DB/pdf_cache 快照逐文件一致。若覆盖成功，记 **F15 fail**（常见原因：候选是 debug 证书，与旧 Debug 同签名）。
- **DBG-02**：显式授权后 `adb uninstall` → 包消失 → 干净安装候选包 → 首启空态。该 case 的 `pass` 只表示“卸载即永久丢失”的风险与文档一致，**不表示升级成功**。

---

## 8. 本轮实际执行状态（2026-12-03）

### 8.1 已运行

| # | 命令 | 退出码 | 结果 |
|---|---|---|---|
| 1 | `bash -n scripts/upgrade-rehearsal.sh` | 0 | 语法通过 |
| 2 | `bash scripts/upgrade-rehearsal.sh --list` | 0 | 5 个 case：PRE-01、UPG-01、UPG-02、DBG-01、DBG-02 |
| 3 | `bash scripts/upgrade-rehearsal.sh --plan` | 0 | 100 行计划；标注 adb/aapt/apksigner 缺失 |
| 4 | `bash scripts/upgrade-rehearsal.sh --plan UPG-01` | 0 | case 过滤生效（只输出 1 个 case） |
| 5 | `bash scripts/upgrade-rehearsal.sh --preflight --baseline dist/app-release-rehearsal.apk --candidate dist/app-release-rehearsal.apk` | 3 | `PRE-01 => notCovered`：无 `aapt`/`apkanalyzer`/`apksigner`，包元数据与签名未验证。这里用当时唯一的 APK 做“工具缺失”路径自测（该文件现已不存在），不是有效演练包对 |
| 6 | `bash scripts/upgrade-rehearsal.sh --run --evidence-dir /tmp/upgrade-rehearsal-selftest` | 3 | 无 adb：PRE-01/UPG-01/UPG-02/DBG-01/DBG-02 **全部 notCovered**；报告写入 /tmp（自测，不是演练结果） |
| 7 | 合成 SQLite DB（`items`/`attachments`/`notes`/`annotations` + user_version=3）跑脚本内嵌摘要 Python | 0 | `items_total=2`、`items_read=1`、`notes=1`、`annotations=1`、`attachments_total=2`、`page>0=1`、`cached=1`；空格文件名保留 |
| 8 | `for t in adb aapt aapt2 apksigner apkanalyzer zipalign; do command -v "$t"; done` | 1（每个） | 全部无输出；`java -version` 也退出 1（`Unable to locate a Java Runtime`） |
| 9 | 用**桩** `aapt`/`apksigner`（不是真实工具）+ 空 APK 跑 `--preflight` | 0（pass 用例）/ 1（F2、F3 用例） | 包名/VC 同步、签名一致时 pass；baseline VC=2、candidate VC=2 时 F2 fail；两包 signer 不同时 F3 fail。只验证脚本判定逻辑，不证明真实工具/真实 APK |

### 8.2 未运行

- Docker、Gradle、`./gradlew`、`docker-build.sh`：未运行。
- `adb devices`、`adb install`、`adb install -r`、`adb uninstall`：未运行。
- 任何设备上的 DB/`pdf_cache` 快照、diff、UI 核对、飞行模式离线 PDF 打开：未运行。
- 任何真机/模拟器：**不存在**。

### 8.3 本轮结果

| Case | 结果 | 原因 |
|---|---|---|
| PRE-01 | **notCovered** | `--preflight` 时宿主缺 `aapt`/`apkanalyzer`/`apksigner`；`--run` 无设备分支在预检前先因 `adb-not-found` 记 notCovered |
| UPG-01 | **notCovered** | 无 adb/设备 |
| UPG-02 | **notCovered** | 无 adb/设备 |
| DBG-01 | **notCovered** | 无 adb/设备；另需 `--debug-apk` |
| DBG-02 | **notCovered** | 无 adb/设备；另需 `--debug-apk` |

**五个 case 没有 pass、没有 fail（fail 需要实际观察到失败）；升级门仍开放。** 第 9 行的 F2/F3 是桩工具逻辑测试，不是演练 case 结果。

---

## 9. 未覆盖 / 不得声称

- 未在真机/模拟器安装、覆盖升级、卸载、重装。
- 未验证同签名 `adb install -r` 成功，也未验证数据保留。
- 未验证 `zotero_od.db` 1→2/2→3 迁移在设备上的行为；同源码 VC 2→3 演练**不会经过迁移**（两个包 schema 都是 v3）。迁移本身有 `app/src/androidTest/java/io/github/lionelsy/zoteroreader/data/db/MigrationInstrumentedTest.kt` 的 `v1ToV3_preservesReadPageCachePointers_andBackfillsFts`、`v2ToV3_rebuildsFtsWithoutStaleRows_andPreservesUserState` 两个用例覆盖，但这是设备测试，至今没有在任何设备上运行过。
- 未验证旧 Debug 包覆盖失败的 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` 文本与失败后数据不变。
- 未验证 `allowBackup=false` 下卸载后的实际数据删除（无 root 时无法直接看 `/data/data`）。
- 未验证正式证书、正式签名包、正式指纹、真实 2→3 升级。
- 未在真机上验证“导出配置备份 → 卸载 → 重装 → 导入”的完整往返（`docs/releasing.md` §7.1）。
- 未验证 16 KB 页设备、Android 26–36 各版本、平板/折叠屏。
- 未构建/签名任何演练 APK；未推送、未创建 tag、未创建 GitHub Release。

---

## 10. 人工项（needsHuman）

| 编号 | 事项 | 本轮处置 |
|---|---|---|
| H-1 | **真机/模拟器执行**：UPG-01/UPG-02/DBG-01/DBG-02 全部待在设备上跑 | 无设备，全部 notCovered |
| H-2 | **准备演练包**：方案 A（debug 2→3，同一 Docker debug 卷）或方案 B（release 2→3，同一演练证书）；只在临时 worktree 改 `version.properties` | 未构建；由维护者执行 |
| H-3 | **方案 B 的演练证书**：不在仓库内，由维护者提供（`docs/releasing.md` §5.2）；两个包必须同一把证书 + 同一个 alias | 本轮未接触；口令不得入库 |
| H-4 | **正式 release keystore** 与真实 2→3 升级演练：文件、alias、口令、有效期、保管人、离线备份 | 未提供；升级门不能关闭 |
| H-5 | **versionCode/tag 策略**：首发版本是 `1.0.1`/VC=2（未发布）；首个正式更新是否 VC=3、tag 如何命名 | 仍由维护者决定（`docs/releasing.md` §2.3、§3 与 §11 H-14） |
| H-6 | **root emulator**：若要在 release 同款包上自动做 DB diff，需要 userdebug/emulator 的 `adb root` | 未准备；否则只能人工核对 |
| H-7 | **证据保管**：`dist/upgrade-evidence/` 含文库标题/路径，不得提交仓库或上传 Release | 本轮仅写 /tmp 自测目录 |

---

## 11. 复现本轮主机侧检查

```bash
cd /path/to/ZoteroOneDriveAndroid

bash -n scripts/upgrade-rehearsal.sh                      # exit 0
bash scripts/upgrade-rehearsal.sh --list                  # exit 0
bash scripts/upgrade-rehearsal.sh --plan                  # exit 0
bash scripts/upgrade-rehearsal.sh --plan UPG-01           # exit 0

bash scripts/upgrade-rehearsal.sh --preflight \
  --baseline dist/app-release-rehearsal.apk \
  --candidate dist/app-release-rehearsal.apk              # 当时 exit 3, PRE-01 notCovered；该文件现已不存在

bash scripts/upgrade-rehearsal.sh --run \
  --evidence-dir /tmp/upgrade-rehearsal-selftest          # exit 3, 5 × notCovered

for t in adb aapt aapt2 apksigner apkanalyzer zipalign; do
  command -v "$t" || echo "$t: not found"
done
java -version                                             # exit 1: Unable to locate a Java Runtime（2026-12-05 复核相同）
```

设备侧命令（本轮**未执行**，需真机/模拟器）：

```bash
adb install dist/drill/app-debug-v1.apk
adb install -r dist/drill/app-debug-v2.apk
adb shell dumpsys package io.github.lionelsy.zoteroreader | grep -E "versionCode|versionName"
adb install -r dist/drill/app-debug-v2.apk     # UPG-01：同 debug 证书，VC 递增
adb install -r dist/drill/rehearsal-v2.apk     # over debug：release/rehearsal 签名，预期 INSTALL_FAILED_UPDATE_INCOMPATIBLE
adb uninstall io.github.lionelsy.zoteroreader               # 破坏性，会删数据
```
