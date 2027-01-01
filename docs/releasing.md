# Zotero Reader 版本、签名与发布流程

本文是维护者照着做的操作说明：版本号怎么改、包怎么构建和签名、tag 怎么打、Release 怎么手工创建，以及发布前在真机上验证什么。它是流程，不是发布授权；push、打 tag、发布 Release、提交商店渠道都要维护者逐项同意。当前 `versionCode 11` / `versionName 1.5.0`：提交 `535e677`，已通过本机冷启动 Docker 完整门禁（含 androidTest 编译与 `lintDebug`）、产物版本一致性、许可证检查与文档检查，模拟器双语全量验收继承自同代码基线 `ea0d0dd`（debug 变体 170 条、`minifiedDebug` 非 Compose 冒烟 44 条，`zh-CN` 与 `en` 各一遍，未在纯文档/版本增量提交上重跑模拟器），使用正式 keystore 离线仅 v2/v3 签名并通过 `apksigner`/`aapt2`/`apkanalyzer`/`zipalign` 校验，tag `v1.5.0` 已推送、`release.yml` 通过，GitHub Release 已发布；发版前真机验收跳过，真机项留待发版后实测（§9 各项未验证）。上一版 `versionCode 10` / `versionName 1.4.0`：提交 `0757f2a`，已通过本机冷启动 Docker 完整门禁（含 androidTest 编译与 `lintDebug`）、产物版本一致性、许可证检查与文档检查，模拟器双语全量验收继承自同代码基线 `72b9c18`（debug 变体 170 条、`minifiedDebug` 非 Compose 冒烟 44 条，`zh-CN` 与 `en` 各一遍，未在纯文档/版本增量提交上重跑模拟器），使用正式 keystore 离线仅 v2/v3 签名并通过 `apksigner`/`aapt2`/`apkanalyzer`/`zipalign` 校验，tag `v1.4.0` 已推送、`release.yml` 通过，GitHub Release 已发布；发版前真机验收跳过，真机项留待发版后实测（§9 各项未验证）。此前的 `versionCode 9` / `versionName 1.3.3`：提交 `be9407a`，已通过本机冷启动 Docker 完整门禁（含 androidTest 编译与 `lintDebug`）、许可证检查与文档检查，模拟器双语全量验收继承自同代码基线 `9788327`（debug 变体 169 条、`minifiedDebug` 非 Compose 冒烟 43 条，`zh-CN` 与 `en` 各一遍，未在纯文档/版本增量提交上重跑模拟器），使用正式 keystore 离线仅 v2/v3 签名并通过 `apksigner`/`aapt2`/`apkanalyzer`/`zipalign` 校验，tag `v1.3.3` 已推送、`release.yml` 通过，GitHub Release 已发布；发版前真机验收跳过，真机项留待发版后实测（§9 各项未验证）。此前的 `1.3.2`（`versionCode 8`）：提交 `fe6d306`，已通过本机冷启动 Docker 完整门禁（含 androidTest 编译与 `lintDebug`）、许可证检查与文档检查，模拟器双语全量验收继承自同代码基线 `0abdc12`（debug 变体 169 条、`minifiedDebug` 非 Compose 冒烟 43 条，`zh-CN` 与 `en` 各一遍，未在纯文档/版本增量提交上重跑模拟器），使用正式 keystore 离线仅 v2/v3 签名并通过 `apksigner`/`aapt2`/`apkanalyzer`/`zipalign` 校验，tag `v1.3.2` 已推送、`release.yml` 通过，GitHub Release 已发布；发版前真机验收跳过，真机项留待发版后实测（§9 各项未验证）。此前的 `1.3.1`（`versionCode 7`）：提交 `fc40a3a`，已通过本机 Docker 完整门禁（含 androidTest 编译）、许可证检查、文档检查与模拟器双语全量仪器测试（debug 变体 169 条、`minifiedDebug` 非 Compose 冒烟 43 条，`zh-CN` 与 `en` 各一遍），使用正式 keystore 离线仅 v2/v3 签名并通过 `apksigner`/`aapt2`/`apkanalyzer`/`zipalign` 校验，tag `v1.3.1` 已推送、`release.yml` 通过，GitHub Release 已发布；发版前真机验收跳过，真机项留待发版后实测（§9 各项未验证）。此前的 `1.3.0`（`versionCode 6`）：提交 `fee887d`，已通过 Docker 门禁（含 androidTest 编译）、许可证检查与文档检查，模拟器验收继承自 `e054d5d` 基线（debug 变体 164 条、`minifiedDebug` 非 Compose 冒烟 42 条，`zh-CN` 与 `en` 各一遍，未在纯文档/版本增量提交上重跑模拟器），使用正式 keystore 离线仅 v2/v3 签名并通过 `apksigner`/`aapt2`/`apkanalyzer`/`zipalign` 校验，tag `v1.3.0` 已推送、`release.yml` 通过，GitHub Release 已发布；发版前真机验收跳过，真机项留待发版后实测（§9 各项未验证）。此前的 `1.2.0`（`versionCode 5`）：提交 `27c7cb0`，已通过 Docker 门禁（含 androidTest 编译）与模拟器双语仪器测试（debug 变体 150 条、`minifiedDebug` 非 Compose 冒烟 42 条，`zh-CN` 与 `en` 各一遍），使用正式 keystore 离线签名并通过 `apksigner`/`aapt`/`apkanalyzer`/`zipalign` 校验，tag `v1.2.0` 已推送、`release.yml` 通过，GitHub Release 已发布；维护者确认本轮不做真机验收，§9 各项未验证。此前的 `1.1.0`（`versionCode 4`）：提交 `8c91666`，已通过 Docker 门禁与模拟器双语仪器测试，使用正式 keystore 离线签名并通过 `apksigner`/`aapt`/`apkanalyzer`/`zipalign` 校验，tag `v1.1.0` 已推送、`release.yml` 通过，GitHub Release 已发布；维护者确认该轮不做真机验收，§9 各项未验证。此前的 `1.0.2`（`versionCode 3`）本地未签名候选未发布，已由 `1.1.0` 取代。更早的 `1.0.1`（`versionCode 2`）：维护者已在真机上安装并确认 debug 包运行正常，候选包已用正式 keystore 签名，tag 已推送且 `release.yml` 通过，GitHub Release 已建为草稿并复核过资产，尚未发布；§9 清单中的单项设备证据仍未逐项归档。

## 1. 事实基线
### 1.1 当前状态
下表是动手前要确认的现状；与仓库不符时，以重新核对的结果为准，先更新本表。

| 项目 | 现状 |
|---|---|
| 应用与包名 | 应用名 `Zotero Reader`，`applicationId` / namespace 为 `io.github.lionelsy.zoteroreader` |
| SDK | `compileSdk 35`、`minSdk 26`、`targetSdk 35` |
| 版本 | 唯一来源是根目录 `version.properties`，当前 `versionCode 11`、`versionName 1.5.0`，已发布（GitHub Release `v1.5.0`） |
| 签名 | 仓库没有 keystore 或 `keystore.properties`；只有该文件存在且四个键齐全时才启用 release 签名，否则产出未签名 APK |
| 构建入口 | 发布候选只走 `docker-build.sh`，容器内执行 `./gradlew`（Gradle 8.11.1，Wrapper 校验和固定）；本地 `keystore.properties` 指向仓库外 keystore 时脚本只读挂载其所在目录（§5.3 第 6 条） |
| 工具链 | 镜像与 CI 都是 JDK 17、platform 35；`app/build.gradle.kts` 已声明 `buildToolsVersion = "35.0.0"`，与镜像和 CI 安装的 Build Tools 35.0.0 一致，不再依赖 AGP 8.7 默认的 34.0.0 |
| CI | `check.yml` 在每次 push/PR 跑测试与 `lintRelease`；`release.yml` 在 `v*` tag 或手动触发时跑同一套门禁，token 只读，不签名、不发布；两个工作流的 Actions 都按完整 commit SHA 固定并在行尾注释保留版本号；tag 触发有九次通过记录（`v1.0.1`、`v1.1.0`、`v1.2.0`、`v1.3.0`、`v1.3.1`、`v1.3.2`、`v1.3.3`、`v1.4.0`、`v1.5.0`），手动触发还没有运行过 |
| 备份 | `allowBackup=false`、`fullBackupContent=false`，系统备份与换机迁移全部排除 |

### 1.2 临时默认
许可证按 Apache-2.0 处理，NOTICE 随包与随 Release 提供；应用名和包名保留现状；首发只准备 GitHub Releases 草稿，不提交 F-Droid/Play；隐私政策暂不部署公网 URL，应用内展示随包文本；OneDrive 继续用用户自填 Azure Client ID；release 签名用维护者保管在仓库外的正式 keystore（§5.5）；设备项在拿到真机与真实账号证据前一律标“未验证”。任何一项被改变，都要先改对应章节，不在发布现场临时决定。

## 2. 版本号规则
### 2.1 唯一来源
根目录 `version.properties` 是版本号唯一来源，文件里是 `versionCode=11`、`versionName=1.5.0`。`app/build.gradle.kts` 在配置阶段读取并校验它：文件缺失、`versionCode` 不是正整数或 `versionName` 为空都会以 `GradleException` 失败。不要在 `app/build.gradle.kts`、`AndroidManifest.xml`、`strings.xml`、README 或 CI 里另写一份字面量；界面展示读 `BuildConfig.VERSION_NAME` / `VERSION_CODE`。每行一个 `key=value`，`#` 开头为注释；`versionName` 不加引号（Java `Properties` 会把引号当成值的一部分）；等号两侧不留空格，值尾空格会被保留。

### 2.2 `versionName`
采用 `MAJOR.MINOR.PATCH`，纯 ASCII，无空格、无中文。`MAJOR` 用于不兼容变更（数据库破坏性迁移、`applicationId` 变更、权限或隐私模型变更），`MINOR` 用于向后兼容的功能新增，`PATCH` 用于向后兼容的修复。预发布可加 `-alpha.N`、`-beta.N`、`-rc.N`，只用于 GitHub pre-release；正式稳定版不得带后缀。`versionName` 只影响展示与 tag，不参与升级判定；升级看 `applicationId`、签名证书和 `versionCode`。当前 `1.0.1` 尚未发布；它相对从未发布的 `1.0.0` 含功能新增和 `applicationId` 变更，是否符合 PATCH 语义由维护者决定（见 §11），本文不改版本号。`1.5.0`（`versionCode 11`）包含向后兼容的 4 组高价值 P2 缺陷加固（多词 `LIKE` 搜索单条参数化 SQL 收敛、条目与批注文本列 512 KiB UTF-8 安全上限与 `creatorsJson` 合法数组裁剪、OneDrive 共享 `429/503` 限流冷却与预取零预算短回路、SAF 本地目录并发授权保护/冷启暂存回放/清库写者代次守卫）以及 Phase 5 核心模块拆解、跨层 `data/domain/sync → ui` 逆向依赖清零、`AppDependencies` 叶子契约收口与设备测试真实协调器/维护租约装配统一：数据库版本与 schema（v5）、`applicationId`、权限集合与依赖列表都没有变化。`1.4.0`（`versionCode 10`）包含向后兼容的全套「酒红学报」编辑部视觉迁移、Phases 0–4 健康审查与性能优化加固，以及数据库 schema 从 v4 到 v5 的严格非破坏性迁移（`MIGRATION_4_5` 仅执行单条幂等 `CREATE INDEX IF NOT EXISTS index_items_deleted_isTrashed_key`，不删表、不改列、不动任何行与用户进度）；`applicationId`、权限集合与依赖列表都没有变化。`1.3.3`（`versionCode 9`）只含向后兼容的体验打磨与健壮性修复（阅读器渲染生命周期与双页/分屏页码条和滚动落点、详情页状态有界 LRU、配置备份中断清理、前台服务租约与单拥有者串行排空、OneDrive 令牌代际隔离与本地文件名 UTF-8 截断、缓存孤儿与失效路径并发复核、畸形 `mailto:` 百分号控制字符校验、冷启动空种子容错、设置页诊断后台批量脱敏、笔记纯文本与 Base64 线性有界扫描及流式同步协作取消）：数据库版本与 schema（v4）、`applicationId`、权限集合与依赖列表都没有变化。`1.3.2`（`versionCode 8`）只含向后兼容的稳定性与缺陷修复（并发与状态机加固、凭据容器防误删与 Keystore 瞬态重试恢复、笔记渲染防 OOM 与两级降级、FTS 分页重建、Zotero 同步有界流式解析与拆批容错）：数据库版本与 schema（v4）、`applicationId`、权限集合与依赖列表都没有变化。`1.3.1`（`versionCode 7`）只含向后兼容的修复与精简（设置页零 Keystore 解密快路径、设置页拆卡与测量记忆化、移除防截屏并兼容旧备份、PDF 缩放拖动方向修复与手势隔离）：数据库版本与 schema、`applicationId`、权限集合与依赖列表都没有变化。`1.3.0`（`versionCode 6`）只含向后兼容的功能新增与修复：数据库版本与 schema、`applicationId`、权限集合与依赖列表都没有变化。`1.2.0`（`versionCode 5`）同样只含向后兼容的功能新增与修复：数据库版本与 schema、`applicationId`、权限集合与依赖列表都没有变化，已保存的凭据在升级后首次启动自动迁入新容器。`1.1.0`（`versionCode 4`）包含 Wave 2～4 的向后兼容功能新增与修复；原 `1.0.2`（`versionCode 3`）本地未签名候选未发布，已由 `1.1.0` 取代。

### 2.3 `versionCode`
`versionCode` 是正整数，从 1 开始，只增不减：永不复用、永不回退、永不为两个不同内容的 APK 使用同一个值。当前 `1.0.0` = 1 已作废（从未离开本机），不得再分配；`1.0.1` = 2；`1.0.2` = 3（本地未发布候选，已由 1.1.0 取代）；`1.1.0` = 4；`1.2.0` = 5；`1.3.0` = 6；`1.3.1` = 7；`1.3.2` = 8；`1.3.3` = 9；`1.4.0` = 10；`1.5.0` = 11。此后每产生一个离开本机的构建（含 draft 附件、pre-release、正式 release、发给测试者的包），至少 +1。本地演练（未上传、未分发）不占号，但文件名必须含 `-rehearsal` 或 `-local`，且不得外发。版本号采用线性递增（当前映射为 1.0.0 → 1、1.0.1 → 2、1.0.2 → 3、1.1.0 → 4、1.2.0 → 5、1.3.0 → 6、1.3.1 → 7、1.3.2 → 8、1.3.3 → 9、1.4.0 → 10、1.5.0 → 11，之后的版本依次递增），不用 `major*10000+...` 之类的推导公式。CI 不会自动递增；递增必须和代码变更在同一个提交里完成。

### 2.4 递增与纠正
同一提交内：改 `version.properties`、在 §2.5 表追加一行、更新 `CHANGELOG.md`、跑完 §4.2 门禁、构建未签名包并用正式 keystore 离线签名、记录 APK SHA-256（§5.5）后再打 tag（§3）。已发布的版本不能回改或回滚：发现错误只能递增 PATCH 与 `versionCode`、打新 tag、用同一正式 keystore 重签并发纠正版；不得移动或删除已推送 tag，不得静默替换 Release 资产，也不得建议用户强制降级或清数据。纠正版发布前要在旧 Release 加警告，发布后更新 §2.5 并通知用户。

### 2.5 版本记录
| versionName | versionCode | 提交 SHA | tag | 渠道 | 状态 |
|---|---|---|---|---|---|
| 1.0.0 | 1 | — | — | 未使用 | 作废（从未发布，不得再分配） |
| 1.0.1 | 2 | `d2b5f75167867ff644155178265756610822711d` | `v1.0.1` | GitHub Releases | 已签名，tag 已推送，Release 草稿已建、未发布 |
| 1.0.2 | 3 | `cac2f8b7266fcbd8baf48dbba3fecf7f5727b8ca` | — | GitHub Releases | 未发布；本地未签名候选，已由 1.1.0 取代 |
| 1.1.0 | 4 | `8c916664acf3b8b813ede704f53916d3728f6322` | `v1.1.0` | GitHub Releases | 已签名，tag 已推送，GitHub Release 已发布；门禁与模拟器双语仪器测试通过，真机未验收（维护者确认不做） |
| 1.2.0 | 5 | `27c7cb01dd54e58c1a7455eff88da790e0233a50` | `v1.2.0` | GitHub Releases | 已签名，tag 已推送，GitHub Release 已发布；Docker 门禁（含 androidTest 编译）与模拟器双语仪器测试通过，真机未验收（维护者确认跳过） |
| 1.3.0 | 6 | `fee887d72f540efba5280ed7dec1996d436b9bf6` | `v1.3.0` | GitHub Releases | 已签名，tag 已推送，GitHub Release 已发布；Docker 门禁（含 androidTest 编译）、许可证检查与文档检查通过，模拟器验收继承自 `e054d5d` 基线，真机项留待发版后实测 |
| 1.3.1 | 7 | `fc40a3a0b830263060f36b6aeace219e6cd60213` | `v1.3.1` | GitHub Releases | 已签名，tag 已推送，GitHub Release 已发布；Docker 门禁（含 androidTest 编译）、许可证检查、文档检查与模拟器双语全量仪器测试（169/169 & 43/43）通过，真机项留待发版后实测 |
| 1.3.2 | 8 | `fe6d306c59019c1ed1aea87eebef615693354a67` | `v1.3.2` | GitHub Releases | 已签名，tag 已推送，GitHub Release 已发布；Docker 门禁（含 androidTest 编译与 lintDebug）、许可证检查与文档检查通过，模拟器双语全量仪器测试继承自同代码基线 `0abdc12`（169/169 & 43/43），真机项留待发版后实测 |
| 1.3.3 | 9 | `be9407ae1d2bd698e9e0f845f8784205e1ed105d` | `v1.3.3` | GitHub Releases | 已签名，tag 已推送，GitHub Release 已发布；Docker 门禁（含 androidTest 编译与 lintDebug）、许可证检查与文档检查通过，模拟器双语全量仪器测试继承自同代码基线 `9788327`（169/169 & 43/43），真机项留待发版后实测 |
| 1.4.0 | 10 | `0757f2ada2345bb2a71479762986186ae4d63a19` | `v1.4.0` | GitHub Releases | 已签名，tag 已推送，GitHub Release 已发布；Docker 门禁（含 androidTest 编译与 lintDebug）、产物版本一致性、许可证检查与文档检查通过，模拟器双语全量仪器测试继承自同代码基线 `72b9c18`（170/170 & 44/44），真机项留待发版后实测 |
| 1.5.0 | 11 | `535e6773244a38af8ff5228bd96ed2b85f8c8afc` | `v1.5.0` | GitHub Releases | 已签名，tag 已推送，GitHub Release 已发布；Docker 门禁（含 androidTest 编译与 lintDebug）、产物版本一致性、许可证检查与文档检查通过，模拟器双语全量仪器测试继承自同代码基线 `ea0d0dd`（170/170 & 44/44），真机项留待发版后实测 |

本表是发布记录的唯一清单；没有表行、没有 tag、没有签名指纹的版本，不得对外称为“已发布”。打 tag 前工作区必须干净（`git status --porcelain` 为空），否则 tag 指向的提交与构建内容不一致。提交 SHA 列在打 tag 前填 RC_SHA；APK SHA-256 与证书指纹记入 §5.5。发布日期以 GitHub Release 或 tag 的时间为准，不另设列。

## 3. Tag 命名与创建
### 3.1 命名
格式是 `v` + `versionName`，例如 `v1.0.1`、`v1.1.0`；预发布是 `v1.0.0-rc.1`。不用缺 `v` 的 `1.0.0`、不用 `release-1.0.0`、不用日期 tag。tag 去掉前缀后必须与 `version.properties` 的 `versionName` 逐字符相等：推 `v*` tag 会触发 `release.yml`，它的第一个失败关闭校验就是这项全等，读不到 `versionName` 或对不上都失败关闭。手动触发 `workflow_dispatch` 没有 tag，这项校验会被跳过，因此不能替代 tag 校验。

### 3.2 创建
用 annotated tag，消息包含 `versionCode`：`git tag -a v1.0.1 -m "1.0.1 (versionCode 2)" <RC_SHA>`。tag 必须指向实际产出签名 APK 的那个提交，并在 §2.5 记录该 SHA；不要在 tag 之后改代码再复用旧 tag。tag 一经推送不可移动、删除或覆盖；构建错误时递增 PATCH 与 `versionCode`，打新 tag。未经维护者授权不创建任何 tag；本地 tag 也只允许在临时 worktree 里演练，演练后删除整个副本。

### 3.3 验证与 CI 联动
验证命令：`git tag --list`、`git show --stat v1.0.1`、`git rev-list -n 1 v1.0.1`（应与 §2.5 记录的 RC SHA 相同）。推送 tag 后 `release.yml` 会重新跑 `:app:testDebugUnitTest`、`:app:lintRelease`、`:app:assembleRelease`；它的 token 是 `contents: read`，不能创建 tag、Release 或上传资产；产物必须是 `*-unsigned.apk`，出现已签名 APK 直接失败。所以推 tag 不等于发布，它只是重跑门禁；正式发布仍走 §8 的人工步骤。以上命令对 `v1.0.1` 执行过：tag 指向 §2.5 记录的提交，`release.yml` 在该 tag 上通过。

## 4. 构建、依赖巡检与可复现性
### 4.1 本地唯一入口
发布候选只用 `docker-build.sh`，不要在宿主机另装 Gradle/Android SDK 起一套。脚本固定 `linux/amd64` 镜像，挂载项目目录、Gradle 缓存卷和 Debug 签名卷；实际执行的是容器内的 `./gradlew`（Gradle 8.11.1，Wrapper 的 `distributionSha256Sum` 固定），不是镜像里的 `gradle` 二进制。脚本会检查 Wrapper 三件套并在需要时补 `+x`；传入任务会替换默认任务，不是追加。宿主机直接跑 `./gradlew` 只适合快速迭代，不作为发布依据。Build Tools 由 `app/build.gradle.kts` 的 `buildToolsVersion = "35.0.0"` 固定，与镜像和 CI 安装的 35.0.0 一致（§1.1）。本地根目录存在 `keystore.properties` 且 `storeFile` 指向仓库外的 keystore 时，脚本会把该 keystore 所在目录只读挂载到容器内 Gradle 解析出的同一路径（§5.3 第 6 条），不把 keystore 或口令拷进仓库或镜像；没有该文件时挂载与未签名默认行为不变。

### 4.2 Release 构建（默认未签名）
```bash
bash docker-build.sh :app:assembleRelease
bash docker-build.sh :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

第二条是完整门。没有 `keystore.properties` 时产物是 `app/build/outputs/apk/release/app-release-unsigned.apk`，未签名，不能安装、不能分发，只能作为签名演练的输入；有该文件且四键齐全、`storeFile` 指向的仓库外文件存在时，`docker-build.sh` 会只读挂载 keystore 所在目录并启用 Gradle 签名，产物是 `app-release.apk`（§5.3 第 6 条）；键不齐或 `storeFile` 缺失仍在配置阶段失败，不会回退到未签名包。构建后现场核对 `output-metadata.json` 的 `versionCode`、`versionName`、`applicationId` 与 `version.properties`、`app/build.gradle.kts` 一致；未签名包可以用 `unzip -l <apk> | grep -E 'META-INF/.*(RSA|DSA|EC|SF)$'` 无输出、`tail -c 4096 <apk> | strings | grep -c 'APK Sig Block 42'` 为 0 来确认。

release 构建类型开启 R8 minify 与资源压缩（`isMinifyEnabled = true`、`isShrinkResources = true`，规则为 `proguard-android-optimize.txt` 与 `app/proguard-rules.pro`），并产出 `app/build/outputs/mapping/release/mapping.txt`。`mapping.txt` 用于还原混淆后的堆栈，必须与对应 APK 一起长期归档，不能作为 Release 资产，也不能进入 `release-materials/`。

`minifiedDebug` 是只用于本地模拟器冒烟的压缩调试变体：沿用 debug 签名且 `isDebuggable = true`，开启 R8 minify 与资源压缩，使用 `proguard-android-optimize.txt` 与 `app/proguard-rules.pro`。androidTest APK 与 app APK 共享运行时库而不自带副本，R8 对 app 裁剪会移除测试运行器与测试代码直接调用的库 API，因此该变体额外使用只含冒烟所需保留规则的 `app/minified-debug-app-rules.pro`（release 不用此文件），androidTest APK 使用 `app/minified-debug-test-rules.pro`。默认 `testBuildType` 仍是 `debug`，传 `-PminifiedSmoke` 时切到 `minifiedDebug`：

```bash
bash docker-build.sh :app:assembleMinifiedDebug :app:assembleMinifiedDebugAndroidTest -PminifiedSmoke
```

产物是 `app/build/outputs/apk/minifiedDebug/app-minifiedDebug.apk` 与 `app/build/outputs/apk/androidTest/minifiedDebug/app-minifiedDebug-androidTest.apk`。它只用于在模拟器上做压缩包的仪器测试冒烟，不得作为发布包，也不能替代 release 真机验证。压缩包的 Compose UI 套件在 AGP 8.7.3 下会依赖大量被 R8 裁掉的 Compose 运行时方法，不适合作为冒烟门槛；本地冒烟在模拟器 `zoterood_shots`（`-wipe-data`）上以 `zh-CN` 与 `en` 各运行 13 个不含 Compose 的仪器测试类共 42 项，完整 150 项仪器测试只在默认 `debug` 变体上双语执行。

冻结候选前必须：工作区干净（`git status --porcelain` 为空），没有构建产物或 APK 入库，仓库里没有 keystore 或口令文件，全树没有硬编码凭据，测试没有被 `@Ignore` 或删除，暂存集里没有二进制。记录里写实际构建的提交（`git rev-parse HEAD`）和产物 SHA-256。候选之后如果只提交了文档，HEAD 与 APK 自报的 revision（`META-INF/version-control-info.textproto`）会不同，但 `app/` 树不变；记录要写明 APK 来自哪一个提交。构建失败时不得靠改版本号、删测试或放宽 lint 来“变绿”，失败原样记录并交维护者。

### 4.3 产物归档
`dist/` 是本地目录（已 gitignore），不进入版本库。往 `dist/` 暂存任何产物时，在同目录维护 `MANIFEST.md`，逐个登记文件名、大小、SHA-256、`versionName`/`versionCode`、`applicationId`、来源提交与生成命令；从 `app/build/` 复制来的文件要注明是否与源文件逐字节一致（`cmp`）。未签名构建的暂存只用于签名演练，文件名带 `-unsigned` 或 `-rehearsal`，不得上传 Release。正式资产的目录与校验和按 §8.2 生成：`SHA256SUMS.txt` 必须按最终资产名在暂存目录内生成，`gh release create` 按 basename 上传，直接用仓库内相对路径生成会让下载后的 `shasum -c` 找不到文件。旧产物移走时清单与 `SHA256SUMS` 同步作废。

### 4.4 CI 的 release 工作流
`release.yml` 在 `v*` tag 或手动触发时运行，环境是 `ubuntu-latest`、JDK 17、API 35 + Build Tools 35.0.0，构建命令与 §4.2 完整门一致。tag 触发时它先校验 tag 与 `versionName` 一致（手动触发会跳过，见 §3.1），再确认 `app/build/outputs/apk/release` 里恰好一个 APK 且以 `-unsigned.apk` 结尾，然后用 `cmp` 确认 `app/src/main/assets/licenses/` 的五个副本与仓库源文件逐字节一致，并从 APK 解包 `assets/licenses/` 的六个条目逐一比较；任一缺失或不同都失败。随后把未签名 APK、`LICENSE`、`NOTICE`、三份第三方文本和 `SHA256SUMS.txt` 暂存到 `release-materials/`，校验和覆盖暂存目录内除 `SHA256SUMS.txt` 自身外的全部资产文件，并运行 `scripts/license-check.sh --runner gradle`：把 `releaseRuntimeClasspath` 的坐标集合与 `NOTICE` §3.1/§3.2 双向比对，并把 APK 内 OkHttp 的 PSL NOTICE 与仓库副本逐字节比较。这道门禁排在 APK 与 mapping 两类可下载产物之前：它失败时既没有可下载的 APK，也不会留下 mapping 产物。通过后先上传 workflow artifact `zoterood-release-unsigned-apk`（保留 14 天），再运行独立的 `Upload release mapping` 步骤，上传 artifact `zoterood-release-mapping`（路径 `app/build/outputs/mapping/release/mapping.txt`，`if-no-files-found: error`，保留 14 天）；两者都不是 Release 资产。mapping 上传步骤不带 `if`，只有 license gate 与 APK 上传等前面的步骤全部成功才会执行；`mapping.txt` 不进入 `release-materials/`、`SHA256SUMS.txt` 或 Release 资产。测试与 lint 报告仍带 `always()`，排在最后，成败都会上传。CI 只构建未签名 release，不构建 `minifiedDebug`；压缩调试变体只在本地模拟器冒烟（§4.2）。CI 不加载 keystore、不签名、不发布，`permissions: contents: read` 保证它不能创建 tag 或 Release。两个 workflow 中的全部 Actions 都按完整 commit SHA 固定，并在行尾注释保留对应版本号（`actions/checkout`、`actions/setup-java`、`android-actions/setup-android`、`actions/upload-artifact`），不依赖浮动 tag；只读权限与不签名、不发布的边界保持不变。

### 4.5 依赖巡检
用完整的 `releaseRuntimeClasspath` 报告：`->` 取箭头后的版本，忽略 `(c)` 约束行，折叠 `(*)` 重复，KMP 根坐标与 `-android`/`-jvm` 变体都保留，按精确版本查 OSV `querybatch`，并带一个已知脆弱版本作正控制。最近一次完整清单是 115 个坐标，POM 许可均属 Apache-2.0 家族，OSV 查询 0 命中；0 命中只说明 OSV 索引没有匹配，不等于没有漏洞。debug/test/ksp/构建插件不在 release 运行时范围；NVD、Android Security Bulletin 和厂商公告没有覆盖；OSV 对 AndroidX 与 Google Maven 的覆盖也不完整。R8 与资源压缩只影响打包进 release APK 的类与资源，不改变 `releaseRuntimeClasspath` 的坐标集合，依赖巡检与 `NOTICE` §3.1/§3.2 的双向比对口径不变；`minifiedDebug` 只是本地冒烟变体，不属于 release 运行时依赖清单。

**凭据存储依赖与迁移窗口**：活动凭据存储 `KeystoreSecretStore` 只使用 Android Keystore 与 Java 标准库（256 位 AES-GCM、随机 nonce、AAD 绑定版本与密钥代号），不使用 `androidx.security:security-crypto`、Tink 或 Gson 写入新凭据。`androidx.security:security-crypto:1.1.0-alpha06`（含它带入的 `com.google.crypto.tink:tink-android:1.8.0` 与 shaded protobuf、`com.google.code.gson:gson:2.8.9`）在本轮保留一个版本，仅作为旧容器 `zotero_od_secure_secrets.xml` 的只读迁移读取器；本轮不改 `app/build.gradle.kts` 依赖列表，不移除三个零引用依赖。依赖漏洞核查结论沿用上面的有界证据：`releaseRuntimeClasspath` 115 个坐标、POM 许可属 Apache-2.0 家族、OSV `querybatch` 0 命中并带已知脆弱版本正控制；本地可查证据未发现可复现 CVE，但 NVD、Android Security Bulletin 与厂商公告未覆盖，OSV 对 AndroidX 与 Google Maven 的覆盖不完整，0 命中不等于没有漏洞。`NOTICE` §7.6 仍把 security-crypto、Tink 与 Gson 列为分发前的安全复核项。后续版本移除该依赖、更新 `NOTICE` 与随包 `app/src/main/assets/licenses/NOTICE`、以及许可核对脚本的预期变更，都必须经维护者确认，并重跑依赖清单、POM 许可抓取、OSV 查询与 `scripts/license-check.sh`。

`scripts/license-check.sh` 把依赖清单与 `NOTICE` 的坐标做双向集合比对，并把 APK 内的 OkHttp PSL NOTICE 与副本逐字节比较；`release.yml` 在每次 release 构建后执行它。依赖一旦变化，要重新列坐标、重抓 POM 许可证、重跑 OSV，并重新核对 APK 的 `META-INF` 版本标记与 dex。从候选冻结到 Release 发布之间不接受非安全依赖升级；安全升级需维护者批准，重跑完整门禁和相关设备用例，并在 `CHANGELOG.md` 记录。发布后一周内只接受阻断级或高优先级修复，不做常规升级。

### 4.6 可复现性
同一条构建链路下两次 `assembleRelease` 得到的 APK 不是字节级可复现：`baseline.prof` 与 `classes2.dex`、`classes3.dex` 三个条目不同，按字节比较的大比例差异主要是首个差异之后的偏移错位，条目级只有这三个不同。两次构建的容器、SDK 与依赖缓存状态是否完全一致没有独立验证，“同一环境”只指同一工作流构建链路；结论只能表述为“该链路下两次构建字节不同”。发布校验不能靠重新构建比对 SHA-256，应以签名证书指纹、对外公布的 APK SHA-256 和下载后复核为准；若要把可复现当门禁，先做清空 Gradle 缓存、禁用 build cache 的 clean build A/B，再决定是否写进流程。

## 5. 签名边界：演练证书与正式 keystore
### 5.1 现状
仓库内没有 keystore、没有口令文件，但有可选的 `signingConfigs.release`：根目录 `keystore.properties` 存在且 `storeFile`、`storePassword`、`keyAlias`、`keyPassword` 四个键齐全时启用；缺键或 `storeFile` 指向的文件不存在都会让配置阶段失败，不会回退到未签名、debug 或演练证书。文件不存在时 `assembleRelease` 仍产出未签名包。正式 keystore 与演练证书都由维护者保管在仓库外。任何“已签名”的说法都必须附 `apksigner verify --print-certs` 输出，否则不成立。

### 5.2 演练证书（仅内部验证签名路径）
用途是验证“签名 → 校验 → 同签名覆盖安装”的机械流程，不是发布证书。演练前必须移除根目录的 `keystore.properties`：该文件存在且四键齐全时，`docker-build.sh` 会按 §5.3 第 6 条只读挂载外部 keystore 并在 Gradle 构建中直接启用签名，`assembleRelease` 不再产出未签名包，手工签名就没有输入了。演练证书不在仓库内，由维护者提供；不得为了省事把它拷进仓库，`.gitignore` 忽略 `*.jks`/`*.keystore` 只是兜底。`apksigner` 随构建镜像提供，路径是 `/opt/android-sdk/build-tools/35.0.0/apksigner`（`1.0.1` 候选的对齐、签名和校验用的都是这个目录下的 `zipalign` 与 `apksigner`）。

手工 `apksigner` 的 `docker run` 不经过 `docker-build.sh`，签名时必须自行把证书目录只读挂进容器；按“对齐 → 签名 → 校验”执行，工具都在同一镜像的 `/opt/android-sdk/build-tools/35.0.0/` 下：

```bash
docker run --platform linux/amd64 --rm -v "$PWD:/workspace" -w /workspace zoterood-android-builder:latest /opt/android-sdk/build-tools/35.0.0/zipalign -P 16 -f -v 4 app/build/outputs/apk/release/app-release-unsigned.apk dist/zotero-reader-1.0.1-rehearsal-aligned.apk
docker run --platform linux/amd64 --rm -v "$PWD:/workspace" -v "<证书目录>:/keystore:ro" --env-file "<口令文件>" -w /workspace zoterood-android-builder:latest /opt/android-sdk/build-tools/35.0.0/apksigner sign --ks /keystore/<证书文件> --ks-key-alias <alias> --ks-pass env:REHEARSAL_STORE_PASS --key-pass env:REHEARSAL_KEY_PASS --out dist/zotero-reader-1.0.1-rehearsal.apk dist/zotero-reader-1.0.1-rehearsal-aligned.apk
docker run --platform linux/amd64 --rm -v "$PWD:/workspace" -w /workspace zoterood-android-builder:latest /opt/android-sdk/build-tools/35.0.0/apksigner verify --verbose --print-certs dist/zotero-reader-1.0.1-rehearsal.apk
```

口令只经环境变量或交互输入，不写进仓库、脚本、日志、issue 或 release notes。

演练签名链路已经走通：未签名 release APK 经 `zipalign` 与演练证书 `apksigner sign` 后，`apksigner verify` 退出码为 0，v2/v3 为 true、v1 为 false、`debuggable` 为 false；这只证明机械路径可用，演练包不可分发，也不能证明正式证书、可安装/升级或 16 KB 页面设备兼容。文件名必须含 `rehearsal`，不得改名冒充正式包，不得上传 Release、不得分发、不得作为真实用户升级链的基线、不得把指纹写进正式记录。

### 5.3 正式 keystore
**边界**：正式 keystore 与口令放在仓库外，至少两份离线备份，其中一份放在异地；定期在干净的机器上做一次恢复验证。签名是维护者的离线步骤，不要把密钥放进 CI secrets；正式证书一旦用于公开发布就不能更换（Android 以证书识别应用身份），丢失即无法再发布同包名更新。接入方式已实现：把 keystore 放在仓库外，`storeFile` 写绝对路径或相对项目根的路径；`cp keystore.properties.example keystore.properties` 填入真实值，该文件已 gitignore，不得提交、上传 CI 或贴进 issue 与日志。四个键缺任一都会在配置阶段失败，错误信息只含键名与路径，不回显口令。交接时还要书面确认证书有效期与是否启用 v3 签名 / Play App Signing：启用 Play App Signing 后 Google 持有分发密钥，本地 keystore 只是上传密钥，商店包与本地签名包的证书指纹不同，§5.5 与 §8.2 要注明核对的是哪一个；v3 关系到后续能否轮换签名密钥，证书到期前就要安排迁移，因为换证书等于换应用身份、无法原位升级。

1. 构建：`bash docker-build.sh :app:assembleRelease`。有签名配置时产物是 `app-release.apk`，没有该文件时是 `app-release-unsigned.apk`；通过 Docker 时，只要 `storeFile` 存在，脚本会只读挂载仓库外 keystore 目录并启用 Gradle 签名（第 6 条）。
2. 验证并记录：`apksigner verify --verbose --print-certs <apk>`，指纹与 DN 记入证书记录（§5.5）。
3. 确认 `debuggable=false`、包名与版本正确，并解包确认没有 keystore、mapping 或 androidTest APK（§8.2）。
4. CI 不签名；`release.yml` 出现已签名 APK 会失败。
5. 正式包只能由维护者离线签名，签名环境要有 Android SDK 的 `apksigner`/`zipalign`。
6. **Docker 下的外部 keystore（只读挂载）**：`app/build.gradle.kts` 只认根目录的 `keystore.properties`，文件存在时要求四键齐全且 `storeFile` 真实存在，否则配置阶段就失败（§5.1）。为避免本地配置让 Docker 下任何任务（包括单元测试和 lint）都报 `storeFile does not exist`，`docker-build.sh` 在宿主机上只解析该文件的 `storeFile`（不打印、不导出，也不读取其余键用于容器参数）：只要 `keystore.properties` 未被 git 跟踪且 `storeFile` 指向的文件真实存在，脚本就把它所在目录以只读方式挂载到容器内 Gradle 解析出的同一路径——绝对路径原样映射，相对项目根的路径按 `/workspace` 解析（例如 `../outside-keystore/release.jks` 挂到 `/outside-keystore:ro`）。脚本不把 keystore 或口令拷进仓库或镜像，`docker build` 上下文仍只有 `docker/`，也不向容器传口令环境变量；建议把 keystore 放在只含证书的独立目录，因为容器能看到该目录下的其他文件。没有 `keystore.properties` 时行为不变，仍产出未签名包；文件存在但 `storeFile` 缺失或键不齐时脚本不添加挂载，由 Gradle 在配置阶段失败关闭，不会静默回退未签名；`keystore.properties` 被 git 跟踪时脚本拒绝自动挂载并给出警告，防止仓库内文件把宿主任意目录带进容器；相对路径解析到容器根目录（如 `../release.jks`）时脚本直接报错，提示改用绝对路径或带子目录的相对路径。离线手工签名路径仍然保留：移除 `keystore.properties` 后 `bash docker-build.sh :app:assembleRelease` 得到未签名包，再在同一构建镜像里只读挂载证书目录手工执行“对齐 → 签名 → 校验”（§5.2）；`release.yml` 仍不加载 keystore、不签名、不发布。`1.0.1` 的候选是手工签名路径产出的（§5.5）。不要为了绕开它把 keystore 拷进仓库目录，哪怕是已 gitignore 的 `dist/`。

### 5.4 可分发判定
未签名包不能安装也不能分发；Debug 证书只用于 debug 包，不能分发；演练证书可以安装，但只能用于本机升级演练；只有正式 keystore 签名、通过 §8.2 的签名与打包检查及 §9 的设备验收、并经维护者授权的包才能分发给用户和上传 GitHub Release。

### 5.5 证书与产物记录
每个正式候选记录：证书 SHA-256 指纹、DN、有效期、alias、`versionName`/`versionCode`、APK SHA-256、构建提交 SHA、构建命令、构建人。演练证书另表记录并标注 `REHEARSAL`，不得混入正式指纹。

| versionName / versionCode | 构建提交 SHA | 证书 DN / alias | 证书 SHA-256 指纹 | 正式签名 APK SHA-256 |
|---|---|---|---|---|
| `1.0.1` / `2` | `d2b5f75167867ff644155178265756610822711d` | `CN=lionelsy, O=Zotero Reader` / `zoteroreader`（RSA 4096，v2/v3，有效期 10000 天） | `10fe826f5768c8638fee0b19655e05d61a2acab45c8f7d9e6e091abe115fe9cc` | `63bc0f7281f0fd1b399b06ef61e22a3c5e3f270c0f410778477fa7cfa4b1e00f` |
| `1.1.0` / `4` | `8c916664acf3b8b813ede704f53916d3728f6322` | `CN=lionelsy, O=Zotero Reader` / `zoteroreader`（RSA 4096，v2/v3，有效期 10000 天） | `10fe826f5768c8638fee0b19655e05d61a2acab45c8f7d9e6e091abe115fe9cc` | `cd2cbe74d1f0aebbcbe986420070be05e0c9a874322c5c123c4fabdd37cb30ea` |
| `1.2.0` / `5` | `27c7cb01dd54e58c1a7455eff88da790e0233a50` | `CN=lionelsy, O=Zotero Reader` / `zoteroreader`（RSA 4096，v2/v3，有效期 10000 天） | `10fe826f5768c8638fee0b19655e05d61a2acab45c8f7d9e6e091abe115fe9cc` | `5503fbff08d97d3832c8ab2ccd0e3c0c2c0be26c16cff885c2cd12939b6e669d` |
| `1.3.0` / `6` | `fee887d72f540efba5280ed7dec1996d436b9bf6` | `CN=lionelsy, O=Zotero Reader` / `zoteroreader`（RSA 4096，v2/v3，有效期 10000 天） | `10fe826f5768c8638fee0b19655e05d61a2acab45c8f7d9e6e091abe115fe9cc` | `9b13930f868a80f68ac26d9b4def20ea3f9e56c7787eea97ce6694bd034f7c3d` |
| `1.3.1` / `7` | `fc40a3a0b830263060f36b6aeace219e6cd60213` | `CN=lionelsy, O=Zotero Reader` / `zoteroreader`（RSA 4096，v2/v3，有效期 10000 天） | `10fe826f5768c8638fee0b19655e05d61a2acab45c8f7d9e6e091abe115fe9cc` | `e052cb0db80cbfeffd7fe7a19acdda1c9db7fcacb1784380b69c9b9dedc25b25` |
| `1.3.2` / `8` | `fe6d306c59019c1ed1aea87eebef615693354a67` | `CN=lionelsy, O=Zotero Reader` / `zoteroreader`（RSA 4096，v2/v3，有效期 10000 天） | `10fe826f5768c8638fee0b19655e05d61a2acab45c8f7d9e6e091abe115fe9cc` | `298ba879f044bcfec3c549d6b6d202c85613c4e662d9df9fb58f5dc12e9cfcaf` |
| `1.3.3` / `9` | `be9407ae1d2bd698e9e0f845f8784205e1ed105d` | `CN=lionelsy, O=Zotero Reader` / `zoteroreader`（RSA 4096，v2/v3，有效期 10000 天） | `10fe826f5768c8638fee0b19655e05d61a2acab45c8f7d9e6e091abe115fe9cc` | `4ca06126b562dbc78948cc3924a8d259723f288b8403e41a350bfdb873351d0b` |
| `1.4.0` / `10` | `0757f2ada2345bb2a71479762986186ae4d63a19` | `CN=lionelsy, O=Zotero Reader` / `zoteroreader`（RSA 4096，v2/v3，有效期 10000 天） | `10fe826f5768c8638fee0b19655e05d61a2acab45c8f7d9e6e091abe115fe9cc` | `1d937cac8860adba70c1c3b6d28302b0010903f4e5a4ea139263ab7ab8a3bfdc` |
| `1.5.0` / `11` | `535e6773244a38af8ff5228bd96ed2b85f8c8afc` | `CN=lionelsy, O=Zotero Reader` / `zoteroreader`（RSA 4096，v2/v3，有效期 10000 天） | `10fe826f5768c8638fee0b19655e05d61a2acab45c8f7d9e6e091abe115fe9cc` | `a68ac3d6ebb057136b6bcd844718ad897c647941ba7ad4e447ba6dc201e4b5fd` |

## 6. 同签名原位升级
### 6.1 条件
`adb install -r`（或系统更新）能保留数据，必须同时满足：`applicationId` 相同；签名证书相同（同一 keystore + 同一 alias）；新包 `versionCode` 不小于已安装值；不是 `debuggable` 与正式包混装。缺任一条，Android 会拒绝安装或要求卸载。

### 6.2 升级矩阵
| 已安装 → 新包 | 结果 | 本地数据 |
|---|---|---|
| Debug → 正式签名 | `INSTALL_FAILED_UPDATE_INCOMPATIBLE`（证书不同） | 必须卸载，全部丢失 |
| 演练签名 → 正式签名 | 同上 | 必须卸载，全部丢失 |
| 正式 v10 → 正式 v11（同证书，versionCode 递增） | `adb install -r` 成功 | 保留 |
| 正式 v11 → 正式 v10（versionCode 回退） | `INSTALL_FAILED_VERSION_DOWNGRADE` | 不允许；不要用 `-d` 绕过 |

debug 包用的是 Docker 卷 `zoterood-android-debug-home` 里的 debug 密钥，与任何演练或正式证书都不同，因此 debug 用户不存在原地升级到正式版的路径（改名前的旧用户见 §7）。

### 6.3 演练步骤（尚未执行）
首次发布没有上一版，演练需要两个同包名、同签名、`versionCode` 严格递增的包。两条路：在临时 worktree 里用同一 Docker debug 卷构建两个 debug 包（能 `run-as` 自动比对，但不证明 release 签名），或用同一演练证书签两个 release 包（`debuggable=false`，没有 root adb 只能人工核对）。同版本覆盖不算升级；`install -r -d` 也绕不过证书不同。发布仓库的 `version.properties` 不得为演练改动，用临时 worktree，结束后删除。在 worktree 的 `version.properties` 里先把 `versionCode` 保持当前值构建基线包，再改成当前值 + 1（现在是 11 → 12）构建候选包，两次都执行 `bash docker-build.sh :app:assembleRelease`；走 debug 路线时对应 `:app:assembleDebug`。真机步骤是 `adb install` 基线包、写入种子数据、`adb install -r` 候选包，再用 `adb shell dumpsys package io.github.lionelsy.zoteroreader | grep -E "versionCode|versionName"` 核对版本。

种子至少要有 1 篇带 PDF 的文献、已读标记、非零阅读页码和已缓存 PDF。升级后逐字节比较 `isRead`、`lastReadAt`、`lastReadPage`、`totalPages`、`localCachePath` 与 `pdf_cache` 文件，并在飞行模式下打开 PDF；凭据只确认仍为掩码或仍登录。任一状态变化即失败；无 root 读不到数据库时只能记“未覆盖”，不能记通过。通过标准是安装成功、版本号为新值、种子数据全部保留。

### 6.4 Docker Debug 签名卷
`zoterood-android-debug-home` 保存现有 debug 签名私钥。删除该卷会让之后所有 debug 包换证书，连 debug 增量更新也必须先卸载；任何“清理 Docker”操作都不得删除它，交接时明确保管人。

## 7. 旧 Debug 用户：卸载风险
### 7.1 风险事实
存在两类旧用户，不能混为一谈。**改名前安装的包**：`applicationId` 与现在的 `io.github.lionelsy.zoteroreader` 不同，是两个应用；桌面名都叫 `Zotero Reader`，装上正式版会同时出现两个图标。新包不会覆盖它，它导出的配置备份带着旧包名，新应用拒绝导入（提示“这个备份来自另一个应用，不能导入”）。这批用户只能卸载旧应用，重新填写 Zotero API Key、Azure Client ID，重新登录 OneDrive、重新授权本地文件夹并全量同步。**改名后的同包名 debug 包**：`applicationId` 相同但证书不同，覆盖安装会失败，路径是先导出配置备份、卸载、安装正式版后导入。

配置备份是 PBKDF2-HMAC-SHA256 加 AES-256-GCM 的加密容器，当前为格式版本 2（仍可导入第 1 版备份），口令至少 8 位，默认文件名是 `zoterood-backup-<yyyyMMdd-HHmm>.zoterood`，MIME 为 `application/octet-stream`。备份里默认有 Zotero Key 与账号、OneDrive Client ID / 云端路径 / 刷新令牌 / 账号显示信息，以及缓存上限、自动标签、夜间反色、纸色、屏幕常亮、双击智能适宽六项阅读偏好；导出时可勾选「包含本地阅读进度」，此时额外带条目的已读标记与最后阅读时间、附件的页码与总页数、折叠/固定分组 key（只有标识符、数字与布尔值）。任何情况下都不含文库、笔记、批注、PDF 或本地文件夹授权。导入带进度的备份时，分组状态立即与本机取并集，条目与附件只补到本机还没有进度的行；文库未同步到的行暂存在 `filesDir/imported-reading-progress.json`，下一次同步成功后补回，只删掉已匹配的键；进度只认备份里的 `zotero.userId`，账号不同则不应用。恢复的是刷新令牌而不是访问令牌，导入后第一次调用 Graph 会重新取 token；换机或重装后本地文件夹授权要重新选择。导入另一个 Zotero 账号的备份必须先确认，确认后会清除本地文库、已读标记、阅读位置和已下载 PDF；上一个账号的已读标记与阅读位置不会带入新账号；备份里的进度属于做出备份的账号，要用该账号导入才能恢复。文库与阅读进度不能从服务器恢复，PDF 需重新下载。

两个应用同时存在时都会响应 `zoterood://oauth/callback`，浏览器可能要求选择应用；改名前的用户应卸载旧应用。卸载会删除 Room 文库、笔记与批注、`files/pdf_cache/` 下的 PDF、SAF 授权、`isRead`/`lastReadPage` 等阅读进度，以及导入进度的暂存文件；文库、PDF 和授权可以重新同步、重新下载、重新授权。**阅读进度只有在卸载前导出过、勾选了「包含本地阅读进度」的备份，才能在用同一个 Zotero 账号导入后恢复：分组的折叠与固定状态立即恢复，已读标记与页码在文库同步完成后补回；没有这样的备份时无法恢复。** 配置备份的导出、卸载、重装、导入往返尚未在真机上验证。

### 7.2 发布说明必须包含的告知
> **从旧 Debug 版升级须知**：旧 Debug 版使用调试证书，无法覆盖安装正式版，需要卸载后重装。卸载前请先分清你装的是哪一种：
>
> - **升级后桌面出现两个“Zotero Reader”**：说明你装的是改名前的版本。它是另一个应用，新版本不会覆盖它；它导出的配置备份**不能**导入新版本。请卸载旧应用、安装新版本，然后重新填写 Zotero API Key、Azure Client ID，重新登录 OneDrive、重新授权本地文件夹并全量同步。
> - **只安装过当前包名的 Debug 版**：卸载前先到设置页「配置备份（重装 / 换机）」导出加密备份，安装正式版后导入，可恢复 Zotero Key、OneDrive 登录与阅读偏好；导出时勾选「包含本地阅读进度」，还可以用同一个 Zotero 账号导入：分组的折叠与固定状态立即恢复，已读标记与页码在文库同步完成后补回。
>
> 两种情况下的卸载都会删除本地文库、笔记与批注、已下载 PDF、本地文件夹授权和阅读进度。文库与 PDF 可以重新同步、重新下载，本地文件夹可以重新授权；**阅读进度（已读标记、上次阅读页码）只有卸载前导出过、勾选了进度的备份能恢复，没有这样的备份时无法恢复**。

> **从 1.1.0 或更早的正式版覆盖升级**：覆盖安装不需要卸载，本地数据保留。本版首次启用 R8 压缩，并把已保存的凭据移到新的加密容器（升级后首次启动自动迁移，设计上不需要重新登录）；这两项都还没有真机验收，覆盖安装前建议先到设置页「配置备份（重装 / 换机）」导出一份加密备份，需要保留阅读进度时勾选「包含本地阅读进度」。

### 7.3 支持口径
不要建议用户“直接覆盖安装”，也不要建议 `adb install -r -d`；证书不同，强制降级参数无效。不要引导用户清除应用数据来“修复”升级失败，那同样会丢数据。不要让改名前的用户尝试“先导出再导入”，他们的备份导不进新应用，直接按“重新配置”引导。不要建议两个应用长期并存。不得把 debug APK 作为 Release 资产。若要让 debug 与正式包共存，需要改 `applicationId`（如加 `.debug` 后缀），这会牵动 OAuth 回调归属与升级策略，必须单独立项。

## 8. GitHub Releases 与商店渠道
### 8.1 前置条件
缺一不可：§9 清单已按发布类型完成并有证据（或维护者书面豁免）；正式签名 APK 已通过 `apksigner`、`aapt`、`apkanalyzer`、`zipalign` 检查；维护者明确授权 push、tag 和创建 Release；`origin` 已配置；§2.5 记录已填、release notes 已按 §7.2 写好；LICENSE、NOTICE、`third_party/licenses/` 全文与隐私文本已签收，`release.yml` 的 APK 内许可校验通过；工作区干净、tag 与 `versionName` 一致、`release.yml` 在同一 tag 上通过（§3.3）。

### 8.2 步骤
1. 冻结候选并记录 SHA（`git status --porcelain` 为空，`git rev-parse HEAD` 记为 RC_SHA，与 §2.5 一致）；把正式签名的 APK（Gradle 产物或 §5.3 的手工签名输出）复制为 `dist/zotero-reader-1.0.1.apk`（资产名统一为 `zotero-reader-<versionName>.apk`），校验签名包、确认许可证已打进 APK：

```bash
apksigner verify --verbose --print-certs dist/zotero-reader-1.0.1.apk
aapt dump badging dist/zotero-reader-1.0.1.apk
apkanalyzer manifest debuggable dist/zotero-reader-1.0.1.apk
zipalign -c -P 16 -v 4 dist/zotero-reader-1.0.1.apk
unzip -Z1 dist/zotero-reader-1.0.1.apk | grep '^assets/licenses/'
```

期望：`apksigner` 显示正式证书 DN 与指纹以及 `Verifies`；`aapt` 显示 `package: name='io.github.lionelsy.zoteroreader' versionCode='2' versionName='1.0.1'`；`apkanalyzer` 输出 `false`；`zipalign` 退出码 0；`unzip` 列出 `assets/licenses/` 的六个文件：`LICENSE`、`NOTICE`、`MPL-2.0.txt`、`okhttp-publicsuffix-NOTICE.txt`、`protobuf-BSD-3-Clause.txt`、`INDEX.txt`。`apksigner` 可能把 v1 记为 `false` 而 v2/v3 为 `true`；`minSdk 26` 的实际安装路径是 v2/v3，v1 为 false 不代表不能安装。`zipalign -c -P 16` 只证明 zip 内未压缩条目的 16 KB 对齐，不等于 16 KB 页面设备兼容；还要看 ELF `PT_LOAD` 的 `p_align`、`extractNativeLibs=false`，并在 16 KB 设备上实际安装运行。

R8 开启后 release 堆栈里的类名与方法名可能被混淆。发布候选必须从产出该 APK 的同一次 `assembleRelease`、同一构建提交归档 `app/build/outputs/mapping/release/mapping.txt`，与 `versionName`/`versionCode`、构建提交和正式 APK 的 SHA-256 一起本地长期保存，不得公开上传。CI 的 `zoterood-release-mapping` artifact 只保留 14 天，只供短期取回，长期归档由维护者离线完成。`mapping.txt` 不属于 7 个 Release 资产，不进入 `dist/release-materials/`、`SHA256SUMS.txt` 或 `gh release create` 参数；它只留在构建输出目录，不随 APK 打包。

2. 解包核对，避免把不该有的东西发出去：权限集合与 `app/src/main/AndroidManifest.xml` 一致（`INTERNET`、前台服务、通知权限，没有存储、相机、位置等）；ABI 为 `arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64`，每个 ABI 只有 `libandroidx.graphics.path.so`；`debuggable=false`；zipalign 通过；没有 keystore、mapping 或 androidTest APK。`kotlin-tooling-metadata.json`、`META-INF/version-control-info.textproto`（记录源码 revision，`local_root_path` 是占位符）、`DebugProbesKt.bin`、`assets/dexopt/baseline.prof`、`META-INF/*.version` 都是正常构建或库元数据，不是泄漏或 debug 标志。

3. 按最终资产名暂存：把 APK、`LICENSE`、`NOTICE`、`third_party/licenses/` 下的三份文本复制到 `dist/release-materials/`，在该目录内用 `shasum -a 256` 生成 `SHA256SUMS.txt`（文件名不带目录前缀，否则下载后 `shasum -c` 找不到文件）。

4. 打 annotated tag 并推送（只在授权后）：`git tag -a v1.0.1 -m "1.0.1 (versionCode 2)" "$RC_SHA"`，然后 `git push origin main` 与 `git push origin v1.0.1`。推 tag 会触发 `release.yml`（§3.3），等它通过；它产出的未签名 APK 不是 release 资产，但其中的许可证文本可以直接取用。

5. 创建 draft（release notes 先存为 `dist/release-notes-1.0.1.md`）：

```bash
cd dist/release-materials
gh release create v1.0.1 --draft --title "Zotero Reader 1.0.1" --notes-file ../release-notes-1.0.1.md \
  zotero-reader-1.0.1.apk LICENSE NOTICE MPL-2.0.txt \
  okhttp-publicsuffix-NOTICE.txt protobuf-BSD-3-Clause.txt SHA256SUMS.txt
```

要附的文件固定为 7 个：正式签名 APK、`LICENSE`、`NOTICE`、`MPL-2.0.txt`、`okhttp-publicsuffix-NOTICE.txt`、`protobuf-BSD-3-Clause.txt`、`SHA256SUMS.txt`。不要附未签名包、演练包、debug 包或 CI artifact。`PRIVACY.md` 默认不在这 7 个之内；只有把它作为资产上传，Release 里才会有它的下载链接（仓库内 tag 链接要求仓库公开），这两种链接都不等于已部署的独立隐私政策页面，Play 是否接受需与审核确认。若决定附加，本处、`NOTICE` 的资产数与 `release.yml` 的步骤摘要要一起改。预发布加 `--prerelease`，且 tag 与 `versionName` 必须带同样的后缀；应用内「检查更新」只读 `GET /repos/<owner>/<repo>/releases/latest`，草稿和 pre-release 不会被它看到。

6. 审核 draft：`gh release view v1.0.1`，确认资产正好 7 个且没有多余的包、`versionName`/`versionCode`/tag 三者一致、release notes 含 §7.2 的两类旧用户告知与许可证/隐私/已知限制、证书指纹与记录一致；再把全部资产下载到空目录，`shasum -a 256 -c SHA256SUMS.txt` 通过。然后发布（维护者逐项授权后）：`gh release edit v1.0.1 --draft=false`；发布后从页面重新下载 APK，核对 SHA-256、`apksigner` 指纹、包名与版本，并本地归档原件。

### 8.3 禁止
不得用 `gh release create` 上传未签名包、演练签名包、debug 包或 CI artifact；不得先发布后补检查；不得把 draft 当“已发布”对外宣传；不得在没有 tag 的情况下创建 Release，也不得移动或删除已发布 tag、静默替换已上传资产。未经维护者授权，不得执行上述任一 push/tag/release 命令。

### 8.4 F-Droid 与 Google Play
F-Droid 用仓库自己的密钥签名，和 GitHub 正式证书不同；同一个 `applicationId` 换到 F-Droid 或反向必须卸载重装，应用内配置备份只恢复凭据与偏好。metadata 需要公开的 `SourceCode`、`Repo`、`IssueTracker`、完整 40 位 commit SHA（不能用分支或 tag 名），以及与审核者确认的 `AntiFeatures`；`fdroid build` 默认用构建服务器的 Gradle，不会自动使用仓库 wrapper，镜像可达性与工具链版本要实际验证。字节级可复现尚未成立，不能把 GitHub APK 的哈希当作 F-Droid APK 的哈希。

Google Play 需要公网隐私政策 URL、Data safety 表单和审核员可用的登录凭据；没有公共 OneDrive Client ID 时，审核员无法按普通用户路径完成 PDF 流程。新个人开发者账号还需要先做封闭测试；`targetSdk` 也要满足提交时的 Play 要求（当前是 35，提交前核对）。

## 9. 发布前检查清单

在真机上安装候选包，按顺序执行；每条写一句话加预期结果。首发与大版本要求每条都有当轮 pass 证据，或由维护者书面豁免并记录理由；PATCH 至少跑受影响用例，加安装、升级、打开 PDF、返回栈冒烟。这些项需要真实的 Zotero 只读 Key、Azure Client ID 与 Microsoft/OneDrive 测试账号；在拿到真机与真实账号证据之前只能写“未验证”。

- [ ] 干净安装并冷启动：出现「开始阅读：1 条必做，2 条可选」引导卡，三条路径可见，无崩溃。
- [ ] 路径 A（只读 Zotero Key）：同步后文库、笔记与已读状态正确；这是必做底座，不是三选一。
- [ ] 路径 B（本地 SAF）与路径 C（OneDrive）分别用干净安装打开一篇 PDF；同一安装先 B 后 C 时，先取消本地文件夹并清空 PDF 缓存，或换从未打开过的 PDF。
- [ ] 同步与打开 PDF：详情页逐行列出真实文件名与状态，打开、翻页、返回栈正确；飞行模式下已缓存 PDF 仍能打开。
- [ ] 笔记折叠与展开：用一篇至少 75 条笔记的文献，默认显示 6 条并出现「展开其余 N 条笔记」（N = 总数 − 6），「全部展开」后 6 + N 条都在；PDF 分屏切换 chip 不加载正文。
- [ ] 200% 字体：首屏、设置、详情、PDF 控件与对话框无裁切、无重叠，关键按钮仍可到达。
- [ ] TalkBack：控件有名称、焦点顺序为视觉顺序、无焦点陷阱；PDF 正文不可读是已知限制，不作为通过项。
- [ ] 输入法、返回键、手势与三键导航、横屏与旋转：键盘不遮住输入框和按钮，返回先收键盘再退页，选中项与滚动位置保持。
- [ ] 折叠屏与平板分栏：839/840dp 详情不跳变；1001dp 收起侧栏时详情约 640dp 且不能内联展开；1002dp 才允许三栏（侧栏 252、列表 348、详情至少 400dp）。
- [ ] 英文界面（含 252dp 侧栏）、RTL、深色主题：布局与文案正确，英文界面没有中文残留（`PRIVACY.md`、随包隐私政策副本、`NOTICE` 与随包的许可文件索引 `app/src/main/assets/licenses/INDEX.txt` 目前只有中文，原因记录在 `docs/decisions.md`，不按残留处理）。
- [ ] 低内存与进程死亡、清缓存：trim 后界面可恢复；`am kill` 后冷启动回到列表，不显示旧账号数据或崩溃页；清缓存后「已缓存离线」筛选与「已离线」徽标消失。
- [ ] 配置备份导出导入往返：错误口令、篡改、跨应用、超大文件都有明确提示；不勾选阅读进度时导入只恢复凭据与偏好，文库需重新同步；勾选时分组状态立即与本机取并集、已读标记与页码只补到本机还没有进度的行，文库未同步到的行在同步后补回；第 1 版旧备份仍可导入。
- [ ] 阅读进度恢复（真机）：卸载（重装）或「清除全部数据」前导出勾选进度的备份，之后用同一 Zotero 账号导入；分组折叠/固定立即恢复，已读标记与页码在首次同步完成后补回，本机已有的进度不被覆盖。
- [ ] 应用语言（Android 13 及以上）：设置 →「阅读与外观」→「应用语言」选 English / 简体中文后界面立即切换并重建 Activity，系统设置的应用信息页也能看到并修改该应用的语言；选「跟随系统」回到系统语言。
- [ ] 应用语言（Android 12 及以下）：该行显示需要 Android 13、点击不生效，界面跟随系统语言。
- [ ] 换 Zotero 账号：导入另一账号的备份先弹确认；确认后本地文库、已读标记、阅读位置与已下载 PDF 被清除。
- [ ] 卸载重装：系统备份不恢复任何数据；重装后按引导重新配置，或用配置备份恢复凭据（勾选时还包括阅读进度）。
- [ ] 升级覆盖：同包名、同证书、versionCode 递增的包 `install -r` 成功，§6.3 的种子数据逐字节保留。
- [ ] 16 KB 页设备与 API 26–36：在 16 KB 设备上实际安装运行；API 26 最低版本能安装并启动，API 36 能完成同步与打开 PDF。
- [ ] R8 压缩后的正式签名包：冷启动、同步、打开 PDF、笔记折叠/展开与设置页路径无崩溃；若出现混淆后的崩溃堆栈，确认能用该版本归档的 `mapping.txt` 还原类名与方法名。
- [ ] 检查更新：只有点按钮才请求 GitHub；没有正式 Release 时显示“还没有正式发布”，有新版时打开浏览器而不是应用内下载。

每条通过时记下机型、系统版本和候选包的版本号；没执行或没法核对的一律写“未验证”，不写通过。截图、日志和核对记录放在 `dist/release-evidence-<versionName>/`，本地保存，不入库。涉及数据库核对的条目只能用 debug 包执行，因为演练包 `debuggable=false`，不能用 `run-as`。

## 10. 未执行 / 未覆盖

- `1.5.0`（`535e677`，`versionCode 11`）已通过本机冷启动 Docker 门禁（JVM 483 套件 4379 条测试 0 失败 0 错误 1 跳过、`lintRelease` 0 错误（Information 4，Warning 28）、`lintDebug` 0 错误、`assembleRelease`、`compileDebugAndroidTestKotlin`）、`check-version-consistency.py artifact`（`1.5.0` / `11`）、`scripts/license-check.sh` PASS（115/115 坐标一致、内嵌 OkHttp PSL NOTICE 逐字节一致）、`doc_checks.py --stage 2` 0 findings 与 3 套离线脚本测试 129/129；模拟器 `zoterood_shots`（`-wipe-data`）双语全量仪器测试继承自同代码基线 `ea0d0dd`（debug 变体 170 条在 `zh-CN` 与 `en` 下各 170/170，`en` 首轮在未改动既有测试 `SettingsLayoutUiTest` 偶发 Compose 测试框架多线程 `SnapshotStateObserver` 抖动、独立干净重跑 170/170 全绿；`minifiedDebug` 非 Compose 冒烟 44 条各 44/44，含 3 组新改造的生产级维护租约/协调器真装配测试，未在纯文档/版本增量提交上重跑模拟器）；已用仓库外正式 keystore 离线签名（显式关闭 v1，只签 v2/v3，3,467,600 字节，SHA-256 `a68ac3d6ebb057136b6bcd844718ad897c647941ba7ad4e447ba6dc201e4b5fd`）并通过 `apksigner`、`aapt2`、`apkanalyzer`、`zipalign` 与打包内容校验，tag `v1.5.0` 已推送、`release.yml` 通过（run `53152618472`，14 分 21 秒，含 `Upload release mapping`）、`check.yml` 通过（run `53152617843`，9 分 39 秒），GitHub Release `v1.5.0` 已发布 7 个资产并下载复核逐字节一致：https://github.com/Lionelsy/zotero-reader-android/releases/tag/v1.5.0 。真机项留待发版后实测，§9 各项未验证。
- `1.4.0`（`0757f2a`，`versionCode 10`）已通过本机冷启动 Docker 门禁（JVM 435 套件 4134 条测试 0 失败 0 错误 1 跳过、`lintRelease` 0 错误（Information 4，Warning 28）、`lintDebug` 0 错误、`assembleRelease`、`compileDebugAndroidTestKotlin`）、`check-version-consistency.py artifact`（`1.4.0` / `10`）、`scripts/license-check.sh` PASS（115/115 坐标一致、内嵌 OkHttp PSL NOTICE 逐字节一致）、`doc_checks.py --stage 2` 0 findings 与 3 套离线脚本测试 129/129；模拟器 `zoterood_shots`（`-wipe-data`）双语全量仪器测试继承自同代码基线 `72b9c18`（debug 变体 170 条在 `zh-CN` 与 `en` 下各 170/170，`zh-CN` 前两轮在未改动既有测试 `SettingsLayoutUiTest` 偶发 Compose 测试框架多线程 `SnapshotStateObserver` 抖动、独立干净重跑 170/170 全绿；`minifiedDebug` 非 Compose 冒烟 44 条各 44/44，含 4 条 Room `v1..v4 → v5` 迁移验证，未在纯文档/版本增量提交上重跑模拟器）；已用仓库外正式 keystore 离线签名（显式关闭 v1，只签 v2/v3，3,434,832 字节，SHA-256 `1d937cac8860adba70c1c3b6d28302b0010903f4e5a4ea139263ab7ab8a3bfdc`）并通过 `apksigner`、`aapt2`、`apkanalyzer`、`zipalign` 与打包内容校验，tag `v1.4.0` 已推送、`release.yml` 通过（run `52564154269`，14 分 09 秒，含 `Upload release mapping`）、`check.yml` 通过（run `52564153817`，13 分 02 秒），GitHub Release `v1.4.0` 已发布 7 个资产并下载复核逐字节一致：https://github.com/Lionelsy/zotero-reader-android/releases/tag/v1.4.0 。真机项留待发版后实测，§9 各项未验证。
- `1.3.3`（`be9407a`，`versionCode 9`）已通过本机冷启动 Docker 门禁（JVM 335 套件 3276 条测试 0 失败 0 错误 1 跳过、`lintRelease` 0 错误（Information 4，Warning 28）、`lintDebug` 0 错误、`assembleRelease`、`compileDebugAndroidTestKotlin`）、`scripts/license-check.sh` PASS（115/115 坐标一致、内嵌 OkHttp PSL NOTICE 逐字节一致）与 `doc_checks.py --stage 2` 0 findings；模拟器 `zoterood_shots`（`-wipe-data`）双语全量仪器测试继承自同代码基线 `9788327`（debug 变体 169 条在 `zh-CN` 与 `en` 下各 169/169，`zh-CN` 首轮在未改动既有测试 `SettingsReaderComfortUiTest` 遇 1 次 Compose 测试框架多线程日志打印抖动、独立干净重跑 169/169 全绿；`minifiedDebug` 非 Compose 冒烟 43 条各 43/43，未在纯文档/版本增量提交上重跑模拟器）；已用仓库外正式 keystore 离线签名（显式关闭 v1，只签 v2/v3，3,279,184 字节，SHA-256 `4ca06126b562dbc78948cc3924a8d259723f288b8403e41a350bfdb873351d0b`）并通过 `apksigner`、`aapt2`、`apkanalyzer`、`zipalign` 与打包内容校验，tag `v1.3.3` 已推送、`release.yml` 通过（run `52034655808`，15 分 47 秒，含 `Upload release mapping`）、`check.yml` 通过（run `52034655779`，9 分 30 秒），GitHub Release `v1.3.3` 已发布 7 个资产并下载复核逐字节一致：https://github.com/Lionelsy/zotero-reader-android/releases/tag/v1.3.3 。真机项留待发版后实测，§9 各项未验证。
- `1.3.2`（`fe6d306`，`versionCode 8`）已通过本机冷启动 Docker 门禁（JVM 298 套件 2960 条测试 0 失败 0 错误 1 跳过、`lintRelease` 0 错误（Information 3，Warning 28）、`lintDebug` 0 错误、`assembleRelease`、`compileDebugAndroidTestKotlin`）、`scripts/license-check.sh` PASS（115/115 坐标一致、内嵌 OkHttp PSL NOTICE 逐字节一致）与 `doc_checks.py --stage 2` 0 findings；模拟器 `zoterood_shots`（`-wipe-data`）双语全量仪器测试继承自同代码基线 `0abdc12`（debug 变体 169 条在 `zh-CN` 与 `en` 下各 169/169，`en` 首轮在未改动既有测试 `SettingsLayoutUiTest` 遇 1 次 Compose 测试框架多线程日志打印抖动、独立干净重跑 169/169 全绿；`minifiedDebug` 非 Compose 冒烟 43 条各 43/43，未在纯文档/版本增量提交上重跑模拟器）；已用仓库外正式 keystore 离线签名（显式关闭 v1，只签 v2/v3，3,262,800 字节，SHA-256 `298ba879f044bcfec3c549d6b6d202c85613c4e662d9df9fb58f5dc12e9cfcaf`）并通过 `apksigner`、`aapt2`、`apkanalyzer`、`zipalign` 与打包内容校验，tag `v1.3.2` 已推送、`release.yml` 通过（run `51645649241`，11 分 20 秒，含 `Upload release mapping`）、`check.yml` 通过（run `51645649255`，8 分 28 秒），GitHub Release `v1.3.2` 已发布 7 个资产并下载复核逐字节一致：https://github.com/Lionelsy/zotero-reader-android/releases/tag/v1.3.2 。真机项留待发版后实测，§9 各项未验证。
- `1.3.1`（`fc40a3a`，`versionCode 7`）已通过本机 Docker 门禁（JVM 258 套件 2277 条测试 0 失败 0 错误 1 跳过、`lintRelease` 0 错误（Information 3，Warning 28）、`lintDebug` 0 错误、`assembleRelease`、`compileDebugAndroidTestKotlin`）、`scripts/license-check.sh` PASS（115/115 坐标一致、内嵌 OkHttp PSL NOTICE 逐字节一致）、`doc_checks.py --stage 2` 0 findings，以及模拟器 `zoterood_shots`（`-wipe-data`）双语全量仪器测试（debug 变体 169 条在 `zh-CN` 与 `en` 下各 169/169，`minifiedDebug` 非 Compose 冒烟 43 条各 43/43）；已用仓库外正式 keystore 离线签名（显式关闭 v1，只签 v2/v3，3,209,552 字节，SHA-256 `e052cb0db80cbfeffd7fe7a19acdda1c9db7fcacb1784380b69c9b9dedc25b25`）并通过 `apksigner`、`aapt2`、`apkanalyzer`、`zipalign` 与打包内容校验，tag `v1.3.1` 已推送、`release.yml` 通过（run `51055408346`，13 分 59 秒，含 `Upload release mapping`），GitHub Release `v1.3.1` 已发布 7 个资产并下载复核逐字节一致：https://github.com/Lionelsy/zotero-reader-android/releases/tag/v1.3.1 。真机项留待发版后实测，§9 各项未验证。
- `1.3.0`（`fee887d`，`versionCode 6`）已通过本机 Docker 门禁（JVM 250 套件 2238 条测试 0 失败 0 错误 1 跳过、`lintRelease` 0 错误（Information 3，Warning 28）、`assembleRelease`、`compileDebugAndroidTestKotlin`）、`scripts/license-check.sh` PASS（115/115 坐标一致、内嵌 OkHttp PSL NOTICE 逐字节一致）与 `doc_checks.py --stage 2` 0 findings；模拟器验收继承自 `e054d5d` 基线（debug 变体 164 条在 `zh-CN` 与 `en` 下各 164/164，`minifiedDebug` 非 Compose 冒烟 42 条各 42/42，未在纯文档/版本增量提交上重跑模拟器）；已用仓库外正式 keystore 离线签名（显式关闭 v1，只签 v2/v3，3,209,552 字节，SHA-256 `9b13930f868a80f68ac26d9b4def20ea3f9e56c7787eea97ce6694bd034f7c3d`）并通过 `apksigner`、`aapt2`、`apkanalyzer`、`zipalign` 与打包内容校验，tag `v1.3.0` 已推送、`release.yml` 通过（run `50952971193`，11 分 57 秒，含 `Upload release mapping`），GitHub Release `v1.3.0` 已发布 7 个资产并下载复核逐字节一致：https://github.com/Lionelsy/zotero-reader-android/releases/tag/v1.3.0 。真机项留待发版后实测，§9 各项未验证。
- `1.2.0`（`27c7cb0`）已通过本机 Docker 门禁（JVM 222 套件 2019 条测试 0 失败 0 错误 1 跳过、`lintRelease` 0 错误、`assembleRelease`、`compileDebugAndroidTestKotlin`）和模拟器 `zoterood_shots`（`-wipe-data`）上的双语仪器测试（debug 变体 150 条在 `zh-CN` 与 `en` 下各 150/150，`minifiedDebug` 变体的非 Compose 冒烟 42 条各 42/42）；已用仓库外正式 keystore 离线签名（显式关闭 v1，只签 v2/v3）并通过 `apksigner`、`aapt`、`apkanalyzer`、`zipalign` 与打包内容校验，tag `v1.2.0` 已推送、`release.yml` 通过（run `50712532939`，12 分 31 秒，含 `Upload release mapping`），GitHub Release `v1.2.0` 已发布 7 个资产：https://github.com/Lionelsy/zotero-reader-android/releases/tag/v1.2.0 。维护者确认本轮跳过真机验收（§9 清单各项）并书面豁免，设备项均未执行；`v4` → `v5` 的同签名覆盖升级、旧凭据容器迁移与 R8 压缩后的正式包在真机上都没有验证。
- `1.1.0`（`8c91666`）已通过本机 Docker 门禁（JVM 187 套件 1603 条测试 0 失败、`lintRelease` 0 错误、`assembleRelease`）和模拟器 `zoterood_shots` 上的双语仪器测试（80 条在 `zh-CN` 与 `en` 下各 80/80）；已用仓库外正式 keystore 离线签名并通过 `apksigner`、`aapt`、`apkanalyzer`、`zipalign` 与打包内容校验，tag `v1.1.0` 已推送、`release.yml` 通过，GitHub Release `v1.1.0` 已发布 7 个资产。维护者确认本轮不做真机验收，§9 各设备项未执行。
- `release.yml` 有九次 tag 触发通过记录（`v1.0.1`、`v1.1.0`、`v1.2.0`、`v1.3.0`、`v1.3.1`、`v1.3.2`、`v1.3.3`、`v1.4.0` 与 `v1.5.0`），tag 校验、许可打包校验、许可门禁与产物上传都通过；`v1.2.0`、`v1.3.0`、`v1.3.1`、`v1.3.2`、`v1.3.3`、`v1.4.0` 与 `v1.5.0` 的运行里 `Upload release mapping` 步骤也实际执行并通过；手动触发没有运行过。
- **R8 与资源压缩（`1.2.0` 起已按此发布）**：release 构建类型开启 R8 minify 与资源压缩，`1.2.0`、`1.3.0`、`1.3.1`、`1.3.2`、`1.3.3`、`1.4.0`、`1.5.0` 正式包尚未在真机上完成全功能回归；`release.yml` 的 `Upload release mapping` 步骤已在 `v1.2.0`、`v1.3.0`、`v1.3.1`、`v1.3.2`、`v1.3.3`、`v1.4.0` 与 `v1.5.0` 的运行中执行并通过（artifact 只保留 14 天），各版本的 `mapping.txt` 已与正式 APK 一起离线归档；`minifiedDebug` 压缩调试变体仅用于模拟器冒烟，不能替代 release 真机验证。真机性能复测（详情页首条笔记事件日志、75 条笔记查询数与 WebView 创建数）未执行，模拟器结果不作为真机性能结论。
- GitHub Release `v1.0.1` 仍是草稿，没有发布；`v1.1.0`、`v1.2.0`、`v1.3.0`、`v1.3.1`、`v1.3.2`、`v1.3.3`、`v1.4.0`、`v1.5.0` 已发布；仓库是公开的。
- Gradle 签名配置在 Docker 下的外部 keystore 只读挂载已实现（§5.3 第 6 条）：脚本生成的只读挂载参数由 JVM 行为测试用伪造 docker/git 覆盖，未在真实 Docker 引擎上用真实 keystore 执行签名构建，也未验证签名 APK；离线手工签名在 `1.0.1`、`1.1.0`、`1.2.0`、`1.3.0`、`1.3.1`、`1.3.2`、`1.3.3`、`1.4.0` 与 `1.5.0` 候选上执行过（`1.2.0`、`1.3.0`、`1.3.1`、`1.3.2`、`1.3.3`、`1.4.0`、`1.5.0` 均显式关闭 v1，只签 v2/v3），但都只到 `apksigner verify` 为止，没有做同签名覆盖安装演练（§6.3）或 16 KB 页设备验证。
- `buildToolsVersion = "35.0.0"` 与两个 workflow 的 Actions 完整 commit SHA 固定由静态契约测试校验；尚未在 GitHub Actions 上重新运行工作流，也没有重新构建复核 Build Tools 实际使用版本。
- 仪器测试没有真机执行记录。
- 维护者已在真机上安装并确认 debug 包可用，但签名正式包没有安装记录，§9 的逐项清单证据与签名正式包的安装/升级演练尚未按条目归档（含 `install -r`、TalkBack、200% 字体、API 26–36 与 16 KB 页设备运行时）。
- 可复现性只有一次实测（两次构建字节不同），没有重跑，也没有做清空 Gradle 缓存、禁用 build cache 的 A/B；依赖巡检的 0 命中来自 OSV `querybatch` 的一次记录，复核者没有重跑依赖报告与 POM 抓取，NVD、Android Security Bulletin 与厂商公告未覆盖。
- F-Droid 与 Google Play 未启动：`fdroid lint`、`fdroid build`、`checkupdates` 没有运行，Play 开发者账号与后台不存在。
- **凭据存储替换（`1.2.0` 已按此发布）**：活动凭据存储已改为自实现的 Android Keystore AES-256-GCM 容器，`androidx.security:security-crypto:1.1.0-alpha06` 仅作为旧容器的只读迁移读取器保留在依赖与 `NOTICE` 中；`NOTICE` §7.6 对 security-crypto、Tink 与 Gson 的分发前安全复核项尚未关闭，依赖移除、`NOTICE` 及随包许可副本更新待维护者决定；三个零引用依赖的清理延后。旧容器只读迁移、StrongBox 优先与回退、强杀、失败降级与待删除清理分支尚无真机验收证据：真机上的 StrongBox 硬件密钥与同签名覆盖升级后的真实旧容器迁移未验证，模拟器或仪器测试结果不能替代真机；依赖漏洞核查仍受 OSV 范围限制，NVD、Android Security Bulletin 与厂商公告未覆盖。

## 11. 首发前要维护者决定的事

这些决定只能由维护者来做，其余未完成的事（真机验证、已知缺陷、工具链升级、其他分发渠道）不是发布决定，由维护者另行跟踪，这里不列。

- 发布：`1.1.0`、`1.2.0`、`1.3.0`、`1.3.1`、`1.3.2`、`1.3.3`、`1.4.0` 与 `1.5.0` 已发布（发版前均跳过真机验收，实机表现待发版后实测）；`v1.0.1` 草稿保留不发布；之后版本发布前是否恢复真机验收由维护者决定。
- 仓库可见性：仓库已公开。
- 首个 Release 的版本号语义与发布时间：tag 已按 `1.0.1` 创建，它相对从未发布的 `1.0.0` 是否算 PATCH（§2.2）仍由维护者确认。
- 许可证与 NOTICE 的最终签收，包括要不要清掉 NOTICE 里的修订记录和失效引用。
- 隐私政策的公开地址与联系方式。
- 旧 debug 安装的迁移口径（§7）是否照此写进发布说明。
