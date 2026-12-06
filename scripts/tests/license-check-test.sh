#!/usr/bin/env bash
# =============================================================================
# license-check-test.sh — tests for scripts/license-check.sh.
#
# The checker is fixture-driven (--report/--notice/--okhttp-notice/--apk), so
# these tests never run Gradle, Docker or touch app/build. They cover the two
# checks the release workflow relies on:
#   - a coordinate present in the report but absent from NOTICE fails;
#   - a NOTICE row absent from the report fails;
#   - a resolved version change fails;
#   - a duplicate NOTICE row fails;
#   - `(c)` constraint lines, with or without a version arrow, and `(*)` repeats
#     do not create false failures;
#   - a differing or missing OkHttp PSL NOTICE inside the APK fails.
#
# Exit codes: 0 all cases passed, 1 at least one case failed, 2 missing tool.
# =============================================================================

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CHECK="${ROOT_DIR}/scripts/license-check.sh"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/license-check-test.XXXXXX")"
trap 'rm -rf "${TMP_DIR}"' EXIT

PASSED=0
FAILED=0

if ! command -v zip >/dev/null 2>&1; then
    echo "ERROR: zip is required to build the fixture APK" >&2
    exit 2
fi
if [ ! -x "${CHECK}" ]; then
    echo "ERROR: ${CHECK} is missing or not executable" >&2
    exit 2
fi

write_notice() {
    local path="$1"
    local mode="$2"

    {
        echo "NOTICE fixture"
        echo
        echo "3.1 顶层节点（3 个）"
        echo "| 坐标 | 版本 | POM 声明 | 备注 |"
        echo "|---|---|---|---|"
        echo "| \`alpha:one\` | 1.0 | Apache-2.0 |  |"
        echo "| \`beta:two\` | 2.0 | Apache-2.0 |  |"
        echo "| \`epsilon:root\` | 5.0 | Apache-2.0 | KMP 根模块，不含 class |"
        echo
        echo "3.2 传递依赖（1 个）"
        echo "| 坐标 | 版本 | POM 声明 | 备注 |"
        echo "|---|---|---|---|"
        if [ "${mode}" != "missing-gamma" ]; then
            echo "| \`gamma:three\` | 3.0 | Apache-2.0 |  |"
        fi
        if [ "${mode}" = "duplicate" ]; then
            echo "| \`gamma:three\` | 3.0 | Apache-2.0 |  |"
        fi
        if [ "${mode}" = "extra" ]; then
            echo "| \`delta:extra\` | 4.0 | Apache-2.0 |  |"
        fi
        echo
        echo "3.3 debug / 测试 / 构建期（不进入 release）"
        echo "| 坐标 | 版本 | POM 声明 | 备注 |"
        echo "| \`debug:only\` | 9.9 | Apache-2.0 |  |"
    } > "${path}"
}

write_report() {
    local path="$1"
    local mode="$2"

    {
        echo "------------------------------------------------------------"
        echo "Project ':app'"
        echo "------------------------------------------------------------"
        echo
        echo "releaseRuntimeClasspath - Runtime classpath of '/release'."
        echo "+--- alpha:one:1.0"
        if [ "${mode}" = "drift" ]; then
            echo "|    +--- beta:two:1.0 -> 2.1"
        else
            echo "|    +--- beta:two:1.0 -> 2.0"
        fi
        echo "|    \\--- gamma:three:3.0"
        echo "+--- epsilon:root -> 5.0"
        echo "\\--- delta:constraint:4.0 (c)"
        echo "\\--- alpha:one:1.0 (*)"
    } > "${path}"
}

write_apk() {
    local apk="$1"
    local content="$2"
    local mode="$3"
    local tag="$4"
    local zip_root="${TMP_DIR}/zip-${tag}"

    rm -rf "${zip_root}"
    mkdir -p "${zip_root}/okhttp3/internal/publicsuffix"
    if [ "${mode}" = "absent" ]; then
        printf 'no OkHttp notice here\n' > "${zip_root}/placeholder.txt"
        ( cd "${zip_root}" && zip -q -X "${apk}" placeholder.txt )
    else
        printf '%s\n' "${content}" > "${zip_root}/okhttp3/internal/publicsuffix/NOTICE"
        ( cd "${zip_root}" && zip -q -X -r "${apk}" okhttp3 )
    fi
}

run_case() {
    local name="$1"
    local expected_status="$2"
    local expected_message="$3"
    shift 3

    local output="${TMP_DIR}/${name}.log"
    local status=0
    set +e
    bash "${CHECK}" --output-dir "${TMP_DIR}/out-${name}" "$@" > "${output}" 2>&1
    status=$?
    set -e

    if [ "${status}" -ne "${expected_status}" ]; then
        FAILED=$((FAILED + 1))
        echo "FAIL ${name}: expected exit ${expected_status}, got ${status}"
        sed 's/^/     /' "${output}"
        return
    fi
    if [ -n "${expected_message}" ] && ! grep -Fq "${expected_message}" "${output}"; then
        FAILED=$((FAILED + 1))
        echo "FAIL ${name}: exit ${status} but output lacks '${expected_message}'"
        sed 's/^/     /' "${output}"
        return
    fi
    PASSED=$((PASSED + 1))
    echo "ok   ${name} (exit ${status})"
}

NOTICE_NORMAL="${TMP_DIR}/NOTICE.normal"
NOTICE_MISSING="${TMP_DIR}/NOTICE.missing"
NOTICE_EXTRA="${TMP_DIR}/NOTICE.extra"
NOTICE_DUPLICATE="${TMP_DIR}/NOTICE.duplicate"
REPORT_NORMAL="${TMP_DIR}/report.normal"
REPORT_DRIFT="${TMP_DIR}/report.drift"
REPORT_WRONG_CONFIG="${TMP_DIR}/report.wrong-config"
REPORT_ARROW_CONSTRAINT="${TMP_DIR}/report.arrow-constraint"
OKHTTP_COPY="${TMP_DIR}/okhttp-publicsuffix-NOTICE.txt"
APK_GOOD="${TMP_DIR}/good.apk"
APK_DIFFERENT="${TMP_DIR}/different.apk"
APK_MISSING_ENTRY="${TMP_DIR}/missing-entry.apk"

APK_NOTICE_CONTENT='Public Suffix List NOTICE fixture'
DIFFERENT_NOTICE_CONTENT='Public Suffix List NOTICE fixture with one changed byte!'

write_notice "${NOTICE_NORMAL}" normal
write_notice "${NOTICE_MISSING}" missing-gamma
write_notice "${NOTICE_EXTRA}" extra
write_notice "${NOTICE_DUPLICATE}" duplicate
write_report "${REPORT_NORMAL}" normal
write_report "${REPORT_DRIFT}" drift
{
    echo "compileClasspath - Runtime classpath of '/release'."
    echo "+--- alpha:one:1.0"
} > "${REPORT_WRONG_CONFIG}"
# A constraint that Gradle prints with the resolved version behind an arrow. It names a
# coordinate NOTICE does not list, because nothing depends on it: it must not be counted.
cp "${REPORT_NORMAL}" "${REPORT_ARROW_CONSTRAINT}"
echo "\\--- zeta:constrained:1.0 -> 1.2 (c)" >> "${REPORT_ARROW_CONSTRAINT}"
printf '%s\n' "${APK_NOTICE_CONTENT}" > "${OKHTTP_COPY}"
write_apk "${APK_GOOD}" "${APK_NOTICE_CONTENT}" present good
write_apk "${APK_DIFFERENT}" "${DIFFERENT_NOTICE_CONTENT}" present different
write_apk "${APK_MISSING_ENTRY}" "" absent missing

run_case "match" 0 "RESULT: PASS" \
    --report "${REPORT_NORMAL}" --apk "${APK_GOOD}" \
    --notice "${NOTICE_NORMAL}" --okhttp-notice "${OKHTTP_COPY}"

run_case "report-coordinate-missing-from-notice" 1 "missing from NOTICE" \
    --report "${REPORT_NORMAL}" --apk "${APK_GOOD}" \
    --notice "${NOTICE_MISSING}" --okhttp-notice "${OKHTTP_COPY}"

run_case "notice-coordinate-not-in-report" 1 "no longer in the dependency report" \
    --report "${REPORT_NORMAL}" --apk "${APK_GOOD}" \
    --notice "${NOTICE_EXTRA}" --okhttp-notice "${OKHTTP_COPY}"

run_case "resolved-version-drift" 1 "missing from NOTICE" \
    --report "${REPORT_DRIFT}" --apk "${APK_GOOD}" \
    --notice "${NOTICE_NORMAL}" --okhttp-notice "${OKHTTP_COPY}"

run_case "constraint-behind-a-version-arrow-is-skipped" 0 "RESULT: PASS" \
    --report "${REPORT_ARROW_CONSTRAINT}" --apk "${APK_GOOD}" \
    --notice "${NOTICE_NORMAL}" --okhttp-notice "${OKHTTP_COPY}"

run_case "duplicate-notice-row" 1 "duplicate coordinate rows" \
    --report "${REPORT_NORMAL}" --apk "${APK_GOOD}" \
    --notice "${NOTICE_DUPLICATE}" --okhttp-notice "${OKHTTP_COPY}"

run_case "apk-okhttp-notice-differs" 1 "differs from the repository copy" \
    --report "${REPORT_NORMAL}" --apk "${APK_DIFFERENT}" \
    --notice "${NOTICE_NORMAL}" --okhttp-notice "${OKHTTP_COPY}"

run_case "apk-okhttp-notice-missing" 1 "does not contain okhttp3/internal/publicsuffix/NOTICE" \
    --report "${REPORT_NORMAL}" --apk "${APK_MISSING_ENTRY}" \
    --notice "${NOTICE_NORMAL}" --okhttp-notice "${OKHTTP_COPY}"

run_case "report-from-wrong-configuration" 2 "does not contain a releaseRuntimeClasspath section" \
    --report "${REPORT_WRONG_CONFIG}" --apk "${APK_GOOD}" \
    --notice "${NOTICE_NORMAL}" --okhttp-notice "${OKHTTP_COPY}"

run_case "unknown-runner" 2 "unknown --runner" \
    --runner nope --apk "${APK_GOOD}" \
    --notice "${NOTICE_NORMAL}" --okhttp-notice "${OKHTTP_COPY}"

echo
if [ "${FAILED}" -ne 0 ]; then
    echo "RESULT: FAIL (${FAILED} failed, ${PASSED} passed)"
    exit 1
fi
echo "RESULT: PASS (${PASSED} cases)"
