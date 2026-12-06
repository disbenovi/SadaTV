# Spec: `android-toolchain`

## Objective
Provide a zero-sudo, deterministic Linux (`x86_64`) build, test, and packaging pipeline inside the repository root that compiles the Rust `tivi-core` crate to `arm64-v8a` (`aarch64-linux-android`), generates Kotlin UniFFI bindings, builds the Jetpack Compose + Media3 Android application, and outputs a signed release APK ready for installation on Android 12+ (`arm64-v8a`) devices.

## Tech Stack
- **Rust**: Stable toolchain (`~/.cargo/bin`), target `aarch64-linux-android`, `cargo-ndk 3.5.x`, `uniffi 0.28.x`
- **JDK**: Eclipse Temurin OpenJDK `21.0.x` (`linux-x64`, pinned SHA-256 under gitignored `Vendor/jdk-21/`)
- **Android SDK / NDK**: Command-line tools latest (`platforms;android-36`, `build-tools;36.0.0`, `ndk;27.2.12479018` under gitignored `Vendor/android-sdk/`)
- **Build System**: Gradle `8.11.1` Wrapper (`android/gradlew`), Android Gradle Plugin `8.8.x`, Kotlin `2.1.x` + Compose Compiler plugin
- **Device Deployment**: `adb` (`android-platform-tools`)

## Commands
```bash
# Bootstrap pinned JDK 21 + Android SDK 36 + NDK r27 + rustup target (idempotent, zero sudo)
bash tools/bootstrap-android.sh

# Build Rust arm64-v8a cdylib + generate Kotlin UniFFI bindings
bash tools/build-rust-android.sh

# Run JVM unit tests + Lint on Android module
bash tools/gradle.sh testDebugUnitTest lintDebug

# Build signed arm64-v8a release APK + SHA-256 manifest
bash tools/build-apk.sh
```

## Project Structure
```text
tools/
  bootstrap-android.sh   → Downloads & SHA-256-verifies JDK 21, cmdline-tools, SDK 36, NDK r27 into Vendor/
  build-rust-android.sh  → Compiles crates/tivi-core for aarch64-linux-android & emits Kotlin bindings
  gradle.sh              → Runs android/gradlew honoring pre-set JAVA_HOME / ANDROID_HOME or Vendor/ fallbacks
  build-apk.sh           → Full release build + local signing + APK verification (zipalign/apksigner/ABI check)
  verify_apk.py          → Python stdlib validator asserting arm64-v8a .so presence & zero artifact leaks
Vendor/                  → Gitignored local toolchain & signing keystore
android/                 → Gradle root project for Android app & modules
```

## Code Style
Shell scripts must be `set -euo pipefail`, idempotent, avoid `sudo`, verify SHA-256 digests before extracting archives, honor CI-provided `JAVA_HOME`/`ANDROID_HOME`/`ANDROID_NDK_HOME`, and never print secrets or keystore passwords:
```bash
#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-${ROOT_DIR}/Vendor/jdk-21}"
export ANDROID_HOME="${ANDROID_HOME:-${ROOT_DIR}/Vendor/android-sdk}"
export PATH="${HOME}/.cargo/bin:${JAVA_HOME}/bin:${ANDROID_HOME}/cmdline-tools/latest/bin:${PATH}"
```

## Testing Strategy
- **Validator unit tests**: `python3 -m unittest discover -s tools -p 'test_*.py'` tests `verify_apk.py` and `.gitignore` leak guards.
- **Toolchain smoke check**: `bash tools/bootstrap-android.sh --check` verifies exact `javac`, `sdkmanager`, `ndk`, and `rustup` target availability.
- **APK artifact check**: `python3 tools/verify_apk.py build/SadaTV-0.1.2-arm64-v8a.apk --verify-signature` verifies `lib/arm64-v8a/libtivi_core.so`, valid v2/v3 APK signature, `minSdk 31`, `targetSdk 36`, and absence of debug/excluded files.

## Boundaries
- **Always do**: Pin archive URLs and verify SHA-256 checksums; keep `Vendor/`, `reference/`, `*.keystore`, `*.jks`, and `*.pass` gitignored; restrict native ABI splits to `arm64-v8a` (16 KiB page-size aligned).
- **Ask first**: Modifying system-wide files outside the repository root or `~/.cargo`, changing `applicationId` (`app.navi.sadatv`), or rotating the release signing identity (which affects in-place upgrades via Obtainium or `adb install`).
- **Never do**: Commit `.apk`, `.xapk`, `.so`, `Vendor/`, `.keystore`, `.jks`, or `.pass` files to git; invoke `sudo`; disable TLS verification on downloads.

## Success Criteria
1. `bash tools/bootstrap-android.sh` succeeds from a clean `Vendor/` directory without `sudo`.
2. `bash tools/build-rust-android.sh` produces `libtivi_core.so` (`ELF 64-bit LSB shared object, ARM aarch64`, 16 KiB aligned) and generated `uniffi` Kotlin bindings.
3. `bash tools/build-apk.sh` produces a signed `build/SadaTV-0.1.2-arm64-v8a.apk` passing `apksigner verify` and `python3 tools/verify_apk.py`.
4. `git status --ignored` confirms `Vendor/`, `reference/`, `build/`, `*.jks`, `*.keystore`, and `*.pass` are ignored.

## Open Questions
- None.
