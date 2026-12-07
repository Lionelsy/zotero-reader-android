# OneDrive OAuth Client ID 与 Entra 注册对接（P05）

> **文档状态**：P05 公共注册对接输出。说明本轮为何继续使用用户自填 Azure Client ID、公共 Client ID 为何延期、用户如何自行注册 Entra 应用、Client ID 变化时旧会话如何失效，以及正式发布前维护者必须完成的 Entra 事项。
> **生成日期**：2026-12-03
> **本轮依据**：只读 `app/src/main/java/io/github/lionelsy/zoteroreader/domain/Contracts.kt`、`data/onedrive/OneDriveAuthManager.kt`、`data/prefs/AppPreferences.kt`、`ui/settings/SettingsScreen.kt`、`ui/MainViewModel.kt`、`ui/MainScreen.kt`、`AndroidManifest.xml`、`README.md`、`PRIVACY.md`、`SECURITY.md`、`docs/decisions.md`、`docs/releasing.md`，以及 `OAuthSessionLifecycleTest.kt`、`OneDrivePastedCallbackTest.kt`。另只读抓取 Microsoft Learn 的 authorization code flow 与 public/confidential client 两篇文档（2026-12-03）。
> **本轮约束**：未登录 Azure Portal、未注册 Entra 应用、未创建公共 Client ID、未修改任何代码或默认值、未运行 Docker/Gradle、未接触真机/模拟器。文中的 Azure 门户步骤按 README 现有流程与 Microsoft 文档整理，**不是本轮实测结果**；门户菜单名可能随 Microsoft 改版变化。
> **规范用语**：**必须 / 不得** 是发布或对接的验收条款；**建议** 是方向性说明；**现状** 只描述本轮读到的代码，不表示测试已通过或真机已验证。
> **2026-12-05 更新（核对员）**：本文生成后源码已有改动——2026-12-05 起，令牌响应里出现申请三项以外的任何 scope 都按超范围处理（不保存、不使用，见 §2.3 与 §5.7），OneDrive 客户端只放行 `GET`。正文里的源码行号写于 2026-12-03，其中 `OneDriveAuthManager.kt`、`OAuthSessionLifecycleTest.kt` 等此后有改动；2026-12-05 复核时已按当前源码重新核对了正文里 `OneDriveAuthManager.kt`、`SettingsScreen.kt`、`MainViewModel.kt`、`MainScreen.kt`、`Contracts.kt`、`OAuthSessionLifecycleTest.kt` 与 `OneDrivePastedCallbackTest.kt` 的行号；源码再变动时仍以符号名为准。指向 `docs/releasing.md`、`docs/decisions.md`、`README.md`、`PRIVACY.md` 的引用已改为章节号或条目 ID。

---

## 0. 结论速览

1. **本轮继续使用用户自填 Client ID。** 代码中没有内置 Client ID、没有默认值、没有硬编码 GUID；Client ID 由用户在设置页填写（登录前必填；只点「保存路径」时可以留空），保存在常规偏好中，令牌等敏感材料保存在加密偏好中。
2. **公共 Client ID 延期，不在本轮注册。** 依据是 `docs/decisions.md` 的 D-05 与 `docs/releasing.md` §1.2；未决项是 `docs/decisions.md` 的 H-07。
3. **用户按本文 §4 自行注册个人 Entra 应用**，平台选「移动和桌面应用程序」，重定向 URI 精确填写 `zoterood://oauth/callback`，只复制 `Application (client) ID`，**不得**创建客户端密码。
4. **Client ID 变化会使旧会话失效**：旧 access/refresh token、账号资料、scope 状态、待回调 PKCE 会话被清除；在途交换/刷新响应被丢弃；旧回调不会到达 `/token`。只改大小写或前后空格不失效。
5. **正式发布前维护者必须对 H-07 作出决定**（公共 ID 还是长期自填）；若启用公共 ID，还必须完成所有者、命名/商标、隐私政策 URL、发布者验证、滥用监控与撤销预案等事项（§6）。在这些事项完成前，应用**不得**宣称「开箱即用」或「无需注册 Azure 应用」。

---

## 1. 为什么本轮继续使用用户自填 Client ID

### 1.1 代码现状：没有内置 ID，也没有默认值

| 事实 | 代码依据 |
|---|---|
| Client ID 是可为空的普通偏好，默认没有值 | `AppPreferences.kt:731`（`var oneDriveClientId: String?`）；快照字段在 `AppPreferences.kt:47` |
| 保存配置时 `trim()`，空串写成 `null` | `MainViewModel.kt:2777-2789` |
| 鉴权管理器读取时再次 `trim()`，空串视为未配置 | `OneDriveAuthManager.kt:896-897` |
| 构造授权 URL 时只要求非空，没有格式/GUID 校验 | `OneDriveAuthManager.kt:297-301` |
| 主源码中没有硬编码的 GUID Client ID | 本轮 `grep -rnE "[0-9a-fA-F]{8}-..." app/src/main/java` 无输出（退出码 1） |
| 设置页输入框是本地状态，初值取自偏好；点「保存路径」或「登录 OneDrive」时先做 GUID 格式校验，通过才写偏好 | `SettingsScreen.kt:461-466`、`:608-671`（`AZURE_CLIENT_ID_PATTERN` 在 `:352-353`） |

因此「公共 Client ID」不是改一个默认值就能完成的小事：当前代码**只读偏好**，没有「内置默认 + 用户覆盖」的分支。要引入公共 ID，必须新增一个明确的优先级规则（内置值 vs 用户自填值）并保持 §5 的失效语义，这属于代码行为变更，超出本轮「只写文档、不改默认值」的范围。

### 1.2 公共 Client ID 是一项 Entra 资产，不是一行常量

内置一个公共 Client ID，意味着把「每个用户在自己的 Azure 目录里注册应用」换成「维护者在自己的 Entra 目录里持有一个应用，所有用户共用」。这带来的不是代码复杂度，而是责任转移：

- **所有权与连续性**：应用注册属于某个 Entra 目录/账号，不能像文件一样在租户之间搬家。维护者账号丢失、离职、目录被删，都会让所有用户的刷新令牌失效。
- **同意关系**：用户授权的是「维护者的应用」，不是「用户自己的应用」。用户撤销授权要去 Microsoft 账号的应用与服务权限页操作，或由维护者删除应用注册；用户不再能通过删除自己的应用注册来单方面切断。
- **命名与商标**：应用显示名会出现在 Microsoft 同意页。应用名/商标尚未定稿（`docs/decisions.md` 的 H-02），现在注册会把一个可能改名的名字固化到同意页。
- **合规文本**：面向公众的应用需要可访问的隐私声明/支持信息（H-03）。`PRIVACY.md` 目前是仓库内文本（文档版本 1.0.2，随 APK 打包），**没有部署公网 URL**（`docs/releasing.md` §1.2）。
- **发布者验证**：面向公众的应用可能让用户看到「未验证发布者」提示；发布者验证需要合作伙伴中心/MPN 等维护者主体信息，本轮不具备。
- **滥用与配额**：公共 Client ID 会出现在每个 APK 里，任何人都能提取并复用；没有 client secret 可轮换，出问题只能删除/重建应用并让所有用户重新授权。自填模式下，每个用户的应用注册彼此隔离，滥用面小得多。
- **审核可测试性**：商店审核需要审核员能完成登录。自填模式要求审核员自己注册 Azure 应用，这会显著增加审核失败风险；公共 ID 能缓解这一点，但本轮不提交任何商店（`docs/releasing.md` §1.2），所以这个收益本轮无法兑现。

### 1.3 自填模式的代价（如实说明）

- 用户需要一个个人 Microsoft 账号和一个 Azure 账户，按 README「C. OneDrive 里的 PDF（可选）」注册应用，约 5–10 分钟；对非技术用户是真实门槛。
- 填错 Client ID 时，本地只做「非空」检查，错误要到 Microsoft 授权/兑换阶段才暴露，表现为 `invalid_client` 或重定向 URI 不匹配。
- 应用不能宣传「下载即用」；README 必须保留 Azure 注册章节（当前在 README「C. OneDrive 里的 PDF（可选）」第 1 步），PRIVACY 也明确写了「不内置公共 Client ID」（`PRIVACY.md` §4.1）。
- 每个用户各自持有应用注册，维护者无法集中查看/撤销所有用户的授权；反过来说，也没有集中泄露的风险。

### 1.4 与既有决定的一致性

- `docs/decisions.md` 的 D-05：「OneDrive 继续使用用户自填 Azure Client ID；不提供开箱即用的公共 ID；公共 Client ID/Entra 注册延期」。
- `docs/decisions.md` 的 §2.10：维护者公共 OneDrive Client ID / Entra 注册「延期；本轮保留用户自填 Client ID」。
- `docs/releasing.md` §1.2：本轮临时默认「继续使用用户自填 Azure Client ID；公共 Client ID 延期」。
- `PRIVACY.md` §4.1：应用「不内置公共 Client ID」。
- README「C. OneDrive 里的 PDF（可选）」：已经存在完整的个人应用注册步骤，与本文 §4 一致。

本文不改变上述决定；只把「为什么」和「怎么做」写清楚。

---

## 2. 代码如何消费 Client ID（核对基线）

### 2.1 固定值

| 项 | 值 | 代码依据 |
|---|---|---|
| 授权/令牌端点 | `https://login.microsoftonline.com/consumers/oauth2/v2.0` | `Contracts.kt:118` |
| authorize | `<AUTHORITY_BASE>/authorize` | `OneDriveAuthManager.kt:91` |
| token | `<AUTHORITY_BASE>/token` | `OneDriveAuthManager.kt:87` |
| scope | `Files.Read User.Read offline_access`（单空格、固定顺序） | `Contracts.kt:123` |
| 重定向 URI | `zoterood://oauth/callback` | `Contracts.kt:113-117` |
| Android 注册 | `OAuthRedirectActivity`，`VIEW` + `BROWSABLE`，scheme `zoterood`、host `oauth`、path `/callback` | `AndroidManifest.xml:53-71` |
| 客户端类型 | 公共客户端，不使用 client secret / 证书 | README「C. OneDrive 里的 PDF（可选）」第 1 步、`PRIVACY.md` §4.1；兑换请求体只有 `client_id`/`grant_type`/`code`/`redirect_uri`/`code_verifier`/`scope`（`OneDriveAuthManager.kt:1037-1043`） |

Microsoft 的 authorization code flow 文档也明确：公共客户端（含原生应用）在兑换授权码时**不得**使用 secret 或证书；`redirect_uri` 必须与门户中注册的值精确匹配（[Microsoft Learn: authorization code flow](https://learn.microsoft.com/entra/identity-platform/v2-oauth2-auth-code-flow)，2026-12-03 抓取）。

### 2.2 输入、保存与登录

| 环节 | 行为 | 代码依据 |
|---|---|---|
| 设置页输入 | 标签「Azure 应用 ID（Client ID）」；无自动纠错、无自动大写、ASCII 键盘、单行；空值或不符合 GUID 格式时显示可修正的提示，不保存、不登录 | `SettingsScreen.kt:1364-1418`、`:609-617` |
| 回调地址提示 | 显示并可一键复制 `zoterood://oauth/callback` | `SettingsScreen.kt:1431-1456` |
| 登录按钮 | 先 `onSaveOneDriveConfig(...)`，再 `onSignInOneDrive(clientId)` | `SettingsScreen.kt:653-671`（`submitOneDriveSignIn`）；按钮在 `:1494-1516` |
| 只保存 | 「保存路径」只写偏好，不发起登录 | `SettingsScreen.kt:624-652`（`saveOneDriveConfig(false)`）；按钮在 `:1518-1530` |
| 保存配置 | `oneDriveClientId = clientId.trim().ifEmpty { null }`，同时写 base path 与本地镜像路径 | `MainViewModel.kt:2777-2789` |
| 发起登录 | 空值拒绝；写偏好；已登录则 `buildReauthorizeIntent`（`prompt=select_account`），否则 `buildAuthorizeIntent` | `MainViewModel.kt:3010-3031` |
| 打开浏览器 | `OAuthBrowserLauncher.launch(...)`，失败提示「没有可用的浏览器」 | `MainScreen.kt:1415-1430`（`OAuthBrowserLauncher.launch` 在 `:1423`，提示在 `:1427`）；调用点 `:737`、`:1122-1123`、`:1146` |

**现状（需要知道）**：输入框里改字不会立即写偏好；只有点「保存路径」或「登录 OneDrive」才会写。点「保存路径」只保存，不主动调用鉴权管理器清理旧会话；旧会话的失效是**惰性**的（见 §5.2）。

### 2.3 授权、兑换与刷新

- 授权 URL 带 `client_id`、`response_type=code`、`redirect_uri`、`response_mode=query`、`scope`、`state`、`code_challenge`、`code_challenge_method=S256`；可选 `prompt=select_account`（`OneDriveAuthManager.kt:297` 的 `buildAuthorizeUrl`）。
- 授权码兑换带 `client_id`、`grant_type=authorization_code`、`code`、`redirect_uri`、`code_verifier`、`scope`，**没有** `client_secret`（`OneDriveAuthManager.kt:1037-1046`）。
- 刷新带 `client_id`、`grant_type=refresh_token`、`refresh_token`、`scope`，没有 `client_secret`（`OneDriveAuthManager.kt:1053-1060`）。
- 每次拿到令牌后校验服务端回传的 `scope`（`executeTokenRequest` 调 `evaluateGrantedScopeStatus`，白名单只有申请的三项，`OneDriveAuthManager.kt:1066-1081`、`:1355-1367`）。出现三项以外的任何 scope（例如 `Files.ReadWrite*`、`Files.Read.All`，白名单外的只读或身份类 scope 也算）时：**登录失败并提示撤销授权后重新登录，这组令牌不保存也不使用**；刷新时按需要重新登录处理并清除本机会话。2026-12-05 之前的行为是照常保存、只在设置页显示告警。详见 §5.7。

### 2.4 代码没有做的事（避免误解）

- **鉴权管理器不做 GUID 格式校验**（设置页做）：任意非空字符串都能生成授权 URL，格式错误到 Microsoft 侧才失败（`OneDriveAuthManager.kt:297-301`）；设置页在保存与登录前先校验 8-4-4-4-12 的 GUID 格式，不符合时显示提示，既不保存也不发起登录（`SettingsScreen.kt:609-617`、`:631-634`、`:658-661`）。
- **没有内置回退 Client ID**：`effectiveClientIdLocked()` 只返回偏好值或 `null`（`OneDriveAuthManager.kt:896-897`）。
- **没有 client secret / 证书**：代码不读取、不保存、不发送 secret。
- **没有使用 MSAL**：授权 URL、PKCE、state、兑换、刷新、scope 校验都由应用自己实现（`OneDriveAuthManager.kt:84-158`）。

---

## 3. 公共 Client ID 延期

### 3.1 延期的准确含义

「延期」不是「永不做」，而是**本轮不做、且不作为首发前提**。具体到本轮：

- 不登录 Azure Portal，不创建任何 Entra 应用注册；
- 不生成、不写入任何公共 Client ID；
- 不修改 `AppPreferences` 默认值、不修改 `OneDriveAuthManager` 的回退逻辑、不在 `BuildConfig`/资源/`strings.xml` 中放 ID；
- 不把 README/PRIVACY 改成「无需注册 Azure」；
- 不宣称应用已具备「开箱即用」的 OneDrive 登录。

本轮交付的是：自填路径的可执行说明（§4）、会话失效规则（§5）、以及维护者发布前要做的 Entra 清单（§6）。

### 3.2 解除延期的前置条件

以下任一项未定，公共 Client ID 就不应落地：

| 前置 | 为什么必须先定 | 依据 |
|---|---|---|
| H-07：是否申请公共 ID、所有者、回调 URI、租户范围，还是长期只支持自填 | 决定要不要创建 Entra 资产、谁来长期持有 | `docs/decisions.md` 的 H-07 |
| H-02：应用名/桌面名/Azure 示例名是否使用 Zotero/Microsoft 商标 | 应用名会显示在同意页；改名会改变同意体验 | `docs/decisions.md` 的 H-02 |
| H-03：隐私政策最终文本与公网 URL | 公众应用需要可访问的隐私声明；当前未部署 | `docs/decisions.md` 的 H-03、`docs/releasing.md` §1.2 |
| H-05：是否保留 `applicationId=io.github.lionelsy.zoteroreader`、回调归属/共存方案 | 影响应用身份、升级与浏览器路由 | `docs/decisions.md` 的 H-05 |
| 维护者主体/发布者验证能力 | 决定同意页是否显示「未验证」、是否满足商店要求 | §6.2 |

### 3.3 若将来启用，技术上怎么接（仅说明，本轮不实施）

可选方案（按对现有代码侵入从小到大）：

1. **设置页预填**：只把公共 ID 作为输入框初始值，用户仍可改。需要新增「用户是否改过」的标记，否则每次启动都会覆盖用户输入。
2. **编译期默认值 + 用户覆盖**：在 `effectiveClientIdLocked()` 增加「偏好为空时回退到默认常量」；必须保证「用户显式填写空」与「从未填写」可区分，否则用户无法退回自填模式。
3. **长期自填**：不内置，只维护文档和注册指引。

无论选哪种，都必须保持以下不变量：

- 公共 ID 与用户自填 ID 共用同一套 §5 失效规则；**默认值变化本身也算 Client ID 变化**，必须让旧会话失效。
- 用户改回自填 ID 时，不能把公共 ID 的令牌继续使用。
- 公共 ID 不能是 secret，也不能被当作 secret 保护；它会被反编译提取。
- 若公共 ID 失败（应用被删/改名/限流），应用必须能给出「改用自填」的恢复路径，而不是只报 `invalid_client`。

本轮**不实现**以上任何一项，也不改变代码默认值。

---

## 4. 用户如何自行在 Entra 注册个人应用

> 本节按 README「C. OneDrive 里的 PDF（可选）」的现有流程和 Microsoft Entra 门户通用路径整理；本轮未登录门户实测。若门户菜单名变化，以门户实际显示为准。

### 4.1 前置

- 一个**个人 Microsoft 账号**（`outlook.com` / `hotmail.com` / `live.com` 等）。工作/学校账号不适用：应用固定使用 `/consumers` 端点（`Contracts.kt:118`），只接受个人账户。
- 一个 Azure 账户。注册它当前是否需要绑定信用卡，本文没有核实，当前的 README 也没有说明。
- 不需要服务器、域名、证书或客户端密码；不需要管理员同意。
- 每个用户注册自己的应用，互不影响；同一用户可以在多台设备上复用同一个 Client ID。

### 4.2 注册步骤

1. 用个人 Microsoft 账号登录 [Microsoft Azure Portal](https://portal.azure.com/)。
2. 搜索并进入 **Microsoft Entra ID** → 左侧 **应用注册 (App registrations)** → **新注册 (New registration)**。
3. **名称**：填一个自己能识别的名字，例如 `Zotero OneDrive Reader (个人)`。不要暗示这是 Zotero 或 Microsoft 的官方应用（H-02）。
4. **受支持的账户类型**：必须选 **仅个人 Microsoft 账户 (Personal Microsoft accounts only)**。
   - 选「仅此组织目录中的账户」或「任何组织目录中的账户」都会让个人账号登录失败，或让应用进入不需要的租户模型。
   - 即使选了「任何组织目录 + 个人账户」，应用仍只走 `/consumers`，工作/学校账号依然不能登录；不要依赖这种配置。
5. **重定向 URI**：
   - 平台选 **公共客户端/本机 (Public client/native (mobile & desktop))**，即门户中的 **移动和桌面应用程序**。
   - URI 精确填写：
     ```text
     zoterood://oauth/callback
     ```
   - 不要加末尾 `/`，不要加 query/fragment，不要改成 `https://`，不要把 `oauth` 写成别的 host。按小写原样填写，避免依赖任何大小写宽容。
6. 点击 **注册 (Register)**。
7. 在应用 **概述 (Overview)** 页复制 **应用程序(客户端) ID (Application (client) ID)**。它是一个 GUID。
   - **不要**复制 **对象 ID (Object ID)**。
   - **不要**复制 **目录(租户) ID (Directory (tenant) ID)**。
   - 粘贴到 App 前确认没有前后空格、没有换行、没有漏字符。

### 4.3 注册后的检查（建议逐项确认）

| 检查项 | 正确状态 | 说明 |
|---|---|---|
| 身份验证 → 平台 | 有「移动和桌面应用程序」，其中包含 `zoterood://oauth/callback` | 注册时没填，可点「添加平台」→「移动和桌面应用程序」补上（README「C. OneDrive 里的 PDF（可选）」第 1 步） |
| 是否添加了 Web 平台 | **不应有** | Web 平台是机密客户端；本应用没有 secret，兑换会失败 |
| 客户端密码/证书 | **不应有** | 公共客户端不得使用 secret/证书；Microsoft 文档明确原生应用兑换授权码不得用 secret |
| 「允许公共客户端流」 | 不需要开启 | 该开关面向设备码流、ROPC、Windows 集成认证等；本应用用系统浏览器的授权码 + PKCE（[Microsoft Learn: public/confidential clients](https://learn.microsoft.com/entra/identity-platform/msal-client-applications)，2026-12-03 抓取） |
| 隐式授权（ID token/access token） | **不应开启** | 应用不使用隐式流 |
| API 权限 | 可保留默认 `User.Read`；建议预先添加 Microsoft Graph 委托权限 `Files.Read`、`User.Read` | 应用登录时会动态请求；`offline_access` 是 OIDC scope，不需要在门户添加。不要添加应用程序权限，不要授予管理员同意 |
| 令牌配置 | 不需要可选声明 | 应用不解析 `id_token`；账号信息来自 Graph `/me` |
| 支持的账户类型 | 仅个人 Microsoft 账户 | 与代码的 `/consumers` 一致 |

### 4.4 填入 App 并登录

1. 打开 App → **设置** → **OneDrive（PDF 云端存储）**。
2. 在 **Azure 应用 ID（Client ID）** 中粘贴 §4.2 第 7 步复制的 GUID。
3. 确认 **OneDrive 里的 PDF 文件夹**（默认 `Zotero/storage`）与实际路径一致。
4. 点 **登录 OneDrive**。按钮会先保存 Client ID 与路径，再打开系统浏览器 / Chrome Custom Tabs。
5. 在 Microsoft 页面登录个人账号，同意 `Files.Read`（只读）授权。
6. 浏览器正常时会跳回 App，显示「正在完成 OneDrive 登录…」，随后显示账号邮箱/名称与「只读授权 · 已验证」。
7. 若浏览器没有跳回，按 README「C. OneDrive 里的 PDF（可选）」第 4 步处理：换浏览器、用「粘贴登录回调地址」通道，或改用本地文件夹。

### 4.5 常见错误对照

| 现象 | 可能原因 | 处理 |
|---|---|---|
| `AADSTS50011` / 重定向 URI 不匹配 | 门户里的 URI 与 `zoterood://oauth/callback` 不完全一致；或平台选成了 Web | 到「身份验证」核对平台与 URI，补到「移动和桌面应用程序」；不要用 Web 平台 |
| 「OneDrive 应用配置无效，请核对 Azure 应用 ID 与登录回调地址。」（`invalid_client`） | Client ID 填错（复制了 Object ID/租户 ID、带空格、少字符）；应用被删除；账户类型不匹配 | 重新从「概述」复制 Client ID；确认应用仍存在；确认账户类型为个人 |
| 登录页提示账户不受支持 | 用了工作/学校账号，或应用只注册了单一组织租户 | 换个人 Microsoft 账号；把应用改成「仅个人 Microsoft 账户」 |
| 同意页显示「未验证应用」 | 应用未做发布者验证 | 自填的个人应用通常可接受；先核对应用名与重定向地址无误再继续。若要面向公众，见 §6.2 |
| 浏览器停在 `account.live.com/Consent/Update` 或 `ERR_CONNECTION_ABORTED` | 浏览器/厂商 ROM 拦截自定义 scheme 回跳 | 按 README「C. OneDrive 里的 PDF（可选）」第 4 步换浏览器、粘贴回调地址，或改用本地文件夹 |
| 提示「OneDrive 登录被拒绝：你的 Microsoft 账号对本应用的授权过宽，超出了本应用申请的只读范围…」 | 服务端回传的 `scope` 超出了 `Files.Read`、`User.Read`、`offline_access` 三项。为什么服务端会回传更大的范围，本文没有用真实账号核实 | 按应用内提示处理：到 Microsoft 账号的「应用与服务权限」页面撤销对本应用的授权后重新登录，并到门户核对该应用注册的 API 权限里没有被加上写权限。应用每次申请的都是同样三项，只「退出登录后重新登录」不保证能收窄范围；范围不变时会再次被拒绝，应用不会保存这组令牌 |
| 设置页显示「授权包含写权限 · 建议重新登录」（旧版本留下的状态） | 旧版本曾保存超范围令牌 | 升级到含上述拒绝逻辑的版本后，这类登录在应用启动时被清除，需要重新登录；授权仍过宽时会看到上一行的提示 |
| 点登录没有任何反应 | 没有可用浏览器；或 Client ID 为空 | 安装 Chrome/Edge；确认输入框非空（空值本地会提示「请先填写 Azure 应用 ID」） |

### 4.6 多设备、换机与撤销

- **多设备**：同一个 Client ID 可以在多台设备上使用；每台设备各自保存自己的 access/refresh token 与 PKCE 会话。更换 Client ID 只影响当前设备。
- **换机/重装**：应用关闭了云备份与换机迁移（`allowBackup=false`），卸载会删除 Client ID 与令牌；新设备需要重新填写 Client ID 并登录。
- **退出登录**：设置页的「退出登录」只删除本机令牌，不调用 Microsoft 撤销端点（`PRIVACY.md` §10.6 与 §11.2）。
- **彻底撤销**：到 Microsoft 账号的「应用与服务权限」页面移除该应用授权，或在 Azure Portal 删除应用注册。删除应用注册后，所有使用该 Client ID 的设备都无法再刷新/重新登录；已签发的 access token 到期后失效。
- **Client ID 不是密码**：泄露不会让别人直接读取 OneDrive（还需要用户交互登录与 PKCE）；但仍不要把它与个人账号信息一起公开（`SECURITY.md:41`）。

---

## 5. Client ID 变化时旧会话失效规则

本节描述的是**已经实现的契约**，依据 `OneDriveAuthManager.kt` 与 `OAuthSessionLifecycleTest.kt`、`OneDrivePastedCallbackTest.kt`。它约束所有写入 Client ID 的路径（设置页保存、登录按钮、直接写偏好）。

### 5.1 规范化与比较

| 规则 | 实现 |
|---|---|
| 读取时 `trim()`，空串视为 `null` | `OneDriveAuthManager.kt:896-897` |
| 比较时忽略大小写（Azure Client ID 是 GUID） | `OneDriveAuthManager.kt:900-903` |
| 保存时 `trim()`，空串写成 `null` | `MainViewModel.kt:2746`；发起登录时也 `trim()`（`MainViewModel.kt:3015-3022`） |
| 只改大小写/前后空格 = 同一个应用 | 会话保留；测试 `OAuthSessionLifecycleTest.kt:899-958` 明确覆盖 `client-alpha` → `CLIENT-Alpha` |

### 5.2 触发点（什么时候检查）

| 触发点 | 行为 | 代码依据 |
|---|---|---|
| 进程启动、恢复已有材料 | 把持久化材料绑定到「启动时配置的 Client ID」 | `OneDriveAuthManager.kt:159-171` |
| 读取 access token / 刷新前 | `syncClientBindingLocked()`；变化则清会话并返回 `client_id_changed` | `OneDriveAuthManager.kt:615-652` |
| 回调预检（不消费） | 先 `syncClientBindingLocked()`，旧应用的回调得到 `NO_SESSION` | `OneDriveAuthManager.kt:220-253` |
| 真正处理回调 | 先同步绑定；变化则返回 `client_id_changed`，不兑换 | `OneDriveAuthManager.kt:385-601` |
| 判断是否有活跃 PKCE 会话 | 先同步绑定 | `OneDriveAuthManager.kt:177-184` |
| 构造授权 URL / 点击登录 | `applyAuthorizeClientIdLocked()`；不同 ID 先清旧会话，再写新 PKCE | `OneDriveAuthManager.kt:305-317`、`OneDriveAuthManager.kt:992-1012` |
| 仅点「保存路径」 | 只写偏好，**不主动清会话**；失效延迟到下一次取令牌/回调/登录 | `MainViewModel.kt:2777-2789`；`syncClientBindingLocked()` 在 `OneDriveAuthManager.kt:960-982` 惰性执行 |

> **现状提醒**：点「保存路径」换 Client ID 后，设置页可能仍显示「已连接 Microsoft 账号」，因为 `isSignedIn` 读的是 `oneDriveAccount.isSignedIn || settings.hasOneDriveToken`（`SettingsScreen.kt:1209`），而令牌要等到下一次使用才被清除。这是「惰性失效」的表现，不是会话仍然可用。

### 5.3 变化时清除什么

调用链是 `syncClientBindingLocked()` → `clearSessionLocked()` → `prefs.clearOneDriveSession()`（`OneDriveAuthManager.kt:922-931`、`AppPreferences.kt:920-939`）。

| 被清除 | 位置 |
|---|---|
| `access_token` | `AppPreferences.kt:922` |
| `refresh_token` | `AppPreferences.kt:923` |
| `token_expires_at` | `AppPreferences.kt:924` |
| `sign_in_attempt_at` | `AppPreferences.kt:925` |
| PKCE `code_verifier` | `AppPreferences.kt:926` |
| CSRF `oauth_state` | `AppPreferences.kt:927` |
| `oauth_state_created_at` | `AppPreferences.kt:928` |
| Microsoft 账号邮箱/显示名（加密与 legacy 明文两处） | `AppPreferences.kt:929-930`、`AppPreferences.kt:934-935` |
| scope 校验状态（重置为 `UNVERIFIED`） | `AppPreferences.kt:936` |
| 内存中的 `accountState`（重置为未登录） | `OneDriveAuthManager.kt:929` |
| 在途交换/刷新的写入资格（`sessionGeneration++`） | `OneDriveAuthManager.kt:154`、`:926`、`:316`、`:836`、`:880` |

**不会清除**：新配置的 Client ID 本身（它就是要保留的新值）、OneDrive base path、本地镜像路径、Zotero API Key、Room 文库数据库、`files/pdf_cache/` 中的 PDF、缓存上限/夜间模式等普通偏好。也就是说，换 Client ID 只影响 OneDrive 登录，不会丢文库或已下载 PDF。

### 5.4 旧回调、在途交换、在途刷新

| 场景 | 结果 | 证据 |
|---|---|---|
| 旧 Client ID 的浏览器回调到达 | 预检返回 `NO_SESSION`；处理入口返回 `client_id_changed` + `requiresReauth`；`/token` 请求数为 0 | `OAuthSessionLifecycleTest.kt:813-841`；`OneDriveAuthManager.kt:444-453` |
| 旧 Client ID 的粘贴回调 | 与浏览器回调同一路径；同样 `client_id_changed`；不访问 `/token` | `OneDrivePastedCallbackTest.kt:261-295` |
| 授权码兑换在途时 Client ID 改变 | 响应被丢弃；不写 token/profile；返回「登录信息已失效」 | `OneDriveAuthManager.kt:541-546`、`:572-580`；`OAuthSessionLifecycleTest.kt:959-1002` |
| 刷新在途时 Client ID 改变 | 响应被丢弃；不复活会话；旧令牌保持清除 | `OneDriveAuthManager.kt:727-759`；`OAuthSessionLifecycleTest.kt:1003-1074` |
| 同一 Client ID 下重新登录/切换账号 | 不清旧会话（新授权成功后才覆盖 token/profile）；新授权会递增 generation，使旧的在途交换失效 | `OneDriveAuthManager.kt:314-316`、`:553-566`；测试 `OAuthSessionLifecycleTest.kt:899-958` |
| Client ID 改回旧值 | **不会恢复**已删除的 token/profile；必须重新登录 | 清除是删除而非标记；`AppPreferences.kt:920-939` |

### 5.5 边界与例外

| 情况 | 行为 | 代码依据 |
|---|---|---|
| 有材料，但从未记录过绑定（legacy/跨进程早期版本） | 采用当前配置的 ID，不立即清除；登录成功后覆盖 | `OneDriveAuthManager.kt:973-978` |
| 有材料，但配置的 Client ID 为 `null`（legacy token 早于 Client ID 存储） | 无法归因，暂不删除；登录成功会覆盖。在配置 ID 前不会发起刷新（返回 `not_configured`）；若 refresh token 为空且已有账号资料，则按 `session_expired` 清除 | `OneDriveAuthManager.kt:964-978`、`OneDriveAuthManager.kt:665-676`、`:686-704` |
| 配置 ID 为空且没有任何 token | 返回 `not_configured`，不发起网络 | `OneDriveAuthManager.kt:665-676`、`:709-714` |
| 只改大小写 | 视为同一个应用，保留会话与待回调 PKCE | `OneDriveAuthManager.kt:900-903`；`OAuthSessionLifecycleTest.kt:899-958` |
| 已登录时点「登录 OneDrive」但 ID 未变 | 走 `prompt=select_account` 重新授权；旧会话在新授权成功前仍保留 | `MainViewModel.kt:2921-2926`；`OneDriveAuthManager.kt:263-266` |

### 5.6 用户可见行为

| 场景 | 提示 |
|---|---|
| 读取令牌时发现 ID 变化 | 「OneDrive 授权应用 ID 已更改，请前往「设置」重新登录 OneDrive」（`OneDriveAuthManager.kt:651`） |
| 旧回调被拒 | 「OneDrive 授权应用 ID 已更改，请重新登录 OneDrive。」（`OneDriveAuthManager.kt:450`） |
| 兑换在途失效 | 「OneDrive 登录信息已失效，请重新登录。」（`OneDriveAuthManager.kt:578`） |
| 令牌端点返回 `invalid_client` | 「OneDrive 应用配置无效，请核对 Azure 应用 ID 与登录回调地址。」（`OneDriveAuthManager.kt:1087-1088`） |
| 未配置 | 「尚未配置 OneDrive，请前往「设置 → OneDrive（PDF 云端存储）」…」（`OneDriveAuthManager.kt:672`） |

设置页不会弹窗打断；错误通过状态/提示呈现。换 ID 后，用户只需要：填入新 ID → 点「登录 OneDrive」→ 重新同意授权。文库与 PDF 缓存不需要重建。

### 5.7 超范围授权的处理（2026-12-05 起）

本节描述 2026-12-05 修订后的实现，依据对 `OneDriveAuthManager.kt`、`OneDriveGraphClient.kt` 的阅读。对应的 JVM 测试在 `OAuthSessionLifecycleTest.kt`（如 `signIn_tokenResponseWithAScopeBeyondTheRequestedReadOnlySet_isRejectedAndNothingIsStored`、`refresh_tokenResponseWithAScopeBeyondTheRequestedReadOnlySet_requiresSignInAgain_andDropsTheWholeSession`、`storedSessionWithAnOverbroadGrant_isDroppedAsSoonAsTheManagerStarts`）与 `OneDriveGraphClientTest.kt`（如 `graphClient_blocksEveryNonGetRequestBeforeItReachesTheNetwork`）；本次核对没有运行这些测试。

| 场景 | 行为 | 代码位置 |
|---|---|---|
| 判定规则 | 把令牌响应的 `scope` 按空白拆分并转小写；出现 `files.read`、`user.read`、`offline_access` 以外的任何一项即视为超范围（白名单，不是写权限名单）。`scope` 为空或只有 `user.read`、`offline_access` 记为“未核验”，不算超范围 | `evaluateGrantedScopeStatus`、`REQUESTED_READ_ONLY_SCOPES`（`OneDriveAuthManager.kt:1287`、`:1355-1367`） |
| 登录（授权码兑换）拿到超范围令牌 | 不写入令牌与账号资料，登录失败并提示「OneDrive 登录被拒绝：…请到 Microsoft 账号的「应用与服务权限」页面撤销对本应用的授权，然后重新登录。」；本机已有的登录不被改动 | `executeTokenRequest` 的拒绝分支（`:1117-1132`）、`SCOPE_TOO_BROAD_MESSAGE`（`:1293`）、回调处理在兑换失败时直接返回（`:526-528`） |
| 刷新拿到超范围令牌 | 按需要重新登录处理：返回失败并清除本机会话（令牌、账号资料、PKCE 状态与 scope 状态）；失败原因即上面那段提示 | `getAccessTokenInternal` 的失败分支（`:767-799`） |
| 旧版本留下的、当时记为“检测到写权限范围”的登录 | 管理器创建时以及每次取令牌之前被清除，不会被使用或刷新；取令牌时返回同样的“授权过宽”失败 | `dropOverbroadStoredGrantLocked`（`:936-947`），调用点 `:159-163`、`:628-657` |
| 旧版本留下的、当时记为“只读已验证”或“未核验”的登录 | 启动时不清除：访问令牌仍有效时照常使用，刷新时若服务端仍返回超范围才被拒绝并清除。经配置备份恢复的登录，范围状态是“未核验” | `dropOverbroadStoredGrantLocked` 只匹配 `WRITE_DETECTED`；`ConfigBackup.kt:265` |
| 界面 | 新版本里没有任何提交路径会写入“检测到写权限范围”，所以设置页的「授权包含写权限 · 建议重新登录」徽章不会再出现；登录被拒绝的说明以 Snackbar 显示，消失后设置页没有常驻提示 | `SettingsScreen.kt:1270-1296`、`:2212-2213` |
| 请求方法 | 经过 OneDrive 客户端（Graph 下载与 `/me`）的请求只放行 `GET`，应用拦截器与网络拦截器各一道；令牌端点的 `POST` 走单独的客户端，不受影响 | `GraphReadOnlyInterceptor`（`OneDriveGraphClient.kt:90-103`），装配于 `:627-628` 与 `OneDriveAuthManager.kt:117-118` |

真实账号下服务端是否会回传三项以外的 scope、撤销授权后是否收窄，都没有用真实账号验证。

---

## 6. 正式发布前维护者需要完成的 Entra 事项

> 这些事项**只有维护者能决定或执行**；本轮没有访问 Azure/Entra，也没有创建任何资产。未完成时，发布结果必须保持 `needs_human`，不得宣称公共 ID 已就绪。

### 6.1 必须先做的决定（无论是否启用公共 ID）

| ID | 决定 | 现状/影响 | 依据 |
|---|---|---|---|
| E-01 | H-07：公共 Client ID 还是长期自填？若公共，所有者是谁、回调 URI、租户范围？ | 决定是否创建 Entra 资产、谁承担长期维护 | `docs/decisions.md` 的 H-07 |
| E-02 | 应用名/同意页显示名是否使用 Zotero/Microsoft 商标；是否需要改名 | 同意页会显示该名称；改名会改变用户信任与审核材料 | `docs/decisions.md` 的 H-02 |
| E-03 | 隐私政策最终文本与公网 URL；支持联系人 | 公众应用/商店需要可访问的隐私声明；当前未部署 | `docs/decisions.md` 的 H-03、`docs/releasing.md` §1.2 |
| E-04 | `applicationId`、OAuth scheme、Debug/正式包共存方案 | 影响应用身份、升级与浏览器路由；scheme 是代码常量，不是自动跟随包名 | `docs/decisions.md` 的 H-05、`Contracts.kt:113-117` |
| E-05 | 是否接受自填模式作为长期方案（含支持成本、文档维护、审核可测试性） | 若接受，需要在 README/PRIVACY/发布说明中明确写「需自行注册 Azure 应用」 | `docs/decisions.md` 的 D-05 |

### 6.2 若启用公共 Client ID：执行清单

| ID | 事项 | 验收标准 |
|---|---|---|
| P-01 | **所有者与连续性**：用哪个 Microsoft 账号/Entra 目录持有应用；至少两名可恢复的所有者；MFA；账号恢复方式 | 维护者交接文档写明账号、目录、应用 object ID、恢复步骤；不依赖个人邮箱单点 |
| P-02 | **应用注册参数**：名称（H-02 定稿）、`Personal Microsoft accounts only`、平台 `Mobile and desktop applications`、URI `zoterood://oauth/callback` | 与 `Contracts.kt:113-123` 完全一致；不用 Web 平台 |
| P-03 | **无 secret**：不创建客户端密码/证书；不开启隐式授权；不开启设备码/ROPC | 应用是公共客户端；兑换请求无 secret（`OneDriveAuthManager.kt:1037-1046`） |
| P-04 | **API 权限**：Microsoft Graph 委托 `Files.Read`、`User.Read`；`offline_access` 为 OIDC scope；无应用程序权限；无管理员同意 | 用户同意页只出现只读/基础权限；scope 校验仍显示「只读授权 · 已验证」 |
| P-05 | **隐私/条款/支持**：同意页配置隐私政策 URL、服务条款、支持联系人 | URL 可公开访问；与 `PRIVACY.md` 内容一致（H-03） |
| P-06 | **发布者验证**：评估是否需要/能够完成 verified publisher（MPN/合作伙伴中心）；若不能，准备「未验证应用」说明 | 发布说明/FAQ 如实解释提示，不冒充官方应用 |
| P-07 | **回调 URI 安全**：确认 `zoterood://oauth/callback` 的唯一性/冲突风险；评估未来改用 HTTPS App Links（需要域名、`assetlinks.json`、manifest 与代码改动） | 至少记录「自定义 scheme 可能被其他应用注册」的风险与缓解（PKCE 使截获的 code 无法单独兑换） |
| P-08 | **滥用与监控**：公共 ID 可被提取复用；没有 secret 可轮换；定义登录日志/异常监控、限流评估、事件响应 | 有明确的「发现滥用→删除/重建应用→发布新默认值→用户重新授权」预案与负责人 |
| P-09 | **失效与迁移**：内置默认值上线/更换时，旧会话按 §5 失效；已有自填用户不得被覆盖 | 发布说明写明「换默认 ID 会导致重新登录」；升级测试覆盖自填用户保留原 ID |
| P-10 | **商店审核可测试性**：若未来提交 Play/F-Droid，准备审核员可完成的登录路径（公共 ID 或测试账号/测试说明） | 审核材料不要求审核员自行注册 Azure（否则说明为何可行） |
| P-11 | **法律/条款**：Microsoft API Terms、Microsoft 品牌、Zotero 商标、非官方声明 | 与 H-02/H-10 一致；不宣称与 Zotero/Microsoft 有关联 |
| P-12 | **真实账号验证**：个人 MSA 成功；工作/学校账号得到清晰失败提示；拒绝同意；撤销授权；删除应用注册后的表现 | 至少一轮真机+真实账号记录（H-09）；无设备时不得宣称已验证 |

### 6.3 若长期自填：维护清单

| ID | 事项 | 验收标准 |
|---|---|---|
| S-01 | README/PRIVACY/SECURITY 的自填流程与 Microsoft 门户现状一致 | 每次发布前按门户走一遍；菜单改名时更新文档 |
| S-02 | 错误提示可诊断：`invalid_client`、`AADSTS50011`、账户类型不支持、浏览器不回跳、授权过宽被拒 | 浏览器不回跳与账户类型见 README「C. OneDrive 里的 PDF（可选）」第 4、5 步；`invalid_client`、`AADSTS50011` 与授权过宽目前只在本文 §4.5 有对照，README「常见故障」没有对应条目；不把 OAuth 原始错误码直接暴露给普通用户 |
| S-03 | 不宣称「开箱即用」；明确写出需要 Azure 注册与约 5–10 分钟 | README 首段/安装段/商店文案一致 |
| S-04 | 支持成本评估：用户注册失败的主要原因是重定向 URI 与账户类型 | 把 Top 3 失败原因写进 FAQ；保留 `zoterood://oauth/callback` 一键复制（`SettingsScreen.kt:1431-1456`） |
| S-05 | 撤销路径清晰：退出登录只删本地令牌；真正撤销要去 Microsoft 账号页或删除应用注册 | 与 `PRIVACY.md` §10.6、§11.2 一致 |

### 6.4 发布门（两种方案都适用）

- [ ] E-01～E-05 有维护者签收记录；未签收时发布结果保持 `needs_human`。
- [ ] 若启用公共 ID：P-01～P-12 完成，且至少一次真实账号登录/撤销验证；未完成不得写「公共 ID 已配置」。
- [ ] 若继续自填：S-01～S-05 完成，README/PRIVACY 与代码行为一致。
- [ ] 任何情况下都不得在代码、资源、文档示例中写入真实可用的公共 Client ID，直到维护者明确授权。
- [ ] 不得把 Client ID 描述为 secret；也不得声称「仅凭 Client ID 就能访问 OneDrive」。
- [ ] 不得在未验证的情况下宣称「设备已验证」「商店已通过」「公共 ID 已上线」。

---

## 7. 本轮未做与未验证

| 项 | 状态 | 说明 |
|---|---|---|
| 登录 Azure Portal / Entra 管理中心 | **未做** | 无凭据/授权；所有门户步骤来自 README 与 Microsoft 文档，不是实测 |
| 创建/修改/删除 Entra 应用注册 | **未做** | 本轮不注册公共 Client ID |
| 生成或写入公共 Client ID | **未做** | 代码/资源/文档均无真实 ID |
| 修改代码默认值 | **未做** | 只新增本文档 |
| 运行 Docker/Gradle/单元测试 | **未做** | 由工作流统一执行；本文引用的测试只读源码，未复跑 |
| 真机/模拟器登录、同意、撤销 | **未做** | 无设备；H-09 未覆盖 |
| 验证 Microsoft 门户当前菜单名/按钮文案 | **未做** | 仅按 README 与 2026-12-03 抓取的 Microsoft 文档整理 |
| 验证 `zoterood://oauth/callback` 在目标浏览器/ROM 的回跳行为 | **未做** | README「C. OneDrive 里的 PDF（可选）」第 4 步是既有说明，本轮未复现 |
| 真实账号下超范围令牌被拒绝、撤销授权后范围收窄 | **未做** | 需要真实 Microsoft 账号；§5.7 只依据代码阅读与测试源码，没有运行 |

---

## 8. 参考与代码索引

| 主题 | 位置 |
|---|---|
| OAuth 常量、scope、回调 URI | `app/src/main/java/io/github/lionelsy/zoteroreader/domain/Contracts.kt:113-125` |
| Client ID 绑定契约（接口注释） | `Contracts.kt:332-340` |
| 会话失效与在途丢弃 | `app/src/main/java/io/github/lionelsy/zoteroreader/data/onedrive/OneDriveAuthManager.kt:159-171`、`:385-601`、`:615-819`、`:922-1012` |
| 授权 URL / 兑换 / 刷新请求体 | `OneDriveAuthManager.kt:255-335`、`:1032-1061` |
| 清除会话的字段清单 | `app/src/main/java/io/github/lionelsy/zoteroreader/data/prefs/AppPreferences.kt:920-939` |
| 设置页输入/复制/登录 | `app/src/main/java/io/github/lionelsy/zoteroreader/ui/settings/SettingsScreen.kt:352-353`、`:608-671`、`:1364-1676` |
| 保存/登录 ViewModel | `app/src/main/java/io/github/lionelsy/zoteroreader/ui/MainViewModel.kt:2777-2927` |
| 回调 Activity 注册 | `app/src/main/AndroidManifest.xml:53-71` |
| 既有注册步骤 | README「C. OneDrive 里的 PDF（可选）」；浏览器不回跳的处理在同一节第 4 步 |
| 隐私说明 | `PRIVACY.md` §4（Client ID、授权与令牌）、§10.6 与 §11.2（退出登录与撤销授权） |
| 既有决定 | `docs/decisions.md` 的 D-05、H-02、H-03、H-05、H-07（§3.1、§3.2） |
| 发布临时默认 | `docs/releasing.md` §1.2 |
| 失效规则测试 | `OAuthSessionLifecycleTest.kt:754-812`、`:813-841`、`:842-898`、`:899-958`、`:959-1002`、`:1003-1074`；`OneDrivePastedCallbackTest.kt:261-295` |
| Microsoft 文档 | [authorization code flow](https://learn.microsoft.com/entra/identity-platform/v2-oauth2-auth-code-flow)、[public/confidential clients](https://learn.microsoft.com/entra/identity-platform/msal-client-applications)（2026-12-03 抓取） |
