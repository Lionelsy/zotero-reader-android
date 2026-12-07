# 设计决定

这份文档记录仍然约束 Zotero Reader 的设计决定，面向要改代码、文档或发布流程的贡献者。
每条只说明决定了什么、为什么，以及什么情况下应重新考虑；具体实现分别在架构、发布与贡献文档中展开。
分发前还要满足许可证与第三方归属义务：仓库的 LICENSE 是 Apache-2.0 全文，NOTICE 列出 release 运行时依赖与随包许可文本，APK 与 GitHub Release 必须保留随包的许可证全文与第三方声明，不能只上传 APK。

## 只读是产品边界，不是暂时限制

应用对 Zotero 与 OneDrive 都只发出读取请求，不提供写入入口。
Zotero Web API 客户端只声明 GET 接口，覆盖 Key 校验、集合、条目与删除记录；OneDrive Graph 客户端用拦截器拒绝一切非 GET 请求。
普通目录与 SAF 镜像也只读取，不在用户授权目录里创建、改名或删除文件；OneDrive 下载与 SAF 镜像会复制到应用私有的 pdf_cache，普通目录镜像原地只读打开，不复制、不计缓存。
这样即使用户提供了读写 Key，应用也不会改动远端文库。
如果将来要加编辑、批注回写或文件整理，必须同时重做权限范围、冲突处理和附件匹配，不能只放开一个写接口。

## 没有自有服务器，凭据由用户自带

应用没有后端可以代管账号或凭据，所有请求由设备直接发往 Zotero、Microsoft 与 GitHub。
Zotero API Key 由用户创建并粘贴；OneDrive 当前只支持用户自填 Entra Client ID，应用不内置公共 ID，也没有把公共 ID 纳入当前发布范围。
不提供公共 Client ID，是因为它会把一个 Entra 应用的所有权、用户同意关系、滥用处理和撤销责任转到维护者身上。
如果将来启用，至少要有两名可恢复的所有者、只允许个人 Microsoft 账户、精确回调 zoterood://oauth/callback、公共客户端无 secret、可公开访问的隐私声明、用真实账号验证和撤销预案。
没有后端意味着应用无法替用户保管凭据；没有配置备份时，卸载或更换设备后要重新输入。

## 首发只准备 GitHub Releases，换签名证书等于更换应用身份

Play 与 F-Droid 都不在当前渠道内，分发材料只按 GitHub Releases 准备。
Play 需要公网隐私政策 URL、Data safety 表单和审核员可用的真实账号凭据；F-Droid 需要自己的仓库密钥并重新签名，这些条件目前都不满足。
正式发布证书、debug 证书与 F-Droid 仓库密钥互不相同；同一 applicationId 下换签名证书（debug 转正式，或 GitHub 转 F-Droid）只能卸载重装。
配置备份只恢复凭据、Client ID、账号资料、路径与阅读偏好，不含文库、笔记、批注、阅读进度、PDF 与 SAF 授权。
若要让两个变体共存，必须改 applicationId，并重新决定 zoterood://oauth/callback 的归属；换渠道是否接受这种数据损失，要在迁移前单独判断。

## 隐私政策随包提供，当前没有公网网址

源文本是 PRIVACY.md，纯文本副本打包在 app/src/main/assets/privacy_policy.txt；当前没有公网网址。
设置页的“隐私政策”卡片离线打开这份副本，不发起网络请求；这样不依赖维护者运营网站，政策也能离线阅读。
Play 要求公网 HTTPS 地址，因此不能把当前形态描述成满足商店隐私要求。
隐私政策与 NOTICE 目前只有中文，英文界面打开的也是中文原文；如果提供英文版，必须先确定以哪种文本为准。

## 本地数据库不做应用层加密

Room 数据库没有引入 SQLCipher，数据库与 PDF 缓存都依赖应用沙盒和系统文件级加密。
数据库文件 zotero_od.db 与 PDF 缓存位于应用私有目录；Zotero Key 与 OneDrive 令牌另存于 Keystore 保护的加密偏好，不在明文数据库里。
代价是 root 或解锁 Bootloader 的设备可以读取文库与缓存，README 与隐私政策必须继续披露这一点。
Android 自动备份被关闭，应用内配置备份只含凭据、账号资料、路径与阅读偏好，不含文库、笔记、批注、阅读进度、PDF 或 SAF 授权。
如果威胁模型要把已 root 设备或本地取证纳入防护，或备份需要覆盖文库，应引入数据库加密与迁移方案，而不是只改备份格式。

## 应用内更新只做手动检查

设置页的“检查更新”只在用户点击时运行，不会在启动或后台自动发起。
它向 api.github.com 发一次匿名 GET，读取最新正式 Release；有新版本就打开浏览器，由系统下载和安装。
应用内没有下载或安装入口，也不申请安装未知应用权限；GitHub 客户端只允许 GET、锁定主机、不跟随重定向、不带凭据，并会移除继承来的 Authorization 与 Cookie 头。
如果要在应用内下载或安装，必须重新评估签名校验、权限与失败恢复，不能只加一个下载按钮。
仓库公开且存在非预发布正式 Release 之前，检查只会返回“还没有正式发布”。

## 保留应用名 Zotero Reader，不向商标持有方申请书面许可

没有向 Zotero 商标持有方申请书面许可，维护者知情后仍决定沿用现名；这是对商标风险的接受，不是法律意见，NOTICE 的商标说明按这条决定执行。
这没有满足“取得书面许可或改名”的发布条件，公开分发前仍需维护者明确接受该风险。
README 与 NOTICE 必须保留非官方声明和商标归属，不能暗示与 Zotero 项目、Corporation for Digital Scholarship 或 Microsoft 存在隶属、赞助或背书关系。
当前 applicationId 是 io.github.lionelsy.zoteroreader；改名前的包是另一个应用，旧包的配置备份不能导入，改 applicationId 会破坏原位升级，改 OAuth scheme 会破坏已注册回调的归属。
只改显示名不影响安装升级，但要同步 NOTICE、README、隐私政策与 Microsoft 同意页上的品牌呈现；商标持有方提出异议或要更换分发身份时，先决定新名称、新 applicationId 与回调 scheme，再改代码和发布记录。

## 超大笔记的占位提示暂时留在代码里

笔记 HTML 超过约 1 MB（1,000,000 个 UTF-8 字节）时，ZoteroJsonParser 会先移除所有内嵌 base64 data URI（载荷不少于 64 字符），并在开头插入图片省略提示。
如果移除后仍然超限，再按字节截断尾部并追加截断提示；两条提示都直接存进 NoteEntity.htmlContent，所以英文界面也会显示中文。
两条提示暂时保留中文，是因为改成语言中立的标记或独立字段会改变 htmlContent 的存储格式与截断字节预算，还要为已有笔记做回填或兼容。
本地化要从 ZoteroJsonParser 的截断逻辑和 htmlContent 的渲染消费端一起改，并决定旧笔记是否需要回填。
改变笔记存储格式时一并处理这两条提示，不要只替换字符串。

## PDF 正文朗读不能算作无障碍通过证据

PDF 页面以位图渲染，TalkBack 只能读到“第 N 页”或“第 N 页，正在加载”，正文文字不可读。
因此无障碍验收只把控件、页码与焦点顺序算作通过项，不能把 PDF 正文朗读算作通过。
这里只固定验收证据的边界，不表示已经接受“控件可读、正文不可读”的产品取舍。
引入文本层、OCR 或可访问的 PDF 渲染路径后，再扩展验收范围。

## 工具链不追最新，按依赖顺序升级

当前固定在 compileSdk 35、targetSdk 35、AGP 8.7.3、Kotlin 2.1.0、Gradle 8.11.1，没有阻断就不改版本，每次只升一项并单独验证。
升级顺序是 Room → 35 区间内的 Compose → compileSdk 36（需要 AGP 8.10 以上与 platform 36）→ targetSdk 36 的设备回归 → AGP 9（需要 Gradle 9.1、Build Tools 36、KGP 2.2.10 以上，并迁移内置 Kotlin 与新 DSL，临时退出开关会在 AGP 10 移除）→ 最新 Compose（已要求 compileSdk 37 与 AGP 9.1）。
Room 2.8.5 的 AAR 元数据仍允许 minSdk 23、compileSdk 34、AGP 8.1.1，是唯一可以不动 SDK/AGP 就升级的一项；Room 2.7 起要求 Kotlin 2.0 语言版本并推荐 KSP2，schema 1/2/3 必须保留，否则已安装用户的迁移链断裂。
Kotlin 2.1.0 与 Gradle 8.11.1 是官方支持表之外的组合；推荐把 Kotlin 升到 2.1.21，并把 KSP 与 Compose 插件换成与 2.1.21 配对的版本。
另一条路是 Gradle 降到 8.10.2，并同步改 Wrapper 与镜像；不能只改其中一个版本，改完要跑完整门。
