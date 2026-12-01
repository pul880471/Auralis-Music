#pragma once

#include <atomic>
#include <cstdint>
#include <mutex>

#include "hires_audio_core.h"

#if defined(HIRES_USE_OBOE)
#include <oboe/Oboe.h>
#elif defined(__ANDROID__)
#include <aaudio/AAudio.h>
#endif

namespace hires {

/// Low-latency Google Oboe / AAudio fallback output engine.
/// Automatically engaged when no USB DAC is attached (e.g., Bluetooth TWS like Soundcore R60i NC
/// or internal phone speakers) or when user selects `force_aaudio`.
/// Uses PERFORMANCE_MODE_LOW_LATENCY and zero-lock lock-free reads from Rust SPSC ring buffer.
class AAudioFallbackEngine
#if defined(HIRES_USE_OBOE)
    : public oboe::AudioStreamDataCallback
    , public oboe::AudioStreamErrorCallback
#endif
{
public:
    AAudioFallbackEngine() = default;
    ~AAudioFallbackEngine();

    AAudioFallbackEngine(const AAudioFallbackEngine&) = delete;
    AAudioFallbackEngine& operator=(const AAudioFallbackEngine&) = delete;

    bool start(HiresCoreEngine* core, uint32_t sample_rate, uint32_t channels);
    void stop();

    bool is_running() const { return m_running.load(std::memory_order_acquire); }
    uint32_t active_sample_rate() const { return m_active_sr.load(std::memory_order_acquire); }
    uint32_t active_channels() const { return m_active_ch.load(std::memory_order_acquire); }

#if defined(HIRES_USE_OBOE)
    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* audioStream,
        void* audioData,
        int32_t numFrames
    ) override;
    void onErrorAfterClose(oboe::AudioStream* audioStream, oboe::Result error) override;
#endif

private:
    std::mutex m_mutex;
    std::atomic<HiresCoreEngine*> m_core{nullptr};
    std::atomic<bool> m_running{false};
    std::atomic<uint32_t> m_active_sr{0};
    std::atomic<uint32_t> m_active_ch{2};

#if defined(HIRES_USE_OBOE)
    std::shared_ptr<oboe::AudioStream> m_stream;
#elif defined(__ANDROID__)
    AAudioStream* m_stream = nullptr;
    static aaudio_data_callback_result_t aaudio_cb(
        AAudioStream* stream,
        void* userData,
        void* audioData,
        int32_t numFrames
    );
#endif
};

} // namespace hires
