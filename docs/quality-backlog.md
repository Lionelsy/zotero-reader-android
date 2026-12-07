# 体检问题清单

> 本清单由 8 个方向的体检发现合并而成，只依据各方向给出的材料：没有新增问题，也没有改写任何一条的事实内容。各方向的结论都来自静态阅读（它们各自都没有运行 Gradle、测试或设备验证，见下文「各方向阅读范围与未覆盖范围」）；本次汇总没有重跑任何 Gradle 任务、测试或设备验证，只做了只读的路径定位和对本文件结构的核对。

## 基准信息

- 基准提交：2026-12-04 20:27 的改名提交（2026-12-06 仓库历史压缩成一个提交之后，它的 SHA 不再能在仓库里解析）
- 起点门禁（Docker 内的单元测试、lintRelease、assembleRelease）：退出码 0；suites=59 tests=563 failures=0 errors=0 skipped=1（门禁结果由任务材料给出，本次汇总未重跑）
- 路径约定：条目里省略前缀的 Kotlin 路径（如 `ui/MainViewModel.kt`）均相对 `app/src/main/java/io/github/lionelsy/zoteroreader/`；测试文件的路径已写出完整前缀。材料里按类名提到的 `PdfCacheEvictor`、`ReaderRequestCoordinator`、`Contracts.kt` 不是独立文件或不在 `ui/` 下：前两者分别在 `data/onedrive/OneDriveFileManager.kt` 和 `ui/MainViewModel.kt` 里，后者在 `domain/Contracts.kt`（这三处位置是本次汇总用 grep 定位的）。

## 溯源

- 本清单由动态工作流 `dwfrun-2d9805ca-a6d5-4b9b-bde8-7a0dcbb57544` 产出：8 个方向并行体检 → 每条 high / medium 由一名没有参与体检的复核员独立核实 → 合并去重 → 修复 → 独立评审。运行约 2 小时 36 分。
- 清单正文（「统计」起）是修复**之前**的快照：行号与函数名（如 `fetchAndPersistKeyInfo`、`importConfigBackup`、`validateAndSaveApiKey`）都指修复前的基准（2026-12-04 的提交；2026-12-06 历史压缩后，它的 SHA 不再能在仓库里解析），修复后已经变化。处理状态见下一节，正文没有回写。
- 清单正文里的审计与复核全部是静态阅读，没有运行 Gradle、测试或设备验证。下面「处理记录」里的门禁数字来自修复之后实际运行的 Docker 门禁，两者不要混读。

## 处理记录（2026-12-04）

| 条目 | 状态 | 做了什么 |
|---|---|---|
| detail-settings-1（high） | 已修复，未做真机验证 | 换 Zotero 账号（保存属于另一账号的 Key、导入另一账号的配置备份）改为先弹窗、同意后才清除。弹窗与结果提示写明两个账号、会清除的内容，以及已读标记与阅读位置清除后无法恢复。同一账号或本机还没有 Key 时不弹窗、不清除。README、PRIVACY.md 与应用内隐私政策同步。设备验证剧本：`docs/device-matrix.md` REG-12、`docs/release/device-ui-checklist.md` UI-41（都未执行）。 |
| security-1（medium） | 已修复，未做真机验证 | 导入写入备份里的凭据时，经 `OneDriveAuthService.adoptRestoredSession` 在刷新锁内把认证管理器重新绑定到恢复的 Client ID；`refreshAccountStateFromPrefs()` 只刷新账号缓存、不重绑，导入不再使用它。JVM 回归测试在 `OAuthSessionLifecycleTest.kt`。 |
| detail-settings-3（medium） | 已修复，未做真机验证（2026-12-05 补全，见下方「处理记录（2026-12-05，修复与打磨）」） | 换账号与跨账号导入清库之前，重置选中项、阅读器会话、离线缓存任务与同步重试标记（`resetSelectionAndReaderSession()`）。当时未修的「选中的文献被同步删除、移入回收站，或详情查询失败时，右栏仍停在『正在加载所选文献…』」已在该记录里修复：`DetailLookup`/`detailPlaceholder` 区分加载、就绪、已不在文库与读取失败，终态由 `DetailUnavailablePane` 显示（`ui/MainViewModel.kt` 的 `DetailLookup` 区段、`ui/detail/ItemDetailPane.kt` 的面板选择与 `DetailUnavailablePane`）。 |
| 其余已确认的 medium | 未处理 | 留给「修复与打磨」：sync-1、onedrive-1、onedrive-2、onedrive-3、lifecycle-1、lifecycle-2、shell-1、detail-settings-2、tests-docs-1、tests-docs-2。其中 tests-docs-1（隐私政策的权限与前台服务表述）和 tests-docs-2（发布文档的过期状态）计划在「合规与边界」里处理。（2026-12-05：tests-docs-1、tests-docs-2 已处理，见下一节。） |

### 修复之后按独立评审意见补上的

- 保存 Key 失败不再让界面停在「正在切换账号…」：`saveVerifiedApiKey` 把失败作为结果返回，并区分「什么都没改动」与「本地文库已清除、Key 没有保存」两种情况如实提示。
- 「同意」绑定到用户看到的那一对账号：Key 保存与备份导入都记下确认时配置的账号，应用时如果配置的账号已经不是它，就拒绝而不是照做。待确认的 Key 弹窗期间，导入不会开始。
- 被取消的保存或导入不会在清库之后再把凭据写回去（清库事务之后、写偏好之前检查取消）。这收紧了「清除全部数据」5 秒 join 超时之后的那次写入，但没有逐个核对其他写入者。
- 解密后的备份计划与载荷的 `toString()` 不再输出 Key、刷新令牌和账号邮箱。

### 评审遗留项（未复核，严重度为 low）

严重度是修复者的判断，没有经过独立复核；都只在代码阅读层面确认，没有在设备上复现。

1. **`adoptRestoredSession` 的窄窗口**：`restore()` 写入备份里的 Client ID 与刷新令牌时只持刷新锁、不持 PKCE 锁。如果恰好有在途登录或回调 Intent，`hasActiveOAuthSession()`、`classifyPendingOAuthCallbackUrl()`、`cancelPendingOAuthSession()` 只持 PKCE 锁就调用 `syncClientBindingLocked()`，可能按「Client ID 已变更」清掉刚恢复的登录，而导入仍报成功。导入要求没有在途登录，实际很难命中。
2. **导入进行中仍可保存 Key；「正在切换账号…」期间同步、清空缓存、清除全部数据仍可点**：设置页的 `busy` 只反映同步与清除，导入的「应用」步骤与 Key 切换都没有计入。两个操作同时改写配置时以后完成者为准，状态可能令人困惑；同意本身不会被滥用（见上面的绑定）。
3. **Key 与账号字段分四次写入两个存储**：`persistKeyInfo` 先写 Key（加密存储），再写 userId、用户名、只读标记（普通存储），中途失败可能留下「新 Key + 旧 userId」。生产环境里加密存储写入失败会降级为仅内存而不抛异常，普通存储用 `apply()`，所以很难触发；失败提示会如实说明。
4. **确认后失败要重来**：跨账号导入在弹确认之前已清空密码框，「应用」失败后需要重新输入密码并再走一遍解密与确认；Key 输入框在点「验证并保存」时就清空，取消切换后想再换要重新取 Key。
5. **未使用或可以收紧的代码**：`ZoteroAccountSwitchPolicy.between(…, ZoteroKeyInfo)` 只有测试在用；`OneDriveTestFakes.adoptRestoredSessionCount` 无人读取；`refreshAccountStateFromPrefs()` 在生产中只被 `adoptRestoredSession` 内部调用，可以考虑从接口上去掉；`adoptRestoredSession` 是 `OneDriveAuthService` 里唯一没有默认实现的成员。
6. **文档**：PRIVACY.md 与随包副本在第 287 行有一处既有的不一致（设置页是否提供离线阅读入口），隐私政策的版本号与日期没有随改动更新。计划在「合规与边界」里统一处理。（2026-12-05：已处理，见下方「处理记录（2026-12-05）」。）

### 门禁记录

修复及上述补充改动之后、提交之前，运行了一次完整门禁（`bash docker-build.sh :app:testDebugUnitTest :app:lintRelease :app:assembleRelease`，在 Docker 内执行）：

- 2026-12-04 23:31:21 开始，23:36:42 结束，退出码 0。最新的一处源码改动（23:31:11）早于门禁开始，报告与 APK 都晚于它生成。
- 单元测试：62 个测试类、605 个用例，0 失败、0 错误、1 跳过（起点是 59 个类、563 个用例）。跳过的是 `OfflineCacheTruthRegressionTest` 里要求操作系统真的拒绝读取文件的那条，容器以 root 运行时前提不成立。
- `lintRelease`：0 个错误、38 个警告，与起点相同。
- `assembleRelease`：产出未签名的 `app-release-unsigned.apk`，只说明可以构建，不是可分发包。
- 没有真机或模拟器验证，`androidTest` 没有运行。

**2026-12-05（合规与边界这一轮，按独立评审意见修订之后）**

同一条门禁命令又跑了一次，退出码 0，并检查了随包文本与敏感信息：

- 2026-12-05 06:39:28 开始，06:42 结束。独立评审第二轮之后只改了 `NOTICE` 与几份文档里依赖具体构建的说法（`NOTICE` 的随包副本已同步），没有再动代码。
- 单元测试：63 个测试类、631 个用例，0 失败、0 错误、1 跳过（跳过的仍是上面那一条）。起点是 62 个类、605 个用例。新增的用例集中在 `OAuthSessionLifecycleTest`（36 个）、`OneDriveGraphClientTest`（42 个）、`LocalMirrorConnectionTruthRegressionTest`（12 个）和新增的 `ConfigBackupDisclosureContractTest`（7 个）。提交前用 `--rerun` 强制重新执行了一遍 `testDebugUnitTest`（06:45:11 写入结果），数字相同。
- `lintRelease`：0 个错误、38 个警告，与上一轮相同。
- 随包文本：`NOTICE`、`LICENSE`、三份第三方许可全文、`INDEX.txt`、`privacy_policy.txt` 在仓库源、`app/src/main/assets/` 副本与新构建的 release APK 三处逐字节一致（`cmp` 退出码都是 0）；`PRIVACY.md` 去掉 Markdown 标题标记与反引号后与随包副本一致；`NOTICE` §3.4 的各项计数在这个新构建上复测，数字相同。
- 打包后的清单：4 个平台权限，加上 androidx.core 带入的 1 个应用自定义权限；`ACCESS_NETWORK_STATE` 不再出现。
- 敏感信息：用 `git grep --untracked -i` 搜索本机用户名（也就是旧包名里的那段拼音）没有输出；新增行里的邮箱只有测试用的 example.com 地址；没有被跟踪的密钥或口令文件（只有 `keystore.properties.example` 模板）。
- 独立评审两轮：第一轮的 7 条必须处理的问题已改掉，并逐条对照代码复核；第二轮仍指出 `NOTICE` 与另外三份文档里“磁盘上某个 APK 里是哪一版”的说法已经过期，已全部改成不依赖具体构建的表述。
- 没有真机、模拟器或真实账号验证；`androidTest` 没有运行。

**2026-12-05（中英双语这一轮，按独立评审意见收尾之后）**

同一条门禁命令在工作流结束、收尾改动完成之后又跑了一次，退出码 0。工作流自己最后两次门禁是 70 个测试类、672 与 673 个用例（16:56:06、17:13:34 写入结果）；下面是提交前那一次：

- 2026-12-05 18:01:52 开始，18:08:25 结束。最后一处源码改动（17:52:56）早于门禁开始；单元测试结果写入于 18:04:23，release APK 生成于 18:05:11。`lintReportRelease` 在这次门禁里因为分析结果没有变化被判为 up-to-date，没有重写报告文件，所以提交前删掉报告又单独跑了一次 `:app:lintRelease`（分析任务 up-to-date，只重新生成报告，18:09:23），下面的 lint 数字出自这份报告。
- 单元测试：73 个测试类、686 个用例，0 失败、0 错误、1 跳过（跳过的仍是上面那一条）；`grep -rho '@Test\b' app/src/test | wc -l` 也是 686。相对上一轮（63 个类、631 个用例）新增 10 个测试类、共 50 个用例：`ResourceFileAppStringsTest`（15）、`KotlinLiteralScannerTest`（5）、`ResourceParityTest`（3）、`HardcodedUiTextTest`（3）、`MigratedResourceValuesTest`（1）、`StringResourceCallSiteTest`（4）、`EnglishCopyTest`（4）、`SnackbarTimingTest`（5）、`DetailAndViewerCopyTest`（5）、`SettingsCopyResourcesTest`（5）；其余 5 个加在已有的测试类里。`StringResourceCallSiteTest` 做过一次反向验证：把 `UiCopy.kt` 里一处带参数的调用改成无参读取，测试按文件、行号和两种语言报错，改回后通过。
- `lintRelease`：0 个错误、38 个警告（另有 2 条 Information），与起点相同。工作流结束时多出的 18 条（13 条没有引用的 `sidebar_term_*`、2 条 `TypographyDashes`、1 条 `Typos`、2 条 `PluralsCandidate`）已处理：没有引用的资源删除；GUID 形式「8-4-4-4-12」里的连字符和两条旧式的 `%1$d` 文案是误报，加了 `tools:ignore`；英文的「sign-in in progress」改了措辞。
- 中英资源：各 931 条（工作流结束时是 944 条，删掉了 13 条没有引用的词汇），逐条同名、同占位符；中文取值夹具重新生成后与工作流冻结的版本逐条比对，只少了这 13 条、改了 2 条日期模式（`%1$s 月 %2$s 日` → `M 月 d 日`，显示结果不变），其余逐字节相同。
- 写死在主代码里的中文字面量：0 条未说明（1 条 `// not-ui-text`，2 条 `// deferred-ui-text: H-41`）；迁移前的 1059 个中文片段仍然全部能在代码或中文资源里找到原文。
- 随包文本：新构建的 release APK 里 7 个文本文件与仓库源逐字节一致。
- 敏感信息：`git grep --untracked -i` 搜索本机用户名没有输出；仓库里没有本机绝对路径。
- 没有真机、模拟器或真实账号验证；英文界面在设备上的排版、通知与 TalkBack 没有看过；`androidTest` 没有运行。

**2026-12-05（修复与打磨这一轮）**

完整门禁通过（单元测试、`lintRelease`、`assembleRelease`、仪器测试编译）：

- 单元测试：105 个测试类、861 个用例，0 失败、0 错误、1 跳过（结果写入时间 2026-12-06 02:35:07）。
- `lintRelease`：0 个错误、24 个警告（报告生成于 2026-12-06 02:52:51）。
- release APK 里的 7 个随包文本与仓库源逐字节一致。
- 敏感信息扫描：仓库里没有本机用户名、旧包名与本机路径。
- 没有真机、模拟器或真实账号验证；仪器测试只编译，未在设备执行。


**2026-12-06（修复与打磨这一轮，按独立评审意见收尾之后）**

同一条门禁命令在收尾改动全部完成之后又跑了一次，退出码 0：

- 2026-12-06 04:03:11 开始，04:12:22 结束。最后一处源码改动（2026-12-06 03:37:26）早于门禁开始；单元测试结果写入于 04:06:18，release APK 生成于 04:09:13。提交前删掉了 lint 报告，所以这次 `lintReportRelease` 重新生成了报告（04:12:21），下面的 lint 数字出自这份报告。
- 单元测试：105 个测试类、868 个用例，0 失败、0 错误、1 跳过（跳过的仍是上面那一条）；`grep -rho '@Test\b' app/src/test | wc -l` 也是 868。相对工作流结束时的 861 个用例，收尾新增 7 个，都在已有的测试类里：`AppPreferencesClearTest` 1 个、`ClearAllDataControllerTest` 2 个、`ClearAllOwnershipContractTest` 1 个、`DetailLookupTest` 1 个、`DetailOpenRequestTest` 与 `DetailOpenRequestContractTest` 各 1 个；没有删除或跳过任何用例。
- `lintRelease`：0 个错误、24 个警告（另有 2 条 Information）。按类别：`GradleDependency` 19、`ModifierParameter` 3、`ObsoleteSdkInt` 2，与工作流结束时相同；这一轮处理掉的 13 条 `UnusedResources` 与 1 条 `ConstantLocale` 没有再出现。
- 中英资源：各 928 条，逐条同名、同占位符；每个区域文件的中文取值与冻结夹具逐条一致。
- 写死在主代码里的中文字面量：0 条未说明（1 条 `// not-ui-text`，2 条 `// deferred-ui-text: H-41`）；迁移前的 1059 个中文片段仍然全部能在代码或中文资源里找到原文。
- 随包文本：新构建的 release APK 里 7 个文本文件与仓库源逐字节一致；`PRIVACY.md` 与随包副本 `privacy_policy.txt` 的正文一致（344 行）。
- 许可核对脚本的用例：`bash scripts/tests/license-check-test.sh` 10 个全部通过。
- 敏感信息：`git grep --untracked -i` 搜索本机用户名没有输出；仓库里没有旧包名、本机绝对路径与个人邮箱。
- 没有真机、模拟器或真实账号验证；仪器测试只编译，未在设备执行。

**2026-12-06（仓库主人选定 H-42、H-46、H-47 的方案并实现之后）**

同一条门禁命令在实现改动全部完成之后跑的，退出码 0（门禁之后只写入了这份记录和各文档里的门禁数字，没有再动源码）：

- 2026-12-06 17:00:01 开始，17:06:04 结束（lint 报告生成时间）。最后一处源码改动（2026-12-06 16:59:54）早于门禁开始；单元测试结果写入于 17:04:59，release APK（14,051,321 字节）生成于 17:05:07。提交前删掉了 lint 报告，所以这次 `lintReportRelease` 重新生成了报告，下面的 lint 数字出自这份报告。
- 单元测试：106 个测试类、883 个用例，0 失败、0 错误、1 跳过（跳过的仍是上面那一条）；`grep -rho '@Test\b' app/src/test | wc -l` 也是 883。相对上一条记录新增 1 个测试类、15 个用例：`ReleaseWorkflowOrderContractTest` 4 个（新类），`SyncRetryFlowTest` 5 个，`ZoteroSyncRepositoryTest` 3 个，`ListScrollAnchorTest` 2 个，`ListScrollResetContractTest` 1 个；`ZoteroSyncRepositoryTest` 的一条旧用例按 H-42 改写（它原先断言“普通同步成功后清掉错误条”）。没有删除或跳过任何用例。
- `lintRelease`：0 个错误、24 个警告（另有 2 条 Information）。按类别：`GradleDependency` 19、`ModifierParameter` 3、`ObsoleteSdkInt` 2，与上一条记录相同。这一轮中途多出过 1 条 `ModifierParameter`（列表的新参数排在 `modifier` 之前），已把该参数改为必填，警告数回到 24；修掉之后重跑了这条门禁，上面的数字出自重跑。
- 中英资源：各 931 条（比上一条记录多 3 条，都是 H-42 的新文案），逐条同名、同占位符；每个区域文件的中文取值与冻结夹具逐条一致。夹具用 `-PrewriteI18nFixtures` 重新生成过，差异只有新增的 3 行，已有的中文取值没有变化。
- 写死在主代码里的中文字面量：0 条未说明（1 条 `// not-ui-text`，2 条 `// deferred-ui-text: H-41`）；迁移前的 1059 个中文片段仍然全部能在代码或中文资源里找到原文。
- 随包文本：新构建的 release APK 里 7 个文本文件与仓库源逐字节一致；`PRIVACY.md` 与随包副本这一轮没有改动。
- 许可核对脚本的用例：`bash scripts/tests/license-check-test.sh` 10 个全部通过。`release.yml` 调整后的步骤次序只由读流程文件的单元测试和本地的一次 YAML 解析核对过，没有在 GitHub Actions 上运行。
- 敏感信息：`git grep --untracked -i` 搜索本机用户名没有输出；仓库里没有旧包名、本机绝对路径与个人邮箱。
- 没有真机、模拟器或真实账号验证；仪器测试只编译，未在设备执行。

## 处理记录（2026-12-05，文档与文案整理 + 一致性核对）

本节记录 2026-12-05 这几轮整理（文档与文案整理、一致性核对、按独立评审意见修订）对下表条目的处理。“已处理”表示源码与文档已经对照修改，并通过了上面「门禁记录」里 2026-12-05 的统一门禁；只有真机或真实账号才能确认的行为不在其列。正文（「统计」起）仍是修复前的快照，没有回写；行号按各条目当时的状态阅读。

| 条目 | 状态 | 做了什么 |
|---|---|---|
| tests-docs-1（隐私政策的权限与前台服务表述） | 已处理 | 清单删去 `ACCESS_NETWORK_STATE`，只声明 4 个平台权限（`app/src/main/AndroidManifest.xml:5-8`）。`PRIVACY.md` 改为 4 个权限及各自用途，新增 §6.2「同步前台服务与通知」；`strings.xml` 的 `settings_first_sync_hint` 不再承诺通知栏显示进度，`settings_privacy_policy_body` 补充了配置备份与同步前台服务。README.md、README.en.md 里“首次同步保持前台”“授权失效后回退到 OneDrive”等说法按代码改写。随包副本 `app/src/main/assets/privacy_policy.txt` 由 `PRIVACY.md` 重新生成，去掉标题标记与反引号后逐行比较 differing_lines=0（核对员重跑）。是否运行时申请通知权限登记为 `docs/decisions.md` 的 H-20。 |
| tests-docs-2（发布文档的过期状态） | 已处理 | `docs/releasing.md` 按 2026-12-05 的仓库状态重写了事实基线、§4–§8 与 §10，删除旧产物哈希；§7.2 的 release notes 模板区分改名前与改名后的两类旧用户。`docs/decisions.md` 的 D-06、D-10、H-03、H-06 加了带日期的更新注。 |
| tests-docs-5、tests-docs-7（仪器测试没有入口；“没有 androidTest”、CI 记录、签名、隐私入口、测试数量等现状句过期） | 文档部分已处理；代码侧未处理 | CONTRIBUTING.md、README.md、README.en.md、CHANGELOG.md、docs/architecture.md 与两份测试计划统一为“3 个仪器测试类、9 个 `@Test`，从未在设备上执行”；运行入口 `./gradlew :app:connectedDebugAndroidTest` 写在 CONTRIBUTING.md、README.en.md 与 docs/architecture.md，`docs/onboarding-test-plan.md` §7.2 指向 CONTRIBUTING.md（`docs/release/fresh-account-script.md` 只记录“未运行”，不列入口）；CI 运行记录、可选签名、隐私入口、测试数量的现状句已按仓库状态改写。未处理并登记为 `docs/decisions.md` 的 H-28：Docker 门控加 `:app:assembleDebugAndroidTest`；把 `OnboardingSmokeTest.kt:101` 的断言改为 `FirstRunGuideCopy.ONEDRIVE_ACTION_CONNECT` 并删除 `guide_step3_action`。CHANGELOG 不加 `[1.0.1]` 小节（H-33）。 |
| tests-docs-6（NOTICE 仍是 1.0.0 草稿，且与“查看开源许可”入口自相矛盾） | 已处理 | `NOTICE` 于 2026-12-05 修订：首行为「Zotero Reader 1.0.1（仓库 ZoteroOneDriveAndroid；versionName 1.0.1 / versionCode 2）」（2026-12-06：首行括号里的仓库名改为 GitHub 仓库名 `Lionelsy/zotero-reader-android`），§7.10 改为记录现状，§7.3 只保留“随附方式是否足够待确认”；依赖清单为 115 个坐标（§3.1 的 24 行 + §3.2 的 91 行，核对员用脚本计数）。`app/src/main/assets/licenses/INDEX.txt` 与 `NOTICE` 的随包副本已同步（`cmp NOTICE app/src/main/assets/licenses/NOTICE` exit=0，核对员重跑）。**APK 内嵌文件**：独立评审指出，`NOTICE` 里“磁盘上某个 APK 里是哪一版 `NOTICE`、隐私文本”的说法每构建一次就失效，而 `NOTICE` 本身随包分发、在应用内可见；这类说法已全部改为不依赖具体构建的表述（`NOTICE` §1 第 5 项、§1 已知盲区、§3.4、§5.3、§7.11）。包内 6 个文件是否与仓库源一致，由 `release.yml` 在每次构建后校验，本地在门禁构建上做过同样的只读比较（见「门禁记录」）。`release.yml` 的 APK 内校验尚未在 CI 上运行过。 |
| tests-docs-8（提示指向不存在的“高级选项”） | 已处理 | `ui/MainScreen.kt` 的 Snackbar、README、两份测试计划与 `scripts/device-smoke.sh` 都改为设置页实际的那一行「本地文件夹 PDF（可选）」；`LocalMirrorConnectionTruthRegressionTest` 新增一条用例，断言主代码里不再出现“高级选项”（核对员未运行）。 |
| security-2（超范围 OneDrive 令牌照常保存；Graph 客户端没有“仅 GET”拦截） | 已处理 | `OneDriveAuthManager.executeTokenRequest` 用白名单判定令牌响应的 `scope`，出现申请三项以外的任何一项即拒绝：登录失败并提示撤销授权后重新登录，刷新按需要重新登录处理并清除会话；管理器创建时与每次取令牌前清除旧版本留下的 `WRITE_DETECTED` 会话。`OneDriveGraphClient` 的 Graph 客户端与 `/me` 客户端都加了 `GraphReadOnlyInterceptor`（应用拦截器与网络拦截器各一道）。配置备份的导出与导入对话框先说明文件里是长期有效的凭据（`ConfigBackupDisclosure.kt`）。`PRIVACY.md` §4.2、§6.3、§12 与 `docs/oauth-client-id.md` §5.7 已同步。正文“现有测试覆盖”一句已过期：`tokenResponse_scopeDeterminesPersistedScopeStatus_includingRefresh` 已被 `tokenResponse_onlyTheRequestedReadOnlyScopesArePersistedAsVerified_andAnAbsentScopeAsUnverified` 取代，另新增了登录、刷新、旧会话与 `graphClient_blocksEveryNonGetRequestBeforeItReachesTheNetwork` 等用例（统一门禁已运行这些用例，逐类计数见「门禁记录」）。未处理并登记：失败原因仍以 Snackbar 显示（H-26）；`SettingsScreen.kt:1097-1104` 的徽章分支与 `:1867` 的文字保留（H-27）。 |
| 「测试与文档可信度」一节的未覆盖项：`NOTICE` 的 82 个坐标是否与当前依赖图一致 | 2026-12-05 已由 NOTICE 整理员核对 | `NOTICE` 改以完整的 `releaseRuntimeClasspath` 报告为准，§3.1、§3.2 共 115 个坐标，POM 全部为 Apache-2.0 家族；115 个坐标的 OSV 批次（0 命中）记录在 `docs/dependency-audit.md` §4.1。核对员只复核了 `NOTICE` 的行数与这份记录的存在，没有重跑依赖报告与 POM 抓取。 |
| 评审遗留项第 6 条（PRIVACY.md 与随包副本不一致；版本号与日期未随改动更新） | 已处理 | `PRIVACY.md` 文档版本 1.0.2，更新与生效日期 2026-12-05；随包副本由源文本重新生成并逐行比较（differing_lines=0）。生效日期、联系方式、是否部署公网网址等登记为 H-17～H-19。 |
| 独立评审指出：隐私文本有 5 处与代码不符，README 对旧登录清除范围的说法与代码不符，`docs/release/channel-preflight.md` H-7 的“已对齐”结论不成立 | 已处理 | `PRIVACY.md` 改了 11 行（`:23`、`:84`、`:123`、`:127`、`:155`、`:171`、`:195`、`:199`、`:291`、`:302`、`:317`）：Keystore 不可用或解密失败时已保存的凭据要重新输入、之后只存内存（`data/prefs/AppPreferences.kt:269`、`:454-472`、`:1178-1199`）；离线预取在本地文件夹失效时的提示（`data/onedrive/PdfCacheManager.kt:547-551`、`:593-605`，`ui/MainViewModel.kt:2081`、`:2143`）；PDF 缓存自动删除的前提（`data/onedrive/OneDriveFileManager.kt:1004-1040`、`:1083-1089`、`:1800-1874`，`data/db/LibraryDao.kt:1214-1217`，`util/ExternalPdfOpener.kt:102-131`）；前台服务超时时取消同步（`sync/SyncForegroundService.kt:87-91`）；“退出登录”删除的键（`AppPreferences.kt:883-902`）。随包副本由源文本重新生成，去掉标题标记与反引号后 `cmp` 退出码 0，两份都是 342 行。README.md 两处改为只有旧版本记为“检测到写权限范围”的登录会在启动时清除（`OneDriveAuthManager.kt:936-947`；改动前的分类器只把 `Files.ReadWrite*` 与 5 个列出的权限记为该状态）。H-7 改为修订后重新对照的结论。另按评审的补充意见更新了 `docs/device-matrix.md` 的包状态和 `docs/release/fresh-account-script.md` 的 3 处 `Contracts.kt` 行号。这一步没有改代码，没有运行 Gradle、Docker 或任何测试。 |

另外（不在原清单里，核对时发现并一并改掉）：设置页本地文件夹不可读时的提示写“不授权则改为从 OneDrive 下载”，与代码不符（文件夹已配置但读不到时只用缓存，不联网下载），已改为“请点下方「重新选择文件夹」…应用不会自动改从 OneDrive 下载”（`SettingsScreen.kt:1589`）；`scripts/device-smoke.sh` 的 API26-01 预期写“设置页显示 versionName=1.0.0”，而设置页并不显示版本号，已改为用 `dumpsys package` 核对，脚本打印的包版本改为读取 `version.properties`（`bash -n` 与 `--plan` 已跑，退出码 0）。`scripts/device-smoke.sh` API26-01 的预期仍写首启标题「3 步开始阅读」，而实际标题是「开始阅读：1 条必做，2 条可选」（`app/src/main/res/values/strings.xml:14`），已改。`docs/oauth-client-id.md` 里写于 2026-12-03 的源码行号已按当前源码逐处核对并改写，其中“设置页没有 GUID 格式提示”“设置页输入框直接绑定偏好值”两句与代码不符（设置页在保存与登录前校验 GUID 格式，输入框是本地状态），已更正。

## 处理记录（2026-12-05，中英双语）

本节记录界面文案迁到字符串资源并提供英文资源这一轮（动态工作流 `dwfrun-a9168f22-a52c-4736-bbb3-46e52dc1bc5f`）的结果，以及工作流结束后按独立评审意见做的收尾。它不改下面的体检条目；正文仍是修复前的快照。

- **做了什么**：`app/src/main/java` 里迁移前的 911 条中文字面量全部离开代码——908 条迁到 `app/src/main/res/values/strings_<区域>.xml`，1 条标为 `// not-ui-text`（解析作者摘要的分隔符，不显示），2 条按 `docs/decisions.md` H-41 标为 `// deferred-ui-text`（超大笔记的提示，存在笔记 HTML 里）。每个区域文件有同名的英文文件（`values-en/`），中英各 944 条资源，逐条同名、同顺序、同占位符。以上数字来自工作流的确定性检查，提交前又用同一批脚本复核过。
- **中文没有变**：每个区域文件的中文取值冻结在 `app/src/test/resources/i18n/<区域>_expected.tsv`（`MigratedResourceValuesTest`）；迁移前的 1059 个中文片段逐个在代码字面量或中文资源里找到原文。
- **工作流结束后补的（都只在代码与 JVM 测试层面确认，没有在设备上看过）**：
  1. 英文里用来识别「登录已过期」「登录已失效」的两个关键字首字母大写，与英文消息不一致，`MainViewModel.showAttachmentFailure` 的区分大小写匹配在英文界面下不会命中。改为与消息一致，并由 `EnglishCopyTest` 检查三个关键字在中文和英文里匹配到同一批 OneDrive 消息。
  2. 「上次同步」与笔记修改日期的英文资源原是 `%1$s/%2$s`（显示为 `3/5`，不同英语地区读法不同），改为日期模式资源：中文 `M 月 d 日`（显示结果不变），英文 `MMM d`。
  3. 换 Zotero 账号后的结果提示没有操作按钮，此前按 Short 档约 4 秒消失；改为停留到用户关闭（`UiSnackbar.persistent`）。另加一条按内容决定的规则（`snackbarTiming`，`SnackbarTimingTest`）：没有操作按钮但超过 120 个字符或带换行的提示用 Long 档（约 10 秒）。
  4. 设置页 OneDrive 卡片的两个按钮、笔记卡头部的两个动作改用 `FlowRow`，同一行放不下时换到下一行；中文宽度下仍在一行。
  5. 删除 13 条没有任何引用的 `sidebar_term_*` 资源。
  6. 补一道 `StringResourceCallSiteTest`：静态核对每个取资源的调用点与资源里的占位符匹配（无参取带占位符的资源、参数个数不够、`format` 不带参数）。迁移后的现状用同一逻辑的脚本先扫过一遍，没有不匹配；再用一处故意改错的调用确认测试会失败。生产环境的 `ResourceAppStrings.get()` 不再因为资源带 `%` 抛异常（这类错误由测试拦，不在用户手里崩溃）。
  7. 测试与夹具收尾：`HardcodedUiTextTest` 去掉迁移期的基线账目，只保留「不得有写死的中文界面文案」和两类标注；用户可见但留在代码里的文字必须同时列在 `app/src/test/resources/i18n/deferred_ui_text.tsv`（两条）和 `docs/decisions.md`。删除迁移期的 `hardcoded_baseline.tsv` 与 3 个 `*_merged.tsv`；贡献指南、测试注释和资源文件头里指向本地草稿目录的引用全部改掉；`MigratedResourceValuesTest` 的夹具可以用 `-PrewriteI18nFixtures` 重新生成（做法见 CONTRIBUTING.md「界面文案」）。
- **没有覆盖的**：英文界面没有在真机或模拟器上看过，排版、通知、TalkBack 与系统语言切换都没有验证，见 `docs/release/device-ui-checklist.md` UI-42–UI-51；`androidTest` 没有运行。隐私政策与 `NOTICE` 仍只有中文（H-39）；没有应用内语言切换（H-40）。
- **留给「修复与打磨」**：
  - `showAttachmentFailure` 按消息文字判断是否给「去设置」按钮，改为按异常类型判断；`UiCopy.TIME_OF_DAY` 里的 `Locale.getDefault()` 常量（lint `ConstantLocale`，起点就有）。
  - 英文界面其余的排版风险（独立评审只读代码得出，按字符数估算宽度，没有在设备上看过；逐条剧本见 `docs/release/device-ui-checklist.md` UI-42–UI-51）：详情页 Notes 节副标题只在宽度 ≥340dp 时内联，这个阈值是按中文长度定的（`ItemDetailPane.kt` 的 `DetailSectionHeader`）；PDF 附件卡状态行 `maxLines=1` 且没有省略号，英文会被硬裁；配置备份卡两个等宽按钮、缓存上限 5 段里的 `Unlimited`、安全姿态行右侧的值（建议换只读 Key 的半句被省略号吞掉）、Zotero 同步卡右侧「Re-fetch everything」的提示列、粘贴回调输入框 60 字符的标签，都会在 360dp 或 2x 字体下挤压或裁切；PDF 顶栏在 840dp + 2x 且有双语 PDF 时标题列所剩无几；PDF 错误卡的两个次级动作在同一行；附件下载失败详情 `maxLines=2`，英文错误可达 310 字符（与 H-26 相关）；列表与详情空态没有滚动；252dp 侧栏导航项在 2x 下被省略号截断；通知渠道名在切换系统语言后可能残留旧语言；详情顶栏 400dp 下仍是固定 58dp 行。

## 处理记录（2026-12-05，修复与打磨）

本节记录 2026-12-05「修复与打磨」这一轮的结果，包括体检条目、同一轮处理的 UI-43–UI-50 英文排版项（UI-42、UI-51 本轮未改），以及「中英双语」一节留下的修复项；工作流结束后按独立评审意见做的收尾记在本节末尾。状态里的「已修复」只表示源码与测试代码已按条目改过，并通过了上面「门禁记录」里 2026-12-06 的统一门禁；没有真机、模拟器或真实账号验证。正文（「统计」起）仍是修复前的快照，没有回写。行号按 2026-12-06 收尾之后的源码。

| 条目 | 状态 | 做了什么 |
|---|---|---|
| sync-1 | 已修复（未做真机验证） | 仓库在失败时把“这条错误来自全量重拉”写进普通偏好 `AppPreferences.lastSyncFailureWasFullRefetch`（`data/prefs/AppPreferences.kt:868`；收尾改成经 `putBooleanDurable` 用 `commit()` 同步落盘，`:577`、`:873`，这条记录唯一的目的就是活过进程被杀），只在 `sync_state.lastError` 写成功之后写（`data/zotero/ZoteroSyncRepository.kt:769-784`）；全量重拉重试成功（`:680-702`）、用户点「放弃重拉」（`:332-351`，H-42）、换 Key 清库（`:1078`）、备份导入跨账号清库（`ui/MainViewModel.kt:3176-3185`）与「清除全部数据」（`data/prefs/AppPreferences.kt:968-980`）时清除。`retryFailedSync`（`ui/MainViewModel.kt:2875-2885`）把记录交给 `nextSyncRetryMode`（`:3755-3765`），重启后「重试」仍是全量。全量失败文案改为「重新拉取尚未完成，重试会从头开始」，不再说进度已保存（`failureMessage`，`ZoteroSyncRepository.kt:881-914`）。当时保留的行为是“普通同步成功后清掉错误条，未完成的重拉就此放下”；2026-12-06 按仓库主人的选择改掉了，见下面「仓库主人选定方案后的实现」里的 H-42。 |
| onedrive-1 | 已修复（未做真机验证） | `prefetchCollectionWithReport` 新增 `localOnly`（`data/onedrive/PdfCacheManager.kt:495-500`）；只配置本地文件夹时循环走 `ensureLocalMirrorForPrefetch`（`data/onedrive/OneDriveFileManager.kt:1360-1361`），本地缺一篇按单个附件计 failed 后继续，不再因 OneDrive 未配置中止整批；整批无可用文件时透传本地文件夹的失败类型。`MainViewModel` 在离线缓存调用点按阅读路径同一判定传入 `localOnly`（`ui/MainViewModel.kt:2595`）；未标 localOnly 的批次保留原来的鉴权失败短路。 |
| onedrive-2 | 已修复（未做真机验证） | 预取走 `ensureCachedForPrefetch`（`data/onedrive/OneDriveFileManager.kt:1193-1200`），命中/下载不再写 `lastOpenedAt`；循环内提交后淘汰新增 `additionalProtectedAttachmentKeys`，预取把阅读器当前附件传进去（`PdfCacheManager.kt:530-543`；`OneDriveFileManager.kt:907-930`）。没有新增 `cachedAt` 列或迁移：已缓存副本的 `lastOpenedAt=0` 在现有 `ORDER BY lastOpenedAt ASC` 下自然排最前，「已缓存离线」列表里则排最后（这个列表按 `MAX(lastOpenedAt)` 倒序、再按条目修改时间倒序排列，`data/db/LibraryDao.kt:136`；按 key 排序的只有 LRU 淘汰查询，`:747`）。 |
| onedrive-3 | 已修复（未做真机验证） | SAF 暂存前先由 `decideMirrorStage`（`OneDriveFileManager.kt:292-300`）判断：没有 Zotero MD5 且现有副本来自 OneDrive（`remoteETag` 非空且非 `saf:`）时保留副本、不暂存。其余情况复制到 `.part` 后由 `judgeStagedMirrorCopy`（`:329-350`）判定，MD5 不符删 `.part`、现有副本不动并抛 `LocalMirrorCopyMismatchException`（`:1950-1956`）；无 MD5 时声明大小不符只保护已存在的副本。取舍：没有 MD5 的附件在 OneDrive 副本仍被缓存期间不能被本地文件替换；「重新下载」的粘性只来自副本的 `remoteETag`，副本被淘汰或删除后再打开仍会先暂存本地文件。 |
| lifecycle-1 | 已修复（未做真机验证） | 会话新增 `PdfDocumentSession.hasLanded`（`domain/Contracts.kt:567`）；阅读器报告页码时置真（`ui/MainViewModel.kt:2245`），切换附件时复位（`:2213`），打开与重新下载不改它。桥接层用 `resolvePdfLandingPage` 决定落点：没落过用 `initialPage`，落过用会话里最新的 `lastReadPage`（`ui/pdf/PdfReaderLogic.kt:731-735`、`ui/pdf/EmbeddedPdfReaderBridge.kt:53-62`）。退出/切换/重载时先 flush 当前页（`ui/pdf/PdfViewerScreen.kt:757-772`）。没有把 `uiMode` 加进 `configChanges`；重建后缩放仍回 1x。 |
| layout-reader-topbar | 已修复（未做真机验证） | 原宽度阈值保留为第一道判断，再加标题预算 `resolvePdfTopBarLayout(..., widths, controls, fontScale)`（`ui/pdf/PdfReaderLogic.kt:846-877`）：标题低于 96dp×字体缩放时依次去掉开关文字、把双语胶囊移到第二行、把开关与夜间反色收进「更多操作」。宽度在运行时由 `rememberPdfTopBarWidths` 量真实文字（`ui/pdf/PdfViewerScreen.kt:2062`），量不到退回原阈值。取舍：840dp+2x 英文选的是“去掉开关文字、胶囊留在第一行”；若改为“保留带字开关、胶囊移到第二行”，需要同时调整 `ui/MainScreen.kt` 按 68dp 定位的下载进度浮层。收尾把双语胶囊里下载中的进度圈（12dp）及其间距（5dp）也算进胶囊宽度（`ui/pdf/PdfViewerScreen.kt:205-206`），标题预算不再少算这部分。 |
| layout-reader-errorcard | 已修复（未做真机验证） | 错误卡的两个次级动作从普通 `Row` 改为 `FlowRow`（`ui/pdf/PdfViewerScreen.kt:2697-2706`），每个动作按整行宽度测量，放不下整块换行，不再把第二个按钮挤成两行或中途断词。 |
| lifecycle-2 | 已修复（未做真机验证） | 擦除链移到应用级 `ClearAllDataController`（`sync/ClearAllDataController.kt:228`），在 applicationScope 运行；`ZoteroOdApp.onCreate` 触碰 `clearAllData` 以补做上次未完成的擦除（`ZoteroOdApp.kt:96-98,111-146`）。擦除前同步写“清除未完成”标记（单独 SharedPreferences，`commit()`，`sync/ClearAllDataController.kt:181-208`）；写不进去时 `start` 返回 `PENDING_FLAG_NOT_SAVED`，擦除不开始（`:256-262`）。跑完到终点才清除标记，最多试 3 次（`:304-315`）；没删掉时结果带 `noteRemains`，界面提示“下次启动会再清除一次全部数据”，因为下次启动分不清它与被中断的擦除。协程被取消时保留（`:321-327`）。顺序在 `runClearAllWipe`（`:93-172`）：停 ViewModel 写入方 → 停同步 → 等登录回调 → 释放 SAF（`sync/SafGrantRelease.kt`）→ 清 PDF 缓存 → 清文库 → 退出 OneDrive → 清凭据；文库没清掉时凭据（含 Zotero 用户 ID）保留。`MainViewModel.clearAllCredentials`（`ui/MainViewModel.kt:3284`）只在擦除确实开始后才重置界面与登录状态，并把停写入方交给控制器；结果统一在 `reportClearAllOutcome`（`:3356-3417`）报告。取舍：只有进程被杀/协程取消才下次启动补做；步骤失败或中止在本次运行报出，不自动重试。 |
| shell-1 | 已修复（未做真机验证） | `ListScrollAnchor` 记住滚动位置属于哪个列表（`ui/MainViewModel.kt:181-190`），`displayedList`/`displayedNoteList` 把行与 `ListQueryKey` 放在同一个值里（`DisplayedList`，`:1218-1260`）；两者是可空的 `StateFlow`，列表不在屏上时停止收集、不去查库（`SharingStarted.WhileSubscribed(5_000)`），查询抛出时置空，而不是退回“全部文献”的 key。`ListScrollOnKeyChange` 只在 key 变成另一个列表时 `requestScrollToItem(0)`（`ui/MainScreen.kt:323-327`），首次只记住，旋转/折叠/布局切换不触发。当时 key 里没有排序方式，只换排序不回顶；2026-12-06 起排序方式计入 key（`ListQueryKey.sort`，`:157-162`），换排序与换列表一样回顶（H-46）。没有用挂起的 `scrollToItem`，避免从未布局过的列表让调用一直等待。 |
| detail-settings-2 | 已修复（未做真机验证） | `openAttachmentInReader` 先查 `readerCoordinator.inFlightFor(attachment.key)`（`ui/MainViewModel.kt:1852-1855`）：同一附件已有打开请求在途就沿用，不再取消下载从 0 字节重来；带页码的「定位」只经 `OpenLandingPage` 修正落点（`:707`），请求在协程 finally 结束（`:1915-1920`）；卡片上的「取消下载」不等 finally，当场结束这个请求（`cancelAttachmentDownload`，`:2489-2503`），被取消的协程不能再发布会话，下一次「阅读 PDF」也不会被在途判定吞掉。详情顶栏单 PDF 按钮下载期间不可点并显示进度（`ui/detail/ItemDetailPane.kt:897-945`），多 PDF 菜单对应行同样禁用（`:1010-1014`）。 |
| detail-settings-3 | 已修复（未做真机验证） | 新增 `DetailLookup`（`ui/MainViewModel.kt:237-330`）区分加载/就绪/已不在文库/读取失败，`detailLookups`（`:273`）为每个选中 key 产出结果，`selectedDetailLookup`（`:1309-1344`）暴露，`retrySelectedItemDetails`（`:1347-1349`）重跑。某个 key 的查询抛出时记为该 key 的 `DetailLookup.Failed`，面板给「重试」；查询之外的地方抛出时整个流不就此结束，而是报一次失败、等选中项变化或用户重试后重新开始（`retryWhen`，`:1327-1338`），不会停在“失败”上让「重试」变成死按钮。`detailPlaceholder`（`:326-331`）只认“为当前 key 而结束”的查询；`ItemDetailPane` 按它选面板（`ui/detail/ItemDetailPane.kt:198-230`），终态走 `DetailUnavailablePane`（`:2665` 起）。 |
| typed-failure | 已修复（未做真机验证） | `attachmentFailureNeedsOneDriveSettings` 按异常类型判断（`ui/MainViewModel.kt:376-381`）：`OneDriveAuthException` 的 reauth/not_configured、`SafeDownloadException.requiresOneDriveSignIn`、`GraphUnauthorizedException`；`showAttachmentFailure` 不再在消息文字里找关键字（`:3679-3687`）。Graph 401 被脱敏时由 `SafeDownloadException.requiresOneDriveSignIn` 带出类型事实（`data/onedrive/OneDriveFileManager.kt:79-94`），不再使用的关键字资源已从两份 `strings_viewmodel.xml` 删除。 |
| layout-detail-subtitle | 已修复（未做真机验证） | `DetailSectionHeader` 用 `rememberTextMeasurer` 量标题、计数徽章、副标题与动作的真实宽度，交给 `detailSectionHeaderFitsInline`（`ui/detail/ItemDetailPane.kt:2312-2476`）；340dp 只作下限保留。英文 71 字符副标题在 400/478dp 改为纵向完整换行，更宽时仍单行内联；1x 中文分支不变，2x 中文放不下时也换行而不是被 `maxLines=1` 截断。 |
| layout-detail-status | 已修复（未做真机验证） | 附件状态行（`Available offline` 徽章、`Not cached, downloads on open` / `Requires OneDrive or a local folder`）改为最多两行、仍放不下时省略号，不再单行硬裁（`ui/detail/ItemDetailPane.kt:1560-1604`）。 |
| layout-detail-failure | 已修复（未做真机验证） | 下载失败详情去掉 `maxLines=2`（`ui/detail/ItemDetailPane.kt:1866-1878`），原因与恢复建议随卡片完整换行、可在详情列表里滚动查看。 |
| layout-detail-dialog | 已修复（未做真机验证） | `pdf_source_prompt_text` 正文包进 `Column(Modifier.verticalScroll(...))`（`ui/detail/ItemDetailPane.kt:765-782`），按钮栏不随正文滚走。 |
| layout-detail-empty | 已修复（未做真机验证） | `EmptyDetailPane` 改为 `BoxWithConstraints` + `verticalScroll` + `heightIn(min = maxHeight)`（`ui/detail/ItemDetailPane.kt:2549-2612`）：内容放得下时仍垂直居中，2x 横屏可滚动。列表空态不在本条范围，已由 layout-list 处理。 |
| layout-detail-topbar | 已修复（未做真机验证） | 非换行分支的固定 `.height(58.dp)` 改为 `.heightIn(min = 58.dp)`（`ui/detail/ItemDetailPane.kt:1102-1113`）：「已读」开关的标签占到第二行时整行随内容增高，按钮不被上下切边；中文或放得下的英文仍是 58dp。单 PDF 动作的标签本轮加了 `maxLines=1` 与省略号（`:966`），被挤时省略而不是换行。 |
| layout-settings-backup | 已修复（未做真机验证） | `ConfigBackupCard` 用 `BoxWithConstraints` + `rememberTextMeasurer` 量按钮标签，`backupActionsStack`（`ui/settings/SettingsScreen.kt:217-222`）判定 360dp 英文放不下时整行竖排（`:3631-3701`）；中文标签仍并排。按钮的内容边距、图标与图标间距抽成常量，由 `SettingsWidthModelTest` 复算。 |
| layout-settings-cache | 已修复（未做真机验证） | 缓存上限选择器改为 `BoxWithConstraints` + `FlowRow`：`cacheLimitColumnCount`（`ui/settings/SettingsScreen.kt:236-243`）按实测最宽标签选每行段数，`cacheLimitOptionWidthDp`（`:249-250`）给等宽并留 0.25dp 余量；英文 `Unlimited` 在 2x 下减少段数，中文仍 5 段。量宽用选中项实际绘制的 SemiBold 字重（Normal 字重偏窄，按它算出的段宽在 1.3x 一类的中间字号仍可能折行，`ui/settings/SettingsScreen.kt:2078-2088`）。 |
| layout-settings-posture | 已修复（未做真机验证） | `SecurityPostureRow` 量 label/value，`securityPostureValueStacks`（`ui/settings/SettingsScreen.kt:260-264`）在放不下时把值放到自己一行，并去掉无条件的 `maxLines=1` + 省略号（`:3381-3435`）。 |
| layout-settings-badge | 已修复（未做真机验证） | OneDrive 账号状态框量 badge 与 `Sign out` 的实际宽度，`oneDriveBadgeNeedsOwnRow`（`ui/settings/SettingsScreen.kt:280-284`）判定放不下时让 `Sign out` 留在账号名一行、badge 独占下一行（`:1215-1328`）；`WRITE_DETECTED` 分支仍原样渲染，同一判定对它生效：中文在 360dp 上按字形宽度估算也放不下一行（徽章约 196dp 加「退出登录」约 80dp，超过 268dp 的框宽），会独占一行；411dp 一类的手机上仍同行（`SettingsWidthModelTest` 的 `theChineseWriteDetectedBadgeSharesTheRowOnlyWhereItFits`）。这一支在新版本里没有触发条件，未在设备上看过。 |
| layout-settings-refetch | 已修复（未做真机验证） | 同步页脚改为 `BoxWithConstraints`：`syncFooterStacks`（`ui/settings/SettingsScreen.kt:294-295`）在宽度 <280dp 或字体 ≥150% 时把 re-fetch 块移到计数下方，否则按 0.55/0.45 分宽，左侧计数始终有宽度（`:1125-1198`）。 |
| layout-settings-callback | 已修复（未做真机验证） | 英文标签改为 `Paste callback URL`（`app/src/main/res/values-en/strings.xml:62`），中文资源未动；字段的 contentDescription 与上方 toggle 仍交代完整回调 URL 背景。 |
| layout-settings-dialogs | 原本已满足，本轮未改 | 三个对话框正文在当前代码里已经可滚动：清全部（`ui/settings/SettingsScreen.kt:2539-2540`）、换账号确认（`:4005-4006`）、配置备份（`:3751`）。本轮只加 3 条回归断言；2x + 横屏下按钮的实际可见性仍未在真机验证。 |
| layout-settings-inputs | 已修复（未做真机验证） | 设置页输入框在 Activity 重建（深色模式、字体大小、密度、语言变化）后不再清空非凭据的草稿：`clientIdInput` 与 `basePathInput` 用 `rememberSaveable` 并保留原 settings 值作重置 key（`ui/settings/SettingsScreen.kt:461-466`）。凭据类输入不进 saved instance state：`zoteroKeyInput`（Zotero API Key）与 `pastedCallbackUrl`（含一次性 OAuth code 的回调 URL）是普通 `remember`（`:460`、`:479`），与备份口令 `passphrase`（`:3480`）一致——saved instance state 是系统持久化的普通 Bundle，而本应用的姿态是凭据只进加密存储（或提交前留在内存）。`SettingsEnglishLayoutContractTest` 按此断言：非凭据字段必须 `rememberSaveable`，两个凭据字段必须不是。 |
| layout-sidebar | 已修复（未做真机验证） | `QuickViewRow` 标签 `maxLines` 从 1 改为 2（`ui/sidebar/LibrarySidebar.kt:515-521`），252dp + 2x 下 `Recently read`/`Cached offline` 不再省略半个单词；行高随第二行增长，右侧计数仍居中。 |
| layout-list | 已修复（搜索项原本已满足；未做真机验证） | 搜索占位符本来就在 `weight(1f)` 的搜索框内单行省略（`ui/list/ItemListPane.kt:463-475`），本轮只保留回归断言。列表空态改为 `BoxWithConstraints` + `verticalScroll` + `heightIn(min = maxHeight)`（`:1381-1423`），2x 横屏可滚动、1x 仍居中。 |
| layout-notification | 已修复（未做真机验证） | 通知加 `NotificationCompat.BigTextStyle().bigText(text)`（`sync/SyncForegroundService.kt:132`），折叠行被系统截断时可展开读完整进度；`onStartCommand` 每次同步启动前调用 `createChannel()`（`:48-52`），同 id 重新 create 会更新已存在渠道的名称/说明，切换系统语言后的下一次同步即刷新。 |
| H-21 | 已修复 | 按 lint `UnusedResources` 清单从 `values/strings.xml` 与 `values-en/strings.xml` 各删除 13 条：`guide_step1_*` 到 `guide_step_done`、`onboarding_continue/skip`、`settings_client_id_help`、`settings_privacy_policy_title`。删除前在 `app/src`（含 test/androidTest）确认无代码引用；`i18n/LegacyStringsCleanupTest` 锁定这组名字不再回到任一语言文件。 |
| H-28 | 已修复（仪器测试未在设备执行） | `docker-build.sh` 无参数默认任务改为 `testDebugUnitTest`、`assembleDebug`、`:app:assembleDebugAndroidTest`（`docker-build.sh:18`）；传入任务仍替换默认值。`OnboardingSmokeTest` 改读 `FirstRunGuideCopy.ONEDRIVE_ACTION_CONNECT`，该常量在 `ui/sidebar/UiCopy.kt` 以资源 id 提供，`guide_step3_action` 已随 H-21 删除。新增 `DockerBuildEntryContractTest` 锁定默认任务。仪器测试只编译，未在设备执行。 |
| leftover-unused | 已修复 | 删除生产中无调用的 `ZoteroAccountSwitchPolicy.between(..., ZoteroKeyInfo)`（`data/zotero/ZoteroAccountSwitch.kt:49` 起只保留四字段重载）、测试假实现里无人读取的 `adoptRestoredSessionCount`，并把 `refreshAccountStateFromPrefs()` 从 `OneDriveAuthService` 接口移到 `OneDriveAuthManager` 的 internal 成员（`data/onedrive/OneDriveAuthManager.kt:854`）；`ReviewLeftoverContractTest` 锁定这三处。 |
| constant-locale | 已修复（未做真机验证） | `UiCopy.timeOfDayFormat()` 不再把 `Locale.getDefault()` 存进静态字段，每次调用用 `Locale.getDefault(Locale.Category.FORMAT)` 构造格式化器（`ui/sidebar/UiCopy.kt:245-249`）；`UiCopyTest` 新增回归用例。 |
| H-22 | 已修复（`release.yml` 无运行记录） | 新增 `scripts/license-check.sh`：默认经 `bash docker-build.sh :app:dependencies --configuration releaseRuntimeClasspath` 生成报告，按 `->` 取解析版本、跳过 `(c)` 约束行、去重后与 `NOTICE` §3.1/§3.2 做双向集合比对，并从 release APK 解出 `okhttp3/internal/publicsuffix/NOTICE` 与 `third_party/licenses/okhttp-publicsuffix-NOTICE.txt` 逐字节比较。`release.yml` 在构建后以 `--runner gradle` 调用（`.github/workflows/release.yml:174-189`；2026-12-06 起排在产物上传之前，见 H-47）；脚本用例在 `scripts/tests/license-check-test.sh`，不依赖 Gradle/Docker，并由 `check.yml` 每次运行（`.github/workflows/check.yml:58-59`）。收尾修了脚本的一处误报：约束也可以写成 `group:artifact:1.0 -> 1.2 (c)`，箭头后面的 `(c)` 此前没有被跳过，这种行会被当成依赖坐标去和 NOTICE 比对（`scripts/license-check.sh:98-100`）；用例 `constraint-behind-a-version-arrow-is-skipped` 加入脚本用例（现共 10 个，旧规则下这一条会失败），真实报告仍是 115/115。`release.yml` 仍没有 GitHub Actions 运行记录。 |

### 需要维护者确认或仍存在的边界

- **未完成的全量重拉的提醒只能在列表的错误条上放弃**（2026-12-06，H-42）：「放弃重拉」只在列表错误条上，侧栏页脚与设置页仍只有「重试」；未完成期间侧栏的状态标题仍是「上次同步未完成」。是否给侧栏页脚也加入口，等真机看过再定。
- **「清除全部数据」的补做规则**：只有进程被杀/协程取消才留标记到下次启动补做；步骤失败或中止在本次运行报出未完成项，不会在下次启动自动重试。标记写不进去时擦除被拒绝，界面与登录状态保持原样，只提示重试（收尾改正：此前在调用 `start` 之前已经重置了界面）。标记在擦除跑完后删不掉时（最多试 3 次）会提示“下次启动会再清除一次”，因为下次启动分不清它与被中断的擦除；这时用户在下次启动前重新登录或同步的内容也会被清掉。
- **隐私政策版本**：`PRIVACY.md` §10.2 按新的擦除顺序改过，更新日期与生效日期改为 2026-12-06，文档版本仍是 1.0.2；是否另起版本号由仓库主人决定。
- **Activity 重建后设置页的凭据草稿会清空**：`zoteroKeyInput` 与粘贴的 OAuth 回调 URL（含一次性 code）曾是 `rememberSaveable`，会进入系统保存的 Activity 实例状态，已改回普通 `remember`，只有非凭据的 Client ID 与本地文件夹路径仍用 `rememberSaveable`（见 layout-settings-inputs 行）。这是按“密钥只进加密存储”的既有姿态接受的取舍：这两个字段的未提交草稿在深色模式/字体大小等重建后会丢失。
- **OneDrive 副本的粘性范围**：onedrive-3 的“重新下载结果不被本地文件覆盖”只由副本的 `remoteETag` 表达；副本被 LRU 淘汰或删除后，下一次打开仍会先暂存本地文件。若要跨淘汰持久，需要新增 Room 列和迁移。
- **PDF 顶栏的取舍**：840dp+2x 英文选择先去掉开关文字，按 Roboto 度量推算标题约 389dp（未在真机验证）；另一种“保留带字开关、胶囊移到第二行”对大字体更友好，但会让展开屏顶栏变两行，并需要同时改 `ui/MainScreen.kt` 的下载进度浮层定位。标题预算现在把双语胶囊里下载中的进度圈（12dp）及其间距（5dp）也算进去（`ui/pdf/PdfViewerScreen.kt:205-206`）。
- **UI-45 的归属**：它的 400dp 详情顶栏 58dp 行高已由 layout-detail-topbar 一并改为最小高度，`DetailEnglishLayoutContractTest` 与 `docs/release/device-ui-checklist.md` UI-45 的预期同步改写；UI-45 作为设备检查仍未执行，也没有单独的实现条目。
- **H-22 的 CI 侧**：`release.yml` 已接上 `scripts/license-check.sh --runner gradle`，但仍没有 GitHub Actions 运行记录；脚本用例在 `check.yml` 里每次都跑，本地 Docker 运行与用例不能替代一次真实的 release 工作流。2026-12-06 起许可检查排在产物上传之前（`.github/workflows/release.yml:174-189` 先检查，`:193-199` 通过后才上传，H-47）：检查失败时整次运行失败，而且没有 APK 产物；两份报告带 `if: always()`，照常上传。顺序由 `ReleaseWorkflowOrderContractTest` 读流程文件钉住，流程文件在本地按 YAML 解析核对过步骤次序，但没有经过一次真实运行。


### 工作流结束后按独立评审意见做的收尾（2026-12-06）

工作流（`dwfrun-a717873f-a5e8-4076-bbde-c9dd99c58bae`）交付的代码经逐项核对后，又改了下面这些。它们都由 JVM 单元测试和完整门禁跑过，没有在设备上验证。

- **清除全部数据**：标记写不进去时不再先重置界面（`clearAllCredentials` 改为 `start` 返回 `STARTED` 之后才动界面与登录状态）；擦除跑完后标记删不掉会重试 3 次，并在结果里报告（`ClearAllWipeOutcome.noteRemains`），界面提示下次启动会再清除一次；此前这个失败被忽略，下次冷启动会在用户不知情时再擦一遍。见 lifecycle-2 行与上面的边界小节。
- **详情查询**：`selectedDetailLookup` 外层的 `catch` 改为 `retryWhen`。此前只要异常逃过内层按 key 的 `catch`，整个流就结束，「重试」按钮再也无效。见 detail-settings-3 行。
- **取消下载**：`cancelAttachmentDownload` 当场结束阅读器的打开请求，不再等协程走到 `finally`。见 detail-settings-2 行。
- **列表流**：`displayedList`/`displayedNoteList` 改回按需共享，并去掉占位 key。工作流的修订轮把它们改成 `SharingStarted.Eagerly`、查询失败时退回“全部文献”的 key，代价是 ViewModel 存活期间一直收集 Room 的失效通知，失败时还会把别的筛选当成列表切换再滚一次。现在是可空值加 `WhileSubscribed(5_000)`。见 shell-1 行。
- **重试记录**：`lastSyncFailureWasFullRefetch` 用 `commit()` 落盘。见 sync-1 行。
- **凭据草稿**：修订轮按条目把未保存的 Zotero API Key 与粘贴的回调 URL 放进了 `rememberSaveable`（会进入系统保存的实例状态）。这与应用“密钥只进加密存储”的姿态冲突，已改回普通 `remember`；代价是这两个字段的草稿在 Activity 重建后丢失。见 layout-settings-inputs 行与边界小节。
- **评审第 51 条（本地文件夹的校验和不符没有恢复动作）**：核对后交付的代码里已经接上（`attachmentFailureIsLocalFolderProblem`，`ui/MainViewModel.kt:389`），只配置本地文件夹时也有「重新选择文件夹」按钮，没有再改。
- **设置页量宽**：缓存上限按 SemiBold 量宽；中文的测试常量按 12sp 汉字重取（此前只有实际宽度的一半，几个“中文仍…”用例并没有验证它们名字里的场景）；`SettingsEnglishLayoutContractTest` 的一条断言收窄到竖排分支。
- **PDF 顶栏**：标题预算把双语胶囊里的进度圈算进去。
- **许可脚本与 CI**：见 H-22 行。
- **文档**：行号按收尾后的源码重新对齐。工作流文档整理时参照的代码、修订轮参照的代码和收尾后的代码是三个状态，所以按“谁写的这个数字”分别换算，再逐条核对；除本轮改过的 6 份文档外，另有 7 份描述当前代码的文档（附件匹配契约、设备矩阵、OAuth Client ID、首启测试剧本、升级演练、发布流程、截图说明）这次一并搬了 217 处；带日期的快照文档（盘点、候选冻结记录、评审报告等）按各自声明的基线不动。设备清单里英文资源的行号在上一轮就已偏移，按资源名改正。换算与核对由脚本完成，脚本和中间文件在本地，不进仓库。
- **评审留下的 3 条必须处理的意见**：第 48 条是暂存区落后于工作区（提交前整体重新暂存）；第 49、50 条是 `docs/architecture.md` 里随代码移动而失真的行号，已随上面的行号对齐改正。

评审提出、这次没有处理的：

- **「重载前 flush」的时序**（`ui/pdf/PdfViewerScreen.kt` 的 `onDispose` 与新 effect 的先后）只能靠仪器测试证明，JVM 测试只检查源码文本。留给有设备的一轮。
- **测试强度的说明**：几条契约测试检查的是源码文本而不是运行时行为；多数新行为用例在旧代码上无法编译，能证明“修复前会失败”的主要是改过的旧用例和少数契约用例。写在 `docs/maintenance-handover.md`。
- **`release.yml` 的许可门禁在产物上传之后**：收尾时没有处理；2026-12-06 稍后已按 H-47 挪到上传之前，见下面 H-47 一行与 H-22 的 CI 侧。

文档里仍有本轮之前就偏移的行号（写于 2026-12-03 的三份文档：附件匹配契约约 35 处、设备矩阵约 18 处、OAuth Client ID 约 15 处）。它们这次只随代码机械搬动，没有逐处按符号核对；这三份文档的抬头本来就写明行号会变动、以符号检索为准。逐处核对记为交接项。
**2026-12-07（实现 H-48 的检查更新之后）**

同一条门禁命令在实现与文档改动全部完成之后跑的，退出码 0；单元测试这次用 `--rerun` 强制重新执行（门禁之后只写入了这份记录和各文档里的门禁数字，没有再动源码）：

- 2026-12-07 10:26:21 开始，10:37:04 结束（lint 报告生成时间）。最后一处源码改动（10:12:50）早于门禁开始；单元测试结果写入于 10:29:47，release APK（14,059,509 字节）生成于 10:33。
- 单元测试：112 个测试类、926 个用例，0 失败、0 错误、1 跳过（跳过的仍是上面那一条）；`grep -rho '@Test\b' app/src/test | wc -l` 也是 926。相对上一条记录新增 6 个测试类、43 个用例：`AppUpdateCheckerTest` 14 个、`GitHubClientGuardTest` 7 个、`GitHubReleaseParserTest` 5 个、`AppUpdateContractTest` 5 个（这 4 个在 `data/updates/`）、`AppVersionTest` 6 个、`UpdateCheckCopyTest` 6 个，都是新类。中途只跑这 6 个类时失败过 6 个：仓库与仓库名的规则放过了 `..`（URL 构建时会被解析掉，已要求至少含一个字母或数字）、两处契约断言写错、测试里的 POST 缺请求体；都已改正。
- `lintRelease`：0 个错误、24 个警告（另有 2 条 Information），按类别与上一条记录相同；新卡片没有带进新的 `ModifierParameter`。
- 中英资源：各 944 条（比上一条记录多 13 条，都是 H-48 的新文案），逐条同名、同占位符；设置区中文取值的冻结夹具用 `-PrewriteI18nFixtures` 重新生成，差异只有新增的 13 行。
- 写死在主代码里的中文字面量：0 条未说明（1 条 `// not-ui-text`，2 条 `// deferred-ui-text: H-41`）；迁移前的 1059 个中文片段仍然全部能在代码或中文资源里找到原文。
- 随包文本：新构建的 release APK 里 7 个文本文件与仓库源逐字节一致。`PRIVACY.md` 这一轮改了（GitHub 端点与 6.6 节），随包副本按规则重新生成，`AppUpdateContractTest` 会把副本与去掉标题井号的源文本比对。
- 许可核对脚本的用例：`bash scripts/tests/license-check-test.sh` 10 个全部通过。没有新增依赖，`NOTICE` 没有改动。
- 行号引用：代码新增行之后，159 处 `文件:行号` 引用随代码搬动（分布在 9 份文档的 81 行，改后逐行核对只有数字变化）；本轮新写的记录里的引用核对过都在范围内。
- 敏感信息：本机用户名、改名前的包名、本机绝对路径与个人邮箱的扫描没有输出。
- 没有真机、模拟器、真实账号或真实网络验证：卡片没有在设备上看过，也没有向 GitHub 发过真实请求（检查器只对着本地测试服务器跑）；仪器测试只编译，未在设备执行。


### 仓库主人选定方案后的实现（2026-12-06）

仓库主人在问答里逐项选定七项取舍（`docs/decisions.md` H-42～H-47）。其中三项需要改代码或流程，按下表实现；另外四项（H-43、H-44、H-45 与 H-19 的版本号）维持现状，只记录。这些改动由 JVM 单元测试和完整门禁跑过，没有在设备上验证；`release.yml` 没有运行记录。

| 事项 | 状态 | 做了什么 |
|---|---|---|
| H-42 | 已实现（未做真机验证） | 未完成的全量重拉一直挂到重试成功或用户放弃。仓库：`isFullRefetchPending`（`data/zotero/ZoteroSyncRepository.kt:323-330`）要求错误与记录同时成立；普通同步成功时保留错误，并换成不带原因和计数的一句（`:680-702`）；未完成期间的任何一次失败都按全量重拉的失败报告（`:761-784`，文案在 `failureMessage`，`:881-914`）；新增 `abandonPendingFullRefetch`（`:332-351`，接口在 `domain/Contracts.kt:298`），拿到互斥锁后若已无可放弃的记录就返回 false，不写任何行。ViewModel：`fullRefetchPending` 由错误行与记录共同决定（`ui/MainViewModel.kt:985-1003`，判定在 `:3767-3776`）；`abandonFullRefetch`（`:2887-2915`）在清除全部数据进行中或正在同步时直接返回，否则作为可被清除全部数据中止的写入任务执行，只有真的清掉了才提示；失败提示条上的「重试」在失败送达时读取记录，与它那句话一致（`:2852-2858`）。界面：列表错误条在可放弃时改为消息占一行、动作在下一行靠右，两个标签放不下时换行（`ui/list/ItemListPane.kt:810-901`），`ui/MainScreen.kt:718` 只在 `fullRefetchPending` 为真时交出这个动作；侧栏页脚与设置页不变。新增文案各 3 条（`values/strings_data_zotero.xml:59`、`values/strings_sidebar.xml:215`、`values/strings_viewmodel.xml:95` 及对应英文），中文夹具随之重新生成，已有条目没有变化。测试：`ZoteroSyncRepositoryTest` 改 1 条、新增 3 条；`SyncRetryFlowTest` 新增 5 条。边界见上面的边界小节；设备检查 UI-52 ④–⑦。 |
| H-46 | 已实现（未做真机验证） | `ListQueryKey` 加上排序方式（`ui/MainViewModel.kt:159-164`），`displayedList` 把排序后的行与含排序的 key 放在同一个值里（`:1218-1226`），所以换排序与换列表一样回到顶部，再点一次当前排序不滚动。笔记列表不跟随排序，key 里不带排序，不受影响。测试：`ListScrollAnchorTest` 新增 2 条，`ListScrollResetContractTest` 新增 1 条。设备检查 UI-54 ③。 |
| H-47 | 已实现（`release.yml` 无运行记录） | 许可检查挪到产物上传之前（`.github/workflows/release.yml:174-189` 先检查，`:193-199` 通过后才上传）；单元测试报告与 lint 报告原本就带 `if: always()`，保持不变。新增 `ReleaseWorkflowOrderContractTest`（4 条）读流程文件，钉住步骤次序与各步骤的条件；流程文件在本地按 YAML 解析，确认 12 个步骤的次序。没有在 GitHub Actions 上运行过，调整后的流程以第一次真实运行为准。 |
| H-48 | 已实现（未做真机验证；仓库公开且有无预发布的正式 Release 之前查不到内容） | 设置页「版本与更新」卡片：`data/updates/AppUpdateChecker.kt:78-111` 只读 GitHub 的 `releases/latest`（一次匿名 `GET`，不跟随重定向、不带凭据；`GitHubReleasesApi.kt:53-107` 的两道拦截器只放行 GET 并锁定 `api.github.com`），用 `domain/AppVersion.kt:47-61` 比较版本；结果只存在 `MainViewModel.updateCheck`（`ui/MainViewModel.kt:2509-2534`）里，不落盘。新增 6 个测试类 43 个用例（检查器的各种响应、两道拦截、版本比较、文案、读源码的契约）。隐私政策补了 GitHub 端点与 6.6 节，随包副本重新生成 |

这一轮改了 6 个源码文件、6 个字符串文件和 `release.yml`，描述当前代码的 17 份文档里，159 处行号随之搬动（分布在 8 份文档；脚本按 git 的差异逐行对照，只改数字，改后逐行核对过只有数字变化）；引用到被改写代码的 9 处按最终代码手工对上。`docs/oauth-client-id.md` 里指向登录函数的两处（此前就已偏移）按符号改正，其余本轮之前就偏移的行号仍是交接项。

### 公开准备：历史压缩（2026-12-06）

仓库主人决定不改名、把仓库历史压成一个提交，转公开由本人操作。

- 压缩后的 `main` 只有一个根提交，替换远端原有的 12 个提交（2026-12-04 至 2026-12-06，作者与提交者都是 `lionelsy <44608444+Lionelsy@users.noreply.github.com>`）。压缩后的文件树与压缩前的工作区逐字节相同。
- 压缩的原因：远端的第一个提交（2026-12-04 的导入基线）文件树还是改名前的包路径，141 个文件的路径里带本机用户名；下一个提交才改掉。旧真名与旧邮箱只在本地的 `archive/pre-public` 分支上（2026-12-03 的 7 个提交），从未推送。
- 压缩之前的历史留在本地分支 `archive/private-main`（远端原有的 12 个提交，加改写文档的 1 个提交）与 `archive/pre-public`，两个分支都设成了不可推送，不要推送。
- 为压缩改写的文档共 17 份：`CHANGELOG.md`、`CONTRIBUTING.md`、`README.md`、`README.en.md`、`SECURITY.md`、`NOTICE` 及随包副本、`docs/architecture.md`、`docs/decisions.md`、`docs/maintenance-handover.md`、`docs/onboarding-test-plan.md`、`docs/quality-backlog.md`、`docs/releasing.md`、`docs/device-matrix.md`、`docs/release/channel-preflight.md`、`docs/release/candidate-freeze.md`、`docs/release/fresh-account-script.md`。
  - 40 处引用了压缩后不再存在的提交（其中本清单的基准信息一行和 2026-12-04 评审发现里的 7 行只换了提交短号、完整 SHA 与运行编号，其余内容没有回写）。描述当前状态的 CI 记录不再列提交号和运行编号，改为“压缩之前的运行不在仓库里，当前提交以 GitHub Actions 为准”；带日期的记录（NOTICE 及随包副本、设备矩阵、候选冻结记录、首次账号脚本）里写出的提交短号换成文字描述，免得仓库公开后凭短号打开仍留在 GitHub 上的旧提交。只在本地存档分支上、从未推送的提交短号保持原样，它们在远端解析不到。
  - “仓库是私有的”改成不依赖可见性的说法；2026-12-05 的渠道预检里是作为当天核对到的事实保留的。
  - `docs/decisions.md` 的 H-02（补充）一行记下不改名的决定。
- 压缩之前 `check.yml` 在远端运行 9 次，全部通过（最后一次 2026-12-06）。这些运行记录指向已不在仓库里的提交，转公开之前应删除；压缩后的提交在 GitHub Actions 上的结果以 `gh run list --workflow check.yml` 为准。
- 强推不会让 GitHub 立刻丢掉被改写的提交：在 GitHub 清理之前，凭完整 SHA 仍可能打开它们（能看到的只有改名前的包路径，没有真名和邮箱）。要彻底清掉，需要联系 GitHub Support，或删掉远端仓库后用同名重建再推送。

## 统计

去重后共 **47 条**（原始 53 条，合并掉 6 条，见「合并记录」）。

| 复核状态（去重后） | 数量 | 严重度（去重后） | 数量 |
|---|---|---|---|
| 已确认 | 13 | high | 1 |
| 未确认 | 1 | medium | 13 |
| 未复核 | 33 | low | 33 |

- 原始 53 条：high 1 / medium 13 / low 39；已确认 13 / 未确认 1 / 未复核 39。
- 「已确认」= 独立复核通过；「未确认」= 复核未通过（1 条，见「存疑」）；「未复核」= 严重度为 low、没有安排独立复核。
- 合并条目的严重度与复核状态按主编号计；被并入条目的原严重度与状态在该条目内单独注明。

## 合并记录

不同方向报了同一根因的合并为一条，保留全部编号；其余条目即使涉及同一文件，只要是不同问题就保持独立。

| 合并后主编号 | 并入的编号 | 共同根因（材料依据） |
|---|---|---|
| detail-settings-3 | lifecycle-6、shell-3 | 选中项被删除、移入回收站或清库后，`ui/detail/ItemDetailPane.kt:176-191` 对「已选中但聚合为 null」一律渲染 DetailLoadingPane，`_selectedItemKey` 不跟随清除 |
| lifecycle-1 | reader-2 | `ui/pdf/PdfViewerScreen.kt:660-689` 对每个新 renderer 都落回 `initialPage`；lifecycle-1 的复核员注明「同一根因还会影响阅读器内『重新下载』路径」 |
| onedrive-7 | lifecycle-5 | `.part` 只在同一 key 的 Graph 下载里清扫且要求超过 10 分钟（`data/onedrive/OneDriveFileManager.kt:1395-1411`、`:2135`、`:2574`），缓存统计与 LRU 淘汰都排除 `.part` |
| onedrive-8 | reader-4 | `resolveSafMirrorFile`（`data/onedrive/OneDriveFileManager.kt:1502-1676`）全程不发布 `DownloadState.Downloading` |
| reader-5 | detail-settings-8 | `openNoteByKey`（`ui/MainViewModel.kt:1317-1332`）每次直接 launch，没有加载态，也不取消上一次读取 |

## 分区说明

- **首发前必须处理**：全部已确认的 high（1 条）。已确认的 medium 里没有会让核心流程（配置 Key → 同步 → 登录 OneDrive → 打开 PDF 或笔记）走不通的：12 条 medium 的复核意见都写明了不升 high 的理由（不丢数据或数据可恢复、无崩溃、无越权或凭据问题），因此全部归入「首发前建议处理」。其中 detail-settings-2（详情页重复点击使下载从 0 重来）和 onedrive-3（本地镜像覆盖缓存副本）发生在「打开 PDF」路径上，但按材料单次点击或点一次「重新下载」后仍能打开，复核意见也没有把它们判为走不通。
- **首发前建议处理**：其余已确认的 medium（12 条）。
- **可延后**：已确认的 low（0 条）与未复核的 low（33 条）。
- **存疑**：复核未通过的条目（1 条，reader-1），附复核员的理由。

## 各方向阅读范围与未覆盖范围（原样保留）

各方向读过的文件数相加为 311（按方向分别计数）。

### 同步数据正确性（读过 25 个文件）

- 未运行任何 Gradle 测试或构建（按约束），所有结论来自静态阅读；测试当前是否通过未知。
- 大库内存：每批 50 条的响应体 String + JsonElement 树 + 实体的堆峰值，以及强制全量末尾 rebuildFtsIndex()（LibraryDao.kt:1400-1413）一次性装载全部条目摘要（每条≤8000 字符）、全部标签、全部笔记正文（每条≤32000 码点）的占用，需要真机 + 真实 6000 条以上文库测量。代码上每批对象数有界（50 条/100 条），但单条笔记体积无上限（只在落库前截断到 1MB，ZoteroJsonParser.kt:573-588），50 条带大图的笔记落在同一批时是否会 OOM 无法从代码判断。
- 「论文优先」预取（fetchTopItems，ZoteroSyncRepository.kt:963-1016）只在生产构造器启用（:115）；在 app/src/test 与 app/src/androidTest 中 grep `topFirstEnabled|items/top|getTopItems|TOP_FIRST` 无任何命中，docs/architecture.md 也未提及——其分页、请求序列与中断后的表现没有测试，也未在真机验证。静态阅读：它与正式批次走同一个 persistSyncBatchAndMaintainDerivedState、不推进水位、/deleted 先于它执行，没发现会留下与正式数据不一致内容的路径。
- sync-3 的前提（回收站父条目的子项载荷不带 deleted）来自 Zotero 客户端与 dataserver 源码，未抓真实 Web API 响应确认。曾用一条只读 GET 探测本机 Zotero 本地接口（localhost:23119/api/users/0/items/trash，只看 itemType/deleted/numChildren 字段，临时文件已删除），返回的 8 条回收站条目都没有子项，无法直接观察。
- 永久删除父条目时子条目是否都出现在 /deleted：从 Zotero 客户端 item.js _eraseData（子项逐个 erase()）和 dataserver model/ClassicDataObjects.inc.php:524-585（子项递归删除并逐个写 syncDeleteLogKeys）看是完整的，未用真实账号验证；通过 Web API 直接删除附件时其批注是否进删除日志未确认。
- 进程被杀/取消下 Room 嵌套 @Transaction 的实际回滚（批次 + FTS + 附件标记在一个事务内，LibraryDao.kt:1315-1339）只做了代码确认；data/db 下的 DAO 测试用的是内存假 DAO（CursorWindowGuardedLibraryDao），没有在真实 SQLite 上验证，也未做真机杀进程验证。
- /deleted 返回的 tags、searches 被忽略（ZoteroSyncRepository.kt:786-800 只用 collections 与 items）：dataserver 删除标签时会给关联条目升版本（model/ClassicDataObjects.inc.php:542-552），条目标签会随版本列表更新，因此未作为问题上报；未在真实同步中验证。
- 子条目改父（API PATCH parentItem）后，旧父条目的 FTS 笔记文本与三个附件标记不会刷新（LibraryDao.kt:1334-1337 只刷新新父条目）。Zotero 自带界面未找到直接改父的入口，合并重复项时主条目自身版本也会升从而被刷新，触发面很窄，未列入 findings；需要确认是否有插件/脚本会改 parentItem 才能判断是否值得修。
- 切换 Zotero 账号与「清除全部数据」只做了代码核对：clearAllLibraryData（LibraryDao.kt:1471-1482）在一个事务里先删 item_fts 再删其余 8 张表，Key 验证发现 userId 变化时调用它并清 parseFailureCounts、WAL checkpoint 与 PDF 缓存（ZoteroSyncRepository.kt:816-822），配置备份导入也处理了换号（MainViewModel.kt:2426-2438）；Keystore 降级、清除中途进程被杀等场景未在真机验证。
- 强制全量末尾 rebuildFtsIndex/refreshAllItemAttachmentFlags 在低端机上的耗时与前台服务占用未测量。

### OneDrive 与附件（读过 31 个文件）

- 未运行任何 Gradle/测试（任务约束禁止），所以 testCoverage 字段只是静态核对的测试名与用例意图，不代表测试通过或失败。
- 真实 Graph 行为无法验证：文件名含 % # + & 等字符、NFD/NFC 混排、Zotero 文件名含 OneDrive 非法字符时的实际响应。静态核对编码器（OneDrivePathEncoder）与匹配器（AttachmentNameMatcher）与契约一致，未发现缺陷；不做空白折叠、全角半角折叠导致的“存在但判为不匹配”是契约明文约定，未当作问题。
- SAF 提供方差异只能靠真机：COLUMN_SIZE 缺失或为 0 的提供方会被 sizeBytes <= 0 过滤成 NO_CANDIDATES（契约 §13.3 待决）；COLUMN_LAST_MODIFIED 不可靠时的重复复制；openInputStream/read 长时间阻塞时无法中断（只能在块间检查取消）。
- SAF 根目录全量扫描的性能未测量：每个附件要对所选目录做一次 queryChildDocuments 找 KEY 目录（OneDriveFileManager.kt:1540），storage 下有数千 KEY 目录时单次打开与整组预取的耗时需要设备数据。
- .part 残留在设备上的实际占用只确认了代码路径，未测量。
- truncateUtf8PreservingExtension（OneDriveGraphClient.kt:203-221）按 UTF-16 单元迭代，超长且含 emoji/扩展区汉字的文件名可能在代理对中间截断；在 JVM 内部命名自洽，是否会在 canonicalPath 或文件系统层造成不一致未在设备上验证。
- OneDriveAuthManager.kt（1236 行）未通读，只核对了 getValidAccessToken/forceRefreshAccessToken 的单飞互斥（:596-599）与下载链路里的 401 重试；该方向未发现重复下载或丢进度，401/403 都发生在写字节之前，瞬断重试整文件重放是契约 P9 的既定行为。
- UI 层（MainScreen/ItemDetailPane/LibrarySidebar）只沿调用链读了与下载状态、离线徽标、预取进度相关的片段，未完整审阅。
- 契约文档 §10.1 已登记的已知差距（Graph 优先模式下 SAF 的 NoMatch 原因未合并进最终消息、“手动指定”未实现）未重复报告。

### 凭据与安全边界（读过 39 个文件）

- 未执行任何 Gradle/单元/仪器测试（约束禁止，且本机无 JDK：`java -version` 报 Unable to locate a Java Runtime，kotlinc 也不存在）。文中的“测试覆盖”只表示读过测试代码，未确认其当前通过。
- 正则与状态机的验证是替代检查：SecretRedactor/CrashSanitizer 与 NoteWebView 清洗器的行为用 Python `re` 逐条复刻运行（`/opt/anaconda3/bin/python3 -I -`，stdin 脚本），导入缺陷用 Python 状态机模拟；都不是对 Kotlin 代码本身的执行，Java 与 Python 正则的边缘差异未排除。
- Keystore 瞬态失败的后果未验证：initStores 首次失败即删除整个加密容器后重建（AppPreferences.kt:1144-1166），运行时任何一次解密/加密异常都会立即销毁磁盘容器与主密钥并切到空的内存存储（:454-472），即一次故障就丢失全部 Zotero Key 与 OneDrive 登录。真实设备上是否存在瞬态触发条件、SecretStoreInstrumentedTest 是否通过，只能靠真机或故障注入确认（CHANGELOG 称 3 个仪器测试类从未在设备上执行）。
- 笔记清洗层存在缺口，但被外层挡住，未作为问题上报：Python 复刻显示，紧跟在带引号属性值后、无空白分隔的属性可绕过 sanitizeTagSegment，例如 `<a title=\"x\"href=\"javascript:…\">`、`<img title=\"x\"src=\"https://…\">`、`<a href=\"https://a\"onclick=\"…\">`（INLINE_EVENT/HREF/SRC/DANGEROUS_ATTR 的 lookbehind 要求前置空白或 /，NoteWebView.kt:880-896）。它们是否造成实际影响取决于 javaScriptEnabled=false（:206）、CSP（:1302）、blockNetworkLoads（:211-212）与 shouldInterceptRequest（:237-248）在真机 WebView 上的效果，本次未在设备上验证。
- Android WebView 的平台行为未实测：对 mailto:/javascript: 等非 http scheme 是否回调 shouldOverrideUrlLoading、hasGesture() 的取值、data: 主帧请求形态，以及 1 MiB 上限内的 data:image（NoteWebView.kt:539）是否可用解码炸弹触发 OOM。
- Microsoft 侧行为无法确认：token 响应的 scope 是否会带上历史已同意的写权限（决定“重新登录”能否收窄），以及消费者账号预签名下载 URL 的鉴权参数名——我记忆中是 authkey，未验证，而 SecretRedactor 的查询参数名单（SecretRedactor.kt:44-46）不含它。代码里没有发现下载 URL 进入任何日志或消息的路径，所以没有上报。
- 崩溃脱敏的两个设计缺口未发现可达路径，未上报：extraSecretsProvider 只提供 Zotero Key 与刷新令牌（ZoteroOdApp.kt:76-78），非 JWT 且无标签的 access token 不在显式名单；recordNonFatal（SafeCrashRecorder.kt:205-217）不传 extraSecrets，但结果只留在内存，getRecentNonFatals 在主代码中没有调用方。
- 系统 logcat 是否记录 `START … dat=zoterood://oauth/callback?code=…`（自定义 scheme 回调的平台级行为）未验证。
- OAuth 浏览器回跳与粘贴回调在真实浏览器和厂商 ROM 上的行为（architecture.md §8.3 已列为设备项）未覆盖；只读了 OAuthBrowserLauncher 与相关纯函数测试。
- app/src/androidTest 下 3 个测试类只读了 SecretStoreInstrumentedTest 的方法名，MigrationInstrumentedTest 与 OnboardingSmokeTest 未读，均未执行。

### 清除数据、竞态与进程生命周期（读过 35 个文件）

- 未运行任何 Gradle、测试或设备命令（按要求禁止）：Activity 重建、前台服务通知、Android 15 dataSync 超时（onTimeout 路径只读了代码，未在 API 35 设备上触发 6 小时上限）、进程被杀、SAF 授权释放后的已打开输入流等行为全部是静态代码推断，没有 adb 或模拟器验证。
- MainViewModel 无法在 JVM 测试中实例化（项目没有 Robolectric），所以清除编排、Service 生命周期和重建路径没有任何自动化覆盖可参考，本方向的竞态结论都无法用现有测试复核。
- 冷启动首帧被 Keystore 阻塞的实际耗时没有量化（见 startup-1）。
- startForegroundService() 后在 onStartCommand() 之前 stopService() 的崩溃窗口：我核对了 AOSP Android 15 的 ActiveServices.java（bringDownServiceLocked 在 fgRequired 仍为 true 且 r.app != null 时发送 SERVICE_FOREGROUND_CRASH_MSG），本仓库里 SyncController.start 的完成回调和 cancel() 会在这之前调用 stopService，但需要同步在 binder 投递完成的毫秒级窗口内结束，我没有找到可达的触发路径，因此没有列为问题。
- ClearAllWriters.stopAll 的 5 秒 join 超时之后仍可能有一次凭据写入：fetchAndPersistKeyInfo（ZoteroSyncRepository.kt:816-828）在不可中断的 libraryDao.clearAllLibraryData() 事务之后无条件写 prefs，:820-821 的 runCatching 还会吞掉 CancellationException。需要“切换账号的 Key 验证与清除全部数据同时进行、且事务超过约 5–9 秒”才会发生，本轮没有构造可控挂起点验证，未列为问题。
- 换 Client ID 并保存后，设置页仍显示旧的 OneDrive 账号为已连接，直到下一次调用鉴权接口被 syncClientBindingLocked() 清掉；这一 UI 层影响没有进一步核实，未列为问题。
- 折叠屏展开/折叠时 density 是否变化（若变化则 Activity 仍会重建并触发 lifecycle-2）没有在任何设备上确认；docs/device-matrix.md:417 也写明深色主题和系统字体未验证。
- 清除全部数据的最长等待时间没有实测：join 每个写入方最多 5 秒、下载与预取各最多 10 秒、OAuth 换码要等到阻塞调用返回（token 30 秒超时，/me 继承 60 秒读超时），期间界面被“正在清除”锁住。
- WebView 数据目录、cacheDir、last_crash.txt 是否应纳入“清除全部数据”没有盘点：last_crash.txt 不清除是 docs/clear-all-inventory.md H-C1 的待定产品决策，未作为问题报告；external_preview 位于 pdf_cache 内会被 clearAllCache 一并删除，这一点已核对。
- 进程被杀后同步中断没有持久化的“已中断”标记，也不自动续传：docs/architecture.md §7 已把它写成已知约束（从水位继续、由用户再次触发），未作为问题报告。
- 同步批次的 upsert 与本地阅读状态保留逻辑（LibraryDao 持久化细节）、OAuth 回调与 PKCE 的安全属性不在本方向范围内，未审。

### PDF 与笔记阅读（读过 34 个文件）

- 本轮按约束没有运行 Gradle/Docker，也没有真机或模拟器：app/src/test 下的 PDF 与笔记测试只读了源码确认覆盖范围，没有执行，不给出通过/失败结论。
- 需要真机、无法从代码确认的：PDF 缩放后单指越界滚动的手感（代码方向正确：手指上移 → dispatchRawDelta 为负 → 列表下翻，且这条路径没有惯性移交）；首帧与滚动卡顿；内存峰值；TalkBack 的实际朗读顺序与焦点落点。
- 笔记「第一次快速滑动、WebView 高度回填、侧栏开合后的宽度变化」：内联 WebView 预览路径（isCompactPreview = true）在生产代码里已无调用点，详情页改为 Compose 纯文本预览（ItemDetailPane.kt:1887-1906），这几项已经没有可复现的运行路径，也没有做设备验证。
- 特别大的 PDF：Android 14 及以下平台的 PdfRenderer 会把整个文件载入原生内存，应用侧没有体积守卫（只会把失败归类为「无法打开此 PDF」并提供外部打开）；这是平台行为，未在设备上验证大文件的打开结果。
- 1–4 MiB 之间的笔记在主线程 `remember` 里做多遍正则清洗（NoteWebView.kt:115-122、:1086-1097）的实际耗时未测，没有作为性能问题报告。
- 外部阅读器：阅读器内「用外部阅读器打开」传入的是当前会话文件（PdfViewerScreen.kt:1012、:903 → MainScreen.kt:1121-1128），缓存文件经 FileProvider 直接共享、身份正确；但本地镜像文件会暂存为 `pdf_cache/external_preview/<文件名>`，同名覆盖并删除其它暂存（ExternalPdfOpener.kt:115-133），第三方阅读器对同一 URI 被改写或删除的行为无法确认。
- 分屏笔记在切换附件后回到第一条并收起正文：`PdfSplitPaneStateTest.selectionIsScopedToItemAndAttachment` 把按（条目，附件）记忆选择固定为设计，未作为问题报告。
- 评审文档里属于下载/缓存、布局断点、设置页等其它方向的条目（如 #5 相近文件名匹配、#6 本地 PDF 入口、#7 详情短暂可操作、#9 离线徽标）没有逐条核实，只顺带确认附件匹配已有 docs/attachment-match-contract.md 的严格名称规则。
- ItemListPane.kt 内部未读，列表笔记行打开全屏阅读器只核对了 MainScreen.kt:713-722 的接线。

### 主界面、列表与尺寸适配（读过 31 个文件）

- 真机验证全部缺失：本环境无设备、无 adb，按约束也未运行 Gradle。横竖屏、折叠展开、平板三栏的实际渲染，TalkBack 的实际朗读与焦点顺序，200% 字号的截断，IME 遮挡都只做了源码层判断（docs/device-matrix.md 自身也标记全部用例 notCovered）。
- 铰链与折叠姿态：app/build.gradle.kts:158 声明了 androidx.window:window:1.3.0，但 `grep -rn` WindowInfoTracker/FoldingFeature 在 app/src/main/java 无命中，布局只按窗口宽度分档，没有任何铰链避让逻辑；铰链是否压住内容无法从代码判断，需要折叠屏真机。
- 横屏手机加键盘：ItemListPane.kt:175-181 的根 Column 用 imePadding 收缩，按 360dp 高的横屏窗口估算，键盘弹起后列表可视区不足一张卡片，详情栏（无 imePadding）下半部被键盘盖住；Gboard 是否进入全屏提取模式也无法从代码确认，需要真机测量。
- 搜索按键的查询次数只能从代码推出，未在真机计数：每次按键 0 次 SQL（只改 StateFlow，MainViewModel.kt:1269-1271），停顿 250ms 后生效一次（ListFlowTiming.kt:17,31-35），文献视图跑 FTS 与 LIKE 两条查询（MainViewModel.kt:2864-2888），笔记视图一条（:893-904）。
- 同步期间列表刷新频率同样只到代码层：列表行、侧栏计数、分组、标签、笔记摘要经 coalesceDuringSync，同步运行时 sample(500ms)，下发给 Compose 最多每秒 2 次（ListFlowTiming.kt:20,47-52，MainViewModel.kt:3095-3096），但 SQL 仍随每批写入各跑一次；搜索结果与详情聚合不在采样范围（MainViewModel.kt:807-813,920-945）。是否造成可感知卡顿需要真机测量。
- 对比度：按 Color.kt 的源色值用 WCAG 公式静态计算（python，非项目文件），列表与侧栏用到的文字/背景对均不低于 4.5:1（最接近的是浅色双语徽标 4.56:1、浅色离线徽标 4.76:1），搜索胶囊与标签芯片的半透明叠加也算过（5.38:1、5.52:1）；未覆盖全部半透明叠加、禁用态和真机取色。
- 高对比度主题变体仍无生产调用（Theme.kt:126-136 的 highContrast 默认 false，MainActivity.kt:81 未传），review 该条仍成立，但基础配色静态对比度达标，未作为问题报告。
- 200% 字号下的列表标题固定 2 行（ItemListPane.kt:925），按字宽估算只能显示约 40 个字符，行高并不受限；属于取舍，未真机确认，未作为问题报告。
- 列表查询失败时的界面：Room 抛异常时 rawFilteredItems 的 catch 发一次性 snackbar「文献列表加载失败，请重新打开 App」并给空列表（MainViewModel.kt:814-818），界面随后显示普通的空文库文案（ItemListPane.kt:300-308）。无法在真机制造该失败，未验证实际呈现，未列为问题。
- 两栏分支的抽屉手势仍是默认开启（MainScreen.kt:925-926 未传 gesturesEnabled），是否与阅读器翻页手势冲突需要真机确认。
- 从详情返回列表后的 TalkBack 焦点位置：MainScreen 只对阅读器关闭做了焦点归还，Compact 的列表与详情切换（MainScreen.kt:984-1000）没有对应处理，实际落点需真机确认。
- review 中属于其他方向的条目（PDF 分屏笔记选择丢失、笔记 WebView 触摸与语言、附件切换、下载与缓存）未核实。
- 测试覆盖只来自阅读测试源码与用例名：除 AdaptiveLayoutPolicyTest、ScrollRestoreContractTest、ListLoadGateTest 全文及 ListOrderingTest、P04QueryListContractTest、OnboardingSmokeTest 的片段外，其余测试只 grep 了用例名，未读正文，也未运行。
- （已核实、不属于未覆盖，供对照）review 中本方向已不再成立的条目：839→840dp 三栏详情骤窄（MainScreen.kt:188-240，AdaptiveLayoutPolicyTest）；顶栏/搜索框固定高度（ItemListPane.kt:393,418）；详情顶栏窄栏不换行（MainScreen.kt:173-176，ItemDetailPane.kt:952-978）；换文献时可操作上一篇（MainScreen.kt:769-773，ItemDetailPane.kt:176-191）；全屏阅读层不清焦点/无无障碍边界（MainScreen.kt:385-428,859-868,1231-1255）；下载取消按钮 36dp（MainScreen.kt:1309-1315）；PDF 占位页码对比度（Theme.kt:186-195）；笔记搜索只搜摘要（LibraryDao.kt:492-493，MainViewModel.kt:893-904）；首启引导把动作推远与本地文件夹按钮去向（FirstRunGuideCard.kt:119-128,593-617）；笔记摘要未采样（MainViewModel.kt:874）；翻页写 lastReadAt（MainViewModel.kt:424-433）。仍成立并已报告的：选中态无语义（a11y-selected-1）、已删除/失败的详情反馈（detail-state-1）。

### 详情页与设置页（读过 32 个文件）

- 按约束未运行 Gradle、Docker 或任何测试，也未连接真机或模拟器；所有结论只来自源码阅读与只读 grep。第 5、6 条的宽度是按 dp/sp 推算，未经真机量取。
- 未能在设备上确认：详情页首滑手感（内联 WebView 预览已改为 Compose 文本，ItemDetailPane.kt:1872-1933）、75 条以上笔记“全部展开”的帧耗时与内存、全屏笔记在组合期间执行 buildEditorialNoteHtml 清洗的主线程开销（NoteWebView.kt:115-122，上限 1,048,576 字符）。
- 直接文件路径的本地镜像（非 SAF）下“已离线”与“清除离线缓存”不一致：MainViewModel.kt:2798-2802 会把镜像文件计入离线集合，而 PdfCacheManager.removeAttachmentCache（317-372）只删 pdf_cache 内的文件并返回 false，界面会先显示“已离线”再提示“这个 PDF 没有离线缓存”。当前设置页只能通过 SAF 选择器写入 content:// 路径（SettingsScreen.kt:418-426），应用尚未公开发布（CHANGELOG.md），没有找到可达入口，因此未作为问题报告。
- TalkBack 朗读顺序、200% 字号、深色模式对比度未在设备上验证。
- OAuth 登录回调、SAF 授权失效、真实的 OneDrive 下载与取消需要真实账号和设备，未验证。
- 评审文档中本方向的其余条目（#1、#2、#3、#7、#8、#9、48dp 触控目标、隐私政策入口、笔记 WebView 语言与字号跟随系统）经源码核对已不存在，但没有在真机复测；docs/architecture.md:420 称隐私政策没有可达入口，这一句已过时（SettingsScreen.kt:1978 可打开，assets/privacy_policy.txt 与 PRIVACY.md 只差 Markdown 标题标记），属文档滞后，未作为问题报告。

### 测试与文档可信度（读过 84 个文件）

- 按约束没有运行 Gradle 或 Docker：未复跑单元测试，也未编译 androidTest。563/0/0/1 的结论来自既有 XML（生成于 2026-12-04 20:23，早于 20:27 的改名提交）；类数与 @Test 数同当前源码一致，但不能证明与 HEAD 完全相同。
- 无法确认 GitHub runner 上 unreadableFileIsNotOffline 是否真的执行（check 工作流不上传测试报告）；Docker 下具体是哪一条 assume 失败也未实测（报告里 <skipped/> 没有消息），只能由容器以 root 运行推断。
- androidTest 三个类从未在设备或模拟器上运行：Room MigrationTestHelper 在 validateDroppedTables=true 下对 FTS4 影子表是否通过、SecretStoreInstrumentedTest 与 OnboardingSmokeTest 同进程运行时的相互影响、Compose 节点查找是否命中，只能靠设备确认；静态核对只到符号可解析。
- release.yml 从未运行（gh run list --workflow release.yml 为空）：其许可校验与上传步骤的实际行为未验证。我只在本地执行了等价的 cmp（五组均一致）、unzip -Z1 与 tag 解析的 sed 管道（返回 1.0.1），并确认所用 actions 的 major 版本存在。
- Android 13+ 未申请通知权限时前台服务通知不显示：依据官方文档与代码（没有运行时申请），未在真机确认。
- 恒真断言与重复测试只做了模式扫描（assertTrue(true)、assertEquals(a, a)、无断言用例、完全相同的方法体），没有做变异测试；UiCopyTest、SyncCopyTest 等对运行时文案的 40 余处中文 contains 断言未纳入“字符串资源化会失败”的统计，因为它们不读源码，但改文案本身同样会让它们失败。
- docs/ 下其余文件（decisions.md、dependency-audit.md、device-matrix.md、maintenance-handover.md、toolchain-next.md、attachment-match-contract.md、clear-all-inventory.md、oauth-client-id.md、docs/reviews/、docs/release/ 中除 candidate-freeze.md 与 fresh-account-script.md 的个别行外）只做了关键字 grep，未逐句核对；scripts/device-smoke.sh 与 scripts/upgrade-rehearsal.sh 只 grep 了运行入口，未审内容。
- NOTICE 的依赖与许可证清单（82 个坐标、各 POM 许可）是否与当前依赖图一致未核对，需要 Gradle 依赖报告与 POM 抓取。
- PRIVACY.md 其余章节（崩溃脱敏细节、清除全部数据的范围、SAF 与 FileProvider 行为等）与实现的一致性未逐条验证。
- docs/releasing.md 里 Docker 下无法使用仓库外 keystore 的限制（§5.3 第 6 条）与 README“构建统一走 Docker”加“本地签名 release”的组合是否让 README 的签名路径不可达，只读了配置代码，未实际构建验证。（2026-12-05 更新：README.md「构建与产物」、README.en.md §7、CONTRIBUTING.md 与 docs/architecture.md §9 已写明走 Docker 目前做不出本地签名的 release 包；打通方式登记为 `docs/decisions.md` 的 H-25，仍未实际构建验证。）

# 首发前必须处理

已确认的 high 共 1 条；已确认的 medium 中没有会让核心流程（配置 Key → 同步 → 登录 OneDrive → 打开 PDF 或笔记）走不通的条目。

### detail-settings-1

- 严重度 / 复核状态 / 涉及文件：**high** / 已确认 / `ui/settings/SettingsScreen.kt:3044`（导入确认框文案）、`:3156-3161`（成功提示弹出）、`:727`（更换 Key 输入框）；`ui/MainViewModel.kt:2399`、`:2428-2438`（importConfigBackup 的跨账号清库）、`:2162-2172`；`data/db/LibraryDao.kt:1472-1482`（clearAllLibraryData）；`data/zotero/ZoteroSyncRepository.kt:816-822`（更换 Key 的账号切换清库）；`ZoteroOdApp.kt:184`；`data/backup/ConfigBackup.kt:81`（summary 文案）
- 现象与后果：导入另一个 Zotero 账号的备份会清空本地文库、已读标记、阅读位置和已下载 PDF，但导入确认框写明“不会被删除”，成功提示还写“本地文库与 PDF 未被修改”；把 Key 换成另一账号的同样清库且完全没有提示。用户照提示确认后，会不可逆地丢掉上一个账号的全部本地阅读状态。
- 证据摘要：
  - 1) SettingsScreen.kt:3044 导入确认框原文：“导入会覆盖当前的 Zotero Key、OneDrive 登录和阅读偏好；本地文库、笔记、阅读进度与已下载 PDF 不会被删除。”
  - 2) 调用链：ConfigBackupCard「解密并导入」→ MainViewModel.importConfigBackup（MainViewModel.kt:2399）→ 2428-2438：`val zoteroAccountChanged = restoresZotero && !previousUserId.isNullOrEmpty() && previousUserId != incomingUserId; if (zoteroAccountChanged) { libraryDao.clearAllLibraryData(); deps.prefs.parseFailureCounts = emptyMap(); deps.pdfCache.clearAllCache() }`。
  - 3) LibraryDao.kt:1472-1482 的 clearAllLibraryData 依次删除 annotations/attachments/notes/item_tags/item_collections/items/collections/sync_state，isRead、lastReadAt、lastReadPage 随行删除；本应用对 Zotero 只读，这些状态无法从服务器恢复。
  - 4) 成功后 ConfigBackup.kt:81 的 summary 返回“已恢复…；本地文库与 PDF 未被修改”，经 SettingsScreen.kt:3156-3161 的 onFeedback 弹出。
  - 5) 更换 Key 路径：ZoteroSyncRepository.kt:816-822 `if (!previousUserId.isNullOrEmpty() && previousUserId != keyInfo.userId) { libraryDao.clearAllLibraryData() …; onAccountSwitched?.invoke() }`，ZoteroOdApp.kt:184 `onAccountSwitched = { pdfCache.clearAllCache() }`；SettingsScreen.kt:727 只有“更换 Zotero API Key”输入框，MainViewModel.kt:2162-2172 成功只提示“Zotero 已连接:…”。
  - 6) 在 app/src/main/java 与 res/values 中 grep “切换账号/更换账号/清空本地文库/会删除本地”没有面向用户的提示。
  - 7) 只在备份或 Key 属于不同 Zotero 账号时触发。
- 建议修法：解密后先比较 userId，不同则先弹确认并列出会删除的内容，确认后再清库；对话框和 summary 文案按是否跨账号如实表述。更换 Key 检测到不同 userId 时同样先确认。
  - 复核员补充：导入路径的 userId 只有解密后才可知，需要把目前“解密+应用”一体的 importConfigBackup 拆成“解密并比较 → 跨账号则二次确认 → 应用”两步。
- 如何验证：需真机：用账号 A 同步若干文献并打开几篇 PDF 产生进度；用账号 B 的安装导出加密备份；在 A 的安装里“导入加密备份”，核对对话框文字后输入密码确认；观察提示“本地文库与 PDF 未被修改”，随后列表为空、离线缓存为 0；填回 A 的 Key 并同步，确认已读标记和阅读位置全部丢失。
- 现有测试覆盖：无。ViewModel 的跨账号导入分支没有测试；`data/zotero/ZoteroSyncRepositoryTest.kt:852` validateAndSaveApiKey_waitsForInFlightSync_andClearsCacheOnAccountSwitch 只覆盖换 Key 路径在仓库层的清库，`data/backup/ConfigBackupTest.kt` 只覆盖编解码与 apply，不断言任何提示文案。
- 复核意见：复核确认，同意 high。依据：属于“不可逆数据丢失”——已读标记与阅读位置是项目自己定义的“local-only user state”（`data/db/AppDatabase.kt:158-159`），唯一副本就在被 DELETE 的行里，应用对 Zotero 只发 GET，无法从服务器找回，也没有任何导出途径；而且确认框明确写下“不会被删除”、成功提示写“未被修改”，等于在反向承诺下让用户放弃唯一一次知情同意的机会，比单纯漏提示更重。需要如实标注的边界：①只在跨账号时触发，单账号用户的主路径（重装/换机恢复自己的备份）不受影响；②不可逆部分仅限阅读状态，条目/笔记/批注/PDF 本身可重新同步和下载，不是文献或笔记丢失；③清库本身是正确且被测试固化的设计（防止两个账号数据混在一起），缺陷在于缺少事前确认和文案失实。综合看落在 high 区间的下沿，但不建议降为 medium：损失不可恢复、UI 明确承诺了相反结果、换 Key 路径连一句提示都没有。
- 关联条目：security-1（同在 importConfigBackup 路径上，修导入流程时一并处理）；detail-settings-3（跨账号导入与换 Key 清库时选中项没有重置）。

# 首发前建议处理

其余已确认的 medium，共 12 条。

### sync-1

- 严重度 / 复核状态 / 涉及文件：**medium** / 已确认 / `data/zotero/ZoteroSyncRepository.kt:414`（每批检查点的计算）；同文件 `:246`、`:296`、`:324`、`:358`、`:411-421`、`:504-507`、`:617-618`、`:733-734`、`:540-549`；`ui/MainViewModel.kt:2198`、`:2238-2248`、`:2987-3001`；`domain/Contracts.kt:177`；`ui/list/ItemListPane.kt:730-732`；`ui/sidebar/LibrarySidebar.kt:118-121`；`docs/architecture.md §3.6`
- 现象与后果：设置里的「重新拉取全部」中途中断后，只要 App 进程被杀过一次，错误条上的「重试」就变成一次增量同步：还没重拉到的那大半文库不会被重新读取，却以「文库已是最新」收尾；失败提示里的「进度已保存」对全量重拉也不成立。
- 证据摘要：
  - 1) ZoteroSyncRepository.kt:246 isFullSync 只由 forceFullSync 或水位为 0 决定；:296/:324/:358 强制全量时三项 since=0。
  - 2) :411-421 每批检查点 = maxOf(floorLibraryVersion, min(下一批首版本-1, ceiling))：处理版本低于原水位的 key 时检查点恒等于原水位，全量重拉的进度从不写进 sync_state（:504-507）。
  - 3) :617-618 失败文案「同步未完成，已完成 x/y，进度已保存」，对全量重拉并不属实——进程内重试也是从 since=0 重来。
  - 4) 进程内重试保持全量：MainViewModel.kt:2198 记录 lastRequestedFullSync，:2238-2248 retryFailedSync → nextSyncRetryMode(:2993-3001)。进程死后 syncProgress 重建为空（Contracts.kt:177 默认值）、lastRequestedFullSync=null，nextSyncRetryMode 落到 else → 增量；MainViewModel.kt:2987-2991 的注释和 docs/architecture.md §3.6 都把它记为已知限制。
  - 5) 持久错误条在重启后仍提供重试：ItemListPane.kt:730-732、LibrarySidebar.kt:118-121（读 sync_state.lastError）。
  - 6) 退化后的增量运行 since=原水位，只请求 collections/deleted/versions，run.totalCount=0，completionMessage(:733-734) 返回「文库已是最新」，:540-549 把 lastError 清空。调用链：错误条重试 → MainViewModel.retryFailedSync → SyncController.start(forceFullSync=false) → performSyncLocked → 仅 3 个请求即 COMPLETED。
- 建议修法：在 sync_state（或 prefs）持久化「上一次请求的是强制全量且未完成」，失败后重试继续以 forceFullSync=true 运行，成功后再清除；同时把全量重拉的失败文案改成「重新拉取尚未完成，重试会从头开始」。
  - 复核员补充：落地时需同步修改 SyncRetryFlowTest.kt:102-103，因为该用例当前把「无证据→增量」锁成了预期。
- 如何验证：只能靠设备复现：设置 → 重新拉取全部；中途开飞行模式让同步失败；从最近任务划掉 App；重开后点列表顶部错误条的「重试」。当前实现的表现是几秒内结束并提示「文库已是最新」，抓包/日志只有 collections、deleted、versions 三个请求，没有任何 itemKey 批次。
- 现有测试覆盖：`data/zotero/ZoteroSyncRepositoryTest.kt`：syncLibrary_forceFullSyncRepairsItemBelowWatermarkAfterInterruptedFullPull（只覆盖同一实例内的重试）；`ui/SyncRetryFlowTest.kt`：retryAfterFailedFullPullRunsAnotherFullPull、retryIsNeverBroaderThanTheFailedRequestWhenNoAttemptWasObserved（只测纯函数 nextSyncRetryMode，并把「无证据 → 增量」固化为预期，未覆盖进程被杀后全量进度丢失的后果）。
- 复核意见：复核确认，同意 medium。不是 high：没有数据丢失/错乱、崩溃、越权或凭据泄露——本地库只是保留了触发修复前的旧状态，水位没有被错误推进。也不应降为 low：这是用户显式发起的修复动作被静默降级，随后以「已是最新」报告成功并清掉唯一的未完成信号（lastError），入口又是最自然的「重试」，并与 MainScreen.kt:580/668-669 注释声明的设计意图直接相悖。拉低严重度的事实是：需要手动少见操作 + 中途失败 + 进程被杀 + 走错误条重试四者叠加，可在设置里重新点「重新拉取全部」恢复，且代码与文档已如实记为已知限制。

### onedrive-1

- 严重度 / 复核状态 / 涉及文件：**medium** / 已确认 / `data/onedrive/PdfCacheManager.kt:519`（分组预取循环直接调用 ensureCachedAttachment）；同文件 `:516-553`、`:546-552`、`:570-583`；`data/onedrive/OneDriveFileManager.kt:1089`、`:2025`、`:2027`；`data/onedrive/OneDriveAuthManager.kt:634-646`；`ui/MainViewModel.kt:1571-1581`、`:2055`、`:407-413`、`:2923-2940`；`ui/sidebar/LibrarySidebar.kt:631-636`
- 现象与后果：只配置了本地文件夹（未登录 OneDrive）时，分组预取遇到第一个本地没有的 PDF 就把它当成 OneDrive 鉴权失败并中止整批，剩下没尝试的附件全部计为“失败”，用户既缓存不完整个分组，还会被引去配置 OneDrive。
- 证据摘要：
  - 1) PdfCacheManager.kt:516-553 的循环直接调用 fileService.ensureCachedAttachment(attachment)（:519），遇到 OneDriveAuthException 即 break（:546-552），未尝试的附件在 :570-583 落入 else -> failed++。
  - 2) 阅读路径在“仅本地”时走的是另一入口：MainViewModel.kt:1571-1581 localOnly = !hasOneDriveSource() && hasLocalFolderSource() 时调用 manager.ensureLocalMirrorAttachment；预取没有这个分支。
  - 3) ensureCachedAttachment 在镜像未命中、缓存未命中后进入 downloadFromOneDriveLocked（OneDriveFileManager.kt:1089），第一步就是 authService.getValidAccessToken()（:2025），未配置时返回 OneDriveAuthException(not_configured)（OneDriveAuthManager.kt:634-646），并把该附件状态置为 Failed“尚未配置 OneDrive…”（:2027）。
  - 4) 入口条件允许仅本地：MainViewModel.kt:2055 isOneDriveOrMirrorConfigured()；侧栏预取按钮对所有分组常驻（LibrarySidebar.kt:631-636）。
  - 5) 结果文案 MainViewModel.kt:407-413“失败 ${report.failed} 个”；available==0 时走 showAttachmentFailure("离线缓存失败")，因 not_configured 给出“去设置(OneDrive)”动作（:2923-2940）。
- 建议修法：预取在没有 OneDrive 来源时改走 ensureLocalMirrorAttachment（或给 ensureCachedAttachment 加“仅本地”参数）；本地缺失按单个附件计 failed 后继续下一个，不要 break。
- 如何验证：真机：只授权一个 SAF 文件夹、不登录 OneDrive。分组里放两篇 PDF，本地 storage 下只保留文件名排序靠后的那篇的 KEY 目录。对分组点“离线缓存”。当前表现：只缓存了 1 篇就停，snackbar 为“离线可用 1 个…；失败 1 个”，详情里另一篇显示 OneDrive 未配置的失败横幅；若本地一篇都没有，则提示“离线缓存失败：尚未配置 OneDrive…”并带“去设置”。
- 现有测试覆盖：无。PdfCacheManagerTest.prefetchCollection_shortCircuitsImmediatelyWhenOneDriveNotConfigured（`data/onedrive/PdfCacheManagerTest.kt:165`）只锁定“每个附件都返回鉴权失败时立即停止”，没有“本地文件夹已连接 + 部分缺失”的用例。
- 复核意见：复核确认。同意 medium。理由：这是正式支持的配置（本地 SAF、不登录 OneDrive）下，分组离线缓存这一核心功能不可用——在第一篇本地缺失的 PDF 处确定性中止，其后本地已有的也缓存不到，且给出误导性指引（让有意不用 OneDrive 的用户去配置 OneDrive）。但不属于 high：没有用户数据丢失或错乱（SAF 只读，LRU 淘汰是既有设计），没有崩溃，没有越权或凭据泄露（未配置时 0 次网络请求）。也不应降到 low：功能对这类用户实质失效且无测试覆盖，仅能靠逐篇手动打开绕行。

### onedrive-2

- 严重度 / 复核状态 / 涉及文件：**medium** / 已确认 / `data/onedrive/OneDriveFileManager.kt:2342`（下载提交时写 lastOpenedAt）；同文件 `:1047-1057`、`:1649-1655`、`:2365-2371`、`:1659-1665`、`:606-609`；同文件内的 PdfCacheEvictor：`:783`、`:841-855`；`data/db/LibraryDao.kt:741-748`、`:364-377`；`data/onedrive/PdfCacheManager.kt:557-562`；`ui/MainViewModel.kt:1818-1824`；`util/ExternalPdfOpener.kt:97-100`
- 现象与后果：预取把每个下载或命中的文件的 lastOpenedAt 都写成当前时间，让从未打开过的预取文件在 LRU 中比用户真正读过的文件“更新”；缓存超限时先被删的是用户读过但当前没开着的 PDF，正在阅读的那份在淘汰量较大时也会被删，用户离线时反而打不开自己最近在读的文献。
- 证据摘要：
  - 1) 预取复用 ensureCachedAttachment：缓存命中分支 :1047-1057 写 updateAttachmentLastOpened(safeKey, now) / updateAttachmentCache(lastOpenedAt = now)；下载提交 :2342-2348 同样写 lastOpenedAt = now；SAF 暂存 :1649-1655 亦然。
  - 2) 淘汰顺序：PdfCacheEvictor.evictWithOutcome 取 getCachedAttachmentsOrderByLru()（:783），DAO 为 ORDER BY lastOpenedAt ASC（LibraryDao.kt:741-748），:841-855 从最旧开始删，只跳过 protectedAttachmentKey。
  - 3) 循环内的提交后淘汰 evictAfterCommit(protectedAttachmentKey = safeKey)（:2365-2371；SAF 路径 :1659-1665）只保护刚下载的 key，不保护阅读器当前附件；只有预取收尾那次全量淘汰才传入阅读器的 key（PdfCacheManager.kt:557-562）。
  - 4) 提交后淘汰距上次 ≥2 秒就会执行（:606-609），缓存满后基本每次提交都会淘汰。
  - 5) 翻页会刷新当前文件的 lastOpenedAt（MainViewModel.kt:1818-1824 → LibraryDao.updateReadProgress），所以当前文件只在淘汰量较大时被波及，读过但未打开的文件没有任何刷新。
  - 6) 次要后果：“已缓存离线”列表按 MAX(a.lastOpenedAt) DESC 排序（LibraryDao.kt:364-377），预取后顺序变成预取顺序。
  - 7) 被删后阅读器靠已打开的 fd 仍能显示，但外部打开经 ExternalPdfOpener.kt:97-100 的 exists() 检查失败，提示“PDF 文件无法读取”。
- 建议修法：预取命中/下载不更新 lastOpenedAt（另记 cachedAt，淘汰时从未打开过的先淘汰），并让循环内的提交后淘汰同时保护阅读器当前附件的 key。
- 如何验证：真机：缓存上限设为 500 MB；先打开 3 篇 PDF 后关闭阅读器，确认列表显示“已离线”；对一个总大小超过上限的分组点“离线缓存”。当前表现：完成后这 3 篇不再“已离线”，从未打开过的预取文件保持“已离线”，snackbar 显示“已按缓存上限淘汰 N 个”。若预取期间停留在阅读器里翻看之前打开的那篇，等淘汰量足够大后点“外部打开”，会提示“PDF 文件无法读取”。
- 现有测试覆盖：部分。PrefetchAccountingTest.reportCountsOnlyFilesStillUsableAfterFinalEviction（`data/onedrive/PrefetchAccountingTest.kt:53`）只断言淘汰数量，fixture 里没有“预取前已读过的缓存”；PdfCacheManagerTest.evictIfNeeded_evictsLeastRecentlyOpenedFilesFirst_untilWithinLimit（`data/onedrive/PdfCacheManagerTest.kt:85`）只锁定 LRU 顺序本身。没有用例覆盖“预取写入 lastOpenedAt”或“循环内淘汰保护阅读器当前 key”。
- 复核意见：复核确认。同意 medium。够不上 high：被删的只是可重新下载的缓存副本，标注、笔记、阅读进度都在数据库里，没有用户数据丢失或错乱；没有崩溃（外部打开失败是以 snackbar 提示的 FileNotFoundException）；不涉及越权或凭据。也不该降到 low：出问题的正是“为离线做准备而预取”这个核心场景——用户真正读过、已离线的文件被静默淘汰且不在提示计数里（四(b)），在线时可重新下载补救，离线时打不开；阅读中的文件也可能被从磁盘删掉，导致“外部打开”报“PDF 文件无法读取”。触发条件是缓存上限不是“不限”且预取的分组树（含子分组）总量超过上限：选 500MB 时几百篇就够，默认 2GB 需要很大的分组；阅读中文件被删还要求上次翻页之后又提交了约一个上限的下载量。属于条件明确、可恢复、但后果可感知的功能缺陷，medium 恰当。

### onedrive-3

- 严重度 / 复核状态 / 涉及文件：**medium** / 已确认 / `data/onedrive/OneDriveFileManager.kt:1584`（SAF 命中后的 alreadyFresh 判断与覆盖）；同文件 `:1004-1089`、`:1584-1590`、`:1592-1633`、`:1622`、`:1649-1655`、`:2342-2348`；`ui/MainViewModel.kt:1952-1966`、`:1571-1581`
- 现象与后果：同时配置本地文件夹与 OneDrive 时，只要本地文件与缓存副本的大小/修改时间/MD5 不一致，SAF 路径就把缓存里的完好副本整份覆盖成本地文件且不校验内容；本地镜像过期或残缺时好的缓存被换成旧版或坏文件，“重新下载”修好的副本在下一次普通打开时又被覆盖回去，用户每次打开都得再点一次重新下载并再下一遍整文件。
- 证据摘要：
  - 1) 执行顺序固定为 本地镜像 → 缓存 → Graph（:1004-1089）。
  - 2) SAF 命中后 :1584-1590 的 alreadyFresh 只比较 targetFile.length() == matchedDoc.sizeBytes、mtime 以及（仅针对已有副本的）MD5；不满足就 :1592-1633 从 SAF 复制并 atomicMoveFile(partFile, targetFile) 原地替换同名缓存文件，复制后只检查 length() > 0（:1622），不与 matchedDoc.sizeBytes 或 MD5 核对，随后 :1649-1655 把 DB 指针写回该文件。
  - 3) redownloadAttachment（MainViewModel.kt:1952-1966，注释声明目的就是绕过本地残缺文件）成功后只写回 remoteETag = driveItem.eTag（:2342-2348），没有任何“此后优先用远端”的记录；下次 openAttachmentInReader → resolveAttachmentFile（:1571-1581，OneDrive 已配置时不是 localOnly）→ ensureCachedAttachment 仍先走 SAF。
  - 4) 所以本地文件大小不等于 OneDrive 副本大小时 alreadyFresh 为 false，好的副本被本地文件替换。
- 建议修法：SAF 暂存复制后核对 partFile.length() == matchedDoc.sizeBytes（有 MD5 时再核对 MD5），不一致则不替换已有副本并给出原因；redownloadAttachment 成功后记录“用户指定远端”的标记或远端 ETag/大小，标记失效前的解析跳过本地镜像。
- 如何验证：只能靠设备。真机同时登录 OneDrive 并授权 SAF 文件夹；让本地 storage/<KEY>/ 里的 PDF 是旧版或被截断（大小与 OneDrive 不同）。打开该文献显示本地旧版/损坏；点“重新下载”恢复正常；关闭阅读器再次打开，又变回本地旧版/损坏。反向验证：本地暂无该 KEY 时先缓存一份完好的 OneDrive 副本，再往本地放一个更小、mtime 更新的同名文件，重新打开后缓存副本被替换。
- 现有测试覆盖：无。P02RegressionContractTest.redownloadReachesOneDriveWhenBothSourcesAreConfigured（`ui/P02RegressionContractTest.kt:79`）只是源码字符串断言“重新下载先调 OneDrive”，不覆盖之后的普通打开；SAF 暂存需要 ContentResolver，JVM 测试只覆盖 selectBestSafChild* 纯函数（OneDriveFileManagerAttachmentMatchTest）。
- 复核意见：复核确认。同意 medium，不建议升 high，也不建议降 low。不升 high：被替换的是 `files/pdf_cache/<KEY>/` 下可重新下载的派生缓存，用户数据（SAF 原件、OneDrive 原件、文库、批注、阅读进度）不受影响；阅读器对坏文件走错误面板而不是崩溃；不涉及越权或凭据。按“high 只用于数据丢失或错乱、崩溃、越权、凭据泄露”的口径不够。不降 low：触发配置是文档支持的正式路径（README.md:14 的 "A + B"）。App 自己把“重新下载”作为坏文件的首选恢复动作（`ui/pdf/PdfReaderLogic.kt:691-701`、MainViewModel.kt:1952-1955），而该恢复只维持一个会话，之后每次打开都回退并要求整份重下，流量和时间重复消耗；旧版场景下还会无提示地展示过期内容。问题会持续到用户修好镜像或在设置里取消本地文件夹为止。定性：这是既定优先级（镜像优先）之下缺少“覆盖前校验”和“重新下载结果粘性”的功能性缺口，medium 恰当。本结论基于代码阅读，真机复现未执行。

### security-1

- 严重度 / 复核状态 / 涉及文件：**medium** / 已确认 / `ui/MainViewModel.kt:2444-2448`（importConfigBackup 的调用顺序）；`data/onedrive/OneDriveAuthManager.kt:810-812`、`:787-793`、`:848-857`、`:605-626`、`:863-885`、`:868-870`、`:148-153`；`data/backup/ConfigBackup.kt:178-183`、`:73-82`；`domain/Contracts.kt:332-338`；`data/prefs/AppPreferences.kt:925`；`ui/settings/SettingsScreen.kt:3044`
- 现象与后果：导入配置备份后，OneDrive 认证管理器仍绑定导入前的 Client ID，同进程内第一次用 Graph 时就把刚恢复的刷新令牌与账号信息清空并提示“应用 ID 已更改”——换机/重装/清除全部数据后从备份恢复 OneDrive 登录实际不生效，用户仍要重新登录。
- 证据摘要：
  - 1) 调用链：MainViewModel.importConfigBackup 在 :2444 先调 `deps.oneDriveAuth.signOut()`，:2446 调 `ConfigBackupManager.apply(deps.prefs, payload)`，:2448 只调 `refreshAccountStateFromPrefs()`（OneDriveAuthManager.kt:810-812 仅重读 _accountState，不更新 Client ID 绑定；Contracts.kt:332-338 对它的约定也只有刷新账号缓存）。
  - 2) `signOut()`（OneDriveAuthManager.kt:787-793）走 `clearSessionLocked()`（:848-857），其 finally 执行 `boundClientId = effectiveClientIdLocked(); clientIdBindingKnown = true`，即绑定到导入前的 Client ID——全新安装时为 null，清除全部数据后也为 null（clearAllSecrets 在 AppPreferences.kt:925 删除 KEY_ONEDRIVE_CLIENT_ID）。随后 apply 在 ConfigBackup.kt:178-183 写入备份里的 clientId 与 refreshToken。
  - 3) 同进程内第一次取令牌（getAccessTokenInternal，OneDriveAuthManager.kt:605-626）调用 syncClientBindingLocked()（:863-885）：`clientIdBindingKnown && clientIdsMatch(boundClientId, configured)` 不成立、hasSessionMaterialLocked() 为真、clientIdBindingKnown 为真，落到 `clearSessionLocked(); return true`，快照为 null，返回 `OneDriveAuthException("OneDrive 授权应用 ID 已更改，请前往「设置」重新登录 OneDrive", oauthError = "client_id_changed")`，刚导入的刷新令牌/邮箱/显示名被清空。只有导入时设备已保存与备份相同的 Client ID 才走快速路径（:868-870）。
  - 4) 此前界面由 readAccountStateFromPrefs 显示“已连接”，导入对话框承诺“导入会覆盖当前的 Zotero Key、OneDrive 登录和阅读偏好”（SettingsScreen.kt:3044），摘要为“已恢复…OneDrive 登录”（ConfigBackup.kt:73-82）。
  - 5) 按代码推断，导入后若先杀进程再打开则可用（init 在 :148-153 把绑定重新指向当前配置的 ID）。
  - 6) 复核方式（原方向）：用 Python 按 Kotlin 逐行复刻绑定状态机，模拟四种导入前状态（命令 `/opt/anaconda3/bin/python3 -I -`，stdin 脚本）——全新安装、清除全部数据后、设备配置了另一个 Client ID 这三种首次取令牌都返回 client_id_changed 且 refresh/email 被清空，设备已存同一 Client ID 时正常；这是模拟，不是执行 Kotlin 代码。
- 建议修法：导入写入凭据后让认证管理器重新绑定：例如让 refreshAccountStateFromPrefs()（或新增一个 adoptRestoredSession()）在 pkceLock 内把 boundClientId 重置为当前配置的 Client ID、clientIdBindingKnown 置真并递增 sessionGeneration；并补一条“导入后首次 getValidAccessToken 会发 /token 请求”的回归测试。
  - 复核员提醒：如果把重绑逻辑直接放进 refreshAccountStateFromPrefs()，将来任何在“设置页改了 Client ID”之后调用它的路径都会让旧令牌被归到新 ID 下；目前它只有导入这一处调用(MainViewModel.kt:2448)，但新增独立的 adoptRestoredSession() 更不容易被误用。
- 如何验证：真机：全新安装（或先“清除全部数据”）→ 设置 → 导入加密备份（其中带 OneDrive 登录，且其 Client ID 与设备当前保存的不同或设备尚未保存）→ 设置页显示已连接；不重启 App，直接打开一篇未缓存的 PDF 或对分组点离线缓存 → 出现“OneDrive 授权应用 ID 已更改，请前往「设置」重新登录 OneDrive”，账号变为未登录。对照：导入后先杀掉进程再打开，PDF 下载正常。JVM 侧可用 MockWebServer 写回归：OneDriveAuthManager(prefs).signOut() → ConfigBackupManager.apply(prefs, payload) → getValidAccessToken()，断言发出了 /token 请求。
- 现有测试覆盖：无。ConfigBackupTest.kt 的 apply_restoresCredentialsAndDropsTheOldAccessToken（:60）只断言 prefs 层的值；`grep -rn "importConfigBackup\|refreshAccountStateFromPrefs" app/src/test` 无命中，没有测试在导入后调用 OneDriveAuthManager 取令牌。
- 复核意见：复核确认。同意 medium。理由：这是备份恢复功能在其主要场景（换机/重装）下的功能性失效，并且先报成功再给一条误导性的错误（用户并没有改过应用 ID），但后果仅限于需要重新登录一次 OneDrive；没有用户数据丢失或错乱、没有崩溃、没有越权、没有凭据泄露（清空发生在网络请求之前，是防泄漏守卫被误触发），够不上 high；也不是纯文案问题，所以不低于 medium。
- 关联条目：detail-settings-1（同在 importConfigBackup 路径上；那条要求把导入拆成“解密并比较 → 确认 → 应用”，重绑逻辑应放在“应用”一步）。

### lifecycle-1（合并：reader-2）

- 严重度 / 复核状态 / 涉及文件：**medium** / 已确认 / `ui/pdf/PdfViewerScreen.kt:660`（`LaunchedEffect(activeRenderer)` 的落点）；同文件 `:496`、`:592-598`、`:660-689`、`:714`、`:716-723`、`:515`、`:1829-1841`；`ui/pdf/EmbeddedPdfReaderBridge.kt:53`；`ui/MainViewModel.kt:1478-1479`、`:1776`、`:1792-1807`、`:1815-1825`、`:1999-2007`；`ui/MainScreen.kt:1150`；`ui/settings/SettingsScreen.kt:314-333`；`app/src/main/AndroidManifest.xml:44`；`MainActivity.kt`；`docs/architecture.md:198`；`docs/device-matrix.md:417`
  - 复核状态说明：复核与 medium 的结论只覆盖下面的触发路径 A（Activity 重建，原 lifecycle-1）。并入的 reader-2 原报 low、未复核；复核员只把触发路径 B 记为同一根因的相邻观察，没有纳入判定。
- 现象与后果：
  - A（Activity 重建）：切换系统深色模式或字体大小时 Activity 被重建，PDF 阅读器重新打开后强制滚回本次打开时的页（session.initialPage）、缩放归位，并在 450ms 后把该页写回数据库：用户当前的阅读位置和已保存的阅读进度都被覆盖。设置页里未保存的输入（Zotero Key、Client ID、粘贴的回调链接）同样被清空。
  - B（阅读器内「重新下载」）：在阅读器里读到靠后的页后点「重新下载」，重载完成会跳回本次会话打开时的那一页，并把这个旧页写回 `lastReadPage`，本会话的阅读位置丢失。
- 证据摘要：
  - A1) AndroidManifest.xml:44 的 configChanges 只声明 orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden，不含 uiMode/density/fontScale/locale，MainActivity.kt 全文没有 onConfigurationChanged，所以深色/字体缩放会重建 Activity（旋转、折叠不重建，docs/architecture.md:198 的说法只对旋转/折叠成立）。
  - A2) 重建时 ViewModel 保留、session 仍在，但 PdfViewerScreen 的 loadState 与缩放是普通 remember（PdfViewerScreen.kt:496、592-598）；新组合重新打开文档后 LaunchedEffect(activeRenderer) 执行 scale = MIN_ZOOM … listState.scrollToItem(targetRow)，目标页取自 initialPage（:660-689），rememberLazyListState 恢复的滚动位置随即被覆盖。
  - A3) initialPage = session.initialPage（EmbeddedPdfReaderBridge.kt:53），只在打开时赋值（MainViewModel.kt:1478-1479）和切换附件时赋值（:1776）；onPdfPageChanged 只更新 activeAttachment.lastReadPage，不改 initialPage（MainViewModel.kt:1796-1807）。
  - A4) 重建后 lastPersistedPage 从 -1 重新开始（PdfViewerScreen.kt:714），去抖 effect 在 450ms 后调用 latestOnPageChanged(currentPageIndex, pageCount)（:716-723），此时 currentPageIndex 已是 initialPage，经 MainViewModel.onPdfPageChanged → libraryDao.updateReadProgress（MainViewModel.kt:1815-1825）把进度覆盖。
  - A5) 设置页输入 zoteroKeyInput/clientIdInput/basePathInput/pastedCallbackUrl 都是 remember（SettingsScreen.kt:314-333）。
  - B1) `redownloadAttachment` 成功分支的注释写着 the session must follow it (keeping the current page)，但只执行 `session.copy(filePath = file.absolutePath, reloadToken = session.reloadToken + 1L)`（MainViewModel.kt:1999-2007），`initialPage` 没有动；`onPdfPageChanged`（:1792-1807）只更新 `activeAttachment.lastReadPage`，从不更新 `session.initialPage`。
  - B2) 阅读器侧 reloadToken 变化 → 重新 open → 新 renderer 就绪 → `LaunchedEffect(activeRenderer)` 在没有 pendingPageTransfer 时用 `initialPage.coerceIn(0, total - 1)` 并 `listState.scrollToItem`（PdfViewerScreen.kt:660-689）；随后 450ms 防抖 effect 发现页码不等于 `lastPersistedPage`，调用 `onPageChanged` 把该页持久化（:716-723）。
  - B3) 入口：阅读器更多菜单「重新下载」（PdfViewerScreen.kt:1829-1841 → MainScreen.kt:1150 `viewModel::redownloadAttachment`），该菜单项只要有回调就显示。从错误覆盖层进入时文档本来就没打开，不受影响。
  - 复核员对同根因的说明：根因是 PdfViewerScreen.kt:660-689 对“每个新 renderer”都用 initialPage。同一根因还会影响阅读器内“重新下载”路径（MainViewModel.kt:2002-2006 只改 filePath/reloadToken，PdfViewerScreen.kt:515 以 reloadToken 为键重开），落点同样是 initialPage 而非当前页——此为相邻观察，未纳入本次判定。
- 建议修法：
  - 原建议（lifecycle-1）：重建恢复时以会话里最新的 activeAttachment.lastReadPage（或单独的“当前页”字段）作为落点，只有全新打开才用 initialPage；同时把 uiMode|density|fontScale|locale 加入 configChanges，设置页输入改用 rememberSaveable。
  - 复核员补充（与原建议的 configChanges 部分有出入，原样保留）：把 uiMode 加入 configChanges 不是干净的修法：res/values-night 的主题资源（窗口背景、内嵌 WebView 等 AndroidView 所用属性）在重建被禁用后不会重载，官方文档也明确“不要用退出重建当捷径”。必要的是：重建恢复时以会话里最新的 activeAttachment.lastReadPage（onPdfPageChanged 与 dispose flush 都在保持它）为落点，仅全新打开用 initialPage；设置页输入改 rememberSaveable。若要连缩放一起保住，还需让该效果能区分“重建恢复”与“全新打开”。
  - 原建议（reader-2）：reload 时同时把 `initialPage` 设为 `session.activeAttachment.lastReadPage`（该值由 onPdfPageChanged 实时维护），或让阅读器在只有 reloadToken 变化时沿用当前 `currentPageIndex`。
- 如何验证：
  - A：只能靠设备验证。打开一篇较长 PDF（例如 60 页），翻到第 40 页并停留 1 秒以上，在下拉通知栏/分屏中切换系统深色模式（或 adb shell "cmd uimode night yes"），再改一次系统字体大小。回到 App：阅读器回到打开时的页码（首次打开即第 1 页）、缩放为 1x。等 1 秒后返回列表并重新打开同一篇：仍从第 1 页开始，说明进度已被覆盖。对照组：旋转屏幕、折叠展开不复现。
  - B：只能靠设备验证：打开一份长 PDF，翻到靠后的页并等 1 秒以上，点「更多操作 → 重新下载」，完成后看页码是否回到打开时的页；退出再进，确认详情页「上次读到」是否也被改掉。
- 现有测试覆盖：
  - A：部分相关但未覆盖该行为：ScrollRestoreContractTest.lazyListStateSaver_roundTripsIndexAndOffset 只验证 LazyListState.Saver 能存取；PdfSplitPaneStateTest.viewerScopesSelectionToTheParentItemAndSavesTheSpreadPreference 只断言源码里存在 rememberSaveable。没有用例断言 Activity 重建后阅读器落到的页码；docs/device-matrix.md:417 写明深色主题、系统字体“本轮未列 case”。
  - B：无。`P02RegressionContractTest.redownloadReachesOneDriveWhenBothSourcesAreConfigured` 只断言来源选择；`PdfAttachmentSwitchDiscardContractTest`、`P04PdfRenderContractTest` 只断言 reloadToken 是 open effect 的 key。
- 复核意见（针对路径 A）：复核确认。同意 medium，属于 medium 偏上。
  - 是否真实：真实存在，无守卫。重建由清单决定；重建后会话保留使阅读器重开；阅读器内 loadState/缩放/lastPersistedPage/pendingPageTransfer 均为普通 remember，`LaunchedEffect(activeRenderer)` 无条件落回 initialPage，而 initialPage 在整个会话内固定不变；写库是无条件 UPDATE。没有测试、文档或配置挡住。
  - 实际后果与报告一致，且范围略宽于“首次打开”。任何一次深色切换/字体缩放/显示密度/语言变化后：(a) 阅读器跳回“本次打开时的起点”——首次打开即第 1 页；已有存档的回到打开时的存档页，丢掉本次会话内读过的页数；从批注跳入的回到批注页；双语切换后回到切换时的页。(b) 缩放归 1x。(c) 落位 450ms 后把该页写回 attachments.lastReadPage，同时把内存会话的 lastReadPage 一并改掉，之后返回列表重开即从该页开始，用户进度被静默覆盖。(d) 设置页未保存输入丢失，但只是未持久化的草稿，已保存配置不受影响。阅读器内没有 TextField，不涉及用户撰写内容（笔记/批注/PDF 文件不受影响）。触发并不冷门：深色模式可在下拉快捷开关里直接切换，也有定时日落自动切换，恰好是晚间阅读的常见时机。
  - 严重度：medium 恰当，不建议升 high。被覆盖的只是单个派生字段（上次读到第几页）和会话内位置/缩放，用户手动翻回去即可恢复，没有用户创作数据丢失、没有崩溃、越权或凭据问题，够不上 high 的门槛；但它不是一过性的界面状态，而是对持久化进度的静默回写，命中“续读”这一阅读器核心功能，且触发条件常见，高于一般的体验瑕疵。

### lifecycle-2

- 严重度 / 复核状态 / 涉及文件：**medium** / 已确认 / `ui/MainViewModel.kt:2529`（clearAllCredentials 用 viewModelScope.launch）；同文件 `:2529-2642`、`:2650-2664`、`:2637-2641`、`:2598-2606`、`:2611-2620`、`:2426-2431`、`:2558`；`data/prefs/AppPreferences.kt:1069-1113`、`:917-935`；`data/zotero/ZoteroSyncRepository.kt:816-822`、`:243-246`、`:358`；`sync/SyncController.kt:13-20`
- 现象与后果：“清除全部数据”的整条擦除链挂在 viewModelScope 且没有落盘的“待清除”标记：Activity 被销毁（Android 11 及以下按返回退出、系统回收后台 Activity）或进程被杀时，擦除在两个步骤之间被静默取消，留下“凭据已清、文库和 PDF 缓存仍在”的半清除状态，没有任何提示或补做。由于 zoteroUserId 先于文库被删，之后保存另一个 Zotero 账号的 Key 不会触发账号切换清理，旧账号条目会和新账号数据混在同一库里。
- 证据摘要：
  - 1) clearAllCredentials() 用 viewModelScope.launch(safeCoroutineHandler) { … }（MainViewModel.kt:2529-2642），步骤之间都是可取消的挂起点，runClearStep 捕获 CancellationException 后重新抛出（:2650-2664），finally 只复位 _isClearingAllData（:2637-2641）；AppPreferences 的全部键（AppPreferences.kt:1069-1113）里没有“清除未完成”标记。
  - 2) 顺序：第 4 步 deps.prefs.clearAllSecrets()（MainViewModel.kt:2598-2606）删除 KEY_ZOTERO_USER_ID（AppPreferences.kt:917-935，:922），第 5 步才清缓存与文库（MainViewModel.kt:2611-2620）。在这两步之间被打断，文库和 sync_state 水位仍在但 zoteroUserId 为空。
  - 3) 账号切换检测只看 prefs：fetchAndPersistKeyInfo 中 previousUserId = prefs.zoteroUserId，为空就不清库（ZoteroSyncRepository.kt:816-822）；是否全量只看水位 floorLibraryVersion == 0L（:243-246），增量 since = floorLibraryVersion（:358），所以换账号后的首次同步按旧账号水位做增量，旧条目也不会被 /deleted 清掉。importConfigBackup 的检测同样要求 previousUserId 非空（MainViewModel.kt:2426-2431）。
  - 4) 对照：同步被特意放进应用级作用域以不随 Activity 取消（SyncController.kt:13-20），清除流程没有同等处理。ComponentActivity 在 ON_DESTROY 时清 ViewModelStore、取消 viewModelScope 属框架行为（lifecycle 2.8.7），本轮未在设备上复现。
- 建议修法：把擦除链放到应用级作用域（与 SyncController 一致，必要时由前台服务托底），开始前同步写入“清除待完成”标记并在下次启动补做；同时先清文库和缓存再删 zoteroUserId，或把文库归属账号写进 sync_state，让切换检测不依赖 prefs。
  - 复核员补充：先清文库与缓存再删 zoteroUserId（或把文库归属账号写进 sync_state），即可独立于作用域问题消除账号混库这一支。
- 如何验证：只能靠设备验证。准备几百条以上的文库和若干已缓存 PDF，进入设置 → 清除全部数据 → 确认；在“正在清除本地数据，请稍候…”期间任选其一：Android 11 及以下直接按返回键退出；在最近任务里划掉 App；开启开发者选项“不保留活动”后按 Home。重新打开：若文库列表/离线缓存仍在而 Zotero Key、OneDrive 登录已清空，即为半清除。此时保存另一个 Zotero 账号的 Key 并同步：不会提示或执行账号切换清理，旧账号条目与新账号条目同时存在。
- 现有测试覆盖：无。ClearAllDataFlowTest 只覆盖构建块（clearStopsAndJoinsEveryRegisteredWriterBeforeWipingAllWriteTargets、lateOAuthCodeExchange_cannotWriteTokensProfileOrAccountState_afterClearAll、gatedDownload_cannotRecreateCacheFileOrPointer_afterClearAllCache、clearGenerationMarksEveryPreClearOrInFlightResultStale），其中擦除被建模为瞬时完成；没有用例覆盖擦除中途被取消、进程死亡，或 zoteroUserId 与文库的删除顺序。MainViewModel 无法在 JVM 测试中实例化（同文件 :45-49 的说明）。
- 复核意见：复核确认。同意 medium。
  - 不应升 high：没有数据丢失（凭据按用户要求先删，本地文库是只读镜像且原样保留）；无崩溃、越权、凭据泄露。“错乱”只在条件叠加时出现：用户在确认清除后的数秒窗口内离开 App 或进程被杀，且恰好停在“凭据已清、文库未清”之间，之后还登录了另一个账号。后果仅限本机显示，用户可再用一次同一入口恢复。
  - 不宜降 low：这是用户明确确认的隐私性删除操作，静默未完成后没有任何提示或补做；残留状态会让账号切换守卫失效，造成持续性“既混又缺”的文库；项目已为同步做了应用级作用域（SyncController.kt:11-21），这里是同类缺口；零测试覆盖。
  - 触发面比报告写的窄：返回退出仅 API 26–30 且需连按两次返回；Android 12 及以上依赖进程被杀。概率低，但非纯理论。
  - 复核员更正两处表述（上面的证据与验证步骤保留原文）：①KEY_ZOTERO_USER_ID 的删除在 AppPreferences.kt:921 而非 :922；②“直接按返回键退出”应为“连按两次返回”。

### shell-1

- 严重度 / 复核状态 / 涉及文件：**medium** / 已确认 / `ui/MainScreen.kt:333`（itemListState 只在根部创建一次）、`:725`、`:499-505`；`ui/list/ItemListPane.kt:312-324`、`:691-698`；`ui/MainViewModel.kt:1192-1200`、`:1269-1271`、`:807-813`
- 现象与后果：所有文献筛选和搜索共用同一个列表滚动状态，切换分组/标签/未读等筛选或输入搜索后，新列表沿用上一个列表的滚动下标：用户看到的不是新列表的开头，而是中段，或贴着底部的最后几条（默认「最近添加」排序下就是最旧的几条）。
- 证据摘要：
  - 1) MainScreen.kt:333 `val itemListState = rememberLazyListState()` 在根部只创建一次，:725 传给 ItemListPane；ItemListPane.kt:312-324 所有用文献列表共用这一个 `LazyColumn(state = itemListState)`，key 为 item_<key>。
  - 2) 切换列表的入口都不动滚动位置：selectFilter（MainViewModel.kt:1192-1200）、updateSearchQuery（:1269-1271）、搜索生效后的 flatMapLatest（:807-813）。
  - 3) grep `scrollToItem|animateScrollToItem|requestScrollToItem` 在 list/sidebar/MainActivity 只命中详情的 detailListState.scrollToItem(0)（MainScreen.kt:499-505）。
  - 4) Compose foundation 1.7.6（compose-bom 2024.12.01，版本已从 BOM pom 核对）的调用链：LazyList.kt:298-303 每次测量先调 `state.updateScrollPositionIfTheFirstItemWasMoved(itemProvider, state.firstVisibleItemIndex)`；LazyLayoutItemProvider.kt:91-92 注释 `fallback to the previous index if we don't know the new index of the item` 后 `return lastKnownIndex`，即旧首项不在新列表时下标原样保留；LazyListMeasure.kt:126-131 `if (currentFirstItemIndex >= itemsCount) { currentFirstItemIndex = itemsCount - 1; currentFirstItemScrollOffset = 0 }`；:231-258 `we didn't fill the whole viewport ... lets try to scroll back` 从最后一项向前填满视口。
  - 5) 所以：下标在新列表范围内就停在同一位置，超出就停在列表末尾；只有结果不满一屏时才看似正常。
- 建议修法：在 MainScreen 根部用 LaunchedEffect(activeFilter, appliedSearchQuery) 在筛选或搜索词变化时调用 itemListState.scrollToItem(0)（旋转/折叠不改变这两个键，现有的跨布局保留不受影响）；笔记列表的 noteListState 对搜索同理。
- 如何验证：只能真机验证。文库不少于 100 条：在「全部文献」下滑 3 屏以上，打开抽屉点一个约 15 条的分组，预期从第 1 条开始；按代码会显示贴底的最后约 6 条，最新添加的几条藏在上方。回到「全部文献」再下滑两屏后搜索一个命中约 10–60 条的词，结果同样不从第一条开始。
- 现有测试覆盖：无。`ui/ScrollRestoreContractTest.kt` 的 lazyListStateSaver_roundTripsIndexAndOffset 只固定 index+offset 的保存/恢复（用于布局切换），没有任何筛选或搜索切换后滚动位置的用例。
- 复核意见：复核确认。同意 medium。理由：这是主路径（切换分组/标签/未读与搜索是文献列表的核心导航）上的确定性错误行为——只要用户此前滚动超过约一屏就必然出现；对小分组的误导性较强（看起来该分组只有那几条最旧的文献，最新添加的藏在上方），搜索结果同样看不到最新命中的几条。但它是可自行恢复的导航/展示问题：往上滑即可看到开头，面包屑处显示的总数（`ItemListPane.kt:691-698`）也能提示还有更多条目；不涉及数据丢失或错乱、崩溃、越权、凭据泄露，因此不到 high。也不宜降为 low，因为它不是边角或纯外观问题，而是核心列表在常见操作后展示错误区段。报告对后果与触发条件的描述与我在代码上核实到的一致，仅“约 6 条”为未测量的估计值；另有一个报告未写的同根因后果（清除搜索后落在全文库的任意中间位置），不改变分级。
- 关联条目：shell-8（进程回收后筛选回到默认但滚动位置被恢复，落在「全部文献」中段）。

### detail-settings-2

- 严重度 / 复核状态 / 涉及文件：**medium** / 已确认 / `ui/detail/ItemDetailPane.kt:827`（单 PDF 顶栏按钮）、`:821-828`、`:891-944`、`:1354`、`:274-280`、`:597-608`；`ui/MainViewModel.kt:1381-1395`、`:1430-1449`、`:1528-1543`、`:1616-1621`、`:1405-1428`、`:341-359`（ReaderRequestCoordinator.begin）；`data/onedrive/OneDriveFileManager.kt:1223-1243`、`:2390-2402`；`docs/architecture.md §4.4`
- 现象与后果：顶栏“阅读 PDF / 继续读”和多 PDF 选择菜单在该附件下载进行中仍可点击，再点一次会取消正在进行的下载并从 0 字节重新开始。顶栏不显示进度，进度条在首屏之外的附件卡片上，用户因看不到反馈而重复点击时，大文件在慢网下可能一直下不完。
  - 复核员建议把“首屏之外”和“一直下不完”两处措辞改成条件性表述（原文保留）。
- 证据摘要：
  - 1) ItemDetailPane.kt:821-828 单 PDF 顶栏按钮 `.clickable { onQuickReadPdf(onlyPdf) }` 没有 enabled 门控；891-944 的选择菜单项即使 statusLabel 为“下载中”，onClick 仍是 `onQuickReadPdf(entry.attachment)`。同一附件的卡片则用 `.clickable(enabled = !isDownloading, …)`（1354）禁用。
  - 2) 调用链：openPdf（274-280）→ MainViewModel.openAttachmentInReader（1381-1395，只校验选中 key 与 PDF 来源）→ 私有 openAttachmentInReader（1430-1449）→ beginReaderRequest（1528-1543）：`readerCoordinator.currentRequest()?.let { previous -> deps.oneDriveFiles.cancelDownload(previous.attachmentKey) }`，对相同 attachmentKey 不去重；ReaderRequestCoordinator.begin（MainViewModel.kt:341-359）总是新建请求并作废旧的。
  - 3) OneDriveFileManager.cancelDownload（1223-1243）取消在途下载并把状态置 Idle，2390-2402 取消时 `cleanupFileQuietly(partFile)`；docs/architecture.md §4.4 写明不使用 Range 续传，所以新请求从 0 字节开始。
  - 4) 对比 switch 路径 MainViewModel.kt:1616-1621 对“同一目标下载中”的重复点击直接 return。批注卡片“定位”（ItemDetailPane.kt:597-608 → MainViewModel.kt:1405-1428）走同一入口。
- 建议修法：该附件已有在途打开请求时忽略重复点击（与 switch 路径的去重一致），下载期间把顶栏按钮和对应菜单项禁用或显示“下载中”，并在按钮附近给出进度。
- 如何验证：需真机：选一篇未缓存的大 PDF，在弱网或限速下点顶栏“阅读 PDF”，等卡片进度到约一半再点一次同一按钮，观察进度条回到 0 重新下载；多 PDF 时在“选择 PDF（N）”里点带“下载中”的那一项同样复现。
- 现有测试覆盖：无针对详情页重复打开同一附件的测试；`ui/ReaderRequestCoordinatorTest.kt:103` retryOfSameTargetGetsANewToken 与 `ui/ReaderRequestCancellationTest.kt:208` beginningARequestAbortsThePreviousDownloadBeforeTakingOwnership 固定的是“新请求总是取消旧下载”的现有契约。
- 复核意见：复核确认。同意 medium。理由：这不是数据丢失/错乱、崩溃、越权或凭据泄露，够不上 high；但也不只是观感问题——详情页的主入口（单 PDF 时是唯一醒目的“阅读 PDF / 继续读”按钮）点击后零反馈，且再点一次会把在途下载作废并从 0 重来，属于主流程上的功能性缺陷，在慢网 + 大文件 + 按钮写着“继续读”的场景下很容易触发，代价是流量和等待时间，重复点击时可导致 PDF 始终打不开。属于 medium 的下沿：没有永久性损害，用户停手后最终仍能下载完成。
- 关联条目：onedrive-6（同一个 cancelDownload 会连带取消该 key 上预取的操作）。

### detail-settings-3（合并：lifecycle-6、shell-3）

- 严重度 / 复核状态 / 涉及文件：**medium** / 已确认 / `ui/detail/ItemDetailPane.kt:181`（currentDetails == null 时渲染 DetailLoadingPane）、`:176-191`、`:2303-2336`；`data/db/LibraryDao.kt:512-514`、`:1080-1081`、`:1351`；`ui/MainViewModel.kt:920-945`、`:926-930`、`:935-937`、`:1197`、`:1205`、`:1209`、`:1242`、`:2158-2172`、`:2431-2438`、`:2525`；`data/zotero/ZoteroSyncRepository.kt:816-822`；`data/zotero/ZoteroApi.kt:54`；`data/zotero/ZoteroJsonParser.kt:453`、`:477`；`ui/MainScreen.kt:963`
  - 复核状态说明：主编号 detail-settings-3 经复核确认为 medium；并入的 lifecycle-6、shell-3 原报 low、未复核，与主编号指向同一处代码（ItemDetailPane.kt:176-191）。lifecycle-6 记的位置是 `ItemDetailPane.kt:188`、`LibraryDao.kt:513-514`、`ItemDetailPane.kt:176-190`、`:2304-2323`，shell-3 记的是 `ItemDetailPane.kt:176-191`、`:2303-2336`、`LibraryDao.kt:512-514`，行号略有出入，原样保留。「主界面、列表与尺寸适配」方向的未覆盖范围里把“已删除/失败的详情反馈”记为 detail-state-1，从描述看对应本条（材料没有明说编号对应关系）。
- 现象与后果：选中的文献被同步删除、移入回收站，或因换账号/导入而清库后，右栏会一直停在“正在加载所选文献… / 上一篇文献的操作已停用”的转圈界面，没有任何“已不存在”的说明；手机单栏态下这个界面没有返回按钮。
  - 来自 shell-3 的补充：详情查询失败（Room 抛异常）时同样停在转圈，也没有“已删除/读不出来”的说明和返回入口。
  - 来自 lifecycle-6 的补充：验证了另一个 Zotero 账号的 Key 导致文库被清空时同样触发。
- 证据摘要：
  - 1) LibraryDao.kt:512-514 `@Query("SELECT * FROM items WHERE `key` = :itemKey AND deleted = 0 AND isTrashed = 0") observeItemCoreDetails`，行被标记删除后发出 null；MainViewModel.kt:920-945 combine 得 `core?.let{…}` 为 null，selectedItemDetails = null。
  - 2) ItemDetailPane.kt:176-191：`if (currentDetails == null) { if (selectedItemKey.isNullOrBlank()) EmptyDetailPane(...) else DetailLoadingPane(modifier); return }`，DetailLoadingPane（2303-2336）只有转圈、“正在加载所选文献…”和“正在读取这篇文献的详情，上一篇文献的操作已停用”，没有返回按钮，也没有“已删除”终态。
  - 3) `_selectedItemKey.value = null` 只出现在 MainViewModel.kt:1197、1205、1209、1242（换筛选/分组/标签）和 2525（清除全部数据）；同步删除、换 Key 清库（ZoteroSyncRepository.kt:818）、跨账号导入清库（MainViewModel.kt:2435）都不清选中。
  - 4) 回收站同样触发：ZoteroApi.kt:54 `includeTrashed = 1`，ZoteroJsonParser.kt:453、477 把 deleted 写成 isTrashed。
  - 5) 补充（shell-3）：selectedItemDetails 在 observeItemCoreDetails 返回 null 时 combine 得到 null（:935-937），查询抛异常时 catch 后 `emit(null)`（:926-930）；同步删除走 `UPDATE items SET deleted = 1`（LibraryDao.kt:1080-1081、:1351）；Compact 下 showCompactDetail 仍为 true（MainScreen.kt:963）。这是 review 第 7 条里「已删除和查询失败各给对应反馈」未做的部分。
  - 6) 补充（lifecycle-6）：Key 验证触发账号切换时执行 libraryDao.clearAllLibraryData()（ZoteroSyncRepository.kt:816-822），validateAndSaveZoteroApiKey 的成功分支（MainViewModel.kt:2158-2172）与 importConfigBackup（:2431-2438）都不重置 _selectedItemKey；对照“清除全部数据”会重置（:2525）。
- 建议修法：选中 key 的详情查询返回 null 时清空选中，或显示“这篇文献已不在文库中”的终态并提供返回；换账号与导入清库时同步清空选中。
  - 来自 shell-3 的补充：查询失败另给重试。
  - 来自 lifecycle-6 的补充：账号切换、导入清库时同步清空 _selectedItemKey 与阅读器会话。
- 如何验证：
  - 需真机：平板或展开态选中一篇文献，在 Zotero 桌面端把它移入回收站，再在 App 里点“立即同步”；列表里该行消失后，右栏持续显示“正在加载所选文献…”。手机上先开始同步再点进该文献，可见同样结果且界面没有返回按钮（系统返回可退出）。
  - lifecycle-6 的验证步骤：双栏设备选中一篇文献让右侧显示详情，然后在 Zotero 桌面端删除它并在 App 内同步；或在选中一篇后到设置里验证另一个 Zotero 账号的 Key。回到列表：详情一直停在“正在加载所选文献…”。
- 现有测试覆盖：无；`ui/DetailAnnotationWiringContractTest.kt:136` detailPaneAndActionsAreGatedByTheSelectedItemKey 与 `ui/DetailSelectionKeyTest.kt` 只固定“加载中”的门控和文案，不覆盖条目已不存在的终态。
  - shell-3：`DetailSelectionKeyTest`（staleAggregateIsSuppressedUntilTheNewKeyArrives 等）只覆盖旧聚合被抑制，不覆盖删除/失败后的终态。
  - lifecycle-6：`DetailAnnotationWiringContractTest`（:167-171）只断言源码里存在 DetailLoadingPane( 和对应文案，没有用例覆盖“选中项被删除后”的状态。
- 复核意见：复核确认。同意 medium，不构成 high；属于 medium 的下沿。不是 high：没有数据丢失或错乱（条目被正确标记、列表正确移除、同步水位正常），没有崩溃、越权或凭据问题，只是 UI 停在错误的终态。不降到 low：这是“假加载”终态而非缺少一条提示——转圈永不结束、文案一直说“正在加载”；回收站、永久删除、换账号/跨账号导入清库三条独立路径都会落入；手机单栏态下没有任何界面内出口；现有测试零覆盖。触发流也不刻意：平板上右栏常驻选中一篇，用户在桌面端把它拖进回收站后点同步即可命中。不到 high 的原因：一步即可恢复——平板点另一行或换筛选，手机系统返回；重启 App 也会清。
- 关联条目：detail-settings-1（跨账号导入与换 Key 清库缺少确认）。

### tests-docs-1

- 严重度 / 复核状态 / 涉及文件：**medium** / 已确认 / `PRIVACY.md:162`（随包副本 `app/src/main/assets/privacy_policy.txt` 同一句；`README.en.md:152`）、`PRIVACY.md:166`；`app/src/main/AndroidManifest.xml:5-9`、`:74-79`；`sync/SyncController.kt:38`；`ui/MainViewModel.kt:2195`；`sync/SyncForegroundService.kt:93-99`、`:102-139`、`:151`；`app/src/main/res/values/strings.xml:7`、`:61`；`ui/settings/SettingsScreen.kt:948`；`README.md:31`、`:195`
- 现象与后果：隐私政策写应用只声明 INTERNET 和 ACCESS_NETWORK_STATE 两个权限、没有后台服务；实际清单声明 5 个权限，每次同步都会启动带常驻通知的 dataSync 前台服务。用户在系统设置和通知栏看到的行为，与设置页“隐私与数据”里读到的政策不一致；设置页还承诺“通知栏会显示进度”，但通知权限从未申请。
- 证据摘要：
  - 1) app/src/main/AndroidManifest.xml:5-9 声明 INTERNET、ACCESS_NETWORK_STATE、FOREGROUND_SERVICE、FOREGROUND_SERVICE_DATA_SYNC、POST_NOTIFICATIONS 共 5 个权限，:74-79 声明 .sync.SyncForegroundService（android:foregroundServiceType="dataSync"）。
  - 2) sync/SyncController.kt:38 在每次同步开始时调用 SyncForegroundService.start(context)（调用点 ui/MainViewModel.kt:2195）；sync/SyncForegroundService.kt:93-99 以 FOREGROUND_SERVICE_TYPE_DATA_SYNC 调 startForeground，:102-139 构建 setOngoing(true) 的进度通知（标题 res/values/strings.xml:7）。
  - 3) PRIVACY.md:162 写“应用只声明 INTERNET 和 ACCESS_NETWORK_STATE 两个 Android 权限”，:166 写“应用没有后台定时同步、后台上传或常驻服务”；diff PRIVACY.md 与 app/src/main/assets/privacy_policy.txt 只有 Markdown 标记差异，同一句随 APK 发布；README.en.md:152 写 only INTERNET + ACCESS_NETWORK_STATE are declared。
  - 4) 全仓 *.md 没有任何一处提到前台服务（git grep 'SyncForegroundService|前台服务' 无命中）。
  - 5) 附带两处与前台服务相矛盾的文案：README.md:31、:195 要求首次同步“保持 App 在前台”，而 strings.xml:61 的 settings_first_sync_hint（SettingsScreen.kt:948）写“可以退到后台；通知栏会显示进度”；POST_NOTIFICATIONS 全仓只在 SyncForegroundService.kt:151 被检查、没有运行时申请（grep 'requestPermission|RequestPermission|POST_NOTIFICATIONS' 仅此一处）。
  - 6) Android 官方文档（notification-permission）说明：Android 13+ 新装应用通知默认关闭，未授权时前台服务通知只出现在任务管理器、不出现在通知栏。
- 建议修法：把 PRIVACY §6.1 改成 5 个权限并写明同步前台服务与进度通知，同步 privacy_policy.txt 与 README.en.md:152；README.md:31、:195 的“保持前台”按前台服务实际行为改写；决定是否在首次同步前申请 POST_NOTIFICATIONS，否则改掉“通知栏会显示进度”的承诺。
- 如何验证：真机（Android 13+，新装 debug 包）：系统设置 › 应用 › Zotero Reader 里能看到通知权限条目；发起首次同步后退到后台，通知栏没有“正在同步 Zotero 文库”进度通知（通知权限从未申请），而设置页 Zotero 卡片下方仍写“通知栏会显示进度”；打开设置 › 隐私与数据 › 查看完整隐私说明，§6.1 仍是“两个 Android 权限”。静态复核：grep -n uses-permission app/src/main/AndroidManifest.xml。
- 现有测试覆盖：无；没有测试断言清单权限集合、前台服务或隐私文本与清单一致。
- 复核意见：复核确认。同意 medium。不构成 high：没有数据丢失或错乱、崩溃、越权、凭据泄露。三个未披露的权限（FOREGROUND_SERVICE、FOREGROUND_SERVICE_DATA_SYNC、POST_NOTIFICATIONS）都不授予数据访问能力；前台服务只在用户主动同步期间存在；同步在后台照常完成。不应降为 low，理由有三：1) 这是随 APK 发布、用户在设置页“查看完整隐私说明”里直接读到的隐私政策中的事实性错误（实际 5 个权限写成 2 个），README.en.md:152 同样写错。对一个以只读和隐私透明为卖点的应用，这直接损害可信度，也是商店或渠道审核会与清单比对的内容。2) 首次同步提示“通知栏会显示进度”，在 targetSdk 35 且从不申请 POST_NOTIFICATIONS 的前提下，对所有 Android 13+ 新装用户都不成立，而且发生在最关键的首启流程里。3) README、设置页提示、代码注释三处对“是否要保持前台”说法互相矛盾。属于范围明确、修复成本低、但用户可见的文档可信度问题。
- 关联条目：lifecycle-3（POST_NOTIFICATIONS 从不在运行时申请的代码侧缺口）。

### tests-docs-2

- 严重度 / 复核状态 / 涉及文件：**medium** / 已确认 / `docs/releasing.md:26`（同类旧状态见 `:25`、`:27`、`:30`、`:33`、`:85`、`:222`、`:416`、`:418`、`:425`、`:431`、`:448`、`:561`、`:563`）；`dist/app-release-unsigned.apk`；`dist/MANIFEST.md:13`、`:24`；`app/build/outputs/apk/release/app-release-unsigned.apk`；`app/src/test/java/io/github/lionelsy/zoteroreader/data/onedrive/OneDriveGraphClientTest.kt:187`；`data/backup/ConfigBackup.kt:90`、`:215-216`；`ui/settings/SettingsScreen.kt:2963`；`README.md:112-127`；`PRIVACY.md:154`；`CHANGELOG.md:11`；`docs/decisions.md:355`
- 现象与后果：发布流程文档的“事实基线”仍写单元测试门控失败、无远端、工作区不干净、没有导出功能、旧产物哈希。照此执行的人会被不存在的阻断卡住，或把“数据没有导出功能”写进 release notes，用户因此不做配置备份就卸载；同一版本号下还留着一份旧包名的 APK 被当作当前候选。
- 证据摘要：
  - ① :26/:33/:561 写“:app:testDebugUnitTest 失败：220 个测试中 1 个失败（OneDriveGraphClientTest.primaryPath404_fallsBackToChildren_filtersZoteroHiddenFiles_andSelectsBestPdf）…在冲突解决前不得冻结任何发布候选”。该用例已不存在，现名 primaryPath404_fallsBackToChildren_filtersZoteroHiddenFiles_andRejectsRenamedPdf（`app/src/test/java/io/github/lionelsy/zoteroreader/data/onedrive/OneDriveGraphClientTest.kt:187`）；gh run list --repo Lionelsy/zotero-reader-android 显示 check 在最早的两次推送上 success（第二次运行的步骤“Run JVM unit tests and release lint”为 success）；本地报告 XML 聚合为 563 tests / 0 failures / 0 errors / 1 skipped。
  - ② :30 写“无远端…工作区不干净”，:222、:448 写“git remote -v 为空，§8 现在无法执行”，:563 写“未配置远端”；实际 git remote -v 为 origin https://github.com/Lionelsy/zotero-reader-android.git，git status 输出 nothing to commit, working tree clean。
  - ③ :425 写“当前没有导出/导入功能，上述数据不可恢复”，:431 的 release notes 模板（文档称“可直接复制”）写“这些数据没有导出功能，卸载后无法恢复”，但 1.0.1 已有 data/backup/ConfigBackup.kt（APP_PACKAGE、MIN_PASSPHRASE_LENGTH = 8）和设置页入口（ui/settings/SettingsScreen.kt:2963“配置备份（重装 / 换机）”），README.md:112-127 与 PRIVACY.md:154 都描述了它；同文档 :418 又写“可先用设置页的配置备份导出”，自相矛盾。
  - ④ :25/:27 的产物记录（debug 20,306,245 B、release 13,510,009 B、SHA 65f118ac…c4b；:416 又写 debug 19,950,074 B）已过期：当前 app/build/outputs/apk/release/app-release-unsigned.apk 为 13,497,285 B、SHA 23e97800…cea00（20:29 重建，二进制清单包名 io.github.lionelsy.zoteroreader）；dist/app-release-unsigned.apk（13,510,009 B、SHA 65f118ac…c4b）的包名仍是改名前的旧包名（即导入基线提交（压缩后不在仓库里）的 applicationId；旧包名不重新写入仓库，见 docs/decisions.md 的 D-16；dist/MANIFEST.md:24 亦记录），与当前包同为 versionCode 2 / versionName 1.0.1，违反本文件 §2.3 第 3 条“不为两个不同内容的 APK 使用同一个 versionCode”。
  - ⑤ :85 写 1.0.1“无破坏性变更、无功能新增”，而 README.md:142-181 列出配置备份等新功能，CHANGELOG.md:11 记录了包名变更。
- 建议修法：按当前仓库状态重写 §1.1、§4.2、§7、§10 的现状行（门控结论、远端与工作区、产物哈希与包名、配置备份能力），删除或归档“门控失败”的旧叙述；§7.2 模板改成“先用配置备份导出 Key 与 OneDrive 登录，再卸载”；把 dist/ 里旧包名的 APK 移出候选并重新生成归档清单。
  - 复核员对修法的更正：§7.2 模板不能对所有“旧 Debug 用户”一刀切。改名前的包用的是另一个 applicationId，基线 ConfigBackup.kt:90 的 APP_PACKAGE 也是那个旧包名（本文不写出该名称）；新应用 ConfigBackup.kt:215-216 会拒绝另一个包名的备份（“这个备份来自另一个应用，不能导入”，`data/backup/ConfigBackupTest.kt:83` 有覆盖），CHANGELOG.md:11 与 docs/decisions.md:355 的 D-16 也这样写。对这批用户，导出再导入走不通，只能重新配置；只有改名后的同包名 debug 用户才适用“先导出再卸载”。模板必须区分这两类人。另外 :425 与 :431 的“没有导出功能”只对凭据和偏好是错的，对文库、阅读进度、PDF、SAF 授权仍然成立，改写时同样要分开说。
- 如何验证：gh run list --repo Lionelsy/zotero-reader-android --limit 5；git remote -v 与 git status --porcelain；shasum -a 256 dist/app-release-unsigned.apk app/build/outputs/apk/release/app-release-unsigned.apk；逐句对照 docs/releasing.md §1.1、§7.1、§7.2。真机：设置页存在“配置备份（重装 / 换机）”导出入口，可导出 .zoterood 文件。
- 现有测试覆盖：无；文档没有自动校验。ConfigBackupTest（如 apply_rejectsABackupFromAnotherPackage）只覆盖备份加解密与导入逻辑。
- 复核意见：复核确认。同意 medium。这是发布流程文档的过期与自相矛盾，产品代码本身是对的：用例已改名并通过、CI 两次 success、配置备份入口已接通。最坏的现实后果是 release notes 误导用户丢掉可重建的凭据和偏好，以及执行者被假阻断困扰，够不上 high（数据丢失或错乱、崩溃、越权、凭据泄露）。报告有三处表述需要修正（上面的现象与证据保留原文）：
  - 1. “被不存在的阻断卡住”偏重。文档自带核对命令，几分钟内就能发现不符，实际代价是困惑和对文档的信任流失。
  - 2. “违反 §2.3 第 3 条”偏重。两个 APK 都是未离开本机的构建，§2.3 第 4 条写明本地演练构建不占版本号；真正的问题只是 dist/（已 gitignore）里留着旧包名包，且 MANIFEST.md:13 的“字节相同”已不成立。
  - 3. 修复建议见上面的“复核员对修法的更正”。

# 可延后

已确认的 low 为 0 条；这里是未复核的 low，共 33 条。这些条目的严重度都是 low，材料里没有安排独立复核（各条的 review 字段均为「严重度为 low，没有安排独立复核」），事实内容未经复核确认。

### sync-2

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `data/zotero/ZoteroSyncRepository.kt:1124`（成功响应带 Backoff 的处理）；同文件 `:1110-1125`、`:1081-1086`、`:315`、`:353`、`:515`、`:880`、`:1004`、`:687-716`、`:1056-1070`、`:1334`；`domain/Contracts.kt:216`；`ui/sidebar/SyncCopy.kt:110-111`；`sync/SyncForegroundService.kt:113-120`、`:89`；`ui/MainViewModel.kt:2558`
- 现象与后果：服务器在成功响应上要求冷却（Backoff）时，「冷却中」提示在真正开始等待之前就被下一条进度覆盖；用户在最长 60 秒的等待里只看到冻结的普通进度，通知栏也只显示计数，而界面没有取消同步的入口。
- 证据摘要：
  - 1) :1110-1125 成功响应带 Backoff → 置 pausedUntilNanos 并调用 emitCooldownOverlay(:1081-1086)，只改 _syncProgress.value。
  - 2) 调用方紧接着就 emitRunProgress/emitProgress：:315（分组→删除阶段）、:353（删除→版本）、:515（每批持久化后）、:880（分组翻页）、:1004（论文优先翻页）；emitProgress(:687-716) 新建 SyncProgress，cooldownSeconds 回到默认 0（Contracts.kt:216）。
  - 3) 真正的等待发生在下一次请求的 awaitRequestSlot(:1056-1070)，此前没有任何提示写入。唯一例外是 /items?format=versions 的响应带 Backoff 且启用了论文优先。
  - 4) UI 靠 cooldownSeconds 显示「服务器请求冷却中，N 秒后继续…」（SyncCopy.kt:110-111），注释写明目的是「explain the pause instead of looking frozen」。
  - 5) 冷却上限 60 秒/请求（:1334）；6000 key 的首次同步约 120 个批次 + 几十页 /items/top，服务器持续返回 Backoff 时累计等待很长；通知只显示 currentCount/totalCount（SyncForegroundService.kt:113-120）。
  - 6) 无用户取消：SyncController.cancel() 只被 SyncForegroundService.onTimeout(:89) 调用，cancelAndJoin 只被「清除全部数据」调用（MainViewModel.kt:2558）；grep「取消同步|cancelSync|stopSync」在 app/src/main 无命中。
- 建议修法：在 awaitRequestSlot 真正 delay 之前基于 baseProgress 重新写入冷却提示，delay 结束后恢复 baseProgress；或让 emitProgress 在 pausedUntilNanos 仍在未来时保留 cooldownSeconds。
- 如何验证：真机只有 Zotero 返回 Backoff 时才出现，无法人为触发。可在现有 JVM 测试里复现：把 Backoff 调到 3 秒，请求返回后 1 秒采样 repo.syncProgress.value，当前实现得到的是 FETCHING_DELETED 的普通文案且 cooldownSeconds=0。
- 现有测试覆盖：`data/zotero/ZoteroSyncRepositoryTest.kt`：syncLibrary_successBackoffIsVisibleAndHonoured——只断言 seen.any { cooldownSeconds == 1 }（该值曾被发出），未断言等待期间可见。

### sync-3

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `data/db/LibraryDao.kt:476`（observeAllNoteSummaries）；同文件 `:465-480`、`:1531-1548`、`:304`；`data/zotero/ZoteroJsonParser.kt:453`、`:477`、`:563`、`:537`；`ui/MainViewModel.kt:893-904`；`ui/sidebar/LibrarySidebar.kt:199-207`
- 现象与后果：在 Zotero 里把带子笔记的文献移入回收站后，这篇文献从列表消失，但它的子笔记仍留在「全部笔记」列表、笔记搜索和侧栏笔记计数里（父条目标题为空），直到该条目被彻底删除。
- 证据摘要：
  - 1) 本应用的回收站判断完全依赖每条记录自身的 deleted 字段：ZoteroJsonParser.kt:453/:477（条目 isTrashed）、:563（笔记 isDeleted）、:537（附件 isDeleted）；父条目进回收站时本地不会级联到子行。
  - 2) LibraryDao.kt:465-480 observeAllNoteSummaries：FROM notes n LEFT JOIN items i ON n.parentItemKey = i.key AND i.deleted = 0 AND i.isTrashed = 0 WHERE n.isDeleted = 0——子笔记只要自身未标记就列出，父条目被过滤后 parentItemTitle 为空；NOTE_SUMMARY_SEARCH_SQL(:1531-1548) 同构；侧栏计数 allNotes = COUNT(*) FROM notes WHERE isDeleted = 0(:304)。
  - 3) 消费方：MainViewModel.kt:893-904（全部笔记视图及其搜索）、LibrarySidebar.kt:199-207（「全部笔记」入口与计数）。
  - 4) Zotero 不会给子项打标（只读核对上游源码）：桌面客户端 Zotero.Items.trash()（zotero/zotero chrome/content/zotero/xpcom/data/items.js，约 1019-1108 行）只对传入的 id 执行 setDeleted(true) 并写 deletedItems；collectionViewItemTree.jsx:2116/2177 只把选中行传入，itemTree.jsx:1903-1906 getSelectedItems 只返回选中行；dataserver model/DataObject.inc.php:291-307 getDeleted() 只查该条目自己的 deletedItems 行，model/Item.inc.php:4900-4903 据此输出 deleted:1，Item.inc.php:1323-1331 保存时也不级联。即父条目进回收站时子笔记/附件载荷里没有 deleted。
  - 5) 本仓库测试夹具 ZoteroSyncRepositoryTest.kt:655-656 假定子附件也带 "deleted": true，与上述行为不符。
- 建议修法：笔记的可见性同时看父条目：笔记列表、搜索与计数改为对有父条目的笔记要求父条目未删除且不在回收站（独立笔记保持原样）；或在父条目批次写入时把回收站状态同步到其子行，父条目恢复时再还原。
- 如何验证：只能靠设备验证：在 Zotero 桌面端选中一篇带子笔记的文献按 Delete（移入回收站，不要单独删子笔记），然后在 App 里同步。当前实现的表现：文献从列表消失，侧栏「全部笔记」计数不变，进入后仍能看到该文献的笔记且父条目标题为空，搜索笔记正文仍能命中；在 Zotero 清空回收站并再次同步后这些笔记才消失。
- 现有测试覆盖：无。ZoteroSyncRepositoryTest.kt 的 syncLibrary_marksTrashedItemsDeletedLocally_whenRemoteDeletedFlagArrivesViaIncludeTrashed 使用的夹具给子项也带了 deleted:true，没有覆盖「只有父条目带 deleted」的情况。

### sync-4

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `data/zotero/ZoteroSyncRepository.kt:445`（解析失败的 key 处理）；同文件 `:456-487`、`:466-467`、`:479-487`、`:243`、`:358`、`:510-513`、`:718-746`、`:540-549`
- 现象与后果：一条记录解析失败、水位被扣住的头两轮同步里，失败完全不提示：完成文案把为了重试而重拉的记录重复报成「变更」，缺的那条记录不被提及；对低版本的坏记录，等于连续两次把几乎整个文库重拉一遍。
- 证据摘要：
  - 1) :456-487 失败 key 在达到 PARSE_FAILURE_SKIP_THRESHOLD(3) 之前只设置 unquarantinedFailureMin，不累加 run.skippedParse；skippedParse 只在 attempts >= 阈值时增加(:466-467)。
  - 2) 水位被压到 failedVersion-1(:479-487)，下一轮 since 取该值(:243/:358)，失败 key 之后的所有 key 再次出现在 /items?format=versions 中并被重新拉取、重新持久化，run.papers/notes 按持久化条数累加(:510-513)。
  - 3) completionMessage(:718-746)：updated = totalCount - skippedParse，增量轮输出「同步完成：N 处变更（论文 …）」，skippedParse==0 时没有任何失败后缀；首轮全量输出「首次同步完成，共 N 项」。
  - 4) 这两轮走成功路径，:540-549 把 lastError 置 null，界面没有任何失败痕迹。
  - 5) 测试 ZoteroSyncRepositoryTest.kt:1901-1908 显示前两轮 skippedParseCount==0、水位停在 109，未断言文案。
- 建议修法：给 SyncProgress/SyncOutcome 增加「本轮未能解析、下次重试」的计数（batch.failedParseKeys.size），完成文案与进度条如实显示；并考虑只对被扣住的 key 单独补拉，而不是每轮重放其后的全部 key。
- 如何验证：需要 Zotero 端存在一条本应用无法解析的记录，真机难以构造。可在 JVM 测试 syncLibrary_malformedRecordIsQuarantinedOnlyAfterRepeatedFailures 里查看前两轮 repo.syncProgress.value.message：当前为「同步完成：2 处变更（论文 1）」，不含任何失败提示。
- 现有测试覆盖：`data/zotero/ZoteroSyncRepositoryTest.kt`：syncLibrary_malformedRecordIsQuarantinedOnlyAfterRepeatedFailures——覆盖水位与第三轮隔离，未断言前两轮的完成文案与重复计数。

### sync-5

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `data/zotero/ZoteroSyncRepository.kt:411`（按请求 key 数推进 processedAfterChunk）；同文件 `:399-405`、`:950-951`、`:413-421`、`:504-507`、`:862-878`；`data/zotero/ZoteroJsonParser.kt:270-271`、`:191-199`
- 现象与后果：批次响应是 HTTP 200 但缺少部分或全部请求的 key（含空体）时，不记任何解析失败，这些 key 被当作已持久化，水位直接越过；分组页里单条解析失败同样被静默丢弃且分组水位越过。未发现 Zotero 正常情况下会触发，属于缺守卫。
- 证据摘要：
  - 1) :399-405 每 50 个 key 请求一次，:950-951 读体后直接 parseItemsBatch。
  - 2) ZoteroJsonParser.kt:270-271 空体返回空批次且无 failedParseKeys；解析器从不比对返回的 key 集合与请求的 key 集合。
  - 3) :411 processedAfterChunk = run.processedCount + chunk.size 按请求 key 数推进，:413-421 据此算检查点并 advanceWatermarks(:504-507)。
  - 4) 测试把这一行为当作预期：ZoteroSyncRepositoryTest.kt:596-600 两个批次都返回 []，断言 result.isSuccess；按代码此时水位推进到 10，而 55 个 key 一个都没写入。
  - 5) 分组：ZoteroJsonParser.kt:191-199 单条 runCatching…getOrNull() ?: continue，ZoteroSyncRepository.kt:862-878 用响应头 Last-Modified-Version 推进分组水位、按 rawCount 翻页，失败记录下次不会重新出现。
  - 6) 现实中已知的「少返回」只有条目在版本列表与批次请求之间被删除，其墓碑版本高于上限、下一轮 /deleted 会补上，无害；未找到其它现实触发条件。
- 建议修法：批次解析后校验返回 key 覆盖请求 key，缺失的 key 视作解析失败（压住检查点并计入失败计数），空体 200 直接按失败处理；分组页对解析失败的记录同样不推进分组水位。
- 如何验证：真机无法人为制造（需要 Zotero 返回缺记录的 200）。可在 JVM 测试里复现：给某个 itemKey 批次返回 []，同步后 dao.getSyncState().libraryVersion 已等于上限而该批 key 不在库中——现有 syncLibrary_batchesItemKeyRequestsAtMost50KeysPerCall 就是这个场景。
- 现有测试覆盖：`data/zotero/ZoteroSyncRepositoryTest.kt`：syncLibrary_batchesItemKeyRequestsAtMost50KeysPerCall——用空批次体断言成功，等于把该路径固化为预期；没有测试断言缺记录时水位不应越过。分组解析失败无测试。

### onedrive-4

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/MainViewModel.kt:2132`（cancelCollectionPrefetch）；同文件 `:2132-2137`、`:2729`、`:2115-2119`；`ui/MainScreen.kt:613-631`；`ui/detail/ItemDetailPane.kt:1287`
- 现象与后果：用户取消预取（或预取被连带中止）后不重新探测离线真值，本批已落盘并写入 DB 指针的 PDF 在列表和详情都不显示“已离线”，“已缓存离线”筛选也不列出它们，直到下一次缓存操作或重启。
- 证据摘要：
  - 1) cancelCollectionPrefetch()（:2132-2137）只取消 Job、清进度并提示，没有调用 refreshCacheStats()；refreshOfflineTruth() 只由 :2729（refreshCacheStats 内部）及 1004/1013/1487/1726/1891/2011/2030/2119 触发，ViewModel 没有对 downloadStates 或附件表的观察者（grep refreshOfflineTruth 全部调用点）。
  - 2) 成功路径才刷新：:2115-2119 result.onSuccess { refreshCacheStats(); refreshOfflineTruth() }；Job 被取消后该分支不执行。
  - 3) UI 完全依赖该集合：MainScreen.kt:613-631 用 offlineItemKeys 过滤“已缓存离线”并屏蔽徽标，ItemDetailPane.kt:1287 isOffline = attachment.key in offlineAttachmentKeys。
- 建议修法：cancelCollectionPrefetch() 以及预取的失败/取消分支都调用 refreshCacheStats()（其内部会 refreshOfflineTruth()）。
- 如何验证：真机：对一个尚未缓存的分组点“离线缓存”，进行到一半时再点一次取消。随后列表里本批已缓存的文献没有“已离线”徽标，“已缓存离线”筛选里也没有；打开其中任意一篇后徽标才出现。
- 现有测试覆盖：无（`ui/PrefetchSummaryTest.kt` 只测汇总文案）。

### onedrive-5

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `data/onedrive/OneDriveFileManager.kt:961`（downloadWaitNotices）；同文件 `:961-963`、`:344-352`、`:2073`、`:2273`、`:2568`、`:2445-2486`、`:2464-2467`；`domain/Contracts.kt:398-419`；`ui/detail/ItemDetailPane.kt:1605-1609`；`ui/MainScreen.kt:1286-1290`
- 现象与后果：429/503 退避（最长 120 秒）期间服务层发布了“请求过于频繁，约 N 秒后自动重试”的等待提示，但没有任何 UI 订阅，用户在详情卡片和切换浮层里只看到停在 0 B 的下载进度，容易以为卡死而取消。
- 证据摘要：
  - 1) downloadWaitNotices（:961-963）与 DownloadWaitNotice（:344-352）只在 OneDriveFileManager.kt 内部使用：grep -rn "downloadWaitNotices\|DownloadWaitNotice" app/src/main 的全部命中都在该文件，测试引用只在 DownloadProgressCachePerfTest.kt；OneDriveFileService（Contracts.kt:398-419）不暴露它，MainViewModel/MainScreen/ItemDetailPane 均未读取。
  - 2) 退避时状态被置为 Downloading(0, -1)（:2073、:2273），UI 只渲染字节：ItemDetailPane.kt:1605-1609 显示“正在下载 0 B…”，MainScreen.kt:1286-1290 显示“正在下载… · 0 B”。
  - 3) 等待上限 DEFAULT_MAX_THROTTLE_WAIT_SECONDS = 120L（:2568）；awaitCancellableRetryDelay（:2445-2486）期间按秒更新提示但无人消费。取消本身已接通：:2464-2467 每 500ms 检查一次。
- 建议修法：把 downloadWaitNotices 加进服务接口（或在 ViewModel 里转型读取），详情卡片与切换浮层在存在提示时显示其 label。
- 如何验证：服务层行为已有 MockWebServer 用例证明会发布提示；界面缺口只能靠设备在 Graph 真实返回 429/503 且 Retry-After 较长时观察：进度条不动、显示 0 B、没有“约 N 秒后自动重试”的字样。
- 现有测试覆盖：服务层有：DownloadProgressCachePerfTest.retryAfterWaitPublishesReasonAndRemainingInsteadOfBareZeroProgress（`data/onedrive/DownloadProgressCachePerfTest.kt:158`）；退避期间取消有 OneDriveGraphClientTest.graphLookup429_waitIsCancellableBeforeRetryAfterElapses（`data/onedrive/OneDriveGraphClientTest.kt:1408`）、DownloadProgressCachePerfTest.cancelledSwitchJobAlsoStopsTheRetryWaitPromptly（:603）。UI 层无。

### onedrive-6

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `data/onedrive/OneDriveFileManager.kt:1231`（cancelDownload 取消同 key 的所有操作）；同文件 `:1223-1243`、`:1231-1234`、`:996-1002`、`:1203`；`data/onedrive/PdfCacheManager.kt:533-538`、`:322`；`data/onedrive/OneDriveGraphClient.kt:26-28`；`ui/MainViewModel.kt:1532-1536`、`:2113-2124`
- 现象与后果：cancelDownload(key) 会取消该 key 上的所有操作，包括预取为同一附件排队或正在进行的操作；预取把这种取消当成整批终止，进度卡片直接消失，没有任何提示，也没有已缓存数量的汇总。
- 证据摘要：
  - 1) cancelDownload（:1223-1243）对 activeOperations 中同 key 的所有 ActiveOperation 调 cancel()（:1231-1234）；ensureCachedAttachment 在等待 per-key 互斥锁之前就登记操作（:996-1002），所以排队中的预取操作也会被取消。
  - 2) 预取循环遇到 failure is CancellationException 即 return Result.failure(failure)（PdfCacheManager.kt:533-538），而 DownloadCancelledException 继承自 CancellationException（OneDriveGraphClient.kt:26-28）。
  - 3) 阅读器每次新请求都对上一个请求的 key 调 cancelDownload（MainViewModel.kt:1532-1536），redownloadAttachment 与 removeAttachmentCache 也会（OneDriveFileManager.kt:1203、PdfCacheManager.kt:322）。
  - 4) ViewModel 对这类失败静默处理：MainViewModel.kt:2113-2124 清 _prefetchState 后不提示。
- 建议修法：区分“清除全部数据”的取消与单个 key 的取消：预取循环遇到 DownloadCancelledException 时若自身 Job 仍 active 且未在清除中，只把该附件计为失败并继续；或者 cancelDownload 只取消阅读器/下载发起的操作，不波及预取的操作。
- 如何验证：真机：对一个较大的分组点“离线缓存”，当侧栏进度停在某个 PDF（该 PDF 卡片显示下载中）时，在详情页点开这篇 PDF，趁它还没打开再点另一篇（或切到同一条目的另一份 PDF）。侧栏的 n/total 进度会立即消失，没有 snackbar，也没有“已离线”汇总。
- 现有测试覆盖：无（grep app/src/test 中 prefetch 与 cancel 的组合没有用例）。
- 关联条目：detail-settings-2（详情页重复点击走的是同一个 cancelDownload）。

### onedrive-7（合并：lifecycle-5）

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `data/onedrive/OneDriveFileManager.kt:1408`（cleanupOrphanPartFiles 的年龄判断；lifecycle-5 记的位置是 `:1395`）；同文件 `:1395-1411`、`:2135`、`:2574`、`:2326-2327`、`:1593-1600`、`:694`、`:685-698`、`:813-838`、`:1000-1001`，以及同文件内的 PdfCacheEvictor；`data/onedrive/PdfCacheManager.kt:116`、`:125`、`:193`、`:279-287`、`:351-356`、`:405-410`、`:621-636`；`ZoteroOdApp.kt:114-133`；`docs/architecture.md:367`
- 现象与后果：
  - onedrive-7：进程在下载或复制中途被杀后留下的 .part 只在“同一附件再次走 Graph 下载”时才清理，且要求文件已存在 10 分钟以上；用户常见的是几分钟内重开并成功缓存，此后该附件不再下载，半成品永久占着空间，不计入缓存占用也不受上限淘汰。
  - lifecycle-5：下载或预取进行中进程被杀后，files/pdf_cache/<KEY>/*.part 会一直留下：它不计入设置页的缓存占用，也不受 LRU 上限约束，只有再次下载同一个附件或手动“清空离线缓存 / 清除全部数据”时才被删除，用户看到的缓存占用可以明显小于真实占用。
- 证据摘要：
  - 1) 唯一的清扫点 cleanupOrphanPartFiles 只在 downloadFromOneDriveLocked 里以 emptySet() 调用一次（:2135）；:1408 if (now - file.lastModified() < ORPHAN_PART_MIN_AGE_MS) return@forEach，ORPHAN_PART_MIN_AGE_MS = 10 分钟（:2574）。下载成功后的同级清理跳过 .part（:2326-2327）。SAF 暂存路径（:1593-1600）从不调用清扫。
  - 2) 统计与淘汰都排除 .part（:694，PdfCacheManager.kt:116/125/193），只有显式“清空离线缓存/清除此附件缓存”会删目录（PdfCacheManager.kt:351-356、405-410）。
  - 3) 同一 key 的并发下载已被 per-key 锁排除（:1000-1001），所以 10 分钟窗口在进程内没有保护对象。
  - 4) 补充（lifecycle-5）：.part 的清理只有 cleanupOrphanPartFiles(safeKey, …)（OneDriveFileManager.kt:1395-1411），调用点只有同一 key 的 downloadFromOneDriveLocked（:2135），且要求文件已超过 ORPHAN_PART_MIN_AGE_MS = 10 分钟（:2574）。
  - 5) 补充（lifecycle-5）：PdfCacheEvictor.collectCachedFilesRecursive 跳过 .part（:685-698），所以 getCacheStats（PdfCacheManager.kt:279-287）和 LRU（OneDriveFileManager.kt:813-838）都看不到它；只有 clearAllCache 的递归删除会带走它（PdfCacheManager.kt:405-410、621-636）。
  - 6) 补充（lifecycle-5）：应用启动时没有全目录清理（ZoteroOdApp.kt:114-133 的预热不含此步骤）。预取是前台协程、没有前台服务（docs/architecture.md:367），用户离开后进程被系统回收是常见情形。
- 建议修法：
  - 说明：两条原建议在“是否保留 10 分钟年龄判断”上不一致，原样保留。
  - onedrive-7：去掉 10 分钟年龄判断（per-key 锁已保证没有并发的同 key 下载），并在 SAF 暂存前以及进入缓存设置时对整个 pdf_cache/ 做一次 .part 清扫。
  - lifecycle-5：启动时（或计算缓存占用时）扫描整个 pdf_cache，删除超过 ORPHAN_PART_MIN_AGE_MS 且不属于任何活动操作的 .part，并把 .part 计入缓存占用。
- 如何验证：
  - onedrive-7：只能靠设备：下载一个大 PDF 到一半时从最近任务划掉应用，2 分钟后重开并打开同一 PDF 使其下载成功。debug 构建用 adb shell run-as io.github.lionelsy.zoteroreader ls -R files/pdf_cache/<KEY> 可看到成品旁仍有 .part；设置里的缓存占用不含它，之后也不会自动消失。
  - lifecycle-5：只能靠设备验证。下载一个大 PDF（进度条进行中）时执行 adb shell am force-stop io.github.lionelsy.zoteroreader 或在最近任务里划掉；debug 包用 adb shell run-as io.github.lionelsy.zoteroreader ls -R files/pdf_cache 可见 <name>.<rand>.part 仍在；设置页的缓存占用不含它；之后不再重下该附件，它一直存在，直到清空离线缓存或清除全部数据。
- 现有测试覆盖：
  - onedrive-7：无。现有用例只断言取消/失败后不留 .part（如 OneDriveGraphClientTest.cancelDownload_abortsInFlightStream_andCleansUpTempPartFile，`data/onedrive/OneDriveGraphClientTest.kt:583`），没有“进程死亡残留”的用例。
  - lifecycle-5：相关但未覆盖：DownloadProgressCachePerfTest.cancelDownloadAloneAbortsABlockedCallAndCleansThePartFile 与 cancelledSwitchJobCancelsTheBlockingCallInsteadOfHoldingTheConnection 覆盖取消路径的 .part 清理；PdfCacheManagerTest.getCacheStats_countsCompletedAndExternalPreviewFiles_ignoringPartAndHiddenMetadata 固定的是“统计忽略 .part”。没有用例覆盖进程死亡后残留 .part 的清理。

### onedrive-8（合并：reader-4）

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `data/onedrive/OneDriveFileManager.kt:1502`（resolveSafMirrorFile；reader-4 记的位置是 `:1600`）；同文件 `:1502-1676`、`:1600-1621`、`:1026-1029`、`:2023`、`:2073`、`:2273`、`:1360-1376`、`:1613`、`:1634-1636`；`ui/detail/ItemDetailPane.kt:1325`、`:1354`、`:1570-1622`、`:1570-1646`；`ui/MainViewModel.kt:1532-1536`、`:1537-1540`、`:1551-1557`；`ui/MainScreen.kt:1290-1294`、`:1286-1324`；`app/src/main/AndroidManifest.xml:5-9`
- 现象与后果：
  - onedrive-8：从 SAF 文件夹把 PDF 复制进缓存的过程不发布任何 Downloading 状态或字节进度，详情卡片看起来没有反应也没有取消按钮；用户再点一次会取消当前复制并从头再来，大文件或慢速提供方下每次点击都重新复制。
  - reader-4：从本地文件夹首次打开一份大 PDF 时，复制到应用缓存的过程没有进度也没有取消入口，点「阅读 PDF」后界面毫无变化；等不及再点一次会中止上一次复制并从头重来，点得越频繁越打不开。
- 证据摘要：
  - 1) resolveSafMirrorFile（:1502-1676）全程没有 updateState，只在结束后由 ensureCachedAttachment 发布 Cached（:1026-1029）；Graph 下载则在 :2023 起就有 Downloading。
  - 2) 详情卡片的进度条与取消按钮只在 downloadState is DownloadState.Downloading 时出现（ItemDetailPane.kt:1570-1622），且卡片此时仍可点击（:1354 clickable(enabled = !isDownloading)）。
  - 3) 再次点击 → beginReaderRequest 对上一个请求的 key 调 cancelDownload（MainViewModel.kt:1532-1536）→ 复制循环在 :1613-1614 检测到取消后中止并删除 .part，新请求从头复制。
  - 4) 只有阅读器内的“切换附件”浮层会显示“正在读取本地副本…”（MainScreen.kt:1290-1294）。
  - 5) 补充（reader-4）：SAF 镜像复制在 `resolveSafMirrorFile`（OneDriveFileManager.kt:1502-1676）里按 16 KiB 循环读写（:1600-1621），整个函数没有任何 `updateState(...)`；文件管理器只在 Graph 路径发布 `DownloadState.Downloading`（:2023、:2073、:2273）。
  - 6) 补充（reader-4）：详情页只对 `DownloadState.Downloading` 显示进度条与「取消」并禁用卡片点击（ItemDetailPane.kt:1325、:1354、:1570-1646），所以复制期间卡片仍是可点击的普通状态。清单没有声明任何存储权限（AndroidManifest.xml:5-9），外部目录只能经 SAF 读取，本地 PDF 首次打开都要走这段复制。
  - 7) 补充（reader-4）：再次点击时 `beginReaderRequest` 执行 `activeOpenAttachmentJobs.values.forEach { it.cancel() }`（MainViewModel.kt:1537-1540），调用方 Job 被取消后 `watchJobCancellation`（OneDriveFileManager.kt:1360-1376）标记操作取消，复制在 `ensureActive()`（:1613）处中止、`.part` 被删（:1634-1636），新任务从 0 开始。阅读器内切换走另一条路径，会显示「正在读取本地副本…」浮层和取消按钮（MainViewModel.kt:1551-1557 → MainScreen.kt:1286-1324），所以缺反馈的只有详情页首次打开。
- 建议修法：
  - onedrive-8：SAF 复制开始时发布 Downloading(key, 0, -1)，并按已复制字节更新进度（总长取 COLUMN_SIZE），结束时发布终态。
  - reader-4：复制循环按 Graph 路径已有的合并节奏发布 `DownloadState.Downloading(bytesRead, matchedDoc.sizeBytes)`，让现有进度条和取消生效；或同一 key 已有打开任务在跑时忽略重复点击。
- 如何验证：
  - onedrive-8：只能靠设备：授权一个位于 SD 卡/U 盘或云盘提供方的 SAF 文件夹，放入一个几百 MB 的 PDF，在详情页点开。卡片没有任何进度和取消；连续点击几次，打开时间随点击次数变长。
  - reader-4：只能靠设备验证：本地文件夹选一个含 200 MB 以上扫描版 PDF 的 SAF 目录，点「阅读 PDF」，观察卡片是否出现进度和取消；在复制完成前连点几次，看是否一直打不开，停止点击后能否打开。
- 现有测试覆盖：
  - onedrive-8：无（SAF 需要 ContentResolver，JVM 测试无法覆盖）。
  - reader-4：无。`OfflineCacheTruthRegressionTest`、`OfflineTruthTest`、`AttachmentNameMatcherStrictTest` 触及 SAF 镜像，但没有断言复制期间的 DownloadState；在 app/src/test 下 grep `SAF` 且含 `Downloading|progress` 无结果。

### onedrive-9

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `data/onedrive/OneDriveFileManager.kt:2673`（checkLocalMirrorStatus）；同文件 `:2673-2720`、`:1540-1543`；`ui/MainViewModel.kt:2315-2322`；`ui/settings/SettingsScreen.kt:1441`
- 现象与后果：连接本地文件夹时只检查授权和根目录可查询，不检查目录下是否有 <KEY>/ 子目录；选成 Zotero/（storage 的上级）或更深的目录也会提示“已连接…优先从本机读取”，之后要么每篇 PDF 都报找不到，要么在同时登录 OneDrive 时悄悄改用流量下载而没有任何提示。
- 证据摘要：
  - 1) checkLocalMirrorStatus（:2673-2720）对 content:// 只校验持久化读权限和根文档 query 能返回一行；updateLocalMirrorPath 据此按 SafAccessible 直接持久化并提示“已连接本地文件夹，打开 PDF 时优先从本地读取”（MainViewModel.kt:2315-2322）。
  - 2) 解析时在根目录的直接子项中找 displayName == safeKey 的目录（:1540-1543），找不到返回 null，直接落到缓存/Graph，不产生面向用户的提示。
  - 3) 设置页文案要求选择 Zotero/storage（SettingsScreen.kt:1441），但没有结构校验兜底。
- 建议修法：连接时在所选目录的直接子项中查找名称符合 Zotero key 格式（8 位大写字母数字）的目录；一个都没有时拒绝连接，并提示“请选择包含各附件 KEY 子目录的 storage 文件夹”。
- 如何验证：真机：用系统选择器选中 Zotero/（而不是 Zotero/storage）。设置页显示“已连接”。未登录 OneDrive 时打开任意 PDF 提示“本地文件夹里没有找到这份 PDF”；已登录 OneDrive 时直接从网络下载，没有任何本地未命中的提示。
- 现有测试覆盖：无。LocalMirrorGrantPolicyTest、LocalMirrorConnectionTruthRegressionTest 只覆盖授权/可读性探测与文案映射，不覆盖目录结构。

### security-2

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `data/onedrive/OneDriveAuthManager.kt:536-539`（授权回调提交）；同文件 `:1185-1204`、`:1027-1028`、`:705-710`、`:307`、`:946`、`:960`；`ui/settings/SettingsScreen.kt:1080-1087`、`:1850`、`:705`、`:3042`；`data/backup/ConfigBackup.kt:114-119`、`:46-56`；`data/zotero/ZoteroApi.kt:98-112`、`:119-140`、`:150-161`；`data/onedrive/OneDriveGraphClient.kt:595-610`、`:727`、`:828`、`:876`；`PRIVACY.md:98`；`docs/oauth-client-id.md:222`
- 现象与后果：服务端回传 Files.ReadWrite* 等超范围 scope 时，访问/刷新令牌照常保存并照常使用，设置页只把徽章改成“授权包含写权限 · 建议重新登录”；该提示没有撤销入口，重新登录也不会收窄范围，导出备份时不提令牌带写权限，而 Graph 客户端没有像 Zotero 那样的“仅 GET”拦截器兜底。
- 证据摘要：
  - 1) evaluateGrantedScopeStatus（OneDriveAuthManager.kt:1185-1204）只做分类；executeTokenRequest 在 :1027-1028 把令牌与 scopeStatus 一起作为成功结果返回；授权回调提交（:536-539）与刷新提交（:705-710）无条件写入 access/refresh token 与 oneDriveScopeStatus，没有任何分支在 WRITE_DETECTED 时拒存、清除或阻断下载。
  - 2) 界面只有 SettingsScreen.kt:1080-1087 的徽章和 :1850 的“检测到写权限范围”，没有撤销指引（对比 Zotero 侧 :705 有可执行的换 Key 指引）；重新登录仍请求同一组 scope（OneDriveAuthManager.kt:307、:946、:960）。
  - 3) 导出侧：ConfigBackupManager.capture（ConfigBackup.kt:114-119）不看范围直接带出刷新令牌，OneDriveConfigBackup（:46-56）没有范围字段，导出对话框（SettingsScreen.kt:3042）不提权限范围。
  - 4) 只读兜底：Zotero 客户端装了两道拦截器（data/zotero/ZoteroApi.kt:98-112 拒绝非 GET、:119-140 主机钉扎，:150-161 装配），而 OneDriveGraphClient 的客户端（OneDriveGraphClient.kt:595-610）只有 BearerHostGuardInterceptor（跨源剥离 Authorization、拒绝明文），没有方法或主机拦截；当前三处请求都是 `.get()`（:727、:828、:876），“只读”只靠调用点。
  - 5) PRIVACY.md:98 与 docs/oauth-client-id.md:222 表明“仅告警、照常保存”是既定设计，这里报的是它的后果与缺口。
- 建议修法：WRITE_DETECTED 时给出可执行的撤销指引（到 Microsoft 账号的应用权限页撤销后再登录），导出对话框与备份摘要标明令牌范围；并给 OneDriveGraphClient 加上与 ZoteroApi 相同的“仅 GET + 主机钉扎”网络拦截器，让只读不再只依赖每个调用点。
- 如何验证：需要真实 Microsoft 账号，本环境无法完成：用同一个 Client ID 先同意 Files.ReadWrite（或在门户给该应用加写权限）再在本应用登录 → 设置页出现“授权包含写权限”徽章，但 PDF 仍可下载与预取，“导出加密备份”的提示不涉及权限范围。代码侧可用 grep 确认 OneDriveGraphClient 的客户端只注册了 BearerHostGuardInterceptor。
- 现有测试覆盖：`data/onedrive/OAuthSessionLifecycleTest.kt` 的 tokenResponse_scopeDeterminesPersistedScopeStatus_includingRefresh（:235-266）断言写范围下 forceRefreshAccessToken().isSuccess 且状态为 WRITE_DETECTED，即“仍然保存并使用”是被测试固定的行为；界面徽章与导出提示无测试。Graph 侧只有 graphClient_bearerHeaderNeverSentToForeignOriginOnRedirect（`data/onedrive/OneDriveGraphClientTest.kt:904`）覆盖跨源剥离 Authorization，没有“非 GET 被拒”的测试（因为不存在该拦截器）。

### security-3

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/detail/NoteWebView.kt:250-262`（shouldOverrideUrlLoading）；同文件 `:1164-1176`、`:718-733`、`:1173`；`ui/MainScreen.kt:709`
- 现象与后果：笔记里的 mailto: 链接被清洗器保留为可点击链接，但 WebView 的跳转回调只放行 http/https，点击邮件链接没有任何反应。
- 证据摘要：
  - 1) isAllowedNoteHref（NoteWebView.kt:1164-1176）对 mailto 放行（`lower.startsWith("mailto:") -> normalized.length > 7`），链接原样写入文档；现有测试 UiLogicAndSecurityTest.kt:180、:195 断言 `href="mailto:author@example.org"` 被保留。
  - 2) 但点击回调 shouldOverrideUrlLoading（:250-262）只有 `request?.hasGesture() == true && isSafeNoteExternalNavigationUrl(url)` 才调用 onOpenExternalUrl，而 isSafeNoteExternalNavigationUrl（:718-733）只接受 https:// 或 http:// 开头，其余一律 return true（中止跳转，不提示）。
  - 3) `grep -rn mailto app/src/main` 只命中 NoteWebView.kt:1173，没有其他处理 mailto 的代码；onOpenExternalUrl 经 MainScreen.kt:709 等转到 viewModel.openExternalUrl → ExternalPdfOpener.openUrl（同样只收 http/https）。
- 建议修法：在 shouldOverrideUrlLoading 里对 mailto:（可一并处理 tel:）用 ACTION_SENDTO/ACTION_VIEW 交给系统应用；若不想支持，就在清洗阶段移除 mailto 链接，避免显示成可点击却无响应。
- 如何验证：只能靠真机：在 Zotero 里给一篇文献加一条含 `<a href="mailto:someone@example.org">邮件</a>` 的笔记，同步后在全屏笔记阅读器中点击——预期没有任何反应（不跳邮件应用、无提示），而同一笔记里的 https 链接能打开浏览器。JVM 测试只能证明 mailto 被 isSafeNoteExternalNavigationUrl 拒绝，证明不了 WebView 对非 http scheme 是否一定回调 shouldOverrideUrlLoading。
- 现有测试覆盖：`ui/UiLogicAndSecurityTest.kt` 的 sanitizeNoteHtml_preservesAcademicTablesHighlightColorsLinksAndCodeBlocks 覆盖“mailto 被保留”；点击行为（shouldOverrideUrlLoading）无测试。

### lifecycle-3

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `sync/SyncForegroundService.kt:148`（通知权限检查）；同文件 `:148-155`、`:93-100`；`app/src/main/AndroidManifest.xml:9`；`app/build.gradle.kts:79`
- 现象与后果：应用声明了 POST_NOTIFICATIONS 却从不在运行时申请：targetSdk 35 下 Android 13 及以上的新装用户通知默认关闭，同步前台服务的“正在同步 x/y”通知永远不会出现在通知栏，用户在后台看不到同步进度，只在系统“活动应用”里看到一个没有说明的后台项。
- 证据摘要：
  - 1) AndroidManifest.xml:9 声明权限；命令 grep -rn "POST_NOTIFICATIONS\|requestPermission\|RequestPermission" app/src/main 只命中清单和 SyncForegroundService.kt:148-155 的权限检查，没有任何 ActivityResultContracts.RequestPermission 调用，也没有跳转系统通知设置的入口。
  - 2) updateNotification 在无权限时直接 return（:148-155），startForegroundCompat（:93-100）照常调用 startForeground。
  - 3) targetSdk = 35（app/build.gradle.kts:79）。
  - 4) Android 官方文档（developer.android.com/develop/ui/views/notifications/notification-permission，本次用 WebFetch 读取）原文：“If a user installs your app on a device that runs Android 13 or higher, your app's notifications are off by default”；target 33+ 时由应用决定何时弹窗；权限被拒时前台服务通知只出现在 Task Manager，不出现在通知栏。
- 建议修法：在用户第一次发起同步或离线缓存时（Android 13+）用 ActivityResultContracts.RequestPermission() 申请 POST_NOTIFICATIONS，并在设置页提供打开系统通知设置的入口。
- 如何验证：只能靠设备验证。Android 13+ 设备全新安装（或 adb shell pm revoke io.github.lionelsy.zoteroreader android.permission.POST_NOTIFICATIONS 还原默认态），开始一次较长的同步后按 Home：通知栏没有同步通知；adb shell dumpsys activity services io.github.lionelsy.zoteroreader 可见前台服务仍在运行，系统的活动应用列表里有无说明的后台项。手动在系统设置里允许通知后重复，通知才出现。
- 现有测试覆盖：无。grep -rln "SyncForegroundService\|SyncController\|POST_NOTIFICATIONS" app/src/test app/src/androidTest 无结果。
- 关联条目：tests-docs-1（设置页承诺“通知栏会显示进度”、隐私政策未写前台服务与通知权限）。

### lifecycle-4

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/MainViewModel.kt:461`（构造期直接读 deps.prefs）；同文件 `:461-462`、`:617-620`、`:532-534`；`ZoteroOdApp.kt:81-84`、`:108-133`、`:171-219`；`MainActivity.kt:40`；`data/prefs/AppPreferences.kt:1123-1143`、`:1250-1326`、`:616`、`:1011-1044`、`:950-952`；`data/onedrive/OneDriveAuthManager.kt:142-154`、`:832-839`、`:917-928`
- 现象与后果：首帧所在的第一次组合在主线程上直接解引用 deps.prefs / deps.zoteroSync / deps.oneDriveAuth：只要 IO 预热还没做完，主线程就在 by lazy 锁上等完 Keystore 偏好初始化（主密钥、EncryptedSharedPreferences 创建、最多十余次解密），“首帧不被 Keystore 阻塞”的预热目标实际不成立；此外每次在主线程写一个偏好都会经 emitSnapshot() 做约 5 次解密。实际耗时本轮未测量。
- 证据摘要：
  - 1) ZoteroOdApp.kt:81-84、108-133 声称预热在 IO 上进行、首帧不被 Keystore 阻塞；prefs、zoteroSync、oneDriveAuth 等都是 SYNCHRONIZED 的 by lazy（:171-219）。
  - 2) MainViewModel 在首次组合时创建（MainActivity.kt:40 首次读 viewModel.settings），构造期属性初始化直接读 deps.prefs.collapsedCollectionKeys / pinnedCollectionKeys（MainViewModel.kt:461-462）以及 deps.prefs.settingsFlow、deps.zoteroSync、deps.oneDriveAuth.accountState、deps.oneDriveFiles.downloadStates（:617-620），与同文件 :532-534 “构造期间不读 prefs”的注释矛盾。
  - 3) AppPreferences(context) → initStores → createEncryptedSharedPreferences（MasterKey StrongBox 尝试、EncryptedSharedPreferences.create、探测、KeyInfo 检查，AppPreferences.kt:1123-1143、1250-1326）之后 _settingsFlow = MutableStateFlow(readSnapshot())（:616、1011-1044，读 5 个加密字段）；OneDriveAuthManager 构造期的 readAccountStateFromPrefs() 与 hasSessionMaterialLocked()（OneDriveAuthManager.kt:142-154、832-839、917-928）合计最多再读约 12 个加密字段。
  - 4) emitSnapshot() 被 setter 调用并在调用线程重算快照（AppPreferences.kt:950-952），主线程上的 saveOneDriveConfig、togglePdfNightInvert、signOut() 等都会触发。
- 建议修法：让首帧不触碰加密存储：折叠/置顶集合等通用偏好从普通 SharedPreferences 单独惰性读取（或经 settingsFlow 异步发布），ViewModel 构造里不解引用 deps.prefs 和 deps.oneDriveAuth；emitSnapshot() 改在 IO 上重算或减少解密次数。
- 如何验证：只能靠设备测量。adb shell am force-stop 后 adb shell am start -W 冷启动，用 Perfetto 或方法采样抓首帧前的主线程栈：应能看到 AppPreferences.<init> / EncryptedSharedPreferences / AndroidKeyStore 相关帧，且首帧在 Keystore 初始化完成之后才出现；再对比 adb shell dumpsys gfxinfo 的首帧耗时。本条只确认了代码路径，耗时没有量化。
- 现有测试覆盖：无。
- 备注：「清除数据、竞态与进程生命周期」方向的未覆盖范围里有一句“冷启动首帧被 Keystore 阻塞的实际耗时没有量化（见 startup-1）”。材料里没有编号为 startup-1 的条目，从描述看对应本条（这是汇总时的推断，材料没有明说）。

### reader-3

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/pdf/PdfViewerScreen.kt:807`（handleSwitchAttachment）；同文件 `:807-816`、`:620`、`:641-647`、`:949`、`:1638-1647`、`:683`、`:716-723`；`ui/pdf/EmbeddedPdfReaderBridge.kt:59-61`；`ui/MainViewModel.kt:1612`、`:1776`
- 现象与后果：原版 PDF 打不开（缓存损坏、受密码保护）或还在加载时点双语胶囊，双语副本不回到自己上次读到的页，而是从第 1 页打开，并把它的 `lastReadPage` 覆盖成 0。
- 证据摘要：
  - 1) `handleSwitchAttachment`（PdfViewerScreen.kt:807-816）：`val targetPageIndex = if (isBilingualPair) { if (pageCount > 0) { ...; pendingPageTransfer = PageTransferState(...) }; currentPageIndex }`；`pageCount = activeRenderer?.pageCount ?: 0`（:620），`pageCount <= 0` 时 `currentPageIndex` 恒为 0（:641-647）。
  - 2) 错误/加载态下顶栏仍然显示（`topBarVisible = controlsVisible || loadState !is Ready`，:949）和胶囊（:1638-1647）。
  - 3) 调用链：`onSwitchAttachmentWithPage(target, 0)`（EmbeddedPdfReaderBridge.kt:59-61）→ `switchPdfAttachmentInReader`（MainViewModel.kt:1612）→ `commitSwitchedPdfSession` 写入 `initialPage = pageIndex.coerceAtLeast(0)`（:1776）→ 阅读器没有 pending transfer，落到 `initialPage`（PdfViewerScreen.kt:683）→ 防抖 effect 写回（:716-723）。
- 建议修法：`pageCount <= 0` 时不要用 `currentPageIndex`，改用 `target.lastReadPage.coerceAtLeast(0)`（与普通切换一致）。
- 如何验证：只能靠设备验证：先把双语副本读到靠后的页并退出；把原版的缓存文件内容改成非 PDF 字节（或换一份受密码保护的原版）后打开原版，出现错误卡片后点胶囊「双语」，看是否停在第 1 页，退出后看详情页双语副本的「上次读到」。
- 现有测试覆盖：无。`PdfSwitchLifecycleContractTest.plainSwitchUsesTargetLastReadPageWhilePairUsesPendingPageTransfer` 与 `PdfReaderLogicTest.mapTransferredPage_*` 都不覆盖 `pageCount == 0` 分支。
- 关联条目：lifecycle-1（合并 reader-2）——上游成因不同（本条是切换时把 0 当成目标页），但下游同样经 initialPage 落位后由防抖 effect 写回。

### reader-5（合并：detail-settings-8）

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/MainViewModel.kt:1317`（openNoteByKey）；同文件 `:1317-1332`、`:1329`、`:1338-1345`；`data/db/LibraryDao.kt:554-589`（detail-settings-8 记的是 `:554-577`）；`ui/detail/ItemDetailPane.kt:1849`、`:1914`、`:2340`（NOTE_LOADING_INDICATOR_DELAY_MS）；`ui/MainScreen.kt:811-818`、`:713-722`
- 现象与后果：
  - reader-5：点「全屏」后要等整条笔记正文读完阅读器才出现，期间界面没有任何加载反馈；这段时间里再点另一条笔记，两条读取谁最后完成谁生效，可能打开的是先点的那条。
  - detail-settings-8：点“全屏”后到正文读完之前界面没有任何反馈；快速点击两条不同笔记会并发加载，谁后返回谁生效，阅读器可能停在先点的那条。评审文档 §3 的这条仍然存在。
- 证据摘要：
  - 1) `openNoteByKey`（MainViewModel.kt:1317-1332）每次直接 `viewModelScope.launch { val loaded = loadNoteSafely(noteKey); ...; _openNoteTarget.value = NoteViewerTarget(loaded, parentItemTitle) }`，没有请求序号也不保存 Job；失败只有 snackbar（:1329），进行中没有状态。
  - 2) `loadNoteSafely`（:1338-1345）对超过 350,000 字符的笔记走分块 `SUBSTR`（LibraryDao.kt:554-589）。
  - 3) 入口：「全屏」按钮（ItemDetailPane.kt:1849、:1914 → MainScreen.kt:811-818）和列表笔记行（MainScreen.kt:713-722）都只是直接调用，按钮没有 pending 态；在 MainViewModel、MainScreen、ItemDetailPane 中 grep `openingAttachmentKey|pdfOpening|isOpeningPdf` 无结果。
  - 4) 补充（detail-settings-8）：openNoteByKey 没有 generation 或 Job 取消上一次请求；LibraryDao.kt:554-577 超过 350K 字符的笔记走分块读取，时间窗口更大。ItemDetailPane.kt:1849、1914 的点击直接调用 onOpenFullScreen，没有加载态；NOTE_LOADING_INDICATOR_DELAY_MS（ItemDetailPane.kt:2340）已定义但未使用。
- 建议修法：
  - reader-5：保存当前打开任务的 Job 和请求 token，新点击取消旧读取并只允许最新请求写 `_openNoteTarget`；同时暴露加载中状态给「全屏」按钮。
  - detail-settings-8：openNoteByKey 保存上一次加载的 Job 并取消，只允许最新一次结果打开阅读器；点击后立即给出加载提示。
- 如何验证：
  - reader-5：只能靠设备验证：准备一条 350 KB 以上的长笔记和一条短笔记，先点长笔记的「全屏」立刻点短笔记的「全屏」，看最终打开的是哪条；同时观察点击后是否出现加载提示。
  - detail-settings-8：需真机：用两条含大量内嵌图片的超长笔记，快速连点两条的“全屏”，确认最终打开的是否为后点的那条；普通短笔记很难复现。
- 现有测试覆盖：无。在 app/src/test 下 grep `openNoteByKey` 无结果。

### reader-6

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/pdf/PdfReaderLogic.kt:274`（pdfDisplayFilename）；同文件 `:274-275`、`:282-310`（buildPdfPickerEntries）；`ui/pdf/PdfViewerScreen.kt:1860-1921`；`ui/detail/ItemDetailPane.kt:891-945`；`docs/attachment-match-contract.md §8.4`
- 现象与后果：同一条目下文件名相同的多份 PDF，在详情页「选择 PDF」和阅读器菜单里是几行完全一样的文字，用户无法分辨会打开哪一份。
- 证据摘要：
  - 1) `pdfDisplayFilename` 只返回 `attachment.filename.trim().ifBlank { "（附件 ${attachment.key} 缺少文件名）" }`（PdfReaderLogic.kt:274-275）；`buildPdfPickerEntries`（:282-310）每行只有 displayName 和 statusLabel（当前/下载中/下载失败/上次第 N 页/已离线）。
  - 2) 两个消费点也只渲染这两行：阅读器菜单 PdfViewerScreen.kt:1860-1921、详情页选择器 ItemDetailPane.kt:891-945。文件名相同且状态相同的行没有任何差异，Zotero 附件标题和 key 都不显示。
  - 3) docs/attachment-match-contract.md §8.4 只要求不得用标题冒充文件名，没有禁止把标题作为消歧的副行。
- 建议修法：主行仍用文件名；当候选里出现重复文件名时，追加副行显示 Zotero 附件标题（为空时显示短 key）。
- 如何验证：只能靠设备验证：给同一条目附上两份文件名相同、内容不同的 PDF 并同步，分别打开详情页「选择 PDF（2）」和阅读器更多菜单，看两行能否区分。
- 现有测试覆盖：无针对同名的用例。`PdfReaderLogicTest.buildPdfPickerEntries_listsEveryRealFilenameWithItsOwnState`、`buildPdfPickerEntries_neverUsesTitleAsTheFilename` 与 `PdfSwitchLifecycleContractTest.multiPdfEntryListsEveryRealFilenameInsteadOfGuessing` 固定了只显示文件名的行为。
- 关联条目：detail-settings-6（同一处的文件名在窄栏只显示一行、共同前缀长的无法区分；成因不同，未合并）。

### shell-2

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `MainActivity.kt:36`（enableEdgeToEdge）；`app/build.gradle.kts:156`；`app/src/main/res/values/themes.xml`；`ui/list/ItemListPane.kt:175-181`、`:312-317`；`ui/sidebar/LibrarySidebar.kt:124-131`；`ui/detail/ItemDetailPane.kt:285-290`、`:980-991`；`docs/device-matrix.md`（API35-01）
- 现象与后果：各栏只处理了状态栏（上）和导航栏（下）的内边距；横屏时手机挖孔位于屏幕左/右短边，列表栏左缘（或详情栏右缘）的内容会被前摄孔压住，侧边导航条机型上详情顶栏最右侧的 PDF 按钮也会被盖住。
- 证据摘要：
  - 1) MainActivity.kt:36 `enableEdgeToEdge()`；项目固定 androidx.activity:activity-compose:1.9.3（app/build.gradle.kts:156），其 EdgeToEdge.kt（从 Google Maven 下载的 1.9.3 源码 jar）:289-295 在 API 28–29 设 LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES，:325-331 在 API 30+ 设 LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS，横屏时窗口延伸进侧边挖孔区。
  - 2) `grep -rn` displayCutoutPadding、safeDrawing、windowInsetsPadding 在 app/src/main/java 无命中；values/themes.xml 未设置 cutout 模式。
  - 3) 实际使用的内边距：ItemListPane.kt:175-181 根 Column `.statusBarsPadding().imePadding()`、:312-317 LazyColumn `.navigationBarsPadding()`；LibrarySidebar.kt:124-131 同样只有上/下；ItemDetailPane.kt:285-290 根 Column 只有 `.statusBarsPadding()`，顶栏 Row（:980-991，pdfAction 在最右）只有 `.padding(horizontal = 10.dp)`。挖孔与侧边导航条的 inset 落在左右方向，没有任何栏消费。
- 建议修法：在 MainScreen 的工作区根 Row 统一消费 systemBars 与 displayCutout 的内边距（WindowInsets.windowInsetsPadding），各栏和顶栏去掉只管上/下的重复修饰符，并在真机横屏分别核对挖孔和三键导航。
- 如何验证：只能真机验证。API 30+ 带挖孔的手机：竖屏确认正常后转横屏，看列表栏左缘中部一到两行卡片的边框和标题首字是否被前摄孔压住；反向旋转再看详情栏右缘正文。切到三键导航横屏，看详情顶栏最右的「阅读 PDF / 选择 PDF」是否被侧边导航条盖住。
- 现有测试覆盖：无。docs/device-matrix.md 的 API35-01「横屏 inset 正确」状态为 notCovered。

### shell-4

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/sidebar/LibrarySidebar.kt:604`（分组名 Column）；同文件 `:146`、`:545-551`、`:551`、`:555-571`、`:574-593`、`:595-602`、`:604-613`、`:622-629`、`:632-653`；`ui/MainScreen.kt:141`、`:891-895`
- 现象与后果：三栏布局的内联侧栏固定 252dp，分组行里固定的缩进、48dp 箭头位、图标、计数和 38dp 离线缓存按钮把分组名挤成几个字，层级深的分组几乎读不出名字，同名前缀的分组无法区分；离线缓存按钮点击区只有 38dp，且嵌在整行点击区内无法外扩。
- 证据摘要：
  - 1) MainScreen.kt:141 `THREE_PANE_SIDEBAR_WIDTH_DP = 252`，:891-895 按此宽度放置侧栏。
  - 2) LibrarySidebar.kt：:146 LazyColumn 左右 contentPadding 各 12dp；:551 行内边距 start 6 / end 4；:555-571 每层缩进 7+1+6=14dp（最多 5 层）；:574-593 展开箭头或占位固定 48dp；:595-602 图标 16dp 加 7dp；:604-613 分组名 `weight(1f)`、`maxLines = 1`、省略；:622-629 计数加 2dp；:632-653 `Box(Modifier.size(38.dp)...clickable(onClick = onPrefetchClick))`，其外层 Row（:545-551）自身 clickable。
  - 3) 按源码静态计算，名称可用宽度约等于 107 − 14×深度 − 计数宽度 dp：顶层约 76–101dp（约 6–7 个汉字），第 3 层约 34–59dp，第 5 层约 6–31dp，200% 字号再减半。抽屉形态 284dp 多 32dp，问题较轻。
- 建议修法：把离线缓存收进行尾的更多菜单或只在选中行显示，缩小缩进，或让箭头位与整行合并；常驻的行内按钮保持不小于 48dp。
- 如何验证：只能真机验证。平板或把窗口调到 1002dp 以上展开内联侧栏，建 3–5 层嵌套、名字 10 个汉字以上的分组，看名称省略到只剩几个字；点行尾云朵图标，确认是否容易误触成切换分组。
- 现有测试覆盖：无（CollectionExpansionTest 只覆盖展开逻辑）。

### shell-5

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/list/ItemListPane.kt:875`（PaperListCard 的 Surface）；同文件 `:872-873`、`:875-883`、`:888-897`；`ui/sidebar/LibrarySidebar.kt:490-496`、`:545-551`、`:695-711`、`:794-801`；`ui/detail/ItemDetailPane.kt:897`；`ui/pdf/PdfViewerScreen.kt`
- 现象与后果：「当前选中/当前筛选」只用底色、加粗和左侧色条表达，没有写进无障碍语义：TalkBack 用户听不出侧栏哪一项是当前筛选、双栏列表里哪一篇正显示在详情、标签「手动 / 手动 + 自动」选的是哪个。
- 证据摘要：
  - 1) ItemListPane.kt:875-883 PaperListCard 的 Surface 只有 `clickable(onClick = onClick)`，selected 仅决定 :872-873 的颜色和 :888-897 绘制的色条，没有 selected 语义。
  - 2) LibrarySidebar.kt 同样只用 selected 改颜色/字重：QuickViewRow :490-496、CollectionTreeRow :545-551、TagBrowserRow :794-801、TagModeSegment :695-711。
  - 3) `grep -rn` selected 语义在 ui/ 下只出现在 ItemDetailPane.kt:897 和 PdfViewerScreen.kt（PDF 选择器、工具栏开关），列表与侧栏没有。review「小控件与对比度」里「选中态也应通过语义表达」仍成立。
- 建议修法：给这些行加 `semantics { selected = ... }`（可选中行改用 selectable/selectableGroup），分段控件用 Role.Tab 加 selected。
- 如何验证：只能真机验证。开启 TalkBack：双栏下点选一篇文献后逐行滑动，看列表行是否朗读「已选中」；打开抽屉逐行听当前筛选行有无选中播报；再听「手动 / 手动 + 自动」分段。
- 现有测试覆盖：无（ReaderOverlayFocusPolicyTest 只覆盖全屏阅读层与设置层）。
- 备注：「主界面、列表与尺寸适配」方向的未覆盖范围里把“选中态无语义”记为 a11y-selected-1，从描述看对应本条（材料没有明说编号对应关系）。

### shell-6

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/list/ItemListPane.kt:586`（排序菜单项）；同文件 `:586-611`、`:522-549`、`:569`、`:522`；`ui/list/ListOrdering.kt:30`、`:76`
- 现象与后果：排序菜单不向读屏播报当前排序；在「最近阅读」里选择任何排序都不生效，菜单却照样打勾，用户会以为列表已按所选方式排序。
- 证据摘要：
  - 1) ItemListPane.kt:586-611（折叠态 :522-549）的 DropdownMenuItem 没有 selected 语义，对勾 Icon 为 `contentDescription = null`，当前项只靠字重和颜色；排序按钮在所有非笔记视图显示（:569 `if (!isNotesView)`、:522）。
  - 2) ListOrdering.kt:30 把 RECENTLY_READ 标为 Preordered.RECENCY，ListOrdering.kt:76 对 RECENCY 直接返回 rows，ListOrderingTest.applyOrder_recencyIsNeverResorted（:126-137）固定了「最近阅读不重排」。即控件可见可选，但结果被忽略。
- 建议修法：菜单项加 `semantics { selected = order == sortOrder }` 并标为单选；「最近阅读」视图隐藏排序按钮或注明固定按阅读时间排序。
- 如何验证：真机：进入「最近阅读」，点排序选「标题 A–Z」，看列表顺序不变而菜单对勾在「标题 A–Z」上；用 TalkBack 打开排序菜单逐项听有无选中播报。
- 现有测试覆盖：ListOrderingTest.applyOrder_recencyIsNeverResorted 固定了「最近阅读不重排」（有意设计）；菜单的可朗读状态无测试。

### shell-7

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/MainScreen.kt:925`（ModalNavigationDrawer）；同文件 `:924-958`、`:962-1001`、`:859-868`、`:1231-1255`；`ui/sidebar/LibrarySidebar.kt:755-762`；`ui/list/ItemListPane.kt:454-462`
- 现象与后果：抽屉打开时被遮住的工作区没有移出无障碍树，TalkBack 可以滑到并激活抽屉后面的搜索框和列表项；侧栏的标签筛选框没有可朗读名称，只读作「文本输入框」。
- 证据摘要：
  - 1) MainScreen.kt:924-958 与 :962-1001 的 ModalNavigationDrawer 只在 Compact 分支切 gesturesEnabled，没有任何随 drawerState 给工作区加 clearAndSetSemantics 的处理（全屏阅读/设置层有：:859-868、:1231-1255）。
  - 2) material3 1.3.1（BOM 2024.12.01，从 Google Maven 下载的源码 jar）NavigationDrawer.kt 只给抽屉 `paneTitle = navigationMenu`（:371-372）和遮罩「关闭抽屉」语义/点击（:1142-1159），不移除后方内容。
  - 3) LibrarySidebar.kt:755-762 TagFilterInput 的 BasicTextField 没有 contentDescription，占位文字是兄弟 Text；同一问题在主搜索框已修（ItemListPane.kt:454-462 的注释与实现）。
- 建议修法：drawerState 非 Closed 时给工作区加 `clearAndSetSemantics { }`（与覆盖层同一做法）；给标签筛选框加 contentDescription「筛选标签」。
- 如何验证：只能真机验证。开启 TalkBack，手机竖屏从左缘滑出抽屉，从抽屉最后一项继续向前滑，看焦点是否落到被遮住的列表项、双击是否真的选中了文献；再聚焦「搜索标签…」输入框，听是否只读「文本输入框」。
- 现有测试覆盖：无（ReaderOverlayFocusPolicyTest 的 readerOverlaysEstablishAnExplicitAccessibilityBoundary 等只覆盖阅读/设置覆盖层）。

### shell-8

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/MainViewModel.kt:446`（navigationFilter 等内存状态）；同文件 `:446-473`、`:2945-2955`；`ui/MainScreen.kt:333`；`app/src/main/AndroidManifest.xml:41-44`
- 现象与后果：筛选、搜索词、排序、选中项和侧栏开关只存在内存里：进程被系统回收后恢复时全部回到默认，但列表滚动位置被恢复，于是落在「全部文献」的中段；排序偏好每次冷启动都要重选。
- 证据摘要：
  - 1) MainViewModel.kt:446-473 的 navigationFilter/searchQuery/sortOrder/selectedItemKey/isSidebarVisibleOnExpanded 都是 MutableStateFlow；Factory（:2945-2955）不接收 SavedStateHandle，`grep -rn` SavedStateHandle、onSaveInstanceState 在 app/src/main/java 无命中；sortOrder 只出现在 ui/ 的四个文件，AppPreferences 无对应字段。
  - 2) 对照 MainScreen.kt:333 `rememberLazyListState()`（rememberSaveable，ScrollRestoreContractTest.kt:18-35 固定其 index+offset 往返）：布局层状态被恢复而数据层的筛选没有。
  - 3) AndroidManifest.xml:41-44 的 configChanges 只覆盖旋转/折叠，不覆盖进程回收。
- 建议修法：用 SavedStateHandle 保存 navigationFilter、searchQuery、sortOrder、selectedItemKey 与侧栏开关，排序偏好写入 prefs；或在筛选未恢复时把列表滚回顶部。
- 如何验证：真机：开发者选项打开「不保留活动」，进入某分组并下滑两屏、排序选「标题 A–Z」，回桌面后重新进入，会看到「全部文献」且停在中段、排序回到「最近添加」；低内存回收后从桌面图标重进同理。
- 现有测试覆盖：无。
- 关联条目：shell-1（筛选/搜索切换时沿用旧滚动位置）。

### detail-settings-4

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/settings/SettingsScreen.kt:891`（“验证并保存”的点击处理）；同文件 `:887-897`、`:790`、`:737`；`ui/MainViewModel.kt:2155-2177`
- 现象与后果：点“验证并保存”的瞬间就清空 API Key 输入框并清掉剪贴板，验证失败（断网、超时、权限不足）后字段已空，用户必须回浏览器重新复制 Key；上方的说明还写着“验证成功后会自动清掉剪贴板里的 Key”，与实际不符。
- 证据摘要：
  - 1) SettingsScreen.kt:887-897 `onValidateAndSaveZoteroApiKey(candidate); clearClipboardIfMatches(context, candidate); zoteroKeyInput = ""` 三步同步执行；MainViewModel.kt:2155-2177 的校验是异步的，失败只把 _zoteroKeyValidation 置为 Error(msg)，不恢复输入。
  - 2) SettingsScreen.kt:790 文案“验证成功后会自动清掉剪贴板里的 Key”；输入框为密码样式（737），失败后也无法核对内容。
- 建议修法：失败时保留输入内容，只在 Success 后清空输入框与剪贴板，与文案一致。
- 如何验证：需真机：开飞行模式，粘贴 Key 后点“验证并保存”，看到失败提示时输入框已清空，切到浏览器确认剪贴板里的 Key 已不在。
- 现有测试覆盖：无。

### detail-settings-5

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/detail/ItemDetailPane.kt:1778`（笔记卡片头部 Row）；同文件 `:1778-1870`、`:952-993`；`ui/MainScreen.kt:145`、`:163-165`
- 现象与后果：笔记卡片头部仍是“图标 + 标题 + 展开预览 + 全屏”单行排布，没有像顶栏那样套用 detailRowsMustWrap；在约 291dp 的 Medium 右栏里标题只剩约 70dp，系统字号变大后“更新于 …”折成多行，2 倍字号时标题列宽度趋近于 0、日期逐字竖排。评审文档 §3 的这条仍然存在。
- 证据摘要：
  - 1) ItemDetailPane.kt:1778-1870：Row 内 Column(weight 1f) 之后依次是“展开预览”（padding 10+10，labelSmall 11sp）、Spacer 6、“全屏”（padding 10+10 + 图标 13 + 文字）。
  - 2) 固定宽度按代码推算：1.0 倍字号约 153dp，1.3 倍约 173dp，2.0 倍约 219dp；600dp 窗口下右栏 291dp（MainScreen.kt:145、163-165），卡片内容宽 291-40-28=223dp，标题列分别剩约 70、50、4dp。
  - 3) 顶栏已用 AdaptiveLayoutPolicy.detailRowsMustWrap 换行（ItemDetailPane.kt:952-993），笔记头部没有。宽度为按 dp/sp 推算，未在真机量取。
- 建议修法：detailRowsMustWrap 为真时把“展开预览 / 全屏”放到标题下方的第二行，或把整行改为 FlowRow。
- 如何验证：需真机：在 600dp 宽窗口（平板分屏）打开有多条笔记的文献，分别在默认、1.3 倍、2 倍系统字号下查看笔记卡片的标题和“更新于”行。
- 现有测试覆盖：无；`ui/pdf/PdfAccessibilityContractTest.kt:226` cancelAndNoteActionsReachThe48DpLayoutTarget 只断言这些控件的最小高度，`ui/AdaptiveLayoutPolicyTest.kt:195-208` 只测顶栏的换行策略。

### detail-settings-6

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/detail/ItemDetailPane.kt:1435`（附件状态标签）；同文件 `:1435-1441`、`:1415-1421`、`:1984-2039`、`:1448-1454`、`:901-910`；`ui/pdf/PdfReaderLogic.kt:274-275`
- 现象与后果：窄右栏下几处单行文本被硬裁切：附件状态“需连接 OneDrive 或本地文件夹”在默认字号的 291dp 右栏就显示不全且没有省略号；带页标的批注卡片头部“定位”被挤出卡片；多份 PDF 的文件名只显示一行，共同前缀长的文件名在卡片和菜单里显示成相同前缀，无法区分。
- 证据摘要：
  - 1) ItemDetailPane.kt:1435-1441 与 1415-1421 的状态标签是 `maxLines = 1, softWrap = false` 且未设 overflow（默认 Clip）；文字可用宽度按代码推算约 111dp（291-40-28-40-12-44-16），“需连接 OneDrive 或本地文件夹”按 labelSmall 11sp 约 150dp。
  - 2) 1984-2039 批注头部 Row 依次是图标、页标 chip、类型、Spacer(weight)、图标、“定位”（无 maxLines）；页标形如“PDF 第 12 页 · 页标 3678”时固定宽度合计约 259dp，超过卡片内容宽 223.5dp，排在最后的“定位”可用宽度为负。
  - 3) 1448-1454 与 901-910 的文件名 `maxLines = 1` 加省略号，可用宽度约 127dp，pdfDisplayFilename 只显示文件名、不显示附件标题（PdfReaderLogic.kt:274-275）。宽度为按代码推算，未在真机量取。
- 建议修法：状态标签允许换行或补 overflow = TextOverflow.Ellipsis；批注头部改 FlowRow 或给“定位”固定不压缩的宽度；文件名给两行并在第二行显示附件标题。
- 如何验证：需真机：600dp 宽窗口、未连接 PDF 来源时看附件卡片的状态文字；对一篇页标不等于物理页码的期刊论文看批注卡片右上角；对两份文件名前缀相同的 PDF 看卡片和“选择 PDF（N）”菜单。
- 现有测试覆盖：无。
- 关联条目：reader-6（同一条目下文件名完全相同的多份 PDF 无法区分；成因不同，未合并）。

### detail-settings-7

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `ui/settings/SettingsScreen.kt:490`（“保存路径”的点击处理）；同文件 `:489-496`；`ui/MainViewModel.kt:2250-2261`、`:538`；`ui/MainScreen.kt:507-523`
- 现象与后果：点一次“保存路径”会先后弹出两条含义相同的成功提示。评审文档 §3 的这条仍然存在。
- 证据摘要：
  - 1) SettingsScreen.kt:489-496 调用 onSaveOneDriveConfig 后紧接 onCopyFeedback("已保存 OneDrive 应用 ID 与路径")；MainViewModel.kt:2250-2261 保存后在路径未变时 emitSnackbar("OneDrive 路径配置已保存")。
  - 2) _snackbarMessages 是 SharedFlow（MainViewModel.kt:538），MainScreen.kt:507-523 逐条 showSnackbar，两条会先后各显示一次。
- 建议修法：删除其中一处，建议保留 ViewModel 的一处。
- 如何验证：需真机：在设置页改一下 PDF 文件夹后点“保存路径”，观察底部连续出现两条“已保存”提示。
- 现有测试覆盖：无。

### tests-docs-3

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `app/src/test/java/io/github/lionelsy/zoteroreader/ui/pdf/PdfAccessibilityContractTest.kt:119`（共 17 个测试文件、71 个 @Test，分布见证据）；`README.md:181`
- 现象与后果：71 个 @Test 不执行被测代码，只读 src/main 源码文本做字符串包含与先后顺序断言；其中 12 个测试方法的 14 行正向断言钉死 Compose 文件里的中文字面量，界面文案一旦改成 stringResource 就会全部失败并挡住 CI，而 README 把这些行为称为已被 JVM 回归测试覆盖。
- 证据摘要：
  - 1) 按“读取 src/main/java 且方法体调用 source()/blockAfter()/blockBetween()”统计：17 个测试文件、71 个 @Test（占 563 的 12.6%），约 436 处字符串 pin。
  - 2) 分布：DetailActionSelectionGateContractTest 5/6、DetailAnnotationWiringContractTest 5/5、P02RegressionContractTest 7/7、P04QueryListContractTest 5/5、ReaderOverlayFocusContractTest（位于 ui/ReaderOverlayFocusPolicyTest.kt）3/3、ReaderRequestCancellationTest 6/11、AdaptiveLayoutPolicyTest 1/19、P04PdfRenderContractTest 4/4、PdfSplitPaneStateTest 3/22、UiCopyTest 2/16、PdfSplitNoteBodyControllerTest 1/13、PdfSwitchLifecycleContractTest 7/7、PdfAccessibilityContractTest 11/13、PdfAttachmentSwitchDiscardContractTest 4/4、NoteReaderFontAndLanguageTest 1/18、LocalMirrorConnectionTruthRegressionTest 4/11、LibraryDatabaseAndQueryStressTest 2/20（后者读 AppDatabase.kt、schema JSON 与 KSP 生成的 AppDatabase_Impl.java，是其中唯一有交叉校验意义的）。
  - 3) 会随字符串资源化失败的 14 行：DetailAnnotationWiringContractTest.kt:171（ItemDetailPane.kt:2323“正在加载所选文献…”）、:80（ItemDetailPane.kt:617“批注所属 PDF 不可用”）；P02RegressionContractTest.kt:169（MainScreen.kt:1293“正在读取本地副本”）；PdfAccessibilityContractTest.kt:119（PdfViewerScreen.kt:1491“页，正在加载”）、:130（PdfViewerScreen.kt:2330 contentDescription = "页码导航"）、:246（ItemDetailPane.kt:1624“取消下载”）、:330（MainScreen.kt:1048 paneTitleText = "设置"）、:339（ItemListPane.kt:458、460 两个搜索框占位）、:367 与 :371（“用外部阅读器打开”）；PdfSwitchLifecycleContractTest.kt:113（ItemDetailPane.kt:880“选择 PDF（”）、:125（“双语副本”）、:153（SettingsScreen.kt:1581“正在检查文件夹权限”）；LocalMirrorConnectionTruthRegressionTest.kt:223（SettingsScreen.kt:1494“读取权限已失效”）。
  - 4) 另有 5 处钉的是 MainViewModel 的消息常量（DetailActionSelectionGateContractTest.kt:135-137、DetailAnnotationWiringContractTest.kt:61、P02RegressionContractTest.kt:89、PdfSwitchLifecycleContractTest.kt:177、LocalMirrorConnectionTruthRegressionTest.kt:153）。
  - 5) 脆弱点：锚点包含缩进和注释原文（DetailActionSelectionGateContractTest.kt:70-71 的分隔注释、ReaderOverlayFocusPolicyTest.kt:147 与 :156 的“// Focus the pane container”“// Same return contract”、PdfAccessibilityContractTest.kt:230 的注释锚点），取块窗口达 12,000–20,000 字符（PdfAccessibilityContractTest.kt:27、:200），改一个局部变量名、移动一个方法或重排注释都会让 check.yml 变红。
  - 6) 名不副实：PdfAccessibilityContractTest.kt:268-285 名为 everyInteractiveTargetInTheWorkspaceClears48Dp，实际只断言 5 个文件不含 heightIn(min = 36.dp) 与 .size(36.dp)；UiCopyTest.kt:423-425 用 indexOf("Button(") 判断“填充按钮在前”，该子串同样命中 TextButton( 与 OutlinedButton(。
  - 7) 正则扫描恒真式（assertTrue(true)、assertEquals(a, a)）与无断言用例为 0 处，测试方法体完全重复为 0 组，问题集中在“只 grep 不执行”。
  - 8) README.md:181 写“新增 JVM 回归测试覆盖上述数据正确性、布局策略…”，而其中“切换文献不再串上一篇”“焦点与 TalkBack”“多 PDF 入口列真实文件名”等条目的自动化覆盖只有这些源码 grep。
- 建议修法：把这些契约改成会执行代码的测试：把开关与顺序逻辑抽成纯函数再测，或用 Robolectric/Compose UI 测试；至少让断言引用 R.string 或 UiCopy 常量而不是中文字面量，并去掉依赖缩进和注释的锚点。
- 如何验证：只能靠运行测试验证（本轮按约束未运行 Gradle）。任选一处：把 ui/detail/ItemDetailPane.kt:2323 的 Text("正在加载所选文献…") 改成 stringResource(R.string.detail_loading)（文本不变）后执行 ./gradlew :app:testDebugUnitTest，DetailAnnotationWiringContractTest.detailPaneAndActionsAreGatedByTheSelectedItemKey 会因找不到带引号的字面量而失败；或只在 MainViewModel.toggleItemReadStatus 里改一个局部变量名，观察 check.yml 变红。
- 现有测试覆盖：无；这些就是测试本身，同一行为没有任何设备测试覆盖。

### tests-docs-4

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `app/src/test/java/io/github/lionelsy/zoteroreader/data/onedrive/OfflineCacheTruthRegressionTest.kt:83-101`（unreadableFileIsNotOffline）；`app/build/test-results/testDebugUnitTest/TEST-io.github.lionelsy.zoteroreader.data.onedrive.OfflineCacheTruthRegressionTest.xml`；`docker/Dockerfile`；`docker-build.sh:53-62`；`CONTRIBUTING.md:14`、`:48`；`data/onedrive/OneDriveFileManager.kt:2631-2636`；`docs/release/candidate-freeze.md:140`
- 现象与后果：报告里唯一被跳过的用例 unreadableFileIsNotOffline 用 JUnit Assume 要求操作系统真的拒绝读取；仓库规定的本地门控在 Docker 里以 root 运行，root 永远读得到，所以这条在 docker-build.sh 门控里从不执行，“存在但不可读的文件不算离线”这一分支在本地门控没有验证。
- 证据摘要：
  - 1) app/build/test-results/testDebugUnitTest/TEST-io.github.lionelsy.zoteroreader.data.onedrive.OfflineCacheTruthRegressionTest.xml：tests="6" skipped="1"，<testcase name="unreadableFileIsNotOffline"> 下只有 <skipped/>（无消息），聚合 563/0/0/1，hostname="672064575c92"（容器 ID）。
  - 2) 源码 :90-91：assumeTrue("could not remove read permission", locked.setReadable(false, false)) 与 assumeFalse("process can read the locked file", locked.canRead())，注释 :88-89 写明 Root/CI environments may read anything。
  - 3) docker/Dockerfile 全文 116 行没有 USER，docker-build.sh:53-62 的 docker run 没有 --user，容器以 root 运行；推断 root 下 setReadable 成功而 canRead() 仍为 true，第二条 assume 不成立（报告无消息，未能实测是哪一条）。
  - 4) CONTRIBUTING.md:14 规定“发布候选与本地 Gate 统一走 docker-build.sh”，Gradle 对 skipped 不报错。
  - 5) 该分支只有这条用例：其余测试只覆盖 null、目录和空文件（同文件 :78-79、:115），OneDriveFileManager.isReadableLocalFile（data/onedrive/OneDriveFileManager.kt:2631-2636）的“存在但不可读”没有别的测试。
  - 6) docs/release/candidate-freeze.md:140 用 grep -rn "@Ignore" 得出“无跳过测试”，与报告的 skipped=1 不符；CONTRIBUTING.md:48 明文禁止“跳过失败用例”。
  - 7) GitHub Actions 的 ubuntu runner 不是 root，该用例在 CI 上大概率会执行，但 check 工作流不上传测试报告，无法从运行记录确认。
- 建议修法：让容器以非 root 用户跑测试（Dockerfile 加 USER 或 docker run 加 --user），或把这条用例改成不依赖文件系统权限的注入式判断；candidate-freeze 的检查改为读取 XML 的 skipped 计数。
- 如何验证：聚合 app/build/test-results/testDebugUnitTest/*.xml 的 skipped 属性（本轮为 1，且落在 unreadableFileIsNotOffline）；docker run --rm zoterood-android-builder:latest id -u 应返回 0（本轮未运行 Docker）；在 macOS 非 root 下执行 ./gradlew :app:testDebugUnitTest --tests '*OfflineCacheTruthRegressionTest'，报告里该用例应不再 skipped。
- 现有测试覆盖：无；该用例自身在 Docker 门控中被跳过。

### tests-docs-5

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `app/src/androidTest/java/io/github/lionelsy/zoteroreader/ui/OnboardingSmokeTest.kt:101`；`CONTRIBUTING.md:47`；`docs/architecture.md:375`；`docs/onboarding-test-plan.md:538`、`:564`；`app/build.gradle.kts:83`、`:133-137`、`:199-208`；`.github/workflows/check.yml:56`；`.github/workflows/release.yml:80`；`docker-build.sh:15`；`README.md:185`；`CHANGELOG.md:17`；`ui/sidebar/UiCopy.kt:135`；`app/src/androidTest/java/io/github/lionelsy/zoteroreader/` 下的 SecretStoreInstrumentedTest.kt、MigrationInstrumentedTest
- 现象与后果：3 个仪器测试类所需的依赖在静态上齐备，但从未被编译或运行，仓库里没有任何入口（CI、docker-build.sh、脚本、文档）去跑它们；多份文档仍写“没有 app/src/androidTest/”，贡献者因此被要求把设备项一律标成未覆盖。冒烟测试还依赖一个已无人引用的字符串资源。
- 证据摘要：
  - 1) 依赖齐备：app/build.gradle.kts:83 testInstrumentationRunner 为 AndroidJUnitRunner；:133-137 把 app/schemas 挂成 androidTest assets（io.github.lionelsy.zoteroreader.data.db.AppDatabase/1.json、2.json、3.json 存在）；:199-208 androidTest 依赖齐全。
  - 2) 三个类引用的主代码符号逐项核对均可解析：ItemListPane 与 SettingsScreen 的具名参数（ui/list/ItemListPane.kt:100-160、ui/settings/SettingsScreen.kt:232-273）、OneDriveFileManager(context, database, prefs, authService) 次构造（data/onedrive/OneDriveFileManager.kt:910）、AppPreferences(context)（data/prefs/AppPreferences.kt:596）、ItemCoreDetails 字段（data/db/LibraryModels.kt:160）、ZoteroOdApplication.prefs 与 oneDriveAuth（ZoteroOdApp.kt:175、:194）、AttachmentEntity.isPdf（data/db/Entities.kt:148）；种子 INSERT 覆盖 v1 schema 的全部 NOT NULL 列。
  - 3) 从未编译：app/build 下没有任何 androidTest 或 debugAndroidTest 产物；.github/workflows/check.yml:56、release.yml:80、docker-build.sh:15 的任务都不含 androidTest；scripts/*.sh 没有 am instrument 或 connectedDebugAndroidTest；本机 java -version 报 Unable to locate a Java Runtime、adb 不在 PATH、没有 ~/Library/Android/sdk；Docker 镜像没有模拟器也没有设备直通。
  - 4) 文档相反：CONTRIBUTING.md:47“仓库没有 app/src/androidTest/，设备项需要在 PR 中标注未覆盖”，docs/architecture.md:375、docs/onboarding-test-plan.md:538、:564 同样写不存在；README.md:185 与 CHANGELOG.md:17 则写存在 3 类 9 个 @Test（实际 MigrationInstrumentedTest 2 + SecretStoreInstrumentedTest 4 + OnboardingSmokeTest 3）。
  - 5) OnboardingSmokeTest.kt:101 用 R.string.guide_step3_action（“去连接”）找第三条路径的按钮，但主代码没有任何地方引用该资源（grep 'R.string.guide_step3_action' 为 0 处）；卡片实际显示的是 Kotlin 常量 FirstRunGuideCopy.ONEDRIVE_ACTION_CONNECT = "去连接"（ui/sidebar/UiCopy.kt:135），两处文本相同才碰巧成立。
  - 6) SecretStoreInstrumentedTest.kt:74-90 与 :317-343 在 @Before/@After 删除目标应用的 zotero_od_secure_secrets、zotero_od_general_prefs 和默认主密钥别名，类注释 :59-61 要求单独进程运行；在与已配置的 debug 安装同一台设备上整包运行会清掉真实 Key 与 OneDrive 登录。
- 建议修法：在 CONTRIBUTING 与测试计划里写明运行方式（宿主 JDK 17 + SDK 35 + 设备或模拟器，./gradlew :app:connectedDebugAndroidTest；SecretStoreInstrumentedTest 用 -Pandroid.testInstrumentationRunnerArguments.class=… 单独跑），至少在 Docker 门控里加 :app:assembleDebugAndroidTest 保证可编译；把 guide_step3_action 的断言改为 FirstRunGuideCopy.ONEDRIVE_ACTION_CONNECT 或删除该死资源。
- 如何验证：只能靠设备或模拟器：./gradlew :app:connectedDebugAndroidTest（需宿主 JDK 17 与 SDK 35）。先在没有真实凭据的设备上单独跑 SecretStoreInstrumentedTest，否则会清掉已配置 debug 安装的 Key 与 OneDrive 登录。静态复核：grep -rn androidTest .github/workflows docker-build.sh scripts 应无运行入口；find app/build -iname '*androidTest*' 应无产物。
- 现有测试覆盖：无；这 3 个类自身从未执行。
- 关联条目：tests-docs-7（多份文档写“没有 androidTest”的那一句与本条重叠，其余过期表述不同，未合并）。

### tests-docs-6

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `NOTICE:3`（随包副本 `app/src/main/assets/licenses/NOTICE` 逐字节相同）；`NOTICE:10`、`:46-47`、`:271`、`:357-358`、`:403-407`、`:442-444`、`:479-489`；`version.properties`；`ui/settings/SettingsScreen.kt:2035`、`:2284-2365`；`app/build/outputs/apk/release/app-release-unsigned.apk`；`.github/workflows/release.yml:145-154`、`:174-180`；`app/src/main/assets/licenses/INDEX.txt`；`docs/releasing.md:576`
- 现象与后果：随 APK 打包并计划作为 Release 资产的 NOTICE 仍写 1.0.0 草稿、“应用没有开源许可页面”“APK 内没有许可证全文”“未确认前不应发布”，还把 1.0.0 构建的包名写成了新包名；用户在“查看开源许可”里读到的说明与所在页面自相矛盾。
- 证据摘要：
  - 1) NOTICE:3 写“ZoteroOneDriveAndroid 1.0.0”，:10 写“P02 草稿（2026-12-03）”，而 version.properties 为 versionCode=2、versionName=1.0.1。
  - 2) :442-444 写“当前应用没有开源许可页面…无命中（grep exit=1）”，但 ui/settings/SettingsScreen.kt:2035 有“查看开源许可”按钮，:2284-2365 是许可阅读页。
  - 3) :357-358 写“当前 APK 内没有这份文本”，:403-407 写“APK 内只有 OkHttp PSL NOTICE…没有 Apache-2.0、BSD-3-Clause 或 MPL-2.0 的全文”，:271 写“assets/ 条目 3”，而 unzip -Z1 app/build/outputs/apk/release/app-release-unsigned.apk 列出 assets/licenses/ 下的 INDEX.txt、LICENSE、MPL-2.0.txt、NOTICE、okhttp-publicsuffix-NOTICE.txt、protobuf-BSD-3-Clause.txt。
  - 4) :479-489（§7.10）写“发布阻断项…release.yml:115-121 的上传步骤只包含 apk 与 SHA256SUMS.txt…未确认前不应发布”，而 .github/workflows/release.yml:145-154、:174-180 暂存并上传 LICENSE、NOTICE、三份第三方文本与 SHA256SUMS.txt。
  - 5) :46-47 称 1.0.0 产物的 output-metadata.json 里 applicationId 是 io.github.lionelsy.zoteroreader，但导入基线提交的 applicationId 是改名前的旧包名（改名提交对 144 个文件做了全局替换，旧包名不重新写入仓库；这两个提交在 2026-12-06 压缩后都不在仓库里）。
  - 6) app/src/main/assets/licenses/INDEX.txt 维护规则 4 与 docs/releasing.md:576 都承认 NOTICE §7.3、§7.10 待同步，但 NOTICE 原样随包：cmp NOTICE app/src/main/assets/licenses/NOTICE 一致。
- 建议修法：更新 NOTICE 的版本、§1.3、§3.4、§4A、§5.3、§7.3、§7.10，使其描述“许可全文已随 APK 打包并有离线入口”的现状，并把 1.0.0 产物的包名记录改成「改名前的包名」（旧包名不重新写入仓库，可指向 CHANGELOG 的「包名变更」与 docs/decisions.md 的 D-16）；改完同步到 app/src/main/assets/licenses/。
- 如何验证：真机：设置 › 隐私政策 › 查看开源许可 › NOTICE，首行显示“ZoteroOneDriveAndroid 1.0.0”，§7.3 写“当前应用没有开源许可页面”。静态：cmp NOTICE app/src/main/assets/licenses/NOTICE；unzip -Z1 app/build/outputs/apk/release/app-release-unsigned.apk | grep '^assets/licenses/'。
- 现有测试覆盖：无；release.yml 只校验字节一致，不校验内容时效。

### tests-docs-7

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `CONTRIBUTING.md:3`（另见 `:43`、`:47`）；`SECURITY.md:7`；`README.en.md:21`、`:28`、`:192`、`:222`；`CHANGELOG.md:16`、`:44`、`:55`；`docs/architecture.md:18`、`:375`、`:399`、`:418`、`:420`；`PRIVACY.md:287`；`.github/ISSUE_TEMPLATE/bug_report.yml:9`
- 现象与后果：多份面向贡献者和用户的文档仍写“1.0.0 技术预览”“没有 CI 运行记录”“没有 androidTest”“assembleRelease 没有 signingConfig”“设置页没有隐私入口”“22 个测试类 220 个 @Test”，与仓库现状相反；CHANGELOG 没有 1.0.1 小节。贡献者会被引到不存在的章节，用户读到的英文概览与中文 README 互相矛盾。
- 证据摘要：
  - 1) CI 记录：gh run list --repo Lionelsy/zotero-reader-android 显示 check 在最早的两次推送（2026-12-04T08:49Z 与 12:27Z）上 success；SECURITY.md:7“这两个工作流目前只有定义、没有运行记录”、CONTRIBUTING.md:3“仓库内没有运行记录”、README.en.md:28 与 :192“no run record”、docs/architecture.md:399、bug_report.yml:9“没有 CI 通过记录”均已过期（release.yml 确无运行记录，这部分仍成立）。
  - 2) 版本：CONTRIBUTING.md:3 与 bug_report.yml:9 写 1.0.0 技术预览，version.properties 为 1.0.1；PRIVACY.md:3-4 写文档版本 1.0.1、2026-12-04，:287 写“本文本版本为 1.0，更新日期为 2026-12-03”。
  - 3) 签名：CONTRIBUTING.md:43、CHANGELOG.md:16、README.en.md:21、docs/architecture.md:418 写 assembleRelease 没有 signingConfig，而 app/build.gradle.kts:86-95、:100-102 已是可选签名（README.md:179 自己也这么写）。
  - 4) 目录：CONTRIBUTING.md:47、docs/architecture.md:375 写没有 app/src/androidTest/（见 testdoc-5）。
  - 5) 入口：README.en.md:222 写 the settings screen has no reachable privacy-policy control，与同文件 :25“reachable under Privacy & data”及 SettingsScreen.kt:1978（showPrivacyPolicy = true）矛盾；docs/architecture.md:420 同样写“从未被置为 true”。
  - 6) 数量：CHANGELOG.md:44 写“22 个 JVM 测试类、220 个 @Test”，现为 59 个类、563 个 @Test（docs/release/candidate-freeze.md:142、:176 的 28 类 285 个也已过期）。
  - 7) CHANGELOG 只有 [Unreleased] 与 [1.0.0]，README.md:142-181 的 1.0.1 变更没有对应小节，不符合 CONTRIBUTING.md:65 自己的规则；CHANGELOG.md:55 引用的“README §5.1”不存在；CONTRIBUTING.md:3 让人读“README.md 的安全架构”，README.md 没有这个小节。
  - 8) 工作流本身的描述与 yml 一致（README.md:214、CONTRIBUTING.md:18-19、SECURITY.md:7 关于只读权限与未签名校验、docs/releasing.md:255-261），仅 docs/architecture.md:399 把 release.yml 的命令行引为 :77（实际 :80）。
- 建议修法：统一这些文档的现状句（版本、CI 记录、androidTest 存在、可选签名、隐私入口、测试数量），给 CHANGELOG 补 1.0.1 小节并修掉失效的章节引用；或在文件顶部标注快照日期，把现状句改成指向 version.properties 与 gh run list 的查询方式。
- 如何验证：gh run list --repo Lionelsy/zotero-reader-android --limit 5；ls app/src/androidTest/java/io/github/lionelsy/zoteroreader；grep -rc '@Test' app/src/test | awk -F: '{s+=$2} END{print s}'（563）；按上面列出的行号逐句对照。
- 现有测试覆盖：无。
- 关联条目：tests-docs-5（证据 4 里的“没有 androidTest”一句；材料原文把它记为 testdoc-5）。

### tests-docs-8

- 严重度 / 复核状态 / 涉及文件：low / 未复核 / `README.md:44`；`ui/MainScreen.kt:466`；`docs/release/fresh-account-script.md:149`、`:482`；`docs/onboarding-test-plan.md:124`；`ui/settings/SettingsScreen.kt:1411`、`:1398`
- 现象与后果：README、应用内 Snackbar 和测试脚本都让用户到设置页 OneDrive 卡片展开“高级选项”，但设置页没有任何叫“高级选项”的文本，实际那一行叫“本地文件夹 PDF（可选）· 状态”；按提示找入口的用户会落空。
- 证据摘要：
  - 1) grep -n '高级' app/src/main/java/io/github/lionelsy/zoteroreader/ui/settings/SettingsScreen.kt 无输出；SettingsScreen.kt:1411 的可见文本是 text = "本地文件夹 PDF（可选）· ${localFolderPdfStatus.badge}"，其上 :1398 只有代码注释 Collapsible Advanced Option。
  - 2) “高级选项”在主代码里只出现在 ui/MainScreen.kt:466 的 Snackbar 文案“可在设置 → OneDrive 卡片的「高级选项」里重新选择”。
  - 3) docs/release/fresh-account-script.md:482 声称 rg -e "高级选项：从本地文件夹读取 PDF" SettingsScreen.kt 退出码 0、命中 :1184、:1315、:1496，现在同一文件 0 命中。
- 建议修法：统一命名：把设置页那一行的标题改回“高级选项…”，或把 README、MainScreen 的 Snackbar 与两份脚本的文案改成“本地文件夹 PDF（可选）”。
- 如何验证：真机：未选本地文件夹时在首启卡片点“选择本地文件夹”后取消，按 Snackbar 提示回到设置页找“高级选项”，只能看到“本地文件夹 PDF（可选）”。静态：grep -rn '高级选项' app/src/main README.md docs。
- 现有测试覆盖：无。

# 存疑

复核未通过的条目，共 1 条。原报告的内容与复核员的理由都原样保留。

### reader-1

- 严重度 / 复核状态 / 涉及文件：medium（原报告）/ **未确认**（复核未通过）/ `ui/detail/NoteWebView.kt:1080`（sanitizeNoteHtml 的超长分支）；同文件 `:539-540`、`:1078-1083`、`:1260`、`:852-853`、`:1221-1235`、`:750-756`、`:115-121`；`ui/pdf/PdfViewerScreen.kt:2792-2795`；`data/db/LibraryDao.kt:554-572`、`:1521`、`:579-589`；复核补充的入库一侧：`data/zotero/ZoteroJsonParser.kt:46`、`:541-565`、`:573-588`、`data/zotero/ZoteroSyncRepository.kt:951`、`:988`
- 现象与后果：原报告称，HTML 超过 1 MiB 字符的笔记（典型是贴过截图的笔记）在全屏阅读器和 PDF 分屏里不显示正文，而是把原始 HTML 的前 20 万字符当纯文本转义出来，标签和 base64 图片数据直接可见，图片之后的正文通常完全看不到。
- 证据摘要：以下是原报告的证据，复核员的意见见本条末尾。
  - 1) `sanitizeNoteHtml`（NoteWebView.kt:1078-1083）：`if (rawHtml.length > MAX_NOTE_HTML_SANITIZE_CHARS) { val snippet = rawHtml.take(MAX_FALLBACK_PLAIN_CHARS); return "<p>${escapeHtml(snippet)}</p>..."}"`，上限为 1_048_576（:539）和 200_000（:540），被转义的是没有去标签的原始 HTML。
  - 2) DAO 的 `loadNoteSafely`（LibraryDao.kt:554-572，上限 `MAX_SAFE_NOTE_HTML_CHARS = 4_000_000`，:1521）会把最多 400 万字符完整读出，所以 1–4 MiB 的笔记全部落到这条分支。
  - 3) 调用链：详情/列表「全屏」→ `FullScreenNoteReader`（NoteWebView.kt:852-853）与 PDF 分屏 `NoteWebView`（PdfViewerScreen.kt:2792-2795）→ `buildEditorialNoteHtml`（NoteWebView.kt:1260）→ `sanitizeNoteHtml`。
  - 4) 同文件的纯文本降级 `htmlToSafePlainTextFallback`（:1221-1235）是先清洗再去标签，不会露出标签；已随正文加载的 `plainText`（最多 50 万字符，LibraryDao.kt:579-589）这条分支也没有使用。
- 建议修法：原报告建议超长分支优先渲染已加载的 `plainText`（`escapeHtml` 后包成段落），或改成「先清洗、再去标签、再转义」的顺序并剔除 img 的 data URI。
- 如何验证：原报告的验证步骤（复核员认为按代码不会复现，见【四】）：只能靠设备验证：在 Zotero 里给一条笔记粘贴一张约 1 MB 以上的截图并同步，先点「全屏」阅读，再在 PDF 分屏展开同一条笔记；预期看到正文，实际会看到 `<div data-schema-version=…>`、`<p>` 等标签和 `data:image/png;base64,…` 字符串。
- 现有测试覆盖：原报告：无。`UiLogicAndSecurityTest` 的 `sanitizeNoteHtml_*` 只覆盖未超限输入；`NoteReaderFontAndLanguageTest.languageDetectionSamplesOnlyTheFirstFortyThousandCharacters` 只覆盖 40k 语言采样上限；在 app/src/test 下 grep `1_048_576`、`笔记内容过长` 无结果。
- **复核未通过的理由（复核员原文，分节保留）**：
  - 【结论】报告引用的代码和调用链都属实，超长分支本身的行为也如其所述；但报告漏掉了入库一侧的守卫：笔记 HTML 写库前被硬性限制在 1,000,000 UTF-8 字节（即 ≤1,000,000 个 UTF-16 单元），低于阅读器阈值 1,048,576，所以当前同步链路写入的任何笔记都进不了这条分支。报告说的「典型是贴过截图的笔记」和「粘贴约 1 MB 以上截图再同步」的复现步骤，按代码不会复现。唯一残余可达路径是旧版本遗留的超长行，本仓库无法证实其存在。
  - 【一、报告引用的代码属实（均已读到）】
    - app/src/main/java/io/github/lionelsy/zoteroreader/ui/detail/NoteWebView.kt:539-540 `MAX_NOTE_HTML_SANITIZE_CHARS = 1_048_576`、`MAX_FALLBACK_PLAIN_CHARS = 200_000`；:1080-1083 `if (rawHtml.length > MAX_NOTE_HTML_SANITIZE_CHARS) { val snippet = rawHtml.take(MAX_FALLBACK_PLAIN_CHARS); return "<p>${escapeHtml(snippet)}</p><p style=\"opacity:0.65;\">（笔记内容过长，已切换安全纯文本显示）</p>" }`，转义的是未去标签的原始 HTML。
    - 调用链：NoteWebView.kt:852-853（FullScreenNoteReader）、ui/pdf/PdfViewerScreen.kt:2792-2795（PDF 分屏，isCompactPreview = false）→ :115-121 → buildEditorialNoteHtml → :1260 `sanitizeNoteHtml(rawHtml, darkTheme = isDarkTheme)`。两个入口都先过 resolveSafeNoteHtml（:750-756），html 非空时原样返回。
    - LibraryDao.kt:554-602 loadNoteSafely，上限 :1521 `MAX_SAFE_NOTE_HTML_CHARS = 4_000_000`、:1522 `MAX_SAFE_NOTE_PLAIN_CHARS = 500_000`。
  - 【二、挡住它的守卫：入库上限（报告未提及）】
    - 唯一的笔记写入链路：data/zotero/ZoteroSyncRepository.kt:951、:988 `ZoteroJsonParser.parseItemsBatch(body)` → data/zotero/ZoteroJsonParser.kt:353-356 → parseNote（:541-565，:550 `val htmlContent = sanitizeStoredNoteHtml(rawHtml)`）→ LibraryDao.kt:1316 persistSyncBatchAndMaintainDerivedState → :1294 `upsertNotes(notes)`（:1068-1069 `@Upsert`）。
    - ZoteroJsonParser.kt:46 `MAX_STORED_NOTE_HTML_UTF8_BYTES = 1_000_000`；:573-588 sanitizeStoredNoteHtml：字节 ≤1,000,000 原样返回；否则先 stripInlineBase64DataUris（:757-797，payload ≥64 字符即整段剔除，:48）并在开头加「（部分超大内嵌图片已省略以保障移动端稳定显示）」（:50-51），仍超限则 `truncateToUtf8Bytes(result, 1_000_000 - 提示语字节) + 提示语`（:582-586，:730-751）。
    - 推导（基于 :709-724 utf8ByteLength）：每个 UTF-16 单元至少对应 1 个 UTF-8 字节，故两条路径的返回值都满足 `length ≤ utf8ByteLength ≤ 1_000_000 < 1_048_576`。另一个入口 resolveSafeNoteHtml 的纯文本回退最多 200_000×5+7 = 1_000_007 字符，同样到不了阈值。
    - 该上限有测试钉住（只读了源码，未运行）：app/src/test/.../data/zotero/ZoteroJsonParserTest.kt:596-643 parseNote_stripsOversizedInlineBase64AndBoundsPlainTextFast（输入是带 "A".repeat(3_000_000) base64 的 img，断言 :636-641 htmlContent.length ≤ 1_000_000、UTF-8 ≤ 1,000,000、含「部分超大内嵌图片已省略」）；:646-675（50 万汉字笔记截断到 ≤1MB）；ZoteroSyncRepositoryTest.kt:1166-1170。
  - 【三、写入路径与读取入口的唯一性（实际运行的只读命令）】
    - `grep -rn --include='*.kt' -E "upsertNotes|…|NoteEntity\(" app/src/main`：生产代码里构造 NoteEntity 的只有 ZoteroJsonParser.kt:554 与 LibraryDao.kt:591（loadNoteSafely 的返回值）；写 notes 表的只有 LibraryDao.kt:1069/1294。
    - `grep -rn --include='*.kt' -i -E "INSERT (OR \w+ )?INTO notes|UPDATE notes|execSQL|rawQuery|openDatabase|zotero\.sqlite"`：除 AppDatabase.kt 的迁移 DDL 外无其它写入；无本地 zotero.sqlite 导入路径。
    - `grep -rn --include='*.kt' -E "openNoteByKey|openNote\(|…"`：全屏阅读器只由 MainScreen.kt:722、:817 → MainViewModel.kt:1317-1332 openNoteByKey → loadNoteSafely（:1338-1345）喂入；`openNote(` 在 main 下无调用方。读取 .htmlContent 的阅读面只有 NoteWebView.kt:853 和 PdfViewerScreen.kt:2793。
  - 【四、报告的复现步骤按代码的结果】粘贴一张 ≥1 MB 截图的笔记，rawHtml 字节 >1,000,000 → base64 被剔除并加提示 → 入库 HTML 远小于 1,048,576 字符 → 走 sanitizeNoteHtml 正常清洗路径，显示提示语和正文，不会露出标签或 base64。报告预期的现象在当前版本不会出现。
  - 【五、残余可达路径（无法证实）】只有旧版本在加入入库上限前写入的行（LibraryDao.kt:551 注释与 test/.../db/LibraryDatabaseAndQueryStressTest.kt:21 所说的「legacy >2 MB notes」）才会落到该分支；该测试（:182-230）是直接 upsert 3.2MB/5MB 行绕过了 parser。`git log --oneline` 当时显示本仓库只有 2 个提交，导入基线提交里的 `…/ZoteroJsonParser.kt` 中入库上限已存在（:46-47、:573），无法据此判断更早的内部版本是否无上限。AppDatabase.kt:154-162、:176-187 未启用破坏性迁移，MIGRATION_1_2/2_3 不改写 htmlContent，所以这类行若存在会一直保留。若真有此类行，现象与报告一致：全屏阅读器和 PDF 分屏显示一段转义后的原始 HTML 前 20 万字符加提示语，不崩溃、不动数据库，卡片内的 Compose 预览（ItemDetailPane.kt:1894-1906）不受影响。
  - 【六、测试覆盖】报告的说法成立：`grep -rn -E "1_048_576|笔记内容过长" app/src/test app/src/androidTest` 无输出（exit 1）；UiLogicAndSecurityTest.kt 的 sanitizeNoteHtml_*（:29-263）与 NoteReaderFontAndLanguageTest.kt:298-307（MAX_NOTE_LANGUAGE_SAMPLE_CHARS = 40_000，NoteWebView.kt:579）输入都很小，两个文件里没有 6 位以上的 repeat(...)。
  - 【七、未执行的检查】未运行 Gradle、单测或任何 Kotlin 代码（按要求不跑 Gradle/Docker；主机也无 JDK：`which kotlinc` 无结果，`/usr/libexec/java_home -V` 报 "Unable to locate a Java Runtime"）；未做设备验证。工作区干净（嵌套仓库 `git status --short` 无输出），审的是当时 HEAD（改名提交）的工作树。
