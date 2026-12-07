# 设备 UI 实测检查表：TalkBack / 200% 字体 / IME / 手势与三键 / 横屏 / 折叠与平板 / 低内存 / 英文界面

> **状态：未执行（60/60 `notCovered`）。** 本轮没有真机、模拟器、设备农场，宿主机也没有 `adb`（`command -v adb` 退出码 1，无输出；`aapt`、`zipalign` 同样退出码 1）。本文是执行剧本、逐条预期与取证字段，**不是通过记录**；没有任何一条可以写成 `pass`。2026-12-04 新增的 11 条 UI 回归（UI-30–UI-40）同样**未执行**，没有真机观察，也没有运行 JVM 测试。体检后增补的 UI-41（换 Zotero 账号的确认，§5.7）同样**未执行**。2026-12-05 增补的 10 条英文界面检查（UI-42–UI-51，§5.8）也**未执行**：没有英文系统设备，没有运行 Gradle，也没有真机观察。2026-12-06 增补的 8 条行为检查（UI-52–UI-59，§5.9）也**未执行**。2026-12-07 增补的 UI-60（检查更新卡片，§5.9）同样**未执行**。
>
> **角色**：P07 版式实测员。**日期**：2026-12-03；**2026-12-04 P06 增补**；**2026-12-05 英文界面增补**。
>
> **本文覆盖**：首屏、设置、OneDrive 粘贴回调、PDF 控件、75 条笔记，在 TalkBack、200% 字体、IME、手势/三键、横屏、折叠/平板、低内存七种条件下，以及 2026-12-04 增补的批注所属 PDF、旧详情切换、A→B→C/取消切换、本地权限失败、离线真实性、词干相似名拒绝、TalkBack PDF、839/840dp、分屏状态、200% 字体新界面、配置备份导出/导入的界面可见结果，以及 2026-12-05 增补的英文系统语言下的首屏、设置、详情、PDF、通知与 TalkBack。
>
> **本文不覆盖**：API 26/29/31/34/35/36 全矩阵、SAF provider 底层实现、OAuth 浏览器回跳与真实账号、完整的 Zotero/OneDrive 数据正确性、16 KB 页。这些见 `docs/device-matrix.md`、`docs/release/fresh-account-script.md`、`docs/release/packaging-check.md`；重叠处本文只引用结论，不重复执行。2026-12-04 增补项的数据层回归与源码契约见 `docs/device-matrix.md` §4.2。
>
> **依据（首版读过的文件；2026-12-05 起只保留能复核的行号，其余按文件引用，因为这些源码在持续修改）**：`app/build.gradle.kts:74-84`；`app/src/main/AndroidManifest.xml`；`MainActivity.kt`；`ui/MainScreen.kt`；`ui/list/ItemListPane.kt`；`ui/sidebar/FirstRunGuideCard.kt`；`ui/settings/SettingsScreen.kt`；`ui/pdf/PdfViewerScreen.kt`；`ui/detail/ItemDetailPane.kt`；`ui/detail/NoteWebView.kt`；`ui/MainViewModel.kt:739-754,1378-1404`；`ui/pdf/PdfSplitNoteBodyController.kt`；`res/values/strings.xml`；`res/values-en/strings*.xml`。为节省宽度，`MainActivity.kt`、`ui/...` 相对于 `app/src/main/java/io/github/lionelsy/zoteroreader/`，`res/...` 相对于 `app/src/main/res/`。
>
> **2026-12-04 增补依据（本轮实际读过，未运行测试）**：`ui/MainViewModel.kt`；`ui/MainScreen.kt`；`ui/detail/ItemDetailPane.kt`；`ui/pdf/PdfViewerScreen.kt`；`ui/pdf/PdfReaderLogic.kt`；`data/onedrive/OneDriveFileManager.kt`；`data/onedrive/PdfCacheManager.kt`；`data/onedrive/OneDriveGraphClient.kt`；`data/backup/ConfigBackup.kt`；`ui/settings/SettingsScreen.kt`；`ui/detail/NoteWebView.kt`；`ui/theme/Theme.kt`。对应 JVM 测试文件仅用于确认契约存在，**本轮没有运行**（未执行 `./gradlew testDebugUnitTest`）。
>
> **临时默认（沿用本轮，不构成发布授权）**：LICENSE 暂按 Apache-2.0；应用名与 `applicationId=io.github.lionelsy.zoteroreader` 不变；首发只准备 GitHub Releases 草稿，不推送、不发布；隐私政策暂不部署公网 URL，应用内展示本地文本；OneDrive 继续使用用户自填 Azure Client ID，公共 Client ID 延期；release 签名只用演练证书（不在仓库内，需要时由维护者提供），正式 keystore 由维护者提供；无真机/模拟器，设备项标记未覆盖；不提交 F-Droid/Play，不创建远端 tag。
>
> **2026-12-05 更新（事实基线）**：版本是 `1.0.1` / versionCode 2（`version.properties:4-5`），未发布；`dist/` 里没有演练签名包，§2 原表里 `1.0.0` / `1` 的两个包及其哈希已无法复核，已删除；演练证书不在仓库内，由维护者保管。51 条检查项的状态没有变化，仍然全部 `notCovered`；其中 UI-42–UI-51 是 2026-12-05 新增的英文界面用例，同样没有执行。同日「修复与打磨」之后，UI-43、UI-44、UI-45、UI-46、UI-47、UI-48、UI-49、UI-50 的预期已按新的换行与滚动策略改写；这些行仍未执行，状态仍是 `notCovered`。2026-12-06 增补的 8 条行为检查（UI-52–UI-59，§5.9）同样没有执行，合计 59 条；UI-42–UI-51 里英文资源的行号也按资源名重新核对过。

---

## 0. 一句话结论

| 项 | 数值 | 说明 |
|---|---:|---|
| 检查项 | 60 | 见 §5；29 条原有（7 个维度 × 5 个界面的适用组合）+ 11 条 2026-12-04 P06 增补 UI 回归（UI-30–UI-40）+ 1 条体检后增补（UI-41）+ 10 条 2026-12-05 英文界面增补（UI-42–UI-51）+ 8 条 2026-12-05「修复与打磨」行为增补（UI-52–UI-59）+ 1 条 2026-12-07 增补（UI-60） |
| 本轮实际执行 | 0 | 无设备、无 `adb`、无账号、无英文系统；增补项也未执行 |
| `pass` / `fail` | 0 / 0 | 不允许把未执行写成通过 |
| `notCovered` | **60** | 29 条原有 + 11 条 P06 增补 + 1 条体检后增补 + 10 条英文界面增补 + 8 条行为增补 + 1 条检查更新卡片，全部未覆盖 |
| `blocked` / `n/a` | 0 / 0 | 本轮统一记 `notCovered`，不细化 |
| 静态核对 | 12 个增补回归测试文件存在（2026-12-05 复核仍在）；旧 APK 哈希/大小因文件已被覆盖或已不存在而删除 | 见 §8.1；这是只读检查，不是设备结果，也不代表 JVM 测试已运行 |
| 源码级风险 | 9 条原有（F1/F5/F7/F9 已修复待确认）+ 3 条增补观察点；均未通过真机确认 | 见 §8.2 |
| 设备 UI 门 | **仍开放** | `docs/decisions.md`（H-09）未关闭 |

---

## 1. 本文是什么、不是什么

### 1.1 是什么

- 一份**可执行的 UI 版式剧本**：每条给出配置、前置、步骤摘要、可观察预期、必须留下的证据字段。
- 一份**取证模板**：定义 E1–E13 证据字段、目录结构、脱敏规则，执行者按字段回填。
- 一份**验收边界**：明确哪些结论只能来自真机人工观察，不能由源码阅读代替。

### 1.2 不是什么

- 不是测试报告，不是通过记录，不是发布就绪证明。
- 不证明应用在任何 Android 版本、任何 OEM ROM、任何 TalkBack/字体/IME/导航/折叠/低内存条件下运行过。
- 不替代 `docs/device-matrix.md` 的 API/账号/设备池矩阵，也不替代 `docs/release/fresh-account-script.md` 的三条账号路径验收。
- 不把“代码里写了 `contentDescription`”当作 TalkBack 通过，也不把“代码里用了 `sp`”当作 200% 字体通过。

### 1.3 与设备矩阵的分工

| 文档 | 负责 | 本文如何引用 |
|---|---|---|
| `docs/device-matrix.md` | 设备池 D1–D10、API 26–36、包哈希、17 条脚本化 + 11 条 P06 增补手工回归（§4.2）+ 1 条体检后增补（§4.3）、账号/SAF 前置 | 本文不重复设备池与 API 矩阵；只在 C1–C8 中取 UI 需要的配置，增补项的界面可见结果在 §5.6/§5.7/§5.8/§5.9 |
| 本文 | UI 版式、无障碍、IME、导航、横屏、折叠/平板、低内存、英文界面，以及五个界面的具体预期 | 每条仍必须真机执行；本文的 `notCovered` 不能由矩阵的静态检查抵消 |
| `docs/onboarding-test-plan.md` | 路径 A/B/C 的账号与数据验收 | 本文只测界面，不判断同步数据是否正确 |

### 1.4 判定口径

- 只有“设备信息 + 包信息 + 实际操作 + 实际观察 + 证据文件”齐全，才允许写 `pass`。
- 预期中任何一项不满足，写 `fail`；被外部条件挡住（无账号、无 PDF、无折叠屏）写 `blocked`；该条不适用于当前变体写 `n/a`。
- 本文所有条目初始值均为 `notCovered`，本轮没有例外。

---

## 2. 待测包与安装前提

| 变体 | 路径 | versionName / versionCode（2026-12-05） | 大小 / SHA-256 | 说明 |
|---|---|---|---|---|
| debug | `app/build/outputs/apk/debug/app-debug.apk`（gitignored 构建产物，当前存在） | `1.0.1` / `2` | 每次构建都不同，本文不记录 | 用 Docker 卷里的 debug 密钥签名（`docker-build.sh:7-11,61`） |
| release（未签名） | `app/build/outputs/apk/release/app-release-unsigned.apk`（gitignored 构建产物，当前存在） | `1.0.1` / `2` | 同上 | 根目录没有 `keystore.properties` 时 `assembleRelease` 的产物（`app/build.gradle.kts:35-70,86-102`）；未签名的包不能安装到设备，只用于静态检查 |
| rehearsal（演练签名包） | **目前没有**；做出后按 `docs/releasing.md` §4.3 暂存到 `dist/` | — | — | `ls dist/` 里没有任何 APK；演练证书不在仓库内，由维护者提供 |

- 2026-12-05 核对：原表里的 debug 包与 rehearsal 包（`1.0.0` / `1`）都已不存在——debug 产物已被后续构建覆盖，`dist/` 里没有任何 APK；当时的哈希与大小无法复核，已从本文删除。
- 版本来源：`version.properties:4-5` 是唯一来源（`docs/releasing.md` §2.1），由 `app/build.gradle.kts:80-81` 读入；`applicationId` 见 `app/build.gradle.kts:77`。2026-12-05 读取现有的 `app/build/outputs/apk/debug/output-metadata.json` 与 `app/build/outputs/apk/release/output-metadata.json`：均为 `versionCode=2`、`versionName=1.0.1`、`applicationId=io.github.lionelsy.zoteroreader`。这两个文件在 `.gitignore:3`（`build/`）范围内，下一次构建就会变。
- `minSdk=26`、`targetSdk=35`、`compileSdk=35`（`app/build.gradle.kts:74,78-79`）。
- 本文作者没有构建任何 APK，也没有运行 Gradle/Docker。APK 是否由当前源码产出、是否可复现，不由本文证明（见 `docs/release/reproducibility.md`）。
- 演练签名包（rehearsal；按 `docs/releasing.md` §5.2 用维护者提供的演练证书签出）**不可分发**；签名记录的格式见 `docs/release/signature-record.md`，本文不复核签名。
- debug 与 rehearsal 的 `applicationId` 相同、签名不同，不能用 `adb install -r` 互相覆盖；卸载会删除 Room 文库、加密凭据、PDF 缓存、SAF 授权和阅读进度（`app/src/main/AndroidManifest.xml` 的 `android:allowBackup="false"`）。切换变体前可在设置页「配置备份」导出凭据与偏好、重装后导入；文库、阅读进度、PDF、SAF 授权不能备份（`docs/releasing.md` §7.1）。
- UI 检查优先用 **debug**（可 `run-as`、可注入内存压力、可用 `dumpsys` 查包）；rehearsal 只用于“正式包不可调试”的行为确认，不用于需要读 DB 的步骤。

---

## 3. 判定、证据与脱敏

### 3.1 结果取值

| 取值 | 含义 | 本轮 |
|---|---|---|
| `notCovered` | 没有设备/账号/条件，或执行者未走到该步；**不得**用代码阅读代替 | 60/60 |
| `pass` | 在指定设备上观察到“预期”列的全部可观察结果，无崩溃、无敏感信息泄漏 | 0 |
| `fail` | 出现与预期不同的 UI/错误，或崩溃、卡死、数据丢失、遮挡导致操作不可完成 | 0 |
| `blocked` | 被外部条件挡住（无设备、无 PDF 夹具、无真实回调链接）；不是产品失败 | 0 |
| `n/a` | 该条不适用于当前变体或窗口形态（例如 compact 屏跑“三栏”预期） | 0 |

### 3.2 证据字段 E1–E13

每条检查项的证据列只列**必须**留下的字段；缺任何一个字段，该条不能写 `pass`。

| 字段 | 名称 | 必须记录的内容 | 采集方式（模板见 §6） |
|---|---|---|---|
| E1 | 设备/配置 | 厂商、型号、Android release/API、build fingerprint、ABI、`wm size`、`wm density`、`font_scale`、系统语言（locale）、`navigation_mode`、TalkBack 开关与版本、内/外屏尺寸、可用 RAM | `getprop`、`wm`、`settings get`、`dumpsys accessibility` |
| E2 | 包 | 变体（debug/rehearsal）、`applicationId`、`versionName`、`versionCode`、APK SHA-256、安装路径、安装/升级方式 | `dumpsys package`、`pm path`、`shasum` |
| E3 | 截图 | 每一步的全屏截图，含系统状态栏/导航栏；命名 `screen-<step>-<HHmmss>.png` | `adb exec-out screencap -p` |
| E4 | 录屏 | 焦点遍历、IME 弹起/收起、旋转、折叠/展开的连续过程，10–30 秒 | `adb shell screenrecord` |
| E5 | TalkBack 记录 | 焦点停靠顺序（逐项编号）、每项实际朗读文本、不可达控件、焦点陷阱、双指滚动是否可用 | 人工记录 + 录屏；可辅以 `dumpsys accessibility` |
| E6 | logcat/崩溃 | `logcat -d -v threadtime` 全文、`logcat -d -b crash`；失败时保留 ANR trace | `adb logcat` |
| E7 | IME 记录 | 键盘是否弹起、键盘高度、焦点输入框矩形与 IME 顶边的关系、提交按钮是否可见/可滚到、返回键第一次是否只收键盘 | 截图 + `dumpsys input_method` + 人工按键 |
| E8 | 布局/inset | 各面板宽度（dp）、是否被状态栏/导航栏/IME 遮挡、文字裁切/重叠的具体位置、横向是否出现意外滚动 | 截图测量 + `dumpsys window` |
| E9 | 状态保持 | 旋转/折叠前后：选中条目、详情滚动位置、PDF 页码、输入框内容、进程 PID、是否重建 Activity | 操作前后截图 + `dumpsys activity`/PID |
| E10 | 内存/进程 | `dumpsys meminfo` 关键行、`am send-trim-memory` 输出、是否崩溃/ANR、`am kill` 前后 PID、冷启动落点 | `dumpsys meminfo`、`am`、logcat |
| E11 | 性能 | 冷启动 `am start -W` 的 TotalTime/WaitTime、`reportFullyDrawn` 日志、`dumpsys gfxinfo` 的 jank 统计 | `am start -W`、logcat、`dumpsys gfxinfo` |
| E12 | 数据核对 | 75 条笔记条数、`lastReadPage`/`totalPages`、阅读进度 UI 与 DB 是否一致；**只读副本**，不得提交含账号信息的原始 DB | UI 计数 + debug `run-as` 只读导出 |
| E13 | 执行备注 | 时间戳、执行者、设备 serial、实际步骤、与剧本的偏差、判定理由 | `notes.md` |
| E14 | 配置备份/密钥 | 导出文件 SHA-256、大小、`strings`/`grep -Ei` 是否命中 Key/token/secret 明文、错误密码/篡改/跨应用/超大文件的提示原文、导入后恢复字段清单（只写“已恢复/未恢复”，不写完整值）、SAF 文件 URI 脱敏 | `shasum`、`strings`、`grep`、设置页截图 |

### 3.3 证据目录

本轮计划根目录：`docs/device-evidence/2026-12-03-p07-ui/`。**本轮没有创建该目录，因为没有任何设备结果。**

```text
docs/device-evidence/2026-12-03-p07-ui/
├── report.md                     # 汇总表：case / 设备 / 包 / 结果
├── device-info.txt               # E1
├── package-info.txt              # E2
├── UI-01/
│   ├── notes.md                  # E13
│   ├── screen-01-101500.png      # E3
│   ├── screenrecord-01.mp4       # E4（如适用）
│   ├── talkback.txt              # E5（如适用）
│   ├── logcat.txt                # E6
│   ├── layout.txt                # E8（如适用）
│   └── ...
├── UI-02/
└── ...
```

2026-12-04 增补回归的计划根目录：`docs/device-evidence/2026-12-04-p06-reg/`（与 `docs/device-matrix.md` §4.2 共用）。**未创建**；UI-30–UI-60 使用同一目录结构，配置备份与 UI-41 额外保留 E14 的只读文件检查。2026-12-05 增补的 UI-42–UI-51 计划根目录为 `docs/device-evidence/2026-12-05-en-ui/`，**同样未创建**。

### 3.4 脱敏规则

1. 不得记录完整 Zotero API Key、OneDrive `access_token`/`refresh_token`、含 `code=`/`state=` 的完整回调 URL、Azure Client Secret。
2. 回调链接只保留 `zoterood://oauth/callback` 前缀与“是否含 code/state”的布尔值；中间参数一律打码。
3. 截图中的账号只保留显示名或后 4 位；状态栏通知、剪贴板提示、输入法候选词要裁掉或打码。
4. `logcat` 提交前用 `grep -Ei 'api[_-]?key|token|code=|state=|client[_-]?secret'` 自检；命中即删改，不得原样入库。
5. DB 只读副本只在本地核对，不提交到仓库；`notes.md` 只写 `lastReadPage` 等数值。

---

## 4. 设备与配置基线（目标，不是已有）

| ID | 形态/条件 | 目标配置 | 用途 | 本轮 |
|---|---|---|---|---|
| C1 | 手机 + TalkBack | API 34/35 真机，TalkBack 已启用，手势导航 | UI-01/08/14/19/25/51/56 | 未提供 |
| C2 | 手机 + 200% 字体 | 360dp 宽真机，`font_scale=2.0`（或系统最大字体），API 34/35 | UI-02/09/15/20/26/42/43/47/48/49/50/52 | 未提供 |
| C3 | 手机 + IME | 真机，至少 Gboard 与一个 OEM 输入法；API 34/35 | UI-03/10/16 | 未提供 |
| C4 | 手机 + 手势/三键 | 同一台真机分别切手势导航与三键导航；API 34/35 | UI-04/11/21 | 未提供 |
| C5 | 横屏 | 手机（360×800dp 竖屏 → 横屏）与 10 英寸平板横屏 | UI-05/12/17/22/27/45/48/54 | 未提供 |
| C6 | 折叠屏 | 真机，外屏 <600dp、内屏 ≥840dp（优先 vivo X Fold 6） | UI-06/13/18/23/28/44/54/58 | 未提供 |
| C7 | 平板 | 10 英寸，横屏宽度 ≥840dp | 与 C5/C6 的 expanded 预期共用；UI-45/46/49/55/58 也用它 | 未提供 |
| C8 | 低内存 | 2–3 GB RAM 真机，或可限制内存的模拟器；debug 包 | UI-07/24/29 | 未提供 |

**为什么不能只用模拟器**：TalkBack 的实际朗读与焦点顺序、OEM 输入法遮挡、OEM 手势/三键语义、折叠屏铰链与外屏切换、真实内存压力，都必须真机人工观察；模拟器只能补充布局截图，不能替代（`docs/onboarding-test-plan.md` §7.1）。

**75 条笔记夹具**：需要一个 Zotero 测试条目，恰好 75 条子笔记、每条标题与正文可区分、其中至少 1 条含表格/链接；同一测试库还需一条带 PDF 与批注的条目。没有该夹具时，UI-25–UI-29 记 `blocked`，不能用一个 6 条笔记的条目外推。

**2026-12-04 增补回归夹具（目标，不是已有）**

- `ITEM_MULTI_PDF`：一条文献 ≥2 个 PDF（A、B），B 含批注；另 1 条批注的父附件已删除或改为非 PDF，用于 UI-30。
- `ITEM_SLOW_SWITCH`：A/B/C 三个 PDF，B 足够大或网络受限，能在切换中稳定触发覆盖层与取消，用于 UI-32。
- `ITEM_STEM_MATCH`：期望文件 `Paper.pdf`，OneDrive/local 夹具可替换为 `Paper_v2.pdf`、`Paper_补充材料.pdf`、`Papers.pdf` 等，用于 UI-35。
- `FOLDER_REVOKE`：API 29+ 设备；可选择 SAF 目录，并能在系统设置撤销授权、卸载提供方或移除存储，用于 UI-33。
- `WIN_839_840`：可调窗口宽度到 839/840/900/1001/1002/1280dp 的平板分屏、自由窗口或模拟器，用于 UI-37。
- `BACKUP_ROUNDTRIP`：可卸载/「清除全部数据」的 debug 安装 + 主机侧 SAF 文件访问 + 一份可篡改的备份副本，用于 UI-40。
- `SECOND_ZOTERO_ACCOUNT`（2026-12-04 体检后增补）：第二个 Zotero 账号的只读 Key，以及该账号导出的一份加密配置备份；当前账号需已同步并产生已读标记、阅读位置与 ≥1 个已缓存 PDF，用于 UI-41（与 `REG-12` 共用）。
- 英文界面增补（UI-42–UI-51）不需要新的 Zotero/OneDrive 数据夹具，但系统语言必须切到 English（美国）或等价；通知渠道名、系统语言切换与渠道语言残留需要可改系统语言的设备。
- 2026-12-06 行为增补（UI-52–UI-59）需要的条件：UI-52 要能在同步中途断网；UI-53 要一个只配置本地文件夹、未配置 OneDrive 的安装；UI-55 要一条带批注的 PDF；UI-56、UI-57 要 debug 包（可 `run-as`、`am kill`）；UI-59 要能把缓存上限调到小于一个分组的总大小。UI-60 要能访问 GitHub；要看到“有新版本”需要一个已发布的正式 Release。
- 没有对应夹具时，相关 UI 条目记 `blocked`，不得用相似场景外推。

---

## 5. 检查表

> 状态列本轮一律 `notCovered`。证据字段编号见 §3.2；所有条目都必须同时记录 E1、E2、E13，表中不再重复列出这三项。

### 5.1 首屏

“首屏”指冷启动后、`reportFullyDrawn()` 已触发（`MainActivity.kt:44-47`）的第一个稳定界面：未配置时是「开始阅读：1 条必做，2 条可选」三条路径引导卡（`ItemListPane.kt`、`FirstRunGuideCard.kt`），已同步后是列表（`ItemListPane.kt`）。

| ID | 维度 | 配置/前置 | 步骤（摘要） | 预期（逐项判定） | 证据字段 | 状态 |
|---|---|---|---|---|---|---|
| UI-01 | TalkBack | C1；干净安装，未配置 Zotero | 冷启动 → 等首帧稳定 → 从顶部逐项右滑：抽屉、搜索、同步、设置 → 筛选条 → 引导卡三条路径 → 打开抽屉再关闭 | ① 焦点顺序为视觉顺序，不跳过可操作项，不先落到屏幕外元素。<br>② 图标按钮读出「打开菜单」「同步」「设置」，清除搜索时读出「清除搜索」（`ItemListPane.kt` 顶栏与搜索框的图标按钮；行号随源码变动，不再引用）。<br>③ 引导卡标题「开始阅读：1 条必做，2 条可选」、三条路径标题、「必做/可选」徽标（路径 1「必做」、未配置的路径 2/3「可选」）、按钮文本均可读（`FirstRunGuideCard.kt`）。<br>④ 搜索框能读出用途（「搜索标题、作者、标签…」或等价标签）；若只读「文本输入框」，记 `fail`（源码风险 F1）。<br>⑤ 双指可滚动引导卡到底部；三个路径按钮都能激活并落到对应页面；无焦点陷阱。 | E3 E4 E5 E6 | notCovered |
| UI-02 | 200% 字体 | C2；干净安装 | `font_scale=2.0` → force-stop → 冷启动 → 看引导卡/顶栏/搜索框 → 输入一段查询 → 切到空筛选看空态 → 恢复 1.0 | ① 无文字裁切、重叠、省略号吞掉关键动作；引导卡可滚动到页脚与免责声明。<br>② 顶栏与搜索胶囊内的文字完整可见：两者现在是最小高度 58dp / 40dp（`heightIn(min = …)`，随字体放大增高；`ItemListPane.kt` 的顶栏与搜索框）；若文字被上下切边，记 `fail`（F2）。<br>③ 「必做/可选」徽标不覆盖路径标题；三个路径按钮不被挤出屏幕。<br>④ 空态标题/副标题完整（`ItemListPane.kt` 无滚动容器，需重点看是否裁切）。<br>⑤ 恢复 1.0 后版式正常，无崩溃。 | E3 E8 E6 | notCovered |
| UI-03 | IME | C3；干净安装；已装 Gboard + OEM 输入法 | 点搜索框 → 输入中英文 → 旋转到横屏（键盘保持）→ 按一次返回 → 再按返回 | ① 键盘弹起后搜索框仍完整可见，清空按钮可点。<br>② 输入文字不被键盘遮住；结果列表可滚动；返回键第一次只收键盘，第二次才离开当前层。<br>③ 旋转不丢查询词；Activity 不重建（`AndroidManifest.xml` 声明 `configChanges`）。<br>④ 输入法切换（Gboard ↔ OEM）不导致布局跳动或崩溃。<br>⑤ 列表页未使用 `imePadding`（`ItemListPane.kt`），若键盘遮住列表底部导致结果不可达，记 `fail` 或明确记为限制（F6）。 | E3 E7 E9 E6 | notCovered |
| UI-04 | 手势/三键 | C4；干净安装 | 第一轮手势导航：列表边缘滑出抽屉 → 关闭 → 进入详情/设置/引导页 → 逐级返回；第二轮三键导航重复 | ① 抽屉只从列表层滑出；详情、设置、笔记全屏、PDF 打开时边缘滑动手势不误开抽屉（`MainScreen.kt`）。<br>② 返回顺序：抽屉 → 列表 → 退出；详情 → 列表；设置 → 来源页；PDF → 详情；不出现“直接退出 App”。<br>③ 三键导航的返回键与手势返回语义一致。<br>④ 底部导航栏不遮挡列表最后一项或引导卡页脚。<br>⑤ 两种导航模式都不出现误触翻页/误触抽屉。 | E3 E4 E8 E6 | notCovered |
| UI-05 | 横屏 | C5；手机 360×800dp；可选平板 | 竖屏选中一条 → 旋转横屏 → 观察分栏 → 旋转回竖屏；平板横屏重复 | ① 手机横屏宽度 ≥600dp 时进入 Medium 双栏：列表宽 `(maxWidth*0.48)` 限制在 308–360dp，详情占余下（`MainScreen.kt`）。<br>② 平板/≥840dp 进入 Expanded 两栏 + 抽屉；840dp 的详情不得比 839dp 更窄（目标 478→479dp，不得骤降为约 294dp 三栏）；仅当宽度 ≥1002dp 且展开侧栏后详情仍 ≥400dp 时才排三栏（`MainScreen.kt` `AdaptiveLayoutPolicy.resolve`）。<br>③ 旋转后选中条目保持；详情滚动位置不重置（`MainScreen.kt`）。<br>④ 状态栏/导航栏不压住顶栏、筛选条、列表最后一项；无横向意外滚动。<br>⑤ 旋转不重建 Activity、不闪烁空态、不崩溃。 | E3 E8 E9 E6 | notCovered |
| UI-06 | 折叠/平板 | C6 折叠屏；C7 平板 | 外屏启动 → 选中条目/停在引导卡 → 展开内屏 → 收起侧栏再展开 → 折回外屏 → 再展开；平板横竖屏 | ① 外屏 Compact 单栏 + 抽屉；内屏 Expanded 两栏为基线，宽度 ≥1002dp 时侧栏可内联展开为三栏（侧栏 252dp、列表 348dp、详情 ≥400dp，`MainScreen.kt` `AdaptiveLayoutPolicy`）。<br>② 展开/折回不重启 App、不出现半截面板或空白详情；选中条目与引导卡状态保持。<br>③ 侧栏收起/展开按钮可用；收起后列表获得空间，详情不被裁切。<br>④ 折回外屏后，在非「全部笔记」筛选下若已选中条目，显示详情而不是列表（`MainScreen.kt`）。<br>⑤ 平板横屏三栏、竖屏按宽度降级为双栏/单栏，内容不被拉伸到不可读。 | E3 E4 E8 E9 E6 | notCovered |
| UI-07 | 低内存 | C8；debug；干净安装 | 首屏停留 → HOME → `am send-trim-memory RUNNING_LOW`、`RUNNING_CRITICAL` → 回前台 → 进设置输入一半 Key → HOME → `am kill` → 冷启动 | ① trim 后首屏/设置仍可绘制与滚动，无崩溃/ANR。<br>② 未提交的 Key 输入在进程死亡后丢失属可接受，但不得以明文落盘；重启后设置里不出现半截 Key。<br>③ 冷启动回到引导/列表，不显示旧账号数据或旧崩溃页。<br>④ crash buffer 与 logcat 无完整 Key/token。<br>⑤ 进程死亡前后的 PID 记录完整，能证明是冷启动而非仅回前台。 | E3 E6 E10 E13 | notCovered |

### 5.2 设置

设置是覆盖在根布局上的全屏层（`MainScreen.kt`），内容为 `LazyColumn`，最大宽 720dp，带 `navigationBarsPadding()` 与 `imePadding()`（`SettingsScreen.kt`）。

| ID | 维度 | 配置/前置 | 步骤（摘要） | 预期（逐项判定） | 证据字段 | 状态 |
|---|---|---|---|---|---|---|
| UI-08 | TalkBack | C1；可选已保存只读 Key | 从列表顶栏进设置 → 返回 → 从引导卡路径 1 进设置（应滚到 Zotero 卡并聚焦 Key 框）→ 逐项遍历所有卡片 → 打开清缓存/清凭据/隐私对话框 | ① 焦点顺序与视觉顺序一致；LazyColumn 可双指滚动，卡片标题不被跳过。<br>② 已保存 Key 只读掩码横幅，不朗读完整 Key（`SettingsScreen.kt`）；Key 输入框朗读标签 + 密码字段语义。<br>③ Client ID 框朗读「OneDrive Azure 应用 ID（Client ID）」；「复制回调地址」按钮有名称。<br>④ 「登录后没有自动跳回 App？」可展开/收起并有状态；粘贴回调框朗读「OneDrive 登录回调地址」，不朗读 URL 内容。<br>⑤ 开关朗读开/关状态；清缓存、清凭据、隐私三个对话框焦点不逃逸，危险按钮可读。<br>⑥ 从引导卡进入时确实滚到对应卡片并聚焦，不落在屏幕外。 | E3 E4 E5 E6 | notCovered |
| UI-09 | 200% 字体 | C2 | `font_scale=2.0` → 进设置 → 从上滚到底 → 打开清缓存、清凭据、隐私对话框 → 恢复 1.0 | ① 卡片标题、说明、按钮、输入框标签不被裁切；开关行副标题换行后不压住开关（`SettingsScreen.kt`）。<br>② 清凭据对话框的长段文字完整可读，确认/取消按钮仍在屏内；若被挤出且无法滚动，记 `fail`（F5）。<br>③ 隐私全屏文本可滚动到底，关闭按钮始终可见。<br>④ 缓存上限选项、路径、登录按钮在 2x 下不重叠。<br>⑤ 恢复 1.0 后版式正常，无崩溃。 | E3 E8 E6 | notCovered |
| UI-10 | IME | C3 | 依次点 Key 框、Client ID 框、OneDrive 路径框、展开粘贴回调框 → 输入 → 旋转 → 返回键 | ① 聚焦后字段自动滚到 IME 上方；提交/保存按钮可通过滚动到达（依赖 `imePadding`，`SettingsScreen.kt`）。<br>② 键盘不遮住当前字段的标签、错误提示与主按钮。<br>③ 返回键第一次只收键盘，不关闭设置。<br>④ 旋转后输入内容保持（`remember` 状态 + `configChanges`），不重复创建输入框。<br>⑤ 展开粘贴回调时自动聚焦并 `bringIntoView`，字段不被键盘盖住。<br>⑥ 截图不得暴露完整 Key/URL。 | E3 E7 E9 E6 | notCovered |
| UI-11 | 手势/三键 | C4 | 设置内滚动 → 返回；打开清凭据对话框 → 返回；两种导航各一轮 | ① 返回先关闭对话框，再关闭设置，回到来源页（列表/详情/引导），不直接退出 App（`MainScreen.kt`）。<br>② 设置打开时边缘滑动不拉出底层抽屉；三键返回同义。<br>③ 预测性返回动画（若系统启用）不闪现底层内容或白屏。<br>④ 底部导航栏不遮住最后一张卡片的操作按钮。 | E3 E4 E8 E6 | notCovered |
| UI-12 | 横屏 | C5/C7 | 手机竖屏进设置 → 旋转横屏 → 滚动 → 聚焦输入框 → 旋转回竖屏；平板重复 | ① 设置内容保持 720dp 上限并居中，不被拉伸到整屏宽（`SettingsScreen.kt`）。<br>② 横屏下卡片、输入框、开关不横向溢出；滚动位置合理。<br>③ 键盘 + 横屏时字段与主按钮仍可到达；对话框或滚动容器不裁切。<br>④ 旋转后已输入内容与滚动位置保持；不重启 Activity。 | E3 E7 E8 E9 E6 | notCovered |
| UI-13 | 折叠/平板 | C6/C7 | 外屏打开设置并停在 OneDrive 卡 → 展开内屏 → 折回外屏；平板横竖屏 | ① 设置保持打开，滚动位置与已输入内容不丢；不出现两个设置层。<br>② 内屏仍以 720dp 为阅读宽度，不把表单拉到 1000dp+。<br>③ 折回外屏后设置仍在，返回栈正确；不重启 App。<br>④ 内外屏切换时 IME 若开着，字段不被裁切或重复聚焦。 | E3 E4 E8 E9 E6 | notCovered |

### 5.3 粘贴回调

入口：设置 → OneDrive 卡 →「登录后没有自动跳回 App？」（`strings.xml`）→ 展开输入框（`SettingsScreen.kt`）。字段使用密码遮罩与 `password()` 语义，提交后清空并尝试清剪贴板。

| ID | 维度 | 配置/前置 | 步骤（摘要） | 预期（逐项判定） | 证据字段 | 状态 |
|---|---|---|---|---|---|---|
| UI-14 | TalkBack | C1；一条真实但已脱敏的测试回调链接（含 code/state） | 展开/收起粘贴区 → 聚焦输入框 → 粘贴 → 依次制造三种错误（前缀错、缺 code、缺 state）→ 提交无效链接 → 提交有效链接 | ① 折叠按钮朗读展开/收起状态；输入框朗读「OneDrive 登录回调地址」，标记为密码字段，不逐字朗读 URL。<br>② 三种行内错误被朗读为错误，文案完整；「完成登录」按钮的可用/不可用状态可感知。<br>③ 提交有效链接后字段清空、焦点离开、剪贴板若匹配则被清空。<br>④ 成功/失败 snackbar 被朗读；焦点不困在已消失的输入框。<br>⑤ 录屏与 TalkBack 记录中不出现完整 code/state。 | E3 E4 E5 E6 | notCovered |
| UI-15 | 200% 字体 | C2 | `font_scale=2.0` → 展开粘贴区 → 输入错误链接触发长错误文案 → 观察按钮 → 恢复 1.0 | ① 折叠行、字段标签、三种长错误文案都完整换行，不裁切。<br>② 错误文案变高后，「完成登录」仍可通过滚动到达，不被挤出屏幕。<br>③ 密码遮罩点/横线与字段边框不重叠；键盘弹起时仍可操作。<br>④ 恢复 1.0 后无残留布局问题。 | E3 E8 E6 | notCovered |
| UI-16 | IME | C3 | 展开粘贴区（自动聚焦）→ 粘贴长 URL → 旋转 → 返回键 | ① 字段与「完成登录」在键盘上方可见，或可通过滚动到达。<br>② 长 URL 在单行字段内横向滚动，不垂直裁切、不撑破卡片。<br>③ 返回键第一次只收键盘；旋转后 URL 内容保持。<br>④ 键盘弹起/收起不导致自动聚焦重复触发或页面跳动。 | E3 E7 E9 E6 | notCovered |
| UI-17 | 横屏 | C5/C7 | 手机横屏进设置 → 展开粘贴区 → 键盘弹起 → 输入 → 旋转回竖屏；平板重复 | ① 横屏 + 键盘时字段和按钮仍可见/可滚到，不被 IME 或底部导航栏遮住。<br>② 设置仍保持 720dp 上限，粘贴区不被拉宽到不可读。<br>③ 旋转不丢 URL、不关闭展开状态、不重启 Activity。 | E3 E7 E8 E9 E6 | notCovered |
| UI-18 | 折叠/平板 | C6/C7 | 外屏展开粘贴区并输入 URL → 展开内屏 → 折回外屏 | ① 展开状态与 URL 内容跨折叠保持；不出现两个粘贴框。<br>② 内屏上字段/错误文案/按钮布局正常，不被新宽度拉伸。<br>③ 折回后仍可提交；返回栈与焦点合理。 | E3 E4 E8 E9 E6 | notCovered |

### 5.4 PDF 控件

PDF 阅读器为全屏层（`MainScreen.kt`）。顶栏含返回、标题、双语切换、双页、分屏笔记、夜间反色、更多；底栏含页码与滑杆（`PdfViewerScreen.kt`）。双页与分屏只在 expanded（≥840dp）出现。

| ID | 维度 | 配置/前置 | 步骤（摘要） | 预期（逐项判定） | 证据字段 | 状态 |
|---|---|---|---|---|---|---|
| UI-19 | TalkBack | C1；已缓存的 ≥10 页 PDF；一条含笔记/批注的 PDF | 打开 PDF → 遍历顶栏所有按钮 → 遍历页面 → 遍历底栏页码/滑杆 → 单击页面隐藏控件 → 尝试用 TalkBack 恢复控件 → 尝试缩放 → 返回 | ① 返回、双语、双页、分屏、夜间反色、更多均有名称与角色（`PdfViewerScreen.kt`）。<br>② 页面图像朗读「第 N 页」；未渲染页朗读「第 N 页，正在加载」（`PdfViewerScreen.kt`）；底栏滑杆朗读「页码导航」与当前/总页，并可用「上一页/下一页」无障碍动作。<br>③ 单击隐藏控件后，TalkBack 仍能把工具栏找回来；若不能，记 `fail` 或限制（F4）。<br>④ 双指缩放与 TalkBack 双指滚动冲突时，是否存在替代缩放路径；若无，记限制（F4）。<br>⑤ 返回退出阅读器回到详情，焦点回到进入前的条目；无焦点陷阱。<br>⑥ 双页/分屏按钮用 Tab/Button + `selected` 暴露状态（`PdfAccessibilityContractTest` 契约）；真机若不朗读选中状态，记 `fail`。 | E3 E4 E5 E6 | notCovered |
| UI-20 | 200% 字体 | C2；同上 PDF | `font_scale=2.0` → 打开 PDF → 顶栏标题/更多菜单 → 底栏页码/滑杆 → 分屏标签/笔记 chip → 制造一次打开失败看错误卡 → 恢复 1.0 | ① 标题按 1 行省略但不压住图标；顶栏按钮不重叠、不被裁切。<br>② 底栏页码、百分比、重置缩放完整可见；滑杆可操作。<br>③ 更多菜单各项完整；分屏标签「笔记 75」「批注 N」与 chip 不被裁切。<br>④ 错误卡的标题、说明、重试/外部打开按钮全部可见；若在 2x 或横屏被裁切，记 `fail`（F8 无滚动）。<br>⑤ 恢复 1.0 后正常，无崩溃。 | E3 E8 E6 | notCovered |
| UI-21 | 手势/三键 | C4；已缓存 PDF | 两种导航各一轮：打开 PDF → 左右边缘滑动 → 返回 → 切换附件 → 再返回 | ① 左右边缘滑动不翻页、不拉出抽屉、不误触系统返回。<br>② 返回键关闭 PDF 而不是退出 App（`MainScreen.kt`）；三键与手势一致。<br>③ 底栏位于导航栏之上，页码/滑杆不被系统手势条遮挡（`PdfViewerScreen.kt`）。<br>④ 关闭后回到详情，页码已保存，详情显示「继续读 · 第 N 页」。 | E3 E4 E8 E9 E6 | notCovered |
| UI-22 | 横屏 | C5；手机与平板 | 手机竖屏打开 PDF 第 5 页 → 旋转横屏 → 看顶/底栏与页面 → 旋转回竖屏；平板横屏开双页 | ① 手机横屏仍为单页、无分屏/双页；顶栏按窄宽度把低频操作收进更多菜单（`PdfReaderLogic.kt`）。<br>② 页面不被顶栏/底栏遮住；首末页可用（测量式 padding，`PdfViewerScreen.kt`）。<br>③ 旋转后页码保持在第 5 页；不重启 Activity、不回到第 1 页。<br>④ 平板横屏可开双页对开与分屏笔记；布局不重叠。 | E3 E8 E9 E6 E12 | notCovered |
| UI-23 | 折叠/平板 | C6/C7；PDF 第 5 页 | 外屏打开 PDF → 展开内屏 → 开双页 → 开分屏笔记 → 折回外屏 → 再展开 | ① 外屏单页；内屏出现双页与分屏入口（仅 expanded）。<br>② 分屏为左 PDF 58% / 右笔记 42%，无半截面板；关闭分屏按钮可用。<br>③ 折回外屏后 PDF 不关闭、页码保持（单页索引与双页 row 的换算按切换前的 row 计算，不重复换算）；分屏笔记与双页模式都只被挂起、再次展开时恢复（`isTwoPageSpread`/`showSplitNotes` 是 saveable，`effectiveTwoPageSpread` 只决定当前帧）；记录实际行为。<br>④ 折叠/展开不重启 App、不重新下载、不丢当前附件。 | E3 E4 E8 E9 E12 E6 | notCovered |
| UI-24 | 低内存 | C8；debug；已缓存 ≥10 页 PDF | 打开 PDF 到第 10 页 → `RUNNING_LOW` → `RUNNING_CRITICAL` → 滚动/缩放 → HOME → `am kill` → 冷启动 → 从详情重开 PDF | ① 两次 trim 后不崩溃/ANR；页面可继续滚动，缓存被裁剪后可重渲染（`PdfViewerScreen.kt:382-418`）。<br>② 进程被杀后从列表/详情冷启动，阅读器不自动恢复（阅读器状态在 ViewModel，不在 SavedStateHandle）；详情应显示「继续读 · 第 10 页」。<br>③ `lastReadPage` 与 UI 页码一致（ 有 450ms 防抖，`MainViewModel.kt` 写入）；DB 值与 UI 一致。<br>④ crash buffer 无 token/Key/路径泄漏；`largeHeap="true"`（`AndroidManifest.xml`）不掩盖真实 OOM。 | E3 E6 E10 E12 | notCovered |

### 5.5 75 条笔记

夹具：一条恰好 75 条子笔记的文献（下称 `ITEM_75_NOTES`），另带 1 个 PDF。详情页默认只显示 6 条（`NOTE_PREVIEW_LIMIT=6`，`ItemDetailPane.kt`），其余通过「展开其余 69 条笔记」出现（`strings.xml`、`ItemDetailPane.kt`）；「全部展开」会把 75 条全部放入列表并展开。PDF 分屏只读摘要，不预读正文（`MainViewModel.kt`、`PdfSplitNoteBodyController.kt`）。

| ID | 维度 | 配置/前置 | 步骤（摘要） | 预期（逐项判定） | 证据字段 | 状态 |
|---|---|---|---|---|---|---|
| UI-25 | TalkBack | C1；`ITEM_75_NOTES` 已同步 | 打开条目 → 遍历顶部锚点「笔记 75」→ 笔记区标题/「全部展开」→ 前 6 条卡片 →「展开其余 69 条笔记」→ 全部展开 → 打开一条全屏笔记 → 在 expanded 屏打开 PDF 分屏 | ① 锚点读出「笔记 75」；笔记区标题与计数至少按顺序读出「笔记」「75」，不把计数读成无关元素；「展开其余 69 条笔记」数字正确（75−6）。<br>② 每张卡片朗读标题、更新时间、「展开预览/收起」、「全屏」；展开后正文可读。<br>③ 「全部展开」后动作变为「全部收起」，75 条均可逐条到达，无焦点陷阱。<br>④ 全屏笔记可读正文、返回焦点回到原卡片。<br>⑤ 分屏标签「笔记 75」「批注 N」可读；75 个 chip 可横向滚动并逐个朗读；切换 chip 不自动朗读整篇正文（仅摘要）。 | E3 E4 E5 E6 E12 | notCovered |
| UI-26 | 200% 字体 | C2；`ITEM_75_NOTES` | `font_scale=2.0` → 打开条目 → 全部展开 → 快速滚到底 → 打开全屏笔记 → PDF 分屏看 75 个 chip → 恢复 1.0 | ① 锚点、标题计数、「全部展开」、卡片标题与两个动作按钮不重叠、不裁切。<br>② 12 行预览变高后，卡片动作仍可点；「展开其余 69 条笔记」不被挤出。<br>③ 75 个 chip 在 2x 下仍可横向滚动，标签不被裁成空白。<br>④ 全部展开 + 快速滚动不 ANR、不 OOM、不出现长时间白屏；记录 `gfxinfo` jank。 | E3 E8 E6 E11 | notCovered |
| UI-27 | 横屏 | C5/C7；`ITEM_75_NOTES` | 手机竖屏打开条目滚到第 20 条 → 旋转横屏（Medium 双栏）→ 点锚点跳笔记 → 旋转回竖屏；平板 expanded 重复 | ① 横屏 Medium 下详情独立滚动，列表不被压到不可用（`MainScreen.kt`）。<br>② 锚点跳转落到「笔记」标题（`ItemDetailPane.kt`），不落到错位卡片。<br>③ 旋转后详情滚动位置、已展开状态保持（`MainScreen.kt` 的根级 LazyListState + `configChanges`）。<br>④ 平板 expanded 下三栏并存，详情不被侧栏/列表遮挡。 | E3 E8 E9 E6 E12 | notCovered |
| UI-28 | 折叠/平板 | C6/C7；`ITEM_75_NOTES` + PDF | 外屏滚动到第 30 条 → 展开内屏 → 打开 PDF 分屏 → 依次点 75 个 chip 中的 5 个 → 只展开其中 1 条 → 折回外屏 → 再展开 | ① 选中条目、详情滚动位置跨折叠保持（`SaveableStateProvider`，`MainScreen.kt`）。<br>② 分屏只在 expanded 出现（`PdfViewerScreen.kt`）；75 个 chip 只显示摘要，切换不触发「正在加载笔记…」风暴；只有点「展开正文」才读 1 条（`PdfSplitNoteBodyController.kt`）。<br>③ 折回外屏分屏隐藏但不关闭 PDF；再展开恢复分屏。<br>④ 不重启、不重新下载、不把 75 条正文一次性载入。 | E3 E4 E8 E9 E12 E6 | notCovered |
| UI-29 | 低内存 | C8；debug；`ITEM_75_NOTES` + PDF | 打开条目 → 全部展开 → 快速滚到底 → `RUNNING_LOW` → 打开 PDF 分屏 → 选 chip/展开 1 条 → HOME → `am kill` → 冷启动 | ① 全部展开 + 快速滚动不 OOM/ANR；trim 后界面可恢复，笔记正文最多只保留 1 条（分屏控制器契约）。<br>② 进程死亡后回到列表，不自动恢复 75 条展开态；重新进入条目仍能读到 75 条摘要。<br>③ 阅读进度与 `lastReadPage` 保留（若此前打开过 PDF）；DB 与 UI 一致。<br>④ crash buffer 与 logcat 无笔记正文、Key、token。 | E3 E6 E10 E11 E12 | notCovered |

### 5.6 2026-12-04 增补：本轮新增/修复项的 UI 回归（11 条）

> 这一节对应 `docs/device-matrix.md` §4.2 的 REG-01–REG-11，只列**界面可见结果**；数据层契约与源码行号见该节。状态列本轮一律 `notCovered`，没有任何一条执行过。

| ID | 维度 | 配置/前置 | 步骤（摘要） | 预期（逐项判定） | 证据字段 | 状态 |
|---|---|---|---|---|---|---|
| UI-30（REG-01） | 交互/数据 | C7 或 C1；`ITEM_MULTI_PDF`：≥2 个 PDF，B 含批注，另 1 条批注父附件已删除/非 PDF | 详情点 B 批注「定位」→ 阅读器停在 A 时从分屏批注点 B 的卡片 → 点父附件缺失的批注 → 在 B 内点 B 的批注 | ① 详情卡与分屏都按 `parentAttachmentKey` 解析，B 在正确页打开，不退到 A/第一份 PDF。<br>② 跨附件先切换再跳绝对页；同附件只本地跳，不重启阅读器。<br>③ 父附件缺失/删除/非 PDF 时「定位」禁用或提示「批注所属 PDF 不可用」，不打开任何 PDF。<br>④ 同名不同 key 的 PDF 不得被选中；切换后标题/页码/批注不串。 | E3 E4 E6 | notCovered |
| UI-31（REG-02） | 交互/状态 | C7 或 C1；同库两条已同步文献 A、B，B 详情查询可被放慢（大笔记量/冷启动） | 选中 A 等加载完成 → 点 B → B 未加载完时立刻点已读开关、PDF 按钮、批注「定位」→ 快速 A→B→A | ① B 位置显示「正在加载所选文献…」与「上一篇文献的操作已停用」，不显示 A 的标题/笔记/批注/按钮。<br>② 旧 A 的已读切换、PDF 打开、批注定位被拒绝并提示「正在加载所选文献，请稍后再试」；不写 A 的已读、不打开 A 的 PDF。<br>③ B 加载完成后只显示 B；切回 A 只显示 A，不串数据。<br>④ 不崩溃、不闪回旧详情。 | E3 E4 E6 E9 | notCovered |
| UI-32（REG-03） | 交互/状态 | C7 或 C1；`ITEM_SLOW_SWITCH`：A/B/C 三个 PDF，B 足够大或网络受限 | 打开 A → 切 B → 立刻切 C → 看覆盖层；重来，B 切换中点「取消」→ 再切 C；让 B 下载晚到；关闭阅读器再打开 | ① 覆盖层只显示 C 的目标与进度；A/B 的晚到进度不出现、不清除 C。<br>② 取消 B 后其下载停止、状态清空，再切 C 正常；B 晚到不提交会话。<br>③ 重试 B 是新尝试；A 页码按会话保存，B 打开自己的 `lastReadPage`（仅已证明双语配对才传页）。<br>④ 关闭阅读器后晚到结果不复活旧会话；无崩溃。 | E3 E4 E6 E9 | notCovered |
| UI-33（REG-04） | 权限/状态 | C2 或 C5；`FOLDER_REVOKE`：API 29+，可撤销 SAF 授权/卸载提供方/移除存储 | 选择本地文件夹并确认「已连接」→ 撤销授权/卸载提供方/移除存储 → 回设置看状态 → 打开 PDF → 再选一个不可查询目录 | ① 状态为警告「读取权限已失效」或「当前无法访问」，绝不显示「已连接」/「已授权读取文件夹」。<br>② 保留原来的 PDF 来源；snackbar 有「重新选择」入口；不把坏路径写入设置。<br>③ 打开 PDF 走可恢复错误或原来源，不对坏本地源发 Graph 请求（logcat/错误文案佐证）。<br>④ 探测中显示「正在检查文件夹权限…」，不得乐观显示已连接。 | E3 E6 E8 | notCovered |
| UI-34（REG-05） | 状态/数据 | C2 或 C5；debug；已缓存 PDF + 本地镜像夹具；可用 `run-as` 制造陈旧指针 | 缓存 PDF 确认「已离线」→ 删除/清空/改名缓存文件 → 回列表、详情、「已缓存离线」筛选 → 打开 PDF → 构造 `.part`/隐藏/跨 key/错误名指针 → 删除镜像文件后再打开 | ① 删除/清空/改名后「已离线」徽标与筛选结果消失，详情不再声称离线。<br>② 打开时重新下载或提示来源，不显示空白页或“已缓存”。<br>③ `.part`、隐藏文件、其他 key、错误文件名都不算离线；DB 陈旧指针被清除。<br>④ 本地镜像缺失/空文件/根路径是普通文件时给可恢复错误，不偷偷回退 OneDrive（logcat 无 Graph 请求）。 | E3 E6 E12 | notCovered |
| UI-35（REG-06） | 交互/文案 | C5 或 C7；`ITEM_STEM_MATCH`：期望 `Paper.pdf`，夹具可替换候选名 | 仅放 `Paper_v2.pdf` → 打开 PDF；换 `Paper_补充材料.pdf`、`Papers.pdf`、`Paper2.pdf` 重复；再放 `Paper.pdf` + 很大的 `Paper_v2.pdf`；本地镜像重复 | ① 只有词干包含的相似名时拒绝自动选择，snackbar 列出真实候选文件名。<br>② 文件大小不改变拒绝；精确名优先于更大的相似名。<br>③ `Paper .pdf`（仅格式差异）、大小写差异、NFC 等价名可选；不同后缀不算相似；多个等价候选记歧义。<br>④ 不打开错误 PDF，不显示该 PDF 的页数/批注。 | E3 E6 | notCovered |
| UI-36（REG-07） | TalkBack | C1 或 C7；≥10 页 PDF、含批注与笔记；≥840dp 可开分屏 | 打开 PDF → 焦点到未渲染页 → 底栏页码/滑杆/前后页 → 原始/双语胶囊 → 分屏标签与批注 chip → 双页/分屏开关（内联与更多）→ 触发切换覆盖层 → 关闭阅读器 → 打开/关闭全屏笔记 | ① 未渲染页朗读「第 N 页，正在加载」；已渲染页「第 N 页」；正文仍为位图（已知限制）。<br>② 滑杆朗读「页码导航」+ 当前/总页，有「上一页」「下一页」无障碍动作，前后页按钮 ≥48dp。<br>③ 原始/双语胶囊、分屏标签/chip 是 Tab 且朗读选中；阅读器与详情 PDF 选择器朗读当前附件；双页/分屏开关在工具栏与更多菜单都朗读选中状态。<br>④ 切换覆盖层为 polite live region，取消按钮 48dp 且朗读为按钮。<br>⑤ 关闭阅读器焦点回到触发条目；全屏笔记仍开着时 PDF 焦点返回不抢占。 | E3 E4 E5 E6 | notCovered |
| UI-37（REG-08） | 布局/窗口 | C7 或 `WIN_839_840`；能把可用宽度调到 839/840/900/1001/1002/1280dp | 逐档调宽并记录 `wm size`、`wm density`、换算 dp → 看分栏与详情宽 → 尝试展开/收起侧栏 | ① 839dp 两栏：列表 360dp、详情 478dp；840dp 仍两栏、详情 479dp，不得骤降为约 294dp 三栏。<br>② 840–1001dp 侧栏仅抽屉，不显示内联展开；1001dp 收起侧栏详情 640dp 但不可内联展开；1002dp 侧栏展开时三栏 252/348/400dp。<br>③ 三栏 + 两个 1dp 分隔线等于窗口宽，详情 ≥400dp，无重叠/裁切。<br>④ 详情 ≤359dp 或 200% 字体时标题/动作行换行，不挤压按钮。 | E3 E8 E9 | notCovered |
| UI-38（REG-09） | 状态/折叠 | C7/C6；PDF + 至少 3 条笔记（优先 75 条），窗口 ≥840dp | 开分屏笔记 → 选第 2 条 → 折回/展开或旋转 → 同步重发笔记列表 → Zotero 删除所选笔记并同步 → 开双页 → 开分屏 → 关分屏 → 折到 <840dp → 再展开 → 单页第 10 行开双页再关 | ① 重绘/折叠/重发后仍选中第 2 条，不回到第一条；选择按条目+附件隔离。<br>② 删除的笔记回退当前第一条，不显示幽灵选中。<br>③ 双页选择跨折叠保留，窄窗/分屏仅暂停，关闭分屏或展开后恢复；打开分屏不丢双页选择。<br>④ 单页 row 10（第 11 页）切双页落在 row 5（第 11–12 页），切回落在 row 20（第 21 页）。<br>⑤ 分屏 58/42，无半截面板。 | E3 E4 E8 E9 E12 | notCovered |
| UI-39（REG-10） | 200% 字体 | C2；debug；`font_scale=2.0`；360dp 手机与 400dp 三栏详情 | 详情顶栏 → 设置「配置备份」卡片与导出/导入对话框 → 清凭据/清全部数据对话框 → PDF 未渲染页/底栏/分屏标签 → 打开一条笔记（WebView）→ 恢复 1.0 | ① 详情顶栏在 360dp/400dp + 2x 走换行分支：返回、已读、PDF 动作不重叠、不裁切。<br>② 配置备份对话框可滚动，两个密码框、错误文案、确认/取消按钮都可达；不被 IME/屏幕挤出。<br>③ 清凭据/清全部数据长文案可滚动（≤320dp 容器），危险按钮仍可见。<br>④ PDF 页码/滑杆/标签不被裁切；笔记 WebView 文字随系统字体放大（约 200%），不横向溢出。<br>⑤ 恢复 1.0 后正常，无崩溃。 | E3 E6 E7 E8 | notCovered |
| UI-40（REG-11） | 备份/SAF | C5 或 C7；debug；SAF 文件；可卸载/「清除全部数据」；`BACKUP_ROUNDTRIP` 含可篡改副本 | 设置 → 配置备份：短密码/两次不一致/取消保存/有效导出 → 主机检查文件 → 卸载重装或清数据 → 错密码/篡改/别的应用/超大/有效文件导入 → 验证 Key、Client ID、路径、偏好；首次 OneDrive 调用；同步中/Key 验证中/登录中再导入；不同 Zotero 账号备份导入（先取消、再确认）；已退出 OneDrive 的备份导入 | ① 导出仅接受 ≥8 位且两次一致；取消 SAF 不写文件；默认文件名为 `zoterood-backup-<yyyyMMdd-HHmm>.zoterood`、MIME 为 `application/octet-stream`；文件为 PBKDF2-HMAC-SHA256 + AES-256-GCM 加密容器，`strings` 看不到 API Key/refresh/access token 明文。<br>② 错密码/篡改提示「密码不正确，或备份文件已损坏」；别的应用/超大/空文件被拒绝且不覆盖配置。<br>③ 正确导入恢复 Key、Client ID、云端路径、刷新令牌与偏好，旧 access token 不恢复；文库/PDF 不被备份恢复。<br>④ 本地文件夹授权不随备份恢复，需重新选择；`allowBackup=false` 下卸载/清数据后只有该备份能恢复 Key/token；导入时同步/Key 验证/OneDrive 登录进行中给出可读阻止信息。<br>⑤ 导入另一个 Zotero 账号的备份时先弹确认（标题「备份属于另一个 Zotero 账号」，写明两个账号、会清除的本地数据、已读标记与阅读位置无法恢复、将恢复的内容）；取消提示「已取消导入：没有恢复任何配置，本地数据未改动」且不改任何内容；点「清除并导入」后才清旧文库/缓存，结果提示写明已切换账号、已清除、需重新同步。已退出 OneDrive 的备份不覆盖现有登录。<br>⑥ 路径含 `..`、反斜杠或空路径的备份被拒绝。 | E3 E6 E12 E14 | notCovered |

### 5.7 2026-12-04 体检后增补：换 Zotero 账号的确认（1 条）

> 对应 `docs/device-matrix.md` §4.3 的 `REG-12`。此前换账号会直接清除本地数据、没有任何确认；体检修复后先弹窗。状态 `notCovered`：弹窗、取消与结果提示在真机上的表现没有任何观察。

| ID | 维度 | 配置/前置 | 步骤（摘要） | 预期（逐项判定） | 证据字段 | 状态 |
|---|---|---|---|---|---|---|
| UI-41（REG-12） | 交互/文案 | C5 或 C7；debug；`SECOND_ZOTERO_ACCOUNT`：账号 A 已同步并有已读标记、阅读位置、已缓存 PDF；账号 B 的只读 Key 与 B 导出的加密备份 | 设置 → Zotero Key：粘贴 B 的 Key → 验证并保存 → 确认弹窗（读正文、用 TalkBack 听按钮）→ 取消 → 再粘贴并「清除并切换」→ 看按钮与结果提示 → 「立即同步」→ 配置备份导入 B 的备份 → 再换回 A 的 Key：弹窗打开时按 Home 再回来、按返回键；有 C2 时在 200% 字体下重看弹窗 | ① 弹窗标题「新 Key 属于另一个 Zotero 账号」；正文一次读全两个账号（用户名 + ID）、会清除的「本地文库、已读标记、阅读位置和已下载 PDF」、「已读标记与阅读位置只保存在本机，清除后无法恢复」；没有「不会被删除」「未被修改」这类相反的承诺。<br>② 「清除并切换」「取消」都可点；取消永远可用，不被任何进行中的状态禁用；TalkBack 把两个按钮朗读为按钮，正文可滚动读全。<br>③ 取消后提示「已取消更换 Zotero Key：仍使用原来的账号，本地数据未改动」；设置页账号仍是 A。<br>④ 确认后弹窗消失，Key 按钮显示「正在切换账号…」且不可再点；完成后提示以「Zotero 已连接：B ·」开头，并写明「已切换到另一个 Zotero 账号」「…已清除」「请点「立即同步」重新同步（已读标记与阅读位置无法恢复）」。<br>⑤ 详情回到无选中状态、阅读器关闭、离线缓存任务卡片消失；列表为空，「已缓存离线」计数为 0。<br>⑥ 同步后列表只显示 B 的条目；再导入 B 的备份不弹确认，结果提示含「本地文库、已读标记与阅读位置未被修改」。<br>⑦ 弹窗打开时切后台再回来仍在；返回键与点弹窗外都等于取消。<br>⑧ 200% 字体下正文可滚动、两个按钮不被裁切、不被屏幕底边挤出。 | E3 E4 E5 E6 E12 E14 | notCovered |

### 5.8 2026-12-05 增补：英文界面（10 条）

> 这一节检查英文系统语言下的界面；英文资源在 `app/src/main/res/values-en/`，中文默认资源在 `app/src/main/res/values/`。全部条目**未执行**：没有英文系统的真机/模拟器，也没有运行 Gradle 或 JVM 测试；英文排版、系统语言切换与通知渠道语言行为均**未在真机验证**。状态列一律 `notCovered`。

| ID | 维度 | 配置/前置 | 步骤（摘要） | 预期（逐项判定） | 证据字段 | 状态 |
|---|---|---|---|---|---|---|
| UI-42 | 英文/布局 | C2；英文系统；360dp 手机；`font_scale=1.0`；干净安装 | 冷启动 → 首启引导卡从上滚到底 → 依次看标题、步骤说明、两条可选路径、帮助折叠行 | ① `guide_title`（37 字符）换行后不压住 `Required` 胶囊，胶囊文字完整（`FirstRunGuideCard.kt:176-181,546-562`；`values-en/strings.xml:24`）。<br>② 三条路径正文（最长 `first_run_path_onedrive_body` 330 字符）完整换行，卡片可滚到免责声明与页脚（`FirstRunGuideCard.kt:137-143,317-423`；`values-en/strings.xml:30-35`）。<br>③ `Paste API key` 与 `How to get an API key ↗` 在 FlowRow 内换行，不挤出卡片（`FirstRunGuideCard.kt:224-251`）。<br>④ 路径动作 `Choose or change folder`、`Sign in to OneDrive` 单行不裁切（`values-en/strings_sidebar.xml:28-30`）。<br>⑤ `Prerequisite · After you tap · If it fails` 若换行，展开箭头不被挤到下一行或裁掉（`FirstRunGuideCard.kt:600-619`；`values-en/strings_sidebar.xml:22-23`）。 | E3 E8 E6 | notCovered |
| UI-43 | 英文/200% 字体 | C2；英文系统；360dp；`font_scale=2.0`；干净安装 | 冷启动 → 看列表顶栏搜索 → 切换 `Cached offline`/`Recently read` 空态 → 未选中条目看详情空态 → 横屏重复 → 恢复 1.0 | ① `Search titles, authors, tags…` 占一行，省略号不把输入区挤没（`ItemListPane.kt:463-475`）。<br>② 列表空态标题/副标题（80 字符 `sidebar_ui_copy_empty_search_subtitle_generic`）竖屏完整；空态现在可滚动（`BoxWithConstraints` + `verticalScroll` + `heightIn(min = maxHeight)`），横屏 360dp 高可滚到底、不被上下裁切，内容放得下时仍垂直居中（`ItemListPane.kt:1381-1423`；`values-en/strings_sidebar.xml:85-86,105-110`）。<br>③ 详情空态 `Finish the "Required" connection on the left first`（52 字符）与副标题（150 字符）同样可滚动而不是上下裁切；1x 中文外观不变（`ItemDetailPane.kt:2549-2612`；`values-en/strings_reader.xml:197-200`）。<br>④ 引导卡在 2x 下仍可滚到底，标题 4 行不压按钮。 | E3 E8 E6 | notCovered |
| UI-44 | 英文/折叠 | C6/C7；英文系统；252dp 内联侧栏；`font_scale=2.0` | 展开内屏侧栏 → 五个导航项逐个看 → Tags 段 `Manual + automatic` → 滚到底看上次同步 | ① `Recently read`/`Cached offline` 在 252dp + 2x 下允许用第二行（`maxLines=2`），不再以单行省略号截断或出现半个单词被硬裁；中文仍单行（`LibrarySidebar.kt:515-521`；`MainScreen.kt:147`；`values-en/strings_sidebar.xml:182-183`）。<br>② `Manual + automatic` 分段在 2x 下可读，不把 `Tags` 段标题挤出屏幕（`LibrarySidebar.kt:667-696,279-292`）。<br>③ 底部 `Last sync · Today 14:30` 省略后仍能看出日期（`LibrarySidebar.kt:877-883`）；上次同步不在今天、也不在今年之外时，日期写作 `Mar 5`（资源 `sidebar_ui_copy_relative_month_day` 是日期模式 `MMM d`），不是会被读反的 `3/5`。<br>④ 同步中 headline `Re-fetching the entire library · 1,234 / 5,678 processed` 单行省略，不覆盖状态点（`LibrarySidebar.kt:432-445`；`values-en/strings_sidebar.xml:148`）。 | E3 E8 E6 | notCovered |
| UI-45 | 英文/布局 | C7 或 C5；英文系统；三栏详情宽 400dp（1002dp 窗口）；1x 与 2x | 选中一条含 2 个 PDF、已读到第 12 页的文献 → 看详情顶栏 → 点已读与 PDF 动作 → 2x 再看 | ① 400dp/1x 的非换行分支行高至少 58dp，「已读」开关的标签换行时整行随内容增高（`heightIn(min = 58.dp)`），`Mark as unread` 与 `Continue reading · Page 12` 不重叠，PDF 动作不被上下切边（`ItemDetailPane.kt:1102-1113`；`values-en/strings_reader.xml:144-148`）。单 PDF 动作标签本轮加了单行省略（`ItemDetailPane.kt:966`），被挤时省略而不是换行。<br>② 2x 时 `detailRowsMustWrap` 生效，已读与 PDF 动作各占一行（`MainScreen.kt:179-182`）。<br>③ 返回、已读、PDF 三个可点区域均 ≥48dp。 | E3 E8 E6 | notCovered |
| UI-46 | 英文/文案 | C7；英文系统；400dp/478dp 详情；1x 与 2x | 打开含笔记与批注的文献 → Notes 节标题/副标题 → 笔记卡头部两动作 → 一条批注卡 → 制造一次下载失败看详情错误条 | ① `reader_item_detail_notes_subtitle`（71 字符）在 400/478dp 不再内联，改在标题行下方完整换行，`Tap a title to preview it` 与 `Full screen` 都可见；更宽时仍单行内联（`ItemDetailPane.kt:2312-2476`，判定 `detailSectionHeaderFitsInline` 在 `:2462-2476`；`values-en/strings_reader.xml:143`）。<br>② 笔记卡的两个动作用流式布局（`ItemDetailPane.kt` 的 `EmbeddedNoteCard`）：同一行放不下时 `Full screen` 落到 `Expand preview` 下一行，标题保持可读，胶囊不变成多行窄柱。<br>③ 批注卡 `Highlight`/`Underline` + `Locate` 在 400dp/2x 下不重叠，`Locate` 不被裁（`ItemDetailPane.kt:2215-2271`）。<br>④ 元数据 `Published in`/`Publisher` 在 42–76dp 标签列内不压住值（`ItemDetailPane.kt:1228,1258`；`values-en/strings_reader.xml:151-152`）。<br>⑤ 下载失败 `Details: …` 不再限制两行，长错误（171–310 字符）整段换行，末尾的恢复建议可读到；卡片可随详情列表滚动（`ItemDetailPane.kt:1866-1878`；`values-en/strings_data_onedrive.xml:26,29,41,52,65`）。 | E3 E8 E6 | notCovered |
| UI-47 | 英文/布局 | C2；英文系统；360dp；1x 与 2x | 设置页从上滚到底：配置备份卡 → OneDrive 登录/保存路径 → 本地文件夹 → 缓存上限 5 段 → 安全姿态行 → Zotero 同步卡 | ① `Export encrypted backup`/`Import encrypted backup` 现在按实测标签宽度决定排布：360dp 英文放不下时整行竖排，竖排后 1x 单行、2x 最多两行（可用标签宽度约 246dp，`Export encrypted backup` 在 2x 约 288dp），按钮不互相挤压；中文仍并排（`SettingsScreen.kt:217-222,3631-3701`；`values-en/strings_settings.xml:254-255`）。<br>② `Sign in to OneDrive again` 与 `Save path` 用流式布局（`SettingsScreen.kt` 的 OneDrive 卡片）：同一行放不下时 `Save path` 落到第二行，两个按钮都完整可点；不得变成逐字竖排或不可见（`values-en/strings_settings.xml:122,124`）。<br>③ 缓存上限改为按实测最宽标签选每行段数（`cacheLimitColumnCount`，`SettingsScreen.kt:236-250,2053-2112`）：英文 `Unlimited` 在 2x 下减少每行段数，不再拆成两行/被圆角裁掉；中文仍 5 段（`values-en/strings_settings.xml:156`）。<br>④ `SecurityPostureRow` 值放不下时独占一行，`Has write access (a read-only key is recommended)` 不再被省略号吞掉 `read-only key is recommended`（`SettingsScreen.kt:260-264,3381-3435`）。<br>⑤ OneDrive 写权限胶囊放不下时独占一行，`Sign out` 留在账号名一行，不被挤走（`SettingsScreen.kt:280-284,1215-1328`；`values-en/strings_settings.xml:110`）。<br>⑥ `Re-fetch everything` 的提示在宽度 <280dp 或字体 ≥150% 时移到计数下方，否则按 0.55/0.45 分宽，左侧同步计数始终有宽度（`SettingsScreen.kt:294-295,1125-1198`；`values-en/strings.xml:58`）。 | E3 E8 E6 | notCovered |
| UI-48 | 英文/文案 | C2/C5；英文系统；360dp；2x；横屏 | 打开清全部数据对话框 → 换账号确认对话框 → 设置换 Key 成功/取消后的 Snackbar → PDF 来源提示 | ① 清全部数据与换账号对话框正文可滚动，两个按钮在 2x + 横屏仍在屏内（`SettingsScreen.kt:2539-2540,4005-4006`）。<br>② 换账号成功 Snackbar（填充后约 296–298 字符，`data_zotero_account_switch_key_saved_after_switch`）带关闭按钮、一直停留到用户关闭，不自动消失（`MainViewModel.kt` 的 `UiSnackbar.persistent`，`MainScreen.kt` 的 Snackbar 收集处）；确认「read statuses and reading positions can't be recovered」完整可读，点关闭后消失，读不到或不消失记 fail（`values-en/strings_data_zotero.xml:30`）。<br>③ 取消更换 Key 的 Snackbar（104 字符）同样检查（`values-en/strings_data_zotero.xml:23`）。<br>④ `pdf_source_prompt_text`（183 字符）正文现在包在可滚动 `Column` 里（`ItemDetailPane.kt:765-782`）；2x 横屏可滚动读完，两个按钮不随正文滚走、仍在屏内（`values-en/strings.xml:46`）。 | E3 E6 E8 | notCovered |
| UI-49 | 英文/200% 字体 | C2 英文系统 360dp；另用 C7 平板 840dp 复看顶栏 | 打开 480 页 PDF → 缩放到 125% 看底栏 → 2x 看页码与重置胶囊 → 开分屏看 Notes/Annotations 标签 → 制造 missing/corrupted 错误看错误卡 | ① 底栏 `Page 12 of 480` 与 `125% · Reset` 同行时页码不被挤到不可读；重置胶囊没有省略号，若被裁成 `125% · R` 记 fail（`PdfViewerScreen.kt:2402-2443`；`values-en/strings_reader.xml:88,96`）。<br>② 分屏标签 `Annotations 12` 在 840dp 分屏 + 2x 下不被省略号吃掉计数（`PdfViewerScreen.kt:2852-2871,3275-3304`；`values-en/strings_reader.xml:107-108`）。<br>③ 错误卡次级动作改为 `FlowRow`（`PdfViewerScreen.kt:2697-2706`）：`Retry` + `Open externally` 在 2x 360dp 下放不下时整块换到下一行，标签保持单行完整、`Open externally` 可点（`values-en/strings_reader.xml:103-104`）。<br>④ 840dp 平板 2x 顶栏按标题预算卸控件（`PdfReaderLogic.kt:846-877`；`PdfViewerScreen.kt:1660-1670,2062`）：标题至少保留 96dp×字体缩放；先去掉开关文字（图标与无障碍描述保留），再把双语胶囊移到第二行，仍不够才把开关与夜间反色收进「更多操作」。中文 1x/2x 布局不变（`values-en/strings_reader.xml:69,71,76`）。 | E3 E8 E6 | notCovered |
| UI-50 | 英文/通知 | C1/C2；英文系统；`font_scale=2.0`；通知权限允许 | 启动一次同步 → 下拉通知栏 → 锁屏 → 系统设置 → 应用 → 通知 → 看渠道名与说明 → 把系统语言切到中文再切回英文、再启动一次同步、复看渠道 | ① 通知标题 `Syncing your Zotero library` 在 200% 与锁屏下被系统截断的程度；正文 `%1$d / %2$d processed` 可读，折叠行被截断时可展开读完整进度（`BigTextStyle`，`SyncForegroundService.kt:131-132`；`values-en/strings.xml:15,17`）。<br>② 渠道名 `Library sync` 与说明 `Shows progress during the first sync or a manual sync` 在通知设置页不被截断（`SyncForegroundService.kt:169-181`；`values-en/strings.xml:15-16`）。<br>③ 渠道在每次同步启动前重新注册（`SyncForegroundService.kt:48-52,169-181`），同 id 会更新已存在渠道的名称/说明；把系统语言切到中文再切回英文后，下一次同步应把渠道名与说明刷新为英文，不再残留旧语言。若切换后不发起同步，渠道仍保持切换前的语言。 | E1 E3 E6 E13 | notCovered |
| UI-51 | 英文/TalkBack | C1；英文系统；TalkBack 开启 | 首屏、设置、详情、PDF 阅读器逐项聚焦：菜单/同步/设置/清除搜索、PDF 返回/双语/双页/分屏/夜间/更多、页码与滑杆、笔记卡「Full screen」 | ① 图标按钮朗读英文名称且与视觉一致：`Open menu`/`Sync`/`Settings`/`Clear search`（`ItemListPane.kt:424-431,499-502,519-523,676-680`；`values-en/strings_sidebar.xml:198-217`）。<br>② PDF 顶栏 `Back`、`Bilingual copy`、`Two-page`、`Notes & annotations split view`、`Turn on night inversion`、`More actions` 均可读（`values-en/strings_reader.xml:66-84`）。<br>③ 页面朗读 `Page 12`/`Page 12, loading`；滑杆 `Page navigation` + 当前页（`values-en/strings_reader.xml:63,66,97`）。<br>④ 笔记卡「Full screen」是否被重复朗读两次（icon 的 `reader_item_detail_fullscreen_note_a11y` 与可见文字并存）；记录实际朗读（`ItemDetailPane.kt:2069-2083`；`values-en/strings_reader.xml:191-192`）。 | E3 E4 E5 E6 | notCovered |

### 5.9 2026-12-06 增补：「修复与打磨」这一轮的行为改动（8 条）

> 这一节对应 2026-12-05「修复与打磨」这一轮改动的行为（`docs/quality-backlog.md` 的同名处理记录）。全部条目**未执行**：没有真机、模拟器或真实账号；这些行为目前只有 JVM 单元测试与源码契约测试覆盖。状态列一律 `notCovered`。

| ID | 维度 | 配置/前置 | 步骤（摘要） | 预期（逐项判定） | 证据字段 | 状态 |
|---|---|---|---|---|---|---|
| UI-52 | 同步/重试 | C2；已配置只读 Key 且成功同步过；可在同步中途断网 | 设置页点「重新拉取全部」→ 进度过一批后开飞行模式 → 看侧栏与设置页的错误条 → 点「重试」并恢复网络 → 再做一次：失败后 HOME、`am kill`、冷开、点「重试」→ 第三次：失败后改点普通同步，先让它成功，再让它失败一次 → 最后点列表错误条上的「放弃重拉」 | ① 失败后侧栏与设置页显示「重新拉取尚未完成…重试会从头开始」（`values/strings_data_zotero.xml:56-57`），不再说进度已保存。<br>② 「重试」是一次从头开始的全量重拉，计数从第一批重新开始；记录 `data/zotero/ZoteroSyncRepository.kt:761-784`、`ui/MainViewModel.kt:2875-2885`。<br>③ 进程被杀后重开，「重试」仍是全量（记录已落盘，`data/prefs/AppPreferences.kt:868`）。<br>④ 改点普通同步：按增量运行（只请求水位之后的变更，几秒内结束），不会卡住，也不会去续跑全量重拉；成功后错误条还在，文字变为「重新拉取尚未完成，重试会从头开始」（`values/strings_data_zotero.xml` 的 `data_zotero_sync_full_refetch_unfinished`），不再带原因和计数。<br>⑤ 未完成期间，列表的错误条上有「放弃重拉」和「重试」两个动作：消息占一行，动作在下一行靠右，「重试」在最后；英文 2x 下两个标签放不下时换行，不互相挤压。侧栏页脚与设置页仍只有「重试」。<br>⑥ 未完成期间让普通同步失败一次（再开飞行模式后点同步）：提示条与错误条写的都是「重新拉取尚未完成，重试会从头开始：<原因>」，不是「同步失败：<原因>」；两处的「重试」都从头重跑全量。<br>⑦ 点「放弃重拉」：错误条消失，提示「已放弃未完成的全量重拉；需要时可在设置里点「重新拉取全部」」。之后在断网状态点一次普通同步：提示回到「同步失败：<原因>」，错误条上只有「重试」，重试按增量运行。<br>⑧ 英文 `Re-fetching everything didn't finish. …`（`values-en/strings_data_zotero.xml:63-65`）与 `Discard re-fetch` 在 2x 下换行后可读全，恢复建议不被裁。 | E3 E6 E12 E13 | notCovered |
| UI-53 | 离线缓存 | 只选了本地文件夹、未配置 OneDrive；一个分组里 3 篇，其中 1 篇本地缺文件 | 侧栏在该分组上点「缓存此分组的 PDF」→ 看进度与结果提示 → 再在缓存中途打开其中一篇 | ① 不因未配置 OneDrive 而整批中止，逐篇处理（`data/onedrive/PdfCacheManager.kt:495-500`、`data/onedrive/OneDriveFileManager.kt:1360-1361`）。<br>② 结果提示里 2 篇成功、1 篇按单个附件计失败，原因是本地文件夹的失败类型。<br>③ 整批都没有可用文件时，提示说的是本地文件夹的原因，不是 OneDrive 登录。<br>④ 缓存中途正在阅读器里打开的那篇不会被缓存上限淘汰（`data/onedrive/OneDriveFileManager.kt:907-930`）。 | E3 E6 E12 E13 | notCovered |
| UI-54 | 列表/滚动 | C5、C6；分组、未读、标签里有内容 | 「全部文献」滚到中部 → 切到「未读」→ 切一个分组 → 改搜索词 → 清空搜索 → 改排序 → 旋转 → 折叠/展开 → 切换布局 | ① 切到另一个列表（筛选、标签、搜索词变化）时回到顶部。<br>② 同一个列表内旋转、折叠/展开、布局切换后保持原来的滚动位置，不跳回顶部。<br>③ 换排序同样回到顶部：同一个视图或分组换一种排序，列表从新排序的第一条开始（`ListQueryKey` 含排序方式，`ui/MainViewModel.kt:159-164`、`:181-190`、`ui/MainScreen.kt:323-327`）；再点一次当前排序不滚动。<br>④ 整个过程中没有一帧显示上一个列表的行。 | E3 E4 E8 E9 E13 | notCovered |
| UI-55 | PDF 打开 | C7；一条带批注的 PDF；网络受限或文件够大，下载可持续数秒 | 详情顶栏单 PDF 按钮点一下 → 下载中再连点两次 → 点卡片上的「取消下载」→ 立刻再点「阅读 PDF」→ 另做一次：下载中点一条批注的「定位」 | ① 下载期间顶栏按钮不可点并显示百分比，不从 0 字节重来（`ui/detail/ItemDetailPane.kt:897-945`、`ui/MainViewModel.kt:1852-1855`）。<br>② 取消后马上再点能立刻开始新的打开，没有被吞掉、没有无反馈（`ui/MainViewModel.kt:2489-2503`）。<br>③ 下载中点批注「定位」不重新下载，下载完成后落在批注所在页。<br>④ 多 PDF 的「选择 PDF」菜单里，下载中的那一行不可点（`ui/detail/ItemDetailPane.kt:1010-1014`）。 | E3 E4 E6 E12 E13 | notCovered |
| UI-56 | 详情面板 | debug 包；可让详情查询失败（`run-as` 破坏库文件或注入异常）；另需在桌面端删除一条已选中的文献后同步 | 选中一条文献让详情查询失败 → 看右栏 → 点「重试」→ 换一条再换回来 → 桌面端删除已选中的文献并同步 → 看右栏 | ① 查询失败时右栏显示失败面板和「重试」，不是一直加载；点「重试」能恢复（`ui/MainViewModel.kt:237-330`、`:1327-1338`）。<br>② 换选中项后详情正常，不卡在失败。<br>③ 文献已不在文库时显示「这篇文献已不在文库中」（`values/strings_reader.xml:198-199`），有返回列表的入口。<br>④ 失败与不存在两种面板都能随屏幕旋转保持，按钮不被裁。 | E3 E6 E8 E13 | notCovered |
| UI-57 | 清除全部数据 | debug 包；已同步、有缓存 PDF、已登录 OneDrive；可 `am kill` | 设置 →「清除全部数据」→ 确认后立刻 HOME → `am kill` → 冷启动 → 看提示与各处数据 → 再做一次：清除进行中旋转屏幕 | ① 冷启动后自动继续清除，结果提示「上次未完成的清除已继续完成…」（`values/strings_viewmodel.xml:125`）；文库、PDF 缓存、登录状态都为空（`sync/ClearAllDataController.kt:228`、`:93-172`）。<br>② 清除过程中离开设置页再回来，显示「正在清除本地数据…」，按钮不可重复触发。<br>③ 清除进行中界面旋转，不会出现一半旧数据一半新数据。<br>④ 「清除进度记录没能删除…」只在进度记录删不掉时出现（`values/strings_viewmodel.xml:126`）；构造不出时记 `blocked`，不得写成通过。 | E3 E6 E12 E13 | notCovered |
| UI-58 | PDF 落点/顶栏 | C7、C6；一条读过几页的 PDF、一条双语 PDF、另一条有自己阅读进度的 PDF | 打开 A 翻到第 N 页 → 返回 → 再打开 → 阅读器内「重新下载」→ 切到 B → 840dp + 2x 英文、双语 PDF 下载中看顶栏 | ① 全新打开 A 从第 N 页开始。<br>② Activity 重建或阅读器内「重新下载」后停在当前页，不跳回初始页（`ui/pdf/PdfReaderLogic.kt:731-735`、`ui/MainViewModel.kt:2213`、`:2245`）。<br>③ 切到 B 时从 B 自己的起始页开始，不沿用 A 的页码。<br>④ 840dp + 2x 英文、双语胶囊显示下载进度圈时，标题仍有至少 96dp×字体缩放的宽度，没有被胶囊挤没（`ui/pdf/PdfReaderLogic.kt:846-877`）。 | E3 E8 E12 E13 | notCovered |
| UI-59 | 缓存淘汰/本地副本 | 现有账号；缓存上限可调到小于一个分组的总大小；本地文件夹里放一篇与 Zotero MD5 不符的副本 | 调小缓存上限 → 缓存一个分组 → 看哪些被淘汰 → 打开 MD5 不符的那篇 → 再在没有 Zotero MD5、已有 OneDrive 副本的文献上放本地副本并打开 | ① 先被淘汰的是从未打开过的副本；「已缓存离线」里从未打开的排在最后，之间按条目修改时间倒序（`data/db/LibraryDao.kt:136`、`:747`）。<br>② MD5 不符时提示与 Zotero 记录的校验和不一致，现有副本不动，并有「重新选择文件夹」按钮（`data/onedrive/OneDriveFileManager.kt:292-300`）。<br>③ 没有 Zotero MD5 且缓存的副本来自 OneDrive 时，不被本地文件替换——这是已知取舍；「重新下载」的结果也不会被本地文件覆盖。<br>④ 全过程不崩溃，缓存占用数字与实际文件一致。 | E3 E6 E12 E13 | notCovered |
| UI-60 | 检查更新卡片 | 能访问 GitHub 的网络；要看到“有新版本”还需要一个已发布的正式 Release（可以是别的仓库） | 设置 → 滑到底部「版本与更新」→ 点「检查更新」→ 断网再点 → 点「打开发布页」→ 英文界面、200% 字体、折叠态再看卡片 | ① 卡片标题「版本与更新」，副标题写当前版本与版本号（`ui/settings/SettingsScreen.kt:2448-2473`）。<br>② 点「检查更新」之前，应用没有向 `api.github.com` 发过任何请求；点后按钮禁用并显示「正在检查更新…」，网络面板里恰好一次 GET。<br>③ 有新版本时显示「有新版本 X」，「打开发布页」打开该版本的发布页；已是最新时显示「已是最新版本（X）」。<br>④ 断网时点，显示「连不上 GitHub（…）」；此时「打开发布页」仍可点，打开发布列表。<br>⑤ 360dp + 200% 字体下两个按钮上下堆叠，文字不被截断。<br>⑥ 离开设置页再回来，上次的结果还在；杀进程重开后卡片没有状态行（结果不落盘） |

---

## 6. 执行命令模板（本轮全部未运行）

> 以下命令是取证模板。本轮宿主机 `command -v adb`、`aapt`、`zipalign` 均退出码 1，未执行任何一条设备命令。

### 6.1 设备与包

```bash
adb devices -l
adb shell getprop ro.product.manufacturer
adb shell getprop ro.product.model
adb shell getprop ro.build.version.sdk
adb shell getprop ro.build.version.release
adb shell getprop ro.build.fingerprint
adb shell getprop ro.product.cpu.abi
adb shell wm size
adb shell wm density
adb shell getconf PAGE_SIZE
adb shell settings get system font_scale
adb shell getprop persist.sys.locale
adb shell settings get secure navigation_mode
adb shell dumpsys package io.github.lionelsy.zoteroreader | grep -E 'versionName|versionCode|flags='
adb shell pm path io.github.lionelsy.zoteroreader
```

### 6.2 TalkBack

```bash
adb shell settings get secure enabled_accessibility_services
adb shell dumpsys accessibility | head -80
# 人工：设置 → 无障碍 → TalkBack 开启；用录屏记录焦点顺序
```

### 6.3 200% 字体

```bash
adb shell settings get system font_scale
adb shell settings put system font_scale 2.0
adb shell am force-stop io.github.lionelsy.zoteroreader
adb shell am start -W -n io.github.lionelsy.zoteroreader/.MainActivity
# 测完恢复
adb shell settings put system font_scale 1.0
adb shell am force-stop io.github.lionelsy.zoteroreader
adb shell am start -W -n io.github.lionelsy.zoteroreader/.MainActivity
```

### 6.4 IME

```bash
adb shell dumpsys input_method | grep -E 'mInputShown|mCurFocusedWindow|mImeWindowVis'
adb exec-out screencap -p > screen-ime.png
# 人工：点字段 → 截图 → 按一次返回 → 截图 → 再按返回 → 截图
```

### 6.5 导航模式

```bash
adb shell settings get secure navigation_mode
# 0=三键，1=双键，2=手势；切换后重新截图/录屏
```

### 6.6 横屏/旋转

```bash
adb shell settings put system accelerometer_rotation 0
adb shell settings put system user_rotation 1   # 横屏
adb shell dumpsys activity activities | grep -E 'mResumedActivity|Hist'
adb shell settings put system accelerometer_rotation 1
```

### 6.7 折叠/展开

```bash
adb shell wm size
adb shell dumpsys display | grep -E 'mDisplayId|DisplayDeviceInfo|state'
# 人工：外屏截图 → 展开 → 截图 → 折回 → 截图；记录 PID 是否变化
adb shell pidof io.github.lionelsy.zoteroreader
```

### 6.8 低内存

```bash
adb shell am send-trim-memory io.github.lionelsy.zoteroreader RUNNING_LOW
adb shell am send-trim-memory io.github.lionelsy.zoteroreader RUNNING_CRITICAL
adb shell dumpsys meminfo io.github.lionelsy.zoteroreader | head -40
adb shell input keyevent KEYCODE_HOME
adb shell am kill io.github.lionelsy.zoteroreader
adb shell am start -W -n io.github.lionelsy.zoteroreader/.MainActivity
```

### 6.9 启动与 75 条笔记性能

```bash
adb shell am start -W -n io.github.lionelsy.zoteroreader/.MainActivity
adb logcat -d | grep -i 'Fully drawn'
adb shell dumpsys gfxinfo io.github.lionelsy.zoteroreader framestats > gfxinfo.txt
```

### 6.10 数据核对（仅 debug）

```bash
# 只读导出，不修改 App 数据；导出后本地查询，原始文件不提交
adb exec-out run-as io.github.lionelsy.zoteroreader cat databases/zotero_od.db > /tmp/zoterood-readonly.db
sqlite3 -readonly /tmp/zoterood-readonly.db \
  "select key, lastReadPage, totalPages from attachments order by lastOpenedAt desc limit 10;"
sqlite3 -readonly /tmp/zoterood-readonly.db \
  "select count(*) from notes where parentItemKey='<ITEM_75_NOTES_KEY>';"
```

> 设备上可能没有 `sqlite3`；没有时改在宿主机对只读副本执行。rehearsal 包 `debuggable=false`，不能用 `run-as`，因此 75 条计数与 `lastReadPage` 核对优先用 debug；rehearsal 只做 UI 观察。

---

## 7. 维度覆盖对照

| 维度 | 检查项 | 数量 |
|---|---|---:|
| TalkBack | UI-01 首屏、UI-08 设置、UI-14 粘贴回调、UI-19 PDF 控件、UI-25 75 条笔记 | 5 |
| 200% 字体 | UI-02 首屏、UI-09 设置、UI-15 粘贴回调、UI-20 PDF 控件、UI-26 75 条笔记 | 5 |
| IME | UI-03 首屏搜索、UI-10 设置、UI-16 粘贴回调 | 3 |
| 手势/三键 | UI-04 首屏、UI-11 设置、UI-21 PDF 控件 | 3 |
| 横屏 | UI-05 首屏、UI-12 设置、UI-17 粘贴回调、UI-22 PDF 控件、UI-27 75 条笔记 | 5 |
| 折叠/平板 | UI-06 首屏、UI-13 设置、UI-18 粘贴回调、UI-23 PDF 控件、UI-28 75 条笔记 | 5 |
| 低内存 | UI-07 首屏与设置、UI-24 PDF 控件、UI-29 75 条笔记 | 3 |
| 2026-12-04 增补（跨维度） | UI-30 批注归属、UI-31 旧详情、UI-32 切换取消、UI-33 本地权限、UI-34 离线真实性、UI-35 词干相似名、UI-36 TalkBack PDF、UI-37 839/840dp、UI-38 分屏状态、UI-39 200% 字体新界面、UI-40 配置备份 | 11 |
| 2026-12-04 体检后增补（跨维度） | UI-41 换 Zotero 账号确认 | 1 |
| 2026-12-05 英文界面增补（跨维度） | UI-42 英文首屏布局、UI-43 英文 200% 字体、UI-44 英文折叠、UI-45 英文详情顶栏、UI-46 英文详情文案、UI-47 英文设置、UI-48 英文对话框/Snackbar、UI-49 英文 PDF、UI-50 英文通知、UI-51 英文 TalkBack | 10 |
| 2026-12-06「修复与打磨」行为增补（跨维度） | UI-52 全量重拉失败与重试、UI-53 仅本地文件夹的离线缓存、UI-54 列表切换回顶、UI-55 PDF 重复点击与取消、UI-56 详情失败与已不存在、UI-57 清除全部数据的续跑、UI-58 PDF 落点与顶栏预算、UI-59 缓存淘汰与本地副本校验 | 8 |
| 2026-12-07 增补（跨维度） | UI-60 检查更新卡片 | 1 |
| **合计** | 29 条原有 + 11 条 P06 增补 + 1 条体检后增补 + 10 条英文界面增补 + 8 条行为增补 + 1 条检查更新卡片 | **60** |

> 增补的 30 条不重复计入上面的 7 个维度，避免把同一场景算两次；它们的状态仍全部 `notCovered`。

---

## 8. 本轮实际做过的静态核对与源码级风险

### 8.1 实际执行（只读，不是设备结果）

> 2026-12-05 复核：`adb`/`aapt`/`zipalign` 在宿主上仍不可用（`command -v` 退出码 1）；APK 哈希/大小的原值因文件被覆盖或已不存在而删除；版本元数据与 SDK 配置各行按当前文件重读；“增补回归测试文件存在性”重跑仍为 12/12；其余各行是 2026-12-03/04 的记录，未重跑。

| 检查 | 命令/文件 | 实际结果 |
|---|---|---|
| `adb` 可用性（2026-12-04 复跑） | `command -v adb`；`command -v aapt`；`command -v zipalign` | 三个命令均退出码 1，无输出 |
| `aapt` 可用性 | `command -v aapt` | 退出码 1，无输出 |
| `zipalign` 可用性 | `command -v zipalign` | 退出码 1，无输出 |
| debug APK 哈希/大小（2026-12-03） | `shasum -a 256 app/build/outputs/apk/debug/app-debug.apk`；`wc -c` | 当时的值已被后续构建覆盖，无法复核，已删除 |
| rehearsal APK 哈希/大小（2026-12-03） | `shasum -a 256 dist/app-release-rehearsal.apk`；`wc -c` | 该文件已不存在（`dist/` 里没有 APK），无法复核，已删除 |
| debug 版本元数据（2026-12-05 重读） | `app/build/outputs/apk/debug/output-metadata.json` | `applicationId=io.github.lionelsy.zoteroreader`、`versionCode=2`、`versionName=1.0.1` |
| release 版本元数据（2026-12-05 重读） | `app/build/outputs/apk/release/output-metadata.json` | `applicationId=io.github.lionelsy.zoteroreader`、`versionCode=2`、`versionName=1.0.1` |
| SDK 配置 | `app/build.gradle.kts:74,78-79` | `compileSdk=35`、`minSdk=26`、`targetSdk=35` |
| 源码阅读 | 见文首“依据”列出的文件与行号 | 仅用于写预期与定位风险，不是设备证据 |
| 增补回归测试文件存在性（2026-12-04） | 对 12 个文件逐个 `test -f`：`AnnotationJumpOwnershipRegressionTest.kt`、`DetailSelectionKeyTest.kt`、`ReaderRequestCoordinatorTest.kt`、`ReaderRequestCancellationTest.kt`、`LocalMirrorGrantPolicyTest.kt`、`OfflineTruthTest.kt`、`OfflineCacheTruthRegressionTest.kt`、`StemSimilarityRefusalRegressionTest.kt`、`PdfAccessibilityContractTest.kt`、`AdaptiveLayoutPolicyTest.kt`、`PdfSplitPaneStateTest.kt`、`ConfigBackupTest.kt` | 12/12 存在，循环退出码 0；**只证明文件存在，未运行测试** |

**明确没有运行**：`adb install`、`adb shell am start`、`logcat`、`screencap`、`screenrecord`、`am send-trim-memory`、`am kill`；没有 Gradle/Docker；没有 `assembleDebug`/`assembleRelease`/`testDebugUnitTest`/androidTest；2026-12-04 增补的 12 个 JVM 测试文件也**没有运行**（文件存在不等于通过）；没有登录 Zotero/OneDrive；没有创建 `docs/device-evidence/` 目录；没有截图/录屏。

### 8.2 源码级风险（12 条；F1/F2/F5/F7/F9 已由源码契约修复但仍需真机确认，其余 `unconfirmed`；必须由 UI-01–UI-60 实测确认或排除）

| 编号 | 位置 | 风险 | 对应检查项 |
|---|---|---|---|
| F1（已修复待确认） | `ui/list/ItemListPane.kt:447,466-468` | 旧版搜索框没有可访问名称；当前源码已给「搜索标题、作者、标签」/「搜索笔记」语义，仍需真机确认 TalkBack 实际朗读文本与角色。 | UI-01 |
| F2（已修复待确认） | `ui/list/ItemListPane.kt`（顶栏与搜索框） | 首版顶栏固定 58dp、搜索胶囊固定 40dp，输入文字用 `bodyMedium`，`font_scale=2.0` 时行高接近容器高度；当前源码已改为 `heightIn(min = 58.dp)` 与 `heightIn(min = 40.dp)`，随字体放大增高（2026-12-05 核对），仍需 200% 字体真机确认不切边。 | UI-02 |
| F3 | `ui/pdf/PdfViewerScreen.kt` | PDF 页面是位图 `Image`，已渲染页只给「第 N 页」、未渲染页给「第 N 页，正在加载」；正文文字不可朗读。这是已知限制，需产品决定是否接受。 | UI-19 |
| F4 | `ui/pdf/PdfViewerScreen.kt` | 控件显隐只靠原始单击，缩放只靠双指；TalkBack 会接管单击/双指手势，可能无法恢复工具栏或缩放。 | UI-19 |
| F5（已修复待确认） | `ui/settings/SettingsScreen.kt` | 旧版清凭据 `AlertDialog` 正文没有滚动；当前源码已用 `heightIn(max=320.dp)` + `verticalScroll`，仍需 200% 字体小屏真机确认确认/取消按钮始终可达。 | UI-09/UI-39 |
| F6 | `ui/list/ItemListPane.kt` 对比 `ui/settings/SettingsScreen.kt` | 设置页有 `imePadding()`，列表页没有；edge-to-edge + `adjustResize` 下键盘可能盖住搜索结果底部，最后几条在输入时不可达。 | UI-03 |
| F7（已修复待确认） | `ui/pdf/PdfViewerScreen.kt:303-356,439-473` | 旧版折叠时把 `isTwoPageSpread` 写成 `false`；当前源码用 `rememberSaveable` 保存用户选择、`effectiveTwoPageSpread` 只决定当前帧，仍需折叠真机确认“暂停而非清除”。 | UI-23/UI-38 |
| F8 | `ui/pdf/PdfViewerScreen.kt:1991-2168` | PDF 错误卡是居中 `Box` + 固定宽度 `Surface`，没有滚动；200% 字体或横屏矮窗口时可能裁掉重试/外部打开。 | UI-20 |
| F9（已修复待确认） | `ui/pdf/PdfViewerScreen.kt:1822,1854,1898,2010`（`selectable(selected = …, role = Role.Tab)` 在 `:2185-2188`） | 旧版双页/分屏只用 `active` 改颜色；当前源码用 `selectable(... selected=...)`/Tab 语义，更多菜单也带 `selected`，仍需真机确认 TalkBack 朗读“已选中/未选中”。 | UI-19/UI-36 |
| F10 | `ui/MainScreen.kt`；`AdaptiveLayoutPolicyTest.kt:232-248` | 分屏/挖孔/系统栏可能让 WindowWidthSizeClass 与实测内容宽度不一致；策略已用 `maxWidth` 实测值兜底，但 839/840dp 边界仍需真机窗口验证。 | UI-37 |
| F11 | `ui/settings/SettingsScreen.kt` | 配置备份 `AlertDialog` 正文用 `verticalScroll`；200% 字体或 IME 弹起时，确认/取消按钮是否仍可达未在真机确认。 | UI-39/UI-40 |
| F12 | `ui/MainViewModel.kt`；`ui/settings/SettingsScreen.kt` | 导入按钮只被 `isSyncing` 或 `isClearingAllData` 禁用；Key 验证中/OneDrive 登录中仍可点，ViewModel 会返回错误，真机需确认错误文案可见、未被对话框吞掉。 | UI-40 |

> 以上 12 条只说明“源码里存在需要实测的路径”，**不表示**应用在真机上一定失败；也没有任何一条可以写成 `fail`，因为没有设备观察。F1/F5/F7/F9 的“已修复”只指源码契约已改，不等于真机通过。

### 8.3 没有执行的现有测试

- `app/src/test/java/io/github/lionelsy/zoteroreader/ui/pdf/PdfSplitNoteBodyControllerTest.kt` 覆盖“浏览 75 条摘要 0 次正文读取、展开 1 条只读 1 次”。本轮**没有运行 Gradle**，所以不能记为通过；它也不覆盖设备上的 Compose 布局、TalkBack、IME、折叠。
- `app/src/androidTest` 存在 3 个文件、9 个 `@Test`（2026-12-05 `grep -c '@Test'`：`OnboardingSmokeTest.kt` 3 个、`MigrationInstrumentedTest.kt` 2 个、`SecretStoreInstrumentedTest.kt` 4 个），至今没有在任何设备上运行过，也不覆盖 TalkBack/IME/折叠/200% 字体。

---

## 9. 未覆盖清单

### 9.1 60 条全部未覆盖

- 首屏：UI-01、UI-02、UI-03、UI-04、UI-05、UI-06、UI-07。
- 设置：UI-08、UI-09、UI-10、UI-11、UI-12、UI-13。
- 粘贴回调：UI-14、UI-15、UI-16、UI-17、UI-18。
- PDF 控件：UI-19、UI-20、UI-21、UI-22、UI-23、UI-24。
- 75 条笔记：UI-25、UI-26、UI-27、UI-28、UI-29。
- 2026-12-04 增补：UI-30、UI-31、UI-32、UI-33、UI-34、UI-35、UI-36、UI-37、UI-38、UI-39、UI-40。
- 2026-12-04 体检后增补：UI-41。
- 2026-12-05 英文界面增补：UI-42、UI-43、UI-44、UI-45、UI-46、UI-47、UI-48、UI-49、UI-50、UI-51。
- 2026-12-06「修复与打磨」行为增补：UI-52、UI-53、UI-54、UI-55、UI-56、UI-57、UI-58、UI-59。
- 2026-12-07 增补：UI-60。

没有任何一条具备“设备信息 + 包信息 + 实际操作 + 截图/录屏 + 判定”的完整证据。

### 9.2 为什么不能由源码阅读代替

| 维度 | 只有真机能回答的问题 |
|---|---|
| TalkBack | 实际朗读文本、焦点顺序、焦点陷阱、双击激活后的落点、WebView/位图的实际可读性 |
| 200% 字体 | OEM 字体缩放、实际字形裁切、行高与固定高度容器的关系、对话框是否被挤出 |
| IME | OEM 输入法高度与动画、edge-to-edge 下 `adjustResize` 的真实行为、剪贴板提示 |
| 手势/三键 | OEM 手势区域、返回语义、预测性返回动画、误触 |
| 横屏 | 实际窗口尺寸、分栏阈值、旋转时 ViewModel/滚动状态是否真的保持 |
| 折叠/平板 | 铰链/外屏切换、Activity 是否重建、分屏与双页的恢复行为 |
| 低内存 | 系统是否真的回收、渲染器能否恢复、进程死亡后的落点、OOM 是否发生 |

### 9.3 与发布门的关系

`docs/decisions.md` 的 H-09 把“折叠/平板、TalkBack/200% 字体/IME/三键/横屏”列为 P06/P07 设备门。本文没有关闭其中任何一项；在 60 条中至少各维度的关键条目取得真机证据前，不能宣称“UI 已适配/无障碍已通过/折叠屏已验证”。

---

## 10. 需要维护者/人工决定的事项

1. **设备来源**：提供 C1–C8 中至少一套可执行设备（TalkBack 手机、200% 字体手机、折叠屏、10 英寸平板、低内存设备）；是否接受云设备农场、由谁操作、证据如何回传。
2. **75 条笔记夹具**：提供 Zotero 测试库中的 `ITEM_75_NOTES`（恰好 75 条子笔记）及配套 PDF/批注；没有它时 UI-25–UI-29 永久 `blocked`。
3. **真实回调链接**：提供可用的 Microsoft 测试账号、Azure Client ID 与一条已脱敏的回调链接，用于 UI-14–UI-18；链接中的 code 只能一次性使用。
4. **PDF 正文的 TalkBack 政策**：当前页面是位图，只读「第 N 页」（F3）。是接受“控件可读、正文不可读”的限制，还是要求引入文本层/OCR，属于产品决定。
5. **PDF 工具栏与缩放的 TalkBack 可达性**：是否要求单击隐藏后必须能用无障碍动作恢复工具栏、是否要求提供非双指的缩放入口（F4）。
6. **双页模式跨折叠行为**：当前源码已用 `rememberSaveable` 保存双页选择、窄窗只暂停（F7 已修复待确认）；是否要求与分屏笔记完全一致，需真机确认后由产品决定。
7. **搜索框可访问名称**：源码已给「搜索标题、作者、标签」/「搜索笔记」语义（F1 已修复待确认）；是否接受该朗读文本，需真机确认。
8. **200% 字体的判定口径**：以 `settings put system font_scale 2.0` 为准，还是以各 OEM“最大字体”为准；两者可能不同，需在证据里写清楚。
9. **证据验收**：谁审核截图/录屏/TalkBack 记录、是否接受模拟器补充证据、失败后回到哪个 owner 修复；本文只定义取证格式，不定义放行标准。
10. **变体选择**：UI 检查用 debug 还是 rehearsal；rehearsal 不可 `run-as`，无法做 §6.10 的 DB 核对，需明确哪些条目允许只用 UI 观察。
11. **增补夹具**：`ITEM_MULTI_PDF`、`ITEM_SLOW_SWITCH`、`ITEM_STEM_MATCH`、`FOLDER_REVOKE`、`WIN_839_840`、`BACKUP_ROUNDTRIP` 均不在仓库内；谁提供测试库/文件夹/可调窗口设备，需要维护者指定。没有夹具时对应 UI 记 `blocked`。
12. **配置备份的测试数据**：备份含 Zotero Key 与 OneDrive refresh token。导出文件、`strings` 输出和截图如何脱敏、由谁保管、测试后如何销毁，需要维护者定规则；不得把真实备份提交仓库。
13. **增补项是否纳入 `scripts/device-smoke.sh`**：脚本仍为 17 条；UI-30–UI-60 只能手工执行。是否脚本化由维护者决定。

---

## 11. 变更记录

| 日期 | 变更 | 执行状态 |
|---|---|---|
| 2026-12-03 | 初版：29 条 UI 检查项、E1–E13 证据字段、C1–C8 配置、命令模板、9 条源码级风险 | 无设备；29/29 `notCovered`；仅完成 APK 只读哈希/大小与源码阅读 |
| 2026-12-04 | P06 增补：新增 UI-30–UI-40 共 11 条本轮新增/修复项 UI 回归、E14 配置备份证据字段、6 类增补夹具、3 条观察点；同步更新 TalkBack PDF/200% 字体的既有预期 | **未执行**；无设备、无 adb；40/40 `notCovered`；仅阅读源码与 12 个 JVM 测试文件（未运行测试） |
| 2026-12-04 | 体检后增补：新增 UI-41（换 Zotero 账号的确认，§5.7）及夹具 `SECOND_ZOTERO_ACCOUNT`；UI-40 第 ⑤ 项改为「跨账号备份先确认再清除」 | **未执行**；无设备；41/41 `notCovered`；对应 JVM 契约测试已运行，但没有真机观察 |
| 2026-12-05 | 按仓库当前状态更新事实基线：§2 待测包表删除已不存在的 `1.0.0` 包及其哈希，版本来源改为 `version.properties`；演练证书改为“不在仓库内”；§8.1 的哈希行作废，版本元数据与 SDK 行按当前文件重读；跨文档引用改为不依赖行号 | **未执行**；无设备；41/41 `notCovered`；只做了文件只读核对 |
| 2026-12-05 | 增补英文界面：新增 UI-42–UI-51 共 10 条（英文系统下的首屏、200% 字体、折叠、详情、设置、对话框、PDF、通知、TalkBack）；§5.8、§0/§7/§9 统计与 §4 配置用途同步 | **未执行**；无设备、无英文系统；51/51 `notCovered`；只做了 `values-en` 资源与源码行号的只读核对 |
| 2026-12-06 | 「修复与打磨」之后：新增 UI-52–UI-59 共 8 条行为检查（全量重拉失败与重试、仅本地文件夹的离线缓存、列表切换回顶、PDF 重复点击与取消、详情失败与已不存在、清除全部数据的续跑、PDF 落点与顶栏预算、缓存淘汰与本地副本校验）；UI-42–UI-51 的英文资源行号按资源名改正，UI-45 ①、UI-47 ① 的预期按实际会换行的元素改写；§0/§4/§7/§9 统计同步 | **未执行**；无设备、无真实账号；59/59 `notCovered`；只做了源码与资源的只读核对 |
| 2026-12-06 | 按仓库主人选定的方案改写预期：UI-52 的 ④–⑧（普通同步成功后错误条保留；未完成期间同步失败按全量重拉报告；「放弃重拉」与放弃之后恢复平常，`docs/decisions.md` H-42），UI-54 ③（换排序同样回到顶部，H-46）；两行里的源码行号随代码更新 | **未执行**；无设备、无真实账号；59/59 `notCovered`；JVM 单元测试已运行，设备上没有看过 |
| 2026-12-07 | 新增 UI-60（检查更新卡片，`docs/decisions.md` H-48）；§0/§4/§7/§9 的统计由 59 改为 60 | **未执行**；无设备、无可用的正式 Release；60/60 `notCovered`；JVM 单元测试已运行（检查器、两道拦截、版本比较、文案与读源码的契约），设备上没有看过 |
