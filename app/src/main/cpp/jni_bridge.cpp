// JNI glue for com.meshcall.audio.VoiceEngine
#include <jni.h>
#include <android/log.h>

#include <algorithm>

#include "voice_engine.h"

#define LOG_TAG "MeshCallNative"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

using meshcall::EngineConfig;
using meshcall::EngineStats;
using meshcall::VoiceEngine;

namespace {
constexpr int kMaxFrameSamples = 5760;  // 60 ms @ 48 kHz stereo
constexpr int kMaxPacketBytes = 1500;

inline VoiceEngine* engine(jlong handle) { return reinterpret_cast<VoiceEngine*>(handle); }
}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_meshcall_audio_VoiceEngine_nativeCreate(JNIEnv*, jobject, jint sampleRate, jint channels,
                                                  jint frameMs, jint bitrate, jint targetFrames) {
    EngineConfig cfg;
    cfg.sampleRate = sampleRate;
    cfg.channels = channels;
    cfg.frameMs = frameMs;
    cfg.bitrate = bitrate;
    cfg.targetFrames = targetFrames;
    auto* e = new VoiceEngine(cfg);
    if (!e->ok() || e->frameSamples() > kMaxFrameSamples) {
        LOGE("Opus init failed (rate=%d ch=%d frame=%dms)", sampleRate, channels, frameMs);
        delete e;
        return 0;
    }
    return reinterpret_cast<jlong>(e);
}

JNIEXPORT void JNICALL
Java_com_meshcall_audio_VoiceEngine_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    delete engine(handle);
}

JNIEXPORT jint JNICALL
Java_com_meshcall_audio_VoiceEngine_nativeFrameSamples(JNIEnv*, jobject, jlong handle) {
    return handle == 0 ? 0 : engine(handle)->frameSamples();
}

JNIEXPORT jint JNICALL
Java_com_meshcall_audio_VoiceEngine_nativeEncode(JNIEnv* env, jobject, jlong handle,
                                                  jshortArray pcm, jbyteArray out) {
    if (handle == 0) return -1;
    VoiceEngine* e = engine(handle);
    const int n = e->frameSamples();
    if (env->GetArrayLength(pcm) < n) return -1;

    int16_t in[kMaxFrameSamples];
    env->GetShortArrayRegion(pcm, 0, n, reinterpret_cast<jshort*>(in));

    uint8_t buf[kMaxPacketBytes];
    const int maxOut = std::min(static_cast<int>(env->GetArrayLength(out)), kMaxPacketBytes);
    const int len = e->encode(in, buf, maxOut);
    if (len > 0) env->SetByteArrayRegion(out, 0, len, reinterpret_cast<jbyte*>(buf));
    return len;
}

JNIEXPORT void JNICALL
Java_com_meshcall_audio_VoiceEngine_nativePush(JNIEnv* env, jobject, jlong handle, jint seq,
                                                jbyteArray data, jint offset, jint len) {
    if (handle == 0 || len <= 0 || len > kMaxPacketBytes) return;
    if (offset < 0 || offset + len > env->GetArrayLength(data)) return;
    uint8_t buf[kMaxPacketBytes];
    env->GetByteArrayRegion(data, offset, len, reinterpret_cast<jbyte*>(buf));
    engine(handle)->pushPacket(static_cast<uint16_t>(seq & 0xFFFF), buf, static_cast<size_t>(len));
}

JNIEXPORT jint JNICALL
Java_com_meshcall_audio_VoiceEngine_nativePull(JNIEnv* env, jobject, jlong handle, jshortArray pcm) {
    if (handle == 0) return -1;
    VoiceEngine* e = engine(handle);
    const int n = e->frameSamples();
    if (env->GetArrayLength(pcm) < n) return -1;
    int16_t out[kMaxFrameSamples];
    const int kind = e->pullFrame(out);
    env->SetShortArrayRegion(pcm, 0, n, reinterpret_cast<jshort*>(out));
    return kind;
}

JNIEXPORT void JNICALL
Java_com_meshcall_audio_VoiceEngine_nativeReset(JNIEnv*, jobject, jlong handle) {
    if (handle != 0) engine(handle)->reset();
}

// out = [received, lost, recoveredFec, late, dropped, buffered]
JNIEXPORT void JNICALL
Java_com_meshcall_audio_VoiceEngine_nativeStats(JNIEnv* env, jobject, jlong handle, jintArray out) {
    if (handle == 0 || env->GetArrayLength(out) < 6) return;
    const EngineStats s = engine(handle)->stats();
    const jint v[6] = {s.received, s.lost, s.recoveredFec, s.late, s.dropped, s.buffered};
    env->SetIntArrayRegion(out, 0, 6, v);
}

}  // extern "C"
