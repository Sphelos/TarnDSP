// libFuzzer harness for TarnDSP (libjamesdsp) core real-time DSP effects.
// Build: JDSP=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp; mkdir -p /tmp/fuzz-objs /tmp/fuzz-test
//        clang++ -O2 -std=c++17 -fsanitize=fuzzer,address,undefined -I"$JDSP" -c tools/fuzz_dsp.cpp -o /tmp/fuzz-objs/fuzz.o && clang -O2 -std=gnu11 -Wno-incompatible-pointer-types -Wno-implicit-int -Wno-implicit-function-declaration -fsanitize=fuzzer-no-link,address,undefined -I"$JDSP" -c $(find "$JDSP" -name '*.c' | sort) && mv *.o /tmp/fuzz-objs/ && clang++ -O2 -fsanitize=fuzzer,address,undefined /tmp/fuzz-objs/*.o -lm -lpthread -o /tmp/fuzz_dsp
// Run:   /tmp/fuzz_dsp -max_total_time=10 -artifact_prefix=/tmp/fuzz-test/ /tmp/fuzz-test

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>

extern "C" {
#include "jdsp_header.h"
}

namespace {

struct FuzzReader {
    const uint8_t *data;
    size_t size;
    size_t pos = 0;

    uint8_t u8(uint8_t fallback = 0) {
        if (pos >= size) return fallback;
        return data[pos++];
    }

    uint16_t u16(uint16_t fallback = 0) {
        uint8_t lo = u8(static_cast<uint8_t>(fallback & 0xFF));
        uint8_t hi = u8(static_cast<uint8_t>((fallback >> 8) & 0xFF));
        return static_cast<uint16_t>(lo | (hi << 8));
    }

    float range_f(float lo, float hi) {
        float t = static_cast<float>(u16()) / 65535.0f;
        return lo + t * (hi - lo);
    }

    double range_d(double lo, double hi) {
        double t = static_cast<double>(u16()) / 65535.0;
        return lo + t * (hi - lo);
    }
};

constexpr size_t kMaxBlock = 1024;
constexpr size_t kMaxFuzzPeqBands = 10;

JamesDSPLib g_jdsp;
bool g_initialized = false;
float g_lastSampleRate = 48000.0f;

void cleanup_dsp() {
    if (g_initialized) {
        JamesDSPFree(&g_jdsp);
        JamesDSPGlobalMemoryDeallocation();
        g_initialized = false;
    }
}

void ensure_dsp() {
    if (!g_initialized) {
        JamesDSPGlobalMemoryAllocation();
        JamesDSPInit(&g_jdsp, static_cast<int>(kMaxBlock), g_lastSampleRate);
        std::atexit(cleanup_dsp);
        g_initialized = true;
    }
}

} // namespace

extern "C" int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    if (size < 16) return 0;

    ensure_dsp();
    FuzzReader r{data, size};

    static constexpr float kSampleRates[3] = {44100.0f, 48000.0f, 96000.0f};
    const float sr = kSampleRates[r.u8() % 3];
    if (sr != g_lastSampleRate) {
        JamesDSPSetSampleRate(&g_jdsp, sr, 1);
        g_lastSampleRate = sr;
    }

    const size_t blockSize = 16u + (r.u16() % (kMaxBlock - 15u));
    const uint8_t flags = r.u8();

    // Parametric EQ (0..10 bands)
    if (flags & 0x01) {
        const int numBands = static_cast<int>(r.u8() % (kMaxFuzzPeqBands + 1));
        const double preampDb = r.range_d(-18.0, 6.0);
        double freqs[kMaxFuzzPeqBands];
        double gains[kMaxFuzzPeqBands];
        double qs[kMaxFuzzPeqBands];
        int types[kMaxFuzzPeqBands];
        for (int i = 0; i < numBands; ++i) {
            freqs[i] = r.range_d(20.0, 22000.0);
            gains[i] = r.range_d(-18.0, 18.0);
            qs[i] = r.range_d(0.1, 12.0);
            types[i] = static_cast<int>(r.u8() % 3);
        }
        ParametricEqSetBands(&g_jdsp, preampDb, numBands, freqs, gains, qs, types);
        ParametricEqEnable(&g_jdsp);
    } else {
        ParametricEqDisable(&g_jdsp);
    }

    // Output limiter (true-peak lookahead or classic 0 ms)
    const double limThreshDb = r.range_d(-18.0, 0.0);
    const double limRelMs = r.range_d(1.5, 200.0);
    JLimiterSetTruePeak(&g_jdsp, (flags & 0x02) ? 1 : 0);
    JLimiterSetCoefficients(&g_jdsp, limThreshDb, limRelMs);

    // ISO 226:2023 Dynamic Loudness
    if (flags & 0x04) {
        DynamicLoudnessSetParams(&g_jdsp, r.range_d(65.0, 95.0), r.range_d(0.0, 1.0));
        DynamicLoudnessSetVolumeAttenuation(&g_jdsp, r.range_d(0.0, 45.0));
        DynamicLoudnessEnable(&g_jdsp);
    } else {
        DynamicLoudnessDisable(&g_jdsp);
    }

    // ADAA-1 Vacuum Tube
    if (flags & 0x08) {
        VacuumTubeSetGain(&g_jdsp, r.range_d(0.0, 6.0));
        VacuumTubeEnable(&g_jdsp);
    } else {
        VacuumTubeDisable(&g_jdsp);
    }

    // Dynamic Bass Boost
    if (flags & 0x10) {
        BassBoostSetParam(&g_jdsp, r.range_f(0.0f, 12.0f));
        BassBoostEnable(&g_jdsp);
    } else {
        BassBoostDisable(&g_jdsp);
    }

    // IEC 61672-1 Ear Safety
    if (flags & 0x20) {
        const uint8_t esFlags = r.u8();
        EarSafetySetParams(&g_jdsp, esFlags & 1, (esFlags >> 1) & 1,
                           r.range_d(75.0, 115.0), r.range_d(70.0, 95.0));
        EarSafetySetVolume(&g_jdsp, r.range_d(-40.0, 0.0));
        EarSafetySetSpeakerPaused(&g_jdsp, (esFlags >> 2) & 1);
        EarSafetyEnable(&g_jdsp);
    } else {
        EarSafetyDisable(&g_jdsp);
    }

    // Reverb (classic 0..18 + Modern FDN 19..20)
    if (flags & 0x40) {
        const int preset = static_cast<int>(r.u8() % 21);
        Reverb_SetParam(&g_jdsp, preset);
        ReverbEnable(&g_jdsp);
    } else {
        ReverbDisable(&g_jdsp);
    }

    // Crossfeed (BS2B 0..1, HRTF 2..5, Natural Externalization 6)
    if (flags & 0x80) {
        const int mode = static_cast<int>(r.u8() % 7);
        CrossfeedChangeMode(&g_jdsp, mode);
        CrossfeedEnable(&g_jdsp, 1);
    } else {
        CrossfeedDisable(&g_jdsp);
    }

    // Fill stereo input clamped to finite [-4.0f, 4.0f]
    float inL[kMaxBlock];
    float inR[kMaxBlock];
    float outL[kMaxBlock];
    float outR[kMaxBlock];
    for (size_t i = 0; i < blockSize; ++i) {
        const float l = (r.pos + 2 <= r.size) ? r.range_f(-4.0f, 4.0f) : 0.0f;
        const float ri = (r.pos + 2 <= r.size) ? r.range_f(-4.0f, 4.0f) : l;
        inL[i] = std::isfinite(l) ? std::clamp(l, -4.0f, 4.0f) : 0.0f;
        inR[i] = std::isfinite(ri) ? std::clamp(ri, -4.0f, 4.0f) : 0.0f;
    }

    g_jdsp.processFloatDeinterleaved(&g_jdsp, inL, inR, outL, outR, blockSize);

    for (size_t i = 0; i < blockSize; ++i) {
        if (!std::isfinite(outL[i]) || !std::isfinite(outR[i]) ||
            std::fabs(outL[i]) > 100.0f || std::fabs(outR[i]) > 100.0f) {
            std::abort();
        }
    }
    return 0;
}
