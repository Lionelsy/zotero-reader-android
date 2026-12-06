# 可复现构建复核：两次 `assembleRelease` 的 SHA-256 与字节比对（1.0.0-rc1；历史记录）

> **状态**：复核完成。结论：**两次构建不是字节级可复现**（`cmp` exit=1，SHA-256 不同）。
> **现状（2026-12-05）**：本文是 2026-12-03 的历史记录。两次构建的 APK 已不在 `dist/` 里，具体哈希已删除；§1、§3–§6 里的字节数、偏移与 CRC 是当时一次性测得的值，无法复核。“同一环境两次构建字节不一致”仍是目前唯一的一次实测；发布前若要把可复现性当门禁，需要对当时候选重做。现状见 `docs/releasing.md` §1.1。
> **角色**：P07 可复现构建实验员。
> **日期**：2026-12-03。
> **证据边界**：本记录只读工作流脚本给出的退出码与哈希（§2），并对 `dist/*.apk` 做本机只读复核：`shasum -a 256`、`stat`、`cmp`、`cmp -l`、`unzip -v`、`unzip -p`，以及内联 Python 的 `zipfile` / ZIP local header 解析。**没有**运行 Docker、Gradle、`keytool`、`zipalign`、`apksigner`、`aapt`、`apkanalyzer`；**没有**真机/模拟器；**没有**做 F-Droid 复现验证。
> **判定口径**：只有 `cmp` exit=0 才算“同一环境两次构建字节一致”。本轮 `cmp` exit=1，因此只记录差异与首个差异方向，**不声称**已复现、也**不声称**两次构建的代码/语义等价。

---

## 1. 结论摘要

| 项 | 结果 | 依据 |
|---|---|---|
| 第一次 `assembleRelease` | exit=0 | 工作流给出 |
| 复现构建（第二次 `assembleRelease`） | exit=0 | 工作流给出 |
| 两个未签名 APK 大小 | 当时相同（数值只留在 §3–§5 的一次性测量记录里，无法复核） | 本机 `stat -f '%z'` |
| 两个未签名 APK SHA-256 | **不同**（具体值已删除） | 本机 `shasum -a 256` |
| 字节比对 | **`cmp` exit=1**，首个差异在字节 341（1-based） | 本机 `cmp` |
| 差异字节总数 | 约占文件长度的九成多（当时的测量值） | 本机 `cmp -l \| wc -l` |
| 条目级差异 | 135 个条目中 **3 个**内容不同，其余 132 个内容（CRC/大小）一致；条目名与顺序相同 | 本机 `unzip -v` + Python `zipfile` |
| 首个差异方向 | 第一个内容条目 `assets/dexopt/baseline.prof` 的 **ZIP local header CRC-32 字段**，随后是该条目数据 | §4 |
| 字节级可复现 | **否** | `cmp` exit=1 |
| F-Droid 复现 | **未验证，不作声称** | 未运行 F-Droid 构建流程 |

> 94.70% 的字节差异**不等于** 94.70% 的内容变化：首个差异之后，后续条目的 local 偏移发生位移（最多 −747 B），字节级比较从该点起整体错位；按条目比对只有 3 个条目真的不同。见 §5。

---

## 2. 工作流给出的证据（只读，不重跑）

工作流脚本记录（本记录未重新执行这些命令）：

```text
keytool                 exit=0
assembleRelease         exit=0
cp unsigned             exit=0
zipalign                exit=0
apksigner sign          exit=0
apksigner verify        exit=0
aapt badging            exit=0
aapt permissions        exit=0
zipalign -c -P 16       exit=0
apkanalyzer             exit=0
repro build             exit=0
cmp                     exit=1
# （三个哈希已删除：文件已不存在，无法复核）
```

口径说明：

- 脚本里的 `sha1` / `sha2` 是两次未签名构建的 SHA-256，不是 SHA-1；下文的 pass1/pass2 与之对应。
- `sha256` 是**临时演练证书签名后**的最终包（当时在 `dist/app-release-rehearsal.apk`），不是未签名包；本机 `shasum -a 256` 当时复核一致。
- “同一环境”指同一工作流构建链路；本记录**没有**独立验证两次运行的容器/环境完全一致（未运行 Docker）。

---

## 3. 产物与哈希（本机复核）

`shasum -a 256` / `stat -f '%N %z bytes'` / `cmp` 的结果：

当时用 `shasum -a 256`、`stat -f '%N %z bytes'` 与 `cmp` 复核了 `dist/` 下的两次复现构建包、签名输入、对齐包与演练签名包，以及 Gradle 输出目录里的未签名包。这些文件现已不存在（2026-12-05 `ls dist/` 里没有任何 APK），原表的大小与 SHA-256 无法复核，已删除。当时记录的关系：pass1 与签名输入逐字节相同（`cmp` exit=0）；对齐包与 pass1 同哈希；第二次 Gradle 输出与 pass2 逐字节相同（`cmp` exit=0）；演练签名包来自 pass1 链路。

结论：pass1 就是签名链路使用的未签名输入；最终演练包在 pass1 链路上签名。两个未签名包大小完全相同，但哈希不同——差异不是“少打/多打了字节”，而是内容不同。

---

## 4. 首个差异方向

> 以下偏移、CRC 与字节数是 2026-12-03 对已不存在文件的一次性测量，无法复核。结论只保留一句：首个差异出在 `assets/dexopt/baseline.prof`，其后才是 DEX 内容与偏移位移。

本机命令与输出：

```text
$ cmp dist/unsigned-pass1.apk dist/unsigned-pass2.apk
dist/unsigned-pass1.apk dist/unsigned-pass2.apk differ: char 341, line 1
$ echo $?
1
```

`cmp` 的 `char 341` 是 1-based，对应文件偏移 **340（0x154）**。用内联 Python 顺序解析 ZIP local header：

```text
local[0] off=0x000000  META-INF/com/android/build/gradle/app-metadata.properties
local[1] off=0x00008b  META-INF/version-control-info.textproto
local[2] off=0x000146  assets/dexopt/baseline.prof   crc_field=0x154-0x157  csize=7843 / 7842
```

即：

- 前两个条目（`app-metadata.properties`、`version-control-info.textproto`）的 header 与数据完全一致，所以前 340 字节相同。
- 差异从第 3 个 local 条目 `assets/dexopt/baseline.prof` 的 **CRC-32 字段**（0x154–0x157）开始：
  - pass1 `e9f56d26`，compressed size `0x1ea3`（7,843）
  - pass2 `589464c1`，compressed size `0x1ea2`（7,842）
- 该条目是 `Stored`（method=0），header 之后的数据本体也不同。profile 文件为 17 字节头部 + zlib 流：
  - 头部第 13–16 字节（0-based）的 4 字节长度值：`92 1e 00 00`（7,826）vs `91 1e 00 00`（7,825）
  - 紧随其后偏移 17 处的 zlib 流（`78 01`）内容不同
- 方向判定：不是签名块、不是中央目录、不是 `AndroidManifest.xml`/`resources.arsc`、也不是 ZIP 时间戳（所有条目时间均为 1981-01-01 01:01）；**首个差异来自构建产物内容（baseline profile），随后才是 DEX 内容与偏移位移**。

---

## 5. 条目级差异（135 个条目）

用 `unzip -v` 提取每个条目的 `name | uncompressed size | compressed size | CRC-32` 后排序比对：

- 两个 APK 均为 **135 个条目**，条目名集合与顺序一致。
- EOCD（中央目录）位置与大小也一致：`cd_off=0xcb5e80`、`cd_size=10,791`，两个文件总长同为 13,338,813 B。
- **只有 3 个条目内容不同**：

| 条目 | pass1 大小 / 压缩后 / CRC-32 | pass2 大小 / 压缩后 / CRC-32 | 方法 |
|---|---|---|---|
| `assets/dexopt/baseline.prof` | 7,843 / 7,843 / `e9f56d26` | 7,842 / 7,842 / `589464c1` | Stored |
| `classes2.dex` | 8,917,240 / 3,223,309 / `cbe75eac` | 8,917,224 / 3,223,122 / `443e612d` | Defl |
| `classes3.dex` | 6,115,872 / 2,092,505 / `d662a706` | 6,114,564 / 2,091,949 / `679885ab` | Defl |

- 其余 **132 个条目完全一致**，包括：
  - `AndroidManifest.xml`：9,404 B，CRC `26723c3e`
  - `resources.arsc`：463,764 B，CRC `fa0a4f49`
  - `classes.dex`：32,356,356 B，CRC `89399a3a`
  - 4 个 ABI 的 `libandroidx.graphics.path.so`
  - `assets/privacy_policy.txt`：24,712 B，CRC `a8fad4c9`
  - `META-INF/version-control-info.textproto`：120 B，CRC `c19fba06`（revision 见 §7）
  - 其余 `res/`、`kotlin/`、`META-INF/*.version` 等

### 5.1 为什么 94.70% 的字节不同

首个差异条目之后，local 条目偏移发生位移（本机解析）：

| 条目 | pass1 local offset | pass2 local offset | 位移 |
|---|---:|---:|---:|
| `assets/dexopt/baseline.prof` | 0x000146 | 0x000146 | 0 |
| `classes.dex` | 0x0021b9 | 0x0021b5 | −4 |
| `classes2.dex` | 0x0070ce79 | 0x0070ce75 | −4 |
| `classes3.dex` | 0x00a1fdb0 | 0x00a1fcf1 | −191 |
| `lib/arm64-v8a/libandroidx.graphics.path.so` | 0x00c1ebb3 | 0x00c1e8c8 | −747 |

偏移位移由对齐 padding 吸收，因此总大小与中央目录位置不变：

- 压缩后大小变化合计：baseline.prof −1、classes2 −187、classes3 −556 = **−744 B**
- local extra field 长度变化：`assets/dexopt/baseline.profm` 3 → 0（−3）、`lib/arm64-v8a/libandroidx.graphics.path.so` 5,125 → 5,872（**+747**）= **+744 B**
- 两者相抵，文件总长保持 13,338,813 B。

因此 `cmp -l` 的 12,632,045 个差异字节（94.70%）主要来自**错位比较**，条目级真正不同的只有上述 3 个。该百分比不能用来描述“代码变了多少”。

---

## 6. 解压后 payload 差异

| 条目 | 首个差异（解压后） | 差异字节数 | 说明 |
|---|---|---|---|
| `assets/dexopt/baseline.prof` | offset 13（0-based，头部长度字段） | 4,424 / 7,843 | 17 字节头之后的 zlib 流不同 |
| `classes2.dex` | offset 8（DEX `signature` 字段） | 6,817,240 / 8,917,240 | DEX 头部 signature/checksum 随内容变化 |
| `classes3.dex` | offset 8（DEX `signature` 字段） | 5,170,022 / 6,115,872 | 同上 |
| `classes.dex` | 无 | 0 | 完全一致 |

- `isMinifyEnabled=false`（`app/build.gradle.kts:99`），因此差异不是 R8 混淆/裁剪配置变化导致的，但仍可能来自 D8/工具链的构建期非确定性；本记录**未做语义级 dex diff**，**不判断**两次构建的代码是否等价。

---

## 7. 构建标识与环境（只读）

| 项 | 值 | 证据 |
|---|---|---|
| APK 自报源码 revision（当时） | `8e01be1c9e411bb67f7d32b30222563cebb06a54` | `unzip -p dist/unsigned-pass1.apk META-INF/version-control-info.textproto` |
| 写本文时的 HEAD（现只在本地分支 `archive/pre-public` 上） | `8e01be1c9e411bb67f7d32b30222563cebb06a54` | 本机 `git rev-parse HEAD`（当时） |
| 候选代码提交 | `dca327fbb95300572db9a304f245afc9a4a1b48d` | `docs/release/candidate-freeze.md §1` |
| AGP | 8.7.3 | `unzip -p … META-INF/com/android/build/gradle/app-metadata.properties` |
| 构建镜像（工作流口径） | `eclipse-temurin:17-jdk-jammy`，Gradle 8.11.1，build-tools 35.0.0 | `docker/Dockerfile:1,4,106`；`gradle/wrapper/gradle-wrapper.properties:9-10` |
| release 构建类型 | 当时无 `signingConfigs`，`isMinifyEnabled=false` | 现状：可选 `signingConfigs.release`（`app/build.gradle.kts:35-70,86-102`），`isMinifyEnabled=false`（`app/build.gradle.kts:99`） |
| 应用标识 | `io.github.lionelsy.zoteroreader`（机械替换后的值）/ versionCode 1 / versionName 1.0.0（已作废） | 当时的构建脚本；现状 `app/build.gradle.kts:77`、`version.properties:4-5` |

> 两个 APK 的 `version-control-info.textproto` 条目 CRC 相同（`c19fba06`），说明两次构建记录的 revision 一致；差异不是“构建了不同提交”。
> `docs/release/candidate-freeze.md` 把候选源码记为 `dca327f`，而 APK 自报 `8e01be1`；后者是紧随其后的 docs-only 提交（`git log --oneline -3`），`app/` 树未变。该口径差异已在 `docs/release/packaging-check.md §9` 记录，本文件不重复裁定。

---

## 8. 判定与影响

### 8.1 判定

- **不是字节级可复现构建**：两次 `assembleRelease` 都成功，但 `cmp` exit=1，SHA-256 不同。
- 可复现的“正向”判据只有：`cmp` exit=0 且两次 SHA-256 相同。本轮不满足。
- **F-Droid 复现未验证**：F-Droid 的复现验证需要其独立构建环境与流程；本轮未提交 F-Droid、未运行其构建，**不作任何 F-Droid 可复现的声称**。
- 未分析根因：baseline.prof 与 classes2/3.dex 为何在两次构建中不同，本记录只定位“哪里不同”，不判定“为什么不同”。

### 8.2 对发布校验的影响

- 不能把“重新构建 → 比对 SHA-256”当作发布包的独立验证手段。
- 发布校验应依赖：签名证书指纹 + 对外公布的 SHA-256 + 下载后复核（与 `docs/release/signature-record.md §7.3`、`docs/release/packaging-check.md §10` 一致）。
- 最终演练包来自 pass1 链路；签名不改变“两次构建不同”的事实。

### 8.3 若要继续推进可复现构建

以下是**待验证的假设/建议**，不是本轮结论：

- 在同一镜像内做 **clean build A/B**（清空 `zoterood-gradle-cache`、禁用 build cache）再比对，以区分“增量构建导致”与“工具链本身非确定性”。`docker-build.sh:6,53-59` 使用持久化 Gradle cache volume，因此第二次构建很可能是增量构建；本轮无法确认。
- 固定 D8/AGP/Kotlin/Compose 编译器版本与 JDK，检查 baseline profile 生成与 DEX 输出顺序是否有非确定性。
- 在确认可复现之前，不把该能力写成发布门禁，也不对外承诺“可复现构建”。

---

## 9. 未覆盖 / 不得声称

- **没有**运行 Docker/Gradle 复跑两次构建；所有构建 exit 码来自工作流，不是本机执行。
- **没有**独立验证两次构建的容器、SDK、依赖缓存状态完全一致。
- **没有**分析 3 个差异条目的根因；**没有**做 DEX 语义比对；**不声称**两次构建代码等价。
- **没有**验证签名包的可复现性（签名会引入额外差异，本轮未对签名包做第二次签名比对）。
- **没有**真机/模拟器安装或运行证据。
- **没有**做 F-Droid 复现验证、未提交 F-Droid/Play、未创建远端 tag、未发布 GitHub Release。
- **没有**使用正式 keystore；本轮为临时演练证书（见 `docs/release/signature-record.md`）。

---

## 10. 待维护者决定（needsHuman）

1. 是否把“字节级可复现”列为发布门禁；若列为门禁，本轮结论为**未通过**，需要先完成 §8.3 的 clean build A/B 与根因分析。
2. 是否投入确定性构建改造（固定/升级工具链、清理增量缓存、处理 baseline profile 与 D8 非确定性），以及是否接受当前“不可复现但可校验哈希”的发布方式。
3. 发布页（GitHub Releases 草稿）是否附未签名 APK 与两次 SHA-256；是否公开本记录。
4. 是否启动 F-Droid 提交与复现验证；本轮未做，不能声称 F-Droid 可复现。
5. 正式 keystore 到位后，是否需要用正式签名包重做一次“签名前/签名后”哈希记录（本轮仅演练证书）。
