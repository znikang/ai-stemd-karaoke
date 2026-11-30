#!/usr/bin/env bash
# Builds the debug APK on your own computer.
#   git clone https://github.com/znikang/ai-stemd-karaoke && cd ai-stemd-karaoke && ./build_local.sh
# Downloads the separation model into app/src/main/assets, then the Gradle
# wrapper (Gradle 8.11.1, downloaded on first run) on JDK 17 or 21.
# Installs to a USB-connected phone with --install.
set -euo pipefail
cd "$(dirname "$0")"
# htdemucs (ONNX, split in parts) from StemDJ's release, packaged in the APK.
A=app/src/main/assets
mkdir -p "$A"
REL=https://github.com/znikang/ai-stemdj/releases/download/models
get() { [ -s "$A/$1" ] || { echo "下載 $1"; curl -fL --retry 3 -o "$A/$1" "$2"; }; }
get htdemucs_parts.txt "$REL/htdemucs_parts.txt"
get tiny_npu_check.onnx "$REL/tiny_npu_check.onnx"   # "is the NPU reachable?" check
for p in $(grep '^part ' "$A/htdemucs_parts.txt" | cut -d' ' -f2); do get "$p" "$REL/$p"; done

export ANDROID_HOME=${ANDROID_HOME:-$HOME/Library/Android/sdk}
[ -f local.properties ] || echo "sdk.dir=$ANDROID_HOME" > local.properties

# Gradle 8.11 + AGP 8.7 need JDK 17 or 21 (JDK 24+ fails, e.g. "A restricted
# method in java.lang.System has been called"). Pick one if JAVA_HOME isn't.
jdk_major() { "$1/bin/java" -version 2>&1 | head -1 | sed -E 's/.*version "([0-9]+).*/\1/'; }
ok_jdk() { [ -x "$1/bin/java" ] && case "$(jdk_major "$1")" in 17|21) return 0;; esac; return 1; }
if [ -z "${JAVA_HOME:-}" ] || ! ok_jdk "$JAVA_HOME"; then
  JAVA_HOME=""
  for c in "$(/usr/libexec/java_home -v 17 2>/dev/null)" "$(/usr/libexec/java_home -v 21 2>/dev/null)" \
           "/Applications/Android Studio.app/Contents/jbr/Contents/Home"; do
    if [ -n "$c" ] && ok_jdk "$c"; then JAVA_HOME="$c"; break; fi
  done
  if [ -z "$JAVA_HOME" ]; then
    echo "需要 JDK 17 或 21（找不到）。安裝：brew install --cask temurin@17 ，再執行一次。"
    exit 1
  fi
  export JAVA_HOME
fi
echo "JDK：$JAVA_HOME"
./gradlew assembleDebug
APK=app/build/outputs/apk/debug/app-debug.apk
echo "完成：$APK"
if [ "${1:-}" = "--install" ]; then "$ANDROID_HOME/platform-tools/adb" install -r "$APK"; fi
