// MeshCall native voice engine: Opus codec + adaptive-ish jitter buffer.
// Pure C++ (no JNI here) so it can be unit-tested on a desktop host.
#pragma once

#include <cstdint>
#include <map>
#include <mutex>
#include <vector>

struct OpusEncoder;
struct OpusDecoder;

namespace meshcall {

struct EngineConfig {
    int sampleRate = 16000;   // 8000, 12000, 16000, 24000 or 48000
    int channels = 1;
    int frameMs = 20;         // 10, 20, 40 or 60
    int bitrate = 24000;      // bits per second
    int targetFrames = 3;     // jitter buffer depth before playback starts (3 x 20ms = 60ms)
    int maxExtraFrames = 8;   // frames above target before we drop old audio to cut latency
};

struct EngineStats {
    int32_t received = 0;     // packets accepted into the buffer
    int32_t lost = 0;         // frames concealed (PLC)
    int32_t recoveredFec = 0; // frames rebuilt from Opus in-band FEC
    int32_t late = 0;         // packets that arrived after their play-out time
    int32_t dropped = 0;      // packets dropped to reduce latency / overflow
    int32_t buffered = 0;     // packets currently waiting in the buffer
};

class JitterBuffer {
public:
    enum class Result { Empty, Ok, Fec, Missing };

    JitterBuffer(int targetFrames, int maxExtraFrames);

    void push(uint16_t seq, const uint8_t* data, size_t len);
    // Fills `out` with the packet to decode for the next play-out slot.
    Result pop(std::vector<uint8_t>& out);
    void reset();
    EngineStats stats();

private:
    int64_t unwrap(uint16_t seq);

    std::mutex mutex_;
    std::map<int64_t, std::vector<uint8_t>> packets_;
    const int target_;
    const int maxExtra_;
    bool hasRef_ = false;
    int64_t highest_ = 0;
    bool playing_ = false;
    int64_t next_ = 0;
    int consecutiveMisses_ = 0;
    EngineStats stats_;
};

class VoiceEngine {
public:
    explicit VoiceEngine(const EngineConfig& cfg);
    ~VoiceEngine();
    VoiceEngine(const VoiceEngine&) = delete;
    VoiceEngine& operator=(const VoiceEngine&) = delete;

    bool ok() const { return enc_ != nullptr && dec_ != nullptr; }
    int frameSamples() const { return frameSamples_; }

    // Encode exactly frameSamples() PCM samples. Returns bytes written or <0 on error.
    int encode(const int16_t* pcm, uint8_t* out, int maxOut);

    // Network side: hand over a received Opus packet.
    void pushPacket(uint16_t seq, const uint8_t* data, size_t len);

    // Playback side: always writes frameSamples() samples (audio, concealment or silence).
    // Returns 0 for silence (not started), 1 for real audio, 2 for FEC, 3 for PLC.
    int pullFrame(int16_t* pcmOut);

    void reset();
    EngineStats stats();

private:
    EngineConfig cfg_;
    int frameSamples_;
    OpusEncoder* enc_ = nullptr;
    OpusDecoder* dec_ = nullptr;
    JitterBuffer jitter_;
    bool decodedOnce_ = false;
    std::vector<uint8_t> scratch_;
};

}  // namespace meshcall
