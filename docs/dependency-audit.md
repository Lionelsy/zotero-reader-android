# 依赖坐标与漏洞巡检（releaseRuntimeClasspath）

状态：P06 巡检完成（2026-12-03）；2026-12-05 随 `NOTICE` 修订按完整依赖报告补入 6 个坐标并重跑 OSV（见 §0、§1.3、§4.1）；2026-12-06 增加 release 构建时的自动核对（H-22，见 §6）。本文件只做依赖坐标清点与漏洞情报查询，不做许可证结论、不替代 NOTICE，也不构成安全保证。

## 0. 结论摘要

- **2026-12-05**：工作流取得完整的 `releaseRuntimeClasspath` 报告，release 运行时共 **115 个唯一 `group:artifact`**——报告顶层 24 个（22 个 `implementation`、1 个 platform、1 个未在 `app/build.gradle.kts` 声明的 `org.jetbrains.kotlin:kotlin-stdlib`），传递 91 个。§2、§3 已按它更新，与 `NOTICE` §3.1、§3.2 的 115 行一一对应；本文件按“是否声明”分组，`kotlin-stdlib` 计入传递，所以 §2 为 22 + 1 个、§3 为 92 个。
- **2026-12-03 的记录**：当次只拿到报告尾部，解析出 107 个唯一坐标，另补入 2 个可交叉确认的坐标，查询集 109 个。相对完整报告，那份清单缺 6 个坐标（见 §1.3）。
- 对 115 个 Maven 坐标按精确解析版本调用 OSV `querybatch`：HTTP 200，**0 个命中**（2026-12-04 UTC 执行，本地日期 2026-12-05；记录见 §4.1）。2026-12-03 对 109 个坐标的查询同为 0 命中。
- 0 命中只能说明“OSV 当前索引中没有匹配这些精确版本的公告”，**不能推出“无漏洞”**。OSV 对 AndroidX / Google Maven 的覆盖并不完整，本轮也没有查 NVD、Android Security Bulletin 或商业 SCA。
- 依赖一旦变化，`NOTICE` §2/§3 与本文件 §2/§3 必须同步重做（见 §6）。

## 1. 输入、范围与口径

### 1.1 实际输入

1. 2026-12-03：工作流统一执行的 `:app:dependencies --configuration releaseRuntimeClasspath` 输出（`BUILD SUCCESSFUL in 17s`，exit=0）。当次提供的只是 **tail**，首行为被截断的 `tlin:kotlin-stdlib:1.8.22 -> 2.1.0 (*)`（原文应为 `org.jetbrains.kotlin:kotlin-stdlib-common`）。
2. 2026-12-05：同一命令的**完整**报告（`bash docker-build.sh :app:dependencies --configuration releaseRuntimeClasspath`，`BUILD SUCCESSFUL in 19s`，exit=0，依赖树 661 行）。`->` 取箭头后的版本，`(c)` 约束行与 `(*)` 重复行不重复计数，去重后 115 个坐标；`NOTICE` 2026-12-05 修订用的就是这一份。
3. `app/build.gradle.kts:150-209` 的直接依赖声明（`implementation` 在 `:152-186`）；插件版本见根 `build.gradle.kts:1-7`。
4. release APK 的 `META-INF/*.version` 标记，用于交叉确认实际打包的 AndroidX/KotlinX 构件（只读检查，未重跑构建）。
5. `NOTICE` §1/§3 的坐标与盲区说明，用于对比可见集合是否漏项。

两次更新都**没有在本文件的角色内运行 Gradle 或 Docker**；构建与依赖报告由工作流统一执行。2026-12-03 实际执行的外部命令包括 `curl`（OSV）、`unzip -l`（APK 标记）、`shasum`/`stat`（APK 元数据），其余为本地只读检索与解析脚本；2026-12-05 的补查只执行了 `curl`（OSV `querybatch`，115 个坐标一批与正控制组一批），其余内容取自工作流提供的完整报告。

### 1.2 分组口径

- “直接”指在 `app/build.gradle.kts` 的 `dependencies {}` 中以 release runtime 配置声明（`implementation` / `platform`）。
- “传递”指依赖报告中出现、但未直接声明的坐标，包含 KMP 的 `-android` / `-jvm` 变体和 BOM；`kotlin-stdlib` 虽在报告顶层，因未声明而计入此类。
- 版本取 Gradle 报告中的**解析结果**（`旧版本 -> 新版本` 取箭头右侧）；报告里 `(c)` 是约束行，不作为独立依赖计数。
- `debugImplementation`、`testImplementation`、`androidTestImplementation`、`ksp` 与构建插件不在 `releaseRuntimeClasspath`，本轮不纳入漏洞查询（见 §5）。

### 1.3 可见性与补入项

- 2026-12-03 的尾部解析出 107 个唯一坐标；把 `-android` / `-jvm` 变体合并回根坐标后为 82 个逻辑坐标（其中 2 个是 BOM/platform，不产生代码）。
- 当次补入 2 个尾部不可见的坐标：`androidx.versionedparcelable:versionedparcelable:1.1.1`（release APK 含其 `META-INF` 版本标记，`NOTICE` §3.2 也列出）和 `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.9.0`（KMP 根坐标实际打包的 JVM 变体）。完整报告确认这两个坐标都在图中。
- 2026-12-05 按完整报告补入 6 个坐标（2026-12-03 的 109 个里没有它们）：
  - `androidx.annotation:annotation-jvm:1.8.1`、`androidx.collection:collection-jvm:1.4.4`、`androidx.lifecycle:lifecycle-common-jvm:2.8.7`：AndroidX 的 KMP `-jvm` 变体，没有 APK 版本标记可交叉；
  - `androidx.lifecycle:lifecycle-runtime-android:2.8.7`：`lifecycle-runtime` 的 Android 变体；
  - `org.jetbrains:annotations:23.0.0`：`kotlinx-coroutines-core-jvm:1.9.0` 的 compile 依赖；
  - `org.jetbrains.kotlinx:kotlinx-coroutines-bom:1.9.0`：BOM。
- 完整报告共 115 个坐标：顶层 24 个、传递 91 个；含 BOM/platform 3 个、`-android` 变体 23 个、`-jvm` 模块 7 个。本文件 §2、§3 现与之一一对应。

## 2. 直接依赖（release runtime）

`compose-bom` 是 platform POM，只对齐版本、不产生代码；其余 22 个为直接代码依赖。

| # | 坐标 | 解析版本 | 声明位置 |
|---|---|---|---|
| 1 | `androidx.activity:activity-compose` | 1.9.3 | `app/build.gradle.kts:156` |
| 2 | `androidx.browser:browser` | 1.8.0 | `app/build.gradle.kts:185` |
| 3 | `androidx.compose.material3:material3` | 1.3.1 | `app/build.gradle.kts:166` |
| 4 | `androidx.compose.material3:material3-window-size-class` | 1.3.1 | `app/build.gradle.kts:168` |
| 5 | `androidx.compose.material:material-icons-extended` | 1.7.6 | `app/build.gradle.kts:167` |
| 6 | `androidx.compose.ui:ui` | 1.7.6 | `app/build.gradle.kts:163` |
| 7 | `androidx.compose.ui:ui-graphics` | 1.7.6 | `app/build.gradle.kts:164` |
| 8 | `androidx.compose.ui:ui-tooling-preview` | 1.7.6 | `app/build.gradle.kts:165` |
| 9 | `androidx.core:core-ktx` | 1.15.0 | `app/build.gradle.kts:152` |
| 10 | `androidx.lifecycle:lifecycle-runtime-compose` | 2.8.7 | `app/build.gradle.kts:154` |
| 11 | `androidx.lifecycle:lifecycle-runtime-ktx` | 2.8.7 | `app/build.gradle.kts:153` |
| 12 | `androidx.lifecycle:lifecycle-viewmodel-compose` | 2.8.7 | `app/build.gradle.kts:155` |
| 13 | `androidx.navigation:navigation-compose` | 2.8.5 | `app/build.gradle.kts:157` |
| 14 | `androidx.room:room-ktx` | 2.6.1 | `app/build.gradle.kts:174` |
| 15 | `androidx.room:room-runtime` | 2.6.1 | `app/build.gradle.kts:173` |
| 16 | `androidx.security:security-crypto` | 1.1.0-alpha06 | `app/build.gradle.kts:186` |
| 17 | `androidx.window:window` | 1.3.0 | `app/build.gradle.kts:158` |
| 18 | `com.squareup.okhttp3:okhttp` | 4.12.0 | `app/build.gradle.kts:178` |
| 19 | `com.squareup.retrofit2:converter-kotlinx-serialization` | 2.11.0 | `app/build.gradle.kts:180` |
| 20 | `com.squareup.retrofit2:retrofit` | 2.11.0 | `app/build.gradle.kts:179` |
| 21 | `org.jetbrains.kotlinx:kotlinx-coroutines-android` | 1.9.0 | `app/build.gradle.kts:182` |
| 22 | `org.jetbrains.kotlinx:kotlinx-serialization-json` | 1.7.3 | `app/build.gradle.kts:181` |
| — | `androidx.compose:compose-bom` | 2024.12.01 | `app/build.gradle.kts:161-162`（platform） |

行号为 2026-12-05 的 `app/build.gradle.kts`（2026-12-03 记录的 `:75-111` 已随文件改动失效）。

说明：`androidx.compose.ui:ui`、`ui-graphics`、`ui-tooling-preview`、`material3`、`material-icons-extended` 的版本由 BOM 2024.12.01 对齐；`material3-window-size-class` 为显式 1.3.1。`org.jetbrains.kotlin:kotlin-stdlib:2.1.0` 也出现在报告顶层，但没有声明位置，按 §1.2 的口径列在 §3。

## 3. 传递依赖

以下 92 个坐标是 2026-12-05 完整报告中的传递坐标；相对 2026-12-03 的 86 个补入 6 个（见 §1.3）。KMP 根坐标与 `-android` / `-jvm` 变体同时保留，便于 OSV 精确匹配；备注列说明重复关系。

| # | 坐标 | 解析版本 | 备注 |
|---|---|---|---|
| 1 | `androidx.activity:activity` | 1.9.3 |  |
| 2 | `androidx.activity:activity-ktx` | 1.9.3 |  |
| 3 | `androidx.annotation:annotation` | 1.8.1 |  |
| 4 | `androidx.annotation:annotation-experimental` | 1.4.1 |  |
| 5 | `androidx.annotation:annotation-jvm` | 1.8.1 | 2026-12-05 补入；`annotation` 的 JVM 变体 |
| 6 | `androidx.arch.core:core-common` | 2.2.0 |  |
| 7 | `androidx.arch.core:core-runtime` | 2.2.0 |  |
| 8 | `androidx.autofill:autofill` | 1.0.0 |  |
| 9 | `androidx.collection:collection` | 1.4.4 |  |
| 10 | `androidx.collection:collection-jvm` | 1.4.4 | 2026-12-05 补入；`collection` 的 JVM 变体 |
| 11 | `androidx.collection:collection-ktx` | 1.4.4 |  |
| 12 | `androidx.compose.animation:animation` | 1.7.6 |  |
| 13 | `androidx.compose.animation:animation-android` | 1.7.6 | KMP 根坐标 `animation` 的 Android 变体 |
| 14 | `androidx.compose.animation:animation-core` | 1.7.6 |  |
| 15 | `androidx.compose.animation:animation-core-android` | 1.7.6 | KMP 根坐标 `animation-core` 的 Android 变体 |
| 16 | `androidx.compose.foundation:foundation` | 1.7.6 |  |
| 17 | `androidx.compose.foundation:foundation-android` | 1.7.6 | KMP 根坐标 `foundation` 的 Android 变体 |
| 18 | `androidx.compose.foundation:foundation-layout` | 1.7.6 |  |
| 19 | `androidx.compose.foundation:foundation-layout-android` | 1.7.6 | KMP 根坐标 `foundation-layout` 的 Android 变体 |
| 20 | `androidx.compose.material3:material3-android` | 1.3.1 | KMP 根坐标 `material3` 的 Android 变体 |
| 21 | `androidx.compose.material3:material3-window-size-class-android` | 1.3.1 | KMP 根坐标 `material3-window-size-class` 的 Android 变体 |
| 22 | `androidx.compose.material:material-icons-core` | 1.7.6 |  |
| 23 | `androidx.compose.material:material-icons-core-android` | 1.7.6 | KMP 根坐标 `material-icons-core` 的 Android 变体 |
| 24 | `androidx.compose.material:material-icons-extended-android` | 1.7.6 | KMP 根坐标 `material-icons-extended` 的 Android 变体 |
| 25 | `androidx.compose.material:material-ripple` | 1.7.6 |  |
| 26 | `androidx.compose.material:material-ripple-android` | 1.7.6 | KMP 根坐标 `material-ripple` 的 Android 变体 |
| 27 | `androidx.compose.runtime:runtime` | 1.7.6 |  |
| 28 | `androidx.compose.runtime:runtime-android` | 1.7.6 | KMP 根坐标 `runtime` 的 Android 变体 |
| 29 | `androidx.compose.runtime:runtime-saveable` | 1.7.6 |  |
| 30 | `androidx.compose.runtime:runtime-saveable-android` | 1.7.6 | KMP 根坐标 `runtime-saveable` 的 Android 变体 |
| 31 | `androidx.compose.ui:ui-android` | 1.7.6 | KMP 根坐标 `ui` 的 Android 变体 |
| 32 | `androidx.compose.ui:ui-geometry` | 1.7.6 |  |
| 33 | `androidx.compose.ui:ui-geometry-android` | 1.7.6 | KMP 根坐标 `ui-geometry` 的 Android 变体 |
| 34 | `androidx.compose.ui:ui-graphics-android` | 1.7.6 | KMP 根坐标 `ui-graphics` 的 Android 变体 |
| 35 | `androidx.compose.ui:ui-text` | 1.7.6 |  |
| 36 | `androidx.compose.ui:ui-text-android` | 1.7.6 | KMP 根坐标 `ui-text` 的 Android 变体 |
| 37 | `androidx.compose.ui:ui-tooling-preview-android` | 1.7.6 | KMP 根坐标 `ui-tooling-preview` 的 Android 变体 |
| 38 | `androidx.compose.ui:ui-unit` | 1.7.6 |  |
| 39 | `androidx.compose.ui:ui-unit-android` | 1.7.6 | KMP 根坐标 `ui-unit` 的 Android 变体 |
| 40 | `androidx.compose.ui:ui-util` | 1.7.6 |  |
| 41 | `androidx.compose.ui:ui-util-android` | 1.7.6 | KMP 根坐标 `ui-util` 的 Android 变体 |
| 42 | `androidx.concurrent:concurrent-futures` | 1.1.0 |  |
| 43 | `androidx.core:core` | 1.15.0 |  |
| 44 | `androidx.customview:customview-poolingcontainer` | 1.0.0 |  |
| 45 | `androidx.emoji2:emoji2` | 1.3.0 |  |
| 46 | `androidx.graphics:graphics-path` | 1.0.1 |  |
| 47 | `androidx.interpolator:interpolator` | 1.0.0 |  |
| 48 | `androidx.lifecycle:lifecycle-common` | 2.8.7 |  |
| 49 | `androidx.lifecycle:lifecycle-common-java8` | 2.8.7 |  |
| 50 | `androidx.lifecycle:lifecycle-common-jvm` | 2.8.7 | 2026-12-05 补入；`lifecycle-common` 的 JVM 变体 |
| 51 | `androidx.lifecycle:lifecycle-livedata-core` | 2.8.7 |  |
| 52 | `androidx.lifecycle:lifecycle-process` | 2.8.7 |  |
| 53 | `androidx.lifecycle:lifecycle-runtime` | 2.8.7 |  |
| 54 | `androidx.lifecycle:lifecycle-runtime-android` | 2.8.7 | 2026-12-05 补入；`lifecycle-runtime` 的 Android 变体 |
| 55 | `androidx.lifecycle:lifecycle-runtime-compose-android` | 2.8.7 | KMP 根坐标 `lifecycle-runtime-compose` 的 Android 变体 |
| 56 | `androidx.lifecycle:lifecycle-runtime-ktx-android` | 2.8.7 | KMP 根坐标 `lifecycle-runtime-ktx` 的 Android 变体 |
| 57 | `androidx.lifecycle:lifecycle-viewmodel` | 2.8.7 |  |
| 58 | `androidx.lifecycle:lifecycle-viewmodel-android` | 2.8.7 | KMP 根坐标 `lifecycle-viewmodel` 的 Android 变体 |
| 59 | `androidx.lifecycle:lifecycle-viewmodel-compose-android` | 2.8.7 | KMP 根坐标 `lifecycle-viewmodel-compose` 的 Android 变体 |
| 60 | `androidx.lifecycle:lifecycle-viewmodel-ktx` | 2.8.7 |  |
| 61 | `androidx.lifecycle:lifecycle-viewmodel-savedstate` | 2.8.7 |  |
| 62 | `androidx.navigation:navigation-common` | 2.8.5 |  |
| 63 | `androidx.navigation:navigation-common-ktx` | 2.8.5 |  |
| 64 | `androidx.navigation:navigation-runtime` | 2.8.5 |  |
| 65 | `androidx.navigation:navigation-runtime-ktx` | 2.8.5 |  |
| 66 | `androidx.profileinstaller:profileinstaller` | 1.3.1 |  |
| 67 | `androidx.room:room-common` | 2.6.1 |  |
| 68 | `androidx.savedstate:savedstate` | 1.2.1 |  |
| 69 | `androidx.savedstate:savedstate-ktx` | 1.2.1 |  |
| 70 | `androidx.sqlite:sqlite` | 2.4.0 |  |
| 71 | `androidx.sqlite:sqlite-framework` | 2.4.0 |  |
| 72 | `androidx.startup:startup-runtime` | 1.1.1 |  |
| 73 | `androidx.tracing:tracing` | 1.2.0 |  |
| 74 | `androidx.versionedparcelable:versionedparcelable` | 1.1.1 | 2026-12-03 的尾部未出现，当时由 APK 版本标记与 NOTICE 交叉补入；完整报告已直接出现 |
| 75 | `androidx.window.extensions.core:core` | 1.0.0 |  |
| 76 | `com.google.code.gson:gson` | 2.8.9 |  |
| 77 | `com.google.crypto.tink:tink-android` | 1.8.0 | KMP 根坐标 `tink` 的 Android 变体 |
| 78 | `com.google.guava:listenablefuture` | 1.0 |  |
| 79 | `com.squareup.okio:okio` | 3.6.0 | KMP 根坐标，不含 class |
| 80 | `com.squareup.okio:okio-jvm` | 3.6.0 |  |
| 81 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.1.0 | 依赖报告的顶层节点，但未在 `app/build.gradle.kts` 声明，按口径计入传递 |
| 82 | `org.jetbrains.kotlin:kotlin-stdlib-common` | 2.1.0 | 只有 POM |
| 83 | `org.jetbrains.kotlin:kotlin-stdlib-jdk7` | 1.9.10 | 过渡坐标，jar 内没有 `kotlin.*` 类 |
| 84 | `org.jetbrains.kotlin:kotlin-stdlib-jdk8` | 1.9.10 | 过渡坐标，jar 内没有 `kotlin.*` 类 |
| 85 | `org.jetbrains.kotlinx:kotlinx-coroutines-bom` | 1.9.0 | BOM，仅对齐版本，不产生代码 |
| 86 | `org.jetbrains.kotlinx:kotlinx-coroutines-core` | 1.9.0 | KMP 根坐标，不含 class |
| 87 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.9.0 | 2026-12-03 的尾部未展开，当时交叉补入；完整报告已直接出现 |
| 88 | `org.jetbrains.kotlinx:kotlinx-serialization-bom` | 1.7.3 | BOM，仅对齐版本，不产生代码 |
| 89 | `org.jetbrains.kotlinx:kotlinx-serialization-core` | 1.7.3 | KMP 根坐标，不含 class |
| 90 | `org.jetbrains.kotlinx:kotlinx-serialization-core-jvm` | 1.7.3 |  |
| 91 | `org.jetbrains.kotlinx:kotlinx-serialization-json-jvm` | 1.7.3 |  |
| 92 | `org.jetbrains:annotations` | 23.0.0 | 2026-12-05 补入；`kotlinx-coroutines-core-jvm:1.9.0` 的 compile 依赖 |

## 4. OSV 漏洞查询

### 4.1 请求记录

接口：`POST https://api.osv.dev/v1/querybatch`，`Content-Type: application/json`，`ecosystem` 固定为 `Maven`，每个查询使用上表的精确解析版本。2026-12-03 的四个批次查询日期为 **2026-12-03（UTC）**；2026-12-05 补查的两个批次为 **2026-12-04（UTC）**（本地日期 2026-12-05）。

| 批次 | UTC 时间 | 查询数 | HTTP | curl 用时 | 响应大小 | 命中 |
|---|---|---:|---:|---:|---:|---|
| 准备批（尾部可见坐标） | 2026-12-03T02:23:42Z | 107 | 200 | 0.542 s | 334 B | 0 |
| 正控制组（故意选已知脆弱版本） | 2026-12-03T02:24:24Z | 2 | 200 | 0.567 s | 667 B | 9 条公告 / 2 个包 |
| 补 `versionedparcelable` | 2026-12-03T02:27:10Z | 108 | 200 | 0.439 s | 337 B | 0 |
| 最终批（2026-12-03，109 个查询集） | 2026-12-03T02:27:54Z | 109 | 200 | 0.487 s | 340 B | 0 |
| **补入批（2026-12-05，115 个完整查询集）** | **2026-12-04T17:02:04Z** | **115** | **200** | **0.549 s** | **358 B** | **0** |
| 正控制组（2026-12-05 重跑，同样两个版本） | 2026-12-04T17:02:05Z | 2 | 200 | 0.422 s | 667 B | 9 条公告 / 2 个包 |

所有 `curl` 退出码均为 0。2026-12-03 最终批与 2026-12-05 补入批的响应 `results` 数组长度分别为 109 与 115，与各自查询数一致，均无 `vulns` 字段。

### 4.2 正控制组（证明接口与请求格式可用）

| 坐标:版本 | 返回公告 |
|---|---|
| `com.google.code.gson:gson:2.8.8` | `GHSA-4jrv-ppp4-jm57` |
| `org.apache.logging.log4j:log4j-core:2.14.1` | `GHSA-3pxv-7cmr-fjr4`、`GHSA-6hg6-v5c8-fphq`、`GHSA-7rjr-3q55-vv33`、`GHSA-8489-44mv-ggj8`、`GHSA-h383-gmxw-35v2`、`GHSA-jfh8-c2jp-5v3q`、`GHSA-p6xc-xr62-6r2g`、`GHSA-vc5p-v9hr-52mj` |

控制组说明：这两个包/版本**不是本项目的依赖**，仅用于验证 OSV 端点会返回并正确关联公告。`gson:2.8.8` 命中、`gson:2.8.9`（本项目版本）未命中，说明查询是版本敏感的，不是“整包一律报/一律不报”。2026-12-05 的重跑结果相同（`gson:2.8.8` 返回 `GHSA-4jrv-ppp4-jm57`，`log4j-core:2.14.1` 返回其余 8 条）。

### 4.3 命中与适用性

- 本项目 115 个坐标（2026-12-05 补入批）：**0 命中**；2026-12-03 的 109 个坐标同为 0 命中。因此没有需要做版本区间适用性判断的公告。
- 正控制组的 9 条公告只适用于控制组版本，不适用于本项目坐标，不能计入项目风险。
- 0 命中**不等于**“无漏洞”。两次查询都没有发现“已确认适用于本项目的 CVE/GHSA”，仅表示“OSV 索引中没有匹配记录”。

### 4.4 明确 notCovered

以下项目**未覆盖**，不得据本文件推断为安全：

1. **图节点的完整性**：2026-12-03 只拿到报告尾部；2026-12-05 已改用完整报告（115 个坐标），这一项对 release runtime 不再成立。但完整报告只列解析后的模块，不显示每个节点是否带文件进入 APK；`NOTICE` §3.4 的 dex 核对只覆盖少数组件，其余坐标“实际进入 APK”依赖 Gradle 的打包行为，没有逐个验证。
2. **非 release runtime 配置**：`debugImplementation`（`ui-tooling`、`ui-test-manifest`）、`testImplementation`（JUnit、MockWebServer、logging-interceptor、coroutines-test、room-testing、sqlite-jdbc）、`androidTestImplementation`（androidx.test.*、ui-test-junit4、room-testing）、`ksp`（`room-compiler`）与 AGP/Kotlin/KSP 插件均未查询。
3. **OSV 之外的公告源**：未查 NVD/CVE、Android Security Bulletin、Google/Microsoft 厂商公告、未进入 OSV 的 GitHub Security Advisory；未做 CPE 匹配。
4. **构建产物级核验**：未做 jar/dex 逐类溯源、未做 SBOM 生成、未做依赖混淆/typosquatting 检查；本轮未重新构建，未验证 APK 与当前源码的逐字节一致性。
5. **运行时与设备**：无真机/模拟器，未验证任何运行时漏洞利用路径。
6. **许可证与 NOTICE 完整性**：属于 P02 范围，本文件不重复判断。

## 5. 非漏洞类观察

1. `androidx.security:security-crypto:1.1.0-alpha06` 是 release runtime 中的 **alpha** 版本（`app/build.gradle.kts:186`）。OSV 无命中，但预发布版本不适合作为长期稳定基线；是否接受、升级或替换需维护者决定。
2. `com.google.code.gson:gson:2.8.9` 与 `com.google.crypto.tink:tink-android:1.8.0` 是较旧的传递依赖（分别由 Tink 与 security-crypto 链路引入）。两次巡检的 OSV 查询均无命中；它们只是维护风险，不是已确认漏洞。
3. `org.jetbrains.kotlin:kotlin-stdlib-jdk7/jdk8:1.9.10` 是过渡坐标，实际类由 `kotlin-stdlib:2.1.0` 提供；保留是因为 Gradle 报告仍解析出它们。
4. 2026-12-03 的报告尾部把 `kotlinx-coroutines-core` 标为 `(*)` 折叠，未展示 `-jvm` 变体，当时手工补入 `kotlinx-coroutines-core-jvm:1.9.0`；2026-12-05 的完整报告已直接出现该坐标，不再需要补入。

## 6. 依赖变化时：P02 NOTICE 必须同步更新

以下任一情况发生时，`NOTICE` 不能沿用当前版本：

- `app/build.gradle.kts` 增删依赖，或 BOM/直接版本变化导致解析版本变化；
- 新增传递依赖（尤其是新的 `-android` / `-jvm` 变体或 shaded/relocated 代码）；
- 升级 `security-crypto`、Tink、Gson、OkHttp 等运行时组件；
- 重新构建后 APK 的 `META-INF/*.version` 标记或 dex 内容变化。

更新动作（由 P02 执行；2026-12-05 的 `NOTICE` 修订已按下列第 1、2 步做过一次）：

1. 用**完整**的 `releaseRuntimeClasspath` 报告重列坐标（命令由工作流经 `bash docker-build.sh` 执行，不由本角色执行；`NOTICE` §9 要求去重后的坐标与 `NOTICE` §3.1、§3.2 的行一一对应）。
2. 对新增/变更坐标重抓 Google Maven / Maven Central 的 POM `<licenses>`，更新 `NOTICE` §2/§3 与 `third_party/licenses/`。
3. 对变更后的坐标重跑本文件的 OSV `querybatch`，并保留查询日期与请求数量。
4. 重新核对 APK 的 `META-INF/*.version` 与 dex，确认 NOTICE 的“实际打包”结论仍成立。

**自动核对（2026-12-06，H-22）**：`scripts/license-check.sh` 会重新生成 `releaseRuntimeClasspath` 报告，并把去重后的坐标集合与 `NOTICE` §3.1、§3.2 逐项比对（`->` 取箭头后的版本，忽略 `(c)` 约束行，与 `NOTICE` §1 的口径一致）；它同时从 release APK 解出 `okhttp3/internal/publicsuffix/NOTICE`，与 `third_party/licenses/okhttp-publicsuffix-NOTICE.txt` 逐字节比较。`release.yml` 在构建后以 `--runner gradle` 调用；本地用 `bash scripts/license-check.sh`（默认经 `bash docker-build.sh` 生成报告）。任一不一致即失败。2026-12-06 的本地 Docker 运行结果：115 个坐标与 `NOTICE` §3.1、§3.2 完全一致，PSL NOTICE 的 SHA-256 两侧相同。该脚本自身的用例在 `scripts/tests/license-check-test.sh`，不依赖 Gradle 或 Docker。

**NOTICE 证据漂移的处理（2026-12-05）**：2026-12-03 发现的漂移——当时的 `NOTICE:41-45` 引用 release APK 为 13,264,533 B、SHA-256 `f1695901…`、构建时间 2026-12-03 02:44，而磁盘上的 `app/build/outputs/apk/release/app-release-unsigned.apk` 为 13,282,185 B、SHA-256 `fc21f0e3…`、mtime 2026-12-03 04:36——已在 `NOTICE` 的 2026-12-05 修订中处理：`NOTICE` 不再记录单个 APK 的大小与哈希，§3.4 改为对磁盘上既有 1.0.1 构建（versionCode 2）的只读核对，并注明它不是从当前源码重新构建的产物。那两个旧 APK 都已被后续构建覆盖。依赖声明自 2026-12-03 起没有变化：完整报告的 115 个坐标包含 2026-12-03 清单的全部 109 个（坐标与版本一致），另加 §1.3 的 6 个。

## 7. 待维护者确认

1. 2026-12-05 的完整 `releaseRuntimeClasspath` 报告由本轮工作流取得，并用于更新本文件与 `NOTICE`；但没有规定由哪个步骤长期留存。2026-12-06 起 `release.yml` 的 `scripts/license-check.sh` 会在每次 release 构建中重新生成报告并写入 `dist/license-check/`（CI 中报告留在运行工作区，步骤日志只有摘要，不作为 artifact），长期存档方式仍未定。下次依赖变更时仍需要重新取得完整报告并人工更新 `NOTICE`（脚本只报告差异）；否则本清单只能退回“可见集合”。
2. 是否接受 `androidx.security:security-crypto:1.1.0-alpha06` 作为首发依赖，还是升级/替换。
3. 是否接受“OSV-only”漏洞巡检；若要覆盖 AndroidX/Android Security Bulletin，需要额外的数据源或商业 SCA。
4. 本轮临时默认（需维护者最终确认）：LICENSE 暂按 Apache-2.0；保留现有应用名与 `applicationId=io.github.lionelsy.zoteroreader`；首发按 GitHub Releases 草稿准备、不推送不发布；隐私政策暂不部署公网 URL、应用内展示本地文本；OneDrive 继续使用用户自填 Azure Client ID；release 签名本轮只用临时演练证书，正式 keystore 由维护者提供；不提交 F-Droid/Play，不创建远端 tag。
