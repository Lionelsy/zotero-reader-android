# 全新账号试读剧本：三条路径（P07 新号试读员）

> **状态：待执行剧本，本轮 0 执行。** 没有真实 Zotero 账号/只读 Key、没有 Microsoft 个人账号、没有 Azure 应用注册、没有真机/模拟器、没有浏览器回跳、没有 SAF 文件夹授权。因此下文所有需要账号或设备的执行项一律标 **`notCovered`**；本文没有、也不能有任何 `pass`。
>
> **角色**：P07 新号试读员。**日期**：2026-12-03。
>
> **适用构建**：Debug APK。`applicationId=io.github.lionelsy.zoteroreader`、应用名 `Zotero Reader`、`versionCode=2`、`versionName=1.0.1`、`minSdk=26`、`targetSdk=35`（`version.properties:4-5`、`app/build.gradle.kts:77-79`、`app/src/main/res/values/strings.xml` 的 `app_name`；2026-12-05 核对）。release 产物目前未签名，不能安装；本文只用 debug 包，或维护者用演练证书签出的演练包（演练证书不在仓库内，`dist/` 里目前没有这样的包）。
>
> **边界**：本文只写剧本、判定与记录格式，不是测试报告。撰写时**未安装 APK、未连接任何设备、未使用任何真实账号、未运行 Gradle/Docker/adb**；宿主 `command -v adb` 与 `command -v aapt` 均退出码 1。源码行号只解释预期，不作为通过证据。
>
> **临时默认**（沿用本轮，不构成发布授权）：LICENSE 暂按 Apache-2.0；应用名与 `applicationId=io.github.lionelsy.zoteroreader` 不变；首发只准备 GitHub Releases 草稿，不推送、不发布；隐私政策暂不部署公网 URL，应用内展示本地文本；OneDrive 继续使用用户自填 Azure Client ID，公共 Client ID 延期；release 签名只用演练证书（不在仓库内，需要时由维护者提供），正式 keystore 由维护者提供；无真机/模拟器，设备项标记未覆盖；不提交 F-Droid/Play，不创建远端 tag。
>
> **2026-12-05 更新（事实基线）**：版本改为 `1.0.1` / versionCode 2（未发布）；首启卡与设置页的若干文案自 2026-12-03 以来已变，§3 与附录 A 已按当前源码更新；无法复核的源码行号已去掉，只保留文件与符号。执行项的状态没有变化，仍然 0 执行、全部 `notCovered`。

---

## 0. 一句话结论

| 项 | 结果 | 依据 |
|---|---|---|
| 路径 A（只读 Zotero Key） | **`notCovered`** | 无 Zotero 测试账号/Key、无设备 |
| 路径 B（本地 SAF 文件夹） | **`notCovered`** | 无设备/系统文件选择器/本地镜像 |
| 路径 C（自填 Azure Client ID + Microsoft 个人账号） | **`notCovered`** | 无 Microsoft 账号、无 Azure 应用、无浏览器 |
| 同意页拒绝/取消 | **`notCovered`** | 未进入 Microsoft 同意页 |
| 换浏览器 | **`notCovered`** | 无浏览器/Chooser |
| 粘贴回调 | **`notCovered`** | 无真实回调链接 |
| 离线重开 | **`notCovered`** | 无设备/安装/缓存 |
| 静态核对（源码/文档） | 已做，仅用于解释预期 | §9.2 |

三条路径不是三选一：**A 是必做底座**，B 和 C 只是 PDF 来源的两种替代。没有 A，B/C 没有可打开的文献条目（`README.md`「3 分钟快速开始」；`ui/sidebar/FirstRunGuideCard.kt`）。

---

## 1. 范围、判定与记录

### 1.1 三条路径

| 路径 | 目标 | PDF 来源 | 前置 |
|---|---|---|---|
| A | 只用只读 Zotero API Key 同步文库、分组、笔记、批注，并离线阅读 | 不配置；PDF 暂不可读 | 干净安装 + Zotero 测试账号 |
| B | 用系统 SAF 选择器授权手机里的 `storage` 副本，从本地读 PDF | 本地文件夹 | A 已完成；OneDrive 未登录 |
| C | 自填 Azure Client ID，用 Microsoft 个人账号完成只读 OAuth，按需从 OneDrive 下载 PDF | OneDrive | A 已完成；个人 Microsoft 账号 + 自建 Azure 公共客户端应用 |

执行顺序：**A → B 或 C**。B 与 C 建议用两个干净安装分别验证；同一安装先 B 后 C 时，必须先「取消使用本地文件夹」并清空 PDF 缓存，或改用从未打开过的 PDF，否则无法证明 PDF 来自 OneDrive。

### 1.2 结果取值

| 取值 | 含义 |
|---|---|
| `notCovered` | 本轮没有账号/设备/条件，或执行者未走到该步。**本文所有执行项初始值。** |
| `pass` | 在设备上实际观察到「预期」列的全部可观察结果，且无崩溃、无敏感信息泄漏。只能执行后填写。 |
| `fail` | 实际观察到与预期不同的 UI/错误，或崩溃、卡死、数据丢失、越权写入。 |
| `blocked` | 被外部条件挡住（无设备、无测试账号、Azure 注册失败、网络不可达），不是产品失败。 |
| `N/A` | 该机制在路径上不存在（例如 A/B 没有 OAuth 同意页）。**只用于跨路径矩阵，不用于任何执行项。** |

**判定纪律**：阅读源码只能解释「预期」，不能把 `notCovered` 改成 `pass`；没有截图/录屏与设备信息，不填 `pass`。本文所有执行项一律 `notCovered`，包括路径 A/B/C 的正常流程与恢复分支。

### 1.3 证据与脱敏

- 每一步至少一张截图或一段录屏；错误分支同时记录 App 内 snackbar/卡片**原文**。
- 记录机型、Android API、App `versionName`/`versionCode`、网络状态（Wi-Fi/蜂窝/飞行模式）、执行时间。
- **不得**把 Zotero API Key、`access_token`、`refresh_token`、PKCE verifier、带 `code=`/`state=` 的回调 URL 写入截图、聊天、issue 或本文档。回调 URL 含一次性授权码，等同临时密码。
- 账号只记录掩码后的显示名或邮箱域名（例如 `s***@outlook.com`）；Client ID 是公开标识，但仍建议只记录后 4 位。
- 粘贴回调成功后确认输入框已清空、剪贴板无残留；App 会尝试清理匹配内容（`SettingsScreen.kt`），执行者仍应自行确认。
- 不用「代码里是这样写的」代替「设备上观察到」。源码锚点只用于定位预期。

### 1.4 每次运行必须记录的三个字段

| 字段 | 允许值 | 采集方式 | 本轮 |
|---|---|---|---|
| `accountType` | `personal` / `work_or_school` / `unknown` | 同意页显示的账号、邮箱域名、Azure 应用「受支持的账户类型」；**App 不暴露 tenant/accountType**，必须人工记录 | `unknown`（`notCovered`） |
| `browser` | `Edge` / `Chrome` / `Firefox` / `Brave` / `Samsung Internet` / `Opera` / OEM 浏览器名 / `chooser` / `none` | 等待面板的「已打开 &lt;浏览器&gt;」标签（`SettingsScreen.kt`）+ 人工确认包名；Chooser 路径标签可能为空（`OAuthBrowserLauncher.kt:85-94`） | `none`（`notCovered`） |
| `callbackResult` | `auto_success` / `access_denied` / `no_callback_ttl` / `app_cancelled` / `paste_success` / `paste_rejected:<reason>` / `config_error` / `no_browser` / `not_run` | App snackbar/卡片原文 + 浏览器地址栏是否出现 `zoterood://oauth/callback`（只看形态，不抄链接） | `not_run`（`notCovered`） |

> `accountType` 是**人工观察字段**，不是 App 字段：代码固定使用 `consumers` 端点（`Contracts.kt:118`），但 UI 不显示租户类型。工作/学校账号是否被拒，只能在实际同意页/错误页记录。

---

## 2. 前置

### 2.1 构建与干净安装

「干净安装」指卸载旧包后重装，不是只点「清除全部数据」：`allowBackup=false`、`fullBackupContent=false`，卸载会同时删除 Room 文库、加密凭据、`pdf_cache` 与 SAF 持久授权（`app/src/main/AndroidManifest.xml` 的 `<application>`、`app/src/main/res/xml/data_extraction_rules.xml:6-19`；`docs/onboarding-test-plan.md` §1.1）。

以下命令是**待执行模板，本轮未运行**（宿主无 `adb`）：

```bash
# 待执行；本轮未运行
adb uninstall io.github.lionelsy.zoteroreader
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell pm list packages | grep io.github.lionelsy.zoteroreader
```

判定安装成功：桌面出现 **Zotero Reader**；`pm list packages` 含 `io.github.lionelsy.zoteroreader`；首次启动不出现旧文库、旧账号、旧文件夹授权。若安装报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，说明旧包签名不同，先卸载再装。卸载前可在设置页「配置备份（重装 / 换机）」导出凭据与偏好，重装后导入；文库、阅读进度、PDF、本地文件夹授权不能备份（`docs/releasing.md` §7.1）。

### 2.2 账号与数据夹具

| 夹具 | 要求 | 用途 |
|---|---|---|
| Zotero 测试账号 | 独立于个人主库；至少 3 篇顶层文献、1 个嵌套分组、1 条带排版且含 https 外链的 HTML 笔记、1 个带非加密 PDF 附件的文献、1 篇无 PDF 的文献 | 路径 A/B/C |
| Zotero 只读 Key | 在 `zotero.org/settings/keys/new` 创建；只勾 `Allow library access` + `Allow notes access`，**不勾** `Allow write access`；Default Group Permissions 保持 `None`；可随时撤销 | 路径 A 正常流程 |
| 负例 Key | ① 不勾 library access；② 勾 library 但不勾 notes；③ 勾 write access；④ 已撤销/无效 Key | A 的恢复分支 |
| Microsoft 个人账号 | 能登录 `login.microsoftonline.com/consumers`；OneDrive 内有测试 PDF；**不是**工作/学校账号 | 路径 C |
| Azure 应用注册 | 账户类型「仅个人 Microsoft 账户」；平台「公共客户端/本机」；重定向 URI 精确为 `zoterood://oauth/callback`；记录 Client ID；**不创建 Client Secret** | 路径 C 自填 Client ID |
| OneDrive 目录 | `Zotero/storage/<附件Key>/<文件名>.pdf`；至少 2 个非加密 PDF，其中一个从未在 App 打开过 | C 下载/离线 |
| SAF 镜像 | 手机本地存储有一份 `Zotero/storage` 副本；其**直接子目录名就是附件 Key**；至少 1 个从未打开过的非加密 PDF | B 本地读取 |
| 网络异常 | 可关闭 Wi-Fi/蜂窝、开飞行模式、强制停止、重启设备 | 离线重开 |

**SAF 目录陷阱**：文件选择器要选 **`storage` 目录本身**（其直接子目录是附件 Key），不是父目录 `Zotero`，也不是某个 `<附件Key>` 子目录。代码按 `<root>/<KEY>/<filename>` 查找（`OneDriveFileManager.kt`）；选错一层会显示「已授权」但打开 PDF 时找不到文件并回退。README 同样强调这一点（`README.md`「B. 手机里已有的 PDF（本地文件夹，可选）」）。

### 2.3 设备与浏览器

| 项 | 最低要求 | 本轮状态 |
|---|---|---|
| 真机 | Android 10+（API 29+）一台；建议覆盖 Android 13/14/15（API 33/34/35） | 无设备，`notCovered` |
| 目标机型 | vivo X Fold 6（外屏/展开内屏）优先；至少一台普通直板机 | 无设备，`notCovered` |
| 浏览器 | Microsoft Edge 或 Chrome 已安装；保留一个 OEM 浏览器用于「换浏览器」对照 | 无浏览器，`notCovered` |
| 文件管理器 | 系统 DocumentsUI 可用；另备一个第三方文件管理器用于 SAF 选择器对照 | 无，`notCovered` |
| 网络 | Wi-Fi、蜂窝、飞行模式可切换；可访问 `api.zotero.org`、`login.microsoftonline.com`、`graph.microsoft.com` | 未覆盖 |

App 声明的权限以 `app/src/main/AndroidManifest.xml` 的 `<uses-permission>` 为准（2026-12-05：`INTERNET`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS` 共 4 个，见 `AndroidManifest.xml:5-8`；`ACCESS_NETWORK_STATE` 已删除，应用没有查询网络状态的代码），没有任何存储权限。本地 PDF 通过 SAF 授权，不申请广泛存储权限；不应出现存储运行时权限弹窗。

### 2.4 安全边界

- 路径 A/B/C 都不应产生云端写操作：Zotero 只读 `GET`；OneDrive 只申请 `Files.Read User.Read offline_access`（`Contracts.kt:123` 的 `SCOPES`），对文件只有读权限。
- 若观察到写请求、云端文件被改/删，立即停止并记 **`fail`（高）**。
- 不要用「清除全部数据」修复普通失败；它会删除本地文库、笔记与已下载 PDF（`README.md`「卸载、升级与数据影响」「配置备份（重装 / 换机）」）。
- 不要为了测试「换账号」而清空主库；使用独立测试账号。

---

## 3. 当前 UI 地图（静态核对）

### 3.1 首启卡：三条路径（当前源码）

| 路径 | 标题 / 徽章 | 按钮 | 点击后实际到达 | 源码 |
|---|---|---|---|---|
| 1 | 「先同步文库与笔记」/ 未配置时「必做」，Key 保存后显示「Key 已保存」或「已同步」 | 「去粘贴 Key」（旁边有「如何获取 Key ↗」链接）；Key 保存后变成「立即同步」 | 设置 →「Zotero 文库」卡片（聚焦 Key 输入） | `ui/sidebar/FirstRunGuideCard.kt` 的路径 1；`strings.xml` 的 `first_run_path_zotero_title`、`guide_step1_action`；`MainScreen.kt` 的 `onOpenSettingsForZoteroKey` |
| 2 | 「用手机里已有的 PDF」/ 未配置时「可选」，之后按状态显示「未配置」「检查中」「已连接」「需处理」「未确认」 | 按状态显示：「选择本地文件夹」「更换文件夹」「重新授权文件夹」或「选择或更换文件夹」 | **直接打开系统 SAF 选择器**（不是先到设置）；同步或清除进行中时只提示「同步或清除进行中，完成后再选择本地文件夹」 | `ui/sidebar/UiCopy.kt` 的 `FirstRunGuideCopy.localFolderStatus`；`ui/list/ItemListPane.kt` 把 `onSelectLocalFolder` 接到卡片的 `onOpenSettings`；`MainScreen.kt` 的 `pickLocalFolder` |
| 3 | 「从 OneDrive 按需取 PDF」/ 未配置时「可选」，之后「未登录」「待登录」「登录中」「已连接」「检查中」「未确认」 | 「去连接」（未登录）、「登录 OneDrive」（已填 Client ID、未登录）、「去设置」（已连接、登录中或状态未确认） | 已有可用的 PDF 来源或正在等待浏览器：打开 OneDrive 设置；同步/清除进行中：只提示「同步或清除进行中，完成后再连接 OneDrive」；没有 Client ID：提示「请先在设置中填写 Azure 应用 ID（Client ID），再点「登录 OneDrive」」并打开 OneDrive 设置；已有 Client ID：直接发起登录 | `ui/sidebar/UiCopy.kt` 的 `FirstRunGuideCopy.oneDriveStatus`；`MainScreen.kt` 的 `onOpenSettingsForOneDrive` |

卡片标题是「开始阅读：1 条必做，2 条可选」（`strings.xml` 的 `guide_title`），副标题「只读：本 App 不会修改你的 Zotero 文库」（`guide_subtitle`），说明文字是「先完成第 1 条：连接 Zotero 并同步文库与笔记。第 2、3 条是 PDF 来源，按需选一个或都配，也可以稍后在设置里补上。」（`FirstRunGuideCopy.INTRO`）。执行时按「三条路径」理解，不要按旧的「第 2 步必须同步」顺序理解；未配置的路径 2/3 徽章显示「可选」，配置后按各自状态显示（§3.1）。

> **与 `docs/onboarding-test-plan.md` 的差异**：该文档已按当前源码更新（三路径已接线、首启路径 2 直接打开 SAF 选择器），执行时两份文档应一致；若仍有出入，以当前源码为准。

### 3.2 设置页入口

| 目标 | 当前操作路径 | 源码 |
|---|---|---|
| Zotero Key | 首启路径 1「去粘贴 Key」，或侧栏/列表 → 设置 →「Zotero 文库」卡片 | `SettingsScreen.kt`（`SettingsFocus.ZOTERO_KEY` 落点的卡片） |
| 本地 SAF 文件夹 | 设置 →「OneDrive（PDF 云端存储）」卡片 → 展开「本地文件夹 PDF（可选）· <状态>」→「选择文件夹」（已有路径时「重新选择文件夹」）；或首启路径 2 直接打开选择器 | `SettingsScreen.kt` 的本地文件夹区块；`MainScreen.kt` 的 `pickLocalFolder` |
| OneDrive | 首启路径 3，或设置 → OneDrive 卡片 | `SettingsScreen.kt`（`SettingsFocus.ONEDRIVE` 落点的卡片） |
| 粘贴回调 | 设置 → OneDrive 卡片 →「登录后没有自动跳回 App？」→ 粘贴框 →「完成登录」 | `strings.xml` 的 `settings_paste_callback_toggle`、`settings_paste_callback_field`、`settings_paste_callback_action` |
| 换浏览器 | OneDrive 等待面板 →「换浏览器」 | `SettingsScreen.kt`（等待面板） |
| 退出登录 | OneDrive 卡片账号状态框 →「退出登录」 | `SettingsScreen.kt`（账号状态框） |
| 配置备份 | 设置 →「配置备份（重装 / 换机）」卡片 → 导出 / 导入 | `SettingsScreen.kt` 的 `ConfigBackupCard` |
| 清除全部数据 | 设置 →「阅读、缓存与安全」→「清除全部数据」 | `SettingsScreen.kt`（卡片标题与按钮文案） |

### 3.3 已知静态观察（不阻断执行）

1. **路径 2 的按钮直接拉起系统选择器**：`ui/list/ItemListPane.kt` 把 `onSelectLocalFolder`（`MainScreen.kt` 的 `pickLocalFolder`）接到首启卡的 `onOpenSettings`，点击直接打开系统 SAF 选择器，不经过设置页。2026-12-03 版本里按钮写的是「去设置选文件夹」，与动作不符；当前源码已改为按状态显示「选择本地文件夹」「更换文件夹」「重新授权文件夹」等，帮助文字也写明「按钮直接打开系统文件选择器」。执行时按「直接打开选择器」记录，并记下按钮当次显示的文字。
2. **App 不暴露 Microsoft 租户类型**：只能从同意页/Azure 配置人工记录 `accountType`；不能把「登录成功」自动当成 `personal`。
3. **首启标题**已统一为「开始阅读：1 条必做，2 条可选」（H-8 已按三路径收敛）。

---

## 4. 路径 A：只读 Zotero Key（不配置 PDF 来源）

### 4.1 目标

在干净安装上，只用只读 Zotero API Key 完成首次同步，离线浏览文献条目、分组、标签、笔记与批注；不配置 OneDrive，也不选本地文件夹。

### 4.2 执行步骤

| # | 操作 | 预期（可观察） | 证据 | 结果 |
|---|---|---|---|---|
| A1 | 干净安装后首次启动 | 进入空文库；出现首启卡「开始阅读：1 条必做，2 条可选」/「只读：本 App 不会修改你的 Zotero 文库」；路径 1 徽章「必做」，未配置的路径 2/3 徽章「可选」；无旧账号/旧文件夹 | 截图 | `notCovered` |
| A2 | 点路径 1「去粘贴 Key」 | 打开设置并聚焦「Zotero 文库」卡片；OneDrive 卡片无账号状态框；本地文件夹路径为空 | 截图 | `notCovered` |
| A3 | 在 `zotero.org/settings/keys/new` 创建只读 Key（外部步骤） | 只勾 `Allow library access` + `Allow notes access`；不勾 `Allow write access`；Default Group Permissions `None`；Key 只显示一次 | 截图（遮 Key） | `notCovered` |
| A4 | 粘贴 Key →「验证并保存」 | 输入框为密码遮罩；验证中显示「正在验证…」；按钮禁用；不把 Key 写入日志/UI | 录屏 | `notCovered` |
| A5 | 验证成功 | snackbar「Zotero 已连接：&lt;username&gt; · 只读验证通过」；卡片徽章「只读已验证」；提示「Key 已验证 · 下一步：点「立即同步」…」与「首次同步需要几分钟…」；Key 只显示掩码 | 截图 + snackbar | `notCovered` |
| A6 | 负例：空 Key | 「请先粘贴 Zotero API Key」；不发起网络请求 | 截图 | `notCovered` |
| A7 | 负例：无 notes 权限的 Key | 可保存，但出现警告「此 Key 没有笔记读取权限，同步后「全部笔记」会是空的。请到 zotero.org/settings/keys 勾选 Allow notes access」 | 截图 | `notCovered` |
| A8 | 负例：带 write 权限的 Key | 可保存，但出现警告「这个 Key 可能带有写权限…仍建议…新建一个只勾选 Allow library access 与 Allow notes access 的 Key」；安全状态显示「含写权限（建议换用只读 Key）」 | 截图 | `notCovered` |
| A9 | 负例：无 library 权限/已撤销 Key | 验证/同步失败，提示「Zotero API Key 无效或权限不足，请在设置中检查 Key」；不写入文库 | 截图 + snackbar | `notCovered` |
| A10 | 点「立即同步」 | 出现进度条与「首次同步 · 已处理 x / N 条」；N 是 Zotero 对象总数（论文 + 附件 + 笔记 + 批注），不是论文篇数；保持前台几分钟不崩 | 录屏 + 进度文案 | `notCovered` |
| A11 | 等待首次同步完成 | snackbar 显示首次同步完成文案；首启卡消失；侧栏「全部文献」「全部笔记」出现非零计数；设置显示「上次同步」；「同步版本」>0 | 截图 | `notCovered` |
| A12 | 打开一条带 HTML 笔记/批注的文献 | 摘要、笔记、批注可读；外链可点；断网后仍可读；不触发 OneDrive 登录 | 录屏 | `notCovered` |
| A13 | 离线重开：飞行模式 → 强制停止 → 重开 | 文库/分组/笔记/批注仍可浏览；「立即同步」失败但不崩溃、不清空文库；提示网络错误（原文记录，例如「网络不稳定，连接 Zotero 超时或中断」） | 录屏 + snackbar | `notCovered` |
| A14 | 恢复网络 → 重试同步 | 同步成功；失败状态清除；已读/阅读进度不丢 | 录屏 | `notCovered` |
| A15 | 更换 Zotero 账号/Key（负例） | 若新 Key 属于另一个 Zotero 用户，App 清空本地文库和已下载 PDF 缓存后按新账号全量同步；同步进行中不能更换 Key | 截图 | `notCovered` |

### 4.3 成功标准

- **S-A1**：只读 Key 验证后徽章为「只读已验证」，不是「含写权限」。
- **S-A2**：首次同步完成后，条目、分组、笔记、批注计数均 >0，且首启卡消失。
- **S-A3**：飞行模式 + 强制停止 + 重开后，已同步内容仍可离线阅读。
- **S-A4**：全程不出现 OneDrive 登录、不选本地文件夹、不产生任何 Zotero 写请求。

### 4.4 恢复剧本

| 情况 | 预期 | 恢复 |
|---|---|---|
| 空 Key/格式错误 | 「请先粘贴 Zotero API Key」或对应错误 | 重新粘贴只读 Key |
| Key 无 library 权限/已撤销 | 「Zotero API Key 无效或权限不足，请在设置中检查 Key」（`ZoteroSyncRepository.kt`） | 到 zotero.org 新建或恢复 Key |
| Key 无 notes 权限 | 保存成功但「全部笔记」为空；出现 notes 警告 | 补勾 `Allow notes access` 后重新验证；必要时「重新拉取全部」 |
| Key 带 write 权限 | 保存成功但出现写权限警告 | 换严格只读 Key；App 仍只发只读请求 |
| 同步中换 Key | 「同步进行中，完成后再更换 API Key」 | 等同步结束 |
| 网络中断 | 「网络不稳定，连接 Zotero 超时或中断」/「连接 Zotero 失败，请检查网络后重试」 | 恢复网络后点「重试」或「立即同步」 |
| 429/5xx | 「Zotero 请求过于频繁，请稍后重试」/「Zotero 服务器暂时不可用，请稍后重试」 | 稍后重试，不连续点 |
| 清除全部数据 | 删 Key、文库、PDF 缓存；回首启；需重新配置（清除前导出的配置备份可以导回凭据与偏好） | 只在确认要清空时使用 |

**换浏览器/粘贴回调/同意页拒绝**：路径 A 没有 OAuth，**不适用**。等价恢复是「在电脑或其他浏览器创建 Key 后粘贴」，不是漏项。

---

## 5. 路径 B：本地 SAF 文件夹（不登录 OneDrive）

### 5.1 目标

在路径 A 的文库基础上，用系统文件选择器把手机本地的 `Zotero/storage` 副本授权给 App；打开从未打开过的 PDF 时能从本地读取并在飞行模式下渲染，不依赖 OneDrive 登录或网络。

### 5.2 执行步骤

| # | 操作 | 预期（可观察） | 证据 | 结果 |
|---|---|---|---|---|
| B1 | 完成路径 A；确认 OneDrive 未登录 | 设置页 OneDrive 卡片无账号状态框；本地文件夹路径为空；文库/笔记可用 | 截图 | `notCovered` |
| B2 | 设置 → OneDrive 卡片 → 展开「本地文件夹 PDF（可选）」 | 显示说明「如果手机上已有 Zotero/storage 的本地副本…」与「选择文件夹」按钮 | 截图 | `notCovered` |
| B3 | 点「选择文件夹」，在系统选择器中选 **`storage` 目录本身** | 系统文件选择器打开；选中后返回 App；不申请广泛存储权限 | 录屏 | `notCovered` |
| B4 | 观察授权状态 | 显示「已授权读取文件夹：&lt;显示名&gt;」；按钮变「重新选择文件夹」；出现「取消使用本地文件夹」；snackbar「已连接本地文件夹，打开 PDF 时优先从本地读取」 | 截图 + snackbar | `notCovered` |
| B5 | 负例：选父目录 `Zotero`（或某个 `<附件Key>` 子目录） | 可能仍显示「已授权」，但打开 PDF 找不到 `<root>/<KEY>`，回退/失败；不假装成功 | 录屏 | `notCovered` |
| B6 | 选一篇**从未打开过**的带 PDF 文献；先开飞行模式，再点 PDF | 不出现下载进度；PDF 成功打开并渲染；不提示「需要先连接 PDF 来源」；不提示「未缓存，打开时下载」 | 录屏 + 截图 | `notCovered` |
| B7 | 关闭阅读器，重开同一 PDF | 打开成功；阅读页码/进度保持（若之前翻过页） | 录屏 | `notCovered` |
| B8 | 查看附件卡片/详情文案 | 已读 PDF 显示本地/离线状态；不再显示「需连接 OneDrive 或本地文件夹」 | 截图 | `notCovered` |
| B9 | 保持飞行模式，重启设备 → 重开 App → 打开同一 PDF | SAF 持久授权跨重启仍有效；PDF 可读；无需重新登录 OneDrive | 录屏 | `notCovered` |
| B10 | 在系统选择器点取消/返回（首次授权，尚无路径） | 不保存路径；给出「还没有选择本地文件夹；可在设置 → OneDrive 卡片展开「本地文件夹 PDF（可选）」后重新选择」并聚焦 OneDrive；不崩溃 | 截图 | `notCovered` |
| B11 | 已有路径时点「重新选择文件夹」再取消 | 保留原授权与路径；snackbar「已保留原先选择的本地文件夹」；不崩溃 | 截图 | `notCovered` |
| B12 | 系统回收持久 URI 权限（换机/系统清理/手动撤销） | 设置页显示「文件夹「…」的读取权限已失效，请重新选择。」；打开 PDF 时跳过失效路径，按「缓存 → OneDrive」回退 | 截图 | `notCovered` |
| B13 | 点「取消使用本地文件夹」 | snackbar「已取消使用本地文件夹，PDF 将从 OneDrive 下载」；授权状态消失；持久权限被释放 | 截图 | `notCovered` |
| B14 | 只读性与原件保护 | App 只读；本地原文件不被修改、移动、删除（对比操作前后哈希/修改时间） | 截图/哈希 | `notCovered` |
| B15 | 清除全部数据后重开 | 文库/笔记/PDF 缓存清空；回首启；文件夹授权释放、路径为空；原文件仍在 | 截图 | `notCovered` |

### 5.3 成功标准

- **S-B1**：未登录 OneDrive 也能完成本地文件夹授权，并显示「已授权读取文件夹」。
- **S-B2**：从未打开过的 PDF 在**飞行模式**下能打开并渲染——这是本地读取的强证据，排除了网络下载和已有缓存。
- **S-B3**：打开 PDF 时不出现下载进度/流量提示；不自动触发 OneDrive 登录。
- **S-B4**：重启/强制停止后仍能打开；页码/进度保持。
- **S-B5**：选错目录时不应假装成功；应回退或给出可理解的失败提示，并可通过重新选择修复。
- **S-B6**：取消使用/清除全部数据后授权被释放；原文件不被修改。

### 5.4 恢复剧本

| 情况 | 预期 | 恢复 |
|---|---|---|
| 选择器取消（首次） | 不保存；提示去设置重新选择 | 重新点「选择文件夹」，选 `storage` 本身 |
| 选择器取消（已有路径） | 保留原授权；提示「已保留原先选择的本地文件夹」 | 无需处理；或重新选择 |
| 权限被回收 | 设置页失效横幅；打开 PDF 不改走 OneDrive，只用已复制的缓存副本，没有缓存就提示到设置重新选择文件夹（2026-12-05 更正，此前写“回退缓存/OneDrive”） | 重新选择 `storage`；不再需要则「取消使用本地文件夹」 |
| 目录被移动/重命名/删除但授权还在 | 设置页会探测文件夹根目录：删除、移走或提供方不可用时显示「当前无法访问…请重新选择」，只改名时可能仍显示「已授权」；打开 PDF 时根目录访问不到就只用缓存副本并提示重新选择，根目录仍在但找不到 Key 子目录才回退到缓存/OneDrive | 重新选择实际存在的 `storage`；不要只看授权条 |
| 直接路径不可读 | 「系统不允许直接读取「…」。请点下方「重新选择文件夹」，改用系统文件选择器授权；应用不会自动改从 OneDrive 下载。」 | 不要手输文件系统路径；用系统选择器 |
| 选错层级 | 授权成功但打开 PDF 找不到 `<root>/<KEY>` | 重选 `storage`；确认直接子目录名是附件 Key |
| 文件名大小写/NFC 差异且多候选 | App 跳过镜像并回退，不会随便取第一个 | 保留一个规范文件；让文件名与 Zotero 附件记录一致 |
| 0 字节/隐藏/目录/文件名不匹配 | 不会被当作 PDF | 重新同步/复制正确文件 |
| 重启后权限失效 | 失效横幅 | 按「权限被回收」重选 |

**换浏览器/同意页拒绝/粘贴回调**：路径 B 是系统 `OpenDocumentTree`，不是 OAuth，**不适用**。替代恢复：OEM 文件管理器/选择器异常时换系统「文件」或标准 DocumentsUI；不要把 `zoterood://oauth/callback...` 粘到文件夹路径或任何输入框（它不会被识别为目录，且含一次性授权码）。

---

## 6. 路径 C：自填 Azure Client ID + Microsoft 个人账号

### 6.1 目标

在干净安装上，用户自填 Azure 应用 Client ID，通过系统浏览器完成 Microsoft **个人账号**的 `Files.Read` 只读授权；App 按附件 Key 从 OneDrive 下载 PDF，下载后可离线重开。

### 6.2 Azure 侧前置（执行者准备）

1. 用个人 Microsoft 账号登录 Azure Portal → Microsoft Entra ID → 应用注册 → 新注册。
2. 名称自定义；**受支持的账户类型选「仅个人 Microsoft 账户」**。
3. 平台选「公共客户端/本机（移动和桌面应用程序）」；重定向 URI 精确填 `zoterood://oauth/callback`。
4. 不创建 Client Secret；只复制「应用程序(客户端) ID」。
5. 确认 OneDrive 里存在 `Zotero/storage/<附件Key>/<文件名>.pdf`，且该附件已在 Zotero 元数据中同步到手机。
6. 记录 Client ID（公开标识，不是密码；仍避免公开截图）。

> App 固定使用 `https://login.microsoftonline.com/consumers/oauth2/v2.0`（`Contracts.kt:118`），只支持个人 Microsoft 账户；工作/学校账号应失败。同意页只应出现 `Files.Read User.Read offline_access`（`Contracts.kt:123`），不应出现写权限。

### 6.3 执行步骤

| # | 操作 | 预期（可观察） | 证据 | 结果 |
|---|---|---|---|---|
| C1 | 完成路径 A；确认未选择本地文件夹 | OneDrive 卡片无账号状态框；本地文件夹路径为空；文库/笔记可用 | 截图 | `notCovered` |
| C2 | 设置 → OneDrive 卡片；粘贴 Client ID | 输入框接受 GUID；非 GUID 出现格式错误；帮助文案「在 Azure 门户 → 应用注册 → 概述 复制「应用程序(客户端) ID」」 | 截图 | `notCovered` |
| C3 | 核对「登录回调地址：`zoterood://oauth/callback`」并复制 | 文案与 Azure 配置一致；点复制出现「已复制回调地址：…」 | 截图 | `notCovered` |
| C4 | 确认「OneDrive 里的 PDF 文件夹」为 `Zotero/storage`（或实际路径） | 默认值 `Zotero/storage`；保存后提示「OneDrive 路径配置已保存」 | 截图 | `notCovered` |
| C5 | 点「登录 OneDrive」 | 打开系统浏览器（优先 Edge/Chrome 等可信 Custom Tabs；无则默认浏览器）；等待面板「正在等待浏览器完成 OneDrive 登录…」；有标签时「已打开 &lt;浏览器&gt;；完成后会自动回到 App。」；登录按钮禁用 | 录屏 + 截图；记录 `browser` | `notCovered` |
| C6 | 在浏览器登录**个人** Microsoft 账号，查看同意页 | 官方 Microsoft 域名；账号类型为个人；只请求 `Files.Read`（及 `User.Read`/`offline_access`）；无写权限文案；不要求 Client Secret | 截图（遮账号）；记录 `accountType=personal` | `notCovered` |
| C7 | 点同意/接受 | 浏览器自动回跳 `zoterood://oauth/callback?...`；App 先「正在完成 OneDrive 登录…」，随后「OneDrive 已连接：&lt;账号&gt;」；等待面板消失 | 录屏 + snackbar；记录 `callbackResult=auto_success` | `notCovered` |
| C8 | 观察账号卡片 | 显示账号名/邮箱；徽章「只读授权 · 已验证」；不出现「授权包含写权限」 | 截图 | `notCovered` |
| C9 | 同意页点「取消/拒绝」并返回 `access_denied` | snackbar「已取消 OneDrive 授权登录。」；等待面板结束；不写入 token；不显示已连接 | 截图 + snackbar；记录 `callbackResult=access_denied` | `notCovered` |
| C10 | 关闭浏览器页面/标签，不完成同意 | 没有回调；等待面板保持到 10 分钟 TTL 后自动消失；不会假装登录成功；不写入 token | 录屏；记录 `callbackResult=no_callback_ttl` | `notCovered` |
| C11 | 等待面板点「取消」（App 内取消） | snackbar「已取消 OneDrive 登录」；等待面板结束；若原本已登录，旧 token 保留、账号状态不被破坏 | 截图；记录 `callbackResult=app_cancelled` | `notCovered` |
| C12 | 同意页报 `consent_required`/`interaction_required` | 「OneDrive 需要重新确认授权，请重试登录。」；不写入 token | 截图 | `notCovered` |
| C13 | 同意页报 `invalid_client`/`unauthorized_client` | 「OneDrive 应用配置无效，请核对 Azure 应用 ID 与登录回调地址。」 | 截图 | `notCovered` |
| C14 | 等待面板点「换浏览器」→ 系统 Chooser | Chooser 标题「选择浏览器打开 Microsoft 登录页」；选 Edge/Chrome 后新浏览器打开登录页；App 重新进入等待；旧浏览器旧回调因 state/PKCE 不匹配被拒 | 录屏；记录 `browser` 与实际选择 | `notCovered` |
| C15 | 换浏览器后完成任务，或 Chooser 被取消 | 完成任务：自动回跳成功；Chooser 取消：新 PKCE 会话已生成但无浏览器页面，等待面板可能仍在；点「取消」后重新登录可干净重来，不粘贴切换前旧回调 | 录屏 + snackbar | `notCovered` |
| C16 | 无可用浏览器 | snackbar「没有可用的浏览器，打不开 OneDrive 登录页」 | 截图 | `notCovered` |
| C17 | 浏览器已完成授权但未自动回跳；地址栏有完整 `zoterood://oauth/callback?...&code=...&state=...`；展开「登录后没有自动跳回 App？」→ 粘贴 →「完成登录」 | 输入框密码遮罩；成功后「正在完成 OneDrive 登录…」→「OneDrive 已连接：&lt;账号&gt;」；输入框清空；剪贴板匹配内容被清理 | 录屏；记录 `callbackResult=paste_success` | `notCovered` |
| C18 | 粘贴错误前缀/缺 `code`/缺 `state` | 输入框下方错误：应以 `zoterood://oauth/callback` 开头 / 缺少 `code=` / 缺少 `state=`；「完成登录」禁用 | 截图 | `notCovered` |
| C19 | 粘贴无会话/超过 10 分钟/旧链接 | 分别提示「没有进行中的 OneDrive 登录，或已超过 10 分钟…」/「本次登录已超过 10 分钟…」/「链接与本次登录不匹配（可能复制了旧的链接）…」 | 截图；记录 `callbackResult=paste_rejected:<reason>` | `notCovered` |
| C20 | 打开一篇从未下载过的带 PDF 文献 | 附件卡片显示下载进度；下载完成后 PDF 在阅读器打开；可翻页；不修改云端文件 | 录屏 | `notCovered` |
| C21 | 关闭阅读器，查看附件状态 | 显示「已离线」/缓存大小；再次打开不重新下载 | 截图 | `notCovered` |
| C22 | 离线重开：飞行模式 → 强制停止 → 重开 → 打开已缓存 PDF | 成功打开；文库/笔记可浏览；账号状态仍显示已连接（token 持久化） | 录屏 | `notCovered` |
| C23 | 飞行模式下打开一篇**从未下载**的 PDF | 失败但不崩溃；提示「网络连接失败或超时，请稍后重试」或「OneDrive 下载失败，请稍后重试」；不清空已缓存 PDF | 截图 + snackbar | `notCovered` |
| C24 | 恢复网络，重试 C23 | 下载成功并打开；失败状态清除 | 录屏 | `notCovered` |
| C25 | 离线期间 token 刷新失败（可选，需制造） | 提示「连接 OneDrive 认证服务失败，请检查网络后重试。」；不清空 token、不要求重新登录；恢复网络后重试成功 | 截图 | `notCovered` |
| C26 | 退出登录/重新登录 | 「退出登录」后账号框消失；已下载 PDF 仍可读；文库/笔记不受影响；再登录用 `prompt=select_account` 强制账号选择 | 截图 | `notCovered` |

### 6.4 成功标准

- **S-C1**：Client ID 可保存；空值点登录被拒并提示「请先填写 Azure 应用 ID」（`MainViewModel.kt`）。
- **S-C2**：登录只在系统浏览器完成；App 全程不接触 Microsoft 密码；同意页只显示只读权限范围。
- **S-C3**：`accountType=personal`；浏览器能自动回跳；App 显示「OneDrive 已连接：&lt;账号&gt;」；徽章「只读授权 · 已验证」，不是「无法核验范围」或「授权包含写权限」。
- **S-C4**：至少 1 个 PDF 能从 OneDrive 下载并在内置阅读器打开；附件卡片显示「已离线」。
- **S-C5**：飞行模式 + 强制停止 + 重开后，已缓存 PDF 可打开；未缓存 PDF 失败提示可理解、不崩溃、不清缓存；恢复网络后可重试成功。
- **S-C6**：同意页拒绝/取消后没有 token 写入；App 内取消不破坏已登录账号；换浏览器后旧回调不能复用。
- **S-C7**：粘贴回调与浏览器回调走同一套 scheme/state/TTL/一次性校验；粘贴不能绕过校验。
- **S-C8**：全程只发只读请求；不出现写/删 OneDrive 的行为；token 不出现在日志/崩溃记录/UI。

### 6.5 同意页拒绝/取消：判定前提

**只有 Microsoft 返回 `error=access_denied` 才算「拒绝授权」分支通过。** 如果只是关闭浏览器页面、没有回调，属于「未回跳」，按 C10/C14/C17 处理，不要记成 `access_denied`。同意页的按钮文案随账号/应用变化；无论写「取消」还是「拒绝」，以回调里是否出现 `error=access_denied` 为准，并记录实际按钮文字。

| 情况 | 预期提示（原文） | 恢复 |
|---|---|---|
| 同意页点「取消/拒绝」并返回 `access_denied` | 「已取消 OneDrive 授权登录。」（`OneDriveAuthManager.kt`） | 重新点「登录 OneDrive」；确认选对个人账号；仍拒绝则改用路径 B |
| 关闭浏览器页面，没有回跳 | 等待面板保持到 10 分钟 TTL 后消失（`OneDriveAuthManager.kt`、`MainViewModel.kt`） | 点「换浏览器」重试，或把完整回调链接粘贴回来（C17）；超时后重新登录 |
| 同意页报 `consent_required`/`interaction_required`/`login_required` | 「OneDrive 需要重新确认授权，请重试登录。」（`OneDriveAuthManager.kt`） | 重新登录；检查账号状态 |
| 同意页报 `invalid_client`/`unauthorized_client`/`invalid_scope` | 「OneDrive 应用配置无效，请核对 Azure 应用 ID 与登录回调地址。」（`OneDriveAuthManager.kt`） | 核对 Client ID、重定向 URI、账户类型 |
| 已登录状态下重新授权被拒绝 | 旧 token 不应被写坏；账号状态保持原样或按提示重新登录 | 「退出登录」→ 重新登录；必要时到 Microsoft 账号「应用与服务权限」撤销后重授权 |
| App 内「取消」 | 「已取消 OneDrive 登录」；不是 `access_denied`；保留已登录账号 token（`MainViewModel.kt`） | 重新发起登录；不要连续点登录制造多个会话 |

### 6.6 换浏览器

1. 等待面板点「换浏览器」（`SettingsScreen.kt`）：App 重新生成 authorize intent，并用系统 Chooser 让用户选浏览器（`MainScreen.kt`、`OAuthBrowserLauncher.kt`）。
2. 选 Edge 或 Chrome（可信列表顺序 Edge → Chrome → Chrome beta/dev → Firefox → Brave → Samsung → Opera；`OAuthBrowserLauncher.kt`）。
3. 预期：新浏览器打开 Microsoft 登录页；App 重新进入等待；旧浏览器旧回调因新 state/PKCE 不匹配被拒（`OneDriveAuthManager.kt`）。
4. 完成登录后应自动回跳；若仍不回跳，走 C17 粘贴回调。
5. **Chooser 被取消**：新的 authorize intent/PKCE 已生成，但浏览器没打开；等待面板可能仍显示。点「取消」后再「登录 OneDrive」可干净重来；不要粘贴切换前的旧回调。
6. **无浏览器**：「没有可用的浏览器，打不开 OneDrive 登录页」（`MainScreen.kt`）。
7. **OEM 浏览器拦截自定义 scheme**：不要反复重试同一浏览器；换 Edge/Chrome，或粘贴回调，或改用路径 B。
8. **记录**：Chooser 路径 App 标签通常为空（`OAuthBrowserLauncher.kt:93` 返回 `Launched("","")`），不要因为标签为空判失败；人工记录实际选择的浏览器与包名。

### 6.7 粘贴回调

**适用条件**：浏览器已完成 Microsoft 授权，但 `zoterood://oauth/callback` 没交回 App；地址栏/错误页仍保留完整链接（含 `code=` 与 `state=`）。如果地址栏停在 `account.live.com` 且没有 `code`/`state`，这个通道拿不到授权码，直接走 6.6 或路径 B。

步骤：

1. 回到 App → 设置 → OneDrive 卡片 → 展开「登录后没有自动跳回 App？」（`SettingsScreen.kt`）。
2. 在「粘贴登录回调地址（zoterood://oauth/callback…）」中粘贴完整链接；输入框是密码遮罩（`SettingsScreen.kt`）。
3. 点「完成登录」（`SettingsScreen.kt`）。
4. 预期：与浏览器回调同一套校验（scheme/host/path、state 常量时间比较、10 分钟 TTL、一次性消费 PKCE）；成功后「正在完成 OneDrive 登录…」→「OneDrive 已连接：&lt;账号&gt;」；输入框清空，剪贴板中匹配内容被清理。
5. 失败时按表处理；不要重复粘贴同一个旧链接。

| 输入/状态 | 预期提示（原文） | 恢复 |
|---|---|---|
| 不是 `zoterood://oauth/callback` 开头 | 输入框错误「链接应以 zoterood://oauth/callback 开头…」；按钮禁用；若绕过 UI 提交，snackbar「没有识别到登录链接：请复制以 zoterood://oauth/callback 开头的完整地址」 | 回浏览器复制正确链接；或换浏览器 |
| 缺少 `code=` | 「链接缺少 code=… 参数，可能只复制了一部分。请重新打开登录链接，或点「重新登录 OneDrive」。」 | 复制完整链接；重新登录 |
| 缺少 `state=` | 「链接缺少 state=… 参数。请复制浏览器地址栏里的完整回调链接，不要手动拼接。」 | 复制完整链接 |
| 没有进行中的登录 / 已超过 10 分钟 | 「没有进行中的 OneDrive 登录，或已超过 10 分钟。请先点「登录 OneDrive」，再粘贴最新的链接」 | 先发起新会话，再粘贴最新链接 |
| 超过 10 分钟 TTL | 「本次登录已超过 10 分钟，请重新点击「登录 OneDrive」后再试」 | 重新登录；不复用旧链接 |
| 旧链接/别的会话/state 不匹配 | 「链接与本次登录不匹配（可能复制了旧的链接）。请重新点击「登录 OneDrive」，完成后立即复制最新地址」 | 重新登录，复制最新地址；旧链接作废 |
| 另一个登录结果正在处理 | 「正在处理另一个登录结果，请稍候…」 | 等当前处理结束；不要并发粘贴 |
| 链接里没有 `code`（解析后） | 「登录结果里没有授权码，请复制完整的链接后重试」；此失败会消费当前 PKCE 会话 | 重新登录；或改用路径 B |

**安全要求**：不要把回调链接发到聊天工具、issue、邮件或本文档；它含一次性授权码。粘贴成功后确认输入框已清空、剪贴板无残留；如果 App 未清理，手动清空并记为观察项。粘贴通道不绕过 state/TTL/一次性消费；如果它反而能绕过，记 **`fail`（高）**。

### 6.8 离线重开

1. 完成 C20/C21（至少一个 PDF 已缓存）。
2. 开飞行模式 → 强制停止 → 重开。
3. 打开已缓存 PDF：预期成功；文库/笔记正常；账号状态仍显示已连接（本地 token 仍在）。
4. 打开未缓存 PDF：预期失败但不崩溃；提示「网络连接失败或超时，请稍后重试」/「OneDrive 下载失败，请稍后重试」；不清空已缓存 PDF（`OneDriveFileManager.kt`）。
5. token 在离线期间过期：刷新失败提示「连接 OneDrive 认证服务失败，请检查网络后重试。」（`OneDriveAuthManager.kt`）；这是暂时性网络错误，不应清空 token 或要求重新登录。恢复网络后重试应成功。
6. 服务端返回 `invalid_grant` 等需要重新授权的错误：提示「OneDrive 登录已过期，请重新登录 OneDrive。」（`OneDriveAuthManager.kt`）；若刷新令牌不存在，提示「OneDrive 登录已过期，请前往「设置」重新登录 OneDrive」（`OneDriveAuthManager.kt`）。此时才需要重新登录。
7. token 过期分支需要等 access token 到期（约 1 小时）或在测试构建中缩短有效期；如果无法制造，标 `notCovered`，不要用飞行模式下的普通下载失败代替。
8. 若强制停止发生在**等待浏览器**期间：重开后 10 分钟内等待面板应恢复，浏览器标签未知；超过 TTL 面板消失（`MainViewModel.kt`）。记录这一分支。

### 6.9 Client ID / Azure 配置错误

| 现象 | 预期提示 | 恢复 |
|---|---|---|
| Client ID 为空 | 「请先填写 Azure 应用 ID」（`MainViewModel.kt`） | 填入 Azure 概述页的 Application (client) ID |
| Client ID 非 GUID | 输入框错误「这不像 Azure 应用 ID。它应是 8-4-4-4-12 的 GUID…不要复制目录(租户) ID 或客户端密码。」 | 从 Azure 概述页复制正确值 |
| Client ID 错/应用不存在 | 浏览器错误页（AADSTS）或 App「OneDrive 应用配置无效，请核对 Azure 应用 ID 与登录回调地址。」 | 核对 Client ID；确认应用未删除 |
| 重定向 URI 不匹配 | 浏览器停在 Microsoft 错误页，通常没有回调；App 等待到 TTL | 在 Azure「身份验证」→「移动和桌面应用程序」添加 `zoterood://oauth/callback`；保存后重新登录 |
| 用了工作/学校账号 | 登录页可能拒绝或报租户错误 | 改用个人 Microsoft 账号；确认 Azure 账户类型为「仅个人」 |
| 改了 Client ID 后旧回调回来 | 「OneDrive 授权应用 ID 已更改，请重新登录 OneDrive。」（`OneDriveAuthManager.kt`） | 重新登录；旧回调作废 |

### 6.10 路径/文件找不到

| 现象 | 预期提示 | 恢复 |
|---|---|---|
| OneDrive 路径写错 | 附件卡片「OneDrive 里找不到这个 PDF」；解析层「OneDrive 中找不到这个 PDF，请检查路径与文件名」 | 核对 `Zotero/storage`；保存路径后重开/重下 |
| 电脑端 Zotero 未同步附件到 OneDrive | 同上 | 先在电脑端完成 Zotero → OneDrive 同步；确认 `<KEY>/<文件名>` 存在 |
| 401/登录过期 | 「OneDrive 登录已过期，请前往「设置」重新授权」 | 重新登录；不清空文库 |
| 429/503 | 「OneDrive 请求过于频繁，请稍后再试」/下载失败提示；可能自动重试一次 | 稍后重试；不要连续点 |
| PDF 受密码保护 | 「此 PDF 受密码保护，内置只读阅读器暂不支持解密」 | 用附件菜单「用外部阅读器打开」；已知限制 |
| 本地缓存被清/被 LRU 淘汰 | 可能「PDF 文件不存在：&lt;文件名&gt;」，也可能重新下载 | 点「重新下载」；不要清空全部数据 |

---

## 7. 运行记录台账

> 本轮所有行均为 **`notCovered`**。执行时每次运行填一行；一行只对应一次干净安装/一次账号状态。`accountType`/`browser`/`callbackResult` 是必填字段，未知填 `unknown`/`none`/`not_run`。

| Run ID | 路径 | 场景 | `accountType` | `browser` | `callbackResult` | 结果 |
|---|---|---|---|---|---|---|
| FA-A-01 | A | 只读 Key 正常同步 + 离线重开 | `N/A`（Zotero 账号，非 Microsoft） | `N/A` | `N/A` | `notCovered` |
| FA-A-02 | A | 负例 Key（无 library/无 notes/write/撤销） | `N/A` | `N/A` | `N/A` | `notCovered` |
| FA-B-01 | B | 本地 `storage` 授权 + 飞行模式读 PDF + 重启 | `N/A` | `N/A`（系统选择器） | `N/A` | `notCovered` |
| FA-B-02 | B | 选错层级/取消/权限回收/取消使用 | `N/A` | `N/A` | `N/A` | `notCovered` |
| FA-C-01 | C | 个人账号 + 自填 Client ID 正常登录 | `personal`（待确认） | `Edge`/`Chrome`（待确认） | `auto_success`（待确认） | `notCovered` |
| FA-C-02 | C | 同意页拒绝/取消 → `access_denied` | `personal`（待确认） | 待记录 | `access_denied`（待确认） | `notCovered` |
| FA-C-03 | C | 关闭浏览器不回调 → TTL / App 内取消 | `personal`（待确认） | 待记录 | `no_callback_ttl` / `app_cancelled` | `notCovered` |
| FA-C-04 | C | 等待面板「换浏览器」→ Chooser | `personal`（待确认） | `chooser` + 实际浏览器 | `auto_success` / `no_callback` | `notCovered` |
| FA-C-05 | C | 粘贴完整回调 → 成功 | `personal`（待确认） | 实际浏览器 | `paste_success`（待确认） | `notCovered` |
| FA-C-06 | C | 粘贴错误前缀/缺 code/缺 state/TTL/state 不匹配 | `personal`（待确认） | 实际浏览器 | `paste_rejected:<reason>` | `notCovered` |
| FA-C-07 | C | 下载 PDF + 离线重开（已缓存/未缓存） | `personal`（待确认） | 实际浏览器 | `auto_success`/`paste_success` | `notCovered` |
| FA-C-08 | C | token 刷新离线失败/重新授权 | `personal`（待确认） | 实际浏览器 | 不适用 | `notCovered` |

### 7.1 单次运行记录模板

```text
Run ID:
日期/时间:
路径: A / B / C
App: versionName / versionCode / 来源 APK（debug 或 rehearsal）
设备: 机型 / Android API / 屏幕形态
网络: Wi-Fi / 蜂窝 / 飞行模式
accountType: personal / work_or_school / unknown（依据：同意页 / 邮箱域名 / Azure 配置）
browser: 名称 + 包名（Edge=com.microsoft.emmx，Chrome=com.android.chrome；Chooser 记实际选择）
callbackResult: auto_success / access_denied / no_callback_ttl / app_cancelled / paste_success / paste_rejected:<reason> / config_error / no_browser / not_run
结果: notCovered / pass / fail / blocked
证据: 截图/录屏路径（脱敏）
备注: 原文 snackbar / 与预期差异
```

---

## 8. 跨路径恢复矩阵

| 事件 | 路径 A（Zotero） | 路径 B（本地 SAF） | 路径 C（OneDrive） |
|---|---|---|---|
| 拒绝/撤销授权 | Key 无 library → 重建 Key；无 notes → 补权限后「重新拉取全部」；带 write → 换只读 Key；撤销/403 → 新 Key | 选择器取消 → 不保存/保留原路径；权限失效 → 重新选择；目录不可读 → 重选 `storage`；不再用 → 取消本地文件夹 | `access_denied` → 重新登录；关闭页面 → 换浏览器/粘贴回调/TTL；配置错误 → 修 Azure |
| 换浏览器 | `N/A`；在电脑/其他浏览器创建 Key 后粘贴 | `N/A`；换系统文件选择器/DocumentsUI | 等待面板「换浏览器」→ Chooser → Edge/Chrome；新 state/PKCE；旧回调作废 |
| 粘贴回调 | `N/A`；粘了也只会验证失败 | `N/A`；不要把回调当目录 | 设置 → OneDrive → 展开粘贴框 → 完整 `zoterood://oauth/callback?code=...&state=...` → 完成登录；10 分钟内；错误按 NO_SESSION/EXPIRED/STATE_MISMATCH 处理 |
| 离线重开 | 本地 Room 可读；同步失败有重试；不清数据 | 飞行模式下从未打开过的 PDF 可读（强证据）；权限失效则回退/提示 | 已缓存 PDF 可读；未缓存失败可重试；token 刷新网络错误不清 token |
| 清除全部数据 | 删 Key/文库/PDF；需重配 | 释放 SAF 授权；原文件不删；需重选 | 删 token/Client ID/文库/PDF；需重新登录 |
| 卸载重装 | 系统备份不可用（`allowBackup=false`）；卸载前导出的配置备份可恢复 Key 与偏好，文库需重新同步，阅读进度丢失（`docs/releasing.md` §7.1） | 授权释放；需重选（配置备份不含 SAF 授权） | 未导出备份则需重新登录，PDF 缓存丢失；有配置备份时可恢复登录 |

---

## 9. 本轮执行状态（不得改写为通过）

### 9.1 状态汇总

| 项 | 数量/结果 |
|---|---|
| 执行的设备用例 | **0** |
| `pass` | **0** |
| `fail` | **0**（没有设备观察，不能凭空记 fail） |
| `notCovered` | 路径 A（A1–A15）、路径 B（B1–B15）、路径 C（C1–C26）全部 |
| 真实 Zotero 账号/Key | 未使用 |
| 真实 Microsoft 个人账号/Azure 应用 | 未使用 |
| 浏览器回跳/换浏览器/粘贴回调 | 未发生 |
| SAF 选择器/持久授权 | 未发生 |
| 安装/卸载/重启/飞行模式 | 未发生 |

### 9.2 撰写时实际做过的静态核对

| 检查 | 命令/读取 | 结果 |
|---|---|---|
| 三路径文案是否被引用 | `rg -n "first_run_path_" app/src/main/java app/src/test` | 退出码 **0**；命中 `ui/sidebar/FirstRunGuideCard.kt`（2026-12-05 复跑为 6 处；行号随源码变动，以命令输出为准），与 `onboarding-test-plan.md` 的旧结论相反 |
| 设置页关键入口文案 | `rg -n -e "登录后没有自动跳回 App" -e "本地文件夹 PDF（可选）" -e "换浏览器" -e "取消使用本地文件夹" app/src/main/java app/src/main/res` | 退出码 **0**（2026-12-05 复跑）；四条文案都能找到：粘贴开关在 `strings.xml`（`settings_paste_callback_toggle`），本地文件夹入口、换浏览器、取消使用在 `SettingsScreen.kt` |
| OAuth 错误映射 | `rg -n -e "access_denied" -e "consent_required" app/src/main/java/io/github/lionelsy/zoteroreader/data/onedrive/OneDriveAuthManager.kt` | 退出码 **0**；命中 `access_denied`、`consent_required` 的映射分支（2026-12-05 复跑仍命中；行号随源码变动，以命令输出为准） |
| adb 可用性 | `command -v adb` | 退出码 **1**（无输出） |
| aapt 可用性 | `command -v aapt` | 退出码 **1**（无输出） |
| 源码快照（撰写时） | `git rev-parse HEAD` | `8e01be1c9e411bb67f7d32b30222563cebb06a54`；该提交现只在本地分支 `archive/pre-public` 上（2026-12-06 `main` 的历史已压缩成一个提交） |
| app 树与候选提交差异（撰写时） | `git diff --stat dca327f..HEAD -- app` | 当时无输出、退出码 **0**（app 源码与候选 `dca327f` 一致）；现在 `main` 相对 `dca327f` 已有差异（2026-12-05：`136 files changed`），这条不再成立 |
| 源码阅读 | `app/build.gradle.kts`、`AndroidManifest.xml`、`strings.xml`、`FirstRunGuideCard.kt`、`UiCopy.kt`、`ItemListPane.kt`、`MainScreen.kt`、`SettingsScreen.kt`、`MainViewModel.kt`、`ZoteroOdApp.kt`、`OneDriveAuthManager.kt`、`OAuthBrowserLauncher.kt`、`OneDriveFileManager.kt`、`ZoteroSyncRepository.kt`、`Contracts.kt` | 仅用于解释预期和定位证据；不是设备证据 |

### 9.3 明确没有运行/没有取证

- 没有运行 `adb install`、`adb uninstall`、`pm list packages`、`am start`、`logcat`、`screencap` 或任何设备命令；宿主无 `adb`（`command -v` 退出码 1）。
- 没有运行 Gradle、Docker、`docker-build.sh`、`assembleDebug`、`assembleRelease`、`testDebugUnitTest`、androidTest。
- 没有登录 Zotero、没有创建/撤销 Key、没有执行首次同步。
- 没有登录 Microsoft、没有创建 Azure 应用、没有拿到 Client ID、没有打开同意页。
- 没有安装 Edge/Chrome、没有触发 Chooser、没有发生 `zoterood://oauth/callback` 回跳。
- 没有打开 SAF 选择器、没有授权文件夹、没有做飞行模式/重启/强制停止。
- 没有截图、录屏、哈希对比或设备日志；本轮没有任何设备证据目录。

---

## 10. 未覆盖 / 不得声称

- 不得声称三条路径在真机上可用、稳定或「已验收」。
- 不得声称只读 Key 的权限组合、首次同步、离线阅读已在真实 Zotero 库验证。
- 不得声称 SAF 目录选择、持久授权、重启后读取、选错目录的回退行为已验证。
- 不得声称 Microsoft 个人账号登录、同意页只读范围、自动回跳、换浏览器、粘贴回调、TTL/state 校验已在真实浏览器验证。
- 不得声称工作/学校账号会被拒绝；本轮没有账号，`accountType` 一律 `unknown`。
- 不得声称 OneDrive 下载、缓存、离线重开、token 刷新失败分支已验证。
- 不得把源码阅读、`rg` 命中或本文档的「预期」列当成 `pass` 证据。
- 不得把演练签名包当成可分发正式包（`dist/` 里目前没有任何 APK）；本文作者未构建、未签名、未安装。

---

## 11. 人工项（needsHuman）

| 编号 | 事项 | 本轮处置 |
|---|---|---|
| H-1 | **真实 Zotero 测试账号 + 只读 Key**：独立测试库、`Allow library access` + `Allow notes access`、不勾 write；另备负例 Key | 未提供；路径 A/B/C 无法执行，全部 `notCovered` |
| H-2 | **Microsoft 个人测试账号**：能登录 `consumers`，OneDrive 内有 `Zotero/storage/<key>/<file>.pdf` 夹具 | 未提供；路径 C 无法执行 |
| H-3 | **Azure 应用注册**：账户类型「仅个人」、公共客户端、重定向 `zoterood://oauth/callback`、无 Client Secret；提供 Client ID 给执行者 | 未提供；路径 C 无法执行 |
| H-4 | **真机/模拟器 + 浏览器**：Android 10+，Edge/Chrome + 一个 OEM 浏览器，系统 DocumentsUI；执行安装、回跳、SAF、飞行模式、重启 | 无设备（`command -v adb` exit 1）；全部 `notCovered` |
| H-5 | **证据审核**：谁审核截图/录屏/日志、是否接受模拟器补充证据、失败后回哪个 owner 修复 | 未指定；本文只定义格式 |
| H-6 | **LICENSE**：本轮临时按 Apache-2.0；正式许可文本与版权人需维护者确认 | 临时默认，未改 `LICENSE` |
| H-7 | **应用名/applicationId**：保留 `Zotero Reader` 与 `io.github.lionelsy.zoteroreader`；是否在首发前改名/改包名 | 临时默认不变 |
| H-8 | **首启文案/交互**：标题已统一为「开始阅读：1 条必做，2 条可选」；路径 2 按钮已改为按状态显示「选择本地文件夹」等，动作仍是直接拉起 SAF 选择器（2026-12-05 核对源码） | 标题与按钮文案都已改；真机表现未验证 |
| H-9 | **`docs/onboarding-test-plan.md` 更新**：已按当前源码更新 §2.1/§2.3（三路径已接线、SAF 从路径 2 直接进入） | 已更新 |
| H-10 | **发布渠道**：首发只准备 GitHub Releases 草稿，不推送、不发布；不提交 F-Droid/Play；不创建远端 tag | 临时默认；未执行任何远端操作 |
| H-11 | **隐私政策**：暂不部署公网 URL，应用内展示本地文本；正式发布前需确认最终文本与联系渠道 | 临时默认 |
| H-12 | **OneDrive Client ID 策略**：继续用户自填 Azure Client ID；公共 Client ID 延期 | 临时默认 |
| H-13 | **release 签名**：只用演练证书（不在仓库内，由维护者提供）；正式 keystore（文件、alias、口令、有效期、保管人、离线备份）由维护者提供 | 未提供；不得当正式包 |
| H-14 | **无设备项**：本文件所有设备项标记 `notCovered`；在设备证据补齐前不得关闭发布设备门 | 已标记 |

---

## 12. 复现本文的静态核对

```bash
cd /path/to/ZoteroOneDriveAndroid

# 当前三路径已被引用（预期退出码 0；旧文档的「无输出/exit 1」已过时）
rg -n "first_run_path_" app/src/main/java app/src/test

# 设置页关键入口（预期退出码 0）
rg -n "登录后没有自动跳回 App|本地文件夹 PDF（可选）|换浏览器|取消使用本地文件夹" \
  app/src/main/java app/src/main/res

# OAuth 错误映射（预期退出码 0）
rg -n "access_denied|consent_required" \
  app/src/main/java/io/github/lionelsy/zoteroreader/data/onedrive/OneDriveAuthManager.kt

# 本轮宿主没有设备工具（预期退出码 1）
command -v adb
command -v aapt

# 源码基线：撰写时 HEAD 是 8e01be1（现只在本地分支 archive/pre-public 上），当时 app 树与候选 dca327f 无差异；
# 现在 main 的 HEAD 不同，app 树相对 dca327f 也已有差异
git rev-parse HEAD
git diff --stat dca327f..HEAD -- app
```

> 这些命令只证明「当前源码里有这些文案/分支」，不证明设备行为。执行剧本时仍需按 §9.3 的未覆盖清单逐项取证。

---

## 附录 A：关键文案与源码锚点

| 主题 | 文案/行为 | 源码 |
|---|---|---|
| 首启标题/副标题 | 「开始阅读：1 条必做，2 条可选」/「只读：本 App 不会修改你的 Zotero 文库」 | `strings.xml` |
| 路径 1 | 「先同步文库与笔记」/「必做」/「去粘贴 Key」 | `strings.xml`、`FirstRunGuideCard.kt` |
| 路径 2 | 「用手机里已有的 PDF」/ 未配置时「可选」，之后按状态显示徽章 / 按钮按状态显示「选择本地文件夹」「更换文件夹」「重新授权文件夹」等 | `strings.xml` 的 `first_run_path_local_title`、`first_run_path_local_body`；`UiCopy.kt` 的 `FirstRunGuideCopy.localFolderStatus` |
| 路径 3 | 「从 OneDrive 按需取 PDF」/「可选」/「去连接」 | `strings.xml`、`FirstRunGuideCard.kt` |
| 三路径 intro | 「先完成第 1 条：连接 Zotero 并同步文库与笔记。第 2、3 条是 PDF 来源，按需选一个或都配，也可以稍后在设置里补上。」 | `UiCopy.kt` 的 `FirstRunGuideCopy.INTRO` |
| 非官方声明 | 「本 App 是非官方客户端…与 Zotero 及 Microsoft 均无隶属或合作关系」 | `strings.xml` |
| Zotero 卡片 | 「Zotero 文库」/「只读：本 App 不会修改你的 Zotero 文库」/「验证并保存」 | `SettingsScreen.kt` |
| 只读徽章 | 「只读已验证」 | `SettingsScreen.kt` |
| 无 notes 警告 | 「此 Key 没有笔记读取权限，同步后「全部笔记」会是空的…」 | `SettingsScreen.kt` |
| 写权限警告 | 「这个 Key 可能带有写权限…」 | `SettingsScreen.kt` |
| OneDrive 卡片 | 「OneDrive（PDF 云端存储）」/「只读：本 App 只能读取 OneDrive 里的 PDF…」 | `SettingsScreen.kt` |
| Client ID 标签 | 「Azure 应用 ID（Client ID）」 | `SettingsScreen.kt` |
| 回调地址 | 「登录回调地址：zoterood://oauth/callback」 | `SettingsScreen.kt` |
| 登录按钮 | 「登录 OneDrive」/「重新登录 OneDrive」 | `SettingsScreen.kt` |
| 等待面板 | 「正在等待浏览器完成 OneDrive 登录…」/「已打开 &lt;浏览器&gt;；完成后会自动回到 App。」 | `SettingsScreen.kt` |
| 换浏览器/取消 | 「换浏览器」/「取消」 | `SettingsScreen.kt` |
| 粘贴开关/字段/按钮 | 「登录后没有自动跳回 App？」/「粘贴登录回调地址…」/「完成登录」 | `strings.xml`、`SettingsScreen.kt` |
| 本地文件夹入口 | 「本地文件夹 PDF（可选）· <状态>」/「选择文件夹」/「重新选择文件夹」/「取消使用本地文件夹」 | `SettingsScreen.kt` |
| 本地授权成功/失效 | 「已授权读取文件夹：…」/「文件夹「…」的读取权限已失效，请重新选择。」 | `SettingsScreen.kt` |
| OAuth 端点/scope | `consumers`；`Files.Read User.Read offline_access`；重定向 `zoterood://oauth/callback` | `Contracts.kt:113-123` |
| OAuth 回调 Activity | scheme `zoterood`、host `oauth`、path `/callback` | `AndroidManifest.xml` |
| `access_denied` | 「已取消 OneDrive 授权登录。」 | `OneDriveAuthManager.kt` |
| `consent_required` | 「OneDrive 需要重新确认授权，请重试登录。」 | `OneDriveAuthManager.kt` |
| 配置错误 | 「OneDrive 应用配置无效，请核对 Azure 应用 ID 与登录回调地址。」 | `OneDriveAuthManager.kt` |
| 会话 TTL | `OAUTH_SESSION_TTL_MS = 10 * 60 * 1000` | `OneDriveAuthManager.kt` |
| 粘贴错误 | NO_SESSION/EXPIRED/STATE_MISMATCH 原文 | `ZoteroOdApp.kt` |
| App 内取消 | 「已取消 OneDrive 登录」；保留已登录 token | `MainViewModel.kt` |
| 本地路径保存 | 「已连接本地文件夹…」/「已取消使用本地文件夹…」 | `MainViewModel.kt` |
| Zotero 401/403 | 「Zotero API Key 无效或权限不足，请在设置中检查 Key」 | `ZoteroSyncRepository.kt` |
| OneDrive 网络错误 | 「网络连接失败或超时，请稍后重试」/「OneDrive 下载失败，请稍后重试」 | `OneDriveFileManager.kt` |
| SAF 查找 | `<root>/<KEY>/<filename>`；持久读权限检查 | `OneDriveFileManager.kt` |
| 浏览器优先级 | Edge → Chrome → …；Chooser 标题 | `OAuthBrowserLauncher.kt` |

## 附录 B：执行顺序速查

```text
干净安装
  └─ A1 首启（三路径卡）
      ├─ A2–A5 只读 Key → 验证 → 只读徽章
      ├─ A6–A9 负例 Key
      ├─ A10–A11 首次同步 → 文库/笔记
      ├─ A12 离线阅读笔记/批注
      └─ A13–A15 离线重开 / 恢复网络 / 换账号
          ├─ B1–B15 本地 SAF（不登录 OneDrive）
          └─ C1–C26 OneDrive（个人账号 + 自填 Client ID）
              ├─ C5–C13 同意页：接受 / 拒绝 / 取消 / 关闭 / 配置错误
              ├─ C14–C16 换浏览器 / Chooser / 无浏览器
              ├─ C17–C19 粘贴回调：成功 / 格式错误 / 无会话/过期/state 不匹配
              └─ C20–C26 下载 / 离线重开 / token 刷新 / 退出登录
```
