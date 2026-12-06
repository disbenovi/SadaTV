#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-${ROOT_DIR}/Vendor/jdk-21}"
export ANDROID_HOME="${ANDROID_HOME:-${ROOT_DIR}/Vendor/android-sdk}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME}}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_HOME}/ndk/27.2.12479018}"
export PATH="${HOME}/.cargo/bin:${JAVA_HOME}/bin:${ANDROID_HOME}/cmdline-tools/latest/bin:${PATH}"

CARGO_BIN="$(command -v cargo || echo "${HOME}/.cargo/bin/cargo")"
WORKSPACE_MANIFEST="${ROOT_DIR}/crates/Cargo.toml"
JNI_OUT_DIR="${ROOT_DIR}/android/core/rust/src/main/jniLibs"
KOTLIN_OUT_DIR="${ROOT_DIR}/android/core/rust/src/main/kotlin"
SO_PATH="${JNI_OUT_DIR}/arm64-v8a/libtivi_core.so"

if [[ ! -f "${WORKSPACE_MANIFEST}" ]]; then
    echo "Missing Rust workspace manifest at ${WORKSPACE_MANIFEST}" >&2
    exit 1
fi

if [[ ! -d "${ANDROID_NDK_HOME}" ]]; then
    echo "Missing Android NDK at ${ANDROID_NDK_HOME}. Run: bash tools/bootstrap-android.sh" >&2
    exit 1
fi

mkdir -p "${JNI_OUT_DIR}" "${KOTLIN_OUT_DIR}"

echo "Building tivi-core for arm64-v8a (API 31, 16 KB page-size alignment)..."
(
    cd "${ROOT_DIR}/crates"
    RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 ${RUSTFLAGS:-}" \
        "${CARGO_BIN}" ndk -t arm64-v8a --platform 31 -o "${JNI_OUT_DIR}" \
        build -p tivi-core --release
)

if [[ ! -f "${SO_PATH}" ]]; then
    echo "Expected shared library not produced at ${SO_PATH}" >&2
    exit 1
fi

echo "Generating Kotlin UniFFI bindings from ${SO_PATH}..."
(
    cd "${ROOT_DIR}/crates"
    "${CARGO_BIN}" run --manifest-path "${WORKSPACE_MANIFEST}" -p uniffi-bindgen -- \
        generate --library "${SO_PATH}" --language kotlin \
        --config "${ROOT_DIR}/crates/tivi-core/uniffi.toml" \
        --out-dir "${KOTLIN_OUT_DIR}"
)

echo "Built ${SO_PATH} and generated UniFFI Kotlin bindings in ${KOTLIN_OUT_DIR}."
