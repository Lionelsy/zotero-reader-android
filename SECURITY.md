# 安全政策

## 支持范围

本项目尚未公开发布。公开发布后，预计只维护 **1.0.x 系列的最新构建**；不承诺 LTS、旧版本回移或固定修复时限。安全修复进入 `main` 后，是否回移由维护者决定。使用旧构建或自行修改的版本不在支持范围内。

CI 相关的边界：`.github/workflows/check.yml` 与 `release.yml` 以只读 `contents` 权限运行，不持有 keystore、签名密钥或 OAuth 凭据，也不发布 Release；`release.yml` 校验产物必须是 `*-unsigned.apk`。运行记录保存在 GitHub Actions 上，不在仓库里：仓库历史在 2026-12-06 做公开准备时压缩成了一个提交，压缩之前的提交和它们的 `check.yml` 运行记录（9 次，全部通过）不在仓库里，当前提交的结果以 GitHub Actions 为准；`release.yml` 没有任何运行记录（用 `gh run list --workflow check.yml` 与 `gh run list --workflow release.yml` 复核）。一次通过只说明那一次运行的结果，不要把“存在工作流”或“某个提交通过”当作“已通过安全验证”。

## 报告漏洞

**不要通过公开 issue、讨论区或 PR 披露安全问题。**

- 首选 GitHub 仓库的私密漏洞报告入口（**Security → Report a vulnerability**）。该入口在仓库公开后可用。
- 如果入口不可用，请通过仓库所有者的 GitHub 资料页所列联系方式私信维护者，并注明这是“安全报告”，不要附带真实凭据。
- 报告中请包含：受影响的版本或 commit、设备与 Android 版本、复现步骤或最小 PoC、影响描述、脱敏后的日志。不要附上真实 API Key、OAuth 令牌、Client Secret 或完整文库数据。
- 维护者会尽力确认并修复，但没有固定 SLA，也没有漏洞赏金承诺。修复发布前请勿公开细节。

## 在范围内的报告

- 凭据泄露到日志、崩溃记录、备份、外部存储或导出文件。
- TLS / 主机钉扎绕过，或把带 `Authorization` 的请求转发到非预期主机。
- OAuth `state`、PKCE `code_verifier`、回调校验或会话有效期可被绕过 / 重放。
- 笔记 WebView 逃逸、外部资源加载、脚本执行或本地文件读取。
- 路径穿越、`FileProvider` 越权、缓存目录越界写入。
- 绕过只读约束：任何能让应用写入、修改或删除 Zotero / OneDrive 数据的路径。
- 「检查更新」越过只读与匿名边界：向 GitHub 带上凭据、跟随重定向到其他主机，或让「打开发布页」打开本项目发布页以外的地址。

## 不在范围内

- 已 root 或解锁 Bootloader 的设备上，对应用私有目录的本地取证（应用层未使用 SQLCipher）。
- Zotero、Microsoft Graph / OneDrive 服务端自身的问题。
- GitHub 自身的问题；以及浏览器下载安装包、系统安装器安装这一段，它们的安全性由浏览器、系统安装器和发布签名负责。
- 社会工程、需要用户主动安装恶意软件或交出账号密码的攻击链。
- 不涉及安全影响的界面、文案、性能或兼容性问题（请走普通 issue 模板）。

## 密钥或凭据泄露的处理

1. **先撤销，再清理。** 不要先删除文件或改写历史而让凭据继续有效。
   - Zotero API Key：登录 <https://www.zotero.org/settings/keys> 撤销该 Key。
   - Microsoft 授权：在 Microsoft 账户的「应用与服务权限」页面移除本应用授权；必要时在 Azure Portal 删除对应应用注册。
2. 如果密钥、令牌或 keystore 已经提交或推送：一律视为已泄露。撤销后私密通知维护者，由维护者决定是否重写历史；force push 与历史重写只能由维护者执行。
3. 不要在 issue、PR、提交信息或日志中粘贴真实值；复现时使用合成数据。
4. Azure Application (Client) ID 是公开客户端标识，不是密钥；但仍不要把它与个人账号信息一起公开。
5. 调试证书与演练签名材料（包括 Docker 卷 `zoterood-android-debug-home` 中的 debug keystore）只用于本地安装，**不是正式发布凭据**，不得用于签名任何对外分发的包。

## 仓库禁止提交的内容

`*.jks`、`*.keystore`、`*.p12`、`*.pem`、`keystore.properties`、`local.properties`、`.env*`、`google-services.json`，以及真实 API Key、OAuth 令牌、Client Secret、PKCE verifier、`state` 和含个人信息的文库截图。若发现这些内容已进入仓库历史，按上面的泄露流程处理。
