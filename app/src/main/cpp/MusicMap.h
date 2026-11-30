#pragma once
// What the stage background moves to (Background.kt / MusicMap.kt), worked
// out once per song and saved next to it as music.map:
//
//   - the beat grid (BeatTracker on the drums stem) and the bar start
//   - per 20 ms: drums, bass, other, vocals levels and drum hits (0..1)
//   - where the song changes (verse -> chorus ...): bar starts where the mix
//     of the stems changes most, at least 15 s apart, at most ~60 s apart
//
// From the separated stems when there are any; otherwise from one mix
// (the original before separation), split into bands.
#include <string>

namespace karaoke {

struct MusicMapInput {
    // Separated stems (16-bit WAV as Separator writes them). All three of
    // drums/bass/other, or none.
    std::string drums, bass, other, vocals;
    // Used when there are no drums/bass/other: the instrumental or the original.
    std::string mix;
};

// Writes outPath (atomically: tmp + rename). Returns "" or an error message.
std::string buildMusicMap(const MusicMapInput& in, const std::string& outPath);

// File layout (little-endian), version 1:
//   "KMAP" u8 version, u8 flags (1 = from drums/bass/other stems, 2 = with the vocals stem), u8 channels (5), u8 hopMs (20)
//   f32 bpm, i32 downbeat, i32 nBeats, f32 beats[nBeats]
//   i32 nSwitches, f32 switches[nSwitches]
//   i32 nFrames, u8 levels[nFrames * channels]  (drums, bass, other, vocals, hits; 0..255)
constexpr int kMapChannels = 5;
constexpr int kMapHopMs = 20;

}  // namespace karaoke
