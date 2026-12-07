#!/usr/bin/env bash
# =============================================================================
# license-check.sh — NOTICE dependency and embedded-license checks for the release workflow.
#
# 1) Generate the Gradle `releaseRuntimeClasspath` dependency report and compare
#    its deduplicated coordinate set with the rows of NOTICE §3.1 and §3.2.
#    Version arrows (`1.0 -> 1.2`) resolve to the right-hand side; `(c)` lines are
#    constraints, not dependencies, and are ignored, in both shapes Gradle prints
#    them (`group:artifact:1.0 (c)` and `group:artifact:1.0 -> 1.2 (c)`); `(*)`
#    repeats are collapsed by de-duplication. This is the same counting rule
#    NOTICE §1 documents.
# 2) Compare the Public Suffix List NOTICE that OkHttp embeds in the built release
#    APK (`okhttp3/internal/publicsuffix/NOTICE`) byte-for-byte with
#    `third_party/licenses/okhttp-publicsuffix-NOTICE.txt`.
#
# The report is generated either through the repository's Docker entry point
# (default: `bash docker-build.sh :app:dependencies ...`, the documented local
# build path) or with the checked-in Wrapper (`--runner gradle`, used by
# release.yml, which already provisions JDK 17 and the Android SDK). The script
# never calls a `gradle` binary installed on the host.
#
# Exit codes:
#   0  both checks passed
#   1  a check failed (coordinate set mismatch, duplicate NOTICE row, or a
#      differing/missing embedded OkHttp PSL NOTICE)
#   2  usage or environment error (missing APK, tool, or unreadable input)
#
# Evidence is written under dist/license-check/ (git-ignored), including the raw
# dependency report, the extracted coordinate lists, and the APK's PSL NOTICE.
#
# Examples:
#   scripts/license-check.sh                      # local: Docker report + APK
#   scripts/license-check.sh --runner gradle      # CI (release.yml)
#   scripts/license-check.sh --report /tmp/report.txt --apk dist/candidate.apk
# =============================================================================

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
NOTICE_FILE="$ROOT_DIR/NOTICE"
OKHTTP_NOTICE_SOURCE="$ROOT_DIR/third_party/licenses/okhttp-publicsuffix-NOTICE.txt"
OKHTTP_ENTRY="okhttp3/internal/publicsuffix/NOTICE"
APK=""
REPORT=""
RUNNER="docker"
OUTPUT_DIR="$ROOT_DIR/dist/license-check"

usage() {
    cat <<'EOF'
Usage: scripts/license-check.sh [options]

  --runner docker|gradle  How to generate the dependency report (default: docker).
                          docker = bash docker-build.sh ... (local builds)
                          gradle = ./gradlew ... (CI; JDK/SDK already installed)
  --report PATH           Use an existing Gradle dependency report and do not
                          generate one (takes precedence over --runner).
  --apk PATH              Release APK to inspect. Default: exactly one file under
                          app/build/outputs/apk/release/*.apk.
  --notice PATH           NOTICE file (default: <repo>/NOTICE).
  --okhttp-notice PATH    Repository copy to compare (default:
                          <repo>/third_party/licenses/okhttp-publicsuffix-NOTICE.txt).
  --output-dir DIR        Evidence directory (default:
                          <repo>/dist/license-check).
  -h, --help              Show this help.

Exit codes: 0 pass, 1 check failed, 2 usage/environment error.
EOF
}

die() {
    echo "ERROR: $*" >&2
    exit 2
}

sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    else
        shasum -a 256 "$1" | awk '{print $1}'
    fi
}

# Print one `group:artifact:resolvedVersion` per line, sorted and de-duplicated.
# Input is the plain-text output of `:app:dependencies --configuration
# releaseRuntimeClasspath`; tree prefixes such as `+---`, `\---` and `|    ` are
# stripped. Lines that end in `(c)` are constraints and are skipped, whether or not
# Gradle printed a version arrow in front of it.
extract_report_coordinates() {
    local report="$1"
    local destination="$2"

    awk '
        /^[| ]*[+\\]--- / {
            line = $0
            sub(/^[| ]*[+\\]--- +/, "", line)
            n = split(line, field, " ")
            # A constraint says what a version has to be, not what was resolved, so it is
            # not a dependency of the report. It comes as `group:artifact:1.0 (c)` or as
            # `group:artifact:1.0 -> 1.2 (c)`; both end in `(c)`.
            if (n >= 2 && field[n] == "(c)") next
            coordinate = field[1]
            if (n >= 2 && field[2] == "->") {
                parts = split(coordinate, p, ":")
                # Unresolved KMP roots appear as `group:artifact -> version`
                # (no version on the left), others as `group:artifact:old ->
                # version`; both resolve to `group:artifact:new`.
                if (parts < 2) next
                coordinate = p[1] ":" p[2] ":" field[3]
            }
            if (coordinate !~ /^[^: ]+:[^: ]+:[^: ]+$/) next
            print coordinate
        }
    ' "${report}" | LC_ALL=C sort -u > "${destination}"

    [ -s "${destination}" ]
}

# Print one `group:artifact:version` per line from NOTICE §3.1 and §3.2, sorted
# but not de-duplicated so duplicate rows stay visible. Rows in §3.3 (debug,
# test and build-only coordinates) are outside the release runtime and are not
# collected.
extract_notice_coordinates() {
    local notice="$1"
    local destination="$2"

    awk '
        /^3\.1 / { in_release_sections = 1; next }
        /^3\.3 / { in_release_sections = 0 }
        in_release_sections && /^\| `/ {
            line = $0
            sub(/^\| `/, "", line)
            split(line, cells, "`")
            coordinate = cells[1]
            if (coordinate !~ /^[^: ]+:[^: ]+$/) next
            rest = cells[2]
            sub(/^[ ]*\|[ ]*/, "", rest)
            split(rest, version_field, "|")
            version = version_field[1]
            gsub(/^ +| +$/, "", version)
            if (version !~ /^[^ ]+$/) next
            print coordinate ":" version
        }
    ' "${notice}" | LC_ALL=C sort > "${destination}"

    [ -s "${destination}" ]
}

main() {
    local failures=0
    local report_raw report_coords notice_rows notice_coords
    local missing stale report_count notice_count duplicate_rows

    echo "== License check: NOTICE dependency list + embedded OkHttp PSL NOTICE =="
    echo "Repository: ${ROOT_DIR}"
    if [ -n "${REPORT}" ]; then
        echo "Report source: pre-generated ${REPORT}"
    else
        echo "Report source: ${RUNNER}"
    fi
    echo "Evidence directory: ${OUTPUT_DIR}"
    echo

    [ -f "${NOTICE_FILE}" ] || die "NOTICE file not found: ${NOTICE_FILE}"
    [ -f "${OKHTTP_NOTICE_SOURCE}" ] || die "repository OkHttp PSL NOTICE not found: ${OKHTTP_NOTICE_SOURCE}"
    grep -Eq '^3\.1 ' "${NOTICE_FILE}" || die "${NOTICE_FILE} has no §3.1 section header"
    grep -Eq '^3\.2 ' "${NOTICE_FILE}" || die "${NOTICE_FILE} has no §3.2 section header"
    grep -Eq '^3\.3 ' "${NOTICE_FILE}" || die "${NOTICE_FILE} has no §3.3 section header to bound §3.2"
    if ! command -v sha256sum >/dev/null 2>&1 && ! command -v shasum >/dev/null 2>&1; then
        die "neither sha256sum nor shasum is available"
    fi

    # --- 1) NOTICE §3.1/§3.2 versus the resolved release runtime graph ---------
    report_coords="${OUTPUT_DIR}/report.coordinates.txt"
    if [ -n "${REPORT}" ]; then
        [ -f "${REPORT}" ] || die "dependency report not found: ${REPORT}"
        report_raw="${REPORT}"
    else
        report_raw="${OUTPUT_DIR}/releaseRuntimeClasspath.raw.txt"
        case "${RUNNER}" in
            docker)
                command -v docker >/dev/null 2>&1 || die "docker is not available; use --report or --runner gradle"
                echo "==> Generating releaseRuntimeClasspath report via bash docker-build.sh (Docker)"
                if ! ( cd "${ROOT_DIR}" && bash "${ROOT_DIR}/docker-build.sh" :app:dependencies --configuration releaseRuntimeClasspath ) >"${report_raw}" 2>&1; then
                    echo "--- last 40 lines of ${report_raw} ---" >&2
                    tail -n 40 "${report_raw}" >&2 || true
                    die "Gradle dependency report generation failed (runner=docker)"
                fi
                ;;
            gradle)
                [ -f "${ROOT_DIR}/gradlew" ] || die "Gradle Wrapper not found: ${ROOT_DIR}/gradlew"
                echo "==> Generating releaseRuntimeClasspath report via ./gradlew"
                if ! ( cd "${ROOT_DIR}" && bash "${ROOT_DIR}/gradlew" :app:dependencies --configuration releaseRuntimeClasspath --no-daemon --stacktrace ) >"${report_raw}" 2>&1; then
                    echo "--- last 40 lines of ${report_raw} ---" >&2
                    tail -n 40 "${report_raw}" >&2 || true
                    die "Gradle dependency report generation failed (runner=gradle)"
                fi
                ;;
            *)
                die "unknown --runner: ${RUNNER} (expected docker or gradle)"
                ;;
        esac
    fi

    grep -q '^releaseRuntimeClasspath - ' "${report_raw}" \
        || die "${report_raw} does not contain a releaseRuntimeClasspath section"
    extract_report_coordinates "${report_raw}" "${report_coords}" \
        || die "no dependency coordinates parsed from ${report_raw}"

    notice_rows="${OUTPUT_DIR}/notice.coordinates.txt"
    notice_coords="${OUTPUT_DIR}/notice.coordinates.unique.txt"
    extract_notice_coordinates "${NOTICE_FILE}" "${notice_rows}" \
        || die "no coordinates parsed from NOTICE §3.1/§3.2"

    duplicate_rows="$(LC_ALL=C uniq -d "${notice_rows}" || true)"
    if [ -n "${duplicate_rows}" ]; then
        echo "FAIL: duplicate coordinate rows in NOTICE §3.1/§3.2:" >&2
        printf '%s\n' "${duplicate_rows}" | sed 's/^/  /' >&2
        failures=$((failures + 1))
    fi
    LC_ALL=C sort -u "${notice_rows}" > "${notice_coords}"

    missing="${OUTPUT_DIR}/coordinates-missing-from-notice.txt"
    stale="${OUTPUT_DIR}/coordinates-stale-in-notice.txt"
    LC_ALL=C comm -23 "${report_coords}" "${notice_coords}" > "${missing}"
    LC_ALL=C comm -13 "${report_coords}" "${notice_coords}" > "${stale}"

    report_count="$(wc -l < "${report_coords}" | tr -d ' ')"
    notice_count="$(wc -l < "${notice_coords}" | tr -d ' ')"
    echo "NOTICE §3.1 + §3.2 unique coordinates: ${notice_count}"
    echo "releaseRuntimeClasspath unique coordinates: ${report_count}"

    if [ -s "${missing}" ]; then
        local missing_count
        missing_count="$(wc -l < "${missing}" | tr -d ' ')"
        echo "FAIL: ${missing_count} coordinates in the dependency report are missing from NOTICE:" >&2
        sed 's/^/  + /' "${missing}" >&2
        failures=$((failures + 1))
    else
        echo "OK: every resolved release runtime coordinate is listed in NOTICE"
    fi

    if [ -s "${stale}" ]; then
        echo "FAIL: NOTICE lists coordinates that are no longer in the dependency report:" >&2
        sed 's/^/  - /' "${stale}" >&2
        failures=$((failures + 1))
    else
        echo "OK: NOTICE lists no coordinate outside the resolved release runtime graph"
    fi

    # --- 2) OkHttp's embedded Public Suffix List NOTICE ------------------------
    local apk="${APK}"
    if [ -z "${apk}" ]; then
        shopt -s nullglob
        local apks=("${ROOT_DIR}"/app/build/outputs/apk/release/*.apk)
        shopt -u nullglob
        [ "${#apks[@]}" -eq 1 ] \
            || die "expected exactly one release APK under app/build/outputs/apk/release, found ${#apks[@]}; pass --apk"
        apk="${apks[0]}"
    fi
    [ -f "${apk}" ] || die "APK not found: ${apk}"
    apk="$(cd "$(dirname "${apk}")" && pwd)/$(basename "${apk}")"

    echo
    echo "APK: ${apk}"
    local entries="${OUTPUT_DIR}/apk-entries.txt"
    unzip -Z1 "${apk}" > "${entries}" || die "cannot list entries in ${apk}"

    if ! grep -Fxq "${OKHTTP_ENTRY}" "${entries}"; then
        echo "FAIL: ${apk} does not contain ${OKHTTP_ENTRY}" >&2
        failures=$((failures + 1))
    else
        local extracted="${OUTPUT_DIR}/okhttp-publicsuffix-NOTICE.from-apk.txt"
        unzip -p "${apk}" "${OKHTTP_ENTRY}" > "${extracted}" \
            || die "cannot extract ${OKHTTP_ENTRY} from ${apk}"
        local apk_bytes source_bytes
        apk_bytes="$(wc -c < "${extracted}" | tr -d ' ')"
        source_bytes="$(wc -c < "${OKHTTP_NOTICE_SOURCE}" | tr -d ' ')"
        echo "APK entry ${OKHTTP_ENTRY}: ${apk_bytes} B, SHA-256 $(sha256_of "${extracted}")"
        echo "Repository copy ${OKHTTP_NOTICE_SOURCE#"${ROOT_DIR}/"}: ${source_bytes} B, SHA-256 $(sha256_of "${OKHTTP_NOTICE_SOURCE}")"
        if cmp -s "${extracted}" "${OKHTTP_NOTICE_SOURCE}"; then
            echo "OK: embedded OkHttp PSL NOTICE is byte-identical to the repository copy"
        else
            echo "FAIL: embedded OkHttp PSL NOTICE differs from the repository copy" >&2
            cmp "${extracted}" "${OKHTTP_NOTICE_SOURCE}" >&2 || true
            failures=$((failures + 1))
        fi
    fi

    echo
    if [ "${failures}" -ne 0 ]; then
        echo "RESULT: FAIL (${failures} check(s) failed)"
        echo "Evidence: ${OUTPUT_DIR}"
        exit 1
    fi
    echo "RESULT: PASS"
    echo "Evidence: ${OUTPUT_DIR}"
}

while [ $# -gt 0 ]; do
    case "$1" in
        --runner)
            [ $# -ge 2 ] || die "--runner needs a value"
            RUNNER="$2"
            shift 2
            ;;
        --report)
            [ $# -ge 2 ] || die "--report needs a value"
            REPORT="$2"
            shift 2
            ;;
        --apk)
            [ $# -ge 2 ] || die "--apk needs a value"
            APK="$2"
            shift 2
            ;;
        --notice)
            [ $# -ge 2 ] || die "--notice needs a value"
            NOTICE_FILE="$2"
            shift 2
            ;;
        --okhttp-notice)
            [ $# -ge 2 ] || die "--okhttp-notice needs a value"
            OKHTTP_NOTICE_SOURCE="$2"
            shift 2
            ;;
        --output-dir)
            [ $# -ge 2 ] || die "--output-dir needs a value"
            OUTPUT_DIR="$2"
            shift 2
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            die "unknown argument: $1 (see --help)"
            ;;
    esac
done

case "${RUNNER}" in
    docker|gradle) ;;
    *) die "unknown --runner: ${RUNNER} (expected docker or gradle)" ;;
esac

mkdir -p "${OUTPUT_DIR}" || die "cannot create evidence directory: ${OUTPUT_DIR}"
LOG_FILE="${OUTPUT_DIR}/license-check.log"

# Keep the full output in the evidence directory while still printing it.
set +e
( set -e; main ) 2>&1 | tee "${LOG_FILE}"
status=${PIPESTATUS[0]}
set -e
exit "${status}"
