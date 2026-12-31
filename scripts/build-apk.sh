#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
BUILD_TOOLS="${ANDROID_HOME}/build-tools/36.0.0"
PLATFORM_JAR="${ANDROID_HOME}/platforms/android-36/android.jar"
AAPT2="${BUILD_TOOLS}/aapt2"
D8="${BUILD_TOOLS}/d8"
ZIPALIGN="${BUILD_TOOLS}/zipalign"
APKSIGNER="${BUILD_TOOLS}/apksigner"

BUILD_DIR="${REPO_ROOT}/build"
STAGE_DIR="${BUILD_DIR}/stage"
GEN_DIR="${BUILD_DIR}/gen"
CLS_DIR="${BUILD_DIR}/classes"
DEX_DIR="${BUILD_DIR}/dex"
SO_OUT="${STAGE_DIR}/lib/arm64-v8a/libbloodframe.so"
APK_UNALIGNED="${BUILD_DIR}/bloodframe-unaligned.apk"
APK_ALIGNED="${BUILD_DIR}/bloodframe-aligned.apk"
APK_FINAL="${BUILD_DIR}/bloodframe-debug.apk"
KEYSTORE="${HOME}/.android/debug.keystore"

export PATH="${HOME}/.blood/bin:${PATH}"

rm -rf "${BUILD_DIR}"
mkdir -p "${STAGE_DIR}/lib/arm64-v8a" "${GEN_DIR}" "${CLS_DIR}" "${DEX_DIR}"

echo "[1/7] Building libbloodframe.so (android-arm64)..."
(
  cd "${REPO_ROOT}"
  blood build bloodframe_android --emit cdylib --target android-arm64 -o "${SO_OUT}"
)

echo "[2/7] Compiling and linking Android resources (aapt2)..."
"${AAPT2}" compile --dir "${REPO_ROOT}/android/res" -o "${BUILD_DIR}/res.zip"
"${AAPT2}" link \
  -I "${PLATFORM_JAR}" \
  --manifest "${REPO_ROOT}/android/AndroidManifest.xml" \
  --java "${GEN_DIR}" \
  --min-sdk-version 28 \
  --target-sdk-version 35 \
  -o "${APK_UNALIGNED}" \
  "${BUILD_DIR}/res.zip"

echo "[3/7] Compiling Java sources (javac --release 11)..."
mapfile -t JAVA_FILES < <(find "${REPO_ROOT}/android/java" "${GEN_DIR}" -name '*.java' | sort)
javac --release 11 -cp "${PLATFORM_JAR}" -d "${CLS_DIR}" "${JAVA_FILES[@]}"

echo "[4/7] Dexing classes (d8)..."
mapfile -t CLASS_FILES < <(find "${CLS_DIR}" -name '*.class' | sort)
"${D8}" --min-api 28 --lib "${PLATFORM_JAR}" --output "${DEX_DIR}" "${CLASS_FILES[@]}"

echo "[5/7] Packaging classes.dex and uncompressed libbloodframe.so..."
(
  cd "${DEX_DIR}"
  zip -q -u "${APK_UNALIGNED}" classes.dex
)
(
  cd "${STAGE_DIR}"
  zip -q -0 -u "${APK_UNALIGNED}" lib/arm64-v8a/libbloodframe.so
)

echo "[6/7] Aligning APK to 16 KiB page boundary (zipalign -P 16)..."
"${ZIPALIGN}" -P 16 -f 4 "${APK_UNALIGNED}" "${APK_ALIGNED}"

echo "[7/7] Signing APK (apksigner)..."
if [ ! -f "${KEYSTORE}" ]; then
  mkdir -p "${HOME}/.android"
  keytool -genkeypair -v -keystore "${KEYSTORE}" -storepass android \
    -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
"${APKSIGNER}" sign \
  --ks "${KEYSTORE}" --ks-pass pass:android \
  --key-pass pass:android --ks-key-alias androiddebugkey \
  --out "${APK_FINAL}" "${APK_ALIGNED}"

echo "=== VERIFICATION ==="
"${ZIPALIGN}" -c -P 16 4 "${APK_FINAL}"
"${APKSIGNER}" verify "${APK_FINAL}"
"${AAPT2}" dump badging "${APK_FINAL}" | head -n 12
echo "=== ARTIFACT SIZES ==="
ls -lh "${SO_OUT}" "${DEX_DIR}/classes.dex" "${APK_FINAL}"
