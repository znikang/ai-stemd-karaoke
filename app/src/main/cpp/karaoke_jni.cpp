// JNI bridge for com.znikang.karaoke.NativeBridge.
// One deck of StemDJ's engine plays the song: stem 0 = accompaniment (or the
// original before separation), stem 1 = vocals once separated.
// Separation: htdemucs (ONNX Runtime: CPU, or a hybrid NPU/CPU plan found by
// the NPU test) -> 4 stems -> drums + bass + other mixed into
// instrumental.wav, vocals.wav kept. Separation and NPU probes run in their own
// processes (Qualcomm's FastRPC aborts the process when the DSP fails).
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <thread>
#include <vector>

#include "AudioPlayer.h"
#include "MusicMap.h"
#include "OnnxBackend.h"
#include "Pcm.h"
#include "Resampler.h"
#include "Separator.h"  // loadStemFiles, separateWavFile, separate
#include "WavIO.h"

using namespace stemdj;
using karaoke::P;
using karaoke::Pcm;

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "Karaoke", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "Karaoke", __VA_ARGS__)

namespace {

constexpr int kDeck = 0;

struct Native {
    AudioPlayer player;
    std::mutex controlMutex;  // loadTrack / collectGarbage (SPSC consumer side)
    std::mutex sepMutex;      // one separation at a time
    std::unique_ptr<OnnxBackend> onnx;
    std::string onnxPath;
    std::string onnxConfig;   // "" = CPU, else the QNN options + stemdj_* keys
    std::string cacheDir;     // compiled NPU graphs, probe log
    std::string qnnPluginPath;  // libonnxruntime_providers_qnn.so (arm64 builds only)
    std::atomic<bool> cancel{false};
    std::string lastError;    // separatePcm's, for lastError()
    Native() {
        player.engine()->setCrossfader(0.0f);  // deck A only
        player.engine()->setMasterGain(1.0f);
    }
};

Native* N(jlong h) { return reinterpret_cast<Native*>(h); }
Deck& D(jlong h) { return N(h)->player.engine()->deck(kDeck); }

std::string str(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string r(c);
    env->ReleaseStringUTFChars(s, c);
    return r;
}

int workerCores() {
    const int cores = static_cast<int>(std::thread::hardware_concurrency());
    return cores > 3 ? cores - 2 : 1;  // leave cores for audio and UI
}

// "k=v;k=v" -> pairs (QNN provider options chosen by the NPU test).
std::vector<std::pair<std::string, std::string>> parseOptions(const std::string& s) {
    std::vector<std::pair<std::string, std::string>> out;
    size_t pos = 0;
    while (pos < s.size()) {
        size_t end = s.find(';', pos);
        if (end == std::string::npos) end = s.size();
        const std::string item = s.substr(pos, end - pos);
        const size_t eq = item.find('=');
        if (eq != std::string::npos && eq > 0) out.emplace_back(item.substr(0, eq), item.substr(eq + 1));
        pos = end + 1;
    }
    return out;
}

// Our own keys out of the QNN options (same keys as StemDJ):
//   stemdj_npu_parts=4,5,6 -> parts on the NPU (the rest on the CPU; -1 = none)
//   stemdj_only_part=2     -> probe: compile just this part
void applyStemdjKeys(OnnxOptions& o, int* onlyPart) {
    std::vector<std::pair<std::string, std::string>> rest;
    for (auto& kv : o.qnnOptions) {
        if (kv.first == "stemdj_npu_parts") {
            size_t pos = 0;
            const std::string& v = kv.second;
            while (pos < v.size()) {
                size_t end = v.find(',', pos);
                if (end == std::string::npos) end = v.size();
                if (end > pos) o.npuParts.push_back(std::atoi(v.substr(pos, end - pos).c_str()));
                pos = end + 1;
            }
            if (o.npuParts.empty()) o.npuParts.push_back(-1);
        } else if (kv.first == "stemdj_only_part") {
            if (onlyPart) *onlyPart = std::atoi(kv.second.c_str());
        } else if (kv.first.rfind("stemdj_", 0) == 0) {
            // app-level keys: never pass them to QNN
        } else {
            rest.push_back(kv);
        }
    }
    o.qnnOptions = rest;
}

OnnxOptions npuOptions(Native* n, const std::string& config, int* onlyPart) {
    OnnxOptions o;
    o.intraOpThreads = workerCores();
    o.useNpu = true;
    o.qnnOptions = parseOptions(config);
    applyStemdjKeys(o, onlyPart);
    o.qnnPluginPath = n->qnnPluginPath;
    o.cacheDir = n->cacheDir;
    return o;
}

jstring jstr(JNIEnv* env, const std::string& s) { return s.empty() ? nullptr : env->NewStringUTF(s.c_str()); }

// drums + bass + other -> one stereo file (int16, saturating), the karaoke backing.
std::string mixStems(const std::vector<std::string>& in, const std::string& out) {
    std::vector<int32_t> sum;
    int64_t length = -1;
    double rate = 0;
    for (const auto& path : in) {
        std::vector<int16_t> pcm;
        int64_t frames = 0;
        double sr = 0;
        std::string err;
        if (!readWavAsInt16Stereo(path, pcm, frames, sr, &err)) return "讀不了 " + path + ": " + err;
        if (length < 0) {
            length = frames;
            rate = sr;
            sum.assign(static_cast<size_t>(frames) * 2, 0);
        }
        const size_t n = static_cast<size_t>(std::min(length, frames)) * 2;
        for (size_t i = 0; i < n; ++i) sum[i] += pcm[i];
    }
    if (length <= 0) return "沒有音訊";
    std::vector<int16_t> mix(sum.size());
    for (size_t i = 0; i < sum.size(); ++i) mix[i] = static_cast<int16_t>(std::clamp(sum[i], -32768, 32767));
    std::string err;
    if (!writeWav16Stereo(out, mix.data(), length, static_cast<int>(rate + 0.5), &err)) return "寫不了伴奏: " + err;
    return {};
}

}  // namespace

#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_znikang_karaoke_NativeBridge_##name

FN(jlong, create)(JNIEnv*, jobject) { return reinterpret_cast<jlong>(new Native()); }

FN(void, destroy)(JNIEnv*, jobject, jlong h) {
    Native* n = N(h);
    n->player.stop();
    delete n;
}

FN(jboolean, start)(JNIEnv*, jobject, jlong h) { return N(h)->player.start(); }
FN(void, stop)(JNIEnv*, jobject, jlong h) { N(h)->player.stop(); }

// Blocking file read. Returns null on success, else an error message.
FN(jstring, loadStems)(JNIEnv* env, jobject, jlong h, jobjectArray paths) {
    const int count = env->GetArrayLength(paths);
    std::vector<std::string> p(count);
    for (int i = 0; i < count; ++i) {
        auto js = static_cast<jstring>(env->GetObjectArrayElement(paths, i));
        p[i] = str(env, js);
        env->DeleteLocalRef(js);
    }
    std::string err;
    std::unique_ptr<TrackData> track;
    try {
        track = loadStemFiles(p.data(), count, &err);
    } catch (const std::bad_alloc&) {
        return env->NewStringUTF("記憶體不足");
    }
    if (!track) {
        LOGE("loadStems failed: %s", err.c_str());
        return env->NewStringUTF(err.empty() ? "load failed" : err.c_str());
    }
    LOGI("loaded %d stem(s), %lld frames @ %.0f Hz", track->numStems,
         static_cast<long long>(track->length), track->sampleRate);
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->controlMutex);
    n->player.engine()->deck(kDeck).loadTrack(std::move(track));
    return nullptr;
}

// The song from memory (Pcm handles: stem 0, stem 1...), no WAV in between. The Pcms are
// copied (the caller still reads them for the caches) and stay the caller's.
FN(jstring, loadStemsPcm)(JNIEnv* env, jobject, jlong h, jlongArray pcms) {
    const int count = std::clamp<int>(env->GetArrayLength(pcms), 1, kMaxStems);
    std::vector<jlong> hs(static_cast<size_t>(count));
    env->GetLongArrayRegion(pcms, 0, count, hs.data());
    auto track = std::make_unique<TrackData>();
    try {
        track->numStems = count;
        for (int s = 0; s < count; ++s) {
            Pcm* p = P(hs[static_cast<size_t>(s)]);
            if (!p || p->frames() < 2) return env->NewStringUTF("沒有聲音");
            if (s == 0) {
                track->sampleRate = p->rate;
                track->length = p->frames();
            } else {
                if (std::abs(p->rate - track->sampleRate) > 0.5) return env->NewStringUTF("分軌的取樣率不一樣");
                track->length = std::min(track->length, p->frames());
            }
            track->pcm[static_cast<size_t>(s)] = p->data;
        }
    } catch (const std::bad_alloc&) {
        return env->NewStringUTF("記憶體不足");
    }
    LOGI("loaded %d stem(s) from memory, %lld frames @ %.0f Hz", track->numStems,
         static_cast<long long>(track->length), track->sampleRate);
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->controlMutex);
    n->player.engine()->deck(kDeck).loadTrack(std::move(track));
    return nullptr;
}

FN(void, collectGarbage)(JNIEnv*, jobject, jlong h) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->controlMutex);
    n->player.engine()->collectGarbage();
}

FN(void, setPlaying)(JNIEnv*, jobject, jlong h, jboolean v) { D(h).setPlaying(v); }
FN(void, seek)(JNIEnv*, jobject, jlong h, jdouble s) { D(h).seekSeconds(s); }
FN(void, setStemGain)(JNIEnv*, jobject, jlong h, jint s, jfloat g) { D(h).setStemGain(s, g); }
FN(void, setStemMute)(JNIEnv*, jobject, jlong h, jint s, jboolean m) { D(h).setStemMute(s, m); }
// 升降 Key (semitones) and 速度 (rate, pitch kept): both through the stretcher.
FN(void, setTranspose)(JNIEnv*, jobject, jlong h, jfloat semis) { D(h).setTransposeSemitones(semis); }
FN(void, setTempo)(JNIEnv*, jobject, jlong h, jfloat rate) {
    D(h).setKeylock(rate != 1.0f);  // a faster / slower song keeps its key
    D(h).setRate(rate);
}
FN(void, setMasterGain)(JNIEnv*, jobject, jlong h, jfloat g) { N(h)->player.engine()->setMasterGain(g); }

// out = [positionSec, durationSec, playing (0/1), peak, loaded (0/1)]
FN(void, getState)(JNIEnv* env, jobject, jlong h, jfloatArray out) {
    Deck& d = D(h);
    // The position people hear: what was rendered minus the output latency
    // (Bluetooth speakers are 0.15-0.3 s behind), so lyrics and scoring follow the sound.
    const double latency = N(h)->player.outputLatency();
    double pos = d.positionSeconds();
    if (d.isPlaying()) pos = std::max(0.0, pos - latency);
    const jfloat v[6] = {static_cast<jfloat>(pos), static_cast<jfloat>(d.durationSeconds()),
                         d.isPlaying() ? 1.0f : 0.0f, d.peak(), d.isLoaded() ? 1.0f : 0.0f,
                         static_cast<jfloat>(latency)};
    env->SetFloatArrayRegion(out, 0, std::min<jsize>(6, env->GetArrayLength(out)), v);
}

// ------------------------------------------------------------------ separation

// Where compiled NPU graphs are cached, and where the QNN skel libraries live
// (the Hexagon DSP loads them via ADSP_LIBRARY_PATH). Call once per process.
FN(void, setPaths)(JNIEnv* env, jobject, jlong h, jstring cacheDir, jstring nativeLibDir) {
    Native* n = N(h);
    n->cacheDir = str(env, cacheDir);
    const std::string libDir = str(env, nativeLibDir);
    const std::string plugin = libDir + "/libonnxruntime_providers_qnn.so";
    if (FILE* f = std::fopen(plugin.c_str(), "rb")) {  // only packaged on arm64
        std::fclose(f);
        n->qnnPluginPath = plugin;
    }
    const std::string adsp = libDir + ";/system/lib/rfsa/adsp;/system/vendor/lib/rfsa/adsp;/dsp";
    setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);
}

// Loads htdemucs. npuConfig "" = CPU, else the plan saved by the NPU test.
// Returns null on success, else an error message.
FN(jstring, loadModel)(JNIEnv* env, jobject, jlong h, jstring path, jstring npuConfig) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->sepMutex);
    const std::string p = str(env, path);
    const std::string cfg = str(env, npuConfig);
    if (n->onnx && n->onnx->isLoaded() && n->onnxPath == p && n->onnxConfig == cfg) return nullptr;
    n->onnx.reset();
    OnnxOptions o;
    if (cfg.empty()) {
        o.intraOpThreads = workerCores();
    } else {
        o = npuOptions(n, cfg, nullptr);
        if (!n->cacheDir.empty()) o.logFile = n->cacheDir + "/ort_log.txt";
    }
    std::string err;
    try {
        auto b = std::make_unique<OnnxBackend>();
        const bool ok = b->load(p, o, &err);
        LOGI("loadModel[%s]:\n%s", cfg.empty() ? "cpu" : "npu", b->diagnostics().c_str());
        if (!ok) return env->NewStringUTF(("模型載入失敗: " + err).c_str());
        n->onnx = std::move(b);
        n->onnxPath = p;
        n->onnxConfig = cfg;
    } catch (const std::bad_alloc&) {
        return env->NewStringUTF("載入模型時記憶體不足");
    }
    return nullptr;
}

// True if the loaded model really runs (partly) on the NPU.
FN(jboolean, npuActive)(JNIEnv*, jobject, jlong h) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->sepMutex);
    return n->onnx && n->onnx->npuActive();
}

// NPU probe, in the isolated :npuprobe process. With stemdj_only_part=<i>:
// compiles (and caches) that part only. Otherwise loads the plan and separates
// 10 s of noise. First line: "RESULT npu=<0|1> load=<s> infer=<s>" or "RESULT error=...".
FN(jstring, probeNpu)(JNIEnv* env, jobject, jlong h, jstring modelPath, jstring config) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->sepMutex);
    int onlyPart = -1;
    OnnxOptions o = npuOptions(n, str(env, config), &onlyPart);
    o.useContextCache = true;
    if (!n->cacheDir.empty()) o.logFile = n->cacheDir + "/probe_log.txt";
    if (onlyPart >= 0) {
        std::string r = OnnxBackend::probePart(str(env, modelPath), onlyPart, o);
        LOGI("probePart: %s", r.substr(0, r.find('\n')).c_str());
        return env->NewStringUTF(r.c_str());
    }
    std::string out;
    try {
        OnnxBackend b;
        std::string err;
        const auto t0 = std::chrono::steady_clock::now();
        const bool ok = b.load(str(env, modelPath), o, &err);
        const double loadS = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        if (!ok) {
            out = "RESULT error=" + err + "\n";
        } else {
            const int64_t len = 441000;  // 10 s at 44.1 kHz
            std::vector<float> L(len), R(len), res(static_cast<size_t>(b.numStems()) * 2 * len);
            uint32_t x = 12345;
            for (int64_t i = 0; i < len; ++i) {
                x = x * 1664525u + 1013904223u;
                L[i] = R[i] = (static_cast<float>(x >> 8) / 16777216.0f - 0.5f) * 0.2f;
            }
            const auto t1 = std::chrono::steady_clock::now();
            b.process(L.data(), R.data(), len, res.data(), nullptr);
            const double inferS = std::chrono::duration<double>(std::chrono::steady_clock::now() - t1).count();
            char buf[160];
            std::snprintf(buf, sizeof buf, "RESULT npu=%d load=%.1f infer=%.2f\n", b.npuActive() ? 1 : 0, loadS, inferS);
            out = buf;
        }
        out += b.diagnostics();
    } catch (const std::exception& e) {
        out = std::string("RESULT error=") + e.what() + "\n";
    }
    LOGI("probeNpu: %s", out.substr(0, out.find('\n')).c_str());
    return env->NewStringUTF(out.c_str());
}

// Tiny-model "is the NPU reachable at all?" check (isolated :npuprobe process).
FN(jstring, probeTiny)(JNIEnv* env, jobject, jlong h, jstring modelPath) {
    Native* n = N(h);
    OnnxOptions o;
    o.useNpu = true;
    o.qnnPluginPath = n->qnnPluginPath;
    if (!n->cacheDir.empty()) o.logFile = n->cacheDir + "/probe_log.txt";
    std::string out = OnnxBackend::probeTiny(str(env, modelPath), o);
    if (n->qnnPluginPath.empty()) out += "(no QNN plugin in this build/ABI)\n";
    return env->NewStringUTF(out.c_str());
}

// Blocking (background thread): inWav -> <outDir>/instrumental.wav + vocals.wav.
// Returns null on success, "cancelled", or an error message.
FN(jstring, separate)(JNIEnv* env, jobject, jlong h, jstring inWav, jstring outDir, jobject listener) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->sepMutex);
    n->cancel = false;
    if (!n->onnx || !n->onnx->isLoaded()) return env->NewStringUTF("model not loaded");
    const std::string out = str(env, outDir);
    const std::string tmp = out + "/.stems";
    mkdir(tmp.c_str(), 0755);

    jmethodID onProgress = nullptr;
    if (listener) onProgress = env->GetMethodID(env->GetObjectClass(listener), "onProgress", "(F)V");
    float lastSent = -1.0f;
    auto progress = [&](float p) {
        if (!onProgress || (p - lastSent < 0.002f && p < 1.0f)) return;  // throttle
        lastSent = p;
        env->CallVoidMethod(listener, onProgress, p);
        if (env->ExceptionCheck()) env->ExceptionClear();
    };

    SeparateOptions opt;
    opt.threads = 1;  // ORT already uses the worker cores inside each run
    const auto t0 = std::chrono::steady_clock::now();
    std::string err;
    try {
        err = separateWavFile(*n->onnx, str(env, inWav), tmp, opt, progress, &n->cancel);
    } catch (const Cancelled&) {
        err = "cancelled";
    } catch (const std::bad_alloc&) {
        err = "記憶體不足";
    } catch (const std::exception& e) {
        err = e.what();
    }
    if (err.empty()) {
        // What the background moves to, while the four stems are still here (not fatal).
        karaoke::MusicMapInput mi;
        mi.drums = tmp + "/drums.wav";
        mi.bass = tmp + "/bass.wav";
        mi.other = tmp + "/other.wav";
        mi.vocals = tmp + "/vocals.wav";
        try {
            const std::string me = karaoke::buildMusicMap(mi, out + "/music.map");
            if (!me.empty()) LOGE("music map: %s", me.c_str());
        } catch (const std::exception& e) {
            LOGE("music map: %s", e.what());
        }
        err = mixStems({tmp + "/drums.wav", tmp + "/bass.wav", tmp + "/other.wav"}, out + "/instrumental.wav");
        if (err.empty() && std::rename((tmp + "/vocals.wav").c_str(), (out + "/vocals.wav").c_str()) != 0)
            err = "寫不了人聲檔";
    }
    for (const char* f : {"drums", "bass", "other", "vocals"}) std::remove((tmp + "/" + f + ".wav").c_str());
    rmdir(tmp.c_str());
    const double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    LOGI("separate: %.1f s (%s)", secs, err.empty() ? "ok" : err.c_str());
    return jstr(env, err);
}

// Blocking (background thread): the song in memory -> [instrumental, vocals] as new Pcm
// handles (the caller frees them), music.map written into [outDir] from the four stems
// on the way. No WAV is written. Null on failure: lastError() says why ("cancelled"...).
FN(jlongArray, separatePcm)(JNIEnv* env, jobject, jlong h, jlong src, jstring outDir, jobject listener) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->sepMutex);
    n->cancel = false;
    n->lastError.clear();
    Pcm* in = P(src);
    if (!n->onnx || !n->onnx->isLoaded()) { n->lastError = "model not loaded"; return nullptr; }
    if (!in || in->frames() < 2) { n->lastError = "沒有聲音"; return nullptr; }
    const std::string out = str(env, outDir);

    jmethodID onProgress = nullptr;
    if (listener) onProgress = env->GetMethodID(env->GetObjectClass(listener), "onProgress", "(F)V");
    float lastSent = -1.0f;
    auto progress = [&](float p) {
        if (!onProgress || (p - lastSent < 0.002f && p < 1.0f)) return;  // throttle
        lastSent = p;
        env->CallVoidMethod(listener, onProgress, p);
        if (env->ExceptionCheck()) env->ExceptionClear();
    };

    const auto t0 = std::chrono::steady_clock::now();
    auto inst = std::make_unique<Pcm>();
    auto voc = std::make_unique<Pcm>();
    try {
        // 44.1 kHz float stereo, as the model takes it.
        const int64_t frames = in->frames();
        std::vector<float> L(static_cast<size_t>(frames)), R(static_cast<size_t>(frames));
        for (int64_t i = 0; i < frames; ++i) {
            L[i] = in->data[2 * i] * (1.0f / 32768.0f);
            R[i] = in->data[2 * i + 1] * (1.0f / 32768.0f);
        }
        if (std::abs(in->rate - 44100.0) > 0.5) {
            L = stemdj::resample(L.data(), frames, in->rate, 44100.0);
            R = stemdj::resample(R.data(), frames, in->rate, 44100.0);
        }
        SeparateOptions opt;
        opt.threads = 1;  // ORT already uses the worker cores inside each run
        std::unique_ptr<TrackData> t = separate(*n->onnx, L.data(), R.data(), static_cast<int64_t>(std::min(L.size(), R.size())),
                                                opt, progress, &n->cancel);
        L = {};
        R = {};
        if (!t || t->numStems < 4) { n->lastError = "分離失敗"; return nullptr; }
        // What the background moves to, while the four stems are here (not fatal).
        karaoke::MusicMapInput mi;
        auto ref = [&](int s) { return karaoke::PcmRef{t->pcm[static_cast<size_t>(s)].data(), t->length, t->sampleRate}; };
        mi.drumsPcm = ref(0);
        mi.bassPcm = ref(1);
        mi.otherPcm = ref(2);
        mi.vocalsPcm = ref(3);
        try {
            const std::string me = karaoke::buildMusicMap(mi, out + "/music.map");
            if (!me.empty()) LOGE("music map: %s", me.c_str());
        } catch (const std::exception& e) {
            LOGE("music map: %s", e.what());
        }
        // 伴奏 = drums + bass + other (saturating), 人聲 = vocals.
        const size_t samples = static_cast<size_t>(t->length) * 2;
        inst->rate = voc->rate = t->sampleRate;
        inst->data.resize(samples);
        for (size_t i = 0; i < samples; ++i) {
            const int v = t->pcm[0][i] + t->pcm[1][i] + t->pcm[2][i];
            inst->data[i] = static_cast<int16_t>(std::clamp(v, -32768, 32767));
        }
        t->pcm[0] = {};
        t->pcm[1] = {};
        t->pcm[2] = {};
        voc->data = std::move(t->pcm[3]);
        voc->data.resize(samples);
    } catch (const Cancelled&) {
        n->lastError = "cancelled";
        return nullptr;
    } catch (const std::bad_alloc&) {
        n->lastError = "記憶體不足";
        return nullptr;
    } catch (const std::exception& e) {
        n->lastError = e.what();
        return nullptr;
    }
    const double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    LOGI("separatePcm: %.1f s", secs);
    jlongArray r = env->NewLongArray(2);
    const jlong hs[2] = {reinterpret_cast<jlong>(inst.release()), reinterpret_cast<jlong>(voc.release())};
    env->SetLongArrayRegion(r, 0, 2, hs);
    return r;
}

FN(jstring, lastError)(JNIEnv* env, jobject, jlong h) { return jstr(env, N(h)->lastError); }

// Music map from memory: one mix (Pcm) plus the vocals (Pcm, or 0). Null or an error message.
FN(jstring, buildMusicMapPcm)(JNIEnv* env, jobject, jlong mix, jlong vocals, jstring outPath) {
    karaoke::MusicMapInput mi;
    if (Pcm* m = P(mix)) mi.mixPcm = {m->data.data(), m->frames(), m->rate};
    if (Pcm* v = P(vocals)) mi.vocalsPcm = {v->data.data(), v->frames(), v->rate};
    std::string err;
    try {
        err = karaoke::buildMusicMap(mi, str(env, outPath));
    } catch (const std::bad_alloc&) {
        err = "記憶體不足";
    } catch (const std::exception& e) {
        err = e.what();
    }
    return jstr(env, err);
}

FN(void, cancelSeparation)(JNIEnv*, jobject, jlong h) { N(h)->cancel = true; }

// Music map from one mix (the original, or the instrumental of a song separated
// before maps existed) plus the vocals if any. Blocking. Null or an error message.
FN(jstring, buildMusicMap)(JNIEnv* env, jobject, jstring mix, jstring vocals, jstring outPath) {
    karaoke::MusicMapInput mi;
    mi.mix = str(env, mix);
    mi.vocals = str(env, vocals);
    std::string err;
    try {
        err = karaoke::buildMusicMap(mi, str(env, outPath));
    } catch (const std::bad_alloc&) {
        err = "記憶體不足";
    } catch (const std::exception& e) {
        err = e.what();
    }
    return jstr(env, err);
}

// Several 16-bit WAVs (same rate) summed into one (saturating): the Mac's stems
// into the instrumental / the original. Null or an error message.
FN(jstring, mixWavs)(JNIEnv* env, jobject, jobjectArray paths, jstring outPath) {
    const int count = env->GetArrayLength(paths);
    std::vector<std::string> in(static_cast<size_t>(count));
    for (int i = 0; i < count; ++i) {
        auto js = static_cast<jstring>(env->GetObjectArrayElement(paths, i));
        in[static_cast<size_t>(i)] = str(env, js);
        env->DeleteLocalRef(js);
    }
    std::string err;
    try {
        err = mixStems(in, str(env, outPath));
    } catch (const std::bad_alloc&) {
        err = "記憶體不足";
    }
    return jstr(env, err);
}
