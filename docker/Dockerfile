FROM eclipse-temurin:17-jdk-jammy

ENV DEBIAN_FRONTEND=noninteractive \
    GRADLE_VERSION=8.11.1 \
    GRADLE_SHA256=f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6 \
    CMDLINE_TOOLS_ZIP=commandlinetools-linux-11076708_latest.zip \
    CMDLINE_TOOLS_SHA1=d313adb7aedccf6cf0cfca51ec180f0059f5f8f8 \
    ANDROID_HOME=/opt/android-sdk \
    ANDROID_SDK_ROOT=/opt/android-sdk \
    GRADLE_USER_HOME=/gradle-cache

ENV PATH="${PATH}:/opt/gradle/bin:${ANDROID_HOME}/cmdline-tools/latest/bin:${ANDROID_HOME}/platform-tools"

# Install required base tools with reliable Ubuntu mirrors and retry fallback
RUN set -eu; \
    cp /etc/apt/sources.list /etc/apt/sources.list.bak; \
    installed=0; \
    for mirror in \
        "https://mirrors.aliyun.com/ubuntu" \
        "http://mirrors.aliyun.com/ubuntu" \
        "https://mirrors.tuna.tsinghua.edu.cn/ubuntu" \
        "https://mirrors.ustc.edu.cn/ubuntu" \
        "ORIGINAL"; do \
        echo "Trying APT mirror: ${mirror}"; \
        rm -rf /var/lib/apt/lists/*; \
        if [ "${mirror}" = "ORIGINAL" ]; then \
            cp /etc/apt/sources.list.bak /etc/apt/sources.list; \
        else \
            sed -E "s#https?://(archive|security)\\.ubuntu\\.com/ubuntu#${mirror}#g" \
                /etc/apt/sources.list.bak > /etc/apt/sources.list; \
        fi; \
        if apt-get \
            -o Acquire::Retries=5 \
            -o Acquire::http::Timeout=30 \
            -o Acquire::https::Timeout=30 \
            update && \
           apt-get \
            -o Acquire::Retries=5 \
            -o Acquire::http::Timeout=30 \
            -o Acquire::https::Timeout=30 \
            install -y --no-install-recommends \
                curl \
                unzip \
                ca-certificates; then \
            installed=1; \
            break; \
        fi; \
    done; \
    rm -rf /var/lib/apt/lists/* /etc/apt/sources.list.bak; \
    [ "${installed}" -eq 1 ]

# Install Gradle 8.11.1 (verified against official SHA-256).
# NOTE: builds do NOT use this binary — docker-build.sh runs ./gradlew, which unpacks the
# distribution pinned in gradle/wrapper/gradle-wrapper.properties into /gradle-cache.
# This install is kept so the wrapper can be (re)generated inside the image and so the image
# build fails loudly if the pinned Gradle cannot be fetched/verified.
RUN set -eu; \
    downloaded=0; \
    for url in \
        "https://mirrors.cloud.tencent.com/gradle/gradle-${GRADLE_VERSION}-bin.zip" \
        "https://mirrors.aliyun.com/macports/distfiles/gradle/gradle-${GRADLE_VERSION}-bin.zip" \
        "https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip"; do \
        echo "Downloading Gradle from: ${url}"; \
        rm -f /tmp/gradle.zip; \
        if curl -fsSL --retry 5 --retry-delay 2 --connect-timeout 30 --max-time 600 "${url}" -o /tmp/gradle.zip && \
           echo "${GRADLE_SHA256}  /tmp/gradle.zip" | sha256sum -c -; then \
            downloaded=1; \
            break; \
        fi; \
    done; \
    [ "${downloaded}" -eq 1 ]; \
    unzip -q /tmp/gradle.zip -d /opt; \
    mv "/opt/gradle-${GRADLE_VERSION}" /opt/gradle; \
    rm -f /tmp/gradle.zip; \
    gradle --version

# Install Android SDK Command-Line Tools (verified against official SHA-1)
RUN set -eu; \
    mkdir -p "${ANDROID_HOME}/cmdline-tools"; \
    downloaded=0; \
    for url in \
        "https://dl.google.com/android/repository/${CMDLINE_TOOLS_ZIP}" \
        "https://googledownloads.cn/android/repository/${CMDLINE_TOOLS_ZIP}"; do \
        echo "Downloading Android cmdline-tools from: ${url}"; \
        rm -f /tmp/cmdline-tools.zip; \
        if curl -fsSL --retry 5 --retry-delay 2 --connect-timeout 30 --max-time 600 "${url}" -o /tmp/cmdline-tools.zip && \
           echo "${CMDLINE_TOOLS_SHA1}  /tmp/cmdline-tools.zip" | sha1sum -c -; then \
            downloaded=1; \
            break; \
        fi; \
    done; \
    [ "${downloaded}" -eq 1 ]; \
    unzip -q /tmp/cmdline-tools.zip -d /tmp/cmdline-tools-unpack; \
    mv /tmp/cmdline-tools-unpack/cmdline-tools "${ANDROID_HOME}/cmdline-tools/latest"; \
    rm -rf /tmp/cmdline-tools.zip /tmp/cmdline-tools-unpack

# Accept licenses and install Android 35 SDK components
RUN set -eu; \
    mkdir -p /root/.android; \
    touch /root/.android/repositories.cfg; \
    { yes || true; } | sdkmanager --sdk_root="${ANDROID_HOME}" --licenses > /dev/null; \
    attempt=1; \
    until sdkmanager --sdk_root="${ANDROID_HOME}" --install \
        "platform-tools" \
        "platforms;android-35" \
        "build-tools;35.0.0"; do \
        if [ "${attempt}" -ge 3 ]; then \
            exit 1; \
        fi; \
        attempt=$((attempt + 1)); \
        sleep 5; \
    done

RUN mkdir -p "${GRADLE_USER_HOME}" /workspace

WORKDIR /workspace
