# `third_party/licenses/` — 第三方许可证全文

本目录保存**必须随分发保留、但项目自身 `LICENSE` 未覆盖**的第三方许可证全文与
声明。依赖清单、许可证家族归属、打包排除项与待确认事项见仓库根
[`NOTICE`](../../NOTICE)；本文件只说明“哪些全文在这里、哪些不在这里、为什么”，
以及本轮实际执行的校验命令与结果。

状态：P02 草稿（2026-12-03），不构成法律意见。根 `NOTICE` 已于 2026-12-05 修订，本文件的
§2、§4 与 §6 随之更新了过期的事实（见各处的日期标注）。

---

## 1. 文件清单

| 文件 | 大小 | SHA-256 | 覆盖对象 | 来源 |
|---|---|---|---|---|
| `MPL-2.0.txt` | 16,726 B（373 行） | `3f3d9e0024b1921b067d6f7f88deb4a60cbe7a78e76c64e3f1d7fc3b779b9d04` | OkHttp 4.12.0 内的 Public Suffix List 数据（`okhttp3/internal/publicsuffix/publicsuffixes.gz`） | <https://www.mozilla.org/media/MPL/2.0/index.txt>，2026-12-03 取得，逐字未改 |
| `okhttp-publicsuffix-NOTICE.txt` | 218 B | `8a9c58fbded5ea3474315e4a9824ca8b1486098a1a03e897e0b19419d5e1876a` | 同上 | 从 APK 的 `okhttp3/internal/publicsuffix/NOTICE` 原样提取，与 APK 内文件逐字一致 |
| `protobuf-BSD-3-Clause.txt` | 1,732 B（32 行） | `6e5e117324afd944dcf67f36cf329843bc1a92229a8cd9bb573d7a83130fea7d` | `com.google.crypto.tink:tink-android:1.8.0` 内 relocate 的 `com.google.crypto.tink.shaded.protobuf`（jar 内 360 个 class） | <https://github.com/protocolbuffers/protobuf/blob/v21.7/LICENSE>，2026-12-03 取得，逐字未改 |

说明

- `MPL-2.0.txt` 是从 mozilla.org 取得的纯文本许可证正文，未添加页眉或注释；改动它
  会破坏“逐字全文”的属性。所有出处、取得日期与校验值只记录在本表中。
- `okhttp-publicsuffix-NOTICE.txt` 是 MPL-2.0 §3.1 要求保留的 notice，**不得删除或
  改写**。它同时存在于 APK 内（OkHttp 自身打包）；本目录的副本用于源码分发与
  离线审阅，并复制到 `app/src/main/assets/licenses/` 随 APK 打包。
- `protobuf-BSD-3-Clause.txt` 是 Google protobuf 的 BSD-3-Clause 文本。Tink 的
  POM 只声明 Apache-2.0，jar 内也没有 LICENSE/NOTICE；该文本是因为 release APK
  的 dex 中确实存在 406 次 `com/google/crypto/tink/shaded/protobuf/` 引用才补入的。
  Tink 1.8.0 没有记录它 shade 的 protobuf 精确版本，文本取自官方 `v21.7`；
  BSD-3-Clause 文本在各 3.x/21.x 版本间一致。精确版本待维护者确认，见 NOTICE §7.9。

---

## 2. 为什么 Apache-2.0 全文不在本目录

项目根 `LICENSE` 已经是 Apache-2.0 全文（11,339 B，202 行，SHA-256
`102d9964af005cca949a2943a725462c206824d9e0313900c7dd54ed6d166577`；与
<https://www.apache.org/licenses/LICENSE-2.0.txt> 的 11,358 B 文本只差附录第 190 行的
版权行 `Copyright 2026 lionelsy`，见根 `NOTICE` §1 第 6 项。2026-12-05 更正：这里此前记的
11,358 B 与 `cfc7749b…` 是 apache.org 原文的值，不是仓库 `LICENSE` 的值），
并且 release 运行时 115 个坐标的 POM 声明全部属于 Apache-2.0 家族（114 个 POM
直接声明，`listenablefuture:1.0` 继承父 POM 声明；坐标逐行见根 `NOTICE` §3.1、§3.2，
2026-12-05 的完整依赖报告取代了上一版的 82 个坐标）。注意：Tink 1.8.0 的 POM 虽声明
Apache-2.0，但其 jar 内 relocate 的 protobuf 是 BSD-3-Clause，单独登记在本目录，
见 §1。再复制一份 Apache-2.0 文本会产生两个“同一许可证”的来源，容易在升级或替换
许可证时漂移。因此：

- Apache-2.0 全文的唯一来源：仓库根 [`LICENSE`](../../LICENSE)。
- 本目录不重复存放 Apache-2.0 文本。

根 `LICENSE` 与本目录三份文本的副本在 `app/src/main/assets/licenses/`，随 APK 打包并可在
应用内“设置 → 隐私政策 → 查看开源许可”离线阅读；`release.yml` 在每次构建后逐字节校验这些
副本与 APK 内的条目（根 `NOTICE` §5.3）。

如果将来把本目录单独打包分发（例如放进 release 附件），必须同时附上根 `LICENSE`，
否则 Apache-2.0 的全文义务无法满足。

---

## 3. 未收录的许可证全文

| 许可证 | 涉及组件 | 是否进入 APK | 未收录原因 |
|---|---|---|---|
| EPL-1.0 | `junit:junit:4.13.2` | 否（`testImplementation`） | 仅单元测试使用，不分发。若未来分发测试产物（sources jar、测试报告附带依赖），必须补全文 |
| BSD（ANTLR 版） | `androidx.room:room-compiler:2.6.1` | 否（`ksp` 构建期） | 仅注解处理使用，不进入 APK。若未来分发构建期产物，必须补全文 |

上述两项已核对不在 APK 内：release APK 的 dex 中 `Lorg/junit/`、`org/xerial/sqlite`
出现次数为 0；`room-compiler` 只通过 `ksp` 配置参与构建。

---

## 4. 本轮实际执行的校验

以下命令均在 2026-12-03 执行，对象是当时磁盘上的
`app/build/outputs/apk/release/app-release-unsigned.apk`（2026-12-03 的记录：13,264,533 B，
SHA-256 `f16959019d92a6ca9f40b1e81c3f74241d4d04c7220668d71565893b93d78af7`，文件名标注
unsigned，当轮未运行 apksigner 验证）。**该 APK 已被后续构建覆盖，这组大小与哈希无法复核**；
2026-12-05 的核对对象与方法见根 `NOTICE` §1 第 5 项与 §3.4。下文与
`app/build/outputs/apk/debug/app-debug.apk`（对照用）。

```bash
# 1) 本目录副本的校验值
shasum -a 256 third_party/licenses/MPL-2.0.txt \
              third_party/licenses/okhttp-publicsuffix-NOTICE.txt \
              third_party/licenses/protobuf-BSD-3-Clause.txt
```

实际结果：

```text
3f3d9e0024b1921b067d6f7f88deb4a60cbe7a78e76c64e3f1d7fc3b779b9d04  third_party/licenses/MPL-2.0.txt
8a9c58fbded5ea3474315e4a9824ca8b1486098a1a03e897e0b19419d5e1876a  third_party/licenses/okhttp-publicsuffix-NOTICE.txt
6e5e117324afd944dcf67f36cf329843bc1a92229a8cd9bb573d7a83130fea7d  third_party/licenses/protobuf-BSD-3-Clause.txt
```

```bash
# 2) 与官方文本逐字比对（先取得官方文本）
curl -fsSL https://www.mozilla.org/media/MPL/2.0/index.txt -o /tmp/MPL-2.0-official.txt
curl -fsSL https://www.apache.org/licenses/LICENSE-2.0.txt -o /tmp/apache-2.0-official.txt
diff -q /tmp/MPL-2.0-official.txt third_party/licenses/MPL-2.0.txt
diff -q /tmp/apache-2.0-official.txt LICENSE
```

实际结果（2026-12-03 的记录）：两条 `diff` 均 exit=0，无输出。2026-12-05 复核：根
`LICENSE` 与 apache.org 文本只在第 190 行不同（`diff` 只报这一行，见 §2 与根 `NOTICE`
§1 第 6 项），所以对当前的 `LICENSE` 执行这条 `diff` 会报出一行差异，属预期；
`MPL-2.0.txt` 与官方文本的比对结果见根 `NOTICE` §1 第 6 项。

```bash
# 3) APK 内的 PSL notice 与本目录副本逐字比对
unzip -p app/build/outputs/apk/release/app-release-unsigned.apk \
  okhttp3/internal/publicsuffix/NOTICE > /tmp/rel-psl-notice.txt
diff -u /tmp/rel-psl-notice.txt third_party/licenses/okhttp-publicsuffix-NOTICE.txt
```

实际结果：`diff` exit=0，无输出。release 与 debug APK 内的该文件内容相同。

```bash
# 4) APK 内是否还有其他 NOTICE / LICENSE / COPYING
unzip -Z1 app/build/outputs/apk/release/app-release-unsigned.apk | grep -iE "notice|license|copying"
```

实际结果（2026-12-03 的记录）：只有一条命中：

```text
okhttp3/internal/publicsuffix/NOTICE
```

2026-12-05 复核：这条命令现在还会命中 `assets/licenses/` 下的 6 个文件
（`INDEX.txt`、`LICENSE`、`MPL-2.0.txt`、`NOTICE`、`okhttp-publicsuffix-NOTICE.txt`、
`protobuf-BSD-3-Clause.txt`）；除此之外仍只有 `okhttp3/internal/publicsuffix/NOTICE`
（根 `NOTICE` §3.4）。

```bash
# 5) packaging excludes 是否剥离了许可文本
unzip -Z1 app/build/outputs/apk/release/app-release-unsigned.apk | grep -E "META-INF/(AL2|LGPL)"
```

实际结果：无命中，exit=1。debug APK 同样无命中。

---

## 5. 变更流程

1. `app/build.gradle.kts` 的依赖有任何增删改，先由工作流重新生成
   `releaseRuntimeClasspath`。
2. 对新坐标抓取 POM 的 `<licenses>`；不要凭印象判断。
3. 检查新 jar 内是否新增 `shaded` / relocate 包。Tink 1.8.0 的
   `com.google.crypto.tink.shaded.protobuf` 就是 POM 看不出来的 BSD-3-Clause
   代码；只看 POM 会漏。
4. 出现非 Apache-2.0 的**分发**组件时：
   - 把全文放入本目录；
   - 在本文件 §1 登记大小、SHA-256、来源与取得日期；
   - 在根 `NOTICE` 的 §2、§6 登记；
   - 复制到 `app/src/main/assets/licenses/` 并在其中的 `INDEX.txt` 登记（根 `NOTICE` §9）；
   - 若无法取得逐字全文，在 `NOTICE` §7 增加待确认项，**不得默认合规**。
5. 依赖升级导致 PSL 数据或 Tink 的 shaded protobuf 版本变化时，重新提取
   `okhttp-publicsuffix-NOTICE.txt` / `protobuf-BSD-3-Clause.txt` 并更新 SHA-256。
6. 重新构建 release APK 后，重跑 §4 的 5 条命令；debug APK 只能作为对照，
   不能替代 release APK 的核对。

---

## 6. 待维护者 / 法务确认

与根 `NOTICE` §7 对应，本目录直接相关的是：

- **H-NOTICE-1**：MPL-2.0 合规方式。现状：MPL-2.0 全文与 PSL NOTICE 已随 APK 打包
  （`app/src/main/assets/licenses/`），并在应用内“开源许可”页面列出；这种随附方式是否
  足够，以及如何对外说明 OkHttp 源码的可得性，仍待确认。
- **H-NOTICE-2**：`com.google.guava:listenablefuture:1.0` 无 `<licenses>`，
  是否接受继承 `guava-parent:26.0-android` 的 Apache-2.0 声明。
- **H-NOTICE-7**：Tink 1.8.0 shade 的 protobuf 精确上游版本；当前 BSD 文本取自
  protobuf `v21.7`，需确认是否与 Tink 1.8.0 的依赖锁定版本一致。
- **H-NOTICE-8**：已实施（2026-12-05 更新）：许可证全文随 APK 打包、应用内有离线入口
  （“查看开源许可”），`release.yml` 把 `LICENSE`、`NOTICE` 与本目录三份文本暂存为
  Release 资产（根 `NOTICE` §5.3、§7.10）。上一版写的“发布资产只有 APK 与
  SHA256SUMS、拿不到全文”已不成立；仍需维护者签收文本与入口（H-01、H-NOTICE-1）。
- **H-01**：Apache-2.0 是否最终生效；在维护者确认前，根 `LICENSE` 与本目录都只是
  草稿。
- **H-NOTICE-5**：若未来分发测试产物或构建期产物，需补 EPL-1.0 与 ANTLR BSD
  全文。
