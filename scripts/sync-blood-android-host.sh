#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BLOOD_REF="${BLOOD_REF:-v0.0.28}"
RAW_BASE="https://raw.githubusercontent.com/anomalyco/blood/${BLOOD_REF}"

fetch() {
  local src="$1"
  local dst="$2"
  mkdir -p "$(dirname "$dst")"
  curl -fsSL "${RAW_BASE}/${src}" -o "$dst"
  test -s "$dst"
}

echo "Syncing Blood ${BLOOD_REF} Android host files into ${REPO_ROOT}..."

# Root UI ABI headers required by native_activity.c / vulkan_android.c
for f in ui_host_abi.h ui_host_abi_gen.h ui_clips.h ui_icons.h ui_ime.h; do
  fetch "pkg/ui/${f}" "${REPO_ROOT}/android_app/${f}"
done
fetch "pkg/ui/mac/ui_types.h" "${REPO_ROOT}/android_app/mac/ui_types.h"
fetch "pkg/ui/android/AndroidApp.h" "${REPO_ROOT}/android_app/android/AndroidApp.h"

# Host C23 sources & headers (omitting bootstrap_android.c, tests, stubs, shaders/)
for f in \
  a11y_announce.h \
  android_renderer.h \
  font_assets.h \
  image_store.h \
  native_activity.c \
  shaders_card_spv.h \
  shaders_spv.h \
  shaders_text_spv.h \
  text_android.c \
  text_android.h \
  text_atlas_android.c \
  text_atlas_android.h \
  view_jni.inc \
  vulkan_android.c \
  vulkan_android.h \
  vulkan_text_android.c \
  vulkan_text_android.h; do
  fetch "pkg/ui/android/host/${f}" "${REPO_ROOT}/android_app/android/host/${f}"
done

# Java BloodView host classes
for f in BloodView.java BloodEditor.java BloodAccessibility.java; do
  fetch "pkg/ui/android/java/org/bloodlang/ui/${f}" "${REPO_ROOT}/android/java/org/bloodlang/ui/${f}"
done

# Bump ANDROID_IMAGE_BYTES from 16 MiB to 48 MiB so gallery thumbnails, full-res photo,
# and live editor preview fit comfortably inside the Vulkan image pool with LRU eviction.
sed -i 's/#define ANDROID_IMAGE_BYTES (16u \* 1024u \* 1024u)/#define ANDROID_IMAGE_BYTES (48u * 1024u * 1024u)/' \
  "${REPO_ROOT}/android_app/android/host/image_store.h"
grep -q 'ANDROID_IMAGE_BYTES (48u \* 1024u \* 1024u)' "${REPO_ROOT}/android_app/android/host/image_store.h"

echo "Done syncing Blood ${BLOOD_REF} Android host files."
