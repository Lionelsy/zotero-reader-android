# 截图清单与采集说明（待补）

**当前状态：仓库里没有任何截图。** 截至 2026-12-03，`docs/screenshots/` 目录此前不存在；本文件是目录内唯一的文件，没有任何 `.png` / `.jpg` / `.webp` 图片。下表的「状态」列全部是 **待补**。（2026-12-05 复核：`docs/screenshots/` 仍只有本 README；仓库里另有 `docs/branding/` 下的图标文件，不是截图。）

本文只定义"要拍什么、怎么拍、怎么脱敏、怎么验收"，**不是截图已完成的证据**，也不得把本文当作 UI 验收通过的记录。

## 0. 为什么现在没有截图

- 本轮没有真机、模拟器或测试账号；这一点在 `docs/decisions.md` 的 D-07 和 `docs/onboarding-test-plan.md` 的「证据纪律」一行中已明确记录。
- `docs/onboarding-test-plan.md` 要求每一步至少保留一张截图或录屏，但所有步骤的「结果」列都是「未执行」。截图必须来自实际执行，不能从代码或设计稿推导。
- 因此本目录只提交**采集计划**，不提交占位图、示意图、设计稿或生成的假 UI。没有文件就是没有文件。

> 采集截图不会自动产生"设备已验证"的结论。截图只能证明"某个画面在某个设备/版本上出现过"；稳定性、性能、崩溃恢复仍需 `docs/onboarding-test-plan.md` 的步骤和日志。

## 1. 采集原则

1. **必须真机（或明确标注的模拟器）**。折叠屏展开/折叠、OAuth 浏览器回跳、SAF 授权、Keystore/StrongBox、通知与最近任务这几类，模拟器不能替代真机。
2. **使用演示库或脱敏库**。不要用真实个人文库的标题、作者、笔记正文、批注内容截图。若只能使用真实库，必须逐处打码或裁掉。
3. **一张图只表达一个状态**。不要用拼图、箭头标注或后期合成来"证明"交互；需要展示流程时用多张图或录屏。
4. **保留原始 PNG**。不要上传经过聊天软件二次压缩的图片；不要加带个人信息的文件名。
5. **状态列只能由采集者改为「已采集」**，并同时填写设备、Android API、App `versionName`、日期。没有文件时不得改状态。
6. **敏感信息零容忍**：API Key、OAuth 回调 URL、`access_token` / `refresh_token`、账号邮箱、带用户名的绝对路径，任何一项出现都算不合格，必须重拍。

## 2. 截图清单

建议文件名使用两位数序号 + 画面名，全部放在本目录。下表的「必须可见」是验收时的最低要求；「脱敏重点」是重拍的高风险点。

| 文件名（建议） | 画面 / 状态 | 必须可见 | 脱敏重点 | 状态 |
| :--- | :--- | :--- | :--- | :--- |
| `01-first-run-guide.png` | 干净安装后首次启动，空文库 | 「开始阅读：1 条必做，2 条可选」卡片；路径 1 徽标「必做」，路径 2/3 徽标「可选」且按钮可点 | 不出现任何 Key、账号、文库内容 | 待补 |
| `02-zotero-settings.png` | 设置页 Zotero 卡片，Key 已验证 | 「已验证只读 Zotero API Key」状态；Key 仅显示脱敏后缀 | 绝不能出现完整 Key；必要时裁掉输入框 | 待补 |
| `03-sync-progress.png` | 首次同步或增量同步进行中 | 列表顶部进度条与「已处理 x / N」计数；侧栏可见 | 文献标题用演示库；不要露出通知栏消息 | 待补 |
| `04-sync-error.png` | 同步失败后的列表顶部 | 红色错误条 + 「重试」；脱敏后的原因文本 | 错误文本不得包含 Key、URL 查询参数或令牌 | 待补 |
| `05-library-three-pane.png` | 展开内屏且宽度 ≥1002dp，三栏布局（840–1001dp 为两栏 + 抽屉） | 侧栏（文库/分组/标签）、文献列表、详情同时可见 | 分组名/文献标题用演示库 | 待补 |
| `06-item-detail.png` | 文献详情页 | 书目字段、笔记卡片、批注卡片（至少各一类） | 作者、摘要、笔记/批注正文需为演示内容或打码 | 待补 |
| `07-pdf-reader.png` | 内置阅读器打开一篇 PDF | PDF 页面、顶栏控件、页码/进度 | 使用公有领域论文或已获授权的演示 PDF；不要拍个人未发表稿件 | 待补 |
| `08-pdf-split-notes.png` | 展开内屏，PDF + 笔记/批注分屏 | 左侧 PDF 约 58%、右侧「对照研读」约 42%；两个页签可见 | 右侧笔记/批注正文需脱敏 | 待补 |
| `09-note-reader.png` | 全屏笔记阅读 | 排版后的 HTML 笔记正文；返回入口 | 笔记正文、标题、父文献名均需演示或打码 | 待补 |
| `10-onedrive-settings.png` | 设置页 OneDrive 卡片，已连接 | Client ID 输入框（可留空/打码）、路径 `Zotero/storage`、连接状态 | 账号邮箱/显示名必须打码；不要拍登录浏览器页面 | 待补 |
| `11-cache-settings.png` | 设置页缓存区域 | 当前占用、PDF 个数、五档上限、清空缓存入口 | 路径中如含用户名需裁掉 | 待补 |
| `12-compact-outer.png` | 折叠外屏（<600dp），单栏 | 列表或详情单栏；返回入口 | 同列表/详情脱敏要求 | 待补 |
| `13-oauth-waiting.png` | 登录 OneDrive 后的等待面板（可选） | 「换浏览器」「取消」；等待状态 | **绝不能出现浏览器地址栏、回调 URL 或 `code=`/`state=`** | 待补 |

补充说明：

- 「隐私政策」的截图暂缓：入口在源码里已经接通——设置页「隐私政策」卡片的「查看完整隐私说明」会打开随包的离线文本（`app/src/main/java/io/github/lionelsy/zoteroreader/ui/settings/SettingsScreen.kt:2196-2225`，`onClick = { showPrivacyPolicy = true }` 在 `:2211`），但还没有在设备上验证过。此前这里写的“设置页没有可达的阅读入口”已过时。等入口在设备上验证后再补条目；截图时注意不要把上方卡片里的账号邮箱或 Client ID 拍进去。
- **不要**用「设置页显示完整 Client ID」作为卖点截图；Client ID 虽是公开标识，但没有必要公开具体值。
- **不要**拍系统「最近任务」缩略图；若必须证明防截屏，另开条目并单独评审，不要混在常规截图里。

## 3. 采集步骤

### 3.1 前置

- 一台 Android 8.0（API 26）及以上设备；折叠屏需能切换展开/折叠。
- 可安装的 debug APK：`app/build/outputs/apk/debug/app-debug.apk`。
- `adb` 可用，设备已授权调试。
- App 的「防截屏」开关处于关闭状态（默认关闭）。开启后系统会阻止 `screencap`，画面会是黑屏；这不是截图失败，是 `FLAG_SECURE` 生效。
- 字体缩放保持默认（1.0），系统语言固定，关闭临时通知，避免状态栏干扰。
- 准备演示 Zotero 库、演示 OneDrive/本地文件夹、公有领域或已授权的 PDF。

### 3.2 命令模板

以下命令是**待执行模板**，本轮未运行：

```bash
# 安装 debug 包（会覆盖同签名 debug 安装）
adb install -r app/build/outputs/apk/debug/app-debug.apk

# 确认设备与 API
adb devices
adb shell getprop ro.build.version.sdk

# 逐张截图（文件名按上表）
mkdir -p docs/screenshots
adb exec-out screencap -p > docs/screenshots/05-library-three-pane.png

# 记录屏幕尺寸/密度，便于复核布局档位
adb shell wm size
adb shell wm density
```

折叠屏切换展开/折叠后，重新执行 `adb shell wm size` 并记录；同一画面在两种形态下各拍一张时，文件名加 `-inner` / `-outer` 后缀，例如 `05-library-three-pane-inner.png`。

### 3.3 建议的记录字段

采集后在对应条目旁（或单独的提交说明中）记录：

- 设备型号、Android API、屏幕尺寸/密度；
- App `versionName` / `versionCode`；
- 网络状态（Wi-Fi / 蜂窝 / 飞行模式）；
- 明/暗主题、字体缩放；
- 截图日期与采集人。

## 4. 脱敏检查清单

拍完先自查，再提交：

- [ ] 没有任何完整 Zotero API Key；界面只允许脱敏后缀（如 `••••••abcd`）。
- [ ] 没有 `zoterood://oauth/callback?code=...&state=...`、没有浏览器地址栏、没有 `code=` / `state=` 文本。
- [ ] 没有 `access_token`、`refresh_token`、`Bearer`、`Authorization`、Cookie。
- [ ] 没有 Microsoft 账号邮箱、显示名、头像（或已打码）。
- [ ] 没有真实个人文库的标题、作者、摘要、笔记、批注；演示库也要确认授权。
- [ ] 没有带用户名的绝对路径（`/data/user/0/...`、`/storage/emulated/...`、桌面同步目录）。
- [ ] 状态栏没有私人通知；最近任务/悬浮窗没有其他应用内容。
- [ ] PDF 内容为公有领域、预印本或已获授权，不侵犯版权。
- [ ] 图片 EXIF/元数据不含设备序列号、GPS、用户名（`screencap` 通常不带，但编辑/导出工具可能写入）。

## 5. 验收与入库

逐张执行：

```bash
# 文件存在且非空
test -s docs/screenshots/05-library-three-pane.png

# 确认是 PNG 且尺寸合理
file docs/screenshots/05-library-three-pane.png
sips -g pixelWidth -g pixelHeight docs/screenshots/05-library-three-pane.png
```

判据：

1. 文件真实存在、非空、是 PNG；
2. 尺寸与设备分辨率一致或为预期缩放，不是黑屏/纯色；
3. 100% 查看时满足上表「必须可见」，且通过 §4 脱敏清单；
4. 表格状态改为「已采集」，补设备/API/版本/日期；
5. 如果画面与当前源码不符（例如文案已改），重拍，不要用旧图冒充当前版本。

只有完成以上步骤，才能在 README 或发布说明中引用该截图。**本文没有完成任何一步；当前状态仍为「待补」。**

## 6. 本轮已执行的只读检查

- `ls docs/screenshots`：最初返回 `No such file or directory`；创建目录后只有本 README。
- `find . -path ./app/build -prune -o -type f \( -iname "*.png" -o -iname "*.jpg" -o -iname "*.webp" \) -print`：无输出，说明仓库（排除构建目录）没有图片资产。（2026-12-05 复跑同一条命令：命中 `docs/branding/folio-fetch-512.png`，是图标文件，不是截图。）
- 未安装 APK、未连接 adb、未截图、未使用真实账号。

## 7. 相关文档

- `docs/onboarding-test-plan.md`：干净安装三路径剧本、每步预期与证据要求；截图应作为该剧本的执行证据，而不是替代它。
- `docs/decisions.md`：D-07「无真机/模拟器，设备项标记未覆盖」。
- `README.en.md`：英文关键流程说明；截图补齐后可在此引用。
- `docs/architecture.md`：截图对应的界面/数据流背景。
