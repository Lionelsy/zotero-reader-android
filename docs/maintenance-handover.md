# 维护与版本撤回交接

> **文档状态**：维护移交草稿。本文定义下一版本号、签名密钥、Entra 注册、问题分流、撤回/纠正版、依赖升级和真机矩阵的长期规则；它**不是发布授权**，也不构成法律意见。2026-12-05 按仓库当前状态核对了全文的事实性陈述（§0、§1.2、§2、§3.1、§5.1、§8.1、§10、附录 A），与现状不符的已经改正或删除；核对用的命令见附录 A。
> **适用版本**：`versionCode = 2`、`versionName = "1.0.1"`，唯一来源是根目录 `version.properties`（`version.properties:4-5`）。当前没有已发布版本、没有 tag、没有 GitHub Release。
> **当前交接状态**：**未交接**。仓库内没有 `CODEOWNERS`、`OWNERS` 或 `MAINTAINERS` 文件；本文所有需要具名人员的角色一律记为 **「待指定」**。本文沿用仓库既有称呼「维护者」，指最终决策角色；在具名前，任何「维护者确认」都表示尚未签收。
> **边界**：本文只写规则与现状。更新时没有运行 Docker/Gradle，没有接触真机/模拟器或真实账号，没有登录 Azure/Entra，没有执行 push、tag、Release、商店提交或任何签名操作。
> **临时默认（不构成发布授权）**：LICENSE 暂定 Apache-2.0；保留现有应用名与 `applicationId=io.github.lionelsy.zoteroreader`；首发渠道按 GitHub Releases 草稿准备，不推送不发布；隐私政策暂不部署公网 URL，应用内展示本地文本；OneDrive 继续使用用户自填 Azure Client ID，公共 Client ID 延期；正式 keystore 与演练证书都不在仓库内，由维护者保管；无真机/模拟器，设备项标记未覆盖；不提交 F-Droid/Play，不创建 tag。
> **依据**：`app/build.gradle.kts`、`build.gradle.kts`、`version.properties`、`keystore.properties.example`、`gradle/wrapper/gradle-wrapper.properties`、`.github/workflows/check.yml`、`.github/workflows/release.yml`、`.github/ISSUE_TEMPLATE/`、`.gitignore`、`docker-build.sh`、`README.md`、`CHANGELOG.md`、`SECURITY.md`、`CONTRIBUTING.md`、`docs/decisions.md`、`docs/releasing.md`、`docs/oauth-client-id.md`、`docs/device-matrix.md`、`docs/dependency-audit.md`、`docs/toolchain-next.md`、`docs/release/*`。

---

## 0. 交接摘要

| 领域 | 当前事实 | 责任角色 | 交接前必须关闭 |
|---|---|---|---|
| 下一版本号 | 当前候选 `1.0.1` / `versionCode 2`（`version.properties:4-5`），未发布；`1.0.0` / `1` 已作废。之后的版本号取决于首发怎么定 | **待指定**（版本签发） | 维护者签收 H-14；更新 §2.5 版本记录 |
| 正式签名 | 有可选的 `signingConfigs.release`（由根目录 `keystore.properties` 启用），但该文件不存在，`assembleRelease` 只产出未签名包；正式 keystore 与演练证书不在仓库内，由维护者保管；用 Docker 构建时签名路径未打通（`docs/releasing.md` §5.3 第 6 条） | **待指定**（主/备 keystore 保管人） | H-04；打通签名路径；完成 §3.4 交接演练 |
| Entra / OneDrive | 仅支持用户自填 Client ID；代码无内置 ID；公共 Client ID 延期 | **待指定**（Entra 所有者 / 自填支持负责人） | H-07；若启用公共 ID，完成 §4.3 全部门 |
| 问题分流 | 两份 issue 模板已存在；远端是 GitHub 上的仓库（可见性以 GitHub 设置为准），没有 issue；`release` 工作流没有运行记录 | **待指定**（问题分流负责人） | 仓库公开后创建标签与轮值 |
| 版本撤回/纠正版 | 尚无公开版本；规则见 §6 | **待指定**（发布事务 + 安全响应） | 指定撤回决策人；做一次桌面演练 |
| 依赖升级 | 手工巡检，无 Renovate/Dependabot 配置 | **待指定**（依赖升级负责人） | 确认 §7 节奏与升级窗口 |
| 真机矩阵 | `docs/device-matrix.md` 29 条用例（17 条脚本化 + 12 条手工回归）全部 `notCovered`；没有任何设备证据 | **待指定**（真机矩阵负责人） | H-09；补齐 §8.2 的发布门证据 |

> 这张表是交接的「未完成清单」。任何一行没有具名负责人和签收日期，就不能说交接完成。

---

## 1. 角色与交接基线

### 1.1 角色表

| 角色 | 当前承担人 | 主要职责 | 交接/兼任约束 |
|---|---|---|---|
| 项目维护者（最终决策 / 发布授权） | **待指定** | 签收 H-01～H-15；批准 push/tag/Release/撤回；决定改名、包名、渠道 | 发布授权不可默认下放 |
| 发布事务员 | **待指定** | 打 tag、创建/编辑 GitHub Release、上传资产、记录版本表 | 与发布授权人分离，或由第二人复核哈希/签名 |
| 正式 keystore 主保管人 | **待指定** | 保管 keystore、alias、口令；执行离线签名；维护备份 | 不得与备保管人为同一人 |
| 正式 keystore 备保管人 | **待指定** | 在主保管人不可用时接管；每季度参与恢复演练 | 不得与主保管人为同一人 |
| Entra 应用注册所有者（仅公共 Client ID） | **待指定** | 持有 Entra 应用、所有者/恢复方式、隐私 URL、滥用响应 | 不能依赖个人邮箱单点 |
| 自填 Client ID 文档/支持负责人 | **待指定** | 维护 README/PRIVACY/FAQ 的 Azure 注册流程与错误对照 | 每次发布前按门户走一遍 |
| 问题分流负责人 | **待指定** | 分级、打标、指派、关闭；维护 issue 看板 | 可与发布事务员分离 |
| 安全响应负责人 | **待指定** | 走私密漏洞渠道；协调修复、撤回、披露 | 不与普通 issue 分流混用 |
| 依赖升级负责人 | **待指定** | 月度依赖巡检、季度工具链评估、NOTICE 同步 | 发布冻结期内不得自行升级 |
| 真机矩阵负责人 | **待指定** | 维护设备池、执行/收集证据、更新矩阵 | 无设备时只能记 `notCovered` |
| Docker debug 卷保管人 | **待指定** | 保留 `zoterood-android-debug-home` 卷；迁移/交接 | 任何「清理 Docker」不得删该卷 |

> 同一人可以兼任多个角色，但 **主/备 keystore 保管人不得为同一人**；这是临时默认，正式规则由维护者签收。

### 1.2 事实基线（2026-12-05 核对）

下表每行都附了核对方法；状态会随修复和发布推进变化，照着执行时若与现状不符，以重新核对的结果为准并回头更新本表。

| 项 | 值 | 依据 |
|---|---|---|
| 包名 / namespace | `io.github.lionelsy.zoteroreader`（2026-12-04 由改名前的包名变更，D-16） | `app/build.gradle.kts:73,77`；`docs/decisions.md` 的 D-16 |
| 版本 | `versionCode = 2`、`versionName = "1.0.1"`，未发布；唯一来源是根目录 `version.properties` | `version.properties:4-5`；`app/build.gradle.kts:17-33` 读取并校验 |
| SDK | `minSdk 26`、`compileSdk 35`、`targetSdk 35` | `app/build.gradle.kts:74,78-79` |
| release 签名 | 可选的 `signingConfigs.release`：根目录 `keystore.properties` 存在且四个键齐全时才注册；该文件当前不存在，release 产物未签名 | `app/build.gradle.kts:35-70,86-102`；`ls keystore.properties` 报不存在 |
| 演练证书 | **不在仓库内**，由维护者保管，需要时由维护者提供；本文不记录它的路径。正式 keystore 同样不在仓库内 | 仓库目录内（排除 `.git/`、`app/build/`、`.gradle/`、`.kotlin/`）`find` 不到 `*.jks`、`*.keystore`、`*.p12`、`keystore.properties`；`.gitignore:29-33` |
| OneDrive OAuth | 自填 Client ID；无内置默认值；回调 `zoterood://oauth/callback`；scope `Files.Read User.Read offline_access` | `domain/Contracts.kt:114-123`（`domain/`、`data/` 相对于 `app/src/main/java/io/github/lionelsy/zoteroreader/`）；`data/prefs/AppPreferences.kt:731`；`docs/oauth-client-id.md:13-14` |
| 配置备份 | 设置页可导出/导入凭据与偏好；文库、阅读进度、PDF、SAF 授权不在备份里；改名前的包导出的备份不能导入 | `data/backup/ConfigBackup.kt:40,176,193,373-374`；`docs/releasing.md` §1.1、§7 |
| 发布渠道 | 仅准备 GitHub Releases 草稿；不提交 F-Droid/Play | `docs/decisions.md` 的 D-03、D-08；`docs/release/channel-preflight.md` 文首状态 |
| Git | `main`，与 `origin/main` 一致；2026-12-06 做公开准备时把历史压缩成一个提交（更早的提交只留在本地的 `archive/*` 分支）；远端是 GitHub 上的仓库 `Lionelsy/zotero-reader-android`（压缩时仍是私有的，可见性以 GitHub 设置为准）；无 tag、无 GitHub Release；工作区是否有未提交修改以核对时为准 | `git branch --show-current`、`git rev-parse HEAD`、`git remote -v`、`git ls-remote --tags origin`（空）、`gh repo view Lionelsy/zotero-reader-android --json visibility`（2026-12-06 压缩时为 `PRIVATE`，之后以 GitHub 设置为准）、`gh release list --repo Lionelsy/zotero-reader-android`（空）、`git status --porcelain` |
| CI | 历史压缩之前（2026-12-04 至 2026-12-06）`check` 工作流 9 次运行全部通过，那些提交与运行记录不在压缩后的仓库里；当前提交以 GitHub Actions 上的结果为准。`release` 工作流没有运行记录 | `gh run list --repo Lionelsy/zotero-reader-android --limit 20`；`.github/workflows/check.yml:61-62`；`.github/workflows/release.yml:79-80` |
| 设备 | 29 条矩阵用例全部 `notCovered`（17 条脚本化 + 12 条手工回归）；没有任何设备证据 | `docs/device-matrix.md:22` |
| 测试现状 | 测试数量随修复变化，本文不记录数字，以 CI 结果与本地门禁报告为准；`app/src/androidTest/` 有 3 个测试类，从未在设备上执行 | `.github/workflows/check.yml:62`；`CHANGELOG.md`；`find app/src/androidTest -name '*.kt'` |
| 许可/隐私 | `LICENSE` 文件为 Apache-2.0 文本（最终授权仍待 H-01）；隐私文本在应用内，未部署公网 URL | `LICENSE:2`；`docs/decisions.md` 的 D-01、D-04 |

> `dist/` 是本地目录（`.gitignore:4`），截至 2026-12-05 里面没有暂存的 APK 与 NOTICE（旧的已移走）。交接时里面有什么以 `dist/MANIFEST.md` 为准，规则见 `docs/releasing.md` §4.3。

### 1.3 交接包

交接时至少移交以下内容；**密钥、口令、token 不进入交接包**，按 §3 单独交接：

1. 源码与构建入口：`app/`、`gradle/`、`build.gradle.kts`、`settings.gradle.kts`、`docker-build.sh`、`docker/`、`.github/`。
2. 版本文档：`CHANGELOG.md`、`docs/releasing.md`、本文、`docs/release/candidate-freeze.md`、`docs/release/signature-record.md`、`docs/release/reproducibility.md`、`docs/release/packaging-check.md`、`docs/release/upgrade-plan.md`、`docs/release/channel-preflight.md`。
3. 运行与合规文档：`README.md`、`PRIVACY.md`、`SECURITY.md`、`CONTRIBUTING.md`、`NOTICE`、`docs/decisions.md`、`docs/dependency-audit.md`、`docs/device-matrix.md`、`docs/toolchain-next.md`。
4. 产物与记录：`dist/` 中的 APK、`MANIFEST.md`、SHA-256、签名/校验输出（如有）；截至 2026-12-05 `dist/` 里没有暂存的 APK 与 NOTICE，交接时有什么以 `dist/MANIFEST.md` 为准。`app/build/` 只作为本机构建缓存，不作为交接凭据。
5. 发布记录：版本表、tag、Release URL、CI run URL、issue 看板导出；当前没有 tag 与 Release，必须在首次发布后补齐；`check` 工作流的 run URL 用 `gh run list --repo Lionelsy/zotero-reader-android` 取。
6. 未决事项：`docs/decisions.md` 的 H-01～H-15、本文 §10、`docs/release/candidate-freeze.md` 的 H-1～H-11。

---

## 2. 下一版本号与 versionCode 规则

### 2.1 当前值与首发目标

当前没有已发布版本。当前候选是 `1.0.1` / `versionCode 2`；`1.0.0` / `1` 从未离开本机、已作废，不得再分配：

| versionName | versionCode | tag | 渠道 | 状态 |
|---|---|---|---|---|
| `1.0.1` | `2` | `v1.0.1`（尚未创建） | GitHub Releases（草稿，计划） | 未发布（当前候选） |
| `1.0.0` | `1` | — | — | 作废，不得再分配 |

`1.0.1` 相对 1.0.0 快照含功能新增与 `applicationId` 变更，是否按版本语义改名由 H-14 决定（`docs/releasing.md` §2.2）；改名必须同步 `version.properties`、§2.5 与 `CHANGELOG.md`。

「离开本机」包括：上传到 GitHub draft/pre-release/release、发给测试者、上传商店、公开下载。只放在本机 `dist/` 且未分发的演练包不算；包名必须带 `-rehearsal` 或 `-local`。

### 2.2 下一版本号

| 版本类型 | versionName | versionCode | 适用条件 |
|---|---|---|---|
| 当前候选 | `1.0.1` | `2` | 未发布；`1.0.0` / `1` 已作废，不得再分配 |
| 向后兼容的修复 / 纠正版 | 递增 PATCH | 所有曾离开本机的构建中最大的 `versionCode` + 1 | 向后兼容修复、安全修复、撤回后的纠正版 |
| 向后兼容的功能新增 | 递增 MINOR | 同上 | 新功能 |
| 不兼容变更 | 递增 MAJOR | 同上 | 数据库破坏性迁移、`applicationId` 变更、权限/隐私模型变更等 |

**通用公式**：下一个 `versionCode` = 所有曾离开本机的构建中最大的 `versionCode` + 1。上表只是版本语义的建议；实际值以 §2.5 版本记录和 `version.properties` 为准。

### 2.3 强制规则

1. **唯一来源**：根目录 `version.properties` 是版本号唯一来源（`app/build.gradle.kts:17-33` 读取并校验）；不得在 `AndroidManifest.xml`、`strings.xml`、README 或 CI 另写一份。需要展示时读 `BuildConfig.VERSION_NAME` / `VERSION_CODE`（`docs/releasing.md` §2.1）。
2. **只增不减**：`versionCode` 是正整数，从 1 开始，只增不减；永不复用、永不回退、永不为两个不同内容的 APK 使用同一个 `versionCode`（`docs/releasing.md` §2.3）。
3. **每个外发构建唯一**：每产生一个离开本机的构建（含 GitHub draft 附件、pre-release、正式 release、发给测试者的包），`versionCode` 至少 +1（`docs/releasing.md` §2.3）。
4. **本地演练不占号**：未上传、未分发的本地演练构建不占用版本号，但文件名必须含 `-rehearsal` 或 `-local`，且不得外发（`docs/releasing.md` §2.3）。
5. **不自动递增**：CI 不会自动改版本号；递增必须和代码变更在同一个提交里完成（`docs/releasing.md` §2.3）。
6. **已发布不可回改**：已发布版本不得回改字段；发现错误只能发新版本（`docs/releasing.md` §2.4）。
7. **versionName 语义**：`MAJOR.MINOR.PATCH`，纯 ASCII；预发布可带 `-alpha.N`、`-beta.N`、`-rc.N`，正式稳定版不得带后缀（`docs/releasing.md` §2.2）。
8. **tag 与 versionName 全等**：tag 为 `v` + `versionName`，去掉 `v` 后必须逐字符相等；`.github/workflows/release.yml:54-69` 会失败关闭校验。预发布 tag `v1.0.0-rc.1` 只能对应 `versionName = "1.0.0-rc.1"`，不能对应 `1.0.0`。
9. **annotated tag**：`git tag -a vX.Y.Z -m "X.Y.Z (versionCode N)" <RC_SHA>`；tag 必须指向实际产出签名 APK 的提交（`docs/releasing.md` §3.2）。
10. **已推送 tag 不可移动/删除**：tag 一经推送视为已发布；构建错误时递增 PATCH 与 `versionCode`，打新 tag，不覆盖旧 tag（`docs/releasing.md` §3.2）。

### 2.4 当前候选仍待决定的版本事项

候选名与 `versionName` 现在一致（都是 `1.0.1`），此前“候选叫 `1.0.0-rc1`、`versionName` 却是 `1.0.0`”的命名冲突已不存在。仍待维护者决定的是：

- `1.0.1` 相对从未发布的 `1.0.0` 快照包含 `applicationId` 变更与功能新增，要不要按 §2.2 的版本语义改名（H-14）。
- 仓库是否公开、何时公开（H-08）。2026-12-06 仓库主人决定由本人转公开，历史已为此压缩成一个提交。

两者决定前不得推任何 `v*` tag（`docs/releasing.md` §3）。

### 2.5 版本记录

本表是发布记录的唯一清单；没有表行、没有 tag、没有签名指纹的版本，不得对外称为「已发布」。它必须与 `docs/releasing.md` §2.5 保持一致。

| versionName | versionCode | 日期 | 提交 SHA | tag | 渠道 | 状态 | 备注 |
|---|---|---|---|---|---|---|---|
| `1.0.0` | `1` | — | — | — | — | 作废 | 从未发布；`versionCode 1` 不得再分配 |
| `1.0.1` | `2` | 未定 | 未冻结 | 无 | GitHub Releases（草稿，计划） | 未发布 | 当前候选 |

状态取值：`草稿` / `预发布` / `已发布` / `已撤回` / `已被替代`。每次递增在同一提交内完成：改 `version.properties`、追加本表、更新 `CHANGELOG.md`、跑完整门禁、再打 tag、签名并记录 APK SHA-256（`docs/releasing.md` §2.4）。

### 2.6 支持窗口

公开发布后预计只维护 **1.0.x 系列的最新构建**；不承诺 LTS、旧版本回移或固定修复时限（`SECURITY.md`）。安全修复进入 `main` 后是否回移由维护者决定；旧构建和自行修改的版本不在支持范围内。

---

## 3. 正式 keystore 保管与交接

### 3.1 当前状态

- 仓库有可选的 `signingConfigs.release`（由根目录 `keystore.properties` 启用，`app/build.gradle.kts:35-70,86-102`），但该文件不存在，所以 `assembleRelease` 只产出未签名 APK，不能安装、不能分发。用 Docker 构建时，仓库外的 keystore 在容器里不可见，签名路径尚未打通（`docs/releasing.md` §5.3 第 6 条）。
- 演练证书是**临时演练证书**，不在仓库内，由维护者保管；它不是正式发布证书，不得上传 Release、不得分发给用户、不得作为正式升级链基线（`docs/releasing.md` §5.2；此前用它的签名记录见 `docs/release/signature-record.md`）。
- 正式 keystore、alias、store/key 口令、有效期、保管人、离线备份、是否启用 v3/Play App Signing 均未提供（H-04；`docs/decisions.md`）。

### 3.2 正式 keystore 登记表（交接时必须填满）

| 字段 | 值 |
|---|---|
| keystore 文件名 / 文件 SHA-256 | 待填写 |
| alias | 待填写 |
| store 口令保管人 / 备份方式 | 待填写（只记录保管人，不记录口令） |
| key 口令保管人 / 备份方式 | 待填写（只记录保管人，不记录口令） |
| 密钥算法 / 长度 | 待填写（建议 RSA 4096 或更强，由维护者确认） |
| 证书 DN | 待填写 |
| 证书 SHA-256 指纹 | 待填写 |
| 有效期起止 | 待填写（必须覆盖预期支持期） |
| 主保管人 / 备保管人 | 待指定 / 待指定 |
| 离线备份 1 位置 / 校验日期 | 待填写 |
| 离线备份 2 位置 / 校验日期 | 待填写（至少一份异地） |
| 是否启用 v3 / Play App Signing | 待填写 |
| 最近一次签名验证日期 / 证据路径 | 待填写 |

### 3.3 保管规则

1. keystore 与口令放在**仓库外**；仓库只提交读取逻辑，不提交密钥材料（`docs/releasing.md` §5.3「边界」）。
2. 通过已 gitignore 的 `keystore.properties` 注入（没有环境变量入口）；文件不存在时产出未签名包，文件存在但四个键不全或 `storeFile` 不存在时构建必须**失败关闭**，不得回退到 debug 或演练证书（`app/build.gradle.kts:52-70`；`docs/releasing.md` §5.3）。
3. **CI 不得签名**：`release.yml` 以只读 `contents` 运行，不加载 keystore、不引用签名 secret；出现已签名 APK 会失败（`.github/workflows/release.yml:5-9,17-19,100-106`）。正式签名是维护者的离线步骤，不要把密钥放进 Actions secrets。
4. 至少两份离线备份，至少一份异地；每季度在干净机器上做一次恢复验证，确认 alias、口令、证书指纹一致。
5. keystore 文件与口令分开保管；口令通过密码管理器或密封信封交接，不通过 issue、PR、聊天记录、日志或 release notes 传递。
6. 正式证书一旦用于公开发布，不能更换；Android 以证书识别应用身份，丢失即无法再发布同包名更新（`docs/releasing.md` §5.3「边界」）。
7. 签名机应专用、离线或最小联网；签名前后核对 APK SHA-256、证书指纹和包元数据。

### 3.4 交接步骤

以下为流程模板；**尚未执行**过任何 keytool/apksigner 操作。

1. 确认交接范围：keystore、alias、两套口令、备份位置、证书指纹、有效期、是否 Play App Signing。
2. 主保管人在隔离环境用 `keytool -list -v` 读取 alias 与证书指纹，和既有签名记录逐项比对。
3. 用该 keystore 签一个**退役测试包**（不是发布包），执行 `apksigner verify --verbose --print-certs`，确认 `Verifies`、签名者 DN、证书 SHA-256 与登记表一致。
4. 在干净机器上从离线备份恢复一次，重复第 2～3 步；确认备份可用，而不是只确认文件存在。
5. 更新证书/产物记录：证书 SHA-256、DN、有效期、alias、`versionName`/`versionCode`、APK SHA-256、构建提交 SHA、构建命令、构建人/日期（`docs/releasing.md` §5.5）。
6. 通过密码管理器把口令转给备保管人；keystore 文件用独立渠道传递；两者不同时出现在同一消息中。
7. 备保管人独立完成一次签名验证，签字确认。
8. 撤销旧保管人不再需要的访问权限；如口令曾共享，交接后立即轮换。
9. 记录交接日期、见证人、设备、命令、退出码、证书指纹；把记录放入 `docs/release/signature-record.md` 或新的正式签名记录。
10. 交接完成后，旧保管人保留只读的登记信息，不再持有可用口令。

### 3.5 验证命令模板（未执行）

```bash
# 在装有 JDK / Android SDK 的环境，或把 keystore 只读挂载进构建容器后执行；模板未执行。尖括号里是占位符，keystore 不在仓库内，路径由维护者提供。
keytool -list -v -keystore <keystore 路径> -alias <alias>
apksigner sign --ks <keystore 路径> --ks-key-alias <alias> \
  --ks-pass env:RELEASE_STORE_PASS --key-pass env:RELEASE_KEY_PASS \
  --out <输出目录>/release-test.apk <未签名 APK 路径>
apksigner verify --verbose --print-certs <输出目录>/release-test.apk
shasum -a 256 <输出目录>/release-test.apk
```

口令只从环境变量或交互输入读取；不得写入命令行历史、脚本、仓库或日志。

### 3.6 丢失、泄露与轮换

- **丢失**：没有正式证书就无法再发布同包名更新；只能启用 Play App Signing 的恢复流程（若已启用），或更换 `applicationId` 重新发布，并告知用户需要卸载重装、本地数据会丢失。
- **泄露**：视为攻击者可以签发被 Android 信任的更新。立即停止所有发布、启动安全响应、保留证据、通知用户；若已启用 Play App Signing，按 Google 的密钥轮换流程处理；若未启用，通常只能更换 `applicationId` 并重新建立应用身份。不要生成一把新 keystore 继续使用同一 `applicationId` 发布。
- **演练证书丢失**：只影响下一次签名演练，由维护者在仓库外重建即可；重建后旧演练包无法覆盖安装，这是预期行为（`docs/releasing.md` §5.2）。

### 3.7 Docker debug 签名卷

`zoterood-android-debug-home` 保存现有 debug 签名私钥；删除会让之后所有 debug 包换证书，连 debug 增量更新也必须先卸载（`docker-build.sh:7-11,61,67-72`）。任何「清理 Docker」操作都不得删除该卷；交接时必须把卷的保留/迁移写入清单（H-11；`docs/decisions.md`）。

---

## 4. Entra 注册所有者与公共 Client ID

### 4.1 当前状态

- 当前继续使用**用户自填 Azure Client ID**；代码中没有内置 Client ID、没有默认值，Client ID 是 OneDrive 登录路径的必填输入（`docs/oauth-client-id.md:13-14`；`data/prefs/AppPreferences.kt:731`）。
- 回调固定为 `zoterood://oauth/callback`（`domain/Contracts.kt:114-117`）；scope 固定为 `Files.Read User.Read offline_access`（`domain/Contracts.kt:123`），授权端点固定面向个人 Microsoft 账户（`domain/Contracts.kt:118`）。
- 公共 Client ID / Entra 注册延期；是否申请、所有者、回调 URI、租户范围均未决定（H-07；`docs/decisions.md`；`docs/oauth-client-id.md:317-329`）。

### 4.2 角色

| 场景 | 角色 | 当前承担人 | 职责 |
|---|---|---|---|
| 长期自填（当前默认） | 自填 Client ID 文档/支持负责人 | **待指定** | 维护 README/PRIVACY/FAQ；每次发布前按门户走一遍；跟踪 `invalid_client`、`AADSTS50011`、账户类型等 Top 失败原因 |
| 启用公共 Client ID | Entra 应用注册所有者 | **待指定** | 持有 Entra 应用、租户、所有者/恢复方式、隐私 URL、滥用监控与撤销预案 |
| 启用公共 Client ID | 备所有者 | **待指定** | 在主所有者不可用时接管；参与恢复演练 |

### 4.3 公共 Client ID 的启用条件（全部满足才可落地）

1. **H-07 已签收**：明确选择公共 ID，而不是长期自填；写明所有者、回调 URI、租户范围（`docs/oauth-client-id.md:325`）。
2. **H-02 已解决**：同意页显示名不使用 Zotero/Microsoft 商标，或已取得书面许可；改名方案定稿（`docs/decisions.md`）。（2026-12-06：仓库主人决定不改名、不申请书面许可，按这一条的口径没有满足，见 §10。）
3. **H-03 已解决**：隐私政策最终文本、公网 URL、支持联系人可公开访问（`docs/decisions.md`）。
4. **H-05 已解决**：`applicationId`、OAuth scheme、Debug/正式包共存方案稳定；改包名会同时改变回调归属（`docs/decisions.md`）。
5. **代码支持内置默认 + 用户覆盖**：当前代码只读偏好、没有「内置默认 + 用户覆盖」分支（`docs/oauth-client-id.md:34,104-111`）；必须先定义优先级并保持 Client ID 变化的会话失效语义。
6. **不硬编码未授权 ID**：在维护者明确授权前，代码、资源、文档示例中不得写入真实可用的公共 Client ID（`docs/oauth-client-id.md:363`）。
7. **Entra 参数正确**：应用注册为 `Personal Microsoft accounts only`；平台 `Mobile and desktop applications`；重定向 URI 精确为 `zoterood://oauth/callback`；不创建客户端密码/证书；不开启隐式授权、设备码或 ROPC（`docs/oauth-client-id.md:336-338`）。
8. **最小权限**：Microsoft Graph 委托权限仅为 `Files.Read`、`User.Read`；`offline_access` 为 OIDC scope；无应用程序权限、无管理员同意（`docs/oauth-client-id.md:338`）。
9. **所有者连续性**：使用组织账号/Entra 目录持有应用，至少两名可恢复所有者、MFA、账号恢复方式；记录租户 ID、应用 object ID、Client ID、创建日期（`docs/oauth-client-id.md:333-335`）。
10. **滥用与撤销预案**：公共 ID 会出现在每个 APK 中，任何人都能提取复用；没有 secret 可轮换，出问题只能删除/重建应用并让所有用户重新授权；必须有监控、限流评估、事件响应与负责人（`docs/oauth-client-id.md:45,342`）。
11. **真实账号验证**：至少一轮真机 + 真实个人 MSA 的登录、同意、拒绝、撤销授权、删除应用注册、工作/学校账号失败提示（`docs/oauth-client-id.md:346`；H-09）。
12. **商店可测试性（若未来提交商店）**：审核员能完成登录，或提供可执行的测试说明；不能要求审核员自行注册 Azure 应用（`docs/oauth-client-id.md:344`）。
13. **法律/条款**：Microsoft API Terms、Microsoft 品牌、Zotero 商标、非官方声明与 H-02/H-10 一致（`docs/oauth-client-id.md:345`）。

### 4.4 公共 ID 交接记录

启用公共 ID 时，交接记录至少包含：

- Entra 租户 ID、应用 object ID、Application (client) ID；
- 应用显示名、支持的个人账户类型、重定向 URI；
- 所有者/备所有者、MFA 与恢复方式；
- Graph 委托权限与管理员同意状态；
- 隐私政策 URL、服务条款、支持联系人；
- 发布者验证状态（verified publisher 或「未验证应用」说明）；
- 滥用监控、撤销/重建预案、最近一次真实账号验证日期；
- 代码中默认值的引入版本、旧默认值失效记录。

### 4.5 公共 ID 变更与撤回

- 内置默认值上线或更换时，旧会话必须按 `docs/oauth-client-id.md:235-301` 的规则失效；用户自填的 ID 不得被覆盖（`docs/oauth-client-id.md:343`）。
- 删除/重建应用注册会使所有使用该 Client ID 的设备无法刷新或重新登录；已签发的 access token 到期后失效（`docs/oauth-client-id.md:230`）。
- 发布说明必须写明「换默认 ID 会导致重新登录」；升级测试要覆盖自填用户保留原 ID（`docs/oauth-client-id.md:343`）。
- 不得把 Client ID 描述为 secret，也不得声称「仅凭 Client ID 就能访问 OneDrive」（`docs/oauth-client-id.md:364`）。

### 4.6 长期自填的维护清单

1. 每次发布前按 Microsoft 门户实际走一遍注册流程，菜单改名时更新 README/PRIVACY/SECURITY（`docs/oauth-client-id.md:352`）。
2. 错误提示可诊断：`invalid_client`、`AADSTS50011`、账户类型不支持、浏览器不回跳；不把原始 OAuth 错误码直接暴露给普通用户（`docs/oauth-client-id.md:353`）。
3. 不宣称「开箱即用」；明确写出需要 Azure 注册和约 5–10 分钟（`docs/oauth-client-id.md:354`）。
4. 把 Top 3 失败原因写进 FAQ；保留 `zoterood://oauth/callback` 一键复制（`docs/oauth-client-id.md:355`；`ui/settings/SettingsScreen.kt` 中 `onCopyFeedback("已复制回调地址：…")`）。
5. 撤销路径清晰：退出登录只删本地令牌；真正撤销要去 Microsoft 账号页或删除应用注册（`docs/oauth-client-id.md:356`）。

---

## 5. 问题分流

### 5.1 渠道与前提

- 缺陷和功能建议使用 `.github/ISSUE_TEMPLATE/bug_report.yml` 与 `feature_request.yml`；模板已要求版本、设备、安装来源、复现步骤、脱敏日志和「已搜索现有 issue」确认。
- **安全漏洞不走公开 issue**：按 `SECURITY.md`，使用 GitHub 私密漏洞报告入口（仓库公开后可用），或通过仓库所有者资料页联系方式私信；不要公开细节、不要附真实凭据。
- 远端已配置，指向 GitHub 上的仓库（可见性以 GitHub 设置为准），没有 issue（`git remote -v`；`gh issue list --repo Lionelsy/zotero-reader-android --state all` 为空）。仓库是否公开、何时公开由 H-08 决定；公开之前，本节流程只在协作者范围内适用。

### 5.2 分级

| 级别 | 判定 | 示例 | 处置 |
|---|---|---|---|
| P0 | 安全、数据丢失、所有用户无法启动/同步/安装，或发布链被污染 | 凭据泄露；只读约束被绕过；启动即崩溃；正式签名包无法安装；恶意更新 | 立即停止发布/撤回；安全响应负责人介入；优先修复；单独发纠正版 |
| P1 | 核心流程被阻断且无绕行 | OneDrive 登录全部失败；Zotero 同步不可用；PDF 无法打开；升级后数据丢失 | 当个发布周期内修复；必要时提前发 PATCH |
| P2 | 功能降级但有绕行 | 某类附件匹配失败；折叠屏布局错位；缓存清理异常但有手动绕行 | 排入下一个 PATCH/MINOR |
| P3 | 文案、外观、文档、建议 | 错别字；图标间距；文档步骤过期 | 合并处理或下一个 MINOR |

严重度由分流负责人初判，安全响应负责人对 P0 安全项有最终分类权。不得因为「没有设备」把 P0/P1 降级；只能标 `needs-device` 并保留级别。

### 5.3 区域与路由

| 区域 | 典型问题 | 责任角色 | 当前承担人 |
|---|---|---|---|
| Zotero 同步 | API Key、只读 GET、增量/全量同步、collection/标签/笔记 | 同步负责人 | **待指定** |
| OneDrive 登录/下载 | OAuth、PKCE、回调、Graph 下载、Client ID | 认证/OneDrive 负责人 | **待指定** |
| 本地文件夹 / SAF | 目录授权、持久权限、缓存路径 | 存储/SAF 负责人 | **待指定** |
| PDF 阅读器 / 笔记 | 渲染、页码、分屏、批注、夜间模式 | 阅读器负责人 | **待指定** |
| 界面 / 折叠屏 / 无障碍 | 三栏布局、旋转、TalkBack、字体缩放、IME | UI/无障碍负责人 | **待指定** |
| 构建 / 安装 / 发布 | Gradle、Docker、签名、升级、Release | 发布工程负责人 | **待指定** |
| 安全 | 凭据、TLS/钉扎、WebView、路径穿越、只读绕过 | 安全响应负责人 | **待指定** |
| 文档 / 隐私 | README、PRIVACY、SECURITY、FAQ、商店文案 | 文档/隐私负责人 | **待指定** |

### 5.4 建议标签

仓库目前只有 GitHub 的默认标签（`bug`、`enhancement`、`documentation`、`duplicate` 等，`gh label list`）。开始分流时创建下面这些项目标签；除注明“已有”的外都尚不存在：

- 类型：`bug`（已有）、`enhancement`（已有）、`security`（仅用于非敏感的安全流程指引，不用于公开漏洞细节）、`docs`。
- 状态：`needs-info`、`needs-repro`、`needs-device`、`needs-account`、`needs-human`、`blocked`、`duplicate`、`not-planned`、`fixed-in-unreleased`。
- 版本：`affects-1.0.x`、`regression`、`release-blocker`。
- 区域：`area:sync`、`area:onedrive`、`area:saf`、`area:pdf`、`area:ui`、`area:build`、`area:security`、`area:docs`。

### 5.5 分流流程

1. **收取**：确认模板完整；缺版本、设备、安装来源、复现步骤的，打 `needs-info` 并给出所需字段。
2. **脱敏**：先检查是否含 API Key、token、PKCE verifier、`state`、邮箱、完整文库内容、本地绝对路径；发现即删除/隐藏，必要时按安全事件处理（`SECURITY.md`）。
3. **判级**：按 §5.2 定 P0～P3；安全项转私密渠道，不在公开 issue 讨论细节。
4. **复现**：优先用 JVM 测试或合成数据复现；需要真实账号/设备的，打 `needs-account` / `needs-device`，不得把未复现写成已确认。
5. **指派**：按 §5.3 路由；跨区域问题由分流负责人指定主责，其他角色协办。
6. **关联版本**：记录 `versionName`/`versionCode`、commit、APK SHA-256；回归问题加 `regression`。
7. **修复与验证**：修复必须带测试；不得删除测试、加 `@Ignore`、放宽断言或跳过失败用例（`CONTRIBUTING.md`）。
8. **关闭**：写明修复版本/commit、验证命令与未覆盖项；未发布修复标 `fixed-in-unreleased`，发布后改为已修复。

### 5.6 响应目标（临时默认，不构成 SLA）

| 级别 | 首次响应目标 | 说明 |
|---|---|---|
| P0 | 尽快，优先于其他工作 | 安全/数据丢失/发布链问题；没有固定 SLA（`SECURITY.md`） |
| P1 | 3 个工作日内初判 | 核心流程阻断 |
| P2 | 7 个工作日内初判 | 有绕行 |
| P3 | 尽力而为 | 文案/建议 |

「首次响应」只表示已有人查看并分级，不表示已修复或承诺修复时间。

### 5.7 隐私与证据纪律

- 不要求用户提供真实 Zotero API Key、OneDrive token、Client Secret、PKCE verifier 或 `state`；复现用合成值。
- 日志先脱敏；截图只保留账号显示名或后 4 位；不记录完整文库内容与本地绝对路径。
- 安全报告按 `SECURITY.md` 的私密渠道处理；修复发布前不公开细节。
- 若发现真实密钥/令牌/keystore 进入仓库或日志：立即停止、撤销/轮换、移除，并通知维护者（`SECURITY.md`）。

---

## 6. 版本撤回与纠正版流程

### 6.1 定义

- **撤回（withdraw）**：停止继续向新用户提供某个有问题的构建；保留 tag 和审计记录，在 Release 页面加警告，必要时删除/替换问题资产。
- **纠正版（corrective release）**：用新的 `versionName`/`versionCode`/tag 发布修复；这是 Android 上唯一能覆盖已安装用户的路径。
- **回滚（rollback）**：只适用于内部构建、草稿或服务端配置；**不能**把已安装到用户设备上的 APK 降级。`adb install -r -d` 不是用户支持方案（`docs/releasing.md` §6.1、§7.3）。

### 6.2 决策矩阵

| 情况 | 处置 | 版本动作 |
|---|---|---|
| 问题只在本地演练包 | 丢弃重建；不对外说明 | 不占版本号；文件名保持 `-rehearsal` |
| 问题在 GitHub **draft** 资产 | 删除/替换 draft 资产；修正说明 | 若资产已上传（离开本机），新构建必须用更大的 `versionCode`；不得复用 |
| 已发布，P2/P3 且有绕行 | 保留 Release，加「已知问题」；在下一个 PATCH/MINOR 修复 | 递增 PATCH |
| 已发布，P1 核心流程阻断 | 评估是否撤回；准备 PATCH | 递增 PATCH |
| 已发布，P0 安全/数据丢失/启动崩溃 | **立即撤回**；安全响应；发纠正版 | 递增 PATCH；必要时更换签名身份或 Client ID |
| 版本号/tag/说明写错 | 不移动/删除已推送 tag；发新版本纠正 | 递增 PATCH 与 `versionCode` |
| 正式 keystore 丢失/泄露 | 停止发布；按 §3.6 处理 | 可能更换 `applicationId`，不能同包名续发 |
| 公共 Client ID 被滥用/删除 | 删除/重建 Entra 应用；换默认 ID 或回到自填 | 新默认值会使用户重新登录；发布新版本 |

### 6.3 已发布版本的撤回步骤

1. **冻结**：暂停所有待执行的发布动作；记录事件编号、受影响 `versionName`/`versionCode`、APK SHA-256、tag、Release URL、发现时间、报告人。
2. **定级**：安全响应负责人确认是否 P0；确认影响范围（是否所有用户、是否数据丢失、是否可远程利用）。
3. **止血**：在 Release 页面顶部加醒目警告，说明受影响版本、风险和替代版本；视情况把 Release 标记为 pre-release。是否删除 Release 或资产由维护者按当时 GitHub 能力授权执行；**不要移动或删除已推送的 tag**。
4. **保留证据**：删除资产前先保存 APK、SHA-256、签名指纹和下载记录；不要为了「清理」丢失审计链。
5. **修复**：在 `main` 或热修分支修复；补回归测试；跑完整门禁（`testDebugUnitTest`、`lintRelease`、`assembleRelease`）并记录命令/退出码。
6. **发纠正版**：递增 PATCH 与 `versionCode`；更新 `CHANGELOG.md` 和 §2.5 版本记录；用正式 keystore 离线签名；执行 `apksigner`/`aapt`/`apkanalyzer`/`zipalign` 检查；打新 tag；发布新 Release，并在旧 Release 页面链接到纠正版。
7. **通知**：在旧 Release、README/FAQ 和 issue 模板提示中写明「请升级到 X.Y.Z；不要使用 Y.Y.Y」。不要建议用户清除应用数据或强制降级。
8. **复核**：从 Release 页面重新下载纠正版，核对 SHA-256、证书指纹、包名、版本；记录 Release URL 与时间。
9. **复盘**：记录根因、漏检环节、测试/设备缺口、修复与防再发措施；更新本文和相关发布文档。

### 6.4 纠正版规则

- **必须递增 `versionCode`**：即使只改一行文案，只要新 APK 离开本机，就不得复用旧 `versionCode`。
- **必须打新 tag**：`v` + 新 `versionName`；不覆盖旧 tag。
- **必须写清旧版本状态**：旧版本标 `已撤回` 或 `已被替代`，不要从版本表删除。
- **必须保留同签名**：纠正版必须用同一正式 keystore/alias 签名，否则用户无法原位升级；若签名身份已不可用，按 §3.6 处理并明确告知用户需要卸载重装、数据会丢失。
- **数据库修复只能向前**：不得启用 `fallbackToDestructiveMigration`；必须新增并测试 Room 迁移（`CONTRIBUTING.md`；`docs/release/upgrade-plan.md` §1）。
- **不得静默替换资产**：同一个 Release 下的 APK 内容变化会让已下载用户和校验和失效；必须发新版本。

### 6.5 特殊事件

- **签名密钥泄露**：见 §3.6。不要用新 keystore 覆盖同一 `applicationId`；Android 会拒绝安装。
- **公共 Client ID 滥用**：删除/重建 Entra 应用，换默认 Client ID 或回到自填；所有用户需要重新授权；发布说明写清（`docs/oauth-client-id.md:230,342`）。
- **未来 Play 分阶段发布**：若日后启用 Play，先在 Play Console 暂停 rollout，阻止更多设备收到问题版本；已安装设备仍无法远程降级，必须发纠正版。当前不提交 Play，此项仅为未来预案。
- **依赖 0-day**：按 §7 的紧急升级流程处理；若无法在短时间内修复，评估撤回受影响版本并发布缓解说明。
- **隐私/数据事件**：按 `SECURITY.md` 和适用法律处理；保留证据，通知受影响用户，更新隐私文本。

### 6.6 用户通知模板

```text
【重要】Zotero Reader <旧版本> 已撤回

受影响版本：<versionName> (versionCode <n>)，APK SHA-256：<hash>
问题：<一句话说明，例如“升级后可能丢失本地阅读进度”>
请升级到：<新版本> (versionCode <m>)
不要：清除应用数据、使用 adb install -r -d 强制降级；这些操作会造成数据丢失。

说明：<是否可原位升级、是否需要重新登录、是否需要卸载重装>
```

### 6.7 禁止事项

- 不移动、不删除、不覆盖已推送的 tag；不 force push 发布分支。
- 不复用 `versionCode`；不静默替换 Release 资产；不把 draft 当「已发布」。
- 不引导用户 `adb install -r -d`、清除应用数据或卸载重装来「修复」升级失败（`docs/releasing.md` §7.3）。
- 不在公开 issue 讨论未修复的安全细节；不泄露用户凭据。
- 不用删除测试、加 `@Ignore`、放宽断言来让纠正版「变绿」。

---

## 7. 依赖升级节奏

### 7.1 节奏（临时默认，待维护者确认）

| 周期 | 动作 | 负责角色 |
|---|---|---|
| 每周 | 查看安全公告/OSV/GitHub Advisory；发现影响本项目的公告即建 P0/P1 issue | 依赖升级负责人 / 安全响应 |
| 每月第一个工作周 | 直接依赖 patch/minor 巡检；更新 `docs/dependency-audit.md`；跑依赖报告与完整门禁 | 依赖升级负责人 |
| 每季度 | 工具链评估：AGP、Gradle、Kotlin/KSP、Compose BOM、Room、targetSdk；只在有触发条件时升级 | 依赖升级负责人 + 发布工程 |
| 每次发布前 | 依赖差异、许可证/NOTICE、APK 大小、16 KB 对齐、Room schema 全面复核 | 依赖升级负责人 + 发布事务 |
| 安全紧急 | 不受周期限制；评估影响后走热修/纠正版流程 | 安全响应 + 维护者 |

仓库当前**没有 Renovate/Dependabot 配置**，以上为手工流程；是否引入自动化由维护者决定。

### 7.2 冻结窗口

- 从「发布候选冻结」到「Release 发布」之间，不接受非安全依赖升级。
- 安全升级例外：必须由维护者批准，重跑完整门禁和相关设备用例，并在 `CHANGELOG.md` 记录。
- 发布后一周内只接受 P0/P1 修复，不做常规升级。

### 7.3 每次升级的检查清单

1. 修改 `app/build.gradle.kts` / `build.gradle.kts` / `gradle/wrapper/gradle-wrapper.properties`，保持版本声明集中。
2. 生成依赖报告：`bash docker-build.sh :app:dependencies --configuration releaseRuntimeClasspath`（模板，未执行）。
3. 跑完整门禁：`bash docker-build.sh :app:testDebugUnitTest :app:lintRelease :app:assembleRelease`（模板，未执行）。
4. 对新增/变更坐标查 OSV；记录查询日期、请求数量、命中结果。0 命中不等于「无漏洞」（`docs/dependency-audit.md`）。
5. 更新 `NOTICE` 的 §2/§3 与 `third_party/licenses/`；重新核对 APK 的 `META-INF/*.version`（`docs/dependency-audit.md`）。
6. 检查 APK 大小、16 KB ELF/ZIP 对齐、native 库、Room schema 与迁移。
7. 涉及 UI/Compose/Room/ABI/targetSdk 的升级，补跑受影响的真机矩阵用例。
8. 在 `CHANGELOG.md` 的 `[Unreleased]` 记录升级；发布时再归入版本小节。

### 7.4 工具链升级触发条件

当前工具链：AGP 8.7.3、Kotlin 2.1.0、KSP 2.1.0-1.0.29、Gradle 8.11.1、Compose BOM 2024.12.01、Room 2.6.1、`compileSdk/targetSdk 35`（`build.gradle.kts:2-6`；`app/build.gradle.kts:74,79,161,173`；`gradle/wrapper/gradle-wrapper.properties:9-10`）。

只在以下情况升级工具链/compileSdk：

- 提交 Google Play，且 Play 要求更高的 target API；
- 必须使用的库要求更高的 `minCompileSdk`；
- 安全公告要求升级 AGP/Gradle/Kotlin/依赖；
- 维护者明确决定投入一轮完整设备回归。

否则保持现状；`docs/toolchain-next.md:11-22` 的结论是「不存在必须升级的阻断，保持现状」。`targetSdk 36` 目前不是首发阻断，因为目前不提交 Play/F-Droid；若未来上 Play，需按 H-15 重新评估（`docs/decisions.md`）。

### 7.5 已知依赖债

- `androidx.security:security-crypto:1.1.0-alpha06` 是 release runtime 中的 alpha 版本；是否接受、升级或替换需维护者决定（`app/build.gradle.kts:186`；`docs/dependency-audit.md` §5 第 1 条）。
- `com.google.code.gson:gson:2.8.9`、`com.google.crypto.tink:tink-android:1.8.0` 是较旧的传递依赖；OSV 无命中只是维护风险，不是已确认漏洞（`docs/dependency-audit.md` §5 第 2 条）。
- KGP 2.1.0 + Gradle 8.11.1 超出 Kotlin 官方支持表（官方到 8.10）；当前能跑通，但属于未文档化组合，升级 Gradle 时优先收敛（`docs/toolchain-next.md:106-112`）。
- `NOTICE` 已于 2026-12-05 修订：APK 核对对象改为开发期间的 1.0.1 未签名构建，旧 1.0.0 产物的哈希已删除（`NOTICE` §1、§3.4、§7.11）；文件里不再记录“磁盘上某个 APK 里是哪一版 `NOTICE` 或隐私文本”，这类说法每构建一次就失效。APK 里的 `NOTICE` 是构建那一刻的版本；发布用的 APK 必须从发布提交重新构建，并在那个产物上重做核对。根 `NOTICE` 与 `app/src/main/assets/licenses/NOTICE` 逐字节一致（2026-12-05 `cmp` exit=0）；依赖变化时的同步规则见 `docs/dependency-audit.md` §6。

---

## 8. 真机矩阵维护

### 8.1 当前矩阵

`docs/device-matrix.md:118-129` 定义 D1～D10 设备池；脚本化用例 17 条，另有 12 条手工回归（该文件 §4.2、§4.3）：

| ID | 形态 | 目标 API | 用途 | 当前状态 |
|---|---|---|---|---|
| D1 | 手机 | 26 | 最低支持版本、首启、冷启动 | 未提供/`notCovered` |
| D2 | 手机 | 29 | SAF、PDF 缓存、Android 10 行为 | 未提供/`notCovered` |
| D3 | 手机 | 31 | Keystore/加密凭据、设置、同步 | 未提供/`notCovered` |
| D4 | 手机 | 34 | 全流程、返回栈、PDF/笔记 | 未提供/`notCovered` |
| D5 | 手机 | 35 | targetSdk 35、edge-to-edge、16 KB 前置 | 未提供/`notCovered` |
| D6 | 手机 | 36 | Android 16 兼容行为、release 包 | 未提供/`notCovered` |
| D7 | 平板 | 35 | 三栏、横屏、分屏 | 未提供/`notCovered` |
| D8 | 折叠屏 | 34/35 | 外屏/内屏切换、状态保持 | 未提供/`notCovered` |
| D9 | 手机 | 34/35 | TalkBack、200% 字体、IME、手势/三键、横屏、低内存 | 未提供/`notCovered` |
| D10 | 手机/模拟器 | 35/36 | 16 KB 页运行时、native 库加载 | 未提供/`notCovered` |

当前 29/29 条全部 `notCovered`；设备门仍开放（`docs/device-matrix.md:22`）。没有任何设备证据，安装、升级、截图都没有执行过。

### 8.2 发布门

- **首发与大版本**：全部用例都有当轮实际执行的 `pass` 证据，或由维护者书面豁免并记录理由；任何 `notCovered` 都不能写成「通过」。
- **PATCH**：至少跑受影响的用例 + 安装/升级/打开 PDF/返回栈冒烟；若改动涉及 UI、Compose、Room、ABI、16 KB、targetSdk，按大版本处理。
- **最低保留维度**：API 26（minSdk）、API 35（targetSdk）、API 36（Android 16 兼容）、平板/折叠屏、TalkBack/200% 字体/IME/导航模式、16 KB 页设备；这些维度不能用 4 KB 模拟器或静态检查替代（`docs/device-matrix.md:132-137`）。
- **真实账号**：OneDrive 登录/同意/撤销、Zotero 同步、SAF 目录授权必须用真实账号/真实 provider 验证；模拟器只能补充（`docs/device-matrix.md:132-135`）。
- **与首启验收的关系**：设备矩阵不能替代 `docs/onboarding-test-plan.md` 的路径 A/B/C 验收；发布前两者都要有记录。
- **旧 Debug 用户**：正式包与 debug 证书不同，不能覆盖安装；发布说明必须保留 `docs/releasing.md` §7.2 面向两类用户的告知（改名前的只能重新配置，改名后的同包名 debug 用户先导出再卸载）。

### 8.3 维护节奏与触发条件

| 时机 | 动作 |
|---|---|
| 每个发布候选 | 按 §8.2 跑矩阵；证据目录按 `docs/device-evidence/<日期>-<版本>/` 保存 |
| Android 新版本/新 API 发布 | 评估 targetSdk 与行为变化；补对应 API 设备 |
| AGP/Compose/Room/native/16 KB 变更 | 重跑受影响用例，必要时扩矩阵 |
| 每季度无发布 | 至少做一次设备池可用性检查；设备被回收/系统升级时更新状态 |
| 每次发布后 | 把实际设备型号、API、结果、证据路径写回 `docs/device-matrix.md` |

### 8.4 证据格式

每条 `pass` 至少包含：设备型号、Android release/API、build fingerprint、ABI、`wm size`/`wm density`、`getconf PAGE_SIZE`、字体缩放、导航模式、TalkBack 状态；包的 `versionName`/`versionCode`/`applicationId`/APK SHA-256/变体；实际操作；实际结果；截图/录屏路径；时间戳；执行者；脱敏说明（`docs/device-matrix.md:63-90`）。

推荐入口：

- `scripts/device-smoke.sh`：17 条用例的交互式执行与取证；
- `scripts/upgrade-rehearsal.sh`：同签名原位升级/卸载重装演练。

脚本没有设备时退出码 3，并写 `notCovered`，不得伪造 `pass`（`docs/device-matrix.md:393`）。

### 8.5 设备增删规则

1. 新增设备：记录 ID、形态、API、型号/模拟器、用途、来源（自有/云农场）、可执行日期；补对应用例。
2. 退役设备：先确认同一维度有替代设备；在 `docs/device-matrix.md` 的变更记录写日期、原因、替代设备；不要删除历史行。
3. 系统升级：设备 API 变化时更新目标 API 与证据，不沿用旧 API 的 `pass`。
4. 设备池变更后，重跑受影响的发布门；不能用「以前通过过」替代当轮证据。

### 8.6 无设备时的规则

- 只能写 `notCovered`，不能写「应该可以」「代码看起来没问题」。
- 发布结果保持 `needs_human`；不得宣称「设备已验证」「稳定」「商店可过」。
- 静态检查（APK 存在、16 KB 对齐、包元数据）只能作为补充证据，不能替代安装/运行/截图（`docs/device-matrix.md:376`）。

---

## 9. 交接签收清单

- [ ] 所有角色（§1.1）已具名，主/备 keystore 保管人已分离，联系方式与恢复方式已记录。
- [ ] H-01～H-15 中影响发布的条目已由维护者签收；未签收项列入 `needsHuman`。
- [ ] §2.5 版本记录已填写；下一 `versionCode` 已确认；H-14（版本规则，含 `1.0.1` 是否改名）与 H-08（仓库是否公开）已决定。
- [ ] 正式 keystore 登记表（§3.2）填满；Docker 下的签名路径已打通（`docs/releasing.md` §5.3 第 6 条）；完成一次签名/校验/备份恢复演练；证书指纹已记录。
- [ ] `zoterood-android-debug-home` 卷已列入交接；接手人确认不会删除。
- [ ] Entra/公共 Client ID 决策已记录；若启用，§4.3 全部满足；若长期自填，§4.6 已排期。
- [ ] 仓库公开后创建 §5.4 的项目标签；问题分流负责人与轮值已确定；安全报告渠道已验证可用。
- [ ] 撤回/纠正版决策人已指定；完成一次桌面演练（含 Release 警告、纠正版、用户通知模板）。
- [ ] 依赖升级日历已建立；`docs/dependency-audit.md`/`NOTICE` 的刷新责任人已指定。
- [ ] 真机矩阵负责人已指定；设备池和证据目录现状已确认；未覆盖项已如实记录。
- [ ] `CHANGELOG.md`、`docs/releasing.md`、`docs/release/candidate-freeze.md` 的文档漂移已修复或明确标注。

---

## 10. 已知未决与文档漂移

| 项 | 现状 | 影响 | 处理 |
|---|---|---|---|
| H-01 LICENSE | 暂定 Apache-2.0 | 未确认前不得对外称已授权 | 维护者签收 |
| H-02 名称/商标 | 保留 `Zotero Reader` | 公开分发/同意页有商标风险 | 取得许可或改名；仓库主人 2026-12-06 决定不申请、不改名 |
| H-03 隐私 URL | 未部署，仅应用内文本 | 商店/公共 ID 前置条件 | 维护者决定 |
| H-04 正式 keystore | 未提供；Docker 下的签名路径也未打通 | 无法产出可分发包 | §3 交接；`docs/releasing.md` §5.3 第 6 条 |
| H-05 applicationId/OAuth | 保留 `io.github.lionelsy.zoteroreader` / `zoterood://oauth/callback` | 改名/改包名会破坏升级与回调 | 维护者签收 |
| H-06 旧 Debug 迁移 | 配置备份已实现：改名后的同包名 debug 用户可以先导出再卸载；改名前的用户只能重新配置 | 发布说明必须按 `docs/releasing.md` §7.2 区分两类用户 | 维护者确认 |
| H-07 公共 Client ID | 延期，仅自填 | 首次使用门槛高 | §4 决策 |
| H-08 发布授权 | 未授权 push/tag/Release | 发布事务不能执行 | 维护者逐项授权 |
| H-09 设备/账号 | 29/29 `notCovered` | 设备门未关闭 | §8 补证据 |
| H-10 法律/第三方条款 | 未做法律意见 | 公开分发前置 | 维护者/法律确认 |
| H-11 debug 卷 | 保留现状 | 删除会改变 debug 签名身份 | 交接时确认 |
| H-14 版本/tag 规则 | 本文为临时默认 | 首发/递增/支持政策未正式签收 | 维护者签收 |
| 版本语义 | 当前候选 `1.0.1` 相对从未发布的 `1.0.0` 快照含 `applicationId` 变更与功能新增 | 版本号是否要按语义调整尚未决定 | H-14 |
| 门控文档漂移 | 已处理（2026-12-05）：`docs/releasing.md` 里「测试失败、不得冻结」的旧叙述已删除，改为 `check` 工作流在三个提交上通过的事实 | — | 无 |
| 测试数字漂移 | 已处理（2026-12-05）：本文不再记录测试数量；`CHANGELOG.md` 的 `[1.0.0]` 小节保留了 22 类/220 个测试、没有 `androidTest` 的描述，但已标明“快照时”，「未发布」小节写明了现状；`docs/release/candidate-freeze.md` 仍记录 285 JVM + 9 设备测试，已标为当时的值 | 发布说明/验收口径仍可能把快照数字当成现状 | 无 |
| 演练 keystore 位置 | 已移到仓库外，由维护者保管；仓库内没有副本 | — | 无；保持不在仓库内 |
| 版本记录为空 | 只有计划行，无已发布版本 | 无公开发布历史可交接 | 首次发布后补齐 |
| H-19 隐私文本版本 | `PRIVACY.md` 于 2026-12-06 按「清除全部数据」的新顺序修订；2026-12-07 为「检查更新」新增 GitHub 端点与 6.6 节（H-48）。两次都没有另起版本号，文档版本仍是 1.0.2，更新与生效日期改为 2026-12-07 | 文本不是法律意见，最终措辞没有人审阅过 | 维护者审阅 §10.2 与 6.6 节；一个新增的网络端点没有升版本号，是否合适由维护者定 |
| 测试强度 | 「修复与打磨」新增的行为多数只有 JVM 测试。几条契约测试检查的是源码文本而不是运行时行为；多数新用例在旧代码上无法编译，能证明“修复前会失败”的主要是改过的旧用例和少数契约用例 | “测试通过”不等于行为在设备上成立 | 有设备时按 `docs/release/device-ui-checklist.md` UI-52–UI-59 实测 |
| PDF 落点时序 | 阅读器「重载前先写下当前页」依赖 Compose 的 `onDispose` 先于新 effect 启动；JVM 测试只检查源码文本 | 重新下载后是否严格回到当前页，没有运行时证据 | 仪器测试（UI-58） |
| release 许可门禁的位置 | 已处理（2026-12-06，H-47）：许可检查挪到产物上传之前（`.github/workflows/release.yml:174-189` 先检查，`:191-199` 通过后才上传），报告上传带 `if: always()`；顺序由 `ReleaseWorkflowOrderContractTest` 读流程文件钉住 | `release.yml` 没有运行记录，调整后的顺序没有在 GitHub Actions 上执行过；契约测试只能证明文件里写了什么 | 首次授权运行 `release.yml` 时确认：门禁失败的那次运行没有 APK 产物、两份报告仍在 |
| 文档行号漂移（本轮之前） | 2026-12-06 把 13 份文档的行号随代码对齐。写于 2026-12-03 的三份文档里仍有约 70 处行号在本轮之前就已偏移：附件匹配契约约 35 处、设备矩阵约 18 处、OAuth Client ID 约 15 处，这次只随代码机械搬动（同日稍后实现 H-42、H-46、H-47 时又搬了 159 处，并把 OAuth Client ID 里指向登录函数的两处按符号改正） | 按行号找代码会落空 | 逐处按符号核对；此前以这三份文档的符号名检索为准 |
| 列表排序与回顶 | 已处理（2026-12-06，H-46）：`ListQueryKey` 含排序方式，换排序与换列表一样回到顶部；笔记列表不跟随排序，key 里不带排序 | 只有 JVM 测试（规则与源码契约），没有在设备上看过滚动 | 设备检查 UI-54 ③ |
| 未完成的全量重拉 | 已处理（2026-12-06，H-42）：未完成的全量重拉一直挂着，普通同步仍按增量运行但不清错误条；列表错误条多一个「放弃重拉」，点了才清除 | 只有 JVM 测试，没有在设备上看过。「放弃重拉」只在列表的错误条上，侧栏页脚与设置页仍只有「重试」；侧栏的状态标题仍是「上次同步未完成」 | 设备检查 UI-52 ④–⑦；是否给侧栏页脚也加入口，看真机观感再定 |
| 公开前的收尾（仓库主人操作） | 2026-12-06 已把仓库历史压缩成一个提交。转公开之前还要删掉 GitHub 上压缩之前的 9 次 Actions 运行记录（第一次运行指向的提交里有改名前的包路径）；转公开之后开启私密漏洞报告 | 被改写掉的提交在 GitHub 清理之前仍可能凭完整 SHA 打开；能看到的只是旧包路径，没有真名和邮箱 | 在仓库设置里操作；本地的 `archive/*` 分支不要推送 |
| 名称与商标（H-02） | 仓库主人 2026-12-06 决定不改名：应用名 `Zotero Reader`，仓库 `Lionelsy/zotero-reader-android` | 项目自己的规则（D-02）写明：沿用这个名字公开，需要 Zotero 商标持有方的书面许可；这里不是法律意见 | 仓库主人 2026-12-06 决定不申请；D-02 的前提因此没有满足，风险由仓库主人自行判断 |
| 检查更新（H-48） | 2026-12-07 实现：设置页「版本与更新」，只在点按钮时向 `api.github.com` 发一次匿名 `GET`；不下载、不安装 | 只有 JVM 单元测试，卡片与浏览器打开发布页都没有在设备上看过；GitHub 的匿名额度（每个 IP 每小时 60 次）没有实测过限流提示；仓库公开并有正式 Release 之前只会显示“还没有正式发布” | 设备检查 UI-60；首发后做一次真实检查 |

---

## 附录 A：只读核对命令（2026-12-05 已执行）

```bash
git branch --show-current                        # main
git rev-parse HEAD                               # 2026-12-06 历史压缩成一个提交，之后的提交排在它上面
git remote -v                                    # origin -> github.com/Lionelsy/zotero-reader-android
git tag --list                                   # 空
git ls-remote --tags origin                      # 空
git status --porcelain                           # 冻结候选前必须为空
gh repo view Lionelsy/zotero-reader-android --json visibility    # 2026-12-06 压缩时为 PRIVATE；之后以仓库设置为准
gh release list --repo Lionelsy/zotero-reader-android            # 空
gh issue list --repo Lionelsy/zotero-reader-android --state all  # 空
gh run list --repo Lionelsy/zotero-reader-android --limit 20     # 压缩前的运行不在仓库里；看 main 上当前提交的结果
cat version.properties                           # versionCode=2 / versionName=1.0.1
ls keystore.properties                           # 不存在
git check-ignore -v dist/ app/build keystore.properties          # .gitignore:4 / :3 / :31
find . \( -path ./.git -o -path ./app/build -o -path ./.gradle -o -path ./.kotlin \) -prune -o \
  \( -name '*.jks' -o -name '*.keystore' -o -name '*.p12' -o -name 'keystore.properties' \) -print
                                                 # 无输出：仓库目录内没有任何 keystore
ls dist/                                         # 没有 APK 与 NOTICE
```

## 附录 B：发布/签名命令模板（未执行）

```bash
# 1. 干净候选
git status --porcelain          # 必须为空
git rev-parse HEAD              # 记录 RC_SHA

# 2. 完整门禁（Docker 统一入口）
bash docker-build.sh :app:testDebugUnitTest :app:lintRelease :app:assembleRelease

# 3. 正式签名（维护者离线执行；口令只从环境变量读取）
#    keystore 必须放在构建进程看得见的位置：用 Docker 时，要先把仓库外的 keystore 目录只读挂载进容器
#    （docs/releasing.md §5.3 第 6 条），否则 Gradle 在配置阶段就会因 storeFile 不存在而失败。
apksigner sign --ks <keystore 路径> --ks-key-alias <alias> \
  --ks-pass env:RELEASE_STORE_PASS --key-pass env:RELEASE_KEY_PASS \
  --out dist/ZoteroOneDriveAndroid-<version>.apk \
  app/build/outputs/apk/release/app-release-unsigned.apk

# 4. 校验
apksigner verify --verbose --print-certs dist/ZoteroOneDriveAndroid-<version>.apk
aapt dump badging dist/ZoteroOneDriveAndroid-<version>.apk
apkanalyzer manifest debuggable dist/ZoteroOneDriveAndroid-<version>.apk
zipalign -c -P 16 -v 4 dist/ZoteroOneDriveAndroid-<version>.apk
shasum -a 256 dist/ZoteroOneDriveAndroid-<version>.apk

# 5. 打 tag（仅在维护者授权后）
git tag -a v<versionName> -m "<versionName> (versionCode <n>)" "$RC_SHA"
git push origin main
git push origin v<versionName>
```

> 以上命令均为模板，未执行、未验证。

---

## 附录 C：参考文档索引

- 版本/tag/签名/发布：`docs/releasing.md`
- 候选冻结：`docs/release/candidate-freeze.md`
- 签名记录：`docs/release/signature-record.md`
- 可复现构建：`docs/release/reproducibility.md`
- 打包检查：`docs/release/packaging-check.md`
- 升级演练：`docs/release/upgrade-plan.md`
- 渠道预检：`docs/release/channel-preflight.md`
- OneDrive/Entra：`docs/oauth-client-id.md`
- 设备矩阵：`docs/device-matrix.md`
- 依赖审计：`docs/dependency-audit.md`
- 工具链：`docs/toolchain-next.md`
- 决策与 H 项：`docs/decisions.md`
- 安全政策：`SECURITY.md`
- 贡献约束：`CONTRIBUTING.md`
