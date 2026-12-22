#include <oboe/Oboe.h>
#include <opus.h>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <netinet/ip.h>
#include <sys/socket.h>
#include <unistd.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

namespace {
constexpr int kSampleRate = 48000;
constexpr int kChannels = 2;
constexpr int kDefaultFrameFrames = 240; // 5ms @ 48kHz
constexpr int kMaxFrameFrames = 960;     // 20ms @ 48kHz
constexpr int kMaxFrameSamples = kMaxFrameFrames * kChannels;
constexpr uint16_t kMagic = 0x5042;      // "PB" little-endian
constexpr uint8_t kFlagHello = 0x01;
constexpr uint8_t kFlagOpus = 0x03;
constexpr uint8_t kFlagPcm16 = 0x05;     // Lossless 48kHz/16-bit stereo (0ms codec delay)
constexpr uint8_t kFlagNack = 0x06;      // Selective UDP ARQ retransmission request
constexpr size_t kReorderSlots = 32;     // Power of 2 sequence window
constexpr int kUdpRecvBufBytes = 1048576; // 1 MB (matching SonoBus)

inline bool isPrivateOrLanIpv4(uint32_t networkOrderAddr) {
    const uint32_t ip = ntohl(networkOrderAddr);
    const uint8_t a = static_cast<uint8_t>((ip >> 24) & 0xFF);
    const uint8_t b = static_cast<uint8_t>((ip >> 16) & 0xFF);
    if (a == 10 || a == 127) return true;                          // 10.0.0.0/8, 127.0.0.0/8
    if (a == 192 && b == 168) return true;                         // 192.168.0.0/16
    if (a == 172 && b >= 16 && b <= 31) return true;               // 172.16.0.0/12
    if (a == 100 && b >= 64 && b <= 127) return true;              // 100.64.0.0/10 (Tailscale/CGNAT)
    return false;
}

inline float hermiteSample(float y0, float y1, float y2, float y3, float t) {
    const float c0 = y1;
    const float c1 = 0.5f * (y2 - y0);
    const float c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3;
    const float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
    return ((c3 * t + c2) * t + c1) * t + c0;
}

inline int64_t nowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

inline float softLimit(float x) {
    const float ax = std::abs(x);
    if (ax <= 0.90f) return x;
    const float excess = ax - 0.90f;
    const float shaped = 0.90f + 0.095f * (excess / (0.095f + excess));
    return x >= 0.0f ? shaped : -shaped;
}

template <size_t Capacity>
class SpscRingBuffer {
public:
    static_assert((Capacity & (Capacity - 1)) == 0, "Capacity must be power of two");

    size_t push(const float* data, size_t count) {
        const size_t w = writeIdx_.load(std::memory_order_relaxed);
        const size_t r = readIdx_.load(std::memory_order_acquire);
        const size_t freeSpace = Capacity - (w - r);
        const size_t toWrite = std::min(count, freeSpace);
        for (size_t i = 0; i < toWrite; ++i) {
            buffer_[(w + i) & (Capacity - 1)] = data[i];
        }
        writeIdx_.store(w + toWrite, std::memory_order_release);
        return toWrite;
    }

    size_t pop(float* out, size_t count) {
        const size_t r = readIdx_.load(std::memory_order_relaxed);
        const size_t w = writeIdx_.load(std::memory_order_acquire);
        const size_t avail = w - r;
        const size_t toRead = std::min(count, avail);
        for (size_t i = 0; i < toRead; ++i) {
            out[i] = buffer_[(r + i) & (Capacity - 1)];
        }
        readIdx_.store(r + toRead, std::memory_order_release);
        return toRead;
    }

    size_t available() const {
        return writeIdx_.load(std::memory_order_acquire) - readIdx_.load(std::memory_order_acquire);
    }

    void reset() {
        readIdx_.store(0, std::memory_order_relaxed);
        writeIdx_.store(0, std::memory_order_relaxed);
    }

private:
    std::array<float, Capacity> buffer_{};
    std::atomic<size_t> writeIdx_{0};
    std::atomic<size_t> readIdx_{0};
};

struct ReorderSlot {
    bool occupied = false;
    uint32_t seq = 0;
    uint8_t flags = 0;
    uint16_t frames = 0;
    uint16_t len = 0;
    std::array<uint8_t, 2048> payload{};
};
} // namespace

/**
 * PulseBridge v3.0.0 — Simple, Low-Lag, Zero-Crackle Oboe Engine
 * - Fixes MediaTek/Infinix 306ms AAudio buffer bloat (never multiplies large OEM bursts by 4!)
 * - Matches prime/drift target strictly above callback numFrames + 15ms (eliminates cyclic underruns!)
 * - Pure CELT music + 4-pt Hermite resampling + cosine fade-out/in + selective ARQ + Auto jitter
 */
class PulseOboeEngine : public oboe::AudioStreamDataCallback,
                        public oboe::AudioStreamErrorCallback {
public:
    ~PulseOboeEngine() override { stop(); }

    void setDefaultStreamValues(int sampleRate, int framesPerBurst) {
        if (sampleRate >= 8000 && sampleRate <= 192000) {
            oboe::DefaultStreamValues::SampleRate = sampleRate;
        }
        if (framesPerBurst >= 32 && framesPerBurst <= 4096) {
            oboe::DefaultStreamValues::FramesPerBurst = framesPerBurst;
        }
    }

    bool startReceiver(const std::string& pcIp, int controlPort, int speakerPort) {
        stop();

        targetIp_ = pcIp;
        controlPort_ = controlPort;
        speakerPort_ = speakerPort;
        primed_ = false;
        fracPhase_ = 0.0;
        driftStep_ = 1.0;
        fadeGain_ = 0.0f;
        pendingTrimFade_ = false;
        hL_.fill(0.0f);
        hR_.fill(0.0f);
        errHist_.fill(0);
        errHistIdx_ = 0;
        errHistCount_ = 0;
        lastPacketFrames_ = 480; // 10ms default (studio profile)
        const int64_t t0 = nowMs();
        lastAutoEventMs_ = t0;
        lastAutoStepDownMs_ = 0;
        if (autoJitter_.load(std::memory_order_relaxed)) {
            jitterMs_.store(35, std::memory_order_relaxed);
            autoFloorMs_.store(25, std::memory_order_relaxed);
        }

        rxPackets_.store(0, std::memory_order_relaxed);
        lostPackets_.store(0, std::memory_order_relaxed);
        arqRecoveredPackets_.store(0, std::memory_order_relaxed);
        fecRecoveredPackets_.store(0, std::memory_order_relaxed);
        reorderedPackets_.store(0, std::memory_order_relaxed);
        underrunCount_.store(0, std::memory_order_relaxed);
        activeCodecCode_.store(0, std::memory_order_relaxed);
        streamSampleRate_.store(0, std::memory_order_relaxed);
        streamBurstFrames_.store(0, std::memory_order_relaxed);
        streamBufferFrames_.store(0, std::memory_order_relaxed);
        streamXRuns_.store(0, std::memory_order_relaxed);
        streamApiCode_.store(0, std::memory_order_relaxed);
        streamFormatCode_.store(0, std::memory_order_relaxed);

        hasValidTargetIp_ = false;
        if (!targetIp_.empty()) {
            memset(&destAddr_, 0, sizeof(destAddr_));
            destAddr_.sin_family = AF_INET;
            destAddr_.sin_port = htons(controlPort_);
            hasValidTargetIp_ = (inet_pton(AF_INET, targetIp_.c_str(), &destAddr_.sin_addr) == 1);
        }

        if (hasValidTargetIp_) {
            helloSockFd_ = socket(AF_INET, SOCK_DGRAM, 0);
            if (helloSockFd_ >= 0) {
                int tos = 0xB8; // DSCP EF (low-delay Wi-Fi WMM priority)
                setsockopt(helloSockFd_, IPPROTO_IP, IP_TOS, &tos, sizeof(tos));
            }
        }

        speakerSockFd_ = socket(AF_INET, SOCK_DGRAM, 0);
        if (speakerSockFd_ < 0) {
            stop();
            return false;
        }
        int reuse = 1;
        setsockopt(speakerSockFd_, SOL_SOCKET, SO_REUSEADDR, &reuse, sizeof(reuse));
        int rcvBuf = kUdpRecvBufBytes;
        setsockopt(speakerSockFd_, SOL_SOCKET, SO_RCVBUF, &rcvBuf, sizeof(rcvBuf));
        timeval tv{0, 5000}; // 5ms timeout drives timely reorder flush without premature PLC
        setsockopt(speakerSockFd_, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

        sockaddr_in bindAddr{};
        bindAddr.sin_family = AF_INET;
        bindAddr.sin_addr.s_addr = INADDR_ANY;
        bindAddr.sin_port = htons(speakerPort_);
        if (bind(speakerSockFd_, reinterpret_cast<sockaddr*>(&bindAddr), sizeof(bindAddr)) < 0) {
            stop();
            return false;
        }

        int err = 0;
        decoder_ = opus_decoder_create(kSampleRate, kChannels, &err);
        if (!decoder_ || err != OPUS_OK) {
            stop();
            return false;
        }

        running_.store(true, std::memory_order_release);

        if (!openSpeakerStream()) {
            stop();
            return false;
        }

        speakerThread_ = std::thread([this]() { runReceiverLoop(); });
        if (hasValidTargetIp_ && helloSockFd_ >= 0) {
            helloThread_ = std::thread([this]() { runHelloLoop(); });
        }
        return true;
    }

    void stop() {
        running_.store(false, std::memory_order_release);

        if (speakerSockFd_ >= 0) shutdown(speakerSockFd_, SHUT_RDWR);
        if (helloSockFd_ >= 0) shutdown(helloSockFd_, SHUT_RDWR);

        if (helloThread_.joinable()) helloThread_.join();
        if (speakerThread_.joinable()) speakerThread_.join();

        closeSpeakerStream();

        if (speakerSockFd_ >= 0) { close(speakerSockFd_); speakerSockFd_ = -1; }
        if (helloSockFd_ >= 0) { close(helloSockFd_); helloSockFd_ = -1; }

        if (decoder_) {
            opus_decoder_destroy(decoder_);
            decoder_ = nullptr;
        }

        speakerRing_.reset();
        levelX1000_.store(0, std::memory_order_relaxed);
        streamActive_.store(false, std::memory_order_relaxed);
        activeCodecCode_.store(0, std::memory_order_relaxed);
    }

    void setMuted(bool muted) { muted_.store(muted, std::memory_order_relaxed); }
    void setVolume(int pct) { volumePct_.store(std::clamp(pct, 0, 200), std::memory_order_relaxed); }
    // Pass ms == 0 to enable SonoBus-style Auto-Full adaptive jitter buffer (starts at 35ms)
    void setJitterBufferMs(int ms) {
        if (ms <= 0) {
            autoJitter_.store(true, std::memory_order_relaxed);
            jitterMs_.store(35, std::memory_order_relaxed);
            autoFloorMs_.store(25, std::memory_order_relaxed);
            lastAutoEventMs_ = nowMs();
            lastAutoStepDownMs_ = 0;
        } else {
            autoJitter_.store(false, std::memory_order_relaxed);
            jitterMs_.store(std::clamp(ms, 15, 100), std::memory_order_relaxed);
        }
    }
    void setOutputMode(int mode) {
        const int clamped = std::clamp(mode, 0, 2);
        const int prev = outputMode_.exchange(clamped, std::memory_order_relaxed);
        if (prev != clamped && running_.load(std::memory_order_acquire)) {
            requestStreamRestart();
        }
    }
    void setActiveOutputIsBluetooth(bool isBt) {
        const bool prev = activeOutputIsBt_.exchange(isBt, std::memory_order_relaxed);
        if (prev != isBt && outputMode_.load(std::memory_order_relaxed) == 0 && running_.load(std::memory_order_acquire)) {
            requestStreamRestart();
        }
    }
    void setExternalOutputAllowed(bool allowed, int deviceId) {
        const int prevId = preferredDeviceId_.exchange(deviceId, std::memory_order_relaxed);
        externalOutputAllowed_.store(allowed, std::memory_order_relaxed);
        // Trigger clean reconnect if Bluetooth target device switched while streaming
        if (allowed && deviceId > 0 && prevId != 0 && prevId != deviceId && running_.load(std::memory_order_acquire)) {
            requestStreamRestart();
        }
    }
    void requestLatencyReset() { resetLatencyRequested_.store(true, std::memory_order_relaxed); }
    void requestStreamRestart() { restartStreamRequested_.store(true, std::memory_order_relaxed); }

    bool isRunning() const { return running_.load(std::memory_order_relaxed); }
    bool isStreamActive() const { return streamActive_.load(std::memory_order_relaxed); }
    int getLevelPercent() const { return levelX1000_.load(std::memory_order_relaxed) / 10; }
    int getRxPackets() const { return rxPackets_.load(std::memory_order_relaxed); }
    int getLostPackets() const { return lostPackets_.load(std::memory_order_relaxed); }
    int getFecRecoveredPackets() const { return arqRecoveredPackets_.load(std::memory_order_relaxed); }
    int getArqRecoveredPackets() const { return arqRecoveredPackets_.load(std::memory_order_relaxed); }
    int getEffectiveJitterMs() const { return jitterMs_.load(std::memory_order_relaxed); }
    int getReorderedPackets() const { return reorderedPackets_.load(std::memory_order_relaxed); }
    int getUnderrunCount() const { return underrunCount_.load(std::memory_order_relaxed); }
    int getActiveCodecCode() const { return activeCodecCode_.load(std::memory_order_relaxed); } // 0=Wait, 1=Opus, 2=PCM16
    int getStreamSampleRate() const { return streamSampleRate_.load(std::memory_order_relaxed); }
    int getStreamBurstFrames() const { return streamBurstFrames_.load(std::memory_order_relaxed); }
    int getStreamBufferFrames() const { return streamBufferFrames_.load(std::memory_order_relaxed); }
    int getStreamXRunCount() const { return streamXRuns_.load(std::memory_order_relaxed); }
    int getStreamApiCode() const { return streamApiCode_.load(std::memory_order_relaxed); }       // 1=AAudio, 2=OpenSL
    int getStreamFormatCode() const { return streamFormatCode_.load(std::memory_order_relaxed); } // 1=Float32, 2=PCM16

    // Strictly real-time callback: zero mutexes, zero allocations, zero sleeps, zero I/O
    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* audioStream,
        void* audioData,
        int32_t numFrames
    ) override {
        if (!running_.load(std::memory_order_acquire)) {
            return oboe::DataCallbackResult::Stop;
        }

        if (latencyTuner_) {
            if (resetLatencyRequested_.exchange(false, std::memory_order_relaxed)) {
                latencyTuner_->requestReset();
            }
            latencyTuner_->tune();
            if (audioStream) {
                streamBufferFrames_.store(audioStream->getBufferSizeInFrames(), std::memory_order_relaxed);
                auto xr = audioStream->getXRunCount();
                if (xr) {
                    streamXRuns_.store(xr.value(), std::memory_order_relaxed);
                }
            }
        }

        if (speakerIsInt16_.load(std::memory_order_relaxed)) {
            float scratch[1024];
            auto* out16 = static_cast<int16_t*>(audioData);
            int32_t offset = 0;
            while (offset < numFrames) {
                const int32_t chunk = std::min<int32_t>(numFrames - offset, 512);
                renderSpeakerFrames(scratch, chunk);
                for (int32_t i = 0; i < chunk * kChannels; ++i) {
                    const float clamped = std::clamp(scratch[i], -1.0f, 1.0f);
                    out16[offset * kChannels + i] = static_cast<int16_t>(clamped * 32767.0f);
                }
                offset += chunk;
            }
        } else {
            renderSpeakerFrames(static_cast<float*>(audioData), numFrames);
        }
        return oboe::DataCallbackResult::Continue;
    }

    // Per Oboe TechNote_Disconnect & TechNote_HowToAvoidCrashes:
    // Handle ALL error codes (including Android 11 ErrorTimeout) and never reset() stream mid-close
    void onErrorAfterClose(oboe::AudioStream* stream, oboe::Result /*error*/) override {
        streamActive_.store(false, std::memory_order_relaxed);
        if (!running_.load(std::memory_order_acquire)) return;
        bool expected = false;
        if (!reconnecting_.compare_exchange_strong(expected, true)) return;

        usleep(120000);
        if (running_.load(std::memory_order_acquire)) {
            openSpeakerStream(stream);
        }
        reconnecting_.store(false, std::memory_order_release);
    }

private:
    void renderSpeakerFrames(float* samples, int32_t numFrames) {
        const size_t totalSamples = static_cast<size_t>(numFrames) * kChannels;
        const float targetGain = muted_.load(std::memory_order_relaxed)
                                     ? 0.0f
                                     : static_cast<float>(volumePct_.load(std::memory_order_relaxed)) / 100.0f;
        constexpr float kFadeStep = 1.0f / 64.0f; // 1.33ms smooth click-free ramp

        if (!externalOutputAllowed_.load(std::memory_order_relaxed)) {
            float discard[kMaxFrameSamples];
            while (speakerRing_.available() >= kMaxFrameSamples) {
                speakerRing_.pop(discard, kMaxFrameSamples);
            }
            primed_ = false;
            fadeGain_ = 0.0f;
            std::fill(samples, samples + totalSamples, 0.0f);
            levelX1000_.store(0, std::memory_order_relaxed);
            return;
        }

        const size_t jitterSamples = static_cast<size_t>(jitterMs_.load(std::memory_order_relaxed)) * 48 * kChannels;
        // CRITICAL: Always keep prime & drift target safely above 1 full audio callback (numFrames)
        // + 15ms headroom so large Bluetooth/OEM callbacks (e.g. 76ms on MediaTek) never drain the
        // ring buffer on frame 1 (kills cyclic Underrun crackle!).
        const size_t callbackHeadroom = static_cast<size_t>(numFrames) * kChannels + static_cast<size_t>(48 * 15 * kChannels);
        const size_t targetSamples = std::max(jitterSamples, callbackHeadroom);
        const size_t maxBacklogSamples = targetSamples + static_cast<size_t>(48 * 180 * kChannels);
        size_t avail = speakerRing_.available();
        if (avail > maxBacklogSamples) {
            pendingTrimFade_ = true;
        }

        if (pendingTrimFade_) {
            // Smoothly fade down to silence before discarding stale burst lag (zero click!)
            float peak = 0.0f;
            for (int32_t f = 0; f < numFrames; ++f) {
                fadeGain_ = std::max(0.0f, fadeGain_ - kFadeStep);
                const float g = fadeGain_ * targetGain;
                const float l = softLimit(hL_[1] * g);
                const float r = softLimit(hR_[1] * g);
                samples[f * 2] = l;
                samples[f * 2 + 1] = r;
                peak = std::max(peak, std::max(std::abs(l), std::abs(r)));
            }
            if (fadeGain_ <= 0.0001f) {
                const size_t keepTarget = targetSamples + static_cast<size_t>(48 * 15 * kChannels);
                float discard[kMaxFrameSamples];
                while (speakerRing_.available() > keepTarget && speakerRing_.available() >= kMaxFrameSamples) {
                    if (speakerRing_.pop(discard, kMaxFrameSamples) == 0) break;
                }
                pendingTrimFade_ = false;
                primed_ = false;
                driftStep_ = 1.0;
                errHistCount_ = 0;
            }
            levelX1000_.store(static_cast<int>(std::min(1.0f, peak) * 1000.0f), std::memory_order_relaxed);
            return;
        }

        if (!primed_) {
            if (avail < targetSamples) {
                // Smoothly finish fading any residual sample down to zero (holds hL_[1] matching Hermite t=0!)
                for (int32_t f = 0; f < numFrames; ++f) {
                    fadeGain_ = std::max(0.0f, fadeGain_ - kFadeStep);
                    const float g = fadeGain_ * targetGain;
                    samples[f * 2] = softLimit(hL_[1] * g);
                    samples[f * 2 + 1] = softLimit(hR_[1] * g);
                }
                if (fadeGain_ <= 0.0001f) {
                    levelX1000_.store(0, std::memory_order_relaxed);
                }
                return;
            }
            primed_ = true;
            driftStep_ = 1.0;
        }

        // Snapcast-style median-filtered clock-drift lock around targetSamples:
        // Ignore transient single-burst spikes; only slew up to +/-500 ppm (+/-0.86 cents)
        // when the 9-callback median buffer error exceeds the +/-15ms deadband.
        const ssize_t rawError = static_cast<ssize_t>(avail) - static_cast<ssize_t>(targetSamples);
        errHist_[errHistIdx_] = rawError;
        errHistIdx_ = (errHistIdx_ + 1) % errHist_.size();
        if (errHistCount_ < errHist_.size()) ++errHistCount_;
        std::array<ssize_t, 9> sortedErr = errHist_;
        const size_t mid = errHistCount_ / 2;
        std::nth_element(sortedErr.begin(), sortedErr.begin() + mid, sortedErr.begin() + errHistCount_);
        const ssize_t medianError = sortedErr[mid];

        const ssize_t deadband = static_cast<ssize_t>(48 * 15 * kChannels);
        double targetStep = 1.0;
        if (medianError > deadband) {
            const double excessMs = static_cast<double>(medianError - deadband) / (48.0 * kChannels);
            targetStep = 1.0 + std::min(0.0005, excessMs * 0.000006);
        } else if (medianError < -deadband) {
            const double deficitMs = static_cast<double>(-medianError - deadband) / (48.0 * kChannels);
            targetStep = 1.0 - std::min(0.0005, deficitMs * 0.000006);
        }
        driftStep_ += (targetStep - driftStep_) * 0.05;

        float peak = 0.0f;
        bool underrunHit = false;
        for (int32_t f = 0; f < numFrames; ++f) {
            while (!underrunHit && fracPhase_ >= 1.0) {
                float pair[2]{0.0f, 0.0f};
                if (speakerRing_.pop(pair, 2) == 2) {
                    hL_[0] = hL_[1]; hL_[1] = hL_[2]; hL_[2] = hL_[3]; hL_[3] = pair[0];
                    hR_[0] = hR_[1]; hR_[1] = hR_[2]; hR_[2] = hR_[3]; hR_[3] = pair[1];
                } else {
                    underrunHit = true;
                    primed_ = false;
                    underrunCount_.fetch_add(1, std::memory_order_relaxed);
                    break;
                }
                fracPhase_ -= 1.0;
            }
            if (underrunHit) {
                fadeGain_ = std::max(0.0f, fadeGain_ - kFadeStep);
            } else {
                fadeGain_ = std::min(1.0f, fadeGain_ + kFadeStep);
            }
            const float g = fadeGain_ * targetGain;
            const float t = static_cast<float>(std::clamp(fracPhase_, 0.0, 1.0));
            const float l = softLimit(hermiteSample(hL_[0], hL_[1], hL_[2], hL_[3], t) * g);
            const float r = softLimit(hermiteSample(hR_[0], hR_[1], hR_[2], hR_[3], t) * g);
            samples[f * 2] = l;
            samples[f * 2 + 1] = r;
            peak = std::max(peak, std::max(std::abs(l), std::abs(r)));
            if (!underrunHit) {
                fracPhase_ += driftStep_;
            }
        }
        levelX1000_.store(static_cast<int>(std::min(1.0f, peak) * 1000.0f), std::memory_order_relaxed);
    }

    bool tryOpenSpeaker(oboe::AudioApi api, oboe::AudioFormat fmt, oboe::PerformanceMode perf, int deviceId, int minBurstMult) {
        std::shared_ptr<oboe::AudioStream> candidate;
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setAudioApi(api)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setPerformanceMode(perf)
            ->setFormat(fmt)
            ->setChannelCount(oboe::ChannelCount::Stereo)
            ->setSampleRate(kSampleRate)
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::High)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Music)
            ->setSpatializationBehavior(oboe::SpatializationBehavior::Never)
            ->setDataCallback(this)
            ->setErrorCallback(this);
        if (deviceId > 0) {
            builder.setDeviceId(deviceId);
        }

        if (builder.openStream(candidate) != oboe::Result::OK || !candidate) {
            return false;
        }

        const int32_t burst = candidate->getFramesPerBurst();
        if (burst > 0) {
            // CRITICAL FIX for 306ms delay on MediaTek/Infinix Bluetooth A2DP!
            // Small bursts (4-20ms) get doubled up to a 30-50ms floor; large OEM bursts (>40ms)
            // stay at 1-2 bursts capped strictly so burst*4 never bloats hardware delay to 300ms+.
            int32_t desired = burst * minBurstMult;
            if (minBurstMult >= 4) {
                if (burst > 1920) {
                    desired = burst; // Large OEM burst (e.g. 76ms on Infinix) -> keep 1x burst!
                } else {
                    desired = std::clamp<int32_t>(burst * 2, 1440, 2400); // 30-50ms safe floor
                }
            } else {
                desired = std::min<int32_t>(desired, 1920); // cap low-latency at 40ms
            }
            const int32_t cap = candidate->getBufferCapacityInFrames();
            candidate->setBufferSizeInFrames(cap > 0 ? std::min(desired, cap) : desired);
        }

        // Assign format, tuner, and stream strictly BEFORE requestStart() so zero races occur inside onAudioReady()
        const bool isInt16 = (candidate->getFormat() == oboe::AudioFormat::I16);
        speakerIsInt16_.store(isInt16, std::memory_order_relaxed);
        {
            std::lock_guard<std::mutex> lock(streamMutex_);
            // Use dynamic LatencyTuner only in Low-Latency mode; keep BT/Safe buffer rock-steady to prevent crackle
            if (candidate->getAudioApi() == oboe::AudioApi::AAudio && perf == oboe::PerformanceMode::LowLatency) {
                latencyTuner_ = std::make_unique<oboe::LatencyTuner>(*candidate);
            } else {
                latencyTuner_.reset();
            }
            speakerStream_ = candidate;
        }

        if (candidate->requestStart() != oboe::Result::OK) {
            std::lock_guard<std::mutex> lock(streamMutex_);
            latencyTuner_.reset();
            speakerStream_.reset();
            candidate->close();
            return false;
        }

        streamSampleRate_.store(candidate->getSampleRate(), std::memory_order_relaxed);
        streamBurstFrames_.store(burst, std::memory_order_relaxed);
        streamBufferFrames_.store(candidate->getBufferSizeInFrames(), std::memory_order_relaxed);
        streamApiCode_.store(candidate->getAudioApi() == oboe::AudioApi::AAudio ? 1 : 2, std::memory_order_relaxed);
        streamFormatCode_.store(isInt16 ? 2 : 1, std::memory_order_relaxed);
        streamActive_.store(true, std::memory_order_relaxed);
        return true;
    }

    bool openSpeakerStream(oboe::AudioStream* alreadyClosedStream = nullptr) {
        // Strictly stop/close any prior stream FIRST so only one onAudioReady callback thread can ever exist
        closeSpeakerStream(alreadyClosedStream);

        const int targetId = preferredDeviceId_.load(std::memory_order_relaxed);
        const int mode = outputMode_.load(std::memory_order_relaxed);
        const bool isBt = activeOutputIsBt_.load(std::memory_order_relaxed);

        // Mode 0 = Auto (BT TWS -> None + burst*4 safe floor; Wired -> LowLatency + burst*2)
        // Mode 1 = Safe / No Crackle (OpenSL ES + None + burst*4 — AudioRelay's OEM static fix)
        // Mode 2 = Force Low-Latency (AAudio LowLatency + burst*2)
        const bool useSafeMode = (mode == 1) || (mode == 0 && isBt);
        const int burstMult = useSafeMode ? 4 : 2;
        const oboe::PerformanceMode primaryPerf = useSafeMode ? oboe::PerformanceMode::None : oboe::PerformanceMode::LowLatency;
        const oboe::AudioApi primaryApi = (mode == 1) ? oboe::AudioApi::OpenSLES : oboe::AudioApi::AAudio;

        bool ok = false;
        auto attemptDevice = [&](int id) -> bool {
            if (tryOpenSpeaker(primaryApi, oboe::AudioFormat::Float, primaryPerf, id, burstMult)) return true;
            if (tryOpenSpeaker(primaryApi, oboe::AudioFormat::I16, primaryPerf, id, burstMult)) return true;
            if (tryOpenSpeaker(oboe::AudioApi::Unspecified, oboe::AudioFormat::Float, oboe::PerformanceMode::None, id, 4)) return true;
            if (tryOpenSpeaker(oboe::AudioApi::Unspecified, oboe::AudioFormat::I16, oboe::PerformanceMode::None, id, 4)) return true;
            return false;
        };

        if (targetId > 0) {
            ok = attemptDevice(targetId);
        }
        if (!ok) {
            ok = attemptDevice(oboe::kUnspecified);
        }
        if (!ok) {
            streamActive_.store(false, std::memory_order_relaxed);
        }
        return ok;
    }

    void closeSpeakerStream(oboe::AudioStream* alreadyClosedStream = nullptr) {
        std::shared_ptr<oboe::AudioStream> oldStream;
        {
            std::lock_guard<std::mutex> lock(streamMutex_);
            oldStream = std::move(speakerStream_);
            latencyTuner_.reset();
        }
        if (oldStream && oldStream.get() != alreadyClosedStream) {
            oldStream->requestStop();
            oldStream->close();
        }
        streamActive_.store(false, std::memory_order_relaxed);
    }

    void runHelloLoop() {
        uint8_t hello[11]{};
        std::memcpy(hello, &kMagic, 2);
        hello[10] = kFlagHello;
        while (running_.load(std::memory_order_acquire)) {
            sendto(
                helloSockFd_,
                hello,
                sizeof(hello),
                0,
                reinterpret_cast<sockaddr*>(&destAddr_),
                sizeof(destAddr_)
            );
            for (int i = 0; i < 10 && running_.load(std::memory_order_acquire); ++i) {
                usleep(50000);
            }
        }
    }

    void decodeAndPush(const ReorderSlot& slot, float* pcm) {
        if (slot.flags == kFlagPcm16) {
            // Lossless uncompressed 48kHz / 16-bit stereo PCM (0.0ms codec latency)
            const size_t sampleCount = static_cast<size_t>(slot.len) / 2;
            const size_t clamped = std::min(sampleCount, static_cast<size_t>(kMaxFrameSamples));
            for (size_t i = 0; i < clamped; ++i) {
                int16_t s = 0;
                std::memcpy(&s, slot.payload.data() + (i * 2), 2);
                pcm[i] = static_cast<float>(s) / 32768.0f;
            }
            speakerRing_.push(pcm, clamped);
            activeCodecCode_.store(2, std::memory_order_relaxed);
            rxPackets_.fetch_add(1, std::memory_order_relaxed);
            return;
        }

        if (slot.flags == kFlagOpus) {
            int decodedFrames = opus_decode_float(
                decoder_,
                slot.payload.data(),
                static_cast<opus_int32>(slot.len),
                pcm,
                kMaxFrameFrames,
                0
            );
            if (decodedFrames > 0) {
                lastPacketFrames_ = std::clamp(decodedFrames, 120, kMaxFrameFrames);
                speakerRing_.push(pcm, static_cast<size_t>(decodedFrames) * kChannels);
                activeCodecCode_.store(1, std::memory_order_relaxed);
                rxPackets_.fetch_add(1, std::memory_order_relaxed);
            }
        }
    }

    void sendNack(uint32_t startSeq, uint16_t count) {
        if (!hasValidTargetIp_ || helloSockFd_ < 0) return;
        uint8_t nack[11]{};
        std::memcpy(nack, &kMagic, 2);
        std::memcpy(nack + 2, &startSeq, 4);
        const uint16_t clamped = std::clamp<uint16_t>(count, 1, 4);
        std::memcpy(nack + 6, &clamped, 2);
        nack[10] = kFlagNack;
        sendto(
            helloSockFd_,
            nack,
            sizeof(nack),
            0,
            reinterpret_cast<sockaddr*>(&destAddr_),
            sizeof(destAddr_)
        );
    }

    void notifyAutoJitterDrop(int64_t now) {
        if (!autoJitter_.load(std::memory_order_relaxed)) return;
        if ((now - lastAutoEventMs_) < 500) return; // Rate-limit: max 1 step-up per 500ms
        int cur = jitterMs_.load(std::memory_order_relaxed);
        const int next = std::min(85, cur + 10);
        jitterMs_.store(next, std::memory_order_relaxed);
        if (lastAutoStepDownMs_ > 0 && (now - lastAutoStepDownMs_) < 2000) {
            autoFloorMs_.store(std::max(autoFloorMs_.load(std::memory_order_relaxed), next), std::memory_order_relaxed);
        }
        lastAutoEventMs_ = now;
    }

    void runReceiverLoop() {
        std::array<ReorderSlot, kReorderSlots> slots{};
        uint8_t packet[2048];
        float pcm[kMaxFrameSamples];
        bool initialized = false;
        uint32_t nextSeq = 0;
        uint32_t highestSeq = 0;
        int64_t waitStartMs = 0;
        uint32_t lastNackSeq = 0;
        uint16_t lastNackCount = 0;
        int64_t lastNackSentMs = 0;
        int prevUnderruns = 0;

        auto resetReorder = [&](uint32_t startSeq) {
            for (auto& s : slots) s.occupied = false;
            nextSeq = startSeq;
            highestSeq = startSeq;
            waitStartMs = 0;
            lastNackCount = 0;
            initialized = true;
        };

        uint32_t lockedSenderAddr = 0;
        bool hasLockedSender = false;

        while (running_.load(std::memory_order_acquire)) {
            if (restartStreamRequested_.exchange(false, std::memory_order_relaxed)) {
                openSpeakerStream();
            }

            sockaddr_in srcAddr{};
            socklen_t srcLen = sizeof(srcAddr);
            ssize_t len = recvfrom(
                speakerSockFd_,
                packet,
                sizeof(packet),
                0,
                reinterpret_cast<sockaddr*>(&srcAddr),
                &srcLen
            );
            if (len > 11) {
                // Personal Wi-Fi hardening: lock incoming audio to selected PC IP (or first private LAN sender)
                if (srcAddr.sin_family != AF_INET) {
                    continue;
                }
                const uint32_t fromIp = srcAddr.sin_addr.s_addr;
                if (hasValidTargetIp_) {
                    if (fromIp != destAddr_.sin_addr.s_addr) {
                        continue;
                    }
                } else {
                    if (!isPrivateOrLanIpv4(fromIp)) {
                        continue;
                    }
                    if (!hasLockedSender) {
                        lockedSenderAddr = fromIp;
                        hasLockedSender = true;
                    } else if (fromIp != lockedSenderAddr) {
                        continue;
                    }
                }

                uint16_t magic = 0;
                std::memcpy(&magic, packet, 2);
                if (magic == kMagic) {
                    const uint8_t flags = packet[10];
                    if (flags == kFlagOpus || flags == kFlagPcm16) {
                        uint32_t seq = 0;
                        std::memcpy(&seq, packet + 2, 4);
                        uint16_t pktFrames = 0;
                        std::memcpy(&pktFrames, packet + 6, 2);
                        const uint16_t payloadLen = static_cast<uint16_t>(std::min<ssize_t>(len - 11, 2048));

                        if (!initialized) {
                            resetReorder(seq);
                        } else {
                            const int32_t diffFromNext = static_cast<int32_t>(seq - nextSeq);
                            if (diffFromNext < -1000 || diffFromNext > 24) {
                                // Sender restarted or major jump -> re-sync cleanly
                                resetReorder(seq);
                            } else if (diffFromNext < 0) {
                                // Already played/expired late packet
                                continue;
                            } else if (diffFromNext > 0 && !slots[nextSeq & (kReorderSlots - 1)].occupied) {
                                // Track gap arrival; if nextSeq fills later before timeout it was reordered
                            }
                        }

                        ReorderSlot& dst = slots[seq & (kReorderSlots - 1)];
                        const bool closingGap = (initialized && seq == nextSeq &&
                                                 static_cast<int32_t>(highestSeq - nextSeq) > 0);
                        dst.occupied = true;
                        dst.seq = seq;
                        dst.flags = flags;
                        dst.frames = (pktFrames >= 120 && pktFrames <= kMaxFrameFrames) ? pktFrames : lastPacketFrames_;
                        dst.len = payloadLen;
                        std::memcpy(dst.payload.data(), packet + 11, payloadLen);

                        if (static_cast<int32_t>(seq - highestSeq) > 0) {
                            highestSeq = seq;
                        }
                        if (closingGap) {
                            if (lastNackCount > 0 &&
                                static_cast<int32_t>(seq - lastNackSeq) >= 0 &&
                                static_cast<int32_t>(seq - lastNackSeq) < static_cast<int32_t>(lastNackCount)) {
                                arqRecoveredPackets_.fetch_add(1, std::memory_order_relaxed);
                            } else {
                                reorderedPackets_.fetch_add(1, std::memory_order_relaxed);
                            }
                        }
                    }
                }
            }

            if (!initialized) continue;

            // SonoBus-style Auto-Full jitter control: react to real underruns & step down cleanly
            const int64_t loopNow = nowMs();
            const int curUnderruns = underrunCount_.load(std::memory_order_relaxed);
            if (curUnderruns > prevUnderruns) {
                prevUnderruns = curUnderruns;
                notifyAutoJitterDrop(loopNow);
            } else if (autoJitter_.load(std::memory_order_relaxed) && (loopNow - lastAutoEventMs_) >= 10000) {
                const int curJit = jitterMs_.load(std::memory_order_relaxed);
                const int floorJit = autoFloorMs_.load(std::memory_order_relaxed);
                if (curJit > floorJit) {
                    jitterMs_.store(std::max(floorJit, curJit - 5), std::memory_order_relaxed);
                    lastAutoStepDownMs_ = loopNow;
                }
                lastAutoEventMs_ = loopNow;
            }

            // Drain in-order packets and apply real Opus In-Band FEC / PLC on missing gaps
            while (true) {
                ReorderSlot& cur = slots[nextSeq & (kReorderSlots - 1)];
                if (cur.occupied && cur.seq == nextSeq) {
                    decodeAndPush(cur, pcm);
                    cur.occupied = false;
                    ++nextSeq;
                    waitStartMs = 0;
                    continue;
                }

                const int32_t gapAhead = static_cast<int32_t>(highestSeq - nextSeq);
                if (gapAhead <= 0) {
                    waitStartMs = 0;
                    break;
                }

                const int64_t now = nowMs();
                if (waitStartMs == 0) {
                    waitStartMs = now;
                    // Fire immediate 1-shot selective ARQ NACK so missing packet arrives before PLC
                    const uint16_t askCount = static_cast<uint16_t>(std::clamp<int32_t>(gapAhead, 1, 4));
                    if (nextSeq != lastNackSeq || (now - lastNackSentMs) >= 12) {
                        sendNack(nextSeq, askCount);
                        lastNackSeq = nextSeq;
                        lastNackCount = askCount;
                        lastNackSentMs = now;
                    }
                    break;
                }
                const int64_t pktMs = std::max(5, lastPacketFrames_ / 48);
                const int64_t targetJitter = jitterMs_.load(std::memory_order_relaxed);
                const int64_t maxWaitMs = std::clamp<int64_t>(std::max<int64_t>(pktMs * 2 + 12, targetJitter - 5), 24, 70);
                if ((now - waitStartMs) < maxWaitMs && gapAhead < 8) {
                    break;
                }

                // Pure CELT music stream: never invoke decode_fec=1 (CELT carries no LBRR FEC).
                // Use smooth Opus PLC only for genuine timed-out packet loss, or quiet concealment for PCM16.
                if (activeCodecCode_.load(std::memory_order_relaxed) == 1) {
                    int plcFrames = opus_decode_float(decoder_, nullptr, 0, pcm, lastPacketFrames_, 0);
                    if (plcFrames > 0) {
                        speakerRing_.push(pcm, static_cast<size_t>(plcFrames) * kChannels);
                    }
                } else {
                    const size_t zeroSamples = static_cast<size_t>(std::clamp(lastPacketFrames_, 120, kMaxFrameFrames)) * kChannels;
                    std::fill(pcm, pcm + zeroSamples, 0.0f);
                    speakerRing_.push(pcm, zeroSamples);
                }
                lostPackets_.fetch_add(1, std::memory_order_relaxed);
                notifyAutoJitterDrop(now);

                cur.occupied = false;
                ++nextSeq;
                waitStartMs = 0;
            }
        }
    }

    std::mutex streamMutex_;
    std::shared_ptr<oboe::AudioStream> speakerStream_;
    std::unique_ptr<oboe::LatencyTuner> latencyTuner_;
    OpusDecoder* decoder_ = nullptr;

    int helloSockFd_ = -1;
    int speakerSockFd_ = -1;
    sockaddr_in destAddr_{};
    std::string targetIp_;
    bool hasValidTargetIp_ = false;
    int controlPort_ = 59150;
    int speakerPort_ = 59151;
    std::atomic<bool> speakerIsInt16_{false};
    int lastPacketFrames_ = kDefaultFrameFrames;

    std::atomic<bool> running_{false};
    std::atomic<bool> streamActive_{false};
    std::atomic<bool> reconnecting_{false};
    std::atomic<bool> resetLatencyRequested_{false};
    std::atomic<bool> restartStreamRequested_{false};
    std::atomic<bool> muted_{false};
    std::atomic<bool> externalOutputAllowed_{false};
    std::atomic<int> preferredDeviceId_{0};
    std::atomic<int> volumePct_{100};
    std::atomic<bool> autoJitter_{true};
    std::atomic<int> jitterMs_{35};
    std::atomic<int> autoFloorMs_{25};
    std::atomic<int> outputMode_{0}; // 0=Auto (BT Safe/Wired LL), 1=Safe (OpenSL ES), 2=Low-Latency
    std::atomic<bool> activeOutputIsBt_{true};
    std::atomic<int> levelX1000_{0};

    std::atomic<int> rxPackets_{0};
    std::atomic<int> lostPackets_{0};
    std::atomic<int> arqRecoveredPackets_{0};
    std::atomic<int> fecRecoveredPackets_{0};
    std::atomic<int> reorderedPackets_{0};
    std::atomic<int> underrunCount_{0};
    std::atomic<int> activeCodecCode_{0};
    std::atomic<int> streamSampleRate_{0};
    std::atomic<int> streamBurstFrames_{0};
    std::atomic<int> streamBufferFrames_{0};
    std::atomic<int> streamXRuns_{0};
    std::atomic<int> streamApiCode_{0};
    std::atomic<int> streamFormatCode_{0};

    SpscRingBuffer<65536> speakerRing_;
    std::thread helloThread_;
    std::thread speakerThread_;

    bool primed_ = false;
    bool pendingTrimFade_ = false;
    double fracPhase_ = 0.0;
    double driftStep_ = 1.0;
    float fadeGain_ = 0.0f;
    int64_t lastAutoEventMs_ = 0;
    int64_t lastAutoStepDownMs_ = 0;
    std::array<float, 4> hL_{};
    std::array<float, 4> hR_{};
    std::array<ssize_t, 9> errHist_{};
    size_t errHistIdx_ = 0;
    size_t errHistCount_ = 0;
};
