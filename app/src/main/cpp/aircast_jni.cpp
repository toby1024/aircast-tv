#include <jni.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <arpa/inet.h>
#include <pthread.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>

#include <openssl/bn.h>
#include <openssl/evp.h>
#include <openssl/pkcs12.h>
#include <openssl/rsa.h>
#include <openssl/x509.h>
#include <openssl/x509v3.h>

#include "audio_decoder.h"
#include "video_decoder.h"

extern "C" {
#include "dnssd.h"
#include "logger.h"
#include "mdnsd.h"
#include "raop.h"
}

#define TAG "AirCastNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

JavaVM *g_jvm = nullptr;
pthread_key_t g_jniEnvKey;
pthread_once_t g_keyOnce = PTHREAD_ONCE_INIT;

void detachThreadEnv(void *env) {
    if (env && g_jvm) {
        g_jvm->DetachCurrentThread();
    }
}

void makeJniKey() {
    pthread_key_create(&g_jniEnvKey, detachThreadEnv);
}

JNIEnv *getJniEnv() {
    if (!g_jvm) {
        return nullptr;
    }
    pthread_once(&g_keyOnce, makeJniKey);

    JNIEnv *env = nullptr;
    if (g_jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_OK) {
        return env;
    }
    if (g_jvm->AttachCurrentThread(&env, nullptr) == JNI_OK) {
        pthread_setspecific(g_jniEnvKey, env);
        return env;
    }
    return nullptr;
}

struct ServerState {
    std::mutex lifecycleMutex;
    raop_t *raop = nullptr;
    dnssd_t *dnssd = nullptr;

    VideoDecoder videoDecoder;
    AudioDecoder audioDecoder;

    jobject callbackObj = nullptr;
    jmethodID onClientConnectedMethod = nullptr;
    jmethodID onClientDisconnectedMethod = nullptr;
    jmethodID onVideoSizeChangedMethod = nullptr;
    jmethodID onAudioPcmMethod = nullptr;
    jmethodID onAudioVolumeMethod = nullptr;
    jmethodID onAudioFlushMethod = nullptr;
    jmethodID onVideoPlayMethod = nullptr;
    jmethodID onVideoScrubMethod = nullptr;
    jmethodID onVideoRateMethod = nullptr;
    jmethodID onVideoStopMethod = nullptr;
    jmethodID onVideoQueryPlaybackInfoMethod = nullptr;

    std::atomic<bool> clientActive{false};
    std::atomic<float> currentVolumeDb{0.0f};
};

ServerState g_state;

void clearJavaCallbacksLocked(JNIEnv *env) {
    if (g_state.callbackObj) {
        env->DeleteGlobalRef(g_state.callbackObj);
        g_state.callbackObj = nullptr;
    }
    g_state.onClientConnectedMethod = nullptr;
    g_state.onClientDisconnectedMethod = nullptr;
    g_state.onVideoSizeChangedMethod = nullptr;
    g_state.onAudioPcmMethod = nullptr;
    g_state.onAudioVolumeMethod = nullptr;
    g_state.onAudioFlushMethod = nullptr;
    g_state.onVideoPlayMethod = nullptr;
    g_state.onVideoScrubMethod = nullptr;
    g_state.onVideoRateMethod = nullptr;
    g_state.onVideoStopMethod = nullptr;
    g_state.onVideoQueryPlaybackInfoMethod = nullptr;
}

void notifyClientConnected(const char *clientName) {
    JNIEnv *env = getJniEnv();
    if (!env || !g_state.callbackObj || !g_state.onClientConnectedMethod) {
        return;
    }
    jstring jName = env->NewStringUTF(clientName ? clientName : "Apple Device");
    env->CallVoidMethod(g_state.callbackObj, g_state.onClientConnectedMethod, jName);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    env->DeleteLocalRef(jName);
}

void notifyClientDisconnected() {
    JNIEnv *env = getJniEnv();
    if (!env || !g_state.callbackObj || !g_state.onClientDisconnectedMethod) {
        return;
    }
    env->CallVoidMethod(g_state.callbackObj, g_state.onClientDisconnectedMethod);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

void notifyVideoSizeChanged(int width, int height) {
    JNIEnv *env = getJniEnv();
    if (!env || !g_state.callbackObj || !g_state.onVideoSizeChangedMethod) {
        return;
    }
    env->CallVoidMethod(g_state.callbackObj, g_state.onVideoSizeChangedMethod,
                        static_cast<jint>(width), static_cast<jint>(height));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

void notifyAudioPcm(const uint8_t *pcm, int len) {
    JNIEnv *env = getJniEnv();
    if (!env || !g_state.callbackObj || !g_state.onAudioPcmMethod || !pcm || len <= 0) {
        return;
    }
    jobject directBuf = env->NewDirectByteBuffer(const_cast<uint8_t *>(pcm), len);
    if (!directBuf) {
        return;
    }
    env->CallVoidMethod(g_state.callbackObj, g_state.onAudioPcmMethod, directBuf, static_cast<jint>(len));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    env->DeleteLocalRef(directBuf);
}

void notifyAudioVolume(float db) {
    JNIEnv *env = getJniEnv();
    if (!env || !g_state.callbackObj || !g_state.onAudioVolumeMethod) {
        return;
    }
    env->CallVoidMethod(g_state.callbackObj, g_state.onAudioVolumeMethod, static_cast<jfloat>(db));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

void notifyAudioFlush() {
    JNIEnv *env = getJniEnv();
    if (!env || !g_state.callbackObj || !g_state.onAudioFlushMethod) {
        return;
    }
    env->CallVoidMethod(g_state.callbackObj, g_state.onAudioFlushMethod);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

// ---------------------------------------------------------------------------
// UxPlay RAOP callbacks
// ---------------------------------------------------------------------------
void cb_log(void *cls, int level, const char *msg) {
    (void) cls;
    if (!msg) return;
    int prio = ANDROID_LOG_INFO;
    if (level <= LOGGER_ERR) {
        prio = ANDROID_LOG_ERROR;
    } else if (level <= LOGGER_WARNING) {
        prio = ANDROID_LOG_WARN;
    } else if (level >= LOGGER_DEBUG) {
        prio = ANDROID_LOG_DEBUG;
    }
    __android_log_print(prio, "UxPlay", "%s", msg);
}

void cb_video_process(void *cls, raop_ntp_t *ntp, video_decode_struct *data) {
    (void) cls;
    (void) ntp;
    if (!data || !data->data || data->data_len <= 0) {
        return;
    }
    uint64_t ptsNs = data->ntp_time_local ? data->ntp_time_local : data->ntp_time_remote;
    g_state.videoDecoder.feedPacket(data->is_h265, data->data, data->data_len, ptsNs / 1000ULL);
}

int cb_video_set_codec_and_size(void *cls, video_codec_t codec,
                                unsigned short width_source, unsigned short height_source,
                                unsigned short x_offset, unsigned short y_offset,
                                unsigned short width, unsigned short height) {
    (void) cls;
    (void) x_offset;
    (void) y_offset;
    int targetW = width > 0 ? width : width_source;
    int targetH = height > 0 ? height : height_source;
    bool isH265 = (codec == VIDEO_CODEC_H265);
    g_state.videoDecoder.setVideoSizeHint(isH265, targetW, targetH);
    return 0;
}

void cb_video_reset(void *cls, reset_type_t reset_type) {
    (void) cls;
    (void) reset_type;
    g_state.videoDecoder.reset();
}

void cb_video_flush(void *cls) {
    (void) cls;
    g_state.videoDecoder.reset();
}

void cb_video_pause(void *cls) {
    (void) cls;
    LOGI("Video stream paused");
}

void cb_video_resume(void *cls) {
    (void) cls;
    LOGI("Video stream resumed");
}

void cb_conn_feedback(void *cls) {
    (void) cls;
}

void cb_on_video_play(void *cls, const char *location, const float start_position) {
    (void) cls;
    g_state.videoDecoder.reset();
    JNIEnv *env = getJniEnv();
    if (!env || !g_state.callbackObj || !g_state.onVideoPlayMethod || !location) {
        return;
    }
    LOGI("AirPlay video play: %s (start=%.2fs)", location, start_position);
    jstring jUrl = env->NewStringUTF(location);
    env->CallVoidMethod(g_state.callbackObj, g_state.onVideoPlayMethod,
                        jUrl, static_cast<jfloat>(start_position));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    env->DeleteLocalRef(jUrl);
}

void cb_on_video_scrub(void *cls, const float position) {
    (void) cls;
    JNIEnv *env = getJniEnv();
    if (!env || !g_state.callbackObj || !g_state.onVideoScrubMethod) {
        return;
    }
    env->CallVoidMethod(g_state.callbackObj, g_state.onVideoScrubMethod, static_cast<jfloat>(position));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

void cb_on_video_rate(void *cls, const float rate) {
    (void) cls;
    JNIEnv *env = getJniEnv();
    if (!env || !g_state.callbackObj || !g_state.onVideoRateMethod) {
        return;
    }
    env->CallVoidMethod(g_state.callbackObj, g_state.onVideoRateMethod, static_cast<jfloat>(rate));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

void cb_on_video_stop(void *cls) {
    (void) cls;
    JNIEnv *env = getJniEnv();
    if (!env || !g_state.callbackObj || !g_state.onVideoStopMethod) {
        return;
    }
    env->CallVoidMethod(g_state.callbackObj, g_state.onVideoStopMethod);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

void cb_on_video_acquire_playback_info(void *cls, playback_info_t *playback_video) {
    (void) cls;
    if (!playback_video) {
        return;
    }
    std::memset(playback_video, 0, sizeof(*playback_video));
    playback_video->duration = -1.0;
    playback_video->position = -1.0;

    JNIEnv *env = getJniEnv();
    if (!env || !g_state.callbackObj || !g_state.onVideoQueryPlaybackInfoMethod) {
        return;
    }
    jdoubleArray arr = env->NewDoubleArray(3);
    if (!arr) {
        return;
    }
    jdouble initVals[3] = {-1.0, -1.0, 0.0};
    env->SetDoubleArrayRegion(arr, 0, 3, initVals);
    env->CallVoidMethod(g_state.callbackObj, g_state.onVideoQueryPlaybackInfoMethod, arr);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        env->DeleteLocalRef(arr);
        return;
    }
    jdouble outVals[3] = {-1.0, -1.0, 0.0};
    env->GetDoubleArrayRegion(arr, 0, 3, outVals);
    env->DeleteLocalRef(arr);

    playback_video->duration = outVals[0];
    playback_video->position = outVals[1];
    playback_video->rate = static_cast<float>(outVals[2]);
    playback_video->seek_start = 0.0;
    playback_video->seek_duration = outVals[0] > 0.0 ? outVals[0] : 0.0;
    bool ready = (outVals[0] > 0.0);
    playback_video->ready_to_play = ready;
    playback_video->playback_buffer_empty = !ready;
    playback_video->playback_buffer_full = ready;
    playback_video->playback_likely_to_keep_up = ready;
}

float cb_on_video_playlist_remove(void *cls) {
    (void) cls;
    return 0.0f;
}

void cb_audio_process(void *cls, raop_ntp_t *ntp, audio_decode_struct *data) {
    (void) cls;
    (void) ntp;
    if (!data || !data->data || data->data_len <= 0) {
        return;
    }
    uint64_t ptsNs = data->ntp_time_local ? data->ntp_time_local : data->ntp_time_remote;
    g_state.audioDecoder.feedPacket(data->ct, data->data, data->data_len, ptsNs / 1000ULL);
}

void cb_audio_flush(void *cls) {
    (void) cls;
    g_state.audioDecoder.reset();
    notifyAudioFlush();
}

void cb_audio_set_volume(void *cls, float volume) {
    (void) cls;
    g_state.currentVolumeDb.store(volume);
    notifyAudioVolume(volume);
}

double cb_audio_set_client_volume(void *cls) {
    (void) cls;
    return static_cast<double>(g_state.currentVolumeDb.load());
}

void cb_conn_init(void *cls) {
    (void) cls;
    g_state.clientActive.store(true);
    notifyClientConnected("Apple Device");
}

void cb_report_client_request(void *cls, char *deviceid, char *model, char *name, bool *admit) {
    (void) cls;
    (void) deviceid;
    if (admit) {
        *admit = true;
    }
    const char *display = (name && name[0]) ? name : ((model && model[0]) ? model : "Apple Device");
    g_state.clientActive.store(true);
    notifyClientConnected(display);
}

void cb_conn_destroy(void *cls) {
    (void) cls;
    g_state.videoDecoder.reset();
    g_state.audioDecoder.reset();
    notifyAudioFlush();
    if (g_state.clientActive.exchange(false)) {
        notifyClientDisconnected();
    }
}

void cb_conn_reset(void *cls, int reason) {
    (void) cls;
    (void) reason;
    g_state.videoDecoder.reset();
    g_state.audioDecoder.reset();
    notifyAudioFlush();
    if (g_state.clientActive.exchange(false)) {
        notifyClientDisconnected();
    }
}

void stopServerLocked(JNIEnv *env) {
    g_state.videoDecoder.reset();
    g_state.audioDecoder.reset();

    if (g_state.dnssd) {
        dnssd_unregister_raop(g_state.dnssd);
        dnssd_unregister_airplay(g_state.dnssd);
    }
    if (g_state.raop) {
        raop_stop_httpd(g_state.raop);
        raop_destroy(g_state.raop);
        g_state.raop = nullptr;
    }
    if (g_state.dnssd) {
        dnssd_destroy(g_state.dnssd);
        g_state.dnssd = nullptr;
    }
    g_state.clientActive.store(false);
    clearJavaCallbacksLocked(env);
}

} // namespace

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    g_jvm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_aircast_tv_AirCastNative_nativeStart(
        JNIEnv *env, jclass clazz,
        jobject callbackObj,
        jstring receiverName,
        jbyteArray macBytes,
        jstring macStr,
        jstring keyFilePath,
        jint ipv4NetworkOrder,
        jint width,
        jint height,
        jint maxFps) {
    (void) clazz;
    std::lock_guard<std::mutex> lock(g_state.lifecycleMutex);
    stopServerLocked(env);

    if (!callbackObj || !receiverName || !macBytes || !macStr || !keyFilePath) {
        return -1;
    }

    jclass cbCls = env->GetObjectClass(callbackObj);
    g_state.callbackObj = env->NewGlobalRef(callbackObj);
    g_state.onClientConnectedMethod = env->GetMethodID(cbCls, "onClientConnected", "(Ljava/lang/String;)V");
    g_state.onClientDisconnectedMethod = env->GetMethodID(cbCls, "onClientDisconnected", "()V");
    g_state.onVideoSizeChangedMethod = env->GetMethodID(cbCls, "onVideoSizeChanged", "(II)V");
    g_state.onAudioPcmMethod = env->GetMethodID(cbCls, "onAudioPcm", "(Ljava/nio/ByteBuffer;I)V");
    g_state.onAudioVolumeMethod = env->GetMethodID(cbCls, "onAudioVolume", "(F)V");
    g_state.onAudioFlushMethod = env->GetMethodID(cbCls, "onAudioFlush", "()V");
    g_state.onVideoPlayMethod = env->GetMethodID(cbCls, "onVideoPlay", "(Ljava/lang/String;F)V");
    g_state.onVideoScrubMethod = env->GetMethodID(cbCls, "onVideoScrub", "(F)V");
    g_state.onVideoRateMethod = env->GetMethodID(cbCls, "onVideoRate", "(F)V");
    g_state.onVideoStopMethod = env->GetMethodID(cbCls, "onVideoStop", "()V");
    g_state.onVideoQueryPlaybackInfoMethod = env->GetMethodID(cbCls, "onVideoQueryPlaybackInfo", "([D)V");
    env->DeleteLocalRef(cbCls);

    if (!g_state.onClientConnectedMethod || !g_state.onClientDisconnectedMethod ||
        !g_state.onVideoSizeChangedMethod || !g_state.onAudioPcmMethod ||
        !g_state.onAudioVolumeMethod || !g_state.onAudioFlushMethod ||
        !g_state.onVideoPlayMethod || !g_state.onVideoScrubMethod ||
        !g_state.onVideoRateMethod || !g_state.onVideoStopMethod ||
        !g_state.onVideoQueryPlaybackInfoMethod) {
        LOGE("Failed to resolve JNI callback methods");
        clearJavaCallbacksLocked(env);
        return -2;
    }

    g_state.videoDecoder.setSizeCallback(notifyVideoSizeChanged);
    g_state.audioDecoder.setPcmCallback(notifyAudioPcm);

    ntp_global_init();
    mdnsd_set_ipv4_override(ipv4NetworkOrder != 0 ? htonl(static_cast<uint32_t>(ipv4NetworkOrder)) : 0);

    const char *cName = env->GetStringUTFChars(receiverName, nullptr);
    const char *cMacStr = env->GetStringUTFChars(macStr, nullptr);
    const char *cKeyPath = env->GetStringUTFChars(keyFilePath, nullptr);
    jbyte *cMacBytes = env->GetByteArrayElements(macBytes, nullptr);
    jsize macLen = env->GetArrayLength(macBytes);

    int dnssdErr = 0;
    dnssd_t *dnssd = dnssd_init(cName, static_cast<int>(std::strlen(cName)),
                                reinterpret_cast<const char *>(cMacBytes), macLen,
                                0 /* no pin */, &dnssdErr);
    env->ReleaseByteArrayElements(macBytes, cMacBytes, JNI_ABORT);

    if (!dnssd || dnssdErr != DNSSD_ERROR_NOERROR) {
        LOGE("dnssd_init failed: err=%d", dnssdErr);
        env->ReleaseStringUTFChars(receiverName, cName);
        env->ReleaseStringUTFChars(macStr, cMacStr);
        env->ReleaseStringUTFChars(keyFilePath, cKeyPath);
        if (dnssd) dnssd_destroy(dnssd);
        clearJavaCallbacksLocked(env);
        return -3;
    }

    raop_callbacks_t cbs{};
    cbs.cls = nullptr;
    cbs.audio_process = cb_audio_process;
    cbs.video_process = cb_video_process;
    cbs.video_set_codec_and_size = cb_video_set_codec_and_size;
    cbs.video_reset = cb_video_reset;
    cbs.video_flush = cb_video_flush;
    cbs.video_pause = cb_video_pause;
    cbs.video_resume = cb_video_resume;
    cbs.audio_flush = cb_audio_flush;
    cbs.audio_set_volume = cb_audio_set_volume;
    cbs.audio_set_client_volume = cb_audio_set_client_volume;
    cbs.conn_feedback = cb_conn_feedback;
    cbs.conn_init = cb_conn_init;
    cbs.conn_destroy = cb_conn_destroy;
    cbs.conn_reset = cb_conn_reset;
    cbs.report_client_request = cb_report_client_request;
    cbs.on_video_play = cb_on_video_play;
    cbs.on_video_scrub = cb_on_video_scrub;
    cbs.on_video_rate = cb_on_video_rate;
    cbs.on_video_stop = cb_on_video_stop;
    cbs.on_video_acquire_playback_info = cb_on_video_acquire_playback_info;
    cbs.on_video_playlist_remove = cb_on_video_playlist_remove;

    raop_t *raop = raop_init(&cbs);
    if (!raop) {
        LOGE("raop_init failed");
        env->ReleaseStringUTFChars(receiverName, cName);
        env->ReleaseStringUTFChars(macStr, cMacStr);
        env->ReleaseStringUTFChars(keyFilePath, cKeyPath);
        dnssd_destroy(dnssd);
        clearJavaCallbacksLocked(env);
        return -4;
    }

    raop_set_log_callback(raop, cb_log, nullptr);
    raop_set_log_level(raop, LOGGER_INFO);

    if (raop_init2(raop, 1 /* nohold */, cMacStr, cKeyPath) != 0) {
        LOGE("raop_init2 failed");
        env->ReleaseStringUTFChars(receiverName, cName);
        env->ReleaseStringUTFChars(macStr, cMacStr);
        env->ReleaseStringUTFChars(keyFilePath, cKeyPath);
        raop_destroy(raop);
        dnssd_destroy(dnssd);
        clearJavaCallbacksLocked(env);
        return -5;
    }

    env->ReleaseStringUTFChars(receiverName, cName);
    env->ReleaseStringUTFChars(macStr, cMacStr);
    env->ReleaseStringUTFChars(keyFilePath, cKeyPath);

    raop_set_plist(raop, "width", width > 0 ? width : 1920);
    raop_set_plist(raop, "height", height > 0 ? height : 1080);
    raop_set_plist(raop, "refreshRate", 60);
    raop_set_plist(raop, "maxFPS", maxFps > 0 ? maxFps : 60);
    raop_set_plist(raop, "overscanned", 0);
    raop_set_plist(raop, "hls", 1);

    unsigned short port = 7000;
    if (raop_start_httpd(raop, &port) <= 0) {
        port = 0;
        if (raop_start_httpd(raop, &port) <= 0) {
            LOGE("raop_start_httpd failed");
            raop_destroy(raop);
            dnssd_destroy(dnssd);
            clearJavaCallbacksLocked(env);
            return -6;
        }
    }
    raop_set_port(raop, port);
    raop_set_dnssd(raop, dnssd);

    int errRaop = dnssd_register_raop(dnssd, port);
    int errAirplay = dnssd_register_airplay(dnssd, port);
    if (errRaop != 0 || errAirplay != 0) {
        LOGE("dnssd register failed: raop=%d airplay=%d", errRaop, errAirplay);
        dnssd_unregister_raop(dnssd);
        dnssd_unregister_airplay(dnssd);
        raop_stop_httpd(raop);
        raop_destroy(raop);
        dnssd_destroy(dnssd);
        clearJavaCallbacksLocked(env);
        return -7;
    }

    g_state.raop = raop;
    g_state.dnssd = dnssd;
    LOGI("AirCast server started on TCP port %u", static_cast<unsigned>(port));
    return static_cast<jint>(port);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aircast_tv_AirCastNative_nativeStop(JNIEnv *env, jclass clazz) {
    (void) clazz;
    std::lock_guard<std::mutex> lock(g_state.lifecycleMutex);
    stopServerLocked(env);
    LOGI("AirCast server stopped");
}

extern "C" JNIEXPORT void JNICALL
Java_com_aircast_tv_AirCastNative_nativeSetSurface(JNIEnv *env, jclass clazz, jobject surface) {
    (void) clazz;
    ANativeWindow *win = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    g_state.videoDecoder.setSurface(win);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aircast_tv_AirCastNative_nativeDisconnectClient(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    std::lock_guard<std::mutex> lock(g_state.lifecycleMutex);
    if (g_state.raop) {
        raop_remove_known_connections(g_state.raop);
    }
    g_state.videoDecoder.reset();
    g_state.audioDecoder.reset();
    notifyAudioFlush();
    if (g_state.clientActive.exchange(false)) {
        notifyClientDisconnected();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_aircast_tv_AirCastNative_nativeHandleVideoEos(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    std::lock_guard<std::mutex> lock(g_state.lifecycleMutex);
    if (g_state.raop) {
        raop_handle_eos(g_state.raop);
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_aircast_tv_AirCastNative_nativeEnsureCastCert(
        JNIEnv *env,
        jclass clazz,
        jstring p12Path,
        jstring derPath,
        jstring commonName,
        jstring ipAddr,
        jstring password) {
    (void) clazz;
    if (!p12Path || !derPath || !commonName || !password) {
        return JNI_FALSE;
    }

    const char *cP12 = env->GetStringUTFChars(p12Path, nullptr);
    const char *cDer = env->GetStringUTFChars(derPath, nullptr);
    const char *cCn = env->GetStringUTFChars(commonName, nullptr);
    const char *cIp = ipAddr ? env->GetStringUTFChars(ipAddr, nullptr) : nullptr;
    const char *cPass = env->GetStringUTFChars(password, nullptr);

    bool ok = false;
    EVP_PKEY *pkey = nullptr;
    RSA *rsa = nullptr;
    BIGNUM *bne = nullptr;
    X509 *x509 = nullptr;
    PKCS12 *p12 = nullptr;

    do {
        bne = BN_new();
        if (!bne || !BN_set_word(bne, RSA_F4)) break;
        rsa = RSA_new();
        if (!rsa || !RSA_generate_key_ex(rsa, 2048, bne, nullptr)) break;
        pkey = EVP_PKEY_new();
        if (!pkey || !EVP_PKEY_assign_RSA(pkey, rsa)) break;
        rsa = nullptr; // owned by pkey

        x509 = X509_new();
        if (!x509) break;
        X509_set_version(x509, 2); // v3
        ASN1_INTEGER_set(X509_get_serialNumber(x509), 1);
        X509_gmtime_adj(X509_getm_notBefore(x509), -86400L);
        X509_gmtime_adj(X509_getm_notAfter(x509), 3650L * 86400L);
        X509_set_pubkey(x509, pkey);

        X509_NAME *name = X509_get_subject_name(x509);
        X509_NAME_add_entry_by_txt(name, "O", MBSTRING_ASC,
                reinterpret_cast<const unsigned char *>("AirCast TV"), -1, -1, 0);
        X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC,
                reinterpret_cast<const unsigned char *>(cCn), -1, -1, 0);
        X509_set_issuer_name(x509, name);

        X509V3_CTX ctx;
        X509V3_set_ctx_nodb(&ctx);
        X509V3_set_ctx(&ctx, x509, x509, nullptr, nullptr, 0);

        std::string san = "DNS:aircast.local";
        if (cIp && cIp[0] != '\0' && std::strcmp(cIp, "0.0.0.0") != 0) {
            san = std::string("IP:") + cIp + ",DNS:aircast.local";
        }
        X509_EXTENSION *ext = X509V3_EXT_conf_nid(nullptr, &ctx, NID_subject_alt_name,
                const_cast<char *>(san.c_str()));
        if (ext) {
            X509_add_ext(x509, ext, -1);
            X509_EXTENSION_free(ext);
        }
        X509_EXTENSION *bc = X509V3_EXT_conf_nid(nullptr, &ctx, NID_basic_constraints,
                const_cast<char *>("CA:FALSE"));
        if (bc) {
            X509_add_ext(x509, bc, -1);
            X509_EXTENSION_free(bc);
        }

        if (!X509_sign(x509, pkey, EVP_sha256())) break;

        FILE *fDer = std::fopen(cDer, "wb");
        if (!fDer) break;
        int derOk = i2d_X509_fp(fDer, x509);
        std::fclose(fDer);
        if (!derOk) break;

        p12 = PKCS12_create(const_cast<char *>(cPass), const_cast<char *>("aircast"),
                pkey, x509, nullptr, 0, 0, 0, 0, 0);
        if (!p12) break;

        FILE *fP12 = std::fopen(cP12, "wb");
        if (!fP12) break;
        int p12Ok = i2d_PKCS12_fp(fP12, p12);
        std::fclose(fP12);
        if (!p12Ok) break;

        ok = true;
        LOGI("Generated self-signed Cast/WebCast TLS cert for %s (%s)", cCn, san.c_str());
    } while (false);

    if (p12) PKCS12_free(p12);
    if (x509) X509_free(x509);
    if (pkey) EVP_PKEY_free(pkey);
    if (rsa) RSA_free(rsa);
    if (bne) BN_free(bne);

    env->ReleaseStringUTFChars(p12Path, cP12);
    env->ReleaseStringUTFChars(derPath, cDer);
    env->ReleaseStringUTFChars(commonName, cCn);
    if (ipAddr && cIp) env->ReleaseStringUTFChars(ipAddr, cIp);
    env->ReleaseStringUTFChars(password, cPass);
    return ok ? JNI_TRUE : JNI_FALSE;
}
