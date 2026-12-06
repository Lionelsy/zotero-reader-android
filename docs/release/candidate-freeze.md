# 发布候选冻结记录：1.0.0-rc1（历史记录，已被取代）

> **状态（2026-12-05 核对）**：**历史记录，该候选已被取代。** `1.0.0` / versionCode 1 已作废，当前候选是 `1.0.1` / versionCode 2，未发布；现状以 `docs/releasing.md` §1.1、§2.5 为准，不要用本文判断现在能不能冻结。
> **与现状的差异**：① 本文记录的提交只在本地分支 `archive/pre-public` 上，不在 `main`，也没有推送（`main` 上是另一段历史，2026-12-06 做公开准备时已压缩成一个提交）；② 当时没有远端，现在 `origin` 指向 GitHub 上的仓库（可见性以 GitHub 设置为准），仍然没有 tag；③ 当时“CI 从未运行”，后来 `check` 工作流在历史压缩之前的每次推送上都通过，那些运行记录不在压缩后的仓库里；④ 版本字段已从 `app/build.gradle.kts` 移到根目录 `version.properties`，下文引用的 `app/build.gradle.kts` 行号是当时的；⑤ 演练证书已移到仓库外，由维护者保管；⑥ 本文提到的本地产物已不在 `app/build/`、`dist/` 里，相关大小与哈希已删除。
> **包名说明（2026-12-04）**：本文中的包名与包路径已按改名后的 `io.github.lionelsy.zoteroreader` 机械替换；本文记录的构建与检查是在改名前完成的，所以下文引用的 `aapt` 输出里的包名不是当时实际打印的值。
> **冻结角色**：P07 候选冻结与干净构建记录员。
> **冻结时间**：2026-12-03。
> **边界（当时）**：未 push、未创建任何 tag（当时 `git remote -v` 为空、`git tag --list` 为空）、未运行 Docker/Gradle、未接触真机/模拟器。
> **适用口径**：本文是 2026-12-03 那一轮的冻结记录。仓库里“门控失败、不得冻结”的旧叙述写于改写测试之前，已在 2026-12-05 从 `docs/releasing.md` 删除；门控现状见该文 §1.1，本文 §7 只保留当时的来龙去脉。

---

## 1. 候选标识

| 项 | 值 | 证据 |
|---|---|---|
| 分支 | `main` | `git branch --show-current` |
| **候选源码提交** | `dca327fbb95300572db9a304f245afc9a4a1b48d` | `git rev-parse HEAD`（提交后） |
| 短 SHA | `dca327f` | `git log --oneline -1` |
| 提交信息 | `feat: release candidate 1.0.0-rc1` | 同上 |
| 父提交 | `8b8a82d chore: release foundation` | `git log --oneline -3` |
| 提交统计 | 53 个文件，+11,758 / −1,320 | `git commit` 输出 |
| 远端 | 无（当时） | `git remote -v` 输出为空；现状见文首「与现状的差异」 |
| tag | 无（当时与 2026-12-05 都没有） | `git tag --list` 输出为空 |

> 本文件自身由紧随候选提交之后的 **docs-only 提交**（`docs: record 1.0.0-rc1 candidate freeze`）引入，不改变任何源码。构建时以 `dca327f` 或其后的纯文档提交为准；两者的 `app/` 树完全一致。
>
> **现状（2026-12-05）**：上表的 `dca327f`、`8b8a82d` 与本文的引入提交 `8e01be1` 只存在于本地分支 `archive/pre-public`（`git branch -a --contains 8e01be1` 只列出它），不在 `main`，也不在远端；`main` 在 2026-12-06 压缩成了一个根提交（见 `docs/quality-backlog.md`「公开准备：历史压缩」）。

### 1.1 提交内容（P03–P06 全部源码/测试/文档）

- **源码**（`app/src/main/java/...`，21 个修改 + 1 个新增 `ui/pdf/PdfSplitNoteBodyController.kt`）：OneDrive 授权会话、附件匹配（Graph/本地/SAF）、清除全部数据、凭据容器、同步重试、设置页、首启引导、内置 PDF 阅读器分屏与附件切换、崩溃记录脱敏。
- **JVM 测试**（`app/src/test/...`，7 个修改 + 7 个新增）：附件匹配契约、OAuth 会话生命周期、粘贴回调、清除流程、同步重试、分屏批注。
- **设备测试**（`app/src/androidTest/...`，3 个新增）：Room 迁移、SecretStore、首启冒烟，共 9 个 `@Test`。
- **文档**：`README.md`、`README.en.md`（新）、`PRIVACY.md`、`docs/architecture.md`（新）、`docs/attachment-match-contract.md`、`docs/clear-all-inventory.md`（新）、`docs/dependency-audit.md`（新）、`docs/oauth-client-id.md`（新）、`docs/onboarding-test-plan.md`（新）、`docs/releasing.md`、`docs/reviews/codex-ui-performance-2026-12-03.md`（新）、`docs/screenshots/README.md`（新）、`docs/toolchain-next.md`（新）。
- **构建**：`docker/Dockerfile`（注释说明镜像内 `gradle` 不参与构建，构建走 `./gradlew`）、`app/build.gradle.kts`（新增 androidTest assets 挂载 Room schema）。

无删除文件（`git diff --cached --name-status` 无 `D` 条目）。无二进制文件（`git diff --cached --numstat` 无 `-` 条目）。

---

## 2. 版本标识

下表是 2026-12-03 的值；`1.0.0` / `1` 已作废，当前版本见 `version.properties:4-5`。

| 字段 | 值（当时） | 证据 |
|---|---|---|
| `versionName` | `1.0.0`（已作废） | 当时的 `app/build.gradle.kts`；版本字段现已移到 `version.properties` |
| `versionCode` | `1`（已作废，不得再分配） | 同上 |
| `applicationId` | `io.github.lionelsy.zoteroreader`（机械替换后的值，见文首包名说明） | 现状 `app/build.gradle.kts:77` |
| `namespace` | 同上 | 现状 `app/build.gradle.kts:73` |
| 应用名 | `Zotero Reader` | `app/src/main/res/values/strings.xml` |
| `minSdk` / `targetSdk` / `compileSdk` | `26` / `35` / `35` | 现状 `app/build.gradle.kts:78-79,74` |
| release 构建类型 | 当时无 `signingConfigs`，`isMinifyEnabled = false` | 现状：可选 `signingConfigs.release`（`app/build.gradle.kts:35-70,86-102`）；`isMinifyEnabled = false`（`app/build.gradle.kts:99`） |

> **命名注意（历史）**：当时候选名是 `1.0.0-rc1`，而 `versionName` 是 `1.0.0`，推 `v1.0.0-rc.1` 会被 `release.yml` 的 tag 校验拒绝（`.github/workflows/release.yml:54-69`）。这个矛盾已随候选被取代而消失：当前候选名与 `versionName` 都是 `1.0.1`。本轮不建 tag。

---

## 3. 工具链与 Docker 镜像

| 项 | 值 | 证据 |
|---|---|---|
| 本地构建镜像 | `zoterood-android-builder:latest` | `docker-build.sh:5` |
| `docker build` 命令 | `docker build --platform linux/amd64 -t zoterood-android-builder:latest -f docker/Dockerfile docker/` | `docker-build.sh:46-50` |
| 基础镜像 | `eclipse-temurin:17-jdk-jammy`（JDK 17） | `docker/Dockerfile:1` |
| 平台 | `linux/amd64` | `docker-build.sh:47` |
| Gradle | **8.11.1**，由 `./gradlew` 解包，SHA-256 固定 | `gradle/wrapper/gradle-wrapper.properties:9-10`；`docker/Dockerfile:53-56` 注释明确镜像内 `gradle` **不**参与构建 |
| AGP / Kotlin / KSP | `8.7.3` / `2.1.0` / `2.1.0-1.0.29` | `build.gradle.kts:2-6` |
| Android SDK | platform `android-35` + `build-tools;35.0.0` | `docker/Dockerfile:103-106` |
| 缓存卷 | `zoterood-gradle-cache`；调试签名卷 `zoterood-android-debug-home`（勿删） | `docker-build.sh:5-11` |

> 已知工具链偏差：AGP 8.7.3 未声明 `buildToolsVersion`（`grep -rn "buildToolsVersion" --include="*.kts" .` 无命中），所以构建实际使用的 Build Tools 版本由 AGP 的默认值决定，不一定是镜像里安装的 35.0.0。当时的门控日志里出现过哪一版，本文无法复核，不再引用。

**本轮未构建镜像、未运行 Docker**，因此没有 image ID / digest 可记录。

---

## 4. 构建命令

### 4.1 本地完整门（推荐，与 CI 等价）

```bash
cd /path/to/ZoteroOneDriveAndroid
git status --porcelain          # 必须为空
git rev-parse HEAD              # 在 archive/pre-public 上是 dca327fbb95300572db9a304f245afc9a4a1b48d；在 main 上不成立
bash docker-build.sh :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

- 输出：`app/build/outputs/apk/release/app-release-unsigned.apk`（**未签名**：当时没有 `signingConfigs`；现在根目录没有 `keystore.properties`，结果相同）。
- 该 APK 不能安装、不能分发，只能作为签名演练输入（`docs/releasing.md` §5.2）。

### 4.2 仅构建（不做测试/lint）

```bash
bash docker-build.sh :app:assembleRelease
```

### 4.3 CI 等价命令

```bash
./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleRelease --no-daemon --stacktrace
```

（`.github/workflows/release.yml:79-80`；`check.yml:56` 只跑 `:app:testDebugUnitTest :app:lintRelease`。）

**本轮未运行上述任何构建/测试命令**（职责边界：构建由工作流统一执行）。因此本文件**不声称**候选提交能构建成功或测试通过。§6 的"构建状态"一栏只能标"未执行"。（2026-12-05 补充：之后 `check` 工作流在 `main` 的新历史上通过，不是对本文候选提交的验证；那段历史 2026-12-06 已压缩，运行记录不在压缩后的仓库里。）

---

## 5. `.gitignore` 与产物排除（2026-12-05 用 `git check-ignore -v` 重新核对）

`.gitignore` 现有条目覆盖全部排除项：

| 要求排除 | 命中规则 | `git check-ignore -v` 输出 |
|---|---|---|
| `dist/` | `.gitignore:4:dist/` | `.gitignore:4:dist/	dist/` |
| `*.jks`（演练证书已移到仓库外，仓库里没有这类文件） | `.gitignore:29:*.jks` | `.gitignore:29:*.jks	foo.jks` |
| `app/build` | `.gitignore:3:build/`（另有 `:2:app/build/`） | `.gitignore:3:build/	app/build` |

补充核对（`grep` 无匹配时退出码 1，属于预期的“未命中”）：

```bash
# 当前工作区：只输出 keystore.properties.example（模板文件，不是密钥材料）
git ls-files | grep -E "^dist/|^app/build/|\.jks$|keystore.properties"
# archive/pre-public 分支：无输出（退出码 1）
git ls-tree -r --name-only archive/pre-public | grep -E "^dist/|^app/build/|\.jks$|keystore.properties"
```

被忽略且确实存在的只有本机目录（`.gradle/`、`.zcode/`、`app/build/`、`dist/`，见 `git status --porcelain --ignored`）。均不进入版本库。

---

## 6. 干净构建记录表

| 检查 | 命令 | 结果 | 说明 |
|---|---|---|---|
| 提交后工作区干净 | `git status --porcelain=v1` | **通过**：0 行 | 在 `dca327f` 提交后立即记录；随后仅新增本文件 |
| 无构建产物入库 | `git ls-files \| grep -E "^dist/\|^app/build/\|\.jks$"` | **通过**：无输出 | 退出码 1（无匹配） |
| 无密钥文件 | `find . -name '*.jks' -o -name '*.keystore' ...` | **通过**：无输出 | 本地不存在任何签名材料 |
| 暂存集无二进制/产物 | `git diff --cached --numstat \| awk '$1=="-"'` | **通过**：无输出 | 53 个文件全为文本源码/文档 |
| 无硬编码凭据 | `grep -rnE "sk-…\|ghp_…\|AKIA…\|-----BEGIN" .` | **通过**：无输出 | 全树扫描（排除 `.git/`） |
| UUID 扫描 | `grep -rnE "<uuid 正则>" --include='*.kt' --include='*.md' …` | 仅测试占位符 | `OneDriveAuthManagerTest.kt:63,69` 的 `1111…` 测试用假 Client ID |
| 测试未被削弱 | `grep -rn "@Ignore" app/src/test app/src/androidTest` | **通过**：0 处 | 无跳过测试；无删除测试文件 |
| 测试清单（当时） | `grep -rho "@Test" app/src/test \| wc -l` 等 | 285 JVM（28 类）+ 9 设备（3 类）；这是 2026-12-03 的数字，现已变化，本文不再更新 | 设备测试本轮不执行 |
| **完整门构建** | `bash docker-build.sh :app:testDebugUnitTest :app:lintRelease :app:assembleRelease` | **未执行** | 由工作流统一执行；本文件不声称通过 |
| **设备验证** | `adb install` / `connectedAndroidTest` | **未执行** | 无真机/模拟器 |

当时的本地产物（`app/build/outputs/apk/debug/app-debug.apk`、`app/build/outputs/apk/release/app-release-unsigned.apk`）都已不存在，它们的大小与版本记录已删除。`app/build/` 里现在有什么以 `ls` 为准，都不构成候选。

---

## 7. 门控状态（历史）

`docs/releasing.md` 在 2026-12-03 记录的门控结论是：

- `:app:assembleRelease`、`:app:lintRelease` 成功；
- `:app:testDebugUnitTest` **失败 1/220**，失败测试是 `OneDriveGraphClientTest.primaryPath404_fallsBackToChildren_filtersZoteroHiddenFiles_andSelectsBestPdf`，原因是实现已改为严格名称匹配、测试仍期望“最大文件兜底”。

该冲突随后通过改写测试解决：

- 测试改名为 `primaryPath404_fallsBackToChildren_filtersZoteroHiddenFiles_andRejectsRenamedPdf`，断言“改名 PDF 不得被自动选中”并期望 `WRONG_NAME_ONLY` 文案（`app/src/test/java/io/github/lionelsy/zoteroreader/data/onedrive/OneDriveGraphClientTest.kt`）。
- 实现侧在 R1/R2/R3 全空时返回 `WRONG_NAME_ONLY`（`app/src/main/java/io/github/lionelsy/zoteroreader/data/onedrive/OneDriveGraphClient.kt` 的 `selectUnique`）。

**现状（2026-12-05）**：旧测试名已不存在；`check` 工作流（`:app:testDebugUnitTest :app:lintRelease`）当时已在 `main` 的新历史上通过（2026-12-06 压缩历史后，那些运行记录不在压缩后的仓库里；当前提交用 `gh run list --repo Lionelsy/zotero-reader-android --limit 20` 查看）。`docs/releasing.md` 里的旧结论已于同日删除。发布前仍以冻结当时新一轮干净构建的输出为准；完整门（含 `assembleRelease`）与 `release` 工作流都还没有在 GitHub 上运行的记录。

---

## 8. 已知人工项（needsHuman，写于 2026-12-03；状态列为 2026-12-05 核对）

| 编号 | 事项 | 本轮处置 / 现状 |
|---|---|---|
| H-1 | **正式 release keystore 与 `signingConfigs`**：写本文时仓库没有签名配置，release 包未签名，只用了临时演练证书（`docs/releasing.md` §5.2） | 未做。现状：可选 `signingConfigs.release` 已实现，但正式 keystore 仍未提供，Docker 下签名路径也未打通（`docs/releasing.md` §5.3 第 6 条），候选包不可分发 |
| H-2 | **真机/模拟器验证**：3 个 androidTest（9 个 `@Test`）未执行；install / `install -r` / 数据保留 / 迁移、OAuth 真实登录均未覆盖 | 标记未覆盖（现在仍未覆盖） |
| H-3 | **版本与 tag 命名**：当时候选叫 `1.0.0-rc1`、`versionName` 却是 `1.0.0`，推 `v1.0.0-rc.1` 会被 `.github/workflows/release.yml:54-69` 拒绝 | 已不再适用：该候选被取代，当前候选 `1.0.1` 的名字与 `versionName` 一致 |
| H-4 | **干净构建结论**：§4.1 完整门尚未在本候选上执行，不能声称“构建成功/测试通过” | 仍未对本候选执行；`main` 上只有 `check` 的通过记录 |
| H-5 | **文档陈旧**：`docs/releasing.md` 的“门控失败、不得冻结”旧叙述 | 已处理（2026-12-05 删除）。`CHANGELOG.md` 的 `[1.0.0]` 小节里“没有 `app/src/androidTest/`”“22 个测试类、220 个 `@Test`”是 2026-12-03 的快照，现已标明“快照时”，其「未发布」小节写明了现状 |
| H-6 | **LICENSE**：仓库 `LICENSE` 为 Apache-2.0（`LICENSE:2`）。本轮按临时默认沿用，正式发布前需维护者确认 | 暂定 |
| H-7 | **隐私政策公网 URL**：未部署；应用内展示本地文本 | 延期 |
| H-8 | **OneDrive 公共 Client ID**：继续使用用户自填 Azure Client ID，公共注册延期（`docs/oauth-client-id.md`） | 延期 |
| H-9 | **发布渠道**：仅准备 GitHub Releases 草稿；不推送、不发布、不提交 F-Droid/Play | 未做 |
| H-10 | **CI**：写本文时仓库无远端、无 Actions 运行记录 | 已变化：`check` 在历史压缩之前的每次推送上都通过（运行记录不在压缩后的仓库里）；`release.yml` 仍无运行记录 |
| H-11 | **发布审查发现**：`docs/reviews/codex-ui-performance-2026-12-03.md` 列出若干 UI/交互/无障碍问题（含附件切换跳错 PDF、分屏批注页号错配等），写本文时均未修复，是否阻断首发由维护者判断 | 写本文时未修复；其后的修复情况见 `CHANGELOG.md` 与 `docs/quality-backlog.md`，本文没有逐项复核 |

---

## 9. 本轮未覆盖 / 不得声称

- 未运行 Docker、Gradle、`./gradlew`、`apksigner`、`zipalign`、`aapt`、`apkanalyzer`。
- 未运行任何 JVM 测试或设备测试；不声称 `285 + 9` 个测试通过。
- 未构建镜像，无 image digest；未拉取/校验任何 APK。
- 未在真机/模拟器安装、升级、卸载，未验证数据保留与 OAuth 真实登录。
- 未 push、未建 tag、未创建 GitHub Release（当时；到 2026-12-05 仍然没有 tag 和 Release）。
- 未修改 `versionCode`/`versionName`/`applicationId`/应用名（当时；其后的变更见文首「与现状的差异」）。

---

## 10. 复现本文记录的命令

这些命令只在本地分支 `archive/pre-public` 上能复现当时的记录（先 `git switch archive/pre-public`）；在 `main` 上 `HEAD`、远端与提交历史都不同，见文首。

```bash
git rev-parse HEAD                                  # 8e01be1（本文的引入提交，docs-only）
git log --oneline -3                                # 8e01be1 / dca327f / 8b8a82d
git status --porcelain=v1                           # 提交后为空（0 行）
git remote -v                                       # 当时为空；现在有 origin
git tag --list                                      # 空
git check-ignore -v dist/ app/build foo.jks
git ls-files | grep -E "^dist/|^app/build/|\.jks$|keystore.properties"   # 该分支上无输出（退出码 1）
```

| 记录项 | 值 |
|---|---|
| 候选源码提交 | `dca327fbb95300572db9a304f245afc9a4a1b48d`（只在 `archive/pre-public` 上） |
| 提交后 `git status --porcelain` | 空（0 行） |
| 本文件的引入提交 | `docs: record 1.0.0-rc1 candidate freeze`（docs-only，`8e01be1`，父提交是 `dca327f`） |

当时的测试数量（JVM 285、设备 9）是 2026-12-03 的快照，对应命令的期望值已删除；现在的数量以 CI 或本地门禁报告为准。
