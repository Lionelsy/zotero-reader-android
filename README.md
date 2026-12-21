[English](README.en.md) | 简体中文

# Zotero Reader

在 Android 手机上，以只读方式浏览自己的 Zotero 文库、笔记和 PDF。

Zotero Reader 是非官方、只读的 Zotero 客户端：从 Zotero 个人库同步书目、笔记和批注，PDF 按需从 OneDrive 或手机本地文件夹读取。应用没有自有服务器，也不运营账号系统；请求直接发往 Zotero、Microsoft 和 GitHub，你用自己的 Zotero API Key 与自建 Azure 应用登录。

> **状态：** 当前版本 `1.2.0`，通过 GitHub Releases 分发正式签名 APK，也可从源码自行构建。

![展开态三栏视图：左侧是分组与标签，中间是文献列表，右侧是所选文献的详情](docs/screenshots/library-zh.png)

## 功能

- 只读同步 Zotero 个人文库：条目、多级分组（Zotero 分类）与标签、HTML 笔记、PDF 批注；日常同步只取变化。
- 摘要、笔记和批注可以离线阅读；已经缓存的 PDF 断网也能打开。
- PDF 按需取用：OneDrive 个人账户（只读），或手机上已有的 `Zotero/storage` 副本；原件不会被修改或删除。
- 内置 PDF 阅读器：缩放、双页对开、四档纸色（原白 / 暖纸 / 柔灰 / 夜间）、屏幕常亮、双击智能适宽、页码记忆；文献列表顶部有「继续阅读」卡，可回到上次读的 PDF 和页码；同一文献恰好有一份双语 PDF（文件名含 `_zh-CN_dual`，或带 `BabelDOC_translated` 标签）和一份普通 PDF，且两者的文件名都不像补充材料时，可一键在两份 PDF 之间切换并尽量保持阅读位置。也可以在详情页的 PDF 菜单里手动指定原版与译文；手动配对优先于文件名判断。
- 应用内 PDF 下载队列与合并进度通知：单篇/批量/翻译版/分组预取共用统一队列与后台前台服务；缓存上限可选 500MB、1GB、2GB（默认）、5GB 或不限，超限时先清理最久未打开的 PDF，Android 15 系统时限停止时保留已完成缓存。
- 批量下载翻译版 PDF：文献列表长按或顶栏进入多选，与侧栏分组预取共用停靠在底部的确认卡；可临时切换「仅译版 / 无译版下原文 / 全部 PDF」和「单栏优先 / 双语优先 / 两者都下」，默认仅译版、单栏优先；识别顺序为手动配对 > `BabelDOC_translated` 标签 > 严格文件名标记，无译版、歧义或已离线自动跳过。
- 可选的「回到应用时自动增量同步」（默认关闭）：仅在打开或回到应用且距上次成功同步超过 6 小时时尝试一次增量同步，不请求全量，失败会退避；不增加网络权限，也不会在后台定时运行。
- 折叠屏和平板自适应单栏、双栏、三栏；阅读 PDF 时可以把笔记与批注分屏对照。
- 视图包括全部文献、未读、最近阅读、已缓存离线、全部笔记；文献搜索覆盖标题、作者、摘要、标签和笔记正文，匹配任意一位作者，输入多个词时每个词都要命中；除全部文献和全部笔记外，搜索默认限于当前视图，可一键搜整个文库。
- 配置备份：把 Zotero Key、OneDrive 登录和阅读偏好导出为密码加密的 `.zoterood` 文件，重装或换机后导入；可选带上本地阅读进度（已读标记与最后阅读时间、PDF 页码与总页数、折叠与固定的分组）。导入后分组的折叠与固定状态立即与本机已有的合并，已读标记和页码只补到本机还没有进度的条目，文库还没同步到的行在同步成功后补回。
- 界面默认跟随系统语言显示中文或英文；Android 13 及以上可以在设置里单独选择应用语言（跟随系统 / 简体中文 / English）；隐私政策和开源许可可以离线查看。

## 界面截图

| 阅读器：PDF 与批注分屏对照 | 搜索标题、作者、标签与笔记全文 |
| :---: | :---: |
| ![阅读器左侧显示 PDF，右侧列出这篇文献的批注](docs/screenshots/reader-zh.png) | ![搜索 learning 得到的结果列表](docs/screenshots/search-zh.png) |

| 手机：文献列表 | 手机：PDF 阅读 | 首次启动引导 |
| :---: | :---: | :---: |
| ![手机单栏的文献列表](docs/screenshots/phone-library-zh.png) | ![手机上的 PDF 阅读](docs/screenshots/phone-reader-zh.png) | ![首次启动时的三条路径引导](docs/screenshots/onboarding-zh.png) |

截图来自 Android 模拟器，文库是公开论文的示例数据。

## 下载与安装

- 从 [GitHub Releases](https://github.com/Lionelsy/zotero-reader-android/releases) 下载 `zotero-reader-<版本>.apk`（可对照同页的 `SHA256SUMS.txt` 校验文件完整性），也可以见下文「从源码构建」自行编译。
- 系统要求：Android 8.0（API 26）及以上。

## 三步上手

三条路径共用 Zotero 文库配置；本地文件夹和 OneDrive 只解决「PDF 从哪里读」，不能替代文库同步。

| 你想读 | 需要做什么 | 额外准备 |
| :--- | :--- | :--- |
| 摘要、笔记、批注 | **A（必做）** | Zotero 只读 API Key |
| 手机里已有的 PDF | **A + B（可选）** | 一份 `Zotero/storage` 本地副本 |
| OneDrive 里的 PDF | **A + C（可选）** | 自建 Azure 应用并填写 Client ID |

### A. Zotero 文库与笔记（必做）

1. 安装并打开 App。首启卡片点 **「去粘贴 Key」**；也可以从侧栏进入 **设置 →「Zotero 文库」**。
2. 打开 <https://www.zotero.org/settings/keys/new>：描述随意填写；个人文库只勾 **`Allow library access`** 和 **`Allow notes access`**；**不要勾 `Allow write access`**；Default Group Permissions 保持 `None`；点 **Save Key**，复制只显示一次的 Key。
3. 回到 App 粘贴 Key，点 **「验证并保存」**。看到「已验证只读 Zotero API Key」后，点 **「立即同步」**。
4. 首次同步是拉全库：进度里的 N 是论文、附件、笔记和批注的总数，不是论文篇数。同步期间会运行前台服务并显示进度；Android 13 及以上如果没有允许通知，通知栏看不到进度，但同步照常进行。按设计可以退到后台；中断后已写入的批次和同步位置会保留，再点同步会接着拉取。

同步完成后，摘要、笔记和批注都能离线阅读；PDF 还没有下载，需要继续选 B 或 C。

### B. 手机里已有的 PDF（本地文件夹，可选）

1. 把 Zotero 数据目录里的 `storage` 文件夹复制到手机（FolderSync、Syncthing、USB 均可），目录结构必须是 `storage/<附件Key>/<文件名>.pdf`；`<附件Key>` 就是 Zotero 附件的 8 位 key。
2. 打开 **设置 →「OneDrive（PDF 云端存储）」** 卡片。这张卡片同时管理 OneDrive 和本地文件夹；拉到卡片底部，点 **「本地文件夹 PDF（可选）· 状态」** 这一行，再点 **「选择文件夹」**。
3. 选 `storage` 目录本身，不要选它的父目录 `Zotero`，也不要只选某个 `<附件Key>` 子目录。
4. 打开带 PDF 的文献。App 会把文件复制到应用私有缓存后再阅读；原文件只读，不会被修改或删除。这份副本计入缓存，也参与按上限清理。

### C. OneDrive 里的 PDF（可选）

前提：有个人 Microsoft 账户；工作或学校账户会登录失败。需要一次性注册 Azure 应用（通常 5–10 分钟），之后登录约 1 分钟。

1. 用个人 Microsoft 账户登录 <https://portal.azure.com/>，进入 **Microsoft Entra ID → 应用注册 → 新注册**。
2. 名称任意；**受支持的账户类型**选择 **「仅个人 Microsoft 账户」**。
3. **重定向 URI** 平台选 **「公共客户端/本机（移动和桌面应用程序）」**，值精确填写 `zoterood://oauth/callback`，然后点 **注册**。
4. 在「概述」页复制 **应用程序(客户端) ID**。不要创建 Client Secret。
5. 回到 App 的 **设置 →「OneDrive（PDF 云端存储）」**：粘贴 Client ID；**「OneDrive 里的 PDF 文件夹」** 默认是 `Zotero/storage`，按实际目录修改；点 **「登录 OneDrive」**，在系统浏览器登录并同意只读授权。成功后卡片会显示已连接账号。
6. 浏览器没有自动跳回 App：在等待面板点 **「换浏览器」** 选 Chrome 或 Edge；或复制地址栏里以 `zoterood://oauth/callback` 开头、同时含 `code=` 与 `state=` 的整段 URL，展开 **「登录后没有自动跳回 App？」**，粘贴后点 **「完成登录」**。登录会话只有 10 分钟，这段 URL 含一次性授权码，不要发给他人。

路径规则：App 先按 `<OneDrive 根路径>/<附件Key>/<文件名>` 精确查找；文件名不一致时只接受与 Zotero 文件名唯一匹配的 PDF，有多个相近文件会报「附件匹配失败」，不会随便挑一个。

## 隐私与权限

- 没有自有服务器，也没有广告、统计或第三方崩溃上报；文库数据只在手机、Zotero 和 OneDrive 之间流转。
- 对 Zotero 只发 `GET`，不会创建、修改或删除条目、笔记、批注或附件记录。
- OneDrive 只申请两项数据读取权限（`Files.Read`、`User.Read`）和一项保持登录的 `offline_access`；服务端的 `Files.Read` 覆盖整个个人 OneDrive，应用代码只访问你配置的路径。
- 应用只声明联网、前台服务与通知权限；本地文件夹通过系统文件选择器授权，不申请存储权限。
- Zotero API Key 和 OneDrive 令牌用 Android Keystore 加密保存；本地文库和 PDF 缓存没有应用层加密，依赖 Android 应用沙盒。
- 只有你在设置页点「检查更新」时，应用才向 GitHub 发送一次不带凭据的请求。

详见 [PRIVACY.md](PRIVACY.md)。

## 已知限制

- 只同步 Zotero 个人库；群组文库不在本版范围。
- OneDrive 只支持个人 Microsoft 账户，也没有内置公共 Client ID：每位用户都要自己注册 Azure 应用，工作或学校账户会登录失败。
- 没有后台定时同步、开机自启或系统调度任务；同步、登录和下载都由你在 App 内触发（可选的「回到应用时自动增量同步」默认关闭，且只在你回到应用时做增量）。大库首次同步和全量重建可能要几分钟。
- OneDrive 的 `Files.Read` 在 Microsoft 服务端是整个个人 OneDrive 的读取权限，无法限制到单个子目录。
- 本地文库和 PDF 缓存没有应用层加密；设备已 Root 或解锁 Bootloader 时，具备 root 权限的程序可能读取这些文件。
- 内置阅读器不能解密受密码保护的 PDF，需要用外部阅读器打开。
- 笔记超过约 1 MB 时会省略内嵌图片或截断尾部，并在笔记里插入提示。
- 「检查更新」只读取 GitHub 上已有的正式 Release；应用内不下载也不安装更新。

## 常见问题

| 问题 | 简短回答 |
| :--- | :--- |
| 同步后为什么打不开 PDF？ | 还没有配置本地文件夹（B）或 OneDrive（C）；文献信息和笔记不受影响。 |
| OneDrive 提示找不到这个 PDF？ | 电脑端还没把附件传到 OneDrive，或根路径填错；核对 `Zotero/storage/<附件Key>/<文件名>`。 |
| 提示「附件匹配失败」？ | 同一附件目录里有多个相近文件，或文件名与 Zotero 记录不一致；只留一个或改成与 Zotero 文件名一致。 |
| 本地文件夹提示权限失效？ | 到设置页重新选择 `storage`；失效时只用已经缓存的副本，不会自动改从 OneDrive 下载。 |
| PDF 受密码保护？ | 内置阅读器不解密，用附件菜单里的「用外部阅读器打开」。 |
| 同步一直停在重试？ | 等自动退避完成，不要反复点同步；确认网络可达、Key 没有被撤销。 |
| 重装或换手机怎么保留配置？ | 先导出配置备份（勾选「包含本地阅读进度」可一并带走阅读进度），再在新安装里用同一个 Zotero 账号导入；文库和 PDF 要重新同步、下载。分组的折叠与固定状态导入后立即与本机已有的合并，已读标记和页码只补到本机还没有进度的条目，文库还没同步到的行在同步成功后补回。 |
| 可以切换界面语言吗？ | 可以。Android 13 及以上在设置 →「阅读、缓存与安全」→「应用语言」里选择跟随系统、简体中文或 English；Android 12 及以下这一项不可用，界面跟随系统语言。 |

同步、缓存、批量下载、备份与卸载的数据影响见 [使用说明](docs/guide.md)。

## 从源码构建

需要 JDK 17 和 Android SDK 35，或者只用 Docker 运行 `bash docker-build.sh`；debug APK 在 `app/build/outputs/apk/debug/app-debug.apk`。完整的环境、测试与产物说明见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 商标与非官方声明

许可证全文见 [LICENSE](LICENSE)，第三方组件的归属见 [NOTICE](NOTICE)。Zotero 是 Corporation for Digital Scholarship 的注册商标；本项目是第三方非官方客户端，与 Zotero 项目、Corporation for Digital Scholarship 及 Microsoft 均无隶属、赞助或背书关系，OneDrive、Microsoft 等名称归各自所有者。

## 文档

- [使用说明](docs/guide.md)
- [架构](docs/architecture.md)
- [设计决定](docs/decisions.md)
- [发布流程](docs/releasing.md)
- [贡献指南](CONTRIBUTING.md)
- [安全政策](SECURITY.md)
- [更新日志](CHANGELOG.md)
