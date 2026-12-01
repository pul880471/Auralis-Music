#include <jni.h>

#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "audio_router.h"
#include "hires_audio_core.h"

namespace {

std::mutex g_router_mtx;
std::unique_ptr<hires::AudioRouter> g_router;

hires::AudioRouter* ensure_router() {
    std::lock_guard<std::mutex> lk(g_router_mtx);
    if (!g_router) {
        g_router = std::make_unique<hires::AudioRouter>(65536);
    }
    return g_router.get();
}

std::string jstring_to_utf8(JNIEnv* env, jstring jstr) {
    if (!jstr) return {};
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

} // namespace

extern "C" {

// ---- Lifecycle ----
JNIEXPORT jboolean JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeInit(JNIEnv* /*env*/, jobject /*thiz*/, jint ringCapacityFrames) {
    std::lock_guard<std::mutex> lk(g_router_mtx);
    g_router = std::make_unique<hires::AudioRouter>(static_cast<uint32_t>(ringCapacityFrames > 2048 ? ringCapacityFrames : 65536));
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeDestroy(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lk(g_router_mtx);
    g_router.reset();
}

// ---- Strict FLAC Validation & Metadata Extraction ----
JNIEXPORT jboolean JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeValidateFlacHeader(JNIEnv* env, jobject /*thiz*/, jbyteArray headerBytes) {
    if (!headerBytes) return JNI_FALSE;
    jsize len = env->GetArrayLength(headerBytes);
    if (len < 8) return JNI_FALSE;
    std::vector<uint8_t> buf(static_cast<size_t>(len));
    env->GetByteArrayRegion(headerBytes, 0, len, reinterpret_cast<jbyte*>(buf.data()));
    return hires_flac_validate_header(buf.data(), buf.size()) == 1 ? JNI_TRUE : JNI_FALSE;
}

// Returns packed metadata pipe-delimited string: "valid|sr|ch|bits|durationMs|bitrateKbps|coverSize|title|artist|album"
JNIEXPORT jstring JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeProbeFlacFd(JNIEnv* env, jobject /*thiz*/, jint fd, jlong fileSizeBytes) {
    HiresFlacMetadata meta{};
    int32_t rc = hires_flac_probe_fd(fd, static_cast<uint64_t>(fileSizeBytes > 0 ? fileSizeBytes : 0), &meta);
    if (rc != 0 || meta.valid_flac == 0) {
        return env->NewStringUTF("0|0|0|0|0|0|0|||");
    }
    auto clean = [](const char* s) {
        std::string r = s ? s : "";
        for (char& c : r) { if (c == '|') c = ' '; }
        return r;
    };
    char hdr[160];
    std::snprintf(hdr, sizeof(hdr), "1|%u|%u|%u|%u|%u|%u|",
        meta.sample_rate, meta.channels, meta.bit_depth,
        meta.duration_ms, meta.bitrate_kbps, meta.cover_art_size);
    std::string packed = std::string(hdr) + clean(meta.title) + "|" + clean(meta.artist) + "|" + clean(meta.album);
    return env->NewStringUTF(packed.c_str());
}

JNIEXPORT jstring JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeProbeFlacPath(JNIEnv* env, jobject /*thiz*/, jstring path) {
    std::string p = jstring_to_utf8(env, path);
    HiresFlacMetadata meta{};
    int32_t rc = hires_flac_probe_path(p.c_str(), &meta);
    if (rc != 0 || meta.valid_flac == 0) {
        return env->NewStringUTF("0|0|0|0|0|0|0|||");
    }
    auto clean = [](const char* s) {
        std::string r = s ? s : "";
        for (char& c : r) { if (c == '|') c = ' '; }
        return r;
    };
    char hdr[160];
    std::snprintf(hdr, sizeof(hdr), "1|%u|%u|%u|%u|%u|%u|",
        meta.sample_rate, meta.channels, meta.bit_depth,
        meta.duration_ms, meta.bitrate_kbps, meta.cover_art_size);
    std::string packed = std::string(hdr) + clean(meta.title) + "|" + clean(meta.artist) + "|" + clean(meta.album);
    return env->NewStringUTF(packed.c_str());
}

JNIEXPORT jbyteArray JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeExtractCoverFd(JNIEnv* env, jobject /*thiz*/, jint fd, jint maxBytes) {
    uint32_t cap = static_cast<uint32_t>(maxBytes > 0 && maxBytes <= 12 * 1024 * 1024 ? maxBytes : 4 * 1024 * 1024);
    std::vector<uint8_t> buf(cap);
    uint32_t n = hires_flac_extract_cover_fd(fd, buf.data(), cap);
    if (n == 0) return nullptr;
    jbyteArray out = env->NewByteArray(static_cast<jsize>(n));
    if (out) env->SetByteArrayRegion(out, 0, static_cast<jsize>(n), reinterpret_cast<const jbyte*>(buf.data()));
    return out;
}

// ---- Playback Loading & Gapless Queue ----
JNIEXPORT jint JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeLoadFlacFd(JNIEnv* /*env*/, jobject /*thiz*/, jint detachedFd, jlong fileSizeBytes) {
    return ensure_router()->load_flac_fd(detachedFd, static_cast<uint64_t>(fileSizeBytes > 0 ? fileSizeBytes : 0), nullptr);
}

JNIEXPORT jint JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeLoadFlacPath(JNIEnv* env, jobject /*thiz*/, jstring path) {
    std::string p = jstring_to_utf8(env, path);
    return ensure_router()->load_flac_path(p.c_str(), nullptr);
}

JNIEXPORT jint JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeQueueNextFlacFd(JNIEnv* /*env*/, jobject /*thiz*/, jint detachedFd, jlong fileSizeBytes) {
    return ensure_router()->queue_next_flac_fd(detachedFd, static_cast<uint64_t>(fileSizeBytes > 0 ? fileSizeBytes : 0));
}

JNIEXPORT void JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeClearNextQueue(JNIEnv* /*env*/, jobject /*thiz*/) {
    ensure_router()->clear_next_queue();
}

// ---- Transport ----
JNIEXPORT void JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativePlay(JNIEnv* /*env*/, jobject /*thiz*/) {
    ensure_router()->play();
}

JNIEXPORT void JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativePause(JNIEnv* /*env*/, jobject /*thiz*/) {
    ensure_router()->pause();
}

JNIEXPORT void JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeStop(JNIEnv* /*env*/, jobject /*thiz*/) {
    ensure_router()->stop();
}

JNIEXPORT jint JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeSeekMs(JNIEnv* /*env*/, jobject /*thiz*/, jlong posMs) {
    return ensure_router()->seek_ms(static_cast<uint64_t>(posMs > 0 ? posMs : 0));
}

// ---- USB OTG DAC Attach/Detach & Output Mode Policy ----
JNIEXPORT jboolean JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeAttachUsbDac(
    JNIEnv* env,
    jobject /*thiz*/,
    jint usbFd,
    jbyteArray rawDescriptors,
    jint vid,
    jint pid,
    jstring productName
) {
    if (!rawDescriptors) return JNI_FALSE;
    jsize len = env->GetArrayLength(rawDescriptors);
    std::vector<uint8_t> desc(static_cast<size_t>(len > 0 ? len : 0));
    if (len > 0) {
        env->GetByteArrayRegion(rawDescriptors, 0, len, reinterpret_cast<jbyte*>(desc.data()));
    }
    std::string prod = jstring_to_utf8(env, productName);
    bool ok = ensure_router()->attach_usb_dac(
        usbFd, desc.data(), desc.size(),
        static_cast<uint16_t>(vid & 0xFFFF),
        static_cast<uint16_t>(pid & 0xFFFF),
        prod
    );
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeDetachUsbDac(JNIEnv* /*env*/, jobject /*thiz*/) {
    ensure_router()->detach_usb_dac();
}

JNIEXPORT void JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeSetOutputPolicy(JNIEnv* /*env*/, jobject /*thiz*/, jint policyCode) {
    auto pol = static_cast<hires::OutputModePolicy>(policyCode);
    ensure_router()->set_output_policy(pol);
}

JNIEXPORT void JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativePollFormatSwitch(JNIEnv* /*env*/, jobject /*thiz*/) {
    ensure_router()->poll_and_reconcile_format();
}

// ---- DSP & Software Gain ----
JNIEXPORT void JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeSetSwVolume(JNIEnv* /*env*/, jobject /*thiz*/, jfloat linearGain) {
    ensure_router()->set_sw_volume(linearGain);
}

JNIEXPORT void JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeSetLocalPeq(
    JNIEnv* env,
    jobject /*thiz*/,
    jboolean enabled,
    jfloat preampDb,
    jintArray filterTypes,
    jfloatArray freqsHz,
    jfloatArray gainsDb,
    jfloatArray qFactors
) {
    HiresPeqBand bands[5]{};
    uint32_t count = 0;
    if (filterTypes && freqsHz && gainsDb && qFactors) {
        jsize n = env->GetArrayLength(filterTypes);
        count = static_cast<uint32_t>(n > 5 ? 5 : (n > 0 ? n : 0));
        jint types[5]{};
        jfloat freqs[5]{}, gains[5]{}, qs[5]{};
        if (count > 0) {
            env->GetIntArrayRegion(filterTypes, 0, static_cast<jsize>(count), types);
            env->GetFloatArrayRegion(freqsHz, 0, static_cast<jsize>(count), freqs);
            env->GetFloatArrayRegion(gainsDb, 0, static_cast<jsize>(count), gains);
            env->GetFloatArrayRegion(qFactors, 0, static_cast<jsize>(count), qs);
            for (uint32_t i = 0; i < count; ++i) {
                bands[i].band_index  = static_cast<uint8_t>(i);
                bands[i].filter_type = static_cast<uint8_t>(types[i]);
                bands[i].freq_hz     = freqs[i];
                bands[i].gain_db     = gains[i];
                bands[i].q_factor    = qs[i];
            }
        }
    }
    ensure_router()->set_local_peq(enabled == JNI_TRUE, preampDb, bands, count);
}

JNIEXPORT jfloat JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeComputeAutoPreampDb(
    JNIEnv* env,
    jobject /*thiz*/,
    jintArray filterTypes,
    jfloatArray freqsHz,
    jfloatArray gainsDb,
    jfloatArray qFactors
) {
    if (!filterTypes || !freqsHz || !gainsDb || !qFactors) return 0.0f;
    jsize n = env->GetArrayLength(filterTypes);
    uint32_t count = static_cast<uint32_t>(n > 5 ? 5 : (n > 0 ? n : 0));
    if (count == 0) return 0.0f;
    jint types[5]{};
    jfloat freqs[5]{}, gains[5]{}, qs[5]{};
    env->GetIntArrayRegion(filterTypes, 0, static_cast<jsize>(count), types);
    env->GetFloatArrayRegion(freqsHz, 0, static_cast<jsize>(count), freqs);
    env->GetFloatArrayRegion(gainsDb, 0, static_cast<jsize>(count), gains);
    env->GetFloatArrayRegion(qFactors, 0, static_cast<jsize>(count), qs);
    HiresPeqBand bands[5]{};
    for (uint32_t i = 0; i < count; ++i) {
        bands[i] = { static_cast<uint8_t>(i), static_cast<uint8_t>(types[i]), freqs[i], gains[i], qs[i] };
    }
    return ensure_router()->compute_auto_preamp(bands, count);
}

// ---- FiiO JA11 Hardware HID Controls ----
JNIEXPORT jboolean JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeJa11SetHwVolume(JNIEnv* /*env*/, jobject /*thiz*/, jint vol0To60) {
    return ensure_router()->ja11_set_hw_volume(static_cast<uint8_t>(vol0To60)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeJa11SetEqProgram(JNIEnv* /*env*/, jobject /*thiz*/, jint prog0To4) {
    return ensure_router()->ja11_set_eq_program(static_cast<uint8_t>(prog0To4)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeJa11SetPreamp(JNIEnv* /*env*/, jobject /*thiz*/, jfloat preampDb) {
    return ensure_router()->ja11_set_preamp(preampDb) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeJa11SetPeqBand(
    JNIEnv* /*env*/, jobject /*thiz*/,
    jint bandIdx, jint filterType, jfloat freqHz, jfloat gainDb, jfloat qFactor
) {
    HiresPeqBand b{
        static_cast<uint8_t>(bandIdx),
        static_cast<uint8_t>(filterType),
        freqHz, gainDb, qFactor
    };
    return ensure_router()->ja11_set_peq_band(b) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeJa11SaveFlash(JNIEnv* /*env*/, jobject /*thiz*/) {
    return ensure_router()->ja11_save_flash() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeJa11ResetEq(JNIEnv* /*env*/, jobject /*thiz*/) {
    return ensure_router()->ja11_reset_eq() ? JNI_TRUE : JNI_FALSE;
}

// ---- Telemetry & Real-Time Audio Path Badge ----
// Returns 10-element long array: [state, sr, ch, bits, posMs, durMs, ringBuf, ringCap, underruns, flagsPacked]
JNIEXPORT jlongArray JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeGetStats(JNIEnv* env, jobject /*thiz*/) {
    HiresEngineStats st{};
    ensure_router()->get_engine_stats(&st);
    jlong arr[10] = {
        static_cast<jlong>(st.state),
        static_cast<jlong>(st.sample_rate),
        static_cast<jlong>(st.channels),
        static_cast<jlong>(st.bit_depth),
        static_cast<jlong>(st.position_ms),
        static_cast<jlong>(st.duration_ms),
        static_cast<jlong>(st.ring_buffered_frames),
        static_cast<jlong>(st.ring_capacity_frames),
        static_cast<jlong>(st.underrun_count),
        static_cast<jlong>((st.bit_perfect_active & 1) | ((st.track_changed_seq & 0xFF) << 8) | ((st.gapless_queued & 1) << 16))
    };
    jlongArray out = env->NewLongArray(10);
    if (out) env->SetLongArrayRegion(out, 0, 10, arr);
    return out;
}

// Returns "activeBackend|dacKind|sr|bits|bitPerfect|dacName|badgeText"
JNIEXPORT jstring JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeGetAudioPathStatus(JNIEnv* env, jobject /*thiz*/) {
    auto ps = ensure_router()->get_path_status();
    char buf[384];
    std::snprintf(buf, sizeof(buf), "%d|%d|%u|%u|%d|%s|%s",
        static_cast<int>(ps.active_backend),
        static_cast<int>(ps.dac_kind),
        ps.sample_rate,
        ps.bit_depth,
        ps.bit_perfect ? 1 : 0,
        ps.dac_name.c_str(),
        ps.badge_text.c_str());
    return env->NewStringUTF(buf);
}

JNIEXPORT jstring JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeGetUsbDiagnostic(JNIEnv* env, jobject /*thiz*/) {
    std::string diag = ensure_router()->get_usb_diagnostic();
    return env->NewStringUTF(diag.c_str());
}

JNIEXPORT void JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeSetForcedSampleRate(JNIEnv* /*env*/, jobject /*thiz*/, jint srHz) {
    ensure_router()->set_forced_sample_rate(static_cast<uint32_t>(srHz > 0 ? srHz : 0));
}

JNIEXPORT void JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeSetForcedBitDepth(JNIEnv* /*env*/, jobject /*thiz*/, jint bits) {
    ensure_router()->set_forced_bit_depth(static_cast<uint32_t>(bits > 0 ? bits : 0));
}

JNIEXPORT jboolean JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeSetUsbHardwareVolumePct(JNIEnv* /*env*/, jobject /*thiz*/, jint pct) {
    return ensure_router()->set_usb_hardware_volume_pct(pct) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_dev_pul_hiresplayer_audio_NativeAudioBridge_nativeGetSignalChainPacked(JNIEnv* env, jobject /*thiz*/) {
    std::string s = ensure_router()->get_signal_chain_packed();
    return env->NewStringUTF(s.c_str());
}

} // extern "C"
