#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IMAGE_NAME="zoterood-android-builder:latest"
CACHE_VOLUME="zoterood-gradle-cache"
# AGP generates the debug signing key in $HOME/.android. Containers are ephemeral, so without a
# persistent volume every `docker run` would create a *new* debug certificate and the resulting
# APK could not be installed over the previous build (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`).
# Keep this volume: deleting it changes the signing identity of all future debug builds.
DEBUG_HOME_VOLUME="zoterood-android-debug-home"
GRADLE_TASKS=("$@")

if [ ${#GRADLE_TASKS[@]} -eq 0 ]; then
    # The instrumentation tests cannot run in this image (no device/emulator), but they must at
    # least compile: a broken androidTest source would otherwise go unnoticed until someone has
    # a device. Passing tasks still replaces this default list.
    GRADLE_TASKS=("testDebugUnitTest" "assembleDebug" ":app:assembleDebugAndroidTest")
fi

# Build through the versioned Wrapper (./gradlew), not the `gradle` binary baked into the image.
# The Gradle version is then the one pinned in gradle/wrapper/gradle-wrapper.properties
# (8.11.1 from the mirror configured there), identical to what a clean checkout or CI uses.
# GRADLE_USER_HOME=/gradle-cache is set in the image, so the Wrapper unpacks its ~130 MB
# distribution into the mounted cache volume: the download happens once, not on every run.
WRAPPER_FILES=(
    "${SCRIPT_DIR}/gradlew"
    "${SCRIPT_DIR}/gradle/wrapper/gradle-wrapper.jar"
    "${SCRIPT_DIR}/gradle/wrapper/gradle-wrapper.properties"
)
for f in "${WRAPPER_FILES[@]}"; do
    if [ ! -f "${f}" ]; then
        echo "ERROR: ${f#"${SCRIPT_DIR}/"} is missing; the build entry point is ./gradlew." >&2
        echo "       Regenerate the Wrapper with Gradle 8.11.1 and keep these files versioned:" >&2
        echo "         gradle wrapper --gradle-version 8.11.1 --distribution-type bin" >&2
        echo "       Then restore distributionUrl (mirror) and distributionSha256Sum in" >&2
        echo "       gradle/wrapper/gradle-wrapper.properties; the wrapper task overwrites them." >&2
        exit 1
    fi
done
# A checkout (or a copy through a filesystem without exec bits) can lose the +x flag; the bind
# mount shares the host's mode, so the container would fail with "Permission denied" on ./gradlew.
if [ ! -x "${SCRIPT_DIR}/gradlew" ]; then
    echo "==> gradlew is not executable; restoring the exec bit."
    chmod +x "${SCRIPT_DIR}/gradlew"
fi

trim_property_value() {
    local value="$1"
    value="${value#"${value%%[![:space:]]*}"}"
    value="${value%"${value##*[![:space:]]}"}"
    printf '%s' "${value}"
}

# Read only the storeFile value from keystore.properties on the host. Passwords are never read
# into the container invocation, printed, or exported.
read_keystore_store_file() {
    local file="$1"
    local line key value result=""
    local eq_prefix colon_prefix eq_pos colon_pos sep_pos
    while IFS= read -r line || [ -n "${line}" ]; do
        line="${line%$'\r'}"
        line="$(trim_property_value "${line}")"
        case "${line}" in
            ''|'#'*|'!'*) continue ;;
        esac
        eq_prefix="${line%%=*}"
        colon_prefix="${line%%:*}"
        eq_pos=-1
        colon_pos=-1
        if [ "${eq_prefix}" != "${line}" ]; then
            eq_pos=${#eq_prefix}
        fi
        if [ "${colon_prefix}" != "${line}" ]; then
            colon_pos=${#colon_prefix}
        fi
        if [ "${eq_pos}" -lt 0 ] && [ "${colon_pos}" -lt 0 ]; then
            continue
        fi
        if [ "${eq_pos}" -ge 0 ] && { [ "${colon_pos}" -lt 0 ] || [ "${eq_pos}" -lt "${colon_pos}" ]; }; then
            sep_pos="${eq_pos}"
        else
            sep_pos="${colon_pos}"
        fi
        key="$(trim_property_value "${line:0:${sep_pos}}")"
        value="$(trim_property_value "${line:$((sep_pos + 1))}")"
        if [ "${key}" = "storeFile" ]; then
            result="${value}"
        fi
    done < "${file}"
    printf '%s' "${result}"
}

# Resolve "." and ".." lexically for an absolute path, matching how Gradle resolves a project file
# path inside the container where the project root is mounted at /workspace.
normalize_container_path() {
    local rest="$1"
    local out=""
    local segment
    while [ -n "${rest}" ]; do
        rest="${rest#/}"
        segment="${rest%%/*}"
        if [ "${segment}" = "${rest}" ]; then
            rest=""
        else
            rest="${rest#*/}"
        fi
        case "${segment}" in
            ''|'.') ;;
            '..')
                if [ -n "${out}" ]; then
                    out="${out%/*}"
                fi
                ;;
            *) out="${out}/${segment}" ;;
        esac
    done
    if [ -z "${out}" ]; then
        out="/"
    fi
    printf '%s' "${out}"
}

echo "==> [1/2] Building headless Android builder image (${IMAGE_NAME}, linux/amd64)..."
docker build \
    --platform linux/amd64 \
    -t "${IMAGE_NAME}" \
    -f "${SCRIPT_DIR}/docker/Dockerfile" \
    "${SCRIPT_DIR}/docker"

# Release signing material stays outside the repository. app/build.gradle.kts fails at
# configuration time when keystore.properties points at a storeFile that does not exist, so a
# host with a local keystore.properties would otherwise fail every Docker task (tests, lint,
# assembleRelease). When the file is not tracked by git and its storeFile exists outside the
# checkout, expose only that directory read-only at the path Gradle resolves inside the
# container. Nothing is copied into the repository or the image and no password is passed in.
KEYSTORE_MOUNT_ARGS=()
KEYSTORE_PROPERTIES="${SCRIPT_DIR}/keystore.properties"
if [ -f "${KEYSTORE_PROPERTIES}" ]; then
    if command -v git >/dev/null 2>&1 && \
        git -C "${SCRIPT_DIR}" ls-files --error-unmatch -- keystore.properties >/dev/null 2>&1; then
        echo "WARNING: keystore.properties is tracked by git; not mounting any external keystore directory." >&2
    else
        KEYSTORE_STORE_FILE="$(read_keystore_store_file "${KEYSTORE_PROPERTIES}")"
        case "${KEYSTORE_STORE_FILE}" in
            '') HOST_STORE_FILE="" ;;
            /*) HOST_STORE_FILE="${KEYSTORE_STORE_FILE}" ;;
            *) HOST_STORE_FILE="${SCRIPT_DIR}/${KEYSTORE_STORE_FILE}" ;;
        esac
        if [ -n "${HOST_STORE_FILE}" ] && [ -f "${HOST_STORE_FILE}" ]; then
            case "${KEYSTORE_STORE_FILE}" in
                /*) CONTAINER_STORE_FILE="$(normalize_container_path "${KEYSTORE_STORE_FILE}")" ;;
                *) CONTAINER_STORE_FILE="$(normalize_container_path "/workspace/${KEYSTORE_STORE_FILE}")" ;;
            esac
            case "${CONTAINER_STORE_FILE}" in
                /workspace|/workspace/*)
                    # Already inside the project bind mount.
                    ;;
                *)
                    CONTAINER_STORE_DIR="$(dirname "${CONTAINER_STORE_FILE}")"
                    if [ "${CONTAINER_STORE_DIR}" = "/" ]; then
                        echo "ERROR: keystore.properties storeFile resolves to the container root." >&2
                        echo "       Use an absolute path or a relative path inside a subdirectory" >&2
                        echo "       (for example ../keystore/release.jks)." >&2
                        exit 1
                    fi
                    HOST_STORE_DIR="$(cd "$(dirname "${HOST_STORE_FILE}")" && pwd -P)"
                    KEYSTORE_MOUNT_ARGS=(-v "${HOST_STORE_DIR}:${CONTAINER_STORE_DIR}:ro")
                    echo "==> Mounting the external keystore directory read-only for Gradle signing."
                    ;;
            esac
        fi
    fi
fi

DOCKER_RUN_ARGS=(
    --platform linux/amd64
    --rm
    -v "${SCRIPT_DIR}:/workspace"
    -v "${CACHE_VOLUME}:/gradle-cache"
    -v "${DEBUG_HOME_VOLUME}:/root/.android"
    -e GRADLE_USER_HOME=/gradle-cache
    -w /workspace
)
if [ "${#KEYSTORE_MOUNT_ARGS[@]}" -gt 0 ]; then
    DOCKER_RUN_ARGS+=("${KEYSTORE_MOUNT_ARGS[@]}")
fi
DOCKER_RUN_ARGS+=("${IMAGE_NAME}" ./gradlew "${GRADLE_TASKS[@]}" --no-daemon --stacktrace)

echo "==> [2/2] Running Gradle tasks in container via ./gradlew: ${GRADLE_TASKS[*]}"
docker run "${DOCKER_RUN_ARGS[@]}"

echo "==> Build finished. Debug APK (if assembled):"
echo "    ${SCRIPT_DIR}/app/build/outputs/apk/debug/app-debug.apk"

# ------------------------------------------------------------------------------
# Cleanup commands (run manually when you want to reclaim disk space):
#   docker rmi zoterood-android-builder:latest
#   docker volume rm zoterood-gradle-cache
# Do NOT remove zoterood-android-debug-home: it holds the debug signing key that lets a new APK
# install over the previous one. Removing it forces an uninstall (and local data loss) once.
# ------------------------------------------------------------------------------
