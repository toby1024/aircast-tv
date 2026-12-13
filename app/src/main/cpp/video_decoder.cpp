#include "video_decoder.h"

#include <android/log.h>
#include <media/NdkMediaFormat.h>

#include <algorithm>
#include <cstring>
#include <ctime>

#define TAG "AirCastVideo"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

uint64_t getMonotonicUs() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000ULL +
           static_cast<uint64_t>(ts.tv_nsec) / 1000ULL;
}

int findStartCode(const uint8_t *data, int len, int start, int *scLen) {
    for (int i = start; i <= len - 3; ++i) {
        if (data[i] == 0 && data[i + 1] == 0) {
            if (i + 3 < len && data[i + 2] == 0 && data[i + 3] == 1) {
                *scLen = 4;
                return i;
            }
            if (data[i + 2] == 1) {
                *scLen = 3;
                return i;
            }
        }
    }
    return -1;
}

} // namespace

VideoDecoder::~VideoDecoder() {
    setSurface(nullptr);
}

void VideoDecoder::setSizeCallback(SizeCallback cb) {
    std::lock_guard<std::mutex> lock(mutex_);
    sizeCallback_ = std::move(cb);
}

void VideoDecoder::setSurface(ANativeWindow *window) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (window_ == window) {
        if (window != nullptr) {
            ANativeWindow_release(window);
        }
        return;
    }

    releaseCodecLocked();

    if (window_ != nullptr) {
        ANativeWindow_release(window_);
        window_ = nullptr;
    }
    window_ = window; // caller transferred ownership via ANativeWindow_fromSurface
    lastOutWidth_ = 0;
    lastOutHeight_ = 0;
}

void VideoDecoder::setVideoSizeHint(bool isH265, int width, int height) {
    SizeCallback cb;
    bool notifySize = false;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        bool sizeChanged = (width > 0 && height > 0) &&
                           (!hasSizeHint_.load() || width != hintWidth_ || height != hintHeight_);
        bool codecChanged = (isH265_ != isH265);
        if (codec_ != nullptr && codecChanged) {
            releaseCodecLocked();
        }
        isH265_ = isH265;
        if (width > 0 && height > 0) {
            hintWidth_ = width;
            hintHeight_ = height;
            hasSizeHint_.store(true);
            if (sizeChanged) {
                cb = sizeCallback_;
                notifySize = true;
            }
        }
    }
    if (notifySize && cb) {
        LOGI("AirPlay video size hint: %dx%d (%s)", width, height, isH265 ? "H265" : "H264");
        cb(width, height);
    }
}

void VideoDecoder::feedPacket(bool isH265, const uint8_t *data, int len, uint64_t ptsUs) {
    (void) ptsUs;
    if (!data || len < 4 || data[0] != 0 || data[1] != 0) {
        return;
    }

    std::lock_guard<std::mutex> lock(mutex_);
    if (window_ == nullptr) {
        return;
    }

    if (codec_ != nullptr && isH265_ != isH265) {
        releaseCodecLocked();
    }

    if (codec_ == nullptr) {
        if (!initCodecLocked(isH265)) {
            return;
        }
    }

    configBuf_.clear();
    vclBuf_.clear();
    bool hasIdr = false;

    int scLen = 0;
    int pos = findStartCode(data, len, 0, &scLen);
    if (pos < 0) {
        return;
    }

    while (pos >= 0) {
        int nextScLen = 0;
        int nextPos = findStartCode(data, len, pos + scLen, &nextScLen);
        int end = (nextPos >= 0) ? nextPos : len;
        int nalHeaderPos = pos + scLen;

        if (nalHeaderPos < end) {
            uint8_t nalHeader = data[nalHeaderPos];
            bool isConfig = false;
            if (isH265) {
                uint8_t nalType = (nalHeader >> 1) & 0x3F;
                isConfig = (nalType == 32 || nalType == 33 || nalType == 34);
                if (nalType == 19 || nalType == 20 || nalType == 21) {
                    hasIdr = true;
                }
            } else {
                uint8_t nalType = nalHeader & 0x1F;
                isConfig = (nalType == 7 || nalType == 8);
                if (nalType == 5) {
                    hasIdr = true;
                }
            }

            if (isConfig) {
                configBuf_.insert(configBuf_.end(), data + pos, data + end);
            } else {
                vclBuf_.insert(vclBuf_.end(), data + pos, data + end);
            }
        }

        pos = nextPos;
        scLen = nextScLen;
    }

    if (!configBuf_.empty()) {
        queueBufferLocked(configBuf_.data(), configBuf_.size(), 0,
                          AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG);
    }

    if (vclBuf_.empty()) {
        return;
    }

    if (waitForKeyframe_) {
        if (!hasIdr) {
            return;
        }
        waitForKeyframe_ = false;
    }

    queueBufferLocked(vclBuf_.data(), vclBuf_.size(), getMonotonicUs(), 0);
}

void VideoDecoder::reset() {
    std::lock_guard<std::mutex> lock(mutex_);
    releaseCodecLocked();
    waitForKeyframe_ = true;
    hasSizeHint_.store(false);
    lastOutWidth_ = 0;
    lastOutHeight_ = 0;
}

bool VideoDecoder::initCodecLocked(bool isH265) {
    if (window_ == nullptr) {
        return false;
    }

    const char *mime = isH265 ? "video/hevc" : "video/avc";
    AMediaCodec *codec = AMediaCodec_createDecoderByType(mime);
    if (!codec) {
        LOGE("Failed to create MediaCodec for %s", mime);
        return false;
    }

    int initW = hintWidth_ > 0 ? hintWidth_ : 1920;
    int initH = hintHeight_ > 0 ? hintHeight_ : 1080;
    int maxW = std::max(1920, initW);
    int maxH = std::max(1080, initH);

    AMediaFormat *format = AMediaFormat_new();
    AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, mime);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, initW);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, initH);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_MAX_WIDTH, maxW);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_MAX_HEIGHT, maxH);
    AMediaFormat_setInt32(format, "low-latency", 1);

    media_status_t status = AMediaCodec_configure(codec, format, window_, nullptr, 0);
    AMediaFormat_delete(format);
    if (status != AMEDIA_OK) {
        LOGE("AMediaCodec_configure(%s, %dx%d) failed: %d", mime, initW, initH, status);
        AMediaCodec_delete(codec);
        return false;
    }

    status = AMediaCodec_start(codec);
    if (status != AMEDIA_OK) {
        LOGE("AMediaCodec_start(%s) failed: %d", mime, status);
        AMediaCodec_delete(codec);
        return false;
    }

    codec_ = codec;
    isH265_ = isH265;
    waitForKeyframe_ = true;
    running_.store(true);
    drainThread_ = std::thread(&VideoDecoder::drainLoop, this);
    LOGI("Started hardware video decoder %s (%dx%d, max %dx%d)", mime, initW, initH, maxW, maxH);
    return true;
}

void VideoDecoder::releaseCodecLocked() {
    running_.store(false);
    if (drainThread_.joinable()) {
        drainThread_.join();
    }
    if (codec_ != nullptr) {
        AMediaCodec_stop(codec_);
        AMediaCodec_delete(codec_);
        codec_ = nullptr;
        LOGI("Released hardware video decoder");
    }
}

bool VideoDecoder::queueBufferLocked(const uint8_t *data, size_t len, uint64_t ptsUs, uint32_t flags) {
    if (!codec_ || !data || len == 0) {
        return false;
    }

    ssize_t idx = -1;
    for (int attempt = 0; attempt < 40 && running_.load(); ++attempt) {
        idx = AMediaCodec_dequeueInputBuffer(codec_, 50000);
        if (idx >= 0) {
            break;
        }
    }
    if (idx < 0) {
        LOGE("Dropped video buffer (%zu bytes, flags=%u) due to input buffer timeout", len, flags);
        return false;
    }

    size_t bufSize = 0;
    uint8_t *buf = AMediaCodec_getInputBuffer(codec_, static_cast<size_t>(idx), &bufSize);
    if (!buf || bufSize < len) {
        LOGE("Input buffer too small (%zu < %zu)", bufSize, len);
        AMediaCodec_queueInputBuffer(codec_, static_cast<size_t>(idx), 0, 0, ptsUs, 0);
        return false;
    }

    std::memcpy(buf, data, len);
    AMediaCodec_queueInputBuffer(codec_, static_cast<size_t>(idx), 0, len, ptsUs, flags);
    return true;
}

void VideoDecoder::drainLoop() {
    AMediaCodecBufferInfo info{};
    while (running_.load()) {
        ssize_t outIdx = AMediaCodec_dequeueOutputBuffer(codec_, &info, 20000);
        if (outIdx >= 0) {
            bool render = (info.size > 0);
            AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), render);
        } else if (outIdx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            AMediaFormat *outFmt = AMediaCodec_getOutputFormat(codec_);
            if (outFmt) {
                int32_t w = 0, h = 0;
                int32_t cLeft = 0, cTop = 0, cRight = 0, cBottom = 0;
                if (AMediaFormat_getInt32(outFmt, "crop-left", &cLeft) &&
                    AMediaFormat_getInt32(outFmt, "crop-right", &cRight) &&
                    AMediaFormat_getInt32(outFmt, "crop-top", &cTop) &&
                    AMediaFormat_getInt32(outFmt, "crop-bottom", &cBottom)) {
                    w = cRight - cLeft + 1;
                    h = cBottom - cTop + 1;
                } else {
                    AMediaFormat_getInt32(outFmt, AMEDIAFORMAT_KEY_WIDTH, &w);
                    AMediaFormat_getInt32(outFmt, AMEDIAFORMAT_KEY_HEIGHT, &h);
                }
                AMediaFormat_delete(outFmt);

                if (w > 0 && h > 0 && (w != lastOutWidth_ || h != lastOutHeight_)) {
                    lastOutWidth_ = w;
                    lastOutHeight_ = h;
                    LOGI("Output video format changed: %dx%d", w, h);
                    if (!hasSizeHint_.load() && sizeCallback_) {
                        sizeCallback_(w, h);
                    }
                }
            }
        }
    }
}
