# 工具链升级评估：SDK 36 / AGP 9 / Compose BOM / Room

> **适用提交**：`8b8a82d chore: release foundation`（`git log --oneline -1`）。
> **评估日期**：2026-12-03。
> **执行角色**：P06 工具链升版员（只读审计；**未运行 Docker/Gradle**，未接触真机/模拟器）。
> **写入范围**：仅本文档。本轮没有修改任何 Gradle、Docker、CI 或源码文件。
> **渠道前提**：首发为 GitHub Releases 草稿，不提交 Play/F-Droid，不强制 `targetSdk 36`（任务书约束）。

## 1. 结论

**不存在必须升级的阻断，保持现状。** 本轮不修改 `compileSdk`、`targetSdk`、AGP、Gradle、Kotlin、Compose BOM 或 Room 的任何版本号。

依据（逐项核对见 §3、§4）：

1. AGP 8.7.3 官方支持的最大 API 就是 35，项目 `compileSdk = 35` 正好在其支持上限内（`app/build.gradle.kts:13`；AGP 8.7 release notes）。
2. Gradle 8.11.1 高于 AGP 8.7 要求的最低 Gradle 8.9，JDK 17 也满足 AGP 8.7 / Gradle 8.11.1 的要求（`gradle/wrapper/gradle-wrapper.properties:9`；`docker/Dockerfile:1`）。
3. Kotlin 2.1.0 与 KSP `2.1.0-1.0.29`、Compose 编译器插件 2.1.0 严格配对（`build.gradle.kts:3-6`）。
4. 当前 Compose BOM 2024.12.01（ui 1.7.6 / material3 1.3.1）与 Room 2.6.1 的 AAR 元数据都只要求 `minCompileSdk=34`，对 35 无压力（§3.2）。
5. 唯一“文档化不支持”的点是 **KGP 2.1.0 官方只支持到 Gradle 8.10，而项目用 8.11.1**（§4.2）。磁盘上现有构建产物表明该组合能跑通，故列为低风险待收敛项，不构成发布阻断。
6. AGP 9 是破坏性升级：需要 Gradle 9.1、Build Tools 36、KGP ≥ 2.2.10，并迁移到内置 Kotlin / 新 DSL（§6.2）。本轮没有触发条件，不做。

> 一句话：**现在升级只能“显得新”，不能解决任何已知阻断；反而会把发布门槛从“已验证的 35 栈”换成“未验证的 36/AGP9 栈”。**

## 2. 现状快照

| 项目 | 当前值 | 证据 |
|---|---|---|
| `compileSdk` | 35 | `app/build.gradle.kts:13` |
| `minSdk` | 26 | `app/build.gradle.kts:17` |
| `targetSdk` | 35 | `app/build.gradle.kts:18` |
| `versionCode` / `versionName` | 1 / 1.0.0 | `app/build.gradle.kts:19-20` |
| AGP | 8.7.3 | `build.gradle.kts:2` |
| Kotlin（android / compose / serialization） | 2.1.0 | `build.gradle.kts:3-5` |
| KSP | 2.1.0-1.0.29 | `build.gradle.kts:6` |
| Gradle Wrapper | 8.11.1，发行包 SHA-256 固定 | `gradle/wrapper/gradle-wrapper.properties:9-10` |
| JDK（镜像/CI） | Temurin 17 | `docker/Dockerfile:1`；`.github/workflows/check.yml:36`；`release.yml:40` |
| 镜像/CI 安装的 SDK | `platforms;android-35`、`build-tools;35.0.0` | `docker/Dockerfile:105-106`；`check.yml:44`；`release.yml:48` |
| Compose BOM | 2024.12.01 → ui 1.7.6、material3 1.3.1、material3-window-size-class 1.3.1 | `app/build.gradle.kts:80,87`；BOM POM 实测 |
| Room | 2.6.1（runtime / ktx / compiler） | `app/build.gradle.kts:92-94` |
| Room schema | v1、v2、v3 三份 JSON | `app/schemas/io.github.lionelsy.zoteroreader.data.db.AppDatabase/{1,2,3}.json` |
| `buildToolsVersion` | 未声明（AGP 取默认值） | 全仓库 `grep -rn "buildToolsVersion"` 无命中 |
| 原生库 | `app/src` 下无预编译 `.so` | `find app/src -name "*.so"` 无输出 |

`gradle.properties` 只有内存/并行/缓存与 AndroidX 开关，没有会影响 SDK 版本的隐藏开关（`gradle.properties:1-9`）。

## 3. 本轮实际执行的核对

### 3.1 本地命令（可复现）

| 核对项 | 命令 | 结果 |
|---|---|---|
| Wrapper jar 是否为 Gradle 官方 v8.11.1 | `curl -o /tmp/gw-8.11.1.jar https://raw.githubusercontent.com/gradle/gradle/v8.11.1/gradle/wrapper/gradle-wrapper.jar` + `shasum -a 256` 两侧对比 | 均为 `2db75c40782f5e8ba1fc278a5574bab070adccb2d21ca5a6e5ed840888448046`，**一致** |
| Wrapper 发行包校验和是否等于官方 | `curl -fsSL https://services.gradle.org/distributions/gradle-8.11.1-bin.zip.sha256` | `f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6`，与 `gradle-wrapper.properties:10` **一致** |
| 4 个插件坐标是否真实存在 | `curl -s -o /dev/null -w '%{http_code}'` 访问 AGP 8.7.3 / KGP 2.1.0 / compose 插件 2.1.0 / KSP 2.1.0-1.0.29 的 POM | 全部 **200** |
| 现有测试报告 | 解析 `app/build/test-results/testDebugUnitTest/*.xml`（26 个文件） | **261 tests / 0 failures / 0 errors / 0 skipped**（文件时间 2026-12-03 08:30，非本轮执行） |
| 现有 lint 报告 | 读 `app/build/reports/lint-results-release.txt` 末尾 | **0 errors, 21 warnings**（文件时间 2026-12-03 02:48，非本轮执行） |

> 这两份报告是磁盘上已有产物，**不能当作本轮通过的证据**，只说明当前版本组合在本机/工作流里曾经产出过成功报告。本轮没有重新运行 `docker-build.sh` 或 `./gradlew`。

### 3.2 依赖 AAR 元数据（从 Google Maven 直接解包）

对关键 AAR 执行 `unzip -p <aar> META-INF/com/android/build/gradle/aar-metadata.properties`：

| 依赖 | `minCompileSdk` | `minAndroidGradlePluginVersion` |
|---|---|---|
| `androidx.compose.ui:ui-android:1.7.6`（当前 BOM） | 34 | 1.0.0 |
| `androidx.compose.material3:material3-android:1.3.1`（当前 BOM） | 34 | 1.0.0 |
| `androidx.compose.ui:ui-android:1.9.0` | 35 | 8.6.0 |
| `androidx.compose.ui:ui-android:1.10.0` | 35 | 8.6.0 |
| `androidx.compose.ui:ui-android:1.11.0` | 35 | 8.6.0 |
| `androidx.compose.ui:ui-android:1.13.1`（BOM 2026.12.00） | **37**（`minCompileMinorSdk=1`） | **9.1.0** |
| `androidx.compose.material3:material3-android:1.4.0` | 35 | 8.6.0 |
| `androidx.compose.material3:material3-android:1.5.0`（BOM 2026.12.00） | **37** | **9.1.0** |
| `androidx.room:room-runtime-android:2.6.1` | 34 | 1.0.0 |
| `androidx.room:room-runtime-android:2.7.0` | 34 | 1.0.0 |
| `androidx.room:room-runtime-android:2.8.0` | 34 | 8.1.1 |
| `androidx.room:room-runtime-android:2.8.5`（当前最新） | 34 | 8.1.1 |

结论：**当前 Compose 与 Room 的选型都能在 `compileSdk 35` 下工作；但最新的 Compose BOM 已经要求 `compileSdk 37 + AGP 9.1.0`，不是本轮能追的目标。**

### 3.3 官方文档核对（2026-12-03 读取）

| 事实 | 来源 |
|---|---|
| AGP 8.7 最大支持 API 35；最低 Gradle 8.9；默认 Build Tools **34.0.0**；JDK 17 | https://developer.android.com/build/releases/past-releases/agp-8-7-0-release-notes |
| AGP 8.9 最大 API 35；最低 Gradle 8.11.1；默认 BT 35.0.0 | https://developer.android.com/build/releases/past-releases/agp-8-9-0-release-notes |
| AGP 8.10 最大 API 36；最低 Gradle 8.11.1；默认 BT 35.0.0；JDK 17 | https://developer.android.com/build/releases/past-releases/agp-8-10-0-release-notes |
| AGP 8.13 最大 API 36.1；最低 Gradle 8.13；默认 BT 35.0.0；JDK 17 | https://developer.android.com/build/releases/past-releases/agp-8-13-0-release-notes |
| AGP 9.0 最大 API 36.1；最低 Gradle 9.1.0；BT 36.0.0；JDK 17；KGP 最低 2.2.10 | https://developer.android.com/build/releases/agp-9-0-0-release-notes |
| AGP 9.5（当前主线）最大 API 37；最低 Gradle 9.6.0；BT 36.0.0 | https://developer.android.com/build/releases/gradle-plugin |
| 用 Android 16 SDK（API 36）要求 AGP ≥ 8.9.0-rc01 | https://developer.android.com/about/versions/16/setup-sdk |
| KGP 2.1.0–2.1.10 官方支持 Gradle 7.6.3–**8.10**；2.1.20–2.1.21 到 8.12.1；2.2.x 到 8.14 | https://kotlinlang.org/docs/gradle-configure-project.html（文档源文件实测） |
| Android 16（targetSdk 36）行为变化：edge-to-edge 退出开关失效；预测性返回默认开启、`onBackPressed` 不再回调；`sw≥600dp` 忽略方向/可调整大小/宽高比限制 | https://developer.android.com/about/versions/16/behavior-changes-16 |
| Room 2.7.0（2025-04-09）要求 Kotlin 2.0 语言版本，推荐 KSP2；Room 2.8.0（2025-09-10）把 Android minSdk 从 21 提到 23、Room Gradle Plugin 最低 AGP 8.4 | https://developer.android.com/jetpack/androidx/releases/room |
| 最新版本：Compose BOM `2026.12.00`、Room `2.8.5` | Google Maven `maven-metadata.xml` |

## 4. 非阻断问题与风险（本轮不修）

### 4.1 Build Tools 版本与镜像声明不一致（中）

- AGP 8.7 的**默认** Build Tools 是 34.0.0；项目没有声明 `buildToolsVersion`（全仓库 grep 无命中）。
- 镜像与 CI 只安装 35.0.0（`docker/Dockerfile:103-106`、`check.yml:44`、`release.yml:48`）。
- 因此首次构建会联网到 `dl.google.com` 补装 34.0.0；这与文档宣称的“镜像/CI 同版本 35.0.0”不一致，也降低了离线/受限网络下的可复现性。2026-12-03 版的 `docs/releasing.md` 曾记录门控日志出现过 “Installing Android SDK Build-Tools 34”；该文件已于 2026-12-05 重写，不再保留那段门控记录（现 §1.1 只写明实际使用的 Build Tools 版本没有复核）。
- 建议（下一轮，非本轮）：在 `app/build.gradle.kts` 固定 `buildToolsVersion = "35.0.0"`（与已安装版本对齐），或在 Dockerfile/CI 补装 `build-tools;34.0.0`。二选一即可，不要同时改。

### 4.2 KGP 2.1.0 + Gradle 8.11.1 超出官方支持表（中低）

- 官方兼容表：Kotlin 2.1.0–2.1.10 对应 Gradle 7.6.3–8.10；8.11.1 超出该范围。
- 项目实际组合是 KGP 2.1.0 + Gradle 8.11.1（`build.gradle.kts:3`、`gradle-wrapper.properties:9`）。磁盘上的测试/lint 报告说明它**能跑通**，但这是“未文档化支持”的组合，后续升级 Gradle 或换 JDK 时可能先出问题。
- 收敛方向（任选其一，需重跑完整门）：
  - **A（推荐）**：Kotlin 升到 2.1.21（官方支持 Gradle 8.12.1），同时把 KSP 换成与 2.1.21 配对的版本、Compose 插件跟随 2.1.21。
  - **B**：Gradle 降到 8.10.2（仍在 AGP 8.7 最低 8.9 之上），同步改 `gradle-wrapper.properties` 的 URL/SHA 与 `docker/Dockerfile` 的 `GRADLE_VERSION`/`GRADLE_SHA256`。
- 本轮不做：两种方案都要动根构建文件，且需要完整门验证，不属于“保持现状”的发布准备。

### 4.3 Wrapper 下载源是单一镜像（低）

- `distributionUrl` 指向腾讯云镜像（`gradle-wrapper.properties:9`），CI 注释也承认“如果 GitHub runner 访问不了镜像，需要维护者手工切回 services.gradle.org”（`check.yml:52-53`）。
- 完整性有 SHA-256 兜底（已核对与官方一致），**安全性没问题；可用性是单点**：镜像不可达时 CI 会失败。属于运维项，不是工具链版本问题。

### 4.4 无真机/模拟器覆盖（低，记入未覆盖）

- 本轮没有设备，`targetSdk 35` 的 edge-to-edge、Android 16 设备上的兼容行为、大屏/分屏、返回手势均未实测。
- 代码侧有准备：`MainActivity.kt:36` 调用 `enableEdgeToEdge()`，全仓有 34 行匹配 WindowInsets / insets padding 相关符号（含 import）；`MainScreen.kt:474,514,530,594` 使用 `BackHandler`（走 `OnBackPressedDispatcher`，与预测性返回兼容）。但代码存在 ≠ 设备通过。

## 5. 为什么本轮不升级

1. **渠道不要求**：GitHub Releases 草稿不检查 targetSdk；Play 的 target API 门槛只对 Play 生效（任务书明确本轮不提交 Play/F-Droid）。
2. **没有依赖逼宫**：已抽查的关键依赖 `minCompileSdk` 都 ≤ 35（§3.2），现有构建报告也没有出现 `Dependency requires compileSdk ...` 一类错误；未做全量依赖解析（§8）。
3. **升级成本不对称**：SDK 36 需要 AGP 8.10+ 与平台 36；AGP 9 还需要 Gradle 9.1、内置 Kotlin 迁移、KGP 2.2.10、BT 36，并重跑全部测试/签名/升级演练。收益只是“版本号更新”，风险却是发布阻断。
4. **版本号不是质量指标**：本轮的任务是发布准备，任何版本变更都必须由“阻断”或“明确收益”驱动；两者都不存在。

## 6. 后续升级条件与风险

### 6.1 `compileSdk 36` / `targetSdk 36`

**触发条件（任一）**
- 决定提交 Google Play（Play 的 target API 要求会强制 36；本轮不适用）。
- 某个必须使用的库要求 `minCompileSdk=36`。
- 需要 Android 16 的新 API 或行为。

**前置版本**
- AGP **≥ 8.10**（AGP 8.10 最大 API 36、最低 Gradle 8.11.1、默认 BT 35.0.0、JDK 17）。
  - 注意：Android 16 setup 文档写“AGP ≥ 8.9.0-rc01”，但 AGP 8.9 自己的兼容表仍写最大 API 35；**以 8.10 为实际下限更稳**。
- 安装 `platforms;android-36`（Dockerfile 与两个 workflow 都要加）。
- Gradle 可维持 8.11.1（AGP 8.10 的最低要求就是 8.11.1），但 KGP 2.1.0 的 8.10 上限问题会同时暴露（§4.2）。

**改动面**
- `app/build.gradle.kts:13,18`；`docker/Dockerfile:105`；`check.yml:44`；`release.yml:48`。
- 若同时升 AGP，`build.gradle.kts:2` 与 `gradle-wrapper.properties` 也要动。

**行为风险（只在 targetSdk 36 时生效）**
| 变化 | 对本项目的影响 | 需要的验证 |
|---|---|---|
| edge-to-edge 退出开关被禁用 | 已在 35 强制，代码已 `enableEdgeToEdge` 且有 insets 处理，风险低 | Android 15/16 真机逐屏检查状态栏/导航栏遮挡 |
| 预测性返回默认开启，`onBackPressed` 不再回调 | 代码用 `BackHandler`（4 处），理论上兼容；自定义返回逻辑需实测 | 返回手势、PDF/笔记/设置三层的返回栈 |
| `sw≥600dp` 忽略方向/可调整大小/宽高比 | Manifest 已 `resizeableActivity="true"`、无 `screenOrientation`（`AndroidManifest.xml:32`） | 平板/分屏/自由窗口 |
| `elegantTextHeight` 废弃 | 应用主要中文/英文，影响小 | 泰语等复杂文字如未来支持再测 |

**最低成本路径**：先只升 `compileSdk 36`（保持 `targetSdk 35`）拿新 API，行为不变；确认无回归后再把 `targetSdk` 提到 36 并做设备回归。

### 6.2 AGP 9.x

**触发条件**
- 必须使用 AGP 9 才支持的新 API/新 DSL；或 AGP 8.x 线停止维护到无法接受；或 Play 将来把 target API 提到 37（届时需要 compileSdk 37，只能走 AGP 9.1+）。

**前置版本（AGP 9.0）**
- Gradle **9.1.0**、Build Tools **36.0.0**、JDK 17、KGP **≥ 2.2.10**、KSP ≥ 2.2.10-2.0.2。
- 默认启用 **内置 Kotlin** 与 **新 DSL**；`org.jetbrains.kotlin.android` 与新 DSL 不兼容，必须迁移或设置 `android.builtInKotlin=false` / `android.newDsl=false` 临时退出。
- 这些退出开关会在 **AGP 10（2026 年中）移除**，所以 AGP 9 只是过渡，最终必须迁到内置 Kotlin。

**对本项目的具体影响**
- 项目没有用 `applicationVariants`、`variantFilter` 等旧 Variant API；`getDefaultProguardFile("proguard-android-optimize.txt")` 在 9.0 仍受支持（只禁用了 `proguard-android.txt`）。
- `buildFeatures.buildConfig = true` 是显式声明（`app/build.gradle.kts:45`），不受 9.0 默认值翻转影响。
- Room 走 KSP：AGP 9.0 会把低于 2.2.10-2.0.2 的 KSP 自动抬到该版本，需要同步核对 Room 2.6.1 与新 KSP 的兼容性——这会把 Room 升级也拖进来。
- R8 默认行为变化较多（如 `-keep class A` 不再隐含保留默认构造器、`-processkotlinnullchecks` 默认 `remove_message`）。本项目 `isMinifyEnabled = false`（`app/build.gradle.kts:27,34`），短期影响小，但一旦开启混淆必须重新验证。

**风险**：这是四个升级项里最大的一次，必须单独立项、单独分支、跑完整门 + release 签名演练 + 真机回归，不能和 SDK 36 混在一个提交里。

### 6.3 Compose BOM

**现状**：BOM 2024.12.01 → ui 1.7.6、material3 1.3.1、material3-window-size-class 1.3.1；`material3-window-size-class` 还额外写死了 1.3.1（`app/build.gradle.kts:87`），与 BOM 一致但属于重复声明。

**可以在当前 `compileSdk 35` 内平滑升级的抽查区间**（实测 AAR 元数据）：
- 已抽查的 Compose UI 1.9.0 / 1.10.0 / **1.11.0**、Material3 **1.4.0**：`minCompileSdk=35`、`minAGP=8.6.0`，当前 AGP 8.7.3 满足。
- 这意味着“把 Compose 从 2024.12 升到 2025 年中的版本”本身不需要 SDK 36。

**被上游门槛锁死的区间**：
- BOM `2026.12.00`（ui 1.13.1 / material3 1.5.0）要求 `minCompileSdk=37`、`minAGP=9.1.0`。
- 也就是说：**追最新 Compose 会直接跳过 SDK 36，要求 SDK 37 + AGP 9.1**。本轮乃至下一轮都不应以此为目标。

**耦合关系**：Compose 编译器插件版本必须等于 Kotlin 版本（`build.gradle.kts:4`）。升 Kotlin 必须同时升该插件，否则编译失败；BOM 与 Kotlin 版本则相对独立。

**风险**：Material3 1.4/1.5 有 API/视觉变化；项目没有 instrumentation/截图测试（无设备），升级后需要人工过一遍主要界面。

### 6.4 Room

**现状**：2.6.1（runtime/ktx/compiler），schema v1–v3 已提交，`ksp { arg("room.schemaLocation", ...) }`（`app/build.gradle.kts:65-67`），迁移执行测试在 `app/src/test/java/io/github/lionelsy/zoteroreader/data/db/Migration2To3ExecutionTest.kt`。

**升级可行性（好消息）**：
- 最新 Room **2.8.5** 的 AAR 元数据仍是 `minCompileSdk=34`、`minAGP=8.1.1`、`minSdk=23`。项目 `minSdk 26`、`compileSdk 35`、AGP 8.7.3 全部满足。
- **Room 是四项里唯一可以完全不动 SDK/AGP 就升级的**。

**前置条件**
- Room 2.7.0 起要求项目用 **Kotlin 2.0+ 语言版本**（项目 2.1.0 满足），并推荐 **KSP2**。
- Room 2.8.0 把 `minSdk` 提到 23、Room Gradle Plugin 最低 AGP 8.4（项目未用该插件，不受影响）。
- KSP 版本必须与 Kotlin 严格配对；若切 KSP2，需要确认 `ksp.useKSP2` 配置与 Room 2.8.x 的组合，并重跑 schema 生成。

**风险**
- `room.schemaLocation` 的 KSP 参数在 2.7+ 是否仍按原方式工作、是否需要改用 Room Gradle Plugin，要在升级分支实测；**schema 1/2/3 必须保留**，否则已安装用户的迁移链断裂。
- 生成代码从 Java 切到 Kotlin（2.7 起默认）会改变编译产物，需要确认 KSP 任务与增量编译正常。
- 现有 JVM 测试用 `sqlite-jdbc` 模拟 Android SQLite；Room 升级后迁移测试仍应通过，但它不是 Android SQLite 的逐字节等价物（`app/build.gradle.kts:113-116` 注释已说明）。

### 6.5 Kotlin / Gradle / JDK 的连带关系

- 升 Gradle 9 必须同时满足 AGP 9（Gradle 9.1+）与 KGP（2.2+）；单独升 Gradle 9 会同时打破当前 AGP 8.7 与 KGP 2.1.0 的支持范围。
- JDK 17 目前够用；AGP 9 / Gradle 9 仍支持 JDK 17，无需先上 21。
- 顺序建议：**Room → Compose（35 区间内）→ compileSdk 36 + AGP 8.10/8.13 + Kotlin 2.2.x + Gradle 8.13/8.14 → targetSdk 36 设备回归 → AGP 9 + Gradle 9.1 + 内置 Kotlin → 最新 Compose（SDK 37）**。每一步单独提交、单独跑门。

## 7. 升级时必须执行的验证（本轮未执行）

```bash
# 完整门（与 docs/releasing.md §4.2 一致）
bash docker-build.sh :app:testDebugUnitTest :app:lintRelease :app:assembleRelease

# 依赖解析与冲突
./gradlew :app:dependencies --configuration releaseRuntimeClasspath

# SDK 平台/构建工具确认
sdkmanager --list_installed

# 迁移与 schema（若升 Room）
./gradlew :app:testDebugUnitTest --tests '*Migration*'
```

设备项（无真机/模拟器，全部未覆盖）：Android 15 与 16 上的安装/覆盖安装、edge-to-edge 遮挡、预测性返回、分屏/平板、PDF 打开、OAuth 回调、Room 迁移后数据保留。

## 8. 本轮未执行 / 未覆盖

- **未运行 Docker / Gradle**，未重新生成任何报告；§3.1 的测试与 lint 数字来自磁盘既有文件（时间戳已注明），不是本轮结果。
- 未做依赖全量解析（只抽检关键 AAR 元数据），未验证所有传递依赖的 `minCompileSdk`。
- 未接触真机/模拟器，未验证 Android 15/16 行为、未做安装/升级演练。
- 未核对 Dockerfile 中 cmdline-tools 的 SHA-1、未构建镜像。
- 未修改版本号、未改根 Gradle/Docker/CI、未创建 tag、未推送、未发布。

## 9. 待维护者决定

1. 是否固定 `buildToolsVersion = "35.0.0"`（或镜像补装 34.0.0），消除“声明 35、实际 34”的偏差。
2. KGP/Gradle 收敛方向：Kotlin 2.1.21（推荐）还是 Gradle 8.10.2。
3. 何时启动 SDK 36：若确定只走 GitHub Releases，可继续停留在 35；若未来上 Play，则必须排期。
4. 是否接受 Compose BOM 停留在 2024.12.01（或只升到 ui 1.11.0 / material3 1.4.0），直到完成 SDK 36/37 + AGP 9 的整体迁移。

## 10. 证据来源汇总

- 仓库文件：`build.gradle.kts`、`app/build.gradle.kts`、`gradle.properties`、`settings.gradle.kts`、`gradle/wrapper/gradle-wrapper.properties`、`docker/Dockerfile`、`docker-build.sh`、`.github/workflows/check.yml`、`.github/workflows/release.yml`、`app/src/main/AndroidManifest.xml`、`app/src/main/java/io/github/lionelsy/zoteroreader/MainActivity.kt`、`app/src/main/java/io/github/lionelsy/zoteroreader/ui/MainScreen.kt`、`docs/releasing.md`。
- 构建产物（既有，非本轮）：`app/build/test-results/testDebugUnitTest/*.xml`、`app/build/reports/lint-results-release.txt`、`app/build/outputs/apk/{debug,release}/`。
- 上游元数据：Gradle 官方 SHA-256 与 v8.11.1 wrapper jar、Google Maven 的 AAR/POM/metadata、developer.android.com 的 AGP/Android 16/Room 文档、kotlinlang.org 的 Gradle 兼容表。
