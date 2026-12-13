#include "audio_decoder.h"

#include <android/log.h>
#include <media/NdkMediaFormat.h>

#include <cstring>

#define TAG "AirCastAudio"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

AudioDecoder::~AudioDecoder() {
    reset();
}

void AudioDecoder::setPcmCallback(PcmCallback cb) {
    std::lock_guard<std::mutex> lock(mutex_);
    pcmCallback_ = std::move(cb);
}

void AudioDecoder::feedPacket(uint8_t ct, const uint8_t *data, int len, uint64_t ptsUs) {
    if (!data || len <= 0) {
        return;
    }

    std::lock_guard<std::mutex> lock(mutex_);

    // ct == 1: raw LPCM 44100/16/2 S16LE
    if (ct == 1) {
        if (codec_ != nullptr) {
            releaseCodecLocked();
        }
        activeCt_ = ct;
        if (pcmCallback_) {
            pcmCallback_(data, len);
        }
        return;
    }

    // Only AAC-LC (ct == 4) and AAC-ELD (ct == 8) are decoded via MediaCodec
    if (ct != 4 && ct != 8) {
        if (!loggedUnsupported_) {
            LOGI("Skipping unsupported audio codec type ct=%u", ct);
            loggedUnsupported_ = true;
        }
        return;
    }

    if (codec_ != nullptr && activeCt_ != ct) {
        releaseCodecLocked();
    }

    if (codec_ == nullptr) {
        if (!initCodecLocked(ct)) {
            return;
        }
    }

    ssize_t inIdx = AMediaCodec_dequeueInputBuffer(codec_, 20000);
    if (inIdx >= 0) {
        size_t bufSize = 0;
        uint8_t *buf = AMediaCodec_getInputBuffer(codec_, static_cast<size_t>(inIdx), &bufSize);
        if (buf && bufSize >= static_cast<size_t>(len)) {
            std::memcpy(buf, data, static_cast<size_t>(len));
            AMediaCodec_queueInputBuffer(codec_, static_cast<size_t>(inIdx), 0,
                                         static_cast<size_t>(len), ptsUs, 0);
        } else {
            AMediaCodec_queueInputBuffer(codec_, static_cast<size_t>(inIdx), 0, 0, ptsUs, 0);
        }
    }

    AMediaCodecBufferInfo info{};
    int64_t timeoutUs = 2000;
    while (true) {
        ssize_t outIdx = AMediaCodec_dequeueOutputBuffer(codec_, &info, timeoutUs);
        timeoutUs = 0;
        if (outIdx >= 0) {
            if (info.size > 0 && pcmCallback_) {
                size_t outSize = 0;
                uint8_t *outBuf = AMediaCodec_getOutputBuffer(codec_, static_cast<size_t>(outIdx), &outSize);
                if (outBuf && info.offset + info.size <= static_cast<int32_t>(outSize)) {
                    pcmCallback_(outBuf + info.offset, info.size);
                }
            }
            AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), false);
        } else if (outIdx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            continue;
        } else {
            break;
        }
    }
}

void AudioDecoder::reset() {
    std::lock_guard<std::mutex> lock(mutex_);
    releaseCodecLocked();
    activeCt_ = 0;
    loggedUnsupported_ = false;
}

bool AudioDecoder::initCodecLocked(uint8_t ct) {
    AMediaCodec *codec = AMediaCodec_createDecoderByType("audio/mp4a-latm");
    if (!codec) {
        LOGE("Failed to create audio/mp4a-latm decoder");
        return false;
    }

    AMediaFormat *format = AMediaFormat_new();
    AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, "audio/mp4a-latm");
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_SAMPLE_RATE, 44100);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_CHANNEL_COUNT, 2);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_IS_ADTS, 0);

    if (ct == 8) {
        // AAC-ELD 44100Hz stereo (480 spf) AudioSpecificConfig
        static const uint8_t kCsdEld[] = {0xF8, 0xE8, 0x50, 0x00};
        AMediaFormat_setBuffer(format, "csd-0", kCsdEld, sizeof(kCsdEld));
    } else {
        // AAC-LC 44100Hz stereo (1024 spf) AudioSpecificConfig
        static const uint8_t kCsdLc[] = {0x12, 0x10};
        AMediaFormat_setBuffer(format, "csd-0", kCsdLc, sizeof(kCsdLc));
    }

    media_status_t status = AMediaCodec_configure(codec, format, nullptr, nullptr, 0);
    AMediaFormat_delete(format);
    if (status != AMEDIA_OK) {
        LOGE("Audio AMediaCodec_configure(ct=%u) failed: %d", ct, status);
        AMediaCodec_delete(codec);
        return false;
    }

    status = AMediaCodec_start(codec);
    if (status != AMEDIA_OK) {
        LOGE("Audio AMediaCodec_start(ct=%u) failed: %d", ct, status);
        AMediaCodec_delete(codec);
        return false;
    }

    codec_ = codec;
    activeCt_ = ct;
    LOGI("Started hardware/system audio decoder ct=%u", ct);
    return true;
}

void AudioDecoder::releaseCodecLocked() {
    if (codec_ != nullptr) {
        AMediaCodec_stop(codec_);
        AMediaCodec_delete(codec_);
        codec_ = nullptr;
        LOGI("Released audio decoder");
    }
}
