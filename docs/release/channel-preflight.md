# 渠道预验收：GitHub Releases / F-Droid / Google Play（当前候选 1.0.1，未发布）

> **状态**：三渠道预验收完成，结论均为**未就绪**。GitHub Releases 只准备草稿标题、正文、资产清单、预发布标记、隐私链接和 `gh` 命令配方；F-Droid 只准备 metadata 模板与 lint/build 命令；Google Play 只登记延期项。
> **角色**：P07 渠道试投员。**日期**：2026-12-03。
> **证据边界**：本轮只读仓库文件、`dist/*.apk` 的 `shasum -a 256` / `stat` / `unzip -l`、本地 `git` 状态、`gh release create --help`，以及公开的 F-Droid / Google Play 文档（HTTP 200）。**没有** push、**没有** `gh release create`、**没有**创建 tag、**没有**提交 F-Droid/Play、**没有**运行 Docker/Gradle/`apksigner`/`aapt`/`zipalign`/`fdroid`；**没有**真机/模拟器；**没有**商店后台或远端仓库。
> **现状（2026-12-05 核对）**：本文最初写于 2026-12-03，当时没有远端、没有 CI 运行记录，版本是 `1.0.0`。现在：远端 `origin` 指向 GitHub 上的**私有**仓库，仍然没有 tag；`check` 工作流当时已通过的 4 个提交，后来在 2026-12-06 做公开准备时随历史一起压成了一个提交，`release` 工作流没有运行记录；当前候选是 `1.0.1` / versionCode 2（`version.properties:4-5`），未发布；`dist/` 里没有暂存的 APK，旧产物及其哈希已删除；下文所有 `1.0.1` 的 tag、标题与文件名都是按当前版本改写的草稿，没有执行过。现状细节见 `docs/releasing.md` §1.1。
> **2026-12-06 更新**：`PRIVACY.md` §10.2 按「清除全部数据」的新顺序再次修订（清除在后台进行，进程被结束后由下次启动接着完成），更新与生效日期改为 2026-12-06，随包副本已重新生成；发布前需要对新文本重做一次 §5 里 H-7 的逐项对照，本文其余行号仍是 2026-12-05 对照时的位置。`check.yml` 现在每次还运行 `scripts/tests/license-check-test.sh`（许可核对脚本的 10 个用例）。`release.yml` 新增的许可清单核对见 `docs/decisions.md` H-22。`check.yml` 在历史压缩之前的其余推送上也全部通过。同日稍后：仓库历史压缩成一个提交（压缩之前的提交与运行记录不在仓库里）；`release.yml` 的许可检查挪到了产物上传之前（H-47），流程仍没有运行记录；「已知限制」一节有两条已经不成立、正文未回写——「应用界面当前为中文」（现为中英双语，H-39）与「全量重建中途失败后……『重试』可能退化为增量同步」（已修，未完成的重拉现在保留提醒并可在列表错误条上「放弃重拉」，H-42）。
> **临时默认（不构成发布授权）**：LICENSE 暂按 Apache-2.0；保留现有应用名与 `applicationId=io.github.lionelsy.zoteroreader`；首发渠道按 GitHub Releases 草稿准备，不推送不发布；隐私政策暂不部署公网 URL，应用内展示本地文本；OneDrive 继续使用用户自填 Azure Client ID，公共 Client ID 延期；正式 keystore 与演练证书都不在仓库内，由维护者保管；无真机/模拟器，设备项标记未覆盖；不提交 F-Droid/Play，不创建 tag。
> **结论口径**：本文是**渠道准备状态与配方**，不是发布记录。任何“可提交/可发布”的结论都必须等正式签名 APK、公开仓库、tag、CI 运行记录和商店后台材料到位后另行验收。

---

## 0. 一句话结论

| 渠道 | 本轮动作 | 当前能否提交 | 主要阻断 |
|---|---|---|---|
| GitHub Releases | 草稿标题、正文要点、资产清单、`--prerelease`、隐私链接、`gh` 配方 | **否** | 无 tag；无正式签名 APK，Docker 下签名路径未打通（`docs/releasing.md` §5.3 第 6 条）；仓库当时还是私有的；`release` 工作流没有运行记录；`NOTICE` 已于 2026-12-05 修订，其 §6、§7.10 与现状一致 |
| F-Droid | `docs/release/archive/fdroid-metadata.yml` 模板 + lint/build 命令，不提交 | **否（且明确不提交）** | 无公开源码仓库；`Builds.commit` 只能是占位符；OneDrive 专有服务是否算 `NonFreeNet` 未定；F-Droid 签名与 GitHub 包不能互相覆盖；构建服务器 Gradle/JDK 未验证 |
| Google Play | 只列延期项：账号、Data safety、App access、target API | **否** | 无开发者账号；Data safety 未填且缺公网隐私 URL；审核员没有可用凭据（OneDrive 需用户自建 Client ID）；`targetSdk=35` 低于 Play 当前要求的 36 |

---

## 1. 事实基线（本次实际核对）

| 项 | 值 | 证据 |
|---|---|---|
| 分支 / HEAD | `main`，与 `origin/main` 一致（2026-12-05 核对时一致；2026-12-06 做公开准备时历史压缩成一个提交） | `git branch --show-current`、`git rev-parse HEAD`、`git rev-list --left-right --count origin/main...HEAD` |
| 远端 | `origin` 指向 GitHub 上的仓库 `Lionelsy/zotero-reader-android`（核对时是私有的，之后以 GitHub 设置为准） | `git remote -v`；`gh repo view Lionelsy/zotero-reader-android --json visibility` |
| tag | **无**（本地与远端都没有） | `git tag --list`、`git ls-remote --tags origin` 均为空 |
| 工作区 | 以核对时的 `git status --porcelain` 为准；不为空时不能冻结候选 | `git status --porcelain` |
| 包名 / 版本 | `io.github.lionelsy.zoteroreader` / `versionCode=2` / `versionName=1.0.1`，未发布 | `app/build.gradle.kts:77`；`version.properties:4-5` |
| SDK | `minSdk=26`、`targetSdk=35`、`compileSdk=35` | `app/build.gradle.kts:78-79,74` |
| release 签名 | 可选 `signingConfigs.release`，由根目录 `keystore.properties` 启用；该文件不存在，`assembleRelease` 只产出未签名包 | `app/build.gradle.kts:35-70,86-102` |
| 应用名 | `Zotero Reader` | `app/src/main/res/values/strings.xml` |
| 权限 | 以 `app/src/main/AndroidManifest.xml` 的 `<uses-permission>` 为准；其中没有存储、相机、位置等权限 | `grep -n uses-permission app/src/main/AndroidManifest.xml` |
| 备份与明文 | `allowBackup=false`、`usesCleartextTraffic=false` | `app/src/main/AndroidManifest.xml` 的 `<application>` 属性 |
| 隐私文本 | `PRIVACY.md` + APK 内 `assets/privacy_policy.txt`；无公网 URL | `PRIVACY.md`；`app/src/main/assets/privacy_policy.txt` |
| 许可证 | 根 `LICENSE` 为 Apache-2.0 全文；`NOTICE` 另列 MPL-2.0 / BSD-3-Clause；三份第三方文本与两份全文已复制到 `app/src/main/assets/licenses/` | `LICENSE:2`；`NOTICE`；`app/src/main/assets/licenses/`（六个文件） |
| 现有产物 | `dist/` 里没有暂存的 APK（旧的已移走） | `ls dist/` |
| CI | `check` 工作流在 2026-12-05 核对时已通过的 4 个提交，后来在 2026-12-06 随历史压缩并入一个提交；`release` 工作流没有运行记录 | `gh run list --repo Lionelsy/zotero-reader-android --limit 20` |

### 1.1 `dist/` 产物与哈希（已删除）

2026-12-05 核对时 `dist/` 里没有任何 APK，也没有 `NOTICE`；此前记录的未签名包、对齐包、两次复现构建包与演练签名包及其 SHA-256 都已不存在，无法复核，原表已删除。当时的两个结论保留：① 那批演练包是临时演练证书签名的，不是发布证书；② 同一环境两次 `assembleRelease` 字节不一致（`docs/release/reproducibility.md`，历史记录）。

- 现在的未签名 release 包里，`assets/licenses/` 已包含 `LICENSE`、`NOTICE` 与三份第三方文本（2026-12-05 对当时本地构建的只读 `unzip -Z1` 检查）；`NOTICE` 已于 2026-12-05 修订，§6 登记了随包副本及其与源文件的 `cmp` 结果，不再有“APK 内没有许可全文”的描述。

---

## 2. GitHub Releases（只备草稿，不创建）

### 2.1 前置条件核对

`docs/releasing.md` §8.1 要求“缺一不可”。现状（2026-12-05 核对）：

| 前置条件 | 现状 | 结论 |
|---|---|---|
| `origin` 已配置 | 已配置；是否公开由 H-08 决定（核对时仓库是私有的） | **部分满足** |
| 候选已冻结、工作区干净 | 候选未冻结；工作区以核对时为准 | **未满足** |
| 正式 keystore + 可分发 APK | 没有 `keystore.properties`，只有未签名包；Docker 下签名路径未打通 | **未满足** |
| `apksigner` / `aapt` / `apkanalyzer` / `zipalign` 对正式包通过 | 未执行 | **未运行** |
| 同一 tag 上 `release.yml` 通过 | 没有 tag；`release` 工作流没有运行记录 | **未运行** |
| tag 与 `versionName` 一致 | `versionName=1.0.1`，对应 tag `v1.0.1`（尚未创建） | **满足** |
| LICENSE / 隐私 / 商标 / 发布授权 | 临时默认，未签收 | **未满足** |
| release notes 已按 `docs/releasing.md` §7.2 写好 | 本文 §2.3 是草稿 | **草稿** |

### 2.2 草稿标题与 tag

- **tag**：`v1.0.1`（`v` + `versionName`；`docs/releasing.md` §3.1）。
- **标题**：`Zotero Reader 1.0.1 — 技术预览（Android）`
- **说明**：tag 去掉 `v` 后必须与 `version.properties` 的 `versionName` 逐字符相等；`.github/workflows/release.yml:54-69` 会失败关闭。当前 `versionName=1.0.1`，所以 `v1.0.1` 是唯一与 CI 一致的 tag。

### 2.3 正文要点（可直接粘贴到 `--notes-file`）

```markdown
**技术预览 / Technical preview。** 本版没有真机或模拟器验证记录；`check` 工作流（单元测试与 lint）在 `main` 最近的三个提交上通过，`release` 工作流还没有运行记录。请勿把它当作稳定版。

Zotero Reader 是一个独立的、非官方的 Android 客户端：它只读同步你的 Zotero 个人文库，并按需从 OneDrive 或你授权的本地文件夹读取 PDF。应用没有自建服务器，不含广告、统计、归因或第三方崩溃上报 SDK。

### 适用条件

- Android 8.0（API 26）及以上。本包包含 arm64-v8a / armeabi-v7a / x86 / x86_64。
- 需要你自己的 Zotero API Key（只读权限即可）。
- 阅读 OneDrive 上的 PDF 需要你在 Microsoft Entra ID 自行注册应用并填写 Client ID；本版不提供公共 Client ID。

### 从旧 Debug 版升级须知

> **从旧 Debug 版升级须知**：旧 Debug 版使用调试证书，无法覆盖安装正式版，需要卸载后重装。卸载前请先分清你装的是哪一种：
>
> - **升级后桌面出现两个“Zotero Reader”**：说明你装的是改名前的版本。它是另一个应用，新版本不会覆盖它；它导出的配置备份**不能**导入新版本。请卸载旧应用、安装新版本，然后重新填写 Zotero API Key、Azure Client ID，重新登录 OneDrive、重新授权本地文件夹并全量同步。
> - **只安装过当前包名的 Debug 版**：卸载前先到设置页「配置备份（重装 / 换机）」导出加密备份，安装正式版后导入，可恢复 Zotero Key、OneDrive 登录与阅读偏好。
>
> 两种情况下的卸载都会删除本地文库、笔记与批注、已下载 PDF、本地文件夹授权和阅读进度。文库与 PDF 可以重新同步、重新下载，本地文件夹可以重新授权；**阅读进度（已读标记、上次阅读页码）无法恢复**。

### 本版内容

- 只读 Zotero 同步：书目元数据、多级 collection、标签、笔记与 PDF 批注；增量同步与手动全量重建。
- OneDrive 按需下载 PDF；可选本地文件夹（SAF）只读访问；500MB / 1GB / 2GB / 5GB / 不限五档 LRU 缓存。
- 内置 PDF 阅读器：夜间反色、阅读进度记忆、折叠屏/平板分栏。
- 凭据存入 EncryptedSharedPreferences；系统备份与明文流量关闭。

### 校验

- 包名 `io.github.lionelsy.zoteroreader`，`versionCode 2`，`versionName 1.0.1`
- APK SHA-256：`<发布时填入>`
- 签名证书 SHA-256：`<正式证书，发布时填入；不要填演练证书>`

### 许可与隐私

- 许可证：Apache-2.0。`LICENSE`、`NOTICE` 与 `third_party/licenses/` 随本 Release 提供。
- 隐私说明：随 APK 打包，应用内「设置 → 隐私政策 → 查看完整隐私说明」可离线阅读；本 Release 同时附 `PRIVACY.md`（文档版本 1.0.2，更新与生效日期 2026-12-07）。
- 当前没有公网隐私政策 URL；正式上架前需由维护者补齐。

### 已知限制

- 只覆盖 Zotero 个人库，群组库未纳入本版范围。
- 本地 Room 数据库与 PDF 缓存未做应用层加密，依赖 Android 应用私有沙盒与系统文件级加密。
- `allowBackup=false`：卸载、换机或换签名后本地阅读进度不可恢复。
- 全量重建中途失败后，如果 App 进程被杀过再重开，列表里的「重试」可能退化为增量同步，不会回补水位以下的旧条目，需要再点一次「重新拉取全部」（README「同步、失败与重试」）。
- 应用名与 Apache-2.0 许可证目前是临时默认，公开发布前可能调整；`applicationId` 已定为 `io.github.lionelsy.zoteroreader`。
- 应用界面当前为中文。

### 非官方声明

本应用与 Zotero 项目、Microsoft 均无隶属、赞助或背书关系；Zotero、OneDrive 等名称和标志归各自所有者。
```

> 以上“本版内容”只复述 `README.md` 与 `CHANGELOG.md` 的产品描述，不是新增的验证结论。

### 2.4 资产清单

**发布时必须上传**（`docs/releasing.md` §8.2 规定 Release 资产共 7 个；`NOTICE` §7.10 要求实际创建 Release 时按它附上这些文件）：

> **2026-12-05 核对时发现的分歧（未擅自统一，登记为 `docs/decisions.md` 的 H-17）**：`docs/releasing.md` §8.2 的 7 个资产**不含** `PRIVACY.md`（它的 `gh release create` 示例与“资产正好 7 个”的审核项都不列它；`NOTICE` §7.10 与 `release.yml` 的步骤摘要同此），而下面这张表把 `PRIVACY.md` 算作第 8 个资产，§2.6 的“首选隐私链接”也依赖它。本文的草稿正文与 §2.7 的命令配方按“附上 `PRIVACY.md`”写；维护者决定不附时，需要同步改这三处。

| 资产 | 来源 | 说明 |
|---|---|---|
| `ZoteroOneDriveAndroid-1.0.1.apk` | 维护者用正式 keystore 离线签名 | **当前不存在**；必须重新构建并用正式证书签名（Docker 下签名路径未打通，见 `docs/releasing.md` §5.3 第 6 条） |
| `SHA256SUMS.txt` | `shasum -a 256` 生成 | 至少覆盖 APK；随附文本如要纳入，必须按最终资产名生成（见 §2.7 注） |
| `LICENSE` | 仓库根 | Apache-2.0 全文 |
| `NOTICE` | 仓库根 | 第三方组件与许可证归属 |
| `PRIVACY.md` | 仓库根 | 隐私文本；同时作为正文的隐私链接目标 |
| `MPL-2.0.txt` | `third_party/licenses/MPL-2.0.txt` | OkHttp PSL 数据 |
| `okhttp-publicsuffix-NOTICE.txt` | `third_party/licenses/okhttp-publicsuffix-NOTICE.txt` | 同上 |
| `protobuf-BSD-3-Clause.txt` | `third_party/licenses/protobuf-BSD-3-Clause.txt` | Tink 内 shaded protobuf |

**禁止上传**（`docs/releasing.md` §8.3；`docs/release/signature-record.md` §4.3）：

- 任何未签名包（`app-release-unsigned.apk` 及其对齐、复现构建副本）；
- 任何演练签名包及其 `.idsig`；
- `app/build/outputs/apk/debug/*.apk`；
- CI 的 `zoterood-release-unsigned-apk` artifact。

> `gh release create` 会把目录中的文件按 basename 上传，因此 `third_party/licenses/*.txt` 到 Release 页面后是根目录文件名；`SHA256SUMS.txt` 的路径必须与最终资产名一致（见 §2.7 注）。

### 2.5 预发布标记

- 推荐：`--prerelease`（**是**）。本版是技术预览，GitHub 不会把它标为 Latest；正文也明确写了“技术预览”。
- tag 仍是 `v1.0.1`；GitHub 允许对 `v1.0.1` 打 prerelease 标记。
- 若要发 `1.0.1-rc.1` 预发布：必须先把 `version.properties` 的 `versionName` 改为 `1.0.1-rc.1`、重新构建、重新签名、重跑门禁；否则 `.github/workflows/release.yml:54-69` 会失败。
- 不要使用 `--latest`。

### 2.6 隐私链接

目前**没有公网隐私政策 URL**（隐私文本只在应用内与 `PRIVACY.md`）。可用的三种链接：

1. **Release 资产（首选）**：`https://github.com/<owner>/<repo>/releases/download/v1.0.1/PRIVACY.md`
   - 只有在 `PRIVACY.md` 作为资产上传后才存在；draft 阶段对维护者可见。
2. **仓库内 tag 链接**：`https://github.com/<owner>/<repo>/blob/v1.0.1/PRIVACY.md`
   - 需要仓库公开并已推 `v1.0.1`。
3. **应用内入口**：设置 → 隐私政策 → 查看完整隐私说明；读取 APK 内 `assets/privacy_policy.txt`（设置页「隐私政策」卡片）。

> 第 1 种链接只有在 `PRIVACY.md` 作为 Release 资产上传后才成立，而这与 `docs/releasing.md` §8.2 当前的 7 个资产清单不一致（见 §2.4 的说明与 `docs/decisions.md` 的 H-17）。

> 这三种都不等于“已部署的独立隐私政策页面”；Google Play 是否接受 GitHub 仓库/Release 链接需由维护者与审核确认，**不能假定**。GitHub Release 正文里请使用第 1 或第 2 种，并保留应用内入口说明。

### 2.7 命令配方（本轮未执行）

```bash
# 0) 前置检查：必须全部满足后再执行；本仓库当前不满足。
git remote -v
git tag --list
git rev-parse v1.0.1
git status --porcelain

# 1) 生成校验和（仓库根执行；APK 必须已由正式 keystore 签名）
#    SHA256SUMS.txt 默认只覆盖 APK，避免上传后 basename 变化导致 -c 校验失败。
shasum -a 256 dist/ZoteroOneDriveAndroid-1.0.1.apk > dist/SHA256SUMS.txt

# 2) 创建 draft：--verify-tag 保证 tag 已存在；--draft 不公开；--prerelease 标记预发布
gh release create v1.0.1 \
  --draft \
  --prerelease \
  --verify-tag \
  --title "Zotero Reader 1.0.1 — 技术预览（Android）" \
  --notes-file dist/release-notes-1.0.1.md \
  dist/ZoteroOneDriveAndroid-1.0.1.apk \
  dist/SHA256SUMS.txt \
  LICENSE NOTICE PRIVACY.md \
  third_party/licenses/MPL-2.0.txt \
  third_party/licenses/okhttp-publicsuffix-NOTICE.txt \
  third_party/licenses/protobuf-BSD-3-Clause.txt

# 3) 只读审核
gh release view v1.0.1
```

`gh release create --help` 已确认支持 `--draft`、`--prerelease`、`--verify-tag`、`--title`、`--notes-file`（本机执行，exit=0）。上述命令**本轮一条都没有执行**。

> **校验和注**：`gh release create` 按文件 basename 上传。若要把 `LICENSE`/`NOTICE`/`PRIVACY.md`/`third_party/licenses/*` 也纳入 `SHA256SUMS.txt`，请先在一个空暂存目录按最终资产名复制这些文件，再在该目录生成校验和；不要直接用仓库内的 `third_party/licenses/...` 相对路径，否则上传后 `shasum -c` 会找不到文件。

### 2.8 创建 draft 后的审核清单

- [ ] 资产只有 §2.4 的 8 个文件，没有 unsigned / aligned / rehearsal / debug / CI artifact。
- [ ] `SHA256SUMS.txt` 至少覆盖 APK；纳入校验的每个文本文件在下载后都能 `shasum -a 256 -c` 通过。
- [ ] 正文包含 `docs/releasing.md` §7.2 的两类旧用户告知、许可证、隐私说明、已知限制、非官方声明。
- [ ] `versionName` / `versionCode` / tag 三者一致：`1.0.1` / `2` / `v1.0.1`。
- [ ] 正式证书 DN 与 SHA-256 已替换占位符，且不是演练证书。
- [ ] `--prerelease` 已设置；没有被误标为 Latest。
- [ ] `PRIVACY.md` 资产链接可打开；应用内隐私入口文本与实际行为一致（见 §5 的 H-7）。
- [ ] `release.yml` 在同一 tag 上通过；有运行记录 URL。

---

## 3. F-Droid（模板与命令，不提交）

### 3.1 渠道现状

| 项 | 现状 | 证据 |
|---|---|---|
| `fdroid` / `fdroidserver` | **未安装**，无法运行 lint/build | `command -v fdroid` exit=1；`command -v fdroidserver` exit=1 |
| 公开源码仓库 | **无**（核对时远端是私有仓库），`Repo`/`SourceCode` 只能是占位符 | `gh repo view Lionelsy/zotero-reader-android --json visibility`（核对时输出 `PRIVATE`） |
| 可引用的 tag | **无 tag**；`Builds.commit` 在首发前只能指向 `main` 上的提交 | `git tag --list` 无输出 |
| `fastlane/` 元数据 | **不存在**；无截图 | `ls fastlane` exit=1；`docs/screenshots/README.md` |
| 许可证 | Apache-2.0；运行时另有 MPL-2.0 与 BSD-3-Clause 文本 | `LICENSE:1-2`；`NOTICE` |
| 专有网络服务 | OneDrive（PDF 的主要来源之一；另有本地文件夹作为替代来源） | `PRIVACY.md` §4；`README.md`「C. OneDrive 里的 PDF（可选）」 |
| 可复现构建 | 两次构建字节不同（2026-12-03 的一次实测） | `docs/release/reproducibility.md`（历史记录） |

### 3.2 metadata 模板

模板文件：`docs/release/archive/fdroid-metadata.yml`（**不是** fdroiddata 的 `metadata/` 目录，也**没有**提交）。字段顺序参考 `fdroidserver/metadata.py` 的 `yaml_app_field_order`；提交时复制为 `fdroiddata/metadata/io.github.lionelsy.zoteroreader.yml`。

| 字段 | 模板值 | 说明 |
|---|---|---|
| `Categories` | `Reading` | F-Droid 现有分类；必须用列表 |
| `License` | `Apache-2.0` | SPDX 标识；F-Droid 要求与实际源码许可证一致 |
| `SourceCode` / `Repo` / `IssueTracker` / `WebSite` / `Changelog` | `<...>` 占位符 | **必须**指向公开可访问地址；当前仓库不是公开的 |
| `Name` | `Zotero Reader` | 含 Zotero 商标，提交前需确认 |
| `Summary` | `Read-only Zotero sync with on-demand OneDrive PDFs` | 50 字符，低于 F-Droid 的 summary 上限 |
| `Description` | 英文段落 | 说明只读、无后端、无统计、OneDrive 需自填 Client ID、界面中文优先、技术预览未验证 |
| `RepoType` / `Repo` | `git` / `<https://github.com/Lionelsy/zotero-reader-android.git>`（2026-12-06 更正：已归档的模板里写的还是旧的项目目录名） | 必须是公开仓库 |
| `Builds[].versionName` / `versionCode` | `1.0.1` / `2` | 与 `version.properties:4-5` 一致 |
| `Builds[].commit` | `<40-hex-commit-sha>` | fdroiddata 文档要求完整 commit SHA，**不要**用分支名或 tag 名 |
| `Builds[].gradle` | `yes` | 项目无 product flavor；F-Droid 执行 `assembleRelease` |
| `AutoUpdateMode` / `UpdateCheckMode` | `Version` / `Tags` | 模板里的值；按 `docs/releasing.md` §3.1，tag 形如 `v1.0.1`。`Tags` 模式具体怎样从 tag 取版本号，本文没有核实 |
| `CurrentVersion` / `CurrentVersionCode` | `1.0.1` / `2` | 首次提交的值 |
| `AntiFeatures` | **注释掉，待定** | OneDrive 是专有服务；是否构成 `NonFreeNet` / `TetheredNet` 需与 F-Droid 审核者确认（见 §3.4） |
| `AllowedAPKSigningKeys` | **省略** | 该字段用于自建二进制仓库；主 fdroiddata 不适用 |
| `MaintainerNotes` | 提交前待办 | 不对外展示，记录占位符与签名冲突 |

### 3.3 lint / build 命令（本轮未运行）

以下命令来自 F-Droid 官方文档（`Submitting_to_F-Droid_Quick_Start_Guide`、`Building_Applications`）；本机没有 `fdroid`，**一条都没有执行**：

```bash
# 在 fdroiddata 检出的根目录执行；先把模板复制为 metadata/io.github.lionelsy.zoteroreader.yml
fdroid readmeta
fdroid rewritemeta io.github.lionelsy.zoteroreader
fdroid checkupdates --allow-dirty io.github.lionelsy.zoteroreader
fdroid lint io.github.lionelsy.zoteroreader

# 单版本构建（versionCode 2）
fdroid build io.github.lionelsy.zoteroreader:2

# 与 F-Droid 构建服务器一致的环境（需要 buildserver）
fdroid build --server io.github.lionelsy.zoteroreader:2

# 会签名并发布到本地仓库；本轮明确不执行
# fdroid publish io.github.lionelsy.zoteroreader
```

预期（**未观察到**，因为命令未运行）：

- `fdroid lint` 可能对 `SourceCode`/`Repo`/`commit` 的占位符或缺失的 `fastlane` 报错/警告（未运行，未观察）；在占位符替换前不要把它当作“lint 通过”。
- `fdroid checkupdates` 需要公开仓库和 tag；当前两者都没有（核对时仓库是私有的，也没有 tag）。
- `fdroid build`（本机）使用宿主的 `gradle`；`fdroid build --server` 使用构建服务器的 Gradle/JDK。两者都不会调用本仓库 wrapper 的 `distributionUrl`（除非 metadata 改用 `build: ./gradlew ...`）；实际版本未验证（见 §3.4）。
- `fdroid publish` 会使用 F-Droid 仓库密钥签名，与 GitHub Release 的正式证书不同（见 §3.5）。

### 3.4 提交前必须解决的问题

1. **公开仓库与 tag**：`Repo`、`SourceCode`、`IssueTracker`、`Changelog` 必须是公开 URL；`Builds.commit` 必须是实际构建的完整 40 位 SHA。
2. **构建服务器工具链**：`AGP 8.7.3` 需要 Gradle ≥ 8.9 与 JDK 17。本仓库 wrapper 指向 `mirrors.cloud.tencent.com`（`gradle/wrapper/gradle-wrapper.properties:9-10`），F-Droid buildserver 是否能访问该镜像、以及它自带的 Gradle/JDK 版本，**本轮未验证**；若不能，需要在 metadata 里加 `sudo`/`update-alternatives` 或改用官方 Gradle 分发地址（改 wrapper 属于维护者决策）。
3. **可复现性**：两次 `assembleRelease` 的 SHA-256 不同（`cmp` exit=1）。字节级可复现不是本轮能声称的结论；F-Droid 的收录判定由审核者按其政策决定，不能把 GitHub APK 的哈希当作 F-Droid APK 的哈希。
4. **AntiFeatures 判定**：OneDrive 是专有网络服务；应用同时支持本地文件夹（SAF）读取，所以不一定是“完全依赖”。`NonFreeNet` / `TetheredNet` 是否适用，需要 F-Droid 审核者按 Inclusion Policy 判定；模板中保持注释，未擅自声明。
5. **商标与名称**：F-Droid Inclusion Policy 要求不得侵犯第三方商标；`Zotero Reader` 使用 Zotero 名称，提交前需维护者确认是否加 `(unofficial)` 或取得授权（`README.md` 的非官方声明）。
6. **商店素材**：仓库没有任何截图（`docs/screenshots/README.md`），也没有 `fastlane/metadata/android/`；F-Droid 列表会缺少截图和本地化描述（截图现状见 `docs/screenshots/README.md`）。
7. **隐私文本**：F-Droid 不要求公网 URL，但 `Description` 或 `MaintainerNotes` 应给出来源；当前 `PRIVACY.md` 可随仓库公开。

### 3.5 渠道签名冲突（必须让用户知道）

| 安装来源 | 签名身份 | 能否覆盖安装另一渠道 |
|---|---|---|
| GitHub Release APK | 维护者正式 keystore | 否 |
| F-Droid | F-Droid 仓库密钥（`fdroid publish` 签名） | 否 |
| Debug APK | debug 证书 | 否 |

- Android 用“同一 `applicationId` + 同一签名证书 + 不降低 `versionCode`”判定原位升级（`README.md`「卸载、升级与数据影响」）。
- 因此同一 `io.github.lionelsy.zoteroreader` 从 GitHub 换到 F-Droid（或反向）必须卸载重装；卸载前可用设置页的配置备份导出凭据与偏好，但本地文库、阅读进度、已下载 PDF、本地文件夹授权仍会丢失。
- `AllowedAPKSigningKeys` 只用于**自建二进制仓库**的签名校验，不能解决主 fdroiddata 的签名差异。
- 若未来要双渠道共存，需要不同 `applicationId`/product flavor，并重新决定 OAuth scheme 归属；这属于代码变更，不在本文范围。

---

## 4. Google Play（只列延期项）

本轮**不提交 Play**，也不展开 AAB、Play App Signing、内容分级、商店素材。以下四项是明确延期、且只有维护者能推进的事项。

| 延期项 | 当前状态 | 要求 / 待办 | 结论 |
|---|---|---|---|
| **账号** | 没有 Play 开发者账号，也没有商店后台 | 注册开发者账号并完成身份验证；新个人账号在申请正式版前必须运行封闭测试，**至少 12 名测试者连续 14 天保持 opt-in**（Google Play 帮助文档，2026-12-03 读取） | **未启动** |
| **Data safety** | 未填写 | 需要逐项判定：Zotero API Key、文库元数据、笔记/批注、阅读进度、OneDrive 令牌、Microsoft 账户资料、PDF 文件与缓存；应用无自建后端、无广告/统计/崩溃上报，但数据会流向 Zotero 与 Microsoft。Google 对“收集/共享”的定义与本地存储的边界需要法务确认；Play 还要求公网隐私政策 URL，当前没有 | **被隐私 URL 与法务判定阻断** |
| **App access** | 未准备 | 审核员需要可复现的登录路径与测试凭据。Zotero 需要 API Key；OneDrive 需要审核员自建 Microsoft Entra ID 应用并填 Client ID。本版不提供公共 Client ID，审核员无法按普通用户路径完成 PDF 流程 | **高风险，可能直接导致审核无法进行** |
| **target API** | `targetSdk=35`（`app/build.gradle.kts:79`） | Google Play 当前要求新应用与更新 **target Android 16（API 36）或更高**（Play 帮助文档，2026-12-03 读取）。需要提升 `compileSdk`/`targetSdk` 到 36，重新构建、重跑测试/lint、重新做 16 KB 对齐与设备回归 | **硬阻断** |

> 本轮只登记这四项；AAB 上传格式、Play App Signing、商店 listing 素材、内容分级问卷、分阶段发布均未展开，也不在本轮结论内。

---

## 5. 需要维护者决定的事项

| ID | 事项 | 本轮临时默认 | 影响 |
|---|---|---|---|
| H-1 | 公开仓库的 owner/name/可见性，以及是否配置 `origin` | `origin` 已配置，仓库可见性以 GitHub 设置为准（核对时是私有的） | 决定 GitHub Release 链接、F-Droid `Repo`/`SourceCode` 是否可填 |
| H-2 | 正式 keystore：文件、alias、口令、有效期、保管人、离线备份、是否 v3/Play App Signing | 仅演练证书 | 没有它就无法产出可分发 APK，也无法验证正式签名与升级链 |
| H-3 | 首发用 `v1.0.1` + `--prerelease`，还是先把 `versionName` 改成 `1.0.1-rc.1` | 保持 `1.0.1`，用 `v1.0.1` + prerelease | 决定 tag 是否会被 `release.yml` 接受 |
| H-4 | LICENSE 是否最终为 Apache-2.0；`NOTICE` 的版权主体与第三方声明是否足够 | 暂按 Apache-2.0 | 决定 Release 的许可声明与资产清单 |
| H-5 | 应用名 `Zotero Reader`、`applicationId=io.github.lionelsy.zoteroreader`、OAuth scheme `zoterood` 是否最终保留 | 保留 | 影响商标、F-Droid 审核、升级关系与 OAuth 回调 |
| H-6 | 隐私政策：是否部署公网 URL、最终文本、联系渠道、生效日期 | 不部署，应用内本地文本（文档版本 1.0.2，生效日期 2026-12-07，联系方式为 GitHub 仓库 Issues；细分待定项见 `docs/decisions.md` 的 H-17～H-21） | 阻断 Play Data safety；GitHub Release 只能用资产/仓库链接 |
| H-7 | 隐私文本（`PRIVACY.md` 与随包副本）与设置页实际行为是否一致 | 2026-12-05 复核：此前“已对齐”的结论不成立，独立评审指出文本里有 5 处与代码不符的陈述（Keystore 不可用或解密失败时已保存凭据的下场、离线预取在本地文件夹失效时的提示、PDF 缓存自动删除的前提、前台服务超时时的行为、“退出登录”删除的键），已按代码改写（`PRIVACY.md:23`、`:84`、`:123`、`:127`、`:155`、`:171`、`:195`、`:199`、`:291`、`:302`、`:317`）。改后逐项对照源码：4 个权限与清单（`app/src/main/AndroidManifest.xml:5-8`）、dataSync 前台服务及其超时行为（清单 `:73-78`、`sync/SyncForegroundService.kt:87-91`）、设置页卡片「隐私政策」与「查看完整隐私说明」按钮（`ui/settings/SettingsScreen.kt:1986`、`:2009`）、本地文件夹失效时不自动改从 OneDrive 下载（`SettingsScreen.kt:1589`、`data/onedrive/OneDriveFileManager.kt:1083-1086`）均一致；随包副本由源文本重新生成，去掉 Markdown 标题标记与反引号后 `cmp` 退出码 0，两份都是 342 行。只做了源码对照，没有在真机上验证 | 发布前必须一致，否则随 APK 分发的隐私文本自相矛盾；APK 里的隐私文本是构建那一刻工作区里的版本，每次构建都会不同，以发布构建上 `release.yml` 的 APK 内校验（`.github/workflows/release.yml:119-135`）为准 |
| H-8 | 是否把 `LICENSE`、`NOTICE`、`PRIVACY.md`、`third_party/licenses/` 加入 Release 资产 | 按 `docs/releasing.md` §8.2 加入（`NOTICE` §7.10 同此）；其中 `PRIVACY.md` 是否算 Release 资产，§8.2（不含）与本文 §2.4（含）说法不一，待维护者决定（`docs/decisions.md` 的 H-17） | 不加入则 Apache-2.0/BSD-3-Clause 文本无法随 APK 交付（发布阻断） |
| H-9 | 是否启动 F-Droid 提交；OneDrive 是否声明 `NonFreeNet`/`TetheredNet`；名称是否加 `(unofficial)` | 不提交；AntiFeatures 不声明 | 决定 F-Droid 能否收录及列表披露 |
| H-10 | 是否接受 GitHub 与 F-Droid 签名不同、换渠道必须卸载 | 仅准备 GitHub | 影响用户数据保留与支持口径 |
| H-11 | Play 账号、Data safety 答案、App access 测试账号/公共 Client ID、targetSdk 36 升级 | 全部延期 | 决定 Play 渠道能否启动 |
| H-12 | release notes 责任人、支持渠道/联系方式、是否附截图 | 未定 | 决定正文与商店 listing 的最终措辞 |

---

## 6. 本轮未执行 / 未覆盖

- 未 `git push`、未创建本地或远端 tag、未 `gh release create`、未打开 GitHub Release 页面。
- 未提交 F-Droid（无 merge request）、未访问 Play Console、未上传任何商店材料。
- 未运行 Docker、Gradle、`assembleRelease`、`testDebugUnitTest`、`lintRelease`。
- 未运行 `apksigner`、`aapt`、`apkanalyzer`、`zipalign`（宿主 `command -v` 均 exit=1）；签名/包元数据结论只引用既有 `docs/release/signature-record.md` 与 `docs/release/packaging-check.md`。
- 未安装/运行 `fdroid`、`fdroidserver`；§3.3 命令全部未执行。
- 未运行 `gh release view`（没有 release 可看）。
- 无真机/模拟器、无 `adb`（`command -v adb` exit=1）；所有设备项未覆盖。
- 未验证 F-Droid buildserver 的 Gradle/JDK/网络；未验证 Play 审核员实际能否完成 OneDrive 登录。
- 未修改 `app/build.gradle.kts`、`AndroidManifest.xml`、隐私文本或任何测试（指本文最初那一轮；2026-12-05 其他整理员修改了 `AndroidManifest.xml`、隐私文本与若干测试，见 `CHANGELOG.md`）。

---

## 7. 证据附录

### 7.1 本轮实际运行的命令

| 命令 | 退出码 | 结果摘要 |
|---|---:|---|
| `git remote -v` | 0 | 无输出（2026-12-03 时无远端；现在有 `origin`） |
| `git tag --list` | 0 | 无输出（无 tag） |
| `git branch --show-current` | 0 | `main` |
| `git rev-parse HEAD` | 0 | `8e01be1c9e411bb67f7d32b30222563cebb06a54`（2026-12-03 的输出，现只在 `archive/pre-public` 分支上） |
| `git status --porcelain=v1` | 0 | 本轮开始时 8 行未跟踪；写入本文与模板后 10 行 |
| `shasum -a 256 dist/*.apk` | 0 | 见 §1.1 |
| `stat -f '%N %z' dist/*.apk` | 0 | 见 §1.1 |
| `unzip -l dist/app-release-rehearsal.apk` | 0 | 仅 `assets/privacy_policy.txt` 与 OkHttp PSL `NOTICE`；无 Apache/BSD 全文 |
| `gh release create --help` | 0 | 确认 `--draft`、`--prerelease`、`--verify-tag`、`--notes-file` |
| `command -v fdroid` / `fdroidserver` | 1 / 1 | 未安装 |
| `command -v aapt` / `apksigner` / `zipalign` / `adb` | 1 / 1 / 1 / 1 | 宿主无这些工具 |
| `ls fastlane` | 1 | 不存在 |
| `python3 -I`（隐私文本逐行 diff） | 0 | 132 行差异，主要是 Markdown 标记与第 6 行口径 |
| `python3 -I`（2026-12-05 复跑：`PRIVACY.md` 去掉 Markdown 标题标记与反引号后，与 `app/src/main/assets/privacy_policy.txt` 逐行比较） | 0 | `differing_lines=0`，两份都是 342 行 |
| `perl -pe` 去掉 `PRIVACY.md` 行首的 Markdown 标题标记与反引号后，用 `cmp - app/src/main/assets/privacy_policy.txt` 比较（2026-12-05 隐私文本按评审意见修订后重跑） | 0 | 修订后的源文本去标记后与重新生成的随包副本逐字节相同，两份都是 342 行 |

### 7.2 当时实际读过的文件（行号是 2026-12-03 的，现已变化）

- `app/build.gradle.kts:12-20,25-36`；`build.gradle.kts:1-6`；`gradle/wrapper/gradle-wrapper.properties:9-10`
- `app/src/main/AndroidManifest.xml:5-6,22-36,40`
- `app/src/main/res/values/strings.xml:3`
- `app/src/main/java/io/github/lionelsy/zoteroreader/ui/settings/SettingsScreen.kt:165,289`
- `app/src/main/assets/privacy_policy.txt:6`
- `PRIVACY.md:6,285`；`README.md:105-106,126-133,151-153`
- `CHANGELOG.md:5,11-12,16-18,39`
- `LICENSE:1-2`；`NOTICE:107-119,415-424,479-490`
- `.github/workflows/release.yml:1-18,52-66,81-99,115-121`
- `docs/releasing.md:126-175,232-310,374-387,389-466,469-480`
- `docs/release/candidate-freeze.md:16,50,173`
- `docs/release/packaging-check.md:3,24-27,44,49`
- `docs/release/signature-record.md:3,17-25,92-93,118-119,130`
- `docs/release/reproducibility.md:3,23`
- `docs/screenshots/README.md:3`
- `docs/release/device-ui-checklist.md:3`
- 公开文档：F-Droid `Build_Metadata_Reference`、`Submitting_to_F-Droid_Quick_Start_Guide`、`Building_Applications`、`Inclusion_Policy`；Google Play `Target API level requirements`、`App testing requirements for new personal developer accounts`（均 HTTP 200，2026-12-03 读取）。
