#include <oboe/Oboe.h>
#include <opus.h>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstring>
#include <memory>
#include <string>
#include <thread>

namespace {
constexpr int kSampleRate = 48000;
constexpr int kChannels = 2;
constexpr int kDefaultFrameFrames = 240; // 5ms
constexpr int kMaxFrameFrames = 960;     // 20ms @ 48kHz
constexpr int kMaxFrameSamples = kMaxFrameFrames * kChannels;
constexpr uint16_t kMagic = 0x5042;
constexpr uint8_t kFlagHello = 0x01;
constexpr uint8_t kFlagOpus = 0x03;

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
} // namespace

class PulseOboeEngine : public oboe::AudioStreamDataCallback,
                        public oboe::AudioStreamErrorCallback {
public:
    ~PulseOboeEngine() { stop(); }

    bool startEngineEx(
        bool enableMic,
        bool enableSpeaker,
        const std::string& pcIp,
        int micPort,
        int speakerPort,
        bool externalAudioTrack
    ) {
        return startEngine(enableMic, enableSpeaker, pcIp, micPort, speakerPort, externalAudioTrack);
    }

    bool startMicToPc(const std::string& pcIp, int micPort) {
        return startEngine(true, false, pcIp, micPort, 59151, false);
    }

    bool startPcToSpeaker(int speakerPort) {
        return startEngine(false, true, "", 59150, speakerPort, false);
    }

    bool startDuplex(const std::string& pcIp, int micPort, int speakerPort) {
        return startEngine(true, true, pcIp, micPort, speakerPort, false);
    }

    void setMuted(bool muted) { muted_.store(muted, std::memory_order_relaxed); }
    void setVolume(int pct) { volumePct_.store(std::clamp(pct, 0, 200), std::memory_order_relaxed); }
    void setJitterBufferMs(int ms) { jitterMs_.store(std::clamp(ms, 10, 80), std::memory_order_relaxed); }
    void setExternalOutputAllowed(bool allowed, int deviceId) {
        preferredExternalDeviceId_.store(deviceId, std::memory_order_relaxed);
        externalOutputAllowed_.store(allowed, std::memory_order_relaxed);
    }
    int getLevelPercent() const { return levelX1000_.load(std::memory_order_relaxed) / 10; }
    bool isRunning() const { return running_.load(std::memory_order_relaxed); }
    bool isSpeakerActive() const { return speakerOpened_.load(std::memory_order_relaxed); }
    bool isMicActive() const { return micOpened_.load(std::memory_order_relaxed); }
    int getRxPackets() const { return rxPackets_.load(std::memory_order_relaxed); }
    int getTxPackets() const { return txPackets_.load(std::memory_order_relaxed); }

    int pullSpeakerPcm(float* samples, int32_t numFrames) {
        if (!running_.load(std::memory_order_acquire) || numFrames <= 0) {
            return 0;
        }
        renderSpeakerFrames(samples, numFrames);
        return numFrames;
    }

    void stop() {
        running_.store(false, std::memory_order_release);

        if (speakerSockFd_ >= 0) {
            shutdown(speakerSockFd_, SHUT_RDWR);
        }
        if (micSockFd_ >= 0) {
            shutdown(micSockFd_, SHUT_RDWR);
        }

        if (micStream_) {
            micStream_->requestStop();
            micStream_->close();
            micStream_.reset();
        }
        if (speakerStream_) {
            speakerStream_->requestStop();
            speakerStream_->close();
            speakerStream_.reset();
        }

        if (helloThread_.joinable()) helloThread_.join();
        if (micThread_.joinable()) micThread_.join();
        if (speakerThread_.joinable()) speakerThread_.join();

        if (micSockFd_ >= 0) {
            close(micSockFd_);
            micSockFd_ = -1;
        }
        if (speakerSockFd_ >= 0) {
            close(speakerSockFd_);
            speakerSockFd_ = -1;
        }

        if (encoder_) {
            opus_encoder_destroy(encoder_);
            encoder_ = nullptr;
        }
        if (decoder_) {
            opus_decoder_destroy(decoder_);
            decoder_ = nullptr;
        }

        micRing_.reset();
        speakerRing_.reset();
        micEnabled_ = false;
        speakerEnabled_ = false;
        micOpened_.store(false, std::memory_order_relaxed);
        speakerOpened_.store(false, std::memory_order_relaxed);
        levelX1000_.store(0, std::memory_order_relaxed);
    }

    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* audioStream,
        void* audioData,
        int32_t numFrames
    ) override {
        if (!running_.load(std::memory_order_acquire)) {
            return oboe::DataCallbackResult::Stop;
        }

        if (audioStream == micStream_.get()) {
            const float gain = muted_.load(std::memory_order_relaxed)
                                   ? 0.0f
                                   : static_cast<float>(volumePct_.load(std::memory_order_relaxed)) / 100.0f;
            const int ch = micChannels_;
            float stereoBuf[1024];
            float peak = 0.0f;
            int32_t offset = 0;

            while (offset < numFrames) {
                const int32_t chunk = std::min<int32_t>(numFrames - offset, 512);
                if (micIsInt16_) {
                    const auto* in = static_cast<const int16_t*>(audioData) + (offset * ch);
                    for (int32_t i = 0; i < chunk; ++i) {
                        float l = (static_cast<float>(in[i * ch]) / 32768.0f) * gain;
                        float r = ch >= 2 ? (static_cast<float>(in[i * ch + 1]) / 32768.0f) * gain : l;
                        stereoBuf[i * 2] = l;
                        stereoBuf[i * 2 + 1] = r;
                        peak = std::max(peak, std::max(std::abs(l), std::abs(r)));
                    }
                } else {
                    const auto* in = static_cast<const float*>(audioData) + (offset * ch);
                    for (int32_t i = 0; i < chunk; ++i) {
                        float l = in[i * ch] * gain;
                        float r = ch >= 2 ? in[i * ch + 1] * gain : l;
                        stereoBuf[i * 2] = l;
                        stereoBuf[i * 2 + 1] = r;
                        peak = std::max(peak, std::max(std::abs(l), std::abs(r)));
                    }
                }
                micRing_.push(stereoBuf, static_cast<size_t>(chunk) * 2);
                offset += chunk;
            }
            if (!speakerEnabled_ || rxPackets_.load(std::memory_order_relaxed) == 0) {
                levelX1000_.store(static_cast<int>(std::min(1.0f, peak) * 1000.0f), std::memory_order_relaxed);
            }
            return oboe::DataCallbackResult::Continue;
        }

        if (speakerIsInt16_) {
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

    void onErrorAfterClose(oboe::AudioStream* stream, oboe::Result error) override {
        if (error == oboe::Result::ErrorDisconnected && running_.load(std::memory_order_acquire)) {
            if (stream == micStream_.get() && micEnabled_) {
                openMicStream();
            } else if (stream == speakerStream_.get() && speakerEnabled_ && !externalAudioTrack_) {
                openSpeakerStream();
            }
        }
    }

private:
    void renderSpeakerFrames(float* samples, int32_t numFrames) {
        const size_t totalSamples = static_cast<size_t>(numFrames) * kChannels;
        const float gain = muted_.load(std::memory_order_relaxed)
                               ? 0.0f
                               : static_cast<float>(volumePct_.load(std::memory_order_relaxed)) / 100.0f;

        // Speaker playback gated when user enforces Headphones/AUX/Bluetooth-only mode
        if (!externalOutputAllowed_.load(std::memory_order_relaxed)) {
            float discard[kMaxFrameSamples];
            while (speakerRing_.available() >= kMaxFrameSamples) {
                speakerRing_.pop(discard, kMaxFrameSamples);
            }
            primed_ = false;
            std::fill(samples, samples + totalSamples, 0.0f);
            return;
        }

        const size_t jitterSamples = static_cast<size_t>(jitterMs_.load(std::memory_order_relaxed)) * 48 * kChannels;
        const size_t maxBacklogSamples = jitterSamples + static_cast<size_t>(48 * 180 * kChannels);
        size_t avail = speakerRing_.available();
        if (avail > maxBacklogSamples) {
            // Drop stale Wi-Fi burst backlog down to target jitter + 20ms to keep TWS video/gaming lip-sync tight
            const size_t keepTarget = jitterSamples + static_cast<size_t>(48 * 20 * kChannels);
            float discard[kMaxFrameSamples];
            while (avail > keepTarget && speakerRing_.available() >= kMaxFrameSamples) {
                size_t popped = speakerRing_.pop(discard, kMaxFrameSamples);
                if (popped == 0) break;
                avail = speakerRing_.available();
            }
        }
        if (!primed_) {
            if (avail < jitterSamples) {
                std::fill(samples, samples + totalSamples, 0.0f);
                return;
            }
            primed_ = true;
        }

        const ssize_t error = static_cast<ssize_t>(avail) - static_cast<ssize_t>(jitterSamples);
        const ssize_t deadband = static_cast<ssize_t>(480 * kChannels); // 10ms tolerance
        double step = 1.0;
        if (error > static_cast<ssize_t>(48 * 50 * kChannels)) step = 1.005;
        else if (error > deadband * 2) step = 1.0015;
        else if (error < -deadband) step = 0.9985;

        auto softLimit = [](float x) -> float {
            const float ax = std::abs(x);
            if (ax <= 0.90f) return x;
            const float excess = ax - 0.90f;
            const float shaped = 0.90f + 0.095f * (excess / (0.095f + excess));
            return x >= 0.0f ? shaped : -shaped;
        };

        float peak = 0.0f;
        for (int32_t f = 0; f < numFrames; ++f) {
            while (fracPhase_ >= 1.0) {
                float pair[2]{0.0f, 0.0f};
                if (speakerRing_.pop(pair, 2) == 2) {
                    prevL_ = currL_;
                    prevR_ = currR_;
                    currL_ = pair[0];
                    currR_ = pair[1];
                } else {
                    primed_ = false;
                    break;
                }
                fracPhase_ -= 1.0;
            }
            const float t = static_cast<float>(fracPhase_);
            const float l = softLimit((prevL_ + (currL_ - prevL_) * t) * gain);
            const float r = softLimit((prevR_ + (currR_ - prevR_) * t) * gain);
            samples[f * 2] = l;
            samples[f * 2 + 1] = r;
            peak = std::max(peak, std::max(std::abs(l), std::abs(r)));
            fracPhase_ += step;
        }
        levelX1000_.store(static_cast<int>(std::min(1.0f, peak) * 1000.0f), std::memory_order_relaxed);
    }

    bool tryOpenMic(oboe::ChannelCount ch, oboe::AudioFormat fmt, oboe::PerformanceMode perf) {
        micStream_.reset();
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Input)
            ->setPerformanceMode(perf)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setFormat(fmt)
            ->setChannelCount(ch)
            ->setSampleRate(kSampleRate)
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
            ->setInputPreset(oboe::InputPreset::VoiceRecognition)
            ->setDataCallback(this)
            ->setErrorCallback(this);

        if (builder.openStream(micStream_) != oboe::Result::OK || !micStream_) {
            return false;
        }
        micChannels_ = micStream_->getChannelCount();
        micIsInt16_ = (micStream_->getFormat() == oboe::AudioFormat::I16);
        const int32_t burst = micStream_->getFramesPerBurst();
        if (burst > 0) {
            micStream_->setBufferSizeInFrames(burst * 2);
        }
        if (micStream_->requestStart() != oboe::Result::OK) {
            micStream_->close();
            micStream_.reset();
            return false;
        }
        return true;
    }

    bool openMicStream() {
        const bool ok =
            tryOpenMic(oboe::ChannelCount::Stereo, oboe::AudioFormat::Float, oboe::PerformanceMode::LowLatency) ||
            tryOpenMic(oboe::ChannelCount::Mono, oboe::AudioFormat::Float, oboe::PerformanceMode::LowLatency) ||
            tryOpenMic(oboe::ChannelCount::Mono, oboe::AudioFormat::Float, oboe::PerformanceMode::None) ||
            tryOpenMic(oboe::ChannelCount::Mono, oboe::AudioFormat::I16, oboe::PerformanceMode::None);
        micOpened_.store(ok, std::memory_order_relaxed);
        return ok;
    }

    bool tryOpenSpeaker(oboe::AudioFormat fmt, oboe::PerformanceMode perf) {
        speakerStream_.reset();
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(perf)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setFormat(fmt)
            ->setChannelCount(oboe::ChannelCount::Stereo)
            ->setSampleRate(kSampleRate)
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Music)
            ->setDataCallback(this)
            ->setErrorCallback(this);

        if (builder.openStream(speakerStream_) != oboe::Result::OK || !speakerStream_) {
            return false;
        }
        speakerIsInt16_ = (speakerStream_->getFormat() == oboe::AudioFormat::I16);
        const int32_t burst = speakerStream_->getFramesPerBurst();
        if (burst > 0) {
            speakerStream_->setBufferSizeInFrames(burst * 2);
        }
        if (speakerStream_->requestStart() != oboe::Result::OK) {
            speakerStream_->close();
            speakerStream_.reset();
            return false;
        }
        return true;
    }

    bool openSpeakerStream() {
        // Prefer universal 16-bit PCM first on Android output streams for wired AUX HAL compatibility
        const bool ok =
            tryOpenSpeaker(oboe::AudioFormat::I16, oboe::PerformanceMode::LowLatency) ||
            tryOpenSpeaker(oboe::AudioFormat::I16, oboe::PerformanceMode::None) ||
            tryOpenSpeaker(oboe::AudioFormat::Float, oboe::PerformanceMode::LowLatency) ||
            tryOpenSpeaker(oboe::AudioFormat::Float, oboe::PerformanceMode::None);
        speakerOpened_.store(ok, std::memory_order_relaxed);
        return ok;
    }

    bool startEngine(
        bool enableMic,
        bool enableSpeaker,
        const std::string& pcIp,
        int micPort,
        int speakerPort,
        bool externalAudioTrack
    ) {
        stop();
        micEnabled_ = enableMic;
        speakerEnabled_ = enableSpeaker;
        externalAudioTrack_ = externalAudioTrack;
        targetIp_ = pcIp;
        micPort_ = micPort;
        speakerPort_ = speakerPort;
        primed_ = false;
        fracPhase_ = 0.0;
        lastPacketFrames_ = kDefaultFrameFrames;
        rxPackets_.store(0, std::memory_order_relaxed);
        txPackets_.store(0, std::memory_order_relaxed);

        hasValidTargetIp_ = false;
        if (!targetIp_.empty()) {
            memset(&destAddr_, 0, sizeof(destAddr_));
            destAddr_.sin_family = AF_INET;
            destAddr_.sin_port = htons(micPort_);
            hasValidTargetIp_ = (inet_pton(AF_INET, targetIp_.c_str(), &destAddr_.sin_addr) == 1);
        }

        if (hasValidTargetIp_) {
            micSockFd_ = socket(AF_INET, SOCK_DGRAM, 0);
            if (micEnabled_ && micSockFd_ >= 0) {
                int err = 0;
                encoder_ = opus_encoder_create(kSampleRate, kChannels, OPUS_APPLICATION_RESTRICTED_LOWDELAY, &err);
                if (encoder_ && err == OPUS_OK) {
                    opus_encoder_ctl(encoder_, OPUS_SET_BITRATE(384000));
                    opus_encoder_ctl(encoder_, OPUS_SET_INBAND_FEC(1));
                    opus_encoder_ctl(encoder_, OPUS_SET_PACKET_LOSS_PERC(5));
                } else {
                    if (encoder_) opus_encoder_destroy(encoder_);
                    encoder_ = nullptr;
                }
            }
        }

        if (speakerEnabled_) {
            speakerSockFd_ = socket(AF_INET, SOCK_DGRAM, 0);
            if (speakerSockFd_ < 0) { stop(); return false; }

            int reuse = 1;
            setsockopt(speakerSockFd_, SOL_SOCKET, SO_REUSEADDR, &reuse, sizeof(reuse));
            int rcvBuf = 262144;
            setsockopt(speakerSockFd_, SOL_SOCKET, SO_RCVBUF, &rcvBuf, sizeof(rcvBuf));

            sockaddr_in bindAddr{};
            bindAddr.sin_family = AF_INET;
            bindAddr.sin_addr.s_addr = INADDR_ANY;
            bindAddr.sin_port = htons(speakerPort_);
            if (bind(speakerSockFd_, reinterpret_cast<sockaddr*>(&bindAddr), sizeof(bindAddr)) < 0) {
                stop();
                return false;
            }
            timeval tv{0, 50000};
            setsockopt(speakerSockFd_, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

            int err = 0;
            decoder_ = opus_decoder_create(kSampleRate, kChannels, &err);
            if (!decoder_ || err != OPUS_OK) { stop(); return false; }
        }

        running_.store(true, std::memory_order_release);

        if (speakerEnabled_) {
            if (externalAudioTrack_) {
                speakerOpened_.store(true, std::memory_order_relaxed);
            } else if (!openSpeakerStream()) {
                stop();
                return false;
            }
        }

        // Do not abort PC->Phone speaker playback if mic hardware refuses to open
        const bool micStreamReady = micEnabled_ && hasValidTargetIp_ && encoder_ != nullptr && openMicStream();

        if (speakerEnabled_) {
            speakerThread_ = std::thread([this]() { runReceiverLoop(); });
        }
        if (micStreamReady) {
            micThread_ = std::thread([this]() { runSenderLoop(); });
        }
        if (hasValidTargetIp_) {
            helloThread_ = std::thread([this]() { runHelloLoop(); });
        }
        return true;
    }

    void runHelloLoop() {
        uint8_t hello[11]{};
        std::memcpy(hello, &kMagic, 2);
        hello[10] = kFlagHello;
        while (running_.load(std::memory_order_acquire)) {
            if (micSockFd_ >= 0) {
                sendto(
                    micSockFd_,
                    hello,
                    sizeof(hello),
                    0,
                    reinterpret_cast<sockaddr*>(&destAddr_),
                    sizeof(destAddr_)
                );
            } else if (speakerSockFd_ >= 0) {
                sendto(
                    speakerSockFd_,
                    hello,
                    sizeof(hello),
                    0,
                    reinterpret_cast<sockaddr*>(&destAddr_),
                    sizeof(destAddr_)
                );
            }
            for (int i = 0; i < 10 && running_.load(std::memory_order_acquire); ++i) {
                usleep(50000);
            }
        }
    }

    void runSenderLoop() {
        float frame[kDefaultFrameFrames * kChannels];
        uint8_t packet[1500];
        uint32_t seq = 0;
        while (running_.load(std::memory_order_acquire)) {
            if (micRing_.available() >= kDefaultFrameFrames * kChannels) {
                if (micRing_.pop(frame, kDefaultFrameFrames * kChannels) == kDefaultFrameFrames * kChannels) {
                    std::memcpy(packet, &kMagic, 2);
                    std::memcpy(packet + 2, &seq, 4);
                    uint16_t framesField = kDefaultFrameFrames;
                    std::memcpy(packet + 6, &framesField, 2);
                    std::memset(packet + 8, 0, 2);
                    packet[10] = kFlagOpus;
                    int encoded = opus_encode_float(
                        encoder_, frame, kDefaultFrameFrames, packet + 11, sizeof(packet) - 11
                    );
                    if (encoded > 0) {
                        sendto(
                            micSockFd_,
                            packet,
                            11 + encoded,
                            0,
                            reinterpret_cast<sockaddr*>(&destAddr_),
                            sizeof(destAddr_)
                        );
                        txPackets_.fetch_add(1, std::memory_order_relaxed);
                        ++seq;
                    }
                }
            } else {
                usleep(1500);
            }
        }
    }

    void runReceiverLoop() {
        uint8_t packet[2048];
        float pcm[kMaxFrameSamples * 2];
        bool hasSeq = false;
        uint32_t lastSeq = 0;

        while (running_.load(std::memory_order_acquire)) {
            ssize_t len = recvfrom(speakerSockFd_, packet, sizeof(packet), 0, nullptr, nullptr);
            if (len <= 11) continue;
            uint16_t magic = 0;
            std::memcpy(&magic, packet, 2);
            if (magic != kMagic) continue;

            uint32_t seq = 0;
            std::memcpy(&seq, packet + 2, 4);
            uint16_t pktFrames = 0;
            std::memcpy(&pktFrames, packet + 6, 2);
            if (pktFrames >= 120 && pktFrames <= kMaxFrameFrames) {
                lastPacketFrames_ = pktFrames;
            }

            if (hasSeq) {
                uint32_t gap = seq - lastSeq;
                if (gap > 1 && gap <= 4) {
                    for (uint32_t g = 1; g < gap; ++g) {
                        int plcFrames = opus_decode_float(decoder_, nullptr, 0, pcm, lastPacketFrames_, 0);
                        if (plcFrames > 0) speakerRing_.push(pcm, static_cast<size_t>(plcFrames) * kChannels);
                    }
                }
            }
            hasSeq = true;
            lastSeq = seq;

            int decodedFrames = opus_decode_float(
                decoder_, packet + 11, static_cast<opus_int32>(len - 11), pcm, kMaxFrameFrames, 0
            );
            if (decodedFrames > 0) {
                rxPackets_.fetch_add(1, std::memory_order_relaxed);
                speakerRing_.push(pcm, static_cast<size_t>(decodedFrames) * kChannels);
            }
        }
    }

    std::shared_ptr<oboe::AudioStream> micStream_;
    std::shared_ptr<oboe::AudioStream> speakerStream_;
    OpusEncoder* encoder_ = nullptr;
    OpusDecoder* decoder_ = nullptr;
    int micSockFd_ = -1;
    int speakerSockFd_ = -1;
    sockaddr_in destAddr_{};
    std::string targetIp_;
    bool hasValidTargetIp_ = false;
    int micPort_ = 59150;
    int speakerPort_ = 59151;
    bool micEnabled_ = false;
    bool speakerEnabled_ = false;
    bool externalAudioTrack_ = false;
    int micChannels_ = 2;
    bool micIsInt16_ = false;
    bool speakerIsInt16_ = false;
    int lastPacketFrames_ = kDefaultFrameFrames;

    std::atomic<bool> running_{false};
    std::atomic<bool> micOpened_{false};
    std::atomic<bool> speakerOpened_{false};
    std::atomic<bool> muted_{false};
    std::atomic<bool> externalOutputAllowed_{false};
    std::atomic<int> preferredExternalDeviceId_{0};
    std::atomic<int> volumePct_{100};
    std::atomic<int> jitterMs_{30};
    std::atomic<int> levelX1000_{0};
    std::atomic<int> rxPackets_{0};
    std::atomic<int> txPackets_{0};

    SpscRingBuffer<65536> micRing_;
    SpscRingBuffer<65536> speakerRing_;
    std::thread helloThread_;
    std::thread micThread_;
    std::thread speakerThread_;

    bool primed_ = false;
    double fracPhase_ = 0.0;
    float prevL_ = 0.0f, prevR_ = 0.0f, currL_ = 0.0f, currR_ = 0.0f;
};
