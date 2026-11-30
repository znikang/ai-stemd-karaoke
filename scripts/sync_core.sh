#!/usr/bin/env bash
# Copies the shared C++ core (and the Oboe player) from StemDJ Android
# (../ai-stemdj by default, or the path given). Copied, not a submodule, so
# the two apps never have to build together. Commit the result.
set -euo pipefail
cd "$(dirname "$0")/.."
SRC="${1:-../ai-stemdj}"
DST=Core
mkdir -p "$DST/third_party"
for f in StemEngine BeatTracker Separator Resampler WavIO OnnxBackend; do
  cp "$SRC/Core/$f.h" "$SRC/Core/$f.cpp" "$DST/"
done
for t in signalsmith demucs_onnx; do
  rm -rf "$DST/third_party/$t" && cp -r "$SRC/Core/third_party/$t" "$DST/third_party/"
done
cp "$SRC/app/src/main/cpp/AudioPlayer.h" "$SRC/app/src/main/cpp/AudioPlayer.cpp" app/src/main/cpp/
# Kotlin shared as-is, with the package renamed.
KT=app/src/main/java/com/znikang/karaoke
for f in AudioDecoder; do
  sed 's/^package com.example.stemdj$/package com.znikang.karaoke/' "$SRC/app/src/main/java/com/example/stemdj/$f.kt" > "$KT/$f.kt"
done
echo "$(git -C "$SRC" rev-parse --short HEAD 2>/dev/null || echo ?)" > "$DST/SYNCED_FROM"
echo "core synced from $SRC ($(cat "$DST/SYNCED_FROM"))"
