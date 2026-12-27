#!/usr/bin/env bash
# =============================================================================
# check-version-consistency-test.sh — offline fixture tests for
# scripts/check-version-consistency.py (no Gradle, Docker or Android SDK).
#
# Covers the release gates that reject duplicate/empty/invalid version keys,
# tag mismatches and artifact metadata drift before a release artifact is staged.
#
# Exit codes: 0 all cases passed, 1 at least one case failed, 2 missing tool.
# =============================================================================

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CHECK="${ROOT_DIR}/scripts/check-version-consistency.py"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/check-version-consistency-test.XXXXXX")"
trap 'rm -rf "${TMP_DIR}"' EXIT

PASSED=0
FAILED=0

if ! command -v python3 >/dev/null 2>&1; then
    echo "ERROR: python3 is required" >&2
    exit 2
fi
if [ ! -f "${CHECK}" ]; then
    echo "ERROR: ${CHECK} is missing" >&2
    exit 2
fi

write_props() {
    local path="$1"
    local name="${2-1.3.3}"
    local code="${3-9}"
    {
        echo "# fixture version.properties"
        echo "versionName=${name}"
        echo "versionCode=${code}"
    } > "${path}"
}

write_metadata() {
    local path="$1"
    local name="${2-1.3.3}"
    local code="${3-9}"
    cat > "${path}" <<EOF
{
  "version": 3,
  "artifactType": {"type": "APK", "kind": "Directory"},
  "applicationId": "io.github.lionelsy.zoteroreader",
  "variantName": "release",
  "elements": [
    {
      "type": "SINGLE",
      "filters": [],
      "attributes": [],
      "versionCode": ${code},
      "versionName": "${name}",
      "outputFile": "app-release-unsigned.apk"
    }
  ]
}
EOF
}

run_case() {
    local name="$1"
    local expected_status="$2"
    local expected_message="$3"
    shift 3

    local output="${TMP_DIR}/${name}.log"
    local status=0
    set +e
    python3 -I "${CHECK}" "$@" > "${output}" 2>&1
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

PROPS="${TMP_DIR}/version.properties"
META="${TMP_DIR}/output-metadata.json"
write_props "${PROPS}"
write_metadata "${META}"

# Happy paths.
run_case "tag-matches-versionName" 0 "Tag v1.3.3 matches versionName 1.3.3." \
    tag --version-properties "${PROPS}" --ref-name "v1.3.3"

run_case "artifact-matches-version" 0 "matches versionName 1.3.3 and versionCode 9" \
    artifact --version-properties "${PROPS}" --output-metadata "${META}"

PROPS_PRE="${TMP_DIR}/pre-release.properties"
write_props "${PROPS_PRE}" "1.4.0-rc.1" "10"
META_PRE="${TMP_DIR}/pre-release-metadata.json"
write_metadata "${META_PRE}" "1.4.0-rc.1" "10"
run_case "prerelease-tag-and-artifact" 0 "matches versionName 1.4.0-rc.1" \
    tag --version-properties "${PROPS_PRE}" --ref-name "v1.4.0-rc.1"
run_case "prerelease-artifact" 0 "matches versionName 1.4.0-rc.1 and versionCode 10" \
    artifact --version-properties "${PROPS_PRE}" --output-metadata "${META_PRE}"

# Java properties formatting: comments, spaces, colon separator and CRLF are parsed.
PROPS_FORMATTED="${TMP_DIR}/formatted.properties"
printf '# comment\r\n! another comment\r\nversionCode : 9\r\nversionName = 1.3.3 \r\n' > "${PROPS_FORMATTED}"
run_case "properties-whitespace-and-crlf" 0 "matches versionName 1.3.3." \
    tag --version-properties "${PROPS_FORMATTED}" --ref-name "v1.3.3"

# Duplicate keys.
PROPS_DUP_NAME="${TMP_DIR}/dup-name.properties"
printf 'versionName=1.3.3\nversionCode=9\nversionName=1.3.4\n' > "${PROPS_DUP_NAME}"
run_case "duplicate-versionName" 1 "duplicate versionName key" \
    tag --version-properties "${PROPS_DUP_NAME}" --ref-name "v1.3.3"

PROPS_DUP_NAME_SPACE="${TMP_DIR}/dup-name-space.properties"
printf 'versionName=1.3.3\nversionCode=9\nversionName 1.3.4\n' > "${PROPS_DUP_NAME_SPACE}"
run_case "duplicate-versionName-space-form" 1 "duplicate versionName key" \
    tag --version-properties "${PROPS_DUP_NAME_SPACE}" --ref-name "v1.3.3"

PROPS_DUP_CODE="${TMP_DIR}/dup-code.properties"
printf 'versionName=1.3.3\nversionCode=9\nversionCode=10\n' > "${PROPS_DUP_CODE}"
run_case "duplicate-versionCode" 1 "duplicate versionCode key" \
    tag --version-properties "${PROPS_DUP_CODE}" --ref-name "v1.3.3"

# Tag mismatches and malformed tags.
run_case "tag-mismatch" 1 "does not match versionName 1.3.3" \
    tag --version-properties "${PROPS}" --ref-name "v1.3.4"

run_case "tag-missing-v-prefix" 1 "must start with 'v'" \
    tag --version-properties "${PROPS}" --ref-name "1.3.3"

run_case "tag-double-v-prefix" 1 "does not match versionName 1.3.3" \
    tag --version-properties "${PROPS}" --ref-name "vv1.3.3"

# Empty, missing and invalid properties.
PROPS_EMPTY_NAME="${TMP_DIR}/empty-name.properties"
printf 'versionName=\nversionCode=9\n' > "${PROPS_EMPTY_NAME}"
run_case "empty-versionName" 1 "versionName is empty" \
    tag --version-properties "${PROPS_EMPTY_NAME}" --ref-name "v1.3.3"

PROPS_EMPTY_CODE="${TMP_DIR}/empty-code.properties"
printf 'versionName=1.3.3\nversionCode=\n' > "${PROPS_EMPTY_CODE}"
run_case "empty-versionCode" 1 "versionCode is empty" \
    tag --version-properties "${PROPS_EMPTY_CODE}" --ref-name "v1.3.3"

PROPS_MISSING_NAME="${TMP_DIR}/missing-name.properties"
printf 'versionCode=9\n' > "${PROPS_MISSING_NAME}"
run_case "missing-versionName" 1 "missing required versionName key" \
    tag --version-properties "${PROPS_MISSING_NAME}" --ref-name "v1.3.3"

PROPS_MISSING_CODE="${TMP_DIR}/missing-code.properties"
printf 'versionName=1.3.3\n' > "${PROPS_MISSING_CODE}"
run_case "missing-versionCode" 1 "missing required versionCode key" \
    tag --version-properties "${PROPS_MISSING_CODE}" --ref-name "v1.3.3"

for bad_code in 0 -1 09 abc 2147483648; do
    PROPS_BAD_CODE="${TMP_DIR}/bad-code-${bad_code//[^A-Za-z0-9]/_}.properties"
    printf 'versionName=1.3.3\nversionCode=%s\n' "${bad_code}" > "${PROPS_BAD_CODE}"
    expected_message="invalid versionCode"
    if [ "${bad_code}" = "2147483648" ]; then
        expected_message="exceeds the Android maximum"
    fi
    run_case "invalid-versionCode-${bad_code//[^A-Za-z0-9]/_}" 1 "${expected_message}" \
        tag --version-properties "${PROPS_BAD_CODE}" --ref-name "v1.3.3"
done

for index in 1 2 3; do
    case "${index}" in
        1) bad_name="1.3" ;;
        2) bad_name="1.3.3-rc.x" ;;
        3) bad_name="1.3.3+build.7" ;;
    esac
    PROPS_BAD_NAME="${TMP_DIR}/bad-name-${index}.properties"
    printf 'versionName=%s\nversionCode=9\n' "${bad_name}" > "${PROPS_BAD_NAME}"
    run_case "invalid-versionName-${index}" 1 "invalid versionName" \
        tag --version-properties "${PROPS_BAD_NAME}" --ref-name "v1.3.3"
done

# Artifact metadata mismatches and malformed files.
META_BAD_NAME="${TMP_DIR}/meta-bad-name.json"
write_metadata "${META_BAD_NAME}" "1.3.4" "9"
run_case "artifact-versionName-mismatch" 1 "versionName '1.3.4' does not match versionName '1.3.3'" \
    artifact --version-properties "${PROPS}" --output-metadata "${META_BAD_NAME}"

META_BAD_CODE="${TMP_DIR}/meta-bad-code.json"
write_metadata "${META_BAD_CODE}" "1.3.3" "8"
run_case "artifact-versionCode-mismatch" 1 "versionCode 8 does not match versionCode 9" \
    artifact --version-properties "${PROPS}" --output-metadata "${META_BAD_CODE}"

META_STRING_CODE="${TMP_DIR}/meta-string-code.json"
printf '{"elements":[{"versionName":"1.3.3","versionCode":"9"}]}\n' > "${META_STRING_CODE}"
run_case "artifact-versionCode-not-integer" 1 "versionCode is not an integer" \
    artifact --version-properties "${PROPS}" --output-metadata "${META_STRING_CODE}"

META_BOOL_CODE="${TMP_DIR}/meta-bool-code.json"
printf '{"elements":[{"versionName":"1.3.3","versionCode":true}]}\n' > "${META_BOOL_CODE}"
run_case "artifact-versionCode-boolean" 1 "versionCode is not an integer" \
    artifact --version-properties "${PROPS}" --output-metadata "${META_BOOL_CODE}"

META_MULTI="${TMP_DIR}/meta-multi.json"
cat > "${META_MULTI}" <<'EOF'
{"elements":[
  {"versionName":"1.3.3","versionCode":9},
  {"versionName":"1.3.3","versionCode":8}
]}
EOF
run_case "artifact-second-element-mismatch" 1 "elements[1].versionCode 8 does not match versionCode 9" \
    artifact --version-properties "${PROPS}" --output-metadata "${META_MULTI}"

META_NO_ELEMENTS="${TMP_DIR}/meta-no-elements.json"
printf '{"elements":[]}\n' > "${META_NO_ELEMENTS}"
run_case "artifact-empty-elements" 1 "missing non-empty elements array" \
    artifact --version-properties "${PROPS}" --output-metadata "${META_NO_ELEMENTS}"

META_MISSING_NAME="${TMP_DIR}/meta-missing-name.json"
printf '{"elements":[{"versionCode":9}]}\n' > "${META_MISSING_NAME}"
run_case "artifact-missing-versionName" 1 "elements[0] has no versionName" \
    artifact --version-properties "${PROPS}" --output-metadata "${META_MISSING_NAME}"

META_MISSING_CODE="${TMP_DIR}/meta-missing-code.json"
printf '{"elements":[{"versionName":"1.3.3"}]}\n' > "${META_MISSING_CODE}"
run_case "artifact-missing-versionCode" 1 "elements[0] has no versionCode" \
    artifact --version-properties "${PROPS}" --output-metadata "${META_MISSING_CODE}"

META_INVALID_JSON="${TMP_DIR}/meta-invalid.json"
printf '{not json\n' > "${META_INVALID_JSON}"
run_case "artifact-invalid-json" 1 "invalid JSON" \
    artifact --version-properties "${PROPS}" --output-metadata "${META_INVALID_JSON}"

run_case "artifact-missing-file" 1 "Cannot read" \
    artifact --version-properties "${PROPS}" --output-metadata "${TMP_DIR}/does-not-exist.json"

echo
if [ "${FAILED}" -ne 0 ]; then
    echo "RESULT: FAIL (${FAILED} failed, ${PASSED} passed)"
    exit 1
fi
echo "RESULT: PASS (${PASSED} cases)"
