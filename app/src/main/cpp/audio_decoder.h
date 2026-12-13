#pragma once

#include <media/NdkMediaCodec.h>

#include <cstdint>
#include <functional>
#include <mutex>

class AudioDecoder {
public:
    using PcmCallback = std::function<void(const uint8_t *pcm, int len)>;

    AudioDecoder() = default;
    ~AudioDecoder();

    AudioDecoder(const AudioDecoder &) = delete;
    AudioDecoder &operator=(const AudioDecoder &) = delete;

    void setPcmCallback(PcmCallback cb);
    void feedPacket(uint8_t ct, const uint8_t *data, int len, uint64_t ptsUs);
    void reset();

private:
    bool initCodecLocked(uint8_t ct);
    void releaseCodecLocked();

    std::mutex mutex_;
    AMediaCodec *codec_ = nullptr;
    uint8_t activeCt_ = 0;
    bool loggedUnsupported_ = false;
    PcmCallback pcmCallback_;
};
