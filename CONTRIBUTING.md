# 贡献指南

Zotero Reader 是只读的 Zotero 客户端，欢迎缺陷报告和 PR。动手前先读 `docs/architecture.md` 和 `docs/decisions.md`；打 tag、发布 Release、上架商店由维护者执行，贡献者不要自行操作。

## 环境要求

- JDK 17，Android SDK Platform 35、Build-Tools 35.0.0；`minSdk = 26`。
- 或者只装 Docker：`docker-build.sh` 使用 `linux/amd64` 镜像，Apple Silicon 通过模拟运行。
- 不要提交 `local.properties`。

## 构建与测试

发布前的检查统一走 `docker-build.sh`。参数会**替换**默认任务，不是追加：

```bash
bash docker-build.sh                                 # testDebugUnitTest、assembleDebug、:app:assembleDebugAndroidTest
bash docker-build.sh :app:testDebugUnitTest :app:lintRelease
bash docker-build.sh :app:assembleRelease
```

- 容器内通过仓库固定的 Gradle Wrapper 执行；不要移除 `distributionSha256Sum` 校验，也不要改回未校验的地址。
- 已装 JDK 17 和 Android SDK 35 时可以直接 `./gradlew :app:testDebugUnitTest :app:lintRelease`，适合快速迭代；发布依据仍以 `docker-build.sh` 为准。
- CI 在每次 push 和 PR 上先跑 `bash scripts/tests/license-check-test.sh`，再跑 JVM 测试与 `lintRelease`；用 `gh run list --workflow check.yml` 查自己提交的运行记录，没有记录时不要写“CI 已通过”。
- `:app:assembleRelease` 产出未签名 APK，**不得对外分发**。签名材料是维护者的本机配置，不要生成或提交；`keystore.properties` 只留在本地，四键齐全才启用签名。`storeFile` 指向仓库外且文件存在时，`docker-build.sh` 会在容器里只读挂载该 keystore 所在目录；没有 `keystore.properties` 时仍产出未签名包；配置不完整或 `storeFile` 指向不存在的文件仍会在配置阶段失败。签名与 Docker 的细节见 `docs/releasing.md` 的正式 keystore 一节。
- 许可证清单核对：先 `bash docker-build.sh :app:assembleRelease`，再 `bash scripts/license-check.sh`；脚本自身的用例在 `scripts/tests/license-check-test.sh`。

## 测试要求

- JVM 测试在 `app/src/test/`（JUnit 4、OkHttp MockWebServer、`sqlite-jdbc`）；上面的 Docker 命令、Wrapper 命令和 CI 跑的都是这一组。
- 仪器测试在 `app/src/androidTest/`，需要设备或模拟器：`./gradlew :app:connectedDebugAndroidTest`。Docker 镜像没有模拟器，`docker-build.sh` 只编译 `:app:assembleDebugAndroidTest`，不执行。
- 宿主机没有 Gradle 时照样能执行：`bash docker-build.sh :app:assembleDebug :app:assembleDebugAndroidTest` 编出 `app-debug.apk` 和 `app-debug-androidTest.apk`，用 `adb install -r` 装上这两个包，再运行 `adb shell am instrument -w io.github.lionelsy.zoteroreader.test/androidx.test.runner.AndroidJUnitRunner`。
- `SecretStoreInstrumentedTest` 会清空被测应用的 Key、偏好和主密钥别名；只在没有真实 Key 和 OneDrive 登录的测试设备上跑。
- Docker 容器以 root 运行，`OfflineCacheTruthRegressionTest.unreadableFileIsNotOffline` 的文件权限假设不成立，报告里固定有 1 条 skipped；这不是新增的跳过，非 root 环境才会执行，CI 上的实际结果尚未确认。
- 没有设备时在 PR 里标注“未覆盖”；不要把 JVM 测试通过写成设备验证通过。
- 新增行为或修复缺陷必须带测试；不得删除测试、添加 `@Ignore`、放宽断言或跳过失败用例来让结果变绿。
- 修改 Room 表结构时：递增数据库版本，新增 `Migration`，提交构建生成的新 `app/schemas/.../*.json`；不要手改历史 schema。

## 测试怎么写

- 新增的行为测试测行为，不测源码文本。不要断言某个文件里含有某行代码：改名或重构就会坏，又不证明功能正确。
- 例外是刻意的静态规则：安全契约（如 `AppUpdateContractTest` 钉住只读与权限边界）和文案扫描（`HardcodedUiTextTest`）可以读源码。文案和字符串资源对齐的规则检查集中在 i18n 目录的现有测试里，不要为每个功能包复制。
- 仪器界面测试按字符串资源取节点文案（`app.getString(R.string.…)`），和界面一样跟随设备或应用语言。写死某一种语言的字面量，换一种语言就找不到节点。
- 密码输入框在语义树里只暴露掩码，长度等于真实字符数，读不到原文。要验证被拒绝后仍留在输入框里的内容，不重新输入直接再提交一次，在回调里比对。

## 界面文案

- **文案进资源，不进代码。** 界面、通知和无障碍朗读里的文案放字符串资源：中文在 `app/src/main/res/values/`，英文在 `app/src/main/res/values-en/`。同一次改动必须两种语言一起提供，`ResourceParityTest` 会拦住漏翻。资源按区域分文件：`strings.xml`、`strings_data_onedrive.xml`、`strings_data_zotero.xml`、`strings_viewmodel.xml`、`strings_sidebar.xml`、`strings_settings.xml`、`strings_reader.xml`；英文文件同名。
- **命名。** 资源名为 `<区域>_<界面或类/对象>_<元素>_<含义>`，全小写 ASCII、数字和下划线，以字母开头；区域前缀不能省。新增前先 grep 重名；一条源字面量对应一条资源，文字相同也不合并；不再引用的资源删掉。
- **取法。** Composable 用 `stringResource` / `pluralStringResource`；非 Composable 的 ViewModel、copy 对象和纯函数用注入的 `AppStrings`（`strings[...]`、`format`、`plural`），Composable 传给它时用 `rememberAppStrings()`。不要把 `Context` 传进数据层，也不要在 `object`、`companion object` 或顶层 `val` 里缓存 `AppStrings` 或已解析的文案。
- **占位符。** 只用 `%1$s`、`%2$s`…，按第一次出现的顺序编号；同一个变量复用同一个编号。新资源不写 `%s`、`%1$d`、`%f`；有占位符的文案取用时传参（`AppStrings.format()` 或带参数的 `stringResource`），字面百分号写 `%%`。`values/strings.xml` 里既有的 `%1$d` 保持不动。
- **复数。** 用 `<plurals>`：中文只写 `other`，英文写 `one` 和 `other`，占位符集合与中文 `other` 一致；`count` 只选形式，数字用 `%1$s` 传入。
- **格式与转义。** 一条 `<string>` 一行；换行写 `\n`，不写真实换行；撇号写 `\'`，双引号写 `\"`；不用 `&apos;`、`&#39;`、`&#x27;`；不要富文本标签；行首 `@`/`?` 转义。英文用直引号；英文资源不得含中文标点、全角符号或弯引号，`ResourceParityTest` 会拦住。
- **日期。** 不要在代码里拼月/日数字对；日期模式放 `sidebar_ui_copy_relative_month_day` 和 `sidebar_ui_copy_date_month_day`，由 `UiCopy` 按语言取用。
- **硬编码文案。** 不会出现在界面、通知或无障碍朗读里的文字，同一行加 `// not-ui-text: <原因>`，一行只能有一个这样的字面量。它只覆盖中文和中文标点，英文文案也要自觉放资源。
- **改中文文案。** 用 `bash docker-build.sh :app:testDebugUnitTest --tests "*MigratedResourceValuesTest" -PrewriteI18nFixtures` 重新生成夹具，再读 diff 确认只改了想改的文案。
- **其他 i18n 测试。** `StringResourceCallSiteTest` 核对调用点和占位符是否匹配；`EnglishCopyTest` 在 JVM 上展开英文复数与日期。
- **法律文本不在这套文案里。** `PRIVACY.md`、随包副本 `app/src/main/assets/privacy_policy.txt`、`NOTICE` 与 `app/src/main/assets/licenses/NOTICE` 目前只有中文；不要擅自翻译或加进 `values-en/`，是否提供英文版由维护者决定。`PRIVACY.md` 改动后，随包副本按去掉标题井号和 `.zoterood` 反引号重新生成，`AppUpdateContractTest` 会逐字节比对。

## 截图

- 放 `docs/screenshots/`，PNG 格式。
- 手机竖屏和折叠屏/平板的展开态各拍几张，覆盖主要界面。
- 不含个人数据：文库内容、账号、API Key、令牌和带用户名的路径都要去掉。

## 文档放哪

- 给读者看的：`README.md`、`README.en.md`、`CHANGELOG.md`、`PRIVACY.md`、`SECURITY.md` 放仓库根目录；使用说明放 `docs/guide.md` 和 `docs/guide.en.md`。
- 给贡献者和维护者看的：本文、`docs/architecture.md`、`docs/releasing.md`、`docs/decisions.md`，放 `docs/`。
- 工作过程记录（清单、交接、测试剧本、门禁记录）不进仓库；没做完的事开 GitHub Issue。

文档不引行号；决定用标题，不用编号。

## 代码与安全约束（必须保持的不变量）

- **Zotero 只读**：只允许 `GET`；保留 `ZoteroReadOnlyHeaderInterceptor`、`ZoteroHostPinInterceptor` 和禁用重定向的设置。
- **OneDrive 最小权限**：scope 保持 `Files.Read User.Read offline_access`；不要引入 `client_secret`；保留 PKCE、`state` 恒定时间比较与一次性消费。令牌响应里出现这三项以外的 scope 一律不保存、不使用。
- **OneDrive 只读**：经过 OneDrive 客户端的请求只放行 `GET`（`GraphReadOnlyInterceptor`，应用拦截器与网络拦截器各一道）。
- **更新检查只读且手动**：`data/updates/` 的 GitHub 客户端只允许 `GET`，锁定 `api.github.com`、要求 HTTPS、不跟随重定向、不带任何凭据；保留 `GitHubReadOnlyHeaderInterceptor` 与 `GitHubHostPinInterceptor`。不要加自动检查、后台检查、应用内下载或安装；响应只当数据读，发布页 URL 由仓库名和解析后的版本号拼出，不要直接使用响应里的链接。
- **清单安全项**：不要打开 `allowBackup` / `fullBackupContent`，不要开启明文流量，不要把用户证书加入信任锚，保持 `FileProvider` 非导出且路径受限。新增 `uses-permission` 前确认必要，并同步更新 `PRIVACY.md` 与随包副本。
- **笔记 WebView**：不要启用 JavaScript、文件/内容访问、网络加载；不要放宽 HTML 清洗或 CSP。
- **日志与崩溃记录**：不得写入 API Key、token、PKCE verifier、`state` 或完整文库内容；新增敏感字段时同步更新 `SecretRedactor` / `CrashSanitizer`。
- **凭据**：不要提交 `*.jks`、`*.keystore`、`keystore.properties`、`local.properties`、`.env*`、`google-services.json`、真实 API Key/token，或含个人信息的截图与文库数据；测试夹具只用合成值。

## 提交与 PR

- 一个 PR 只做一件事，说明动机、行为变化、测试方式和风险。
- 不要改 `version.properties` 的版本字段，也不要创建 tag、发布 GitHub Release 或推送商店渠道；版本与发布由维护者执行。
- 功能变更追加到 `CHANGELOG.md` 的 `[Unreleased]` 段，不要新建版本标题。
- 代码风格：Kotlin 官方风格（`kotlin.code.style=official`），跟随现有文件的缩进与命名。
- PR 里写清实际运行过的命令和结果，以及未覆盖项（真机、真实账号、渠道等）；没跑过的检查不要写“已通过”。
- 缺陷和功能建议用 `.github/ISSUE_TEMPLATE/` 的表单；安全漏洞不要开公开 issue，按 `SECURITY.md` 私密报告。
