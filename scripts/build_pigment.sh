#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Builds libreverie_pigment.so for arm64. Needs only the Android NDK.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

CXX=""
for ndk in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_ROOT:-}" "${ANDROID_NDK_LATEST_HOME:-}" \
           "${ANDROID_HOME:-/nonexistent}"/ndk/*; do
	candidate="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android23-clang++"
	if [ -n "$ndk" ] && [ -x "$candidate" ]; then CXX="$candidate"; break; fi
done
if [ -z "$CXX" ]; then
	echo "ERROR: Android NDK not found, cannot build libreverie_pigment.so" >&2
	exit 1
fi

OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$OUT"
"$CXX" -std=c++17 -O3 -shared -fPIC -fvisibility=hidden -static-libstdc++ \
	-Wl,-z,max-page-size=16384 -Wl,--no-undefined \
	"$ROOT/native/pigment/pigment_hook.cpp" -o "$OUT/libreverie_pigment.so" -llog -ldl
echo "Built $OUT/libreverie_pigment.so"
