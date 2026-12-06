#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VENDOR_DIR="${ROOT_DIR}/Vendor"

JDK_DIR="${VENDOR_DIR}/jdk-21"
JDK_URL="https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk_x64_linux_hotspot_21.0.13.1_2.tar.gz"
JDK_SHA256="bb8a93f9ae6e7a693b2b721e85dbeff26ae1a77447985a8d7afcdd9c7cf6222e"

ANDROID_SDK_DIR="${VENDOR_DIR}/android-sdk"
CMDLINE_DIR="${ANDROID_SDK_DIR}/cmdline-tools/latest"
CMDLINE_URL="https://dl.google.com/android/repository/commandlinetools-linux-17093898_latest.zip"
CMDLINE_SHA256="c71a5ad028f8cd0ed744b0876beb0007f93d082a7ba3e215685bb2b6420da9d3"

GRADLE_VERSION="8.11.1"
GRADLE_DIR="${VENDOR_DIR}/gradle-${GRADLE_VERSION}"
GRADLE_URL="https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip"
GRADLE_SHA256="f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6"

NDK_VERSION="27.2.12479018"
BUILD_TOOLS_VERSION="36.0.0"
PLATFORM_VERSION="android-36"
RUST_TARGET="aarch64-linux-android"

export JAVA_HOME="${JDK_DIR}"
export ANDROID_HOME="${ANDROID_SDK_DIR}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_DIR}"
export PATH="${HOME}/.cargo/bin:${JAVA_HOME}/bin:${CMDLINE_DIR}/bin:${ANDROID_HOME}/platform-tools:${PATH}"

verify_sha256() {
    local file="$1"
    local expected="$2"
    local actual
    actual="$(sha256sum "${file}" | awk '{print $1}')"
    if [[ "${actual}" != "${expected}" ]]; then
        echo "SHA-256 mismatch for ${file}: expected ${expected}, got ${actual}" >&2
        return 1
    fi
}

check_toolchain() {
    local failures=0

    if [[ -x "${JDK_DIR}/bin/javac" ]]; then
        local javac_ver
        javac_ver="$("${JDK_DIR}/bin/javac" -version 2>&1 || true)"
        if [[ "${javac_ver}" == *"21."* ]]; then
            echo "[ok] javac: ${javac_ver}"
        else
            echo "[fail] javac version mismatch: ${javac_ver}" >&2
            failures=$((failures + 1))
        fi
    else
        echo "[fail] javac missing at ${JDK_DIR}/bin/javac" >&2
        failures=$((failures + 1))
    fi

    if [[ -x "${CMDLINE_DIR}/bin/sdkmanager" ]]; then
        echo "[ok] sdkmanager: ${CMDLINE_DIR}/bin/sdkmanager"
    else
        echo "[fail] sdkmanager missing at ${CMDLINE_DIR}/bin/sdkmanager" >&2
        failures=$((failures + 1))
    fi

    if [[ -x "${ANDROID_SDK_DIR}/build-tools/${BUILD_TOOLS_VERSION}/apksigner" ]]; then
        echo "[ok] apksigner: ${ANDROID_SDK_DIR}/build-tools/${BUILD_TOOLS_VERSION}/apksigner"
    else
        echo "[fail] apksigner missing at ${ANDROID_SDK_DIR}/build-tools/${BUILD_TOOLS_VERSION}/apksigner" >&2
        failures=$((failures + 1))
    fi

    if [[ -f "${ANDROID_SDK_DIR}/platforms/${PLATFORM_VERSION}/android.jar" ]]; then
        echo "[ok] platform: ${PLATFORM_VERSION}"
    else
        echo "[fail] platform missing: ${ANDROID_SDK_DIR}/platforms/${PLATFORM_VERSION}/android.jar" >&2
        failures=$((failures + 1))
    fi

    if [[ -f "${ANDROID_SDK_DIR}/ndk/${NDK_VERSION}/source.properties" ]]; then
        echo "[ok] ndk: ${NDK_VERSION}"
    else
        echo "[fail] ndk missing: ${ANDROID_SDK_DIR}/ndk/${NDK_VERSION}" >&2
        failures=$((failures + 1))
    fi

    if command -v rustup >/dev/null 2>&1 && rustup target list --installed | grep -qx "${RUST_TARGET}"; then
        echo "[ok] rustup target: ${RUST_TARGET}"
    else
        echo "[fail] rustup target missing: ${RUST_TARGET}" >&2
        failures=$((failures + 1))
    fi

    if [[ -x "${HOME}/.cargo/bin/cargo-ndk" ]] || command -v cargo-ndk >/dev/null 2>&1; then
        local ndk_ver
        ndk_ver="$("${HOME}/.cargo/bin/cargo" ndk --version 2>&1 || cargo ndk --version 2>&1 || true)"
        echo "[ok] cargo-ndk: ${ndk_ver}"
    else
        echo "[fail] cargo-ndk missing in ${HOME}/.cargo/bin" >&2
        failures=$((failures + 1))
    fi

    if [[ "${failures}" -gt 0 ]]; then
        echo "Toolchain check failed (${failures} missing/invalid component(s)). Run: bash tools/bootstrap-android.sh" >&2
        return 1
    fi
    echo "All Android/Rust toolchain checks passed."
}

if [[ "${1:-}" == "--check" ]]; then
    check_toolchain
    exit 0
fi

if [[ "${1:-}" != "" ]]; then
    echo "Usage: $0 [--check]" >&2
    exit 2
fi

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/sadatv-bootstrap.XXXXXX")"
cleanup() {
    rm -rf "${TMP_DIR}"
}
trap cleanup EXIT

mkdir -p "${VENDOR_DIR}"

# 1. Eclipse Temurin OpenJDK 21
if [[ ! -x "${JDK_DIR}/bin/javac" ]] || [[ "$(cat "${JDK_DIR}/.sha256" 2>/dev/null || true)" != "${JDK_SHA256}" ]]; then
    echo "Downloading Eclipse Temurin OpenJDK 21..."
    JDK_ARCHIVE="${TMP_DIR}/temurin-jdk21.tar.gz"
    curl -fsSL --retry 3 -o "${JDK_ARCHIVE}" "${JDK_URL}"
    verify_sha256 "${JDK_ARCHIVE}" "${JDK_SHA256}"
    rm -rf "${JDK_DIR}"
    mkdir -p "${JDK_DIR}"
    tar -xzf "${JDK_ARCHIVE}" -C "${JDK_DIR}" --strip-components=1
    printf '%s\n' "${JDK_SHA256}" > "${JDK_DIR}/.sha256"
    echo "Installed OpenJDK 21 into ${JDK_DIR}"
else
    echo "OpenJDK 21 already provisioned at ${JDK_DIR}"
fi

# 2. Android SDK command-line tools
if [[ ! -x "${CMDLINE_DIR}/bin/sdkmanager" ]] || [[ "$(cat "${CMDLINE_DIR}/.sha256" 2>/dev/null || true)" != "${CMDLINE_SHA256}" ]]; then
    echo "Downloading Android SDK command-line tools..."
    CMDLINE_ARCHIVE="${TMP_DIR}/cmdline-tools.zip"
    curl -fsSL --retry 3 -o "${CMDLINE_ARCHIVE}" "${CMDLINE_URL}"
    verify_sha256 "${CMDLINE_ARCHIVE}" "${CMDLINE_SHA256}"
    mkdir -p "${TMP_DIR}/cmdline-extract"
    unzip -q "${CMDLINE_ARCHIVE}" -d "${TMP_DIR}/cmdline-extract"
    rm -rf "${CMDLINE_DIR}"
    mkdir -p "$(dirname "${CMDLINE_DIR}")"
    mv "${TMP_DIR}/cmdline-extract/cmdline-tools" "${CMDLINE_DIR}"
    printf '%s\n' "${CMDLINE_SHA256}" > "${CMDLINE_DIR}/.sha256"
    echo "Installed Android cmdline-tools into ${CMDLINE_DIR}"
else
    echo "Android cmdline-tools already provisioned at ${CMDLINE_DIR}"
fi

# 3. Accept Android SDK licenses & install required SDK/NDK packages
SDKMANAGER="${CMDLINE_DIR}/bin/sdkmanager"
if [[ ! -d "${ANDROID_SDK_DIR}/licenses" ]] || \
   [[ ! -x "${ANDROID_SDK_DIR}/platform-tools/adb" ]] || \
   [[ ! -f "${ANDROID_SDK_DIR}/platforms/${PLATFORM_VERSION}/android.jar" ]] || \
   [[ ! -x "${ANDROID_SDK_DIR}/build-tools/${BUILD_TOOLS_VERSION}/apksigner" ]] || \
   [[ ! -f "${ANDROID_SDK_DIR}/ndk/${NDK_VERSION}/source.properties" ]]; then
    echo "Accepting Android SDK licenses and installing SDK/NDK packages..."
    printf 'y\n%.0s' {1..64} | "${SDKMANAGER}" --sdk_root="${ANDROID_SDK_DIR}" --licenses >/dev/null
    "${SDKMANAGER}" --sdk_root="${ANDROID_SDK_DIR}" \
        "platform-tools" \
        "platforms;${PLATFORM_VERSION}" \
        "build-tools;${BUILD_TOOLS_VERSION}" \
        "ndk;${NDK_VERSION}"
else
    echo "Android SDK packages (platform-tools, ${PLATFORM_VERSION}, build-tools;${BUILD_TOOLS_VERSION}, ndk;${NDK_VERSION}) already installed"
fi

# 4. Gradle 8.11.1 (for deterministic wrapper generation/verification)
if [[ ! -x "${GRADLE_DIR}/bin/gradle" ]] || [[ "$(cat "${GRADLE_DIR}/.sha256" 2>/dev/null || true)" != "${GRADLE_SHA256}" ]]; then
    echo "Downloading Gradle ${GRADLE_VERSION}..."
    GRADLE_ARCHIVE="${TMP_DIR}/gradle-${GRADLE_VERSION}-bin.zip"
    curl -fsSL --retry 3 -o "${GRADLE_ARCHIVE}" "${GRADLE_URL}"
    verify_sha256 "${GRADLE_ARCHIVE}" "${GRADLE_SHA256}"
    rm -rf "${GRADLE_DIR}"
    unzip -q "${GRADLE_ARCHIVE}" -d "${VENDOR_DIR}"
    printf '%s\n' "${GRADLE_SHA256}" > "${GRADLE_DIR}/.sha256"
    echo "Installed Gradle ${GRADLE_VERSION} into ${GRADLE_DIR}"
else
    echo "Gradle ${GRADLE_VERSION} already provisioned at ${GRADLE_DIR}"
fi

# 5. Rust Android target + cargo-ndk
if ! "${HOME}/.cargo/bin/rustup" target list --installed | grep -qx "${RUST_TARGET}"; then
    echo "Adding Rust target ${RUST_TARGET}..."
    "${HOME}/.cargo/bin/rustup" target add "${RUST_TARGET}"
else
    echo "Rust target ${RUST_TARGET} already installed"
fi

if [[ ! -x "${HOME}/.cargo/bin/cargo-ndk" ]]; then
    echo "Installing cargo-ndk..."
    "${HOME}/.cargo/bin/cargo" install cargo-ndk --locked
else
    echo "cargo-ndk already installed at ${HOME}/.cargo/bin/cargo-ndk"
fi

check_toolchain
