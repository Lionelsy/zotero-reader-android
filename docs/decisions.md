# ZoteroOneDriveAndroid 发布范围与阶段决策（P01）

> **文档状态**：P01 范围裁决输出，供 P02–P08 执行。不是发布公告，也不是法律意见。
> **生成日期**：2026-12-03
> **依据**：七份只读调查（审查归档员、源码边界员、工具链核算员、许可决策筹备员、数据流调查员、渠道条件员、升级路线员）、`codex-8-phase-workflow-design.md`、`codex-open-source-readiness-review.md`，以及本文末尾列出的只读命令。
> **本轮约束**：P01 未修改源码、未运行 Docker/Gradle、未接触真机/模拟器、未 push、未创建 tag、未发布、未提交商店。本文所有“临时默认”均未经维护者确认，不构成对外授权。
> **引用说明（2026-12-05）**：本文提到的 `codex-8-phase-workflow-design.md` 与 `codex-open-source-readiness-review.md` 是 2026-12-03 的内部工作文档，不在本仓库中；引用它们的行号指当时的文件，无法在仓库里复核。
> **2026-12-04 更新**：`applicationId`/`namespace` 已变更为 `io.github.lionelsy.zoteroreader`（见 D-16）。本文中的包名与包路径已按新包名机械替换；在此之前写下的各节记录的是改名前的事实。
> **2026-12-05 更新**：除本注与 §3.4、§7、§8 的增补外，正文仍是 P01 快照，下面这些陈述已与现状相反，正文没有逐句回写——(1) 测试规模：2026-12-07 实现 H-48 的检查更新之后的完整门禁是 112 个测试类、926 个用例（`docs/quality-backlog.md`「门禁记录」），不再是 220 项；(2) `app/src/androidTest/` 现有 3 个测试类、9 个 `@Test`，但从未在设备上执行，§1.2、§1.3 与 D-07 里“没有 `app/src/androidTest/`”已过期，“设备项未覆盖”的结论不变；(3) CI：压缩历史之前 `check.yml` 在内部开发阶段的 9 次推送上全部通过（2026-12-06 仓库历史压缩成一个提交，那些提交与运行记录不在仓库里），`release.yml` 仍无运行记录；(4) 配置备份已实现（只含凭据与阅读偏好，不含文库、阅读进度、PDF、SAF 授权），H-06 的“无导出功能”只对后一类数据成立；(5) F-Droid 元数据模板已归档到 `docs/release/archive/fdroid-metadata.yml`，不随首发提交；(6) 首启卡片不再是固定的三步：标题是「开始阅读：1 条必做，2 条可选」（`app/src/main/res/values/strings.xml:14`），路径 2 是本地文件夹（SAF），§1.1、§2.8、§6.1 里“三步”“首启卡片中没有本地文件夹路径”的说法已过期。

---

## 0. 结论摘要

1. 七个 P0 全部仍存在，没有任何一项可以判为已完成。旧审查报告写的 219 项 JVM 测试已过期；当前既有报告是 220 项、0 失败、0 忽略，但 P01 只解析了既有 XML，没有复跑 Gradle。
2. 本轮可以完成的只有本地准备：独立本地仓库、根 `.gitignore`、LICENSE/PRIVACY 草稿、Gradle Wrapper、未签名或演练签名构建、JVM/lint 验证、本地 release kit。可对外分发的正式 APK 仍被正式签名、名称/商标、隐私政策、许可证、设备和发布授权阻断。
3. 阶段主线是 `P01 → P02 → P03 → P04 → P05 → P06 → P07 → P08`。P03 内部 Graph/SAF/同步重试可并行；P04 内多个写入方在“一个文件一个所有者”约束下并行；P07 的设备矩阵可并行。
4. 本轮边界：**不 push、不创建远端 tag、不发布 GitHub Release、不提交 F-Droid/Play、不部署隐私政策公网 URL、不注册公共 OneDrive Client ID、不使用正式 keystore、不宣称设备已验证**。P08 的发布动作必须等待维护者逐项授权，即使所有自动化门都通过也不得自行发布。

---

## 1. 七份调查与当前基线

### 1.1 七份调查结论

七份调查的状态全部是 `needs_human`：自动化部分完成，但都留下了只有维护者、真实账号或真机才能决定/验证的事项。

| 调查 | 角色 | 关键结论 | 本轮限制 |
|---|---|---|---|
| 审查归档 | 审查归档员 | 七个 P0 全部仍存在；220 项是既有产物；旧报告 219 已过期；设计文档所称“四项已修复”没有清单和证据 | 未运行 Docker/Gradle，未接触真机 |
| 源码边界 | 源码边界员 | git root 是父级 monorepo，项目整体未跟踪；可纳入 87 个文件，需排除 3115 个（app/build 3101 + .gradle 14）；无 `.gitignore`；`app/schemas` 三份 schema 必须保留 | 只读盘点，未创建仓库 |
| 工具链 | 工具链核算员 | 唯一构建入口是 `docker-build.sh`；Gradle 8.11.1 / AGP 8.7.3 / JDK 17 / API 35 / Build Tools 35.0.0；无 Wrapper、无 release signingConfig | 未运行 Docker；Wrapper 生成方案未实跑 |
| 许可 | 许可决策筹备员 | Apache-2.0 是可行候选，但不是已生效许可；无 LICENSE/NOTICE；Zotero 商标是公开首发阻断项；OkHttp PSL 带 MPL-2.0 NOTICE | 只整理材料，未落稿，不构成法律意见 |
| 数据流 | 数据流调查员 | 令牌在 EncryptedSharedPreferences，文库/笔记/批注明文 Room，PDF 在 `files/pdf_cache`，崩溃日志只写本机；无统计/广告/上报 SDK；README 多处与代码不符 | 未运行测试，无设备；设备相关项未确认 |
| 渠道 | 渠道条件员 | GitHub Releases 是唯一当前可行方向；Play 需 API 36、AAB、公网隐私政策、12 名测试者 14 天、真机验证、US$25；F-Droid 需公开仓库、FOSS 许可证、版本 tag、约 3 个月活跃 | 2026-12-03 抓取官方文档；未提交任何渠道 |
| 升级 | 升级路线员 | 只有 debug 签名包（CN=Android Debug，SHA-256 06:F9:…:A5）；正式签名会与 debug 签名冲突，现有 debug 用户必须卸载重装；`allowBackup=false` 使本地阅读进度不可恢复 | 无设备，install/uninstall/apksigner 均未执行 |

### 1.2 当前基线

| 项目 | 当前结果 | 证据 |
|---|---|---|
| Git 归属 | 项目不是独立仓库；`git rev-parse --show-toplevel` 返回 `/path/to/workplace`；`git ls-files -- .` 为 0；状态为 `?? software/zotero/ZoteroOneDriveAndroid/` | 本轮命令，退出码 0 |
| 未跟踪规模 | 3202 条；其中 `app/build` 3101 条、`.gradle` 14 条、可纳入的源码/schema/配置 87 条（app/src 76 + app/schemas 3 + 根/app 配置 8） | `git status --porcelain -uall` 计数 |
| 缺失的发布文件 | 无 `.gitignore`、`LICENSE`、`NOTICE`、`gradlew`、`gradlew.bat`、`gradle/wrapper/`、`.github/`、`CHANGELOG`、`PRIVACY.md` | 逐项 `test -e` / `ls` |
| 构建配置 | `namespace`/`applicationId` = `io.github.lionelsy.zoteroreader`；`compileSdk=35`、`minSdk=26`、`targetSdk=35`、`versionCode=1`、`versionName=1.0.0` | `app/build.gradle.kts:12-20` |
| 签名 | 无 `signingConfigs`、无 keystore、无 `storeFile/keyAlias/storePassword`；release 只会产出未签名 APK | `grep` 无命中；`app/build.gradle.kts:25-36` |
| 现有产物 | 只有 `app/build/outputs/apk/debug/app-debug.apk`（19,950,074 B）；合并清单 `android:debuggable="true"`；无 release/、无 lint 报告、无 `androidTest` | `find`、合并清单:41、`ls app/build/reports` |
| 测试报告 | 既有报告 220 tests / 0 failures / 0 ignored；22 个 XML 聚合为 220/0/0/0；源码 22 个测试文件、220 个 `@Test` | 本轮解析 XML 与 grep 计数；**未复跑 Gradle** |
| Room schema | `app/schemas/.../1.json`、`2.json`、`3.json` 均存在，version 1/2/3、identityHash 互异、各 9 张表；必须随首个提交保留 | `find app/schemas`；`app/build.gradle.kts:65-67` |
| 工具链 | Docker 内 Gradle 8.11.1、AGP 8.7.3、Kotlin 2.1.0、KSP 2.1.0-1.0.29、JDK 17、Build Tools 35.0.0；本机无可用 Java 运行时、无 gradle、无 Wrapper | `docker/Dockerfile:1-7`、`build.gradle.kts:2-6`、`java -version`/`command -v gradle` |
| 16 KB | 现有 debug APK 的 arm64-v8a 与 x86_64 `libandroidx.graphics.path.so` 的 PT_LOAD `p_align=0x4000`；release 候选未构建 | 本轮 zipfile/ELF 解析 |
| 首启与说明 | 首启仍是“粘贴 Key → 立即同步 → 登录 OneDrive”三步；桌面名 `Zotero Reader`、README 标题 `Zotero OneDrive Reader`；README 安装段先讲 Azure 注册、Vivo X Fold 6、debug APK | `FirstRunGuideCard.kt:129/170/235`、`strings.xml:3`、`README.md:1/129-135` |
| 隐私与法律文本 | 无隐私政策、无非官方声明、无 About/Legal/开源许可页；设置页唯一外部链接是 Zotero Keys；APK 内无 assets 法律文本，仅 OkHttp PSL 的 MPL-2.0 NOTICE | grep 无命中、`unzip -l`、`SettingsScreen.kt:515` |
| 渠道与升级 | 无 tag、无 LICENSE、无公开仓库、无正式签名；Play/F-Droid 当前均不可提交；现有 debug 用户不能原位升级到正式包 | 渠道/升级调查结果；`git tag --list` 为 0 |

> **2026-12-04 更新**：上表是 P01 基线快照，不是当前状态。当前工作区已使用根目录 `version.properties`（`versionCode=2`、`versionName=1.0.1`），`app/build.gradle.kts:40-70,86-95` 提供由 `keystore.properties` 控制的可选 `signingConfigs.release`，`dist/app-release-unsigned.apk` 已替换为 1.0.1 未签名构建（SHA-256 `65f118ac…c4b`）。因此“`versionCode=1`/`1.0.0`”“无 `signingConfigs`”“无 release 产物”不再描述当前工作区；正式 keystore 仍不存在，发布签名仍未完成。
>
> **2026-12-05 更正**：上面提到的 `dist/app-release-unsigned.apk` 已不在 `dist/` 里（当时那份的包名还是改名前的包名，已被移走，无法复核）；现在 `dist/` 没有任何 APK，磁盘上只有 `app/build/outputs/apk/` 下的 debug 与未签名 release 构建，都不是发布候选（`docs/releasing.md` §1.1）。

### 1.3 证据可信度与不能说的话

- **220 项不是本轮测试结论。** 它是既有 `app/build/test-results/testDebugUnitTest/*.xml` 与 `index.html` 的产物；P01 只解析了既有 XML，未运行 `testDebugUnitTest`。P02 必须首跑建立当前快照的基线。
- **旧审查报告的 219 项已过期。** `codex-open-source-readiness-review.md:3,46` 仍写 219，当前报告/设计文档是 220；引用时应以 220 为准，并注明是既有产物。
- **“四项已修复”不可审计。** `codex-8-phase-workflow-design.md:23,42,368` 声称有四项已修复，但没有列出四项名称、文件或证据链接。代码中能找到 `NoteWebView` 的 `PreviewOnlyWebView` fast-fling 机制和 Docker 的 `zoterood-android-debug-home` 持久化卷，但没有回归测试、第二次构建/证书对比或设备证据，**不能写成“已修/稳定”**。
- **16 KB 只验证了 debug APK 的现有 .so。** release 候选包未构建，不能把 debug 结论外推到正式包。
- **设备项全部未覆盖。** 没有真机/模拟器，没有 `app/src/androidTest/`，没有 connected/androidTest 报告；TalkBack、200% 字体、IME、三键、横屏、平板/折叠、API 26/35/36 均未执行。（2026-12-05 更新：`app/src/androidTest/` 现有 3 个测试类、9 个 `@Test`，但从未在设备上执行，也没有 connected 报告；结论不变。）
- **渠道要求来自 2026-12-03 的官方文档抓取**，是渠道条件员的调查结果；本轮没有登录 Play Console/F-Droid，也没有提交动作。

---

## 2. 每个 P0 的归属阶段、所有者与验证方式

P0 编号沿用 `codex-open-source-readiness-review.md:71-77` 的 B 节分级 TODO。七个 P0 的当前状态都是 **open**；其中部分机制已经存在，但没有形成可复验的验收证据。

### 2.1 P0 总表

| ID | P0 内容 | 归属阶段 | 主责角色 | 复核/门控 | 验证入口 |
|---|---|---|---|---|---|
| P0-1 | 独立仓库、源码纳入范围、LICENSE、release 依赖归属 | P02 | 净仓建档员（仓库/.gitignore）、授权落稿员（LICENSE）、依赖归属员（NOTICE） | 合规口径复核员、底座门控员 | `git ls-files` 清单、`releaseRuntimeClasspath`、NOTICE 内容、P02 Gate |
| P0-2 | 名称与第三方身份、隐私政策、设置入口 | P02 + P05 | 隐私撰稿员（PRIVACY）、发行命名编辑员（名称）、设置可达员（入口）、中文指引主笔（README） | 合规口径复核员、文案边界复核员、P08 检查清单员 | 数据流逐项核对、Debug 预览、P05 Gate、P08 第 2 项 |
| P0-3 | 正式 applicationId、长期签名、备份责任、alpha tag/versionCode、签名 release、同签名升级、16 KB | P02 → P07 → P08 | 版本签发员、封装构建员、候选冻结员、签名见证员、升级演练员、兼容打包员 | 底座门控员、候选独立核验员、P08 检查清单员 | P02 构建 Gate、P07 `apksigner/aapt/apkanalyzer/zipalign`、adb 升级、P08 第 3/6 项 |
| P0-4 | 收紧 Graph 与 SAF 的附件匹配 | P03 | 附件契约员、云端选件员、本地归档员、错件样例员 | 错件独立审阅员、数据门控员 | P03 四个定向测试类、负例断言、P06/P07 回归 |
| P0-5 | 完成“清除全部数据”语义 | P04 | 清除写入盘点员、清除协调员、回调驻留员、凭据容器员、授权会话员、下载终止员 | 清除竞态证人、换号验收员、会话独立审阅员、清除门控员 | P04 四个定向测试类、P06 重启验收、P07 清除剧本 |
| P0-6 | 修正手动全量失败后的重试入口 | P03 | 同步重试员、全量重试证人 | 同步独立审阅员、数据门控员 | `ZoteroSyncRepositoryTest`、`SyncRetryFlowTest`、三个 UI 入口、P06/P07 |
| P0-7 | 改写首屏快速开始，验证三路径 | P05 | 新手旅程测试员、首屏路径编辑员、首启导航员、设置可达员、中文指引主笔 | 文案边界复核员、首启门控员、P07 新号试读员 | `UiCopyTest`、`OneDriveSignInUiLogicTest`、`assembleDebug`、真实新账号 |

### 2.2 P0-1 独立仓库、许可证与依赖归属

**现状（open）**

- 项目仍在父级 monorepo 中作为未跟踪目录存在：`git rev-parse --show-toplevel` → `/path/to/workplace`，`git ls-files -- .` → 0，`git status` → `?? software/zotero/ZoteroOneDriveAndroid/`。
- 没有根 `.gitignore`；直接 `git add .` 会把 3101 个 `app/build` 文件（约 200 MB，含 19.9 MB debug APK）和 14 个 `.gradle` 文件纳入首个提交。
- 没有 `LICENSE`、`NOTICE`、`COPYING`；源码没有 Copyright/SPDX 头。许可决策筹备员抽查的运行时依赖 POM 多为 Apache-2.0，但这不是最终法律结论；OkHttp PSL 数据带 MPL-2.0 NOTICE，必须在 NOTICE 中保留。
- `app/schemas` 的 1/2/3.json 是三份真实且互异的 Room schema，必须随首个提交保留；`app/build`、`.gradle`、`.kotlin`、`.zcode`、`local.properties`、`*.jks/*.keystore`、`dist`、APK/AAB 必须排除。
- 当前可纳入的 87 个既有文件 = `app/src` 76 + `app/schemas` 3 + 根/app 配置 8（`README.md`、根 `build.gradle.kts`、`settings.gradle.kts`、`gradle.properties`、`app/build.gradle.kts`、`app/proguard-rules.pro`、`docker-build.sh`、`docker/Dockerfile`）。P02 新建的 Wrapper、LICENSE、NOTICE、PRIVACY、docs、CI 文件另计。

**首个提交纳入/排除规则**

| 纳入 | 排除 |
|---|---|
| `app/src/**`、`app/schemas/**`、根 Gradle 配置、`docker-build.sh`、`docker/Dockerfile`、`README.md` | `app/build/`、`.gradle/`、`.kotlin/`、`.zcode/`、`dist/`、`local.properties` |
| P02 新建的 `gradlew*`、`gradle/wrapper/**`、`LICENSE`、`NOTICE`、`PRIVACY.md`、`docs/**`、`.github/**`、`CHANGELOG.md` | `*.jks`、`*.keystore`、`*.p12`、`*.pfx`、`*.pem`、`*.key`、`keystore.properties`、`secrets.properties`、`.env*`、`google-services.json` |
| 必要的第三方许可文本 `third_party/licenses/**` | `*.apk`、`*.aab`、`.idea/`、`*.iml`、`.DS_Store`、本地崩溃/诊断输出 |

**归属阶段与所有者**

- P02 净仓建档员：落根 `.gitignore`，按 87 个可纳入文件建立本地独立仓库和初始提交；不 push。
- P02 授权落稿员：按维护者确认的许可证落稿 `LICENSE`；本轮只能按 Apache-2.0 临时默认准备草稿。
- P02 依赖归属员：用实际 `releaseRuntimeClasspath` 和 APK 内容写 `NOTICE`、必要的 `third_party/licenses/`；保留 PSL MPL-2.0 NOTICE。
- 复核：合规口径复核员；门控：底座门控员。

**验证方式**

```bash
git ls-files --error-unmatch gradlew gradlew.bat \
  gradle/wrapper/gradle-wrapper.jar gradle/wrapper/gradle-wrapper.properties \
  app/schemas/io.github.lionelsy.zoteroreader.data.db.AppDatabase/{1,2,3}.json
git ls-files -- .zcode .gradle app/build local.properties
bash docker-build.sh :app:dependencies --configuration releaseRuntimeClasspath
```

通过标准：纳入清单包含 schema 与 Wrapper；最后一条 `git ls-files` 输出为空；`NOTICE` 覆盖 release 运行时依赖与 PSL MPL-2.0；`LICENSE` 已由维护者确认。**本轮只允许本地仓库和草稿，不 push、不公开。**

**阻塞**：最终许可证文本/版权主体/年份、NOTICE 范围、Zotero/Microsoft 条款需要维护者/法律确认（H-01、H-02、H-10）。

### 2.3 P0-2 名称、第三方身份与隐私政策

**现状（open）**

- 没有 `PRIVACY.md`、没有非官方声明、没有 About/Legal/开源许可页；`SettingsScreen.kt:515` 唯一外部链接是 Zotero Keys；APK 内没有 assets 法律文本，只有 OkHttp PSL 的 MPL-2.0 NOTICE。
- 同一项目至少 6 个名称：README `Zotero OneDrive Reader`、桌面 `Zotero Reader`、Gradle `ZoteroOneDriveAndroid`、applicationId/namespace `io.github.lionelsy.zoteroreader`、OAuth scheme `zoterood`、主题 `ZoteroStudyTheme/Theme.ZoteroOD`。
- 许可决策筹备员 2026-12-03 抓取的 Zotero 商标政策明确禁止未关联产品使用其注册商标；Microsoft API 条款要求书面隐私声明与撤销授权入口。当前没有书面许可，也没有隐私政策。
- 数据流调查发现 README 与代码存在偏差：README 称“仅按附件路径 GET”，代码还会 `GET /me` 并在 404 时 `GET .../{key}:/children`；README 称本地文件夹 PDF 不计缓存，外部打开时实际会复制到 `pdf_cache/external_preview/`；README 称“硬件级 Keystore”，代码允许普通 Keystore 后端。

**归属阶段与所有者**

- P02 隐私撰稿员：基于数据流写 `PRIVACY.md` 初稿，覆盖 Zotero API Key/用户 ID/文库元数据/笔记/批注、OneDrive 令牌/Client ID/Microsoft 显示名与邮箱、PDF 缓存、SAF 授权、崩溃诊断，以及保留、删除、撤销和联系渠道。
- P05 发行命名编辑员：统一 `strings.xml`、README、Azure 示例名和发布材料的名称矩阵；按维护者决定改名或保留。
- P05 设置可达员：在设置页落实隐私/法律/开源许可入口；本轮默认应用内展示本地文本。
- P05 中文指引主笔：更新 README，删除与代码不符的“仅附件路径”“本地 PDF 不计缓存”“硬件级 Keystore”等过强表述，补非官方声明和 debug 构建风险。
- 复核：P02 合规口径复核员、P05 文案边界复核员；P08 检查清单员按第 2 项放行。

**验证方式**

- 逐项对照数据流清单：凭据、`Files.Read` 范围、本地缓存、外部打开、保留、清除、撤销、联系人；每条在 `PRIVACY.md` 有对应文字。
- Debug 预览包中设置页可到达隐私/法律入口；本地文本可读；README 与首启文案不再出现旧绕行说明。
- P05 Gate：`UiCopyTest`、`OneDriveSignInUiLogicTest`、`assembleDebug`；P08 第 2 项检查名称、第三方身份、隐私政策和设置入口。
- 若未来上 Play，隐私政策还必须是公网 HTTPS、全球可访问、非 PDF，并在商店条目和应用内都链接；本轮不满足，也不提交。

**阻塞**：最终名称/商标许可或改名、非官方声明文案、隐私政策最终文本/联系人/撤销链接、是否部署公网 URL（H-02、H-03、H-10）。

### 2.4 P0-3 正式签名、版本、备份责任、同签名升级与 16 KB

**现状（open）**

- `applicationId=io.github.lionelsy.zoteroreader`、`versionCode=1`、`versionName=1.0.0`；release/debug 均无 `signingConfig`，仓库无 keystore，`assembleRelease` 只能产出未签名 APK。
- 唯一现有产物是 debug APK（19,950,074 B），合并清单 `android:debuggable="true"`；升级路线员解析其证书为 `CN=Android Debug`、SHA-256 `06:F9:…:A5`、仅 v2 签名；不是可对外发布的正式包。
- `allowBackup=false`、`fullBackupContent=false`，`data_extraction_rules` 对 cloud-backup/device-transfer 全域排除；卸载/换机后 Room 库、加密凭据、PDF 缓存、`isRead/lastReadPage` 等本地阅读状态不可恢复。**备份责任**（是否维持 `allowBackup=false`、是否提供导出/导入、如何公告数据丢失）是 P0-3 的产品决定，见 H-06。
- 现有 debug APK 的 64 位 `.so` 已满足 16 KB 对齐（`p_align=0x4000`），但 release 候选包尚未构建，不能用 debug 结论代替正式包验证。
- 无 tag、无 CHANGELOG、无版本递增规则；debug 与正式签名身份不同，现有 debug 用户不能 `adb install -r` 覆盖正式包，必须卸载重装。

> **2026-12-05 更新**：以上是 P01 时的事实，正文没有回写。现在版本号是 `versionCode=2`、`versionName=1.0.1`（唯一来源 `version.properties`）；`signingConfigs.release` 已改为可选（`docs/releasing.md` §1.1、§5.3）；`CHANGELOG.md` 与版本递增规则（`docs/releasing.md` §2）已有；配置备份的导出/导入已实现，只含凭据与阅读偏好，本地阅读状态仍不在备份里（H-06）；未签名 release 包在 2026-12-04 已能产出（`docs/quality-backlog.md`「门禁记录」），但它的 16 KB 对齐没有重新核对（`docs/device-matrix.md` §0 静态检查行）。仍未变：无 tag、未发布、正式 keystore 未提供（现有 debug 包不能原位升级为正式包）、没有真机验证。

**归属阶段与所有者**

- P02 版本签发员：维护版本字段、`applicationId`、清单回调；写 `docs/releasing.md`（tag、versionCode 递增、密钥保管、升级演练）；本轮只准备临时演练证书路径，不接正式 keystore。
- P02 封装构建员：生成 Wrapper，保持 Docker 构建入口；P02 底座门控员验证未签名 release 可产出。
- P07 候选冻结员：从干净 checkout 构建候选；签名见证员核对证书、包名、版本和 release 标记；升级演练员执行 debug→正式/同签名升级；兼容打包员检查权限、ABI、16 KB；候选独立核验员放行。
- P08 制品归档员/检查清单员：归档已验收制品，按六项检查放行；发布事务员只在授权后执行。

**验证方式**

```bash
# P02 底座
bash docker-build.sh :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
# P07 候选（Build Tools 路径按实际版本替换）
"$tools/apksigner" verify --verbose --print-certs /out/app-release.apk
"$tools/aapt" dump badging /out/app-release.apk
"$tools/apkanalyzer" manifest debuggable /out/app-release.apk
"$tools/zipalign" -c -P 16 -v 4 /out/app-release.apk
adb -s "$UPGRADE_SERIAL" install "$PREVIOUS_SIGNED_APK"
adb -s "$UPGRADE_SERIAL" install -r "$RC_APK"
```

通过标准：JVM/lint 通过；未签名 release 可产出；正式包 `debuggable=false`；包名/版本与冻结记录一致；证书与渠道预期一致；同签名原位升级保留数据；16 KB 实际 release 包验证通过。P08 六项检查全部有证据。

**本轮状态**：只能做未签名/临时演练签名构建；正式 keystore、正式签名包、tag、同签名升级、16 KB 正式包全部未完成。**现有 debug 用户升级必须卸载，阅读进度不可恢复；该影响必须写入发布说明。**

**阻塞**：正式 keystore/alias/口令/保管人、applicationId/OAuth 回调方案、versionCode/tag 规则、真机升级演练（H-04、H-05、H-06、H-08、H-14）。

### 2.5 P0-4 附件错配（Graph 与 SAF）

**现状（open）**

- Graph 精确路径 404 后，`OneDriveGraphClient.kt:739-757` 先选“同扩展名最大文件”，再退到“任意最大非隐藏文件”；SAF 在文件名不匹配时 `OneDriveFileManager.kt:649-653` 直接取最大 PDF。
- 现有 `OneDriveGraphClientTest.kt:185/205/213/217` 把 `MissingRenamedPaper.pdf` 返回为 `ActualPaper.pdf` 断言为成功；这条测试本身就是错件行为的证据，不能作为 P0-4 已完成的依据。
- 下载成功路径会把结果登记为已缓存；错件可能被当成离线可用，桌面刚改名、镜像只同步旧版或存在多副本时风险最高。

**归属阶段与所有者**

- P03 附件契约员：定义候选优先级、歧义提示、旧缓存处理规则；交付入口与预期结果表。
- P03 云端选件员：修改 `OneDriveGraphClient.kt`，404 后只接受有文件名依据的候选，保留正常精确/规范化路径。
- P03 本地归档员：修改 `OneDriveFileManager.kt`（必要时 `PdfCacheManager.kt`），统一 SAF 与直接路径语义；处理可辨识的旧错缓存、缓存标志刷新、重下载。
- P03 错件样例员：补 `OneDriveGraphClientTest.kt`、`OneDriveFileManagerAttachmentMatchTest.kt`，覆盖 404 后错名 PDF、双副本、只有非 PDF、规范化歧义、旧错缓存。
- 复核：错件独立审阅员；门控：数据门控员。

**验证方式**

```bash
bash docker-build.sh :app:testDebugUnitTest \
  --tests 'io.github.lionelsy.zoteroreader.data.onedrive.OneDriveGraphClientTest' \
  --tests 'io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManagerAttachmentMatchTest' \
  --tests 'io.github.lionelsy.zoteroreader.data.zotero.ZoteroSyncRepositoryTest' \
  --tests 'io.github.lionelsy.zoteroreader.ui.SyncRetryFlowTest'
```

负例必须断言：**不返回错名文件、没有新缓存记录、没有错误的“已离线”状态**；有有效候选时才按既定顺序打开；同名内容落后于桌面镜像的边界要在验收/说明中保留。旧错件 fixture 必须经过 `resolveExistingCachedFile`（它可能在 Graph 定位前就返回旧缓存）；对可辨识的错件做定向失效，保留匹配的旧缓存和阅读进度。P06 定向测试、P07 设备剧本再覆盖三个 UI 重试入口和真实附件。

**本轮状态**：open；没有新测试，现有 220 项中的相关断言仍把错件当成功。**不能因为测试全绿就判 P0-4 完成。**

### 2.6 P0-5 “清除全部数据”语义

**现状（open）**

- `MainViewModel.kt:1465-1506` 的清除会等待同步、关闭 PDF 阅读器、取消预取、释放 SAF、`signOut()`、清凭据、清缓存、清库；但没有取消 `activeOpenAttachmentJobs`（`:280`）和 OneDrive `activeDownloads`（`OneDriveFileManager.kt:338`）。
- 应用级 OAuth 换码在 `ZoteroOdApp.kt:273` 的 `applicationScope.launch` 中执行，没有保存/取消句柄；换码返回后仍可能写回令牌（`OneDriveAuthManager.kt:440-441`）。
- Zotero Key 验证在网络返回后仍可写回 `prefs.zoteroApiKey`（`ZoteroSyncRepository.kt:797`）；清除后旧响应可能重新落凭据。
- Keystore 运行时降级时，`AppPreferences.kt:262-270` 的 `clearAll()` 在 `fallbackActive` 时直接返回，不删除加密容器；重启后原存储若恢复可读，旧凭据可能重新出现。
- `clearAllCredentials` 不清 `last_crash.txt`，也不清 collapsed/pinned 分组键；这属于同一次清除的产品语义，需在 P05/P08 文案中说明（H-12）。

**归属阶段与所有者**

- P04 清除写入盘点员：从清除按钮追踪同步、Key 验证、打开/重下载/切换 PDF、预取、OAuth 换码/刷新/资料、SAF 授权；交付写入任务、作用域和停止顺序。
- P04 清除协调员：独占 `MainViewModel.kt`，关闭入口、等待当前写入、再清凭据/库/缓存；必要时改 `SettingsScreen.kt`。
- P04 回调驻留员：修改 `ZoteroOdApp.kt`，跟踪应用级回调任务，使浏览器和粘贴共用停止/复位路径。
- P04 凭据容器员：修改 `AppPreferences.kt`，覆盖初始化降级和运行时降级的磁盘删除路径，失败要反馈。
- P04 授权会话员：修改 `OneDriveAuthManager.kt`，实际生效 Client ID 变化时使旧令牌/资料/待回调会话失效。
- P04 下载终止员：修改 `OneDriveFileManager.kt`/`PdfCacheManager.kt`，让 Graph、SAF 复制、预取退出后再清文件和缓存元数据。
- 测试：清除竞态证人（`ClearAllDataFlowTest`、`AppPreferencesClearTest`）、换号验收员（`OAuthSessionLifecycleTest`、`OneDrivePastedCallbackTest`）；复核：会话独立审阅员；门控：清除门控员。

**验证方式**

```bash
bash docker-build.sh :app:testDebugUnitTest \
  --tests 'io.github.lionelsy.zoteroreader.ui.ClearAllDataFlowTest' \
  --tests 'io.github.lionelsy.zoteroreader.data.prefs.AppPreferencesClearTest' \
  --tests 'io.github.lionelsy.zoteroreader.data.onedrive.OAuthSessionLifecycleTest' \
  --tests 'io.github.lionelsy.zoteroreader.data.onedrive.OneDrivePastedCallbackTest'
```

用可控挂起点让旧任务停在响应点，触发清除/换 ID，放行旧响应，检查凭据、缓存文件、缓存指针和 UI 状态；清除后历史库/水位清空、SAF 授权释放；磁盘凭据删除失败要显示失败。P06 的密存重启验收员验证清除后进程重启、重新打开凭据容器仍为空；P07 在签名包做用户路径验收。

**本轮状态**：open；没有新测试，无设备重启证据。**不能把“清除按钮点了没报错”当作完成。**

### 2.7 P0-6 全量同步失败后的重试

**现状（open）**

- `MainViewModel.kt:1385` 的 Snackbar 重试、`MainScreen.kt:189/244` 的侧栏/顶栏重试、`ItemListPane.kt:191` 的列表错误条最终都调用 `syncLibrary(forceFullSync=false)`；全量重建中途失败后点“重试”会改走增量，水位以下缺项不会补回。
- `README.md:159` 仍保留绕行说明：“此时点重试执行的是增量同步……请再点一次重新拉取全部”。这说明问题在文档中已存在，不是猜测。
- 正常“立即同步”继续走增量是正确行为；修复只应让**失败重试保留失败操作的类型**，不能把所有同步都改成全量。

**归属阶段与所有者**

- P03 同步重试员：修改 `MainViewModel.kt`、`MainScreen.kt`、`ItemListPane.kt`，必要时 `LibrarySidebar.kt`；错误条/侧栏/Snackbar 三个重试入口保留失败操作类型。
- P03 全量重试证人：在 `ZoteroSyncRepositoryTest.kt` 与新增 `ui/SyncRetryFlowTest.kt` 用已有水位、缺历史条目、全量中断的 fixture 验证恢复。
- 复核：同步独立审阅员；门控：数据门控员。

**验证方式**

- 用已有水位且缺历史条目的 fixture：中断一次全量，通过错误提示重试，断言缺项补回；单次成功提示不足以过门。
- 三个 UI 重试入口分别验证；P06 定向 UI 测试或 P07 设备剧本覆盖。
- 通过标准：重试后水位以下缺项被补回，普通同步仍为增量，README 删除旧绕行说明。

**本轮状态**：open；没有新测试，三个入口仍是 `forceFullSync=false`。

### 2.8 P0-7 首屏三路径与真实入门

**现状（open）**

- `FirstRunGuideCard.kt:129/170/235` 仍是 Step 1 粘贴 Zotero API Key、Step 2 立即同步、Step 3 登录 OneDrive；没有“只看文库/笔记”“本地文件夹 PDF”“OneDrive PDF”的三路径选择。
- `strings.xml:9-18` 的 guide 文案对应这三步；grep 不到“本地文件夹/SAF”在首启卡片中的路径。
- `README.md:97-150` 安装段先讲 Azure 注册、Vivo X Fold 6 和 debug APK；没有新账号、换浏览器、拒绝授权、离线重开的验收说明。
- 首启没有隐私入口；与 P0-2 的设置入口联动。

**归属阶段与所有者**

- P05 新手旅程测试员：准备干净安装的预期步骤、失败恢复剧本、新账号与本地镜像清单。
- P05 首屏路径编辑员：修改 `FirstRunGuideCard.kt`、`UiCopy.kt`，让用户先选文库/笔记、本地文件夹、OneDrive。
- P05 首启导航员：修改 `MainScreen.kt`、`MainViewModel.kt`、`ItemListPane.kt`，把首屏动作接到已协定的设置/授权入口。
- P05 设置可达员：独占 `SettingsScreen.kt`，落实隐私入口、SAF 选择、自填 Client ID/公共 ID（若启用）流程、回调粘贴框的 IME/滚动/语义。
- P05 中文指引主笔：更新 README/PRIVACY，写一屏快速开始、镜像目录示例、SAF 副本与 LRU、全量重试、已知限制、卸载/升级影响。
- 复核：文案边界复核员；门控：首启门控员；P07 新号试读员/版式实测员。

**验证方式**

```bash
bash docker-build.sh :app:testDebugUnitTest \
  --tests 'io.github.lionelsy.zoteroreader.ui.sidebar.UiCopyTest' \
  --tests 'io.github.lionelsy.zoteroreader.data.onedrive.OneDriveSignInUiLogicTest' \
  :app:assembleDebug
```

Debug 预览至少走通三个入口和设置里的隐私链接：文库/笔记路线可直接开始 Zotero 配置；本地路线能找到系统选目录入口；OneDrive 路线能到达实际支持的授权方式。P07 用真实新账号验证正常回跳、换浏览器、拒绝/取消授权后返回重试、离线重开；真实账号操作只有维护者能完成。

**本轮状态**：open；无真机/真实账号，三路径未验收。

### 2.9 P0 完成定义

P0 完成不等于“已发布”。至少同时满足：

1. 独立本地仓库有根 `.gitignore`，`git ls-files` 包含 schema/Wrapper，不包含 `app/build`、`.gradle`、`.zcode`、`local.properties`、密钥和 APK。
2. `LICENSE`、`NOTICE`、`PRIVACY.md` 已按维护者确认的文本落稿；名称/第三方身份/隐私入口通过 P05/P08 检查。
3. P02 的 `testDebugUnitTest + lintRelease + assembleRelease` 从当前快照首跑通过；未签名 release 可产出。
4. P03 的附件负例和全量重试测试通过；P04 的清除竞态/换号测试通过；P05 的三路径 Debug 预览通过。
5. P06 的 Android 真库迁移、Compose 冒烟、密存重启、PDF 性能/退避回归在设备上通过。
6. P07 用正式签名候选包完成 `apksigner`/`aapt`/`apkanalyzer`/`zipalign` 检查和同签名升级；16 KB 用实际 release 包验证。
7. P08 六项发布前检查全部有证据；维护者已确认发布渠道和发布动作。
8. 任何设备/账号/渠道未覆盖项都明确标注，不用“应该可以”代替证据。

### 2.10 P1 与延期范围

首发范围只承诺 P0。以下 P1/P2 不作为本轮公开发布门槛，但其中与 P0 重叠的最小集必须在对应阶段完成：

| 项 | 阶段 | 处置 |
|---|---|---|
| Wrapper、PR CI、CHANGELOG、CONTRIBUTING、SECURITY、issue 模板 | P02/P06 | Wrapper 是 P0-3 前置，P02 必须做；其余文档/CI 可在 P02 最小集，完整版延期 |
| Android Room 真库迁移、Compose UI 冒烟 | P06 | P1；首发前至少完成与 P0 相关的迁移/冒烟 |
| PDF 分屏摘要按需加载、预取最终计数、SAF 缓存说明 | P06 | P1；与 P0-2 文档一致性相关的部分在 P05 修正 |
| 维护者公共 OneDrive Client ID / Entra 注册 | P05/P07 | 延期；本轮保留用户自填 Client ID |
| 真机矩阵、TalkBack、200% 字体、IME、三键、折叠/平板、诊断版本号 | P06/P07 | P1；本轮无设备，全部标未覆盖 |
| 依赖漏洞巡检（OSV）、依赖升级 | P06 | P1；不阻塞本地构建，但发布前应有清单 |
| targetSdk 36、Play/F-Droid 提交、AAB、复现构建、R8 | P06/P08 | 延期；本轮不提交商店 |
| README 英文、截图、架构图、RTL | P05/P2 | 延期 |

---

## 3. 本轮临时决定与正式发布前必须确认的条目

### 3.1 本轮采用的临时默认

这些默认只让自动化继续推进；**任何一项都不构成对外授权、法律意见或发布承诺**。P07/P08 只要发现对应项未获维护者确认，就必须保持 `needs_human`。

| ID | 临时默认 | 影响 | 依据/备注 |
|---|---|---|---|
| D-01 | LICENSE 暂按 Apache-2.0 准备 | 可先写 LICENSE/NOTICE 草稿；不能对外声明已授权 | 许可调查：运行时依赖多为 Apache-2.0，未发现 GPL/AGPL/vendored PDF 库；仍需法律确认 |
| D-02 | 保留应用显示名 `Zotero Reader` 与 OAuth scheme `zoterood`；`applicationId` 当时的临时默认已被 D-16 取代 | 内部/演练可继续；公开前必须取得 Zotero 书面许可或改名 | Zotero 商标政策禁止未关联产品使用其注册商标；当前无许可 |
| D-03 | 首发渠道按 GitHub Releases 准备 | 只准备本地 release kit/发布说明草稿；不创建远端 release | 本轮不 push；没有公开仓库/tag，远端 draft 也无法创建 |
| D-04 | 隐私政策暂不部署公网 URL，应用内展示本地文本 | 可做应用内入口和本地文本；不能满足 Play 的公网隐私政策要求 | 当前连 PRIVACY.md/入口都还没有，P02/P05 要补 |
| D-05 | OneDrive 继续使用用户自填 Azure Client ID | 保留现有自注册路径；不提供开箱即用的公共 ID | 公共 Client ID/Entra 注册延期；README 需说明 |
| D-06 | release 签名只用临时演练证书 | 可验证打包/签名路径；不得作为发布证书，不得分发给用户 | 正式 keystore/alias/口令由维护者提供；演练证书放 gitignored 目录（2026-12-05 更新：演练证书与正式 keystore 都不在仓库内，由维护者保管，规则见 `docs/releasing.md` §5.1–§5.3；签名已改为可选——只有根目录存在 `keystore.properties` 且四项齐全时才启用，默认产出未签名包，通过 Docker 构建时本地签名走不通，见 §3.4 的 H-25） |
| D-07 | 无真机/模拟器，设备项标记未覆盖 | 只能做 JVM/静态检查；不能写“设备已验证/稳定” | P01 时无 `app/src/androidTest/`、无 connected 报告（2026-12-05 更新：`app/src/androidTest/` 现有 3 个测试类，从未在设备上执行，仍无 connected 报告） |
| D-08 | 不提交 F-Droid/Play，不创建远端 tag，不 push，不发布 | 本轮只做本地准备；P08 发布动作全部等待授权 | 明确边界见第 5 节 |
| D-09 | P02 在本地建立独立 Git 仓库；先落 `.gitignore`，保留 `app/schemas` 和 Wrapper | 解决“父 monorepo 未跟踪”问题；不改变远端 | 87 个纳入文件，排除 3115 个构建/缓存文件 |
| D-10 | 本轮保持 `versionCode=1`、`versionName=1.0.0`；正式 tag/递增规则待定 | 可做本地构建；不能作为正式发布版本 | 无 tag、无 CHANGELOG；versionCode 规则需 H-14（2026-12-05 更新：现为 `versionCode=2`、`versionName=1.0.1`，唯一来源是根目录 `version.properties`；仍无 tag、未发布，`CHANGELOG.md` 已有；1.0.1 相对从未发布的 1.0.0 快照含包名变更与功能新增，版本号是否符合 PATCH 语义归 H-14，见 §3.4 的 H-29 与 `docs/releasing.md` §2.2） |
| D-11 | 220 项是既有产物，P02 首跑为准 | 不把旧报告当本轮通过证据 | P01 只解析 XML，未运行 Gradle |
| D-12 | P02 用容器内 Gradle 8.11.1 生成 Wrapper；CI 可继续用镜像内 gradle | 解决克隆后无 `./gradlew`；避免首次构建绕开镜像校验 | 容器内 `./gradlew` 首次会下载约 130 MB 发行包，需网络 |
| D-13 | 构建产物、演练签名包、报告只放本地 `dist/` 或 workflow run 目录，gitignored | 防止 200 MB 构建产物/密钥进入提交 | 不提交 APK/AAB/keystore/local.properties |
| D-14 | P01 只写本文档；不改源码、不运行 Docker/Gradle、不接触设备 | 保证裁决独立 | 本文所有代码结论来自只读阅读/命令 |
| D-15 | “四项已修复”不作为已验收；需要 P02/P06 补证据 | 文档不得引用为已修/稳定 | 设计文档未列四项名称/证据；快滚与 debug 卷机制存在但无回归/第二次构建/设备证据 |
| D-16 | 2026-12-04 维护者决定：`applicationId`/`namespace` 变更为 `io.github.lionelsy.zoteroreader`；应用显示名与 OAuth scheme 暂不变 | 改名前的构建不再被覆盖升级，需卸载后在新应用里重新配置；旧应用导出的配置备份不能导入；Azure 回调地址不变 | 源码、测试、Room schema 目录、构建配置与文档已机械替换；NOTICE 与隐私文本中的包名同步更新 |

### 3.2 正式发布前必须由维护者确认

以下条目是**发布阻断项**或**渠道/设备前提**。建议在 P07 冻结前完成 H-01～H-07，在 P08 发布前完成 H-08～H-15；未签收时，对应阶段只能输出 `needs_human`，不能自行放行。

| ID | 必须确认的事项 | 为什么阻断 | 影响阶段 | 建议签收点 |
|---|---|---|---|---|
| H-01 | LICENSE 最终文本、版权主体/年份、授权范围（源码/图标/文档/schema）、NOTICE/第三方归属、是否有 Zotero AGPL 代码混入 | 无许可证=默认保留所有权利，不能合规分发；NOTICE 缺失会违反 Apache-2.0/MPL-2.0 | P02/P08 | P02 合规复核前 |
| H-02 | 应用名称/桌面名/README 标题/Azure 示例名是否使用 Zotero/Microsoft 商标；取得书面许可或改名；非官方声明文案（2026-12-05 补充“公开前是否改名”，见 §3.4） | Zotero 注册商标禁止未关联产品使用；Play/F-Droid 有商标/仿冒审核；改名会影响 applicationId/OAuth | P05/P08 | P05 命名落稿前 |
| H-03 | 隐私政策最终文本：数据类别、目的、存储/加密、保留/删除、撤销授权、联系人；应用内入口；是否部署公网 URL | 当前无政策；Microsoft 条款要求书面隐私声明/撤销入口；Play 要求公网 URL（2026-12-05 更新：政策文本已有——`PRIVACY.md` 文档版本 1.0.2，随包副本可在设置页离线阅读；仍没有公网网址，最终文本与联系方式待确认，细分待定项见 §3.4 的 H-17～H-21） | P02/P05/P08 | P02 初稿、P05 入口、P08 放行 |
| H-04 | 正式 release keystore 文件/alias/store/key 口令/有效期/保管人/离线备份；是否启用 v3/Play App Signing | 无正式密钥只能产出未签名或演练包；同签名升级和长期更新依赖它 | P07/P08 | P07 签名前 |
| H-05 | 包名：**已决定**（2026-12-04 变更为 `io.github.lionelsy.zoteroreader`，见 D-16）。仍待确认：Debug 与正式包是否共存；旧包名应用卸载前的 OAuth 回调路由 | 同包名换证书无法原位升级；两个包同时接收同一 scheme 会影响浏览器路由 | P05/P07 | P05 命名/回调定稿前 |
| H-06 | 现有 debug 用户迁移方案：接受“卸载→重装→重输 Key/Client ID→重新登录→重新授权→全量同步”，还是先开发导出/导入（2026-12-05 更新：配置备份的导出/导入已实现，只含凭据与阅读偏好，不含文库、阅读进度、PDF、SAF 授权；剩余待办是真机验证“导出→卸载→重装→导入”的往返，以及 release notes 对两类旧用户的告知，见 `docs/releasing.md` §7） | `allowBackup=false`，卸载会丢 Room/凭据/PDF/阅读进度；对文库与阅读进度没有导出功能 | P07/P08 | P07 升级演练前 |
| H-07 | OneDrive 公共 Client ID/Entra 注册：是否申请、所有者、回调 URI、租户范围；还是长期只支持自填 | 公共 ID 决定开箱体验和审核可测试性；自填模式限制普通用户 | P05/P07 | P05 公共注册对接前 |
| H-08 | 首发渠道与发布授权：GitHub 仓库名/可见性、tag/versionCode/CHANGELOG 责任人、release notes、是否允许 push/发布 | 本轮不 push；没有授权不能创建远端仓库/tag/release | P08 | P08 发布事务前 |
| H-09 | 真机/模拟器与测试账号：API 26/29/31/34/35/36、折叠/平板、TalkBack/200% 字体/IME/三键/横屏/16 KB；Zotero 测试 Key、Azure Client ID、OneDrive 测试账号 | 无设备无法完成 P06/P07 设备门；不能用静态检查代替 | P06/P07 | P06 设备门、P07 验收 |
| H-10 | 法律/第三方条款：Zotero API 条款、Microsoft Graph/API/Trademark 条款、OkHttp PSL MPL-2.0、Android 开发者验证 | 公开分发前的合规基础；本轮调查不构成法律意见 | P02/P08 | 公开 release 前 |
| H-11 | `zoterood-android-debug-home` Docker 卷的保留/交接；若丢失，现有 debug 用户连 debug 增量更新都需卸载 | 该卷保存现有 debug 签名私钥；删除会改变签名身份 | 运营/P07 | 交接时 |
| H-12 | 产品语义：清除全部数据是否也删 `last_crash.txt` 和 collapsed/pinned 分组键；退出登录是否调用 Microsoft 撤销端点；README 是否披露 debug 构建/外部预览缓存/SAF 旧授权 | 影响隐私承诺与用户预期；当前代码与 README 有偏差 | P04/P05/P08 | P05 文案定稿前 |
| H-13 | 构建环境：Docker Desktop 内存 ≥4–6 GB（`-Xmx3072m`）、冷缓存可访问 dl.google.com/repo.maven.apache.org | 不满足会 OOM/下载失败，P02/P03 无法构建 | P02/P03 | P02 首跑前 |
| H-14 | 版本/tag 规则：首发 tag、versionCode 递增、CHANGELOG 责任人、支持版本政策 | 无规则无法形成可复现发布记录；F-Droid 要求版本 tag | P08 | P08 版本记录前 |
| H-15 | 若未来上 Play/F-Droid：targetSdk 36、AAB、公网隐私政策、Data safety、12 名测试者 14 天、US$25、F-Droid 3 个月活跃/fastlane/tag、渠道证书差异 | 当前条件均不满足；本轮不提交 | 延期 | 渠道决策时 |

### 3.3 决定生效与变更规则

- 本文的 `D-*` 是临时默认，`H-*` 是待确认项。维护者确认后，应在 P07/P08 的 `needs_human` 清单中逐项签收，并记录日期、确认人和影响范围。
- 名称、applicationId、OAuth 回调、签名证书、渠道任一变化，都必须重跑受影响的 P02/P05/P07 Gate；不能只改文档。
- 如果维护者选择改名或改包名，`applicationId` 保留/迁移、Debug 共存、OAuth scheme 归属要一起决定；不要先改 UI 名称再补技术迁移。
- 如果维护者选择“只发 GitHub Releases”，Play/F-Droid 的 H-15 可以继续延期；但 LICENSE、隐私、签名、设备、发布授权仍然必须完成。

### 3.4 2026-12-05 新登记的待定事项（只登记，不替维护者决定）

| ID | 待定事项 | 可选项 | 这次暂按哪种处理 | 是否阻断发布 |
|---|---|---|---|---|
| H-16 | 是否采用行为准则（Code of Conduct）。仓库目前没有 `CODE_OF_CONDUCT.md` | (a) 采用 Contributor Covenant 2.1：落为 `CODE_OF_CONDUCT.md`，采用前要填入举报联系方式、确认执行人、选定语言；(b) 不采用：`CONTRIBUTING.md` 现有的协作规则即为全部约定 | 未处理：这次没有新增任何文件，等维护者决定 | 否 |
| H-02（补充） | 公开发布前是否给应用改名 | (a) 保持应用名 `Zotero Reader`，公开发布前取得 Corporation for Digital Scholarship 的书面许可；(b) 改为不含 Zotero 商标的名称，届时再决定包名与 OAuth scheme 是否随之调整（改包名意味着已安装用户再次卸载重装，见 D-16） | 应用名与包名 `io.github.lionelsy.zoteroreader` 这次保持不变；2026-12-06 仓库主人决定公开时不改名、仓库名沿用，并且不申请 (a) 中的书面许可；`README.md` 与 `README.en.md` 已写明 Zotero 是 Corporation for Digital Scholarship 的注册商标、本项目是非官方客户端 | 是（沿用 H-02 的阻断口径：D-02 要求的“书面许可或改名”两项都没有做，仓库主人知情后决定照现名公开） |

商标依据：Zotero 官方商标页（2026-12-05 抓取，<https://www.zotero.org/trademark/>）写明 Zotero 是 Corporation for Digital Scholarship 的注册商标，未关联该机构的产品或服务不得使用。这里只是转述，不构成法律意见。

#### 3.4.1 文档一致性核对时登记的事项（2026-12-05，核对员）

下表汇总同一轮里几位整理员在交接中留下的、需要维护者决定的事项。各整理员都已按“这次暂按”一栏的默认处理把文档改到互相一致；换另一种选项时，按该栏列出的位置回改。这些改动随 2026-12-05 的提交入库；除特别注明外，各整理员自己没有运行 Gradle、Docker 或任何测试，统一门禁的结果见 `docs/quality-backlog.md`「门禁记录」。

| ID | 待定事项 | 可选项 | 这次暂按哪种处理 | 是否阻断发布 |
|---|---|---|---|---|
| H-17 | 隐私政策是否需要公开网址，以及 `PRIVACY.md` 是否作为 GitHub Release 附件 | (a) 保持现状：只随 APK 提供离线文本，政策与设置页都写“当前没有公网网址”；(b) 把 `PRIVACY.md` 做成公开网页，并把网址写进政策头部、§13 和设置页 | 暂按 (a)。是否附为 Release 资产两份文档说法不一，没有擅自统一：`docs/releasing.md` §8.2 写“资产正好 7 个”，不含 `PRIVACY.md`（`NOTICE` §7.10 与 `release.yml` 的步骤摘要同此）；`docs/release/channel-preflight.md` §2.4、§2.6 把 `PRIVACY.md` 列为第 8 个资产，并把它当作草稿正文里的隐私链接 | Play/F-Droid 阻断（H-03 口径）；GitHub Releases 首发不阻断 |
| H-18 | 隐私政策的联系方式 | (a) 维持“通过本项目的 GitHub 仓库 Issues 联系维护者”，不写邮箱和仓库地址；(b) 在政策里写出仓库地址；(c) 另设专用邮箱并写进政策 | 暂按 (a)（`PRIVACY.md` §13 与随包副本）。注意仓库目前是私有的（2026-12-05 `gh repo view --json visibility` 返回 `PRIVATE`），公开之前外部用户无法提交 Issue | 否；公开分发前需要能联系上 |
| H-19 | 隐私政策的生效日期与文档版本 | (a) 生效日期取修订日 2026-12-05，文档版本记为 1.0.2，“适用应用”一行写 versionName 1.0.1；(b) 生效日期改为公开发布日，并把文档版本与应用版本绑定 | 暂按 (a)。2026-12-06：§10.2 按新的清除顺序再次修订，更新与生效日期随之改为 2026-12-06（仍取修订日），文档版本仍是 1.0.2。发布前若改 versionName，需要同步 `PRIVACY.md` 第 9 行与随包副本。2026-12-06 仓库主人确认：文档版本保持 1.0.2，不另起版本号；§10.2 的措辞仍待其本人过目。2026-12-07：为「检查更新」（H-48）新增 GitHub 端点与 6.6 节，沿用“不另起版本号”的口径，文档版本仍是 1.0.2，更新与生效日期改为 2026-12-07（仍取修订日）；§13 里一直写着 2026-12-05 的日期随头部更正 | 否 |
| H-20 | 是否在首次同步前运行时申请通知权限（`POST_NOTIFICATIONS`） | (a) 不申请；(b) 运行时申请 | 暂按 (a)，代码没有改。Android 13 及以上默认看不到同步进度通知；政策 §6.2、`strings.xml` 的 `settings_first_sync_hint` 与 README 已按此写（依据官方文档与代码推断，未在真机验证） | 否 |
| H-21 | 设置页隐私入口的名称，以及未被引用的字符串资源 | (a) 统一为界面实际显示的“隐私政策”：删除 `strings.xml` 里没有被引用的 `settings_privacy_policy_title`（“隐私与数据”）；(b) 把卡片标题改成“隐私与数据”：需要改 `SettingsScreen.kt`，并同步政策头部、§13、README 与 docs | 已按 (a) 完成（2026-12-05）：13 条没有被引用的资源已从 `app/src/main/res/values/strings.xml` 与 `values-en/strings.xml` 删除（含 `settings_privacy_policy_title`），界面、政策、`NOTICE` 与 README 仍统一写“隐私政策”；`i18n/LegacyStringsCleanupTest` 守住这组名字不再出现在任一语言文件 | 否 |
| H-22 | `release.yml` 的许可校验是否加两项自动检查 | (a) 在 CI 里生成 `releaseRuntimeClasspath` 报告，并与 `NOTICE` §3.1/§3.2 的 115 行做集合比对；(b) 对 APK 内 OkHttp 自带的 `okhttp3/internal/publicsuffix/NOTICE` 与 `third_party/licenses/` 副本做 `cmp`；(c) 两项都加；(d) 都不加 | 已按 (c) 完成（2026-12-06）：新增 `scripts/license-check.sh`，默认经 `bash docker-build.sh :app:dependencies --configuration releaseRuntimeClasspath` 生成报告，与 `NOTICE` §3.1、§3.2 做集合比对，并从 release APK 解出 `okhttp3/internal/publicsuffix/NOTICE` 与 `third_party/licenses/` 副本逐字节比较。`release.yml` 在构建后以 `--runner gradle` 调用；测试为 `scripts/tests/license-check-test.sh`。修复包记录：2026-12-06 在本地 Docker 跑通（115/115，PSL NOTICE 一致）；`release.yml` 仍没有 GitHub Actions 运行记录。同日收尾：脚本漏掉了写在版本箭头之后的约束（`group:artifact:1.0 -> 1.2 (c)`），已修并加用例（现共 10 个），用例由 `check.yml` 每次运行，真实报告仍是 115/115。检查在流程里的位置见 H-47（2026-12-06 已挪到产物上传之前） | 否 |
| H-23 | `NOTICE` §8 写“商标”还是“注册商标” | (a) “商标”，不对注册状态作陈述；(b) “注册商标”，与 `README.md`、`README.en.md` 一致（注册状态未核实） | 暂按 (a)（`NOTICE` §8 与随包副本） | 否 |
| H-24 | `NOTICE` 是否保留面向维护者的历史说明（“本次修订”6 条，以及 §1 对 1.0.0 构建“改名前的包名”的一句记录） | (a) 保留；(b) 删除，只描述现状 | 暂按 (a) | 否 |
| H-25 | Docker 构建入口下本地签名的 release 包怎么打通 | (a) 给 `docker-build.sh` 增加可选的只读挂载，把仓库外的 keystore 目录带进容器；(b) Docker 只构建未签名 APK，维护者再用 `apksigner sign` 手工签名；(c) 在装有 JDK 与 Android SDK 的宿主机直接跑 `./gradlew`（违反“构建统一走 Docker”，不建议） | 未处理：README、CONTRIBUTING、`docs/releasing.md` §5.3 第 6 条如实写成“现在做不出本地签名的 release 包” | 沿用 H-04（没有正式签名包就不能分发） |
| H-26 | 登录被拒绝（授权过宽）的说明要不要换成留得住的显示方式 | (a) 沿用现有 Snackbar（按 Short 时长显示、没有按钮，消失后设置页没有残留提示）；(b) 在 OneDrive 卡片内常驻显示失败原因；(c) 给这条提示加长显示时间或加按钮 | 暂按 (a)，只由数据层返回完整说明（`OneDriveAuthManager.kt` 的 `SCOPE_TOO_BROAD_MESSAGE`），界面通道没有改 | 否 |
| H-27 | “检测到写权限范围”的界面分支是否删除 | (a) 保留 `SettingsScreen.kt:1269-1296` 的徽章分支与 `:2212-2213` 安全概览里的取值；(b) 删除这两处 | 暂按 (a)，代码没有改。2026-12-05 之后没有任何提交路径会写入该状态，这两处在新版本里不会再出现。另：按设置页的宽度模型，中文在 360dp 手机上这个徽章也会独占一行（按字形宽度估算，未在设备上看过） | 否 |
| H-28 | 仪器测试的编译门，以及只被仪器测试引用的字符串资源 | (a) Docker 门控里加 `:app:assembleDebugAndroidTest`；把 `OnboardingSmokeTest.kt:102` 的断言改为 `FirstRunGuideCopy.ONEDRIVE_ACTION_CONNECT`，并删除 `guide_step3_action`；(b) 维持现状 | 已按 (a) 完成（2026-12-05）：`docker-build.sh` 无参数时默认执行 `testDebugUnitTest`、`assembleDebug`、`:app:assembleDebugAndroidTest`；`OnboardingSmokeTest` 改读 `FirstRunGuideCopy.ONEDRIVE_ACTION_CONNECT`（`ui/sidebar/UiCopy.kt` 以资源 id 提供），`guide_step3_action` 已随 H-21 删除。新增 `DockerBuildEntryContractTest` 锁定默认任务。修复包报告 `bash docker-build.sh :app:assembleDebugAndroidTest` 与无参数入口均 BUILD SUCCESSFUL；仪器测试只编译，未在设备执行 | 否 |
| H-29 | `1.0.1` 相对从未发布的 `1.0.0` 快照含 `applicationId` 变更与功能新增，按 `docs/releasing.md` §2.2 的规则不是 PATCH，版本号要不要调整 | (a) 保持 `1.0.1` / versionCode 2；(b) 改为 `1.1.0` 或 `2.0.0` 并递增 versionCode | 暂按 (a)，文档照现状描述 | 打 tag 前必须定（归 H-14） |
| H-30 | 发布与测试文档里已去掉的源码行号是否补回 | (a) 保持现状：只引用文件、符号与字符串；(b) 源码冻结后补回精确行号 | 暂按 (a)（约 300 处无法复核的行号已去掉） | 否 |
| H-31 | `dist/` 的 MANIFEST 规则原文已随旧的 `dist/MANIFEST.md` 消失 | (a) 采用 `docs/releasing.md` §4.3 新写的规则（登记文件名、大小、SHA-256、版本、包名、来源提交；哈希不写进版本文档）；(b) 由维护者提供旧规则原文替换；(c) 删掉这条规则 | 暂按 (a) | 否 |
| H-32 | 四份 2026-12-03 的历史记录（candidate-freeze、signature-record、packaging-check、reproducibility）怎么保留 | (a) 保留正文，删除哈希与大小清单，数值分析标注“一次性测量、无法复核”；(b) 数值分析整段删除；(c) 移到 `docs/release/archive/` | 暂按 (a)。文中的提交号只存在于本地分支 `archive/pre-public`，保留并已注明 | 否 |
| H-33 | `CHANGELOG.md` 是否回填 1.0.0 之后已在代码里、但从未记录的功能，以及是否加 `[1.0.1]` 小节 | (a) 回填，且不加 `[1.0.1]` 小节，发布时再拆出（Keep a Changelog 1.1.0 的做法，与 `CONTRIBUTING.md` 一致）；(b) 不回填；(c) 加 `[1.0.1] - 未发布` 小节 | 暂按 (a)；核对时又补记了隐私政策修订、OneDrive 超范围令牌被拒、备份对话框提示等条目 | 否 |
| H-34 | 超范围判定用严格白名单，还是对身份类 scope 放行 | (a) 严格白名单：只接受 `Files.Read`、`User.Read`、`offline_access` 三项（当前实现，`OneDriveAuthManager.kt` 的 `REQUESTED_READ_ONLY_SCOPES`）；如果真实账号对正常授权也回传别的项（例如 `openid`、`profile`、`email`），用户会被拒登并看到撤销指引；(b) 白名单之外再放行一组明确列出的身份类 scope：不容易误拒，但要先用真实账号确认服务端回传什么；(c) 改回黑名单，只拦 `Files.ReadWrite*`、`Sites.*`、`*.All` 等：不会误拒，但没列举到的更广权限会漏过去 | 暂按 (a)；`PRIVACY.md` §4.2 按 (a) 写。真实账号下服务端回传什么没有验证 | 否；但 (a) 若误拒，OneDrive 登录会对真实用户失败，公开分发前应确认 |
| H-35 | 旧版本留在本机、当时被记为“检测到写权限范围”的 OneDrive 会话怎么处理 | (a) 管理器创建时直接清除，取令牌时再兜底一次：升级后用户会发现自己已退出 OneDrive，需要重新登录（当前实现）；(b) 只在第一次取令牌时拒绝并清除：升级后到第一次下载之前，设置页仍显示旧徽章；(c) 只拒绝使用、不清除 | 暂按 (a)；`PRIVACY.md` §4.2 写的“在应用启动后、被使用或刷新之前被清除”与此一致 | 否 |
| H-36 | OneDrive 只读拦截的范围 | (a) 经过 OneDrive 客户端的全部请求只放行 `GET`、不区分主机（当前实现，预签名下载与跨源跳转都是 `GET`，不受影响）；(b) 只拦 `graph.microsoft.com` 主机：其他域名上的非 `GET` 不拦 | 暂按 (a)；`PRIVACY.md` §6.3 与 §12、`docs/architecture.md` §6 已写入 | 否 |
| H-37 | 已归档的 `docs/release/archive/fdroid-metadata.yml` 正文仍有过期陈述（`CurrentVersion: 1.0.0`、`CurrentVersionCode: 1`、无 git remote、无 CI 记录） | (a) 正文冻结、只保留顶部的归档说明（当前做法，正文与 HEAD 逐字节一致）；(b) 重写正文使其与现状一致；(c) 删除 | 暂按 (a)；将来启用 F-Droid 时再同步 | 否 |
| H-38 | `docs/decisions.md` 正文里与现状相反的陈述（P01 快照）怎么处理 | (a) 加带日期的更新注，不回写快照正文（当前做法）；(b) 逐句改成现状 | 暂按 (a)：顶部有 2026-12-04、2026-12-05 更新注，D-06、D-07、D-10、H-02、H-03、H-06 有行内更新注 | 否 |
| H-39 | 隐私政策（`PRIVACY.md` 与随包副本 `app/src/main/assets/privacy_policy.txt`）和 `NOTICE`（含随包副本 `app/src/main/assets/licenses/NOTICE`）是否提供英文版，以及以哪种文本为准 | (a) 只保留中文：两份文本都不翻译，中文版为唯一有效文本；英文界面里的 **Privacy policy** 与 **View open-source licenses** 入口仍打开中文原文；(b) 提供英文译本，并明确冲突时以中文版为准（英文仅供参考）；(c) 提供英文译本并以英文版为准：需要维护者确认法律与许可责任，并保证两份文本同步维护 | 暂按 (a)。这次没有新增英文法律/许可文本，也没有改 `PRIVACY.md`、`app/src/main/assets/privacy_policy.txt`、`NOTICE` 或 `app/src/main/assets/licenses/NOTICE`；界面语言只覆盖 `values/` 与 `values-en/` 的界面文案。README 已注明这两类文本目前只有中文 | 否（本轮不阻断 GitHub Releases 草稿）；公开面向英文用户分发前，与 H-03 一并由维护者确认 |
| H-40 | 是否提供应用内语言切换，或在 Android 13 及以上的系统设置里列出应用支持的语言 | (a) 维持现状：只跟随系统语言，没有应用内切换；清单不声明 `android:localeConfig`，构建也不启用 `generateLocaleConfig`，所以 Android 13+ 的系统「应用语言」入口不会列出本应用；(b) 只接系统入口：声明 `android:localeConfig`（或启用构建的 `generateLocaleConfig`），让 Android 13+ 的系统设置列出中文/英文，应用内不加开关；(c) 应用内切换：增加语言选择，需要应用级 locale 覆盖（平台 per-app language API 或 AndroidX 对应 API），并决定是否还跟随系统语言 | 暂按 (a)，没有改清单，也没有加界面开关；`values/` 是中文默认，`values-en/` 是英文，其他系统语言回退到中文。是否加 (b)/(c) 由仓库主人决定 | 否 |
| H-41 | 超大笔记的两条提示内嵌在 `NoteEntity.htmlContent` 里，英文界面下仍显示中文 | (a) 本轮保持：两条提示继续存中文，标记 `// deferred-ui-text: H-41 …`，英文界面下显示中文；(b) 存语言中立的标记，在渲染层本地化（会改 `htmlContent` 的存储格式与截断字节预算，需要考虑已有数据的回填或兼容）；(c) 独立的 notice 字段（需要 Room 迁移） | 暂按 (a)。提示保持中文、标记 `// deferred-ui-text: H-41 用户可见；存进 NoteEntity.htmlContent，本轮不改存储格式，英文界面暂显示中文`；`htmlContent` 的存储格式、截断字节预算和渲染方式都不改 | 否，属于已知限制 |
| H-42 | 全量重拉中断后改点普通同步，未完成的重拉怎么处理 | (a) 普通同步照常按增量运行、不会卡住，但错误条保留：点「重试」从头续跑，点「放弃」才清除；(b) 保持原状：普通同步成功后清掉错误条，未完成的重拉不再提醒；(c) 只要重拉没做完，之后的每次同步都先续跑全量重拉 | 已选定并实现（2026-12-06 仓库主人逐项答复）：(a)。未完成期间任何一次同步失败都按「重新拉取尚未完成，重试会从头开始」报告，两处「重试」都续跑全量；普通同步成功后，错误条换成不带原因和计数的一句。「放弃重拉」只在列表的错误条上，侧栏页脚与设置页仍只有「重试」，侧栏的状态标题仍是「上次同步未完成」。只有 JVM 单元测试，未在真机验证（`docs/release/device-ui-checklist.md` UI-52） | 否 |
| H-43 | 没有 Zotero MD5 的附件，本地文件夹的副本不能替换缓存中的 OneDrive 副本；这层保护要不要跨缓存淘汰持久 | (a) 保持现状：副本仍被缓存时受保护，被淘汰后本地文件重新被采用；有 MD5 的附件始终按 MD5 校验；(b) 新增数据表字段记住“以 OneDrive 副本为准”，并加“重新信任本地文件夹”的入口 | 已选定（2026-12-06 仓库主人逐项答复）：(a)，不改表结构 | 否 |
| H-44 | 展开屏、200% 字体、英文界面且有双语 PDF 时阅读器顶栏放不下：先去掉开关文字，还是把双语胶囊移到第二行 | (a) 先去掉开关文字（图标保留朗读描述），顶栏保持一行；(b) 保留带字开关，胶囊移到第二行，顶栏变两行并调整下载进度浮层；(c) 等真机看过再定 | 已选定（2026-12-06 仓库主人逐项答复）：(a)。只影响英文界面加超大字体，中文布局不变；两种做法都没有在设备上看过 | 否 |
| H-45 | 「清除全部数据」有步骤失败时，下次启动要不要自动重试 | (a) 不自动重试：当场报出未完成的步骤，由用户再点一次；只有进程被结束而中断的清除才在下次启动补做；(b) 失败的清除也在下次启动自动做完 | 已选定（2026-12-06 仓库主人逐项答复）：(a)。下次启动时用户可能已经重新登录并同步，自动重试会在不知情的情况下清掉这些数据 | 否 |
| H-46 | 更换列表排序方式时，列表要不要回到顶部 | (a) 回到顶部，与换筛选、标签、搜索词一致；(b) 停在原位置 | 已选定并实现（2026-12-06 仓库主人逐项答复）：(a)，排序方式计入列表的 key（`ListQueryKey.sort`）；笔记列表不跟随排序，key 里不带排序。只有 JVM 单元测试，未在真机验证（`docs/release/device-ui-checklist.md` UI-54 ③） | 否 |
| H-47 | `release.yml` 的许可核对排在产物上传之后，检查失败时未签名的 APK 已经上传 | (a) 挪到上传之前，测试报告与 lint 报告改为失败时也上传；(b) 保持现状，并在文档里写明该产物不可分发 | 已选定并实现（2026-12-06 仓库主人逐项答复）：(a)。许可检查挪到产物上传之前（`.github/workflows/release.yml:174-189` 先检查，`:191-199` 通过后才上传）；两份报告原本就带 `if: always()`，保持不变。顺序由 `ReleaseWorkflowOrderContractTest` 读流程文件钉住，流程文件在本地按 YAML 解析核对过步骤次序。`release.yml` 仍没有 GitHub Actions 运行记录，调整后的流程未经运行验证 | 否 |
| H-48 | 应用内更新做到哪一步 | (a) 只检查更新：设置页一个按钮，点下去只读访问 GitHub 的最新正式发布，有新版本时打开发布页，由浏览器下载、系统安装；(b) 在 (a) 之上加应用内下载、校验与调起系统安装器，需要「安装未知应用」权限；(c) 首发之后再做 | 已选定并实现（2026-12-07 仓库主人答复“现在只做‘检查更新’”；触发方式那一问没有作答，按推荐的“只在点按钮时检查”实现）：(a)。每次检查是 `api.github.com` 上的一次匿名 `GET`，不跟随重定向、不带凭据（`data/updates/GitHubReleasesApi.kt:53-107`、`AppUpdateChecker.kt:78-111`）；没有自动、后台或启动时的检查，不在应用内下载或安装，不新增权限。隐私政策补了 GitHub 端点与 6.6 节（文档版本沿用 1.0.2，H-19）。只有 JVM 单元测试（含读源码的契约测试），卡片没有在真机上看过（`docs/release/device-ui-checklist.md` UI-60）；仓库公开且有无预发布的正式 Release 之前，检查结果只能是“还没有正式发布” | 否 |

---

## 4. 阶段依赖与可以并行的部分

### 4.1 串行主线

```text
P01 核对与裁决
  → P02 独立仓库、合规材料与构建底座
  → P03 附件匹配与全量重试
  → P04 清除全部数据与授权会话
  → P05 首屏三路径、设置入口与发布说明
  → P06 Android 真库、阅读性能与工具链
  → P07 冻结候选、同签名升级与真机验收
  → P08 发布、制品交付与维护交接
```

必须串行的原因：

1. **P01 → P02**：P02 需要 P01 的纳入清单、临时决定和 P0 归属；独立仓库/构建底座是后续所有补丁的整合基线。
2. **P02 → P03**：P03 必须在 P02 的 Wrapper/Docker/JVM/lint 基线上改，否则测试结果无法对应发布链。
3. **P03 → P04**：P04 要收拢 `MainViewModel.kt` 的清除生命周期；P03 的附件/同步改动先合入，避免同一文件双写。
4. **P04 → P05**：P05 的隐私入口、设置项和首启导航要基于 P04 的会话/清除语义；否则文案承诺与行为不一致。
5. **P05 → P06**：P06 的 UI 冒烟/设备测试要基于 P05 的三路径；P06 可以提前做只读工具链分析，但源码合并要在 P05 之后。
6. **P06 → P07**：P07 只冻结 P06 整合后的提交；任何 P07 设备失败都回 P06/P03/P04/P05 所有者修，再生成新候选。
7. **P07 → P08**：P08 只使用 P07 已验收的制品和签发记录；没有 P07 放行不得写发布说明为“已验收”。

### 4.2 阶段 Gate 与并行

| 阶段 | 入口条件 | 主要产出 | 出口 Gate | 可并行部分 |
|---|---|---|---|---|
| P01 | 当前目录、旧报告、既有产物 | 七份调查 + 本文 | 每个 P0 有所有者/验证方式；临时决定和 H 项记录；无 blocked | 七份调查全部并行；P01 裁决在七份之后 |
| P02 | P01 纳入清单/决定 | 本地独立仓库、`.gitignore`、LICENSE/PRIVACY 草稿、Wrapper、版本/签名配置、NOTICE、CI 最小集 | `testDebugUnitTest + lintRelease + assembleRelease`；跟踪 schema/Wrapper；无构建产物入库；临时签名演练 | A 批仓库/许可/隐私/Wrapper/版本文档可并行（文件所有权分离）；B 批依赖/CI 依赖 A 的骨架；C 复核、D 门控串行 |
| P03 | P02 整合基线 | Graph/SAF 匹配修复、同步重试修复、负例测试 | 四个定向测试类通过；错件负例/全量补回有证据 | Graph、SAF/本地缓存、同步重试三条代码流可并行；测试作者独立；复核/门控在合并后 |
| P04 | P03 已合并 | 清除生命周期、OAuth 回调、凭据容器、下载终止、清除测试 | 四个定向测试类通过；清除后无写回；降级删除有测试 | A 盘点后，B 的 MainViewModel/App/Preferences/Auth/FileManager 各一所有者并行；测试并行；复核/门控串行 |
| P05 | P04 会话语义 + 名称/政策临时决定 | 三路径首屏、设置隐私入口、README/PRIVACY 校订 | `UiCopyTest`/`OneDriveSignInUiLogicTest`/`assembleDebug`；Debug 预览三路径 | A 命名/Client ID/测试剧本；B 首屏/导航/设置/README 在 A 的决定下并行；C/D 串行 |
| P06 | P05 UI 合并、P0 行为稳定 | 工具链升级、Android 迁移/Compose/密存测试、PDF 性能、退避、诊断 | JVM + `assembleDebugAndroidTest` + `lintRelease`；设备测试有通过数；依赖清单 | A 工具链/PDF/退避/辅助阅读可并行（不同文件）；B 测试集/迁移/冒烟/密存/回归可并行；设备矩阵按设备并行；C/D 串行 |
| P07 | P06 整合提交 + 正式签名/身份决定 | 冻结候选、正式签名、同签名升级、设备矩阵、渠道预检 | `apksigner/aapt/apkanalyzer/zipalign`；adb 升级；16 KB release 包；候选独立核验 | A 冻结/设备准备；B 签名/复构；C 升级/新号/版式/兼容/渠道可按设备并行；D 串行 |
| P08 | P07 已接受 + 维护者发布授权 | release notes、制品归档、维护移交、检查清单 | 六项检查全过；远端记录/资产核对（仅授权后） | A 文档/归档/移交/看板可并行；B 安装指南/检查清单并行；C 发布事务与 D 交付确认串行且需授权 |

### 4.3 外部条件对阶段的影响

| 外部条件 | 影响阶段 | 未满足时允许做 | 未满足时不得做 |
|---|---|---|---|
| LICENSE/名称/商标 | P02/P05/P08 | 本地构建、草稿、内部演练 | 公开分发、对外宣称已授权 |
| 正式 keystore | P07/P08 | 未签名/演练签名构建、签名路径演练 | 产出可分发的正式签名包、同签名升级验收 |
| 公共 OneDrive Client ID/Entra | P05/P07 | 自填 Client ID 路径、内部测试 | 宣称开箱即用、Play 审核可测试性 |
| 隐私政策公网 URL | Play/P08 | 应用内本地文本、GitHub 本地 release kit | 提交 Play、声称满足商店隐私要求 |
| 真机/模拟器/测试账号 | P06/P07 | JVM/静态检查、未覆盖标记 | 宣称设备已验证/稳定 |
| 发布授权 | P08 | 本地 release notes、归档、检查清单 | push、tag、GitHub Release、商店提交 |
| 构建资源/网络 | P02/P03 | 读代码、写文档 | 声称构建/测试通过 |
| 法律意见 | 公开 release | 内部准备 | 对外发布/商店提交 |

### 4.4 关键路径与返修

- **关键路径**：P02 构建底座 → P03 附件/重试 → P04 清除/会话 → P05 首屏/入口 → P06 设备/工具链 → P07 签名/升级 → P08 放行。P01 的调查并行，不构成长路径。
- **返修预算**（设计文档）：P01 最多 1 轮；P02/P03/P04/P06/P07 最多 2 轮；P05/P08 最多 1 轮。预算耗尽仍失败，记录具体命令/证据并交维护者，不得用“跳过/忽略”换绿。
- **P07 设备失败**：按来源回 P03 附件/同步、P04 生命周期、P05 入口、P06 阅读/工具链；补丁生成新候选后重跑受影响用例和最终 Gate；未受影响设备证据由候选独立核验员注明适用依据。
- **P08 检查失败**：内容/签名错误回 P07；已公开版本需要纠正时，递增 `versionCode`，记录原版本状态；本轮没有公开版本，不存在线上纠正。

---

## 5. 本轮边界：不 push、不发布、不提交商店

### 5.1 允许的动作

- 只读调查、代码阅读、命令验证；写本文档 `docs/decisions.md`。
- P02 在项目目录内执行本地 `git init`、`git add`、`git commit`（仅本地；提交前必须先有 `.gitignore`）；不添加公开远端、不 push。
- 本地 Docker/Gradle 构建、JVM 测试、`lintRelease`、`assembleRelease`（未签名）、临时演练证书签名；产物只放本地 gitignored 目录。
- 准备本地 release kit：release notes 草稿、资产清单、SHA-256、测试/lint 摘要、已知限制、安装/升级说明、许可证/隐私草稿。
- P08 准备归档、维护移交、检查清单和待执行发布步骤；**不执行**发布事务。

### 5.2 禁止的动作

- **Git**：`git push`、force push、tag push；添加公开远端；创建远端仓库；创建远端 tag。**本轮正式仓库不创建 tag；本地 tag 仅限临时演练副本，且不得推送。**
- **GitHub Releases**：`gh release create`、发布 draft/prerelease、上传资产到远端；本轮只能准备本地 release notes/资产清单。远端 draft 需要公开仓库、push 和 tag，属于授权后动作。
- **商店**：提交 F-Droid MR、Play Console 上传/AAB/Data safety、注册商店账号、填写商品页；本轮不提交、不注册、不审核。
- **公网服务**：部署隐私政策 URL、注册公共 OneDrive Client ID/Entra 应用、创建公开下载页。
- **签名与密钥**：使用维护者正式 keystore；把 keystore/口令/token 写入仓库或日志；把演练证书当正式证书；分发演练签名包。
- **制品**：提交 `app/build`、`.gradle`、`.kotlin`、`.zcode`、`local.properties`、`dist`、APK/AAB、keystore；把 19.9 MB debug APK 纳入首个提交。
- **测试与安全约束**：删除测试、删除 `@Ignore`、削弱只读/主机钉扎/备份排除/加密存储约束；为了让 Gate 变绿而跳过失败用例。
- **证据**：把既有 220 项报告当本轮通过；把 debug APK 当正式包；把“机制存在”写成“已修/稳定”；把未执行的真机项写成已验证。
- **发布动作**：即使 P08 六项检查全过，没有维护者逐项授权也不得 push/tag/release/store。

### 5.3 “按 GitHub Releases 草稿准备”的正确含义

本轮的系统默认是“首发渠道按 GitHub Releases 草稿准备，不推送不发布”。在“不 push、无公开仓库、无 tag”的约束下，**本轮不能创建远端 GitHub draft release**；能做的只有：

1. 本地 `release-notes.md` 草稿（安装、升级、三路径、已知限制、反馈方式）。
2. 本地制品清单和 SHA-256（未签名或演练签名，明确标注“内部演练，不可分发”）。
3. 本地测试/lint/静态检查摘要与未覆盖项。
4. 待执行的 GitHub 步骤清单：公开仓库 → 推送（授权后）→ tag（授权后）→ draft release → 上传资产 → 校验 → 发布（授权后）。

维护者授权后，P08 发布事务员才可按上述步骤创建 draft；**draft 本身也不等于发布**，仍需维护者确认后才可 publish。

### 5.4 本地 release kit 应包含

| 内容 | 要求 |
|---|---|
| 源码标识 | 本地 commit hash、分支、构建时间；若还没有独立仓库，记录父仓库状态和未跟踪清单 |
| 构建记录 | Docker 镜像/命令、Gradle/AGP/JDK/SDK/Build Tools 版本、任务与退出码 |
| 制品 | 未签名 release APK 或临时演练签名 APK；文件名/大小/SHA-256；明确标注“不可分发” |
| 签名记录 | 若用演练证书，记录 `apksigner verify --print-certs` 的证书主题/指纹，并标注“仅演练” |
| 测试/lint | JVM 报告路径与计数、`lintRelease` 结果、定向测试类；注明是否本轮首跑 |
| 合规草稿 | LICENSE/PRIVACY/NOTICE 草稿、第三方清单、非官方声明草稿 |
| 用户说明 | 安装/升级、debug→正式必须卸载、`allowBackup=false` 数据影响、已知限制 |
| 未覆盖项 | 设备、真实账号、渠道审核、正式签名、公共 Client ID、隐私 URL |
| 发布步骤 | 待授权动作清单；不包含已执行的 push/tag/release |

### 5.5 停止条件与升级

遇到以下任一情况，对应阶段必须停下并输出 `needs_human`，不得自行绕过：

- H-01～H-15 中影响当前阶段的条目未确认（许可证/名称/隐私/keystore/applicationId/Client ID/发布授权等）。
- 构建或测试失败，返修预算耗尽；或失败原因指向环境（内存、网络、Docker）而无法在本轮解决。
- 发现真实密钥/令牌/keystore 进入工作区或提交；立即停止、移除、轮换，并报告。
- 测试必须靠删除/跳过/削弱安全约束才能变绿；拒绝执行，记录失败。
- 需要真机/真实账号/商店后台才能继续；标记未覆盖，不用推测代替。
- 维护者选择改名/改包名/换渠道，导致已完成的 Gate 失效；回对应阶段重跑。

### 5.6 安全与证据纪律

- 不删除 `zoterood-android-debug-home` Docker 卷；它保存现有 debug 签名私钥，删除会让现有 debug 用户无法增量更新。不要运行 `docker volume prune`。
- 不把 `local.properties`、`*.jks`、`*.keystore`、`keystore.properties`、`.env*`、`google-services.json` 纳入提交；本轮已扫描，当前无这类文件。
- 不把 Zotero API Key、OneDrive token、Client ID 口令、PKCE verifier、state 写入日志/文档/测试夹具；测试只用合成值。
- 不把 `app/build`、`.gradle`、`.kotlin`、`.zcode` 纳入提交；`.zcode` 目前靠嵌套 `.gitignore` 的 `*` 忽略，不能依赖这层忽略，根 `.gitignore` 要显式排除。
- 所有“已验证”必须能给出命令、退出码、报告路径或设备记录；否则写“未运行/未覆盖”。P01 对本文的代码结论均来自只读阅读/命令；Docker/Gradle/设备项均未运行。

---

## 6. 证据索引

### 6.1 本轮实际执行的只读检查

| 检查 | 命令/方式 | 结果 |
|---|---|---|
| Git 归属 | `git rev-parse --show-toplevel`；`git ls-files -- .`；`git status --porcelain -- .` | 父仓库 `/path/to/workplace`；0 tracked；`?? software/zotero/ZoteroOneDriveAndroid/` |
| 未跟踪规模 | `git status --porcelain -uall` + Python 聚合 | 3202；app/build 3101、.gradle 14、可纳入 87（app/src 76 + schemas 3 + 配置 8） |
| 缺失文件 | `test -e` / `ls` | 无 `.gitignore`、LICENSE、NOTICE、gradlew、gradlew.bat、wrapper、.github、CHANGELOG、PRIVACY |
| 构建配置 | `grep -nE 'namespace|applicationId|compileSdk|minSdk|targetSdk|versionCode|versionName|signingConfig' app/build.gradle.kts` | 12-20 行；无 signingConfig |
| 测试报告 | Python 解析 22 个 `TEST-*.xml`；`grep -rn '@Test'` | 220 tests/0 failures/0 errors/0 skipped；22 文件/220 @Test；未复跑 Gradle |
| schema | `find app/schemas -type f` | 1/2/3.json 三份 |
| 产物 | `find app/build/outputs -type f` | 仅 debug APK、output-metadata、manifest-merger 报告 |
| 合并清单 | `grep -n debuggable` | `android:debuggable="true"` |
| 16 KB | Python zipfile/ELF 解析 debug APK | arm64-v8a/x86_64 `p_align=0x4000`；release 未构建 |
| 隐私文本 | `grep -rniE '隐私政策|privacy policy|非官方|unofficial|not affiliated' README.md app/src/main` | 无命中（exit 1） |
| APK 法律文本 | `unzip -l app-debug.apk \| grep -iE 'license|notice|AL2|LGPL'` | 仅 OkHttp PSL NOTICE；assets 0 |
| 附件错配 | 读 `OneDriveGraphClient.kt:739-757`、`OneDriveFileManager.kt:649-653`、`OneDriveGraphClientTest.kt:185/205/213/217` | 同扩展名最大/任意最大；测试把错名当成功 |
| 清除缺口 | 读 `MainViewModel.kt:1465-1506`、`:280`、`ZoteroOdApp.kt:273`、`AppPreferences.kt:262-270`、`OneDriveFileManager.kt:338`、`ZoteroSyncRepository.kt:797` | 未取消打开/下载/应用级回调；降级 clearAll 返回 |
| 全量重试 | 读 `MainViewModel.kt:1385`、`MainScreen.kt:189/244`、`ItemListPane.kt:191`、`README.md:159` | 三个入口 `forceFullSync=false`；README 有绕行说明 |
| 首启 | 读 `FirstRunGuideCard.kt:129/170/235`、`strings.xml:9-18`、`README.md:129-135` | 三步 Key→同步→OneDrive；无本地 SAF 路径 |
| 工具链 | 读 `docker-build.sh`、`docker/Dockerfile:1-7`、`build.gradle.kts:2-6`、`settings.gradle.kts` | Gradle 8.11.1/AGP 8.7.3/Kotlin 2.1.0/JDK17/API35/BT35；无 Wrapper |
| 文档不一致 | `grep -n '219\|220\|四项'` 两份 md | 旧报告 219；设计文档 220；四项未列清单 |

### 6.2 未运行/未取证的事项

- 未运行 `testDebugUnitTest`、`lintRelease`、`assembleRelease`、`assembleDebugAndroidTest`、任何 Docker 命令。
- 未生成 Wrapper、未生成正式/演练 keystore、未执行 `apksigner`/`aapt`/`apkanalyzer`/`zipalign`。
- 未安装/卸载 APK，未执行 `adb install -r`，未验证 debug→正式签名冲突的真实报错。
- 未在设备上验证迁移、TalkBack、200% 字体、IME、三键、横屏、折叠/平板、API 26/35/36、16 KB 运行。
- 未访问 Play Console/F-Droid/Entra，未创建远端仓库/tag/release，未部署隐私 URL。
- 未复跑 220 项；未验证设计文档“四项已修复”的具体名称/证据。

---

## 7. 维护者签收清单（汇总）

以下复选框全部为待确认；未签收前，P07/P08 不得放行发布动作。

- [ ] H-01 LICENSE 最终文本/版权/授权范围/NOTICE/第三方归属/无 AGPL 混入
- [ ] H-02 Zotero/Microsoft 名称许可或改名；非官方声明文案（2026-12-05：公开发布前决定是否改名，见 §3.4；2026-12-06：仓库主人决定不改名、不申请许可，这一项按 D-02 的口径没有签收）
- [ ] H-03 隐私政策最终文本、联系人、撤销链接、应用内入口、是否公网 URL
- [ ] H-04 正式 release keystore/alias/口令/有效期/保管人/备份；v3/Play App Signing
- [ ] H-05 applicationId、Debug/正式共存、OAuth 回调归属、改名迁移
- [ ] H-06 debug 用户迁移方案（卸载重装/导出导入）与公告
- [ ] H-07 公共 OneDrive Client ID/Entra 注册，或确认长期自填
- [ ] H-08 首发渠道、GitHub 仓库、tag/versionCode/CHANGELOG、发布授权
- [ ] H-09 真机/模拟器与测试账号矩阵
- [ ] H-10 Zotero/Microsoft/PSL/Android 开发者验证等法律条款
- [ ] H-11 `zoterood-android-debug-home` 卷保留/交接
- [ ] H-12 清除语义（崩溃日志/分组键）、撤销端点、README 披露
- [ ] H-13 Docker 内存/网络/冷缓存构建条件
- [ ] H-14 首发 tag、versionCode 递增、CHANGELOG 责任人、支持版本政策
- [ ] H-15 Play/F-Droid 延期条件（API 36、AAB、隐私 URL、12 测试者、3 个月活跃等）
- [ ] H-16 是否采用行为准则（Contributor Covenant 2.1 / 不采用；2026-12-05 登记，不阻断发布）
- [ ] H-17～H-47 各轮核对时登记的待定事项（§3.4.1）；其中 H-29（版本号）在打 tag 前必须定，H-25 随 H-04 签收；H-42～H-47 与 H-19 的版本号已于 2026-12-06 由仓库主人选定，不必再签收

---

## 8. 变更记录

| 日期 | 阶段 | 变更 | 作者 |
|---|---|---|---|
| 2026-12-03 | P01 | 初始裁决：七份调查整合、P0 归属/验证、临时默认、阶段依赖、发布边界 | P01 范围裁决员 |
| 2026-12-05 | 文档 | 新增 §3.4：登记 H-16（是否采用行为准则）与 H-02 的改名补充；顶部加入 2026-12-05 更新注（测试规模、`androidTest`、CI 记录、配置备份、F-Droid 归档）；§1.3 与 D-07 注明 `androidTest` 现状；§7 增补 H-16。F-Droid 元数据模板由 `docs/release/fdroid-metadata.yml` 移到 `docs/release/archive/fdroid-metadata.yml`。影响的 H 项：H-02、H-06（仅注明现状）、H-16 | 社区文档整理员 |
| 2026-12-05 | 文档 | 一致性核对：D-06、D-10、H-03、H-06 四行加带日期的更新注（快照正文未回写）；新增 §3.4.1，登记 H-17～H-38（隐私政策的网址/联系方式/生效日期/通知权限/入口名称，`release.yml` 许可校验，`NOTICE` 的“商标”措辞与历史说明，Docker 下的本地签名，授权过宽提示的显示方式，死掉的界面分支，仪器测试编译门与字符串资源，版本号语义，源码行号，`dist/` 清单规则，历史记录的处理，CHANGELOG 回填；另有边界加固留下的小节范围判定 H-34、旧会话处理 H-35、只读拦截范围 H-36，以及 F-Droid 模板正文 H-37、本文快照正文 H-38）；§7 增补一行。没有改变发布范围。影响的 H 项：H-03、H-04（经 H-25）、H-06、H-08（经 H-17）、H-14（经 H-29） | 一致性核对员 |
| 2026-12-05 | 文档 | 界面双语：在 §3.4.1 登记 H-39（隐私政策与 `NOTICE` 是否提供英文版及以哪种文本为准）、H-40（应用内语言切换或 Android 13+ 系统语言入口）与 H-41（超大笔记的两条提示内嵌在笔记 HTML 里，英文界面下仍显示中文）；§7 汇总行同步。没有改变法律文本或发布范围 | 文档员 |
| 2026-12-06 | 修复与打磨 | H-21 的 13 条未引用资源已删除并由 `i18n/LegacyStringsCleanupTest` 锁定；H-22 的许可自动核对已落到 `scripts/license-check.sh`、`scripts/tests/license-check-test.sh` 与 `release.yml`；H-28 的仪器测试编译门与 `OnboardingSmokeTest` 资源引用已改。其余 H 项未动；`release.yml` 仍没有运行记录 | 文档员 |
| 2026-12-06 | 收尾 | 仓库主人在问答里逐项选定七项取舍，登记 H-42（全量重拉中断后的处理）、H-43（本地副本的保护范围）、H-44（阅读器顶栏）、H-45（清除失败是否自动重试）、H-46（换排序回顶）、H-47（`release.yml` 许可核对的位置）；H-19 注明文档版本保持 1.0.2；H-22 指向 H-47。H-43、H-44、H-45 与 H-19 的版本号维持现状，H-42、H-46、H-47 需要改代码或流程 | 仓库主人（逐项答复）；文档记录 |
| 2026-12-06 | 实现 | H-42、H-46、H-47 按选定的方案实现：未完成的全量重拉在普通同步后保留错误条，列表错误条加「放弃重拉」；换排序回到顶部；`release.yml` 的许可检查挪到产物上传之前。均有 JVM 单元测试（含新增的 `ReleaseWorkflowOrderContractTest`），没有真机验证，`release.yml` 也没有运行记录。H-43、H-44、H-45 只记录，不改代码 | ZCode（实现与文档）；方案由仓库主人选定 |
| 2026-12-06 | 公开准备 | 仓库主人决定：应用名与仓库名不改（H-02 沿用 `Zotero Reader` 与 `Lionelsy/zotero-reader-android`）；仓库历史压缩成一个提交之后由仓库主人本人转公开（H-08）。压缩之前远端 `main` 上的 12 个提交与它们的 `check.yml` 运行记录不再在仓库里，各文档中引用这些提交的句子已改写。不改名意味着 D-02 与 H-02 补充里的前提（沿用现名公开需要商标持有方的书面许可）仍然成立；仓库主人同日决定不申请（见下一行） | 仓库主人（决定）；ZCode（历史压缩与文档） |
| 2026-12-06 | 公开准备 | 仓库主人两项补充决定：(1) 不申请 Zotero 商标持有方的书面许可，应用名照旧（H-02）；(2) `NOTICE` 首行括号里的仓库名由旧的项目目录名改为 GitHub 仓库名 `Lionelsy/zotero-reader-android`，随包副本同步，`NOTICE` 的修订记录加了第 7 条，§7.2 记下第 (1) 项；渠道预检里的仓库地址一并更正。Gradle 工程名、本地目录名、发布产物文件名、几份文档的标题和已归档的 F-Droid 模板仍用原来的项目名，没有改。各文档里“是否改名仍待决定”的句子已改为已决定；按 D-02 的口径，H-02 记为没有签收 | 仓库主人（决定）；ZCode（文档与 `NOTICE`） |
| 2026-12-07 | 实现 | 登记并实现 H-48（应用内更新只做“检查”）：设置页新增「版本与更新」卡片，点「检查更新」时向 `api.github.com` 发一次匿名 `GET` 读取最新正式发布；不自动检查、不下载、不安装、不新增权限。隐私政策补 GitHub 端点与 6.6 节（文档版本沿用 1.0.2，日期改为 2026-12-07）。均有 JVM 单元测试，卡片未在真机验证 | ZCode（实现与文档）；范围由仓库主人选定 |

> 后续阶段如需修改本文，追加记录并注明影响的 P0/H 项；不要静默改变发布范围。所有“已确认”必须能追溯到维护者的明确答复或签收记录。
