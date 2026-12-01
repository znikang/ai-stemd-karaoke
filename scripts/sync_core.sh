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
# whisper.cpp bridge (word-timed lyrics), JNI names for our NativeBridge.
sed 's/Java_com_example_stemdj_NativeBridge_/Java_com_znikang_karaoke_NativeBridge_/' \
  "$SRC/app/src/main/cpp/whisper_jni.cpp" > app/src/main/cpp/whisper_jni.cpp
# Kotlin shared as-is, with the package renamed.
KT=app/src/main/java/com/znikang/karaoke
# Lyrics: LRCLIB, LRC parsing, Whisper alignment (lyrics.json lives in files/songs/<key>).
# MacClient: StemDJ for Mac (pairing, its library, upload -> separate -> download).
# AacFile: WAV -> AAC .m4a (songs are kept compressed).
for f in AudioDecoder Lyrics LyricsAligner PhoneLyrics MacClient AacFile; do
  sed -e 's/^package com.example.stemdj$/package com.znikang.karaoke/' \
      -e 's/File(context.filesDir, "stems")/File(context.filesDir, "songs")/' \
      "$SRC/app/src/main/java/com/example/stemdj/$f.kt" > "$KT/$f.kt"
done
echo "$(git -C "$SRC" rev-parse --short HEAD 2>/dev/null || echo ?)" > "$DST/SYNCED_FROM"
echo "core synced from $SRC ($(cat "$DST/SYNCED_FROM"))"
