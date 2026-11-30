// JNI bridge for com.znikang.karaoke.NativeBridge.
// One deck of StemDJ's engine plays the song: stem 0 = accompaniment (or the
// original before separation), stem 1 = vocals once separated (#2).
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <vector>

#include "AudioPlayer.h"
#include "Separator.h"  // loadStemFiles

using namespace stemdj;

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "Karaoke", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "Karaoke", __VA_ARGS__)

namespace {

constexpr int kDeck = 0;

struct Native {
    AudioPlayer player;
    std::mutex controlMutex;  // loadTrack / collectGarbage (SPSC consumer side)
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
