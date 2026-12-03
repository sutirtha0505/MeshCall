#include "voice_engine.h"

#include <algorithm>
#include <cstring>

#include <opus.h>

namespace meshcall {

namespace {
constexpr size_t kMaxPackets = 200;         // hard cap (~4 s of 20 ms frames)
constexpr int kMaxConcealedInARow = 10;     // ~200 ms of PLC, then go quiet and re-prime
}  // namespace

// ---------------------------------------------------------------- JitterBuffer

JitterBuffer::JitterBuffer(int targetFrames, int maxExtraFrames)
    : target_(std::max(1, targetFrames)), maxExtra_(std::max(1, maxExtraFrames)) {}

int64_t JitterBuffer::unwrap(uint16_t seq) {
    if (!hasRef_) {
        hasRef_ = true;
        highest_ = seq;
        return seq;
    }
    // Signed 16-bit distance from the highest sequence seen so far handles wrap-around.
    const auto diff = static_cast<int16_t>(static_cast<uint16_t>(seq - static_cast<uint16_t>(highest_)));
    const int64_t ext = highest_ + diff;
    if (ext > highest_) highest_ = ext;
    return ext;
}

void JitterBuffer::push(uint16_t seq, const uint8_t* data, size_t len) {
    if (data == nullptr || len == 0) return;
    std::lock_guard<std::mutex> lock(mutex_);
    const int64_t ext = unwrap(seq);
    if (playing_ && ext < next_) {
        stats_.late++;
        return;
    }
    auto inserted = packets_.emplace(ext, std::vector<uint8_t>(data, data + len));
    if (!inserted.second) return;  // duplicate
    stats_.received++;
    while (packets_.size() > kMaxPackets) {
        packets_.erase(packets_.begin());
        stats_.dropped++;
    }
}

JitterBuffer::Result JitterBuffer::pop(std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lock(mutex_);

    if (!playing_) {
        if (static_cast<int>(packets_.size()) < target_) return Result::Empty;
        playing_ = true;
        next_ = packets_.begin()->first;
        consecutiveMisses_ = 0;
    }

    // Throw away anything older than the play-out point.
    while (!packets_.empty() && packets_.begin()->first < next_) {
        packets_.erase(packets_.begin());
        stats_.dropped++;
    }

    // Too much audio queued (e.g. after a burst) -> skip ahead to keep latency low.
    if (static_cast<int>(packets_.size()) > target_ + maxExtra_) {
        while (static_cast<int>(packets_.size()) > target_) {
            packets_.erase(packets_.begin());
            stats_.dropped++;
        }
        next_ = packets_.begin()->first;
    }

    auto it = packets_.find(next_);
    if (it != packets_.end()) {
        out = std::move(it->second);
        packets_.erase(it);
        next_++;
        consecutiveMisses_ = 0;
        return Result::Ok;
    }

    // The packet after the missing one may carry Opus in-band FEC for it.
    auto after = packets_.find(next_ + 1);
    if (after != packets_.end()) {
        out = after->second;  // copy: it is still needed for its own slot
        next_++;
        consecutiveMisses_ = 0;
        stats_.recoveredFec++;
        return Result::Fec;
    }

    next_++;
    consecutiveMisses_++;
    if (!packets_.empty()) stats_.lost++;  // a real hole, not just a silent/muted peer
    if (consecutiveMisses_ > kMaxConcealedInARow) {
        playing_ = false;  // peer went quiet; re-prime when audio comes back
        return Result::Empty;
    }
    return Result::Missing;
}

void JitterBuffer::reset() {
    std::lock_guard<std::mutex> lock(mutex_);
    packets_.clear();
    hasRef_ = false;
    highest_ = 0;
    playing_ = false;
    next_ = 0;
    consecutiveMisses_ = 0;
    stats_ = EngineStats{};
}

EngineStats JitterBuffer::stats() {
    std::lock_guard<std::mutex> lock(mutex_);
    EngineStats s = stats_;
    s.buffered = static_cast<int32_t>(packets_.size());
    return s;
}

// ---------------------------------------------------------------- VoiceEngine

VoiceEngine::VoiceEngine(const EngineConfig& cfg)
    : cfg_(cfg),
      frameSamples_(cfg.sampleRate / 1000 * cfg.frameMs * cfg.channels),
      jitter_(cfg.targetFrames, cfg.maxExtraFrames) {
    int err = OPUS_OK;
    enc_ = opus_encoder_create(cfg.sampleRate, cfg.channels, OPUS_APPLICATION_VOIP, &err);
    if (err != OPUS_OK) enc_ = nullptr;
    if (enc_ != nullptr) {
        opus_encoder_ctl(enc_, OPUS_SET_BITRATE(cfg.bitrate));
        opus_encoder_ctl(enc_, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
        opus_encoder_ctl(enc_, OPUS_SET_COMPLEXITY(5));        // cheap enough for low-end phones
        opus_encoder_ctl(enc_, OPUS_SET_INBAND_FEC(1));        // lets the receiver rebuild a lost frame
        opus_encoder_ctl(enc_, OPUS_SET_PACKET_LOSS_PERC(10));
        opus_encoder_ctl(enc_, OPUS_SET_DTX(0));
    }

    err = OPUS_OK;
    dec_ = opus_decoder_create(cfg.sampleRate, cfg.channels, &err);
    if (err != OPUS_OK) dec_ = nullptr;
    scratch_.reserve(1500);
}

VoiceEngine::~VoiceEngine() {
    if (enc_ != nullptr) opus_encoder_destroy(enc_);
    if (dec_ != nullptr) opus_decoder_destroy(dec_);
}

int VoiceEngine::encode(const int16_t* pcm, uint8_t* out, int maxOut) {
    if (enc_ == nullptr) return -1;
    return opus_encode(enc_, pcm, frameSamples_ / cfg_.channels, out, maxOut);
}

void VoiceEngine::pushPacket(uint16_t seq, const uint8_t* data, size_t len) {
    jitter_.push(seq, data, len);
}

int VoiceEngine::pullFrame(int16_t* pcmOut) {
    const int perChannel = frameSamples_ / cfg_.channels;
    auto silence = [&] { std::memset(pcmOut, 0, sizeof(int16_t) * frameSamples_); };
    auto conceal = [&]() -> int {
        if (dec_ == nullptr || !decodedOnce_) {
            silence();
            return 3;
        }
        int n = opus_decode(dec_, nullptr, 0, pcmOut, perChannel, 0);
        if (n < 0) n = 0;
        if (n < perChannel) std::memset(pcmOut + n * cfg_.channels, 0, sizeof(int16_t) * (perChannel - n) * cfg_.channels);
        return 3;
    };

    const JitterBuffer::Result r = jitter_.pop(scratch_);
    if (r == JitterBuffer::Result::Empty) {
        silence();
        return 0;
    }
    if (r == JitterBuffer::Result::Missing || dec_ == nullptr) return conceal();

    const bool fec = (r == JitterBuffer::Result::Fec);
    if (fec && !decodedOnce_) return conceal();  // FEC needs decoder history

    int n = opus_decode(dec_, scratch_.data(), static_cast<opus_int32>(scratch_.size()),
                        pcmOut, perChannel, fec ? 1 : 0);
    if (n < 0) return conceal();  // corrupt packet
    if (n < perChannel) {
        std::memset(pcmOut + n * cfg_.channels, 0, sizeof(int16_t) * (perChannel - n) * cfg_.channels);
    }
    decodedOnce_ = true;
    return fec ? 2 : 1;
}

void VoiceEngine::reset() {
    jitter_.reset();
    if (dec_ != nullptr) opus_decoder_ctl(dec_, OPUS_RESET_STATE);
    decodedOnce_ = false;
}

EngineStats VoiceEngine::stats() { return jitter_.stats(); }

}  // namespace meshcall
