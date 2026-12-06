# APK 打包检查：权限、ABI、16 KB 对齐与包内容（1.0.0-rc1 演练包；历史记录）

> **包名说明（2026-12-04）**：本文中的包名与包路径已按改名后的 `io.github.lionelsy.zoteroreader` 机械替换；本文记录的构建与检查是在改名前完成的。
> **状态**：打包级静态检查完成。权限、ABI、16 KB zip/ELF 对齐、`debuggable`、APK 大小、包内文件均有结论；**没有真机/模拟器运行**；产物为**临时演练证书签名**，**不可分发**。
> **现状（2026-12-05）**：本文是 2026-12-03 的历史记录，对应的候选（`1.0.0` / versionCode 1）已被取代，所检查的 APK 与演练证书都已不在仓库或 `dist/` 里，§2 的哈希清单已删除。正文里的字节数、偏移、`aapt` 输出、源码行号与权限集合都是当时的值，无法复核；现状（`1.0.1` / versionCode 2、清单权限、版本来源）以仓库文件和 `docs/releasing.md` §1.1 为准。检查方法可以复用，但发布前要对当时候选重新做一遍。
> **角色**：P07 兼容打包员。
> **日期**：2026-12-03。
> **证据边界**：本记录只读工作流脚本给出的 `keytool` / Gradle / `zipalign` / `apksigner` / `aapt` / `apkanalyzer` 输出（退出码与摘录），并对本机 `dist/*.apk` 做只读复核（`shasum`、`stat`、`unzip`、Python 解析二进制 manifest / ELF / zip local header）。**没有**运行 Docker、Gradle、`aapt`、`zipalign`、`apkanalyzer`、`apksigner`：宿主 `java -version` 退出码 1（`Unable to locate a Java Runtime`），`command -v aapt/apkanalyzer/zipalign/apksigner` 均无输出，`ANDROID_HOME` / `ANDROID_SDK_ROOT` 为空。**没有**真机/模拟器。
> **结论口径**：`zipalign -c -P 16 exit=0` 加上本机对 ELF `PT_LOAD` 与 zip 数据偏移的复核，只构成**打包层面的 16 KB 对齐证据**；**不等于** 16 KB 页面设备上的安装/运行通过。

---

## 1. 结论摘要

| 检查项 | 结果 | 依据 |
|---|---|---|
| 包名 / 版本 | `io.github.lionelsy.zoteroreader`（机械替换后的值）/ `versionCode=1` / `versionName=1.0.0`（已作废） | 脚本 `aapt dump badging` exit=0（当时）；现状版本见 `version.properties:4-5` |
| 权限集合 | `INTERNET`、`ACCESS_NETWORK_STATE`、自动生成的 signature 级 `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | 脚本 `aapt dump badging` / `aapt dump permissions` exit=0；二进制 manifest 解析一致 |
| `INTERNET` 必要性 | **必要**：Zotero API 与 OneDrive Graph 同步均走 OkHttp/Retrofit | `ZoteroApi.kt:101-140`、`OneDriveGraphClient.kt` |
| `ACCESS_NETWORK_STATE` 必要性 | **未在应用源码发现调用**；疑似可移除，需回归确认 | `app/src/main/AndroidManifest.xml`；`grep -rn 'ConnectivityManager\|NetworkCapabilities\|NetworkRequest\|CONNECTIVITY_SERVICE' app/src/main` 无命中（exit=1） |
| ABI | `arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64`；每个 ABI 仅 1 个 `libandroidx.graphics.path.so` | 脚本 `aapt` 的 `native-code`；本机 `unzip -l` |
| 16 KB zip 对齐 | **通过**（打包层面） | 脚本 `zipalign -c -P 16` exit=0；本机复核 4 个 `.so` 的 zip 数据偏移均为 16384 的整数倍 |
| 16 KB ELF 对齐 | **通过**（打包层面） | 本机解析 4 个 `.so`：所有 `PT_LOAD.p_align=0x4000`（16 KB） |
| 16 KB 真机/模拟器 | **未测试** | 无设备；本轮没有任何安装/运行证据 |
| `debuggable` | **`false`** | 二进制 manifest 的 `<application>` 无 `android:debuggable`（默认 false）；打包后 manifest 同样无该属性 |
| APK 大小 | 演练签名包约 12.7 MiB（当时的值；具体字节数已删除，文件已不存在） | 本机 `stat`（当时） |
| 意外文件 | **未发现密钥、mapping、测试 APK、debug-only `ui-tooling` 等不应出现的条目**；存在构建元数据文件（见 §9） | 本机 `unzip -l` 全量清单 + 名称扫描 |
| 可复现构建 | **未通过**：两次构建 `cmp` exit=1，SHA-256 不同 | 脚本给出；本机 `cmp` 复核 |
| 可分发 | **否**：临时演练证书签名 | 脚本 `apksigner verify` exit=0；证书 DN 见 `docs/release/signature-record.md` |

---

## 2. 产物与哈希

工作流脚本给出：`keytool`、`assembleRelease`、`cp`、`zipalign`、`apksigner sign`、`apksigner verify`、`aapt badging`、`aapt permissions`、`zipalign -c -P 16`、`apkanalyzer` 均 exit=0；复现构建第二次 `assembleRelease` exit=0，但 `cmp` exit=1。

本机只读复核当时用 `shasum -a 256` 与 `stat -f '%z'` 逐项核对了 `dist/` 下的未签名包、对齐包、两次复现构建包、演练签名包及其 `.idsig`，以及 Gradle 输出目录里的未签名包，与脚本给出的值一致。这些文件现已不存在（2026-12-05 `ls dist/` 里没有任何 APK），原表的大小与 SHA-256 无法复核，已删除。当时记录的关系：对齐包与签名输入同哈希；第一次复现构建与签名输入同哈希，第二次不同；演练签名包比未签名包多出签名块与 `META-INF` 签名文件。

---

## 3. 包元数据（`aapt`）

脚本 `aapt dump badging` exit=0，关键行：

```text
package: name='io.github.lionelsy.zoteroreader' versionCode='1' versionName='1.0.0' platformBuildVersionName='15' platformBuildVersionCode='35' compileSdkVersion='35' compileSdkVersionCodename='15'
sdkVersion:'26'
targetSdkVersion:'35'
uses-permission: name='android.permission.INTERNET'
uses-permission: name='android.permission.ACCESS_NETWORK_STATE'
uses-permission: name='io.github.lionelsy.zoteroreader.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'
application-label:'Zotero Reader'
application: label='Zotero Reader' icon='res/BW.xml'
launchable-activity: name='io.github.lionelsy.zoteroreader.MainActivity'  label='' icon=''
native-code: 'arm64-v8a' 'armeabi-v7a' 'x86' 'x86_64'
supports-screens: 'small' 'normal' 'large' 'xlarge'
supports-any-density: 'true'
densities: '160' '240' '320' '65534'
```

| 字段 | APK 值 | 源码一致性 |
|---|---|---|
| `package` | `io.github.lionelsy.zoteroreader`（机械替换后的值） | 当时与 `applicationId` 一致；现状 `app/build.gradle.kts:77` |
| `versionCode` | `1`（已作废） | 现状 `version.properties:4` |
| `versionName` | `1.0.0`（已作废） | 现状 `version.properties:5` |
| `compileSdkVersion` | `35`（Codename `15`） | 现状 `app/build.gradle.kts:74` |
| `sdkVersion`（minSdk） | `26` | 现状 `app/build.gradle.kts:78` |
| `targetSdkVersion` | `35` | 现状 `app/build.gradle.kts:79` |
| `application-label` | `Zotero Reader` | `app/src/main/res/values/strings.xml` |
| `launchable-activity` | `io.github.lionelsy.zoteroreader.MainActivity` | `app/src/main/AndroidManifest.xml` 的 `MainActivity` |
| `native-code` | 4 个 ABI | 本机 `unzip -l` 一致（见 §5） |
| `locales` | 80+，每个 `application-label-*` 均为 `Zotero Reader` | 应用名只有默认值，所有 locale 回退为 `Zotero Reader` |
| `densities` | `160`、`240`、`320`、`65534` | 自适应图标/资源打包结果 |

> 说明：`platformBuildVersionName='15'` 表示编译平台为 Android 15（API 35），与 `compileSdk=35` 一致。

---

## 4. 权限检查

> **现状（2026-12-05）**：本节的权限集合是 2026-12-03 的值。此后清单声明了前台服务与通知相关权限，并删去了 `ACCESS_NETWORK_STATE`；现状以 `app/src/main/AndroidManifest.xml` 的 `<uses-permission>` 为准（`grep -n uses-permission app/src/main/AndroidManifest.xml`）。

### 4.1 实际权限集合

脚本 `aapt dump permissions` exit=0：

```text
package: io.github.lionelsy.zoteroreader
uses-permission: name='android.permission.INTERNET'
uses-permission: name='android.permission.ACCESS_NETWORK_STATE'
permission: io.github.lionelsy.zoteroreader.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
uses-permission: name='io.github.lionelsy.zoteroreader.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'
```

本机解析 APK 内二进制 `AndroidManifest.xml` 得到的 `uses-permission` 与上面完全一致（3 条），没有截断或多余项。

| 权限 | 来源 | 判定 |
|---|---|---|
| `android.permission.INTERNET` | `app/src/main/AndroidManifest.xml` | **必要**。Zotero API 与 OneDrive Graph 均通过 OkHttp/Retrofit 发起 HTTPS 请求：`ZoteroApi.kt:101-140`、`OneDriveGraphClient.kt`。普通权限，无运行时弹窗。 |
| `android.permission.ACCESS_NETWORK_STATE` | `app/src/main/AndroidManifest.xml` | **应用源码未发现调用**。`grep -rn 'ConnectivityManager\|NetworkCapabilities\|NetworkRequest\|registerNetworkCallback\|activeNetwork' app/src/main --include='*.kt' --include='*.java' --include='*.xml'` 只命中 manifest 第 6 行。疑似可移除；见 §4.2 的限制。 |
| `io.github.lionelsy.zoteroreader.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | `androidx.core:core:1.15.0` 自动合并；`protectionLevel=signature` | **非用户可见权限**。用于保护动态注册的非导出广播接收器；不是运行时权限，也不增加用户授权面。合并来源见 `manifest-merger-blame-release-report.txt:48-56`。 |

### 4.2 权限必要性分析

- `INTERNET`：应用的核心功能是从 Zotero Web API 拉取文库/笔记、从 OneDrive Graph 下载附件，并完成 OAuth 换取 token；没有它应用无法同步。保留。
- `ACCESS_NETWORK_STATE`：应用源码中没有 `ConnectivityManager`、`NetworkCapabilities`、`NetworkRequest` 或 `CONNECTIVITY_SERVICE` 的直接引用。合并报告的 blame 也把它归属到 `app/src/main/AndroidManifest.xml`，不是某个依赖库自动带入。
  - **限制**：APK 的 dex 中存在 `androidx.core.net.ConnectivityManagerCompat`、`android.net.ConnectivityManager` 等字符串（`classes2.dex`），`classes3.dex` 也有 `getNetworkRequest` 字符串。由于 release 关闭了 R8（`app/build.gradle.kts:99`），整个 AndroidX 类都可能被打包，**类存在不等于被调用**；本记录无法仅凭 APK 证明某个依赖库在运行时不会间接使用该权限。
  - **结论**：这是“疑似多余、需回归确认”的低风险项，不是发布阻断。若移除，应在真机/模拟器跑完整同步、OAuth、附件下载回归；若保留，建议在 manifest 加注释说明用途。
- `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`：AndroidX Core 的标准机制，`signature` 级，只有同签名应用可持有；不应视为“额外敏感权限”。
- **未发现**存储、相机、麦克风、通讯录、位置、电话、短信、`QUERY_ALL_PACKAGES` 等权限。`<queries>`（manifest 第 8-20 行）是 Android 11 包可见性声明，不是权限，也不产生用户授权弹窗。
- 三项权限均为 normal/signature 级，**没有 dangerous 权限**，因此安装/首次同步不会出现运行时权限对话框。`PRIVACY.md` 当时写的“只声明 INTERNET 和 ACCESS_NETWORK_STATE”与当时的用户可见权限一致；自动生成的 signature 权限不在用户可见范围。

---

## 5. ABI 检查

脚本 `aapt` 的 `native-code: 'arm64-v8a' 'armeabi-v7a' 'x86' 'x86_64'`；本机 `unzip -l` 只发现 4 个 `.so`，每个 ABI 一个：

| ABI | 文件 | 未压缩大小（B） |
|---|---|---:|
| `arm64-v8a` | `lib/arm64-v8a/libandroidx.graphics.path.so` | 10,096 |
| `armeabi-v7a` | `lib/armeabi-v7a/libandroidx.graphics.path.so` | 7,252 |
| `x86` | `lib/x86/libandroidx.graphics.path.so` | 9,284 |
| `x86_64` | `lib/x86_64/libandroidx.graphics.path.so` | 10,760 |

- `app/build.gradle.kts` 没有 `ndk.abiFilters`、`splits.abi` 或 `bundle` 配置（`grep -n 'abiFilters\|splits' app/build.gradle.kts` 无匹配；写本文时连 `signingConfig` 也无匹配，现在有了可选的 `signingConfigs.release`），因此 Gradle 打出的是**四 ABI 合一的全量 APK**。
- 64 位覆盖：`arm64-v8a` 与 `x86_64` 均在包内，满足 64 位设备安装需求；32 位 `armeabi-v7a`、`x86` 也保留。
- 体积影响：4 个 `.so` 合计仅 37,392 B（未压缩，且 zip 中为 stored），**不是** APK 13.36 MB 的主要来源。按 ABI split 最多只能省下约 37 KB，收益很小；全量 APK 对 GitHub Releases 直接下载更友好。
- 风险提示：当前只有一个 AndroidX 图形库 `.so`；如果后续引入新的 native 依赖，四 ABI 全量打包会成倍增加体积，届时需要重新评估 `abiFilters` / App Bundle / 按 ABI 分包。

---

## 6. 16 KB 对齐检查

### 6.1 脚本结果

- `zipalign`（签名前）exit=0。
- `zipalign -c -P 16`（签名后）exit=0。脚本输出开头为：

```text
Verifying alignment of /workspace/dist/app-release-rehearsal.apk (4)...
```

> 证据限制：给出的 `zipalign` 输出是 **tail 摘录**，末尾停在 `res/lR`，不是完整条目列表；`exit=0` 是完整命令的结果。输出中的 `(4)` 是 zipalign 的普通对齐参数；`-P 16` 额外要求未压缩 `.so` 按 16 KB 页对齐。

### 6.2 本机复核：zip 数据偏移

用 Python 读取每个 `.so` 的 **local file header**（`header_offset + 30 + name_len + extra_len`），避免把 central directory 的 extra 长度误当成 local header 的填充长度：

| `.so` | zip 数据偏移（B） | `% 16384` | 压缩方式 |
|---|---:|---:|---|
| `lib/arm64-v8a/libandroidx.graphics.path.so` | 12,713,984 | 0 | stored（method 0） |
| `lib/armeabi-v7a/libandroidx.graphics.path.so` | 12,730,368 | 0 | stored |
| `lib/x86/libandroidx.graphics.path.so` | 12,746,752 | 0 | stored |
| `lib/x86_64/libandroidx.graphics.path.so` | 12,763,136 | 0 | stored |

四个偏移与脚本 `zipalign` 输出中的数字逐一相同，且均为 16,384 的整数倍；`.so` 未压缩存储。打包后的 manifest 还显式带有 `android:extractNativeLibs="false"`（`app/build/intermediates/packaged_manifests/release/processReleaseManifestForPackage/AndroidManifest.xml`），与“未压缩 + 16 KB 对齐”的打包方式一致。

### 6.3 本机复核：ELF `PT_LOAD` 对齐

从最终包解出 4 个 `.so`，解析 ELF program headers：

| ABI | ELF 类型 | `PT_LOAD` 数量 | 最小 `p_align` | 16 KB |
|---|---|---:|---:|---|
| `arm64-v8a` | ELF64 aarch64 | 3 | `0x4000` | 是 |
| `armeabi-v7a` | ELF32 ARM | 3 | `0x4000` | 是 |
| `x86` | ELF32 i386 | 3 | `0x4000` | 是 |
| `x86_64` | ELF64 x86-64 | 3 | `0x4000` | 是 |

`0x4000` = 16,384 B。四个库的所有 `PT_LOAD` 段均达到 16 KB 对齐，没有 4 KB 对齐的遗留库。

### 6.4 边界

- 以上是 **zip 对齐 + ELF 段对齐 + `extractNativeLibs=false`** 的静态证据，覆盖“16 KB 页面设备能否映射这个 APK 的 native 库”的打包前提。
- **没有**在 Android 15/16 的 16 KB 页面设备或模拟器上安装、启动、跑同步/PDF 阅读；**没有** `adb install` 结果；**没有** 16 KB 页面设备的运行时日志。
- 因此本记录只能声明“**16 KB 打包对齐检查通过**”，**不能**声明“已支持 16 KB 页面设备”或“16 KB 真机运行通过”。商店合规（Play/F-Droid）本轮也未验证、未提交。

---

## 7. `debuggable` 检查

- 脚本给出 `apkanalyzer` exit=0，但本轮证据摘录**没有包含它的 stdout**（摘录从 `aapt badging` 的 `package:` 行开始）。因此不把“脚本输出 `false`”当作已见证据。
- 本机解析 APK 内二进制 `AndroidManifest.xml`：`<application>` 属性中**不存在** `android:debuggable`。Android 的默认值为 `false`；debug 构建才会由 AGP 注入 `true`。
- 打包后的 manifest（`app/build/intermediates/packaged_manifests/release/processReleaseManifestForPackage/AndroidManifest.xml`）也没有 `android:debuggable`；`grep -n debuggable` 无匹配。
- `app/build.gradle.kts` 的 `release` 构建类型没有开启 `debuggable`（现状 `app/build.gradle.kts:97-107`）；根目录没有 `keystore.properties` 时 `:app:assembleRelease` 产出的是 `app-release-unsigned.apk`。

**结论**：`debuggable=false`。这是本机对最终 APK 的确定性解析结果，不是仅凭脚本退出码推断。

其他相关 manifest 标志（均为正面/中性；取值是 2026-12-03 的，现状以 `app/src/main/AndroidManifest.xml` 为准）：

| 属性 | 值 | 位置 |
|---|---|---|
| `android:allowBackup` | `false` | `app/src/main/AndroidManifest.xml` |
| `android:fullBackupContent` | `false` | `app/src/main/AndroidManifest.xml` |
| `android:dataExtractionRules` | `@xml/data_extraction_rules` | `app/src/main/AndroidManifest.xml` |
| `android:usesCleartextTraffic` | `false` | `app/src/main/AndroidManifest.xml` |
| `networkSecurityConfig` | 仅系统 CA、禁止 cleartext | `app/src/main/res/xml/network_security_config.xml:4-7` |
| `android:largeHeap` | `true` | `app/src/main/AndroidManifest.xml` |

> `largeHeap=true` 不是权限，也不影响 `debuggable`/16 KB；本轮未评估其必要性（PDF/Compose 大图场景可能有意保留）。如需最小化内存足迹，由维护者确认。

---

## 8. APK 大小

> 本节数值是 2026-12-03 对当时产物的一次性测量，产物已不存在，无法复核；不要在发布决策中引用，发布前用当时候选重新测量。

### 8.1 总量

| 项 | 值 |
|---|---:|
| 最终演练签名包 | 13,355,778 B（约 12.74 MiB） |
| 未签名包 | 13,338,813 B |
| 签名增量 | 16,965 B |
| 包内条目数 | 138 |
| 解压后总大小 | 48,069,644 B |

### 8.2 压缩后构成

本机用 Python `zipfile` 按条目压缩后大小汇总：

| 类别 | 未压缩（B） | 压缩后（B） | 占比（压缩后） | 条目数 |
|---|---:|---:|---:|---:|
| `classes*.dex` | 47,389,468 | 12,700,029 | 95.5% | 3 |
| `resources.arsc` | 463,764 | 463,764 | 3.5% | 1 |
| `lib/*.so` | 37,392 | 37,392 | 0.3% | 4 |
| `assets/` | 32,900 | 18,083 | 0.1% | 3 |
| `res/` | 32,255 | 16,508 | 0.1% | 48 |
| `META-INF/` | 30,903 | 12,429 | 0.1% | 67 |
| `AndroidManifest.xml` | 9,404 | 2,624 | <0.1% | 1 |
| kotlin/okhttp/other | 73,558 | 52,715 | 0.4% | 11 |
| **条目合计** | **48,069,644** | **13,303,544** | 100% | **138** |

> APK 文件 13,355,778 B 与条目压缩合计 13,303,544 B 的差额 52,234 B 是 zip central directory、APK Signing Block 与尾部记录。

### 8.3 主要驱动

- 三个 dex 的未压缩大小：`classes.dex` 32,356,356 B（17,634 个 class_def）、`classes2.dex` 8,917,240 B（6,887 个）、`classes3.dex` 6,115,872 B（3,917 个）。
- 仅在应用源码中有 **104 处** `androidx.compose.material.icons` import/引用（`grep -rn 'androidx.compose.material.icons' app/src/main --include='*.kt' | wc -l` = 104），但依赖是 `material-icons-extended`（`app/build.gradle.kts:167`），dex 字符串中可数出约 **11,385** 个唯一图标类描述符。
- release 构建 `isMinifyEnabled = false`（`app/build.gradle.kts:99`），且没有 `isShrinkResources`；因此未使用的图标类和 AndroidX 类全部保留。这是 dex 体积的主要来源，也解释了 `classes.dex` 的 32 MB。
- 4 个 ABI 的 `.so` 合计只有 37 KB，**不是**体积问题。

**评价**：13.36 MB 对 GitHub Releases 直接下载不算大，且本轮不提交商店、没有商店包体门槛压力；这不是发布阻断。如果维护者希望缩小包体，优先评估启用 R8/资源压缩，或把 `material-icons-extended` 换成按需图标；`docs/toolchain-next.md:175` 已把 R8 列为延期事项，本轮不擅自改变。

---

## 9. 包内文件与“意外文件”检查

### 9.1 顶层构成

`unzip -l` 显示 138 个条目：

| 顶层/类别 | 条目数 | 说明 |
|---|---:|---|
| `classes.dex` / `classes2.dex` / `classes3.dex` | 3 | multidex；`minSdk=26` 原生支持 |
| `resources.arsc` | 1 | 资源表 |
| `AndroidManifest.xml` | 1 | 二进制 manifest |
| `res/` | 48 | 资源（AGP 资源名优化后为短名，如 `res/BW.xml`） |
| `lib/` | 4 | 4 个 ABI 的 `libandroidx.graphics.path.so` |
| `assets/` | 3 | baseline profile ×2 + `privacy_policy.txt` |
| `META-INF/` | 67 | 版本标记、签名文件、服务描述、构建元数据 |
| `kotlin/` | 7 | Kotlin builtins |
| `okhttp3/` | 2 | OkHttp NOTICE + publicsuffixes |
| 其他 | 2 | `DebugProbesKt.bin`、`kotlin-tooling-metadata.json` |

### 9.2 值得记录的条目

| 条目 | 大小（B） | 判定 |
|---|---:|---|
| `assets/privacy_policy.txt` | 24,712 | **预期**：应用内展示本地隐私政策，不依赖公网 URL（与临时默认一致） |
| `assets/dexopt/baseline.prof` / `.profm` | 7,843 / 345 | **预期**：baseline profile，性能优化资源 |
| `kotlin-tooling-metadata.json` | 626 | **构建元数据**：只含 Gradle 8.11.1、Kotlin 2.1.0、JVM 17 等版本信息，无绝对路径/密钥 |
| `META-INF/version-control-info.textproto` | 120 | **构建元数据**：记录 `revision: "8e01be1c9e411bb67f7d32b30222563cebb06a54"`，`local_root_path: "$PROJECT_DIR"` 为占位符；不泄露本机路径 |
| `META-INF/com/android/build/gradle/app-metadata.properties` | 56 | AGP 8.7.3 元数据 |
| `META-INF/RELEASE.SF` / `RELEASE.RSA` / `MANIFEST.MF` | 14,468 / 1,383 / 14,341 | 演练签名的 v1 签名文件；`apksigner verify` 仍把 v1 计为 false（`docs/release/signature-record.md §4.1`），实际安装走 v2/v3（`minSdk=26`） |
| `DebugProbesKt.bin` | 1,728 | kotlinx-coroutines 自带的调试探针资源；**不是** debug 构建标志，也不代表 `debuggable=true` |
| 60 个 `META-INF/*.version` | — | AndroidX/Compose/Kotlin 库版本标记，正常 |
| `META-INF/services/kotlinx.coroutines.*` | — | ServiceLoader 描述，正常 |

### 9.3 未发现的条目

- 没有 `.jks`、`.keystore`、`.pem`、`.key`、`.env`、`secret`、`mapping.txt`、ProGuard 映射、`androidTest`/`test` APK，也没有以 JUnit/Espresso/Robolectric/MockWebServer 命名的条目。
- 构建配置中 `ui-tooling` 与 `ui-test-manifest` 是 `debugImplementation`（`app/build.gradle.kts:169-170`）；release APK 中没有它们的 `.version` 条目，只有 `META-INF/androidx.compose.ui_ui-tooling-preview.version`（`ui-tooling-preview` 是 `implementation` 依赖，正常）。
- 名称扫描 `grep -Ei 'secret|keystore|\.jks|\.pem|\.key|\.env|proguard|mapping|test|androidTest'` 无命中。

**结论**：没有发现高风险意外文件。`kotlin-tooling-metadata.json`、`version-control-info.textproto`、`DebugProbesKt.bin` 属于构建/库元数据，可保留；如果发布策略要求最小化构建指纹，可后续评估移除 VCS 元数据，但本轮不视为问题。

> 附带价值：`version-control-info.textproto` 把构建源码固定为 `8e01be1c9e411bb67f7d32b30222563cebb06a54`，与本机 `git rev-parse HEAD` 完全一致。这补上了 `docs/release/signature-record.md §2.1` 中“构建时 HEAD 未记录”的空缺（至少说明 APK 自报的 revision 是当前 HEAD）。

---

## 10. 可复现构建（与打包结论的关系）

- 脚本：两次 `assembleRelease` 均 exit=0；`cmp` exit=1（两个具体哈希已删除）。
- 本机复核：`cmp dist/unsigned-pass1.apk dist/unsigned-pass2.apk` exit=1，首个差异在字节 341（1-based），`cmp -l | wc -l` = 12,632,045 个差异字节。
- 两个未签名包大小相同（13,338,813 B）但内容不同；最终演练包是在 pass1 链路上签名的（未签名包经签名得到，具体哈希已删除）。
- 结论：**不是字节级可复现构建**。发布校验不能只靠“重新构建 + 比对 SHA-256”；需要依赖签名证书指纹、对外公布的 SHA-256 和下载后复核。根因与 dex 语义等价性未分析（`docs/release/signature-record.md §7` 已记录同样结论）。

---

## 11. 未覆盖 / 不得声称

- **没有**在真机/模拟器上 `adb install`、启动、覆盖升级、卸载重装、数据保留、OAuth 真实登录；无设备。
- **没有** 16 KB 页面设备/模拟器运行证据；`zipalign -c -P 16` 与 ELF `p_align` 只证明打包对齐。
- **没有**运行 `aapt`、`zipalign`、`apkanalyzer`、`apksigner` 的本机复跑；宿主无 Android SDK，`java`/`keytool` 不可用。所有工具结论来自工作流退出码与摘录，`debuggable` 额外用本机二进制 manifest 解析确认。
- **没有**验证正式证书、正式签名包、Play/F-Droid 合规、商店扫描结果；本轮不提交 Play/F-Droid。
- **没有**验证 v1/v3.1/v4/SourceStamp 签名路径；`minSdk=26` 下 v2/v3 是实际安装路径。
- **没有**分析两次构建差异的根因，不声称两次构建代码等价。
- 本轮**未** push、**未**创建远端 tag、**未**创建/发布 GitHub Release。

---

## 12. 人工项（needsHuman）

| 编号 | 事项 | 本轮处置/建议 |
|---|---|---|
| H-1 | **正式 release keystore**：文件、alias、口令、有效期、保管人、离线备份；演练证书（DN 含 `Rehearsal`）不得用于分发 | 由维护者提供；本轮只有演练证书 |
| H-2 | **正式签名后复检**：重跑 `apksigner verify --verbose --print-certs`、`aapt dump badging`、`aapt dump permissions`、`apkanalyzer manifest debuggable`、`zipalign -c -P 16`，并把正式证书 DN/指纹写入正式记录 | 未做；本记录不能替代 |
| H-3 | **16 KB 真机/模拟器**：在 16 KB 页面设备上安装、启动、同步、打开 PDF/附件；确认 native 库加载 | 无设备，标记未覆盖 |
| H-4 | **`ACCESS_NETWORK_STATE` 去留**：应用源码未引用；需决定移除并回归，或保留并注释说明依赖库用途 | 已处理（2026-12-05）：该权限已从清单删除，现只声明 4 个平台权限（`app/src/main/AndroidManifest.xml:5-8`）；回归要靠统一门禁与真机验证，本文没有运行 |
| H-5 | **体积策略**：是否启用 R8/资源压缩、是否把 `material-icons-extended` 换成按需图标；当前 13.36 MB，dex 压缩后 12.7 MB | 未改构建配置；R8 已列为延期事项 |
| H-6 | **应用名/applicationId**：保留 `Zotero Reader` / `io.github.lionelsy.zoteroreader`（临时默认） | 发布前确认 |
| H-7 | **首发渠道**：仅准备 GitHub Releases 草稿；不推送、不发布、不创建远端 tag、不提交 F-Droid/Play（临时默认） | 未执行任何发布动作 |
| H-8 | **合规临时默认**：隐私政策公网 URL 未部署，应用内展示本地文本；OneDrive 继续用户自填 Azure Client ID，公共 Client ID 延期；LICENSE 暂定 Apache-2.0 | 发布前确认 |
| H-9 | **版本/候选名**：`versionName=1.0.0` 与候选名 `1.0.0-rc1` 不一致；tag 命名由维护者决定（`docs/release/candidate-freeze.md` 的命名注意，详见该文件 §8 的 H-3） | 未改版本字段 |

---

## 13. 本机只读复核命令

以下命令均在本机实际执行（只读；不改仓库文件）：

```bash
cd /path/to/ZoteroOneDriveAndroid

git rev-parse HEAD
# 当时为 8e01be1（现只在本地分支 archive/pre-public 上）

shasum -a 256 dist/*.apk app/build/outputs/apk/release/app-release-unsigned.apk
stat -f '%z %N' dist/*.apk app/build/outputs/apk/release/app-release-unsigned.apk

cmp dist/unsigned-pass1.apk dist/unsigned-pass2.apk; echo "cmp_exit=$?"
cmp -l dist/unsigned-pass1.apk dist/unsigned-pass2.apk | wc -l

unzip -l dist/app-release-rehearsal.apk
unzip -l dist/app-release-rehearsal.apk | grep -E 'lib/|\.so$'
unzip -p dist/app-release-rehearsal.apk kotlin-tooling-metadata.json
unzip -p dist/app-release-rehearsal.apk META-INF/version-control-info.textproto

java -version; echo "java_exit=$?"
keytool -help; echo "keytool_exit=$?"
command -v aapt apkanalyzer zipalign apksigner
```

二进制 manifest / ELF / zip local header / 体积拆分的复核使用一次性 Python 脚本（放在仓库外的临时目录，未提交仓库），以 `python3 -I` 运行、APK 路径作为参数（下文用 `<临时目录>` 代表它的位置）：

```bash
python3 -I <临时目录>/axml_check.py dist/app-release-rehearsal.apk
find <临时目录>/apk_extract/lib -name '*.so' -print0 | xargs -0 python3 -I <临时目录>/elf_align.py
python3 -I <临时目录>/local_hdr.py dist/app-release-rehearsal.apk
python3 -I <临时目录>/size_breakdown.py dist/app-release-rehearsal.apk
```

关键输出已摘录在 §4、§5、§6、§7、§8、§9。

工作流侧（**本记录未复跑**；脚本未给出完整命令行，子命令按输出形态还原）：

```text
apksigner verify --verbose --print-certs dist/app-release-rehearsal.apk
aapt dump badging dist/app-release-rehearsal.apk
aapt dump permissions dist/app-release-rehearsal.apk
apkanalyzer manifest debuggable dist/app-release-rehearsal.apk
zipalign -c -P 16 dist/app-release-rehearsal.apk
```
