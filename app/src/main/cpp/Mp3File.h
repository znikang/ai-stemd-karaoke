#pragma once
// WAV -> MP3 (LAME, CBR) for storing songs compressed: the phone keeps only MP3s.
#include <string>

namespace karaoke {
// 16-bit WAV at [wavPath] -> [mp3Path] (atomically: tmp + rename). "" or an error message.
std::string encodeMp3File(const std::string& wavPath, const std::string& mp3Path, int kbps);
}  // namespace karaoke
