# 设备与兼容性矩阵（P07 设备矩阵调度员；2026-12-04 P06 增补）

> **状态：未执行。** 本轮没有真机、模拟器或设备农场，宿主机也没有可用的 `adb`（`command -v adb` 退出码 1）。本文所有设备项一律标记 **notCovered**；没有任何一条可以写成“通过”。2026-12-04 新增的 11 条回归项同样**未执行**，只依据源码与 JVM 测试文件阅读写成剧本，**没有运行任何 JVM 测试**。体检后增补的 `REG-12`（换 Zotero 账号的确认，§4.3）同样**未执行**；它的预期来自已运行的 JVM 契约测试，但这不是设备结果。
>
> **本文是什么**：设备池、待测包、17 条脚本化用例 + 11 条 2026-12-04 P06 增补手工回归（§4.2）+ 1 条体检后增补（§4.3）、每条用例的预期与证据位置，以及 `scripts/device-smoke.sh` 的执行入口。它是执行剧本和取证模板，不是通过记录。`scripts/device-smoke.sh` 目前仍只包含 17 条 `CASE_IDS`；§4.2/§4.3 的 `REG-xx` 不在脚本中，必须手工执行并回填结果，脚本不认识这些 ID（传入会报「未知 case」并以退出码 2 结束）。
>
> **本文不是什么**：不证明应用已在任何 Android 版本、平板、折叠屏、TalkBack、200% 字体、IME、手势/三键、横屏、低内存或 16 KB 页设备上运行过；不证明发布就绪；不能替代 `docs/onboarding-test-plan.md` 的路径 A/B/C 验收。
>
> **依据**：`version.properties:4-5`、`app/build.gradle.kts:72-83`、`app/src/main/AndroidManifest.xml:5-8,24-51`、`src/main` 源码阅读、2026-12-03 对当时两个 APK 的只读哈希/ELF/ZIP 检查（那两个包已被后续构建覆盖，见 §1），以及 `docs/decisions.md` 的 H-09 和 `docs/onboarding-test-plan.md` §7.1（必须真机的项目）。
>
> **临时默认**（沿用本轮，不构成发布授权）：LICENSE 暂按 Apache-2.0；应用名与 `applicationId=io.github.lionelsy.zoteroreader` 不变；首发只准备 GitHub Releases 草稿，不推送不发布；隐私政策暂不部署公网 URL；OneDrive 继续使用用户自填 Azure Client ID；release 默认不签名，正式 keystore 与演练证书都不在仓库内，由维护者保管；无设备项标记未覆盖；不提交 F-Droid/Play，不创建远端 tag。

---

## 0. 一句话结论

| 项 | 数值 | 说明 |
|---|---:|---|
| 矩阵用例数 | 29 | 17 条脚本化（§4）+ 11 条 2026-12-04 P06 增补手工回归（§4.2）+ 1 条体检后增补（§4.3） |
| 本轮实际执行 | 0 | 无设备、无 `adb`；新增回归项也未执行 |
| 通过 / 失败 | 0 / 0 | 不允许把未执行写成通过 |
| notCovered | 29 | 17 条脚本化 + 11 条 P06 增补 + 1 条体检后增补，全部未覆盖 |
| 静态检查 | 2026-12-03 对当时的两个 1.0.0 (1) 构建核对过 16 KB ELF/ZIP 对齐；2026-12-05 那两个包已被后续构建覆盖，磁盘上是 1.0.1 (2) 的 debug 与未签名 release 构建，对齐没有重新核对；12 个新增回归测试文件存在 | 见 §6；这不是设备结果，也不代表 JVM 测试已运行或通过 |
| 设备门 | **仍开放** | H-09 未关闭；发布前必须补设备证据 |

---

## 1. 待测包（Package under test）

| 变体 | 路径 | versionName / versionCode | 签名 | 安装说明 |
|---|---|---|---|---|
| debug | `app/build/outputs/apk/debug/app-debug.apk`（2026-12-05 核对时在磁盘上，2026-12-04 构建） | 与 `version.properties` 一致（现为 `1.0.1` / `2`） | debug 证书 | 可安装；用于功能、SAF、无障碍、IME、折叠/平板等开发验证 |
| 未签名 release | `app/build/outputs/apk/release/app-release-unsigned.apk`（2026-12-05 核对时在磁盘上，2026-12-04 构建） | 同上 | 未签名 | 不可安装、不可分发；只用于与 debug 对照 |
| rehearsal | `dist/app-release-rehearsal.apk`（**当前不存在**；2026-12-03 的那一份已移走） | 生成时现场记录 | **临时演练证书** | 可安装但**不可分发**；与 debug 证书不同，不能覆盖安装。执行 rehearsal-only 用例前，按 `docs/releasing.md` §5.2 重新生成（经 Docker 构建时签名路径未打通，见该文件 §5.3 第 6 条） |

APK 的大小与 SHA-256 不写进本文：它们每次构建都会变，执行时按 `docs/releasing.md` §4.3 的清单规则现场记录。

**版本来源**

- `version.properties:4-5` 是版本号的唯一来源，由 `app/build.gradle.kts:17-33` 读取；`applicationId=io.github.lionelsy.zoteroreader`、`minSdk=26`、`targetSdk=35`（`app/build.gradle.kts:77-79`）。
- 2026-12-05 只读核对：`app/build/outputs/apk/debug/output-metadata.json` 与 `app/build/outputs/apk/release/output-metadata.json` 均记录 `versionCode=2`、`versionName="1.0.1"`、`applicationId=io.github.lionelsy.zoteroreader`。
- 2026-12-03 那份演练包的签名与包元数据只留在历史记录里（`docs/release/signature-record.md`、`docs/release/packaging-check.md`），对应的包已无法复核；重新生成的方法见 `docs/releasing.md` §5.2。

**边界**

- 本文没有重新构建任何 APK，也没有运行 Gradle/Docker。2026-12-03 记录的两个 1.0.0 (1) 包及其哈希、大小已被后续构建覆盖，无法复核；磁盘上的两个构建是开发期间的构建，内嵌修订是构建时的 `HEAD`（2026-12-05 核对时的一个内部提交，压缩后不在仓库里）加当时的工作区改动，不对应任何一个提交。构建是否可复现、是否由某个提交的源码产出，不由本文证明。
- `rehearsal` 只是临时签名演练包，不能当作正式发布包；正式 keystore 由维护者提供（H-04）。
- debug 与 rehearsal 的 `applicationId` 相同但签名不同。`adb install -r` 从 debug 切到 rehearsal 会报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`；卸载会删除 Room 文库、凭据、PDF 缓存、SAF 授权和阅读进度（`AndroidManifest.xml:26` 的 `allowBackup=false`）。切换前必须确认可以丢失本地数据。

---

## 2. 判定、证据与标记规则

### 2.1 结果取值

| 取值 | 含义 | 本轮 |
|---|---|---|
| `notCovered` | 没有设备/账号/条件，或执行者跳过；**不得**用代码阅读代替 | 全部 29 条（17 条脚本化 + 12 条手工回归） |
| `pass` | 在指定设备上实际观察到“预期”的全部可观察结果，无崩溃、无敏感信息泄漏 | 0 |
| `fail` | 出现与预期不同的 UI/错误，或崩溃、卡死、数据丢失、越权写入 | 0 |
| `blocked` | 被外部条件挡住（设备/账号/网络/Azure/SAF provider），不是产品失败 | 0 |
| `n/a` | 该 case 不适用于当前变体（例如 debug 轮次不跑 rehearsal-only case） | 0 |

> 设备矩阵里出现 `pass` 的最低条件：有设备信息、有包版本、有截图/录屏、有实际观察记录。只有源码行号或“代码里应该可以”不构成 `pass`。

### 2.2 证据目录

本轮计划根目录：`docs/device-evidence/2026-12-03-p07/`。**本轮没有创建该目录，因为没有任何设备结果。**

2026-12-04 增补回归的计划根目录：`docs/device-evidence/2026-12-04-p06-reg/`。**同样未创建**；每个 `REG-xx` 一个子目录，字段与下表相同。

```text
docs/device-evidence/2026-12-03-p07/
├── report.md                 # 脚本生成的汇总（设备/包/结果表）
├── device-info.txt           # 型号、API、ABI、分辨率、密度、页大小、字体缩放、导航模式
├── package-info.txt          # versionName/versionCode/安装路径/flags
├── apk-info.txt              # APK 路径、大小、SHA-256
├── results.tsv               # 逐条结果（脚本写入）
├── API26-01/
│   ├── notes.md              # 步骤、预期、执行备注
│   ├── screen-1.png          # 现场截图
│   └── crash.txt             # 失败时的 crash buffer（可选）
├── API29-01/
└── ...
```

每条证据至少包含：

1. **设备**：型号、Android release/API、build fingerprint、ABI、`wm size`/`wm density`、`getconf PAGE_SIZE`、`font_scale`、导航模式、TalkBack 状态。
2. **包**：`versionName`、`versionCode`、`applicationId`、APK SHA-256、debug/rehearsal 变体。
3. **操作**：实际点按/输入/旋转/命令；不要只写“测了 PDF”。
4. **实际结果**：与预期逐项对照；失败时记录原文错误、crash buffer。
5. **证据文件**：截图/录屏路径；时间戳；执行者。
6. **脱敏**：不得记录完整 Zotero API Key、`access_token`、`refresh_token`、含 `code=`/`state=` 的回调 URL。截图中的账号只保留显示名或后 4 位。

### 2.3 命令记录模板

```bash
# 设备信息（待执行模板；本轮未运行）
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
adb shell settings get secure navigation_mode

# 包信息
adb shell dumpsys package io.github.lionelsy.zoteroreader | grep -E 'versionName|versionCode|flags='
adb shell pm path io.github.lionelsy.zoteroreader
```

---

## 3. 设备池（目标配置，不代表已具备）

| ID | 形态 | 目标 API | 设备/模拟器 | 主要用途 | 本轮状态 |
|---|---|---|---|---|---|
| D1 | 手机 | 26 | API 26 手机模拟器或真机，360dp 宽 | 最低支持版本、首启、冷启动 | 未提供 |
| D2 | 手机 | 29 | API 29 手机模拟器或真机 | SAF、PDF 缓存、Android 10 行为 | 未提供 |
| D3 | 手机 | 31 | API 31 手机模拟器或真机 | Keystore/加密凭据、设置、同步 | 未提供 |
| D4 | 手机 | 34 | API 34 手机模拟器或真机 | 全流程、返回栈、PDF/笔记 | 未提供 |
| D5 | 手机 | 35 | API 35 手机模拟器或真机 | targetSdk 35、edge-to-edge、16 KB 前置 | 未提供 |
| D6 | 手机 | 36 | API 36 手机模拟器或真机 | Android 16 兼容行为、release 包 | 未提供 |
| D7 | 平板 | 35 | 10 英寸平板，横屏宽度 ≥840dp（或等效宽窗口） | 三栏布局、横屏、分屏 | 未提供 |
| D8 | 折叠屏 | 34/35 | 折叠屏真机（优先 vivo X Fold 6） | 外屏/内屏切换、状态保持 | 未提供 |
| D9 | 手机 | 34/35 | 真机手机 | TalkBack、200% 字体、IME、手势/三键、横屏、低内存 | 未提供 |
| D10 | 手机/模拟器 | 35/36 | **16 KB 页**设备或模拟器 | 16 KB 运行时、native 库加载 | 未提供 |

**为什么不能只靠模拟器**

- SAF 的 `OpenDocumentTree` 实际 provider、持久授权、重启后权限、SD 卡/云盘 provider 行为，模拟器只能补充，不能替代目标真机（`docs/onboarding-test-plan.md` §7.1）。
- 自定义 scheme 回跳、系统浏览器/chooser、OEM 浏览器拦截、任务栈，必须真机 + 真实浏览器（`:504-506`）。
- Microsoft 登录/同意/MFA、真实 Zotero Key、真实 OneDrive 账号，必须真实账号（`:505`）。
- Keystore TEE/StrongBox、OEM ROM 差异、折叠屏铰链/外屏切换、TalkBack 实际朗读，模拟器不能替代（`:502,508,511`）。
- 16 KB 页必须以 `getconf PAGE_SIZE=16384` 为准；4 KB 页模拟器不能“代表”16 KB 设备。

---

## 4. 覆盖矩阵

> 状态列本轮一律 `notCovered`。证据位置是**计划路径**；执行时以 `scripts/device-smoke.sh` 输出的实际目录为准，根目录建议 `docs/device-evidence/2026-12-03-p07/`。
>
> 2026-12-04 增补：下表 17 条仍由 `scripts/device-smoke.sh` 驱动；§4.2 的 11 条是本轮新增/修复项的手工回归，**不在脚本 `CASE_IDS` 中**，但使用同一证据格式。
>
> 2026-12-05 更新：「包」一列不再写死版本号——版本以执行时的 `version.properties` 为准（现为 `1.0.1` / versionCode 2；此前写死的 `1.0.0` (1) 已作废）。`rehearsal` 包当前不在磁盘上，按 §1 重新生成后才能执行 rehearsal-only 用例。

| ID | 设备 / 配置 | 包 | 用例 | 预期 | 证据位置 | 状态 |
|---|---|---|---|---|---|---|
| API26-01 | D1：API 26 手机（360dp） | debug | 干净安装 → 冷启动 → 首启三路径 → 设置往返 → 进程重启 | 启动无崩溃/ANR；「开始阅读：1 条必做，2 条可选」与三条路径（路径 1「必做」、路径 2/3「可选」徽标）可见/可滚动；设置可开可回；重启后仍是空态，无旧账号数据 | `docs/device-evidence/2026-12-03-p07/API26-01/` | notCovered |
| API29-01 | D2：API 29 手机 | debug | 测试 Zotero 同步 → SAF 选择 `storage` → 打开 PDF → force-stop 后重开 | DocumentsUI 可开；选择目录本身后授权持久；PDF 从本地镜像读取并生成 `pdf_cache/<key>/<name>`；原件不被修改；无广泛存储权限弹窗 | `docs/device-evidence/2026-12-03-p07/API29-01/` | notCovered |
| API31-01 | D3：API 31 手机 | debug | 保存只读 Zotero Key → 冷启动 → 检查掩码 Key/同步 → 检查 logcat | 加密凭据可跨进程重启；Key 只显示掩码；同步可运行或给出可读错误；crash buffer 无完整 Key/token | `docs/device-evidence/2026-12-03-p07/API31-01/` | notCovered |
| API34-01 | D4：API 34 手机 | debug | Key → 同步 → 条目/分组 → 笔记/批注 → PDF（本地或 OneDrive）→ 逐级返回 → 失败重试 | 全链路可走通；返回栈 PDF→详情→列表→设置 正确；错误条/重试可用；对 Zotero/OneDrive 均只读 | `docs/device-evidence/2026-12-03-p07/API34-01/` | notCovered |
| API35-01 | D5：API 35 手机 | debug | edge-to-edge：首启/设置/详情/PDF 检查状态栏与导航栏；手势导航；旋转 | targetSdk 35 下内容不被系统栏遮挡；横屏 inset 正确；旋转不重启、不崩溃 | `docs/device-evidence/2026-12-03-p07/API35-01/` | notCovered |
| API36-01 | D6：API 36 手机 | **rehearsal**（需重新生成） | 卸载 debug → 安装 rehearsal → 冷启动 → 设置/列表/详情/PDF → 旋转 → 检查 `debuggable` | 可安装、启动；API 36 上按 targetSdk 35 兼容行为运行；不崩溃；release 包不可 `run-as`；记录 flags/版本 | `docs/device-evidence/2026-12-03-p07/API36-01/` | notCovered |
| TAB-01 | D7：10 英寸平板，横屏 ≥840dp | debug | 两栏基线（侧栏抽屉 + 列表/详情）→ 屏幕宽度 ≥1002dp 时展开内联侧栏为三栏 → 收起/展开侧栏 → 选择条目 → 横竖屏 | 宽度 ≥840dp 先进入两栏 + 抽屉，且 840dp 的详情不得比 839dp 更窄（目标 839→478dp、840→479dp，不得骤降为约 294dp 三栏）；宽度 ≥1002dp 时侧栏可内联展开为三栏（详情保持 ≥400dp）；侧栏可收起/展开；选中项与详情滚动位置不丢；无重叠/裁切；记录实测 `wm size`/`wm density` 换算的 dp 宽度 | `docs/device-evidence/2026-12-03-p07/TAB-01/` | notCovered |
| FOLD-01 | D8：折叠屏真机（vivo X Fold 6 优先） | debug | 外屏启动 → 选择条目/打开 PDF → 展开内屏 → 折叠回外屏 → 再展开 | 外屏单栏；内屏两栏为基线，内屏宽度 ≥1002dp 时侧栏可内联展开为三栏；当前条目/PDF 页码/滚动位置保持；App 不重启；无半截面板；记录内屏实测 dp 宽度 | `docs/device-evidence/2026-12-03-p07/FOLD-01/` | notCovered |
| A11Y-01 | D9：真机手机（API 34/35） | debug | 启用 TalkBack → 遍历首启/抽屉/列表/详情/设置/PDF 工具栏/笔记 → 双指滚动/双击激活 | 控件有可读名称与角色；焦点顺序合理；无焦点陷阱；图标按钮有标签；PDF 正文为位图只读页码（已知限制，需注明） | `docs/device-evidence/2026-12-03-p07/A11Y-01/` | notCovered |
| FONT-01 | D9：真机手机（API 34/35） | debug | `font_scale=2.0` → 首启/设置/列表/详情/PDF 工具栏/笔记/对话框 → 恢复 1.0 | 无文字裁切/重叠；按钮与输入框可滚动到达；对话框不被挤出屏幕；恢复后正常；无崩溃 | `docs/device-evidence/2026-12-03-p07/FONT-01/` | notCovered |
| IME-01 | D9：真机手机（API 34/35） | debug | 设置中 API Key/Client ID/OneDrive 路径/粘贴回调输入 → 键盘弹起 → 旋转 → 返回键 | `adjustResize` 生效，输入框与提交按钮不被键盘遮住；返回键先收键盘；旋转不丢输入；截图/记录脱敏 | `docs/device-evidence/2026-12-03-p07/IME-01/` | notCovered |
| NAV-01 | D9：真机手机（API 34/35） | debug | 手势导航与三键导航各一轮 → PDF/笔记/设置/抽屉返回 → 边缘滑动 | 返回顺序正确、不误退出；详情/设置/PDF 打开时抽屉手势不被误触发；两种导航语义一致 | `docs/device-evidence/2026-12-03-p07/NAV-01/` | notCovered |
| LAND-01 | D7/D9：平板与手机（API 34/35） | debug | 列表/详情/设置/PDF 四种状态旋转横竖屏 | 当前条目、详情滚动位置、PDF 页码、输入内容保持；系统栏/键盘/对话框不裁切；App 不重启 | `docs/device-evidence/2026-12-03-p07/LAND-01/` | notCovered |
| LOWMEM-01 | D9：真机手机（API 34/35） | debug | 打开 PDF → `am send-trim-memory RUNNING_LOW`/`RUNNING_CRITICAL` → 后台/前台 → `am kill` → 冷启动 | 无崩溃/ANR；渲染器可恢复；`pdf_cache` 与 DB 指针一致；进程死亡后安全回列表，已写入的 `lastReadPage` 保留 | `docs/device-evidence/2026-12-03-p07/LOWMEM-01/` | notCovered |
| P16K-01 | D10：16 KB 页（API 35/36） | debug | `getconf PAGE_SIZE=16384` → 安装 → 启动 → 打开 PDF → 双指缩放 → crash buffer | 页大小确为 16384；安装/启动/PDF 缩放正常；无 `UnsatisfiedLinkError`/`dlopen` 失败；静态对齐见 §6 | `docs/device-evidence/2026-12-03-p07/P16K-01/` | notCovered |
| P16K-02 | D10：16 KB 页（API 35/36） | **rehearsal**（需重新生成） | 同上，使用 `dist/app-release-rehearsal.apk` | 页大小 16384；rehearsal 安装/启动/PDF 缩放正常；无 native load 失败；不把演练包当正式包 | `docs/device-evidence/2026-12-03-p07/P16K-02/` | notCovered |
| PDF-01 | D4/D7：API 34 手机或平板 | debug | 打开 PDF → 滚动/双指缩放/双击 → 页码 → 双页对开 → 笔记分屏 → 夜间反色 → 外部阅读器 → 旋转 | 手势与页码正常；双页/分屏/反色可用；外部阅读器可返回；旋转后页码保持；无空白页/错页/崩溃 | `docs/device-evidence/2026-12-03-p07/PDF-01/` | notCovered |

### 4.1 与需求维度的对应

| 需求维度 | 覆盖行 |
|---|---|
| API 26 / 29 / 31 / 34 / 35 / 36 | API26-01、API29-01、API31-01、API34-01、API35-01、API36-01 |
| 平板 | TAB-01、LAND-01 |
| 折叠 | FOLD-01 |
| TalkBack | A11Y-01 |
| 200% 字体 | FONT-01 |
| IME | IME-01 |
| 手势 / 三键 | NAV-01 |
| 横屏 | LAND-01、TAB-01、PDF-01 |
| 低内存 | LOWMEM-01 |
| 16 KB 页 | P16K-01、P16K-02 |
| 批注所属 PDF | REG-01 |
| 详情切换 | REG-02 |
| 阅读器 A→B→C / 取消切换 | REG-03 |
| 本地文件夹权限失败 | REG-04 |
| 离线真实性 | REG-05 |
| 附件名词干相似拒绝 | REG-06 |
| TalkBack PDF | REG-07（另见 `docs/release/device-ui-checklist.md` UI-19、UI-36） |
| 839/840dp 边界 | REG-08（另见 TAB-01、UI-05、UI-37） |
| PDF 分屏状态 | REG-09（另见 UI-23、UI-28、UI-38） |
| 200% 字体新界面 | REG-10（另见 FONT-01、UI-02/09/15/20/26/39） |
| 配置备份导出/导入 | REG-11（另见 UI-40） |
| 换 Zotero 账号的确认（Key 属于另一账号） | REG-12（另见 UI-41） |

### 4.2 2026-12-04 增补：本轮新增/修复项手工回归（11 条）

> 这一节**不是** `scripts/device-smoke.sh` 的 case：脚本仍为 17 条，`REG-xx` 传给它会报「未知 case」并以退出码 2 结束。执行时先用 `--install debug`（或 `--no-install`）装包，再按步骤手工检查，结果手工写入 `results.tsv`；对应的界面可见结果见 `docs/release/device-ui-checklist.md` §5.6（UI-30–UI-40）。**本轮 11 条全部 `notCovered`**，没有任何一条来自真机、模拟器或测试运行。

| ID | 设备 / 配置 | 包版本 | 用例（步骤摘要） | 预期（逐项判定） | 证据位置 | 状态 |
|---|---|---|---|---|---|---|
| REG-01 | D4/D7；debug；`ITEM_MULTI_PDF`：同一文献 ≥2 个 PDF（A、B），B 含批注，另备 1 条父附件已删除或非 PDF 的批注 | debug | 详情点 B 的批注「定位」→ 阅读器停在 A 时从分屏批注点 B 的卡片 → 点父附件缺失的批注 → 在 B 内点 B 的批注 | ① 详情与分屏都按 `parentAttachmentKey` 解析到 B，跨附件先切换再落到批注绝对页（`sortIndex`），同附件只本地跳页。② 父附件缺失/删除/非 PDF 时显示「批注所属 PDF 不可用」，不打开任何 PDF，不回退到 A 或 `primaryPdf`。③ 文件名相同但 key 不同不得命中；key 区分大小写。④ 切换后 B 的标题/页码/批注与 A 不串。 | `docs/device-evidence/2026-12-04-p06-reg/REG-01/` | notCovered |
| REG-02 | D4/D7；debug；同一文库两条已同步文献 A、B，B 的详情查询可被人为放慢（大笔记量或冷启动） | debug | 选中 A 等加载完成 → 点 B → B 未加载完时立刻点已读开关、PDF 按钮、批注「定位」→ 快速 A→B→A | ① B 位置显示「正在加载所选文献…」与「正在读取这篇文献的详情，上一篇文献的操作已停用」，不显示 A 的标题/笔记/批注/按钮。② 旧 A 的已读切换、PDF 打开、批注定位被拒绝并提示「正在加载所选文献，请稍后再试」；不写 A 的已读、不打开 A 的 PDF。③ B 加载完成后只显示 B；切回 A 只显示 A，不串数据。④ 不崩溃、不闪回旧详情。 | `docs/device-evidence/2026-12-04-p06-reg/REG-02/` | notCovered |
| REG-03 | D4/D7；debug；A/B/C 三个 PDF，B 足够大或网络受限，能在切换中稳定触发覆盖层与取消 | debug | 打开 A → 切 B → 立刻切 C → 观察覆盖层；重来，B 切换中点「取消」→ 再切 C；让 B 的下载晚到；关闭阅读器再打开 | ① 覆盖层只显示 C 的目标与进度；A/B 的晚到进度不出现、不清除 C。② 取消 B 后其下载停止、状态清空，再切 C 正常；B 晚到不提交会话。③ 重试 B 是新的尝试；A 的页码按会话保存，B 打开自己的 `lastReadPage`（只有已证明的双语配对才传页）。④ 关闭阅读器后晚到结果不复活旧会话；无崩溃。 | `docs/device-evidence/2026-12-04-p06-reg/REG-03/` | notCovered |
| REG-04 | D2/D4/D9；debug；`FOLDER_REVOKE`：可选择 SAF 目录，并能在系统设置撤销授权、卸载提供方或移除存储 | debug | 选择本地文件夹并确认「已连接」→ 撤销授权/卸载提供方/移除存储 → 回设置看状态 → 打开 PDF → 再选择一个不可查询的目录 | ① 状态为警告「读取权限已失效」或「当前无法访问」，绝不显示「已连接」/「已授权读取文件夹」。② 保留原来的 PDF 来源；snackbar 有「重新选择」入口；不把坏路径写入设置。③ 打开 PDF 走可恢复错误或原来源，不对坏本地源发 Graph 请求（以 logcat/错误文案佐证）。④ 权限探测中显示「正在检查文件夹权限…」，不得乐观显示已连接。 | `docs/device-evidence/2026-12-04-p06-reg/REG-04/` | notCovered |
| REG-05 | D2/D4；debug；已缓存 PDF + 本地镜像夹具；可用 `run-as` 制造陈旧 DB 指针 | debug | 缓存 PDF 确认「已离线」→ 删除/清空/改名缓存文件 → 回列表、详情、「已缓存离线」筛选 → 打开 PDF → 构造 `.part`/隐藏/跨 key/错误名指针 → 删除镜像文件后再打开 | ① 删除/清空/改名后「已离线」徽标与筛选结果消失，详情不再声称离线。② 打开时重新下载或提示来源，不显示空白页或“已缓存”。③ `.part`、隐藏文件、其他 key 目录、错误文件名都不算离线；DB 陈旧指针被清除。④ 本地镜像缺失/空文件/根路径是普通文件时给可恢复错误，不偷偷回退 OneDrive（logcat 无 Graph 请求）。 | `docs/device-evidence/2026-12-04-p06-reg/REG-05/` | notCovered |
| REG-06 | D4/D7；debug；`ITEM_STEM_MATCH`：期望文件 `Paper.pdf`，OneDrive/local 夹具可替换同名候选 | debug | 仅在 `Zotero/storage/<key>/` 放 `Paper_v2.pdf` → 打开 PDF；换 `Paper_补充材料.pdf`、`Papers.pdf`、`Paper2.pdf` 重复；再放 `Paper.pdf` + 很大的 `Paper_v2.pdf`；本地镜像重复 | ① 只有词干包含的相似名时拒绝自动选择，snackbar「附件匹配失败：只找到文件名不匹配的 PDF。实际候选：…」列出真实文件名。② 文件大小不改变拒绝；精确名优先于更大的相似名。③ `Paper .pdf`（仅格式差异）、大小写差异、NFC 等价名可选；不同后缀不算相似；多个等价候选记歧义。④ 不打开错误 PDF，不显示该 PDF 的页数/批注。 | `docs/device-evidence/2026-12-04-p06-reg/REG-06/` | notCovered |
| REG-07 | D9/D7；debug；TalkBack 已启用；≥10 页 PDF、含批注与笔记的 PDF；≥840dp 宽屏可开分屏 | debug | 打开 PDF → 焦点到未渲染页 → 底栏页码/滑杆/前后页按钮 → 原始/双语胶囊 → 分屏标签与批注 chip → 双页/分屏开关（内联与更多菜单）→ 触发 A→B 切换覆盖层 → 关闭阅读器 → 打开/关闭全屏笔记 | ① 未渲染页朗读「第 N 页，正在加载」；已渲染页「第 N 页」；正文仍为位图（已知限制）。② 滑杆朗读「页码导航」+ 当前/总页，有「上一页」「下一页」无障碍动作，前后页按钮可点且 ≥48dp。③ 原始/双语胶囊是 Tab 且朗读选中；阅读器与详情 PDF 选择器朗读当前附件；分屏标签/chip 是 Tab 且朗读选中；双页/分屏开关在工具栏与更多菜单都朗读选中状态。④ 切换覆盖层为 polite live region，取消按钮 48dp 且朗读为按钮。⑤ 关闭阅读器焦点回到触发条目；全屏笔记仍开着时 PDF 焦点返回不抢占。 | `docs/device-evidence/2026-12-04-p06-reg/REG-07/` | notCovered |
| REG-08 | D7 或可调窗口设备；debug；`WIN_839_840`：能把可用宽度调到 839/840/900/1001/1002/1280dp | debug | 逐档调宽并记录 `wm size`、`wm density`、换算 dp → 选中条目看分栏与详情宽 → 尝试展开/收起侧栏 | ① 839dp 为 Medium 两栏：列表 360dp、详情 478dp；840dp 仍两栏，详情 479dp，不得骤降为约 294dp 的三栏。② 840–1001dp 侧栏仅为抽屉，不显示内联展开；1001dp 收起侧栏时详情 640dp 但不可内联展开；1002dp 且侧栏展开时三栏为 252/348/400dp。③ 三栏宽度加两个 1dp 分隔线等于窗口宽，详情 ≥400dp，无重叠/裁切。④ 详情 ≤359dp 或 200% 字体时标题/动作行换行，不挤压按钮。 | `docs/device-evidence/2026-12-04-p06-reg/REG-08/` | notCovered |
| REG-09 | D7/D8；debug；PDF + 至少 3 条笔记（优先 75 条），窗口 ≥840dp | debug | 开分屏笔记 → 选第 2 条 → 折回/展开或旋转 → 让同步重发笔记列表 → 在 Zotero 删除所选笔记并同步 → 开双页 → 开分屏 → 关分屏 → 折到 <840dp → 再展开 → 单页第 10 行开双页再关 | ① 重绘/折叠/重发后仍选中第 2 条，不回到第一条；选择按条目+附件隔离。② 删除的笔记回退当前第一条，不显示幽灵选中。③ 双页选择跨折叠保留，窄窗/分屏时仅暂停，关闭分屏或展开后恢复；打开分屏不丢双页选择。④ 单页 row 10（第 11 页）切双页落在 row 5（第 11–12 页），切回落在 row 20（第 21 页），不重复换算。⑤ 分屏 58/42，无半截面板。 | `docs/device-evidence/2026-12-04-p06-reg/REG-09/` | notCovered |
| REG-10 | D9/D7；debug；`font_scale=2.0`；360dp 手机与 400dp 三栏详情 | debug | 详情顶栏 → 设置「配置备份」卡片与导出/导入对话框 → 清凭据/清全部数据对话框 → PDF 未渲染页/底栏/分屏标签 → 打开一条笔记（WebView）→ 恢复 1.0 | ① 详情顶栏在 360dp/400dp + 2x 走换行分支：返回、已读、PDF 动作不重叠、不裁切。② 配置备份对话框内容可滚动，两个密码框、错误文案、确认/取消按钮都可达；按钮不被 IME/屏幕挤出。③ 清凭据/清全部数据长文案可滚动（≤320dp 容器），危险按钮仍可见。④ PDF 页码/滑杆/标签不被裁切；笔记 WebView 文字随系统字体放大（约 200%），不横向溢出。⑤ 恢复 1.0 后正常，无崩溃。 | `docs/device-evidence/2026-12-04-p06-reg/REG-10/` | notCovered |
| REG-11 | D4/D9；debug；SAF 文件；可卸载或「清除全部数据」；`BACKUP_ROUNDTRIP` 含一份可篡改副本 | debug | 设置 → 配置备份：短密码/两次不一致/取消保存/有效导出 → 主机检查文件 → 卸载重装或清除全部数据 → 错密码/篡改/别的应用备份/超大/有效文件导入 → 验证 Key、Client ID、路径、偏好；首次 OneDrive 调用；同步中/Key 验证中/登录中再导入；不同 Zotero 账号备份导入（先取消、再确认）；已退出 OneDrive 的备份导入 | ① 导出仅接受 ≥8 位且两次一致；取消 SAF 不写文件；默认文件名为 `zoterood-backup-<yyyyMMdd-HHmm>.zoterood`、MIME 为 `application/octet-stream`；文件为 PBKDF2-HMAC-SHA256 + AES-256-GCM 加密容器，`strings` 看不到 API Key/refresh/access token 明文。② 错密码/篡改提示「密码不正确，或备份文件已损坏」；别的应用/超大/空文件被拒绝且不覆盖配置。③ 正确导入恢复 Key、Client ID、云端路径、刷新令牌与偏好，旧 access token 不恢复（首次 Graph 重新取 token）；文库/PDF 不被备份恢复。④ 本地文件夹授权不随备份恢复，需重新选择；`allowBackup=false`（`AndroidManifest.xml:24`）下卸载/清数据后只有该备份能恢复 Key/token；导入时同步/Key 验证/OneDrive 登录进行中给出可读阻止信息。⑤ 导入另一个 Zotero 账号的备份时先弹确认（标题「备份属于另一个 Zotero 账号」，写明两个账号、会清除的本地数据、已读标记与阅读位置无法恢复、将恢复的内容）；取消提示「已取消导入：没有恢复任何配置，本地数据未改动」且不改任何内容；点「清除并导入」后才清旧文库/缓存，结果提示写明已切换账号、已清除、需重新同步。已退出 OneDrive 的备份不覆盖现有登录。⑥ 路径含 `..`、反斜杠或空路径的备份被拒绝。 | `docs/device-evidence/2026-12-04-p06-reg/REG-11/` | notCovered |

#### 4.2.1 增补回归的源码 / JVM 契约位置（本轮只阅读，未运行测试）

> 源码路径相对 `app/src/main/java/io/github/lionelsy/zoteroreader/`，测试路径相对 `app/src/test/java/io/github/lionelsy/zoteroreader/`；行号以 2026-12-04 工作区为准。

| ID | 代码与测试文件（行号以 2026-12-04 工作区为准） |
|---|---|
| REG-01 | `MainViewModel.kt:1712-1734`；`ui/pdf/PdfReaderLogic.kt:375-416`；`ui/detail/ItemDetailPane.kt:626-656`；`ui/pdf/PdfViewerScreen.kt:3011-3055`；`AnnotationJumpOwnershipRegressionTest.kt:34-150`；`DetailAnnotationWiringContractTest.kt:38-133` |
| REG-02 | `MainViewModel.kt:218-341,1713-1719`；`MainScreen.kt:815-822`；`ItemDetailPane.kt:190-204,2431-2497`；`DetailSelectionKeyTest.kt:29-74`；`DetailAnnotationWiringContractTest.kt:136-173` |
| REG-03 | `ReaderRequestCoordinatorTest.kt:24-110`；`ReaderRequestCancellationTest.kt:32-255`；`MainViewModel.kt:1937-2114,2168-2180`；`PdfViewerScreen.kt:857-874` |
| REG-04 | `OneDriveFileManager.kt:144-216,3049-3096`；`MainViewModel.kt:2617-2685`；`SettingsScreen.kt:1659-1769`；`LocalMirrorGrantPolicyTest.kt:18-86`；`LocalMirrorConnectionTruthRegressionTest.kt:27-232`；`PdfSwitchLifecycleContractTest.kt:138-179` |
| REG-05 | `PdfCacheManager.kt:80-184,194-207`；`MainViewModel.kt:3127-3194`；`OfflineTruthTest.kt:49-186`；`OfflineCacheTruthRegressionTest.kt:70-216`；`PdfSwitchLifecycleContractTest.kt:181-203` |
| REG-06 | `OneDriveGraphClient.kt:260-450,1059`；`OneDriveFileManager.kt:99,2469`；`AttachmentNameMatcherStrictTest.kt:38-201`；`StemSimilarityRefusalRegressionTest.kt:38-188` |
| REG-07 | `PdfAccessibilityContractTest.kt:45-384`；`PdfViewerScreen.kt:1520,2128-2441`；`ui/theme/Theme.kt:180`；`MainScreen.kt:423,443,1295-1353` |
| REG-08 | `MainScreen.kt:134-242`；`AdaptiveLayoutPolicyTest.kt:28-331`；`PdfSplitPaneStateTest.kt:135-139` |
| REG-09 | `PdfViewerScreen.kt:303-356,439-473,636-643,881-885,2996-3055`；`PdfSplitPaneStateTest.kt:28-369` |
| REG-10 | `MainScreen.kt:157-178`；`ItemDetailPane.kt:1029-1070`；`SettingsScreen.kt:3240-3253`；`PdfViewerScreen.kt:1520,2425-2441`；`NoteWebView.kt:102-111,572-573`；`PdfAccessibilityContractTest.kt:306-339`；`AdaptiveLayoutPolicyTest.kt:194-204` |
| REG-11 | `ConfigBackup.kt`（`planImport`、`ConfigBackupImportStep`）；`ConfigBackupTest.kt`；`ConfigBackupImportStepTest.kt`；`SettingsScreen.kt`（`ConfigBackupCard`）；`MainViewModel.kt`（`inspectConfigBackup`、`applyConfigBackup`）。2026-12-04 体检后这两步改为先确认再清除，原先的行号已失效 |

> 这些文件/行号只用于解释“预期从哪来”，**不构成执行结果**；对应 JVM 测试本轮没有运行（未执行 `./gradlew testDebugUnitTest`），也没有任何真机观察。

### 4.3 2026-12-04 体检后增补：换 Zotero 账号的确认（1 条）

> 同样**不是** `scripts/device-smoke.sh` 的 case，只能手工执行，状态 `notCovered`。与 §4.2 的区别：这一条对应体检修复——换账号会清除本地文库、已读标记、阅读位置和已下载 PDF，此前没有任何确认；现在先弹窗、同意后才清除。它的 JVM 契约测试（§4.3.1）已运行，但弹窗、取消、确认与结果提示在真机上的表现没有任何观察。

| ID | 设备 / 配置 | 包版本 | 用例（步骤摘要） | 预期（逐项判定） | 证据位置 | 状态 |
|---|---|---|---|---|---|---|
| REG-12 | D4/D9；debug；`SECOND_ZOTERO_ACCOUNT`：账号 A 已同步并有已读标记、阅读位置、≥1 个已缓存 PDF；账号 B 的只读 Key，以及 B 导出的一份加密配置备份 | debug 1.0.1 (2) | 设置 → Zotero Key：粘贴 B 的 Key → 验证并保存 → 确认弹窗 → 取消 → 核对 A 的数据 → 再粘贴并「清除并切换」→ 看结果提示 → 「立即同步」→ 导入 B 的备份 → 换回 A 的 Key：弹窗出现时切后台再回来 → 按返回键 → 再粘贴并确认 | ① 弹窗标题「新 Key 属于另一个 Zotero 账号」；正文写明 B 与 A 的用户名和 ID、会清除「本地文库、已读标记、阅读位置和已下载 PDF」、「已读标记与阅读位置只保存在本机，清除后无法恢复」；按钮为「清除并切换」「取消」。<br>② 取消后提示「已取消更换 Zotero Key：仍使用原来的账号，本地数据未改动」；设置仍显示 A；Key、文库、已读标记、阅读位置、已缓存 PDF 与切换前一致。<br>③ 弹窗出现之前的那一步（验证）没有改动任何内容：选中项、阅读器、离线缓存任务都保持原状。<br>④ 确认后 Key 按钮显示「正在切换账号…」直到完成，期间不可重复触发；完成后提示「Zotero 已连接：B · 只读验证通过；已切换到另一个 Zotero 账号，上一个账号的本地文库、已读标记、阅读位置和已下载 PDF 已清除，请点「立即同步」重新同步（已读标记与阅读位置无法恢复）」；列表为空、「已缓存离线」为 0、选中项与阅读器已关闭、离线缓存任务卡片消失。<br>⑤ 「立即同步」后只出现 B 的条目；A 的已读标记与阅读位置不回来。<br>⑥ 已在 B 账号时导入 B 的备份不弹确认、不清文库；结果提示含「本地文库、已读标记与阅读位置未被修改」。<br>⑦ 弹窗打开时切后台再回来仍在；返回键与点弹窗外都等于取消，不改任何内容。<br>⑧ 全程 logcat、崩溃记录与提示文案中没有 API Key 明文。 | `docs/device-evidence/2026-12-04-p06-reg/REG-12/` | notCovered |

#### 4.3.1 源码 / JVM 契约位置

| ID | 代码与测试文件（路径相对 `app/src/{main,test}/java/io/github/lionelsy/zoteroreader/`） |
|---|---|
| REG-12 | `data/zotero/ZoteroAccountSwitch.kt`（判定与文案）；`data/zotero/ZoteroSyncRepository.kt`（`verifyApiKey` / `saveVerifiedApiKey`）；`ui/MainViewModel.kt`（`validateAndSaveZoteroApiKey`、`confirmZoteroAccountSwitch`、`cancelZoteroAccountSwitch`）；`ui/settings/SettingsScreen.kt`（`ZoteroAccountSwitchDialog`）；测试 `data/zotero/ZoteroAccountSwitchTest.kt`、`data/zotero/ZoteroSyncRepositoryTest.kt`、`data/backup/ConfigBackupImportStepTest.kt`、`ui/AccountSwitchWiringContractTest.kt` |

---

## 5. 执行入口与关键命令

### 5.1 脚本

```bash
# 列出 case（不调用 adb、不写文件）
scripts/device-smoke.sh --list

# 打印完整计划（不调用 adb、不写文件）
scripts/device-smoke.sh --plan
scripts/device-smoke.sh --plan P16K-01 --variant debug

# 安装 debug 并启动一次
scripts/device-smoke.sh --install debug

# 在指定设备上跑全部 debug 适用 case
ANDROID_SERIAL=<serial> scripts/device-smoke.sh --run --variant debug

# 只跑某几条
scripts/device-smoke.sh --run API26-01 A11Y-01 --variant debug

# 切 rehearsal：会签名不兼容，需显式卸载（删除数据）
scripts/device-smoke.sh --run --variant rehearsal --uninstall-first

# 指定本轮证据根目录
scripts/device-smoke.sh --run --variant debug \
  --evidence-dir docs/device-evidence/2026-12-03-p07
```

脚本行为：

- 没有 `adb`、没有已授权设备、`stdin` 非终端或执行者按 `s` 时，一律记 `notCovered`，不会自动写 `pass`。
- `--run` 会安装（除非 `--no-install`）并 `am start -W`；之后逐条打印步骤/预期，等待 `p/f/s/c/l/q`。
- `f` 会记录失败备注并抓 `adb logcat -b crash`；`c` 抓 `adb exec-out screencap -p`。
- 变体不匹配的 case 记 `n/a`；请求的 case 全部 `n/a` 时退出码仍为 3（没有有效执行）。
- 退出码：0 全 pass；1 有 fail；2 用法/APK/设备选择/安装失败；3 无设备或存在 notCovered；4 执行者退出。

> §4.2/§4.3 的 `REG-01`–`REG-12` **不在** `scripts/device-smoke.sh` 的 `CASE_IDS` 里（脚本仍为 17 条）。`--run REG-01` 会报「未知 case：REG-01」并以退出码 2 结束；只能用 `--install debug` / `--no-install` 装包后手工执行，再把结果手工登记到证据目录的 `results.tsv`。

### 5.2 字体缩放

```bash
# 执行前记录
adb shell settings get system font_scale

# 200%
adb shell settings put system font_scale 2.0
adb shell am force-stop io.github.lionelsy.zoteroreader
adb shell am start -W -n io.github.lionelsy.zoteroreader/.MainActivity

# 恢复
adb shell settings put system font_scale 1.0
adb shell am force-stop io.github.lionelsy.zoteroreader
adb shell am start -W -n io.github.lionelsy.zoteroreader/.MainActivity
```

判定看 FONT-01 的预期；不要只截一张首屏就记 pass，必须覆盖设置、列表、详情、PDF 工具栏、笔记和对话框。2026-12-04 新增的详情顶栏换行、配置备份对话框、清全部数据对话框与 PDF 分屏标签归 REG-10 / UI-39。

### 5.3 横屏/旋转

```bash
# 锁定横屏（部分 OEM 用 wm set-user-rotation；两者都记录实际可用的命令）
adb shell settings put system accelerometer_rotation 0
adb shell settings put system user_rotation 1

# 恢复自动旋转
adb shell settings put system accelerometer_rotation 1
```

旋转前后记录：当前条目、详情滚动位置、PDF 页码、设置输入内容、是否重启（`dumpsys activity` 或进程 PID）。

### 5.4 低内存

```bash
# 打开 PDF 后
adb shell am send-trim-memory io.github.lionelsy.zoteroreader RUNNING_LOW
adb shell am send-trim-memory io.github.lionelsy.zoteroreader RUNNING_CRITICAL

# 退到后台后（am kill 只杀后台进程）
adb shell input keyevent KEYCODE_HOME
adb shell am kill io.github.lionelsy.zoteroreader
adb shell am start -W -n io.github.lionelsy.zoteroreader/.MainActivity
```

`PdfViewerScreen.kt:388-404` 在 `onLowMemory`/`onTrimMemory` 中调用 `trimMemoryCache`；`AndroidManifest.xml:32` 声明 `largeHeap="true"`，因此本项要验证真实设备上的恢复，不能假设系统会立刻杀进程，也不能只读代码。

### 5.5 16 KB 页

```bash
# 设备侧
adb shell getconf PAGE_SIZE          # 必须是 16384
adb shell getprop ro.product.cpu.abi
adb logcat -d -b crash -v threadtime

# 主机侧（若本机有 Android SDK Build Tools）
zipalign -c -P 16 dist/app-release-rehearsal.apk
zipalign -c -P 16 app/build/outputs/apk/debug/app-debug.apk
```

`getconf PAGE_SIZE != 16384` 时 P16K-01/P16K-02 必须记 `notCovered`，不能用 4 KB 设备的结果代替。主机侧 `zipalign` 本轮未运行（宿主机没有该工具），不要把 §6 的 Python 静态检查写成 `zipalign` 通过。

### 5.6 进程死亡与返回

```bash
adb shell input keyevent KEYCODE_HOME
adb shell am kill io.github.lionelsy.zoteroreader
adb shell am start -W -n io.github.lionelsy.zoteroreader/.MainActivity
```

预期：安全回到列表，不崩溃；已写入的 `lastReadPage` 保留（`MainViewModel.kt:1631-1650` 在翻页时写入）。不要假设进程死亡后 PDF 阅读器会自动恢复到原页；当前阅读器状态由 ViewModel 持有，进程死亡后的行为要以实际观察为准。

### 5.7 增补回归执行顺序（手工）

建议按以下顺序执行，减少反复换夹具/清数据：

1. `REG-02`（详情基线）→ `REG-01`（多 PDF/批注）→ `REG-03`（慢切换）；再回到 `REG-02` 快速 A→B→A（覆盖旧详情缓存窗口）。
2. `REG-07`（TalkBack PDF）与 `REG-09`（分屏状态）可在同一台 ≥840dp 设备上连续做。
3. `REG-08`（839/840dp）最后调窗口宽度；每次记录 `wm size`/`wm density`，调完恢复默认。
4. `REG-04`（撤销本地权限）与 `REG-05`（离线真实性）会改变本地文件夹/缓存，放在 OneDrive 在线用例之后。
5. `REG-06`（词干相似名）换夹具时先 `force-stop`，避免旧 `pdf_cache` 命中。
6. `REG-10`（200% 字体）恢复 `font_scale=1.0` 后再做 `REG-11`。
7. `REG-12`（换 Zotero 账号）会清掉当前账号的本地数据，需要第二个账号的 Key 与该账号导出的备份；放在 `REG-11` 之前，之后的用例不再依赖原账号的已读标记。
8. `REG-11`（配置备份）会卸载/清数据，放在最后；先导出备份，再做错密码/篡改/跨应用/有效导入。

---

## 6. 本轮已做的静态核对（不是设备结果）

以下是本轮实际读/跑过的内容；它们只支撑“包和剧本存在且可解析”，不支撑任何设备通过。

> 下表中 APK 哈希/大小/版本、16 KB 结论与 `zipalign`/`aapt` 可用性来自 2026-12-03 轮次，2026-12-04 增补时**没有重新计算**；`adb` 可用性、脚本语法、`--list`、`--plan` 与最后一行“增补回归测试文件存在性”是 2026-12-04 实际复跑的只读检查。
>
> **2026-12-05 复核（只读，未运行任何构建）**：2026-12-03 的两个包已被后续构建覆盖，上表前四行的大小、哈希与 `1.0.0` 版本无法复核。`app/build/outputs/apk/debug/output-metadata.json` 与 `app/build/outputs/apk/release/output-metadata.json` 均记录 `versionCode=2`、`versionName=1.0.1`、`applicationId=io.github.lionelsy.zoteroreader`；`dist/` 里没有任何 APK。16 KB 对齐没有对现在的包重新检查。
>
> **2026-12-05 再更新（只读）**：磁盘上的 debug 包仍是 2026-12-04 20:22:50 的构建（20,326,626 B）；未签名 release 包在文档整理期间被重新构建过，内嵌修订仍是同一个内部提交（构建时工作区有未提交改动）。这类包里的 `NOTICE` 与隐私文本是构建那一刻工作区里的版本，每次构建都会不同，本文不逐次记录。发布前要以发布提交重新构建，并在那个包上重做 16 KB 对齐检查；包内文本是否与仓库源一致，以 `release.yml` 的 APK 内校验为准。

| 检查 | 命令或文件 | 实际结果 |
|---|---|---|
| debug APK 存在/大小/哈希 | `shasum -a 256 app/build/outputs/apk/debug/app-debug.apk`；`wc -c` | 20,699,248 B；`571b5398…3ec46ad` |
| rehearsal APK 存在/大小/哈希 | `shasum -a 256 dist/app-release-rehearsal.apk`；`wc -c` | 13,355,778 B；`b2e6bb09…cfc39a79` |
| debug 版本 | `app/build/outputs/apk/debug/output-metadata.json` | `versionCode=1`、`versionName=1.0.0`、`applicationId=io.github.lionelsy.zoteroreader` |
| release/rehearsal 版本 | `app/build/outputs/apk/release/output-metadata.json`；`docs/release/packaging-check.md:58` | `versionCode=1`、`versionName=1.0.0` |
| 16 KB ELF 对齐 | `python3 -I` 读取 APK 内 4 个 ABI 的 `libandroidx.graphics.path.so` 的 PT_LOAD `p_align` | 两个 APK、4 个 ABI 均为 `0x4000` |
| 16 KB ZIP 对齐 | 同一 Python 检查：`.so` 是否 `compress=0`、数据偏移 `% 16384` | 两个 APK 的 4 个 `.so` 均未压缩且 `mod 16384 == 0` |
| adb 可用性（2026-12-04 复跑） | `command -v adb`；`command -v aapt`；`command -v zipalign` | 三个命令均退出码 1、无输出 |
| 脚本语法（2026-12-04 复跑） | `bash -n scripts/device-smoke.sh` | 退出码 0 |
| 脚本 case 列表（2026-12-04 复跑） | `scripts/device-smoke.sh --list` | 17 条；退出码 0 |
| 脚本计划输出（2026-12-04 复跑） | `scripts/device-smoke.sh --plan P16K-01 API36-01` | 退出码 0；不写文件 |
| 增补 REG ID 不属于脚本（2026-12-04 复跑） | `scripts/device-smoke.sh --run REG-01 --variant debug` | 退出码 2；输出「未知 case：REG-01」 |
| 无设备路径（2026-12-03 记录，未复跑） | `scripts/device-smoke.sh --run --variant debug --evidence-dir /tmp/...` | 退出码 3；17 条全部 `notCovered`，17 个 case 目录与 `results.tsv` 生成，未伪造 pass |
| 代码阅读 | `app/build.gradle.kts`、`AndroidManifest.xml`、`MainActivity.kt`、`MainScreen.kt`、`PdfViewerScreen.kt`、`SettingsScreen.kt`、`strings.xml`、`app/src/androidTest/**` | 仅用于解释预期和定位证据；不是设备证据 |
| 增补回归测试文件存在性（2026-12-04） | 对 12 个文件逐个 `test -f`：`AnnotationJumpOwnershipRegressionTest.kt`、`DetailSelectionKeyTest.kt`、`ReaderRequestCoordinatorTest.kt`、`ReaderRequestCancellationTest.kt`、`LocalMirrorGrantPolicyTest.kt`、`OfflineTruthTest.kt`、`OfflineCacheTruthRegressionTest.kt`、`StemSimilarityRefusalRegressionTest.kt`、`PdfAccessibilityContractTest.kt`、`AdaptiveLayoutPolicyTest.kt`、`PdfSplitPaneStateTest.kt`、`ConfigBackupTest.kt` | 12/12 存在，循环退出码 0；**只证明文件存在，未运行测试** |

**明确没有运行**

- 没有运行 `adb install`、`adb uninstall`、`am start`、`logcat`、`screencap` 或任何设备命令（宿主机无 `adb`，也没有设备）。
- 没有运行 `zipalign`、`apksigner`、`aapt`、`apkanalyzer`；§6 的 16 KB 结论来自 Python 只读解析，不能替代这些工具的退出码。
- 没有运行 Gradle、Docker、`docker-build.sh`、`assembleDebug`、`assembleRelease`、`testDebugUnitTest` 或 androidTest。2026-12-04 增补的 12 个 JVM 测试文件**没有运行**；文件存在不等于契约通过。
- 没有登录 Zotero/OneDrive，没有创建/撤销 Key，没有打开 SAF 选择器，没有截图/录屏。
- 没有创建 `docs/device-evidence/` 目录；本轮没有任何设备证据。

**现有 instrumentation 测试说明**

仓库当前有 `app/src/androidTest` 3 个文件、9 个 `@Test`：`OnboardingSmokeTest.kt:73,107,137`、`MigrationInstrumentedTest.kt:53,84`、`SecretStoreInstrumentedTest.kt:96,156,214,254`。它们可以补充 Compose/迁移/凭据的设备侧回归，但**本轮没有运行**，也不覆盖 SAF 系统选择器、TalkBack 朗读、IME、折叠屏连续性、16 KB 运行时。`docs/onboarding-test-plan.md` 曾写“没有 instrumented 测试目录”，与当时的工作区不一致；2026-12-05 更新：该文件已改为写明这个目录存在、但从未在设备上运行（其 §7.2 与 §8.2），这处不一致已消除。

---

## 7. 未覆盖清单

### 7.1 矩阵内未覆盖

- 29/29 条全部 `notCovered`：原 17 条 API26-01、API29-01、API31-01、API34-01、API35-01、API36-01、TAB-01、FOLD-01、A11Y-01、FONT-01、IME-01、NAV-01、LAND-01、LOWMEM-01、P16K-01、P16K-02、PDF-01；新增 11 条 REG-01、REG-02、REG-03、REG-04、REG-05、REG-06、REG-07、REG-08、REG-09、REG-10、REG-11，以及体检后增补的 REG-12。
- 没有一条具备设备信息 + 包版本 + 截图/录屏 + 实际观察记录；新增 12 条（REG-01–REG-12）同样没有一条执行过。

### 7.2 矩阵外仍未覆盖

| 项 | 为什么仍需设备/账号 |
|---|---|
| 真实 OAuth 浏览器回跳、换浏览器、粘贴回调、MFA/拒绝同意/撤销授权 | 需要真实 Microsoft 个人账号、系统浏览器/chooser、OEM 浏览器；模拟器不能替代（`docs/onboarding-test-plan.md` §7.1） |
| 真实 Zotero 测试库、只读 Key、同步中断/429/503/进程死亡 | 需要独立测试账号与夹具；JVM 测试不能替代真实 API（`docs/onboarding-test-plan.md` §7.1） |
| SAF 持久授权在重启/换机/权限回收后的行为、不同 DocumentsProvider | 需要系统选择器与真实 provider（`docs/onboarding-test-plan.md` §7.1） |
| Keystore TEE/StrongBox、降级/清除凭据 | 需要真实设备安全模块（`docs/onboarding-test-plan.md` §7.1） |
| 16 KB 页**运行时** | §6 只证明 ELF/ZIP 静态对齐；`getconf PAGE_SIZE=16384` 的真实安装/PDF 缩放未做 |
| 折叠屏外屏/内屏、分屏/多窗口、OEM ROM 差异 | 需要目标折叠屏真机（`docs/onboarding-test-plan.md` §7.1） |
| TalkBack 实际朗读、200% 字体、IME 遮挡、手势/三键、横屏、低内存 | 需要真机人工观察；脚本只能提示（`docs/onboarding-test-plan.md` §7.1） |
| 加密/损坏/超大 PDF、外部阅读器、FileProvider | 需要真实 PDF 与目标阅读器（`docs/onboarding-test-plan.md` §7.1） |
| 缓存 LRU/磁盘上限、清理后 DB 指针一致性 | 需要真实存储与系统清理（`docs/onboarding-test-plan.md` §7.1） |
| 同签名升级、debug→release 签名冲突、卸载数据丢失 | 需要真机安装演练；`dist/` 里现在没有任何演练包，也没有正式 keystore |
| 大库性能、首屏耗时、长时间后台 | 需要真实库规模与设备性能数据；`reportFullyDrawn` 指标未采集 |
| RTL、深色主题、系统字体、动态颜色 | 本轮未列 case；`supportsRtl=true`（`AndroidManifest.xml:36`）只说明声明，不是设备验证 |

### 7.3 发布阻断关系

`docs/decisions.md` 的 H-09 把“API 26/29/31/34/35/36、折叠/平板、TalkBack/200% 字体/IME/三键/横屏/16 KB、Zotero 测试 Key、Azure Client ID、OneDrive 测试账号”列为 P06/P07 设备门。本文没有关闭其中任何一项；在设备证据补齐前，不能宣称“设备已验证/稳定”，也不能把 P07 设备门视为通过。

---

## 8. 需要维护者/人工决定的事项

1. **设备来源**：提供 D1–D10 中至少一套可执行设备/模拟器；是否使用云设备农场、由谁操作、证据如何回传。
2. **测试账号与夹具**：独立 Zotero 测试库 + 只读 Key、Microsoft 个人测试账号、Azure Client ID、OneDrive `Zotero/storage/<key>/<file>.pdf` 夹具；`allowBackup=false` 意味着测试数据不可恢复，需明确可用测试账号。
3. **16 KB 设备**：提供 `getconf PAGE_SIZE=16384` 的 API 35/36 模拟器或真机；若没有，P16K-01/P16K-02 永久 `notCovered`，不能用静态对齐代替。
4. **TalkBack/字体/IME/导航/横屏/低内存**：这些项目需要人工在真机上观察和判定；脚本只能提示，不能自动断言。需指定执行者与复核者。
5. **PDF 正文的 TalkBack 语义**：当前 PDF 页面以位图渲染，只有 `contentDescription = "第 N 页"` / 未渲染时「第 N 页，正在加载」（`PdfViewerScreen.kt:1484,1520`），正文文字不可朗读。是把“控件可读、正文不可读”作为可接受限制记录，还是要求引入文本层/OCR，属于产品决定。
6. **release 签名与演练包边界**：rehearsal 只是临时证书；正式 keystore、同签名升级和正式包设备验证由维护者提供（H-04/H-05/H-06）。不得把 `dist/app-release-rehearsal.apk` 当作可分发 APK。
7. **证据验收**：谁审核截图/录屏/日志、是否接受模拟器补充证据、失败后回到哪个 owner 修复，需要维护者指定；本文只定义取证格式，不定义放行标准。
8. **API 36/targetSdk 策略**：当前 `targetSdk=35`（`app/build.gradle.kts:79`），API 36 上按兼容模式运行；是否在首发前升 `targetSdk=36` 并重跑 API 36 矩阵，是维护者决定。
9. **增补回归是否脚本化**：§4.2/§4.3 的 12 条目前只能手工执行，`scripts/device-smoke.sh` 仍为 17 条。是否把它们加入脚本、由谁维护证据模板，需要维护者决定。
10. **增补回归夹具**：`ITEM_MULTI_PDF`、`ITEM_SLOW_SWITCH`、`ITEM_STEM_MATCH`、`FOLDER_REVOKE`、`WIN_839_840`、`BACKUP_ROUNDTRIP` 目前都不在仓库内，需由维护者提供测试库/文件夹/设备；没有夹具时对应 REG 条目记 `blocked`，不得用相似场景外推。

---

## 9. 变更记录

| 日期 | 变更 | 执行状态 |
|---|---|---|
| 2026-12-03 | 初版：17 条矩阵、设备池、证据规则、`scripts/device-smoke.sh` | 无设备；全部 notCovered；仅完成静态包检查与脚本自检 |
| 2026-12-04 | P06 增补：新增 11 条本轮新增/修复项手工回归（§4.2），覆盖批注所属 PDF、旧详情切换、A→B→C/取消切换、本地权限失败、离线真实性、词干相似名拒绝、TalkBack PDF、839/840dp、分屏状态、200% 字体、配置备份导出/导入；`scripts/device-smoke.sh` 未改动，仍 17 条 | **未执行**；无设备、无 adb；28/28 `notCovered`；仅阅读源码与 12 个 JVM 测试文件（未运行测试） |
| 2026-12-04 | 体检后增补：新增 `REG-12`（换 Zotero 账号的确认，§4.3）及夹具 `SECOND_ZOTERO_ACCOUNT`；`REG-11` 第 ⑤ 项改为「跨账号备份先确认再清除」；`REG-11` 的契约位置去掉已失效的行号 | **未执行**；无设备；29/29 `notCovered`；对应 JVM 测试已在 Docker 门禁中运行 |
| 2026-12-05 | 一致性核对：用例表的「包版本」列不再写死 `1.0.0 (1)`（§4 注明版本以 `version.properties` 为准，rehearsal 包需重新生成）；§2.1 的“全部 28 条”改为 29 条，与 §0、§7.1 一致；§1 待测包表删去已无法复核的 1.0.0 包及其大小与哈希，改为现状（1.0.1 / 2 的 debug 与未签名 release 构建，`dist/` 无 APK）；跨文档引用改为章节号或条目 ID；§6 补 2026-12-05 只读复核说明 | **未执行**；无设备；29/29 `notCovered`；只做文件只读核对，没有运行 Gradle/Docker/adb |
