// JNI bridge for com.znikang.karaoke.NativeBridge.
// One deck of StemDJ's engine plays the song: stem 0 = accompaniment (or the
// original before separation), stem 1 = vocals once separated.
// Separation: htdemucs (ONNX Runtime, CPU) -> 4 stems -> drums + bass + other
// mixed into instrumental.wav, vocals.wav kept.
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <thread>
#include <vector>

#include "AudioPlayer.h"
#include "OnnxBackend.h"
#include "Separator.h"  // loadStemFiles, separateWavFile
#include "WavIO.h"

using namespace stemdj;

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
    std::atomic<bool> cancel{false};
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

FN(void, collectGarbage)(JNIEnv*, jobject, jlong h) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->controlMutex);
    n->player.engine()->collectGarbage();
}

FN(void, setPlaying)(JNIEnv*, jobject, jlong h, jboolean v) { D(h).setPlaying(v); }
FN(void, seek)(JNIEnv*, jobject, jlong h, jdouble s) { D(h).seekSeconds(s); }
FN(void, setStemGain)(JNIEnv*, jobject, jlong h, jint s, jfloat g) { D(h).setStemGain(s, g); }
FN(void, setStemMute)(JNIEnv*, jobject, jlong h, jint s, jboolean m) { D(h).setStemMute(s, m); }
FN(void, setMasterGain)(JNIEnv*, jobject, jlong h, jfloat g) { N(h)->player.engine()->setMasterGain(g); }

// out = [positionSec, durationSec, playing (0/1), peak, loaded (0/1)]
FN(void, getState)(JNIEnv* env, jobject, jlong h, jfloatArray out) {
    Deck& d = D(h);
    const jfloat v[5] = {static_cast<jfloat>(d.positionSeconds()), static_cast<jfloat>(d.durationSeconds()),
                         d.isPlaying() ? 1.0f : 0.0f, d.peak(), d.isLoaded() ? 1.0f : 0.0f};
    env->SetFloatArrayRegion(out, 0, std::min<jsize>(5, env->GetArrayLength(out)), v);
}

// ------------------------------------------------------------------ separation

// Loads htdemucs (ONNX, CPU). Returns null on success, else an error message.
FN(jstring, loadModel)(JNIEnv* env, jobject, jlong h, jstring path) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->sepMutex);
    const std::string p = str(env, path);
    if (n->onnx && n->onnx->isLoaded() && n->onnxPath == p) return nullptr;
    n->onnx.reset();
    const int cores = static_cast<int>(std::thread::hardware_concurrency());
    OnnxOptions o;
    o.intraOpThreads = cores > 3 ? cores - 2 : 1;  // leave cores for audio and UI
    std::string err;
    try {
        auto b = std::make_unique<OnnxBackend>();
        if (!b->load(p, o, &err)) {
            LOGE("loadModel failed: %s", err.c_str());
            return env->NewStringUTF(("模型載入失敗: " + err).c_str());
        }
        n->onnx = std::move(b);
        n->onnxPath = p;
    } catch (const std::bad_alloc&) {
        return env->NewStringUTF("載入模型時記憶體不足");
    }
    return nullptr;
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

FN(void, cancelSeparation)(JNIEnv*, jobject, jlong h) { N(h)->cancel = true; }
