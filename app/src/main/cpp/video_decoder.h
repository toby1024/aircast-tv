#pragma once

#include <android/native_window.h>
#include <media/NdkMediaCodec.h>

#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <thread>
#include <vector>

class VideoDecoder {
public:
    using SizeCallback = std::function<void(int width, int height)>;

    VideoDecoder() = default;
    ~VideoDecoder();

    VideoDecoder(const VideoDecoder &) = delete;
    VideoDecoder &operator=(const VideoDecoder &) = delete;

    void setSizeCallback(SizeCallback cb);
    void setSurface(ANativeWindow *window);
    void setVideoSizeHint(bool isH265, int width, int height);
    void feedPacket(bool isH265, const uint8_t *data, int len, uint64_t ptsUs);
    void reset();

private:
    bool initCodecLocked(bool isH265);
    void releaseCodecLocked();
    bool queueBufferLocked(const uint8_t *data, size_t len, uint64_t ptsUs, uint32_t flags);
    void drainLoop();

    std::mutex mutex_;
    ANativeWindow *window_ = nullptr;
    AMediaCodec *codec_ = nullptr;
    std::thread drainThread_;
    std::atomic<bool> running_{false};

    bool isH265_ = false;
    bool waitForKeyframe_ = true;
    std::atomic<bool> hasSizeHint_{false};
    int hintWidth_ = 1920;
    int hintHeight_ = 1080;
    int lastOutWidth_ = 0;
    int lastOutHeight_ = 0;
    SizeCallback sizeCallback_;

    std::vector<uint8_t> configBuf_;
    std::vector<uint8_t> vclBuf_;
};
