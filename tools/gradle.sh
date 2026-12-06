#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-${ROOT_DIR}/Vendor/jdk-21}"
export ANDROID_HOME="${ANDROID_HOME:-${ROOT_DIR}/Vendor/android-sdk}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME}}"
export PATH="${HOME}/.cargo/bin:${JAVA_HOME}/bin:${ANDROID_HOME}/cmdline-tools/latest/bin:${ANDROID_HOME}/platform-tools:${PATH}"

if [[ ! -x "${ROOT_DIR}/android/gradlew" ]]; then
    echo "Missing ${ROOT_DIR}/android/gradlew" >&2
    exit 1
fi

exec "${ROOT_DIR}/android/gradlew" -p "${ROOT_DIR}/android" "$@"
