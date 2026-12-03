#include "MusicMap.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <vector>

#include "BeatTracker.h"
#include "WavIO.h"

namespace karaoke {
namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kHop = kMapHopMs / 1000.0;

bool readMono(const PcmRef& m, std::vector<float>& mono, double& sr) {
    mono.resize(static_cast<size_t>(m.frames));
    for (int64_t i = 0; i < m.frames; ++i)
        mono[static_cast<size_t>(i)] = (m.data[2 * i] + m.data[2 * i + 1]) * (0.5f / 32768.0f);
    sr = m.rate;
    return true;
}

// From memory when given, else the WAV file.
bool readMono(const std::string& path, const PcmRef& m, std::vector<float>& mono, double& sr, std::string* err) {
    if (!m.empty()) return readMono(m, mono, sr);
    if (path.empty()) {
        if (err) *err = "沒有音檔";
        return false;
    }
    std::vector<int16_t> pcm;
    int64_t frames = 0;
    if (!stemdj::readWavAsInt16Stereo(path, pcm, frames, sr, err)) return false;
    mono.resize(static_cast<size_t>(frames));
    for (int64_t i = 0; i < frames; ++i)
        mono[static_cast<size_t>(i)] = (pcm[2 * i] + pcm[2 * i + 1]) * (0.5f / 32768.0f);
    return true;
}

// RBJ biquad, run in place.
struct Biquad {
    double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
    static Biquad make(bool highPass, double hz, double sr) {
        const double w = 2 * kPi * hz / sr, c = std::cos(w), al = std::sin(w) / (2 * 0.7071);
        Biquad q;
        const double a0 = 1 + al;
        if (highPass) {
            q.b0 = (1 + c) / 2 / a0; q.b1 = -(1 + c) / a0; q.b2 = (1 + c) / 2 / a0;
        } else {
            q.b0 = (1 - c) / 2 / a0; q.b1 = (1 - c) / a0; q.b2 = (1 - c) / 2 / a0;
        }
        q.a1 = -2 * c / a0;
        q.a2 = (1 - al) / a0;
        return q;
    }
    std::vector<float> run(const std::vector<float>& x) const {
        std::vector<float> y(x.size());
        double x1 = 0, x2 = 0, y1 = 0, y2 = 0;
        for (size_t i = 0; i < x.size(); ++i) {
            const double v = b0 * x[i] + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1; x1 = x[i]; y2 = y1; y1 = v;
            y[i] = static_cast<float>(v);
        }
        return y;
    }
};

// RMS per hop.
std::vector<float> rms(const std::vector<float>& x, double sr, size_t frames) {
    const size_t hop = std::max<size_t>(1, static_cast<size_t>(std::lround(sr * kHop)));
    std::vector<float> r(frames, 0.0f);
    for (size_t k = 0; k < frames; ++k) {
        const size_t a = k * hop, b = std::min(x.size(), a + hop);
        if (a >= b) break;
        double acc = 0;
        for (size_t i = a; i < b; ++i) acc += double(x[i]) * x[i];
        r[k] = static_cast<float>(std::sqrt(acc / double(b - a)));
    }
    return r;
}

float percentile(std::vector<float> v, double q) {
    if (v.empty()) return 0;
    const size_t i = std::min(v.size() - 1, static_cast<size_t>(v.size() * q));
    std::nth_element(v.begin(), v.begin() + static_cast<long>(i), v.end());
    return v[i];
}

// RMS -> 0..1 on a dB scale: the song's loud parts (P95) = 1, 18 dB below = 0.
// A stem that is nearly silent all song (−50 dBFS) stays at 0.
std::vector<float> toLevel(const std::vector<float>& r) {
    const float loud = percentile(r, 0.95);
    std::vector<float> v(r.size(), 0.0f);
    if (loud < 0.003f) return v;
    for (size_t k = 0; k < r.size(); ++k) {
        const double db = 20 * std::log10(std::max(1e-6f, r[k]) / loud);
        v[k] = static_cast<float>(std::clamp((db + 18.0) / 18.0, 0.0, 1.0));
    }
    return v;
}

// Instant attack, exponential release (seconds) — reads as a light following the hits.
void release(std::vector<float>& v, double seconds) {
    const float keep = static_cast<float>(std::exp(-kHop / seconds));
    float e = 0;
    for (float& x : v) x = e = std::max(x, e * keep);
}

// Drum hits: how far the drums jump above the last 40 ms, normalised by the song's strong hits.
std::vector<float> hits(const std::vector<float>& drums) {
    std::vector<float> d(drums.size(), 0.0f), pos;
    for (size_t k = 2; k < drums.size(); ++k) {
        d[k] = std::max(0.0f, drums[k] - std::max(drums[k - 1], drums[k - 2]));
        if (d[k] > 0.02f) pos.push_back(d[k]);
    }
    const float strong = std::max(0.08f, percentile(pos, 0.9));
    for (float& x : d) x = std::min(1.0f, x / strong);
    return d;
}

// Bar starts where the stems' mix changes most (sections), 15..~60 s apart.
std::vector<float> sectionSwitches(const stemdj::BeatInfo& bi, const std::vector<std::vector<float>>& lv, double songSec) {
    std::vector<float> out;
    const auto& b = bi.beats;
    if (b.size() < 32) return out;
    std::vector<double> barStart;
    for (size_t i = static_cast<size_t>(bi.downbeat); i < b.size(); i += 4) barStart.push_back(b[i]);
    const size_t bars = barStart.size();
    if (bars < 12) return out;
    const size_t frames = lv[0].size();
    // Mean of drums, bass, other, vocals per bar.
    std::vector<std::array<double, 4>> m(bars);
    for (size_t j = 0; j < bars; ++j) {
        const double t0 = barStart[j], t1 = j + 1 < bars ? barStart[j + 1] : t0 + (barStart[j] - barStart[j - 1]);
        const size_t a = std::min(frames, static_cast<size_t>(t0 / kHop)), e = std::min(frames, static_cast<size_t>(t1 / kHop));
        for (int c = 0; c < 4; ++c) {
            double s = 0;
            for (size_t k = a; k < e; ++k) s += lv[static_cast<size_t>(c)][k];
            m[j][static_cast<size_t>(c)] = e > a ? s / double(e - a) : 0;
        }
    }
    // Novelty at each bar start: 4 bars before vs 4 bars after. Phrase starts (every 4 / 2 bars) count more.
    std::vector<double> score(bars, 0.0);
    for (size_t j = 4; j + 4 <= bars; ++j) {
        double diff = 0, total = 0;
        for (size_t c = 0; c < 4; ++c) {
            double before = 0, after = 0;
            for (size_t q = 0; q < 4; ++q) { before += m[j - 1 - q][c]; after += m[j + q][c]; }
            diff += std::abs(after - before) / 4;
            total += (after - before) / 4;
        }
        score[j] = (diff + 0.5 * std::abs(total)) * (j % 4 == 0 ? 1.3 : j % 2 == 0 ? 1.15 : 1.0);
    }
    constexpr double kMinGap = 15, kMaxGap = 60, kThreshold = 0.35;
    std::vector<size_t> order(bars);
    for (size_t j = 0; j < bars; ++j) order[j] = j;
    std::sort(order.begin(), order.end(), [&](size_t x, size_t y) { return score[x] > score[y]; });
    std::vector<double> picked;
    auto farFrom = [&](double t, const std::vector<double>& ts) {
        if (t < 8 || t > songSec - 8) return false;
        for (double u : ts) if (std::abs(u - t) < kMinGap) return false;
        return true;
    };
    for (size_t j : order) {
        if (score[j] < kThreshold) break;
        if (farFrom(barStart[j], picked)) picked.push_back(barStart[j]);
    }
    // Long stretches without a change: the best bar start in the middle part, until no gap is over kMaxGap.
    for (int guard = 0; guard < 64; ++guard) {
        std::vector<double> edges = picked;
        edges.push_back(0);
        edges.push_back(songSec);
        std::sort(edges.begin(), edges.end());
        bool added = false;
        for (size_t g = 0; g + 1 < edges.size() && !added; ++g) {
            if (edges[g + 1] - edges[g] <= kMaxGap) continue;
            size_t best = bars;
            for (size_t j = 0; j < bars; ++j) {
                const double t = barStart[j];
                if (t - edges[g] < kMinGap || edges[g + 1] - t < kMinGap) continue;
                if (best == bars || score[j] > score[best] ||
                    (score[j] == score[best] && std::abs(t - (edges[g] + edges[g + 1]) / 2) <
                                                    std::abs(barStart[best] - (edges[g] + edges[g + 1]) / 2)))
                    best = j;
            }
            if (best != bars) { picked.push_back(barStart[best]); added = true; }
        }
        if (!added) break;
    }
    std::sort(picked.begin(), picked.end());
    for (double t : picked) out.push_back(static_cast<float>(t));
    return out;
}

template <typename T> void put(std::vector<uint8_t>& o, T v) {
    const auto* p = reinterpret_cast<const uint8_t*>(&v);
    o.insert(o.end(), p, p + sizeof(T));
}

}  // namespace

std::string buildMusicMap(const MusicMapInput& in, const std::string& outPath) {
    const bool stems = (!in.drums.empty() || !in.drumsPcm.empty()) && (!in.bass.empty() || !in.bassPcm.empty()) &&
                       (!in.other.empty() || !in.otherPcm.empty());
    std::string err;
    double sr = 0;
    std::vector<float> mono;
    std::vector<std::vector<float>> lv(kMapChannels);  // drums, bass, other, vocals, hits
    std::vector<float> beatSource;                       // what BeatTracker listens to
    size_t frames = 0;

    if (stems) {
        // Drums first: its length sets the frame count, and it is what the beat tracker hears.
        if (!readMono(in.drums, in.drumsPcm, mono, sr, &err)) return "讀不了鼓: " + err;
        frames = static_cast<size_t>(mono.size() / std::max(1.0, sr * kHop));
        lv[0] = toLevel(rms(mono, sr, frames));
        beatSource = std::move(mono);
        double sr2 = 0;
        const std::string* others[] = {&in.bass, &in.other};
        const PcmRef* othersPcm[] = {&in.bassPcm, &in.otherPcm};
        for (int c = 0; c < 2; ++c) {
            if (!readMono(*others[c], *othersPcm[c], mono, sr2, &err)) return "讀不了分軌: " + err;
            lv[static_cast<size_t>(c + 1)] = toLevel(rms(mono, sr2, frames));
            // A song without much drums: track the beat on drums + bass + other.
            if (lv[0].empty() || percentile(lv[0], 0.9) < 0.2f)
                for (size_t i = 0; i < std::min(mono.size(), beatSource.size()); ++i) beatSource[i] += mono[i];
        }
    } else {
        if (in.mix.empty() && in.mixPcm.empty()) return "沒有音檔";
        if (!readMono(in.mix, in.mixPcm, mono, sr, &err)) return "讀不了音檔: " + err;
        frames = static_cast<size_t>(mono.size() / std::max(1.0, sr * kHop));
        // Bands of one mix: kick + bass < 150 Hz, hats/snare crack > 3 kHz, the rest in between.
        lv[1] = toLevel(rms(Biquad::make(false, 150, sr).run(mono), sr, frames));
        lv[0] = toLevel(rms(Biquad::make(true, 3000, sr).run(mono), sr, frames));
        lv[2] = toLevel(rms(Biquad::make(false, 3000, sr).run(Biquad::make(true, 250, sr).run(mono)), sr, frames));
        beatSource = std::move(mono);
    }
    if (frames < 50) return "太短";
    double srV = 0;
    const bool vocals = (!in.vocals.empty() || !in.vocalsPcm.empty()) && readMono(in.vocals, in.vocalsPcm, mono, srV, &err);
    if (vocals) lv[3] = toLevel(rms(mono, srV, frames));
    else lv[3].assign(frames, 0.0f);
    mono.clear();
    mono.shrink_to_fit();

    lv[4] = hits(lv[0]);
    const stemdj::BeatInfo bi = stemdj::trackBeats(beatSource.data(), static_cast<int64_t>(beatSource.size()), sr);
    beatSource.clear();
    beatSource.shrink_to_fit();
    const std::vector<float> switches = sectionSwitches(bi, lv, frames * kHop);

    // Smoothed for drawing: hits flash and fade fast, pads and voices glow longer.
    const double rel[kMapChannels] = {0.12, 0.2, 0.35, 0.3, 0.15};
    for (size_t c = 0; c < kMapChannels; ++c) {
        lv[c].resize(frames, 0.0f);
        release(lv[c], rel[c]);
    }

    std::vector<uint8_t> o;
    o.insert(o.end(), {'K', 'M', 'A', 'P', 1, static_cast<uint8_t>((stems ? 1 : 0) | (vocals ? 2 : 0)), kMapChannels, kMapHopMs});
    put<float>(o, static_cast<float>(bi.bpm));
    put<int32_t>(o, bi.downbeat);
    put<int32_t>(o, static_cast<int32_t>(bi.beats.size()));
    for (double t : bi.beats) put<float>(o, static_cast<float>(t));
    put<int32_t>(o, static_cast<int32_t>(switches.size()));
    for (float t : switches) put<float>(o, t);
    put<int32_t>(o, static_cast<int32_t>(frames));
    for (size_t k = 0; k < frames; ++k)
        for (size_t c = 0; c < kMapChannels; ++c) o.push_back(static_cast<uint8_t>(std::lround(lv[c][k] * 255)));

    const std::string tmp = outPath + ".tmp";
    FILE* f = std::fopen(tmp.c_str(), "wb");
    if (!f) return "寫不了 " + tmp;
    const bool ok = std::fwrite(o.data(), 1, o.size(), f) == o.size();
    if (std::fclose(f) != 0 || !ok || std::rename(tmp.c_str(), outPath.c_str()) != 0) {
        std::remove(tmp.c_str());
        return "寫不了 " + outPath;
    }
    return {};
}

}  // namespace karaoke
