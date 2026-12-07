#!/usr/bin/env bash
# =============================================================================
# device-smoke.sh — 设备矩阵冒烟剧本（手动检查提示器）
#
# 作用
#   - 用 adb 安装 app-debug.apk 或 dist/app-release-rehearsal.apk；
#   - 收集设备/包信息，写入证据目录；
#   - 按本脚本 `--help` 列出的 case 逐个打印步骤与预期，等待执行者判定
#     pass / fail / notCovered，并可在现场截图或抓 crash buffer。
#   - 发布前的设备验收清单与证据要求见 docs/releasing.md 的“发布前检查清单”一节。
#
# 重要的诚实性约束
#   - 本脚本不运行 Gradle、Docker 或任何构建命令；APK 必须由工作流预先产出。
#   - 没有设备、adb 不可用、执行者跳过时，结果一律记为 notCovered，
#     不会把“没有执行”写成 pass。
#   - 本脚本不能自动判断 Compose 布局、TalkBack 朗读、IME 遮挡、折叠屏连续性
#     或 16 KB 页运行时行为；这些必须由执行者在设备上观察并判定。
#
# 退出码
#   0  本次选中的 case 全部 pass
#   1  至少一个 case 为 fail
#   2  用法错误、APK 缺失、设备选择失败、安装失败
#   3  adb/设备不可用，或存在 notCovered（覆盖不完整）
#   4  执行者中途退出
#
# 示例
#   scripts/device-smoke.sh --list
#   scripts/device-smoke.sh --plan
#   scripts/device-smoke.sh --install debug
#   scripts/device-smoke.sh --run --variant debug
#   scripts/device-smoke.sh --run API26-01 API34-01 --variant debug
#   scripts/device-smoke.sh --run --variant rehearsal --uninstall-first
#   scripts/device-smoke.sh --run P16K-01 --variant debug \
#       --evidence-dir .zcode/device-evidence/p16k-01
# =============================================================================

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PACKAGE="io.github.lionelsy.zoteroreader"
MAIN_ACTIVITY=".MainActivity"

DEBUG_APK_DEFAULT="$ROOT_DIR/app/build/outputs/apk/debug/app-debug.apk"
RELEASE_APK_DEFAULT="$ROOT_DIR/dist/app-release-rehearsal.apk"

DEBUG_APK="$DEBUG_APK_DEFAULT"
RELEASE_APK="$RELEASE_APK_DEFAULT"

VARIANT="debug"
MODE=""
SERIAL="${ANDROID_SERIAL:-}"
EVIDENCE_DIR="${DEVICE_EVIDENCE_DIR:-}"
NO_INSTALL=0
UNINSTALL_FIRST=0
CASE_FILTER=""

ADB_BIN=""
RUN_ID=""
PASS_COUNT=0
FAIL_COUNT=0
NOT_COVERED_COUNT=0
NA_COUNT=0

CASE_IDS=(
  API26-01
  API29-01
  API31-01
  API34-01
  API35-01
  API36-01
  TAB-01
  FOLD-01
  A11Y-01
  FONT-01
  IME-01
  NAV-01
  LAND-01
  LOWMEM-01
  P16K-01
  P16K-02
  PDF-01
)

usage() {
  cat <<'EOF'
device-smoke.sh — 安装 APK 并逐条提示设备手动检查

用法：
  scripts/device-smoke.sh --list
      列出所有 case ID、目标设备、变体与标题。
  scripts/device-smoke.sh --plan [CASE...]
      只打印完整计划（含证据位置），不调用 adb、不写文件。
  scripts/device-smoke.sh --install [debug|rehearsal]
      安装指定变体并启动一次；随后退出。
  scripts/device-smoke.sh --run [CASE...] [--variant debug|rehearsal]
      安装（除非 --no-install）并逐条进入交互式手动检查。

选项：
  --variant debug|rehearsal   选择包变体（默认 debug）。
  --serial SERIAL             指定 adb 设备；也可以设 ANDROID_SERIAL。
  --apk-debug PATH            覆盖 debug APK 路径。
  --apk-release PATH          覆盖 rehearsal APK 路径。
  --evidence-dir PATH         覆盖证据目录（默认 .zcode/device-evidence/<UTC>-<variant>）。
  --no-install                不安装，直接使用设备上已安装的包。
  --uninstall-first           安装前卸载同包名应用；会删除本地文库/凭据/PDF/进度。
  --plan / --dry-run          同 --plan。
  --list                      列出 case。
  -h, --help                  显示本帮助。

CASE 可只给一个或多个 ID；省略时按 --variant 跑全部适用 case。
不属于本次 --variant 的 case 会记为 n/a（不适用），不会伪造通过。
EOF
}

# ---------------------------------------------------------------------------
# case 元数据
# ---------------------------------------------------------------------------
case_id_known() {
  local known
  for known in "${CASE_IDS[@]}"; do
    if [[ "$known" == "$1" ]]; then
      return 0
    fi
  done
  return 1
}

case_title() {
  case "$1" in
    API26-01) echo "API 26 安装、冷启动与首启三路径" ;;
    API29-01) echo "API 29 SAF 本地文件夹与 PDF 打开" ;;
    API31-01) echo "API 31 凭据保存、冷启动与只读同步" ;;
    API34-01) echo "API 34 全流程：Key、同步、笔记、PDF 与返回栈" ;;
    API35-01) echo "API 35 edge-to-edge 与系统栏 inset" ;;
    API36-01) echo "API 36 安装 rehearsal 包、启动与旋转" ;;
    TAB-01)   echo "10 英寸平板三栏布局与旋转" ;;
    FOLD-01)  echo "折叠屏外屏/内屏连续性与状态保持" ;;
    A11Y-01)  echo "TalkBack 无障碍遍历" ;;
    FONT-01)  echo "200% 字体缩放" ;;
    IME-01)   echo "软键盘遮挡、输入与返回键" ;;
    NAV-01)   echo "手势导航与三键导航的返回语义" ;;
    LAND-01)  echo "横屏布局与状态保持" ;;
    LOWMEM-01) echo "低内存 trim、后台/前台与进程死亡" ;;
    P16K-01)  echo "16 KB 页设备：debug 包安装、启动与 PDF 缩放" ;;
    P16K-02)  echo "16 KB 页设备：rehearsal 包安装、启动与 PDF 缩放" ;;
    PDF-01)   echo "PDF 阅读器手势、双页、分屏笔记与夜间反色" ;;
    *) echo "未知 case" ;;
  esac
}

case_variant() {
  case "$1" in
    API36-01|P16K-02) echo "rehearsal" ;;
    *) echo "debug" ;;
  esac
}

case_device() {
  case "$1" in
    API26-01) echo "D1：API 26 手机模拟器/真机（360dp 宽）" ;;
    API29-01) echo "D2：API 29 手机模拟器/真机" ;;
    API31-01) echo "D3：API 31 手机模拟器/真机" ;;
    API34-01) echo "D4：API 34 手机模拟器/真机" ;;
    API35-01) echo "D5：API 35 手机模拟器/真机" ;;
    API36-01) echo "D6：API 36 手机模拟器/真机" ;;
    TAB-01)   echo "D7：10 英寸平板，横屏 ≥840dp（API 35）" ;;
    FOLD-01)  echo "D8：折叠屏真机（优先 vivo X Fold 6，API 34/35）" ;;
    A11Y-01)  echo "D9：真机手机（API 34/35），TalkBack 已安装" ;;
    FONT-01)  echo "D9：真机手机（API 34/35）" ;;
    IME-01)   echo "D9：真机手机（API 34/35）" ;;
    NAV-01)   echo "D9：真机手机（API 34/35），可切换手势/三键" ;;
    LAND-01)  echo "D7/D9：平板与手机（API 34/35）" ;;
    LOWMEM-01) echo "D9：真机手机（API 34/35），开发者选项可用" ;;
    P16K-01)  echo "D10：16 KB 页设备/模拟器（API 35/36）" ;;
    P16K-02)  echo "D10：16 KB 页设备/模拟器（API 35/36）" ;;
    PDF-01)   echo "D4/D7：API 34 手机或平板" ;;
    *) echo "未知设备" ;;
  esac
}

case_package() {
  # The version label is read from version.properties (the single source of truth) so the
  # printed plan never pins a stale version. The APK's real version is checked on the device.
  local version_name version_code
  version_name="$(sed -nE 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"?([^"[:space:]#]+)"?.*/\1/p' "$ROOT_DIR/version.properties" | head -n 1)"
  version_code="$(sed -nE 's/^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*"?([^"[:space:]#]+)"?.*/\1/p' "$ROOT_DIR/version.properties" | head -n 1)"
  case "$(case_variant "$1")" in
    rehearsal) echo "rehearsal ${version_name:-?} (versionCode ${version_code:-?})" ;;
    *) echo "debug ${version_name:-?} (versionCode ${version_code:-?})" ;;
  esac
}

case_requires_physical() {
  case "$1" in
    A11Y-01|FONT-01|IME-01|NAV-01|FOLD-01) echo "yes" ;;
    *) echo "no" ;;
  esac
}

case_expected() {
  case "$1" in
    API26-01)
      cat <<'EOF'
- 冷启动完成，无崩溃/ANR；系统版本为 API 26。
- 首启空态显示「开始阅读：1 条必做，2 条可选」以及三条路径标题；可滚动看到全部三条。
- 点「去粘贴 Key」进入设置，按返回回到首启卡片。
- adb shell dumpsys package 显示的 versionName/versionCode 与 version.properties 一致；进程重启后仍为空态，不出现旧账号数据。
EOF
      ;;
    API29-01)
      cat <<'EOF'
- 系统 DocumentsUI 可打开；选择 storage 目录本身后显示已授权。
- 打开带 PDF 的文献时从本地镜像读取，pdf_cache/<附件Key>/<文件名> 出现副本。
- force-stop 后冷启动，SAF 持久授权仍有效，PDF 可直接再次打开。
- 原 storage 目录文件未被修改/删除；没有出现广泛存储权限弹窗。
EOF
      ;;
    API31-01)
      cat <<'EOF'
- 保存只读 Zotero Key 后显示验证通过；冷启动后 Key 仍可用且只显示掩码。
- 立即同步可开始/完成，或给出可读的网络/权限错误；不崩溃。
- logcat crash buffer 与设置页均不出现完整 API Key、access_token、refresh_token。
EOF
      ;;
    API34-01)
      cat <<'EOF'
- 首启 → 设置 → 只读 Key → 同步 → 条目/分组 → 笔记/批注 → PDF（本地或 OneDrive）全链路可走通。
- 返回栈按 PDF → 详情 → 列表 → 设置 的层级返回，不误退出 App。
- 同步失败时顶部错误条与「重试」可用；重试不重复写入已成功批次。
- 对 Zotero 只发 GET，对 OneDrive 只读；云端无修改/删除。
EOF
      ;;
    API35-01)
      cat <<'EOF'
- targetSdk 35 下 edge-to-edge 生效：首启、设置、详情、PDF 工具栏不被状态栏/导航栏遮挡。
- 手势导航条下方无关键按钮；横屏时系统栏区域仍有正确 inset。
- 旋转后页面状态保持，App 不重启；无崩溃。
EOF
      ;;
    API36-01)
      cat <<'EOF'
- 卸载 debug 包后 rehearsal 包可安装；启动无崩溃（API 36 上按 targetSdk 35 兼容行为运行）。
- 设置/列表/详情/PDF 可打开；旋转不崩溃；release 包不可 run-as。
- 记录 installation 后 dumpsys 的 versionName/versionCode 与 flags；不得把 rehearsal 当正式签名包。
EOF
      ;;
    TAB-01)
      cat <<'EOF'
- 宽度 ≥840dp 时进入三栏：侧栏 + 列表 + 详情；侧栏可收起/展开。
- 选择条目后详情保持在右栏；旋转/窗口尺寸变化后选中项不丢。
- 无文本/按钮重叠、无被裁切的对话框；横屏与竖屏都可用。
EOF
      ;;
    FOLD-01)
      cat <<'EOF'
- 外屏（<600dp）为单栏，展开内屏（≥840dp）切到三栏；布局随窗口尺寸变化。
- 展开/折叠时当前条目、详情滚动位置、打开的 PDF 页码不丢，App 不重启。
- 外屏与内屏都不出现遮挡、错位或半截面板。
EOF
      ;;
    A11Y-01)
      cat <<'EOF'
- TalkBack 能读出首启卡片、抽屉、列表项、详情、设置、PDF 工具栏的控件名称与角色。
- 所有图标按钮都有可读标签；焦点顺序合理，无焦点陷阱，双击可激活主要动作。
- PDF 正文是位图，只暴露「第 N 页」；正文文字不可朗读属于已知限制，需在记录中注明，不能算通过文字阅读。
- 不得出现未加标签的纯图标按钮导致无法操作。
EOF
      ;;
    FONT-01)
      cat <<'EOF'
- font_scale=2.0 时首启、设置、列表、详情、PDF 工具栏、笔记均无文字裁切/重叠。
- 按钮与输入框仍可通过滚动到达；对话框不被挤出屏幕。
- 恢复 font_scale=1.0 后布局正常；全过程无崩溃。
EOF
      ;;
    IME-01)
      cat <<'EOF'
- 设置中 API Key、Client ID、OneDrive 路径、粘贴回调输入框可聚焦并弹出软键盘。
- adjustResize 生效：输入框与提交按钮不被键盘遮住；长文本可滚动。
- 返回键先收起键盘，再返回上一级；旋转时输入内容不丢。
- 粘贴回调后 App 尝试清理匹配剪贴板内容；截图/记录不得包含完整 key 或回调 code。
EOF
      ;;
    NAV-01)
      cat <<'EOF'
- 手势导航：PDF → 详情 → 列表 → 退出的返回顺序正确，不误退出。
- 抽屉在详情/设置/PDF 打开时不会被边缘手势误触发；关闭后边缘滑动可打开抽屉。
- 三键导航的返回键与手势返回语义一致；无崩溃。
EOF
      ;;
    LAND-01)
      cat <<'EOF'
- 列表/详情/设置/PDF 在横屏下布局正常，无控件被系统栏或键盘裁切。
- 旋转前后当前条目、详情滚动位置、PDF 页码保持；App 不重启。
- 平板横屏三栏仍可用；手机横屏不出现过窄列或重叠。
EOF
      ;;
    LOWMEM-01)
      cat <<'EOF'
- 打开 PDF 后发送 RUNNING_LOW / RUNNING_CRITICAL，页面仍可滚动/缩放，无崩溃/ANR。
- 后台再前台、翻页后渲染恢复；pdf_cache 文件与数据库指针一致，无半截文件。
- 后台时 am kill 再冷启动：App 安全回到列表，不崩溃；已写入的 lastReadPage 保留。
EOF
      ;;
    P16K-01)
      cat <<'EOF'
- getconf PAGE_SIZE 输出 16384；否则本 case 未覆盖，不能用 4 KB 设备冒充。
- debug APK 安装、冷启动、打开 PDF、双指缩放均正常；crash buffer 无 UnsatisfiedLinkError/dlopen 失败。
- 主机侧 zipalign -c -P 16 对同一个 APK 通过（若本机有 SDK 工具；没有则记录未运行）。
EOF
      ;;
    P16K-02)
      cat <<'EOF'
- getconf PAGE_SIZE 输出 16384；否则本 case 未覆盖。
- rehearsal APK 安装、冷启动、打开 PDF、双指缩放均正常；crash buffer 无 native load 失败。
- 主机侧 zipalign -c -P 16 对 dist/app-release-rehearsal.apk 通过（若工具可用）。
EOF
      ;;
    PDF-01)
      cat <<'EOF'
- PDF 可滚动、双指缩放、双击缩放；页码指示随滚动更新。
- 双页对开、笔记分屏、夜间反色、外部阅读器入口可用；返回不丢阅读位置。
- 旋转后页码保持；无崩溃、无空白页/错页。
EOF
      ;;
    *)
      echo "- 未定义预期。"
      ;;
  esac
}

case_steps() {
  case "$1" in
    API26-01)
      cat <<'EOF'
1. 干净安装：adb uninstall io.github.lionelsy.zoteroreader（如已安装）→ adb install -r <debug apk>。
2. 冷启动：adb shell am start -W -n io.github.lionelsy.zoteroreader/.MainActivity。
3. 观察首启卡片与三条路径，滚动到底部；点「去粘贴 Key」进设置，再按返回。
4. 记录 adb shell getprop ro.build.version.sdk 与 dumpsys package 的版本字段。
EOF
      ;;
    API29-01)
      cat <<'EOF'
1. 用测试 Zotero Key 完成同步，确认至少一篇带 PDF 的文献。
2. 设置 → OneDrive 卡片 → 展开「本地文件夹 PDF（可选）」→ 选择文件夹，选择 storage 目录本身。
3. 打开该文献的 PDF；检查 files/pdf_cache/<附件Key>/ 下出现副本。
4. force-stop 后冷启动，再次打开同一 PDF；检查授权仍在、原件未被改动。
EOF
      ;;
    API31-01)
      cat <<'EOF'
1. 安装 debug 包，设置 → Zotero 文库，粘贴只读测试 Key 并验证保存。
2. force-stop 后冷启动；检查设置页仍显示掩码 Key，立即同步可运行。
3. 查看 crash buffer 与设置页是否泄漏完整 Key/token；记录 API 31 的 Keystore 行为。
EOF
      ;;
    API34-01)
      cat <<'EOF'
1. 干净安装，走首启 → 设置 → 只读 Key → 同步。
2. 打开条目、长笔记/批注，再打开 PDF（本地 SAF 或 OneDrive 任一）。
3. 逐级返回：PDF → 详情 → 列表；再进设置并返回。
4. 制造一次网络失败（飞行模式）后恢复，点错误条「重试」；确认不重复写入。
EOF
      ;;
    API35-01)
      cat <<'EOF'
1. 在 API 35 设备启动，依次打开首启、设置、详情、PDF。
2. 检查状态栏/导航栏区域：关键文字和按钮不被遮挡；截图留证。
3. 旋转到横屏再返回；检查手势导航条与 inset；确认 App 未重启。
EOF
      ;;
    API36-01)
      cat <<'EOF'
1. 若当前是 debug 包，先 adb uninstall io.github.lionelsy.zoteroreader（会删除本地数据）。
2. adb install -r dist/app-release-rehearsal.apk；启动并记录 dumpsys package 版本。
3. 依次打开设置、列表、详情、PDF；旋转一次；检查 crash buffer。
4. 尝试 adb shell run-as io.github.lionelsy.zoteroreader id：release 包应失败，记录输出。
EOF
      ;;
    TAB-01)
      cat <<'EOF'
1. 用 10 英寸平板/平板模拟器（横屏宽度 ≥840dp，或等效宽窗口）安装并启动。
2. 确认侧栏 + 列表 + 详情三栏；收起/展开侧栏；选择不同条目。
3. 旋转竖屏/横屏；检查选中项、详情滚动位置与布局。
EOF
      ;;
    FOLD-01)
      cat <<'EOF'
1. 在折叠屏外屏启动，选择条目并打开 PDF 到某一页。
2. 展开内屏；观察布局是否切到三栏、当前条目/页码是否保留。
3. 折叠回外屏；再次展开；确认 App 未重启、无布局裁切。
EOF
      ;;
    A11Y-01)
      cat <<'EOF'
1. 系统设置启用 TalkBack；用双指滚动、双击激活。
2. 依次遍历首启卡片三条路径、抽屉、列表项、详情、设置、PDF 工具栏、笔记。
3. 记录每个控件的朗读文本/角色；关注图标按钮是否只有图标无标签、焦点是否被困。
4. 对 PDF 正文单独记录：位图只朗读页码，正文不可读（已知限制）。
EOF
      ;;
    FONT-01)
      cat <<'EOF'
1. adb shell settings put system font_scale 2.0；force-stop 后冷启动。
2. 遍历首启、设置、列表、详情、PDF 工具栏、笔记与对话框。
3. 检查裁切/重叠/按钮不可达；必要时滚动到底部。
4. 恢复：adb shell settings put system font_scale 1.0，并重启 App。
EOF
      ;;
    IME-01)
      cat <<'EOF'
1. 设置中依次聚焦 API Key、Client ID、OneDrive 路径、粘贴回调输入框。
2. 观察键盘弹起后输入框与提交按钮是否仍可见；输入长文本并滚动。
3. 按返回键确认先收键盘；旋转一次；检查输入内容。
4. 粘贴回调后确认剪贴板清理行为；记录中脱敏 code/state。
EOF
      ;;
    NAV-01)
      cat <<'EOF'
1. 系统设置切换为手势导航；从 PDF → 详情 → 列表逐级返回，再退出。
2. 在列表/详情/设置/PDF 各状态测试边缘滑动与抽屉手势。
3. 切换为三键导航，重复返回路径；确认语义一致。
EOF
      ;;
    LAND-01)
      cat <<'EOF'
1. 在列表、详情、设置、PDF 四种状态分别旋转到横屏再转回。
2. 检查选中项、详情滚动位置、PDF 页码、输入内容是否保留。
3. 手机与平板各做一轮；检查系统栏/键盘/对话框是否裁切。
EOF
      ;;
    LOWMEM-01)
      cat <<'EOF'
1. 打开 PDF 并翻到中间页；记录页码。
2. adb shell am send-trim-memory io.github.lionelsy.zoteroreader RUNNING_LOW，再 RUNNING_CRITICAL。
3. 回前台继续滚动/缩放；检查是否崩溃、白屏或缓存损坏。
4. 退到后台，adb shell am kill io.github.lionelsy.zoteroreader；冷启动后检查是否安全回列表且阅读进度保留。
EOF
      ;;
    P16K-01|P16K-02)
      cat <<'EOF'
1. 先确认 adb shell getconf PAGE_SIZE 输出 16384；不是则停止并记 notCovered。
2. 安装对应 APK（P16K-01=debug；P16K-02=rehearsal）。
3. 冷启动、打开 PDF、双指缩放、翻页；全程观察 crash buffer。
4. 主机侧若可用：zipalign -c -P 16 <apk>；记录退出码，不把未运行写成通过。
EOF
      ;;
    PDF-01)
      cat <<'EOF'
1. 打开一篇真实 PDF，滚动两页，双指缩放，双击复位/放大。
2. 打开双页对开、笔记分屏、夜间反色；用「更多操作」打开外部阅读器再返回。
3. 旋转一次并返回列表；检查页码指示与阅读位置。
EOF
      ;;
    *)
      echo "未定义步骤。"
      ;;
  esac
}

# ---------------------------------------------------------------------------
# 基础工具
# ---------------------------------------------------------------------------
find_adb() {
  if [[ -n "${ADB:-}" ]]; then
    if [[ -x "$ADB" ]]; then
      ADB_BIN="$ADB"
      return 0
    fi
    if command -v "$ADB" >/dev/null 2>&1; then
      ADB_BIN="$(command -v "$ADB")"
      return 0
    fi
  fi
  if command -v adb >/dev/null 2>&1; then
    ADB_BIN="$(command -v adb)"
    return 0
  fi
  local base
  for base in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do
    if [[ -n "$base" && -x "$base/platform-tools/adb" ]]; then
      ADB_BIN="$base/platform-tools/adb"
      return 0
    fi
  done
  return 1
}

adb_cmd() {
  if [[ -n "$SERIAL" ]]; then
    "$ADB_BIN" -s "$SERIAL" "$@"
  else
    "$ADB_BIN" "$@"
  fi
}

adb_shell() {
  adb_cmd shell "$@"
}

is_installed() {
  adb_shell pm list packages "$PACKAGE" 2>/dev/null \
    | tr -d '\r' \
    | grep -qx "package:$PACKAGE"
}

is_emulator() {
  local qemu
  qemu="$(adb_shell getprop ro.kernel.qemu 2>/dev/null | tr -d '\r' || true)"
  [[ "$qemu" == "1" ]]
}

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  elif command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    echo "unavailable"
  fi
}

# ---------------------------------------------------------------------------
# 设备与证据
# ---------------------------------------------------------------------------
select_device() {
  local devices_output device_ids count
  if ! devices_output="$(adb_cmd devices 2>&1)"; then
    echo "adb devices 执行失败：" >&2
    printf '%s\n' "$devices_output" >&2
    return 1
  fi
  device_ids="$(printf '%s\n' "$devices_output" | tr -d '\r' | awk 'NR > 1 && $2 == "device" { print $1 }')"
  count="$(printf '%s\n' "$device_ids" | grep -c . || true)"

  if [[ -n "$SERIAL" ]]; then
    if ! printf '%s\n' "$device_ids" | grep -qx "$SERIAL"; then
      echo "指定设备 $SERIAL 不在已授权设备列表中。" >&2
      printf '%s\n' "$devices_output" >&2
      return 1
    fi
    return 0
  fi

  if [[ "$count" -eq 0 ]]; then
    echo "没有已授权的 adb 设备。" >&2
    printf '%s\n' "$devices_output" >&2
    return 1
  fi
  if [[ "$count" -gt 1 ]]; then
    echo "检测到多台设备，请用 --serial 或 ANDROID_SERIAL 指定一台：" >&2
    printf '%s\n' "$device_ids" >&2
    return 1
  fi
  SERIAL="$device_ids"
}

device_info() {
  local out="$1"
  local prop value page_size font_scale nav_mode qemu
  {
    printf 'run_id=%s\n' "$RUN_ID"
    printf 'timestamp_utc=%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    printf 'device_serial=%s\n' "$SERIAL"
    printf 'adb=%s\n' "$ADB_BIN"
    for prop in \
      ro.product.manufacturer \
      ro.product.model \
      ro.product.device \
      ro.build.version.release \
      ro.build.version.sdk \
      ro.build.version.security_patch \
      ro.product.cpu.abi \
      ro.product.cpu.abilist \
      ro.build.fingerprint; do
      value="$(adb_shell getprop "$prop" 2>/dev/null | tr -d '\r' || true)"
      printf '%s=%s\n' "$prop" "$value"
    done
    printf 'wm_size=%s\n' "$(adb_shell wm size 2>/dev/null | tr '\n' ' ' | tr -d '\r' || true)"
    printf 'wm_density=%s\n' "$(adb_shell wm density 2>/dev/null | tr '\n' ' ' | tr -d '\r' || true)"
    page_size="$(adb_shell getconf PAGE_SIZE 2>/dev/null | tr -d '\r' || true)"
    [[ -z "$page_size" ]] && page_size="unknown"
    printf 'page_size=%s\n' "$page_size"
    font_scale="$(adb_shell settings get system font_scale 2>/dev/null | tr -d '\r' || true)"
    [[ -z "$font_scale" || "$font_scale" == "null" ]] && font_scale="default"
    printf 'font_scale=%s\n' "$font_scale"
    nav_mode="$(adb_shell settings get secure navigation_mode 2>/dev/null | tr -d '\r' || true)"
    [[ -z "$nav_mode" || "$nav_mode" == "null" ]] && nav_mode="unknown"
    printf 'navigation_mode=%s\n' "$nav_mode"
    qemu="$(adb_shell getprop ro.kernel.qemu 2>/dev/null | tr -d '\r' || true)"
    printf 'is_emulator=%s\n' "$([[ "$qemu" == "1" ]] && echo yes || echo no)"
    printf 'enabled_accessibility_services=%s\n' "$(adb_shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)"
  } | tee "$out"
}

package_info() {
  local out="$1"
  local dump version_name version_code path flags
  dump="$(adb_shell dumpsys package "$PACKAGE" 2>/dev/null || true)"
  version_name="$(printf '%s\n' "$dump" | sed -n 's/.*versionName=//p' | head -n 1)"
  version_code="$(printf '%s\n' "$dump" | sed -n 's/.*versionCode=\([0-9][0-9]*\).*/\1/p' | head -n 1)"
  path="$(adb_shell pm path "$PACKAGE" 2>/dev/null | tr '\n' ' ' | tr -d '\r' || true)"
  flags="$(printf '%s\n' "$dump" | sed -n 's/.*flags=\[\(.*\)\].*/\1/p' | head -n 1)"
  {
    printf 'package=%s\n' "$PACKAGE"
    printf 'versionName=%s\n' "$version_name"
    printf 'versionCode=%s\n' "$version_code"
    printf 'installed_path=%s\n' "$path"
    printf 'flags=%s\n' "$flags"
  } | tee "$out"
}

apk_info() {
  local apk="$1"
  if [[ ! -f "$apk" ]]; then
    echo "APK 不存在：$apk" >&2
    return 1
  fi
  : > "$EVIDENCE_DIR/apk-info.txt"
  printf 'apk=%s\n' "$apk" | tee -a "$EVIDENCE_DIR/apk-info.txt"
  printf 'size_bytes=%s\n' "$(wc -c < "$apk" | tr -d ' ')" | tee -a "$EVIDENCE_DIR/apk-info.txt"
  printf 'sha256=%s\n' "$(sha256_file "$apk")" | tee -a "$EVIDENCE_DIR/apk-info.txt"
}

write_case_note() {
  local id="$1"
  local case_dir="$EVIDENCE_DIR/$id"
  mkdir -p "$case_dir"
  {
    printf '# %s — %s\n\n' "$id" "$(case_title "$id")"
    printf -- '- 设备：%s\n' "$(case_device "$id")"
    printf -- '- 包版本：%s\n' "$(case_package "$id")"
    printf -- '- 证据目录：%s/\n' "$case_dir"
    printf '\n## 步骤\n\n'
    case_steps "$id"
    printf '\n## 预期\n\n'
    case_expected "$id"
  } > "$case_dir/notes.md"
}

record_result() {
  local id="$1"
  local result="$2"
  local note="${3:-}"
  case "$result" in
    pass) PASS_COUNT=$((PASS_COUNT + 1)) ;;
    fail) FAIL_COUNT=$((FAIL_COUNT + 1)) ;;
    notCovered) NOT_COVERED_COUNT=$((NOT_COVERED_COUNT + 1)) ;;
    n/a) NA_COUNT=$((NA_COUNT + 1)) ;;
  esac
  printf '%s\t%s\t%s\t%s\n' \
    "$id" "$result" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$note" \
    >> "$EVIDENCE_DIR/results.tsv"
}

capture_screenshot() {
  local case_dir="$1"
  local n file
  n=0
  for file in "$case_dir"/screen-*.png; do
    if [[ -e "$file" ]]; then
      n=$((n + 1))
    fi
  done
  n=$((n + 1))
  file="$case_dir/screen-$n.png"
  if adb_cmd exec-out screencap -p > "$file" 2>/dev/null && [[ -s "$file" ]]; then
    echo "已保存截图：$file"
  else
    rm -f "$file"
    echo "截图失败；请手动在设备上截图并按需归档。"
  fi
}

capture_crash() {
  local case_dir="$1"
  if adb_cmd logcat -d -b crash -v threadtime > "$case_dir/crash.txt" 2>/dev/null; then
    if [[ -s "$case_dir/crash.txt" ]]; then
      echo "已保存 crash buffer：$case_dir/crash.txt"
    else
      echo "(no crash buffer)" > "$case_dir/crash.txt"
      echo "crash buffer 为空。"
    fi
  else
    echo "crash buffer 读取失败。"
  fi
}

write_report() {
  local report="$EVIDENCE_DIR/report.md"
  local id result ts note
  {
    printf '# 设备冒烟执行记录\n\n'
    printf -- '- run_id: `%s`\n' "$RUN_ID"
    printf -- '- 生成时间 (UTC): `%s`\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    printf -- '- 操作者: `%s`\n' "${OPERATOR:-unknown}"
    printf -- '- 包变体: `%s`\n' "$VARIANT"
    printf -- '- 结果: pass=%s, fail=%s, notCovered=%s, n/a=%s\n' \
      "$PASS_COUNT" "$FAIL_COUNT" "$NOT_COVERED_COUNT" "$NA_COUNT"
    printf '\n## 设备信息\n\n```text\n'
    if [[ -f "$EVIDENCE_DIR/device-info.txt" ]]; then
      cat "$EVIDENCE_DIR/device-info.txt"
    else
      printf 'not collected\n'
    fi
    printf '```\n\n## 包信息\n\n```text\n'
    if [[ -f "$EVIDENCE_DIR/package-info.txt" ]]; then
      cat "$EVIDENCE_DIR/package-info.txt"
    else
      printf 'not collected\n'
    fi
    printf '```\n\n## APK\n\n```text\n'
    if [[ -f "$EVIDENCE_DIR/apk-info.txt" ]]; then
      cat "$EVIDENCE_DIR/apk-info.txt"
    else
      printf 'not collected\n'
    fi
    printf '```\n\n## 结果表\n\n'
    printf '| ID | 结果 | 时间 (UTC) | 备注 |\n'
    printf '| :--- | :--- | :--- | :--- |\n'
    if [[ -f "$EVIDENCE_DIR/results.tsv" ]]; then
      while IFS=$'\t' read -r id result ts note; do
        note="${note//|/\\|}"
        printf '| %s | %s | %s | %s |\n' "$id" "$result" "$ts" "$note"
      done < "$EVIDENCE_DIR/results.tsv"
    fi
  } > "$report"
  echo "报告：$report"
}

mark_all_not_covered() {
  local reason="$1"
  local id
  mkdir -p "$EVIDENCE_DIR"
  {
    printf 'run_id=%s\n' "$RUN_ID"
    printf 'reason=%s\n' "$reason"
    printf 'timestamp_utc=%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  } > "$EVIDENCE_DIR/device-info.txt"
  for id in $(selected_cases); do
    write_case_note "$id"
    record_result "$id" "notCovered" "$reason"
  done
  write_report
}

# ---------------------------------------------------------------------------
# 安装与启动
# ---------------------------------------------------------------------------
install_variant() {
  local apk
  case "$VARIANT" in
    debug) apk="$DEBUG_APK" ;;
    rehearsal) apk="$RELEASE_APK" ;;
    *)
      echo "未知变体：${VARIANT}（只支持 debug/rehearsal）" >&2
      exit 2
      ;;
  esac

  if [[ ! -f "$apk" ]]; then
    echo "APK 不存在：$apk" >&2
    echo "本脚本不运行 Gradle/Docker；请由工作流产出 APK 后用 --apk-debug/--apk-release 指定。" >&2
    exit 2
  fi

  apk_info "$apk"
  echo "安装变体：$VARIANT"
  echo "APK：$apk"

  if [[ "$UNINSTALL_FIRST" -eq 1 ]] && is_installed; then
    echo "警告：--uninstall-first 会删除本地文库、凭据、PDF 缓存与阅读进度（allowBackup=false）。"
    adb_cmd uninstall "$PACKAGE" || true
  fi

  local install_output install_rc
  set +e
  install_output="$(adb_cmd install -r "$apk" 2>&1)"
  install_rc=$?
  set -e
  printf '%s\n' "$install_output"
  if [[ "$install_rc" -ne 0 ]]; then
    if printf '%s' "$install_output" | grep -q 'INSTALL_FAILED_UPDATE_INCOMPATIBLE'; then
      echo >&2
      echo "签名不兼容：debug 证书与 rehearsal 证书不同，不能覆盖安装。" >&2
      echo "若确认可以丢失本地数据，执行：" >&2
      echo "  adb uninstall $PACKAGE" >&2
      echo "  然后重新运行本脚本（或加 --uninstall-first）。" >&2
      echo "注意：卸载会删除文库、凭据、PDF 缓存与阅读进度。" >&2
    fi
    exit 2
  fi

  if ! is_installed; then
    echo "安装命令返回成功，但 pm list packages 未找到 ${PACKAGE}。" >&2
    exit 2
  fi
  package_info "$EVIDENCE_DIR/package-info.txt"
}

launch_app() {
  local out
  adb_shell am force-stop "$PACKAGE" >/dev/null 2>&1 || true
  out="$(adb_shell am start -W -n "$PACKAGE/$MAIN_ACTIVITY" 2>&1)" || true
  printf '%s\n' "$out" | tee "$EVIDENCE_DIR/launch.txt"
  if printf '%s' "$out" | grep -qi 'Error'; then
    echo "启动失败：见 $EVIDENCE_DIR/launch.txt" >&2
    return 1
  fi
  return 0
}

# ---------------------------------------------------------------------------
# 交互式 case
# ---------------------------------------------------------------------------
run_case() {
  local id="$1"
  local required_variant case_dir answer note device_physical
  if ! case_id_known "$id"; then
    echo "未知 case：$id" >&2
    return 1
  fi

  required_variant="$(case_variant "$id")"
  if [[ "$required_variant" != "$VARIANT" ]]; then
    echo "跳过 ${id}：该 case 需要 ${required_variant} 变体（当前 ${VARIANT}），记 n/a。"
    record_result "$id" "n/a" "variant-mismatch:needs-$required_variant"
    return 0
  fi

  case_dir="$EVIDENCE_DIR/$id"
  mkdir -p "$case_dir"
  write_case_note "$id"

  echo
  echo "==============================================================================="
  echo "CASE $id — $(case_title "$id")"
  echo "设备：$(case_device "$id")"
  echo "包版本：$(case_package "$id")"
  echo "证据：$case_dir/"
  echo "-------------------------------------------------------------------------------"
  case_steps "$id"
  echo "-------------------------------------------------------------------------------"
  echo "预期："
  case_expected "$id"
  echo "==============================================================================="

  device_physical="$(case_requires_physical "$id")"
  if [[ "$device_physical" == "yes" ]] && is_emulator; then
    echo "警告：该 case 建议真机；当前是模拟器，结果只能作为补充证据。"
  fi

  if [[ ! -t 0 ]]; then
    echo "stdin 不是终端：不进入交互，记 notCovered（non-interactive）。"
    record_result "$id" "notCovered" "non-interactive"
    return 0
  fi

  while true; do
    printf '结果 [p]ass [f]ail [s]kip/notCovered [c]截图 [l]崩溃日志 [q]退出: '
    if ! read -r answer; then
      answer="s"
    fi
    case "$answer" in
      p|P)
        record_result "$id" "pass" "observed"
        echo "已记录 pass。"
        break
        ;;
      f|F)
        printf '失败备注（可留空）：'
        read -r note || note=""
        record_result "$id" "fail" "$note"
        capture_crash "$case_dir"
        echo "已记录 fail。"
        break
        ;;
      s|S)
        record_result "$id" "notCovered" "operator-skipped"
        echo "已记录 notCovered。"
        break
        ;;
      c|C)
        capture_screenshot "$case_dir"
        ;;
      l|L)
        capture_crash "$case_dir"
        ;;
      q|Q)
        echo "执行者退出；已记录的结果保留在 ${EVIDENCE_DIR}。"
        exit 4
        ;;
      *)
        echo "请输入 p/f/s/c/l/q。"
        ;;
    esac
  done
}

selected_cases() {
  local id
  for id in "${CASE_IDS[@]}"; do
    if [[ -n "$CASE_FILTER" ]]; then
      case " $CASE_FILTER " in
        *" $id "*) ;;
        *) continue ;;
      esac
    fi
    printf '%s\n' "$id"
  done
}

# ---------------------------------------------------------------------------
# 参数解析
# ---------------------------------------------------------------------------
while [[ $# -gt 0 ]]; do
  case "$1" in
    --list)
      MODE="list"
      shift
      ;;
    --plan|--dry-run)
      MODE="plan"
      shift
      while [[ $# -gt 0 && "$1" != --* ]]; do
        if [[ -n "$CASE_FILTER" ]]; then
          CASE_FILTER="$CASE_FILTER $1"
        else
          CASE_FILTER="$1"
        fi
        shift
      done
      ;;
    --install)
      MODE="install"
      shift
      if [[ $# -gt 0 && "$1" != --* ]]; then
        VARIANT="$1"
        shift
      fi
      ;;
    --run)
      MODE="run"
      shift
      while [[ $# -gt 0 && "$1" != --* ]]; do
        if [[ -n "$CASE_FILTER" ]]; then
          CASE_FILTER="$CASE_FILTER $1"
        else
          CASE_FILTER="$1"
        fi
        shift
      done
      ;;
    --variant)
      if [[ $# -lt 2 ]]; then
        echo "--variant 需要 debug 或 rehearsal" >&2
        exit 2
      fi
      VARIANT="$2"
      shift 2
      ;;
    --serial)
      if [[ $# -lt 2 ]]; then
        echo "--serial 需要设备序列号" >&2
        exit 2
      fi
      SERIAL="$2"
      shift 2
      ;;
    --apk-debug)
      if [[ $# -lt 2 ]]; then
        echo "--apk-debug 需要路径" >&2
        exit 2
      fi
      DEBUG_APK="$2"
      shift 2
      ;;
    --apk-release)
      if [[ $# -lt 2 ]]; then
        echo "--apk-release 需要路径" >&2
        exit 2
      fi
      RELEASE_APK="$2"
      shift 2
      ;;
    --evidence-dir)
      if [[ $# -lt 2 ]]; then
        echo "--evidence-dir 需要路径" >&2
        exit 2
      fi
      EVIDENCE_DIR="$2"
      shift 2
      ;;
    --no-install)
      NO_INSTALL=1
      shift
      ;;
    --uninstall-first)
      UNINSTALL_FIRST=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      if case_id_known "$1"; then
        if [[ -n "$CASE_FILTER" ]]; then
          CASE_FILTER="$CASE_FILTER $1"
        else
          CASE_FILTER="$1"
        fi
        shift
      else
        echo "未知参数：$1" >&2
        usage >&2
        exit 2
      fi
      ;;
  esac
done

case "$VARIANT" in
  debug|rehearsal) ;;
  *)
    echo "未知变体：${VARIANT}（只支持 debug/rehearsal）" >&2
    exit 2
    ;;
esac

if [[ -n "$CASE_FILTER" ]]; then
  for filter_id in $CASE_FILTER; do
    if ! case_id_known "$filter_id"; then
      echo "未知 case：$filter_id" >&2
      exit 2
    fi
  done
fi

if [[ "$DEBUG_APK" != /* ]]; then
  DEBUG_APK="$ROOT_DIR/$DEBUG_APK"
fi
if [[ "$RELEASE_APK" != /* ]]; then
  RELEASE_APK="$ROOT_DIR/$RELEASE_APK"
fi

RUN_ID="$(date -u +%Y%m%dT%H%M%SZ)-$VARIANT"
if [[ -z "$EVIDENCE_DIR" ]]; then
  EVIDENCE_DIR="$ROOT_DIR/.zcode/device-evidence/$RUN_ID"
elif [[ "$EVIDENCE_DIR" != /* ]]; then
  EVIDENCE_DIR="$ROOT_DIR/$EVIDENCE_DIR"
fi

# ---------------------------------------------------------------------------
# 模式
# ---------------------------------------------------------------------------
if [[ -z "$MODE" ]]; then
  usage
  exit 2
fi

if [[ "$MODE" == "list" ]]; then
  printf '%-10s %-10s %-36s %s\n' "CASE" "VARIANT" "DEVICE" "TITLE"
  for id in "${CASE_IDS[@]}"; do
    printf '%-10s %-10s %-36s %s\n' \
      "$id" "$(case_variant "$id")" "$(case_device "$id")" "$(case_title "$id")"
  done
  exit 0
fi

if [[ "$MODE" == "plan" ]]; then
  echo "# 设备矩阵执行计划"
  echo
  echo "- 证据根目录（计划）：$EVIDENCE_DIR"
  echo "- 包变体：$VARIANT"
  echo "- debug APK：$DEBUG_APK"
  echo "- rehearsal APK：$RELEASE_APK"
  if ! find_adb; then
    echo "- 注意：当前主机未找到 adb。设置 ANDROID_HOME/ANDROID_SDK_ROOT 或 PATH 后才能真正执行。"
  else
    echo "- adb：$ADB_BIN"
  fi
  for apk in "$DEBUG_APK" "$RELEASE_APK"; do
    if [[ -f "$apk" ]]; then
      echo "- APK 存在：$apk ($(wc -c < "$apk" | tr -d ' ') B, sha256=$(sha256_file "$apk"))"
    else
      echo "- APK 缺失：$apk"
    fi
  done
  echo
  selected_cases | while read -r id; do
    echo "## $id — $(case_title "$id")"
    echo
    echo "- 设备：$(case_device "$id")"
    echo "- 包版本：$(case_package "$id")（当前变体：${VARIANT}）"
    echo "- 证据：$EVIDENCE_DIR/$id/"
    echo "- 预期："
    case_expected "$id" | sed 's/^/  /'
    echo "- 步骤："
    case_steps "$id" | sed 's/^/  /'
    echo
  done
  exit 0
fi

if ! find_adb; then
  echo "未找到 adb。本机没有设备工具，设备项全部 notCovered。" >&2
  echo "提示：设置 ANDROID_HOME/ANDROID_SDK_ROOT，或把 platform-tools 加入 PATH。" >&2
  mark_all_not_covered "adb-not-found"
  exit 3
fi

if ! select_device; then
  echo "没有可用设备；所有 case 记为 notCovered。" >&2
  mark_all_not_covered "no-authorized-device"
  exit 3
fi

mkdir -p "$EVIDENCE_DIR"
device_info "$EVIDENCE_DIR/device-info.txt"

if [[ "$MODE" == "install" ]]; then
  install_variant
  launch_app || true
  write_report
  exit 0
fi

# MODE=run
if [[ "$NO_INSTALL" -eq 0 ]]; then
  install_variant
else
  if ! is_installed; then
    echo "设备上没有 ${PACKAGE}；--no-install 需要预先安装。" >&2
    exit 2
  fi
  package_info "$EVIDENCE_DIR/package-info.txt"
fi

launch_app || true

for id in $(selected_cases); do
  run_case "$id"
done

echo
echo "结果汇总：pass=$PASS_COUNT fail=$FAIL_COUNT notCovered=$NOT_COVERED_COUNT n/a=$NA_COUNT"
write_report

if [[ "$FAIL_COUNT" -gt 0 ]]; then
  exit 1
fi
if [[ "$NOT_COVERED_COUNT" -gt 0 || "$PASS_COUNT" -eq 0 ]]; then
  exit 3
fi
exit 0
