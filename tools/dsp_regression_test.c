/*
 * Automated host-side DSP golden-master & stability regression test for TarnDSP (libjamesdsp).
 * Compiles natively on Linux (gcc/clang) and verifies 24 mathematical & stability guarantees:
 *   1-7. Core chain stability (silence, limiter, DBB, Vacuum Tube, PEQ, PFFFT Convolver, combined)
 *   8.   Vicanek (2016) Matched PEQ high-frequency accuracy at 12 kHz & 16 kHz (de-cramped)
 *   9.   Lookahead True-Peak Limiter (ITU-R BS.1770-5 ISP suppression on Fs/4 45-deg worst-case)
 *  10.   ADAA-1 Vacuum Tube (DAFx-16) runs at 1x >= 40 kHz with clean 2nd-harmonic warmth
 *  11.   ISO 226:2023 Dynamic Loudness contour (flat at 0 dB att, bass+air boost at -25 dB)
 *  12.   Zavalishin TPT/ZDF shelving zipper-free stability under rapid volume sweeps
 * 13-15. IEC 61672-1 Ear Safety A-weighting, Smart Auto-Guard & Spike Guard
 *  16.   Long 2-stage stereo PFFFT Convolver (65,536 taps, head+tail zero-crash / zero-leak)
 *  17.   All 12 effects stacked + Crossfeed modes 0-5 across odd/even block sizes & 44.1/96/48 kHz SR switches
 *  18.   Multithreaded audio + UI parameter torture test (Crossfeed / Reverb / Compander / EQ / Soundstage)
 *  19.   BS.1770-5 true-peak limiter alignment (exact 144-sample latency, 0.00 dB overshoot, 0.25/0.45 Fs, 0 ms mode)
 *  20.   Gammatone compander (tfresolution == 3) across granularity 0-3 on stereo & hard-panned signals
 *  21.   PEQ preamp-only path (0 bands, -6 dB) & Dynamic Loudness coefficient cache settle/resume
 *  22.   Extreme inputs, subnormals/denormals (1e-38f), extreme PEQ gains/Qs & rapid SR/parameter sweeps
 *  23.   Modern 8-line Hadamard FDN Reverb (presets 19 & 20 across 44.1/48/96 kHz + lazy alloc/switch)
 *  24.   Binaural Externalization (crossfeed mode 6 across 44.1/48/96 kHz + diffuse tail + mode 0..6 switch)
 *  25.   Psychoacoustic Virtual Bass (40 Hz -> 80/120 Hz ADAA-1 harmonics, 0% bit-exact passthrough, NaN recovery)
 *  26.   Per-Ear Hearing Match (asymmetric L/R +6 dB @ 4 kHz, 0% unity, >8 dB clamp + makeup headroom)
 */

#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "jdsp_header.h"
#include "Effects/modernReverb.h"

#define SR 48000
#define BLOCK 1024
#define BLOCKS 12
#define TOTAL_FRAMES (BLOCK * BLOCKS)

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static void gen_test_signal(float *inL, float *inR, int n) {
    for (int i = 0; i < n; i++) {
        double t = (double)i / (double)SR;
        double sL = 0.22 * sin(2.0 * M_PI * 62.0 * t)
                  + 0.18 * sin(2.0 * M_PI * 440.0 * t)
                  + 0.12 * sin(2.0 * M_PI * 3100.0 * t)
                  + 0.06 * sin(2.0 * M_PI * 9500.0 * t);
        double sR = 0.22 * sin(2.0 * M_PI * 62.0 * t + 0.3)
                  + 0.18 * sin(2.0 * M_PI * 523.25 * t)
                  + 0.12 * sin(2.0 * M_PI * 2800.0 * t)
                  + 0.06 * sin(2.0 * M_PI * 8200.0 * t);
        double env = (i < 256) ? (double)i / 256.0 : 1.0;
        inL[i] = (float)(sL * env);
        inR[i] = (float)(sR * env);
    }
}

static void gen_sine(float *inL, float *inR, int n, double freq, double amp) {
    for (int i = 0; i < n; i++) {
        double s = amp * sin(2.0 * M_PI * freq * (double)i / (double)SR);
        inL[i] = (float)s;
        inR[i] = (float)s;
    }
}

typedef struct {
    double rmsL, rmsR;
    double peakL, peakR;
    double maxStep;
    int nonFinite;
} Stats;

static Stats measure(const float *L, const float *R, int n, int skip) {
    Stats s = {0};
    double sumL = 0.0, sumR = 0.0;
    int cnt = 0;
    for (int i = skip; i < n; i++) {
        float l = L[i], r = R[i];
        if (!isfinite(l) || !isfinite(r)) {
            s.nonFinite++;
            continue;
        }
        double al = fabs((double)l), ar = fabs((double)r);
        if (al > s.peakL) s.peakL = al;
        if (ar > s.peakR) s.peakR = ar;
        sumL += (double)l * (double)l;
        sumR += (double)r * (double)r;
        if (i > skip) {
            double dl = fabs((double)l - (double)L[i - 1]);
            double dr = fabs((double)r - (double)R[i - 1]);
            if (dl > s.maxStep) s.maxStep = dl;
            if (dr > s.maxStep) s.maxStep = dr;
        }
        cnt++;
    }
    if (cnt > 0) {
        s.rmsL = sqrt(sumL / cnt);
        s.rmsR = sqrt(sumR / cnt);
    }
    return s;
}

static double goertzel_mag(const float *x, int start, int len, double targetFreq) {
    double omega = 2.0 * M_PI * targetFreq / (double)SR;
    double coeff = 2.0 * cos(omega);
    double q0 = 0.0, q1 = 0.0, q2 = 0.0;
    for (int i = 0; i < len; i++) {
        double w = 0.5 * (1.0 - cos(2.0 * M_PI * i / (double)(len - 1)));
        q0 = coeff * q1 - q2 + (double)x[start + i] * w;
        q2 = q1;
        q1 = q0;
    }
    double magSq = q1 * q1 + q2 * q2 - q1 * q2 * coeff;
    return (magSq > 0.0) ? sqrt(magSq) / (len * 0.25) : 0.0;
}

static double measure_true_peak_4x(const float *x, int n, int skip) {
    double pk = 0.0;
    for (int i = skip + 3; i < n; i++) {
        double y0 = x[i - 3], y1 = x[i - 2], y2 = x[i - 1], y3 = x[i];
        double a = fabs(y1);
        if (a > pk) pk = a;
        double p25 = fabs(-0.0703125 * y0 + 0.8671875 * y1 + 0.2265625 * y2 - 0.0234375 * y3);
        double p50 = fabs(-0.0625    * y0 + 0.5625    * y1 + 0.5625    * y2 - 0.0625    * y3);
        double p75 = fabs(-0.0234375 * y0 + 0.2265625 * y1 + 0.8671875 * y2 - 0.0703125 * y3);
        if (p25 > pk) pk = p25;
        if (p50 > pk) pk = p50;
        if (p75 > pk) pk = p75;
    }
    return pk;
}

static void run_dsp(JamesDSPLib *jdsp, const float *inL, const float *inR, float *outL, float *outR) {
    for (int b = 0; b < BLOCKS; b++) {
        int off = b * BLOCK;
        jdsp->processFloatDeinterleaved(jdsp, (float *)(inL + off), (float *)(inR + off), outL + off, outR + off, BLOCK);
    }
}

static int check_case(const char *name, Stats s, double minRms, double maxPeak) {
    int ok = (s.nonFinite == 0) && (s.rmsL >= minRms) && (s.rmsR >= minRms)
          && (s.peakL <= maxPeak) && (s.peakR <= maxPeak);
    printf("[%s] %-24s rmsL=%.5f rmsR=%.5f peakL=%.5f peakR=%.5f maxStep=%.5f nonFinite=%d\n",
           ok ? "PASS" : "FAIL", name, s.rmsL, s.rmsR, s.peakL, s.peakR, s.maxStep, s.nonFinite);
    return ok ? 0 : 1;
}

typedef struct {
    JamesDSPLib *jdsp;
    atomic_int stop;
    atomic_int badSamples;
} TortureCtx;

static void *torture_audio_worker(void *arg) {
    TortureCtx *ctx = (TortureCtx *)arg;
    float inL[960], inR[960], outL[960], outR[960];
    for (int i = 0; i < 960; i++) {
        inL[i] = 0.25f * sinf(2.0f * (float)M_PI * 440.0f * i / 48000.0f);
        inR[i] = 0.25f * cosf(2.0f * (float)M_PI * 660.0f * i / 48000.0f);
    }
    int bad = 0;
    while (!atomic_load(&ctx->stop)) {
        ctx->jdsp->processFloatDeinterleaved(ctx->jdsp, inL, inR, outL, outR, 960);
        for (int i = 0; i < 960; i++) {
            if (!isfinite(outL[i]) || !isfinite(outR[i])) bad++;
        }
    }
    atomic_store(&ctx->badSamples, bad);
    return NULL;
}

static unsigned char *read_file_bytes(const char *path, size_t *outLen) {
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz <= 0) { fclose(f); return NULL; }
    unsigned char *buf = (unsigned char *)malloc((size_t)sz);
    if (!buf) { fclose(f); return NULL; }
    size_t n = fread(buf, 1, (size_t)sz, f);
    fclose(f);
    *outLen = n;
    return buf;
}

int main(void) {
    int failures = 0;
    float *inL = calloc(TOTAL_FRAMES, sizeof(float));
    float *inR = calloc(TOTAL_FRAMES, sizeof(float));
    float *outL = calloc(TOTAL_FRAMES, sizeof(float));
    float *outR = calloc(TOTAL_FRAMES, sizeof(float));

    JamesDSPLib jdsp;
    JamesDSPGlobalMemoryAllocation();
    {
        size_t sLen = 0, lLen = 0;
        unsigned char *sBuf = read_file_bytes("app/src/main/assets/hrtf_short.flac", &sLen);
        unsigned char *lBuf = read_file_bytes("app/src/main/assets/hrtf_long.flac", &lLen);
        if (!sBuf || !lBuf) {
            fprintf(stderr, "FATAL: failed to load app/src/main/assets/hrtf_*.flac\n");
            free(sBuf); free(lBuf);
            return 1;
        }
        JamesDSPSetBlobData(sBuf, sLen, lBuf, lLen);
        free(sBuf);
        free(lBuf);
    }
    JamesDSPInit(&jdsp, BLOCK, (float)SR);
    JLimiterSetCoefficients(&jdsp, -0.1, 28.0);

    /* 1. Silence test */
    run_dsp(&jdsp, inL, inR, outL, outR);
    Stats stSilent = measure(outL, outR, TOTAL_FRAMES, BLOCK);
    int silentOk = (stSilent.nonFinite == 0 && stSilent.peakL < 1e-6 && stSilent.peakR < 1e-6);
    printf("[%s] %-24s peakL=%.2e peakR=%.2e\n", silentOk ? "PASS" : "FAIL", "silence_passthrough", stSilent.peakL, stSilent.peakR);
    if (!silentOk) failures++;

    /* Generate deterministic stereo tone */
    gen_test_signal(inL, inR, TOTAL_FRAMES);

    /* 2. Limiter passthrough */
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("limiter_only", measure(outL, outR, TOTAL_FRAMES, BLOCK), 0.15, 0.999);

    /* 3. Dynamic Bass Boost */
    BassBoostSetParam(&jdsp, 5.2f);
    BassBoostEnable(&jdsp);
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("dbb_5.2dB", measure(outL, outR, TOTAL_FRAMES, BLOCK), 0.18, 1.01);
    BassBoostDisable(&jdsp);

    /* 4. Vacuum Tube */
    VacuumTubeSetGain(&jdsp, 0.25f);
    VacuumTubeEnable(&jdsp);
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("vacuum_tube", measure(outL, outR, TOTAL_FRAMES, BLOCK), 0.15, 1.01);
    VacuumTubeDisable(&jdsp);

    /* 5. Native 64-bit Parametric EQ */
    double freqs[3] = {80.0, 1000.0, 8000.0};
    double gains[3] = {3.5, -2.0, 2.5};
    double qs[3] = {0.71, 1.4, 0.71};
    int types[3] = {1, 0, 2};
    ParametricEqSetBands(&jdsp, -3.5, 3, freqs, gains, qs, types);
    ParametricEqEnable(&jdsp);
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("native_biquad_peq", measure(outL, outR, TOTAL_FRAMES, BLOCK), 0.10, 1.01);
    ParametricEqDisable(&jdsp);

    /* 6. PFFFT Convolver */
    int irLen = 2048;
    float *ir = calloc(irLen, sizeof(float));
    ir[0] = 0.75f;
    for (int i = 1; i < 64; i++) ir[i] = 0.15f * expf(-0.12f * i) * cosf(0.3f * i);
    Convolver1DLoadImpulseResponse(&jdsp, ir, 1, irLen, 1);
    Convolver1DEnable(&jdsp);
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("pffft_convolver", measure(outL, outR, TOTAL_FRAMES, BLOCK * 2), 0.10, 1.01);

    /* 7. Combined real-world preset */
    BassBoostEnable(&jdsp);
    VacuumTubeEnable(&jdsp);
    run_dsp(&jdsp, inL, inR, outL, outR);
    failures += check_case("combined_user_chain", measure(outL, outR, TOTAL_FRAMES, BLOCK * 2), 0.12, 1.01);
    BassBoostDisable(&jdsp);
    VacuumTubeDisable(&jdsp);
    Convolver1DDisable(&jdsp);

    /* 8. Vicanek (2016) Matched PEQ HF de-cramp accuracy at 12 kHz peaking +6 dB & 10 kHz high shelf +6 dB */
    {
        double fPk[1] = {12000.0}, gPk[1] = {6.0}, qPk[1] = {1.4}; int tPk[1] = {0};
        ParametricEqSetBands(&jdsp, -6.0, 1, fPk, gPk, qPk, tPk);
        ParametricEqEnable(&jdsp);
        gen_sine(inL, inR, TOTAL_FRAMES, 12000.0, 0.25);
        run_dsp(&jdsp, inL, inR, outL, outR);
        // With -6 dB preamp + 6 dB peak at 12 kHz, net gain at 12 kHz must be ~0.0 dB
        double rmsIn = 0.25 / sqrt(2.0);
        Stats stPk = measure(outL, outR, TOTAL_FRAMES, BLOCK * 2);
        double pkDb = 20.0 * log10(stPk.rmsL / rmsIn);

        // Also verify off-center 16 kHz high-shelf +6 dB matches analog response (not cramped to 0 dB)
        double fHs[1] = {10000.0}, gHs[1] = {6.0}, qHs[1] = {0.71}; int tHs[1] = {2};
        ParametricEqSetBands(&jdsp, -6.0, 1, fHs, gHs, qHs, tHs);
        gen_sine(inL, inR, TOTAL_FRAMES, 16000.0, 0.25);
        run_dsp(&jdsp, inL, inR, outL, outR);
        Stats stHs = measure(outL, outR, TOTAL_FRAMES, BLOCK * 2);
        double hsDb = 20.0 * log10(stHs.rmsL / rmsIn); // analog prototype at 16 kHz is ~-0.6 dB (i.e. +5.4 dB boost - 6 dB preamp)
        int ok = (stPk.nonFinite == 0 && stHs.nonFinite == 0 && fabs(pkDb) < 0.20 && hsDb > -1.3 && hsDb < 0.2);
        printf("[%s] %-24s peak12kErr=%+.3fdB hs16kNet=%+.3fdB\n", ok ? "PASS" : "FAIL", "vicanek_peq_hf_decramp", pkDb, hsDb);
        if (!ok) failures++;
        ParametricEqDisable(&jdsp);
    }

    /* 9. Lookahead True-Peak Limiter ISP suppression (worst-case Fs/4 45-deg signal = +2.56 dBTP inter-sample peak) */
    {
        JLimiterSetTruePeak(&jdsp, 1);
        JLimiterSetCoefficients(&jdsp, -1.0, 40.0); // -1.0 dBTP ceiling = 0.8913
        for (int i = 0; i < TOTAL_FRAMES; i++) {
            // Fs/4 sine at 45 deg: sample values are +-0.95 (-0.45 dBFS), true peak is 0.95*sqrt(2) = 1.3435 (+2.56 dBTP!)
            float s = (float)(1.3435 * sin(2.0 * M_PI * (SR / 4.0) * (double)i / (double)SR + M_PI / 4.0));
            inL[i] = s;
            inR[i] = s;
        }
        run_dsp(&jdsp, inL, inR, outL, outR);
        Stats stLim = measure(outL, outR, TOTAL_FRAMES, BLOCK * 2);
        double outTp = measure_true_peak_4x(outL, TOTAL_FRAMES, BLOCK * 2);
        double trueContPeak = stLim.peakL * sqrt(2.0); // exact continuous peak for Fs/4 at 45 deg
        int ok = (stLim.nonFinite == 0 && stLim.peakL <= 0.905 && outTp <= 0.915 && trueContPeak <= 0.8913);
        printf("[%s] %-24s samplePeak=%.4f contPeak=%.4f truePeak4x=%.4f (ceiling=0.8913)\n",
               ok ? "PASS" : "FAIL", "true_peak_lookahead_isp", stLim.peakL, trueContPeak, outTp);
        if (!ok) failures++;
        JLimiterSetCoefficients(&jdsp, -0.1, 28.0);
    }

    /* 10. ADAA-1 Vacuum Tube: runs 1x at 48 kHz + produces clean 2nd-harmonic warmth */
    {
        VacuumTubeSetGain(&jdsp, 3.0);
        VacuumTubeEnable(&jdsp);
        gen_sine(inL, inR, TOTAL_FRAMES, 1000.0, 0.35);
        run_dsp(&jdsp, inL, inR, outL, outR);
        double h1 = goertzel_mag(outL, BLOCK * 3, 4096, 1000.0);
        double h2 = goertzel_mag(outL, BLOCK * 3, 4096, 2000.0);
        double h2RatioDb = 20.0 * log10((h2 + 1e-12) / (h1 + 1e-12));
        int ok = (jdsp.tube.needOversample == 0 && h1 > 0.25 && h2RatioDb > -45.0 && h2RatioDb < -10.0);
        printf("[%s] %-24s oversample=%d h1=%.4f h2=%.4f (H2/H1=%.1fdB)\n",
               ok ? "PASS" : "FAIL", "adaa1_vacuum_tube_warmth", jdsp.tube.needOversample, h1, h2, h2RatioDb);
        if (!ok) failures++;
        VacuumTubeDisable(&jdsp);
    }

    /* 11. ISO 226:2023 Dynamic Loudness contour (flat at 0 dB att; warm bass + subtle air at -25 dB) */
    {
        DynamicLoudnessSetParams(&jdsp, 80.0, 1.0);
        DynamicLoudnessEnable(&jdsp);
        double rmsRef = 0.18 / sqrt(2.0);

        // At 0 dB attenuation -> flat (measure over exact integer 60 Hz cycles: 800 samples/cycle)
        DynamicLoudnessSetVolumeAttenuation(&jdsp, 0.0);
        gen_sine(inL, inR, TOTAL_FRAMES, 60.0, 0.18);
        run_dsp(&jdsp, inL, inR, outL, outR);
        double flat60Db = 20.0 * log10(measure(outL, outR, 4096 + 8000, 4096).rmsL / rmsRef);

        // At 25 dB attenuation (quiet night listening) -> clear 60 Hz boost + subtle 12 kHz air
        DynamicLoudnessSetVolumeAttenuation(&jdsp, 25.0);
        gen_sine(inL, inR, TOTAL_FRAMES, 60.0, 0.18);
        run_dsp(&jdsp, inL, inR, outL, outR);
        double quiet60Db = 20.0 * log10(measure(outL, outR, 4096 + 8000, 4096).rmsL / rmsRef);

        gen_sine(inL, inR, TOTAL_FRAMES, 12000.0, 0.18);
        run_dsp(&jdsp, inL, inR, outL, outR);
        double quiet12kDb = 20.0 * log10(measure(outL, outR, 4096 + 8000, 4096).rmsL / rmsRef);

        int ok = (fabs(flat60Db) < 0.02 && quiet60Db > 5.0 && quiet60Db < 11.5 && quiet12kDb > 1.0 && quiet12kDb < 3.5);
        printf("[%s] %-24s flat60=%+.2fdB quiet60=%+.2fdB quiet12k=%+.2fdB\n",
               ok ? "PASS" : "FAIL", "iso226_loudness_contour", flat60Db, quiet60Db, quiet12kDb);
        if (!ok) failures++;
    }

    /* 12. Zavalishin TPT/ZDF shelving zipper-free stability under rapid volume sweeps */
    {
        gen_test_signal(inL, inR, TOTAL_FRAMES);
        int pos = 0;
        double sweep[4] = {0.0, 35.0, 5.0, 30.0};
        int stepIdx = 0;
        while (pos < TOTAL_FRAMES) {
            int chunk = 128;
            if (pos + chunk > TOTAL_FRAMES) chunk = TOTAL_FRAMES - pos;
            DynamicLoudnessSetVolumeAttenuation(&jdsp, sweep[stepIdx++ & 3]);
            jdsp.processFloatDeinterleaved(&jdsp, inL + pos, inR + pos, outL + pos, outR + pos, chunk);
            pos += chunk;
        }
        Stats stSw = measure(outL, outR, TOTAL_FRAMES, BLOCK);
        int ok = (stSw.nonFinite == 0 && stSw.peakL < 1.05 && stSw.maxStep < 0.45);
        printf("[%s] %-24s peakL=%.4f maxStep=%.4f nonFinite=%d\n",
               ok ? "PASS" : "FAIL", "iso226_zdf_zipper_free", stSw.peakL, stSw.maxStep, stSw.nonFinite);
        if (!ok) failures++;
        DynamicLoudnessDisable(&jdsp);
    }

    /* 13. IEC 61672-1 A-weighting accuracy & monitor-only zero-alteration check */
    {
        EarSafetySetParams(&jdsp, 0, 0, 100.0, 82.0);
        EarSafetySetVolume(&jdsp, 0.0);
        EarSafetySetSpeakerPaused(&jdsp, 0);
        EarSafetyEnable(&jdsp);
        double amp = pow(10.0, -10.0 / 20.0); // -10 dBFS sine -> 90.0 dBA at 1 kHz

        gen_sine(inL, inR, TOTAL_FRAMES, 1000.0, amp);
        for (int r = 0; r < 3; r++) run_dsp(&jdsp, inL, inR, outL, outR);
        double dba1k = jdsp.earSafety.currentEstimatedDba;
        double redMon = jdsp.earSafety.currentReductionDb;

        gen_sine(inL, inR, TOTAL_FRAMES, 100.0, amp);
        for (int r = 0; r < 4; r++) run_dsp(&jdsp, inL, inR, outL, outR);
        double dba100 = jdsp.earSafety.currentEstimatedDba;

        gen_sine(inL, inR, TOTAL_FRAMES, 4000.0, amp);
        for (int r = 0; r < 4; r++) run_dsp(&jdsp, inL, inR, outL, outR);
        double dba4k = jdsp.earSafety.currentEstimatedDba;

        double diff100 = dba100 - dba1k; // IEC 61672-1 target: -19.1 dB
        double diff4k = dba4k - dba1k;   // IEC 61672-1 target: +1.0 dB
        int ok = (fabs(dba1k - 90.0) < 0.25 && fabs(redMon) < 0.01 &&
                  fabs(diff100 - (-19.1)) < 0.6 && fabs(diff4k - 1.0) < 0.5);
        printf("[%s] %-24s 1k=%.2fdBA 100Hz=%+.2fdB 4kHz=%+.2fdB red=%.2fdB\n",
               ok ? "PASS" : "FAIL", "ear_safety_a_weighting", dba1k, diff100, diff4k, redMon);
        if (!ok) failures++;
    }

    /* 14. Ear Safety Smart Auto-Guard holds sustained listening near safe ceiling */
    {
        EarSafetySetParams(&jdsp, 1, 0, 100.0, 82.0);
        EarSafetySetVolume(&jdsp, 0.0);
        EarSafetyEnable(&jdsp);
        double amp = pow(10.0, -3.0 / 20.0); // 97 dBA raw -> expect ~-15 dB guard to ~82 dBA
        gen_sine(inL, inR, TOTAL_FRAMES, 1000.0, amp);
        for (int r = 0; r < 14; r++) run_dsp(&jdsp, inL, inR, outL, outR);
        Stats stGuard = measure(outL, outR, TOTAL_FRAMES, BLOCK);
        double estDba = jdsp.earSafety.currentEstimatedDba;
        double redDb = jdsp.earSafety.currentReductionDb;
        int ok = (stGuard.nonFinite == 0 && fabs(estDba - 82.0) < 1.0 && redDb < -13.0 && redDb > -17.0);
        printf("[%s] %-24s est=%.2fdBA red=%.2fdB nonFinite=%d\n",
               ok ? "PASS" : "FAIL", "ear_safety_auto_guard", estDba, redDb, stGuard.nonFinite);
        if (!ok) failures++;
    }

    /* 15. Ear Safety Spike Guard catches sudden bursts & speaker pause / disable bypasses cleanly */
    {
        EarSafetySetParams(&jdsp, 0, 1, 100.0, 82.0);
        EarSafetySetVolume(&jdsp, 0.0);
        EarSafetyEnable(&jdsp);
        gen_sine(inL, inR, TOTAL_FRAMES, 1000.0, 0.95); // loud 0 dBFS sudden scream
        run_dsp(&jdsp, inL, inR, outL, outR);
        double spikeRed = jdsp.earSafety.currentReductionDb;

        // Speaker pause must release cleanly to 0 dB reduction
        EarSafetySetSpeakerPaused(&jdsp, 1);
        for (int r = 0; r < 8; r++) run_dsp(&jdsp, inL, inR, outL, outR);
        double pausedRed = jdsp.earSafety.currentReductionDb;

        EarSafetyDisable(&jdsp);
        int ok = (spikeRed < -10.0 && fabs(pausedRed) < 0.05 && jdsp.earSafetyEnabled == 0);
        printf("[%s] %-24s spikeRed=%.2fdB pausedRed=%.2fdB\n",
               ok ? "PASS" : "FAIL", "ear_safety_spike_pause", spikeRed, pausedRed);
        if (!ok) failures++;
    }

    /* 16. Long 2-stage stereo PFFFT Convolver (65536 taps -> exercises head + tail PFFFT path) */
    {
        const size_t longIrLen = 65536;
        float *longIr = (float *)calloc(longIrLen * 2, sizeof(float));
        longIr[0] = 0.85f; longIr[1] = 0.85f;
        longIr[4096 * 2] = 0.08f; longIr[4096 * 2 + 1] = 0.08f;
        longIr[32000 * 2] = 0.03f; longIr[32000 * 2 + 1] = 0.03f;
        int loaded = Convolver1DLoadImpulseResponse(&jdsp, longIr, 2, longIrLen, 1);
        Convolver1DEnable(&jdsp);
        gen_test_signal(inL, inR, TOTAL_FRAMES);
        run_dsp(&jdsp, inL, inR, outL, outR);
        Stats st = measure(outL, outR, TOTAL_FRAMES, BLOCK);
        int ok = (loaded == 1 && st.nonFinite == 0 && st.rmsL > 0.05 && st.peakL <= 1.05);
        printf("[%s] %-24s loaded=%d rms=%.4f peak=%.4f nonFinite=%d\n",
               ok ? "PASS" : "FAIL", "convolver_2stage_65k", loaded, st.rmsL, st.peakL, st.nonFinite);
        if (!ok) failures++;
        Convolver1DDisable(&jdsp);
        free(longIr);
    }

    /* 17. All 12 effects stacked + Crossfeed modes 0-5 + odd block sizes + 44.1/96/48 kHz SR switches */
    {
        JamesDSPLib sjdsp;
        JamesDSPInit(&sjdsp, 128, 48000.0f);
        float *sir = (float *)calloc(4096 * 2, sizeof(float));
        sir[0] = 0.8f; sir[1] = 0.8f; sir[200] = 0.08f; sir[201] = -0.08f;
        Convolver1DLoadImpulseResponse(&sjdsp, sir, 2, 4096, 1);
        Convolver1DEnable(&sjdsp);
        VacuumTubeSetGain(&sjdsp, 2.0);
        VacuumTubeEnable(&sjdsp);
        BassBoostSetParam(&sjdsp, 5.0f);
        BassBoostEnable(&sjdsp);
        double eqF[15] = {25,40,63,100,160,250,400,630,1000,1600,2500,4000,6300,10000,16000};
        double eqG[15] = {1.5,1,0,0,0,0,0,0,0,0,0,0,1,1.5,1};
        MultimodalEqualizerAxisInterpolation(&sjdsp, 0, 0, eqF, eqG);
        MultimodalEqualizerEnable(&sjdsp, 1);
        ArbitraryResponseEqualizerStringParser(&sjdsp, "GraphicEQ: 20 1; 1000 0; 16000 1;");
        ArbitraryResponseEqualizerEnable(&sjdsp, 1);
        double pf[2] = {100.0, 12000.0}, pg[2] = {1.5, 1.5}, pq[2] = {1.0, 1.0};
        int pt[2] = {0, 0};
        ParametricEqSetBands(&sjdsp, -2.0, 2, pf, pg, pq, pt);
        ParametricEqEnable(&sjdsp);
        CompressorSetParam(&sjdsp, 0.22f, 2, 0, 1);
        CompressorEnable(&sjdsp, 1);
        StereoEnhancementSetParam(&sjdsp, 0.8f);
        StereoEnhancementEnable(&sjdsp);
        Reverb_SetParam(&sjdsp, 0);
        ReverbEnable(&sjdsp);
        DynamicLoudnessSetParams(&sjdsp, 80.0, 0.75);
        DynamicLoudnessSetVolumeAttenuation(&sjdsp, 15.0);
        DynamicLoudnessEnable(&sjdsp);
        EarSafetySetParams(&sjdsp, 1, 1, 100.0, 82.0);
        EarSafetyEnable(&sjdsp);
        JLimiterSetCoefficients(&sjdsp, -0.1, 60.0);
        JLimiterSetTruePeak(&sjdsp, 1);

        const size_t sizes[] = {240, 480, 960, 1024, 1920, 513};
        int bad = 0;
        float maxPk = 0.0f;
        gen_test_signal(inL, inR, TOTAL_FRAMES);
        for (int mode = 0; mode <= 5; mode++) {
            CrossfeedChangeMode(&sjdsp, mode);
            CrossfeedEnable(&sjdsp, 1);
            for (size_t s = 0; s < sizeof(sizes) / sizeof(sizes[0]); s++) {
                size_t n = sizes[s];
                sjdsp.processFloatDeinterleaved(&sjdsp, inL, inR, outL, outR, n);
                for (size_t i = 0; i < n; i++) {
                    if (!isfinite(outL[i]) || !isfinite(outR[i])) bad++;
                    if (fabsf(outL[i]) > maxPk) maxPk = fabsf(outL[i]);
                    if (fabsf(outR[i]) > maxPk) maxPk = fabsf(outR[i]);
                }
            }
        }
        float rates[] = {44100.0f, 96000.0f, 48000.0f};
        for (int r = 0; r < 3; r++) {
            JamesDSPSetSampleRate(&sjdsp, rates[r], 1);
            sjdsp.processFloatDeinterleaved(&sjdsp, inL, inR, outL, outR, 960);
            for (size_t i = 0; i < 960; i++) {
                if (!isfinite(outL[i]) || !isfinite(outR[i])) bad++;
            }
        }
        int ok = (bad == 0 && maxPk <= 1.25f);
        printf("[%s] %-24s bad=%d maxPk=%.4f (all 12 FX + 6 XF modes + 3 SRs)\n",
               ok ? "PASS" : "FAIL", "stacked_all_fx_sr_switch", bad, maxPk);
        if (!ok) failures++;
        free(sir);
        JamesDSPFree(&sjdsp);
    }

    /* 18. Multithreaded concurrency torture test (audio thread vs rapid UI toggles) */
    {
        JamesDSPLib tjdsp;
        JamesDSPInit(&tjdsp, 1024, 48000.0f);
        JLimiterSetCoefficients(&tjdsp, -0.1, 60.0);
        JLimiterSetTruePeak(&tjdsp, 1);
        TortureCtx ctx = { .jdsp = &tjdsp, .stop = 0, .badSamples = 0 };
        pthread_t th;
        pthread_create(&th, NULL, torture_audio_worker, &ctx);

        double pf[2] = {120.0, 8000.0}, pg[2] = {2.0, -1.5}, pq[2] = {1.0, 1.0};
        int pt[2] = {0, 0};
        for (int iter = 0; iter < 24; iter++) {
            int m = iter % 6;
            CrossfeedChangeMode(&tjdsp, m);
            CrossfeedEnable(&tjdsp, 1);
            if (iter % 2 == 0) {
                StereoEnhancementSetParam(&tjdsp, 0.75f);
                StereoEnhancementEnable(&tjdsp);
                Reverb_SetParam(&tjdsp, iter % 5);
                ReverbEnable(&tjdsp);
                BassBoostSetParam(&tjdsp, 4.0f);
                BassBoostEnable(&tjdsp);
                VacuumTubeSetGain(&tjdsp, 2.0);
                VacuumTubeEnable(&tjdsp);
                ParametricEqSetBands(&tjdsp, -1.0, 2, pf, pg, pq, pt);
                ParametricEqEnable(&tjdsp);
                DynamicLoudnessSetVolumeAttenuation(&tjdsp, 10.0);
                DynamicLoudnessEnable(&tjdsp);
                EarSafetyEnable(&tjdsp);
            } else {
                CrossfeedDisable(&tjdsp);
                StereoEnhancementDisable(&tjdsp);
                ReverbDisable(&tjdsp);
                BassBoostDisable(&tjdsp);
                VacuumTubeDisable(&tjdsp);
                ParametricEqDisable(&tjdsp);
                DynamicLoudnessDisable(&tjdsp);
                EarSafetyDisable(&tjdsp);
            }
        }
        atomic_store(&ctx.stop, 1);
        pthread_join(th, NULL);
        int bad = atomic_load(&ctx.badSamples);
        int ok = (bad == 0);
        printf("[%s] %-24s bad=%d (24 concurrent multi-FX toggle cycles)\n",
               ok ? "PASS" : "FAIL", "multithread_fx_torture", bad);
        if (!ok) failures++;
        JamesDSPFree(&tjdsp);
    }

    /* 19. BS.1770-5 True-Peak Limiter alignment (144-sample latency, 0.00 dB overshoot, 0.25/0.45 Fs, 0 ms mode) */
    {
        const double ceiling = pow(10.0, -1.0 / 20.0); // 0.891250938 (-1.0 dBTP)
        JamesDSPLib ljdsp;
        JamesDSPInit(&ljdsp, BLOCK, (float)SR);
        JLimiterSetTruePeak(&ljdsp, 1);
        JLimiterSetCoefficients(&ljdsp, -1.0, 40.0);

        // 19a. Exact 144-sample (3.0 ms @ 48 kHz) latency on a sub-threshold impulse
        // Settle initial envOverThreshold (1.0f from JLimiterInit) down to -1.0 dBTP threshold first
        memset(inL, 0, TOTAL_FRAMES * sizeof(float));
        memset(inR, 0, TOTAL_FRAMES * sizeof(float));
        run_dsp(&ljdsp, inL, inR, outL, outR);
        run_dsp(&ljdsp, inL, inR, outL, outR);
        memset(outL, 0, BLOCK * sizeof(float));
        memset(outR, 0, BLOCK * sizeof(float));
        inL[10] = 0.5f;
        inR[10] = 0.5f;
        ljdsp.processFloatDeinterleaved(&ljdsp, inL, inR, outL, outR, BLOCK);
        int impIdx = -1;
        float impPeak = 0.0f;
        float impLeak = 0.0f;
        for (int i = 0; i < BLOCK; i++) {
            float a = fabsf(outL[i]);
            if (a > impPeak) {
                impPeak = a;
                impIdx = i;
            }
        }
        for (int i = 0; i < BLOCK; i++) {
            if (i != impIdx && fabsf(outL[i]) > impLeak) impLeak = fabsf(outL[i]);
        }
        int lat = impIdx - 10;

        // 19b. Hot transient impulse held at or below -1.0 dBTP (0.00 dB overshoot)
        memset(inL, 0, BLOCK * sizeof(float));
        memset(inR, 0, BLOCK * sizeof(float));
        inL[20] = 2.0f;
        inR[20] = 2.0f;
        ljdsp.processFloatDeinterleaved(&ljdsp, inL, inR, outL, outR, BLOCK);
        Stats stImp = measure(outL, outR, BLOCK, 0);

        // 19c. 0.25 Fs (12 kHz) 45-deg worst-case tone: continuous peak = samplePeak * sqrt(2)
        for (int i = 0; i < TOTAL_FRAMES; i++) {
            float s = (float)(1.3435 * sin(2.0 * M_PI * (SR * 0.25) * (double)i / (double)SR + M_PI / 4.0));
            inL[i] = s;
            inR[i] = s;
        }
        run_dsp(&ljdsp, inL, inR, outL, outR);
        Stats st25 = measure(outL, outR, TOTAL_FRAMES, BLOCK * 2);
        double contPeak25 = st25.peakL * sqrt(2.0);

        // 19d. 0.45 Fs (21.6 kHz) near-Nyquist tone (crest-aligned phi = 0.0 -> 0.000 dB FIR/raw error)
        for (int i = 0; i < TOTAL_FRAMES; i++) {
            float s = (float)(1.25 * sin(2.0 * M_PI * (SR * 0.45) * (double)i / (double)SR));
            inL[i] = s;
            inR[i] = s;
        }
        run_dsp(&ljdsp, inL, inR, outL, outR);
        // Run a second pass so 40 ms release from 19c (1.3435) has fully settled to 19d (1.25)
        run_dsp(&ljdsp, inL, inR, outL, outR);
        // 4000 samples = 1800 exact cycles at 0.45 Fs
        Stats st45 = measure(outL, outR, BLOCK * 4 + 4000, BLOCK * 4);
        double contPeak45 = st45.rmsL * sqrt(2.0);
        double tp45 = measure_true_peak_4x(outL, TOTAL_FRAMES, BLOCK * 4);

        // Also record off-crest 0.45 Fs (phi = pi/20, worst-case half-step phase for 4x BS.1770-5 Annex 2)
        for (int i = 0; i < TOTAL_FRAMES; i++) {
            float s = (float)(1.25 * sin(2.0 * M_PI * (SR * 0.45) * (double)i / (double)SR + M_PI / 20.0));
            inL[i] = s;
            inR[i] = s;
        }
        run_dsp(&ljdsp, inL, inR, outL, outR);
        Stats st45Off = measure(outL, outR, BLOCK * 4 + 4000, BLOCK * 4);
        double contPeak45Off = st45Off.rmsL * sqrt(2.0);

        // 19e. Classic 0 ms mode: exact 0-sample impulse latency & ceiling clamp
        JLimiterSetTruePeak(&ljdsp, 0);
        JLimiterSetCoefficients(&ljdsp, -1.0, 40.0);
        memset(inL, 0, BLOCK * sizeof(float));
        memset(inR, 0, BLOCK * sizeof(float));
        inL[10] = 0.5f;
        inR[10] = 0.5f;
        ljdsp.processFloatDeinterleaved(&ljdsp, inL, inR, outL, outR, BLOCK);
        int classicIdx = -1;
        float classicImp = 0.0f;
        for (int i = 0; i < BLOCK; i++) {
            if (fabsf(outL[i]) > classicImp) {
                classicImp = fabsf(outL[i]);
                classicIdx = i;
            }
        }
        gen_sine(inL, inR, TOTAL_FRAMES, 1000.0, 1.5);
        run_dsp(&ljdsp, inL, inR, outL, outR);
        Stats stClassic = measure(outL, outR, TOTAL_FRAMES, BLOCK);

        double tol = ceiling + 1e-4;
        int ok = (lat == 144 && fabs(impPeak - 0.5) < 1e-4 && impLeak < 1e-6 &&
                  stImp.nonFinite == 0 && stImp.peakL <= tol &&
                  st25.nonFinite == 0 && contPeak25 <= tol &&
                  st45.nonFinite == 0 && st45.peakL <= tol && contPeak45 <= tol && tp45 <= tol &&
                  st45Off.nonFinite == 0 && st45Off.peakL <= tol &&
                  classicIdx == 10 && stClassic.nonFinite == 0 && stClassic.peakL <= tol);
        printf("[%s] %-24s lat=%d sub=%.5f leak=%.1e impPk=%.5f c25=%.5f c45=%.5f s45=%.5f c45off=%.5f c0msLat=%d c0msPk=%.5f\n",
               ok ? "PASS" : "FAIL", "bs1770_true_peak_align",
               lat, impPeak, impLeak, stImp.peakL, contPeak25, contPeak45, st45.peakL, contPeak45Off, classicIdx - 10, stClassic.peakL);
        if (!ok) failures++;
        JamesDSPFree(&ljdsp);
    }

    /* 20. Gammatone compander (tfresolution == 3) across granularity 0-3 on stereo & hard-panned signals */
    {
        JamesDSPLib gjdsp;
        JamesDSPInit(&gjdsp, BLOCK, (float)SR);
        JLimiterSetCoefficients(&gjdsp, -0.1, 40.0);
        double gFreq[7] = {95.0, 200.0, 400.0, 800.0, 1600.0, 3400.0, 7500.0};
        double gGain[7] = {0.8, 0.5, 0.2, -0.3, 0.4, 0.7, 0.9};
        int bad = 0;
        double maxPk = 0.0;
        int alphaOk = 1;

        for (int gran = 0; gran <= 3; gran++) {
            CompressorSetParam(&gjdsp, 0.22f, gran, 3, 1);
            CompressorSetGain(&gjdsp, gFreq, gGain, 1);
            CompressorEnable(&gjdsp, 1);
            if (!gjdsp.comp || !isfinite(gjdsp.comp->alpha) || gjdsp.comp->alpha <= 0.0f) {
                alphaOk = 0;
            }

            // 20a. Stereo multi-tone signal
            gen_test_signal(inL, inR, TOTAL_FRAMES);
            run_dsp(&gjdsp, inL, inR, outL, outR);
            Stats stStereo = measure(outL, outR, TOTAL_FRAMES, BLOCK);
            bad += stStereo.nonFinite;
            if (stStereo.rmsL < 0.05 || stStereo.rmsR < 0.05) bad++;
            if (stStereo.peakL > maxPk) maxPk = stStereo.peakL;
            if (stStereo.peakR > maxPk) maxPk = stStereo.peakR;

            // 20b. Hard-panned Left-only
            gen_test_signal(inL, inR, TOTAL_FRAMES);
            memset(inR, 0, TOTAL_FRAMES * sizeof(float));
            run_dsp(&gjdsp, inL, inR, outL, outR);
            Stats stLeft = measure(outL, outR, TOTAL_FRAMES, BLOCK);
            bad += stLeft.nonFinite;
            if (stLeft.rmsL < 0.05) bad++;
            if (stLeft.peakL > maxPk) maxPk = stLeft.peakL;
            if (stLeft.peakR > maxPk) maxPk = stLeft.peakR;

            // 20c. Hard-panned Right-only
            gen_test_signal(inL, inR, TOTAL_FRAMES);
            memset(inL, 0, TOTAL_FRAMES * sizeof(float));
            run_dsp(&gjdsp, inL, inR, outL, outR);
            Stats stRight = measure(outL, outR, TOTAL_FRAMES, BLOCK);
            bad += stRight.nonFinite;
            if (stRight.rmsR < 0.05) bad++;
            if (stRight.peakL > maxPk) maxPk = stRight.peakL;
            if (stRight.peakR > maxPk) maxPk = stRight.peakR;
        }
        CompressorDisable(&gjdsp);
        int ok = (alphaOk && bad == 0 && maxPk <= 1.05);
        printf("[%s] %-24s alphaOk=%d bad=%d maxPk=%.4f (gran 0-3, stereo + L/R pan)\n",
               ok ? "PASS" : "FAIL", "gammatone_tf3_stability", alphaOk, bad, maxPk);
        if (!ok) failures++;
        JamesDSPFree(&gjdsp);
    }

    /* 21. PEQ preamp-only path (0 bands, -6 dB) & Dynamic Loudness coefficient cache settle/resume */
    {
        JamesDSPLib pjdsp;
        JamesDSPInit(&pjdsp, BLOCK, (float)SR);
        JLimiterSetCoefficients(&pjdsp, 0.0, 40.0);

        // 21a. PEQ preamp-only (-6 dB, 0 bands -> ~0.50119 gain)
        ParametricEqSetBands(&pjdsp, -6.0, 0, NULL, NULL, NULL, NULL);
        ParametricEqEnable(&pjdsp);
        gen_sine(inL, inR, TOTAL_FRAMES, 1000.0, 0.5);
        run_dsp(&pjdsp, inL, inR, outL, outR);
        Stats stPeq = measure(outL, outR, TOTAL_FRAMES, BLOCK);
        double expectedGain = pow(10.0, -6.0 / 20.0);
        double measGain = stPeq.rmsL / (0.5 / sqrt(2.0));
        int peqOk = (pjdsp.peq.numActive == 0 && stPeq.nonFinite == 0 &&
                     fabs(measGain - expectedGain) < 5e-4 &&
                     fabs(stPeq.peakL / 0.5 - expectedGain) < 5e-4);
        ParametricEqDisable(&pjdsp);

        // 21b. Dynamic Loudness coefficient cache settle + immediate target-change resume
        DynamicLoudnessSetParams(&pjdsp, 80.0, 1.0);
        DynamicLoudnessSetVolumeAttenuation(&pjdsp, 25.0);
        DynamicLoudnessEnable(&pjdsp);
        gen_test_signal(inL, inR, TOTAL_FRAMES);
        run_dsp(&pjdsp, inL, inR, outL, outR);
        Stats stSettle = measure(outL, outR, TOTAL_FRAMES, BLOCK);
        int validSettled = pjdsp.loudness.coeffsValid;
        double settledBass = pjdsp.loudness.curBassDb;
        double settledTgt = pjdsp.loudness.targetBassDb;
        double settledM2L = pjdsp.loudness.m2L;

        // Re-run with unchanged target: cached coefficient must stay bit-identical
        pjdsp.processFloatDeinterleaved(&pjdsp, inL, inR, outL, outR, BLOCK);
        int cacheHeld = (pjdsp.loudness.coeffsValid == 1 && pjdsp.loudness.m2L == settledM2L);

        // Immediately jump target to 5 dB attenuation: must resume updating within 256 samples
        DynamicLoudnessSetVolumeAttenuation(&pjdsp, 5.0);
        pjdsp.processFloatDeinterleaved(&pjdsp, inL, inR, outL, outR, 256);
        double resumedBass = pjdsp.loudness.curBassDb;
        double resumedM2L = pjdsp.loudness.m2L;
        int resumedOk = (resumedBass < settledBass - 0.5 && resumedM2L != settledM2L);

        // Return to 0 dB attenuation and verify clean settle back near 0 dB
        DynamicLoudnessSetVolumeAttenuation(&pjdsp, 0.0);
        run_dsp(&pjdsp, inL, inR, outL, outR);
        run_dsp(&pjdsp, inL, inR, outL, outR);
        double zeroSettled = pjdsp.loudness.curBassDb;
        DynamicLoudnessDisable(&pjdsp);

        int ok = (peqOk && stSettle.nonFinite == 0 && validSettled == 1 &&
                  fabs(settledBass - settledTgt) < 2e-3 && cacheHeld &&
                  resumedOk && fabs(zeroSettled) < 0.01);
        printf("[%s] %-24s peqGain=%.5f settled=%.3fdB cacheHeld=%d resumed=%.3fdB zero=%.4fdB\n",
               ok ? "PASS" : "FAIL", "peq_preamp_loud_cache",
               measGain, settledBass, cacheHeld, resumedBass, zeroSettled);
        if (!ok) failures++;
        JamesDSPFree(&pjdsp);
    }

    /* 22. Extreme inputs, subnormals/denormals (1e-38f), extreme PEQ gains/Qs & rapid SR/parameter sweeps */
    {
        JamesDSPLib ejdsp;
        JamesDSPInit(&ejdsp, BLOCK, 48000.0f);
        JLimiterSetTruePeak(&ejdsp, 1);
        JLimiterSetCoefficients(&ejdsp, -1.0, 1.5);
        VacuumTubeSetGain(&ejdsp, 6.0);
        VacuumTubeEnable(&ejdsp);
        BassBoostSetParam(&ejdsp, 12.0f);
        BassBoostEnable(&ejdsp);
        double exF[8] = {20.0, 18000.0, 200.0, 1000.0, 1.0, 23900.0, 1000.0, 500.0};
        double exG[8] = {18.0, 18.0, -18.0, 18.0, 12.0, 12.0, 12.0, 0.0};
        double exQ[8] = {12.0, 10.0, 0.1, 20.0, 0.71, 0.71, 1e-5, 1.0};
        int exT[8] = {1, 2, 0, 0, 1, 2, 0, 0};
        ParametricEqSetBands(&ejdsp, -12.0, 8, exF, exG, exQ, exT);
        ParametricEqEnable(&ejdsp);
        DynamicLoudnessSetParams(&ejdsp, 95.0, 1.0);
        DynamicLoudnessSetVolumeAttenuation(&ejdsp, 45.0);
        DynamicLoudnessEnable(&ejdsp);
        EarSafetySetParams(&ejdsp, 1, 1, 100.0, 82.0);
        EarSafetyEnable(&ejdsp);
        double gFreq[7] = {95.0, 200.0, 400.0, 800.0, 1600.0, 3400.0, 7500.0};
        double gGain[7] = {1.2, -1.2, 1.2, -1.2, 1.2, -1.2, 1.2};
        CompressorSetParam(&ejdsp, 0.05f, 3, 3, 1);
        CompressorSetGain(&ejdsp, gFreq, gGain, 1);
        CompressorEnable(&ejdsp, 1);

        int bad = 0;
        double maxPk = 0.0;

        // 22a. Subnormal / denormal inputs
        const float denorms[5] = {1e-38f, -1e-38f, 1e-42f, -1e-42f, 0.0f};
        for (int i = 0; i < TOTAL_FRAMES; i++) {
            inL[i] = denorms[i % 5];
            inR[i] = denorms[(i + 2) % 5];
        }
        run_dsp(&ejdsp, inL, inR, outL, outR);
        Stats stDen = measure(outL, outR, TOTAL_FRAMES, 0);
        bad += stDen.nonFinite;
        if (stDen.peakL > maxPk) maxPk = stDen.peakL;
        if (stDen.peakR > maxPk) maxPk = stDen.peakR;

        // 22b. Alternating subnormals + hot +/-4.0f bursts across rapid SR/block/parameter sweeps
        const float rates[6] = {44100.0f, 48000.0f, 96000.0f, 48000.0f, 88200.0f, 44100.0f};
        const size_t chunks[5] = {1, 17, 64, 257, 1024};
        const double atts[4] = {0.0, 45.0, 12.0, 38.0};
        for (int i = 0; i < BLOCK; i++) {
            if ((i % 32) < 4) {
                inL[i] = (i & 1) ? 4.0f : -4.0f;
                inR[i] = (i & 1) ? -4.0f : 4.0f;
            } else {
                inL[i] = denorms[i % 5];
                inR[i] = denorms[(i + 3) % 5];
            }
        }
        for (int step = 0; step < 18; step++) {
            JamesDSPSetSampleRate(&ejdsp, rates[step % 6], 1);
            JLimiterSetTruePeak(&ejdsp, step & 1);
            JLimiterSetCoefficients(&ejdsp, (step & 1) ? -1.0 : -0.1, (step & 1) ? 1.5 : 80.0);
            DynamicLoudnessSetVolumeAttenuation(&ejdsp, atts[step % 4]);
            double sF[4] = {30.0 + step * 50.0, 1000.0, 8000.0, 19000.0};
            double sG[4] = {(step & 1) ? 18.0 : -18.0, (step & 1) ? -12.0 : 12.0, 18.0, -18.0};
            double sQ[4] = {(step & 1) ? 0.15 : 15.0, 8.0, 0.25, 12.0};
            int sT[4] = {1, 0, 0, 2};
            ParametricEqSetBands(&ejdsp, (step & 1) ? -18.0 : 6.0, 4, sF, sG, sQ, sT);
            size_t n = chunks[step % 5];
            ejdsp.processFloatDeinterleaved(&ejdsp, inL, inR, outL, outR, n);
            Stats st = measure(outL, outR, (int)n, 0);
            bad += st.nonFinite;
            if (st.peakL > maxPk) maxPk = st.peakL;
            if (st.peakR > maxPk) maxPk = st.peakR;
        }
        // 22c. NaN / Inf recovery (must NOT latch Limiter, Modern FDN Reverb, or Binaural Externalization)
        int nanRecoveryOk = 1;
        {
            JamesDSPLib njdsp;
            JamesDSPInit(&njdsp, BLOCK, 48000.0f);
            JLimiterSetCoefficients(&njdsp, -1.0, 20.0);

            /* Prepare short poisoned block followed by clean 1 kHz sine blocks */
            float poisonL[BLOCK], poisonR[BLOCK];
            for (int i = 0; i < BLOCK; i++) {
                poisonL[i] = (i % 4 == 0) ? (float)NAN : ((i % 4 == 1) ? (float)INFINITY : ((i % 4 == 2) ? -(float)INFINITY : 0.25f));
                poisonR[i] = (i % 4 == 0) ? -(float)INFINITY : ((i % 4 == 1) ? (float)NAN : ((i % 4 == 2) ? (float)INFINITY : -0.25f));
            }
            gen_sine(inL, inR, TOTAL_FRAMES, 1000.0, 0.35);

            /* Limiter (both true-peak and classic 0 ms modes) */
            for (int tp = 0; tp <= 1; tp++) {
                JLimiterSetTruePeak(&njdsp, tp);
                njdsp.processFloatDeinterleaved(&njdsp, poisonL, poisonR, outL, outR, BLOCK);
                run_dsp(&njdsp, inL, inR, outL, outR);
                Stats stRec = measure(outL, outR, TOTAL_FRAMES, BLOCK * 2);
                bad += stRec.nonFinite;
                if (stRec.nonFinite != 0 || stRec.rmsL < 0.10 || stRec.rmsR < 0.10) nanRecoveryOk = 0;
            }
            JLimiterSetTruePeak(&njdsp, 1);

            /* Modern FDN Reverb (preset 19 Hall) */
            Reverb_SetParam(&njdsp, SF_REVERB_PRESET_MODERN_HALL);
            ReverbEnable(&njdsp);
            njdsp.processFloatDeinterleaved(&njdsp, poisonL, poisonR, outL, outR, BLOCK);
            run_dsp(&njdsp, inL, inR, outL, outR);
            Stats stMr = measure(outL, outR, TOTAL_FRAMES, BLOCK * 2);
            bad += stMr.nonFinite;
            if (stMr.nonFinite != 0 || stMr.rmsL < 0.08 || stMr.rmsR < 0.08) nanRecoveryOk = 0;
            ReverbDisable(&njdsp);

            /* Binaural Externalization (crossfeed mode 6) */
            CrossfeedChangeMode(&njdsp, 6);
            CrossfeedEnable(&njdsp, 1);
            njdsp.processFloatDeinterleaved(&njdsp, poisonL, poisonR, outL, outR, BLOCK);
            run_dsp(&njdsp, inL, inR, outL, outR);
            Stats stBx = measure(outL, outR, TOTAL_FRAMES, BLOCK * 3);
            bad += stBx.nonFinite;
            if (stBx.nonFinite != 0 || stBx.rmsL < 0.08 || stBx.rmsR < 0.08) nanRecoveryOk = 0;
            CrossfeedDisable(&njdsp);

            JamesDSPFree(&njdsp);
        }

        int ok = (bad == 0 && maxPk <= 1.5 && nanRecoveryOk);
        printf("[%s] %-24s bad=%d maxPk=%.4f nanRec=%d (denormals + NaN/Inf + PEQ + 18 sweeps)\n",
               ok ? "PASS" : "FAIL", "extreme_inputs_denormals", bad, maxPk, nanRecoveryOk);
        if (!ok) failures++;
        JamesDSPFree(&ejdsp);
    }

    /* 23. Modern 8-line Hadamard FDN Reverb (presets 19 & 20 across 44.1/48/96 kHz) */
    {
        const int testRates[3] = {44100, 48000, 96000};
        const int presets[2] = {SF_REVERB_PRESET_MODERN_HALL, SF_REVERB_PRESET_MODERN_ROOM};
        int ok = 1;
        double worstPeak = 0.0;
        double minEarlyRms = 1e9, minLateRms = 1e9;
        int totalNonFinite = 0;

        /* 23a. Direct ModernReverbState check at true 44.1 / 48 / 96 kHz (distinct primes & smooth decay) */
        ModernReverbState *mr = (ModernReverbState *)calloc(1, sizeof(ModernReverbState));
        if (!mr) ok = 0;
        for (int ri = 0; ri < 3 && ok; ri++) {
            int fs = testRates[ri];
            int nFrames = fs * 2; /* 2 seconds */
            float *impOutL = (float *)calloc((size_t)nFrames, sizeof(float));
            float *impOutR = (float *)calloc((size_t)nFrames, sizeof(float));
            for (int pi = 0; pi < 2; pi++) {
                modernReverbConfigure(mr, fs, presets[pi]);
                /* Confirm all 8 line lengths are strictly distinct and inside pool */
                int used = 0;
                for (int l = 0; l < MODERN_REVERB_LINES; l++) {
                    if (mr->lineLen[l] < 7 || mr->lineOffset[l] + mr->lineLen[l] > MODERN_REVERB_POOL_SIZE) ok = 0;
                    if (mr->dampGain[l] <= 0.0f || mr->dampGain[l] >= 0.99f) ok = 0;
                    for (int k = l + 1; k < MODERN_REVERB_LINES; k++) {
                        if (mr->lineLen[l] == mr->lineLen[k]) ok = 0;
                    }
                    used += mr->lineLen[l];
                }
                if (used > MODERN_REVERB_POOL_SIZE) ok = 0;

                for (int i = 0; i < nFrames; i++) {
                    float inS = (i == 0) ? 0.8f : 0.0f;
                    modernReverbProcess(mr, inS, inS, &impOutL[i], &impOutR[i]);
                    if (!isfinite(impOutL[i]) || !isfinite(impOutR[i])) totalNonFinite++;
                    double pL = fabs((double)impOutL[i]), pR = fabs((double)impOutR[i]);
                    if (pL > worstPeak) worstPeak = pL;
                    if (pR > worstPeak) worstPeak = pR;
                }
                /* Early window (20-120 ms), mid window (150-350 ms), late window (500-900 ms) */
                int e0 = (int)(0.020 * fs), e1 = (int)(0.120 * fs);
                int m0 = (int)(0.150 * fs), m1 = (int)(0.350 * fs);
                int l0 = (int)(0.500 * fs), l1 = (int)(0.900 * fs);
                Stats sEarly = measure(impOutL, impOutR, e1, e0);
                Stats sMid = measure(impOutL, impOutR, m1, m0);
                Stats sLate = measure(impOutL, impOutR, l1, l0);
                if (sEarly.rmsL < minEarlyRms) minEarlyRms = sEarly.rmsL;
                if (sLate.rmsL < minLateRms) minLateRms = sLate.rmsL;
                /* Smooth decaying tail: early > mid > late, and all non-zero
                 * (note: 1-sample impulse RMS scales ~1/sqrt(fs) at 96 kHz). */
                if (!(sEarly.rmsL > 4e-4 && sMid.rmsL > 5e-5 && sLate.rmsL > 1e-6 &&
                      sEarly.rmsL > sMid.rmsL && sMid.rmsL > sLate.rmsL)) {
                    ok = 0;
                }
            }
            free(impOutL);
            free(impOutR);
        }
        free(mr);

        /* 23b. JamesDSPLib integration: presets 19/20, invalid IDs, lazy swap back to classic 0, 44.1/48/96 kHz */
        JamesDSPLib rjdsp;
        JamesDSPInit(&rjdsp, BLOCK, 48000.0f);
        JLimiterSetCoefficients(&rjdsp, -0.1, 40.0);
        gen_test_signal(inL, inR, TOTAL_FRAMES);
        int ptrSwapOk = 1;
        for (int ri = 0; ri < 3; ri++) {
            JamesDSPSetSampleRate(&rjdsp, (float)testRates[ri], 1);
            Reverb_SetParam(&rjdsp, SF_REVERB_PRESET_MODERN_HALL);
            ReverbEnable(&rjdsp);
            if (!rjdsp.modernReverb || rjdsp.reverb != NULL) ptrSwapOk = 0;
            run_dsp(&rjdsp, inL, inR, outL, outR);
            Stats sH = measure(outL, outR, TOTAL_FRAMES, BLOCK);
            totalNonFinite += sH.nonFinite;
            if (sH.rmsL < 0.05 || sH.peakL > 1.05) ok = 0;

            Reverb_SetParam(&rjdsp, SF_REVERB_PRESET_MODERN_ROOM);
            if (!rjdsp.modernReverb || rjdsp.reverb != NULL) ptrSwapOk = 0;
            run_dsp(&rjdsp, inL, inR, outL, outR);
            Stats sR = measure(outL, outR, TOTAL_FRAMES, BLOCK);
            totalNonFinite += sR.nonFinite;
            if (sR.rmsL < 0.05 || sR.peakL > 1.05) ok = 0;
        }
        /* Bounds check on invalid preset IDs + clean swap back to classic */
        Reverb_SetParam(&rjdsp, -5);
        if (rjdsp.reverbPreset != SF_REVERB_PRESET_DEFAULT || !rjdsp.reverb || rjdsp.modernReverb != NULL) ptrSwapOk = 0;
        Reverb_SetParam(&rjdsp, 999);
        if (rjdsp.reverbPreset != SF_REVERB_PRESET_DEFAULT || !rjdsp.reverb || rjdsp.modernReverb != NULL) ptrSwapOk = 0;
        Reverb_SetParam(&rjdsp, SF_REVERB_PRESET_MODERN_HALL);
        if (!rjdsp.modernReverb || rjdsp.reverb != NULL) ptrSwapOk = 0;
        Reverb_SetParam(&rjdsp, SF_REVERB_PRESET_DEFAULT);
        if (!rjdsp.reverb || rjdsp.modernReverb != NULL) ptrSwapOk = 0;
        run_dsp(&rjdsp, inL, inR, outL, outR);
        Stats sClassic = measure(outL, outR, TOTAL_FRAMES, BLOCK);
        totalNonFinite += sClassic.nonFinite;
        ReverbDisable(&rjdsp);
        JamesDSPFree(&rjdsp);

        ok = ok && ptrSwapOk && (totalNonFinite == 0) && (worstPeak <= 1.2);
        printf("[%s] %-24s early=%.5f late=%.2e peak=%.4f ptrSwap=%d bad=%d (44.1/48/96k + 19/20)\n",
               ok ? "PASS" : "FAIL", "modern_fdn_reverb", minEarlyRms, minLateRms, worstPeak, ptrSwapOk, totalNonFinite);
        if (!ok) failures++;
    }

    /* 24. Binaural Externalization (crossfeed mode 6 across 44.1/48/96 kHz + diffuse tail + mode 0..6 switch) */
    {
        const float testRates[3] = {44100.0f, 48000.0f, 96000.0f};
        int ok = 1;
        int totalNonFinite = 0;
        double worstPeak = 0.0;
        double minTailRms = 1e9;
        double maxAbsCorr = 0.0;

        JamesDSPLib bjdsp;
        JamesDSPInit(&bjdsp, BLOCK, 48000.0f);
        JLimiterSetCoefficients(&bjdsp, -0.1, 40.0);

        for (int ri = 0; ri < 3; ri++) {
            JamesDSPSetSampleRate(&bjdsp, testRates[ri], 1);
            CrossfeedChangeMode(&bjdsp, 6);
            CrossfeedEnable(&bjdsp, 1);
            if (bjdsp.advXF.mode != 6 || !bjdsp.advXF.binauralExt) ok = 0;

            /* Feed a short mono impulse to measure diffuse stereo tail & L/R decorrelation */
            memset(inL, 0, TOTAL_FRAMES * sizeof(float));
            memset(inR, 0, TOTAL_FRAMES * sizeof(float));
            inL[64] = 0.7f;
            inR[64] = 0.7f;
            run_dsp(&bjdsp, inL, inR, outL, outR);

            /* Measure diffuse tail well after the frontal HRTF (approx 10 ms to 45 ms post-impulse) */
            int tStart = 64 + (int)(0.010 * bjdsp.fs);
            int tEnd = 64 + (int)(0.045 * bjdsp.fs);
            if (tEnd > TOTAL_FRAMES) tEnd = TOTAL_FRAMES;
            Stats stTail = measure(outL, outR, tEnd, tStart);
            totalNonFinite += stTail.nonFinite;
            if (stTail.rmsL < minTailRms) minTailRms = stTail.rmsL;
            if (stTail.rmsR < minTailRms) minTailRms = stTail.rmsR;

            /* Normalized L/R correlation over the diffuse tail (must be well below 1.0) */
            double sumLL = 0.0, sumRR = 0.0, sumLR = 0.0;
            for (int i = tStart; i < tEnd; i++) {
                sumLL += (double)outL[i] * (double)outL[i];
                sumRR += (double)outR[i] * (double)outR[i];
                sumLR += (double)outL[i] * (double)outR[i];
            }
            double denom = sqrt(sumLL * sumRR);
            double corr = (denom > 1e-12) ? fabs(sumLR / denom) : 1.0;
            if (corr > maxAbsCorr) maxAbsCorr = corr;
            if (stTail.rmsL < 1e-4 || stTail.rmsR < 1e-4 || corr > 0.90) ok = 0;

            /* Continuous music-like stereo signal stability check */
            gen_test_signal(inL, inR, TOTAL_FRAMES);
            run_dsp(&bjdsp, inL, inR, outL, outR);
            Stats stSig = measure(outL, outR, TOTAL_FRAMES, BLOCK);
            totalNonFinite += stSig.nonFinite;
            if (stSig.peakL > worstPeak) worstPeak = stSig.peakL;
            if (stSig.peakR > worstPeak) worstPeak = stSig.peakR;
            if (stSig.rmsL < 0.08 || stSig.rmsR < 0.08 || stSig.peakL > 1.05 || stSig.peakR > 1.05) ok = 0;
        }

        /* Clean mode switching 0..6 and back + clamp check (>6 -> 6, <0 -> 0) */
        gen_test_signal(inL, inR, TOTAL_FRAMES);
        for (int m = 0; m <= 6; m++) {
            CrossfeedChangeMode(&bjdsp, m);
            CrossfeedEnable(&bjdsp, 1);
            bjdsp.processFloatDeinterleaved(&bjdsp, inL, inR, outL, outR, BLOCK);
            Stats stM = measure(outL, outR, BLOCK, 0);
            totalNonFinite += stM.nonFinite;
            if (m < 6 && bjdsp.advXF.binauralExt != NULL) ok = 0;
            if (m == 6 && bjdsp.advXF.binauralExt == NULL) ok = 0;
        }
        CrossfeedChangeMode(&bjdsp, 99);
        if (bjdsp.advXF.mode != 6) ok = 0;
        CrossfeedChangeMode(&bjdsp, -3);
        if (bjdsp.advXF.mode != 0) ok = 0;
        CrossfeedDisable(&bjdsp);
        JamesDSPFree(&bjdsp);

        ok = ok && (totalNonFinite == 0);
        printf("[%s] %-24s tailRms=%.5f max|corr|=%.3f peak=%.4f bad=%d (44.1/48/96k + modes 0..6)\n",
               ok ? "PASS" : "FAIL", "binaural_externalization", minTailRms, maxAbsCorr, worstPeak, totalNonFinite);
        if (!ok) failures++;
    }

    /* 25. Psychoacoustic Virtual Bass (40 Hz -> 80/120 Hz harmonics, 0% passthrough, NaN recovery) */
    {
        JamesDSPLib *vjdspPtr = (JamesDSPLib *)calloc(1, sizeof(JamesDSPLib));
        JamesDSPInit(vjdspPtr, BLOCK, (float)SR);
        JLimiterSetTruePeak(vjdspPtr, 0);
        JLimiterSetCoefficients(vjdspPtr, 0.0, 40.0);

        gen_sine(inL, inR, TOTAL_FRAMES, 40.0, 0.5);

        // 25a. 0% strength must be bit-identical passthrough
        VirtualBassSetParams(vjdspPtr, 0.0f, 85.0f);
        VirtualBassEnable(vjdspPtr);
        run_dsp(vjdspPtr, inL, inR, outL, outR);
        double maxPassthroughDiff = 0.0;
        for (int i = 0; i < TOTAL_FRAMES; i++) {
            double dL = fabs((double)outL[i] - (double)inL[i]);
            double dR = fabs((double)outR[i] - (double)inR[i]);
            if (dL > maxPassthroughDiff) maxPassthroughDiff = dL;
            if (dR > maxPassthroughDiff) maxPassthroughDiff = dR;
        }

        // 25b. 50% strength @ 85 Hz cutoff generates clean 80 Hz & 120 Hz harmonics
        VirtualBassSetParams(vjdspPtr, 0.5f, 85.0f);
        VirtualBassEnable(vjdspPtr);
        run_dsp(vjdspPtr, inL, inR, outL, outR);
        Stats stVb = measure(outL, outR, TOTAL_FRAMES, BLOCK * 4);
        double h2Dry = goertzel_mag(inL, BLOCK * 4, BLOCK * 6, 80.0);
        double h3Dry = goertzel_mag(inL, BLOCK * 4, BLOCK * 6, 120.0);
        double h2Wet = goertzel_mag(outL, BLOCK * 4, BLOCK * 6, 80.0);
        double h3Wet = goertzel_mag(outL, BLOCK * 4, BLOCK * 6, 120.0);

        // 25c. NaN / Inf poison recovery
        float poisonL[BLOCK], poisonR[BLOCK];
        for (int i = 0; i < BLOCK; i++) {
            poisonL[i] = (i % 3 == 0) ? (float)NAN : ((i % 3 == 1) ? (float)INFINITY : 0.3f);
            poisonR[i] = (i % 3 == 0) ? -(float)INFINITY : ((i % 3 == 1) ? (float)NAN : -0.3f);
        }
        vjdspPtr->processFloatDeinterleaved(vjdspPtr, poisonL, poisonR, outL, outR, BLOCK);
        run_dsp(vjdspPtr, inL, inR, outL, outR);
        Stats stRec = measure(outL, outR, TOTAL_FRAMES, BLOCK * 3);

        // 25d. Silent passage stays silent (noise gate floor -55 dBFS)
        memset(inL, 0, TOTAL_FRAMES * sizeof(float));
        memset(inR, 0, TOTAL_FRAMES * sizeof(float));
        for (int i = 0; i < TOTAL_FRAMES; i++) {
            inL[i] = 1e-4f * (float)sin(2.0 * M_PI * 40.0 * (double)i / (double)SR);
            inR[i] = inL[i];
        }
        run_dsp(vjdspPtr, inL, inR, outL, outR);
        run_dsp(vjdspPtr, inL, inR, outL, outR);
        double h2Quiet = goertzel_mag(outL, BLOCK * 4, BLOCK * 6, 80.0);

        VirtualBassDisable(vjdspPtr);
        JamesDSPFree(vjdspPtr);
        free(vjdspPtr);

        int ok = (maxPassthroughDiff == 0.0 &&
                  stVb.nonFinite == 0 && stVb.peakL <= 1.0 && stVb.peakR <= 1.0 &&
                  h2Wet > h2Dry + 0.01 && h3Wet > h3Dry + 0.003 &&
                  stRec.nonFinite == 0 && stRec.rmsL > 0.25 &&
                  h2Quiet < 1e-5);
        printf("[%s] %-24s pass=%.1e h2=%.4f(dry %.4f) h3=%.4f(dry %.4f) pk=%.3f nanRec=%d quietH2=%.1e\n",
               ok ? "PASS" : "FAIL", "virtual_bass_harmonics",
               maxPassthroughDiff, h2Wet, h2Dry, h3Wet, h3Dry, stVb.peakL,
               (stRec.nonFinite == 0 && stRec.rmsL > 0.25), h2Quiet);
        if (!ok) failures++;
    }

    /* 26. Per-Ear Hearing Match (asymmetric L/R +6 dB @ 4 kHz, 0% unity, >8 dB clamp + makeup) */
    {
        JamesDSPLib *hjdspPtr = (JamesDSPLib *)calloc(1, sizeof(JamesDSPLib));
        JamesDSPInit(hjdspPtr, BLOCK, (float)SR);
        JLimiterSetTruePeak(hjdspPtr, 0);
        JLimiterSetCoefficients(hjdspPtr, 0.0, 40.0);

        float leftDb[HEARING_MATCH_BANDS] = {0.0f, 0.0f, 0.0f, 6.0f, 0.0f};
        float rightDb[HEARING_MATCH_BANDS] = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f};

        // 26a. 0% strength must be bit-identical passthrough
        gen_sine(inL, inR, TOTAL_FRAMES, 4000.0, 0.5);
        HearingMatchSetParams(hjdspPtr, 0.0f, leftDb, rightDb);
        HearingMatchEnable(hjdspPtr);
        run_dsp(hjdspPtr, inL, inR, outL, outR);
        double maxUnityDiff = 0.0;
        for (int i = 0; i < TOTAL_FRAMES; i++) {
            double dL = fabs((double)outL[i] - (double)inL[i]);
            double dR = fabs((double)outR[i] - (double)inR[i]);
            if (dL > maxUnityDiff) maxUnityDiff = dL;
            if (dR > maxUnityDiff) maxUnityDiff = dR;
        }

        // 26b. L-only +6 dB @ 4 kHz boosts L relative to R by ~6 dB with makeup headroom
        HearingMatchSetParams(hjdspPtr, 1.0f, leftDb, rightDb);
        double makeup6 = hjdspPtr->hearingMatch.makeupGain;
        run_dsp(hjdspPtr, inL, inR, outL, outR);
        Stats st4k = measure(outL, outR, TOTAL_FRAMES, BLOCK * 2);
        double diff4kDb = 20.0 * log10((st4k.rmsL + 1e-12) / (st4k.rmsR + 1e-12));
        double expectedMakeup = pow(10.0, -6.0 / 20.0);

        // 26c. Clamping >8 dB safely (20 dB request -> strictly clamped to 8 dB + -8 dB makeup)
        float hotL[HEARING_MATCH_BANDS] = {0.0f, 0.0f, 0.0f, 20.0f, 0.0f};
        HearingMatchSetParams(hjdspPtr, 1.0f, hotL, rightDb);
        double makeup8 = hjdspPtr->hearingMatch.makeupGain;
        run_dsp(hjdspPtr, inL, inR, outL, outR);
        Stats stClamp = measure(outL, outR, TOTAL_FRAMES, BLOCK * 2);
        double diffClampDb = 20.0 * log10((stClamp.rmsL + 1e-12) / (stClamp.rmsR + 1e-12));
        double expectedClampMakeup = pow(10.0, -8.0 / 20.0);

        // 26d. NaN / Inf poison recovery
        float poisonL[BLOCK], poisonR[BLOCK];
        for (int i = 0; i < BLOCK; i++) {
            poisonL[i] = (i & 1) ? (float)NAN : (float)INFINITY;
            poisonR[i] = (i & 1) ? -(float)INFINITY : (float)NAN;
        }
        hjdspPtr->processFloatDeinterleaved(hjdspPtr, poisonL, poisonR, outL, outR, BLOCK);
        run_dsp(hjdspPtr, inL, inR, outL, outR);
        Stats stRec = measure(outL, outR, TOTAL_FRAMES, BLOCK * 2);

        HearingMatchDisable(hjdspPtr);
        JamesDSPFree(hjdspPtr);
        free(hjdspPtr);

        int ok = (maxUnityDiff == 0.0 &&
                  st4k.nonFinite == 0 && st4k.peakL <= 0.55 && st4k.peakR <= 0.30 &&
                  fabs(diff4kDb - 6.0) < 0.3 &&
                  fabs(makeup6 - expectedMakeup) < 1e-4 &&
                  stClamp.nonFinite == 0 && fabs(diffClampDb - 8.0) < 0.3 &&
                  fabs(makeup8 - expectedClampMakeup) < 1e-4 &&
                  stRec.nonFinite == 0 && stRec.rmsL > 0.20);
        printf("[%s] %-24s unity=%.1e d4k=%.2fdB clamp=%.2fdB pkL=%.3f pkR=%.3f nanRec=%d\n",
               ok ? "PASS" : "FAIL", "hearing_match_asymmetric",
               maxUnityDiff, diff4kDb, diffClampDb, st4k.peakL, st4k.peakR,
               (stRec.nonFinite == 0 && stRec.rmsL > 0.20));
        if (!ok) failures++;
    }

    free(ir);
    JamesDSPFree(&jdsp);
    JamesDSPGlobalMemoryDeallocation();
    free(inL); free(inR); free(outL); free(outR);
    printf("DSP regression summary: %d failures (26 tests)\n", failures);
    return failures ? 1 : 0;
}
