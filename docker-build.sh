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

echo "==> [1/2] Building headless Android builder image (${IMAGE_NAME}, linux/amd64)..."
docker build \
    --platform linux/amd64 \
    -t "${IMAGE_NAME}" \
    -f "${SCRIPT_DIR}/docker/Dockerfile" \
    "${SCRIPT_DIR}/docker"

echo "==> [2/2] Running Gradle tasks in container via ./gradlew: ${GRADLE_TASKS[*]}"
docker run \
    --platform linux/amd64 \
    --rm \
    -v "${SCRIPT_DIR}:/workspace" \
    -v "${CACHE_VOLUME}:/gradle-cache" \
    -v "${DEBUG_HOME_VOLUME}:/root/.android" \
    -e GRADLE_USER_HOME=/gradle-cache \
    -w /workspace \
    "${IMAGE_NAME}" \
    ./gradlew "${GRADLE_TASKS[@]}" --no-daemon --stacktrace

echo "==> Build finished. Debug APK (if assembled):"
echo "    ${SCRIPT_DIR}/app/build/outputs/apk/debug/app-debug.apk"

# ------------------------------------------------------------------------------
# Cleanup commands (run manually when you want to reclaim disk space):
#   docker rmi zoterood-android-builder:latest
#   docker volume rm zoterood-gradle-cache
# Do NOT remove zoterood-android-debug-home: it holds the debug signing key that lets a new APK
# install over the previous one. Removing it forces an uninstall (and local data loss) once.
# ------------------------------------------------------------------------------
