# ZoteroOneDriveAndroid 版本、签名与发布流程

> **文档状态**：2026-12-05 按仓库当前状态逐项核对并更新（现状见 §1.1，没做的事见 §10）。规则用于本地准备与演练，**不是发布授权**，也不构成法律意见。
> **适用版本**：`versionCode = 2`、`versionName = "1.0.1"`，**未发布**（没有 tag、没有 GitHub Release、没有商店提交）。唯一来源是根目录 `version.properties`，由 `app/build.gradle.kts` 读取；`1.0.0`（versionCode 1）从未发布、已作废，不得再使用。
> **边界**：本文只描述流程。push、创建 tag、发布 GitHub Release、提交 F-Droid/Play、分发任何签名包都是发布动作，全部等待维护者逐项授权（D-08）；设备项在拿到真机证据前一律标“未验证”。
> **依据**：`docs/decisions.md` 的 D-03/D-06/D-08/D-10/D-13 与 H-04/H-06/H-08/H-11/H-14（按编号引用；该文件仍在修改，不写行号）；`app/build.gradle.kts`、`version.properties`、`keystore.properties.example`、`docker-build.sh`、`docker/Dockerfile`、`.github/workflows/check.yml`、`.github/workflows/release.yml`、`.gitignore`、`app/src/main/AndroidManifest.xml`；GitHub 上的工作流运行记录（核对命令见 §1.1）。
> **规则状态**：以下 tag/versionCode 规则仍是临时默认，正式生效需维护者确认 H-14。

---

## 1. 事实基线

### 1.1 当前状态

下表是 2026-12-05 逐项核对的结果，每行都附了核对方法；照着执行时若与现状不符，以重新核对的结果为准并回头更新本表。

| 项目 | 当前值 | 证据 |
|---|---|---|
| 包名 / namespace | `io.github.lionelsy.zoteroreader`。2026-12-04 由改名前的包名变更而来（D-16）；改名前的构建是另一个应用（§7） | `app/build.gradle.kts:73,77`；`docs/decisions.md` 的 D-16；`git log --oneline -4` |
| SDK | `compileSdk=35`、`minSdk=26`、`targetSdk=35` | `app/build.gradle.kts:74,78-79` |
| 版本字段 | `versionCode=2`、`versionName="1.0.1"`，唯一来源是根目录 `version.properties`；**未发布** | `version.properties:4-5`；`app/build.gradle.kts:17-33` 读取并校验，文件缺失或值非法时配置阶段以 `GradleException` 失败 |
| 签名配置 | 可选 `signingConfigs.release`：根目录 `keystore.properties` 存在且 `storeFile`/`storePassword`/`keyAlias`/`keyPassword` 四个键齐全时启用；文件不存在时 release 仍产出**未签名** APK。仓库当前没有这个文件，所以 CI 与本地 Docker 构建都产出未签名包。仓库外的 keystore 在构建容器里不可见（§5.3 第 6 条） | `app/build.gradle.kts:35-70,86-102`；`keystore.properties.example`；`.gitignore:31` |
| 本地构建入口 | 发布候选的本地入口仅 `docker-build.sh`：镜像内通过 **`./gradlew`** 执行，不是镜像自带的 `gradle` | `docker-build.sh:21-25,64-65`；`docker/Dockerfile:53-56` 明确写“builds do NOT use this binary” |
| CI 入口 | `check.yml`（每次 push/PR：测试 + lintRelease）；`release.yml`（`v*` tag 或手动：测试 + lint + assembleRelease） | `.github/workflows/check.yml:7-10,61-62`；`.github/workflows/release.yml:12-15,79-80` |
| Wrapper | Gradle 8.11.1，发行包 SHA-256 固定 | `gradle/wrapper/gradle-wrapper.properties:9-10` |
| 镜像工具链 | JDK 17（temurin）、API 35、镜像内安装 Build Tools 35.0.0。AGP 8.7.3 没有声明 `buildToolsVersion`，所以构建实际使用哪一版 Build Tools 由 AGP 的默认值决定，不一定是镜像里的 35.0.0；本次没有复核实际版本 | `docker/Dockerfile:1,8,103-106`；`build.gradle.kts:2`；`grep -rn "buildToolsVersion" --include="*.kts" .` 无命中（退出码 1） |
| CI 运行记录 | 仓库历史在 2026-12-06 做公开准备时压缩成了一个提交。压缩之前 `check` 工作流 9 次运行全部通过，那些提交与运行记录不在仓库里，不作为可复核的记录；压缩后的提交以 `gh run list` 的结果为准。`release` 工作流**没有运行记录** | `gh run list --repo Lionelsy/zotero-reader-android --limit 20`；`gh run view <run-id> --repo Lionelsy/zotero-reader-android --json jobs` |
| 单元测试 | 此前记录的 `OneDriveGraphClientTest` 契约冲突已解决：现用例 `primaryPath404_fallsBackToChildren_filtersZoteroHiddenFiles_andRejectsRenamedPdf` 断言“改名 PDF 不得被自动选中”，上面三次 CI 运行都包含它。测试数量不写进本文，以 CI 或本地门禁的报告为准 | `app/src/test/java/io/github/lionelsy/zoteroreader/data/onedrive/OneDriveGraphClientTest.kt`；`.github/workflows/check.yml:62` |
| 本地产物 | `app/build/` 与 `dist/` 都是本机构建缓存，里面有什么以 `ls` 为准，不构成候选。截至 2026-12-05，`dist/` 里没有暂存的 APK 与 NOTICE（旧的已移走）。候选 APK 的大小与 SHA-256 在冻结时现场记录（§4.3），不在本文保存 | `ls dist/ app/build/outputs/apk/*/`；`.gitignore:2-4` |
| Git | 远端 `origin` 指向 GitHub 上的仓库 `Lionelsy/zotero-reader-android`（可见性以 GitHub 设置为准），`main` 与 `origin/main` 一致；没有 tag，没有 GitHub Release。工作区有未提交修改时，当时的 HEAD 不能作为候选，冻结前必须重新核对 | `git remote -v`；`gh repo view Lionelsy/zotero-reader-android --json visibility`（2026-12-06 压缩时为 `PRIVATE`）；`git ls-remote --tags origin`（空）；`gh release list --repo Lionelsy/zotero-reader-android`（空）；`git status --porcelain` |
| 备份 | `allowBackup=false`、`fullBackupContent=false`、`dataExtractionRules` 指向排除规则 | `app/src/main/AndroidManifest.xml` 的 `<application>` 三个属性；`app/src/main/res/xml/data_extraction_rules.xml:6-19` |
| 配置备份 | 设置页「配置备份（重装 / 换机）」可以导出与导入：Zotero Key 与账号信息、OneDrive 的 Client ID / 云端路径 / 刷新令牌 / 账号显示信息、四项阅读偏好。**不在备份里**：文库、笔记、批注、阅读进度、已下载 PDF、本地文件夹（SAF）授权。改名前的包导出的备份不能导入 | `app/src/main/java/io/github/lionelsy/zoteroreader/data/backup/ConfigBackup.kt:40,176,193,373-374`；`app/src/test/java/io/github/lionelsy/zoteroreader/data/backup/ConfigBackupTest.kt:85`（`apply_rejectsABackupFromAnotherPackage`）；设置页 `ConfigBackupCard` |
| 构建产物排除 | `app/build/`、`build/`、`dist/`、`*.jks`、`*.keystore`、`keystore.properties`、`*.p12`、`*.pem` 均已忽略 | `.gitignore:2-4,29-33` |

> 关于此前记录的“门控失败”：那是 2026-12-03 的旧状态，当时的测试期望 `/children` 在文件名不匹配时按“最大文件”兜底，与 `docs/attachment-match-contract.md:79` 的 I2 规则（不得以“最大文件”等与名称无关的理由兜底）冲突。该冲突已通过改写测试解决（用例名见上表），CI 在上面三个提交上都通过。本文不再保留旧的大小、哈希与“不得冻结”的叙述；候选能不能冻结，只看冻结当时的工作区与门禁结果。

`applicationId` 已于 2026-12-04 变更为 `io.github.lionelsy.zoteroreader`（D-16）；应用名仍是 `Zotero Reader`（`app/src/main/res/values/strings.xml`）。再改 `applicationId` 等于再换一次应用身份，会同时破坏原位升级与 `zoterood://oauth/callback` 回调归属（`docs/decisions.md` 的 H-05）。

### 1.2 临时默认（未经维护者正式确认）

| 事项 | 临时默认 | 正式决定 |
|---|---|---|
| 许可证 | LICENSE 暂按 Apache-2.0 处理 | H-01 |
| 应用名 / 包名 | 保留 `Zotero Reader` 与 `io.github.lionelsy.zoteroreader` | H-02 / H-05 |
| 首发渠道 | 只准备 GitHub Releases **草稿**；不推送、不发布 | H-08 |
| 隐私政策 | 暂不部署公网 URL，应用内展示本地文本 | H-03 |
| OneDrive Client ID | 继续使用用户自填 Azure Client ID；公共 Client ID 延期 | H-07 |
| release 签名 | 默认不签名（无 `keystore.properties`）；维护者提供正式 keystore 后经 `keystore.properties` 启用 | H-04 |
| 设备验证 | 无真机/模拟器，设备项标记未覆盖 | 设备 Gate |
| 商店 / tag | 不提交 F-Droid/Play，不创建远端 tag | H-08 |

任何一项被维护者改变，都要回到本文对应章节重写规则，而不是在发布现场临时决定。

---

## 2. 版本号规则

### 2.1 唯一来源

根目录 `version.properties` 是版本号唯一来源：

```properties
versionCode=2
versionName=1.0.1
```

`app/build.gradle.kts` 在配置阶段读取它并赋给 `defaultConfig.versionCode` / `versionName`（`app/build.gradle.kts:17-33`）；文件缺失、`versionCode` 不是正整数或 `versionName` 为空时，配置阶段直接失败（`GradleException`）。不要在 `app/build.gradle.kts`、`AndroidManifest.xml`、`strings.xml`、README 或 CI 里另写一份字面量；需要展示版本时读 `BuildConfig.VERSION_NAME` / `VERSION_CODE`。

写入规则：

- 每行一个 `key=value`，`#` 开头为注释；
- `versionCode` 写十进制整数；`versionName` 直接写值，**不要加引号**——Java `Properties` 会把引号当成值的一部分；
- 等号两侧不要留空格（值尾空格会被保留）。

> **CI 已同步**：`.github/workflows/release.yml:54-69` 的 tag 校验从 `version.properties` 读取
> `versionName`，与本节规则一致；读不到值时失败关闭。`release.yml` 还没有运行记录（§1.1），
> 这段校验尚未在 GitHub Actions 上实际执行过。

### 2.2 `versionName`

采用 `MAJOR.MINOR.PATCH`，纯 ASCII，无空格、无中文：

- `MAJOR`：不兼容变更，例如数据库 schema 破坏性迁移、`applicationId` 变更、权限/隐私模型变更。
- `MINOR`：向后兼容的功能新增。
- `PATCH`：向后兼容的修复。
- 预发布：可加 `-alpha.N`、`-beta.N`、`-rc.N`（如 `1.0.0-rc.1`），只用于 GitHub pre-release；正式稳定版**不得**带后缀。
- 当前为 `1.0.1`，未发布。相对从未发布的 `1.0.0` 快照，它不只是 PATCH：有功能新增（设置页「配置备份」的导出与导入、换 Zotero 账号前先确认等，见 `README.md`「1.0.1 本轮变更」与 `CHANGELOG.md` 的 `[Unreleased]`），并且 `applicationId` 已变更（D-16）。因为 `1.0.0` 从未发布，版本号要不要按上面的 MAJOR/MINOR 语义调整，由维护者在 H-14 里决定；本文没有改版本号。

`versionName` 只影响展示与 tag，不参与 Android 的升级判定；升级判定看 `applicationId`、签名证书和 `versionCode`。

### 2.3 `versionCode`

`versionCode` 是正整数，从 1 开始，只增不减：

1. `1.0.0` = `1`：从未离开本机（无 tag、无 Release、无分发），已作废；不要再把 `1` 分配给新包。当前 `1.0.1` = `2`，已写入 `version.properties`。
2. 此后每产生一个**离开本机**的构建（含 GitHub draft 附件、pre-release、正式 release），`versionCode` 至少 +1。
3. 永不复用、永不回退、永不为两个不同内容的 APK 使用同一个 `versionCode`。
4. 本地演练构建（未上传、未分发）不占用版本号，产物文件名加 `-local` 或 `-rehearsal`，且不得外发。
5. 首发版本采用**线性递增**，不采用 `major*10000+...` 之类的推导公式；版本映射以 §2.5 表格为准。若维护者日后改成推导公式，属于 H-14 的策略变更，必须重列表格并保证大于所有已发布值。

映射（线性，当前生效值加粗）：

| versionName | versionCode |
|---|---|
| 1.0.0 | 1（作废，未使用） |
| **1.0.1** | **2（当前）** |
| 1.1.0 | 3 |
| 2.0.0 | 4 |

CI **不会**自动递增 `versionCode`。递增是手工提交，必须和代码变更在同一个提交里完成。

### 2.4 递增流程

同一提交内完成，缺一不可：

1. 只改根目录 `version.properties` 的 `versionName` 与 `versionCode`（`app/build.gradle.kts` 不再持有字面量）；
2. 在 §2.5 表格追加一行（日期、提交 SHA、tag、渠道、状态）；
3. 同步更新根目录 `CHANGELOG.md`（继续使用 Keep a Changelog 的 `[Unreleased]` / 版本小节）；
4. 通过 P07 验收、跑完 §4.2 门禁后再打 tag（§3）；
5. 重新构建、签名、记录 APK SHA-256（§5.5）。

已发布版本不得回改字段；发现错误只能发新版本。若需纠正已公开版本，递增 `versionCode` 并记录原版本状态（`docs/decisions.md` §4.4「关键路径与返修」）。

### 2.5 版本记录

| versionName | versionCode | 日期 | 提交 SHA | tag | 渠道 | 状态 |
|---|---|---|---|---|---|---|
| 1.0.0 | 1 | — | — | — | 未使用 | 作废（从未发布；`versionCode 1` 不得再分配） |
| 1.0.1 | 2 | 未定 | 未冻结 | 无 | GitHub Releases（草稿，计划） | 未发布（当前候选） |

> 本表是发布记录的唯一清单。没有表行、没有 tag、没有签名指纹的版本，不得对外称为“已发布”。
> 打 tag 前必须把工作区改动提交并让 `git status --porcelain` 为空，否则 tag 指向的提交与构建内容不一致。

---

## 3. Tag 命名与创建

### 3.1 命名

- 格式：`v` + `versionName`，例如 `v1.0.0`、`v1.0.1`、`v1.1.0`、`v2.0.0`。
- 预发布：`v1.0.0-rc.1`、`v1.0.0-beta.2`。
- 不用 `1.0.0`（缺 `v`）、不用 `release-1.0.0`、不用日期 tag。
- tag 名去掉前缀 `v` 后必须与 `version.properties` 的 `versionName` **逐字符相等**。

这条不是建议而是 CI 硬校验：推 `v*` tag 会触发 `release.yml`，它的第一步失败关闭条件就是 tag 去 `v` 后与 `versionName` 全等（`.github/workflows/release.yml:51-69`）。`v1.0.0-rc.1` 对应 `versionName=1.0.0-rc.1`，不能对应 `1.0.0`。

> **已同步**：`release.yml:54-69` 现在从 `version.properties` 读取 `versionName`（见 §2.1），不再依赖 `app/build.gradle.kts`；`release.yml` 还没有运行记录，这段校验尚未在 GitHub Actions 上实际执行过。

### 3.2 创建规则

- 使用 annotated tag，消息包含 versionCode：

  ```bash
  git tag -a v1.0.1 -m "1.0.1 (versionCode 2)" <RC_COMMIT_SHA>
  ```

- tag 必须指向**实际产出签名 APK 的那个提交**，并在 §2.5 记录该 SHA；不要在 tag 之后又改代码再复用旧 tag。
- tag 一经发布不可移动、不可删除、不可覆盖。构建错误时递增 PATCH 与 `versionCode`，打新 tag。
- **未经维护者授权不创建任何 tag**，包括本地 tag（`docs/decisions.md` §5.2：正式仓库不创建 tag，本地 tag 仅限临时演练副本，且不得推送）。若需演练 `git tag` 语法，只能在临时 clone/worktree 中做，演练后删除整个副本，不得在发布仓库留下 tag。
- 未经授权禁止 `git push --tags`、`git push origin <tag>`。

### 3.3 验证与 CI 联动

授权后（且仅在授权后）执行：

```bash
git tag --list
git show --stat v1.0.1
git rev-list -n 1 v1.0.1     # 应与 §2.5 记录的 RC SHA 相同
```

推送 tag 后会发生什么，必须提前知道：

1. `release.yml` 在 `v*` tag 上自动运行，重新执行 `:app:testDebugUnitTest :app:lintRelease :app:assembleRelease`（`release.yml:12-15,79-80`）。
2. 工作流 token 是 `contents: read`（`release.yml:18-19`），**不能创建 tag、Release 或上传 release 资产**。
3. 工作流强制要求产出物是 `*-unsigned.apk`，出现已签名 APK 会直接失败（`release.yml:100-106`）。
4. 因此：**推 tag 不等于发布**，它只是重跑一遍可复现门禁（构建、许可打包校验、许可门禁，`release.yml:79-189`），通过后留下未签名产物与许可材料（`:191-199`），以及无论成败都留下的测试/lint 报告（`:201-220`）。正式发布仍走 §8 的人工步骤。

手动 `workflow_dispatch` 触发时没有 tag，`if: startsWith(github.ref, 'refs/tags/')` 为假（`release.yml:55`），tag/versionName 一致性检查会被跳过——所以手动触发**不能**替代 tag 校验。

以上三条验证命令尚未执行过（仓库没有 tag）。

---

## 4. Docker 未签名 Release 构建

### 4.1 唯一本地入口

发布候选只用 `docker-build.sh`，不要在宿主机装 Gradle/Android SDK 另起一套。脚本固定 `linux/amd64` 镜像、Gradle 缓存卷与 Debug 签名卷（`docker-build.sh:5-11,48-65`）。

构建实际执行的是**容器内的 `./gradlew`**，不是镜像里的 `gradle` 二进制：

- `docker-build.sh:21-25` 的注释与 `:64-65` 的 `./gradlew "${GRADLE_TASKS[@]}" --no-daemon --stacktrace`；
- `docker/Dockerfile:52-56` 写明镜像里的 Gradle 安装“builds do NOT use this binary”，只用于在镜像内重新生成 Wrapper。

脚本会在运行前检查 Wrapper 三件套是否存在、必要时补 `+x`（`docker-build.sh:26-46`），然后用传入任务**替换**默认任务（`:12-19`），不是追加。

宿主机直接跑 `./gradlew` 只适合快速迭代，不作为发布依据（`CONTRIBUTING.md`）。

### 4.2 Release 构建（默认未签名）

单任务：

```bash
bash docker-build.sh :app:assembleRelease
```

P02 底座完整门（`docs/decisions.md` 的「P02 底座」一节）：

```bash
bash docker-build.sh :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

产物名取决于根目录是否存在 `keystore.properties`：

| 条件 | 产物 | 可分发 |
|---|---|---|
| 无 `keystore.properties`（CI、默认） | `app/build/outputs/apk/release/app-release-unsigned.apk` | 否 |
| `keystore.properties` 存在且四个键齐全 | `app/build/outputs/apk/release/app-release.apk`（已签名） | 仅在 P07 验收 + 维护者授权后；并且只在 keystore 对构建进程可见时才成立——用 Docker 时目前不成立（§5.3 第 6 条） |

- 产物是不是未签名、版本对不对，构建后现场核对，不要沿用本文或别处的旧记录：
  - `unzip -l <apk> | grep -E "META-INF/.*\.(RSA|DSA|EC|SF)$"` 无输出（退出码 1），且 `tail -c 4096 <apk> | strings | grep -c "APK Sig Block 42"` 无匹配（退出码 1），说明既没有 v1 签名文件，也没有 v2/v3 签名块；
  - `app/build/outputs/apk/release/output-metadata.json` 里的 `versionCode`/`versionName`/`applicationId` 与 `version.properties:4-5`、`app/build.gradle.kts:77` 一致。

  这两条核对方法在 2026-12-05 对当时本地的未签名包跑通过（两条 grep 均退出 1），只说明那一个文件未签名，不代表之后构建出的包。
- 无签名配置时 release 产物**未签名**，不能安装、不能分发，只能作为 §5.2 签名演练的输入。
- 有签名配置时，`keystore.properties` 的任一键缺失或 `storeFile` 指向不存在的文件都会让**配置阶段**失败（此时任何 Gradle 任务都跑不了）；不会回退到未签名、debug 或演练证书（§5.3）。
- 冻结候选前要求工作区干净、基于已提交 SHA：`git status --porcelain` 为空，并记录 `git rev-parse HEAD`。工作区不干净时构建出的包不能作为任何发布候选。
- 产物留在 `app/build/` 或 `dist/`（均已 gitignore）。不要提交 APK/AAB，不要把 `app/build` 纳入提交。
- 构建失败时不得靠改版本号、删测试或放宽 lint 来“变绿”；失败原样记录并交维护者。

### 4.3 产物归档

未签名构建的本地暂存（**只用于签名演练，不得上传 Release**）：

```bash
mkdir -p dist/release-materials
cp app/build/outputs/apk/release/app-release-unsigned.apk dist/release-materials/
cp LICENSE NOTICE dist/release-materials/
cp third_party/licenses/MPL-2.0.txt \
   third_party/licenses/okhttp-publicsuffix-NOTICE.txt \
   third_party/licenses/protobuf-BSD-3-Clause.txt \
   dist/release-materials/
(
  cd dist/release-materials
  shasum -a 256 app-release-unsigned.apk LICENSE NOTICE MPL-2.0.txt \
    okhttp-publicsuffix-NOTICE.txt protobuf-BSD-3-Clause.txt > SHA256SUMS.txt
)
```

若本次启用了签名配置，源文件是 `app-release.apk`，归档时必须改名带版本号（§8.2），不要与未签名包混淆。`SHA256SUMS.txt` 必须按**最终资产名**在该暂存目录内生成：`gh release create` 按 basename 上传，直接用仓库内 `third_party/licenses/...` 相对路径生成会让下载后的 `shasum -c` 找不到文件。

APK 内的 `assets/licenses/` 由构建打包，release 工作流会在上传前解包校验；本地归档时仍以仓库根 `LICENSE`/`NOTICE` 与 `third_party/licenses/` 为准，不要复制 `app/build/` 里的中间产物。

`dist/` 为本地目录（`.gitignore:4`），不进入版本库。截至 2026-12-05，里面没有暂存的 APK 与 NOTICE（旧的已移走），需要暂存时从上面的步骤重新执行。

**暂存清单规则**：往 `dist/` 里暂存任何产物时，在同目录维护 `MANIFEST.md`，逐个登记文件名、大小（字节）、SHA-256、`versionName`/`versionCode`、`applicationId`、来源提交与生成命令；从 `app/build/` 复制来的文件要注明是否与源文件逐字节一致（用 `cmp` 核对）。清单只放在 `dist/` 里，具体的哈希与大小**不写进版本文档**，本文只保留这条规则。`dist/` 里的旧产物移走时，清单与 `SHA256SUMS` 同步作废，不要留下指向已不存在文件的条目。

### 4.4 CI 的 release 工作流

`release.yml` 是“未签名构建 + 许可材料 + 报告”，不是发布流水线：

- 环境：`ubuntu-latest`、JDK 17、API 35 + Build Tools 35.0.0（`release.yml:28,37-49`）。注意：两边都安装了 35.0.0，但 AGP 8.7.3 没有声明 `buildToolsVersion`，实际使用的版本由 AGP 的默认值决定（见 §1.1），所以“与本地镜像同版本”只对已安装的 35.0.0 成立。
- 构建命令与 §4.2 完整门完全一致（`release.yml:79-80`）。
- 许可校验：`release.yml:88-135` 先用 `cmp` 确认 `app/src/main/assets/licenses/` 的五个副本与仓库源文件逐字一致，再从构建出的 APK 解包 `assets/licenses/LICENSE`、`NOTICE`、`MPL-2.0.txt`、`okhttp-publicsuffix-NOTICE.txt`、`protobuf-BSD-3-Clause.txt` 与 `INDEX.txt`，逐一 `cmp`。任一缺失或内容不同都会失败关闭，APK 不会上传。
- 产出校验与暂存：目录内必须恰好一个 APK，且文件名必须以 `-unsigned.apk` 结尾，否则失败（`release.yml:91-107`）；随后在 `release-materials/` 暂存 APK、`LICENSE`、`NOTICE`、三份第三方文本与 `SHA256SUMS.txt`，并把 `SHA256SUMS.txt` 的每一行写进 Step Summary（`release.yml:137-172`）。`SHA256SUMS.txt` 覆盖暂存目录内的全部文件。
- 许可门禁（H-22、H-47）：`release.yml:174-189` 运行 `scripts/license-check.sh --runner gradle`，把解析出的 release 运行时依赖清单与 `NOTICE` §3.1/§3.2 的坐标做集合比对，并把 APK 内 OkHttp 自带的 PSL NOTICE 与 `third_party/licenses/` 的副本逐字节比较。它排在产物上传之前：检查失败时整次运行失败，而且没有 APK 产物可下载（2026-12-06 之前是先上传、后检查）。步骤顺序由 `ReleaseWorkflowOrderContractTest` 读流程文件钉住，随每次 `check.yml` 运行；工作流本身仍没有运行记录。
- 上传的是 **workflow run artifact** `zoterood-release-unsigned-apk`（`release.yml:191-199`，保留 14 天），不是 Release 资产。它只在上面的每一步都成功之后才上传；单元测试报告与 lint 报告（`release.yml:201-220`）带 `if: always()`，门禁失败时也上传。它包含未签名 APK 与许可材料；**未签名 APK 不得上传到 Release**，许可证文本可以从该 artifact 直接取用。
- **CI 不签名、不发布**：CI 没有 `keystore.properties`（已 gitignore），`app/build.gradle.kts` 因而不注册 `signingConfigs.release`，产物保持 `-unsigned.apk`，与 `release.yml:91-107` 的校验一致。`release.yml:1-9` 的头部注释描述的是 CI 的签名边界，仍成立：不加载 keystore、不引用签名 secret、出现已签名 APK 会失败。
- **没有 GitHub Release 写入权限**：`permissions: contents: read`（`release.yml:18-19`）保证 CI 不能创建 tag 或 release；Release 资产由维护者按 §8.2 手工创建。

推论：GitHub Release 上要挂的 APK 必须是维护者离线用正式 keystore 签好的那一个（§5.3、§8.2）；CI 的 `zoterood-release-unsigned-apk` artifact 只能用于比对构建结果、取许可证文本与取 SHA-256，**不得**把其中的未签名 APK 上传到 Release。

---

## 5. 签名边界：演练证书 vs 正式 keystore

### 5.1 现状

仓库内**没有 keystore、没有口令文件**，但已有**可选的** `signingConfigs.release`：只有根目录 `keystore.properties` 存在且四个键齐全时，`app/build.gradle.kts` 才注册签名配置并把 release 构建类型指向它；文件不存在时 `assembleRelease` 仍产出未签名包。正式 keystore 与演练证书都由维护者保管在**仓库外**（§5.2、§5.3）；2026-12-05 核对时根目录没有 `keystore.properties`。任何“已签名”的说法都必须附 `apksigner verify --print-certs` 输出，否则不成立。

### 5.2 演练证书（仅内部验证签名路径）

用途：验证“签名 → 校验 → 同签名覆盖安装”的机械流程。**不是发布证书**（D-06，`docs/decisions.md`）。

演练前确认根目录**没有** `keystore.properties`，否则 Gradle 会直接尝试产出已签名包（`app-release.apk`），本节的手工签名步骤就没有输入了。

- **存放**：演练证书**不在仓库内**，由维护者保管；需要时由维护者提供。新建或重建演练证书也由维护者在仓库外完成，本文不提供在仓库目录内生成它的步骤。`*.jks`、`*.keystore` 被 `.gitignore:29-30` 忽略只是兜底，不是把它们放进仓库的许可。
- **签名工具**：`apksigner` 随构建镜像提供。容器内路径按 `ANDROID_HOME=/opt/android-sdk`（`docker/Dockerfile:8`）与 `build-tools;35.0.0`（`docker/Dockerfile:103-106`）推断为 `/opt/android-sdk/build-tools/35.0.0/apksigner`，**没有进容器用 `ls` 确认过**。前提是镜像已由 `docker-build.sh:48-53` 构建过。
- **容器看不到仓库外的文件**：`docker-build.sh` 只挂载项目目录（`docker-build.sh:56-65`），所以用演练证书签名时，必须由维护者在运行时把证书所在目录只读挂载进容器。下面是命令模板，`<...>` 都是占位符，**这组命令没有执行过**：

  ```bash
  # <演练证书目录>、<演练证书文件名>、<alias>、<口令文件> 由维护者提供，不写进仓库。
  # <口令文件> 放在仓库外，每行一个 NAME=VALUE，含 REHEARSAL_STORE_PASS 与 REHEARSAL_KEY_PASS。
  docker run --rm -it \
    -v "$PWD:/workspace" \
    -v "<演练证书目录>:/keystore:ro" \
    --env-file "<口令文件>" \
    -w /workspace \
    zoterood-android-builder:latest \
    /opt/android-sdk/build-tools/35.0.0/apksigner sign \
      --ks "/keystore/<演练证书文件名>" \
      --ks-key-alias <alias> \
      --ks-pass env:REHEARSAL_STORE_PASS \
      --key-pass env:REHEARSAL_KEY_PASS \
      --out dist/ZoteroOneDriveAndroid-1.0.1-rehearsal.apk \
      app/build/outputs/apk/release/app-release-unsigned.apk

  docker run --rm -v "$PWD:/workspace" -w /workspace \
    zoterood-android-builder:latest \
    /opt/android-sdk/build-tools/35.0.0/apksigner verify --verbose --print-certs \
    dist/ZoteroOneDriveAndroid-1.0.1-rehearsal.apk
  ```

- 口令只经环境变量或交互输入传入。不写进仓库、脚本、README、CI 日志、issue 或 release notes。
- 文件名必须含 `rehearsal`，不得改名冒充正式包。
- 硬性边界：
  - 不得上传为 GitHub Release 资产；
  - 不得分发给任何用户；
  - 不得作为真实用户升级链的基线；
  - 不得把演练证书指纹写进“正式指纹”记录；
  - 演练证书丢失只影响下一次演练，重建即可；但重建后旧演练包无法覆盖安装，这是预期行为。

### 5.3 正式 keystore（H-04，由维护者提供）

维护者必须提供并书面确认：keystore 文件、alias、store 口令、key 口令、有效期、保管人、离线备份位置；以及是否启用 v3/Play App Signing（`docs/decisions.md` 的 H-04）。

接入方式（已实现，见 `app/build.gradle.kts:35-70,86-95` 与 `keystore.properties.example`）：

1. 把 keystore 放在**仓库外**；`storeFile` 写绝对路径，或相对项目根（`ZoteroOneDriveAndroid/`）的路径。
2. `cp keystore.properties.example keystore.properties`，填入真实值。`keystore.properties` 已 gitignore（`.gitignore:31`），不得提交、不得上传 CI、不得贴进 issue 或日志。
3. 四个键：`storeFile`、`storePassword`、`keyAlias`、`keyPassword`。缺任一键时配置阶段失败，不静默产出未签名包；`storeFile` 指向的文件不存在也失败。错误信息只含键名与路径，不回显口令。
4. 构建：`bash docker-build.sh :app:assembleRelease`。有签名配置时产物是 `app-release.apk`；没有该文件时是 `app-release-unsigned.apk`。注意：用 Docker 时这条路现在走不通，见第 6 条。
5. 验证并记录：`apksigner verify --verbose --print-certs <apk>`，指纹与 DN 记入 `docs/release/signature-record.md` 和 §5.5。
6. **Docker 限制（未解决）：通过仓库规定的构建入口，现在做不出本地签名的 release 包。**
   - `app/build.gradle.kts` 只认根目录的 `keystore.properties`：文件存在时读取四个键（`app/build.gradle.kts:40-57`），并要求 `storeFile` 指向的文件真实存在，否则在配置阶段抛 `GradleException`（`:65-69`）。没有环境变量之类的其他入口，文件存在时也不会回退成未签名。
   - `docker-build.sh` 只把项目目录挂进容器（`docker-build.sh:56-65`，`-v "${SCRIPT_DIR}:/workspace"`），Gradle 在容器里运行，看不到仓库外的任何文件。
   - 正式 keystore 与演练证书按规则都放在仓库外（上面第 1 条、§5.2）。所以只要根目录留着一份指向仓库外 keystore 的 `keystore.properties`，`bash docker-build.sh …` 的**任何**任务（包括单元测试和 lint）都会在配置阶段以 `storeFile does not exist` 失败；删掉该文件才恢复未签名构建。
   - 结论：**目前只能得到未签名 APK。** 要打通，需要维护者做下面之一，三者都不在本文的修改范围内：
     1. 给 `docker-build.sh` 增加一个可选的只读挂载，把仓库外的 keystore 目录带进容器，`keystore.properties` 的 `storeFile` 写容器内路径；
     2. 用 Docker 构建未签名 APK，再由维护者在能访问 keystore 的环境里用 `apksigner sign` 手工签名（同样要把 keystore 挂进容器，或改在有 Android SDK 的机器上做）；
     3. 在装有 JDK 17 + Android SDK 的宿主机直接执行 `./gradlew :app:assembleRelease`——这违反“构建统一走 Docker”，不建议。
   - 不要为了绕开它把 keystore 拷进仓库目录，哪怕是已 gitignore 的 `dist/`：那违反上面第 1 条。

边界：

- keystore 与口令放在仓库外；仓库只提交读取逻辑（`app/build.gradle.kts`）与占位模板（`keystore.properties.example`），不提交密钥材料。
- 文件缺失时回退为**未签名**（保证 CI 与无密钥环境仍能 `assembleRelease`），但绝不回退到 debug 或演练证书；文件存在但不完整时失败关闭。
- 日志不打印口令；`storeFile`、alias 之外的值不打印。
- **CI 不得签名**：CI 没有 `keystore.properties`，`release.yml:91-107` 也会在出现已签名 APK 时失败。正式签名是维护者的离线步骤，不要为了“自动化”把密钥放进 Actions secrets。
- 正式证书一旦用于公开发布，不能更换（Android 以证书识别应用身份）。丢失即无法再发布同包名更新；备份至少两份、异地/离线保存。

### 5.4 可分发判定

| 签名身份 | 可安装 | 可分发给用户 / 上传 GitHub Release |
|---|---|---|
| 未签名 | 否 | 否 |
| Debug 证书 | 是（仅 debug 包） | 否 |
| 演练证书 | 是 | **否**（仅本机升级演练） |
| 正式 keystore + P07 验收 + 维护者授权 | 是 | 是 |

### 5.5 证书与产物记录（P07 填写）

每个正式候选记录：证书 SHA-256 指纹、DN、有效期、alias、`versionName`/`versionCode`、APK SHA-256、构建提交 SHA、构建命令、构建人/日期。演练证书另表记录，标注 `REHEARSAL`。

---

## 6. 同签名原位升级

### 6.1 条件

`adb install -r`（或系统更新）能保留数据，必须同时满足：

1. `applicationId` 相同；
2. 签名证书相同（同一 keystore + 同一 alias）；
3. 新包 `versionCode` ≥ 已安装值；
4. 不是 `debuggable` 与正式包混装。

缺任一条，Android 会拒绝安装或要求卸载。

### 6.2 升级矩阵

| 已安装 → 新包 | 结果 | 本地数据 |
|---|---|---|
| Debug → 正式签名 | `INSTALL_FAILED_UPDATE_INCOMPATIBLE`（证书不同） | 必须卸载，全部丢失 |
| 演练签名 → 正式签名 | 同上 | 必须卸载，全部丢失 |
| 正式 v1 → 正式 v2（同证书，versionCode 递增） | `adb install -r` 成功 | 保留 |
| 正式 v2 → 正式 v1（versionCode 回退） | `INSTALL_FAILED_VERSION_DOWNGRADE` | 不允许；不要用 `-d` 绕过 |

debug 包用的是 Docker 卷 `zoterood-android-debug-home` 里的 debug 密钥（`docker-build.sh:7-11,61`）。此前有记录把该证书解析为 `CN=Android Debug`、SHA-256 `06:F9:…:A5`（`docs/decisions.md` §1.1「升级」行与 §2.4），本文没有重新解析。它与之后的任何正式 keystore 都不是同一把钥匙，因此 **debug 用户不存在原地升级到正式版的路径**（改名后的同包名 debug 用户见 §7）。

### 6.3 演练步骤（需真机，尚未执行）

演练需要两个**同证书、versionCode 递增**的包。不要改发布仓库的 `version.properties`（当前 `versionCode=2`）；在临时 worktree 里操作：

```bash
git worktree add /tmp/zoterood-upgrade HEAD
# 基线包：worktree 保持 versionCode=2、versionName=1.0.1 不变
bash /tmp/zoterood-upgrade/docker-build.sh :app:assembleRelease
cp /tmp/zoterood-upgrade/app/build/outputs/apk/release/app-release-unsigned.apk \
   dist/ZoteroOneDriveAndroid-1.0.1-vc2-unsigned.apk
# 升级包：在 worktree 的 version.properties 里把 versionCode 改为 3（versionName 可保持 1.0.1）
bash /tmp/zoterood-upgrade/docker-build.sh :app:assembleRelease
cp /tmp/zoterood-upgrade/app/build/outputs/apk/release/app-release-unsigned.apk \
   dist/ZoteroOneDriveAndroid-1.0.1-vc3-unsigned.apk
# 用同一把演练证书分别签出 1.0.1-vc2-rehearsal.apk 与 1.0.1-vc3-rehearsal.apk，见 §5.2
```

真机步骤：

```bash
adb install dist/ZoteroOneDriveAndroid-1.0.1-vc2-rehearsal.apk        # 基线
# 在设备上写入可识别的数据：同步文库、打开一篇 PDF、记录阅读位置
adb install -r dist/ZoteroOneDriveAndroid-1.0.1-vc3-rehearsal.apk     # 同证书、versionCode 更大
adb shell dumpsys package io.github.lionelsy.zoteroreader | grep -E "versionCode|versionName"
```

通过标准：安装成功、版本号为新值、文库/笔记/凭据/PDF 缓存/阅读进度仍在。任一丢失即视为升级演练失败，回 P07 排查。演练结束删除 worktree（`git worktree remove /tmp/zoterood-upgrade`），发布仓库不得留下任何 tag，也不得留下对 `version.properties` 的演练改动。

### 6.4 Docker Debug 签名卷

`zoterood-android-debug-home` 保存现有 debug 签名私钥（`docker-build.sh:7-11`，挂载于 `:61`）。删除该卷会让之后所有 debug 包换证书，连 debug 增量更新也必须先卸载。该卷的保留/交接见 H-11（`docs/decisions.md`）；任何“清理 Docker”操作都不得删除它。脚本末尾的清理注释也单独警告了这一点（`docker-build.sh:70-75`）。

---

## 7. 旧 Debug 用户：卸载风险

### 7.1 风险事实

- 能构建出的 debug APK（`app/build/outputs/apk/debug/app-debug.apk`）使用 Debug 证书，不是可发布制品；它的大小与哈希每次构建都会变，不在本文记录。
- 存在**两类**旧用户，处境不同，不能混为一谈：
  - **改名前安装的包**：`applicationId` 是改名前的包名，与现在的 `io.github.lionelsy.zoteroreader` 是两个不同的应用（D-16，`docs/decisions.md`）。两个应用的桌面名都叫 `Zotero Reader`，装上正式版后桌面会同时出现两个。新包不会覆盖它；它导出的配置备份带着旧的包名，新应用会拒绝导入，提示“这个备份来自另一个应用，不能导入”（`ConfigBackup.kt:373-374`；用例 `apply_rejectsABackupFromAnotherPackage`，`ConfigBackupTest.kt:85`）。**这批用户只能重新配置**：卸载旧应用，在新应用里重新填写 Zotero API Key、Azure Client ID，重新登录 OneDrive、重新授权本地文件夹并同步。
  - **改名后的同包名 debug 包**：与正式包 `applicationId` 相同但证书不同，覆盖安装会失败，路径是**先导出再卸载**：卸载前在设置页「配置备份（重装 / 换机）」导出加密备份，安装正式版后导入，可恢复 Zotero Key、OneDrive 登录与阅读偏好。
- 两个应用同时存在时都会响应 `zoterood://oauth/callback`（改名前后清单里的回调地址相同），浏览器可能要求选择应用；改名前的用户应卸载旧应用。
- 配置备份**能**恢复的只有凭据与偏好：Zotero Key 与账号信息、OneDrive 的 Client ID / 云端路径 / 刷新令牌 / 账号显示信息，以及缓存上限、自动标签、夜间反色、防截屏四项偏好（`ConfigBackup.kt:182-208`）。
- 卸载会删除下面这些，其中只有标注“可重建”的能找回（`allowBackup=false` 且系统备份与设备迁移全部排除：`app/src/main/AndroidManifest.xml` 的 `<application>`、`app/src/main/res/xml/data_extraction_rules.xml:6-19`）：
  - Room 文库、笔记、批注——可重新同步；
  - `files/pdf_cache/` 下的 PDF——可重新下载；
  - SAF 本地文件夹授权——需重新授权；
  - `isRead` / `lastReadPage` 等阅读进度——**无法恢复**，配置备份里没有。
- 配置备份的加解密与导入逻辑有 JVM 测试（`ConfigBackupTest.kt`），但**没有在真机上验证过**“导出 → 卸载 → 重装 → 导入”的完整往返（`docs/release/device-ui-checklist.md` 的 UI-40、`docs/device-matrix.md` 的 REG-11 都是 `notCovered`）。

### 7.2 发布说明必须包含的告知

正式发布的 release notes 必须有一段等价表述（可直接复制）：

> **从旧 Debug 版升级须知**：旧 Debug 版使用调试证书，无法覆盖安装正式版，需要卸载后重装。卸载前请先分清你装的是哪一种：
>
> - **升级后桌面出现两个“Zotero Reader”**：说明你装的是改名前的版本。它是另一个应用，新版本不会覆盖它；它导出的配置备份**不能**导入新版本。请卸载旧应用、安装新版本，然后重新填写 Zotero API Key、Azure Client ID，重新登录 OneDrive、重新授权本地文件夹并全量同步。
> - **只安装过当前包名的 Debug 版**：卸载前先到设置页「配置备份（重装 / 换机）」导出加密备份，安装正式版后导入，可恢复 Zotero Key、OneDrive 登录与阅读偏好。
>
> 两种情况下的卸载都会删除本地文库、笔记与批注、已下载 PDF、本地文件夹授权和阅读进度。文库与 PDF 可以重新同步、重新下载，本地文件夹可以重新授权；**阅读进度（已读标记、上次阅读页码）无法恢复**。

### 7.3 支持口径

- 不要建议用户“直接覆盖安装”，也不要建议 `adb install -r -d`；证书不同，强制降级参数无效。
- 不要引导用户清除应用数据来“修复”升级失败；那同样会丢数据。
- 不要让改名前的用户去尝试“先导出再导入”——他们的备份导不进新应用，直接按“重新配置”引导。
- 不要建议两个应用长期并存：它们会同时响应 `zoterood://oauth/callback`。
- 不得把 debug APK 作为 GitHub Release 资产发布。
- 若未来要让 debug 与正式包共存，需要改 `applicationId`（如加 `.debug` 后缀），这会牵动 OAuth scheme 归属与升级策略（H-05），必须单独立项，不能顺手改。

---

## 8. GitHub Releases 草稿步骤（仅授权后执行）

### 8.1 前置条件（缺一不可）

- P07 候选已验收，正式签名 APK 已通过 `apksigner` / `aapt` / `apkanalyzer` / `zipalign` 检查；
- 维护者已按 H-08 明确授权 push、tag、创建 release（`docs/decisions.md` 的 H-08）；
- `origin` 已配置（指向 GitHub 上的仓库，可见性见 §1.1）；仓库是否公开、何时公开由维护者按 H-08 决定；
- §2.5 版本记录已填写，release notes 已按 §7.2 写好；
- LICENSE、NOTICE、`third_party/licenses/` 全文与隐私文本已按 H-01/H-02/H-03 处理；`release.yml` 的 APK 内许可校验通过；
- 工作区干净、tag 与 `versionName` 一致、`release.yml` 在同一 tag 上通过（§3.3）。

### 8.2 步骤

1. 冻结候选并记录 SHA：

   ```bash
   git status --porcelain          # 必须为空
   git rev-parse HEAD              # 记为 RC_SHA，与 §2.5 一致
   ```

2. 校验正式签名包、确认许可证已打进 APK，并按最终资产名生成校验和：

   ```bash
   apksigner verify --verbose --print-certs dist/ZoteroOneDriveAndroid-1.0.1.apk
   aapt dump badging dist/ZoteroOneDriveAndroid-1.0.1.apk
   apkanalyzer manifest debuggable dist/ZoteroOneDriveAndroid-1.0.1.apk
   zipalign -c -P 16 -v 4 dist/ZoteroOneDriveAndroid-1.0.1.apk

   # APK 内必须出现 6 个许可文件；内容由 release.yml 的 cmp 校验保证
   unzip -Z1 dist/ZoteroOneDriveAndroid-1.0.1.apk | grep '^assets/licenses/'

   # 先按最终资产名暂存，再在暂存目录内生成校验和，避免 gh release 按 basename
   # 上传后 shasum -c 找不到路径。
   mkdir -p dist/release-materials
   cp dist/ZoteroOneDriveAndroid-1.0.1.apk dist/release-materials/
   cp LICENSE NOTICE dist/release-materials/
   cp third_party/licenses/MPL-2.0.txt \
      third_party/licenses/okhttp-publicsuffix-NOTICE.txt \
      third_party/licenses/protobuf-BSD-3-Clause.txt \
      dist/release-materials/
   (
     cd dist/release-materials
     shasum -a 256 ZoteroOneDriveAndroid-1.0.1.apk LICENSE NOTICE MPL-2.0.txt \
       okhttp-publicsuffix-NOTICE.txt protobuf-BSD-3-Clause.txt > SHA256SUMS.txt
   )
   ```

   期望：`apksigner` 显示正式证书 DN 与指纹；`aapt` 显示 `package: name='io.github.lionelsy.zoteroreader' versionCode='2' versionName='1.0.1'`；`apkanalyzer manifest debuggable` 输出 `false`；`zipalign -c` 退出码 0；`unzip -Z1` 列出 `assets/licenses/LICENSE`、`NOTICE`、`MPL-2.0.txt`、`okhttp-publicsuffix-NOTICE.txt`、`protobuf-BSD-3-Clause.txt`、`INDEX.txt`。这几项工具的输出格式没有在本机核对过（宿主没有 Android SDK 工具），以工具实际输出为准。

3. 打 annotated tag 并推送（只在授权后）：

   ```bash
   git tag -a v1.0.1 -m "1.0.1 (versionCode 2)" "$RC_SHA"
   git push origin main          # 分支名按实际发布分支替换
   git push origin v1.0.1
   ```

   推 tag 会触发 `release.yml`（§3.3）。等它通过再继续；它产出的 unsigned APK **不是** release 资产，但其中的 `LICENSE`、`NOTICE` 与三份第三方文本可以直接取用。

4. 创建 draft（先不公开）：

   ```bash
   gh release create v1.0.1 \
     --draft \
     --title "ZoteroOneDriveAndroid 1.0.1" \
     --notes-file dist/release-notes-1.0.1.md \
     dist/release-materials/ZoteroOneDriveAndroid-1.0.1.apk \
     dist/release-materials/LICENSE \
     dist/release-materials/NOTICE \
     dist/release-materials/MPL-2.0.txt \
     dist/release-materials/okhttp-publicsuffix-NOTICE.txt \
     dist/release-materials/protobuf-BSD-3-Clause.txt \
     dist/release-materials/SHA256SUMS.txt
   ```

   若要发布预发布版，加 `--prerelease`，且 tag/`versionName` 必须带同样的 `-rc.N`/`-beta.N` 后缀。
   应用内「检查更新」只读 `GET /repos/<owner>/<repo>/releases/latest`（`docs/decisions.md` H-48）：草稿和 pre-release 不会被它看到。正式版不要加 `--prerelease`；tag 必须是 `v` + `versionName`，否则检查那一端识别不了这个版本。

5. 审核 draft：`gh release view v1.0.1`，逐项确认：
   - 资产正好 7 个：正式签名 APK、`LICENSE`、`NOTICE`、`MPL-2.0.txt`、`okhttp-publicsuffix-NOTICE.txt`、`protobuf-BSD-3-Clause.txt`、`SHA256SUMS.txt`；没有 unsigned/rehearsal/debug 包；
     `PRIVACY.md` 不在这 7 个之内。注意 `docs/release/channel-preflight.md` §2.4 的清单与它的草稿正文把 `PRIVACY.md` 算作第 8 个资产，并把它的 Release 下载链接当作首选隐私链接；是否附上由维护者决定（`docs/decisions.md` 的 H-17），决定附上时这里、`NOTICE` §7.10 的“7 个”与 `release.yml` 的步骤摘要要一并改；
   - `versionName`/`versionCode`/tag 三者一致；
   - release notes 含 §7.2 面向两类旧用户的告知、许可证/隐私说明、已知限制；
   - 证书指纹与 P07 记录一致；
   - 下载全部资产到空目录后 `shasum -a 256 -c SHA256SUMS.txt` 通过（`SHA256SUMS.txt` 内的文件名不带 `dist/release-materials/` 前缀）。

6. 发布（需维护者逐项授权后才可执行）：

   ```bash
   gh release edit v1.0.1 --draft=false
   ```

7. 发布后复核：从 release 页面重新下载 APK，核对 SHA-256、`apksigner` 指纹、包名与版本；记录 release URL 与时间；本地归档原件。

### 8.3 禁止

- 不得用 `gh release create` 上传未签名包、演练签名包、debug 包或 CI artifact；
- 不得先发布后补检查；
- 不得把 draft 当“已发布”对外宣传；
- 不得在没有 tag 的情况下创建 release，也不得移动已发布 tag；
- 未经维护者授权不得执行上述任一 push/tag/release 命令（D-08，`docs/decisions.md`）。

---

## 9. 发布前检查清单（P07/P08 摘要）

- [ ] `version.properties` 的 `versionCode` 大于所有已发布值、`versionName` 与 tag 一致（构建后 `aapt dump badging` 核对）；
- [ ] APK 由正式证书签名，`debuggable=false`，包名 `io.github.lionelsy.zoteroreader`；
- [ ] `apksigner` / `aapt` / `apkanalyzer` / `zipalign` 四项检查通过（含 16 KB 对齐，用实际 release 包）；
- [ ] APK 内 `assets/licenses/` 含 `LICENSE`、`NOTICE`、`MPL-2.0.txt`、`okhttp-publicsuffix-NOTICE.txt`、`protobuf-BSD-3-Clause.txt`、`INDEX.txt`，且与仓库源文件逐字一致（`release.yml` 构建后自动校验）；
- [ ] 同一 tag 上 `release.yml` 通过（tag 校验 + 测试 + lint + unsigned 构建 + 许可打包校验 + 许可门禁）；
- [ ] 同签名原位升级在真机通过，数据保留；
- [ ] §7.2 的两类旧 Debug 用户告知（改名前的只能重新配置；改名后的同包名 debug 用户先导出再卸载）已写入 release notes；
- [ ] LICENSE / 隐私文本 / 名称与商标授权 / 发布授权（H-01、H-02、H-03、H-08）已签收；（H-02：仓库主人 2026-12-06 决定不改名、不申请书面许可，见 `docs/decisions.md`。）
- [ ] Release 资产含签名 APK、`LICENSE`、`NOTICE`、三份第三方许可证文本与 `SHA256SUMS.txt`；下载后 `shasum -a 256 -c SHA256SUMS.txt` 通过；
- [ ] §2.5 版本记录、证书指纹、APK SHA-256 已归档。

---

## 10. 未执行 / 未覆盖（2026-12-05 核对）

- **没有运行 Gradle 或 Docker**：更新本文时没有运行任何构建、测试或 lint。`check` 工作流的通过结论来自 GitHub 上的运行记录（§1.1），不是本文作者跑出来的；本地 Docker 完整门最近一次的运行记录见 `docs/quality-backlog.md` 的「门禁记录」（2026-12-04，退出码 0，由那一轮修复流程运行）。
- **`release` 工作流从未运行**：没有 tag，也没有手动触发过。它第一次真实运行的结果未知；`.github/workflows/release.yml` 存在不等于跑过，其中的 tag 校验与许可校验都还没有在 GitHub Actions 上执行过。2026-12-06 把许可门禁挪到了产物上传之前（H-47）；调整后的顺序只由读流程文件的单元测试核对，同样没有经过一次真实运行。
- **本地签名的 release 做不出来**（§5.3 第 6 条）。正式 keystore 与演练证书都不在仓库内，本文更新时没有接触它们，也没有执行 `keytool`、`apksigner`、`zipalign`、`aapt`、`apkanalyzer`；容器内 `apksigner` 的实际路径未确认，§5.2 的命令模板未执行。
- **没有 tag、没有 Release**：`git tag --list`、`git ls-remote --tags origin`、`gh release list` 均为空；没有使用 `gh release create`。
- **没有真机/模拟器**：install、uninstall、`install -r`、数据保留检查、配置备份的导出/导入往返均未执行，全部标“未验证”（`docs/release/upgrade-plan.md`、`docs/release/device-ui-checklist.md`）。
- 许可打包只做过本地只读核对：`app/src/main/assets/licenses/` 的五个副本与仓库源文件逐字节一致（`cmp`），当时的本地未签名包里有六个 `assets/licenses/` 条目（`unzip -Z1`）；`release.yml` 里的同款校验仍未在 CI 上执行。

## 11. 待维护者确认

| 事项 | 内容 | 临时默认 | 影响 |
|---|---|---|---|
| H-01 | LICENSE 是否确为 Apache-2.0；NOTICE 完整性 | 暂按 Apache-2.0 | 决定 release 的许可声明，未确认前不得对外称已授权 |
| H-NOTICE-8 | APK 内许可全文、应用内“开源许可”入口与 Release 资产清单 | 已实施：`assets/licenses/` 六个文件随包、设置页有「查看开源许可」入口；根 `NOTICE` 已于 2026-12-05 修订，其 §6、§7.10 与现状一致，不再有“没有开源许可页面 / APK 内没有许可全文”的说法；根 `NOTICE` 与 `app/src/main/assets/licenses/NOTICE` 逐字节一致（2026-12-05 `cmp` exit=0） | 决定 MPL-2.0/BSD-3-Clause 的对外合规说明；维护者需签收文本与入口（H-01、H-NOTICE-1） |
| H-02/H-05 | 名称/商标；`applicationId` 与 OAuth 回调是否再变更 | 保留 `Zotero Reader`、`io.github.lionelsy.zoteroreader`（2026-12-04 已变更一次，D-16） | 再变更会破坏与现有包的升级关系，需重跑发布流程 |
| H-03 | 隐私政策公网 URL | 暂不部署，应用内展示本地文本 | 商店渠道与正式公开分发的前置条件 |
| H-04 | 正式 keystore 文件、alias、口令、有效期、保管人、离线备份、是否 v3 | 无正式 keystore；读取机制与占位模板已就绪（§5.3），缺文件时构建未签名包；Docker 下签名路径未打通（§5.3 第 6 条） | 没有它无法产出可分发正式包，也无法做正式同签名升级 |
| H-06 | 旧 debug 用户迁移：改名前的用户只能重新配置，是否接受；改名后的同包名 debug 用户走“导出 → 卸载 → 导入” | 配置备份已实现；release notes 按 §7.2 区分两类用户告知 | 决定发布说明与支持口径 |
| H-07 | OneDrive 公共 Client ID | 继续用户自填 Azure Client ID | 影响首次使用门槛与审核材料 |
| H-08 | 是否 push/tag/发布，GitHub 仓库何时公开，release notes 责任人 | 只备草稿，不推送不发布；仓库的可见性由仓库主人在 GitHub 上设置 | 决定 §8 能否执行 |
| H-11 | `zoterood-android-debug-home` 卷的保留/交接 | 保持现状，禁止删除 | 删除会改变所有后续 debug 包签名身份 |
| H-14 | 本文件的 tag/versionCode/CHANGELOG/支持版本规则是否正式采纳 | 按本文规则执行 | 当前规则只是临时默认 |
