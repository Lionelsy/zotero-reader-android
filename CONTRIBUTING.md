# 贡献指南

感谢参与。本项目**尚未公开发布**：没有正式签名包，`main` 分支就是开发线；版本号以根目录 `version.properties` 为唯一来源（当前 `versionCode 2`、`versionName 1.0.1`）。`.github/workflows/check.yml` 在 GitHub 上有通过记录，`release.yml` 还没有任何运行记录——工作流文件存在不等于某个提交“CI 已通过”（查询方式见下文）。提交前请先阅读 `docs/architecture.md` 第 6 节「跨层安全不变量」和 `docs/decisions.md` 第 3.2 节「正式发布前必须由维护者确认」：打 tag、创建 Release、提交商店都由维护者决定，贡献者不要自行执行。

## 环境要求

- JDK 17（`compileOptions` 与 Kotlin `jvmTarget` 均为 17）。
- Android SDK Platform 35、Build-Tools 35.0.0；`minSdk = 26`。
- 或者只安装 Docker，使用仓库内置的 `docker-build.sh`（`linux/amd64` 镜像；Apple Silicon 通过模拟运行）。
- 不要提交 `local.properties`；它属于本机配置。

## 构建与测试

发布候选与本地 Gate 统一走 `docker-build.sh`：容器内同样通过 `./gradlew` 执行，Gradle 版本与 Wrapper 固定值一致。宿主机直接跑 Wrapper 只适合快速迭代，不作为发布依据。完整发布流程见 `docs/releasing.md`。

CI 工作流在 GitHub 托管 runner 上直接跑同一组 Gradle 任务（不走 Docker），定义的任务为：

- `.github/workflows/check.yml`（第 62 行；第 59 行先跑 `bash scripts/tests/license-check-test.sh`）：`./gradlew :app:testDebugUnitTest :app:lintRelease --no-daemon --stacktrace`，每次 push 与 pull request 都会触发
- `.github/workflows/release.yml`（第 80 行）：`./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleRelease --no-daemon --stacktrace`，上传未签名 APK 与许可证材料，不签名、不建 tag、不发 Release；只在推送 `v*` tag 或手动触发时运行

运行记录保存在 GitHub Actions 上，不在仓库里。仓库历史在 2026-12-06 做公开准备时压缩成了一个提交：压缩之前的内部开发阶段，`check.yml` 共运行 9 次，全部通过，但那些提交和运行记录不在压缩后的仓库里，不再作为可复核的记录；当前提交的结果用 `gh run list --workflow check.yml` 查看。`release.yml` 没有任何运行记录。合并前请用 `gh run list --workflow check.yml` 查自己分支或 PR 对应的运行结果，或以自己的本地运行结果为准；没有针对该提交的运行记录时，不要写“CI 已通过”。

使用 Docker（默认执行 `testDebugUnitTest`、`assembleDebug` 和 `:app:assembleDebugAndroidTest`——仪器测试只编译，不在容器里执行）：

```bash
bash docker-build.sh :app:testDebugUnitTest :app:assembleDebug
bash docker-build.sh :app:lintRelease
bash docker-build.sh :app:assembleRelease
```

许可清单的自动核对：

```bash
# 本地：默认用 Docker 生成 releaseRuntimeClasspath 报告，并检查 release APK
bash scripts/license-check.sh
# CI：JDK 与 Android SDK 已装好，直接走 Wrapper
bash scripts/license-check.sh --runner gradle
```

脚本按 `NOTICE` §3.1/§3.2 比对去重后的依赖坐标，并把 APK 内 `okhttp3/internal/publicsuffix/NOTICE` 与 `third_party/licenses/` 的副本逐字节比较；用法与退出码见脚本头部。脚本自身的用例在 `scripts/tests/license-check-test.sh`，不依赖 Gradle 或 Docker；`check.yml` 在每次 push 时先跑这组用例（10 个），再跑 Gradle。

装有 JDK 17 + Android SDK 35 时，也可以直接用 Wrapper：

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

说明：

- `docker-build.sh` 收到的参数会**替换**默认任务，不是追加；需要多任务时一次传全。
- Wrapper 固定 Gradle 8.11.1，并在 `gradle/wrapper/gradle-wrapper.properties` 中用 `distributionSha256Sum` 校验下载包；不要移除校验或改回未校验的地址。
- Debug APK 输出在 `app/build/outputs/apk/debug/`；JVM 测试报告在 `app/build/reports/tests/testDebugUnitTest/index.html`。
- Docker 门控的 JVM 测试报告里有 1 条被跳过的用例：`OfflineCacheTruthRegressionTest.unreadableFileIsNotOffline` 要求操作系统真的拒绝读取一个文件，而 `docker-build.sh` 的容器以 root 运行（`docker/Dockerfile` 没有 `USER`，`docker run` 也没有 `--user`），root 读得到任何文件，这条用例的 `assume` 不成立。换到非 root 环境（例如 macOS 上直接跑 Wrapper）时预计会真正执行，但这只是按代码推断，仓库里没有在非 root 环境运行它的记录；GitHub 托管 runner 不是 root，但 `check.yml` 不上传测试报告，这一条在 CI 上的实际结果无法从运行记录确认。
- `:app:assembleRelease` 默认产出未签名 APK，**不得对外分发**：仓库不提供 keystore，CI 上也没有。只有根目录存在 `keystore.properties` 且四项齐全时才启用 `signingConfigs.release`（`app/build.gradle.kts:35-70,86-95`）。这是维护者的本地配置，文件本身不得提交；不要自行生成或提交签名材料。Docker 限制：`docker-build.sh` 只挂载项目目录，仓库外的 keystore 在容器里不可见，所以走 Docker 目前做不出本地签名的 release 包；根目录留着指向仓库外 keystore 的 `keystore.properties` 时，任何 Gradle 任务都会在配置阶段失败（`docs/releasing.md` §5.3 第 6 条）。

## 测试要求

- JVM 测试位于 `app/src/test/`（JUnit 4、OkHttp MockWebServer、`sqlite-jdbc` 用于迁移测试）；上面的 Docker 命令、Wrapper 命令和 `check.yml` 跑的都是这一组。规模以实际统计为准：2026-12-07 实现 H-48 的检查更新之后的完整门禁是 112 个测试类、926 个用例（`docs/quality-backlog.md`「门禁记录」）；当前数量用 `grep -rho '@Test\b' app/src/test | wc -l` 复核。
- 仪器测试位于 `app/src/androidTest/`，当前有 3 个测试类、9 个 `@Test`：`MigrationInstrumentedTest`、`SecretStoreInstrumentedTest`、`OnboardingSmokeTest`。它们需要宿主机 JDK 17 + Android SDK 35 和一台设备或模拟器，入口是 `./gradlew :app:connectedDebugAndroidTest`；Docker 镜像里没有模拟器，`docker-build.sh` 默认只编译 `:app:assembleDebugAndroidTest`、不执行，两个 CI 工作流也不包含任何 `androidTest` 任务。这 3 个类在仓库里没有任何在设备上执行的记录，也没有设备验证结论。`SecretStoreInstrumentedTest` 会删除目标应用的加密凭据、普通偏好和默认主密钥别名（见该类注释），只能在没有真实 Key 和 OneDrive 登录的测试设备上运行。
- 没有设备时，设备项需要在 PR 中标注“未覆盖”；不要把 JVM 测试通过写成设备验证通过。
- 新增行为或修复缺陷必须带对应测试；不得删除测试、添加 `@Ignore`、放宽断言或跳过失败用例来让结果变绿。
- 修改 Room 表结构时：递增数据库版本，新增 `Migration`，提交构建生成的新 `app/schemas/.../*.json`；不要手改历史 schema。
- PR 描述中写清实际运行过的命令、退出码或结果摘要，以及未覆盖项（真机、真实账号、渠道等）。没有运行过的检查不要写成已通过。

## 界面文案

- **文案进资源，不进代码。** 会出现在界面、通知或无障碍朗读里的文案放在字符串资源：中文默认资源在 `app/src/main/res/values/`，英文在 `app/src/main/res/values-en/`。同一次改动必须同时提供两种语言；只加中文或只加英文都会被 `ResourceParityTest` 拦住。资源按区域分文件：`strings.xml`（应用级、通知与平台入口）、`strings_data_onedrive.xml`、`strings_data_zotero.xml`、`strings_viewmodel.xml`、`strings_sidebar.xml`、`strings_settings.xml`、`strings_reader.xml`；英文文件与中文文件同名，区域与源码包的对应关系写在每个文件开头的注释里。
- **命名。** 资源名格式为 `<区域>_<界面或类/对象>_<元素>_<含义>`，全小写 ASCII、数字和下划线，必须以字母开头；区域前缀不能省——Android 会把 `values/` 下所有文件合并成一个命名空间，跨文件重名会在链接期报错。新增前先 `grep -rn 'name="<名字>"' app/src/main/res/values/`。一条源字面量对应一条资源；文字相同的两处也不要合并。不再引用的资源要删掉（`lintRelease` 的 `UnusedResources` 会指出来）。
- **取法。** Composable 自己显示的文字用 `stringResource(R.string.…)` 或 `pluralStringResource(R.plurals.…, count, …)`；非 Composable 的 ViewModel、copy 对象和纯函数用注入的 `AppStrings`（`strings[R.string.x]`、`strings.format(...)`、`strings.plural(...)`）。Composable 要把 `AppStrings` 交给非 Composable 代码时用 `rememberAppStrings()`。不要把 `Context` 传进数据层，也不要在 `object`、`companion object` 或顶层 `val` 里缓存 `AppStrings` 或已解析文案。
- **占位符。** 只用编号字符串占位符 `%1$s`、`%2$s`…，按在句中第一次出现的顺序编号；同一个变量出现多次复用同一个编号。新资源不要写 `%s`、`%1$d`、`%f`。含 `%` 的文案用 `format()` 取，字面百分号写成 `%%`；没有任何 `%` 的文案用 `get()`/`stringResource()`。例外：`values/strings.xml` 里既有的 `sync_notification_progress` 等几条使用 `%1$d`，不要改它们。
- **复数。** 需要区分单复数时用 `<plurals>`：中文只写 `quantity="other"`，英文必须同时写 `one` 和 `other`；每个英文形式的占位符集合要与中文 `other` 一致。`count` 只用来选形式，显示的数字用 `%1$s` 传入（格式化在 Kotlin 里先算好）。Composable 用 `pluralStringResource`，非界面代码用 `strings.plural(...)`。
- **格式与转义。** 一条 `<string>` 写在一行里；换行写 `\n`，不要写真实换行；撇号写 `\'`，双引号写 `\"`；不要用 `&apos;`、`&#39;`、`&#x27;`；不要富文本标签；行首 `@`/`?` 要转义。英文用直引号，不用弯引号；省略号 `…`、间隔号 `·` 和破折号是中英共用的排版符号。
- **日期。** 不要在代码里拼月/日数字对。`sidebar_ui_copy_relative_month_day` 与 `sidebar_ui_copy_date_month_day` 放的是 `DateTimeFormatter` 的日期模式（中文 `M 月 d 日`，英文 `MMM d`），`UiCopy` 按当前语言取用；数字对（`3/5`）在不同英语地区会被读成不同的日子。
- **五个测试。**
  - `app/src/test/java/io/github/lionelsy/zoteroreader/i18n/ResourceParityTest.kt`：中英文件名与资源名一一对应、占位符一致、英文 `<plurals>` 有 `one`/`other`、英文不含中文标点、全角符号或弯引号。漏翻、改名或占位符不一致都会失败。
  - `i18n/HardcodedUiTextTest.kt`：扫描 `app/src/main/java`，任何写死在代码里的中文界面文案都会失败。确定不会到界面/通知的文字在同一行加 `// not-ui-text: <原因>`，一行只能有一个这样的字面量。用户可见、但按已登记的决定暂时留在代码里的文字用 `// deferred-ui-text: H-<编号> <原因>`，并且必须同时列在 `app/src/test/resources/i18n/deferred_ui_text.tsv` 和 `docs/decisions.md` 的表格里。它只覆盖中文/中文标点，英文文案也要自觉放资源。
  - `i18n/MigratedResourceValuesTest.kt`：冻结每个区域文件里每条资源的中文取值，夹具是 `app/src/test/resources/i18n/<区域>_expected.tsv`。
  - `i18n/StringResourceCallSiteTest.kt`：静态核对每个取资源的调用点与资源内容匹配——`stringResource(id)`、`strings[id]`、`getString(id)` 取的资源不能带占位符（否则界面原样显示 `%1$s`）；传了参数的资源必须有占位符，且参数个数不少于 `%N$s` 的最大 N；`format(id)` 不带参数时资源不能有占位符。Composable 在 JVM 测试里不会执行，这类错误没有别的测试会发现。资源 id 不是字面量的调用不在检查范围内。
  - `i18n/EnglishCopyTest.kt`：在 JVM 上展开英文的 `one`/`other` 与英文日期模式，并检查附件失败后给不给「去设置」不再取决于文案：中文和英文里带旧关键字的消息，单凭文字都换不来这个按钮，带着同样文字的类型化失败才有（`MainViewModel.showAttachmentFailure` 原先用区分大小写的 `contains` 在消息里找关键字，拼法差一个字母就会让按钮在某一种语言里消失；现在由 `attachmentFailureNeedsOneDriveSettings` 按异常类型判断，规则本身在 `ui/AttachmentFailureActionTest.kt`）。
- **有意改中文文案时带着夹具。** 用 `bash docker-build.sh :app:testDebugUnitTest --tests "*MigratedResourceValuesTest" -PrewriteI18nFixtures` 重新生成夹具，然后在改动里读一遍夹具的 diff：它列出的就是被改掉的中文。不要用重新生成去掩盖一次并非有意的改动。
- **隐私政策与 NOTICE 不在这套文案里。** `PRIVACY.md`、随包副本 `app/src/main/assets/privacy_policy.txt`、`NOTICE` 与 `app/src/main/assets/licenses/NOTICE` 是法律与许可文本，目前只有中文；不要擅自翻译、建英文副本或把它们加入 `values-en/`。是否提供英文版、以哪种文本为准由仓库主人决定（`docs/decisions.md` H-39）。

## 代码与安全约束（必须保持）

- **Zotero 只读**：只允许 `GET`；不要新增写端点。保留 `ZoteroReadOnlyHeaderInterceptor`、`ZoteroHostPinInterceptor` 和禁用重定向的设置。
- **OneDrive 最小权限**：scope 保持 `Files.Read User.Read offline_access`；不要引入 `client_secret`；保留 PKCE、`state` 恒定时间比较与一次性消费。令牌响应里出现这三项以外的任何 scope 都按超范围处理：不保存、不使用（`OneDriveAuthManager.executeTokenRequest`）；经过 OneDrive 客户端的请求只放行 `GET`（`GraphReadOnlyInterceptor`，应用拦截器与网络拦截器各一道），不要为了新增调用点而移除它。
- **更新检查只读且手动**：`data/updates/` 的 GitHub 客户端只允许 `GET`、锁定 `api.github.com` 并要求 HTTPS、不跟随重定向、不带任何凭据；保留 `GitHubReadOnlyHeaderInterceptor` 与 `GitHubHostPinInterceptor`。不要加自动检查、后台检查、应用内下载或安装（`docs/decisions.md` H-48）；返回的发布信息只当数据读，发布页地址由仓库名和解析通过的版本号拼出。隐私政策源文本 `PRIVACY.md` 改动后，随包副本按“去掉每行开头的标题井号”重新生成（`AppUpdateContractTest` 会比对）。
- **清单安全项**：不要打开 `allowBackup` / `fullBackupContent`，不要开启明文流量，不要把用户证书加入信任锚，保持 `FileProvider` 非导出且路径受限。清单当前只声明 4 个平台权限（`INTERNET`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS`，`app/src/main/AndroidManifest.xml:5-8`）；新增 `uses-permission` 前先确认必要，并同步更新 `PRIVACY.md` 与随包副本 `app/src/main/assets/privacy_policy.txt`。
- **笔记 WebView**：不要启用 JavaScript、文件/内容访问、网络加载；不要放宽 HTML 清洗或 CSP。
- **日志与崩溃记录**：不得写入 API Key、token、PKCE verifier、`state` 或完整文库内容；新增敏感字段时同步更新 `SecretRedactor` / `CrashSanitizer`。
- **凭据**：不要提交 `*.jks`、`*.keystore`、`keystore.properties`、`local.properties`、`.env*`、`google-services.json`、真实 API Key/token，或含个人信息的截图与文库数据。测试夹具只用合成值。

## 提交与 PR

- 一个 PR 只做一件事，说明动机、行为变化、测试方式和风险。
- 不要在 PR 中改 `versionCode` / `versionName`，也不要创建 tag、发布 GitHub Release 或推送商店渠道；版本与发布由维护者执行。
- 功能变更请追加到 `CHANGELOG.md` 的 `[Unreleased]` 段，不要新建版本标题。
- 代码风格：Kotlin 官方风格（`gradle.properties` 已设置 `kotlin.code.style=official`），跟随现有文件的缩进与命名。
- 缺陷和功能建议使用 `.github/ISSUE_TEMPLATE/` 中的表单；**安全漏洞不要开公开 issue**，按 `SECURITY.md` 私密报告。
