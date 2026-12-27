#!/usr/bin/env bash
# =============================================================================
# upgrade-rehearsal-test.sh — offline tests for scripts/upgrade-rehearsal.sh.
#
# No device, adb, emulator or APK is used. The script is sourced in library mode to
# test its snapshot/compare/credential/schema/version helpers directly:
#   - bash -n syntax check and --list;
#   - snapshot_app_data over a fixture SQLite DB (read-items.tsv includes both read items
#     and unread items that kept lastReadAt; credentials probe the v2 no_backup container
#     and the legacy shared_prefs XML; pdf_hash=unavailable and manifest errors are marked);
#   - compare_snapshots identity/diff/missing/pdf-hash-incomplete return codes;
#   - schema user_version evolution (unchanged/increased legal, regressed/illegal);
#   - credential preservation for install and first-launch (legacy -> v2 migration allowed);
#   - auto-sync preference parsing and first-launch wait helper;
#   - PRE-01 host-side version/package/signature checks with mocked APK metadata.
#
# Exit codes: 0 all cases passed, 1 at least one case failed, 2 missing tool.
# =============================================================================

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCRIPT="${ROOT_DIR}/scripts/upgrade-rehearsal.sh"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/upgrade-rehearsal-test.XXXXXX")"
trap 'rm -rf "${TMP_DIR}"' EXIT

PASSED=0
FAILED=0

if ! command -v python3 >/dev/null 2>&1; then
    echo "ERROR: python3 is required" >&2
    exit 2
fi
if [ ! -f "${SCRIPT}" ]; then
    echo "ERROR: ${SCRIPT} is missing" >&2
    exit 2
fi

assert_eq() {
    local name="$1" expected="$2" actual="$3"
    if [ "$expected" != "$actual" ]; then
        FAILED=$((FAILED + 1))
        echo "FAIL ${name}: expected [${expected}], got [${actual}]"
        return 0
    fi
    PASSED=$((PASSED + 1))
    echo "ok   ${name}"
}

assert_text_contains() {
    local name="$1" text="$2" needle="$3"
    case "$text" in
        *"$needle"*)
            PASSED=$((PASSED + 1))
            echo "ok   ${name}"
            ;;
        *)
            FAILED=$((FAILED + 1))
            echo "FAIL ${name}: expected text to contain [${needle}], got [${text}]"
            ;;
    esac
}

assert_file_line() {
    local name="$1" file="$2" line="$3"
    if grep -Fxq -- "$line" "$file"; then
        PASSED=$((PASSED + 1))
        echo "ok   ${name}"
    else
        FAILED=$((FAILED + 1))
        echo "FAIL ${name}: missing line [${line}] in ${file}"
        sed 's/^/     /' "$file"
    fi
}

# --- Syntax and listing -------------------------------------------------------
syntax_rc=0
bash -n "$SCRIPT" || syntax_rc=$?
assert_eq "bash -n upgrade-rehearsal.sh" "0" "$syntax_rc"

list_rc=0
list_output="$(bash "$SCRIPT" --list)" || list_rc=$?
assert_eq "upgrade-rehearsal.sh --list rc" "0" "$list_rc"
assert_text_contains "list shows UPG-01" "$list_output" "UPG-01"
assert_text_contains "list shows UPG-02" "$list_output" "UPG-02"

# --- Load the helper library --------------------------------------------------
UPGRADE_REHEARSAL_LIB_ONLY=1
# shellcheck source=../upgrade-rehearsal.sh
source "$SCRIPT"

# --- Fixture app database -----------------------------------------------------
FX_APP="${TMP_DIR}/fixture-app"
mkdir -p "${FX_APP}/databases"
python3 -I - "${FX_APP}/databases/zotero_od.db" <<'PY'
import sqlite3
import sys

con = sqlite3.connect(sys.argv[1])
con.executescript(
    """
    CREATE TABLE items(
        key TEXT, title TEXT, deleted INTEGER, isTrashed INTEGER,
        isRead INTEGER, lastReadAt INTEGER
    );
    CREATE TABLE notes(isDeleted INTEGER);
    CREATE TABLE annotations(isDeleted INTEGER);
    CREATE TABLE attachments(
        key TEXT, parentItemKey TEXT, filename TEXT, lastReadPage INTEGER,
        totalPages INTEGER, localCachePath TEXT, cachedSizeBytes INTEGER,
        isDeleted INTEGER
    );
    PRAGMA user_version = 4;
    INSERT INTO items VALUES('READ001', 'A read item', 0, 0, 1, 111);
    INSERT INTO items VALUES('UNREAD_TS', 'Marked unread but timestamp kept', 0, 0, 0, 222);
    INSERT INTO notes VALUES(0);
    INSERT INTO annotations VALUES(0);
    INSERT INTO attachments VALUES(
        'KEY1', 'READ001', 'a.pdf', 5, 10, 'pdf_cache/KEY1/a.pdf', 12, 0
    );
    """
)
con.commit()
con.close()
PY

run_snapshot_case() {
    local phase="$1" pdf_state="$2" v2="$3" legacy="$4" general="$5"
    local rc=0
    (
        MOCK_APP_DIR="$FX_APP"
        MOCK_PDF_STATE="$pdf_state"
        MOCK_V2="$v2"
        MOCK_LEGACY="$legacy"
        MOCK_GENERAL="$general"

        data_access_mode() { echo "run-as"; }
        adb_shell() { return 0; }
        app_list_dir() { return 0; }
        app_file_exists() {
            local rel="$2"
            case "$rel" in
                "databases/${DB_NAME}") return 0 ;;
                "no_backup/${SECRET_CONTAINER_NAME}") [[ "$MOCK_V2" == "1" ]] ;;
                "shared_prefs/${SECRET_PREFS_NAME}.xml") [[ "$MOCK_LEGACY" == "1" ]] ;;
                "shared_prefs/${GENERAL_PREFS_NAME}.xml") [[ "$MOCK_GENERAL" == "1" ]] ;;
                *) [[ -f "${MOCK_APP_DIR}/${rel}" ]] ;;
            esac
        }
        app_cat() {
            local rel="$2"
            cat "${MOCK_APP_DIR}/${rel}"
        }
        pdf_manifest() {
            case "$MOCK_PDF_STATE" in
                ok)
                    printf 'abc123\t12\tfiles/pdf_cache/KEY1/a.pdf\n'
                    ;;
                unavailable)
                    printf 'UNAVAILABLE\t0\tfiles/pdf_cache/KEY1/a.pdf\n'
                    ;;
                fail)
                    echo "find: permission denied" >&2
                    return 1
                    ;;
                *)
                    return 1
                    ;;
            esac
        }
        snapshot_app_data "$phase"
    ) || rc=$?
    assert_eq "snapshot ${phase} rc" "0" "$rc"
}

EVIDENCE_DIR="${TMP_DIR}/evidence"
run_snapshot_case "fixture" "ok" "1" "0" "1"
SNAP="${EVIDENCE_DIR}/snapshots/fixture"

read_items_expected="$(printf 'READ001\t1\t111\nUNREAD_TS\t0\t222')"
read_items_actual="$(cat "${SNAP}/read-items.tsv")"
assert_eq "read-items includes read and unread-with-timestamp rows" \
    "$read_items_expected" "$read_items_actual"
assert_file_line "counts keeps items_read" "${SNAP}/counts.txt" "items_read=1"
assert_file_line "counts keeps attachments_page_progress" "${SNAP}/counts.txt" "attachments_page_progress=1"
assert_file_line "schema records user_version" "${SNAP}/schema.txt" "user_version=4"
assert_file_line "v2 credential container probed" "${SNAP}/access.txt" "v2_secret_container_present=yes"
assert_file_line "legacy credential prefs probed" "${SNAP}/access.txt" "legacy_secret_prefs_present=no"
assert_file_line "complete pdf hash recorded" "${SNAP}/access.txt" "pdf_hash=complete"
pdf_files_expected="$(printf 'abc123\t12\tpdf_cache/KEY1/a.pdf')"
assert_eq "pdf manifest strips files prefix" "$pdf_files_expected" "$(cat "${SNAP}/pdf-files.tsv")"

run_snapshot_case "legacy-only" "ok" "0" "1" "0"
SNAP_LEGACY="${EVIDENCE_DIR}/snapshots/legacy-only"
assert_file_line "legacy-only v2 absent" "${SNAP_LEGACY}/access.txt" "v2_secret_container_present=no"
assert_file_line "legacy-only legacy present" "${SNAP_LEGACY}/access.txt" "legacy_secret_prefs_present=yes"

run_snapshot_case "pdf-unavailable" "unavailable" "1" "0" "0"
SNAP_PDF_UNAVAILABLE="${EVIDENCE_DIR}/snapshots/pdf-unavailable"
assert_file_line "unavailable pdf hash marks access" "${SNAP_PDF_UNAVAILABLE}/access.txt" "pdf_hash=unavailable"
assert_file_line "unavailable pdf hash records reason" "${SNAP_PDF_UNAVAILABLE}/access.txt" "pdf_hash_reason=unavailable-hash"

run_snapshot_case "pdf-manifest-fail" "fail" "1" "0" "0"
SNAP_PDF_FAIL="${EVIDENCE_DIR}/snapshots/pdf-manifest-fail"
assert_file_line "manifest failure marks pdf hash unavailable" "${SNAP_PDF_FAIL}/access.txt" "pdf_hash=unavailable"
assert_file_line "manifest failure records reason" "${SNAP_PDF_FAIL}/access.txt" "pdf_hash_reason=manifest-failed"

# --- Snapshot comparison ------------------------------------------------------
make_snapshot_fixture() {
    local dir="$1" schema="$2" pdf_line="${3:-abc123\t12\tpdf_cache/KEY1/a.pdf}" access_line="${4:-pdf_hash=complete}"
    mkdir -p "$dir"
    printf 'user_version=%s\n' "$schema" > "${dir}/schema.txt"
    printf 'items_total=2\nitems_read=1\nattachments_page_progress=1\n' > "${dir}/counts.txt"
    printf 'READ001\t1\t111\nUNREAD_TS\t0\t222\n' > "${dir}/read-items.tsv"
    printf 'KEY1\tREAD001\ta.pdf\t5\t10\tpdf_cache/KEY1/a.pdf\n' > "${dir}/page-progress.tsv"
    printf 'KEY1\tpdf_cache/KEY1/a.pdf\t12\n' > "${dir}/cached-pdfs.tsv"
    printf '%b\n' "$pdf_line" > "${dir}/pdf-files.tsv"
    printf 'phase=fixture\n%s\n' "$access_line" > "${dir}/access.txt"
}

compare_status() {
    local rc=0
    compare_snapshots "$@" || rc=$?
    printf '%s' "$rc"
}

CMP_PRE="${TMP_DIR}/cmp-pre"
CMP_POST="${TMP_DIR}/cmp-post"
make_snapshot_fixture "$CMP_PRE" 4
make_snapshot_fixture "$CMP_POST" 4
cmp_out="${TMP_DIR}/cmp.out"
rc="$(compare_status "$CMP_PRE" "$CMP_POST" "$cmp_out")"
assert_eq "compare identical snapshots" "0" "$rc"
assert_eq "identical compare diff is empty" "" "$(cat "$cmp_out")"

# The unread item that kept its timestamp must be compared: losing it is a diff.
grep -Fv 'UNREAD_TS' "${CMP_PRE}/read-items.tsv" > "${CMP_POST}/read-items.tsv"
rc="$(compare_status "$CMP_PRE" "$CMP_POST" "$cmp_out")"
assert_eq "compare detects lost unread-with-timestamp row" "1" "$rc"
assert_text_contains "compare diff names read-items.tsv" "$(cat "$cmp_out")" "read-items.tsv"
make_snapshot_fixture "$CMP_POST" 4

rm -f "${CMP_POST}/schema.txt"
rc="$(compare_status "$CMP_PRE" "$CMP_POST" "$cmp_out")"
assert_eq "compare missing schema.txt is incomplete" "2" "$rc"
assert_text_contains "compare reports missing schema" "$(cat "$cmp_out")" "MISSING	schema.txt"
make_snapshot_fixture "$CMP_POST" 4

printf 'phase=fixture\npdf_hash=unavailable\n' > "${CMP_POST}/access.txt"
rc="$(compare_status "$CMP_PRE" "$CMP_POST" "$cmp_out")"
assert_eq "compare refuses unavailable pdf hash" "3" "$rc"
assert_text_contains "compare reports pdf hash incomplete" "$(cat "$cmp_out")" "INCOMPLETE	pdf_hash_unavailable"
make_snapshot_fixture "$CMP_POST" 4

printf 'UNAVAILABLE\t0\tpdf_cache/KEY1/a.pdf\n' > "${CMP_POST}/pdf-files.tsv"
rc="$(compare_status "$CMP_PRE" "$CMP_POST" "$cmp_out")"
assert_eq "compare refuses UNAVAILABLE pdf-files row" "3" "$rc"
assert_text_contains "compare reports pdf file hash unavailable" "$(cat "$cmp_out")" "INCOMPLETE	pdf_hash_unavailable"
make_snapshot_fixture "$CMP_POST" 4

printf 'phase=fixture\n' > "${CMP_POST}/access.txt"
rc="$(compare_status "$CMP_PRE" "$CMP_POST" "$cmp_out")"
assert_eq "compare refuses snapshot without pdf_hash status" "3" "$rc"
assert_text_contains "compare reports unknown pdf hash" "$(cat "$cmp_out")" "INCOMPLETE	pdf_hash_unknown"
make_snapshot_fixture "$CMP_POST" 4

# Legal schema increase does not fail compare (schema.txt is not in the diff list).
make_snapshot_fixture "$CMP_POST" 5
rc="$(compare_status "$CMP_PRE" "$CMP_POST" "$cmp_out")"
assert_eq "compare ignores legal schema increase" "0" "$rc"

# --- Schema evolution ---------------------------------------------------------
SCHEMA_PRE="${TMP_DIR}/schema-pre"
SCHEMA_INSTALL="${TMP_DIR}/schema-install"
SCHEMA_FIRST="${TMP_DIR}/schema-first"
make_snapshot_fixture "$SCHEMA_PRE" 4
make_snapshot_fixture "$SCHEMA_INSTALL" 4
make_snapshot_fixture "$SCHEMA_FIRST" 5
schema_out="${TMP_DIR}/schema-evolution.txt"
rc=0
write_schema_evolution "$SCHEMA_PRE" "$SCHEMA_INSTALL" "$SCHEMA_FIRST" "$schema_out" || rc=$?
assert_eq "schema legal increase rc" "0" "$rc"
assert_file_line "schema before recorded" "$schema_out" "schema_before=4"
assert_file_line "schema post-install recorded" "$schema_out" "schema_post_install=4"
assert_file_line "schema after recorded" "$schema_out" "schema_after=5"
assert_file_line "schema delta recorded" "$schema_out" "schema_delta=1"
assert_file_line "schema evolution increased" "$schema_out" "schema_evolution=increased"

make_snapshot_fixture "$SCHEMA_FIRST" 4
rc=0
write_schema_evolution "$SCHEMA_PRE" "$SCHEMA_INSTALL" "$SCHEMA_FIRST" "$schema_out" || rc=$?
assert_eq "schema unchanged rc" "0" "$rc"
assert_file_line "schema unchanged recorded" "$schema_out" "schema_evolution=unchanged"
assert_file_line "schema zero delta" "$schema_out" "schema_delta=0"

make_snapshot_fixture "$SCHEMA_PRE" 5
make_snapshot_fixture "$SCHEMA_FIRST" 4
rc=0
write_schema_evolution "$SCHEMA_PRE" "$SCHEMA_INSTALL" "$SCHEMA_FIRST" "$schema_out" || rc=$?
assert_eq "schema regression rc" "1" "$rc"
assert_file_line "schema regression recorded" "$schema_out" "schema_evolution=decreased"
assert_file_line "schema negative delta" "$schema_out" "schema_delta=-1"
make_snapshot_fixture "$SCHEMA_PRE" 4

rm -f "${SCHEMA_FIRST}/schema.txt"
rc=0
write_schema_evolution "$SCHEMA_PRE" "$SCHEMA_INSTALL" "$SCHEMA_FIRST" "$schema_out" || rc=$?
assert_eq "schema missing rc" "2" "$rc"
assert_file_line "schema missing recorded unreadable" "$schema_out" "schema_evolution=unreadable"
make_snapshot_fixture "$SCHEMA_FIRST" 5

# --- Credential preservation --------------------------------------------------
write_access() {
    local path="$1" v2="$2" legacy="$3"
    printf 'phase=fixture\nv2_secret_container_present=%s\nlegacy_secret_prefs_present=%s\npdf_hash=complete\n' \
        "$v2" "$legacy" > "$path"
}

CRED_PRE="${TMP_DIR}/cred-pre.txt"
CRED_POST="${TMP_DIR}/cred-post.txt"

write_access "$CRED_PRE" yes no
write_access "$CRED_POST" yes no
rc=0; check_credentials_preserved "$CRED_PRE" "$CRED_POST" install || rc=$?
assert_eq "credentials v2 preserved on install" "0" "$rc"

write_access "$CRED_POST" no no
rc=0; check_credentials_preserved "$CRED_PRE" "$CRED_POST" install || rc=$?
assert_eq "credentials v2 lost on install fails" "1" "$rc"

write_access "$CRED_PRE" no yes
write_access "$CRED_POST" no no
rc=0; check_credentials_preserved "$CRED_PRE" "$CRED_POST" install || rc=$?
assert_eq "credentials legacy lost on install fails" "1" "$rc"

write_access "$CRED_POST" no yes
rc=0; check_credentials_preserved "$CRED_PRE" "$CRED_POST" install || rc=$?
assert_eq "credentials legacy preserved on install" "0" "$rc"

write_access "$CRED_PRE" yes no
write_access "$CRED_POST" no no
rc=0; check_credentials_preserved "$CRED_PRE" "$CRED_POST" first-launch || rc=$?
assert_eq "credentials v2 lost on first launch fails" "1" "$rc"

write_access "$CRED_PRE" no yes
write_access "$CRED_POST" no no
rc=0; check_credentials_preserved "$CRED_PRE" "$CRED_POST" first-launch || rc=$?
assert_eq "credentials legacy lost without migration fails" "1" "$rc"

write_access "$CRED_POST" yes no
rc=0; check_credentials_preserved "$CRED_PRE" "$CRED_POST" first-launch || rc=$?
assert_eq "credentials legacy migrated to v2 passes" "0" "$rc"

write_access "$CRED_POST" no yes
rc=0; check_credentials_preserved "$CRED_PRE" "$CRED_POST" first-launch || rc=$?
assert_eq "credentials legacy kept on first launch passes" "0" "$rc"

printf 'phase=fixture\n' > "$CRED_POST"
rc=0; check_credentials_preserved "$CRED_PRE" "$CRED_POST" install || rc=$?
assert_eq "credentials missing fields are incomplete" "2" "$rc"

# --- Auto-sync preference parsing ---------------------------------------------
auto_sync_state() {
    local mode="$1" file_state="$2" xml="$3"
    (
        MOCK_PREFS_FILE="$file_state"
        MOCK_PREFS_XML="$xml"
        app_file_exists() { [[ "$MOCK_PREFS_FILE" == "exists" ]]; }
        app_cat() { printf '%s\n' "$MOCK_PREFS_XML"; }
        general_prefs_auto_sync_state "$mode"
    )
}

assert_eq "auto sync absent -> disabled-absent" "disabled-absent" \
    "$(auto_sync_state run-as absent "")"
assert_eq "auto sync enabled -> enabled" "enabled" \
    "$(auto_sync_state run-as exists '<boolean name="auto_sync_enabled" value="true" />')"
assert_eq "auto sync disabled -> disabled" "disabled" \
    "$(auto_sync_state run-as exists '<boolean name="auto_sync_enabled" value="false" />')"
assert_eq "auto sync key absent defaults to disabled" "disabled" \
    "$(auto_sync_state run-as exists '<map><string name="other">x</string></map>')"
assert_eq "auto sync unreadable xml -> unknown" "unknown" \
    "$(auto_sync_state run-as exists "")"
assert_eq "auto sync no data access -> unknown" "unknown" \
    "$(auto_sync_state none exists '<boolean name="auto_sync_enabled" value="false" />')"

# --- First-launch launch/wait helpers -----------------------------------------
FIRST_LAUNCH_EVIDENCE="${TMP_DIR}/first-launch-evidence"
mkdir -p "$FIRST_LAUNCH_EVIDENCE"
EVIDENCE_DIR="$FIRST_LAUNCH_EVIDENCE"
first_launch_output="$(
    adb_shell() { printf 'Error: Activity not started\n'; }
    rc=0
    launch_first_launch_candidate >/dev/null 2>&1 || rc=$?
    printf '%s' "$rc"
)"
assert_eq "first launch start error returns 1" "1" "$first_launch_output"

wait_output="$(
    adb_shell() {
        if [[ "$1" == "pidof" ]]; then
            printf '4321\n'
        fi
    }
    app_file_exists() { return 0; }
    sleep() { :; }
    UPGRADE_FIRST_LAUNCH_TIMEOUT_SECONDS=1
    UPGRADE_FIRST_LAUNCH_SETTLE_SECONDS=0
    FIRST_LAUNCH_PID=""
    rc=0
    wait_for_first_launch_room run-as || rc=$?
    printf '%s|%s' "$rc" "$FIRST_LAUNCH_PID"
)"
assert_eq "first launch wait sees process and db" "0|4321" "$wait_output"

wait_timeout="$(
    adb_shell() { return 0; }
    app_file_exists() { return 0; }
    sleep() { :; }
    UPGRADE_FIRST_LAUNCH_TIMEOUT_SECONDS=1
    UPGRADE_FIRST_LAUNCH_SETTLE_SECONDS=0
    rc=0
    wait_for_first_launch_room run-as || rc=$?
    printf '%s' "$rc"
)"
assert_eq "first launch wait times out without pid" "1" "$wait_timeout"

wait_no_access="$(
    adb_shell() { return 0; }
    sleep() { :; }
    UPGRADE_FIRST_LAUNCH_TIMEOUT_SECONDS=30
    rc=0
    wait_for_first_launch_room none || rc=$?
    printf '%s' "$rc"
)"
assert_eq "first launch wait without data access fails" "1" "$wait_no_access"

# --- PRE-01 version/package/signature preflight -------------------------------
preflight_scenario() {
    local name="$1" expect_rc="$2" expect_result="$3" base_vc="$4" cand_vc="$5"
    local base_pkg="${6:-$PACKAGE}" cand_pkg="${7:-$PACKAGE}"
    local base_signer="${8:-AA}" cand_signer="${9:-AA}" signer_available="${10:-1}"
    local meta_available="${11:-1}" sign_ok="${12:-1}"
    local base="${TMP_DIR}/preflight-${name}-base.apk"
    local cand="${TMP_DIR}/preflight-${name}-cand.apk"
    printf 'base-apk' > "$base"
    printf 'cand-apk' > "$cand"
    local output
    set +e
    output="$(
        BASELINE_APK="$base"
        CANDIDATE_APK="$cand"
        RECORD_RESULTS=0
        if [[ "$signer_available" == "1" ]]; then APKSIGNER_BIN="apksigner"; else APKSIGNER_BIN=""; fi
        apk_meta() {
            local target="$1"
            if [[ "$meta_available" != "1" ]]; then
                APK_PKG=""
                APK_VC=""
                APK_VN=""
                APK_SIGNER=""
                APK_SIGN_OK=0
                APK_DEBUGGABLE="false"
                return 0
            fi
            if [[ "$target" == "$base" ]]; then
                APK_PKG="$base_pkg"
                APK_VC="$base_vc"
                APK_VN="1.0.0"
                APK_SIGNER="$base_signer"
                APK_SIGN_OK="$sign_ok"
                APK_DEBUGGABLE="false"
            else
                APK_PKG="$cand_pkg"
                APK_VC="$cand_vc"
                APK_VN="1.1.0"
                APK_SIGNER="$cand_signer"
                APK_SIGN_OK="$sign_ok"
                APK_DEBUGGABLE="false"
            fi
        }
        rc=0
        run_preflight_case >/dev/null 2>&1 || rc=$?
        printf '%s|%s|%s\n' "$rc" "$PRE_RESULT" "$PRE_NOTE"
    )"
    set -e
    local got_rc="${output%%|*}"
    local rest="${output#*|}"
    local got_result="${rest%%|*}"
    assert_eq "preflight ${name} rc" "$expect_rc" "$got_rc"
    assert_eq "preflight ${name} result" "$expect_result" "$got_result"
}

preflight_scenario "valid" 0 "pass" 9 10
preflight_scenario "same-version" 1 "fail" 9 9
preflight_scenario "downgrade" 1 "fail" 10 9
preflight_scenario "package-mismatch" 1 "fail" 9 10 "$PACKAGE" "com.example.other"
preflight_scenario "signer-mismatch" 1 "fail" 9 10 "$PACKAGE" "$PACKAGE" "AA" "BB"
preflight_scenario "unsigned" 1 "fail" 9 10 "$PACKAGE" "$PACKAGE" "AA" "AA" 1 1 0
preflight_scenario "apksigner-missing" 2 "notCovered" 9 10 "$PACKAGE" "$PACKAGE" "AA" "AA" 0 1 1
preflight_scenario "metadata-missing" 2 "notCovered" 9 10 "$PACKAGE" "$PACKAGE" "AA" "AA" 0 0 1

msg="$(classify_install_error "INSTALL_FAILED_UPDATE_INCOMPATIBLE")"
assert_text_contains "classify signature conflict" "$msg" "INSTALL_FAILED_UPDATE_INCOMPATIBLE"
msg="$(classify_install_error "INSTALL_FAILED_VERSION_DOWNGRADE")"
assert_text_contains "classify version downgrade" "$msg" "INSTALL_FAILED_VERSION_DOWNGRADE"

echo
if [ "${FAILED}" -ne 0 ]; then
    echo "RESULT: FAIL (${FAILED} failed, ${PASSED} passed)"
    exit 1
fi
echo "RESULT: PASS (${PASSED} cases)"
