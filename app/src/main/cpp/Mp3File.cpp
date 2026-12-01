#include "Mp3File.h"

#include <lame.h>

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <vector>

#include "WavIO.h"

namespace karaoke {

std::string encodeMp3File(const std::string& wavPath, const std::string& mp3Path, int kbps) {
    std::vector<int16_t> pcm;
    int64_t frames = 0;
    double sr = 0;
    std::string err;
    if (!stemdj::readWavAsInt16Stereo(wavPath, pcm, frames, sr, &err)) return "讀不了 " + wavPath + ": " + err;
    lame_t lame = lame_init();
    if (!lame) return "MP3 編碼器無法啟動";
    lame_set_in_samplerate(lame, static_cast<int>(sr + 0.5));
    lame_set_out_samplerate(lame, static_cast<int>(sr + 0.5));
    lame_set_num_channels(lame, 2);
    lame_set_brate(lame, kbps);
    lame_set_VBR(lame, vbr_off);
    lame_set_quality(lame, 3);  // near the best, about twice as fast as 0-2
    if (lame_init_params(lame) < 0) {
        lame_close(lame);
        return "MP3 參數錯誤";
    }
    const std::string tmp = mp3Path + ".part";
    FILE* f = std::fopen(tmp.c_str(), "wb");
    if (!f) {
        lame_close(lame);
        return "寫不了 " + tmp;
    }
    constexpr int kChunk = 8192;
    std::vector<unsigned char> out(static_cast<size_t>(1.25 * kChunk) + 7200);
    bool ok = true;
    for (int64_t pos = 0; pos < frames && ok; pos += kChunk) {
        const int n = static_cast<int>(std::min<int64_t>(kChunk, frames - pos));
        const int w = lame_encode_buffer_interleaved(lame, pcm.data() + 2 * pos, n, out.data(), static_cast<int>(out.size()));
        ok = w >= 0 && std::fwrite(out.data(), 1, static_cast<size_t>(w), f) == static_cast<size_t>(w);
    }
    if (ok) {
        const int w = lame_encode_flush(lame, out.data(), static_cast<int>(out.size()));
        ok = w >= 0 && std::fwrite(out.data(), 1, static_cast<size_t>(w), f) == static_cast<size_t>(w);
    }
    // Xing/LAME tag (encoder delay and padding, so decoders can trim them).
    if (ok) {
        std::vector<unsigned char> tag(2880);
        const size_t t = lame_get_lametag_frame(lame, tag.data(), tag.size());
        if (t > 0 && t <= tag.size() && std::fseek(f, 0, SEEK_SET) == 0) ok = std::fwrite(tag.data(), 1, t, f) == t;
    }
    lame_close(lame);
    if (std::fclose(f) != 0 || !ok || std::rename(tmp.c_str(), mp3Path.c_str()) != 0) {
        std::remove(tmp.c_str());
        return "寫不了 " + mp3Path;
    }
    return {};
}

}  // namespace karaoke
