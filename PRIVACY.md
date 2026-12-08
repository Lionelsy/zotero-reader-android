# 隐私政策

文档版本：1.0.2

更新日期：2026-12-07

生效日期：2026-12-07

适用应用：Zotero Reader（Android 应用，applicationId 为 io.github.lionelsy.zoteroreader，versionName 为 1.0.1）

文档状态：本文本依据 2026-12-07 的当前代码编写，不是法律意见。当前没有公网网址；纯文本副本位于 app/src/main/assets/privacy_policy.txt，设置页“隐私政策”卡片里的“查看完整隐私说明”读取该文件（不发起网络请求）。发布前必须确保该副本与本文同步。

本应用是一个独立的第三方 Zotero 客户端：它从 Zotero 官方 Web API 只读同步你的个人文库，并按需从 Microsoft OneDrive 下载 PDF。应用没有自建后端服务器，也不运营收集个人数据的在线账户系统。你的数据主要在你的设备、Zotero 官方服务和 Microsoft OneDrive 之间流转。

## 1. 摘要

- 对 Zotero 只读：应用只发送 HTTP GET 请求，不会创建、修改或删除你的条目、笔记、批注、标签、分组或附件记录。
- 对 OneDrive 只读：应用只读取你配置路径下的 PDF 和文件元数据，不会向 OneDrive 上传、修改或删除任何文件。
- 应用不出售、不出租、不交易你的个人数据，不把数据用于广告、营销或用户画像。
- 当前版本没有广告、统计、归因或第三方崩溃上报 SDK，也没有接入 Firebase、AdMob、Sentry、Crashlytics 等服务。
- 应用声明 4 个 Android 平台权限（INTERNET、FOREGROUND_SERVICE、FOREGROUND_SERVICE_DATA_SYNC、POST_NOTIFICATIONS），不在运行时申请权限，也没有后台定时同步或常驻服务。
- 你主动同步时，应用会运行一个 dataSync 类型的前台服务，按设计让同步在你离开应用界面后继续。
- Zotero API Key、OneDrive 访问令牌和刷新令牌保存在 Android Keystore 保护的加密偏好中；系统 Keystore 不可用或运行时加解密失败时，应用改为只用内存保存此后输入的凭据（不写入磁盘），此前保存的凭据需要重新输入；本地文库和 PDF 缓存位于应用私有目录。
- 本地 Room 数据库保存文库元数据、笔记、批注、附件元数据和阅读进度；PDF 缓存位于 files/pdf_cache/，按上限做 LRU 清理。
- 应用自身发起的网络请求只连接 Zotero 官方 API、Microsoft 登录端点、Microsoft Graph、Microsoft 返回的 HTTPS 预签名下载地址，以及你手动检查更新时的 GitHub 公开发布接口；OAuth 登录页由系统浏览器加载。所有请求都不经过本应用的自有中转服务器。
- 应用不会自动检查更新。只有你在设置页点「检查更新」时，应用才会向 GitHub 发送一次不带任何凭据的请求；下载由浏览器完成，安装由系统安装器完成，应用内不下载、不安装（见 6.6 节）。
- 你主动导出的配置备份包含 Zotero API Key 和 OneDrive 长期刷新令牌，导出文件由你设置的密码加密；勾选“包含本地阅读进度”时，备份里还会多出本机阅读进度的标识符、数字与布尔值（见 5.4 节）。

## 2. 应用会连接的网络端点

应用代码自身发起的网络访问只有以下几类（系统浏览器加载的 Microsoft 登录页资源不在此列）：

- api.zotero.org：只读 Zotero Web API v3，全部为 GET。
- login.microsoftonline.com/consumers/oauth2/v2.0：在系统浏览器或 Chrome Custom Tabs 中打开授权页；授权码兑换和刷新令牌由应用直接向 /token 端点发送 POST。
- graph.microsoft.com：读取当前 Microsoft 账户资料，以及读取你配置的 OneDrive 路径和 PDF 文件，全部为 GET。
- Microsoft Graph 返回的 @microsoft.graph.downloadUrl 预签名 HTTPS 地址：用于下载当前 PDF，全部为 GET，请求不携带访问令牌。预签名地址失效时，应用改用 graph.microsoft.com 的文件内容地址下载。
- api.github.com：仅在你于设置页点「检查更新」时发送一次 GET，读取本项目最新的正式发布。请求不带访问令牌、Cookie 或任何 Zotero、Microsoft 凭据；User-Agent 里带有应用版本号。应用不会自行发起这个请求。
- 你主动点击应用内的外部链接（例如获取 Zotero Key 的网页、检查更新后的「打开发布页」）或使用外部 PDF 阅读器时，由 Android 系统把链接或只读文件 URI 交给对应的应用：网页链接交给浏览器，笔记里的邮件链接（mailto:）交给系统邮件应用，PDF 交给外部阅读器。这不是应用代码发起的网络请求。

除上述端点外，应用没有自有服务器、没有中转代理，也不向维护者控制的服务器上传文库、笔记、批注、PDF 或凭据。

系统浏览器在打开 Microsoft 登录页或你点击的外部链接时，可能加载该页面自身的资源；这些请求由浏览器发起，受浏览器和对应网站的政策约束，应用无法读取。

## 3. Zotero：API Key 与只读访问

### 3.1 你提供的 API Key

你需要在 zotero.org/settings/keys 创建个人 API Key，并粘贴到应用。建议只勾选 Allow library access 与 Allow notes access，不勾选 Allow write access。

Key 的实际权限由你在 Zotero 网页端决定。应用会调用 GET /keys/current 读取该 Key 的权限信息：如果返回的权限中没有个人文库读取权限，应用会拒绝保存；如果检测到用户级写权限或任意群组写权限，应用仍会保存，因为应用本身不会发送写请求，但设置页会显示“可能带有写权限”的提示，建议你更换为只读 Key。

### 3.2 只读的技术保证

应用对 Zotero 只声明并调用 6 个 GET 方法，分布在 5 个端点上：

- GET keys/current：校验 Key 与权限；
- GET users/{uid}/collections：同步分组；
- GET users/{uid}/items：同步条目版本列表，以及按 itemKey 批量读取条目详情（含笔记、附件、批注）；
- GET users/{uid}/items/top：文库较大时，在全量同步开始阶段优先读取顶层条目；
- GET users/{uid}/deleted：同步删除标记。

这些端点只指向你的个人文库（users/{uid}），应用不访问群组文库。网络层有两道独立拦截：

- 请求头拦截器拒绝任何非 GET 请求；
- 网络拦截器再次校验 GET、HTTPS 和目标主机/端口，目标锁定为 api.zotero.org，并禁用 HTTP 与 HTTPS 重定向。

因此，即使你填入的 Key 带有写权限，应用也不会向 Zotero 发送创建、修改或删除请求。

### 3.3 从 Zotero 读取并保存到本地的内容

应用会把下列内容写入本地 Room 数据库，用于离线浏览、搜索和阅读进度恢复：

- 分组的名称、层级和版本；
- 条目的书目元数据，例如标题、作者、日期、出版物、DOI、URL、摘要、extra、citation key、卷、期、页码、出版社等；
- 手动标签和自动标签；
- 笔记的 HTML 内容和纯文本；
- 附件的元数据，例如文件名、内容类型、链接模式、MD5、修改时间、标签；
- PDF 批注的高亮文本、评论、颜色、页码标签和排序信息；
- 删除标记、同步水位和同步错误信息；
- 阅读状态与进度，例如是否已读、最近阅读时间、上次页码和总页数。

这些内容只保存在本机，不会上传到维护者控制的服务器，也不会主动发送给 Zotero 以外的第三方。

### 3.4 API Key、用户 ID 与用户名的保存位置

- Zotero API Key 保存在加密偏好文件 zotero_od_secure_secrets 中。Android Keystore 不可用或运行时加解密失败时，应用不会降级为明文磁盘存储，而是改为只用内存保存：此前已保存的 Key 读取不到，需要重新输入；此后保存的 Key 只留在内存里，不写入磁盘，进程退出后丢失。
- Zotero 用户 ID、用户名和只读校验标记保存在常规偏好文件 zotero_od_general_prefs 中。它们不是密钥，但属于账号标识。
- 设置页只显示已保存 Key 的后 4 位掩码；Key 输入框按密码形式显示，提交时清空剪贴板里的同一份 Key，校验失败时提交的内容留在框里以便修改后重试，校验通过后才清空；离开设置页后输入内容不保留。应用不会把 Key 写入日志，也不会在异常消息中回显 Key。
- 应用启动时会把 Zotero API Key 和 OneDrive refresh token 作为额外敏感值交给脱敏器，在写崩溃报告和记录非致命异常时读取。

## 4. OneDrive：Client ID、授权与令牌

### 4.1 你提供的 Azure Client ID

OneDrive 使用你在 Microsoft Entra ID 注册的公共客户端应用。你需要把 Application (client) ID 填入应用。应用不使用 client secret，也不内置公共 Client ID。仅凭这个 Client ID 无法登录你的 Microsoft 账号或读取你的文件。

应用当前只面向个人 Microsoft 账户：授权端点是 login.microsoftonline.com/consumers/oauth2/v2.0，不支持工作或学校账户。

### 4.2 授权方式与权限范围

应用使用 OAuth 2.0 Authorization Code + PKCE（S256）和 CSRF state，通过系统浏览器或 Chrome Custom Tabs 打开 Microsoft 登录页；回调地址是 zoterood://oauth/callback。应用看不到你的 Microsoft 密码、Cookie 或登录页面内容。

请求的 scope 固定为：

- Files.Read：读取 OneDrive 文件；
- User.Read：读取你的显示名称和邮箱，用于在设置页显示当前账号；
- offline_access：获取刷新令牌，在访问令牌过期后换取新令牌，避免每次打开应用都重新登录。

应用不请求 Files.ReadWrite、Files.ReadWrite.All 等写权限。登录或刷新令牌时，应用会检查服务端实际返回的 scope；如果返回的范围超出本应用申请的上述三项（例如包含写权限），应用不保存、也不使用这组访问和刷新令牌，并提示你到 Microsoft 账号的「应用与服务权限」页面撤销对本应用的授权后重新登录。旧版本已经保存在本机、当时被记为“检测到写权限范围”的授权（按旧版规则，即授权含 Files.ReadWrite* 或 Files.Read.All），会在应用启动后、被使用或刷新之前被清除，需要重新登录。旧版本把带其他额外权限（例如 Sites.ReadWrite.All 或 Mail.Read）的授权记为“只读已验证”，经配置备份恢复的登录范围状态是“未核验”；这两类登录升级后启动时不会被清除：访问令牌仍有效时会照常使用，刷新时若服务端仍返回超出三项的范围才会被拒绝并清除会话。

授权码兑换和令牌刷新由应用直接向 login.microsoftonline.com/consumers/oauth2/v2.0/token 发送 POST。这是应用唯一的 POST 网络请求；请求体只包含 client_id、code 或 refresh_token、code_verifier 等 OAuth 字段，不包含你的文件内容。该请求禁用重定向和 Cookie，并关闭网络库在连接失败时的自动重试（retryOnConnectionFailure=false），应用自身也不重发；但所用网络库 OkHttp 4.12.0 在服务器返回 503 且带 Retry-After: 0，或返回 421 且当前连接是与其他站点合并复用的连接时，仍会自动重发一次同一请求，这一路径不受该开关控制。

### 4.3 实际访问的 OneDrive 范围

应用只按你配置的 OneDrive 根路径（默认 Zotero/storage）和附件 Key 访问文件：

- 先请求 me/drive/root:/根路径/附件Key/文件名，读取该文件的元数据；
- 如果该路径不存在，只列出根路径/附件Key 这一个文件夹的子项，按文件名、扩展名和大小选择匹配的 PDF；
- 下载 PDF 二进制内容到本地缓存。

应用不会遍历你的其他 OneDrive 目录，也不会读取与当前附件无关的文件。需要如实说明：Files.Read 是 Microsoft 侧的整个 OneDrive 文件读取权限，授权范围不由本应用限定到单个子目录；应用代码只访问上述路径，不遍历其他目录。Microsoft Graph 返回的预签名下载地址只用于本次下载，不写入本地数据库或日志。

### 4.4 令牌和账号信息的保存位置

- OneDrive 的 access_token、refresh_token、令牌过期时间、PKCE code_verifier、OAuth state（含其创建时间）、登录尝试时间、Microsoft 账号邮箱和显示名保存在加密偏好文件 zotero_od_secure_secrets 中。
- 该文件使用 EncryptedSharedPreferences：AES256_SIV 加密键名、AES256_GCM 加密值；主密钥由 Android Keystore 保护，设备支持时优先申请 StrongBox。
- Azure Application (client) ID、OneDrive 根路径、本地镜像 URI 和 scope 校验状态保存在常规偏好文件 zotero_od_general_prefs 中。Client ID 是公开客户端标识，不是 client secret。
- OAuth 回调 URL、授权码、code_verifier、access_token 和 refresh_token 不会写入日志，也不会保留在异常消息中。
- 如果 Android Keystore 初始化失败，应用会删除该加密偏好文件并重试一次；这可能清除已保存的凭据，需要重新输入。重试仍失败时，应用改为只用内存存储，并删除磁盘上的加密偏好文件和对应的 Keystore 主密钥；此后保存的凭据只留在内存里，进程退出后丢失，不会明文写入磁盘。如果运行时加解密失败，应用同样切换到只用内存存储并删除磁盘上的加密偏好文件和主密钥：此前已保存的凭据读取不到，需要重新输入。删除失败时应用会记录诊断，并在执行“清除全部数据”时重试。设置页“阅读、缓存与安全”卡片此时显示“安全存储不可用”，展开“技术细节”后的“存储诊断”会显示具体状态。

## 5. 本地保存的数据

### 5.1 Room 文库数据库

本地数据库文件是 zotero_od.db，位于应用私有目录，包含 10 张业务表：collections、items、item_collections、item_tags、notes、attachments、annotations、item_fts、bilingual_pairs、sync_state。

其中 item_fts 是 FTS4 全文搜索索引，保存标题、全部作者姓名、出版物、摘要、标签和笔记纯文本，用于本地搜索。写入索引时有长度上限：摘要最多 8000 字符，单个条目的笔记文本合计最多 32000 字符。

bilingual_pairs 保存你手动指定的双语配对：文献键，以及原版和译文两份 PDF 附件的键。它属于本机数据，不随 Zotero 同步，也不会上传；只指定一边时，另一边的键为空。

数据库没有使用 SQLCipher 等应用层加密，依赖 Android 系统提供的存储加密（通常为文件级加密 FBE，具体取决于系统版本和设备）。应用开启了 PRAGMA secure_delete；执行“清除全部数据”时还会截断 WAL 并执行 VACUUM，减少已删除内容残留在数据库文件和 -wal 文件中的机会。

### 5.2 PDF 缓存与 LRU

PDF 缓存在应用私有目录 files/pdf_cache/，按附件 Key 分目录。下载时先写 .part 临时文件，成功后原子替换；下载完成会更新附件的缓存路径、大小、ETag 和 lastOpenedAt，并执行 LRU 清理。

缓存上限可在设置页选择 500MB、1GB、2GB、5GB 或不限，默认 2GB。超过上限时，应用按附件表的 lastOpenedAt 升序删除最久未打开的缓存；刚完成下载或刚通过 SAF 复制的附件在本次清理中会被跳过；数据库中未登记的孤儿缓存文件会先被清理。

如果你配置了本地文件夹，应用会优先从镜像根/附件Key/文件名读取。文件夹由系统文件选择器（SAF）授权时，应用先把文件复制到 files/pdf_cache/ 再交给阅读器；配置的是可直接访问的本地路径时，应用原地读取。两种情况下应用都只读取，不会修改或删除源文件。

从本地镜像打开外部阅读器时，如果文件不在 FileProvider 覆盖范围内，应用会把它复制到 files/pdf_cache/external_preview/；这个副本同样计入缓存统计，并参与 LRU 清理。

例外的临时副本：本地文件夹由系统文件选择器授权时，如果其中的副本与 Zotero 记录的校验值（MD5）不一致，应用不会把它保留为 files/pdf_cache/ 里的缓存副本；复制过程会先写该目录下的 .part 临时文件，校验不一致时立即删除这个 .part。如果你在提示里选择“仍打开”，应用会把这一个文件复制到应用私有缓存目录（cacheDir）下的 unverified_local_copies/，再把这份临时副本交给阅读器。它不是缓存数据：不计入缓存统计，不出现在“已缓存离线”里，不写入附件表的缓存路径和 ETag，也不参与 LRU 清理；它可能被系统清理，下次打开同一附件时会重新校验。选择“改从 OneDrive 重新下载”时，应用从 OneDrive 重新下载并写入缓存，不会读取这份临时副本。

“清空离线缓存”只删除 files/pdf_cache/ 下的文件、cacheDir/unverified_local_copies/ 里的“仍打开”临时副本，并重置附件缓存标记，保留书目、笔记、批注和阅读进度。

### 5.3 本地文件夹授权（SAF）

设置页使用 Android 系统的 OpenDocumentTree 选择器选择文件夹，并调用 takePersistableUriPermission 只申请 FLAG_GRANT_READ_URI_PERMISSION（只读）。应用不会申请写权限。

授权得到的 content:// URI 保存在常规偏好中。每次读取前，应用会检查 persistedUriPermissions 是否仍有读权限；打开、切换附件或用外部阅读器打开时，如果授权失效或文件夹根目录无法访问，应用只使用此前已经复制到 files/pdf_cache/ 的缓存，没有缓存时就提示你重新选择文件夹，不会自动改从 OneDrive 下载。离线预取也不会自动改从 OneDrive 下载，但提示方式不同：开始前，如果应用既没有可用的 OneDrive 登录、本地文件夹又已失效，会直接提示重新选择文件夹，不开始预取；其余情况（同时登录了 OneDrive，或文件夹在预取开始后才失效）下预取会开始，遇到第一个没有缓存的附件就停止，已缓存的附件仍然可用，其余附件计为失败。预取结束时只要还有可用的附件，结果提示里只写出“失败 N 个”，不带重新选择文件夹的操作；一个可用的附件都没有时，才提示失败并提供“重新选择”。例外：同时登录了 OneDrive 时，在附件菜单里主动点“重新读取 / 重新下载”会直接从 OneDrive 下载，这一步不检查本地文件夹授权。若配置的是可直接访问的本地文件路径，应用也只读取，不修改。

点击“取消使用本地文件夹”会释放该 URI 的持久读权限；执行“清除全部数据”会尝试释放本应用持有的所有持久 URI 权限。释放权限不会删除你目录中的原文件。

### 5.4 备份与保留

应用在 AndroidManifest 中设置 allowBackup=false，并通过 data_extraction_rules 将 sharedpref、file、database、root、external 全部排除出云端备份和设备到设备迁移。因此本地文库、凭据和 PDF 缓存不会进入 Android 云备份。

设置页提供“配置备份（重装 / 换机）”。导出时，应用把下列内容写入一个 `.zoterood` 文件，并用你设置的密码（至少 8 位）加密：

- Zotero API Key、Zotero 用户 ID 与用户名、只读校验结果；
- OneDrive 长期刷新令牌（refresh token）、Azure 应用 ID、OneDrive 根路径、Microsoft 账号邮箱与显示名；
- 阅读偏好：缓存上限、自动标签显示、夜间反色、防截屏；
- 可选的本地阅读进度：条目的 Zotero key、是否已读与最后阅读时间（毫秒时间戳），附件的 key、最后读到的页码与总页数，以及侧栏折叠和固定的分组 key。只有你在导出时勾选“包含本地阅读进度”才会写入。这里只有标识符、数字与布尔值，没有标题、笔记或 PDF 内容。

“应用语言”的选择由 Android 系统保存（Android 13 及以上的按应用语言设置），应用不把它写入自己的偏好，也不放进配置备份。

文件保存到哪里由系统文件选择器决定，应用不会自动上传。备份不包含 OneDrive 短期访问令牌、本地文件夹授权、文库、笔记或 PDF；未勾选“包含本地阅读进度”时也不含阅读进度，此时备份携带的信息与旧版本相同，只是格式版本号为 2。第 1 版的旧备份仍可导入。密码不会被保存，忘记后无法恢复。备份里的 Zotero API Key 和 OneDrive 刷新令牌是可以直接使用的登录凭据，请把备份文件和密码分开保管。

导入带阅读进度的备份后，本地文库还没有同步到、暂时无法写入的条目和附件进度，会先存在应用私有目录的 filesDir/imported-reading-progress.json 中。这个文件包含备份所属的 Zotero 用户 ID，以及待补的条目 key、已读标记与最后阅读时间，附件 key、最后读到的页码与总页数；没有标题或正文，也不做应用层加密（与本地数据库相同，依赖应用沙盒）。每次同步成功完成后，应用会再尝试写入并只删掉已经匹配到的键；全部写完、切换 Zotero 账号、执行“清除全部数据”或卸载应用时，这个文件会被删除。它不会上传。

本地数据默认一直保留，直到你清空离线缓存、清除全部数据、卸载应用，确认切换到另一个 Zotero 账号，或发生下面这些自动清理。应用不会仅因时间久远删除已同步数据或完整的缓存副本。PDF 缓存会在这些情况下被自动删除：超过上限时按 LRU 删除最久未打开的文件（数据库里没有登记的孤儿缓存文件先删）；同步时如果附件在 Zotero 中被移入回收站或删除，或者同步回来的新记录带有一个不同的文件名，或者新旧记录都有 MD5 且两者不同，应用会删除本地对应的 PDF 缓存；打开或离线预取附件时，如果应用没有从本地文件夹拿到可读的文件、要用 files/pdf_cache/ 里的缓存副本，而该副本与附件记录对不上（文件名不符，或 Zotero 记录了 MD5 而文件内容不符），该副本会被删除，应用随后继续获取这份 PDF（已登录 OneDrive 时尝试从 OneDrive 下载；只配置了本地文件夹时仍只从本地文件夹读取，读不到就提示失败，不会改从 OneDrive 下载；本地文件夹本身已失效时直接提示失败，也不会从 OneDrive 下载）；从 OneDrive 下载成功后，该附件目录下其他旧的非 .part 副本会被删除；下载或复制中途进程被结束时留下的 .part 临时文件，会在下次启动或查看缓存占用时清理（只清理 files/pdf_cache/ 里已经存放一段时间、所属附件也没有操作在进行中的文件）；从本地镜像用外部阅读器打开 PDF、且该文件不在 FileProvider 覆盖的 files/pdf_cache/ 范围内时，应用会把它复制到 external_preview/，并删除该目录里之前暂存的其他预览副本，旧版本留下的隐藏预览目录也会在清理缓存时整个删除。取消本地文件夹授权只会停止读取该外部目录，不会删除已经复制到 pdf_cache 的缓存。

切换到另一个 Zotero 账号会清除本地数据，并且需要你先确认：验证新 Key 或导入配置备份时，如果它属于另一个 Zotero 账号，应用会先弹窗说明，只有你确认后才清除上一个账号在本机的文库数据（含已读标记、阅读位置）和已下载 PDF，取消则不做任何更改。上一个账号的已读标记与阅读位置不会带入新账号。备份里的阅读进度只跟着做出这份备份的 Zotero 账号走：换到另一个账号后，要用做出备份的那个账号导入；导入时分组的折叠与固定状态立即恢复，本机已有的条目和附件立即补上，文库还没有的行先暂存在应用私有目录，等一次同步成功结束后补回。没有这样的备份时，已读标记与阅读位置清除后无法恢复。

## 6. 权限、前台服务、网络、第三方 SDK 与笔记渲染

### 6.1 Android 权限

应用声明 4 个 Android 平台权限，各自的用途是：

- INTERNET：连接 Zotero API、Microsoft 登录端点和 Microsoft Graph，下载 PDF，以及在你手动检查更新时读取 GitHub 的发布信息。
- FOREGROUND_SERVICE 与 FOREGROUND_SERVICE_DATA_SYNC：运行 6.2 节所述的 dataSync 类型前台服务。
- POST_NOTIFICATIONS：在通知栏显示同步进度通知。

应用不声明存储、通讯录、位置、相机、麦克风、网络状态（ACCESS_NETWORK_STATE）等权限。本地文件夹通过系统 SAF 选择器授权，不需要广泛存储权限。应用不会在运行时弹出任何权限申请。

合并进安装包的还有一个由依赖库 androidx.core 带入的应用自定义权限 io.github.lionelsy.zoteroreader.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION（signature 级）。它不是 Android 平台权限；应用自己的代码没有注册广播接收器，也不使用它。

应用不读取 IMEI、Android ID、MAC 地址或广告 ID 等唯一设备标识符；崩溃诊断中的设备信息只有 Android 版本与 SDK 版本、厂商、型号和主要 ABI，不含唯一设备标识符。

### 6.2 同步前台服务与通知

应用声明了一个 dataSync 类型（数据同步）的前台服务。它只在你主动开始同步时启动：点击顶栏的同步按钮、在设置页选择增量或全量同步、点击同步失败后的“重试”都会触发。应用没有后台定时同步、开机自启或由系统调度发起的同步，也没有常驻服务。

同步开始后服务立即进入前台；同步任务不依赖界面，按设计你切换到其他应用或回到桌面后它仍会继续，但这一点没有在真机上验证。服务本身不访问网络和数据库，只负责保持进程存活、显示进度通知，以及在系统判定前台服务运行超时的时候取消本次同步并停止自己（见下文）。

服务在同步结束、同步被取消（例如你执行“清除全部数据”）或超时后停止，进程被系统结束后不会自动重建。在 Android 15 及以上，系统限制 dataSync 前台服务的累计运行时长（官方文档写的是 24 小时内累计 6 小时）；到达上限时应用会取消本次同步并停止服务，下次同步从已保存的进度继续。

同步期间的通知只有“正在同步 Zotero 文库”和“正在准备同步…”“已处理 x / y 条”这样的进度文字，不含条目标题、笔记或账号信息；通知属于低重要度的“文库同步”渠道，点击后打开应用。应用没有其他通知。

应用不会申请通知权限。按 Android 官方文档，在 Android 13 及以上的设备上，应用没有通知权限时前台服务照常运行，但通知不出现在通知栏。因此在 Android 13 及以上，除非你在系统设置中为本应用开启通知，否则同步时预计看不到进度通知。这一点依据文档推断，没有在真机上验证。

### 6.3 网络安全

应用强制 HTTPS，禁止明文 HTTP，只信任系统根证书。Zotero 请求锁定 api.zotero.org 并禁用重定向；Graph 请求在跨源跳转时移除 Authorization 头并拒绝 HTTPS 降级，并且只放行 GET：应用的拦截器与网络拦截器都会在联网前拒绝其他方法（4.2 节的令牌请求走另一个客户端）；OAuth 令牌请求禁用重定向和 Cookie，并关闭连接失败时的自动重试（网络库仍会自动重发同一请求的少数情况见 4.2 节）。GitHub 发布接口的请求走单独的客户端：只放行 GET，锁定 api.github.com 并禁用重定向，不携带 Authorization 和 Cookie，也不自动重试。

### 6.4 广告、统计与第三方 SDK

当前版本不包含广告、统计、归因或第三方崩溃上报 SDK，也没有接入 Firebase、AdMob、Sentry、Crashlytics 等服务。应用不会为了广告、营销或用户画像共享数据。

### 6.5 笔记 WebView

Zotero 笔记的 HTML 在本地 WebView 中渲染。应用禁用 JavaScript、文件访问、Content URI 访问、DOM Storage、数据库、地理位置、表单保存、多窗口和混合内容；设置 blockNetworkLoads 和 blockNetworkImage 为 true；注入 default-src 'none' 的 CSP，并设置 no-referrer。

除应用自己生成的主框架和安全的内联非 SVG data:image 图片外，远程或本地子资源都会被拦截。Zotero 笔记中如果包含远程图片、追踪像素或外部样式，应用不会加载。笔记中的外部链接只在用户主动点击时打开：网页链接交给系统浏览器，邮件链接（mailto:）交给系统邮件应用，由你选择的应用处理。

### 6.6 检查更新

应用不会自动检查更新：没有后台任务、定时任务，也不在启动时检查。只有你在设置页「版本与更新」卡片里点「检查更新」时，应用才会读取一次 GitHub 上本项目最新的正式发布，与你安装的版本比较。结果只显示在这张卡片上，不保存，应用进程结束后不再保留。

这次请求发送到 api.github.com，内容是读取公开发布信息的一个 GET，不带任何令牌或账号信息。GitHub 会看到你的 IP 地址、请求时间和 User-Agent 里的应用版本号，并按自己的政策处理这些数据。预发布和草稿不会被当作更新；发布页上的安装包不经过本应用，下载由浏览器完成，安装由系统安装器完成。

## 7. 外部 PDF 阅读器与外部链接

应用通过非导出 FileProvider（authority 为 io.github.lionelsy.zoteroreader.fileprovider，路径仅限 files/pdf_cache/）把本地 PDF 提供给外部阅读器。URI 只附带 FLAG_GRANT_READ_URI_PERMISSION，不授予写权限。

外部阅读器是你主动选择的应用。它可能复制、缓存、上传或以其他方式处理这份 PDF，相关行为受该应用自己的隐私政策约束，本应用无法控制。

打开外部链接时（包括设置页的「打开发布页」），应用接受 http://、https://、doi:、裸 DOI/域名和格式有效的 mailto: 邮件链接；doi:、裸 DOI 和裸域名会被规范化为 http/https 链接。mailto: 链接的收件人部分必须至少是一个形如 本地部分@域名 的地址，整条链接不能含空白或控制字符，长度也有上限。file://、content://、javascript:、intent: 等其它 scheme 一律拒绝。网页链接由系统浏览器打开，邮件由你选择的邮件应用处理，它们的数据处理适用各自的政策。

## 8. 崩溃诊断与脱敏

应用在启动早期安装本地崩溃记录器。发生未捕获异常时，它会尝试把脱敏后的报告写入应用私有目录 filesDir/last_crash.txt，单个报告最多 16KB，单行最多 300 字符。可恢复的非致命异常只记录在内存中（最多 5 条），不会覆盖崩溃文件。

报告可能包含：UTC 时间戳、应用版本号、线程名、Android 版本与 SDK 版本、设备厂商/型号与主要 ABI、堆内存占用、最近最多 20 条功能阶段记录（写入前同样脱敏），以及脱敏后的异常类型、消息和调用栈。

写入磁盘前，应用会脱敏：Zotero API Key、Authorization/Cookie/Zotero-API-Key 等请求头、Bearer/Basic 令牌、JWT、OAuth/SAS 查询参数（如 code、state、code_verifier、access_token、refresh_token、sig）、JSON/键值对中的敏感字段、邮箱地址、data: URI 形式的 Base64 内嵌内容，以及 /data/user/...、/data/data/...、/storage/emulated/...、/sdcard/... 等本地绝对路径。应用还会把 Zotero API Key 和 OneDrive refresh token 作为额外敏感值交给脱敏器。

脱敏基于模式匹配，不能保证识别所有个人信息。异常消息或调用栈中可能残留 PDF 文件名、条目标题片段等非密钥文本；复制或发送诊断信息前请自行检查。

崩溃报告只保存在本机，不会自动上传，也没有云端崩溃上报 SDK。你可以在设置页顶部的“最近崩溃诊断信息”卡片中查看详情、复制诊断信息或点击“清除”删除文件；没有崩溃记录时卡片会隐藏。

注意：“清除全部数据”不删除 last_crash.txt。要删除崩溃记录，请使用上述崩溃卡片中的“清除”，或在 Android 系统设置中清除应用存储。

## 9. 数据共享与第三方

应用不会出售、出租或交易你的个人数据，也不会为了广告、营销或用户画像共享数据。

仅在以下情况发生数据传输：

- 你配置并同步 Zotero 时，应用向 api.zotero.org 发送只读请求，并携带你的 API Key；
- 你登录并使用 OneDrive 时，应用向 Microsoft 登录端点和 Microsoft Graph 发送 OAuth/Graph 请求，并携带访问令牌；PDF 从 Microsoft Graph 或它返回的预签名地址下载；
- 你主动导出配置备份时，包含 Zotero API Key 与 OneDrive 刷新令牌的加密文件写入你在系统文件选择器中选定的位置；
- 你主动选择外部 PDF 阅读器、浏览器或邮件应用时，应用通过系统组件把只读 URI 或链接交给该应用；
- 你主动复制崩溃诊断信息并发送给他人时。

除此之外，应用没有自有服务器，不向维护者或其他第三方上传数据。Zotero 和 Microsoft 对其各自服务中的数据处理适用其隐私政策。

## 10. 清除数据、保留与导出

### 10.1 清空离线缓存

设置页的“清空离线缓存”只删除 files/pdf_cache/ 下的 PDF 和外部预览副本、cacheDir/unverified_local_copies/ 里的“仍打开”临时副本，并重置附件缓存标记；不会删除书目、笔记、批注、阅读进度、凭据或本地文件夹授权。

### 10.2 清除全部数据

设置页的“清除全部数据”会先取消正在进行的同步和预取、关闭阅读器，然后：

- 尝试释放本应用持有的所有 SAF 持久 URI 权限；
- 删除 files/pdf_cache/ 中的全部文件、cacheDir/unverified_local_copies/ 里的“仍打开”临时副本，并重置附件缓存标记；
- 删除导入阅读进度的暂存文件 filesDir/imported-reading-progress.json（如存在）；
- 删除 Room 数据库所有表中的数据（包括 FTS 索引和同步状态），并执行 WAL 截断与 VACUUM。数据库文件和表结构保留；
- 退出 OneDrive 本地会话；
- 清空加密存储中的 Zotero API Key、OneDrive access_token/refresh_token、PKCE 状态和 Microsoft 账号邮箱/显示名；
- 删除 Zotero 用户 ID、用户名、只读校验标记、解析失败计数、Azure Client ID、OneDrive 根路径、本地镜像 URI 和 scope 状态。

登录信息在文库之后清除：只要本地文库还在，保存另一个 Zotero 账号的 Key 就仍会被当作账号切换来确认和清库。清除在后台进行，不会因为离开设置页而中断。开始前，应用会在私有目录里记一个“清除未完成”标记：应用进程在清除完成前被结束时，下次启动会接着完成并提示。清除一旦跑到终点（包括有步骤失败或中止），这个标记就会删除，页面会提示没有完成的步骤，应用不会在下次启动自动重试；如果文库没能清空，登录信息会保留。如果这个标记在清除完成后没能删除，应用会提示下次启动会再清除一次。

清除后，你需要重新输入 Zotero API Key 和 Azure Client ID、重新授权 OneDrive 或本地文件夹，并重新同步。清除会一并删除本机的已读标记与阅读位置；分组的折叠与固定状态会保留（见 10.3）。清除前导出过、勾选了“包含本地阅读进度”的备份，可以用同一个 Zotero 账号导入：分组状态立即与备份合并，本机文库已经清空，已读标记与页码会在一次同步成功结束后补回。

### 10.3 “清除全部数据”不会删除的内容

- filesDir/last_crash.txt（崩溃诊断，需用崩溃卡片的“清除”单独删除）；
- 缓存上限、自动标签显示、夜间反色、防截屏等界面偏好（列表的排序选择不在其列，会恢复为默认）；
- 分组的展开/固定状态（其中保存的是 Zotero 分组 key）；
- 你本地镜像目录中的原文件；
- 外部阅读器或浏览器已经复制走的内容。

### 10.4 卸载应用

卸载时 Android 会删除应用私有目录，包括 Room 数据库、加密偏好、PDF 缓存、崩溃诊断文件和导入阅读进度的暂存文件。你通过 SAF 或本地路径引用的外部文件不会被删除。卸载会一并删除本机的阅读进度；只有卸载前导出过、勾选了“包含本地阅读进度”的备份，再用做出这份备份的同一个 Zotero 账号导入才能恢复：分组的折叠与固定状态立即恢复，已读标记与页码在文库同步成功结束后补回。

### 10.5 访问、导出与删除请求

本应用没有自有服务器，也不保存你的服务器端账户。你的 Zotero 文库和 OneDrive 文件仍由 Zotero 和 Microsoft 保存，访问、导出或删除这些数据需要在对应服务中操作。应用本地保存的数据可以通过“清除全部数据”删除；设置页的“配置备份（重装 / 换机）”导出加密的凭据与阅读偏好，勾选“包含本地阅读进度”时还会导出本机阅读进度的标识符、数字与布尔值（见 5.4 节），但任何情况下都不包含文库、笔记或 PDF。

### 10.6 其他删除入口

- 在条目详情里对单个附件点击“清除离线缓存”，只删除这个 PDF 的缓存文件并重置它的缓存标记。
- 设置页的“退出登录”只删除本机保存的 OneDrive 令牌（access_token、refresh_token、令牌过期时间）、Microsoft 账号邮箱与显示名、scope 校验状态，以及未完成登录留下的 PKCE code_verifier、OAuth state（含其创建时间）和登录尝试时间；保留 Azure 应用 ID、OneDrive 路径、Zotero Key、文库和 PDF 缓存。
- 崩溃卡片里的“清除”只删除崩溃诊断文件。

## 11. 撤销授权

### 11.1 撤销 Zotero 授权

应用没有调用 Zotero 的 Key 吊销接口。要撤销授权，请登录 zotero.org/settings/keys 删除对应的 API Key。删除后应用无法继续同步；本地已经同步的文库数据不会自动删除，需要另行执行“清除全部数据”。只在本机更换 Key 或执行“清除全部数据”，不会影响那个 Key 在 Zotero 网站上的有效性。

### 11.2 撤销 OneDrive 授权

应用内的“退出登录”只删除本机保存的 OneDrive 令牌（含令牌过期时间）、Microsoft 账号邮箱与显示名、scope 校验状态，以及未完成登录留下的 PKCE code_verifier、OAuth state（含其创建时间）和登录尝试时间，不会调用 Microsoft 的撤销端点。要撤销对应用的授权，请登录 Microsoft 账户的隐私/应用与服务权限页面移除本应用；也可以在 Azure Portal 删除对应的应用注册。页面名称和路径可能随 Microsoft 改版变化。

在 Android 系统设置中清除本应用的数据（一般是“应用信息”→“存储”→“清除数据”）会删除本机保存的 OneDrive 登录令牌、文件夹授权和全部本地数据，但不会通知 Microsoft，Microsoft 侧的授权仍然有效。已经导出的配置备份里含有刷新令牌，要让它失效也需要在 Microsoft 侧撤销授权。

撤销或退出后应用无法再获取新令牌；本地已缓存的 PDF 和已同步的文库数据不会自动删除（在系统设置中清除数据的情况除外）。

### 11.3 撤销本地文件夹授权

在设置页点击“取消使用本地文件夹”会释放当前文件夹的持久读权限；执行“清除全部数据”会尝试释放本应用持有的所有持久 URI 权限。也可以在 Android 系统设置中清除本应用的数据：清除后应用不再保存这个文件夹的地址，也就不会再读取它。这些操作都不会删除你目录中的文件。

## 12. 安全措施与边界

安全措施：

- 敏感凭据存放在 Android Keystore 保护的 EncryptedSharedPreferences 中，使用 AES256_SIV 加密键名、AES256_GCM 加密值；主密钥优先申请 StrongBox，不支持时使用系统默认的 Keystore 主密钥。设置页会显示实际状态。
- 如果 Keystore 不可用或运行时加解密失败，应用切换到纯内存存储并删除磁盘上的加密容器，不降级为明文磁盘存储；此前保存的凭据因此需要重新输入（见 4.4 节）。
- 设置页只显示 API Key 的后 4 位掩码；提交 Key 或 OAuth 回调后，如果系统剪贴板的当前内容与所提交的值完全相同，应用会尝试清空剪贴板。
- 应用禁止明文 HTTP，只信任系统根证书；Zotero 请求锁定主机并禁用重定向；Graph 请求只放行 GET，跨源时移除 Bearer 头并拒绝 HTTPS 降级；GitHub 发布接口的请求只放行 GET、锁定主机、禁用重定向且不携带凭据；OAuth 令牌请求禁用重定向和 Cookie，并关闭连接失败时的自动重试（例外见 4.2 节）。
- allowBackup=false，且 data_extraction_rules 排除了所有应用私有数据，本地数据不会进入 Android 云备份或换机迁移。
- 设置页提供“防截屏”开关，默认关闭；开启后使用 FLAG_SECURE 阻止截屏、录屏，并在最近任务中隐藏画面。
- 本地缓存路径和文件名会做目录穿越校验，外部阅读器只获得只读 URI。

需要如实说明的边界：

- Room 数据库和 PDF 缓存没有应用层加密，依赖 Android 系统提供的存储加密（通常为文件级加密 FBE，具体取决于系统版本和设备）；设备已 Root 或解锁 Bootloader 时，具备 root 权限的程序可能读取应用私有目录。
- “防截屏”默认关闭，未开启时系统截屏、录屏和最近任务预览可能包含文献、笔记或账号画面。
- 外部阅读器、浏览器、Zotero 和 Microsoft 服务的安全性由各自负责；本应用无法保证这些第三方的行为。
- 配置备份文件的安全性取决于你设置的密码；密码和备份文件一起泄露，等于其中的 Zotero API Key、OneDrive 刷新令牌，以及勾选时附带的阅读进度标识符（条目、附件与分组 key）一起泄露。
- 任何安全措施都不能保证绝对安全。

## 13. 政策更新与联系

本文本版本为 1.0.2，更新日期与生效日期均为 2026-12-07。应用更新时，如果数据处理方式发生重大变化，会更新版本号和日期。本文本以纯文本文件 app/src/main/assets/privacy_policy.txt 随应用打包；当前没有公网网址，设置页“隐私政策”卡片中的“查看完整隐私说明”读取的就是该打包文件，不需要联网。发布前需同步源文本与该副本。

联系渠道：如果你对本隐私政策有疑问，或想了解、更正、删除与你有关的数据，请通过本项目的 GitHub 仓库 Issues 联系维护者。

请勿在公开渠道粘贴 Zotero API Key、OneDrive 令牌、笔记全文、PDF 文件或包含个人信息的崩溃日志。

## 14. 第三方名称

Zotero 与 OneDrive/Microsoft 是其各自权利人的名称或商标。本应用是独立的第三方客户端，与 Zotero 项目及 Microsoft 无隶属、赞助或背书关系。
