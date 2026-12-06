#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-${ROOT_DIR}/Vendor/jdk-21}"
export ANDROID_HOME="${ANDROID_HOME:-${ROOT_DIR}/Vendor/android-sdk}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME}}"
export PATH="${HOME}/.cargo/bin:${JAVA_HOME}/bin:${ANDROID_HOME}/build-tools/36.0.0:${ANDROID_HOME}/cmdline-tools/latest/bin:${ANDROID_HOME}/platform-tools:${PATH}"

VERSION_NAME="${SADATV_VERSION:-0.1.2}"
OUT_DIR="${ROOT_DIR}/build"
KEYSTORE_PATH="${ROOT_DIR}/Vendor/sadatv-release.keystore"
KEY_ALIAS="sadatv"
KEY_PASS_FILE="${ROOT_DIR}/Vendor/sadatv-release.pass"

mkdir -p "${ROOT_DIR}/Vendor" "${OUT_DIR}"

echo "==> [1/5] Building Rust tivi-core for arm64-v8a + UniFFI bindings..."
bash "${ROOT_DIR}/tools/build-rust-android.sh"

echo "==> [2/5] Preparing local gitignored release signing keystore..."
if [[ ! -f "${KEY_PASS_FILE}" ]]; then
    umask 077
    python3 -c 'import secrets; print(secrets.token_hex(24))' > "${KEY_PASS_FILE}"
fi
KEYSTORE_PASS="$(cat "${KEY_PASS_FILE}")"
export KEYSTORE_PASS

if [[ ! -f "${KEYSTORE_PATH}" ]]; then
    "${JAVA_HOME}/bin/keytool" -genkeypair -v \
        -keystore "${KEYSTORE_PATH}" \
        -storetype PKCS12 \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -alias "${KEY_ALIAS}" \
        -storepass "${KEYSTORE_PASS}" \
        -keypass "${KEYSTORE_PASS}" \
        -dname "CN=SadaTV FOSS, O=SadaTV, C=CA" >/dev/null 2>&1
fi

echo "==> [3/5] Building Android release APK..."
GRADLE_ARGS=(:app:assembleRelease -q)
if [[ "${GRADLE_OFFLINE:-0}" == "1" ]]; then
    GRADLE_ARGS+=(--offline)
fi
bash "${ROOT_DIR}/tools/gradle.sh" "${GRADLE_ARGS[@]}"

UNSIGNED_APK="${ROOT_DIR}/android/app/build/outputs/apk/release/app-release-unsigned.apk"
if [[ ! -f "${UNSIGNED_APK}" ]]; then
    UNSIGNED_APK="${ROOT_DIR}/android/app/build/outputs/apk/release/app-release.apk"
fi
if [[ ! -f "${UNSIGNED_APK}" ]]; then
    echo "Release APK output not found under android/app/build/outputs/apk/release/" >&2
    exit 1
fi

ALIGNED_APK="${OUT_DIR}/SadaTV-${VERSION_NAME}-arm64-v8a-aligned.apk"
FINAL_APK="${OUT_DIR}/SadaTV-${VERSION_NAME}-arm64-v8a.apk"

echo "==> [4/5] Running zipalign (16 KiB page alignment) and apksigner..."
rm -f "${ALIGNED_APK}" "${FINAL_APK}" "${FINAL_APK}.idsig" "${FINAL_APK}.sha256"
zipalign -p -f -v 4 "${UNSIGNED_APK}" "${ALIGNED_APK}" >/dev/null

apksigner sign \
    --ks "${KEYSTORE_PATH}" \
    --ks-key-alias "${KEY_ALIAS}" \
    --ks-pass "env:KEYSTORE_PASS" \
    --key-pass "env:KEYSTORE_PASS" \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --out "${FINAL_APK}" \
    "${ALIGNED_APK}"

rm -f "${ALIGNED_APK}" "${FINAL_APK}.idsig"
apksigner verify --verbose "${FINAL_APK}" >/dev/null

(cd "${OUT_DIR}" && sha256sum "$(basename "${FINAL_APK}")" > "$(basename "${FINAL_APK}").sha256")

echo "==> [5/5] Verifying final APK with tools/verify_apk.py..."
python3 "${ROOT_DIR}/tools/verify_apk.py" "${FINAL_APK}" --verify-signature

echo ""
echo "Signed release APK ready:"
echo "  APK:    ${FINAL_APK}"
echo "  SHA256: $(cat "${FINAL_APK}.sha256")"
