# APK 签名与包元数据记录：1.0.0-rc1（演练签名；历史记录）

> **包名说明（2026-12-04）**：本文中的包名与包路径已按改名后的 `io.github.lionelsy.zoteroreader` 机械替换；本文记录的构建与检查是在改名前完成的，所以下文 `aapt` 输出里的包名不是当时实际打印的值。
> **状态**：演练签名链路已验证（`apksigner verify` 退出码 0，v2/v3 通过）；**这不是正式发布签名**，产物**不可分发**。
> **现状（2026-12-05）**：本文是 2026-12-03 的历史记录，对应的候选（`1.0.0` / versionCode 1）已被取代。它涉及的 `dist/*.apk`、`app/build/outputs/apk/release/app-release-unsigned.apk` 与演练证书都已不在仓库或 `dist/` 里，§2.2 的文件清单（大小与 SHA-256）和 §7.1 的哈希表已删除，正文里的 `aapt` 输出、证书指纹、构建提交（只在本地分支 `archive/pre-public` 上）与 `app/build.gradle.kts` 行号都是当时的值，无法复核。现状（`1.0.1` / versionCode 2、未签名、无 tag）见 `docs/releasing.md` §1.1；签名步骤以 `docs/releasing.md` §5.2 为准。
> **角色**：P07 签名见证员。
> **记录日期**：2026-12-03。
> **证据边界**：本记录只读本轮工作流脚本给出的 `keytool` / Gradle / `zipalign` / `apksigner` / `aapt` / `apkanalyzer` 输出与本地产物文件。本记录作者**没有**运行 Docker、Gradle、`apksigner`、`aapt`、`apkanalyzer`，也没有真机/模拟器。宿主机无 Java 运行时与 Android SDK 工具（`java -version` 失败，`command -v apksigner/aapt/apkanalyzer` 无输出），因此签名工具结论均来自工作流输出，未在宿主独立复跑。
> **结论口径**：本文件证明“未签名 release APK → zipalign → 演练证书签名 → `apksigner` 校验 → 包元数据读取”这条机械路径可走通；**不证明**正式证书、可分发、可安装/可升级、16 KB 页面设备兼容或字节级可复现构建。

---

## 1. 结论摘要

| 检查项 | 结果 | 依据 |
|---|---|---|
| 签名校验 | **通过**（`Verifies`） | 脚本 `apksigner verify` exit=0 |
| 签名方案 | v2=true、v3=true；v1/v3.1/v4/SourceStamp=false | `apksigner verify --verbose` 输出，见 §4 |
| 签名者 | 1 个；`CN=ZoteroOD Rehearsal, ...` | `apksigner --print-certs`，见 §4.2 |
| 证书类型 | **临时演练证书**（DN 含 `Rehearsal`），不是正式发布证书 | 同上 |
| 包名 | `io.github.lionelsy.zoteroreader`（机械替换后的值，见文首包名说明） | `aapt dump badging` exit=0；现状 `app/build.gradle.kts:77` |
| 版本 | `versionCode=1`、`versionName=1.0.0`（已作废；现为 2 / 1.0.1，见 `version.properties:4-5`） | `aapt` 输出（当时） |
| `debuggable` | `false` | `apkanalyzer` exit=0 输出 `false`；manifest 未声明 `android:debuggable`，见 §5.2 |
| 16 KB zip 对齐 | **通过** | `zipalign -c -P 16` exit=0 |
| 最终包 SHA-256 | 当时的具体值已删除（文件已不存在，无法复核） | 脚本给出；本记录当时 `shasum -a 256` 复核一致 |
| 可复现构建 | **未通过** | 两次构建 `cmp` exit=1，SHA-256 不同，见 §7 |
| 可分发 | **否** | 演练证书；当时 `app/build.gradle.kts` 没有 `signingConfigs` |

---

## 2. 源码标识与产物

### 2.1 源码标识

| 项 | 值 | 依据 |
|---|---|---|
| 写本文时的 `HEAD`（现只在本地分支 `archive/pre-public` 上） | `8e01be1c9e411bb67f7d32b30222563cebb06a54`（`docs: record 1.0.0-rc1 candidate freeze`） | `git rev-parse HEAD`、`git log --oneline -5` |
| 候选源码提交 | `dca327fbb95300572db9a304f245afc9a4a1b48d`（`feat: release candidate 1.0.0-rc1`） | `git log`；`docs/release/candidate-freeze.md` §1 |
| `HEAD` 与候选的差异 | `8e01be1` 只新增 `docs/release/candidate-freeze.md`（1 个文件，+215 行），`app/` 树不变 | `git show --stat --oneline 8e01be1` |
| 构建时 `HEAD` | **脚本证据未记录**。按产物时间（11:38–11:43）与当前干净工作区推定基于 `8e01be1`/`dca327f` 的 `app/` 树 | 产物 mtime、`git status --porcelain` 为空 |

> 说明（历史）：当时候选名是 `1.0.0-rc1`，而 `versionName` 是 `1.0.0`；这个命名冲突已随候选被取代而消失（见 `docs/release/candidate-freeze.md` §2、§8）。本记录不创建 tag。

### 2.2 产物清单

| 文件 | 大小（B） | SHA-256 | 说明 |
|---|---:|---|---|
| （已删除） | — | — | 原表列出 `dist/` 下的未签名包、对齐包、两次复现构建包、演练签名包与 `.idsig`，以及 Gradle 输出目录里的未签名包。这些文件已不存在，大小与哈希无法复核，2026-12-05 删除 |

> 签名包比未签名输入大约 17 KB（当时测得 16,965 B），增量来自 APK Signing Block 与 `META-INF` 签名文件；`unzip -t` 对最终包返回 0，压缩数据无错误。当时记录的哈希关系：对齐包与签名输入同哈希；第一次复现构建与签名输入同哈希，第二次不同；演练签名包在第一次构建的链路上签名。

---

## 3. 工作流步骤与退出码

以下为脚本报告的工具/动作与退出码。脚本未给出完整命令行；子命令按输出形态还原（例如 `apksigner verify` 输出了证书，故为 `--verbose --print-certs`）。**本记录作者未执行这些命令**。

| # | 工具/动作 | 退出码 | 结果 |
|---|---|---|---|
| 1 | `keytool`（生成/读取演练 keystore） | 0 | 成功；演练 keystore 当时存在于仓库根目录，现已移到仓库外、由维护者保管 |
| 2 | Gradle `:app:assembleRelease` | 0 | 产出未签名 APK |
| 3 | `cp` 未签名包到 `dist/` | 0 | `dist/app-release-unsigned.apk` |
| 4 | `zipalign` | 0 | `dist/app-release-aligned.apk` |
| 5 | `apksigner sign` | 0 | `dist/app-release-rehearsal.apk` + `.idsig` |
| 6 | `apksigner verify --verbose --print-certs` | 0 | `Verifies`，见 §4 |
| 7 | `aapt dump badging` | 0 | 见 §5.1 |
| 8 | `aapt dump permissions` | 0 | 权限集合见 §5.1 |
| 9 | `zipalign -c -P 16` | 0 | 16 KB zip 对齐检查通过 |
| 10 | `apkanalyzer manifest debuggable` | 0 | 输出 `false` |
| 11 | 第二次 `assembleRelease`（复现构建） | 0 | 产出 `unsigned-pass2.apk` |
| 12 | `cmp` 两次构建 | **1** | 文件不同，见 §7.2 |

---

## 4. `apksigner` 校验结果

### 4.1 原文

```text
Verifies
Verified using v1 scheme (JAR signing): false
Verified using v2 scheme (APK Signature Scheme v2): true
Verified using v3 scheme (APK Signature Scheme v3): true
Verified using v3.1 scheme (APK Signature Scheme v3.1): false
Verified using v4 scheme (APK Signature Scheme v4): false
Verified for SourceStamp: false
Number of signers: 1
Signer #1 certificate DN: CN=ZoteroOD Rehearsal, OU=Workflow, O=Local, L=Local, ST=Local, C=CN
Signer #1 certificate SHA-256 digest: 34fc82b275e0af9fe0f0592230321c6e8233267b2d49d25611e467c9c631d5e5
Signer #1 certificate SHA-1 digest: 53f40b8b4ab66c289dfa169e8eb222a40192f60f
Signer #1 certificate MD5 digest: 4d2ab1ecd7cddc292f730ca06efd02be
Signer #1 key algorithm: RSA
Signer #1 key size (bits): 2048
Signer #1 public key SHA-256 digest: cd2db7b76650259b5b6a55eb63b2f3b6ec9544c755e6fb8db13c457765dbd6fd
Signer #1 public key SHA-1 digest: d6d912cb2d1991ad56bdc446c31986263ccd964f
Signer #1 public key MD5 digest: cd1778cb761799e6a546a89aa293b2f3
```

### 4.2 方案与证书解读

| 方案 | 结果 | 说明 |
|---|---|---|
| v1（JAR signing） | `false` | APK 内确实存在 `META-INF/RELEASE.SF`、`META-INF/RELEASE.RSA`、`META-INF/MANIFEST.MF`（`unzip -l` 观察）；`RELEASE.SF` 的 `SHA-256-Digest-Manifest` 与 `MANIFEST.MF` 的 SHA-256 一致，且 `openssl smime -verify` 对 `RELEASE.RSA`/`RELEASE.SF` 返回 `Verification successful`。但 `apksigner` 仍将 v1 计为 `false`；本记录**不把 v1 计为已验证**。`minSdk=26`，v1 不是实际安装必需路径。 |
| v2 | `true` | Android 7.0+（API 24+）的安装路径；本包 `minSdk=26`，v2 已覆盖。 |
| v3 | `true` | Android 9+（API 28+）的密钥轮换/签名方案；本包已包含。 |
| v3.1 | `false` | 未启用/未验证。 |
| v4 | `false` | `.idsig` 旁文件存在（112,157 B），但本次 `apksigner verify` 未将其计为已验证；未单独用 `--v4-signature-file` 复检。 |
| SourceStamp | `false` | 未使用 SourceStamp。 |

证书字段（**仅演练**）：

| 字段 | 值 |
|---|---|
| Signer #1 certificate DN | `CN=ZoteroOD Rehearsal, OU=Workflow, O=Local, L=Local, ST=Local, C=CN` |
| 证书 SHA-256 | `34fc82b275e0af9fe0f0592230321c6e8233267b2d49d25611e467c9c631d5e5` |
| 证书 SHA-1 | `53f40b8b4ab66c289dfa169e8eb222a40192f60f` |
| 证书 MD5 | `4d2ab1ecd7cddc292f730ca06efd02be` |
| 密钥算法 | RSA |
| 密钥长度 | 2048 bit |
| 公钥 SHA-256 | `cd2db7b76650259b5b6a55eb63b2f3b6ec9544c755e6fb8db13c457765dbd6fd` |
| 公钥 SHA-1 | `d6d912cb2d1991ad56bdc446c31986263ccd964f` |
| 公钥 MD5 | `cd1778cb761799e6a546a89aa293b2f3` |

### 4.3 证书用途判定

- DN 含 `Rehearsal`，**是临时演练证书，不是正式发布证书**。
- 不得上传为 GitHub Release 资产、不得分发给用户、不得作为真实用户升级链基线、不得把本节指纹写入“正式指纹”记录（`docs/releasing.md` §5.2）。
- 正式证书由维护者提供；正式签名后必须重新跑同一组检查，并用正式证书的 DN/指纹替换本节。

---

## 5. 包元数据（`aapt` / `apkanalyzer`）

### 5.1 `aapt dump badging` 关键字段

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
uses-library-not-required:'androidx.window.extensions'
uses-library-not-required:'androidx.window.sidecar'
native-code: 'arm64-v8a' 'armeabi-v7a' 'x86' 'x86_64'
```

| 字段 | 值 | 一致性核对 |
|---|---|---|
| `package` | `io.github.lionelsy.zoteroreader`（机械替换后的值） | 写本文时与 `applicationId` 一致；现状见 `app/build.gradle.kts:77` |
| `versionCode` | `1`（已作废） | 与当时的构建脚本一致；现状见 `version.properties:4` |
| `versionName` | `1.0.0`（已作废） | 与当时的构建脚本一致；现状见 `version.properties:5` |
| `compileSdkVersion` | `35`（Codename `15`） | 与当时的构建脚本一致；现状 `app/build.gradle.kts:74` |
| `sdkVersion`（minSdk） | `26` | 与当时的构建脚本一致；现状 `app/build.gradle.kts:78` |
| `targetSdkVersion` | `35` | 与当时的构建脚本一致；现状 `app/build.gradle.kts:79` |
| `application-label` | `Zotero Reader` | 与 `app/src/main/res/values/strings.xml` 一致 |
| `launchable-activity` | `io.github.lionelsy.zoteroreader.MainActivity` | 与 `AndroidManifest.xml` 的 `MainActivity` 一致 |
| `native-code` | `arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64` | 4 个 ABI；见 §6 |
| `supports-screens` | `small`、`normal`、`large`、`xlarge` | — |
| `densities` | `160`、`240`、`320`、`65534` | — |
| `locales` | 80+（含默认、`zh-CN`、`zh-HK`、`zh-TW` 等） | 所有 `application-label-*` 均为 `Zotero Reader`，不逐一抄录 |

权限集合（以下取自 `aapt badging` 的 `uses-permission`；脚本中 `aapt dump permissions` 同 exit=0，其独立输出未在证据中逐行抄录）：

| 权限 | 说明 |
|---|---|
| `android.permission.INTERNET` | `app/src/main/AndroidManifest.xml` 声明；网络访问 |
| `android.permission.ACCESS_NETWORK_STATE` | `app/src/main/AndroidManifest.xml` 声明；网络状态 |
| `io.github.lionelsy.zoteroreader.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | AndroidX 自动添加的 signature 级权限，用于保护动态注册的非导出广播接收器；不是用户可见的运行时权限 |

未发现存储、相机、通讯录、位置等额外权限。

### 5.2 `debuggable=false`

- 脚本中 `apkanalyzer` exit=0，输出为单独一行 `false`。
- `app/src/main/AndroidManifest.xml` 的 `<application>` 没有 `android:debuggable` 属性；`app/build.gradle.kts` 的 `release` 构建类型也没有开启 debuggable。
- 因此 `debuggable=false` 与源码配置一致。
- **限制**：宿主没有 `apkanalyzer`，本记录未独立复跑该命令；结论取自工作流输出。

---

## 6. `zipalign` 与 16 KB 检查

| 检查 | 命令 | 退出码 | 结果 |
|---|---|---|---|
| 对齐 | `zipalign`（签名前） | 0 | 成功；对齐前后 SHA-256 相同 |
| 签名后复检 | `zipalign -c -P 16` | 0 | 通过 |

**边界（重要）**：

- `zipalign -c -P 16` 验证的是 APK 内未压缩条目的 16 KB zip 对齐，**不等价于** 16 KB 页面大小设备上的完整兼容性。
- APK 含 4 个 ABI 的 `libandroidx.graphics.path.so`（`unzip -l` 观察）：`lib/arm64-v8a/`、`lib/armeabi-v7a/`、`lib/x86/`、`lib/x86_64/`。
- 未运行 `check_elf_alignment.sh` / `llvm-readelf` 检查 ELF LOAD 段对齐，也没有 16 KB 页面设备/模拟器。
- 因此本记录只声明“zip 对齐检查通过”，**不声明**“已支持 16 KB 页面设备”。

---

## 7. SHA-256 与可复现构建

### 7.1 哈希复核（具体值已删除）

脚本给出的三个 SHA-256（两次复现构建的未签名包、演练签名包）经本记录当时 `shasum -a 256` 复核，均一致；签名输入与对齐包同哈希，第二次构建的输出不同。这些文件已不存在，具体哈希无法复核，不再保留。

### 7.2 复现构建结果

- 两次 `assembleRelease` 均 exit=0。
- `cmp dist/unsigned-pass1.apk dist/unsigned-pass2.apk` exit=**1**；首个差异在字节 341（`cmp` 1-based），压缩文件层面共 12,632,045 字节不同。
- 两者大小相同（13,338,813 B），但内容不同 → **不是字节级可复现构建**。
- 用 Python `zipfile` 对比 135 个条目：条目名集合与顺序一致；**3 个条目不同**：
  - `classes2.dex`：8,917,240 → 8,917,224 B
  - `classes3.dex`：6,115,872 → 6,114,564 B
  - `assets/dexopt/baseline.prof`：7,843 → 7,842 B
- 解压后 `classes2.dex` / `classes3.dex` 的首个差异在 offset 8（DEX 头校验和区），差异字节数很大（分别 6,817,240 / 5,170,022）；这可能是内容前移导致的连锁差异。**未做语义级 dex diff，不判断两次构建的代码是否等价。**

### 7.3 影响

- 不能通过“重新构建 → 比对 SHA-256”独立验证发布包；发布校验只能依赖签名证书指纹 + 对外公布的 SHA-256 + 下载后复核。
- 是否把可复现构建作为发布门禁，由维护者决定；本轮不把该结果当作签名失败。

---

## 8. 签名材料与发布边界

### 8.1 本轮签名材料

| 项 | 值/状态 | 依据 |
|---|---|---|
| 演练 keystore | 写本文时在仓库根目录；**现已移到仓库外，由维护者保管**，本文不记录路径 | 仓库目录内 `find` 不到 `*.jks`（2026-12-05） |
| 是否入库 | 否；`.gitignore:29` 的 `*.jks` 命中；`git ls-files` 无匹配 | `git check-ignore -v foo.jks`；`git ls-files` |
| 演练证书 | RSA 2048；DN `CN=ZoteroOD Rehearsal, OU=Workflow, O=Local, L=Local, ST=Local, C=CN` | `apksigner --print-certs` |
| 与 `docs/releasing.md` §5.2 的关系 | `docs/releasing.md` §5.2 已于 2026-12-05 改写：演练证书不在仓库内，由维护者提供；不再给出仓库内的存放路径。容器内工具路径等细节以该文为准 | `docs/releasing.md` §5.2 |
| 正式 keystore | **未提供** | 当时 `app/build.gradle.kts` 没有 `signingConfigs`；现在有可选的 `signingConfigs.release`（`app/build.gradle.kts:35-70,86-102`），但 Docker 下签名路径未打通 |

### 8.2 构建/CI 边界

- 写本文时 `app/build.gradle.kts` 的 `release` 构建类型没有 `signingConfigs`；Gradle 的 `:app:assembleRelease` 只能产出 `app-release-unsigned.apk`。现在根目录没有 `keystore.properties`，结果相同。
- `.github/workflows/release.yml:5-9` 明确：CI 不加载 keystore、不引用签名 secret、出现已签名 APK 会失败；CI 产物不是 Release 资产。
- 因此本次签名是 **Gradle/CI 之外的手动后处理**：未签名包 → zipalign → `apksigner sign`。构建成功不等于有可分发 APK。

### 8.3 硬性边界（沿用 `docs/releasing.md` §5.2）

- 演练签名包**不得**上传为 GitHub Release 资产、**不得**分发给任何用户、**不得**作为真实用户升级链基线。
- 演练证书指纹**不得**写入“正式指纹”记录。
- 写本文时未 push、未创建 tag、未创建 GitHub Release（到 2026-12-05 仍然没有 tag 和 Release）；按临时默认只准备 GitHub Releases 草稿，不发布、不提交 F-Droid/Play。

---

## 9. 未覆盖 / 不得声称

- 本记录作者未运行 Docker、Gradle、`keytool`、`apksigner`、`aapt`、`apkanalyzer`；所有工具结论来自工作流输出。宿主无 Java 运行时（`java -version` 报 “Unable to locate a Java Runtime”）与 Android SDK 工具（`command -v apksigner/aapt/apkanalyzer` 无输出，`ANDROID_HOME`/`ANDROID_SDK_ROOT` 为空）。
- 未在真机/模拟器安装、覆盖升级、卸载重装；未验证 `adb install`、同签名升级、数据保留、OAuth 真实登录。
- 未验证 16 KB 页面设备兼容性（仅 `zipalign -c -P 16` zip 对齐）。
- 未验证 v1、v3.1、v4、SourceStamp 签名路径；`minSdk=26` 下 v2/v3 是实际安装路径。
- 未分析两次构建差异的根因，未做 dex 语义 diff；不声称两次构建代码等价。
- 未验证正式证书、正式签名包、正式指纹；本记录中的指纹仅属于演练证书。
- 未验证 APK 在 Android 26–35 各版本上的安装/运行；无设备。

---

## 10. 人工项（needsHuman）

| 编号 | 事项 | 本轮处置/建议 |
|---|---|---|
| H-1 | **正式 release keystore**：文件、alias、store/key 口令、有效期、保管人、离线备份；确认 RSA 密钥长度（演练为 2048，文档示例为 4096） | 由维护者提供；本轮只有演练证书 |
| H-2 | **正式签名后复检**：重跑 `apksigner verify --verbose --print-certs`、`aapt dump badging`、`aapt dump permissions`、`apkanalyzer manifest debuggable`、`zipalign -c -P 16`，并把正式证书 DN/指纹写入正式记录 | 未做；本记录不能替代 |
| H-3 | **真机/模拟器**：`adb install`、同签名覆盖升级、卸载重装、数据保留、OAuth 真实登录；16 KB 页面设备/ELF 对齐检查 | 无设备，标记未覆盖 |
| H-4 | **文档一致性**：演练证书示例与实际证书不一致 | 已处理（2026-12-05）：`docs/releasing.md` §5.2 已改写，不再给出仓库内的存放路径与生成命令 |
| H-5 | **可复现构建**：两次构建字节不同（3 个 dex/profile 条目），是否作为发布门禁由维护者决定 | 未做根因分析 |
| H-6 | **应用名/applicationId**：保留 `Zotero Reader` / `io.github.lionelsy.zoteroreader`（临时默认） | 发布前确认 |
| H-7 | **首发渠道**：仅 GitHub Releases 草稿；不推送、不发布、不创建远端 tag、不提交 F-Droid/Play（临时默认） | 未执行任何发布动作 |
| H-8 | **合规临时默认**：隐私政策公网 URL 未部署，应用内展示本地文本；OneDrive 公共 Client ID 延期，继续用户自填 Azure Client ID；LICENSE 暂定 Apache-2.0 | 发布前确认 |
| H-9 | **候选名与版本**：当时候选名 `1.0.0-rc1` 与 `versionName=1.0.0` 不一致 | 已不再适用：候选被取代，当前候选与 `versionName` 都是 `1.0.1` |

---

## 11. 复现本记录中的本地复核

以下命令均为只读；本记录作者在 2026-12-03 实际执行过。它们引用的 `dist/*.apk` 已不存在、`8e01be1` 只在本地分支 `archive/pre-public` 上，**现在无法复跑**；保留下来只说明当时复核了什么。

```bash
cd /path/to/ZoteroOneDriveAndroid

git rev-parse HEAD
git log --oneline -5
git show --stat --oneline 8e01be1
git status --porcelain=v1

shasum -a 256 \
  dist/app-release-rehearsal.apk \
  dist/unsigned-pass1.apk \
  dist/unsigned-pass2.apk \
  dist/app-release-unsigned.apk \
  dist/app-release-aligned.apk \
  app/build/outputs/apk/release/app-release-unsigned.apk

cmp dist/unsigned-pass1.apk dist/unsigned-pass2.apk; echo "cmp_exit=$?"
cmp -l dist/unsigned-pass1.apk dist/unsigned-pass2.apk | wc -l

unzip -l dist/app-release-rehearsal.apk | grep -E 'META-INF/.*\.(RSA|SF|MF)$'
unzip -t dist/app-release-rehearsal.apk

tmp=$(mktemp -d)
unzip -p dist/app-release-rehearsal.apk META-INF/RELEASE.RSA > "$tmp/RELEASE.RSA"
unzip -p dist/app-release-rehearsal.apk META-INF/RELEASE.SF > "$tmp/RELEASE.SF"
openssl smime -verify -inform DER -in "$tmp/RELEASE.RSA" -content "$tmp/RELEASE.SF" -noverify -out /dev/null
unzip -p dist/app-release-rehearsal.apk META-INF/MANIFEST.MF | openssl dgst -sha256 -binary | base64
rm -rf "$tmp"

java -version
command -v apksigner; command -v aapt; command -v apkanalyzer
```

条目级差异复核（Python 3，`-I` 隔离当前目录/环境）：

```bash
python3 -I - dist/unsigned-pass1.apk dist/unsigned-pass2.apk <<'PY'
import sys, zipfile
z1, z2 = zipfile.ZipFile(sys.argv[1]), zipfile.ZipFile(sys.argv[2])
n1, n2 = {i.filename: i for i in z1.infolist()}, {i.filename: i for i in z2.infolist()}
print("entries", len(n1), len(n2), "name_sets_equal", set(n1) == set(n2))
for n in sorted(set(n1) & set(n2)):
    if n1[n].CRC != n2[n].CRC or n1[n].file_size != n2[n].file_size:
        print(n, n1[n].file_size, n2[n].file_size)
PY
```

工作流侧（**本记录未复跑**，仅引用脚本输出；实际命令以工作流脚本为准，子命令按输出形态还原）：

```text
apksigner verify --verbose --print-certs dist/app-release-rehearsal.apk
aapt dump badging dist/app-release-rehearsal.apk
aapt dump permissions dist/app-release-rehearsal.apk
apkanalyzer manifest debuggable dist/app-release-rehearsal.apk
zipalign -c -P 16 dist/app-release-rehearsal.apk
```
