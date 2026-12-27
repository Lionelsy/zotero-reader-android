#!/usr/bin/env bash
# =============================================================================
# upgrade-rehearsal.sh — 同签名原位升级演练
#
# 目的
#   1. 在同一台设备上用同一 applicationId + 同一签名证书安装“上一版”基线包；
#   2. 在基线包里写入可识别的已读状态、PDF 断点页码、离线 PDF 缓存；
#   3. 用 adb install -r 原位安装候选包；
#   4. 在可读取应用私有数据时（debuggable 包或 root adb）对 Room DB 与
#      files/pdf_cache 做前后快照并逐项 diff；先在 install -r 后取 post-install
#      快照，再在离线且禁用自动同步的条件下首次启动候选包、等待进程与 Room
#      初始化后 force-stop 取 post-first-launch 快照，允许 schema user_version
#      合法递增并核对数据无丢失；不可读取时降级为人工记录/核对，并明确标 notCovered；
#   5. 覆盖旧 Debug 用户风险：验证 debug 证书包无法被候选包覆盖（预期失败），
#      以及卸载会永久删除本地数据（破坏性，必须显式授权）。
#
# 不做什么
#   - 不运行 Gradle/Docker，不构建、不签名、不 zipalign APK；APK 由工作流产出。
#   - 不改 versionCode/versionName/applicationId，不写 app/ 或任何构建文件。
#   - 没有设备/adb 时所有设备项记 notCovered，绝不写成 pass。
#   - 不自动切换飞行模式、不自动改系统设置；离线 PDF 核对由执行者手动完成。
#
# 退出码
#   0  所有 applicable 检查 pass，且没有 notCovered
#   1  至少一个检查 fail
#   2  用法错误、APK 缺失/不可读、adb 存在但参数不完整
#   3  adb/设备不可用，或存在 notCovered（覆盖不完整，包括无 root 时无法读 DB）
#   4  执行者中途退出
#
# 示例
#   scripts/upgrade-rehearsal.sh --list
#   scripts/upgrade-rehearsal.sh --plan --baseline dist/drill/v1.apk --candidate dist/drill/v2.apk
#   scripts/upgrade-rehearsal.sh --preflight --baseline dist/drill/v1.apk --candidate dist/drill/v2.apk
#   scripts/upgrade-rehearsal.sh --run --baseline dist/drill/v1.apk --candidate dist/drill/v2.apk
#   scripts/upgrade-rehearsal.sh --run --baseline dist/drill/v1.apk --candidate dist/drill/v2.apk \
#       --debug-apk app/build/outputs/apk/debug/app-debug.apk \
#       --allow-destructive-uninstall
#   scripts/upgrade-rehearsal.sh --run --baseline ... --candidate ... --serial emulator-5554 \
#       --allow-adb-root --evidence-dir dist/upgrade-evidence/2026-12-03-root
#
# 完整步骤、失败判据与包准备方法见 docs/releasing.md §6.3。
# =============================================================================

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PACKAGE="io.github.lionelsy.zoteroreader"
MAIN_ACTIVITY=".MainActivity"
DB_NAME="zotero_od.db"
PDF_CACHE_DIR="pdf_cache"
GENERAL_PREFS_NAME="zotero_od_general_prefs"
SECRET_PREFS_NAME="zotero_od_secure_secrets"
SECRET_CONTAINER_NAME="zotero_reader_secure_secrets_v2.bin"

BASELINE_APK=""
CANDIDATE_APK=""
DEBUG_APK=""
SERIAL="${ANDROID_SERIAL:-}"
EVIDENCE_DIR=""
MODE=""
CASE_FILTER=""
UNINSTALL_FIRST=0
ALLOW_DESTRUCTIVE=0
ALLOW_ADB_ROOT=0
ASSUME_YES=0

ADB_BIN=""
AAPT_BIN=""
APKSIGNER_BIN=""
APKANALYZER_BIN=""

RUN_ID=""
PASS_COUNT=0
FAIL_COUNT=0
NOT_COVERED_COUNT=0
NA_COUNT=0
RECORD_RESULTS=0

PRE_RESULT=""
PRE_NOTE=""
UPG_INSTALLED=0
FIRST_LAUNCH_PID=""
DBG01_RESULT=""
CASE_RESULT=""
PROMPT_VALUE=""
BASELINE_VC=""
CANDIDATE_VC=""
CANDIDATE_DEBUGGABLE=""

CASE_IDS=(
  PRE-01
  UPG-01
  UPG-02
  DBG-01
  DBG-02
)

usage() {
  cat <<'EOF'
upgrade-rehearsal.sh — 同签名原位升级演练（手动检查提示器 + 数据快照对比）

用法：
  scripts/upgrade-rehearsal.sh --list
      列出 case、所需条件与标题。
  scripts/upgrade-rehearsal.sh --plan [--baseline PATH] [--candidate PATH]
      只打印计划、步骤、预期与失败判据；不调用 adb、不安装、不写文件。
  scripts/upgrade-rehearsal.sh --preflight --baseline PATH --candidate PATH
      只在主机侧检查两个 APK 的包名、版本序与签名指纹；不调用 adb。
  scripts/upgrade-rehearsal.sh --run --baseline PATH --candidate PATH [CASE...]
      执行完整演练（安装、播种、install -r、快照、人工核对）。

选项：
  --baseline PATH              上一版/内部演练基线 APK（必须已签名）。
  --candidate PATH             候选包 APK（必须已签名，versionCode 更大）。
  --debug-apk PATH             旧 Debug 包；提供后才运行 DBG-01/DBG-02。
  --serial SERIAL              指定 adb 设备；也可以设 ANDROID_SERIAL。
  --evidence-dir PATH          证据目录（默认 dist/upgrade-evidence/<UTC>）。
  --uninstall-first            UPG-01 开始前卸载同包名应用（破坏性，会删数据；
                               还需 --allow-destructive-uninstall）。
  --allow-destructive-uninstall
                               允许 DBG-01/DBG-02 的卸载步骤（破坏性，会删数据）。
  --yes                        配合 --allow-destructive-uninstall 跳过交互确认。
  --allow-adb-root             允许尝试 adb root（仅 userdebug/emulator）读取私有数据。
  --case ID...                 只跑指定 case（也可直接写 case ID）。
  -h, --help                   显示本帮助。

CASE：
  PRE-01  主机侧：包名/签名/版本序预检
  UPG-01  同签名原位升级（install -r）与首次启动后 Room DB/pdf_cache 快照 diff
  UPG-02  升级后冷启动、已读/页码/离线 PDF/凭据人工核对
  DBG-01  旧 Debug 包 → 候选包：预期签名冲突且旧数据不变
  DBG-02  卸载旧 Debug 包：数据不可恢复风险确认（破坏性）

结果取值：pass / fail / notCovered / n/a。
没有设备、adb 不可用、执行者跳过、非交互环境、种子数据不足，一律 notCovered。
EOF
}

# ---------------------------------------------------------------------------
# 基础工具
# ---------------------------------------------------------------------------
have() {
  command -v "$1" >/dev/null 2>&1
}

sha256_file() {
  if have shasum; then
    shasum -a 256 "$1" | awk '{print $1}'
  elif have sha256sum; then
    sha256sum "$1" | awk '{print $1}'
  else
    echo "unavailable"
  fi
}

# POSIX 单引号转义；用于把路径/脚本作为一个参数送进设备 shell。
shquote() {
  printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"
}

find_adb() {
  if [[ -n "${ADB:-}" ]]; then
    if [[ -x "$ADB" ]]; then
      ADB_BIN="$ADB"
      return 0
    fi
    if have "$ADB"; then
      ADB_BIN="$(command -v "$ADB")"
      return 0
    fi
  fi
  if have adb; then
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

find_build_tool() {
  local name="$1" base dir
  if have "$name"; then
    command -v "$name"
    return 0
  fi
  for base in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do
    [[ -n "$base" ]] || continue
    dir="$(ls -1d "$base"/build-tools/* 2>/dev/null | sort -t. -k1,1n | tail -n 1 || true)"
    if [[ -n "$dir" && -x "$dir/$name" ]]; then
      printf '%s\n' "$dir/$name"
      return 0
    fi
    if [[ -x "$base/cmdline-tools/latest/bin/$name" ]]; then
      printf '%s\n' "$base/cmdline-tools/latest/bin/$name"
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

is_installed() {
  adb_shell pm list packages "$PACKAGE" 2>/dev/null \
    | tr -d '\r' \
    | grep -qx "package:$PACKAGE"
}

device_info() {
  local out="$1" prop value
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
      ro.build.fingerprint \
      ro.debuggable; do
      value="$(adb_shell getprop "$prop" 2>/dev/null | tr -d '\r' || true)"
      printf '%s=%s\n' "$prop" "$value"
    done
    printf 'page_size=%s\n' "$(adb_shell getconf PAGE_SIZE 2>/dev/null | tr -d '\r' || true)"
  } | tee "$out"
}

package_info() {
  local out="$1" dump version_name version_code path flags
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

installed_version_code() {
  adb_shell dumpsys package "$PACKAGE" 2>/dev/null \
    | sed -n 's/.*versionCode=\([0-9][0-9]*\).*/\1/p' \
    | head -n 1 | tr -d '\r'
}

installed_version_name() {
  adb_shell dumpsys package "$PACKAGE" 2>/dev/null \
    | sed -n 's/.*versionName=//p' \
    | head -n 1 | tr -d '\r'
}

# ---------------------------------------------------------------------------
# APK 元数据（主机侧，只读）
# ---------------------------------------------------------------------------
APK_PKG=""
APK_VC=""
APK_VN=""
APK_SIGNER=""
APK_DEBUGGABLE="unknown"
APK_SIGN_OK=0
APK_SHA=""

apk_meta() {
  local apk="$1" badging=""
  APK_PKG=""
  APK_VC=""
  APK_VN=""
  APK_SIGNER=""
  APK_DEBUGGABLE="unknown"
  APK_SIGN_OK=0
  APK_SHA="$(sha256_file "$apk")"

  if [[ ! -f "$apk" ]]; then
    return 1
  fi

  if [[ -n "$AAPT_BIN" ]]; then
    badging="$("$AAPT_BIN" dump badging "$apk" 2>/dev/null || true)"
    if [[ -n "$badging" ]]; then
      APK_PKG="$(printf '%s\n' "$badging" | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -n 1)"
      APK_VC="$(printf '%s\n' "$badging" | sed -n "s/^package: .* versionCode='\([^']*\)'.*/\1/p" | head -n 1)"
      APK_VN="$(printf '%s\n' "$badging" | sed -n "s/^package: .* versionName='\([^']*\)'.*/\1/p" | head -n 1)"
      if printf '%s\n' "$badging" | grep -q '^application-debuggable'; then
        APK_DEBUGGABLE="true"
      else
        APK_DEBUGGABLE="false"
      fi
    fi
  fi

  if [[ -z "$APK_PKG" && -n "$APKANALYZER_BIN" ]]; then
    APK_PKG="$("$APKANALYZER_BIN" manifest application-id "$apk" 2>/dev/null | tr -d '\r' || true)"
    APK_VC="$("$APKANALYZER_BIN" manifest version-code "$apk" 2>/dev/null | tr -d '\r' || true)"
    APK_VN="$("$APKANALYZER_BIN" manifest version-name "$apk" 2>/dev/null | tr -d '\r' || true)"
    APK_DEBUGGABLE="$("$APKANALYZER_BIN" manifest debuggable "$apk" 2>/dev/null | tr -d '\r' || true)"
    [[ -n "$APK_DEBUGGABLE" ]] || APK_DEBUGGABLE="unknown"
  fi

  if [[ -n "$APKSIGNER_BIN" ]]; then
    local certs
    if certs="$("$APKSIGNER_BIN" verify --print-certs "$apk" 2>&1)"; then
      APK_SIGN_OK=1
      APK_SIGNER="$(printf '%s\n' "$certs" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p' | head -n 1)"
    else
      APK_SIGN_OK=0
      APK_SIGNER=""
    fi
  fi
  return 0
}

# ---------------------------------------------------------------------------
# 应用私有数据访问：run-as（debuggable）/ root adb / 不可读
# ---------------------------------------------------------------------------
data_access_mode() {
  if adb_shell run-as "$PACKAGE" id >/dev/null 2>&1; then
    echo "run-as"
    return 0
  fi

  local uid
  uid="$(adb_shell id -u 2>/dev/null | tr -d '\r' || true)"
  if [[ "$uid" == "0" ]]; then
    echo "root"
    return 0
  fi

  if [[ "$ALLOW_ADB_ROOT" -eq 1 ]]; then
    adb_cmd root >/dev/null 2>&1 || true
    adb_cmd wait-for-device >/dev/null 2>&1 || true
    sleep 1
    uid="$(adb_shell id -u 2>/dev/null | tr -d '\r' || true)"
    if [[ "$uid" == "0" ]]; then
      echo "root"
      return 0
    fi
  fi

  echo "none"
}

app_data_path() {
  local rel="$1"
  if [[ "$2" == "root" ]]; then
    printf '/data/data/%s/%s' "$PACKAGE" "$rel"
  else
    printf '%s' "$rel"
  fi
}

app_file_exists() {
  local mode="$1" rel="$2" path
  path="$(app_data_path "$rel" "$mode")"
  if [[ "$mode" == "run-as" ]]; then
    adb_cmd shell "run-as $PACKAGE test -f $(shquote "$path")" >/dev/null 2>&1
  elif [[ "$mode" == "root" ]]; then
    adb_cmd shell "test -f $(shquote "$path")" >/dev/null 2>&1
  else
    return 1
  fi
}

app_cat() {
  local mode="$1" rel="$2" path
  path="$(app_data_path "$rel" "$mode")"
  if [[ "$mode" == "run-as" ]]; then
    adb_cmd exec-out "run-as $PACKAGE cat $(shquote "$path")"
  elif [[ "$mode" == "root" ]]; then
    adb_cmd exec-out "cat $(shquote "$path")"
  else
    return 1
  fi
}

app_list_dir() {
  local mode="$1" rel="$2" path
  path="$(app_data_path "$rel" "$mode")"
  if [[ "$mode" == "run-as" ]]; then
    adb_cmd exec-out "run-as $PACKAGE ls $(shquote "$path")" 2>/dev/null || true
  elif [[ "$mode" == "root" ]]; then
    adb_cmd exec-out "ls $(shquote "$path")" 2>/dev/null || true
  fi
}

# 输出 hash<TAB>size<TAB>path（path 仍在设备形态，由调用者剥前缀）。
pdf_manifest() {
  local mode="$1" target script
  if [[ "$mode" == "run-as" ]]; then
    target="files/$PDF_CACHE_DIR"
  else
    target="/data/data/$PACKAGE/files/$PDF_CACHE_DIR"
  fi
  script="$(cat <<EOS
find $target -type f -exec sh -c 'for f do h=\$(sha256sum "\$f" 2>/dev/null | cut -d" " -f1); [ -n "\$h" ] || h=UNAVAILABLE; s=\$(stat -c %s "\$f" 2>/dev/null || echo 0); printf "%s\t%s\t%s\n" "\$h" "\$s" "\$f"; done' sh {} +
EOS
)"
  if [[ "$mode" == "run-as" ]]; then
    adb_cmd exec-out "run-as $PACKAGE sh -c $(shquote "$script")"
  elif [[ "$mode" == "root" ]]; then
    adb_cmd exec-out "sh -c $(shquote "$script")"
  else
    return 1
  fi
}

# ---------------------------------------------------------------------------
# 快照与对比
# ---------------------------------------------------------------------------

# Prints "v2 legacy" with yes/no for the two credential-container probes, or fails (1) when
# access.txt lacks either field (an older/incomplete snapshot must not be treated as preserved).
read_credential_presence() {
  local access="$1" v2 legacy
  [[ -f "$access" ]] || return 1
  v2="$(sed -n 's/^v2_secret_container_present=//p' "$access" | head -n 1)"
  legacy="$(sed -n 's/^legacy_secret_prefs_present=//p' "$access" | head -n 1)"
  case "$v2" in yes|no) ;; *) return 1 ;; esac
  case "$legacy" in yes|no) ;; *) return 1 ;; esac
  printf '%s %s\n' "$v2" "$legacy"
}

# check_credentials_preserved <pre_access.txt> <post_access.txt> install|first-launch
# 0 preserved; 1 a previously present credential container disappeared; 2 evidence incomplete.
# On first launch the legacy shared_prefs XML may migrate into the v2 no_backup container, so a
# legacy-only baseline may pass with legacy=no only if v2=yes. The v2 container itself may never
# disappear, and install -r before any launch must preserve both probes unchanged.
check_credentials_preserved() {
  local pre="$1" post="$2" phase="$3" pre_values post_values pre_v2 pre_legacy post_v2 post_legacy
  pre_values="$(read_credential_presence "$pre")" || return 2
  post_values="$(read_credential_presence "$post")" || return 2
  read -r pre_v2 pre_legacy <<<"$pre_values"
  read -r post_v2 post_legacy <<<"$post_values"
  case "$phase" in
    install)
      if [[ "$pre_v2" == "yes" && "$post_v2" != "yes" ]]; then return 1; fi
      if [[ "$pre_legacy" == "yes" && "$post_legacy" != "yes" ]]; then return 1; fi
      ;;
    first-launch)
      if [[ "$pre_v2" == "yes" && "$post_v2" != "yes" ]]; then return 1; fi
      if [[ "$pre_legacy" == "yes" && "$post_legacy" != "yes" && "$post_v2" != "yes" ]]; then
        return 1
      fi
      ;;
    *) return 2 ;;
  esac
  return 0
}

# Prints enabled | disabled | disabled-absent | unknown for the installed package's general prefs.
general_prefs_auto_sync_state() {
  local mode="$1" xml
  if [[ "$mode" == "none" ]]; then
    echo "unknown"
    return 0
  fi
  if ! app_file_exists "$mode" "shared_prefs/$GENERAL_PREFS_NAME.xml"; then
    echo "disabled-absent"
    return 0
  fi
  xml="$(app_cat "$mode" "shared_prefs/$GENERAL_PREFS_NAME.xml" 2>/dev/null || true)"
  if [[ -z "$xml" ]]; then
    echo "unknown"
    return 0
  fi
  if printf '%s\n' "$xml" | grep -F 'name="auto_sync_enabled"' | grep -qF 'value="true"'; then
    echo "enabled"
  else
    echo "disabled"
  fi
}

# Prints complete | unavailable | unknown. Only complete snapshots prove every PDF hash was read.
snapshot_pdf_hash_status() {
  local dir="$1"
  if grep -q '^UNAVAILABLE' "$dir/pdf-files.tsv" 2>/dev/null; then
    echo "unavailable"
    return 1
  fi
  if [[ -f "$dir/access.txt" ]]; then
    if grep -qx 'pdf_hash=unavailable' "$dir/access.txt"; then
      echo "unavailable"
      return 1
    fi
    if grep -qx 'pdf_hash=complete' "$dir/access.txt"; then
      echo "complete"
      return 0
    fi
  fi
  echo "unknown"
  return 1
}

# Prints the numeric user_version in a snapshot's schema.txt; fails when missing/invalid.
snapshot_schema_version() {
  local dir="$1" value
  [[ -f "$dir/schema.txt" ]] || return 1
  value="$(sed -n 's/^user_version=//p' "$dir/schema.txt" | head -n 1)"
  case "$value" in
    ''|*[!0-9]*) return 1 ;;
  esac
  printf '%s\n' "$value"
}

# write_schema_evolution <pre_dir> <post_install_dir> <post_first_launch_dir> <out_file>
# 0 unchanged or legally increased (after >= before); 1 schema regression (after < before);
# 2 schema.txt missing/invalid in before or after snapshot. post_install is recorded for context.
write_schema_evolution() {
  local pre_dir="$1" post_install_dir="$2" post_first_dir="$3" out="$4"
  local before after post_install delta result rc=0
  before="$(snapshot_schema_version "$pre_dir" || true)"
  post_install="$(snapshot_schema_version "$post_install_dir" || true)"
  after="$(snapshot_schema_version "$post_first_dir" || true)"
  {
    printf 'schema_before=%s\n' "${before:-unreadable}"
    printf 'schema_post_install=%s\n' "${post_install:-unreadable}"
    printf 'schema_after=%s\n' "${after:-unreadable}"
  } > "$out"
  if [[ -z "$before" || -z "$after" ]]; then
    printf 'schema_evolution=unreadable\n' >> "$out"
    return 2
  fi
  before=$((10#$before))
  after=$((10#$after))
  delta=$((after - before))
  if [[ "$after" -lt "$before" ]]; then
    result="decreased"
    rc=1
  elif [[ "$after" -gt "$before" ]]; then
    result="increased"
  else
    result="unchanged"
  fi
  {
    printf 'schema_delta=%s\n' "$delta"
    printf 'schema_evolution=%s\n' "$result"
  } >> "$out"
  return "$rc"
}

snapshot_app_data() {
  local phase="$1"
  local dir="$EVIDENCE_DIR/snapshots/$phase"
  mkdir -p "$dir"

  adb_shell am force-stop "$PACKAGE" >/dev/null 2>&1 || true

  local mode
  mode="$(data_access_mode)"
  {
    printf 'phase=%s\n' "$phase"
    printf 'access_mode=%s\n' "$mode"
    printf 'timestamp_utc=%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  } > "$dir/access.txt"

  if [[ "$mode" == "none" ]]; then
    printf 'reason=non-debuggable-and-no-root\n' >> "$dir/access.txt"
    return 1
  fi

  local f base
  for f in "databases/$DB_NAME" "databases/$DB_NAME-wal" "databases/$DB_NAME-shm"; do
    base="$(basename "$f")"
    if app_file_exists "$mode" "$f"; then
      app_cat "$mode" "$f" > "$dir/$base" 2>/dev/null || true
      if [[ ! -s "$dir/$base" ]]; then
        rm -f "$dir/$base"
      fi
    fi
  done

  if [[ ! -s "$dir/$DB_NAME" ]]; then
    printf 'db_missing=databases/%s\n' "$DB_NAME" >> "$dir/access.txt"
    return 1
  fi

  app_list_dir "$mode" "shared_prefs" > "$dir/shared-prefs.txt" 2>/dev/null || true
  if app_file_exists "$mode" "no_backup/$SECRET_CONTAINER_NAME"; then
    printf 'v2_secret_container_present=yes\n' >> "$dir/access.txt"
  else
    printf 'v2_secret_container_present=no\n' >> "$dir/access.txt"
  fi
  if app_file_exists "$mode" "shared_prefs/$SECRET_PREFS_NAME.xml"; then
    printf 'legacy_secret_prefs_present=yes\n' >> "$dir/access.txt"
  else
    printf 'legacy_secret_prefs_present=no\n' >> "$dir/access.txt"
  fi
  if app_file_exists "$mode" "shared_prefs/$GENERAL_PREFS_NAME.xml"; then
    printf 'general_prefs_present=yes\n' >> "$dir/access.txt"
  else
    printf 'general_prefs_present=no\n' >> "$dir/access.txt"
  fi

  local prefix
  if [[ "$mode" == "run-as" ]]; then
    prefix="files/"
  else
    prefix="/data/data/$PACKAGE/files/"
  fi
  : > "$dir/pdf-files.tsv"
  : > "$dir/pdf-files.raw"
  : > "$dir/pdf-manifest.err"
  local manifest_rc=0
  pdf_manifest "$mode" > "$dir/pdf-files.raw" 2>>"$dir/pdf-manifest.err" || manifest_rc=$?
  awk -F '\t' -v p="$prefix" 'BEGIN { OFS="\t" } NF >= 3 { $3 = substr($3, length(p) + 1); print }' \
    "$dir/pdf-files.raw" > "$dir/pdf-files.tsv"
  rm -f "$dir/pdf-files.raw"

  local pdf_hash_reason=""
  if grep -q '^UNAVAILABLE' "$dir/pdf-files.tsv" 2>/dev/null; then
    pdf_hash_reason="unavailable-hash"
  elif [[ "$manifest_rc" -ne 0 ]]; then
    pdf_hash_reason="manifest-failed"
  elif [[ -s "$dir/pdf-manifest.err" ]]; then
    pdf_hash_reason="manifest-error"
  fi
  if [[ -n "$pdf_hash_reason" ]]; then
    printf 'pdf_hash=unavailable\n' >> "$dir/access.txt"
    printf 'pdf_hash_reason=%s\n' "$pdf_hash_reason" >> "$dir/access.txt"
  else
    printf 'pdf_hash=complete\n' >> "$dir/access.txt"
  fi

  if have python3; then
    if ! python3 -I - "$dir" <<'PY'
import os
import sqlite3
import sys

d = sys.argv[1]
db = os.path.join(d, "zotero_od.db")


def clean(value):
    if value is None:
        return ""
    return str(value).replace("\t", " ").replace("\r", " ").replace("\n", " ")


def dump(name, rows, header):
    path = os.path.join(d, name)
    with open(path, "w", encoding="utf-8") as f:
        for row in rows:
            f.write("\t".join(clean(c) for c in row) + "\n")
    if header:
        pass


try:
    con = sqlite3.connect(db)
    cur = con.cursor()

    version = cur.execute("PRAGMA user_version").fetchone()[0]
    with open(os.path.join(d, "schema.txt"), "w", encoding="utf-8") as f:
        f.write("user_version=%s\n" % version)

    queries = [
        ("items_total", "SELECT COUNT(*) FROM items"),
        ("items_active", "SELECT COUNT(*) FROM items WHERE deleted=0 AND isTrashed=0"),
        ("items_read", "SELECT COUNT(*) FROM items WHERE isRead=1"),
        ("notes_active", "SELECT COUNT(*) FROM notes WHERE isDeleted=0"),
        ("annotations_active", "SELECT COUNT(*) FROM annotations WHERE isDeleted=0"),
        ("attachments_total", "SELECT COUNT(*) FROM attachments"),
        ("attachments_page_progress",
         "SELECT COUNT(*) FROM attachments WHERE isDeleted=0 AND lastReadPage > 0"),
        ("attachments_cached",
         "SELECT COUNT(*) FROM attachments WHERE isDeleted=0 "
         "AND localCachePath IS NOT NULL AND localCachePath != ''"),
    ]
    with open(os.path.join(d, "counts.txt"), "w", encoding="utf-8") as f:
        for key, sql in queries:
            f.write("%s=%s\n" % (key, cur.execute(sql).fetchone()[0]))

    dump("read-items.tsv",
         cur.execute(
             "SELECT key, isRead, COALESCE(lastReadAt, '') FROM items "
             "WHERE isRead=1 OR lastReadAt IS NOT NULL ORDER BY key"
         ).fetchall(),
         True)
    dump("read-titles.tsv",
         cur.execute("SELECT key, title FROM items WHERE isRead=1 ORDER BY key").fetchall(),
         True)
    dump("page-progress.tsv",
         cur.execute(
             "SELECT key, COALESCE(parentItemKey,''), filename, lastReadPage, totalPages, "
             "COALESCE(localCachePath,'') FROM attachments WHERE isDeleted=0 ORDER BY key"
         ).fetchall(),
         True)
    dump("cached-pdfs.tsv",
         cur.execute(
             "SELECT key, localCachePath, cachedSizeBytes FROM attachments "
             "WHERE isDeleted=0 AND localCachePath IS NOT NULL AND localCachePath != '' "
             "ORDER BY key"
         ).fetchall(),
         True)
    con.close()
except Exception as exc:  # noqa: BLE001 - 证据脚本要保留原始错误
    sys.stderr.write("db_summary_error=%s\n" % exc)
    sys.exit(1)
PY
    then
      printf 'db_summary=failed\n' >> "$dir/access.txt"
    fi
  else
    printf 'python3=missing\n' >> "$dir/access.txt"
  fi

  return 0
}

compare_snapshots() {
  local pre="$1" post="$2" out="$3" f any_diff=0
  : > "$out"

  for f in schema.txt counts.txt read-items.tsv page-progress.tsv cached-pdfs.tsv pdf-files.tsv; do
    if [[ ! -f "$pre/$f" || ! -f "$post/$f" ]]; then
      printf 'MISSING\t%s\n' "$f" >> "$out"
      return 2
    fi
  done

  # A missing/partial PDF hash (no sha256sum or unreadable cache files) or a manifest error means
  # this snapshot pair cannot support a pass: return 3 so callers record notCovered.
  local dir status
  for dir in "$pre" "$post"; do
    status="$(snapshot_pdf_hash_status "$dir" || true)"
    if [[ "$status" != "complete" ]]; then
      printf 'INCOMPLETE\tpdf_hash_%s\n' "$status" >> "$out"
      return 3
    fi
  done

  for f in counts.txt read-items.tsv page-progress.tsv cached-pdfs.tsv pdf-files.tsv; do
    if ! diff -u "$pre/$f" "$post/$f" >> "$out"; then
      any_diff=1
    fi
  done

  if [[ "$any_diff" -eq 0 ]]; then
    return 0
  fi
  return 1
}

snapshot_count() {
  local dir="$1" key="$2"
  if [[ -f "$dir/counts.txt" ]]; then
    awk -F= -v k="$key" '$1 == k { print $2; exit }' "$dir/counts.txt"
  fi
}

seed_ok() {
  local dir="$1" read page cached files
  [[ -f "$dir/counts.txt" ]] || return 1
  read="$(snapshot_count "$dir" items_read)"
  page="$(snapshot_count "$dir" attachments_page_progress)"
  cached="$(snapshot_count "$dir" attachments_cached)"
  files=0
  if [[ -f "$dir/pdf-files.tsv" ]]; then
    files="$(grep -c . "$dir/pdf-files.tsv" || true)"
  fi
  for v in "$read" "$page" "$cached" "$files"; do
    case "$v" in
      ''|*[!0-9]*) return 1 ;;
    esac
  done
  [[ "$read" -ge 1 && "$page" -ge 1 && "$cached" -ge 1 && "$files" -ge 1 ]]
}

append_retention() {
  local phase="$1" dir="$EVIDENCE_DIR/snapshots/$1"
  [[ -f "$dir/counts.txt" ]] || return 0
  {
    printf 'phase=%s\n' "$phase"
    printf 'items_read=%s\n' "$(snapshot_count "$dir" items_read)"
    printf 'attachments_page_progress=%s\n' "$(snapshot_count "$dir" attachments_page_progress)"
    printf 'attachments_cached=%s\n' "$(snapshot_count "$dir" attachments_cached)"
    printf 'pdf_cache_files=%s\n' "$(grep -c . "$dir/pdf-files.tsv" 2>/dev/null || true)"
    printf '\n'
  } >> "$EVIDENCE_DIR/retention.txt"
}

# ---------------------------------------------------------------------------
# 结果记录与证据
# ---------------------------------------------------------------------------
record_result() {
  local id="$1" result="$2" note="${3:-}"
  case "$result" in
    pass) PASS_COUNT=$((PASS_COUNT + 1)) ;;
    fail) FAIL_COUNT=$((FAIL_COUNT + 1)) ;;
    notCovered) NOT_COVERED_COUNT=$((NOT_COVERED_COUNT + 1)) ;;
    n/a) NA_COUNT=$((NA_COUNT + 1)) ;;
  esac

  if [[ "$RECORD_RESULTS" -eq 1 ]]; then
    printf '%s\t%s\t%s\t%s\n' \
      "$id" "$result" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$note" \
      >> "$EVIDENCE_DIR/results.tsv"
    write_case_note "$id"
  fi

  printf '  -> %-7s %-10s %s\n' "$id" "$result" "$note"
  if [[ "$id" == "DBG-01" ]]; then
    DBG01_RESULT="$result"
  fi
}

case_title() {
  case "$1" in
    PRE-01) echo "主机侧：包名/签名/版本序预检" ;;
    UPG-01) echo "同签名原位升级 install -r 与首次启动后数据快照 diff" ;;
    UPG-02) echo "升级后冷启动、已读/页码/离线 PDF/凭据核对" ;;
    DBG-01) echo "旧 Debug 包 → 候选包：预期签名冲突且旧数据不变" ;;
    DBG-02) echo "卸载旧 Debug 包：数据不可恢复风险确认（破坏性）" ;;
    *) echo "未知 case" ;;
  esac
}

case_requires() {
  case "$1" in
    PRE-01) echo "两个已签名 APK + aapt/apksigner（缺失则 notCovered）" ;;
    UPG-01) echo "adb 设备；baseline.versionCode < candidate；种子数据；离线+自动同步关闭的首次启动" ;;
    UPG-02) echo "UPG-01 已安装候选；交互式执行者" ;;
    DBG-01) echo "--debug-apk + --allow-destructive-uninstall" ;;
    DBG-02) echo "DBG-01 pass + --allow-destructive-uninstall" ;;
    *) echo "" ;;
  esac
}

case_steps() {
  case "$1" in
    PRE-01)
      cat <<'EOF'
1. 读取两个 APK 的 package、versionCode、versionName、debuggable。
2. 检查两者 package 均为 io.github.lionelsy.zoteroreader。
3. 检查 baseline.versionCode < candidate.versionCode（严格递增）。
4. 用 apksigner verify --print-certs 读取 Signer #1 证书 SHA-256，检查两者完全一致。
5. 记录两个 APK 的 SHA-256 与签名方案；主机缺少工具时记 notCovered，不伪造结果。
EOF
      ;;
    UPG-01)
      cat <<'EOF'
1. 确认设备 API >= 26；同包名应用未安装（否则需 --uninstall-first，破坏性）。
2. adb install <baseline.apk>；校验 pm list packages 与 dumpsys versionCode。
3. 启动基线包，播种数据：同步至少 1 篇带 PDF 的文献；标记一条已读，另选一条标记已读后再
   标记未读（保留 lastReadAt 时间戳）；打开 PDF 翻到第 N 页（N>=2）；关闭自动同步；
   确认 files/pdf_cache 中落盘；返回列表。
4. force-stop 后快照 Room DB（zotero_od.db + -wal + -shm）与 files/pdf_cache，并探测
   no_backup/zotero_reader_secure_secrets_v2.bin 与 shared_prefs/zotero_od_secure_secrets.xml。
5. 校验种子：items_read>=1、lastReadPage>0 的附件>=1、localCachePath 非空>=1、
   pdf_cache 文件>=1；不足记 notCovered。
6. adb install -r <candidate.apk>；记录退出码与完整输出。
7. 校验 dumpsys versionCode == candidate；force-stop 后再次快照 post-install，逐文件 diff。
8. 保留 post-install 快照；在飞行模式（离线）且设置中自动同步关闭的条件下首次启动候选包，
   等待进程启动并完成 Room 初始化后 force-stop，取 post-first-launch 快照。
9. 记录 schema_before → schema_after（允许 user_version 合法递增而非硬判失败）；核对
   counts.txt、read-items.tsv（key,isRead,lastReadAt）、page-progress.tsv、cached-pdfs.tsv、
   pdf-files.tsv 无丢失；凭据同时按 v2 容器与 legacy prefs 探测。
10. pdf_hash=unavailable 或权限不足导致哈希覆盖不完整时显式记 notCovered，不得判 pass。
EOF
      ;;
    UPG-02)
      cat <<'EOF'
1. 冷启动候选包；比较启动前后 crash buffer 中本包崩溃计数。
2. 列表/详情核对：原已读条目仍为已读（详情按钮显示「标记未读」）。
3. 详情核对：「继续读 · 第 N 页」仍是升级前的页码；打开 PDF 落到同一页。
4. 手动打开飞行模式，打开离线 PDF，确认可翻页/缩放，不需要重新下载。
5. 设置页确认 Zotero Key 仍为掩码、OneDrive 仍为已登录，无需重新授权。
6. 每项由执行者判定 pass/fail/notCovered；非交互环境一律 notCovered。
EOF
      ;;
    DBG-01)
      cat <<'EOF'
1. 需要 --debug-apk、--allow-destructive-uninstall 和交互确认。
2. 卸载当前同包名应用（会删除数据），安装旧 Debug 包。
3. 写入与 UPG-01 相同的种子数据并快照。
4. adb install -r <candidate.apk>，预期非 0 且包含 INSTALL_FAILED_UPDATE_INCOMPATIBLE。
5. 校验旧 Debug 包仍安装、版本未变、快照逐文件一致。
EOF
      ;;
    DBG-02)
      cat <<'EOF'
1. 仅在 DBG-01 pass 后执行；需要 --allow-destructive-uninstall 和交互确认。
2. adb uninstall io.github.lionelsy.zoteroreader；确认 pm list packages 已无该包。
3. 若有 root，确认 /data/data/io.github.lionelsy.zoteroreader 已消失；否则记 notCovered。
4. 干净安装候选包，确认首启为空态、无旧文库/凭据/PDF。
5. 记录 allowBackup=false：卸载即永久丢失，无导出/恢复路径。
EOF
      ;;
  esac
}

case_expected() {
  case "$1" in
    PRE-01)
      cat <<'EOF'
- 包名一致；baseline.versionCode < candidate.versionCode；签名证书 SHA-256 一致。
- 任一不满足：准备错误，不得继续安装（F1/F2/F3）。
- 缺 aapt/apksigner：notCovered；运行时以 install -r 是否成功作为签名兼容性的最终判据。
EOF
      ;;
    UPG-01)
      cat <<'EOF'
- baseline 安装成功；candidate install -r 退出码 0，无 INSTALL_FAILED_*。
- 安装后 versionCode 为候选值，包仍存在。
- counts.txt / read-items.tsv（含已读与保留 lastReadAt 的未读条目）/ page-progress.tsv /
  cached-pdfs.tsv / pdf-files.tsv 在 post-install 与 post-first-launch 两次快照均无丢失。
- 首次启动后 schema user_version 不得回退；合法递增记录在 schema-evolution.txt，不硬判失败。
- 凭据探测记录 v2_secret_container_present 与 legacy_secret_prefs_present；已有凭据不得消失
  （legacy XML 可在首次启动迁入 v2 容器）。
- pdf_hash=unavailable / 权限不足：显式降级 notCovered，不得判 pass。
- 快照不可读（非 debuggable 且无 root）：notCovered，不写成 pass（F8）。
EOF
      ;;
    UPG-02)
      cat <<'EOF'
- 无崩溃/ANR；已读状态、断点页码、离线 PDF、Zotero Key/OneDrive 登录全部保留。
- 任一项丢失即 fail（F11/F12/F13/F14/F18）。
- 未在设备上实际观察的项目记 notCovered；不得用代码阅读代替。
EOF
      ;;
    DBG-01)
      cat <<'EOF'
- 覆盖安装必须失败：debug 证书 != 候选证书，错误含 INSTALL_FAILED_UPDATE_INCOMPATIBLE。
- 失败安装不得卸载旧包、不得改动旧数据（F15/F16）。
- 若 install -r 竟然成功：说明两包证书相同或候选包是 debug 证书，记 fail。
EOF
      ;;
    DBG-02)
      cat <<'EOF'
- 卸载成功；包消失；干净安装候选包可启动且为空态。
- 本 case 的 pass 只表示“卸载即丢失数据的风险与文档一致”，不表示升级成功。
- 无 root 时数据目录消失无法直接观察，记 notCovered（F17）。
EOF
      ;;
  esac
}

case_failure() {
  case "$1" in
    PRE-01) echo "F1 包名不一致 / F2 版本序不递增 / F3 签名不一致或未签名" ;;
    UPG-01) echo "F4 baseline 安装失败 / F5 candidate install -r 非 0 / F6 版本不符 / F9 DB 状态或 schema 回退 / F10 PDF 缺失或哈希变化 / F18 凭据容器消失（pdf_hash=unavailable 等覆盖不足记 notCovered）" ;;
    UPG-02) echo "F11 崩溃 / F12 已读丢失 / F13 页码丢失 / F14 离线 PDF 打不开 / F18 凭据丢失" ;;
    DBG-01) echo "F15 debug 包意外可被覆盖 / F16 失败安装改动了旧数据" ;;
    DBG-02) echo "F17 卸载后包或数据仍存在" ;;
  esac
}

write_case_note() {
  local id="$1"
  local case_dir="$EVIDENCE_DIR/$id"
  mkdir -p "$case_dir"
  {
    printf '# %s — %s\n\n' "$id" "$(case_title "$id")"
    printf -- '- 所需条件：%s\n' "$(case_requires "$id")"
    printf -- '- 证据目录：%s/\n' "$case_dir"
    printf '\n## 步骤\n\n'
    case_steps "$id"
    printf '\n## 预期\n\n'
    case_expected "$id"
    printf '\n## 失败判据\n\n'
    case_failure "$id"
    printf '\n'
  } > "$case_dir/notes.md"
}

write_report() {
  local report="$EVIDENCE_DIR/report.md" id result ts note
  {
    printf '# 同签名原位升级演练记录\n\n'
    printf '> 本报告是执行证据，不是发布授权。演练签名包不可分发；\n'
    printf '> 没有真机/模拟器时所有设备项为 notCovered，绝不以代码阅读代替设备结果。\n\n'
    printf -- '- run_id: `%s`\n' "$RUN_ID"
    printf -- '- 生成时间 (UTC): `%s`\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    printf -- '- 操作者: `%s`\n' "${OPERATOR:-$(whoami)}"
    printf -- '- 设备: `%s`\n' "${SERIAL:-unknown}"
    printf -- '- adb: `%s`\n' "${ADB_BIN:-not found}"
    printf -- '- baseline: `%s`\n' "${BASELINE_APK:-未指定}"
    printf -- '- candidate: `%s`\n' "${CANDIDATE_APK:-未指定}"
    printf -- '- debug APK: `%s`\n' "${DEBUG_APK:-未指定}"
    printf -- '- 结果: pass=%s, fail=%s, notCovered=%s, n/a=%s\n' \
      "$PASS_COUNT" "$FAIL_COUNT" "$NOT_COVERED_COUNT" "$NA_COUNT"
    printf '\n## 设备信息\n\n```text\n'
    if [[ -f "$EVIDENCE_DIR/device-info.txt" ]]; then
      cat "$EVIDENCE_DIR/device-info.txt"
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
    if [[ -f "$EVIDENCE_DIR/retention.txt" ]]; then
      printf '\n## 用户状态快照\n\n```text\n'
      cat "$EVIDENCE_DIR/retention.txt"
      printf '```\n'
    fi
    if [[ -f "$EVIDENCE_DIR/snapshot-diff.txt" ]]; then
      printf '\n## 快照 diff\n\n```diff\n'
      cat "$EVIDENCE_DIR/snapshot-diff.txt"
      printf '```\n'
    fi
    if [[ -f "$EVIDENCE_DIR/snapshot-diff-first-launch.txt" ]]; then
      printf '\n## 首次启动后快照 diff\n\n```diff\n'
      cat "$EVIDENCE_DIR/snapshot-diff-first-launch.txt"
      printf '```\n'
    fi
    if [[ -f "$EVIDENCE_DIR/schema-evolution.txt" ]]; then
      printf '\n## Schema 演进\n\n```text\n'
      cat "$EVIDENCE_DIR/schema-evolution.txt"
      printf '```\n'
    fi
    if [[ -f "$EVIDENCE_DIR/first-launch-condition.txt" ]]; then
      printf '\n## 首次启动条件\n\n```text\n'
      cat "$EVIDENCE_DIR/first-launch-condition.txt"
      printf '```\n'
    fi
    printf '\n## 未覆盖 / 不得声称\n\n'
    printf -- '- 未执行的安装、install -r、uninstall、快照、UI 核对均为 notCovered。\n'
    printf -- '- 非 debuggable 且无 root 时无法读取 Room DB，数据保留只能人工观察。\n'
    printf -- '- 本报告不证明正式签名、可分发、真实用户升级链或正式 keystore。\n'
    printf -- '- 证据目录可能含文库标题/路径；不要提交到仓库或上传到 Release。\n'
  } > "$report"
  echo "报告：$report"
}

mark_all_not_covered() {
  local reason="$1" id
  mkdir -p "$EVIDENCE_DIR"
  RECORD_RESULTS=1
  {
    printf 'run_id=%s\n' "$RUN_ID"
    printf 'reason=%s\n' "$reason"
    printf 'timestamp_utc=%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    printf 'device_serial=%s\n' "${SERIAL:-}"
  } > "$EVIDENCE_DIR/device-info.txt"
  for id in $(selected_cases); do
    write_case_note "$id"
    if [[ "$id" == DBG-* && ( -z "$DEBUG_APK" || ! -f "$DEBUG_APK" ) ]]; then
      record_result "$id" "notCovered" "${reason}；另需 --debug-apk"
    else
      record_result "$id" "notCovered" "$reason"
    fi
  done
  write_report
}

# ---------------------------------------------------------------------------
# 交互
# ---------------------------------------------------------------------------
ask_value() {
  PROMPT_VALUE=""
  if [[ ! -t 0 ]]; then
    return 1
  fi
  printf '%s: ' "$1"
  read -r PROMPT_VALUE || PROMPT_VALUE=""
  [[ -n "$PROMPT_VALUE" ]]
}

ask_result() {
  local answer
  CHECK_RESULT="notCovered"
  if [[ ! -t 0 ]]; then
    CHECK_RESULT="notCovered"
    return 0
  fi
  printf '  %s\n' "$1"
  while true; do
    printf '  [p]ass [f]ail [s]notCovered [q]uit: '
    if ! read -r answer; then
      answer="s"
    fi
    case "$answer" in
      p|P) CHECK_RESULT="pass"; break ;;
      f|F) CHECK_RESULT="fail"; break ;;
      s|S) CHECK_RESULT="notCovered"; break ;;
      q|Q) echo "执行者退出；已记录的结果保留在 $EVIDENCE_DIR。"; exit 4 ;;
      *) echo "请输入 p/f/s/q。" ;;
    esac
  done
}

merge_result() {
  case "$1" in
    fail) CASE_RESULT="fail" ;;
    notCovered) [[ "$CASE_RESULT" == "fail" ]] || CASE_RESULT="notCovered" ;;
    pass) : ;;
  esac
}

confirm_destructive() {
  local prompt="$1" answer
  if [[ "$ALLOW_DESTRUCTIVE" -ne 1 ]]; then
    echo "拒绝破坏性操作：需要 --allow-destructive-uninstall。" >&2
    return 1
  fi
  if [[ "$ASSUME_YES" -eq 1 ]]; then
    return 0
  fi
  if [[ ! -t 0 ]]; then
    echo "非交互环境：破坏性操作需要 --yes 才能执行。" >&2
    return 1
  fi
  printf '%s\n确认请输入 y: ' "$prompt"
  read -r answer || answer=""
  [[ "$answer" == "y" || "$answer" == "Y" ]]
}

# ---------------------------------------------------------------------------
# 安装 / 启动
# ---------------------------------------------------------------------------
install_apk() {
  local apk="$1" label="$2" replace="$3"
  local out rc
  local -a args
  args=(install)
  if [[ "$replace" -eq 1 ]]; then
    args+=(-r)
  fi
  args+=("$apk")
  set +e
  out="$(adb_cmd "${args[@]}" 2>&1)"
  rc=$?
  set -e
  printf '%s\n' "$out" | tee "$EVIDENCE_DIR/install-$label.txt"
  return $rc
}

classify_install_error() {
  local out="$1"
  case "$out" in
    *INSTALL_FAILED_UPDATE_INCOMPATIBLE*)
      echo "F5/F15 INSTALL_FAILED_UPDATE_INCOMPATIBLE：签名证书或包身份不一致"
      ;;
    *INSTALL_FAILED_VERSION_DOWNGRADE*)
      echo "F5 INSTALL_FAILED_VERSION_DOWNGRADE：候选 versionCode 不大于已安装值"
      ;;
    *INSTALL_FAILED_INSUFFICIENT_STORAGE*)
      echo "F5 INSTALL_FAILED_INSUFFICIENT_STORAGE：设备空间不足"
      ;;
    *INSTALL_FAILED_INVALID_APK*)
      echo "F5 INSTALL_FAILED_INVALID_APK：APK 损坏或不可解析"
      ;;
    *)
      echo "F5 install 失败：$(printf '%s' "$out" | tr '\n' ' ' | cut -c1-200)"
      ;;
  esac
}

launch_app() {
  local out
  adb_shell am force-stop "$PACKAGE" >/dev/null 2>&1 || true
  out="$(adb_shell am start -W -n "$PACKAGE/$MAIN_ACTIVITY" 2>&1)" || true
  printf '%s\n' "$out" | tee "$EVIDENCE_DIR/launch.txt"
  if printf '%s' "$out" | grep -qi 'Error:'; then
    return 1
  fi
  sleep 3
  return 0
}

crash_count() {
  adb_shell logcat -d -b crash -v threadtime 2>/dev/null \
    | grep -c "$PACKAGE" 2>/dev/null || true
}

# Starts the candidate for its very first launch. Unlike launch_app it does not sleep a fixed
# time: wait_for_first_launch_room below waits for the process and the Room database instead.
launch_first_launch_candidate() {
  local out
  adb_shell am force-stop "$PACKAGE" >/dev/null 2>&1 || true
  out="$(adb_shell am start -W -n "$PACKAGE/$MAIN_ACTIVITY" 2>&1)" || true
  printf '%s\n' "$out" | tee "$EVIDENCE_DIR/first-launch.txt"
  if printf '%s' "$out" | grep -qi 'Error:'; then
    return 1
  fi
  return 0
}

# Waits until the package process is running and the Room database is readable, then leaves a
# short settle window for first-launch Room initialization before the caller force-stops.
wait_for_first_launch_room() {
  local mode="$1"
  local timeout="${UPGRADE_FIRST_LAUNCH_TIMEOUT_SECONDS:-30}"
  local settle="${UPGRADE_FIRST_LAUNCH_SETTLE_SECONDS:-3}"
  local waited=0 pid
  if [[ "$mode" == "none" ]]; then
    return 1
  fi
  while [[ "$waited" -lt "$timeout" ]]; do
    pid="$(adb_shell pidof "$PACKAGE" 2>/dev/null | tr -d '\r' || true)"
    if [[ -n "$pid" ]] && app_file_exists "$mode" "databases/$DB_NAME"; then
      FIRST_LAUNCH_PID="$pid"
      if [[ "$settle" -gt 0 ]]; then
        sleep "$settle"
      fi
      return 0
    fi
    sleep 1
    waited=$((waited + 1))
  done
  return 1
}

# ---------------------------------------------------------------------------
# 主机侧预检
# ---------------------------------------------------------------------------
run_preflight_case() {
  local fail=0 nc=0 msg=""

  echo "== PRE-01 主机侧预检 =="
  echo "baseline  : ${BASELINE_APK:-未指定}"
  echo "candidate : ${CANDIDATE_APK:-未指定}"

  if [[ -z "$BASELINE_APK" || -z "$CANDIDATE_APK" ]]; then
    echo "FAIL: 必须同时提供 --baseline 与 --candidate"
    PRE_RESULT="fail"
    PRE_NOTE="缺少 APK 参数"
    [[ "$RECORD_RESULTS" -eq 1 ]] && record_result PRE-01 "$PRE_RESULT" "$PRE_NOTE"
    return 1
  fi
  if [[ ! -f "$BASELINE_APK" || ! -r "$BASELINE_APK" ]]; then
    echo "FAIL: baseline 不存在或不可读：$BASELINE_APK"
    PRE_RESULT="fail"
    PRE_NOTE="baseline 不可读"
    [[ "$RECORD_RESULTS" -eq 1 ]] && record_result PRE-01 "$PRE_RESULT" "$PRE_NOTE"
    return 1
  fi
  if [[ ! -f "$CANDIDATE_APK" || ! -r "$CANDIDATE_APK" ]]; then
    echo "FAIL: candidate 不存在或不可读：$CANDIDATE_APK"
    PRE_RESULT="fail"
    PRE_NOTE="candidate 不可读"
    [[ "$RECORD_RESULTS" -eq 1 ]] && record_result PRE-01 "$PRE_RESULT" "$PRE_NOTE"
    return 1
  fi

  echo "baseline sha256  : $(sha256_file "$BASELINE_APK")"
  echo "candidate sha256 : $(sha256_file "$CANDIDATE_APK")"

  apk_meta "$BASELINE_APK"
  local b_pkg="$APK_PKG" b_vc="$APK_VC" b_vn="$APK_VN" b_signer="$APK_SIGNER" b_sign="$APK_SIGN_OK" b_dbg="$APK_DEBUGGABLE"
  apk_meta "$CANDIDATE_APK"
  local c_pkg="$APK_PKG" c_vc="$APK_VC" c_vn="$APK_VN" c_signer="$APK_SIGNER" c_sign="$APK_SIGN_OK" c_dbg="$APK_DEBUGGABLE"

  BASELINE_VC="$b_vc"
  CANDIDATE_VC="$c_vc"
  CANDIDATE_DEBUGGABLE="$c_dbg"

  printf 'baseline  : package=%s versionCode=%s versionName=%s debuggable=%s signer=%s\n' \
    "${b_pkg:-?}" "${b_vc:-?}" "${b_vn:-?}" "${b_dbg}" "${b_signer:-?}"
  printf 'candidate : package=%s versionCode=%s versionName=%s debuggable=%s signer=%s\n' \
    "${c_pkg:-?}" "${c_vc:-?}" "${c_vn:-?}" "${c_dbg}" "${c_signer:-?}"

  if [[ -z "$b_pkg" || -z "$c_pkg" ]]; then
    echo "NOTCOVERED: 缺少 aapt/apkanalyzer，无法读取 APK 元数据"
    nc=1
  else
    if [[ "$b_pkg" != "$PACKAGE" ]]; then
      echo "FAIL: baseline package=${b_pkg}，期望 ${PACKAGE}（F1）"
      fail=1
    fi
    if [[ "$c_pkg" != "$PACKAGE" ]]; then
      echo "FAIL: candidate package=${c_pkg}，期望 ${PACKAGE}（F1）"
      fail=1
    fi
  fi

  case "$b_vc:$c_vc" in
    *[!0-9:]*|:*|*:)
      echo "NOTCOVERED: versionCode 不可读（baseline=$b_vc candidate=${c_vc}）"
      nc=1
      ;;
    *)
      if [[ "$b_vc" -ge "$c_vc" ]]; then
        echo "FAIL: baseline.versionCode=$b_vc 不小于 candidate.versionCode=${c_vc}（F2）"
        fail=1
      fi
      ;;
  esac

  if [[ -z "$APKSIGNER_BIN" ]]; then
    echo "NOTCOVERED: 缺少 apksigner，签名一致性未验证"
    nc=1
  elif [[ "$b_sign" -eq 0 || "$c_sign" -eq 0 ]]; then
    echo "FAIL: 任一 APK 未签名或 apksigner verify 失败（F3）"
    fail=1
  elif [[ -z "$b_signer" || -z "$c_signer" ]]; then
    echo "FAIL: 无法读取 Signer #1 certificate SHA-256（F3）"
    fail=1
  elif [[ "$b_signer" != "$c_signer" ]]; then
    echo "FAIL: 签名证书 SHA-256 不一致（F3）"
    echo "  baseline : $b_signer"
    echo "  candidate: $c_signer"
    fail=1
  fi

  if [[ "$c_dbg" == "true" ]]; then
    echo "WARN: candidate debuggable=true；与 release 口径不同，只能作为内部演练包。"
  fi

  if [[ "$fail" -eq 1 ]]; then
    PRE_RESULT="fail"
    PRE_NOTE="F1/F2/F3 预检失败"
  elif [[ "$nc" -eq 1 ]]; then
    PRE_RESULT="notCovered"
    PRE_NOTE="主机缺少 aapt/apksigner，元数据/签名未验证"
  else
    PRE_RESULT="pass"
    PRE_NOTE="包名/版本序/签名一致"
  fi

  echo "PRE-01 => $PRE_RESULT"
  if [[ "$RECORD_RESULTS" -eq 1 ]]; then
    {
      printf 'baseline=%s\n' "$BASELINE_APK"
      printf 'baseline_sha256=%s\n' "$(sha256_file "$BASELINE_APK")"
      printf 'baseline_package=%s\n' "$b_pkg"
      printf 'baseline_versionCode=%s\n' "$b_vc"
      printf 'baseline_versionName=%s\n' "$b_vn"
      printf 'baseline_debuggable=%s\n' "$b_dbg"
      printf 'baseline_signer_sha256=%s\n' "$b_signer"
      printf 'candidate=%s\n' "$CANDIDATE_APK"
      printf 'candidate_sha256=%s\n' "$(sha256_file "$CANDIDATE_APK")"
      printf 'candidate_package=%s\n' "$c_pkg"
      printf 'candidate_versionCode=%s\n' "$c_vc"
      printf 'candidate_versionName=%s\n' "$c_vn"
      printf 'candidate_debuggable=%s\n' "$c_dbg"
      printf 'candidate_signer_sha256=%s\n' "$c_signer"
    } > "$EVIDENCE_DIR/apk-info.txt"
    record_result PRE-01 "$PRE_RESULT" "$PRE_NOTE"
  fi

  if [[ "$fail" -eq 1 ]]; then
    return 1
  fi
  if [[ "$nc" -eq 1 ]]; then
    return 2
  fi
  return 0
}

# ---------------------------------------------------------------------------
# UPG-01：同签名原位升级 + 数据快照 diff
# ---------------------------------------------------------------------------
run_upg_01() {
  local api read_count page cached files

  api="$(adb_shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r' || true)"
  case "$api" in
    ''|*[!0-9]*)
      record_result UPG-01 "notCovered" "F20 无法读取设备 API"
      return
      ;;
  esac
  if [[ "$api" -lt 26 ]]; then
    record_result UPG-01 "notCovered" "F20 设备 API $api < minSdk 26"
    return
  fi

  if is_installed; then
    if [[ "$UNINSTALL_FIRST" -eq 1 ]] && confirm_destructive "UPG-01 需要干净安装：卸载 $PACKAGE 会删除本地文库/凭据/PDF/进度。"; then
      adb_cmd uninstall "$PACKAGE" >/dev/null 2>&1 || true
    else
      record_result UPG-01 "notCovered" "pre-existing-package；用 --uninstall-first 或先手动卸载"
      return
    fi
  fi

  echo
  echo "== UPG-01 安装基线包 =="
  if ! install_apk "$BASELINE_APK" baseline 0; then
    record_result UPG-01 "fail" "F4 baseline 安装失败"
    return
  fi
  if ! is_installed; then
    record_result UPG-01 "fail" "F4 安装命令成功但 pm list packages 找不到 $PACKAGE"
    return
  fi
  package_info "$EVIDENCE_DIR/package-info-baseline.txt"
  local installed_vc
  installed_vc="$(installed_version_code)"
  if [[ -n "$BASELINE_VC" && "$installed_vc" != "$BASELINE_VC" ]]; then
    record_result UPG-01 "fail" "F4 安装后 versionCode=${installed_vc}，期望 ${BASELINE_VC}"
    return
  fi

  echo
  echo "== 播种用户状态（基线包）=="
  cat <<'EOF'
请在设备上完成：
  1) 设置 → Zotero 文库：填入只读测试 Key，立即同步至少 1 篇带 PDF 的文献；
  2) 打开该条目，详情页点「标记已读」（item.isRead=1）；
     另选一条标记已读后再点「标记未读」，保留 lastReadAt 时间戳（用于阅读状态快照）；
  3) 打开 PDF，翻到第 N 页（N>=2，0-based 会写成 lastReadPage=N-1），返回列表；
  4) 确认 PDF 已落盘到应用私有 files/pdf_cache/（OneDrive 下载或本地镜像均可）；
  5) 在设置中保持「自动同步」关闭（默认关闭；如已开启请先关闭）；
  6) 不要清除数据、不要重新登录、不要卸载。
EOF
  if [[ ! -t 0 ]]; then
    record_result UPG-01 "notCovered" "non-interactive：无法播种并确认"
    return
  fi
  if ! launch_app; then
    record_result UPG-01 "fail" "F4 基线包启动失败"
    return
  fi
  printf '完成以上播种后按 Enter，脚本将 force-stop 并快照...'
  read -r _ || true

  if snapshot_app_data "pre-upgrade"; then
    append_retention "pre-upgrade"
    if ! seed_ok "$EVIDENCE_DIR/snapshots/pre-upgrade"; then
      read_count="$(snapshot_count "$EVIDENCE_DIR/snapshots/pre-upgrade" items_read)"
      page="$(snapshot_count "$EVIDENCE_DIR/snapshots/pre-upgrade" attachments_page_progress)"
      cached="$(snapshot_count "$EVIDENCE_DIR/snapshots/pre-upgrade" attachments_cached)"
      files="$(grep -c . "$EVIDENCE_DIR/snapshots/pre-upgrade/pdf-files.tsv" 2>/dev/null || true)"
      record_result UPG-01 "notCovered" \
        "F7 种子不足：items_read=$read_count page>0=$page cached=$cached pdf_files=$files"
      return
    fi
  else
    echo "无法读取应用私有数据（非 debuggable 且无 root）。改为人工记录。"
    if ! manual_record_baseline; then
      record_result UPG-01 "notCovered" "F8 数据不可读，人工记录为空"
      return
    fi
    {
      printf 'phase=manual-pre\n'
      cat "$EVIDENCE_DIR/manual/pre.txt"
      printf '\n'
    } >> "$EVIDENCE_DIR/retention.txt"
  fi

  echo
  echo "== UPG-01 原位安装候选包（adb install -r）=="
  local out rc
  set +e
  out="$(adb_cmd install -r "$CANDIDATE_APK" 2>&1)"
  rc=$?
  set -e
  printf '%s\n' "$out" | tee "$EVIDENCE_DIR/install-candidate.txt"
  if [[ "$rc" -ne 0 ]]; then
    record_result UPG-01 "fail" "$(classify_install_error "$out")"
    return
  fi

  adb_shell am force-stop "$PACKAGE" >/dev/null 2>&1 || true
  if ! is_installed; then
    record_result UPG-01 "fail" "F6 install -r 成功但包不存在"
    return
  fi
  package_info "$EVIDENCE_DIR/package-info-candidate.txt"
  installed_vc="$(installed_version_code)"
  if [[ -n "$CANDIDATE_VC" && "$installed_vc" != "$CANDIDATE_VC" ]]; then
    record_result UPG-01 "fail" "F6 升级后 versionCode=${installed_vc}，期望 ${CANDIDATE_VC}"
    return
  fi
  UPG_INSTALLED=1

  # --- Original post-install snapshot (before the candidate has ever been launched). ---
  local coverage_reasons=""
  if snapshot_app_data "post-install"; then
    append_retention "post-install"
    local cred_rc=0
    check_credentials_preserved \
      "$EVIDENCE_DIR/snapshots/pre-upgrade/access.txt" \
      "$EVIDENCE_DIR/snapshots/post-install/access.txt" "install" || cred_rc=$?
    if [[ "$cred_rc" -eq 1 ]]; then
      record_result UPG-01 "fail" "F18 升级后加密凭据容器消失（no_backup/$SECRET_CONTAINER_NAME 或 shared_prefs/$SECRET_PREFS_NAME.xml）"
      return
    elif [[ "$cred_rc" -eq 2 ]]; then
      coverage_reasons="${coverage_reasons}凭据存在性证据不完整；"
    fi
    local cmp_rc=0
    compare_snapshots "$EVIDENCE_DIR/snapshots/pre-upgrade" "$EVIDENCE_DIR/snapshots/post-install" \
      "$EVIDENCE_DIR/snapshot-diff.txt" || cmp_rc=$?
    if [[ "$cmp_rc" -eq 1 ]]; then
      record_result UPG-01 "fail" "F9/F10 快照有差异，见 snapshot-diff.txt"
      return
    elif [[ "$cmp_rc" -eq 3 ]]; then
      coverage_reasons="${coverage_reasons}install 后 PDF 哈希不可用或权限不完整（pdf_hash=unavailable，见 snapshots/post-install/access.txt）；"
    elif [[ "$cmp_rc" -ne 0 ]]; then
      coverage_reasons="${coverage_reasons}install 后快照不完整（MISSING，见 snapshot-diff.txt）；"
    fi
  else
    record_result UPG-01 "notCovered" \
      "F8 install -r 与版本校验通过；候选非 debuggable 且无 root，DB 级 diff 不可用"
    return
  fi

  # --- New post-first-launch snapshot (offline + auto-sync disabled, Room migration allowed). ---
  echo
  echo "== UPG-01 候选包首次启动（离线 + 禁用自动同步）=="
  local data_mode auto_sync_state
  data_mode="$(data_access_mode)"
  auto_sync_state="$(general_prefs_auto_sync_state "$data_mode")"
  if [[ "$auto_sync_state" == "enabled" || "$auto_sync_state" == "unknown" ]]; then
    record_result UPG-01 "notCovered" \
      "首次启动条件未满足：自动同步状态=$auto_sync_state；请确认设置中自动同步已关闭后重跑（未取 post-first-launch 快照）"
    return
  fi
  cat <<'EOF'
首次启动候选包会执行 Room 迁移。请先完成：
  1) 打开飞行模式（或断开 Wi-Fi/移动数据），确认设备处于离线状态；
  2) 确认应用设置中「自动同步」仍处于关闭状态（默认关闭）；
  3) 不要清除数据、不要卸载。
EOF
  if [[ ! -t 0 ]]; then
    record_result UPG-01 "notCovered" "non-interactive：无法确认离线/禁用自动同步后首次启动（未取 post-first-launch 快照）"
    return
  fi
  printf '确认设备离线且自动同步已关闭后按 Enter，脚本将启动候选包并等待 Room 初始化...'
  read -r _ || true
  local airplane_mode
  airplane_mode="$(adb_shell settings get global airplane_mode_on 2>/dev/null | tr -d '\r' || true)"
  local offline_evidence="operator-attested"
  if [[ "$airplane_mode" == "1" ]]; then
    offline_evidence="airplane-mode-on"
  else
    echo "提示：未检测到飞行模式=1；将按执行者确认的离线状态记录（operator-attested）。"
  fi
  {
    printf 'phase=post-first-launch\n'
    printf 'network_offline=%s\n' "$offline_evidence"
    printf 'auto_sync_state=%s\n' "$auto_sync_state"
    printf 'timestamp_utc=%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  } > "$EVIDENCE_DIR/first-launch-condition.txt"

  if ! launch_first_launch_candidate; then
    record_result UPG-01 "fail" "F11 候选包首次启动失败"
    return
  fi
  FIRST_LAUNCH_PID=""
  if ! wait_for_first_launch_room "$data_mode"; then
    record_result UPG-01 "notCovered" \
      "首次启动后未能确认进程与 Room 数据库就绪（timeout）；未取 post-first-launch 快照"
    return
  fi
  {
    printf 'process_seen=yes\n'
    printf 'process_pid=%s\n' "${FIRST_LAUNCH_PID:-unknown}"
    printf 'room_db_readable=yes\n'
  } >> "$EVIDENCE_DIR/first-launch-condition.txt"
  adb_shell am force-stop "$PACKAGE" >/dev/null 2>&1 || true

  if snapshot_app_data "post-first-launch"; then
    append_retention "post-first-launch"
    cred_rc=0
    check_credentials_preserved \
      "$EVIDENCE_DIR/snapshots/pre-upgrade/access.txt" \
      "$EVIDENCE_DIR/snapshots/post-first-launch/access.txt" "first-launch" || cred_rc=$?
    if [[ "$cred_rc" -eq 1 ]]; then
      record_result UPG-01 "fail" "F18 首次启动后加密凭据容器消失（v2 容器与 legacy prefs 均不存在）"
      return
    elif [[ "$cred_rc" -eq 2 ]]; then
      coverage_reasons="${coverage_reasons}首次启动后凭据存在性证据不完整；"
    fi

    local schema_rc=0
    write_schema_evolution \
      "$EVIDENCE_DIR/snapshots/pre-upgrade" \
      "$EVIDENCE_DIR/snapshots/post-install" \
      "$EVIDENCE_DIR/snapshots/post-first-launch" \
      "$EVIDENCE_DIR/schema-evolution.txt" || schema_rc=$?
    local schema_before schema_after
    schema_before="$(snapshot_schema_version "$EVIDENCE_DIR/snapshots/pre-upgrade" || true)"
    schema_after="$(snapshot_schema_version "$EVIDENCE_DIR/snapshots/post-first-launch" || true)"
    if [[ "$schema_rc" -eq 1 ]]; then
      record_result UPG-01 "fail" "F9 首次启动后 schema user_version 回退（${schema_before} -> ${schema_after}）"
      return
    elif [[ "$schema_rc" -eq 2 ]]; then
      coverage_reasons="${coverage_reasons}首次启动后 schema.txt 缺失或非法；"
    fi

    local first_cmp_rc=0
    compare_snapshots "$EVIDENCE_DIR/snapshots/pre-upgrade" \
      "$EVIDENCE_DIR/snapshots/post-first-launch" \
      "$EVIDENCE_DIR/snapshot-diff-first-launch.txt" || first_cmp_rc=$?
    if [[ "$first_cmp_rc" -eq 1 ]]; then
      record_result UPG-01 "fail" "F9/F10 首次启动后快照有差异，见 snapshot-diff-first-launch.txt"
      return
    elif [[ "$first_cmp_rc" -eq 3 ]]; then
      coverage_reasons="${coverage_reasons}首次启动后 PDF 哈希不可用或权限不完整（pdf_hash=unavailable）；"
    elif [[ "$first_cmp_rc" -ne 0 ]]; then
      coverage_reasons="${coverage_reasons}首次启动后快照不完整（MISSING）；"
    fi

    if [[ -n "$coverage_reasons" ]]; then
      record_result UPG-01 "notCovered" \
        "覆盖不完整，降级 notCovered：${coverage_reasons}（install -r 与首次启动快照未发现差异）"
    else
      record_result UPG-01 "pass" \
        "install -r 与首次启动后一致（schema ${schema_before:-?}→${schema_after:-?}）；DB/已读/未读时间戳/页码/pdf_cache 无丢失"
    fi
  else
    record_result UPG-01 "notCovered" \
      "F8 首次启动后快照不可读，无法验证迁移后数据（install -r 快照结果：${coverage_reasons:-通过}）"
  fi
}

manual_record_baseline() {
  local dir="$EVIDENCE_DIR/manual" f="$EVIDENCE_DIR/manual/pre.txt"
  mkdir -p "$dir"
  : > "$f"
  echo "请人工记录升级前状态（留空则本项 notCovered）："
  if ask_value "已读条目标题（至少 1 个）"; then
    printf 'read_title=%s\n' "$PROMPT_VALUE" >> "$f"
  else
    printf 'read_title=\n' >> "$f"
  fi
  if ask_value "PDF 断点页码（1-based）"; then
    printf 'page_1based=%s\n' "$PROMPT_VALUE" >> "$f"
  else
    printf 'page_1based=\n' >> "$f"
  fi
  if ask_value "离线 PDF 文件名"; then
    printf 'pdf_filename=%s\n' "$PROMPT_VALUE" >> "$f"
  else
    printf 'pdf_filename=\n' >> "$f"
  fi
  grep -qE '^(read_title|page_1based|pdf_filename)=.+' "$f"
}

manual_value() {
  local key="$1" f="$EVIDENCE_DIR/manual/pre.txt"
  if [[ -f "$f" ]]; then
    awk -F= -v k="$key" '$1 == k { print substr($0, length(k) + 2); exit }' "$f"
  fi
}

# ---------------------------------------------------------------------------
# UPG-02：升级后人工核对
# ---------------------------------------------------------------------------
run_upg_02() {
  local before after
  if [[ "$UPG_INSTALLED" -ne 1 ]]; then
    record_result UPG-02 "n/a" "需要先完成 UPG-01 的 install -r"
    return
  fi

  before="$(crash_count)"
  before="${before:-0}"
  if ! launch_app; then
    record_result UPG-02 "fail" "F11 候选包启动失败"
    return
  fi
  after="$(crash_count)"
  after="${after:-0}"
  if [[ "$after" -gt "$before" ]]; then
    record_result UPG-02 "fail" "F11 启动后 crash buffer 新增本包崩溃（$before -> ${after}）"
    return
  fi

  CASE_RESULT="pass"

  local m_title m_page m_pdf
  m_title="$(manual_value read_title)"
  m_page="$(manual_value page_1based)"
  m_pdf="$(manual_value pdf_filename)"

  ask_result "已读状态：${m_title:+「${m_title}」}在列表中仍为已读（详情按钮显示「标记未读」）。"
  merge_result "$CHECK_RESULT"

  ask_result "断点页码：${m_page:+升级前为第 ${m_page} 页；}详情显示「继续读 · 第 N 页」，打开 PDF 落到同一页。"
  merge_result "$CHECK_RESULT"

  ask_result "离线 PDF：${m_pdf:+升级前文件「${m_pdf}」；}手动打开飞行模式后仍可直接打开、翻页、缩放，不要求重新下载。"
  merge_result "$CHECK_RESULT"

  ask_result "凭据保留：设置页 Zotero Key 仍为掩码、OneDrive 仍为已登录，无需重新输入 Key 或重新授权。"
  merge_result "$CHECK_RESULT"

  record_result UPG-02 "$CASE_RESULT" "UI/离线/凭据人工核对"
}

# ---------------------------------------------------------------------------
# DBG-01：旧 Debug 包 → 候选包（预期签名冲突）
# ---------------------------------------------------------------------------
run_dbg_01() {
  if [[ -z "$DEBUG_APK" || ! -f "$DEBUG_APK" ]]; then
    record_result DBG-01 "n/a" "未提供 --debug-apk"
    return
  fi
  if ! confirm_destructive "DBG-01 会卸载当前 ${PACKAGE}（含本地数据），然后安装旧 Debug 包。"; then
    record_result DBG-01 "notCovered" "未授权破坏性卸载（--allow-destructive-uninstall）"
    return
  fi

  if is_installed; then
    adb_cmd uninstall "$PACKAGE" >/dev/null 2>&1 || true
  fi

  echo
  echo "== DBG-01 安装旧 Debug 包 =="
  if ! install_apk "$DEBUG_APK" debug 0; then
    record_result DBG-01 "fail" "F4 旧 Debug 包安装失败"
    return
  fi
  if ! is_installed; then
    record_result DBG-01 "fail" "F4 Debug 包安装后未找到 $PACKAGE"
    return
  fi

  if [[ ! -t 0 ]]; then
    record_result DBG-01 "notCovered" "non-interactive：无法播种并确认"
    return
  fi
  launch_app || true
  cat <<'EOF'
请在旧 Debug 包中重复播种：
  1) 同步至少 1 篇带 PDF 的文献；
  2) 标记已读；
  3) 打开 PDF 翻到第 N 页并返回；
  4) 确认 files/pdf_cache 有文件。
EOF
  printf '完成后按 Enter，脚本将 force-stop 并快照...'
  read -r _ || true

  if ! snapshot_app_data "pre-debug"; then
    record_result DBG-01 "notCovered" "F8 Debug 包数据不可读（run-as 失败）"
    return
  fi
  append_retention "pre-debug"
  if ! seed_ok "$EVIDENCE_DIR/snapshots/pre-debug"; then
    record_result DBG-01 "notCovered" "F7 种子不足"
    return
  fi

  echo
  echo "== DBG-01 尝试用候选包覆盖安装（预期失败）=="
  local out rc
  set +e
  out="$(adb_cmd install -r "$CANDIDATE_APK" 2>&1)"
  rc=$?
  set -e
  printf '%s\n' "$out" | tee "$EVIDENCE_DIR/install-candidate-over-debug.txt"

  if [[ "$rc" -eq 0 ]]; then
    record_result DBG-01 "fail" "F15 候选包竟可覆盖 Debug 包：签名相同或候选包是 debug 证书"
    return
  fi
  if ! printf '%s' "$out" | grep -q 'INSTALL_FAILED_UPDATE_INCOMPATIBLE'; then
    record_result DBG-01 "fail" "F15 失败原因不是签名冲突：$(classify_install_error "$out")"
    return
  fi

  if ! is_installed; then
    record_result DBG-01 "fail" "F16 覆盖失败后旧 Debug 包被卸载/丢失"
    return
  fi
  package_info "$EVIDENCE_DIR/package-info-debug-after-failure.txt"

  if ! snapshot_app_data "post-debug"; then
    record_result DBG-01 "notCovered" "F8 失败安装后旧数据不可读"
    return
  fi
  local cmp_rc=0
  compare_snapshots "$EVIDENCE_DIR/snapshots/pre-debug" "$EVIDENCE_DIR/snapshots/post-debug" \
    "$EVIDENCE_DIR/snapshot-diff-debug.txt" || cmp_rc=$?
  if [[ "$cmp_rc" -eq 1 ]]; then
    record_result DBG-01 "fail" "F16 失败安装改动了旧 Debug 数据，见 snapshot-diff-debug.txt"
    return
  elif [[ "$cmp_rc" -ne 0 ]]; then
    record_result DBG-01 "notCovered" "F8/pdf_hash 覆盖不完整，无法证明失败安装未改动旧数据（见 snapshot-diff-debug.txt）"
    return
  fi

  record_result DBG-01 "pass" "F15/F16 已验证：签名冲突，失败安装未改动旧数据"
}

# ---------------------------------------------------------------------------
# DBG-02：卸载旧 Debug 包，确认数据不可恢复风险
# ---------------------------------------------------------------------------
run_dbg_02() {
  if [[ "$DBG01_RESULT" != "pass" ]]; then
    record_result DBG-02 "n/a" "需要 DBG-01 pass"
    return
  fi
  if ! confirm_destructive "DBG-02 将卸载 $PACKAGE 并删除所有本地数据（allowBackup=false，无导出）。"; then
    record_result DBG-02 "notCovered" "未授权破坏性卸载（--allow-destructive-uninstall）"
    return
  fi

  echo
  echo "== DBG-02 卸载旧 Debug 包 =="
  local out rc
  set +e
  out="$(adb_cmd uninstall "$PACKAGE" 2>&1)"
  rc=$?
  set -e
  printf '%s\n' "$out" | tee "$EVIDENCE_DIR/uninstall-debug.txt"
  if [[ "$rc" -ne 0 ]]; then
    record_result DBG-02 "fail" "F17 adb uninstall 失败"
    return
  fi
  if is_installed; then
    record_result DBG-02 "fail" "F17 卸载后 pm list packages 仍能找到 $PACKAGE"
    return
  fi

  local data_gone="notCovered"
  if [[ "$(data_access_mode)" == "root" ]]; then
    if adb_shell "test -d /data/data/$PACKAGE" >/dev/null 2>&1; then
      data_gone="present"
    else
      data_gone="absent"
    fi
    printf 'data_dir_after_uninstall=%s\n' "$data_gone" | tee "$EVIDENCE_DIR/data-dir-after-uninstall.txt"
    if [[ "$data_gone" == "present" ]]; then
      record_result DBG-02 "fail" "F17 卸载后 /data/data/$PACKAGE 仍存在"
      return
    fi
  fi

  echo
  echo "== DBG-02 干净安装候选包 =="
  if ! install_apk "$CANDIDATE_APK" candidate-clean 0; then
    record_result DBG-02 "fail" "F4 干净安装候选包失败"
    return
  fi
  if ! launch_app; then
    record_result DBG-02 "fail" "F11 干净安装后启动失败"
    return
  fi

  CASE_RESULT="pass"
  ask_result "首启为空态：没有旧文库、旧 Key、旧 OneDrive 登录、旧 PDF（卸载即丢失）。"
  merge_result "$CHECK_RESULT"

  if snapshot_app_data "post-clean-install"; then
    local total read cached
    total="$(snapshot_count "$EVIDENCE_DIR/snapshots/post-clean-install" items_total)"
    read="$(snapshot_count "$EVIDENCE_DIR/snapshots/post-clean-install" items_read)"
    cached="$(snapshot_count "$EVIDENCE_DIR/snapshots/post-clean-install" attachments_cached)"
    if [[ "${total:-0}" != "0" || "${read:-0}" != "0" || "${cached:-0}" != "0" ]]; then
      CASE_RESULT="fail"
      echo "F17 干净安装后仍有旧数据：items_total=$total items_read=$read cached=$cached"
    fi
  fi

  record_result DBG-02 "$CASE_RESULT" "风险确认：卸载即永久丢失（allowBackup=false，无导出）"
}

# ---------------------------------------------------------------------------
# 轮次
# ---------------------------------------------------------------------------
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

run_case() {
  local id="$1"
  case "$id" in
    PRE-01) : ;; # 已在进入设备循环前统一执行
    UPG-01) run_upg_01 ;;
    UPG-02) run_upg_02 ;;
    DBG-01) run_dbg_01 ;;
    DBG-02) run_dbg_02 ;;
  esac
}

# ---------------------------------------------------------------------------
# 参数解析
# ---------------------------------------------------------------------------
# Offline tests source this file to exercise the snapshot/compare/version helpers without running
# the CLI; only the executable entry point continues below.
if [[ "${UPGRADE_REHEARSAL_LIB_ONLY:-0}" == "1" ]]; then
  return 0 2>/dev/null || exit 0
fi

while [[ $# -gt 0 ]]; do
  case "$1" in
    --list)
      MODE="list"
      shift
      ;;
    --plan|--dry-run)
      MODE="plan"
      shift
      ;;
    --preflight)
      MODE="preflight"
      shift
      ;;
    --run)
      MODE="run"
      shift
      ;;
    --baseline)
      [[ $# -ge 2 ]] || { echo "--baseline 需要路径" >&2; exit 2; }
      BASELINE_APK="$2"
      shift 2
      ;;
    --candidate)
      [[ $# -ge 2 ]] || { echo "--candidate 需要路径" >&2; exit 2; }
      CANDIDATE_APK="$2"
      shift 2
      ;;
    --debug-apk)
      [[ $# -ge 2 ]] || { echo "--debug-apk 需要路径" >&2; exit 2; }
      DEBUG_APK="$2"
      shift 2
      ;;
    --serial)
      [[ $# -ge 2 ]] || { echo "--serial 需要设备序列号" >&2; exit 2; }
      SERIAL="$2"
      shift 2
      ;;
    --evidence-dir)
      [[ $# -ge 2 ]] || { echo "--evidence-dir 需要路径" >&2; exit 2; }
      EVIDENCE_DIR="$2"
      shift 2
      ;;
    --case)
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
    --uninstall-first)
      UNINSTALL_FIRST=1
      shift
      ;;
    --allow-destructive-uninstall)
      ALLOW_DESTRUCTIVE=1
      shift
      ;;
    --yes)
      ASSUME_YES=1
      shift
      ;;
    --allow-adb-root)
      ALLOW_ADB_ROOT=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      if [[ " ${CASE_IDS[*]} " == *" $1 "* ]]; then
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

if [[ -z "$MODE" ]]; then
  usage
  exit 2
fi

if [[ -n "$CASE_FILTER" ]]; then
  for filter_id in $CASE_FILTER; do
    if [[ " ${CASE_IDS[*]} " != *" $filter_id "* ]]; then
      echo "未知 case：$filter_id" >&2
      exit 2
    fi
  done
fi

if [[ -n "$BASELINE_APK" && "$BASELINE_APK" != /* ]]; then
  BASELINE_APK="$ROOT_DIR/$BASELINE_APK"
fi
if [[ -n "$CANDIDATE_APK" && "$CANDIDATE_APK" != /* ]]; then
  CANDIDATE_APK="$ROOT_DIR/$CANDIDATE_APK"
fi
if [[ -n "$DEBUG_APK" && "$DEBUG_APK" != /* ]]; then
  DEBUG_APK="$ROOT_DIR/$DEBUG_APK"
fi

RUN_ID="$(date -u +%Y%m%dT%H%M%SZ)-upgrade"
if [[ -z "$EVIDENCE_DIR" ]]; then
  EVIDENCE_DIR="$ROOT_DIR/dist/upgrade-evidence/$RUN_ID"
elif [[ "$EVIDENCE_DIR" != /* ]]; then
  EVIDENCE_DIR="$ROOT_DIR/$EVIDENCE_DIR"
fi

AAPT_BIN="$(find_build_tool aapt || true)"
if [[ -z "$AAPT_BIN" ]]; then
  AAPT_BIN="$(find_build_tool aapt2 || true)"
fi
APKSIGNER_BIN="$(find_build_tool apksigner || true)"
APKANALYZER_BIN="$(find_build_tool apkanalyzer || true)"

# ---------------------------------------------------------------------------
# 模式
# ---------------------------------------------------------------------------
if [[ "$MODE" == "list" ]]; then
  printf '%-8s %-46s %s\n' "CASE" "REQUIRES" "TITLE"
  for id in "${CASE_IDS[@]}"; do
    printf '%-8s %-46s %s\n' "$id" "$(case_requires "$id")" "$(case_title "$id")"
  done
  exit 0
fi

if [[ "$MODE" == "plan" ]]; then
  echo "# 同签名原位升级演练计划"
  echo
  echo "- 包名：$PACKAGE"
  echo "- 证据目录（计划）：$EVIDENCE_DIR"
  echo "- baseline：${BASELINE_APK:-未指定}"
  if [[ -n "$BASELINE_APK" && -f "$BASELINE_APK" ]]; then
    echo "  - sha256=$(sha256_file "$BASELINE_APK") size=$(wc -c < "$BASELINE_APK" | tr -d ' ')B"
  else
    echo "  - 缺失/未指定"
  fi
  echo "- candidate：${CANDIDATE_APK:-未指定}"
  if [[ -n "$CANDIDATE_APK" && -f "$CANDIDATE_APK" ]]; then
    echo "  - sha256=$(sha256_file "$CANDIDATE_APK") size=$(wc -c < "$CANDIDATE_APK" | tr -d ' ')B"
  else
    echo "  - 缺失/未指定"
  fi
  echo "- debug APK：${DEBUG_APK:-未指定}"
  echo "- 设备：${SERIAL:-未指定（运行时自动选择唯一设备）}"
  if find_adb; then
    echo "- adb：$ADB_BIN"
  else
    echo "- adb：未找到；--run 会把全部设备项记为 notCovered"
  fi
  echo "- aapt：${AAPT_BIN:-未找到（PRE-01 元数据检查将 notCovered）}"
  echo "- apksigner：${APKSIGNER_BIN:-未找到（PRE-01 签名检查将 notCovered）}"
  echo "- apkanalyzer：${APKANALYZER_BIN:-未找到}"
  echo "- python3：$(command -v python3 2>/dev/null || echo '未找到（DB 解析将 notCovered）')"
  echo
  echo "> 本模式不调用 adb、不安装、不写文件。"
  echo
  for id in $(selected_cases); do
    echo "## $id — $(case_title "$id")"
    echo
    echo "- 所需条件：$(case_requires "$id")"
    echo "- 失败判据：$(case_failure "$id")"
    echo "- 步骤："
    case_steps "$id" | sed 's/^/  /'
    echo "- 预期："
    case_expected "$id" | sed 's/^/  /'
    echo
  done
  exit 0
fi

if [[ "$MODE" == "preflight" ]]; then
  if [[ -z "$BASELINE_APK" || -z "$CANDIDATE_APK" ]]; then
    echo "--preflight 需要 --baseline 与 --candidate。" >&2
    exit 2
  fi
  if [[ ! -f "$BASELINE_APK" ]]; then
    echo "baseline 不存在：$BASELINE_APK" >&2
    exit 2
  fi
  if [[ ! -f "$CANDIDATE_APK" ]]; then
    echo "candidate 不存在：$CANDIDATE_APK" >&2
    exit 2
  fi
  set +e
  run_preflight_case
  rc=$?
  set -e
  case "$rc" in
    0) exit 0 ;;
    2) exit 3 ;;
    *) exit 1 ;;
  esac
fi

# ---------------------------------------------------------------------------
# run
# ---------------------------------------------------------------------------
if ! find_adb; then
  echo "未找到 adb。本机没有设备工具，全部 case 记 notCovered。" >&2
  echo "提示：设置 ANDROID_HOME/ANDROID_SDK_ROOT，或把 platform-tools 加入 PATH。" >&2
  mkdir -p "$EVIDENCE_DIR"
  mark_all_not_covered "adb-not-found"
  exit 3
fi

if ! select_device; then
  echo "没有可用设备；全部 case 记 notCovered。" >&2
  mkdir -p "$EVIDENCE_DIR"
  mark_all_not_covered "no-authorized-device"
  exit 3
fi

if [[ -z "$BASELINE_APK" || -z "$CANDIDATE_APK" ]]; then
  echo "--run 需要 --baseline 与 --candidate（见 docs/releasing.md §6.3）。" >&2
  exit 2
fi
if [[ ! -f "$BASELINE_APK" ]]; then
  echo "baseline 不存在：$BASELINE_APK" >&2
  exit 2
fi
if [[ ! -f "$CANDIDATE_APK" ]]; then
  echo "candidate 不存在：$CANDIDATE_APK" >&2
  exit 2
fi

mkdir -p "$EVIDENCE_DIR"
RECORD_RESULTS=1
device_info "$EVIDENCE_DIR/device-info.txt"

set +e
run_preflight_case
pre_rc=$?
set -e
if [[ "$pre_rc" -eq 1 ]]; then
  echo "PRE-01 失败：包名/版本序/签名不满足，停止安装。" >&2
  write_report
  exit 1
fi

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
