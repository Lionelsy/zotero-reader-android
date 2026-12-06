# 干净安装三路径测试剧本（P05 新手旅程）

| 项 | 值 |
| :--- | :--- |
| 文档状态 | **待执行剧本**。本文只定义步骤、判定与恢复路径，不是测试报告，不含任何“已通过”结论。 |
| 适用构建 | Debug APK：`applicationId=io.github.lionelsy.zoteroreader`，桌面名 `Zotero Reader`，`versionCode=2`、`versionName=1.0.1`（未发布）、`minSdk=26`、`targetSdk=35`（`version.properties:4-5`、`app/build.gradle.kts:77-79`、`app/src/main/res/values/strings.xml` 的 `app_name`；2026-12-05 核对）。 |
| 关联决策 | `docs/decisions.md` §2.8（P0-7 首屏三路径与真实入门）；D-05（继续使用用户自填 Client ID）；D-07（无真机/模拟器，设备项标记未覆盖）。 |
| 关联说明 | `README.md`「3 分钟快速开始」（安装与首次配置）、其中 C 节的「浏览器没有自动跳回 App」、「常见故障」（PDF 打不开）。README 在持续修改，这里只按小节名引用。 |
| 证据纪律 | 撰写本文时**未安装 APK、未连接真机或模拟器、未使用真实 Zotero/Microsoft 账号、未运行 Gradle/Docker/adb**。因此下文的「结果」列一律为「未执行」，不得填「通过」。 |

> **一句话结论**：三条路径都建立在「先用只读 Key 同步 Zotero 文库与笔记」之上；本地 SAF 与 OneDrive 只是 PDF 来源的两种替代，不是文库的替代。当前源码里首启卡片已是三条路径（路径 1 必做；路径 2 本地 SAF 直接拉起系统选择器；路径 3 OneDrive），`first_run_path_*` 文案已被 `FirstRunGuideCard.kt` 引用（见 §2.3）。

---

## 0. 使用方式与判定规则

### 0.1 执行顺序

1. **路径 A（Zotero 文库/笔记）必须先做**：路径 B、C 只解决 PDF 从哪读，文献条目、分组、笔记仍来自 Zotero 同步。没有 A，B/C 没有可打开的文献。
2. 路径 B 与路径 C 是 **PDF 来源的替代关系**，建议用两个干净安装分别验证；如果同一安装先做 B 再做 C，必须在 C 之前执行「取消使用本地文件夹」并「清空离线缓存」（或改用从未打开过的 PDF），否则无法证明 PDF 来自 OneDrive 而不是本地缓存。
3. 每条路径先跑正常流程，再跑 §3.4 / §4.4 / §5.5 的恢复分支。恢复分支可以复用同一安装，但每次改变授权状态后要记录当前状态。
4. 路径 A/B 没有 OAuth 浏览器回跳，所以「换浏览器」「粘贴回调」在这两条路径标为「不适用」，并给出等价的恢复动作（换设备/浏览器创建 Key、换系统文件选择器）；这不是漏项。只有路径 C 有真实的浏览器回跳与回调粘贴。

### 0.2 结果取值

| 取值 | 含义 |
| :--- | :--- |
| 未执行 | 本轮没有设备/账号，或执行者尚未走到该步。本文所有步骤初始为「未执行」。 |
| 通过 | 实际观察到「预期」列的全部可观察结果，且无崩溃、无敏感信息泄漏。 |
| 失败 | 出现与预期不同的 UI/错误，或崩溃、卡死、数据丢失、越权写入。 |
| 阻塞 | 被外部条件挡住（无设备、无测试账号、Azure 注册失败、网络不可达），不是产品失败。 |
| 不适用 | 该路径不经过此机制（例如路径 A/B 没有 OAuth 回调）。 |

### 0.3 证据要求

- 每一步至少保留 **一张截图或一段录屏**；涉及错误分支时同时记录 **App 内 snackbar/卡片原文**。
- 设备项记录：机型、Android API、App `versionName`、网络状态（Wi-Fi/蜂窝/飞行模式）、执行时间。
- 需要日志时只截取脱敏后的片段；**不得**把 API Key、`access_token`、`refresh_token`、带 `code=`/`state=` 的回调 URL 写入截图、聊天、issue 或本文档。
- 回调 URL 含一次性授权码，等同临时密码；不要转发。App 在成功粘贴后会尝试清理匹配的剪贴板内容（`SettingsScreen.kt`），执行者仍应自行确认。
- 不用「代码里是这样写的」代替「设备上观察到」。源码行号只用于解释预期，不作为通过证据。

### 0.4 标记约定

- `[真机]`：必须在真实 Android 设备上完成；模拟器只能作为补充，不能替代浏览器回跳、Keystore、SAF 授权、飞行模式/重启等项。
- `[JVM]`：纯 JVM/单元测试可覆盖的逻辑，可作为回归前置，但不能替代端到端验收。
- `[静态]`：只能通过读源码/文档确认的事实，不构成运行结果。

---

## 1. 测试前置

### 1.1 干净安装

「干净安装」指卸载旧包后重装，而不是只点「清除全部数据」。原因：`android:allowBackup="false"`、`android:fullBackupContent="false"` 且 `data_extraction_rules` 排除备份/换机迁移（`app/src/main/AndroidManifest.xml` 的 `<application>`、`app/src/main/res/xml/data_extraction_rules.xml:6-19`），卸载会同时删除 Room 文库、加密凭据、`pdf_cache` 与 SAF 持久授权，但卸载前导出的配置备份可以在重装后导入，恢复凭据与阅读偏好（`docs/releasing.md` §7.1）；「清除全部数据」会保留阅读偏好（`README.md`「卸载、升级与数据影响」），两者不等价。

以下命令是**待执行模板**，本轮未运行：

```bash
# 待执行；本轮未运行
adb uninstall io.github.lionelsy.zoteroreader
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell pm list packages | grep io.github.lionelsy.zoteroreader
```

判定安装成功：桌面出现 **Zotero Reader**；`pm list packages` 含 `io.github.lionelsy.zoteroreader`；首次启动不出现旧文库、旧账号、旧文件夹授权。

> Debug APK 由工作流统一构建；执行本剧本不要求在本机运行 Docker/Gradle。没有现成 APK 时把该步标记为「阻塞」，不要用源码阅读代替安装。

> 如果安装报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，说明旧包签名不同；先卸载再装。Debug 包不要与正式包混装；目前没有正式签名包。卸载前先到设置页「配置备份（重装 / 换机）」导出加密备份，重装后导入（`docs/releasing.md` §7）。

### 1.2 设备

| 项 | 最低要求 | 本轮状态 |
| :--- | :--- | :--- |
| 真机 | Android 10+（API 29+）一台；建议再覆盖 Android 13/14/15（API 33/34/35） | **无设备，未覆盖** |
| 目标机型 | vivo X Fold 6（外屏/展开内屏）优先；至少一台普通直板机 | **未覆盖** |
| 浏览器 | Microsoft Edge 或 Chrome 已安装；保留一个 OEM 浏览器用于「换浏览器」对照 | **未覆盖** |
| 文件管理器 | 系统 DocumentsUI 可用；另备一个第三方文件管理器用于 SAF 选择器对照 | **未覆盖** |
| 网络 | Wi-Fi、蜂窝、飞行模式可切换；可访问 `api.zotero.org`、`login.microsoftonline.com`、`graph.microsoft.com` | **未覆盖** |

不需要存储权限弹窗：App 声明的权限以 `app/src/main/AndroidManifest.xml` 的 `<uses-permission>` 为准（2026-12-05：`INTERNET`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS` 共 4 个，见 `AndroidManifest.xml:5-8`；`ACCESS_NETWORK_STATE` 已删除，应用没有查询网络状态的代码），没有任何存储权限。本地 PDF 通过 SAF 选择器授权，不申请广泛存储权限。

### 1.3 测试账号与数据夹具

| 夹具 | 要求 | 用途 |
| :--- | :--- | :--- |
| Zotero 测试账号 | 独立于个人主库；至少 3 篇顶层文献、1 个嵌套分组、1 条带排版且含一个 https 外链的 HTML 笔记、1 个带非加密 PDF 附件的文献、1 篇无 PDF 的文献 | 路径 A；避免在主库上做误操作 |
| Zotero 只读 Key | 勾选 `Allow library access` + `Allow notes access`，**不勾** `Allow write access`；可随时撤销 | 路径 A 正常流程 |
| 负例 Key | ① 不勾 library access；② 勾 library 但不勾 notes；③ 勾 write access；④ 已撤销的 Key | §3.4 恢复分支 |
| Microsoft 个人账号 | 能登录 `login.microsoftonline.com/consumers`；OneDrive 内有测试 PDF | 路径 C |
| Azure 应用注册 | 账户类型「仅个人 Microsoft 账户」；平台「公共客户端/本机」；重定向 URI 精确为 `zoterood://oauth/callback`；记录 Client ID；**不创建 Client Secret** | 路径 C 自填 Client ID |
| OneDrive 目录 | `Zotero/storage/<附件Key>/<文件名>.pdf`；至少 2 个非加密 PDF，其中一个从未在 App 打开过 | 路径 C 下载与离线 |
| SAF 镜像 | 手机本地存储上有一份 `Zotero/storage` 副本；其**直接子目录名就是附件 Key**；至少 1 个从未在 App 打开过的非加密 PDF | 路径 B 本地读取 |
| 网络异常 | 可关闭 Wi-Fi/蜂窝、可开飞行模式、可重启设备 | 离线重开 |

**SAF 目录的关键陷阱**：文件选择器要选 **`storage` 目录本身**（其直接子目录是附件 Key），不是它的父目录 `Zotero`。代码按 `<mirrorRoot>/<KEY>/<filename>` 查找（`OneDriveFileManager.kt`）；选错一层会显示「已授权」但打开 PDF 时找不到文件并回退。执行时把这个负例单独记一条。

### 1.4 安全边界

- Zotero Key、OneDrive token、PKCE verifier、回调 code 都是敏感信息；测试记录中只保留脱敏后的后 4 位或账号显示名。
- 路径 A/B/C 都不应产生任何云端写操作：Zotero 只有只读 `GET`；OneDrive 只申请 `Files.Read User.Read offline_access`（`Contracts.kt:123` 的 `SCOPES`），对文件只有读权限。若观察到写请求、云端文件被改/删，立即停止并记 **失败（高）**。
- 不要用「清除全部数据」来修复普通失败；它会删除本地文库、笔记与已下载 PDF（`README.md`「卸载、升级与数据影响」）。只有确认数据损坏或换账号时才用。

---

## 2. 当前 UI 地图与入口

### 2.1 首启卡片（当前源码：三条路径，1 必做 + 2 可选）

| 路径 | 文案/动作 | 源码 |
| :--- | :--- | :--- |
| 标题 | 「开始阅读：1 条必做，2 条可选」；副标题「只读：本 App 不会修改你的 Zotero 文库」；导语「先完成第 1 条…第 2、3 条是 PDF 来源，按需选一个或都配」 | `strings.xml`、`UiCopy.kt` `FirstRunGuideCopy.INTRO` |
| 路径 1（必做） | Zotero：按钮「去粘贴 Key」→ 设置页 Zotero 卡片；保存 Key 后显示「立即同步」；徽标「必做」（未配置）/「Key 已保存」/「已同步」 | `FirstRunGuideCard.kt`、`strings.xml` |
| 路径 2（可选） | 本地文件夹：按钮直接拉起系统 SAF 选择器（与设置页同一 `updateLocalMirrorPath` 动作）；未配置时徽标为「可选」，配置后显示「已连接 / 需处理 / 检查中」 | `MainScreen.kt` `onSelectLocalFolder = pickLocalFolder`、`FirstRunGuideCard.kt` |
| 路径 3（可选） | OneDrive：已保存 Client ID 时按钮直接发起 OAuth；未保存时先落到设置 → OneDrive 卡片；徽标同上（未配置为「可选」） | `MainScreen.kt` `onOpenSettingsForOneDrive`、`FirstRunGuideCard.kt` |

首启卡片只在「文库为空、未搜索、全部文献视图、且未配置 Key 或从未成功同步」时出现（`UiCopy.shouldShowFirstRunGuide`、`ItemListPane.kt:237-265`）；首次同步成功后自动消失。展开屏/双栏时，右侧详情同步显示「先在左侧完成「必做」的连接」，而不是「从左侧选择一篇文献」。

### 2.2 设置页入口

| 目标 | 当前操作路径 | 源码 |
| :--- | :--- | :--- |
| Zotero Key | 首启路径 1「去粘贴 Key」，或侧栏/列表 → 设置 →「Zotero 文库」卡片 | `SettingsScreen.kt` |
| 本地 SAF 文件夹 | 首启路径 2 的按钮直接拉起系统 SAF 选择器；或设置 →「OneDrive（PDF 云端存储）」卡片 → 展开「本地文件夹 PDF（可选）· <状态>」→「选择文件夹」 | `MainScreen.kt` `pickLocalFolder`、`SettingsScreen.kt` |
| OneDrive | 首启路径 3（有 Client ID 时直接 OAuth，否则落设置），或设置 → OneDrive 卡片 | `MainScreen.kt` `onOpenSettingsForOneDrive`、`SettingsScreen.kt` |
| 粘贴回调 | 设置 → OneDrive 卡片 →「登录后没有自动跳回 App？」→ 粘贴框 →「完成登录」 | `SettingsScreen.kt`、`strings.xml` |
| 换浏览器 | OneDrive 登录等待面板 →「换浏览器」 | `SettingsScreen.kt` |
| 退出登录 | OneDrive 卡片账号状态框 →「退出登录」 | `SettingsScreen.kt` |
| 清除全部数据 | 设置 →「阅读、缓存与安全」→「清除全部数据」 | `SettingsScreen.kt` |

### 2.3 目标态「三路径选择」与当前差异

`strings.xml` 已定义一组三路径文案：

- `first_run_path_zotero_title`：「先同步文库与笔记」
- `first_run_path_local_title`：「用手机里已有的 PDF」
- `first_run_path_onedrive_title`：「从 OneDrive 按需取 PDF」
- `first_run_unofficial_notice`：非官方声明

这些文案**已经被首启卡片引用**（2026-12-05 复跑下面的命令，行号随源码变动）：

```text
$ grep -rn "first_run_path_" app/src/main/java app/src/test
app/src/main/java/io/github/lionelsy/zoteroreader/ui/sidebar/FirstRunGuideCard.kt:                                title = stringResource(R.string.first_run_path_zotero_title),
app/src/main/java/io/github/lionelsy/zoteroreader/ui/sidebar/FirstRunGuideCard.kt:                                summary = stringResource(R.string.first_run_path_zotero_body),
app/src/main/java/io/github/lionelsy/zoteroreader/ui/sidebar/FirstRunGuideCard.kt:                        title = stringResource(R.string.first_run_path_local_title),
app/src/main/java/io/github/lionelsy/zoteroreader/ui/sidebar/FirstRunGuideCard.kt:                        summary = stringResource(R.string.first_run_path_local_body),
app/src/main/java/io/github/lionelsy/zoteroreader/ui/sidebar/FirstRunGuideCard.kt:                        title = stringResource(R.string.first_run_path_onedrive_title),
app/src/main/java/io/github/lionelsy/zoteroreader/ui/sidebar/FirstRunGuideCard.kt:                        summary = stringResource(R.string.first_run_path_onedrive_body),
```

因此本轮按「三条路径」执行：

- 路径 A：首启路径 1 → Zotero 卡片（Key 保存后再点「立即同步」）。
- 路径 B：首启路径 2 → 系统 SAF 选择器（也可从设置 → OneDrive 卡片展开「本地文件夹 PDF（可选）」进入）。
- 路径 C：首启路径 3 → 有 Client ID 时直接 OAuth，否则设置 → OneDrive 卡片。

| 首启路径 | 应到达 | 验收补充 |
| :--- | :--- | :--- |
| 路径 1（必做） | Zotero 卡片/Key 输入 | 保存 Key 后出现「立即同步」；徽标变「Key 已保存 / 已同步」 |
| 路径 2（可选） | 系统文件夹选择器 | 不得要求先登录 OneDrive；未配置时徽标显示「可选」 |
| 路径 3（可选） | 有 Client ID 时浏览器授权，否则 OneDrive 卡片 | 不得要求先选本地文件夹 |

### 2.4 当前入口的已知可发现性说明（观察项）

本地 SAF 既在首启路径 2 的按钮上，也保留在设置 → OneDrive 卡片底部的「本地文件夹 PDF（可选）」区块里（`SettingsScreen.kt`）。执行路径 B 时可记录：

- 用户是否能在 30 秒内找到首启路径 2 的按钮；
- 是否需要先理解 OneDrive 才能找到本地文件夹（设置内路线）。

产品可发现性问题单独记观察项，不算路径 B 的功能失败。

---

## 3. 路径 A：Zotero 文库/笔记（不配置 PDF 来源）

### 3.1 目标

在干净安装上，只用只读 Zotero API Key 完成首次同步，能离线浏览文献条目、分组、标签、笔记与批注；不配置 OneDrive，也不选本地文件夹。

### 3.2 执行步骤

| # | 操作 | 预期（可观察） | 证据 | 结果 |
| :--- | :--- | :--- | :--- | :--- |
| A1 `[真机]` | §1.1 干净安装并首次启动 | 进入空文库；出现「开始阅读：1 条必做，2 条可选」；路径 1 徽标「必做」可点，路径 2/3 徽标「可选」且按钮可点 | 截图 | 未执行 |
| A2 `[真机]` | 点第 1 步「去粘贴 Key」 | 打开设置并定位到「Zotero 文库」卡片；Key 输入框获得焦点（`SettingsScreen.kt`） | 录屏/截图 | 未执行 |
| A3 `[真机]` | 粘贴只读 Key，点「验证并保存」 | 按钮短暂显示「正在验证…」；成功后底部提示「Zotero 已连接：&lt;username&gt; · 只读验证通过」；卡片显示「Key 已验证 · 下一步：点「立即同步」把文库拉到手机」；若剪贴板内容与 Key 一致，App 会尝试清理 | snackbar 原文 + 截图 | 未执行 |
| A4 `[真机]` | 观察权限告警 | 不出现「含写权限」告警；不出现「此 Key 没有笔记读取权限」告警 | 截图 | 未执行 |
| A5 `[真机]` | 点「立即同步」（首启路径 1 或设置页） | 出现进度条与「首次同步 · 已处理 x / N 条」；N 是库对象总数（论文+附件+笔记+批注），不是论文篇数；保持前台几分钟不崩 | 录屏 + 进度文案 | 未执行 |
| A6 `[真机]` | 等待首次同步完成 | 首启卡片消失；侧栏「全部文献」「全部笔记」出现非零计数；底部/设置显示「上次同步」；设置「技术细节」的「同步版本」>0 | 截图 | 未执行 |
| A7 `[真机]` | 抽查 3 篇文献 | 标题、作者、年份、分组归属与 Zotero 网页一致；打开详情不联网 | 对照截图（脱敏） | 未执行 |
| A8 `[真机]` | 打开「全部笔记」并点开 1 条笔记 | 笔记列表非空；笔记正文有排版（不是白屏/纯文本降级横幅）；长笔记可滚动；外链只有主动点击才交给系统浏览器 | 录屏 | 未执行 |
| A9 `[真机]` | 打开 1 篇带 PDF 的文献详情，点 PDF 卡片 | 因未配置 PDF 来源，出现「需要先连接 PDF 来源」/「还没有连接 PDF 来源…」提示，并提供「去设置」动作；不崩溃；书目与笔记仍可看 | 截图 + snackbar 原文 | 未执行 |
| A10 `[真机]` | 强制停止 App 后重开（保留网络） | 文库、分组、笔记、上次同步时间仍在；不重新全量同步 | 截图 | 未执行 |
| A11 `[真机]` | 开飞行模式 → 强制停止 → 重开 | 本地文库/笔记仍可浏览；点同步出现网络错误提示（「连接 Zotero 失败，请检查网络后重试」或「网络不稳定，连接 Zotero 超时或中断」），不清空数据、不回退水位 | 录屏 + snackbar | 未执行 |
| A12 `[真机]` | 关飞行模式 → 点「重试」 | 从已保存水位继续；已同步数据不重复拉取；成功后错误条消失 | 录屏 | 未执行 |
| A13 `[真机]` | 检查敏感信息 | 设置页只显示脱敏 Key（后 4 位）；截图/通知/最近任务中无完整 Key；`last_crash.txt` 无 Key（如有崩溃，按 README §3.5 查看） | 截图 + 脱敏日志 | 未执行 |

### 3.3 成功标准

- **S-A1**：干净安装首启显示三条路径引导（1 条必做 + 2 条可选），不出现旧数据；路径 1 的「立即同步」在 Key 保存前不可用，路径 2/3 的按钮可点。
- **S-A2**：只读 Key 验证成功，文案明确「只读验证通过」；没有写权限告警；没有笔记权限告警。
- **S-A3**：首次同步完成且不崩溃；首启卡片消失；「全部文献」「全部笔记」计数均 >0；同步版本 >0。
- **S-A4**：抽查 3 篇文献的元数据与 Zotero 网页一致；嵌套分组可见；标签可显示/隐藏（设置开关）。
- **S-A5**：至少 1 条笔记正文有排版且可滚动；不出现「排版组件暂不可用」；不出现空白页。
- **S-A6**：未配置 PDF 来源时，打开 PDF 只给可操作的提示，不崩溃、不误以为文库不可用。
- **S-A7**：杀进程/离线重开后，本地文库与笔记仍在；同步失败有明确原因和「重试」，不清空数据、不回退已保存水位。
- **S-A8**：全程没有对 Zotero 的写请求（Key 的 `Allow write access` 为 false；云端文库内容/修改时间不变）；App 内不出现完整 Key；云端文库未被修改。
- **S-A9**（负例，可与正常流程分开）：没有 library access 的 Key 必须被拒绝；没有 notes access 的 Key 必须给出明确告警；带 write access 的 Key 必须给出降权建议。

### 3.4 恢复剧本

#### A4.1 「拒绝授权」：Key 无效、权限不足、被撤销

本路径没有 OAuth 同意页，「拒绝授权」对应以下五种情况。每种都从设置页 Zotero 卡片复现。

| 情况 | 预期提示（原文） | 恢复步骤 |
| :--- | :--- | :--- |
| Key 没有 `Allow library access` | 「该 Zotero API Key 未开启个人文库读取权限，请在 Zotero 网页端勾选「Allow library access」」（`ZoteroSyncRepository.kt`） | 1) 到 `zotero.org/settings/keys` 新建 Key；2) 勾选 library + notes，不勾 write；3) 回设置重新「验证并保存」；4) 再「立即同步」 |
| Key 有 library、没有 notes | 验证成功，但设置页出现「此 Key 没有笔记读取权限，同步后「全部笔记」会是空的…」（`SettingsScreen.kt`） | 1) 在 Zotero 网页给同一 Key 勾上 `Allow notes access`（或新建 Key）；2) 重新验证；3) **点「重新拉取全部」**，因为增量同步的 `since` 水位不会重新请求未变化的旧笔记；4) 确认「全部笔记」非空 |
| Key 带 write access | 验证成功，但提示「已保存（检测到写权限，建议换用只读 Key）」，设置页持续显示「含写权限」（`MainViewModel.kt`、`SettingsScreen.kt`） | 1) 新建严格只读 Key；2) 验证并保存；3) 到 Zotero 网页撤销旧 Key；4) 确认告警消失 |
| Key 被撤销/过期/错误（401/403） | 「Zotero API Key 无效或权限不足，请在设置中检查 Key」（`ZoteroSyncRepository.kt`）；同步失败条 +「重试」 | 1) 不要反复点重试；2) 到 Zotero 网页确认 Key 未撤销、权限仍在；3) 新建/修正 Key；4) 重新验证；5) 点「重试」或「立即同步」 |
| 换到另一个 Zotero 账号的 Key | 验证成功后不会立刻保存：弹出「新 Key 属于另一个 Zotero 账号」，写明两个账号、会清除上一个账号的本地文库、已读标记、阅读位置和已下载 PDF，且已读标记与阅读位置清除后无法恢复（文案在 `ZoteroAccountSwitch.kt`）。取消提示「已取消更换 Zotero Key：仍使用原来的账号，本地数据未改动」；「清除并切换」后提示已切换账号并要求重新同步 | 这是防串库的必要行为，现在会先征得同意。若只是想修权限，务必使用同一账号的 Key（不弹确认，不清数据）。换号后必须重新同步；原账号的已读标记与阅读位置找不回，需要的话先记下来 |

补充规则：

- 同步进行中不能更换 Key：设置页会显示「同步进行中，完成后再更换 API Key」（`SettingsScreen.kt`、`MainViewModel.kt`）。先等同步结束或失败。
- 不要用「清除全部数据」来修 Key 权限；它会删除本地文库和 PDF。
- 如果只是缺少笔记权限，**不要**先做全量重建；先修 Key 权限，再「重新拉取全部」。

#### A4.2 「换浏览器」

**本路径不适用。** Zotero Key 是在 `zotero.org` 网页创建后粘贴到 App 的，没有 OAuth 回调，也没有「浏览器回到 App」这一步。

替代恢复：

- 如果首启「如何获取 Key ↗」打不开 Zotero 网页：换一个浏览器打开，或在电脑上创建 Key 后复制到手机；不要把 OneDrive 的回调链接粘到 Zotero Key 输入框。
- 如果手机浏览器无法登录 Zotero：用电脑创建 Key，确认勾选 library + notes、不勾 write，再在手机上粘贴。

#### A4.3 「粘贴回调」

**本路径不适用。** 没有 OAuth 会话，也没有 `zoterood://oauth/callback`。**不要**把 OneDrive 回调 URL 粘到 Zotero Key 输入框：点「验证并保存」会把它当作 API Key 发往 `api.zotero.org`，等于把一次性授权码交给第三方。若误粘：

- 立即清空输入框，不要点「验证并保存」；
- 如果已经点过，重新发起 OneDrive 登录；旧 `code` 没有本地 `code_verifier` 无法完成兑换，但仍应视为已暴露、不要再使用；
- 回调 URL 含一次性授权码，不要留在剪贴板或聊天里。

#### A4.4 「离线重开」

1. 完成 A6（至少一次成功同步）。
2. 开飞行模式；从最近任务划掉 App（或 `adb shell am force-stop io.github.lionelsy.zoteroreader`，待执行）。
3. 重开 App：预期侧栏计数、文献列表、详情、笔记仍在；不出现首启卡片。
4. 点「立即同步」：预期失败，出现「连接 Zotero 失败，请检查网络后重试」/「网络不稳定，连接 Zotero 超时或中断」，并带「重试」；本地数据不被清空。
5. 关飞行模式，点「重试」：预期从已保存水位继续，不重复拉取已保存批次。
6. 如果在首次同步中途杀进程：重开后已写入批次与水位应保留；点「重试」继续，不要求从 0 重来（`README.md`「同步、失败与重试」）。
7. 如果离线时点开 PDF：未配置 PDF 来源，仍应给「需要先连接 PDF 来源」提示；不要因为离线而崩溃。

#### A4.5 其他失败

- **429/503/Backoff**：进度条可能显示「正在重试（第 N 次），M 秒后继续…」或「服务器请求冷却中…」；不要反复点同步或杀进程，等自动继续（`README.md`「同步、失败与重试」）。
- **文献缺失/数据异常**：用设置页「重新拉取全部」，不要用「清除全部数据」；全量重建中途失败后，点「重试」仍是一次全量重拉（从头开始），杀进程重开后也是如此。期间的普通同步照常按增量运行、不会卡住，但错误条留着，直到重试成功或点列表错误条上的「放弃重拉」；放弃只清掉提醒，已写入的内容不回退（`README.md`「同步、失败与重试」）。
- **校园网/代理拦截 HTTPS**：换普通网络再试。

---

## 4. 路径 B：本地 SAF 文件夹（不登录 OneDrive）

### 4.1 目标

在路径 A 的文库基础上，用系统文件选择器把手机本地的 `Zotero/storage` 副本授权给 App；打开从未打开过的 PDF 时，能从本地读取并在飞行模式下渲染，不依赖 OneDrive 登录或网络。

### 4.2 执行步骤

| # | 操作 | 预期（可观察） | 证据 | 结果 |
| :--- | :--- | :--- | :--- | :--- |
| B1 `[真机]` | 完成路径 A（文库已同步）；确认 OneDrive 未登录（账号框不存在） | 设置页 OneDrive 卡片无账号状态框，仍显示 Client ID/路径输入与登录按钮；本地文件夹路径为空；文库/笔记可用 | 截图 | 未执行 |
| B2 `[真机]` | 设置 → OneDrive 卡片 → 展开「本地文件夹 PDF（可选）」 | 展开后显示说明「如果手机上已有 Zotero/storage 的本地副本…」与「选择文件夹」按钮（`SettingsScreen.kt`） | 截图 | 未执行 |
| B3 `[真机]` | 点「选择文件夹」，在系统选择器中选 **`storage` 目录**（直接子目录是附件 Key） | 系统文件选择器打开；选中后返回 App；不申请广泛存储权限 | 录屏 | 未执行 |
| B4 `[真机]` | 观察授权状态 | 显示「已授权读取文件夹：&lt;显示名&gt;」（`SettingsScreen.kt`）；按钮变为「重新选择文件夹」；出现「取消使用本地文件夹」 | 截图 | 未执行 |
| B5 `[真机]` | 选一篇**从未打开过**的带 PDF 文献；先开飞行模式，再点 PDF | 不出现下载进度；PDF 成功打开并渲染；不提示「需要先连接 PDF 来源」；不提示「未缓存，打开时下载」 | 录屏 + 截图 | 未执行 |
| B6 `[真机]` | 关闭阅读器，重开同一 PDF | 打开成功；阅读页码/进度保持（若之前翻过页） | 录屏 | 未执行 |
| B7 `[真机]` | 查看附件卡片/详情文案 | 已读 PDF 显示本地/离线状态；不再显示「需连接 OneDrive 或本地文件夹」（`ItemDetailPane.kt`） | 截图 | 未执行 |
| B8 `[真机]` | 关飞行模式，检查设置 | OneDrive 仍未登录；本地文件夹授权仍在；不因打开 PDF 而自动登录 OneDrive | 截图 | 未执行 |
| B9 `[真机]` | 点「取消使用本地文件夹」 | 提示「已取消使用本地文件夹，PDF 将从 OneDrive 下载」；授权状态消失；OpenDocumentTree 的持久权限被释放（`MainViewModel.kt`、`SettingsScreen.kt`） | 截图 | 未执行 |
| B10 `[真机]` | 点「清除全部数据」并确认，然后重开 | 本地文库/笔记/PDF 缓存被清空；回到首启引导（1 条必做 + 2 条可选）；文件夹授权被释放、路径为空；必须重新同步并重新选择文件夹 | 截图 | 未执行 |

### 4.3 成功标准

- **S-B1**：未登录 OneDrive 也能完成本地文件夹授权；授权后显示「已授权读取文件夹」。
- **S-B2**：从未打开过的 PDF 在**飞行模式**下能打开并渲染——这是本地读取的强证据，排除了网络下载和已有缓存。
- **S-B3**：打开 PDF 时不出现下载进度/流量消耗提示；不自动触发 OneDrive 登录。
- **S-B4**：关闭/重开阅读器后仍能打开；页码/进度保持。
- **S-B5**：选错目录（例如选 `Zotero` 而非 `Zotero/storage`）时，不应假装成功；应回退或给出可理解的失败提示，并可通过重新选择修复。
- **S-B6**：取消使用本地文件夹/清除全部数据后，授权被释放，不再读取该目录。
- **S-B7**：目录中的原文件不被修改、移动或删除；App 只读。

### 4.4 恢复剧本

#### B4.1 「拒绝授权」：取消选择、权限被回收、目录不可读

| 情况 | 预期 | 恢复步骤 |
| :--- | :--- | :--- |
| 在系统选择器点取消/返回 | 不保存新路径；原状态不变；无崩溃 | 重新点「选择文件夹」；确认选的是 `storage` 目录本身 |
| 系统回收持久 URI 权限（换机/系统清理/手动撤销） | 设置页显示「文件夹「…」的读取权限已失效，请重新选择。」（`SettingsScreen.kt`）；打开 PDF 时不改走 OneDrive：只用此前已复制到 `pdf_cache` 的副本，没有副本就打开失败并提示到设置重新选择文件夹（`OneDriveFileManager.ensureCachedAttachment` 里 `localMirrorFailure` 的分支；2026-12-05 更正，此前写“按缓存 → OneDrive 回退”） | 1) 点「重新选择文件夹」；2) 重选 `storage`；3) 若不再需要，点「取消使用本地文件夹」；4) 未缓存的 PDF 在重新选择前打不开；点了「取消使用本地文件夹」后 PDF 来源才回到 OneDrive（未登录时提示先连接 PDF 来源） |
| 目录被移动/重命名/删除，但系统授权还在 | 设置页会探测文件夹根目录（`checkLocalMirrorStatus`）：目录被删除、移走或提供方不可用时显示「当前无法访问（授权仍在…），请重新选择」；只是改名时授权通常仍有效，可能仍显示「已授权」。打开 PDF：根目录访问不到时只用已缓存副本，没有就提示重新选择，不改走 OneDrive；根目录仍在、但找不到 Key 子目录时回退到缓存/OneDrive | 重新选择实际存在的 `storage` 目录；不要只看绿色授权条就认为路径正确 |
| 直接路径（非 `content://`）不可读 | 「系统不允许直接读取「…」。请点下方「重新选择文件夹」，改用系统文件选择器授权；应用不会自动改从 OneDrive 下载。」（`SettingsScreen.kt`；文案 2026-12-05 更新） | 不要手动输入文件系统路径；用系统选择器授权 |
| 选错层级（选了 `Zotero` 而不是 `Zotero/storage`） | 授权成功但打开 PDF 找不到 `<root>/<KEY>`；回退/失败 | 重新选择 `storage`；确认其直接子目录名是 32 位附件 Key |

#### B4.2 「换浏览器」

**本路径不适用。** 这是系统 `OpenDocumentTree` 选择器，不是浏览器/OAuth。

替代恢复：

- 如果 OEM 文件管理器/选择器崩溃或找不到目录：换系统「文件」应用或安装一个标准 DocumentsUI 提供方后再试；不要改用 OneDrive 登录来绕过本地路径。
- 如果目录在 SD 卡/云盘提供方：优先复制到内部存储的本地目录；云盘提供方在飞行模式下可能不可读，不能作为离线验收样本。

#### B4.3 「粘贴回调」

**本路径不适用。** 没有 OAuth 会话。不要把手动复制的 `zoterood://oauth/callback...` 粘到文件夹路径或任何输入框；它不会被识别为目录，且含一次性授权码。

#### B4.4 「离线重开」

1. 用 B5 的方式先在飞行模式下成功打开一个**从未打开过**的 PDF（证明本地读取）。
2. 保持飞行模式，重启设备（验证 SAF 持久授权跨重启）。
3. 重开 App → 打开同一 PDF：预期成功（本地目录仍可读；若首次打开时已 staged 到 `pdf_cache`，也可从缓存打开）。
4. 若该 PDF 从未打开过且目录在 SD 卡/云盘提供方：飞行模式可能读不到；此时应回退到缓存，或给出可理解的来源提示（可能是「尚未配置 OneDrive…」或「需要先连接 PDF 来源」，取决于本地路径是否仍配置），不应崩溃。
5. 若权限在重启后被回收：设置页应显示失效横幅；按 B4.1 重新选择。
6. 恢复网络后不需要重新登录 OneDrive；本地路径继续有效。

#### B4.5 文件名/附件 Key 边界

- 目录结构必须是 `<root>/<附件Key>/<文件名>`；文件名要与 Zotero 附件记录一致。
- 同一 Key 目录下如果存在多个大小写/NFC 等价的候选文件，App 会跳过镜像并回退，不会随便取第一个（`OneDriveFileManager.kt`）。测试时保留一个规范文件，避免误判。
- 0 字节文件、隐藏文件、目录、文件名不匹配都不会被当作 PDF；需要重新同步/复制正确文件。
- SAF 读取会把文件 staged 到 `files/pdf_cache/<KEY>/` 并写入缓存指针（`OneDriveFileManager.kt:1809-1996`），所以「本地文件夹读取」与「App 缓存」在后续打开时可能同时存在；验收时用**从未打开过**的 PDF 来区分。

#### B4.6 清除全部数据/卸载

- 「清除全部数据」会释放所有持久 SAF 权限（`MainViewModel.kt`），路径清空；本地原文件不会被删除，但 App 不再有读取权限。
- 卸载同样释放授权。重装后必须重新选择文件夹。

---

## 5. 路径 C：OneDrive 自填 Client ID

### 5.1 目标

在干净安装上，用户自填 Azure 应用 Client ID，通过系统浏览器完成 Microsoft 个人账号的 `Files.Read` 只读授权；App 按附件 Key 从 OneDrive 下载 PDF，下载后可离线重开。

### 5.2 前置（Azure 侧，执行者准备）

1. 用个人 Microsoft 账号登录 Azure Portal → Microsoft Entra ID → 应用注册 → 新注册。
2. 名称自定义；**受支持的账户类型选「仅个人 Microsoft 账户」**。
3. 平台选「公共客户端/本机（移动和桌面应用程序）」；重定向 URI 精确填 `zoterood://oauth/callback`。
4. 不创建 Client Secret；只复制「应用程序(客户端) ID」。
5. 确认 OneDrive 里存在 `Zotero/storage/<附件Key>/<文件名>.pdf`，且该附件已在 Zotero 元数据中同步到手机。
6. 记录 Client ID（它是公开标识，不是密码；仍建议避免公开截图）。

### 5.3 执行步骤

| # | 操作 | 预期（可观察） | 证据 | 结果 |
| :--- | :--- | :--- | :--- | :--- |
| C1 `[真机]` | 完成路径 A；确认未选择本地文件夹 | 设置页 OneDrive 卡片无账号状态框；本地文件夹路径为空；文库/笔记可用 | 截图 | 未执行 |
| C2 `[真机]` | 设置 → OneDrive 卡片；在「Azure 应用 ID（Client ID）」粘贴 Client ID | 输入框接受 ASCII；无自动纠错/自动填充（`SettingsScreen.kt`） | 截图 | 未执行 |
| C3 `[真机]` | 核对「登录回调地址：`zoterood://oauth/callback`」；可点复制 | 文案与 Azure 配置一致；点复制出现「已复制回调地址：…」 | 截图 | 未执行 |
| C4 `[真机]` | 确认「OneDrive 里的 PDF 文件夹」为 `Zotero/storage`（或实际路径） | 默认值为 `Zotero/storage`（`AppPreferences.kt:1101`） | 截图 | 未执行 |
| C5 `[真机]` | 点「登录 OneDrive」 | 打开系统浏览器（优先 Edge/Chrome 等可信 Custom Tabs；无则默认浏览器）；App 显示「正在等待浏览器完成 OneDrive 登录…」，并在标签可用时显示「已打开 &lt;浏览器&gt;；完成后会自动回到 App。」；登录按钮禁用 | 录屏 + 截图 | 未执行 |
| C6 `[真机]` | 在浏览器登录个人 Microsoft 账号，查看同意页 | 页面为 Microsoft 官方域名；只请求 `Files.Read`（以及 `User.Read`/`offline_access`）；不出现写权限文案；不要求 Client Secret | 截图（遮账号） | 未执行 |
| C7 `[真机]` | 点同意/接受 | 浏览器自动回跳 `zoterood://oauth/callback?...`；App 先提示「正在完成 OneDrive 登录…」，随后「OneDrive 已连接：&lt;账号&gt;」；等待面板消失 | 录屏 + snackbar | 未执行 |
| C8 `[真机]` | 观察账号卡片 | 显示账号名/邮箱；徽章「只读授权 · 已验证」（`SettingsScreen.kt`）；不出现「授权包含写权限」 | 截图 | 未执行 |
| C9 `[真机]` | 打开一篇带 PDF 的文献 | 附件卡片显示下载进度；下载完成后 PDF 在阅读器打开；可翻页 | 录屏 | 未执行 |
| C10 `[真机]` | 关闭阅读器，查看附件状态 | 显示「已离线」/缓存大小；再次打开不重新下载 | 截图 | 未执行 |
| C11 `[真机]` | 开飞行模式 → 强制停止 → 重开 → 打开已缓存 PDF | 成功打开；文库/笔记可浏览；账号状态仍显示已连接（token 持久化） | 录屏 | 未执行 |
| C12 `[真机]` | 飞行模式下打开一篇**从未下载**的 PDF | 失败但不崩溃；提示网络/下载失败（「网络连接失败或超时，请稍后重试」或「OneDrive 下载失败，请稍后重试」），不清空缓存 | 截图 + snackbar | 未执行 |
| C13 `[真机]` | 关飞行模式，重试 C12 | 下载成功并打开；失败状态清除 | 录屏 | 未执行 |
| C14 `[真机]` | 点「退出登录」 | 提示「已退出 OneDrive 账号」；账号框消失；已下载 PDF 仍在本地可读；文库/笔记不受影响；再点**未缓存** PDF 会提示去设置登录 OneDrive（Client ID 通常仍在） | 截图 | 未执行 |

### 5.4 成功标准

- **S-C1**：Client ID 可保存；空 Client ID 时点登录会被拒绝并提示「请先填写 Azure 应用 ID」（`MainViewModel.kt`）。
- **S-C2**：登录在系统浏览器完成；App 全程不接触 Microsoft 密码；同意页只显示只读权限范围。
- **S-C3**：浏览器能自动回跳；App 显示「OneDrive 已连接：&lt;账号&gt;」；徽章为「只读授权 · 已验证」，不是「无法核验范围」，也不是「授权包含写权限」。
- **S-C4**：至少 1 个 PDF 能从 OneDrive 下载并在内置阅读器打开；附件卡片显示「已离线」。
- **S-C5**：飞行模式 + 杀进程 + 重开后，已缓存 PDF 可打开；未缓存 PDF 失败提示可理解、不崩溃、不清缓存；恢复网络后可重试成功。
- **S-C6**：退出登录后账号信息清除，已缓存 PDF 仍可读，文库/笔记保留。
- **S-C7**：全程只发只读请求；不出现写/删 OneDrive 的行为；token 不出现在日志/崩溃记录/UI。

### 5.5 恢复剧本

#### C5.1 「拒绝授权」

**判定前提**：只有 Microsoft 返回 `error=access_denied` 才算「拒绝授权」分支通过；如果只是关闭浏览器页面、没有回调，则属于「未回跳」，按 C5.2/C5.3 处理，不要记成 access_denied。

| 情况 | 预期 | 恢复步骤 |
| :--- | :--- | :--- |
| 同意页点「取消/拒绝」并返回 `access_denied` | snackbar「已取消 OneDrive 授权登录。」（`OneDriveAuthManager.kt`）；等待面板结束；不写入 token | 1) 重新点「登录 OneDrive」；2) 确认选对个人账号；3) 若仍拒绝，改用本地 SAF（路径 B），或检查 Azure 应用是否配置为个人账户 |
| 关闭浏览器页面，没有回跳 | 等待面板保持到 10 分钟 TTL，然后自动消失（`OneDriveAuthManager.kt`、`MainViewModel.kt`）；不会假装登录成功 | 1) 回到 App 点「换浏览器」重试；2) 或把地址栏里的完整回调链接粘贴回来（C5.3）；3) 超时后重新「登录 OneDrive」 |
| 同意页报 `invalid_client` / `unauthorized_client` | 「OneDrive 应用配置无效，请核对 Azure 应用 ID 与登录回调地址。」（`OneDriveAuthManager.kt`） | 1) 核对 Client ID；2) 核对重定向 URI 是否精确为 `zoterood://oauth/callback`；3) 核对账户类型是否为「仅个人 Microsoft 账户」；4) 改完重新登录 |
| 已登录状态下重新授权被拒绝 | 旧 token 不应被写坏；账号状态保持原样或按错误提示重新登录 | 点「退出登录」→ 重新登录；必要时到 Microsoft 账号「应用与服务权限」撤销后再授权 |

补充：

- App 内「取消」不是拒绝授权：它提示「已取消 OneDrive 登录」，并保留已登录账号的 token（`MainViewModel.kt`、`OneDriveAuthManager.kt`）。
- 拒绝后不要连续点登录制造多个会话；先看清当前是「等待中/已取消/已过期」。

#### C5.2 「换浏览器」

1. 在等待面板点「换浏览器」：App 会重新生成 authorize intent，并用系统 chooser 让用户选浏览器（`MainScreen.kt`、`OAuthBrowserLauncher.kt`）。
2. 选 Edge 或 Chrome（可信 Custom Tabs 列表优先 Edge，其次 Chrome/Firefox/Brave/Samsung/Opera；`OAuthBrowserLauncher.kt`）。
3. 预期：新浏览器打开 Microsoft 登录页；App 重新进入等待状态（chooser 路径通常没有具体浏览器标签，显示通用等待文案）；旧浏览器里的旧回调即使回来也会因 state/PKCE 不匹配被拒（新会话生成新 state 与 verifier，`OneDriveAuthManager.kt`）。
4. 完成登录后应自动回跳；若仍不回跳，走 C5.3。
5. 如果系统 chooser 被取消：新的 authorize intent/PKCE 已经生成，但浏览器没有打开；等待面板仍可能显示。点「取消」后再「登录 OneDrive」可干净重来；不要粘贴切换前的旧回调（它已被新会话替换，会校验失败）。
6. 如果没有可用浏览器：snackbar「没有可用的浏览器，打不开 OneDrive 登录页」（`MainScreen.kt`）；安装 Edge/Chrome 后重试。
7. 如果 OEM 浏览器（vivo 浏览器等）拦截自定义 scheme：不要反复重试同一个浏览器；换 Edge/Chrome，或粘贴回调，或改用本地 SAF。

#### C5.3 「粘贴回调」

**适用条件**：浏览器已完成 Microsoft 授权，但最后一步 `zoterood://oauth/callback` 没交回 App；地址栏/错误页里仍保留完整链接（含 `code=` 与 `state=`）。如果地址栏停在 `account.live.com` 且没有 `code`/`state`，这个通道拿不到授权码，直接走 C5.2 或路径 B。

步骤：

1. 回到 App → 设置 → OneDrive 卡片 → 展开「登录后没有自动跳回 App？」（`SettingsScreen.kt`）。
2. 在「粘贴登录回调地址（zoterood://oauth/callback…）」中粘贴完整链接；输入框是密码遮罩（`SettingsScreen.kt`）。
3. 点「完成登录」（`SettingsScreen.kt`）。
4. 预期：与浏览器回调同一套校验（scheme/host/path、state 常量时间比较、10 分钟 TTL、一次性消费 PKCE）；成功后「正在完成 OneDrive 登录…」→「OneDrive 已连接：&lt;账号&gt;」；输入框清空，剪贴板中匹配的内容被清理。
5. 失败时按下表处理；不要重复粘贴同一个旧链接。

| 输入/状态 | 预期提示（原文） | 恢复 |
| :--- | :--- | :--- |
| 不是 `zoterood://oauth/callback` 开头 | 「没有识别到登录链接：请粘贴以 zoterood://oauth/callback 开头的完整地址」（`OneDriveAuthManager.kt`、`MainViewModel.kt`） | 回到浏览器复制正确链接；或改用换浏览器 |
| 没有进行中的登录 / 已超过 10 分钟 | 「没有进行中的 OneDrive 登录，或已超过 10 分钟。请先点「登录 OneDrive」，再粘贴最新的链接」（`ZoteroOdApp.kt:66-67`） | 先点「登录 OneDrive」发起新会话，再粘贴最新链接 |
| 超过 10 分钟 TTL | 「本次登录已超过 10 分钟，请重新点击「登录 OneDrive」后再试」（`ZoteroOdApp.kt:68-69`） | 重新登录；不要复用旧链接 |
| 旧链接/别的会话/state 缺失或不匹配 | 「链接与本次登录不匹配（可能复制了旧的链接）。请重新点击「登录 OneDrive」，完成后立即复制最新地址」（`ZoteroOdApp.kt:70-71`） | 重新登录，复制最新地址；旧链接作废 |
| 链接里没有 `code` | 「登录结果里没有授权码，请复制完整的链接后重试」（`OneDriveAuthManager.kt`） | 说明浏览器没交出授权码；此失败会消费当前 PKCE 会话，需重新登录；或改用本地 SAF |

安全要求：

- 不要把回调链接发到聊天工具、issue、邮件或本文档；它含一次性授权码。
- 粘贴成功后确认输入框已清空、剪贴板无残留；如果 App 未清理，手动清空并记为观察项。
- 粘贴通道不绕过 state/TTL/一次性消费；如果它反而能绕过，记 **失败（高）**。

#### C5.4 「离线重开」

1. 完成 C9/C10（至少一个 PDF 已缓存）。
2. 开飞行模式 → 强制停止 → 重开。
3. 打开已缓存 PDF：预期成功；文库/笔记正常；账号状态仍显示已连接（本地 token 仍在）。
4. 打开未缓存 PDF：预期失败但不崩溃；提示「网络连接失败或超时，请稍后重试」/「OneDrive 下载失败，请稍后重试」；不清空已缓存 PDF。
5. 如果 token 在离线期间过期：刷新会失败并提示「连接 OneDrive 认证服务失败，请检查网络后重试。」（`OneDriveAuthManager.kt`）；这是暂时性网络错误，不应清空 token 或要求重新登录。恢复网络后重试应成功。
6. 如果服务端返回 `invalid_grant` 等需要重新授权的错误：App 会提示「OneDrive 登录已过期，请重新登录 OneDrive。」（`OneDriveAuthManager.kt`）；若刷新令牌本身不存在，则提示「OneDrive 登录已过期，请前往「设置」重新登录 OneDrive」（`OneDriveAuthManager.kt`）。此时才需要重新登录。可先在 Microsoft 账号「应用与服务权限」撤销本应用来主动制造该分支。
7. 恢复网络后重试失败下载；不要用「清除全部数据」修网络问题。
8. token 过期分支需要等 access token 到期（约 1 小时）或在测试构建中缩短有效期；如果无法制造，标记「未覆盖」，不要用飞行模式下的普通下载失败代替。

#### C5.5 Client ID / Azure 配置错误

| 现象 | 预期提示 | 恢复 |
| :--- | :--- | :--- |
| Client ID 为空 | 「请先填写 Azure 应用 ID」（`MainViewModel.kt`） | 填入 Azure 概述页的 Application (client) ID |
| Client ID 错/应用不存在 | 浏览器错误页（AADSTS）或 App 提示「OneDrive 应用配置无效，请核对 Azure 应用 ID 与登录回调地址。」 | 核对 Client ID；确认应用未删除 |
| 重定向 URI 不匹配 | 浏览器停在 Microsoft 错误页，通常没有回调；App 等待到 TTL | 在 Azure「身份验证」→「移动和桌面应用程序」中添加 `zoterood://oauth/callback`；保存后重新登录 |
| 用了工作/学校账号 | 登录页可能拒绝或报租户错误 | 改用个人 Microsoft 账号；确认 Azure 账户类型为「仅个人」 |
| 改了 Client ID 后旧回调回来 | 「OneDrive 授权应用 ID 已更改，请重新登录 OneDrive。」（`OneDriveAuthManager.kt`） | 重新登录；旧回调作废 |

#### C5.6 路径/文件找不到

| 现象 | 预期提示 | 恢复 |
| :--- | :--- | :--- |
| OneDrive 路径写错 | 附件卡片「OneDrive 里找不到这个 PDF」；解析层「OneDrive 中找不到这个 PDF，请检查路径与文件名」（`OneDriveGraphClient.kt`、`ItemDetailPane.kt`） | 核对路径是否为 `Zotero/storage`；点「保存路径」后重新打开/重新下载 |
| 电脑端 Zotero 未同步附件到 OneDrive | 同上 | 先在电脑端完成 Zotero → OneDrive 同步；确认 `<KEY>/<文件名>` 存在 |
| 401/登录过期 | 「OneDrive 登录已过期，请前往「设置」重新授权」（`OneDriveFileManager.kt`） | 重新登录 OneDrive；不要清空文库 |
| 429/503 | 「OneDrive 请求过于频繁，请稍后再试」/下载失败提示；可能自动重试一次 | 稍后重试；不要连续点 |
| PDF 受密码保护 | 「此 PDF 受密码保护，内置只读阅读器暂不支持解密」（`PdfReaderLogic.kt:64-65`） | 用附件菜单「用外部阅读器打开」；这是已知限制，不是登录失败 |
| 本地缓存被清/被 LRU 淘汰 | 可能显示「PDF 文件不存在：&lt;文件名&gt;」，也可能重新走下载 | 点附件菜单「重新下载」；不要清空全部数据 |

#### C5.7 退出登录/换账号

- 「退出登录」清除账号信息与 token，但保留已下载 PDF 与文库（`MainViewModel.kt`）；再打开未缓存 PDF 会提示去设置登录 OneDrive（Client ID 通常仍在）。
- 换 Microsoft 账号：**不要先退出登录**；直接点「重新登录 OneDrive」，App 会用 `prompt=select_account` 强制账号选择（`OneDriveAuthManager.kt`、`MainViewModel.kt`）。如果已经退出登录，再登录时 App 不再加 `prompt=select_account`，需要在浏览器里自行切换 Microsoft 账号，否则可能复用浏览器当前账号。
- 换 Azure Client ID：保存新 ID 或点登录会清理旧应用的 token/profile/pending PKCE（`OneDriveAuthManager.kt`；`OAuthSessionLifecycleTest` 中有对应用例，本轮未运行）；必须重新授权。
- 不要为了换账号而「清除全部数据」；只有确认要清空本地文库/PDF 时才用。

---

## 6. 跨路径恢复矩阵

| 事件 | 路径 A（Zotero） | 路径 B（本地 SAF） | 路径 C（OneDrive） |
| :--- | :--- | :--- | :--- |
| 拒绝/撤销授权 | Key 无 library 权限 → 重建 Key；无 notes → 补权限后「重新拉取全部」；带 write → 换只读 Key；撤销/403 → 新 Key | 选择器取消 → 原状态不变；权限失效 → 重新选择；目录不可读 → 重新选 `storage`；不再用 → 取消本地文件夹 | `access_denied` → 重新登录；关闭页面 → 换浏览器/粘贴回调/TTL；配置错误 → 修 Azure |
| 换浏览器 | N/A；在电脑/其他浏览器创建 Key 后粘贴 | N/A；换系统文件选择器/DocumentsUI | 等待面板「换浏览器」→ chooser → Edge/Chrome；新 state/PKCE；旧回调作废 |
| 粘贴回调 | N/A；粘了也只会验证失败 | N/A；不要把回调当目录 | 设置 → OneDrive → 展开粘贴框 → 完整 `zoterood://oauth/callback?code=...&state=...` → 完成登录；10 分钟内；错误按 NO_SESSION/EXPIRED/STATE_MISMATCH 处理 |
| 离线重开 | 本地 Room 可读；同步失败有重试；不清数据 | 飞行模式下从未打开过的 PDF 可读（强证据）；权限失效则回退/提示 | 已缓存 PDF 可读；未缓存失败可重试；token 刷新网络错误不清 token |
| 清除全部数据 | 删 Key/文库/PDF；需重配 | 释放 SAF 授权；原文件不删；需重选 | 删 token/Client ID/文库/PDF；需重新登录 |
| 卸载重装 | 系统备份不可用（`allowBackup=false`）；卸载前导出的配置备份可恢复 Key 与偏好，文库需重新同步，阅读进度丢失（`docs/releasing.md` §7.1） | 授权释放；需重选（配置备份不含 SAF 授权） | 未导出备份则需重新登录，PDF 缓存丢失 |

---

## 7. 哪些必须真机，哪些可以 JVM/静态覆盖

### 7.1 必须真机（本轮全部未覆盖）

| 检查 | 为什么必须真机 |
| :--- | :--- |
| 安装/首启/首屏布局 | Compose 实际渲染、字号、折叠屏/外屏、IME 弹起、三键导航；模拟器不能替代目标机型 |
| 系统 SAF 文件选择器与持久授权 | `OpenDocumentTree` 的实际 provider、重启后权限、SD 卡/云盘 provider 行为 |
| 自定义 scheme 回跳 | `OAuthRedirectActivity` 是否被浏览器交给 App、OEM 浏览器是否拦截、任务栈是否正确 |
| Microsoft 登录/同意/MFA | 真实账号、真实租户、真实 consent 页面；无法用 mock 代替 |
| 换浏览器 chooser | 系统 chooser 的实际候选、默认浏览器、OEM 浏览器行为 |
| 粘贴回调的剪贴板/IME | 密码遮罩、长按粘贴、剪贴板清理、Android 13+ 剪贴板提示 |
| 飞行模式/重启/强制停止 | 网络状态、进程死亡、Keystore TEE/StrongBox 持久化、Room WAL 恢复 |
| PDF 渲染/FileProvider/外部阅读器 | `PdfRenderer`、文件 URI 授权、加密 PDF、字体/大文件 |
| 缓存 LRU/磁盘上限 | 真实存储、系统清理、`pdf_cache` 文件与 DB 指针一致性 |
| 折叠/分屏/TalkBack/200% 字体 | 窗口尺寸变化、无障碍语义、阅读器分屏；P1 但发布前应覆盖 |

### 7.2 可在 JVM/CI 覆盖的部分（本轮未运行）

以下测试文件存在，但撰写本文时没有运行 Gradle，不能记为通过（用例数随源码增改而变，以文件内 `@Test` 为准；2026-12-06 核对，CI 的 `check` 工作流在历史压缩之前的每次推送上都通过，当前提交的结果见 GitHub Actions 与 `docs/releasing.md` §1.1）：

| 测试文件 | 相关测试点（以文件内用例为准） | 与三路径的关系 |
| :--- | :--- | :--- |
| `app/src/test/java/io/github/lionelsy/zoteroreader/data/onedrive/OneDrivePastedCallbackTest.kt` | 粘贴链接提取、引号/中文括号、foreign URI、超长输入、PKCE 复用、过期/重放 | 路径 C 的粘贴回调逻辑前置 |
| `app/src/test/java/io/github/lionelsy/zoteroreader/data/onedrive/OAuthSessionLifecycleTest.kt` | 10 分钟 TTL、state 常量时间比较、一次性消费、并发重复回调、refresh 范围、Client ID 变更 | 路径 C 的会话/安全前置 |
| `app/src/test/java/io/github/lionelsy/zoteroreader/data/onedrive/OneDriveSignInUiLogicTest.kt` | 可信浏览器排序、默认 OEM 浏览器回退、拒绝原因文案、not-ready 文案 | 路径 C 的换浏览器/错误文案前置 |
| `app/src/test/java/io/github/lionelsy/zoteroreader/ui/sidebar/UiCopyTest.kt` | 首启卡片门控、空态文案、同步状态措辞 | 路径 A 的首启/空态前置 |
| `app/src/test/java/io/github/lionelsy/zoteroreader/data/onedrive/OneDriveFileManagerAttachmentMatchTest.kt` | 附件 Key/文件名匹配、SAF/Graph 选择规则 | 路径 B/C 的错配前置 |
| `app/src/test/java/io/github/lionelsy/zoteroreader/data/zotero/ZoteroSyncRepositoryTest.kt` | 同步水位、重试、解析 | 路径 A 的同步前置 |

建议执行的命令（来自 `docs/decisions.md` §2.8 的「验证方式」；撰写本文时未执行）：

```bash
# 待执行；本轮未运行
bash docker-build.sh :app:testDebugUnitTest \
  --tests 'io.github.lionelsy.zoteroreader.ui.sidebar.UiCopyTest' \
  --tests 'io.github.lionelsy.zoteroreader.data.onedrive.OneDriveSignInUiLogicTest' \
  :app:assembleDebug
```

注意：上述命令只覆盖 JVM 逻辑与打包，不等于三路径真机验收；`app/src/androidTest` 目录现在存在（3 个文件、9 个 `@Test`：`OnboardingSmokeTest`、`MigrationInstrumentedTest`、`SecretStoreInstrumentedTest`；2026-12-05 `test -d` 返回 0），但至今没有在任何设备上运行过，也不能替代三路径的真机验收。它们的运行方式（入口 `./gradlew :app:connectedDebugAndroidTest`，需要宿主机工具链与一台设备或模拟器）写在 `CONTRIBUTING.md`「测试要求」，本文不另列。

---

## 8. 本轮执行状态（不得改写为通过）

### 8.1 路径状态

| 路径 | 正常流程 | 拒绝授权 | 换浏览器 | 粘贴回调 | 离线重开 | 结论 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| A Zotero 文库/笔记 | 未执行 | 未执行 | 不适用 | 不适用 | 未执行 | 未验收 |
| B 本地 SAF | 未执行 | 未执行 | 不适用 | 不适用 | 未执行 | 未验收 |
| C OneDrive 自填 Client ID | 未执行 | 未执行 | 未执行 | 未执行 | 未执行 | 未验收 |

### 8.2 撰写本文时实际做过的静态核对

> 以下是撰写本文时（首版与 2026-12-04 增补）做过的只读核对。其中三条的结论已被 2026-12-05 的复核更新，逐条标注；源码行号是当时的值。

- 读 `docs/decisions.md` §2.8（P0-7 首屏三路径）：明确「无真机/真实账号，三路径未验收」。
- 读 `README.md`（首版时为 ，现已重排为「3 分钟快速开始」「常见故障」等小节）：安装/OneDrive 回跳/PDF 错误文案。
- 读 `FirstRunGuideCard.kt`、`strings.xml`：当前首启为 1 条必做 + 2 条可选的三条路径，不是三个顺序步骤。
- 读 `SettingsScreen.kt`：Key 验证、OneDrive 登录/换浏览器/粘贴回调/本地文件夹入口。
- 读 `OneDriveAuthManager.kt`：PKCE、10 分钟 TTL、state 校验、`access_denied` 映射。
- 读 `OneDriveFileManager.kt`：本地镜像 → 缓存 → Graph 的解析顺序、SAF 状态。
- 读 `ZoteroSyncRepository.kt`、`1116`：Key 验证、账号切换清库、401/403 文案。
- 读 `MainViewModel.kt`：OneDrive 成功/取消/粘贴、PDF 来源门控、配置保存、not-ready 文案。
- 读 `AndroidManifest.xml`（权限、`<application>`、OAuth 回调 Activity）；`app/build.gradle.kts`（当时版本字段在 `:12-20`，现已移到 `version.properties`）。
- 运行 `grep -rn "first_run_path_" app/src/main/java app/src/test`：首版时无输出、exit=1。**2026-12-05 复跑：有输出、exit=0**（`FirstRunGuideCard.kt` 6 处），三路径文案已被引用（见 §2.3）。
- 运行 `test -d app/src/androidTest`：首版时 exit=1、`ls app/src` 仅 `main test`。**2026-12-05 复跑：exit=0**，目录里有 3 个测试文件、9 个 `@Test`，从未在设备上运行。
- 运行 `grep -c "@Test"` 统计上述三个 OneDrive 测试文件：首版时为 11、20、10；此后测试文件有增改（2026-12-05 为 11、36、10），以当前文件为准。

### 8.3 明确未运行/未取证

- 未运行 `docker-build.sh`、`./gradlew`、`testDebugUnitTest`、`assembleDebug`、`lint`。
- 未执行 `adb install/uninstall/force-stop`，未安装任何 APK。
- 未连接真机/模拟器；未开飞行模式、未重启设备、未杀进程。
- 未登录 Zotero，未创建/撤销 API Key，未同步任何真实文库。
- 未注册/登录 Azure，未访问 Microsoft 同意页，未授权 OneDrive，未下载任何 PDF。
- 未使用 SAF 选择器，未授权任何本地文件夹。
- 未截图、未录屏、未读取设备 logcat；本文没有任何真机结果。

---

## 9. 需要人工/维护者决定的事项

### 9.1 本轮临时默认（不构成发布授权）

| ID | 临时默认 | 对本测试计划的影响 |
| :--- | :--- | :--- |
| D-01 | LICENSE 暂按 Apache-2.0 准备 | 测试包不得对外分发；正式许可待确认 |
| D-02 | 保留 `Zotero Reader`、`applicationId=io.github.lionelsy.zoteroreader`、scheme `zoterood` | 测试按此包名/回调执行；公开前需商标许可或改名 |
| D-03 | 首发渠道按 GitHub Releases 草稿准备，不推送、不发布 | 本计划不创建 tag/release/GitHub Release |
| D-04 | 隐私政策不部署公网 URL，应用内展示本地文本 | 三路径测试不依赖公网隐私 URL；应用内入口另行验收 |
| D-05 | OneDrive 继续使用用户自填 Azure Client ID，公共 Client ID 延期 | 路径 C 必须以自填 Client ID 为前置；不得假设开箱即用 |
| D-06 | release 签名只用演练证书（不在仓库内，由维护者提供），正式 keystore 由维护者提供 | 本计划只针对 Debug APK；不验证正式签名升级 |
| D-07 | 无真机/模拟器，设备项标记未覆盖 | 本文所有设备步骤均为「未执行」；不得写「设备已验证」 |
| D-08 | 不提交 F-Droid/Play，不创建远端 tag，不 push，不发布 | 测试结论只用于本地验收，不构成发布批准 |

### 9.2 必须由人工/维护者完成

- [ ] 提供真机/模拟器矩阵与执行窗口：至少 Android 10+ 一台，建议覆盖 API 29/31/33/34/35；vivo X Fold 6 优先；含折叠/展开、IME、200% 字体、TalkBack（H-09）。
- [ ] 提供独立的 Zotero 测试账号与可撤销的只读 API Key（library + notes，无 write），以及负例 Key（无 library / 无 notes / 带 write / 已撤销）。
- [ ] 提供 Microsoft 个人测试账号、Azure 应用注册（personal accounts only、public client、redirect `zoterood://oauth/callback`）与测试 OneDrive 目录 `Zotero/storage`；确认继续使用用户自填 Client ID，公共 Client ID 延期（D-05/H-07）。
- [ ] 提供本地 SAF 镜像样本：`storage/<KEY>/<file>.pdf`，至少 1 个从未在 App 打开过的 PDF；确认样本可离线读取。
- [x] 首屏三路径已接线（`FirstRunGuideCard.kt` 三条路径 + `MainScreen.kt` 的 SAF/OAuth 回调）；执行本剧本 §2.3 前只需确认构建与 §2.1 一致。
- [ ] 确认应用名称/商标许可或改名（D-02/H-02）；若改名/改包名/scheme，需重跑路径 C 的浏览器回跳与粘贴回调。
- [ ] 确认隐私政策最终文本、应用内入口与联系人（D-04/H-03）；本计划不替代隐私验收。
- [ ] 确认 LICENSE 最终文本与 NOTICE（D-01/H-01）。
- [ ] 提供正式 release keystore/alias/口令/保管人（D-06/H-04）；本计划只用 Debug 包。
- [ ] 确认 GitHub Releases 草稿/发布授权；本轮不创建远端 release、不 push、不发布（D-03/D-08/H-08）。

---

## 附录 A：关键文案与源码锚点

| 主题 | 锚点 |
| :--- | :--- |
| 首启三路径 | `FirstRunGuideCard.kt:214-215`（路径 1）（路径 2）（路径 3）；`strings.xml`（标题/副标题）（三路径文案与非官方声明） |
| 三路径文案 | `strings.xml`；`grep -rn "first_run_path_" app/src/main/java app/src/test` 命中 `FirstRunGuideCard.kt` |
| Key 验证/权限 | `SettingsScreen.kt`（验证并保存）（无 notes 告警）（含写权限）；`ZoteroSyncRepository.kt` |
| 首次同步提示 | `strings.xml` 的 `settings_key_verified_next`、`settings_first_sync_hint`；`README.md`「A. Zotero 文库与笔记（必做）」 |
| 本地 SAF 入口 | `SettingsScreen.kt` 的本地文件夹区块：区块标题「本地文件夹 PDF（可选）· 状态」、「已授权读取文件夹」、「读取权限已失效」提示、「选择文件夹 / 重新选择文件夹」、「取消使用本地文件夹」 |
| SAF 解析顺序 | `OneDriveFileManager.kt`（mirror → cache → Graph）（本地路径）（SAF） |
| SAF 状态 | `OneDriveFileManager.kt` |
| 本地文件夹保存/授权 | `MainViewModel.kt`（takePersistableUriPermission） |
| OneDrive 登录 | `SettingsScreen.kt`（登录）（等待）（换浏览器）（取消） |
| 粘贴回调 | `SettingsScreen.kt`（展开）（输入）（完成登录）；`strings.xml` |
| OAuth 会话/TTL | `OneDriveAuthManager.kt`（authorize）（10 分钟）（粘贴上限 4096）（提取）（错误映射） |
| 浏览器选择 | `OAuthBrowserLauncher.kt` |
| OneDrive 成功文案 | `MainViewModel.kt`（正在完成）（已连接） |
| PDF 来源门控 | `MainViewModel.kt`；`ItemDetailPane.kt` |
| PDF 错误 | `PdfReaderLogic.kt`；`OneDriveGraphClient.kt`；`ItemDetailPane.kt` |
| 清单/构建 | `AndroidManifest.xml`（权限、`<application>`、OAuth 回调 Activity）；`app/build.gradle.kts:77-79`；`version.properties:4-5` |

## 附录 B：单次执行记录模板

```text
路径：A / B / C
日期时间：
执行人：
设备型号 / Android API：
App versionName / versionCode：
构建来源（Debug APK 路径 / 构建任务）：
网络：Wi-Fi / 蜂窝 / 飞行模式
账号：Zotero 用户名（脱敏） / Microsoft 显示名（脱敏）
当前 PDF 来源：未配置 / SAF &lt;显示名&gt; / OneDrive &lt;账号&gt;

步骤编号：
操作：
实际结果：
与预期差异：
证据文件（截图/录屏/脱敏日志）：
判定：未执行 / 通过 / 失败 / 阻塞 / 不适用
备注（是否含敏感信息已清理）：
```
