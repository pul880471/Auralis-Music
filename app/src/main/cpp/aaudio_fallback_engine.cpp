#include "aaudio_fallback_engine.h"

#include <cstring>

#if defined(__ANDROID__)
#include <android/log.h>
#define HIRES_AA_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "HiResAAudio", __VA_ARGS__)
#define HIRES_AA_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "HiResAAudio", __VA_ARGS__)
#else
#include <cstdio>
#define HIRES_AA_LOGI(...) do { std::fprintf(stdout, "[HiResAAudio] " __VA_ARGS__); std::fprintf(stdout, "\n"); } while (0)
#define HIRES_AA_LOGE(...) do { std::fprintf(stderr, "[HiResAAudio ERR] " __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

namespace hires {

AAudioFallbackEngine::~AAudioFallbackEngine() {
    stop();
}

#if defined(HIRES_USE_OBOE)

oboe::DataCallbackResult AAudioFallbackEngine::onAudioReady(
    oboe::AudioStream* audioStream,
    void* audioData,
    int32_t numFrames
) {
    if (!audioData || numFrames <= 0) {
        return oboe::DataCallbackResult::Continue;
    }
    const uint32_t ch = static_cast<uint32_t>(audioStream->getChannelCount());
    HiresCoreEngine* core = m_core.load(std::memory_order_acquire);
    auto* out = static_cast<float*>(audioData);
    if (core) {
        hires_core_pop_pcm_f32(core, out, static_cast<uint32_t>(numFrames), ch);
    } else {
        std::memset(out, 0, static_cast<size_t>(numFrames) * ch * sizeof(float));
    }
    return oboe::DataCallbackResult::Continue;
}

void AAudioFallbackEngine::onErrorAfterClose(oboe::AudioStream* /*audioStream*/, oboe::Result error) {
    if (error == oboe::Result::ErrorDisconnected) {
        HIRES_AA_LOGI("Oboe route changed (e.g. Bluetooth TWS connect/disconnect); reopening low-latency stream");
        HiresCoreEngine* core = m_core.load(std::memory_order_acquire);
        if (core && m_running.load(std::memory_order_acquire)) {
            start(core, m_active_sr.load(std::memory_order_acquire), m_active_ch.load(std::memory_order_acquire));
        }
    }
}

bool AAudioFallbackEngine::start(HiresCoreEngine* core, uint32_t sample_rate, uint32_t channels) {
    stop();
    std::lock_guard<std::mutex> lk(m_mutex);
    if (!core) return false;

    m_core.store(core, std::memory_order_release);

    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
           ->setAudioApi(oboe::AudioApi::AAudio)
           ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
           ->setSharingMode(oboe::SharingMode::Exclusive)
           ->setFormat(oboe::AudioFormat::Float)
           ->setChannelCount(channels == 1 ? oboe::ChannelCount::Mono : oboe::ChannelCount::Stereo)
           ->setSampleRate(static_cast<int32_t>(sample_rate))
           ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Best)
           ->setUsage(oboe::Usage::Media)
           ->setContentType(oboe::ContentType::Music)
           ->setDataCallback(this)
           ->setErrorCallback(this);

    oboe::Result r = builder.openStream(m_stream);
    if (r != oboe::Result::OK) {
        // Fallback to Shared mode if Exclusive mode is unavailable (e.g., Bluetooth A2DP)
        builder.setSharingMode(oboe::SharingMode::Shared);
        r = builder.openStream(m_stream);
        if (r != oboe::Result::OK) {
            HIRES_AA_LOGE("Oboe openStream failed: %s", oboe::convertToText(r));
            return false;
        }
    }

    r = m_stream->requestStart();
    if (r != oboe::Result::OK) {
        HIRES_AA_LOGE("Oboe requestStart failed: %s", oboe::convertToText(r));
        m_stream->close();
        m_stream.reset();
        return false;
    }

    m_active_sr.store(static_cast<uint32_t>(m_stream->getSampleRate()), std::memory_order_release);
    m_active_ch.store(static_cast<uint32_t>(m_stream->getChannelCount()), std::memory_order_release);
    m_running.store(true, std::memory_order_release);
    HIRES_AA_LOGI("Oboe/AAudio started: %uHz, %uch, LowLatency",
        m_active_sr.load(), m_active_ch.load());
    return true;
}

void AAudioFallbackEngine::stop() {
    std::lock_guard<std::mutex> lk(m_mutex);
    m_running.store(false, std::memory_order_release);
    if (m_stream) {
        m_stream->requestStop();
        m_stream->close();
        m_stream.reset();
    }
}

#elif defined(__ANDROID__)

aaudio_data_callback_result_t AAudioFallbackEngine::aaudio_cb(
    AAudioStream* stream,
    void* userData,
    void* audioData,
    int32_t numFrames
) {
    auto* self = static_cast<AAudioFallbackEngine*>(userData);
    const uint32_t ch = static_cast<uint32_t>(AAudioStream_getChannelCount(stream));
    auto* out = static_cast<float*>(audioData);
    HiresCoreEngine* core = self ? self->m_core.load(std::memory_order_acquire) : nullptr;
    if (core && numFrames > 0) {
        hires_core_pop_pcm_f32(core, out, static_cast<uint32_t>(numFrames), ch);
    } else if (out && numFrames > 0) {
        std::memset(out, 0, static_cast<size_t>(numFrames) * ch * sizeof(float));
    }
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

bool AAudioFallbackEngine::start(HiresCoreEngine* core, uint32_t sample_rate, uint32_t channels) {
    stop();
    std::lock_guard<std::mutex> lk(m_mutex);
    if (!core) return false;
    m_core.store(core, std::memory_order_release);

    AAudioStreamBuilder* builder = nullptr;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) {
        return false;
    }
    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setChannelCount(builder, static_cast<int32_t>(channels));
    AAudioStreamBuilder_setSampleRate(builder, static_cast<int32_t>(sample_rate));
    AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
    AAudioStreamBuilder_setContentType(builder, AAUDIO_CONTENT_TYPE_MUSIC);
    AAudioStreamBuilder_setDataCallback(builder, &AAudioFallbackEngine::aaudio_cb, this);

    aaudio_result_t r = AAudioStreamBuilder_openStream(builder, &m_stream);
    AAudioStreamBuilder_delete(builder);
    if (r != AAUDIO_OK || !m_stream) {
        HIRES_AA_LOGE("AAudio openStream failed: %d", r);
        return false;
    }
    if (AAudioStream_requestStart(m_stream) != AAUDIO_OK) {
        AAudioStream_close(m_stream);
        m_stream = nullptr;
        return false;
    }
    m_active_sr.store(static_cast<uint32_t>(AAudioStream_getSampleRate(m_stream)), std::memory_order_release);
    m_active_ch.store(static_cast<uint32_t>(AAudioStream_getChannelCount(m_stream)), std::memory_order_release);
    m_running.store(true, std::memory_order_release);
    return true;
}

void AAudioFallbackEngine::stop() {
    std::lock_guard<std::mutex> lk(m_mutex);
    m_running.store(false, std::memory_order_release);
    if (m_stream) {
        AAudioStream_requestStop(m_stream);
        AAudioStream_close(m_stream);
        m_stream = nullptr;
    }
}

#else

bool AAudioFallbackEngine::start(HiresCoreEngine* core, uint32_t sample_rate, uint32_t channels) {
    std::lock_guard<std::mutex> lk(m_mutex);
    if (!core) return false;
    m_core.store(core, std::memory_order_release);
    m_active_sr.store(sample_rate, std::memory_order_release);
    m_active_ch.store(channels, std::memory_order_release);
    m_running.store(true, std::memory_order_release);
    return true;
}

void AAudioFallbackEngine::stop() {
    std::lock_guard<std::mutex> lk(m_mutex);
    m_running.store(false, std::memory_order_release);
}

#endif

} // namespace hires
